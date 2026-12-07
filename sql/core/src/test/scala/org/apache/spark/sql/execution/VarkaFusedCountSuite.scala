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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaKernelWarmup,
  VarkaShapeCache, VarkaTestWatchdog}
import org.apache.spark.sql.execution.aggregate.BaseAggregateExec
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.LongType

/**
 * The fused count through SQL: plans and answers against the session with Varka off.
 * [[VarkaSharedSessions]] gives the two sessions - `spark` without Varka and `varkaSpark` with
 * it - over one Arrow-cached context.
 */
// varka-session-lint: allow the fused count is held to Spark's answers through the real planner,
// in both modes and every fallback path, which no expression harness plans or runs
class VarkaFusedCountSuite extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {

  private val key = SQLConf.VARKA_FUSED_COUNT_ENABLED.key
  private val combineKey = SQLConf.COMBINE_ADJACENT_AGGREGATION_ENABLED.key
  private val P = "d < DATE'2020-06-01'"
  private val Q = s"SELECT count(*) AS c FROM varka_dates_big WHERE $P"

  /** `count(*)` over every row of the fixture, whose one-row table it still answers. */
  private val R = "SELECT count(*) FROM varka_dates_big WHERE i >= 0"

  /**
   * The counted queries the node must not replace, in either mode.
   *
   * `count(d)` rather than `count(i)`: `i` is non-nullable in the fixture, so Spark's
   * `NullPropagation` rewrites `count(i)` to `count(1)`, a count of rows that the node may
   * serve. `d` is nullable, so its `count` stays a count of the column's non-null values.
   * `md5` is a filter no family fuses, so its conjunct keeps a Spark `FilterExec` between the
   * aggregate and the row filter node; `pow` in a predicate does fuse, so it would not.
   */
  private val UNMATCHED = Seq(
    "SELECT count(d) FROM varka_dates_big WHERE d < DATE'2020-06-01'",
    "SELECT count(DISTINCT i) FROM varka_dates_big WHERE d < DATE'2020-06-01'",
    "SELECT d, count(*) FROM varka_dates_big WHERE d < DATE'2020-06-01' GROUP BY d",
    "SELECT count(*), max(i) FROM varka_dates_big WHERE d < DATE'2020-06-01'",
    "SELECT count(*) FILTER (WHERE i > 3) FROM varka_dates_big WHERE d < DATE'2020-06-01'",
    "SELECT count(*) FROM varka_dates_big",
    "SELECT count(*) FROM varka_dates_big WHERE md5(cast(i as string)) = 'x'",
    "SELECT count(*) FROM (SELECT * FROM varka_dates_big WHERE d < DATE'2020-06-01' LIMIT 10)")

  private def cacheBoth(numRows: Int, parts: Int = 1): Unit =
    Seq(spark, varkaSpark).foreach(cacheDatesBig(_, numRows, parts))

  /** Runs `body` with the fused count on in the Varka session. */
  private def withFusedCount[T](body: => T): T = {
    // `getOption` answers the registered default when nothing set the key; `contains` tells
    // whether a value was set, so an unset key stays unset.
    val saved = if (varkaSpark.conf.contains(key)) Some(varkaSpark.conf.get(key)) else None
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
    withBothConf(key, "false") {
      collectFirst(varkaSpark.sql(query).queryExecution.executedPlan) {
        case f: VarkaFilterColumnarToRowExec => f
      }.isDefined
    }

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

  /** The messages of `t` and its causes, joined, so an error class a query raises is found. */
  private def causes(t: Throwable): String =
    Iterator.iterate(t)(_.getCause).takeWhile(_ != null)
      .flatMap(e => Option(e.getMessage)).mkString(" | ")

  test("with the switch set false, a counted fused filter is a partial aggregate over an " +
      "empty projection over the row filter node") {
    withBothConf(key, "false") {
      cacheBoth(1024, parts = 4)
      val plan = varkaSpark.sql(Q).queryExecution.executedPlan
      assert(collectFirst(plan) { case c: VarkaFilterCountExec => c }.isEmpty, plan.treeString)
      val partial = collectFirst(plan) {
        case a: BaseAggregateExec if a.aggregateExpressions.exists(_.mode == Partial) => a
      }.getOrElse(fail(plan.treeString))
      // The executed plan is the rule's result after CollapseCodegenStages wrapped it: the
      // aggregate and the projection are compiled together, and the row filter node, which is
      // not compiled, sits under an InputAdapter. The rule itself sees no such wrapper.
      partial.child match {
        case ProjectExec(Seq(), InputAdapter(_: VarkaFilterColumnarToRowExec)) =>
        case ProjectExec(Seq(), _: VarkaFilterColumnarToRowExec) =>
        case _ => fail("not the shape VARKA-651.md 3 (F8) plans for:\n" + plan.treeString)
      }
    }
  }

  test("with the switch set false, one partition plans one Complete aggregate over the same " +
      "shape") {
    // The shape this test asserts is the one Spark's merge rule makes of the two aggregates;
    // pin the rule on, so a changed default shows as itself rather than as a plan regression.
    withBothConf(SQLConf.COMBINE_ADJACENT_AGGREGATION_ENABLED.key, "true") {
      withBothConf(key, "false") {
        cacheOne(1024)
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
  }

  test("with no setting, the count node is planned") {
    // Read the session's own default rather than any value a helper might have left: unset the
    // switch and check it has none.
    val saved = if (varkaSpark.conf.contains(key)) Some(varkaSpark.conf.get(key)) else None
    varkaSpark.conf.unset(key)
    try {
      assert(!varkaSpark.conf.contains(key), "the switch has a value set")
      def check(): Unit = {
        val plan = varkaSpark.sql(Q).queryExecution.executedPlan
        assert(collectFirst(plan) { case c: VarkaFilterCountExec => c }.isDefined,
          plan.treeString)
        checkAnswer(varkaSpark.sql(Q), spark.sql(Q).collect().toSeq)
      }
      cacheOne(1024)
      check()
      cacheBoth(1024, parts = 4)
      check()
    } finally saved.foreach(varkaSpark.conf.set(key, _))
  }

  test("with the switch on, the count node answers as Spark does") {
    cacheBoth(1024, parts = 4)
    val plan = counted(Q, expectNode = true)
    assert(mode(plan) === Partial)
    assert(metric(plan, "numVarkaBatches") > 0)
    assert(metric(plan, "numOutputRows") === partitions)
    assert(metric(plan, "numCountedRows") === spark.sql(Q).head().getLong(0))
  }

  test("one partition plans the node in Complete mode and answers as Spark does") {
    cacheOne(1024)
    val plan = counted(Q, expectNode = true)
    assert(mode(plan) === Complete, plan.treeString)
    assert(collect(plan) { case a: BaseAggregateExec => a }.isEmpty, plan.treeString)
    assert(metric(plan, "numOutputRows") === 1)
    assert(metric(plan, "numCountedRows") === spark.sql(Q).head().getLong(0))
    assert(metric(plan, "numVarkaBatches") > 0)
  }

  test("an empty table and one row, in one partition") {
    cacheOne(0)
    val empty = counted(Q, expectNode = true)
    assert(mode(empty) === Complete, empty.treeString)
    assert(spark.sql(Q).head().getLong(0) === 0L)

    cacheOne(1)
    val oneRow = counted(R, expectNode = true)
    assert(mode(oneRow) === Complete, oneRow.treeString)
    assert(spark.sql(R).head().getLong(0) === 1L)
    // The one row's `d` is null, so the predicate selects none of it.
    val none = counted(Q, expectNode = true)
    assert(mode(none) === Complete, none.treeString)
    assert(spark.sql(Q).head().getLong(0) === 0L)
  }

  test("the answer is the same with Spark's merge rule on and off, and adaptive execution on " +
      "and off") {
    cacheOne(1024)
    val onePart = for (combine <- Seq("true", "false"); aqe <- Seq("true", "false")) yield {
      withBothConf(combineKey, combine) {
        withBothConf(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key, aqe) {
          val plan = counted(Q, expectNode = true)
          // One partition, so Spark's merge rule has no exchange to stop it; with the rule off
          // the two aggregates stay, and the node stands for the partial one.
          assert(mode(plan) === (if (combine == "true") Complete else Partial), plan.treeString)
          varkaSpark.sql(Q).head().getLong(0)
        }
      }
    }
    cacheBoth(1024, parts = 4)
    val manyPart = for (combine <- Seq("true", "false"); aqe <- Seq("true", "false")) yield {
      withBothConf(combineKey, combine) {
        withBothConf(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key, aqe) {
          val plan = counted(Q, expectNode = true)
          // The shuffle stops the merge, so the node stands for the partial aggregate.
          assert(mode(plan) === Partial, plan.treeString)
          varkaSpark.sql(Q).head().getLong(0)
        }
      }
    }
    assert((onePart ++ manyPart).distinct === Seq(spark.sql(Q).head().getLong(0)))
  }

  test("a HAVING, an alias, count(1) and arithmetic over the count keep the node in Complete " +
      "mode") {
    cacheOne(1024)
    val queries = Seq(
      Q + " HAVING c > 0",
      Q + " HAVING c < 0",
      s"SELECT count(1) FROM varka_dates_big WHERE $P",
      s"SELECT 4 * count(*) / 1024 FROM varka_dates_big WHERE $P",
      s"SELECT count(*) + 1 FROM varka_dates_big WHERE $P")
    queries.foreach { query =>
      val plan = counted(query, expectNode = true)
      assert(mode(plan) === Complete, plan.treeString)
    }
  }

  test("in one partition, what does not match plans as today") {
    cacheOne(1024)
    UNMATCHED.foreach(query => counted(query, expectNode = false))
  }

  test("the fused count answers as Spark does, in both ANSI modes, with nulls and without") {
    cacheBoth(1024, parts = 4)
    // `d` has nulls and `i` has none, so both the no-nulls and the nulls path are counted.
    val queries = Seq(Q, s"SELECT count(*) FROM varka_dates_big WHERE i < 600")
    for (ansi <- Seq(true, false)) {
      withAnsi(ansi) {
        queries.foreach { query =>
          val plan = counted(query, expectNode = true)
          assert(metric(plan, "numVarkaBatches") > 0, plan.treeString)
          assert(metric(plan, "numCountedRows") === spark.sql(query).head().getLong(0),
            plan.treeString)
        }
      }
    }
  }

  test("nothing selected and everything selected") {
    cacheBoth(1024, parts = 4)
    val none = "SELECT count(*) FROM varka_dates_big WHERE d < DATE'1900-01-01'"
    val all = "SELECT count(*) FROM varka_dates_big WHERE d > DATE'1900-01-01'"
    val nonePlan = counted(none, expectNode = true)
    assert(spark.sql(none).head().getLong(0) === 0L)
    assert(metric(nonePlan, "numCountedRows") === 0L, nonePlan.treeString)
    val allPlan = counted(all, expectNode = true)
    assert(metric(allPlan, "numCountedRows") === spark.sql(all).head().getLong(0),
      allPlan.treeString)
  }

  test("an empty partition gives its row, as the partial aggregate does") {
    // Five rows over eight partitions leaves at least three empty; each still emits its row.
    cacheBoth(5, parts = 8)
    val plan = counted(Q, expectNode = true)
    assert(partitions === 8, plan.treeString)
    assert(metric(plan, "numOutputRows") === partitions, plan.treeString)
    assert(spark.sql(Q).head().getLong(0) === 4L, plan.treeString)
  }

  test("a HAVING, count(1) and arithmetic over the count keep the node, above a shuffle") {
    cacheBoth(1024, parts = 4)
    val queries = Seq(
      Q + " HAVING c > 0",
      s"SELECT count(1) FROM varka_dates_big WHERE $P",
      s"SELECT 4 * count(*) / 1024 FROM varka_dates_big WHERE $P")
    queries.foreach(query => counted(query, expectNode = true))
  }

  test("what does not match plans as today, above a shuffle") {
    cacheBoth(1024, parts = 4)
    UNMATCHED.foreach(query => counted(query, expectNode = false))
    // No plan is asserted for this one: whichever conjunct the rule fuses, the answer is the
    // row engine's, and the test holds that alone here.
    val andPow = s"SELECT count(*) FROM varka_dates_big WHERE $P AND pow(i, 2.0D) > 5.0D"
    withFusedCount {
      checkAnswer(varkaSpark.sql(andPow), spark.sql(andPow).collect().toSeq)
    }
  }

  test("adaptive execution on and off") {
    cacheBoth(1024, parts = 4)
    for (aqe <- Seq("true", "false")) {
      withBothConf(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key, aqe) {
        counted(Q, expectNode = true)
      }
    }
  }

  test("EXPLAIN names the node, its condition and its fused conjuncts") {
    cacheBoth(1024, parts = 4)
    val text = withFusedCount {
      varkaSpark.sql("EXPLAIN FORMATTED " + Q).head().getString(0)
    }
    assert(text.contains("VarkaFilterCount"), text)
    assert(text.contains("Condition :"), text)
    assert(text.contains("Varka"), text)
  }

  test("a declined batch and a failed kernel are counted by the row path, and counted") {
    cacheBoth(1024, parts = 4)
    VarkaColumnarToRowExec.setDeclineKernelForTesting(true)
    try {
      val declined = counted(Q, expectNode = true)
      assert(metric(declined, "numFallbackBatchesDeclined") > 0, declined.treeString)
      assert(metric(declined, "numVarkaBatches") === 0L, declined.treeString)
    } finally {
      VarkaColumnarToRowExec.setDeclineKernelForTesting(false)
    }
    VarkaColumnarToRowExec.setFailKernelForTesting(true)
    try {
      val failed = counted(Q, expectNode = true)
      assert(metric(failed, "numFallbackBatchesKernel") > 0, failed.treeString)
      assert(metric(failed, "numVarkaBatches") === 0L, failed.treeString)
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
    }
  }

  test("while the kernel warms, the row path counts") {
    cacheBoth(1024, parts = 4)
    // The shape key holds the literals' count, not their values, so a shape another suite
    // warmed is not "new"; start from an empty cache so this query's kernel is really new.
    VarkaShapeCache.invalidateAll()
    val query = "SELECT count(*) FROM varka_dates_big WHERE d < DATE'2020-03-17'"
    varkaSpark.conf.set(SQLConf.VARKA_WARMUP_ENABLED.key, "true")
    try {
      val plan = counted(query, expectNode = true)
      // Every batch went to the kernel or waited on its warm-up; none took another fallback.
      assert(metric(plan, "numInputBatches") > 0, plan.treeString)
      assert(metric(plan, "numWarmupBatches") + metric(plan, "numVarkaBatches")
        === metric(plan, "numInputBatches"), plan.treeString)
    } finally {
      try {
        VarkaKernelWarmup.awaitIdle(150000)
      } finally {
        varkaSpark.conf.set(SQLConf.VARKA_WARMUP_ENABLED.key, "false")
      }
    }
  }

  test("a value outside the kernel's range is counted by the row path, and an overflow " +
      "raises as Spark's") {
    // Day 3000000 is outside the `year` lowering's domain and the third `i` overflows when
    // incremented, so one predicate takes the per-row count and the other raises.
    val view = "SELECT date_from_unix_date(v) AS d, i FROM VALUES " +
      "(18700, 1), (3000000, 2), (18701, 2147483647) AS t(v, i)"
    Seq(spark, varkaSpark).foreach { session =>
      session.sql(view).createOrReplaceTempView("varka_count_edge")
      session.catalog.cacheTable("varka_count_edge")
    }
    val yearQuery = "SELECT count(*) FROM varka_count_edge WHERE year(d) = 2021"
    val overflowQuery = "SELECT count(*) FROM varka_count_edge WHERE i + 1 > 0"
    for (ansi <- Seq(true, false)) {
      withAnsi(ansi) {
        counted(yearQuery, expectNode = true)
        assert(spark.sql(yearQuery).head().getLong(0) === 2L)
      }
    }
    // The raise is the emitter's check: the option matrix runs this suite with
    // checkIntOverflow false, where the kernel wraps `i + 1` and nothing raises, so pin the
    // check on for this half. The ANSI-off half below stays as it is: it tests the wrap.
    val previous = VarkaColumnarToRowExec.currentEmitOptions
    VarkaColumnarToRowExec.setEmitOptionsForTesting(previous.withCheckIntOverflow(true))
    try {
      withAnsi(true) {
        withFusedCount {
          Seq(spark, varkaSpark).foreach { session =>
            val thrown = intercept[Exception](session.sql(overflowQuery).collect())
            assert(causes(thrown).contains("ARITHMETIC_OVERFLOW"), causes(thrown))
          }
        }
      }
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(previous)
    }
    withAnsi(false) {
      counted(overflowQuery, expectNode = fusedToday(overflowQuery))
      assert(spark.sql(overflowQuery).head().getLong(0) === 2L)
    }
  }
}
