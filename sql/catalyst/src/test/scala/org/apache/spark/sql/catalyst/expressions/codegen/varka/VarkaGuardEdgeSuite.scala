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

import java.math.BigInteger
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.{Add, Alias, AttributeReference, DateAdd => SqlDateAdd, DateDiff => SqlDateDiff, DayOfWeek => SqlDayOfWeek, EvalMode, Expression, Literal, Month => SqlMonth, WeekDay => SqlWeekDay, Year => SqlYear}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.{CondValue, IfElse}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.{
  AddMonths, MakeDate, Month, Year}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.{Compare, Or}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.{
  AddDays, GuardedDay, SubDays}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaGuardSpec.{Shift, Verdict}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.{IntArith, IntNeg}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{
  ColumnRef, DecimalWord, LiteralSlot, WordConst}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR._
import org.apache.spark.sql.types.DateType

/**
 * Every guard on both sides of its bound (VARKA-279 3.2). For each of the emitter's six guards, a
 * small kernel that carries it, and inputs at the bound and one past it on both sides - `lo - 1`,
 * `lo`, `hi`, `hi + 1` - in a full vector lane (row 0) and in the epilogue lane (row 16 of 17,
 * past every whole vector at 128, 256 and 512 bits for both lanes), the edge row valid and, in a
 * second batch, null in the column that carries it; [[VarkaKernelCheck]] runs each batch through
 * both of the kernel's bodies, the other body clearing the nulls, so a null edge becomes a valid
 * one there. The kernel's status, read under `exactRefusalStatus`, is held to
 * [[VarkaGuardSpec]]'s verdict for each body, and where the verdict is an answer every row is
 * compared with the reference evaluator. The seventh guard, the per-batch input bound, has no IR
 * node: it is `IntRangeOps.allWithin` in the evaluator, and is driven there. A date column's
 * bound is not that one since VARKA-379 but an int range guard over the column, which the
 * compiler places: its edges are here beside the other range guard's, and a section of its own
 * drives it through the compiler.
 *
 * The hand-written edge tests stay as the readable examples; this suite is what makes every guard
 * have them. A planted wrong bound - each end of each guard moved by one, on the verdict's side -
 * must make the suite fail, so it cannot pass vacuously: the edge inputs land exactly on each
 * bound and one past it, so an emitter whose bound were off by one would disagree with the
 * verdict on the same rows. The emitter's side cannot be moved from a test: its bounds are
 * `static final` fields, the narrow range and the month limits constants javac inlines into the
 * emitter, the `make_date` years computed when `VarkaChrono` loads.
 */
class VarkaGuardEdgeSuite extends SparkFunSuite with VarkaMatrixTests {

  private val length = 17
  private val positions = Seq(0 -> "a full vector lane", 16 -> "the epilogue lane")
  private val classCounter = new AtomicInteger(0)
  /**
   * The matrix's options with every guard this suite tests on, so that a configuration that turns
   * one off (the producer guard, the overflow check) still leaves the guard under test, and with
   * each reason's own status bit.
   */
  private def options: VarkaEmitOptions = VarkaMatrix.base.withExactRefusalStatus(true)
    .withCheckIntOverflow(true).withGuardDayProducers(true)

  // ---------------------------------------------------------------------------------------------
  // The guards and their edges
  // ---------------------------------------------------------------------------------------------

  /**
   * One guard's kernel and edges: `filler` is a row every guard admits, each edge a row with its
   * label, and `column` the input the edge's null twin nulls.
   */
  private case class Guarded(name: String, reason: Analysis.Refusal, roots: Seq[VarkaVectorIR],
      long: Boolean, filler: Seq[Long], edges: Seq[(String, Seq[Long])], column: Int,
      lits: Array[Long] = Array.empty) {
    def numInputs: Int = filler.size
    /** The kernel's guards, read once. */
    lazy val spec = new VarkaGuardSpec.Guards(roots, numInputs, lits.length, options, long)
  }

  private val narrowLo = VarkaChrono.NARROW_MIN_DAYS.toLong
  private val narrowHi = VarkaChrono.NARROW_MAX_DAYS.toLong

  /** `lo - 1`, `lo`, `hi`, `hi + 1`, each with its label. */
  private def around(lo: Long, hi: Long): Seq[(String, Long)] =
    Seq("lo - 1" -> (lo - 1), "lo" -> lo, "hi" -> hi, "hi + 1" -> (hi + 1))

  private lazy val guarded: Seq[Guarded] = {
    val c0 = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    val c2 = new ColumnRef(2)
    val l0 = new ColumnRef(0, LaneType.LONG)
    val l1 = new ColumnRef(1, LaneType.LONG)
    val months = around(VarkaChrono.MONTH_ARITH_MIN_MONTHS, VarkaChrono.MONTH_ARITH_MAX_MONTHS)
    val years = around(VarkaChrono.MAKE_DATE_MIN_YEAR, VarkaChrono.MAKE_DATE_MAX_YEAR)
    // An operand pair whose exact sum (or difference) is lo - 1, lo, hi and hi + 1 of the lane.
    def sums(min: Long, max: Long, sub: Boolean): Seq[(String, Seq[Long])] = {
      val s = if (sub) -1L else 1L
      Seq("lo - 1" -> Seq(min, -s), "lo" -> Seq(min, 0L), "hi" -> Seq(max, 0L),
        "hi + 1" -> Seq(max, s))
    }
    Seq(
      // A column month count, on a day well inside the range.
      Guarded("add_months over a column count", Analysis.Refusal.MONTH_COUNT,
        Seq(new AddMonths(c0, c1)), long = false, Seq(0L, 7L),
        months.map { case (l, m) => l -> Seq(0L, m) }, column = 1),
      // make_date's year in both modes, a valid date at the limits.
      Guarded("make_date's year (NULL form)", Analysis.Refusal.MAKE_DATE,
        Seq(new MakeDate(c0, c1, c2, false)), long = false, Seq(2000L, 6L, 15L),
        years.map { case (l, y) => l -> Seq(y, 1L, 1L) }, column = 0),
      Guarded("make_date's year (ANSI form)", Analysis.Refusal.MAKE_DATE,
        Seq(new MakeDate(c0, c1, c2, true)), long = false, Seq(2000L, 6L, 15L),
        years.map { case (l, y) => l -> Seq(y, 1L, 1L) }, column = 0),
      // make_date's date under ANSI, either side of February's last day in a leap year and not:
      // the NULL form answers null where the ANSI form must decline.
      Guarded("make_date's day (ANSI form)", Analysis.Refusal.MAKE_DATE,
        Seq(new MakeDate(c0, c1, c2, true)), long = false, Seq(2000L, 6L, 15L),
        Seq("29 February 2024" -> Seq(2024L, 2L, 29L), "30 February 2024" -> Seq(2024L, 2L, 30L),
          "28 February 2023" -> Seq(2023L, 2L, 28L), "29 February 2023" -> Seq(2023L, 2L, 29L),
          "month 12" -> Seq(2024L, 12L, 1L), "month 13" -> Seq(2024L, 13L, 1L)), column = 2),
      Guarded("make_date's day (NULL form)", Analysis.Refusal.MAKE_DATE,
        Seq(new MakeDate(c0, c1, c2, false)), long = false, Seq(2000L, 6L, 15L),
        Seq("30 February 2024" -> Seq(2024L, 2L, 30L), "month 13" -> Seq(2024L, 13L, 1L)),
        column = 2),
      // Checked arithmetic at both ends of each lane.
      Guarded("a checked int add", Analysis.Refusal.INT_OVERFLOW,
        Seq(new IntArith(IntOp.ADD, Overflow.FAIL, c0, c1)), long = false, Seq(3L, 4L),
        sums(Int.MinValue, Int.MaxValue, sub = false), column = 0),
      Guarded("a checked int subtract", Analysis.Refusal.INT_OVERFLOW,
        Seq(new IntArith(IntOp.SUB, Overflow.FAIL, c0, c1)), long = false, Seq(3L, 4L),
        sums(Int.MinValue, Int.MaxValue, sub = true), column = 0),
      Guarded("a checked int negation", Analysis.Refusal.INT_OVERFLOW,
        Seq(new IntNeg(Overflow.FAIL, c0)), long = false, Seq(3L),
        Seq("operand lo" -> Seq(Int.MinValue.toLong), "operand lo + 1" ->
          Seq(Int.MinValue + 1L), "operand hi" -> Seq(Int.MaxValue.toLong)), column = 0),
      Guarded("a checked long add", Analysis.Refusal.INT_OVERFLOW,
        Seq(new IntArith(IntOp.ADD, Overflow.FAIL, l0, l1)), long = true, Seq(3L, 4L),
        sums(Long.MinValue, Long.MaxValue, sub = false), column = 0),
      Guarded("a checked long subtract", Analysis.Refusal.INT_OVERFLOW,
        Seq(new IntArith(IntOp.SUB, Overflow.FAIL, l0, l1)), long = true, Seq(3L, 4L),
        sums(Long.MinValue, Long.MaxValue, sub = true), column = 0),
      Guarded("a checked long negation", Analysis.Refusal.INT_OVERFLOW,
        Seq(new IntNeg(Overflow.FAIL, l0)), long = true, Seq(3L),
        Seq("operand lo" -> Seq(Long.MinValue), "operand lo + 1" -> Seq(Long.MinValue + 1),
          "operand hi" -> Seq(Long.MaxValue)), column = 0),
      // The re-armed day check, over a column day.
      Guarded("the day range on a column day", Analysis.Refusal.DAY_RANGE,
        Seq(new Year(new GuardedDay(c0))), long = false, Seq(0L),
        around(narrowLo, narrowHi).map { case (l, d) => l -> Seq(d) }, column = 0),
      // A range guard with the bounds it carries, at both lanes.
      Guarded("an int range guard", Analysis.Refusal.VALUE_RANGE,
        Seq(new GuardedRange(c0, -1000L, 1000L)), long = false, Seq(5L),
        around(-1000L, 1000L).map { case (l, v) => l -> Seq(v) }, column = 0),
      // The column bound the compiler guards a date column with (VARKA-379), under the
      // calendar field it lets fuse.
      Guarded("the column bound on a date column", Analysis.Refusal.VALUE_RANGE,
        Seq(new Year(new GuardedRange(c0, VarkaChrono.CONTRACT_MIN_DAYS,
          VarkaChrono.CONTRACT_MAX_DAYS))), long = false, Seq(0L),
        around(VarkaChrono.CONTRACT_MIN_DAYS, VarkaChrono.CONTRACT_MAX_DAYS).map {
          case (l, d) => l -> Seq(d) }, column = 0),
      Guarded("a long range guard", Analysis.Refusal.VALUE_RANGE,
        Seq(new GuardedRange(l0, 0L, 86399999999999L)), long = true, Seq(5L),
        around(0L, 86399999999999L).map { case (l, v) => l -> Seq(v) }, column = 0),
      // A column-offset day producer a calendar node reads, its result at the range's ends.
      Guarded("a column-offset add a calendar node reads", Analysis.Refusal.DAY_PRODUCER,
        Seq(new Year(new AddDays(c0, c1))), long = false, Seq(0L, 3L),
        around(narrowLo, narrowHi).map { case (l, d) => l -> Seq(0L, d) }, column = 1),
      Guarded("a column-offset subtract a calendar node reads", Analysis.Refusal.DAY_PRODUCER,
        Seq(new Month(new SubDays(c0, c1))), long = false, Seq(0L, 3L),
        around(narrowLo, narrowHi).map { case (l, d) => l -> Seq(0L, -d) }, column = 1))
  }

  // ---------------------------------------------------------------------------------------------
  // Running one edge
  // ---------------------------------------------------------------------------------------------

  /**
   * One batch of one guard's edge: each body's status, in the order the check runs them (the
   * batch's own body, then the other), and each body's rows.
   */
  private case class Ran(g: Guarded, label: String, statuses: Seq[Int],
      bodies: Seq[Seq[Seq[Option[Long]]]]) {
    def declined: Boolean = statuses.exists(_ != 0)
    def answered: Boolean = statuses.contains(0)
  }

  private def rowsOf(data: Array[Array[Long]],
      patterns: Seq[Int => Boolean]): Seq[Seq[Option[Long]]] =
    (0 until length).map { i =>
      data.indices.map(c => if (patterns(c)(i)) None else Some(data(c)(i)))
    }

  /** Whether every body's status is one its own verdict admits. */
  private def agrees(statuses: Seq[Int], verdicts: Seq[Verdict]): Boolean =
    statuses.size == verdicts.size && statuses.zip(verdicts).forall { case (s, v) => v.admits(s) }

  private def verdicts(r: Ran, shifts: Seq[Shift] = Nil): Seq[Verdict] =
    r.bodies.map(rows => VarkaGuardSpec.verdict(r.g.spec, r.g.lits, rows, shifts))

  /**
   * Every edge of `g`, at every position, three ways: valid in the dense body, valid with the
   * masked body forced (a null count over a full bitmap), and null in the column that carries it.
   * Each runs through both bodies, the second whatever the first returned, so the masked body meets
   * a valid out-of-range edge and the dense one a null edge made valid.
   */
  private def run(g: Guarded): Seq[Ran] = run(g, options, None)

  /** [[run]] under `o`, with column `allNull` null on every row where one is named. */
  private def run(g: Guarded, o: VarkaEmitOptions, allNull: Option[Int]): Seq[Ran] = {
    val className =
      s"org.apache.spark.sql.varka.execution.VarkaGuardEdge${classCounter.incrementAndGet()}"
    val bytes = VarkaLoopEmitter.emit(className, g.roots.asJava, g.numInputs, g.lits.length,
      null, null, o)
    val ways =
      Seq((false, false, ""), (false, true, ", masked body forced"), (true, false, ", null"))
    for ((edge, values) <- g.edges; (at, where) <- positions; (nulled, forced, how) <- ways)
        yield {
      val data = Array.tabulate(g.numInputs, length) { (c, i) =>
        if (i == at) values(c) else g.filler(c)
      }
      val patterns: Seq[Int => Boolean] = (0 until g.numInputs).map { c =>
        (i: Int) => allNull.contains(c) || nulled && c == g.column && i == at
      }
      val label = s"${g.name} at $edge in $where$how"
      val statuses = if (g.long) {
        VarkaKernelCheck.runEachBodyLongStatus(label, className, bytes, g.roots, g.numInputs,
          g.lits, VarkaKernelCheck.LongBatch(length, patterns, data, forceMasked = forced))
      } else {
        VarkaKernelCheck.runEachBodyStatus(label, className, bytes, g.roots, g.numInputs,
          g.lits.map(_.toInt), VarkaKernelCheck.Batch(length, patterns,
            data.map(_.map(_.toInt)), forceMasked = forced))
      }
      val other = VarkaKernelCheck.otherBody(g.numInputs, length, patterns, forced).map(_._1)
      Ran(g, label, statuses, (patterns +: other.toSeq).map(p => rowsOf(data, p)))
    }
  }

  private lazy val ran: Seq[Ran] = guarded.flatMap(run)

  // ---------------------------------------------------------------------------------------------
  // The edges
  // ---------------------------------------------------------------------------------------------

  test("every guard declines one past its bound and answers at it, in a full vector lane and " +
      "the epilogue lane, valid and null, through both bodies") {
    val wrong = ran.filterNot(r => agrees(r.statuses, verdicts(r)))
    assert(wrong.isEmpty, s"${wrong.size} of ${ran.size} edge batches disagree with the " +
      "verdict:\n" + wrong.take(20).map(r =>
        s"${r.label}: statuses ${r.statuses.mkString(", ")}, verdicts " +
          verdicts(r).mkString(", ")).mkString("\n"))
    // Counted, not assumed: every guard both declined and answered somewhere. By guard, not by
    // kernel: make_date's NULL form answers an invalid day with a null and never declines it.
    for ((reason, rs) <- ran.groupBy(_.g.reason)) {
      assert(rs.exists(_.declined), s"$reason: no edge declined")
      assert(rs.exists(_.answered), s"$reason: no edge was answered")
    }
    logInfo(s"${ran.size} edge batches over ${guarded.size} guarded kernels, " +
      s"${ran.count(_.declined)} declined in some body")
  }

  test("a bound moved by one on the verdict's side fails the edges, at each end of each guard") {
    // The suite's own non-vacuity: each end of each guard moved by one in either direction must
    // turn some edge batch against the verdict. A shift outward admits a row the kernel
    // declines; inward, condemns one it answers.
    val reasons = guarded.map(_.reason).distinct
    var shifts = 0
    for (reason <- reasons; (lo, hi) <- Seq((1L, 0L), (-1L, 0L), (0L, 1L), (0L, -1L))) {
      val shifted = Seq(Shift(reason, lo, hi))
      val caught = ran.filter(_.g.reason == reason)
        .exists(r => !agrees(r.statuses, verdicts(r, shifted)))
      assert(caught, s"$reason with its bound moved by ($lo, $hi) still agrees with every edge")
      shifts += 1
    }
    assert(shifts == reasons.size * 4 && reasons.size == 6, s"$shifts shifts over $reasons")
  }

  // ---------------------------------------------------------------------------------------------
  // Beside a column that is all null
  // ---------------------------------------------------------------------------------------------

  /** `g` with one more column added to each root. */
  private def beside(g: Guarded): Guarded = {
    val extra = new ColumnRef(g.numInputs, if (g.long) LaneType.LONG else LaneType.INT)
    g.copy(name = s"${g.name} beside an all-null column",
      roots = g.roots.map(new IntArith(IntOp.ADD, Overflow.WRAP, _, extra)),
      filler = g.filler :+ 0L, edges = g.edges.map { case (l, v) => l -> (v :+ 0L) })
  }

  test("a column that is all null does not hide a check Spark raises on, in either driver") {
    // Every output reads the all-null column, so each row's result is NULL. Spark still
    // evaluates the check below it and raises, so the masked driver's all-null shortcut may not
    // answer such a batch; the verdict says which batches must decline.
    for (o <- Seq(false, true).map(options.withDriverOutputTable(_))) {
      val ran = guarded.map(beside).flatMap(g => run(g, o, Some(g.numInputs - 1)))
      val wrong = ran.filterNot(r => agrees(r.statuses, verdicts(r)))
      assert(wrong.isEmpty, s"${wrong.size} of ${ran.size} batches disagree with the verdict " +
        s"(driverOutputTable=${o.driverOutputTable()}):\n" + wrong.take(20).map(r =>
          s"${r.label}: statuses ${r.statuses.mkString(", ")}, verdicts " +
            verdicts(r).mkString(", ")).mkString("\n"))
      for ((reason, rs) <- ran.groupBy(_.g.reason)) {
        assert(rs.exists(_.declined), s"$reason: no batch declined beside the all-null column")
      }
    }
  }

  test("the all-null shortcut also reads the columns of each check Spark raises on") {
    val c0 = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    val c2 = new ColumnRef(2)
    def add(mode: Overflow, l: VarkaVectorIR, r: VarkaVectorIR): VarkaVectorIR =
      new IntArith(IntOp.ADD, mode, l, r)
    def sets(roots: VarkaVectorIR*): Option[Seq[Long]] = Option(
      VarkaLoopEmitter.shortcutColumnSetsForTest(roots.asJava, 3, 1, options)).map(_.toSeq)

    // One set for the output, c0 | c1 | c2, and one for the check below it, c0 | c1.
    assert(sets(add(Overflow.WRAP, add(Overflow.FAIL, c0, c1), c2)) === Some(Seq(7L, 3L)))
    assert(sets(add(Overflow.WRAP, c2, add(Overflow.FAIL, c0, c1))) === Some(Seq(7L, 3L)))
    // No check, or one that only nulls its lane (TRY), adds none.
    assert(sets(add(Overflow.WRAP, add(Overflow.WRAP, c0, c1), c2)) === Some(Seq(7L)))
    assert(sets(add(Overflow.WRAP, add(Overflow.NULL, c0, c1), c2)) === Some(Seq(7L)))
    // A set an earlier one implies is left out: the check reads what the output reads.
    assert(sets(add(Overflow.FAIL, c0, c1)) === Some(Seq(3L)))
    assert(sets(add(Overflow.FAIL, add(Overflow.FAIL, c0, c1), c2)) === Some(Seq(7L, 3L)))
    // Several outputs: one set each, then the checks'.
    assert(sets(add(Overflow.WRAP, add(Overflow.FAIL, c0, c1), c2), c2) ===
      Some(Seq(7L, 4L, 3L)))
    // A check over literals alone can fail on any batch, so there is no shortcut.
    val lit = new LiteralSlot(0)
    assert(sets(add(Overflow.WRAP, add(Overflow.FAIL, lit, lit), c2)) === None)
  }

  // ---------------------------------------------------------------------------------------------
  // Under an arm
  // ---------------------------------------------------------------------------------------------

  test("a guard under an arm no row takes is masked when qualified, and may decline when not") {
    // if (c0 > c2) guardedRange(c1, -1000, 1000) else c2, on a batch with no nulls, so both
    // bodies see the same values: row 3 takes the else arm with c1 out of range, every other row
    // the then arm in range. Qualified by its arm, the guard must not fire on row 3; unqualified
    // (guardUnderArm off) it fires there, which the verdict allows and does not require - and the
    // kernel is held to what it does, so neither case passes vacuously. Taking the then arm out
    // of range must decline, qualified or not.
    val g = new GuardedRange(new ColumnRef(1), -1000L, 1000L)
    val root = new IfElse(new Compare(CompareOp.GT, new ColumnRef(0), new ColumnRef(2)), g,
      new ColumnRef(2))
    def value(c: Int)(i: Int): Long = c match {
      case 0 => if (i == 3) 1L else 10L
      case 1 => if (i == 3) 5000L else i.toLong
      case _ => 2L
    }
    val untaken = Array.tabulate(3, length)((c, i) => value(c)(i))
    val taken = Array.tabulate(3, length)((c, i) => if (c == 1 && i == 5) 5000L else value(c)(i))
    val none: Seq[Int => Boolean] = Seq.fill(3)((_: Int) => false)
    val bit = VarkaFusedKernel.STATUS_VALUE_RANGE
    def statuses(o: VarkaEmitOptions, data: Array[Array[Long]], label: String): Seq[Int] = {
      val name =
        s"org.apache.spark.sql.varka.execution.VarkaGuardArm${classCounter.incrementAndGet()}"
      val bytes = VarkaLoopEmitter.emit(name, Seq[VarkaVectorIR](root).asJava, 3, 0, null, null, o)
      VarkaKernelCheck.runEachBodyStatus(label, name, bytes, Seq(root), 3, Array.empty,
        VarkaKernelCheck.Batch(length, none, data.map(_.map(_.toInt)), forceMasked = false))
    }
    for ((under, expected, kernelBits) <- Seq((true, VarkaGuardSpec.Answer, 0),
        (false, Verdict(0, bit), bit))) {
      val o = options.withGuardUnderArm(under)
      val label = s"guardUnderArm=$under, the arm untaken"
      val verdict = VarkaGuardSpec.verdict(Seq(root), 3, Array.empty, o, long = false,
        rowsOf(untaken, none))
      assert(verdict == expected, s"$label: verdict $verdict")
      val st = statuses(o, untaken, label)
      assert(st.forall(verdict.admits), s"$label: statuses $st, verdict $verdict")
      assert(st.forall(_ == kernelBits),
        s"$label: statuses $st, the kernel should give $kernelBits")
    }
    for (under <- Seq(true, false)) {
      val o = options.withGuardUnderArm(under)
      val label = s"guardUnderArm=$under, the arm taken"
      // Row 5 takes the then arm out of range, so the bit is a must; with the guard unqualified,
      // row 3's untaken value adds it as a may as well.
      val verdict = VarkaGuardSpec.verdict(Seq(root), 3, Array.empty, o, long = false,
        rowsOf(taken, none))
      assert(verdict.must == bit, s"$label: verdict $verdict")
      val st = statuses(o, taken, label)
      assert(st.forall(_ == bit), s"$label: statuses $st")
    }
  }

  test("a guard shared by two outputs under arms of different conditions condemns only where " +
      "an arm reading it is live") {
    // a = if (c0 > c3) c1 + c2 else c3 and b = if (c0 < c3) c1 + c2 else c3 share the one checked
    // sum, each under its own arm. Its guard is qualified by the OR of the two arms: a row with
    // c0 = c3 takes neither, and its overflow condemns nothing; a row taking either arm declines.
    // With the two chains collapsed to none, as the arm walk once did, the c0 = c3 row condemned
    // the batch as well (VARKA-342.md 5.1): the same collapse the floating division met.
    val sum = new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(1), new ColumnRef(2))
    val a = new IfElse(new Compare(CompareOp.GT, new ColumnRef(0), new ColumnRef(3)), sum,
      new ColumnRef(3))
    val b = new IfElse(new Compare(CompareOp.LT, new ColumnRef(0), new ColumnRef(3)), sum,
      new ColumnRef(3))
    val roots = Seq[VarkaVectorIR](a, b)
    val bit = VarkaFusedKernel.STATUS_INT_OVERFLOW
    val none: Seq[Int => Boolean] = Seq.fill(4)((_: Int) => false)
    val o = options.withGuardUnderArm(true)
    val chains = VarkaLoopEmitter.guardsForTest(roots.asJava, 4, 0, o).get(sum).arms()
    assert(chains.size == 2, s"the shared sum's chains: $chains")
    // Row 3 overflows the sum; c0 against c3 decides which arm, if either, reads it.
    val cases = Seq(("neither arm", 2L, VarkaGuardSpec.Answer, 0),
      ("a's arm", 9L, Verdict(bit, 0), bit), ("b's arm", -9L, Verdict(bit, 0), bit))
    for ((label, c0, expected, status) <- cases) {
      val data = Array.tabulate(4, length) { (c, i) =>
        c match {
          case 0 => if (i == 3) c0 else 2L
          case 1 => if (i == 3) Int.MaxValue.toLong else 1L
          case _ => if (c == 3) 2L else 1L
        }
      }
      val verdict = VarkaGuardSpec.verdict(roots, 4, Array.empty, o, long = false,
        rowsOf(data, none))
      assert(verdict == expected, s"$label: verdict $verdict")
      val name =
        s"org.apache.spark.sql.varka.execution.VarkaGuardShared${classCounter.incrementAndGet()}"
      val bytes = VarkaLoopEmitter.emit(name, roots.asJava, 4, 0, null, null, o)
      val st = VarkaKernelCheck.runEachBodyStatus(label, name, bytes, roots, 4, Array.empty,
        VarkaKernelCheck.Batch(length, none, data.map(_.map(_.toInt)), forceMasked = false))
      assert(st.forall(_ == status), s"$label: statuses $st, the kernel should give $status")
      assert(st.forall(verdict.admits), s"$label: statuses $st, verdict $verdict")
    }
  }

  test("a guard of two chains under a date whose prefix one group materializes for another " +
      "stays unqualified there") {
    // a = if (c0 < cut) year(c0 + c1) else year(c0) and b = if (c0 > cut) year(c0 + c1) else
    // year(c0): the guarded day under both years has two chains, one per output. Split into two
    // groups (heavyGroupOutputs = 0), the first group materializes the date's prefix and the
    // second loads it, so the second computes neither the day nor its guard. The first once kept
    // only a's chain, since b's arm is not in its body, and its dense body answered row 1, which
    // takes b's arm with a day past the narrow range: an unchecked year. The guard is now
    // unqualified in the group that computes it.
    val cut = 5000
    val producer = new AddDays(new ColumnRef(0), new ColumnRef(1))
    val roots = Seq[VarkaVectorIR](
      new IfElse(new Compare(CompareOp.LT, new ColumnRef(0), new LiteralSlot(0)),
        new Year(producer), new Year(new ColumnRef(0))),
      new IfElse(new Compare(CompareOp.GT, new ColumnRef(0), new LiteralSlot(0)),
        new Year(producer), new Year(new ColumnRef(0))))
    val o = options.withGuardUnderArm(true).withHeavyGroupOutputs(0)
    // The structure under test needs the outputs split into two groups and the prefix
    // materialized by one for the other. The options that decide either are pinned at their
    // defaults, so a configuration that keeps one group (a zero method or call-site budget, no
    // size plan, no grouping prediction) or computes the prefix in each group (no prefix
    // materialized or shared) still emits it. The kernel under the configuration's own options
    // must give the same statuses and answers, whatever its shape.
    val d = VarkaEmitOptions.DEFAULTS
    val pinned = o.withMethodByteBudget(d.methodByteBudget).withCallSiteBudget(d.callSiteBudget)
      .withPlanSize(d.planSize).withPredictGrouping(d.predictGrouping)
      .withMaterializeChronoPrefix(d.materializeChronoPrefix)
      .withShareChronoPrefix(d.shareChronoPrefix)
    assert(VarkaLoopEmitter.guardsForTest(roots.asJava, 2, 1, pinned).get(producer).arms()
      .size == 2)
    val none: Seq[Int => Boolean] = Seq.fill(2)((_: Int) => false)
    val bit = VarkaFusedKernel.STATUS_DAY_PRODUCER
    val variants = Seq("pinned" -> pinned) ++ (if (o == pinned) Nil else Seq("unpinned" -> o))
    for ((variant, eo) <- variants; (label, past) <- Seq(
        ("row 1 past the range under b's arm", true), ("every day in range", false))) {
      val data = Array.tabulate(2, length) { (c, i) =>
        val day = if (i % 2 == 0) 100L else cut + 100L
        if (c == 0) day
        else if (past && i == 1) VarkaChrono.NARROW_MAX_DAYS + 1L - day
        else (i % 5).toLong
      }
      val name =
        s"org.apache.spark.sql.varka.execution.VarkaGuardLoaded${classCounter.incrementAndGet()}"
      val bytes = VarkaLoopEmitter.emit(name, roots.asJava, 2, 1, null, null, eo)
      if (eo eq pinned) {
        val methods = VarkaEmitterTestSupport.methodNames(bytes).asScala
        assert(methods.contains("loopDense1") && methods.contains("scratchBytesPerRow"),
          s"$label: the outputs should split into two groups over a materialized prefix: $methods")
      }
      val st = VarkaKernelCheck.runEachBodyStatus(label, name, bytes, roots, 2, Array(cut),
        VarkaKernelCheck.Batch(length, none, data.map(_.map(_.toInt)), forceMasked = false))
      if (past) {
        assert(st.forall(_ == bit), s"$variant, $label: statuses $st, every body must decline")
      } else {
        assert(st.forall(_ == 0), s"$variant, $label: statuses $st")
        assert(VarkaKernelCheck.runAndCompare(label, name, bytes, roots, 2, Array(cut),
          VarkaKernelCheck.Batch(length, none, data.map(_.map(_.toInt)), forceMasked = false)),
          s"$variant, $label: a batch in range declined or answered wrongly")
      }
    }
  }

  test("a guard inside the condition of an arm it sits under is unqualified, and its kernel " +
      "verifies") {
    // if (if (c0 < c3) c1 + c2 else c3 > c3) c1 + c2 else c3: the checked sum is used under an
    // arm nested in the outer condition and under the outer then arm, so one of its chains is
    // qualified by the very condition the sum is computed inside, before that condition's word
    // exists. Found by the long-lane fuzzer's untaken-arm variant as a class that failed to
    // verify; the guard is unqualified there, which the verdict reads too.
    val sum = new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(1), new ColumnRef(2))
    val inner = new IfElse(new Compare(CompareOp.LT, new ColumnRef(0), new ColumnRef(3)), sum,
      new ColumnRef(3))
    val root = new IfElse(new Compare(CompareOp.GT, inner, new ColumnRef(3)), sum,
      new ColumnRef(3))
    val roots = Seq[VarkaVectorIR](root)
    val o = options.withGuardUnderArm(true)
    assert(VarkaLoopEmitter.guardsForTest(roots.asJava, 4, 0, o).get(sum).arms().isEmpty)
    val none: Seq[Int => Boolean] = Seq.fill(4)((_: Int) => false)
    val bit = VarkaFusedKernel.STATUS_INT_OVERFLOW
    // Row 3 overflows the sum and takes neither arm reading it (c0 = c3): unqualified, its guard
    // may fire; elsewhere nothing overflows and the batch is answered.
    for ((label, overflow) <- Seq(("an overflow", true), ("no overflow", false))) {
      val data = Array.tabulate(4, length) { (c, i) =>
        c match {
          case 1 => if (overflow && i == 3) Int.MaxValue.toLong else 1L
          case _ => 2L
        }
      }
      val verdict = VarkaGuardSpec.verdict(roots, 4, Array.empty, o, long = false,
        rowsOf(data, none))
      val name =
        s"org.apache.spark.sql.varka.execution.VarkaGuardOwnCond${classCounter.incrementAndGet()}"
      val bytes = VarkaLoopEmitter.emit(name, roots.asJava, 4, 0, null, null, o)
      val st = VarkaKernelCheck.runEachBodyStatus(label, name, bytes, roots, 4, Array.empty,
        VarkaKernelCheck.Batch(length, none, data.map(_.map(_.toInt)), forceMasked = false))
      assert(st.forall(verdict.admits), s"$label: statuses $st, verdict $verdict")
      assert(overflow || st.forall(_ == 0), s"$label: statuses $st")
      assert(!overflow || verdict == Verdict(0, bit), s"$label: verdict $verdict")
    }
  }

  // ---------------------------------------------------------------------------------------------
  // A guard in a condition under an arm (VARKA-609)
  // ---------------------------------------------------------------------------------------------

  /**
   * The int and the long lane, each at the JVM's own width: this JVM keeps one species per lane
   * type, and the matrix's {@code lanesOverride} configurations run these at the other widths.
   */
  private val condLanes = Seq(false, true)

  /** A column, a literal of zero and a checked operation on two columns, at one lane. */
  private case class Lanes(long: Boolean) {
    private val lane = if (long) LaneType.LONG else LaneType.INT
    val max: Long = if (long) Long.MaxValue else Int.MaxValue.toLong
    val zero = new LiteralSlot(0, lane)
    def col(c: Int): ColumnRef = new ColumnRef(c, lane)
    def checked(op: IntOp, l: Int, r: Int): IntArith =
      new IntArith(op, Overflow.FAIL, col(l), col(r))
    def lt(a: VarkaVectorIR, b: VarkaVectorIR): Compare = new Compare(CompareOp.LT, a, b)
    def gt(a: VarkaVectorIR, b: VarkaVectorIR): Compare = new Compare(CompareOp.GT, a, b)
  }

  /**
   * Runs `roots` through both bodies with row `at` set to `row`, its column `nulled` null, over a
   * filler that overflows nothing: each body's status must be `expected`'s, the batch's own body
   * first, and one its verdict admits. A batch both bodies answer is compared with the reference.
   */
  private def condCase(label: String, roots: Seq[VarkaVectorIR], o: VarkaEmitOptions,
      ls: Lanes, at: Int, row: Seq[Long], nulled: Option[Int], expected: Seq[Int]): Unit = {
    val numInputs = row.size
    val data = Array.tabulate(numInputs, length)((c, i) => if (i == at) row(c) else 1L)
    val patterns: Seq[Int => Boolean] =
      (0 until numInputs).map(c => (i: Int) => nulled.contains(c) && i == at)
    val name =
      s"org.apache.spark.sql.varka.execution.VarkaGuardCond${classCounter.incrementAndGet()}"
    val bytes = VarkaLoopEmitter.emit(name, roots.asJava, numInputs, 1, null, null, o)
    val context = s"$label, row $at, long=${ls.long}"
    val statuses = if (ls.long) {
      VarkaKernelCheck.runEachBodyLongStatus(context, name, bytes, roots, numInputs, Array(0L),
        VarkaKernelCheck.LongBatch(length, patterns, data, forceMasked = false))
    } else {
      VarkaKernelCheck.runEachBodyStatus(context, name, bytes, roots, numInputs, Array(0),
        VarkaKernelCheck.Batch(length, patterns, data.map(_.map(_.toInt)), forceMasked = false))
    }
    assert(statuses == expected, s"$context: statuses $statuses")
    val other = VarkaKernelCheck.otherBody(numInputs, length, patterns, false).map(_._1)
    for ((s, p) <- statuses.zip(patterns +: other.toSeq)) {
      val verdict = VarkaGuardSpec.verdict(roots, numInputs, Array(0L), o, ls.long,
        rowsOf(data, p))
      assert(verdict.admits(s), s"$context: status $s, verdict $verdict")
    }
    if (expected.forall(_ == 0)) {
      val answered = if (ls.long) {
        VarkaKernelCheck.runAndCompareLong(context, name, bytes, roots, numInputs, Array(0L),
          VarkaKernelCheck.LongBatch(length, patterns, data, forceMasked = false))
      } else {
        VarkaKernelCheck.runAndCompare(context, name, bytes, roots, numInputs, Array(0),
          VarkaKernelCheck.Batch(length, patterns, data.map(_.map(_.toInt)), forceMasked = false))
      }
      assert(answered, s"$context: declined")
    }
  }

  private def condOptions: VarkaEmitOptions = options.withGuardUnderArm(true)

  /** The number of steps of each chain qualifying `node`'s guard. */
  private def chainLengths(roots: Seq[VarkaVectorIR], numInputs: Int, o: VarkaEmitOptions,
      node: VarkaVectorIR): Seq[Int] =
    VarkaLoopEmitter.guardsForTest(roots.asJava, numInputs, 1, o).get(node).arms().asScala
      .map(_.size).toSeq

  private val overflowBit = VarkaFusedKernel.STATUS_INT_OVERFLOW
  private val answers = Seq(0, 0)
  private val declines = Seq(overflowBit, overflowBit)

  test("a guard in the condition of an IfElse under an outer arm is qualified by that arm") {
    // if (c0 < 0) (if (c1 + c2 > c3) c4 else c3) else c3 with a checked sum, and the same with
    // the sum as the then value too, so that the condition and the arm share it. Row `at`
    // overflows the sum: it declines the batch where c0 takes the outer arm and not where c0
    // does not, or is null. The null case's second body has no nulls, so it reads c0's value.
    for (long <- condLanes) {
      val ls = Lanes(long)
      val o = condOptions
      val sum = ls.checked(IntOp.ADD, 1, 2)
      val thenValues = Seq[(String, VarkaVectorIR)]("condition only" -> ls.col(4),
        "condition and arm" -> sum)
      for ((shape, thenValue) <- thenValues) {
        val roots = Seq[VarkaVectorIR](new IfElse(ls.lt(ls.col(0), ls.zero),
          new IfElse(ls.gt(sum, ls.col(3)), thenValue, ls.col(3)), ls.col(3)))
        assert(chainLengths(roots, 5, o, sum) == Seq(1), shape)
        for ((at, _) <- positions) {
          def row(c0: Long): Seq[Long] = Seq(c0, ls.max, 1L, 1L, 1L)
          condCase(s"$shape, arm untaken", roots, o, ls, at, row(5L), None, answers)
          condCase(s"$shape, arm taken", roots, o, ls, at, row(-5L), None, declines)
          condCase(s"$shape, null outer condition", roots, o, ls, at, row(-5L), Some(0),
            Seq(0, overflowBit))
        }
      }
    }
  }

  test("a guard in a condition under an else arm condemns a lane whose condition is null") {
    // if (c0 < 0) c3 else (if (c1 + c2 > c3) c4 else c3): an unknown outer condition takes the
    // else arm, so a null c0 reaches the inner condition and its overflow declines the batch. The
    // second body of the null case has no nulls and c0 takes the then arm, so it answers.
    for (long <- condLanes) {
      val ls = Lanes(long)
      val o = condOptions
      val sum = ls.checked(IntOp.ADD, 1, 2)
      val roots = Seq[VarkaVectorIR](new IfElse(ls.lt(ls.col(0), ls.zero), ls.col(3),
        new IfElse(ls.gt(sum, ls.col(3)), ls.col(4), ls.col(3))))
      assert(chainLengths(roots, 5, o, sum) == Seq(1))
      for ((at, _) <- positions) {
        def row(c0: Long): Seq[Long] = Seq(c0, ls.max, 1L, 1L, 1L)
        condCase("else arm untaken", roots, o, ls, at, row(-5L), None, answers)
        condCase("else arm taken", roots, o, ls, at, row(5L), None, declines)
        condCase("null outer condition", roots, o, ls, at, row(-5L), Some(0),
          Seq(overflowBit, 0))
      }
    }
  }

  test("a guard in a condition under nested arms condemns only where every arm is taken") {
    // The checked sum sits in the condition of an IfElse under two arms (c0 < 0 and c3 < 0), and
    // then in the condition of an IfElse that is itself inside a condition under the first arm.
    // Either way it condemns only a row that both of c0 and c3 select.
    for (long <- condLanes) {
      val ls = Lanes(long)
      val o = condOptions
      val sum = ls.checked(IntOp.ADD, 1, 2)
      val c0 = ls.lt(ls.col(0), ls.zero)
      val c3 = ls.lt(ls.col(3), ls.zero)
      val twoArms = new IfElse(c0, new IfElse(c3,
        new IfElse(ls.gt(sum, ls.zero), ls.col(4), ls.col(5)), ls.col(5)), ls.col(5))
      val inCondition = new IfElse(c0, new IfElse(
        ls.gt(new IfElse(c3, new IfElse(ls.gt(sum, ls.zero), ls.col(4), ls.col(5)), ls.col(5)),
          ls.zero), ls.col(4), ls.col(5)), ls.col(5))
      for ((shape, root) <- Seq("two arms" -> twoArms, "in a condition" -> inCondition)) {
        val roots = Seq[VarkaVectorIR](root)
        assert(chainLengths(roots, 6, o, sum) == Seq(2), shape)
        for ((at, _) <- positions) {
          def row(a: Long, b: Long): Seq[Long] = Seq(a, ls.max, 1L, b, 1L, 1L)
          condCase(s"$shape, both arms", roots, o, ls, at, row(-5L, -5L), None, declines)
          condCase(s"$shape, not the first", roots, o, ls, at, row(5L, -5L), None, answers)
          condCase(s"$shape, not the second", roots, o, ls, at, row(-5L, 5L), None, answers)
        }
      }
    }
  }

  test("a guard shared by a condition under one arm and the value of another condemns where " +
      "either is live") {
    // a = if (c0 < 0) (if (c1 + c2 > 0) c4 else c3) else c3 and b = if (c0 > 0) c1 + c2 else c3:
    // one checked sum, in a condition under one arm and the value of another, so two chains. A
    // row with c0 = 0 takes neither and its overflow condemns nothing.
    for (long <- condLanes) {
      val ls = Lanes(long)
      val o = condOptions
      val sum = ls.checked(IntOp.ADD, 1, 2)
      val roots = Seq[VarkaVectorIR](
        new IfElse(ls.lt(ls.col(0), ls.zero),
          new IfElse(ls.gt(sum, ls.zero), ls.col(4), ls.col(3)), ls.col(3)),
        new IfElse(ls.gt(ls.col(0), ls.zero), sum, ls.col(3)))
      assert(chainLengths(roots, 5, o, sum) == Seq(1, 1))
      for ((at, _) <- positions) {
        def row(c0: Long): Seq[Long] = Seq(c0, ls.max, 1L, 1L, 1L)
        condCase("neither arm", roots, o, ls, at, row(0L), None, answers)
        condCase("the condition's arm", roots, o, ls, at, row(-5L), None, declines)
        condCase("the value's arm", roots, o, ls, at, row(5L), None, declines)
      }
    }
  }

  test("a one-chain guard inside a condition emitted ahead of the outputs reads conditions " +
      "already emitted") {
    // n = c1 + c2 and g = c1 - c2, checked. a = if (c0 < 0) (if (n > 0) g else c3) else c3 and
    // b = if (c0 > 0) g else c3. g has two chains, so their conditions are emitted ahead of the
    // outputs, and n > 0 is one: computing it runs n's guard, which reads c0 < 0, so that must
    // be emitted before it, in either order of the outputs.
    for (long <- condLanes) {
      val ls = Lanes(long)
      val o = condOptions
      val n = ls.checked(IntOp.ADD, 1, 2)
      val g = ls.checked(IntOp.SUB, 1, 2)
      val a = new IfElse(ls.lt(ls.col(0), ls.zero),
        new IfElse(ls.gt(n, ls.zero), g, ls.col(3)), ls.col(3))
      val b = new IfElse(ls.gt(ls.col(0), ls.zero), g, ls.col(3))
      for ((order, roots) <- Seq("a, b" -> Seq[VarkaVectorIR](a, b),
          "b, a" -> Seq[VarkaVectorIR](b, a))) {
        assert(chainLengths(roots, 4, o, n) == Seq(1), order)
        assert(chainLengths(roots, 4, o, g).sorted == Seq(1, 2), order)
        for ((at, _) <- positions) {
          // c1 + c2 overflows and c1 - c2 does not: only a's condition reads the sum.
          def sumOver(c0: Long): Seq[Long] = Seq(c0, ls.max, 1L, 1L)
          condCase(s"$order, n overflows, a's arm", roots, o, ls, at, sumOver(-5L), None,
            declines)
          condCase(s"$order, n overflows, b's arm", roots, o, ls, at, sumOver(5L), None,
            answers)
          condCase(s"$order, n overflows, neither", roots, o, ls, at, sumOver(0L), None,
            answers)
          // c1 - c2 overflows and c1 + c2 does not, and is positive, so a takes g.
          def differenceOver(c0: Long): Seq[Long] = Seq(c0, ls.max, -1L, 1L)
          condCase(s"$order, g overflows, a's arm", roots, o, ls, at, differenceOver(-5L), None,
            declines)
          condCase(s"$order, g overflows, b's arm", roots, o, ls, at, differenceOver(5L), None,
            declines)
          condCase(s"$order, g overflows, neither", roots, o, ls, at, differenceOver(0L), None,
            answers)
        }
      }
    }
  }

  test("a guard inside the condition of an arm it sits under stays unqualified under an outer " +
      "arm") {
    // The shape of the test above that names the guard unqualified, under if (c0 > 0): the sum
    // now meets the chains of the outer arm and each of the two inner ones, and the walk's pass
    // still finds it inside the condition of an arm it is qualified by.
    val sum = new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(1), new ColumnRef(2))
    val inner = new IfElse(new Compare(CompareOp.LT, new ColumnRef(0), new ColumnRef(3)), sum,
      new ColumnRef(3))
    val root = new IfElse(new Compare(CompareOp.GT, inner, new ColumnRef(3)), sum,
      new ColumnRef(3))
    val roots = Seq[VarkaVectorIR](new IfElse(
      new Compare(CompareOp.GT, new ColumnRef(0), new LiteralSlot(0)), root, new ColumnRef(3)))
    val o = condOptions
    val ls = Lanes(long = false)
    assert(VarkaLoopEmitter.guardsForTest(roots.asJava, 4, 1, o).get(sum).arms().isEmpty)
    for ((at, _) <- positions) {
      condCase("an overflow", roots, o, ls, at, Seq(2L, ls.max, 2L, 2L), None, declines)
      condCase("no overflow", roots, o, ls, at, Seq(2L, 2L, 2L, 2L), None, answers)
    }
  }

  test("a guard of several chains inside the condition another guard's chain is emitted first " +
      "for finds its own chains' conditions emitted") {
    // r1 = if (c0 > c3) g else c3 and r2 = if (cond) g else c3, g = c1 - c2 checked: g has two
    // chains, so both conditions are emitted ahead of the outputs, r1's first. r2's condition is
    // if (c0 < c3) h else c3 < if (c0 > c2) h else c3, h = c1 + c2 checked, so emitting it
    // computes h under the first inner arm, and h's guard ORs its two chains, the second inner
    // condition's among them, which is not yet emitted: the body once read its missing slot and
    // threw, and the task fell back to the row path. Each guard's chain conditions are now
    // emitted before the condition that holds it.
    val g = new IntArith(IntOp.SUB, Overflow.FAIL, new ColumnRef(1), new ColumnRef(2))
    val h = new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(1), new ColumnRef(2))
    val c = new IfElse(new Compare(CompareOp.LT, new ColumnRef(0), new ColumnRef(3)), h,
      new ColumnRef(3))
    val d = new IfElse(new Compare(CompareOp.GT, new ColumnRef(0), new ColumnRef(2)), h,
      new ColumnRef(3))
    val r1 = new IfElse(new Compare(CompareOp.GT, new ColumnRef(0), new ColumnRef(3)), g,
      new ColumnRef(3))
    val r2 = new IfElse(new Compare(CompareOp.LT, c, d), g, new ColumnRef(3))
    val roots = Seq[VarkaVectorIR](r1, r2)
    val o = options.withGuardUnderArm(true)
    val guards = VarkaLoopEmitter.guardsForTest(roots.asJava, 4, 0, o)
    assert(guards.get(g).arms().size == 2, s"g's chains: ${guards.get(g).arms()}")
    assert(guards.get(h).arms().size == 2, s"h's chains: ${guards.get(h).arms()}")
    val none: Seq[Int => Boolean] = Seq.fill(4)((_: Int) => false)
    val nulls: Seq[Int => Boolean] = Seq.tabulate(4)(k => (i: Int) => (i + k) % 5 == 0)
    // Row 3 overflows both sums where `overflow`; c0 decides which arms read them.
    for ((label, overflow, c0) <- Seq(("no overflow", false, 1L), ("an overflow", true, 1L),
        ("an overflow at c0 = c3", true, 2L))) {
      val data = Array.tabulate(4, length) { (col, i) =>
        col match {
          case 0 => if (i == 3) c0 else (i % 4).toLong
          case 1 => if (overflow && i == 3) Int.MaxValue.toLong else i.toLong
          case 2 => if (overflow && i == 3) Int.MinValue.toLong + 1 else 2L
          case _ => 2L
        }
      }
      val name =
        s"org.apache.spark.sql.varka.execution.VarkaGuardNested${classCounter.incrementAndGet()}"
      val bytes = VarkaLoopEmitter.emit(name, roots.asJava, 4, 0, null, null, o)
      val verdict = VarkaGuardSpec.verdict(roots, 4, Array.empty, o, long = false,
        rowsOf(data, none))
      val st = VarkaKernelCheck.runEachBodyStatus(label, name, bytes, roots, 4, Array.empty,
        VarkaKernelCheck.Batch(length, none, data.map(_.map(_.toInt)), forceMasked = false))
      assert(st.forall(verdict.admits), s"$label: statuses $st, verdict $verdict")
      if (!overflow) {
        assert(st.forall(_ == 0), s"$label: statuses $st")
        for ((p, masked) <- Seq((none, false), (nulls, true))) {
          assert(VarkaKernelCheck.runAndCompare(s"$label, masked=$masked", name, bytes, roots, 4,
            Array.empty, VarkaKernelCheck.Batch(length, p, data.map(_.map(_.toInt)), masked)),
            s"$label: a batch with no overflow declined")
        }
      }
    }
  }

  test("two guards each inside the other's chain condition are emitted unqualified") {
    // g = c1 - c2 and h = c1 + c2, checked. r1 = if (cA) g else c3 and r2 = if (cB) h else c3,
    // where cA = (if (c0 < c3) h else c3) > c0 and cB = (if (c0 > c2) g else c3) > c0. Each guard
    // has two chains: g under r1's then arm and the arm in cB, h under r2's and the arm in cA. So
    // g's guard reads cA, which computes h, whose guard reads cB, which computes g: no order
    // emits both conditions before both guards, and the kernel once failed to verify (Bad local
    // variable type in loopDense0). Both guards are now unqualified, each condemning wherever
    // its node is computed; the nested shape above, with no cycle, keeps its two chains.
    val g = new IntArith(IntOp.SUB, Overflow.FAIL, new ColumnRef(1), new ColumnRef(2))
    val h = new IntArith(IntOp.ADD, Overflow.FAIL, new ColumnRef(1), new ColumnRef(2))
    val cA = new Compare(CompareOp.GT, new IfElse(new Compare(CompareOp.LT, new ColumnRef(0),
      new ColumnRef(3)), h, new ColumnRef(3)), new ColumnRef(0))
    val cB = new Compare(CompareOp.GT, new IfElse(new Compare(CompareOp.GT, new ColumnRef(0),
      new ColumnRef(2)), g, new ColumnRef(3)), new ColumnRef(0))
    val roots = Seq[VarkaVectorIR](new IfElse(cA, g, new ColumnRef(3)),
      new IfElse(cB, h, new ColumnRef(3)))
    val o = options.withGuardUnderArm(true)
    val guards = VarkaLoopEmitter.guardsForTest(roots.asJava, 4, 0, o)
    assert(guards.get(g).arms().isEmpty, s"g's chains: ${guards.get(g).arms()}")
    assert(guards.get(h).arms().isEmpty, s"h's chains: ${guards.get(h).arms()}")
    // Without the cycle, each keeps the two chains: r2's condition is c0 > c2 in place of cB.
    val acyclic = Seq[VarkaVectorIR](roots.head,
      new IfElse(new Compare(CompareOp.GT, new ColumnRef(0), new ColumnRef(2)), h,
        new ColumnRef(3)))
    val acyclicGuards = VarkaLoopEmitter.guardsForTest(acyclic.asJava, 4, 0, o)
    assert(acyclicGuards.get(h).arms().size == 2, s"h's chains: ${acyclicGuards.get(h).arms()}")
    val none: Seq[Int => Boolean] = Seq.fill(4)((_: Int) => false)
    val nulls: Seq[Int => Boolean] = Seq.tabulate(4)(k => (i: Int) => (i + k) % 5 == 0)
    for ((label, overflow) <- Seq(("no overflow", false), ("an overflow", true))) {
      val data = Array.tabulate(4, length) { (col, i) =>
        col match {
          case 0 => (i % 4).toLong
          case 1 => if (overflow && i == 3) Int.MaxValue.toLong else i.toLong
          case 2 => if (overflow && i == 3) Int.MinValue.toLong + 1 else 2L
          case _ => 2L
        }
      }
      val name =
        s"org.apache.spark.sql.varka.execution.VarkaGuardCycle${classCounter.incrementAndGet()}"
      val bytes = VarkaLoopEmitter.emit(name, roots.asJava, 4, 0, null, null, o)
      val verdict = VarkaGuardSpec.verdict(roots, 4, Array.empty, o, long = false,
        rowsOf(data, none))
      val st = VarkaKernelCheck.runEachBodyStatus(label, name, bytes, roots, 4, Array.empty,
        VarkaKernelCheck.Batch(length, none, data.map(_.map(_.toInt)), forceMasked = false))
      assert(st.forall(verdict.admits), s"$label: statuses $st, verdict $verdict")
      if (!overflow) {
        assert(st.forall(_ == 0), s"$label: statuses $st")
        for ((p, masked) <- Seq((none, false), (nulls, true))) {
          assert(VarkaKernelCheck.runAndCompare(s"$label, masked=$masked", name, bytes, roots, 4,
            Array.empty, VarkaKernelCheck.Batch(length, p, data.map(_.map(_.toInt)), masked)),
            s"$label: a batch with no overflow declined")
        }
      }
    }
  }

  test("a body that asks what it reaches before its reach is set fails by name") {
    // reaches() once answered false for every node when setReach had not run, so a body emitted
    // without it skipped its guards' arm conditions with no error, and a guard of several chains
    // read a mask local never stored.
    val s = new Slots(1, 1)
    val e = intercept[org.apache.spark.SparkIllegalStateException](s.reaches(new ColumnRef(0)))
    assert(e.getMessage.contains("Slots.setReach"), e.getMessage)
    s.setReach(java.util.Set.of[VarkaVectorIR](new ColumnRef(0)))
    assert(s.reaches(new ColumnRef(0)) && !s.reaches(new ColumnRef(1)))
  }

  test("a guard above a FAIL lane that overflowed may fire on the wrapped value, and the kernel " +
      "names both reasons") {
    // `d - ym` at the one count whose negation overflows: `AddMonths(c0, IntNeg(FAIL, c1))`. The
    // negation condemns the batch, its lane keeps the wrapped Int.MinValue and stays valid, and
    // the month count reads it and fires too; the reference evaluator has no value for an
    // overflowed FAIL lane, so the verdict allows the count's bit rather than requiring it. Found
    // by the coverage rows' partitions (VARKA-279 9.2), where one batch per row had hidden it
    // behind the OR of the batch's rows. One in from the overflow, the negation is the int's top
    // and the count alone fires; an ordinary count is answered.
    val root = new AddMonths(new ColumnRef(0), new IntNeg(Overflow.FAIL, new ColumnRef(1)))
    val o = VarkaFusedKernel.STATUS_INT_OVERFLOW
    val m = VarkaFusedKernel.STATUS_MONTH_COUNT
    val none: Seq[Int => Boolean] = Seq.fill(2)((_: Int) => false)
    val cases = Seq(
      ("the count whose negation overflows", Int.MinValue.toLong, Verdict(o, m), o | m),
      ("the count whose negation is the int's top", Int.MinValue + 1L, Verdict(m, 0), m),
      ("an ordinary count", -5L, VarkaGuardSpec.Answer, 0))
    for ((label, count, expected, status) <- cases) {
      val data = Array.tabulate(2, length)((c, i) => if (c == 0) 0L else if (i == 3) count else 7L)
      val verdict = VarkaGuardSpec.verdict(Seq(root), 2, Array.empty, options, long = false,
        rowsOf(data, none))
      assert(verdict == expected, s"$label: verdict $verdict")
      val name =
        s"org.apache.spark.sql.varka.execution.VarkaGuardWrapped${classCounter.incrementAndGet()}"
      val bytes = VarkaLoopEmitter.emit(name, Seq[VarkaVectorIR](root).asJava, 2, 0, null, null,
        options)
      val st = VarkaKernelCheck.runEachBodyStatus(label, name, bytes, Seq(root), 2, Array.empty,
        VarkaKernelCheck.Batch(length, none, data.map(_.map(_.toInt)), forceMasked = false))
      assert(st.forall(_ == status), s"$label: statuses $st, the kernel should give $status")
      assert(st.forall(verdict.admits), s"$label: statuses $st, verdict $verdict")
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The input bound
  // ---------------------------------------------------------------------------------------------

  test("the per-batch input bound admits its limits and refuses one past, in a full vector " +
      "lane and the epilogue lane, and never on a null") {
    // CAST(i AS INTERVAL DAY)'s bound, as VarkaChronoCompiler records it: the evaluator declines
    // a batch with a live lane outside it before the kernel runs (IntRangeOps.allWithin).
    val limit = VarkaChrono.INTERVAL_DAY_LIMIT_DAYS
    def within(at: Int, value: Long, nulled: Boolean): Boolean =
      IntRangeOpsSuite.allWithin(Array.tabulate(length)(i => if (i == at) value.toInt else 7),
        i => nulled && i == at, -limit, limit)
    // The bound as written, then each end moved by one each way on the expectation's side: every
    // move must turn some edge against it, so neither end is checked vacuously.
    for ((dLo, dHi) <- Seq((0L, 0L), (1L, 0L), (-1L, 0L), (0L, 1L), (0L, -1L))) {
      val cases = for ((label, v) <- around(-limit.toLong, limit.toLong);
          (at, where) <- positions; nulled <- Seq(false, true)) yield {
        val expected = nulled || (v >= -limit + dLo && v <= limit + dHi)
        (s"$label in $where${if (nulled) ", null" else ""}", within(at, v, nulled) == expected)
      }
      if (dLo == 0 && dHi == 0) {
        val wrong = cases.filterNot(_._2)
        assert(wrong.isEmpty, s"the input bound disagrees at: ${wrong.map(_._1).mkString("; ")}")
      } else {
        assert(cases.exists(!_._2),
          s"the input bound moved by ($dLo, $dHi) agrees with every edge")
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The column bound, through the compiler (VARKA-379)
  // ---------------------------------------------------------------------------------------------

  test("VARKA-379: the column bound is checked in the kernel's own loop, in both bodies, in a " +
      "full lane group and the tail, and in a split method, by a min and a max in the loop") {
    // The compiler guards a date column whose bound an admission rested on; this drives the
    // kernels it builds. A day one past the bound declines the batch in a full lane group (row
    // 0) and in the tail (row 16 of 17), in the dense body and in the masked one, the loop's
    // guard a min and a max compared once after the loop. The guard reads the column's stored
    // days and not its validity (VARKA-379 11); the harness stores the bound's own ends under a
    // null of such a column (VarkaKernelChecks.storedUnderNull), so a batch whose only far days
    // are under null rows is answered by its own, masked body, and declined by the dense one once
    // its nulls are cleared and those days read as valid. The masked body forced over a batch
    // with no nulls answers inside the bound and declines one far day. The split
    // shape puts the guarded output in a method of its own, last, so its guard is in a group
    // method other than the first: the budget of 700 bytes holds the guarded month's loop under
    // every validity form (506 bytes at the defaults, 611 masked with validityByBitmap off) and
    // not the two outputs before it with it (803). At the JVM's own width, one species per test JVM
    // (VARKA-246): the gate runs the suite at the host's width and under -XX:MaxVectorSize=16,
    // and row 16 is past every whole lane group at 128, 256 and 512 bits.
    val d = AttributeReference("d", DateType)()
    val d2 = AttributeReference("d2", DateType)()
    val bit = VarkaFusedKernel.STATUS_VALUE_RANGE
    val shapes: Seq[(String, Seq[Expression], Int)] = Seq(
      ("year(d)", Seq(SqlYear(d)), -1),
      ("datediff(d, d2) + 1 under ANSI", Seq(Add(SqlDateDiff(d, d2), Literal(1), EvalMode.ANSI)),
        -1),
      ("a kernel split by output, the guarded one last",
        Seq(SqlDayOfWeek(d2), SqlWeekDay(d2), SqlMonth(d)), 700))
    var batches = 0
    for ((name, entries, budget) <- shapes) {
      val base = VarkaMatrix.base.withExactRefusalStatus(true).withSeveralKernels(false)
      val o = if (budget > 0) base.withMethodByteBudget(budget) else base
      val named = entries.map(e => Alias(e, "c")())
      val compiled = VarkaExpressionCompiler.compile(named, Seq(d, d2), o).toScala.getOrElse(
        fail(s"$name does not fuse: " + VarkaExpressionCompiler.declines(named, Seq(d, d2), o)))
      val roots = compiled.outputs.asScala.toSeq
      val numInputs = compiled.inputOrdinals.size
      // The kernel inputs the compiler guarded: the date columns the bound is checked on.
      def guardedIn(n: VarkaVectorIR): Set[Int] = n match {
        case g: GuardedRange => g.child() match {
          case c: ColumnRef => Set(c.ordinal())
          case other => guardedIn(other)
        }
        case other => VarkaVectorIR.childrenOf(other).toSeq.flatMap(guardedIn).toSet
      }
      val guardedInputs = roots.flatMap(guardedIn).toSet
      assert(guardedInputs.nonEmpty, s"$name: no column is guarded in ${roots.mkString("; ")}")
      assert(compiled.inputBounds.isEmpty, s"$name: the bound reached the evaluator's pre-pass")
      val className =
        s"org.apache.spark.sql.varka.execution.VarkaColumnBound${classCounter.incrementAndGet()}"
      val bytes = VarkaLoopEmitter.emit(className, compiled.outputs, numInputs,
        compiled.numLiterals, null, null, o)
      if (budget > 0) {
        // The guard's bound is a constant in the method that holds it: a group's loop other than
        // the first, the outputs before the guarded one having filled that.
        val bodies = VarkaEmitterTestSupport.methodBodies(bytes).asScala
        val loops = bodies.keys.filter(_.startsWith("loopDense")).toSeq
        val guarding =
          loops.filter(m => bodies(m).contains(VarkaChrono.CONTRACT_MAX_DAYS.toString))
        assert(loops.size >= 2 && guarding.nonEmpty &&
          !guarding.exists(_.startsWith("loopDense0(")),
          s"$name: loop methods ${loops.mkString(", ")}, the guard in ${guarding.mkString(", ")}")
      }
      val lits = compiled.literals.asScala.map(_.intValue).toArray
      for (k <- guardedInputs) {
        // (label, the rows holding a far day, the rows null in column k, forced masked, each
        //  body's status: its own, then the other's, which clears the nulls and keeps the data)
        val cases: Seq[(String, Set[Int], Set[Int], Boolean, Seq[Int])] = Seq(
          ("every day inside", Set.empty, Set.empty, false, Seq(0, 0)),
          ("a far day in a full lane group, dense", Set(0), Set.empty, false, Seq(bit, bit)),
          ("a far day in the tail, dense", Set(16), Set.empty, false, Seq(bit, bit)),
          ("a far day in a full lane group, masked", Set(0), Set(5), false, Seq(bit, bit)),
          ("a far day in the tail, masked", Set(16), Set(5), false, Seq(bit, bit)),
          ("every day inside, masked body forced", Set.empty, Set.empty, true, Seq(0, 0)),
          ("a far day in a full lane group, masked body forced", Set(0), Set.empty, true,
            Seq(bit, bit)),
          ("a far day in the tail, masked body forced", Set(16), Set.empty, true, Seq(bit, bit)),
          // The masked body runs null rows over what the harness stores under them, the
          // bound's ends; the other body clears the nulls and keeps the data.
          ("poison under nulls in a lane group and the tail", Set.empty, Set(3, 16), false,
            Seq(0, 0)),
          ("far days under nulls in a lane group and the tail", Set(3, 16), Set(3, 16), false,
            Seq(0, bit)))
        for ((label, far, nullRows, forced, want) <- cases) {
          val data = Array.tabulate(numInputs, length) { (c, i) =>
            if (c == k && far.contains(i)) VarkaChrono.CONTRACT_MAX_DAYS + 1 else 19000 + i * 400
          }
          val patterns: Seq[Int => Boolean] =
            (0 until numInputs).map(c => (i: Int) => c == k && nullRows.contains(i))
          val context = s"$name, input $k: $label"
          val st = VarkaKernelCheck.runEachBodyStatus(context, className, bytes, roots,
            numInputs, lits, VarkaKernelCheck.Batch(length, patterns, data, forceMasked = forced))
          assert(st == want, s"$context: statuses $st, want $want")
          batches += 1
        }
      }
    }
    // Three shapes, four guarded inputs among them, ten batches each.
    assert(batches == 4 * 10, s"$batches batches")
  }

  test("VARKA-379: in a projection split across kernels, the kernel holding the guard declines " +
      "a far day while the one before it serves") {
    // Under the op cap (the byte budget off) with several kernels, thirty-one entries over d2, 63
    // ops with d2's guard, fill the first kernel and the calendar fields over d are the second's,
    // the only one with a guard over d. A far day in d is declined by the second kernel after the
    // first has answered; the evaluator then sends the whole batch to the row engine, which
    // `VarkaFarDaySuite` checks end to end. Inside the bound both kernels answer as the reference
    // evaluator does.
    val d = AttributeReference("d", DateType)()
    val d2 = AttributeReference("d2", DateType)()
    val entries = (1 to 31).map(k => SqlDayOfWeek(SqlDateAdd(d2, Literal(k)))) ++
      (1 to 12).map(k => SqlYear(SqlDateAdd(d, Literal(k))))
    val o = VarkaMatrix.base.withMethodByteBudget(0).withSeveralKernels(true)
      .withExactRefusalStatus(true)
    val partial = VarkaExpressionCompiler.compilePartial(entries.map(e => Alias(e, "c")()),
      Seq(d, d2), o).toScala.getOrElse(fail("the projection does not fuse"))
    val kernels = partial.fused +: partial.more.asScala.toSeq
    assert(kernels.size == 2 && partial.declines.isEmpty, s"${kernels.size} kernels, " +
      s"declines ${partial.declines}")
    def guarded(n: VarkaVectorIR): Boolean =
      n.isInstanceOf[GuardedRange] || VarkaVectorIR.childrenOf(n).exists(guarded)
    // Each kernel guards the date column it shifts, so what sets them apart is who reads d.
    assert(kernels.map(_.outputs.asScala.exists(guarded)) == Seq(true, true))
    assert(kernels.map(_.inputOrdinals.asScala.toSeq) == Seq(Seq(1), Seq(0)),
      "the guard over d belongs to the second kernel alone")
    val bit = VarkaFusedKernel.STATUS_VALUE_RANGE
    for ((far, want) <- Seq(false -> Seq(0, 0), true -> Seq(0, bit))) {
      val statuses = kernels.map { k =>
        val roots = k.outputs.asScala.toSeq
        val numInputs = k.inputOrdinals.size
        val className =
          s"org.apache.spark.sql.varka.execution.VarkaColumnBound${classCounter.incrementAndGet()}"
        val bytes = VarkaLoopEmitter.emit(className, k.outputs, numInputs, k.numLiterals, null,
          null, o)
        // Kernel input i reads child column inputOrdinals(i): 0 is d, 1 is d2.
        val data = Array.tabulate(numInputs, length) { (c, i) =>
          if (far && k.inputOrdinals.get(c) == 0 && i == 16) VarkaChrono.CONTRACT_MAX_DAYS + 1
          else 19000 + i * 400
        }
        VarkaKernelCheck.runAndCompareStatus(s"kernel over ${k.inputOrdinals}, far=$far",
          className, bytes, roots, numInputs, k.literals.asScala.map(_.intValue).toArray,
          VarkaKernelCheck.Batch(length, Seq.fill(numInputs)((_: Int) => false), data,
            forceMasked = false), declineAllowed = true)
      }
      assert(statuses == want, s"far=$far: statuses $statuses, want $want")
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The verdict against the hand-written tests
  // ---------------------------------------------------------------------------------------------

  test("the verdict agrees with the cases the hand-written edge tests pin") {
    // Literal values from the tests that pinned each guard before this suite, so the verdict is
    // held to expectations written apart from it. One row each.
    val c0 = new ColumnRef(0)
    val c1 = new ColumnRef(1)
    val c2 = new ColumnRef(2)
    val m = VarkaFusedKernel.STATUS_MONTH_COUNT
    val y = VarkaFusedKernel.STATUS_MAKE_DATE
    val o = VarkaFusedKernel.STATUS_INT_OVERFLOW
    val r = VarkaFusedKernel.STATUS_VALUE_RANGE
    val p = VarkaFusedKernel.STATUS_DAY_PRODUCER
    val d = VarkaFusedKernel.STATUS_DAY_RANGE
    val composed = new Year(new GuardedDay(new AddMonths(new AddDays(c0, c1), c2)))
    val cases: Seq[(String, VarkaVectorIR, Boolean, Seq[Long], Int)] = Seq(
      // VarkaEmitterChronoSuite, "a column month count declines the batch" (~1404)
      ("month count 24564", new AddMonths(c0, c1), false, Seq(0L, 24564L), 0),
      ("month count 24565", new AddMonths(c0, c1), false, Seq(0L, 24565L), m),
      // VarkaEmitterArithmeticSuite, "a FAIL lane that overflows condemns the batch" (~504)
      ("Int.MaxValue + 1", new IntArith(IntOp.ADD, Overflow.FAIL, c0, c1), false,
        Seq(Int.MaxValue.toLong, 1L), o),
      ("Int.MaxValue + 0", new IntArith(IntOp.ADD, Overflow.FAIL, c0, c1), false,
        Seq(Int.MaxValue.toLong, 0L), 0),
      // VarkaEmitterLongLaneSuite, "a long-lane range guard" (~278): 0 to 86399999999999
      ("range -1", new GuardedRange(new ColumnRef(0, LaneType.LONG), 0L, 86399999999999L), true,
        Seq(-1L), r),
      ("range 86399999999999", new GuardedRange(new ColumnRef(0, LaneType.LONG), 0L,
        86399999999999L), true, Seq(86399999999999L), 0),
      // VarkaChronoSuite, "the scalar makeDate is LocalDate.of at the corners" (~289), under ANSI
      ("make_date(2024, 2, 29) ANSI", new MakeDate(c0, c1, c2, true), false,
        Seq(2024L, 2L, 29L), 0),
      ("make_date(2023, 2, 29) ANSI", new MakeDate(c0, c1, c2, true), false,
        Seq(2023L, 2L, 29L), y),
      ("make_date(2024, 13, 1) ANSI", new MakeDate(c0, c1, c2, true), false,
        Seq(2024L, 13L, 1L), y),
      ("make_date(2024, 13, 1) NULL", new MakeDate(c0, c1, c2, false), false,
        Seq(2024L, 13L, 1L), 0),
      // VarkaChronoSuite, "the make_date year limits are the whole years of the narrow range"
      // (~281): years -12799 and 33133 are the limits.
      ("make_date(-12799, 1, 1)", new MakeDate(c0, c1, c2, false), false,
        Seq(-12799L, 1L, 1L), 0),
      ("make_date(-12800, 1, 1)", new MakeDate(c0, c1, c2, false), false,
        Seq(-12800L, 1L, 1L), y),
      // VarkaEmitterChronoSuite, "a column-offset producer under a calendar node" (~1284)
      ("year(d + (NARROW_MAX + 1))", new Year(new AddDays(c0, c1)), false,
        Seq(0L, narrowHi + 1), p),
      ("month of a difference one day under the range", new Month(new SubDays(c0, c1)), false,
        Seq(0L, -(narrowLo - 1)), p),
      // VarkaEmitterChronoSuite, "the re-armed check fires on the composed day" (~102): the
      // producer in range, the month add carrying the day past it.
      ("composed day past the range", composed, false, Seq(narrowHi - 10, 5L, 1L), d),
      ("composed day inside", composed, false, Seq(1000L, 5L, 1L), 0))
    for ((label, root, long, row, bits) <- cases) {
      val v = VarkaGuardSpec.verdict(Seq(root), row.size, Array.empty, options, long,
        Seq(row.map(Some(_))))
      assert(v == Verdict(bits, 0), s"$label: verdict $v, the hand-written test pins $bits")
    }
  }

  test("VARKA-719: a wide decimal's check reads both words, not its low word's sign") {
    val r = VarkaFusedKernel.STATUS_VALUE_RANGE
    val lo = new DecimalWord(0, Word.LOW, 38)
    val hi = new DecimalWord(0, Word.HIGH, 38)
    // The class-K sum's check (VARKA-360c1): the wrapped words against +/- (10^38 - 1), the
    // guard 0 exactly where the value fits, over the two words of a 128-bit input.
    val top = DecimalWords.bound(38)
    val bottom = top.negate()
    val over = new CondValue(new Or(
      DecimalWords.compare(CompareOp.GT, lo, hi, new WordConst(top.lo()),
        new WordConst(top.hi())),
      DecimalWords.compare(CompareOp.LT, lo, hi, new WordConst(bottom.lo()),
        new WordConst(bottom.hi()))), LaneType.LONG)
    val guards = new VarkaGuardSpec.Guards(
      Seq[VarkaVectorIR](new GuardedRange(over, 0L, 0L, Overflow.FAIL)), 1, 0, options, true)

    def verdict(value: BigInteger, high: Option[Long]): Verdict = {
      val words = DecimalWords.of(value)
      val rows = Seq(Seq(Some(words.lo())))
      high match {
        case Some(h) =>
          VarkaGuardSpec.verdictWithHighs(guards, Array.empty[Long], Array.empty[Int], rows,
            Seq(Seq(h)), Nil)
        case None =>
          VarkaGuardSpec.verdict(guards, Array.empty[Long], Array.empty[Int], rows, Nil)
      }
    }

    val fit = top.value()
    val past = fit.add(BigInteger.ONE)
    val below = bottom.value().subtract(BigInteger.ONE)
    assert(verdict(fit, Some(DecimalWords.of(fit).hi())) == Verdict(0, 0),
      "10^38 - 1 fits")
    assert(verdict(bottom.value(), Some(DecimalWords.of(bottom.value()).hi())) == Verdict(0, 0),
      "-(10^38 - 1) fits")
    assert(verdict(past, Some(DecimalWords.of(past).hi())) == Verdict(r, 0),
      "10^38 declines")
    assert(verdict(below, Some(DecimalWords.of(below).hi())) == Verdict(r, 0),
      "-10^38 declines")
    // The planted check: without the high word the reader takes the low word's sign extension,
    // in whose value 10^38 fits, so the guard would pass a value the kernel declines.
    assert(verdict(past, None) == Verdict(0, 0),
      "the low word alone passes 10^38, so the test fails on a reader without both words")
  }
}
