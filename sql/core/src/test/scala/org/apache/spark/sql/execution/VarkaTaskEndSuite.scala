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

import java.util.concurrent.{CountDownLatch, TimeUnit}

import org.apache.arrow.vector.DecimalVector
import org.apache.logging.log4j.Level

import org.apache.spark.TaskContext
import org.apache.spark.sql.QueryTest
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{Alias, AttributeReference, DateAdd, LessThan, Literal, NamedExpression}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.execution.metric.{SQLMetric, SQLMetrics}
import org.apache.spark.sql.execution.varka.VarkaBatchLedger
import org.apache.spark.sql.execution.vectorized.OnHeapColumnVector
import org.apache.spark.sql.test.SharedSparkSession
import org.apache.spark.sql.types.{DateType, DecimalType}
import org.apache.spark.sql.util.ArrowUtils
import org.apache.spark.sql.vectorized.{ArrowColumnVector, ColumnarBatch}

/**
 * What the Varka nodes do when their task ends while another thread still reads their rows, as the
 * thread that feeds a script or a pipe does (VARKA-875): the end of the task waits for the batch
 * in hand before anything is freed, and a batch that comes later takes the row path.
 */
class VarkaTaskEndSuite extends QueryTest with SharedSparkSession with VarkaTestWatchdog {

  private val attrD = AttributeReference("d", DateType)()
  private def dLess10 = LessThan(attrD, Literal(10, DateType))
  private val added = Alias(DateAdd(attrD, Literal(3)), "add")()

  private def metric = SQLMetrics.createMetric(sparkContext, "metric")

  private def projection(
      entry: NamedExpression, metrics: VarkaExecMetrics = VarkaExecMetrics.NONE) =
    new VarkaProjectEvaluatorFactory(
      Seq(entry), Seq(attrD), offHeapColumnVectorEnabled = true, classDumpDirectory = None,
      metric, metric, metrics)

  private def projectionToRow(metrics: VarkaExecMetrics) = new VarkaColumnarToRowEvaluatorFactory(
    Seq(added), Seq(attrD), offHeapColumnVectorEnabled = true, classDumpDirectory = None,
    metric, metric, metrics)

  private def filter(metrics: VarkaExecMetrics = VarkaExecMetrics.NONE) =
    new VarkaFilterEvaluatorFactory(
      dLess10, Seq(attrD), offHeapColumnVectorEnabled = true, classDumpDirectory = None,
      metric, metric, metrics)

  private def filterToRow(metrics: VarkaExecMetrics = VarkaExecMetrics.NONE) =
    new VarkaFilterToRowEvaluatorFactory(dLess10, Seq(attrD), None, None, metric, metric, metrics)

  private def count(metrics: VarkaExecMetrics) = new VarkaFilterCountEvaluatorFactory(
    dLess10, Seq(attrD), classDumpDirectory = None, metric, metric, metric, metrics,
    VarkaSessionEmit.DEFAULTS, warmupEnabled = false, wholeCondition = None,
    readsArrowCache = false,
    fallbackSharing = VarkaFallbackPredicate.Sharing.NONE)

  private def filterKernels(attr: AttributeReference, readsArrowCache: Boolean) =
    new VarkaFilterEvaluator(dLess10, Seq(attr), false, "Filter", None, VarkaExecMetrics.NONE,
      VarkaSessionEmit.DEFAULTS, false, readsArrowCache)

  /** Runs `body` over Arrow batches of consecutive days, in a task that has ended by its return. */
  private def withBatches(sizes: Int*)(body: Seq[ColumnarBatch] => Unit): Unit = {
    val initial = ArrowUtils.rootAllocator.getAllocatedMemory
    val allocator = ArrowUtils.rootAllocator.newChildAllocator("varka-test", 0, Long.MaxValue)
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      val starts = sizes.scanLeft(0)(_ + _)
      val inputs = sizes.indices.map { i =>
        val days = (starts(i) until starts(i) + sizes(i)).map(Int.box)
        VarkaColumnarToRowExecSuite.buildBatch(BatchSpec("arrow", Seq(days)), Seq(attrD), allocator)
      }
      try body(inputs) finally {
        context.markTaskCompleted(None)
        inputs.foreach(_.close())
      }
      assert(ArrowUtils.rootAllocator.getAllocatedMemory === initial, "Varka memory is still open")
    } finally {
      TaskContext.unset()
      allocator.close()
    }
  }

  /**
   * Runs `work` on a thread of its own and ends the task while the work is inside the function it
   * is given, which fails if the input is freed by the time it returns. The end of the task goes
   * on, or logs that it waits, before the work does, so the outcome does not depend on timing.
   */
  private def endTaskDuring(work: (() => Unit) => Unit): Unit = {
    val context = TaskContext.empty()
    val started, resume = new CountDownLatch(1)
    @volatile var inputFreed = false
    @volatile var failure: Throwable = null
    def start(name: String)(body: => Unit): Thread = {
      val thread = new Thread(() => {
        TaskContext.setTaskContext(context)
        try body catch { case e: Throwable => failure = e } finally TaskContext.unset()
      }, name)
      thread.setDaemon(true)
      thread.start()
      thread
    }
    val pause = () => if (started.getCount > 0) {
      // As an input opened late does: after the operator's own listeners, so it would run first.
      context.addTaskCompletionListener[Unit](_ => inputFreed = true)
      started.countDown()
      resume.await()
      if (inputFreed) {
        failure = new AssertionError("the input was freed under the work")
      }
    }
    val appender = new LogAppender("the end of a task")
    appender.setThreshold(Level.WARN)
    val warnMs = VarkaBatchLedger.setWaitWarnMsForTesting(10)
    try {
      withLogAppender(appender) {
        val reader = start("varka-late-reader")(work(pause))
        assert(started.await(60, TimeUnit.SECONDS), s"the work did not start: $failure")
        val end = start("varka-task-end")(context.markTaskCompleted(None))
        def waits: Boolean = appender.loggingEvents.exists(
          _.getMessage.getFormattedMessage.contains("ms for thread varka-late-reader"))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        while (end.isAlive && !waits && System.nanoTime() < deadline) Thread.sleep(1)
        val waited = waits
        resume.countDown()
        Seq(reader, end).foreach { thread =>
          thread.join(TimeUnit.SECONDS.toMillis(60))
          assert(!thread.isAlive, thread.getStackTrace.mkString(s"${thread.getName}: ", "\n", ""))
        }
        assert(failure === null)
        assert(waited, "the end of the task did not wait, or did not log it")
        assert(inputFreed)
      }
    } finally {
      resume.countDown()
      VarkaBatchLedger.setWaitWarnMsForTesting(warnMs)
    }
  }

  test("the end of a task waits for work on its memory, and refuses later work") {
    val ledger = new VarkaBatchLedger
    var next = true
    endTaskDuring { pause =>
      ledger.whileOpen { () =>
        val buffer = ledger.allocator().buffer(1024)
        pause()
        assert(!ledger.hasEnded, "the task ended during the work")
        buffer.setLong(0, 1L)
        buffer.close()
      }
      // At once, as a reader goes from batch to batch, which must not get in before the end.
      next = ledger.whileOpen(() => ())
    }
    assert(!next)
    assert(ledger.hasEnded)
    assert(!ledger.whileOpen(() => fail("ran after the task")))
  }

  test("work that starts while the task's listeners run is refused") {
    // Catches: a ledger that knows of the task's end from its own listener only. Added while
    // another listener runs, that one is queued, and the memory of the input may be freed.
    var ran: Option[Boolean] = None
    val context = TaskContext.empty()
    TaskContext.setTaskContext(context)
    try {
      context.addTaskCompletionListener[Unit] { _ =>
        ran = Some(new VarkaBatchLedger().whileOpen(() => fail("ran as the task ended")))
      }
      context.markTaskCompleted(None)
    } finally {
      TaskContext.unset()
    }
    assert(ran === Some(false))
  }

  test("the end of a task waits for a kernel") {
    withBatches(64) { inputs =>
      val kernels = filterKernels(attrD, readsArrowCache = false)
      var selected = 0
      endTaskDuring { pause =>
        selected = kernels.serveBatch[Int](inputs.head,
          () => {
            pause()
            kernels.filterMask(inputs.head).count
          },
          () => -1)
      }
      assert(selected === 10)
    }
  }

  test("the end of a task waits for the batch each node works on") {
    // Each node adds to this metric when its kernel has run and its batch is still in hand. A
    // node that gives rows is asked only for whether it has one, which computes the batch.
    def check(work: (VarkaExecMetrics, Iterator[ColumnarBatch]) => Any): Unit = withBatches(8) {
      inputs =>
        endTaskDuring { pause =>
          val served = new SQLMetric("sum") {
            override def add(v: Long): Unit = {
              pause()
              super.add(v)
            }
          }
          work(VarkaExecMetrics.builder().varkaBatches(served).build(), inputs.iterator)
          assert(served.value === 1L, "the kernel did not serve the batch")
        }
    }
    check((metrics, in) => projection(added, metrics).createEvaluator().eval(0, in).next())
    check((metrics, in) => projectionToRow(metrics).createEvaluator().eval(0, in).hasNext)
    check((metrics, in) => filter(metrics).createEvaluator().eval(0, in).next())
    check((metrics, in) => filterToRow(metrics).createEvaluator().eval(0, in).hasNext)
    check((metrics, in) => count(metrics).createEvaluator().eval(0, in).next())
  }

  test("a batch that comes after the task takes the row path and leaves nothing open") {
    val nodes = Seq(
      (projection(added), 11 until 19), (projection(attrD), 8 until 16), (filter(), 8 until 10))
    for ((factory, expected) <- nodes) {
      withBatches(8, 8) { inputs =>
        val inputMemory = ArrowUtils.rootAllocator.getAllocatedMemory
        val batches = factory.createEvaluator().eval(0, inputs.iterator)
        batches.next()
        TaskContext.get().markTaskCompleted(None)
        val late = batches.next()
        val column = late.column(0)
        assert((0 until late.numRows()).map(column.getInt) === expected)
        assert(column.isInstanceOf[OnHeapColumnVector] || (column eq inputs(1).column(0)))
        assert(ArrowUtils.rootAllocator.getAllocatedMemory === inputMemory)
        assert(!batches.hasNext)
        // Neither release closed a column that the output only forwards.
        assert(inputs.map(_.column(0).getInt(7)) === Seq(7, 15))
      }
    }
  }

  test("the row filter reads on after its task") {
    withBatches(8, 64) { inputs =>
      val rows = filterToRow().createEvaluator().eval(0, inputs.iterator)
      assert(rows.next().getInt(0) === 0)
      TaskContext.get().markTaskCompleted(None)
      assert(rows.map(_.getInt(0)).toSeq === (1 until 10))
    }
  }

  test("a batch of the Arrow cache that comes after the task reads its decimals as before") {
    // The cache's small decimals are read long-backed, as Spark's row path reads them.
    withBatches() { _ =>
      val attr = AttributeReference("m", DecimalType(5, 2))()
      val vector = ArrowUtils.toArrowField("m", attr.dataType, nullable = true, null)
        .createVector(ArrowUtils.rootAllocator).asInstanceOf[DecimalVector]
      vector.setSafe(0, new java.math.BigDecimal("1.25"))
      vector.setValueCount(1)
      val batch = new ColumnarBatch(Array(new ArrowColumnVector(vector)), 1)
      try {
        val kernels = filterKernels(attr, readsArrowCache = true)
        kernels.whileOpen(() => ())
        // Asked for before the ledger's own listener runs, and read after it: added last, this one
        // runs first. The node's own view is released in between.
        var late: java.util.Iterator[InternalRow] = null
        TaskContext.get().addTaskCompletionListener[Unit](_ => late = kernels.inputRows(batch))
        TaskContext.get().markTaskCompleted(None)
        assert(late.next().getDecimal(0, 5, 2).toDebugString.contains("compact"))
      } finally {
        batch.close()
      }
    }
  }
}
