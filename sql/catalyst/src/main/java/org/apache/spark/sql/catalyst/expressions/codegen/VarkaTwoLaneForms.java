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

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.DateAdd;
import org.apache.spark.sql.catalyst.expressions.DateSub;
import org.apache.spark.sql.catalyst.expressions.DivideYMInterval;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalDays;
import org.apache.spark.sql.catalyst.expressions.ExtractANSIIntervalSeconds;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.MultiplyYMInterval;
import org.apache.spark.sql.catalyst.expressions.RuntimeReplaceable;
import org.apache.spark.sql.catalyst.expressions.Signum;
import org.apache.spark.sql.catalyst.expressions.SubtractDates;
import org.apache.spark.sql.catalyst.expressions.SubtractTimestamps;
import org.apache.spark.sql.catalyst.expressions.TimeBucket;
import org.apache.spark.sql.catalyst.expressions.TimestampAdd;
import org.apache.spark.sql.catalyst.expressions.TimestampAddInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampAddYMInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampDiff;
import org.apache.spark.sql.catalyst.expressions.UnaryMinus;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTypes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * The date, time and interval forms that a projection leaves to the row path on an x86 host whose
 * 64-bit species have two lanes or fewer (VARKA-689): the never-slower gate timed each at 128 bits
 * and found the kernel itself behind, apart from the cost of handing its batch to a row consumer.
 *
 * <p>C2 compiles no mask of two 64-bit lanes on x86: a compare, a blend and the logic between masks
 * run as the Vector API's Java loops, which allocate. Every form here holds one, in a range guard,
 * a checked sum or a rounding, or stores a decimal by rearranges that fall back the same way.
 *
 * <p>The forms are named one by one in {@link Form}, since a mask alone does not decide: the row
 * path's own cost does. {@code ntz + dt} and {@code timestampadd} by a unit of time hold masks too
 * and win, because Spark's function for them costs more than the loops, so an entry that holds one
 * keeps its kernel whatever stands beside it ({@link #kept}). A form with no constant here fuses.
 * To let a form fuse again, delete its constant and its line in {@code VarkaTwoLaneFormsSuite}.
 */
final class VarkaTwoLaneForms {

  /** A refused form, by the expression that Spark's optimizer hands the compiler for it. */
  @SuppressWarnings("ImmutableEnumChecker") // The predicates are lambdas that keep no state.
  enum Form {
    /** {@code ym * x}; the {@code DOUBLE} column has a refusal of its own, which comes first. */
    YM_TIMES_FLOATING((e, _) ->
        e instanceof MultiplyYMInterval m && isFloating(m.num().dataType())),
    YM_OVER_FLOATING((e, _) ->
        e instanceof DivideYMInterval d && isFloating(d.num().dataType())),
    SIGNUM_DT((e, _) -> e instanceof Signum s && isDayTime(s.child().dataType())),
    NEGATED_DT((e, _) -> e instanceof UnaryMinus m && isDayTime(m.dataType())),
    /** Its {@code DECIMAL(8, 6)} is stored by rearranges of two vectors. */
    SECOND_OF_DT((e, _) -> e instanceof ExtractANSIIntervalSeconds),
    DATES_DIFFERENCE((e, _) -> e instanceof SubtractDates),
    DATE_AS_NTZ((e, _) -> e instanceof Cast c && VarkaTypes.isNtz(c.dataType())
        && DataTypes.DateType.equals(c.child().dataType())),
    BIGINT_AS_DAY_TIME((e, _) -> e instanceof Cast c && isDayTime(c.dataType())
        && DataTypes.LongType.equals(c.child().dataType())),
    BIGINT_AS_YEAR_MONTH((e, _) -> e instanceof Cast c
        && c.dataType() instanceof YearMonthIntervalType
        && DataTypes.LongType.equals(c.child().dataType())),
    /** An {@code INT} of a smaller unit than days cannot leave the long and has no guard. */
    INT_AS_DAYS((e, _) -> e instanceof Cast c
        && c.dataType() instanceof DayTimeIntervalType to
        && to.endField() == DayTimeIntervalType.DAY()
        && DataTypes.IntegerType.equals(c.child().dataType())),
    DT_AS_INT((e, _) -> narrowsDayTime(e, DataTypes.IntegerType)),
    DT_AS_SMALLINT((e, _) -> narrowsDayTime(e, DataTypes.ShortType)),
    TIME_FROM_MICROS((e, _) -> calls(e, "timeFromMicros")),
    TIME_FROM_MILLIS((e, _) -> calls(e, "timeFromMillis")),
    TIME_PLUS_DT((e, _) -> calls(e, "timeAddInterval")),
    /** The date is a literal here: any other declines by a reason of its own. */
    NTZ_OF_DATE_AND_TIME((e, _) -> calls(e, "makeTimestampNTZ")),
    MILLIS_OF_TIME_AS_INT((e, _) -> e instanceof Cast c
        && DataTypes.IntegerType.equals(c.dataType()) && raises(c.evalMode())
        && calls(c.child(), "timeToMillis")),
    HOUR_OF_TIME_PLUS((e, _) -> e instanceof Add a && raises(a.evalMode())
        && (calls(a.left(), "getHoursOfTime") || calls(a.right(), "getHoursOfTime"))),
    DATE_ADD_BIGINT((e, _) -> e instanceof DateAdd a && narrowsBigint(a.days())),
    DATE_SUB_BIGINT((e, _) -> e instanceof DateSub s && narrowsBigint(s.days())),
    DATE_PLUS_DAYS_OF_DT((e, _) -> e instanceof DateAdd a
        && a.days() instanceof ExtractANSIIntervalDays days
        && VarkaChronoCompiler.dayIntervalOffset(days).isEmpty()),
    NTZ_MINUS_YM((e, _) -> e instanceof TimestampAddYMInterval a
        && VarkaTypes.isNtz(a.timestamp().dataType())
        && a.interval() instanceof UnaryMinus),
    ADD_BIGINT_MONTHS((e, _) -> addsMonths(e, "MONTH", true)),
    ADD_BIGINT_QUARTERS((e, _) -> addsMonths(e, "QUARTER", true)),
    ADD_BIGINT_YEARS((e, _) -> addsMonths(e, "YEAR", true)),
    ADD_INT_QUARTERS((e, _) -> addsMonths(e, "QUARTER", false)),
    ADD_INT_YEARS((e, _) -> addsMonths(e, "YEAR", false)),
    BUCKET_OF_MONTHS((e, sink) -> bucketsNtz(e, sink)
        && ((TimeBucket) e).bucketSize().dataType() instanceof YearMonthIntervalType),
    /** A width that neither divides a day nor is whole days. */
    BUCKET_IN_A_WINDOW((e, sink) -> bucketsNtz(e, sink)
        && VarkaTimeCompiler.foldedQuantity(((TimeBucket) e).bucketSize())
            .filter(b -> DateTimeConstants.MICROS_PER_DAY % b != 0
                && b % DateTimeConstants.MICROS_PER_DAY != 0).isPresent()),
    /** From midnight a day's bucket has no guard, and was timed ahead. */
    BUCKET_OF_A_DAY_FROM_A_TIME((e, sink) -> bucketsNtz(e, sink)
        && VarkaTimeCompiler.foldedQuantity(((TimeBucket) e).bucketSize())
            .filter(b -> b == DateTimeConstants.MICROS_PER_DAY).isPresent()
        && VarkaTimeCompiler.foldedQuantity(((TimeBucket) e).originTs())
            .filter(o -> o != 0).isPresent()),
    HOURS_FROM_A_LITERAL("HOUR"),
    MONTHS_FROM_A_LITERAL("MONTH"),
    QUARTERS_FROM_A_LITERAL("QUARTER"),
    YEARS_FROM_A_LITERAL("YEAR");

    private final BiPredicate<Expression, DeclineSink> holds;
    /** Whether the form reads a time zone whose offset changes. */
    private final boolean zoned;

    Form(BiPredicate<Expression, DeclineSink> holds) {
      this.holds = holds;
      this.zoned = false;
    }

    /** {@code timestampdiff} by {@code unit} between a literal and a column. */
    Form(String unit) {
      this.holds = (e, _) -> e instanceof TimestampDiff d && unit.equalsIgnoreCase(d.unit())
          && (isLiteralAndColumn(d.startTimestamp(), d.endTimestamp())
              || isLiteralAndColumn(d.endTimestamp(), d.startTimestamp()))
          && !VarkaZoneCompiler.hasOneOffset(d.timeZoneId());
      this.zoned = true;
    }
  }

  private VarkaTwoLaneForms() {
  }

  /**
   * Why the projection entry {@code e}, compiled to {@code roots}, is the row path's at two long
   * lanes, or empty where its kernel stays. {@code mark} is the sink's {@link DeclineSink#usedMark}
   * from before the entry compiled.
   */
  static Optional<String> refusal(
      Expression e, List<VarkaVectorIR> roots, int mark, DeclineSink sink) {
    // The gate times no nanosecond timestamp, so an entry that reads one keeps its kernel.
    if (!sink.declinesTwoLaneChecks() || sink.usedSince(mark, VarkaFamily.NANOS)
        || formsOf(e, sink.usedSince(mark, VarkaFamily.ZONE), sink).isEmpty()
        // A kernel of the int lane has four of them, and a bare column computes nothing.
        || VarkaKernelPlan.of(roots, sink.options()).drive().bits() != 64
        || roots.stream().allMatch(r -> r instanceof ColumnRef)) {
      return Optional.empty();
    }
    return Optional.of(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON);
  }

  /**
   * The refused forms in the tree of {@code e}, none where it holds an operation that keeps its
   * kernel. {@code zoned} is whether the entry reads a time zone: the forms with no zone were timed
   * without one, and {@link VarkaZoneCompiler} declines the conversions that lose by themselves.
   */
  static Set<Form> formsOf(Expression e, boolean zoned, DeclineSink sink) {
    var found = EnumSet.noneOf(Form.class);
    return collect(e, zoned, sink, found) ? found : Set.of();
  }

  /** Adds the forms under {@code e} to {@code found}; false where an operation is kept. */
  private static boolean collect(
      Expression e, boolean zoned, DeclineSink sink, Set<Form> found) {
    if (e instanceof RuntimeReplaceable r) {
      return collect(r.replacement(), zoned, sink, found);
    }
    if (kept(e)) {
      return false;
    }
    for (Form form : Form.values()) {
      if (form.zoned == zoned && form.holds.test(e, sink)) {
        found.add(form);
      }
    }
    return operands(e).stream().allMatch(child -> collect(child, zoned, sink, found));
  }

  /**
   * The children of {@code e}, less the days of a date sum that the kernel reads as a bare
   * {@code INT} column, {@code d + CAST(i AS INTERVAL DAY)}: that cast has no long lane. The
   * analyzer makes {@code d - CAST(i AS INTERVAL DAY)} the same sum of the negated days.
   */
  private static List<Expression> operands(Expression e) {
    return switch (e) {
      case DateAdd a when VarkaChronoCompiler.dayIntervalOffset(
          a.days() instanceof UnaryMinus m ? m.child() : a.days()).isPresent() ->
          List.of(a.startDate());
      case DateSub s when VarkaChronoCompiler.dayIntervalOffset(s.days()).isPresent() ->
          List.of(s.startDate());
      default -> CollectionConverters.asJava(e.children());
    };
  }

  /** Whether {@code e} costs Spark's row path more than the masks cost a kernel. */
  private static boolean kept(Expression e) {
    return e instanceof TimestampAddInterval || e instanceof SubtractTimestamps
        || (e instanceof TimestampAdd a && !VarkaChronoCompiler.isMonthUnit(a.unit()))
        || calls(e, "timeTrunc") || calls(e, "timeDiff") || calls(e, "timeToSeconds");
  }

  /** Whether {@code e} is the {@code TIME} function that Spark runs as {@code function}. */
  private static boolean calls(Expression e, String function) {
    Expression run = e instanceof RuntimeReplaceable r ? r.replacement() : e;
    return run instanceof StaticInvoke si && si.functionName().equals(function)
        && VarkaTimeCompiler.isTimeTarget(si);
  }

  /** {@code mode} is an {@code EvalMode.Value}, whose class Java cannot name. */
  private static boolean raises(Object mode) {
    return VarkaNodeCompiler.overflowOf(mode) == Overflow.FAIL;
  }

  private static boolean isDayTime(DataType t) {
    return t instanceof DayTimeIntervalType;
  }

  private static boolean isFloating(DataType t) {
    return DataTypes.DoubleType.equals(t) || DataTypes.FloatType.equals(t);
  }

  /**
   * Whether {@code e} casts an interval of a unit under a day to {@code to}, raising where it does
   * not fit. A {@code try_cast} keeps its kernel: Spark throws and catches an error for its null.
   */
  private static boolean narrowsDayTime(Expression e, DataType to) {
    return e instanceof Cast c && to.equals(c.dataType())
        && c.child().dataType() instanceof DayTimeIntervalType from
        && from.endField() != DayTimeIntervalType.DAY()
        && VarkaNodeCompiler.overflowOf(c.evalMode()) != Overflow.NULL;
  }

  /** Under LEGACY the cast wraps, with no guard. */
  private static boolean narrowsBigint(Expression days) {
    return days instanceof Cast c && raises(c.evalMode())
        && DataTypes.LongType.equals(c.child().dataType());
  }

  /**
   * Whether {@code e} is {@code timestampadd} by {@code unit} over a {@code TIMESTAMP_NTZ}, of a
   * count that is an {@code INT} or, where {@code bigint} is true, one read at the long lane: a
   * {@code BIGINT}, and a {@code SMALLINT} or a {@code TINYINT}, which Spark widens to one.
   */
  private static boolean addsMonths(Expression e, String unit, boolean bigint) {
    return e instanceof TimestampAdd a && unit.equalsIgnoreCase(a.unit())
        && VarkaTypes.isNtz(a.timestamp().dataType()) && !a.quantity().foldable()
        && bigint != (a.quantity() instanceof Cast c
            && DataTypes.IntegerType.equals(c.child().dataType()));
  }

  /**
   * Whether {@code e} is a {@code time_bucket} of a {@code TIMESTAMP_NTZ} on a host without
   * AVX512DQ: with it a bucket was timed ahead of the row path, its masks and all (VARKA-790).
   */
  private static boolean bucketsNtz(Expression e, DeclineSink sink) {
    return e instanceof TimeBucket b && VarkaTypes.isNtz(b.ts().dataType())
        && VarkaTimeCompiler.conversionsFallBack(sink);
  }

  private static boolean isLiteralAndColumn(Expression literal, Expression column) {
    return literal instanceof Literal && !(column instanceof Literal)
        && column.children().isEmpty();
  }
}
