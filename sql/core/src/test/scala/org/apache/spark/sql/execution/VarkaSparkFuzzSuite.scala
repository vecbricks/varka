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

package org.apache.spark.sql.execution

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.Duration

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._
import scala.util.Random

import org.scalactic.source.Position
import org.scalatest.Tag

import org.apache.spark.sql.DataFrame
import org.apache.spark.sql.catalyst.expressions.Cast
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaCatalystGrammar,
  VarkaCoverageRows, VarkaFuzzTypes, VarkaJitEvidence, VarkaKernelWarmth, VarkaKernelWarmup,
  VarkaMemoryViolation, VarkaShapeCache, VarkaTestWatchdog, VarkaTypeId}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm
import org.apache.spark.sql.catalyst.plans.logical.Filter
import org.apache.spark.sql.catalyst.trees.TreePattern.CURRENT_LIKE
import org.apache.spark.sql.execution.VarkaSparkFuzz._
import org.apache.spark.sql.internal.SQLConf

/**
 * Random compositions of the coverage table's rows over random data, run with Varka off and on,
 * ANSI off and on, the answers compared (VARKA-262); half the compositions add nested trees of
 * neighbouring types from `VarkaCatalystGrammar` (VARKA-298, `-Dvarka.sparkfuzz.nested=false`
 * leaves them out). A disagreement is shrunk, written as a
 * reproducer under `target/varka-sparkfuzz/`, and fails the test with the reproducer in its
 * message; `sql/varka/fuzz/spark/` is where a reviewed one is kept.
 *
 * Budget: `-Dvarka.sparkfuzz.iterations` (default 200: about 85 s on the laptop and 215 to 270 s
 * on a fast four-core runner) and `-Dvarka.sparkfuzz.seed`; `-Dvarka.sparkfuzz.only=<iteration>`
 * replays one, and `-Dvarka.sparkfuzz.maxFailures` (default 3) is how many disagreements stop
 * the run, which a census of what a seed finds raises so that a known one does not end it early.
 * Every `partitionEvery`th composition with a filter also checks the
 * ternary partition on both engines. The planted-rollback test draws from a seed of its own,
 * `-Dvarka.sparkfuzz.plantedSeed`, so a run at another seed does not move it (VARKA-309).
 *
 * A composition in which a query raised is compared again where no task races another, so that
 * the verdict does not depend on which of two raising partitions failed first (VARKA-381): over
 * its rows as one partition by default, or over each row alone with
 * `-Dvarka.sparkfuzz.errorRerun=eachRow` (`VarkaErrorRerun`).
 *
 * The shared sessions turn the kernel warm-up off, so the main test's kernels serve a shape's
 * first batch, interpreted. The warmed arm (VARKA-327) turns it on, as production runs: each
 * composition's first query on the row path while its kernel compiles, the next ones on the
 * kernel, then the kernel over other data, every run against the row engine. Its budget is
 * `-Dvarka.sparkfuzz.warmupIterations` (default 8, about ten seconds).
 *
 * Where the run turns `checkIntOverflow` off, a composition whose kernels read the option runs
 * with it pinned on (`pinnedOptions`), so this suite does not exercise the unchecked lowering of
 * those kernels; `VarkaCoverageHarnessSuite` covers that lowering under the matrix.
 */
class VarkaSparkFuzzSuite extends VarkaSparkDifferential {

  // The main test draws 200 compositions, which takes 215 to 270 s on a fast four-core runner and
  // 534 to 993 s across the sql shard's runs, a spread of 2x with the runner's speed: twenty
  // minutes cut it on a slow one (VARKA-769). Forty leaves 2.4x over the slowest green run, for
  // every test of the suite and above any lower setting, as row 744's twenty did. Two caps
  // govern a test and both move: this watchdog, and `SparkFunSuite`'s `failAfter`, which
  // reads `spark.test.timeout` as a test is registered. A longer run that raises the properties,
  // as the nightly's 5,000-draw step does, keeps the window it asks for (VARKA-744).
  // A def, so that a test a parent registers during construction reads it too.
  private def capMinutes: Long = 40L

  override protected def watchdogMinutes: Long = math.max(capMinutes, super.watchdogMinutes)

  override protected def test(testName: String, testTags: Tag*)(testBody: => Any)
      (implicit pos: Position): Unit = {
    // One minute above the watchdog, so that a hang ends in its report of every thread's stack.
    VarkaTestWatchdog.withSparkTimeoutAtLeast(watchdogMinutes + 1) {
      super.test(testName, testTags: _*)(testBody)
    }
  }

  private lazy val rows: Seq[CoverageRow] =
    coverageRows(getWorkspaceFilePath("sql", "varka", "coverage.json").toFile)

  /** The projections of the zone family, by their text (VARKA-684). */
  private lazy val zoneOutputs: Set[String] =
    rows.filter(r => r.zoned && r.form == "projection").map(_.executable).toSet

  private val seed = sys.props.get("varka.sparkfuzz.seed").map(_.toLong).getOrElse(20261008L)
  private val iterations = sys.props.get("varka.sparkfuzz.iterations").map(_.toInt).getOrElse(200)
  private val onlyIteration = sys.props.get("varka.sparkfuzz.only").map(_.toInt)
  private val maxFailures = sys.props.get("varka.sparkfuzz.maxFailures").map(_.toInt).getOrElse(3)
  // Every output of a composition forced in turn, where the default forces one (VARKA-296).
  private val forceAll = sys.props.get("varka.sparkfuzz.forceAll").contains("true")
  private val partitionEvery = 4
  /**
   * The planted-rollback test's own seed. A planted bug fails only a composition whose shape
   * reaches the code it breaks, so a run's seed decides whether the first three hundred
   * compositions hold one; at seed 1 none did (VARKA-309). A check that a planted bug is caught
   * needs one composition that reaches it, not the run's variety, so it keeps one seed.
   */
  private val plantedSeed =
    sys.props.get("varka.sparkfuzz.plantedSeed").map(_.toLong).getOrElse(20261008L)
  private var firstFailure: Option[Int] = None

  /**
   * The warmed arm's budget (VARKA-327): compositions run with the kernel warm-up on, each
   * waiting out at least one warm-up, so seconds apiece where the main test's take milliseconds.
   * `-Dvarka.sparkfuzz.warmupOnly=<iteration>` replays one,
   * `-Dvarka.sparkfuzz.warmupSet=<i,j,k>` replays those, in that order, in one JVM (a prefix
   * with compositions left out, to find which earlier ones a later release depends on),
   * `-Dvarka.sparkfuzz.warmupShow=true` reports each composition's outputs and filter, and
   * `-Dvarka.sparkfuzz.jitEvidence=false` runs without the JIT recording a release reports.
   */
  private val warmupIterations =
    sys.props.get("varka.sparkfuzz.warmupIterations").map(_.toInt).getOrElse(8)
  private val warmupOnly = sys.props.get("varka.sparkfuzz.warmupOnly").map(_.toInt)
  private val warmupShow = sys.props.get("varka.sparkfuzz.warmupShow").contains("true")
  private val warmupSet =
    sys.props.get("varka.sparkfuzz.warmupSet").map(_.split(',').map(_.trim.toInt).toSeq)
  private val warmupJitEvidence = !sys.props.get("varka.sparkfuzz.jitEvidence").contains("false")
  /**
   * The warm-up's deadline in the warmed arm, `-Dvarka.sparkfuzz.warmupDeadlineSeconds`: ten
   * seconds against production's sixty, because about one warm-up in fifteen waits it out
   * (VARKA-327.md 2), while a small kernel that does compile gets its verdict in under a second.
   */
  private val warmupDeadline =
    sys.props.get("varka.sparkfuzz.warmupDeadlineSeconds").map(_.toInt).getOrElse(10)

  private def kindOf(c: Case, partitions: Boolean, forces: Seq[Int]): Option[String] =
    withSessionZone(c.zone)(disagreement(
      c.fixture, c.select, c.where, c.ansi, partitions, c.pivot.map(rowText), forces))

  /**
   * The outputs a composition forces: one, chosen by the iteration, or every one. A composition of
   * one output forces none: with its only output declined the plan keeps no Varka node, so the
   * plan cannot prove the force moved anything.
   */
  private def forcesOf(c: Case, it: Int): Seq[Int] =
    if (c.outputs.size < 2) Nil
    else if (forceAll) c.outputs.indices
    else Seq(it % c.outputs.size)

  /** Whether the run's options turn the int overflow check off, as a matrix configuration does. */
  private def overflowUnchecked: Boolean =
    !VarkaColumnarToRowExec.currentEmitOptions.checkIntOverflow

  /**
   * The options `c` runs under, laid over the run's own (`pinnedOptions`): the int overflow check
   * pinned on where the run turns it off and a kernel of `c` over its fixture or any of `over`
   * reads it, and nothing otherwise. The row engine is not affected, so every disagreement either
   * way is a finding. Decided under the run's own options, never inside a pin, where it is None.
   */
  private def optionsOf(c: Case, over: Seq[String] = Nil): Option[String] =
    withSessionZone(c.zone)((c.fixture +: over).iterator
      .flatMap(f => pinnedOptions(f, c.select, c.where, c.ansi)).nextOption())

  /**
   * How many compositions ran with the check pinned on and how many under the configuration's own
   * options, where the run turns the check off; one test's tally.
   */
  private class Pins {
    var pinned = 0
    var unchecked = 0

    /** `c`'s options over its fixture and `over`, counted. */
    def of(c: Case, over: Seq[String] = Nil): Option[String] = {
      val options = optionsOf(c, over)
      if (overflowUnchecked) {
        if (options.isDefined) pinned += 1 else unchecked += 1
      }
      options
    }

    def summary: String = s"with checkIntOverflow off: $pinned compositions ran with it pinned " +
      s"on, as a kernel of theirs reads it, and $unchecked under the configuration's own options"
  }

  /**
   * The failure text of composition `it`, which showed `found` under `options`: the case shrunk,
   * each smaller candidate under its own options ([[optionsOf]]), since one may fuse checked
   * arithmetic `c` did not, its reproducer written under `target/varka-sparkfuzz/` with the
   * shrunk case's options and the label of the rerun (VARKA-545), and the label, the kind and the
   * reproducer in one message. The checks it runs are not counted in the census, and its note
   * names the error rerun's arm when it is not the default, which the replay then takes
   * (`VarkaErrorRerun.ofNote`). `seedOf` is the stream the case was drawn from, which a caller
   * replaying a composition of a seed other than the run's names; `tag` marks the reproducer's
   * note and file name, so a synthetic case does not overwrite a real one.
   */
  private def failureText(c: Case, it: Int, partitions: Boolean, found: String,
      options: Option[String] = None, seedOf: Long = seed, tag: String = ""): String = {
    // A kind may carry a prefix ("at two partitions only, "), so a forced one is found anywhere.
    def isForced(kind: String): Boolean = kindClass(kind).startsWith(forcedPrefix)
    val (kind, small) = withoutCounting {
      val (kind, start) = withEmitOptions(options) {
        // A forced disagreement is shrunk with the one output that shows it forced, so the
        // reproducer can name it; a forced kind that needs every force names none.
        val forced = if (!isForced(found)) c
          else c.copy(force = c.force.orElse(
            forcesOf(c, it).find(k => kindOf(c, partitions, Seq(k)).isDefined)))
        val kind = kindOf(forced, partitions, forced.force.toSeq).getOrElse(found)
        // A kind that no longer needs the force (the first run's was not repeatable) keeps none,
        // so the reproducer does not name a force its kind does not depend on.
        (kind, if (isForced(kind)) forced else forced.copy(force = None))
      }
      (kind, shrink(start, kind,
        x => withEmitOptions(optionsOf(x))(kindOf(x, partitions, x.force.toSeq))))
    }
    val smallOptions = withoutCounting(optionsOf(small))
    val label = labelOf(
      () => withEmitOptions(smallOptions)(kindOf(small, partitions, small.force.toSeq)), kind)
    val text = render(Reproducer("regression",
      s"seed $seedOf iteration $it${errorRerun.noteSuffix}${if (tag.isEmpty) "" else s", $tag"}",
      small.ansi, kind, small.select, small.where, small.fixture, small.pivot.map(rowText),
      small.force, smallOptions, Some(label.name), small.zone))
    val dir = getWorkspaceFilePath("sql", "core", "target", "varka-sparkfuzz")
    Files.createDirectories(dir)
    val file = dir.resolve(s"$seedOf-$it${if (tag.isEmpty) "" else s"-$tag"}.sql")
    Files.write(file, text.getBytes(StandardCharsets.UTF_8))
    val under = smallOptions.map(o => s", with $o").getOrElse("")
    s"[$label] $kind (seed $seedOf, iteration $it$under), reproducer written to $file:\n$text"
  }

  test(s"random compositions agree with the row engine (seed $seed, $iterations of them)") {
    val failures = scala.collection.mutable.ArrayBuffer.empty[String]
    val pool = scala.collection.mutable.TreeMap.empty[String, (Int, Int)]
    // The compositions with nested trees (VARKA-298), those of them that errored on both sides,
    // and those that disagreed.
    var nested = 0
    var nestedErrored = 0
    var nestedFailed = 0
    // Per zone (VARKA-684): its compositions, its zone compositions, and those of them with an
    // output of the zone family in a kernel that declined no batch.
    val zones = scala.collection.mutable.TreeMap.empty[String, (Int, Int, Int)]
    val pins = new Pins
    // The counters are the suite's, so this test's share is what they gained during it.
    val (comparedBefore, fusedBefore) = (compared, fused)
    val range = onlyIteration.map(k => k to k).getOrElse(0 until iterations)
    for (it <- range if failures.size < maxFailures) {
      val c = rectify(draw(rows, seed, it))
      val partitions = it % partitionEvery == 0
      val options = pins.of(c)
      val errorsBefore = bothErrored
      val (servedBefore, declinedBefore) = (servedBatches, declinedBatches)
      kernelOutputNames.clear()
      val result = withEmitOptions(options)(kindOf(c, partitions, forcesOf(c, it)))
      val onKernel = servedBatches > servedBefore && declinedBatches == declinedBefore &&
        c.outputs.indices.exists(k => zoneOutputs(c.outputs(k)) && kernelOutputNames(s"c$k"))
      c.zone.foreach { z =>
        val (all, own, served) = zones.getOrElse(z, (0, 0, 0))
        val isOwn = zoneComposition(c, it)
        zones(z) = (all + 1, own + (if (isOwn) 1 else 0),
          served + (if (isOwn && onKernel) 1 else 0))
      }
      val key = (if (it % 2 == 0) "safe" else "full") + (if (c.ansi) " ANSI on" else " ANSI off")
      pool(key) = pool.getOrElse(key, (0, 0)) match {
        case (n, e) => (n + 1, e + (if (bothErrored > errorsBefore) 1 else 0))
      }
      if (c.trees.nonEmpty) {
        nested += 1
        if (bothErrored > errorsBefore) nestedErrored += 1
        if (result.isDefined) nestedFailed += 1
      }
      result.foreach { found =>
        if (firstFailure.isEmpty) firstFailure = Some(it)
        failures += failureText(c, it, partitions, found, options)
      }
    }
    info(s"compared $compared, fused $fused, both errored $bothErrored")
    if (overflowUnchecked) info(pins.summary)
    pool.foreach { case (k, (n, e)) => info(s"  $k: $n compositions, $e errored on both sides") }
    info(s"  with nested trees: $nested compositions, $nestedErrored errored on both sides, " +
      s"$nestedFailed disagreed")
    zones.foreach { case (z, (all, own, served)) =>
      info(s"  $z: $all compositions, $own with an added zone row, $served of them with one on " +
        "a kernel")
    }
    val (zoned, zonedServed) = (zones.values.map(_._2).sum, zones.values.map(_._3).sum)
    // A zone that only declines tests nothing. A run that sets a form of fewer steps than a year's
    // changes need declines by design, so the share is asked of the default alone.
    if (zoned >= 20 && VarkaColumnarToRowExec.currentEmitOptions.zoneForm == ZoneForm.LADDER) {
      assert(zonedServed * 4 >= zoned,
        s"kernels served $zonedServed of $zoned compositions with an added zone row")
    }
    val again = errorRerun match {
      case VarkaErrorRerun.ONE_PARTITION => "over one partition"
      case VarkaErrorRerun.EACH_ROW => "over one partition, then row by row"
    }
    info(s"  compared again because a query raised: $comparedAgain, $again; of them, " +
      s"$twoPartitionsOnly differed at two partitions only")
    errorCensus.foreach(l => info(s"  raised: $l"))
    // A run that compared nothing, or fused nothing, would pass with no case checked. A replay
    // of one iteration may fuse nothing, so only a run of several is held to the second.
    val (ownCompared, ownFused) = (compared - comparedBefore, fused - fusedBefore)
    assert(ownCompared > 0 && (ownFused > 0 || range.size == 1),
      s"this test compared $ownCompared, fused $ownFused")
    // A warning, not a failure: which conditions a bounded run meets moves with the coverage
    // table, and a failure here would blame a pull request that only added a row (VARKA-319.md 5).
    unusedExpectedErrors.foreach(e => info(s"  expected error never raised in this run: $e"))
    info(s"filters returning a row: $filteredNonEmpty of $filtered, with a pivot " +
      s"$pivotFilteredNonEmpty of $pivotFiltered")
    info(s"outputs forced to decline: $forcedRuns, of which $forcedApplied changed the plan")
    // A force that silently stopped moving the plan would compare nothing. One that lands on an
    // output already residual (the one-lane rule) or in a plan with no Varka project node moves
    // nothing, which leaves well over a quarter that do.
    if (forcedRuns >= 50) {
      assert(forcedApplied * 4 >= forcedRuns,
        s"only $forcedApplied of $forcedRuns forced outputs changed the plan")
    }
    info(s"first disagreement at iteration ${firstFailure.getOrElse("none")}")
    // A pin that took every composition would leave the configuration nothing to test. About half
    // the compositions hold no checked arithmetic, so a fifth is far from the edge.
    if (overflowUnchecked && pins.pinned + pins.unchecked >= 50) {
      assert(pins.unchecked * 5 >= pins.pinned + pins.unchecked,
        s"only ${pins.unchecked} of ${pins.pinned + pins.unchecked} compositions ran with " +
          "checkIntOverflow off")
    }
    assert(failures.isEmpty, failures.mkString("\n"))
  }

  test(s"random compositions agree with the row engine on both sides of the warm-up handover " +
      s"(seed $seed, $warmupIterations of them)") {
    // The arm needs a JVM that warms kernels, as every JVM the suites run in does (VARKA-212).
    assume(VarkaKernelWarmup.canWarm(), "this JVM cannot warm kernels")
    val failures = scala.collection.mutable.ArrayBuffer.empty[String]
    val verdicts = scala.collection.mutable.TreeMap.empty[String, Int]
    var releasedEarly = 0
    val pins = new Pins
    val counts = new WarmedCounts
    val range: Seq[Int] =
      warmupSet.orElse(warmupOnly.map(Seq(_))).getOrElse(0 until warmupIterations)
    var evidence = if (warmupJitEvidence) Some(VarkaJitEvidence.start()) else None
    try withWarmupDeadline(warmupDeadline) {
      for (it <- range if failures.size < 3) {
        // The coverage rows alone: the nested trees meet the bug of VARKA-298.md 9.2 (row 380).
        val c = rectify(drawRows(rows, seed, it))
        if (warmupShow) {
          info(s"iteration $it: outputs ${c.outputs}, filter ${c.conjuncts.map(_.sql)} ${c.op}")
        }
        val later = laterData(c, new Random(~seed * 31L + it), safe = it % 2 == 0,
          wide = (it / 2) % 2 == 1, own = new Random(seed * 31L + it))
        // Decided over every fixture the replays run, the other data too, so the pin does not
        // depend on which data the kernel first met.
        val options = pins.of(c, Seq(fixtureSql(later)))
        // Every composition starts from a cold shape, so that each one takes the handover.
        VarkaShapeCache.invalidateAll()
        val before = VarkaKernelWarmup.recentOutcomes().asScala.toSet
        val result = withEmitOptions(options)(warmedDisagreement(c, later, counts))
        val outcomes = VarkaKernelWarmup.recentOutcomes().asScala.filterNot(before.contains)
        outcomes.foreach { o =>
          verdicts(o.state().toString) = verdicts.getOrElse(o.state().toString, 0) + 1
        }
        // The release of a kernel that still allocates, settled or at the deadline, is not a
        // failure here, only evidence for the open question of why a kernel misses its verdict
        // (VARKA-295): the JIT's state at the release and, when the recording runs, its account of
        // the kernel. The warm-up also releases a kernel with nothing to wait for, or one that
        // failed; those are counted, not reported.
        val (allocating, early) = outcomes.filter(_.state() == VarkaKernelWarmth.State.RELEASED)
          .partition(o => o.settled() ||
            o.queuedNanos() + o.runNanos() >= warmupDeadline * 1000000000L)
        releasedEarly += early.size
        allocating.zipWithIndex.foreach { case (o, n) =>
          // The recording is read once, for the composition's first release: reading it stops it,
          // and a new one would have missed every later release's warm-up.
          val account = evidence match {
            case Some(e) if n == 0 =>
              val text = e.summary(VarkaShapeCache.classNameFor(o.shapeHash()),
                "varka-kernel-warmup", Duration.ofSeconds(20))
              e.close()
              evidence = Some(VarkaJitEvidence.start())
              text
            case Some(_) => "JIT evidence read for this composition's first release"
            case None => "JIT evidence not recorded"
          }
          // In the test's report rather than the log, whose lines the test logger cuts short.
          // The JIT state is the last such release's, which this one is unless two were.
          info(s"iteration $it: a kernel was released without its verdict: $o; " +
            s"${VarkaKernelWarmup.lastReleaseJitState()}; $account")
        }
        result.foreach { kind =>
          // Not shrunk: each smaller case is a new shape and a new warm-up, seconds apiece. The
          // seed and iteration replay it exactly, the other data included.
          // A failure over the other data is stored with that data, and without the pivot,
          // which is a row of the first data and was not checked there.
          val overLater = kind.startsWith("over other data")
          // The warmed check as the label rerun repeats it (VARKA-545): cold, as the loop's call
          // started, since its kinds appear only after the handover to the kernel.
          val label = labelOf(() => {
            awaitWarmups()
            VarkaShapeCache.invalidateAll()
            withEmitOptions(options)(withWarmupDeadline(warmupDeadline)(
              warmedDisagreement(c, later, new WarmedCounts)))
          }, kind)
          // Status `warmed`: the replay suite replays with the warm-up off, where this case's
          // path is not taken, and fails on any status but its two, so a warmed reproducer
          // cannot be kept there and pass for the wrong reason.
          val text = render(Reproducer("warmed", s"seed $seed iteration $it, the warm-up on: " +
            s"-Dvarka.sparkfuzz.seed=$seed -Dvarka.sparkfuzz.warmupOnly=$it", c.ansi, kind,
            c.select, c.where, if (overLater) fixtureSql(later) else c.fixture,
            if (overLater) None else c.pivot.map(rowText), options = options,
            label = Some(label.name), zone = c.zone))
          val dir = getWorkspaceFilePath("sql", "core", "target", "varka-sparkfuzz")
          Files.createDirectories(dir)
          val file = dir.resolve(s"$seed-warmed-$it.sql")
          Files.write(file, text.getBytes(StandardCharsets.UTF_8))
          val under = options.map(o => s", with $o").getOrElse("")
          failures += s"[$label] $kind (seed $seed, iteration $it$under), reproducer written " +
            s"to $file:\n$text"
        }
      }
    } finally {
      evidence.foreach(_.close())
    }
    counts.summary.foreach(info(_))
    if (overflowUnchecked) info(pins.summary)
    info(s"warm-up verdicts: ${verdicts.map { case (k, n) => s"$k $n" }.mkString(", ")}, " +
      s"of the releases $releasedEarly before the deadline")
    // An arm whose shapes stopped reaching the kernel would compare the row engine with itself.
    // Three in four compositions hand over at two seeds (VARKA-327.md 2); the rest have no
    // Varka node, raise on both sides, or have every batch pruned, so half is far from the edge.
    if (counts.compositions >= 50) {
      assert(counts.handedOver * 2 >= counts.compositions,
        s"only ${counts.handedOver} of ${counts.compositions} compositions were handed over")
    }
    assert(failures.isEmpty, failures.mkString("\n"))
  }

  // ---- the expected-errors list (VARKA-319) -------------------------------------------------

  private def listOf(lines: String*): java.util.List[VarkaExpectedErrors.Entry] =
    VarkaExpectedErrors.parse(lines.mkString("\n"))

  /** A one-row case whose only output is `output`, over a non-null `i`. */
  private def oneRowCase(output: String, i: Int, ansi: Boolean): Case = {
    val row = draw(rows, seed, 1).data.head.updated(2, i.toString)
    Case(Vector(output), Vector.empty, "AND", Vector(row), ansi)
  }

  test("the committed expected-errors list has a reason per entry and names real things") {
    val list = VarkaExpectedErrors.entries().asScala.toSeq
    assert(list.nonEmpty)
    val families = coverageFamilies(getWorkspaceFilePath("sql", "varka", "coverage.json").toFile) +
      "fixture"
    list.foreach { e =>
      assert(e.reason().length > 20, s"${e.condition()}: the reason is missing or a word")
      assert(e.families().asScala.forall(families.contains),
        s"${e.condition()}: a family that is not in coverage.json: ${e.families()}")
      assert(org.apache.spark.SparkThrowableHelper.isValidErrorClass(e.condition()) ||
        scala.util.Try(org.apache.spark.util.Utils.classForName(e.condition())).isSuccess,
        s"${e.condition()} is neither a Spark error condition nor an exception class")
    }
    val keys = list.flatMap(e => e.modes().asScala.map(m => (e.condition(), m)))
      .groupBy(identity).filter(_._2.size > 1).keys
    assert(keys.isEmpty, s"entries that overlap in condition and mode: ${keys.mkString(", ")}")
  }

  test("an NTZ value moved past the long in a task is named by Math's overflow, not the job's") {
    // A hostile year-month interval (VARKA-339): Spark raises the bare long overflow, which
    // reaches the driver inside the job's failure; a range keeps the sum out of the optimizer.
    val query = "SELECT timestamp_ntz'2021-01-01 00:00:00' + " +
      "make_ym_interval(CAST(id AS INT) + 178956970, 0) AS v FROM range(1)"
    for (session <- Seq(spark, varkaSpark)) {
      assert(outcome(session, query) === Left("java.lang.ArithmeticException"), query)
    }
  }

  test("a raise is expected only from the side and under the mode its entry lists") {
    val list = listOf(
      "X\trow\tANSI\tfixture\ta reason",
      "Y\tboth\tLEGACY,ANSI\tfixture\ta reason")
    def raise(o: Outcome, engine: VarkaExpectedErrors.Side, ansi: Boolean): Option[String] =
      unexpectedRaise(o, engine, ansi, list)
    import VarkaExpectedErrors.Side._
    assert(raise(Left("X"), ROW, ansi = true).isEmpty)
    assert(raise(Left("X"), VARKA, ansi = true).exists(_.contains("X from Varka under ANSI")))
    assert(raise(Left("X"), ROW, ansi = false).exists(_.contains("X from the row engine")))
    assert(raise(Left("Y"), VARKA, ansi = false).isEmpty)
    assert(raise(Left("java.lang.ArithmeticException"), ROW, ansi = true).isDefined)
    assert(raise(Right(Seq("1")), ROW, ansi = true).isEmpty)
    assert(unexpectedError(Left("Y"), Left("Y"), ansi = true, list).isEmpty)
    assert(unexpectedError(Left("Y"), Left("Z"), ansi = true, list)
      .exists(_.contains("Z from Varka")))
    // A listed condition on one side only is no finding of the list's, and still a disagreement.
    assert(unexpectedError(Left("Y"), Right(Seq("1")), ansi = true, list).isEmpty)
    assert(difference(Left("Y"), Right(Seq("1"))).isDefined)
  }

  test("the partition check reports a raise the list does not allow, and ignores a listed one") {
    val list = listOf("Y\tboth\tANSI\tfixture\ta reason")
    def run(raised: String): String => Outcome =
      q => if (q.contains("IS NULL")) Left(raised) else Right(Seq("a"))
    def check(raised: String): Option[String] = partitionBroken("c", "p", run(raised),
      unexpectedRaise(_, VarkaExpectedErrors.Side.ROW, ansi = true, list))
    assert(check("Z").exists(_.contains("unexpected error condition Z")))
    assert(check("Y").isEmpty)
  }

  test("a condition on no entry fails the fuzzer's check, naming the condition and the case") {
    // An index past the array raises INVALID_ARRAY_INDEX_IN_ELEMENT_AT under ANSI on both
    // engines, which the list does not hold. (`i / 0`, the example here before VARKA-342, raises
    // DIVIDE_BY_ZERO, which the list now holds for the floating division.)
    val outOfBounds = "element_at(array(1, 2), i)"
    val planted = oneRowCase(outOfBounds, 5, ansi = true)
      .copy(outputs = Vector("year(d)", outOfBounds, "month(d)"))
    val found = kindOf(planted, partitions = false, Nil)
    assert(found.exists(k => k.contains("INVALID_ARRAY_INDEX_IN_ELEMENT_AT") &&
      k.contains("the row engine")), found)
    val text = failureText(planted, 999999, partitions = false, found.get)
    assert(text.contains("unexpected error condition INVALID_ARRAY_INDEX_IN_ELEMENT_AT"), text)
    assert(text.contains("iteration 999999") &&
      text.contains(s"-- select: $outOfBounds AS c0"), text)
  }

  test("a condition on the list passes the fuzzer's check") {
    // `make_date` with month 13 raises DATETIME_FIELD_OUT_OF_BOUNDS... under ANSI on both engines.
    val listed = oneRowCase("make_date(2021, i, 1)", 13, ansi = true)
    def seenCount: Int = errorsSeen.filter(_._1._1.startsWith("DATETIME_FIELD_OUT_OF_BOUNDS"))
      .values.sum
    val before = seenCount
    assert(kindOf(listed, partitions = true, Nil).isEmpty)
    assert(seenCount > before, "the case raised nothing, so it did not test a listed raise")
  }

  test("the draw includes every row of the table in every pass of the table's length") {
    val seen = scala.collection.mutable.Set.empty[String]
    for (it <- 0 until rows.size) {
      val c = draw(rows, seed, it)
      seen ++= c.outputs
      seen ++= c.conjuncts.map(_.sql)
    }
    assert(rows.map(_.executable).toSet.subsetOf(seen), "a row of the table was not drawn")
  }

  // Not looked for: a constant string cast to a date or a timestamp that reads the clock, as
  // 'today' or a time of day alone does. No row of the table has one.
  test("no row of the draw reads the current day, which two queries may see on two days") {
    assert(rows.map(_.sql).toSet.intersect(AtOneDay.keySet) == AtOneDay.keySet,
      "a row given one day has left the table")
    spark.sql(draw(rows, seed, 0).fixture).createOrReplaceTempView("fz")
    val clocked = rows.map(_.executable).filter { text =>
      spark.sql(s"SELECT $text AS c0 FROM fz").queryExecution.analyzed.expressions.exists(_.exists {
        case c: Cast => Cast.isTimeToTimestampNTZ(c.child.dataType, c.dataType) ||
          Cast.isTimeToTimestampLTZ(c.child.dataType, c.dataType)
        case e => e.containsPattern(CURRENT_LIKE)
      })
    }
    assert(clocked.isEmpty, clocked.mkString("; "))
  }

  test("the fixture builds for every drawn case, so no composition compares fixture errors") {
    // A view that raises while it is built (the cached one computes every column, the row engine
    // prunes the unused ones) makes the two sides raise whichever error their plan meets first.
    // The draw's hostile years must not overflow the year-month columns of the view (VARKA-372).
    val ansiKey = org.apache.spark.sql.internal.SQLConf.ANSI_ENABLED.key
    val zoneKey = SQLConf.SESSION_LOCAL_TIMEZONE.key
    for (it <- 0 until 600) {
      val c = draw(rows, seed, it)
      withSQLConf(ansiKey -> c.ansi.toString, zoneKey -> c.zone.get) {
        try {
          spark.sql(c.fixture).collect()
        } catch {
          case e: Throwable =>
            fail(s"the fixture of composition $it (ANSI ${c.ansi}) raised: ${e.getMessage}\n" +
              c.fixture, e)
        }
      }
    }
  }

  test("the fixture holds every column of coverage.json its draws read, at its type") {
    // Every column of the table is one of the fixture's, at its type.
    val wanted =
      VarkaCoverageRows.columns(getWorkspaceFilePath("sql", "varka", "coverage.json"))
    val schema =
      spark.sql(fixtureSql(drawData(new Random(495), 1, safe = true, None, new Random(496)))).schema
    wanted.foreach { a =>
      assert(schema.find(_.name == a.name).map(_.dataType) === Some(a.dataType),
        s"fixture.${a.name}")
    }
    // The count guards the loop: one that read no columns would pass it.
    assert(wanted.size === 63, s"${wanted.map(_.name).mkString(" ")}: the columns the table " +
      "names changed; update the count with them")
  }

  test("each column the fuzz descriptor puts in the fixture is one of the view's, of its type") {
    // `VarkaFuzzTypes`' Spark sites name the view's output columns; a name the view only reads
    // from `VALUES` (the month and year counts) or a column of another type would be a site that
    // claims a column nothing draws. Analysis alone gives the schema; no row is computed.
    val c = draw(rows, seed, 0)
    val schema = spark.sql(c.fixture).schema
    val sources = "AS v\\(([^)]*)\\)".r.findFirstMatchIn(c.fixture).get.group(1)
      .split(",").map(_.trim).toSet
    var present = 0
    for (id <- VarkaTypeId.values()) VarkaFuzzTypes.of(id).spark() match {
      case p: VarkaFuzzTypes.Present[_] =>
        p.value().asInstanceOf[VarkaFuzzTypes.SparkColumns].columns().asScala.foreach { col =>
          present += 1
          val field = schema.find(_.name == col.name())
          assert(field.isDefined, s"$id: no column ${col.name()} in the view, only " +
            schema.map(_.name).mkString(", "))
          assert(field.get.dataType.sql == col.sql(), s"$id: ${col.name()} is " +
            s"${field.get.dataType.sql}, not ${col.sql()}")
          assert(col.derived() != sources(col.name()), s"$id: ${col.name()} is " +
            s"${if (col.derived()) "" else "not "}derived, but the VALUES columns are $sources")
        }
      case _ =>
    }
    assert(present > 0)
  }

  test("each partition-check shape of the fuzz descriptor analyzes and reads its type") {
    // A shape that failed to analyze would make the partition check compare two analysis errors,
    // and one that read no column of its type would check another type's semantics in its name.
    spark.sql(draw(rows, seed, 0).fixture).createOrReplaceTempView("fz")
    var shapes = 0
    for (id <- VarkaTypeId.values(); shape <- VarkaFuzzTypes.of(id).tlpShapes().asScala) {
      val names = VarkaFuzzTypes.of(id).spark() match {
        case p: VarkaFuzzTypes.Present[_] =>
          p.value().asInstanceOf[VarkaFuzzTypes.SparkColumns].columns().asScala.map(_.name()).toSet
        case _ => Set.empty[String]
      }
      assert(names.nonEmpty, s"$id has the shape $shape and no column in the fixture")
      for (ansi <- Seq(false, true)) withAnsi(ansi) {
        val plan = spark.sql(querySql("1", Some(shape))).queryExecution.analyzed
        val read = plan.collect { case f: Filter => f.condition.references.map(_.name) }.flatten
        assert(read.exists(names), s"$id: $shape reads ${read.mkString(", ")} (ANSI $ansi)")
      }
      shapes += 1
    }
    assert(shapes > 0)
  }

  test("the shrinker reduces a planted failure to the output that causes it and one row") {
    val c = draw(rows, seed, 5).copy(
      outputs = Vector("date_add(d, 3)", "datediff(d2, d)", "year(d)", "month(d)"))
    val planted = (x: Case) =>
      if (x.outputs.contains("datediff(d2, d)") && x.data.nonEmpty) Some("values differ") else None
    val small = shrink(c, "values differ", planted)
    assert(small.outputs == Vector("datediff(d2, d)"), small.outputs)
    assert(small.conjuncts.isEmpty && small.data.size == 1, small)
  }

  test("a reproducer parses back to what was rendered") {
    val r = Reproducer("known VARKA-999", "seed 1 iteration 2", ansi = true, "values differ",
      "datediff(d2, d) AS c0", Some("d IS NOT NULL"), fixtureSql(Seq(Seq("1", "2"))))
    assert(parse(render(r)) == r)
    val noFilter = r.copy(where = None)
    assert(parse(render(noFilter)) == noFilter)
  }

  test("a reproducer with a zone parses back to what was rendered, and one with no zone line " +
      "has none") {
    val r = Reproducer("regression", "seed 1 iteration 2", ansi = true, "values differ",
      "hour(ltzy) AS c0", None, fixtureSql(Seq(Seq("1", "2"))),
      options = Some("checkIntOverflow=true"), zone = Some("Australia/Lord_Howe"))
    assert(render(r).contains("\n-- zone: Australia/Lord_Howe\n"))
    assert(parse(render(r)) == r)
    val old = render(r.copy(zone = None))
    assert(!old.contains("-- zone:") && parse(old).zone.isEmpty)
  }

  test("every seven compositions in a row draw every zone, and the draw is the same on every " +
      "call") {
    val drawn = (0 until 70).map(draw(rows, seed, _).zone.get)
    drawn.sliding(Zones.size).foreach(seven => assert(seven.toSet == Zones.toSet))
    assert(drawn == (0 until 70).map(draw(rows, seed, _).zone.get))
  }

  test("a zone composition holds an output of the zone family, over a zone whose offset changes") {
    assert(zoneOutputs.nonEmpty, "no projection of the table is of the zone family")
    val drawn = (0 until 28).map(it => it -> draw(rows, seed, it)).filter { case (it, c) =>
      zoneComposition(c, it)
    }
    assert(drawn.map(_._2.zone.get).toSet == Zones.toSet -- Set("UTC", "+01:00"))
    drawn.foreach { case (it, c) => assert(c.outputs.exists(zoneOutputs), s"composition $it") }
  }

  test("a pivot case's rectified filter selects its pivot row on the row engine") {
    // Sixty compositions with a pivot: the filter, rectified, must return the pivot's outputs
    // from the whole table. A conjunct that raised on the pivot is dropped, so a case may
    // end without a filter; that case is not a PQS case and is skipped.
    var checked = 0
    for (it <- 0 until 300 if checked < 60) {
      // The coverage rows alone: a nested conjunct can meet the bug of VARKA-298.md 9.2, which is
      // the main test's to find, not this one's.
      val drawn = drawRows(rows, seed, it)
      if (drawn.pivot.isDefined) {
        val c = rectify(drawn)
        if (c.conjuncts.nonEmpty) {
          val kind = withEmitOptions(optionsOf(c))(kindOf(c, partitions = false, Nil))
          assert(kind.isEmpty, s"iteration $it: $kind: ${c.query}")
          checked += 1
        }
      }
    }
    assert(checked == 60, s"only $checked pivot cases with a filter in 300 compositions")
  }

  test("the draw reaches pivot cases and values outside the fixtures' lists") {
    val cases = (0 until 120).map(draw(rows, seed, _))
    val pivots = cases.count(_.pivot.isDefined)
    assert(pivots >= 10, s"$pivots pivot cases in 120")
    assert(cases.filter(_.pivot.isDefined).forall(c => c.data.contains(c.pivot.get)))
    val cells = cases.flatMap(_.data.flatten).toSet
    // A date outside the fixtures' lists, and a time with a non-listed fraction.
    val listed = Set("2024-01-31", "2024-02-29", "2023-12-27", "2021-01-01", "2021-06-01",
      "2021-03-15", "1969-12-31", "1970-01-01", "2000-02-29", "1999-12-31", "2021-11-01",
      "9999-12-01", "0001-01-15")
    val dates = cells.filter(_.startsWith("DATE'")).map(_.stripPrefix("DATE'").stripSuffix("'"))
    assert((dates -- listed).size >= 50, s"${(dates -- listed).size} dates outside the lists")
  }

  test("the narrow and boolean columns draw from their own stream, safe inside the types") {
    // Their stream is not the composition's: the first twelve cells of every row are the same
    // whichever stream the last six take.
    for (it <- 0 until 40) {
      def data(own: Long): Vector[Vector[String]] =
        drawData(new Random(it), 12, safe = it % 2 == 0,
          if (it % 4 >= 2) Some(new Random(~it.toLong)) else None, new Random(own))
      assert(data(1).map(_.take(12)) == data(2).map(_.take(12)), s"iteration $it")
      assert(data(1).forall(_.size == 18))
    }
    val narrow = """CAST\((-?\d+) AS (TINYINT|SMALLINT)\)""".r
    val cases = (0 until 200).map(it => it -> draw(rows, seed, it))
    def values(safe: Boolean): Seq[(Int, String)] = cases.filter(_._1 % 2 == (if (safe) 0 else 1))
      .flatMap(_._2.data.flatMap(_.drop(12).take(4)))
      .collect { case narrow(v, t) => (v.toInt, t) }
    // Safe: within 11 of zero for a TINYINT and 127 for a SMALLINT, so no sum, product or cast
    // of these values raises; full: an end of the type is met. A derived DECIMAL column can still
    // exceed a coverage row's narrower decimal cast target, the expected raise of
    // sql/varka/fuzz/expected_errors.tsv (VARKA-352 part 352d).
    val span = Map("TINYINT" -> 11, "SMALLINT" -> 127)
    assert(values(safe = true).forall { case (v, t) => math.abs(v) <= span(t) })
    val full = values(safe = false)
    assert(full.exists { case (v, t) => t == "TINYINT" && math.abs(v) > 11 } &&
      full.exists { case (v, t) => t == "SMALLINT" && math.abs(v) > 127 }, full)
    val booleans = cases.flatMap(_._2.data.flatMap(_.drop(16))).toSet
    assert(booleans == Set("TRUE", "FALSE", "CAST(NULL AS BOOLEAN)"), booleans)
  }

  test("the wider pool leaves the compositions of the main stream as they were") {
    // Iterations 0 and 1 draw no wide data and no pivot: their data is the main stream's.
    val c = draw(rows, seed, 0)
    assert(c.pivot.isEmpty)
    val again = draw(rows, seed, 0)
    assert(c == again)
    val wideIteration = draw(rows, seed, 2)
    assert(wideIteration.outputs == draw(rows, seed, 2).outputs)
  }

  test("a case that lacks its pivot is reported, and the shrinker keeps the pivot row") {
    assert(pivotMissing(Right(Seq("a", "b")), Right(Seq("a")), Right(Seq("b")))
      .contains("pivot row not selected by Varka"))
    assert(pivotMissing(Right(Seq("a")), Right(Seq("a", "b")), Right(Seq("b")))
      .contains("pivot row not selected by the row engine"))
    assert(pivotMissing(Right(Seq("b")), Right(Seq("b")), Right(Seq("b"))).isEmpty)
    // An error on another row says nothing about the pivot.
    assert(pivotMissing(Left("X"), Right(Seq("b")), Right(Seq("b"))).isEmpty)
    assert(pivotMissing(Right(Seq("a")), Left("X"), Right(Seq("b")))
      .contains("pivot row not selected by the row engine"))
    assert(pivotMissing(Left("X"), Left("Y"), Right(Seq("b"))).isEmpty)
    val c = rectify(draw(rows, seed, 1)).copy(pivot = None)
    val data = Vector.tabulate(8)(k => Vector.fill(18)(k.toString))
    val withPivot = c.copy(data = data, pivot = Some(data(5)))
    val kept = shrink(withPivot, "values differ", _ => Some("values differ"))
    assert(kept.data.contains(data(5)) && kept.data.size == 1, kept.data)
  }

  test("a NaN pivot row whose batch Spark's cache prunes on both sides is reported as missing " +
      "(SPARK-58482), not passed as two engines agreeing") {
    // VARKA-504's planted fault. The cache's statistics leave NaN out, so with its pruning on a
    // one-row batch of NaN is dropped from a filter that NaN passes, on both engines alike: the
    // comparison of the two sees no difference, and only the pivot check can tell that neither
    // read the row. The fuzzer runs a floating case with the pruning off for this reason. The
    // plant calls the two checks directly, not through `checkOnce`, so it does not show that
    // `checkOnce` still asks for the pivot.
    val view = "varka_nan_pivot"
    val query = s"SELECT x FROM $view WHERE NOT (x < 1.5D)"
    Seq(spark, varkaSpark).foreach { session =>
      session.range(1).selectExpr("CAST('NaN' AS DOUBLE) AS x").createOrReplaceTempView(view)
      session.catalog.cacheTable(view)
    }
    try {
      val alone = outcome(spark, s"SELECT x FROM $view")
      def check(prune: Boolean): (Option[String], Option[String]) =
        withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, prune.toString) {
          val (off, on) = (outcome(spark, query), outcome(varkaSpark, query))
          (difference(off, on), pivotMissing(off, on, alone))
        }
      assert(check(prune = false) == ((None, None)))
      assert(check(prune = true) == ((None, Some("pivot row not selected by Varka"))))
    } finally {
      Seq(spark, varkaSpark).foreach { session =>
        session.catalog.uncacheTable(view)
        session.catalog.dropTempView(view)
      }
    }
  }

  test("a reproducer with a forced output parses back to what was rendered") {
    val r = Reproducer("regression", "seed 1 iteration 4", ansi = false,
      "with an output forced to decline, values differ", "year(d) AS c0, i + 1 AS c1", None,
      fixtureSql(Seq(Seq("1", "2"))), None, Some(1))
    assert(parse(render(r)) == r)
    val withOptions = r.copy(options = Some("checkIntOverflow=true"))
    assert(render(withOptions).contains("\n-- options: checkIntOverflow=true\n"))
    assert(parse(render(withOptions)) == withOptions)
  }

  /**
   * Runs `body` with `misdescribeRollback` 3 planted, which makes a declining entry's rollback drop
   * the input before its own and so changes the kernel's answers, with `force` (an output, from 0)
   * forced to decline as well. Some compositions fail to emit under the planted rollback instead,
   * and the row path answers them: a failure fallback the caller causes, so it declares one
   * (VARKA-275).
   */
  private def withPlantedRollback[T](force: Option[Int] = None)(body: => T): T = {
    val previous = VarkaColumnarToRowExec.currentEmitOptions
    val planted = previous.withMisdescribeRollback(3)
    VarkaColumnarToRowExec.setEmitOptionsForTesting(
      force.fold(planted)(k => planted.withForceResidualAt(k + 1)))
    VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting(true)
    try body finally {
      VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting(false)
      VarkaColumnarToRowExec.setEmitOptionsForTesting(previous)
    }
  }

  /** Runs `body` with output `k` (from 0) forced to decline and nothing planted. */
  private def withForcedOutput[T](k: Int)(body: => T): T = {
    val previous = VarkaColumnarToRowExec.currentEmitOptions
    VarkaColumnarToRowExec.setEmitOptionsForTesting(previous.withForceResidualAt(k + 1))
    try body finally VarkaColumnarToRowExec.setEmitOptionsForTesting(previous)
  }

  /**
   * The prefix of a kind whose disagreement is an output forced to decline (VARKA-296), which
   * [[kindClass]] keeps when it drops a rerun's conditions.
   */
  private val forcedPrefix = "with an output forced to decline"

  /**
   * A disagreement's kind without what may change between two runs of one composition: the
   * prefix a raise's rerun adds and the conditions a race may choose
   * (`VarkaErrorRerun.withoutConditions`), and an unexpected condition's name. What stays says
   * which comparison failed and how, the forced output's included.
   */
  private def kindClass(kind: String): String = {
    val core = kind.stripPrefix("at two partitions only, ")
    val forced = forcedPrefix + ", "
    val (prefix, rest) =
      if (core.startsWith(forced)) (forced, core.stripPrefix(forced)) else ("", core)
    val unexpected = "unexpected error condition"
    prefix + (if (rest.startsWith(unexpected)) unexpected
      else VarkaErrorRerun.withoutConditions(rest).toScala.getOrElse("error classes differ"))
  }

  /**
   * Every composition of the planted seed whose answer the planted rollback changes through a
   * forced output, in order, with the output whose force shows the change, the kind of the change
   * and the composition's own options ([[optionsOf]]), as they replay it. A composition is kept
   * only when its planted kind is the forced output's class and the unplanted run over the same
   * force shows no change (the condition below, VARKA-762). [[plantedFirst]] gives the
   * forced-output test the first; the warmed-arm and planted-label tests each draw from
   * {@code plantedCandidates.take(attempts)} when a memory check or a label rerun cannot observe
   * a candidate (VARKA-757). The compositions are the
   * coverage rows' alone (`drawRows`): a nested tree meets the planted rollback's branch without a
   * force (VARKA-298.md 9), and these tests are about the force. What is counted is the plant's
   * own change: per forced output, a planted kind whose class ([[kindClass]]) the same run
   * without the plant does not show, and that kind is the forced output's. A configuration that
   * declines an entry without a force - one that bakes no lane, say - shows the plant in the
   * unforced comparison, and such a composition cannot show that a force reveals it, so it is
   * skipped.
   */
  private def plantedCandidates: Iterator[(Int, Int, String, Option[String])] =
    (0 until 300).iterator.flatMap { it =>
      val c = rectify(drawRows(rows, plantedSeed, it))
      val options = optionsOf(c)
      withEmitOptions(options) {
        def planted(forces: Seq[Int]): Option[String] =
          withPlantedRollback()(kindOf(c, partitions = false, forces))
        // Every output forced at once first, the one run most compositions need.
        if (planted(c.outputs.indices).isEmpty) {
          None
        } else {
          c.outputs.indices.iterator.flatMap { k =>
            planted(Seq(k)).filter { p =>
              kindClass(p).startsWith(forcedPrefix) &&
                kindOf(c, partitions = false, Seq(k)).isEmpty
            }.map((it, k, _, options))
          }.nextOption()
        }
      }
    }

  private lazy val plantedFirst: Option[(Int, Int, String, Option[String])] =
    plantedCandidates.nextOption()

  test("a forced output finds a rollback that truncates one input too far") {
    // A configuration that bakes no lane declines an entry without a force, so the plant can
    // change an unforced answer; the search skips such a composition and takes the first whose
    // change is the forced output's (VARKA-296.md 2).
    val found = plantedFirst
    info(s"seed $plantedSeed: the planted rollback first changes an answer at composition " +
      found.map { case (it, k, _, options) =>
        s"$it, output $k forced${options.map(o => s", with $o").getOrElse("")}"
      }.getOrElse("none of 300"))
    assert(found.exists(f => kindClass(f._3).startsWith(forcedPrefix)), found)
  }

  test("the warmed arm finds a planted kernel fault after the handover, not before it") {
    // The planted rollback changes what the kernel computes and nothing the row path does, so
    // with the warm-up on the runs on the row path must pass and the first run with a kernel
    // fail: the arm compares both sides of the switch, and keeps them apart. A composition the
    // warm-up's memory check rejects is no phase result - it raises before the arm can read one -
    // so, as the label test does, the arm draws the next candidate, bounded; a phase result that
    // is not after the handover still fails (VARKA-757 owns the draw question).
    assume(VarkaKernelWarmup.canWarm(), "this JVM cannot warm kernels")
    val attempts = sys.props.get("varka.sparkfuzz.plantAttempts").map(_.toInt).getOrElse(20)
    var drawn = 0
    var rejected = 0
    val accepted = plantedCandidates.take(attempts).exists { case (it, k, _, options) =>
      drawn += 1
      val c = rectify(drawRows(rows, plantedSeed, it))
      val later = laterData(c, new Random(plantedSeed), safe = true, wide = false,
        own = new Random(~plantedSeed))
      // Two seconds of deadline: the planted kernel's warm-up can wait one out, and a release
      // hands the shape to the kernel as a verdict does.
      def replay(planted: Boolean, counts: WarmedCounts): Option[String] = {
        VarkaShapeCache.invalidateAll()
        def run: Option[String] = withWarmupDeadline(2)(warmedDisagreement(c, later, counts))
        if (planted) withPlantedRollback(Some(k))(run) else withForcedOutput(k)(run)
      }
      try {
        // The same replay without the plant must agree, or what the planted one finds is not
        // the plant's. Both run under the options the composition was selected with.
        val baseline = withEmitOptions(options)(replay(planted = false, new WarmedCounts))
        assert(baseline.isEmpty,
          s"composition $it, output $k forced, without the plant: $baseline")
        val counts = new WarmedCounts
        val found = withEmitOptions(options)(replay(planted = true, counts))
        info(s"composition $it, output $k forced" +
          options.map(o => s", with $o").getOrElse("") + s": ${found.getOrElse("no disagreement")}")
        // A shape that went to its kernel without a warm-up would pass the check below untested.
        assert(counts.rowPathRuns > 0, "no run took the row path while the kernel warmed")
        assert(found.exists(kind => kind.startsWith("after the handover to the kernel") ||
          kind.startsWith("with one node on its kernel while another warms")), found)
        true
      } catch {
        case _: VarkaMemoryViolation =>
          rejected += 1
          info(s"composition $it, output $k forced: the warm-up's memory check rejected it")
          false
      }
    }
    assert(accepted, s"seed $plantedSeed: no planted composition of $drawn ran the warm-up " +
      s"arm ($rejected rejected by the memory check)")
    // VARKA-757's composition is the one the memory check is known to reject here; a rise over
    // a couple is a new finding, not a reason to keep drawing.
    assert(rejected <= 2, s"$rejected of $drawn composition(s) rejected by the warm-up's " +
      "memory check; VARKA-757 records the known one")
    info(s"warmed arm: 1 accepted from $drawn composition(s), $rejected rejected by the " +
      "memory check")
  }

  test("a reproducer with a pivot parses back to what was rendered") {
    val r = Reproducer("regression", "seed 1 iteration 4", ansi = false,
      "pivot row not selected by Varka", "d AS c0", Some("(d) IS NULL"),
      fixtureSql(Seq(Seq("1", "2"))), Some("(1, 2)"))
    assert(parse(render(r)) == r)
  }

  test("a reproducer with a label parses back to what was rendered") {
    val r = Reproducer("known VARKA-999", "seed 1 iteration 2", ansi = true, "values differ",
      "d AS c0", None, fixtureSql(Seq(Seq("1", "2"))), label = Some("spark-codegen"))
    assert(render(r).contains("\n-- label: spark-codegen\n"))
    assert(parse(render(r)) == r)
    // A file written before the label parses with none.
    val old = render(r.copy(label = None))
    assert(!old.contains("-- label:"))
    assert(parse(old).label.isEmpty)
  }

  test("a planted Varka-only fault is labelled Varka's") {
    // The planted rollback changes the kernel's answers and nothing in Spark, so the row engine's
    // answer is the oracle and Varka's own answer is the one that moved: the label says so. A
    // composition whose label rerun (codegen-off Spark) finds no disagreement is a plant the
    // rerun cannot observe - `unrepeated` - so the test draws the next composition, bounded, and
    // counts it; a plant the rerun does observe must still be labelled Varka's (VARKA-757).
    val codegen = Seq(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, SQLConf.CODEGEN_FACTORY_MODE.key)
    val before = codegen.map(spark.conf.getOption)
    val attempts = sys.props.get("varka.sparkfuzz.plantAttempts").map(_.toInt).getOrElse(20)
    var drawn = 0
    var labelled = 0
    var unobservable = 0
    val accepted = plantedCandidates.take(attempts).exists { case (it, k, _, options) =>
      drawn += 1
      val c = rectify(drawRows(rows, plantedSeed, it)).copy(force = Some(k))
      val text = withPlantedRollback() {
        val found = withEmitOptions(options)(kindOf(c, partitions = false, Seq(k)))
        assert(found.isDefined, s"composition $it, output $k: the plant no longer disagrees")
        failureText(c, it, partitions = false, found.get, options, seedOf = plantedSeed,
          tag = "planted")
      }
      val varkaLabel =
        if (text.startsWith("[varka] ")) {
          Some("varka")
        } else if (text.startsWith("[varka, spark paths differ too] ")) {
          Some("varka, spark paths differ too")
        } else {
          None
        }
      varkaLabel match {
        case Some(label) =>
          labelled += 1
          assert(text.contains(s"\n-- label: $label\n"), text)
          true
        case None if text.startsWith("[unrepeated] ") =>
          unobservable += 1
          false
        case None =>
          fail(s"a planted fault whose disagreement is observable is not labelled Varka's:\n$text")
      }
    }
    // The test's own one draw must be observable: at least one candidate labelled, and every
    // drawn candidate accounted for as labelled or unobservable. VARKA-757's composition is the
    // one the label rerun is known not to observe here; a rise over a couple is a new finding.
    assert(accepted && labelled >= 1 && labelled + unobservable == drawn && unobservable <= 2,
      s"seed $plantedSeed: $labelled labelled, $unobservable unobservable of $drawn drawn; " +
        "no planted composition was observable under the label rerun")
    info(s"planted label: $labelled labelled, $unobservable of $drawn composition(s) " +
      "unobservable under the label rerun")
    // A leaked NO_CODEGEN on `spark` would make every later comparison of the suite interpreted.
    assert(codegen.map(spark.conf.getOption) == before, "the rerun's codegen settings leaked")
  }

  test("a case of row 386's shape is labelled Spark's codegen against its interpreter") {
    // The legacy short-circuit flag on `spark` alone restores codegen's old stop at a NULL
    // conjunct (VARKA-386); the interpreted evaluator and Varka go on past it, so Varka matches
    // the interpreter and the label names Spark's codegen. The reproducer's answer is a raise,
    // so the check's int overflow option is pinned on: it is a Varka emit option, and with it
    // off Varka wraps where the interpreter raises by design, which would make this a
    // disagreement of the configuration rather than the one the test names.
    val file = getWorkspaceFilePath("sql", "varka", "fuzz", "spark",
      "varka-386-20261017-22897.sql")
    val r = parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8))
    val label = withEmitOptions(Some("checkIntOverflow=true")) {
      withSessionConf(spark,
          SQLConf.LEGACY_FILTER_SHORT_CIRCUIT_ON_NULL_CONJUNCT.key -> "true") {
        labelOf(() => disagreement(r.fixture, r.select, r.where, r.ansi, partitions = true,
          r.pivot, r.force.toSeq, rerun = VarkaErrorRerun.ofNote(r.note)))
      }
    }
    assert(label == Label.SparkCodegen, label)
  }

  // ---- nested trees of neighbouring types (VARKA-298) -----------------------------------------

  /** `n` trees from the grammar, outputs or predicates, from a stream of their own. */
  private def grammarTrees(n: Int, predicates: Boolean): Seq[VarkaCatalystGrammar.Node] = {
    val rnd = new java.util.Random(if (predicates) 2980002L else 2980001L)
    (0 until n).map { _ =>
      if (predicates) VarkaCatalystGrammar.drawPredicate(rnd)
      else VarkaCatalystGrammar.drawOutput(rnd)
    }
  }

  /** The query a tree is checked in: an output alone, or a predicate alone in a `WHERE`. */
  private def queryOf(tree: VarkaCatalystGrammar.Node, predicate: Boolean): String =
    if (predicate) querySql("d AS c0", Some(tree.sql)) else querySql(s"${tree.sql} AS c0", None)

  /** The casts in the tree's own operator of `sql`'s analyzed plan, not the view's. */
  private def castsOf(sql: String, predicate: Boolean): Int = {
    val plan = spark.sql(sql).queryExecution.analyzed
    val exprs = if (predicate) plan.collectFirst { case f: Filter => f.condition }.toSeq
      else plan.expressions
    exprs.map(_.collect { case c: Cast => c }.size).sum
  }

  test("the grammar's trees analyze under ANSI on and off, and the analyzer inserts casts") {
    // A tree that failed to analyze would compare one analysis error with another and test
    // nothing; the grammar is well typed by construction, and this holds it to that.
    spark.sql(draw(rows, seed, 0).fixture).createOrReplaceTempView("fz")
    val failures = scala.collection.mutable.ArrayBuffer.empty[String]
    for (predicate <- Seq(false, true)) {
      val trees = grammarTrees(if (predicate) 150 else 300, predicate)
      var implicitCasts = 0
      for (tree <- trees; ansi <- Seq(false, true)) withAnsi(ansi) {
        val sql = queryOf(tree, predicate)
        scala.util.Try(castsOf(sql, predicate)) match {
          case scala.util.Success(casts) =>
            // A cast the analyzer inserted is one the text does not write.
            if (ansi && casts > tree.sql.split("CAST\\(", -1).length - 1) implicitCasts += 1
          case scala.util.Failure(e) =>
            failures += s"ANSI $ansi: $sql: ${String.valueOf(e.getMessage).takeWhile(_ != '\n')}"
        }
      }
      val what = if (predicate) "predicates" else "outputs"
      info(s"$what: $implicitCasts of ${trees.size} with a cast the text does not write")
      assert(implicitCasts * 4 >= trees.size,
        s"only $implicitCasts of ${trees.size} $what had a cast inserted by the analyzer")
    }
    assert(failures.isEmpty, failures.take(10).mkString("\n"))
  }

  test("a share of the grammar's trees fuse on their own") {
    // A grammar whose trees all fell back would test the row path against itself.
    val c = draw(rows, seed, 0)
    cacheFixture(c.fixture)
    try {
      for (predicate <- Seq(false, true)) {
        val trees = grammarTrees(100, predicate)
        val fusedAlone = trees.count { tree =>
          val df = varkaSpark.sql(queryOf(tree, predicate))
          scala.util.Try(df.queryExecution.executedPlan).toOption
            .exists(p => find(p)(isVarkaNode).isDefined)
        }
        val what = if (predicate) "predicates" else "outputs"
        info(s"$what: $fusedAlone of ${trees.size} fuse alone")
        assert(fusedAlone * 5 >= trees.size, s"only $fusedAlone of ${trees.size} $what fuse")
      }
    } finally uncacheFixture()
  }

  test("half the compositions add nested trees and keep the coverage rows they drew") {
    assume(nestedIteration(5), "-Dvarka.sparkfuzz.nested=false draws no nested trees")
    val nestedOnes = (0 until 60).filter(nestedIteration)
    assert(nestedOnes.size == 30)
    var withTrees = 0
    for (it <- 0 until 60) {
      val c = draw(rows, seed, it)
      val plain = drawRows(rows, seed, it)
      // A nested composition whose every tree rendered as one of its coverage rows adds none.
      if (c.trees.nonEmpty) withTrees += 1
      assert(c.trees.isEmpty || nestedIteration(it), s"iteration $it")
      assert(c.outputs.filterNot(c.trees.contains) == plain.outputs, s"iteration $it")
      assert(c.conjuncts.filterNot(cj => c.trees.contains(cj.sql)).map(_.sql) ==
        plain.conjuncts.map(_.sql), s"iteration $it")
      assert(c.data == plain.data && c.ansi == plain.ansi && c.pivot == plain.pivot)
    }
    assert(withTrees >= 28, s"only $withTrees of 30 nested compositions added a tree")
  }

  private def node(t: VarkaCatalystGrammar.Type, template: String,
      children: VarkaCatalystGrammar.Node*): VarkaCatalystGrammar.Node =
    new VarkaCatalystGrammar.Node(t, template, children.asJava)

  test("the shrinker reduces inside a nested output to the subtree that causes it") {
    import VarkaCatalystGrammar.Type._
    // (year(date_add(d, datediff(d2, d))) + l), a BIGINT whose cause is an INT three levels down:
    // as an output it may become that INT.
    val inner = node(INT, "datediff($0, $1)", node(DATE, "d2"), node(DATE, "d"))
    val tree = node(BIGINT, "($0 + $1)",
      node(INT, "year($0)", node(DATE, "date_add($0, $1)", node(DATE, "d"), inner)),
      node(BIGINT, "l"))
    val c = draw(rows, seed, 5).copy(outputs = Vector("year(d)", tree.sql, "month(d)"),
      conjuncts = Vector.empty, trees = Map(tree.sql -> tree))
    val planted = (x: Case) =>
      if (x.outputs.exists(_.contains("datediff(d2, d)"))) Some("values differ") else None
    val small = shrink(c, "values differ", planted)
    assert(small.outputs == Vector("datediff(d2, d)"), small.outputs)
    assert(small.data.size == 1, small.data)
  }

  test("the shrinker keeps a nested conjunct boolean and each node inside it of its type") {
    import VarkaCatalystGrammar.Type._
    // ((i > 3) AND (year(date_add(date_add(d, 3), i)) > l)), failing whenever a date_add is left:
    // the AND gives way to its boolean child and the outer date_add to its inner one, while the
    // comparison cannot become its INT operand, which is not a boolean.
    val dateAdd = node(DATE, "date_add($0, $1)",
      node(DATE, "date_add($0, $1)", node(DATE, "d"), node(INT, "3")), node(INT, "i"))
    val compare = node(BOOLEAN, "($0 > $1)", node(INT, "year($0)", dateAdd),
      node(BIGINT, "l"))
    val tree = node(BOOLEAN, "($0 AND $1)",
      node(BOOLEAN, "($0 > $1)", node(INT, "i"), node(INT, "3")), compare)
    val c = draw(rows, seed, 5).copy(outputs = Vector("year(d)"),
      conjuncts = Vector(Conjunct(tree.sql, negated = false)), trees = Map(tree.sql -> tree))
    val planted = (x: Case) =>
      if (x.conjuncts.exists(_.sql.contains("date_add("))) Some("values differ") else None
    val small = shrink(c, "values differ", planted)
    assert(small.conjuncts.map(_.sql) == Vector("(year(date_add(d, 3)) > l)"), small.conjuncts)
    assert(small.trees(small.conjuncts.head.sql).`type` == BOOLEAN)
  }

  // ---- errors raised in two partitions (VARKA-381) ---------------------------------------------

  /** The partitions of the view `fz` as `varkaSpark` has cached it, and whether `sql` fuses. */
  private def viewShape(sql: String): (Int, Boolean) = (
    varkaSpark.table("fz").queryExecution.executedPlan.execute().getNumPartitions,
    find(varkaSpark.sql(sql).queryExecution.executedPlan)(isVarkaNode).isDefined)

  test("the view is two partitions, one coalesced or a row alone, and fuses in each") {
    val c = draw(rows, seed, 0)
    for ((view, parts) <- Seq[(DataFrame => DataFrame, Int)](
        (identity, 2), (_.coalesce(1), 1), (_.offset(5).limit(1), 1))) {
      cacheFixture(c.fixture, view)
      try assert(viewShape("SELECT year(d) AS c0 FROM fz") == ((parts, true))) finally {
        uncacheFixture()
      }
    }
  }

  /**
   * Runs `body` with `fz_pause(x)` registered in both sessions, and drops it afterwards. It returns
   * `x`; for a marked row (`x` of 13 or 7, the first row of each partition of the test below) in
   * a task of a query over two partitions, in partition `rowWaits` of the row engine's queries
   * and `varkaWaits` of Varka's, it first waits until the task is killed, as a task is once
   * another task of its job has failed, at most five seconds and once per task. So the test
   * decides which partition of a two-partition query fails first; over one partition nothing
   * waits.
   */
  private def withPause[T](rowWaits: Int, varkaWaits: Int)(body: => T): T = {
    def pause(waits: Int): Int => Int = { x =>
      val task = org.apache.spark.TaskContext.get()
      if ((x == 13 || x == 7) && task.numPartitions() == 2 && task.partitionId() == waits) {
        val until = System.nanoTime() + 5000000000L
        while (!task.isInterrupted() && System.nanoTime() < until) Thread.sleep(5)
      }
      x
    }
    spark.udf.register("fz_pause", pause(rowWaits))
    varkaSpark.udf.register("fz_pause", pause(varkaWaits))
    try body finally {
      for (session <- Seq(spark, varkaSpark)) {
        session.sql("DROP TEMPORARY FUNCTION IF EXISTS fz_pause")
      }
    }
  }

  test("two partitions that raise different listed conditions compare the same on every run") {
    // Under ANSI, row 0 (partition 0) raises in `make_date` with month 13 and row 6 (partition 1)
    // overflows `l + 1`: two listed conditions on rows in different partitions, as VARKA-298.md
    // 9.3 met them. `fz_pause` decides which partition fails first on each engine.
    val data = draw(rows, seed, 0).data.zipWithIndex.map { case (row, k) =>
      row.updated(2, k match { case 0 => "13"; case 6 => "7"; case _ => "3" })
        .updated(6, s"CAST('${if (k == 6) Long.MaxValue else 0L}' AS BIGINT)")
    }
    val fixture = fixtureSql(data)
    val select = "make_date(2021, i, 1) AS c0, (l + 1) AS c1"
    val where = Some("fz_pause(i) > 0")
    val month = "DATETIME_FIELD_OUT_OF_BOUNDS.WITHOUT_SUGGESTION"
    val overflow = "ARITHMETIC_OVERFLOW"
    // The comparison before VARKA-381: one run on each engine over the two partitions.
    def firstRun(): Option[String] = {
      cacheFixture(fixture)
      try withAnsi(true) {
        assert(viewShape("SELECT year(d) AS c0 FROM fz")._1 == 2)
        val query = querySql(select, where)
        difference(outcome(spark, query), outcome(varkaSpark, query))
      } finally uncacheFixture()
    }
    // Which partition waits on the row engine and on Varka.
    val timings = Seq((0, 0), (0, 1), (1, 0), (1, 1))
    val before = timings.map { case (r, v) => withPause(r, v)(firstRun()) }
    assert(before == Seq(None, Some(s"error classes differ: $overflow, $month"),
      Some(s"error classes differ: $month, $overflow"), None), before)
    // The condition of the partition that does not wait, which the first run raises.
    def firstRaised(waits: Int): String = if (waits == 0) overflow else month
    for (rerun <- VarkaErrorRerun.values().toSeq; (r, v) <- timings; _ <- 0 until 2) {
      val seen = errorsSeen.toMap
      val kind = withPause(r, v) {
        disagreement(fixture, select, where, ansi = true, partitions = false, rerun = rerun)
      }
      assert(kind.isEmpty, s"$rerun, waits ($r, $v): $kind")
      val raised = errorsSeen.collect { case (key, n) if n > seen.getOrElse(key, 0) => key }.toSet
      // Over one partition the first raising row's condition; row by row, each row's.
      // Counted once each: the first run's condition, the first raising row's over one
      // partition, and row by row each row's.
      val conditions = if (rerun == VarkaErrorRerun.EACH_ROW) Set(month, overflow) else Set(month)
      val expected = conditions.flatMap(c => Set((c, "row", "ANSI"), (c, "varka", "ANSI"))) +
        ((firstRaised(r), "row", "ANSI")) + ((firstRaised(v), "varka", "ANSI"))
      assert(raised == expected,
        s"$rerun, waits ($r, $v): $raised")
    }
  }

  test("a difference only the two partitions show keeps which side raised and not the condition") {
    def withoutConditions(kind: String): Option[String] =
      VarkaErrorRerun.withoutConditions(kind).toScala
    assert(withoutConditions("only the row engine throws: ARITHMETIC_OVERFLOW")
      .contains("only the row engine throws"))
    assert(withoutConditions("with an output forced to decline, only Varka throws: X")
      .contains("with an output forced to decline, only Varka throws"))
    assert(withoutConditions("values differ").contains("values differ"))
    assert(withoutConditions("error classes differ: X, Y").isEmpty)
    // An unlisted condition is a finding whichever task raised it.
    val unlisted = "unexpected error condition X from Varka under ANSI"
    assert(withoutConditions(unlisted).contains(unlisted))
    import VarkaErrorRerun._
    assert(fromProperty(null) == ONE_PARTITION && fromProperty("eachRow") == EACH_ROW)
    intercept[IllegalArgumentException](fromProperty("twice"))
    assert(ofNote(s"seed 1 iteration 2${EACH_ROW.noteSuffix}") == EACH_ROW)
    assert(ofNote(s"seed 1 iteration 2${ONE_PARTITION.noteSuffix}") == ONE_PARTITION)
  }
}
