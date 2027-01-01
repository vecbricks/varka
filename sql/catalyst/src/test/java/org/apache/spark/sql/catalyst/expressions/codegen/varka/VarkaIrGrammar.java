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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.function.LongFunction;
import java.util.function.Supplier;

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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolCompare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolNullSafeEq;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CondIf;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CrossLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.InRanges;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.PairMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.ScaleDown;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WideMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.BoundedDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.IntDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.Fma;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.CanonicalFloat;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleRound;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.TruncLevel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.Decimal;

/**
 * The random IR grammar shared by {@code VarkaIrFuzzSuite}, which emits and runs the trees it
 * draws, and {@code VarkaRangeAnalysisSuite}, which asks the range analysis about them. One
 * generator rather than two, on the {@code VarkaSqlResolve} precedent: two grammars would drift,
 * and the property the range suite checks is only worth what the shapes it is checked over are.
 *
 * <p>{@link Shapes} draws value and condition trees over {@code numInputs} int32 columns and
 * {@code numLiterals} literal slots ({@link LongShapes}, at the end of the file, is its twin at
 * the long lane), obeying the emitter's structural rules (a day offset is a literal slot or a
 * column, {@code IsNotNull} is over a column or a condition, a calendar node sits only over a
 * subtree whose magnitude bound fits the narrowed day range with slack). {@link #boundsOf}
 * recomputes two magnitude bounds from a built tree - the node's own value and the largest value
 * any guarded day producer under it reaches - which is what decides whether a calendar node may
 * be placed over it. The bounds saturate rather than wrap in every arm that combines two.
 *
 * <p>Columns hold days within plus or minus {@link #COLUMN_BOUND} (about six thousand years
 * either side of 1970) and literals within plus or minus {@link #LITERAL_BOUND};
 * {@link #CHRONO_BOUND} is the magnitude a calendar node's subtree must stay under. The suites
 * draw the actual lane values themselves, inside these bounds, because how a row is drawn is the
 * suite's question (the fuzzer poisons null lanes, the range suite widens int-only columns to the
 * whole of int32); a value inside a symmetric bound is drawn with {@link #within} or
 * {@link #intWithin}.
 *
 * <p>Every draw is from a {@code java.util.Random}, the generator a {@code scala.util.Random}
 * wraps: a Scala caller passes its generator's {@code self}, and the draws after the shape - the
 * lane values, the null patterns - continue from where the shape left it. A port that drew one
 * number more or less, or in another order, would move every shape after it, and
 * {@code VarkaEmittedBytesSuite} would see it on the first (VARKA-320).
 */
public final class VarkaIrGrammar {

  private VarkaIrGrammar() {
  }

  public static final long COLUMN_BOUND = 2500000L;
  public static final int LITERAL_BOUND = 4000;
  /** The widest magnitude an int lane holds, the bound of a value the grammar cannot narrow. */
  public static final long INT_LANE_BOUND = 1L << 31;

  /**
   * The seed both shape corpora are drawn from: {@code VarkaIrFuzzSuite} runs shape {@code k}
   * against the reference evaluator, and {@code VarkaEmittedBytesSuite} pins the bytes shape
   * {@code k} emits. One seed here rather than one in each, so that the oracle's shapes really are
   * the fuzzer's - it pins many more of them than the fuzzer checks by default, but every shape
   * the fuzzer checks is one the oracle pins, which is what makes "the emitter produces what it
   * produced" a statement about code that was also checked for correctness. The fuzz suite's own
   * system property overrides its seed for a one-off hunt; the oracle's corpus is the committed
   * file's, so it does not follow the override.
   */
  public static final long FUZZ_SEED = 20260903L;

  /**
   * The seed of {@link #drawNarrowShape}: a sequence of its own, like the long and mixed ones, so
   * that drawing it moves neither committed corpus. Nothing pins it; it is fixed so the
   * withChildren and round-trip tests draw the same narrow conversions on every run.
   */
  public static final long NARROW_FUZZ_SEED = 20261023L;

  /**
   * The seed of {@link #drawNullingShape} and {@link #drawNullingLongShape}, a sequence of its
   * own for the reason {@link #NARROW_FUZZ_SEED} gives. {@code VarkaIrFuzzSuite} runs it against
   * the reference evaluator; nothing pins its bytes.
   */
  public static final long NULLING_FUZZ_SEED = 20261030L;

  /**
   * The seed of {@link #drawCheckedProductShape}, a sequence of its own for the reason
   * {@link #NARROW_FUZZ_SEED} gives. {@code VarkaIrFuzzSuite} runs it against the reference
   * evaluator; nothing pins its bytes.
   */
  public static final long CHECKED_PRODUCT_FUZZ_SEED = 20270101L;

  /**
   * The seed of {@link #drawDecimalShape}, the decimal store's sequence (VARKA-157 3 item 6): a
   * sequence of its own for the reason {@link #NARROW_FUZZ_SEED} gives, so no committed corpus or
   * hash moves. {@code VarkaIrFuzzSuite} runs it against the reference evaluator; nothing pins
   * its bytes.
   */
  public static final long DECIMAL_FUZZ_SEED = 20261031L;

  /**
   * The seed of {@link #drawDecimalValueShape}, the decimal values' sequence (VARKA-348): a
   * sequence of its own for the reason {@link #NARROW_FUZZ_SEED} gives. {@code VarkaIrFuzzSuite}
   * runs it against the reference evaluator; nothing pins its bytes.
   */
  public static final long DECIMAL_VALUE_FUZZ_SEED = 20261101L;

  /**
   * The seed of {@link #drawCastShape}, a sequence of its own for the reason
   * {@link #NARROW_FUZZ_SEED} gives. {@code VarkaIrFuzzSuite} runs it against the reference
   * evaluator; nothing pins its bytes.
   */
  public static final long CAST_FUZZ_SEED = 20261031L;

  /**
   * The seed of {@link #drawNullingLaneShape}, the typed null at the lanes the nulling draw does
   * not reach (VARKA-578): a sequence of its own for the reason {@link #NARROW_FUZZ_SEED} gives.
   * {@code VarkaIrFuzzSuite} runs it against the reference evaluator; nothing pins its bytes.
   */
  public static final long NULLING_LANE_FUZZ_SEED = 20261108L;

  /**
   * The seed of {@link #drawUnsignedLongShape}, a sequence of its own for the reason
   * {@link #NARROW_FUZZ_SEED} gives: the unsigned compares (VARKA-359) drawn into the long
   * corpus would move its committed blocks. {@code VarkaIrFuzzSuite} runs it against the
   * reference evaluator; nothing pins its bytes.
   */
  public static final long UNSIGNED_FUZZ_SEED = 20261101L;

  /**
   * The seed of {@link #drawWideProductShape}, the wide product's sequence (VARKA-360): a
   * sequence of its own for the reason {@link #NARROW_FUZZ_SEED} gives, so the committed corpora
   * draw neither {@code WideMul} nor {@code WordConst} until row 352's refit joins them.
   * {@code VarkaIrFuzzSuite} runs it against the reference evaluator; nothing pins its bytes.
   */
  public static final long WIDE_PRODUCT_FUZZ_SEED = 20261113L;

  /**
   * The seed of {@link #drawScaleDownShape}, the scale-down's sequence (VARKA-363): a sequence
   * of its own for the reason {@link #NARROW_FUZZ_SEED} gives, so the committed corpora draw no
   * {@code ScaleDown}. {@code VarkaIrFuzzSuite} runs it at the long lane's cap of 64
   * ({@code VARKA-697}) against the reference evaluator; nothing pins its bytes.
   */
  public static final long SCALE_DOWN_FUZZ_SEED = 20261203L;

  /**
   * The seeds of the narrow sequences, {@code fuzz_byte} and {@code fuzz_short}
   * ({@link #drawNarrowLaneShape}): trees whose every value is a {@code TINYINT} or a
   * {@code SMALLINT}, sequences of their own so that no committed corpus moves (VARKA-352 2.2).
   * {@code VarkaIrFuzzSuite} runs them against the reference evaluator and
   * {@code VarkaEmittedBytesSuite} pins their first two thousand shapes.
   */
  public static final long BYTE_FUZZ_SEED = 20261109L;
  public static final long SHORT_FUZZ_SEED = 20261110L;

  /**
   * The seeds of the floating sequences, {@code fuzz_float} and {@code fuzz_double}
   * ({@link #drawFloatingLaneShape}): trees whose every value is a {@code FLOAT} or a
   * {@code DOUBLE}, sequences of their own so that no committed corpus moves (`VARKA-341.md` 3.4).
   * {@code VarkaIrFuzzSuite} runs them against the reference evaluator and
   * {@code VarkaEmittedBytesSuite} pins their first two thousand shapes.
   */
  public static final long FLOAT_FUZZ_SEED = 20261111L;
  public static final long DOUBLE_FUZZ_SEED = 20261112L;

  /**
   * The seed of the canonicalisation's side sequence ({@link #drawCanonicalShape}): the floating
   * sequences' trees with {@link CanonicalFloat} drawn among their values (VARKA-337 2.6), a
   * sequence of its own so that the pinned floating shapes do not move. It is unpinned until row
   * 352's refit folds it in; {@code VarkaIrFuzzSuite} runs it at both floating lanes from this
   * one seed.
   */
  public static final long CANONICAL_FUZZ_SEED = 20261120L;

  /**
   * The seeds of the floating arithmetic sequences ({@link #drawFloatingArithShape}): the
   * floating sequences' trees with the arithmetic of VARKA-342 drawn among them, on seeds of
   * their own so that {@code fuzz_float} and {@code fuzz_double} do not move (`VARKA-342.md` 5.4).
   */
  public static final long FLOAT_ARITH_FUZZ_SEED = 20261122L;
  public static final long DOUBLE_ARITH_FUZZ_SEED = 20261123L;

  /**
   * The seed of the integral division's draw ({@link #drawIntDivideShape}), a sequence of its own
   * so that no committed corpus moves (VARKA-30).
   */
  public static final long INT_DIVIDE_FUZZ_SEED = 20261231L;

  /** The seed of its long lane's draw ({@link #drawLongDivideShape}), for the same reason. */
  public static final long LONG_DIVIDE_FUZZ_SEED = 20270101L;

  /**
   * The seed of the time zone sequence ({@link #drawZoneShape}), which {@code VarkaIrFuzzSuite}
   * runs: the long lane's trees over conversions between an instant and a local time (VARKA-684).
   */
  public static final long ZONE_FUZZ_SEED = 20261126L;

  /**
   * The bound of the zone sequence's columns, microseconds about 142 years either side of 1970, so
   * from before the years of a zone's table to past them. It is 2^52 less room for a literal and
   * an offset: a local time then stays under {@code ConstDivide.EXACT_DIVIDEND_BOUND}, so that the
   * grammar divides it, as {@code hour(ts)} does.
   */
  public static final long ZONE_COLUMN_BOUND = (1L << 52) - (1L << 37);

  /** How many zones a tree of the zone sequence may read. */
  public static final int ZONE_INDICES = 2;

  /**
   * The zones the fuzzers draw, the IR one and Spark's: no zone, a fixed offset, daylight saving, a
   * change of half an hour, an offset of 45 minutes, a skipped day, and many changes in a year.
   */
  public static final List<String> FUZZ_ZONES = List.of("UTC", "+01:00", "America/Los_Angeles",
      "Australia/Lord_Howe", "Asia/Kathmandu", "Pacific/Apia", "Africa/Casablanca");

  // The generator's magnitude bounds saturate rather than wrap, in *every* arm that combines
  // two of them - `boundsOf` and the generator alike. Four nested multiplies of a column's own
  // bound pass 2^63, and a bound that came back negative would let `fitsUnderChrono` admit an
  // out-of-range subtree under a calendar node, at which point the kernel declines the batch,
  // correctly, and the suite fails asserting a zero status. Saturating only the arms that can
  // reach 2^63 on their own is not enough: `Long.MAX_VALUE` wraps negative the moment a parent
  // adds anything to it, so a single plain `+` one level up undoes the discipline. A saturated
  // bound is always an over-approximation, which is the safe direction here.
  static long satAdd(long a, long b) {
    try {
      return Math.addExact(a, b);
    } catch (ArithmeticException e) {
      return Long.MAX_VALUE;
    }
  }

  static long satMul(long a, long b) {
    try {
      return Math.multiplyExact(a, Math.max(1L, b));
    } catch (ArithmeticException e) {
      return Long.MAX_VALUE;
    }
  }

  /** A calendar node may sit over a subtree whose value cannot leave this magnitude. */
  public static final long CHRONO_BOUND = 5000000L;

  /**
   * The largest magnitude a subtree's bound may have under a generated {@code next_day}, so that
   * its day stays in {@link VarkaDateNodes.NextDay}'s contract: the least such day is then
   * {@code Integer.MIN_VALUE + 11}. Every column cell is inside its column's bound, edge values
   * included, so the bound holds for every row compared.
   */
  public static final long NEXT_DAY_OPERAND_BOUND = Integer.MAX_VALUE - 10L;

  /** A generated node with a bound on the magnitude of the value it can take. */
  public record Gen(VarkaVectorIR node, long bound) { }

  /**
   * A built subtree's two bounds: {@code value}, the magnitude the node's own value can reach,
   * and {@code guarded}, the magnitude the guarded day producers inside it can reach.
   */
  public record Bounds(long value, long guarded) { }

  // Each child's bounds are computed once and both its fields read from them: reading a child's
  // value and its guard through two calls would walk its subtree twice at every level, 2^depth
  // walks of the deepest node.

  private static long guard(VarkaVectorIR... ns) {
    long m = 0L;
    for (VarkaVectorIR n : ns) {
      m = Math.max(m, boundsOf(n).guarded());
    }
    return m;
  }

  private static long guard(Bounds... bs) {
    long m = 0L;
    for (Bounds b : bs) {
      m = Math.max(m, b.guarded());
    }
    return m;
  }

  /** A node whose value is {@code f} of its one child's and whose guard is the child's. */
  private static Bounds over(VarkaVectorIR child, java.util.function.LongUnaryOperator f) {
    Bounds b = boundsOf(child);
    return new Bounds(f.applyAsLong(b.value()), b.guarded());
  }

  /** A node whose value is {@code f} of its two children's and whose guard is theirs. */
  private static Bounds over(VarkaVectorIR left, VarkaVectorIR right,
      java.util.function.LongBinaryOperator f) {
    Bounds l = boundsOf(left);
    Bounds r = boundsOf(right);
    return new Bounds(f.applyAsLong(l.value(), r.value()), guard(l, r));
  }

  private static Bounds shift(VarkaVectorIR days, VarkaVectorIR offset) {
    Bounds d = boundsOf(days);
    Bounds o = boundsOf(offset);
    long own = satAdd(d.value(), o.value());
    // A literal offset is folded at compile time and never guarded;
    // a column offset is exactly what collectRefusals collects.
    long guarded = offset instanceof LiteralSlot ? 0L : own;
    return new Bounds(own, Math.max(guard(d, o), guarded));
  }

  /**
   * Two bounds for a built subtree: the magnitude the node's own value can reach, and the
   * magnitude the <i>guarded day producers</i> inside it can reach. The second is not the first,
   * and treating them as one is what let this suite generate shapes that decline correctly and
   * then assert that they do not.
   *
   * <p>{@code Analysis.collectRefusals} puts VARKA-52's range guard on every
   * {@code AddDays}/{@code SubDays} with a column offset <i>anywhere</i> below a calendar node -
   * the walk descends the whole subtree and does not stop at a node that re-bases the day. So
   * {@code month(dayOfWeek(addDays(addDays(c, c), c)))} guards a producer whose value reaches
   * three times {@code COLUMN_BOUND}, even though the value {@code month} actually decomposes is
   * the {@code dayOfWeek} result and is always 1 to 7. With {@code COLUMN_BOUND} at 2.5 million
   * that producer reaches 7.5 million, past {@code NARROW_MIN_DAYS}, and the batch is declined -
   * correctly. A {@code Gen.bound} of 7 on the {@code dayOfWeek} hid it from the
   * {@code CHRONO_BOUND} check.
   *
   * <p>Six million fuzz iterations on 7 September 2026 found this in twenty jobs out of twenty,
   * and the shortest reproducer is one iteration: seed 20260907005, iteration 61379, whose
   * pattern is {@code null-free}, so it has nothing to do with poisoned null lanes.
   *
   * <p>Recomputed from the IR rather than threaded through {@link Shapes}, because threading is
   * what a new arm forgets: every arm would have to carry it, including through {@code cond},
   * and one of the twenty failures had its producer inside an {@code IfElse} condition. The
   * switch is exhaustive over the IR, and the one node the generator never builds inside a tree
   * fails loudly, so adding a node type to the IR without a rule here stops the build rather
   * than silently shrinking the suite's coverage.
   */
  public static Bounds boundsOf(VarkaVectorIR node) {
    return switch (node) {
      case ColumnRef _ -> new Bounds(COLUMN_BOUND, 0L);
      // The grammar draws no decimal column here: drawDecimalValueShape draws its own values.
      case DecimalColumn _ ->
          throw new IllegalArgumentException("the grammar draws no decimal column: " + node);
      case VarkaLeafNodes.DecimalWord _ ->
          throw new IllegalArgumentException("the grammar draws no decimal word: " + node);
      case VarkaLeafNodes.DecimalPair _ ->
          throw new IllegalArgumentException("the grammar draws no decimal pair: " + node);
      case LiteralSlot _ -> new Bounds(LITERAL_BOUND, 0L);
      // Long.MIN_VALUE has no absolute value, and bounds the long lane as Long.MAX_VALUE does.
      case WordConst w -> new Bounds(w.value() == Long.MIN_VALUE ? Long.MAX_VALUE
          : Math.abs(w.value()), 0L);
      case AddDays n -> shift(n.days(), n.offset());
      case SubDays n -> shift(n.days(), n.offset());
      case DateDiff n -> over(n.end(), n.start(), VarkaIrGrammar::satAdd);
      case Greatest n -> over(n.left(), n.right(), Math::max);
      case Least n -> over(n.left(), n.right(), Math::max);
      case IfElse n -> {
        Bounds arms = over(n.thenNode(), n.elseNode(), Math::max);
        yield new Bounds(arms.value(), Math.max(arms.guarded(), guard(n.cond())));
      }
      // Conditions carry no day value of their own, but their operands hold producers.
      case Compare n -> new Bounds(0L, guard(n.left(), n.right()));
      case NullSafeEqual n -> new Bounds(0L, guard(n.left(), n.right()));
      case BoolColumn _, CondConst _ -> new Bounds(0L, 0L);
      case BoolCompare n -> new Bounds(0L, guard(n.left(), n.right()));
      case BoolNullSafeEq n -> new Bounds(0L, guard(n.left(), n.right()));
      case CondIf n -> new Bounds(0L, guard(n.cond(), n.thenCond(), n.elseCond()));
      case And n -> new Bounds(0L, guard(n.left(), n.right()));
      case Or n -> new Bounds(0L, guard(n.left(), n.right()));
      case Not n -> new Bounds(0L, guard(n.child()));
      case CrossLane n -> new Bounds(0L, guard(n.child()));
      case IsNotNull n -> new Bounds(0L, guard(n.child()));
      case IsNull n -> new Bounds(0L, guard(n.child()));
      case InRanges n -> new Bounds(0L, guard(n.child()));
      // The mod-7 family: exact for every int32 day, so the value is small whatever it is
      // over - which is precisely why the producers underneath stay visible in the guard bound.
      case DayOfWeek n -> new Bounds(7L, guard(n.days()));
      case WeekDay n -> new Bounds(6L, guard(n.days()));
      case DayOfWeekIso n -> new Bounds(7L, guard(n.days()));
      case NextDay n -> {
        Bounds days = over(n.days(), v -> satAdd(v, 8));
        yield new Bounds(days.value(), Math.max(days.guarded(), guard(n.offset())));
      }
      case ThursdayOf n -> over(n.days(), v -> satAdd(v, 3));
      // VARKA-93: a range check beside the value, which the value itself does not feel. The
      // bound is the child's, so a subtree that would leave the range still shows as one -
      // the guard reports such a batch rather than making it representable.
      case GuardedDay n -> boundsOf(n.days());
      case GuardedRange n -> boundsOf(n.child());
      case WeekOfYear n -> new Bounds(53L, guard(n.days()));
      case Year n -> new Bounds(40000L, guard(n.days()));
      case Month n -> new Bounds(12L, guard(n.days()));
      case DayOfMonth n -> new Bounds(31L, guard(n.days()));
      case Quarter n -> new Bounds(4L, guard(n.days()));
      case DayOfYear n -> new Bounds(366L, guard(n.days()));
      case AddMonths n -> over(n.days(), n.months(), (d, m) -> satAdd(d, satMul(m, 31)));
      // trunc moves a date down by up to a year, so the truncated value's magnitude can exceed
      // the child's by that much: the bound is the child's plus 366, not the child's. The
      // difference is invisible to the calendar placement, which checks with slack, and
      // decisive for the range guard's arm, which takes the bound as a guard the value must
      // not leave.
      case TruncDate n -> over(n.days(), v -> satAdd(v, 366));
      // VARKA-63: wrapping arithmetic can leave the day range entirely, which is what the
      // bound is for - a calendar node over such a subtree is refused by fitsUnderChrono.
      case IntArith n -> n.op() == IntOp.MUL
          ? over(n.left(), n.right(), VarkaIrGrammar::satMul)
          : over(n.left(), n.right(), VarkaIrGrammar::satAdd);
      case IntNeg n -> boundsOf(n.child());
      case ConstDivide n -> over(n.child(), v -> v / Math.abs(n.divisor()));
      case BoundedDivide n ->
          new Bounds((long) ((n.bound() - 1) / n.divisor()), guard(n.child()));
      case ClockField n -> new Bounds(n.turn().parts - 1L, guard(n.child()));
      // A mask or a shift reaches any int; the count is at most 64.
      case BitOp n -> new Bounds(INT_LANE_BOUND, guard(n.left(), n.right()));
      case BitCount n -> new Bounds(Long.SIZE, guard(n.child()));
      // A remainder and a quotient are within their dividend's magnitude: MIN_VALUE / -1
      // saturates under it at the int lane and wraps to Long.MIN_VALUE at the long one. pmod's
      // wrap reaches the lane's greatest value.
      case IntDivide n -> n.kind() != VarkaVectorIR.DivKind.PMOD
          ? over(n.dividend(), n.divisor(), (a, b) -> a)
          : new Bounds(n.laneType() == LaneType.LONG ? Long.MAX_VALUE : INT_LANE_BOUND,
              guard(n.dividend(), n.divisor()));
      // Either word of a product reaches any long.
      case WideMul n -> new Bounds(Long.MAX_VALUE, guard(n.left(), n.right()));
      case ScaleDown n -> new Bounds(Long.MAX_VALUE,
          guard(n.magnitude().toArray(new VarkaVectorIR[0])));
      case PairMul n -> new Bounds(Long.MAX_VALUE, guard(n.xLo(), n.xHi(), n.yLo(), n.yHi()));
      case PairRemainder n ->
          new Bounds(Long.MAX_VALUE, guard(n.xLo(), n.xHi(), n.yLo(), n.yHi()));
      // The grammar draws no floating tree, whose values have no integer bound.
      case MathUnary n -> throw new IllegalArgumentException("a floating node: " + n);
      case Fma n -> throw new IllegalArgumentException("a floating node: " + n);
      case FloatRemainder n -> throw new IllegalArgumentException("a floating node: " + n);
      case TableLookup n -> throw new IllegalArgumentException("a floating node: " + n);
      case MathBinary n -> throw new IllegalArgumentException("a floating node: " + n);
      case MathFinish n -> throw new IllegalArgumentException("a floating node: " + n);
      case RoundToIntegral n -> throw new IllegalArgumentException("a floating node: " + n);
      case RoundToScale n -> throw new IllegalArgumentException("a floating node: " + n);
      case CanonicalFloat n -> throw new IllegalArgumentException("a floating node: " + n);
      case VarkaHashNodes.CanonicalBits n -> throw new IllegalArgumentException(
          "the bits of a floating node: " + n);
      // No production draws a hash step yet (VARKA-337 10); its value spans its whole lane.
      case VarkaHashNodes.HashStep n -> throw new IllegalArgumentException(
          "a hash step, which no production draws: " + n);
      // An instant and its local time are at most 18 hours apart.
      case VarkaVectorIR.Zoned n -> new Bounds(
          satAdd(boundsOf(n.operand()).value(), VarkaBatchArgs.MAX_OFFSET_MICROS),
          guard(VarkaVectorIR.childrenOf(n)));
      // A condition as a value is 0 or 1; its condition's operands may hold producers.
      case CondValue n -> new Bounds(1L, guard(n.cond()));
      // Null everywhere, its vector zero, and no producer below it.
      case NullValue n -> new Bounds(0L, guard(new VarkaVectorIR[0]));
      // A root of two bitmaps: no magnitude, only the producers its condition may hold.
      case BoolOutput n -> new Bounds(1L, guard(n.cond()));
      // The dynamic form moves the date down like the literal one, whatever the level; the
      // level column contributes no day magnitude of its own, only whatever guarded producer
      // might sit under it, which `guard` picks up.
      case TruncDateDynamic n -> {
        Bounds days = over(n.days(), v -> satAdd(v, 366));
        yield new Bounds(days.value(), Math.max(days.guarded(), guard(n.level())));
      }
      case LastDay n -> over(n.days(), v -> satAdd(v, 31));
      // make_date guards its own year, so its output is a date inside the column contract.
      case MakeDate n ->
          new Bounds(VarkaChrono.CONTRACT_MAX_DAYS, guard(n.year(), n.month(), n.day()));
      // The conversions: a widening keeps every value, and a narrowing keeps the low 32 bits,
      // whose magnitude is the child's where that fits an int and an int's otherwise.
      case WidenLane n -> boundsOf(n.child());
      // The grammar draws no floating tree outside its own conversion production.
      case ConvertLane n -> throw new IllegalArgumentException("a floating node: " + n);
      case ReinterpretLane n -> throw new IllegalArgumentException("a floating node: " + n);
      case NarrowLane n -> {
        Bounds b = boundsOf(n.child());
        yield new Bounds(b.value() <= Integer.MAX_VALUE ? b.value() : 1L << 31, b.guarded());
      }
      // The decimal store keeps every value: its child's magnitude, which its draw keeps within
      // eighteen digits.
      case WidenDecimal n -> boundsOf(n.child());
      // The grammar draws no pair: a pair's words are the decimal compiler's.
      case VarkaDecimalNodes.InterleaveDecimal n -> throw new IllegalArgumentException(
          "the grammar draws no decimal pair output: " + n);
    };
  }

  /**
   * One drawn shape: the kernel's roots, the input and literal counts they were drawn over, and
   * the two special columns, which a caller drawing lane values has to honour - the values a
   * column holds are bounded by the arms that may read it.
   */
  public record Drawn(List<VarkaVectorIR> roots, int numInputs, int numLiterals,
      int smallOrdinal, int levelOrdinal) {
    public Drawn {
      roots = List.copyOf(roots);
    }
  }

  /**
   * A draw of the decimal sequence (VARKA-348): roots over decimal columns of the given
   * precisions, ordinal {@code c} at {@code precisions[c]}, and the long literal table they read.
   */
  public record DecimalDrawn(List<VarkaVectorIR> roots, int[] precisions, long[] lits) {
    public DecimalDrawn {
      roots = List.copyOf(roots);
      precisions = precisions.clone();
      lits = lits.clone();
    }
  }

  /**
   * One decimal shape: long-lane IR over the unscaled longs of decimal columns. The rescale by
   * {@code 10^k}, the negation, {@code abs}, a sum, a difference and a product (VARKA-349), the
   * comparisons, the null-safe equality and a column's null test are forms
   * {@code VarkaDecimalCompiler} builds; an {@code IfElse}, {@code Greatest} and {@code Least} are
   * long-lane nodes drawn over decimal values too, so that the leaf's check is fuzzed under an arm
   * and a pick. Each value carries the digits its lanes stay within, so that a rescale is drawn
   * only where {@code p + k <= 18} keeps it exact and an arithmetic node only where its result's
   * digits stay within 18, as the compiler's type rule does. Literals are drawn at their digits'
   * bounds and inside.
   */
  public static DecimalDrawn drawDecimalValueShape(Random rnd) {
    int inputs = 1 + rnd.nextInt(3);
    int[] edges = {1, 2, 9, 10, 17, DecimalColumn.MAX_LONG_PRECISION};
    int[] precisions = new int[inputs];
    for (int c = 0; c < inputs; c++) {
      precisions[c] = rnd.nextBoolean() ? edges[rnd.nextInt(edges.length)]
          : 1 + rnd.nextInt(DecimalColumn.MAX_LONG_PRECISION);
    }
    var gen = new DecimalGen(rnd, precisions, new ArrayList<>());
    int count = 1 + rnd.nextInt(2);
    var roots = new ArrayList<VarkaVectorIR>();
    for (int r = 0; r < count; r++) {
      VarkaVectorIR root = rnd.nextBoolean() ? gen.value(3).node()
          : new IfElse(gen.cond(3), gen.literal(1L), gen.literal(0L));
      // A root reads a column, as every root the compiler builds does.
      if (!readsDecimal(root)) {
        root = new Greatest(root, new DecimalColumn(0, LaneType.LONG, precisions[0]));
        if (root.laneType() != LaneType.LONG) {
          throw new IllegalStateException("a decimal draw off the long lane: " + root);
        }
      }
      roots.add(root);
    }
    long[] lits = gen.lits().stream().mapToLong(Long::longValue).toArray();
    return new DecimalDrawn(roots, precisions, lits);
  }

  private static boolean readsDecimal(VarkaVectorIR node) {
    if (node instanceof DecimalColumn) {
      return true;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      if (readsDecimal(child)) {
        return true;
      }
    }
    return false;
  }

  /** A decimal value node and the digits its lanes stay within, {@code |u| <= 10^digits - 1}. */
  private record DecimalValue(VarkaVectorIR node, int digits) { }

  /** The decimal sequence's generator over its columns and the literal table it fills. */
  private record DecimalGen(Random rnd, int[] precisions, List<Long> lits) {
    LiteralSlot literal(long v) {
      lits.add(v);
      return new LiteralSlot(lits.size() - 1, LaneType.LONG);
    }

    DecimalValue value(int depth) {
      int pick = depth <= 0 ? rnd.nextInt(2) : rnd.nextInt(12);
      return switch (pick) {
        case 0 -> {
          int c = rnd.nextInt(precisions.length);
          yield new DecimalValue(new DecimalColumn(c, LaneType.LONG, precisions[c]),
              precisions[c]);
        }
        case 1 -> {
          int d = 1 + rnd.nextInt(DecimalColumn.MAX_LONG_PRECISION);
          long b = Decimal.POW_10()[d] - 1;
          long v = switch (rnd.nextInt(4)) {
            case 0 -> b;
            case 1 -> -b;
            case 2 -> 0L;
            default -> within(rnd, b);
          };
          yield new DecimalValue(literal(v), d);
        }
        case 2, 3 -> {
          DecimalValue x = value(depth - 1);
          int room = DecimalColumn.MAX_LONG_PRECISION - x.digits();
          if (room == 0) {
            yield x;
          }
          int k = 1 + rnd.nextInt(room);
          yield new DecimalValue(new IntArith(IntOp.MUL, Overflow.WRAP, x.node(),
              literal(Decimal.POW_10()[k])), x.digits() + k);
        }
        case 4 -> {
          DecimalValue x = value(depth - 1);
          yield new DecimalValue(new IntNeg(Overflow.WRAP, x.node()), x.digits());
        }
        case 5 -> {
          DecimalValue x = value(depth - 1);
          yield new DecimalValue(new IntNeg(Overflow.WRAP, x.node(), true), x.digits());
        }
        case 6 -> {
          Cond c = cond(depth - 1);
          DecimalValue a = value(depth - 1);
          DecimalValue b = value(depth - 1);
          yield new DecimalValue(new IfElse(c, a.node(), b.node()),
              Math.max(a.digits(), b.digits()));
        }
        // A sum or difference (VARKA-349): the compiler rescales both operands to one scale
        // first, and the result has one digit more than the wider, within 18.
        case 9, 10 -> {
          DecimalValue a = value(depth - 1);
          DecimalValue b = value(depth - 1);
          int digits = Math.max(a.digits(), b.digits()) + 1;
          if (digits > DecimalColumn.MAX_LONG_PRECISION) {
            yield a;
          }
          yield new DecimalValue(new IntArith(pick == 9 ? IntOp.ADD : IntOp.SUB, Overflow.WRAP,
              a.node(), b.node()), digits);
        }
        // A product: the digits add, and the compiler builds one only where its type,
        // DECIMAL(p1 + p2 + 1, s1 + s2), is within 18 digits.
        case 11 -> {
          DecimalValue a = value(depth - 1);
          DecimalValue b = value(depth - 1);
          int digits = a.digits() + b.digits() + 1;
          if (digits > DecimalColumn.MAX_LONG_PRECISION) {
            yield a;
          }
          yield new DecimalValue(new IntArith(IntOp.MUL, Overflow.WRAP, a.node(), b.node()),
              digits);
        }
        default -> {
          DecimalValue a = value(depth - 1);
          DecimalValue b = value(depth - 1);
          VarkaVectorIR n = pick == 7 ? new Greatest(a.node(), b.node())
              : new Least(a.node(), b.node());
          yield new DecimalValue(n, Math.max(a.digits(), b.digits()));
        }
      };
    }

    Cond cond(int depth) {
      int pick = depth <= 0 ? rnd.nextInt(3) : rnd.nextInt(6);
      return switch (pick) {
        case 0 -> {
          CompareOp[] ops = CompareOp.integral().toArray(new CompareOp[0]);
          yield new Compare(ops[rnd.nextInt(ops.length)], value(depth - 1).node(),
              value(depth - 1).node());
        }
        case 1 -> new NullSafeEqual(value(depth - 1).node(), value(depth - 1).node());
        case 2 -> {
          int c = rnd.nextInt(precisions.length);
          yield new IsNotNull(new DecimalColumn(c, LaneType.LONG, precisions[c]));
        }
        case 3 -> new Not(cond(depth - 1));
        case 4 -> new And(cond(depth - 1), cond(depth - 1));
        default -> new Or(cond(depth - 1), cond(depth - 1));
      };
    }
  }

  /**
   * The generator for shape {@code k} of the sequence, the same in every suite that draws it.
   *
   * <p>The draws live here rather than in either caller because two of them must draw the
   * <i>same</i> corpus from the same seed: {@code VarkaIrFuzzSuite} runs each shape against the
   * reference evaluator, and {@code VarkaEmittedBytesSuite} pins the bytes the same shape emits.
   * A copy of the preamble in each would let one extra {@code rnd.next*} call in one of them
   * silently split the corpus in two, and the oracle would go on pinning shapes nothing checks
   * for correctness. {@link #FUZZ_SEED} and this method are here for the same reason.
   */
  public static Random shapeRandom(long seed, int k) {
    return new Random(seed * 1000003L + k);
  }

  /**
   * A lane value uniform over {@code [-bound, bound]}, the draw every suite uses for a column or
   * literal value inside a symmetric bound.
   *
   * <p>A floor modulus rather than {@code %}: a signed remainder takes the sign of the dividend, so
   * for the half of {@code nextLong} values that are negative it lands in
   * {@code (-(2 * bound + 1), 0]} and the value below {@code -bound}, outside every guard the
   * grammar drew. Exactly one {@code nextLong} a value, whatever the bound, and no rejection loop:
   * some callers draw more after the values from the same generator (the long lane's literals come
   * before its length and null patterns, and the series draws its batches one after another), and
   * what they draw next must not depend on the bound or on the values drawn.
   */
  public static long within(Random rnd, long bound) {
    if (bound < 0 || bound > (Long.MAX_VALUE - 1) / 2) {
      throw new IllegalArgumentException("bound " + bound + " is outside [0, 2^62)");
    }
    return Math.floorMod(rnd.nextLong(), 2 * bound + 1) - bound;
  }

  /**
   * {@link #within} for an int lane: the bound is an {@code int}, so every value in
   * {@code [-bound, bound]} fits and the narrowing is exact.
   */
  public static int intWithin(Random rnd, int bound) {
    return (int) within(rnd, bound);
  }

  /**
   * A {@code NULL} range guard over {@code a}, whose values lie within {@code bound}: each end
   * drawn from {@code [0, bound]} on its own side of zero, so the range holds zero and often
   * excludes some of the child's values, which the guard nulls and the reference answers as
   * nulls. The bound is the child's, since a nulled lane keeps its value.
   */
  static Gen nullingGuard(Random rnd, Gen a, long bound) {
    long hi = Math.floorMod(rnd.nextLong(), bound + 1);
    long lo = -Math.floorMod(rnd.nextLong(), bound + 1);
    return new Gen(new GuardedRange(a.node(), lo, hi, Overflow.NULL), a.bound());
  }

  /**
   * A choice with the lane's null ({@link NullValue}), the nulling draw's four positions for it
   * (VARKA-333): the missing ELSE of a {@code CASE WHEN} ({@code IF(c, a, NULL)}), the null
   * branch of {@code nullif} ({@code IF(c, NULL, a)}), an operand of {@code greatest} or
   * {@code least}, which skip it, and the null twice in one tree,
   * {@code CASE WHEN c THEN NULL WHEN c2 THEN a END}, whose two equal leaves CSE counts twice and
   * never shares (Slots), so the walk emits each. {@code second} draws {@code c2}, and only for
   * the last. The null leaves' bound is 0, so each shape's is {@code a}'s.
   */
  static Gen nullChoice(Random rnd, Cond c, Gen a, LaneType lane, Supplier<Cond> second) {
    var nul = new NullValue(lane);
    VarkaVectorIR node = switch (rnd.nextInt(4)) {
      case 0 -> new IfElse(c, a.node(), nul);
      case 1 -> new IfElse(c, nul, a.node());
      case 2 -> {
        boolean first = rnd.nextBoolean();
        VarkaVectorIR l = first ? nul : a.node();
        VarkaVectorIR r = first ? a.node() : nul;
        yield rnd.nextBoolean() ? new Greatest(l, r) : new Least(l, r);
      }
      default -> new IfElse(c, nul, new IfElse(second.get(), a.node(), nul));
    };
    return new Gen(node, a.bound());
  }

  /** {@code roots} without repeats, each kept where it first appears. */
  private static List<VarkaVectorIR> distinct(List<VarkaVectorIR> roots) {
    return List.copyOf(new LinkedHashSet<>(roots));
  }

  /**
   * Draw one shape from {@code rnd}: the column and literal counts, the special columns, the
   * depth and the roots, in that order, leaving {@code rnd} positioned where a caller that needs
   * lane values and null patterns picks up.
   */
  public static Drawn drawShape(Random rnd) {
    return drawShape(rnd, false, false);
  }

  /**
   * {@link #drawShape} with nulling range guards among its guards ({@link #nullingGuard}), from
   * {@link #NULLING_FUZZ_SEED}: a draw of its own, so that the committed corpora, which
   * {@code emitted_bytes.json} and the cost tables pin, do not depend on it.
   */
  public static Drawn drawNullingShape(Random rnd) {
    return drawShape(rnd, true, false);
  }

  /**
   * {@link #drawShape} with a checked int multiply in one position in four ({@link
   * Shapes#checkedProduct}, VARKA-95), from {@link #CHECKED_PRODUCT_FUZZ_SEED}. Its options must
   * have {@code checkIntOverflow} on, since with it off a multiply that overflows wraps.
   */
  public static Drawn drawCheckedProductShape(Random rnd) {
    return drawShape(rnd, false, true);
  }

  private static Drawn drawShape(Random rnd, boolean nullingGuards, boolean checkedProducts) {
    int numInputs = 1 + rnd.nextInt(3);
    int numLiterals = rnd.nextInt(3);
    // The last input, when there is more than one, holds month-count-magnitude values so a
    // *column* month count can be fuzzed; see Shapes' doc. With a single input there is no
    // ordinal to spare - that one has to stay a day column for every other arm.
    int smallOrdinal = numInputs > 1 ? numInputs - 1 : -1;
    // The second special column, and only when there are three: with two, taking one for
    // trunc levels would leave a single day column and starve every other arm.
    int levelOrdinal = numInputs > 2 ? numInputs - 2 : -1;
    var shapes = new Shapes(rnd, numInputs, numLiterals, smallOrdinal, levelOrdinal,
        nullingGuards, checkedProducts);
    int depth = 1 + rnd.nextInt(4);
    // Either a projection of value roots or one selection root: the two kinds of kernel
    // production emits, never mixed in one class.
    List<VarkaVectorIR> roots;
    if (rnd.nextInt(5) == 0) {
      roots = List.of(shapes.cond(depth));
    } else {
      int count = 1 + rnd.nextInt(3);
      var drawn = new ArrayList<VarkaVectorIR>();
      for (int i = 0; i < count; i++) {
        drawn.add(shapes.value(depth).node());
      }
      roots = distinct(drawn);
    }
    return new Drawn(roots, numInputs, numLiterals, smallOrdinal, levelOrdinal);
  }

  /**
   * The columns of {@link #drawCastShape}, by ordinal: a {@code TINYINT}, a {@code SMALLINT}, an
   * {@code INT} and a {@code BIGINT} column, and at {@link #CAST_BOOL_COLUMN} a {@code BOOLEAN}.
   */
  public static final List<LaneType> CAST_COLUMNS =
      List.of(LaneType.BYTE, LaneType.SHORT, LaneType.INT, LaneType.LONG);

  /** The ordinal of {@link #drawCastShape}'s {@code BOOLEAN} column. */
  public static final int CAST_BOOL_COLUMN = 4;

  /**
   * One cast of VARKA-332's five compositions (`VARKA-332.md` 2.1) as a single root over
   * {@link #CAST_COLUMNS}: a widening of a column to a wider lane; a narrowing to a narrower one,
   * bare (the wrap) or over a range guard of the target's range in {@code FAIL} or {@code NULL}
   * mode; the test {@code NOT(x = 0)}, the zero literal slot 0 of the column's lane; and a
   * {@code BOOLEAN} column's value at any integral lane; and a narrowing read by another node
   * ({@link #narrowingRead}), so a narrowing away from a store is fuzzed too. One root a draw: two
   * roots of different lanes would be two kernels.
   */
  public static VarkaVectorIR drawCastShape(Random rnd) {
    LaneType[] lanes = CAST_COLUMNS.toArray(new LaneType[0]);
    // The first draw of a Random seeded with consecutive seeds varies only in its low bits, and a
    // bound of four reads the high ones: over a thousand draws it took two compositions of the
    // four, so the composition is drawn after one discarded value.
    rnd.nextLong();
    return switch (rnd.nextInt(5)) {
      case 4 -> narrowingRead(rnd);
      case 0 -> {
        int from = rnd.nextInt(3);
        int to = from + 1 + rnd.nextInt(3 - from);
        yield new WidenLane(new ColumnRef(from, lanes[from]), lanes[to]);
      }
      case 1 -> {
        int from = 1 + rnd.nextInt(3);
        int to = rnd.nextInt(from);
        yield narrowing(rnd, from, lanes[to]);
      }
      case 2 -> {
        int from = rnd.nextInt(4);
        yield new Not(new Compare(CompareOp.EQ, new ColumnRef(from, lanes[from]),
            new LiteralSlot(0, lanes[from])));
      }
      default -> {
        LaneType lane = lanes[rnd.nextInt(4)];
        yield new CondValue(new BoolColumn(CAST_BOOL_COLUMN, lane), lane);
      }
    };
  }

  /**
   * The columns of {@link #drawIntDivideShape}: an {@code INT} dividend and divisor, then a
   * dividend and a divisor of the shape's one narrow lane.
   */
  public static final int INT_DIVIDE_COLUMNS = 4;

  /**
   * One to three roots holding {@link IntDivide}: each kind, a zero divisor nulled or declined, by
   * an {@code INT} column or a literal, and in a third of the shapes also over two widened narrow
   * columns, the float route. A root is a division alone or under an addition, a conditional's
   * arm or a pick, and a division's dividend may be another. Literal slot 0 is a divisor the
   * caller never gives a zero, the only one under {@code WRAP}, whose lane a zero leaves
   * unspecified; slot 1 may hold one.
   */
  public static List<VarkaVectorIR> drawIntDivideShape(Random rnd) {
    rnd.nextLong(); // See drawCastShape: consecutive seeds vary a first draw's low bits only.
    LaneType narrow = rnd.nextInt(3) != 0 ? null
        : rnd.nextBoolean() ? LaneType.BYTE : LaneType.SHORT;
    int count = 1 + rnd.nextInt(3);
    List<CompareOp> ops = CompareOp.signed();
    var roots = new ArrayList<VarkaVectorIR>();
    for (int i = 0; i < count; i++) {
      VarkaVectorIR n = intDivide(rnd, narrow, 1);
      roots.add(switch (rnd.nextInt(6)) {
        case 0 -> new IntArith(IntOp.ADD, Overflow.WRAP, n, new ColumnRef(0));
        case 1 -> new IfElse(new Compare(ops.get(rnd.nextInt(ops.size())), new ColumnRef(0),
            new ColumnRef(1)), n, new ColumnRef(0));
        case 2 -> new Greatest(n, intDivide(rnd, narrow, 0));
        default -> n;
      });
    }
    return distinct(roots);
  }

  private static VarkaVectorIR intDivide(Random rnd, LaneType narrow, int depth) {
    var kinds = VarkaVectorIR.DivKind.values();
    var kind = kinds[rnd.nextInt(kinds.length)];
    Overflow tested = rnd.nextBoolean() ? Overflow.NULL : Overflow.FAIL;
    if (narrow != null && rnd.nextBoolean()) {
      return new IntDivide(kind, tested, new WidenLane(new ColumnRef(2, narrow), LaneType.INT),
          new WidenLane(new ColumnRef(3, narrow), LaneType.INT));
    }
    VarkaVectorIR dividend = depth > 0 && rnd.nextInt(4) == 0
        ? intDivide(rnd, narrow, depth - 1) : new ColumnRef(0);
    return switch (rnd.nextInt(4)) {
      case 0 -> new IntDivide(kind, rnd.nextInt(3) == 0 ? Overflow.WRAP : tested, dividend,
          new LiteralSlot(0));
      case 1 -> new IntDivide(kind, tested, dividend, new LiteralSlot(1));
      default -> new IntDivide(kind, tested, dividend, new ColumnRef(1));
    };
  }

  /** The columns of {@link #drawLongDivideShape}: two {@code BIGINT}s and an {@code INT}. */
  public static final int LONG_DIVIDE_COLUMNS = 3;

  /**
   * {@link #drawIntDivideShape} at the long lane: one to three roots holding {@link IntDivide}
   * over a {@code BIGINT} dividend and divisor, the divisor in one draw of five an {@code INT}
   * column widened. The literal slots are the long table's, with the same meaning.
   */
  public static List<VarkaVectorIR> drawLongDivideShape(Random rnd) {
    rnd.nextLong(); // See drawCastShape: consecutive seeds vary a first draw's low bits only.
    int count = 1 + rnd.nextInt(3);
    var a = new ColumnRef(0, LaneType.LONG);
    var b = new ColumnRef(1, LaneType.LONG);
    List<CompareOp> ops = CompareOp.signed();
    var roots = new ArrayList<VarkaVectorIR>();
    for (int i = 0; i < count; i++) {
      VarkaVectorIR n = longDivide(rnd, 1);
      roots.add(switch (rnd.nextInt(6)) {
        case 0 -> new IntArith(IntOp.ADD, Overflow.WRAP, n, a);
        case 1 -> new IfElse(new Compare(ops.get(rnd.nextInt(ops.size())), a, b), n, a);
        case 2 -> new Greatest(n, longDivide(rnd, 0));
        default -> n;
      });
    }
    return distinct(roots);
  }

  private static VarkaVectorIR longDivide(Random rnd, int depth) {
    var kinds = VarkaVectorIR.DivKind.values();
    var kind = kinds[rnd.nextInt(kinds.length)];
    Overflow tested = rnd.nextBoolean() ? Overflow.NULL : Overflow.FAIL;
    VarkaVectorIR dividend = depth > 0 && rnd.nextInt(4) == 0
        ? longDivide(rnd, depth - 1) : new ColumnRef(0, LaneType.LONG);
    return switch (rnd.nextInt(5)) {
      case 0 -> new IntDivide(kind, rnd.nextInt(3) == 0 ? Overflow.WRAP : tested, dividend,
          new LiteralSlot(0, LaneType.LONG));
      case 1 -> new IntDivide(kind, tested, dividend, new LiteralSlot(1, LaneType.LONG));
      case 2 -> new IntDivide(kind, tested, dividend, new WidenLane(new ColumnRef(2)));
      default -> new IntDivide(kind, tested, dividend, new ColumnRef(1, LaneType.LONG));
    };
  }

  /** {@link #intDivideValue} for a {@code BIGINT} operand. */
  public static long longDivideValue(Random rnd) {
    return switch (rnd.nextInt(6)) {
      case 0 -> Long.MIN_VALUE;
      case 1 -> rnd.nextInt(3) - 1;
      case 2 -> ((rnd.nextBoolean() ? 1L : -1L) << rnd.nextInt(Long.SIZE - 1))
          + rnd.nextInt(3) - 1;
      case 3 -> Long.MAX_VALUE;
      default -> rnd.nextLong() >> rnd.nextInt(Long.SIZE);
    };
  }

  /**
   * An operand of {@link #drawIntDivideShape} at an integral {@code lane} of at most 32 bits: an
   * end of the lane, 0, 1 or -1, or a power of two of either sign, two times in three, and
   * otherwise a value of any magnitude.
   */
  public static int intDivideValue(Random rnd, LaneType lane) {
    int v = switch (rnd.nextInt(6)) {
      case 0 -> (int) lane.minValue();
      case 1 -> rnd.nextInt(3) - 1;
      case 2 -> (rnd.nextBoolean() ? 1 : -1) << rnd.nextInt(lane.bits() - 1);
      case 3 -> (int) lane.maxValue();
      default -> rnd.nextInt() >> rnd.nextInt(Integer.SIZE);
    };
    return switch (lane) {
      case BYTE -> (byte) v;
      case SHORT -> (short) v;
      case INT -> v;
      case LONG, FLOAT, DOUBLE ->
          throw new IllegalArgumentException("not an integral lane of 32 bits or fewer: " + lane);
    };
  }

  /**
   * The lanes of {@link #drawNullingLaneShape}, each with the {@link #CAST_COLUMNS} ordinal whose
   * values it reads: a narrow lane its own column, and a floating lane the column of its width,
   * whose values are its bits ({@code VarkaReference}), so that the ends of the int and long
   * ranges reach a NaN with a payload and minus zero.
   */
  public static final List<LaneType> NULLING_LANES = List.of(LaneType.BYTE, LaneType.SHORT,
      LaneType.FLOAT, LaneType.DOUBLE);

  /** The {@link #CAST_COLUMNS} ordinal a {@link #NULLING_LANES} column reads. */
  public static int nullingLaneColumn(LaneType lane) {
    return switch (lane) {
      case BYTE -> 0;
      case SHORT -> 1;
      case INT, FLOAT -> 2;
      case LONG, DOUBLE -> 3;
    };
  }

  /**
   * One choice with the lane's null ({@link #nullChoice}, at each of its positions) over one
   * column of a {@link #NULLING_LANES} lane, the conditions comparisons of the column with the
   * zero of literal slot 0: {@code nullifzero} and a {@code CASE WHEN} without an {@code ELSE}
   * at the narrow and floating lanes, whose null the general draws never reach, since their
   * grammar draws neither lane (VARKA-578). One root a draw, over the cast draw's columns, so the
   * cast draw's harness runs it.
   */
  public static VarkaVectorIR drawNullingLaneShape(Random rnd) {
    // A bound of four reads the high bits of a first draw that consecutive seeds vary only in
    // the low ones (drawCastShape's reason), which drew the narrow lanes alone: one is discarded.
    rnd.nextLong();
    LaneType lane = NULLING_LANES.get(rnd.nextInt(NULLING_LANES.size()));
    var col = new ColumnRef(nullingLaneColumn(lane), lane);
    var zero = new LiteralSlot(0, lane);
    // Signed only: the unsigned comparisons take an integral lane, and this draw reaches the
    // floating ones.
    List<CompareOp> ops = CompareOp.signed();
    Supplier<Cond> cond = () -> new Compare(ops.get(rnd.nextInt(ops.size())), col, zero);
    return nullChoice(rnd, cond.get(), new Gen(col, Long.MAX_VALUE), lane, cond).node();
  }

  /**
   * Column {@code from} of {@link #CAST_COLUMNS} narrowed to {@code to}: bare (the wrap) or over a
   * range guard of the target's range in {@code FAIL} or {@code NULL} mode.
   */
  private static VarkaVectorIR narrowing(Random rnd, int from, LaneType to) {
    VarkaVectorIR x = new ColumnRef(from, CAST_COLUMNS.get(from));
    VarkaTypes.IntegralRange range = VarkaTypes.integralRange(to);
    VarkaVectorIR guarded = switch (rnd.nextInt(3)) {
      case 0 -> x;
      case 1 -> new GuardedRange(x, range.min(), range.max(), Overflow.FAIL);
      default -> new GuardedRange(x, range.min(), range.max(), Overflow.NULL);
    };
    return new NarrowLane(guarded, to);
  }

  /**
   * A narrowing to {@code TINYINT} or {@code SMALLINT} that another node reads, the path a
   * narrowing away from a store takes in `VarkaVectorWalk`: widened back to a wider lane
   * ({@code WidenLane(NarrowLane(l, BYTE), LONG)}), compared with a column of its target or a
   * second narrowing, or such comparisons under {@code AND}, {@code OR}, {@code NOT} or
   * {@code <=>}. A narrowing widened to the long lane narrows an int or a bigint, the sources a
   * kernel at the long lane reads as a value; a narrow source narrowed there is a store's alone.
   */
  private static VarkaVectorIR narrowingRead(Random rnd) {
    LaneType to = rnd.nextBoolean() ? LaneType.BYTE : LaneType.SHORT;
    int target = CAST_COLUMNS.indexOf(to);
    return switch (rnd.nextInt(3)) {
      case 0 -> {
        int widenTo = target + 1 + rnd.nextInt(CAST_COLUMNS.size() - 1 - target);
        // A narrow-typed root is a store or a condition, never a widening, at the long lane: the
        // widening to SHORT narrows a short or an int. To INT, any wider source; to BIGINT an
        // int or a bigint.
        int from = switch (CAST_COLUMNS.get(widenTo)) {
          case SHORT -> 1 + rnd.nextInt(2);
          case INT -> target + 1 + rnd.nextInt(CAST_COLUMNS.size() - 1 - target);
          case LONG -> 2 + rnd.nextInt(2);
          case BYTE, FLOAT, DOUBLE -> throw new IllegalStateException(
              "no widening of a narrowing to " + CAST_COLUMNS.get(widenTo));
        };
        yield new WidenLane(narrowing(rnd, from, to), CAST_COLUMNS.get(widenTo));
      }
      case 1 -> narrowCompare(rnd, to, target);
      default -> {
        Cond left = narrowCompare(rnd, to, target);
        yield switch (rnd.nextInt(3)) {
          case 0 -> new Not(left);
          case 1 -> new And(left, narrowCompare(rnd, to, target));
          default -> new Or(left, narrowCompare(rnd, to, target));
        };
      }
    };
  }

  /**
   * A narrowing of the int or bigint column to {@code to} compared with column {@code target} (of
   * lane {@code to}) or with a second such narrowing, under any comparison or {@code <=>}. Not a
   * narrow source: beside a bigint narrowing the comparison is a long kernel's, where a narrowed
   * narrow value is a store's alone (`VarkaKernelPlan.LongNarrowRole`).
   */
  private static Cond narrowCompare(Random rnd, LaneType to, int target) {
    VarkaVectorIR left = narrowing(rnd, 2 + rnd.nextInt(2), to);
    VarkaVectorIR right = rnd.nextBoolean() ? new ColumnRef(target, to)
        : narrowing(rnd, 2 + rnd.nextInt(2), to);
    CompareOp[] ops = CompareOp.integral().toArray(new CompareOp[0]);
    int pick = rnd.nextInt(ops.length + 1);
    return pick == ops.length ? new NullSafeEqual(left, right)
        : new Compare(ops[pick], left, right);
  }

  /**
   * A value of {@link #drawCastShape}'s column {@code c}: one of its lane's ends or a narrower
   * lane's ends and their neighbours a quarter of the time, so the guards meet both sides of
   * their bounds, and otherwise any value of the lane; a 0 or a 1 for the {@code BOOLEAN}.
   */
  public static long castValue(Random rnd, int c) {
    if (c == CAST_BOOL_COLUMN) {
      return rnd.nextInt(2);
    }
    VarkaTypes.IntegralRange own = VarkaTypes.integralRange(CAST_COLUMNS.get(c));
    if (rnd.nextInt(4) == 0) {
      VarkaTypes.IntegralRange at = VarkaTypes.integralRange(CAST_COLUMNS.get(rnd.nextInt(c + 1)));
      long end = rnd.nextBoolean() ? at.min() : at.max();
      int step = rnd.nextInt(3) - 1;
      // One past an end of the source's own lane is no value of it, and would wrap a long.
      boolean past = (end == own.min() && step < 0) || (end == own.max() && step > 0);
      return past ? end : end + step;
    }
    return own.min() == Long.MIN_VALUE ? rnd.nextLong()
        : own.min() + (long) (rnd.nextDouble() * (own.max() - own.min() + 1));
  }

  /**
   * A shape whose value roots carry target-carrying conversions into the narrow lanes: a
   * {@code NarrowLane} to BYTE or SHORT, alone or under a {@code WidenLane} back to the int
   * lane, and a {@code WidenLane} to INT. It exists for the withChildren and round-trip tests:
   * the int corpus draws no narrow species, whose draw would move its pins (the narrow lanes have
   * sequences of their own, {@link #drawNarrowLaneShape}), but rebuilding these needs no species
   * at all - and a rebuild through
   * the one-argument constructor defaults a {@code NarrowLane} to INT, which is not the
   * conversion this node holds (VARKA-329).
   *
   * <p>The conversion wraps a whole root rather than sitting inside the drawn tree: the lane
   * rules of the other nodes (a comparison's two operands, a connective's conditions, a range
   * set's child) refuse a narrow operand beside an int one at construction, so a conversion
   * drawn in an operand position would leave the grammar unable to build most trees. A
   * condition root is left as it is - a conversion is a value's.
   */
  public static Drawn drawNarrowShape(Random rnd) {
    int numInputs = 1 + rnd.nextInt(3);
    int numLiterals = rnd.nextInt(3);
    int smallOrdinal = numInputs > 1 ? numInputs - 1 : -1;
    int levelOrdinal = numInputs > 2 ? numInputs - 2 : -1;
    var shapes = new Shapes(rnd, numInputs, numLiterals, smallOrdinal, levelOrdinal);
    int depth = 1 + rnd.nextInt(4);
    List<VarkaVectorIR> roots;
    if (rnd.nextInt(5) == 0) {
      roots = List.of(shapes.cond(depth));
    } else {
      int count = 1 + rnd.nextInt(3);
      var drawn = new ArrayList<VarkaVectorIR>();
      for (int i = 0; i < count; i++) {
        drawn.add(converted(shapes.value(depth).node(), rnd));
      }
      roots = distinct(drawn);
    }
    return new Drawn(roots, numInputs, numLiterals, smallOrdinal, levelOrdinal);
  }

  /**
   * {@code root} under one target-carrying conversion into a lane it does not already occupy: a
   * narrowing, alone or under a widening, plus the widening of a byte root to SHORT. Each target
   * is one a one-argument rebuild would change: those constructors default a {@code WidenLane}
   * to LONG and a {@code NarrowLane} to INT, so only a target-carrying rebuild keeps them
   * (VARKA-329 finding 1).
   */
  private static VarkaVectorIR converted(VarkaVectorIR root, Random rnd) {
    LaneType[] narrower = switch (root.laneType()) {
      case BYTE -> new LaneType[0];
      case SHORT -> new LaneType[] {LaneType.BYTE};
      case INT -> new LaneType[] {LaneType.BYTE, LaneType.SHORT};
      case LONG -> new LaneType[] {LaneType.BYTE, LaneType.SHORT, LaneType.INT};
      // The grammar draws no floating lane yet (VARKA-341), and no lane converts to or from one.
      case FLOAT, DOUBLE -> throw new IllegalArgumentException("a floating root: " + root);
    };
    if (narrower.length == 0) {
      return new WidenLane(root, LaneType.SHORT);
    }
    LaneType target = narrower[rnd.nextInt(narrower.length)];
    VarkaVectorIR narrow = new NarrowLane(root, target);
    int form = rnd.nextInt(target == LaneType.BYTE ? 3 : 2);
    if (form == 0) {
      return narrow;
    }
    LaneType out = switch (target) {
      case BYTE -> form == 1 ? LaneType.SHORT : LaneType.INT;
      case SHORT -> LaneType.INT;
      case INT -> LaneType.LONG;
      // Unreachable: a narrowing target is always below the root's lane, and a LONG root is
      // the widest. The arm keeps the switch exhaustive over the enum.
      case LONG -> LaneType.LONG;
      case FLOAT, DOUBLE -> throw new IllegalArgumentException("a floating target: " + target);
    };
    return new WidenLane(narrow, out);
  }

  /**
   * A wide shape: 20 to 200 value roots over one to three columns, each root drawn by a
   * generator of its own so every root gets the whole node budget. The fuzz draw's one to three
   * roots never make a group method of more than a few thousand bytes; these reach the byte and
   * call-site budgets, which is where the cost model's predictions are asked
   * ({@code VarkaEmitCostCorpus}). A sequence of its own, so drawing it moves no committed corpus.
   */
  public static Drawn drawWideShape(Random rnd) {
    int numInputs = 1 + rnd.nextInt(3);
    int numLiterals = rnd.nextInt(3);
    int smallOrdinal = numInputs > 1 ? numInputs - 1 : -1;
    int levelOrdinal = numInputs > 2 ? numInputs - 2 : -1;
    int count = 20 + rnd.nextInt(181);
    var drawn = new ArrayList<VarkaVectorIR>();
    for (int i = 0; i < count; i++) {
      var shapes = new Shapes(rnd, numInputs, numLiterals, smallOrdinal, levelOrdinal);
      drawn.add(shapes.value(1 + rnd.nextInt(4)).node());
    }
    return new Drawn(distinct(drawn), numInputs, numLiterals, smallOrdinal, levelOrdinal);
  }

  /**
   * One iteration's shape generator; keeps a node budget so trees stay well inside the emitter's
   * {@code MAX_FUSED_NODES} and {@code MAX_CHAIN_DEPTH}.
   *
   * <p>{@code smallOrdinal} is the input column whose values {@code runOne} keeps inside
   * {@code MONTH_ARITH_MIN/MAX_MONTHS}, or -1 when this iteration has only one input. Every other
   * column holds day-magnitude values, which as a month count would trip the runtime guard on
   * every batch and decline it - leaving the status-zero assertions nothing to check. Giving one
   * ordinal a small range is what lets a <i>column</i> month count be fuzzed at all, and it is
   * the operand shape VARKA-63 will want too. Its {@code Gen} bound stays {@code COLUMN_BOUND}
   * wherever the generic leaf draws it, which over-approximates its real range in the safe
   * direction.
   *
   * <p>{@code levelOrdinal} is the same idea for VARKA-61's {@code trunc} with a format column,
   * or -1 when this iteration has fewer than three inputs. {@code TruncLevelLeaf} hands the kernel
   * {@code DateTimeUtils.parseTruncLevel}'s codes - 6 ({@code WEEK}) to 9 ({@code YEAR}) - or a
   * null lane, and nothing else, so a level column drawn at day magnitude would be a lane the
   * leaf can never produce and the node would be fuzzed outside its contract. {@code runOne}
   * draws this one from the four codes instead, which is what lets {@code TruncDateDynamic} be
   * generated at all - it was the one IR node type this suite could not reach.
   */
  public static final class Shapes {
    /** See the {@code case 21} arm: non-zero, not -1, both signs, a power of two among them. */
    static final int[] CONST_DIVIDE_DIVISORS = {2, 3, 7, 12, 100, -3, -12};

    private final Random rnd;
    private final int numInputs;
    private final int numLiterals;
    private final int smallOrdinal;
    private final int levelOrdinal;
    private final boolean nullingGuards;
    private final boolean checkedProducts;
    private int budget = 20;

    public Shapes(Random rnd, int numInputs, int numLiterals, int smallOrdinal,
        int levelOrdinal) {
      this(rnd, numInputs, numLiterals, smallOrdinal, levelOrdinal, false, false);
    }

    /**
     * With {@code nullingGuards}, the range guard is a nulling one a third of the time; with
     * {@code checkedProducts}, a value is a {@link #checkedProduct} a quarter of the time.
     */
    private Shapes(Random rnd, int numInputs, int numLiterals, int smallOrdinal,
        int levelOrdinal, boolean nullingGuards, boolean checkedProducts) {
      this.rnd = rnd;
      this.numInputs = numInputs;
      this.numLiterals = numLiterals;
      this.smallOrdinal = smallOrdinal;
      this.levelOrdinal = levelOrdinal;
      this.nullingGuards = nullingGuards;
      this.checkedProducts = checkedProducts;
    }

    /**
     * An int multiply of a value and a literal, a column or another value. Where the bounds let it
     * overflow it nulls the lane, which the reference spells, or wraps; a failing one is drawn
     * where they do not, since its firing declines the batch and leaves nothing to compare. A
     * nulled lane keeps its value, so the bound is the wrapping product's.
     */
    private Gen checkedProduct(int depth) {
      Gen a = value(depth - 1);
      Gen b = rnd.nextBoolean() ? literal() : value(depth - 1);
      long bound = satMul(a.bound(), b.bound());
      Overflow mode = bound <= Integer.MAX_VALUE ? mode(true)
          : rnd.nextInt(4) == 0 ? Overflow.WRAP : Overflow.NULL;
      return new Gen(new IntArith(IntOp.MUL, mode, a.node(), b.node()), bound);
    }

    /**
     * Whether a calendar node may sit over this subtree. Both bounds have to fit inside
     * {@code CHRONO_BOUND}: the value the node itself decomposes, and - see {@code boundsOf} -
     * the value every guarded day producer underneath reaches, because VARKA-52's guard is placed
     * on those on their own values however far below the calendar node they sit.
     */
    private boolean fitsUnderChrono(Gen a) {
      return a.bound() <= CHRONO_BOUND && boundsOf(a.node()).guarded() <= CHRONO_BOUND;
    }

    private Gen leaf() {
      if (numLiterals > 0 && rnd.nextInt(4) == 0) {
        return new Gen(new LiteralSlot(rnd.nextInt(numLiterals)), LITERAL_BOUND);
      }
      return new Gen(new ColumnRef(rnd.nextInt(numInputs)), COLUMN_BOUND);
    }

    private Gen literal() {
      if (numLiterals > 0) {
        return new Gen(new LiteralSlot(rnd.nextInt(numLiterals)), LITERAL_BOUND);
      }
      return new Gen(new ColumnRef(rnd.nextInt(numInputs)), COLUMN_BOUND);
    }

    /**
     * A checked mode only where the operands' bounds rule overflow out; drawn from the
     * generator only then.
     */
    private Overflow mode(boolean safe) {
      if (!safe) {
        return Overflow.WRAP;
      }
      return switch (rnd.nextInt(3)) {
        case 0 -> Overflow.WRAP;
        case 1 -> Overflow.FAIL;
        default -> Overflow.NULL;
      };
    }

    public Gen value(int depth) {
      if (depth == 0 || budget <= 1) {
        return leaf();
      }
      budget -= 1;
      if (checkedProducts && rnd.nextInt(4) == 0) {
        return checkedProduct(depth);
      }
      int arm = rnd.nextInt(26);
      switch (arm) {
        case 0: {
          Gen a = value(depth - 1);
          Gen b = literal();
          return new Gen(new AddDays(a.node(), b.node()), satAdd(a.bound(), b.bound()));
        }
        case 1: {
          Gen a = value(depth - 1);
          Gen b = literal();
          return new Gen(new SubDays(a.node(), b.node()), satAdd(a.bound(), b.bound()));
        }
        case 2: {
          Gen a = value(depth - 1);
          Gen b = value(depth - 1);
          return new Gen(new DateDiff(a.node(), b.node()), satAdd(a.bound(), b.bound()));
        }
        case 3: {
          Gen a = value(depth - 1);
          Gen b = value(depth - 1);
          return new Gen(new Greatest(a.node(), b.node()), Math.max(a.bound(), b.bound()));
        }
        case 4: {
          Gen a = value(depth - 1);
          Gen b = value(depth - 1);
          return new Gen(new Least(a.node(), b.node()), Math.max(a.bound(), b.bound()));
        }
        case 5: {
          Cond c = cond(depth - 1);
          Gen a = value(depth - 1);
          // In the nulling draw, one in four is a choice with the lane's null (VARKA-333),
          // decided before the second branch is drawn; the committed draws never take the test,
          // so they draw exactly what they always have.
          if (nullingGuards && rnd.nextInt(4) == 0) {
            return nullChoice(rnd, c, a, LaneType.INT, () -> cond(depth - 1));
          }
          Gen b = value(depth - 1);
          return new Gen(new IfElse(c, a.node(), b.node()), Math.max(a.bound(), b.bound()));
        }
        case 6:
          return new Gen(new DayOfWeek(value(depth - 1).node()), 7);
        case 7:
          return new Gen(new WeekDay(value(depth - 1).node()), 6);
        case 8: {
          // next_day's weekday as a literal slot (VARKA-33) or, on the other draw, a column
          // (VARKA-59's derived weekday leaf), whose values the reference reads like any int:
          // the lowering is exact for every k, so a date column serves as the weekday column.
          Gen a = value(depth - 1);
          Gen k = rnd.nextBoolean()
              ? literal()
              : new Gen(new ColumnRef(rnd.nextInt(numInputs)), COLUMN_BOUND);
          if (a.bound() > NEXT_DAY_OPERAND_BOUND) {
            return a;
          }
          return new Gen(new NextDay(a.node(), k.node()), satAdd(a.bound(), 8));
        }
        case 14: {
          // make_date (VARKA-42) over a date's own fields: always a valid triple in range, so
          // both modes run to status 0 and the answer is the date itself; every third one
          // takes a literal day instead under the NULL form, where an invalid day is a null
          // output and the batch still runs.
          Gen a = value(depth - 1);
          if (!fitsUnderChrono(a)) {
            return a;
          }
          if (numLiterals > 0 && rnd.nextInt(3) == 0) {
            Gen k = literal();
            return new Gen(new MakeDate(new Year(a.node()), new Month(a.node()), k.node(), false),
                satAdd(a.bound(), 31));
          }
          return new Gen(new MakeDate(new Year(a.node()), new Month(a.node()),
              new DayOfMonth(a.node()), rnd.nextBoolean()), a.bound());
        }
        case 15: {
          // The Thursday of the day's week (VARKA-37): a day-typed producer within three days.
          Gen a = value(depth - 1);
          return new Gen(new ThursdayOf(a.node()), satAdd(a.bound(), 3));
        }
        case 16: {
          // weekofyear as the compiler builds it, the pair as a unit: the week tail is defined
          // over ThursdayOf only (the emitter refuses any other child), and the subtree has to
          // stay inside the narrowed range like every calendar node's.
          Gen a = value(depth - 1);
          if (!fitsUnderChrono(a)) {
            return a;
          }
          return new Gen(new WeekOfYear(new ThursdayOf(a.node())), 53);
        }
        case 17:
          return new Gen(new DayOfWeekIso(value(depth - 1).node()), 7);
        case 18: {
          // VARKA-63's int arithmetic. A checked mode is drawn only where the operands' own
          // bounds rule overflow out, which is what keeps the value comparison meaningful: the
          // kernel has to answer, not decline, and the suite asserts a zero status. Drawing
          // FAIL over unbounded operands would decline most batches and check nothing - but
          // drawing WRAP only would leave every checked
          // emission path outside the differential oracle: the guard accumulator, the FAIL
          // word's liveness, the TRY narrowing, and the slot numbering that the scratch
          // temporaries shift.
          Gen a = value(depth - 1);
          Gen b = literal();
          // `bound` is a magnitude, so the sum is safe exactly when the bounds' sum is.
          long sumBound = satAdd(a.bound(), b.bound());
          boolean safe = sumBound <= Integer.MAX_VALUE;
          return switch (rnd.nextInt(3)) {
            case 0 -> new Gen(new IntArith(IntOp.ADD, mode(safe), a.node(), b.node()), sumBound);
            case 1 -> new Gen(new IntArith(IntOp.SUB, mode(safe), a.node(), b.node()), sumBound);
            // WRAP only here: the checked multiply is drawCheckedProductShape's, a sequence of
            // its own seed so that it does not move the committed blocks.
            default -> new Gen(new IntArith(IntOp.MUL, Overflow.WRAP, a.node(), b.node()),
                satMul(a.bound(), b.bound()));
          };
        }
        case 19: {
          Gen a = value(depth - 1);
          // Negation overflows on exactly one value, so any bound inside the int range rules
          // it out and FAIL is safe to draw. NULL has no spelling in Spark and the emitter
          // refuses it, so it is not drawn here.
          boolean checked = a.bound() <= Integer.MAX_VALUE && rnd.nextBoolean();
          return new Gen(new IntNeg(checked ? Overflow.FAIL : Overflow.WRAP, a.node()),
              a.bound());
        }
        case 21: {
          // VARKA-89's constant division. The divisors are drawn from a fixed set rather than at
          // random: zero has no quotient and -1 overflows at Integer.MIN_VALUE, both of which
          // the node and the emitter refuse, so drawing one would make the fuzzer assert its own
          // refusal instead of the arithmetic. Both signs appear, because the lowering truncates
          // toward zero and a floor would differ only on a negative dividend with a remainder.
          Gen a = value(depth - 1);
          int d = CONST_DIVIDE_DIVISORS[rnd.nextInt(CONST_DIVIDE_DIVISORS.length)];
          return new Gen(new ConstDivide(a.node(), d), a.bound() / Math.abs((long) d));
        }
        case 23: {
          // Group C's bounded division (VARKA-102.md 8.4): exact only for a non-negative
          // dividend under its bound. The grammar tracks a subtree's magnitude and not its
          // sign, so the dividend is a calendar field, non-negative and bounded by what it is:
          // the day of the year under 367, the month under 13, the day of the month under 32.
          // A guard that fired would be a decline the reference cannot spell, as the arms
          // above say, so nothing is guarded here and nothing can fire.
          Gen a = value(depth - 1);
          if (!fitsUnderChrono(a)) {
            return a;
          }
          return switch (rnd.nextInt(3)) {
            case 0 -> new Gen(BoundedDivide.of(new DayOfYear(a.node()), 7, 367), 53);
            case 1 -> new Gen(BoundedDivide.of(new Month(a.node()), 4, 13), 4);
            default -> new Gen(BoundedDivide.of(new DayOfMonth(a.node()), 7, 32), 5);
          };
        }
        case 20: {
          // VARKA-93's range check, over a subtree that stays inside the narrowed range - the
          // same condition the calendar family below draws under, and for the same reason. A
          // guard over a subtree that leaves the range does exactly what it is for: it reports
          // the batch, the kernel declines, and the reference evaluator has no spelling for
          // that, so this test would read a correct decline as a mismatch. The guard's firing
          // is asserted where a declined batch is the expected answer, in the emitter suite.
          Gen a = value(depth - 1);
          if (!fitsUnderChrono(a)) {
            return a;
          }
          return new Gen(new GuardedDay(a.node()), a.bound());
        }
        case 22: {
          // VARKA-102's range guard, with bounds that contain the child's own bound, for the
          // reason the day guard's arm gives: a guard that fires declines the batch, and the
          // reference evaluator has no spelling for that. Its firing is asserted in the
          // emitter suite. The int lane's analysis refuses bounds an int cannot hold, so a
          // bound the grammar's saturating arithmetic has pushed past int is replaced by the
          // whole int range, which contains every value the lane can produce.
          Gen a = value(depth - 1);
          boolean wide = a.bound() > Integer.MAX_VALUE;
          long bound = wide ? Integer.MAX_VALUE : a.bound();
          long lo = wide ? Integer.MIN_VALUE : -bound;
          // In the nulling draw, one in three is the nulling guard, whose firing the reference
          // spells as a null, so its bounds are drawn inside the child's and some lanes fall
          // outside them. The committed draws take nothing more from the generator here.
          if (nullingGuards && rnd.nextInt(3) == 0) {
            return nullingGuard(rnd, a, bound);
          }
          return new Gen(new GuardedRange(a.node(), lo, bound), a.bound());
        }
        case 24: {
          // VARKA-335's bitwise operations and shifts, the right operand a subtree or a leaf:
          // a shift count of any value, which the lanes mask to five bits as Java does. The
          // grammar tracks no sign, and a mask or a shift can reach any int, so the bound is the
          // lane's own.
          Gen a = value(depth - 1);
          Gen b = rnd.nextBoolean() ? leaf() : value(depth - 1);
          BitOpKind[] ops = BitOpKind.values();
          return new Gen(new BitOp(ops[rnd.nextInt(ops.length)], a.node(), b.node()),
              INT_LANE_BOUND);
        }
        case 25:
          // bit_count, at most 64 whatever it counts.
          return new Gen(new BitCount(value(depth - 1).node()), Long.SIZE);
        default:
          return calendar(arm, depth);
      }
    }

    /** The calendar family, arms 9 to 13, over a subtree that stays inside the narrowed range. */
    private Gen calendar(int arm, int depth) {
      Gen a = value(depth - 1);
      if (!fitsUnderChrono(a)) {
        return a;
      }
      switch (arm) {
        case 9:
          return new Gen(new Year(a.node()), 40000);
        case 10:
          return new Gen(new Month(a.node()), 12);
        case 11:
          return new Gen(new DayOfMonth(a.node()), 31);
        case 12:
          return new Gen(new Quarter(a.node()), 4);
        default:
          break;
      }
      int which = rnd.nextInt(4);
      if (which == 0) {
        return new Gen(new DayOfYear(a.node()), 366);
      } else if (which == 2 && (numLiterals > 0 || smallOrdinal >= 0)) {
        // The count is a literal slot (VARKA-40) or, when this iteration has a small-magnitude
        // column, that column (VARKA-60). It cannot be any other column: the rest hold
        // day-magnitude values, vastly past MONTH_ARITH_MIN/MAX_MONTHS, so the runtime guard
        // would decline every batch and the status-zero assertions would have nothing left to
        // check.
        Gen m = smallOrdinal >= 0 && (numLiterals == 0 || rnd.nextBoolean())
            ? new Gen(new ColumnRef(smallOrdinal), VarkaChrono.MONTH_ARITH_MAX_MONTHS)
            : literal();
        return new Gen(new AddMonths(a.node(), m.node()),
            satAdd(a.bound(), satMul(m.bound(), 31)));
      } else if (which == 3) {
        // trunc (VARKA-35) moves a date down by at most a year, which the bound has to carry
        // (see `boundsOf`): a range guard drawn over this node takes the bound as the range the
        // value must stay in, and a year-start below the child's own bound is a live lane the
        // guard would condemn. The level is drawn at random so all three tails are fuzzed; the
        // column-level form (VARKA-61, TruncDateDynamic) is drawn only when this iteration has
        // a level column, whose lanes hold the leaf's codes 6..9.
        if (levelOrdinal >= 0 && rnd.nextBoolean()) {
          return new Gen(new TruncDateDynamic(a.node(), new ColumnRef(levelOrdinal)),
              satAdd(a.bound(), 366));
        }
        TruncLevel[] levels = TruncLevel.values();
        return new Gen(new TruncDate(a.node(), levels[rnd.nextInt(levels.length)]),
            satAdd(a.bound(), 366));
      }
      return new Gen(new LastDay(a.node()), satAdd(a.bound(), 31));
    }

    /**
     * A range set over a drawn value: one to six sorted, disjoint, non-adjacent ranges placed
     * across the value's own bound, so that lanes land inside ranges, between them and outside
     * all of them.
     */
    public InRanges rangeSet(int depth) {
      Gen v = value(depth);
      long span = Math.max(1L, Math.min(v.bound(), Integer.MAX_VALUE / 4L));
      var bounds = new ArrayList<Integer>();
      long at = -span + draw(span);
      int ranges = 1 + rnd.nextInt(6);
      for (int r = 0; r < ranges; r++) {
        if (at > span) {
          continue;
        }
        long lo = at;
        long hi = Math.min(span, lo + draw(span / 4));
        bounds.add((int) lo);
        bounds.add((int) hi);
        at = hi + 2 + draw(span / 4);
      }
      return new InRanges(v.node(), bounds);
    }

    private long draw(long limit) {
      return (rnd.nextLong() & Long.MAX_VALUE) % (limit + 1);
    }

    public Cond cond(int depth) {
      budget -= 1;
      if (depth == 0 || budget <= 1 || rnd.nextInt(3) == 0) {
        CompareOp[] ops = CompareOp.signed().toArray(new CompareOp[0]);
        CompareOp op = ops[rnd.nextInt(ops.length)];
        VarkaVectorIR left = value(depth).node();
        return new Compare(op, left, value(depth).node());
      }
      return switch (rnd.nextInt(5)) {
        case 0 -> {
          Cond left = cond(depth - 1);
          yield new And(left, cond(depth - 1));
        }
        case 1 -> {
          Cond left = cond(depth - 1);
          yield new Or(left, cond(depth - 1));
        }
        case 2 -> new Not(cond(depth - 1));
        case 3 -> rangeSet(depth);
        // IsNotNull reads a column's validity word, or a condition's masks: whether it is known.
        // No other value child, since a computed value's word exists only in its value walk.
        default -> rnd.nextBoolean()
            ? new IsNotNull(new ColumnRef(rnd.nextInt(numInputs)))
            : new IsNotNull(cond(depth - 1));
      };
    }
  }

  // -----------------------------------------------------------------------------------------
  // The long lane
  // -----------------------------------------------------------------------------------------

  /**
   * The seed of the long-lane corpus. It is a second sequence rather than long shapes drawn into
   * {@code FUZZ_SEED}'s, because that sequence is also the emitted-bytes oracle's committed
   * corpus: a long shape drawn into it would move every block digest in
   * {@code emitted_bytes.json}, and the oracle would stop being able to say whether the int32
   * emitter changed.
   */
  public static final long LONG_FUZZ_SEED = 20260919L;

  /**
   * Columns at the long lane hold values within plus or minus {@code LONG_COLUMN_BOUND}, the
   * magnitude of a nanosecond of day (2^46 is a little over 8.6e13), and literals within plus or
   * minus {@code LONG_LITERAL_BOUND}. The bounds exist for one node: {@code ConstDivide} is exact
   * only while its dividend stays under {@code ConstDivide.EXACT_DIVIDEND_BOUND}, a precondition
   * the caller owns and nothing enforces, so the generator places a division only over a subtree
   * whose bound fits under it - the long lane's {@code fitsUnderChrono}. A sum of two columns
   * fits; a product of two does not, and stays undivided.
   *
   * <p>A campaign can raise it to the divisions' own bound, {@code -Dvarka.fuzz.longColumnBound}
   * at 2^52 - 1, so random trees divide in the six bits between a day of nanoseconds and where
   * the lowerings stop being exact (milestone 5 row 166). The default keeps the committed fuzz
   * blocks what they are: the bound reaches the trees the grammar draws, so changing it changes
   * {@code emitted_bytes.json}'s {@code fuzz_long} blocks, and a regeneration must say so.
   */
  public static final long LONG_COLUMN_BOUND =
      Long.parseLong(System.getProperty("varka.fuzz.longColumnBound", Long.toString(1L << 46)));

  public static final long LONG_LITERAL_BOUND = 1L << 20;

  /**
   * The bound of column {@code ordinal} of a narrow sequence. Column 0 is drawn over the lane's
   * whole range, the bound the magnitude of its least value (one past the greatest stores as the
   * least), so that wrapping arithmetic meets both ends of the lane; a checked mode over it is
   * never drawn, since its bound rules no overflow out. Every other column is drawn within half
   * the lane's greatest value, 63 and 16383, so that a checked sum or difference of two of them,
   * a negation and an {@code abs} cannot overflow, and the checked modes reach subtrees that read
   * a column, as they do at the long lane, whose columns are bounded the same way.
   */
  public static long narrowColumnBound(LaneType lane, int ordinal) {
    VarkaTypes.IntegralRange range = VarkaTypes.integralRange(lane);
    return ordinal == 0 ? -range.min() : range.max() / 2;
  }

  /**
   * The bound of a narrow sequence's literal: the largest value whose square is inside the lane,
   * 11 and 181, so that two literals may be added or multiplied in a checked mode.
   */
  public static long narrowLiteralBound(LaneType lane) {
    return (long) Math.sqrt(VarkaTypes.integralRange(lane).max());
  }

  /** One drawn long-lane shape: the roots and the column and literal counts they read. */
  public record DrawnLong(List<VarkaVectorIR> roots, int numInputs, int numLiterals) {
    public DrawnLong {
      roots = List.copyOf(roots);
    }
  }

  /** {@link #drawShape}'s twin at the long lane, shared by the fuzzer and the bytes oracle. */
  public static DrawnLong drawLongShape(Random rnd) {
    return drawLongShape(rnd, false);
  }

  /** {@link #drawNullingShape}'s twin at the long lane. */
  public static DrawnLong drawNullingLongShape(Random rnd) {
    return drawLongShape(rnd, true);
  }

  /**
   * {@link #drawLongShape}'s twin whose comparisons include the unsigned ones (VARKA-359), drawn
   * in {@link #UNSIGNED_FUZZ_SEED}'s sequence.
   */
  public static DrawnLong drawUnsignedLongShape(Random rnd) {
    return drawLongShape(rnd, false, true);
  }

  /**
   * Shape {@code k} of {@link #WIDE_PRODUCT_FUZZ_SEED}'s sequence: {@link #drawLongShape}'s draw
   * with a value one time in three a {@code PairMul} word over any four leaves - form N's two
   * words or form C's four -, a {@code WideMul} word over any two leaves or, one limb, a right
   * operand masked to its low 32 bits, or a {@code BitOp} or multiply by a
   * {@code WordConst}: a shift count of 0, 1, 31, 32 or 63, a mask of {@code 2^32 - 1}, 0 or -1.
   */
  public static DrawnLong drawWideProductShape(Random rnd) {
    return drawLaneShape(rnd, LaneType.LONG, false, false, true);
  }

  /**
   * Shape {@code k} of {@link #SCALE_DOWN_FUZZ_SEED}'s sequence: {@link #drawLongShape}'s draw
   * with a value one time in three a {@link ScaleDown} of two leaves masked to 32 bits each, so
   * the magnitude is below {@code 2^96}, the second rung's bound, at any {@code k} and either
   * rounding.
   */
  public static DrawnLong drawScaleDownShape(Random rnd) {
    return drawLaneShape(rnd, LaneType.LONG, false, false, false, true, 0);
  }

  /**
   * Shape {@code k} of {@link #ZONE_FUZZ_SEED}'s sequence: {@link #drawLongShape}'s draw with two
   * column leaves in three under a conversion between an instant and a local time, in one of
   * {@link #ZONE_INDICES} zones, of the column or of its sum with a literal.
   */
  public static DrawnLong drawZoneShape(Random rnd) {
    return drawLaneShape(rnd, LaneType.LONG, false, false, false, false, ZONE_INDICES);
  }

  private static DrawnLong drawLongShape(Random rnd, boolean nullingGuards) {
    return drawLongShape(rnd, nullingGuards, false);
  }

  private static DrawnLong drawLongShape(Random rnd, boolean nullingGuards,
      boolean unsignedCompares) {
    return drawLaneShape(rnd, LaneType.LONG, nullingGuards, unsignedCompares);
  }

  /**
   * Shape {@code k} of a narrow sequence, {@link #BYTE_FUZZ_SEED}'s at {@code BYTE} and
   * {@link #SHORT_FUZZ_SEED}'s at {@code SHORT}: {@link #drawLongShape}'s draw with every leaf at
   * the narrow lane, so that every value of the tree is narrow ({@link LongShapes}' narrow form).
   */
  public static DrawnLong drawNarrowLaneShape(Random rnd, LaneType lane) {
    if (!lane.isNarrow()) {
      throw new IllegalArgumentException("not a narrow lane: " + lane);
    }
    return drawLaneShape(rnd, lane, false, false);
  }

  private static DrawnLong drawLaneShape(Random rnd, LaneType lane, boolean nullingGuards,
      boolean unsignedCompares) {
    return drawLaneShape(rnd, lane, nullingGuards, unsignedCompares, false);
  }

  private static DrawnLong drawLaneShape(Random rnd, LaneType lane, boolean nullingGuards,
      boolean unsignedCompares, boolean wideProducts) {
    return drawLaneShape(rnd, lane, nullingGuards, unsignedCompares, wideProducts, false, 0);
  }

  private static DrawnLong drawLaneShape(Random rnd, LaneType lane, boolean nullingGuards,
      boolean unsignedCompares, boolean wideProducts, boolean scaleDowns, int zones) {
    int numInputs = 1 + rnd.nextInt(3);
    int numLiterals = rnd.nextInt(3);
    var shapes = new LongShapes(rnd, numInputs, numLiterals, nullingGuards, unsignedCompares,
        lane);
    shapes.wideProducts = wideProducts;
    shapes.scaleDowns = scaleDowns;
    shapes.zones = zones;
    int depth = 1 + rnd.nextInt(4);
    List<VarkaVectorIR> roots;
    if (rnd.nextInt(5) == 0) {
      roots = List.of(shapes.cond(depth));
    } else {
      int count = 1 + rnd.nextInt(3);
      var drawn = new ArrayList<VarkaVectorIR>();
      for (int i = 0; i < count; i++) {
        drawn.add(shapes.root(depth));
      }
      roots = distinct(drawn);
    }
    return new DrawnLong(roots, numInputs, numLiterals);
  }

  /**
   * Shape {@code k} of a floating sequence, {@link #FLOAT_FUZZ_SEED}'s at {@code FLOAT} and
   * {@link #DOUBLE_FUZZ_SEED}'s at {@code DOUBLE}: one to three value roots over
   * {@link FloatingShapes}, or a condition root (a filter) one time in five.
   */
  public static DrawnLong drawFloatingLaneShape(Random rnd, LaneType lane) {
    return drawFloating(rnd, lane, false, false);
  }

  /**
   * Shape {@code k} of a floating arithmetic sequence, {@link #FLOAT_ARITH_FUZZ_SEED}'s at
   * {@code FLOAT} and {@link #DOUBLE_ARITH_FUZZ_SEED}'s at {@code DOUBLE}:
   * {@link #drawFloatingLaneShape}'s roots with {@link FloatingShapes#arithmetic} drawn too.
   */
  public static DrawnLong drawFloatingArithShape(Random rnd, LaneType lane) {
    return drawFloating(rnd, lane, false, true);
  }

  /**
   * The floating draw: a value a canonicalisation one time in four with {@code canonical}, and
   * row 342's arithmetic among the nodes with {@code arithmetic}.
   */
  private static DrawnLong drawFloating(Random rnd, LaneType lane, boolean canonical,
      boolean arithmetic) {
    if (!lane.isFloating()) {
      throw new IllegalArgumentException("not a floating lane: " + lane);
    }
    int numInputs = 1 + rnd.nextInt(3);
    int numLiterals = rnd.nextInt(3);
    var shapes = new FloatingShapes(rnd, lane, numInputs, numLiterals, canonical, arithmetic);
    int depth = 1 + rnd.nextInt(4);
    if (rnd.nextInt(5) == 0) {
      return new DrawnLong(List.of(shapes.cond(depth)), numInputs, numLiterals);
    }
    int count = 1 + rnd.nextInt(3);
    var drawn = new ArrayList<VarkaVectorIR>();
    for (int i = 0; i < count; i++) {
      drawn.add(shapes.value(depth));
    }
    return new DrawnLong(distinct(drawn), numInputs, numLiterals);
  }

  /**
   * Shape {@code k} of the canonicalisation's side sequence at {@code lane}: as
   * {@link #drawFloatingLaneShape} draws it, with a value a canonicalisation one time in four,
   * over any value of the sequence, another canonicalisation among them, which
   * {@link CanonicalFloat#of} collapses into one node. From {@link #CANONICAL_FUZZ_SEED}.
   */
  public static DrawnLong drawCanonicalShape(Random rnd, LaneType lane) {
    return drawFloating(rnd, lane, true, false);
  }

  /**
   * The generator at a floating lane, over the forms the floating lanes order and choose with
   * (VARKA-341): the leaves, the choice, {@code greatest} and {@code least}, and the conditions -
   * every comparison in Spark's order and the three IEEE ones a compare against a literal is
   * specialised into, {@code <=>}, the null test and the connectives. With {@code arithmetic}
   * set it draws row 342's nodes too ({@link #arithmetic}); the casts and the rounding are rows
   * 343 and 344's, and not drawn. Nothing here can overflow or checks a
   * bound, so the grammar carries none: a cell or a literal is any value of the type, and the
   * value source's edges put NaNs of several payloads and both signs, both zeros, the
   * infinities, the extremes and the smallest subnormal among them.
   */
  public static final class FloatingShapes {
    /** The comparisons a floating lane has: the five of Spark's order and the IEEE three. */
    static final List<CompareOp> OPS = List.of(CompareOp.LT, CompareOp.LE, CompareOp.GT,
        CompareOp.GE, CompareOp.EQ, CompareOp.IEEE_EQ, CompareOp.IEEE_LT, CompareOp.IEEE_LE);

    private final Random rnd;
    private final LaneType lane;
    private final int numInputs;
    private final int numLiterals;
    /** Whether a value is a canonicalisation one time in four; off in the pinned sequences. */
    private final boolean canonical;
    /** Whether the sequence draws row 342's arithmetic too; off in the pinned sequences. */
    private final boolean arithmetic;
    private int budget = 20;

    FloatingShapes(Random rnd, LaneType lane, int numInputs, int numLiterals) {
      this(rnd, lane, numInputs, numLiterals, false, false);
    }

    FloatingShapes(Random rnd, LaneType lane, int numInputs, int numLiterals,
        boolean canonical, boolean arithmetic) {
      this.rnd = rnd;
      this.lane = lane;
      this.numInputs = numInputs;
      this.numLiterals = numLiterals;
      this.canonical = canonical;
      this.arithmetic = arithmetic;
    }

    private VarkaVectorIR leaf() {
      if (numLiterals > 0 && rnd.nextInt(4) == 0) {
        return new LiteralSlot(rnd.nextInt(numLiterals), lane);
      }
      return new ColumnRef(rnd.nextInt(numInputs), lane);
    }

    VarkaVectorIR value(int depth) {
      if (depth <= 0 || budget <= 1) {
        return leaf();
      }
      budget -= 1;
      // The coins are drawn only with their flags, so the pinned sequences draw what they always
      // drew.
      if (canonical && rnd.nextInt(4) == 0) {
        return CanonicalFloat.of(value(depth - 1));
      }
      int pick = rnd.nextInt(arithmetic ? 9 : 5);
      return switch (pick) {
        case 0 -> new Greatest(value(depth - 1), value(depth - 1));
        case 1 -> new Least(value(depth - 1), value(depth - 1));
        case 2, 3 -> new IfElse(cond(depth - 1), value(depth - 1), value(depth - 1));
        case 4 -> leaf();
        default -> arithmetic(depth);
      };
    }

    /**
     * Row 342's nodes at the lane: {@code +}, {@code -}, {@code *} and the division, unchecked
     * or nulling a zero divisor (the {@code FAIL} division declines the batch on one, which a
     * draw has no reference answer for; `VarkaEmitterFloatingArithSuite` holds it), negation and
     * {@code abs}, the square root and the fused multiply-add. Operands keep their order: no
     * rewrite is ever valid at a floating lane.
     */
    private VarkaVectorIR arithmetic(int depth) {
      return switch (rnd.nextInt(6)) {
        case 0, 1 -> new IntArith(List.of(IntOp.ADD, IntOp.SUB, IntOp.MUL).get(rnd.nextInt(3)),
            Overflow.WRAP, value(depth - 1), value(depth - 1));
        case 2 -> new IntArith(IntOp.DIV, rnd.nextBoolean() ? Overflow.WRAP : Overflow.NULL,
            value(depth - 1), value(depth - 1));
        case 3 -> new IntNeg(Overflow.WRAP, value(depth - 1), rnd.nextBoolean());
        case 4 -> new MathUnary(MathFn.SQRT, value(depth - 1));
        default -> new Fma(value(depth - 1), value(depth - 1), value(depth - 1));
      };
    }

    Cond cond(int depth) {
      budget -= 1;
      if (depth <= 0 || budget <= 1 || rnd.nextInt(3) == 0) {
        CompareOp op = OPS.get(rnd.nextInt(OPS.size()));
        VarkaVectorIR left = value(depth - 1);
        return new Compare(op, left, value(depth - 1));
      }
      return switch (rnd.nextInt(5)) {
        case 0 -> new NullSafeEqual(value(depth - 1), value(depth - 1));
        // The null test reads a column's word: the emitter takes no computed value under it.
        case 1 -> new IsNotNull(new ColumnRef(rnd.nextInt(numInputs), lane));
        case 2 -> new And(cond(depth - 1), cond(depth - 1));
        case 3 -> new Or(cond(depth - 1), cond(depth - 1));
        default -> new Not(cond(depth - 1));
      };
    }
  }

  /**
   * A long-lane shape whose first root, and a random share of the others, is a decimal output: a
   * {@code WidenDecimal} over a long subtree within eighteen digits ({@link LongShapes#decimal}).
   * The other roots are {@link LongShapes#root}'s, so a decimal store shares its kernel with plain
   * and narrowed long stores. From {@link #DECIMAL_FUZZ_SEED}.
   */
  public static DrawnLong drawDecimalShape(Random rnd) {
    int numInputs = 1 + rnd.nextInt(3);
    int numLiterals = rnd.nextInt(3);
    var shapes = new LongShapes(rnd, numInputs, numLiterals);
    int depth = 1 + rnd.nextInt(4);
    int count = 1 + rnd.nextInt(3);
    var drawn = new ArrayList<VarkaVectorIR>();
    for (int i = 0; i < count; i++) {
      drawn.add(i == 0 || rnd.nextInt(2) == 0 ? shapes.decimal(depth) : shapes.root(depth));
    }
    return new DrawnLong(distinct(drawn), numInputs, numLiterals);
  }

  /** {@link #drawWideShape}'s twin at the long lane. */
  public static DrawnLong drawWideLongShape(Random rnd) {
    int numInputs = 1 + rnd.nextInt(3);
    int numLiterals = rnd.nextInt(3);
    int count = 20 + rnd.nextInt(181);
    var drawn = new ArrayList<VarkaVectorIR>();
    for (int i = 0; i < count; i++) {
      var shapes = new LongShapes(rnd, numInputs, numLiterals);
      drawn.add(shapes.root(1 + rnd.nextInt(4)));
    }
    return new DrawnLong(distinct(drawn), numInputs, numLiterals);
  }

  /**
   * The generator at the long lane, over the lane-generic subset of the IR: the leaves, the
   * arithmetic in its three modes, the negate, the constant division in both its lowerings (which
   * one emits is {@code useAVX}'s choice, which the suite draws), the range guard, the hull ops,
   * the conditional and the conditions - and, at an output root only, the narrowing
   * ({@link #root}). No calendar node, since those refuse a 64-bit child where they are built.
   * The {@code TIME} and interval expressions the compiler lowers are trees of exactly these
   * nodes - a subtraction under a division, a guarded add over a guarded multiply - so a grammar
   * over the node set covers them without knowing their names, and the fuzzer's reach test holds
   * it to the whole set.
   *
   * <p>Every subtree carries a magnitude bound, saturating as {@link Shapes}' do. It decides
   * three things: whether a division may be placed (the dividend bound), whether a checked mode
   * may be drawn (an overflow the bounds rule out is one the kernel need not decline on, so the
   * suite can assert a zero status), and what range a guard is given (one that contains the
   * child's bound, because a guard that fires declines the batch and the reference evaluator has
   * no spelling for that; the guards' firing is asserted in the emitter suite).
   *
   * <p>At a narrow lane ({@link #drawNarrowLaneShape}) it draws the same tree over leaves of that
   * lane, a column's bound the one {@link #narrowColumnBound} gives it (the lane's whole range for
   * the first column, half of it for the others) and a literal's one whose square fits, and
   * leaves out what the compiler never builds there: the constant division (Spark's {@code /}
   * over a {@code TINYINT} is a {@code DOUBLE}), the range guard (a cast guards its wider
   * source), the shifts (Spark widens a narrow operand to {@code INT}; its {@code bit_count}
   * too, but the IR takes a narrow popcount, which the emitter counts right, so that is drawn),
   * the output narrowing and, as every narrow draw, the nulling guards and the
   * unsigned compares. A checked mode is drawn where the bounds rule out an overflow of the
   * lane, the multiply's too, the negation is an {@code abs} half the time, and a condition may
   * be a range set ({@code IN}), which the long lane's never is. A narrow choice draws no coin
   * at the long lane, so the long lane's sequence is the same with or without the narrow arms.
   */
  public static final class LongShapes {
    /**
     * The divisors the {@code TIME} and interval lowerings divide by - nanoseconds per unit,
     * micros per day - and small ones on both signs, where truncation and floor part on every
     * second or third dividend rather than once in a billion.
     */
    static final long[] LONG_DIVISORS = {2L, 3L, 7L, 60L, -60L, 1000L, 1000000L, 1000000000L,
        60000000000L, 3600000000000L, 86400000000L, -12L};

    /** The bitwise operations a narrow lane computes: Spark has no narrow shift. */
    private static final BitOpKind[] NARROW_BIT_OPS = {BitOpKind.AND, BitOpKind.OR,
        BitOpKind.XOR};

    private final Random rnd;
    private final int numInputs;
    private final int numLiterals;
    private final boolean nullingGuards;
    private final boolean unsignedCompares;
    private final LaneType lane;
    private final long literalBound;
    private int budget = 20;
    /** Whether a value may be a wide product or a {@code WordConst} operation (VARKA-360). */
    private boolean wideProducts;
    /** Whether a value may be a scale-down of two masked leaves (VARKA-363). */
    private boolean scaleDowns;
    /** How many zones a column may be converted in, or 0 for a sequence with none (VARKA-684). */
    private int zones;

    private static final long[] WORD_COUNTS = {0, 1, 31, 32, 63};
    private static final long[] WORD_MASKS = {0xFFFFFFFFL, 0, -1};

    /**
     * A scale-down whose magnitude is one of these leaves masked to 32 bits per word: below
     * {@code 2^96}, the second rung's bound, whose rung covers every value two such words can
     * hold, so the lowering's premise holds for every draw. {@code k} is any the table has,
     * either rounding and either word.
     */
    private Gen scaleDown() {
      VarkaVectorIR lo = new BitOp(BitOpKind.AND, leaf().node(), new WordConst(0xFFFFFFFFL));
      VarkaVectorIR hi = new BitOp(BitOpKind.AND, leaf().node(), new WordConst(0xFFFFFFFFL));
      return new Gen(new ScaleDown(List.of(lo, hi), 1 + rnd.nextInt(VarkaDecimalScale.MAX_K),
          VarkaDecimalScale.BOUNDS.get(1),
          rnd.nextBoolean() ? ScaleRound.HALF_UP : ScaleRound.DOWN, rnd.nextInt(2)),
          Long.MAX_VALUE);
    }

    /**
     * A value of the wide product's draw: every result reaches any long, and none checks. A
     * product's operands are leaves, so a draw is one product over leaves and not a product of
     * products: the sequence runs at the long lane's cap of 64 (VARKA-697), under which form C's
     * 22-deep top word emits (VARKA-362.md 11.4.5).
     */
    private Gen wideProduct(int depth) {
      Word word = rnd.nextBoolean() ? Word.LOW : Word.HIGH;
      switch (rnd.nextInt(5)) {
        case 0:
          return new Gen(new WideMul(leaf().node(), leaf().node(), word, false), Long.MAX_VALUE);
        case 1: {
          // One limb: the right operand masked into [0, 2^32), the range the flag promises.
          VarkaVectorIR b = new BitOp(BitOpKind.AND, leaf().node(), new WordConst(0xFFFFFFFFL));
          return new Gen(new WideMul(leaf().node(), b, word, true), Long.MAX_VALUE);
        }
        case 2: {
          // A pair product over any four words, so every 128-bit pattern of either operand;
          // with a long right, its high word the low word's sign, as the flag promises. Half are
          // form C's four words, the exact 256-bit column sum (VARKA-362.md 11.4.3).
          boolean rightLong = rnd.nextBoolean();
          VarkaVectorIR yLo = leaf().node();
          VarkaVectorIR yHi = rightLong
              ? new BitOp(BitOpKind.SHR, yLo, new WordConst(63)) : leaf().node();
          int words = rnd.nextBoolean() ? 2 : 4;
          return new Gen(new PairMul(leaf().node(), leaf().node(), yLo, yHi, words,
              rnd.nextInt(words), rightLong), Long.MAX_VALUE);
        }
        default:
          break;
      }
      Gen a = value(depth - 1);
      switch (rnd.nextInt(2)) {
        case 0: {
          BitOpKind op = BitOpKind.values()[rnd.nextInt(BitOpKind.values().length)];
          long[] from = op == BitOpKind.SHL || op == BitOpKind.SHR || op == BitOpKind.USHR
              ? WORD_COUNTS : WORD_MASKS;
          return new Gen(new BitOp(op, a.node(), new WordConst(from[rnd.nextInt(from.length)])),
              Long.MAX_VALUE);
        }
        default:
          return new Gen(new IntArith(IntOp.MUL, Overflow.WRAP, a.node(),
              new WordConst(rnd.nextLong())), Long.MAX_VALUE);
      }
    }

    public LongShapes(Random rnd, int numInputs, int numLiterals) {
      this(rnd, numInputs, numLiterals, false);
    }

    /** With {@code nullingGuards}, the range guard is a nulling one a third of the time. */
    public LongShapes(Random rnd, int numInputs, int numLiterals, boolean nullingGuards) {
      this(rnd, numInputs, numLiterals, nullingGuards, false);
    }

    /**
     * With {@code unsignedCompares}, a comparison draws from every {@link CompareOp}, the four
     * unsigned members among them; without it from the five signed ones, so that the committed
     * corpora draw what they always drew.
     */
    public LongShapes(Random rnd, int numInputs, int numLiterals, boolean nullingGuards,
        boolean unsignedCompares) {
      this(rnd, numInputs, numLiterals, nullingGuards, unsignedCompares, LaneType.LONG);
    }

    private LongShapes(Random rnd, int numInputs, int numLiterals, boolean nullingGuards,
        boolean unsignedCompares, LaneType lane) {
      this.rnd = rnd;
      this.numInputs = numInputs;
      this.numLiterals = numLiterals;
      this.nullingGuards = nullingGuards;
      this.unsignedCompares = unsignedCompares;
      this.lane = lane;
      this.literalBound = lane == LaneType.LONG ? LONG_LITERAL_BOUND : narrowLiteralBound(lane);
    }

    private static boolean saturated(long bound) {
      return bound == Long.MAX_VALUE;
    }

    /** Whether a value of this bound may leave the lane: past the long lane, or a narrow one. */
    private boolean overflows(long bound) {
      return lane.isNarrow() ? bound > VarkaTypes.integralRange(lane).max() : saturated(bound);
    }

    /** A wrapping, failing or nulling mode, a third each. */
    private Overflow anyMode() {
      return switch (rnd.nextInt(3)) {
        case 0 -> Overflow.WRAP;
        case 1 -> Overflow.FAIL;
        default -> Overflow.NULL;
      };
    }

    private Gen column() {
      int ordinal = rnd.nextInt(numInputs);
      if (zones > 0) {
        return zoneColumn(new ColumnRef(ordinal, lane));
      }
      return new Gen(new ColumnRef(ordinal, lane),
          lane == LaneType.LONG ? LONG_COLUMN_BOUND : narrowColumnBound(lane, ordinal));
    }

    /**
     * {@code column}, or two times in three its conversion, half the time that of its sum with a
     * literal where the shape has one: a computed operand, whose range is not a column's and whose
     * index in a table no map holds (VARKA-688). The offset a {@link ToInstantKept} keeps is the
     * zone's own at another column's instant, as the compiler builds it.
     */
    private Gen zoneColumn(ColumnRef column) {
      if (rnd.nextInt(3) == 0) {
        return new Gen(column, ZONE_COLUMN_BOUND);
      }
      int zone = rnd.nextInt(zones);
      boolean sum = numLiterals > 0 && rnd.nextBoolean();
      VarkaVectorIR operand = sum ? new IntArith(IntOp.ADD, Overflow.WRAP, column,
          new LiteralSlot(rnd.nextInt(numLiterals), lane)) : column;
      long bound = sum ? satAdd(ZONE_COLUMN_BOUND, literalBound) : ZONE_COLUMN_BOUND;
      VarkaVectorIR converted = switch (rnd.nextInt(5)) {
        case 0 -> new ToInstant(operand, zone, Resolve.EARLIER);
        case 1 -> new ToInstant(operand, zone, Resolve.GAP_END);
        case 2 -> {
          var at = new ColumnRef(rnd.nextInt(numInputs), lane);
          yield new ToInstantKept(operand,
              new IntArith(IntOp.SUB, Overflow.WRAP, new ToLocal(at, zone), at), zone);
        }
        default -> new ToLocal(operand, zone);
      };
      return new Gen(converted, satAdd(bound, VarkaBatchArgs.MAX_OFFSET_MICROS));
    }

    private Gen leaf() {
      if (numLiterals > 0 && rnd.nextInt(4) == 0) {
        return new Gen(new LiteralSlot(rnd.nextInt(numLiterals), lane), literalBound);
      }
      return column();
    }

    public Gen value(int depth) {
      if (depth == 0 || budget <= 1) {
        return leaf();
      }
      budget -= 1;
      if (scaleDowns && rnd.nextInt(3) == 0) {
        return scaleDown();
      }
      if (wideProducts && rnd.nextInt(3) == 0) {
        return wideProduct(depth);
      }
      switch (rnd.nextInt(11)) {
        case 0:
        case 1: {
          // Add and subtract, over two subtrees or a subtree and a leaf. A checked mode only
          // where the bounds rule overflow out, as at the int lane: the kernel has to answer,
          // not decline, for the value comparison to check anything.
          Gen a = value(depth - 1);
          Gen b = rnd.nextBoolean() ? leaf() : value(depth - 1);
          long sumBound = satAdd(a.bound(), b.bound());
          Overflow mode = overflows(sumBound) ? Overflow.WRAP : anyMode();
          IntOp op = rnd.nextBoolean() ? IntOp.ADD : IntOp.SUB;
          return new Gen(new IntArith(op, mode, a.node(), b.node()), sumBound);
        }
        case 2: {
          // A checked multiply has no 64-bit overflow test, so WRAP is the only mode at the long
          // lane; a narrow lane checks it in the int lane (`VarkaKernelPlan`).
          Gen a = value(depth - 1);
          Gen b = value(depth - 1);
          long productBound = satMul(a.bound(), b.bound());
          Overflow mode = lane.isNarrow() && !overflows(productBound) ? anyMode() : Overflow.WRAP;
          return new Gen(new IntArith(IntOp.MUL, mode, a.node(), b.node()), productBound);
        }
        case 3: {
          // Negation overflows on Long.MIN_VALUE alone, which any unsaturated bound rules out.
          Gen a = value(depth - 1);
          boolean checked = !overflows(a.bound()) && rnd.nextBoolean();
          boolean abs = lane.isNarrow() && rnd.nextBoolean();
          return new Gen(new IntNeg(checked ? Overflow.FAIL : Overflow.WRAP, a.node(), abs),
              a.bound());
        }
        case 4: {
          // The constant division, over a dividend the lowering is exact for. Above the bound
          // the conversion form is off by one and the magic form reads the dividend modulo
          // 2^52, and neither is a bug this suite is asking about.
          Gen a = value(depth - 1);
          if (lane.isNarrow() || a.bound() >= ConstDivide.EXACT_DIVIDEND_BOUND) {
            return a;
          }
          long d = LONG_DIVISORS[rnd.nextInt(LONG_DIVISORS.length)];
          // The grammar tracks this subtree's bound, and the node carries it, which is the
          // whole of VARKA-147 seen from the generator's side. Plus one, because
          // the grammar's bound is the widest magnitude a value takes and the node's is one the
          // value stays under - a guard from -bound to +bound admits bound itself.
          return new Gen(new ConstDivide(a.node(), d, a.bound() + 1), a.bound() / Math.abs(d));
        }
        case 5: {
          Gen a = value(depth - 1);
          if (lane.isNarrow()) {
            return a;
          }
          if (saturated(a.bound())) {
            return new Gen(new GuardedRange(a.node(), Long.MIN_VALUE, Long.MAX_VALUE),
                a.bound());
          }
          // The nulling guard one time in three in the nulling draw, as at the int lane.
          if (nullingGuards && rnd.nextInt(3) == 0) {
            return nullingGuard(rnd, a, a.bound());
          }
          return new Gen(new GuardedRange(a.node(), -a.bound(), a.bound()), a.bound());
        }
        case 6: {
          Gen a = value(depth - 1);
          Gen b = value(depth - 1);
          return new Gen(new Greatest(a.node(), b.node()), Math.max(a.bound(), b.bound()));
        }
        case 7: {
          Gen a = value(depth - 1);
          Gen b = value(depth - 1);
          return new Gen(new Least(a.node(), b.node()), Math.max(a.bound(), b.bound()));
        }
        case 9: {
          // The bitwise operations and shifts (VARKA-335), which can reach any long.
          Gen a = value(depth - 1);
          Gen b = rnd.nextBoolean() ? leaf() : value(depth - 1);
          BitOpKind[] ops = lane.isNarrow() ? NARROW_BIT_OPS : BitOpKind.values();
          return new Gen(new BitOp(ops[rnd.nextInt(ops.length)], a.node(), b.node()),
              lane.isNarrow() ? narrowColumnBound(lane, 0) : Long.MAX_VALUE);
        }
        case 10:
          // Spark's `bit_count` of a narrow value is an INT, which the compiler builds over the
          // value widened to the int lane: no compiled narrow tree holds the node. The IR accepts
          // a narrow child all the same, and the emitter counts the sign bits of its widening
          // to 64 bits at the lane's own width (row 580 of `m8/PLAN.md`), so it is drawn here.
          return new Gen(new BitCount(value(depth - 1).node()), Long.SIZE);
        default: {
          Cond c = cond(depth - 1);
          Gen a = value(depth - 1);
          if (nullingGuards && rnd.nextInt(4) == 0) {
            return nullChoice(rnd, c, a, LaneType.LONG, () -> cond(depth - 1));
          }
          Gen b = value(depth - 1);
          return new Gen(new IfElse(c, a.node(), b.node()), Math.max(a.bound(), b.bound()));
        }
      }
    }

    public Cond cond(int depth) {
      budget -= 1;
      if (depth == 0 || budget <= 1 || rnd.nextInt(3) == 0) {
        CompareOp[] ops = unsignedCompares
            ? CompareOp.integral().toArray(new CompareOp[0])
            : CompareOp.signed().toArray(new CompareOp[0]);
        CompareOp op = ops[rnd.nextInt(ops.length)];
        VarkaVectorIR left = value(depth).node();
        return new Compare(op, left, value(depth).node());
      }
      // A narrow lane has a fifth arm, the range set; the long lane draws from its four alone.
      return switch (rnd.nextInt(lane.isNarrow() ? 5 : 4)) {
        case 0 -> {
          Cond left = cond(depth - 1);
          yield new And(left, cond(depth - 1));
        }
        case 1 -> {
          Cond left = cond(depth - 1);
          yield new Or(left, cond(depth - 1));
        }
        case 2 -> new Not(cond(depth - 1));
        case 3 -> rnd.nextBoolean()
            ? new IsNotNull(new ColumnRef(rnd.nextInt(numInputs), lane))
            : new IsNotNull(cond(depth - 1));
        default -> narrowRangeSet(depth - 1);
      };
    }

    /**
     * A range set over a narrow value, what {@code IN} over a {@code TINYINT} or a
     * {@code SMALLINT} compiles to: one to four sorted, disjoint ranges inside the value's bound
     * and the lane (the node refuses a bound the lane cannot hold), so that lanes land inside
     * ranges, between them and outside all of them.
     */
    private InRanges narrowRangeSet(int depth) {
      Gen v = value(depth);
      long span = Math.min(v.bound(), VarkaTypes.integralRange(lane).max());
      var bounds = new ArrayList<Integer>();
      long at = -span + rnd.nextInt((int) span + 1);
      int ranges = 1 + rnd.nextInt(4);
      for (int r = 0; r < ranges && at <= span; r++) {
        long hi = Math.min(span, at + rnd.nextInt((int) (span / 4) + 1));
        bounds.add((int) at);
        bounds.add((int) hi);
        at = hi + 2 + rnd.nextInt((int) (span / 4) + 1);
      }
      return new InRanges(v.node(), bounds);
    }

    /**
     * An output root: a value tree, or - where its bound fits an int - that tree narrowed to a
     * 32-bit column, the root every {@code TIME} kernel has ({@code VarkaTimeCompiler}). The
     * narrowing is a truncation with no overflow check, so it is drawn, as the compiler builds
     * it, only over values proven to fit; and it is admitted at an output root alone, so it is
     * drawn here and never inside {@code value}. The decision draws a number only when the bound
     * fits, so a shape none of whose roots fits is the shape it was before the arm (VARKA-235).
     */
    public VarkaVectorIR root(int depth) {
      Gen v = value(depth);
      if (lane == LaneType.LONG && v.bound() <= Integer.MAX_VALUE && rnd.nextInt(3) == 0) {
        return new NarrowLane(v.node(), LaneType.INT);
      }
      return v.node();
    }

    /**
     * A decimal output root over a value tree: its value has to fit eighteen digits, as every
     * producer's does by its range, so a tree whose bound does not is put under a nulling range
     * guard of {@code +-(10^18 - 1)}, which the reference answers as a null where a lane is
     * outside it. A bound the tree saturated is a wrapped value, whose lanes can be anywhere.
     */
    public VarkaVectorIR decimal(int depth) {
      Gen v = value(depth);
      long max = VarkaReference.MAX_DECIMAL_UNSCALED;
      return new WidenDecimal(v.bound() <= max ? v.node()
          : new GuardedRange(v.node(), -max, max, Overflow.NULL));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Both lanes in one kernel (VARKA-28).
  // ---------------------------------------------------------------------------------------------

  /**
   * The seed of the third corpus, trees of both lanes, which the fuzzer runs and the bytes oracle
   * pins as {@code fuzz_mixed}. A sequence of its own, so that drawing it moves neither committed
   * corpus.
   */
  public static final long MIXED_FUZZ_SEED = 20261019L;

  /**
   * The seed of {@link #drawMixedNtzDayShape}, the mixed draw's side sequence with a calendar
   * node over a {@code TIMESTAMP_NTZ}'s guarded day (VARKA-579), a sequence of its own for the
   * reason {@link #NARROW_FUZZ_SEED} gives: the case drawn into {@code fuzz_mixed} would move its
   * committed blocks. {@code VarkaIrFuzzSuite} runs it against the reference evaluator; nothing
   * pins its bytes.
   */
  public static final long NTZ_DAY_FUZZ_SEED = 20261226L;

  /**
   * One drawn shape of both lanes: the roots, the int columns {@code [0, intInputs)} and the long
   * ones {@code [intInputs, numInputs)}, and the two literal tables' counts. The last
   * {@code pinnedLongs.size()} slots of the long table hold {@code pinnedLongs}, the constants a
   * shape depends on, and the caller fills the slots before them.
   */
  public record DrawnMixed(List<VarkaVectorIR> roots, int intInputs, int numInputs,
      int intLiterals, int longLiterals, List<Long> pinnedLongs) {
    public DrawnMixed {
      roots = List.copyOf(roots);
      pinnedLongs = List.copyOf(pinnedLongs);
    }

    /**
     * The literal count the emitter is told, as the compiler's tables would give it: both
     * tables' where the roots read the int table, and the long table's alone where they do not,
     * since a kernel that holds no int literal reads only the long table, of that count.
     */
    public int numLiterals() {
      for (VarkaVectorIR root : roots) {
        if (readsIntLiteral(root)) {
          return intLiterals + longLiterals;
        }
      }
      return longLiterals;
    }

    private static boolean readsIntLiteral(VarkaVectorIR node) {
      if (node instanceof LiteralSlot l) {
        return l.lane() == LaneType.INT;
      }
      for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
        if (readsIntLiteral(child)) {
          return true;
        }
      }
      return false;
    }
  }

  /**
   * {@link #drawShape}'s twin over both lanes: the column and literal counts of each lane, the
   * depth and the roots, every root holding a long-lane node so that the kernel is one
   * (`VARKA-28.md` 9).
   */
  public static DrawnMixed drawMixedShape(Random rnd) {
    return drawMixed(rnd, false);
  }

  /**
   * {@link #drawMixedShape} with one case more among the int values: a year, a week or a last day
   * of a {@code TIMESTAMP_NTZ}'s date, the calendar node over a guarded narrowed long that the
   * compiler builds (VARKA-579). Seeded by {@link #NTZ_DAY_FUZZ_SEED}.
   */
  public static DrawnMixed drawMixedNtzDayShape(Random rnd) {
    return drawMixed(rnd, true);
  }

  private static DrawnMixed drawMixed(Random rnd, boolean ntzDays) {
    int intInputs = 1 + rnd.nextInt(2);
    int longInputs = 1 + rnd.nextInt(2);
    int intLiterals = rnd.nextInt(3);
    int longLiterals = rnd.nextInt(3);
    var shapes = new MixedShapes(rnd, intInputs, longInputs, intLiterals, longLiterals, ntzDays);
    int depth = 1 + rnd.nextInt(4);
    List<VarkaVectorIR> roots;
    if (rnd.nextInt(5) == 0) {
      roots = List.of(shapes.rootCond(depth));
    } else {
      int count = 1 + rnd.nextInt(3);
      var drawn = new ArrayList<VarkaVectorIR>();
      for (int i = 0; i < count; i++) {
        drawn.add(shapes.root(depth));
      }
      roots = distinct(drawn);
    }
    List<Long> pinned = shapes.pinnedLongs;
    return new DrawnMixed(roots, intInputs, intInputs + longInputs, intLiterals,
        longLiterals + pinned.size(), pinned);
  }

  /**
   * {@code Math.floorDiv(x, MICROS_PER_DAY)} on the long lane, the five nodes
   * {@code VarkaNodeCompiler.floorDivLong} builds for that divisor, which is package-private
   * there; {@code VarkaIrFuzzSuite} holds the two to the same IR. {@code slot} interns a long
   * constant in the literal table. Exact for every long {@code x}.
   */
  static VarkaVectorIR floorDivByDay(VarkaVectorIR x, LongFunction<LiteralSlot> slot) {
    int k = Long.numberOfTrailingZeros(DateTimeConstants.MICROS_PER_DAY);
    long odd = DateTimeConstants.MICROS_PER_DAY >> k;
    VarkaVectorIR y = new BitOp(BitOpKind.SHR, x, slot.apply(k));
    VarkaVectorIR down = new BitOp(BitOpKind.AND,
        new BitOp(BitOpKind.SHR, y, slot.apply(63L)), slot.apply(1 - odd));
    return new ConstDivide(new IntArith(IntOp.ADD, Overflow.WRAP, y, down), odd,
        (1L << (63 - k)) + odd);
  }

  /** {@code day} held to the range {@code VarkaNodeCompiler.ntzDay} guards an NTZ day to. */
  static VarkaVectorIR ntzGuard(VarkaVectorIR day) {
    return new GuardedRange(day, VarkaRangeAnalysis.NTZ_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS);
  }

  /** {@code node} with every column's ordinal moved up by {@code by}, the rest kept. */
  static VarkaVectorIR shiftColumns(VarkaVectorIR node, int by) {
    if (node instanceof ColumnRef c) {
      return new ColumnRef(c.ordinal() + by, c.lane());
    }
    VarkaVectorIR[] children = VarkaVectorIR.childrenOf(node);
    if (children.length == 0) {
      return node;
    }
    VarkaVectorIR[] shifted = new VarkaVectorIR[children.length];
    for (int k = 0; k < children.length; k++) {
      shifted[k] = shiftColumns(children[k], by);
    }
    return VarkaVectorIR.withChildren(node, shifted);
  }

  /**
   * The generator over both lanes: the int lane's trees are {@link Shapes}' - the calendar, the
   * divisions and the range sets among them - over the int columns, the long lane's are
   * {@link LongShapes}' over the long ones, and between them the two conversions, with the
   * arithmetic, the picks and the conditional over either lane above them. A widening is exact,
   * so its bound is its child's; a narrowing is a truncation, whose bound is the child's where
   * that fits an int, and is drawn in its ANSI form - over a range guard of the int range - only
   * there, since a guard that fires declines the batch and the reference has no spelling for
   * that. A checked mode is drawn only where the bounds rule its overflow out, as in the two
   * single-lane grammars. With {@code ntzDays} on, the int values also draw a calendar node over
   * a {@code TIMESTAMP_NTZ}'s guarded day ({@link #drawMixedNtzDayShape}).
   */
  public static final class MixedShapes {
    private static final long INT_MAX = Integer.MAX_VALUE;

    private final Random rnd;
    private final int intInputs;
    private final int longInputs;
    private final int intLiterals;
    private final int longLiterals;
    private final boolean ntzDays;
    /** The values of the long slots from {@code longLiterals} up, in slot order. */
    private final List<Long> pinnedLongs = new ArrayList<>();
    private int budget = 20;

    public MixedShapes(Random rnd, int intInputs, int longInputs, int intLiterals,
        int longLiterals) {
      this(rnd, intInputs, longInputs, intLiterals, longLiterals, false);
    }

    private MixedShapes(Random rnd, int intInputs, int longInputs, int intLiterals,
        int longLiterals, boolean ntzDays) {
      this.ntzDays = ntzDays;
      this.rnd = rnd;
      this.intInputs = intInputs;
      this.longInputs = longInputs;
      this.intLiterals = intLiterals;
      this.longLiterals = longLiterals;
    }

    private Gen intLeaf() {
      if (intLiterals > 0 && rnd.nextInt(4) == 0) {
        return new Gen(new LiteralSlot(rnd.nextInt(intLiterals)), LITERAL_BOUND);
      }
      return new Gen(new ColumnRef(rnd.nextInt(intInputs)), COLUMN_BOUND);
    }

    private Gen longLeaf() {
      if (longLiterals > 0 && rnd.nextInt(4) == 0) {
        return new Gen(new LiteralSlot(rnd.nextInt(longLiterals), LaneType.LONG),
            LONG_LITERAL_BOUND);
      }
      return new Gen(new ColumnRef(intInputs + rnd.nextInt(longInputs), LaneType.LONG),
          LONG_COLUMN_BOUND);
    }

    /** An int value whose magnitude stays within {@code bound}, saturating. */
    private static long intBound(long bound) {
      return Math.min(bound, INT_MAX + 1);
    }

    private Overflow mode(long bound, long limit) {
      if (bound > limit) {
        return Overflow.WRAP;
      }
      return switch (rnd.nextInt(3)) {
        case 0 -> Overflow.WRAP;
        case 1 -> Overflow.FAIL;
        default -> Overflow.NULL;
      };
    }

    public Gen intValue(int depth) {
      if (depth == 0 || budget <= 1) {
        return intLeaf();
      }
      budget -= 1;
      // With the flag off the bound is 7, so the committed draws take the same values.
      switch (rnd.nextInt(ntzDays ? 8 : 7)) {
        case 0: {
          // The LEGACY narrowing: the low 32 bits, of any value.
          Gen a = longValue(depth - 1);
          return new Gen(new NarrowLane(a.node(), LaneType.INT), intBound(a.bound()));
        }
        case 1: {
          // The ANSI narrowing, over a value that fits.
          Gen a = longValue(depth - 1);
          if (a.bound() > INT_MAX) {
            return new Gen(new NarrowLane(a.node(), LaneType.INT), INT_MAX + 1);
          }
          return new Gen(new NarrowLane(new GuardedRange(a.node(), Integer.MIN_VALUE,
              Integer.MAX_VALUE), LaneType.INT), a.bound());
        }
        case 2: {
          // The int lane's own grammar, over the int columns.
          var inner = new Shapes(rnd, intInputs, intLiterals, -1, -1);
          Gen g = inner.value(depth - 1);
          return new Gen(g.node(), intBound(g.bound()));
        }
        case 3: {
          Gen a = intValue(depth - 1);
          Gen b = rnd.nextBoolean() ? intLeaf() : intValue(depth - 1);
          long sum = satAdd(a.bound(), b.bound());
          IntOp op = rnd.nextBoolean() ? IntOp.ADD : IntOp.SUB;
          return new Gen(new IntArith(op, mode(sum, INT_MAX - 1), a.node(), b.node()),
              intBound(sum));
        }
        case 4: {
          Gen a = intValue(depth - 1);
          Gen b = intValue(depth - 1);
          VarkaVectorIR node = rnd.nextBoolean() ? new Greatest(a.node(), b.node())
              : new Least(a.node(), b.node());
          return new Gen(node, Math.max(a.bound(), b.bound()));
        }
        case 5: {
          Cond c = intCond(depth - 1);
          Gen a = intValue(depth - 1);
          Gen b = intValue(depth - 1);
          return new Gen(new IfElse(c, a.node(), b.node()), Math.max(a.bound(), b.bound()));
        }
        case 7:
          return ntzCalendar(depth);
        default:
          return intLeaf();
      }
    }

    private LiteralSlot pin(long value) {
      int at = pinnedLongs.indexOf(value);
      if (at < 0) {
        at = pinnedLongs.size();
        pinnedLongs.add(value);
      }
      return new LiteralSlot(longLiterals + at, LaneType.LONG);
    }

    /**
     * A year, a week or a last day of the day of a long count of microseconds, built as the
     * compiler builds it for a {@code TIMESTAMP_NTZ}: the calendar node over the range guard over
     * the narrowed floor division by a day. A count whose magnitude is itself inside the guard's
     * range is narrowed undivided. One draw in four adds a pinned whole number of days that puts
     * the day near one end of the range, where the narrowed calendar lowering is at most risk.
     * The guard is drawn only where the day's interval lies inside its range, so it never fires,
     * since a guard that fires declines the batch and the reference has no spelling for that.
     * Elsewhere the draw is the LEGACY narrowing of the count.
     */
    private Gen ntzCalendar(int depth) {
      // The lowering is several nodes, so it is charged more than the one already taken.
      budget -= 4;
      Gen a = longValue(depth - 1);
      boolean toEnd = rnd.nextInt(4) == 0;
      boolean high = toEnd && rnd.nextBoolean();
      int extra = toEnd ? rnd.nextInt(1001) : 0;
      Gen fallback = new Gen(new NarrowLane(a.node(), LaneType.INT), intBound(a.bound()));
      long b = a.bound();
      long perDay = DateTimeConstants.MICROS_PER_DAY;
      long min = VarkaRangeAnalysis.NTZ_MIN_DAYS;
      long max = VarkaChrono.NARROW_MAX_DAYS;
      // Producers inside the count would be guarded under a calendar node, and could fire.
      if (boundsOf(a.node()).guarded() > CHRONO_BOUND) {
        return fallback;
      }
      VarkaVectorIR count = a.node();
      long lo;
      long hi;
      // A magnitude past this many days is past the range, and k plus it could overflow.
      boolean small = b / perDay < max - min;
      long margin = b / perDay + 1 + extra;
      if (toEnd && small && margin <= (max - min) / 2) {
        long k = (high ? max - margin : min + margin) * perDay;
        count = new IntArith(IntOp.ADD, Overflow.WRAP, count, pin(k));
        lo = Math.floorDiv(k - b, perDay);
        hi = Math.floorDiv(k + b, perDay);
      } else if (b <= -min) {
        lo = -b;
        hi = b;
      } else if (small) {
        lo = Math.floorDiv(-b, perDay);
        hi = Math.floorDiv(b, perDay);
      } else {
        return fallback;
      }
      if (lo < min || hi > max) {
        return fallback;
      }
      boolean undivided = count == a.node() && b <= -min;
      VarkaVectorIR day = ntzGuard(new NarrowLane(
          undivided ? count : floorDivByDay(count, this::pin), LaneType.INT));
      long magnitude = Math.max(Math.abs(lo), Math.abs(hi));
      return switch (rnd.nextInt(3)) {
        case 0 -> new Gen(new Year(day), 40000L);
        case 1 -> new Gen(new WeekOfYear(new ThursdayOf(day)), 53L);
        default -> new Gen(new LastDay(day), magnitude + 31);
      };
    }

    public Gen longValue(int depth) {
      if (depth == 0 || budget <= 1) {
        return longLeaf();
      }
      budget -= 1;
      switch (rnd.nextInt(7)) {
        case 0:
        case 1: {
          // The widening, exact over every int.
          Gen a = intValue(depth - 1);
          return new Gen(new WidenLane(a.node(), LaneType.LONG), a.bound());
        }
        case 2: {
          // The long lane's own grammar, over the long columns.
          var inner = new LongShapes(rnd, longInputs, longLiterals);
          Gen g = inner.value(depth - 1);
          return new Gen(shiftColumns(g.node(), intInputs), g.bound());
        }
        case 3: {
          Gen a = longValue(depth - 1);
          Gen b = rnd.nextBoolean() ? longLeaf() : longValue(depth - 1);
          long sum = satAdd(a.bound(), b.bound());
          IntOp op = rnd.nextBoolean() ? IntOp.ADD : IntOp.SUB;
          return new Gen(new IntArith(op, mode(sum, Long.MAX_VALUE - 1), a.node(), b.node()),
              sum);
        }
        case 4: {
          Gen a = longValue(depth - 1);
          Gen b = longValue(depth - 1);
          VarkaVectorIR node = rnd.nextBoolean() ? new Greatest(a.node(), b.node())
              : new Least(a.node(), b.node());
          return new Gen(node, Math.max(a.bound(), b.bound()));
        }
        case 5: {
          Cond c = longCond(depth - 1);
          Gen a = longValue(depth - 1);
          Gen b = longValue(depth - 1);
          return new Gen(new IfElse(c, a.node(), b.node()), Math.max(a.bound(), b.bound()));
        }
        default:
          return longLeaf();
      }
    }

    public Cond intCond(int depth) {
      budget -= 1;
      if (depth == 0 || budget <= 1 || rnd.nextInt(3) == 0) {
        CompareOp[] ops = CompareOp.signed().toArray(new CompareOp[0]);
        CompareOp op = ops[rnd.nextInt(ops.length)];
        VarkaVectorIR left = intValue(depth).node();
        return new Compare(op, left, intValue(depth).node());
      }
      return switch (rnd.nextInt(4)) {
        case 0 -> {
          Cond left = intCond(depth - 1);
          yield new And(left, intCond(depth - 1));
        }
        case 1 -> {
          Cond left = intCond(depth - 1);
          yield new Or(left, intCond(depth - 1));
        }
        case 2 -> new Not(intCond(depth - 1));
        default -> new IsNotNull(new ColumnRef(rnd.nextInt(intInputs)));
      };
    }

    public Cond longCond(int depth) {
      budget -= 1;
      if (depth == 0 || budget <= 1 || rnd.nextInt(3) == 0) {
        CompareOp[] ops = CompareOp.signed().toArray(new CompareOp[0]);
        CompareOp op = ops[rnd.nextInt(ops.length)];
        VarkaVectorIR left = longValue(depth).node();
        return new Compare(op, left, longValue(depth).node());
      }
      return switch (rnd.nextInt(4)) {
        case 0 -> {
          Cond left = longCond(depth - 1);
          yield new And(left, longCond(depth - 1));
        }
        case 1 -> {
          Cond left = longCond(depth - 1);
          yield new Or(left, longCond(depth - 1));
        }
        case 2 -> new Not(longCond(depth - 1));
        default -> new IsNotNull(new ColumnRef(intInputs + rnd.nextInt(longInputs),
            LaneType.LONG));
      };
    }

    /**
     * An output root: a long-lane value, or an int-lane one that holds a narrowing, at the root or
     * under an add, so that every root of the kernel is driven at the long lane.
     */
    public VarkaVectorIR root(int depth) {
      if (rnd.nextBoolean()) {
        return longValue(depth).node();
      }
      Gen narrowed = intValue(0);
      Gen a = longValue(Math.max(0, depth - 1));
      VarkaVectorIR narrow = new NarrowLane(a.node(), LaneType.INT);
      if (rnd.nextBoolean()) {
        return narrow;
      }
      Gen b = rnd.nextBoolean() ? narrowed : intValue(Math.max(0, depth - 1));
      return new IntArith(rnd.nextBoolean() ? IntOp.ADD : IntOp.SUB, Overflow.WRAP, narrow,
          b.node());
    }

    /** A selection root: a long-lane condition, or an int one over a narrowing. */
    public Cond rootCond(int depth) {
      if (rnd.nextBoolean()) {
        return longCond(depth);
      }
      CompareOp[] ops = CompareOp.signed().toArray(new CompareOp[0]);
      CompareOp op = ops[rnd.nextInt(ops.length)];
      VarkaVectorIR narrow = new NarrowLane(longValue(Math.max(0, depth - 1)).node(),
          LaneType.INT);
      return new Compare(op, narrow, intValue(Math.max(0, depth - 1)).node());
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The conversions to a floating lane (VARKA-343).
  // ---------------------------------------------------------------------------------------------

  /**
   * The seed of the floating conversions' corpus: trees over an int, a bigint, a float and a
   * double column that convert to a floating lane and between the two, with the arithmetic, the
   * picks and the conditional over each lane above them. A sequence of its own, so that drawing
   * it moves no committed corpus.
   */
  public static final long FLOATING_CAST_FUZZ_SEED = 20261102L;

  /** The four columns' lanes, by ordinal: an int, a bigint, a float and a double. */
  public static final List<LaneType> FLOATING_CAST_COLUMNS =
      List.of(LaneType.INT, LaneType.LONG, LaneType.FLOAT, LaneType.DOUBLE);

  /** The literal slots each table holds: the int table's two, the long table's two. */
  public static final int FLOATING_CAST_LITERALS = 2;

  /**
   * One draw of the floating conversions' corpus: one to three roots of one kernel - each kept
   * only where its drive is the first root's, since roots of two drives share none - over the
   * four columns of {@link #FLOATING_CAST_COLUMNS}, reading both literal tables.
   */
  public static List<VarkaVectorIR> drawFloatingCastShape(Random rnd) {
    var shapes = new FloatingCastShapes(rnd);
    int depth = 1 + rnd.nextInt(4);
    LaneType[] lanes = {LaneType.FLOAT, LaneType.DOUBLE, LaneType.INT, LaneType.LONG};
    // A floating root three times in four: the integral roots are there to share its kernel.
    VarkaVectorIR first = shapes.value(lanes[rnd.nextInt(2)], depth);
    LaneType drive = VarkaKernelPlan.emissionLane(first, VarkaEmitOptions.DEFAULTS);
    var drawn = new ArrayList<VarkaVectorIR>(List.of(first));
    int more = rnd.nextInt(3);
    for (int k = 0; k < more; k++) {
      VarkaVectorIR root = shapes.value(lanes[rnd.nextInt(lanes.length)], depth);
      if (VarkaKernelPlan.emissionLane(root, VarkaEmitOptions.DEFAULTS) == drive) {
        drawn.add(root);
      }
    }
    return distinct(drawn);
  }

  /**
   * The generator of {@link #drawFloatingCastShape}: a value at a lane is a leaf of it, a
   * {@link ConvertLane} into it (into a floating lane from an integral lane or the other
   * floating one, into an integral lane from a floating one), a wrapping {@code +}, {@code -} or
   * {@code *}, a pick, or a conditional over a comparison at the same lane or at another one,
   * crossed. No division and no checked mode; a conversion to an integral lane wraps, and one to
   * the long lane is admitted at every named level, and its draw declines at the unknown one
   * (VARKA-343).
   */
  static final class FloatingCastShapes {
    private final Random rnd;
    private int budget = 16;

    FloatingCastShapes(Random rnd) {
      this.rnd = rnd;
    }

    private VarkaVectorIR leaf(LaneType lane) {
      if (rnd.nextInt(4) == 0) {
        return new LiteralSlot(rnd.nextInt(FLOATING_CAST_LITERALS), lane);
      }
      return new ColumnRef(FLOATING_CAST_COLUMNS.indexOf(lane), lane);
    }

    VarkaVectorIR value(LaneType lane, int depth) {
      if (depth <= 0 || budget <= 0 || rnd.nextInt(5) == 0) {
        return leaf(lane);
      }
      budget--;
      int pick = rnd.nextInt(lane.isFloating() ? 7 : 6);
      return switch (pick) {
        case 0 -> new IntArith(IntOp.values()[rnd.nextInt(3)], Overflow.WRAP,
            value(lane, depth - 1), value(lane, depth - 1));
        case 1 -> rnd.nextBoolean() ? new Greatest(value(lane, depth - 1), value(lane, depth - 1))
            : new Least(value(lane, depth - 1), value(lane, depth - 1));
        case 2 -> new IfElse(new Compare(signedOp(), value(lane, depth - 1),
            value(lane, depth - 1)), value(lane, depth - 1), value(lane, depth - 1));
        case 3 -> leaf(lane);
        case 4 -> new IfElse(crossed(lane, depth - 1), value(lane, depth - 1),
            value(lane, depth - 1));
        // An integral lane converts from a floating one, F2I, D2I, F2L or D2L (part 343b2).
        case 5 -> lane.isFloating() ? new ConvertLane(value(source(lane), depth - 1), lane)
            : new ConvertLane(value(rnd.nextBoolean() ? LaneType.FLOAT : LaneType.DOUBLE,
                depth - 1), lane);
        default -> new ConvertLane(value(source(lane), depth - 1), lane);
      };
    }

    /**
     * A comparison at another column lane than {@code lane}, crossed to {@code lane}: the choice
     * between two values of one lane made by a condition of another (VARKA-343, the lane
     * crossing).
     */
    private Cond crossed(LaneType lane, int depth) {
      var others = FLOATING_CAST_COLUMNS.stream().filter(l -> l != lane).toList();
      LaneType other = others.get(rnd.nextInt(others.size()));
      return new CrossLane(new Compare(signedOp(), value(other, depth), value(other, depth)), lane);
    }

    /**
     * A signed comparison: the unsigned ones take an integral lane only, and the floating lanes
     * are what this generator draws. The five are drawn in the enum's order, so the draws are
     * the ones this generator made before the unsigned comparisons joined the enum.
     */
    private CompareOp signedOp() {
      List<CompareOp> ops = CompareOp.signed();
      return ops.get(rnd.nextInt(ops.size()));
    }

    /** A source a floating {@code lane} converts from: either integral lane or the other kind. */
    private LaneType source(LaneType lane) {
      return switch (rnd.nextInt(3)) {
        case 0 -> LaneType.INT;
        case 1 -> LaneType.LONG;
        default -> lane == LaneType.FLOAT ? LaneType.DOUBLE : LaneType.FLOAT;
      };
    }
  }
}
