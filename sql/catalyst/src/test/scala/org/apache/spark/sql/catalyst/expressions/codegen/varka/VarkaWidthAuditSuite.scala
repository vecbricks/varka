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

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.{Failure, Success, Try}

import com.fasterxml.jackson.databind.ObjectMapper

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.{In, InSet, Literal}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaWidthAuditProbe._

/**
 * Which Vector API calls in Varka's kernels C2 refuses to lower, per shape and per vector
 * width, read from C2's own log rather than inferred from a rate (VARKA-153).
 *
 * A refused call is not an error: the Vector API keeps a Java implementation of every
 * operation, C2 compiles that instead, the answer is right, and the suites are green. What is
 * lost is the vector - the fallback loops over the lanes - and the only signs are a rate an
 * order of magnitude below its neighbours and a `** not supported: ...` line that C2 prints
 * under `PrintIntrinsics`. `VarkaTimeBenchmark`'s 128-bit companion found the first one this
 * way (`VARKA-152.md` 6.5): the 64-bit magic divide at one fiftieth of its sibling,
 * because at two 64-bit lanes this JVM lowers no masked long operation and no compare that
 * produces a mask. Every long-lane guard is built from exactly those.
 *
 * So this suite asks the question for every shape, at every width the host can be asked for.
 * It forks [[VarkaWidthAuditProbe]] once per width and per shard, or once per width at
 * `-Dvarka.widthAudit.shards=1`, under `-XX:MaxVectorSize=<bytes> -Xbatch`
 * and a `PrintIntrinsics` directive scoped to the emitted classes, and reads the refusals
 * between the probe's per-shape markers. Every probe runs in `beforeAll`, so no test body waits
 * on a child JVM. Two things are then done with them:
 *
 *  - **an invariant, on every host:** at the host's own preferred width, no coverage row and
 *    no construction other than the opt-in magic form meets a `not supported` refusal, save
 *    the one the design already records - the 64-bit lane's converts without AVX512DQ, see
 *    `knownConversionRefusal` - and the masked subword loads and stores of the epilogues that
 *    only a batch no lane count divides reaches, see `knownEpilogueRefusal`. Each shape runs a
 *    second phase at such a length so its epilogue is audited at all (VARKA-550). A failure
 *    names the shape, the operation and the CPU, which is
 *    what a per-lane rate never does. The other two kinds of line C2 prints are recorded but not
 *    asserted on; see `isRefusal`;
 *  - **a census, pinned:** `sql/varka/width_audit.json` records every width's refusals for
 *    the host and the treatment it was taken on. The census is a property of the CPU, the JDK
 *    and the batches C2 compiles the shapes in, so the check against the committed file runs
 *    only on that CPU model and is cancelled, with the reason, elsewhere; a new host's census
 *    is a regeneration on that host, and the file says whose it is and which treatment it ran.
 *    `VarkaCoverageSuite` renders the 128-bit column of the coverage table from it.
 *
 * {{{
 *   VARKA_AUDIT_REGEN=true build/sbt 'catalyst/testOnly *VarkaWidthAuditSuite'
 * }}}
 */
class VarkaWidthAuditSuite extends SparkFunSuite with VarkaTestWatchdog {

  /**
   * How long one child JVM may run before it is destroyed and its probe fails by name: 1200 s, or
   * `-Dvarka.widthAudit.childTimeoutSeconds`. The slowest probe the runners' JUnit reports show
   * took 252 s (`plans/m8/results/VARKA-581-probe-times.txt`) in a job of its own. Inside Spark's
   * `catalyst/test`, with many test JVMs on one runner, a probe at 128 bits passed 600 s and was
   * destroyed (vecbricks/varka#1773), so the budget is twice that. `beforeAll` runs at most five
   * probes, each in `-Dvarka.widthAudit.shards` child JVMs (one unless set), after at most four
   * flag queries of 60 s each (`probePlan`); each child is bounded by this budget.
   */
  private val childTimeoutSeconds: Long = {
    val key = "varka.widthAudit.childTimeoutSeconds"
    sys.props.get(key).map { v =>
      v.trim.toLongOption.filter(_ > 0).getOrElse(throw new IllegalArgumentException(
        s"-D$key=$v is not a whole number of seconds above zero, such as -D$key=1200"))
    }.getOrElse(1200L)
  }

  /** The widths asked for, in bytes as the JVM names them; a host caps what it cannot do. */
  private val widthsBytes = Seq(16, 32, 64)

  /**
   * What a probe's own clock and the JVM's compiler account say the run cost: `setupMs` is the
   * sum of each JVM's one setup line, the next five are the sums of the shapes' times lines, and
   * `shapesTimed` is how many such lines there were. Nothing rendered from the census reads it.
   */
  private case class ProbeTimes(setupMs: Long, emitMs: Long, firstMs: Long,
      firstCompileMs: Long, secondMs: Long, secondCompileMs: Long, shapesTimed: Int)

  /**
   * One width's answers: what C2 refused per shape, and what the compiler declined before C2
   * saw it, keyed by the same shape name. The two are different kinds of answer - a decline is
   * no lowering at all, a refusal is a per-lane fallback - and both are pinned (VARKA-329).
   */
  private case class Census(preferredBits: Int, useAVX: Int, conversionsFallBack: Boolean,
      featuresFailure: Option[String], refusals: Map[String, Seq[String]],
      declined: Map[String, String], unattributed: Seq[String],
      epilogueOnly: Map[String, Set[String]], subwordMasksFallBack: Boolean,
      times: ProbeTimes)

  private val cpuModel: String = {
    val info = new File("/proc/cpuinfo")
    if (info.exists()) {
      Files.readAllLines(info.toPath).asScala.find(_.startsWith("model name"))
        .map(_.split(":", 2)(1).trim).getOrElse("unknown")
    } else {
      "unknown"
    }
  }

  private lazy val coverageJson: File =
    getWorkspaceFilePath("sql", "varka", "coverage.json").toFile

  /** One audit probe: `name` says which, with its width, `None` for the host's own. */
  private case class Probe(name: String, maxVectorSizeBytes: Option[Int])

  /** `", shard k of n"` when one probe runs in more than one JVM; empty otherwise, k 0-based. */
  private def shardSuffix(shard: Int): String =
    if (shards > 1) s", shard ${shard + 1} of $shards" else ""

  /**
   * Fork `probe`'s shard `shard` of `shards` at its width - or at the host's own, for `None` -
   * and read its answers.
   */
  private def audit(probe: Probe, shard: Int): Census = {
    val flags = new java.util.ArrayList[String]()
    // VarkaHostIsa's feature query, which keys the converts the invariant expects (VARKA-538).
    flags.add("--add-exports=java.base/jdk.internal.vm.vector=ALL-UNNAMED")
    flags.add("-XX:+UnlockDiagnosticVMOptions")
    flags.add("-Xbatch")
    // A fixed heap rather than the JVM's default of a quarter of the machine's memory, since the
    // shard runs other JVMs beside it. Under -Xlog:gc a probe's heap reached 349 MB before a
    // collection and kept 191 MB after one (`plans/m8/results/VARKA-581-probe-times.txt`).
    flags.add("-Xmx1g")
    flags.add("-XX:CompileCommand=quiet")
    flags.add(s"-XX:CompileCommand=PrintIntrinsics,$CLASS_PREFIX*::*")
    probe.maxVectorSizeBytes.foreach(b => flags.add(s"-XX:MaxVectorSize=$b"))
    // A forced probe under `ragged` runs its second phase alone: a batch no lane count divides
    // reaches the loop body and the epilogue together. Its lines are not the two phases' union
    // in general - a call site C2 visits only when it compiles the loop body on the aligned
    // first batch prints nowhere in ragged (VARKA-732) - so the census records the phases it
    // ran in its `state` block, and two censuses compare only at equal state.
    if (probe.maxVectorSizeBytes.isDefined && forcedPhases == "ragged") {
      flags.add("-Dvarka.audit.phases=ragged")
    }
    flags.add(s"-Dvarka.audit.shard=$shard/$shards")
    val command = VarkaChildProcess.javaCommand(flags,
      VarkaWidthAuditProbe.getClass.getName.stripSuffix("$"),
      java.util.List.of(coverageJson.getAbsolutePath))
    val refusals = mutable.LinkedHashMap.empty[String, mutable.LinkedHashSet[String]]
    val unattributed = mutable.LinkedHashSet.empty[String]
    val declined = mutable.LinkedHashMap.empty[String, String]
    // Per shape, the lines printed after its epilogue marker that its first phase did not print.
    val epilogueOnly = mutable.LinkedHashMap.empty[String, mutable.LinkedHashSet[String]]
    var current: Option[String] = None
    var inEpilogue = false
    var bits = -1
    var useAVX = VarkaEmitOptions.USE_AVX_UNKNOWN
    var fallsBack: Option[Boolean] = None
    var featuresFailure: Option[Option[String]] = None
    var features = ""
    var done = false
    var setupMs = 0L
    var emitMs = 0L
    var firstMs = 0L
    var firstCompileMs = 0L
    var secondMs = 0L
    var secondCompileMs = 0L
    var shapesTimed = 0
    var reportedShard: Option[String] = None
    val child = s"${probe.name}${shardSuffix(shard)} ($suiteName)"
    val run = VarkaChildProcess.run(child, new ProcessBuilder(command), childTimeoutSeconds, {
      line =>
        // Markers are found anywhere in a line: a compiler thread's record can share the line
        // (`VarkaProbeOutput`).
        val trimmed = line.trim
        VarkaProbeOutput.longAfter(line, PREFERRED_BITS_PREFIX).foreach(b => bits = b.toInt)
        VarkaProbeOutput.longAfter(line, USE_AVX_PREFIX).foreach(u => useAVX = u.toInt)
        VarkaProbeOutput.after(line, CONVERSIONS_FALL_BACK_PREFIX).foreach { v =>
          fallsBack = Some(v.trim.startsWith("true"))
        }
        // The probe folds the failure onto one line and closes it, so a compile record glued
        // after it is left out; a line without the end mark reads as an unknown failure.
        featuresFailureIn(line).foreach(f => featuresFailure = Some(f))
        VarkaProbeOutput.after(line, FEATURES_PREFIX).foreach { f =>
          features = f.trim
          logInfo(s"the audit probe's JVM reports the features: $features")
        }
        // The JVM's setup, once a probe, and one times line a shape it ran.
        VarkaProbeOutput.longAfter(line, SETUP_MS_PREFIX).foreach(ms => setupMs += ms)
        // The first token, so a compile record or warning glued after the value is left out.
        VarkaProbeOutput.tokenAfter(line, SHARD_PREFIX).foreach(text => reportedShard = Some(text))
        timesIn(line).foreach { t =>
          emitMs += t(0)
          firstMs += t(1)
          firstCompileMs += t(2)
          secondMs += t(3)
          secondCompileMs += t(4)
          shapesTimed += 1
        }
        VarkaProbeOutput.between(line, SHAPE_BEGIN_PREFIX, SHAPE_NAME_END).foreach { name =>
          current = Some(name)
          inEpilogue = false
          refusals.getOrElseUpdate(name, mutable.LinkedHashSet.empty)
        }
        // The compiler's decline belongs to the shape whose markers it sits between, and it is
        // printed instead of a C2 refusal, so no `** ` line follows it.
        VarkaProbeOutput.after(line, DECLINED_PREFIX).foreach { reason =>
          current.foreach(name => declined(name) = reason.trim)
        }
        if (VarkaProbeOutput.has(line, SHAPE_END_PREFIX)) {
          current = None
          inEpilogue = false
        }
        if (VarkaProbeOutput.has(line, DONE)) {
          done = true
        }
        if (trimmed.startsWith("** ")) {
          val what = trimmed.stripPrefix("** ").trim
          current match {
            case Some(name) =>
              if (inEpilogue && !refusals(name).contains(what)) {
                epilogueOnly.getOrElseUpdate(name, mutable.LinkedHashSet.empty) += what
              }
              refusals(name) += what
            case None => unattributed += what
          }
        }
        // After the refusal check, so a loop-body refusal the marker is glued onto stays in the
        // first phase.
        if (VarkaProbeOutput.has(line, EPILOGUE_PHASE)) {
          inEpilogue = current.isDefined
        }
    })
    run.requireSuccess(done)
    assert(reportedShard.contains(s"$shard/$shards"),
      s"${probe.name}${shardSuffix(shard)} printed the shard " +
        s"${reportedShard.getOrElse("(none)")}, not $shard/$shards")
    assert(bits > 0, s"${probe.name} never reported its preferred vector width")
    assert(fallsBack.isDefined, s"${probe.name} never reported whether its converts fall back")
    assert(featuresFailure.isDefined, s"${probe.name} never reported its feature read")
    Census(bits, useAVX, fallsBack.get, featuresFailure.get,
      refusals.map { case (k, v) => k -> v.toSeq }.toMap, declined.toMap, unattributed.toSeq,
      epilogueOnly.map { case (k, v) => k -> v.toSet }.toMap,
      subwordMasksFallBack(featuresFailure.get, features),
      ProbeTimes(setupMs, emitMs, firstMs, firstCompileMs, secondMs, secondCompileMs,
        shapesTimed))
  }

  private val preferredProbe = Probe("the audit probe at the host's preferred width", None)

  /**
   * A second probe at the host's preferred width, for the test that two runs agree. That test
   * guards the census a regeneration writes, so the probe runs only in one (VARKA-695).
   */
  private val preferredAgainProbe =
    Probe("the second audit probe at the host's preferred width", None)

  /** One probe per width in `widthsBytes`, keyed by the bytes it asks for. */
  private val forcedProbes: Map[Int, Probe] = widthsBytes.map { bytes =>
    bytes -> Probe(s"the audit probe asked for -XX:MaxVectorSize=$bytes (${bytes * 8} bits)",
      Some(bytes))
  }.toMap

  /** Whether this run writes the census rather than checks it: `VARKA_AUDIT_REGEN=true`. */
  private val regenerating: Boolean = sys.env.get("VARKA_AUDIT_REGEN").contains("true")

  /**
   * The `-XX:MaxVectorSize` a JVM asked for `probe`'s width ends up with, in bytes, read from a
   * `-XX:+PrintFlagsFinal -version` run of this suite's own `java`, which takes well under a
   * second. A host caps a request it cannot run - an AVX2 host asked for 64 bytes runs 32 - and
   * the JVM with no request runs the most the host can. So on a 256-bit runner the preferred
   * probe and the ones asked for 32 and 64 bytes would be one JVM run three times, about 250 s
   * each on four cores (VARKA-695). The width flag is the only one a forced probe sets, and on
   * the laptop the whole flag dump of a JVM asked for 64 bytes matched the default JVM's but for
   * the randomised `SharedBaseAddress`, so equal answers mean the same probe. `None`, and the
   * probe runs, when the answer cannot be read.
   */
  private def finalMaxVectorSize(probe: Probe): Option[Int] = {
    val command = new java.util.ArrayList[String]()
    command.add(new File(new File(System.getProperty("java.home"), "bin"), "java").getPath)
    probe.maxVectorSizeBytes.foreach(b => command.add(s"-XX:MaxVectorSize=$b"))
    command.add("-XX:+PrintFlagsFinal")
    command.add("-version")
    var bytes: Option[Int] = None
    val read = Try(VarkaChildProcess.run(s"the flag query for ${probe.name}",
      new ProcessBuilder(command), 60, { line =>
        val words = line.trim.split("\\s+")
        // `intx MaxVectorSize = 32 {C2 product} {default}`
        if (words.length >= 4 && words(1) == "MaxVectorSize" && words(2) == "=") {
          bytes = words(3).toIntOption
        }
      }).requireSuccess(true))
    read.failed.foreach(e => logWarning(s"the flag query for ${probe.name} failed, so it runs", e))
    bytes.filter(_ => read.isSuccess)
  }

  /** A line in the suite's log and on stdout, which a CI unit's run.log keeps. */
  private def report(line: String): Unit = {
    logInfo(line)
    // scalastyle:off println
    println(s"VARKA-AUDIT-PROBE $line")
    // scalastyle:on println
  }

  /**
   * Which probes run, and for each probe that does not, the probe whose census stands for it.
   * The preferred probe comes first, then the forced ones from the narrowest; one whose JVM would
   * end at a `MaxVectorSize` an earlier probe runs is that probe's census again and is skipped,
   * so the census still has every width's refusals and the tests reading a forced probe read the
   * same answers. The preferred-again probe runs only when the census is regenerated.
   */
  private def probePlan(): (Seq[Probe], Map[Probe, Probe]) = {
    val firstAt = mutable.LinkedHashMap.empty[Int, Probe]
    val toRun = Seq.newBuilder[Probe]
    val standIns = Map.newBuilder[Probe, Probe]
    (preferredProbe +: widthsBytes.map(forcedProbes)).foreach { probe =>
      finalMaxVectorSize(probe) match {
        case Some(bytes) if firstAt.contains(bytes) =>
          val ranAs = firstAt(bytes)
          standIns += probe -> ranAs
          report(s"${probe.name} skipped: its JVM would run at -XX:MaxVectorSize=$bytes, " +
            s"the host's cap, as ${ranAs.name} does, so that probe's census stands for it")
        case found =>
          found.foreach(firstAt(_) = probe)
          toRun += probe
      }
    }
    if (regenerating) {
      toRun += preferredAgainProbe
    } else {
      report(s"${preferredAgainProbe.name} skipped: it serves only the test that two censuses " +
        "of one width agree, which runs when the census is regenerated (VARKA_AUDIT_REGEN=true)")
    }
    (toRun.result(), standIns.result())
  }

  /** Each probe's census or its failure; filled by `beforeAll`. */
  @volatile private var results: Map[Probe, Try[Census]] = Map.empty

  /**
   * Which phases a forced probe runs: `-Dvarka.widthAudit.forcedPhases`, `both` or `ragged`.
   * Under `ragged` each forced probe runs only its batch no lane count divides, which reaches
   * the loop body and the epilogue together; the preferred and preferred-again probes always run
   * both, since the preferred-width invariant tells their epilogue's refusals from their loop
   * body's. A ragged forced census is not the two batches' union in general: C2 can print a line
   * only when it compiles the loop body on the aligned first batch, so the census records the
   * phases it ran and compares only at equal state (VARKA-732).
   */
  private val forcedPhases: String = {
    val key = "varka.widthAudit.forcedPhases"
    sys.props.get(key).map { v =>
      val phases = v.trim
      if (phases != "both" && phases != "ragged") {
        throw new IllegalArgumentException(
          s"-D$key=$v is neither both nor ragged, such as -D$key=ragged")
      }
      phases
    }.getOrElse("both")
  }

  /**
   * How many child JVMs one probe's shapes are split over: `-Dvarka.widthAudit.shards`, an
   * integer from 1 to 8. Shard `k` of `n` runs the shapes whose index after the name filter is
   * `k` modulo `n`, and the censuses are merged; the class name keeps the full-list index, so a
   * shape's emitted class does not depend on `n`. A shard JVM builds every audited shape before
   * it filters, so each one pays the probe's setup (VARKA-695).
   */
  private val shards: Int = {
    val key = "varka.widthAudit.shards"
    sys.props.get(key).map { v =>
      v.trim.toIntOption.filter(n => n >= 1 && n <= 8).getOrElse(
        throw new IllegalArgumentException(
          s"-D$key=$v is not an integer from 1 to 8, such as -D$key=2"))
    }.getOrElse(1)
  }

  /**
   * How many child JVMs run at once: `-Dvarka.widthAudit.parallelProbes`, or one for every four
   * cores up to five, which is one on a four-core runner and five on the laptop's 24 cores; it
   * caps the JVMs, `probePlan`'s two to five probes each in `-Dvarka.widthAudit.shards` JVMs, so
   * a pool larger than that is idle.
   * On those 24 cores four at once took 326 s and five at once 262 s where one after another took
   * 762 s (`plans/m8/results/VARKA-626-regen-speedup.txt`), the slowest probe alone 252 s
   * (`VARKA-581-probe-times.txt`), so `childTimeoutSeconds` still holds for each.
   */
  private val parallelProbes: Int = {
    val key = "varka.widthAudit.parallelProbes"
    Option(System.getProperty(key)).map { v =>
      val n = scala.util.Try(v.toInt).getOrElse(0)
      require(n >= 1, s"$key must be a positive integer, got '$v'")
      n
    }.getOrElse {
      // A CI shard runs other test JVMs beside the audit, which the readings below do not cover,
      // so the default there is one at a time, as before.
      if (sys.env.contains("CI") || sys.env.contains("GITHUB_ACTIONS")) 1
      else math.max(1, math.min(5, Runtime.getRuntime.availableProcessors() / 4))
    }
  }

  /**
   * One probe's shards merged into the census the tests read. Every part's `preferredBits`,
   * `useAVX`, `conversionsFallBack`, `featuresFailure` and `subwordMasksFallBack` must be equal,
   * since they describe the probe's JVM and not the shapes it ran; `refusals`, `declined` and
   * `epilogueOnly` are unions whose key sets must be disjoint, since `inShard` assigns each shape
   * to one shard; `unattributed` is the parts' in shard order with repeats dropped; `times` is
   * summed field by field (each JVM's setup included).
   */
  private def mergeShards(probe: Probe, parts: Seq[Census]): Census = {
    def same[A](field: String, of: Census => A): A = {
      val values = parts.map(of).distinct
      if (values.length != 1) {
        throw new IllegalStateException(
          s"${probe.name}: the shards disagree on $field: ${values.mkString(", ")}")
      }
      values.head
    }
    def union[V](field: String, of: Census => Map[String, V]): Map[String, V] = {
      val merged = mutable.LinkedHashMap.empty[String, V]
      parts.foreach { part =>
        of(part).foreach { case (shape, value) =>
          if (merged.contains(shape)) {
            throw new IllegalStateException(
              s"${probe.name}: shape '$shape' is in more than one shard's $field")
          }
          merged(shape) = value
        }
      }
      merged.toMap
    }
    val times = parts.map(_.times)
    Census(
      same("preferredBits", _.preferredBits),
      same("useAVX", _.useAVX),
      same("conversionsFallBack", _.conversionsFallBack),
      same("featuresFailure", _.featuresFailure),
      union("refusals", _.refusals),
      union("declined", _.declined),
      parts.flatMap(_.unattributed).distinct,
      union("epilogueOnly", _.epilogueOnly),
      same("subwordMasksFallBack", _.subwordMasksFallBack),
      ProbeTimes(times.map(_.setupMs).sum, times.map(_.emitMs).sum, times.map(_.firstMs).sum,
        times.map(_.firstCompileMs).sum, times.map(_.secondMs).sum,
        times.map(_.secondCompileMs).sum, times.map(_.shapesTimed).sum))
  }

  /**
   * Runs the probes `probePlan` keeps, each in `shards` child JVMs, `parallelProbes` at a time,
   * before any test, so no test body waits on a child JVM: `beforeAll` is under neither
   * `VarkaTestWatchdog`'s cap nor `spark.test.timeout`, which both wrap a test body, and
   * `childTimeoutSeconds` bounds each child. A probe that fails is kept as its failure, so each
   * test that reads it fails naming it, and the tests that read none still run. A skipped probe
   * is given its stand-in's result.
   */
  override def beforeAll(): Unit = {
    super.beforeAll()
    val (probes, standIns) = probePlan()
    val pool = java.util.concurrent.Executors.newFixedThreadPool(parallelProbes)
    try {
      // One task per (probe, shard), probe by probe in the plan's order and shard 0 first, so
      // the queue keeps that order; the pool's size caps child JVMs, not probes.
      val running = probes.flatMap { probe =>
        (0 until shards).map { shard =>
          (probe, shard) -> pool.submit(
            new java.util.concurrent.Callable[(Probe, Int, Try[Census])] {
              override def call(): (Probe, Int, Try[Census]) = {
                val begun = System.nanoTime()
                val result = Try(audit(probe, shard))
                val seconds = (System.nanoTime() - begun) / 1000000000L
                // Whole seconds, truncated as the wall time is; a compilation time the JVM does
                // not report stays -1.
                def secs(ms: Long): String = if (ms < 0) "-1" else (ms / 1000).toString
                val detail = result.toOption.map { c =>
                  val t = c.times
                  s"; setup ${secs(t.setupMs)}, emit ${secs(t.emitMs)}, " +
                    s"first phase ${secs(t.firstMs)} (compiling ${secs(t.firstCompileMs)}), " +
                    s"second phase ${secs(t.secondMs)} (compiling ${secs(t.secondCompileMs)}), " +
                    s"over ${t.shapesTimed} shapes"
                }.getOrElse("")
                // On stdout too, which a unit's run.log keeps and the unit tests' log does not,
                // so that the next probe to pass its budget can be read against the others.
                report(s"${probe.name}${shardSuffix(shard)} took $seconds s on " +
                  s"${Runtime.getRuntime.availableProcessors()} processors$detail")
                (probe, shard, result)
              }
            })
        }
      }.toMap
      // Every task is waited for, and one that died of a fatal error is kept as its failure like
      // any other, so that no sibling's child JVM is left running behind a throw. A probe's
      // lowest-numbered failed shard is its failure, named as that shard; else its censuses merge.
      val ran = probes.map { probe =>
        val parts = (0 until shards).map { shard =>
          try {
            val (_, _, result) = running((probe, shard)).get()
            shard -> result
          } catch {
            case e: java.util.concurrent.ExecutionException => shard -> Failure(e.getCause)
          }
        }
        val failed = parts.collectFirst { case (shard, Failure(e)) => shard -> e }
        probe -> failed.map { case (shard, e) =>
          Failure(new RuntimeException(s"${probe.name}${shardSuffix(shard)} failed", e))
        }.getOrElse(Try(mergeShards(probe, parts.map(_._2.get))))
      }.toMap
      // A stand-in's failure is reported under the stand-in's name, so that no one looks for a
      // child JVM of the skipped probe, which never started.
      results = ran ++ standIns.map { case (skipped, ranAs) =>
        skipped -> ran(ranAs).recoverWith { case e =>
          Failure(new RuntimeException(
            s"${skipped.name} was not run; ${ranAs.name}, whose census stands for it, failed", e))
        }
      }
    } finally {
      pool.shutdownNow()
      pool.awaitTermination(1, java.util.concurrent.TimeUnit.MINUTES)
    }
  }

  /** The census of `probe`, or a failure of the calling test that names the probe. */
  private def census(probe: Probe): Census = results.get(probe) match {
    case Some(Success(c)) => c
    case Some(Failure(e)) => fail(s"${probe.name} failed: $e", e)
    case None => fail(s"${probe.name} never ran")
  }

  private def atPreferred: Census = census(preferredProbe)

  /** One census per distinct width the host can actually run; a capped request is dropped. */
  private def byWidth: Seq[(Int, Census)] = {
    val seen = mutable.LinkedHashMap.empty[Int, Census]
    widthsBytes.foreach { bytes =>
      val c = census(forcedProbes(bytes))
      if (!seen.contains(c.preferredBits)) seen(c.preferredBits) = c
    }
    seen.toSeq
  }

  private val magicForm = "magic form (useAVX = 2)"

  /**
   * C2 prints three kinds of line under `PrintIntrinsics` for a vector call it did not inline
   * on an attempt, and only one of them is a verdict. `not supported` is architectural: the
   * matcher has no lowering for that operation at that lane count and element type on this
   * machine, and no later attempt can change it - it is the kind behind the 128-bit collapse
   * `VARKA-152.md` 6.5 measured. `missing constant` says an argument was not yet a
   * constant when a *late* inline was first attempted; C2 retries late inlines after further
   * optimisation, so the line is not proof of a fallback in the final code - `i + 1` prints two
   * at 128 bits and the committed 128-bit results show it fully vectorised. `unbox failed`
   * says a vector value reached the call as a heap object, which is VARKA-55's boxing; here it
   * appears only once other kernels have been through the shared templates in the same JVM.
   * The invariant below and the committed census both rest on the first alone: the other two
   * depend on when C2 got to a method in the forked JVM, and the first regenerations after
   * VARKA-153 saw them appear and vanish on shapes nothing had touched, so a file that carried
   * them failed on a quiet tree and blessed whichever timing a regeneration had (VARKA-154).
   */
  private def isRefusal(line: String): Boolean = line.startsWith("not supported")

  /** How a decline is written into the census beside the `not supported` lines. */
  private def declinedLine(reason: String): String = "declined: " + reason

  /**
   * A census's verdict lines per shape: what the file pins and what two runs must agree on. A
   * shape the emitter declined has one line of its own, its reason, and no refusal lines; the
   * two kinds share the map because the table renders a row's width from its shape's entry.
   *
   * The refusal lines are sorted. C2 prints a method's refusals in the order it visits the call
   * sites, so a shape whose body is compiled under a different batch order prints the same lines
   * in a different order (VARKA-732); the census keeps the set, and the order here is the only
   * order two runs can be compared in.
   */
  private def verdicts(census: Census): Map[String, Seq[String]] = {
    val names = census.refusals.keySet ++ census.declined.keySet
    names.map { name =>
      name -> (census.refusals.getOrElse(name, Seq.empty).filter(isRefusal).sorted ++
        census.declined.get(name).map(declinedLine))
    }.toMap
  }

  /**
   * The one refusal a host class is known to have at its own width, and the emitter already
   * knows about: without AVX512DQ there is no vector lowering of the 64-bit lane's conversions
   * to and from double (`L2D`, `D2L`), which is why `VarkaEmitOptions.convertsFallBack` exists
   * and the magic form of the division was built (`VARKA-88.md` 9.2). C2 prints it as a
   * lane cast of four 64-bit lanes: `op=cast#<n>/3 vlen2=4 etype2=double|long ismask=0`.
   * The audit's first CI run confirmed it from the runner pool's EPYC 7763 at 256 bits, in
   * every shape that carries a 64-bit constant division and nowhere else. The invariant
   * expects it where the probe's JVM says its converts fall back - HotSpot's own feature list,
   * read by `VarkaHostIsa` in that JVM (VARKA-538) - rather than failing every AVX2 runner on
   * a fact the design records.
   */
  private def knownConversionRefusal(conversionsFallBack: Boolean, line: String): Boolean =
    conversionsFallBack &&
      line.startsWith("not supported") && line.contains("op=cast#") &&
      line.contains("ismask=0") &&
      (line.contains("etype2=double") || line.contains("etype2=long"))

  /**
   * The refusal a host without AVX-512BW meets in the epilogue of a kernel that moves a narrow
   * value under a mask: C2 has no x86 lowering of a masked `BYTE` or `SHORT` store, nor of a
   * masked one's load past a segment's end, there (`x86.ad` refuses `LoadVectorMasked` and
   * `StoreVectorMasked` for a subword type without `avx512bw`), and prints
   * `op=loadMasked` or `op=storeMasked` with `etype=byte` or `etype=short`. Only the epilogue
   * phase's batches reach those calls, so the line is admitted where that phase alone printed it
   * for the shape, `epilogueOnly`, and nowhere in a loop body. The int-driven and narrow-driven
   * epilogues still take the masked forms; they are row 550's work list (`VARKA-550.md` 2.2).
   */
  private def knownEpilogueRefusal(
      subwordMasksFallBack: Boolean, epilogueOnly: Set[String], line: String): Boolean =
    subwordMasksFallBack && epilogueOnly.contains(line) && maskedSubwordMemory(line)

  /**
   * Whether the probe's host is known to lack AVX-512BW: an x86 JVM whose feature list was read
   * and does not name it. An unread list admits nothing, as for the converts.
   */
  private def subwordMasksFallBack(featuresFailure: Option[String], features: String): Boolean =
    VarkaHostIsa.isX86(System.getProperty("os.arch", "")) && featuresFailure.isEmpty &&
      features.nonEmpty && !VarkaHostIsa.hasFeature(features, "avx512bw")

  /** Whether `line` is C2's refusal of a masked `BYTE` or `SHORT` load or store. */
  private def maskedSubwordMemory(line: String): Boolean =
    line.startsWith("not supported: op=") &&
      (line.contains("op=loadMasked ") || line.contains("op=storeMasked ")) &&
      (line.contains(" etype=byte ") || line.contains(" etype=short "))

  /**
   * The shapes the defaults' unknown emit level declines, the known limit of a host that may lack
   * AVX512DQ (VARKA-343): the BIGINT conversions to FLOAT and DOUBLE and the floating ones to
   * BIGINT, over a bare column or under a decimal's widening; time_from_seconds over a DOUBLE
   * or FLOAT, whose last step is that conversion (part 343b3), as timestamp_seconds' is; the
   * casts between a TIMESTAMP and a floating type, which hold one; and a day-time interval times
   * or over a DOUBLE or FLOAT, plain or in the try_ form, which converts its count of microseconds
   * to a DOUBLE first and the rounded result back (VARKA-342, VARKA-665). Any other shape
   * declining for that reason is a new limit and fails, where the committed census does not
   * record it.
   */
  private val unknownLevelShapes = Set(
    "CAST(l AS FLOAT)", "CAST(l AS DOUBLE)", "CAST(d9 AS DOUBLE)",
    "CAST(CAST(d9 AS DECIMAL(7, 2)) AS FLOAT)",
    "CAST(x AS BIGINT)", "try_cast(x AS BIGINT)", "CAST(f AS BIGINT)", "try_cast(f AS BIGINT)",
    "time_from_seconds(x)", "time_from_seconds(f)",
    "timestamp_seconds(x)", "timestamp_seconds(f)",
    "CAST(ts AS DOUBLE)", "CAST(ts AS FLOAT)", "CAST(x AS TIMESTAMP)", "CAST(f AS TIMESTAMP)",
    "dt * x", "dt * f", "dt / x", "dt / f", "try_multiply(dt, x)", "try_divide(dt, x)")

  /**
   * The declines the committed census records for one width, shape to the reason the file keeps
   * behind its `declined:` prefix, the same shape a live census's `declined` map has. Empty when
   * the file or the width is absent. A decline is the emitter's verdict on the shape, the width
   * and one fact of the host: x86 alone refuses long-lane masks at two lanes, and that refusal
   * comes first. So the x86 column's 128-bit reasons are the expectation of an x86 host, and an
   * aarch64 host of that width meets the next reason, the chain cap, for the shapes over it
   * (VARKA-712.md 9).
   */
  private def recordedDeclines(bits: Int): Map[String, String] = {
    val path = getWorkspaceFilePath("sql", "varka", "width_audit.json")
    if (!Files.exists(path)) {
      return Map.empty
    }
    val widths = new ObjectMapper()
      .readTree(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).get("widths")
    Option(widths).flatMap(w => Option(w.get(bits.toString))).map { at =>
      at.fieldNames().asScala.flatMap { shape =>
        at.get(shape).asScala.map(_.asText()).collectFirst {
          case line if line.startsWith("declined: ") => shape -> line.stripPrefix("declined: ")
        }
      }.toMap
    }.getOrElse(Map.empty)
  }

  /**
   * Every shape the committed census names for one width, emitted or declined. Both maps the
   * forced-128-bit test compares are empty since the part-form widening load, so a probe that
   * named no shape at all would agree with the file for the wrong reason; the test holds the
   * live shape set to these names.
   */
  private def recordedShapes(bits: Int): Set[String] = {
    val path = getWorkspaceFilePath("sql", "varka", "width_audit.json")
    if (!Files.exists(path)) {
      return Set.empty
    }
    val widths = new ObjectMapper()
      .readTree(new String(Files.readAllBytes(path), StandardCharsets.UTF_8)).get("widths")
    Option(widths).flatMap(w => Option(w.get(bits.toString)))
      .map(at => at.fieldNames().asScala.toSet).getOrElse(Set.empty)
  }

  /**
   * The declines at one width that the committed census does not record there, shape and reason
   * both. The subtraction is one-directional on purpose: a shape the emitter stopped declining
   * is a stale file for the next regeneration, not a failure of a host that cannot compare the
   * whole census, while an unrecorded decline - another shape, another reason, or any decline
   * at a width the file records none for - is exactly the regression the preferred-width test
   * exists to catch. "A decline is admitted only where the census records it" proves both
   * directions; the 128-bit test below applies it to a real four-int-lane census.
   */
  private def unexplainedDeclines(
      declined: Map[String, String], recorded: Map[String, String]): Map[String, String] =
    declined.filter { case (shape, line) => recorded.get(shape) != Some(line) }

  test("the coverage table's d18 IN row reaches the audit as an InSet") {
    // The optimizer hands this row to the compiler as an InSet of Decimals: its literals arrive
    // under the analyzer's widening cast, which is why the audit folds the row with
    // VarkaSqlResolve.inSetAsClaimed rather than matching Literals alone (VARKA-607).
    val sql = "d18 IN (11 to 16 decimal literals)"
    val doc = new ObjectMapper().readTree(coverageJson)
    val row = doc.get("expressions").elements().asScala
      .find(e => Option(e.get("sql")).exists(_.asText() == sql))
      .getOrElse(fail(s"coverage.json has no row '$sql'"))
    val executable = Option(row.get("executable")).map(_.asText()).getOrElse(sql)
    val catalyst = Option(row.get("catalyst"))
      .map(_.elements().asScala.map(_.asText()).toSet).getOrElse(Set.empty[String])
    assert(catalyst === Set("InSet"), s"the row's catalyst field is $catalyst")
    val columns = VarkaCoverageRows.columns(coverageJson.toPath)
    val in = VarkaWidthAuditShapes.parsedRow(executable, columns) match {
      case i: In => i
      case other => fail(s"the row's spelling parsed to ${other.getClass.getSimpleName}")
    }
    assert(in.list.exists(!_.isInstanceOf[Literal]),
      "every element is a Literal, so a rule matching Literals alone would rewrite the row")
    val resolved = VarkaWidthAuditShapes.resolvedRow(executable, catalyst, columns)
    assert(resolved.isInstanceOf[InSet],
      s"the audit resolved the row to ${resolved.getClass.getSimpleName}: $resolved")
    // The audit's own path, with the two-lane refusal off: on every host the row is a shape,
    // not a decline. The two forms lower alike, so the census alone cannot tell which one was
    // audited (VARKA-615).
    def audited(entries: Seq[VarkaWidthAuditShapes.Entry]): VarkaWidthAuditShapes.Entry =
      entries.find(_.name == sql).getOrElse(fail(s"the audit has no entry for '$sql'"))
    val unrefused =
      VarkaWidthAuditShapes.coverageRows(coverageJson, VarkaAdmission.NO_HOST_REFUSAL, _ == sql)
    audited(unrefused) match {
      case _: VarkaWidthAuditShapes.Shape =>
      case other => fail(s"the audit did not compile the row with no host refusal: $other")
    }
    // On the host's terms, as the census records it: on an x86 host whose 64-bit species have
    // two lanes or fewer, C2 lowers no mask for a filter's condition, so the audit declines this
    // row's condition before its shape can matter; that decline is the row's answer there, and
    // any other decline is a failure (VARKA-607).
    audited(VarkaWidthAuditShapes.coverageRows(coverageJson)) match {
      case _: VarkaWidthAuditShapes.Shape =>
      case VarkaWidthAuditShapes.Declined(_, VarkaKernelPlan.TWO_LANE_CONDITION_REASON) =>
      case other =>
        fail(s"the audit declined the row on a condition other than the two-lane one: $other")
    }
  }

  test("at the host's preferred width, every shape is emitted and C2 has a lowering for every " +
      "Vector API call in it, the 64-bit converts below AVX-512 excepted") {
    val census = atPreferred
    // Every check below runs and the test fails once with all that they found, since each finding
    // is another fact of the host: a decline must not hide a refusal.
    val found = Seq.newBuilder[String]
    // A decline at the preferred width would mean a coverage row the default emission cannot
    // serve on the host it runs on, which no width choice explains - unless the committed
    // census records that decline for this width. Since the part-form widening load (VARKA-329)
    // the only ones recorded are `unknownLevelShapes`' (the BIGINT conversions to FLOAT and
    // DOUBLE, the floating ones to BIGINT, the seconds functions over a floating value, the
    // casts between a TIMESTAMP and one, and a day-time interval times or over one), which only an
    // x86 session's level fuses (VARKA-343, part 343L) and the defaults' unknown level, the one
    // the audit emits at, declines: the known limit, not a width's. Every other decline fails.
    val recorded = recordedDeclines(census.preferredBits)
    // A row only an x86 session's level fuses (VARKA-343, part 343L) declines at the
    // defaults' unknown level, which the audit emits at: the known limit, not a width's.
    val unexplained = unexplainedDeclines(census.declined, recorded)
      .filterNot { case (shape, reason) =>
        unknownLevelShapes.contains(shape) && VarkaMatrixRuns.isUnknownLevelDecline(reason)
      }
    if (unexplained.nonEmpty) {
      found += s"on $cpuModel at ${census.preferredBits} bits (UseAVX ${census.useAVX}), the " +
        s"emitter declined ${census.declined.size} shape(s), and the committed census records " +
        s"${recorded.size} for this width; ${unexplained.size} unexplained:\n" +
        unexplained.toSeq.sorted.map { case (name, reason) => s"  $name: $reason" }.mkString("\n")
    }
    // An x86 probe that could not read its feature list answers "converts" whatever its CPU,
    // so the converts' refusal it may meet is not admitted; that is the unread list, and it is
    // reported as such rather than as a refusal nobody expected.
    census.featuresFailure.filter(_ => VarkaHostIsa.isX86(System.getProperty("os.arch", "")))
      .foreach { failure =>
        // The opt-in magic-form shapes are outside the invariant below, so not here either.
        val converts = census.refusals.filter { case (name, _) => !name.contains(magicForm) }
          .values.flatten
          .filter(o => isRefusal(o) && knownConversionRefusal(conversionsFallBack = true, o))
        if (converts.nonEmpty) {
          found += s"on $cpuModel at ${census.preferredBits} bits (UseAVX ${census.useAVX}): " +
            s"feature list unreadable in the audit probe's JVM ($failure), so the converts' " +
            "refusal below cannot be keyed on its answer; an IllegalAccessException there means " +
            "the fork's --add-exports of java.base/jdk.internal.vm.vector is missing:\n" +
            converts.toSeq.distinct.map(o => s"    ** $o").mkString("\n")
        }
      }
    // The epilogues' masked subword refusals, admitted below, logged as the work list they are.
    val epilogueWork = census.epilogueOnly.map { case (name, ops) =>
      name -> ops.filter(maskedSubwordMemory)
    }.filter(_._2.nonEmpty)
    if (epilogueWork.nonEmpty) {
      logInfo(s"on $cpuModel at ${census.preferredBits} bits (UseAVX ${census.useAVX}), " +
        s"${epilogueWork.size} shape(s) refuse a masked subword load or store in their " +
        "epilogue alone:\n" + epilogueWork.toSeq.sortBy(_._1).map { case (n, ops) =>
          s"  $n\n" + ops.toSeq.sorted.map(o => s"    ** $o").mkString("\n")
        }.mkString("\n"))
    }
    val refused = census.refusals.map { case (name, ops) =>
      val epilogue = census.epilogueOnly.getOrElse(name, Set.empty[String])
      name -> ops.filter(o =>
        isRefusal(o) && !knownConversionRefusal(census.conversionsFallBack, o) &&
          !knownEpilogueRefusal(census.subwordMasksFallBack, epilogue, o))
    }.filter { case (name, ops) => ops.nonEmpty && !name.contains(magicForm) }
    if (refused.nonEmpty) {
      found += s"on $cpuModel at ${census.preferredBits} bits (UseAVX ${census.useAVX}), C2 " +
        s"refused a lowering in ${refused.size} shape(s):\n" +
        refused.toSeq.sortBy(_._1).map { case (n, ops) =>
          s"  $n\n" + ops.map(o => s"    ** $o").mkString("\n")
        }.mkString("\n")
    }
    val findings = found.result()
    if (findings.nonEmpty) {
      fail(findings.mkString("\n"))
    }
  }

  private def render(): String = {
    def ordinal(n: Int): String = {
      val suffix = if (n % 100 >= 11 && n % 100 <= 13) "th" else n % 10 match {
        case 1 => "st"
        case 2 => "nd"
        case 3 => "rd"
        case _ => "th"
      }
      s"$n$suffix"
    }
    // How the shapes were split over JVMs, in the census's own words.
    val jvms =
      if (shards == 1) {
        "taken in one JVM per width with the shapes run in this order"
      } else {
        s"taken in $shards JVMs per width, the first running the 1st, ${ordinal(shards + 1)}, " +
          s"${ordinal(2 * shards + 1)}... shape in this order, the second the 2nd, " +
          s"${ordinal(shards + 2)}..., and so on"
      }
    def ordered(pairs: (String, Any)*): java.util.LinkedHashMap[String, Any] = {
      val map = new java.util.LinkedHashMap[String, Any]()
      pairs.foreach { case (k, v) => map.put(k, v) }
      map
    }
    val widths = byWidth.map { case (bits, census) =>
      bits.toString -> ordered(verdicts(census).toSeq.sortBy(_._1).map { case (name, ops) =>
        name -> ops.asJava
      }: _*)
    }
    val doc = ordered(
      "generated_by" -> ("VarkaWidthAuditSuite; regenerate on the host named below with " +
        "VARKA_AUDIT_REGEN=true build/sbt 'catalyst/testOnly *VarkaWidthAuditSuite'"),
      "description" -> ("For every audited shape and every vector width this host can run, " +
        "the 'not supported' lines C2 printed under PrintIntrinsics for the shape's Vector " +
        s"API calls, $jvms. Each is a " +
        "refusal: that operation runs as a per-lane Java loop at that width. The two other " +
        "kinds of line C2 prints - 'missing constant', a first late-inline attempt it may " +
        "retry, and 'unbox failed', a vector reaching a call as a heap object once the shared " +
        "templates have seen other kernels - are not verdicts and are not recorded: they " +
        "depend on JIT timing in the probe and moved between runs of an unchanged tree. An " +
        "empty list is a shape C2 refused nothing in. A shape the compiler declines at a width " +
        "has no call for C2 to judge and is recorded as 'declined: <the compiler's reason>' " +
        "instead. No shape declines for want of a narrow lowering since VARKA-329's part-form " +
        "byte widening load. On an x86 host whose 64-bit species have two lanes or fewer the " +
        "compiler refuses every filter condition in a kernel driven at a 64-bit lane " +
        "(VARKA-503), so a predicate row with a conjunct over a column read on the long or " +
        "the double lane reads declined at that width, its reason naming that conjunct where " +
        "the row's other conjuncts fused. A predicate row that fuses in part for another " +
        "reason records its fused kernel. The census is a property of the CPU, the JDK and " +
        "the treatment it was taken under, so the host and the state are part of the record." +
        ((if (forcedPhases == "ragged") {
          " At the host's preferred width each shape runs a batch every lane count divides and " +
            "then one none divides, so its epilogue's refusals are told from its loop body's; " +
            "at a forced width it runs only the second batch, so a line C2 prints only when it " +
            "compiles the loop body on the aligned first batch is not recorded: a ragged forced " +
            "width can hold fewer lines than the same width's two batches."
        } else {
          " Each shape runs a batch every lane count divides and then one none divides, so " +
            "every width's column includes the epilogue's refusals."
        }) + " Two censuses compare only when their state blocks match.")),
      "host" -> ordered(
        "cpu" -> cpuModel,
        "arch" -> System.getProperty("os.arch"),
        "jdk" -> System.getProperty("java.runtime.version"),
        "preferred_bits" -> atPreferred.preferredBits,
        "use_avx" -> atPreferred.useAVX),
      // The treatment the census was taken under, beside the host it was taken on. A shape's
      // refusals are not a function of the CPU and the JDK alone: which lines C2 prints depends
      // on the batches and JVM layout it compiles the shape in (VARKA-732), so two censuses are
      // comparable only when this block matches. The check under `dev/` reads it.
      "state" -> ordered(
        "phases" -> forcedPhases,
        "shards" -> shards),
      "widths" -> ordered(widths: _*))
    new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(doc) + "\n"
  }

  test("two censuses of one width agree on their verdicts, whatever else C2 printed") {
    // The property the committed file rests on: a refusal is architectural and prints on
    // every run, where the other two kinds are timing and may not. A second probe at the
    // preferred width has to give the same verdict lines per shape as the first; the raw
    // line sets are allowed to differ, which is exactly why the file does not carry them.
    if (!regenerating) {
      cancel("the second probe at the preferred width runs only when the census is " +
        "regenerated (VARKA_AUDIT_REGEN=true), since only a regeneration writes what this guards")
    }
    val again = census(preferredAgainProbe)
    assert(again.preferredBits === atPreferred.preferredBits)
    assert(verdicts(again) === verdicts(atPreferred),
      "the verdict lines of two probes at one width differ, so the census is not a property " +
        "of the machine and the JDK alone")
  }

  test("sql/varka/width_audit.json is this host's census, per width") {
    val path = getWorkspaceFilePath("sql", "varka", "width_audit.json")
    if (regenerating) {
      Files.write(path, render().getBytes(StandardCharsets.UTF_8))
      logInfo(s"regenerated $path")
    } else {
      assert(Files.exists(path), s"$path is missing; generate it with\n" +
        "  VARKA_AUDIT_REGEN=true build/sbt 'catalyst/testOnly *VarkaWidthAuditSuite'")
      val committed = new String(Files.readAllBytes(path), StandardCharsets.UTF_8)
      val committedDoc = new ObjectMapper().readTree(committed)
      val committedHost = committedDoc.get("host").get("cpu").asText()
      if (committedHost != cpuModel) {
        cancel(s"the committed census is $committedHost's and this is $cpuModel; the census " +
          "is a property of the CPU and the treatment, so it is compared only where and as " +
          "it was taken")
      }
      // A census written before the `state` block was taken under the defaults.
      val committedState = Option(committedDoc.get("state"))
      val committedPhases = committedState.flatMap(s => Option(s.get("phases")))
        .map(_.asText()).getOrElse("both")
      val committedShards = committedState.flatMap(s => Option(s.get("shards")))
        .map(_.asInt()).getOrElse(1)
      if (committedPhases != forcedPhases || committedShards != shards) {
        cancel(s"the committed census was taken under phases=$committedPhases, " +
          s"shards=$committedShards and this run is phases=$forcedPhases, shards=$shards; " +
          "the census is a property of the treatment, so it is compared only at equal state")
      }
      val rendered = render()
      if (committed != rendered) {
        val before = new ObjectMapper().readTree(committed).get("widths")
        val after = new ObjectMapper().readTree(rendered).get("widths")
        val moved = Seq.newBuilder[String]
        // Both sides of the comparison: a shape or a width the committed file still pins but
        // this host no longer renders is a move too, not only one the render adds.
        val bitsNames = after.fieldNames().asScala.toSet ++ before.fieldNames().asScala
        bitsNames.toSeq.sorted.foreach { bits =>
          val b = Option(before.get(bits))
          val a = Option(after.get(bits))
          val shapeNames = a.map(_.fieldNames().asScala.toSet).getOrElse(Set.empty[String]) ++
            b.map(_.fieldNames().asScala.toSet).getOrElse(Set.empty[String])
          shapeNames.toSeq.sorted.foreach { shape =>
            val was = b.flatMap(n => Option(n.get(shape))).map(_.toString).getOrElse("(absent)")
            val now = a.flatMap(n => Option(n.get(shape))).map(_.toString).getOrElse("(absent)")
            if (was != now) moved += s"$bits bits: $shape: $was -> $now"
          }
        }
        val changes = moved.result()
        if (changes.isEmpty) {
          // The verdicts agree and only the provenance block differs - the JDK string after a
          // package update is the case that found this. The census is the verdicts; a new JDK
          // that changed none of them is worth a line, not a red suite, and the next
          // regeneration carries the new string.
          val committedJdk = new ObjectMapper().readTree(committed).get("host").get("jdk").asText()
          info(s"the committed census was taken on JDK $committedJdk and this host runs " +
            s"${System.getProperty("java.runtime.version")}; every verdict agrees, so the file " +
            "stands until the next regeneration updates its provenance")
        } else {
          fail("sql/varka/width_audit.json does not match what this host measures. If the " +
            "emitter or the JDK changed what C2 lowers, regenerate and say so in the plan. " +
            "What moved:\n  " + changes.mkString("\n  "))
        }
      }
    }
  }

  test("a decline is admitted only where the census records it, with its reason") {
    // The preferred-width test's allowance, proved in both directions without needing a
    // 128-bit host: a recorded decline passes, and a new shape, a different reason or an empty
    // record each fail. The reason is the one the file carried for `y1 < y2` at 128 bits before
    // the part-form widening load made that width emit it (VARKA-329).
    val reason = "a BYTE column has no widening load at 4 int lanes"
    val recorded = Map("y1 < y2" -> reason, "y1 = 5Y" -> reason)
    assert(unexplainedDeclines(recorded, recorded).isEmpty)
    assert(unexplainedDeclines(recorded + ("y1 <= y2" -> reason), recorded) ===
      Map("y1 <= y2" -> reason))
    assert(unexplainedDeclines(
      Map("y1 < y2" -> "a narrow column needs a baked int lane count to be widened"),
      recorded).nonEmpty)
    assert(unexplainedDeclines(recorded, Map.empty) === recorded)
  }

  test("the shards' censuses of a width merge into one, and a shard of other answers fails " +
      "the merge") {
    // Shard k of n runs the shapes whose index is k modulo n, so two shards' maps never share a
    // shape; a merge that kept one shard's map would still pass a census with that shard's shapes
    // alone, which is what this guards.
    val line = "not supported: arity=2 op=add vlen=4 etype=int ismask=0"
    def part(shapes: String*): Census = Census(512, 3, false, None,
      shapes.map(_ -> Seq(line)).toMap, Map.empty, Seq.empty,
      shapes.map(_ -> Set(line)).toMap, false,
      ProbeTimes(1, 2, 3, 4, 5, 6, shapes.size))
    val probe = Probe("test", None)
    val merged = mergeShards(probe, Seq(part("a", "b"), part("c", "a2")))
    assert(merged.refusals.keySet === Set("a", "b", "c", "a2"))
    assert(merged.epilogueOnly.keySet === Set("a", "b", "c", "a2"))
    assert(merged.times === ProbeTimes(2, 4, 6, 8, 10, 12, 4))
    // A field describing the probe's JVM disagrees: the merge names the field and the values.
    val other = part("d").copy(preferredBits = 256)
    val field = intercept[IllegalStateException](mergeShards(probe, Seq(part("a"), other)))
    assert(field.getMessage.contains("preferredBits"), field.getMessage)
    assert(field.getMessage.contains("256"), field.getMessage)
    // A shape two shards both ran: the merge names the shape.
    val twice = intercept[IllegalStateException](mergeShards(probe, Seq(part("a"), part("a"))))
    assert(twice.getMessage.contains("'a'"), twice.getMessage)
  }

  test("a forced 128-bit census declines exactly what the census records for 128 bits") {
    // What the preferred-width test does on a host whose own width is 128 bits, done here on
    // any host that can be asked for it: the real four-int-lane probe against the file's
    // 128-bit column, declines included. A decline is the emitter's verdict, not C2's, so a
    // host with a wider datapath measures what the recording host measured. The comparison is
    // both ways, so a decline the file does not record fails, as does a recorded decline the
    // probe no longer produces - the stale-file direction the one-way subtraction above leaves
    // to the next regeneration. Neither side has a line today: a TINYINT column reads a 64-bit
    // byte species and converts it in two parts at four int lanes, so every audited shape
    // emits there (VARKA-329). Both maps being empty, the shape names carry the test: the probe
    // must have named every shape the column records, or an empty census would agree with it.
    val census = this.census(forcedProbes(16))
    if (census.preferredBits != 128) {
      cancel("this host cannot be asked for 128-bit vectors, so its 128-bit declines are not " +
        s"measured; asked for 16 bytes, it ran ${census.preferredBits} bits")
    }
    val recordedNames = recordedShapes(128)
    val liveNames = census.refusals.keySet ++ census.declined.keySet
    assert(recordedNames.nonEmpty && recordedNames.subsetOf(liveNames),
      "the forced 128-bit probe must name every shape the census records for that width, or " +
        "two empty decline maps agree for the wrong reason; not named by the probe:\n  " +
        (recordedNames -- liveNames).toSeq.sorted.mkString("\n  "))
    val recorded = recordedDeclines(128)
    val unexplained = unexplainedDeclines(census.declined, recorded)
    val stale = unexplainedDeclines(recorded, census.declined)
    assert(unexplained.isEmpty && stale.isEmpty,
      "at 128 bits the emitter and the census disagree on what declines:\n" +
        (unexplained.map { case (name, reason) => s"  declined, not recorded: $name: $reason" } ++
          stale.map { case (name, reason) => s"  recorded, not declined: $name: $reason" })
          .mkString("\n"))
  }

  /**
   * Fails on a feature read that failed for a cause this tree controls, and names that cause.
   * `VarkaHostIsa` keeps the exception's `toString`, so the text starts with its class: an
   * inaccessible method is the missing --add-exports (`fix` says where it belongs) and fails. A
   * garbled probe line, whose failure text is unknown, fails too, before any class is matched in
   * it, since the class there may come from a glued record. Any other cause - a JDK without the
   * method or its class, a native that is not registered - is the JDK's, not the tree's, so the
   * test is cancelled with a log line.
   */
  private def holdFeatureRead(jvm: String, failure: Option[String], fix: String): Unit =
    failure.foreach { text =>
      if (text.startsWith(FEATURES_FAILURE_UNKNOWN)) {
        fail(s"$jvm's feature read cannot be judged: $text")
      } else if (Seq("IllegalAccessException", "InaccessibleObjectException", "does not export")
          .exists(text.contains)) {
        fail(s"$jvm could not read its feature list: the query is not exported to it ($text); " +
          fix)
      } else {
        logInfo(s"$jvm's JDK has no usable HotSpot feature query ($text), so the host's answer " +
          "cannot be checked here")
        cancel(s"$jvm's JDK has no usable HotSpot feature query: $text")
      }
    }

  test("a masked subword load or store is admitted only where the epilogue alone refused it") {
    // The preferred-width invariant's second allowance (VARKA-550): the line C2 prints for a
    // masked byte store without AVX-512BW passes where the shape's epilogue phase alone printed
    // it, and fails where the loop body's phase printed it too, or on a host with AVX-512BW, as
    // any other refusal does.
    val store = "not supported: op=storeMasked vlen=8 etype=byte mismatched_ms=0"
    val load = "not supported: op=loadMasked vlen=16 etype=short mismatched_ms=0"
    val intStore = "not supported: op=storeMasked vlen=8 etype=int mismatched_ms=0"
    assert(knownEpilogueRefusal(subwordMasksFallBack = true, Set(store, load), store))
    assert(knownEpilogueRefusal(subwordMasksFallBack = true, Set(store, load), load))
    assert(!knownEpilogueRefusal(subwordMasksFallBack = false, Set(store, load), store))
    assert(!knownEpilogueRefusal(subwordMasksFallBack = true, Set(load), store))
    assert(!knownEpilogueRefusal(subwordMasksFallBack = true, Set(intStore), intStore))
    assert(!knownEpilogueRefusal(subwordMasksFallBack = true, Set.empty, store))
  }

  test("the converts' refusal is admitted only where the host says its converts fall back") {
    // Test 3.5 of VARKA-538: the key is the host's answer, so a fallback host reported as
    // converting must fail the preferred-width invariant on the L2D/D2L line, and a host that
    // falls back must admit it, while any other refusal fails either way.
    val l2d = "not supported: arity=1 op=cast#2/3 vlen2=4 etype2=double ismask=0"
    val other = "not supported: arity=2 op=mul vlen=4 etype=long ismask=0"
    assert(knownConversionRefusal(conversionsFallBack = true, l2d))
    assert(!knownConversionRefusal(conversionsFallBack = false, l2d))
    assert(!knownConversionRefusal(conversionsFallBack = true, other))
    // The probe's own answer keys its census, and on x86 an unread list answers "converts"
    // whatever the CPU, so both JVMs must read it there: the fork through audit()'s
    // --add-exports, this JVM through the build's. A dropped export fails here rather than
    // quietly turning every DQ-less host into one whose converts the census expects to lower.
    val suite = VarkaHostIsa.host()
    if (suite.x86()) {
      holdFeatureRead("the audit probe's JVM", atPreferred.featuresFailure,
        "audit() must pass --add-exports of java.base/jdk.internal.vm.vector")
      holdFeatureRead("this JVM", Option(suite.failure()),
        "the build's test options must export java.base/jdk.internal.vm.vector")
    }
    // The two answers are held to each other only like for like. The fork inherits none of this
    // JVM's -XX options, so a suite run under -XX:UseAVX=2 on an AVX-512 host answers
    // differently from a fork at the host's level; they are compared only at one level.
    if (atPreferred.useAVX == VarkaEmitOptions.HOST_USE_AVX && suite.readable() &&
        atPreferred.featuresFailure.isEmpty) {
      assert(atPreferred.conversionsFallBack === suite.conversionsFallBack(),
        s"at UseAVX ${atPreferred.useAVX} the probe's JVM and the suite's disagree on the " +
          s"converts; the suite read [${suite.features()}]")
    } else {
      logInfo(s"the probe's answer is not compared with this JVM's: the probe ran at UseAVX " +
        s"${atPreferred.useAVX} (read failure: ${atPreferred.featuresFailure}), this JVM at " +
        s"${VarkaEmitOptions.HOST_USE_AVX} (read failure: ${Option(suite.failure())})")
    }
  }
}
