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

import java.time.LocalDate;
import java.util.IdentityHashMap;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Least;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfMonth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.LastDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Month;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Quarter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDateDynamic;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.WeekOfYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.AddDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DateDiff;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeek;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.DayOfWeekIso;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.GuardedDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.NextDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.SubDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.ThursdayOf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.WeekDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.BoundedDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.Fma;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaValueRange.Range;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;

/**
 * The compile-time value-range analysis over the IR: one traversal, with the compiler's two
 * questions as queries on it.
 *
 * <p>The compiler asks {@link #range} for a node and reads the {@link Range} it returns to
 * decide two things. For a calendar node - {@code year}, {@code last_day}, {@code add_months}
 * and the rest of the {@link VarkaVectorIR.Chrono} family - whether the epoch day it will
 * decompose can leave {@code [VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS]},
 * the range the civil-from-days lowering is exact in; if it cannot, the node fuses with no
 * per-lane check. For a checked int operation ({@code ANSI} or {@code try_} arithmetic) whether
 * the result can leave int32; if it cannot, the check comes off.
 *
 * <p><b>Kind.</b> The IR says which lane a node is on and nothing else about its type: a
 * {@link ColumnRef} is an ordinal and a lane width, and
 * {@link Greatest}, {@link Least} and {@link IfElse} are the same node whether they hold epoch
 * days or ints. So the query says what it is asking about, and {@link Kind#INT} asks for a
 * node's integer value on its own lane, the int lane's or the long lane's. Under
 * {@link Kind#DAY} a column is
 * the column bound, {@code [CONTRACT_MIN_DAYS, CONTRACT_MAX_DAYS]} - checked per batch wherever
 * an answer rests on it, see {@link #CONTRACT} - and a hull node
 * is the hull of its branches; under {@link Kind#INT} a column is unknown and so is a hull. The
 * parent decides the child's kind: both {@link DateDiff} operands and every {@code days()} child
 * are days, both {@link IntArith} operands and {@link IntNeg}'s child are ints, and a hull node
 * passes its own kind down. A node asked for the kind it does not produce answers
 * {@link VarkaValueRange#UNKNOWN}, as does a node on any lane but the int and the long ones.
 *
 * <p><b>The long lane</b> (VARKA-104) is answered for {@code INT} only and has no contract: a
 * {@code bigint} column is unknown, so a checked operation over one keeps its check. What it
 * bounds is a tree whose every leaf is bounded - a long literal, read from the long table of
 * {@link Literals}, a widened int, at most the int range, and a {@link GuardedRange}'s own bounds.
 * Its saturation is the lattice's own: an interval operation that would leave the {@code long}
 * answers unknown, so a bounded long range is a set of values no lane wrapped to reach, and an
 * operation whose candidate range is bounded cannot overflow the long lane.
 *
 * <p><b>Policy.</b> A column-driven day offset ({@code date_add(d, i)} with a column {@code i})
 * is bounded only by the runtime guard a calendar consumer above it arms, which declines a batch
 * whose lane leaves the narrowed range. Under {@link GuardPolicy#ARMED} such a producer answers
 * that range; under {@link GuardPolicy#NONE} - the policy a {@code datediff} asks with, since it
 * is not a calendar node and arms nothing - it answers unknown. A calendar consumer re-arms the
 * policy for its own subtree whatever the caller's policy was, so a producer under a
 * {@code last_day} inside a {@code datediff} is still bounded.
 *
 * <p><b>Under {@code INT} a literal and a calendar field answer intervals symmetric about
 * zero</b>, {@code [-m, m]}. Over such operands interval arithmetic is magnitude arithmetic: a
 * sum bounds as the sum of magnitudes, a product as their product. The hull nodes stay unknown.
 * Both are looser than interval arithmetic could be and are registered as debt. Other producers
 * answer asymmetric intervals - a {@link GuardedRange}'s own bounds, a {@link BoundedDivide}'s
 * {@code [0, q]}, a {@link BitCount}'s {@code [0, 64]}, a {@link CondValue}'s {@code [0, 1]}, a
 * narrow column's type range - so a tree over one is asymmetric too, and the arithmetic arms are
 * the lattice's general operations, which {@code range_analysis.smt2} proves over two general
 * intervals (VARKA-281).
 *
 * <p><b>An int-lane interval may leave int32</b>, where a wrapping sum or product is under it.
 * The lane then holds not the value but its residue modulo {@code 2^32}. Addition, subtraction,
 * multiplication and negation keep that residue, so their intervals still account for the lane.
 * Division does not: the quotient of a wrapped lane can lie anywhere the int lane's quotients do,
 * so an arm that divides must not take such an interval's ends. Nor does overflow: whether an
 * operation overflows depends on the values its operands' lanes hold, so {@link
 * #operationMagnitude} reads a wrapped operand as any int.
 *
 * <p>The switch over the sealed IR is exhaustive, so a node type without a transfer function
 * does not compile - which is the protection the two traversals this replaces did not have. The
 * literal tables cross in as functions from slot index to value ({@link Literals}) and are read
 * at call time, never snapshotted: the compiler's tables grow as compilation proceeds and are
 * truncated on every decline.
 */
public final class VarkaRangeAnalysis {

  private VarkaRangeAnalysis() {}

  /**
   * The compiler's two literal tables as the analysis reads them: a slot of a lane of 32 bits or
   * fewer indexes {@code ints}, a long-lane slot {@code longs}, which answers empty where the
   * caller has no long table. Two accessors rather than one widened, so that a long slot index
   * can never be read through the int table, whose slot of the same index holds another value.
   */
  public record Literals(IntUnaryOperator ints, IntFunction<OptionalLong> longs) {

    /** The int table alone: every long slot reads as unknown. */
    public static Literals intsOnly(IntUnaryOperator ints) {
      return new Literals(ints, slot -> OptionalLong.empty());
    }
  }

  /** What a query asks about: epoch days or integer values. */
  public enum Kind { DAY, INT }

  /** Whether a calendar consumer above the queried node has armed the producer guards. */
  public enum GuardPolicy { ARMED, NONE }

  /**
   * The column bound: the range a bare date column is read as, 0001-01-01 to 9999-12-31. It is
   * not a fact about the data - Spark stores any int32 day count, and a cached column can hold
   * one - but a check: an answer that rests on it reports the column, the compiler notes the bound
   * against that input, and {@link #guardColumns} wraps the column in a {@link GuardedRange} over
   * it, so the kernel declines a batch holding a day outside it to the row engine, a day stored
   * under a null row included ({@code Analysis.guardsStoredValues}, VARKA-379).
   * Until VARKA-379 it was assumed and never checked, and a calendar field over a cached column
   * holding a far day was served wrong.
   */
  public static final Range CONTRACT =
      VarkaValueRange.of(VarkaChrono.CONTRACT_MIN_DAYS, VarkaChrono.CONTRACT_MAX_DAYS);

  /** What a caller that does not act on the columns an answer rests on passes for them. */
  public static final IntConsumer NO_COLUMNS = slot -> { };

  /**
   * Every value an int lane holds: what a widened int is on the long lane, and what an int-lane
   * operand is read as where its exact value matters and its interval leaves the lane.
   */
  static final Range INT_RANGE = VarkaValueRange.of(Integer.MIN_VALUE, Integer.MAX_VALUE);

  /** The range a guarded day producer's own result is held to, and {@link GuardedDay}'s. */
  public static final Range NARROW =
      VarkaValueRange.of(VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS);

  /** The dates {@code make_date} publishes: the whole calendar years of the narrow range. */
  public static final Range MAKE_DATE = VarkaValueRange.of(
      LocalDate.of(VarkaChrono.MAKE_DATE_MIN_YEAR, 1, 1).toEpochDay(),
      LocalDate.of(VarkaChrono.MAKE_DATE_MAX_YEAR, 12, 31).toEpochDay());

  // --- The rules' own constants, named so that their proofs render from them (VARKA-281) ------

  /**
   * How far a calendar rule lets a node's day lie from its child's, as a closed interval of day
   * counts. The transfer functions below apply one with {@link #over}; {@code VarkaProofFiles}
   * renders {@code range_calendar.smt2}'s obligations and {@code VarkaRangeRulesSuite}'s sweep
   * from the same constants, so a bound cannot be proven at one value and applied at another.
   */
  record Shift(long lo, long hi) {
    Shift {
      if (lo > hi) {
        throw VarkaErrors.illegalArgument("an empty shift [" + lo + ", " + hi + "]");
      }
    }

    /** The child's interval moved by this shift. */
    Range over(Range child) {
      return child.shift(lo, hi);
    }
  }

  /** {@code next_day} lands one to seven days on. */
  static final Shift NEXT_DAY_SHIFT = new Shift(1, 7);

  /** The Thursday of a day's Monday-based week is at most three days away either way. */
  static final Shift THURSDAY_SHIFT = new Shift(-3, 3);

  /** {@code last_day}: the last day of the month is the day itself or up to 30 days on. */
  static final Shift LAST_DAY_SHIFT = new Shift(0, 30);

  /**
   * A truncated date is its input or an earlier day of the same period: at most 365 back, the
   * 31st of December of a leap year truncated to its year. The level-column form has the same
   * bound, its week result at most six days back.
   */
  static final Shift TRUNC_SHIFT = new Shift(-365, 0);

  /** A local time and its instant are an offset apart, at most 18 hours either way. */
  static final Shift ZONE_SHIFT =
      new Shift(-VarkaBatchArgs.MAX_OFFSET_MICROS, VarkaBatchArgs.MAX_OFFSET_MICROS);

  /**
   * The least day an NTZ value's date is held to under a calendar node: {@link
   * VarkaChrono#NARROW_MIN_DAYS} moved up by the widest downward shift a calendar node makes
   * ({@link #TRUNC_SHIFT}'s 365 days), so the shifted day stays inside the narrowed range.
   */
  public static final int NTZ_MIN_DAYS =
      (int) (VarkaChrono.NARROW_MIN_DAYS - TRUNC_SHIFT.lo());

  /** The shortest and the longest month: what one month of {@code add_months} moves a day by. */
  static final int MONTH_DAYS_MIN = 28;
  static final int MONTH_DAYS_MAX = 31;

  /**
   * The largest value each calendar field can take, which is the magnitude the {@code INT} query
   * answers for it; {@code year}'s is {@link VarkaChrono#YEAR_FIELD_MAGNITUDE}, derived from the
   * admitted day range.
   */
  static final int MONTH_MAGNITUDE = 12;
  static final int DAY_OF_MONTH_MAGNITUDE = 31;
  static final int QUARTER_MAGNITUDE = 4;
  static final int DAY_OF_YEAR_MAGNITUDE = 366;
  static final int WEEK_OF_YEAR_MAGNITUDE = 53;
  static final int DAY_OF_WEEK_MAGNITUDE = 7;
  static final int WEEK_DAY_MAGNITUDE = 6;

  /**
   * The range of {@code node}'s value, asked for {@code kind}, under {@code policy}, reading
   * literal slots through {@code literals}, and reporting to {@code columns} the kernel input
   * slot of every date column whose {@link #CONTRACT} the answer rests on. A caller that acts on
   * the answer - admits a calendar node, removes an overflow check - must have each reported
   * column checked against {@link #CONTRACT} per batch ({@link #guardColumns}), or the answer is
   * an assumption. A column the answer does not rest on is not reported: one under a
   * {@link GuardedDay}, or under a column-offset day shift, whose own result the producer guard
   * checks. That guard is the one this analysis cannot see the absence of: the reference
   * configuration {@code guardDayProducers=false} removes it and computes such a lane wrongly
   * rather than declining it, by design ({@link VarkaEmitOptions#guardDayProducers}).
   */
  public static Range range(VarkaVectorIR node, Kind kind, GuardPolicy policy,
      IntUnaryOperator literals, IntConsumer columns) {
    return range(node, kind, policy, Literals.intsOnly(literals), columns);
  }

  /** {@link #range(VarkaVectorIR, Kind, GuardPolicy, IntUnaryOperator, IntConsumer)} over both
   * literal tables, the form that ranges the long lane's literals. */
  public static Range range(VarkaVectorIR node, Kind kind, GuardPolicy policy,
      Literals literals, IntConsumer columns) {
    // A narrow column holds its type's values by representation, null rows included, so its
    // range is the type's and rests on no per-batch check: what a cast of it to INT carries into
    // the int lane, where it rules out the overflow of `CAST(y AS INT) * CAST(y2 AS INT)` for both
    // narrow types (32768^2 < 2^31). Only the column: narrow arithmetic is not ranged here, which
    // is what keeps a checked narrow operation's check ({@code VarkaNodeCompiler.arithOver}).
    if (node instanceof ColumnRef c && kind == Kind.INT && c.lane().isNarrow()) {
      return VarkaValueRange.of(c.lane().minValue(), c.lane().maxValue());
    }
    // Another lane has neither of the two things this analysis reads: the epoch-day contract is
    // an int32 statement, and its values have no table here. Answering UNKNOWN is the safe
    // direction - it keeps every guard the caller would otherwise elide. The long lane is asked
    // for its integer value only, with no contract: its column is unknown below, as an int
    // column is, and its literals are read from their own table.
    if (node.laneType() != VarkaVectorIR.LaneType.INT
        && (node.laneType() != VarkaVectorIR.LaneType.LONG || kind != Kind.INT)) {
      return VarkaValueRange.UNKNOWN;
    }
    return switch (node) {
      // A decimal's unscaled words are long-lane values this analysis has no table or contract
      // for, so they are unknown.
      case DecimalColumn c -> VarkaValueRange.UNKNOWN;
      case VarkaLeafNodes.DecimalWord c -> VarkaValueRange.UNKNOWN;
      case VarkaLeafNodes.DecimalPair c -> VarkaValueRange.UNKNOWN;
      case WidenDecimal n -> VarkaValueRange.UNKNOWN;
      case VarkaDecimalNodes.InterleaveDecimal n -> VarkaValueRange.UNKNOWN;
      // A day column is the column bound, which the answer rests on: the caller that relies on
      // the answer has the kernel check it per batch (`columns` names the column to it).
      case ColumnRef c -> {
        if (kind != Kind.DAY) {
          yield VarkaValueRange.UNKNOWN;
        }
        columns.accept(c.ordinal());
        yield CONTRACT;
      }
      // A long literal is its point: the long lane's arithmetic is interval arithmetic, with no
      // magnitude rule to reproduce.
      case LiteralSlot s when s.lane() == VarkaVectorIR.LaneType.LONG -> {
        OptionalLong v = literals.longs().apply(s.index());
        yield v.isPresent() ? VarkaValueRange.point(v.getAsLong()) : VarkaValueRange.UNKNOWN;
      }
      case LiteralSlot s -> {
        long v = literals.ints().applyAsInt(s.index());
        yield kind == Kind.DAY ? VarkaValueRange.point(v) : VarkaValueRange.symmetric(Math.abs(v));
      }
      case AddDays n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN
          : dayShift(n.days(), n.offset(), 1, policy, literals, columns);
      case SubDays n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN
          : dayShift(n.days(), n.offset(), -1, policy, literals, columns);
      case NextDay n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN
          : NEXT_DAY_SHIFT.over(range(n.days(), Kind.DAY, policy, literals, columns));
      case ThursdayOf n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN
          : THURSDAY_SHIFT.over(range(n.days(), Kind.DAY, policy, literals, columns));
      case AddMonths n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN
          : addMonths(n, literals, columns);
      // The calendar consumers re-arm the guards below them: their child is asked under ARMED.
      case LastDay n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN
          : LAST_DAY_SHIFT.over(range(n.days(), Kind.DAY, GuardPolicy.ARMED, literals, columns));
      case TruncDate n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN
          : TRUNC_SHIFT.over(range(n.days(), Kind.DAY, GuardPolicy.ARMED, literals, columns));
      case TruncDateDynamic n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN
          : TRUNC_SHIFT.over(range(n.days(), Kind.DAY, GuardPolicy.ARMED, literals, columns));
      case VarkaZoneNodes.ToLocal n -> kind != Kind.INT ? VarkaValueRange.UNKNOWN
          : ZONE_SHIFT.over(range(n.instant(), Kind.INT, policy, literals, columns));
      case VarkaZoneNodes.ToInstant n -> kind != Kind.INT ? VarkaValueRange.UNKNOWN
          : ZONE_SHIFT.over(range(n.local(), Kind.INT, policy, literals, columns));
      case VarkaZoneNodes.ToInstantKept n -> kind != Kind.INT ? VarkaValueRange.UNKNOWN
          : ZONE_SHIFT.over(range(n.local(), Kind.INT, policy, literals, columns));
      // make_date publishes only whole years of the narrow range; a year outside declines the
      // batch before any consumer sees it, so its operands are not asked.
      case MakeDate n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN : MAKE_DATE;
      // Whatever the child's interval was, what leaves a GuardedDay is inside the range its
      // check enforces: a lane outside is reported and the batch recomputed on the row engine.
      case GuardedDay n -> kind != Kind.DAY ? VarkaValueRange.UNKNOWN : NARROW;
      // A range guard's own bounds are what leaves it, whatever the child was - the same
      // promise the day guard makes, with the bounds the node names - asked as days (a date
      // column guarded by the column bound, VARKA-379) or as ints, on the int lane and the long
      // one alike; the popcount's bound below is the int lane's alone.
      // Under a NULL guard the bounds hold on live lanes only: a lane outside them is null and
      // keeps its value, which a consumer's validity hides and a guard's word AND excludes.
      // At a floating lane the bounds are IEEE bits, which bound no integer.
      case GuardedRange n when n.laneType().isFloating() -> VarkaValueRange.UNKNOWN;
      case GuardedRange n -> VarkaValueRange.of(n.lo(), n.hi());
      // A conversion with a floating side: the lattice tracks no floating value (VARKA-343).
      case ConvertLane _, ReinterpretLane _ -> VarkaValueRange.UNKNOWN;
      // A sign extension keeps every value, so an int widened to the long lane is in the int
      // range whatever its child is, and in the child's own range where that fits the int lane:
      // an int interval past it may hold a value the int lane wrapped, which the widening
      // carries over as it is. What a long-lane consumer such as a checked sum or a division by
      // a constant needs to know of its operand.
      case WidenLane n when n.laneType() == VarkaVectorIR.LaneType.LONG
          && n.child().laneType() == VarkaVectorIR.LaneType.INT -> {
        Range child = range(n.child(), Kind.INT, policy, literals, columns);
        yield child.fitsInt() ? child : INT_RANGE;
      }
      case WidenLane n -> kind != Kind.INT ? VarkaValueRange.UNKNOWN
          : range(n.child(), Kind.INT, policy, literals, columns);
      // A 32-bit value computed in the long lane, whose ranges this lattice does not track, bar
      // one: the popcount of a bigint, at most 64, which truncation leaves as it is.
      case NarrowLane n -> kind == Kind.INT && n.child() instanceof BitCount
          ? VarkaValueRange.of(0, Long.SIZE) : VarkaValueRange.UNKNOWN;
      case Greatest n -> hull(n.left(), n.right(), kind, policy, literals, columns);
      case Least n -> hull(n.left(), n.right(), kind, policy, literals, columns);
      case IfElse n -> hull(n.thenNode(), n.elseNode(), kind, policy, literals, columns);
      case DateDiff n -> kind != Kind.INT ? VarkaValueRange.UNKNOWN
          : dateDiff(n, literals, columns);
      // The calendar fields, over a day the compiler has admitted: the child is not asked. The
      // year bound is the widest year over the whole admitted range, not only the guard's own
      // ceiling (VarkaChrono.YEAR_FIELD_MAGNITUDE says why the two differ).
      case Year n -> field(kind, VarkaChrono.YEAR_FIELD_MAGNITUDE);
      case Month n -> field(kind, MONTH_MAGNITUDE);
      case DayOfMonth n -> field(kind, DAY_OF_MONTH_MAGNITUDE);
      case Quarter n -> field(kind, QUARTER_MAGNITUDE);
      case DayOfYear n -> field(kind, DAY_OF_YEAR_MAGNITUDE);
      case WeekOfYear n -> field(kind, WEEK_OF_YEAR_MAGNITUDE);
      case DayOfWeek n -> field(kind, DAY_OF_WEEK_MAGNITUDE);
      case DayOfWeekIso n -> field(kind, DAY_OF_WEEK_MAGNITUDE);
      case WeekDay n -> field(kind, WEEK_DAY_MAGNITUDE);
      case IntArith n -> kind != Kind.INT ? VarkaValueRange.UNKNOWN
          : arith(n, policy, literals, columns);
      case IntNeg n -> kind != Kind.INT || n.abs() ? VarkaValueRange.UNKNOWN
          : range(n.child(), Kind.INT, policy, literals, columns).neg();
      // The node truncates, as divideBy's `/` does, so a bounded dividend gives a bounded
      // quotient and an unknown one stays unknown. An int interval past int32 is not the
      // dividend's: the lane under it has wrapped, and division does not keep the residue, so the
      // quotient is that of any int. The long lane needs no such step: the lattice saturates to
      // unknown rather than leave the long, and it is exact under the dividend bound its caller
      // proved.
      case ConstDivide n when kind == Kind.INT -> {
        Range child = range(n.child(), Kind.INT, policy, literals, columns);
        yield (n.laneType() == VarkaVectorIR.LaneType.INT ? onIntLane(child) : child)
            .divideBy(n.divisor());
      }
      case ConstDivide n -> VarkaValueRange.UNKNOWN;
      // The bound is the node's contract, so the quotient's range follows from it alone.
      case BoundedDivide n -> kind != Kind.INT ? VarkaValueRange.UNKNOWN
          : VarkaValueRange.of(0, (n.bound() - 1) / n.divisor());
      // The lattice tracks no bitwise rule: a mask or a shift moves a value anywhere in the
      // lane, so a node over one keeps whatever overflow check it has.
      case BitOp n -> VarkaValueRange.UNKNOWN;
      // A remainder is smaller than its divisor, but the lattice keeps no rule for it yet: a
      // node over one keeps whatever check it has (VARKA-30).
      case VarkaDivisionNodes.IntDivide n -> VarkaValueRange.UNKNOWN;
      case VarkaDivisionNodes.PairRemainder n -> VarkaValueRange.UNKNOWN;
      // At most 59, but it is read through a NarrowLane, for which the lattice has no rule.
      case VarkaDivisionNodes.ClockField n -> VarkaValueRange.UNKNOWN;
      // A count of the 64 bits of the widened value, whatever the operand; answered at the int
      // lane only. The long lane's count is answered where it is narrowed, by the NarrowLane arm
      // above.
      case BitCount n -> kind != Kind.INT || n.laneType() != VarkaVectorIR.LaneType.INT
          ? VarkaValueRange.UNKNOWN : VarkaValueRange.of(0, Long.SIZE);
      // A floating value has no integer range.
      case MathUnary n -> VarkaValueRange.UNKNOWN;
      case Fma n -> VarkaValueRange.UNKNOWN;
      case FloatRemainder n -> VarkaValueRange.UNKNOWN;
      case VarkaMathNodes.TableLookup n -> VarkaValueRange.UNKNOWN;
      case MathBinary n -> VarkaValueRange.UNKNOWN;
      case MathFinish n -> VarkaValueRange.UNKNOWN;
      case RoundToIntegral n -> VarkaValueRange.UNKNOWN;
      case RoundToScale n -> VarkaValueRange.UNKNOWN;
      case CanonicalFloat n -> VarkaValueRange.UNKNOWN;
      // The bits of a float and a hash step span their whole lanes.
      case VarkaHashNodes.CanonicalBits n -> VarkaValueRange.UNKNOWN;
      case VarkaHashNodes.HashStep n -> VarkaValueRange.UNKNOWN;
      // Not tracked: a product word spans its whole long lane, and a word constant is a
      // lowering's mask or count, which no compiled range reads.
      case VarkaDecimalNodes.WideMul n -> VarkaValueRange.UNKNOWN;
      case VarkaDecimalNodes.ScaleDown n -> VarkaValueRange.UNKNOWN;
      case VarkaDecimalNodes.PairMul n -> VarkaValueRange.UNKNOWN;
      case VarkaLeafNodes.WordConst n -> VarkaValueRange.UNKNOWN;
      // A condition as a value is 0 or 1 where it is known; an unknown row is null, whose value
      // no consumer reads.
      case CondValue n -> kind != Kind.INT ? VarkaValueRange.UNKNOWN : VarkaValueRange.of(0, 1);
      // Null on every lane, and its vector zero: the zero is what a consumer computes over, on
      // the int and the long lane; a null of any other lane is answered UNKNOWN above.
      case VarkaLeafNodes.NullValue n -> VarkaValueRange.point(0);
      // A condition has no value of its own, and a boolean output's bits are no lane value.
      case BoolOutput b -> VarkaValueRange.UNKNOWN;
      case Cond c -> VarkaValueRange.UNKNOWN;
    };
  }

  /**
   * {@link #range} for a caller that does not act on the answer, or acts on it with no date
   * column in reach: the columns the answer rests on are not reported.
   */
  public static Range range(VarkaVectorIR node, Kind kind, GuardPolicy policy,
      IntUnaryOperator literals) {
    return range(node, kind, policy, Literals.intsOnly(literals), NO_COLUMNS);
  }

  /**
   * The magnitude a node's {@code INT} range allows, or empty when unknown, reporting to
   * {@code columns} every date column the answer rests on, as {@link #range} does.
   */
  public static OptionalLong magnitude(VarkaVectorIR node, IntUnaryOperator literals,
      IntConsumer columns) {
    return range(node, Kind.INT, GuardPolicy.NONE, Literals.intsOnly(literals), columns)
        .magnitude();
  }

  /** {@link #magnitude(VarkaVectorIR, IntUnaryOperator, IntConsumer)}, reporting nothing. */
  public static OptionalLong magnitude(VarkaVectorIR node, IntUnaryOperator literals) {
    return magnitude(node, literals, NO_COLUMNS);
  }

  /**
   * What an int lane can hold of a value whose interval is {@code r}: {@code r} itself where it
   * fits int32, and any int where it leaves it, since the lane has then wrapped. An unknown
   * interval stays unknown.
   */
  static Range onIntLane(Range r) {
    return r instanceof VarkaValueRange.Bounded b && !b.fitsInt() ? INT_RANGE : r;
  }

  /**
   * The magnitude that decides whether the operation {@code node} can overflow its lane: it cannot
   * where this is at most {@code Int.MaxValue}. It is {@link #magnitude} of the operation over
   * operands as their lanes hold them ({@link #onIntLane}). The node's own interval can fit int32
   * although an operand's does not - {@code [0, 2^31] - [100, 200]} - and there the lane
   * subtracts from a wrapped value. A node that is not int arithmetic on the int lane has its own
   * magnitude; a narrow one is not ranged, so it keeps its check.
   */
  public static OptionalLong operationMagnitude(VarkaVectorIR node, Literals literals,
      IntConsumer columns) {
    Range result;
    if (node instanceof IntArith n && n.laneType() == VarkaVectorIR.LaneType.INT) {
      result = combine(n,
          operand(n.left(), literals, columns), operand(n.right(), literals, columns));
    } else if (node instanceof IntNeg n && n.laneType() == VarkaVectorIR.LaneType.INT
        && !n.abs()) {
      result = operand(n.child(), literals, columns).neg();
    } else {
      result = range(node, Kind.INT, GuardPolicy.NONE, literals, columns);
    }
    return result.magnitude();
  }

  /**
   * The test the compiler takes a checked operation's check off by: {@code candidate}, the
   * operation's node built only to ask, cannot overflow its lane. On the int lane its
   * {@link #operationMagnitude} is at most {@code Int.MaxValue}; on the long lane its range is
   * bounded at all, since the lattice saturates to unknown rather than leave the {@code long}.
   */
  public static boolean cannotOverflow(VarkaVectorIR candidate, Literals literals,
      IntConsumer columns) {
    return candidate.laneType() == VarkaVectorIR.LaneType.LONG
        ? range(candidate, Kind.INT, GuardPolicy.NONE, literals, columns)
            instanceof VarkaValueRange.Bounded
        : atMostIntMax(operationMagnitude(candidate, literals, columns));
  }

  /**
   * The compiler's test of a value: {@code node}'s magnitude is known and at most
   * {@code Int.MaxValue}.
   */
  public static boolean boundedByIntMax(VarkaVectorIR node, Literals literals,
      IntConsumer columns) {
    return atMostIntMax(range(node, Kind.INT, GuardPolicy.NONE, literals, columns).magnitude());
  }

  /**
   * How far from the epoch a day may be for {@code date_add} and {@code date_sub} to leave a
   * runtime shift of it to the calendar consumer's guard: 2^30 days, so that a wrapped sum is at
   * least 2^30 days away from the epoch, far outside the narrow range the guard holds.
   */
  private static final int SHIFT_REACH = 1 << 30;

  /** The most days next_day moves a day forward, which the upper end of int32 has to hold. */
  private static final int NEXT_DAY_UPPER_REACH = 7;

  /**
   * How far above the lower end of int32 next_day's operand stays. The kernel computes
   * {@code k - d} in int32, {@code k} being the weekday less one. {@code trunc} to a week is
   * next_day over {@code d - 7} with {@code k} = 3 (Monday), so it computes
   * {@code 3 - (d - 7)}, an int only from {@code d = Integer.MIN_VALUE + 11} up. next_day
   * itself, whose {@code k} is at most 5, needs less and takes the same.
   */
  private static final int NEXT_DAY_LOWER_REACH = 11;

  /**
   * The days {@code day} can produce where the compiler asks about an overflow: under a calendar
   * consumer the guards below it are armed, and alone, or under a datediff, nothing arms them.
   */
  public static Range dayRange(VarkaVectorIR day, boolean underCalendar, IntUnaryOperator literals,
      IntConsumer columns) {
    return range(day, Kind.DAY, underCalendar ? GuardPolicy.ARMED : GuardPolicy.NONE, literals,
        columns);
  }

  /**
   * The test {@code date_add} and {@code date_sub} drop their overflow check by, for the
   * {@link VarkaVectorIR} shift node built only to ask. A literal offset needs the moved day
   * inside {@code INT}. A runtime one needs a calendar consumer above, whose guard refuses a
   * wrapped day, and a day within {@link #SHIFT_REACH} to move.
   */
  public static boolean shiftNeedsNoCheck(VarkaVectorIR shift, boolean runtimeOffset,
      boolean underCalendar, IntUnaryOperator literals, IntConsumer columns) {
    if (runtimeOffset && !underCalendar) {
      return false;
    }
    Range range = dayRange(runtimeOffset ? VarkaVectorIR.childrenOf(shift)[0] : shift,
        underCalendar, literals, columns);
    return range instanceof VarkaValueRange.Bounded b && (runtimeOffset
        ? b.within(-SHIFT_REACH, SHIFT_REACH) : b.within(Integer.MIN_VALUE, Integer.MAX_VALUE));
  }

  /**
   * The test {@code next_day} admits its operand by: {@code days}, the operand's
   * {@link #dayRange}, stays {@link #NEXT_DAY_LOWER_REACH} days clear of the lower end of int32
   * and {@link #NEXT_DAY_UPPER_REACH} of the upper.
   */
  public static boolean clearOfDateEnds(VarkaValueRange.Bounded days) {
    return days.lo() >= Integer.MIN_VALUE + NEXT_DAY_LOWER_REACH
        && days.hi() <= Integer.MAX_VALUE - NEXT_DAY_UPPER_REACH;
  }

  private static boolean atMostIntMax(OptionalLong magnitude) {
    return magnitude.isPresent() && magnitude.getAsLong() <= Integer.MAX_VALUE;
  }

  private static Range operand(VarkaVectorIR node, Literals literals, IntConsumer columns) {
    return onIntLane(range(node, Kind.INT, GuardPolicy.NONE, literals, columns));
  }

  /**
   * {@code node} with every use of a date column in {@code slots} read through a
   * {@link GuardedRange} over {@link #CONTRACT}: the in-kernel check of the column bound, for the
   * columns an entry's admission rested on (VARKA-379). The guard reads the vector the kernel
   * loads anyway, in the loop and the tail of both bodies - a min and a max in the loop, compared
   * once after it - and its status declines the batch, so the bound costs no pass of its own over
   * the column and no read of its validity.
   *
   * <p>Two uses are left bare. A null test's ({@link IsNotNull} or {@link IsNull}) column, whose
   * validity is all it reads and
   * which must stay a column ({@code Analysis}); over a condition it is guarded as any condition
   * is, since whether a conjunction or a disjunction is known depends on its operands' values.
   * And a column in a restricted operand position ({@link VarkaOperandPosition}), none of which
   * admits a guard; a date column cannot sit in one - each takes an int count or a derived
   * column - but if one did, its slot is added to {@code unguarded}, and the caller keeps the
   * evaluator's per-batch check for it. A tree the compiler shares between parents stays shared:
   * each distinct node is rebuilt once.
   */
  public static VarkaVectorIR guardColumns(
      VarkaVectorIR node, Set<Integer> slots, Set<Integer> unguarded) {
    return slots.isEmpty() ? node : guardColumns(node, slots, unguarded, new IdentityHashMap<>());
  }

  // Identity on purpose: a child is rebuilt only where it changed, and a node is reused as the
  // very instance it was, so a subtree the compiler shares stays one instance.
  @SuppressWarnings("ReferenceEquality")
  private static VarkaVectorIR guardColumns(VarkaVectorIR node, Set<Integer> slots,
      Set<Integer> unguarded, IdentityHashMap<VarkaVectorIR, VarkaVectorIR> done) {
    VarkaVectorIR seen = done.get(node);
    if (seen != null) {
      return seen;
    }
    VarkaVectorIR rebuilt;
    if (node instanceof ColumnRef c) {
      // The analysis reports only int-lane columns, the column bound being an int32 statement;
      // a wider one would be left to the evaluator's check rather than guarded at a lane the
      // bound does not describe.
      if (!slots.contains(c.ordinal())) {
        rebuilt = c;
      } else if (c.lane() == VarkaVectorIR.LaneType.INT) {
        rebuilt = new GuardedRange(
            c, VarkaChrono.CONTRACT_MIN_DAYS, VarkaChrono.CONTRACT_MAX_DAYS);
      } else {
        unguarded.add(c.ordinal());
        rebuilt = c;
      }
    } else if (node instanceof IsNotNull n && !(n.child() instanceof Cond)) {
      rebuilt = node;
    } else if (node instanceof IsNull n && !(n.child() instanceof Cond)) {
      // Its column's validity word is all it reads too; over a condition it is guarded as any
      // condition is.
      rebuilt = node;
    } else {
      VarkaVectorIR[] children = VarkaVectorIR.childrenOf(node);
      boolean changed = false;
      for (int i = 0; i < children.length; i++) {
        VarkaVectorIR child = children[i];
        VarkaVectorIR guarded = child instanceof ColumnRef c && restricted(node, child)
            ? bare(c, slots, unguarded)
            : guardColumns(child, slots, unguarded, done);
        changed |= guarded != child;
        children[i] = guarded;
      }
      rebuilt = changed ? VarkaVectorIR.withChildren(node, children) : node;
    }
    done.put(node, rebuilt);
    return rebuilt;
  }

  /**
   * Whether {@code child} is one of {@code node}'s operands in a restricted position: the very
   * instance {@code restrictedOperands} names, since an equal column elsewhere in the node is not
   * in that position.
   */
  // Identity on purpose: the operand instance in the position, not an equal node.
  @SuppressWarnings("ReferenceEquality")
  private static boolean restricted(VarkaVectorIR node, VarkaVectorIR child) {
    for (VarkaOperandPosition.Restricted r : VarkaOperandPosition.restrictedOperands(node)) {
      if (r.operand() == child) {
        return true;
      }
    }
    return false;
  }

  /**
   * A column in a restricted position, which stays bare: its slot is noted if it is one the
   * caller asked to guard. Any other operand there was taken by its own kind, and the columns
   * under it are guarded as anywhere else.
   */
  private static ColumnRef bare(ColumnRef c, Set<Integer> slots, Set<Integer> unguarded) {
    if (slots.contains(c.ordinal())) {
      unguarded.add(c.ordinal());
    }
    return c;
  }

  private static Range field(Kind kind, long magnitude) {
    return kind == Kind.INT ? VarkaValueRange.symmetric(magnitude) : VarkaValueRange.UNKNOWN;
  }

  private static Range hull(VarkaVectorIR a, VarkaVectorIR b, Kind kind, GuardPolicy policy,
      Literals literals, IntConsumer columns) {
    if (kind != Kind.DAY) {
      return VarkaValueRange.UNKNOWN;
    }
    return range(a, Kind.DAY, policy, literals, columns)
        .hull(range(b, Kind.DAY, policy, literals, columns));
  }

  /**
   * A day shifted by an offset: a literal moves the interval by exactly its value; a column
   * offset is bounded only by the runtime guard, which is armed by a calendar consumer above -
   * so under {@code NONE} it is unknown, and under {@code ARMED} it is the narrowed range, on
   * condition that the child is a shape the analysis knows at all. Stating the guard's range
   * rather than a distinct verdict is what lets a further shift above compose: it widens a
   * known interval and the calendar admission tests the widened one.
   */
  private static Range dayShift(VarkaVectorIR days, VarkaVectorIR offset, int sign,
      GuardPolicy policy, Literals literals, IntConsumer columns) {
    if (offset instanceof LiteralSlot slot) {
      long v = sign * (long) literals.ints().applyAsInt(slot.index());
      return range(days, Kind.DAY, policy, literals, columns).shift(v, v);
    }
    if (policy == GuardPolicy.NONE) {
      return VarkaValueRange.UNKNOWN;
    }
    // The guard checks the producer's own result, so the answer does not rest on the child's
    // interval beyond its being known: a column below needs no bound of its own here.
    Range child = range(days, Kind.DAY, policy, literals, NO_COLUMNS);
    return child instanceof VarkaValueRange.Unknown ? VarkaValueRange.UNKNOWN : NARROW;
  }

  /**
   * {@code add_months}: a literal count moves the day by {@link #MONTH_DAYS_MIN} to
   * {@link #MONTH_DAYS_MAX} days per month, in whichever order the sign puts them; a column count
   * is bounded by the emitter's own runtime guard to
   * {@code [MONTH_ARITH_MIN_MONTHS, MONTH_ARITH_MAX_MONTHS]}, so it moves the day by the same
   * longest-month over-approximation at the guard's extremes. Either way the node is a calendar
   * consumer and its child is asked under {@code ARMED}.
   */
  private static Range addMonths(AddMonths n, Literals literals, IntConsumer columns) {
    Range child = range(n.days(), Kind.DAY, GuardPolicy.ARMED, literals, columns);
    if (n.months() instanceof LiteralSlot slot) {
      long m = literals.ints().applyAsInt(slot.index());
      return child.shift(
          Math.min(MONTH_DAYS_MIN * m, MONTH_DAYS_MAX * m),
          Math.max(MONTH_DAYS_MIN * m, MONTH_DAYS_MAX * m));
    }
    return child.shift(
        (long) MONTH_DAYS_MAX * VarkaChrono.MONTH_ARITH_MIN_MONTHS,
        (long) MONTH_DAYS_MAX * VarkaChrono.MONTH_ARITH_MAX_MONTHS);
  }

  /**
   * {@code datediff}: bounded only where both operands' days are, each asked with no guard
   * assumed, because a {@code datediff} is not a calendar node and arms none - a calendar node
   * inside an operand still does. An operand interval that leaves int32 is refused, because a
   * lane that produced it wrapped on the way in.
   */
  private static Range dateDiff(DateDiff n, Literals literals, IntConsumer columns) {
    Range end = range(n.end(), Kind.DAY, GuardPolicy.NONE, literals, columns);
    Range start = range(n.start(), Kind.DAY, GuardPolicy.NONE, literals, columns);
    if (end instanceof VarkaValueRange.Bounded e && start instanceof VarkaValueRange.Bounded s
        && e.fitsInt() && s.fitsInt()) {
      OptionalLong m = e.sub(s).magnitude();
      return m.isPresent() ? VarkaValueRange.symmetric(m.getAsLong()) : VarkaValueRange.UNKNOWN;
    }
    return VarkaValueRange.UNKNOWN;
  }

  /**
   * Int arithmetic over the operands' intervals: the lattice's product, sum or difference. Over
   * the symmetric intervals the compiler's int trees produce, the difference is the sum; over
   * asymmetric operands, such as a {@link BoundedDivide}'s {@code [0, q]} or an int-lane
   * {@link GuardedRange}'s bounds, the sum misses the negative differences, so {@code SUB}
   * takes the true difference (VARKA-281).
   */
  private static Range arith(IntArith n, GuardPolicy policy, Literals literals,
      IntConsumer columns) {
    return combine(n, range(n.left(), Kind.INT, policy, literals, columns),
        range(n.right(), Kind.INT, policy, literals, columns));
  }

  /** The lattice's operation for {@code n}, over its operands' intervals. */
  private static Range combine(IntArith n, Range l, Range r) {
    return switch (n.op()) {
      case ADD -> l.add(r);
      case SUB -> l.sub(r);
      case MUL -> l.mul(r);
      // A division is a floating lane's only, and the analysis answers no floating node.
      case DIV -> throw VarkaErrors.illegalArgument("an integer range of a division: " + n);
    };
  }
}
