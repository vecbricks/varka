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

package org.apache.spark.sql.catalyst.expressions.codegen

import java.io.IOException

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import org.apache.spark.{SparkArithmeticException, SparkFunSuite}
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.analysis.BinaryArithmeticWithDatetimeResolver
import org.apache.spark.sql.catalyst.analysis.FunctionRegistry
import org.apache.spark.sql.catalyst.expressions.{Abs, AbsOrNull, Add, AddMonths, Alias, And, Attribute, AttributeReference, BoundReference, BRound, CaseWhen, Cast, Ceil, Coalesce, CollationAwareMurmur3Hash, Concat, CurrentTime, DateAdd, DateAddYMInterval, DateDiff, DateFromUnixDate, DateSub, DayOfMonth, DayOfWeek, DayOfYear, Divide, DivideDTInterval, DivideYMInterval, EqualNullSafe, EqualTo, EvalMode, Expression, Extract, ExtractANSIIntervalMonths, ExtractANSIIntervalYears, Floor, GreaterThan, GreaterThanOrEqual, Greatest, HoursOfTime, If, In, InheritAnalysisRules, InSet, IntegralDivide, IsNotNull, IsNull, KnownFloatingPointNormalized, LastDay, LeafExpression, Least, LessThan, LessThanOrEqual, Literal, MakeDate, MakeDTInterval, MakeTime, MakeTimestampNTZ, MakeYMInterval, MicrosToTimestamp, MillisToTimestamp, MinutesOfTime, Month, Multiply, MultiplyDTInterval, MultiplyYMInterval, Murmur3Hash, NamedExpression, NegateOrNull, NextDay, Not, NumericEvalContext, Nvl, Nvl2, Or, Quarter, Rand, Remainder, Rint, Round, RuntimeReplaceable, SecondsOfTime, SecondsOfTimeWithFraction, SecondsToTimestamp, Subtract, SubtractDates, SubtractTimes, SubtractTimestamps, TimeAddInterval, TimeBucket, TimeDiff, TimeExpression, TimeFromMicros, TimeFromMillis, TimeFromSeconds, TimestampAddInterval, TimeToMicros, TimeToMillis, TimeToSeconds, TimeTrunc, TimeZoneAwareExpression, ToTime, Truncate, TruncDate, TryAbs, TryNegative, UnaryMinus, UnixDate, UnixMicros, UnixMillis, UnixSeconds, Upper, WeekDay, WeekOfYear, XxHash64, Year, YearOfWeek}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaOutputSpec.{ForwardedOutput, FusedOutput, KernelOutput}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaChrono, VarkaDerivedKind, VarkaEmitOptions, VarkaEmitterHashSuite, VarkaEmitterTestSupport, VarkaLoopEmitter, VarkaMatrix, VarkaMatrixRuns, VarkaShapeCache, VarkaVectorIR}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaAdmission, VarkaFamily,
  VarkaHostIsa, VarkaKernelPlan, VarkaKernelWarmup, VarkaShapeKey, VarkaSqlResolve}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.{
  BoolOutput, Greatest => IRGreatest, IfElse, Least => IRLeast}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.{
  AddMonths => IRAddMonths, DayOfMonth => IRDayOfMonth, DayOfYear => IRDayOfYear,
  LastDay => IRLastDay, MakeDate => IRMakeDate, Month => IRMonth, Quarter => IRQuarter,
  TruncDate => IRTruncDate, TruncDateDynamic => IRTruncDateDynamic, WeekOfYear => IRWeekOfYear,
  Year => IRYear}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaClockTurn
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.{
  And => IRAnd, BoolCompare, Compare, IsNotNull => IRIsNotNull, Not => IRNot,
  NullSafeEqual => IRNullSafeEqual, Or => IROr}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.{
  ConvertLane, GuardedRange, NarrowLane, WidenLane}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.{
  AddDays, DateDiff => IRDateDiff, DayOfWeek => IRDayOfWeek, DayOfWeekIso, NextDay => IRNextDay,
  SubDays, ThursdayOf, WeekDay => IRWeekDay}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.{ClockField, ConstDivide, IntDivide}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.{BitCount, IntArith, IntNeg}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{
  ColumnRef, LiteralSlot}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.PinsDefaults
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMethodNames.isStage
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.{
  CanonicalFloat, RoundToIntegral, RoundToScale}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.{
  CompareOp, DivKind, IntOp, LaneType, Overflow, RoundMode, ScaleMode, ScaleOut, TruncLevel}
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke
import org.apache.spark.sql.catalyst.optimizer.{ConstantFolding, NormalizeNaNAndZero, ReplaceExpressions, UnwrapCastInBinaryComparison}
import org.apache.spark.sql.catalyst.plans.logical.{LocalRelation, OneRowRelation, Project}
import org.apache.spark.sql.catalyst.util.DateTimeConstants.{MICROS_PER_DAY, MICROS_PER_HOUR, MICROS_PER_MINUTE}
import org.apache.spark.sql.catalyst.util.IntervalUtils
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{BooleanType, ByteType, DataType, DateType, DayTimeIntervalType, Decimal, DecimalType, DoubleType, FloatType, IntegerType, LongType, ShortType, StringType, TimestampNTZType, TimestampType, TimeType, YearMonthIntervalType}
import org.apache.spark.unsafe.types.UTF8String
import org.apache.spark.util.Utils

/**
 * Unit tests for [[VarkaExpressionCompiler]] (milestone 2, VARKA-10): the recursive
 * Catalyst-to-IR compiler that both `VarkaColumnarRule` (eligibility) and
 * `VarkaKernelEvaluator` (execution) call. End-to-end coverage lives in
 * `VarkaDifferentialSuite`; here the compiled shape itself is pinned - dense input mapping,
 * literal slots deduplicated by value (what makes the emitter's CSE able to see two
 * `date_add(d, 1)` as one computation), output Spark types, the per-entry classification of
 * VARKA-12's partial eligibility, and the shapes that decline.
 */
class VarkaExpressionCompilerSuite extends SparkFunSuite with VarkaTestWatchdog {
  import VarkaExpressionCompilerSuite.{Relabeled, ThrowsChecked}

  /** The bound every `TIME` division states: a time of day is a count of nanoseconds in one. */
  private val nanosPerDay = 86400000000000L

  private val d = AttributeReference("d", DateType)()
  private val d2 = AttributeReference("d2", DateType)()
  private val i = AttributeReference("i", IntegerType)()
  private val sh = AttributeReference("sh", ShortType)()
  private val by = AttributeReference("by", ByteType)()
  // VARKA-67: one column per year-month unit. The stored value is a month count in all three,
  // so they differ only in the Spark type the analyzer reasons with and the compiler carries
  // out - which is exactly what the tests below check the compiler does not confuse.
  private val ymm = AttributeReference("ymm",
    YearMonthIntervalType(YearMonthIntervalType.MONTH, YearMonthIntervalType.MONTH))()
  private val ymy = AttributeReference("ymy",
    YearMonthIntervalType(YearMonthIntervalType.YEAR, YearMonthIntervalType.YEAR))()
  private val ym = AttributeReference("ym",
    YearMonthIntervalType(YearMonthIntervalType.YEAR, YearMonthIntervalType.MONTH))()

  private val childOutput: Seq[Attribute] = Seq(d, d2, i, sh, by)

  /** A second `IntegerType` column, for the comparisons that need two of them (VARKA-122). */
  private val sh2 = AttributeReference("i2", IntegerType)()

  /** `childOutput` with that second int column, on its own list for the reason below. */
  private val intPairOutput: Seq[Attribute] = childOutput :+ sh2

  /**
   * `childOutput` plus the interval columns, as its own list rather than three more entries in
   * it: several suites here append their own column to `childOutput` and assert the ordinal it
   * lands on, so widening the shared list renumbers them.
   */
  private val withIntervals: Seq[Attribute] = childOutput ++ Seq(ymm, ymy, ym)

  private def out(e: org.apache.spark.sql.catalyst.expressions.Expression): NamedExpression =
    Alias(e, "c")()

  /**
   * Kernel input `ordinal` read as a date the compile rested on the column bound for: guarded by
   * it in the tree, which is how the kernel checks it (VARKA-379).
   */
  private def inBound(ordinal: Int): GuardedRange = new GuardedRange(new ColumnRef(ordinal),
    VarkaChrono.CONTRACT_MIN_DAYS, VarkaChrono.CONTRACT_MAX_DAYS)

  test("a nested chain compiles recursively with literal slots in first-occurrence order") {
    val expr = DateSub(DateAdd(d, Literal(1)), Literal(2))
    val compiled = VarkaExpressionCompiler.compile(Seq(out(expr)), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new SubDays(new AddDays(inBound(0), new LiteralSlot(0)), new LiteralSlot(1))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(0))
    assert(compiled.literals.asScala.toSeq === Seq(1, 2))
  }

  test("literal slots are assigned per distinct value, so equal subtrees compile equal") {
    val a = DateAdd(d, Literal(1))
    val b = DateSub(DateAdd(d, Literal(1)), Literal(2))
    val compiled = VarkaExpressionCompiler.compile(Seq(out(a), out(b)), childOutput).get
    val sharedNode = new AddDays(inBound(0), new LiteralSlot(0))
    assert(compiled.outputs.asScala.toSeq === Seq(
      sharedNode, new SubDays(sharedNode, new LiteralSlot(1))))
    assert(compiled.outputs.asScala.head ===
        compiled.outputs.get(1).asInstanceOf[SubDays].days(),
      "the two occurrences of date_add(d, 1) must compile to equal records or CSE cannot fire")
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType, DateType))
    assert(compiled.literals.asScala.toSeq === Seq(1, 2))
  }

  test("input ordinals map densely in first-occurrence order") {
    // d2 (child ordinal 1) is referenced first, so it becomes kernel input 0.
    val expr = DateDiff(d2, DateAdd(d, Literal(3)))
    val compiled = VarkaExpressionCompiler.compile(Seq(out(expr)), childOutput).get
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(1, 0))
    assert(compiled.outputs.asScala.toSeq === Seq(new IRDateDiff(
      inBound(0), new AddDays(inBound(1), new LiteralSlot(0)))))
  }

  test("CASE WHEN right-folds into nested IfElse; no ELSE is the null leaf") {
    val expr = CaseWhen(
      Seq(
        LessThan(d, d2) -> DateAdd(d, Literal(1)),
        EqualTo(d, d2) -> DateAdd(d, Literal(2))),
      Some(d2))
    // Fuses through VARKA-11's recursion; the first branch wins first, SQL's rule.
    val compiled = VarkaExpressionCompiler.compile(Seq(out(expr)), childOutput).get
    val c0 = inBound(0)
    val c1 = new ColumnRef(1)
    assert(compiled.outputs.asScala.toSeq === Seq(new IfElse(
      new Compare(CompareOp.LT, c0, c1),
      new AddDays(c0, new LiteralSlot(0)),
      new IfElse(
        new Compare(CompareOp.EQ, c0, c1),
        new AddDays(c0, new LiteralSlot(1)),
        c1))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
    // No ELSE is the null of the date's lane (VARKA-333), a kernel with no dense body.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(CaseWhen(Seq(LessThan(d, d2) -> DateAdd(d, Literal(1))), None))),
      childOutput).get.outputs.asScala.toSeq === Seq(new IfElse(
        new Compare(CompareOp.LT, c0, c1), new AddDays(c0, new LiteralSlot(0)),
        new VarkaLeafNodes.NullValue(LaneType.INT))))
  }

  test("n-ary greatest left-folds; connectives, NOT and date literals compile") {
    val expr = If(
      Or(Not(GreaterThan(d, d2)), EqualTo(d, Literal(19000, DateType))),
      Greatest(Seq(d, d2, DateAdd(d, Literal(19000)))),
      d2)
    val compiled = VarkaExpressionCompiler.compile(Seq(out(expr)), childOutput).get
    val c0 = inBound(0)
    val c1 = new ColumnRef(1)
    // The date literal and the equal-valued day offset share one slot, by value.
    assert(compiled.literals.asScala.toSeq === Seq(19000))
    assert(compiled.outputs.asScala.toSeq === Seq(new IfElse(
      new IROr(
        new IRNot(new Compare(CompareOp.GT, c0, c1)),
        new Compare(CompareOp.EQ, c0, new LiteralSlot(0))),
      new IRGreatest(new IRGreatest(c0, c1), new AddDays(c0, new LiteralSlot(0))),
      c1)))
  }

  test("dayofweek and weekday compile with IntegerType outputs") {
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(DayOfWeek(d)), out(WeekDay(DateAdd(d, Literal(3))))), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IRDayOfWeek(new ColumnRef(0)),
      new IRWeekDay(new AddDays(inBound(0), new LiteralSlot(0)))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType, IntegerType))
  }

  test("next_day with a literal weekday compiles to a literal slot") {
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, Literal("MO"), false))), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IRNextDay(inBound(0),
        new LiteralSlot(0))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
    // MONDAY = 4 in DateTimeUtils's private weekday numbering, so k = dayOfWeek - 1 = 3.
    assert(compiled.literals.asScala.toSeq === Seq(3))
    assert(compiled.derivedInputs.asScala.isEmpty)
  }

  test("next_day and trunc to a week take an operand from Int.MinValue + 11 up") {
    // trunc to a week computes 3 - (d - 7) in int32, which is an int only from there.
    // A literal shift puts the column bound's lowest day at Int.MinValue + 11 or one below.
    val atLimit = Int.MinValue + 11 - VarkaChrono.CONTRACT_MIN_DAYS
    for (e <- Seq[Expression => Expression](
        TruncDate(_, Literal("WEEK")), NextDay(_, Literal("MO"), false))) {
      val fits = e(DateAdd(d, Literal(atLimit)))
      assert(VarkaExpressionCompiler.compile(Seq(out(fits)), childOutput).isPresent, fits)
      assert(declineReason(e(DateAdd(d, Literal(atLimit - 1)))).contains(
        "can leave the DATE range"))
    }
  }

  private val dow = AttributeReference("dow", StringType)()
  private val withDow: Seq[Attribute] = childOutput :+ dow

  test("next_day with a weekday column compiles to a derived input, ANSI in its kind") {
    // A column weekday is read through a derived input (VARKA-59): the kernel input is a ColumnRef
    // like any other, inputOrdinals names the string column, and the note tells the evaluator to
    // fill that input from it before the kernel.
    val lenient = VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, dow, false))), withDow).get
    assert(lenient.outputs.asScala.toSeq === Seq(new IRNextDay(inBound(0), new ColumnRef(1))))
    assert(lenient.outputTypes.asScala.toSeq === Seq(DateType))
    assert(lenient.inputOrdinals.asScala.toSeq === Seq(0, 5))
    assert(lenient.literals.asScala.toSeq === Nil)
    assert(lenient.derivedInputs.asScala.toSeq === Seq(new VarkaDerivedInput(1, 5,
        VarkaDerivedKind.WEEKDAY)))
    assert(lenient.derivedAt(1).isPresent && lenient.derivedAt(0).isEmpty)
    val ansi = VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, dow, true))), withDow).get
    assert(ansi.derivedInputs.asScala.toSeq === Seq(new VarkaDerivedInput(1, 5,
        VarkaDerivedKind.WEEKDAY_ANSI)))
    // The parser ignores collation, so a collated column is admitted the same way.
    val lcase = AttributeReference("lc", StringType("UTF8_LCASE"))()
    val collated = VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, lcase, false))), childOutput :+ lcase).get
    assert(collated.derivedInputs.asScala.toSeq === Seq(new VarkaDerivedInput(1, 5,
        VarkaDerivedKind.WEEKDAY)))
  }

  test("two next_day over one weekday column share one derived input, and the " +
      "date column keeps its own slot beside it") {
    // next_day raises where its result leaves the DATE range (SPARK-60929), so its date column
    // is read through the column bound's guard, as last_day's is.
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, dow, false)), out(NextDay(d2, dow, false)), out(DateAdd(d, Literal(1)))),
      withDow).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IRNextDay(inBound(0), new ColumnRef(1)),
      new IRNextDay(inBound(2), new ColumnRef(1)),
      new AddDays(inBound(0), new LiteralSlot(0))))
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(0, 5, 1))
    assert(compiled.derivedInputs.asScala.toSeq === Seq(new VarkaDerivedInput(1, 5,
        VarkaDerivedKind.WEEKDAY)))
  }

  test("a declining entry rolls its derived input back with the plain columns") {
    // The synthetic key must obey the mark-and-truncate discipline: next_day interns the
    // leaf, then the entry declines on its other operand, and the accepted entry's plan
    // must carry neither the string column nor the note.
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(DateDiff(NextDay(d, dow, false), i)), out(DateAdd(d, Literal(1)))), withDow).get
    assert(partial.declines.asScala.contains(0))
    assert(partial.fused.inputOrdinals.asScala.toSeq === Seq(0))
    assert(partial.fused.derivedInputs.asScala.isEmpty)
  }

  test("a predicate over next_day with a weekday column carries the derived input") {
    val predicate = VarkaExpressionCompiler.compilePredicate(
      EqualTo(NextDay(d, dow, false), d2), withDow, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.forall(_.fused))
    assert(predicate.fused.inputOrdinals.asScala.toSeq === Seq(0, 5, 1))
    assert(predicate.fused.derivedInputs.asScala.toSeq === Seq(new VarkaDerivedInput(1, 5,
        VarkaDerivedKind.WEEKDAY)))
  }

  test("a weekday that is an expression over the column declines with its reason") {
    val upper = org.apache.spark.sql.catalyst.expressions.Upper(dow)
    assert(!upper.foldable)
    assert(declineReason(NextDay(d, upper, false), withDow) ===
      "next_day with a weekday that is neither a literal nor a column")
    assert(VarkaDerivedInput.key(5, VarkaDerivedKind.WEEKDAY) !==
      VarkaDerivedInput.key(5, VarkaDerivedKind.WEEKDAY_ANSI))
    assert(VarkaDerivedInput.keySourceOrdinal(
      VarkaDerivedInput.key(7, VarkaDerivedKind.WEEKDAY_ANSI)) === 7)
  }

  test("next_day's weekday range is [-1, 5], not [0, 6] - THURSDAY is the negative") {
    // DateTimeUtils.getDayOfWeekFromString returns [0, 6] with THURSDAY = 0, so
    // k = dayOfWeek - 1 = -1 for THURSDAY: the one weekday a naive [0, 6] assumption misses.
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, Literal("THURSDAY"), false))), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IRNextDay(inBound(0),
        new LiteralSlot(0))))
    assert(compiled.literals.asScala.toSeq === Seq(-1))
  }

  test("next_day declines cleanly on a null weekday, without crashing planning") {
    assert(VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, Literal.create(null, StringType), false))), childOutput).isEmpty)
  }

  test("next_day declines cleanly on an unrecognized weekday name") {
    assert(VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, Literal("ZZ"), false))), childOutput).isEmpty)
  }

  test("next_day declines, rather than crashes planning, when the weekday " +
      "expression itself throws on eval") {
    // A computed (not bare-Literal) foldable expression whose eval() throws for a reason
    // that has nothing to do with the weekday name - forcing ANSI's divide-by-zero error
    // via an explicit NumericEvalContext so this does not depend on session configuration.
    val throwsOnEval = Divide(
      Literal(1.0), Literal(0.0), NumericEvalContext(EvalMode.ANSI))
    assert(throwsOnEval.foldable)
    assert(VarkaExpressionCompiler.compile(
      Seq(out(NextDay(d, throwsOnEval, false))), childOutput).isEmpty)
  }

  test("the four calendar extractions compile with IntegerType outputs") {
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(Year(d)), out(Month(d)), out(DayOfMonth(d)), out(Quarter(DateAdd(d, Literal(3))))),
      childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IRYear(inBound(0)),
      new IRMonth(inBound(0)),
      new IRDayOfMonth(inBound(0)),
      new IRQuarter(new AddDays(inBound(0), new LiteralSlot(0)))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType, IntegerType, IntegerType,
        IntegerType))
  }

  test("dayofyear compiles with an IntegerType output") {
    val compiled = VarkaExpressionCompiler.compile(Seq(out(DayOfYear(d))), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IRDayOfYear(inBound(0))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType))
  }

  test("make_date compiles over int columns and literals in either mode, with a " +
      "DateType output, and a non-int argument declines with its position") {
    val y = AttributeReference("y", IntegerType)()
    val m = AttributeReference("m", IntegerType)()
    val dd = AttributeReference("dd", IntegerType)()
    val ints: Seq[Attribute] = Seq(d, y, m, dd)
    for (ansi <- Seq(false, true)) {
      val compiled = VarkaExpressionCompiler.compile(
        Seq(out(MakeDate(y, m, dd, ansi)), out(MakeDate(y, Literal(2), Literal(29), ansi))),
        ints).get
      assert(compiled.outputs.asScala.toSeq === Seq(
        new IRMakeDate(new ColumnRef(0), new ColumnRef(1), new ColumnRef(2), ansi),
        new IRMakeDate(new ColumnRef(0), new LiteralSlot(0), new LiteralSlot(1), ansi)))
      assert(compiled.outputTypes.asScala.toSeq === Seq(DateType, DateType))
      assert(compiled.inputOrdinals.asScala.toSeq === Seq(1, 2, 3))
      assert(compiled.literals.asScala.toSeq === Seq(2, 29))
    }
    // The two modes are two shapes: the same tree under each renders differently.
    assert(VarkaVectorIR.canonical(new IRMakeDate(new ColumnRef(0), new ColumnRef(1),
      new ColumnRef(2), true)) !== VarkaVectorIR.canonical(new IRMakeDate(new ColumnRef(0),
      new ColumnRef(1), new ColumnRef(2), false)))
    // compilePartial answers None when nothing fuses, so a fused sibling rides along. The
    // declining operand is a date, not an int expression: the position takes any `IntegerType`
    // tree (VARKA-63), so only the wrong *type* reaches the position-named reason.
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(MakeDate(y, m, d, false)), out(Year(d))), ints).get
    assert(partial.declines.asScala(0).reason === "make_date's day is not an int column or literal")
    // And the widening itself: arithmetic over the operands fuses, as one tree.
    val overArithmetic = VarkaExpressionCompiler.compile(
      Seq(out(MakeDate(Add(y, Literal(1), EvalMode.LEGACY), m, dd, false))), ints).get
    assert(overArithmetic.outputs.asScala.toSeq === Seq(new IRMakeDate(
      new IntArith(IntOp.ADD, Overflow.WRAP, new ColumnRef(0), new LiteralSlot(0)),
      new ColumnRef(1), new ColumnRef(2), false)))
    // Under the range analysis the node is a bounded producer: a calendar node over it fuses.
    assert(VarkaExpressionCompiler.compile(Seq(out(Year(MakeDate(y, m, dd, false)))), ints).toScala
      .isDefined)
  }

  test("weekofyear compiles to the week tail over the Thursday shift, IntegerType") {
    val compiled = VarkaExpressionCompiler.compile(Seq(out(WeekOfYear(d))), childOutput).get
    assert(compiled.outputs.asScala.toSeq ===
        Seq(new IRWeekOfYear(new ThursdayOf(inBound(0)))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType))
  }

  test("extract(WEEK FROM d) resolves to the same node, and two weekofyear outputs " +
      "over one date are one tree under CSE") {
    // Extract desugars WEEK, W and WEEKS to WeekOfYear before the compiler sees it; the
    // compiler is not asked to know the spellings. Two entries build the same pair, which the
    // emitter's CSE computes once - the compiler's job is only to build equal trees.
    val extracted = Extract(Literal("WEEK"), d, WeekOfYear(d))
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(extracted), out(WeekOfYear(d))), childOutput).get
    val pair = new IRWeekOfYear(new ThursdayOf(inBound(0)))
    assert(compiled.outputs.asScala.toSeq === Seq(pair, pair))
  }

  test("a fused int field compared with an int literal is a predicate, and an int " +
      "literal is still not a value operand") {
    val week53 = VarkaExpressionCompiler.compilePredicate(
      EqualTo(WeekOfYear(d), Literal(53)), childOutput, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).toScala
    assert(week53.isDefined, "weekofyear(d) = 53 should compile")
    assert(week53.get.specs.asScala.forall(_.fused))
    val month = VarkaExpressionCompiler.compilePredicate(
      GreaterThan(Literal(6), Month(d)), childOutput, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).toScala
    assert(month.isDefined && month.get.specs.asScala.forall(_.fused))
    // The value side is unchanged: an int literal where a date is expected declines.
    assert(VarkaExpressionCompiler.compile(Seq(out(DateAdd(Literal(5), Literal(3)))),
      childOutput).isEmpty)
  }

  test("a bare int column compares in the kernel, alone and as a conjunct") {
    // VARKA-122. A `compare` that sent every non-literal operand through `compileNode`, whose
    // value leaves are date columns and fused int fields, would decline a bare `IntegerType`
    // column with "not a date column" and leave a residual row filter above the fused part,
    // which VARKA-120's coverage suite fails on, since it requires every conjunct of a
    // predicate row to fuse. The int32 lane owns the column: arithmetic reads it through
    // `intOperand`, and a comparison needs no overflow mode because it yields a mask.
    for ((name, predicate) <- Seq(
        "i > 0" -> GreaterThan(i, Literal(0)),
        "i = 5" -> EqualTo(i, Literal(5)),
        "i < i2" -> LessThan(i, sh2),
        "0 < i" -> LessThan(Literal(0), i),
        "month(d) > i" -> GreaterThan(Month(d), i),
        "i <= month(d)" -> LessThanOrEqual(i, Month(d)))) {
      val compiled = VarkaExpressionCompiler.compilePredicate(predicate, intPairOutput,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).toScala
      assert(compiled.isDefined, s"$name should compile")
      assert(compiled.get.specs.asScala.forall(_.fused), s"$name should fuse")
    }
    // The whole conjunct fuses, so nothing is left for a row filter above the kernel.
    val conjunct = VarkaExpressionCompiler.compilePredicate(
      And(EqualTo(Year(d), Literal(2021)), GreaterThan(i, Literal(0))), intPairOutput,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).toScala
    assert(conjunct.isDefined && conjunct.get.specs.asScala.forall(_.fused),
      "year(d) = 2021 AND i > 0 should fuse whole")
    assert(conjunct.get.specs.size === 2 &&
        conjunct.get.fusedConjuncts.size === 2,
      "both conjuncts belong to the kernel, not one fused and one residual")
    assert(conjunct.get.fused.outputs.asScala.head.isInstanceOf[IRAnd],
      "and they are one fused condition rather than two kernels")
  }

  test("an int column's validity predicate fuses, because the optimizer infers it") {
    // VARKA-122's second half. Spark infers `isnotnull(i)` beside any null-intolerant predicate
    // on `i`, so admitting the comparison without admitting this would leave a row filter over
    // every fused int comparison - the kernel doing the compare and the row engine still
    // visiting every row for the null. The word is the same one a date column's validity reads.
    val alone = VarkaExpressionCompiler.compilePredicate(IsNotNull(i), childOutput,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).toScala
    assert(alone.isDefined && alone.get.specs.asScala.forall(_.fused),
        "i IS NOT NULL should fuse")
    val inferred = VarkaExpressionCompiler.compilePredicate(
      And(IsNotNull(i), GreaterThan(i, Literal(0))), childOutput, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).toScala
    assert(inferred.isDefined && inferred.get.specs.asScala.forall(_.fused),
      "the shape the optimizer actually produces should fuse whole")
    // Still a bare column only: a validity predicate over a computed node declines as before.
    assert(VarkaExpressionCompiler.compilePredicate(
      IsNotNull(Month(d)), childOutput, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
  }

  test("IS NOT NULL tests that would fuse alone beside a residual conjunct decline with it") {
    // VARKA-598. The int comparison of a short column mixes two lanes and declines, so of
    // `isnotnull(i) AND sh > 5` only the null test would fuse, under a row filter holding the
    // rest; the filter declines whole instead, at the unnamed emit level and the named ones.
    val residual = GreaterThan(sh, Literal(5))
    for (level <- Seq(VarkaEmitOptions.USE_AVX_UNKNOWN, 2, 3)) {
      val options = VarkaMatrix.base.withUseAVX(level)
      def fused(condition: Expression): Seq[Boolean] =
        VarkaExpressionCompiler.explainPredicate(condition, childOutput, options,
          VarkaAdmission.NO_HOST_REFUSAL).asScala.toSeq.map(_.fused)
      withClue(s"useAVX $level") {
        val alone = VarkaExpressionCompiler.explainAndCompilePredicate(And(IsNotNull(i), residual),
          childOutput, options, VarkaAdmission.NO_HOST_REFUSAL)
        assert(alone.compiled.isEmpty)
        assert(alone.specs.asScala.toSeq.map(_.fused) === Seq(false, false))
        val why = "only IS NOT NULL tests would fuse while another conjunct stays on the row path"
        assert(alone.specs.get(0).decline.get.reason.startsWith(why))
        // The residual keeps its own reason.
        assert(!alone.specs.get(1).decline.get.reason.startsWith(why))
        // A conjunct that reads a value keeps the split, the null test fused beside it; a null
        // test with nothing left over is the whole filter and fuses; and IS NULL, which usually
        // passes few rows, fuses beside the residual.
        assert(fused(And(And(IsNotNull(i), GreaterThan(i, Literal(0))), residual)) ===
          Seq(true, true, false))
        assert(fused(And(IsNotNull(i), IsNotNull(d))) === Seq(true, true))
        assert(fused(And(IsNull(i), residual)) === Seq(true, false))
      }
    }
  }

  test("a comparison over a column the lane does not hold still declines") {
    // A narrow column compiles as a narrow leaf (VARKA-329), but the rule admits one lane per
    // comparison: an int literal beside it is the other lane, which no conversion reaches here
    // until the narrow casts have their own row, so the conjunct declines rather than comparing
    // whatever the evaluator happened to place in the int column beside it.
    for ((name, predicate) <- Seq(
        "sh > 0" -> GreaterThan(sh, Literal(0)),
        "by > 0" -> GreaterThan(by, Literal(0)))) {
      assert(VarkaExpressionCompiler.compilePredicate(predicate, childOutput,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).isEmpty,
        s"$name should decline")
    }
  }

  test("extract(YEAROFWEEK) compiles to Year over the Thursday shift and shares the " +
      "shift with weekofyear over the same date") {
    val viaExtract = Extract(Literal("YEAROFWEEK"), d, YearOfWeek(d))
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(viaExtract), out(WeekOfYear(d))), childOutput).get
    val thursday = new ThursdayOf(inBound(0))
    assert(compiled.outputs.asScala.toSeq === Seq(new IRYear(thursday), new IRWeekOfYear(thursday)))
    assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType, IntegerType))
    // The same admission as weekofyear's: three days short of a bare date's last shift.
    val shiftHiWeek = VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS - VarkaChrono.CONTRACT_MAX_DAYS - 3
    assert(VarkaExpressionCompiler.compile(
      Seq(out(YearOfWeek(DateAdd(d, Literal(shiftHiWeek))))), childOutput).isPresent)
    assert(VarkaExpressionCompiler.compile(
      Seq(out(YearOfWeek(DateAdd(d, Literal(shiftHiWeek + 1))))), childOutput).isEmpty)
  }

  test("the range analysis bounds the Thursday shift at three days either way") {
    // weekofyear over a date shifted to the last three days the analysis admits fuses; one more
    // day and the Thursday of the shifted day can leave the calendar range, so it declines.
    val shiftHiWeek = VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS - VarkaChrono.CONTRACT_MAX_DAYS - 3
    assert(VarkaExpressionCompiler.compile(
      Seq(out(WeekOfYear(DateAdd(d, Literal(shiftHiWeek))))), childOutput).isPresent)
    assert(VarkaExpressionCompiler.compile(
      Seq(out(WeekOfYear(DateAdd(d, Literal(shiftHiWeek + 1))))), childOutput).isEmpty)
  }

  test("extract(DAYOFWEEK_ISO) compiles to DayOfWeekIso in either operand order, and " +
      "no other Add does") {
    // Through Extract itself, so the assertion is on the analyzer's spelling as much as on
    // the arm; the reversed order by hand, since the arm accepts it too.
    val viaExtract = Extract(Literal("DAYOFWEEK_ISO"), d, Add(WeekDay(d), Literal(1)))
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(viaExtract), out(Add(Literal(1), WeekDay(d)))), childOutput).get
    val node = new DayOfWeekIso(new ColumnRef(0))
    assert(compiled.outputs.asScala.toSeq === Seq(node, node))
    assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType, IntegerType))
    // These do compile - as int arithmetic over a fused field (VARKA-63) - so the claim
    // this test defends is narrower than "nothing else fuses": no other Add becomes the
    // dedicated DayOfWeekIso node, which is what would silently change the value.
    for (other <- Seq(Add(WeekDay(d), Literal(2)), Add(DayOfWeek(d), Literal(1)),
        Add(DateDiff(d, d2), Literal(1)))) {
      val outs = VarkaExpressionCompiler.compile(Seq(out(other)),
          childOutput).get.outputs.asScala.toSeq
      assert(!outs.exists(_.isInstanceOf[DayOfWeekIso]), other)
      assert(outs.forall(_.isInstanceOf[IntArith]), other)
    }
  }

  test("last_day compiles with a DateType output, unlike its four siblings") {
    val compiled = VarkaExpressionCompiler.compile(Seq(out(LastDay(d))), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IRLastDay(inBound(0))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
  }

  test("add_months and date +- INTERVAL n MONTH/YEAR compile to the same node") {
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(AddMonths(d, Literal(3))),
        out(DateAddYMInterval(d, Literal.create(-5, YearMonthIntervalType())))),
      childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IRAddMonths(inBound(0), new LiteralSlot(0)),
      new IRAddMonths(inBound(0), new LiteralSlot(1))))
    assert(compiled.literals.asScala.toSeq === Seq(3, -5))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType, DateType))
  }

  test("declines a literal month count past the magic's range") {
    assert(VarkaExpressionCompiler.compile(
      Seq(out(AddMonths(d, Literal(VarkaChrono.MONTH_ARITH_MAX_MONTHS + 1)))),
      childOutput).isEmpty)
    assert(VarkaExpressionCompiler.compile(
      Seq(out(AddMonths(d, Literal(VarkaChrono.MONTH_ARITH_MIN_MONTHS - 1)))),
      childOutput).isEmpty)
    // The bound itself still compiles - it is the largest literal covered, not the smallest
    // one declined.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(AddMonths(d, Literal(VarkaChrono.MONTH_ARITH_MAX_MONTHS)))), childOutput).isPresent)
  }

  // VARKA-60: add_months' month count widened to a column, the way VARKA-38 widened date_add's
  // day offset - a runtime guard on the count takes over from the compile-time bound above.

  test("add_months(d, i) and d + CAST(i AS INTERVAL MONTH) compile to the same " +
      "column-count node, with no literal slot") {
    val monthInterval = YearMonthIntervalType(YearMonthIntervalType.MONTH,
      YearMonthIntervalType.MONTH)
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(AddMonths(d, i)), out(DateAddYMInterval(d, Cast(i, monthInterval)))),
      childOutput).get
    val shared = new IRAddMonths(inBound(0), new ColumnRef(1))
    assert(compiled.outputs.asScala.toSeq === Seq(shared, shared))
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(0, 2))
    assert(compiled.literals.asScala.toSeq === Nil)
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType, DateType))
  }

  test("declines a further-folded count and a widened one, each with its own reason") {
    // The YEAR-end interval cast and the negated MONTH cast are not here: the month-count
    // position holds VARKA-63's arithmetic, so the first declines only when its multiply is
    // unbounded and the second fuses outright, and both are VARKA-68's tests.
    //
    // A column read through further arithmetic is not the bare-column or bare-cast shape
    // compileMonths matches; it is not foldable either, so it declines the same way.
    assert(declineReason(AddMonths(d, Add(i, Literal(1)))) ===
      "month count is neither a foldable literal nor an integer column")
    // The stored year-month interval column is not here either: it fuses end to end, and its
    // test is VARKA-67's.
    // A Short/Byte count: AddMonths.inputTypes demands IntegerType exactly, so the analyzer
    // wraps the column in a widening cast and the bare-column arm never sees it. The reason
    // names the column's real type rather than reporting it as "neither literal nor column",
    // which is what a reader chasing why add_months(d, smallint) will not fuse needs to see.
    val s = AttributeReference("s", ShortType)()
    assert(declineReason(AddMonths(d, Cast(s, IntegerType)), childOutput :+ s) ===
      "month count column of type smallint reaches the compiler behind a widening cast; " +
        "the int32 lanes read only an integer column")
  }

  test("a column count composes with dayRange like a literal count does") {
    // year(add_months(d, m)) fuses: a column count is Bounded by the emitter's own runtime
    // guard (VARKA-60's correction to m4/PLAN.md 2.27), not left unbounded.
    assert(fuses(Year(AddMonths(d, i))))
    // The bound composes in both directions: a date already shifted to the edge of add_months'
    // own guarded range, plus the guarded range itself, still leaves the narrowed range by one
    // day. The two extremes are different magnitudes (31 * MIN is not -(31 * MAX)), so each is
    // derived from its own constant rather than retyped - a copy of the MAX magnitude into the
    // low arm would under-approximate the backward shift, which is the corrupting direction.
    val atHi = DateAdd(d, Literal((shiftHi - 31L * VarkaChrono.MONTH_ARITH_MAX_MONTHS).toInt))
    assert(fuses(Year(AddMonths(atHi, i))))
    assert(!ir(Year(AddMonths(atHi, i))).contains("guardedDay"),
      "a shape already inside the range must not gain a check")
    val atLo = DateSub(d, Literal((31L * VarkaChrono.MONTH_ARITH_MIN_MONTHS - shiftLo).toInt))
    assert(fuses(Year(AddMonths(atLo, i))))
    assert(!ir(Year(AddMonths(atLo, i))).contains("guardedDay"))
    // One day past either edge the interval leaves the range - and the shape is re-armed rather
    // than declined (VARKA-93), because what carries it out is `add_months`' own column count,
    // whose worst case most batches do not reach. The bound arithmetic above decides *where*
    // the check goes, which is what these two lines pin, by the check's presence.
    assert(ir(Year(AddMonths(DateAdd(atHi, Literal(1)), i))).contains("guardedDay"))
    assert(ir(Year(AddMonths(DateSub(atLo, Literal(1)), i))).contains("guardedDay"))
  }

  test("a column count over a column day offset is re-armed, not declined") {
    // The day-offset guard bounds date_add's result to [NARROW_MIN_DAYS, NARROW_MAX_DAYS], and
    // add_months can then move it 2047 years further, where `narrowed` is undefined - so the
    // day the calendar tail decomposes is out of range. VARKA-60 recorded that dayRange must
    // widen the guarded producer's interval by the shift above it and decline, "rather than
    // treat the subtree as unbounded-but-guarded and admit on the producer's promise", and it
    // was right: admitting on the promise is a wrong answer.
    //
    // VARKA-93 admits it on something else - a second check, inserted where the interval ran
    // out, which makes the day the calendar tail decomposes in range as a fact rather than as
    // a promise. The distinction the comment above draws is exactly the one that makes this
    // safe, so it is quoted rather than deleted.
    assert(fuses(Year(AddMonths(DateAdd(d, i), i))))
    assert(ir(Year(AddMonths(DateAdd(d, i), i))) ===
      "(year (guardedDay (addMonths (addDays (guardedRange col:0 -719162 2932896) col:1) col:1)))",
      "the check belongs between the shift that overflowed and the node that decomposes")
    // The sibling arms take the same path. `trunc` shifts backward by a literal 365, so its
    // own shift is not runtime-valued and it still declines - the asymmetry VARKA-93 turns on.
    assert(!fuses(Year(TruncDate(DateAdd(d, i), Literal("YEAR")))))
    // A guarded producer directly under the calendar node is admitted with no second check:
    // its guarded result is already exactly the range the lowering covers.
    assert(fuses(Year(DateAdd(d, i))))
    assert(!ir(Year(DateAdd(d, i))).contains("guardedDay"))
  }

  test("an upward shift over a guarded day offset fuses again, and the downward " +
      "siblings still do not") {
    // Written by VARKA-60's review as four pinned declines, with the note that flipping them
    // was the follow-up's deliverable. This is that flip, and three of the four take it; the
    // fourth is below, with its own reason. The declines were correct and over-conservative:
    // each shifts the guarded producer's result *upward*, and the civil-from-days lowering
    // does not stop being exact at NARROW_MAX_DAYS - that constant is the ceiling of the era
    // step's `w < 2 ^ NARROW_ERA_K` shift domain, not of the decomposition. dayRange had only
    // the one constant, so it declined them.
    //
    // VARKA-69 measured where the decomposition does stop being exact - past the multiply's own
    // overflow too, because `eraOf`'s one-era correction carries it further - and gave the
    // upward direction its own bound. `NARROW_MAX_DAYS` still governs what a runtime guard
    // enforces on a producer's own result; `NARROW_DECOMPOSE_MAX_DAYS` governs what an
    // intermediate may reach and still decompose.
    assert(fuses(Year(LastDay(DateAdd(d, i)))))
    assert(fuses(Year(NextDay(DateAdd(d, i), Literal("MON")))))
    assert(fuses(Year(DateAdd(DateAdd(d, i), Literal(5)))))
    // The fourth does not flip, and VARKA-69.md 1 says why while listing it: `ThursdayOf`
    // shifts +-3, so only its +3 side is this task's to recover. Its -3 side reaches below
    // NARROW_MIN_DAYS, where the lowering is undefined, and a shape declines on the union of
    // its directions - so loosening the upward bound alone cannot admit it.
    assert(!fuses(WeekOfYear(DateAdd(d, i))))
    // The downward siblings must keep declining whatever that follow-up does: below
    // NARROW_MIN_DAYS the lowering really is undefined, and trunc over a column offset was
    // answering wrongly before this fix, on master too.
    assert(!fuses(Year(TruncDate(DateAdd(d, i), Literal("MONTH")))))
    assert(!fuses(Year(DateSub(DateAdd(d, i), Literal(5)))))
  }

  test("a runtime shift that runs out of range is re-armed, a literal one declines") {
    // The distinction the whole task turns on. Both shapes leave the range; only one of them
    // leaves it for a reason a runtime check can rescue.
    //
    // add_months' column count can move a guarded day 2047 years, but that is a worst case
    // most batches do not reach, so a check above it fuses the shape and reports the batches
    // that do. A literal shift moves every row by the same amount, so a check above *it* would
    // report every batch - a slower way to decline than declining here, for free.
    assert(fuses(Year(AddMonths(DateAdd(d, i), i))))
    assert(!fuses(Year(DateAdd(DateAdd(d, i), Literal(20000000)))))
    assert(!fuses(Year(DateAdd(d, Literal(20000000)))))
    // The trap a rule asking "did any runtime value contribute below" falls into: it sees the
    // inner column offset and admits the literal shape above.
    assert(declineReason(Year(DateAdd(DateAdd(d, i), Literal(20000000))))
      .startsWith("day range ["))
  }

  test("the check is re-armed as often as the range runs out") {
    // A rule phrased around one node cannot express this, which is why the plan's first draft
    // said "guard the outermost producer" and this test exists: after the first check resets
    // the interval to the narrowed range, `last_day` and a second column count carry it out
    // again, and a shape with one check would decompose a day nothing bounded.
    val twice = DayOfYear(AddMonths(LastDay(AddMonths(DateAdd(d, i), i)), i))
    assert(fuses(twice))
    val rendered = ir(twice)
    assert(rendered.split("guardedDay", -1).length - 1 === 2,
      s"expected two checks, got: $rendered")
    // And where one is enough, exactly one is emitted.
    val once = Year(AddMonths(DateAdd(d, i), i))
    assert(ir(once).split("guardedDay", -1).length - 1 === 1, ir(once))
  }

  test("nothing that fuses today gains a check") {
    // The cost side. Every shape here was admitted before the task and must be emitted exactly
    // as it was - the interval never runs out, so there is nothing to re-arm.
    Seq[Expression](
      Year(d),
      Year(DateAdd(d, i)),
      Year(DateSub(d, i)),
      Year(AddMonths(d, i)),
      Year(LastDay(DateAdd(d, i))),
      Year(NextDay(DateAdd(d, i), Literal("MON"))),
      Year(DateAdd(d, Literal(shiftHi)))).foreach { e =>
      assert(fuses(e), s"$e should fuse")
      assert(!ir(e).contains("guardedDay"), s"$e gained a check it does not need: ${ir(e)}")
    }
  }

  test("the new ceiling is where the upward shift stops, to the day") {
    // The headroom the task bought, stated as the number of days a guarded producer's result
    // may be shifted up and still decompose. Derived from the two constants, never retyped:
    // the guard leaves the producer in [NARROW_MIN_DAYS, NARROW_MAX_DAYS], so a `+k` above it
    // reaches NARROW_MAX_DAYS + k, and the admission check compares that against
    // NARROW_DECOMPOSE_MAX_DAYS rather than against NARROW_MAX_DAYS.
    val headroom = VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS - VarkaChrono.NARROW_MAX_DAYS
    assert(headroom > 0, "VARKA-69 rests on the decomposition outliving the guards' range")
    assert(fuses(Year(DateAdd(DateAdd(d, i), Literal(headroom)))))
    assert(declineReason(Year(DateAdd(DateAdd(d, i), Literal(headroom + 1)))) ===
      s"day range [${VarkaChrono.NARROW_MIN_DAYS + headroom + 1}, " +
        s"${VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS + 1}] leaves the calendar lowering's range")
    // Downward the guard's own constant still binds, and one day is enough to show it: the
    // check is asymmetric on purpose, NARROW_MIN_DAYS on the low side unchanged.
    assert(!fuses(Year(DateSub(DateAdd(d, i), Literal(1)))))
    // The two constants are also the two directions of a single shape: `next_day` shifts
    // +1..7, which fits, while the same producer under `trunc` reaches -365 and does not.
    assert(fuses(Year(NextDay(DateAdd(d, i), Literal("MON")))))
    assert(!fuses(Year(TruncDate(DateAdd(d, i), Literal("YEAR")))))
  }

  // VARKA-52's compile-time range guard. `HI` and `LO` are the largest literal shifts that keep
  // a contract column inside the narrowed range, derived from the constants rather than
  // retyped, so the tests below sit at +-1 of the real bound whatever it is.
  //
  // The two directions take different constants (VARKA-69). Downward the narrowing is
  // undefined below `NARROW_MIN_DAYS` and nothing rescues it. Upward the binding limit is how
  // far the decomposition stays exact on a value already in hand, which is further than the
  // era step's shift domain - so `shiftHi` derives from `NARROW_DECOMPOSE_MAX_DAYS` and the
  // guards keep enforcing `NARROW_MAX_DAYS` on a producer's own result.
  private val shiftHi = VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS - VarkaChrono.CONTRACT_MAX_DAYS
  private val shiftLo = VarkaChrono.NARROW_MIN_DAYS - VarkaChrono.CONTRACT_MIN_DAYS

  private def fuses(e: Expression, output: Seq[Attribute] = childOutput): Boolean =
    VarkaExpressionCompiler.compile(Seq(out(e)), output).isPresent

  /** The compiled IR of a single output, rendered canonically - for asserting what is in it. */
  private def ir(e: Expression, output: Seq[Attribute] = childOutput): String = {
    val compiled = VarkaExpressionCompiler.compile(Seq(out(e)), output).toScala
    assert(compiled.isDefined, s"$e declined; expected it to fuse")
    VarkaVectorIR.canonical(compiled.get.outputs.asScala.head)
  }

  // -------------------------------------------------------------------------------------------
  // VARKA-102: the StaticInvoke table, which is how any TIME expression is recognised at all.
  // -------------------------------------------------------------------------------------------

  /** The nine and the SQL that produces each, so the table's coverage is checked against a list. */
  private val everyTimeExpression: Seq[(Expression, String)] = {
    val t = Literal.create(0L, TimeType(TimeType.MICROS_PRECISION))
    val i = Literal.create(0, IntegerType)
    val dec = Literal.create(Decimal(0), DecimalType(16, 6))
    val dti = Literal.create(0L, DayTimeIntervalType())
    val unit = Literal.create(UTF8String.fromString("HOUR"), StringType)
    val l = Literal.create(0L, LongType)
    Seq(
      HoursOfTime(t) -> "hour(t)",
      MinutesOfTime(t) -> "minute(t)",
      SecondsOfTime(t) -> "second(t)",
      SecondsOfTimeWithFraction(t) -> "second(t) with its fraction",
      MakeTime(i, i, dec) -> "make_time",
      TimeTrunc(unit, t) -> "time_trunc",
      SubtractTimes(t, t) -> "t1 - t2",
      TimeDiff(unit, t, t) -> "timediff",
      TimeAddInterval(t, dti) -> "t + interval",
      TimeToSeconds(t) -> "time_to_seconds",
      TimeToMillis(t) -> "time_to_millis",
      TimeToMicros(t) -> "time_to_micros",
      TimeFromSeconds(l) -> "time_from_seconds",
      TimeFromMillis(l) -> "time_from_millis",
      TimeFromMicros(l) -> "time_from_micros",
      MakeTimestampNTZ(Literal.create(0, DateType), t) -> "make_timestamp_ntz")
  }

  /**
   * The list above against the registry, so a TIME function Spark adds cannot stay out of the
   * table unnoticed: every built-in function whose expression class is a `TimeExpression` must
   * be represented in `everyTimeExpression`, and so in the table, by an instance of its class.
   * Section 9.3 of `VARKA-102.md` is what this guards against - five conversions that were
   * in the registry and declined as `unsupported expression` because the table's own list did
   * not know them.
   */
  test("every TIME function in the registry is in the table's list") {
    val registered = FunctionRegistry.builtin.listFunction().flatMap { name =>
      FunctionRegistry.builtin.lookupFunction(name).map(_.getClassName)
    }.distinct.filter { className =>
      classOf[TimeExpression].isAssignableFrom(Utils.classForName(className))
    }.toSet
    val listed = everyTimeExpression.map(_._1.getClass.getName).toSet
    // The two the table has no business with, named so a third cannot join them unnoticed:
    // `current_time` is a per-query constant the optimizer folds before any projection reaches
    // the compiler, and `to_time` parses a string, which no lane holds and which the leaf
    // declines as a non-date column - neither is a StaticInvoke over a TIME value.
    val outsideTheTableByDesign = Set(classOf[CurrentTime], classOf[ToTime]).map(_.getName)
    assert(registered -- listed === outsideTheTableByDesign,
      "TIME functions in the registry that the table's list does not hold, beyond the two " +
        "named here")
  }

  /**
   * The guard the whole mechanism rests on: the table must describe what the *optimizer*
   * produces, not what this suite constructs.
   *
   * <p>Every `TIME` expression is `RuntimeReplaceable`, so `ReplaceExpressions` rewrites it into
   * a `StaticInvoke` long before physical planning and the compiler never sees the original
   * class. If upstream renames a `DateTimeUtils` helper, or replaces one of these with something
   * that is not a `StaticInvoke`, the table stops matching - and the only symptom in production
   * would be a kernel that quietly stopped fusing. This runs the real rewrite rule and requires
   * the result to be a key the table holds.
   */
  test("the table matches what ReplaceExpressions actually produces, for every TIME expression") {
    everyTimeExpression.foreach { case (expr, label) =>
      val rewritten = ReplaceExpressions(Project(Seq(out(expr)), OneRowRelation()))
        .asInstanceOf[Project].projectList.head.asInstanceOf[Alias].child
      rewritten match {
        case si: StaticInvoke =>
          assert(
            VarkaTimeCompiler.isTimeTarget(si),
            s"$label rewrote to ${si.staticObject.getName}.${si.functionName}, which the table " +
              "does not hold - a rename upstream, or a new expression")
        case other =>
          fail(s"$label no longer rewrites to a StaticInvoke but to " +
            other.getClass.getSimpleName)
      }
    }
  }

  test("the table holds every TIME expression and keys them distinctly") {
    // Coverage in both directions: nothing in the list is missing from the table, and no two
    // expressions share a key - a collision would silently make one of them report as the other.
    assert(VarkaTimeCompiler.timeTargetCount() === everyTimeExpression.size,
      "the table and the list of TIME expressions disagree in size, so one has a duplicate key")
  }

  test("t1 - t2 and time_diff lower to a subtraction and a constant division on the long lane") {
    // DateTimeUtils.subtractTimes is `(end - start) / NANOS_PER_MICROS` and timeDiff is the
    // same over the unit's nanoseconds. Both operands are nanoseconds of day, below 2^47, so
    // the subtraction cannot overflow and wraps, and the dividend is far inside the double
    // route's exact range - the bound is the type's, not the data's, and no per-batch check
    // is registered. The end operand is compiled first, which is why it takes input 0.
    val sub = VarkaExpressionCompiler.compile(Seq(out(SubtractTimes(t6, t3))), withLong).get
    assert(sub.outputs.asScala.toSeq === Seq(new ConstDivide(
      new IntArith(IntOp.SUB, Overflow.WRAP, longCol, longCol2), 1000L, nanosPerDay)))
    assert(sub.inputOrdinals.asScala.toSeq === Seq(8, 7))
    assert(sub.outputTypes.asScala.toSeq === Seq(DayTimeIntervalType(DayTimeIntervalType.HOUR,
      DayTimeIntervalType.SECOND)))
    assert(sub.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    val diff = VarkaExpressionCompiler.compile(
      Seq(out(TimeDiff(Literal("hour"), t3, t6))), withLong).get
    assert(diff.outputs.asScala.toSeq === Seq(new ConstDivide(
      new IntArith(IntOp.SUB, Overflow.WRAP, longCol, longCol2), 3600000000000L, nanosPerDay)))
    assert(diff.inputOrdinals.asScala.toSeq === Seq(8, 7))
    assert(diff.outputTypes.asScala.toSeq === Seq(LongType))
    // The unit is read the way DateTimeUtils reads it: case-insensitively.
    val upper = VarkaExpressionCompiler.compile(
      Seq(out(TimeDiff(Literal("MILLISECOND"), t3, t6))), withLong).get
    assert(upper.outputs.asScala.head.asInstanceOf[ConstDivide].divisor() === 1000000L)
  }

  test("time_trunc lowers to a division and a multiply by the level's nanoseconds") {
    // `truncatedTo(unit)` on a non-negative nanosecond count is `(n / u) * u`; the multiply's
    // product is at most the dividend, so it wraps without ever needing to. The level becomes
    // both the division's shape constant and a literal slot for the multiply.
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(TimeTrunc(Literal("MINUTE"), t6))), withLong).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IntArith(IntOp.MUL, Overflow.WRAP,
      new ConstDivide(longCol, 60000000000L, nanosPerDay), longSlot(0))))
    assert(compiled.longLiterals.asScala.toSeq === Seq(60000000000L))
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(8))
    assert(compiled.outputTypes.asScala.toSeq === Seq(TimeType(6)))
  }

  test("hour, minute and second lower to the long lane under a narrowing root, the last two as " +
    "fractions of a turn or as divisions") {
    // Group C's route A (`VARKA-102.md` 8.3): the three extracts are `LocalTime` field
    // reads on the row engine and constant divisions of the nanoseconds of day here, `minute`
    // and `second` taking the remainder of a further division by sixty. Each is an int column
    // computed in the long lane, so the kernel is a long-lane one whose output type is an int,
    // and the narrowing root is what tells the store so. By default `minute` and `second` are one
    // node each (VARKA-879).
    val divisions = VarkaEmitOptions.DEFAULTS.withClockTurns(false)
    Seq(MinutesOfTime(t6) -> VarkaClockTurn.MINUTE_OF_TIME,
      SecondsOfTime(t6) -> VarkaClockTurn.SECOND_OF_TIME).foreach { case (field, turn) =>
      val compiled = VarkaExpressionCompiler.compile(Seq(out(field)), withLong).get
      assert(compiled.outputs.asScala.toSeq === Seq(new NarrowLane(new ClockField(longCol, turn))))
      assert(compiled.longLiterals.isEmpty)
      assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType))
    }
    val hour = VarkaExpressionCompiler.compile(Seq(out(HoursOfTime(t6))), withLong).get
    assert(hour.outputs.asScala.toSeq === Seq(
      new NarrowLane(new ConstDivide(longCol, 3600000000000L, nanosPerDay))))
    assert(hour.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    assert(hour.outputTypes.asScala.toSeq === Seq(IntegerType))
    assert(hour.inputOrdinals.asScala.toSeq === Seq(8))
    def remainderOfSixty(x: ConstDivide): VarkaVectorIR =
      new IntArith(IntOp.SUB, Overflow.WRAP, x,
        new IntArith(IntOp.MUL, Overflow.WRAP,
          new ConstDivide(x, 60L, x.dividendBound() / math.abs(x.divisor())), longSlot(0)))
    val minute =
      VarkaExpressionCompiler.compile(Seq(out(MinutesOfTime(t6))), withLong, divisions).get
    assert(minute.outputs.asScala.toSeq === Seq(new NarrowLane(
      remainderOfSixty(new ConstDivide(longCol, 60000000000L, nanosPerDay)))))
    assert(minute.longLiterals.asScala.toSeq === Seq(60L))
    assert(minute.outputTypes.asScala.toSeq === Seq(IntegerType))
    val second =
      VarkaExpressionCompiler.compile(Seq(out(SecondsOfTime(t6))), withLong, divisions).get
    assert(second.outputs.asScala.toSeq === Seq(new NarrowLane(
      remainderOfSixty(new ConstDivide(longCol, 1000000000L, nanosPerDay)))))
    assert(second.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    // A narrowed root beside a wide one is one kernel: both are computed in the long lane, and
    // the output types say which store each takes.
    val both = VarkaExpressionCompiler.compile(
      Seq(out(HoursOfTime(t6)), out(TimeTrunc(Literal("HOUR"), t6))), withLong).get
    assert(both.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    assert(both.outputTypes.asScala.toSeq === Seq(IntegerType, TimeType(6)))
  }

  test("an extract under another expression narrows where it is, in a kernel of both lanes") {
    // VARKA-28: `hour(t) + 1` puts the 32-bit extract under an int add, so the narrowing
    // converts in the tree and the kernel, driven at the long lane, holds both.
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(Add(HoursOfTime(t6), Literal(1)))), withLong).get
    assert(compiled.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    compiled.outputs.get(0) match {
      case a: IntArith if a.op == IntOp.ADD && a.left.isInstanceOf[NarrowLane] =>
      case other => fail(s"not an add over the narrowed extract: $other")
    }
  }

  test("time_to_millis and time_to_micros lower to a constant division of the nanoseconds") {
    // Group E (`VARKA-102.md` 9.3): `floorDiv` of a non-negative count is the truncating
    // division the lane has, and the result is a bigint on the same lane.
    val millis = VarkaExpressionCompiler.compile(Seq(out(TimeToMillis(t6))), withLong).get
    assert(millis.outputs.asScala.toSeq === Seq(new ConstDivide(longCol, 1000000L, nanosPerDay)))
    assert(millis.outputTypes.asScala.toSeq === Seq(LongType))
    val micros = VarkaExpressionCompiler.compile(Seq(out(TimeToMicros(t3))), withLong).get
    assert(micros.outputs.asScala.toSeq === Seq(new ConstDivide(longCol, 1000L, nanosPerDay)))
    assert(micros.inputOrdinals.asScala.toSeq === Seq(7))
  }

  test("time_from_seconds, millis and micros lower to a guarded multiply into the day") {
    // `multiplyExact` under the conversion's range check: the count is guarded to the day's
    // worth of its unit, inside which the wrapping multiply is exact and the result is a TIME;
    // a count outside declines the batch and the row engine raises Spark's error.
    def form(unit: Long): VarkaVectorIR = new IntArith(IntOp.MUL, Overflow.WRAP,
      new GuardedRange(longCol, 0L, (86400000000000L - 1) / unit), longSlot(0))
    val seconds = VarkaExpressionCompiler.compile(Seq(out(TimeFromSeconds(l))), withLong).get
    assert(seconds.outputs.asScala.toSeq === Seq(form(1000000000L)))
    assert(seconds.longLiterals.asScala.toSeq === Seq(1000000000L))
    assert(seconds.outputTypes.asScala.toSeq === Seq(TimeType(6)))
    val millis = VarkaExpressionCompiler.compile(Seq(out(TimeFromMillis(l))), withLong).get
    assert(millis.outputs.asScala.toSeq === Seq(form(1000000L)))
    val micros = VarkaExpressionCompiler.compile(Seq(out(TimeFromMicros(l))), withLong).get
    assert(micros.outputs.asScala.toSeq === Seq(form(1000L)))
    // A round trip composes: the conversion's division under the conversion's multiply.
    val trip = VarkaExpressionCompiler.compile(
      Seq(out(TimeFromMicros(TimeToMicros(t6)))), withLong).get
    assert(trip.outputs.asScala.toSeq === Seq(new IntArith(IntOp.MUL, Overflow.WRAP,
      new GuardedRange(new ConstDivide(longCol, 1000L, nanosPerDay), 0L, 86399999999L),
      longSlot(0))))
  }

  test("date - date lowers to a guarded multiply of the widened day count, datediff is untouched") {
    // SubtractDates.evalFunc is multiplyExact(subtractExact(end, start), MICROS_PER_DAY). The
    // dates are widened first, so the subtraction is exact on the long lane and the only failure
    // left is the multiply: the guard on the count is that multiply's range, 106751991 days
    // being Long.MaxValue / MICROS_PER_DAY. The end operand is compiled first.
    val minus = VarkaExpressionCompiler.compile(
      Seq(out(SubtractDates(d2, d, legacyInterval = false))), childOutput).get
    assert(minus.outputs.asScala.toSeq === Seq(new IntArith(IntOp.MUL, Overflow.WRAP,
      new GuardedRange(new IntArith(IntOp.SUB, Overflow.WRAP,
        new WidenLane(new ColumnRef(0)), new WidenLane(new ColumnRef(1))),
        -106751991L, 106751991L), longSlot(0))))
    assert(minus.inputOrdinals.asScala.toSeq === Seq(1, 0))
    assert(minus.longLiterals.asScala.toSeq === Seq(86400000000L))
    assert(minus.outputTypes.asScala.toSeq === Seq(DayTimeIntervalType(DayTimeIntervalType.DAY)))
    assert(minus.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    // datediff is a different expression with an int result, which rests on the column bound.
    val diff = VarkaExpressionCompiler.compile(Seq(out(DateDiff(d, d2))), childOutput).get
    assert(diff.outputs.asScala.toSeq === Seq(new IRDateDiff(inBound(0), inBound(1))))
    assert(diff.outputTypes.asScala.toSeq === Seq(IntegerType))
    assert(diff.lane(VarkaEmitOptions.DEFAULTS) === LaneType.INT)
  }

  test("date - date with the legacy CalendarInterval result declines with its reason") {
    val reason = declineReason(SubtractDates(d, d2, legacyInterval = true))
    assert(reason.contains("legacy CalendarInterval subtraction"), reason)
  }

  /** The long-lane divisors under `root`, for the shapes the TIME producers build. */
  private def longDivisors(root: VarkaVectorIR): Set[Long] = root match {
    case c: ConstDivide => longDivisors(c.child) + c.divisor
    case a: IntArith => longDivisors(a.left) ++ longDivisors(a.right)
    case w: VarkaDecimalNodes.WidenDecimal => longDivisors(w.child)
    case _ => Set.empty
  }

  test("the decimal-valued TIME expressions fuse at an output root through the decimal store") {
    // VARKA-157 2.3: time_to_seconds(t) is (n + 500) / 1000, and the second with its fraction
    // is s * 10^p + (n % 10^9) / 10^(9 - p), with no fraction division at p = 0 or p = 9.
    val compiled = VarkaExpressionCompiler.compile(Seq(out(TimeToSeconds(t6))), withLong).get
    assert(compiled.outputs.asScala.toSeq === Seq(new VarkaDecimalNodes.WidenDecimal(
      new ConstDivide(new IntArith(IntOp.ADD, Overflow.WRAP, longCol, longSlot(0)), 1000L,
        86400L * 1000000000L + 500L))))
    assert(compiled.longLiterals.asScala.toSeq === Seq(500L))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DecimalType(14, 6)))
    for (p <- 0 to 9) {
      val tp = AttributeReference("tp", TimeType(p))()
      val fraction = VarkaExpressionCompiler.compile(Seq(out(SecondsOfTimeWithFraction(tp))),
        Seq(tp)).toScala
      assert(fraction.isDefined, s"extract(SECOND) over TIME($p) declined")
      val root = fraction.get.outputs.asScala.head
      assert(root.isInstanceOf[VarkaDecimalNodes.WidenDecimal], root)
      val fractionDivisor =
        if (p == 0 || p == 9) Set.empty[Long] else Set(Decimal.POW_10(9 - p))
      assert(longDivisors(root) === Set(1000000000L, 60L) ++ fractionDivisor, p)
      assert(fraction.get.outputTypes.asScala.toSeq === Seq(DecimalType(2 + p, p)))
    }
  }

  test("the decimal-valued TIME expressions fuse below a root as decimal operands") {
    // VARKA-348 2.4: a decimal value is the decimal compiler's wherever it stands, so the TIME
    // producers' unscaled longs are a sum's operands under the store and a comparison's.
    for (e <- Seq(SecondsOfTimeWithFraction(t6), TimeToSeconds(t6))) {
      val sum = VarkaExpressionCompiler.compile(Seq(out(Add(e, e))), withLong).toScala
      assert(sum.isDefined, s"$e + $e declined")
      val root = sum.get.outputs.asScala.head
      assert(root.isInstanceOf[VarkaDecimalNodes.WidenDecimal], root)
      assert(root.asInstanceOf[VarkaDecimalNodes.WidenDecimal].child.isInstanceOf[IntArith], root)
      assert(sum.get.outputTypes.asScala.toSeq === Seq(Add(e, e).dataType))
      val t = e.dataType.asInstanceOf[DecimalType]
      val below = LessThan(e, Literal(Decimal(BigDecimal("10.5"), t.precision, t.scale), t))
      assert(VarkaExpressionCompiler.compile(Seq(out(below)), withLong).toScala.isDefined,
        s"$below declined")
    }
  }

  test("a decimal output above precision 18 is the lane pair's, and a form it lacks declines " +
      "with its reason at plan time") {
    val conf = SQLConf.get.clone()
    conf.setConfString(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS.key, "true")
    SQLConf.withExistingConf(conf) {
    // A wide output is the value's two words (VarkaDecimalCompiler.output, VARKA-359), a sum
    // within 38 digits among them (VARKA-360), and one Spark caps at 38 digits with its scale
    // kept behind its check (360c1); one whose scale the cap cuts is row 363's, so the
    // projection never reaches the allocator's assertion.
    val wide = AttributeReference("wide", DecimalType(19, 2))()
    val capped = AttributeReference("capped", DecimalType(38, 2))()
    for ((sum, column) <- Seq((Add(wide, wide), wide), (Add(capped, capped), capped))) {
      val stored = VarkaExpressionCompiler.compile(Seq(out(sum)), childOutput :+ column).toScala
      assert(stored.exists(_.outputs.asScala.forall(
        _.isInstanceOf[VarkaDecimalNodes.InterleaveDecimal])), stored)
    }
    // Part 363a3: a one-scale sum cut by one digit is the lane pair's too, a value now. Two
    // scales are the split form's and the digit form's where the coarser operand's rescale
    // stays within 38 digits (parts 363c1 and 363c2), and the guarded split form's where it
    // can pass them (VARKA-363.md 11.4.8, part 363c3), so cut + zeroScale is a value too.
    val cut = AttributeReference("cut", DecimalType(38, 10))()
    val zeroScale = AttributeReference("zeroScale", DecimalType(38, 0))()
    val deep = VarkaEmitOptions.DEFAULTS.withMaxChainDepth(64)
    for (sum <- Seq(Add(cut, cut), Add(cut, zeroScale))) {
      val stored = VarkaExpressionCompiler.compile(Seq(out(sum)),
        childOutput ++ Seq(cut, zeroScale), deep).toScala
      assert(stored.exists(_.outputs.asScala.forall(
        _.isInstanceOf[VarkaDecimalNodes.InterleaveDecimal])), s"$sum: $stored")
    }
    }
    // The one sum form the pair still lacks: under allowPrecisionLoss=false Spark keeps the
    // scale, and an operand rescaled by more than 18 digits has no pairTimesWord, so the sum
    // declines at plan time with the reason that no row of this milestone owns it
    // (VARKA-363.md 11.4.8, the sweep's class K).
    val keep = SQLConf.get.clone()
    keep.setConfString(SQLConf.DECIMAL_OPERATIONS_ALLOW_PREC_LOSS.key, "false")
    SQLConf.withExistingConf(keep) {
      val whole = AttributeReference("whole", DecimalType(38, 0))()
      val fine = AttributeReference("fine", DecimalType(38, 20))()
      val reason = declineReason(Add(whole, fine), childOutput ++ Seq(whole, fine))
      assert(reason.contains("rescaled by more than 18 digits is no row's in this milestone"),
        reason)
    }
  }

  test("a decimal output fuses beside a long-lane output, and beside an int one apart") {
    // One kernel is driven at one lane: the decimal store is a long root's, so beside hour(t),
    // which narrows at its store, it shares the long lane, and beside an int entry it is set
    // aside for a kernel of its own (VARKA-480) rather than refused at emission.
    val both = VarkaExpressionCompiler.compile(
      Seq(out(TimeToSeconds(t6)), out(HoursOfTime(t6))), withLong).toScala
    assert(both.isDefined)
    assert(both.get.outputTypes.asScala.toSeq === Seq(DecimalType(14, 6), IntegerType))
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(DateAdd(d, Literal(1))), out(TimeToSeconds(t6))), withLong).get
    assert(partial.declines.isEmpty, partial.declines)
  }

  test("a decimal output root is admitted up to precision 18, and a wider one is refused as " +
      "no long's store") {
    // The admission 157b's producers call where a decimal-valued root meets its output's type
    // (VarkaDecimalCompiler.outputRoot), held here over every type rather than only the TIME
    // producers' two. The store writes a long and its sign extension, so a wider type, whose
    // output is the lane pair's store of its own two words (VARKA-359), is a caller's error.
    val value = new ColumnRef(0, LaneType.LONG)
    for (t <- Seq(DecimalType(1, 0), DecimalType(10, 2), DecimalType(18, 6))) {
      val sink = new DeclineSink(childOutput, VarkaEmitOptions.DEFAULTS.withRangeSets(false))
      val root = VarkaDecimalCompiler.outputRoot(Literal.create(null, t), value, sink)
      assert(root.toScala === Some(new VarkaDecimalNodes.WidenDecimal(value)), t)
      assert(sink.take().isEmpty, t)
    }
    for (t <- Seq(DecimalType(19, 0), DecimalType(30, 4), DecimalType(38, 18))) {
      val sink = new DeclineSink(childOutput, VarkaEmitOptions.DEFAULTS.withRangeSets(false))
      intercept[IllegalArgumentException](
        VarkaDecimalCompiler.outputRoot(Literal.create(null, t), value, sink))
    }
    intercept[IllegalArgumentException](VarkaDecimalCompiler.outputRoot(
      Literal(1L), value,
      new DeclineSink(childOutput, VarkaEmitOptions.DEFAULTS.withRangeSets(false))))
  }

  test("an int operation keeps its check over an operand whose lane may have wrapped, even " +
      "where its result's interval fits int32") {
    // p is the popcount to the fifth power, [0, 2^30], so p + p is [0, 2^31] and its lane is
    // Int.MinValue with every bit of i set; subtracting [100, 200] from that overflows, though
    // the difference of the intervals is within int32.
    val count = new BitCount(new ColumnRef(0))
    var p: VarkaVectorIR = count
    for (_ <- 0 until 4) p = new IntArith(IntOp.MUL, Overflow.WRAP, p, count)
    val sum = new IntArith(IntOp.ADD, Overflow.WRAP, p, p)
    val literals = new VarkaSlotTable
    val zero = VarkaNodeCompiler.intSlot(0, literals)
    val sink = new DeclineSink(Seq(i, i), VarkaEmitOptions.DEFAULTS)
    def removed(op: IntOp, l: VarkaVectorIR, r: VarkaVectorIR): Boolean =
      VarkaNodeCompiler.cannotOverflow(op, l, r, literals, sink)
    val positive = new GuardedRange(new ColumnRef(1), 100, 200)
    val negative = new GuardedRange(new ColumnRef(1), -200, -100)
    assert(!removed(IntOp.SUB, sum, positive))
    assert(!removed(IntOp.ADD, sum, negative))
    assert(!removed(IntOp.ADD, negative, sum))
    // Over an operand within int32 the result's interval still decides.
    assert(removed(IntOp.SUB, p, positive))
    // A product by zero cannot overflow, whatever the other lane holds.
    assert(removed(IntOp.MUL, sum, zero))
  }

  test("a TIME unit or level that is not a literal, or not a unit, declines with the reason") {
    // The divisor is part of the kernel's shape, so a unit that is not known at compile time
    // would need a kernel per distinct value - the same rule trunc(d, fmt) applies. An unknown
    // unit is the row engine's error to raise, not a kernel's to approximate.
    val notLiteral = declineReason(TimeDiff(Upper(Literal("hour")), t3, t6), withLong)
    assert(notLiteral.contains("is not a literal"), notLiteral)
    val unknown = declineReason(TimeTrunc(Literal("FORTNIGHT"), t6), withLong)
    assert(unknown.contains("unknown level 'FORTNIGHT'"), unknown)
    // And a day is not a TIME unit: DateTimeUtils stops at HOUR, so this table does too.
    val day = declineReason(TimeDiff(Literal("DAY"), t3, t6), withLong)
    assert(day.contains("unknown unit 'DAY'"), day)
  }

  test("t + dt lowers to a wrapping add under two range guards, and no precision step") {
    // DateTimeUtils.timeAddInterval is addExact(t, multiplyExact(dt, 1000)), a throw if the
    // sum leaves [0, NANOS_PER_DAY), then a truncation to the target precision. The interval
    // is held to a day first - beyond that every sum is out of the day and Spark throws on
    // every such row - which is also what keeps the multiply and the add under 2^48, so they
    // wrap without ever needing to. The sum is then held to the day, which is the throw as a
    // decline. Both guards carry their bounds, since two shapes with different bounds must
    // not share a kernel.
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(TimeAddInterval(t6, dt))), withLong).get
    val micros = new GuardedRange(longCol2, -86400000000L, 86400000000L)
    val nanos = new IntArith(IntOp.MUL, Overflow.WRAP, micros, longSlot(0))
    assert(compiled.outputs.asScala.toSeq === Seq(new GuardedRange(
      new IntArith(IntOp.ADD, Overflow.WRAP, longCol, nanos), 0L, 86399999999999L)))
    assert(compiled.longLiterals.asScala.toSeq === Seq(1000L))
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(8, 9))
    assert(compiled.outputTypes.asScala.toSeq === Seq(TimeType(6)))
  }

  test("t + a literal interval folds the interval to a slot and guards only the sum") {
    // The interval's own guard is a compile-time question when the interval is a literal: one
    // inside a day is already nanoseconds to add, and one beyond it crosses midnight for every
    // time, which declines - the row engine raises the same error on every row.
    val hour = Literal(3600000000L, DayTimeIntervalType(DayTimeIntervalType.HOUR))
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(TimeAddInterval(t6, hour))), withLong).get
    assert(compiled.outputs.asScala.toSeq === Seq(new GuardedRange(
      new IntArith(IntOp.ADD, Overflow.WRAP, longCol, longSlot(0)), 0L, 86399999999999L)))
    assert(compiled.longLiterals.asScala.toSeq === Seq(3600000000000L))
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(8))
    val twoDays = Literal(2L * 86400000000L, DayTimeIntervalType(DayTimeIntervalType.DAY))
    val reason = declineReason(TimeAddInterval(t6, twoDays), withLong)
    assert(reason.contains("longer than a day"), reason)
  }

  test("t + a literal interval of Long.MinValue microseconds declines, like any beyond a day") {
    // `Math.abs(Long.MIN_VALUE)` is negative, so a guard written `abs(micros) > day` let this one
    // through to `micros * 1000`, which wraps to 0 and made the kernel add nothing, where Spark's
    // multiplyExact throws on every row (VARKA-293). The bounds are compared as a range.
    Seq(Long.MinValue, Long.MinValue + 1, -86400000001L, 86400000001L, Long.MaxValue).foreach {
      micros =>
        val interval = Literal(micros, DayTimeIntervalType(DayTimeIntervalType.DAY))
        val reason = declineReason(TimeAddInterval(t6, interval), withLong)
        assert(reason.contains("longer than a day"), s"$micros: $reason")
    }
    // The day itself, either way, is inside the guard: the sum is checked against the day.
    Seq(-86400000000L, 86400000000L).foreach { micros =>
      val interval = Literal(micros, DayTimeIntervalType(DayTimeIntervalType.DAY))
      assert(VarkaExpressionCompiler.compile(
        Seq(out(TimeAddInterval(t6, interval))), withLong).isPresent, micros)
    }
  }

  test("a comparison over t + dt fuses whole, with the guard inside the predicate") {
    // The comparison's operand rule falls through to `compileNode`, so a lowered TIME
    // expression is an operand like a column is; the guard rides inside the predicate, where
    // a condition gives it the empty arm chain and it condemns the batch for any lane outside
    // the day. What makes this worth pinning is the end-to-end decline test in
    // VarkaTimeArithmeticSuite, which depends on every conjunct fusing.
    val noon = Literal(12L * 3600 * 1000000000L, TimeType(6))
    val predicate = VarkaExpressionCompiler.compilePredicate(
      And(GreaterThan(t6, noon), LessThan(TimeAddInterval(t6, dt), noon)), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.forall(_.fused),
        predicate.specs.asScala.toSeq.flatMap(_.decline.toScala).map(_.reason))
  }

  test("timeAddInterval's precision truncation is the identity for every admitted type") {
    // The argument the lowering rests on, checked against the types rather than assumed: the
    // time is a multiple of 10^(9 - p), the interval's nanoseconds a multiple of 10^3 - or of
    // a whole minute for an end field coarser than SECOND - and the target is what
    // TimeAddInterval.replacement computes, so the sum already has nothing below the target.
    for (p <- Seq(0, 1, 3, 6, 9)) {
      val fine = DayTimeIntervalType(DayTimeIntervalType.DAY, DayTimeIntervalType.SECOND)
      val coarse = DayTimeIntervalType(DayTimeIntervalType.DAY, DayTimeIntervalType.MINUTE)
      assert(!VarkaTimeCompiler.timeAddIntervalTruncates(TimeType(p), fine, math.max(p, 6)),
        s"TIME($p) + a second-ended interval")
      assert(!VarkaTimeCompiler.timeAddIntervalTruncates(TimeType(p), coarse, p),
        s"TIME($p) + a minute-ended interval")
    }
    // And the check is not vacuous: a target coarser than the sum's granularity truncates -
    // a nanosecond time plus a microsecond interval, asked for at six digits.
    assert(VarkaTimeCompiler.timeAddIntervalTruncates(TimeType(9),
      DayTimeIntervalType(DayTimeIntervalType.DAY, DayTimeIntervalType.SECOND), 6))
  }

  test("a TIME expression declines by name, not as `unsupported expression`") {
    // VARKA-102 lowers these one group at a time, and the difference between "not lowered yet"
    // and "unsupported" is what tells a reader where the work stands. The same distinction task
    // 89 drew for `extract(MONTH FROM ym)`.
    // make_time is the one waiting on VARKA-28's widening; the extracts and the conversions are
    // lowered, and the decimal-valued two decline by their own reason.
    val reason = declineReason(
      MakeTime(Literal(1), Literal(2), Literal(Decimal(3), DecimalType(16, 6))), withLong)
    assert(reason.contains("make_time"), reason)
    assert(reason.contains("VARKA-102"), reason)
  }

  test("floor and ceil over a double or a cast name the row that owns it") {
    // The analyzer casts a FLOAT, SMALLINT or STRING operand to DOUBLE, so the rounding arm sees
    // a cast and names the row that serves its source type, if any; a bare double names the row
    // that converts it to a bigint. (A decimal floor as an output is declined first by the
    // decimal store, so its arm's row 351 is not reached here.)
    val f = AttributeReference("f", FloatType)()
    val s = AttributeReference("s", StringType)()
    val dbl = AttributeReference("dbl", DoubleType)()
    val output = childOutput ++ Seq(f, s, dbl)
    def bothOver(x: Expression): Seq[Expression] = Seq(Floor(x), Ceil(x))
    // A FLOAT and a SMALLINT are 344c's; a STRING is no rounding row's, so none is named.
    for (from <- Seq(f, sh, s); e <- bothOver(Cast(from, DoubleType))) {
      val reason = declineReason(e, output)
      assert(reason.contains(s"a cast from ${from.dataType.simpleString} to double"), reason)
      if (from eq s) {
        assert(reason.contains("which no rounding form serves") && !reason.contains("row 34"),
          reason)
      } else {
        assert(reason.contains("row 344c"), reason)
      }
    }
    // A bare double fuses through 344b's floor and ceiling to the long lane.
    for (e <- bothOver(dbl)) {
      assert(VarkaExpressionCompiler.compile(Seq(out(e)), output).isPresent,
        s"$e did not fuse (344b)")
    }
  }

  test("round, bround and truncate over a decimal decline by the type, at every scale") {
    // A DECIMAL of precision 18 or less is read on the long lane as its unscaled value, so a
    // lane lookup alone would hand the integer rounding the unscaled long and ignore the scale
    // and the result's type; at a non-negative scale the identity would be as wrong. Each is
    // compared with a decimal literal of its own type, so the decline is the operator's, by
    // the decimal lane or the family, rather than the decimal output store's.
    val dec = AttributeReference("dec", DecimalType(10, 2))()
    for (e <- Seq(Round(dec, Literal(-1), false), Round(dec, Literal(1), true),
        BRound(dec, Literal(-2), false), BRound(dec, Literal(0), true),
        Truncate(dec, Literal(-1), false), Truncate(dec, Literal(1), false))) {
      val reason = declineReason(GreaterThan(e, Literal.create(Decimal(0), e.dataType)),
        childOutput :+ dec)
      assert(reason.contains("decimal"), reason)
      assert(reason.contains("351"), reason)
    }
  }

  test("round, bround and truncate name the row that owns a form not built") {
    val l = AttributeReference("l", LongType)()
    val dbl = AttributeReference("dbl", DoubleType)()
    val i = AttributeReference("i", IntegerType)()
    val output = childOutput ++ Seq(l, dbl, i)
    // A BIGINT at a negative scale fuses through the long lane's pre-shift (VARKA-344, part
    // 344a3), at every mode and at a scale past 10^19 where the quotient is 0.
    for (e <- Seq(Round(l, Literal(-1), false), BRound(l, Literal(-19), true),
        Truncate(l, Literal(-3), false))) {
      assert(fuses(e, output), e.toString)
    }
    // A double at a scale outside [0, 22] and a float at any scale decline by name (VARKA-346).
    assert(declineReason(Round(dbl, Literal(-1), false), output).contains("a negative scale"))
    assert(declineReason(BRound(dbl, Literal(23), true), output).contains("above 22"))
    assert(declineReason(Truncate(dbl, Literal(null, IntegerType), false), output)
      .contains("a null scale"))
    val flt = AttributeReference("flt", FloatType)()
    assert(declineReason(Round(flt, Literal(1), false), output :+ flt)
      .contains("over a float"))
    assert(declineReason(Round(i, Literal(-101), false), output).contains("below -100"))
    assert(declineReason(Round(i, Literal(null, IntegerType), false), output)
      .contains("a null scale"))
  }

  test("round, bround and truncate over a double are one rounding-to-scale node") {
    val dbl = AttributeReference("dbl", DoubleType)()
    val col = new ColumnRef(0, LaneType.DOUBLE)
    for ((e, mode, scale) <- Seq((Round(dbl, Literal(2), true), ScaleMode.HALF_UP, 2),
        (BRound(dbl, Literal(0), false), ScaleMode.HALF_EVEN, 0),
        (Truncate(dbl, Literal(22), true), ScaleMode.DOWN, 22))) {
      val compiled = VarkaExpressionCompiler.compile(Seq(out(e)), Seq(dbl)).get
      assert(compiled.outputs.asScala.toSeq ===
        Seq(new RoundToScale(mode, scale, col, ScaleOut.DOUBLE)), e)
    }
  }

  test("rint over a double column is one rounding node, in a kernel of its own") {
    val dbl = AttributeReference("dbl", DoubleType)()
    val compiled = VarkaExpressionCompiler.compile(Seq(out(Rint(dbl))), Seq(dbl)).get
    assert(compiled.outputs.asScala.toSeq === Seq(new RoundToIntegral(RoundMode.RINT,
      new ColumnRef(0, LaneType.DOUBLE))))
  }

  test("NormalizeNaNAndZero is one canonicalisation, and the tag over it compiles as its child") {
    val dbl = AttributeReference("dbl", DoubleType)()
    val flt = AttributeReference("flt", FloatType)()
    val cols = Seq(dbl, flt)
    def outputs(e: Expression): Seq[VarkaVectorIR] =
      VarkaExpressionCompiler.compile(Seq(out(e)), cols).get.outputs.asScala.toSeq
    // The inputs are mapped densely, so the one column an entry reads is ordinal 0.
    val canonD = CanonicalFloat.of(new ColumnRef(0, LaneType.DOUBLE))
    val canonF = CanonicalFloat.of(new ColumnRef(0, LaneType.FLOAT))
    assert(outputs(NormalizeNaNAndZero(dbl)) === Seq(canonD))
    assert(outputs(NormalizeNaNAndZero(flt)) === Seq(canonF))
    // The form the optimizer writes over a key, and that form normalised once more: one node.
    assert(outputs(KnownFloatingPointNormalized(NormalizeNaNAndZero(dbl))) === Seq(canonD))
    assert(outputs(NormalizeNaNAndZero(KnownFloatingPointNormalized(NormalizeNaNAndZero(flt))))
      === Seq(canonF))
    // The tag alone canonicalises nothing: over a value that is not the node it is that value.
    val tagged = outputs(Add(KnownFloatingPointNormalized(dbl), Literal(1.0)))
    assert(tagged.size === 1 && tagged.head.isInstanceOf[IntArith] &&
      !VarkaVectorIR.canonical(tagged.head).contains("canon"), tagged)
    // The tag over a bare column is that column: forwarded, not copied by a kernel.
    val forwarded = VarkaExpressionCompiler.compilePartial(
      Seq(out(KnownFloatingPointNormalized(dbl)), out(Add(dbl, Literal(1.0)))), cols).get
    assert(forwarded.specs.get(0).isInstanceOf[ForwardedOutput], forwarded.specs)
    // The family's switch off declines the canonicalisation by its name.
    val off = VarkaExpressionCompiler.declines(Seq(out(NormalizeNaNAndZero(dbl))), cols,
      VarkaEmitOptions.DEFAULTS,
      new VarkaAdmission(java.util.Set.of(VarkaFamily.FLOATING_ARITHMETIC), false))
    assert(off.get(0).reason === VarkaFamily.FLOATING_ARITHMETIC.offReason())
  }

  test("hash and xxhash64 fold each child's word into the seed, one step a child") {
    val i = AttributeReference("i", IntegerType)()
    val l = AttributeReference("l", LongType)()
    val dbl = AttributeReference("dbl", DoubleType)()
    val flt = AttributeReference("flt", FloatType)()
    val cols = Seq(i, l, dbl, flt)
    def outputs(e: Expression, from: Seq[Attribute]): Seq[VarkaVectorIR] =
      VarkaExpressionCompiler.compile(Seq(out(e)), from).get.outputs.asScala.toSeq
    val intSeed = new LiteralSlot(0, LaneType.INT)
    val longSeed = new LiteralSlot(0, LaneType.LONG)
    // One column of each lane: the trees VarkaEmitterHashSuite runs against Spark.
    for ((col, lane) <- Seq(i -> LaneType.INT, l -> LaneType.LONG, dbl -> LaneType.DOUBLE,
        flt -> LaneType.FLOAT)) {
      val c = new ColumnRef(0, lane)
      assert(outputs(new Murmur3Hash(Seq(col)), Seq(col)) ===
        Seq(VarkaEmitterHashSuite.step(false, intSeed, c, longSeed)), s"hash($col)")
      assert(outputs(new XxHash64(Seq(col)), Seq(col)) === Seq(VarkaEmitterHashSuite.step(true,
        longSeed, c, new LiteralSlot(1, LaneType.LONG))), s"xxhash64($col)")
    }
    // A normalised key canonicalised once more by the hash is one canonicalisation.
    assert(outputs(new Murmur3Hash(Seq(KnownFloatingPointNormalized(NormalizeNaNAndZero(dbl)))),
      Seq(dbl)) === outputs(new Murmur3Hash(Seq(dbl)), Seq(dbl)))
    // Two children: the second step's seed is the first step's value, and a null literal child
    // is no step.
    val two = outputs(new Murmur3Hash(Seq(i, Literal(null, IntegerType), l)), Seq(i, l))
    assert(VarkaVectorIR.canonical(two.head).split("hash:").length === 4, two)
    // A floating child declines with the floating arithmetic family off, an integral one not.
    val off = new VarkaAdmission(java.util.Set.of(VarkaFamily.FLOATING_ARITHMETIC), false)
    assert(VarkaExpressionCompiler.declines(Seq(out(new Murmur3Hash(Seq(dbl)))), cols,
      VarkaEmitOptions.DEFAULTS, off).get(0).reason ===
      VarkaFamily.FLOATING_ARITHMETIC.offReason())
    assert(VarkaExpressionCompiler.declines(Seq(out(new Murmur3Hash(Seq(i)))), cols,
      VarkaEmitOptions.DEFAULTS, off).isEmpty)
    val hashOff = new VarkaAdmission(java.util.Set.of(VarkaFamily.HASH), false)
    assert(VarkaExpressionCompiler.declines(Seq(out(new XxHash64(Seq(i)))), cols,
      VarkaEmitOptions.DEFAULTS, hashOff).get(0).reason === VarkaFamily.HASH.offReason())
    // The decimal above 18 is row 337b's, and the collation-aware form is not claimed.
    val wide = AttributeReference("wide", DecimalType(38, 2))()
    assert(declineReason(new Murmur3Hash(Seq(wide)), childOutput :+ wide).contains("337b"))
    assert(declineReason(new CollationAwareMurmur3Hash(Seq(i)), childOutput :+ i) ===
      "unsupported expression")
    // A computed decimal child is one call of the decimal compiler, as a cast's operand is
    // (VARKA-348). The coalesce reads its operand's conditions for the value and again for the
    // validity, and the inner comparison is a call of the decimal compiler of its own: left
    // unentered, the hash's call would drop `i > 5` when that one ends and compile it twice.
    val a = AttributeReference("a", DecimalType(9, 2))()
    val b = AttributeReference("b", DecimalType(9, 2))()
    val picked = Coalesce(Seq(If(GreaterThan(i, Literal(5)), If(GreaterThan(a, b), a, b), b), a))
    VarkaExpressionCompiler.decimalConditionsCompiledForTesting()
    assert(outputs(new Murmur3Hash(Seq(picked)), Seq(i, a, b)).size === 1)
    assert(VarkaExpressionCompiler.decimalConditionsCompiledForTesting() === 2)
  }

  /**
   * The mode of the root multiply `e` compiles to: `FAIL` or `NULL` where its operands' bounds do
   * not rule out overflow, which the kernel then checks, and `WRAP` where they do (VARKA-95).
   */
  private def productMode(e: Expression, output: Seq[Attribute] = childOutput): Overflow =
    VarkaExpressionCompiler.compile(Seq(out(e)), output).get.outputs.asScala.head match {
      case a: IntArith if a.op == IntOp.MUL => a.mode
      case other => fail(s"$e is not a root multiply: $other")
    }

  private def declineReason(e: Expression, output: Seq[Attribute] = childOutput): String = {
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(e), out(DateAdd(d, Literal(1)))), output).get
    assert(partial.declines.asScala.contains(0), s"$e fused; expected it to decline")
    partial.declines.asScala(0).reason
  }

  test("a year-month interval column is a date-lane leaf, whatever its unit") {
    // The stored value is a count of months in every unit, so `d + ym` is VARKA-60's
    // column-count AddMonths with no conversion - one arm, three units, the same IR. The unit
    // survives only on the Spark type, which is what `outputTypes` carries.
    for (col <- Seq(ymm, ymy, ym)) {
      val compiled = VarkaExpressionCompiler.compile(
        Seq(out(DateAddYMInterval(d, col))), withIntervals).get
      assert(compiled.outputs.asScala.toSeq === Seq(new IRAddMonths(inBound(0),
          new ColumnRef(1))),
        s"unit ${col.dataType.simpleString} did not compile to a column-count add_months")
      assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
    }
    // The leaf and the literal, in the positions Spark's typing lets an interval reach: an
    // ordered comparison, and a same-typed coalesce whose output is the interval itself.
    val months = Literal(6, YearMonthIntervalType(YearMonthIntervalType.MONTH,
      YearMonthIntervalType.MONTH))
    // Through the predicate path, not as a projected value: a boolean projection output is
    // scope item 5 and no interval makes it one.
    val cmp = VarkaExpressionCompiler.compilePredicate(GreaterThan(ymm, months), withIntervals,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(cmp.fusedConjuncts.size === 1)
    val coalesced = VarkaExpressionCompiler.compile(
      Seq(out(Coalesce(Seq(ymm, months)))), withIntervals).get
    assert(coalesced.outputTypes.asScala.toSeq === Seq(ymm.dataType),
      "the fused output keeps the interval type, which is what allocateVector reads")
  }

  test("the MONTH-unit casts are relabels, and the YEAR-unit ones divide and multiply by 12") {
    // `intToYearMonthInterval` returns its operand unchanged for a MONTH end field and
    // `yearMonthIntervalToInt` does the same for a MONTH-ended interval, so both directions
    // are the identity on the lane and neither emits a node - the `unix_date` pattern.
    val toInterval = VarkaExpressionCompiler.compile(
      Seq(out(Cast(i, ymm.dataType))), withIntervals).get
    assert(toInterval.outputs.asScala.toSeq === Seq(new ColumnRef(0)))
    assert(toInterval.outputTypes.asScala.toSeq === Seq(ymm.dataType))
    val toInt = VarkaExpressionCompiler.compile(
      Seq(out(Cast(ymm, IntegerType))), withIntervals).get
    assert(toInt.outputs.asScala.toSeq === Seq(new ColumnRef(0)))
    assert(toInt.outputTypes.asScala.toSeq === Seq(IntegerType))

    // The YEAR unit is neither direction's identity: 12x one way, /12 the other. VARKA-68
    // widened the emitter's month-count position and takes the 12x (checked, so it fuses only
    // over a bound); the reverse direction is the division by twelve (VARKA-89).
    val years = VarkaExpressionCompiler.compile(
      Seq(out(Cast(ymy, IntegerType))), withIntervals).get
    assert(years.outputs.asScala.toSeq === Seq(new ConstDivide(new ColumnRef(0), 12)))
  }

  test("SPARK-VARKA-84: year's bound covers the whole admitted day range, not the guard's") {
    // `admitCalendar` admits a date up to NARROW_DECOMPOSE_MAX_DAYS, year 42400, through a
    // literal shift above a guarded column offset. A bound for `year` typed in as 40000 would
    // let `year(...) * 53000` prove itself safe at 2.12e9 while a row in year 42400 wraps at
    // 2.25e9 - a checked multiply emitted unchecked, which is the one class of failure the
    // ghost fallback cannot catch. So the bound is derived from the range.
    assert(VarkaChrono.YEAR_FIELD_MAGNITUDE ===
      java.time.LocalDate.ofEpochDay(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS).getYear)
    val farYear = Year(DateAdd(DateAdd(d, i), Literal(3000000)))
    assert(productMode(Multiply(farYear, Literal(53000), EvalMode.ANSI)) === Overflow.FAIL)
    // The corrected bound still proves the products it should: 42400 * 50000 is inside int32.
    val safe = VarkaExpressionCompiler.compile(
      Seq(out(Multiply(farYear, Literal(50000), EvalMode.ANSI))), childOutput).get
    assert(safe.outputs.asScala.head.isInstanceOf[IntArith])
    assert(safe.outputs.asScala.head.asInstanceOf[IntArith].mode() === Overflow.WRAP)
  }

  test("the YEAR-unit cast is a checked 12x, in both positions, bound permitting") {
    // `intToYearMonthInterval` multiplies by twelve with `Math.multiplyExact` whatever the
    // session's ANSI mode, so the multiply is checked and a bound removes it. `year(d)`
    // is bounded (`YEAR_FIELD_MAGNITUDE`, 42400) and 42400 * 12 is inside int32; a bare int
    // column is not bounded, so a range guard on its year count stands in for the check: the
    // batch declines (LEGACY and ANSI) or the lane is nulled (TRY) past it, and the multiply
    // inside it wraps.
    val bounded = VarkaExpressionCompiler.compile(
      Seq(out(Cast(Year(d), ymy.dataType))), withIntervals).get
    assert(bounded.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.MUL, Overflow.WRAP, new IRYear(inBound(0)), new LiteralSlot(0))))
    assert(bounded.outputTypes.asScala.toSeq === Seq(ymy.dataType))
    for ((mode, guardMode) <- Seq(EvalMode.LEGACY -> Overflow.FAIL, EvalMode.ANSI -> Overflow.FAIL,
        EvalMode.TRY -> Overflow.NULL)) {
      val guarded = VarkaExpressionCompiler.compile(
        Seq(out(Cast(i, ymy.dataType, None, mode))), withIntervals).get
      val mul = guarded.outputs.asScala.head.asInstanceOf[IntArith]
      assert(mul.op() === IntOp.MUL && mul.mode() === Overflow.WRAP)
      val guard = mul.left().asInstanceOf[GuardedRange]
      assert(guard.mode() === guardMode)
      assert(guard.lo() === -(Int.MaxValue / 12) && guard.hi() === Int.MaxValue / 12)
    }

    // The same expression in `add_months`' month-count position, which VARKA-68's emitter split
    // opened, fuses; `VarkaOperandPosition.MONTH_COUNT`, which the emitter checks, is what has
    // to agree.
    val inCount = VarkaExpressionCompiler.compile(
      Seq(out(DateAddYMInterval(d, Cast(Year(d), ymy.dataType)))), withIntervals).get
    assert(inCount.outputs.asScala.toSeq === Seq(new IRAddMonths(inBound(0),
      new IntArith(IntOp.MUL, Overflow.WRAP, new IRYear(inBound(0)),
        new LiteralSlot(0)))))
    // A bare column's count is guarded in that position too.
    val guardedCount = VarkaExpressionCompiler.compile(
      Seq(out(DateAddYMInterval(d, Cast(i, ymy.dataType)))), withIntervals).get
    assert(guardedCount.outputs.asScala.head.isInstanceOf[IRAddMonths])
  }

  test("`d - ym` fuses, its count a checked negation the guard covers") {
    // Spark rewrites `d - ym` to DateAddYMInterval(d, UnaryMinus(ym)), so the count is a
    // negated interval column. VARKA-63 lowers the negation and VARKA-68's emitter split lets
    // the month-count position hold it - a position `next_day`'s weekday does not share,
    // because VARKA-60's lanewise guard on the count's value covers a derived count and
    // `next_day` has no such guard.
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(DateAddYMInterval(d, UnaryMinus(ymm, false)))), withIntervals).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IRAddMonths(inBound(0),
      new IntNeg(Overflow.FAIL, new ColumnRef(1)))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
  }

  test("the interval algebra rides the int32 arithmetic nodes, always checked") {
    // None of these has a LEGACY wrapping form - Spark computes every one with addExact,
    // subtractExact, negateExact or multiplyExact in every mode - so the declared mode is FAIL
    // and only `intBound` takes the check off. Over two unbounded interval columns it stays.
    val add = VarkaExpressionCompiler.compile(
      Seq(out(Add(ymm, ym))), withIntervals).get
    assert(add.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(0), new ColumnRef(1))))
    assert(add.outputTypes.asScala.toSeq === Seq(ymm.dataType))
    val sub = VarkaExpressionCompiler.compile(
      Seq(out(Subtract(ymm, ym))), withIntervals).get
    assert(sub.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.SUB, Overflow.FAIL, new ColumnRef(0), new ColumnRef(1))))
    val neg = VarkaExpressionCompiler.compile(
      Seq(out(UnaryMinus(ymm, false))), withIntervals).get
    assert(neg.outputs.asScala.toSeq === Seq(new IntNeg(Overflow.FAIL, new ColumnRef(0))))

    // `abs` is not an op the IR has: it is the blend `if (x < 0) -x else x`, whose IntNeg arm
    // takes exactly the one input that overflows a negation. The guard under a CASE arm is
    // qualified by that arm (VARKA-79), so only the lanes that negate can condemn.
    // `d - CAST(i AS INTERVAL MONTH)`, which the analyzer spells as a negation over the
    // relabel cast, fuses on the same arm.
    val negCast = VarkaExpressionCompiler.compile(
      Seq(out(DateAddYMInterval(d, UnaryMinus(Cast(i, ymm.dataType))))), withIntervals).get
    assert(negCast.outputs.asScala.toSeq === Seq(new IRAddMonths(inBound(0),
      new IntNeg(Overflow.FAIL, new ColumnRef(1)))))

    val abs = VarkaExpressionCompiler.compile(
      Seq(out(Abs(ymm, false))), withIntervals).get
    assert(abs.outputs.asScala.toSeq === Seq(new IfElse(
      new Compare(CompareOp.LT, new ColumnRef(0), new LiteralSlot(0)),
      new IntNeg(Overflow.FAIL, new ColumnRef(0)), new ColumnRef(0))))

    // make_ym_interval is `m + 12 * y`, two checked nodes composed; bounded operands remove
    // both checks. Any other year is guarded by the counts whose months fit an int, so the
    // product wraps and the sum alone keeps its check, unless the months cannot take it out.
    val mk = VarkaExpressionCompiler.compile(
      Seq(out(MakeYMInterval(Year(d), Month(d)))), withIntervals).get
    assert(mk.outputs.asScala.toSeq === Seq(new IntArith(IntOp.ADD, Overflow.WRAP,
      new IRMonth(inBound(0)),
      new IntArith(IntOp.MUL, Overflow.WRAP, new IRYear(inBound(0)),
        new LiteralSlot(0)))))
    assert(mk.outputTypes.asScala.toSeq === Seq(YearMonthIntervalType()))
    def guarded(months: VarkaVectorIR, mode: Overflow, twelve: Int): IntArith =
      new IntArith(IntOp.ADD, mode, months, new IntArith(IntOp.MUL, Overflow.WRAP,
        new GuardedRange(new ColumnRef(0), -178956970L, 178956970L), new LiteralSlot(twelve)))
    for ((months, want) <- Seq(
        i -> guarded(new ColumnRef(0), Overflow.FAIL, 0),
        Literal(7) -> guarded(new LiteralSlot(0), Overflow.WRAP, 1),
        Literal(8) -> guarded(new LiteralSlot(0), Overflow.FAIL, 1))) {
      val columns = VarkaExpressionCompiler.compile(
        Seq(out(MakeYMInterval(i, months))), withIntervals).get
      assert(columns.outputs.asScala.toSeq === Seq(want), months)
      assert(columns.outputTypes.asScala.toSeq === Seq(YearMonthIntervalType()))
    }
    assert(declineReason(MakeYMInterval(Literal(178956971), i), withIntervals) ===
      "checked year-month interval multiply whose operands do not rule out overflow (only " +
        "an int * has the high-word test, VARKA-95.md decision 5)")
  }

  test("make_dt_interval sums its arguments in Spark's order, checked where a sum can leave " +
      "the long, and declines a checked form on a two-lane host") {
    val zero = Literal(Decimal(0L, 18, 6), DecimalType(18, 6))
    def make(days: Expression, hours: Expression, mins: Expression): MakeDTInterval =
      new MakeDTInterval(days, hours, mins, zero)
    val input = Seq(i, d)
    def compiled(e: Expression): (VarkaVectorIR, Seq[Long]) = {
      val plan = VarkaExpressionCompiler.compile(Seq(out(e)), input).get
      assert(plan.outputTypes.asScala.toSeq === Seq(DayTimeIntervalType()))
      (plan.outputs.asScala.head, plan.longLiterals.asScala.map(_.longValue).toSeq)
    }
    def term(count: VarkaVectorIR, slot: Int): VarkaVectorIR = new IntArith(IntOp.MUL,
      Overflow.WRAP, new WidenLane(count, LaneType.LONG), new LiteralSlot(slot, LaneType.LONG))
    val column = new ColumnRef(0)
    val days = term(new GuardedRange(column, -106751991L, 106751991L, Overflow.FAIL), 0)
    // The hours can take the days past the long, and the minutes their sum.
    assert(compiled(make(i, i, i)) === ((
      new IntArith(IntOp.ADD, Overflow.FAIL,
        new IntArith(IntOp.ADD, Overflow.FAIL, days, term(column, 1)), term(column, 2)),
      Seq(MICROS_PER_DAY, MICROS_PER_HOUR, MICROS_PER_MINUTE))))
    // Without days no int takes the sum out, and an argument left out adds nothing.
    assert(compiled(make(Literal(0), i, i)) === ((
      new IntArith(IntOp.ADD, Overflow.WRAP, term(column, 0), term(column, 1)),
      Seq(MICROS_PER_HOUR, MICROS_PER_MINUTE))))
    assert(compiled(make(i, Literal(0), Literal(0))) === ((days, Seq(MICROS_PER_DAY))))
    // The bounds of a day of the month rule out both the guard and the checks.
    val bounded = make(DayOfMonth(d), Month(d), Month(d))
    def checks(e: VarkaVectorIR): Boolean = e match {
      case a: IntArith => a.mode == Overflow.FAIL || checks(a.left) || checks(a.right)
      case w: WidenLane => checks(w.child)
      case _: GuardedRange => true
      case _ => false
    }
    assert(!checks(compiled(bounded)._1))

    assert(declineReason(make(Literal(106751992), i, i), input) ===
      "make_dt_interval of 106751992 days, past the long on every row")
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def reasons(e: Expression): Seq[String] = VarkaExpressionCompiler.declines(
      Seq(out(e)), input, VarkaEmitOptions.DEFAULTS, twoLane).asScala.values.map(_.reason).toSeq
    assert(reasons(make(i, i, i)) === Seq(VarkaKernelPlan.TWO_LANE_CHECK_REASON))
    assert(reasons(make(Literal(0), i, i)).isEmpty)
    assert(reasons(bounded).isEmpty)
  }

  test("a checked int multiply under checkedIntMultiply=LONG_TREE is a guarded product on the " +
      "long lane, where no bound clears it and the overflow check is on") {
    val options = VarkaEmitOptions.DEFAULTS
      .withCheckedIntMultiply(VarkaEmitOptions.CheckedIntMultiply.LONG_TREE)
    def compiled(e: Expression, under: VarkaEmitOptions = options): VarkaVectorIR =
      VarkaExpressionCompiler.compile(Seq(out(e)), childOutput, under).get.outputs.asScala.head
    val column = new ColumnRef(0)
    def tree(right: VarkaVectorIR, mode: Overflow): VarkaVectorIR =
      new NarrowLane(new GuardedRange(new IntArith(IntOp.MUL, Overflow.WRAP,
        new WidenLane(column, LaneType.LONG), new WidenLane(right, LaneType.LONG)),
        Int.MinValue.toLong, Int.MaxValue.toLong, mode))
    assert(compiled(Multiply(i, i, EvalMode.ANSI)) === tree(column, Overflow.FAIL))
    assert(compiled(Multiply(i, i, EvalMode.TRY)) === tree(column, Overflow.NULL))
    assert(compiled(Multiply(i, Literal(3), EvalMode.ANSI)) ===
      tree(new LiteralSlot(0), Overflow.FAIL))
    // The product is a day offset and a month count as the int node is.
    for (e <- Seq(DateAdd(d, Multiply(i, Literal(7), EvalMode.ANSI)),
        DateSub(d, Multiply(i, i, EvalMode.ANSI)))) {
      assert(VarkaExpressionCompiler.compile(Seq(out(e)), childOutput, options).isPresent, e)
    }
    // No check to place: the wrapping product stays on the int lane under either form.
    for (e <- Seq(Multiply(i, i, EvalMode.LEGACY),
        Multiply(DayOfMonth(d), Literal(3), EvalMode.ANSI))) {
      assert(compiled(e) === compiled(e, VarkaEmitOptions.DEFAULTS), e)
    }
    // The guard does not read checkIntOverflow, so with it off the node that does is built.
    val off = options.withCheckIntOverflow(false)
    for ((mode, overflow) <- Seq(EvalMode.ANSI -> Overflow.FAIL, EvalMode.TRY -> Overflow.NULL)) {
      assert(compiled(Multiply(i, i, mode), off) ===
        new IntArith(IntOp.MUL, overflow, column, column))
    }
  }

  test("the unit relabel type coercion inserts is admitted, the truncating one not") {
    // Two year-month intervals of different units do not meet directly: `TypeCoercion` widens
    // both to the hull, `YearMonthIntervalType(min(start), max(end))`, so `ymm + ymy` reaches
    // the compiler as an add over two casts to YEAR TO MONTH. Without an arm for that cast the
    // plainest spelling of group A's binary algebra declines, which is what this test would
    // have caught earlier than the differential did.
    val hull = YearMonthIntervalType(YearMonthIntervalType.YEAR, YearMonthIntervalType.MONTH)
    val coerced = Add(Cast(ymm, hull), Cast(ymy, hull))
    val compiled = VarkaExpressionCompiler.compile(Seq(out(coerced)), withIntervals).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(0), new ColumnRef(1))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(hull))
    // The relabel on its own, in a value position, emitting nothing at all.
    val bare = VarkaExpressionCompiler.compile(Seq(out(Cast(ymm, hull))), withIntervals).get
    assert(bare.outputs.asScala.toSeq === Seq(new ColumnRef(0)))
    assert(bare.outputTypes.asScala.toSeq === Seq(hull))

    // The other direction truncates - a YEAR end field keeps only the whole years, which is
    // `(v / 12) * 12` - and fuses as a division by twelve and a wrapping multiply by twelve,
    // which cannot overflow since the product is no larger than `v`. Coercion never produces it,
    // since it widens the end field; only a cast the user wrote reaches here.
    val years = YearMonthIntervalType(YearMonthIntervalType.YEAR, YearMonthIntervalType.YEAR)
    for (narrowing <- Seq(Cast(ym, years), Cast(ymm, years))) {
      val compiled = VarkaExpressionCompiler.compile(Seq(out(narrowing)), withIntervals).get
      assert(compiled.outputs.asScala.toSeq === Seq(new IntArith(IntOp.MUL, Overflow.WRAP,
        new ConstDivide(new ColumnRef(0), 12), new LiteralSlot(0))))
      assert(compiled.outputTypes.asScala.toSeq === Seq(years))
    }
    // A cast to the operand's own type is the identity in Spark, whatever the stored count.
    val same = VarkaExpressionCompiler.compile(Seq(out(Cast(ymy, years))), withIntervals).get
    assert(same.outputs.asScala.toSeq === Seq(new ColumnRef(0)))
  }

  test("`CAST(ymy AS INT)` is the division by twelve `extract(YEAR FROM ym)` builds") {
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(Cast(ymy, IntegerType))), withIntervals).get
    assert(compiled.outputs.asScala.toSeq === Seq(new ConstDivide(new ColumnRef(0), 12)))
    assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType))
  }

  test("`ym / num` for a literal int, short or byte fuses as the int-lane HALF_UP form") {
    // q = m / d; r = m - q * d (wrapping); q moves one step away from zero, in the direction
    // sign(m) * sign(d), iff |r| >= ceil(|d| / 2). The slots are the compiler's to number, so
    // the assertion is on the shape's pieces.
    for (num <- Seq[Literal](Literal(2), Literal(-7), Literal(12.toShort), Literal(-100.toByte),
        Literal(Int.MinValue), Literal(Int.MaxValue))) {
      val compiled = VarkaExpressionCompiler.compile(
        Seq(out(DivideYMInterval(ymm, num))), withIntervals).get
      assert(compiled.outputTypes.asScala.toSeq === Seq(YearMonthIntervalType()))
      val d = num.value.asInstanceOf[Number].intValue()
      val slots = compiled.literals.asScala.map(_.intValue).toSet
      assert(slots.contains(d) && slots.contains(((math.abs(d.toLong) + 1) / 2).toInt), num)
      compiled.outputs.asScala.toSeq match {
        case Seq(add: IntArith) =>
          assert(add.op() === IntOp.ADD && add.mode() === Overflow.WRAP, s"/ $d")
          add.left() match {
            case div: ConstDivide =>
              assert(div.divisor() === d.toLong && div.child().isInstanceOf[ColumnRef], s"/ $d")
            case other => fail(s"expected the quotient on the left of / $d, got $other")
          }
          assert(add.right().isInstanceOf[IfElse], s"/ $d")
        case other => fail(s"unexpected shape for / $d: $other")
      }
    }
    // One is the operand.
    def roots(e: Expression): Seq[VarkaVectorIR] =
      VarkaExpressionCompiler.compile(Seq(out(e)), withIntervals).get.outputs.asScala.toSeq
    assert(roots(DivideYMInterval(ymm, Literal(1))) === Seq(new ColumnRef(0)))
    // Minus one is the checked negation, at every width of the int family. The try_ form's guard
    // is every count but the least one, whose lane it nulls.
    for (minusOne <- Seq(Literal(-1), Literal(-1.toShort), Literal(-1.toByte))) {
      assert(roots(DivideYMInterval(ymm, minusOne)) ===
        Seq(new IntNeg(Overflow.FAIL, new ColumnRef(0))), minusOne.dataType)
      assert(roots(DivideYMInterval(ymm, minusOne, nullOnError = true)) ===
        Seq(new IntNeg(Overflow.WRAP, new GuardedRange(new ColumnRef(0), Int.MinValue + 1L,
          Int.MaxValue, Overflow.NULL))), minusOne.dataType)
    }
  }

  test("`ym / num` declines zero, long, decimal, NULL and column divisors") {
    assert(declineReason(DivideYMInterval(ymm, Literal(0)), withIntervals) ===
      "interval divided by a literal zero raises")
    assert(declineReason(DivideYMInterval(ymm, Literal(2L)), withIntervals) ===
      "interval divisor of type bigint takes LongMath.divide, which the int lane does not " +
        "lower")
    // A floating divisor needs no emit level: I2D and D2I are exact at every one.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(DivideYMInterval(ymm, Literal(2.5d)))), withIntervals).isPresent)
    assert(declineReason(DivideYMInterval(ymm, Literal(BigDecimal("2.5"))), withIntervals) ===
      "interval divisor of type decimal(2,1) is not an integral literal")
    assert(declineReason(DivideYMInterval(ymm, i), withIntervals) ===
      "interval divisor is not a literal")
    assert(declineReason(DivideYMInterval(ymm, Literal(null, IntegerType)), withIntervals) ===
      "interval divisor is a NULL literal")
  }

  test("`dt / num` and `dt * num` fuse the day split's forms and decline the rest, naming the " +
      "row that claims it") {
    val dt = AttributeReference("dt", DayTimeIntervalType())()
    val cols = childOutput :+ dt
    def dec(v: String): Literal = Literal(BigDecimal(v))
    for (e <- Seq(DivideDTInterval(dt, Literal(24)), DivideDTInterval(dt, Literal(-24.toShort)),
        DivideDTInterval(dt, Literal(86400000000L)), DivideDTInterval(dt, dec("1.5")),
        DivideDTInterval(dt, dec("-2.5")), DivideDTInterval(dt, Literal(1)),
        MultiplyDTInterval(dt, dec("1.5")), MultiplyDTInterval(dt, dec("-0.5")),
        MultiplyDTInterval(dt, dec("0.0")), MultiplyDTInterval(dt, dec("0.07")),
        // Denominators that do not divide a day, under a guard.
        DivideDTInterval(dt, Literal(7)), DivideDTInterval(dt, Literal(-365.toShort)),
        DivideDTInterval(dt, dec("7.0")), DivideDTInterval(dt, dec("1.3")),
        // Quotients that can leave the long.
        DivideDTInterval(dt, Literal(-1.toByte)), DivideDTInterval(dt, dec("-1.0")),
        DivideDTInterval(dt, dec("0.5")), DivideDTInterval(dt, dec("0.3")),
        DivideDTInterval(dt, dec("-0.7")),
        MultiplyDTInterval(dt, dec("0.000000001")))) {
      assert(fuses(e, cols), e.sql)
    }
    def underADay(fraction: String): String = s"day-time interval scaled by $fraction: the " +
      "division is exact for intervals of less than a day alone"
    Seq(
      DivideDTInterval(dt, Literal(0L)) -> "day-time interval divided by a literal zero raises",
      DivideDTInterval(dt, dec("0.00")) -> "day-time interval divided by a literal zero raises",
      DivideDTInterval(dt, Literal(Long.MinValue)) -> underADay("-1/9223372036854775808"),
      MultiplyDTInterval(dt, dec("1.000000001")) -> underADay("1000000001/1000000000"),
      DivideDTInterval(dt, i) -> VarkaKernelPlan.BIGINT_COLUMN_DIVIDE_UNKNOWN_REASON,
      DivideDTInterval(dt, Literal(null, IntegerType)) ->
        "day-time interval divisor is a NULL literal",
      MultiplyDTInterval(dt, Literal(null, DecimalType(2, 1))) ->
        "day-time interval factor is a NULL literal"
    ).foreach { case (e, reason) => assert(declineReason(e, cols) === reason, e.sql) }
  }

  test("day-time quotients by a divisor of no day, by a column and by an interval, and the " +
      "year-month one, compile to one division") {
    val dt = AttributeReference("dt", DayTimeIntervalType())()
    val dt2 = AttributeReference("dt2", DayTimeIntervalType())()
    val cols = withIntervals ++ Seq(dt, dt2)
    val level3 = VarkaEmitOptions.DEFAULTS.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    def roots(e: Expression): Seq[VarkaVectorIR] =
      VarkaExpressionCompiler.compile(Seq(out(e)), cols, level3).get.outputs.asScala.toSeq
    def nodes(e: Expression): Seq[VarkaVectorIR] = {
      val seen = scala.collection.mutable.ArrayBuffer.empty[VarkaVectorIR]
      def walk(n: VarkaVectorIR): Unit = {
        seen += n
        VarkaVectorIR.childrenOf(n).foreach(walk)
      }
      roots(e).foreach(walk)
      seen.toSeq
    }
    def guards(e: Expression): Set[(Long, Long, Overflow)] =
      nodes(e).collect { case g: GuardedRange => (g.lo, g.hi, g.mode) }.toSet

    val bound = ConstDivide.EXACT_DIVIDEND_BOUND - 1
    // 1 / 7, -1 / 7 and 10 / 13; the try_ form declines the batch as well, its guard being no
    // error of Spark's.
    for ((e, divisor, most) <- Seq(
        (DivideDTInterval(dt, Literal(7)), 7L, bound - 3),
        (DivideDTInterval(dt, Literal(-7)), -7L, bound - 3),
        (DivideDTInterval(dt, Literal(7), nullOnError = true), 7L, bound - 3),
        (DivideDTInterval(dt, Literal(BigDecimal("1.3"))), 13L, (bound - 6) / 10))) {
      roots(e) match {
        case Seq(q: ConstDivide) => assert(q.divisor === divisor, e)
        case other => fail(s"$e compiled to $other")
      }
      assert(guards(e) === Set((-most, most, Overflow.FAIL)), e)
    }
    // A column divides once. try_divide nulls the zero divisor and declines the least interval.
    for ((e, zero, checks) <- Seq(
        (DivideDTInterval(dt, i), Overflow.FAIL, Set.empty[(Long, Long, Overflow)]),
        (DivideDTInterval(dt, i, nullOnError = true), Overflow.NULL,
          Set((Long.MinValue + 1, Long.MaxValue, Overflow.FAIL))))) {
      val quotients = nodes(e).collect { case q: IntDivide => q }.toSet
      assert(quotients.size === 1 && quotients.head.mode === zero, e)
      assert(quotients.head.kind === DivKind.QUOT, e)
      assert(guards(e) === checks, e)
    }
    // A decimal column divides its unscaled long into the interval times 10^scale, whose guard is
    // no error of Spark's and declines the batch in both forms.
    def decimal(precision: Int, scale: Int): AttributeReference =
      AttributeReference("c", DecimalType(precision, scale))()
    for (scale <- Seq(0, 2, 8); tries <- Seq(false, true)) {
      val c = decimal(18, scale)
      val e = DivideDTInterval(dt, c, nullOnError = tries)
      val all = VarkaExpressionCompiler.compile(Seq(out(e)), cols :+ c, level3).get.outputs
      val seen = scala.collection.mutable.Set.empty[VarkaVectorIR]
      def walk(n: VarkaVectorIR): Unit =
        if (seen.add(n)) VarkaVectorIR.childrenOf(n).foreach(walk)
      all.forEach(n => walk(n))
      val most = Long.MaxValue / math.pow(10, scale).toLong
      assert(seen.collect { case g: GuardedRange => (g.lo, g.hi, g.mode) } ===
        Set((-most, most, Overflow.FAIL)), e)
      assert(seen.collect { case q: IntDivide => (q.kind, q.mode) } ===
        Set((DivKind.QUOT, if (tries) Overflow.NULL else Overflow.FAIL)), e)
    }
    for ((c, reason) <- Seq(
        decimal(18, 9) -> ("day-time interval divisor of type decimal(18,9): the division is " +
          "exact for intervals of less than a day alone"),
        decimal(18, 2) -> VarkaKernelPlan.BIGINT_COLUMN_DIVIDE_UNKNOWN_REASON)) {
      assert(declineReason(DivideDTInterval(dt, c), cols :+ c) === reason, c)
    }
    val wide = decimal(19, 2)
    val c = decimal(18, 6)
    for ((e, reason) <- Seq(
        DivideDTInterval(dt, wide) -> "a decimal column wider than 18 digits is row 359's",
        DivideDTInterval(Literal(9223372036855L, DayTimeIntervalType()), c) ->
          ("a day-time interval literal divided by a decimal(18,6): times ten to the scale it is " +
            "no long"))) {
      val declines = VarkaExpressionCompiler.declines(Seq(out(e)), cols ++ Seq(wide, c), level3)
      assert(declines.asScala.values.map(_.reason).toSeq === Seq(reason), e)
    }
    assert(VarkaExpressionCompiler.declines(
      Seq(out(DivideDTInterval(Literal(9223372036854L, DayTimeIntervalType()), c))), cols :+ c,
      level3).isEmpty)
    // Spark checks Long.MinValue div -1 for BIGINT operands alone, so the literal -1 wraps.
    def div(l: Expression, r: Expression, mode: EvalMode.Value): Expression =
      IntegralDivide(l, r, mode)
    val minusOne = Literal(-1L, DayTimeIntervalType())
    assert(roots(div(dt, minusOne, EvalMode.ANSI)) ===
      Seq(new IntNeg(Overflow.WRAP, new ColumnRef(0, LaneType.LONG))))
    assert(roots(div(ym, Literal(-1, YearMonthIntervalType()), EvalMode.ANSI)) ===
      Seq(new WidenLane(new IntNeg(Overflow.WRAP, new ColumnRef(0)))))
    for ((mode, zero) <- Seq(EvalMode.ANSI -> Overflow.FAIL, EvalMode.LEGACY -> Overflow.NULL)) {
      assert(roots(div(dt, dt2, mode)) === Seq(new IntDivide(DivKind.QUOT, zero,
        new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG))))
      val quotients = nodes(div(ym, ymm, mode)).collect { case q: IntDivide => q }
      assert(quotients.nonEmpty && quotients.forall(_.mode == zero), mode)
    }
    assert(declineReason(div(dt, Literal(0L, DayTimeIntervalType()), EvalMode.ANSI),
      cols) === "an integral division by a literal zero")
  }

  test("a day-time interval over -1 is the checked negation, and over a decimal whose reciprocal " +
      "is an integer the product") {
    val dt = AttributeReference("dt", DayTimeIntervalType())()
    val cols = withIntervals :+ dt
    val level3 = VarkaEmitOptions.DEFAULTS.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    def roots(e: Expression): Seq[VarkaVectorIR] =
      VarkaExpressionCompiler.compile(Seq(out(e)), cols, level3).get.outputs.asScala.toSeq

    val column = new ColumnRef(0, LaneType.LONG)
    for (num <- Seq[Literal](Literal(-1), Literal(BigDecimal("-1.0")))) {
      assert(roots(DivideDTInterval(dt, num)) === Seq(new IntNeg(Overflow.FAIL, column)), num)
      assert(roots(DivideDTInterval(dt, num, nullOnError = true)) ===
        Seq(new IntNeg(Overflow.WRAP, new GuardedRange(column, Long.MinValue + 1, Long.MaxValue,
          Overflow.NULL))), num)
    }
    for ((num, factor) <- Seq("0.5" -> 2, "-0.25" -> -4); nulls <- Seq(false, true)) {
      assert(roots(DivideDTInterval(dt, Literal(BigDecimal(num)), nulls)) ===
        roots(MultiplyDTInterval(dt, Literal(factor), nulls)), num)
    }
  }

  test("the try_ forms of interval arithmetic null their own error's lane and decline where " +
      "the check is wider than Spark's error (VARKA-665)") {
    val dt = AttributeReference("dt", DayTimeIntervalType())()
    val dt2 = AttributeReference("dt2", DayTimeIntervalType())()
    val cols = withIntervals ++ Seq(dt, dt2)
    def dec(v: String): Literal = Literal(BigDecimal(v))
    def roots(e: Expression): Seq[VarkaVectorIR] =
      VarkaExpressionCompiler.compile(Seq(out(e)), cols).get.outputs.asScala.toSeq

    for ((e, op) <- Seq(Add(ymm, ym, EvalMode.TRY) -> IntOp.ADD,
        Subtract(ymm, ym, EvalMode.TRY) -> IntOp.SUB,
        Add(dt, dt2, EvalMode.TRY) -> IntOp.ADD,
        Subtract(dt, dt2, EvalMode.TRY) -> IntOp.SUB)) {
      roots(e) match {
        case Seq(a: IntArith) =>
          assert(a.op() === op && a.mode() === Overflow.NULL, e.sql)
        case other => fail(s"unexpected shape for ${e.sql}: $other")
      }
    }
    // The guard of an integral factor, and of a decimal one with no division, is exact, so it
    // nulls its lane.
    for (num <- Seq[Literal](Literal(3), dec("3.0"))) {
      roots(MultiplyDTInterval(dt, num, nullOnError = true)) match {
        case Seq(m: IntArith) =>
          m.left() match {
            case g: GuardedRange => assert(g.mode() === Overflow.NULL, num)
            case other => fail(s"unexpected operand for * $num: $other")
          }
        case other => fail(s"unexpected shape for * $num: $other")
      }
    }
    // A form that cannot raise keeps the plain form's kernel.
    for (e <- Seq(DivideDTInterval(dt, Literal(24), nullOnError = true),
        DivideYMInterval(ymm, Literal(12), nullOnError = true),
        MultiplyDTInterval(dt, dec("-0.5"), nullOnError = true))) {
      assert(fuses(e, cols), e.sql)
    }
    def wider(n: Long, d: Long): String = s"day-time interval scaled by $n/$d in try_ form: " +
      "its range guard is wider than Spark's error, and would null rows Spark answers"
    Seq(
      MultiplyDTInterval(dt, dec("1.5"), nullOnError = true) -> wider(3, 2),
      DivideDTInterval(dt, dec("1.5"), nullOnError = true) -> wider(2, 3),
      DivideDTInterval(dt, dec("0.3"), nullOnError = true) -> wider(10, 3),
      DivideDTInterval(dt, Literal(0L), nullOnError = true) ->
        "day-time interval divided by a literal zero is NULL on every row",
      DivideYMInterval(ymm, Literal(0), nullOnError = true) ->
        "interval divided by a literal zero is NULL on every row"
    ).foreach { case (e, reason) => assert(declineReason(e, cols) === reason, e.sql) }
  }

  test("`extract(YEAR FROM ym)` fuses over a stored column, which no magic could serve") {
    // The point of the row: the operand is a stored month count with no bound at all, so the
    // calendar's range-narrowed magic is exact over about one forty-thousandth of it and cannot
    // be used. A division through 64-bit lanes is exact over the whole type, so this fuses where
    // every earlier Varka would have declined - and its baseline is therefore the row engine
    // rather than another lowering.
    for (col <- Seq(ymm, ymy, ym)) {
      val compiled = VarkaExpressionCompiler.compile(
        Seq(out(ExtractANSIIntervalYears(col))), withIntervals).get
      assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType))
      // The ordinal the column lands on is the compiler's to choose, so the assertion is on the
      // shape: one division by twelve, directly over a column.
      compiled.outputs.asScala.toSeq match {
        case Seq(div: ConstDivide) =>
          assert(div.divisor() === 12)
          assert(div.child().isInstanceOf[ColumnRef])
        case other => fail(s"expected one ConstDivide over a column, got $other")
      }
    }
  }

  test("`extract(MONTH FROM ym)` fuses with a byte result") {
    // `(months % 12).toByte`: the count less its truncating quotient by twelve times twelve,
    // narrowed to the byte lane at the store (VARKA-778).
    val fused = VarkaExpressionCompiler.compile(
      Seq(out(ExtractANSIIntervalMonths(ymm))), withIntervals).get
    assert(fused.outputTypes.asScala.toSeq === Seq(ByteType))
  }

  test("`ym * num` takes the int lane and names the types that are not one") {
    // A literal multiplier of any integral width fuses: over a bounded operand the check comes
    // off, over a stored column a range guard stands in for it. An int column is an unbounded
    // checked multiply, which an interval product declines. A bigint column is not an int32 lane
    // and declines by type, rather than reaching intOperand and being reported as "not an int
    // column or literal", which would hide what is wrong.
    val byLiteral = VarkaExpressionCompiler.compile(
      Seq(out(MultiplyYMInterval(Cast(Year(d), ymy.dataType), Literal(3)))), withIntervals).get
    // The result widens to YEAR TO MONTH whatever the operand's unit, which is Spark's own
    // typing and correct: scaling a year interval can produce months.
    assert(byLiteral.outputTypes.asScala.toSeq === Seq(YearMonthIntervalType()))
    assert(declineReason(MultiplyYMInterval(ymm, i), withIntervals) ===
      "checked year-month interval multiply whose operands do not rule out overflow (only " +
        "an int * has the high-word test, VARKA-95.md decision 5)")
    assert(fuses(MultiplyYMInterval(ymm, Literal(3L)), withIntervals))
    assert(fuses(MultiplyYMInterval(ymm, Literal(3.toShort)), withIntervals))
    assert(declineReason(MultiplyYMInterval(ymm, l), withIntervals :+ l) ===
      "interval multiplier of type bigint is not an int32 lane")
    // `try_multiply` is NULL on overflow, which the range guard answers by nulling the lane.
    assert(fuses(MultiplyYMInterval(ymm, Literal(3), nullOnError = true), withIntervals))
  }

  test("`ym * x` by a floating factor rounds the double product to the months by HALF_UP") {
    // VARKA-342 2.4: the product on the double lane, guarded to the doubles whose HALF_UP fits
    // the int, truncated, and the fractional part's step added back on the int lane.
    for (factor <- Seq(Literal(2.5d), Literal(2.5f))) {
      val compiled = VarkaExpressionCompiler.compile(
        Seq(out(MultiplyYMInterval(ymm, factor))), withIntervals).get
      assert(compiled.outputTypes.asScala.toSeq === Seq(YearMonthIntervalType()))
      compiled.outputs.asScala.toSeq match {
        case Seq(sum: IntArith) =>
          assert(sum.op() === IntOp.ADD && sum.mode() === Overflow.WRAP)
          assert(sum.right().isInstanceOf[IfElse])
          sum.left() match {
            case t: ConvertLane =>
              assert(t.target() === LaneType.INT)
              assert(t.child().isInstanceOf[GuardedRange])
            case other => fail(s"expected the truncation, got $other")
          }
        case other => fail(s"expected the HALF_UP sum over a truncation, got $other")
      }
    }
  }

  test("`dt * x` and `dt / x` by a double fuse at the named emit levels and decline at " +
      "the unknown one") {
    // D2L and L2D are one call at level 3 and exact AVX2 forms below it; the defaults'
    // unknown level refuses both (VARKA-343, parts 343L and 343b2b).
    for (options <- Seq(VarkaMatrix.base.withUseAVX(2),
        VarkaMatrix.base.withUseAVX(VarkaEmitOptions.AVX512_LEVEL))) {
      assert(VarkaExpressionCompiler.compile(Seq(out(MultiplyDTInterval(dt, Literal(2.5d)))),
        withLong, options).isPresent, s"level ${options.useAVX}")
    }
    val unknown = declineReason(MultiplyDTInterval(dt, Literal(2.5d)), withLong)
    assert(VarkaMatrixRuns.isUnknownLevelDecline(unknown), unknown)
    // The quotient converts to and from the long lane as the product does.
    assert(VarkaMatrixRuns.isUnknownLevelDecline(
      declineReason(DivideDTInterval(dt, Literal(2.5d)), withLong)))
    for (options <- Seq(VarkaMatrix.base.withUseAVX(2),
        VarkaMatrix.base.withUseAVX(VarkaEmitOptions.AVX512_LEVEL))) {
      assert(VarkaExpressionCompiler.compile(Seq(out(DivideDTInterval(dt, Literal(2.5d)))),
        withLong, options).isPresent, s"level ${options.useAVX}")
    }
  }

  test("a literal day shift fuses at the bound and declines one day past it") {
    assert(fuses(Year(DateAdd(d, Literal(shiftHi)))))
    assert(declineReason(Year(DateAdd(d, Literal(shiftHi + 1)))) ===
      s"day range [${VarkaChrono.CONTRACT_MIN_DAYS + shiftHi + 1}, " +
        s"${VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS + 1}] leaves the calendar lowering's range")
    assert(fuses(Year(DateSub(d, Literal(-shiftLo)))))
    assert(declineReason(Month(DateSub(d, Literal(-shiftLo + 1)))) ===
      s"day range [${VarkaChrono.NARROW_MIN_DAYS - 1}, " +
        s"${VarkaChrono.CONTRACT_MAX_DAYS + shiftLo - 1}] leaves the calendar lowering's range")
    // Every calendar arm checks: the same shift declines under each. A week truncation is a
    // next_day, which has no such bound; under a level read from a column it has the bound.
    val far = DateAdd(d, Literal(shiftHi + 1))
    Seq[Expression](Year(far), Month(far), DayOfMonth(far), Quarter(far), DayOfYear(far),
      LastDay(far), AddMonths(far, Literal(1)),
      DateAddYMInterval(far, Literal.create(1, YearMonthIntervalType())),
      TruncDate(far, Literal("YEAR")), TruncDate(far, Literal("QUARTER")),
      TruncDate(far, Literal("MONTH"))).foreach { e =>
      assert(!fuses(e), s"$e should decline")
    }
    val level = AttributeReference("level", StringType)()
    def fusesByLevel(date: Expression): Boolean = VarkaExpressionCompiler.compile(
      Seq(out(TruncDate(date, level))), childOutput :+ level).isPresent
    assert(fusesByLevel(DateAdd(d, Literal(shiftHi))))
    assert(!fusesByLevel(far))
    // The same literal that the removed runtime guard's differential used, and the exact
    // query VARKA-52.md names as fusing wrongly after VARKA-51.
    assert(!fuses(Year(DateAdd(d, Literal(20000000)))))
  }

  test("no calendar consumer, no bound - and the analysis composes") {
    // date_add alone produces whatever int addition produces, as Spark's DateAdd does.
    assert(fuses(DateAdd(d, Literal(shiftHi + 1))))
    assert(fuses(DateDiff(DateAdd(d, Literal(shiftHi + 1)), d2)))
    // Two literals each under the bound whose sum is over it. Both derive from the bound
    // rather than being written out: a pair of hand-picked constants would stop straddling the
    // bound silently when the ceiling moves, as VARKA-69 moved it by nine thousand years.
    val halfShift = shiftHi / 2 + 1
    assert(!fuses(Year(DateAdd(DateAdd(d, Literal(halfShift)), Literal(halfShift)))))
    assert(fuses(Year(DateAdd(DateSub(d, Literal(halfShift)), Literal(halfShift)))))
    // Long arithmetic: two Int.MaxValue offsets must not wrap back into range.
    assert(!fuses(Year(DateAdd(DateAdd(d, Literal(Int.MaxValue)), Literal(Int.MaxValue)))))
    // The identity cast and unix_date/date_from_unix_date unwrap to the child, so the
    // analysis sees through them.
    assert(!fuses(Year(Cast(DateAdd(d, Literal(shiftHi + 1)), DateType))))
    assert(!fuses(Year(DateFromUnixDate(UnixDate(DateAdd(d, Literal(shiftHi + 1)))))))
  }

  test("pass-through nodes take the hull of their date operands") {
    assert(fuses(Year(Greatest(Seq(DateAdd(d, Literal(5000000)), d)))))
    assert(!fuses(Year(Greatest(Seq(DateAdd(d, Literal(shiftHi + 1)), d)))))
    assert(!fuses(Year(Least(Seq(d, d2, DateSub(d, Literal(-shiftLo + 1)))))))
    assert(fuses(Year(If(LessThan(d, d2), DateAdd(d, Literal(shiftHi)), d))))
    assert(!fuses(Year(If(LessThan(d, d2), DateAdd(d, Literal(shiftHi + 1)), d))))
    assert(!fuses(Year(CaseWhen(Seq((LessThan(d, d2), d)),
      Some(DateAdd(d2, Literal(shiftHi + 1)))))))
    assert(!fuses(Year(Coalesce(Seq(d, DateAdd(d2, Literal(shiftHi + 1)))))))
    assert(fuses(Year(Coalesce(Seq(d, DateAdd(d2, Literal(shiftHi)))))))
    // A date literal is itself: in range when the parser wrote it, out of range when a test
    // builds one by hand - read back, not assumed.
    assert(fuses(Year(If(LessThan(d, d2), Literal(0, DateType), d))))
    assert(!fuses(Year(If(LessThan(d, d2),
      Literal(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS + 1, DateType), d))))
    assert(fuses(Year(If(LessThan(d, d2),
      Literal(VarkaChrono.NARROW_DECOMPOSE_MAX_DAYS, DateType), d))))
  }

  test("the date-typed calendar outputs carry their own bound") {
    // add_months's month count is bounded by VARKA-40's decline, and inside that bound the
    // analysis charges up to 31 days a month on top of the child's interval.
    assert(fuses(Year(AddMonths(d, Literal(VarkaChrono.MONTH_ARITH_MAX_MONTHS)))))
    assert(fuses(Year(AddMonths(DateAdd(d, Literal(shiftHi - 12 * 31)), Literal(12)))))
    assert(!fuses(Year(AddMonths(DateAdd(d, Literal(shiftHi - 12 * 31 + 1)), Literal(12)))))
    assert(!fuses(Year(AddMonths(DateAdd(d, Literal(shiftHi - 100)), Literal(12)))))
    // add_months by a negative count shifts the low end.
    assert(fuses(Year(AddMonths(DateSub(d, Literal(-shiftLo - 31)), Literal(-1)))))
    assert(!fuses(Year(AddMonths(DateSub(d, Literal(-shiftLo - 30)), Literal(-1)))))
    // last_day's output is up to 30 days past an input that itself passed the check.
    assert(fuses(Year(LastDay(DateAdd(d, Literal(shiftHi - 30))))))
    assert(!fuses(Year(LastDay(DateAdd(d, Literal(shiftHi - 29))))))
    // A trunc output (VARKA-35) is up to 365 days before its input, so it can only leave the
    // range at the bottom: the last shift that fuses is 365 short of date_sub's own.
    assert(fuses(Year(TruncDate(DateSub(d, Literal(-shiftLo - 365)), Literal("YEAR")))))
    assert(!fuses(Year(TruncDate(DateSub(d, Literal(-shiftLo - 364)), Literal("YEAR")))))
    // next_day shifts by 1 to 7.
    assert(fuses(Year(NextDay(DateAdd(d, Literal(shiftHi - 7)), Literal("MON")))))
    assert(!fuses(Year(NextDay(DateAdd(d, Literal(shiftHi - 6)), Literal("MON")))))
  }

  test("a column offset is admitted - the emitter guards that producer") {
    val compiled = VarkaExpressionCompiler.compile(Seq(out(Year(DateAdd(d, i)))), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IRYear(new AddDays(inBound(0),
        new ColumnRef(1)))))
    assert(fuses(Year(DateSub(DateAdd(d, Literal(shiftHi)), i))))
    assert(fuses(Year(Greatest(Seq(DateAdd(d, i), d2)))))
    // A column offset above an out-of-range literal shift is admitted too: the runtime guard
    // checks the producer's actual result lanes, so an intermediate the offset brings back
    // into range is fine and one it leaves outside is caught per batch. Only an unknown
    // producer under the column offset still declines.
    assert(fuses(Year(DateAdd(Greatest(Seq(DateAdd(d, Literal(shiftHi + 1)), d)), i))))
    val ts = AttributeReference("t", TimestampType)()
    assert(!fuses(Year(DateAdd(Cast(ts, DateType), i)), childOutput :+ ts))
  }

  test("trunc compiles to one node per date level with a DateType output, under every " +
      "spelling parseTruncLevel accepts") {
    for ((spelling, level) <- Seq("YEAR" -> TruncLevel.YEAR, "yyyy" -> TruncLevel.YEAR,
        "YY" -> TruncLevel.YEAR, "MONTH" -> TruncLevel.MONTH, "mon" -> TruncLevel.MONTH,
        "MM" -> TruncLevel.MONTH, "QUARTER" -> TruncLevel.QUARTER,
        "quarter" -> TruncLevel.QUARTER)) {
      val compiled = VarkaExpressionCompiler.compile(
        Seq(out(TruncDate(d, Literal(spelling)))), childOutput).get
      assert(compiled.outputs.asScala.toSeq === Seq(new IRTruncDate(inBound(0), level)),
          spelling)
      assert(compiled.outputTypes.asScala.toSeq === Seq(DateType), spelling)
      assert(compiled.literals.asScala.isEmpty,
          s"$spelling: the level is a field, not a slot")
    }
    // Two levels over one date are two nodes, so CSE cannot merge them and the shape hash
    // tells them apart - the reason the level is a record component.
    val two = VarkaExpressionCompiler.compile(
      Seq(out(TruncDate(d, Literal("YEAR"))), out(TruncDate(d, Literal("MONTH")))),
      childOutput).get
    assert(two.outputs.get(0) !== two.outputs.get(1))
  }

  test("trunc to WEEK is next_day over date_sub by seven, on the nodes already there") {
    // Spark defines truncDate(d, WEEK) as getNextDateForDayOfWeek(d - 7, MONDAY); VARKA-33's
    // next_day slot holds dayOfWeek - 1, and Monday is 4 in DateTimeUtils' numbering, so the
    // literal is 3. The shape is the assertion: if the rewrite is wrong, this is where it shows.
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(TruncDate(d, Literal("WEEK")))), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IRNextDay(new SubDays(inBound(0), new LiteralSlot(0)), new LiteralSlot(1))))
    assert(compiled.literals.asScala.toSeq === Seq(7, 3))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
  }

  test("declines a non-foldable, null, unrecognized or sub-day trunc format, each " +
      "with its own reason") {
    val fmt = AttributeReference("fmt", StringType)()
    def reason(format: Expression, output: Seq[Attribute] = childOutput): String = {
      val partial = VarkaExpressionCompiler.compilePartial(
        Seq(out(TruncDate(d, format)), out(DateAdd(d, Literal(1)))), output).get
      partial.declines.asScala(0).reason
    }
    // A stored string column fuses (VARKA-61, the dynamic node); an expression over one is what
    // "non-foldable" declines.
    assert(reason(Upper(fmt), childOutput :+ fmt) === "trunc with a non-foldable format")
    assert(reason(Literal.create(null, StringType)) === "trunc with a null format")
    // QTR is not a spelling parseTruncLevel accepts (the recipe said it was); the row engine
    // answers it with NULL, which no IR node can produce.
    assert(reason(Literal("QTR")) === "trunc with an unrecognized format")
    assert(reason(Literal("DAY")) === "trunc to a level below a day, which is null for a date")
    assert(reason(Literal("HOUR")) === "trunc to a level below a day, which is null for a date")
  }

  test("trunc with a format column compiles to the dynamic node over a derived " +
      "input, collated or not, beside the literal node") {
    // A stored string column is read through the TRUNC_LEVEL leaf per batch: the kernel input
    // is a ColumnRef like any other, inputOrdinals names the string column, and the note tells
    // the evaluator to fill it before the kernel. No ANSI kind: TruncDate has no error path.
    val compiled = VarkaExpressionCompiler.compile(Seq(out(TruncDate(d, dow))), withDow).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IRTruncDateDynamic(inBound(0),
        new ColumnRef(1))))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(0, 5))
    assert(compiled.literals.asScala.toSeq === Nil)
    assert(compiled.derivedInputs.asScala.toSeq === Seq(new VarkaDerivedInput(1, 5,
        VarkaDerivedKind.TRUNC_LEVEL)))
    val lcase = AttributeReference("lc", StringType("UTF8_LCASE"))()
    val collated = VarkaExpressionCompiler.compile(
      Seq(out(TruncDate(d, lcase))), childOutput :+ lcase).get
    assert(collated.derivedInputs.asScala.toSeq === Seq(new VarkaDerivedInput(1, 5,
        VarkaDerivedKind.TRUNC_LEVEL)))
    // Beside the literal node in one projection: the date column is shared, the literal
    // spelling stays VARKA-35's node, and one derived input serves both dynamic entries.
    val both = VarkaExpressionCompiler.compile(Seq(out(TruncDate(d, dow)),
      out(TruncDate(d, Literal("MONTH"))), out(TruncDate(d2, dow))), withDow).get
    assert(both.outputs.asScala.toSeq === Seq(
      new IRTruncDateDynamic(inBound(0), new ColumnRef(1)),
      new IRTruncDate(inBound(0), TruncLevel.MONTH),
      new IRTruncDateDynamic(inBound(2), new ColumnRef(1))))
    assert(both.inputOrdinals.asScala.toSeq === Seq(0, 5, 1))
    assert(both.derivedInputs.asScala.toSeq === Seq(new VarkaDerivedInput(1, 5,
        VarkaDerivedKind.TRUNC_LEVEL)))
  }

  test("a format that is an expression over the column declines with the trunc " +
      "reason, and the dynamic node composes under a calendar function") {
    def reason(format: Expression): String = {
      val partial = VarkaExpressionCompiler.compilePartial(
        Seq(out(TruncDate(d, format)), out(DateAdd(d, Literal(1)))), withDow).get
      partial.declines.asScala(0).reason
    }
    assert(reason(Upper(dow)) === "trunc with a non-foldable format")
    assert(reason(Concat(Seq(dow, Literal("")))) === "trunc with a non-foldable format")
    // The range analysis knows the node - at most 365 days back - so year(trunc(d, fmt)) fuses.
    val composed = VarkaExpressionCompiler.compile(Seq(out(Year(TruncDate(d, dow)))), withDow).get
    assert(composed.outputs.asScala.toSeq === Seq(
      new IRYear(new IRTruncDateDynamic(inBound(0), new ColumnRef(1)))))
  }

  test("year over a timestamp's cast to DATE fuses with a time zone and declines with none") {
    // GetDateField's input type is DateType, so year(timestamp) arrives as a Cast, to which the
    // analyzer gives the session time zone. A cast that no analyzer saw has none, and declines.
    val ts = AttributeReference("t", TimestampType)()
    val zoned = Year(Cast(ts, DateType, Some("America/Los_Angeles")))
    assert(VarkaExpressionCompiler.compile(Seq(out(zoned)), Seq(ts)).isPresent)
    assert(declineReason(Year(Cast(ts, DateType)), childOutput :+ ts) ===
      "a zone-aware expression with no time zone, which the analyzer sets")
  }

  test("unix_date/date_from_unix_date relabel rather than compiling to a node") {
    // unix_date's child is a date column, readable today: the relabel vanishes and the IR is
    // a bare ColumnRef, with the output type coming from the Catalyst expression (IntegerType)
    // rather than from anything the IR rendered.
    val unixDate = VarkaExpressionCompiler.compile(Seq(out(UnixDate(d))), childOutput).get
    assert(unixDate.outputs.asScala.toSeq === Seq(new ColumnRef(0)))
    assert(unixDate.outputTypes.asScala.toSeq === Seq(IntegerType))
    // date_from_unix_date's child is an integer column, which no general leaf can read, so
    // this declines through the ordinary non-date-column path exactly as any other read of
    // `i` would. VARKA-38 has since landed and does not change that: it opens IntegerType
    // columns through compileOffset only - deliberately not through compileNode, per that
    // method's own javadoc - so the offset of a date_add is readable and this is not.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(DateFromUnixDate(i))), childOutput).isEmpty)
    // The actual argument for the task: a relabelled entry must not demote the rest of the
    // projection to the row path, as a declining UnixDate would take `a` with it.
    val mixed = VarkaExpressionCompiler.compile(
      Seq(out(DateAdd(d, Literal(1))), out(UnixDate(d))), childOutput).get
    assert(mixed.outputs.asScala.toSeq === Seq(new AddDays(inBound(0), new LiteralSlot(0)),
      new ColumnRef(0)))
    assert(mixed.outputTypes.asScala.toSeq === Seq(DateType, IntegerType))
    // A relabel compiles to a bare ColumnRef, the same IR shape a bare column produces -
    // compileCoalesce and compileValidity both use that shape as their proxy for "this
    // operand is a bare column" (their own doc comments say so), and a relabel is safe
    // to guard exactly because it is a null-intolerant identity like the column it wraps.
    val c0 = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    val guarded = VarkaExpressionCompiler.compile(
      Seq(out(If(IsNotNull(UnixDate(d)), UnixDate(d), UnixDate(d2)))), childOutput).get
    assert(guarded.outputs.asScala.toSeq === Seq(new IfElse(new IRIsNotNull(c0), c0, c1)))
    assert(guarded.outputTypes.asScala.toSeq === Seq(IntegerType))
    val coalesced = VarkaExpressionCompiler.compile(
      Seq(out(Coalesce(Seq(UnixDate(d), UnixDate(d2))))), childOutput).get
    assert(coalesced.outputs.asScala.toSeq === Seq(new IfElse(new IRIsNotNull(c0), c0, c1)))
    assert(coalesced.outputTypes.asScala.toSeq === Seq(IntegerType))
  }

  test("date_add/date_sub with an IntegerType column offset compile to a checked " +
      "two-column sum, and a foldable offset still compiles to a LiteralSlot") {
    val addCompiled = VarkaExpressionCompiler.compile(Seq(out(DateAdd(d, i))), childOutput).get
    assert(addCompiled.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(0),
        new ColumnRef(1))))
    assert(addCompiled.inputOrdinals.asScala.toSeq === Seq(0, 2))
    assert(addCompiled.outputTypes.asScala.toSeq === Seq(DateType))
    val subCompiled = VarkaExpressionCompiler.compile(Seq(out(DateSub(d, i))), childOutput).get
    assert(subCompiled.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.SUB, Overflow.FAIL, new ColumnRef(0),
        new ColumnRef(1))))
    // A foldable offset is a plain shift: the bound on the date column proves it in range.
    val literalCompiled =
      VarkaExpressionCompiler.compile(Seq(out(DateAdd(d, Literal(3)))), childOutput).get
    assert(literalCompiled.outputs.asScala.toSeq === Seq(new AddDays(inBound(0),
        new LiteralSlot(0))))
  }

  test("reads a ShortType or ByteType offset column widened, and declines an interval column") {
    // DateAdd.inputTypes accepts ShortType/ByteType with no cast, so a short or byte column
    // arrives as a bare BoundReference. Its Arrow vector is 2 or 1 bytes wide, which an int32
    // lane load would read as garbage, so the offset is the column on its own narrow lane under
    // a widening to the int lane (VARKA-329), and nothing else is admitted at that position.
    for ((offset, lane) <- Seq((sh, LaneType.SHORT), (by, LaneType.BYTE))) {
      val compiled = VarkaExpressionCompiler.compile(
        Seq(out(DateAdd(d, offset))), childOutput).get
      assert(compiled.outputs.asScala.toSeq === Seq(
        new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(0),
        new WidenLane(new ColumnRef(1, lane), LaneType.INT))))
    }
  }

  test("with two independently unfusable operands, the child's reason is reported") {
    // date_add compiles its date child before its offset (VarkaExpressionCompiler's own
    // reading-order rule, the same one CaseWhen documents), so when BOTH operands are
    // unfusable, DeclineSink's "first note wins" rule surfaces the child's reason here, not
    // the offset's - pinning that as intentional rather than an accident of evaluation order.
    val s = AttributeReference("s", StringType)()
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(DateAdd(Cast(s, DateType), sh)), out(DateAdd(d, Literal(1)))),
      s +: childOutput).get
    assert(partial.declines.asScala(0).reason === "unsupported expression")
  }

  test("a boolean column chooses between long values: the leaf takes the values' lane") {
    val flag = AttributeReference("flag", org.apache.spark.sql.types.BooleanType)()
    val l = AttributeReference("l", LongType)()
    val l2 = AttributeReference("l2", LongType)()
    val output = Seq(flag, l, l2)
    // The condition has no operand to take a lane from, and the values are on the long lane.
    assert(ir(If(flag, l, l2), output) === "(if bool:0:long col:1:long col:2:long)")
    assert(ir(CaseWhen(Seq((flag, l)), Some(l2)), output) ===
      "(if bool:0:long col:1:long col:2:long)")
    // Two branches, the second condition a comparison on the long lane already.
    assert(fuses(CaseWhen(Seq((flag, l), (LessThan(l, l2), l2)), Some(l)), output))
    // Long values under an int condition lift it as well; int values under a long condition do
    // not come down.
    assert(fuses(If(LessThan(i, Literal(5)), l, l2), Seq(i, l, l2)))
    assert(!fuses(If(LessThan(l, l2), d, d2), Seq(l, l2, d, d2)))
  }

  test("fuses null-safe equality over value operands, composes it over a predicate and a " +
      "boolean literal, takes two predicates as a node, declines the rest and a bare boolean " +
      "output") {
    def ifThen(cond: Expression): Option[CompiledVarkaProjection] =
      VarkaExpressionCompiler.compile(
        Seq(out(If(cond, d2, DateAdd(d, Literal(1))))), childOutput).toScala
    val c0 = inBound(0)
    val c1 = new ColumnRef(1)
    // Over values it is its own node, total in the emitter.
    val values = ifThen(EqualNullSafe(d, d2)).get
    assert(values.outputs.asScala.head.asInstanceOf[IfElse].cond() ===
      new IRNullSafeEqual(c0, c1))
    // `p IS TRUE` is `p <=> true`: p AND p IS NOT NULL. `p IS FALSE` is the same over NOT p.
    val lt = new Compare(CompareOp.LT, c0, c1)
    val isTrue = ifThen(EqualNullSafe(LessThan(d, d2), Literal(true))).get
    assert(isTrue.outputs.asScala.head.asInstanceOf[IfElse].cond() ===
      new IRAnd(lt, new IRIsNotNull(lt)))
    val notLt = new IRNot(lt)
    val isFalse = ifThen(EqualNullSafe(Literal(false), LessThan(d, d2))).get
    assert(isFalse.outputs.asScala.head.asInstanceOf[IfElse].cond() ===
      new IRAnd(notLt, new IRIsNotNull(notLt)))
    // A null literal operand (Spark's NullPropagation rewrites it to IS NULL before Varka) and
    // two predicates compared with each other wait for their own forms.
    assert(ifThen(EqualNullSafe(d, Literal(null, DateType))).isEmpty)
    // Two predicates compared with each other are the boolean null-safe equality (VARKA-331),
    // and a boolean column is a condition leaf, on its own kernel input.
    val gt = new Compare(CompareOp.GT, c0, c1)
    assert(ifThen(EqualNullSafe(LessThan(d, d2), GreaterThan(d, d2))).get
      .outputs.asScala.head.asInstanceOf[IfElse].cond() ===
      new VarkaCondNodes.BoolNullSafeEq(lt, gt))
    val flag = AttributeReference("flag", org.apache.spark.sql.types.BooleanType)()
    val flagged = VarkaExpressionCompiler.compile(
      Seq(out(If(flag, d2, DateAdd(d, Literal(1))))), childOutput :+ flag).get
    assert(flagged.outputs.asScala.head.asInstanceOf[IfElse].cond() ===
      new VarkaCondNodes.BoolColumn(0))
    // Each decline names its reason, the first note a declined entry carries.
    def reason(cond: Expression): String = {
      // A second output that fuses, so that the declined one is reported beside a plan.
      val partial = VarkaExpressionCompiler.compilePartial(
        Seq(out(If(cond, d2, DateAdd(d, Literal(1)))), out(DateAdd(d, Literal(1)))),
        childOutput).get
      partial.declines.asScala(0).reason
    }
    assert(reason(EqualNullSafe(d, Literal(null, DateType))) ===
      "null-safe equality with a null literal")
    // Types outside the lane set wait on their own rows (strings); a floating one is crossed to
    // the values' lane (`VARKA-343.md` 2.2.1).
    val s = AttributeReference("s", StringType)()
    val x = AttributeReference("x", DoubleType)()
    for (operand <- Seq[Expression](s, x)) {
      val partial = VarkaExpressionCompiler.compilePartial(
        Seq(out(If(EqualNullSafe(operand, operand), d2, DateAdd(d, Literal(1)))),
          out(DateAdd(d, Literal(1)))),
        childOutput ++ Seq(s, x)).get
      assert(partial.declines.asScala.contains(0) === (operand eq s), operand.dataType.toString)
    }
    // A narrow column's null-safe equality is a kernel over the int lane with its operands
    // widened, the shared pieces of VARKA-329 admitting it; its coverage rows are row 336's.
    val narrowEq = VarkaExpressionCompiler.compile(
      Seq(out(If(EqualNullSafe(sh, sh), d2, DateAdd(d, Literal(1))))), childOutput).get
    val shortCol = new ColumnRef(0, LaneType.SHORT)
    assert(narrowEq.outputs.asScala.head.asInstanceOf[IfElse].cond() ===
      new IRNullSafeEqual(
        new WidenLane(shortCol, LaneType.INT), new WidenLane(shortCol, LaneType.INT)))
    // A comparison as a projection output is a BOOLEAN column, written as a boolean output over
    // the condition (VARKA-27).
    assert(VarkaExpressionCompiler.compile(
      Seq(out(LessThan(d, d2))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new BoolOutput(new Compare(CompareOp.LT, new ColumnRef(0), new ColumnRef(1)))))
    assert(VarkaExpressionCompiler.compile(
      Seq(out(EqualNullSafe(d, d2))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new BoolOutput(new IRNullSafeEqual(new ColumnRef(0), new ColumnRef(1)))))
  }

  test("IN dedups and sorts date literals into a balanced OR of EQ") {
    val expr = If(
      In(d, Seq(Literal(20, DateType), Literal(5, DateType), Literal(20, DateType),
        Literal(11, DateType))),
      d, d2)
    val compiled = VarkaExpressionCompiler.compile(Seq(out(expr)), childOutput).get
    val c0 = new ColumnRef(0)
    def eq(slot: Int): Compare = new Compare(CompareOp.EQ, c0, new LiteralSlot(slot))
    // Slots in sorted-day order (5, 11, 20), the duplicate collapsed; the fold is balanced
    // pairwise, so three leaves become Or(Or(e0, e1), e2) - the shape the cap arithmetic
    // and the shape hash both depend on.
    assert(compiled.literals.asScala.toSeq === Seq(5, 11, 20))
    assert(compiled.outputs.asScala.toSeq === Seq(new IfElse(
      new IROr(new IROr(eq(0), eq(1)), eq(2)), c0, new ColumnRef(1))))
    // InSet hands the same values over as an unordered set and must compile identically.
    val viaInSet = VarkaExpressionCompiler.compile(
      Seq(out(If(InSet(d, Set[Any](20, 5, 11)), d, d2))), childOutput).get
    assert(viaInSet.outputs.asScala.toSeq === compiled.outputs.asScala.toSeq)
    assert(viaInSet.literals.asScala.toSeq === compiled.literals.asScala.toSeq)
    // And at the cap size - the shape that actually arrives as InSet past the optimizer's
    // threshold of 10 - the full sorted slot sequence is pinned: sixteen elements handed
    // over in descending order must register ascending, or the shape hash drifts run to run.
    val days16 = (1 to 16).map(_ * 7)
    val atCap = VarkaExpressionCompiler.compile(
      Seq(out(If(InSet(d, Set[Any](days16.reverse: _*)), d, d2))), childOutput).get
    assert(atCap.literals.asScala.toSeq === days16)
  }

  test("the IN cap - 16 literals fuse, 17 decline with the recorded reason") {
    def inIf(n: Int): NamedExpression =
      out(If(In(d, (1 to n).map(k => Literal(k * 3, DateType))), d, d2))
    assert(VarkaExpressionCompiler.compile(Seq(inIf(16)), childOutput).isPresent)
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(inIf(17), out(DateAdd(d, Literal(1)))), childOutput).get
    assert(partial.specs.asScala.toSeq === Seq(VarkaOutputSpec.RESIDUAL, new FusedOutput(0)))
    assert(partial.declines.asScala(0).reason === "IN list longer than the fused cap of 16")
    // A null element can never match by SQL's IN semantics but makes the no-match result
    // unknown; it stays declined rather than modeled.
    val withNull = out(If(In(d, Seq(Literal(1, DateType), Literal(null, DateType))), d, d2))
    val p2 = VarkaExpressionCompiler.compilePartial(
      Seq(withNull, out(DateAdd(d, Literal(1)))), childOutput).get
    assert(p2.declines.asScala(0).reason === "IN list has a null or non-literal element")
    // The elements are read in order and the reading stops at the one that passes the cap, so a
    // non-literal element after it is never read and the cap is the reason.
    val pastCap = If(In(d, (1 to 17).map(k => Literal(k * 3, DateType)) :+ DateAdd(d, Literal(1))),
      d, d2)
    assert(declineReason(pastCap) === "IN list longer than the fused cap of 16")
  }

  // The columns of the IN order test below beside the suite's own: one of each type an IN reads.
  private val inYm = AttributeReference("inYm", YearMonthIntervalType())()
  private val inFloat = AttributeReference("inFloat", FloatType)()
  private val inDouble = AttributeReference("inDouble", DoubleType)()
  private val inNtz = AttributeReference("inNtz", TimestampNTZType)()
  private val inLtz = AttributeReference("inLtz", TimestampType)()
  private val inLong = AttributeReference("inLong", LongType)()
  private val inTime = AttributeReference("inTime", TimeType(6))()
  private val inDt = AttributeReference("inDt", DayTimeIntervalType())()
  private val inOutput: Seq[Attribute] =
    childOutput ++ Seq(inYm, inFloat, inDouble, inNtz, inLtz, inLong, inTime, inDt)

  /**
   * The values of an IN per column, for the order test: each list holds values in no order, and
   * the floating ones hold both zeros and two NaN payloads, four bit patterns that Spark's IN
   * reads as two values.
   */
  private def inCases: Seq[(Attribute, Seq[Any])] = Seq(
    d -> Seq(20, 5, -3),
    inYm -> Seq(14, -3, 0),
    by -> Seq(3.toByte, (-1).toByte, 100.toByte),
    sh -> Seq(300.toShort, (-7).toShort, 0.toShort),
    inFloat -> Seq(1.5f, 0.0f, -0.0f, Float.NaN, java.lang.Float.intBitsToFloat(0x7fc00001),
      -2.5f),
    inDouble -> Seq(1.5, 0.0, -0.0, Double.NaN,
      java.lang.Double.longBitsToDouble(0x7ff8000000000001L), -2.5),
    inNtz -> Seq(5000000000L, -1L, 42L),
    inLtz -> Seq(1615716000000000L, -1L, 253402300799999999L),
    i -> Seq(12, 3, Int.MinValue),
    inLong -> Seq(5000000000L, Long.MinValue, 0L),
    inTime -> Seq(43200000000000L, 0L, 21600000000000L),
    inDt -> Seq(86400000000L, -1L, 172800000000L))

  test("zeroifnull over a FLOAT column declines: the int zero widens it to DOUBLE, and " +
      "nullifzero's widened compare is unwrapped by the optimizer") {
    // Type coercion compares or coalesces a float with the int 0 in DOUBLE. In nullifzero the
    // widening sits under a comparison with a literal, which the optimizer's
    // UnwrapCastInBinaryComparison moves to the literal side, exactly since FLOAT to DOUBLE is
    // injective and keeps Spark's order: the condition is f = 0.0F on the value's own lane. The
    // analyzed tree before that rule mixes the two floating lanes; a session never hands it on.
    val zero = Cast(Literal(0), DoubleType)
    val nullifzero = If(EqualTo(Cast(inFloat, DoubleType), zero),
      Literal(null, FloatType), inFloat)
    assert(declineReason(nullifzero, inOutput).contains("mixes the DOUBLE and FLOAT lanes"))
    val unwrapped = UnwrapCastInBinaryComparison(ConstantFolding(
      Project(Seq(Alias(nullifzero, "c")()), LocalRelation(inOutput)))) match {
      case Project(Seq(a: Alias), _) => a.child
      case other => fail(s"not a projection: $other")
    }
    assert(unwrapped === If(EqualTo(inFloat, Literal(0.0f)), Literal(null, FloatType), inFloat))
    assert(VarkaExpressionCompiler.compile(Seq(out(unwrapped)), inOutput).isPresent)
    // zeroifnull's widening is a coalesce operand, which no rule strips: the operand before the
    // last is a conversion, not a bare column, so its null test would be a FLOAT condition in a
    // DOUBLE choice, a crossing of one kind the floating conversions leave out (VARKA-578.md 4).
    val zeroifnull = Coalesce(Seq(Cast(inFloat, DoubleType), zero))
    assert(declineReason(zeroifnull, inOutput) ===
      "coalesce operand before the last is not a bare column")
    val onDouble = If(EqualTo(inDouble, zero), Literal(null, DoubleType), inDouble)
    assert(VarkaExpressionCompiler.compile(Seq(out(onDouble)), inOutput).isPresent)
  }

  test("IN keeps each value once in ascending bit order, whatever order its list or set has") {
    // A value's lane bits, sign-extended: what orders the literal tables. A floating value is
    // kept as Spark's IN tells values apart, both zeros as 0.0 and every NaN as one, whose
    // element is the test `x <= Infinity` negated and so slots the infinity, the greatest
    // pattern below the NaNs (VarkaConditionCompiler.constantCompare).
    def bits(v: Any): Long = v match {
      case f: Float if f.isNaN => java.lang.Float.floatToRawIntBits(Float.PositiveInfinity).toLong
      case f: Float if f == 0.0f => 0L
      case f: Float => java.lang.Float.floatToRawIntBits(f).toLong
      case x: Double if x.isNaN => java.lang.Double.doubleToRawLongBits(Double.PositiveInfinity)
      case x: Double if x == 0.0 => 0L
      case x: Double => java.lang.Double.doubleToRawLongBits(x)
      case b: Byte => b.toLong
      case s: Short => s.toLong
      case i: Int => i.toLong
      case l: Long => l
    }
    def shape(condition: Expression): (String, Seq[Int], Seq[Long]) = {
      val compiled = VarkaExpressionCompiler.compilePredicate(condition, inOutput,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).toScala
      assert(compiled.exists(_.specs.asScala.forall(_.fused)), s"$condition did not fuse")
      val fused = compiled.get.fused
      (VarkaVectorIR.canonical(fused.outputs.asScala.head),
        fused.literals.asScala.map(_.intValue).toSeq,
        fused.longLiterals.asScala.map(_.longValue).toSeq)
    }
    for ((column, values) <- inCases) {
      def in(vs: Seq[Any]): Expression = In(column, vs.map(v => Literal(v, column.dataType)))
      val first = shape(in(values))
      // The reversed list with its first value again is the same kernel.
      assert(shape(in(values.reverse :+ values.head)) === first, column.dataType)
      // The literals take their table's slots in ascending order of their bits, each once.
      val sorted = values.map(bits).distinct.sorted
      val longTable = Seq(DoubleType, TimestampNTZType, TimestampType, LongType,
        TimeType(6), DayTimeIntervalType()).contains(column.dataType)
      assert((first._2, first._3) === (if (longTable) (Nil, sorted)
        else (sorted.map(_.toInt), Nil)), column.dataType)
      // An InSet is an IN over its set's values: Scala's set keeps one of two equal zeros, and
      // either way it is the IN of the whole list, whatever order the set iterates in.
      val set = values.toSet
      assert(shape(InSet(column, set)) === first, column.dataType)
    }
  }

  test("a floating IN keeps the values Spark's IN tells apart: one zero, one NaN") {
    // Spark's answers, which the merged literals must keep: In compares through
    // SQLOrderingUtil's order, InSet through its set and its NaN test, and both find -0.0 equal
    // to 0.0 and a NaN of one payload equal to a NaN of another.
    val payloadNaN = java.lang.Double.longBitsToDouble(0x7ff8000000000001L)
    for (in <- Seq(
        (v: Double, vs: Seq[Double]) => In(Literal(v), vs.map(Literal(_))).eval(),
        (v: Double, vs: Seq[Double]) => InSet(Literal(v), vs.toSet[Any]).eval())) {
      assert(in(-0.0, Seq(0.0)) === true)
      assert(in(0.0, Seq(-0.0)) === true)
      assert(in(Double.NaN, Seq(payloadNaN)) === true)
      assert(in(payloadNaN, Seq(Double.NaN)) === true)
      assert(in(1.0, Seq(0.0, Double.NaN)) === false)
    }
    // So the four patterns are two literals, and they count as two against the cap: with
    // fourteen other values beside them, eighteen elements are sixteen literals, and fuse.
    val values = (1 to 14).map(_.toDouble) ++ Seq(0.0, -0.0, Double.NaN, payloadNaN)
    val compiled = VarkaExpressionCompiler.compilePredicate(
      In(inDouble, values.map(Literal(_))), inOutput, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).toScala
    assert(compiled.exists(_.specs.asScala.forall(_.fused)))
    assert(compiled.get.fused.longLiterals.asScala.map(_.longValue).toSeq ===
      ((1 to 14).map(v => java.lang.Double.doubleToRawLongBits(v.toDouble)) ++
        Seq(0L, java.lang.Double.doubleToRawLongBits(Double.PositiveInfinity))).sorted)
  }

  test("a floating compare against a literal takes its literal-specialised form") {
    // Against a literal that is not NaN, Spark's order is the bare IEEE compare or its
    // negation; against NaN, `x <= Infinity` or its negation; `x <= NaN` and `x > NaN`, the same
    // on every valid row, keep the general form. A literal on the left is the swapped compare.
    import CompareOp._
    for ((column, lit) <- Seq[(Attribute, Double => Expression)](
        (inDouble, v => Literal(v)), (inFloat, v => Literal(v.toFloat)))) {
      val lane = if (column eq inDouble) LaneType.DOUBLE else LaneType.FLOAT
      val x = new ColumnRef(0, lane)
      val c = new LiteralSlot(0, lane)
      def cond(e: Expression): VarkaVectorIR.Cond = {
        val compiled = VarkaExpressionCompiler.compilePredicate(e, inOutput,
          VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).toScala
        assert(compiled.exists(_.specs.asScala.forall(_.fused)), s"$e did not fuse")
        compiled.get.fused.outputs.asScala.head.asInstanceOf[VarkaVectorIR.Cond]
      }
      def not(n: VarkaVectorIR.Cond): VarkaVectorIR.Cond = new IRNot(n)
      val one = lit(1.5)
      val nan = lit(Double.NaN)
      for ((e, want) <- Seq[(Expression, VarkaVectorIR.Cond)](
          EqualTo(column, one) -> new Compare(IEEE_EQ, x, c),
          LessThan(column, one) -> new Compare(IEEE_LT, x, c),
          LessThanOrEqual(column, one) -> new Compare(IEEE_LE, x, c),
          GreaterThan(column, one) -> not(new Compare(IEEE_LE, x, c)),
          GreaterThanOrEqual(column, one) -> not(new Compare(IEEE_LT, x, c)),
          LessThan(one, column) -> not(new Compare(IEEE_LE, x, c)),
          GreaterThanOrEqual(one, column) -> new Compare(IEEE_LE, x, c),
          EqualTo(column, nan) -> not(new Compare(IEEE_LE, x, c)),
          GreaterThanOrEqual(column, nan) -> not(new Compare(IEEE_LE, x, c)),
          LessThan(column, nan) -> new Compare(IEEE_LE, x, c),
          LessThanOrEqual(column, nan) -> new Compare(LE, x, c),
          GreaterThan(column, nan) -> new Compare(GT, x, c))) {
        assert(cond(e) === want, s"$e")
      }
      // The NaN forms slot the infinity in the NaN's place; the general ones the NaN itself.
      val infBits = if (column eq inDouble) {
        java.lang.Double.doubleToRawLongBits(Double.PositiveInfinity)
      } else {
        java.lang.Float.floatToRawIntBits(Float.PositiveInfinity).toLong
      }
      val compiled = VarkaExpressionCompiler.compilePredicate(EqualTo(column, nan), inOutput,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).toScala.get.fused
      val slotted = compiled.longLiterals.asScala.map(_.longValue).toSeq ++
        compiled.literals.asScala.map(_.intValue.toLong).toSeq
      assert(slotted === Seq(infBits), column.dataType)
    }
  }

  test("a floating compare against a literal of another type declines rather than specialise") {
    // Only a hand-built tree compares a floating column with a literal of another type; the
    // literal's bits are no value at the column's lane (an int 5 read as a double is a
    // denormal), so the compare keeps the lane check that declines a mix of two lanes.
    def mixes(a: String, b: String): String =
      s"one kernel holds one lane, and this mixes the $a and $b lanes"
    for ((e, reason) <- Seq[(Expression, String)](
        GreaterThan(inDouble, Literal(5)) -> mixes("DOUBLE", "INT"),
        GreaterThan(inDouble, Literal(5.0f)) -> mixes("DOUBLE", "FLOAT"),
        GreaterThan(inFloat, Literal(5.0)) -> mixes("FLOAT", "DOUBLE"),
        GreaterThan(Literal(5), inDouble) -> mixes("INT", "DOUBLE"),
        GreaterThan(Literal(5.0f), inDouble) -> mixes("DOUBLE", "FLOAT"),
        GreaterThan(Literal(5.0), inFloat) -> mixes("FLOAT", "DOUBLE"))) {
      assert(declineReason(If(e, d, d2), inOutput) === reason, s"$e")
    }
  }

  test("an empty IN list declines with its own reason") {
    assert(declineReason(If(In(d, Nil), d, d2)) === "IN list is empty")
    assert(declineReason(If(InSet(d, Set.empty[Any]), d, d2)) === "IN list is empty")
  }

  test("an IN value compiled off its type's lane declines rather than slot its literals there") {
    // A value whose type says INT but which compiles onto the byte lane: slotted at the byte
    // lane, the literal 300 would be 44 and match a byte 44. The guard declines it instead.
    val intOnByteLane = If(
      In(Relabeled(by, IntegerType), Seq(Literal(300), Literal(1))), d, d2)
    assert(declineReason(intOnByteLane) === "an IN value off its type's lane")
    // A floating type over an int-lane value: its bits compared as ints are not its equality.
    val floatOnIntLane = If(In(Relabeled(d, FloatType), Seq(Literal(1.5f))), d, d2)
    assert(declineReason(floatOnIntLane) ===
      "one kernel holds one lane, and this mixes the INT and FLOAT lanes")
  }

  test("coalesce lowers onto the validity condition; guarded operands are columns") {
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(Coalesce(Seq(d, d2, Literal(7, DateType))))), childOutput).get
    val c0 = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    assert(compiled.outputs.asScala.toSeq === Seq(new IfElse(new IRIsNotNull(c0), c0,
      new IfElse(new IRIsNotNull(c1), c1, new LiteralSlot(0)))))
    // A computed operand before the last cannot be guarded - its validity word is not live
    // before value emission - and declines with its own reason.
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(Coalesce(Seq(DateAdd(d, Literal(1)), d2))), out(DateAdd(d, Literal(1)))),
      childOutput).get
    assert(partial.declines.asScala(0).reason ===
      "coalesce operand before the last is not a bare column")
  }

  test("a missing ELSE and a NULL branch are the null leaf of the result's lane, and an int " +
      "choice takes int branches (VARKA-333)") {
    val lt = LessThan(d, d2)
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(CaseWhen(Seq((lt, d)), None)), out(If(lt, i, Literal(null, IntegerType))),
        out(Greatest(Seq(i, Literal(7))))), childOutput).get
    val (c0, c1, c2) = (new ColumnRef(0), new ColumnRef(1), new ColumnRef(2))
    val cmp = new Compare(CompareOp.LT, c0, c1)
    val nullInt = new VarkaLeafNodes.NullValue(LaneType.INT)
    assert(compiled.outputs.asScala.toSeq === Seq(new IfElse(cmp, c0, nullInt),
      new IfElse(cmp, c2, nullInt), new IRGreatest(c2, new LiteralSlot(0))))
    // A NULL operand of greatest or least is the null leaf too, which the pick skips as it skips
    // any null operand; three operands fold from the left.
    val picks = VarkaExpressionCompiler.compile(
      Seq(out(Greatest(Seq(i, Literal(null, IntegerType)))),
        out(Least(Seq(Literal(null, DateType), d, Literal(null, DateType))))), childOutput).get
    val (p0, p1) = (new ColumnRef(0), new ColumnRef(1))
    assert(picks.outputs.asScala.toSeq === Seq(new IRGreatest(p0, nullInt),
      new IRLeast(new IRLeast(nullInt, p1), nullInt)))
    // A decimal choice past 18 digits fuses as a compared value, its missing ELSE a null in
    // each word (VARKA-359); its null test fuses to the choice's validity, the branch's
    // constant always valid and the missing ELSE never (VARKA-578). An int is still no date: a
    // date choice over a cast of an int column declines rather than reading it.
    val wideCase = CaseWhen(Seq((lt, Literal.create(Decimal(1), DecimalType(20, 6)))), None)
    val wideZero = Literal.create(Decimal(0), DecimalType(20, 6))
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(GreaterThan(wideCase, wideZero)), out(If(lt, Cast(i, DateType), d)),
        out(DateAdd(d, Literal(1))), out(IsNull(wideCase))), childOutput).get
    assert(!partial.declines.containsKey(0))
    assert(!partial.declines.containsKey(3))
    val wideNull = VarkaExpressionCompiler.compile(Seq(out(IsNull(wideCase))), childOutput).get
    val wideLt = new Compare(CompareOp.LT, new WidenLane(c0), new WidenLane(c1))
    def truth(t: VarkaVectorIR.Truth): VarkaVectorIR.Cond =
      new VarkaCondNodes.CondConst(t, LaneType.LONG)
    assert(wideNull.outputs.asScala.toSeq === Seq(new BoolOutput(new IRNot(
      new VarkaCondNodes.CondIf(wideLt, truth(VarkaVectorIR.Truth.TRUE),
        truth(VarkaVectorIR.Truth.FALSE))))))
    // The narrow lanes have their own null (VARKA-329): a byte CASE WHEN with no ELSE is a
    // choice with the byte lane's null, stored at the byte's width.
    val narrowNull = VarkaExpressionCompiler.compile(
      Seq(out(CaseWhen(Seq((lt, by)), None))), childOutput).get
    assert(narrowNull.outputs.asScala.head.laneType === LaneType.BYTE)
    assert(partial.declines.asScala(1) != null)
    // A branch that is not an int is named by the choice's SQL keyword and its position. The
    // analyzer's coercion never leaves one under an int choice, and Catalyst refuses the mixed
    // types when asked for the choice's type, so each choice here states its type itself. Its
    // children are bound already, so that binding, which copies a node whose children it
    // rewrites, keeps the choice as built.
    val (bd, bd2, bi) = (BoundReference(0, DateType, nullable = true),
      BoundReference(1, DateType, nullable = true), BoundReference(2, IntegerType, nullable = true))
    val blt = LessThan(bd, bd2)
    val notInt = VarkaExpressionCompiler.compilePartial(
      Seq(
        out(new If(blt, bi, bd) { override def dataType: DataType = IntegerType }),
        out(new CaseWhen(Seq((blt, bi)), Some(bd)) {
          override def dataType: DataType = IntegerType }),
        out(new Coalesce(Seq(bi, bd)) { override def dataType: DataType = IntegerType }),
        out(new Greatest(Seq(bi, bd)) { override def dataType: DataType = IntegerType }),
        out(new Least(Seq(bd, bi)) { override def dataType: DataType = IntegerType }),
        out(DateAdd(d, Literal(1)))), childOutput).get
    assert(notInt.declines.asScala.toSeq.sortBy(_._1.intValue).map(_._2.reason) === Seq(
      "a branch of an int IF is not an int column or literal",
      "a branch of an int CASE is not an int column or literal",
      "an operand of an int COALESCE is not an int column or literal",
      "an operand of an int GREATEST is not an int column or literal",
      "an operand of an int LEAST is not an int column or literal"))
  }

  test("IS [NOT] NULL compile; nvl and nvl2 arrive through their replacements") {
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(If(IsNotNull(d), d, d2)), out(If(IsNull(d), d2, d))), childOutput).get
    val c0 = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IfElse(new IRIsNotNull(c0), c0, c1),
      new IfElse(new IRNot(new IRIsNotNull(c0)), c1, c0)))
    // Hand-built RuntimeReplaceables compile through their replacement - the same trees a
    // real query hands over after the optimizer's ReplaceExpressions.
    val viaNvl = VarkaExpressionCompiler.compile(Seq(out(new Nvl(d, d2))), childOutput).get
    assert(viaNvl.outputs.asScala.toSeq === Seq(new IfElse(new IRIsNotNull(c0), c0, c1)))
    val viaNvl2 = VarkaExpressionCompiler.compile(
      Seq(out(new Nvl2(d, d2, DateAdd(d2, Literal(1))))), childOutput).get
    assert(viaNvl2.outputs.asScala.toSeq === Seq(new IfElse(new IRIsNotNull(c0), inBound(1),
      new AddDays(inBound(1), new LiteralSlot(0)))))
    // A validity predicate over a computed operand declines: the emitter reads the child's
    // per-input validity word, which only a column has before value emission.
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(If(IsNotNull(DateAdd(d, Literal(1))), d, d2)), out(DateAdd(d, Literal(1)))),
      childOutput).get
    assert(partial.declines.asScala(0).reason === "validity predicate over a non-column operand")
  }

  test("the identity date cast unwraps; a string-column cast still declines") {
    val compiled = VarkaExpressionCompiler.compile(
      Seq(out(Cast(DateAdd(d, Literal(3)), DateType))), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(new AddDays(inBound(0),
        new LiteralSlot(0))))
    // A string column cast is a per-row parse with no string lane.
    val s = AttributeReference("s", StringType)()
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(Cast(s, DateType)), out(DateAdd(d, Literal(1)))), s +: childOutput).get
    assert(partial.declines.asScala(0).reason === "unsupported expression")
  }

  test("a BIGINT chain past 16 levels fuses to 64 by default where the long vector is 256 " +
      "bits or wider, and stops at 16 at 128 bits (VARKA-697)") {
    // VarkaChainDepthBenchmark's BIGINT chain, the shape the readings are of (VARKA-620.md 9):
    // a checked add, a wrapping multiply by a literal, a shift, and a subtraction of a choice
    // over a comparison, three levels. It is a tree of the long lane alone, whose default cap
    // follows the long vector's width. The lane count is pinned, so the verdicts are the same on
    // any host: four and eight long lanes are 256 and 512 bits, two are 128. The matrix's
    // options, with what the cap's rule reads pinned: the cap to auto, the lane count baked,
    // and no driver's width in place of it. CSE is pinned on as well: the choice reads the chain
    // below it twice, and with sharing off the 64-level chain's dense loop is about 10.5 KB, over
    // the 8000 HotSpot compiles, so it declines on the method budget, which is not the depth cap.
    import org.apache.spark.sql.catalyst.expressions.ShiftRight
    val x = AttributeReference("x", LongType)()
    val y = AttributeReference("y", LongType)()
    val steps: Seq[(Int, Expression => Expression)] = Seq(
      1 -> (e => Add(e, y, EvalMode.ANSI)),
      1 -> (e => Multiply(e, Literal(3L), EvalMode.LEGACY)),
      1 -> (e => ShiftRight(e, Literal(2))),
      3 -> (e => Subtract(e, If(GreaterThan(e, y), y, Literal(0L)), EvalMode.ANSI)))
    def chain(depth: Int): Expression = {
      var e: Expression = x
      var levels = 0
      var k = 0
      while (levels < depth) {
        // The choice only where its three levels fit; the one-level steps fill the rest.
        val (height, step) = steps(k % steps.size)
        if (levels + height <= depth) {
          e = step(e)
          levels += height
        }
        k += 1
      }
      e
    }
    def partialOf(depth: Int, options: VarkaEmitOptions): PartialVarkaProjection =
      VarkaExpressionCompiler.compilePartial(
        Seq(out(chain(depth)), out(Add(x, y, EvalMode.LEGACY))), Seq(x, y), options).get
    def fuses(depth: Int, options: VarkaEmitOptions): Boolean =
      partialOf(depth, options).specs.asScala.head.isInstanceOf[FusedOutput]
    def declinesOnDepth(depth: Int, options: VarkaEmitOptions): Unit = {
      val partial = partialOf(depth, options)
      assert(partial.specs.asScala.toSeq === Seq(VarkaOutputSpec.RESIDUAL, new FusedOutput(0)))
      assert(partial.declines.asScala(0).reason === "exceeds the emitter's fused budget")
    }
    val defaults = VarkaMatrix.base.withMaxChainDepth(0).withValidityByWidth(true)
      .withChainCapLongBits(0).withCse(true)
    for (lanes <- Seq(4, 8)) {
      val wide = defaults.withLanesOverride(lanes)
      assert(fuses(17, wide), lanes)
      assert(fuses(64, wide), lanes)
      declinesOnDepth(65, wide)
      // An explicit cap is the cap at this width too.
      assert(fuses(16, wide.withMaxChainDepth(16)), lanes)
      declinesOnDepth(17, wide.withMaxChainDepth(16))
    }
    val narrow = defaults.withLanesOverride(2)
    assert(fuses(16, narrow))
    declinesOnDepth(17, narrow)
    assert(fuses(32, narrow.withMaxChainDepth(32)))
    declinesOnDepth(33, narrow.withMaxChainDepth(32))
    // DOUBLE shares the 64-bit vector and not the reading, which is of BIGINT arithmetic: a
    // DOUBLE chain keeps 16 at every width.
    val u = AttributeReference("u", DoubleType)()
    val v = AttributeReference("v", DoubleType)()
    def doubles(depth: Int): Expression =
      (0 until depth).foldLeft[Expression](u)((e, _) => Add(e, v, EvalMode.LEGACY))
    for (lanes <- Seq(2, 4, 8)) {
      val options = defaults.withLanesOverride(lanes)
      def partial(depth: Int): PartialVarkaProjection = VarkaExpressionCompiler.compilePartial(
        Seq(out(doubles(depth)), out(Add(u, v, EvalMode.LEGACY))), Seq(u, v), options).get
      assert(partial(16).specs.asScala.head.isInstanceOf[FusedOutput], lanes)
      assert(partial(17).specs.asScala.head === VarkaOutputSpec.RESIDUAL, lanes)
      assert(partial(17).declines.asScala(0).reason === "exceeds the emitter's fused budget")
    }
  }

  test("a filter's chain cap is each conjunct's own, whatever the order and the lane the " +
      "conjuncts meet on (VARKA-697)") {
    // The fused conjuncts are one AND fold, lifted to the lane they meet on, and the cap is asked
    // of each conjunct by the lanes of its own values (VarkaEmitBudget.chainDepthExcess), so a
    // conjunct fuses or declines the same alone, first or last. Catches: the cap taken of the
    // fold's whole tree, where an int conjunct lifted beside a BIGINT chain makes it a tree of
    // two lanes at 16, so the conjunct written second is demoted; the lift's widening or the
    // fold's levels counted against a conjunct; and a deep conjunct taking its neighbours with
    // it. The adds wrap, so no conjunct can raise and the order rule (VARKA-380) moves nothing.
    // The cap is pinned to auto, the lane count is pinned and baked, and no driver's width
    // stands in for it. The byte budget is pinned to its default: a filter is one kernel, and
    // without a byte budget (methodByteBudget 0) a kernel is capped at MAX_FUSED_NODES ops, so a
    // 64-level chain leaves its neighbour no op and the neighbour declines on size, not depth
    // ("the budget mirror demotes conjuncts past MAX_FUSED_NODES to residual" states that cap).
    val x = AttributeReference("x", LongType)()
    val y = AttributeReference("y", LongType)()
    val j = AttributeReference("j", IntegerType)()
    val columns = Seq(x, y, i, j)
    // A conjunct `levels` high: the comparison over a chain of levels - 1 wrapping adds.
    def longDeep(levels: Int): Expression = GreaterThan(
      (1 until levels).foldLeft[Expression](x)((e, _) => Add(e, y, EvalMode.LEGACY)), Literal(0L))
    def intDeep(levels: Int): Expression = GreaterThan(
      (1 until levels).foldLeft[Expression](i)((e, _) => Add(e, j, EvalMode.LEGACY)), Literal(5))
    val intNear = GreaterThan(i, Literal(5))
    val longNear = GreaterThan(x, Literal(0L))
    val auto = VarkaMatrix.base.withMaxChainDepth(0).withValidityByWidth(true)
      .withChainCapLongBits(0).withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
    // Which conjuncts fuse, in every order of them, with the reason of each that does not.
    def check(lanes: Int, conjuncts: Seq[Expression], residual: Set[Expression]): Unit =
      for (order <- conjuncts.permutations) {
        val specs = VarkaExpressionCompiler.explainPredicate(order.reduce(And(_, _)), columns,
          auto.withLanesOverride(lanes), VarkaAdmission.NO_HOST_REFUSAL).asScala.toSeq
        val clue = s"$lanes long lanes, heights ${order.map(_.children.head.height)}"
        assert(specs.map(_.fused) === order.map(c => !residual(c)), clue)
        for (spec <- specs if !spec.fused) {
          assert(spec.decline.get.reason === "exceeds the emitter's fused budget", clue)
        }
      }
    for (lanes <- Seq(4, 2)) {
      val longCap = if (lanes == 4) 64 else 16
      // The review's example: a BIGINT chain beside a one-level int conjunct.
      check(lanes, Seq(longDeep(longCap), intNear), Set.empty)
      check(lanes, Seq(longDeep(16), intNear, longNear), Set.empty)
      // One level past its cap the chain declines alone, and its neighbours still fuse.
      val over = longDeep(longCap + 1)
      check(lanes, Seq(over, intNear, longNear), Set(over))
      // A deep int conjunct beside a BIGINT one keeps the int lane's 64 at either width.
      check(lanes, Seq(intDeep(64), longNear), Set.empty)
      check(lanes, Seq(intDeep(64), longDeep(longCap)), Set.empty)
      val intOver = intDeep(65)
      check(lanes, Seq(intOver, longNear, intNear), Set(intOver))
      // And each alone, the fold of one conjunct.
      check(lanes, Seq(longDeep(longCap)), Set.empty)
      check(lanes, Seq(intDeep(64)), Set.empty)
    }
  }

  test("the compiler mirrors the emitter budgets and demotes the overflow entry") {
    def inIf(base: Int): NamedExpression =
      out(If(In(d, (1 to 16).map(k => Literal(base + k, DateType))), d, d2))
    // Two 16-literal INs are exactly 64 distinct ops (2 x (16 EQ + 15 OR + 1 IfElse)); a
    // third entry's single op would be the 65th. The overflow entry demotes to residual with a
    // recorded reason (VARKA-20), rather than reaching the emitter and losing the whole kernel
    // to a silent per-batch fallback. The op cap bounds the form without a
    // byte budget; under the default the third entry fuses too (VARKA-190). Every case here is
    // read with one kernel per projection: under the default `severalKernels` an entry that
    // fits alone is another kernel's instead (VARKA-190.md 11).
    val oneKernel = VarkaMatrix.base.withSeveralKernels(false)
    val threeEntries = Seq(inIf(0), inIf(1000), out(DateAdd(d, Literal(9999))))
    val partial = VarkaExpressionCompiler.compilePartial(threeEntries, childOutput,
      oneKernel.withMethodByteBudget(0)).get
    assert(partial.specs.asScala.toSeq === Seq(new FusedOutput(0), new FusedOutput(1),
        VarkaOutputSpec.RESIDUAL))
    assert(partial.declines.asScala(2).reason === "exceeds the emitter's fused budget")
    assert(VarkaExpressionCompiler.compilePartial(threeEntries,
        childOutput).get.specs.asScala.toSeq ===
      Seq(new FusedOutput(0), new FusedOutput(1), new FusedOutput(2)))
    // The depth budget is mirrored the same way: a 17-deep chain compiled fine before task
    // 20 and then failed at emission. A date chain is a tree of the int lane alone, whose
    // default cap is 64 (VARKA-629), so the chain is refused under a cap of 16, and under the
    // default at 65 and not at 64. The bound on the date column is one of the levels.
    def chainOf(depth: Int): NamedExpression =
      out((0 until depth).foldLeft[Expression](d)((e, k) => DateAdd(e, Literal(k + 1))))
    def partialOf(depth: Int, options: VarkaEmitOptions): PartialVarkaProjection =
      VarkaExpressionCompiler.compilePartial(
        Seq(chainOf(depth), out(DateAdd(d, Literal(1)))), childOutput, options).get
    val sixteen = VarkaEmitOptions.DEFAULTS.withMaxChainDepth(16)
    val deepPartial = partialOf(17, sixteen)
    assert(deepPartial.specs.asScala.toSeq === Seq(VarkaOutputSpec.RESIDUAL, new FusedOutput(0)))
    assert(deepPartial.declines.asScala(0).reason === "exceeds the emitter's fused budget")
    assert(partialOf(63, VarkaEmitOptions.DEFAULTS).specs.asScala.head.isInstanceOf[FusedOutput])
    assert(partialOf(64, VarkaEmitOptions.DEFAULTS).specs.asScala.head ===
      VarkaOutputSpec.RESIDUAL)
    // The input-column budget is mirrored too: 33 shallow datediff entries over 66 distinct
    // columns. A bounded datediff carries its two column-bound guards (VARKA-379), so each
    // entry is three fused nodes where it was one; with the byte budget off, the 64-op cap
    // would bind first and demote 12 entries. This block states the input-column cap, so it
    // pins the default byte budget, under which 32 entries use 64 columns and the 33rd (the
    // one that pushes past 64) demotes instead of blowing up at emission.
    val inputBudget =
      oneKernel.withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
    val wide = (0 until 66).map(k => AttributeReference(s"w$k", DateType)())
    val wideEntries = (0 until 33).map { k =>
      out(DateDiff(wide(2 * k), wide(2 * k + 1)))
    }
    val widePartial = VarkaExpressionCompiler.compilePartial(wideEntries, wide, inputBudget).get
    assert(widePartial.specs.asScala.count(_ == VarkaOutputSpec.RESIDUAL) === 1)
    assert(widePartial.specs.asScala.last === VarkaOutputSpec.RESIDUAL)
    assert(widePartial.declines.asScala(32).reason === "exceeds the emitter's fused budget")
    // Under the default the 33rd entry is a second kernel's, and nothing is residual.
    assert(VarkaExpressionCompiler.compilePartial(wideEntries,
        wide).get.specs.asScala.last ===
      new KernelOutput(1, 0))
  }

  test("compile is the all-entries-fused special case of compilePartial") {
    // A bare column output is never fused - it forwards - so `compile` declines the projection.
    assert(VarkaExpressionCompiler.compile(Seq(d.asInstanceOf[NamedExpression]),
      childOutput).isEmpty)
    // A forwarded entry beside a fused one: eligible partially, but not for `compile`.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(DateAdd(d, Literal(1))), out(i)), childOutput).isEmpty)
    assert(VarkaExpressionCompiler.compilePartial(
      Seq(out(DateAdd(d, Literal(1))), out(i)), childOutput).isPresent)
    // An IntegerType column offset compiles (VARKA-38), and so does a ShortType one
    // (VARKA-329); a day-interval column offset still declines the whole projection.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(DateAdd(d, i))), childOutput).isPresent)
    assert(VarkaExpressionCompiler.compile(
      Seq(out(DateAdd(d, sh))), childOutput).isPresent)
    // A cast in the tree (how `date_add` over a `datediff` result reaches the planner).
    assert(VarkaExpressionCompiler.compile(
      Seq(out(DateAdd(Cast(DateDiff(d, d2), DateType), Literal(1)))), childOutput).isEmpty)
    // An empty projection.
    assert(VarkaExpressionCompiler.compile(Seq.empty, childOutput).isEmpty)
    assert(VarkaExpressionCompiler.compilePartial(Seq.empty, childOutput).isEmpty)
  }

  test("compilePartial classifies fused, forwarded and residual entries in projection order") {
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(
        out(DateAdd(d, Literal(3))),
        i.asInstanceOf[NamedExpression],
        // Residual because its operand goes through STRING, which no lane holds.
        out(Remainder(Cast(Cast(i, StringType), IntegerType), Literal(7))),
        out(DateSub(d2, Literal(2)))),
      childOutput).get
    // The int column forwards - forwarding does not care about lane types - and the fused
    // indices count fused entries only.
    assert(partial.specs.asScala.toSeq ===
      Seq(new FusedOutput(0), new ForwardedOutput(2), VarkaOutputSpec.RESIDUAL, new FusedOutput(1)))
    // The fused sub-projection covers exactly the fused entries: their trees, types, columns
    // and literals - nothing of the residual entry leaks in.
    assert(partial.fused.outputs.asScala.toSeq === Seq(
      new AddDays(inBound(0), new LiteralSlot(0)),
      new SubDays(inBound(1), new LiteralSlot(1))))
    assert(partial.fused.outputTypes.asScala.toSeq === Seq(DateType, DateType))
    assert(partial.fused.inputOrdinals.asScala.toSeq === Seq(0, 1))
    assert(partial.fused.literals.asScala.toSeq === Seq(3, 2))
  }

  test("a bare date column forwards like any other bare column") {
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(DateAdd(d, Literal(1))), d.asInstanceOf[NamedExpression]), childOutput).get
    assert(partial.specs.asScala.toSeq === Seq(new FusedOutput(0), new ForwardedOutput(0)))
  }

  test("forwards and residuals alone are not eligible: nothing to fuse gains nothing") {
    // `int(string(i)) % 7` is the residual here: no lane holds the STRING it goes through.
    val residual = out(Remainder(Cast(Cast(i, StringType), IntegerType), Literal(7)))
    assert(VarkaExpressionCompiler.compilePartial(Seq(residual), childOutput).isEmpty)
    assert(VarkaExpressionCompiler.compilePartial(
      Seq(d.asInstanceOf[NamedExpression], i.asInstanceOf[NamedExpression]),
      childOutput).isEmpty)
    assert(VarkaExpressionCompiler.compilePartial(
      Seq(d.asInstanceOf[NamedExpression], residual), childOutput).isEmpty)
  }

  test("a declining entry rolls the shared tables back to their pre-entry state") {
    // The datediff entry compiles its end child - registering d2 and the literal 9 - before its
    // start child (an int column) declines the whole entry. Without the rollback, d2 and 9
    // would stay in the tables and widen the fused kernel's input set for no output.
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(
        out(DateDiff(DateAdd(d2, Literal(9)), i)),
        out(DateAdd(d, Literal(1)))),
      childOutput).get
    assert(partial.specs.asScala.toSeq === Seq(VarkaOutputSpec.RESIDUAL, new FusedOutput(0)))
    assert(partial.fused.inputOrdinals.asScala.toSeq === Seq(0),
      "the declined entry's column registration must be rolled back")
    assert(partial.fused.literals.asScala.toSeq === Seq(1),
      "the declined entry's literal registration must be rolled back")
    assert(partial.fused.outputs.asScala.toSeq === Seq(new AddDays(inBound(0),
        new LiteralSlot(0))))
  }

  test("a fully fusible predicate compiles to one condition root") {
    // The survey's BETWEEN shape, post-optimizer: paired comparisons on the AND spine.
    val condition = org.apache.spark.sql.catalyst.expressions.And(
      GreaterThan(d, Literal(10, DateType)), LessThan(d, Literal(20, DateType)))
    val predicate = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.forall(_.fused))
    assert(predicate.residualConjuncts.asScala.isEmpty)
    assert(predicate.fused.outputs.asScala.toSeq === Seq(new VarkaCondNodes.And(
      new Compare(CompareOp.GT, new ColumnRef(0), new LiteralSlot(0)),
      new Compare(CompareOp.LT, new ColumnRef(0), new LiteralSlot(1)))))
    assert(predicate.fused.outputTypes.asScala.toSeq ===
        Seq(org.apache.spark.sql.types.BooleanType))
    assert(predicate.fused.inputOrdinals.asScala.toSeq === Seq(0))
    assert(predicate.fused.literals.asScala.toSeq === Seq(10, 20))
  }

  test("a mixed predicate splits - fusible conjuncts in, the rest residual") {
    // The corpus norm: a date predicate AND a non-date one AND a validity guard. The middle
    // conjunct compares a `ShortType` column with an int literal, which is two lanes, so it
    // declines while the date ones fuse and the residual keeps its reason for the report. A
    // narrow column against a narrow literal fuses (VARKA-329); this shape is the one the
    // analyzer leaves when it widens the column's side of an untyped literal.
    val condition = org.apache.spark.sql.catalyst.expressions.And(
      org.apache.spark.sql.catalyst.expressions.And(
        LessThan(d, d2), GreaterThan(sh, Literal(5))),
      IsNotNull(d))
    val predicate = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.toSeq.map(_.fused) === Seq(true, false, true))
    assert(predicate.fusedConjuncts.asScala.toSeq === Seq(LessThan(d, d2), IsNotNull(d)))
    assert(predicate.residualConjuncts.asScala.toSeq === Seq(GreaterThan(sh, Literal(5))))
    val decline = predicate.specs.get(1).decline.get
    assert(decline.reason === "one kernel holds one lane, and this mixes the SHORT and INT lanes")
    // The fused root is the balanced AND of the two fused conjuncts, in query order.
    assert(predicate.fused.outputs.asScala.toSeq === Seq(new VarkaCondNodes.And(
      new Compare(CompareOp.LT, new ColumnRef(0), new ColumnRef(1)),
      new IRIsNotNull(new ColumnRef(0)))))
  }

  test("a null-safe equality over two lanes declines rather than throws") {
    // EqualNullSafe is lane-wise and its constructor refuses a mixed pair; without the
    // compiler's lane guard the mix reaches it and planning throws instead of the entry going
    // to the row engine with its reason (VARKA-329, finding 4).
    val laneReason = "one kernel holds one lane, and this mixes the SHORT and INT lanes"
    assert(declineReason(org.apache.spark.sql.catalyst.expressions.If(
      EqualNullSafe(sh, i), d2, DateAdd(d, Literal(1)))) === laneReason)
  }

  test("a pick over a mixed-lane pair declines rather than throws") {
    // greatest and least are typed, so Spark requires their inputs to have one type - and one
    // type is one lane - which is why the pair is handed to the fold directly: a short column's
    // leaf and a date add, which is an int-lane value. The fold asks the guard over the
    // compiled operands, since a lowering may put two of them on different lanes, and a mix
    // that reached the pick's constructor would throw (VARKA-329, finding 5).
    val sink = new DeclineSink(childOutput, VarkaEmitOptions.DEFAULTS.withRangeSets(false))
    val folded = VarkaConditionCompiler.foldPick(
      BoundReference(3, ShortType, true),
      Seq(BoundReference(3, ShortType, true),
        DateAdd(BoundReference(0, DateType, true), Literal(1))),
      new VarkaSlotTable, new VarkaSlotTable, sink,
      (left: VarkaVectorIR, right: VarkaVectorIR) => new IRGreatest(left, right))
    assert(folded.isEmpty)
    assert(sink.take().get.reason ===
      "one kernel holds one lane, and this mixes the SHORT and INT lanes")
  }

  test("a narrow conjunct lifted beside a bigint one records the missing lowering") {
    // The narrow comparison alone is emittable at 16 int lanes; lifted beside a bigint conjunct
    // to the long lane it is not, so the candidate fails the budget check through the kernel
    // plan's refusal, and the decline records that reason rather than the fused budget
    // (VARKA-329, finding 7). The lane count is pinned: at four the comparison alone has no
    // byte species, and the first note would be that refusal instead of the lifted one.
    val options = VarkaMatrix.base.withLanesOverride(16).withValidityByWidth(true)
    val ll = AttributeReference("ll", LongType)()
    val pred = And(GreaterThan(ll, Literal(0L)),
      GreaterThan(by, Literal(0.toByte, ByteType)))
    val compiled = VarkaExpressionCompiler.compilePredicate(pred, childOutput :+ ll, options,
      VarkaAdmission.NO_HOST_REFUSAL)
      .toScala
    assert(compiled.isDefined, "the bigint conjunct should still fuse")
    assert(compiled.get.specs.asScala.size === 2)
    assert(compiled.get.specs.asScala(1).decline.get.reason ===
      "a narrow value under a bigint kernel has no lowering")
  }

  test("a narrow column's null test beside a bigint conjunct fuses in the bigint kernel") {
    // VARKA-480: a null test reads the narrow column's validity word alone, one bit per row at
    // every lane, so it joins the conjunction lifted to the long lane, where the narrow value of
    // the test above still declines. Which conjuncts of `isnotnull(y) AND ... AND y = 3` fuse
    // moves with it: the null test now fuses beside the bigint ones.
    val options = VarkaMatrix.base.withLanesOverride(16).withValidityByWidth(true)
    val ll = AttributeReference("ll", LongType)()
    val pred = And(GreaterThan(ll, Literal(0L)), IsNotNull(by))
    val compiled = VarkaExpressionCompiler.compilePredicate(pred, childOutput :+ ll, options,
      VarkaAdmission.NO_HOST_REFUSAL)
      .toScala
    assert(compiled.isDefined, "the bigint conjunct should fuse")
    assert(compiled.get.specs.asScala.map(_.fused) === Seq(true, true))
  }

  test("a narrow column's null test in an int disjunct beside a bigint conjunct emits") {
    // VARKA-619: the disjunct lifts the null test to the int lane beside `i < 3`, widening its
    // column to the int lane, and the conjunction lifts the disjunct to the long lane beside the
    // bigint conjunct. The long lift reads the column under the int widening, so the test is
    // `isNotNull(widen:LONG col)`, as a null test lifted straight to the long lane is, and the
    // kernel emits at the byte and the short column alike.
    val options = VarkaMatrix.base.withLanesOverride(16).withValidityByWidth(true)
    val ll = AttributeReference("ll", LongType)()
    for ((column, lane) <- Seq(by -> LaneType.BYTE, sh -> LaneType.SHORT)) {
      val pred = And(GreaterThan(ll, Literal(0L)), Or(IsNotNull(column), LessThan(i, Literal(3))))
      val compiled = VarkaExpressionCompiler.compilePredicate(pred, childOutput :+ ll, options,
        VarkaAdmission.NO_HOST_REFUSAL).toScala
      assert(compiled.isDefined, s"the predicate over $lane should fuse")
      assert(compiled.get.specs.asScala.map(_.fused) === Seq(true, true), lane)
      val canonical = compiled.get.fused.outputs.asScala.map(VarkaVectorIR.canonical).mkString
      assert(canonical.contains("(isNotNull (widen:LONG col:") &&
        !canonical.contains("(widen:LONG (widen:INT col:"),
        s"the null test reads the column through one widening: $canonical")
      val bytes = VarkaLoopEmitter.emit(
        s"org.apache.spark.sql.varka.execution.VarkaNullTestChain${System.nanoTime()}",
        compiled.get.fused.outputs, compiled.get.fused.inputOrdinals.size,
        compiled.get.fused.numLiterals, null, null, options)
      assert(bytes.nonEmpty)
    }
  }

  test("a SMALLINT or TINYINT column's null test lifted to a bigint kernel at the defaults " +
      "widens the column once", PinsDefaults) {
    // VARKA-619 at the defaults: a disjunction of null tests lifts to the int lane, widening each
    // narrow column there, and the conjunction with a bigint conjunct lifts it on to the long
    // lane, whose null test reads the column through one widening. The null tests beside a bigint
    // conjunct, lifted straight to the long lane, are the controls.
    val ll = AttributeReference("ll", LongType)()
    val preds = And(GreaterThan(ll, Literal(0L)), Or(IsNotNull(sh), IsNotNull(by))) +:
      Seq(sh, by).flatMap { column =>
        Seq(
          And(GreaterThan(ll, Literal(0L)), Or(IsNotNull(column), IsNotNull(i))),
          And(LessThan(Cast(column, LongType), ll), IsNotNull(column)),
          And(GreaterThan(ll, Literal(0L)), IsNotNull(column)))
      }
    for (pred <- preds) {
      val compiled = VarkaExpressionCompiler.compilePredicate(pred, childOutput :+ ll,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).toScala
      assert(compiled.isDefined, s"$pred should fuse")
      val canonical = compiled.get.fused.outputs.asScala.map(VarkaVectorIR.canonical).mkString
      assert(!canonical.contains("(widen:LONG (widen:INT col:"),
        s"the null test reads the column through one widening: $canonical")
      val bytes = VarkaLoopEmitter.emit(
        s"org.apache.spark.sql.varka.execution.VarkaShortNullTest${System.nanoTime()}",
        compiled.get.fused.outputs, compiled.get.fused.inputOrdinals.size,
        compiled.get.fused.numLiterals, null, null, VarkaEmitOptions.DEFAULTS)
      assert(bytes.nonEmpty, pred)
    }
  }

  test("a boolean equality of two narrow conditions lifts into an int-lane conjunction") {
    // A comparison of two boolean conditions is a mask over them, so one over two narrow
    // comparisons is itself narrow - `compare` builds the BoolCompare with narrow operands -
    // and its AND with an int conjunct needs the mask lifted to the int lane (VARKA-329).
    // Returning the mask unchanged would build an AND of two lanes, whose constructor throws
    // where the compiler should fuse or decline.
    val mask = EqualTo(
      LessThan(by, Literal(3.toByte, ByteType)),
      LessThanOrEqual(by, Literal(5.toByte, ByteType)))
    val condition = org.apache.spark.sql.catalyst.expressions.And(mask, LessThan(d, d2))
    val predicate = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.forall(_.fused))
    val byte = new ColumnRef(0, LaneType.BYTE)
    assert(predicate.fused.outputs.asScala.toSeq === Seq(new IRAnd(
      new BoolCompare(CompareOp.EQ,
        new Compare(CompareOp.LT, new WidenLane(byte, LaneType.INT),
          new WidenLane(new LiteralSlot(0, LaneType.BYTE), LaneType.INT)),
        new Compare(CompareOp.LE, new WidenLane(byte, LaneType.INT),
          new WidenLane(new LiteralSlot(1, LaneType.BYTE), LaneType.INT))),
      new Compare(CompareOp.LT, new ColumnRef(1), new ColumnRef(2)))))
  }

  test("a declining conjunct rolls the shared tables back") {
    // The first conjunct registers d2 and the literal 9 before its string match declines it;
    // the second fuses. The kernel must read only what the fused conjunct references. The first
    // conjunct cannot raise, so the second stays fused behind it (VarkaConjunctOrder).
    val condition = org.apache.spark.sql.catalyst.expressions.And(
      Or(LessThan(d2, Literal(9, DateType)),
        org.apache.spark.sql.catalyst.expressions.StartsWith(
          Cast(d2, StringType, Some("UTC")), Literal("1"))),
      GreaterThan(d, Literal(11, DateType)))
    val predicate = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.toSeq.map(_.fused) === Seq(false, true))
    assert(predicate.fused.inputOrdinals.asScala.toSeq === Seq(0),
      "the declined conjunct's column registration must be rolled back")
    assert(predicate.fused.literals.asScala.toSeq === Seq(11),
      "the declined conjunct's literal registration must be rolled back")
  }

  test("predicates with nothing to fuse, or no columns, are not eligible") {
    // No conjunct compiles. A short column against an int literal, not `sh > CAST(5 AS SMALLINT)`,
    // which VARKA-329 admits as a kernel over the narrow lane (its emitting suite runs that).
    assert(VarkaExpressionCompiler.compilePredicate(
      GreaterThan(sh, Literal(5)), childOutput, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
    // A conjunct compiles but references no column: nothing to vectorize over.
    assert(VarkaExpressionCompiler.compilePredicate(
      LessThan(Literal(1, DateType), Literal(2, DateType)), childOutput, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
  }

  test("the balanced AND fold keeps many conjuncts inside the depth budget") {
    // 20 distinct comparisons: a left fold would be 21 deep and trip a cap of 16, which the int
    // lane's own 64 would not (VARKA-629), so the cap is set to 16; the balanced fold is
    // ceil(log2 20) + 2 deep and every conjunct fuses.
    val condition = (1 to 20)
      .map(k => GreaterThan(d, Literal(k, DateType)): Expression)
      .reduceLeft(org.apache.spark.sql.catalyst.expressions.And(_, _))
    val predicate = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaEmitOptions.DEFAULTS.withMaxChainDepth(16),
      VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.size === 20)
    assert(predicate.specs.asScala.forall(_.fused))
  }

  test("a nondeterministic conjunct declines the whole predicate") {
    // The split hoists fused conjuncts below residual ones, reordering evaluation; a seeded
    // rand must see every row (Spark's own pushdown stops at the first nondeterministic
    // conjunct), so one nondeterministic conjunct declines the whole predicate.
    val condition = org.apache.spark.sql.catalyst.expressions.And(
      LessThan(d, Literal(10, DateType)),
      LessThan(org.apache.spark.sql.catalyst.expressions.Rand(Literal(42L)), Literal(0.5)))
    assert(VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
  }

  test("the budget mirror demotes conjuncts past MAX_FUSED_NODES to residual") {
    // Each conjunct is one Compare op and the fold adds one And per accepted conjunct, so k
    // accepted conjuncts cost 2k - 1 distinct ops: 32 fit the 64-op budget, the 33rd would
    // make 65. The overflow conjuncts demote with the recorded budget reason. The op cap bounds
    // the form without a byte budget; under the default all forty fuse (VARKA-190).
    val condition = (1 to 40)
      .map(k => GreaterThan(d, Literal(k, DateType)): Expression)
      .reduceLeft(org.apache.spark.sql.catalyst.expressions.And(_, _))
    val predicate = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaMatrix.base.withMethodByteBudget(0), VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.fusedConjuncts.size === 32)
    assert(predicate.residualConjuncts.size === 8)
    val decline = predicate.specs.asScala.toSeq.reverse.head.decline.get
    assert(decline.reason === "exceeds the emitter's fused budget")
    assert(VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
      .fusedConjuncts.size === 40)
  }

  // VARKA-56: date +- INTERVAL n DAY with a column interval, through the analyzer's own resolver so
  // the shapes asserted are the ones a query produces, not ones this suite invented.
  private val dayInterval = DayTimeIntervalType(DayTimeIntervalType.DAY)
  private def resolved(e: Expression): Expression = BinaryArithmeticWithDatetimeResolver.resolve(e)
  private val limit = VarkaChrono.INTERVAL_DAY_LIMIT_DAYS

  /** The reason the first of two entries declined, the second being a known-good fused one. */
  private def intervalDeclineReason(e: Expression, output: Seq[Attribute] = childOutput): String = {
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(e), out(DateAdd(d, Literal(1)))), output).get
    assert(partial.declines.asScala.contains(0), s"$e fused; expected it to decline")
    partial.declines.asScala(0).reason
  }

  test("the arithmetic arms carry the evaluation mode, and the operand leaves") {
    // One tree per mode, built explicitly rather than through SQLConf, so the test says which
    // mode it means. LEGACY wraps, ANSI condemns the batch, TRY nulls the lane. The left
    // operand is an int column on purpose: it carries no bound, so the declared mode survives
    // - over a bounded operand the compiler proves the check away, which the next test covers.
    for ((mode, overflow) <- Seq(EvalMode.LEGACY -> Overflow.WRAP, EvalMode.ANSI -> Overflow.FAIL,
        EvalMode.TRY -> Overflow.NULL)) {
      val compiled = VarkaExpressionCompiler.compile(
        Seq(out(Add(i, Literal(1), mode))), childOutput).get
      assert(compiled.outputs.asScala.toSeq === Seq(new IntArith(IntOp.ADD, overflow,
        new ColumnRef(0), new LiteralSlot(0))))
      assert(compiled.outputTypes.asScala.toSeq === Seq(IntegerType))
    }
    // And the contrast, in one line: the same add over `datediff`, whose range the date
    // contract bounds, needs no check even under ANSI.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Add(DateDiff(d, d2), Literal(1),
          EvalMode.ANSI))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new IntArith(IntOp.ADD, Overflow.WRAP,
        new IRDateDiff(inBound(0), inBound(1)), new LiteralSlot(0))))
    // Subtract and multiply take the same route; unary minus has no TRY spelling in Spark, so
    // its mode is only ever the two.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Subtract(i, Literal(1), EvalMode.LEGACY))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new IntArith(IntOp.SUB, Overflow.WRAP, new ColumnRef(0), new LiteralSlot(0))))
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Multiply(i, Literal(7), EvalMode.LEGACY))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new IntArith(IntOp.MUL, Overflow.WRAP, new ColumnRef(0), new LiteralSlot(0))))
    assert(VarkaExpressionCompiler.compile(
      Seq(out(UnaryMinus(i, false))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new IntNeg(Overflow.WRAP, new ColumnRef(0))))
    assert(VarkaExpressionCompiler.compile(
      Seq(out(UnaryMinus(i, true))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new IntNeg(Overflow.FAIL, new ColumnRef(0))))
    // The operand leaves: an int column is the VARKA-38 leaf, an int literal a slot, and a
    // fused int field the node itself - three kinds, one arm.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Add(Year(d), i, EvalMode.LEGACY))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new IntArith(IntOp.ADD, Overflow.WRAP, new IRYear(inBound(0)),
        new ColumnRef(1))))
  }

  test("a bound that rules out overflow removes the check, and an unprovable checked " +
      "multiply keeps its check") {
    // year(d) * 100 + month(d) under ANSI: both operands are bounded by the calendar, so the
    // product and the sum are proved to stay in the int range and every node emits as WRAP.
    // This is the shape VARKA-63.md section 6 measures - it is fast because there is no
    // check in it, not because the check is cheap.
    val key = Add(Multiply(Year(d), Literal(100), EvalMode.ANSI), Month(d), EvalMode.ANSI)
    val compiled = VarkaExpressionCompiler.compile(Seq(out(key)), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(new IntArith(IntOp.ADD, Overflow.WRAP,
      new IntArith(IntOp.MUL, Overflow.WRAP, new IRYear(inBound(0)),
        new LiteralSlot(0)),
      new IRMonth(inBound(0)))))
    // An int column carries no bound, so the same multiply over one keeps its declared mode,
    // which the kernel checks through the product's high word (VARKA-95); TRY keeps NULL.
    assert(productMode(Multiply(i, Literal(3), EvalMode.ANSI)) === Overflow.FAIL)
    assert(productMode(Multiply(i, i, EvalMode.TRY)) === Overflow.NULL)
    // The same tree under LEGACY has nothing to check and fuses.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Multiply(i, Literal(3), EvalMode.LEGACY))), childOutput).isPresent)
  }

  test("the bound is refused where it would be a fiction, not merely large") {
    // Three ways a bound analysis can be unsound, each removing a check that Spark's row engine
    // performs, so that the kernel answers where Spark raises. Every case below must
    // keep its declared mode - FAIL for add, subtract and multiply.

    // (1) A bound of exactly 2^31 is one past the largest int, so it may not pass. A test
    // against MIN_VALUE's magnitude would admit it.
    assert(productMode(Multiply(Quarter(d), Literal(536870912), EvalMode.ANSI)) === Overflow.FAIL,
      "a bound of 4 * 2^29 = 2^31 overflows and must not prove the multiply safe")
    // One below it loses its check, so the boundary is where it should be and not merely moved.
    assert(productMode(Multiply(Quarter(d), Literal(536870911), EvalMode.ANSI)) === Overflow.WRAP)

    // (2) `datediff` is bounded by the date contract only when its operands are. A literal
    // shift big enough to wrap an int32 lane makes the difference anything at all, and the
    // contract width would be a fiction over it.
    val wrapped = DateDiff(DateAdd(d, Literal(2147483647)), d2)
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Add(wrapped, Literal(1), EvalMode.ANSI))), childOutput).get.outputs.asScala.head
      .asInstanceOf[IntArith].mode() === Overflow.FAIL,
      "a datediff over a wrapping shift is unbounded, so the check has to stay")
    val inner = VarkaExpressionCompiler.compile(
      Seq(out(Add(wrapped, Literal(1), EvalMode.ANSI))), childOutput).get.outputs.asScala
      .head.asInstanceOf[IntArith].left().asInstanceOf[IntArith]
    assert(inner.op() === IntOp.SUB && inner.mode() === Overflow.FAIL,
      "a datediff no bound covers is a checked subtraction")
    // The ordinary shapes still lose their check: two date columns, and a bounded shift.
    for (shape <- Seq(DateDiff(d, d2), DateDiff(DateAdd(d, Literal(30)), d2))) {
      assert(VarkaExpressionCompiler.compile(
        Seq(out(Add(shape, Literal(1), EvalMode.ANSI))), childOutput).get.outputs.asScala.head
        .asInstanceOf[IntArith].mode() === Overflow.WRAP, s"$shape should still be bounded")
    }
    // A column offset is not bounded here either: VARKA-52's guard is armed by a calendar
    // consumer, and `datediff` is not one, so nothing keeps its operand in range.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Add(DateDiff(DateAdd(d, i), d2), Literal(1), EvalMode.ANSI))), childOutput).toScala
      .get.outputs.asScala.head.asInstanceOf[IntArith].mode() === Overflow.FAIL,
      "an unguarded column-shifted operand leaves the datediff unbounded")
    // But a calendar node *inside* the operand does arm that guard on the producer below it,
    // so this one is bounded and keeps its check off. Reading "datediff arms no guard" as
    // "nothing under a datediff is ever guarded" would cost this shape its fusion.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Add(DateDiff(LastDay(DateAdd(d, i)), d2), Literal(1), EvalMode.ANSI))),
      childOutput).get.outputs.asScala.head.asInstanceOf[IntArith].mode() === Overflow.WRAP,
      "a producer under last_day is guarded, so the datediff over it is bounded")
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Add(DateDiff(TruncDate(DateAdd(d, i), Literal("MONTH")), d2), Literal(1),
        EvalMode.ANSI))), childOutput).get.outputs.asScala.head.asInstanceOf[IntArith].mode() ===
      Overflow.WRAP, "the same for a producer under trunc")

    // (3) Bounds are computed exactly: one that wrapped `Long` would come back small and
    // positive, and prove anything at all. This chain's product of bounds passes 2^63.
    val wide = Subtract(Add(DateDiff(d, d2), Literal(2147483647), EvalMode.LEGACY),
      Literal(2143831591), EvalMode.LEGACY)
    assert(productMode(Multiply(wide, wide, EvalMode.ANSI)) === Overflow.FAIL,
      "a bound that wraps Long must not prove a multiply safe")
  }

  test("a bounded negation needs no check, and an unbounded one keeps it") {
    // Negation overflows on exactly one value, so any bound rules it out. `-month(d)` was
    // emitted checked, which is the mask disposal for nothing.
    for (bounded <- Seq(Month(d), DateDiff(d, d2), Add(Multiply(Year(d), Literal(100),
        EvalMode.ANSI), Month(d), EvalMode.ANSI))) {
      assert(VarkaExpressionCompiler.compile(
        Seq(out(UnaryMinus(bounded, true))), childOutput).get.outputs.asScala.head
        .asInstanceOf[IntNeg].mode() === Overflow.WRAP, s"-($bounded) cannot overflow")
    }
    // An int column carries no bound, so its negation keeps the check.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(UnaryMinus(i, true))), childOutput).get.outputs.asScala.head
      .asInstanceOf[IntNeg].mode() === Overflow.FAIL)
  }

  test("a day offset that lowers to a non-arithmetic node declines rather than " +
      "reaching the emitter") {
    // `weekday(d2) + 1` is an Add, but it lowers to VARKA-57's dedicated DayOfWeekIso node,
    // which the emitter's day-offset check does not take. Admitting it here would mark the
    // entry fused and let the refusal fire at emit time, where it becomes a silent per-batch
    // fallback under an EXPLAIN that still claims fusion.
    for (offset <- Seq(Add(WeekDay(d2), Literal(1)), Add(Literal(1), WeekDay(d2)))) {
      val partial = VarkaExpressionCompiler.compilePartial(
        Seq(out(DateAdd(d, offset)), out(DateAdd(d, Literal(1)))), childOutput).get
      assert(partial.specs.asScala.toSeq === Seq(VarkaOutputSpec.RESIDUAL, new FusedOutput(0)),
          s"$offset should decline")
      assert(partial.declines.asScala(0).reason ===
        "day offset arithmetic that lowers to a node the offset position does not take")
    }
    // The arithmetic that does lower to an arithmetic node is unaffected.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(DateAdd(d, Multiply(i, Literal(7), EvalMode.LEGACY)))), childOutput).isPresent)
  }

  test("declines a divide and a mixed operand") {
    // Both reach the same reason, and that is the point: the arithmetic arms are guarded on
    // the integral types, so anything else never enters them and declines as the unsupported
    // expression it is, rather than through an arithmetic-specific message. A bigint add fuses
    // (VARKA-104), and so does an int modulo (VARKA-30).
    for ((e, reason) <- Seq(
        Divide(i, Literal(2), EvalMode.LEGACY) -> "unsupported expression",
        // An operand of the wrong type inside an arm the compiler does take. `intOperand` has
        // a reason of its own for this ("int arithmetic operand of type ..."), but a resolved
        // tree cannot reach it: `BinaryOperator` requires both operands to share a type, so an
        // `Add` of `IntegerType` has two int operands by construction. The cast is what
        // declines, one level down.
        Add(i, Cast(d, IntegerType), EvalMode.LEGACY) -> "a cast of DATE to INT, always null")) {
      val partial = VarkaExpressionCompiler.compilePartial(
        Seq(out(e), out(DateAdd(d, Literal(1)))), childOutput).get
      assert(partial.specs.asScala.toSeq === Seq(VarkaOutputSpec.RESIDUAL, new FusedOutput(0)),
          s"$e should be residual")
      assert(partial.declines.asScala(0).reason === reason, s"$e")
    }
    // The other casts of a DATE that LEGACY alone allows, as a value and as a condition.
    for (to <- Seq(ByteType, ShortType, LongType, BooleanType)) {
      assert(declineReason(Cast(d, to, None, EvalMode.LEGACY), childOutput) ===
        s"a cast of DATE to ${to.sql}, always null")
    }
    // A SMALLINT add is not among them: VARKA-330 lowers the narrow lanes' arithmetic, so it
    // fuses beside the date add instead of declining as an unsupported expression.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Add(sh, Literal(1.toShort), EvalMode.LEGACY))), childOutput).isPresent)
  }

  test("int arithmetic is admitted as a day offset, and a calendar node over it is " +
      "guarded rather than declined") {
    // The offset was a foldable literal (VARKA-38's predecessor) or a bare int column; VARKA-63
    // adds arithmetic over those. The emitter's own shape check on this operand admits the
    // same three kinds.
    val shifted = VarkaExpressionCompiler.compile(
      Seq(out(DateAdd(d, Multiply(i, Literal(7), EvalMode.LEGACY)))), childOutput).get
    assert(shifted.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(0),
      new IntArith(IntOp.MUL, Overflow.WRAP, new ColumnRef(1), new LiteralSlot(0)))))
    assert(shifted.outputTypes.asScala.toSeq === Seq(DateType))
    // A calendar node over such a producer still fuses: VARKA-52's range analysis reads any
    // non-literal offset as a column shift, so the emitter guards the producer's own result at
    // run time instead of the compiler declining the shape.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(Year(DateAdd(d, Multiply(i, Literal(7), EvalMode.LEGACY))))), childOutput).toScala
      .isDefined)
    // date_sub takes the same route.
    assert(VarkaExpressionCompiler.compile(
      Seq(out(DateSub(d, Add(i, Literal(1),
          EvalMode.LEGACY)))), childOutput).get.outputs.asScala.toSeq ===
      Seq(new IntArith(IntOp.SUB, Overflow.FAIL, new ColumnRef(0),
        new IntArith(IntOp.ADD, Overflow.WRAP, new ColumnRef(1), new LiteralSlot(0)))))
    // An offset built from an operator the offset arm does not admit (it takes `+`, `-`, `*`
    // and a negation) still declines, with the offset's own reason rather than a generic one -
    // the message names this position.
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(DateAdd(d, Remainder(i, Literal(7)))), out(DateAdd(d, Literal(1)))),
      childOutput).get
    assert(partial.declines.asScala(0).reason ===
      "day offset is not a foldable literal, an integer column or int arithmetic")
  }

  test("the int-to-day-interval cast is exact inside its limit and throws one past it") {
    // The admission check, held to Spark's own code: the rewrite assumes getDays undoes the
    // cast wherever the cast does not throw, and that it throws in every mode past the limit.
    assert(limit === 106751991)
    for (v <- Seq(0, 1, -1, 365, -366, limit, -limit)) {
      val micros = IntervalUtils.intToDayTimeInterval(v, DayTimeIntervalType.DAY,
        DayTimeIntervalType.DAY)
      assert(IntervalUtils.getDays(micros) === v)
    }
    for (v <- Seq(limit + 1, -limit - 1, Int.MaxValue, Int.MinValue)) {
      intercept[SparkArithmeticException] {
        IntervalUtils.intToDayTimeInterval(v, DayTimeIntervalType.DAY, DayTimeIntervalType.DAY)
      }
    }
  }

  test("date + CAST(i AS INTERVAL DAY) compiles to a checked sum with a bound on " +
      "the offset input") {
    val plus = resolved(Add(d, Cast(i, dayInterval)))
    assert(plus.isInstanceOf[DateAdd], plus)
    val compiled = VarkaExpressionCompiler.compile(Seq(out(plus)), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(0), new ColumnRef(1))))
    assert(compiled.inputOrdinals.asScala.toSeq === Seq(0, 2))
    assert(compiled.inputBounds.asScala.toSeq === Seq(new VarkaInputBound(1, -limit, limit)))
    assert(compiled.outputTypes.asScala.toSeq === Seq(DateType))
    // The same shape from a plain int column records no bound: the checked sum is its guard.
    val plain = VarkaExpressionCompiler.compile(Seq(out(DateAdd(d, i))), childOutput).get
    assert(plain.outputs.asScala.toSeq === compiled.outputs.asScala.toSeq)
    assert(plain.inputBounds.asScala.toSeq === Nil)
  }

  test("date - CAST(i AS INTERVAL DAY) is the negated extraction, compiled to a " +
      "checked difference under the same bound") {
    val minus = resolved(Subtract(d, Cast(i, dayInterval)))
    assert(minus.isInstanceOf[DateAdd], minus)
    assert(minus.asInstanceOf[DateAdd].days.isInstanceOf[UnaryMinus], minus)
    val compiled = VarkaExpressionCompiler.compile(Seq(out(minus)), childOutput).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IntArith(IntOp.SUB, Overflow.FAIL, new ColumnRef(0), new ColumnRef(1))))
    assert(compiled.inputBounds.asScala.toSeq === Seq(new VarkaInputBound(1, -limit, limit)))
  }

  test("i * INTERVAL '1' DAY leaves the date lane - the product widens to DAY TO " +
      "SECOND and the analyzer casts the date to a timestamp") {
    // The admission check's second finding: a multiplied interval is not a day interval,
    // whatever the literal, so the resolver's timestamp branch takes the whole expression, and
    // it declines here on the product with an int column, not on the offset. Recorded so the
    // multiply form is not mistaken for a gap in this task's arm. The resolver leaves the time
    // zone to a later rule of the analyzer, without which the cast of the date declines first.
    val oneDay = Literal.create(java.time.Duration.ofDays(1), dayInterval)
    for (product <- Seq(Multiply(i, oneDay), Multiply(oneDay, i))) {
      val scaled = resolved(product)
      assert(scaled.dataType !== dayInterval, scaled)
      val plus = resolved(Add(d, scaled)).transform {
        case e: TimeZoneAwareExpression => e.withTimeZone("UTC")
      }
      assert(plus.isInstanceOf[TimestampAddInterval], plus)
      assert(intervalDeclineReason(plus) === "day-time interval factor is not a literal: " +
        "a column factor needs the checked long multiply of row 104")
    }
  }

  test("declines a short column cast to an interval, and the rollback of a declining entry's " +
      "bound") {
    // A short column under the cast is not the int leaf VARKA-38 admits; it declines through
    // the extractor arm rather than being read as an int.
    val short = resolved(Add(d, Cast(sh, dayInterval)))
    assert(intervalDeclineReason(short) === "day interval is not an int column cast to days")
    // Two entries: the first declines after noting nothing, the second is bounded; the bound
    // is keyed on the surviving input table, not on the position the declining entry would
    // have taken.
    val partial = VarkaExpressionCompiler.compilePartial(Seq(
      out(resolved(Add(d, Cast(sh, dayInterval)))),
      out(resolved(Add(d2, Cast(i, dayInterval))))), childOutput).get
    assert(partial.specs.asScala.head === VarkaOutputSpec.RESIDUAL)
    assert(partial.fused.inputOrdinals.asScala.toSeq === Seq(1, 2))
    assert(partial.fused.inputBounds.asScala.toSeq === Seq(new VarkaInputBound(1, -limit, limit)))
  }

  test("a bounded offset inside a filter predicate carries the bound on the predicate") {
    val pred = VarkaExpressionCompiler.compilePredicate(
      GreaterThan(resolved(Add(d, Cast(i, dayInterval))), d2), childOutput,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(pred.fused.inputBounds.asScala.toSeq === Seq(new VarkaInputBound(1, -limit, limit)))
  }


  // ---------------------------------------------------------------------------------------------
  // The long lane (VARKA-29): three types, their comparisons and IN
  // ---------------------------------------------------------------------------------------------

  private val l = AttributeReference("l", LongType)()
  private val l2 = AttributeReference("l2", LongType)()
  private val t3 = AttributeReference("t3", TimeType(3))()
  private val t6 = AttributeReference("t6", TimeType(6))()
  private val dt = AttributeReference("dt", DayTimeIntervalType())()
  private val ts = AttributeReference("ts", TimestampType)()
  private val ntz = AttributeReference("ntz", TimestampNTZType)()

  /** `childOutput` plus the long-lane and timestamp columns, on its own list (see above). */
  private val withLong: Seq[Attribute] = childOutput ++ Seq(l, l2, t3, t6, dt, ts, ntz)

  private val longCol = new ColumnRef(0, LaneType.LONG)
  private val longCol2 = new ColumnRef(1, LaneType.LONG)
  private def longSlot(i: Int) = new LiteralSlot(i, LaneType.LONG)

  private val laneReason = "the LONG lane in a kernel on the INT lane: one kernel holds one lane"

  test("a bigint comparison compiles on the long lane, with its own literal table") {
    // The literal is past the int range on purpose: a slot in the int table could not hold it,
    // so a compiler that had quietly put a long literal there would fail here on the value
    // rather than agree by accident.
    val predicate = VarkaExpressionCompiler.compilePredicate(
      GreaterThan(l, Literal(5000000000L)), withLong, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.forall(_.fused))
    val fused = predicate.fused
    assert(fused.outputs.asScala.toSeq === Seq(new Compare(CompareOp.GT, longCol, longSlot(0))))
    assert(fused.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    assert(fused.literals.asScala.toSeq === Nil, "the int table stays empty on a long kernel")
    assert(fused.longLiterals.asScala.toSeq === Seq(5000000000L))
    assert(fused.numLiterals === 1)
    // The same value twice is one slot, as in the int table.
    val twice = VarkaExpressionCompiler.compilePredicate(
      And(GreaterThan(l, Literal(7L)), LessThan(l2, Literal(7L))), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get.fused
    assert(twice.longLiterals.asScala.toSeq === Seq(7L))
    assert(twice.inputOrdinals.asScala.toSeq === Seq(5, 6))
  }

  test("a long literal table is checked under the compile's options, not the defaults") {
    // CAST(y1 AS DOUBLE) / 2.0D: a double kernel with a long literal, whose byte column is loaded
    // at the long width, which needs a baked long lane count with a byte species of twice its
    // lanes. Where the options admit the kernel the check passes under them.
    val y1 = AttributeReference("y1", ByteType)()
    val baked = VarkaMatrix.base.withLanesOverride(4).withValidityByWidth(true)
    val p = VarkaExpressionCompiler.compile(
      Seq(out(Divide(Cast(y1, DoubleType), Literal(2.0D)))), Seq(y1), baked).toScala.get
    assert(!p.longLiterals.isEmpty)
    p.requireLiteralTables(baked)
    // Options whose plan refuses the kernel - the same baked lane count with validity by width
    // off, under which the narrow load at the long width has no lowering, as the defaults' two
    // long lanes on a 128-bit host refuse it too - name no lane: the check leaves the refusal to
    // the emission rather than reading the kernel as an int one, which would raise an internal
    // error.
    val unbaked = baked.withValidityByWidth(false)
    assert(VarkaKernelPlan.of(p.outputs, unbaked).refusal.isPresent)
    p.requireLiteralTables(unbaked)
    // A kernel the options drive at the int lane still carries no long literal table.
    val intKernel = new CompiledVarkaProjection(
      java.util.List.of[VarkaVectorIR](new IntArith(IntOp.ADD, Overflow.WRAP, new ColumnRef(0),
        new LiteralSlot(0))),
      java.util.List.of[DataType](IntegerType), java.util.List.of(Int.box(0)),
      java.util.List.of(Int.box(1)), java.util.List.of(), java.util.List.of(),
      java.util.List.of(Long.box(1L)), java.util.List.of(), java.util.List.of())
    val e = intercept[Exception](intKernel.requireLiteralTables(baked))
    assert(e.getMessage.contains("reads no long literal table"), e.getMessage)
  }

  test("greatest, least, CASE WHEN and the validity predicates fuse over long columns") {
    val compiled = VarkaExpressionCompiler.compile(Seq(
      out(Greatest(Seq(l, l2))),
      out(Least(Seq(l, Literal(0L)))),
      out(CaseWhen(Seq((GreaterThan(l, l2), l)), Some(l2))),
      out(If(IsNull(l), l2, l))), withLong).get
    assert(compiled.outputs.asScala.toSeq === Seq(
      new IRGreatest(longCol, longCol2),
      new IRLeast(longCol, longSlot(0)),
      new IfElse(new Compare(CompareOp.GT, longCol, longCol2), longCol, longCol2),
      new IfElse(new IRNot(new IRIsNotNull(longCol)), longCol2, longCol)))
    assert(compiled.outputTypes.asScala.toSeq === Seq(LongType, LongType, LongType, LongType))
    assert(compiled.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    val validity = VarkaExpressionCompiler.compilePredicate(
      And(IsNotNull(l), Not(IsNull(dt))), withLong, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).get.fused
    assert(validity.outputs.asScala.toSeq === Seq(new IRAnd(new IRIsNotNull(longCol),
      new IRNot(new IRNot(new IRIsNotNull(longCol2))))))
  }

  test("TIME literals take a long slot, a widening precision cast is the child, a narrowing " +
      "one truncates") {
    // 12:34:56.789 as nanoseconds of day; type coercion casts the TIME(3) column up to the
    // literal's TIME(6) before comparing, and that cast returns its operand unchanged.
    val nanos = ((12L * 3600 + 34 * 60 + 56) * 1000000000L) + 789000000L
    val widened = VarkaExpressionCompiler.compilePredicate(
      LessThan(Cast(t3, TimeType(6)), Literal(nanos, TimeType(6))), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get.fused
    assert(widened.outputs.asScala.toSeq === Seq(new Compare(CompareOp.LT, longCol, longSlot(0))))
    assert(widened.longLiterals.asScala.toSeq === Seq(nanos))
    assert(widened.inputOrdinals.asScala.toSeq === Seq(7))
    val narrowed = VarkaExpressionCompiler.compilePredicate(
      LessThan(Cast(t6, TimeType(3)), Literal(nanos, TimeType(3))), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get.fused
    def millis(slot: Int): VarkaVectorIR = new IntArith(IntOp.MUL, Overflow.WRAP,
      new ConstDivide(longCol, 1000000L, nanosPerDay), longSlot(slot))
    assert(narrowed.outputs.asScala.toSeq ===
      Seq(new Compare(CompareOp.LT, millis(0), longSlot(1))))
    assert(narrowed.longLiterals.asScala.toSeq === Seq(1000000L, nanos))
    assert(narrowed.inputOrdinals.asScala.toSeq === Seq(8))
    val greatest = out(Greatest(Seq(Cast(t6, TimeType(3)), t3)))
    val alone = VarkaExpressionCompiler.compile(Seq(greatest), withLong).get
    assert(alone.outputTypes.asScala.toSeq === Seq(TimeType(3)))
    assert(alone.longLiterals.asScala.toSeq === Seq(1000000L))
    // Beside an entry on the int lane it takes a kernel of its own, and nothing declines.
    val mixed = VarkaExpressionCompiler.compilePartial(
      Seq(out(DateAdd(d, Literal(1))), greatest), withLong).get
    assert(mixed.specs.asScala.toSeq === Seq(new FusedOutput(0), new KernelOutput(1, 0)))
    assert(mixed.declines.isEmpty)
  }

  test("a day-time interval literal of a narrower unit reaches the column through the cast " +
      "type coercion inserts; a coarser end field truncates") {
    // What the analyzer builds for `dt < INTERVAL '0' SECOND` before the optimizer folds it:
    // the SECOND-typed literal cast up to the column's DAY TO SECOND, which keeps the
    // microseconds whole. The coverage suite compiles the analyzed form, so this is the shape
    // that decides whether the row counts as covered.
    val second = DayTimeIntervalType(DayTimeIntervalType.SECOND, DayTimeIntervalType.SECOND)
    val widened = VarkaExpressionCompiler.compilePredicate(
      LessThan(dt, Cast(Literal(0L, second), DayTimeIntervalType())), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get.fused
    assert(widened.outputs.asScala.toSeq === Seq(new Compare(CompareOp.LT, longCol, longSlot(0))))
    assert(widened.longLiterals.asScala.toSeq === Seq(0L))
    val coarser = DayTimeIntervalType(DayTimeIntervalType.DAY, DayTimeIntervalType.MINUTE)
    // `micros - micros % MINUTE`: the whole days, then the whole minutes of the rest.
    val truncated = VarkaExpressionCompiler.compile(Seq(out(Cast(dt, coarser))), withLong).get
    assert(truncated.outputTypes.asScala.toSeq === Seq(coarser))
    truncated.outputs.asScala.head match {
      case sum: IntArith =>
        assert((sum.op, sum.mode, sum.laneType) === ((IntOp.ADD, Overflow.WRAP, LaneType.LONG)))
      case other => fail(s"not a sum of the days and the minutes: $other")
    }
    val factors = truncated.longLiterals.asScala.map(_.longValue).toSet
    assert(factors(MICROS_PER_DAY) && factors(MICROS_PER_MINUTE), factors)
    // A cast to the column's own type is Spark's identity, never a truncation.
    val hours = AttributeReference("h", DayTimeIntervalType(DayTimeIntervalType.HOUR))()
    val same = VarkaExpressionCompiler.compile(
      Seq(out(Cast(hours, hours.dataType))), withLong :+ hours).get
    assert(same.outputs.asScala.toSeq === Seq(new ColumnRef(0, LaneType.LONG)))
  }

  test("a zoned timestamp column fuses at the long lane, as an NTZ one does") {
    // Both timestamp types are read on the long lane (VARKA-338, VARKA-656): a comparison and a
    // greatest of each fuse into a kernel driven at the long lane.
    for ((column, literal) <- Seq(ts -> Literal(0L, TimestampType),
        ntz -> Literal(0L, TimestampNTZType))) {
      val predicate = VarkaExpressionCompiler.compilePredicate(
        GreaterThan(column, literal), withLong, VarkaEmitOptions.DEFAULTS,
          VarkaAdmission.NO_HOST_REFUSAL).get
      assert(predicate.specs.asScala.toSeq.map(_.fused) === Seq(true), column)
      assert(predicate.fused.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG, column)
      val projection = VarkaExpressionCompiler.compilePartial(
        Seq(out(Greatest(Seq(column, column)))), withLong).get
      assert(projection.specs.asScala.toSeq === Seq(new FusedOutput(0)), column)
      assert(projection.fused.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG, column)
    }
  }

  test("the identity cast of a TIMESTAMP is its child") {
    // Built by hand, since the resolver and the optimizer strip it. With no arm for it the
    // entry would decline naming the cast.
    val cast = VarkaExpressionCompiler.compilePartial(
      Seq(out(Greatest(Seq(Cast(ts, TimestampType), ts)))), withLong).get
    assert(cast.specs.asScala.toSeq === Seq(new FusedOutput(0)))
    val plain = VarkaExpressionCompiler.compilePartial(
      Seq(out(Greatest(Seq(ts, ts)))), withLong).get
    assert(cast.fused.outputs.asScala.toSeq === plain.fused.outputs.asScala.toSeq)
  }

  test("a TIMESTAMP beside a TIMESTAMP_NTZ reaches the compiler under a cast of the " +
      "TIMESTAMP_NTZ side") {
    VarkaSqlResolve.resolveAsWritten(LessThan(ts, ntz), withLong) match {
      case LessThan(left, c: Cast) =>
        assert(left === ts)
        assert(c.child === ntz)
        assert(c.dataType === TimestampType)
      case other => fail(s"expected a cast of the TIMESTAMP_NTZ side, got $other")
    }
  }

  test("a month shift of a TIMESTAMP_NTZ's date fuses beside its fields, over the guarded date") {
    // The date of an NTZ value under a calendar node is held to `ntzDay`'s range (VARKA-340), and
    // a month shift reads it as a field does (VARKA-339): both outputs fuse.
    val date = Cast(ntz, DateType)
    for (shift <- Seq(AddMonths(date, i),
        DateAddYMInterval(date, Literal.create(2, YearMonthIntervalType())))) {
      val mixed = VarkaExpressionCompiler.compilePartial(
        Seq(out(Year(date)), out(shift)), withLong).get
      assert(mixed.specs.asScala.toSeq === Seq(new FusedOutput(0), new FusedOutput(1)), shift)
    }
  }

  test("a projection that mixes lanes fuses each lane in a kernel of its own") {
    // VARKA-480: an entry no lane beside the others serves, which plans alone, is set aside for
    // another kernel as an entry over the budgets is, rather than left to the row engine.
    val entries =
      Seq(out(Greatest(Seq(d, d2))), out(Greatest(Seq(l, l2))), out(DateAdd(d, Literal(1))))
    val partial = VarkaExpressionCompiler.compilePartial(entries, withLong).get
    assert(partial.specs.asScala.toSeq === Seq(new FusedOutput(0), new KernelOutput(1, 0),
        new FusedOutput(1)))
    assert(partial.declines.isEmpty)
    // The first kernel holds nothing of the long entry: no long literal, no long input.
    assert(partial.fused.longLiterals.asScala.toSeq === Nil)
    assert(partial.fused.inputOrdinals.asScala.toSeq === Seq(0, 1))
    assert(partial.fused.lane(VarkaEmitOptions.DEFAULTS) === LaneType.INT)
    assert(partial.more.asScala.map(_.lane(VarkaEmitOptions.DEFAULTS)) === Seq(LaneType.LONG))
    // The first entry fixes the first kernel's lane, whichever lane it is.
    val longFirst = VarkaExpressionCompiler.compilePartial(
      Seq(out(Greatest(Seq(l, Literal(3L)))), out(Greatest(Seq(d, d2)))), withLong).get
    assert(longFirst.specs.asScala.toSeq === Seq(new FusedOutput(0), new KernelOutput(1, 0)))
    assert(longFirst.fused.literals.asScala.toSeq === Nil)
    assert(longFirst.fused.longLiterals.asScala.toSeq === Seq(3L))
    // With one kernel only, the entry the first lane does not serve is the row engine's, and its
    // reason names the lanes.
    val single = VarkaExpressionCompiler.compilePartial(entries, withLong,
      VarkaEmitOptions.DEFAULTS.withSeveralKernels(false)).get
    assert(single.specs.asScala.toSeq === Seq(new FusedOutput(0), VarkaOutputSpec.RESIDUAL,
        new FusedOutput(1)))
    assert(single.declines.asScala(1).reason === laneReason)
  }

  test("a predicate that mixes lanes fuses every conjunct on the long lane, the int ones widened") {
    // VARKA-28: an int comparison keeps its answer with both operands widened, so conjuncts of
    // the two lanes meet on the long one rather than leaving one lane to the row engine.
    val predicate = VarkaExpressionCompiler.compilePredicate(
      And(And(GreaterThan(d, d2), GreaterThan(l, l2)), LessThan(d, d2)), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.toSeq.map(_.fused) === Seq(true, true, true))
    assert(predicate.fused.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    assert(predicate.fused.inputOrdinals.asScala.toSeq === Seq(0, 1, 5, 6))
  }

  test("a boolean expression is an output over its condition, and declines with its reason") {
    // VARKA-27 2.3: a BOOLEAN root is compiled as a condition and wrapped, so the condition's
    // own reason is the entry's when it declines.
    val s = AttributeReference("s", StringType)()
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(And(LessThan(d, d2), IsNotNull(i))), out(EqualTo(Upper(s), Upper(s))),
        out(DateAdd(d, Literal(1)))), s +: childOutput).get
    assert(partial.specs.asScala.toSeq === Seq(new FusedOutput(0), VarkaOutputSpec.RESIDUAL,
      new FusedOutput(1)))
    assert(partial.fused.outputs.asScala.head.isInstanceOf[BoolOutput])
    assert(partial.fused.outputTypes.asScala.head === BooleanType)
    val condReason = VarkaExpressionCompiler.explainPredicate(
      EqualTo(Upper(s), Upper(s)), s +: childOutput, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).asScala.flatMap(_.decline.toScala)
    assert(partial.declines.asScala(1).reason === condReason.head.reason)
    // A bare boolean column forwards, beside a fused entry, as any column does.
    val b = AttributeReference("b", BooleanType)()
    val forwarded = VarkaExpressionCompiler.compilePartial(
      Seq(out(b), out(Not(b))), b +: childOutput).get
    assert(forwarded.specs.asScala.toSeq === Seq(new ForwardedOutput(0), new FusedOutput(0)))
  }

  test("an int condition beside long values takes a kernel of its own") {
    // The existing lane rule (VARKA-480), with no new one: the long entry fixes the first
    // kernel's lane, and the int comparison output plans alone on the int lane.
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(Greatest(Seq(l, l2))), out(LessThan(d, d2))), withLong).get
    assert(partial.specs.asScala.toSeq === Seq(new FusedOutput(0), new KernelOutput(1, 0)))
    assert(partial.fused.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    assert(partial.more.asScala.map(_.lane(VarkaEmitOptions.DEFAULTS)) === Seq(LaneType.INT))
    assert(partial.more.asScala.head.outputs.asScala.head.isInstanceOf[BoolOutput])
    // A long condition beside long values shares their kernel.
    val shared = VarkaExpressionCompiler.compilePartial(
      Seq(out(Greatest(Seq(l, l2))), out(LessThan(l, l2))), withLong).get
    assert(shared.specs.asScala.toSeq === Seq(new FusedOutput(0), new FusedOutput(1)))
  }

  test("a CASE whose condition and branches disagree on lane declines with the lane reason") {
    // `CASE WHEN l > 0 THEN d ELSE d2` type-checks: the condition is on the long lane and the
    // branches on the int one, and the blend's constructor would refuse the mix. The compiler
    // asks first and records the reason instead of throwing.
    val partial = VarkaExpressionCompiler.compilePartial(
      Seq(out(DateAdd(d, Literal(1))), out(If(GreaterThan(l, Literal(0L)), d, d2))), withLong).get
    assert(partial.specs.asScala.toSeq === Seq(new FusedOutput(0), VarkaOutputSpec.RESIDUAL))
    assert(partial.declines.asScala(1).reason ===
      "one kernel holds one lane, and this mixes the LONG and INT lanes")
    // A disjunction meets on the long lane, its int comparison widened (VARKA-28).
    val orMix = VarkaExpressionCompiler.compilePredicate(
      Or(GreaterThan(l, Literal(0L)), GreaterThan(d, d2)), withLong, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL).toScala
    assert(orMix.exists(_.fused.lane(VarkaEmitOptions.DEFAULTS) == LaneType.LONG))
  }

  /** The fused outputs of `es` compiled over the long-lane columns. */
  private def longOutputs(es: Expression*): Seq[VarkaVectorIR] =
    VarkaExpressionCompiler.compile(es.map(out), withLong).get.outputs.asScala.toSeq

  test("bigint +, - and * take Spark's three modes on the long lane (VARKA-104)") {
    val modes = Seq(EvalMode.LEGACY -> Overflow.WRAP, EvalMode.ANSI -> Overflow.FAIL,
      EvalMode.TRY -> Overflow.NULL)
    for ((mode, overflow) <- modes) {
      withClue(mode) {
        assert(longOutputs(Add(l, l2, mode), Subtract(l, l2, mode)) === Seq(
          new IntArith(IntOp.ADD, overflow, longCol, longCol2),
          new IntArith(IntOp.SUB, overflow, longCol, longCol2)))
      }
    }
    // A bare bigint column is unbounded, so a literal operand leaves the check where it is:
    // `Long.MaxValue + 1` overflows.
    assert(longOutputs(Add(l, Literal(1L), EvalMode.ANSI)) === Seq(
      new IntArith(IntOp.ADD, Overflow.FAIL, longCol, longSlot(0))))
    assert(longOutputs(Multiply(l, l2, EvalMode.LEGACY)) === Seq(
      new IntArith(IntOp.MUL, Overflow.WRAP, longCol, longCol2)))
  }

  test("the long lattice takes a check off only where every leaf is bounded") {
    // A widened int is within the int range, so a sum with a literal and a product with one
    // below 2^32 cannot leave the long: both emit wrapping. The same sum over a bigint column
    // keeps its check (above), and so does a product whose factor can reach 2^63.
    val widened = new WidenLane(new ColumnRef(0))
    assert(longOutputs(Add(Cast(i, LongType), Literal(1L), EvalMode.ANSI)) === Seq(
      new IntArith(IntOp.ADD, Overflow.WRAP, widened, longSlot(0))))
    assert(longOutputs(Multiply(Cast(i, LongType), Literal(1000L), EvalMode.ANSI)) === Seq(
      new IntArith(IntOp.MUL, Overflow.WRAP, widened, longSlot(0))))
    assert(longOutputs(Multiply(Cast(i, LongType), Cast(i, LongType), EvalMode.TRY)) === Seq(
      new IntArith(IntOp.MUL, Overflow.WRAP, widened, widened)))
    assert(declineReason(Multiply(Cast(i, LongType), Literal(1L << 33), EvalMode.ANSI),
      withLong) === "checked bigint multiply whose operands do not rule out overflow (row " +
      "104's 128-bit product, VARKA-104.md 3.3)")
    for (mode <- Seq(EvalMode.ANSI, EvalMode.TRY)) {
      assert(declineReason(Multiply(l, Literal(3L), mode), withLong).startsWith(
        "checked bigint multiply"), mode)
    }
    // A long literal is read from the long table, not through the int one at the same index:
    // `i + 1` takes int slot 0 for its 1, and `l2`'s product with 5000000000 is unbounded.
    val mixed = VarkaExpressionCompiler.compilePartial(Seq(
      out(Cast(Add(i, Literal(1), EvalMode.LEGACY), LongType)),
      out(Multiply(Cast(i, LongType), Literal(5000000000L), EvalMode.ANSI))), withLong).get
    assert(mixed.declines.asScala(1).reason.startsWith("checked bigint multiply"))
  }

  test("bigint negation and abs check Long.MinValue under ANSI and wrap under LEGACY") {
    assert(longOutputs(UnaryMinus(l, failOnError = true), Abs(l, failOnError = true)) === Seq(
      new IntNeg(Overflow.FAIL, longCol), new IntNeg(Overflow.FAIL, longCol, true)))
    assert(longOutputs(UnaryMinus(l, failOnError = false), Abs(l, failOnError = false)) === Seq(
      new IntNeg(Overflow.WRAP, longCol), new IntNeg(Overflow.WRAP, longCol, true)))
    // A widened int never reaches Long.MinValue.
    assert(longOutputs(UnaryMinus(Cast(i, LongType), failOnError = true)) === Seq(
      new IntNeg(Overflow.WRAP, new WidenLane(new ColumnRef(0)))))
  }

  test("try_abs and try_negative null the lane's minimum under a wrapping node") {
    // `AbsOrNull` and `NegateOrNull` are NULL on the one value whose negation overflows
    // (VARKA-779): a NULL range guard over everything above it, and the plain operation over the
    // guarded value, which wraps and never meets the minimum. Every lane has its own minimum.
    def compiled(e: Expression, attrs: Seq[Attribute]): VarkaVectorIR =
      VarkaExpressionCompiler.compile(Seq(out(e)), attrs).get.outputs.asScala.head
    def assertGuarded(node: VarkaVectorIR, abs: Boolean, above: Long): Unit = node match {
      case n: IntNeg =>
        assert(n.mode === Overflow.WRAP && n.abs === abs, node)
        n.child match {
          case g: GuardedRange =>
            assert(g.mode === Overflow.NULL && g.lo === above && g.hi === -above, node)
          case other => fail(s"expected a NULL guard under $node, found $other")
        }
      case other => fail(s"expected a negation, found $other")
    }
    val cases: Seq[(Attribute, Seq[Attribute], Long)] = Seq(
      (by, withLong, Byte.MinValue + 1L), (sh, withLong, Short.MinValue + 1L),
      (i, withLong, Int.MinValue + 1L), (l, withLong, Long.MinValue + 1L),
      (ymm, withIntervals, Int.MinValue + 1L), (dt, withLong, Long.MinValue + 1L))
    for ((c, attrs, above) <- cases) {
      assertGuarded(compiled(AbsOrNull(c), attrs), abs = true, above)
      assertGuarded(compiled(NegateOrNull(c), attrs), abs = false, above)
    }
    // The SQL functions are RuntimeReplaceable, and compile as what they are replaced with.
    assertGuarded(compiled(new TryAbs(i), withLong), abs = true, Int.MinValue + 1L)
    assertGuarded(compiled(new TryNegative(l), withLong), abs = false, Long.MinValue + 1L)
    // A bounded operand takes the guard off, as it takes the ANSI check off `-x`: a year is far
    // from `Int.MinValue`.
    compiled(NegateOrNull(Year(d)), childOutput) match {
      case n: IntNeg => assert(n.mode === Overflow.WRAP && !n.child.isInstanceOf[GuardedRange], n)
      case other => fail(s"expected a negation, found $other")
    }
    // The 64-bit guard declines on a two-lane host as every checked 64-bit form does; the narrow
    // and int lanes' guards do not.
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def reasons(e: Expression): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), withLong, VarkaEmitOptions.DEFAULTS,
        twoLane).asScala.values.map(_.reason).toSeq
    for (e <- Seq(AbsOrNull(l), NegateOrNull(l), AbsOrNull(dt), NegateOrNull(dt))) {
      assert(reasons(e) === Seq(VarkaKernelPlan.TWO_LANE_CHECK_REASON), e)
    }
    for (e <- Seq(AbsOrNull(by), NegateOrNull(sh), AbsOrNull(i))) {
      assert(reasons(e).isEmpty, e)
    }
  }

  test("a checked int multiply fuses on a two-lane host, in an int kernel and a widened one") {
    // Its overflow mask is an int-lane one. In a kernel driven at the long lane the mask joins
    // that lane's, as a checked int add's does, which the plan does not refuse either: only the
    // families measured slower at two lanes are declined (VARKA-612, VARKA-95.md 10).
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def widened(e: Expression): Expression = Add(Cast(e, LongType), l, EvalMode.LEGACY)
    val product = Multiply(i, i, EvalMode.ANSI)
    for (e <- Seq(product, Multiply(i, i, EvalMode.TRY), widened(product),
        widened(Add(i, i, EvalMode.ANSI)))) {
      assert(VarkaExpressionCompiler.declines(Seq(out(e)), withLong, VarkaEmitOptions.DEFAULTS,
        twoLane).isEmpty, e)
    }
  }

  test("a checked bigint operation declines on a two-lane host, its wrapping forms fuse there") {
    // The overflow test is a long-lane mask, which C2 does not lower at two 64-bit lanes, so on
    // such a host (the setting row 503 keys its filter refusal on) the checked forms stay on the
    // row path. What the lattice demoted to WRAP and every LEGACY form make no such mask.
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), withLong, VarkaEmitOptions.DEFAULTS,
        admission).asScala.values.map(_.reason).toSeq
    val checked = Seq(Add(l, l2, EvalMode.ANSI), Add(l, l2, EvalMode.TRY),
      Subtract(l, l2, EvalMode.ANSI), UnaryMinus(l, failOnError = true),
      Abs(l, failOnError = true))
    for (e <- checked) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_CHECK_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    val wrapping = Seq(Add(l, l2, EvalMode.LEGACY), Abs(l, failOnError = false),
      Add(Cast(i, LongType), Literal(1L), EvalMode.ANSI))
    for (e <- wrapping) {
      assert(reasons(e, twoLane).isEmpty, e)
    }
    // The day-time interval forms the 128-bit baseline measured slower than the row path decline
    // the same way (VARKA-612); the negation by VarkaTwoLaneForms' reason, and TIMESTAMP_NTZ's
    // checked difference (row 339), the same long-lane check under another type, keeps fusing.
    val measured = Seq(Add(dt, dt), Subtract(dt, dt), Abs(dt), MultiplyDTInterval(dt, Literal(3)))
    for (e <- measured) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_CHECK_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    assert(reasons(UnaryMinus(dt), twoLane) === Seq(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON))
    assert(reasons(UnaryMinus(dt), VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
    assert(reasons(SubtractTimestamps(ntz, ntz), twoLane).isEmpty)
    // A product by one is its operand, whose unmeasured check is not the product's to decline.
    assert(reasons(MultiplyDTInterval(SubtractTimestamps(ntz, ntz), Literal(1)), twoLane).isEmpty)
  }

  test("a day-time quotient by a divisor that is not a power of two and " +
      "make_timestamp_ntz over a date decline on a two-lane host") {
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), withLong, VarkaEmitOptions.DEFAULTS,
        admission).asScala.values.map(_.reason).toSeq
    def dec(v: String): Literal = Literal(BigDecimal(v))
    // A divisor, integral or decimal, whose reciprocal in lowest terms has a denominator that
    // is not a power of two divides by a long constant twice: 1 / 24.0 is 1 / 24, 1 / 1.5 is
    // 2 / 3 and 1 / 2.5 is 2 / 5.
    val divides = Seq(DivideDTInterval(dt, Literal(24)),
      DivideDTInterval(dt, Literal(-24.toShort)), DivideDTInterval(dt, Literal(3)),
      DivideDTInterval(dt, Literal(86400000000L)), DivideDTInterval(dt, dec("24.0")),
      DivideDTInterval(dt, dec("1.5")), DivideDTInterval(dt, dec("2.5")))
    for (e <- divides) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    // A power of two, one among them and 1 / 2.0 = 1 / 2, divides once; the products are
    // twoLaneMeasured's. All fuse.
    val fused = Seq(DivideDTInterval(dt, Literal(1)), DivideDTInterval(dt, Literal(2)),
      DivideDTInterval(dt, Literal(-1024.toShort)), DivideDTInterval(dt, dec("2.0")),
      DivideDTInterval(dt, dec("-4.00")), MultiplyDTInterval(dt, dec("1.5")),
      MultiplyDTInterval(dt, Literal(1)))
    for (e <- fused) {
      assert(reasons(e, twoLane).isEmpty, e)
    }
    // A divisor that does not divide a day is guarded, as a BIGINT dividend is.
    for (e <- Seq(DivideDTInterval(dt, Literal(7)), DivideDTInterval(dt, dec("1.3")))) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_BIGINT_DIVIDE_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    // A column divisor tests for zero; that reason comes before the emit level's.
    val cents = Cast(i, DecimalType(12, 2))
    for (e <- Seq(DivideDTInterval(dt, i), DivideDTInterval(dt, cents),
        IntegralDivide(dt, dt, EvalMode.ANSI))) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_BIGINT_COLUMN_DIVIDE_REASON), e)
    }
    // The least long keeps its own reason at both widths.
    val least = DivideDTInterval(dt, Literal(Long.MinValue))
    val leastReason = reasons(least, VarkaAdmission.NO_HOST_REFUSAL)
    assert(leastReason.size === 1 && reasons(least, twoLane) === leastReason)
    // Over -1 the checked negation, which no run timed, fuses at both; its try_ form is guarded.
    // Over 0.5 the kernel is dt * 2's.
    assert(reasons(DivideDTInterval(dt, Literal(-1)), twoLane).isEmpty)
    for (e <- Seq(DivideDTInterval(dt, Literal(-1), nullOnError = true),
        DivideDTInterval(dt, dec("0.5")), MultiplyDTInterval(dt, Literal(2)))) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_CHECK_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    val column = MakeTimestampNTZ(d, t6)
    assert(reasons(column, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON))
    assert(reasons(column, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
    // The form a rewritten CAST(time AS TIMESTAMP_NTZ) takes, with a date literal, is one of
    // VarkaTwoLaneForms. A literal day whose midnight is not a long keeps its own reason at both.
    val literal = MakeTimestampNTZ(Literal.create(18000, DateType), t6)
    assert(reasons(literal, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON))
    assert(reasons(literal, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
    val outOfRange = MakeTimestampNTZ(Literal.create(Int.MaxValue, DateType), t6)
    val old = reasons(outOfRange, VarkaAdmission.NO_HOST_REFUSAL)
    assert(old.size === 1 && reasons(outOfRange, twoLane) === old)
    assert(old.head != VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON)
  }

  test("a truncated NTZ-to-TIME cast declines on a two-lane host, the untruncated forms fuse") {
    // Below the microsecond the cast adds a second long constant division, which at two long
    // lanes lowers to the conversion form and ran slower than the row path (VARKA-709). At and
    // above the microsecond the truncation adds no division, so those forms fuse at every width.
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), withLong, VarkaEmitOptions.DEFAULTS,
        admission).asScala.values.map(_.reason).toSeq
    // The cast through a finer TIME is the same kernel.
    for (e <- Seq(Cast(ntz, TimeType(3)), Cast(ntz, TimeType(0)),
        Cast(Cast(ntz, TimeType(6)), TimeType(3)))) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_NTZ_TIME_TRUNCATE_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    for (e <- Seq(Cast(ntz, TimeType()), Cast(ntz, TimeType(6)), Cast(t6, TimeType(3)))) {
      assert(reasons(e, twoLane).isEmpty, e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
  }

  test("a day-time interval cast to BIGINT declines at a sub-day end field on a two-lane host") {
    // A sub-day end field guards its dividend to 2^52 microseconds before the constant division,
    // and that guard's long-lane mask runs the Vector API's Java fallback at two lanes, where
    // the cast ran slower than the row path, 0.60x and 0.50x (VARKA-729). The DAY end divides
    // exactly with no guard, which measured a win there (VARKA-709), and keeps fusing.
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    val dts = Seq(
      DayTimeIntervalType(DayTimeIntervalType.DAY, DayTimeIntervalType.SECOND),
      DayTimeIntervalType(DayTimeIntervalType.DAY, DayTimeIntervalType.HOUR),
      DayTimeIntervalType(DayTimeIntervalType.DAY, DayTimeIntervalType.MINUTE),
      DayTimeIntervalType(DayTimeIntervalType.HOUR),
      DayTimeIntervalType(DayTimeIntervalType.MINUTE, DayTimeIntervalType.SECOND),
      DayTimeIntervalType(DayTimeIntervalType.MINUTE),
      DayTimeIntervalType(DayTimeIntervalType.SECOND))
      .zipWithIndex.map { case (t, k) => AttributeReference("dtx" + k, t)() }
    val dayEnd = AttributeReference("dt_day",
      DayTimeIntervalType(DayTimeIntervalType.DAY))()
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), (withLong ++ dts) :+ dayEnd,
        VarkaEmitOptions.DEFAULTS, admission).asScala.values.map(_.reason).toSeq
    for (a <- dts) {
      val e = Cast(a, LongType)
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_DAY_TIME_CAST_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    // The narrower targets read the same quotient and add their own range guard: INT and SMALLINT
    // are of VarkaTwoLaneForms, and TINYINT, which no run timed, fuses at both widths.
    for (target <- Seq(IntegerType, ShortType, ByteType)) {
      val e = Cast(dts.head, target)
      assert(reasons(e, twoLane) === (if (target == ByteType) Nil
        else Seq(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON)), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    val day = Cast(dayEnd, LongType)
    assert(reasons(day, twoLane).isEmpty)
    assert(reasons(day, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
  }

  test("a day-time interval cast to an HOUR or MINUTE end declines on a two-lane host, a DAY " +
      "end and the identities fuse") {
    // The two finer ends divide by a long constant twice, the pattern measured slower than the
    // row path there (VARKA-710).
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def reasons(to: DayTimeIntervalType, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(Cast(dt, to))), withLong,
        VarkaEmitOptions.DEFAULTS, admission).asScala.values.map(_.reason).toSeq
    import DayTimeIntervalType.{DAY, HOUR, MINUTE, SECOND}
    for (to <- Seq(DayTimeIntervalType(DAY, HOUR), DayTimeIntervalType(HOUR),
        DayTimeIntervalType(DAY, MINUTE), DayTimeIntervalType(MINUTE))) {
      assert(reasons(to, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_DAY_TIME_TRUNCATE_REASON), to)
      assert(reasons(to, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, to)
    }
    for (to <- Seq(DayTimeIntervalType(DAY), DayTimeIntervalType(HOUR, SECOND), dt.dataType)) {
      assert(reasons(to.asInstanceOf[DayTimeIntervalType], twoLane).isEmpty, to)
    }
  }

  test("the conversions with the epoch decline on a two-lane host where they hold a 64-bit " +
      "guard, or a division whose conversions fall back; the rest fuse") {
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    val avx512 = VarkaEmitOptions.DEFAULTS.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    val avx2 = VarkaEmitOptions.DEFAULTS.withUseAVX(2)
    val Seq(l, i, s, y, x, f, ts, ntz) = Seq(LongType, IntegerType, ShortType, ByteType,
      DoubleType, FloatType, TimestampType, TimestampNTZType).zipWithIndex.map { case (t, k) =>
        AttributeReference("epoch" + k, t)()
      }
    def reasons(e: Expression, admission: VarkaAdmission, o: VarkaEmitOptions): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), Seq(l, i, s, y, x, f, ts, ntz), o,
        admission).asScala.values.map(_.reason).toSeq
    val guarded =
      Seq(SecondsToTimestamp(l), MillisToTimestamp(l), SecondsToTimestamp(x), SecondsToTimestamp(f))
    val divided = Seq(ts, ntz).flatMap(t => Seq(UnixSeconds(t), UnixMillis(t)))
    // No mask and no division, so two lanes gain as the wider species do.
    val free = Seq(MicrosToTimestamp(l), UnixMicros(ts), UnixMicros(ntz)) ++
      Seq(i, s, y).flatMap(n =>
        Seq(SecondsToTimestamp(n), MillisToTimestamp(n), MicrosToTimestamp(n)))
    for (e <- guarded; o <- Seq(avx2, avx512)) {
      assert(reasons(e, twoLane, o) === Seq(VarkaKernelPlan.TWO_LANE_EPOCH_COUNT_REASON), e)
    }
    for (e <- divided) {
      for (o <- Seq(VarkaEmitOptions.DEFAULTS, avx2)) {
        assert(reasons(e, twoLane, o) === Seq(VarkaKernelPlan.TWO_LANE_EPOCH_UNIT_REASON), e)
      }
      assert(reasons(e, twoLane, avx512).isEmpty, e)
    }
    for (e <- free) assert(reasons(e, twoLane, avx512).isEmpty, e)
    for (e <- guarded ++ divided ++ free) {
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL, avx512).isEmpty, e)
    }
    // At four lanes and no named level the plan refuses a double's conversion to a long.
    val unknown = VarkaEmitOptions.DEFAULTS.withLanesOverride(4)
    for (e <- Seq(SecondsToTimestamp(x), SecondsToTimestamp(f))) {
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL, unknown)
        .exists(_.contains("at an unknown emit level")), e)
    }
  }

  test("timestamp_seconds and timestamp_millis guard a BIGINT count to the exact products and " +
      "no narrower one") {
    val l = AttributeReference("l", LongType)()
    val i = AttributeReference("i", IntegerType)()
    def root(e: Expression): VarkaVectorIR =
      VarkaExpressionCompiler.compile(Seq(out(e)), Seq(l, i), VarkaEmitOptions.DEFAULTS)
        .toScala.getOrElse(fail(s"$e declines")).outputs().get(0)
    for ((e, bound) <- Seq(SecondsToTimestamp(l) -> 9223372036854L,
        MillisToTimestamp(l) -> 9223372036854775L)) {
      root(e) match {
        case m: IntArith =>
          assert(m.op === IntOp.MUL && m.mode === Overflow.WRAP)
          assert(m.left === new GuardedRange(new ColumnRef(0, LaneType.LONG), -bound, bound))
        case other => fail(s"$e compiles to $other")
      }
    }
    for (e <- Seq(SecondsToTimestamp(i), MillisToTimestamp(i))) {
      assert(root(e).asInstanceOf[IntArith].left ===
        new WidenLane(new ColumnRef(0, LaneType.INT), LaneType.LONG), e)
    }
  }

  test("a TIMESTAMP cast to an integral type declines on a two-lane host: the narrower targets " +
      "always, BIGINT where the conversions fall back") {
    // The range guard of a narrower target is a long-lane mask, slow at two long lanes with
    // AVX512DQ too; the BIGINT cast is the division alone, which that feature makes fast.
    val instant = AttributeReference("ts", TimestampType)()
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def reasons(e: Expression, admission: VarkaAdmission,
        options: VarkaEmitOptions = VarkaEmitOptions.DEFAULTS): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), Seq(instant), options,
        admission).asScala.values.map(_.reason).toSeq
    val avx2 = VarkaEmitOptions.DEFAULTS.withUseAVX(2)
    val avx512 = VarkaEmitOptions.DEFAULTS.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    val declined = Seq(VarkaKernelPlan.TWO_LANE_INSTANT_CAST_REASON)
    for (target <- Seq(LongType, IntegerType, ShortType, ByteType)) {
      val e = Cast(instant, target)
      for (o <- Seq(VarkaEmitOptions.DEFAULTS, avx2)) {
        assert(reasons(e, twoLane, o) === declined, e)
      }
      assert(reasons(e, twoLane, avx512) === (if (target == LongType) Nil else declined), e)
      for (o <- Seq(VarkaEmitOptions.DEFAULTS, avx2, avx512)) {
        assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL, o).isEmpty, e)
      }
    }
  }

  test("a BIGINT cast to a TIMESTAMP declines on a two-lane host, for the selects that keep it " +
      "at a long's ends; the narrower types' casts, one multiply, fuse") {
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    for (source <- Seq(LongType, IntegerType, ShortType, ByteType)) {
      val seconds = AttributeReference("s", source)()
      val e = out(Cast(seconds, TimestampType))
      def reasons(admission: VarkaAdmission): Seq[String] = VarkaExpressionCompiler.declines(
        Seq(e), Seq(seconds), VarkaEmitOptions.DEFAULTS, admission).asScala.values
        .map(_.reason).toSeq
      assert(reasons(twoLane) === (if (source == LongType) {
        Seq(VarkaKernelPlan.TWO_LANE_SECONDS_CAST_REASON)
      } else {
        Nil
      }), e)
      assert(reasons(VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
  }

  test("a DOUBLE and a FLOAT cast to a TIMESTAMP decline on a two-lane host in every mode, for " +
      "their guard, and a TIMESTAMP cast to either fuses; an unknown level refuses all") {
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    val instant = AttributeReference("ts", TimestampType)()
    val avx512 = VarkaEmitOptions.DEFAULTS.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    // At two lanes the default form of a double to a long is the scalar one, which needs no level.
    val unknown = VarkaEmitOptions.DEFAULTS.withLanesOverride(4)
    for (floating <- Seq(DoubleType, FloatType); mode <- EvalMode.values) {
      val x = AttributeReference("x", floating)()
      def reasons(e: Expression, admission: VarkaAdmission, o: VarkaEmitOptions): Seq[String] =
        VarkaExpressionCompiler.declines(Seq(out(e)), Seq(instant, x), o, admission)
          .asScala.values.map(_.reason).toSeq
      val into = Cast(x, TimestampType, None, mode)
      val from = Cast(instant, floating, None, mode)
      assert(reasons(into, twoLane, avx512) ===
        Seq(VarkaKernelPlan.TWO_LANE_FLOATING_INSTANT_REASON), into)
      assert(reasons(from, twoLane, avx512).isEmpty, from)
      for (e <- Seq(into, from)) {
        assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL, avx512).isEmpty, e)
        assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL, unknown)
          .exists(_.contains("at an unknown emit level")), e)
      }
    }
  }

  test("the casts between a DECIMAL and a TIMESTAMP decline on a two-lane host, and those " +
      "between a BOOLEAN and a TIMESTAMP fuse; a null test over one that cannot overflow fuses") {
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    val instant = AttributeReference("ts", TimestampType)()
    val x = AttributeReference("x", DecimalType(16, 9))()
    val b = AttributeReference("b", BooleanType)()
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), Seq(instant, x, b), VarkaEmitOptions.DEFAULTS,
        admission).asScala.values.map(_.reason).toSeq
    val targets = Seq(DecimalType(12, 2), DecimalType(18, 6), DecimalType(20, 6),
      DecimalType(38, 10))
    for (e <- Cast(x, TimestampType) +: targets.map(Cast(instant, _))) {
      assert(reasons(e, twoLane) === Seq(VarkaDecimalCompiler.TWO_LANE_READ_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    for (e <- Seq(Cast(instant, BooleanType, None, EvalMode.LEGACY),
        Cast(b, TimestampType, None, EvalMode.LEGACY)); admission <- Seq(twoLane,
        VarkaAdmission.NO_HOST_REFUSAL)) {
      assert(reasons(e, admission).isEmpty, e)
    }
    for (to <- Seq(DecimalType(15, 2), DecimalType(20, 6))) {
      assert(reasons(IsNull(Cast(instant, to)), VarkaAdmission.NO_HOST_REFUSAL).isEmpty, to)
    }
    // One whose guard nulls a lane or fails the batch is left to the row engine.
    assert(reasons(IsNull(Cast(instant, DecimalType(12, 2))), VarkaAdmission.NO_HOST_REFUSAL)
      .nonEmpty)
  }

  test("a DECIMAL cast to a TIMESTAMP declines where its division holds no present-day second") {
    // The types of 16 to 18 digits whose magnitude, shifted by the digits dropped, reaches 2^52.
    val guarded = Set((16, 7)) ++ (7 to 10).map((17, _)) ++ (7 to 13).map((18, _))
    for (p <- 15 to 18; s <- 6 to p) {
      val x = AttributeReference("x", DecimalType(p, s))()
      val reasons = VarkaExpressionCompiler.declines(Seq(out(Cast(x, TimestampType))), Seq(x),
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).asScala.values.map(_.reason)
      assert(reasons.toSeq === (if (guarded((p, s))) {
        Seq(VarkaDecimalCastCompiler.INSTANT_WINDOW_REASON)
      } else {
        Nil
      }), s"DECIMAL($p, $s)")
    }
  }

  test("time_bucket of an NTZ value by two long divisions declines on a two-lane host whose " +
      "conversions fall back") {
    // A width under a day that divides it, or more than one whole day, divides by a long
    // constant twice, which at two long lanes without AVX512DQ ran slower than the row path
    // (VARKA-790). A day and a microsecond divide once or not at all and fuse everywhere, a
    // windowed width is one of VarkaTwoLaneForms, and a host with AVX512DQ (level 3) keeps every
    // kernel at two lanes, 1.6x ahead.
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    def reasons(e: Expression, admission: VarkaAdmission,
        options: VarkaEmitOptions = VarkaEmitOptions.DEFAULTS): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), withLong, options,
        admission).asScala.values.map(_.reason).toSeq
    def bucket(micros: Long): Expression = TimeBucket(
      Literal.create(micros, DayTimeIntervalType()), ntz, Literal.create(0L, TimestampNTZType))
    val minute = 60L * 1000000L
    val day = 24L * 60 * minute
    val avx2 = VarkaEmitOptions.DEFAULTS.withUseAVX(2)
    val avx512 = VarkaEmitOptions.DEFAULTS.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    for (b <- Seq(15 * minute, minute, 1000000L, 2 * day, 7 * day)) {
      // The unknown level, which the session resolves a fallback host at 128 bits to, and level 2.
      for (o <- Seq(VarkaEmitOptions.DEFAULTS, avx2)) {
        assert(reasons(bucket(b), twoLane, o) === Seq(VarkaKernelPlan.TWO_LANE_TIME_BUCKET_REASON),
          b)
      }
      assert(reasons(bucket(b), twoLane, avx512).isEmpty, b)
      assert(reasons(bucket(b), VarkaAdmission.NO_HOST_REFUSAL).isEmpty, b)
      assert(reasons(bucket(b), VarkaAdmission.NO_HOST_REFUSAL, avx2).isEmpty, b)
    }
    val windowed = 7 * minute + 1
    for (b <- Seq(1L, day, windowed)) {
      assert(reasons(bucket(b), twoLane) === (if (b != windowed) Nil
        else Seq(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON)), b)
      assert(reasons(bucket(b), twoLane, avx512).isEmpty, b)
      assert(reasons(bucket(b), VarkaAdmission.NO_HOST_REFUSAL).isEmpty, b)
    }
  }

  test("signum, the ANSI cast of a double to int, ym * x and time_from_seconds(x) decline on a " +
      "two-lane host") {
    // The 128-bit baseline read signum at 0.2 times the row path, the ANSI cast of a DOUBLE to
    // an INT at 0.97 and 0.66 and ym * x at 0.69 and 0.58 (VARKA-798): each is built from
    // double-lane masks, which C2 does not lower at two 64-bit lanes. The others here do not take
    // that reason: the other casts fuse, VarkaTwoLaneForms names ym by a float or a literal and
    // its quotient, and the day-time forms fuse at level 2, which no default session resolves at
    // two lanes.
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    val x = AttributeReference("x", DoubleType)()
    val f = AttributeReference("f", FloatType)()
    val output: Seq[Attribute] = withLong ++ Seq(ymm, ymy, ym, x, f)
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), output, VarkaEmitOptions.DEFAULTS,
        admission).asScala.values.map(_.reason).toSeq
    val signum = org.apache.spark.sql.catalyst.expressions.Signum(x)
    assert(reasons(signum, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_SIGNUM_REASON))
    assert(reasons(signum, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
    val guarded = Seq(Cast(x, IntegerType, None, EvalMode.ANSI),
      Cast(x, ShortType, None, EvalMode.ANSI), MultiplyYMInterval(ym, x))
    for (e <- guarded) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON), e)
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    val kept = Seq(
      Cast(x, IntegerType, None, EvalMode.LEGACY), Cast(x, IntegerType, None, EvalMode.TRY),
      Cast(x, ShortType, None, EvalMode.TRY), Cast(f, IntegerType, None, EvalMode.ANSI),
      MultiplyYMInterval(ym, f), MultiplyYMInterval(ym, Literal(0.5D)), DivideYMInterval(ym, x),
      MultiplyDTInterval(dt, x), DivideDTInterval(dt, x))
    for (e <- kept) {
      assert(!reasons(e, twoLane).contains(VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON), e)
    }
    assert(reasons(Cast(x, IntegerType, None, EvalMode.LEGACY), twoLane).isEmpty)
    // time_from_seconds over a DOUBLE or a FLOAT, widened first: its guard on the seconds and the
    // compare that rounds them are the same masks, and the guard alone read 0.84 and 0.53 times
    // the row path over a DOUBLE at 128 bits (VARKA-796).
    for (arg <- Seq(x, f)) {
      val seconds = org.apache.spark.sql.catalyst.expressions.TimeFromSeconds(arg)
      assert(reasons(seconds, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_TIME_FROM_SECONDS_REASON),
        arg)
      assert(reasons(seconds, VarkaAdmission.NO_HOST_REFUSAL).forall(
        _ != VarkaKernelPlan.TWO_LANE_TIME_FROM_SECONDS_REASON), arg)
    }
  }

  test("floor and ceil of a floating value decline on a two-lane host, in both modes, and " +
      "fuse where the host has lanes") {
    // The 128-bit baseline read floor and ceil of a DOUBLE to BIGINT at 0.8 and 0.9 times the row
    // path under LEGACY and 0.2 under ANSI (VARKA-796): the rint arm's compares and blends, and
    // under ANSI the range guard, are double-lane masks, which C2 does not lower at two 64-bit
    // lanes. A FLOAT is widened to the double lane first, so it takes the same decline. The
    // INT form, which widens to the long lane and read 4.4 to 7.2 times the row path, and the
    // BIGINT form, keep fusing; so does rint, which the bar does not name.
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    val x = AttributeReference("x", DoubleType)()
    val f = AttributeReference("f", FloatType)()
    val output: Seq[Attribute] = withLong ++ Seq(x, f)
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), output, VarkaEmitOptions.DEFAULTS,
        admission).asScala.values.map(_.reason).toSeq
    // The analyzer casts a FLOAT operand to DOUBLE; the bare FLOAT is the form before it.
    val floating = Seq(x, Cast(f, DoubleType), f, Add(x, Literal(1.0D)))
    for (arg <- floating; failOnError <- Seq(false, true);
        e <- Seq(Floor(arg, failOnError), Ceil(arg, failOnError))) {
      assert(reasons(e, twoLane) === Seq(VarkaKernelPlan.TWO_LANE_FLOOR_CEIL_REASON), e)
      assert(!reasons(e, VarkaAdmission.NO_HOST_REFUSAL)
        .contains(VarkaKernelPlan.TWO_LANE_FLOOR_CEIL_REASON), e)
    }
    // Where the host has lanes a DOUBLE fuses whole, in both modes.
    for (failOnError <- Seq(false, true); e <- Seq(Floor(x, failOnError), Ceil(x, failOnError))) {
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
    val kept = Seq(Floor(Cast(i, DoubleType), false), Ceil(Cast(i, DoubleType), true),
      Floor(l, false), Ceil(l, true), Rint(x))
    for (e <- kept) {
      assert(reasons(e, twoLane).isEmpty, e)
    }
  }

  test("dt / x and dt * x decline at emit level 3 on a two-lane host, fuse where it has lanes") {
    // The 128-bit run on the EPYC 9V45, where a default session resolves level 3 and the forms
    // fused whole, read dt / x at 0.4 times the row path (VARKA-798b) and dt * x at 0.6 and 0.4
    // (VARKA-798c). Level 2 at two lanes is an explicit setting and the unknown level is refused
    // by the kernel plan, so neither declines here; a host with more lanes, and a literal or
    // float factor, keep fusing.
    val twoLane = new VarkaAdmission(java.util.Set.of(), true)
    val x = AttributeReference("x", DoubleType)()
    val f = AttributeReference("f", FloatType)()
    val output: Seq[Attribute] = withLong ++ Seq(x, f)
    val level3 = VarkaMatrix.base.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    def reasons(e: Expression, options: VarkaEmitOptions, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), output, options, admission)
        .asScala.values.map(_.reason).toSeq
    val quotient = DivideDTInterval(dt, x)
    assert(reasons(quotient, level3, twoLane) ===
      Seq(VarkaKernelPlan.TWO_LANE_DAY_TIME_QUOTIENT_REASON))
    assert(reasons(quotient, level3, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
    for (options <- Seq(VarkaMatrix.base.withUseAVX(2), VarkaEmitOptions.DEFAULTS)) {
      assert(!reasons(quotient, options, twoLane)
        .contains(VarkaKernelPlan.TWO_LANE_DAY_TIME_QUOTIENT_REASON), s"level ${options.useAVX}")
    }
    val product = MultiplyDTInterval(dt, x)
    assert(reasons(product, level3, twoLane) ===
      Seq(VarkaKernelPlan.TWO_LANE_DAY_TIME_PRODUCT_REASON))
    assert(reasons(product, level3, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
    for (options <- Seq(VarkaMatrix.base.withUseAVX(2), VarkaEmitOptions.DEFAULTS)) {
      assert(!reasons(product, options, twoLane)
        .contains(VarkaKernelPlan.TWO_LANE_DAY_TIME_PRODUCT_REASON), s"level ${options.useAVX}")
    }
    for (e <- Seq(DivideDTInterval(dt, f), DivideDTInterval(dt, Literal(2.5d)),
        MultiplyDTInterval(dt, f), MultiplyDTInterval(dt, Literal(2.5d)))) {
      assert(reasons(e, level3, twoLane).isEmpty, e)
    }
  }

  test("div by a foldable divisor whose fold raises declines instead of failing the compile") {
    // `1 div 0` under ANSI, which ConstantFolding leaves unfolded in a CASE branch: reading it as
    // a literal must not evaluate it into a DIVIDE_BY_ZERO thrown out of the compile.
    val ansi = NumericEvalContext(EvalMode.ANSI)
    val raising = IntegralDivide(Literal(1L), Literal(0L), ansi)
    for (e <- Seq(IntegralDivide(Cast(i, LongType), raising, ansi),
        IntegralDivide(raising, Cast(i, LongType), ansi),
        // A checked exception declines like any other throw.
        IntegralDivide(Cast(i, LongType), Cast(ThrowsChecked(), LongType), ansi))) {
      val declines = VarkaExpressionCompiler.declines(Seq(out(e)), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).asScala
      assert(declines.nonEmpty, e)
    }
  }

  test("a two-lane admission refuses a checked bigint and a decimal boolean in one projection") {
    // The two refusals share the session's one setting but reach the projection compile by two
    // roads: the checked operation through the entry pass's decline sink (VARKA-104), the
    // decimal comparison as a value through the decimal readers' own test (VARKA-597). A LEGACY
    // sum beside them makes neither mask and stays fused.
    val p = AttributeReference("p", DecimalType(10, 2))()
    val p2 = AttributeReference("p2", DecimalType(10, 2))()
    val columns = withLong ++ Seq(p, p2)
    val list = Seq(out(LessThan(p, p2)), out(Add(l, l2, EvalMode.ANSI)),
      out(Add(l, l2, EvalMode.LEGACY)))
    val twoLane = VarkaExpressionCompiler.declines(list, columns, VarkaEmitOptions.DEFAULTS,
      new VarkaAdmission(java.util.Set.of(), true)).asScala.map { case (k, d) =>
        k.intValue -> d.reason }.toMap
    assert(twoLane === Map(0 -> VarkaDecimalCompiler.TWO_LANE_READ_REASON,
      1 -> VarkaKernelPlan.TWO_LANE_CHECK_REASON))
    val partial = VarkaExpressionCompiler.compilePartial(list, columns,
      VarkaEmitOptions.DEFAULTS, new VarkaAdmission(java.util.Set.of(), true)).get
    assert(partial.specs.get(2).isInstanceOf[FusedOutput])
    assert(VarkaExpressionCompiler.declines(list, columns, VarkaEmitOptions.DEFAULTS,
      VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
  }

  test("a decimal cast's value declines on a two-lane host, and fuses elsewhere") {
    // Its decimal load, the division's sign and its guards are long-lane masks and rearranges,
    // which run as the Java fallback at two 64-bit lanes (VARKA-350.md 10.3).
    val x = AttributeReference("x", DecimalType(16, 9))()
    val columns = withLong :+ x
    val casts = Seq(Cast(x, LongType), Cast(x, IntegerType, evalMode = EvalMode.ANSI),
      Cast(Cast(x, DecimalType(10, 2)), LongType))
    for (e <- casts) {
      def reasons(admission: VarkaAdmission): Seq[String] =
        VarkaExpressionCompiler.declines(Seq(out(e)), columns, VarkaEmitOptions.DEFAULTS,
          admission).asScala.values.map(_.reason).toSeq
      assert(reasons(new VarkaAdmission(java.util.Set.of(), true)) ===
        Seq(VarkaDecimalCompiler.TWO_LANE_READ_REASON), e)
      assert(reasons(VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
    }
  }

  test("a cast between a decimal and an interval declines on a two-lane host, past 18 digits and " +
      "at a scale no division is exact for, and fuses elsewhere") {
    val day = DayTimeIntervalType(DayTimeIntervalType.DAY)
    val year = YearMonthIntervalType(YearMonthIntervalType.YEAR)
    val x = AttributeReference("x", DecimalType(18, 9))()
    val y = AttributeReference("y", DecimalType(18, 17))()
    val short = AttributeReference("short", DecimalType(14, 14))()
    val w = AttributeReference("w", DecimalType(20, 2))()
    val dt = AttributeReference("dt", DayTimeIntervalType())()
    val dh = AttributeReference("dh", DayTimeIntervalType(DayTimeIntervalType.HOUR))()
    val columns = withLong ++ Seq(x, y, short, w, dt, dh)
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), columns, VarkaEmitOptions.DEFAULTS,
        admission).asScala.values.map(_.reason).toSeq
    for (e <- Seq(Cast(x, day), Cast(short, day), Cast(short, year), Cast(dt, DecimalType(18, 6)),
        Cast(dt, DecimalType(10, 2)), Cast(dt, DecimalType(38, 10)), Cast(dh, DecimalType(10, 2)),
        Cast(dh, DecimalType(20, 5)))) {
      assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty, e)
      assert(reasons(e, new VarkaAdmission(java.util.Set.of(), true)) ===
        Seq(VarkaDecimalCompiler.TWO_LANE_READ_REASON), e)
    }
    for ((e, reason) <- Seq(
        // Nine factors of five, where a day has eight.
        Cast(x, year) -> "its division by 1000000000 is exact neither",
        Cast(y, day) -> "a cast of a decimal(18,17) to an interval: its division",
        Cast(w, day) -> "a cast of a decimal wider than 18 digits to an interval",
        // A pair of microseconds rounded to fewer than six digits has no form.
        Cast(dt, DecimalType(30, 4)) -> "wider than 18 digits that can round or overflow")) {
      val got = reasons(e, VarkaAdmission.NO_HOST_REFUSAL)
      assert(got.size === 1 && got.head.contains(reason), s"$e: $got")
    }
  }

  test("a value that reads a decimal column declines on a two-lane host, and fuses elsewhere") {
    // VARKA-597. Catches: a reader that forgets the test (the pair's lines fail alone when
    // columnPair does), a decline that reaches a filter, and a host test other than "x86 at
    // two long lanes or fewer" (the Arm line).
    val p = AttributeReference("p", DecimalType(10, 2))()
    val p2 = AttributeReference("p2", DecimalType(10, 2))()
    val w = AttributeReference("w", DecimalType(38, 10))()
    val w2 = AttributeReference("w2", DecimalType(38, 10))()
    val columns = withLong ++ Seq(p, p2, w, w2)
    def reasons(e: Expression, admission: VarkaAdmission): Seq[String] =
      VarkaExpressionCompiler.declines(Seq(out(e)), columns, VarkaEmitOptions.DEFAULTS,
        admission).asScala.values.map(_.reason).toSeq
    val x86 = new VarkaHostIsa.Reading("amd64", "avx, avx2", null, 128)
    val arm = new VarkaHostIsa.Reading("aarch64", "fp, asimd", null, 128)
    def host(reading: VarkaHostIsa.Reading, lanes: Int): VarkaAdmission =
      new VarkaAdmission(java.util.Set.of(),
        VarkaKernelPlan.twoLaneMasksFallBack(reading, lanes))
    val longLane = Seq[Expression](Add(p, p2), Subtract(p, p2), UnaryMinus(p), Abs(p),
      If(LessThan(p, p2), p, p2), Cast(p, DecimalType(18, 4)), LessThan(p, p2),
      Cast(LessThan(p, p2), IntegerType), If(LessThan(p, p2), l, l2), IsNull(p),
      If(IsNotNull(p), l, l2))
    val pair = Seq[Expression](LessThan(w, w2), Cast(LessThan(w, w2), IntegerType),
      UnaryMinus(w), If(LessThan(w, w2), l, l2), IsNull(w))
    // A BIGINT under coercion's cast into the pair is compiled directly by the product's and the
    // sum's operand paths, not by bigintPair, so it needs the readers' test too.
    val bigintOperands = Seq[Expression](
      Multiply(Cast(l, DecimalType(20, 0)), Cast(l2, DecimalType(20, 0))),
      Add(Cast(l, DecimalType(20, 0)), Cast(l2, DecimalType(20, 0))))
    for (e <- longLane ++ pair ++ bigintOperands) {
      withClue(e) {
        assert(reasons(e, host(x86, 2)) === Seq(VarkaDecimalCompiler.TWO_LANE_READ_REASON))
        assert(reasons(e, host(x86, 1)) === Seq(VarkaDecimalCompiler.TWO_LANE_READ_REASON))
        assert(reasons(e, host(x86, 4)).isEmpty)
        assert(reasons(e, host(arm, 2)).isEmpty)
        assert(reasons(e, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
      }
    }
    // No decimal is read: the long lane's own values fuse on every host.
    for (e <- Seq[Expression](Add(l, l2, EvalMode.LEGACY), If(LessThan(l, l2), l, l2),
        LessThan(l, l2), Cast(LessThan(l, l2), IntegerType))) {
      withClue(e)(assert(reasons(e, host(x86, 2)).isEmpty))
    }
    // A filter keeps the root's reason: a predicate's sink does not carry the setting.
    val filter = VarkaExpressionCompiler.explainAndCompilePredicate(LessThan(p, p2), columns,
      VarkaEmitOptions.DEFAULTS, host(x86, 2)).specs.asScala.toSeq
    assert(filter.nonEmpty && filter.forall(s =>
      !s.fused && s.decline.get.reason == VarkaKernelPlan.TWO_LANE_CONDITION_REASON))
  }

  test("a bigint IN beside a date comparison fuses both conjuncts at the long lane") {
    val in = VarkaExpressionCompiler.compilePredicate(
      And(GreaterThan(d, d2), In(l, Seq(Literal(1L), Literal(2L)))), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(in.specs.asScala.forall(_.fused))
    assert(in.fused.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
    assert(in.fused.longLiterals.asScala.toSeq === Seq(1L, 2L))
  }

  test("an IN element folds when it is a constant of the value's type, as coercion's cast is") {
    // `l IN (5000000000, 42)` resolves with the int literal under a cast to BIGINT.
    val folded = VarkaExpressionCompiler.compilePredicate(
      In(l, Seq(Literal(5000000000L), Cast(Literal(42), LongType))), withLong,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    assert(folded.specs.asScala.forall(_.fused))
    assert(folded.fused.longLiterals.asScala.toSeq === Seq(42L, 5000000000L))
    // An element whose evaluation throws - an ANSI cast out of the int range - is not read: the
    // row engine raises it.
    val overflow = Cast(Literal(5000000000L), IntegerType, None, EvalMode.ANSI)
    assert(declineReason(If(In(i, Seq(Literal(1), overflow)), d, d2)) ===
      "IN list has a null or non-literal element")
    // An element that is no constant stays declined.
    assert(declineReason(If(In(i, Seq(Literal(1), Add(i, Literal(1)))), d, d2)) ===
      "IN list has a null or non-literal element")
    // A checked exception out of an element's evaluation declines the list like any other throw.
    assert(declineReason(If(In(i, Seq(Literal(1), ThrowsChecked())), d, d2)) ===
      "IN list has a null or non-literal element")
  }

  test("a count, width, origin or scale whose evaluation throws a checked exception declines") {
    import org.apache.spark.sql.catalyst.expressions.TimestampAdd
    // ConstantFolding leaves such a count or origin in a CASE branch, which may run without
    // reaching it. Spark evaluates a width and a scale in planning too, so for those the test
    // holds the decline alone.
    val zone = Some("America/Los_Angeles")
    val origin = Literal.create(0L, TimestampNTZType)
    val day = Literal.create(24L * 60 * 60 * 1000000L, DayTimeIntervalType())
    val month = Literal.create(1, YearMonthIntervalType())
    for (e <- Seq(TimestampAdd("HOUR", ThrowsChecked(LongType), ntz),
        TimestampAdd("MONTH", ThrowsChecked(LongType), ntz),
        TimeBucket(ThrowsChecked(DayTimeIntervalType()), ntz, origin),
        TimeBucket(ThrowsChecked(YearMonthIntervalType()), ntz, origin),
        TimeBucket(day, ntz, ThrowsChecked(TimestampNTZType)),
        TimeBucket(month, ntz, ThrowsChecked(TimestampNTZType)),
        TimestampAdd("DAY", ThrowsChecked(LongType), ts, zone),
        TimestampAdd("MONTH", ThrowsChecked(LongType), ts, zone),
        TimeBucket(ThrowsChecked(DayTimeIntervalType()), ts, Literal.create(0L, TimestampType),
          zone),
        TimeBucket(day, ts, ThrowsChecked(TimestampType), zone))) {
      val reason = declineReason(e, withLong)
      assert(reason.contains("folds to null or raises"), s"$e: $reason")
    }
    val dbl = AttributeReference("dbl", DoubleType)()
    for (e <- Seq(Round(i, ThrowsChecked(), false), Round(dbl, ThrowsChecked(), false))) {
      val reason = declineReason(e, withLong :+ dbl)
      assert(reason === "a scale whose evaluation fails", e)
    }
  }

  // --- VARKA-169: the emitter's size decline, taken at plan time -------------------------------

  /** A balanced `greatest` over `add_months(d, lo..hi)`: one output, as heavy as it is wide. */
  private def heavy(lo: Int, hi: Int): Expression =
    if (lo == hi) AddMonths(d, Literal(lo))
    else Greatest(Seq(heavy(lo, (lo + hi) / 2), heavy((lo + hi) / 2 + 1, hi)))

  /** The largest method of the kernel `fused` makes under `budget`, measured from its bytes. */
  private def largestMethod(fused: CompiledVarkaProjection, budget: Int): Int = {
    val bytes = VarkaLoopEmitter.emit(
      s"org.apache.spark.sql.varka.execution.VarkaCompilerSizeProbe${System.nanoTime()}",
      fused.outputs, fused.inputOrdinals.size, fused.numLiterals, null, null,
      VarkaMatrix.base.withMethodByteBudget(budget))
    val methods = VarkaEmitterTestSupport.methodNames(bytes).asScala.filter(_ != "<init>")
    methods.map(VarkaEmitterTestSupport.codeSize(bytes, _)).max
  }

  test("an output the emitter declines in bytes is residual at plan time, with the reason, " +
      "and the rest of the projection still fuses (VARKA-169)") {
    // VARKA-169.md 3.1: the weight caps admit a balanced greatest over thirty-two
    // add_months - sixty-three ops, one under MAX_FUSED_NODES - and its one group's loop method
    // is past HugeMethodLimit, which no regroup can shrink. The compiler asks the emitter and
    // demotes exactly that entry; the entries beside it fuse. Without the byte budget the
    // emitter serves it, into a method HotSpot never compiles, and so does the compiler - and
    // then month(d) is the one left out, because the tree, with the guard on its column's bound
    // (VARKA-379), already fills the op cap. Demoting the tree is what makes room for it.
    val list = Seq(out(Year(d)), out(heavy(1, 32)), out(Month(d)))
    val partial = VarkaExpressionCompiler.compilePartial(list, childOutput).get
    assert(partial.specs.asScala.toSeq === Seq(new FusedOutput(0), VarkaOutputSpec.RESIDUAL,
        new FusedOutput(1)))
    val reason = partial.declines.asScala(1).reason
    assert(reason.startsWith("over the emitter's method budget (") &&
      reason.contains("HugeMethodLimit"), reason)
    assert(partial.fused.outputs.size === 2)
    // Read with one kernel per projection: under the default the op cap's overflow entry fits
    // alone and is a second kernel's (VARKA-190.md 11).
    // The tree is 64 ops with the guard, the cap itself, so it goes first here: beside year(d)
    // it would be the overflow entry instead of month(d).
    val legacy = VarkaExpressionCompiler.compilePartial(Seq(out(heavy(1, 32)), out(Month(d))),
      childOutput, VarkaMatrix.base.withMethodByteBudget(0).withSeveralKernels(false)).get
    assert(legacy.specs.asScala.toSeq === Seq(new FusedOutput(0), VarkaOutputSpec.RESIDUAL))
    assert(legacy.declines.asScala(1).reason === "exceeds the emitter's fused budget")
    // The heavy output alone: nothing is left to fuse, so the projection does not fuse at all,
    // and the tools still say why.
    assert(VarkaExpressionCompiler.compilePartial(Seq(out(heavy(1, 32))), childOutput).isEmpty)
    assert(VarkaExpressionCompiler.declines(Seq(out(heavy(1, 32))), childOutput).get(0).reason
      .startsWith("over the emitter's method budget ("))
  }

  test("a class-wide decline demotes the last-admitted outputs until the driver fits " +
      "(VARKA-169)") {
    // The driver sets up every output and cannot be regrouped, so over a budget the
    // single-output groups meet it is the driver that declines, naming no output, and the
    // compiler demotes from the end. Sixty make_date outputs put the unrolled driver past 2000
    // bytes; a driver from a table would fit, so the unrolled form is the one read here.
    val list = (1 to 60).map { k =>
      out(MakeDate(Year(d), Month(d), Literal((k - 1) % 28 + 1), failOnError = true))
    }
    // One kernel per projection, the reference: under the default the demoted suffix is a second
    // kernel's instead (VARKA-190.md 11).
    val budget = VarkaMatrix.base.withMethodByteBudget(2000).withDriverOutputTable(false)
      .withSeveralKernels(false)
    val partial = VarkaExpressionCompiler.compilePartial(list, childOutput, budget).get
    val fused = partial.specs.asScala.count(_.isInstanceOf[FusedOutput])
    assert(fused > 1 && fused < 60, s"$fused of 60 fused under a 2000-byte budget")
    assert(partial.specs.asScala.toSeq.take(fused).forall(_.isInstanceOf[FusedOutput]) &&
      partial.specs.asScala.toSeq.drop(fused).forall(_ == VarkaOutputSpec.RESIDUAL),
      "the residual ones are a suffix")
    for (at <- fused until 60) {
      val reason = partial.declines.get(at).reason
      assert(reason.startsWith("over the emitter's method budget (run"), reason)
    }
    assert(largestMethod(partial.fused, 2000) <= 2000)
  }

  test("an output whose method the class-file format cannot hold is residual at plan time, " +
      "with the reason, and the rest of the projection still fuses (VARKA-219)") {
    // VARKA-219.md 2.4: under the byte budget the op cap is off (VARKA-190), so nothing but
    // MAX_CHAIN_DEPTH bounds one output, and a tree of forty distinct nested make_dates over
    // eighty-one distinct add_months - ten nodes deep, and legal SQL - makes a loop method of
    // some 130 KB. The Class-File API refuses it while the class is assembled, before the byte
    // budget can measure it; the emitter reads the refusal as a decline, and the compiler demotes
    // the tree with the cap as its reason and fuses year(d) beside it (VARKA-219). A refusal
    // the compiler read as a fit would make the plan claim fusion, and every task would meet
    // the refusal behind the ghost fallback.
    def distinct(depth: Int, i: Int): Expression =
      if (depth == 0) AddMonths(d, Literal(i))
      else MakeDate(Year(distinct(depth - 1, 3 * i)), Month(distinct(depth - 1, 3 * i + 1)),
        DayOfMonth(distinct(depth - 1, 3 * i + 2)), failOnError = true)
    val list = Seq(out(Year(d)), out(distinct(4, 0)))
    val partial = VarkaExpressionCompiler.compilePartial(list, childOutput).get
    assert(partial.specs.asScala.toSeq === Seq(new FusedOutput(0), VarkaOutputSpec.RESIDUAL))
    // The tree is the second output, so its group's loop method is loopDense1.
    val reason = partial.declines.asScala(1).reason
    assert(reason.startsWith("over the emitter's method budget (loopDense1 is ") &&
      reason.endsWith(" bytes, over the class-file cap of 65535: the class cannot be built)"),
      reason)
  }

  test("a filter whose folded condition is over the budget demotes its last-admitted " +
      "conjunct (VARKA-169)") {
    // The fused conjuncts fold into one condition root, which the emitter cannot split by name.
    // Without `splitConditions` the compiler drops the last conjunct it admitted and asks again;
    // with it, the default (VARKA-172), it splits the conjunction instead. The budget is set
    // between what two of these conjuncts and all three emit, measured rather than assumed.
    // The columns are not null: `add_months` is off the order rule's error-free list, so a
    // demoted conjunct is a residual one that can raise, and a fused conjunct that could be NULL
    // ahead of it would be demoted too (VARKA-386), which is not this test's subject.
    val childOutput = this.childOutput.map(_.withNullability(false))
    val conjuncts = (1 to 3).map(k => GreaterThan(heavy(k * 10, k * 10 + 3), d2))
    val condition = conjuncts.reduceLeft[Expression](And(_, _))
    val two = VarkaExpressionCompiler.compilePredicate(
      conjuncts.take(2).reduceLeft[Expression](And(_, _)), childOutput,
      VarkaMatrix.base.withMethodByteBudget(0), VarkaAdmission.NO_HOST_REFUSAL).get
    val three = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaMatrix.base.withMethodByteBudget(0), VarkaAdmission.NO_HOST_REFUSAL).get
    val limit = largestMethod(two.fused, 60000)
    assert(largestMethod(three.fused, 60000) > limit, "the third conjunct has to add bytes")
    val predicate = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaMatrix.base.withMethodByteBudget(limit).withSplitConditions(false),
        VarkaAdmission.NO_HOST_REFUSAL).get
    assert(predicate.specs.asScala.toSeq.map(_.fused) === Seq(true, true, false))
    assert(predicate.specs.get(2).decline.get.reason.startsWith("over the emitter's method budget"))
    val split = VarkaExpressionCompiler.compilePredicate(condition, childOutput,
      VarkaMatrix.base.withMethodByteBudget(limit), VarkaAdmission.NO_HOST_REFUSAL).get
    // Every conjunct fuses, in several conjunction roots. How many is the emitter's answer, not
    // this test's: a root at exactly this budget alone can be over it beside another.
    assert(split.specs.asScala.forall(_.fused))
    assert(split.clauses.size >= 2 &&
        split.clauses.asScala.forall(_.size == 1), split.clauses.asScala.toSeq)
  }

  test("asking the emitter at plan time costs one emission per shape: a second compile of " +
      "the same projection is a cache hit (VARKA-169)") {
    // VARKA-169.md 2.3: the compiler runs at planning, for EXPLAIN and once per task on the
    // executor, so the question goes through the shape cache with the key the evaluator builds.
    val list = Seq(out(Year(d)), out(DayOfMonth(DateAdd(d, Literal(4321)))))
    VarkaExpressionCompiler.compilePartial(list, childOutput).toScala
    val builds = VarkaShapeCache.buildCount
    VarkaExpressionCompiler.compilePartial(list, childOutput).toScala
    VarkaExpressionCompiler.compilePartial(list, childOutput).toScala
    assert(VarkaShapeCache.buildCount === builds, "a repeated compile built again")
  }

  test("a hundred four-op entries all fuse under the byte budget, two hundred from a table, and " +
      "past the unrolled driver's ceiling the last-admitted are demoted with its reason",
      PinsDefaults) {
    // VARKA-190.md 1, 2 and 10: the op cap fused fifteen of these entries; the byte budget
    // fuses the ladder's whole range. The unrolled driver sets up every output and grows with
    // them, so past about a hundred and forty it is over the budget, and VARKA-169's plan-time
    // decline demotes a suffix naming it, rather than any entry failing on the executor. The
    // driver from a table, the default, grows with the groups alone, and all two hundred fuse.
    def entry(k: Int): NamedExpression =
      out(Greatest(Seq(AddMonths(d, Literal(k)), DateAdd(d, Literal(k)), LastDay(d))))
    val hundred = VarkaExpressionCompiler.compilePartial((1 to 100).map(entry), childOutput).get
    assert(hundred.specs.asScala.forall(_.isInstanceOf[FusedOutput]))
    val capped = VarkaExpressionCompiler.compilePartial((1 to 100).map(entry), childOutput,
      VarkaMatrix.base.withMethodByteBudget(0)).get
    assert(capped.specs.asScala.count(_.isInstanceOf[FusedOutput]) === 15)
    val tabled = VarkaExpressionCompiler.compilePartial((1 to 200).map(entry), childOutput).get
    assert(tabled.specs.asScala.forall(_.isInstanceOf[FusedOutput]))
    val wide = VarkaExpressionCompiler.compilePartial((1 to 200).map(entry), childOutput,
      VarkaMatrix.base.withDriverOutputTable(false).withSeveralKernels(false)).get
    val fused = wide.specs.asScala.count(_.isInstanceOf[FusedOutput])
    assert(fused > 100 && fused < 200, s"$fused of 200 fused")
    assert(wide.specs.asScala.toSeq.drop(fused).forall(_ == VarkaOutputSpec.RESIDUAL))
    assert(wide.declines.asScala(fused).reason.startsWith("over the emitter's method budget (run"),
      wide.declines.asScala(fused).reason)
  }

  test("under severalKernels the suffix the unrolled driver's ceiling demotes is a second " +
      "kernel, and every entry fuses", PinsDefaults) {
    // VARKA-190.md 11: the entries VARKA-169's bisection demotes fit, only not beside the
    // others, so they are classified again as a kernel of their own.
    def entry(k: Int): NamedExpression =
      out(Greatest(Seq(AddMonths(d, Literal(k)), DateAdd(d, Literal(k)), LastDay(d))))
    val unrolled = VarkaMatrix.base.withDriverOutputTable(false).withSeveralKernels(false)
    val one = VarkaExpressionCompiler.compilePartial((1 to 200).map(entry), childOutput,
      unrolled).get
    val first = one.specs.asScala.count(_.isInstanceOf[FusedOutput])
    val two = VarkaExpressionCompiler.compilePartial((1 to 200).map(entry), childOutput,
      unrolled.withSeveralKernels(true)).get
    assert(two.kernels.size === 2 && two.declines.asScala.isEmpty)
    assert(two.specs.asScala.toSeq.take(first) === one.specs.asScala.toSeq.take(first))
    assert(two.specs.asScala.toSeq.drop(first) === (0 until 200 - first).map(new KernelOutput(1,
        _)))
    assert(two.kernels.asScala.toSeq.map(_.outputs.size) === Seq(first, 200 - first))
    assert(two.columnIndex(new KernelOutput(1, 3)).toScala === Some(first + 3))
    // A projection one kernel serves is classified exactly as without the option.
    val hundred = (1 to 100).map(entry)
    assert(VarkaExpressionCompiler.compilePartial(hundred, childOutput,
      unrolled.withSeveralKernels(true)).toScala ===
      VarkaExpressionCompiler.compilePartial(hundred, childOutput, unrolled).toScala)
  }

  test("under severalKernels a projection over more columns than a kernel reads is served by " +
      "two kernels, and an entry no kernel serves keeps its own reason") {
    import org.apache.spark.sql.catalyst.expressions.BitwiseNot
    // MAX_INPUTS bounds a kernel's column set, a bitset in a long; past it an entry fits alone but
    // not beside the others, which is another kernel's entry. A checked bigint product over a
    // column is not a size, so it stays residual whatever the option. Each other entry is one
    // op, so that the op cap of methodByteBudget=0 is not met before MAX_INPUTS is.
    val columns = (0 until 70).map(c => AttributeReference(s"c$c", IntegerType)())
    val longCol = AttributeReference("l", LongType)()
    val output = columns :+ longCol
    val list = columns.map(c => out(BitwiseNot(c))) :+
      out(Multiply(longCol, Literal(3L), EvalMode.ANSI))
    val one = VarkaExpressionCompiler.compilePartial(list, output,
      VarkaMatrix.base.withSeveralKernels(false)).get
    assert(one.specs.asScala.count(_.isInstanceOf[FusedOutput]) ===
        64) // VarkaEmitBudget.MAX_INPUTS
    assert(one.declines.asScala(64).reason === "exceeds the emitter's fused budget")
    val two = VarkaExpressionCompiler.compilePartial(list, output,
      VarkaMatrix.base.withSeveralKernels(true)).get
    assert(two.kernels.size === 2)
    assert(two.specs.asScala.toSeq.slice(64, 70) === (0 until 6).map(new KernelOutput(1, _)))
    assert(two.more.asScala.head.inputOrdinals.asScala.toSeq === (64 until 70))
    assert(two.specs.get(70) === VarkaOutputSpec.RESIDUAL &&
        two.declines.asScala.keySet === Set(70))
    assert(two.declines.asScala(70).reason === one.declines.asScala(70).reason)
  }

  test("under the defaults the split driver serves the driver's ceiling in one kernel, planned " +
      "in one emission, and several kernels serve only what one kernel cannot", PinsDefaults) {
    // VARKA-190.md 11.5: both options on. Eight hundred ladder entries are past the driver
    // from a table's ceiling of about 180 groups; with the split driver they are one kernel whose
    // driver calls stages, found without the bisection several kernels would need. Sixty-nine
    // more date columns then pass MAX_INPUTS, and only the entries over them are a second kernel.
    def entry(k: Int, col: Attribute): NamedExpression =
      out(Greatest(Seq(AddMonths(col, Literal(k)), DateAdd(col, Literal(k)), LastDay(col))))
    def stages(plan: CompiledVarkaProjection): Int =
      VarkaEmitterTestSupport.methodBodies(VarkaLoopEmitter.emit("VarkaStagesProbe",
        plan.outputs, plan.inputOrdinals.size, plan.numLiterals, null, null,
        VarkaMatrix.base)).keySet.asScala.count(isStage(_, true))
    val builds = VarkaShapeCache.buildCount
    val ladder = VarkaExpressionCompiler.compilePartial((1 to 800).map(entry(_, d)),
      childOutput).get
    assert(VarkaShapeCache.buildCount - builds === 1, "planning took more than one build")
    assert(ladder.kernels.size === 1 &&
        ladder.specs.asScala.forall(_.isInstanceOf[FusedOutput]))
    assert(stages(ladder.fused) >= 2)
    val columns = (1 until 70).map(c => AttributeReference(s"c$c", DateType)())
    val list = (1 to 800).map(entry(_, d)) ++ columns.map(c => out(DateAdd(c, Literal(1))))
    val both = VarkaExpressionCompiler.compilePartial(list, d +: columns).get
    assert(both.kernels.asScala.toSeq.map(_.outputs.size) === Seq(863, 6))
    assert(both.declines.asScala.isEmpty && stages(both.fused) >= 2)
    assert(both.more.asScala.head.inputOrdinals.asScala.toSeq === (64 until 70))
  }

  test("admission loads no class: a projection that bisects leaves none defined, and the kept " +
      "kernel's first lookup defines it without building it again (VARKA-237)") {
    // Two hundred entries past the unrolled driver's ceiling, one kernel per projection: the
    // compiler bisects, asking the emitter about several prefixes, and keeps the largest that
    // fits. Each probe is built and measured; none is defined.
    def entry(k: Int): NamedExpression =
      out(Greatest(Seq(AddMonths(d, Literal(k)), DateAdd(d, Literal(k + 1)), LastDay(d2))))
    // The plan would read the cut off the driver and build nothing (VARKA-236); the bisection
    // whose probes this test is about runs with it off.
    val oneKernel = VarkaMatrix.base.withDriverOutputTable(false)
      .withSeveralKernels(false).withPlanSize(false)
    VarkaShapeCache.invalidateAll()
    val before = VarkaShapeCache.buildCount
    val partial = VarkaExpressionCompiler.compilePartial((1 to 200).map(entry), childOutput,
      oneKernel).get
    val probes = VarkaShapeCache.buildCount - before
    assert(probes > 2, s"$probes builds: the projection did not bisect")
    assert(VarkaShapeCache.size === 0, "admission defined a class")
    val kept = partial.fused
    val key = new VarkaShapeKey(kept.outputs,
        kept.inputOrdinals.size, kept.numLiterals,
      oneKernel, VarkaKernelWarmup.warms(SQLConf.get.varkaWarmupEnabled))
    VarkaShapeCache.getOrEmit(key, "the kernel's first batch")
    assert(VarkaShapeCache.size === 1)
    assert(VarkaShapeCache.buildCount - before === probes, "the kept kernel was built again")
  }

  test("under planSize the compiler cuts a projection past the driver's ceiling in one step, " +
      "at the bisection's kernels, with one class built per kernel (VARKA-236)", PinsDefaults) {
    // VARKA-236.md 3.4: with the split driver off, eight hundred ladder entries are two
    // kernels. The loop finds the first by bisection, ten or more emissions each building and
    // measuring a class; the plan reads the cut off the driver built alone and declines before
    // any build, so the first emission builds nothing and each kernel is then built once.
    // The counts read the cache's global build counter, so the cache is emptied first - the
    // remembered declines included, or a second run of this test in one JVM (PIT's minions
    // rerun it per mutant) would find the probes that declined last time rethrown unbuilt and
    // count too few emissions.
    def entry(k: Int): NamedExpression =
      out(Greatest(Seq(AddMonths(d, Literal(k)), DateAdd(d, Literal(k)), LastDay(d))))
    val list = (1 to 800).map(entry)
    val loop = VarkaMatrix.base.withSplitDriver(false).withSeveralKernels(true)
      .withPlanSize(false)
    VarkaShapeCache.invalidateAll()
    val before = VarkaShapeCache.buildCount
    val bisected = VarkaExpressionCompiler.compilePartial(list, childOutput, loop).get
    val searched = VarkaShapeCache.buildCount - before
    assert(searched > 10, s"$searched emissions: the loop did not bisect")
    val planned = VarkaExpressionCompiler.compilePartial(list, childOutput,
      loop.withPlanSize(true)).get
    val cut = VarkaShapeCache.buildCount - before - searched
    assert(planned.kernels.size === 2 && planned.declines.asScala.isEmpty)
    assert(cut <= planned.kernels.size + 1, s"$cut emissions for two planned kernels")
    // The plan cuts where the bisection cut: the driver's bytes are exact, so the largest prefix
    // whose driver fits is read, not searched for (VARKA-236.md 2.3).
    val Seq(first, _) = bisected.kernels.asScala.toSeq.map(_.outputs.size)
    val Seq(plannedFirst,
        plannedRest) = planned.kernels.asScala.toSeq.map(_.outputs.size)
    assert(plannedFirst === first && plannedFirst + plannedRest === 800,
      s"the plan cut at $plannedFirst where the bisection cut at $first")
    assert(planned.specs.asScala.toSeq.take(plannedFirst).forall(_.isInstanceOf[FusedOutput]))
    assert(planned.specs.asScala.toSeq.drop(plannedFirst) ===
        (0 until plannedRest).map(new KernelOutput(1, _)))
  }

  test("under planSize a kernel the plan read as fitting that declines is cut once from the " +
      "built grouping, not bisected", PinsDefaults) {
    // `misdescribeDriverBytes` takes bytes off the plan's reading of the driver, so the plan
    // admits eight hundred entries as one class; the build finds the driver over, and the decline
    // carries the cut read off the grouping it built, which the compiler takes in one step.
    def entry(k: Int): NamedExpression =
      out(Greatest(Seq(AddMonths(d, Literal(k)), DateAdd(d, Literal(k + 1)), LastDay(d2))))
    val list = (1 to 800).map(entry)
    val options = VarkaMatrix.base.withSplitDriver(false).withSeveralKernels(true)
      .withPlanSize(true).withMisdescribeDriverBytes(100000)
    VarkaShapeCache.invalidateAll()
    val before = VarkaShapeCache.buildCount
    val partial = VarkaExpressionCompiler.compilePartial(list, childOutput, options).get
    val emissions = VarkaShapeCache.buildCount - before
    assert(partial.kernels.size === 2 && partial.declines.asScala.isEmpty)
    assert(emissions <= 3, s"$emissions emissions: the mispredicted kernel was bisected")
  }

  test("a projection with a nondeterministic entry declines whole, with the reason on each entry") {
    // A Varka node evaluates residual entries through projections of its own, on its row path
    // and beside its kernel, where vanilla's Project draws `rand` from one generator per
    // partition; so the projection runs as vanilla's, fusible siblings included.
    val projectList = Seq(out(DateAdd(d, Literal(1))), out(Rand(Literal(7L))))
    assert(VarkaExpressionCompiler.compilePartial(projectList, childOutput).isEmpty)
    val declines = VarkaExpressionCompiler.declines(projectList, childOutput).asScala
      .map { case (k, v) => k.intValue -> v }.toMap
    assert(declines.keySet === Set(0, 1))
    assert(declines.values.forall(_.reason.startsWith("the projection has a nondeterministic")))
  }

  // -------------------------------------------------------------------------------------------
  // VARKA-335: the bitwise family
  // -------------------------------------------------------------------------------------------

  test("the bitwise operations and shifts compile to one node at the operand's lane") {
    import org.apache.spark.sql.catalyst.expressions.{BitwiseAnd, BitwiseNot, BitwiseOr,
      BitwiseXor, ShiftLeft, ShiftRight, ShiftRightUnsigned}
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind
    val ints = VarkaExpressionCompiler.compile(Seq(
      out(BitwiseAnd(i, sh2)), out(BitwiseOr(i, Literal(7))), out(BitwiseXor(sh2, i)),
      out(BitwiseNot(i)), out(ShiftLeft(i, Literal(3))), out(ShiftRight(i, sh2)),
      out(ShiftRightUnsigned(i, Literal(40)))), intPairOutput).get
    val c0 = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    // Literal slots by first use: 7, then -1 for `~`, then the counts 3 and 40.
    assert(ints.outputs.asScala.toSeq === Seq(
      new BitOp(BitOpKind.AND, c0, c1),
      new BitOp(BitOpKind.OR, c0, new LiteralSlot(0)),
      new BitOp(BitOpKind.XOR, c1, c0),
      new BitOp(BitOpKind.XOR, c0, new LiteralSlot(1)),
      new BitOp(BitOpKind.SHL, c0, new LiteralSlot(2)),
      new BitOp(BitOpKind.SHR, c0, c1),
      new BitOp(BitOpKind.USHR, c0, new LiteralSlot(3))))
    assert(ints.literals.asScala.toSeq === Seq(7, -1, 3, 40))
    assert(ints.outputTypes.asScala.toSeq === Seq.fill(7)(IntegerType))

    // At the long lane an int literal count is the same count as a long literal.
    val longs = VarkaExpressionCompiler.compile(Seq(
      out(BitwiseAnd(l, l2)), out(BitwiseNot(l)), out(ShiftLeft(l, Literal(3))),
      out(ShiftRightUnsigned(l, Literal(-1)))), withLong).get
    assert(longs.outputs.asScala.toSeq === Seq(
      new BitOp(BitOpKind.AND, longCol, longCol2),
      new BitOp(BitOpKind.XOR, longCol, longSlot(0)),
      new BitOp(BitOpKind.SHL, longCol, longSlot(1)),
      new BitOp(BitOpKind.USHR, longCol, longSlot(0))))
    assert(longs.longLiterals.asScala.toSeq === Seq(-1L, 3L))
    assert(longs.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
  }

  test("a bigint shifted by an int column or expression carries the count under a widening") {
    import org.apache.spark.sql.catalyst.expressions.{ShiftLeft, ShiftRight,
      ShiftRightUnsigned}
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind
    val result = VarkaExpressionCompiler.compile(Seq(
      out(ShiftLeft(l, i)), out(ShiftRight(l, Add(i, Literal(1)))),
      out(ShiftRightUnsigned(l, i))), withLong).get
    val count = new WidenLane(new ColumnRef(1))
    // Inputs take ordinals in order of first use: the bigint column, then the int column.
    // The sum under the widening is a checked add over an unbounded column, as anywhere.
    assert(result.outputs.asScala.toSeq === Seq(
      new BitOp(BitOpKind.SHL, longCol, count),
      new BitOp(BitOpKind.SHR, longCol, new WidenLane(
        new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(1), new LiteralSlot(0)))),
      new BitOp(BitOpKind.USHR, longCol, count)))
    assert(result.outputTypes.asScala.toSeq === Seq.fill(3)(LongType))
    assert(result.lane(VarkaEmitOptions.DEFAULTS) === LaneType.LONG)
  }

  test("bit_count compiles to a popcount: over an int, and over a bigint narrowed anywhere") {
    import org.apache.spark.sql.catalyst.expressions.BitwiseCount
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitCount
    val int = VarkaExpressionCompiler.compile(
      Seq(out(BitwiseCount(i)), out(Add(BitwiseCount(i), Literal(1)))), childOutput).get
    // The count is at most 64, so the checked add over it needs no check.
    assert(int.outputs.asScala.toSeq === Seq(new BitCount(new ColumnRef(0)),
      new IntArith(IntOp.ADD, Overflow.WRAP, new BitCount(new ColumnRef(0)), new LiteralSlot(0))))
    val long = VarkaExpressionCompiler.compile(Seq(out(BitwiseCount(l))), withLong).get
    assert(long.outputs.asScala.toSeq === Seq(new NarrowLane(new BitCount(longCol))))
    assert(long.outputTypes.asScala.toSeq === Seq(IntegerType))
    // Under another node the narrowing is a node of the tree, and the sum over it needs no check
    // either: the range of a narrowed popcount is the popcount's.
    val under = VarkaExpressionCompiler.compile(
      Seq(out(Add(BitwiseCount(l), Literal(1)))), withLong).get
    assert(under.outputs.asScala.toSeq === Seq(new IntArith(IntOp.ADD, Overflow.WRAP,
      new NarrowLane(new BitCount(longCol)), new LiteralSlot(0))))
    assert(under.outputTypes.asScala.toSeq === Seq(IntegerType))
    // A narrow operand is the int count over its sign extension (VARKA-329): -1Y counts 64 bits.
    for ((narrow, lane) <- Seq((sh, LaneType.SHORT), (by, LaneType.BYTE))) {
      val counted = VarkaExpressionCompiler.compile(Seq(out(BitwiseCount(narrow))), childOutput).get
      assert(counted.outputs.asScala.toSeq ===
        Seq(new BitCount(new WidenLane(new ColumnRef(0, lane), LaneType.INT))))
    }
  }

  test("the bitmap functions compile, as written and as the StaticInvoke they are replaced by") {
    import org.apache.spark.sql.catalyst.expressions.{BitmapBitPosition, BitmapBucketNumber}
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind
    val positive = new Compare(CompareOp.GT, longCol, longSlot(0))
    val w = new IfElse(positive, new IntArith(IntOp.SUB, Overflow.WRAP, longCol, longSlot(1)),
      new IntNeg(Overflow.WRAP, longCol))
    val q = new BitOp(BitOpKind.USHR, w, longSlot(2))
    for (replaced <- Seq(false, true)) {
      def form(e: Expression): Expression = if (replaced) ReplaceExpressions(
        Project(Seq(Alias(e, "x")()), OneRowRelation())).expressions.head.children.head else e
      val bucket = VarkaExpressionCompiler.compile(
        Seq(out(form(BitmapBucketNumber(l)))), withLong).get
      assert(bucket.outputs.asScala.toSeq === Seq(new IfElse(positive,
        new IntArith(IntOp.ADD, Overflow.WRAP, q, longSlot(1)), new IntNeg(Overflow.WRAP, q))),
        s"replaced=$replaced")
      assert(bucket.longLiterals.asScala.toSeq === Seq(0L, 1L, 15L))
      val position = VarkaExpressionCompiler.compile(
        Seq(out(form(BitmapBitPosition(l)))), withLong).get
      assert(position.outputs.asScala.toSeq === Seq(new BitOp(BitOpKind.AND, w, longSlot(2))),
        s"replaced=$replaced")
      assert(position.longLiterals.asScala.toSeq === Seq(0L, 1L, 32767L))
    }
  }

  test("bit_get compiles to a shift, a mask and a narrowing to TINYINT at every target type, " +
      "the position guarded unless it is a literal in range") {
    import org.apache.spark.sql.catalyst.expressions.BitwiseGet
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind
    def bit(x: VarkaVectorIR, k: VarkaVectorIR, one: VarkaVectorIR): VarkaVectorIR =
      new NarrowLane(new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, x, k), one),
        LaneType.BYTE)
    // A literal position in range is a literal count: 3, then the mask's 1.
    val fixed = VarkaExpressionCompiler.compile(Seq(out(BitwiseGet(i, Literal(3)))),
      childOutput).get
    assert(fixed.outputs.asScala.toSeq ===
      Seq(bit(new ColumnRef(0), new LiteralSlot(0), new LiteralSlot(1))))
    assert(fixed.literals.asScala.toSeq === Seq(3, 1))
    assert(fixed.outputTypes.asScala.toSeq === Seq(ByteType))
    // A column position is guarded by the target's width, at the int lane for an int and for
    // a narrow target widened by its sign.
    val column = VarkaExpressionCompiler.compile(Seq(out(BitwiseGet(i, sh2)),
      out(BitwiseGet(by, sh2)), out(BitwiseGet(sh, Literal(15)))), intPairOutput).get
    assert(column.outputs.asScala.toSeq === Seq(
      bit(new ColumnRef(0), new GuardedRange(new ColumnRef(1), 0, 31), new LiteralSlot(0)),
      bit(new WidenLane(new ColumnRef(2, LaneType.BYTE), LaneType.INT),
        new GuardedRange(new ColumnRef(1), 0, 7), new LiteralSlot(0)),
      bit(new WidenLane(new ColumnRef(3, LaneType.SHORT), LaneType.INT), new LiteralSlot(1),
        new LiteralSlot(0))))
    assert(column.literals.asScala.toSeq === Seq(1, 15))
    // A bigint target shifts at the long lane, by a long literal or by the guarded position
    // widened, and the bit is narrowed to the byte from there.
    val long = VarkaExpressionCompiler.compile(Seq(out(BitwiseGet(l, i)),
      out(BitwiseGet(l, Literal(63)))), withLong).get
    assert(long.outputs.asScala.toSeq === Seq(
      bit(longCol, new WidenLane(new GuardedRange(new ColumnRef(1), 0, 63)), longSlot(0)),
      bit(longCol, longSlot(1), longSlot(0))))
    assert(long.longLiterals.asScala.toSeq === Seq(1L, 63L))
    assert(long.outputTypes.asScala.toSeq === Seq(ByteType, ByteType))
    // A literal position outside the target's width is one Spark raises on for every valid row.
    for ((target, pos, width) <- Seq((i, 32, 32), (i, -1, 32), (by, 8, 8), (sh, 16, 16))) {
      assert(declineReason(BitwiseGet(target, Literal(pos)), intPairOutput) ===
        s"bit_get position $pos outside [0, $width), which Spark raises on")
    }
    assert(declineReason(BitwiseGet(l, Literal(64)), withLong) ===
      "bit_get position 64 outside [0, 64), which Spark raises on")
  }

  test("bit_count of a boolean is the condition's value at the int lane") {
    import org.apache.spark.sql.catalyst.expressions.BitwiseCount
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.CondValue
    import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.BoolColumn
    val b = AttributeReference("b", BooleanType)()
    val columns = childOutput ++ Seq(l, l2, b)
    val counted = VarkaExpressionCompiler.compile(Seq(out(BitwiseCount(b)),
      out(BitwiseCount(LessThan(i, Literal(3))))), columns).get
    // The boolean column reads no value, so it is read at the int lane; the comparison is on its
    // operands' lane, which is the int one. Inputs by first use: b, then i.
    assert(counted.outputs.asScala.toSeq === Seq(
      new CondValue(new BoolColumn(0, LaneType.INT), LaneType.INT),
      new CondValue(new Compare(CompareOp.LT, new ColumnRef(1), new LiteralSlot(0)),
        LaneType.INT)))
    assert(counted.outputTypes.asScala.toSeq === Seq(IntegerType, IntegerType))
    // A long comparison is valued at its lane and narrowed to the int bit_count returns.
    val long = VarkaExpressionCompiler.compile(Seq(out(BitwiseCount(LessThan(l, l2)))),
      columns).get
    assert(long.outputs.asScala.toSeq === Seq(new NarrowLane(new CondValue(
      new Compare(CompareOp.LT, longCol, longCol2), LaneType.LONG))))
    // A narrow comparison is lifted to the int lane first.
    val narrow = VarkaExpressionCompiler.compile(
      Seq(out(BitwiseCount(LessThan(by, Literal(3.toByte))))), columns).get
    assert(narrow.outputs.get(0).laneType() === LaneType.INT)
  }

  test("the two-lane host refuses a DOUBLE conjunct as it does a long one (VARKA-503)") {
    val x = AttributeReference("x", DoubleType)()
    val x2 = AttributeReference("x2", DoubleType)()
    val l = AttributeReference("l", LongType)()
    val l2 = AttributeReference("l2", LongType)()
    val d = AttributeReference("d", DateType)()
    val d2 = AttributeReference("d2", DateType)()
    val columns = Seq(x, x2, l, l2, d, d2)
    val floating = GreaterThan(x, Literal(1.5D))
    val hostWhy = VarkaKernelPlan.TWO_LANE_CONDITION_REASON
    // Each conjunct's outcome: fused, or the reason it declined.
    def outcomes(condition: Expression, twoLaneHost: Boolean): Seq[Either[String, Unit]] =
      VarkaExpressionCompiler.explainAndCompilePredicate(condition, columns,
        VarkaEmitOptions.DEFAULTS, new VarkaAdmission(java.util.Set.of(), twoLaneHost))
        .specs.asScala.toSeq.map {
        s => if (s.fused) Right(()) else Left(s.decline.get.reason)
      }
    def declined(o: Either[String, Unit], why: String): Boolean = o.left.exists(_.contains(why))
    // A filter over doubles alone fuses on the DOUBLE lane on a wide host and is the row
    // filter's on the two-lane one.
    assert(outcomes(LessThan(x, x2), twoLaneHost = false) === Seq(Right(())))
    val alone = outcomes(LessThan(x, x2), twoLaneHost = true)
    assert(declined(alone.head, hostWhy), alone)
    // Beside a long conjunct both are the host's, so the filter declines whole there; on a wide
    // host the two share one kernel, the double mask crossed to the long lane (VARKA-343.md
    // 2.2.1).
    val long = outcomes(And(floating, GreaterThan(l, l2)), twoLaneHost = true)
    assert(declined(long.head, hostWhy) && declined(long(1), hostWhy), long)
    val wide = outcomes(And(floating, GreaterThan(l, l2)), twoLaneHost = false)
    assert(wide.forall(_.isRight), wide)
    // A date conjunct is an int kernel the host admits.
    val dated = outcomes(And(floating, LessThan(d, d2)), twoLaneHost = true)
    assert(declined(dated.head, hostWhy) && dated(1).isRight, dated)
  }

  test("conjuncts of two kinds meet in one root, each off the meeting lane crossed to it") {
    val i = AttributeReference("i", IntegerType)()
    val f = AttributeReference("f", FloatType)()
    val x = AttributeReference("x", DoubleType)()
    val b = AttributeReference("b", BooleanType)()
    val columns = Seq(i, f, x, b)
    def root(condition: Expression): VarkaVectorIR = {
      val p = VarkaExpressionCompiler.compilePredicate(condition, columns,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
      assert(p.specs.asScala.forall(_.fused), p.specs)
      assert(p.fused.outputs.size === 1)
      p.fused.outputs.get(0)
    }
    def crossings(node: VarkaVectorIR): Seq[VarkaCondNodes.CrossLane] = {
      val below = VarkaVectorIR.childrenOf(node).toSeq.flatMap(crossings)
      node match {
        case c: VarkaCondNodes.CrossLane => c +: below
        case _ => below
      }
    }
    // FLOAT beside INT meets at INT, the width rule's integral lane: the float comparison is
    // crossed, and the int null test the optimizer infers is as it is.
    val oneWidth = root(And(GreaterThan(f, Literal(1.5f)), IsNotNull(i)))
    assert(oneWidth.laneType === LaneType.INT)
    assert(crossings(oneWidth).map(_.child.laneType) === Seq(LaneType.FLOAT))
    // A DOUBLE conjunct moves the meeting to DOUBLE, and the float and int conjuncts cross to
    // it from their own lanes, never one crossing over another.
    val twoWidths = root(And(And(GreaterThan(f, Literal(1.5f)), IsNotNull(i)),
      LessThan(x, Literal(0.5D))))
    assert(twoWidths.laneType === LaneType.DOUBLE)
    assert(crossings(twoWidths).map(_.child.laneType).toSet ===
      Set(LaneType.FLOAT, LaneType.INT))
    assert(crossings(twoWidths).forall(!_.child.isInstanceOf[VarkaCondNodes.CrossLane]))
    // A boolean column names a lane but reads only bits, so it is relabelled, not crossed.
    val relabelled = root(And(LessThan(x, Literal(0.5D)), b))
    assert(relabelled.laneType === LaneType.DOUBLE)
    assert(crossings(relabelled).isEmpty)
    // Integral conjuncts alone meet as before: no crossing.
    assert(crossings(root(And(IsNotNull(i), b))).isEmpty)
    // A range set has no long form, so a long meeting crosses it by its word.
    val l = AttributeReference("l", LongType)()
    val p = VarkaExpressionCompiler.compilePredicate(And(And(LessThan(x, Literal(0.5D)),
      Or(EqualTo(i, Literal(1)), EqualTo(i, Literal(7)))), GreaterThan(l, Literal(5L))),
      columns :+ l, VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).get
    val ranged = p.fused.outputs.get(0)
    assert(p.specs.asScala.forall(_.fused) && ranged.laneType === LaneType.LONG, p.specs)
    assert(crossings(ranged).exists(_.child.isInstanceOf[VarkaCondNodes.InRanges]), ranged)
  }

  test("a value choice whose condition is of the other kind crosses it to the values' lane") {
    val Seq(i, l) = Seq("i" -> IntegerType, "l" -> LongType).map(c => AttributeReference(c._1,
      c._2)())
    val Seq(f, f2, x, x2) = Seq("f", "f2", "x", "x2").map(n =>
      AttributeReference(n, if (n.startsWith("f")) FloatType else DoubleType)())
    val Seq(y1, y2) = Seq("y1", "y2").map(AttributeReference(_, ByteType)())
    val b = AttributeReference("b", BooleanType)()
    val columns = Seq(i, l, f, f2, x, x2, y1, y2, b)
    def cond(e: Expression): Option[VarkaVectorIR.Cond] = VarkaExpressionCompiler.compile(
      Seq(out(e)), columns, VarkaEmitOptions.DEFAULTS).toScala
      .map(_.outputs.get(0).asInstanceOf[IfElse].cond)
    def crossed(e: Expression, from: LaneType, to: LaneType): Unit = cond(e) match {
      case Some(c: VarkaCondNodes.CrossLane) => assert(c.child.laneType === from && c.lane === to)
      case other => fail(s"$e: $other")
    }
    crossed(CaseWhen(Seq((GreaterThan(f, Literal(1.5f)), i))), LaneType.FLOAT, LaneType.INT)
    crossed(If(GreaterThan(i, Literal(3)), x, x2), LaneType.INT, LaneType.DOUBLE)
    crossed(CaseWhen(Seq((GreaterThan(x, Literal(1.5D)), i))), LaneType.DOUBLE, LaneType.INT)
    crossed(If(GreaterThan(f, Literal(1.5f)), l, Literal(0L)), LaneType.FLOAT, LaneType.LONG)
    // A long condition is of the integral kind, so over floating values it crosses too.
    crossed(If(GreaterThan(l, Literal(5L)), f, f2), LaneType.LONG, LaneType.FLOAT)
    crossed(If(IsNotNull(x), i, Literal(7)), LaneType.DOUBLE, LaneType.INT)
    // A boolean column reads only bits: relabelled to the floating values' lane, not crossed.
    for ((e, lane) <- Seq(If(b, x, x2) -> LaneType.DOUBLE,
        CaseWhen(Seq((b, f)), f2) -> LaneType.FLOAT)) {
      cond(e) match {
        case Some(c: VarkaCondNodes.BoolColumn) => assert(c.laneType === lane, e)
        case other => fail(s"$e: $other")
      }
    }
    def why(e: Expression): String = declineReason(e, childOutput ++ columns)
    // Two integral kinds meet as before: a long condition over int values still declines.
    assert(why(CaseWhen(Seq((GreaterThan(l, Literal(5L)), i)))) ===
      "one kernel holds one lane, and this mixes the LONG and INT lanes")
    // And a choice of narrow values under a floating condition.
    assert(why(If(GreaterThan(f, Literal(1.5f)), y1, y2)) ===
      "one kernel holds one lane, and this mixes the FLOAT and BYTE lanes")
    // And a floating condition over values of the other floating width: one kind, no crossing.
    assert(why(If(GreaterThan(f, Literal(1.5f)), x, x2)) ===
      "one kernel holds one lane, and this mixes the FLOAT and DOUBLE lanes")
    assert(why(If(GreaterThan(x, Literal(1.5d)), f, f2)) ===
      "one kernel holds one lane, and this mixes the DOUBLE and FLOAT lanes")
  }
}

object VarkaExpressionCompilerSuite {

  /**
   * A value whose type is `dataType` but which compiles as `replacement`, whatever that one's
   * type: the compiler reads a `RuntimeReplaceable` through its replacement, so this puts a value
   * on a lane other than its type's, which no analyzed plan does.
   */
  private case class Relabeled(replacement: Expression, override val dataType: DataType)
    extends RuntimeReplaceable with InheritAnalysisRules {
    override def parameters: Seq[Expression] = Seq(replacement)
    override protected def withNewChildInternal(newChild: Expression): Expression =
      copy(replacement = newChild)
  }

  /**
   * A foldable constant whose evaluation throws a checked exception, as Scala code may
   * without declaring it: an expression whose constant the compiler evaluates must decline on it,
   * not let it fail the plan.
   */
  private case class ThrowsChecked(override val dataType: DataType = IntegerType)
    extends LeafExpression with CodegenFallback {
    override def foldable: Boolean = true
    override def nullable: Boolean = false
    override def eval(input: InternalRow): Any = throw new IOException("checked, from Scala")
  }
}
