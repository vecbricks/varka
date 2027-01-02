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

import org.apache.arrow.memory.BufferAllocator
import org.apache.arrow.vector.{BaseFixedWidthVector, DateDayVector, IntervalYearVector, IntVector}

import org.apache.spark.{Partition, SparkArithmeticException, SparkIllegalStateException, TaskContext}
import org.apache.spark.rdd.RDD
import org.apache.spark.sql.{QueryTest, Row}
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{Alias, Ascending, Attribute, AttributeReference, Cast, DateAdd, DateDiff, DateSub, LeafExpression, Literal, NamedExpression, Remainder, SortOrder, UnsafeRow}
import org.apache.spark.sql.catalyst.expressions.codegen.{CodegenContext, ExprCode}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.catalyst.plans.physical.{HashPartitioning, Partitioning, UnknownPartitioning}
import org.apache.spark.sql.execution.metric.{SQLMetric, SQLMetrics}
import org.apache.spark.sql.execution.vectorized.OnHeapColumnVector
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.test.SharedSparkSession
import org.apache.spark.sql.types.{DateType, IntegerType, StringType}
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.{ArrowColumnVector, ColumnarBatch}

/**
 * Unit tests for [[VarkaColumnarToRowExec]] (VARKA-6): the SIMD kernel path over Arrow
 * `DateDayVector` batches, the per-row fallback for non-Arrow / ineligible inputs, and the
 * per-batch fallback on an injected kernel failure.
 *
 * The child plan serves batches built lazily inside the task from a serializable spec
 * (`ColumnarBatch` and Arrow vectors are not serializable), like a real columnar scan would.
 */
class VarkaColumnarToRowExecSuite extends QueryTest with SharedSparkSession with VarkaTestWatchdog {

  private val attrD = AttributeReference("d", DateType)()
  private val attrD2 = AttributeReference("d2", DateType)()
  private val intAttr = AttributeReference("i", IntegerType)()
  // `i % 7` with its operand sent through STRING, which no lane holds (the owner's decision of
  // 14 October 2026, `census.tsv`): a per-row int expression nothing fuses, as `%` over an int
  // does (VARKA-30). Its values are `i % 7`'s.
  private val residualInc = Remainder(Cast(Cast(intAttr, StringType), IntegerType), Literal(7))

  private def run(node: VarkaColumnarToRowExec): Array[Row] = {
    node.executeCollect().map(row => Row(row.toSeq(node.schema): _*))
  }

  private def values(rows: Array[Row]): Seq[Any] =
    rows.map(r => if (r.isNullAt(0)) null else r.getInt(0)).toSeq

  private def project(exprs: NamedExpression*): Seq[NamedExpression] = exprs

  test("date_add over an Arrow DateDayVector batch") {
    val dates: Seq[java.lang.Integer] = Seq(0, 1, -5, 20000)
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()), child)
    assert(run(node).map(_.getInt(0)) === dates.map(_ + 3))
    assert(node.metrics("numVarkaBatches").value === 1)
  }

  test("date_sub over an Arrow DateDayVector batch") {
    val dates: Seq[java.lang.Integer] = Seq(0, 1, -5, 20000)
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateSub(attrD, Literal(2)), "sub")()), child)
    assert(run(node).map(_.getInt(0)) === dates.map(_ - 2))
    assert(node.metrics("numVarkaBatches").value === 1)
  }

  test("date_diff over two Arrow DateDayVector batches") {
    val ends: Seq[java.lang.Integer] = Seq(10, 3, -5, 20000)
    val starts: Seq[java.lang.Integer] = Seq(1, 7, 0, -20000)
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(ends, starts))), Seq(attrD, attrD2))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateDiff(attrD, attrD2), "diff")()), child)
    assert(run(node).map(_.getInt(0)) === ends.indices.map(i => ends(i) - starts(i)))
    assert(node.metrics("numVarkaBatches").value === 1)
  }

  test("null patterns: mixed, all-null and null-free columns") {
    val mixed: Seq[java.lang.Integer] = Seq(0, null, -5, null, 10)
    val child = TestColumnarBatchPlan(
      Seq(
        BatchSpec("arrow", Seq(mixed)),
        BatchSpec("arrow", Seq(Seq[java.lang.Integer](null, null, null))),
        BatchSpec("arrow", Seq(Seq[java.lang.Integer](5, 6, 7, 8)))),
      Seq(attrD))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateAdd(attrD, Literal(1)), "add")()), child)
    val expected: Seq[Any] = Seq(1, null, -4, null, 11) ++ Seq(null, null, null) ++
      Seq(6, 7, 8, 9)
    assert(values(run(node)) === expected)
    assert(node.metrics("numVarkaBatches").value === 3)
  }

  test("empty batch takes the fallback path") {
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(Seq[java.lang.Integer]()))), Seq(attrD))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()), child)
    assert(run(node).isEmpty)
    assert(node.metrics("numVarkaBatches").value === 0)
  }

  test("a day moved to the end of INT is answered, and one moved past it raises, as in the " +
      "scalar date expressions") {
    def moved(dates: java.lang.Integer*): VarkaColumnarToRowExec = VarkaColumnarToRowExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()),
      TestColumnarBatchPlan(Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD)))
    assert(run(moved(Int.MaxValue - 3, Int.MinValue, 0)).map(_.getInt(0)) ===
      Seq(Int.MaxValue, Int.MinValue + 3, 3))
    val raised = intercept[SparkArithmeticException](run(moved(Int.MaxValue - 1, 0)))
    assert(raised.getCondition === "DATETIME_OVERFLOW")
    assert(raised.getMessage.contains("add 3 days to DATE '+5881580-07-10'"), raised.getMessage)
  }

  test("non-Arrow batch falls back to the per-row projection") {
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("onheap", Seq(Seq[java.lang.Integer](0, 10, 20, 30)))), Seq(attrD))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()), child)
    assert(run(node).map(_.getInt(0)) === Seq(3, 13, 23, 33))
    assert(node.metrics("numVarkaBatches").value === 0)
  }

  test("ineligible projection is never rewritten and falls back") {
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("onheap", Seq(Seq[java.lang.Integer](100, 101, 102)))), Seq(intAttr))
    // `residualInc` reads its operand through STRING, which no lane holds, so no entry fuses
    // and every batch goes through the per-row projection.
    val node = VarkaColumnarToRowExec(
      project(Alias(residualInc, "add")()), child)
    assert(run(node).map(_.getInt(0)) === Seq(2, 3, 4))
    assert(node.metrics("numVarkaBatches").value === 0)
  }

  test("a mixed projection is kernel-served: fused, forwarded and residual columns") {
    val dates: Seq[java.lang.Integer] = Seq(0, null, -5, 20000)
    val ints: Seq[java.lang.Integer] = Seq(10, 11, null, 13)
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(dates, ints))), Seq(attrD, intAttr))
    val node = VarkaColumnarToRowExec(
      project(
        Alias(DateAdd(attrD, Literal(3)), "a")(),
        intAttr,
        Alias(residualInc, "inc")()),
      child)
    val rows = run(node)
    val cell = (r: Row, c: Int) => if (r.isNullAt(c)) null else Int.box(r.getInt(c))
    assert(rows.map(cell(_, 0)).toSeq === dates.map(d => if (d == null) null else Int.box(d + 3)))
    assert(rows.map(cell(_, 1)).toSeq === ints)
    assert(rows.map(cell(_, 2)).toSeq === ints.map(i => if (i == null) null else Int.box(i % 7)))
    assert(node.metrics("numVarkaBatches").value === 1)
  }

  test("an injected kernel failure on a mixed projection falls back whole-batch") {
    val dates: Seq[java.lang.Integer] = Seq(0, 1, -5)
    val ints: Seq[java.lang.Integer] = Seq(10, null, 12)
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(dates, ints))), Seq(attrD, intAttr))
    val node = VarkaColumnarToRowExec(
      project(
        Alias(DateAdd(attrD, Literal(3)), "a")(),
        intAttr,
        Alias(residualInc, "inc")()),
      child)
    VarkaColumnarToRowExec.setFailKernelForTesting(true)
    try {
      val rows = run(node)
      assert(rows.map(_.getInt(0)).toSeq === dates.map(_ + 3))
      assert(rows.map(r => if (r.isNullAt(2)) null else Int.box(r.getInt(2))).toSeq ===
        ints.map(i => if (i == null) null else Int.box(i % 7)))
      assert(node.metrics("numVarkaBatches").value === 0)
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
    }
  }

  test("a vector holding rows beyond the batch falls back instead of trusting its null count") {
    // The vector holds 20 rows - ten dates, then ten nulls - but the batch says ten. The whole
    // vector's null count is therefore 10, which equals the batch's row count, so handing that
    // count to the kernels would trip their all-null shortcut and emit ten nulls for ten rows
    // that are not null.
    val dates: Seq[java.lang.Integer] =
      (0 until 10).map(java.lang.Integer.valueOf) ++ Seq.fill[java.lang.Integer](10)(null)
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(dates), numRows = Some(10))), Seq(attrD))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()), child)
    assert(values(run(node)) === (0 until 10).map(_ + 3))
    assert(node.metrics("numVarkaBatches").value === 0)
  }

  test("rows are emitted uncopied, like the standard columnar-to-row path") {
    // Two batches: the Arrow one takes the kernel path, the on-heap one the per-row fallback.
    // Both must hand back the projection's own row, rewritten per row, the way
    // `ColumnarToRowEvaluatorFactory` does.
    val specs = Seq(
      BatchSpec("arrow", Seq((0 until 8).map(Int.box))),
      BatchSpec("onheap", Seq((8 until 16).map(Int.box))))
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      val inputs = specs.map(VarkaColumnarToRowExecSuite.buildBatch(_, Seq(attrD), allocator))
      val varkaBatches = SQLMetrics.createMetric(sparkContext, "varkaBatches")
      val factory = new VarkaColumnarToRowEvaluatorFactory(
        project(Alias(DateAdd(attrD, Literal(3)), "add")()),
        Seq(attrD),
        offHeapColumnVectorEnabled = false,
        classDumpDirectory = None,
        SQLMetrics.createMetric(sparkContext, "rows"),
        SQLMetrics.createMetric(sparkContext, "batches"),
        VarkaExecMetrics.builder().varkaBatches(varkaBatches).build())
      val rows = factory.createEvaluator().eval(0, inputs.iterator)

      val kernelRow = rows.next()
      assert(kernelRow.getInt(0) === 3)
      assert((rows.next() eq kernelRow), "the kernel path copied the row")
      assert(kernelRow.getInt(0) === 4, "the shared row was not rewritten in place")
      assert((2 until 8).map(_ => rows.next().getInt(0)) === (2 until 8).map(_ + 3))

      val fallbackRow = rows.next()
      assert(fallbackRow.getInt(0) === 11)
      assert((rows.next() eq fallbackRow), "the fallback path copied the row")
      assert(fallbackRow.getInt(0) === 12)
      assert(varkaBatches.value === 1, "the Arrow batch did not take the kernel path")
      // Pulling a fallback row drained the kernel iterator, so its result batch is closed by
      // now. The row it handed back holds its own bytes rather than a view of that batch, and
      // still reads back the last kernel row - which is what makes emitting it uncopied safe
      // and not merely cheaper.
      assert(kernelRow.getInt(0) === 10)

      inputs.foreach(_.close())
      context.markTaskCompleted(None)
    } finally {
      TaskContext.unset()
      allocator.close()
    }
  }

  test("an injected kernel failure falls back per batch without crashing") {
    val dates: Seq[java.lang.Integer] = Seq(0, 1, -5, 20000)
    val child = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()), child)
    VarkaColumnarToRowExec.setFailKernelForTesting(true)
    try {
      // The kernel path is attempted but fails, so the batch counts no successful kernel run;
      // the rows are still produced by the fallback and the result is identical.
      assert(run(node).map(_.getInt(0)) === dates.map(_ + 3))
      assert(node.metrics("numVarkaBatches").value === 0)
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
    }
  }

  test("the fallback projection is compiled lazily, only when a batch falls back") {
    // An expression whose codegen throws stands in for "Janino was invoked": under CODEGEN_ONLY
    // there is no interpreted safety net, so building the fallback projection fails loudly.
    // Constructing the evaluator must succeed anyway - a task the kernels serve end to end
    // never pays that compile (VARKA-15) - and the failure must surface exactly when a batch
    // takes the fallback path.
    withSQLConf(SQLConf.CODEGEN_FACTORY_MODE.key -> "CODEGEN_ONLY") {
      val factory = new VarkaColumnarToRowEvaluatorFactory(
        project(Alias(ExplodingCodegenExpression(), "boom")()), Seq(intAttr),
        offHeapColumnVectorEnabled = false,
        classDumpDirectory = None,
        SQLMetrics.createMetric(sparkContext, "rows"),
        SQLMetrics.createMetric(sparkContext, "batches"),
        VarkaExecMetrics.NONE)
      // The constructor compiles the fallback lazily (VARKA-15); eagerly it would throw here.
      val evaluator = factory.createEvaluator()
      val column = new OnHeapColumnVector(1, IntegerType)
      column.putInt(0, 7)
      val batch = new ColumnarBatch(Array(column), 1)
      val e = intercept[Throwable] {
        // An int batch is not kernel-servable, so consuming it forces the fallback projection.
        evaluator.eval(0, Iterator(batch)).toArray
      }
      assert(causeChain(e).exists(_.getMessage.contains("exploding-codegen")),
        s"expected the codegen failure to surface on the fallback path, got: $e")
    }
  }

  private def causeChain(t: Throwable): Seq[Throwable] =
    Iterator.iterate(t)(_.getCause).takeWhile(_ != null).take(10).toSeq

  test("each kernel result batch is released as soon as its rows are consumed") {
    val numBatches = 16
    val rowsPerBatch = 512
    val specs = (0 until numBatches).map { b =>
      BatchSpec("arrow", Seq((0 until rowsPerBatch).map(i => Int.box(b * rowsPerBatch + i))))
    }
    val initial = ArrowUtils.rootAllocator.getAllocatedMemory
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      val inputs = specs.map(VarkaColumnarToRowExecSuite.buildBatch(_, Seq(attrD), allocator))
      // Everything allocated from here on is the kernel path's own output.
      val baseline = ArrowUtils.rootAllocator.getAllocatedMemory
      val factory = new VarkaColumnarToRowEvaluatorFactory(
        project(Alias(DateAdd(attrD, Literal(3)), "add")()),
        Seq(attrD),
        offHeapColumnVectorEnabled = false,
        classDumpDirectory = None,
        SQLMetrics.createMetric(sparkContext, "rows"),
        SQLMetrics.createMetric(sparkContext, "batches"),
        VarkaExecMetrics.NONE)
      val rows = factory.createEvaluator().eval(0, inputs.iterator)

      var count = 0
      var peak = 0L
      rows.foreach { row =>
        assert(row.getInt(0) === count + 3)
        count += 1
        peak = math.max(peak, ArrowUtils.rootAllocator.getAllocatedMemory - baseline)
      }
      assert(count === numBatches * rowsPerBatch)
      // The iterator is drained, so every result batch has been closed - without waiting for the
      // task to complete. A per-batch task-completion listener would leave all of them open.
      assert(ArrowUtils.rootAllocator.getAllocatedMemory === baseline,
        "the kernel result batches were not released when their rows ran out")
      // Only one result batch is live at a time; allow generous slack for Arrow's power-of-two
      // buffer rounding, but stay far below the numBatches-times figure the leak would reach.
      val oneBatch = 4L * rowsPerBatch
      assert(peak < 4 * oneBatch,
        s"peak Varka off-heap use was $peak bytes for a ${oneBatch}-byte batch")

      inputs.foreach(_.close())
      context.markTaskCompleted(None)
      assert(ArrowUtils.rootAllocator.getAllocatedMemory === initial,
        "the task-completion listener did not release the Varka child allocator")
    } finally {
      TaskContext.unset()
      allocator.close()
    }
  }

  test("an unfinished kernel iterator is released when the task completes") {
    // A batch is released once its last row is written, and rows are written a block at a time, so
    // a batch that is left open holds more rows than the 2048 that fill a block at 16 bytes each.
    val specs = Seq(
      BatchSpec("arrow", Seq((0 until 5000).map(Int.box))),
      BatchSpec("arrow", Seq((5000 until 10000).map(Int.box))))
    val initial = ArrowUtils.rootAllocator.getAllocatedMemory
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      val inputs = specs.map(VarkaColumnarToRowExecSuite.buildBatch(_, Seq(attrD), allocator))
      val baseline = ArrowUtils.rootAllocator.getAllocatedMemory
      val factory = new VarkaColumnarToRowEvaluatorFactory(
        project(Alias(DateAdd(attrD, Literal(3)), "add")()),
        Seq(attrD),
        offHeapColumnVectorEnabled = false,
        classDumpDirectory = None,
        SQLMetrics.createMetric(sparkContext, "rows"),
        SQLMetrics.createMetric(sparkContext, "batches"),
        VarkaExecMetrics.NONE)
      // Stop after the first row, like a LIMIT would: the batch stays open.
      val rows = factory.createEvaluator().eval(0, inputs.iterator)
      assert(rows.next().getInt(0) === 3)
      assert(ArrowUtils.rootAllocator.getAllocatedMemory > baseline)

      inputs.foreach(_.close())
      context.markTaskCompleted(None)
      assert(ArrowUtils.rootAllocator.getAllocatedMemory === initial,
        "the task-completion listener did not release the open Varka batch")
    } finally {
      TaskContext.unset()
      allocator.close()
    }
  }

  /**
   * Runs `body` over the rows of `exprs` for batches of consecutive days, each of a [[BatchSpec]]'s
   * `kind`, then completes the task. Its second argument reads the memory the kernels hold.
   */
  private def withRows(
      sizes: Seq[Int],
      kind: Int => String = _ => "arrow",
      exprs: Seq[NamedExpression] = project(Alias(DateAdd(attrD, Literal(3)), "add")()),
      blockBytes: Int = VarkaBlockRowWriter.BLOCK_BYTES,
      freedByTask: Boolean = false)(
      body: (Iterator[InternalRow], () => Long) => Unit): Unit = {
    val starts = sizes.scanLeft(0)(_ + _)
    val specs = sizes.zipWithIndex.map { case (n, i) =>
      BatchSpec(kind(i), Seq((starts(i) until starts(i) + n).map(Int.box)))
    }
    withRowsOf(specs, Seq(attrD), exprs, blockBytes, freedByTask = freedByTask)(body)
  }

  /**
   * [[withRows]] for batches of the columns `input`, counting the kernels' in `varkaBatches`.
   * `freedByTask` frees them as a scan does, when the task ends, rather than after `body`.
   */
  private def withRowsOf(
      specs: Seq[BatchSpec],
      input: Seq[Attribute],
      exprs: Seq[NamedExpression],
      blockBytes: Int,
      varkaBatches: SQLMetric = SQLMetrics.createMetric(sparkContext, "varkaBatches"),
      freedByTask: Boolean = false)(
      body: (Iterator[InternalRow], () => Long) => Unit): Unit = {
    val initial = ArrowUtils.rootAllocator.getAllocatedMemory
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      val inputs = specs.map(VarkaColumnarToRowExecSuite.buildBatch(_, input, allocator))
      if (freedByTask) {
        context.addTaskCompletionListener[Unit](_ => inputs.foreach(_.close()))
      }
      val baseline = ArrowUtils.rootAllocator.getAllocatedMemory
      val factory = new VarkaColumnarToRowEvaluatorFactory(
        exprs,
        input,
        offHeapColumnVectorEnabled = false,
        classDumpDirectory = None,
        SQLMetrics.createMetric(sparkContext, "rows"),
        SQLMetrics.createMetric(sparkContext, "batches"),
        VarkaExecMetrics.builder().varkaBatches(varkaBatches).build(),
        blockBytes = blockBytes)
      try {
        body(factory.createEvaluator().eval(0, inputs.iterator),
          () => ArrowUtils.rootAllocator.getAllocatedMemory - baseline)
      } finally {
        inputs.foreach(_.close())
        context.markTaskCompleted(None)
      }
      assert(ArrowUtils.rootAllocator.getAllocatedMemory === initial,
        "the task-completion listener left Varka memory allocated")
    } finally {
      TaskContext.unset()
      allocator.close()
    }
  }

  // The ways a kernel batch's rows are made: a block at a time, with and without a plain column,
  // and where there is no block writer by the copy projection and by the merge.
  private val added = Alias(DateAdd(attrD, Literal(3)), "add")()
  private val plain = Alias(attrD, "plain")()
  private val rowForms = for {
    exprs <- Seq(project(added), project(added, plain))
    blockBytes <- Seq(VarkaBlockRowWriter.BLOCK_BYTES, 0)
  } yield (exprs, blockBytes)

  test("hasNext leaves the last row of a block, and of a batch, as it was") {
    // Batches under a block, of exactly one, one row over, and of several, with an empty one and
    // one on the fallback path between them.
    val sizes = Seq(5, 2048, 0, 2049, 7, 5000)
    val kind = (i: Int) => if (i == 4) "onheap" else "arrow"
    for ((exprs, blockBytes) <- rowForms) {
      withRows(sizes, kind, exprs, blockBytes) { (rows, kernelMemory) =>
        var expected = 3
        while (rows.hasNext) {
          val row = rows.next()
          assert(row.getInt(0) === expected)
          rows.hasNext
          assert(row.getInt(0) === expected, "hasNext wrote over the row in the consumer's hands")
          assert(exprs.size == 1 || row.getInt(1) === expected - 3)
          expected += 1
        }
        assert(expected === sizes.sum + 3)
        assert(kernelMemory() === 0L, "a batch whose rows are all read is still open")
        intercept[NoSuchElementException](rows.next())
      }
    }
  }

  test("read on after its task, a kernel batch fails and a new batch takes the row path") {
    // A block of 2048 rows either way: 16 bytes a row, and 24 with the plain column. One batch is
    // freed with the task, as a scan's is; of two, the second is still read after it.
    for {
      sizes <- Seq(Seq(5000), Seq(2048, 3000))
      (exprs, blockBytes) <- Seq(
        (project(added), 16 * 2048), (project(added, plain), 24 * 2048))
    } {
      val freedByTask = sizes.size == 1
      withRows(sizes, _ => "arrow", exprs, blockBytes, freedByTask) { (rows, kernelMemory) =>
        assert(rows.next().getInt(0) === 3)
        TaskContext.get().markTaskCompleted(None)
        (1 until 2048).foreach(i => assert(rows.next().getInt(0) === i + 3))
        if (sizes.size == 1) {
          intercept[SparkIllegalStateException](rows.next())
        } else {
          assert(rows.next().getInt(0) === 2048 + 3)
          assert(kernelMemory() === 0L, "a kernel ran after the task")
          (2049 until 5048).foreach(i => assert(rows.next().getInt(0) === i + 3))
          assert(!rows.hasNext)
        }
      }
    }
  }

  test("next without hasNext gives every row, and a batch is closed once its last is written") {
    withRows(Seq(2048, 3000)) { (rows, kernelMemory) =>
      assert(rows.next().getInt(0) === 3)
      assert(kernelMemory() === 0L, "the first block holds the whole first batch")
      (1 until 2048).foreach(i => assert(rows.next().getInt(0) === i + 3))
      assert(rows.next().getInt(0) === 2048 + 3)
      assert(kernelMemory() > 0L, "the second batch has rows that are not written yet")
      (2049 until 5048).foreach(i => assert(rows.next().getInt(0) === i + 3))
      assert(kernelMemory() === 0L)
      assert(!rows.hasNext)
    }
  }

  test("a kernel that fails in the second batch: its rows come from the fallback, none is lost") {
    withRows(Seq(3000, 3000, 3000)) { (rows, kernelMemory) =>
      (0 until 3000).foreach(i => assert(rows.next().getInt(0) === i + 3))
      VarkaColumnarToRowExec.setFailKernelForTesting(true)
      try {
        (3000 until 6000).foreach(i => assert(rows.next().getInt(0) === i + 3))
        assert(kernelMemory() === 0L, "the failed batch is still open")
      } finally {
        VarkaColumnarToRowExec.setFailKernelForTesting(false)
      }
      (6000 until 9000).foreach(i => assert(rows.next().getInt(0) === i + 3))
      assert(!rows.hasNext && kernelMemory() === 0L)
    }
  }

  test("plain columns beside computed ones are written a block at a time, as the merge does") {
    val dates = (0 until 3000).map(i => if (i % 7 == 0) null else Int.box(i))
    val ints = (0 until 3000).map(i => if (i % 5 == 0) null else Int.box(-i))
    val exprs = project(Alias(intAttr, "v1")(), added, plain, Alias(intAttr, "v4")())
    // The rows' bytes, and whether the first batch was closed with its first row handed out: its
    // 100 rows are written by then a block at a time, and the merge has most of them to read.
    def read(blockBytes: Int): (Seq[Seq[Byte]], Boolean) = {
      val varkaBatches = SQLMetrics.createMetric(sparkContext, "varkaBatches")
      val out = Seq.newBuilder[Seq[Byte]]
      var closed = false
      val specs = Seq((0, 100), (100, 3000)).map { case (from, until) =>
        BatchSpec("arrow", Seq(dates.slice(from, until), ints.slice(from, until)))
      }
      withRowsOf(specs, Seq(attrD, intAttr), exprs, blockBytes, varkaBatches) {
        (rows, kernelMemory) =>
          out += rows.next().asInstanceOf[UnsafeRow].getBytes.toSeq
          closed = kernelMemory() == 0L
          rows.foreach(row => out += row.asInstanceOf[UnsafeRow].getBytes.toSeq)
      }
      assert(varkaBatches.value === 2)
      (out.result(), closed)
    }
    val (merged, mergeClosed) = read(0)
    val (written, writerClosed) = read(VarkaBlockRowWriter.BLOCK_BYTES)
    assert(merged.size === 3000)
    assert(written === merged)
    assert(writerClosed && !mergeClosed)
  }

  test("a plain column off Arrow sends its batch to the merge, and the next one to the writer") {
    val days = (0 until 100).map(Int.box)
    val ints = days.map(i => if (i % 3 == 0) null else Int.box(i * 2))
    val varkaBatches = SQLMetrics.createMetric(sparkContext, "varkaBatches")
    val specs = Seq("onheap", "arrow").map { kind =>
      BatchSpec("arrow", Seq(days, ints), kinds = Seq("arrow", kind))
    }
    withRowsOf(specs, Seq(attrD, intAttr), project(added, Alias(intAttr, "v2")()),
        VarkaBlockRowWriter.BLOCK_BYTES, varkaBatches) { (rows, kernelMemory) =>
      for (batch <- 0 until 2; i <- 0 until 100) {
        val row = rows.next()
        assert(row.getInt(0) === i + 3)
        assert((if (row.isNullAt(1)) null else Int.box(row.getInt(1))) === ints(i))
        if (i == 0) {
          assert((kernelMemory() > 0L) === (batch == 0), s"batch $batch took the other way")
        }
      }
      assert(!rows.hasNext && kernelMemory() === 0L)
    }
    assert(varkaBatches.value === 2, "the plain column sent its batch to the fallback")
  }

  test("output partitioning and ordering are projected through the aliases") {
    val add = Alias(DateAdd(attrD, Literal(3)), "add")()
    // The child is partitioned and ordered by the very expression the projection aliases, so
    // both properties survive - restated in terms of the output attribute.
    val child = TestColumnarBatchPlan(
      Nil,
      Seq(attrD),
      HashPartitioning(Seq(DateAdd(attrD, Literal(3))), 5),
      Seq(SortOrder(DateAdd(attrD, Literal(3)), Ascending)))
    val node = VarkaColumnarToRowExec(project(add), child)

    assert(node.outputPartitioning === HashPartitioning(Seq(add.toAttribute), 5))
    assert(node.outputOrdering === Seq(SortOrder(add.toAttribute, Ascending)))
  }

  test("output partitioning and ordering drop attributes the projection does not output") {
    // `d` does not survive the projection, so neither property can be advertised: passing the
    // child's through verbatim would describe this node's output by a column it does not have.
    val child = TestColumnarBatchPlan(
      Nil,
      Seq(attrD),
      HashPartitioning(Seq(attrD), 5),
      Seq(SortOrder(attrD, Ascending)))
    val node = VarkaColumnarToRowExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()), child)

    assert(node.outputPartitioning === UnknownPartitioning(5))
    assert(node.outputOrdering === Nil)
  }

  test("VarkaColumnarRule rewrites eligible projections when enabled, mixed ones included") {
    val child = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr))
    val eligible = ProjectExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()),
      ColumnarToRowExec(child))
    // One fused entry beside a forward and a residual: eligible (VARKA-12).
    val mixed = ProjectExec(
      project(
        Alias(DateAdd(attrD, Literal(3)), "add")(),
        intAttr,
        Alias(residualInc, "inc")()),
      ColumnarToRowExec(child))
    // Nothing fuses: an all-residual projection gains nothing and stays on Janino.
    val ineligible = ProjectExec(
      project(Alias(residualInc, "inc")()),
      ColumnarToRowExec(child))

    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      assert(VarkaColumnarRule.postColumnarTransitions(eligible)
        .isInstanceOf[VarkaColumnarToRowExec])
      assert(VarkaColumnarRule.postColumnarTransitions(mixed)
        .isInstanceOf[VarkaColumnarToRowExec])
      assert(VarkaColumnarRule.postColumnarTransitions(ineligible).isInstanceOf[ProjectExec])
    }
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "false") {
      assert(VarkaColumnarRule.postColumnarTransitions(eligible).isInstanceOf[ProjectExec])
      assert(VarkaColumnarRule.postColumnarTransitions(mixed).isInstanceOf[ProjectExec])
    }
  }

  test("the pre-transition stage rewrites an eligible projection to the columnar-out node") {
    val child = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr))
    val eligible = ProjectExec(project(Alias(DateAdd(attrD, Literal(3)), "add")()), child)
    val mixed = ProjectExec(
      project(
        Alias(DateAdd(attrD, Literal(3)), "add")(),
        intAttr,
        Alias(residualInc, "inc")()),
      child)
    val ineligible = ProjectExec(project(Alias(residualInc, "inc")()), child)
    // A child that only produces rows has nothing for the kernels to read.
    val rowChild = ProjectExec(
      project(Alias(DateAdd(attrD, Literal(3)), "add")()), ColumnarToRowExec(child))

    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      assert(VarkaColumnarRule.preColumnarTransitions(eligible).isInstanceOf[VarkaProjectExec])
      assert(VarkaColumnarRule.preColumnarTransitions(mixed).isInstanceOf[VarkaProjectExec])
      assert(VarkaColumnarRule.preColumnarTransitions(ineligible).isInstanceOf[ProjectExec])
      assert(VarkaColumnarRule.preColumnarTransitions(rowChild).isInstanceOf[ProjectExec])
    }
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "false") {
      assert(VarkaColumnarRule.preColumnarTransitions(eligible).isInstanceOf[ProjectExec])
    }
  }

  test("a to-row transition over the columnar-out node is fused back into one node") {
    val child = TestColumnarBatchPlan(Nil, Seq(attrD))
    val projectList = project(Alias(DateAdd(attrD, Literal(3)), "add")())
    val transition = ColumnarToRowExec(VarkaProjectExec(projectList, child))

    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      val fused = VarkaColumnarRule.postColumnarTransitions(transition)
      assert(fused === VarkaColumnarToRowExec(projectList, child))
    }
    // With the config off the plan is left alone, transition and all: the pre stage cannot have
    // produced this shape, but a config flipped between the two stages must not corrupt it.
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "false") {
      assert(VarkaColumnarRule.postColumnarTransitions(transition) === transition)
    }
  }
}

/**
 * A serializable description of one batch: its kind and the per-column integer values.
 *
 * `numRows` defaults to the number of values, which is the shape every real Arrow producer
 * builds; set it lower to describe a batch whose vectors hold rows beyond the batch's own.
 * `kinds` gives each column its own kind in place of `kind`.
 */
private[sql] case class BatchSpec(
    kind: String,
    columns: Seq[Seq[java.lang.Integer]],
    numRows: Option[Int] = None,
    kinds: Seq[String] = Nil)

/**
 * A columnar-only child plan that builds batches from [[BatchSpec]]s inside the task, like a
 * real columnar scan would (`ColumnarBatch` and Arrow vectors are not serializable).
 */
private[sql] case class TestColumnarBatchPlan(
    specs: Seq[BatchSpec],
    output: Seq[Attribute],
    override val outputPartitioning: Partitioning = UnknownPartitioning(0),
    override val outputOrdering: Seq[SortOrder] = Nil,
    declaredVectorTypes: Option[Seq[String]] = None)
    extends SparkPlan {
  override def supportsColumnar: Boolean = true
  override def vectorTypes: Option[Seq[String]] = declaredVectorTypes
  override def children: Seq[SparkPlan] = Seq.empty
  override protected def withNewChildrenInternal(
      newChildren: IndexedSeq[SparkPlan]): SparkPlan = this
  override protected def doExecuteColumnar(): RDD[ColumnarBatch] = {
    new RDD[ColumnarBatch](sparkContext, Nil) {
      override protected def getPartitions: Array[Partition] =
        specs.indices.map(i => new Partition { override def index: Int = i }).toArray
      override def compute(split: Partition, context: TaskContext): Iterator[ColumnarBatch] = {
        val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
        val batch = VarkaColumnarToRowExecSuite.buildBatch(specs(split.index), output, allocator)
        context.addTaskCompletionListener[Unit] { _ =>
          batch.close()
          allocator.close()
        }
        Iterator.single(batch)
      }
    }
  }
  override protected def doExecute(): RDD[InternalRow] =
    throw new UnsupportedOperationException("TestColumnarBatchPlan is columnar-only")
}

object VarkaColumnarToRowExecSuite {

  /** Builds one batch from a spec, allocating Arrow vectors with the given allocator. */
  private[sql] def buildBatch(
      spec: BatchSpec,
      output: Seq[Attribute],
      allocator: BufferAllocator): ColumnarBatch = {
    val columns = output.indices.map { c =>
      val values = spec.columns(c)
      spec.kinds.lift(c).getOrElse(spec.kind) match {
        case "arrow" =>
          // A `DateDayVector` for date columns, an `IntVector` for int columns (VARKA-12's
          // forwarded and residual entries put non-date columns into these batches).
          val vector = ArrowUtils.toArrowField(output(c).name, output(c).dataType,
            nullable = true, null).createVector(allocator).asInstanceOf[BaseFixedWidthVector]
          vector.allocateNew(values.length)
          values.zipWithIndex.foreach { case (v, i) =>
            (vector, v) match {
              case (_, null) => vector.setNull(i)
              case (ddv: DateDayVector, days) => ddv.setSafe(i, days)
              case (iv: IntVector, value) => iv.setSafe(i, value)
              // VARKA-67: a year-month interval column, whose value is the month count. The
              // field comes from `toArrowField` like the others, so the unit is already on it.
              case (yv: IntervalYearVector, months) => yv.setSafe(i, months)
            }
          }
          vector.setValueCount(values.length)
          new ArrowColumnVector(vector)
        case "onheap" =>
          val column = new OnHeapColumnVector(values.length, output(c).dataType)
          values.zipWithIndex.foreach { case (v, i) =>
            if (v == null) column.putNull(i) else column.putInt(i, v)
          }
          column
      }
    }
    val batch = new ColumnarBatch(columns.toArray)
    batch.setNumRows(spec.numRows.getOrElse(spec.columns.head.length))
    batch
  }
}

/**
 * An expression whose codegen throws, standing in for "Janino was invoked" in the laziness
 * tests here and in [[VarkaProjectExecSuite]]: under `CODEGEN_ONLY` a projection over it
 * cannot be built at all, so the exact moment the fallback projection is constructed is
 * observable. `eval` throws too, so an interpreted path cannot silently pass either.
 */
private[sql] case class ExplodingCodegenExpression() extends LeafExpression {
  override def nullable: Boolean = false
  override def dataType: org.apache.spark.sql.types.DataType = IntegerType
  override def eval(input: InternalRow): Any =
    throw new IllegalStateException("exploding-codegen: eval")
  override protected def doGenCode(ctx: CodegenContext, ev: ExprCode): ExprCode =
    throw new IllegalStateException("exploding-codegen")
}
