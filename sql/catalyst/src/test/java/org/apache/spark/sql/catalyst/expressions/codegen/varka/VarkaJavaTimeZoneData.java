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

package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;

/**
 * The offsets of a zone as {@code java.time} gives them, one change after another: the reference
 * that tests fill a kernel's arguments from, and compare a faster {@link VarkaZoneData} with. It
 * works in whole seconds, since every change falls on one, so nothing overflows at the ends of a
 * long of microseconds.
 */
public final class VarkaJavaTimeZoneData implements VarkaZoneData {

  /** Serves every zone id that Spark accepts, {@code PST} and {@code +1:00} among them. */
  public static final Provider PROVIDER = VarkaJavaTimeZoneData::orNull;

  private static final long MICROS = VarkaChronoZoneChanges.MICROS;
  private static final long MAX_OFFSET_SECONDS = ZoneOffset.MAX.getTotalSeconds();

  private final String id;
  private final ZoneRules rules;

  /** @throws DateTimeException for an id that Spark does not accept */
  public VarkaJavaTimeZoneData(String id) {
    this.id = id;
    this.rules = DateTimeUtils.getZoneId(id).getRules();
  }

  private static @Nullable VarkaZoneData orNull(String id) {
    try {
      return new VarkaJavaTimeZoneData(id);
    } catch (DateTimeException e) {
      return null;
    }
  }

  @Override
  public String id() {
    return id;
  }

  @Override
  public boolean fixed() {
    return rules.isFixedOffset();
  }

  @Override
  public int changes(long least, long greatest) {
    return between(least, greatest, VarkaChronoZoneChanges.MANY).size();
  }

  /**
   * An upper bound of what a kernel needs: the changes with a local time, just before or just
   * after them, within 18 hours of the range.
   */
  @Override
  public int localChanges(long least, long greatest) {
    long room = 2 * VarkaBatchArgs.MAX_OFFSET_MICROS;
    if (least < Long.MIN_VALUE + room || greatest > Long.MAX_VALUE - room) {
      return VarkaChronoZoneChanges.MANY;
    }
    if (greatest < least) {
      return 0;
    }
    long from = second(least) - MAX_OFFSET_SECONDS;
    long to = second(greatest) + MAX_OFFSET_SECONDS;
    // A change is within 18 hours of its local times, so those further off are not looked at.
    return walk(from - MAX_OFFSET_SECONDS - 1, to + MAX_OFFSET_SECONDS,
        VarkaChronoZoneChanges.MANY, t -> {
          long before = t.toEpochSecond() + t.getOffsetBefore().getTotalSeconds();
          long after = t.toEpochSecond() + t.getOffsetAfter().getTotalSeconds();
          return from <= before && before <= to || from <= after && after <= to;
        }).size();
  }

  @Override
  public void toLocalArgs(long least, long greatest, int steps, long[] args, int first) {
    List<ZoneOffsetTransition> changes = between(least, greatest, steps + 1);
    if (changes.size() > steps) {
      throw new IllegalArgumentException("more than " + steps + " changes of " + id + " from "
          + least + " to " + greatest);
    }
    args[first] =
        rules.getOffset(Instant.ofEpochSecond(second(least))).getTotalSeconds() * MICROS;
    for (int i = 0; i < steps; i++) {
      boolean real = i < changes.size();
      args[first + 1 + 2 * i] =
          real ? changes.get(i).toEpochSecond() * MICROS : VarkaBatchArgs.NEVER;
      args[first + 2 + 2 * i] = real ? changes.get(i).getDuration().getSeconds() * MICROS : 0L;
    }
  }

  @Override
  public boolean toLocalTable(long[] args, int first) {
    return packed(VarkaZoneTable::pack, VarkaZoneTable.ORIGIN, VarkaZoneTable.LIMIT, args, first);
  }

  @Override
  public boolean toInstantTable(long[] args, int first) {
    return packed(VarkaZoneTable::packLocal, VarkaZoneTable.LOCAL_CHANGES_FROM,
        VarkaZoneTable.LOCAL_CHANGES_UNTIL, args, first);
  }

  /** {@link VarkaZoneTable#pack} or {@link VarkaZoneTable#packLocal}. */
  private interface Packer {
    boolean pack(long[] at, int[] offsetSeconds, long[] args, int first);
  }

  /** Packs the changes from {@code from} to before {@code until}. */
  private boolean packed(Packer packer, long from, long until, long[] args, int first) {
    // The walk leaves out its first second, and a change may be at the range's.
    long before = second(from) - 1;
    List<ZoneOffsetTransition> changes =
        walk(before, second(until) - 1, Integer.MAX_VALUE, t -> true);
    long[] at = new long[changes.size()];
    int[] offsets = new int[at.length + 1];
    offsets[0] = rules.getOffset(Instant.ofEpochSecond(before)).getTotalSeconds();
    for (int i = 0; i < at.length; i++) {
      at[i] = changes.get(i).toEpochSecond() * MICROS;
      offsets[i + 1] = changes.get(i).getOffsetAfter().getTotalSeconds();
    }
    return packer.pack(at, offsets, args, first);
  }

  @Override
  public void toInstantArgs(Zoned node, long least, long greatest, int steps, long[] args,
      int first) {
    switch (node) {
      case ToLocal n -> throw new IllegalArgumentException("not a reader of local times: " + n);
      case ToInstant _, ToInstantKept _ -> throw new UnsupportedOperationException(
          "this reference fills no program of a local time, VarkaChronoZone does: " + node);
    }
  }

  /** The second an instant is in: an instant before 1970 is in the second below it. */
  private static long second(long micros) {
    return Math.floorDiv(micros, MICROS);
  }

  /** The first {@code limit} changes after {@code least} and at or before {@code greatest}. */
  private List<ZoneOffsetTransition> between(long least, long greatest, int limit) {
    return walk(second(least), second(greatest), limit, t -> true);
  }

  /** The first {@code limit} changes after second {@code from}, up to {@code to}, that are kept. */
  private List<ZoneOffsetTransition> walk(long from, long to, int limit,
      Predicate<ZoneOffsetTransition> keep) {
    var found = new ArrayList<ZoneOffsetTransition>();
    var next = rules.nextTransition(Instant.ofEpochSecond(from));
    while (next != null && next.toEpochSecond() <= to && found.size() < limit) {
      if (keep.test(next)) {
        found.add(next);
      }
      next = rules.nextTransition(next.getInstant());
    }
    return found;
  }
}
