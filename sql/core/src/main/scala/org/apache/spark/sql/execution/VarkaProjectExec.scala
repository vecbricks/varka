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
import scala.jdk.OptionConverters._
import scala.util.control.NonFatal

import org.apache.spark.{PartitionEvaluator, PartitionEvaluatorFactory, SparkException}
import org.apache.spark.internal.Logging
import org.apache.spark.rdd.RDD
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{Alias, Attribute, NamedExpression, SortOrder}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler
import org.apache.spark.sql.execution.metric.{SQLMetric, SQLMetrics}
import org.apache.spark.sql.execution.vectorized.{OffHeapColumnVector, OnHeapColumnVector, WritableColumnVector}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.vectorized.ColumnarBatch
import org.apache.spark.util.ArrayImplicits._

/**
 * The Varka projection with columnar output: it runs the SIMD kernels over an Arrow-backed
 * `ColumnarBatch` and passes the kernels' own output batch on, rather than converting it to rows.
 *
 * This is the node [[VarkaColumnarRule]] puts in the plan before transitions are inserted. What
 * happens next is Spark's decision, not Varka's: a consumer that takes batches - a DSv2 write
 * whose connector declares `supportsColumnarWrite`, for instance - gets them, and a consumer that
 * wants rows gets a to-row transition, which the rule then fuses back into a
 * [[VarkaColumnarToRowExec]]. So this node only survives into the executed plan where its batches
 * are actually consumed as batches.
 *
 * Batch ownership follows the convention in `SparkPlan.doExecuteColumnar`: the producer owns the
 * batch and closes it, so a consumer must not hold on to one past the call that gave it. This
 * node releases each batch when the next is requested - before asking the child for more input,
 * which the evaluator's ordering contract requires because an output batch can hold forwarded
 * input vectors - and [[VarkaKernelEvaluator]]'s
 * task-completion listener closes whatever is still open if the task stops early.
 *
 * A batch the kernels cannot serve - not Arrow-backed, empty, or a kernel failure - is projected
 * per row into a fresh writable batch, the same conversion [[RowToColumnarExec]] does. That is a
 * copy the row-output node avoids, but a columnar-out node has no way to avoid it, and it only
 * happens on the path that was already the slow one.
 */
case class VarkaProjectExec(
    projectList: Seq[NamedExpression],
    child: SparkPlan,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.of(SQLConf.get))
    extends UnaryExecNode
    with SafeForKWayMerge
    with PartitioningPreservingUnaryExecNode
    with OrderPreservingUnaryExecNode {

  override def output: Seq[Attribute] = projectList.map(_.toAttribute)

  // The session's emit settings are a constructor field so that Spark's copies keep them: bound
  // when the rule built the node, used by the planning-time classification and by the tasks
  // alike, and never re-read from the conf as it stands when the plan runs. Not shown in the
  // plan string, where they would be noise.
  override protected def stringArgs: Iterator[Any] =
    super.stringArgs.filterNot(_.isInstanceOf[VarkaSessionEmit])

  override def supportsColumnar: Boolean = true

  // As in `VarkaColumnarToRowExec`: this node is a projection, so partitioning and ordering go
  // through the alias mapping rather than being reported verbatim.
  override protected def outputExpressions: Seq[NamedExpression] = projectList

  override protected def orderingExpressions: Seq[SortOrder] = child.outputOrdering

  override protected def withNewChildInternal(newChild: SparkPlan): VarkaProjectExec = {
    copy(child = newChild)
  }

  override lazy val metrics: Map[String, SQLMetric] =
    VarkaExecMetrics.projectionMetrics(sparkContext, true).asScala.toMap

  // One driver-side compilation serves EXPLAIN, the residual-entry count below, the Spark
  // differential's overflow pin (`VarkaSparkDifferential.pinnedOptions`) and the baseline
  // benchmarks' fusion check (`VarkaSqlBenchmarkBase.fusion`), which is why it is visible to
  // `sql`, rather than the same pure compile once per consumer (VARKA-21's review).
  @transient private[sql] lazy val classification =
    VarkaExpressionCompiler.compilePartial(projectList, child.output,
      VarkaColumnarToRowExec.emitOptions(sessionEmit), sessionEmit.admission)

  // verbose EXPLAIN answers "why didn't my projection fuse?" - every entry's
  // classification, and for a residual entry the reason the compiler declined it.
  override def verboseStringWithOperatorId(): String = {
    s"""
       |$formattedNodeName
       |${ExplainUtils.generateFieldString("Output", projectList)}
       |${ExplainUtils.generateFieldString("Input", child.output)}
       |${ExplainUtils.generateFieldString("Varka",
            VarkaFusionReport.lines(classification, projectList, child.output))}
       |""".stripMargin
  }

  // `supportsRowBased` is false because this node is columnar, so the transition rule never asks
  // it for rows: it inserts a to-row transition above instead, which the columnar rule then fuses
  // into `VarkaColumnarToRowExec`.
  override protected def doExecute(): RDD[InternalRow] = {
    throw SparkException.internalError(s"$nodeName does not produce rows")
  }

  override protected def doExecuteColumnar(): RDD[ColumnarBatch] = {
    // the residual-entry count is a static plan property - added once, driver-side,
    // so the UI total does not multiply by task count. The per-entry reasons are in EXPLAIN.
    // Posted explicitly (task-21 review): the SQL listener aggregates task-end updates and
    // posted driver updates only, so without the post the UI would always read 0 while the
    // driver-local accumulator - the one tests read - carried the count.
    val residualMetric = longMetric("numResidualEntries")
    residualMetric += classification.toScala.map(_.declines.size.toLong).getOrElse(0L)
    SQLMetrics.postDriverMetricUpdates(sparkContext,
      sparkContext.getLocalProperty(SQLExecution.EXECUTION_ID_KEY), Seq(residualMetric))
    val varkaMetrics = VarkaExecMetrics.fromNode(metrics.getOrElse(_, null))
    val evaluatorFactory = new VarkaProjectEvaluatorFactory(
      projectList,
      child.output,
      conf.offHeapColumnVectorEnabled,
      conf.varkaClassDumpDirectory,
      longMetric("numOutputRows"),
      longMetric("numInputBatches"),
      varkaMetrics,
      sessionEmit = sessionEmit,
      warmupEnabled = conf.varkaWarmupEnabled,
      readsArrowCache = VarkaColumnarRule.readsArrowCache(child),
      sessionTimeZone = conf.sessionLocalTimeZone)
    if (conf.usePartitionEvaluator) {
      child.executeColumnar().mapPartitionsWithEvaluator(evaluatorFactory)
    } else {
      child.executeColumnar().mapPartitionsWithIndexInternal { (index, batches) =>
        val evaluator = evaluatorFactory.createEvaluator()
        evaluator.eval(index, batches)
      }
    }
  }
}

private[sql] class VarkaProjectEvaluatorFactory(
    projectList: Seq[NamedExpression],
    childOutput: Seq[Attribute],
    offHeapColumnVectorEnabled: Boolean,
    classDumpDirectory: Option[String],
    numOutputRows: SQLMetric,
    numInputBatches: SQLMetric,
    varkaMetrics: VarkaExecMetrics,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.DEFAULTS,
    warmupEnabled: Boolean = false,
    readsArrowCache: Boolean = false,
    sessionTimeZone: String = "UTC")
    extends PartitionEvaluatorFactory[ColumnarBatch, ColumnarBatch] with Logging {

  override def createEvaluator(): PartitionEvaluator[ColumnarBatch, ColumnarBatch] = {
    new VarkaProjectEvaluator
  }

  private class VarkaProjectEvaluator extends PartitionEvaluator[ColumnarBatch, ColumnarBatch] {

    private val kernels = new VarkaKernelEvaluator(
      projectList, childOutput, offHeapColumnVectorEnabled, "Project",
      classDumpDirectory, varkaMetrics, sessionEmit, warmupEnabled, readsArrowCache,
      sessionTimeZone)

    /**
     * The input ordinals this projection is, when it only forwards columns and computes
     * nothing: entry `i` of the output is `input.column(forwardedOrdinals(i))`.
     *
     * Such a projection compiles to no kernel - forwarding a column is not fusing it - so
     * without this the per-batch dispatch would send every batch to the row-by-row fallback,
     * allocating a batch and copying every value to produce columns the input already holds.
     * `None` as soon as anything fuses, because then the kernel path forwards the bare
     * entries itself alongside the ones it computes.
     */
    private val forwardedOrdinals: Option[Array[Int]] = {
      val ordinalOf = childOutput.map(_.exprId).zipWithIndex.toMap
      def ordinal(e: NamedExpression): Option[Int] = e match {
        case a: Attribute => ordinalOf.get(a.exprId)
        case Alias(a: Attribute, _) => ordinalOf.get(a.exprId)
        case _ => None
      }
      if (kernels.partialPlan.isPresent || projectList.isEmpty) {
        None
      } else {
        val ordinals = projectList.map(ordinal)
        if (ordinals.forall(_.isDefined)) Some(ordinals.map(_.get).toArray) else None
      }
    }

    // The row path behind the fallback, which projects each input row into the output batch's
    // vectors (`VarkaVectorProjection`). Lazy: a task the kernels serve end to end never builds
    // it, so its Janino compile is paid only by tasks that actually fall back.
    private lazy val rowPath = new VarkaVectorProjection(projectList, childOutput)

    override def eval(
        partitionIndex: Int,
        inputs: Iterator[ColumnarBatch]*): Iterator[ColumnarBatch] = {
      assert(inputs.length == 1)
      val batches = inputs.head
      new Iterator[ColumnarBatch] {
        // The batch handed to the consumer last, released when the next one is asked for -
        // before `batches.next()` below, per the evaluator's ordering contract: it may hold
        // forwarded vectors of the input batch the child is about to reclaim. Holding
        // it until then is what lets the consumer read it; holding it any longer would keep two
        // batches of kernel output alive at once.
        private var current: ColumnarBatch = null

        override def hasNext: Boolean = {
          val more = batches.hasNext
          if (!more) {
            releaseCurrent()
          }
          more
        }

        override def next(): ColumnarBatch = {
          releaseCurrent()
          val input = batches.next()
          numInputBatches += 1
          numOutputRows += input.numRows()
          current = project(input)
          current
        }

        private def releaseCurrent(): Unit = {
          if (current != null) {
            kernels.release(current)
            current = null
          }
        }
      }
    }

    // The evaluator's serveBatch runs the shared per-batch dispatch and cause accounting
    // (task-21 review, both passes) and routes every degradation to the fallback.
    private def project(input: ColumnarBatch): ColumnarBatch = forwardedOrdinals match {
      // A selection needs no kernel and no Arrow check: whatever the input's columns are, the
      // output is those same columns. It counts with the batches this node served rather than
      // with the ones it refused, because nothing fell back.
      case Some(ordinals) =>
        val batch = kernels.forwardColumns(input, ordinals)
        VarkaExecMetrics.inc(varkaMetrics.varkaBatches)
        VarkaExecMetrics.add(varkaMetrics.paths.kernelRows, input.numRows())
        batch
      case None =>
        kernels.serveBatch[ColumnarBatch](input,
          () => {
            val batch = kernels.project(input)
            VarkaExecMetrics.inc(varkaMetrics.varkaBatches)
            batch
          },
          () => fallback(input))
    }

    /**
     * Projects the input batch row by row into a fresh writable batch ([[VarkaVectorProjection]]).
     * The batch is tracked by the kernel evaluator so that one task-completion listener covers
     * both kinds of output batch.
     */
    private def fallback(input: ColumnarBatch): ColumnarBatch = {
      val capacity = math.max(input.numRows(), 1)
      // Nothing would free off-heap vectors made once the task has ended.
      val offHeap = offHeapColumnVectorEnabled && !kernels.taskEnded
      val vectors: Seq[WritableColumnVector] = if (offHeap) {
        OffHeapColumnVector.allocateColumns(capacity, rowPath.outputSchema).toImmutableArraySeq
      } else {
        OnHeapColumnVector.allocateColumns(capacity, rowPath.outputSchema).toImmutableArraySeq
      }
      val batch = new ColumnarBatch(vectors.toArray)
      try {
        batch.setNumRows(
          rowPath.project(kernels.inputRows(input), vectors.toArray[WritableColumnVector]))
      } catch {
        case e: Throwable =>
          // Attach a cleanup failure to the error being reported rather than replacing it:
          // ColumnarBatch.close loops its columns unguarded, so one throwing column would
          // otherwise strand the rest and lose the conversion error that actually matters.
          try {
            batch.close()
          } catch {
            case NonFatal(c) => e.addSuppressed(c)
          }
          throw e
      }
      kernels.track(batch)
    }
  }
}
