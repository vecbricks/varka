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

package org.apache.spark.sql.catalyst.expressions.codegen.varka

import java.time.LocalDate
import java.util.{OptionalLong, Random}
import java.util.function.{IntConsumer, IntUnaryOperator}

import scala.collection.mutable
import scala.jdk.CollectionConverters._

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.{
  BoolOutput, CondValue, Greatest, IfElse, Least}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.{
  AddMonths, DayOfMonth, DayOfYear, LastDay, MakeDate, Month, Quarter, TruncDate,
  TruncDateDynamic, WeekOfYear, Year}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.{
  And, BoolColumn, BoolCompare, BoolNullSafeEq, Compare, CondConst, CondIf, CrossLane, InRanges,
  IsNotNull, IsNull, Not, NullSafeEqual, Or}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.{
  ConvertLane, GuardedRange, NarrowLane, ReinterpretLane, WidenLane}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.{
  AddDays, DateDiff, DayOfWeek, DayOfWeekIso, GuardedDay, NextDay, SubDays, ThursdayOf, WeekDay}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.{
  InterleaveDecimal, PairMul, ScaleDown, WideMul, WidenDecimal}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.{
  BoundedDivide, ClockField, ConstDivide, FloatRemainder, IntDivide, PairRemainder}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.{
  CanonicalBits, HashStep}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.{
  BitCount, BitOp, IntArith, IntNeg}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIrGrammar._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{
  ColumnRef, DecimalColumn, DecimalPair, DecimalWord, LiteralSlot, NullValue, WordConst}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.{
  Fma, MathBinary, MathFinish, MathUnary, TableLookup}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRangeAnalysis.{GuardPolicy, Kind}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.{
  CanonicalFloat, RoundToIntegral, RoundToScale}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaValueRange.{Bounded, Range, UNKNOWN}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.{
  ToInstant, ToInstantKept, ToLocal}
import org.apache.spark.sql.catalyst.util.DateTimeUtils

/**
 * The value-range lattice and the analysis over it (VARKA-84).
 *
 * Three groups of tests. The lattice laws: every operation saturates to unknown instead of
 * wrapping, hull is a join, a product contains every corner, unknown absorbs. The transfer
 * functions: one test per row of `VARKA-84.md` table 3.4, each against the interval the table
 * gives, so "reproduced, not tightened" is asserted rather than reviewed. And the property test
 * milestone 5's section 2.15 says the task is not done without: over random IR from the shared
 * grammar, random literal tables and random lane rows with nulls, at every node and for the
 * kind its slot gives it, the interval the analysis reports contains the value the reference
 * evaluator computes, on every row the runtime guards would let through.
 *
 * `VARKA-84.md` section 9 records this property test and an equivalence test run against the
 * two functions the analysis replaced, answer for answer over the same trees. Budget:
 * `-Dvarka.range.trees` (default 10000) and `-Dvarka.range.seed` (default fixed), on the fuzz
 * suite's precedent.
 */
class VarkaRangeAnalysisSuite extends SparkFunSuite with VarkaTestWatchdog {

  private val seed = sys.props.get("varka.range.seed").map(_.toLong).getOrElse(20260916L)
  private val trees = sys.props.get("varka.range.trees").map(_.toInt).getOrElse(10000)

  private def lits(values: Int*): IntUnaryOperator = i => values(i)
  private val noLits: IntUnaryOperator = _ => throw new IllegalStateException("no literal slots")

  private def analysis(node: VarkaVectorIR, kind: Kind, policy: GuardPolicy,
      literals: IntUnaryOperator): Range = VarkaRangeAnalysis.range(node, kind, policy, literals)

  private def day(node: VarkaVectorIR, policy: GuardPolicy, literals: IntUnaryOperator = noLits) =
    analysis(node, Kind.DAY, policy, literals)
  private def int(node: VarkaVectorIR, literals: IntUnaryOperator = noLits) =
    analysis(node, Kind.INT, GuardPolicy.NONE, literals)

  private val contract = VarkaRangeAnalysis.CONTRACT
  private val narrow = VarkaRangeAnalysis.NARROW
  private def sym(m: Long): Range = VarkaValueRange.symmetric(m)
  private def r(lo: Long, hi: Long): Range = VarkaValueRange.of(lo, hi)

  // ---------------------------------------------------------------------------------------
  // The lattice
  // ---------------------------------------------------------------------------------------

  test("every operation saturates to unknown at the Long extremes instead of wrapping") {
    val top = r(Long.MaxValue - 1, Long.MaxValue)
    val bottom = r(Long.MinValue, Long.MinValue + 1)
    assert(top.shift(0, 1) === UNKNOWN)
    assert(bottom.shift(-1, 0) === UNKNOWN)
    assert(top.add(r(1, 1)) === UNKNOWN)
    assert(bottom.sub(r(1, 1)) === UNKNOWN)
    assert(sym(Long.MaxValue).mul(sym(2)) === UNKNOWN)
    assert(r(Long.MinValue, 0).neg() === UNKNOWN)
    assert(r(Long.MinValue, 0).abs() === UNKNOWN)
    assert(r(Long.MinValue, 0).magnitude().isEmpty)
    // The VARKA-63 case stated of the type: two nested bounds whose product passes 2^63 come
    // back unknown, not wrapped to something small and positive, and unknown proves nothing.
    val big = sym(1L << 40)
    assert(big.mul(big) === UNKNOWN)
    assert(!UNKNOWN.fitsInt())
    assert(!UNKNOWN.within(Long.MinValue, Long.MaxValue))
  }

  test("unknown absorbs every operation") {
    val b = r(-3, 5)
    assert(UNKNOWN.shift(1, 2) === UNKNOWN)
    assert(UNKNOWN.hull(b) === UNKNOWN && b.hull(UNKNOWN) === UNKNOWN)
    assert(UNKNOWN.add(b) === UNKNOWN && b.add(UNKNOWN) === UNKNOWN)
    assert(UNKNOWN.sub(b) === UNKNOWN && b.sub(UNKNOWN) === UNKNOWN)
    assert(UNKNOWN.mul(b) === UNKNOWN && b.mul(UNKNOWN) === UNKNOWN)
    assert(UNKNOWN.neg() === UNKNOWN && UNKNOWN.abs() === UNKNOWN)
    assert(UNKNOWN.magnitude().isEmpty)
  }

  test("hull is commutative, associative and idempotent; shift composes; products hold corners") {
    val rnd = new Random(seed)
    def draw(): Range = {
      val a = rnd.nextLong() >> rnd.nextInt(64)
      val b = rnd.nextLong() >> rnd.nextInt(64)
      r(math.min(a, b), math.max(a, b))
    }
    for (_ <- 0 until 5000) {
      val (a, b, c) = (draw(), draw(), draw())
      assert(a.hull(b) === b.hull(a))
      assert(a.hull(b).hull(c) === a.hull(b.hull(c)))
      assert(a.hull(a) === a)
      // A shift is an interval too, so its low end is at or below its high end - which is how
      // every transfer function calls it; an inverted pair is a caller's bug and throws.
      val (d1, d2) = (rnd.nextInt(1000) - 500, rnd.nextInt(1000) - 500)
      val (s1, s2) = (math.min(d1, d2), math.max(d1, d2))
      val twice = a.shift(s1, s2).shift(s1, s2)
      val once = a.shift(2L * s1, 2L * s2)
      assert(twice === once || twice === UNKNOWN || once === UNKNOWN)
      (a.mul(b), a, b) match {
        case (p: Bounded, x: Bounded, y: Bounded) =>
          // A bounded product means every corner product was exact, so plain `*` is exact here.
          for (u <- Seq(x.lo, x.hi); v <- Seq(y.lo, y.hi)) {
            assert(p.lo <= u * v && u * v <= p.hi, s"$p misses corner $u * $v")
          }
        case _ =>
      }
    }
  }

  test("the queries: magnitude, fitsInt, within, abs") {
    assert(r(-3, 5).magnitude().getAsLong === 5)
    assert(r(-7, 5).magnitude().getAsLong === 7)
    assert(sym(9).magnitude().getAsLong === 9)
    assert(r(Int.MinValue, Int.MaxValue).fitsInt())
    assert(!r(Int.MinValue.toLong - 1, 0).fitsInt() && !r(0, Int.MaxValue.toLong + 1).fitsInt())
    assert(r(2, 3).within(1, 4) && !r(2, 5).within(1, 4))
    assert(r(2, 3).abs() === r(2, 3))
    assert(r(-3, -2).abs() === r(2, 3))
    assert(r(-3, 5).abs() === r(0, 5))
    assert(r(-3, 5).neg() === r(-5, 3))
    assert(r(1, 2).sub(r(10, 20)) === r(-19, -8))
    intercept[IllegalArgumentException](VarkaValueRange.of(1, 0))
    intercept[IllegalArgumentException](VarkaValueRange.symmetric(-1))
  }

  // ---------------------------------------------------------------------------------------
  // The transfer functions, one test per row of table 3.4
  // ---------------------------------------------------------------------------------------

  private val c0 = new ColumnRef(0)
  private val c1 = new ColumnRef(1)
  private val slot0 = new LiteralSlot(0)
  private val slot1 = new LiteralSlot(1)

  test("table 3.4: a column is the contract under DAY and unknown under INT") {
    assert(day(c0, GuardPolicy.NONE) === contract)
    assert(day(c0, GuardPolicy.ARMED) === contract)
    assert(int(c0) === UNKNOWN)
  }

  test("table 3.4: a literal is itself under DAY and symmetric under INT") {
    val l = lits(-7, 12)
    assert(day(slot0, GuardPolicy.NONE, l) === r(-7, -7))
    assert(day(slot1, GuardPolicy.ARMED, l) === r(12, 12))
    assert(int(slot0, l) === sym(7))
    assert(int(slot1, l) === sym(12))
    assert(int(new LiteralSlot(0), lits(Int.MinValue)) === sym(1L << 31))
  }

  test("table 3.4: a literal day shift moves the interval by exactly its value, same policy") {
    val l = lits(10)
    assert(day(new AddDays(c0, slot0), GuardPolicy.NONE, l) === contract.shift(10, 10))
    assert(day(new SubDays(c0, slot0), GuardPolicy.NONE, l) === contract.shift(-10, -10))
    // Same policy below: a column offset under a literal shift is still unguarded under NONE.
    assert(day(new AddDays(new AddDays(c0, c1), slot0), GuardPolicy.NONE, l) === UNKNOWN)
    assert(day(new AddDays(new AddDays(c0, c1), slot0), GuardPolicy.ARMED, l) ===
      narrow.shift(10, 10))
    assert(int(new AddDays(c0, slot0), l) === UNKNOWN)
  }

  test("table 3.4: a column day offset is unknown under NONE and the narrow range under ARMED") {
    assert(day(new AddDays(c0, c1), GuardPolicy.NONE) === UNKNOWN)
    assert(day(new SubDays(c0, c1), GuardPolicy.NONE) === UNKNOWN)
    assert(day(new AddDays(c0, c1), GuardPolicy.ARMED) === narrow)
    assert(day(new SubDays(c0, c1), GuardPolicy.ARMED) === narrow)
    // Only over a child the analysis knows: an unknown child stays unknown even when armed.
    assert(day(new AddDays(new IntArith(IntOp.ADD, Overflow.WRAP, c0, c1), c1),
      GuardPolicy.ARMED) === UNKNOWN)
  }

  test("table 3.4: next_day shifts by 1 to 7 and the Thursday by -3 to 3, same policy") {
    assert(day(new NextDay(c0, c1), GuardPolicy.NONE) === contract.shift(1, 7))
    assert(day(new NextDay(new AddDays(c0, c1), c1), GuardPolicy.NONE) === UNKNOWN)
    assert(day(new NextDay(new AddDays(c0, c1), c1), GuardPolicy.ARMED) === narrow.shift(1, 7))
    assert(day(new ThursdayOf(c0), GuardPolicy.NONE) === contract.shift(-3, 3))
    assert(day(new ThursdayOf(new AddDays(c0, c1)), GuardPolicy.NONE) === UNKNOWN)
    assert(int(new NextDay(c0, c1)) === UNKNOWN && int(new ThursdayOf(c0)) === UNKNOWN)
  }

  test("table 3.4: add_months shifts by 28m..31m for a literal, the guard's extremes for a " +
      "column, and re-arms its child") {
    val l = lits(3, -2)
    assert(day(new AddMonths(c0, slot0), GuardPolicy.NONE, l) === contract.shift(84, 93))
    assert(day(new AddMonths(c0, slot1), GuardPolicy.NONE, l) === contract.shift(-62, -56))
    val guard = (31L * VarkaChrono.MONTH_ARITH_MIN_MONTHS, 31L * VarkaChrono.MONTH_ARITH_MAX_MONTHS)
    assert(day(new AddMonths(c0, c1), GuardPolicy.NONE) === contract.shift(guard._1, guard._2))
    // The child is asked under ARMED whatever the caller's policy: the producer is bounded here.
    assert(day(new AddMonths(new AddDays(c0, c1), slot0), GuardPolicy.NONE, l) ===
      narrow.shift(84, 93))
    assert(int(new AddMonths(c0, slot0), l) === UNKNOWN)
  }

  test("table 3.4: last_day and trunc shift by 0..30 and -365..0 and re-arm their child") {
    assert(day(new LastDay(c0), GuardPolicy.NONE) === contract.shift(0, 30))
    assert(day(new LastDay(new AddDays(c0, c1)), GuardPolicy.NONE) === narrow.shift(0, 30))
    assert(day(new TruncDate(c0, TruncLevel.YEAR), GuardPolicy.NONE) === contract.shift(-365, 0))
    assert(day(new TruncDate(new AddDays(c0, c1), TruncLevel.MONTH), GuardPolicy.NONE) ===
      narrow.shift(-365, 0))
    assert(day(new TruncDateDynamic(c0, c1), GuardPolicy.NONE) === contract.shift(-365, 0))
    assert(day(new TruncDateDynamic(new AddDays(c0, c1), c1), GuardPolicy.NONE) ===
      narrow.shift(-365, 0))
    assert(int(new LastDay(c0)) === UNKNOWN && int(new TruncDate(c0, TruncLevel.YEAR)) === UNKNOWN)
  }

  test("table 3.4: make_date is the whole years of the narrow range, children unqueried") {
    val md = new MakeDate(c0, c1, new IntArith(IntOp.MUL, Overflow.WRAP, c0, c1), false)
    val expected = r(
      LocalDate.of(VarkaChrono.MAKE_DATE_MIN_YEAR, 1, 1).toEpochDay,
      LocalDate.of(VarkaChrono.MAKE_DATE_MAX_YEAR, 12, 31).toEpochDay)
    assert(day(md, GuardPolicy.NONE) === expected)
    assert(day(md, GuardPolicy.ARMED) === expected)
    assert(expected.within(VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS))
    assert(int(md) === UNKNOWN)
  }

  test("table 3.4: a GuardedDay is the narrow range whatever its child") {
    assert(day(new GuardedDay(new IntArith(IntOp.MUL, Overflow.WRAP, c0, c1)),
      GuardPolicy.NONE) === narrow)
    assert(day(new GuardedDay(c0), GuardPolicy.ARMED) === narrow)
    assert(int(new GuardedDay(c0)) === UNKNOWN)
  }

  test("table 3.4: greatest, least and if are hulls under DAY and unknown under INT") {
    val l = lits(5)
    val shifted = new AddDays(c0, slot0)
    val cond = new Compare(CompareOp.LT, c0, c1)
    for (node <- Seq(new Greatest(c0, shifted), new Least(shifted, c0), new IfElse(cond, c0,
        shifted))) {
      assert(day(node, GuardPolicy.NONE, l) === contract.hull(contract.shift(5, 5)))
      assert(int(node, l) === UNKNOWN)
    }
    // Unknown if either branch is.
    assert(day(new Greatest(c0, new AddDays(c0, c1)), GuardPolicy.NONE) === UNKNOWN)
    assert(day(new Greatest(c0, new AddDays(c0, c1)), GuardPolicy.ARMED) === contract.hull(narrow))
  }

  test("table 3.4: datediff is the widest difference of its operands' unguarded days") {
    val l = lits(10)
    val (lo, hi) = (VarkaChrono.CONTRACT_MIN_DAYS.toLong, VarkaChrono.CONTRACT_MAX_DAYS.toLong)
    assert(int(new DateDiff(c0, c1)) === sym(hi - lo))
    assert(int(new DateDiff(new AddDays(c0, slot0), c1), l) === sym(hi + 10 - lo))
    // Unguarded: a column offset under datediff is not bounded, and neither is the difference.
    assert(int(new DateDiff(new AddDays(c0, c1), c1)) === UNKNOWN)
    // A calendar node inside an operand re-arms, so the same producer under last_day is bounded.
    assert(int(new DateDiff(new LastDay(new AddDays(c0, c1)), c1)) ===
      sym(VarkaChrono.NARROW_MAX_DAYS.toLong + 30 - lo))
    // An operand interval that leaves int32 is refused: the lane that produced it wrapped.
    assert(int(new DateDiff(new AddDays(c0, slot0), c1), lits(Int.MaxValue)) === UNKNOWN)
    assert(day(new DateDiff(c0, c1), GuardPolicy.ARMED) === UNKNOWN)
  }

  test("table 3.4: the calendar fields are their constants, children unqueried") {
    val expected = Seq[(VarkaVectorIR, Long)](
      new Year(c0) -> VarkaChrono.YEAR_FIELD_MAGNITUDE, new Month(c0) -> 12,
      new DayOfMonth(c0) -> 31, new Quarter(c0) -> 4, new DayOfYear(c0) -> 366,
      new WeekOfYear(c0) -> 53, new DayOfWeek(c0) -> 7, new DayOfWeekIso(c0) -> 7,
      new WeekDay(c0) -> 6)
    for ((node, m) <- expected) {
      assert(int(node) === sym(m), node)
      assert(day(node, GuardPolicy.ARMED) === UNKNOWN, node)
    }
    // Over an unknown child the constants still hold: the compiler admitted the child first.
    assert(int(new Year(new IntArith(IntOp.MUL, Overflow.WRAP, c0, c1))) ===
      sym(VarkaChrono.YEAR_FIELD_MAGNITUDE))
  }

  test("the year constant covers the whole admitted day range") {
    // The admitted range reaches NARROW_DECOMPOSE_MAX_DAYS upward and NARROW_MIN_DAYS downward;
    // the year bound has to cover both ends, and the top end is the wider one.
    val top = LocalDate.ofEpochDay(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS).getYear
    val bottom = LocalDate.ofEpochDay(VarkaChrono.NARROW_MIN_DAYS).getYear
    assert(VarkaChrono.YEAR_FIELD_MAGNITUDE === math.max(math.abs(bottom), top))
    assert(top > 40000, s"the pre-task-84 constant of 40000 would have been enough only if the " +
      s"admitted range stopped short of year $top")
  }

  test("table 3.4: int arithmetic is the sum or product of magnitudes, symmetric, saturating") {
    val l = lits(-3, 7)
    val year = new Year(c0)
    val ym = VarkaChrono.YEAR_FIELD_MAGNITUDE.toLong
    assert(int(new IntArith(IntOp.ADD, Overflow.WRAP, slot0, slot1), l) === sym(10))
    assert(int(new IntArith(IntOp.SUB, Overflow.WRAP, slot0, slot1), l) === sym(10))
    assert(int(new IntArith(IntOp.MUL, Overflow.WRAP, slot0, slot1), l) === sym(21))
    assert(int(new IntArith(IntOp.MUL, Overflow.FAIL, year, slot1), l) === sym(7 * ym))
    assert(int(new IntArith(IntOp.ADD, Overflow.WRAP, year, c0)) === UNKNOWN)
    assert(int(new IntNeg(Overflow.FAIL, slot0), l) === sym(3))
    assert(int(new IntNeg(Overflow.FAIL, c0)) === UNKNOWN)
    // Nested products past 2^63 come back unknown, not small and positive.
    val huge = lits(Int.MaxValue)
    val big = new LiteralSlot(0)
    var product: VarkaVectorIR = big
    for (_ <- 0 until 3) product = new IntArith(IntOp.MUL, Overflow.WRAP, product, big)
    assert(int(product, huge) === UNKNOWN)
    assert(day(new IntArith(IntOp.ADD, Overflow.WRAP, slot0, slot1), GuardPolicy.ARMED, l) ===
      UNKNOWN)
  }

  test("a typed null is its zero at the int and the long lane and unknown at every other lane") {
    assert(day(new NullValue(LaneType.INT), GuardPolicy.NONE) === r(0, 0))
    assert(int(new NullValue(LaneType.INT)) === r(0, 0))
    // The long lane is ranged for its integer value (VARKA-104), never as days.
    assert(int(new NullValue(LaneType.LONG)) === r(0, 0))
    assert(day(new NullValue(LaneType.LONG), GuardPolicy.ARMED) === UNKNOWN)
    // A floating null's zero is no integer (VARKA-578).
    for (lane <- Seq(LaneType.BYTE, LaneType.SHORT, LaneType.FLOAT, LaneType.DOUBLE)) {
      assert(int(new NullValue(lane)) === UNKNOWN, lane)
      assert(day(new NullValue(lane), GuardPolicy.ARMED) === UNKNOWN, lane)
    }
  }

  test("a constant division over an int interval past int32 is bounded by the int range, " +
      "since the lane it divides has wrapped") {
    // p is the popcount to the fifth power, [0, 2^30], so p + p is [0, 2^31]: one past int32.
    // With every bit of c set the sum wraps to Int.MinValue, whose quotient is negative.
    val count = new BitCount(c0)
    var p: VarkaVectorIR = count
    for (_ <- 0 until 4) p = new IntArith(IntOp.MUL, Overflow.WRAP, p, count)
    val sum = new IntArith(IntOp.ADD, Overflow.WRAP, p, p)
    assert(int(sum) === r(0, 1L << 31))
    for (d <- Seq(12, -12, 2)) {
      val quotient = new ConstDivide(sum, d)
      val bound = VarkaRangeAnalysis.INT_RANGE.divideBy(d)
      assert(int(quotient) === bound, s"divisor $d")
      val value = VarkaReferenceEvaluator.evalValue(quotient, Seq(Some(-1)), Array.empty[Int]).get
      assert(value === Int.MinValue / d)
      assert(bound.asInstanceOf[Bounded].lo <= value && value <= bound.asInstanceOf[Bounded].hi)
    }
    // A symmetric interval past int32 takes the same bound, which lies inside its own quotient.
    val twice = new IntArith(IntOp.ADD, Overflow.WRAP, slot0, slot0)
    assert(int(new ConstDivide(twice, 12), lits(Int.MaxValue)) ===
      r(Int.MinValue / 12, Int.MaxValue / 12))
    // Over an interval within int32 the lane is the value, so the child's own ends stand.
    assert(int(new ConstDivide(count, 2)) === r(0, 32))
    // An unbounded child is not bounded by dividing it.
    assert(int(new ConstDivide(c0, 12)) === UNKNOWN)
  }

  test("a constant division on the long lane keeps a dividend past int32 as it is") {
    val literals = new VarkaRangeAnalysis.Literals(noLits, _ => OptionalLong.of(1000000000000L))
    val quotient = new ConstDivide(new LiteralSlot(0, LaneType.LONG), 10L, 1L << 52)
    assert(VarkaRangeAnalysis.range(quotient, Kind.INT, GuardPolicy.NONE, literals,
      VarkaRangeAnalysis.NO_COLUMNS) === r(100000000000L, 100000000000L))
  }

  test("table 3.4: a condition has no value") {
    val cond = new Compare(CompareOp.LT, c0, c1)
    for (node <- Seq[VarkaVectorIR](cond, new And(cond, cond), new Or(cond, cond), new Not(cond),
        new IsNotNull(c0))) {
      assert(day(node, GuardPolicy.ARMED) === UNKNOWN)
      assert(int(node) === UNKNOWN)
    }
  }

  test("table 3.4: a narrowed popcount of a bigint is 0 to 64 and a narrowed anything else is " +
      "unknown") {
    val l0 = new ColumnRef(0, LaneType.LONG)
    val popcount = new NarrowLane(new BitCount(l0))
    assert(int(popcount) === r(0, 64))
    // Only the int kind has the answer; a day slot's guard cannot rest on a count.
    assert(day(popcount, GuardPolicy.ARMED) === UNKNOWN)
    // A popcount under any other node before the narrowing is not the arm's shape, and a widened
    // arm would be unsound: the narrowing keeps the low 32 bits of whatever the node computes.
    val wrapped = Seq[VarkaVectorIR](
      new NarrowLane(new BitOp(BitOpKind.SHL, new BitCount(l0), l0)),
      new NarrowLane(new IntArith(IntOp.ADD, Overflow.WRAP, new BitCount(l0), l0)),
      new NarrowLane(l0))
    for (node <- wrapped) {
      assert(int(node) === UNKNOWN, node.toString)
    }
    // As an int-lane consumer reads it: the count plus one is bounded, so it cannot wrap.
    assert(int(new IntArith(IntOp.ADD, Overflow.WRAP, popcount, new LiteralSlot(0)), lits(1)) ===
      r(-1, 65))
  }

  test("VARKA-379: the columns an answer rests on are reported, and only those") {
    // The column bound is checked per batch on exactly the columns reported, so a column left
    // out is an assumption again, and one reported needlessly declines batches it need not.
    def rests(node: VarkaVectorIR, kind: Kind, policy: GuardPolicy,
        literals: IntUnaryOperator = noLits): Set[Int] = {
      val seen = mutable.Set[Int]()
      VarkaRangeAnalysis.range(node, kind, policy, literals, (i => seen += i): IntConsumer)
      seen.toSet
    }
    val l = lits(1)
    // A bare column, a literal shift over one, and both arms of a hull rest on the bound.
    assert(rests(c0, Kind.DAY, GuardPolicy.ARMED) === Set(0))
    assert(rests(new AddDays(c0, slot0), Kind.DAY, GuardPolicy.ARMED, l) === Set(0))
    assert(rests(new Greatest(c0, c1), Kind.DAY, GuardPolicy.NONE) === Set(0, 1))
    assert(rests(new LastDay(c1), Kind.DAY, GuardPolicy.NONE) === Set(1))
    // So does a datediff's magnitude, which removes an overflow check above it.
    assert(rests(new DateDiff(c0, c1), Kind.INT, GuardPolicy.NONE) === Set(0, 1))
    assert(rests(new IntArith(IntOp.MUL, Overflow.WRAP, new DateDiff(c0, c1), slot0),
      Kind.INT, GuardPolicy.NONE, l) === Set(0, 1))
    // A column-offset shift is held to the narrow range by its own guard, and a GuardedDay by
    // its check: neither rests on the column below it. An int column is never a day.
    assert(rests(new AddDays(c0, c1), Kind.DAY, GuardPolicy.ARMED) === Set())
    assert(rests(new GuardedDay(new AddDays(c0, slot0)), Kind.DAY, GuardPolicy.ARMED) === Set())
    assert(rests(c0, Kind.INT, GuardPolicy.NONE) === Set())
    // The calendar fields answer their constants without asking the child.
    assert(rests(new Year(c0), Kind.INT, GuardPolicy.NONE) === Set())
  }

  // ---------------------------------------------------------------------------------------
  // The property test
  // ---------------------------------------------------------------------------------------

  /** How a column's lanes are drawn, from the slots it sits in; the first listed wins. */
  private object Role extends Enumeration {
    val Level, Months, Day, Offset, Int = Value
  }

  /** Every (node, kind) pair the analysis is asked about, and the role of every column. */
  private def walk(root: VarkaVectorIR): (Seq[(VarkaVectorIR, Kind)], Map[Int, Role.Value]) = {
    val asked = mutable.ArrayBuffer.empty[(VarkaVectorIR, Kind)]
    val roles = mutable.Map.empty[Int, Role.Value]
    def role(ordinal: Int, r: Role.Value): Unit =
      roles.update(ordinal, roles.get(ordinal).map(old => if (r < old) r else old).getOrElse(r))
    def leafRole(n: VarkaVectorIR, r: Role.Value): Unit = n match {
      case c: ColumnRef => role(c.ordinal(), r)
      case _ =>
    }
    def value(n: VarkaVectorIR, kind: Kind): Unit = {
      asked += ((n, kind))
      n match {
        case c: ColumnRef => role(c.ordinal(), if (kind == Kind.DAY) Role.Day else Role.Int)
        // A long-lane leaf, which no range rule reads.
        case _: DecimalColumn =>
        case _: DecimalWord =>
        case _: DecimalPair =>
        case _: LiteralSlot =>
        case _: WordConst =>
        // A product word of the long lane, which no range rule reads.
        case x: WideMul => value(x.left(), Kind.INT); value(x.right(), Kind.INT)
        case x: ScaleDown => x.magnitude().asScala.foreach(value(_, Kind.INT))
        case x: PairMul => Seq(x.xLo(), x.xHi(), x.yLo(), x.yHi()).foreach(value(_, Kind.INT))
        // A typed null reads no column, so it gives no column a role; its range at the int lane
        // is the zero its vector holds.
        case _: NullValue =>
        case x: AddDays => value(x.days(), Kind.DAY); leafRole(x.offset(), Role.Offset)
        case x: SubDays => value(x.days(), Kind.DAY); leafRole(x.offset(), Role.Offset)
        case x: NextDay => value(x.days(), Kind.DAY); leafRole(x.offset(), Role.Offset)
        case x: ThursdayOf => value(x.days(), Kind.DAY)
        case x: AddMonths => value(x.days(), Kind.DAY); leafRole(x.months(), Role.Months)
        case x: LastDay => value(x.days(), Kind.DAY)
        case x: TruncDate => value(x.days(), Kind.DAY)
        case x: TruncDateDynamic => value(x.days(), Kind.DAY); leafRole(x.level(), Role.Level)
        case x: MakeDate =>
          value(x.year(), Kind.INT); value(x.month(), Kind.INT); value(x.day(), Kind.INT)
        case x: GuardedDay => value(x.days(), Kind.DAY)
        case x: GuardedRange => value(x.child(), kind)
        case x: WidenLane => value(x.child(), kind)
        case x: NarrowLane => value(x.child(), kind)
        // A decimal output root stores its long-lane child's value unchanged.
        case x: WidenDecimal => value(x.child(), kind)
        case x: InterleaveDecimal => value(x.lo(), kind); value(x.hi(), kind)
        case x: Greatest => value(x.left(), kind); value(x.right(), kind)
        case x: Least => value(x.left(), kind); value(x.right(), kind)
        case x: IfElse => cond(x.cond()); value(x.thenNode(), kind); value(x.elseNode(), kind)
        case x: CondValue => cond(x.cond())
        case x: BoolOutput => cond(x.cond())
        case x: DateDiff => value(x.end(), Kind.DAY); value(x.start(), Kind.DAY)
        case x: Year => value(x.days(), Kind.DAY)
        case x: Month => value(x.days(), Kind.DAY)
        case x: DayOfMonth => value(x.days(), Kind.DAY)
        case x: Quarter => value(x.days(), Kind.DAY)
        case x: DayOfYear => value(x.days(), Kind.DAY)
        case x: WeekOfYear => value(x.days(), Kind.DAY)
        case x: DayOfWeek => value(x.days(), Kind.DAY)
        case x: DayOfWeekIso => value(x.days(), Kind.DAY)
        case x: WeekDay => value(x.days(), Kind.DAY)
        case x: IntArith => value(x.left(), Kind.INT); value(x.right(), Kind.INT)
        case x: IntNeg => value(x.child(), Kind.INT)
        case x: ConstDivide => value(x.child(), Kind.INT)
        case x: BoundedDivide => value(x.child(), Kind.INT)
        case x: ClockField => value(x.child(), Kind.INT)
        case x: BitOp => value(x.left(), Kind.INT); value(x.right(), Kind.INT)
        case x: BitCount => value(x.child(), Kind.INT)
        case x: MathUnary => value(x.child(), Kind.INT)
        case x: Fma => value(x.a(), Kind.INT); value(x.b(), Kind.INT); value(x.c(), Kind.INT)
        case x: FloatRemainder => value(x.dividend(), Kind.INT); value(x.divisor(), Kind.INT)
        case x: IntDivide => value(x.dividend(), Kind.INT); value(x.divisor(), Kind.INT)
        case x: PairRemainder =>
          Seq(x.xLo(), x.xHi(), x.yLo(), x.yHi()).foreach(value(_, Kind.INT))
        case x: TableLookup => value(x.index(), Kind.INT)
        case x: MathBinary => value(x.left(), Kind.INT); value(x.right(), Kind.INT)
        case x: MathFinish =>
          cond(x.rare()); value(x.vector(), Kind.INT); value(x.left(), Kind.INT)
          value(x.right(), Kind.INT)
        case x: RoundToIntegral => value(x.child(), Kind.INT)
        case x: RoundToScale => value(x.child(), Kind.INT)
        case x: CanonicalFloat => value(x.child(), Kind.INT)
        case x: CanonicalBits => value(x.child(), Kind.INT)
        case x: HashStep => value(x.seed(), Kind.INT); value(x.word(), Kind.INT)
        case x: ConvertLane => value(x.child(), Kind.INT)
        case x: ReinterpretLane => value(x.child(), Kind.INT)
        case x: ToLocal => value(x.instant(), Kind.INT)
        case x: ToInstant => value(x.local(), Kind.INT)
        case x: ToInstantKept => value(x.local(), Kind.INT); value(x.kept(), Kind.INT)
        case c: Cond => cond(c)
      }
    }
    def cond(c: Cond): Unit = c match {
      case x: Compare => value(x.left(), Kind.DAY); value(x.right(), Kind.DAY)
      case x: NullSafeEqual => value(x.left(), Kind.DAY); value(x.right(), Kind.DAY)
      case x: And => cond(x.left()); cond(x.right())
      case x: Or => cond(x.left()); cond(x.right())
      case x: Not => cond(x.child())
      case x: CrossLane => cond(x.child())
      case x: IsNotNull => value(x.child(), Kind.DAY)
      case x: IsNull => value(x.child(), Kind.DAY)
      case x: InRanges => value(x.child(), Kind.DAY)
      case _: BoolColumn | _: CondConst =>
      case x: BoolCompare => cond(x.left()); cond(x.right())
      case x: BoolNullSafeEq => cond(x.left()); cond(x.right())
      case x: CondIf => cond(x.cond()); cond(x.thenCond()); cond(x.elseCond())
    }
    val rootKind = root match {
      case _: DateDiff | _: Year | _: Month | _: DayOfMonth | _: Quarter | _: DayOfYear |
          _: WeekOfYear | _: DayOfWeek | _: DayOfWeekIso | _: WeekDay | _: IntArith |
          _: IntNeg | _: ConstDivide | _: BoundedDivide | _: BitOp | _: BitCount => Kind.INT
      case _ => Kind.DAY
    }
    value(root, rootKind)
    (asked.toSeq, roles.toMap)
  }

  private def isCalendarConsumer(n: VarkaVectorIR): Boolean =
    n.isInstanceOf[Chrono] || n.isInstanceOf[AddMonths]

  /**
   * Whether the row is one the kernel would answer for this subtree, which is the condition
   * under which the analysis's intervals are promised: every calendar consumer sees a day the
   * lowering is admitted for, every guarded producer under an armed consumer (or under the
   * caller's own ARMED policy) is inside the narrow range, every GuardedDay's child is, a column
   * month count is inside the emitter's guard, and make_date's year is inside its own. A row
   * that fails is one the kernel declines, and the reference has no spelling for a decline.
   */
  private def admissible(node: VarkaVectorIR, armed: Boolean, row: Seq[Option[Int]],
      literals: Array[Int]): Boolean = {
    def v(n: VarkaVectorIR): Option[Int] = VarkaReferenceEvaluator.evalValue(n, row, literals)
    def within(x: Option[Int], lo: Long, hi: Long): Boolean = x.forall(i => i >= lo && i <= hi)
    def go(n: VarkaVectorIR, armed: Boolean): Boolean = n match {
      case x: AddDays =>
        go(x.days(), armed) && (!armed || x.offset().isInstanceOf[LiteralSlot] ||
          within(v(x), VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS))
      case x: SubDays =>
        go(x.days(), armed) && (!armed || x.offset().isInstanceOf[LiteralSlot] ||
          within(v(x), VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS))
      case x: GuardedDay =>
        go(x.days(), armed) &&
          within(v(x.days()), VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS)
      case x: GuardedRange =>
        go(x.child(), armed) && within(v(x.child()), x.lo(), x.hi())
      // The narrowing changes no value and admits whatever its child admits.
      case x: WidenLane => go(x.child(), armed)
      case x: NarrowLane => go(x.child(), armed)
      // The decimal store declines no row: it writes the child's word and its sign extension.
      case x: WidenDecimal => go(x.child(), armed)
      case x: InterleaveDecimal => go(x.lo(), armed) && go(x.hi(), armed)
      case x: AddMonths =>
        go(x.days(), armed = true) &&
          within(v(x.days()), VarkaChrono.NARROW_MIN_DAYS,
            VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS) &&
          (x.months().isInstanceOf[LiteralSlot] || within(v(x.months()),
            VarkaChrono.MONTH_ARITH_MIN_MONTHS, VarkaChrono.MONTH_ARITH_MAX_MONTHS))
      case x: Chrono =>
        val child = x match {
          case y: Year => y.days()
          case y: Month => y.days()
          case y: DayOfMonth => y.days()
          case y: Quarter => y.days()
          case y: DayOfYear => y.days()
          case y: WeekOfYear => y.days()
          case y: LastDay => y.days()
          case y: TruncDate => y.days()
          case y: TruncDateDynamic => y.days()
        }
        go(child, armed = true) &&
          within(v(child), VarkaChrono.NARROW_MIN_DAYS, VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS)
      case x: MakeDate =>
        go(x.year(), armed) && go(x.month(), armed) && go(x.day(), armed) &&
          within(v(x.year()), VarkaChrono.MAKE_DATE_MIN_YEAR, VarkaChrono.MAKE_DATE_MAX_YEAR)
      case x: DateDiff => go(x.end(), armed = false) && go(x.start(), armed = false)
      case x: NextDay => go(x.days(), armed)
      case x: ThursdayOf => go(x.days(), armed)
      case x: Greatest => go(x.left(), armed) && go(x.right(), armed)
      case x: Least => go(x.left(), armed) && go(x.right(), armed)
      case x: IfElse =>
        goCond(x.cond(), armed) && go(x.thenNode(), armed) && go(x.elseNode(), armed)
      case x: CondValue => goCond(x.cond(), armed)
      case x: BoolOutput => goCond(x.cond(), armed)
      case x: DayOfWeek => go(x.days(), armed)
      case x: DayOfWeekIso => go(x.days(), armed)
      case x: WeekDay => go(x.days(), armed)
      case x: IntArith => go(x.left(), armed) && go(x.right(), armed)
      case x: IntNeg => go(x.child(), armed)
      case x: ConstDivide => go(x.child(), armed)
      case x: BoundedDivide => go(x.child(), armed)
      case x: ClockField => go(x.child(), armed)
      case x: BitOp => go(x.left(), armed) && go(x.right(), armed)
      case x: BitCount => go(x.child(), armed)
      case x: WideMul => go(x.left(), armed) && go(x.right(), armed)
      case x: ScaleDown => x.magnitude().asScala.forall(go(_, armed))
      case x: PairMul => go(x.xLo(), armed) && go(x.xHi(), armed) &&
        go(x.yLo(), armed) && go(x.yHi(), armed)
      case _: WordConst => true
      case x: MathUnary => go(x.child(), armed)
      case x: Fma => go(x.a(), armed) && go(x.b(), armed) && go(x.c(), armed)
      case x: FloatRemainder => go(x.dividend(), armed) && go(x.divisor(), armed)
      case x: IntDivide => go(x.dividend(), armed) && go(x.divisor(), armed)
      case x: PairRemainder => go(x.xLo(), armed) && go(x.xHi(), armed) &&
        go(x.yLo(), armed) && go(x.yHi(), armed)
      case x: TableLookup => go(x.index(), armed)
      case x: MathBinary => go(x.left(), armed) && go(x.right(), armed)
      case x: MathFinish =>
        goCond(x.rare(), armed) && go(x.vector(), armed) && go(x.left(), armed) &&
          go(x.right(), armed)
      case x: RoundToIntegral => go(x.child(), armed)
      case x: RoundToScale => go(x.child(), armed)
      case x: CanonicalFloat => go(x.child(), armed)
      case x: CanonicalBits => go(x.child(), armed)
      case x: HashStep => go(x.seed(), armed) && go(x.word(), armed)
      case x: ConvertLane => go(x.child(), armed)
      case x: ReinterpretLane => go(x.child(), armed)
      case x: ToLocal => go(x.instant(), armed)
      case x: ToInstant => go(x.local(), armed)
      case x: ToInstantKept => go(x.local(), armed) && go(x.kept(), armed)
      // A typed null reads nothing, so no row is declined on its account.
      case _: ColumnRef | _: DecimalColumn | _: DecimalWord | _: DecimalPair |
        _: LiteralSlot | _: NullValue => true
      case c: Cond => goCond(c, armed)
    }
    def goCond(c: Cond, armed: Boolean): Boolean = c match {
      case x: Compare => go(x.left(), armed) && go(x.right(), armed)
      case x: NullSafeEqual => go(x.left(), armed) && go(x.right(), armed)
      case x: And => goCond(x.left(), armed) && goCond(x.right(), armed)
      case x: Or => goCond(x.left(), armed) && goCond(x.right(), armed)
      case x: Not => goCond(x.child(), armed)
      case x: CrossLane => goCond(x.child(), armed)
      case x: IsNotNull => go(x.child(), armed)
      case x: IsNull => go(x.child(), armed)
      case x: InRanges => go(x.child(), armed)
      case _: BoolColumn | _: CondConst => true
      case x: BoolCompare => goCond(x.left(), armed) && goCond(x.right(), armed)
      case x: BoolNullSafeEq => goCond(x.left(), armed) && goCond(x.right(), armed)
      case x: CondIf =>
        goCond(x.cond(), armed) && goCond(x.thenCond(), armed) && goCond(x.elseCond(), armed)
    }
    go(node, armed)
  }

  private val edgeValues = Array(-1, 0, 1, Int.MinValue, Int.MinValue + 1, Int.MaxValue - 1,
    Int.MaxValue)

  private def edge(rnd: Random): Int = edgeValues(rnd.nextInt(edgeValues.length))

  /** A tree of wrapping int arithmetic and constant division over popcounts and literals. */
  private def wrapping(rnd: Random, depth: Int, numInputs: Int, numLiterals: Int)
      : VarkaVectorIR = {
    def child() = wrapping(rnd, depth - 1, numInputs, numLiterals)
    def binary(op: IntOp) = new IntArith(op, Overflow.WRAP, child(), child())
    if (depth == 0) {
      if (rnd.nextBoolean()) new LiteralSlot(rnd.nextInt(numLiterals))
      else new BitCount(new ColumnRef(rnd.nextInt(numInputs)))
    } else {
      rnd.nextInt(6) match {
        case 0 => binary(IntOp.ADD)
        case 1 => binary(IntOp.SUB)
        case 2 => binary(IntOp.MUL)
        case 3 => new IntNeg(Overflow.WRAP, child())
        case _ =>
          val divisors = Shapes.CONST_DIVIDE_DIVISORS
          new ConstDivide(child(), divisors(rnd.nextInt(divisors.length)))
      }
    }
  }

  /**
   * Whether a node's interval accounts for its lane value. Within int32 the interval contains the
   * value. Past it a lane may have wrapped, and what the analysis promises is a member of the
   * interval congruent to the value modulo 2^32.
   */
  private def holds(b: Bounded, value: Int): Boolean =
    if (b.fitsInt()) b.lo <= value && value <= b.hi
    else (BigInt(value) - b.lo).mod(BigInt(1L << 32)) <= BigInt(b.hi) - b.lo

  test(s"the interval a node reports accounts for what the reference computes " +
      s"(seed $seed, $trees trees)") {
    val rnd = new Random(seed)
    var checked = 0L
    var vacuous = 0L
    for (t <- 0 until trees) {
      val numInputs = 1 + rnd.nextInt(3)
      val numLiterals = rnd.nextInt(3)
      val smallOrdinal = if (numInputs > 1) numInputs - 1 else -1
      val levelOrdinal = if (numInputs > 2) numInputs - 2 else -1
      val shapes = new Shapes(rnd, numInputs, numLiterals, smallOrdinal, levelOrdinal)
      val root = shapes.value(1 + rnd.nextInt(4)).node
      // Distinct literal values: the compiler's table is keyed by value, and the legacy oracle
      // reads it the way the compiler does.
      val literals = {
        val drawn = mutable.LinkedHashSet.empty[Int]
        while (drawn.size < numLiterals) drawn += rnd.nextInt(2 * LITERAL_BOUND + 1) - LITERAL_BOUND
        drawn.toArray
      }
      val (asked, roles) = walk(root)
      def draw(ordinal: Int): Int = roles.getOrElse(ordinal, Role.Int) match {
        case Role.Level => DateTimeUtils.TRUNC_TO_WEEK +
          rnd.nextInt(DateTimeUtils.TRUNC_TO_YEAR - DateTimeUtils.TRUNC_TO_WEEK + 1)
        case Role.Months => VarkaChrono.MONTH_ARITH_MIN_MONTHS + rnd.nextInt(
          VarkaChrono.MONTH_ARITH_MAX_MONTHS - VarkaChrono.MONTH_ARITH_MIN_MONTHS + 1)
        case Role.Day => VarkaChrono.CONTRACT_MIN_DAYS + rnd.nextInt(
          VarkaChrono.CONTRACT_MAX_DAYS - VarkaChrono.CONTRACT_MIN_DAYS + 1)
        case Role.Offset => intWithin(rnd, Math.toIntExact(COLUMN_BOUND))
        case Role.Int => if (rnd.nextInt(4) == 0) edge(rnd) else rnd.nextInt()
      }
      val rows = Seq.fill(8)((0 until numInputs).map(c =>
        if (rnd.nextInt(8) == 0) None else Some(draw(c))))
      check(t.toString, root, asked, rows, literals)
    }
    // Int arithmetic and constant division whose intervals leave int32, so that lanes wrap. The
    // grammar above takes its literals to be small, which its own bounds rest on, so these trees
    // are drawn here: literals beside the ends of int, popcounts, and edge values in columns.
    for (t <- 0 until trees) {
      val numInputs = 1 + rnd.nextInt(3)
      val literals = Array.fill(2)(rnd.nextInt(4) match {
        case 0 => Int.MaxValue - rnd.nextInt(65)
        case 1 => Int.MinValue + rnd.nextInt(65)
        case 2 => edge(rnd)
        case _ => rnd.nextInt(2 * LITERAL_BOUND + 1) - LITERAL_BOUND
      })
      val root = wrapping(rnd, 1 + rnd.nextInt(4), numInputs, literals.length)
      val (asked, _) = walk(root)
      val rows = Seq.fill(8)((0 until numInputs).map(_ =>
        if (rnd.nextInt(8) == 0) None
        else Some(if (rnd.nextBoolean()) edge(rnd) else rnd.nextInt())))
      check(s"wrap $t", root, asked, rows, literals)
    }
    def check(t: String, root: VarkaVectorIR, asked: Seq[(VarkaVectorIR, Kind)],
        rows: Seq[Seq[Option[Int]]], literals: Array[Int]): Unit = {
      for ((node, kind) <- asked; policy <- Seq(GuardPolicy.NONE, GuardPolicy.ARMED)) {
        val range = analysis(node, kind, policy, i => literals(i))
        if (range == UNKNOWN) {
          vacuous += 1
        } else {
          for (row <- rows if admissible(node, policy == GuardPolicy.ARMED, row, literals)) {
            VarkaReferenceEvaluator.evalValue(node, row, literals).foreach { value =>
              checked += 1
              assert(holds(range.asInstanceOf[Bounded], value),
                s"seed=$seed tree=$t root=${VarkaVectorIR.canonical(root)} " +
                  s"node=${VarkaVectorIR.canonical(node)} kind=$kind policy=$policy " +
                  s"row=$row literals=${literals.mkString(",")}: range $range excludes $value")
            }
          }
        }
      }
    }
    logInfo(s"range property: $checked values checked against a bounded interval, " +
      s"$vacuous queries answered unknown")
    assert(checked > 0)
  }
}
