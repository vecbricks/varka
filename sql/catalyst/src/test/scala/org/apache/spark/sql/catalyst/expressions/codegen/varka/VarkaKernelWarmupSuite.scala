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

import java.lang.foreign.{Arena, ValueLayout}
import java.lang.management.ManagementFactory
import javax.management.ObjectName

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.Using

import org.apache.spark.SparkFunSuite
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmth.State
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmupProbe._
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmupProbe.Nulls
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.C2Code
import org.apache.spark.sql.varka.execution.VarkaFusedProjection_wAllocating

/**
 * The kernel warm-up (`VARKA-212.md` 10): the copy of a batch it runs on, its verdict on a
 * real emitted kernel - which must cover both of the kernel's drivers, whichever kind of batch
 * claimed the warm-up - its release when the shape leaves the cache, and the compiler directive
 * that keeps C1 off the warmed kernel classes so the verdict can arrive at all.
 *
 * The six tests of the verdict run each warm-up in a JVM of its own, through
 * [[VarkaKernelWarmupProbe]]: a verdict is a JIT outcome, and a kernel compiled late in the
 * shared test JVM - after a suite has run a kernel of a second vector species there - boxes every
 * operation and never earns it. The rest of the suite runs in the shared JVM, since nothing it
 * asserts depends on what the JIT made of a kernel.
 *
 * A probe's JVM gets this JVM's matrix configuration and its width flags rewritten for the
 * configuration's int lane count ([[VarkaChildProcess.vectorFlags]]), so the probe's preferred
 * species is the kernel's; its support line reports the lanes this host could make, and a test
 * cancels only where the host could not make the configuration's lane count. It does
 * not get the memory sanitizer: the probe measures what C2 made of a kernel, and a sanitized call
 * deoptimises warm code compiled outside the sanitizer's window (`VARKA-400.md` 2). Nor does it
 * get `-XX:ActiveProcessorCount`, so its compiler threads follow the machine's processors.
 *
 * The forked tests' subject is what the JIT makes of a kernel, so they are tagged
 * `VarkaMatrix.C2Code`: under the option matrix they run only where a configuration changes what
 * C2 is given beyond the bytes (a lane count, the half species, `useAVX`), and the defaults' run
 * checks the warm-up on the kernels users run. The rest of the suite runs under every
 * configuration.
 */
class VarkaKernelWarmupSuite extends SparkFunSuite with VarkaTestWatchdog {

  /** The lines a probe printed after `prefix`, one per such line. */
  private def marked(lines: Seq[String], prefix: String): Seq[String] =
    lines.flatMap(VarkaProbeOutput.after(_, prefix)).map(_.trim)

  /** `key=value` fields of a marker line, where a field named `outcome` takes the rest. */
  private def fields(line: String): Map[String, String] = {
    val at = line.indexOf("outcome=")
    val (head, rest) =
      if (at < 0) (line, None) else (line.substring(0, at), Some(line.substring(at)))
    (head.trim.split("\\s+").toSeq ++ rest).filter(_.contains("=")).map { kv =>
      val i = kv.indexOf('=')
      kv.substring(0, i) -> kv.substring(i + 1)
    }.toMap
  }

  /**
   * What one warm-up claimed by a batch with `claimed` nulls came to, in a JVM of its own: the
   * probe's support line and outcome line as fields, the allocation of the calls it measured
   * after the verdict, by the batch served, the same calls through the kernel's own `run`, and
   * its JIT state line after those calls.
   */
  private case class Forked(support: Map[String, String], outcome: Map[String, String],
      allocated: Map[String, Long], ownRun: Map[String, Long], jit: String,
      later: Map[String, (Long, Long)] = Map.empty, laterJit: String = "no later state printed")

  /**
   * One child per test, so a test's child at its budget, 540 s at the watchdog's ten minutes,
   * ends before the test's cap; the probe's own warm-up deadline is 120 s.
   */
  private def childBudgetSeconds: Long = VarkaChildProcess.budgetSeconds(watchdogMinutes, 1)

  /** The preferred int lanes a probe support line reports, or None for another line. */
  private def preferredLanes(line: String): Option[Int] =
    if (!line.startsWith(SUPPORT_PREFIX)) None
    else fields(line).get("preferredLanes").map(_.toInt)

  private def warmUpInFork(claimed: Nulls, wide: Boolean = false,
      others: Boolean = false): Forked = {
    val lanes = VarkaMatrix.base.lanesOverride()
    // Two int lanes are vectors of 64 bits, which no host prefers: the child would box until its
    // deadline, and the released verdict would say nothing of a kernel a query runs.
    assume(lanes != 2, "two int lanes are 64-bit vectors, whose kernels box")
    val vectorFlags = VarkaChildProcess.vectorFlags(lanes)
    val config = VarkaMatrix.config
    val matrixConfig = if (config.isEmpty) Nil else Seq(s"-D${VarkaMatrix.PROPERTY}=$config")
    val command = VarkaChildProcess.javaCommand(
      (Seq("-Xmx1g", "-Dvarka.warmup.deadlineSeconds=120") ++ vectorFlags.asScala ++
        matrixConfig).asJava,
      classOf[VarkaKernelWarmupProbe].getName,
      (Seq(claimed.word) ++ (if (wide) Seq("wide") else Nil) ++
        (if (others) Seq("others") else Nil)).asJava)
    val what = s"$suiteName's warm-up probe of a batch with $claimed" +
      (if (wide) ", wide" else "") + (if (others) ", after other kernels" else "")
    val stop = new VarkaChildProcess.StopChild
    val lines = mutable.ArrayBuffer.empty[String]
    // A probe that cannot make the lanes never earns its verdict: stop it at its support line
    // instead of waiting out a warm-up whose outcome the test cancels on.
    val child = try {
      Some(VarkaChildProcess.run(what, new ProcessBuilder(command), childBudgetSeconds, line => {
        lines += line
        preferredLanes(line).foreach { preferred =>
          if (lanes != 0 && preferred != lanes) {
            throw stop
          }
        }
      }))
    } catch {
      case e if e eq stop => None
    }
    val tail = child.map(_.lastLines()).getOrElse(lines.mkString("\n"))
    child.foreach(_.requireSuccess(true))
    if (child.nonEmpty) {
      assert(marked(lines.toSeq, DONE_PREFIX) == Seq("status=0"), tail)
    }
    val support = marked(lines.toSeq, SUPPORT_PREFIX)
    assert(support.size == 1, tail)
    Forked(fields(support.head), marked(lines.toSeq, OUTCOME_PREFIX).headOption.map(fields)
      .getOrElse(Map.empty), marked(lines.toSeq, ALLOC_PREFIX).map(fields)
      .map(f => f("served") -> f("bytes").toLong).toMap,
      marked(lines.toSeq, OWN_RUN_PREFIX).map(fields).map(f => f("served") -> f("bytes").toLong)
        .toMap,
      marked(lines.toSeq, JIT_PREFIX).headOption.getOrElse("no JIT state printed"),
      marked(lines.toSeq, LATER_PREFIX).map(fields)
        .map(f => f("served") -> (f("bytes").toLong, f("own").toLong)).toMap,
      marked(lines.toSeq, LATER_JIT_PREFIX).headOption.getOrElse("no later state printed"))
  }

  /**
   * Cancels a forked compile test when the probe could not make the configuration's int lane
   * count. [[VarkaChildProcess.vectorFlags]] starts the probe at `4 * lanes` bytes, but a host
   * narrower than that falls back to its widest, and the kernel is then a second species beside
   * the probe's preferred one: the template warm-up compiles the Vector API's shared templates
   * for the preferred species, so the kernel boxes its every operation and never earns the
   * verdict (`vector-api-and-width.md`, "two species in one JVM is a box per iteration").
   */
  private def assumeOneSpecies(support: Map[String, String]): Unit = {
    val lanes = VarkaMatrix.base.lanesOverride()
    if (lanes != 0) {
      val preferred = support("preferredLanes").toInt
      assume(preferred == lanes,
        s"this host cannot make $lanes int lanes (preferred $preferred at " +
          s"MaxVectorSize=${4 * lanes})")
    }
  }

  test("the copy repeats a short batch's rows and validity bits, bit offsets included") {
    val arena = Arena.ofConfined()
    try {
      val rows = 5
      val batch = dates(arena, rows, Nulls.SOME_NULLS)
      val (data, validity) = (batch.data, batch.validity)
      val dataCopy = arena.allocate(VarkaKernelWarmup.SNAPSHOT_ROWS * 4L)
      val validityCopy = arena.allocate(VarkaKernelWarmup.SNAPSHOT_ROWS / 8L)
      VarkaKernelWarmup.tileData(data.address(), 4, rows, dataCopy)
      VarkaKernelWarmup.tileValidity(validity.address(), rows, validityCopy)
      (0 until VarkaKernelWarmup.SNAPSHOT_ROWS).foreach { r =>
        val s = r % rows
        assert(dataCopy.getAtIndex(ValueLayout.JAVA_INT, r) ===
          data.getAtIndex(ValueLayout.JAVA_INT, s), s"row $r")
        val bit = (validityCopy.get(ValueLayout.JAVA_BYTE, r / 8) >> (r % 8)) & 1
        assert(bit === (if (s % 7 == 3) 0 else 1), s"validity of row $r")
      }
    } finally {
      arena.close()
    }
  }

  test("a probe's width flag replaces this JVM's and keeps its instruction set") {
    // Two width flags reaching one JVM would let the later one win silently, so a lane count
    // rewrites the flag a runner passes rather than adding a second one.
    val replaced = VarkaChildProcess.vectorFlags(
      Seq("-XX:MaxVectorSize=32", "-XX:UseAVX=2", "-Xmx1g").asJava, 4)
    assert(replaced.asScala.toSeq === Seq("-XX:MaxVectorSize=16", "-XX:UseAVX=2"))
    val added = VarkaChildProcess.vectorFlags(Seq("-XX:UseAVX=2").asJava, 16)
    assert(added.asScala.toSeq === Seq("-XX:UseAVX=2", "-XX:MaxVectorSize=64"))
    val own = VarkaChildProcess.vectorFlags(
      Seq("-XX:MaxVectorSize=32", "-XX:UseAVX=2").asJava, 0)
    assert(own.asScala.toSeq === Seq("-XX:MaxVectorSize=32", "-XX:UseAVX=2"))
  }

  test("a warm-up runs a new kernel until it no longer allocates, and says it is compiled",
      C2Code) {
    val run = warmUpInFork(Nulls.SOME_NULLS)
    assumeOneSpecies(run.support)
    assume(run.support("sampler") == "true", "thread allocation accounting unavailable")
    val o = run.outcome
    assert(o("queued") == "true", "the warm-up was not queued")
    assert(o("idle") == "true", "the warm-up did not finish within the probe's wait")
    assert(o("matches") == "true", o("outcome"))
    assert(o("state") == State.COMPILED.toString, o("outcome"))
    assert(o("entryState") == State.COMPILED.toString && o("ready") == "true", o)
    // The verdict's evidence: the first probe boxed, the last one did not.
    assert(o("last").toLong * VarkaKernelWarmup.COMPILED_DROP <= o("first").toLong, o("outcome"))
  }

  test("a wide shape warmed after an unwarmed kernel took the templates to C2 still compiles",
      C2Code) {
    // The order of VarkaColdStartBenchmark, and of any JVM whose first vector code is not a
    // warm-up: a kernel runs unwarmed first, its interpreted calls take the shared Vector API
    // templates to their standalone C2 compiles, and only then does a shape warm. Before
    // VARKA-389 the template warm-up ran at that point, deoptimised those compiles, and a wide
    // kernel, which inlines each template hundreds of times, summed the decompile count past
    // C2's cutoff and was released at the deadline on every machine (`VARKA-389.md` 8.4a). The
    // probe's wide shape is the benchmark's at sixteen entries, four groups of four outputs; the
    // JVM is the probe's own, so no earlier suite can have warmed the templates first.
    // The template warm-up's table-lookup gathers (VARKA-774) are what this shape guards: its
    // `gathers` calls the gather at three widths beside the preferred one, and a gather at the
    // preferred width alone released this shape (`VARKA-774.md`, 774a2's notes).
    val run = warmUpInFork(Nulls.SOME_NULLS, wide = true)
    assumeOneSpecies(run.support)
    assume(run.support("sampler") == "true", "thread allocation accounting unavailable")
    assume(run.support("canWarm") == "true", "this JVM cannot warm kernels")
    val o = run.outcome
    assert(o("queued") == "true" && o("idle") == "true", o)
    assert(o("matches") == "true", o("outcome"))
    assert(o("state") == State.COMPILED.toString, o("outcome"))
  }

  Seq(Nulls.NO_NULLS, Nulls.SOME_NULLS, Nulls.ALL_NULL).foreach { claimed =>
    // The shape has two groups whose loop methods compile one after the other, and the verdict
    // must wait for both: on a starved machine a verdict read from short calls came while the
    // light group's loop was still interpreted, and these calls, 1024 rows each, boxed in it
    // (VARKA-221.md 2). The calls asserted on take the entry the evaluator and the warm-up take,
    // whose code the verdict read; the same calls through the kernel's own `run`, a chain the
    // warm-up does not wait for, are reported beside them and not asserted (VARKA-398.md 3,
    // row 405).
    test(s"after a warm-up claimed by a batch with $claimed, both drivers run without boxing " +
        "through the entry the evaluator calls", C2Code) {
      val run = warmUpInFork(claimed)
      assumeOneSpecies(run.support)
      assume(run.support("sampler") == "true", "thread allocation accounting unavailable")
      assume(run.support("canWarm") == "true", "this JVM cannot warm kernels")
      val o = run.outcome
      assert(o("queued") == "true" && o("idle") == "true", o)
      assert(o("matches") == "true", o("outcome"))
      assert(o("state") == State.COMPILED.toString, o("outcome"))
      // A compiled call allocates only its driver's memory segments, a few hundred bytes a
      // column; an interpreted one boxes every vector operation, tens of kilobytes a call.
      val limit = 16L * VarkaKernelWarmup.SEGMENT_BYTES_PER_COLUMN * (1 + NUM_OUTPUTS) +
        VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES
      val ownRun = Seq(Nulls.NO_NULLS, Nulls.SOME_NULLS)
        .map(served => s"$served ${run.ownRun.getOrElse(served.word, -1L)} bytes").mkString(", ")
      info(s"through the kernel's own run, not asserted: $ownRun; ${run.jit}")
      Seq(Nulls.NO_NULLS, Nulls.SOME_NULLS).foreach { served =>
        val allocated = run.allocated(served.word)
        assert(allocated <= limit,
          s"batches with $served allocated $allocated bytes after a warm-up claimed by a batch " +
            s"with $claimed (${o("outcome")}); through the kernel's own run, not asserted: " +
            s"$ownRun; ${run.jit}")
      }
    }
  }

  test("a kernel stays free of boxing through the evaluator's entry after other kernel " +
      "classes have been warmed through the same default method", C2Code) {
    // The executor's situation: one JVM warms shape after shape through
    // `VarkaFusedKernel.run`'s scratch default method. While only the first kernel's class has
    // reached it, C2 compiles that method with the whole kernel inlined and the verdict reads that
    // code; a second and third class fail the compile's class check and a task's calls of the
    // first kernel can fall back on its own `run` chain. That chain has C2 code by then
    // (VARKA-405.md 2), and this holds it there: the limits are the ones of the test above, read
    // after three more shapes have warmed.
    val run = warmUpInFork(Nulls.SOME_NULLS, others = true)
    assumeOneSpecies(run.support)
    assume(run.support("sampler") == "true", "thread allocation accounting unavailable")
    assume(run.support("canWarm") == "true", "this JVM cannot warm kernels")
    val o = run.outcome
    assert(o("queued") == "true" && o("idle") == "true", o)
    assert(o("state") == State.COMPILED.toString, o("outcome"))
    val limit = 16L * VarkaKernelWarmup.SEGMENT_BYTES_PER_COLUMN * (1 + NUM_OUTPUTS) +
      VarkaAllocationSampler.FIXED_ALLOWANCE_BYTES
    assert(run.later.keySet == Set("none", "some"), run.laterJit)
    info(s"after three more shapes: ${run.later}; ${run.laterJit}")
    Seq(Nulls.NO_NULLS, Nulls.SOME_NULLS).foreach { served =>
      val (entry, own) = run.later(served.word)
      assert(entry <= limit && own <= limit,
        s"batches with $served allocated $entry bytes through the evaluator's entry and $own " +
          s"through the kernel's own run, against $limit, after three more shapes warmed " +
          s"(${o("outcome")}); ${run.laterJit}")
    }
  }

  test("the copy gives a null row the first valid value, so a dense call reads real dates") {
    val arena = Arena.ofConfined()
    try {
      val rows = VarkaKernelWarmup.SNAPSHOT_ROWS
      val batch = dates(arena, rows, Nulls.SOME_NULLS)
      val (data, validity) = (batch.data, batch.validity)
      VarkaKernelWarmup.fillNullRows(data, 4, validity)
      (0 until rows).foreach { r =>
        val expected = if (r % 7 == 3) 18262 else 18262 + r % 1460
        assert(data.getAtIndex(ValueLayout.JAVA_INT, r) === expected, s"row $r")
      }
    } finally {
      arena.close()
    }
  }

  test("a shape that leaves the cache stops its warm-up and is ready for its tasks") {
    assume(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable")
    val cache = new VarkaShapeCacheImpl(8)
    val warmed = warm(cache, 1000, Nulls.SOME_NULLS)
    val (entry, queued) = (warmed.entry, warmed.queued)
    assert(queued, "the warm-up was not queued")
    cache.invalidateAll()
    assert(VarkaKernelWarmup.awaitIdle(150000),
      "the warm-up did not finish within the probe's wait")
    val outcome = VarkaKernelWarmup.recentOutcomes().asScala.last
    assert(outcome.shapeHash() === entry.shapeHash())
    // The eviction released the shape while its warm-up was queued or had barely begun, so the
    // job stopped at once rather than running to a verdict for a class no task uses.
    assert(entry.warmth().state() === State.RELEASED)
    assert(outcome.state() === State.RELEASED, outcome)
    assert(outcome.calls() < VarkaKernelWarmup.SPIN_CALLS, outcome)
  }

  test("a kernel is settled once its allocation stays the same between two looks at an idle C2") {
    val steady = VarkaKernelWarmup.STEADY_PROBES
    // The probe that settles the kernel, if one does, and how often C2's load was read.
    def settledAt(bytes: Iterator[Long], loads: Int*): (Option[Int], Int) = {
      val settling = new VarkaKernelWarmup.Settling
      var looks = 0
      val load: java.util.function.IntSupplier = () => {
        looks += 1
        loads(math.min(looks, loads.size) - 1)
      }
      val probe = bytes.zipWithIndex.collectFirst { case (b, k) if settling.settled(b, load) => k }
      (probe, looks)
    }
    def same: Iterator[Long] = Iterator.fill(6 * steady)(475520L)
    assert(settledAt(same, 0) === (Some(2 * steady), 2))
    // A loop whose compile waits allocates the same in each probe too: C2 is not idle then.
    assert(settledAt(same, 1) === (None, 5))
    assert(settledAt(same, 0, 1, 0, 0) === (Some(4 * steady), 4))
    // A load that cannot be read says nothing.
    assert(settledAt(same, -1) === (None, 5))
    // A compile that lands changes the bytes, and the stretch begins again.
    val landing = Iterator.fill(2 * steady)(900000L) ++ same
    assert(settledAt(landing, 0) === (Some(4 * steady), 3))
    // Allocation that never stays the same never asks C2, whose answer stops the JVM each time.
    assert(settledAt(Iterator.tabulate(6 * steady)(k => 1000L + k % 2), 0) === (None, 0))
  }

  test("a loop method runs as C2's code by its own code or inlined into a newer caller's") {
    import VarkaKernelWarmup.KernelCode
    val loop = "loopMasked0([J[J)I"
    def compiled(codes: KernelCode*): Boolean =
      VarkaKernelWarmup.loopCompiled(codes.asJava, loop, false)
    def code(id: Long, tier: Int, state: Int, name: String): KernelCode =
      new KernelCode(id, tier.toString, state.toString, name + "([J[J)I")
    // What `try_cast(s1 AS TINYINT)` had on an EPYC 7763 at 128 bits, a minute after its last
    // compile: `run` holds the loop, whose own code is not entrant (`VARKA-680.md` 9.5).
    val inlined = Seq(code(37026, 4, 1, "loopMasked0"), code(37429, 4, 0, "run"),
      code(37286, 4, 1, "run"), code(37316, 4, 0, "runMasked"), code(37327, 4, 1, "loopMasked0"),
      code(37317, 4, 0, "epilogueMasked0"))
    assert(compiled(inlined: _*))
    assert(compiled(code(5, 4, 0, "loopMasked0")), "its own code is in use")
    assert(compiled(code(5, 4, 1, "loopMasked0"), code(6, 4, 0, "runMasked")))
    assert(compiled(code(5, 4, 1, "loopMasked0"), code(6, 4, 0, "stageMasked1")))
    // C2 never compiled the loop: it refused it, or nothing asked. A caller's code says nothing.
    assert(!compiled(code(6, 4, 0, "run"), code(7, 4, 0, "runMasked")))
    assert(!compiled(code(5, 3, 0, "loopMasked0"), code(6, 4, 0, "run")), "C1's code alone")
    // No caller's code that is C2's, in use, newer than the loop's and of the loop's side.
    assert(!compiled(code(5, 4, 1, "loopMasked0")))
    assert(!compiled(code(5, 4, 1, "loopMasked0"), code(4, 4, 0, "run")))
    assert(!compiled(code(5, 4, 1, "loopMasked0"), code(6, 4, 1, "run")))
    assert(!compiled(code(5, 4, 1, "loopMasked0"), code(6, 3, 0, "run")))
    assert(!compiled(code(5, 4, 1, "loopMasked0"), code(6, 4, 0, "runDense")))
    assert(!compiled(code(5, 4, 1, "loopMasked0"), code(6, 4, 0, "epilogueMasked0")))
  }

  test("a kernel that allocates for good is released as settled, long before its deadline",
      C2Code) {
    assume(VarkaKernelWarmup.canWarm(), "this JVM cannot warm kernels")
    val boxing = new VarkaFusedProjection_wAllocating
    assert(!VarkaKernelWarmup.loopsCompiled(boxing.getClass, false), "nothing has called it")
    assert(!VarkaKernelWarmup.loopsCompiled(classOf[VarkaFusedKernel], false), "it has no loop")
    val warmth = new VarkaKernelWarmth
    assert(warmth.tryClaim())
    val queued = Using.resource(Arena.ofConfined()) { arena =>
      val data = arena.allocate(64 * 4L, 64)
      VarkaKernelWarmup.start(warmth, "allocates000000", boxing, false,
        Array(data.address()), Array(0L), Array(0), Array(4), false, 64, Array(8),
        Array.empty[Int], Array.empty[Long])
    }
    assert(queued, "the warm-up was not queued")
    assert(VarkaKernelWarmup.awaitIdle(150000), "the warm-up did not finish")
    val outcome = VarkaKernelWarmup.recentOutcomes().asScala.last
    assert(outcome.shapeHash() === "allocates000000")
    assert(outcome.settled(), s"$outcome; ${VarkaKernelWarmup.lastReleaseJitState()}")
    assert(outcome.state() === State.RELEASED && warmth.state() === State.RELEASED)
    assert(outcome.calls() >= VarkaKernelWarmup.SPIN_CALLS)
    // No input is nullable, so the warm-up calls no masked loop and waits for none.
    assert(VarkaKernelWarmup.loopsCompiled(boxing.getClass, false))
    assert(!VarkaKernelWarmup.loopsCompiled(boxing.getClass, true), "its masked loop never ran")
    // Four arrays of a hundred thousand bytes over 4096 rows, and their headers.
    assert(outcome.lastProbeBytesPerRow() === 98L, outcome)
    assert(VarkaKernelWarmup.lastReleaseJitState().startsWith("JIT: "))
  }

  test("a claim goes to exactly one caller, and handing it back lets another take it") {
    val warmth = new VarkaKernelWarmth
    assert(!warmth.ready())
    assert(warmth.tryClaim())
    assert(!warmth.tryClaim(), "a second claim while the first is warming")
    warmth.unclaim()
    assert(warmth.state() === State.COLD)
    assert(warmth.tryClaim())
    warmth.release()
    assert(warmth.ready() && warmth.state() === State.RELEASED)
    warmth.unclaim()
    assert(warmth.state() === State.RELEASED, "a released shape does not go back to cold")
  }

  test("a JVM that warms kernels has the directive that keeps C1 off the warmed classes") {
    // Assumed on the JVM's compilers only: where C1 and C2 are tiered, a directive that failed
    // to install is a failure of this test, not a reason to skip it.
    assume(VarkaKernelCompileDirective.compilers() == VarkaKernelCompileDirective.Compilers.TIERED,
      "C1 and C2 are not tiered in this JVM")
    assume(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable")
    assert(VarkaKernelWarmup.canWarm(), "a tiered JVM that measures allocation cannot warm")
    assert(VarkaKernelCompileDirective.installed())
    val directives = ManagementFactory.getPlatformMBeanServer.invoke(
      new ObjectName("com.sun.management:type=DiagnosticCommand"), "compilerDirectivesPrint",
      Array[AnyRef](Array.empty[String]), Array(classOf[Array[String]].getName)).toString
    assert(directives.contains(VarkaKernelCompileDirective.METHOD_PATTERN), directives)
  }

  test("only a warmed kernel's class name is one the directive matches") {
    val warmedName = VarkaShapeCacheImpl.classNameFor(VarkaShapeCacheImpl.shapeHash(shape))
    val plain =
      new VarkaShapeKey(shape.outputs(), shape.numInputs(), shape.numLiterals(), shape.options(),
        false)
    val plainName = VarkaShapeCacheImpl.classNameFor(VarkaShapeCacheImpl.shapeHash(plain))
    val prefix = VarkaKernelCompileDirective.METHOD_PATTERN.stripSuffix("*.*").replace('/', '.')
    assert(warmedName.startsWith(prefix), warmedName)
    assert(!plainName.startsWith(prefix), plainName)
    // The same bytes under both names: the mark is the whole difference.
    val prefixLength = VarkaShapeCacheImpl.CLASS_NAME_PREFIX.length
    assert(warmedName.substring(prefixLength) ===
      VarkaShapeCacheImpl.WARMED_MARK + plainName.substring(prefixLength))
  }

  test("the JIT state a released warm-up reports names the compilers, the cache and the queue") {
    // What VARKA-295 needs from the next failure on CI: whether C2 was off, the code cache full,
    // or the queue backed up behind other methods. Read here on a JVM that has compiled a little.
    val state = VarkaKernelWarmup.jitState()
    assert(state.startsWith("JIT: "), state)
    assert(state.contains("compile time"), state)
    assert(state.contains("Code"), state)
    assert(state.contains("compile queue of"), state)
    // Given a class, it also lists that class's compiled methods and the ones with no code:
    // String's are compiled in any JVM that has run a test, and its rarely used ones are not.
    val classState = VarkaKernelWarmup.jitState(classOf[String])
    assert(classState.matches(".*kernel code \\(\\d+\\): .*\\d+ L\\d s\\d \\S+, .*"), classState)
    assert(classState.contains("no code in use: ["), classState)
  }

  test("a block is clean only within the allowance and a quarter of the first") {
    val allowance = 9216L
    val first = 5858064L
    // The uncompiled rate: boxing on every operation.
    assert(!VarkaKernelWarmup.blockClean(first, allowance, first))
    assert(!VarkaKernelWarmup.blockClean(first / 2, allowance, first))
    // Within the allowance and a quarter of the first or less: a compiled kernel.
    assert(VarkaKernelWarmup.blockClean(800L, allowance, first))
    assert(VarkaKernelWarmup.blockClean(allowance, allowance, first))
    // Over the allowance is not clean however far below the first: an interpreted light loop
    // boxes tens of kilobytes (38784 bytes after 6.1 MB was VARKA-295's counterexample).
    assert(!VarkaKernelWarmup.blockClean(38784L, allowance, 6104984L))
    assert(!VarkaKernelWarmup.blockClean(20720L, allowance, first))
    // Within the allowance but not a quarter below the first: a narrow kernel's boxing.
    assert(!VarkaKernelWarmup.blockClean(2000L, allowance, 4000L))
    assert(!VarkaKernelWarmup.blockClean(Long.MaxValue, Long.MaxValue, first))
  }
}
