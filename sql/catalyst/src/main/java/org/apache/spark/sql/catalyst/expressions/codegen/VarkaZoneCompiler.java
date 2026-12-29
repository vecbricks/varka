/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.spark.sql.catalyst.expressions.codegen;

import java.time.DateTimeException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import javax.annotation.Nullable;

import scala.Option;

import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.Minute;
import org.apache.spark.sql.catalyst.expressions.Second;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaBatchArgs;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZoneChanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneData;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;
import org.apache.spark.sql.types.DataTypes;

/**
 * The expressions that read a {@code TIMESTAMP} in the session time zone: {@code hour}, {@code
 * minute}, {@code second} and the cast to {@code DATE}. A {@code TIMESTAMP} is an instant, so each
 * is the same expression over a {@code TIMESTAMP_NTZ} that holds the zone's local time, which
 * {@link #toLocal} makes.
 */
final class VarkaZoneCompiler {

  static final String NO_ZONE_REASON =
      "a zone-aware expression with no time zone, which the analyzer sets";
  static final String COMPUTED_OPERAND_REASON =
      "the session time zone over a computed timestamp: a kernel finds a batch's offsets from the"
      + " range of a column, and the range of a computed value is row 688";
  static final String LANE_REASON = "a timestamp operand that is not on the long lane";

  /** Test-only: the zone data in place of {@link VarkaChronoZone#PROVIDER}. */
  private static volatile VarkaZoneData.Provider provider = VarkaChronoZone.PROVIDER;

  private VarkaZoneCompiler() {
  }

  /** Test-only: looks zones up in {@code other}, or in the JVM's own rules again for null. */
  static void setProviderForTesting(@Nullable VarkaZoneData.Provider other) {
    provider = other == null ? VarkaChronoZone.PROVIDER : other;
  }

  static String unresolvedReason(String id) {
    return "the time zone " + id + " does not resolve on this JVM";
  }

  static String unservedReason(String id) {
    return "the time zone " + id + ": its rules fail the zone data's check on this JVM, so no"
        + " kernel reads it";
  }

  /**
   * The family's claim. It asks for the class and the types alone, and not for the zone, so the
   * family's switch covers these expressions under every zone, UTC too.
   */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      case Hour h when VarkaTypes.isLtz(h.child().dataType()) ->
          () -> local(h, h.timeZoneId(), h.child(), inputs, literals, sink)
              .map(t -> VarkaTimeCompiler.hourOfLocal(t, sink));
      case Minute m when VarkaTypes.isLtz(m.child().dataType()) ->
          () -> local(m, m.timeZoneId(), m.child(), inputs, literals, sink)
              .map(t -> VarkaTimeCompiler.minuteOfLocal(t, sink));
      case Second s when VarkaTypes.isLtz(s.child().dataType()) ->
          () -> local(s, s.timeZoneId(), s.child(), inputs, literals, sink)
              .map(t -> VarkaTimeCompiler.secondOfLocal(t, sink));
      case Cast c when DataTypes.DateType.equals(c.dataType())
          && VarkaTypes.isLtz(c.child().dataType()) ->
          // The same in every evaluation mode: no instant is without a local date.
          () -> local(c, c.timeZoneId(), c.child(), inputs, literals, sink)
              .map(t -> VarkaNodeCompiler.dateOfLocal(t, sink));
      default -> null;
    };
  }

  /** The local time of {@code operand}, a {@code TIMESTAMP}, in {@code whole}'s time zone. */
  private static Optional<VarkaVectorIR> local(
      Expression whole,
      Option<String> timeZoneId,
      Expression operand,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return VarkaNodeCompiler.compileNode(operand, inputs, literals, sink)
        .flatMap(instant -> toLocal(whole, timeZoneId, instant, sink));
  }

  /**
   * The local time of {@code instant} in the time zone {@code timeZoneId}, both in microseconds, or
   * empty where no kernel can compute it, with the reason noted against {@code whole}.
   *
   * <ul>
   *   <li>Where the zone has one offset for ever, no node reads a zone. Under UTC the local time is
   *   the instant. Under another offset it is their sum, the offset a literal, for the instants
   *   that are at least 18 hours from the ends of a long: a batch with any other declines, since
   *   the sum might not be a long. The bounds are those of the greatest offset, so that every
   *   offset has one kernel class.</li>
   *   <li>Where the offset changes, the local time is a {@link ToLocal} node, which names the zone
   *   by its index in the kernel's list. The offsets of a batch come from the range of the
   *   node's operand, which is known for a column alone.</li>
   * </ul>
   *
   * <p>The rules are those of the JVM that compiles. A task compiles its own kernels, so a kernel
   * follows the rules that the row path of the same executor follows.
   */
  static Optional<VarkaVectorIR> toLocal(
      Expression whole, Option<String> timeZoneId, VarkaVectorIR instant, DeclineSink sink) {
    if (instant.laneType() != LaneType.LONG) {
      return sink.decline(LANE_REASON, whole);
    }
    if (timeZoneId.isEmpty()) {
      return sink.decline(NO_ZONE_REASON, whole);
    }
    ZoneId zone;
    try {
      // A region whose offset never changes becomes that offset.
      zone = DateTimeUtils.getZoneId(timeZoneId.get()).normalized();
    } catch (DateTimeException e) {
      return sink.decline(unresolvedReason(timeZoneId.get()), whole);
    }
    if (zone instanceof ZoneOffset offset) {
      return Optional.of(plusOffset(instant, offset, sink));
    }
    if (VarkaBatchArgs.operandColumn(new ToLocal(instant, 0)) < 0) {
      return sink.decline(COMPUTED_OPERAND_REASON, whole);
    }
    if (provider.of(zone.getId()) == null) {
      return sink.decline(unservedReason(zone.getId()), whole);
    }
    return Optional.of(new ToLocal(instant, sink.zone(zone.getId())));
  }

  private static VarkaVectorIR plusOffset(
      VarkaVectorIR instant, ZoneOffset offset, DeclineSink sink) {
    if (offset.getTotalSeconds() == 0) {
      return instant;
    }
    var inside = new GuardedRange(instant, Long.MIN_VALUE + VarkaBatchArgs.MAX_OFFSET_MICROS,
        Long.MAX_VALUE - VarkaBatchArgs.MAX_OFFSET_MICROS);
    return new IntArith(IntOp.ADD, Overflow.WRAP, inside,
        sink.longSlot(offset.getTotalSeconds() * VarkaChronoZoneChanges.MICROS));
  }
}
