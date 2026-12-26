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
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.OWN;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.Validity.STRICT;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.hashOf;

import java.util.List;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.ThursdayOf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaNodeProps.LongNarrowReader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Chrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.TruncLevel;

/**
 * The IR's chrono nodes. A namespace for them in the package, not a type of the IR: each is a
 * {@link VarkaVectorIR}, listed in its `permits`.
 */
public interface VarkaChronoNodes {

  /**
   * {@code date +- INTERVAL n MONTH/YEAR} and {@code add_months(date, n)}: month
   * arithmetic over a decomposed date, then Hinnant's {@code days_from_civil} recompose -
   * {@link VarkaChrono#daysFromCivil} is the scalar twin. {@code months} carries the (possibly
   * negative) month count as a {@link LiteralSlot} for a foldable count, or a {@link ColumnRef} for
   * an {@code IntegerType} column - the same widening
   * {@link AddDays#offset} has, with a runtime range guard on the count in place of the
   * literal's compile-time bound. Not a member of {@link Chrono} - it decomposes a date into fields
   * <i>and</i> recomposes one, roughly twice a {@link Chrono} node's cost - but the emitter
   * treats it identically for weighing and guarding, since both concerns are about "does this
   * node run a civil-from-days decomposition", which this one does.
   */
  record AddMonths(VarkaVectorIR days, VarkaVectorIR months, int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public AddMonths {
      requireInt("addMonths", days, months);
      hash = hashOf(days, months);
    }

    public AddMonths(VarkaVectorIR days, VarkaVectorIR months) { this(days, months, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.MONTH_COUNT, months, "add_months' month count"));
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.ADD_MONTHS_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, restricted, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code make_date(year, month, day)}: a date built from three int lanes,
   * each a column or a literal. The first node with three value children and the first whose
   * result is null for non-null inputs: an invalid month or day is a null output when
   * {@code failOnError} is false and a declined batch (the row engine raises Spark's error)
   * when it is true, and a year outside {@link VarkaChrono#MAKE_DATE_MIN_YEAR}..
   * {@link VarkaChrono#MAKE_DATE_MAX_YEAR} declines in both modes. The flag is a record
   * component because it selects which code is emitted - two modes are two shapes -
   * on {@link TruncDate}'s precedent. Not a {@link Chrono} member: it recomposes, like
   * {@link AddMonths}, but decomposes nothing.
   */
  record MakeDate(VarkaVectorIR year, VarkaVectorIR month, VarkaVectorIR day, boolean failOnError,
      int hash) implements VarkaVectorIR {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public MakeDate {
      requireInt("makeDate", year, month, day);
      hash = hashOf(year, month, day, failOnError);
    }

    public MakeDate(VarkaVectorIR year, VarkaVectorIR month, VarkaVectorIR day,
        boolean failOnError) {
      this(year, month, day, failOnError, 0);
    }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      // Its word is computed from the values: an invalid date is null, or fails.
      return new VarkaNodeProps(NEVER, false, OWN, VarkaEmitBudget.MAKE_DATE_WEIGHT,
          getClass().getSimpleName() + (failOnError ? "/ansi" : "/null"), FILLS_NOTHING,
          RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code year}: the proleptic Gregorian year of a date, as
   * {@code LocalDate#getYear} gives it. An {@code IntegerType} output at the Spark level.
   *
   * <p>The calendar nodes below are unlike every other node here in one way worth naming:
   * each expands to thirty-odd lane ops or more rather than one or two, because there is no
   * vector divide and a civil-from-days decomposition is mostly division. {@link VarkaChrono}
   * holds the arithmetic and the constants; {@link VarkaLoopEmitter} weighs these nodes
   * accordingly when it partitions outputs into loop methods: siblings over one date share a
   * method and run the decomposition once between them, and anything else keeps a
   * calendar node in a method of its own.
   *
   * <p>The sharing is below the node level. Two calendar fields of the same date are two nodes,
   * and the emitter shares the thirty-odd ops in the middle of both their emissions as a
   * fragment keyed on the date, without the IR naming a multi-value node for it.
   */
  record Year(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Year {
      requireInt("year", days);
      hash = hashOf(days);
    }

    public Year(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaEmitBudget.CHRONO_PREFIX_WEIGHT + VarkaEmitBudget.YEAR_TAIL_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Spark's {@code month}, 1-12; see {@link Year} for what the node costs and why. */
  record Month(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Month {
      requireInt("month", days);
      hash = hashOf(days);
    }

    public Month(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaEmitBudget.CHRONO_PREFIX_WEIGHT + VarkaEmitBudget.MONTH_TAIL_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Spark's {@code dayofmonth}, 1-31; see {@link Year}. */
  record DayOfMonth(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DayOfMonth {
      requireInt("dayOfMonth", days);
      hash = hashOf(days);
    }

    public DayOfMonth(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaEmitBudget.CHRONO_PREFIX_WEIGHT + VarkaEmitBudget.DAY_OF_MONTH_TAIL_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /** Spark's {@code quarter}, 1-4 - the month's own division by three; see {@link Year}. */
  record Quarter(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public Quarter {
      requireInt("quarter", days);
      hash = hashOf(days);
    }

    public Quarter(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT,
          VarkaEmitBudget.CHRONO_PREFIX_WEIGHT + VarkaEmitBudget.QUARTER_TAIL_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code dayofyear}, 1-365 or 1-366: the January-based day of year, one comparison
   * away from the March-based {@code doy} {@link VarkaChrono} already computes; see
   * {@link Year} for what the node costs and why.
   */
  record DayOfYear(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public DayOfYear {
      requireInt("dayOfYear", days);
      hash = hashOf(days);
    }

    public DayOfYear(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.DAY_OF_YEAR_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code last_day}: the last date of the month {@code days} falls in - a
   * {@link org.apache.spark.sql.types.DateType} output, unlike {@link Year}'s three siblings,
   * which all return an int. See {@link Year} for what a chrono node costs and why.
   */
  record LastDay(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public LastDay {
      requireInt("lastDay", days);
      hash = hashOf(days);
    }

    public LastDay(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.LAST_DAY_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code trunc(date, fmt)} at its three date levels: the first day of the
   * year, month or quarter {@code days} falls in - a {@link org.apache.spark.sql.types.DateType}
   * output like {@link LastDay}'s. The level is a record component rather than a literal slot
   * because it selects which code is emitted, not which value is used: two levels are two
   * shapes, and the shape hash must tell them apart. {@link Compare}'s {@link CompareOp} is the
   * precedent. See {@link Year} for what a chrono node costs and why.
   */
  record TruncDate(VarkaVectorIR days, TruncLevel level, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public TruncDate {
      requireInt("truncDate", days);
      hash = hashOf(days, level);
    }

    public TruncDate(VarkaVectorIR days, TruncLevel level) { this(days, level, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      int weight = switch (level) {
        case MONTH -> VarkaEmitBudget.TRUNC_MONTH_WEIGHT;
        case YEAR -> VarkaEmitBudget.TRUNC_YEAR_WEIGHT;
        case QUARTER -> VarkaEmitBudget.TRUNC_QUARTER_WEIGHT;
      };
      return new VarkaNodeProps(NEVER, false, STRICT, weight,
          getClass().getSimpleName() + '/' + level,
          FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }

  /**
   * {@code trunc(date, fmt)} with a format <i>column</i>: {@code level} is a
   * {@link ColumnRef} to the int32 column the evaluator derives per batch from the strings
   * ({@code TruncLevelLeaf}), holding {@code DateTimeUtils.parseTruncLevel}'s own code - 6
   * ({@code WEEK}) to 9 ({@code YEAR}) - in every valid lane and a null lane elsewhere. The
   * row picks its period after the fact, so the tail computes all four results off one prefix
   * and one mod-7 and blends on the level: roughly the three literal tails plus the week's,
   * which is why this is a separate node from {@link TruncDate} rather than a fourth level of
   * it, and why a literal format keeps compiling to the literal node. The output's validity
   * is the AND of both inputs', so a null or unrecognised format nulls the row exactly as the
   * row engine's NULL does. A {@link Chrono} member like {@link TruncDate}; its decomposed
   * child is {@code days}.
   */
  record TruncDateDynamic(VarkaVectorIR days, VarkaVectorIR level, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public TruncDateDynamic {
      requireInt("truncDateDynamic", days, level);
      hash = hashOf(days, level);
    }

    public TruncDateDynamic(VarkaVectorIR days, VarkaVectorIR level) { this(days, level, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      var restricted = List.of(new VarkaOperandPosition.Restricted(
          VarkaOperandPosition.TRUNC_LEVEL, level, "trunc's level"));
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.TRUNC_DYNAMIC_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, restricted, LongNarrowReader.NONE);
    }
  }

  /**
   * Spark's {@code weekofyear}: the ISO-8601 week of {@code days}, 1 to 53. The
   * lowering is {@code (dayOfYear - 1) / 7 + 1} over the January day of year, which is the
   * ISO week exactly when {@code days} is the Thursday of its week - so the emitter requires
   * the child to be a {@link ThursdayOf}, and the compiler only ever builds the pair
   * {@code WeekOfYear(ThursdayOf(d))}. The node's meaning is the definition, not the
   * lowering: the reference oracle is {@code IsoFields.WEEK_OF_WEEK_BASED_YEAR} of the child's
   * value. See {@link Year} for what a chrono node costs and why.
   */
  record WeekOfYear(VarkaVectorIR days, int hash) implements Chrono {
    @Override public String toString() { return VarkaVectorIR.boundedToString(this); }
    public WeekOfYear {
      requireInt("weekOfYear", days);
      hash = hashOf(days);
    }

    public WeekOfYear(VarkaVectorIR days) { this(days, 0); }
    @Override public int hashCode() { return hash; }

    @Override
    public VarkaNodeProps props() {
      return new VarkaNodeProps(NEVER, false, STRICT, VarkaEmitBudget.WEEK_OF_YEAR_WEIGHT,
          getClass().getSimpleName(), FILLS_NOTHING, RESTRICTS_NOTHING, LongNarrowReader.NONE);
    }
  }
}
