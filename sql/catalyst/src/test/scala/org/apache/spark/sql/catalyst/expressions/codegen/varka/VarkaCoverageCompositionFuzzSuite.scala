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

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.Random

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.{Alias, And, Attribute, AttributeReference, DateAdd, Expression, MakeTimestamp, NamedExpression}
import org.apache.spark.sql.catalyst.expressions.codegen.{CompiledVarkaProjection, PartialVarkaProjection, VarkaConjunctOrder, VarkaConjunctSpec, VarkaExpressionCompiler}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaOutputSpec.{FusedOutput, KernelOutput}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCompositionCase.Entry
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType
import org.apache.spark.sql.catalyst.expressions.objects.StaticInvoke
import org.apache.spark.sql.catalyst.util.{DateTimeConstants, DateTimeUtils}
import org.apache.spark.sql.types.{BooleanType, ByteType, DataType, DayTimeIntervalType, DecimalType, DoubleType, FloatType, IntegerType, ShortType, TimestampType, TimeType}

/**
 * Random compositions of the coverage table, through the compiler to the emitter.
 *
 * `VarkaIrFuzzSuite` draws IR directly and so never sees the compiler admit anything; the
 * coverage suite compiles every documented expression alone and requires it to fuse. Between
 * the two is the path a wide query takes: many admitted entries in one projection, or many
 * admitted conjuncts in one filter, which the compiler groups, budgets in bytes, regroups and
 * partly declines. That path produced the epilogue past 64KB (`VARKA-87.md`) and the
 * `CASE WHEN` that failed to emit (`VARKA-169.md`), and nothing drew it at random.
 *
 * Each iteration composes a projection of one to three hundred entries drawn from the table's
 * projection rows, or a filter of one to sixty-four of its predicate rows, resolves them (the
 * compile-only tests against every column of the table, the kernel tests against the int, long
 * and floating ones), and asks the compiler what the planner asks. The property is the
 * milestone's (`m6/PLAN.md` 1.3): every entry is fused or declined with a reason, the
 * compiler throws nothing, and a decline of an entry the table says fuses alone is one the
 * record knows (`isCompositionDecline`): a size decline naming the budget, the one-lane rule and
 * its narrow form, or the conjunct order rule. These two tests draw every row of the table
 * that the configuration does not decline alone (`unbakedAloneAll`); the tests that run
 * kernels leave out the rows over the column types their batches do not build
 * (`VarkaCoverageRows.compositionFilters`). Emit options
 * alternate between the default width and four lanes, the two the emitted-bytes oracle pins,
 * and the exact grouping (`VARKA-200.md`) is on or off at random, since the wide projections
 * drawn here are where it changes the partition.
 *
 * Past the columns one kernel reads (VARKA-238): a third test spreads each of 150 to 300 rows over
 * eighty renamed copies of the table's columns, so the compiler serves the projection with
 * several kernels (`VarkaEmitOptions.severalKernels`), holds the same property, and runs every
 * kernel, at either lane, against the reference evaluator (`VarkaKernelCheck`). A batch a guard
 * declines, over columns drawn without all of their domains, is drawn again nearer zero, so every
 * kernel is compared and each lane that has kernels has comparisons (VARKA-289).
 * `-Dvarka.fuzz.wideCompositions` sets its count (default 20).
 *
 * Budget: `-Dvarka.fuzz.compositions` (default 40, under a minute); `-Dvarka.fuzz.seed` (default
 * fixed, shared with the IR fuzzer so a nightly varies both with one property). A failure names
 * the seed, the iteration and the rows, and `-Dvarka.fuzz.only=<iteration>` replays one.
 */
class VarkaCoverageCompositionFuzzSuite
    extends SparkFunSuite with VarkaMatrixTests with VarkaOwnJvm {

  private val seed = sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(20260925L)
  private val iterations = sys.props.get("varka.fuzz.compositions").map(_.toInt).getOrElse(40)
  private val only = sys.props.get("varka.fuzz.only").map(_.toInt)

  /** The coverage table's columns and rows, from the committed file the coverage suite keeps. */
  private lazy val table =
    VarkaCoverageRows.read(getWorkspaceFilePath("sql", "varka", "coverage.json"))
  private def columns = table.columns.filterNot(c =>
    c.dataType == org.apache.spark.sql.types.BooleanType ||
      c.dataType == org.apache.spark.sql.types.ByteType ||
      c.dataType == org.apache.spark.sql.types.ShortType ||
      VarkaTypes.isNanos(c.dataType))
  // The rows that convert by the session time zone are out of the tests that run kernels, which
  // pass no offsets (VarkaCoverageRows.convertsByZone).
  // The rows that read a BOOLEAN, narrow, DECIMAL or nanosecond column are out of the tests that
  // run kernels: their batches draw int, long and floating columns, and a boolean input is a
  // bitmap, a narrow one a byte or two a row, a decimal one Arrow's sixteen-byte slot and a
  // nanosecond timestamp the two children of a struct. They are held to the row
  // engine by `VarkaCoverageDifferentialSuite` and to the reference by the type's own suites.
  private def readsOtherColumns(executable: String): Boolean =
    VarkaCoverageRows.compositionFilters.exists(_.reads(executable))
  private def projections = table.projections.filterNot(r => readsOtherColumns(r.executable) ||
    unbakedAlone(r.executable) || pairStored(r.executable))
  private def predicates =
    table.predicates.filterNot(r => readsOtherColumns(r.executable) || unbakedAlone(r.executable))

  // The rows this configuration itself declines alone: a narrow value stored from an int one,
  // `CAST(i AS TINYINT)`, reads no narrow column and so passes the filter above, but its store
  // needs a narrow species named at a baked lane count, which `validityByWidth=false` leaves
  // none of (`VarkaMatrixRuns.isUnbakedWidthDecline`). The row engine answers such a row, so it
  // fuses alone nowhere in this JVM and is no entry of the property's. So is a row the unknown
  // emit level refuses alone, a BIGINT conversion to a floating lane (VARKA-343, part 343L),
  // wherever the configuration names no level; so is a row that fuses only as its port (`hypot`,
  // row 751) where the options decline the port by design (`VarkaMatrixRuns.isPortOnlyDecline`:
  // `mathPortHypot`, `cse` off, `methodByteBudget` 0). Under a
  // configuration that bakes the lane and names a level, the set is empty and every row is
  // drawn.
  private lazy val unbakedAlone: Set[String] =
    unbakedAloneOver((table.projections ++ table.predicates).map(_.executable)
      .filterNot(readsOtherColumns), columns)

  /** [[unbakedAlone]] over every row of the table, resolved against every column. */
  private lazy val unbakedAloneAll: Set[String] =
    unbakedAloneOver((table.projections ++ table.predicates).map(_.executable), allColumns)

  private def unbakedAloneOver(rows: Seq[String], over: Seq[Attribute]): Set[String] =
    rows.filter { sql =>
      VarkaExpressionCompiler.declines(Seq(Alias(VarkaCoverageRows.resolve(sql, over), "c")()),
        over, VarkaMatrix.base).asScala.values
        .exists(d => VarkaMatrixRuns.isUnbakedWidthDecline(VarkaMatrix.base, d.reason) ||
          VarkaMatrixRuns.isUnknownLevelDecline(d.reason) ||
          VarkaMatrixRuns.isPortOnlyDecline(VarkaMatrix.base, d.reason))
    }.toSet

  // The rows whose output is the lane pair's store (`InterleaveDecimal`, VARKA-359). The DECIMAL
  // filter leaves out every pair over a decimal column, so only one built from BIGINT casts gets
  // here, `CAST(l AS DECIMAL(20, 0)) + CAST(l2 AS DECIMAL(20, 0))` (VARKA-360). The reference
  // evaluator has no one long for a pair's two words, so such a row is no entry of the
  // property's: `VarkaDecimalPairSuite` holds its store to Spark, and row 359 owes the two-word
  // harness (`VarkaTypeConformance`).
  private lazy val pairStored: Set[String] =
    table.projections.map(_.executable).filterNot(readsOtherColumns).filter { sql =>
      VarkaExpressionCompiler.compile(Seq(Alias(resolve(sql), "c")()), columns,
        VarkaMatrix.base).toScala.exists(_.outputs.asScala.exists(
          _.isInstanceOf[VarkaDecimalNodes.InterleaveDecimal]))
    }.toSet

  // The random projections and conjunctions only compile and need no batch, so they
  // draw the rows over every column of the table (VARKA-352), the filtered ones too, less
  // those this configuration declines alone.
  private def allColumns = table.columns
  private def compileProjections =
    table.projections.filterNot(r => unbakedAloneAll(r.executable))
  private def compilePredicates =
    table.predicates.filterNot(r => unbakedAloneAll(r.executable))

  /**
   * The rows `filters` leave out by a filter that names no row owing them, counted by the
   * filter's name; each row is counted against the first filter that reads it.
   */
  private def unowed(rows: Seq[VarkaCoverageRows.Row],
      filters: Seq[VarkaCoverageRows.Filter]): Map[String, Int] =
    rows.flatMap(r => filters.find(_.reads(r.executable))).filter(_.owedBy.isEmpty)
      .groupBy(_.name).map { case (name, hits) => name -> hits.size }

  private def resolve(sql: String): Expression = VarkaCoverageRows.resolve(sql, columns)

  /** One to `max`, log-uniform, so most compositions are small and some are very wide. */
  private def width(rnd: Random, max: Int): Int =
    math.max(1, math.exp(rnd.nextDouble() * math.log(max)).toInt)

  /**
   * The emit options of an iteration. The exact grouping is drawn from a stream of its own, so
   * adding it left every composition the main stream draws, and the seeds that found past bugs,
   * as they were.
   */
  private def options(rnd: Random, seed: Long, iteration: Int): VarkaEmitOptions = {
    val lanes = if (rnd.nextBoolean()) VarkaMatrix.base
      else VarkaMatrix.base.withLanesOverride(4)
    lanes.withExactGrouping(new Random(~(seed * 1000003L + iteration)).nextBoolean())
  }

  /**
   * The reasons a composition may decline an entry that fuses alone: a size decline, whose
   * reason names a budget; the one-lane rule under `severalKernels=false` - a kernel holds one
   * lane, so a projection that mixes the int and the long lane fuses the first lane it meets and
   * leaves the other, which `VARKA-29.md` pins and which the default answers with a kernel per
   * lane (VARKA-480), and its narrow form, a TINYINT or SMALLINT entry that joining drives at a
   * lane a narrow value has no lowering at (VARKA-329, row 343), which a projection's reason names
   * as joining; and, for a conjunct, the order rule of VARKA-380, which demotes one Spark
   * evaluates after a residual conjunct that can raise, and the null-test rule of VARKA-598,
   * which leaves a filter to Spark when only its IS NOT NULL tests would fuse. Any other reason
   * on an admitted row is a finding; a conjunct's narrow refusal is checked apart
   * (`narrowJoinDecline`).
   */
  private def isCompositionDecline(reason: String, laneRule: Boolean = true): Boolean =
    reason.contains("budget") || (laneRule && laneRuleReasons.exists(reason.contains)) ||
      reason.contains(VarkaConjunctOrder.OUT_OF_ORDER) ||
      reason.contains(VarkaExpressionCompiler.ONLY_NULL_TESTS)

  private val laneRuleReasons =
    Seq("one kernel holds one lane", "joining drives the kernel's narrow entries")

  /**
   * Whether a conjunct's decline is the narrow lane rule (VARKA-352): its reason is a narrow
   * value's refusal at the lane the other conjuncts drive (no lowering there, or no baked lane
   * count to widen it to), which a conjunct's reason does not prefix as joining, so the conjunct
   * is planned alone under the case's own options and must fuse there.
   */
  private def narrowJoinDecline(spec: VarkaConjunctSpec, reason: String,
      c: VarkaCompositionCase): Boolean =
    (reason.contains("a narrow value under a") ||
      VarkaMatrixRuns.isUnbakedWidthDecline(c.options, reason)) &&
      VarkaExpressionCompiler.explainPredicate(spec.conjunct, allColumns, c.options,
        VarkaAdmission.NO_HOST_REFUSAL).asScala.forall(_.fused)

  /**
   * A projection's entries: the one-lane rule holds only with several kernels off, since with
   * them an entry no lane beside the others serves fuses in a kernel of its own (VARKA-480), so
   * the reason there would hide a regression.
   */
  private def isProjectionDecline(reason: String, c: VarkaCompositionCase): Boolean =
    isCompositionDecline(reason, laneRule = !c.options.severalKernels()) ||
      isPortFallbackDecline(reason, c)

  /**
   * Whether `entry` alone declines at the unknown emit level under `opts`. The pools are drawn
   * under the matrix base, whose baked long lanes a case's options may change: a DOUBLE or FLOAT
   * to BIGINT takes the scalar lanes, which the unknown level admits, only at two baked long
   * lanes (VARKA-796), so under a `lanesOverride` or a `wideConversionForm` with no scalar form
   * the same row declines alone, as the kernel plan's refusal says (row 343). Such a decline in a
   * composition is the configuration's, not the composition's: the entry is checked alone under
   * the case's own options, as a conjunct's narrow refusal is (`narrowJoinDecline`).
   */
  private def declinesAloneAtUnknownLevel(entry: Expression, over: Seq[Attribute],
      opts: VarkaEmitOptions): Boolean =
    VarkaExpressionCompiler.declines(Seq(Alias(entry, "c")()), over, opts).asScala.values
      .exists(d => VarkaMatrixRuns.isUnknownLevelDecline(d.reason))

  /** [[isProjectionDecline]], or entry `i`'s own decline at the unknown level. */
  private def isProjectionDecline(reason: String, c: VarkaCompositionCase, i: Int,
      over: Seq[Attribute]): Boolean =
    isProjectionDecline(reason, c) ||
      (VarkaMatrixRuns.isUnknownLevelDecline(reason) &&
        declinesAloneAtUnknownLevel(c.entries(i).expr, over, c.options))

  /**
   * The decline of an entry whose fdlibm port fits the budgets alone and not beside the many
   * columns of a wide projection (the check reads the kernel's input count,
   * `VarkaMathCompiler.portAllowed`), so the compiler keeps the per-lane call, and these options
   * bake no double lane count to unroll it over (`validityByWidth=false`, or a `lanesOverride`
   * past the double lane's widest species): the reason is the call's, and the options explain
   * it, as they do for a narrow value (`isUnbakedWidthDecline`). The pools hold the rows a
   * configuration declines alone, so only a port on by default (rows 747 to 750: `asin`, `acos`,
   * `atan`) reaches this, and a row with no port declines alone and never gets here.
   */
  private def isPortFallbackDecline(reason: String, c: VarkaCompositionCase): Boolean =
    reason.startsWith(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL) &&
      VarkaMatrixRuns.isUnbakedWidthDecline(c.options, reason)

  /**
   * The finding of a failed check on a line of its own, and the case after it: the signature of a
   * failure (VARKA-294) is that first line with its numbers taken out, so the case, whose size and
   * options change as it shrinks, must not be on it.
   */
  private def finding(what: String, c: VarkaCompositionCase): String =
    s"$what\n  on ${c.label}"

  private def whereOf(seed: Long, iteration: Int, c: VarkaCompositionCase, noun: String,
      picked: Seq[String]): String =
    s"seed $seed iteration $iteration, ${picked.size} $noun, options " +
      s"${c.options.canonical}:\n  ${picked.mkString("\n  ")}"

  /** The case drawn for `iteration`, with its label naming the seed, the iteration and the rows. */
  private def drawProjection(seed: Long, iteration: Int): VarkaCompositionCase = {
    val rnd = new Random(seed * 1000003L + iteration)
    val pool = compileProjections
    val picked = Seq.fill(width(rnd, 300))(pool(rnd.nextInt(pool.size)))
    val entries = picked.map(row =>
      Entry(row.executable, VarkaCoverageRows.resolve(row.executable, allColumns))).toVector
    val opts = options(rnd, seed, iteration)
    val c = VarkaCompositionCase("projection", entries, opts, 0L, "")
    c.copy(label = whereOf(seed, iteration, c, "entries", picked.map(_.executable)))
  }

  private def checkProjection(c: VarkaCompositionCase): Unit = {
    val list: Seq[NamedExpression] = c.entries.zipWithIndex.map { case (e, i) =>
      Alias(e.expr, s"c$i")()
    }
    val (fused, declined) = try {
      // A further kernel's entry is fused too (VARKA-190's `severalKernels`, on by default).
      val fused = VarkaExpressionCompiler.compilePartial(list, allColumns, c.options).toScala
        .map(_.specs.asScala.toSeq.zipWithIndex.collect {
          case (_: FusedOutput, i) => i
          case (_: KernelOutput, i) => i
        }.toSet)
        .getOrElse(Set.empty[Int])
      (fused, VarkaExpressionCompiler.declines(list, allColumns, c.options).asScala
        .map { case (k, v) => k.intValue -> v }.toMap)
    } catch {
      case e: Exception => fail(finding(s"the compiler threw ${threw(e)}", c), e)
    }
    assert(fused.size + declined.size == list.size && (fused & declined.keySet).isEmpty,
      finding("entries neither fused nor declined, or both", c))
    declined.foreach { case (i, d) =>
      assert(d.reason.nonEmpty, finding(s"entry $i declined without a reason", c))
      assert(isProjectionDecline(d.reason, c, i, allColumns),
        finding(s"entry $i, which fuses alone, declined for '${d.reason}'", c))
    }
  }

  /** The exception's class and first line, for the first line of a finding. */
  private def threw(e: Throwable): String =
    s"${e.getClass.getSimpleName}: ${Option(e.getMessage).flatMap(_.linesIterator.nextOption())
      .getOrElse("")}"

  private def drawPredicate(seed: Long, iteration: Int): VarkaCompositionCase = {
    val rnd = new Random(seed * 1000003L + 500000L + iteration)
    val pool = compilePredicates
    val picked = Seq.fill(width(rnd, 64))(pool(rnd.nextInt(pool.size)))
    val entries = picked.map(row =>
      Entry(row.executable, VarkaCoverageRows.resolve(row.executable, allColumns))).toVector
    val opts = options(rnd, seed, iteration)
    val c = VarkaCompositionCase("predicate", entries, opts, 0L, "")
    c.copy(label = whereOf(seed, iteration, c, "conjuncts", picked.map(_.executable)))
  }

  private def checkPredicate(c: VarkaCompositionCase): Unit = {
    val condition = c.entries.map(_.expr).reduceLeft(And)
    val specs = try {
      VarkaExpressionCompiler.explainPredicate(condition, allColumns, c.options,
        VarkaAdmission.NO_HOST_REFUSAL).asScala.toSeq
    } catch {
      case e: Exception => fail(finding(s"the compiler threw ${threw(e)}", c), e)
    }
    // A row of the table may itself be a conjunction, which the compiler splits, so the specs
    // are at least as many as the rows picked.
    assert(specs.size >= c.entries.size, finding(s"${specs.size} conjunct specs", c))
    specs.zipWithIndex.foreach { case (spec, i) =>
      assert(spec.fused || spec.decline.toScala.exists(_.reason.nonEmpty),
        finding(s"conjunct $i neither fused nor declined with a reason", c))
      spec.decline.toScala.filterNot(_ => spec.fused).foreach { d =>
        assert(isCompositionDecline(d.reason) || narrowJoinDecline(spec, d.reason, c),
          finding(s"conjunct $i, which fuses alone, declined for '${d.reason}'", c))
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Past the columns one kernel reads (VARKA-238).
  // ---------------------------------------------------------------------------------------------

  /**
   * The table's columns eighty times over, renamed. Most rows read the one date column, so a
   * projection reaches past the 64 columns a kernel reads only when that column alone has more
   * copies than a kernel holds.
   */
  private lazy val copies: Seq[Seq[Attribute]] = (0 until 80).map { k =>
    columns.map(a => AttributeReference(s"${a.name}_$k", a.dataType, a.nullable)())
  }

  /** `e`, resolved against the table's columns, moved onto copy `k`. */
  private def onCopy(e: Expression, k: Int): Expression = {
    val byId = columns.map(_.exprId).zip(copies(k)).toMap
    e.transform { case a: AttributeReference if byId.contains(a.exprId) => byId(a.exprId) }
  }

  private var kernelCounter = 0

  private val wideIterations =
    sys.props.get("varka.fuzz.wideCompositions").map(_.toInt).getOrElse(20)

  /**
   * The scale an input of a long-lane kernel is drawn at. With `checkIntOverflow` off an int
   * product past the int range wraps by design, where the reference holds no answer, so an int
   * column then starts at the scale of thirty thousand either side of zero, whose products fit
   * an int, as an int-lane input does under every option.
   */
  private def longScale(dataType: DataType, scale: Int, opts: VarkaEmitOptions): Int =
    if (dataType == IntegerType && !opts.checkIntOverflow) scale.max(1) else scale

  /**
   * The value of a long-lane input of `dataType` at `scale`, the attempt's step towards zero: a
   * `TIME` inside the day in nanoseconds, the domain every long-lane guard assumes, and in whole
   * units of its precision, the only values a `TIME(p)` column holds (VARKA-276: drawn to the
   * nanosecond, a `TIME(6)` value was one Spark truncates on its first arithmetic); a day-time
   * interval and a `BIGINT` within 2^45 and 2^40 of zero, then nearer at each step. A
   * `TIMESTAMP_NTZ` or a `TIMESTAMP` is drawn as a `BIGINT` is, within about twelve days of the
   * epoch; their extremes are `VarkaTimestampNtzConformanceSuite`'s,
   * `VarkaTimestampNtzCastSuite`'s and `VarkaTimestampConformanceSuite`'s.
   */
  private def drawLong(rnd: Random, dataType: DataType, scale: Int): Long = {
    def timeUnit(t: TimeType): Long = math.pow(10, 9 - t.precision).toLong
    (dataType, scale) match {
      case (t: TimeType, 2) => (1 + rnd.nextInt(3)) * timeUnit(t)
      case (_, 2) => 1 + rnd.nextInt(3)
      case (t: TimeType, 0) =>
        Math.floorMod(rnd.nextLong(), DateTimeConstants.NANOS_PER_DAY / timeUnit(t)) * timeUnit(t)
      case (t: TimeType, _) => Math.floorMod(rnd.nextLong(), 1000000L / timeUnit(t)) * timeUnit(t)
      case (_: DayTimeIntervalType, 0) => VarkaIrGrammar.within(rnd.self, 1L << 45)
      case (_, 0) => VarkaIrGrammar.within(rnd.self, 1L << 40)
      case _ => VarkaIrGrammar.within(rnd.self, 30000)
    }
  }

  /**
   * The bits of a floating input (VARKA-341), sign-extended to a long, or `None` for any other
   * type: Spark's special values - NaN, both zeros, both infinities, the smallest subnormal and
   * the extremes - and NaNs of other payloads and of both signs, which `CAST('NaN' ...)` cannot
   * make and on which a pick that returned the wrong one of two NaNs would show, beside an
   * arbitrary pattern and an ordinary value. The one guard that reads a floating value is an
   * ANSI division's zero divisor (VARKA-342), so on the last attempt, `scale` 2, an input that
   * feeds such a divisor, `divisor` (see `failDivisorInputs`), draws `1.5` in place of either
   * zero, and a row whose divisor is still computed to zero is drawn again
   * (`redrawZeroDivisors`); the earlier attempts, and every other input at each attempt, keep
   * both zeros. A floating remainder's band (VARKA-346), a finite dividend whose quotient reaches
   * 2^53, is the other guard: on the last attempt a kernel with one (`banded`) draws only NaN,
   * the zeros, the infinities, 1.5 and -2.5. A range guard over a value computed from the input
   * (`rangeGuarded`, the floating cast into a decimal, VARKA-346) declines on a finite draw past
   * the target's digits, so on the last attempt it draws only the zeros, 1.5 and -2.5, as the
   * int and long draws step towards zero; a NaN and the infinities answer null and are inside
   * the row's domain. A range guard whose lower bound is above -1 (`nonNegativeGuard`: the
   * seconds of a TIME, VARKA-343) also declines -2.5, so there the draw is 1.5 and the zeros.
   */
  private def floatingInput(dataType: DataType, rnd: Random, scale: Int,
      divisor: Boolean, banded: Boolean = false, rangeGuarded: Boolean = false,
      nonNegative: Boolean = false): Option[Long] =
    dataType match {
    case DoubleType =>
      val all = Seq(java.lang.Double.NaN, -0.0, 0.0, Double.PositiveInfinity,
        Double.NegativeInfinity, java.lang.Double.MIN_VALUE, Double.MaxValue, Double.MinValue,
        1.5, -2.5).map(java.lang.Double.doubleToRawLongBits) ++
        Seq(0x7ff8000000000001L, 0xfff8000000000000L, 0x7ff0000000000001L, rnd.nextLong())
      val specials = if (scale == 2 && rangeGuarded) {
        all.slice(1, 3) ++ all.slice(8, if (nonNegative) 9 else 10)
      } else if (scale == 2 && banded) {
        all.take(5) ++ all.slice(8, 10)
      } else {
        all
      }
      val bits = specials(rnd.nextInt(specials.size))
      Some(if (scale == 2 && divisor && (bits == 0L || bits == Long.MinValue)) {
        java.lang.Double.doubleToRawLongBits(1.5)
      } else {
        bits
      })
    case FloatType =>
      val all = Seq(Float.NaN, -0.0f, 0.0f, Float.PositiveInfinity,
        Float.NegativeInfinity, java.lang.Float.MIN_VALUE, Float.MaxValue, Float.MinValue,
        1.5f, -2.5f).map(java.lang.Float.floatToRawIntBits) ++
        Seq(0x7fc00001, 0xffc00000, 0x7f800001, rnd.nextInt())
      val specials = if (scale == 2 && rangeGuarded) {
        all.slice(1, 3) ++ all.slice(8, if (nonNegative) 9 else 10)
      } else if (scale == 2 && banded) {
        all.take(5) ++ all.slice(8, 10)
      } else {
        all
      }
      val bits = specials(rnd.nextInt(specials.size))
      Some((if (scale == 2 && divisor && (bits == 0 || bits == Int.MinValue)) {
        java.lang.Float.floatToRawIntBits(1.5f)
      } else {
        bits
      }).toLong)
    case _ => None
  }

  /**
   * The ANSI floating divisions of `roots`, each an `IntArith` `DIV` under `FAIL` and listed
   * once: the only guard whose zero divisor declines a batch (VARKA-342).
   */
  private def failDivisions(roots: Seq[VarkaVectorIR]): Seq[VarkaIntNodes.IntArith] = {
    // Each node is walked once: the outputs are a DAG, and a shared subtree walked once per path
    // to it would cost exponentially many visits in the depth of the sharing.
    val walked = scala.collection.mutable.Set.empty[VarkaVectorIR]
    val divisions = Seq.newBuilder[VarkaIntNodes.IntArith]
    def walk(node: VarkaVectorIR): Unit = if (walked.add(node)) {
      node match {
        case a: VarkaIntNodes.IntArith
            if a.op == VarkaVectorIR.IntOp.DIV && a.mode == VarkaVectorIR.Overflow.FAIL =>
          divisions += a
        case _ =>
      }
      VarkaVectorIR.childrenOf(node).foreach(walk)
    }
    roots.foreach(walk)
    divisions.result()
  }

  /** The input indices `roots` read inside the divisor of one of their `failDivisions`. */
  private def failDivisorInputs(roots: Seq[VarkaVectorIR]): Set[Int] = {
    val inputs = scala.collection.mutable.Set.empty[Int]
    val read = scala.collection.mutable.Set.empty[VarkaVectorIR]
    def reads(node: VarkaVectorIR): Unit = if (read.add(node)) {
      node match {
        case c: VarkaLeafNodes.ColumnRef => inputs += c.ordinal
        case _ => VarkaVectorIR.childrenOf(node).foreach(reads)
      }
    }
    failDivisions(roots).foreach(d => reads(d.right))
    inputs.toSet
  }

  /** The floating remainders of `roots`, each listed once, whose band declines a batch. */
  private def remainders(roots: Seq[VarkaVectorIR]): Seq[VarkaDivisionNodes.FloatRemainder] = {
    val walked = scala.collection.mutable.Set.empty[VarkaVectorIR]
    val found = Seq.newBuilder[VarkaDivisionNodes.FloatRemainder]
    def walk(node: VarkaVectorIR): Unit = if (walked.add(node)) {
      node match {
        case r: VarkaDivisionNodes.FloatRemainder => found += r
        case _ =>
      }
      VarkaVectorIR.childrenOf(node).foreach(walk)
    }
    roots.foreach(walk)
    found.result()
  }

  /**
   * Whether a range guard of `roots` guards a value computed from a floating input: the floating
   * cast into a decimal (VARKA-346) guards the unscaled answer of a `RoundToScale` over the
   * input's double, so its `GuardedRange`'s own lane is the long one and only its subtree names
   * the floating lane. A draw's NaN, infinities and extremes lie outside every domain such a row
   * documents, and a floating draw has no nearer-zero attempt yet, so on the last attempt
   * (`floatingInput`'s `rangeGuarded`) those inputs draw a small finite set instead.
   */
  private def floatingRangeGuards(roots: Seq[VarkaVectorIR]): Boolean = {
    val walked = scala.collection.mutable.Set.empty[VarkaVectorIR]
    var found = false
    def walk(node: VarkaVectorIR): Unit = if (!found && walked.add(node)) {
      node match {
        case g: VarkaConversionNodes.GuardedRange
            if VarkaVectorIR.lanesIn(g.child).asScala.exists(_.isFloating()) => found = true
        case _ =>
      }
      if (!found) VarkaVectorIR.childrenOf(node).foreach(walk)
    }
    roots.foreach(walk)
    found
  }

  /**
   * Whether a floating range guard of `roots` has a lower bound above -2.5, the negative value the
   * last attempt's range-guarded draw holds, as `time_from_seconds`' guard on the seconds does
   * (VARKA-911): the draw then leaves -2.5 out (`floatingInput`'s `nonNegative`). It is tuned for
   * a guard on the input, or on it times a positive constant: a guard over a negated or shifted
   * input, or an unrelated floating input of the same kernel, is not told apart.
   */
  private def nonNegativeGuard(roots: Seq[VarkaVectorIR]): Boolean = {
    val walked = scala.collection.mutable.Set.empty[VarkaVectorIR]
    var found = false
    def walk(node: VarkaVectorIR): Unit = if (!found && walked.add(node)) {
      node match {
        case g: VarkaConversionNodes.GuardedRange
            if g.child.laneType().isFloating() && g.loValue() > -2.5 => found = true
        case _ =>
      }
      if (!found) VarkaVectorIR.childrenOf(node).foreach(walk)
    }
    roots.foreach(walk)
    found
  }

  /** The tries `redrawZeroDivisors` gives a row before it leaves the row's divisor zero. */
  private val DivisorRedraws = 16

  /** Rows `redrawZeroDivisors` drew again, over the suite. */
  private var divisorRowsRedrawn = 0

  /**
   * Makes every ANSI floating divisor of `roots` (`failDivisions`) non-zero on every row of
   * `data`, the last attempt's values (`data(input)(row)`, a `FLOAT`'s bits sign-extended), so that
   * no guard declines that attempt. Redrawing the inputs' own zeros is not enough: a divisor
   * computed from them, `c1 - c2` or a product that underflows, is zero on rows whose inputs are
   * not. So on each row where the reference evaluator gives some divisor the value `+0.0` or
   * `-0.0` under one of `masks` (input and row to whether the input is null there: the null flags
   * the kernel's bodies run), or a floating remainder in its band (`inBand`), the row's `divisors`
   * inputs (all of them, with a remainder) are drawn again by `draw`, up to
   * `DivisorRedraws` times. A divisor that stays zero, `c1 - c1` of finite inputs, is zero
   * whatever its inputs, so the batch declines legitimately: returns the rows left so, which a
   * caller counts apart from a kernel compared (`uncomparableByLane`). Every other row keeps
   * its draw.
   * `long` says which harness the kernel runs in: its rows are those of the long lane, a mixed
   * kernel's int lane in their low bits, with `lits` and `intLits` the two literal tables.
   */
  private def redrawZeroDivisors(roots: Seq[VarkaVectorIR], data: Array[Array[Long]],
      masks: Seq[(Int, Int) => Boolean], long: Boolean, lits: Array[Long], intLits: Array[Int],
      divisors: Set[Int], draw: Int => Long): Int = {
    val divisions = failDivisions(roots)
    val bands = remainders(roots)
    var stuck = 0
    if ((divisions.nonEmpty || bands.nonEmpty) && data.nonEmpty) {
      val length = data(0).length
      def zeroAt(row: Int): Boolean = masks.exists { nullAt =>
        val values = data.map(_(row))
        val isNull = Array.tabulate(data.length)(nullAt(_, row))
        divisions.exists(d => zeroDivisor(d.right, values, isNull, long, lits, intLits)) ||
          bands.exists(r => inBand(r, values, isNull, long, lits, intLits))
      }
      for (row <- 0 until length) {
        var tries = 0
        var zero = zeroAt(row)
        while (tries < DivisorRedraws && zero) {
          if (tries == 0) divisorRowsRedrawn += 1
          divisors.foreach(i => data(i)(row) = draw(i))
          tries += 1
          zero = zeroAt(row)
        }
        if (zero) stuck += 1
      }
    }
    stuck
  }

  /** Whether the reference puts a remainder's lane in its band (long harness only). */
  private def inBand(r: VarkaDivisionNodes.FloatRemainder, values: Array[Long],
      isNull: Array[Boolean], long: Boolean, lits: Array[Long], intLits: Array[Int]): Boolean =
    long && {
      try {
        val v = Seq(r.dividend, r.divisor).map(n => VarkaReference.mixedValue(n, values, isNull,
          intLits, lits)).map(o => o.isPresent -> java.lang.Double.longBitsToDouble(o.orElse(0L)))
        v.forall(_._1) && math.abs(v.head._2) < Double.PositiveInfinity && v(1)._2 != 0.0 &&
          math.abs(v.head._2) / math.abs(v(1)._2) >= 9007199254740992.0
      } catch { case _: Exception => false }
    }

  /**
   * Whether the reference evaluator gives `divisor` the value `+0.0` or `-0.0` on a row; a null,
   * or a node it has no value for, is not a zero. In the long harness the divisor is evaluated
   * at every lane as the harness evaluates an output, by `mixedValue` over both literal tables,
   * a `FLOAT`'s bits in the low word; in the int harness every node is on the int row. Any
   * exception from the reference is no value, so the row keeps its draw.
   */
  private def zeroDivisor(divisor: VarkaVectorIR, values: Array[Long], isNull: Array[Boolean],
      long: Boolean, lits: Array[Long], intLits: Array[Int]): Boolean = try {
    val v = if (long) {
      VarkaReference.mixedValue(divisor, values, isNull, intLits, lits)
    } else {
      val i = VarkaReference.value(divisor, values.map(_.toInt), isNull, lits.map(_.toInt))
      if (i.isPresent) java.util.OptionalLong.of(i.getAsInt) else java.util.OptionalLong.empty()
    }
    v.isPresent && (divisor.laneType match {
      case LaneType.FLOAT => v.getAsLong.toInt == 0 || v.getAsLong.toInt == Int.MinValue
      case _ => v.getAsLong == 0L || v.getAsLong == Long.MinValue
    })
  } catch {
    case _: Exception => false
  }

  /**
   * Kernels compared row by row, and kernels whose last attempt declined on a row whose ANSI
   * divisor `redrawZeroDivisors` left zero, which no draw of the inputs makes comparable, per
   * lane; and batches drawn again after a decline.
   */
  private val comparedByLane = scala.collection.mutable.Map.empty[LaneType, Int]
  private val uncomparableByLane = scala.collection.mutable.Map.empty[LaneType, Int]
  private val declinedByLane = scala.collection.mutable.Map.empty[LaneType, Int]
  private val declinedByStatus = scala.collection.mutable.Map.empty[Int, Int]
  private val kernelsByLane = scala.collection.mutable.Map.empty[LaneType, Int]
  private var redrawn = 0
  // The declines the drawn values force, and so the ones a kernel may take instead of a
  // comparison: VarkaFusedKernel's STATUS_VALUE_RANGE (32) and STATUS_ROUNDING_BAND (256), a
  // value the kernel does not answer; VarkaKernelRunner's STATUS_INPUT_BOUND (512), a batch
  // outside what it reads; and STATUS_DERIVED_INPUT (1024), an operand the runner computes
  // declining - a division inside the composition whose divisor is zero, which
  // redrawZeroDivisors cannot reach, as it reads the roots' inputs alone. Any other status is a
  // guard refusing every draw, which is a finding.
  private val DrawForcedStatuses = 32 | 256 | 512 | 1024

  /**
   * Runs one compiled kernel, at its lane, against the reference evaluator over `inputs`, the
   * attributes its input ordinals index. Each input is drawn from its own domain: a derived input
   * from its kind's codes, a bounded input across its bound, an int-lane input within thirty
   * thousand either side of zero, a long-lane one by its type (`drawLong`), and a floating input
   * at either lane from its special values (`floatingInput`). A batch a guard declines is drawn
   * again twice, nearer zero each time and a bounded input clamped into its bound, the last
   * within one to three, with no ANSI divisor zero and no floating remainder in its band
   * (`redrawZeroDivisors`), which no guard declines; each attempt keeps the length and null
   * patterns. A last attempt that declines on a divisor zero whatever its inputs counts the
   * kernel in `uncomparableByLane`. The test then asserts that every other kernel was compared.
   * Returns whether the kernel was.
   *
   * With `poisoned`, the batch's shape is not drawn but fixed (VARKA-138), `poisonedPatterns`,
   * and it runs through the masked body alone, at both fills: its other body would be the same
   * values with no nulls, which meet no poisoned lane and which the drawn batches cover.
   * `kernelBytes` replaces the emitted kernel, for a test that plants a wrong one.
   */
  private def checkKernel(plan: CompiledVarkaProjection, inputs: Seq[Attribute],
      opts: VarkaEmitOptions, rnd: Random, spark: Option[VarkaSparkOracle] = None,
      context: String = "kernel", poisoned: Boolean = false,
      kernelBytes: Option[Array[Byte]] = None,
      patternsOf: Int => Seq[Int => Boolean] = poisonedPatterns): Boolean = {
    val numInputs = plan.inputOrdinals.size
    kernelCounter += 1
    kernelsByLane(plan.lane(opts)) = kernelsByLane.getOrElse(plan.lane(opts), 0) + 1
    val className = s"org.apache.spark.sql.varka.execution.VarkaCompositionWide$kernelCounter"
    val bytes = kernelBytes.getOrElse(VarkaLoopEmitter.emit(className, plan.outputs, numInputs,
      plan.numLiterals, null, null, opts))
    // One mask reports every reason the kernel's body holds, not only the guards that fired
    // (VarkaBodyEmitter.emitStatusReturn), so a forced decline sharing a kernel with a checked
    // int node names INT_OVERFLOW too. A status with a reason outside the forced set is re-read
    // here, where each reason's own mask reports alone, to tell a fired guard from a mere one.
    // A planted kernel keeps its own bytes: re-emitting the plan's would hide the fault.
    // The exact-status re-read is this check's diagnostic, not a kernel a plan serves, so it is
    // emitted at the class-file cap rather than at the production budget. Held to the budget, the
    // diagnostic's per-reason status masks can push a group method past it; the size loop then
    // splits that group, and under an unrolled driver each split adds a call, so the diagnostic's
    // driver can cross the budget itself without the production kernel crossing it. Seed 20260925
    // iteration 9's wide composition reads 7,969 bytes for the production driver and 8,021 for
    // the diagnostic's. At the cap no group is split for byte size, though a wide group over the
    // call-site budget is still halved, as VarkaEmitCostCorpus meets the emitter; the status read
    // is the union of each body's reasons, which no grouping changes. A fused kernel over the
    // budget still fails: its own emission above is the production budget's.
    lazy val exactBytes = if (kernelBytes.isDefined) {
      bytes
    } else {
      VarkaLoopEmitter.emit(className + "Exact", plan.outputs, numInputs, plan.numLiterals,
        null, null, opts.withExactRefusalStatus(true)
          .withMethodByteBudget(VarkaEmitBudget.METHOD_CODE_CAP))
    }
    val length = if (poisoned) PoisonedLength else Seq(1, 7, 64, 100, 257, 1000)(rnd.nextInt(6))
    val patterns: Seq[Int => Boolean] = if (poisoned) {
      patternsOf(numInputs)
    } else {
      Seq.fill(numInputs) {
        rnd.nextInt(3) match {
          case 0 => (_: Int) => false
          case 1 => (i: Int) => i % 5 == 0
          case _ =>
            val bits = Array.fill(length)(rnd.nextInt(3) == 0)
            (i: Int) => bits(i)
        }
      }
    }
    val forceMasked = !poisoned && length > 1 && rnd.nextBoolean()
    val roots = plan.outputs.asScala.toSeq
    val divisors = failDivisorInputs(roots)
    val banded = remainders(roots).nonEmpty
    val rangeGuarded = floatingRangeGuards(roots)
    val nonNegative = nonNegativeGuard(roots)
    val redraws = if (banded) (0 until numInputs).toSet else divisors
    def intValue(i: Int, scale: Int): Int =
      floatingInput(inputs(plan.inputOrdinals.get(i)).dataType, rnd, scale, divisors(i),
        banded, rangeGuarded, nonNegative)
        .map(_.toInt).getOrElse(intInput(plan, i, scale, rnd))
    // The long harness at every 64-bit lane: a DOUBLE's rows and literals are its bits.
    // The null flags the kernel's two bodies read: none, and the batch's own.
    val masks = Seq[(Int, Int) => Boolean]((_, _) => false, (i, row) => patterns(i)(row))
    var stuck = 0
    var lastStatus = 0
    var lastFired = 0
    def attempt(scale: Int): Boolean = if (plan.lane(opts).bits() == java.lang.Long.SIZE) {
      def longValue(i: Int, scale: Int): Long = {
        val dataType = inputs(plan.inputOrdinals.get(i)).dataType
        floatingInput(dataType, rnd, scale, divisors(i), banded, rangeGuarded, nonNegative)
          .getOrElse(drawLong(rnd, dataType, longScale(dataType, scale, opts)))
      }
      val data = Array.tabulate(numInputs)(i => Array.fill(length)(longValue(i, scale)))
      val lits = plan.longLiterals.asScala.map(_.longValue).toArray
      // A kernel of both lanes (VARKA-28) reads the int table beside the long one.
      val intLits = plan.literals.asScala.map(_.intValue).toArray
      if (scale == 2) {
        stuck = redrawZeroDivisors(roots, data, masks, long = true, lits, intLits,
          redraws, longValue(_, scale))
      }
      val batch = VarkaKernelCheck.LongBatch(length, patterns, data, forceMasked)
      if (poisoned) {
        VarkaKernelCheck.runOwnBodyLong(context, className, bytes, roots, numInputs, lits, batch,
          declineAllowed = true, spark = spark, intLits = intLits)
      } else {
        val packed = VarkaKernelCheck.runAndCompareLongStatus(context, className, bytes, roots,
          numInputs, lits, intLits, batch, declineAllowed = true)
        lastStatus = packed
        lastFired = if ((packed & ~DrawForcedStatuses) == 0) {
          packed
        } else {
          VarkaKernelCheck.runAndCompareLongStatus(context + " (each reason's own mask)",
            className + "Exact", exactBytes, roots, numInputs, lits, intLits, batch,
            declineAllowed = true)
        }
        packed == 0
      }
    } else {
      val drawn = Array.tabulate(numInputs)(i => Array.fill(length)(intValue(i, scale).toLong))
      val lits = plan.literals.asScala.map(_.intValue).toArray
      if (scale == 2) {
        stuck = redrawZeroDivisors(roots, drawn, masks, long = false, lits.map(_.toLong),
          Array.empty, redraws, intValue(_, scale).toLong)
      }
      val data = drawn.map(_.map(_.toInt))
      val batch = VarkaKernelCheck.Batch(length, patterns, data, forceMasked)
      if (poisoned) {
        VarkaKernelCheck.runOwnBody(context, className, bytes, roots, numInputs, lits, batch,
          declineAllowed = true, spark = spark)
      } else {
        val packed = VarkaKernelCheck.runAndCompareStatus(context, className, bytes, roots,
          numInputs, lits, batch, declineAllowed = true)
        lastStatus = packed
        lastFired = if ((packed & ~DrawForcedStatuses) == 0) {
          packed
        } else {
          VarkaKernelCheck.runAndCompareStatus(context + " (each reason's own mask)",
            className + "Exact", exactBytes, roots, numInputs, lits, batch, declineAllowed = true)
        }
        packed == 0
      }
    }
    val compared = (0 until 3).exists { scale =>
      if (scale > 0) redrawn += 1
      attempt(scale)
    }
    if (poisoned && !compared) poisonedUncompared += context
    if (compared) {
      comparedByLane(plan.lane(opts)) = comparedByLane.getOrElse(plan.lane(opts), 0) + 1
    } else if (stuck > 0) {
      uncomparableByLane(plan.lane(opts)) = uncomparableByLane.getOrElse(plan.lane(opts), 0) + 1
    } else {
      // Neither compared nor a divisor zero: three draws declined for another reason. An input
      // bound is the draw's values leaving the kernel's reading, and is recorded; any other
      // status is a guard refusing every draw and fails here, naming it (VARKA-346).
      declinedByLane(plan.lane(opts)) = declinedByLane.getOrElse(plan.lane(opts), 0) + 1
      declinedByStatus(lastFired) = declinedByStatus.getOrElse(lastFired, 0) + 1
      assert((lastFired & ~DrawForcedStatuses) == 0,
        s"$context: after three draws the kernel declined with status $lastStatus" +
          (if (lastFired != lastStatus) s" (each reason's own mask: $lastFired)" else "") +
          s", which neither the draw's values nor a derived operand forces")
    }
    compared
  }

  /**
   * The value of int-lane input `i` of `plan` at `scale`, the attempt's step towards zero: a
   * derived input from its kind's codes, a bounded input across its bound, any other within thirty
   * thousand either side of zero, then nearer at each step.
   */
  private def intInput(plan: CompiledVarkaProjection, i: Int, scale: Int, rnd: Random): Int =
    plan.derivedAt(i).toScala.map(_.kind) match {
      case Some(VarkaDerivedKind.TRUNC_LEVEL) =>
        DateTimeUtils.TRUNC_TO_WEEK +
          rnd.nextInt(DateTimeUtils.TRUNC_TO_YEAR - DateTimeUtils.TRUNC_TO_WEEK + 1)
      case Some(_) => rnd.nextInt(7)
      case None =>
        def unbounded: Int = scale match {
          case 0 => rnd.nextInt(60001) - 30000
          case 1 => rnd.nextInt(201) - 100
          case _ => 1 + rnd.nextInt(3)
        }
        plan.inputBounds.asScala.find(_.inputIndex == i) match {
          case Some(b) if scale == 0 =>
            (b.lo + (rnd.nextLong() & Long.MaxValue) % (b.hi.toLong - b.lo + 1)).toInt
          // Nearer zero as the unbounded draw, inside the bound: a value across the whole of
          // it, added to a date, passes the date guard at every attempt.
          case Some(b) => unbounded.max(b.lo).min(b.hi)
          case None => unbounded
        }
    }

  /**
   * The kernels whose poisoned batch no attempt of `checkKernel` compared, so the test's failure
   * names them and not only their count.
   */
  private val poisonedUncompared = scala.collection.mutable.ArrayBuffer.empty[String]

  /** The fixed poisoned batch's rows (VARKA-138): see `poisonedPatterns`. */
  private val PoisonedLength = 257

  /**
   * The fixed poisoned batch's null patterns (VARKA-138): 257 rows, input `c` null where
   * `i % 3 == (c + 1) % 3`, and every input null where `i % 9 == 0`. Each input has its own
   * phase, so a poisoned lane sits beside a valid one in another input - the case a null-skipping
   * `greatest` or `coalesce` must not take the poison from - and inputs null together carry
   * different poisons; the rows divisible by nine are null in every input. 257 rows are whole
   * lane groups at every width plus one row for the epilogue: input 0 is null on row 1, in the
   * first lane group, and on row 256, the epilogue's one row.
   */
  private def poisonedPatterns(numInputs: Int): Seq[Int => Boolean] =
    (0 until numInputs).map(c => (i: Int) => i % 3 == (c + 1) % 3 || i % 9 == 0)

  /** The shape the poisoned batch had first: every input null together, on rows 1, 4, ... */
  private def samePhasePatterns(numInputs: Int): Seq[Int => Boolean] =
    Seq.fill(numInputs)((i: Int) => i % 3 == 1)

  /** Rows of the poisoned batch where a null input sits beside a valid one. */
  private def mixedRows(numInputs: Int): Int = {
    val patterns = poisonedPatterns(numInputs)
    (0 until PoisonedLength).count { i =>
      val nulls = patterns.count(_(i))
      nulls > 0 && nulls < numInputs
    }
  }

  /**
   * The expression behind each output of kernel `k` of `p`: the entry whose spec names that
   * kernel and output. Kernel 0's outputs are [[FusedOutput]]s, every later kernel's
   * [[KernelOutput]]s.
   */
  private def outputsOf(p: PartialVarkaProjection, k: Int,
      c: VarkaCompositionCase): Seq[Expression] = {
    val exprs = new Array[Expression](p.kernels.get(k).outputs.size)
    p.specs.asScala.toSeq.zipWithIndex.foreach {
      case (f: FusedOutput, i) if k == 0 => exprs(f.fusedIndex) = c.entries(i).expr
      case (ko: KernelOutput, i) if ko.kernel == k => exprs(ko.fusedIndex) = c.entries(i).expr
      case _ =>
    }
    assert(!exprs.contains(null), finding(s"kernel $k has an output no entry names", c))
    exprs.toSeq
  }

  /**
   * Spark's answers for a kernel's outputs (VARKA-276), over the attributes its inputs read; none
   * for a kernel that derives an input, whose source column Spark would read in place of the code
   * the kernel is handed. The coverage table has no column a derivation reads.
   */
  private def sparkOracle(plan: CompiledVarkaProjection, columns: Seq[Attribute],
      outputs: Seq[Expression]): Option[VarkaSparkOracle] =
    if (plan.derivedInputs.asScala.nonEmpty) None
    else Some(new VarkaSparkOracle(outputs, plan.inputOrdinals.asScala.toSeq.map(columns(_))))

  private def drawWide(seed: Long, iteration: Int): VarkaCompositionCase = {
    val rnd = new Random(seed * 1000003L + 900000L + iteration)
    val picked = Seq.fill(150 + rnd.nextInt(151))(projections(rnd.nextInt(projections.size)))
    val entries = picked.map { row =>
      Entry(row.executable, onCopy(resolve(row.executable), rnd.nextInt(copies.size)))
    }.toVector
    val opts = options(rnd, seed, iteration)
    // The batches the kernels are checked on come from a stream of their own, so a shrunk case
    // is checked on the batches the original was.
    val c = VarkaCompositionCase("wide", entries, opts, rnd.nextLong(), "")
    c.copy(label = whereOf(seed, iteration, c, "entries", picked.map(_.executable))
      .replace(", options", " (wide), options"))
  }

  /** Whether the projection reached several kernels, and how many columns its first read. */
  private def checkWide(c: VarkaCompositionCase): (Boolean, Int) = {
    val list: Seq[NamedExpression] = c.entries.zipWithIndex.map { case (e, i) =>
      Alias(e.expr, s"c$i")()
    }
    val wide = copies.flatten
    val rnd = new Random(c.checkSeed)
    val partial = try {
      VarkaExpressionCompiler.compilePartial(list, wide, c.options).toScala
    } catch {
      case e: Exception => fail(finding(s"the compiler threw ${threw(e)}", c), e)
    }
    val declined = VarkaExpressionCompiler.declines(list, wide, c.options).asScala
      .map { case (k, v) => k.intValue -> v }.toMap
    val fused = partial.toSeq.flatMap(_.specs.asScala.toSeq.zipWithIndex.collect {
      case (_: FusedOutput, i) => i
      case (_: KernelOutput, i) => i
    }).toSet
    assert(fused.size + declined.size == list.size && (fused & declined.keySet).isEmpty,
      finding("entries neither fused nor declined, or both", c))
    declined.foreach { case (i, d) =>
      assert(isProjectionDecline(d.reason, c, i, wide),
        finding(s"entry $i, which fuses alone, declined for '${d.reason}'", c))
    }
    // Under the option matrix, a kernel the defaults run compiled the same and emitted to the
    // same bytes was checked there, over the same batches (VarkaReach, VARKA-517).
    val atDefaults = defaultsOf(c.options).filter(_ => VarkaMatrix.config.nonEmpty)
    val theirKernels = atDefaults.flatMap { o =>
      VarkaExpressionCompiler.compilePartial(list, wide, o).toScala.map(_.kernels.asScala.toSeq)
    }
    partial.foreach { p =>
      p.kernels.asScala.toSeq.zipWithIndex.foreach { case (kernel, k) =>
        val ranAtDefaults = atDefaults.exists { o =>
          theirKernels.exists(t => t.size == p.kernels.size && t(k).outputs == kernel.outputs) &&
            VarkaReach.ranAtDefaults(c.options, o,
              scala.util.Try(reachBytes(kernel, c.options)).getOrElse(null),
              opts => reachBytes(kernel, opts), reach)
        }
        if (!ranAtDefaults) {
          checkKernel(kernel, wide, c.options, rnd, sparkOracle(kernel, wide, outputsOf(p, k, c)))
        }
      }
    }
    (partial.exists(_.kernels.size > 1), partial.map(_.fused.inputOrdinals.size).getOrElse(0))
  }

  /** The kernels the option matrix's reach filter took as the defaults run's (VARKA-517). */
  private val reach = new VarkaReach.Tally

  override def afterAll(): Unit = {
    try {
      // scalastyle:off println
      if (VarkaMatrix.config.nonEmpty) println(reach.line(getClass.getSimpleName))
      // scalastyle:on println
    } finally super.afterAll()
  }

  /**
   * The options the defaults run drew for a case drawn with `options`: the same draw, the lane
   * override and the exact grouping, over the defaults. None where the configuration sets the
   * lane override itself, which the draw would then hide.
   */
  private def defaultsOf(options: VarkaEmitOptions): Option[VarkaEmitOptions] =
    if (VarkaMatrix.base.lanesOverride() != VarkaEmitOptions.DEFAULTS.lanesOverride()) None
    else Some(VarkaEmitOptions.DEFAULTS.withLanesOverride(options.lanesOverride())
      .withExactGrouping(options.exactGrouping()))

  /** A kernel's class under `options`, one name for every emission compared; null if declined. */
  private def reachBytes(kernel: CompiledVarkaProjection, options: VarkaEmitOptions)
      : Array[Byte] =
    VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.VarkaCompositionReach",
      kernel.outputs, kernel.inputOrdinals.size, kernel.numLiterals, null, null, options)

  // ---------------------------------------------------------------------------------------------
  // A forced decline is the entry deleted (VARKA-296).
  // ---------------------------------------------------------------------------------------------

  private val forcedIterations =
    sys.props.get("varka.fuzz.forcedCompositions").map(_.toInt).getOrElse(300)

  private def aliased(entries: Seq[Entry]): Seq[NamedExpression] =
    entries.zipWithIndex.map { case (e, i) => Alias(e.expr, s"c$i")() }

  private def fusedPositions(p: PartialVarkaProjection): Seq[Int] =
    p.specs.asScala.toSeq.zipWithIndex.collect {
      case (_: FusedOutput, i) => i
      case (_: KernelOutput, i) => i
    }

  /**
   * A projection of up to forty of the table's rows with one entry the compiler fuses forced to
   * decline (`forceResidualAt`), or None when nothing fuses. The forced position rides the case's
   * options, so a shrunk case keeps its force.
   */
  private def drawForced(seed: Long, iteration: Int): Option[VarkaCompositionCase] = {
    val rnd = new Random(seed * 1000003L + 1300000L + iteration)
    val picked = Seq.fill(width(rnd, 40))(projections(rnd.nextInt(projections.size)))
    val entries = picked.map(row => Entry(row.executable, resolve(row.executable))).toVector
    val opts = options(rnd, seed, iteration)
    VarkaExpressionCompiler.compilePartial(aliased(entries), columns, opts).toScala
      .map(fusedPositions).filter(_.nonEmpty).map { fused =>
        val k = fused(rnd.nextInt(fused.size))
        val c = VarkaCompositionCase("forced", entries, opts.withForceResidualAt(k + 1), 0L, "")
        c.copy(label = whereOf(seed, iteration, c, "entries", picked.map(_.executable)) +
          s"\n  forced: entry $k")
      }
  }

  /**
   * What differs between the projection with entry `k` forced to decline and the projection
   * without it, compiled with the same options otherwise: the fused sub-projection, the further
   * kernels, the specs past `k` and the declines shifted past it. A decline that rolls the shared
   * tables back exactly is the entry never having been seen.
   */
  private def forcedDifference(
      forced: Option[PartialVarkaProjection],
      deleted: Option[PartialVarkaProjection],
      k: Int): Option[String] = (forced, deleted) match {
    case (None, None) => None
    case (Some(_), None) => Some("the forced projection fused, the one without the entry did not")
    case (None, Some(_)) => Some("the projection without the entry fused, the forced one did not")
    case (Some(f), Some(d)) =>
      val a = f.fused
      val b = d.fused
      val parts = Seq(
        "outputs" -> (a.outputs.asScala.toSeq != b.outputs.asScala.toSeq),
        "outputTypes" -> (a.outputTypes.asScala.toSeq != b.outputTypes.asScala.toSeq),
        "inputOrdinals" -> (a.inputOrdinals.asScala.toSeq != b.inputOrdinals.asScala.toSeq),
        "literals" -> (a.literals.asScala.toSeq != b.literals.asScala.toSeq),
        "inputBounds" -> (a.inputBounds.asScala.toSeq != b.inputBounds.asScala.toSeq),
        "derivedInputs" -> (a.derivedInputs.asScala.toSeq != b.derivedInputs.asScala.toSeq),
        "longLiterals" -> (a.longLiterals.asScala.toSeq != b.longLiterals.asScala.toSeq),
        "further kernels" -> (f.more.asScala.toSeq != d.more.asScala.toSeq),
        "specs" -> (f.specs.asScala.toSeq.patch(k, Nil, 1) != d.specs.asScala.toSeq),
        "declines" -> (f.declines.asScala.collect {
          case (p, v) if p != k => (if (p > k) p - 1 else p) -> v
        } != d.declines.asScala)).collect { case (name, true) => name }
      if (parts.isEmpty) None else Some(parts.mkString(", "))
  }

  private def checkForced(c: VarkaCompositionCase): Unit = {
    val k = c.options.forceResidualAt - 1
    if (k >= 0 && k < c.entries.size) {
      val (forced, deleted) = try {
        (VarkaExpressionCompiler.compilePartial(aliased(c.entries), columns, c.options).toScala,
          VarkaExpressionCompiler.compilePartial(aliased(c.entries.patch(k, Nil, 1)), columns,
            c.options.withForceResidualAt(0)).toScala)
      } catch {
        case e: Exception => fail(finding(s"the compiler threw ${threw(e)}", c), e)
      }
      forcedDifference(forced, deleted, k).foreach { what =>
        fail(finding(s"a forced decline differs from the entry deleted on: $what", c))
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The coverage rows' kernels as C2 code (VARKA-274).
  // ---------------------------------------------------------------------------------------------

  /**
   * Coverage row `sql`'s kernel `plan` as a case for the compiled histories (VARKA-274): one batch
   * of 64 to 1,000 rows, a third of each column's rows null, its values drawn as `checkKernel`
   * draws them. The compiled histories compare with no decline allowed, so the batch is the first
   * of three attempts, each nearer zero, whose every row the guards answer, with no nulls, with the
   * batch's own null flags and with column 0 all-null. Only the row's derived truncation level is
   * named to the check (`levelOrdinal`); its other derived codes, its bounds and a `TIME`'s day
   * are not, so only the histories that run this batch's values (`compiledHistories`) may run it.
   */
  private def compiledCase(sql: String, plan: CompiledVarkaProjection, opts: VarkaEmitOptions,
      rnd: Random): VarkaFuzzCase = {
    val n = plan.inputOrdinals.size
    val isLong = plan.lane(opts).bits() == java.lang.Long.SIZE
    val length = Seq(64, 100, 257, 1000)(rnd.nextInt(4))
    val nulls = Array.fill(n)(Array.tabulate(length)(i => i % 5 != 4 && rnd.nextInt(3) == 0))
    val lits = if (isLong) plan.longLiterals.asScala.map(_.longValue).toArray
      else plan.literals.asScala.map(_.longValue).toArray
    val divisors = failDivisorInputs(plan.outputs.asScala.toSeq)
    val banded = remainders(plan.outputs.asScala.toSeq).nonEmpty
    val rangeGuarded = floatingRangeGuards(plan.outputs.asScala.toSeq)
    val nonNegative = nonNegativeGuard(plan.outputs.asScala.toSeq)
    val redraws = if (banded) (0 until n).toSet else divisors
    def value(i: Int, scale: Int): Long = {
      val dataType = columns(plan.inputOrdinals.get(i)).dataType
      floatingInput(dataType, rnd, scale, divisors(i), banded, rangeGuarded, nonNegative)
        .getOrElse(
          if (isLong) drawLong(rnd, dataType, longScale(dataType, scale, opts))
          else intInput(plan, i, scale, rnd))
    }
    // The null flags the histories run: none (the other body's run, which reads every value),
    // the batch's own, and `quiet-null`'s column 0 all-null.
    val masks = Seq(nulls.map(_.map(_ => false)), nulls, nulls.zipWithIndex.map { case (z, i) =>
      if (i == 0) z.map(_ => true) else z })
    val intLits =
      if (isLong) plan.literals.asScala.map(_.intValue).toArray else Array.empty[Int]
    val answered = (0 until 3).iterator
      .map { scale =>
        val d = Array.tabulate(n)(i => Array.fill(length)(value(i, scale)))
        if (scale == 2) {
          redrawZeroDivisors(plan.outputs.asScala.toSeq, d,
            masks.map(z => (i: Int, row: Int) => z(i)(row)), isLong, lits, intLits,
            redraws, value(_, scale))
        }
        d
      }
      .find { d =>
        val rows = Array.tabulate(length)(r => Array.tabulate(n)(col => d(col)(r)))
        masks.forall { z =>
          VarkaGuardSpecs.verdict(plan.outputs, n, lits, intLits, opts, isLong, rows,
            Array.tabulate(length)(r => Array.tabulate(n)(col => z(col)(r))),
            java.util.List.of()).answers()
        }
      }
    val data = answered.getOrElse(fail(s"$sql: a guard declined each of three attempts"))
    val level = (0 until n).find(i =>
      plan.derivedAt(i).toScala.exists(_.kind == VarkaDerivedKind.TRUNC_LEVEL)).getOrElse(-1)
    new VarkaFuzzCase(plan.lane(opts), plan.outputs, n, lits, length, nulls, data, false, opts,
      -1, level, s"coverage row $sql, ${plan.lane(opts)} lane, $length rows")
  }

  /**
   * The coverage rows the compiled test runs (VARKA-274): `-Dvarka.fuzz.coverageCompiled`, rows a
   * lane (default 4) or `all`, and `-Dvarka.fuzz.coverageRow=<sql>` runs that row alone.
   */
  private val coverageCompiled = sys.props.get("varka.fuzz.coverageCompiled")
  private val coverageRow = sys.props.get("varka.fuzz.coverageRow")

  /**
   * The histories the compiled test runs: `warm-same`, `quiet-null` and `released`, or those of
   * them, `cold` and `recompiled` that `-Dvarka.fuzz.history` names. The others draw values of
   * their own (`warm-other`) or walk a column to a guard's edge (`quiet-guard`), within the IR
   * grammar's bounds, which a coverage row's derived codes, bounds and `TIME` day do not share.
   */
  private def compiledHistories: java.util.Set[VarkaCompiledCheck.History] = {
    import VarkaCompiledCheck.History._
    val named = VarkaCompiledCheck.Settings.fromProperties().only.asScala.toSet
    val runs = if (named.isEmpty) Set(WARM_SAME, QUIET_NULL, RELEASED)
      else named.intersect(Set(COLD, WARM_SAME, QUIET_NULL, RECOMPILED, RELEASED))
    assert(runs.nonEmpty, s"no history of ${named.map(_.label)} runs a coverage row's batch")
    runs.asJava
  }

  /**
   * Every coverage row's kernel at `opts`, by its executable SQL, as the compiled test compiles
   * them (VARKA-274): the rows' count, and those the compiled check's case can run. A row that the
   * matrix base fuses alone may decline at `opts`' lanes ([[declinesAloneAtUnknownLevel]]): under
   * `lanesOverride=2` the pool holds `timestamp_seconds(x)`, whose conversion to a long the
   * unknown level admits at two baked long lanes alone. The row engine answers it, so it has no
   * kernel here; any other decline fails.
   *
   * The case carries one literal table: `VarkaFuzzCase.lits`, which the check passes as the
   * lane's table and, truncated to int, as the other lane's. A kernel that reads both tables is
   * left out, and so is a long-lane kernel that reads an int slot (the count of
   * `shiftright(l, i ^ 5)` is an int-lane literal under a widening), whichever table is empty:
   * the int table it would index is the truncated copy of the long one, too short for the slot.
   * `VarkaEmitterMixedLaneSuite` and the IR fuzzer's mixed corpus run such kernels instead. A
   * FLOAT kernel's literals are its bits in the int table, as an int kernel's are.
   */
  private def compiledRowKernels(
      opts: VarkaEmitOptions): (Int, Seq[(String, CompiledVarkaProjection)]) = {
    val fused = projections.filterNot(row =>
      declinesAloneAtUnknownLevel(resolve(row.executable), columns, opts))
    val rowKernels = fused.map { row =>
      row.executable -> VarkaExpressionCompiler.compile(Seq(Alias(resolve(row.executable),
        "c")()), columns, opts).toScala.getOrElse(fail(s"${row.executable} did not fuse alone"))
    } ++ predicates.map { row =>
      row.executable -> VarkaExpressionCompiler.compilePredicate(resolve(row.executable),
        columns, opts, VarkaAdmission.NO_HOST_REFUSAL).toScala
        .getOrElse(fail(s"${row.executable} did not fuse alone")).fused
    }
    val oneTable = rowKernels.filter { case (_, p) =>
      p.literals.isEmpty ||
        (p.longLiterals.isEmpty && p.lane(opts).bits() == java.lang.Integer.SIZE)
    }
    (projections.size + predicates.size, oneTable)
  }

  /**
   * `compiledRowKernels` at the compiled tests' options, the matrix base without a lanes override,
   * compiled once for both tests.
   */
  private lazy val compiledRows = compiledRowKernels(VarkaMatrix.base.withLanesOverride(0))

  /**
   * Coverage row `sql`'s kernel `plan` through the compiled check at `settings`, its batch drawn
   * from the row's own stream (`compiledCase`); a history's failure fails the test with the line
   * that replays it.
   */
  private def runCompiled(sql: String, plan: CompiledVarkaProjection, opts: VarkaEmitOptions,
      settings: VarkaCompiledCheck.Settings): VarkaCompiledCheck.Result = {
    val c = compiledCase(sql, plan, opts, new Random(seed ^ 274L ^ sql.hashCode))
    val emit: java.util.function.Function[String, Array[Byte]] = name =>
      VarkaLoopEmitter.emit(name, plan.outputs, plan.inputOrdinals.size, plan.numLiterals,
        null, null, opts)
    val replay = s"-Dvarka.fuzz.seed=$seed -Dvarka.fuzz.coverageRow=" + "\"" + sql + "\""
    try VarkaCompiledCheck.run(c, emit, settings, replay)
    catch {
      case f: VarkaCompiledCheck.HistoryFailure => fail(f.getMessage, f)
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Failures, shrunk (VARKA-294).
  // ---------------------------------------------------------------------------------------------

  /** Off with `-Dvarka.fuzz.shrink=false`, which leaves a failure as the generator drew it. */
  private val shrinkFailures = !sys.props.get("varka.fuzz.shrink").contains("false")

  /** What `check(c)` threw as a signature; None when the case passes. */
  private def outcomeOf(check: VarkaCompositionCase => Any)(
      c: VarkaCompositionCase): Option[VarkaFailureSignature] =
    try {
      check(c)
      None
    } catch {
      case e: VirtualMachineError => throw e
      case e: InterruptedException => throw e
      case t: Throwable => Some(VarkaFailureSignature.of(t, "kernel"))
    }

  /**
   * Runs the case. A failure - any `Throwable`, a finding or a mismatch out of a kernel - is
   * shrunk and rethrown as a test failure whose message has the original and the smaller case,
   * unless its signature is on the known list, which is reported and returns None.
   */
  private def runChecked[T](c: VarkaCompositionCase,
      known: java.util.List[VarkaKnownFailures.Entry] = VarkaKnownFailures.entries)(
      check: VarkaCompositionCase => T): Option[T] = {
    try Some(check(c)) catch {
      case e: VirtualMachineError => throw e
      case e: InterruptedException => throw e
      case t: Throwable if shrinkFailures =>
        val signature = VarkaFailureSignature.of(t, "kernel")
        if (VarkaKnownFailures.isKnown(known, signature)) {
          logWarning(s"known fuzz failure, not shrunk: $signature")
          return None
        }
        val shrunk = VarkaCompositionShrinker.shrink(c, signature, outcomeOf(check))
        val early = (if (shrunk.stoppedEarly) ", budget reached" else "") +
          (if (shrunk.stable) "" else ", UNSTABLE: it did not fail the same way three times")
        fail(Option(t.getMessage).getOrElse(t.getClass.getName) +
          s"\n  shrunk to ${VarkaCompositionCase.describe(shrunk.small)}" +
          s"\n  (${shrunk.runs} runs, ${shrunk.millis} ms$early); signature: $signature", t)
    }
  }

  /** `c` with the planted-bug option `name` on. */
  private def planted(c: VarkaCompositionCase, name: String): VarkaCompositionCase =
    c.copy(options = VarkaEmitOption.named(name) match {
      case flag: VarkaEmitOption.Flag => flag.`with`(c.options, true)
      case count: VarkaEmitOption.Count => count.`with`(c.options, 1)
      case other => fail(s"$name is not a planted-bug option: $other")
    })

  /**
   * Coverage rows' kernels alone over three of `VarkaCompiledCheck`'s histories: warmed to C2 and
   * given its batch (`warm-same`), warmed on partial nulls and given an all-null column
   * (`quiet-null`), and with C1 on and no warm-up over batches of 10,000 rows (`released`), every
   * batch compared with the reference evaluator whatever tier served it, and the tier read by
   * `VarkaTierWitness`. So the lowerings the table lists are checked as the C2 code users run, not
   * only in the interpreter, which is all the other tests' single calls reach.
   * `-Dvarka.fuzz.history` narrows them (`compiledHistories`).
   *
   * A row costs four to six seconds on a quiet laptop and many times that under load, so a run
   * takes a sample of rows a lane, drawn by the seed, and the nightly, whose seed is the day's,
   * runs every row (`dev/varka_compiled_fuzz.sh`). Each row's batch is drawn from a stream of its
   * own, so a row's case is the same in a sample as in the whole table.
   *
   * At the matrix base without a lanes override, and registered first: a lanes-override kernel
   * puts a second vector species in the JVM, and every later kernel's C2 code then boxes its
   * vectors, which no user's JVM runs; the other tests emit such kernels. A wrong answer fails; a
   * history whose tier never showed is counted and printed, and fails only under
   * `-Dvarka.fuzz.requireTiers=true`, as in `VarkaIrFuzzSuite`. The recording is stopped when the
   * test ends.
   *
   * Its subject is C2's code for the defaults' kernels, so under the option matrix it runs only
   * where a configuration changes what C2 is given beyond the bytes (`VarkaMatrix.C2Code`): the
   * nightly runs every row at the defaults, and a configuration that moves only the bytes has
   * them checked by the other tests here.
   */
  test("coverage rows' kernels agree with the reference evaluator as C2 code, across a trap " +
      "and on the way up the tiers (VARKA-274)", VarkaMatrix.C2Code) {
    val opts = VarkaMatrix.base.withLanesOverride(0)
    val props = VarkaCompiledCheck.Settings.fromProperties()
    val settings = new VarkaCompiledCheck.Settings(props.settleMillis, props.releasedBatches,
      props.releasedRows, props.witnessed, compiledHistories)
    val tally = new VarkaCompiledCheck.Tally
    try {
      val (rowCount, oneTable) = compiledRows
      val kernels = coverageRow match {
        case Some(sql) =>
          oneTable.filter(_._1 == sql).ensuring(_.nonEmpty,
            s"no kernel that the compiled check runs, at these options, is of a coverage row $sql")
        case None if coverageCompiled.contains("all") => oneTable
        case None =>
          val perLane = coverageCompiled.map(_.toInt).getOrElse(4)
          LaneType.values.toSeq.flatMap { lane =>
            new Random(seed ^ 274L ^ lane.ordinal).shuffle(oneTable.filter(_._2.lane(opts) == lane))
              .take(perLane)
          }
      }
      for ((sql, plan) <- kernels) {
        tally.add(runCompiled(sql, plan, opts, settings))
      }
      // A sample is named, so that a tier fact read off its tally names the rows it came from;
      // the whole table is not.
      val named = if (kernels.size == oneTable.size) "" else ": " +
        kernels.map { case (sql, plan) => s"$sql (${plan.lane(opts)})" }.mkString("; ")
      info(s"${kernels.size} of $rowCount coverage rows' kernels$named")
      if (settings.witnessed) VarkaTierWitness.get().settle()
      tally.report(settings.witnessed).asScala.foreach(info(_))
      if (settings.witnessed) {
        val notReached = VarkaCompiledCheck.notReached(tally).asScala
        val require = sys.props.get("varka.fuzz.requireTiers").contains("true")
        info(s"${notReached.size} history(ies) not reached" +
          (if (require) "" else " (counted; -Dvarka.fuzz.requireTiers=true fails on them)"))
        notReached.foreach(why => if (require) fail(why) else info(why))
      }
      assert(tally.results().size == kernels.size)
    } finally {
      VarkaTierWitness.close()
    }
  }

  /**
   * Each coverage row whose kernel writes or reads a decimal slot, sixteen bytes a row, through
   * the compiled check's warm-up and its one compared batch (`warm-same`, the settling cut
   * short). The warm-up builds its buffers as a compared call does, so under the memory
   * sanitizer a call that maps a slot past a buffer of eight bytes a row fails here. Its own
   * test, since the sample the test above draws by the seed may miss every such row: it did
   * until a row added elsewhere moved the draw onto `time_to_seconds(t)`, whose warm-up wrote
   * its DECIMAL(14, 6) into eight bytes a row and, with the sanitizer off, corrupted the native
   * heap. Registered beside the test above and at its options, for the same reason.
   */
  test("a coverage row's decimal slots are as wide in the compiled check's warm-up as in its " +
      "compared calls", VarkaMatrix.C2Code) {
    assume(VarkaKernelCompileDirective.readyForWarmup(), "this JVM cannot warm a kernel to C2")
    val opts = VarkaMatrix.base.withLanesOverride(0)
    val settings = new VarkaCompiledCheck.Settings(0L, 1, 64, false,
      java.util.Set.of(VarkaCompiledCheck.History.WARM_SAME))
    val decimal = compiledRows._2.filter { case (_, p) =>
      VarkaKernelChecks.decimalColumns(p.outputs) != 0L ||
        p.outputs.asScala.exists(_.isInstanceOf[VarkaDecimalNodes.WidenDecimal])
    }
    // A decimal output is the slot the warm-up once wrote past (time_to_seconds(t)'s).
    assert(decimal.exists(_._2.outputs.asScala.exists(
        _.isInstanceOf[VarkaDecimalNodes.WidenDecimal])),
      s"no coverage row writes a decimal output among ${decimal.map(_._1)}")
    try {
      for ((sql, plan) <- decimal) {
        val result = runCompiled(sql, plan, opts, settings)
        assert(result.runs().asScala.forall(r => r.warmed() && r.skipped() == null),
          s"$sql: the warm-up did not run: ${result.runs()}")
      }
      info(s"${decimal.size} coverage rows' kernels with a decimal slot")
    } finally {
      VarkaTierWitness.close()
    }
  }

  test("random projections over more columns than a kernel reads are fused or declined, and " +
      "their kernels answer as the reference evaluator does") {
    val heldBefore = VarkaKernelCheck.sparkComparisons.get()
    var severalKernels = 0
    var widest = 0
    comparedByLane.clear()
    uncomparableByLane.clear()
    declinedByLane.clear()
    declinedByStatus.clear()
    kernelsByLane.clear()
    redrawn = 0
    for (iteration <- 0 until wideIterations) {
      runChecked(drawWide(seed, iteration))(checkWide).foreach { case (several, first) =>
        widest = math.max(widest, first)
        if (several) severalKernels += 1
      }
    }
    def perLane(m: scala.collection.Map[LaneType, Int]): String =
      LaneType.values.toSeq.map(l => s"${m.getOrElse(l, 0)} $l").mkString(", ")
    info(s"$severalKernels of $wideIterations projections served by several kernels, " +
      s"kernels compared row by row: ${perLane(comparedByLane)} of ${perLane(kernelsByLane)}, " +
      s"${perLane(uncomparableByLane)} declined on a divisor zero whatever its inputs, " +
      s"${perLane(declinedByLane)} declined on the draw's values" +
      declinedByStatus.toSeq.sortBy(_._1).map { case (st, n) => s", $n of status $st" }
        .mkString + ", " +
      s"$redrawn batches drawn again after a decline, the widest first kernel reading $widest " +
      s"columns, ${VarkaKernelCheck.sparkComparisons.get() - heldBefore} answers held to Spark")
    // Every lane that has kernels has comparisons, since a declined batch is drawn again until
    // no guard declines it, but for a divisor zero whatever its inputs; the draw decides only how
    // many kernels each lane gets.
    assert(severalKernels > 0, s"no projection reached several kernels; the widest first " +
      s"kernel read $widest columns")
    kernelsByLane.keys.foreach { lane =>
      val uncomparable = uncomparableByLane.getOrElse(lane, 0)
      val declined = declinedByLane.getOrElse(lane, 0)
      assert(comparedByLane.getOrElse(lane, 0) + uncomparable + declined ==
        kernelsByLane(lane),
        s"${comparedByLane.getOrElse(lane, 0)} of ${kernelsByLane(lane)} $lane kernels were " +
          s"compared row by row, $uncomparable declined on a divisor zero whatever its inputs, " +
          s"$declined on the draw's values")
    }
  }

  test("every coverage row's kernel agrees with the reference evaluator, and the reference " +
      "with Spark's eval (VARKA-276)") {
    // Each row alone, as the coverage suite compiles it, at both widths the emitted-bytes oracle
    // pins, on batches drawn as the wide test draws them: the kernel, the reference evaluator and
    // Catalyst's interpreted eval of the row's own expression, three ways on every row. Then one
    // fixed batch per row and width with a poisoned null lane in the loop and in the epilogue
    // (VARKA-138), whose values come from a stream of their own, so that the drawn batches, and
    // the seeds that replay them, are what they were before it.
    val rnd = new Random(seed ^ 276L)
    val poisonedRnd = new Random(seed ^ 138L)
    poisonedUncompared.clear()
    val before = VarkaKernelCheck.sparkComparisons.get()
    var checked = 0
    var poisoned = 0
    var mixed = 0
    var skipped = 0
    for (opts <- Seq(VarkaMatrix.base, VarkaMatrix.base.withLanesOverride(4))) {
      // A row the base fuses alone may decline alone at this override's lanes, at the unknown
      // level ([[declinesAloneAtUnknownLevel]]); the row engine answers it there, and the count
      // below names it.
      val (atThisWidth, declinedHere) = projections.partition(row =>
        !declinesAloneAtUnknownLevel(resolve(row.executable), columns, opts))
      skipped += declinedHere.size
      for (row <- atThisWidth) {
        val expr = resolve(row.executable)
        val plan = VarkaExpressionCompiler.compile(Seq(Alias(expr, "c")()), columns, opts).toScala
          .getOrElse(fail(s"${row.executable} did not fuse alone"))
        val spark = sparkOracle(plan, columns, Seq(expr))
        assert(spark.isDefined, s"${row.executable} derives an input")
        // The row's expression is the check's context, which a failure's message starts with:
        // the checks fail with an IllegalStateException, which `withClue` would pass through.
        (0 until 4).foreach(_ => checkKernel(plan, columns, opts, rnd, spark,
          context = s"kernel of ${row.executable}"))
        if (checkKernel(plan, columns, opts, poisonedRnd, spark,
            context = s"kernel of ${row.executable} (poisoned batch)", poisoned = true)) {
          poisoned += 1
          if (plan.inputOrdinals.size > 1) mixed += 1
        }
        checked += 1
      }
      for (row <- predicates) {
        val predicate = VarkaExpressionCompiler.compilePredicate(resolve(row.executable), columns,
          opts, VarkaAdmission.NO_HOST_REFUSAL).toScala
          .getOrElse(fail(s"${row.executable} did not fuse alone"))
        val mask = predicate.fusedConjuncts.asScala.toSeq.reduce(And)
        val spark = sparkOracle(predicate.fused, columns, Seq(mask))
        assert(spark.isDefined, s"${row.executable} derives an input")
        (0 until 4).foreach(_ => checkKernel(predicate.fused, columns, opts, rnd, spark,
          context = s"kernel of ${row.executable}"))
        if (checkKernel(predicate.fused, columns, opts, poisonedRnd, spark,
            context = s"kernel of ${row.executable} (poisoned batch)", poisoned = true)) {
          poisoned += 1
          if (predicate.fused.inputOrdinals.size > 1) mixed += 1
        }
        checked += 1
      }
    }
    // Only a lanes override skips a row: the base drew the pool, so it skips none.
    assert(checked + skipped == 2 * (projections.size + predicates.size),
      s"$checked checked, $skipped declined alone at the unknown level")
    // One poisoned batch per row and width, and each compared row by row: a batch every attempt
    // of which a guard declined would have put no poisoned lane in front of the kernel.
    assert(poisoned == checked, s"$poisoned of $checked kernels compared on a poisoned batch; " +
      s"uncompared: ${poisonedUncompared.mkString("; ")}")
    // Every kernel of two or more inputs met a null beside a valid input on rows of its own.
    (2 to 4).foreach(n => assert(mixedRows(n) > 100, s"${mixedRows(n)} mixed rows at $n inputs"))
    val compared = VarkaKernelCheck.sparkComparisons.get() - before
    assert(compared > 100000, s"only $compared answers were held to Spark")
    info(s"$checked kernels, $poisoned of them on a poisoned batch ($mixed with a null beside a " +
      s"valid input on ${mixedRows(2)} of its rows at two inputs), $compared answers held to Spark")
  }

  test("a kernel that writes no validity fails at one fill and passes at the other (VARKA-138)") {
    // The planted fault: a coverage row's kernel with every write to its output validity taken
    // out of its bytes, so each bitmap keeps what the harness filled it with. On a batch with no
    // nulls every row is valid: the ones fill reads right and only the zero fill - which is what
    // production's Arrow buffers hold - shows the bits the kernel never set. On a batch of nulls
    // it is the other way round: only the ones fill shows the bits the kernel never cleared. So
    // each fill catches what the other cannot, and the check reaches the kernel at both. Each
    // batch runs through its own body only: the all-null batch's other body is a dense one.
    import VarkaKernelChecks.ValidityFill.{ONES, ZERO}
    val rows = Seq("year(d)", "greatest(l, l2)")
    val widths = Seq(VarkaMatrix.base -> "the default width",
      VarkaMatrix.base.withLanesOverride(4) -> "four lanes")
    for ((opts, width) <- widths; sql <- rows) {
      val plan = VarkaExpressionCompiler.compile(Seq(Alias(resolve(sql), "c")()), columns, opts)
        .toScala.getOrElse(fail(s"$sql did not fuse alone"))
      val numInputs = plan.inputOrdinals.size
      val roots = plan.outputs.asScala.toSeq
      kernelCounter += 1
      val className = s"org.apache.spark.sql.varka.execution.VarkaValidityFault$kernelCounter"
      val bytes = VarkaLoopEmitter.emit(className, plan.outputs, numInputs, plan.numLiterals,
        null, null, opts)
      val faulty = VarkaValidityFault.withoutValidityWrites(bytes)
      val rnd = new Random(seed ^ 1380L)
      // A whole number of bytes, so the check of the bits past the last row (which this fault
      // fails at the ones fill, see the end) does not decide the row-bit assertions.
      var length = 256
      val intLits = plan.literals.asScala.map(_.intValue).toArray
      val longLits = plan.longLiterals.asScala.map(_.longValue).toArray
      def intBatch(allNull: Boolean): VarkaKernelCheck.Batch = VarkaKernelCheck.Batch(length,
        Seq.fill(numInputs)((_: Int) => allNull),
        Array.fill(numInputs, length)(rnd.nextInt(60001) - 30000), forceMasked = false)
      def longBatch(allNull: Boolean): VarkaKernelCheck.LongBatch =
        VarkaKernelCheck.LongBatch(length, Seq.fill(numInputs)((_: Int) => allNull),
        Array.fill(numInputs, length)(VarkaIrGrammar.within(rnd.self, 1L << 40)),
        forceMasked = false)
      // `fill` None is the check every fuzzer runs: both bodies, each at both fills.
      def run(code: Array[Byte], allNull: Boolean, fill: Option[VarkaKernelChecks.ValidityFill])
          : Unit = {
        val context = s"kernel of $sql at $width, ${if (allNull) "every row null" else "no nulls"}"
        if (plan.lane(opts).bits() == java.lang.Long.SIZE) {
          val batch = longBatch(allNull)
          fill match {
            case Some(f) => VarkaKernelCheck.runOwnBodyLong(context, className, code, roots,
              numInputs, longLits, batch, fills = Seq(f), intLits = intLits)
            case None => VarkaKernelCheck.runAndCompareLong(context, className, code, roots,
              numInputs, longLits, batch, intLits = intLits)
          }
        } else {
          val batch = intBatch(allNull)
          fill match {
            case Some(f) => VarkaKernelCheck.runOwnBody(context, className, code, roots,
              numInputs, intLits, batch, fills = Seq(f))
            case None => VarkaKernelCheck.runAndCompare(context, className, code, roots,
              numInputs, intLits, batch)
          }
        }
      }
      // The validity bytes a kernel changed from the fill, read off its buffers rather than off
      // the rewrite's own list of writers, so a writer the rewrite misses shows here.
      def written(code: Array[Byte], allNull: Boolean, fill: VarkaKernelChecks.ValidityFill)
          : Int =
        if (plan.lane(opts).bits() == java.lang.Long.SIZE) {
          VarkaKernelCheck.validityBytesWrittenLong(className, code, roots, numInputs, longLits,
            longBatch(allNull), fill, intLits)
        } else {
          VarkaKernelCheck.validityBytesWritten(className, code, roots, numInputs, intLits,
            intBatch(allNull), fill)
        }
      for (allNull <- Seq(false, true); fill <- Seq(ZERO, ONES)) {
        assert(written(faulty, allNull, fill) == 0,
          s"$sql at $width: the faulty kernel still writes validity (all null: $allNull, $fill)")
      }
      // The emitted kernel writes the bits each batch's answer needs, at whichever fill hid them.
      assert(written(bytes, allNull = false, ZERO) > 0 && written(bytes, allNull = true, ONES) > 0,
        s"$sql at $width writes no validity")
      def fails(allNull: Boolean, fill: Option[VarkaKernelChecks.ValidityFill]): String =
        intercept[IllegalStateException](run(faulty, allNull, fill)).getMessage
      // The kernel as emitted passes every way it is run.
      for (allNull <- Seq(false, true); fill <- Seq(None, Some(ZERO), Some(ONES))) {
        run(bytes, allNull, fill)
      }
      // The faulty one: the zero fill alone catches the bits it never sets...
      run(faulty, allNull = false, Some(ONES))
      val unset = fails(allNull = false, Some(ZERO))
      assert(unset.contains("(output validity pre-filled 0x00): validity of output 0 row 0 " +
        "differs (want Some("), unset)
      // ...the ones fill alone the bits it never clears...
      run(faulty, allNull = true, Some(ZERO))
      val uncleared = fails(allNull = true, Some(ONES))
      assert(uncleared.contains("(output validity pre-filled 0xFF): validity of output 0 row 0 " +
        "differs (want None, got Some("), uncleared)
      // ...and the check the fuzzers run, at both fills, catches both.
      Seq(false, true).foreach(allNull => fails(allNull, None))
      // At 257 rows the faulty kernel leaves the ones fill in the last byte's seven bits past
      // the last row, which every writer clears (`setValid`'s contract), and fails there too.
      length = PoisonedLength
      run(bytes, allNull = false, Some(ONES))
      val tail = fails(allNull = false, Some(ONES))
      assert(tail.contains("has bits set past row 256 in its last byte (0xff)"), tail)
      info(s"${VarkaValidityFault.validityWrites(bytes)} validity writes removed; " +
        s"${unset.linesIterator.next()}; ${uncleared.linesIterator.next()}")
    }
  }

  test("the poisoned batch puts a null beside a valid input, which a wrong kernel fails on " +
      "(VARKA-138)") {
    // A planted wrong kernel for greatest(l, l2): `CASE WHEN l > l2 THEN l ELSE l2 END`, which
    // agrees with greatest wherever both inputs are valid or both null, and answers null where
    // only l2 is - where greatest skips the null and answers l. The poisoned batch as first built
    // made every input null together, so this kernel passed it; with each input on its own null
    // phase it fails, on the first row where l2 alone is null.
    val sql = "greatest(l, l2)"
    for (opts <- Seq(VarkaMatrix.base, VarkaMatrix.base.withLanesOverride(4))) {
      val expr = resolve(sql)
      val plan = VarkaExpressionCompiler.compile(Seq(Alias(expr, "c")()), columns, opts).toScala
        .getOrElse(fail(s"$sql did not fuse alone"))
      val wrong = plan.outputs.get(0) match {
        case g: VarkaChoiceNodes.Greatest =>
          new VarkaChoiceNodes.IfElse(
            new VarkaCondNodes.Compare(VarkaVectorIR.CompareOp.GT, g.left, g.right),
            g.left, g.right)
        case other => fail(s"$sql compiled to $other, not a Greatest")
      }
      val spark = sparkOracle(plan, columns, Seq(expr))
      def check(patternsOf: Int => Seq[Int => Boolean]): Boolean = {
        // Emitted under the class name checkKernel is about to give its kernel.
        val className =
          s"org.apache.spark.sql.varka.execution.VarkaCompositionWide${kernelCounter + 1}"
        val bytes = VarkaLoopEmitter.emit(className, java.util.List.of(wrong),
          plan.inputOrdinals.size, plan.numLiterals, null, null, opts)
        checkKernel(plan, columns, opts, new Random(seed ^ 138L), spark,
          context = s"wrong kernel of $sql", poisoned = true, kernelBytes = Some(bytes),
          patternsOf = patternsOf)
      }
      assert(check(samePhasePatterns), "the wrong kernel should pass the same-phase batch")
      val e = intercept[IllegalStateException](check(poisonedPatterns))
      assert(e.getMessage.contains("wrong kernel of greatest(l, l2)") &&
        e.getMessage.contains("differs (want Some(") && e.getMessage.contains("got None)"),
        e.getMessage)
      info(e.getMessage.linesIterator.next())
    }
  }

  test("the last attempt draws a row again whose ANSI divisor is computed to zero, so the " +
      "kernel is compared (VARKA-342)") {
    // c0 / (c1 - c2) at DOUBLE under ANSI. The last attempt draws no zero for c1 or c2, but where
    // c1 = c2 the divisor is still zero, which declines the batch: drawn so on every row, the
    // batch declines, and once the rows are drawn again it is answered and compared.
    val c = (0 until 3).map(new VarkaLeafNodes.ColumnRef(_, LaneType.DOUBLE))
    val roots = Seq[VarkaVectorIR](new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.DIV,
      VarkaVectorIR.Overflow.FAIL, c(0), new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.SUB,
        VarkaVectorIR.Overflow.WRAP, c(1), c(2))))
    val divisors = failDivisorInputs(roots)
    assert(divisors == Set(1, 2), s"divisor inputs $divisors")
    kernelCounter += 1
    val className = s"org.apache.spark.sql.varka.execution.VarkaCompositionDivisor$kernelCounter"
    val bytes = VarkaLoopEmitter.emit(className, roots.asJava, 3, 0, null, null, VarkaMatrix.base)
    val rnd = new Random(seed ^ 342L)
    def draw(i: Int): Long = floatingInput(DoubleType, rnd, 2, divisors(i)).get
    val length = 257
    val data = Array.fill(3)(new Array[Long](length))
    for (row <- 0 until length) {
      data(0)(row) = draw(0)
      data(1)(row) = draw(1)
      data(2)(row) = data(1)(row)
    }
    val none = Seq.fill(3)((_: Int) => false)
    def compared(label: String): Boolean = VarkaKernelCheck.runAndCompareLong(label, className,
      bytes, roots, 3, Array.empty, VarkaKernelCheck.LongBatch(length, none, data.map(_.clone),
        forceMasked = false), declineAllowed = true)
    assert(!compared("c1 = c2 on every row"), "a batch of zero divisors was answered")
    val dividends = data(0).clone
    val before = divisorRowsRedrawn
    redrawZeroDivisors(roots, data, Seq((_, _) => false), long = true, Array.empty, Array.empty,
      divisors, draw)
    assert(divisorRowsRedrawn > before, "no row was drawn again")
    assert(data(0).sameElements(dividends), "the dividend, which no divisor reads, was drawn again")
    assert(dividends.exists(b => b == 0L || b == Long.MinValue), "the dividend drew no zero")
    assert(compared("drawn again"), "the batch declined after its zero divisors were drawn again")
    info(s"${divisorRowsRedrawn - before} of $length rows drawn again")
  }

  test("a divisor zero whatever its inputs is left zero and reported, not redrawn without end " +
      "(VARKA-342)") {
    // c0 / (c1 - c1) at DOUBLE under ANSI: the divisor is zero on every row whose c1 is finite,
    // so redrawing c1 cannot help. The draw here returns 1.5 every time, never the NaN or
    // infinity that would make c1 - c1 a NaN, so every row stays zero: each is drawn again,
    // each is reported, and the batch, which the guard declines, is the case `checkKernel`
    // counts apart from a compared kernel.
    val c = (0 until 2).map(new VarkaLeafNodes.ColumnRef(_, LaneType.DOUBLE))
    val roots = Seq[VarkaVectorIR](new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.DIV,
      VarkaVectorIR.Overflow.FAIL, c(0), new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.SUB,
        VarkaVectorIR.Overflow.WRAP, c(1), c(1))))
    val divisors = failDivisorInputs(roots)
    assert(divisors == Set(1), s"divisor inputs $divisors")
    kernelCounter += 1
    val className = s"org.apache.spark.sql.varka.execution.VarkaCompositionDivisor$kernelCounter"
    val bytes = VarkaLoopEmitter.emit(className, roots.asJava, 2, 0, null, null, VarkaMatrix.base)
    val finite = java.lang.Double.doubleToRawLongBits(1.5)
    val length = 64
    val data = Array.fill(2)(Array.fill(length)(finite))
    val before = divisorRowsRedrawn
    val stuck = redrawZeroDivisors(roots, data, Seq((_, _) => false), long = true, Array.empty,
      Array.empty, divisors, _ => finite)
    assert(stuck == length, s"$stuck of $length rows reported zero")
    assert(divisorRowsRedrawn - before == length, "a zero row was not drawn again")
    val none = Seq.fill(2)((_: Int) => false)
    assert(!VarkaKernelCheck.runAndCompareLong("c1 - c1", className, bytes, roots, 2,
      Array.empty, VarkaKernelCheck.LongBatch(length, none, data, forceMasked = false),
      declineAllowed = true), "a batch of zero divisors was answered")
  }

  test("a FLOAT divisor is evaluated at its own lane in both harnesses, and a divisor the " +
      "reference cannot evaluate is no zero (VARKA-342)") {
    // c0 + c1 at FLOAT, 1.5f + -1.5f = +0.0f. Its bits sign-extended in the long harness's row:
    // an evaluation that added them as integers would answer -0x800000 and miss the zero.
    val c = (0 until 2).map(new VarkaLeafNodes.ColumnRef(_, LaneType.FLOAT))
    val sum = new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.ADD, VarkaVectorIR.Overflow.WRAP,
      c(0), c(1))
    val row = Array(java.lang.Float.floatToRawIntBits(1.5f).toLong,
      java.lang.Float.floatToRawIntBits(-1.5f).toLong)
    val noNulls = Array(false, false)
    assert(zeroDivisor(sum, row, noNulls, long = true, Array.empty, Array.empty))
    assert(zeroDivisor(sum, row, noNulls, long = false, Array.empty, Array.empty))
    assert(!zeroDivisor(sum, row, Array(true, false), long = true, Array.empty, Array.empty))
    // A literal slot past the table throws no IllegalArgumentException; it is no value, not an
    // aborted case.
    val unreadable = new VarkaIntNodes.IntArith(VarkaVectorIR.IntOp.ADD,
      VarkaVectorIR.Overflow.WRAP, c(0), new VarkaLeafNodes.LiteralSlot(3, LaneType.FLOAT))
    assert(!zeroDivisor(unreadable, row, noNulls, long = true, Array.empty, Array.empty))
  }

  test("every coverage row is drawn or left out by a filter that names the row owing it") {
    val rows = table.projections ++ table.predicates
    val filters = VarkaCoverageRows.compositionFilters
    // The oracle is a row's resolved expression, not the filters' regular expressions over its
    // text: the types of the columns it reads, and for the zoned rows the three columns that are
    // theirs or the call that makes an instant of a date and a time or of six fields.
    // A narrow column beside a decimal one is the DECIMAL filter's row (VarkaCoverageRows).
    val isDecimal = (t: DataType) => t.isInstanceOf[DecimalType]
    def typed(is: Seq[DataType] => Boolean): Expression => Boolean =
      e => is(e.references.toSeq.map(_.dataType))
    // A value read or made: a count's row holds no column of the type.
    val isNanos: Expression => Boolean = _.exists(n => VarkaTypes.isNanos(n.dataType))
    val types = Map[String, Expression => Boolean](
      "BOOLEAN" -> typed(_.contains(BooleanType)),
      "TINYINT or SMALLINT" -> (e => typed(ts =>
        ts.exists(t => t == ByteType || t == ShortType) && !ts.exists(isDecimal))(e) &&
        !isNanos(e)),
      "DECIMAL" -> typed(_.exists(isDecimal)),
      "a nanosecond timestamp" -> isNanos,
      "a TIMESTAMP in the session time zone" ->
        (e => !isNanos(e) &&
          (e.references.exists(c => Set("ltzy", "ntzy", "dy").contains(c.name)) ||
            e.exists {
              case call: StaticInvoke => call.functionName == "makeTimestamp"
              case call: MakeTimestamp => call.dataType == TimestampType
              case _ => false
            })))
    assert(filters.map(_.name).toSet == types.keySet)
    var untyped = 0
    for (row <- rows) {
      val resolved = VarkaCoverageRows.resolve(row.executable, table.columns)
      val byType = types.collect { case (name, is) if is(resolved) => name }.toSet
      val byFilter = filters.filter(_.reads(row.executable)).map(_.name).toSet
      assert(byFilter == byType, s"${row.executable}: filters $byFilter, column types $byType")
      // The per-filter counts below charge a row to the first filter that reads it, so they are
      // ownership counts and a row must have one owner (m8/VARKA-602.md B7). They are the column
      // type counts but for a narrow-and-decimal row, which the DECIMAL filter owns.
      assert(byFilter.size <= 1,
        s"${row.executable}: more than one filter reads the row: $byFilter")
      if (byType.isEmpty) untyped += 1
    }
    val leftOut = rows.groupBy(r => filters.find(_.reads(r.executable)).map(_.name))
    val filtered = rows.size - leftOut.getOrElse(None, Nil).size
    val drawn = projections.size + predicates.size
    val alone = rows.count(r => !readsOtherColumns(r.executable) && unbakedAlone(r.executable))
    val stored = rows.count(r => !r.predicate && pairStored(r.executable))
    // The pools the kernel tests draw from against the oracle: every row of no filtered type, less
    // those this configuration declines alone and those that store a pair; the compile-only
    // tests' pools hold every row but those declined alone.
    assert(drawn + alone + stored == untyped,
      s"$drawn drawn + $alone alone + $stored a pair's store, $untyped of no filtered type")
    // No kernel these tests run needs the offsets of a zone, which they do not pass.
    val kernels = projections.map(r => r -> VarkaExpressionCompiler.compile(
        Seq(Alias(resolve(r.executable), "c")()), columns, VarkaMatrix.base).toScala) ++
      predicates.map(r => r -> VarkaExpressionCompiler.compilePredicate(resolve(r.executable),
        columns, VarkaMatrix.base, VarkaAdmission.NO_HOST_REFUSAL).toScala.map(_.fused))
    val needZones = kernels.collect {
      case (r, Some(k)) if VarkaBatchArgs.zonesNeeded(k.outputs) > 0 => r.executable
    }
    assert(needZones.isEmpty, s"rows drawn whose kernels need a zone's offsets: $needZones")
    val compiled = compileProjections.size + compilePredicates.size
    val compilePool = (compileProjections ++ compilePredicates).map(_.executable).toSet
    val filteredDrawn = rows.filter(r => readsOtherColumns(r.executable))
      .count(r => compilePool(r.executable))
    val aloneAll = rows.count(r => unbakedAloneAll(r.executable))
    assert(compiled + aloneAll == rows.size,
      s"$compiled compiled + $aloneAll declined alone, ${rows.size} rows")
    assert((projections ++ predicates).forall(r => compilePool(r.executable)),
      "a row the kernel tests draw is not in the compile-only pools")
    info(s"coverage accounting: ${rows.size} rows, $drawn drawn, $filtered left out by a filter, " +
      s"$alone declined alone by this configuration, $stored a pair's store, owed by VARKA-359")
    info(s"coverage accounting: the compile-only tests draw $compiled rows, $filteredDrawn of " +
      s"them left out by a filter above, and $aloneAll are declined alone by this configuration")
    for (f <- filters) {
      val n = leftOut.getOrElse(Some(f.name), Nil).size
      info(s"coverage accounting: left out, ${f.name}: $n rows, owed by " +
        f.owedBy.getOrElse("no row"))
    }
    val unowedRows = unowed(rows, filters)
    assert(unowedRows.isEmpty, s"rows left out by a filter that names no owing row: $unowedRows")
    // The check above bites: a filter that owes no row and reads every row is reported for all.
    assert(unowed(rows, Seq(VarkaCoverageRows.Filter("planted", None, _ => true))) ==
      Map("planted" -> rows.size))
  }

  test("random projections of coverage rows are fused or declined in bytes, never thrown") {
    only match {
      case Some(i) => runChecked(drawProjection(seed, i))(checkProjection)
      case None => (0 until iterations).foreach(i =>
        runChecked(drawProjection(seed, i))(checkProjection))
    }
  }

  test("random conjunctions of coverage predicates are fused or declined in bytes, never thrown") {
    only match {
      case Some(i) => runChecked(drawPredicate(seed, i))(checkPredicate)
      case None => (0 until iterations).foreach(i =>
        runChecked(drawPredicate(seed, i))(checkPredicate))
    }
  }

  test("a forced decline leaves the projection the entry was never in") {
    var checked = 0
    val range = only.map(i => i to i).getOrElse(0 until forcedIterations)
    for (iteration <- range) {
      drawForced(seed, iteration).foreach { c =>
        runChecked(c)(checkForced)
        checked += 1
      }
    }
    info(s"$checked of ${range.size} projections had an entry to force")
    // A draw with nothing to force checks nothing; most draws fuse something.
    assert(checked * 2 > range.size, s"only $checked of ${range.size} draws had an entry to force")
  }

  test("the forced-decline check sees a wrong rollback") {
    // One case a fault: the forced entry registers a column only it reads (1), a bound on a column
    // another entry keeps in the table (2), and a column after one an earlier entry reads (3).
    val cases = Seq(
      1 -> (Seq("datediff(d2, d)", "d + CAST(i AS INTERVAL DAY)", "year(d)"), 2),
      2 -> (Seq("d + CAST(i AS INTERVAL DAY)", "i + 1"), 1),
      3 -> (Seq("datediff(d2, d)", "d + CAST(i AS INTERVAL DAY)", "i - 1"), 2))
    for ((fault, (sqls, force)) <- cases) {
      val c = VarkaCompositionCase("forced", sqls.map(sql => Entry(sql, resolve(sql))).toVector,
        VarkaMatrix.base.withForceResidualAt(force), 0L, s"planted fault $fault")
      checkForced(c)
      val e = intercept[org.scalatest.exceptions.TestFailedException](
        checkForced(c.copy(options = c.options.withMisdescribeRollback(fault))))
      assert(e.getMessage.contains("a forced decline differs from the entry deleted"),
        s"fault $fault: ${e.getMessage}")
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The shrinker on this fuzzer's cases (VARKA-294).
  // ---------------------------------------------------------------------------------------------

  /**
   * A planted-bug wide case's failure and its shrink: the first that fails of ten draws which
   * hold the planted node, each first passed through [[startAtDateAdd]]. Few of the table's rows
   * build that node, and a configuration that declines some row alone shifts every draw, so ten
   * draws taken blindly can all miss it.
   */
  private def shrunkPlanted(name: String): (VarkaCompositionCase, VarkaFailureSignature,
      VarkaCompositionShrinker.Shrunk) = {
    val found = (0 until 200).iterator.map(drawWide(seed, _))
      .filter(_.entries.exists(e => isPlainDateAdd(e.expr))).take(10)
      .map(c => planted(startAtDateAdd(c), name))
      .map(c => (c, outcomeOf(checkWide)(c))).collectFirst { case (c, Some(sig)) => (c, sig) }
    val (c, sig) = found.getOrElse(
      fail(s"$name: no failing wide case in 10 draws that hold a plain date_add"))
    (c, sig, VarkaCompositionShrinker.shrink(c, sig, outcomeOf(checkWide)))
  }

  /**
   * Whether `e` is a date_add of a literal day count, which compiles to `AddDays`, the node
   * `misdescribeAdd` breaks. A runtime count compiles to checked arithmetic (VARKA-809).
   */
  private def isPlainDateAdd(e: Expression): Boolean = e match {
    case add: DateAdd => add.days.foldable
    case _ => false
  }

  /**
   * Under `severalKernels=false`, `c` rotated to start at its first entry whose root is a
   * plain date_add; `c` itself under the defaults or when no root is one. With several kernels
   * off a kernel holds one lane, the first entry's, so a draw that starts on the long lane leaves
   * every AddDays out of the kernel and the planted `misdescribeAdd` cannot fail it. The label
   * says the case was rotated, since `drawWide` alone gives the drawn order.
   */
  private def startAtDateAdd(c: VarkaCompositionCase): VarkaCompositionCase = {
    val at = c.entries.indexWhere(e => isPlainDateAdd(e.expr))
    if (c.options.severalKernels() || at <= 0) c
    else c.copy(entries = c.entries.drop(at) ++ c.entries.take(at),
      label = s"${c.label}\n  (rotated to start at entry $at)")
  }

  test("a planted bug in a wide projection shrinks from hundreds of entries to a few") {
    val (c, sig, shrunk) = shrunkPlanted("misdescribeAdd")
    val small = shrunk.small
    info(s"${c.entries.size} entries shrunk to ${small.entries.size} in ${shrunk.runs} runs, " +
      s"${shrunk.millis} ms: ${VarkaCompositionCase.describe(small)}")
    assert(c.entries.size >= 150)
    assert(small.entries.size <= 3, VarkaCompositionCase.describe(small))
    assert(small.entries.map(e => VarkaCompositionShrinker.size(e.expr)).sum <=
      small.entries.map(e => VarkaCompositionShrinker.size(e.expr)).size * 8,
      VarkaCompositionCase.describe(small))
    assert(VarkaFuzzCase.optionDelta(small.options).contains("misdescribeAdd=true"))
    assert(VarkaFuzzCase.optionDelta(small.options).size <= 3)
    assert(sig.kind == "generated class: NoSuchMethodError", sig)
    assert(shrunk.runs <= 300 && shrunk.millis < 30000L && !shrunk.stoppedEarly, shrunk.toString)
    assert(shrunk.stable)
  }

  test("ddmin over the entries finds the pair a failure needs") {
    val c = drawProjection(seed, 3)
    val sixty = (0 until 60).map(i => c.entries(i % c.entries.size).copy(sql = s"row$i")).toVector
    val base = c.copy(entries = sixty)
    val sig = new VarkaFailureSignature("test", "needs a pair")
    def outcome(x: VarkaCompositionCase): Option[VarkaFailureSignature] =
      if (Seq("row7", "row41").forall(r => x.entries.exists(_.sql == r))) Some(sig) else None
    val shrunk = VarkaCompositionShrinker.shrink(base, sig, outcome)
    assert(shrunk.small.entries.map(_.sql) == Vector("row7", "row41"), shrunk.small.entries)
    assert(shrunk.stable && !shrunk.stoppedEarly)
  }

  test("an entry's expression shrinks to the node a failure needs") {
    val nested = Entry("date_add(last_day(d), 3)", resolve("date_add(last_day(d), 3)"))
    val base = VarkaCompositionCase("projection", Vector(nested), VarkaMatrix.base, 0L, "")
    val sig = new VarkaFailureSignature("test", "needs last_day")
    def outcome(x: VarkaCompositionCase): Option[VarkaFailureSignature] =
      if (x.entries.exists(_.expr.sql.contains("last_day"))) Some(sig) else None
    val shrunk = VarkaCompositionShrinker.shrink(base, sig, outcome)
    assert(VarkaCompositionShrinker.size(nested.expr) > 3)
    assert(shrunk.small.entries.head.expr.sql.startsWith("last_day("), shrunk.small.entries)
    assert(VarkaCompositionShrinker.size(shrunk.small.entries.head.expr) == 2)
  }

  test("a failure fails its test with the smaller case in the message") {
    val (c, _, _) = shrunkPlanted("misdescribeAdd")
    val e = intercept[org.scalatest.exceptions.TestFailedException](runChecked(c)(checkWide))
    assert(e.getMessage.contains("shrunk to kind=wide"), e.getMessage)
    assert(e.getMessage.contains("signature: generated class: NoSuchMethodError"), e.getMessage)
  }

  test("a failure with a listed signature is reported as known, not failed") {
    val (c, sig, _) = shrunkPlanted("misdescribeAdd")
    val known = java.util.List.of(new VarkaKnownFailures.Entry("wide", seed, 0, sig, "test"))
    assert(runChecked(c, known)(checkWide).isEmpty)
  }

  test("every known composition failure still reproduces") {
    val replay = (e: VarkaKnownFailures.Entry) => e.lane match {
      case "projection" => outcomeOf(checkProjection)(drawProjection(e.seed, e.iteration))
      case "predicate" => outcomeOf(checkPredicate)(drawPredicate(e.seed, e.iteration))
      case "wide" => outcomeOf(checkWide)(drawWide(e.seed, e.iteration))
      case "forced" => drawForced(e.seed, e.iteration).flatMap(outcomeOf(checkForced))
      // The IR fuzzer's entries are replayed by its own suite.
      case _ => Some(e.signature)
    }
    val stale = VarkaKnownFailures.stale(VarkaKnownFailures.entries,
      (e: VarkaKnownFailures.Entry) => replay(e).toJava).asScala
    assert(stale.isEmpty, "these known fuzz failures no longer reproduce; delete them from " +
      s"${VarkaKnownFailures.PATH}: ${stale.mkString(", ")}")
  }
}
