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

import org.apache.spark.{PartitionEvaluator, PartitionEvaluatorFactory}
import org.apache.spark.rdd.RDD
import org.apache.spark.sql.catalyst.InternalRow
import org.apache.spark.sql.catalyst.expressions.{Attribute, AttributeSeq, AttributeSet, BasePredicate, BindReferences, Expression, NamedExpression, UnsafeRow}
import org.apache.spark.sql.catalyst.expressions.aggregate.{AggregateMode, Complete, Partial}
import org.apache.spark.sql.catalyst.plans.physical.{AllTuples, Distribution, UnspecifiedDistribution}
import org.apache.spark.sql.execution.metric.{SQLMetric, SQLMetrics}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.LongType
import org.apache.spark.sql.vectorized.ColumnarBatch

/**
 * An ungrouped `count(*)` over a fused filter, counted from the filter kernel's selection bitmap:
 * each batch adds the bitmap's set bits to one count per partition, so no selected row is
 * converted for an aggregate to count. `mode` says which aggregate the node stands for:
 * `Partial`, the partial phase of Spark's two-aggregate plan, whose one row a partition the final
 * aggregate adds up; or `Complete`, the one aggregate Spark's `CombineAdjacentAggregation` makes
 * of the two over a single partition, whose count Spark's result projection above the node
 * computes from.
 */
case class VarkaFilterCountExec(
    condition: Expression,
    resultExpressions: Seq[NamedExpression],
    child: SparkPlan,
    mode: AggregateMode = Partial,
    wholeCondition: Option[Expression] = None,
    sessionEmit: VarkaSessionEmit = VarkaSessionEmit.of(SQLConf.get))
    extends UnaryExecNode with PartitioningPreservingUnaryExecNode {

  require(resultExpressions.size == 1 && resultExpressions.head.dataType == LongType,
    s"a count has one BIGINT result, not $resultExpressions")
  require(mode == Partial || mode == Complete,
    s"a fused count stands for a Partial or a Complete aggregate, not $mode")

  // The count under the attribute the plan above was built against. In Partial mode that is the
  // partial aggregate's buffer attribute, which the final aggregate reads. In Complete mode it is
  // the merged aggregate's result attribute, which Spark's result projection above this node
  // reads.
  override def output: Seq[Attribute] = resultExpressions.map(_.toAttribute)

  // A Complete count is one row for the whole child, so it asks what the aggregate it stands for
  // asked: every row in one partition. A Partial count is one row a partition and asks nothing.
  override def requiredChildDistribution: Seq[Distribution] =
    if (mode == Complete) AllTuples :: Nil else UnspecifiedDistribution :: Nil

  // The partial aggregate's rule for its partitioning, over the same expressions.
  override protected def outputExpressions: Seq[NamedExpression] = resultExpressions

  // The result attribute is made here, not read from the child.
  override def producedAttributes: AttributeSet = AttributeSet(output)

  // The settings are an implementation detail of the node, as on the filter nodes.
  override protected def stringArgs: Iterator[Any] =
    super.stringArgs.filterNot(_.isInstanceOf[VarkaSessionEmit])

  // The row filter node this one replaces, for what the two share: the per-row fallback's
  // condition in Spark's order, and the EXPLAIN lines.
  @transient private lazy val rowFilter = VarkaFilterColumnarToRowExec(
    condition, child, None, wholeCondition, sessionEmit)

  override lazy val metrics: Map[String, SQLMetric] =
    VarkaExecMetrics.nodeMetrics(sparkContext, true).asScala.toMap +
      ("numCountedRows" -> SQLMetrics.createMetric(sparkContext, "number of rows counted"))

  override def verboseStringWithOperatorId(): String = {
    s"""
       |$formattedNodeName
       |${ExplainUtils.generateFieldString("Input", child.output)}
       |Condition : $condition
       |${ExplainUtils.generateFieldString("Results", resultExpressions)}
       |${ExplainUtils.generateFieldString("Varka", rowFilter.fusionLines)}
       |""".stripMargin
  }

  override protected def withNewChildInternal(newChild: SparkPlan): VarkaFilterCountExec =
    copy(child = newChild)

  override protected def doExecute(): RDD[InternalRow] = {
    val batches = child.executeColumnar()
    // One row a partition is one row for the whole child only over one partition, which is what
    // the planner gives a node that requires AllTuples. A child of no partition gives no row, as
    // the aggregate this node stands for would.
    assert(mode == Partial || batches.getNumPartitions <= 1,
      s"a Complete count reads one partition, not ${batches.getNumPartitions}")
    val evaluatorFactory = new VarkaFilterCountEvaluatorFactory(
      condition,
      child.output,
      conf.varkaClassDumpDirectory,
      longMetric("numOutputRows"),
      longMetric("numInputBatches"),
      longMetric("numCountedRows"),
      VarkaExecMetrics.fromNode(metrics.getOrElse(_, null)),
      sessionEmit,
      conf.varkaWarmupEnabled,
      Some(rowFilter.fallbackCondition),
      VarkaColumnarRule.readsArrowCache(child),
      rowFilter.fallbackEliminatesSubexpressions)
    if (conf.usePartitionEvaluator) {
      batches.mapPartitionsWithEvaluator(evaluatorFactory)
    } else {
      batches.mapPartitionsWithIndexInternal { (index, partition) =>
        evaluatorFactory.createEvaluator().eval(index, partition)
      }
    }
  }
}

private[sql] class VarkaFilterCountEvaluatorFactory(
    condition: Expression,
    childOutput: Seq[Attribute],
    classDumpDirectory: Option[String],
    numOutputRows: SQLMetric,
    numInputBatches: SQLMetric,
    numCountedRows: SQLMetric,
    varkaMetrics: VarkaExecMetrics,
    sessionEmit: VarkaSessionEmit,
    warmupEnabled: Boolean,
    wholeCondition: Option[Expression],
    readsArrowCache: Boolean,
    fallbackEliminates: Boolean)
    extends PartitionEvaluatorFactory[ColumnarBatch, InternalRow] {

  override def createEvaluator(): PartitionEvaluator[ColumnarBatch, InternalRow] =
    new PartitionCountEvaluator

  private class PartitionCountEvaluator
      extends PartitionEvaluator[ColumnarBatch, InternalRow] {

    // The kernel half is the filter's own; nothing is compacted, so the off-heap flag is moot,
    // as on the row filter node.
    private val kernels = new VarkaFilterEvaluator(
      condition, childOutput, false, "FilterCount", classDumpDirectory, varkaMetrics,
      sessionEmit, warmupEnabled, readsArrowCache)

    // Lazy: a task the kernel serves end to end never pays the Janino compile.
    private lazy val fallbackPredicate: BasePredicate = {
      val predicate = VarkaFallbackPredicate.create(BindReferences.bindReference(
        wholeCondition.getOrElse(condition), AttributeSeq(childOutput)), fallbackEliminates)
      predicate.initialize(partitionIdx)
      predicate
    }
    private var partitionIdx: Int = 0

    override def eval(
        partitionIndex: Int,
        inputs: Iterator[ColumnarBatch]*): Iterator[InternalRow] = {
      assert(inputs.length == 1)
      partitionIdx = partitionIndex
      val batches = inputs.head
      // One row for the partition whatever it holds, as an aggregate with no grouping gives in
      // either mode: an empty partition's count is 0.
      new Iterator[InternalRow] {
        private var done = false

        override def hasNext: Boolean = !done

        override def next(): InternalRow = {
          if (done) {
            throw new NoSuchElementException("next on an exhausted count iterator")
          }
          done = true
          var total = 0L
          while (batches.hasNext) {
            val input = batches.next()
            numInputBatches += 1
            total += countBatch(input)
          }
          numCountedRows += total
          numOutputRows += 1
          // One BIGINT that is never null: 8 bytes of null bits and the value.
          val row = UnsafeRow.createFromByteArray(16, 1)
          row.setLong(0, total)
          row
        }
      }
    }

    // The batch's count from whichever path answers it. The kernel path adds nothing itself: a
    // batch it fails or declines part-way is counted once, by the fallback.
    private def countBatch(input: ColumnarBatch): Long = {
      kernels.serveBatch[java.lang.Long](input,
        () => {
          val selected = kernels.filterMask(input).count.toLong
          VarkaExecMetrics.inc(varkaMetrics.varkaBatches)
          Long.box(selected)
        },
        () => Long.box(fallbackCount(input))).longValue
    }

    private def fallbackCount(input: ColumnarBatch): Long = {
      val rows = kernels.inputRows(input)
      var selected = 0L
      while (rows.hasNext) {
        if (fallbackPredicate.eval(rows.next())) {
          selected += 1
        }
      }
      selected
    }
  }
}
