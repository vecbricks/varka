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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeChecks.requireInt;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.FILLS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.RESTRICTS_NOTHING;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Ring.NEVER;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import java.util.List;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.WeekOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Chrono;

/**
 * The IR's date nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaDateNodes {

  /**
   * {@code days}, checked at runtime to lie in the range the calendar lowering decomposes
   * exactly, and reported through {@code STATUS_DAY_RANGE} where it does not.
   *
   * <p><b>Why the compiler inserts a node instead of the emitter finding the place.</b> The
   * range analysis lives in {@code VarkaChronoCompiler.dayRange}, and it needs literal
   * values to run: a literal day shift moves the interval by its own amount. The emitter never
   * sees those - {@link LiteralSlot} carries an index and {@code emit} is handed
   * {@code numLiterals}, not the values - so it cannot decide where a check belongs. Nor can it
   * be told out of band, because {@code VarkaShapeKey} keys the emitted class on
   * {@code (outputs, numInputs, numLiterals, options)}: two plans with this same IR and
   * different literals share one kernel, so a placement carried beside the IR rather than
   * inside it would let one shape be served the other's guards. Inside the IR, the shape key
   * separates them for free.
   *
   * <p><b>What it means for the interval above it.</b> Everything above a {@code GuardedDay}
   * may assume {@code [NARROW_MIN_DAYS, NARROW_MAX_DAYS]}, which is what lets a second shift
   * compose where the analysis would otherwise have run out of range and declined the whole
   * expression. That is the node's entire purpose: a producer guard covers one producer, and a
   * second guarded shift above it has no budget left, because the first already promised the whole
   * range (see {@code VARKA-93.md} 2).
   *
   * <p>Its check is unconditional, not behind {@link VarkaEmitOptions#guardDayProducers}, for
   * the reason the column-count {@code AddMonths} is: the compiler admits the expression on the
   * strength of this check, so a flag that removed it would leave the compile-time bound
   * standing over a value nothing bounds - a wrong answer rather than a slower one.
   */
  record GuardedDay(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public GuardedDay {
      requireInt("guardedDay", days);
      hash = hashOf(days);
    }

    public GuardedDay(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.GUARD_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code days + offset}, lane-wise, wrapping on overflow. Spark's {@code DateAdd} raises there,
   * so the compiler builds this node only where no wrapped day can be answered and a checked
   * {@link IntArith} elsewhere (VARKA-809). {@code offset} is a {@link LiteralSlot} for a foldable
   * day count, or a {@link ColumnRef} for an {@code IntegerType} column - a nullable one makes the
   * result's validity the AND of both children's, not just {@code days}' (see
   * {@code Slots.planWordRef}).
   */
  record AddDays(VarkaVectorIR days, VarkaVectorIR offset, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public AddDays {
      requireInt("addDays", days, offset);
      hash = hashOf(days, offset);
    }

    public AddDays(VarkaVectorIR days, VarkaVectorIR offset) { this(days, offset, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the add.
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.DAY_OFFSET, offset, "date_add's day offset"));
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), FILLS_NOTHING,
          restricted, LongNarrowReader.NONE);
    }
  }

  /** {@code days - offset}, lane-wise; the {@code DateSub} counterpart of {@link AddDays}. */
  record SubDays(VarkaVectorIR days, VarkaVectorIR offset, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public SubDays {
      requireInt("subDays", days, offset);
      hash = hashOf(days, offset);
    }

    public SubDays(VarkaVectorIR days, VarkaVectorIR offset) { this(days, offset, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the subtract.
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.DAY_OFFSET, offset, "date_sub's day offset"));
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), FILLS_NOTHING,
          restricted, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code end - start}, lane-wise, over two date operands - Spark's {@code DateDiff}.
   * Lane math is the same {@code isub} as {@link SubDays}; the difference is at the
   * Spark level, where the result is an {@code IntegerType} day count rather than a date, which
   * the compiler tracks per output so the evaluator allocates the right vector.
   */
  record DateDiff(VarkaVectorIR end, VarkaVectorIR start, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DateDiff {
      requireInt("dateDiff", end, start);
      hash = hashOf(end, start);
    }

    public DateDiff(VarkaVectorIR end, VarkaVectorIR start) { this(end, start, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // One lanewise op, the subtract.
      return new VarkaNodeProps(NEVER, false, STRICT, 1, getClass().getSimpleName(), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code dayofweek}: {@code floorMod(days + 4, 7) + 1}, Sunday = 1 -
   * computed as {@code (floorMod(days, 7) + 4) mod 7 + 1} so the offset can never overflow the
   * int days. An {@code IntegerType} output at the Spark level.
   */
  record DayOfWeek(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DayOfWeek {
      requireInt("dayOfWeek", days);
      hash = hashOf(days);
    }

    public DayOfWeek(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.DAY_OF_WEEK_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Spark's {@code weekday}: {@code floorMod(days + 3, 7)}, Monday = 0. */
  record WeekDay(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WeekDay {
      requireInt("weekDay", days);
      hash = hashOf(days);
    }

    public WeekDay(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.WEEK_DAY_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code extract(DAYOFWEEK_ISO FROM d)} / {@code date_part('DOW_ISO', d)}: Monday 1
   * to Sunday 7, which the analyzer spells {@code Add(WeekDay(d), Literal(1))}. One node rather
   * than a general integer add: the value cannot overflow (a constant one over {@code 0..6}),
   * and integer arithmetic over an output is not supported. The tail is {@link WeekDay}'s
   * plus one lanewise add, the same op that separates {@link DayOfWeek} from {@link WeekDay}.
   */
  record DayOfWeekIso(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DayOfWeekIso {
      requireInt("dayOfWeekIso", days);
      hash = hashOf(days);
    }

    public DayOfWeekIso(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.DAY_OF_WEEK_ISO_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code next_day(date, day_of_week)}: the first date strictly later than
   * {@code days} falling on the weekday {@code offset} names. {@code offset} is
   * {@code dayOfWeek - 1}, where {@code dayOfWeek} is the {@code [0, 6]} value
   * ({@code THURSDAY = 0 .. WEDNESDAY = 6}) {@code DateTimeUtils#getDayOfWeekFromString}
   * parses from the weekday argument - so {@code offset} itself ranges over {@code [-1, 5]},
   * not {@code [0, 6]}. A literal weekday resolves at compile time to a {@link LiteralSlot},
   * so one emitted class serves every weekday; a weekday column is a {@link ColumnRef} over
   * the int32 column the evaluator derives from the names before the kernel runs (
   * {@code WeekdayLeaf} ), and the lowering is the same either way.
   *
   * <p>The contract: for an {@code offset} in {@code [-1, 5]} the node is Spark's
   * {@code next_day} for {@code days} in
   * {@code [Integer.MIN_VALUE + 11, Integer.MAX_VALUE - 7]}. The lane computes in int32 and can
   * wrap below that range, where Spark computes in long, and Spark raises past its upper end.
   * The compiler admits an operand only inside it, and a generated tree must stay inside it to
   * be compared with Spark's arithmetic.
   */
  record NextDay(VarkaVectorIR days, VarkaVectorIR offset, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public NextDay {
      requireInt("nextDay", days, offset);
      hash = hashOf(days, offset);
    }

    public NextDay(VarkaVectorIR days, VarkaVectorIR offset) { this(days, offset, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.WEEKDAY, offset, "next_day's weekday"));
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.NEXT_DAY_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, restricted, LongNarrowReader.NONE);
    }
  }

  /**
   * The Thursday of the ISO week {@code days} falls in: {@code d + 3 - weekday0(d)}
   * with a Monday-based weekday, so {@code t} lies in {@code [d - 3, d + 3]} and is the day
   * whose calendar year and ordinal define the ISO week and week-based year. A day-typed
   * producer, not a {@link Chrono} member: it is the child the week tail's prefix runs over,
   * which is why it is a node of its own rather than a step inside {@link WeekOfYear} -
   * {@code Year} over the same node is {@code extract(YEAROFWEEK)}, sharing the
   * prefix. Costs {@code NextDay}'s mod-7 plus four ops.
   */
  record ThursdayOf(VarkaVectorIR days, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public ThursdayOf {
      requireInt("thursdayOf", days);
      hash = hashOf(days);
    }

    public ThursdayOf(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.THURSDAY_OF_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }
}
