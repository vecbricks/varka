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

import java.io.File
import java.lang.foreign.{Arena, MemorySegment, ValueLayout}
import java.nio.file.Files

import scala.collection.mutable
import scala.jdk.CollectionConverters._

import org.apache.logging.log4j.Level
import org.mockito.Mockito.{doAnswer, doThrow, mock, never, verify}

import org.apache.spark.{SparkFunSuite, TaskContext}
import org.apache.spark.sql.catalyst.expressions.{Add, Alias, AttributeReference, EvalMode,
  Expression, NamedExpression}
import org.apache.spark.sql.catalyst.expressions.codegen.{VarkaExpressionCompiler, VarkaOutputSpec}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaEmitOptions, VarkaFusedKernel,
  VarkaHostIsa, VarkaHostOptions, VarkaKernelPlan, VarkaMatrix, VarkaReproduction}
import org.apache.spark.sql.execution.metric.SQLMetric
import org.apache.spark.sql.execution.varka.{VarkaBatchLedger, VarkaClassDump,
  VarkaFallbackAccounting, VarkaKernelRunner, VarkaReasonMetric}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{DecimalType, LongType}
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.{ColumnarBatch, ColumnVector}

/**
 * The guard paths of the Java components `VarkaEvaluatorBase` is composed of (VARKA-251), which the
 * evaluator suites reach only with healthy batches: the order and the guards of the task-end
 * listener, a close that re-enters the ledger, the accounting's null counters, and the class dump's
 * memo. Each test names the edit it would catch.
 */
class VarkaEvaluatorComponentsSuite extends SparkFunSuite {

  /** Runs `body` in a task context, then completes the task, as the ledger's listener expects. */
  private def inTask[T](body: => T): T = {
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      val result = body
      context.markTaskCompleted(None)
      result
    } finally {
      TaskContext.unset()
    }
  }

  private def vector(onClose: => Unit): ColumnVector = {
    val v = mock(classOf[ColumnVector])
    doAnswer { _ => onClose; null }.when(v).close()
    v
  }

  private def batchOf(vectors: ColumnVector*): ColumnarBatch =
    new ColumnarBatch(vectors.toArray, 1)

  test("the task end closes the open batches, runs every cleanup in order, then the allocator") {
    // Catches: folding the loops into one try (a throwing close would skip the cleanups), moving
    // the allocator's close ahead of the cleanups (the scratch release would meet a closed
    // allocator), and dropping a guard (a throwing hook would skip the ones after it).
    val initial = ArrowUtils.rootAllocator.getAllocatedMemory
    val events = mutable.ArrayBuffer.empty[String]
    inTask {
      val ledger = new VarkaBatchLedger
      val buffer = ledger.allocator().buffer(1024)
      val throwing = mock(classOf[ColumnVector])
      doThrow(new IllegalStateException("close")).when(throwing).close()
      val owned = vector(events += "close")
      ledger.trackOwned(batchOf(throwing, owned), Array(throwing, owned))
      ledger.onTaskCompletion(() => { events += "first"; throw new IllegalStateException("hook") })
      ledger.onTaskCompletion(() => { events += "second"; buffer.close() })
    }
    // The batch's second vector closed although the first one threw, then the cleanups ran in the
    // order they were registered although the first threw, and the allocator closed last: it
    // would have raised with the buffer still open had it closed before the second cleanup.
    assert(events.toSeq === Seq("close", "first", "second"))
    assert(ArrowUtils.rootAllocator.getAllocatedMemory === initial)
  }

  test("a close that re-enters the ledger does not skip the rest of the task end") {
    // Catches: iterating the live map rather than a snapshot, which a re-entrant `release` turns
    // into a ConcurrentModificationException that skips the cleanups and the allocator's close.
    val initial = ArrowUtils.rootAllocator.getAllocatedMemory
    var ran = false
    inTask {
      val ledger = new VarkaBatchLedger
      val buffer = ledger.allocator().buffer(1024)
      // Two batches whose vectors each release the other batch, once, so that whichever the
      // task end closes first removes the other from the map it is walking.
      var batchA: ColumnarBatch = null
      var batchB: ColumnarBatch = null
      var releasedB, releasedA = false
      val a = vector(if (!releasedB) { releasedB = true; ledger.release(batchB) })
      val b = vector(if (!releasedA) { releasedA = true; ledger.release(batchA) })
      batchA = batchOf(a)
      batchB = batchOf(b)
      ledger.trackOwned(batchA, Array(a))
      ledger.trackOwned(batchB, Array(b))
      ledger.onTaskCompletion(() => { ran = true; buffer.close() })
    }
    assert(ran, "the cleanups were skipped")
    assert(ArrowUtils.rootAllocator.getAllocatedMemory === initial)
  }

  test("releasing a forwarded batch closes none of the input's vectors") {
    // Catches: a forwarded batch reaching `release`'s "not one of ours" arm, which closes the
    // batch whole and takes the input's vectors with it.
    inTask {
      val ledger = new VarkaBatchLedger
      val column = mock(classOf[ColumnVector])
      val input = new ColumnarBatch(Array(column), 1)
      val forwarded = ledger.forwardColumns(input, Array(0))
      ledger.release(forwarded)
      verify(column, never()).close()
    }
  }

  test("the fallback accounting counts under its cause and tolerates a node with no counters") {
    // Catches: dropping the null check in `add`, which would be an NPE inside `serveBatch`'s catch
    // arm for a node that registered a partial `VarkaExecMetrics`.
    val none = new VarkaFallbackAccounting(
      new VarkaFallbackAccounting.Counters(null, null, null, null, null), () => "kernel",
      () => "")
    none.kernelFailure(new RuntimeException("boom"), null, null)
    none.rowPathFailure(new RuntimeException("boom"), null)
    none.declinedBatch(1, null)
    none.nonArrowBatch()
    none.allocationSample(1L << 30, 1)

    def metric(): SQLMetric = new SQLMetric("sum")
    val Seq(kernel, rowPath, declined, nonArrow, suspect) = Seq.fill(5)(metric())
    val counted = new VarkaFallbackAccounting(
      new VarkaFallbackAccounting.Counters(kernel, rowPath, declined, nonArrow, suspect),
      () => "kernel", () => "")
    counted.kernelFailure(new RuntimeException("boom"), "further kernel", null)
    counted.rowPathFailure(new RuntimeException("boom"), null)
    counted.declinedBatch(1, "further kernel")
    counted.declinedBatch(1, null)
    counted.nonArrowBatch()
    counted.allocationSample(1L << 30, 1)
    assert(Seq(kernel, rowPath, declined, nonArrow, suspect).map(_.value) === Seq(1, 1, 2, 1, 1))
  }

  test("a kernel that fails on every batch warns once and is counted on every batch") {
    // Catches: a warning per batch, which under one-row batches wrote a stack trace for each of
    // a million rows; and a once-only rule so broad that a second kernel's failure, or the
    // row path's, goes unwarned.
    def metric(): SQLMetric = new SQLMetric("sum")
    val Seq(kernel, rowPath) = Seq.fill(2)(metric())
    val accounting = new VarkaFallbackAccounting(
      new VarkaFallbackAccounting.Counters(kernel, rowPath, null, null, null), () => "kernel",
      () => "")
    // On the root logger, as the suites that read these warnings listen: an appender on the
    // class's own logger gives it a configuration of its own, which outlives the test and keeps
    // its warnings from a later suite's root appender.
    val appender = new LogAppender("varka fallback")
    appender.setThreshold(Level.WARN)
    withLogAppender(appender) {
      (1 to 3).foreach(_ => accounting.kernelFailure(new RuntimeException("boom"), null, null))
      (1 to 2).foreach { _ =>
        accounting.kernelFailure(new RuntimeException("boom"), "further kernel", null)
      }
      (1 to 2).foreach(_ => accounting.rowPathFailure(new RuntimeException("boom"), null))
    }
    val warnings = appender.loggingEvents
      .filter(_.getLoggerName == classOf[VarkaFallbackAccounting].getName)
      .map(_.getMessage.getFormattedMessage).toSeq
    assert(warnings.size === 3, warnings.mkString("\n"))
    assert(warnings.count(_.startsWith("The Varka SIMD kernels kernel failed")) === 1, warnings)
    assert(warnings.count(_.startsWith("The Varka SIMD kernels further kernel failed")) === 1,
      warnings)
    assert(warnings.count(_.startsWith("The per-row machinery")) === 1, warnings)
    assert(warnings.forall(_.contains("Later failures of this kind in this evaluator are " +
      "counted")), warnings)
    assert(Seq(kernel, rowPath).map(_.value) === Seq(5, 2))
  }

  test("a declined batch counts against each reason its status names, and the status bits are " +
      "distinct, the kernels' below the evaluator's") {
    // VARKA-304. Catches: a reason's bit shared with another or with the evaluator's own (a log
    // line and a count could not tell them apart), and a count that misses a bit of a status
    // naming several reasons, which a method of two reasons returns by default.
    // Every STATUS_ constant, read by reflection rather than listed, so that a bit a change adds
    // is checked the day it lands, and two branches that each take the next free bit collide here.
    def statusBits(c: Class[_]): Seq[(String, Int)] = c.getFields.toSeq
      .filter(f => f.getName.startsWith("STATUS_") && f.getType == classOf[Int] &&
        java.lang.reflect.Modifier.isStatic(f.getModifiers))
      .map(f => f.getName -> f.getInt(null)).sortBy(_._2)
    val kernelNamed = statusBits(classOf[VarkaFusedKernel])
    val evaluatorNamed = statusBits(classOf[VarkaKernelRunner])
    val kernelBits = kernelNamed.map(_._2)
    val evaluatorBits = evaluatorNamed.map(_._2)
    assert(Seq("STATUS_DIVIDE_BY_ZERO", "STATUS_DECIMAL_SLOT").forall(n =>
      kernelNamed.exists(_._1 == n)) && evaluatorBits.size == 4, (kernelNamed, evaluatorNamed))
    val bits = kernelBits ++ evaluatorBits
    val named = kernelNamed ++ evaluatorNamed
    assert(bits.forall(b => Integer.bitCount(b) == 1), named)
    for (Seq((n1, b1), (n2, b2)) <- named.combinations(2)) {
      assert(b1 != b2, s"$n1 and $n2 share the bit $b1")
    }
    assert(kernelBits.max < evaluatorBits.min, named)
    // The accounting names every bit, so none is counted as unrecognised.
    for ((n, b) <- named) {
      assert(!VarkaFallbackAccounting.describeStatus(b).startsWith("0x"),
        s"$n has no name in the fallback accounting")
    }

    val accounting = new VarkaFallbackAccounting(
      new VarkaFallbackAccounting.Counters(null, null, null, null, null), () => "kernel",
      () => "")
    accounting.declinedBatch(
      VarkaFusedKernel.STATUS_MAKE_DATE | VarkaFusedKernel.STATUS_INT_OVERFLOW, null)
    accounting.declinedBatch(VarkaFusedKernel.STATUS_MAKE_DATE, null)
    accounting.declinedBatch(VarkaKernelRunner.STATUS_INPUT_BOUND, null)
    val counts = accounting.declinedByReason().asScala.map { case (k, v) => k -> v.longValue }
    assert(counts.filter(_._2 > 0) ===
      Map("make-date" -> 2L, "int-overflow" -> 1L, "input-bound" -> 1L))
    assert(counts.size === bits.size)
    assert(VarkaFallbackAccounting.describeStatus(
      VarkaFusedKernel.STATUS_DAY_RANGE | VarkaFusedKernel.STATUS_VALUE_RANGE | (1 << 20)) ===
      "day-range|value-range|0x100000")
  }

  test("a reason's metric counts a decline as exact only where its status names it alone, or " +
      "under exactRefusalStatus") {
    // VARKA-313. Catches: a candidate set's reasons counted as if each had fired (the default
    // options fold a method's reasons into one mask), exactRefusalStatus not trusted to name
    // every bit it sets, and a status of bits no name covers counted under no reason.
    def run(exact: Boolean): Map[String, SQLMetric] = {
      val metrics = VarkaFallbackAccounting.REASONS.asScala.map(_ => new SQLMetric("sum", 0L))
      val accounting = new VarkaFallbackAccounting(
        new VarkaFallbackAccounting.Counters(null, null, null, null, null, metrics.asJava),
        exact, () => "kernel", () => "")
      accounting.declinedBatch(
        VarkaFusedKernel.STATUS_MAKE_DATE | VarkaFusedKernel.STATUS_INT_OVERFLOW, null)
      accounting.declinedBatch(VarkaFusedKernel.STATUS_INT_OVERFLOW, null)
      accounting.declinedBatch(VarkaKernelRunner.STATUS_INPUT_BOUND, null)
      accounting.declinedBatch(1 << 20, null)
      VarkaFallbackAccounting.REASONS.asScala.zip(metrics).toMap
    }
    def decoded(metrics: Map[String, SQLMetric]): Map[String, (Long, Long)] =
      metrics.view.mapValues(m => (VarkaReasonMetric.exact(m.value),
        VarkaReasonMetric.unattributed(m.value))).filter(_._2 != ((0L, 0L))).toMap
    assert(decoded(run(exact = false)) === Map("make-date" -> ((0L, 1L)),
      "int-overflow" -> ((1L, 1L)), "input-bound" -> ((1L, 0L)),
      VarkaFallbackAccounting.UNRECOGNISED -> ((1L, 0L))))
    assert(decoded(run(exact = true)) === Map("make-date" -> ((1L, 0L)),
      "int-overflow" -> ((2L, 0L)), "input-bound" -> ((1L, 0L)),
      VarkaFallbackAccounting.UNRECOGNISED -> ((1L, 0L))))
  }

  test("a session's emit settings are bound from its conf once, and lay nothing over the base " +
      "options at the defaults") {
    // VARKA-308. Catches: a setting the binding forgets to read, a session at -1 that changes
    // the options - which would move every shape key and emitted class - and an explicit false
    // that cannot override a base with the setting on.
    val conf = new SQLConf
    // The emitter's default level, so the binding is held without the host (VARKA-538). Unset,
    // the two-lane refusal, the form of a zone's steps and that of a remainder by 7 are the
    // host's answer (VARKA-503, VARKA-689, VARKA-826); everything else is unset.
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaEmitOptions.USE_AVX_UNKNOWN)
    val host = VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host())
    // The long vector's width is the driver's own fact, not a setting (VARKA-697): the suite's
    // explicit chainCapLongBits, else the lane count its options pin, the host's otherwise.
    val pinned = VarkaColumnarToRowExec.currentEmitOptions.pinnedLongBits()
    val bits = if (pinned != 0) pinned else VarkaHostIsa.host().longBits()
    val stepMask: java.lang.Boolean = if (host) false else null
    val mod7 = VarkaEmitOptions.hostFloorMod7(
      VarkaHostIsa.host(), VarkaHostIsa.host().longBits())
    assert(VarkaSessionEmit.of(conf) === new VarkaSessionEmit(
      VarkaEmitOptions.USE_AVX_UNKNOWN, null, java.util.Set.of(), host, null, bits, stepMask,
      mod7))
    val base = VarkaEmitOptions.DEFAULTS
    assert(VarkaSessionEmit.DEFAULTS.apply(base) eq base)
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, 2)
    conf.setConfString(SQLConf.VARKA_EMIT_EXACT_REFUSAL_STATUS.key, "true")
    val session = VarkaSessionEmit.of(conf)
    assert(session ===
      new VarkaSessionEmit(
        2, java.lang.Boolean.TRUE, java.util.Set.of(), host, null, bits, stepMask, mod7))
    val baseMod7 = if (mod7 == null) base.floorMod7() else mod7
    assert(session.apply(base) === base.withUseAVX(2).withExactRefusalStatus(true)
      .withChainCapLongBits(bits).withZoneStepMask(!host).withFloorMod7(baseMod7))
    conf.setConfString(SQLConf.VARKA_EMIT_EXACT_REFUSAL_STATUS.key, "false")
    val exactBase = base.withExactRefusalStatus(true)
    assert(VarkaSessionEmit.of(conf).apply(exactBase) === exactBase.withExactRefusalStatus(false)
      .withUseAVX(2).withChainCapLongBits(bits).withZoneStepMask(!host).withFloorMod7(baseMod7))
    intercept[IllegalArgumentException](new VarkaSessionEmit(-2, null))
    // The math family's opt-in mode (VARKA-345.md 2.6): unset leaves the base's, which is off,
    // and either value set is laid over a base with the other.
    val contractBase = base.withMathUlpContract(true)
    assert(VarkaSessionEmit.of(conf).mathUlpContract === null)
    assert(VarkaSessionEmit.of(conf).apply(contractBase).mathUlpContract())
    for (set <- Seq(true, false)) {
      conf.setConfString(SQLConf.VARKA_MATH_ULP_CONTRACT.key, set.toString)
      assert(VarkaSessionEmit.of(conf).apply(base).mathUlpContract() === set)
      assert(VarkaSessionEmit.of(conf).apply(contractBase).mathUlpContract() === set)
    }
    conf.unsetConf(SQLConf.VARKA_MATH_ULP_CONTRACT.key)
    // The form of a zone kernel's steps (VARKA-689): unset, no mask on an x86 host of two long
    // lanes or fewer, whatever the refusal is set to, and the base's form on every other. Either
    // value set is laid over a base with the other, on every host. The lane counts are stated, so
    // each answer is held to a constant.
    val noMaskBase = base.withZoneStepMask(false)
    val x86 = new VarkaHostIsa.Reading("amd64", "avx, avx2", null, 256)
    val arm = new VarkaHostIsa.Reading("aarch64", "fp, asimd", null, 128)
    for (refusal <- Seq(None, Some(true), Some(false));
        (reading, lanes, masked) <- Seq((x86, 1, false), (x86, 2, false), (x86, 4, true),
          (x86, 8, true), (arm, 2, true))) {
      refusal.foreach(r =>
        conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, r.toString))
      val unset = VarkaSessionEmit.of(conf, reading, lanes)
      val clue = s"${reading.arch} at $lanes long lanes, the refusal $refusal"
      assert(unset.zoneStepMask === (if (masked) null else java.lang.Boolean.FALSE), clue)
      assert(unset.apply(base).zoneStepMask() === masked, clue)
      assert(!unset.apply(noMaskBase).zoneStepMask(), clue)
      conf.unsetConf(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key)
    }
    for (set <- Seq(true, false)) {
      conf.setConfString(SQLConf.VARKA_EMIT_ZONE_STEP_MASK.key, set.toString)
      assert(VarkaSessionEmit.of(conf, x86, 2).zoneStepMask === set)
      assert(VarkaSessionEmit.of(conf).apply(base).zoneStepMask() === set)
      assert(VarkaSessionEmit.of(conf).apply(noMaskBase).zoneStepMask() === set)
      // The setting alone is enough to change the options.
      val alone = new VarkaSessionEmit(
        VarkaEmitOptions.USE_AVX_UNKNOWN, null, java.util.Set.of(), false, null, 0, set)
      assert(alone.apply(base) === base.withZoneStepMask(set))
      assert(alone.apply(noMaskBase) === base.withZoneStepMask(set))
    }
    conf.unsetConf(SQLConf.VARKA_EMIT_ZONE_STEP_MASK.key)
    for (set <- Seq(true, false)) {
      conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, set.toString)
      assert(VarkaSessionEmit.of(conf).declineTwoLaneConditions === set)
    }
  }

  test("a session on x86 at 128 bits takes the low product for a remainder by 7 (VARKA-826)") {
    // Catches: the form taken at another width, one lane of 64 bits and an unread width among
    // them, or on Arm, which has 128 bits and no run; a host's answer that does not reach the
    // options or overrides a form they name; a width read from a suite's pinned lanes or chain
    // cap, which are not the host's; and a record that loses the form on its way to an executor.
    // Each answer is held to a constant, and the lane counts are stated.
    import VarkaEmitOptions.FloorMod7.{DIGIT_SUM, DIV, LOW_PRODUCT, MAGIC}
    def host(arch: String, features: String, bits: Int): VarkaHostIsa.Reading =
      new VarkaHostIsa.Reading(arch, features, null, bits)
    val avx2 = "avx, avx2"
    val avx512 = "avx2, avx512f, avx512dq"
    val conf = new SQLConf
    val base = VarkaEmitOptions.DEFAULTS
    for ((arch, features, bits, form) <- Seq(
        ("amd64", avx2, 128, LOW_PRODUCT), ("amd64", avx512, 128, LOW_PRODUCT),
        ("amd64", avx2, 0, MAGIC), ("amd64", avx2, 64, MAGIC), ("amd64", avx2, 256, MAGIC),
        ("amd64", avx512, 256, MAGIC), ("amd64", avx512, 512, MAGIC),
        ("aarch64", "fp, asimd", 128, MAGIC),
        ("aarch64", "fp, asimd, sve", 256, MAGIC))) {
      val clue = s"$arch with $features at $bits bits"
      // Read once from the host's own width, and once from a stated lane count, which wins over
      // a reading of another width.
      val sessions = Seq(VarkaSessionEmit.of(conf, host(arch, features, bits)),
        VarkaSessionEmit.of(conf, host(arch, features, 512), bits / 64))
      for (session <- sessions) {
        assert(session.floorMod7 === (if (form == MAGIC) null else form), clue)
        assert(session.apply(base).floorMod7() === form, clue)
        for (named <- Seq(DIV, DIGIT_SUM, LOW_PRODUCT)) {
          assert(session.apply(base.withFloorMod7(named)).floorMod7() === named, clue)
        }
      }
    }
    // The form alone is enough to change the options, and changes nothing else.
    val alone = new VarkaSessionEmit(VarkaEmitOptions.USE_AVX_UNKNOWN, null, java.util.Set.of(),
      false, null, 0, null, LOW_PRODUCT)
    assert(alone.apply(base) === base.withFloorMod7(LOW_PRODUCT))
    // The planner's binding: the host's width, whatever width the suite's options name.
    val hook = VarkaColumnarToRowExec.currentEmitOptions
    try {
      for ((bits, form) <- Seq(128 -> LOW_PRODUCT, 256 -> MAGIC);
          options <- Seq(base, base.withChainCapLongBits(384 - bits),
            base.withLanesOverride(if (bits == 128) 4 else 2))) {
        VarkaSessionEmit.setHostForTesting(host("amd64", avx2, bits))
        VarkaColumnarToRowExec.setEmitOptionsForTesting(options)
        assert(VarkaColumnarToRowExec.emitOptions(VarkaSessionEmit.of(conf)).floorMod7() === form,
          s"$bits bits under ${options.canonical()}")
      }
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(hook)
      VarkaSessionEmit.setHostForTesting(null)
    }
    val bytes = new java.io.ByteArrayOutputStream
    val out = new java.io.ObjectOutputStream(bytes)
    out.writeObject(alone)
    out.close()
    val in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray))
    assert(in.readObject() === alone)
  }

  test("a session asking for the host's level resolves it once, from the host's features") {
    // VARKA-538 test 3.2. Catches: a fallback host left at the conversion form, an AVX512DQ
    // host not resolved to level 3 (where the plan admits a BIGINT conversion to a floating
    // type, VARKA-343), an aarch64 host left unknown (VARKA-584), an unreadable x86 host moved
    // off the emitter's default, an explicit level the host overrides, and an unreadable
    // feature list that throws or logs on every query.
    val fallsBack = new VarkaHostIsa.Reading("amd64", "avx, avx2, fma", null, 256)
    val converts = new VarkaHostIsa.Reading("amd64", "avx2, avx512f, avx512dq", null, 512)
    val arm = new VarkaHostIsa.Reading("aarch64", "fp, asimd, sve", null, 128)
    val unread = new VarkaHostIsa.Reading("amd64", "", "IllegalAccessException: no export", 256)
    val conf = new SQLConf
    // The two-lane refusal is resolved from the same reading (VARKA-503), and an x86 reading on a
    // two-lane JVM would set it; it is set off here. The form of a zone's steps follows that
    // reading all the same (VARKA-689), so a whole record names it.
    conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false")
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaSessionEmit.USE_AVX_FROM_HOST)
    assert(VarkaSessionEmit.of(conf, fallsBack).useAVX === 2)
    assert(VarkaSessionEmit.of(conf, fallsBack).apply(VarkaEmitOptions.DEFAULTS)
      .convertsFallBack())
    val dq = VarkaSessionEmit.of(conf, converts)
    assert(dq.useAVX === VarkaEmitOptions.AVX512_LEVEL)
    assert(!dq.apply(VarkaEmitOptions.DEFAULTS).convertsFallBack())
    // aarch64 lowers both 64-bit conversions to instructions (VARKA-584), so it names level 3.
    assert(VarkaSessionEmit.of(conf, arm).useAVX === VarkaEmitOptions.AVX512_LEVEL)
    // An unreadable feature list sets no level; the width, read apart from it, still travels.
    val unreadStepMask: java.lang.Boolean =
      if (VarkaKernelPlan.twoLaneMasksFallBack(unread)) false else null
    assert(VarkaSessionEmit.of(conf, unread) === new VarkaSessionEmit(
      VarkaEmitOptions.USE_AVX_UNKNOWN, null, java.util.Set.of(), false, null, 256,
      unreadStepMask))
    for (level <- Seq(VarkaEmitOptions.USE_AVX_UNKNOWN, 2, 3)) {
      conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, level)
      assert(VarkaSessionEmit.of(conf, fallsBack).useAVX === level, s"level $level")
      assert(VarkaSessionEmit.of(conf, converts).useAVX === level, s"level $level")
    }
    // The planted seam reaches the one-argument binding the planner calls.
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaSessionEmit.USE_AVX_FROM_HOST)
    VarkaSessionEmit.setHostForTesting(fallsBack)
    try {
      assert(VarkaSessionEmit.of(conf).useAVX === 2)
    } finally {
      VarkaSessionEmit.setHostForTesting(null)
    }
    // The resolver's warning about an unreadable list is written once per JVM, not per query:
    // exactly once on the first resolve, with the appender already listening, and never again.
    // The flag is JVM-wide and the resolves above have set it, so it is forgotten first. An
    // unreadable list off x86 changes no level and says nothing. What the flag was before is
    // put back after, so a later suite in this JVM sees the warning state it would have.
    val appender = new LogAppender("unreadable host features")
    def warnings: Int = appender.loggingEvents.count(_.getMessage.getFormattedMessage
      .contains("could not read this JVM's CPU features"))
    val loggedBefore = VarkaSessionEmit.setUnreadableLoggedForTesting(false)
    try {
      withLogAppender(appender, level = Some(Level.WARN)) {
        VarkaSessionEmit.resolve(new VarkaHostIsa.Reading("aarch64", "", "no such method", 128))
        assert(warnings === 0, "an unreadable list off x86 was logged")
        VarkaSessionEmit.resolve(unread)
        assert(warnings === 1, "the first unreadable resolve on x86 was not logged once")
        VarkaSessionEmit.resolve(unread)
        assert(warnings === 1, "a second unreadable resolve was logged again")
      }
    } finally {
      VarkaSessionEmit.setUnreadableLoggedForTesting(loggedBefore)
    }
  }

  test("a session's two-lane default comes from the host reading its level comes from") {
    // VARKA-503 over VARKA-538's reading. Catches: a lane test other than "x86 at two long lanes
    // or fewer", a default read from a second host fact that a planted host does not move, an
    // aarch64 reading that refuses, and a set value the host overrides. The lane counts are
    // stated, so each answer is held to a constant and not to the kernel plan's own test.
    val x86 = new VarkaHostIsa.Reading("amd64", "avx, avx2", null, 256)
    val arm = new VarkaHostIsa.Reading("aarch64", "fp, asimd", null, 128)
    val conf = new SQLConf
    for ((host, lanes, refuses) <- Seq((x86, 1, true), (x86, 2, true), (x86, 4, false),
        (x86, 8, false), (arm, 2, false))) {
      assert(VarkaSessionEmit.of(conf, host, lanes).declineTwoLaneConditions === refuses,
        s"${host.arch} at $lanes long lanes")
    }
    // VARKA-597: the same hosts, through the admission the compiler takes. On x86 at two long
    // lanes a decimal sum declines; at four lanes and on Arm at two it fuses.
    val p = AttributeReference("p", DecimalType(10, 2))()
    val sum = Seq[NamedExpression](Alias(Add(p, p), "c")())
    for ((host, lanes, refuses) <- Seq((x86, 2, true), (x86, 4, false), (arm, 2, false))) {
      val declines = VarkaExpressionCompiler.declines(sum, Seq(p), VarkaEmitOptions.DEFAULTS,
        VarkaSessionEmit.of(conf, host, lanes).admission())
      assert(declines.isEmpty === !refuses, s"${host.arch} at $lanes long lanes")
    }
    assert(!VarkaSessionEmit.of(conf, arm).declineTwoLaneConditions)
    VarkaSessionEmit.setHostForTesting(arm)
    try {
      assert(!VarkaSessionEmit.of(conf).declineTwoLaneConditions)
    } finally {
      VarkaSessionEmit.setHostForTesting(null)
    }
    for (set <- Seq(true, false); host <- Seq(x86, arm); lanes <- Seq(2, 4)) {
      conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, set.toString)
      assert(VarkaSessionEmit.of(conf, host, lanes).declineTwoLaneConditions === set,
        s"${host.arch} at $lanes long lanes")
    }
  }

  test("a deep BIGINT chain is admitted by the driver's long width on every JVM of the plan " +
      "(VARKA-697)") {
    // The default chain cap of a BIGINT tree follows the long vector's width, 64 levels at 256
    // bits or wider and 16 at 128, and the plan's compile on the driver and the task's on an
    // executor must admit alike. Catches: the width read from the compiling JVM where the
    // session carries the driver's (a 128-bit driver's plan fusing on a wider executor, or a
    // wide driver's entry demoted on a 128-bit executor, which is every batch on the fallback);
    // a width the binding drops, or one that does not survive the trip to an executor; a
    // suite's pinned lane count ignored by the binding; and a carried width that overrides an
    // explicit cap. An executor of another width is this JVM with its lane count pinned.
    val x = AttributeReference("x", LongType)()
    val y = AttributeReference("y", LongType)()
    val chain = (0 until 24).foldLeft[Expression](x)((e, _) => Add(e, y, EvalMode.LEGACY))
    val project = Seq[NamedExpression](Alias(chain, "deep")(),
      Alias(Add(x, y, EvalMode.LEGACY), "near")())
    // The near entry keeps the projection eligible where the deep chain declines: a projection
    // of residuals alone is not compiled at all, and compilePartial would be empty.
    def fuses(options: VarkaEmitOptions): Boolean = VarkaExpressionCompiler.compilePartial(
      project, Seq(x, y), options).get.specs.get(0).isInstanceOf[VarkaOutputSpec.FusedOutput]
    val base = VarkaMatrix.base.withMaxChainDepth(0).withValidityByWidth(true)
      .withLanesOverride(0).withChainCapLongBits(0)
    val conf = new SQLConf
    conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false")
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaEmitOptions.USE_AVX_UNKNOWN)
    // The lanes are the driver's too, so its default form of a zone's steps is not this JVM's.
    def driver(bits: Int): VarkaSessionEmit = VarkaSessionEmit.of(
      conf, new VarkaHostIsa.Reading("amd64", "avx, avx2, fma", null, bits), bits / 64)
    // The executor's own vector: this JVM's, then two, four and eight long lanes.
    for (lanes <- Seq(0, 2, 4, 8)) {
      val executor = base.withLanesOverride(lanes)
      assert(!fuses(driver(128).apply(executor)),
        s"a 128-bit driver's plan fused a 24-level BIGINT chain at $lanes executor lanes")
      for (bits <- Seq(256, 512)) {
        assert(driver(bits).apply(executor) === executor.withChainCapLongBits(bits))
        assert(fuses(driver(bits).apply(executor)),
          s"a $bits-bit driver's 24-level BIGINT chain was demoted at $lanes executor lanes")
        // A cap that is set is still the cap.
        assert(!fuses(driver(bits).apply(executor.withMaxChainDepth(16))))
      }
    }
    // A session that carries no width leaves the compile its own, as a suite's evaluator has it.
    assert(VarkaSessionEmit.DEFAULTS.longBits === 0)
    assert(fuses(VarkaSessionEmit.DEFAULTS.apply(base.withLanesOverride(4))))
    assert(!fuses(VarkaSessionEmit.DEFAULTS.apply(base.withLanesOverride(2))))
    // An x86 host whose width was not read changes nothing but the form of a zone's steps, which
    // follows this JVM's lanes (VARKA-689).
    val unreadWidth = new VarkaHostIsa.Reading("amd64", "avx, avx2, fma", null, 0)
    val unreadApplied = VarkaSessionEmit.of(conf, unreadWidth).apply(base)
    if (VarkaKernelPlan.twoLaneMasksFallBack(unreadWidth)) {
      assert(unreadApplied === base.withZoneStepMask(false))
    } else {
      assert(unreadApplied eq base)
    }
    intercept[IllegalArgumentException](new VarkaSessionEmit(
      VarkaEmitOptions.USE_AVX_UNKNOWN, null, java.util.Set.of(), false, null, -1))
    // The binding the planner calls: the planted host's width, and a suite's pinned lane count
    // in its place, so a suite pinned at two lanes plans as a 128-bit host does.
    val hook = VarkaColumnarToRowExec.currentEmitOptions
    VarkaSessionEmit.setHostForTesting(
      new VarkaHostIsa.Reading("amd64", "avx, avx2, fma", null, 256))
    try {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(base)
      assert(VarkaSessionEmit.of(conf).longBits === 256)
      for (lanes <- Seq(2, 4, 8)) {
        VarkaColumnarToRowExec.setEmitOptionsForTesting(base.withLanesOverride(lanes))
        assert(VarkaSessionEmit.of(conf).longBits === lanes * 64, lanes)
      }
      // A lane count the long lane cannot bake is no pin: the kernel runs at the host's width.
      VarkaColumnarToRowExec.setEmitOptionsForTesting(
        base.withLanesOverride(2).withValidityByWidth(false))
      assert(VarkaSessionEmit.of(conf).longBits === 256)
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(hook)
      VarkaSessionEmit.setHostForTesting(null)
    }
    // The record is what the plan carries: it reaches an executor with the width it left with.
    val bytes = new java.io.ByteArrayOutputStream
    val out = new java.io.ObjectOutputStream(bytes)
    out.writeObject(driver(256))
    out.close()
    val in = new java.io.ObjectInputStream(new java.io.ByteArrayInputStream(bytes.toByteArray))
    assert(in.readObject() === driver(256))
  }

  test("an explicit base chainCapLongBits wins over the session's carried width (VARKA-734)") {
    // VARKA-734. A session carries the driver's long width into the plan (VARKA-697), but it may
    // fill only the option's auto (0) case: an explicit chainCapLongBits is a user's or a suite's
    // choice of cap and must not be overwritten by the carried width. Catches: the carried width
    // laid over an explicit cap, which made the matrix arm chainCapLongBits=128 inert in every
    // suite that builds its plan through the session.
    val x = AttributeReference("x", LongType)()
    val y = AttributeReference("y", LongType)()
    val chain = (0 until 24).foldLeft[Expression](x)((e, _) => Add(e, y, EvalMode.LEGACY))
    val project = Seq[NamedExpression](Alias(chain, "deep")(),
      Alias(Add(x, y, EvalMode.LEGACY), "near")())
    // The near entry keeps the projection eligible where the deep chain declines: a projection
    // of residuals alone is not compiled at all, and compilePartial would be empty.
    def fuses(options: VarkaEmitOptions): Boolean = VarkaExpressionCompiler.compilePartial(
      project, Seq(x, y), options).get.specs.get(0).isInstanceOf[VarkaOutputSpec.FusedOutput]
    val base = VarkaMatrix.base.withMaxChainDepth(0).withValidityByWidth(true)
      .withLanesOverride(0).withChainCapLongBits(0)
    val conf = new SQLConf
    conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false")
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaEmitOptions.USE_AVX_UNKNOWN)
    val hook = VarkaColumnarToRowExec.currentEmitOptions
    VarkaSessionEmit.setHostForTesting(
      new VarkaHostIsa.Reading("amd64", "avx, avx2, fma", null, 256))
    try {
      val explicit = base.withChainCapLongBits(128)
      VarkaColumnarToRowExec.setEmitOptionsForTesting(explicit)
      // A session bound to a 256-bit host carries 256 whatever the base names; with a level set
      // too, nothing else is unset, so only apply's guard keeps the explicit 128.
      conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, 2)
      val bound = VarkaSessionEmit.of(conf,
        new VarkaHostIsa.Reading("amd64", "avx, avx2, fma", null, 256))
      assert(bound.longBits === 256)
      val boundOptions = VarkaColumnarToRowExec.emitOptions(bound)
      assert(boundOptions.useAVX === 2)
      assert(boundOptions.chainCapLongBits === 128,
        "the session's 256-bit carried width overwrote the explicit 128-bit cap")
      // The planner's binding carries the explicit cap in place of the host's width.
      conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaEmitOptions.USE_AVX_UNKNOWN)
      val planned = VarkaSessionEmit.of(conf)
      assert(planned.longBits === 128)
      val plan = VarkaColumnarToRowExec.emitOptions(planned)
      assert(plan.chainCapLongBits === 128)
      assert(!fuses(plan), "a 24-level BIGINT chain fused under the explicit 128-bit cap")
      // An explicit cap outranks a pinned lane count too, not only the host's width.
      VarkaColumnarToRowExec.setEmitOptionsForTesting(
        base.withLanesOverride(2).withChainCapLongBits(256))
      assert(VarkaSessionEmit.of(conf).longBits === 256)
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(hook)
      VarkaSessionEmit.setHostForTesting(null)
    }
  }

  test("the auto chainCapLongBits still follows the session's carried width (VARKA-734)") {
    // The fix for VARKA-734 leaves the default path alone: where the base options leave
    // chainCapLongBits at 0 (auto), the session's carried width still decides the long-lane cap,
    // so a 256-bit driver admits a 24-level BIGINT chain and a 128-bit one declines it.
    val x = AttributeReference("x", LongType)()
    val y = AttributeReference("y", LongType)()
    val chain = (0 until 24).foldLeft[Expression](x)((e, _) => Add(e, y, EvalMode.LEGACY))
    val project = Seq[NamedExpression](Alias(chain, "deep")(),
      Alias(Add(x, y, EvalMode.LEGACY), "near")())
    // The near entry keeps the projection eligible where the deep chain declines: a projection
    // of residuals alone is not compiled at all, and compilePartial would be empty.
    def fuses(options: VarkaEmitOptions): Boolean = VarkaExpressionCompiler.compilePartial(
      project, Seq(x, y), options).get.specs.get(0).isInstanceOf[VarkaOutputSpec.FusedOutput]
    val base = VarkaMatrix.base.withMaxChainDepth(0).withValidityByWidth(true)
      .withLanesOverride(0).withChainCapLongBits(0)
    val conf = new SQLConf
    conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false")
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaEmitOptions.USE_AVX_UNKNOWN)
    val hook = VarkaColumnarToRowExec.currentEmitOptions
    try {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(base)
      VarkaSessionEmit.setHostForTesting(
        new VarkaHostIsa.Reading("amd64", "avx, avx2, fma", null, 256))
      val wide = VarkaColumnarToRowExec.emitOptions(VarkaSessionEmit.of(conf))
      assert(wide.chainCapLongBits === 256)
      assert(fuses(wide))
      VarkaSessionEmit.setHostForTesting(
        new VarkaHostIsa.Reading("amd64", "avx, avx2, fma", null, 128))
      val narrow = VarkaColumnarToRowExec.emitOptions(VarkaSessionEmit.of(conf))
      assert(narrow.chainCapLongBits === 128)
      assert(!fuses(narrow))
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(hook)
      VarkaSessionEmit.setHostForTesting(null)
    }
  }

  test("a host's level takes the magic form only at a long species of 256 bits or more") {
    // VARKA-538 9.3: on the EPYC 7763 the magic form beat the conversions' fallback 20 to 1 at
    // 256 bits and lost 1 to 2 at 128, so a fallback host resolves to level 2 only where its
    // preferred long species is at least 256 bits wide. Catches: the width ignored (a 128-bit
    // fallback host at level 2), the bound off by one width (a 256-bit host left at the
    // default), and the width read where the features already said no (a converting host moved
    // off level 3, or an unread list moved to 2 at any width).
    val avx2 = "avx, avx2, fma"
    def level(host: VarkaHostIsa.Reading): Int = {
      val resolved = VarkaSessionEmit.resolve(host)
      // The tests and benchmarks that emit with no session take their options from this helper.
      val options = VarkaHostOptions.of(host)
      assert(options.useAVX === resolved, s"VarkaHostOptions at $host")
      val session = VarkaSessionEmit.of(new SQLConf, host).apply(VarkaEmitOptions.DEFAULTS)
      assert(options.zoneStepMask() === session.zoneStepMask(), s"VarkaHostOptions at $host")
      assert(options.floorMod7() === session.floorMod7(), s"VarkaHostOptions at $host")
      resolved
    }
    def at(features: String, failure: String, bits: Int): Int =
      level(new VarkaHostIsa.Reading("amd64", features, failure, bits))
    val unknown = VarkaEmitOptions.USE_AVX_UNKNOWN
    assert(at(avx2, null, 512) === 2)
    assert(at(avx2, null, 256) === 2)
    assert(at(avx2, null, 128) === unknown)
    assert(at(avx2, null, 0) === unknown, "an unread width")
    for (bits <- Seq(0, 128, 256, 512)) {
      assert(at("avx2, avx512f, avx512dq", null, bits) === VarkaEmitOptions.AVX512_LEVEL,
        s"converting at $bits")
      val loggedBefore = VarkaSessionEmit.setUnreadableLoggedForTesting(true)
      try {
        assert(at("", "IllegalAccessException: no export", bits) === unknown, s"unread at $bits")
      } finally {
        VarkaSessionEmit.setUnreadableLoggedForTesting(loggedBefore)
      }
    }
    assert(level(new VarkaHostIsa.Reading("aarch64", "fp, asimd", null, 128)) ===
      VarkaEmitOptions.AVX512_LEVEL, "a converting host that is not x86")
    assert(level(new VarkaHostIsa.Reading("aarch64", "", "no such method", 128)) === unknown,
      "an unread host that is not x86")
    // The bound is the constant the plan's verdict names, and it reaches the planner's binding.
    assert(VarkaSessionEmit.MAGIC_MIN_LONG_BITS === 256)
    val conf = new SQLConf
    // The two-lane refusal reads this JVM's lanes for a planted x86 host (VARKA-503), so it is set
    // off; the form of a zone's steps follows the lanes all the same (stepMask below).
    conf.setConfString(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false")
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaSessionEmit.USE_AVX_FROM_HOST)
    val narrow = new VarkaHostIsa.Reading("amd64", avx2, null, 128)
    val stepMask: java.lang.Boolean =
      if (VarkaKernelPlan.twoLaneMasksFallBack(narrow)) false else null
    VarkaSessionEmit.setHostForTesting(narrow)
    try {
      // Nothing set but the long vector's width, which the record carries beside the level
      // (VARKA-697): the planted host's, or the lane count this suite's options pin; the form of
      // a remainder by 7 of an x86 host of 128 bits (VARKA-826); and, on a JVM of two long lanes,
      // the form of a zone's steps (VARKA-689).
      val planned = VarkaSessionEmit.of(conf)
      assert(planned === new VarkaSessionEmit(
        unknown, null, java.util.Set.of(), false, null, planned.longBits, stepMask,
        VarkaEmitOptions.FloorMod7.LOW_PRODUCT))
    } finally {
      VarkaSessionEmit.setHostForTesting(null)
    }
  }

  test("an AVX-512 host without AVX512DQ, planted, resolves to the magic form") {
    // VARKA-538 test 3.3: UseAVX=3 with avx512f and no avx512dq is the Xeon Phi class, which no
    // AMD host can make the JVM report, so the fact is planted. The level would say "converts";
    // the feature HotSpot's matcher asks for says they fall back.
    val knights = new VarkaHostIsa.Reading("amd64",
      "avx, avx2, avx512f, avx512cd, avx512er, avx512pf", null, 512)
    assert(knights.conversionsFallBack())
    val conf = new SQLConf
    conf.setConf(SQLConf.VARKA_EMIT_USE_AVX, VarkaSessionEmit.USE_AVX_FROM_HOST)
    val session = VarkaSessionEmit.of(conf, knights)
    assert(session.useAVX === 2)
    assert(VarkaColumnarToRowExec.emitOptions(session).convertsFallBack())
  }

  test("the class dump writes a shape once, and a failed write is neither thrown nor remembered") {
    // Catches: a broken memo (a disk write per task), a throw out of a diagnostics write, and a
    // failed write left in the memo (the shape never dumped again).
    withTempDir { dir =>
      val first = Array[Byte](1, 2, 3)
      VarkaClassDump.dump(dir.getAbsolutePath, "VarkaFusedProjection_a.java", first)
      VarkaClassDump.dump(dir.getAbsolutePath, "VarkaFusedProjection_a.java", Array[Byte](9))
      val file = new File(dir, "VarkaFusedProjection_a.class")
      assert(Files.readAllBytes(file.toPath).toSeq === first.toSeq, "the memo dumped it twice")

      // A directory that is a file: creating it fails, nothing throws, and the shape is dumped
      // once the obstacle is gone.
      val blocked = new File(dir, "blocked")
      Files.write(blocked.toPath, Array[Byte](0))
      VarkaClassDump.dump(blocked.getAbsolutePath, "VarkaFusedProjection_b.java", first)
      assert(blocked.isFile)
      assert(blocked.delete())
      VarkaClassDump.dump(blocked.getAbsolutePath, "VarkaFusedProjection_b.java", first)
      assert(Files.readAllBytes(new File(blocked, "VarkaFusedProjection_b.class").toPath).toSeq ===
        first.toSeq)
    }
  }

  test("the both-bodies check compares a boolean output's data bit by bit, where it is valid") {
    // VARKA-27 2.5: a bit output's data is a bitmap, which the width-sliced compare would read
    // as nothing. One output over 100 rows of a null-free batch, its two bodies' bitmaps planted:
    // equal, they pass; one data bit flipped on a valid row fails; a data bit flipped under a
    // null row is undefined data and passes.
    val len = 100
    val words = ((len + 63) / 64) * 8L
    val arena = Arena.ofConfined()
    try {
      def bitmap(set: Int => Boolean): MemorySegment = {
        val seg = arena.allocate(words, 8)
        for (r <- 0 until len if set(r)) {
          seg.set(ValueLayout.JAVA_BYTE, r / 8L,
            (seg.get(ValueLayout.JAVA_BYTE, r / 8L) | (1 << (r % 8))).toByte)
        }
        seg
      }
      val valid = (r: Int) => r % 7 != 3
      val known = (r: Int) => r % 3 == 0
      def check(otherData: MemorySegment): Unit = {
        VarkaKernelRunner.compareBodies("shape", len, true, Array(0L), Array(0),
          Array(VarkaReproduction.KernelCall.BIT_OUTPUT), Array(false),
          new VarkaKernelRunner.BodyOutputs(
            Array(bitmap(known).address()), Array(bitmap(valid).address())),
          new VarkaKernelRunner.BodyOutputs(
            Array(otherData.address()), Array(bitmap(valid).address())))
      }
      check(bitmap(known))
      // Row 64 is valid and its data bit clear in the served body: the first bit of the second,
      // partial word.
      assert(valid(64) && !known(64))
      val e = intercept[IllegalStateException](check(bitmap(r => known(r) || r == 64)))
      assert(e.getMessage.contains("disagree on output 0 at row 64"), e.getMessage)
      // Row 3 is null: its data bit is not compared.
      assert(!valid(3))
      check(bitmap(r => known(r) && r != 3))
    } finally {
      arena.close()
    }
  }

  test("the both-bodies check accepts any NaN against any NaN on a floating output only") {
    // VARKA-555: which NaN an operation over two NaNs returns is left open by Spark and Java,
    // and the JIT tiers pick different operands, so two bodies may disagree on its bits. A
    // null-free batch of two rows, row 0 equal in both bodies and row 1 planted: two NaNs of
    // different bits pass on a floating output and fail on an integral one of the same width,
    // and the sign of zero and a NaN against a number still fail.
    val len = 2
    val arena = Arena.ofConfined()
    try {
      val validity = arena.allocate(8, 8)
      validity.fill(0xFF.toByte)
      def column(width: Int, row1: Long): MemorySegment = {
        val seg = arena.allocate(len.toLong * width, 8)
        if (width == 8) {
          seg.set(ValueLayout.JAVA_LONG, 0L, 42L)
          seg.set(ValueLayout.JAVA_LONG, 8L, row1)
        } else {
          seg.set(ValueLayout.JAVA_INT, 0L, 42)
          seg.set(ValueLayout.JAVA_INT, 4L, row1.toInt)
        }
        seg
      }
      def check(width: Int, floating: Boolean, served: Long, other: Long): Unit = {
        VarkaKernelRunner.compareBodies("shape", len, true, Array(0L), Array(0),
          Array(width), Array(floating),
          new VarkaKernelRunner.BodyOutputs(
            Array(column(width, served).address()), Array(validity.address())),
          new VarkaKernelRunner.BodyOutputs(
            Array(column(width, other).address()), Array(validity.address())))
      }
      def disagrees(width: Int, floating: Boolean, served: Long, other: Long): Unit = {
        val e = intercept[IllegalStateException](check(width, floating, served, other))
        assert(e.getMessage.contains("disagree on output 0 at row 1"), e.getMessage)
      }
      import java.lang.Double.doubleToRawLongBits
      import java.lang.Float.floatToRawIntBits
      // The coverage fixture's row 7: -NaN and NaN, the two operands of x + x2.
      val negNaN = 0xfff8000000000000L
      val posNaN = 0x7ff8000000000000L
      check(8, floating = true, negNaN, posNaN)
      check(8, floating = true, posNaN, 0x7ff0000000000001L)
      disagrees(8, floating = false, negNaN, posNaN)
      disagrees(8, floating = true, doubleToRawLongBits(0.0), doubleToRawLongBits(-0.0))
      disagrees(8, floating = true, posNaN, doubleToRawLongBits(1.0))
      disagrees(8, floating = true, doubleToRawLongBits(1.0), negNaN)
      // A FLOAT output's NaNs, four bytes each.
      val negNaNf = 0xffc00000L
      val posNaNf = 0x7fc00000L
      check(4, floating = true, negNaNf, posNaNf)
      disagrees(4, floating = false, negNaNf, posNaNf)
      disagrees(4, floating = true, floatToRawIntBits(0.0f).toLong,
        floatToRawIntBits(-0.0f).toLong)
      disagrees(4, floating = true, posNaNf, floatToRawIntBits(1.0f).toLong)
    } finally {
      arena.close()
    }
  }

  test("the both-bodies check skips a row with a null input and reads a selection's bits") {
    // A nullable batch of two rows, its input null on row 0, where both bodies differ on a long
    // output and on a selection bitmap (no data, width 0); row 1 is compared on both.
    val arena = Arena.ofConfined()
    try {
      def seg(rows: Long*): Long = arena.allocateFrom(ValueLayout.JAVA_LONG, rows: _*).address()
      def check(sel: Long): Unit = {
        VarkaKernelRunner.compareBodies("shape", 2, false, Array(seg(2, 0)), Array(1),
          Array(8, 0), Array(false, false),
          new VarkaKernelRunner.BodyOutputs(Array(seg(5, 7), 0L), Array(seg(3, 0), seg(3, 0))),
          new VarkaKernelRunner.BodyOutputs(Array(seg(6, 7), 0L), Array(seg(2, 0), seg(sel, 0))))
      }
      check(sel = 2)
      val e = intercept[IllegalStateException](check(sel = 1))
      assert(e.getMessage.contains("disagree on output 1 at row 1 of a nullable"), e.getMessage)
    } finally {
      arena.close()
    }
  }
}
