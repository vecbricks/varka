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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.FILLS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.RESTRICTS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.NEVER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Zoned;

/**
 * The IR's time zone nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR.Zoned}, listed in its {@code permits}.
 */
public interface VarkaZoneNodes {

  /**
   * An instant as local time in the kernel's zone number {@code zone}: microseconds since the
   * epoch in UTC in, microseconds of the local date and time out. The answer is the instant plus
   * the zone's offset at it, and the offsets a batch needs are the kernel's batch arguments
   * ({@link VarkaBatchArgs}), written before each call. A null instant gives a null.
   */
  record ToLocal(VarkaVectorIR instant, int zone, int hash) implements Zoned {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ToLocal {
      if (instant.laneType() != LaneType.LONG) {
        throw VarkaErrors.illegalArgument("toLocal takes an instant on the long lane, not a "
            + instant.laneType() + " " + instant.getClass().getSimpleName());
      }
      if (instant instanceof Cond) {
        throw VarkaErrors.illegalArgument("toLocal takes an instant, not the condition " + instant);
      }
      if (zone < 0) {
        throw VarkaErrors.illegalArgument("a zone index is not negative: " + zone);
      }
      hash = hashOf(instant, zone);
    }

    public ToLocal(VarkaVectorIR instant, int zone) { this(instant, zone, 0); }
    @Override public int hashCode() { return hash; }

    @Override public VarkaVectorIR operand() { return instant; }

    @Override
    public VarkaNodeProps props() {
      // The weight is the admission form's; VarkaEmitBudget.weightOf weighs the options' own. The
      // word is the instant's.
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaZoneLowering.laneCalls(this, VarkaEmitOptions.DEFAULTS), getClass().getSimpleName(),
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * How {@link ToInstant} reads a local time that a change of the zone's offset skips, a gap, or
   * repeats, an overlap. {@code EARLIER} takes the offset before the change in both, so that a time
   * in a gap moves later by the gap's length, as {@code LocalDateTime.atZone} does. {@code
   * GAP_END} takes the instant of the change for a time in a gap, as {@code
   * LocalDate.atStartOfDay(zone)} does at a midnight, and is {@code EARLIER} in an overlap.
   */
  enum Resolve { EARLIER, GAP_END }

  /**
   * A local time in the kernel's zone number {@code zone} as an instant, by {@code rule}: the
   * other direction of {@link ToLocal}, both in microseconds. Its batch arguments come from the
   * range of the local times in the batch. A null local time gives a null.
   */
  record ToInstant(VarkaVectorIR local, int zone, Resolve rule, int hash) implements Zoned {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ToInstant {
      requireLongValue("toInstant", local);
      if (zone < 0) {
        throw VarkaErrors.illegalArgument("a zone index is not negative: " + zone);
      }
      if (rule == null) {
        throw VarkaErrors.illegalArgument("toInstant takes a rule for a gap and an overlap");
      }
      hash = hashOf(local, zone, rule);
    }

    public ToInstant(VarkaVectorIR local, int zone, Resolve rule) { this(local, zone, rule, 0); }
    @Override public int hashCode() { return hash; }

    @Override public VarkaVectorIR operand() { return local; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaZoneLowering.laneCalls(this, VarkaEmitOptions.DEFAULTS),
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * A local time in the kernel's zone number {@code zone} as an instant, by the offset {@code kept}
   * where the zone's clocks repeated that time: of the two instants, the one at which the zone had
   * that offset, as {@code ZonedDateTime.ofLocal} has it. Any other value of {@code kept} is no
   * preference, and then, as everywhere outside an overlap, it is {@link ToInstant} under {@code
   * EARLIER}. All are microseconds. A null of either operand gives a null.
   */
  record ToInstantKept(VarkaVectorIR local, VarkaVectorIR kept, int zone, int hash)
      implements Zoned {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ToInstantKept {
      requireLongValue("toInstantKept", local);
      requireLongValue("toInstantKept", kept);
      if (zone < 0) {
        throw VarkaErrors.illegalArgument("a zone index is not negative: " + zone);
      }
      hash = hashOf(local, kept, zone);
    }

    public ToInstantKept(VarkaVectorIR local, VarkaVectorIR kept, int zone) {
      this(local, kept, zone, 0);
    }
    @Override public int hashCode() { return hash; }

    /** The local time: the kept offset is compared with the zone's and needs no range. */
    @Override public VarkaVectorIR operand() { return local; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaZoneLowering.laneCalls(this, VarkaEmitOptions.DEFAULTS),
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  private static void requireLongValue(String node, VarkaVectorIR operand) {
    if (operand.laneType() != LaneType.LONG || operand instanceof Cond) {
      throw VarkaErrors.illegalArgument(node + " takes a value on the long lane, not a "
          + operand.laneType() + " " + operand.getClass().getSimpleName());
    }
  }
}
