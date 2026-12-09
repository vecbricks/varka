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

import org.apache.spark.sql.QueryTest
import org.apache.spark.sql.catalyst.expressions.{Add, Alias, Attribute, AttributeReference, Expression, GreaterThan, LessThan, Literal, NamedExpression}
import org.apache.spark.sql.catalyst.expressions.aggregate.{AggregateExpression, Complete, Count, Final, Partial}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.catalyst.plans.physical.{AllTuples, UnspecifiedDistribution}
import org.apache.spark.sql.execution.aggregate.HashAggregateExec
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.test.SharedSparkSession
import org.apache.spark.sql.types.{DateType, IntegerType, LongType}

/**
 * Tests of [[VarkaFilterCountExec]] over hand-built batches, in both its modes, and of the
 * `VarkaColumnarRule` arm that plants it on a partial `count(*)` over the row filter node.
 * The batch scaffolding - `BatchSpec`, `TestColumnarBatchPlan` - is shared with
 * [[VarkaColumnarToRowExecSuite]].
 */
class VarkaFilterCountExecSuite extends QueryTest with SharedSparkSession with VarkaTestWatchdog {

  private val attrD = AttributeReference("d", DateType)()
  private val intAttr = AttributeReference("i", IntegerType)()

  /** `d < DATE(epoch day 10)`: the workhorse predicate of these tests. */
  private def dLess10: Expression = LessThan(attrD, Literal(10, DateType))

  private val countAttr = AttributeReference("count", LongType, nullable = false)()

  private def counts(specs: Seq[BatchSpec]): (VarkaFilterCountExec, Seq[Long]) = {
    val node = VarkaFilterCountExec(dLess10, Seq(countAttr),
      TestColumnarBatchPlan(specs, Seq(attrD)))
    (node, node.execute().map(_.getLong(0)).collect().toSeq)
  }

  private def metric(node: VarkaFilterCountExec, name: String): Long =
    node.metrics(name).value

  test("one row a partition, counting the true rows and no NULL") {
    val (node, rows) = counts(Seq(
      BatchSpec("arrow", Seq(Seq(Int.box(1), null, Int.box(9), Int.box(10), Int.box(42)))),
      BatchSpec("arrow", Seq(Seq(Int.box(3), Int.box(4))))))
    assert(rows === Seq(2L, 2L))
    assert(metric(node, "numCountedRows") === 4)
    assert(metric(node, "numOutputRows") === 2)
    assert(metric(node, "numVarkaBatches") === 2)
  }

  test("all selected, none selected and one row") {
    val (_, rows) = counts(Seq(
      BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(2), Int.box(3)))),
      BatchSpec("arrow", Seq(Seq(Int.box(50), Int.box(60)))),
      BatchSpec("arrow", Seq(Seq(Int.box(5)))),
      BatchSpec("arrow", Seq(Seq(Int.box(77))))))
    assert(rows === Seq(3L, 0L, 1L, 0L))
  }

  test("a batch of no rows counts 0 and records no fallback") {
    val (node, rows) = counts(Seq(BatchSpec("arrow", Seq(Seq[java.lang.Integer]()))))
    assert(rows === Seq(0L))
    assert(metric(node, "numFallbackBatchesNonArrow") === 0)
    assert(metric(node, "numFallbackBatchesKernel") === 0)
    assert(metric(node, "numFallbackBatchesRowPath") === 0)
    assert(metric(node, "numFallbackBatchesDeclined") === 0)
  }

  test("a batch that is not Arrow is counted by the row path") {
    val (node, rows) = counts(Seq(
      BatchSpec("onheap", Seq(Seq(Int.box(1), null, Int.box(50))))))
    assert(rows === Seq(1L))
    assert(metric(node, "numFallbackBatchesNonArrow") === 1)
    assert(metric(node, "numVarkaBatches") === 0)
  }

  test("a declined batch is counted once, by the row path") {
    VarkaColumnarToRowExec.setDeclineKernelForTesting(true)
    try {
      val (node, rows) = counts(
        Seq(BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(2), Int.box(50))))))
      assert(rows === Seq(2L))
      assert(metric(node, "numFallbackBatchesDeclined") === 1)
      assert(metric(node, "numVarkaBatches") === 0)
    } finally {
      VarkaColumnarToRowExec.setDeclineKernelForTesting(false)
    }
  }

  test("a failed kernel is counted once, by the row path") {
    VarkaColumnarToRowExec.setFailKernelForTesting(true)
    try {
      val (node, rows) = counts(
        Seq(BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(2), Int.box(50))))))
      assert(rows === Seq(2L))
      assert(metric(node, "numFallbackBatchesKernel") === 1)
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
    }
  }

  test("65 and 129 rows count across the last word's mask") {
    def counted(n: Int): Long = {
      val values = (0 until n).map(r => r % 20)
      val (_, rows) = counts(
        Seq(BatchSpec("arrow", Seq(values.map(v => Int.box(v))))))
      assert(rows.size === 1)
      assert(rows.head === values.count(_ < 10).toLong, s"$n rows")
      rows.head
    }
    counted(65)
    counted(129)
  }

  test("the output is the aggregate's attribute and nothing is a missing input") {
    val (node, _) = counts(Seq(
      BatchSpec("arrow", Seq(Seq(Int.box(1), null, Int.box(9), Int.box(10), Int.box(42)))),
      BatchSpec("arrow", Seq(Seq(Int.box(3), Int.box(4))))))
    assert(node.output === Seq(countAttr))
    assert(node.missingInput.isEmpty)
    assert(node.outputPartitioning === node.child.outputPartitioning)
    assert(node.outputOrdering.isEmpty)
  }

  // A partial aggregate built as `AggUtils` builds it, for the rule's match.
  private def partialCount(child: SparkPlan, function: Count = Count(Literal(1)),
      grouping: Seq[NamedExpression] = Nil, distinct: Boolean = false,
      filter: Option[Expression] = None): HashAggregateExec = {
    val ae = AggregateExpression(function, Partial, distinct, filter)
    HashAggregateExec(
      requiredChildDistributionExpressions = None,
      isStreaming = false,
      numShufflePartitions = None,
      groupingExpressions = grouping,
      aggregateExpressions = Seq(ae),
      aggregateAttributes = function.aggBufferAttributes,
      initialInputBufferOffset = 0,
      resultExpressions = grouping.map(_.toAttribute) ++ function.inputAggBufferAttributes,
      child = child)
  }

  // The merged aggregate, as `CombineAdjacentAggregation` leaves it: the partial aggregate's
  // expressions in `Complete` mode, the final aggregate's result attribute and expressions.
  private def completeCount(child: SparkPlan, function: Count = Count(Literal(1)),
      grouping: Seq[NamedExpression] = Nil, distinct: Boolean = false,
      filter: Option[Expression] = None,
      required: Option[Seq[Expression]] = Some(Nil),
      result: Attribute => NamedExpression = a => Alias(a, "c")()): HashAggregateExec = {
    val ae = AggregateExpression(function, Complete, distinct, filter)
    HashAggregateExec(
      requiredChildDistributionExpressions = required,
      isStreaming = false,
      numShufflePartitions = None,
      groupingExpressions = grouping,
      aggregateExpressions = Seq(ae),
      aggregateAttributes = Seq(ae.resultAttribute),
      initialInputBufferOffset = 0,
      resultExpressions = grouping.map(_.toAttribute) :+ result(ae.resultAttribute),
      child = child)
  }

  /** Applies the rule with the two switches set; `enabled` is the fused count's value. */
  private def plant(plan: SparkPlan, enabled: String = "true"): SparkPlan =
    withSQLConf(
      SQLConf.VARKA_ENABLED.key -> "true",
      SQLConf.VARKA_FUSED_COUNT_ENABLED.key -> enabled) {
      VarkaColumnarRule.postColumnarTransitions(plan)
    }

  private def assertUnchanged(result: SparkPlan): Unit = {
    assert(result.isInstanceOf[HashAggregateExec], result.treeString)
    assert(result.collectFirst { case c: VarkaFilterCountExec => c }.isEmpty, result.treeString)
  }

  private def countNode(result: SparkPlan): VarkaFilterCountExec = result match {
    case c: VarkaFilterCountExec => c
    case other => fail(s"expected a VarkaFilterCountExec, got:\n${other.treeString}")
  }

  test("the rule plants the node only on a partial count(*) over the row filter node") {
    val scan = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(50)), Seq(Int.box(7), Int.box(8))))),
      Seq(attrD, intAttr))
    val rowFilter = VarkaFilterColumnarToRowExec(dLess10, scan)

    // The node in place of the aggregate, over the filter's own child.
    val agg = partialCount(rowFilter)
    val planted = countNode(plant(agg))
    assert(planted.child === scan)
    assert(planted.output === agg.output)
    assert(planted.execute().map(_.getLong(0)).collect().toSeq === Seq(1L))

    // The same under the empty projection Spark plans between the filter and the aggregate.
    assert(countNode(plant(partialCount(ProjectExec(Seq(), rowFilter)))).child === scan)

    // A narrowing row filter matches too: the count reads no column it narrows.
    assert(countNode(plant(partialCount(rowFilter.copy(narrowing = Some(Seq(attrD)))))).child
      === scan)

    // The fallback's condition and the emit settings are carried from the row filter node: a
    // non-folding condition evaluates as Spark's filter would on a batch the kernel declines.
    val withWhole = rowFilter.copy(wholeCondition = Some(dLess10))
    val plantedWhole = countNode(plant(partialCount(withWhole)))
    assert(plantedWhole.wholeCondition === Some(dLess10))
    assert(plantedWhole.sessionEmit === withWhole.sessionEmit)

    // Everything the match refuses.
    assertUnchanged(plant(partialCount(rowFilter, function = Count(intAttr))))
    assertUnchanged(plant(partialCount(rowFilter,
      function = Count(Literal(null, IntegerType)))))
    assertUnchanged(plant(partialCount(rowFilter, grouping = Seq(attrD))))
    assertUnchanged(plant(partialCount(rowFilter, distinct = true)))
    assertUnchanged(plant(partialCount(rowFilter,
      filter = Some(GreaterThan(intAttr, Literal(3))))))
    assertUnchanged(plant(partialCount(ProjectExec(
      Seq(Alias(Add(intAttr, Literal(1)), "j")()), rowFilter))))
    assertUnchanged(plant(partialCount(FilterExec(GreaterThan(intAttr, Literal(3)), rowFilter))))
    assertUnchanged(plant(partialCount(scan)))
    assertUnchanged(plant(partialCount(rowFilter), enabled = "false"))
  }

  test("a Complete count is one row for a child of one partition, and asks for all tuples") {
    val one = VarkaFilterCountExec(dLess10, Seq(countAttr),
      TestColumnarBatchPlan(Seq(
        BatchSpec("arrow", Seq(Seq(Int.box(1), null, Int.box(9), Int.box(10), Int.box(42))))),
        Seq(attrD)),
      Complete)
    assert(one.execute().map(_.getLong(0)).collect().toSeq === Seq(2L))
    assert(metric(one, "numOutputRows") === 1)
    assert(one.requiredChildDistribution === Seq(AllTuples))

    // An empty child still gives its one row, holding 0.
    val empty = VarkaFilterCountExec(dLess10, Seq(countAttr),
      TestColumnarBatchPlan(Seq(BatchSpec("arrow", Seq(Seq[java.lang.Integer]()))), Seq(attrD)),
      Complete)
    assert(empty.execute().map(_.getLong(0)).collect().toSeq === Seq(0L))
    assert(metric(empty, "numOutputRows") === 1)

    // The default mode is the partial phase, which asks nothing of its child.
    val (partialNode, _) = counts(Seq(
      BatchSpec("arrow", Seq(Seq(Int.box(1), null, Int.box(9), Int.box(10), Int.box(42))))))
    assert(partialNode.requiredChildDistribution === Seq(UnspecifiedDistribution))
    assert(partialNode.mode === Partial)
  }

  test("a Complete count over two partitions fails on the driver, and no other mode is built") {
    val scan = TestColumnarBatchPlan(Seq(
      BatchSpec("arrow", Seq(Seq(Int.box(1), null, Int.box(9), Int.box(10), Int.box(42)))),
      BatchSpec("arrow", Seq(Seq(Int.box(3), Int.box(4))))), Seq(attrD))
    val node = VarkaFilterCountExec(dLess10, Seq(countAttr), scan, Complete)
    val error = intercept[AssertionError] { node.execute() }
    assert(error.getMessage.contains("one partition, not 2"))
    intercept[IllegalArgumentException] {
      VarkaFilterCountExec(dLess10, Seq(countAttr), scan, Final)
    }
  }

  private def plantedComplete(result: SparkPlan): (ProjectExec, VarkaFilterCountExec) =
    result match {
      case project @ ProjectExec(_, node: VarkaFilterCountExec) => (project, node)
      case other =>
        fail(s"expected a ProjectExec over a VarkaFilterCountExec, got:\n${other.treeString}")
    }

  test("the rule plants the node under the result projection on a Complete count(*) over the " +
      "row filter node") {
    val scan = TestColumnarBatchPlan(
      Seq(BatchSpec("arrow", Seq(Seq(Int.box(1), Int.box(50)), Seq(Int.box(7), Int.box(8))))),
      Seq(attrD, intAttr))
    val rowFilter = VarkaFilterColumnarToRowExec(dLess10, scan)

    // The merged aggregate in place of both: a result projection over the count node, whose one
    // row is the count.
    val agg = completeCount(rowFilter)
    val (project, node) = plantedComplete(plant(agg))
    assert(project.projectList === agg.resultExpressions)
    assert(node.mode === Complete)
    assert(node.child === scan)
    assert(node.output === agg.aggregateAttributes)
    assert(project.output === agg.output)
    assert(project.execute().map(_.getLong(0)).collect().toSeq === Seq(1L))

    // The empty projection Spark plans between the filter and the aggregate is looked through.
    val (viaEmpty, emptyNode) =
      plantedComplete(plant(completeCount(ProjectExec(Seq(), rowFilter))))
    assert(emptyNode.child === scan)
    assert(viaEmpty.execute().map(_.getLong(0)).collect().toSeq === Seq(1L))

    // The arithmetic of the result expressions runs in the projection over the node's one row.
    val (plusOne, _) = plantedComplete(plant(completeCount(rowFilter,
      result = a => Alias(Add(a, Literal(1L)), "c")())))
    assert(plusOne.execute().map(_.getLong(0)).collect().toSeq === Seq(2L))

    // The fallback's condition and the emit settings are carried from the row filter node, as
    // in Partial mode; a narrowing row filter matches too, since the count reads no column.
    val withWhole = rowFilter.copy(wholeCondition = Some(dLess10))
    val plantedWhole = plantedComplete(plant(completeCount(withWhole)))._2
    assert(plantedWhole.wholeCondition === Some(dLess10))
    assert(plantedWhole.sessionEmit === withWhole.sessionEmit)
    val narrowed = plantedComplete(
      plant(completeCount(rowFilter.copy(narrowing = Some(Seq(attrD))))))._2
    assert(narrowed.child === scan)

    // Everything the match refuses.
    assertUnchanged(plant(completeCount(rowFilter, function = Count(intAttr))))
    val nullCount = completeCount(rowFilter, function = Count(Literal(null, IntegerType)))
    assertUnchanged(plant(nullCount))
    // The literal guard is load-bearing: the node the arm would plant for `count(NULL)` counts
    // the filter's one selected row, where the aggregate it would stand for counts no row.
    assert(VarkaFilterCountExec(dLess10, Seq(countAttr), scan, Complete).execute()
      .map(_.getLong(0)).collect().toSeq === Seq(1L))
    assert(nullCount.execute().map(_.getLong(0)).collect().toSeq === Seq(0L))
    assertUnchanged(plant(completeCount(rowFilter, grouping = Seq(attrD))))
    assertUnchanged(plant(completeCount(rowFilter, distinct = true)))
    assertUnchanged(plant(completeCount(rowFilter,
      filter = Some(GreaterThan(intAttr, Literal(3))))))
    assertUnchanged(plant(completeCount(rowFilter, required = None)))
    assertUnchanged(plant(completeCount(rowFilter, required = Some(Seq(attrD)))))
    assertUnchanged(plant(completeCount(rowFilter, result = _ => Alias(attrD, "c")())))
    assertUnchanged(plant(completeCount(
      FilterExec(GreaterThan(intAttr, Literal(3)), rowFilter))))
    assertUnchanged(plant(completeCount(scan)))
    assertUnchanged(plant(completeCount(rowFilter), enabled = "false"))
  }
}
