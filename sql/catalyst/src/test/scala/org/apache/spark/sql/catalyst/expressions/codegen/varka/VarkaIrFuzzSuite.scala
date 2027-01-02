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

import java.time.Instant
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.{Alias, AttributeReference, Cast, NamedExpression}
import org.apache.spark.sql.catalyst.expressions.{Year => CatalystYear}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.{
  BoolOutput, CondValue, Greatest, IfElse, Least}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.{LastDay, WeekOfYear, Year}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.{Compare, CrossLane}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.{
  ConvertLane, GuardedRange, NarrowLane, WidenLane}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.{
  AddDays, NextDay, ThursdayOf}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.{
  ConstDivide, IntDivide}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.{
  ZoneForm, ZoneIndex, ZoneStep}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.{
  BitOp, IntArith, IntNeg}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIrGrammar.Drawn
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{ColumnRef, LiteralSlot}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.{Fma, MathUnary}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.{ToInstant, ToLocal}
import org.apache.spark.sql.catalyst.util.{DateTimeConstants, DateTimeUtils}
import org.apache.spark.sql.types.{DateType, TimestampNTZType}

/**
 * Random IR trees against the reference evaluator.
 *
 * The emitter suite's matrices are exhaustive over the shapes someone thought to write. This
 * suite writes the others: for each iteration a fresh `Random` seeded from the run seed and the
 * iteration number builds one to three roots out of every supported node type, over one to
 * three int32 columns and up to two literal slots, picks a length, a null pattern per column
 * and a random `VarkaEmitOptions` variant, emits and loads the kernel, runs it once and checks
 * every row and validity bit against [[VarkaReferenceEvaluator]]. A failure names the seed and
 * the iteration, the roots in canonical form, the options, the length and the patterns, and
 * replays with `-Dvarka.fuzz.seed=<seed> -Dvarka.fuzz.only=<iteration>`.
 *
 * What it is for: the class of bug where a slot or a local means two things under two option
 * settings, or a lane-group tail or a validity word is right for every curated shape and wrong
 * for one nobody curated. Random option combinations are the point - every boolean `with*` on
 * the options record is toggled at random (the fault injector excepted), the mod-7 lowering is
 * drawn from all three, and `groupBudget` is sometimes narrowed - so a new option is fuzzed the
 * day it lands without anyone touching this file.
 *
 * The shapes respect the emitter's structural rules, which are the compiler's: a day offset is a
 * literal slot or a column, `next_day`'s weekday and `add_months`' month count are a literal
 * slot or a column, `IsNotNull` is over a column, a selection kernel has one condition root.
 *
 * Ranges: calendar nodes are defined over `VarkaChrono`'s narrowed day range, so every tree
 * carries a bound on the magnitude of its value and a calendar node is only put over a subtree
 * whose bound fits inside that range with slack. Columns hold days within plus or minus 2.5
 * million (about six thousand years either side of 1970) and literals within plus or minus
 * 4000, which keeps sums of two columns and chains of offsets inside the range too.
 *
 * The long lane has a corpus of its own, drawn from `VarkaIrGrammar.LongShapes` over 64-bit
 * columns and literals and run through the kernel's eight-argument entry point against
 * `evalLong`. It is a second sequence with a second seed rather than long shapes mixed into the
 * first, because the first is also the emitted-bytes oracle's committed corpus. Its value roots
 * are narrowed to an int column where their bound fits (`LongShapes.root`, VARKA-235), and a
 * narrowing root's output is read at the store's four bytes a row. The same
 * option draws apply, which is what puts `useAVX` under the constant division and so fuzzes
 * both of its lowerings on one machine.
 *
 * Past the ceilings (VARKA-238): the byte budget is drawn small as well as off and 8000, so the
 * regroup and the declines happen at the widths drawn here, and a third test composes
 * `drawWideShape`'s roots into kernels of at least 250 outputs, past the driver's ceiling of about
 * 180 groups, under option variants that reach every size mechanism - the regroup, the call-site
 * splits and their rollback, the split driver's stages, both grouping switches dropped, and the
 * decline. Every composition is checked row by row, under the defaults where its variant
 * declines. A mechanism the drawn compositions miss is drawn for, up to six more cycles of the
 * variants, and a run that still reaches no instance of it fails (`VarkaEmitTrace`, VARKA-289).
 *
 * Variants (VARKA-278): a draw that passes is emitted again in the variants of
 * `VarkaVariants` - beside a child, permuted, duplicated, copied, beside a stranger, its literals
 * in columns, its columns renumbered, an untaken arm replaced - each compared with the reference
 * evaluator through `VarkaVariantCheck`, so random trees larger than the small-tree series' meet
 * the variants too. The stranger is the draw's next root over copies of its columns, and an
 * untaken arm is replaced by one of the draw's own value subtrees, so every tree a variant adds
 * is one the draw's columns were drawn for. A variant's failure is reported with the variant and
 * the draw's replay, not shrunk.
 *
 * What the emitter reached (VARKA-280): the int-lane, long-lane and wide tests each print which
 * of the emitter's mechanisms (`VarkaEmitMechanism`) their emissions reached, which they never
 * did, and how many distinct plans and mechanism sets they produced (`VarkaEmitReach`); with
 * `VARKA_REACH_DUMP=<dir>` the reports are written there as `VarkaIrFuzzSuite.md`, the file under
 * `sql/varka/coverage/reach/` that row 265 reads. An opt-in test measures steering toward unseen
 * mechanisms against the plain draws (`VarkaSteering`), which the measurement kept out of the
 * main tests.
 *
 * Budget: `-Dvarka.fuzz.iterations` (default 300, a few seconds); `-Dvarka.fuzz.wide` (default
 * 10 compositions, a few seconds); `-Dvarka.fuzz.seed` (default fixed, so the committed run is
 * reproducible and a nightly can vary it). The iterations and the seed apply to both lanes.
 * `-Dvarka.fuzz.variantsEvery=n` takes the variants of every n-th draw (default 1, every draw;
 * 0 none), which is how the nightly's forty thousand draws a lane stay inside the test's cap.
 * `-Dvarka.fuzz.edges=n` puts a type's edge value in one cell in n of the int, long and mixed
 * draws (default 0, none: `VarkaFuzzTypes.ValueSource`) and of the narrow ones (default 4, and
 * 0 for none): one property moves both. A failure under it names it, and its replay needs it
 * too; a narrow failure's label always names its share. The narrow sequences take
 * `-Dvarka.fuzz.narrowIterations` (default 300), which `varka.fuzz.iterations` does not scale.
 *
 * Under another JVM (VARKA-272, `dev/varka_platform.sh`): `-Dvarka.fuzz.tier=interpreter|c1|c2|
 * xcomp` names the tier the JVM's flags must show and the compiled test's rules follow,
 * `-Dvarka.fuzz.vectorSupport=true|false` what `EnableVectorSupport` must read, and
 * `-Dvarka.fuzz.answers=<file>` has every compared batch's digest written, for the comparison
 * across JVMs (`VarkaAnswerLog`).
 */
class VarkaIrFuzzSuite extends SparkFunSuite with VarkaMatrixTests with VarkaOwnJvm {

  // The grammar's bounds and seeds, by the names this suite has always used.
  private val columnBound = VarkaIrGrammar.COLUMN_BOUND
  private val intColumnBound = Math.toIntExact(columnBound)
  private val literalBound = VarkaIrGrammar.LITERAL_BOUND
  private val longColumnBound = VarkaIrGrammar.LONG_COLUMN_BOUND
  private val longLiteralBound = VarkaIrGrammar.LONG_LITERAL_BOUND
  private val fuzzSeed = VarkaIrGrammar.FUZZ_SEED
  private val longFuzzSeed = VarkaIrGrammar.LONG_FUZZ_SEED

  // Every column cell is drawn by its type's value source (`VarkaFuzzTypes`): the int corpus's
  // day columns by `DATE`'s and its month count by `YM_INTERVAL`'s, the mixed draw's int columns
  // by `INT`'s, the long lane's by `LONG`'s. A source draws the uniform cell from the case's own
  // stream, exactly as the grammar's `within` does, and replaces one cell in
  // `-Dvarka.fuzz.edges` by an edge value of the type, the coin and the edge drawn from a stream
  // of the case's own (`valueStream`). The default is no edges, so every cell is the uniform
  // draw it always was; a hunt turns them on.
  private val intValues = VarkaFuzzTypes.values(VarkaTypeId.INT)
  private val dateValues = VarkaFuzzTypes.values(VarkaTypeId.DATE)
  private val monthValues = VarkaFuzzTypes.values(VarkaTypeId.YM_INTERVAL)
  private val longValues = VarkaFuzzTypes.values(VarkaTypeId.LONG)
  private val edgeOneIn = sys.props.get("varka.fuzz.edges").map(_.toInt)
    .getOrElse(VarkaFuzzTypes.ValueSource.NO_EDGES)
  // In a failure's label and replay only when set, so the committed draws' labels, which the
  // answers log keys its digests by, stay as they were.
  private val edgesLabel = if (edgeOneIn > 0) s" edges=$edgeOneIn" else ""
  private val edgesReplay = if (edgeOneIn > 0) s" -Dvarka.fuzz.edges=$edgeOneIn" else ""

  // `-Dvarka.fuzz.seed` moves the fuzz trees only. A test that asserts a draw reaches a form (or
  // that the committed draws hold none) states a property of the grammar, so it draws at the
  // committed seed - `fuzzSeed`, `longFuzzSeed` or a `VarkaIrGrammar.*_FUZZ_SEED` - and passes or
  // fails the same at every night's seed (VARKA-348). The wide compositions' mechanism reach
  // stays on the night's seed: it draws further compositions before it fails.
  private val seed = sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(fuzzSeed)
  private val longSeed = sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(longFuzzSeed)
  private val mixedSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.MIXED_FUZZ_SEED)
  private val floatingCastSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.FLOATING_CAST_FUZZ_SEED)
  private val iterations = sys.props.get("varka.fuzz.iterations").map(_.toInt).getOrElse(300)
  private val only = sys.props.get("varka.fuzz.only").map(_.toInt)
  private val variantsEvery = sys.props.get("varka.fuzz.variantsEvery").map(_.toInt).getOrElse(1)
  private val classCounter = new AtomicInteger(0)
  private val skippedPastTheCap = new AtomicInteger(0)
  /** Variants over the op cap of the form without a budget, skipped (VARKA-323). */
  private val skippedPastTheOpCap = new AtomicInteger(0)
  // What the random shapes' emissions did about size, reported after each run (VARKA-238).
  private val randomTrace = new VarkaEmitTrace
  // What each reporting test's emissions reached, for the file row 265 reads (VARKA-280).
  private val reachReports = scala.collection.mutable.ArrayBuffer.empty[VarkaEmitReach]
  // The draws the option matrix's reach filter took as the defaults run's (VARKA-507).
  private val matrixReach = new VarkaReach.Tally
  private val lengths = VarkaLaneFuzz.LENGTHS.asScala.map(_.intValue).toSeq

  /**
   * The options `randomOptions` draws: all but the fault injectors, the miscompiled forms and
   * those one node kind alone reads (`VarkaEmitOption.drawnInGeneral`).
   */
  private val fuzzedOptions = VarkaEmitOption.TABLE.asScala.toSeq
    .filter(o => VarkaEmitOption.drawnInGeneral(o))

  /**
   * The options drawn from the case's own stream, in the order they were drawn when the order
   * froze (VARKA-348): the order of their `with*` setters' names. A name sorted into the middle
   * of that order would shift every later coin of every draw, and with them the data drawn after,
   * so a seed recorded in a failure or pinned in a test, such as the stranger draw below, would
   * stop drawing what it drew. So this list never changes, and an option added to the table later
   * is drawn from a stream of its own (`ownStream`), which leaves every other draw as it was.
   */
  private val streamOptions = Seq("callSiteBudget", "checkIntOverflow", "cse",
    "denseValidityOnce", "division", "driverOutputTable", "elideChronoMonth",
    "elideUnreadLocals", "exactGrouping", "exactRefusalStatus", "floorMod7", "fusedCeiling",
    "groupBudget", "groupBudgetUnderPrediction", "groupLocalSlots", "guardDayProducers",
    "guardUnderArm", "heavyGroupOutputs", "julianMap", "lanesOverride",
    "materializeChronoPrefix", "methodByteBudget", "mulHiDivide", "narrowHalfSpecies",
    "narrowLanes", "neriSchneiderMonth", "planSize", "predictGrouping", "rangeSets",
    "severalKernels", "shareChronoPrefix", "shareWholeNodes", "splitConditions", "splitDriver",
    "truncDate", "useAVX", "validityByBitmap", "validityByWidth", "validityByWord",
    "validityOrFirst")

  /**
   * How many constants an enum of `streamOptions` had when the order froze, where it has more
   * now. The case's stream draws among those, and a constant added later is drawn from the
   * option's own stream, each constant as likely as another. So a recorded seed keeps its
   * constant unless its draw takes an added one.
   */
  private val frozenConstants = Map("floorMod7" -> 3)

  private val fuzzedByName = fuzzedOptions.map(o => o.name -> o).toMap

  /** The options added after the order froze, each drawn from `ownStream`. */
  private val lateOptions = fuzzedOptions.filterNot(o => streamOptions.contains(o.name))

  /**
   * The stream an option added after the order froze draws its value from: seeded by the draw's
   * seed, its iteration and the option's name, so it is the same for every replay of the draw
   * and independent of every other option.
   */
  private def ownStream(drawSeed: Long, iteration: Int, name: String): Random =
    new Random(new java.util.SplittableRandom(
      (drawSeed * 1000003L + iteration) ^ (name.hashCode * 0x9E3779B97F4A7C15L)).nextLong())

  /** The stream the edge arm of a case's value sources draws from. */
  private def valueStream(drawSeed: Long, iteration: Int): Random =
    ownStream(drawSeed, iteration, "values")

  /**
   * The options only a decimal output's store reads (VARKA-157), in table order: `decimalStore`.
   * The general draws leave them out (`VarkaEmitOption.readOnlyBy`), since no shape of the other
   * sequences holds a decimal output, so the decimal sequence (`drawLong` with `decimal`) draws
   * them after the rest.
   */
  private val decimalOptions = VarkaEmitOption.TABLE.asScala.toSeq
    .filter(o => o.reason.drawn &&
      VarkaEmitOption.readOnlyBy(o).toScala.contains(classOf[WidenDecimal]))

  /**
   * The options only a shape over a decimal column can be changed by (VARKA-348, VARKA-347), in
   * table order: `decimalAbsLanewise`, read by the long-lane `abs` of a decimal's value, the
   * decimal load's forms, `decimalLoad` and `decimalCheckShuffleFree`, and the int arm's
   * `decimalIntLane`. The general draws leave
   * them out, since none of their shapes holds a decimal column, so the decimal value draw draws
   * them after the rest: the first from the case's stream, as the committed seeds recorded it,
   * and each later one from a stream of its own (`decimalColumnOwnStream`), so that adding one
   * moves no recorded draw.
   */
  private val decimalColumnOptions = VarkaEmitOption.TABLE.asScala.toSeq
    .filter(o => o.reason.drawn &&
      VarkaEmitOption.readOnlyBy(o).toScala.contains(classOf[VarkaLeafNodes.DecimalColumn]))

  /** The decimal column options the case's own stream draws: those the committed seeds hold. */
  private val decimalColumnCaseStream = Set("decimalAbsLanewise")

  /** `decimalColumnOptions` drawn over `base`, each where `decimalColumnOptions` says. */
  private def drawDecimalColumnOptions(rnd: Random, base: VarkaEmitOptions, drawSeed: Long,
      iteration: Int): VarkaEmitOptions = {
    val (caseStream, own) = decimalColumnOptions.partition(o => decimalColumnCaseStream(o.name))
    own.foldLeft(drawOptions(rnd, base, caseStream)) { (opts, o) =>
      drawOptions(ownStream(drawSeed, iteration, o.name), opts, Seq(o))
    }
  }

  /**
   * A random variant of the options record, drawn from the options table: every option but the
   * fault injectors, the miscompiled forms and those one node kind alone reads
   * (`VarkaEmitOption.drawnInGeneral`), a boolean as a coin, an enum as
   * one of its constants, and an int one time in five from the values its table entry lists - a
   * lanes override from the powers of two, the AVX level from the levels either side of 3 where
   * the 64-bit division changes lowering, the method byte budget from off, the HotSpot limit and
   * the smaller budgets that bring the size machinery down to the widths drawn here (VARKA-238),
   * and the other budgets from small values. The options of `streamOptions` are drawn from
   * `rnd`, in its fixed order, and every later one from its own stream, so that a seed recorded
   * in a failure keeps drawing the same options and data when an option is added; a constant
   * added to one of the first is drawn as `frozenConstants` says. The draw is
   * laid over `base`, the matrix's options for every draw but the one that asks what the
   * defaults run drew: an option drawn by its coin is the same over either base, so under a flag
   * or an enum's configuration a draw has the defaults run's options exactly (VARKA-507).
   */
  private def randomOptions(rnd: Random, base: VarkaEmitOptions, drawSeed: Long,
      iteration: Int): VarkaEmitOptions = {
    var opts = base
    def draw(option: VarkaEmitOption, from: Random): Unit = option match {
      case flag: VarkaEmitOption.Flag => opts = flag.`with`(opts, from.nextBoolean())
      case choice: VarkaEmitOption.Choice[_] =>
        val size = choice.constants.size
        val frozen = frozenConstants.getOrElse(choice.name, size)
        opts = choice.withIndex(opts, from.nextInt(frozen))
        if (frozen < size) {
          val index = ownStream(drawSeed, iteration, choice.name).nextInt(size)
          if (index >= frozen) opts = choice.withIndex(opts, index)
        }
      case count: VarkaEmitOption.Count =>
        if (from.nextInt(5) == 0) {
          opts = count.`with`(opts, count.fuzzDraws.get(from.nextInt(count.fuzzDraws.size)))
        }
    }
    streamOptions.foreach(name => draw(fuzzedByName(name), rnd))
    lateOptions.foreach(o => draw(o, ownStream(drawSeed, iteration, o.name)))
    opts
  }

  /** `options` drawn over `base` from `rnd` in their order, each as `randomOptions` draws it. */
  private def drawOptions(rnd: Random, base: VarkaEmitOptions,
      options: Seq[VarkaEmitOption]): VarkaEmitOptions = {
    var opts = base
    for (option <- options) {
      option match {
        case flag: VarkaEmitOption.Flag => opts = flag.`with`(opts, rnd.nextBoolean())
        case choice: VarkaEmitOption.Choice[_] =>
          opts = choice.withIndex(opts, rnd.nextInt(choice.constants.size))
        case count: VarkaEmitOption.Count =>
          if (rnd.nextInt(5) == 0) {
            opts = count.`with`(opts, count.fuzzDraws.get(rnd.nextInt(count.fuzzDraws.size)))
          }
      }
    }
    opts
  }

  private val patternNames = VarkaLaneFuzz.PATTERN_NAMES.asScala.toSeq

  private def pattern(rnd: Random, which: Int, length: Int): Int => Boolean = {
    val p = VarkaLaneFuzz.pattern(rnd, which, length)
    i => p.test(i)
  }

  /**
   * The shape's class, or None for a shape no form of the emitter holds. Under the byte budget
   * a shape whose single output is over the budget declines with a reason, by design (VARKA-87);
   * the heaviest trees are the ones most worth checking, so such a shape is run in the form
   * without the budget rather than skipped. When that form declines too, or the budget was off
   * and it declined at once, the reason is the class-file cap on a method's code, the one limit
   * the legacy form has: the JVM holds no method the emitter could make of the shape, the
   * decline is the emitter's answer (VARKA-219), and the shape is counted and skipped. Anything
   * else the emitter throws is a failure - it rejected a shape the grammar builds.
   *
   * `overTheOpCap` says the emitter's form without a budget cannot hold the shape, by
   * `fitsBudgets`: a variant that grew a draw past `MAX_FUSED_NODES` or `MAX_CHAIN_DEPTH`, which
   * the grammar's own shapes never are (VARKA-323), or a draw whose composites lower past the op
   * cap, which the grammar counts a node each (VARKA-360). It is asked only when the emitter
   * rejects the shape. Such a shape is counted and skipped, not failed, when the rejection is
   * that cap's and the form that threw is one the cap applies to: the chain depth in either form,
   * the op count only without a budget. A draw whose options have no budget is first retried with
   * the defaults' budget, which has no op cap, so the shape is still checked where that form holds
   * it. Any other rejection fails.
   */
  private def emitOrSkip(context: String, options: VarkaEmitOptions,
      overTheOpCap: => Boolean = false)(
      emitWith: VarkaEmitOptions => Array[Byte]): Option[Array[Byte]] = {
    // Whether `e`, thrown by the form `budget` selects, is the cap the shape is over.
    def capRejection(e: IllegalArgumentException, budget: Int): Boolean = {
      val message = Option(e.getMessage).getOrElse("")
      (message.contains("MAX_CHAIN_DEPTH=") ||
        (budget == 0 && message.contains("MAX_FUSED_NODES="))) && overTheOpCap
    }
    def pastTheOpCap(): Option[Array[Byte]] = {
      skippedPastTheOpCap.incrementAndGet()
      None
    }
    def pastTheCap(d: VarkaEmitDeclined): Option[Array[Byte]] = {
      assert(d.getMessage.contains("over the class-file cap of"),
        s"$context: declined with no budget to decline on: ${d.getMessage}")
      skippedPastTheCap.incrementAndGet()
      None
    }
    // The form without a budget, after the budget form declined on size.
    def withoutBudget(): Option[Array[Byte]] =
      try {
        Some(emitWith(options.withMethodByteBudget(0)))
      } catch {
        case again: VarkaEmitDeclined => pastTheCap(again)
        case e: IllegalArgumentException if capRejection(e, 0) => pastTheOpCap()
        case e: IllegalArgumentException =>
          fail(s"$context: the emitter rejected the shape without the budget: " +
            e.getMessage, e)
        case e: IllegalStateException =>
          fail(s"$context: the emitter failed its own check without the budget: " +
            e.getMessage, e)
      }
    // A shape over the op cap in a draw with no budget, in the defaults' budget form.
    def withBudget(): Option[Array[Byte]] = {
      val budgeted = options.withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
      try {
        Some(emitWith(budgeted))
      } catch {
        case _: VarkaEmitDeclined => pastTheOpCap()
        case e: IllegalArgumentException if capRejection(e, budgeted.methodByteBudget()) =>
          pastTheOpCap()
        case e: IllegalArgumentException =>
          fail(s"$context: the emitter rejected the shape under the defaults' budget: " +
            e.getMessage, e)
        case e: IllegalStateException =>
          fail(s"$context: the emitter failed its own check under the defaults' budget: " +
            e.getMessage, e)
      }
    }
    try {
      Some(emitWith(options))
    } catch {
      case d: VarkaEmitDeclined if options.methodByteBudget() > 0 =>
        assert(d.getMessage.contains("bytes"), s"$context: a size decline without a size")
        withoutBudget()
      case d: VarkaEmitDeclined => pastTheCap(d)
      case e: IllegalArgumentException if capRejection(e, options.methodByteBudget()) =>
        if (options.methodByteBudget() == 0 && !e.getMessage.contains("MAX_CHAIN_DEPTH=")) {
          withBudget()
        } else {
          pastTheOpCap()
        }
      case e: IllegalArgumentException =>
        fail(s"$context: the emitter rejected the shape: ${e.getMessage}", e)
      // One of the emitter's own invariants, such as the word check: named with the shape, so
      // a failure found at a high iteration count says which iteration to replay.
      case e: IllegalStateException =>
        fail(s"$context: the emitter failed its own check: ${e.getMessage}", e)
    }
  }

  private def drawInt(iteration: Int, drawSeed: Long = seed,
      base: VarkaEmitOptions = VarkaMatrix.base, nulling: Boolean = false,
      products: Boolean = false): VarkaFuzzCase = {
    val rnd = VarkaIrGrammar.shapeRandom(drawSeed, iteration)
    // The shape itself comes from the shared draw, so this suite and the emitted-bytes oracle
    // run over one corpus; `rnd` is left where the lane values and null patterns below pick up.
    // The nulling draw is the same grammar with nulling range guards among its guards, and the
    // products' draw is it with checked multiplies among its values.
    val drawn =
      if (nulling) VarkaIrGrammar.drawNullingShape(rnd)
      else if (products) VarkaIrGrammar.drawCheckedProductShape(rnd)
      else VarkaIrGrammar.drawShape(rnd)
    val roots = drawn.roots
    val (numInputs, numLiterals) = (drawn.numInputs, drawn.numLiterals)
    val (smallOrdinal, levelOrdinal) = (drawn.smallOrdinal, drawn.levelOrdinal)
    val lits = Array.fill(numLiterals)(rnd.nextInt(2 * literalBound + 1) - literalBound)
    val length = lengths(rnd.nextInt(lengths.length))
    val patternIds = Seq.fill(numInputs)(rnd.nextInt(patternNames.length))
    val patterns = patternIds.map(pattern(rnd, _, length))
    // Forcing the masked path reports one null over a full bitmap, which the dispatcher reads
    // as "has nulls". Never at length 1: a null count equal to the length is the contract's
    // all-null column, and the fuzzer's first run found exactly that contradiction (44 cases,
    // every one at length 1) before it found anything about the kernel.
    val forceMasked = length > 1 && rnd.nextInt(4) == 0
    val drawnOptions = randomOptions(rnd, base, drawSeed, iteration)
    // A drawn product may overflow, and the reference nulls it; with the check off it would wrap.
    val options = if (products) drawnOptions.withCheckIntOverflow(true) else drawnOptions
    val values = valueStream(drawSeed, iteration)
    val data = Array.tabulate(numInputs, length) { (c, _) =>
      if (c == levelOrdinal) {
        // Exactly the codes TruncLevelLeaf produces; a value outside them is a lane the
        // kernel's contract does not define, so the fuzzer must not invent one.
        DateTimeUtils.TRUNC_TO_WEEK + rnd.nextInt(
          DateTimeUtils.TRUNC_TO_YEAR - DateTimeUtils.TRUNC_TO_WEEK + 1)
      } else {
        // Uniform over the column's bound, the draw `VarkaIrGrammar.within` documents; the
        // sources differ only in their edges.
        if (c == smallOrdinal) {
          monthValues.draw(rnd, values, VarkaChrono.MONTH_ARITH_MAX_MONTHS, edgeOneIn).toInt
        } else {
          dateValues.draw(rnd, values, intColumnBound, edgeOneIn).toInt
        }
      }
    }

    val context = s"seed=$drawSeed iteration=$iteration " +
      s"roots=${roots.asScala.map(r => VarkaVectorIR.canonical(r)).mkString("[", ", ", "]")} " +
      s"options=${if (options.isDefault) "(defaults)" else options.canonical()} " +
      s"length=$length patterns=${patternIds.map(patternNames).mkString(",")} " +
      s"literals=${lits.mkString(",")} forceMasked=$forceMasked$edgesLabel"

    new VarkaFuzzCase(LaneType.INT, roots, numInputs, lits.map(_.toLong), length,
      Array.tabulate(numInputs, length)((c, i) => patterns(c)(i)), data.map(_.map(_.toLong)),
      forceMasked, options, smallOrdinal, levelOrdinal, context)
  }

  /**
   * `runOne` at the long lane: the same draw of length, null patterns, masking and options
   * over a long-lane shape, 64-bit buffers, the eight-argument `run`, and `evalLong` as the
   * oracle. Null lanes are poisoned with the lane's own extremes, for the reason `runOne`
   * gives: every drawn value is inside the guards and the checked modes by construction, so
   * only a poisoned null lane can reach a condemning comparison, and a kernel that reads one
   * has to be caught reading it. The case around the shape is `VarkaLaneFuzz.drawCase`'s, which
   * the narrow sequences share.
   */
  private def drawLong(iteration: Int, drawSeed: Long = longSeed,
      base: VarkaEmitOptions = VarkaMatrix.base, nulling: Boolean = false,
      decimal: Boolean = false, unsigned: Boolean = false,
      wideProducts: Boolean = false, scaleDowns: Boolean = false): VarkaFuzzCase = {
    val rnd = VarkaIrGrammar.shapeRandom(drawSeed, iteration)
    val drawn =
      if (decimal) VarkaIrGrammar.drawDecimalShape(rnd)
      else if (nulling) VarkaIrGrammar.drawNullingLongShape(rnd)
      else if (unsigned) VarkaIrGrammar.drawUnsignedLongShape(rnd)
      else if (wideProducts) VarkaIrGrammar.drawWideProductShape(rnd)
      else if (scaleDowns) VarkaIrGrammar.drawScaleDownShape(rnd)
      else VarkaIrGrammar.drawLongShape(rnd)
    VarkaLaneFuzz.drawCase(drawSeed, iteration, rnd, drawn,
      VarkaLaneFuzz.LaneSource.longLane(edgeOneIn), valueStream(drawSeed, iteration), { r =>
        val drawnOptions = randomOptions(r, base, drawSeed, iteration)
        if (!decimal) drawnOptions else drawOptions(r, drawnOptions, decimalOptions)
      })
  }

  /**
   * Emits the case's kernel and compares it with the reference evaluator, row by row. Throws
   * what the check throws; returns false for a shape past the class-file cap, which
   * `emitOrSkip` counts and skips, and true once the rows are compared.
   */
  private def run(c: VarkaFuzzCase): Boolean = {
    // The long harness at every 64-bit lane, DOUBLE's bits included.
    val long = c.lane.bits() == java.lang.Long.SIZE
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedFuzz" +
      s"${if (long) "Long" else ""}${classCounter.addAndGet(1)}"
    def emitWith(o: VarkaEmitOptions): Array[Byte] = VarkaLoopEmitter.emitTraced(
      className, c.roots, c.numInputs, c.lits.length, o, randomTrace)
    // A composite charges the grammar's node budget one node and lowers to as many as 22, so
    // a draw that holds one may be over the op cap of the form without a budget (VARKA-360).
    val overTheOpCap =
      holdsComposite(c.roots) && !fitsWithoutBudget(c.roots, c.numInputs, c.options)
    val bytes = emitOrSkip(c.label, c.options, overTheOpCap)(emitWith) match {
      case Some(b) => b
      case None => return false
    }
    // The case's own null flags and roots, handed to the Java checks as they are; a narrow
    // case's columns are stored at their own width (VARKA-329).
    if (c.lane.isNarrow) {
      VarkaKernelChecks.runAndCompareNarrow(c.label, className, bytes, c.roots, c.numInputs,
        c.lits.map(_.toInt),
        new VarkaKernelChecks.Batch(c.length, c.nulls, c.data.map(_.map(_.toInt)), c.forceMasked),
        false, null)
    } else if (long) {
      VarkaKernelChecks.runAndCompareLong(c.label, className, bytes, c.roots, c.numInputs,
        c.lits, new VarkaKernelChecks.LongBatch(c.length, c.nulls, c.data, c.forceMasked),
        false, null)
    } else {
      VarkaKernelChecks.runAndCompare(c.label, className, bytes, c.roots, c.numInputs,
        c.lits.map(_.toInt),
        new VarkaKernelChecks.Batch(c.length, c.nulls, c.data.map(_.map(_.toInt)), c.forceMasked),
        false, null)
    }
    true
  }

  /** What `run(c)` threw as a signature; None when the case passes or is skipped. */
  private def outcomeOf(c: VarkaFuzzCase): Option[VarkaFailureSignature] =
    try {
      run(c)
      None
    } catch {
      case e: VirtualMachineError => throw e
      case e: InterruptedException => throw e
      case t: Throwable => Some(VarkaFailureSignature.of(t, c.label))
    }

  /** Off with `-Dvarka.fuzz.shrink=false`, which leaves a failure as the generator drew it. */
  private val shrinkFailures = !sys.props.get("varka.fuzz.shrink").contains("false")

  /**
   * Runs the case. A failure - any `Throwable`, a mismatch or an error out of the generated
   * class - is shrunk (VARKA-277) and rethrown as a test failure whose message has the original
   * and the smaller case. True when the case was compared and passed.
   */
  private def runChecked(c: VarkaFuzzCase): Boolean = {
    try run(c) catch {
      case e: VirtualMachineError => throw e
      case e: InterruptedException => throw e
      case t: Throwable if shrinkFailures =>
        val signature = VarkaFailureSignature.of(t, c.label)
        if (VarkaKnownFailures.isKnown(VarkaKnownFailures.entries, signature)) {
          logWarning(s"known fuzz failure, not shrunk: $signature")
          return false
        }
        val shrunk = shrink(c, signature)
        val early = (if (shrunk.stoppedEarly) ", budget reached" else "") +
          (if (shrunk.stable) "" else ", UNSTABLE: it did not fail the same way three times")
        fail(Option(t.getMessage).getOrElse(t.getClass.getName) +
          s"\n  shrunk to ${VarkaFuzzCase.describe(shrunk.small)}" +
          s"\n  (${shrunk.runs} runs, ${shrunk.millis} ms$early); signature: $signature", t)
    }
  }

  private def runOne(iteration: Int): Unit = {
    val c = drawInt(iteration)
    if (runChecked(c) && variantsDue(iteration)) runVariants(c, iteration)
  }

  private def runOneLong(iteration: Int): Unit = {
    val c = drawLong(iteration)
    if (runChecked(c) && variantsDue(iteration)) runVariants(c, iteration)
  }

  /**
   * One draw of the third corpus, trees of both lanes (VARKA-28): the same draw of length, null
   * patterns, masking and options, the int columns' values inside the int bound and the long
   * columns' inside the long one, both literal tables, and `VarkaKernelChecks.runAndCompareMixed`
   * as the check. Not shrunk on failure: the shrinker's case holds one literal table, and the
   * failure names its seed and iteration for a replay.
   */
  private def runOneMixed(iteration: Int): Unit =
    runOneMixed(iteration, mixedSeed, "mixed", VarkaIrGrammar.drawMixedShape(_))

  private def runOneMixed(iteration: Int, drawSeed: Long, lane: String,
      draw: java.util.Random => VarkaIrGrammar.DrawnMixed,
      skipPastTheCap: Boolean = false): Unit = {
    val rnd = VarkaIrGrammar.shapeRandom(drawSeed, iteration)
    val drawn = draw(rnd)
    val roots = drawn.roots
    val numInputs = drawn.numInputs
    val intLits = Array.fill(drawn.intLiterals)(VarkaIrGrammar.intWithin(rnd, literalBound))
    // The slots the shape pins follow the drawn ones.
    val pinned = drawn.pinnedLongs.asScala.map(_.longValue).toArray
    val longLits = Array.fill(drawn.longLiterals - pinned.length)(
      VarkaIrGrammar.within(rnd, longLiteralBound)) ++ pinned
    val length = lengths(rnd.nextInt(lengths.length))
    val patternIds = Seq.fill(numInputs)(rnd.nextInt(patternNames.length))
    val patterns = patternIds.map(pattern(rnd, _, length))
    val forceMasked = length > 1 && rnd.nextInt(4) == 0
    val options = randomOptions(rnd, VarkaMatrix.base, drawSeed, iteration)
    val values = valueStream(drawSeed, iteration)
    val data = Array.tabulate(numInputs, length) { (c, _) =>
      if (c < drawn.intInputs) intValues.draw(rnd, values, intColumnBound, edgeOneIn)
      else longValues.draw(rnd, values, longColumnBound, edgeOneIn)
    }
    val label = s"lane=$lane seed=$drawSeed iteration=$iteration " +
      s"roots=${roots.asScala.map(r => VarkaVectorIR.canonical(r)).mkString("[", ", ", "]")} " +
      s"options=${if (options.isDefault) "(defaults)" else options.canonical()} " +
      s"length=$length patterns=${patternIds.map(patternNames).mkString(",")} " +
      s"intLiterals=${intLits.mkString(",")} longLiterals=${longLits.mkString(",")} " +
      s"forceMasked=$forceMasked$edgesLabel"
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedFuzzMixed" +
      classCounter.addAndGet(1)
    val numLiterals = drawn.numLiterals
    def emitWith(o: VarkaEmitOptions): Array[Byte] = VarkaLoopEmitter.emitTraced(
      className, roots, numInputs, numLiterals, o, randomTrace)
    // A tree over the chain cap is one the compiler declines, so there is no kernel to check.
    lazy val overTheCap = skipPastTheCap && !fitsWithoutBudget(roots, numInputs, options)
    emitOrSkip(label, options, overTheCap)(emitWith).foreach { bytes =>
      VarkaKernelChecks.runAndCompareMixed(label, className, bytes, roots, numInputs, intLits,
        longLits, new VarkaKernelChecks.LongBatch(length,
          Array.tabulate(numInputs, length)((c, i) => patterns(c)(i)), data, forceMasked),
        false, null)
    }
  }

  /** A column value of `lane` as the bits a row of both lanes holds: finite at a floating one. */
  private def floatingCastValue(rnd: java.util.Random, lane: LaneType): Long = lane match {
    case LaneType.INT =>
      if (rnd.nextInt(4) == 0) Seq(Int.MinValue, Int.MaxValue, 16777217, -16777217)(rnd.nextInt(4))
      else rnd.nextInt().toLong
    case LaneType.LONG =>
      if (rnd.nextInt(4) == 0) {
        Seq(Long.MinValue, Long.MaxValue, (1L << 53) + 1, (1L << 53) + (1L << 29) + 1,
          4275361147L)(rnd.nextInt(5))
      } else rnd.nextLong() >> rnd.nextInt(64)
    // Finite values only: an arithmetic over two NaNs of different payloads has no one answer
    // (`VARKA-342.md`), and every conversion of a finite value has one.
    case LaneType.FLOAT =>
      var f = java.lang.Float.intBitsToFloat(rnd.nextInt())
      while (f.isNaN || f.isInfinite) f = java.lang.Float.intBitsToFloat(rnd.nextInt())
      java.lang.Float.floatToRawIntBits(f).toLong
    case LaneType.DOUBLE =>
      var d = java.lang.Double.longBitsToDouble(rnd.nextLong())
      while (d.isNaN || d.isInfinite) d = java.lang.Double.longBitsToDouble(rnd.nextLong())
      java.lang.Double.doubleToRawLongBits(d)
    case other => throw new IllegalArgumentException(s"no floating cast column at $other")
  }

  /**
   * One draw of the floating conversions' corpus (VARKA-343): the conversions to a floating lane
   * and between the two, over an int, a bigint, a float and a double column, compared with
   * `VarkaReference.mixedValue` through `VarkaKernelChecks.runAndCompareMixed`. A draw whose kernel
   * the plan refuses under the drawn options - a bigint conversion at the unknown emit level - is
   * counted and skipped, as the compiler declines it. Below `useAVX=3` a bigint converts by its
   * AVX2 form; under the bounded `wideConversionForm=MAGIC`, which the default is at every long
   * lane count but two and the option matrix's base can set, a batch with a bigint past `2^51`
   * may decline, and the reference has no decline.
   */
  private def runOneFloatingCast(iteration: Int): Boolean = {
    val rnd = VarkaIrGrammar.shapeRandom(floatingCastSeed, iteration)
    val roots = VarkaIrGrammar.drawFloatingCastShape(rnd)
    val lanes = VarkaIrGrammar.FLOATING_CAST_COLUMNS.asScala.toIndexedSeq
    val numInputs = lanes.size
    val literals = VarkaIrGrammar.FLOATING_CAST_LITERALS
    // A slot is read as either lane of its width, so each table holds bits that are finite as
    // its floating lane's values; any bits are an integer.
    val intLits = Array.fill(literals)(floatingCastValue(rnd, LaneType.FLOAT).toInt)
    val longLits = Array.fill(literals)(floatingCastValue(rnd, LaneType.DOUBLE))
    val length = lengths(rnd.nextInt(lengths.length))
    val patternIds = Seq.fill(numInputs)(rnd.nextInt(patternNames.length))
    val patterns = patternIds.map(pattern(rnd, _, length))
    val forceMasked = length > 1 && rnd.nextInt(4) == 0
    // The bigint conversions are one instruction at emit level 3, which the options draw only now
    // and then, so half the draws are held at it; the rest keep the drawn level, which lowers
    // them by the AVX2 forms below 3 and refuses them at the unknown level.
    val drawn = randomOptions(rnd, VarkaMatrix.base, floatingCastSeed, iteration)
    val options = if (rnd.nextBoolean()) drawn.withUseAVX(VarkaEmitOptions.AVX512_LEVEL) else drawn
    val data = Array.tabulate(numInputs, length)((c, _) => floatingCastValue(rnd, lanes(c)))
    val label = s"lane=floatingCast seed=$floatingCastSeed iteration=$iteration " +
      s"roots=${roots.asScala.map(r => VarkaVectorIR.canonical(r)).mkString("[", ", ", "]")} " +
      s"options=${if (options.isDefault) "(defaults)" else options.canonical()} " +
      s"length=$length patterns=${patternIds.map(patternNames).mkString(",")} " +
      s"intLiterals=${intLits.mkString(",")} longLiterals=${longLits.mkString(",")} " +
      s"forceMasked=$forceMasked"
    if (VarkaKernelPlan.refusalOf(roots, options).isPresent) {
      return false
    }
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedFuzzFloatingCast" +
      classCounter.addAndGet(1)
    // The count the emitter is told, as the compiler's tables give it: a kernel of one lane reads
    // the one table of its width, of `literals` slots; one of several lanes indexes each lane's
    // own, whatever the total.
    val oneLane = roots.asScala.flatMap(r => VarkaVectorIR.lanesIn(r).asScala).toSet.size == 1
    val numLiterals = if (oneLane) literals else 2 * literals
    def emitWith(o: VarkaEmitOptions): Array[Byte] = VarkaLoopEmitter.emitTraced(
      className, roots, numInputs, numLiterals, o, randomTrace)
    emitOrSkip(label, options)(emitWith).foreach { bytes =>
      val bounded = VarkaMatrixRuns.boundedForms(options)
      VarkaKernelChecks.runAndCompareMixed(label, className, bytes, roots, numInputs, intLits,
        longLits, new VarkaKernelChecks.LongBatch(length,
          Array.tabulate(numInputs, length)((c, i) => patterns(c)(i)), data, forceMasked),
        bounded, null)
    }
    true
  }

  private def variantsDue(iteration: Int): Boolean =
    variantsEvery > 0 && iteration % variantsEvery == 0

  /** What the variants of passing draws came to, by variant and outcome, reported after a run. */
  private val variantCounts = new java.util.concurrent.ConcurrentHashMap[String, AtomicInteger]

  private def countVariant(kind: VarkaVariants.Kind, outcome: String): Unit =
    variantCounts.computeIfAbsent(s"${kind.label} $outcome", _ => new AtomicInteger)
      .incrementAndGet()

  /**
   * The variants of a draw that passed (VARKA-278), each emitted as the draw was - through
   * `emitOrSkip`, its checks on a decline's reason, its count of shapes past the cap and the size
   * trace - and compared through `VarkaVariantCheck`. The stranger is the draw's next root, or
   * its only one, over copies of the columns; an untaken arm's replacement is one of the draw's
   * own value subtrees. A failure, building the variants included, fails the test with the draw
   * to replay.
   */
  /**
   * Whether the emitter's form without a byte budget holds a shape under `options`, as it holds
   * every draw: the op cap and the chain depth. The options are the draw's own with the budget
   * set to 0, since `fitsBudgets` reads the chain cap from them: the cap the draw sets, or the
   * auto cap of the tree at the lane count the draw emits at (`VarkaEmitBudget.chainDepthCap`).
   */
  private def fitsWithoutBudget(roots: java.util.List[VarkaVectorIR], numInputs: Int,
      options: VarkaEmitOptions): Boolean =
    VarkaLoopEmitter.fitsBudgets(roots, numInputs, options.withMethodByteBudget(0))

  /** Whether a root reaches a composite: the lowering returns the list itself where none does. */
  private def holdsComposite(roots: java.util.List[VarkaVectorIR]): Boolean =
    VarkaDecimalLowering.lowerAll(roots, VarkaEmitOptions.DEFAULTS, java.util.Set.of()) ne roots

  private def runVariants(c: VarkaFuzzCase, iteration: Int): Unit = {
    val emit: VarkaVariantCheck.Emit = (roots, numInputs, numLiterals, options, className) =>
      emitOrSkip(s"${c.label} (a variant)", options,
          !fitsWithoutBudget(roots.asJava, numInputs, options))(o => VarkaLoopEmitter.emitTraced(
        className, roots.asJava, numInputs, numLiterals, o, randomTrace))
    def failed(what: String, label: String, t: Throwable): Unit = {
      val signature = VarkaFailureSignature.of(t, label)
      if (VarkaKnownFailures.isKnown(VarkaKnownFailures.entries, signature)) {
        logWarning(s"known fuzz failure in a variant, not counted: $signature")
      } else {
        fail(s"$what of a passing draw failed: " +
          Option(t.getMessage).getOrElse(t.getClass.getName) +
          s"\n  draw: ${VarkaFuzzCase.describe(c)}", t)
      }
    }
    val variants = try {
      val pool = VarkaVariants.valueSubtrees(c.roots).asScala.toSeq
      // The draw's roots as strangers, from the next one round: the first whose variant the
      // form without a budget holds, as the grammar's draws are held.
      val strangers =
        (0 until c.roots.size).map(i => c.roots.get((iteration + 1 + i) % c.roots.size))
      VarkaVariantCheck.variants(c, strangers, pool, iteration,
        v => fitsWithoutBudget(v.roots, v.numInputs, c.options))
    } catch {
      case e: VirtualMachineError => throw e
      case e: InterruptedException => throw e
      case t: Throwable =>
        failed("building the variants", c.label, t)
        Seq.empty
    }
    for ((kind, variant) <- variants; v <- variant) {
      try {
        VarkaVariantCheck.check(c, v, emit) match {
          case VarkaVariantCheck.Compared => countVariant(kind, "compared")
          case VarkaVariantCheck.Declined(_) => countVariant(kind, "declined")
          case VarkaVariantCheck.Skipped => countVariant(kind, "skipped")
        }
      } catch {
        case e: VirtualMachineError => throw e
        case e: InterruptedException => throw e
        case t: Throwable =>
          failed(s"the ${kind.label} variant", VarkaVariantCheck.caseOf(c, v).label, t)
      }
    }
  }


  /**
   * The variants of draw `iteration` at `drawSeed`, run as the fuzzer runs them: how many were
   * skipped past the op cap, and each kind's outcomes. The draw must pass. The suite's counters
   * are left as they were, so the fuzz tests after these report only their own draws.
   */
  private def variantsOf(drawSeed: Long, iteration: Int,
      adjust: VarkaFuzzCase => VarkaFuzzCase = identity): (Int, Map[String, Int]) = {
    val c = adjust(drawInt(iteration, drawSeed))
    assert(runChecked(c), s"draw $iteration at seed $drawSeed did not pass")
    val (opCap, cap) = (skippedPastTheOpCap.getAndSet(0), skippedPastTheCap.get())
    val counts = new java.util.HashMap[String, AtomicInteger](variantCounts)
    variantCounts.clear()
    try {
      runVariants(c, iteration)
      (skippedPastTheOpCap.get(), variantCounts.asScala.map { case (k, v) => k -> v.get }.toMap)
    } finally {
      skippedPastTheOpCap.set(opCap)
      skippedPastTheCap.set(cap)
      variantCounts.clear()
      variantCounts.putAll(counts)
    }
  }

  /** Whether the variant `runVariants` would have taken first is over the op cap. */
  private def firstChoiceOver(drawSeed: Long, iteration: Int,
      kind: VarkaVariants.Kind): Boolean = {
    val c = drawInt(iteration, drawSeed)
    val first = kind match {
      case VarkaVariants.Kind.BESIDE_A_STRANGER => Some(VarkaVariants.besideAStranger(c.roots,
        c.numInputs, c.roots.get((iteration + 1) % c.roots.size)))
      case _ => VarkaVariants.untakenArm(c.roots, c.numInputs, VarkaVariantCheck.armOracle(c),
        VarkaVariants.valueSubtrees(c.roots), iteration).toScala
    }
    first.exists(v => !fitsWithoutBudget(v.roots, v.numInputs, c.options))
  }

  /** A kernel's bytes under a class name, as the compiled histories take it. */
  private type Emit = java.util.function.Function[String, Array[Byte]]

  /** Draws a lane for the compiled histories: `-Dvarka.fuzz.compiled` (VARKA-274). */
  private val compiledDraws = sys.props.get("varka.fuzz.compiled").map(_.toInt).getOrElse(20)

  /**
   * The census's switches (VARKA-326): the first draw of the range (`-Dvarka.fuzz.compiledFrom`,
   * so JVMs split a range), the draws' options (`-Dvarka.fuzz.compiledOptions=defaults` takes the
   * matrix base instead of the drawn ones), and one line per history run on standard output
   * (`-Dvarka.fuzz.census=true`) naming the class the JVM's logs call it by. The same switch
   * prints, once the witness has settled, one `VARKA_COMPILED` line per history run with what its
   * calls came to, which `dev/varka_compiled_fuzz.py` totals over the nightly's JVMs (VARKA-274).
   */
  private val compiledFrom = sys.props.get("varka.fuzz.compiledFrom").map(_.toInt).getOrElse(0)
  private val compiledBaseOptions = sys.props.get("varka.fuzz.compiledOptions").contains("defaults")
  private val censusLines = sys.props.get("varka.fuzz.census").contains("true")

  /** Whether a history not reached fails the compiled test: only on a quiet machine. */
  private val requireTiers = sys.props.get("varka.fuzz.requireTiers").contains("true")

  /**
   * The case as the compiled histories run it, and its kernel under any class name: the options
   * `emitOrSkip` settled on, the budget's own or the form without it, so every history emits what
   * the main test checks. None for a shape past the class-file cap.
   */
  private def compiledForm(c: VarkaFuzzCase): Option[(VarkaFuzzCase, Emit)] = {
    var used = c.options
    def emitWith(o: VarkaEmitOptions)(name: String): Array[Byte] = VarkaLoopEmitter.emitTraced(
      name, c.roots, c.numInputs, c.lits.length, o, randomTrace)
    emitOrSkip(c.label, c.options) { o =>
      val bytes = emitWith(o)("org.apache.spark.sql.varka.execution.VarkaFusedFuzzProbe")
      used = o
      bytes
    }.map(_ => (c.withOptions(used), (name: String) => emitWith(used)(name)))
  }

  /**
   * What one history of `c` throws, as the failure signature of the check's own failure; None
   * when it passes. The shrinker holds a smaller case to the history that failed, not to `cold`,
   * since a failure of compiled code need not show in the interpreter.
   */
  private def historyOutcome(c: VarkaFuzzCase, h: VarkaCompiledCheck.History,
      settings: VarkaCompiledCheck.Settings): Option[VarkaFailureSignature] =
    compiledForm(c).flatMap { case (form, emit) =>
      try {
        VarkaCompiledCheck.run(form, emit, settings.withOnly(h), "")
        None
      } catch {
        case f: VarkaCompiledCheck.HistoryFailure =>
          Some(VarkaFailureSignature.of(f.getCause, c.label))
      }
    }

  /**
   * One case over the histories, a failure handled as `runChecked` handles one: a known failure
   * is logged and the case left; a new one is shrunk against the history that failed and fails
   * the test with the original, the smaller case and its signature. Returns the case's result,
   * None where it was left or past the cap.
   */
  private def runCompiled(c: VarkaFuzzCase, settings: VarkaCompiledCheck.Settings,
      replay: String): Option[VarkaCompiledCheck.Result] = compiledForm(c).flatMap {
    case (form, emit) =>
      try Some(VarkaCompiledCheck.run(form, emit, settings, replay)) catch {
        case f: VarkaCompiledCheck.HistoryFailure =>
          val signature = VarkaFailureSignature.of(f.getCause, c.label)
          if (VarkaKnownFailures.isKnown(VarkaKnownFailures.entries, signature)) {
            logWarning(s"known fuzz failure in history ${f.history.label}, not shrunk: $signature")
            None
          } else if (!shrinkFailures) {
            throw f
          } else {
            val shrunk = VarkaShrinker.shrink(c, signature, (x: VarkaFuzzCase) =>
              historyOutcome(x.withLabel("case"), f.history, settings).toJava)
            val early = (if (shrunk.stoppedEarly) ", budget reached" else "") +
              (if (shrunk.stable) "" else ", UNSTABLE: it did not fail the same way three times")
            fail(f.getMessage + s"\n  shrunk to ${VarkaFuzzCase.describe(shrunk.small)} in " +
              s"history ${f.history.label}\n  (${shrunk.runs} runs, ${shrunk.millis} ms$early); " +
              s"signature: $signature", f)
          }
      }
  }

  /**
   * One `VARKA_COMPILED` line per history run of `results`, each paired with its draw, for the
   * nightly's reader (VARKA-274): the lane, the draw, the history, what its counted calls came to
   * (`Tally.kind`, `-` with the witness off or no counted call), whether its warm-up settled and
   * was confirmed, the settle and wall times in ms, an unsettled warm-up's trap reasons (`-`
   * otherwise), and the case's label on one line. Printed after the witness has settled, since a
   * verdict cannot be read before.
   */
  private def printRunLines(results: Seq[(Int, VarkaCompiledCheck.Result)],
      witnessed: Boolean): Unit = {
    for ((k, r) <- results; run <- r.runs().asScala if run.skipped() == null) {
      val kind = if (witnessed && !run.countedVerdicts().isEmpty) {
        VarkaCompiledCheck.Tally.kind(run)
      } else "-"
      val confirmed = witnessed && run.confirmed()
      val traps = if (run.warmed() && !run.settled() && witnessed) {
        VarkaTierWitness.get().trapReasons(run.className()).toString.replace(" ", "")
      } else "-"
      val label = r.label().replaceAll("\\s+", " ")
      // scalastyle:off println
      println(s"VARKA_COMPILED\t${r.lane()}\t$k\t${run.history().label}\t$kind\t" +
        s"${run.settled()}\t$confirmed\t${run.settleMillis()}\t${run.millis()}\t$traps\t$label")
      // scalastyle:on println
    }
  }

  /**
   * The first `compiledDraws` draws of each lane, each run over the eight histories of
   * `VarkaCompiledCheck` - its answers compared in the interpreter, in C2's code after a warm-up,
   * across a trap and a recompile, and on the way up the tiers with C1 on - and the tier that
   * served each compared call read by `VarkaTierWitness`. A draw whose options set a lanes
   * override runs `cold` only, after every other draw: a second vector species in the JVM makes
   * every later kernel's C2 code box its vectors, which no user's JVM runs. Registered first, so
   * that the other tests' override draws have not run yet.
   *
   * A wrong answer fails, wherever the suite runs. A history whose tier never showed is counted
   * and printed, and fails only under `-Dvarka.fuzz.requireTiers=true`: the suite runs beside other
   * JVMs in the gate, in CI and one JVM per core at night, where C2 compiles late, and the tier
   * facts are held hard by `VarkaTierWitnessSuite` on fixed shapes in the quiet phase. The
   * recording is stopped when the test ends, so the later tests do not pay for it.
   */
  test(s"random IR trees compiled by C2 match the reference evaluator over eight batch " +
      s"histories ($compiledDraws draws a lane)") {
    val settings = VarkaCompiledCheck.Settings.fromProperties()
    // The tier this JVM claims (VARKA-272): its flags are held to the claim first, so that a
    // forked arm whose command line lost a flag fails here, as not the JVM it says it is, and
    // never as a kernel's answer; the facts line is what the arms' report reads.
    val tier = VarkaCompiledCheck.Tier.fromProperty()
    val vectorSupport = sys.props.get("varka.fuzz.vectorSupport").map(_.toBoolean)
    val facts = VarkaPlatformFacts.read()
    info(facts.line())
    val contradictions =
      facts.contradictions(tier, vectorSupport.map(java.lang.Boolean.valueOf).toJava).asScala
    assert(contradictions.isEmpty,
      s"this JVM is not the ${tier.label} tier the run claims: ${contradictions.mkString("; ")}")
    val tally = new VarkaCompiledCheck.Tally
    val drawOf = scala.collection.mutable.ArrayBuffer[(Int, VarkaCompiledCheck.Result)]()
    val overrides = scala.collection.mutable.ArrayBuffer[(Int, VarkaFuzzCase, String)]()
    val draws: Seq[((Int, VarkaEmitOptions) => VarkaFuzzCase, Long)] =
      Seq(((k, base) => drawInt(k, seed, base), seed),
        ((k, base) => drawLong(k, longSeed, base), longSeed))
    try {
      val range = compiledFrom until compiledDraws
      for ((draw, drawSeed) <- draws; k <- only.map(Seq(_)).getOrElse(range)) {
        val drawn = draw(k, VarkaMatrix.base)
        val c = if (compiledBaseOptions) drawn.withOptions(VarkaMatrix.base) else drawn
        val replay = s"-Dvarka.fuzz.seed=$drawSeed -Dvarka.fuzz.only=$k$edgesReplay"
        // Under a configuration, a draw whose options are the ones the defaults run drew for it
        // is the defaults run's case, already compared over all eight histories (VARKA-507).
        if (!compiledBaseOptions && VarkaMatrixRuns.CONFIG.nonEmpty &&
            VarkaReach.ranAtDefaults(c.options, draw(k, VarkaEmitOptions.DEFAULTS).options, null,
              null, matrixReach)) {
          // Counted in the tally, printed once the suite has run.
        } else if (c.options.lanesOverride() != 0) {
          overrides += ((k, c, replay))
        } else {
          runCompiled(c, settings, replay).foreach { r =>
            tally.add(r)
            drawOf += ((k, r))
            if (censusLines) {
              r.runs().forEach(run => if (run.skipped() == null) {
                // scalastyle:off println
                println(s"VARKA_CENSUS\t${c.lane()}\t$k\t${run.history().label}\t" +
                  s"${run.className()}\t${run.settled()}\t${run.settleMillis()}\t${c.label}")
                // scalastyle:on println
              })
            }
          }
        }
      }
      if (settings.runs(VarkaCompiledCheck.History.COLD)) {
        for ((k, c, replay) <- overrides) {
          runCompiled(c, settings.withOnly(VarkaCompiledCheck.History.COLD), replay).foreach {
            r => tally.add(r); tally.addColdOnly(); drawOf += ((k, r))
          }
        }
      }
      // The draws are the main tests' first ones; their skips are counted there.
      skippedPastTheCap.set(0)
      skippedPastTheOpCap.set(0)
      if (settings.witnessed) VarkaTierWitness.get().settle()
      tally.report(settings.witnessed).asScala.foreach(info(_))
      if (settings.witnessed) {
        val notReached = VarkaCompiledCheck.notReached(tally, tier).asScala
        info(s"${notReached.size} history(ies) not reached" +
          (if (requireTiers) "" else " (counted; -Dvarka.fuzz.requireTiers=true fails on them)"))
        notReached.foreach(why => if (requireTiers) fail(why) else info(why))
      }
    } finally {
      // In the finally, so a JVM whose test failed still gives the nightly the cases it ran; a
      // failure here is logged, never put in place of the test's own.
      try if (censusLines) {
        try {
          if (settings.witnessed) VarkaTierWitness.get().settle()
          printRunLines(drawOf.toSeq, settings.witnessed)
        } catch {
          case scala.util.control.NonFatal(e) => logWarning(s"no VARKA_COMPILED lines: $e")
        }
      } finally VarkaTierWitness.close()
    }
  }

  // VARKA-323: draws whose variants grow past the op cap and failed, before it, as shapes the
  // emitter rejected. A variant that fits is preferred, and a variant with no form that fits is
  // skipped, counted. Each test first checks that its draw still grows past the cap, so a change
  // to the grammar that moves these draws fails here rather than leaving the tests passing on
  // draws that test nothing. The first draws were of the night of 12 October 2026; VARKA-335's
  // bitwise arms moved them, and these were found again by scanning the same nights' seeds.
  test("a variant grown past the op cap with no smaller form is skipped, not failed") {
    // Every one of the untaken-arm variant's replacements puts it over the cap.
    assert(firstChoiceOver(2026101303002L, 4259, VarkaVariants.Kind.UNTAKEN_ARM))
    val (opCap, counts) = variantsOf(2026101303002L, 4259)
    assert(opCap == 1 && counts.get("untaken arm replaced skipped").contains(1), counts)
  }

  test("with no byte budget, a variant over the op cap is tried under the defaults' budget") {
    // The same draw with the budget off: the form without one rejects the variant at once, the
    // defaults' budget form is tried, declines it on size, and the variant is skipped.
    val (opCap, counts) = variantsOf(2026101303002L, 4259,
      c => c.withOptions(c.options.withMethodByteBudget(0)))
    assert(opCap == 1 && counts.get("untaken arm replaced skipped").contains(1), counts)
  }

  test("a variant grown past the op cap is rebuilt within it where it can be") {
    // An untaken-arm replacement that fits, and a stranger that fits. The stranger's draw is
    // rare: one in the first 200,000 draws of a hundred seeds, searched for when a grammar change
    // redrew the draw named before - VARKA-334's null test over a condition, then VARKA-335's
    // bitwise arms, which redrew both draws here - so it is named rather than searched for.
    assert(firstChoiceOver(2026101307006L, 32279, VarkaVariants.Kind.UNTAKEN_ARM))
    val (armSkips, arm) = variantsOf(2026101307006L, 32279)
    assert(armSkips == 0 && arm.get("untaken arm replaced compared").contains(1), arm)
    assert(firstChoiceOver(2026101300002L, 195413, VarkaVariants.Kind.BESIDE_A_STRANGER))
    val (strangerSkips, stranger) = variantsOf(2026101300002L, 195413)
    assert(strangerSkips == 0 && stranger.get("beside a stranger compared").contains(1), stranger)
  }

  // VARKA-360: a draw of the wide products' sequence, seed 20261113 iteration 232 shrunk, that
  // failed the methodByteBudget=0 matrix as a shape the emitter rejected. The grammar charges
  // each product one node and the lowering makes it as many as 22, so the draw is past
  // MAX_FUSED_NODES once lowered: the form without a budget refuses it and the defaults' budget
  // form checks it, as it checks a variant past the cap.
  test("with no byte budget, a draw whose wide products lower past the op cap is checked " +
      "under the defaults' budget") {
    val roots = Seq(
      "(int:MUL:WRAP (bit:SHL (wmul:lo:1 col:1:long wconst:4294967295:long) wconst:32:long) " +
        "(bit:XOR (wmul:lo lit:1:long lit:0:long) wconst:0:long))",
      "(if (cmp:EQ (int:MUL:WRAP (int:MUL:WRAP (int:MUL:WRAP lit:1:long col:1:long) " +
        "wconst:-4874175667742870245:long) (int:MUL:WRAP (wmul:hi col:1:long lit:1:long) " +
        "(bit:XOR col:1:long wconst:0:long))) (int:MUL:WRAP (wmul:lo col:1:long col:0:long) " +
        "lit:1:long)) col:0:long col:1:long)").map(VarkaCanonicalIr.parse).asJava
    val c = new VarkaFuzzCase(LaneType.LONG, roots, 2, Array(799819L, 606427L), 1,
      Array(Array(false), Array(false)), Array(Array(0L), Array(0L)), false,
      VarkaEmitOptions.DEFAULTS.withMethodByteBudget(0), -1, -1,
      "wide products past the op cap (seed 20261113, iteration 232, shrunk)")
    assert(VarkaLoopEmitter.fitsBudgets(roots, 2, VarkaEmitOptions.DEFAULTS))
    assert(!fitsWithoutBudget(roots, 2, c.options), "the draw no longer lowers past the op cap")
    skippedPastTheOpCap.set(0)
    assert(run(c), "the draw was skipped, not compared")
    assert(skippedPastTheOpCap.get == 0)
  }

  test("the duplicated variant of a draw whose root fills a materialized prefix compares") {
    // The nightly fuzz of 14 November 2026 (run 43575499009), seed 202611140 iteration 22330:
    // the duplicated variant puts one root in two groups, so the second group loads the prefix
    // the first materialized. A day producer guarded under that date kept its arm condition
    // emitted in the loading group, from a reach taken over the full subtree rather than the
    // body, and the column that condition read had no data segment planned. The reach is the
    // body's emitted set now (Slots.emittedBody, VARKA-616), so the pinned draw must both
    // compare and reach PREFIX_LOADED: a draw that stops splitting the prefix fails here
    // rather than passing vacuously.
    //
    // The options are the ones the night recorded, parsed over the defaults, not the matrix's
    // base: `randomOptions` draws a count only one time in five, so at this iteration the
    // groupBudget coin misses and the base's value would rule - under the matrix's
    // groupBudget=800 the draw groups differently and materializes no prefix, which is how the
    // option matrix failed this test (bin b064). The flags and choices are redrawn from the
    // case's own stream either way, so they do not depend on the base.
    val options = VarkaMatrix.parse(
      "neriSchneiderMonth=false,julianMap=false,validityOrFirst=false," +
        "validityByBitmap=false,checkIntOverflow=false,division=DOUBLE_RECIP,useAVX=0," +
        "validityByWord=true,mulHiDivide=false,narrowLanes=false,rangeSets=false," +
        "splitConditions=false,predictGrouping=false,splitDriver=false," +
        "severalKernels=false,groupBudgetUnderPrediction=true")
    val c = drawInt(22330, 202611140L, options)
    assert(runChecked(c), s"draw 22330 at seed 202611140 did not pass")
    val trace = new VarkaEmitTrace
    val reach = VarkaEmitReach.attach(trace, "duplicated variant")
    val outcome =
      try {
        val emit: VarkaVariantCheck.Emit = (roots, numInputs, numLiterals, options, className) =>
          Some(VarkaLoopEmitter.emitTraced(className, roots.asJava, numInputs, numLiterals,
            options, trace))
        VarkaVariantCheck.check(c, VarkaVariants.duplicated(c.roots, c.numInputs), emit)
      } finally {
        VarkaEmitReach.detach(trace)
      }
    assert(outcome == VarkaVariantCheck.Compared, s"the duplicated variant: $outcome")
    assert(reach.reachedBy(VarkaEmitMechanism.PREFIX_LOADED) > 0,
      s"the duplicated variant loaded no materialized prefix: " +
        reach.lines().asScala.mkString("; "))
  }

  test("the options drawn from a draw's own stream are still drawn options") {
    // Removing one would shift every later coin, as inserting one did; such an option stays in
    // the table, or `randomOptions` keeps drawing and dropping a value in its place.
    val drawn = fuzzedOptions.map(_.name).toSet
    assert(streamOptions.forall(drawn), streamOptions.filterNot(drawn))
  }

  /** `c` with the planted-bug option `name` on. */
  private def planted(c: VarkaFuzzCase, name: String): VarkaFuzzCase =
    c.withOptions(VarkaEmitOption.named(name) match {
      case flag: VarkaEmitOption.Flag => flag.`with`(c.options, true)
      case count: VarkaEmitOption.Count => count.`with`(c.options, 1)
      case other => fail(s"$name is not a planted-bug option: $other")
    })

  /**
   * The first of the first 200 draws that fails with the planted-bug option `name` on, and its
   * signature. Which draws a planted bug reaches depends on the seed, so a test that needs a
   * failing case searches for one rather than naming a draw (VARKA-302).
   */
  private def firstPlantedFailure(name: String): (VarkaFuzzCase, VarkaFailureSignature) =
    (0 until 200).iterator.map(k => planted(drawInt(k), name))
      .map(c => (c, outcomeOf(c))).collectFirst { case (c, Some(sig)) => (c, sig) }
      .getOrElse(fail(s"$name: no failing case in 200 draws (seed $seed)"))

  /** A planted-bug case's failure, shrunk: the first of the first 200 draws that fails. */
  private def shrunkPlanted(name: String): (VarkaFuzzCase, VarkaFailureSignature,
      VarkaShrinker.Shrunk) = {
    val (c, sig) = firstPlantedFailure(name)
    (c, sig, shrink(c, sig))
  }

  /** `c` shrunk, each candidate run under the label "case" so the signature compares alone. */
  private def shrink(c: VarkaFuzzCase, signature: VarkaFailureSignature): VarkaShrinker.Shrunk =
    VarkaShrinker.shrink(c, signature, (x: VarkaFuzzCase) => outcomeOf(x.withLabel("case")).toJava)

  private def nodes(c: VarkaFuzzCase): Int = c.roots.asScala.map(VarkaShrinker.size(_)).sum

  private def contains(node: VarkaVectorIR, cls: Class[_]): Boolean =
    cls.isInstance(node) || VarkaVectorIR.childrenOf(node).exists(contains(_, cls))

  test("a planted liveness bug shrinks to one small root, the option alone and one row") {
    val (c, sig, shrunk) = shrunkPlanted("misdescribeWordLiveness")
    val small = shrunk.small
    assert(small.roots.size == 1 && nodes(small) <= 5, VarkaFuzzCase.describe(small))
    assert(VarkaFuzzCase.optionDelta(small.options).contains("misdescribeWordLiveness=true"))
    assert(VarkaFuzzCase.optionDelta(small.options).size <= 3)
    assert(small.length <= 17)
    assert(sig.kind == "emitter rejection", sig)
    assert(shrunk.runs <= 600 && shrunk.millis < 60000L && !shrunk.stoppedEarly)
    assert(shrunk.stable)
    // A seed's first failing draw can already be within the bound above (three nodes at seed
    // 202610133, two at 202610181), and then there is nothing to remove; a larger one must come
    // out smaller.
    if (nodes(c) > 5) assert(nodes(small) < nodes(c))
  }

  test("a planted bug in the generated class is classified and shrunk, not left to escape") {
    val (_, sig, shrunk) = shrunkPlanted("misdescribeAdd")
    val small = shrunk.small
    assert(sig.kind == "generated class: NoSuchMethodError", sig)
    assert(small.roots.asScala.exists(contains(_, classOf[AddDays])),
      VarkaFuzzCase.describe(small))
    assert(VarkaFuzzCase.optionDelta(small.options).contains("misdescribeAdd=true"))
    assert(shrunk.runs <= 600 && shrunk.millis < 60000L && shrunk.stable)
  }

  test("a failure of the generated class fails its test with the smaller case in the message") {
    val (c, _) = firstPlantedFailure("misdescribeWordLiveness")
    val e = intercept[org.scalatest.exceptions.TestFailedException](runChecked(c))
    assert(e.getMessage.contains("shrunk to lane=int"), e.getMessage)
    assert(e.getMessage.contains("signature: emitter rejection"), e.getMessage)
  }

  test("every known failure still reproduces") {
    val replay = (e: VarkaKnownFailures.Entry) => e.lane match {
      // The entry does not say which of the int lane's three draws failed.
      case "int" => Seq(drawInt(e.iteration, e.seed), drawInt(e.iteration, e.seed, nulling = true),
        drawInt(e.iteration, e.seed, products = true)).flatMap(outcomeOf(_)).find(_ == e.signature)
      case "long" => outcomeOf(drawLong(e.iteration, e.seed))
      // A narrow draw the plan refuses for this host's width cannot be replayed here, so it
      // stands, as a composition fuzzer's entry does; any other refusal no longer reproduces it.
      case "byte" | "short" =>
        val c = drawNarrow(LaneType.valueOf(e.lane.toUpperCase(java.util.Locale.ROOT)),
          e.seed, e.iteration)
        val refusal = VarkaKernelPlan.refusalOf(c.roots, c.options)
        if (refusal.isPresent && castWidthRefusal(refusal.get)) Some(e.signature)
        else if (refusal.isPresent) None
        else outcomeOf(c)
      // A composition fuzzer's entry (VARKA-294) is replayed by its own suite.
      case _ => Some(e.signature)
    }
    val stale = VarkaKnownFailures.stale(VarkaKnownFailures.entries,
      (e: VarkaKnownFailures.Entry) => replay(e).toJava).asScala
    assert(stale.isEmpty, "these known fuzz failures no longer reproduce; delete them from " +
      s"${VarkaKnownFailures.PATH}: ${stale.mkString(", ")}")
  }

  /** The record node types of the sealed IR. */
  private def recordNodeTypes: Set[Class[_]] = VarkaLaneFuzz.recordNodeTypes().asScala.toSet

  /** Every node type reachable from `node`, by simple name, added to `seen`. */
  private def collectNodeTypes(node: AnyRef, seen: scala.collection.mutable.Set[String]): Unit =
    VarkaLaneFuzz.collectNodeTypes(node, seen.asJava)

  /**
   * Whether a node type admits 64-bit lanes, asked of the type itself: its canonical
   * constructor is called once over long leaves, and a type that decomposes epoch days refuses
   * there (`requireInt`), while a lane-generic one constructs. Read off the constructors rather
   * than written as a list, so a node type added to the IR is classified by what it does and
   * the long-lane reach test below sees it without anyone editing this file.
   */
  private def admitsLongLanes(cls: Class[_]): Boolean =
    VarkaLaneFuzz.admitsLane(cls, LaneType.LONG)

  test("next_day is generated only over a day inside the node's contract") {
    def walk(ir: VarkaVectorIR): Iterator[VarkaVectorIR] =
      Iterator(ir) ++ VarkaVectorIR.childrenOf(ir).iterator.flatMap(walk)
    val drawn = (0 until 2000).flatMap { k =>
      VarkaIrGrammar.drawShape(VarkaIrGrammar.shapeRandom(fuzzSeed, k)).roots.asScala ++
        VarkaIrGrammar.drawNullingShape(VarkaIrGrammar.shapeRandom(fuzzSeed, k)).roots.asScala ++
        VarkaIrGrammar.drawMixedShape(
          VarkaIrGrammar.shapeRandom(VarkaIrGrammar.MIXED_FUZZ_SEED, k)).roots.asScala
    }
    def outside(n: NextDay): Boolean = VarkaIrGrammar.boundsOf(n.days()).value() >
      VarkaIrGrammar.NEXT_DAY_OPERAND_BOUND
    // One column shifted by another reaches Int.MinValue, an odd value by 31, where next_day's
    // lane answers three days off: at size 5 the series builds next_day over subtrees that size.
    def shifted(ir: VarkaVectorIR): Boolean = ir match {
      case b: BitOp => b.op() == BitOpKind.SHL && b.left().isInstanceOf[ColumnRef] &&
          b.right().isInstanceOf[ColumnRef]
      case _ => false
    }
    var drawnNodes = 0
    drawn.flatMap(walk).foreach {
      case n: NextDay =>
        drawnNodes += 1
        assert(!outside(n), s"the draws: ${VarkaVectorIR.canonical(n)}")
      case _ =>
    }
    var overSubtree = 0
    var shifts = 0
    for (sized <- new VarkaIrSeries.IntSeries().upTo(5).asScala) {
      if (shifted(sized.root)) {
        shifts += 1
      }
      sized.root match {
        case n: NextDay =>
          if (VarkaVectorIR.childrenOf(n.days()).nonEmpty) {
            overSubtree += 1
          }
          assert(!outside(n) && !shifted(n.days()), s"the series: ${VarkaVectorIR.canonical(n)}")
        case _ =>
      }
    }
    assert(drawnNodes > 0 && overSubtree > 0 && shifts > 0)
  }

  test("the generator reaches every IR node type") {
    // A green fuzz run says nothing about a node type the generator cannot build: the shapes
    // that would have exercised it are simply never drawn, and the suite reports success for
    // the ones it did draw. That is not hypothetical - `TruncDateDynamic` was outside this
    // generator from VARKA-61 until this test was written, and the gap was found by reading the
    // arms rather than by anything failing.
    //
    // So the reachable set is asserted rather than assumed, against the sealed hierarchy itself
    // so a node type added to the IR fails here until the generator can build it. Generation
    // only: no bytes are emitted and nothing runs, so this is cheap enough to draw far more
    // shapes than the differential test does.
    val permitted = recordNodeTypes.map(_.getSimpleName)
    val seen = scala.collection.mutable.Set.empty[String]
    //
    // The shapes are the ones the fuzzer runs and the emitted-bytes oracle pins: draw k of the
    // shared corpus, every root of it.
    for (k <- 0 until 20000) {
      VarkaIrGrammar.drawShape(VarkaIrGrammar.shapeRandom(fuzzSeed, k)).roots.asScala
        .foreach(collectNodeTypes(_, seen))
    }
    // Deliberately out of this generator's reach: the conversions, which take or give a long
    // lane, while this grammar builds int trees only. The long-lane generator draws a narrowing
    // at a root, and the mixed-lane generator both conversions anywhere; the tests below assert
    // that.
    //
    // And the null-safe equality (VARKA-336): a draw of it moves every seeded shape after it,
    // the cost corpus the model is fitted on, the warm-up reach and `emitted_bytes.json`, and
    // the model's refit needs the owner's word. The node is covered by its own suite
    // (`VarkaEmitterNullSafeSuite`, both lanes, both bodies, three widths) and by the coverage
    // rows' composition fuzzer until a grammar production is taken with the next refit
    // (`VARKA-336.md` 6 and 11).
    // The boolean-column nodes (VARKA-331), the condition as a value (VARKA-460) and the
    // boolean output (VARKA-27) are out for the same reason: they are covered by
    // `VarkaEmitterBoolSuite` and the coverage rows, and a grammar production is a row of the
    // refit that reprices the model (VARKA-352).
    // The decimal column (VARKA-347) is out of these corpora for the same reason, and because a
    // row of lane values carries no high word for its check: its slot table is
    // `VarkaDecimalLoadSuite`'s, and its fuzz sequence is the decimal draw below, on a seed of its
    // own so that no shape here moves (VARKA-348).
    // The null leaf (VARKA-333) is drawn by the nulling draw only, on its own seed, so that no
    // shape here moves; the test of the nulling draw's reach below holds it to both lanes. The
    // grammar draws no narrow or floating lane, so their null (VARKA-578) has a draw of its own,
    // the null-lane draw below; an NTZ's null is the long lane's.
    // The decimal output (VARKA-157) has its own draw, on its own seed, so that no shape here
    // moves: the decimal-store test above runs it.
    // The floating math function and the FMA (VARKA-342) are out with the floating lanes: this
    // grammar draws no floating tree; the floating arithmetic sequences draw both, on seeds of
    // their own, and their reach test below holds them to it.
    // The canonicalisation (VARKA-337) is a floating node too: its side sequence below draws it.
    // The hash step and a canonical value's bits (VARKA-337) have no production yet;
    // `VARKA-337.md` 10 names the part that adds them, in a side sequence of their own.
    // The floating conversion (VARKA-343) and the lane crossing under it have their own draw, on
    // its own seed, so that no shape here moves: the floating cast test above runs it, and the
    // test after it asserts its reach.
    // The reinterpretation (VARKA-345) is a floating node too, built by the fdlibm ports alone;
    // `VarkaMathPortSuite` holds it and the port it serves to the reference and to StrictMath.
    // The unknownness node (VARKA-726) is the null-safe equality's case again: a production
    // moves every seeded shape after it and the cost corpus, so it is covered by the coverage
    // rows' composition and by `VarkaCoverageHarnessSuite`, and the production waits for the
    // refit.
    // The two-operand math call (VARKA-358) is drawn by no sequence: the floating arithmetic
    // sequences draw MathUnary's SQRT and the FMA alone, and the per-lane calls' productions,
    // which need the open NaN of two NaN operands in the fuzzer's compare, are left for a later
    // milestone (VARKA-358); `VarkaMathExactSuite` and the coverage rows hold the node meanwhile.
    // The integral division by a value (VARKA-30) has its own draw, on its own seed, so that no
    // shape here moves: the integral division test below runs it.
    val missing = permitted -- seen - "NarrowLane" - "WidenLane" - "NullSafeEqual" -
      "BoolColumn" - "CondConst" - "BoolCompare" - "CondIf" - "BoolNullSafeEq" - "CondValue" -
      "BoolOutput" - "DecimalColumn" - "DecimalWord" - "DecimalPair" - "NullValue" -
      "WidenDecimal" - "MathUnary" -
      "Fma" - "FloatRemainder" - "IntDivide" - "TableLookup" - "RoundToIntegral" - "RoundToScale" -
      "InterleaveDecimal" - "CanonicalFloat" -
      "HashStep" - "CanonicalBits" - "ConvertLane" - "CrossLane" - "ReinterpretLane" -
      "MathBinary" - "MathFinish" -
      "WideMul" - "WordConst" - // their own long draws (VARKA-360)
      "ScaleDown" - // the scale-down's own draw (VARKA-363)
      "PairMul" - // in the wide products' draw (VARKA-362a)
      "ClockField" - // VarkaClockFieldSuite's sweeps (VARKA-879)
      "PairRemainder" - // VarkaPairRemainderSuite's tables, drawn over 128-bit columns (VARKA-577)
      "ToLocal" - "ToInstant" - "ToInstantKept" - // the zone sequence's (VARKA-684)
      "IsNull" // the null test's own suite, a production with the next refit (VARKA-726)
    assert(missing.isEmpty,
      s"the generator never built: ${missing.toSeq.sorted.mkString(", ")} - add an arm, or " +
        "state here why the node type is deliberately out of the fuzzer's reach")
  }

  /**
   * The lane-generic node types no `LongShapes` sequence draws, the long lane's or the narrow
   * ones'. The null-safe equality is out for the reason the int corpus gives above, and so are
   * the boolean-column nodes, the condition as a value and the boolean output; the decimal
   * output for the reason given there: its draw is a sequence of its own. The null leaf is drawn
   * by the nulling draw only (see the int corpus above). It counts as lane-generic because the
   * narrow lanes admit it (VARKA-329): the probe builds it with the first lane of the enum, which
   * is the byte one.
   */
  private val outOfTheLongCorpora = Set("NullSafeEqual", "BoolColumn", "CondConst",
    "BoolCompare", "CondIf", "BoolNullSafeEq", "CondValue", "BoolOutput", "WidenDecimal",
    "NullValue", "InterleaveDecimal",
    "IntDivide", // the integral division's own draw, long operands included (VARKA-30)
    "WideMul", "WordConst", // the wide products' own draw (VARKA-360)
    "ScaleDown", // the scale-down's own draw (VARKA-363)
    "PairMul", // in the wide products' draw (VARKA-362a)
    "ToLocal", "ToInstant", "ToInstantKept", // the zone sequence's (VARKA-684)
    "ClockField", // VarkaClockFieldSuite's sweeps (VARKA-879)
    "IsNull") // VARKA-726: the null test's own suite, a production with the next refit

  test("the long-lane generator reaches every node type that admits 64-bit lanes") {
    // The same assertion for the second corpus, against the set the IR itself defines: a node
    // type is in the long lane's reach exactly when its constructor accepts long leaves. So a
    // lane-generic node added to the IR fails here until `LongShapes` builds it, and a
    // calendar node - which refuses a 64-bit child where it is built - is not asked for.
    val (laneGeneric, intOnly) = recordNodeTypes.partition(admitsLongLanes)
    // The split has to be the one the emitter's javadoc describes, or the probe is not asking
    // the constructors what it thinks it is: every calendar node refuses, and the leaves and
    // the arithmetic accept.
    assert(intOnly.map(_.getSimpleName).contains("Year"))
    assert(laneGeneric.map(_.getSimpleName).contains("ConstDivide"))
    val seen = scala.collection.mutable.Set.empty[String]
    // Over the long corpus the fuzzer runs and the oracle pins, every root of each draw. Its
    // roots come through `LongShapes.root`, so the narrowing an output root may carry is asked
    // for with the rest: it constructs over long leaves, so it counts as lane-generic.
    for (k <- 0 until 20000) {
      VarkaIrGrammar.drawLongShape(VarkaIrGrammar.shapeRandom(longFuzzSeed, k)).roots.asScala
        .foreach(collectNodeTypes(_, seen))
    }
    val missing = laneGeneric.map(_.getSimpleName) -- seen -- outOfTheLongCorpora
    assert(missing.isEmpty,
      s"the long-lane generator never built: ${missing.toSeq.sorted.mkString(", ")} - add an " +
        "arm to LongShapes, or state here why the node type is deliberately out of its reach")
  }

  test("the int-lane draw spreads its column values over their range") {
    // A draw that piles its values on one point checks little else. A signed remainder is
    // negative half the time: with a clamp to the bound it put half of every int-lane column at
    // exactly -bound, and without one half the values land below -bound. Over the first 2000
    // draws, each column is read by the role its case gives it, and checked against the
    // grammar's constants rather than against a bound chosen the way the draw chooses it, so a
    // wrong bound handed to the draw fails here too. A day column's values lie within
    // COLUMN_BOUND and reach past half of it, fifty times the month bound; the month
    // column's lie within MONTH_ARITH_MAX_MONTHS. In both, no one value holds more than 1% of
    // them and each half of the range holds over 40%. The trunc-level column is left out, since
    // it draws one of five codes on purpose.
    val monthBound = VarkaChrono.MONTH_ARITH_MAX_MONTHS.toLong
    val days = scala.collection.mutable.ArrayBuilder.make[Long]
    val months = scala.collection.mutable.ArrayBuilder.make[Long]
    for (k <- 0 until 2000) {
      val c = drawInt(k, fuzzSeed)
      for (col <- 0 until c.numInputs() if col != c.levelOrdinal()) {
        (if (col == c.smallOrdinal()) months else days) ++= c.data()(col)
      }
    }
    def spread(name: String, values: Array[Long], bound: Long): Unit = {
      val n = values.length.toDouble
      assert(values.nonEmpty, s"$name: no values drawn")
      assert(values.forall(v => -bound <= v && v <= bound), s"$name: a value outside +-$bound")
      // The most frequent value, by a scan of the sorted values.
      val sorted = values.sorted
      var (top, count, run) = (sorted(0), 1, 1)
      for (i <- 1 until sorted.length) {
        run = if (sorted(i) == sorted(i - 1)) run + 1 else 1
        if (run > count) {
          top = sorted(i)
          count = run
        }
      }
      assert(count / n <= 0.01, s"$name: $count of ${values.length} values are $top")
      val (negative, positive) = (values.count(_ < 0), values.count(_ > 0))
      assert(negative / n > 0.4 && positive / n > 0.4,
        s"$name: $negative negative and $positive positive of ${values.length}")
    }
    val dayValues = days.result()
    spread("day columns", dayValues, VarkaIrGrammar.COLUMN_BOUND)
    spread("month column", months.result(), monthBound)
    val widest = dayValues.iterator.map(math.abs).max
    assert(widest > VarkaIrGrammar.COLUMN_BOUND / 2,
      s"day columns: the widest value is $widest, drawn as if within a narrower bound")
  }

  // ---------------------------------------------------------------------------------------------
  // Wide compositions: past the ceilings the one-to-three-root draw never reaches (VARKA-238).
  // ---------------------------------------------------------------------------------------------

  private val wideIterations = sys.props.get("varka.fuzz.wide").map(_.toInt).getOrElse(10)

  /**
   * The options the wide compositions cycle through, each aimed at mechanisms that only a kernel
   * past the driver's ceiling of about 180 groups reaches: the stages, the grouping switches
   * dropped before a decline, the call-site splits and their rollback, the regroup under a small
   * budget, and the declines themselves.
   */
  private val wideVariants: Seq[(String, VarkaEmitOptions)] = {
    // The variants are the size loop's, with the plan and the prediction off (VARKA-236): under
    // both the first build is the last and no mechanism is reached. The defaults run beside
    // them, planned, so every composition is also checked as production emits it.
    val d = VarkaMatrix.base.withPlanSize(false).withPredictGrouping(false)
    Seq(
      "the defaults, planned" -> VarkaMatrix.base,
      "split driver" -> d.withSplitDriver(true),
      "whole driver" -> d.withSplitDriver(false),
      "whole driver, predicted grouping" -> d.withSplitDriver(false).withPredictGrouping(true),
      "whole driver, call sites split" ->
        d.withSplitDriver(false).withCallSiteBudget(8).withHeavyGroupOutputs(2),
      "split driver, 2000-byte budget" -> d.withSplitDriver(true).withMethodByteBudget(2000))
  }

  private var wideDeclines = 0
  private var wideChecked = 0

  /** `drawWideShape`'s draws, until they hold at least 250 value roots or there are twelve. */
  private def wideDraws(rnd: Random): Seq[Drawn] = {
    val draws = scala.collection.mutable.ArrayBuffer.empty[Drawn]
    while (draws.map(_.roots.size).sum < 250 && draws.size < 12) {
      draws += VarkaIrGrammar.drawWideShape(rnd)
    }
    draws.toSeq
  }

  /**
   * One wide composition: `drawWideShape`'s value roots, drawn until there are at least 250, over
   * the draws' shared column layout. A column keeps the narrowest domain any draw gives it - trunc
   * levels, then month counts, then days - since each is inside the next. The kernel it emits is
   * checked row by row like a drawn shape's; a decline must name a size.
   */
  private def runWide(iteration: Int, trace: VarkaEmitTrace): Unit = {
    val rnd = VarkaIrGrammar.shapeRandom(seed ^ 0x57494445L, iteration)
    val (label, options) = wideVariants(iteration % wideVariants.size)
    val draws = wideDraws(rnd)
    val roots = draws.flatMap(_.roots.asScala).distinct.toSeq
    val numInputs = draws.map(_.numInputs).max
    val numLiterals = draws.map(_.numLiterals).max
    val levels = draws.map(_.levelOrdinal).filter(_ >= 0).toSet
    val small = draws.map(_.smallOrdinal).filter(_ >= 0).toSet
    val lits = Array.fill(numLiterals)(rnd.nextInt(2 * literalBound + 1) - literalBound)
    val length = lengths(rnd.nextInt(lengths.length))
    val patternIds = Seq.fill(numInputs)(rnd.nextInt(patternNames.length))
    val patterns = patternIds.map(pattern(rnd, _, length))
    val forceMasked = length > 1 && rnd.nextInt(4) == 0
    val data = Array.tabulate(numInputs, length) { (c, _) =>
      if (levels(c)) {
        DateTimeUtils.TRUNC_TO_WEEK + rnd.nextInt(
          DateTimeUtils.TRUNC_TO_YEAR - DateTimeUtils.TRUNC_TO_WEEK + 1)
      } else {
        VarkaIrGrammar.intWithin(rnd,
          if (small(c)) VarkaChrono.MONTH_ARITH_MAX_MONTHS else intColumnBound)
      }
    }
    val context = s"wide seed=$seed iteration=$iteration ($label) roots=${roots.size} " +
      s"inputs=$numInputs length=$length patterns=${patternIds.map(patternNames).mkString(",")} " +
      s"literals=${lits.mkString(",")} forceMasked=$forceMasked"
    val className =
      s"org.apache.spark.sql.varka.execution.VarkaFusedFuzzWide${classCounter.addAndGet(1)}"
    def emitWith(o: VarkaEmitOptions, into: VarkaEmitTrace): Option[Array[Byte]] =
      try {
        Some(VarkaLoopEmitter.emitTraced(className, roots.asJava, numInputs, numLiterals, o,
          into))
      } catch {
        case d: VarkaEmitDeclined =>
          assert(d.getMessage.contains("bytes"), s"$context: a decline names no size: " +
            d.getMessage)
          None
      }
    // A variant that declines is the answer it gives, counted; the composition's answers are
    // then checked under the defaults, where the split driver serves it, on a trace of its own
    // so the retry does not count as the variant reaching a mechanism.
    val bytes = emitWith(options, trace).orElse {
      wideDeclines += 1
      emitWith(VarkaMatrix.base, new VarkaEmitTrace)
    }
    bytes.foreach { b =>
      VarkaKernelCheck.runAndCompare(context, className, b, roots, numInputs, lits,
        VarkaKernelCheck.Batch(length, patterns, data, forceMasked))
      wideChecked += 1
    }
  }

  test(s"wide compositions past the driver's ceiling match the reference evaluator, and reach " +
      s"every size mechanism (seed $seed, $wideIterations compositions)") {
    val trace = new VarkaEmitTrace
    val reach = VarkaEmitReach.attach(trace, "wide compositions")
    wideDeclines = 0
    wideChecked = 0
    (0 until wideIterations).foreach(runWide(_, trace))
    // Under the defaults nothing of this width declines: the split driver serves every one.
    assert(wideChecked === wideIterations,
      s"$wideChecked of $wideIterations compositions ran against the reference evaluator")
    // The size loop's reactions the wide variants aim at, by the emissions that reached each
    // (`VarkaEmitTrace.counters` pairs each counter with its mechanism), and the declines.
    import VarkaEmitMechanism._
    def reached: Seq[(String, Int)] = Seq(BYTE_REGROUP, CALL_SITE_SPLIT, CALL_SITE_ROLLBACK,
        STAGE_SPLIT, EXACT_GROUPING_DROPPED, PREDICTION_DROPPED)
      .map(m => m.sentence -> reach.reachedBy(m)) :+ ("a decline" -> wideDeclines)
    def missed: Seq[String] = reached.collect { case (mechanism, 0) => mechanism }
    // Every variant runs at least once only from a full cycle up. Which mechanisms a width
    // reaches is the defaults' structure, so the option matrix checks only the answers. A
    // mechanism the drawn compositions missed is drawn for: further compositions, cycling the
    // variants and each checked row by row, up to six cycles of them (VARKA-289), so the run
    // fails only where a mechanism has become unreachable, not where ten draws were unlucky.
    if (wideIterations >= wideVariants.size && VarkaMatrix.config.isEmpty) {
      val cap = wideIterations + 6 * wideVariants.size
      var k = wideIterations
      while (missed.nonEmpty && k < cap) {
        runWide(k, trace)
        k += 1
      }
      info(s"${k - wideIterations} further compositions drawn for a mechanism the first " +
        s"$wideIterations missed")
      reached.foreach { case (mechanism, n) => info(s"$mechanism: $n") }
      VarkaEmitReach.detach(trace)
      reportReach(reach)
      assert(missed.isEmpty, s"no wide composition reached, in $k: ${missed.mkString(", ")}")
    } else {
      reached.foreach { case (mechanism, n) => info(s"$mechanism: $n") }
      VarkaEmitReach.detach(trace)
      reportReach(reach)
    }
  }

  /**
   * What the size control decided for every emission of a fixed corpus, one line each, for a
   * refactor of the size loop to diff against its base (VARKA-290), like the coverage suite's
   * fusion dump: set `VARKA_SIZE_TRACE_DUMP` to a file and run this test on both sides, under
   * the defaults. After a first line naming the seeds and the options drawn from, a line
   * holds the emission's outcome - the class's SHA-256, or the decline's reason, outputs and
   * planned cut - every `VarkaEmitTrace` counter, and the plan's corrections, so a changed
   * decision shows even where it builds the same bytes. The corpus is the first 1500 drawn shapes
   * of each lane under their drawn options, and 24 wide compositions under the wide variants and
   * planned variants that reach the plan's declines, stages and corrections.
   */
  test("the size control's decisions over a fixed corpus, dumped for a refactor to diff " +
      "(opt-in: VARKA_SIZE_TRACE_DUMP=<file>; VARKA-290)") {
    val target = sys.env.get("VARKA_SIZE_TRACE_DUMP")
    assume(target.isDefined, "opt-in: set VARKA_SIZE_TRACE_DUMP to a file")
    // Under a matrix config the variants named planned may not be: the dump is of the defaults.
    assume(VarkaMatrix.config.isEmpty, "the dump runs under the defaults only")
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedSizeTraceDump"
    val sha = java.security.MessageDigest.getInstance("SHA-256")
    def line(label: String, roots: Seq[VarkaVectorIR], numInputs: Int, numLiterals: Int,
        o: VarkaEmitOptions): String = {
      val trace = new VarkaEmitTrace
      val outcome = try {
        val bytes = VarkaLoopEmitter.emitTraced(className, roots.asJava, numInputs,
          numLiterals, o, trace)
        "class " + sha.digest(bytes).map("%02x".format(_)).mkString
      } catch {
        case d: VarkaEmitDeclined =>
          s"declined ${d.getMessage} outputs=${d.outputs} cut=${d.plannedCut}"
      }
      s"$label | $outcome | builds=${trace.builds} plannedDeclines=${trace.plannedDeclines} " +
        s"plannedStages=${trace.plannedStages} ${trace.reactions.asScala.mkString(" ")} " +
        s"corrections=${trace.corrections.asScala.mkString("; ")}"
    }
    // The seeds and the options the corpus is drawn under, so two dumps of different runs
    // differ on their first line rather than on every line.
    val lines = scala.collection.mutable.ArrayBuffer(
      s"seed=$seed longSeed=$longSeed base=" +
        (if (VarkaMatrix.base.isDefault) "(defaults)" else VarkaMatrix.base.canonical()))
    for (k <- 0 until 1500; c <- Seq(drawInt(k), drawLong(k))) {
      lines += line(s"${c.lane} $k ${c.options.canonical()}", c.roots.asScala.toSeq, c.numInputs,
        c.lits.length, c.options)
    }
    val d = VarkaMatrix.base
    val planned = Seq(
      "planned, whole driver" -> d.withSplitDriver(false),
      "planned, driver misread" -> d.withMisdescribeDriverBytes(4000),
      "planned, 2000-byte budget" -> d.withMethodByteBudget(2000),
      "planned, call sites split" -> d.withCallSiteBudget(8).withHeavyGroupOutputs(2),
      "planned, no exact grouping" -> d.withExactGrouping(false),
      "planned, no prediction" -> d.withPredictGrouping(false),
      "planned, whole driver misread" ->
        d.withSplitDriver(false).withMisdescribeDriverBytes(4000))
    for (k <- 0 until 24; (label, o) <- wideVariants ++ planned) {
      val draws = wideDraws(VarkaIrGrammar.shapeRandom(seed ^ 0x57494445L, k))
      lines += line(s"wide $k ($label)", draws.flatMap(_.roots.asScala).distinct.toSeq,
        draws.map(_.numInputs).max, draws.map(_.numLiterals).max, o)
    }
    java.nio.file.Files.write(java.nio.file.Paths.get(target.get), lines.asJava)
    info(s"${lines.size} emissions to ${target.get}")
  }

  test(s"random IR trees match the reference evaluator (seed $seed, $iterations iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "int-lane draws")
    try {
      only match {
        case Some(k) => runOne(k)
        case None => (0 until iterations).foreach(runOne)
      }
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    reportReach(reach)
    reportSkipped()
  }

  test(s"random long-lane IR trees match the reference evaluator (seed $longSeed, " +
      s"$iterations iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "long-lane draws")
    try {
      only match {
        case Some(k) => runOneLong(k)
        case None => (0 until iterations).foreach(runOneLong)
      }
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    reportReach(reach)
    reportSkipped()
  }

  test(s"random IR trees of both lanes match the reference evaluator (seed $mixedSeed, " +
      s"$iterations iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "mixed-lane draws")
    try {
      only match {
        case Some(k) => runOneMixed(k)
        case None => (0 until iterations).foreach(runOneMixed)
      }
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    reportReach(reach)
    reportSkipped()
  }

  // The mixed draw's side sequence with a calendar node over a TIMESTAMP_NTZ's guarded day
  // (VARKA-579): the guard over a narrowed long that only the compiler builds otherwise.
  private val ntzDaySeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.NTZ_DAY_FUZZ_SEED)
  private val ntzDayIterations =
    sys.props.get("varka.fuzz.ntzDayIterations").map(_.toInt).getOrElse(300)

  test(s"random NTZ-day trees of both lanes match the reference evaluator (seed $ntzDaySeed, " +
      s"$ntzDayIterations iterations)") {
    val ks = only.map(Seq(_)).getOrElse(0 until ntzDayIterations)
    ks.foreach(runOneMixed(_, ntzDaySeed, "ntzDay", VarkaIrGrammar.drawMixedNtzDayShape(_),
      skipPastTheCap = true))
    // The calendar chain is deep, so some trees pass the cap: a few in a thousand, not most.
    val skipped = skippedPastTheOpCap.getAndSet(0)
    info(s"$skipped of ${ks.size} shape(s) over the chain cap, skipped")
    assert(skipped <= 2 + ks.size / 50, s"$skipped of ${ks.size} shapes over the chain cap")
    reportSkipped()
  }

  /** The year, week or last-day nodes of `n`'s subtree that sit over a guarded narrowing. */
  private def ntzCalendars(n: VarkaVectorIR): Seq[String] = {
    def guarded(day: VarkaVectorIR): Boolean = day match {
      case g: GuardedRange => g.child().isInstanceOf[NarrowLane]
      case _ => false
    }
    val here = n match {
      case y: Year if guarded(y.days()) => Seq("Year")
      case w: WeekOfYear => w.days() match {
        case t: ThursdayOf if guarded(t.days()) => Seq("WeekOfYear")
        case _ => Nil
      }
      case l: LastDay if guarded(l.days()) => Seq("LastDay")
      case _ => Nil
    }
    here ++ VarkaVectorIR.childrenOf(n).toSeq.flatMap(ntzCalendars)
  }

  test("the NTZ-day draw reaches a year, a week and a last-day node over a guarded narrowing, " +
      "and the committed mixed draw reaches none") {
    val perDay = DateTimeConstants.MICROS_PER_DAY
    val seen = scala.collection.mutable.Set.empty[String]
    for (k <- 0 until 2000) {
      val drawn = VarkaIrGrammar.drawMixedNtzDayShape(
        VarkaIrGrammar.shapeRandom(VarkaIrGrammar.NTZ_DAY_FUZZ_SEED, k))
      seen ++= drawn.roots.asScala.flatMap(ntzCalendars)
      // A pinned whole number of days is the offset that puts the day near an end.
      drawn.pinnedLongs.asScala.map(_.longValue).filter(v => v != 0 && v % perDay == 0)
        .foreach { v =>
          if (v / perDay - VarkaRangeAnalysis.NTZ_MIN_DAYS <= 2000) seen += "low end"
          if (VarkaChrono.NARROW_MAX_DAYS - v / perDay <= 2000) seen += "high end"
        }
    }
    val wanted = Set("Year", "WeekOfYear", "LastDay", "low end", "high end")
    assert((wanted -- seen).isEmpty, s"never drawn: ${(wanted -- seen).toSeq.sorted}")
    val committed = (0 until 20000).flatMap(k =>
      VarkaIrGrammar.drawMixedShape(
        VarkaIrGrammar.shapeRandom(VarkaIrGrammar.MIXED_FUZZ_SEED, k))
        .roots.asScala.flatMap(ntzCalendars))
    assert(committed.isEmpty, s"the committed mixed draw reaches ${committed.distinct}")
  }

  test("the NTZ-day draw's day is the compiler's") {
    val t = AttributeReference("t", TimestampNTZType)()
    val compiled = VarkaExpressionCompiler.compile(
      Seq[NamedExpression](Alias(CatalystYear(Cast(t, DateType)), "y")()), Seq(t)).get
    val compiledDay = compiled.outputs.get(0).asInstanceOf[Year].days()
    val pinned = scala.collection.mutable.ArrayBuffer.empty[Long]
    val drawnDay = VarkaIrGrammar.ntzGuard(new NarrowLane(VarkaIrGrammar.floorDivByDay(
      new ColumnRef(0, LaneType.LONG), { v =>
        pinned += v
        new LiteralSlot(pinned.length - 1, LaneType.LONG)
      }), LaneType.INT))
    // The two number their slots differently, so each slot is renumbered by its value.
    val values = scala.collection.mutable.ArrayBuffer.empty[Long]
    def byValue(n: VarkaVectorIR, table: Int => Long): VarkaVectorIR = n match {
      case l: LiteralSlot =>
        val v = table(l.index())
        if (!values.contains(v)) values += v
        new LiteralSlot(values.indexOf(v), l.lane())
      case _ =>
        val children = VarkaVectorIR.childrenOf(n)
        if (children.isEmpty) n
        else VarkaVectorIR.withChildren(n, children.map(byValue(_, table)).toSeq: _*)
    }
    assert(byValue(drawnDay, pinned(_)) ===
      byValue(compiledDay, compiled.longLiterals.get(_).longValue))
  }

  // The narrow sequences (VARKA-352 2.2): `fuzz_byte` and `fuzz_short`, trees whose every value
  // is a TINYINT or a SMALLINT, each a sequence of its own seed that the bytes oracle pins.
  private val byteSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.BYTE_FUZZ_SEED)
  private val shortSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.SHORT_FUZZ_SEED)

  /**
   * The edge share of a narrow draw's cells: one in four, the mix `VARKA-352.md` 2.1 gives a
   * value source, unless `-Dvarka.fuzz.edges` sets it, 0 for none. The narrow sequences are new,
   * so their cells need not be the uniform draws a committed corpus keeps.
   */
  private val narrowEdgeOneIn = sys.props.get("varka.fuzz.edges").map(_.toInt).getOrElse(4)
  private val narrowIterations =
    sys.props.get("varka.fuzz.narrowIterations").map(_.toInt).getOrElse(300)

  /**
   * Case `iteration` of the narrow sequence of `lane`: the shape from `drawNarrowLaneShape`,
   * and the case around it as the long lane's draw makes it (`VarkaLaneFuzz.drawCase`), every
   * cell from the type's value source within its column's bound.
   */
  private def drawNarrow(lane: LaneType, drawSeed: Long, iteration: Int): VarkaFuzzCase = {
    val rnd = VarkaIrGrammar.shapeRandom(drawSeed, iteration)
    val drawn = VarkaIrGrammar.drawNarrowLaneShape(rnd, lane)
    VarkaLaneFuzz.drawCase(drawSeed, iteration, rnd, drawn,
      VarkaLaneFuzz.LaneSource.narrow(lane, narrowEdgeOneIn), valueStream(drawSeed, iteration),
      r => randomOptions(r, VarkaMatrix.base, drawSeed, iteration))
  }

  /**
   * One narrow draw, compared with the reference through the narrow harness, its columns stored
   * at the lane's width, and shrunk on failure as the int corpus is. A kernel the plan refuses
   * for the drawn width (a lane count the options do not bake) is counted and skipped; any other
   * refusal fails.
   */
  private def runOneNarrow(lane: LaneType, drawSeed: Long, iteration: Int,
      arms: VarkaLaneFuzz.ArmTally): Unit = {
    val c = drawNarrow(lane, drawSeed, iteration)
    val nativeArm = c.options.narrowLanes()
    arms.drawn(nativeArm)
    val refusal = VarkaKernelPlan.refusalOf(c.roots, c.options)
    if (refusal.isPresent) {
      assert(castWidthRefusal(refusal.get),
        s"${c.label}: refused for a reason other than its width: ${refusal.get}")
    } else if (runChecked(c)) {
      arms.answered(nativeArm)
    }
  }

  /**
   * The narrow sequence of `lane` over `narrowIterations` draws, both `narrowLanes` arms answered.
   * The arm is the options draw's coin, so at the default count each arm takes about half the
   * draws; an arm of fewer than 20 is not asked for, as the cast test asks only of a class of 20
   * or more, and at the lane counts the matrix's base bakes none every draw is refused, by
   * design, and the arms are not asked for at all.
   */
  private def runNarrowSequence(lane: LaneType, drawSeed: Long): Unit = {
    val arms = new VarkaLaneFuzz.ArmTally
    val name = lane.toString.toLowerCase(java.util.Locale.ROOT)
    val reach = VarkaEmitReach.attach(randomTrace, s"$name draws")
    try {
      only.map(Seq(_)).getOrElse(0 until narrowIterations)
        .foreach(runOneNarrow(lane, drawSeed, _, arms))
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    logInfo(s"$lane draws answered per arm: ${arms.summary}")
    if (only.isEmpty && Lane.emitLanes(VarkaMatrix.base, Lane.INT) >= 4) {
      val unanswered = arms.unanswered(20).asScala
      assert(unanswered.isEmpty, s"no $lane draw answered with narrowLanes=" +
        s"${unanswered.mkString(" or ")}: ${arms.summary}")
    }
    reportReach(reach)
    reportSkipped()
  }

  test(s"random TINYINT IR trees match the reference evaluator at both narrow arms " +
      s"(seed $byteSeed, $narrowIterations iterations)") {
    runNarrowSequence(LaneType.BYTE, byteSeed)
  }

  test(s"random SMALLINT IR trees match the reference evaluator at both narrow arms " +
      s"(seed $shortSeed, $narrowIterations iterations)") {
    runNarrowSequence(LaneType.SHORT, shortSeed)
  }

  test("the narrow sequences hold narrow values alone and reach every node the narrow lane " +
      "admits") {
    // Over the committed seeds, as the other reach tests: every value of a draw is on its lane,
    // and the nodes it builds are those whose constructor accepts the lane's leaves
    // (`VarkaLaneFuzz.admitsLane`), less the long corpora's exclusions and those the compiler
    // never builds at a narrow lane (`LongShapes`): the constant division and the range guard;
    // and the narrowing, which the probe builds from SHORT to BYTE, a conversion out of the
    // lane that a tree of one lane does not hold (the cast sequence's). The popcount, which the
    // compiler builds over the widened value, is drawn all the same, the IR accepting a narrow
    // child and the emitter counting it at the lane's width (row 580 of `m8/PLAN.md`).
    val notAtANarrowLane = Set("ConstDivide", "GuardedRange", "NarrowLane")
    for ((lane, drawSeed) <- Seq(LaneType.BYTE -> VarkaIrGrammar.BYTE_FUZZ_SEED,
        LaneType.SHORT -> VarkaIrGrammar.SHORT_FUZZ_SEED)) {
      val wanted = recordNodeTypes.filter(VarkaLaneFuzz.admitsLane(_, lane))
        .map(_.getSimpleName) -- outOfTheLongCorpora -- notAtANarrowLane
      val reach = VarkaLaneFuzz.narrowReach(lane, drawSeed, 2000)
      assert(reach.foreignRoots.isEmpty, s"$lane draws hold another lane: ${reach.foreignRoots}")
      val missing = wanted -- reach.nodeTypes.asScala
      assert(missing.isEmpty, s"the $lane sequence never built: ${missing.toSeq.sorted}")
      // Each operation in each mode, and a checked mode over a subtree that reads a column,
      // which the half-range columns (`VarkaIrGrammar.narrowColumnBound`) make room for.
      val wantedForms = (for (op <- Seq("ADD", "SUB", "MUL"); m <- Seq("WRAP", "FAIL", "NULL"))
        yield s"$op $m") ++ Seq("negate WRAP", "negate FAIL", "abs WRAP", "abs FAIL",
        "FAIL over a column", "NULL over a column")
      val unseen = wantedForms.toSet -- reach.forms.asScala
      assert(unseen.isEmpty, s"the $lane sequence never drew: ${unseen.toSeq.sorted}")
    }
  }

  // The floating sequences (VARKA-341 3.4): `fuzz_float` and `fuzz_double`, trees whose every
  // value is at a floating lane, each a sequence of its own seed that the bytes oracle pins.
  private val floatSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.FLOAT_FUZZ_SEED)
  private val doubleSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.DOUBLE_FUZZ_SEED)
  private val floatingIterations =
    sys.props.get("varka.fuzz.floatingIterations").map(_.toInt).getOrElse(300)

  /**
   * One draw of the floating sequence of `lane`, compared with the reference through the int
   * harness at FLOAT and the long one at DOUBLE, its rows and literals the values' raw bits,
   * and shrunk on failure as the int corpus is. The cells and literals are the type's value
   * source's, an edge one time in four as in the narrow sequences, so NaNs of several payloads
   * and both zeros meet every comparison. A tree of one floating lane needs no conversion, so
   * the plan refuses none; the host's refusal of a two-lane condition (row 503) is the
   * session's, not the plan's, and the harness runs such a kernel as emitted.
   */
  private def runOneFloating(lane: LaneType, drawSeed: Long, iteration: Int,
      draw: (Random, LaneType) => VarkaIrGrammar.DrawnLong =
        VarkaIrGrammar.drawFloatingLaneShape): Boolean = {
    val rnd = VarkaIrGrammar.shapeRandom(drawSeed, iteration)
    val drawn = draw(rnd, lane)
    runChecked(VarkaLaneFuzz.drawCase(drawSeed, iteration, rnd, drawn,
      VarkaLaneFuzz.LaneSource.floating(lane, narrowEdgeOneIn), valueStream(drawSeed, iteration),
      r => randomOptions(r, VarkaMatrix.base, drawSeed, iteration)))
  }

  private def runFloatingSequence(lane: LaneType, drawSeed: Long,
      draw: (Random, LaneType) => VarkaIrGrammar.DrawnLong =
        VarkaIrGrammar.drawFloatingLaneShape, label: String = ""): Unit = {
    val name = label + lane.toString.toLowerCase(java.util.Locale.ROOT)
    val reach = VarkaEmitReach.attach(randomTrace, s"$name draws")
    val answered = try {
      only.map(Seq(_)).getOrElse(0 until floatingIterations)
        .count(runOneFloating(lane, drawSeed, _, draw))
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    logInfo(s"$name draws answered: $answered of $floatingIterations")
    if (only.isEmpty && Lane.emitLanes(VarkaMatrix.base, Lane.of(lane)) >= 4) {
      assert(answered > floatingIterations / 2, s"only $answered $name draws were answered")
    }
    reportReach(reach)
    reportSkipped()
  }

  test(s"random FLOAT IR trees match the reference evaluator " +
      s"(seed $floatSeed, $floatingIterations iterations)") {
    runFloatingSequence(LaneType.FLOAT, floatSeed)
  }

  test(s"random DOUBLE IR trees match the reference evaluator " +
      s"(seed $doubleSeed, $floatingIterations iterations)") {
    runFloatingSequence(LaneType.DOUBLE, doubleSeed)
  }

  // The floating arithmetic sequences (VARKA-342 3.10): the floating trees with row 342's nodes
  // among them, each on a seed of its own so that the two sequences above do not move.
  private val floatArithSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.FLOAT_ARITH_FUZZ_SEED)
  private val doubleArithSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.DOUBLE_ARITH_FUZZ_SEED)

  test(s"random FLOAT arithmetic IR trees match the reference evaluator " +
      s"(seed $floatArithSeed, $floatingIterations iterations)") {
    runFloatingSequence(LaneType.FLOAT, floatArithSeed,
      VarkaIrGrammar.drawFloatingArithShape, "arithmetic ")
  }

  test(s"random DOUBLE arithmetic IR trees match the reference evaluator " +
      s"(seed $doubleArithSeed, $floatingIterations iterations)") {
    runFloatingSequence(LaneType.DOUBLE, doubleArithSeed,
      VarkaIrGrammar.drawFloatingArithShape, "arithmetic ")
  }

  test("the floating arithmetic sequences hold floating values alone and draw every form of " +
      "row 342 they own") {
    for ((lane, drawSeed) <- Seq(LaneType.FLOAT -> VarkaIrGrammar.FLOAT_ARITH_FUZZ_SEED,
        LaneType.DOUBLE -> VarkaIrGrammar.DOUBLE_ARITH_FUZZ_SEED)) {
      val forms = scala.collection.mutable.Set[String]()
      def collect(n: VarkaVectorIR): Unit = {
        n match {
          case a: IntArith => forms += s"${a.op} ${a.mode}"
          case x: IntNeg => forms += (if (x.abs) "abs" else "negate")
          case m: MathUnary => forms += m.fn.toString
          case _: Fma => forms += "fma"
          case _ =>
        }
        VarkaVectorIR.childrenOf(n).foreach(collect)
      }
      for (k <- 0 until 2000) {
        val drawn = VarkaIrGrammar.drawFloatingArithShape(
          VarkaIrGrammar.shapeRandom(drawSeed, k), lane)
        for (root <- drawn.roots.asScala) {
          assert(VarkaVectorIR.lanesIn(root).asScala === Set(lane),
            s"$lane draw $k holds another lane: ${VarkaVectorIR.canonical(root)}")
          collect(root)
        }
      }
      val wanted = Set("ADD WRAP", "SUB WRAP", "MUL WRAP", "DIV WRAP", "DIV NULL", "negate",
        "abs", "SQRT", "fma")
      assert((wanted -- forms).isEmpty,
        s"the $lane arithmetic sequence never drew: ${(wanted -- forms).toSeq.sorted}")
    }
  }

  test("the floating sequences hold floating values alone and draw every form they own") {
    // Over the committed seeds: every value of a draw is on its lane, and the draws build each
    // node type and each comparison the grammar holds, the IEEE ones among them.
    val wanted = Set("ColumnRef", "LiteralSlot", "Greatest", "Least", "IfElse", "Compare",
      "NullSafeEqual", "IsNotNull", "And", "Or", "Not")
    for ((lane, drawSeed) <- Seq(LaneType.FLOAT -> VarkaIrGrammar.FLOAT_FUZZ_SEED,
        LaneType.DOUBLE -> VarkaIrGrammar.DOUBLE_FUZZ_SEED)) {
      val nodeTypes = scala.collection.mutable.Set[String]()
      val ops = scala.collection.mutable.Set[CompareOp]()
      def collectOps(n: VarkaVectorIR): Unit = {
        n match {
          case c: Compare => ops += c.op
          case _ =>
        }
        VarkaVectorIR.childrenOf(n).foreach(collectOps)
      }
      for (k <- 0 until 2000) {
        val drawn = VarkaIrGrammar.drawFloatingLaneShape(VarkaIrGrammar.shapeRandom(drawSeed, k),
          lane)
        for (root <- drawn.roots.asScala) {
          assert(VarkaVectorIR.lanesIn(root).asScala === Set(lane),
            s"$lane draw $k holds another lane: ${VarkaVectorIR.canonical(root)}")
          val seen = new java.util.HashSet[String]()
          VarkaLaneFuzz.collectNodeTypes(root, seen)
          nodeTypes ++= seen.asScala
          collectOps(root)
        }
      }
      assert((wanted -- nodeTypes).isEmpty, s"the $lane sequence never built: " +
        s"${(wanted -- nodeTypes).toSeq.sorted}")
      val unseen = VarkaIrGrammar.FloatingShapes.OPS.asScala.toSet -- ops
      assert(unseen.isEmpty, s"the $lane sequence never compared with: ${unseen.toSeq}")
    }
  }

  // The canonicalisation's side sequence (VARKA-337 2.6): the floating sequences' trees with
  // `CanonicalFloat` among their values, at both lanes from one seed, unpinned until row 352's
  // refit folds it in.
  private val canonicalSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.CANONICAL_FUZZ_SEED)

  for (lane <- Seq(LaneType.FLOAT, LaneType.DOUBLE)) {
    test(s"random $lane IR trees with canonicalisations match the reference evaluator " +
        s"(seed $canonicalSeed, $floatingIterations iterations)") {
      runFloatingSequence(lane, canonicalSeed, VarkaIrGrammar.drawCanonicalShape, "canonical ")
    }
  }

  test("the canonicalisation's side sequence draws it at both lanes, and " +
      "the pinned floating sequences never draw it") {
    def nodeTypes(drawSeed: Long, lane: LaneType,
        draw: (Random, LaneType) => VarkaIrGrammar.DrawnLong): Set[String] = {
      val seen = new java.util.HashSet[String]()
      for (k <- 0 until 2000; root <- draw(VarkaIrGrammar.shapeRandom(drawSeed, k), lane)
          .roots.asScala) {
        assert(VarkaVectorIR.lanesIn(root).asScala === Set(lane),
          s"$lane draw $k holds another lane: ${VarkaVectorIR.canonical(root)}")
        VarkaLaneFuzz.collectNodeTypes(root, seen)
      }
      seen.asScala.toSet
    }
    for ((lane, pinnedSeed) <- Seq(LaneType.FLOAT -> VarkaIrGrammar.FLOAT_FUZZ_SEED,
        LaneType.DOUBLE -> VarkaIrGrammar.DOUBLE_FUZZ_SEED)) {
      val side = nodeTypes(VarkaIrGrammar.CANONICAL_FUZZ_SEED, lane,
        VarkaIrGrammar.drawCanonicalShape)
      assert(side.contains("CanonicalFloat"), s"the $lane side sequence never canonicalised")
      assert(!nodeTypes(pinnedSeed, lane, VarkaIrGrammar.drawFloatingLaneShape)
        .contains("CanonicalFloat"), s"the pinned $lane sequence drew a canonicalisation")
    }
  }

  // The integral casts (VARKA-332, `VARKA-332.md` 3.7): the five compositions over a column of
  // each integral type and a BOOLEAN one, each guard mode, a sequence of its own seed.
  private val castSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.CAST_FUZZ_SEED)

  /**
   * One cast draw: its one root over the five columns, a length, null patterns, masking and
   * options as the other corpora draw them, and the columns' values at their lanes' ends a quarter
   * of the time. A kernel the plan refuses at the drawn width (a byte column at two long lanes)
   * is counted and skipped; a failing range guard may decline the batch, which the reference has
   * no value for, so such a draw allows it. Not shrunk on failure, as the mixed corpus is not.
   */
  private def runOneCast(iteration: Int, seed: Long = castSeed, name: String = "cast",
      draw: Random => VarkaVectorIR = VarkaIrGrammar.drawCastShape,
      categoryOf: VarkaVectorIR => String = castCategory): Unit = {
    val rnd = VarkaIrGrammar.shapeRandom(seed, iteration)
    val root = draw(rnd)
    val roots = java.util.List.of(root)
    val numInputs = VarkaIrGrammar.CAST_BOOL_COLUMN + 1
    val length = lengths(rnd.nextInt(lengths.length))
    val patternIds = Seq.fill(numInputs)(rnd.nextInt(patternNames.length))
    val patterns = patternIds.map(pattern(rnd, _, length))
    val forceMasked = length > 1 && rnd.nextInt(4) == 0
    val options = randomOptions(rnd, VarkaMatrix.base, seed, iteration)
    val data = Array.tabulate(numInputs, length)((c, _) => VarkaIrGrammar.castValue(rnd, c))
    val nulls = Array.tabulate(numInputs, length)((c, i) => patterns(c)(i))
    val label = s"lane=$name seed=$seed iteration=$iteration " +
      s"root=${VarkaVectorIR.canonical(root)} " +
      s"options=${if (options.isDefault) "(defaults)" else options.canonical()} " +
      s"length=$length patterns=${patternIds.map(patternNames).mkString(",")} " +
      s"forceMasked=$forceMasked"
    val category = categoryOf(root)
    val refusal = VarkaKernelPlan.refusalOf(roots, options)
    if (refusal.isPresent) {
      castDrawn(category) = castDrawn.getOrElse(category, 0) + 1
      // A cast draw is refused only for its width: a narrow column the width has no species for,
      // or a lane count the options do not bake. A bigint narrowed at its store loads nothing
      // narrow and is served at every width, so it is never refused.
      assert(castWidthRefusal(refusal.get) && category != CastBigintStore,
        s"$label: a $category draw refused for a reason other than its width: ${refusal.get}")
      return
    }
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedFuzzCast" +
      classCounter.addAndGet(1)
    def failing(n: VarkaVectorIR): Boolean = (n match {
      case g: GuardedRange => g.mode() == Overflow.FAIL
      case _ => false
    }) || VarkaVectorIR.childrenOf(n).exists(failing)
    // A draw the emitter drops past a size cap (`emitOrSkip`) never reached a kernel and is not
    // counted: the classes count what the plan decided.
    emitOrSkip(label, options)(o => VarkaLoopEmitter.emitTraced(
        className, roots, numInputs, 1, o, randomTrace)).foreach { bytes =>
      castDrawn(category) = castDrawn.getOrElse(category, 0) + 1
      val batch = new VarkaKernelChecks.LongBatch(length, nulls, data, forceMasked)
      try runCast(label, className, bytes, roots, numInputs, batch, options, failing(root)) catch {
        case e: VirtualMachineError => throw e
        case t: Throwable => fail(s"$label: ${Option(t.getMessage).getOrElse(t.toString)}", t)
      }
      castFused(category) = castFused.getOrElse(category, 0) + 1
    }
  }

  private val CastBigintStore = "bigint narrowed at its store"

  /**
   * The shape class of a cast draw, which the run bounds per class: the narrow load at the long
   * width, a bigint's L2I store, a narrowing read by another node, and the rest.
   */
  private def castCategory(root: VarkaVectorIR): String = {
    def source(n: VarkaVectorIR): VarkaVectorIR = n match {
      case g: GuardedRange => source(g.child())
      case other => other
    }
    def readsNarrowing(n: VarkaVectorIR): Boolean =
      n.isInstanceOf[NarrowLane] || VarkaVectorIR.childrenOf(n).exists(readsNarrowing(_))
    root match {
      case w: WidenLane => w.child() match {
        case _: NarrowLane => "narrowing read by another node"
        case c: ColumnRef if c.lane().isNarrow && w.target() == LaneType.LONG =>
          "narrow column loaded at the long width"
        case _ => "widening"
      }
      case n: NarrowLane =>
        if (source(n.child()).laneType() == LaneType.LONG) CastBigintStore
        else "narrowing at its store"
      case _: CondValue => "select"
      case c: Cond => if (readsNarrowing(c)) "narrowing read by another node" else "test"
      case other => fail(s"not a cast draw: $other")
    }
  }

  /** Whether {@code reason} is a refusal for the drawn width alone (VarkaKernelPlan). */
  private def castWidthRefusal(reason: String): Boolean =
    reason.contains("has no load at") || reason.contains("has no widening load at") ||
      reason.contains("needs a baked")

  /**
   * One compiled cast draw through the harness of its drive lane: the long one for a 64-bit
   * drive, a DOUBLE's bits included (the null-lane draw's), and the narrow one otherwise.
   */
  private def runCast(label: String, className: String, bytes: Array[Byte],
      roots: java.util.List[VarkaVectorIR], numInputs: Int, batch: VarkaKernelChecks.LongBatch,
      options: VarkaEmitOptions, declineAllowed: Boolean): Unit = {
    if (VarkaKernelPlan.driveOf(roots, options).get().bits() == java.lang.Long.SIZE) {
      VarkaKernelChecks.runAndCompareMixed(label, className, bytes, roots, numInputs,
        Array(0), Array(0L), batch, declineAllowed, null)
    } else {
      VarkaKernelChecks.runAndCompareNarrow(label, className, bytes, roots, numInputs,
        Array(0), new VarkaKernelChecks.Batch(batch.length(), batch.nulls(),
          batch.data().map(_.map(_.toInt)), batch.forceMasked()), declineAllowed, null)
    }
  }

  /**
   * The cast draws per {@link #castCategory} that reached the plan - refused by it, or emitted -
   * and those that fused and answered.
   */
  private val castDrawn = scala.collection.mutable.Map.empty[String, Int]
  private val castFused = scala.collection.mutable.Map.empty[String, Int]

  /**
   * The long lanes the arm bakes - the JVM's, or the matrix configuration's override, or 0 where
   * it bakes none - at four or more of which a class of 20 or more draws must fuse once. The
   * bound that holds at every seed is per draw (`runOneCast`): no draw is refused but for its
   * width, and a bigint narrowed at its store never is. At two long lanes a byte column has no
   * load at all, so whole classes may be refused at every draw there, by design.
   */
  private val castArmLongLanes = Lane.emitLanes(VarkaMatrix.base, Lane.LONG)

  test(s"random integral casts match the reference evaluator (seed $castSeed, " +
      s"$iterations iterations)") {
    castDrawn.clear()
    castFused.clear()
    val reach = VarkaEmitReach.attach(randomTrace, "cast draws")
    try {
      only match {
        case Some(k) => runOneCast(k)
        case None => (0 until iterations).foreach(k => runOneCast(k))
      }
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    val counts = castDrawn.keys.toSeq.sorted.map { c =>
      s"$c ${castFused.getOrElse(c, 0)}/${castDrawn(c)}"
    }
    logInfo(s"cast draws fused per class: ${counts.mkString(", ")}")
    if (only.isEmpty && castArmLongLanes >= 4) {
      for ((c, drawn) <- castDrawn if drawn >= 20) {
        assert(castFused.getOrElse(c, 0) >= 1,
          s"none of $drawn $c draws fused; counts: ${counts.mkString(", ")}")
      }
    }
    reportReach(reach)
    reportSkipped()
  }

  test("the cast draw reaches each composition and each guard mode, at every lane") {
    val seen = scala.collection.mutable.Set.empty[String]
    for (k <- 0 until 2000) {
      val root = VarkaIrGrammar.drawCastShape(
        VarkaIrGrammar.shapeRandom(VarkaIrGrammar.CAST_FUZZ_SEED, k))
      (root, castCategory(root)) match {
        case (w: WidenLane, "narrowing read by another node") =>
          seen += s"narrowing read by a widening to ${w.target()}"
        case (w: WidenLane, _) => seen += s"widen to ${w.target()}"
        case (n: NarrowLane, _) => n.child() match {
          case g: GuardedRange => seen += s"narrow to ${n.target()} ${g.mode()}"
          case _ => seen += s"narrow to ${n.target()} WRAP"
        }
        case (c: CondValue, _) => seen += s"select at ${c.lane()}"
        case (t: Cond, "narrowing read by another node") =>
          seen += s"narrowing read by ${t.getClass.getSimpleName} at ${t.laneType()}"
        case (t: Cond, _) => seen += s"test at ${t.laneType()}"
        case (other, _) => fail(s"not a cast: $other")
      }
    }
    val wanted = Seq("SHORT", "INT", "LONG").map(t => s"widen to $t") ++
      (for (t <- Seq("BYTE", "SHORT", "INT"); m <- Seq("WRAP", "FAIL", "NULL"))
        yield s"narrow to $t $m") ++
      Seq("BYTE", "SHORT", "INT", "LONG").flatMap(l => Seq(s"select at $l", s"test at $l")) ++
      Seq("SHORT", "INT", "LONG").map(t => s"narrowing read by a widening to $t") ++
      (for (n <- Seq("Compare", "NullSafeEqual", "Not", "And", "Or"); l <- Seq("BYTE", "SHORT"))
        yield s"narrowing read by $n at $l")
    assert((wanted.toSet -- seen).isEmpty, s"never drawn: ${(wanted.toSet -- seen).toSeq.sorted}")
  }

  // The integral division by a value (VARKA-30), which no other draw reaches.
  private val intDivideSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.INT_DIVIDE_FUZZ_SEED)

  /** The integral divisions of a tree, each node once a path to it. */
  private def intDivisions(n: VarkaVectorIR): Seq[IntDivide] =
    (n match {
      case d: IntDivide => Seq(d)
      case _ => Nil
    }) ++ VarkaVectorIR.childrenOf(n).flatMap(intDivisions(_))

  /** The lane of an integral division shape's narrow columns, or the int lane where it has none. */
  private def intDivideNarrow(roots: java.util.List[VarkaVectorIR]): LaneType =
    roots.asScala.flatMap(VarkaVectorIR.lanesIn(_).asScala).find(_.isNarrow)
      .getOrElse(LaneType.INT)

  /**
   * One integral division draw: None where the plan refused it for its width, and otherwise
   * whether the kernel answered the drawn batch rather than declining it. A shape with a `FAIL`
   * division gets a batch with zero divisors one time in four, since one zero declines the whole
   * batch, and each body's status is then held to the guards' verdict on what that body reads.
   * Every other batch must be answered by both bodies.
   */
  private def runOneIntDivide(iteration: Int): Option[Boolean] = {
    val rnd = VarkaIrGrammar.shapeRandom(intDivideSeed, iteration)
    val roots = VarkaIrGrammar.drawIntDivideShape(rnd)
    val numInputs = VarkaIrGrammar.INT_DIVIDE_COLUMNS
    val length = lengths(rnd.nextInt(lengths.length))
    val patternIds = Seq.fill(numInputs)(rnd.nextInt(patternNames.length))
    val patterns = patternIds.map(pattern(rnd, _, length))
    val forceMasked = length > 1 && rnd.nextInt(4) == 0
    val options = randomOptions(rnd, VarkaMatrix.base, intDivideSeed, iteration)
    val narrow = intDivideNarrow(roots)
    val fails = roots.asScala.flatMap(intDivisions(_)).exists(_.mode() == Overflow.FAIL)
    val zeros = !fails || rnd.nextInt(4) == 0
    def divisor(lane: LaneType, zero: Boolean): Int = {
      val v = VarkaIrGrammar.intDivideValue(rnd, lane)
      if (v == 0 && !zero) -1 else v
    }
    val lits = Array(divisor(LaneType.INT, false), divisor(LaneType.INT, zeros))
    val data = Array.tabulate(numInputs, length) { (c, _) =>
      val lane = if (c < 2) LaneType.INT else narrow
      if (c % 2 == 0) VarkaIrGrammar.intDivideValue(rnd, lane) else divisor(lane, zeros)
    }
    val nulls = Array.tabulate(numInputs, length)((c, i) => patterns(c)(i))
    val label = s"lane=int-divide seed=$intDivideSeed iteration=$iteration " +
      s"roots=${roots.asScala.map(VarkaVectorIR.canonical).mkString("[", ", ", "]")} " +
      s"options=${if (options.isDefault) "(defaults)" else options.canonical()} " +
      s"length=$length patterns=${patternIds.map(patternNames).mkString(",")} " +
      s"literals=${lits.mkString(",")} zeros=$zeros forceMasked=$forceMasked"
    val refusal = VarkaKernelPlan.refusalOf(roots, options)
    if (refusal.isPresent) {
      assert(narrow.isNarrow && castWidthRefusal(refusal.get),
        s"$label: refused for a reason other than a narrow column's width: ${refusal.get}")
      return None
    }
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedFuzzIntDivide" +
      classCounter.addAndGet(1)
    emitOrSkip(label, options)(o => VarkaLoopEmitter.emitTraced(
        className, roots, numInputs, lits.length, o, randomTrace)).map { bytes =>
      val statuses = try {
        VarkaKernelChecks.runEachBodyNarrowStatus(label, className, bytes, roots, numInputs, lits,
          new VarkaKernelChecks.Batch(length, nulls, data, forceMasked)).asScala.map(_.intValue)
      } catch {
        case e: VirtualMachineError => throw e
        case t: Throwable => fail(s"$label: ${Option(t.getMessage).getOrElse(t.toString)}", t)
      }
      if (fails && zeros) {
        val values = Array.tabulate(length, numInputs)((i, c) => data(c)(i).toLong)
        val bodies = nulls +: VarkaKernelChecks.otherBody(numInputs, length, nulls, forceMasked)
          .toScala.map(_.nulls()).toSeq
        assert(statuses.size == bodies.size, label)
        for ((status, flags) <- statuses.zip(bodies)) {
          val verdict = VarkaGuardSpecs.verdict(roots, numInputs, lits.map(_.toLong), options,
            false, values, Array.tabulate(length, numInputs)((i, c) => flags(c)(i)),
            java.util.List.of[VarkaGuardSpecs.Shift]())
          assert(if (verdict.must() != 0) status != 0 else status == 0 || verdict.may() != 0,
            s"$label: status $status where the guards' verdict is $verdict")
        }
      } else {
        assert(statuses.forall(_ == 0), s"$label: declined with no zero divisor to decline on")
      }
      statuses.head == 0
    }
  }

  test(s"random integral divisions match the reference evaluator (seed $intDivideSeed, " +
      s"$iterations iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "integral division draws")
    val ran = try {
      only.map(Seq(_)).getOrElse(0 until iterations).flatMap(runOneIntDivide(_))
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    val answered = ran.count(identity)
    info(s"integral division draws: ${ran.size} emitted, $answered answered by the kernel")
    // Far below the share the draw is built for, about nine in ten: a draw whose batches mostly
    // decline compares few answers.
    if (only.isEmpty && ran.size >= 50) {
      assert(answered * 2 >= ran.size, s"only $answered of ${ran.size} batches answered")
    }
    reportReach(reach)
    reportSkipped()
  }

  private val longDivideSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.LONG_DIVIDE_FUZZ_SEED)

  /**
   * One draw of the long lane's division, as `runOneIntDivide`, at the emit level whose
   * conversions it needs. Three batches in four of a shape with a `FAIL` division hold no zero
   * divisor, a -1 in its place, and where a `FAIL` quotient also condemns `Long.MIN_VALUE` by -1
   * no -1 either; all are held to the guards' verdict.
   */
  private def runOneLongDivide(iteration: Int): Option[Boolean] = {
    val rnd = VarkaIrGrammar.shapeRandom(longDivideSeed, iteration)
    val roots = VarkaIrGrammar.drawLongDivideShape(rnd)
    val numInputs = VarkaIrGrammar.LONG_DIVIDE_COLUMNS
    val length = lengths(rnd.nextInt(lengths.length))
    val patternIds = Seq.fill(numInputs)(rnd.nextInt(patternNames.length))
    val patterns = patternIds.map(pattern(rnd, _, length))
    val forceMasked = length > 1 && rnd.nextInt(4) == 0
    val options = randomOptions(rnd, VarkaMatrix.base, longDivideSeed, iteration)
      .withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
    val divisions = roots.asScala.flatMap(intDivisions(_))
    val fails = divisions.exists(_.mode() == Overflow.FAIL)
    val overflows = divisions.exists(_.checksOverflow())
    val edges = !fails || rnd.nextInt(4) == 0
    def divisor(v: Long, edge: Boolean): Long =
      if (edge || v != 0 && !(overflows && v == -1)) v else if (overflows) 1 else -1
    val lits = Array(
      divisor(VarkaIrGrammar.longDivideValue(rnd), false),
      divisor(VarkaIrGrammar.longDivideValue(rnd), edges))
    val data = Array.tabulate(numInputs, length) { (c, _) =>
      if (c == 0) VarkaIrGrammar.longDivideValue(rnd)
      else if (c == 1) divisor(VarkaIrGrammar.longDivideValue(rnd), edges)
      else divisor(VarkaIrGrammar.intDivideValue(rnd, LaneType.INT), edges)
    }
    val nulls = Array.tabulate(numInputs, length)((c, i) => patterns(c)(i))
    val label = s"lane=long-divide seed=$longDivideSeed iteration=$iteration " +
      s"roots=${roots.asScala.map(VarkaVectorIR.canonical).mkString("[", ", ", "]")} " +
      s"options=${options.canonical()} length=$length " +
      s"patterns=${patternIds.map(patternNames).mkString(",")} " +
      s"literals=${lits.mkString(",")} edges=$edges forceMasked=$forceMasked"
    val refusal = VarkaKernelPlan.refusalOf(roots, options)
    if (refusal.isPresent) {
      assert(castWidthRefusal(refusal.get), s"$label: refused for a reason other than the " +
        s"widened column's width: ${refusal.get}")
      return None
    }
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedFuzzLongDivide" +
      classCounter.addAndGet(1)
    emitOrSkip(label, options)(o => VarkaLoopEmitter.emitTraced(
        className, roots, numInputs, lits.length, o, randomTrace)).map { bytes =>
      val statuses = try {
        VarkaKernelChecks.runEachBodyLongStatus(label, className, bytes, roots, numInputs, lits,
          new VarkaKernelChecks.LongBatch(length, nulls, data, forceMasked))
          .asScala.map(_.intValue)
      } catch {
        case e: VirtualMachineError => throw e
        case t: Throwable => fail(s"$label: ${Option(t.getMessage).getOrElse(t.toString)}", t)
      }
      if (fails) {
        val values = Array.tabulate(length, numInputs)((i, c) => data(c)(i))
        val bodies = nulls +: VarkaKernelChecks.otherBody(numInputs, length, nulls, forceMasked)
          .toScala.map(_.nulls()).toSeq
        assert(statuses.size == bodies.size, label)
        for ((status, flags) <- statuses.zip(bodies)) {
          val verdict = VarkaGuardSpecs.verdict(roots, numInputs, lits, options, true, values,
            Array.tabulate(length, numInputs)((i, c) => flags(c)(i)),
            java.util.List.of[VarkaGuardSpecs.Shift]())
          assert(if (verdict.must() != 0) status != 0 else status == 0 || verdict.may() != 0,
            s"$label: status $status where the guards' verdict is $verdict")
        }
      } else {
        assert(statuses.forall(_ == 0), s"$label: declined with no guard to decline on")
      }
      statuses.head == 0
    }
  }

  test(s"random BIGINT divisions match the reference evaluator (seed $longDivideSeed, " +
      s"$iterations iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "bigint division draws")
    val ran = try {
      only.map(Seq(_)).getOrElse(0 until iterations).flatMap(runOneLongDivide(_))
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    val answered = ran.count(identity)
    info(s"bigint division draws: ${ran.size} emitted, $answered answered by the kernel")
    if (only.isEmpty && ran.size >= 50) {
      assert(answered * 2 >= ran.size, s"only $answered of ${ran.size} batches answered")
      assert(reach.firstAt(VarkaEmitMechanism.DIVIDE_VALUE_LONG) > 0, "the long route never ran")
    }
    reportReach(reach)
    reportSkipped()
  }

  test("the BIGINT division draw reaches each kind, mode, divisor and edge value") {
    val seen = scala.collection.mutable.Set.empty[String]
    for (k <- 0 until 2000) {
      val rnd = VarkaIrGrammar.shapeRandom(VarkaIrGrammar.LONG_DIVIDE_FUZZ_SEED, k)
      for (d <- VarkaIrGrammar.drawLongDivideShape(rnd).asScala.flatMap(intDivisions(_))) {
        val by = d.divisor() match {
          case l: LiteralSlot => s"literal ${l.index()}"
          case _: ColumnRef => "column"
          case _: WidenLane => "INT column"
          case other => fail(s"not a drawn divisor: $other")
        }
        assert(d.mode() != Overflow.WRAP || by == "literal 0", s"a WRAP division by a $by")
        seen += s"${d.kind()} ${d.mode()} by $by"
        if (d.dividend().isInstanceOf[IntDivide]) seen += "nested"
      }
      val a = VarkaIrGrammar.longDivideValue(rnd)
      val b = VarkaIrGrammar.longDivideValue(rnd)
      if (a == Long.MinValue && b == -1) seen += "least by -1"
      if (b >= -1 && b <= 1 || b == Long.MinValue) seen += s"by $b"
      if (math.abs(a) > (1L << 53) && math.abs(b) > (1L << 53)) seen += "both past 2^53"
    }
    val wanted = (for {
      kind <- DivKind.values.toSeq
      (mode, bys) <- Seq(Overflow.WRAP -> Seq("literal 0"),
        Overflow.NULL -> Seq("literal 0", "literal 1", "column", "INT column"),
        Overflow.FAIL -> Seq("literal 0", "literal 1", "column", "INT column"))
      by <- bys
    } yield s"$kind $mode by $by") ++ Seq("nested", "least by -1", "by 0", "by 1", "by -1",
      s"by ${Long.MinValue}", "both past 2^53")
    assert((wanted.toSet -- seen).isEmpty, s"never drawn: ${(wanted.toSet -- seen).toSeq.sorted}")
  }

  test("the integral division draw reaches each kind, mode, divisor and edge value") {
    val seen = scala.collection.mutable.Set.empty[String]
    for (k <- 0 until 2000) {
      val rnd = VarkaIrGrammar.shapeRandom(VarkaIrGrammar.INT_DIVIDE_FUZZ_SEED, k)
      val roots = VarkaIrGrammar.drawIntDivideShape(rnd)
      for (d <- roots.asScala.flatMap(intDivisions(_))) {
        val by = d.divisor() match {
          case l: LiteralSlot => s"literal ${l.index()}"
          case _: ColumnRef => "column"
          case w: WidenLane => s"${w.child().laneType()} column"
          case other => fail(s"not a drawn divisor: $other")
        }
        assert(d.mode() != Overflow.WRAP || by == "literal 0", s"a WRAP division by a $by")
        seen += s"${d.kind()} ${d.mode()} by $by"
        if (d.dividend().isInstanceOf[IntDivide]) seen += "nested"
      }
      for (lane <- Seq(LaneType.BYTE, LaneType.SHORT, LaneType.INT)) {
        val a = VarkaIrGrammar.intDivideValue(rnd, lane)
        val b = VarkaIrGrammar.intDivideValue(rnd, lane)
        assert(a >= lane.minValue() && a <= lane.maxValue(), s"$a is no $lane")
        if (a == lane.minValue() && b == -1) seen += s"$lane least by -1"
        if (b >= -1 && b <= 1 || b == lane.minValue()) seen += s"$lane by $b"
        if (b == 1 << (lane.bits() - 2)) seen += s"$lane by its largest power of two"
      }
    }
    val wanted = (for {
      kind <- DivKind.values.toSeq
      (mode, bys) <- Seq(
        Overflow.WRAP -> Seq("literal 0"),
        Overflow.NULL -> Seq("literal 0", "literal 1", "column", "BYTE column", "SHORT column"),
        Overflow.FAIL -> Seq("literal 0", "literal 1", "column", "BYTE column", "SHORT column"))
      by <- bys
    } yield s"$kind $mode by $by") ++ Seq("nested") ++
      Seq(LaneType.BYTE, LaneType.SHORT, LaneType.INT).flatMap { lane =>
        Seq("0", "1", "-1", lane.minValue().toString, "its largest power of two")
          .map(b => s"$lane by $b") :+ s"$lane least by -1"
      }
    assert((wanted.toSet -- seen).isEmpty, s"never drawn: ${(wanted.toSet -- seen).toSeq.sorted}")
  }

  // The typed null at the narrow and floating lanes (VARKA-578), which no other draw reaches: its
  // own draw over the cast draw's columns, through the cast draw's harness.
  private val nullingLaneSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.NULLING_LANE_FUZZ_SEED)

  /** A null-lane draw's class: its lane. */
  private def nullingLaneCategory(root: VarkaVectorIR): String = s"null at ${root.laneType()}"

  test(s"random typed nulls at the narrow and floating lanes match the reference evaluator " +
      s"(seed $nullingLaneSeed, $iterations iterations)") {
    castDrawn.clear()
    castFused.clear()
    val reach = VarkaEmitReach.attach(randomTrace, "null-lane draws")
    try {
      val ks = only.map(Seq(_)).getOrElse(0 until iterations)
      ks.foreach(k => runOneCast(k, nullingLaneSeed, "null-lane",
        VarkaIrGrammar.drawNullingLaneShape, nullingLaneCategory))
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    val counts = castDrawn.keys.toSeq.sorted.map { c =>
      s"$c ${castFused.getOrElse(c, 0)}/${castDrawn(c)}"
    }
    logInfo(s"null-lane draws fused per lane: ${counts.mkString(", ")}")
    if (only.isEmpty && castArmLongLanes >= 4) {
      for ((c, drawn) <- castDrawn if drawn >= 20) {
        assert(castFused.getOrElse(c, 0) >= 1,
          s"none of $drawn $c draws fused; counts: ${counts.mkString(", ")}")
      }
    }
    reportReach(reach)
    reportSkipped()
  }

  test("the null-lane draw reaches every lane at each of the null's positions") {
    def position(n: VarkaVectorIR): String = n match {
      case x: IfElse if x.elseNode().isInstanceOf[IfElse] => "twice"
      case x: IfElse if x.elseNode().isInstanceOf[VarkaLeafNodes.NullValue] => "else"
      case _: IfElse => "then"
      case _ => "pick"
    }
    val seen = (0 until 400).map { k =>
      val root = VarkaIrGrammar.drawNullingLaneShape(
        VarkaIrGrammar.shapeRandom(VarkaIrGrammar.NULLING_LANE_FUZZ_SEED, k))
      s"${position(root)} at ${root.laneType()}"
    }.toSet
    val wanted = for (l <- VarkaIrGrammar.NULLING_LANES.asScala;
      p <- Seq("else", "then", "pick", "twice")) yield s"$p at $l"
    assert((wanted.toSet -- seen).isEmpty, s"never drawn: ${(wanted.toSet -- seen).toSeq.sorted}")
  }

  // The nulling range guard (VARKA-481): its own draw at each lane, run against the reference
  // evaluator, which spells a fired guard as a null. Not run through the variants, which redraw
  // a case from the committed corpora's grammar.
  private val nullingSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.NULLING_FUZZ_SEED)

  test(s"random IR trees with nulling range guards match the reference evaluator, at the int " +
      s"and long lanes (seed $nullingSeed, $iterations iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "nulling-guard draws")
    try {
      val ks = only.map(Seq(_)).getOrElse(0 until iterations)
      for (k <- ks) {
        runChecked(drawInt(k, nullingSeed, nulling = true))
        runChecked(drawLong(k, nullingSeed, nulling = true))
      }
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    reportReach(reach)
    reportSkipped()
  }

  // The checked int multiply (VARKA-95): its own draw at the int lane, run as the nulling guard's
  // is. A product that overflows nulls its lane, as the reference does.
  private val productSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.CHECKED_PRODUCT_FUZZ_SEED)

  test(s"random IR trees with checked int multiplies match the reference evaluator (seed " +
      s"$productSeed, $iterations iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "checked-product draws")
    try {
      only.map(Seq(_)).getOrElse(0 until iterations)
        .foreach(k => runChecked(drawInt(k, productSeed, products = true)))
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    reportReach(reach)
    reportSkipped()
  }

  test("the checked-product draw reaches a failing and a nulling int multiply, one of two " +
      "columns among them, and the committed draws hold none") {
    def checked(roots: java.util.List[VarkaVectorIR]): Seq[IntArith] = {
      def walk(n: VarkaVectorIR): Seq[IntArith] = (n match {
        case a: IntArith if a.op() == VarkaVectorIR.IntOp.MUL && a.mode() != Overflow.WRAP =>
          Seq(a)
        case _ => Seq.empty
      }) ++ VarkaVectorIR.childrenOf(n).toSeq.flatMap(walk)
      roots.asScala.toSeq.flatMap(walk)
    }
    val draws = 0 until 2000
    val shapes = draws.map(k => VarkaIrGrammar.drawCheckedProductShape(
      VarkaIrGrammar.shapeRandom(VarkaIrGrammar.CHECKED_PRODUCT_FUZZ_SEED, k)))
    assert(shapes.flatMap(s => checked(s.roots)).map(_.mode()).toSet ===
      Set(Overflow.FAIL, Overflow.NULL))
    // Two day columns' product leaves the int on many rows, so the nulling arm fires; the month
    // and the level columns hold small values.
    assert(shapes.exists { s =>
      def day(n: VarkaVectorIR): Boolean = n match {
        case c: ColumnRef => c.ordinal() != s.smallOrdinal && c.ordinal() != s.levelOrdinal
        case _ => false
      }
      checked(s.roots).exists(a => a.mode() == Overflow.NULL && day(a.left()) && day(a.right()))
    })
    val committed = draws.flatMap(k => checked(
      VarkaIrGrammar.drawShape(VarkaIrGrammar.shapeRandom(fuzzSeed, k)).roots))
    assert(committed.isEmpty, s"a committed draw holds a checked multiply: ${committed.headOption}")
  }

  // The 64-bit decimal (VARKA-348): its own draw over decimal columns, each column's slots
  // written as Arrow holds them - the low word and its sign - and its valid rows inside the
  // column's precision, its bounds among them; a null row holds the lane's extremes, outside
  // every precision, which the leaf's check must not read. Not shrunk, as the mixed draw is not:
  // a failure names its seed and iteration for a replay.
  private val decimalValueSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong)
      .getOrElse(VarkaIrGrammar.DECIMAL_VALUE_FUZZ_SEED)

  /** The decimal value draw's case at `iteration`, its options and its batch. */
  private def drawDecimalValue(iteration: Int,
      drawSeed: Long = decimalValueSeed): VarkaFuzzCase = {
    val rnd = VarkaIrGrammar.shapeRandom(drawSeed, iteration)
    val drawn = VarkaIrGrammar.drawDecimalValueShape(rnd)
    val roots = drawn.roots
    val numInputs = drawn.precisions().length
    val length = lengths(rnd.nextInt(lengths.length))
    val patternIds = Seq.fill(numInputs)(rnd.nextInt(patternNames.length))
    val patterns = patternIds.map(pattern(rnd, _, length))
    val forceMasked = length > 1 && rnd.nextInt(4) == 0
    val options = drawDecimalColumnOptions(rnd,
      randomOptions(rnd, VarkaMatrix.base, drawSeed, iteration), drawSeed, iteration)
    val data = Array.tabulate(numInputs, length) { (c, _) =>
      val bound = org.apache.spark.sql.types.Decimal.POW_10(drawn.precisions()(c)) - 1
      rnd.nextInt(8) match {
        case 0 => bound
        case 1 => -bound
        case 2 => 0L
        case _ => VarkaIrGrammar.within(rnd, bound)
      }
    }
    val label = s"lane=decimal-value seed=$drawSeed iteration=$iteration " +
      s"roots=${roots.asScala.map(r => VarkaVectorIR.canonical(r)).mkString("[", ", ", "]")} " +
      s"options=${if (options.isDefault) "(defaults)" else options.canonical()} " +
      s"length=$length patterns=${patternIds.map(patternNames).mkString(",")} " +
      s"literals=${drawn.lits.mkString(",")} forceMasked=$forceMasked"
    new VarkaFuzzCase(LaneType.LONG, roots, numInputs, drawn.lits, length,
      Array.tabulate(numInputs, length)((c, i) => patterns(c)(i)), data, forceMasked, options,
      -1, -1, label)
  }

  private def runOneDecimalValue(iteration: Int): Unit = {
    val c = drawDecimalValue(iteration)
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedFuzzDecimalValue" +
      classCounter.addAndGet(1)
    def emitWith(o: VarkaEmitOptions): Array[Byte] = VarkaLoopEmitter.emitTraced(
      className, c.roots, c.numInputs, c.lits.length, o, randomTrace)
    emitOrSkip(c.label, c.options)(emitWith).foreach { bytes =>
      VarkaKernelChecks.runAndCompareLong(c.label, className, bytes, c.roots, c.numInputs, c.lits,
        new VarkaKernelChecks.LongBatch(c.length, c.nulls, c.data, c.forceMasked), false, null)
    }
  }

  test("the decimal value draw varies both arms of decimalAbsLanewise, and the general draws and "
      + "the steering of their cases never move it") {
    // Catches: the flag drawn by the general draws, which would add a configuration to the option
    // matrix and shift every later coin of the committed seeds and every general case's steered
    // sequence for a node none of their shapes holds; or left out of the decimal value draw, so
    // its lanewise arm is never fuzzed.
    assert(decimalColumnOptions.map(_.name) ===
      Seq("decimalAbsLanewise", "decimalLoad", "decimalCheckShuffleFree", "decimalIntLane"))
    val arms = (0 until 64).map(k => drawDecimalValue(k, VarkaIrGrammar.DECIMAL_VALUE_FUZZ_SEED)
      .options.decimalAbsLanewise()).toSet
    assert(arms === Set(true, false))
    // The load's forms (VARKA-347 2.2), each from a stream of its own, reach every arm.
    val drawn = (0 until 64).map(k => drawDecimalValue(k, VarkaIrGrammar.DECIMAL_VALUE_FUZZ_SEED)
      .options)
    assert(drawn.map(_.decimalLoad()).toSet === VarkaEmitOptions.DecimalLoad.values.toSet)
    assert(drawn.map(_.decimalCheckShuffleFree()).toSet === Set(true, false))
    val general =
      (0 until 64).map(k => drawLong(k, longFuzzSeed).options.decimalAbsLanewise()).toSet
    assert(general === Set(VarkaMatrix.base.decimalAbsLanewise()))
    val inGeneral = VarkaEmitOption.TABLE.asScala.toSeq
      .filter(o => VarkaEmitOption.drawnInGeneral(o)).sortBy(_.name)
    assert(VarkaSteering.mutable(
      drawDecimalValue(0, VarkaIrGrammar.DECIMAL_VALUE_FUZZ_SEED)).asScala.toSeq ===
      inGeneral ++ decimalColumnOptions)
  }

  test(s"random decimal IR trees - rescales, negation, abs, choices, picks and arithmetic over " +
      s"decimal slots - match the reference evaluator (seed $decimalValueSeed, $iterations " +
      "iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "decimal value draws")
    try {
      val ks = only.map(Seq(_)).getOrElse(0 until iterations)
      ks.foreach(runOneDecimalValue)
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    reportReach(reach)
    reportSkipped()
  }

  // The decimal store (VARKA-157): its own draw at the long lane, a decimal output over a long
  // tree beside plain and narrowed long roots, run against the reference evaluator. The harness
  // reads each slot's low word and fails on a high word that is not its sign extension.
  private val decimalSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.DECIMAL_FUZZ_SEED)

  test(s"random IR trees with decimal outputs match the reference evaluator " +
      s"(seed $decimalSeed, $iterations iterations)") {
    val reach = VarkaEmitReach.attach(randomTrace, "decimal-store draws")
    try {
      val ks = only.map(Seq(_)).getOrElse(0 until iterations)
      for (k <- ks) {
        runChecked(drawLong(k, decimalSeed, decimal = true))
      }
    } finally {
      VarkaEmitReach.detach(randomTrace)
    }
    reportReach(reach)
    reportSkipped()
  }

  test("the decimal draw reaches every form it is for: a rescale at both ends of k, a negation, "
      + "abs, a choice, both picks, a sum, a difference, a product and a null test") {
    val seen = scala.collection.mutable.Set.empty[String]
    for (k <- 0 until 500) {
      val drawn = VarkaIrGrammar.drawDecimalValueShape(
        VarkaIrGrammar.shapeRandom(VarkaIrGrammar.DECIMAL_VALUE_FUZZ_SEED, k))
      def walk(n: VarkaVectorIR): Unit = {
        n match {
          // A rescale multiplies by a slot; a product (VARKA-349) by a column or a value.
          case m: VarkaIntNodes.IntArith => seen += (m.op() match {
            case VarkaVectorIR.IntOp.MUL if m.right().isInstanceOf[VarkaLeafNodes.LiteralSlot] =>
              "rescale"
            case VarkaVectorIR.IntOp.MUL => "product"
            case VarkaVectorIR.IntOp.ADD => "sum"
            case VarkaVectorIR.IntOp.SUB => "difference"
            // The floating division (VARKA-342); the decimal draw builds none.
            case VarkaVectorIR.IntOp.DIV => "division"
          })
          case m: VarkaIntNodes.IntNeg => seen += (if (m.abs()) "abs" else "neg")
          case _: VarkaChoiceNodes.IfElse => seen += "choice"
          case _: VarkaChoiceNodes.Greatest => seen += "greatest"
          case _: VarkaChoiceNodes.Least => seen += "least"
          case _: VarkaCondNodes.IsNotNull => seen += "null test"
          case _ =>
        }
        VarkaVectorIR.childrenOf(n).foreach(walk)
      }
      drawn.roots.asScala.foreach(walk)
      val factors = drawn.lits.toSet
      if (factors.contains(10L)) seen += "k = 1"
      if (factors.contains(org.apache.spark.sql.types.Decimal.POW_10(17))) seen += "k = 17"
    }
    val wanted = Set("rescale", "abs", "neg", "choice", "greatest", "least", "null test",
      "k = 1", "k = 17", "sum", "difference", "product")
    assert((wanted -- seen).isEmpty, s"never drawn: ${(wanted -- seen).toSeq.sorted}")
  }

  test("the decimal draw reaches a decimal output over a guarded and an unguarded child, and " +
      "the committed draws hold none") {
    def decimals(roots: java.util.List[VarkaVectorIR]): Seq[WidenDecimal] =
      roots.asScala.toSeq.collect { case w: WidenDecimal => w }
    val draws = 0 until 2000
    val drawn = draws.flatMap(k => decimals(
      VarkaIrGrammar.drawDecimalShape(
        VarkaIrGrammar.shapeRandom(VarkaIrGrammar.DECIMAL_FUZZ_SEED, k)).roots))
    assert(drawn.exists(_.child().isInstanceOf[GuardedRange]), "no guarded decimal child drawn")
    assert(drawn.exists(!_.child().isInstanceOf[GuardedRange]), "every decimal child is guarded")
    val committed = draws.flatMap(k =>
      decimals(VarkaIrGrammar.drawLongShape(VarkaIrGrammar.shapeRandom(longFuzzSeed, k)).roots))
    assert(committed.isEmpty, s"a committed draw holds a decimal output: ${committed.headOption}")
  }

  test("the decimal draw varies both arms of decimalStore, and the general draws never move it") {
    // Catches: the option left out of the decimal sequence with the general draws, so the
    // SELECT_FROM arm is never fuzzed; or drawn by the general draws again, which would shift
    // every later draw of the committed seeds for a store none of their shapes holds.
    assert(decimalOptions.map(_.name) === Seq("decimalStore"))
    assert(!fuzzedOptions.exists(o => VarkaEmitOption.readOnlyBy(o).isPresent))
    val arms = (0 until 64).map(k => drawLong(k, VarkaIrGrammar.DECIMAL_FUZZ_SEED, decimal = true)
      .options.decimalStore()).toSet
    assert(arms === VarkaEmitOptions.DecimalStore.values.toSet)
    val general = (0 until 64).map(k => drawLong(k, longFuzzSeed).options.decimalStore()).toSet
    assert(general === Set(VarkaMatrix.base.decimalStore()))
  }

  test("steering can change decimalStore in a case holding a decimal output, and only there") {
    // Catches: the steering's options taken from the general draws alone, so a mutant of a
    // decimal case never changes its store; or the store offered for every case, which would
    // shift every general case's steered sequence for an option none of their shapes reads.
    // Also catches a variant's replacement pool offering the case's decimal output, which a
    // mutation would place under an arm: the emitter refuses one below a root. No draw holds a
    // boolean output; VarkaVariantSuite checks that half on a hand-built pool.
    val inGeneral = VarkaEmitOption.TABLE.asScala.toSeq
      .filter(o => VarkaEmitOption.drawnInGeneral(o)).sortBy(_.name)
    val firstGeneral = VarkaSteering.mutable(drawLong(0, longFuzzSeed))
    assert(firstGeneral.asScala.toSeq === inGeneral)
    for (k <- 0 until 500) {
      assert(VarkaSteering.mutable(drawLong(k, longFuzzSeed)) eq firstGeneral, s"general draw $k")
    }
    def outputBelowARoot(roots: java.util.List[VarkaVectorIR]): Option[VarkaVectorIR] = {
      var found: Option[VarkaVectorIR] = None
      for (r <- roots.asScala; c <- VarkaVectorIR.childrenOf(r)) {
        VarkaVariants.walk(c, n => n match {
          case _: WidenDecimal | _: BoolOutput if found.isEmpty => found = Some(n)
          case _ =>
        })
      }
      found
    }
    for (k <- 0 until 64) {
      val pool = VarkaVariants.valueSubtrees(
        drawLong(k, VarkaIrGrammar.DECIMAL_FUZZ_SEED, decimal = true).roots)
      assert(!pool.asScala.exists(_.isInstanceOf[WidenDecimal]),
        s"decimal draw $k: a decimal output in the replacement pool")
    }
    assert(VarkaSteering.mutable(
      drawLong(0, VarkaIrGrammar.DECIMAL_FUZZ_SEED, decimal = true)).asScala.toSeq ===
      inGeneral ++ decimalOptions)
    // Before the fix the pool held the case's decimal output, a long-lane tree, so it was
    // offered wherever an untaken arm is on the long lane: a long column the case does not read
    // stands in for it to find such a case. Its mutants are built until one changed
    // decimalStore and one replaced an untaken arm, each checked for an output below a root.
    def armOnTheLongLane(c: VarkaFuzzCase): Boolean =
      c.roots.asScala.exists(_.isInstanceOf[WidenDecimal]) && VarkaVariants.untakenArm(c.roots,
        c.numInputs, VarkaVariantChecks.armOracle(c),
        java.util.List.of[VarkaVectorIR](new ColumnRef(c.numInputs, LaneType.LONG)), 0).isPresent
    val untaken = " -> " + VarkaVariants.Kind.UNTAKEN_ARM
    val shown = (0 until 64).iterator
      .map(k => (k, drawLong(k, VarkaIrGrammar.DECIMAL_FUZZ_SEED, decimal = true)))
      .filter { case (_, c) => armOnTheLongLane(c) }
      .exists { case (k, c) =>
        val rnd = new Random(VarkaIrGrammar.DECIMAL_FUZZ_SEED)
        var storeChanged = false
        var armReplaced = false
        var step = 0
        while (step < 2000 && !(storeChanged && armReplaced)) {
          val m = VarkaSteering.mutate(c, rnd, step)
          outputBelowARoot(m.roots).foreach(n => fail(s"${m.label}: an output below a root: $n"))
          storeChanged ||= m.options.decimalStore() != c.options.decimalStore()
          armReplaced ||= m.label.endsWith(untaken)
          step += 1
        }
        assert(storeChanged, s"decimal draw $k: no mutation changed decimalStore")
        armReplaced
      }
    assert(shown, "no decimal draw of 64 with an untaken long-lane arm had a mutant replace it")
  }

  // The unsigned compares (VARKA-359): their own draw at the long lane, run against the
  // reference evaluator's Long.compareUnsigned.
  private val unsignedSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.UNSIGNED_FUZZ_SEED)

  test(s"random long-lane IR trees with unsigned comparisons match the reference evaluator " +
      s"(seed $unsignedSeed, $iterations iterations)") {
    val ks = only.map(Seq(_)).getOrElse(0 until iterations)
    var unsignedDrawn = 0
    for (k <- ks) {
      val c = drawLong(k, unsignedSeed, unsigned = true)
      if (c.roots.asScala.exists(r => VarkaVectorIR.canonical(r).contains("(cmp:U"))) {
        unsignedDrawn += 1
      }
      runChecked(c)
    }
    if (only.isEmpty) {
      assert(unsignedDrawn > 0, "the unsigned draw drew no unsigned comparison")
    }
    reportSkipped()
  }

  // The wide product and the word constant (VARKA-360): their own draw at the long lane, run
  // against the reference evaluator's Math.multiplyHigh; the committed draws hold neither.
  private val wideProductSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.WIDE_PRODUCT_FUZZ_SEED)

  test(s"random long-lane IR trees with wide products match the reference evaluator " +
      s"(seed $wideProductSeed, $iterations iterations)") {
    val ks = only.map(Seq(_)).getOrElse(0 until iterations)
    var products = 0
    var pairProducts = 0
    var columnSumsCompared = 0
    var constants = 0
    for (k <- ks) {
      // Form C's top word is 22 deep, so every emitting option set pins the long lane's cap of
      // 64, the byte budget and cse, as a PairMul shape's kernel test does (VARKA-362.md 11.6).
      // The draw's own option stream re-draws those three, so they are set again over it.
      val drawn = drawLong(k, wideProductSeed, base = VarkaDecimalPairSuite.DEEP,
        wideProducts = true)
      val c = drawn.withOptions(drawn.options
        .withMaxChainDepth(VarkaDecimalPairSuite.DEEP.maxChainDepth())
        .withMethodByteBudget(VarkaDecimalPairSuite.DEEP.methodByteBudget())
        .withCse(VarkaDecimalPairSuite.DEEP.cse()))
      val text = c.roots.asScala.map(r => VarkaVectorIR.canonical(r)).mkString
      if (text.contains("(wmul:")) products += 1
      if (text.contains("(pmul")) pairProducts += 1
      if (text.contains("wconst:")) constants += 1
      val compared = runChecked(c)
      if (compared && text.contains("(pmul4:")) columnSumsCompared += 1
    }
    if (only.isEmpty) {
      assert(products > 0 && pairProducts > 0 && columnSumsCompared > 0 && constants > 0,
        s"drew $products products, $pairProducts pair products and $constants constants, and " +
          s"compared $columnSumsCompared column sums")
      val committed = (0 until 200).map(k => drawLong(k)).flatMap(_.roots.asScala)
        .map(r => VarkaVectorIR.canonical(r))
      assert(!committed.exists(t => t.contains("(wmul:") || t.contains("(pmul") ||
        t.contains("wconst:")),
        "the committed long draw reaches a wide product or a word constant")
      // The two options a WideMul's lowering reads (VARKA-361.md 2.1, part 361b): readOnlyBy
      // keeps them out of the random draws, so each non-default arm runs once by name over a
      // drawn case. The sample holds both words, since the low word carries the first option
      // and the high word's correction the second, and each arm must move a byte: an arm the
      // sample never reaches would otherwise pass without being emitted.
      val sample = ks.iterator
        .map(k => drawLong(k, wideProductSeed, base = VarkaDecimalPairSuite.DEEP,
          wideProducts = true))
        .find { c =>
          val text = c.roots.asScala.map(r => VarkaVectorIR.canonical(r)).mkString
          text.contains("wmul:lo") && text.contains("wmul:hi")
        }
        .getOrElse(fail("no wide product draw holds both words to run the options' arms over"))
      val pinned = sample.withOptions(sample.options
        .withMaxChainDepth(VarkaDecimalPairSuite.DEEP.maxChainDepth())
        .withMethodByteBudget(VarkaDecimalPairSuite.DEEP.methodByteBudget())
        .withCse(VarkaDecimalPairSuite.DEEP.cse()))
      val baseBytes = VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.VarkaFuzzArm",
        pinned.roots, pinned.numInputs, pinned.lits.length, null, null, pinned.options)
      for (name <- Seq("decimalWideMulLow", "decimalSignWord")) {
        val option = VarkaEmitOption.named(name)
        for (arm <- option.arms.asScala) {
          val options = arm.apply().apply(pinned.options)
          if (!options.equals(pinned.options)) {
            val c = pinned.withOptions(options)
            val bytes = VarkaLoopEmitter.emit(
              "org.apache.spark.sql.varka.execution.VarkaFuzzArm", c.roots, c.numInputs,
              c.lits.length, null, null, options)
            assert(!java.util.Arrays.equals(baseBytes, bytes),
              s"${arm.name}: the drawn wide product never reaches the arm")
            assert(runChecked(c), s"${arm.name}: the drawn wide product did not run")
          }
        }
      }
    }
    reportSkipped()
  }

  // The scale-down (VARKA-363): its own draw at the long lane, under the long lane's cap of 64
  // (VARKA-697) so a network past the 16-deep budget still emits, run against the reference
  // evaluator's BigInteger division; the committed draws hold none.
  private val scaleDownSeed = sys.props.get("varka.fuzz.seed").map(_.toLong)
    .getOrElse(VarkaIrGrammar.SCALE_DOWN_FUZZ_SEED)

  test(s"random long-lane IR trees with scale-downs match the reference evaluator " +
      s"(seed $scaleDownSeed, $iterations iterations)") {
    val ks = only.map(Seq(_)).getOrElse(0 until iterations)
    val deep = VarkaMatrix.base.withMaxChainDepth(VarkaEmitBudget.LONG_LANE_MAX_CHAIN_DEPTH)
    var scaledDown = 0
    for (k <- ks) {
      val c = drawLong(k, scaleDownSeed, base = deep, scaleDowns = true)
      if (c.roots.asScala.exists(r => VarkaVectorIR.canonical(r).contains("(sdown"))) {
        scaledDown += 1
      }
      runChecked(c)
    }
    if (only.isEmpty) {
      assert(scaledDown > 0, "the scale-down draw drew no scale-down")
    }
    reportSkipped()
  }

  // The time zone nodes (VARKA-684): their own draw at the long lane, each batch around a change of
  // offset of one of its zones, its arguments written as production writes them, run against the
  // reference evaluator's java.time.
  private val zoneSeed =
    sys.props.get("varka.fuzz.seed").map(_.toLong).getOrElse(VarkaIrGrammar.ZONE_FUZZ_SEED)

  /**
   * A change of a zone of `ids` from `lo` to `hi`, one time in three as the local time it falls on,
   * or any instant there where a zone has no later change.
   */
  private def zoneChange(own: Random, ids: Seq[String], lo: Long, hi: Long): Long = {
    val perSecond = DateTimeConstants.MICROS_PER_SECOND
    val last = Math.floorDiv(hi, perSecond)
    val any = own.nextLong(Math.floorDiv(lo, perSecond), last + 1)
    val rules = DateTimeUtils.getZoneId(ids(own.nextInt(ids.size))).getRules
    val local = own.nextInt(3) == 0
    Option(rules.nextTransition(Instant.ofEpochSecond(any)))
      .map(t => t.toEpochSecond + (if (local) t.getOffsetBefore.getTotalSeconds else 0))
      .filter(_ < last).getOrElse(any) * perSecond
  }

  /**
   * Case `k` of the zone sequence and the zones its indices name. The zones, the columns' values
   * and the three options that a zone node alone reads come from a stream of their own. A form
   * without a step answers few batches around a change, so it is drawn one time in seven. The
   * columns of a table span up to all its years, each around changes anywhere in its range, and
   * three batches in four stay inside those years.
   */
  private def drawZone(k: Int): (VarkaFuzzCase, Seq[String]) = {
    val bound = VarkaIrGrammar.ZONE_COLUMN_BOUND
    val own = ownStream(zoneSeed, k, "zone")
    val form = own.nextInt(7) match {
      case 0 => ZoneForm.ONE
      case 1 | 2 => ZoneForm.STEPS_2
      case 3 | 4 => ZoneForm.STEPS_8
      case _ => ZoneForm.TABLE
    }
    val table = form == ZoneForm.TABLE
    val (first, last) = if (table && own.nextInt(4) != 0) {
      (VarkaZoneTable.ORIGIN, VarkaZoneTable.LIMIT - 1)
    } else {
      (-bound, bound)
    }
    val step = if (own.nextBoolean()) ZoneStep.BLEND else ZoneStep.MASKED_ADD
    val index = if (own.nextBoolean()) ZoneIndex.MAP else ZoneIndex.SPILL
    val ids = Seq.fill(VarkaIrGrammar.ZONE_INDICES)(
      VarkaIrGrammar.FUZZ_ZONES.get(own.nextInt(VarkaIrGrammar.FUZZ_ZONES.size)))
    val rnd = VarkaIrGrammar.shapeRandom(zoneSeed, k)
    val source = new VarkaLaneFuzz.LaneSource(LaneType.LONG, longLiteralBound, longValues,
      _ => bound, VarkaFuzzTypes.ValueSource.NO_EDGES)
    val c = VarkaLaneFuzz.drawCase(zoneSeed, k, rnd, VarkaIrGrammar.drawZoneShape(rnd), source,
      valueStream(zoneSeed, k),
      randomOptions(_, VarkaMatrix.base, zoneSeed, k)
        .withZoneForm(form).withZoneStep(step).withZoneIndex(index))
    val data = Array.fill(c.numInputs) {
      val centre = Math.clamp(zoneChange(own, ids, first, last), first, last)
      val half = 1L << (if (table) 36 + own.nextInt(17) else own.nextInt(51))
      val lo = math.max(centre - half, first)
      val hi = math.min(centre + half, last)
      Array.fill(c.length) {
        if (own.nextInt(4) != 0) {
          own.nextLong(lo, hi + 1)
        } else {
          val change = if (table) zoneChange(own, ids, lo, hi) else centre
          Math.clamp(change + own.nextInt(3) - 1, lo, hi)
        }
      }
    }
    val label = s"zones=${ids.mkString(",")} replay=-Dvarka.fuzz.seed=$zoneSeed " +
      s"-Dvarka.fuzz.only=$k ${c.label}"
    (new VarkaFuzzCase(c.lane, c.roots, c.numInputs, c.lits, c.length, c.nulls, data,
      c.forceMasked, c.options, -1, -1, label), ids)
  }

  /**
   * Whether the kernel of zone case `c` answered its batch, every row compared; false where its
   * form does not cover a range, and None for a shape past a cap of the emitter. A failure is not
   * shrunk, as the mixed lanes' is not: the shrinker's case holds no zone.
   */
  private def runZone(c: VarkaFuzzCase, ids: Seq[String]): Option[Boolean] = {
    val className = "org.apache.spark.sql.varka.execution.VarkaFusedFuzzZone" +
      classCounter.addAndGet(1)
    val programs = VarkaBatchArgs.layout(c.roots, c.lits.length, c.options)
    emitOrSkip(c.label, c.options, !fitsWithoutBudget(c.roots, c.numInputs, c.options))(
      VarkaLoopEmitter.emitTraced(className, c.roots, c.numInputs, c.lits.length, _, randomTrace)
    ).map { bytes =>
      VarkaKernelChecks.runAndCompareZoned(c.label, className, bytes, c.roots, c.numInputs,
        ids.asJava, batch => VarkaZoneKernels.batchArgs(programs, c.options.zoneForm,
          ids.asJava, c.lits, batch),
        new VarkaKernelChecks.LongBatch(c.length, c.nulls, c.data, c.forceMasked))
    }
  }

  /** The zone nodes of `node`'s tree, the outermost ones, each with the types above it. */
  private def zoned(node: VarkaVectorIR, above: Set[Class[_]] = Set.empty)
      : Seq[(Zoned, Set[Class[_]])] = node match {
    case z: Zoned => Seq(z -> above)
    case _ => VarkaVectorIR.childrenOf(node).toSeq.flatMap(zoned(_, above + node.getClass))
  }

  test(s"random long-lane IR trees with zone conversions match the reference evaluator " +
      s"(seed $zoneSeed, $iterations iterations)") {
    val ks = only.map(Seq(_)).getOrElse(0 until iterations)
    var (converted, answered, declined, tables, tablesDeclined) = (0, 0, 0, 0, 0)
    var (locals, localsAnswered) = (0, 0)
    for (k <- ks) {
      val (c, ids) = drawZone(k)
      val zone = c.roots.asScala.exists(r => zoned(r).nonEmpty)
      val local = c.roots.asScala.exists(r => zoned(r).exists(!_._1.isInstanceOf[ToLocal]))
      if (zone) converted += 1
      if (local) locals += 1
      runZone(c, ids).foreach { served =>
        if (served) answered += 1 else declined += 1
        if (local && served) localsAnswered += 1
        if (zone && c.options.zoneForm == ZoneForm.TABLE) {
          if (served) tables += 1 else tablesDeclined += 1
        }
      }
    }
    val counts = s"of ${ks.size} draws $converted hold a zone node, $answered were answered, " +
      s"$declined declined and ${ks.size - answered - declined} skipped; a table answered " +
      s"$tables and declined $tablesDeclined; $locals draws hold a local time to an instant, of " +
      s"which $localsAnswered were answered"
    info(counts)
    if (ks.size >= 100) {
      assert(localsAnswered * 3 > locals && locals > 0, counts)
      assert(converted * 2 > ks.size && answered * 2 > ks.size && tables * 10 > ks.size, counts)
    }
    // One table in four may read outside its years, which a few draws can miss.
    if (ks.size >= 300) {
      assert(tablesDeclined > 0, counts)
    }
    reportSkipped()
  }

  test("the zone draw reaches a conversion under arithmetic, a division, a comparison and a " +
      "choice at each zone index, and the committed draws hold none") {
    val drawn = (0 until 2000).flatMap(k => VarkaIrGrammar.drawZoneShape(
      VarkaIrGrammar.shapeRandom(VarkaIrGrammar.ZONE_FUZZ_SEED, k)).roots.asScala)
      .flatMap(zoned(_))
    for (zone <- 0 until VarkaIrGrammar.ZONE_INDICES;
        parent <- Seq(classOf[IntArith], classOf[ConstDivide], classOf[Compare],
          classOf[IfElse])) {
      assert(drawn.exists { case (z, above) => z.zone == zone && above.contains(parent) },
        s"no conversion in zone $zone under ${parent.getSimpleName}")
    }
    // Each rule for a local time apart, since one node holds two of them.
    def conversion(z: Zoned): String = z match {
      case i: ToInstant => s"ToInstant under ${i.rule}"
      case _ => z.getClass.getSimpleName
    }
    for (rule <- Seq("ToInstant under EARLIER", "ToInstant under GAP_END", "ToInstantKept");
        parent <- Seq(classOf[IntArith], classOf[Compare])) {
      assert(drawn.exists { case (z, above) => conversion(z) == rule && above.contains(parent) },
        s"no $rule under ${parent.getSimpleName}")
    }
    val conversions = Set("ToLocal", "ToInstant", "ToInstantKept")
    assert(drawn.map(_._1.getClass.getSimpleName).toSet == conversions)
    val overSums = drawn.map(_._1).filter(_.operand.isInstanceOf[IntArith])
    assert(overSums.map(_.getClass.getSimpleName).toSet == conversions,
      "no such conversion of a column plus a literal")
    val committed = (0 until 2000).flatMap(k =>
      VarkaIrGrammar.drawShape(VarkaIrGrammar.shapeRandom(fuzzSeed, k)).roots.asScala ++
        VarkaIrGrammar.drawLongShape(VarkaIrGrammar.shapeRandom(longFuzzSeed, k)).roots.asScala)
    assert(!committed.exists(r => zoned(r).nonEmpty), "a committed draw holds a zone node")
  }

  test("the nulling draw reaches a nulling range guard at both lanes, and the committed draws " +
      "hold none") {
    // Asserted rather than assumed, as the other generators' reach is: a guard is drawn in NULL
    // mode at each lane, with its two ends drawn apart inside the child's bound - never the
    // symmetric bound that contains it, which a failing guard takes - so that it fires, and the
    // committed draws never hold one.
    def nulling(roots: java.util.List[VarkaVectorIR]): Seq[GuardedRange] = {
      def walk(n: VarkaVectorIR): Seq[GuardedRange] = (n match {
        case g: GuardedRange if g.mode() == Overflow.NULL => Seq(g)
        case _ => Seq.empty
      }) ++ VarkaVectorIR.childrenOf(n).toSeq.flatMap(walk)
      roots.asScala.toSeq.flatMap(walk)
    }
    val draws = 0 until 2000
    val pinned = VarkaIrGrammar.NULLING_FUZZ_SEED
    val int = draws.flatMap(k => nulling(
      VarkaIrGrammar.drawNullingShape(VarkaIrGrammar.shapeRandom(pinned, k)).roots))
    val long = draws.flatMap(k => nulling(
      VarkaIrGrammar.drawNullingLongShape(VarkaIrGrammar.shapeRandom(pinned, k)).roots))
    assert(int.exists(_.laneType() == LaneType.INT), "no int-lane nulling guard was drawn")
    assert(long.exists(_.laneType() == LaneType.LONG), "no long-lane nulling guard was drawn")
    assert((int ++ long).exists(g => g.lo() != -g.hi()),
      "every nulling guard was drawn with the symmetric bound of its child")
    val committed = draws.flatMap(k =>
      nulling(VarkaIrGrammar.drawShape(VarkaIrGrammar.shapeRandom(fuzzSeed, k)).roots) ++
        nulling(VarkaIrGrammar.drawLongShape(VarkaIrGrammar.shapeRandom(longFuzzSeed, k)).roots))
    assert(committed.isEmpty, s"a committed draw holds a nulling guard: ${committed.headOption}")
  }

  test(s"random trees converting to a floating lane match the reference evaluator (seed " +
      s"$floatingCastSeed, $iterations iterations)") {
    val ran = only match {
      case Some(k) => Seq(runOneFloatingCast(k))
      case None => (0 until iterations).map(runOneFloatingCast)
    }
    // The plan refuses only a bigint conversion at the unknown emit level: most draws run.
    assert(only.isDefined || ran.count(identity) > iterations / 2,
      s"only ${ran.count(identity)} of $iterations floating cast draws were emitted")
  }

  test("the floating cast generator reaches every conversion, both drives of each width and a " +
      "32-bit root of a 64-bit kernel") {
    val conversions = scala.collection.mutable.Set.empty[String]
    val drives = scala.collection.mutable.Set.empty[LaneType]
    var lowHalfRoot = false
    val crossings = scala.collection.mutable.Set.empty[String]
    def walk(n: VarkaVectorIR): Unit = {
      n match {
        case c: ConvertLane => conversions += s"${c.child().laneType()}->${c.target()}"
        case x: CrossLane => crossings += s"${x.child().laneType()}->${x.lane()}"
        case _ =>
      }
      VarkaVectorIR.childrenOf(n).foreach(walk)
    }
    for (k <- 0 until 4000) {
      val roots = VarkaIrGrammar.drawFloatingCastShape(
        VarkaIrGrammar.shapeRandom(floatingCastSeed, k))
      roots.asScala.foreach(walk)
      val drive = VarkaKernelPlan.emissionLane(roots.get(0), VarkaEmitOptions.DEFAULTS)
      drives += drive
      if (drive.bits() == 64 && roots.asScala.exists(_.laneType().bits() == 32)) {
        lowHalfRoot = true
      }
    }
    val wanted = Set("INT->FLOAT", "INT->DOUBLE", "LONG->FLOAT", "LONG->DOUBLE",
      "FLOAT->DOUBLE", "DOUBLE->FLOAT", "FLOAT->INT", "DOUBLE->INT", "FLOAT->LONG",
      "DOUBLE->LONG")
    assert((wanted -- conversions).isEmpty, s"never drawn: ${(wanted -- conversions).toSeq}")
    assert(Set(LaneType.INT, LaneType.FLOAT, LaneType.LONG, LaneType.DOUBLE).subsetOf(drives),
      s"drives drawn: $drives")
    assert(lowHalfRoot, "no 32-bit root of a 64-bit kernel was drawn")
    // A crossing in each direction between the widths, and one between two lanes of one width.
    assert(crossings.exists(c => c == "DOUBLE->INT" || c == "FLOAT->LONG"), s"crossed: $crossings")
    assert(crossings.exists(c => c == "INT->DOUBLE" || c == "LONG->FLOAT"), s"crossed: $crossings")
    assert(crossings.exists(c => c == "INT->FLOAT" || c == "LONG->DOUBLE"), s"crossed: $crossings")
  }

  test("the nulling draw reaches the null leaf at both lanes and at each of its positions, and " +
      "the committed draws hold none") {
    // The null of a choice (VARKA-333), drawn in the nulling draw only, so that the corpora
    // `emitted_bytes.json` pins do not move: reached at each lane, as a choice's ELSE and its
    // THEN, as an operand of greatest and least, and twice in one tree, where CSE leaves the two
    // equal leaves unshared and the walk emits each; never committed.
    def nulls(roots: java.util.List[VarkaVectorIR]): Seq[VarkaLeafNodes.NullValue] = {
      def walk(n: VarkaVectorIR): Seq[VarkaLeafNodes.NullValue] = (n match {
        case v: VarkaLeafNodes.NullValue => Seq(v)
        case _ => Seq.empty
      }) ++ VarkaVectorIR.childrenOf(n).toSeq.flatMap(walk)
      roots.asScala.toSeq.flatMap(walk)
    }
    // The parents of the null leaves in one tree, by the position the leaf holds.
    def positions(root: VarkaVectorIR): Seq[String] = {
      val isNull = (n: VarkaVectorIR) => n.isInstanceOf[VarkaLeafNodes.NullValue]
      (root match {
        case n: IfElse if isNull(n.elseNode()) => Seq("else")
        case n: IfElse if isNull(n.thenNode()) => Seq("then")
        case n: Greatest if isNull(n.left()) || isNull(n.right()) => Seq("pick")
        case n: Least if isNull(n.left()) || isNull(n.right()) => Seq("pick")
        case _ => Seq.empty
      }) ++ VarkaVectorIR.childrenOf(root).toSeq.flatMap(positions)
    }
    val draws = 0 until 2000
    val pinned = VarkaIrGrammar.NULLING_FUZZ_SEED
    val trees = draws.flatMap(k =>
      VarkaIrGrammar.drawNullingShape(VarkaIrGrammar.shapeRandom(pinned, k)).roots
        .asScala ++
        VarkaIrGrammar.drawNullingLongShape(VarkaIrGrammar.shapeRandom(pinned, k)).roots
          .asScala)
    val drawn = nulls(trees.asJava)
    assert(drawn.exists(_.lane() == LaneType.INT), "no int-lane null leaf was drawn")
    assert(drawn.exists(_.lane() == LaneType.LONG), "no long-lane null leaf was drawn")
    val reached = trees.flatMap(positions).toSet
    assert(reached === Set("else", "then", "pick"), s"the null leaf's positions reached: $reached")
    assert(trees.exists(t => nulls(java.util.List.of(t)).size >= 2),
      "no tree holds the null leaf twice")
    val committed = draws.flatMap(k =>
      nulls(VarkaIrGrammar.drawShape(VarkaIrGrammar.shapeRandom(fuzzSeed, k)).roots) ++
        nulls(VarkaIrGrammar.drawLongShape(VarkaIrGrammar.shapeRandom(longFuzzSeed, k)).roots))
    assert(committed.isEmpty, s"a committed draw holds a null leaf: ${committed.headOption}")
  }

  test("the mixed-lane generator reaches both conversions, the calendar under a widening, " +
      "add_months and a narrowing below another node") {
    // The node types the third corpus exists for, asserted rather than assumed, as the two
    // single-lane generators' reach is above. `AddMonths` is among them: the int branch draws it
    // over int columns, and in this corpus's kernels of both lanes it runs at the int species of
    // the long species' width.
    val seen = scala.collection.mutable.Set.empty[String]
    var narrowBelow = false
    def walk(n: VarkaVectorIR, underWiden: Boolean): Unit = {
      seen += n.getClass.getSimpleName
      if (underWiden && VarkaEmitBudget.isChrono(n)) seen += "calendar under a widening"
      VarkaVectorIR.childrenOf(n).foreach { child =>
        if (child.isInstanceOf[NarrowLane]) narrowBelow = true
        walk(child, underWiden || n.isInstanceOf[WidenLane])
      }
    }
    for (k <- 0 until 20000) {
      VarkaIrGrammar.drawMixedShape(VarkaIrGrammar.shapeRandom(VarkaIrGrammar.MIXED_FUZZ_SEED, k))
        .roots.asScala
        .foreach(walk(_, underWiden = false))
    }
    val wanted = Set("WidenLane", "NarrowLane", "GuardedRange", "calendar under a widening",
      "IfElse", "Compare", "ConstDivide", "IntArith", "Greatest", "Least", "AddMonths")
    assert((wanted -- seen).isEmpty, s"never drawn: ${(wanted -- seen).toSeq.sorted}")
    assert(narrowBelow, "no narrowing below another node was drawn")
  }

  // ---------------------------------------------------------------------------------------------
  // What the emitter reached, and steering toward what it has not (VARKA-280).
  // ---------------------------------------------------------------------------------------------

  /** The steering A/B's emissions per arm: `-Dvarka.fuzz.steer`, the main tests' by default. */
  private val steerBudget = sys.props.get("varka.fuzz.steer").map(_.toInt).getOrElse(iterations)
  /** Whether the A/B runs: it is opt-in, since its verdict kept steering out (`VARKA-280.md` 9). */
  private val steerRequested =
    sys.props.contains("varka.fuzz.steer") || sys.props.contains("varka.fuzz.steerSeeds")

  /** The seeds the A/B runs at: `-Dvarka.fuzz.steerSeeds=a,b,...`, the suite's two by default. */
  private val steerSeeds: Seq[(Long, Long)] = sys.props.get("varka.fuzz.steerSeeds")
    .map(_.split(',').toSeq.map(_.trim.toLong).map(s => (s, s))).getOrElse(Seq((seed, longSeed)))

  /**
   * QPG's question asked of the emitter: does steering toward unseen mechanisms reach more of
   * them than the plain draws, for the same number of emissions? Emission only - the mechanisms
   * are compile-time facts - so the arms run in seconds and nothing is compared with the
   * reference evaluator here. The plain arm emits draws 0 to n-1 of each lane; each steered arm
   * spends about half its steps mutating cases it kept (`VarkaSteering`), one keeping a case that
   * reached a new set of mechanisms, the other one that reached a rare mechanism. Each arm prints
   * one `A/B` line for the tally in `VARKA-280.md` 9 and, per mechanism, the emission that first
   * reached it. Reported, not asserted: the verdict is the plan's, and the numbers move with the
   * grammar and the emitter. Opt-in, about 13 seconds at the defaults in a fresh JVM: the A/B kept
   * steering out of the fuzzer (`VARKA-280.md` 9), so no gate pays for it.
   */
  test(s"steering toward unseen mechanisms against the plain draws, emission only " +
      s"(opt-in: -Dvarka.fuzz.steer=<n> or -Dvarka.fuzz.steerSeeds=<a,b,...>; VARKA-280)") {
    assume(steerRequested, "opt-in: set -Dvarka.fuzz.steer or -Dvarka.fuzz.steerSeeds")
    for ((intSeed, laneLongSeed) <- steerSeeds) {
      val lanes: Seq[(String, Long, Int => VarkaFuzzCase)] = Seq(
        ("int", intSeed, k => drawInt(k, intSeed)),
        ("long", laneLongSeed, k => drawLong(k, laneLongSeed)))
      for ((lane, laneSeed, draw) <- lanes) {
        def arm(name: String)(run: (VarkaEmitTrace, VarkaEmitReach) => Unit): VarkaEmitReach = {
          val trace = new VarkaEmitTrace
          val reach = VarkaEmitReach.attach(trace, s"$lane $name")
          run(trace, reach)
          reach
        }
        val arms = Seq(
          arm("plain")((t, _) => VarkaSteering.unsteered(steerBudget, k => draw(k), t)),
          arm("steered by new set")((t, r) => VarkaSteering.steered(steerBudget, laneSeed,
            k => draw(k), t, r, VarkaSteering.Keep.NEW_SET)),
          arm("steered by rare mechanism")((t, r) => VarkaSteering.steered(steerBudget,
            laneSeed, k => draw(k), t, r, VarkaSteering.Keep.RARE_MECHANISM)))
        // The mechanisms every arm reached, whose first emissions compare arm against arm.
        val common = VarkaEmitMechanism.values.toSeq.filter(m => arms.forall(_.firstAt(m) > 0))
        for (r <- arms) {
          val firsts = common.map(r.firstAt).sorted
          val median = if (firsts.isEmpty) -1 else firsts(firsts.size / 2)
          val armName = r.name.stripPrefix(lane + " ").replace(' ', '-')
          info(s"A/B lane=$lane seed=$laneSeed arm=$armName emissions=${r.emissions} " +
            s"mechanisms=${VarkaEmitMechanism.values.length - r.neverReached.size} " +
            s"sets=${r.distinctSets} plans=${r.distinctPlans} medianFirst=$median " +
            s"never=${r.neverReached.asScala.mkString(",")}")
        }
        info(s"  first reached (" + arms.map(_.name).mkString(" / ") + "): " +
          VarkaEmitMechanism.values.toSeq.filter(m => arms.exists(_.firstAt(m) > 0)).map { m =>
            m.name + " " + arms.map(r => if (r.firstAt(m) < 0) "-" else r.firstAt(m).toString)
              .mkString("/")
          }.mkString(", "))
      }
    }
  }

  /** Prints what a test's emissions reached and keeps the report for the dump. */
  private def reportReach(reach: VarkaEmitReach): Unit = {
    reach.lines.asScala.foreach(info(_))
    reachReports += reach
  }

  /**
   * The reports of the tests that ran, written as markdown where `VARKA_REACH_DUMP` names a
   * directory: `VARKA_REACH_DUMP=$PWD/sql/varka/coverage/reach build/sbt 'catalyst/testOnly
   * *VarkaIrFuzzSuite'` regenerates the committed one, which row 265 reads. An absolute path,
   * since the test JVM's working directory is the module's.
   */
  override def afterAll(): Unit = {
    try {
      // scalastyle:off println
      if (VarkaMatrixRuns.CONFIG.nonEmpty) println(matrixReach.line(getClass.getSimpleName))
      // scalastyle:on println
      if (reachReports.nonEmpty) {
        val provenance = s"Generated by `VarkaIrFuzzSuite` with `VARKA_REACH_DUMP` set " +
          s"(VARKA-280): seed $seed (int lane) and $longSeed (long lane), $iterations " +
          s"iterations a lane, $wideIterations wide compositions and any drawn after them for " +
          s"a size mechanism they missed, the narrow sequences at seeds $byteSeed (byte) and " +
          s"$shortSeed (short), $narrowIterations draws each, options drawn over " +
          (if (VarkaMatrix.base.isDefault) "the defaults" else VarkaMatrix.base.canonical()) +
          ". A draw's emissions include its variants' and a declined form's retry without the " +
          "budget. Do not edit; regenerate with `VARKA_REACH_DUMP=$PWD/sql/varka/coverage/reach " +
          "build/sbt 'catalyst/testOnly *VarkaIrFuzzSuite'`."
        VarkaEmitReach.dump("VarkaIrFuzzSuite.md", "What the IR fuzzer's emissions reached",
          provenance, reachReports.asJava).ifPresent(p => logInfo(s"reach report written to $p"))
      }
    } finally {
      super.afterAll()
    }
  }

  /**
   * The shapes skipped as past the class-file cap, reported and bounded: the night that found
   * them saw one in three hundred thousand trees per lane, so a run that skips more than a few
   * per thousand has either a heavier grammar or an emitter that declines where it should
   * build, and neither may pass quietly.
   */
  private def reportSkipped(): Unit = {
    info(s"size control over the run: ${randomTrace.builds} builds, " +
      s"${randomTrace.byteRegroups} regroups on bytes, ${randomTrace.siteSplits} call-site " +
      s"splits, ${randomTrace.siteRollbacks} rolled back, ${randomTrace.stageSplits} stage " +
      s"splits, ${randomTrace.fallbacks()} grouping switches dropped")
    if (!variantCounts.isEmpty) {
      info("variants of passing draws (compared/declined/skipped): " +
        VarkaVariants.Kind.values.toSeq.map { k =>
          val n = Seq("compared", "declined", "skipped")
            .map(o => Option(variantCounts.get(s"${k.label} $o")).map(_.get).getOrElse(0))
          s"${k.label} ${n.mkString("/")}"
        }.mkString(", "))
      variantCounts.clear()
    }
    val pastTheOpCap = skippedPastTheOpCap.getAndSet(0)
    if (pastTheOpCap > 0) {
      info(s"$pastTheOpCap variant(s) grown past the cap of the emitter's form without a " +
        "budget, with no smaller form of the variant to take, and declined by that form: " +
        "skipped (VARKA-323)")
    }
    val skipped = skippedPastTheCap.getAndSet(0)
    if (skipped > 0) {
      info(s"$skipped shape(s) past the class-file cap on a method in every form the emitter " +
        "has: declined, and skipped (VARKA-219)")
    }
    assert(skipped <= 2 + iterations / 1000,
      s"$skipped shapes skipped as past the class-file cap in $iterations iterations")
  }
}
