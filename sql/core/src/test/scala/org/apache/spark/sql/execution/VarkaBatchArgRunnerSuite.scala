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
import java.nio.file.Files
import java.time.Instant
import java.util.{ArrayList => JArrayList, List => JList, Optional}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

import scala.jdk.CollectionConverters._

import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.{BigIntVector, DateDayVector}
import org.apache.logging.log4j.Level

import org.apache.spark.TaskContext
import org.apache.spark.sql.catalyst.expressions.{Attribute, AttributeReference}
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaBatchArgs, VarkaChronoZone, VarkaFusedKernel, VarkaHostIsa, VarkaJavaTimeZoneData, VarkaKernelWarmth, VarkaKernelWarmup, VarkaMatrix, VarkaReference, VarkaReplay, VarkaReproduction, VarkaShapeCache, VarkaShapeKey, VarkaTestWatchdog, VarkaVectorIR, VarkaZoneData, VarkaZoneLadder, VarkaZoneTable}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.{ZoneForm, ZoneIndex}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.{BitOp, IntArith}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.{ColumnRef, LiteralSlot}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.{BitOpKind, IntOp,
  LaneType, Overflow}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.{
  Resolve, ToInstant, ToInstantKept, ToLocal}
import org.apache.spark.sql.catalyst.util.DateTimeUtils
import org.apache.spark.sql.execution.metric.SQLMetric
import org.apache.spark.sql.execution.varka.{VarkaBatchDeclined, VarkaFallbackAccounting, VarkaKernelRunner, VarkaRangedArrowColumnVector, VarkaReasonMetric}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.test.SharedSparkSession
import org.apache.spark.sql.types.{DataType, DateType, LongType}
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.{ArrowColumnVector, ColumnarBatch, ColumnVector}

/**
 * How the runner prepares the batch arguments of a time zone kernel: from the live rows of each
 * batch, afresh for each batch and each task, or not at all, and then the whole batch goes to the
 * row path under a reason of its own. Each test builds the compile result by hand and drives an
 * evaluator with it, to choose the kernel's nodes, form and columns; the kernels of SQL queries are
 * `VarkaTimestampZoneSuite`'s. The zones and the expected rows are `java.time`'s.
 */
class VarkaBatchArgRunnerSuite extends SharedSparkSession with VarkaTestWatchdog {

  private type Rows = Seq[Option[Long]]

  private val podgorica = "Europe/Podgorica"
  private val losAngeles = "America/Los_Angeles"
  private val hour = 3600L * 1000 * 1000
  private val never = VarkaBatchArgs.NEVER

  private def at(instant: String): Long = DateTimeUtils.instantToMicros(Instant.parse(instant))

  // Podgorica is two hours from UTC from the last Sunday of March to that of October, and one
  // hour for the rest of the year.
  private val summer = (at("2024-06-01T00:00:00Z"), at("2024-08-01T00:00:00Z"))
  private val winter = (at("2024-11-10T00:00:00Z"), at("2025-02-01T00:00:00Z"))
  private val october = (at("2024-10-01T00:00:00Z"), at("2024-11-30T00:00:00Z"))
  private val octoberChange = at("2024-10-27T01:00:00Z")
  private val threeChanges = (at("2024-03-01T00:00:00Z"), at("2025-06-01T00:00:00Z"))

  private def column(ordinal: Int): ColumnRef = new ColumnRef(ordinal, LaneType.LONG)

  private def compiled(
      outputs: Seq[VarkaVectorIR],
      ordinals: Seq[Int],
      zones: Seq[String],
      longs: Seq[Long] = Nil): CompiledVarkaProjection =
    new CompiledVarkaProjection(outputs.asJava, outputs.map(_ => LongType: DataType).asJava,
      ordinals.map(Int.box).asJava, JList.of(), JList.of(), JList.of(),
      longs.map(Long.box).asJava, JList.of(), zones.asJava)

  /** The local time of column 0 in `zone`. */
  private def toLocal(zone: String): CompiledVarkaProjection =
    compiled(Seq(new ToLocal(column(0), 0)), Seq(0), Seq(zone))

  /** The metrics a test reads, and the bundle that holds them. */
  private class Counts {
    val declined = new SQLMetric("sum", 0L)
    val emissionFailures = new SQLMetric("sum", 0L)
    val warmupBatches = new SQLMetric("sum", 0L)
    val rowPathFailures = new SQLMetric("sum", 0L)
    val kernelTime = new SQLMetric("nsTiming", 0L)
    private val reasons = VarkaFallbackAccounting.REASONS.asScala.toSeq
    private val byReason = reasons.map(_ => new SQLMetric("sum", 0L))
    /** The batches served by each rung of the ladder, in its order. */
    val byForm = VarkaZoneLadder.RUNGS.asScala.toSeq.map(_ => new SQLMetric("sum", 0L))
    val metrics: VarkaExecMetrics = VarkaExecMetrics.builder().fallbackBatchesDeclined(declined)
      .emissionFailures(emissionFailures).warmupBatches(warmupBatches)
      .fallbackBatchesRowPath(rowPathFailures)
      .paths(new VarkaExecMetrics.Paths(null, null, kernelTime, null))
      .declinedByReason(byReason.asJava).servedByZoneForm(byForm.asJava).build()

    /** The batches declined for `batch-args`, once it is checked that no other reason has any. */
    def batchArgs: Long = {
      val counted = reasons.zip(byReason.map(m => VarkaReasonMetric.exact(m.value))).toMap
      assert(counted.removed("batch-args").values.sum === 0, counted)
      assert(declined.value === counted("batch-args"))
      counted("batch-args")
    }
  }

  private class ZoneEvaluator(
      val kernel: CompiledVarkaProjection,
      val counts: Counts = new Counts,
      provider: VarkaZoneData.Provider = VarkaJavaTimeZoneData.PROVIDER,
      warmup: Boolean = false,
      session: VarkaSessionEmit = VarkaSessionEmit.DEFAULTS)
    extends VarkaEvaluatorBase(
      (0 until 4).map(i => AttributeReference(s"t$i", LongType)(): Attribute), "Test", None,
      counts.metrics, session, warmup, false) {

    override protected def fusedPlan(): Optional[CompiledVarkaProjection] = Optional.of(kernel)

    override protected def identityEntries(): java.util.Iterator[String] =
      Iterator("to_local").asJava

    override protected def zoneData(): VarkaZoneData.Provider = provider

    def runner: VarkaKernelRunner = fusedRunner()

    /** The runner that has measured {@code input}, as a kernel path takes it. */
    def measured(input: ColumnarBatch): VarkaKernelRunner = batchRunner(input)

    /** The rows of the kernel over {@code input}, with no {@code serveBatch} around it. */
    def direct(input: ColumnarBatch): Seq[Rows] = kernelRows(this, input, taskAllocator())

    def furtherKernel(plan: CompiledVarkaProjection): VarkaKernelPart = kernelPart(plan, Nil)

    /**
     * The batch through the dispatch of an exec node: whether the kernel answered it, and each
     * output's rows, or none for a batch that went to the row path: the kernel is built by hand
     * here, from no expression, so there is no row path to run. `beforeRun` happens once the
     * arguments are filled and before the kernel runs.
     */
    def serve(input: ColumnarBatch, beforeRun: () => Unit = () => ()): (Boolean, Seq[Rows]) =
      serveBatch[(Boolean, Seq[Rows])](input,
        () => (true, kernelRows(this, input, taskAllocator(), beforeRun)),
        () => (false, Nil))
  }

  /** The rows of `evaluator`'s kernel over `input`, its output vectors closed. */
  private def kernelRows(
      evaluator: VarkaEvaluatorBase,
      input: ColumnarBatch,
      allocator: BufferAllocator,
      beforeRun: () => Unit = () => ()): Seq[Rows] = {
    val owned = new JArrayList[ColumnVector]()
    try {
      val columns = evaluator.runKernel(input, input.numRows(), owned, allocator,
        (_, ordinal, rows, target) => {
          beforeRun()
          val vector = new BigIntVector(s"o$ordinal", target)
          vector.allocateNew(rows)
          vector
        })
      columns.toSeq.map { c =>
        (0 until input.numRows()).map(r => if (c.isNullAt(r)) None else Some(c.getLong(r)))
      }
    } finally {
      owned.forEach(_.close())
    }
  }

  /** The rows `java.time` gives for `kernel` over `input`. */
  private def expected(kernel: CompiledVarkaProjection, input: ColumnarBatch): Seq[Rows] = {
    val columns = kernel.inputOrdinals.asScala.toSeq.map(o => input.column(o))
    val longs = kernel.longLiterals.asScala.map(_.longValue).toArray
    kernel.outputs.asScala.toSeq.map { output =>
      (0 until input.numRows()).map { r =>
        val nulls = columns.map(_.isNullAt(r)).toArray
        val row = columns.map { c =>
          if (c.isNullAt(r)) 0L
          else if (c.dataType == DateType) c.getInt(r).toLong
          else c.getLong(r)
        }.toArray
        val value = VarkaReference.mixedValue(output, row, nulls, Array.empty[Int], longs, null,
          kernel.zones)
        if (value.isPresent) Some(value.getAsLong) else None
      }
    }
  }

  /** `n` instants spread over `range`, both ends among them. */
  private def spread(range: (Long, Long), n: Int = 1001): Rows =
    (0 until n).map(i => Some(range._1 + (range._2 - range._1) / (n - 1) * i)).updated(
      n - 1, Some(range._2))

  /** `rows` with every third one null. */
  private def withNulls(rows: Rows): Rows =
    rows.zipWithIndex.map { case (v, i) => if (i % 3 == 1) None else v }

  /**
   * Runs `body` in a task of its own, with a function that makes a batch of long columns, or of
   * dates at the ordinals in `dates`. A null row holds a value near an end of its type, which no
   * batch range may take in.
   */
  private def withTask(form: ZoneForm, dates: Set[Int] = Set.empty)(
      body: (Seq[Rows] => ColumnarBatch) => Unit): Unit = {
    val previous = VarkaColumnarToRowExec.currentEmitOptions
    val initial = ArrowUtils.rootAllocator.getAllocatedMemory
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val batches = new JArrayList[ColumnarBatch]()
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    VarkaColumnarToRowExec.setEmitOptionsForTesting(VarkaMatrix.base.withZoneForm(form))
    def batch(columns: Seq[Rows]): ColumnarBatch = {
      val vectors = columns.zipWithIndex.map { case (rows, ordinal) =>
        if (dates(ordinal)) dateColumn(rows, allocator) else {
        val vector = new BigIntVector("t", allocator)
        vector.allocateNew(math.max(rows.size, 1))
        rows.zipWithIndex.foreach {
          case (Some(value), i) => vector.set(i, value)
          case (None, i) =>
            vector.setNull(i)
            vector.getDataBuffer.setLong(i * 8L,
              if (i % 2 == 0) Long.MinValue + i else Long.MaxValue - i)
        }
        vector.setValueCount(rows.size)
        new ArrowColumnVector(vector): ColumnVector
        }
      }
      val made = new ColumnarBatch(vectors.toArray, columns.head.size)
      batches.add(made)
      made
    }
    try {
      try body(batch) finally {
        context.markTaskCompleted(None)
        batches.forEach(_.close())
      }
      assert(ArrowUtils.rootAllocator.getAllocatedMemory === initial,
        "the test left Arrow memory allocated")
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(previous)
      TaskContext.unset()
      allocator.close()
    }
  }

  /** A date column of `rows`; a null row holds a day near an end of an int. */
  private def dateColumn(rows: Rows, allocator: BufferAllocator): ColumnVector = {
    val vector = new DateDayVector("d", allocator)
    vector.allocateNew(math.max(rows.size, 1))
    rows.zipWithIndex.foreach {
      case (Some(day), i) => vector.set(i, day.toInt)
      case (None, i) =>
        vector.setNull(i)
        vector.getDataBuffer.setInt(i * 4L, if (i % 2 == 0) Int.MinValue + i else Int.MaxValue - i)
    }
    vector.setValueCount(rows.size)
    new ArrowColumnVector(vector)
  }

  private def assertServed(evaluator: ZoneEvaluator, input: ColumnarBatch): Unit = {
    val (byKernel, rows) = evaluator.serve(input)
    assert(byKernel, "the batch went to the row path")
    assert(rows === expected(evaluator.kernel, input))
  }

  /** Asserts that the whole batch takes the row path, counted once more under `batch-args`. */
  private def assertDeclined(evaluator: ZoneEvaluator, input: ColumnarBatch): Unit = {
    val before = evaluator.counts.batchArgs
    val (byKernel, rows) = evaluator.serve(input)
    assert(!byKernel && rows.isEmpty, "the kernel answered the batch")
    assert(evaluator.counts.batchArgs === before + 1)
  }

  test("a batch inside one offset is served, with that offset and no step") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      for (rows <- Seq(spread(summer), withNulls(spread(summer)), Seq(Some(summer._1)))) {
        assertServed(evaluator, batch(Seq(rows)))
        assert(evaluator.runner.longArgs.toSeq === Seq(2 * hour, never, 0L, never, 0L))
      }
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("each batch has its own arguments: summer, across a change, winter, and back") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      for (range <- Seq(summer, october, winter, october, summer)) {
        assertServed(evaluator, batch(Seq(spread(range))))
        assertServed(evaluator, batch(Seq(withNulls(spread(range)))))
      }
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("a batch across more changes than the kernel has steps is declined whole, by name") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      assertDeclined(evaluator, batch(Seq(spread(threeChanges))))
      // The next batch is served as if there had been none before it.
      assertServed(evaluator, batch(Seq(spread(winter))))
      assertDeclined(evaluator, batch(Seq(withNulls(spread(threeChanges)))))
    }
  }

  test("a kernel of eight steps serves a batch across three changes, one of none declines one") {
    withTask(ZoneForm.STEPS_8) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      assertServed(evaluator, batch(Seq(spread(threeChanges))))
      assert(evaluator.counts.batchArgs === 0)
    }
    withTask(ZoneForm.ONE) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      assertServed(evaluator, batch(Seq(spread(summer))))
      assertDeclined(evaluator, batch(Seq(spread(october))))
      // The change is the least instant: its new offset is the only one.
      assertServed(evaluator, batch(Seq(Seq(Some(octoberChange), Some(octoberChange + 1)))))
      assertDeclined(evaluator, batch(Seq(Seq(Some(octoberChange), Some(octoberChange - 1)))))
    }
  }

  test("a count that stopped at the least cap the interface allows still declines the batch") {
    // Nine is one more than the steps of any kernel. The batch spans twenty changes, which the
    // data must not be asked to write into eight steps.
    val capped: VarkaZoneData.Provider = id => {
      val data = VarkaJavaTimeZoneData.PROVIDER.of(id)
      new VarkaZoneData {
        override def id(): String = data.id()
        override def fixed(): Boolean = data.fixed()
        override def changes(least: Long, greatest: Long): Int =
          math.min(data.changes(least, greatest), 9)
        override def localChanges(least: Long, greatest: Long): Int =
          math.min(data.localChanges(least, greatest), 9)
        override def toLocalArgs(
            least: Long, greatest: Long, steps: Int, args: Array[Long], first: Int): Unit =
          data.toLocalArgs(least, greatest, steps, args, first)
        override def toInstantArgs(node: VarkaVectorIR.Zoned, least: Long, greatest: Long,
            steps: Int, args: Array[Long], first: Int): Unit =
          data.toInstantArgs(node, least, greatest, steps, args, first)
        override def toLocalTable(args: Array[Long], first: Int): Boolean =
          data.toLocalTable(args, first)
        override def toInstantTable(args: Array[Long], first: Int): Boolean =
          data.toInstantTable(args, first)
      }
    }
    withTask(ZoneForm.STEPS_8) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica), provider = capped)
      assertDeclined(evaluator,
        batch(Seq(spread((at("2010-01-01T00:00:00Z"), at("2020-01-01T00:00:00Z"))))))
      assertServed(evaluator, batch(Seq(spread(threeChanges))))
    }
  }

  test("a live row within 18 hours of an end of a long declines its batch, one at 18 does not") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      val least = Long.MinValue + VarkaBatchArgs.MAX_OFFSET_MICROS
      val greatest = Long.MaxValue - VarkaBatchArgs.MAX_OFFSET_MICROS
      for (served <- Seq(least, greatest)) {
        assertServed(evaluator, batch(Seq(Seq(Some(served), None))))
      }
      for (declined <- Seq(Long.MinValue, Long.MinValue + 1, least - 1, greatest + 1,
          Long.MaxValue - 1, Long.MaxValue)) {
        assertDeclined(evaluator, batch(Seq(Seq(Some(declined), None))))
      }
    }
  }

  test("a batch with no live row is served all null after any batch, and an empty one is not " +
      "declined") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      assertServed(evaluator, batch(Seq(spread(october))))
      assert(evaluator.runner.longArgs(1) === octoberChange)
      assertServed(evaluator, batch(Seq(Seq.fill(65)(None))))
      assert(evaluator.runner.longArgs.toSeq === Seq(0L, never, 0L, never, 0L))
      val empty = batch(Seq(Nil))
      assert(!evaluator.canRun(empty))
      assert(evaluator.serve(empty) === ((false, Nil)))
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("a column that carries its range is filled from it, and one wider than the rows is exact") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      def carrying(rows: Rows, range: (Long, Long)): ColumnarBatch = {
        val plain = batch(Seq(rows))
        val vector = plain.column(0).asInstanceOf[ArrowColumnVector].getValueVector
        new ColumnarBatch(
          Array[ColumnVector](new VarkaRangedArrowColumnVector(vector, range._1, range._2)),
          plain.numRows())
      }
      for (rows <- Seq(spread(summer), withNulls(spread(summer)))) {
        assertServed(evaluator, carrying(rows, summer))
        assert(evaluator.runner.longArgs.toSeq === Seq(2 * hour, never, 0L, never, 0L))
        // The change of October is filled, which no row reaches: the range is the vector's.
        assertServed(evaluator, carrying(rows, (summer._1, october._2)))
        assert(evaluator.runner.longArgs(1) === octoberChange)
      }
      assertServed(evaluator, carrying(Seq.fill(65)(None), october))
      assert(evaluator.runner.longArgs.toSeq === Seq(0L, never, 0L, never, 0L))
      assert(evaluator.counts.batchArgs === 0)
      // A range too wide for the kernel costs the batch the row path, and no answer.
      assertDeclined(evaluator, carrying(spread(summer), threeChanges))
    }
  }

  test("two zones over two columns, after a literal: each program is filled from its own column") {
    withTask(ZoneForm.STEPS_2) { batch =>
      // The kernel's inputs are columns 3 and 1 of the batch, and column 0 and 2 would decline.
      val mask = 0xFFFFFFFFFFFFL
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new BitOp(BitOpKind.AND, new ToLocal(column(1), 1),
            new LiteralSlot(0, LaneType.LONG)),
          new ToLocal(column(0), 0)),
        Seq(3, 1), Seq(podgorica, losAngeles), Seq(mask)))
      val unread = spread(threeChanges)
      for ((first, second) <- Seq((summer, winter), (october, summer), (winter, october))) {
        assertServed(evaluator,
          batch(Seq(unread, withNulls(spread(second)), unread, spread(first))))
      }
      assert(evaluator.runner.longArgs.head === mask)
      assert(evaluator.counts.batchArgs === 0)
      // One column too wide declines the batch for both outputs.
      assertDeclined(evaluator,
        batch(Seq(unread, spread(threeChanges), unread, spread(summer))))
      assertDeclined(evaluator,
        batch(Seq(unread, spread(summer), unread, spread(threeChanges))))
    }
  }

  /** `left + right` on the long lane, wrapping, as a timestamp sum's lowering may. */
  private def plus(left: VarkaVectorIR, right: VarkaVectorIR): IntArith =
    new IntArith(IntOp.ADD, Overflow.WRAP, left, right)

  private def literal(slot: Int): LiteralSlot = new LiteralSlot(slot, LaneType.LONG)

  test("a sum's range, not its column's, chooses the offsets") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new ToLocal(plus(column(0), literal(0)), 0)), Seq(0), Seq(podgorica), Seq(hour)))
      // The column lies in the hour before each change, so the sum is past it.
      for (change <- Seq(octoberChange, at("2025-03-30T01:00:00Z"))) {
        assertServed(evaluator, batch(Seq(spread((change - hour, change - 1)))))
      }
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("greatest of two columns is filled from both ranges") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new ToLocal(new Greatest(column(0), column(1)), 0)), Seq(0, 1), Seq(podgorica)))
      val july = spread(summer).zipWithIndex.map { case (v, i) => if (i % 3 == 1) None else v }
      val january = spread(winter).zipWithIndex.map { case (v, i) => if (i % 3 == 2) None else v }
      assertServed(evaluator, batch(Seq(july, january)))
      assertServed(evaluator, batch(Seq(january, july)))
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("a column with no live row adds nothing under greatest and empties a sum") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val greatest = new ToLocal(new Greatest(column(0), column(1)), 0)
      val sum = new ToLocal(plus(column(0), column(1)), 0)
      val evaluator =
        new ZoneEvaluator(compiled(Seq(greatest, sum), Seq(0, 1), Seq(podgorica)))
      val empty: Rows = Seq.fill(1001)(None)
      // The first batch leaves arguments of a change behind.
      for (rows <- Seq((spread(october), spread(october)), (spread(winter), empty),
          (empty, spread(summer)), (empty, empty))) {
        assertServed(evaluator, batch(Seq(rows._1, rows._2)))
      }
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("a sum that would leave a long declines the batch") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val half = Long.MaxValue / 2
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new ToLocal(plus(column(0), literal(0)), 0)), Seq(0), Seq(podgorica), Seq(half)))
      assertDeclined(evaluator, batch(Seq(Seq(Some(0L), Some(half + 10)))))
    }
  }

  test("two zone nodes over one column are each filled from their own range") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new ToLocal(column(0), 0), new ToLocal(plus(column(0), literal(0)), 0)), Seq(0),
        Seq(podgorica), Seq(hour)))
      assertServed(evaluator, batch(Seq(spread((octoberChange - hour, octoberChange - 1)))))
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("nulls over values near the ends of a long do not reach a computed operand's range") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new ToLocal(plus(column(0), literal(0)), 0)), Seq(0), Seq(podgorica), Seq(hour)))
      assertServed(evaluator, batch(Seq(withNulls(spread(october)))))
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  /** The midnight of the date column at kernel input 0, in microseconds. */
  private def midnight: CompiledVarkaProjection =
    compiled(Seq(new ToLocal(new IntArith(IntOp.MUL, Overflow.WRAP,
      new WidenLane(new ColumnRef(0, LaneType.INT), LaneType.LONG), literal(0)), 0)), Seq(0),
      Seq(podgorica), Seq(24 * hour))

  test("a date's midnight is filled from the int column's range") {
    withTask(ZoneForm.STEPS_2, dates = Set(0)) { batch =>
      val evaluator = new ZoneEvaluator(midnight)
      val day = Math.floorDiv(octoberChange, 24 * hour)
      val days: Rows = (0 until 1001).map(i => Some(day - 3 + i % 7))
      assertServed(evaluator, batch(Seq(days)))
      assertServed(evaluator, batch(Seq(withNulls(days))))
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("an all-null date column runs and answers all null") {
    withTask(ZoneForm.STEPS_2, dates = Set(0)) { batch =>
      val evaluator = new ZoneEvaluator(midnight)
      assertServed(evaluator, batch(Seq(Seq.fill(1001)(None))))
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("under the ladder a computed operand runs the least form that covers its range") {
    withTask(ZoneForm.LADDER) { batch =>
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new ToLocal(plus(column(0), literal(0)), 0)), Seq(0), Seq(podgorica), Seq(hour)))
      val week = (at("2024-06-01T00:00:00Z"), at("2024-06-08T00:00:00Z"))
      assert(servedBy(evaluator, batch(Seq(spread(week)))) === 0)
      assert(servedBy(evaluator, batch(Seq(spread(spanning(2))))) === 1)
      // The rung follows the sum's changes, not the column's: a column before the change whose
      // sum spans it, and one that spans it whose sum lies past it.
      val minute = hour / 60
      assert(servedBy(evaluator,
        batch(Seq(spread((octoberChange - 90 * minute, octoberChange - 30 * minute))))) === 1)
      assert(servedBy(evaluator,
        batch(Seq(spread((octoberChange - 30 * minute, octoberChange + 30 * minute))))) === 0)
    }
  }

  test("a program of local times is filled on the local line, and a batch that touches a gap " +
      "needs a step") {
    withTask(ZoneForm.ONE) { batch =>
      // From 03:30 on 14 March 2021, half an hour past the gap. As instants, these rows lie on both
      // sides of the change, at 10:00.
      val after = (0 until 65).map(i => Option(at("2021-03-14T03:30:00Z") + i * hour / 4))
      val inGap = Option(at("2021-03-14T02:59:59.999999Z"))
      val offsets: Rows = after.map(_ => Some(-7 * hour))
      for (node <- Seq(new ToInstant(column(0), 0, Resolve.EARLIER),
          new ToInstant(column(0), 0, Resolve.GAP_END),
          new ToInstantKept(column(0), column(1), 0))) {
        val ordinals = if (node.isInstanceOf[ToInstantKept]) Seq(0, 1) else Seq(0)
        val evaluator = new ZoneEvaluator(compiled(Seq(node), ordinals, Seq(losAngeles)),
          provider = VarkaChronoZone.PROVIDER)
        assertServed(evaluator, batch(Seq(after, offsets)))
        // What the null rows hold is near the ends of a long, and does not count.
        assertServed(evaluator, batch(Seq(withNulls(after), offsets)))
        assert(evaluator.runner.longArgs.toSeq === Seq(-7 * hour))
        assertServed(evaluator, batch(Seq(after.map(_ => None), offsets)))
        assert(evaluator.counts.batchArgs === 0)
        assertDeclined(evaluator, batch(Seq(after.updated(3, inGap), offsets)))
      }
    }
  }

  test("two runners of one shape keep their own arguments") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val one = new ZoneEvaluator(toLocal(podgorica))
      // Another zone is no other shape: the class is the same one.
      val other = new ZoneEvaluator(toLocal(losAngeles))
      assert(one.runner.shapeHash === other.runner.shapeHash)
      val inputs = Map(one -> batch(Seq(spread(summer))), other -> batch(Seq(spread(october))))
      for ((mine, theirs) <- Seq((one, other), (other, one), (one, other))) {
        // The other runner fills its arguments between this one's fill and its kernel's run.
        val (byKernel, rows) = mine.serve(inputs(mine),
          () => theirs.measured(inputs(theirs)).fill(inputs(theirs), inputs(theirs).numRows()))
        assert(byKernel)
        assert(rows === expected(mine.kernel, inputs(mine)))
      }
    }
  }

  test("a further kernel of a projection finds its zones where the first one does") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      val plan = toLocal(losAngeles)
      val part = evaluator.furtherKernel(plan)
      val input = batch(Seq(spread(october)))
      assert(part.canRun(input))
      assert(kernelRows(part, input, part.taskAllocator()) === expected(plan, input))
      val declined = intercept[VarkaBatchDeclined] {
        kernelRows(part, batch(Seq(spread(threeChanges))), part.taskAllocator())
      }
      assert(declined.status === VarkaKernelRunner.STATUS_BATCH_ARGS)
      assert(declined.kernel === part.kernelIdentity())
    }
  }

  /** The zone data of {@code inner}, counting how often the changes of a range are asked. */
  private class CountingZone(inner: VarkaZoneData, asked: AtomicInteger) extends VarkaZoneData {
    override def id(): String = inner.id()
    override def fixed(): Boolean = inner.fixed()
    override def changes(least: Long, greatest: Long): Int = {
      asked.incrementAndGet()
      inner.changes(least, greatest)
    }
    override def localChanges(least: Long, greatest: Long): Int =
      inner.localChanges(least, greatest)
    override def toLocalArgs(
        least: Long, greatest: Long, steps: Int, args: Array[Long], first: Int): Unit =
      inner.toLocalArgs(least, greatest, steps, args, first)
    override def toInstantArgs(node: VarkaVectorIR.Zoned, least: Long, greatest: Long,
        steps: Int, args: Array[Long], first: Int): Unit =
      inner.toInstantArgs(node, least, greatest, steps, args, first)
    override def toLocalTable(args: Array[Long], first: Int): Boolean =
      inner.toLocalTable(args, first)
    override def toInstantTable(args: Array[Long], first: Int): Boolean =
      inner.toInstantTable(args, first)
  }

  private def counting(asked: AtomicInteger): VarkaZoneData.Provider =
    id => new CountingZone(VarkaJavaTimeZoneData.PROVIDER.of(id), asked)

  test("a batch's range is measured once, before the fill") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val asked = new AtomicInteger()
      val evaluator = new ZoneEvaluator(toLocal(podgorica), provider = counting(asked))
      for (range <- Seq(summer, october, winter)) {
        assertServed(evaluator, batch(Seq(spread(range))))
      }
      assert(asked.get() === 3)
    }
  }

  test("the kernel time of a batch holds the pass over its ranges") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val pause = TimeUnit.MILLISECONDS.toNanos(20)
      val slow: VarkaZoneData.Provider = id =>
        new CountingZone(VarkaJavaTimeZoneData.PROVIDER.of(id), new AtomicInteger()) {
          override def changes(least: Long, greatest: Long): Int = {
            val start = System.nanoTime()
            while (System.nanoTime() - start < pause) Thread.onSpinWait()
            super.changes(least, greatest)
          }
        }
      val evaluator = new ZoneEvaluator(toLocal(podgorica), provider = slow)
      assertServed(evaluator, batch(Seq(spread(summer))))
      assert(evaluator.counts.kernelTime.value >= pause)
      // A batch that the pass declines is no batch of the kernel's.
      val served = evaluator.counts.kernelTime.value
      assert(evaluator.serve(batch(Seq(spread(threeChanges)))) === ((false, Nil)))
      assert(evaluator.counts.kernelTime.value === served)
    }
  }

  test("a caller with no serveBatch measures the batch itself") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val asked = new AtomicInteger()
      val evaluator = new ZoneEvaluator(toLocal(podgorica), provider = counting(asked))
      for (range <- Seq(summer, winter)) {
        val input = batch(Seq(spread(range)))
        assert(evaluator.direct(input) === expected(evaluator.kernel, input))
      }
      assert(asked.get() === 2)
    }
  }

  test("a batch whose readiness is asked before any canRun is still measured") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      val input = batch(Seq(spread(summer)))
      assert(evaluator.kernelReady(input))
      assert(evaluator.direct(input) === expected(evaluator.kernel, input))
    }
  }

  test("a batch that was prepared and not run leaves nothing behind") {
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      val inSummer = batch(Seq(spread(summer)))
      val fellBack = evaluator.serveBatch[Boolean](inSummer,
        () => throw new VarkaBatchDeclined(VarkaKernelRunner.STATUS_FORCED), () => true)
      assert(fellBack)
      val inWinter = batch(Seq(spread(winter)))
      assert(evaluator.direct(inWinter) === expected(evaluator.kernel, inWinter))
    }
  }

  // Ten years, whose twenty changes no kernel has steps for.
  private val tenYears = (at("2015-01-01T00:00:00Z"), at("2025-01-01T00:00:00Z"))

  /** `rows` in an order that has nothing to do with time. */
  private def shuffled(rows: Rows): Rows =
    rows.indices.map(i => rows((i * 7919L % rows.size).toInt))

  test("a table serves ten years in no order, some of the rows null") {
    withTask(ZoneForm.TABLE) { batch =>
      for (provider <- Seq(VarkaJavaTimeZoneData.PROVIDER, VarkaChronoZone.PROVIDER)) {
        val evaluator = new ZoneEvaluator(toLocal(losAngeles), provider = provider)
        for (rows <- Seq(shuffled(spread(tenYears)), withNulls(shuffled(spread(tenYears))))) {
          assertServed(evaluator, batch(Seq(rows)))
        }
        assert(evaluator.runner.longArgs.length === VarkaZoneTable.LONGS)
        assert(evaluator.counts.batchArgs === 0)
      }
    }
  }

  test("a table declines a batch with a live row before 1900 or after 2099, and no other") {
    withTask(ZoneForm.TABLE) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(losAngeles))
      // Daylight saving is on in July 2100, and the last bucket has the offset of winter.
      for (outside <- Seq(at("2100-07-01T00:00:00Z"), at("1899-07-01T00:00:00Z"),
          VarkaZoneTable.LIMIT, VarkaZoneTable.ORIGIN - 1)) {
        assertDeclined(evaluator, batch(Seq(spread(tenYears).updated(7, Some(outside)))))
      }
      // A null row holds a value outside the table.
      assertServed(evaluator, batch(Seq(spread(tenYears).updated(7, None))))
      assertServed(evaluator, batch(Seq(
        Seq(Some(VarkaZoneTable.ORIGIN), None, Some(VarkaZoneTable.LIMIT - 1)))))
    }
  }

  test("a table of local times serves ten years in no order by each rule, and declines a batch " +
      "with a live row outside it") {
    withTask(ZoneForm.TABLE) { batch =>
      for (provider <- Seq(VarkaJavaTimeZoneData.PROVIDER, VarkaChronoZone.PROVIDER);
          node <- Seq(new ToInstant(column(0), 0, Resolve.EARLIER),
            new ToInstant(column(0), 0, Resolve.GAP_END),
            new ToInstantKept(column(0), column(1), 0))) {
        val ordinals = if (node.isInstanceOf[ToInstantKept]) Seq(0, 1) else Seq(0)
        val evaluator = new ZoneEvaluator(compiled(Seq(node), ordinals, Seq(losAngeles)),
          provider = provider)
        // The offset of summer and that of winter in turn.
        def columns(local: Rows): ColumnarBatch =
          batch(Seq(local, local.indices.map(i => Some((if (i % 2 == 0) -7 else -8) * hour))))
        val rows = shuffled(spread(tenYears))
        assertServed(evaluator, columns(rows))
        assertServed(evaluator, columns(withNulls(rows)))
        assert(evaluator.counts.batchArgs === 0)
        assertDeclined(evaluator, columns(rows.updated(7, Some(VarkaZoneTable.LIMIT))))
        assertDeclined(evaluator, columns(rows.updated(7, Some(VarkaZoneTable.ORIGIN - 1))))
        assertServed(evaluator, columns(rows.updated(7, None)))
      }
    }
  }

  test("a table that several programs read is written once, and every one of them reads it") {
    withTask(ZoneForm.TABLE) { batch =>
      val written = new AtomicInteger()
      val counted: VarkaZoneData.Provider = id =>
        new CountingZone(VarkaJavaTimeZoneData.PROVIDER.of(id), new AtomicInteger()) {
          override def toLocalTable(args: Array[Long], first: Int): Boolean = {
            written.incrementAndGet()
            super.toLocalTable(args, first)
          }
          override def toInstantTable(args: Array[Long], first: Int): Boolean = {
            written.incrementAndGet()
            super.toInstantTable(args, first)
          }
        }
      // Six nodes: two local times and three instants in Los Angeles, a local time in Podgorica.
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new ToLocal(column(1), 0), new ToInstant(column(1), 0, Resolve.EARLIER),
          new ToLocal(column(0), 1), new ToLocal(column(0), 0),
          new ToInstant(column(0), 0, Resolve.GAP_END),
          new ToInstantKept(column(0), column(1), 0)),
        Seq(0, 1), Seq(losAngeles, podgorica)), provider = counted)
      val rows = shuffled(spread(tenYears))
      assertServed(evaluator, batch(Seq(rows, rows.reverse)))
      assertServed(evaluator, batch(Seq(withNulls(rows), rows)))
      assert(evaluator.runner.longArgs.length === 3 * VarkaZoneTable.LONGS)
      assert(written.get() === 3)
      // The range of each operand is still looked at by itself.
      assertDeclined(evaluator,
        batch(Seq(rows, rows.updated(7, Some(VarkaZoneTable.LIMIT)))))
    }
  }

  test("a table is as it was after a batch of nulls alone") {
    withTask(ZoneForm.TABLE) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(losAngeles))
      assertServed(evaluator, batch(Seq(spread(tenYears))))
      val table = evaluator.runner.longArgs.toSeq
      assertServed(evaluator, batch(Seq(Seq.fill(65)(None))))
      assertServed(evaluator, batch(Seq(shuffled(spread(tenYears)))))
      assert(evaluator.runner.longArgs.toSeq === table)
      assert(evaluator.counts.batchArgs === 0)
    }
  }

  test("two runners of one shape read a table each") {
    withTask(ZoneForm.TABLE) { batch =>
      val one = new ZoneEvaluator(toLocal(podgorica))
      val other = new ZoneEvaluator(toLocal(losAngeles))
      assert(one.runner.shapeHash === other.runner.shapeHash)
      for (evaluator <- Seq(one, other, one)) {
        assertServed(evaluator, batch(Seq(spread(tenYears))))
      }
    }
  }

  /** The reference's zones, none of which has a table. */
  private val withoutTable: VarkaZoneData.Provider = id =>
    new CountingZone(VarkaJavaTimeZoneData.PROVIDER.of(id), new AtomicInteger()) {
      override def toLocalTable(args: Array[Long], first: Int): Boolean = false
    }

  test("a runner makes the room of its index map once for its longest batch") {
    withTask(ZoneForm.TABLE) { batch =>
      VarkaColumnarToRowExec.setEmitOptionsForTesting(
        VarkaMatrix.base.withZoneForm(ZoneForm.TABLE).withZoneIndex(ZoneIndex.MAP))
      val evaluator = new ZoneEvaluator(toLocal(losAngeles))
      assertServed(evaluator, batch(Seq(spread(tenYears, 65))))
      val short = evaluator.runner.scalarArgs
      assertServed(evaluator, batch(Seq(spread(tenYears, 1001))))
      val long = evaluator.runner.scalarArgs
      assert(long.length > short.length)
      for (n <- Seq(3, 1001, 64)) {
        assertServed(evaluator, batch(Seq(shuffled(spread(tenYears, n)))))
        assert(evaluator.runner.scalarArgs eq long, s"$n rows")
      }
    }
  }

  test("a kernel with an index map warms on a batch shorter than the warm-up's calls") {
    assume(VarkaKernelWarmup.canWarm(), "this JVM warms no kernel")
    withTask(ZoneForm.TABLE) { batch =>
      VarkaColumnarToRowExec.setEmitOptionsForTesting(
        VarkaMatrix.base.withZoneForm(ZoneForm.TABLE).withZoneIndex(ZoneIndex.MAP))
      // A shape no other test of this JVM warms.
      val plan = compiled(
        Seq(plus(new ToLocal(column(0), 0), literal(0))), Seq(0), Seq(losAngeles), Seq(hour))
      val evaluator = new ZoneEvaluator(plan, warmup = true)
      val input = batch(Seq(spread(tenYears, 5)))
      val appender = new LogAppender("a failed warm-up")
      withLogAppender(appender, level = Some(Level.WARN)) {
        evaluator.serve(input)
        assert(VarkaKernelWarmup.awaitIdle(120000))
      }
      assert(!appender.loggingEvents.exists(
        _.getMessage.getFormattedMessage.contains("failed during its warm-up")))
      assertServed(evaluator, input)
    }
  }

  test("a zone with no table declines every batch by name, and its kernel is no failed one") {
    withTask(ZoneForm.TABLE) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(losAngeles), provider = withoutTable)
      assertDeclined(evaluator, batch(Seq(spread(tenYears))))
      assertDeclined(evaluator, batch(Seq(Seq(Some(0L)))))
      assert(evaluator.counts.emissionFailures.value === 0)
    }
  }

  test("a table declines a batch whose operand has no known range") {
    withTask(ZoneForm.TABLE) { batch =>
      val half = Long.MaxValue / 2
      val evaluator = new ZoneEvaluator(compiled(
        Seq(new ToLocal(plus(column(0), literal(0)), 0)), Seq(0), Seq(podgorica), Seq(half)))
      assertDeclined(evaluator, batch(Seq(Seq(Some(0L), Some(half + 10)))))
    }
  }

  // Batches of Podgorica by the number of changes each spans, which a test below checks.
  private val spanning: Map[Int, (Long, Long)] = Map(
    0 -> summer,
    1 -> october,
    2 -> ((at("2024-03-01T00:00:00Z"), at("2024-11-30T00:00:00Z"))),
    3 -> threeChanges,
    8 -> ((at("2021-01-01T00:00:00Z"), at("2025-01-01T00:00:00Z"))),
    9 -> ((at("2020-10-01T00:00:00Z"), at("2025-01-01T00:00:00Z"))))

  test("the ladder tests' ranges span the changes they are named for") {
    val zone = VarkaJavaTimeZoneData.PROVIDER.of(podgorica)
    for ((count, (least, greatest)) <- spanning) {
      assert(zone.changes(least, greatest) === count, count)
    }
  }

  /**
   * Serves `input` by the kernel and returns the rung of the form that answered it, after checking
   * that one was counted and that the runner in hand is of that form.
   */
  private def servedBy(evaluator: ZoneEvaluator, input: ColumnarBatch): Int = {
    val before = evaluator.counts.byForm.map(_.value)
    assertServed(evaluator, input)
    val counted = evaluator.counts.byForm.map(_.value).zip(before).map { case (a, b) => a - b }
    assert(counted.sum === 1, counted)
    val rung = counted.indexOf(1L)
    val programs = VarkaBatchArgs.layout(evaluator.kernel.outputs, evaluator.kernel.numLiterals,
      VarkaMatrix.base.withZoneForm(VarkaZoneLadder.RUNGS.get(rung)))
    assert(evaluator.runner.longArgs.length ===
      programs.asScala.map(p => p.first + p.count).max)
    rung
  }

  /** Whether this host's ladder ends in the kernel that reads the zones' tables. */
  private val hasTable = !VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host())

  /** Asserts that the table's kernel answers `input`, or that it declines on a host with none. */
  private def assertByTable(evaluator: ZoneEvaluator, input: ColumnarBatch): Unit = {
    if (hasTable) assert(servedBy(evaluator, input) === 3) else assertDeclined(evaluator, input)
  }

  private def lookups(): Long = VarkaShapeCache.hitCount + VarkaShapeCache.missCount

  test("under the ladder each batch runs the least form that covers it, and runs once") {
    withTask(ZoneForm.LADDER) { batch =>
      val asked = new AtomicInteger()
      val evaluator = new ZoneEvaluator(toLocal(podgorica), provider = counting(asked))
      // ONE, STEPS_2, STEPS_2, STEPS_8, STEPS_8, and past every rung of steps.
      for ((count, rung) <- Seq(0 -> 0, 1 -> 1, 2 -> 1, 3 -> 2, 8 -> 2)) {
        assert(servedBy(evaluator, batch(Seq(spread(spanning(count))))) === rung, count)
      }
      assertByTable(evaluator, batch(Seq(spread(spanning(9)))))
      // The pass ran once a batch, whatever became of the last one.
      assert(asked.get() === 6)
      // One output, so a kernel that ran twice would allocate twice.
      var allocations = 0
      val input = batch(Seq(spread(spanning(3))))
      assert(evaluator.serve(input, () => allocations += 1)._1)
      assert(allocations === 1)
    }
  }

  test("under the ladder the table serves what no form of steps covers, and no other batch") {
    withTask(ZoneForm.LADDER) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      assert(servedBy(evaluator, batch(Seq(spread(spanning(2))))) === 1)
      var seen = lookups()
      assertByTable(evaluator, batch(Seq(shuffled(spread(tenYears)))))
      assert(lookups() - seen === (if (hasTable) 1 else 0))
      assert(servedBy(evaluator, batch(Seq(spread(spanning(0))))) === 0)
      seen = lookups()
      assertByTable(evaluator, batch(Seq(withNulls(shuffled(spread(tenYears))))))
      assert(lookups() === seen, "the table's class was looked up again")
    }
  }

  test("under the ladder ten years with a row past the table decline, and four years across its " +
      "end run by steps") {
    withTask(ZoneForm.LADDER) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(losAngeles))
      val outside = Some(at("2100-07-01T00:00:00Z"))
      assertDeclined(evaluator, batch(Seq(spread(tenYears).updated(7, outside))))
      val across = (at("2098-06-01T00:00:00Z"), at("2101-06-01T00:00:00Z"))
      assert(servedBy(evaluator, batch(Seq(spread(across)))) === 2)
    }
  }

  /** The local times of column 0 and the instants of column 1, in Los Angeles. */
  private val bothLines = compiled(
    Seq(new ToLocal(column(0), 0), new ToInstant(column(1), 0, Resolve.EARLIER)), Seq(0, 1),
    Seq(losAngeles))

  test("under the ladder a kernel of instants and of local times runs ten years on two tables, " +
      "and declines them where either leaves its own") {
    withTask(ZoneForm.LADDER) { batch =>
      val evaluator = new ZoneEvaluator(bothLines, provider = VarkaChronoZone.PROVIDER)
      val years = shuffled(spread(tenYears))
      val past = years.updated(7, Some(at("2100-07-01T00:00:00Z")))
      assertByTable(evaluator, batch(Seq(years, withNulls(years))))
      assertDeclined(evaluator, batch(Seq(past, years)))
      assertDeclined(evaluator, batch(Seq(years, past)))
      // The most changes of the two columns tell the form.
      assert(servedBy(evaluator, batch(Seq(spread(summer), spread(threeChanges)))) === 2)
      assert(evaluator.counts.emissionFailures.value === 0)
    }
  }

  test("under the ladder a kernel that reads one column as instants and as local times runs ten " +
      "years on two tables") {
    val oneColumn = compiled(
      Seq(new ToLocal(column(0), 0), new ToInstant(column(0), 0, Resolve.EARLIER)), Seq(0),
      Seq(losAngeles))
    withTask(ZoneForm.LADDER) { batch =>
      val evaluator = new ZoneEvaluator(oneColumn, provider = VarkaChronoZone.PROVIDER)
      assertByTable(evaluator, batch(Seq(shuffled(spread(tenYears)))))
      assert(evaluator.counts.emissionFailures.value === 0)
    }
  }

  test("under the ladder a zone with a table of instants alone declines ten years of local times " +
      "by name") {
    // Over the production data, since the reference fills no steps of a local time.
    val instantsAlone: VarkaZoneData.Provider = id =>
      new CountingZone(VarkaChronoZone.PROVIDER.of(id), new AtomicInteger()) {
        override def toInstantTable(args: Array[Long], first: Int): Boolean = false
      }
    withTask(ZoneForm.LADDER) { batch =>
      val years = shuffled(spread(tenYears))
      val both = new ZoneEvaluator(bothLines, provider = instantsAlone)
      assertDeclined(both, batch(Seq(years, years)))
      assert(servedBy(both, batch(Seq(spread(summer), spread(summer)))) === 0)
      assert(both.counts.emissionFailures.value === 0)
      assertByTable(new ZoneEvaluator(toLocal(losAngeles), provider = instantsAlone),
        batch(Seq(years)))
    }
  }

  test("under the ladder a zone with no table declines ten years and is served a year") {
    withTask(ZoneForm.LADDER) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica), provider = withoutTable)
      assertDeclined(evaluator, batch(Seq(spread(tenYears))))
      assert(servedBy(evaluator, batch(Seq(spread(spanning(2))))) === 1)
      assertDeclined(evaluator, batch(Seq(spread(tenYears))))
      assert(evaluator.counts.emissionFailures.value === 0)
    }
  }

  test("under the ladder a batch of local times runs the least form that covers its gaps and " +
      "overlaps, by each rule, the table after the steps") {
    // The clocks of Los Angeles skipped 02:00 to 03:00 on 14 March 2021, at 10:00 UTC, and
    // repeated 01:00 to 02:00 on 7 November, at 09:00 UTC. Read as instants, a batch across either
    // window spans no change and the one after it spans one, so a count on the wrong line shows.
    val byRung: Seq[((String, String), Int)] = Seq(
      ("2021-03-14T03:00:00Z", "2021-03-14T14:00:00Z") -> 0,
      ("2021-03-13T20:00:00Z", "2021-03-14T06:00:00Z") -> 1,
      ("2021-11-07T02:00:00Z", "2021-11-07T12:00:00Z") -> 0,
      ("2021-11-06T20:00:00Z", "2021-11-07T06:00:00Z") -> 1,
      ("2021-01-01T00:00:00Z", "2021-12-31T00:00:00Z") -> 1,
      ("2021-01-01T00:00:00Z", "2022-06-01T00:00:00Z") -> 2)
    val sixYears = (at("2015-01-01T00:00:00Z"), at("2021-01-01T00:00:00Z"))
    withTask(ZoneForm.LADDER) { batch =>
      for (node <- Seq(new ToInstant(column(0), 0, Resolve.EARLIER),
          new ToInstant(column(0), 0, Resolve.GAP_END),
          new ToInstantKept(column(0), column(1), 0))) {
        val ordinals = if (node.isInstanceOf[ToInstantKept]) Seq(0, 1) else Seq(0)
        val evaluator = new ZoneEvaluator(compiled(Seq(node), ordinals, Seq(losAngeles)),
          provider = VarkaChronoZone.PROVIDER)
        // The offset of summer and that of winter in turn, both of them in each hour.
        def columns(local: Rows): ColumnarBatch =
          batch(Seq(local, local.indices.map(i => Some((if (i % 2 == 0) -7 else -8) * hour))))
        for (((from, to), rung) <- byRung) {
          val local = spread((at(from), at(to)))
          assert(servedBy(evaluator, columns(local)) === rung, s"$node, $from")
          assert(servedBy(evaluator, columns(withNulls(local))) === rung, s"$node, $from")
        }
        // Twelve changes are the table's, and the year after them is one for steps again.
        assertByTable(evaluator, columns(shuffled(spread(sixYears))))
        val year = spread((at("2021-01-01T00:00:00Z"), at("2021-12-31T00:00:00Z")))
        assert(servedBy(evaluator, columns(year)) === 1, node)
        // Its own limit at the ends of a long, 36 hours, where instants have 18.
        val limit = Long.MinValue + 36 * hour
        assert(servedBy(evaluator, columns(Seq(Some(limit), None))) === 0)
        for (local <- Seq(limit - 1, Long.MinValue + 18 * hour, Long.MinValue)) {
          assertDeclined(evaluator, columns(Seq(Some(local), None)))
        }
      }
    }
  }

  test("a form first needed in the middle of a task is built then, and the earlier one serves") {
    withTask(ZoneForm.LADDER) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      var seen = lookups()
      def next(count: Int): (Int, Long) = {
        val rung = servedBy(evaluator, batch(Seq(spread(spanning(count)))))
        val added = lookups() - seen
        seen += added
        (rung, added)
      }
      // canRun builds ONE, the first batch of three changes STEPS_8, the first of two STEPS_2.
      assert(Seq(next(0), next(3), next(0), next(2)) === Seq((0, 1L), (2, 1L), (0, 0L), (1, 1L)))
    }
  }

  test("a forced form declines what it does not cover and takes no other") {
    for ((form, served, declined) <- Seq((ZoneForm.ONE, 0, 1), (ZoneForm.STEPS_2, 2, 3))) {
      withTask(form) { batch =>
        val evaluator = new ZoneEvaluator(toLocal(podgorica))
        val rung = VarkaZoneLadder.RUNGS.indexOf(form)
        assert(servedBy(evaluator, batch(Seq(spread(spanning(served))))) === rung)
        assertDeclined(evaluator, batch(Seq(spread(spanning(declined)))))
        assert(servedBy(evaluator, batch(Seq(spread(spanning(0))))) === rung)
      }
    }
  }

  test("two tasks of one projection choose apart") {
    withTask(ZoneForm.LADDER) { batch =>
      val one = new ZoneEvaluator(toLocal(podgorica))
      val other = new ZoneEvaluator(toLocal(podgorica))
      assert(servedBy(one, batch(Seq(spread(spanning(0))))) === 0)
      assert(servedBy(other, batch(Seq(spread(spanning(3))))) === 2)
      assert(servedBy(one, batch(Seq(spread(spanning(3))))) === 2)
      assert(servedBy(other, batch(Seq(spread(spanning(0))))) === 0)
    }
  }

  test("a session whose masks fall back at two lanes stops at two masked steps, and at eight " +
      "with no mask") {
    withTask(ZoneForm.LADDER) { batch =>
      val d = VarkaSessionEmit.DEFAULTS
      def evaluator(mask: Boolean): ZoneEvaluator = new ZoneEvaluator(toLocal(podgorica), session =
        new VarkaSessionEmit(d.useAVX, d.exactRefusalStatus, d.familiesOff, true,
          d.mathUlpContract, d.longBits, mask))
      val masked = evaluator(mask = true)
      assert(servedBy(masked, batch(Seq(spread(spanning(2))))) === 1)
      assertDeclined(masked, batch(Seq(spread(spanning(3)))))
      val noMask = evaluator(mask = false)
      assert(servedBy(noMask, batch(Seq(spread(spanning(2))))) === 1)
      assert(servedBy(noMask, batch(Seq(spread(spanning(8))))) === 2)
      assertDeclined(noMask, batch(Seq(spread(spanning(9)))))
    }
  }

  test("a kernel with no zone node is looked up once and counts under no form") {
    withTask(ZoneForm.LADDER) { batch =>
      val plain = compiled(Seq(new BitOp(BitOpKind.AND, column(0),
        new LiteralSlot(0, LaneType.LONG))), Seq(0), Nil, Seq(-1L))
      val evaluator = new ZoneEvaluator(plain)
      val before = lookups()
      for (count <- Seq(0, 9)) {
        assertServed(evaluator, batch(Seq(spread(spanning(count)))))
      }
      assert(lookups() === before + 1)
      assert(evaluator.counts.byForm.map(_.value).sum === 0)
    }
  }

  test("a form that fails to emit leaves the other forms and the row path serving") {
    withSQLConf(SQLConf.VARKA_REPRODUCTION_ENABLED.key -> "false") {
      SQLConf.withExistingConf(spark.sessionState.conf) {
        withTask(ZoneForm.LADDER) { batch =>
          def failingEmission[T](body: => T): T = {
            VarkaColumnarToRowExec.setFailEmissionForTesting(true)
            try body finally VarkaColumnarToRowExec.setFailEmissionForTesting(false)
          }
          val built = new ZoneEvaluator(toLocal(podgorica))
          assert(servedBy(built, batch(Seq(spread(spanning(3))))) === 2)
          // STEPS_2 fails to emit; STEPS_8, built before, serves its batches.
          assert(failingEmission(servedBy(built, batch(Seq(spread(spanning(1)))))) === 2)
          assert(servedBy(built, batch(Seq(spread(spanning(0))))) === 0)
          assert(servedBy(built, batch(Seq(spread(spanning(1))))) === 2)
          assert(built.counts.emissionFailures.value === 1)

          // With no form that covers the batch, the row engine answers it, and only it.
          val fresh = new ZoneEvaluator(toLocal(podgorica))
          assert(servedBy(fresh, batch(Seq(spread(spanning(0))))) === 0)
          val wide = batch(Seq(spread(spanning(3))))
          assert(failingEmission(fresh.serve(wide)) === ((false, Nil)))
          assert(servedBy(fresh, batch(Seq(spread(spanning(0))))) === 0)
          assert(fresh.serve(wide) === ((false, Nil)))
          assert(fresh.counts.emissionFailures.value === 1)
          assert(fresh.counts.batchArgs === 0)

          // The table's kernel fails: the row engine answers its batches, and they are no declines.
          if (hasTable) {
            val tableless = new ZoneEvaluator(toLocal(podgorica))
            assert(servedBy(tableless, batch(Seq(spread(spanning(0))))) === 0)
            val years = batch(Seq(spread(tenYears)))
            assert(failingEmission(tableless.serve(years)) === ((false, Nil)))
            assert(tableless.serve(years) === ((false, Nil)))
            assert(servedBy(tableless, batch(Seq(spread(spanning(0))))) === 0)
            assert(tableless.counts.emissionFailures.value === 1)
            assert(tableless.counts.batchArgs === 0)
          }
        }
      }
    }
  }

  test("a zone that is not served fails every form, counted and logged once a task") {
    withSQLConf(SQLConf.VARKA_REPRODUCTION_ENABLED.key -> "false") {
      SQLConf.withExistingConf(spark.sessionState.conf) {
        withTask(ZoneForm.LADDER) { batch =>
          val evaluator =
            new ZoneEvaluator(toLocal(podgorica), provider = VarkaZoneData.Provider.NONE)
          val input = batch(Seq(spread(summer)))
          val before = lookups()
          val appender = new LogAppender("no zone data")
          VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting(true)
          try {
            withLogAppender(appender, level = Some(Level.WARN)) {
              for (_ <- 1 to 2) {
                assert(evaluator.serve(input) === ((false, Nil)))
              }
            }
          } finally {
            VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting(false)
          }
          val thrown = appender.loggingEvents.flatMap(e => Option(e.getThrown)).map(_.getMessage)
          assert(thrown.count(_.contains(s"no zone data for $podgorica")) === 1, thrown)
          assert(evaluator.counts.emissionFailures.value === 1)
          assert(lookups() === before, "a class was looked up for a zone that is not served")
        }
      }
    }
  }

  test("while a form warms, a wider compiled form serves, and with none the batch waits") {
    assume(VarkaKernelWarmup.canWarm(), "this JVM warms no kernel")
    withTask(ZoneForm.LADDER) { batch =>
      // A shape no other test of this JVM warms.
      val plan = compiled(Seq(new BitOp(BitOpKind.OR, new ToLocal(column(0), 0),
        new LiteralSlot(0, LaneType.LONG))), Seq(0), Seq(podgorica), Seq(0L))
      def warmthOf(form: ZoneForm): VarkaKernelWarmth = VarkaShapeCache.getOrEmit(
        new VarkaShapeKey(plan.outputs, plan.inputOrdinals.size, plan.numLiterals,
          VarkaColumnarToRowExec.emitOptions(VarkaSessionEmit.DEFAULTS).withZoneForm(form), true),
        "VARKA-685").entry.warmth
      warmthOf(ZoneForm.STEPS_2).release()
      val cold = warmthOf(ZoneForm.ONE)
      assert(cold.tryClaim(), "the one-offset kernel was warmed before")
      try {
        val evaluator = new ZoneEvaluator(plan, warmup = true)
        assert(servedBy(evaluator, batch(Seq(spread(spanning(2))))) === 1)
        assert(servedBy(evaluator, batch(Seq(spread(spanning(0))))) === 1)
        val fresh = new ZoneEvaluator(plan, warmup = true)
        val input = batch(Seq(spread(spanning(0))))
        assert(fresh.serve(input) === ((false, Nil)))
        assert(fresh.counts.warmupBatches.value === 1)
      } finally {
        cold.release()
      }
    }
  }

  test("a table that is compiled does not stand in for a form of steps that warms") {
    assume(VarkaKernelWarmup.canWarm(), "this JVM warms no kernel")
    withTask(ZoneForm.LADDER) { batch =>
      // A shape no other test of this JVM warms.
      val plan = compiled(Seq(new BitOp(BitOpKind.XOR, new ToLocal(column(0), 0),
        new LiteralSlot(0, LaneType.LONG))), Seq(0), Seq(podgorica), Seq(0L))
      def warmthOf(form: ZoneForm): VarkaKernelWarmth = VarkaShapeCache.getOrEmit(
        new VarkaShapeKey(plan.outputs, plan.inputOrdinals.size, plan.numLiterals,
          VarkaColumnarToRowExec.emitOptions(VarkaSessionEmit.DEFAULTS).withZoneForm(form), true),
        "VARKA-686").entry.warmth
      warmthOf(ZoneForm.TABLE).release()
      val cold = warmthOf(ZoneForm.STEPS_2)
      assert(cold.tryClaim(), "the kernel of two steps was warmed before")
      try {
        val evaluator = new ZoneEvaluator(plan, warmup = true)
        assertByTable(evaluator, batch(Seq(spread(tenYears))))
        assert(evaluator.serve(batch(Seq(spread(spanning(2))))) === ((false, Nil)))
        assert(evaluator.counts.warmupBatches.value === 1)
      } finally {
        cold.release()
      }
    }
  }

  test("a failure of the range pass takes the row path, with the warm-up on or off") {
    val failures: Seq[() => Throwable] = Seq(
      () => new IllegalStateException("zone data"),
      () => new NoClassDefFoundError("zone data"))
    withSQLConf(SQLConf.VARKA_REPRODUCTION_ENABLED.key -> "false") {
      SQLConf.withExistingConf(spark.sessionState.conf) {
        for (failure <- failures; warmup <- Seq(false, true)) {
          withTask(ZoneForm.STEPS_2) { batch =>
            val broken: VarkaZoneData.Provider = id =>
              new CountingZone(VarkaJavaTimeZoneData.PROVIDER.of(id), new AtomicInteger()) {
                override def changes(least: Long, greatest: Long): Int = throw failure()
              }
            val evaluator =
              new ZoneEvaluator(toLocal(podgorica), provider = broken, warmup = warmup)
            val input = batch(Seq(spread(summer)))
            VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting(true)
            try {
              assert(evaluator.serve(input) === ((false, Nil)))
            } finally {
              VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting(false)
            }
            assert(evaluator.counts.rowPathFailures.value === 1)
            assert(evaluator.counts.batchArgs === 0)
          }
        }
      }
    }
  }

  test("a zone the provider does not serve fails the kernel's setup once, naming the zone") {
    withSQLConf(SQLConf.VARKA_REPRODUCTION_ENABLED.key -> "false") {
      SQLConf.withExistingConf(spark.sessionState.conf) {
        withTask(ZoneForm.STEPS_2) { batch =>
          val evaluator =
            new ZoneEvaluator(toLocal(podgorica), provider = VarkaZoneData.Provider.NONE)
          val input = batch(Seq(spread(summer)))
          val appender = new LogAppender("no zone data")
          VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting(true)
          try {
            withLogAppender(appender, level = Some(Level.WARN)) {
              for (_ <- 1 to 2) {
                assert(evaluator.serve(input) === ((false, Nil)))
              }
            }
          } finally {
            VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting(false)
          }
          val thrown = appender.loggingEvents.flatMap(e => Option(e.getThrown)).map(_.getMessage)
          assert(thrown.count(_.contains(s"no zone data for $podgorica")) === 1, thrown)
          assert(evaluator.counts.emissionFailures.value === 1)
          assert(evaluator.counts.batchArgs === 0)
        }
      }
    }
  }

  test("the warm-up runs on a copy of its batch's arguments") {
    assume(VarkaKernelWarmup.canWarm(), "this JVM warms no kernel")
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica))
      val runner = evaluator.runner
      val input = batch(Seq(spread(october)))
      evaluator.measured(input).fill(input, input.numRows())
      val filled = runner.longArgs.toSeq
      assert(filled === Seq(2 * hour, octoberChange, -hour, never, 0L))
      val seen = new ConcurrentLinkedQueue[Seq[Long]]()
      // Holds the warm-up's first call until the task has filled its arguments for another batch.
      // Without it the warm-up, which ends early for a kernel that allocates little, could be over
      // before that, and arguments shared with the task would go unnoticed.
      val refilled = new CountDownLatch(1)
      val recording = new VarkaFusedKernel {
        override def run(srcData: Array[Long], srcValidity: Array[Long], srcNullCount: Array[Int],
            dstData: Array[Long], dstValidity: Array[Long], scalarArgs: Array[Int],
            length: Int): Int = throw new UnsupportedOperationException("a kernel of longs")
        override def run(srcData: Array[Long], srcValidity: Array[Long], srcNullCount: Array[Int],
            dstData: Array[Long], dstValidity: Array[Long], scalarArgs: Array[Int],
            longArgs: Array[Long], length: Int): Int = {
          if (!refilled.await(60, TimeUnit.SECONDS)) {
            throw new IllegalStateException("the task filled no other batch")
          }
          if (seen.size() < 1000) seen.add(longArgs.toSeq)
          0
        }
      }
      val warmth = new VarkaKernelWarmth()
      assert(warmth.tryClaim())
      assert(VarkaKernelWarmup.start(warmth, runner.shapeHash, recording, true, runner.srcData,
        runner.srcValidity, runner.srcNullCount, Array(8), false, input.numRows(), Array(8),
        runner.scalarArgs, runner.longArgs))
      // The task goes on with a batch of other offsets while the warm-up runs.
      try {
        val next = batch(Seq(spread(winter)))
        evaluator.measured(next).fill(next, next.numRows())
        assert(runner.longArgs.toSeq !== filled)
      } finally {
        refilled.countDown()
      }
      assert(VarkaKernelWarmup.awaitIdle(120000))
      assert(!seen.isEmpty)
      assert(seen.asScala.forall(_ == filled), seen.asScala.toSet)
    }
  }

  test("a batch declined while it is copied for the warm-up leaves the warm-up to a later one") {
    assume(VarkaKernelWarmup.canWarm(), "this JVM warms no kernel")
    withTask(ZoneForm.STEPS_2) { batch =>
      val evaluator = new ZoneEvaluator(toLocal(podgorica), warmup = true)
      val warmth = evaluator.runner.warmth
      assume(warmth.state() == VarkaKernelWarmth.State.COLD, "the shape was warmed before")
      assertDeclined(evaluator, batch(Seq(spread(threeChanges))))
      assert(warmth.state() === VarkaKernelWarmth.State.COLD)
      val input = batch(Seq(spread(october)))
      assert(evaluator.serve(input) === ((false, Nil)))
      assert(evaluator.counts.warmupBatches.value === 1)
      assert(VarkaKernelWarmup.awaitIdle(120000))
      // The kernel warmed on October's arguments serves other batches with their own.
      assertServed(evaluator, batch(Seq(spread(winter))))
      assertServed(evaluator, batch(Seq(spread(summer))))
      assert(evaluator.counts.batchArgs === 1)
    }
  }

  test("a kernel failure's reproduction holds the failing batch's arguments, and replays") {
    withTempDir { dir =>
      val target = new File(dir, "repro")
      withSQLConf(SQLConf.VARKA_REPRODUCTION_ENABLED.key -> "true",
          SQLConf.VARKA_REPRODUCTION_DIRECTORY.key -> target.getPath) {
        SQLConf.withExistingConf(spark.sessionState.conf) {
          withTask(ZoneForm.STEPS_2) { batch =>
            val evaluator = new ZoneEvaluator(toLocal(podgorica))
            assertServed(evaluator, batch(Seq(spread(summer))))
            val input = batch(Seq(withNulls(spread(october))))
            VarkaReproduction.resetForTesting()
            VarkaColumnarToRowExec.setFailKernelForTesting(true)
            try {
              assert(evaluator.serve(input) === ((false, Nil)))
            } finally {
              VarkaColumnarToRowExec.setFailKernelForTesting(false)
            }
          }
        }
      }
      val files = target.listFiles().toSeq
      assert(files.size === 1, files)
      val file = VarkaReproduction.parse(Files.readString(files.head.toPath))
      assert(file.zones === JList.of(podgorica))
      assert(file.numLiterals === 0)
      assert(file.longLiterals.asScala.map(_.longValue).toSeq ===
        Seq(2 * hour, octoberChange, -hour, never, 0L))
      // The failure was injected and is no kernel's, so the replay runs the batch to its end.
      val replay = VarkaReplay.of(file)
      val report = replay.report().asScala.mkString("\n")
      assert(replay.notes.contains("the kernel returned"), report)
      assert(replay.sameClass === Optional.of(true), report)
    }
  }

  test("a reproduction of a kernel that reads a table holds the table, and replays") {
    withTempDir { dir =>
      val target = new File(dir, "repro")
      withSQLConf(SQLConf.VARKA_REPRODUCTION_ENABLED.key -> "true",
          SQLConf.VARKA_REPRODUCTION_DIRECTORY.key -> target.getPath) {
        SQLConf.withExistingConf(spark.sessionState.conf) {
          withTask(ZoneForm.TABLE) { batch =>
            val evaluator = new ZoneEvaluator(toLocal(losAngeles))
            VarkaReproduction.resetForTesting()
            VarkaColumnarToRowExec.setFailKernelForTesting(true)
            try {
              assert(evaluator.serve(batch(Seq(spread(tenYears)))) === ((false, Nil)))
            } finally {
              VarkaColumnarToRowExec.setFailKernelForTesting(false)
            }
          }
        }
      }
      val files = target.listFiles().toSeq
      assert(files.size === 1, files)
      assert(files.head.length() < 1024 * 1024)
      val file = VarkaReproduction.parse(Files.readString(files.head.toPath))
      val table = new Array[Long](VarkaZoneTable.LONGS)
      assert(new VarkaJavaTimeZoneData(losAngeles).toLocalTable(table, 0))
      assert(file.longLiterals.asScala.map(_.longValue).toSeq === table.toSeq)
      val replay = VarkaReplay.of(file)
      val report = replay.report().asScala.mkString("\n")
      assert(replay.notes.contains("the kernel returned"), report)
      assert(replay.sameClass === Optional.of(true), report)
    }
  }
}
