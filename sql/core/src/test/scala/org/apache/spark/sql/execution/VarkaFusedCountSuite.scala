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
import org.apache.spark.sql.catalyst.expressions.aggregate.{AggregateMode, Complete, Partial}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.execution.aggregate.BaseAggregateExec
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.LongType

/**
 * The fused count through SQL: plans and answers against the session with Varka off.
 * [[VarkaSharedSessions]] gives the two sessions - `spark` without Varka and `varkaSpark` with
 * it - over one Arrow-cached context.
 */
class VarkaFusedCountSuite extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {

  private val key = SQLConf.VARKA_FUSED_COUNT_ENABLED.key
  private val P = "d < DATE'2020-06-01'"
  private val Q = s"SELECT count(*) AS c FROM varka_dates_big WHERE $P"

  private def cacheBoth(numRows: Int, parts: Int = 1): Unit =
    Seq(spark, varkaSpark).foreach(cacheDatesBig(_, numRows, parts))

  /** Runs `body` with the fused count on in the Varka session. */
  private def withFusedCount[T](body: => T): T = {
    val saved = varkaSpark.conf.getOption(key)
    varkaSpark.conf.set(key, "true")
    try body finally saved match {
      case Some(v) => varkaSpark.conf.set(key, v)
      case None => varkaSpark.conf.unset(key)
    }
  }

  /** `query` on both sessions, the fused count on: equal answers, and the node or not. */
  private def counted(query: String, expectNode: Boolean): SparkPlan = withFusedCount {
    val actual = varkaSpark.sql(query)
    checkAnswer(actual, spark.sql(query).collect().toSeq)
    val plan = actual.queryExecution.executedPlan
    val node = collectFirst(plan) { case c: VarkaFilterCountExec => c }
    assert(node.isDefined === expectNode, plan.treeString)
    plan
  }

  private def metric(plan: SparkPlan, name: String): Long =
    collectFirst(plan) { case c: VarkaFilterCountExec => c.metrics(name).value }.get

  /** Whether, with the switch off, the Varka session plans `query` over the row filter node. */
  private def fusedToday(query: String): Boolean =
    collectFirst(varkaSpark.sql(query).queryExecution.executedPlan) {
      case f: VarkaFilterColumnarToRowExec => f
    }.isDefined

  /** The partitions of the cached fixture, which is what the count node emits a row for. */
  private def partitions: Int = varkaSpark.table("varka_dates_big").rdd.getNumPartitions

  /**
   * The rows of `cacheDatesBig` as a view of exactly one partition, on both sessions:
   * `coalesce(1)` declares a single partition and gives one also for no rows, so Spark plans no
   * exchange under the count and merges its two aggregates into one.
   */
  private def cacheOne(numRows: Int): Unit = Seq(spark, varkaSpark).foreach { session =>
    val rows = (0 until numRows).map { i =>
      val d = if (i % 17 == 0) null
      else java.sql.Date.valueOf(java.time.LocalDate.of(2020, 1, 1).plusDays(i % 365))
      (d, i)
    }
    session.createDataFrame(rows).toDF("d", "i").coalesce(1)
      .createOrReplaceTempView("varka_dates_big")
    session.catalog.cacheTable("varka_dates_big")
  }

  /** The mode of the count node in `plan`. */
  private def mode(plan: SparkPlan): AggregateMode =
    collectFirst(plan) { case c: VarkaFilterCountExec => c.mode }.get

  test("with the switch off, a counted fused filter is a partial aggregate over an empty " +
      "projection over the row filter node") {
    cacheBoth(1024, parts = 4)
    // The switch defaults to false, so the session reads that default: off.
    assert(varkaSpark.conf.get(key) === "false")
    val plan = varkaSpark.sql(Q).queryExecution.executedPlan
    assert(collectFirst(plan) { case c: VarkaFilterCountExec => c }.isEmpty, plan.treeString)
    val partial = collectFirst(plan) {
      case a: BaseAggregateExec if a.aggregateExpressions.exists(_.mode == Partial) => a
    }.getOrElse(fail(plan.treeString))
    // The executed plan is the rule's result after CollapseCodegenStages wrapped it: the
    // aggregate and the projection are compiled together, and the row filter node, which is not
    // compiled, sits under an InputAdapter. The rule itself sees no such wrapper.
    partial.child match {
      case ProjectExec(Seq(), InputAdapter(_: VarkaFilterColumnarToRowExec)) =>
      case ProjectExec(Seq(), _: VarkaFilterColumnarToRowExec) =>
      case _ => fail("not the shape VARKA-651.md 3 (F8) plans for:\n" + plan.treeString)
    }
  }

  test("with the switch off, one partition plans one Complete aggregate over the same " +
      "shape") {
    // The shape this test asserts is the one Spark's merge rule makes of the two aggregates;
    // pin the rule on, so a changed default shows as itself rather than as a plan regression.
    withBothConf(SQLConf.COMBINE_ADJACENT_AGGREGATION_ENABLED.key, "true") {
      cacheOne(1024)
      // The switch defaults to false, so the session reads that default: off.
      assert(varkaSpark.conf.get(key) === "false")
      assert(partitions === 1)
      val plan = varkaSpark.sql(Q).queryExecution.executedPlan
      val aggregates = collect(plan) { case a: BaseAggregateExec => a }
      assert(aggregates.size === 1, plan.treeString)
      val agg = aggregates.head
      assert(agg.aggregateExpressions.map(_.mode) === Seq(Complete), plan.treeString)
      assert(agg.requiredChildDistributionExpressions === Some(Nil), plan.treeString)
      assert(agg.initialInputBufferOffset === 0 && agg.aggregateAttributes.size === 1)
      val count = agg.aggregateAttributes.head
      assert(count.dataType === LongType && !count.nullable)
      assert(agg.resultExpressions.forall(_.references.forall(_.exprId == count.exprId)))
      agg.child match {
        case ProjectExec(Seq(), InputAdapter(_: VarkaFilterColumnarToRowExec)) =>
        case ProjectExec(Seq(), _: VarkaFilterColumnarToRowExec) =>
        case _ => fail("not the shape VARKA-651.md 3 (F8, F10) plans for:\n" + plan.treeString)
      }
    }
  }

  test("with the switch on, the count node answers as Spark does") {
    cacheBoth(1024, parts = 4)
    val plan = counted(Q, expectNode = true)
    assert(mode(plan) === Partial)
    assert(metric(plan, "numVarkaBatches") > 0)
    assert(metric(plan, "numOutputRows") === partitions)
    assert(metric(plan, "numCountedRows") === spark.sql(Q).head().getLong(0))
  }
}
