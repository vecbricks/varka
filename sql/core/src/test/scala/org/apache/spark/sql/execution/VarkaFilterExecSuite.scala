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

import scala.jdk.CollectionConverters._

import org.apache.arrow.vector.{BaseFixedWidthVector, BitVectorHelper, FixedSizeBinaryVector}
import org.apache.arrow.vector.types.pojo.{ArrowType, Field, FieldType}

import org.apache.spark.TaskContext
import org.apache.spark.sql.QueryTest
import org.apache.spark.sql.catalyst.expressions.{Add, Alias, And, Attribute, AttributeReference, DateAdd, EqualTo, Expression, GreaterThan, IsNotNull, LessThan, Literal, NamedExpression, Rand, Round}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaAdmission, VarkaEmitOptions,
  VarkaFallbackEvent, VarkaJfrTestSupport, VarkaKernelPlan}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.catalyst.trees.TreeNodeTag
import org.apache.spark.sql.execution.metric.{SQLMetric, SQLMetrics}
import org.apache.spark.sql.execution.vectorized.OnHeapColumnVector
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.test.SharedSparkSession
import org.apache.spark.sql.types.{BooleanType, ByteType, DataType, DateType, DayTimeIntervalType,
  DecimalType, DoubleType, IntegerType, LongType, ShortType, StringType, TimestampNTZType,
  TimestampType, TimeType, UuidType}
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.{ArrowColumnVector, ColumnarBatch}

/**
 * Unit tests for the two Varka filter nodes (VARKA-21): [[VarkaFilterExec]] - the mask kernel
 * plus compaction into a fresh dense batch - and [[VarkaFilterColumnarToRowExec]], which
 * consumes the selection bitmap at the row boundary with no compaction. Plus the
 * `VarkaColumnarRule` filter rewrites, the conjunct split included.
 *
 * The batch scaffolding - `BatchSpec`, `TestColumnarBatchPlan`, `buildBatch` - is shared with
 * [[VarkaColumnarToRowExecSuite]].
 */
class VarkaFilterExecSuite extends QueryTest with SharedSparkSession with VarkaTestWatchdog {

  private val attrD = AttributeReference("d", DateType)()
  private val intAttr = AttributeReference("i", IntegerType)()
  /**
   * A column on a lane the kernel does not read, so a predicate over it is residual - and a
   * list that carries it, kept separate from the two-column one several tests below number
   * their ordinals against. The tests whose subject is the *split* between fused and residual
   * conjuncts use these: VARKA-122 made a bare int column compare in the kernel, so `i > 5`
   * stopped being an example of something that cannot fuse, and VARKA-329 retired the
   * smallint's `sh > 5S` the same way, and a double comparison fuses beside a date one by
   * the lane crossing (VARKA-343), `pow` by its two-operand call (VARKA-358), `atan2` by
   * its port (VARKA-356) and `hypot` by its port under `mathPortHypot` (VARKA-751); `round` of
   * a double at a negative scale has no kernel under any option, so `residual` is the split's
   * example.
   */
  private val doubleAttr = AttributeReference("f", DoubleType)()
  private val withDouble: Seq[Attribute] = Seq(attrD, intAttr, doubleAttr)
  private val doubleResidual = GreaterThan(doubleAttr, Literal(5.0d))
  // Selective (round(f, -1) is a multiple of 10), so a test over rows sees it drop some. The
  // rounding family declines a double at a negative scale whatever the options, where hypot
  // fuses under the option mathPortHypot, which the option matrix turns on. When that scale
  // fuses the example must move to a function still declined by then.
  private val residual = GreaterThan(Round(doubleAttr, Literal(-1), ansiEnabled = false),
    Literal(5.0d))
  /**
   * `withDouble` with no column nullable, for the split tests: `round` is off the order rule's
   * error-free list, so `d < ...` ahead of it would be demoted where `d` can be NULL, since Spark
   * goes on past a NULL conjunct to one that can raise (VARKA-386).
   */
  private val notNullWithDouble: Seq[Attribute] = withDouble.map(_.withNullability(false))

  /** `d < DATE(epoch day 10)`: the workhorse predicate of these tests. */
  private def dLess10 = LessThan(attrD, Literal(10, DateType))

  private def columnarNode(condition: org.apache.spark.sql.catalyst.expressions.Expression,
      specs: Seq[BatchSpec], output: Seq[Attribute]): VarkaFilterExec = {
    VarkaFilterExec(condition, TestColumnarBatchPlan(specs, output))
  }

  /** Runs the columnar node and reads every output batch into per-row tuples of columns. */
  private def batchRows(node: VarkaFilterExec): Seq[Seq[Any]] = {
    node.executeColumnar().mapPartitions { batches =>
      batches.flatMap { batch =>
        (0 until batch.numRows()).map { r =>
          (0 until batch.numCols()).map { c =>
            if (batch.column(c).isNullAt(r)) null else Int.box(batch.column(c).getInt(r))
          }.toList
        }.toList.iterator
        // Materialised inside the partition: a batch belongs to its producer.
      }
    }.collect().toSeq
  }

  /**
   * Runs the row node over `specs` and reads every emitted row into a tuple of its columns -
   * the multi-column counterpart of [[rowValues]], which VARKA-78 needs because the point of a
   * narrowing is which columns come out, not what the first one holds.
   */
  private def rowNodeRows(
      condition: org.apache.spark.sql.catalyst.expressions.Expression,
      specs: Seq[BatchSpec],
      output: Seq[Attribute],
      narrowing: Option[Seq[org.apache.spark.sql.catalyst.expressions.NamedExpression]] = None)
      : Seq[Seq[Any]] = {
    val node = VarkaFilterColumnarToRowExec(
      condition, TestColumnarBatchPlan(specs, output), narrowing)
    val width = node.output.size
    node.execute().map { row =>
      (0 until width).map(c => if (row.isNullAt(c)) null else Int.box(row.getInt(c))).toList
    }.collect().toSeq
  }

  /** Runs the row node and reads its rows' first column. */
  private def rowValues(node: VarkaFilterColumnarToRowExec): Seq[Any] = {
    node.execute().map { row =>
      if (row.isNullAt(0)) null else Int.box(row.getInt(0))
    }.collect().toSeq
  }

  test("the columnar node compacts to exactly the selected rows, null-as-false") {
    val dates = Seq(Int.box(1), null, Int.box(9), Int.box(10), Int.box(42))
    val plan = columnarNode(dLess10, Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD))
    // Row 1 is null: SQL's WHERE drops it, exactly as a false does.
    assert(batchRows(plan) === Seq(Seq(1), Seq(9)))
    assert(plan.metrics("numOutputRows").value === 2)
    assert(plan.metrics("numVarkaBatches").value === 1)
  }

  test("all-selected and none-selected batches compact to full and empty batches") {
    val dates = Seq(Int.box(1), Int.box(2), Int.box(3))
    val all = columnarNode(dLess10, Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD))
    assert(batchRows(all) === Seq(Seq(1), Seq(2), Seq(3)))
    val none = columnarNode(
      GreaterThan(attrD, Literal(100, DateType)),
      Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD))
    assert(batchRows(none) === Seq.empty)
    assert(none.metrics("numOutputRows").value === 0)
    assert(none.metrics("numVarkaBatches").value === 1)
  }

  test("an IS NOT NULL conjunction drops exactly the null rows") {
    // The view-caching shape that first exercised filters under a cache build: a two-column
    // validity conjunction, total (never unknown) - the mask must clear exactly the rows
    // where either side is null.
    val d = Seq(Int.box(1), null, Int.box(3), Int.box(4), null)
    val d2 = Seq(Int.box(10), Int.box(20), null, Int.box(40), Int.box(50))
    val attrD2 = AttributeReference("d2", DateType)()
    val plan = columnarNode(
      And(IsNotNull(attrD), IsNotNull(attrD2)),
      Seq(BatchSpec("arrow", Seq(d, d2))), Seq(attrD, attrD2))
    assert(batchRows(plan) === Seq(Seq(1, 10), Seq(4, 40)))
  }

  test("non-predicate columns ride the compaction: dates typed, ints typed") {
    // Both columns are Arrow fixed-width, so both take the typed compaction path; the int
    // column has a null on a surviving row, which must survive as a null.
    val dates = Seq(Int.box(1), Int.box(50), Int.box(3), Int.box(60))
    val ints = Seq(Int.box(7), Int.box(8), null, Int.box(10))
    val plan = columnarNode(
      dLess10, Seq(BatchSpec("arrow", Seq(dates, ints))), Seq(attrD, intAttr))
    assert(batchRows(plan) === Seq(Seq(1, 7), Seq(3, null)))
  }

  test("a column of each fixed width keeps its bits and nulls through the compaction") {
    // Values and nulls are written to and read from Arrow's buffers, so one loop serves all the
    // types and every byte is compared. The condition reads the date alone. 200 rows end in a
    // partial word and select two rows in three; column 0 has no null.
    val rows = 200
    val types = Seq(LongType, DoubleType, TimestampType, TimestampNTZType, TimeType(),
      DayTimeIntervalType(), BooleanType, ByteType, ShortType, DecimalType(9, 2),
      DecimalType(18, 2), DecimalType(38, 10))
    // The width Arrow gives the type's vector, 0 for a bitmap.
    def widthOf(dt: DataType): Int = dt match {
      case BooleanType => 0
      case ByteType => 1
      case ShortType => 2
      case _: DecimalType => 16
      case _ => 8
    }
    /** The bytes of a value, one of 0 or 1 for a bit. */
    def value(c: Int, i: Int): Seq[Byte] = {
      val bits = (c * rows + i + 1) * 0x9E3779B97F4A7C15L
      widthOf(types(c)) match {
        case 0 => Seq((bits >>> 17 & 1).toByte)
        case width => (0 until width).map(b => ((bits >>> (b % 8 * 8)) + b).toByte)
      }
    }
    def read(vector: BaseFixedWidthVector, i: Int): Seq[Byte] = vector.getTypeWidth match {
      case 0 => Seq(BitVectorHelper.get(vector.getDataBuffer, i).toByte)
      case width => (0 until width).map(b => vector.getDataBuffer.getByte(i.toLong * width + b))
    }
    def isNull(c: Int, i: Int): Boolean = c > 0 && (i + c) % 5 == 0
    val selected = (0 until rows).filter(_ % 3 != 0)
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    var batch: ColumnarBatch = null
    try {
      val dates = VarkaColumnarToRowExecSuite.buildBatch(
        BatchSpec("arrow", Seq((0 until rows).map(i => Int.box(if (i % 3 == 0) 50 else 1)))),
        Seq(attrD), allocator)
      val sources = types.zipWithIndex.map { case (dt, c) =>
        val vector = ArrowUtils.toArrowField(s"c$c", dt, nullable = true, "UTC")
          .createVector(allocator).asInstanceOf[BaseFixedWidthVector]
        assert(vector.getTypeWidth === widthOf(dt), s"$dt")
        vector.allocateNew(rows)
        for (i <- 0 until rows) {
          widthOf(dt) match {
            case 0 =>
              BitVectorHelper.setValidityBit(vector.getDataBuffer, i, value(c, i).head.toInt)
            case width => value(c, i).zipWithIndex.foreach { case (byte, b) =>
              vector.getDataBuffer.setByte(i.toLong * width + b, byte.toInt)
            }
          }
          if (isNull(c, i)) {
            vector.setNull(i)
          } else {
            BitVectorHelper.setBit(vector.getValidityBuffer, i.toLong)
          }
        }
        vector.setValueCount(rows)
        vector
      }
      batch = new ColumnarBatch(
        (dates.column(0) +: sources.map(new ArrowColumnVector(_))).toArray)
      batch.setNumRows(rows)
      val attrs = attrD +: types.zipWithIndex.map { case (dt, c) =>
        AttributeReference(s"c$c", dt)()
      }
      val kernels = new VarkaFilterEvaluator(dLess10, attrs, false, "Filter")
      assert(kernels.canRun(batch))
      // Twice with the date in the output, and twice without, as where the condition alone reads
      // it: every column is then one place to the left. What stays allocated after a batch is
      // released is the selection buffer, which is reused.
      val left = Seq(1, 1, 0, 0).map { lead =>
        val kept = (1 - lead to types.size).toArray
        val out = kernels.filterCompact(batch, kept)
        assert(out.numRows() === selected.size)
        assert(out.numCols() === kept.length)
        types.zipWithIndex.foreach { case (dt, c) =>
          val copy = out.column(c + lead).asInstanceOf[ArrowColumnVector].getValueVector
            .asInstanceOf[BaseFixedWidthVector]
          assert(copy.getClass === sources(c).getClass, s"$dt")
          assert(copy.getValueCount === selected.size, s"$dt")
          selected.zipWithIndex.foreach { case (i, pos) =>
            assert(copy.isNull(pos) === isNull(c, i), s"$dt, row $i")
            if (!isNull(c, i)) {
              assert(read(copy, pos) === value(c, i), s"$dt, row $i")
            }
          }
        }
        kernels.release(out)
        ArrowUtils.rootAllocator.getAllocatedMemory
      }
      assert(left.distinct.size === 1, s"a released batch left memory allocated: $left")
    } finally {
      // Closed here, so that a failed assertion is not hidden by the allocator's report of a leak.
      context.markTaskCompleted(None)
      TaskContext.unset()
      if (batch != null) {
        batch.close()
      }
      allocator.close()
    }
  }

  test("a UUID column of tagged 16-byte binaries keeps its type through the compaction") {
    // The form a reader that has not loaded Arrow's UUID extension hands over: only the field's
    // tag says that the bytes are a UUID, and without it Spark has no type for the column. The
    // Arrow cache's own UUID vector is no fixed-width one and takes the generic pass.
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    var batch: ColumnarBatch = null
    try {
      val dates = VarkaColumnarToRowExecSuite.buildBatch(
        BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(50), Int.box(3)))),
        Seq(attrD), allocator)
      val tag = Map(ArrowType.ExtensionType.EXTENSION_METADATA_KEY_NAME -> "arrow.uuid")
      val field = new Field("u",
        new FieldType(true, new ArrowType.FixedSizeBinary(16), null, tag.asJava), null)
      val uuids = field.createVector(allocator).asInstanceOf[FixedSizeBinaryVector]
      uuids.allocateNew(3)
      val bytes = (0 until 3).map(i => Array.tabulate[Byte](16)(b => (16 * i + b).toByte))
      bytes.zipWithIndex.foreach { case (value, i) => uuids.setSafe(i, value) }
      uuids.setValueCount(3)
      batch = new ColumnarBatch(Array(dates.column(0), new ArrowColumnVector(uuids)))
      batch.setNumRows(3)
      assert(batch.column(1).dataType() === UuidType)
      val kernels = new VarkaFilterEvaluator(
        dLess10, Seq(attrD, AttributeReference("u", UuidType)()), false, "Filter")
      assert(kernels.canRun(batch))
      val out = kernels.filterCompact(batch)
      assert(out.numRows() === 2)
      assert(out.column(1).dataType() === UuidType)
      assert(out.column(1).getBinary(0) === bytes(0))
      assert(out.column(1).getBinary(1) === bytes(2))
      kernels.release(out)
    } finally {
      context.markTaskCompleted(None)
      TaskContext.unset()
      if (batch != null) {
        batch.close()
      }
      allocator.close()
    }
  }

  test("a column outside the typed compaction goes through the generic row pass") {
    // A batch whose predicate column is Arrow but whose second column is an on-heap vector:
    // canRun holds (only referenced columns must be Arrow) and the on-heap column compacts
    // through the generic converter pass. Built by hand - BatchSpec describes whole batches.
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    val onheap = new OnHeapColumnVector(3, IntegerType)
    var arrowBatch: ColumnarBatch = null
    try {
      arrowBatch = VarkaColumnarToRowExecSuite.buildBatch(
        BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(50), Int.box(3)))),
        Seq(attrD), allocator)
      onheap.putInt(0, 7)
      onheap.putNull(1)
      onheap.putInt(2, 9)
      val batch = new ColumnarBatch(Array(arrowBatch.column(0), onheap))
      batch.setNumRows(3)
      val kernels = new VarkaFilterEvaluator(
        dLess10, Seq(attrD, intAttr), false, "Filter")
      assert(kernels.canRun(batch))
      val out = kernels.filterCompact(batch)
      assert(out.numRows() === 2)
      assert(Seq(out.column(0).getInt(0), out.column(0).getInt(1)) === Seq(1, 3))
      assert(out.column(1).getInt(0) === 7)
      assert(out.column(1).getInt(1) === 9)
      kernels.release(out)
    } finally {
      // The batch is closed here for the same reason as the evaluator's cleanup below.
      if (arrowBatch != null) arrowBatch.close()
      onheap.close()
      // In the finally (task-21 review, second pass): a failed assertion above must not
      // skip the evaluator's task cleanup, or the allocator close below reports leaked
      // buffers instead of the real failure. markTaskCompleted is idempotent.
      context.markTaskCompleted(None)
      TaskContext.unset()
      allocator.close()
    }
  }

  test("a column left out of the output is not read, compacted, forwarded or by row") {
    // `gone` has no data: reading any row of it fails. It is neither in the condition nor in the
    // output, so a batch goes through only where nothing reads it. The date is the column that
    // the condition alone reads. One task takes batches of every path in turn, and the string,
    // which has no typed copy, checks the generic pass under ordinals the output does not share.
    val name = AttributeReference("s", StringType)()
    val attrs = Seq(attrD, AttributeReference("gone", StringType)(), intAttr, name)
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    val batches = scala.collection.mutable.ArrayBuffer.empty[ColumnarBatch]
    /** A batch with `dates`, the row number and its text, both null in every third row from 1. */
    def batchOf(kind: String, dates: Integer*): ColumnarBatch = {
      val numbers = dates.indices.map(i => if (i % 3 == 1) null else Int.box(i))
      val typed = VarkaColumnarToRowExecSuite.buildBatch(
        BatchSpec(kind, Seq(dates, numbers)), Seq(attrD, intAttr), allocator)
      val gone = new OnHeapColumnVector(dates.size, StringType)
      gone.close()
      intercept[NullPointerException](gone.isNullAt(0))
      val strings = new OnHeapColumnVector(dates.size, StringType)
      dates.indices.foreach { i =>
        if (i % 3 == 1) strings.putNull(i) else strings.putByteArray(i, s"row $i".getBytes)
      }
      val batch = new ColumnarBatch(Array(typed.column(0), gone, typed.column(1), strings))
      batch.setNumRows(dates.size)
      batches += batch
      batch
    }
    def metric(what: String): SQLMetric = SQLMetrics.createMetric(sparkContext, what)
    try {
      val some = Seq[Integer](1, 2, 50, null, 3, 60, 4)
      val someKept = Seq(0, 1, 4, 6)
      val cases = Seq(
        batchOf("arrow", some: _*) -> someKept,
        batchOf("arrow", 1, 2, 3) -> Seq(0, 1, 2),
        batchOf("onheap", some: _*) -> someKept,
        batchOf("arrow", 50, null, 60) -> Seq.empty[Int],
        batchOf("onheap", 50, null, 60) -> Seq.empty[Int],
        batchOf("arrow", some.reverse: _*) -> Seq(0, 2, 5, 6))
      Seq(false, true).foreach { failKernel =>
        VarkaColumnarToRowExec.setFailKernelForTesting(failKernel)
        val outputs = new VarkaFilterEvaluatorFactory(dLess10, attrs,
          offHeapColumnVectorEnabled = false, classDumpDirectory = None,
          numOutputRows = metric("rows"), numInputBatches = metric("batches"),
          varkaMetrics = VarkaExecMetrics.NONE, keptOrdinals = Some(Seq(2, 3)))
          .createEvaluator().eval(0, cases.map(_._1).iterator)
        cases.zipWithIndex.foreach { case ((input, kept), n) =>
          val out = outputs.next()
          val clue = s"batch $n, failKernel = $failKernel"
          assert(out.numCols() === 2, clue)
          assert(out.numRows() === kept.size, clue)
          kept.zipWithIndex.foreach { case (i, r) =>
            val (number, text) = (out.column(0), out.column(1))
            assert(number.isNullAt(r) === (i % 3 == 1), clue)
            assert(text.isNullAt(r) === (i % 3 == 1), clue)
            if (i % 3 != 1) {
              assert(number.getInt(r) === i, clue)
              assert(text.getUTF8String(r).toString === s"row $i", clue)
            }
          }
          if (n == 1 && !failKernel) {
            assert((out.column(0) eq input.column(2)) && (out.column(1) eq input.column(3)),
              "where every row is kept the columns are forwarded")
          }
        }
        assert(!outputs.hasNext)
      }
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
      context.markTaskCompleted(None)
      TaskContext.unset()
      batches.foreach(_.close())
      allocator.close()
    }
  }

  test("a batch the kernel cannot serve falls back to the per-row filter, counted") {
    val plan = columnarNode(dLess10, Seq(
      BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(42)))),
      BatchSpec("onheap", Seq(Seq(Int.box(2), null, Int.box(77))))),
      Seq(attrD))
    assert(batchRows(plan) === Seq(Seq(1), Seq(2)))
    assert(plan.metrics("numInputBatches").value === 2)
    assert(plan.metrics("numVarkaBatches").value === 1)
    assert(plan.metrics("numFallbackBatchesNonArrow").value === 1)
    assert(plan.metrics("numFallbackBatchesKernel").value === 0)
    assert(plan.metrics("numOutputRows").value === 2)
  }

  test("the ghost fallback: a kernel failure filters the batch per row, counted") {
    VarkaColumnarToRowExec.setFailKernelForTesting(true)
    try {
      val plan = columnarNode(dLess10,
        Seq(BatchSpec("arrow", Seq(Seq(Int.box(1), null, Int.box(42))))), Seq(attrD))
      assert(batchRows(plan) === Seq(Seq(1)))
      assert(plan.metrics("numVarkaBatches").value === 0)
      assert(plan.metrics("numFallbackBatchesKernel").value === 1)
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
    }
  }

  test("an emission failure counts once per task, evented, not mislabeled") {
    val (_, recorded) = VarkaJfrTestSupport.withJfrRecording(classOf[VarkaFallbackEvent]) {
      VarkaColumnarToRowExec.setFailEmissionForTesting(true)
      try {
        val plan = columnarNode(dLess10,
          Seq(BatchSpec("arrow", Seq(Seq(Int.box(1), null, Int.box(42))))), Seq(attrD))
        assert(batchRows(plan) === Seq(Seq(1)))
        assert(plan.metrics("numVarkaBatches").value === 0)
        assert(plan.metrics("numEmissionFailures").value === 1)
        assert(plan.metrics("numFallbackBatchesNonArrow").value === 0)
        assert(plan.metrics("numFallbackBatchesKernel").value === 0)
      } finally {
        VarkaColumnarToRowExec.setFailEmissionForTesting(false)
      }
    }
    val causes = recorded
      .filter(VarkaJfrTestSupport.isEvent(_, classOf[VarkaFallbackEvent]))
      .filter(_.getString("kernelIdentity").contains("Varka_Filter_"))
      .map(_.getString("cause"))
    assert(causes.contains(VarkaFallbackEvent.EMISSION_FAILURE), causes.mkString("; "))
  }

  test("each compacted batch is released when the next one is requested") {
    val numBatches = 8
    val rowsPerBatch = 512
    // Every fourth row is null, so the always-true predicate below selects 384 of 512 rows
    // and the batch takes the *compacting* path. An all-selected batch forwards the child's
    // columns instead (VARKA-24), so an all-selected run of this test would cover forwarding
    // (which has its own test) and leave the compaction's allocation and release, the thing
    // this test exists for, unexercised.
    val selectedPerBatch = (0 until rowsPerBatch).count(_ % 4 != 3)
    val specs = (0 until numBatches).map { b =>
      BatchSpec("arrow", Seq((0 until rowsPerBatch).map(i =>
        if (i % 4 == 3) null else Int.box(b * rowsPerBatch + i))))
    }
    val initial = ArrowUtils.rootAllocator.getAllocatedMemory
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      val inputs = specs.map(VarkaColumnarToRowExecSuite.buildBatch(_, Seq(attrD), allocator))
      val baseline = ArrowUtils.rootAllocator.getAllocatedMemory
      // Three quarters of every batch selects, so each compacted batch is nearly as large as
      // its input - close to the worst case for a leak to show, while still compacting.
      val factory = new VarkaFilterEvaluatorFactory(
        GreaterThan(attrD, Literal(-1, DateType)),
        Seq(attrD),
        offHeapColumnVectorEnabled = false,
        classDumpDirectory = None,
        numOutputRows = org.apache.spark.sql.execution.metric.SQLMetrics
          .createMetric(sparkContext, "rows"),
        numInputBatches = org.apache.spark.sql.execution.metric.SQLMetrics
          .createMetric(sparkContext, "batches"),
        varkaMetrics = VarkaExecMetrics.NONE)
      val batches = factory.createEvaluator().eval(0, inputs.iterator)
      var seen = 0
      var peak = 0L
      batches.foreach { batch =>
        assert(batch.numRows() === selectedPerBatch)
        assert(batch.column(0).getInt(0) === seen * rowsPerBatch)
        seen += 1
        peak = math.max(peak, ArrowUtils.rootAllocator.getAllocatedMemory - baseline)
      }
      assert(seen === numBatches)
      // Unlike the projection's ledger, task state legitimately survives the drain here: the
      // reused selection buffer lives until task completion. Everything batch-shaped must be
      // gone, so the residue is bounded by that one small buffer.
      val residue = ArrowUtils.rootAllocator.getAllocatedMemory - baseline
      assert(residue >= 0 && residue <= 4096,
        s"the compacted batches were not released as the iterator advanced ($residue bytes)")
      val oneBatch = 4L * rowsPerBatch
      assert(peak < 4 * oneBatch,
        s"peak Varka off-heap use was $peak bytes for a $oneBatch-byte batch")
      inputs.foreach(_.close())
      context.markTaskCompleted(None)
      assert(ArrowUtils.rootAllocator.getAllocatedMemory === initial,
        "the task-completion listener did not release the Varka state")
    } finally {
      // Idempotent re-completion (task-21 review, second pass): an assertion failing before
      // the in-try markTaskCompleted must still run the evaluator's cleanup, or the
      // allocator close below masks the real failure with leaked-buffer errors.
      context.markTaskCompleted(None)
      TaskContext.unset()
      allocator.close()
    }
  }

  test("an all-selected batch forwards the child's columns instead of copying") {
    // The one case where compaction has nothing to shorten, and the only place a Varka filter
    // hands back a vector it does not own. Two things are asserted, and the second is the
    // hazard: the output column must be the *same object* as the input's, and releasing the
    // output must not close it - a batch that owns nothing must leave its vectors to the input
    // batch, or the next read of that input is a use-after-free.
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-forward", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      val spec = BatchSpec("arrow", Seq((0 until 64).map(Int.box)))
      val input = VarkaColumnarToRowExecSuite.buildBatch(spec, Seq(attrD), allocator)
      val factory = new VarkaFilterEvaluatorFactory(
        GreaterThan(attrD, Literal(-1, DateType)),
        Seq(attrD),
        offHeapColumnVectorEnabled = false,
        classDumpDirectory = None,
        numOutputRows = org.apache.spark.sql.execution.metric.SQLMetrics
          .createMetric(sparkContext, "rows"),
        numInputBatches = org.apache.spark.sql.execution.metric.SQLMetrics
          .createMetric(sparkContext, "batches"),
        varkaMetrics = VarkaExecMetrics.NONE)
      val batches = factory.createEvaluator().eval(0, Iterator(input))
      val out = batches.next()
      assert(out.numRows() === 64)
      assert(out.column(0) eq input.column(0),
        "an all-selected batch must forward the child's column, not copy it")
      // Draining releases the output batch, which is where a wrongly-owned vector is closed.
      assert(!batches.hasNext)
      // The forwarded vector is still the input's to read afterwards.
      assert(input.column(0).getInt(63) === 63)
      input.close()
      context.markTaskCompleted(None)
    } finally {
      context.markTaskCompleted(None)
      TaskContext.unset()
      allocator.close()
    }
  }

  test("the row node counts rows as they are emitted, not per batch") {
    // Pre-charging the batch's whole selected count overcounts under early termination
    // (a LIMIT) and double-counts when a later throw routes the batch to the fallback.
    val dates = Seq(Int.box(1), Int.box(2), Int.box(3), Int.box(4))
    val plan = VarkaFilterColumnarToRowExec(
      dLess10, TestColumnarBatchPlan(Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD)))
    // Consume one row and stop, like a LIMIT would.
    plan.execute().mapPartitions(rows => Iterator.single(rows.next())).count()
    assert(plan.metrics("numOutputRows").value === 1)
  }

  test("a columnar child declaring non-Arrow vectors is not rewritten") {
    // supportsColumnar alone is satisfied by Parquet/ORC vectorized scans whose batches
    // fail canRun every time; the plan-time vectorTypes gate keeps such filters on the
    // stock plan instead of a permanently falling-back Varka node.
    val onheapChild = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr),
      declaredVectorTypes = Some(Seq(
        classOf[OnHeapColumnVector].getName, classOf[OnHeapColumnVector].getName)))
    val filter = FilterExec(dLess10, onheapChild)
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      assert(VarkaColumnarRule.preColumnarTransitions(filter) === filter)
      assert(VarkaColumnarRule.postColumnarTransitions(filter) === filter)
    }
  }

  test("the row node emits exactly the selected rows, null-as-false, no compaction") {
    val dates = Seq(Int.box(1), null, Int.box(9), Int.box(10), Int.box(42))
    val plan = VarkaFilterColumnarToRowExec(
      dLess10, TestColumnarBatchPlan(Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD)))
    assert(rowValues(plan) === Seq(1, 9))
    assert(plan.metrics("numOutputRows").value === 2)
    assert(plan.metrics("numVarkaBatches").value === 1)
  }

  test("the row node falls back per row on a batch the kernel cannot serve") {
    val plan = VarkaFilterColumnarToRowExec(
      dLess10,
      TestColumnarBatchPlan(Seq(
        BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(42)))),
        BatchSpec("onheap", Seq(Seq(Int.box(2), null, Int.box(77))))), Seq(attrD)))
    assert(rowValues(plan) === Seq(1, 2))
    assert(plan.metrics("numFallbackBatchesNonArrow").value === 1)
    assert(plan.metrics("numOutputRows").value === 2)
  }

  test("both filter nodes tighten output nullability like FilterExec") {
    val child = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr))
    val condition = And(IsNotNull(attrD), dLess10)
    val columnar = VarkaFilterExec(condition, child)
    val row = VarkaFilterColumnarToRowExec(condition, child)
    val filter = FilterExec(condition, child)
    assert(columnar.output.map(_.nullable) === filter.output.map(_.nullable))
    assert(row.output.map(_.nullable) === filter.output.map(_.nullable))
    assert(!columnar.output.head.nullable, "the IsNotNull-guarded column must read non-null")
    assert(columnar.output(1).nullable)
  }

  test("formatted EXPLAIN renders both filter nodes without throwing") {
    // Caught while writing the PR description: ExplainUtils.generateFieldString rejects a
    // bare expression, so formatted EXPLAIN of any Varka filter node threw. The condition
    // renders as a plain line, exactly as FilterExec renders its own.
    val child = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr))
    val rendered = VarkaFilterExec(dLess10, child).verboseStringWithOperatorId() +
      VarkaFilterColumnarToRowExec(dLess10, child).verboseStringWithOperatorId()
    assert(rendered.contains("Condition : "), rendered)
    assert(rendered.contains(": fused"), rendered)
    // A filter that leaves columns out says which it gives.
    assert(!rendered.contains("Output"), rendered)
    val narrowed = VarkaFilterExec(dLess10, child).narrowedTo(Seq(intAttr))
      .verboseStringWithOperatorId()
    assert(narrowed.contains(s"Output [1]: [$intAttr]"), narrowed)
  }

  test("EXPLAIN reports the predicate's conjuncts through the fusion report") {
    val fused = VarkaFusionReport.predicateLines(And(dLess10, IsNotNull(attrD)),
      withDouble, VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL)
    assert(fused === Seq("(d < DATE '1970-01-11'): fused", "(d IS NOT NULL): fused"))
    val mixed = VarkaFusionReport.predicateLines(
      And(dLess10, doubleResidual), withDouble, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL)
    // A floating conjunct beside the date one shares its kernel, its mask crossed to the date
    // lane (VARKA-343.md 2.2.1).
    assert(mixed === Seq("(d < DATE '1970-01-11'): fused", "(f > 5.0D): fused"), mixed)
    // A filter over the floating column alone fuses: its kernel is on the DOUBLE lane.
    val alone = VarkaFusionReport.predicateLines(doubleResidual, withDouble,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL)
    assert(alone === Seq("(f > 5.0D): fused"), alone)
    // So does a floating null test before the date conjunct.
    val nullTest = VarkaFusionReport.predicateLines(
      And(IsNotNull(doubleAttr), dLess10), withDouble, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL)
    assert(nullTest === Seq("(f IS NOT NULL): fused", "(d < DATE '1970-01-11'): fused"),
      nullTest)
    // A string column is read by no lane, so its conjunct goes to the row filter and leaves the
    // floating one the kernel's only lane.
    val s = AttributeReference("s", StringType)()
    val besideString = VarkaFusionReport.predicateLines(
      And(doubleResidual, EqualTo(s, Literal("a"))), withDouble :+ s, VarkaEmitOptions.DEFAULTS,
        VarkaAdmission.NO_HOST_REFUSAL)
    assert(besideString.head === "(f > 5.0D): fused", besideString)
  }

  test("a decimal conjunct joins the integral kernel, and a floating one joins it too") {
    // `dbl > 1.5 AND dec > 1.0`: a decimal of precision up to 18 is read on the long lane by its
    // comparisons (VARKA-347), and the floating conjunct's mask crosses to that lane, so both
    // share one kernel (VARKA-343.md 2.2.1).
    val dec = AttributeReference("dec", DecimalType(10, 2))()
    val decimalConjunct =
      GreaterThan(dec, Literal.create(new java.math.BigDecimal("1.00"), DecimalType(10, 2)))
    val lines = VarkaFusionReport.predicateLines(And(doubleResidual, decimalConjunct),
      withDouble :+ dec, VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL)
    assert(lines === Seq("(f > 5.0D): fused", "(dec > 1.00BD): fused"), lines)
  }

  test("a long conjunct stays with the row filter where x86 has two long lanes (VARKA-503)") {
    val l = AttributeReference("l", LongType)()
    val l2 = AttributeReference("l2", LongType)()
    val d2 = AttributeReference("d2", DateType)()
    val columns = Seq(attrD, d2, l, l2)
    def lines(twoLaneHost: Boolean): Seq[String] = VarkaFusionReport.predicateLines(
      And(LessThan(attrD, d2), LessThan(l, l2)), columns, VarkaEmitOptions.DEFAULTS,
      new VarkaAdmission(java.util.Set.of(), twoLaneHost))
    // On the two-lane host the date conjunct is an int kernel of its own, and the long one is
    // the row filter's with the reason; elsewhere both fuse, on the long lane.
    assert(lines(true) === Seq("(d < d2): fused",
      s"(l < l2): residual (${VarkaKernelPlan.TWO_LANE_CONDITION_REASON}: (l < l2))"))
    assert(lines(false) === Seq("(d < d2): fused", "(l < l2): fused"))
  }

  test("a nondeterministic filter is declined with its reason, conjunct by conjunct") {
    val lines = VarkaFusionReport.predicateLines(
      And(dLess10, GreaterThan(Rand(Literal(7L)), Literal(0.5))), withDouble,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL)
    assert(lines.size == 2, lines)
    assert(lines.forall(_.contains("residual (the condition is nondeterministic")), lines)
    assert(VarkaExpressionCompiler.compilePredicate(
      And(dLess10, GreaterThan(Rand(Literal(7L)), Literal(0.5))), withDouble,
        VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
  }

  test("VarkaColumnarRule: the pre stage rewrites an eligible filter, splitting conjuncts") {
    val child = TestColumnarBatchPlan(Nil, notNullWithDouble)
    val eligible = FilterExec(dLess10, child)
    val mixed = FilterExec(And(dLess10, residual), child)
    // A double comparison alone fuses on the DOUBLE lane, and so does double arithmetic since
    // VARKA-342; `round` of a double at a negative scale has no kernel, so a filter over it is
    // left to Spark.
    val ineligible = FilterExec(residual, child)
    assert(VarkaExpressionCompiler.compilePredicate(ineligible.condition, withDouble,
      VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL).isEmpty)
    val rowChild = FilterExec(dLess10, ColumnarToRowExec(child))

    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      assert(VarkaColumnarRule.preColumnarTransitions(eligible) ===
        VarkaFilterExec(dLess10, child))
      // The mixed predicate splits: the fused conjunct in the Varka node, the round conjunct
      // in a row FilterExec above it - which then sees only the surviving rows. The Varka
      // node keeps the whole condition for the batches its kernel cannot serve.
      assert(VarkaColumnarRule.preColumnarTransitions(mixed) ===
        FilterExec(residual, VarkaFilterExec(dLess10, child, Some(mixed.condition))))
      assert(VarkaColumnarRule.preColumnarTransitions(ineligible) === ineligible)
      // A row child is left for the post stage, which absorbs the transition.
      assert(VarkaColumnarRule.preColumnarTransitions(rowChild) === rowChild)
    }
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "false") {
      assert(VarkaColumnarRule.preColumnarTransitions(eligible) === eligible)
    }
  }

  test("VarkaColumnarRule: the post stage fuses the transition, or absorbs one") {
    val child = TestColumnarBatchPlan(Nil, notNullWithDouble)
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      // The transition the pre-stage node received is fused into the row-out filter.
      assert(VarkaColumnarRule.postColumnarTransitions(
        ColumnarToRowExec(VarkaFilterExec(dLess10, child))) ===
        VarkaFilterColumnarToRowExec(dLess10, child))
      // A filter the pre stage did not see absorbs its to-row transition.
      assert(VarkaColumnarRule.postColumnarTransitions(
        FilterExec(dLess10, ColumnarToRowExec(child))) ===
        VarkaFilterColumnarToRowExec(dLess10, child))
      // The split applies there too.
      assert(VarkaColumnarRule.postColumnarTransitions(
        FilterExec(And(dLess10, residual),
          ColumnarToRowExec(child))) ===
        FilterExec(residual,
          VarkaFilterColumnarToRowExec(dLess10, child,
            wholeCondition = Some(And(dLess10, residual)))))
      // The residual filter the pre stage left above a fused Varka filter is not
      // touched again: its child is a row node.
      val residualOverFused = FilterExec(residual,
        VarkaFilterColumnarToRowExec(dLess10, child))
      assert(VarkaColumnarRule.postColumnarTransitions(residualOverFused)
        === residualOverFused)
    }
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "false") {
      val transition = ColumnarToRowExec(VarkaFilterExec(dLess10, child))
      assert(VarkaColumnarRule.postColumnarTransitions(transition) === transition)
    }
  }

  test("a narrowing projection is absorbed into the row-out filter") {
    val child = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr))
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      // `SELECT d FROM t WHERE d < ...` after transitions: a Project the optimizer could not
      // remove, because the predicate reads two columns and the consumer wants one.
      val plan = ProjectExec(Seq(attrD), VarkaFilterColumnarToRowExec(dLess10, child))
      val rewritten = VarkaColumnarRule.postColumnarTransitions(plan)
      assert(rewritten === VarkaFilterColumnarToRowExec(dLess10, child, Some(Seq(attrD))),
        s"expected the projection absorbed, got:\n$rewritten")
      // The absorbed node answers with the projected schema, not the filter's own.
      assert(rewritten.output.map(_.name) === Seq("d"))

      // A rename rides along; anything computed does not, because a computed entry belongs to
      // the eligibility test above this arm - it may fuse, and then it wants a kernel.
      val renamed = ProjectExec(Seq(Alias(attrD, "day")()),
        VarkaFilterColumnarToRowExec(dLess10, child))
      assert(VarkaColumnarRule.postColumnarTransitions(renamed)
        .isInstanceOf[VarkaFilterColumnarToRowExec])
      val computed = ProjectExec(Seq(Alias(DateAdd(attrD, Literal(3)), "add")()),
        VarkaFilterColumnarToRowExec(dLess10, child))
      assert(VarkaColumnarRule.postColumnarTransitions(computed).isInstanceOf[ProjectExec])

      // Idempotent: a second pass over an already-absorbed node leaves it alone rather than
      // nesting a second narrowing inside the first.
      assert(VarkaColumnarRule.postColumnarTransitions(rewritten) === rewritten)
    }
  }

  test("a narrowing projection keeps the columnar path through the pre stage") {
    // Row 145's shape: `SELECT i2 FROM t WHERE i > k` fuses nothing in its projection, so
    // without this arm the only node that could narrow would be the filter's to-row node, and
    // a consumer that wanted batches would be handed rows anyway. The pre stage builds the
    // same pair `columnarSibling` builds, so the plan stays columnar to the sink.
    val child = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr))
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      val plan = ProjectExec(Seq(intAttr), FilterExec(dLess10, child))
      val rewritten = VarkaColumnarRule.preColumnarTransitions(plan)
      // The date is read by the predicate alone, so the filter does not hand it on.
      assert(rewritten === VarkaProjectExec(Seq(intAttr),
        VarkaFilterExec(dLess10, child, required = Some(Seq(intAttr)))),
        s"expected a columnar narrowing pair, got:\n$rewritten")
      assert(rewritten.supportsColumnar)
      assert(rewritten.output.map(_.name) === Seq(intAttr.name))
    }
  }

  test("a transition over that pair collapses back to the fused row node") {
    // The other half of the arm above, and the reason it changes no row-consumer plan: where
    // a to-row transition was inserted anyway, the pair becomes exactly the node a row
    // consumer has always had - one that reads the selection bitmap at the row boundary
    // rather than compacting first and projecting after.
    val child = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr))
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      val filter = VarkaFilterExec(dLess10, child)
      Seq(filter, filter.narrowedTo(Seq(intAttr))).foreach { below =>
        val pair = VarkaProjectExec(Seq(intAttr), below)
        assert(VarkaColumnarRule.postColumnarTransitions(ColumnarToRowExec(pair)) ===
          VarkaFilterColumnarToRowExec(dLess10, child, Some(Seq(intAttr))))
      }
    }
  }

  test("a filter under a projection gives the columns the projection reads, and no other") {
    val child = TestColumnarBatchPlan(Nil, withDouble)
    val nextDay = Alias(DateAdd(attrD, Literal(1)), "next")()
    val nextInt = Alias(Add(intAttr, Literal(1)), "nextInt")()
    // `Round` at a negative scale is left to the row projection inside the node, and reads `f`.
    val rounded = Alias(Round(doubleAttr, Literal(-1), ansiEnabled = false), "rounded")()
    val iLess10 = LessThan(intAttr, Literal(10))
    def below(projectList: Seq[NamedExpression], condition: Expression): VarkaFilterExec =
      VarkaColumnarRule.preColumnarTransitions(
        ProjectExec(projectList, FilterExec(condition, child))) match {
        case VarkaProjectExec(_, filter: VarkaFilterExec, _) => filter
        case other => fail(s"expected a Varka projection over a Varka filter, got:\n$other")
      }
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      Seq[(Seq[NamedExpression], Expression, Seq[String])](
        // Read by the predicate alone, or by nothing.
        (Seq(nextDay), iLess10, Seq("d")),
        (Seq(nextInt), And(dLess10, iLess10), Seq("i")),
        // Read by the predicate and the projection, where it computes or forwards.
        (Seq(nextDay), dLess10, Seq("d")),
        (Seq(nextDay, intAttr), iLess10, Seq("d", "i")),
        (Seq(Alias(intAttr, "j")(), nextDay), iLess10, Seq("d", "i")),
        // Read by an entry that the kernel does not compute.
        (Seq(nextDay, rounded), iLess10, Seq("d", "f")),
        (Seq(nextDay, nextInt, doubleAttr), iLess10, Seq("d", "i", "f"))
      ).foreach { case (projectList, condition, columns) =>
        val filter = below(projectList, condition)
        assert(filter.output.map(_.name) === columns, s"$projectList over $condition")
        assert(filter.required.isDefined === (columns.size < 3))
        assert(filter.child.output === child.output)
      }

      // The nullability is that of the whole filter, and the plan can be asked again.
      val guarded = below(Seq(nextDay), And(IsNotNull(attrD), iLess10))
      assert(guarded.output.map(a => (a.name, a.nullable)) === Seq(("d", false)))
      val again = VarkaProjectExec(Seq(nextDay), guarded)
      assert(VarkaColumnarRule.preColumnarTransitions(again) === again)

      // Under rows the filter gives the same columns, and converts no other.
      val rows = VarkaColumnarRule.postColumnarTransitions(ColumnarToRowExec(guarded))
      assert(rows.isInstanceOf[VarkaFilterColumnarToRowExec])
      assert(rows.output === guarded.output)

      // A filter keeps its link to the logical plan where it is narrowed.
      val tag = TreeNodeTag[String]("VarkaFilterExecSuite")
      val tagged = VarkaFilterExec(dLess10, child)
      tagged.setTagValue(tag, "kept")
      assert(tagged.narrowedTo(Seq(intAttr)).getTagValue(tag) === Some("kept"))
      // With no column to give it gives them all, so that a batch has a column.
      assert(tagged.narrowedTo(Seq(Alias(Literal(1), "one")())) eq tagged)
    }
  }

  test("a projection runs over a filter that gives only the columns it reads") {
    val dates = Seq[Integer](1, null, 9, 42, 3)
    val ints = Seq[Integer](7, 8, null, 10, 11)
    val child = TestColumnarBatchPlan(Seq(
      BatchSpec("arrow", Seq(dates, ints)),
      BatchSpec("arrow", Seq(Seq[Integer](1, 2), Seq[Integer](5, 6))),
      BatchSpec("onheap", Seq(dates, ints)),
      BatchSpec("arrow", Seq(Seq[Integer](50, null), Seq[Integer](5, 6)))), Seq(attrD, intAttr))
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true", SQLConf.ANSI_ENABLED.key -> "true") {
      val plan = VarkaColumnarRule.preColumnarTransitions(
        ProjectExec(Seq(Alias(Add(intAttr, Literal(100)), "v")()), FilterExec(dLess10, child)))
      val filter = plan.children.head.asInstanceOf[VarkaFilterExec]
      assert(filter.output === Seq(intAttr))
      val values = plan.executeColumnar().mapPartitions(_.flatMap { batch =>
        (0 until batch.numRows()).map { r =>
          if (batch.column(0).isNullAt(r)) null else Int.box(batch.column(0).getInt(r))
        }.toList.iterator
      }).collect().toSeq
      assert(values === Seq(107, null, 111, 105, 106, 107, null, 111))
      assert(filter.metrics("numVarkaBatches").value === 3)
      assert(filter.metrics("numFallbackBatchesNonArrow").value === 1)
    }
  }

  test("a projection that fuses keeps its own node, narrowing or not") {
    // The ordering the two arms depend on. A projection with anything to fuse is matched by
    // the eligibility arm first and must keep a kernel of its own; only a projection that
    // fuses nothing reaches the narrowing arm. Asserted rather than left to the reader,
    // because the arms are adjacent and a reordering would silently take a kernel away.
    val child = TestColumnarBatchPlan(Nil, withDouble)
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      val computed = Seq(Alias(DateAdd(attrD, Literal(3)), "add")())
      val pre = VarkaColumnarRule.preColumnarTransitions(
        ProjectExec(computed, FilterExec(dLess10, child)))
      assert(pre.isInstanceOf[VarkaProjectExec])
      // and its transition is the projection's own fused node, not the filter's
      val post = VarkaColumnarRule.postColumnarTransitions(
        ColumnarToRowExec(pre.asInstanceOf[VarkaProjectExec]))
      assert(post.isInstanceOf[VarkaColumnarToRowExec],
        s"expected the projection's fused transition, got:\n$post")
    }
  }

  test("the absorbed projection travels to the columnar sibling") {
    // VarkaFusedTransition promises "the columnar-out node computing exactly what this fused
    // transition computes", and the cache serializer swaps one for the other when a cached
    // view's top is this node. A sibling that dropped the narrowing would hand the cache a
    // two-column schema where the plan promised one - the same class of error as VARKA-21's
    // dropped filter, which is why this is asserted rather than assumed.
    val child = TestColumnarBatchPlan(Nil, Seq(attrD, intAttr))
    val narrowed = VarkaFilterColumnarToRowExec(dLess10, child, Some(Seq(attrD)))
    val sibling = narrowed.columnarSibling
    assert(sibling.output.map(_.name) === Seq("d"))
    assert(sibling.isInstanceOf[VarkaProjectExec])
    assert(sibling.children.head === VarkaFilterExec(dLess10, child, required = Some(Seq(attrD))))
    // Without a narrowing the sibling is what it always was.
    assert(VarkaFilterColumnarToRowExec(dLess10, child).columnarSibling ===
      VarkaFilterExec(dLess10, child))
  }

  test("the row node emits only the narrowed columns, values unchanged") {
    val dates = Seq(Int.box(1), Int.box(50), Int.box(3))
    val ints = Seq(Int.box(7), Int.box(8), Int.box(9))
    // Unnarrowed, the node emits both columns; narrowed to `d`, only the first - and the same
    // rows either way, since the predicate is untouched.
    assert(rowNodeRows(dLess10, Seq(BatchSpec("arrow", Seq(dates, ints))),
      Seq(attrD, intAttr)) === Seq(Seq(1, 7), Seq(3, 9)))
    assert(rowNodeRows(dLess10, Seq(BatchSpec("arrow", Seq(dates, ints))),
      Seq(attrD, intAttr), Some(Seq(attrD))) === Seq(Seq(1), Seq(3)))
    // The narrowing may also reorder and drop, which is what a projection is.
    assert(rowNodeRows(dLess10, Seq(BatchSpec("arrow", Seq(dates, ints))),
      Seq(attrD, intAttr), Some(Seq(intAttr, attrD))) === Seq(Seq(7, 1), Seq(9, 3)))
  }

  test("VarkaColumnarRule: a Varka projection stacks on a Varka filter in one pre pass") {
    val child = TestColumnarBatchPlan(Nil, withDouble)
    val plan = ProjectExec(
      Seq(Alias(DateAdd(attrD, Literal(3)), "add")()),
      FilterExec(dLess10, child))
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      val rewritten = VarkaColumnarRule.preColumnarTransitions(plan)
      assert(rewritten.isInstanceOf[VarkaProjectExec],
        s"expected a stacked Varka projection, got:\n$rewritten")
      assert(rewritten.children.head.isInstanceOf[VarkaFilterExec])
    }
    // With a residual conjunct the stack breaks by design: the row FilterExec sits between.
    val mixedPlan = ProjectExec(
      Seq(Alias(DateAdd(attrD, Literal(3)), "add")()),
      FilterExec(And(dLess10, residual), child))
    withSQLConf(SQLConf.VARKA_ENABLED.key -> "true") {
      val rewritten = VarkaColumnarRule.preColumnarTransitions(mixedPlan)
      assert(rewritten.isInstanceOf[ProjectExec])
      assert(rewritten.children.head.isInstanceOf[FilterExec])
    }
  }

  test("stacked filter and projection execute end to end on the kernels") {
    val dates = Seq(Int.box(1), null, Int.box(9), Int.box(42))
    val child = TestColumnarBatchPlan(Seq(BatchSpec("arrow", Seq(dates))), Seq(attrD))
    val stacked = VarkaProjectExec(
      Seq(Alias(DateAdd(attrD, Literal(100)), "add")()),
      VarkaFilterExec(dLess10, child))
    val rows = stacked.executeColumnar().mapPartitions { batches =>
      batches.flatMap { batch =>
        (0 until batch.numRows()).map { r =>
          if (batch.column(0).isNullAt(r)) null else Int.box(batch.column(0).getInt(r))
        }.toList.iterator
      }
    }.collect().toSeq
    assert(rows === Seq(101, 109))
    // The compacted batch keeps the Arrow invariant, so the projection above ran on the
    // kernels rather than falling back.
    assert(stacked.metrics("numVarkaBatches").value === 1)
    assert(stacked.metrics("numFallbackBatchesNonArrow").value === 0)
  }
}
