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

import org.scalatest.exceptions.TestFailedException

import org.apache.spark.{SparkArithmeticException, SparkDateTimeException, SparkIllegalArgumentException}
import org.apache.spark.sql.{QueryTest, Row, SparkSession}
import org.apache.spark.sql.catalyst.expressions.DateAdd
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaConjunctOrder
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaAdmission, VarkaEmitOptions,
  VarkaMatrix, VarkaShapeCache}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.internal.SQLConf

/**
 * Differential tests (VARKA-7) through two sessions: what [[VarkaDifferentialHarnessSuite]],
 * which holds the date, interval and integer kernels' answers with no session, cannot check -
 * the plan around the Varka nodes (a narrowing projection absorbed, a residual conjunct's row
 * filter and the order it is evaluated in, a stacked projection over a filter's compacted
 * batch, a hoisted common expression), the fallback hooks and the metrics they move, AQE,
 * aggregation, the cache's batches and a cached view of fused work, tasks sharing a kernel
 * class, a non-Arrow source, the SQL UI's residual count, Metaspace, and the error a user sees
 * where no coverage row raises it. Where the projection is fused into [[VarkaColumnarToRowExec]],
 * the SIMD kernels must actually process the Arrow batches; where it is not, the plan must be
 * untouched.
 */
class VarkaDifferentialSuite extends QueryTest with VarkaMaybeThrows with VarkaTestWatchdog {

  /**
   * Whether both sessions give every cached batch one row (VARKA-541): the effective
   * `spark.sql.execution.arrow.maxRecordsPerBatch`, not the matrix label alone. A forked test
   * JVM's `-D` for that key reaches `spark` through its `SparkConf` but not `varkaSpark`,
   * whose builder sets the key from `VarkaMatrix` or its default, so a label-only test would
   * read the pruning as on where it matters and the two sessions as one batch size when they
   * are not. They must agree, or no premise about the cache's layout holds for a comparison
   * between them.
   */
  private def oneRowBatchLayout: Boolean = {
    val perBatch = Seq(spark, varkaSpark)
      .map(_.conf.get(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key))
    require(perBatch.distinct.length == 1,
      s"the sessions read different ${SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key} " +
        s"values ($perBatch); set the matrix's arrowBatchSize instead, which both sessions take")
    perBatch.head.toInt == 1
  }

  /**
   * The sessions' `spark.sql.inMemoryColumnarStorage.partitionPruning` before [[beforeAll]]
   * turned it off, or `None` while it is on (VARKA-541).
   */
  private var partitionPruningBefore: Option[Seq[Option[String]]] = None

  /**
   * With one row a batch, every cached batch's minimum and maximum are its row's own values, so
   * a cheap conjunct such as `b < 0` or `s = 'x'` prunes the batch holding the row a test's
   * shared raising extract is about, and neither engine's filter runs on that row. The tests
   * then fail on Spark's missing raise rather than on a difference between the engines; worse,
   * a test that expects no raise passes while no longer exercising its declined batch. Pruning
   * is a fact about the cache's layout, so it is turned off for the whole suite rather than
   * around one query, as `VarkaCoverageDifferentialSuite` reads its floating rows without it
   * (VARKA-301). At the defaults both fixture rows share a batch and the pruning drops nothing.
   */
  override protected def beforeAll(): Unit = {
    super.beforeAll()
    if (oneRowBatchLayout) {
      val sessions = Seq(spark, varkaSpark)
      partitionPruningBefore = Some(
        sessions.map(_.conf.getOption(SQLConf.IN_MEMORY_PARTITION_PRUNING.key)))
      sessions.foreach(_.conf.set(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, "false"))
    }
  }

  override protected def afterAll(): Unit = {
    partitionPruningBefore.foreach { before =>
      Seq(spark, varkaSpark).zip(before).foreach {
        case (session, Some(value)) =>
          session.conf.set(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, value)
        case (session, None) =>
          session.conf.unset(SQLConf.IN_MEMORY_PARTITION_PRUNING.key)
      }
    }
    partitionPruningBefore = None
    super.afterAll()
  }

  private def metaspaceUsed(): Long = {
    java.lang.management.ManagementFactory.getMemoryPoolMXBeans.asScala.collect {
      case p if p.getName == "Metaspace" || p.getName == "Compressed Class Space" =>
        p.getUsage.getUsed
    }.sum
  }

  /**
   * Runs `query` on the base row-engine session and on the varka session, asserting the results
   * match and that the plan is fused (and the kernels ran) exactly when `expectFused`, and that
   * both plans read the same cached tables (row 501). The row engine runs `expectedQuery` in
   * its place where a test plants a wrong answer (VARKA-504).
   */
  private def checkDifferential(
      expectedSession: SparkSession,
      actualSession: SparkSession,
      query: String,
      expectFused: Boolean,
      expectedQuery: Option[String] = None): SparkPlan = {
    val expected = expectedSession.sql(expectedQuery.getOrElse(query))
    val actual = actualSession.sql(query)
    val plan = actual.queryExecution.executedPlan
    sameCacheReads(expected.queryExecution.executedPlan, plan, query)
    if (expectFused) {
      assertFused(plan)
      checkAnswer(actual, expected)
      assertKernelsRan(plan)
      // VARKA-18: execute the query a second time, so the kernel class is served from the warm
      // cross-task cache - a wrong or stale hit would surface as a wrong answer right here,
      // which the ghost fallback could never catch.
      checkAnswer(actualSession.sql(query), expected)
    } else {
      assertNotFused(plan)
      checkAnswer(actual, expected)
    }
    plan
  }

  test("a projection with a nondeterministic entry runs as vanilla's, to rows and to batches") {
    // The compiler declines such a projection, so no Varka node evaluates `rand`: the values are
    // vanilla's, drawn from one seeded generator per partition, whichever sink takes them.
    cacheDates(varkaSpark)
    cacheDates(disabledSpark)
    val query = "SELECT date_add(d, 1) AS a, rand(7) AS r FROM varka_dates"
    checkDifferential(disabledSpark, varkaSpark, query, expectFused = false)
    varkaSpark.sql(query).write.format("noop").mode("overwrite").save()
  }

  test("a projection that only narrows a Varka filter leaves no Project above it") {
    // The milestone's one shape where Varka was slower than stock Spark end to end. The
    // predicate reads two columns and the consumer wants one, so Spark's column pruning
    // cannot drop the projection - it is not redundant. Left in place, a Janino `Project [d]`
    // would sit above the row-producing filter: an operator boundary out of the node's row
    // iterator, and a row conversion over `d2` as well as `d` whose second column the
    // projection immediately discards (VARKA-78).
    cacheDatePairs(spark)
    cacheDatePairs(varkaSpark)
    try {
      val q = "SELECT d FROM varka_date_pairs WHERE d < d2"
      val actual = varkaSpark.sql(q)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      checkAnswer(actual, spark.sql(q))

      val filterNode = plan.collectFirst { case f: VarkaFilterColumnarToRowExec => f }
      assert(filterNode.isDefined, s"expected the row-out Varka filter:\n${plan.treeString}")
      assert(filterNode.get.narrowing.isDefined,
        s"expected the projection absorbed into the filter:\n${plan.treeString}")
      assert(plan.collectFirst { case p: ProjectExec => p }.isEmpty,
        s"no row Project should remain above the filter:\n${plan.treeString}")
      assert(filterNode.get.output.map(_.name) === Seq("d"))
      assert(filterNode.get.metrics("numFallbackBatchesKernel").value === 0L)

      // The one-column predicate is the control: its projection was already redundant and
      // Spark removed it before any columnar rule ran, so there is nothing to absorb and the
      // node is the one VARKA-21 shipped. This is the assertion that VARKA-78 moved only the
      // shape that was losing.
      val control = varkaSpark.sql("SELECT d FROM varka_date_pairs WHERE d < DATE'2024-02-01'")
      val controlPlan = control.queryExecution.executedPlan
      checkAnswer(control, spark.sql("SELECT d FROM varka_date_pairs WHERE d < DATE'2024-02-01'"))
      assert(controlPlan.collectFirst { case f: VarkaFilterColumnarToRowExec => f }
        .exists(_.narrowing.isEmpty),
        s"the one-column predicate should need no narrowing:\n${controlPlan.treeString}")
    } finally {
      Seq(spark, varkaSpark).foreach(_.catalog.uncacheTable("varka_date_pairs"))
    }
  }

  /** The Varka node's metric, zero if the node or the metric is absent. */
  private def varkaMetric(plan: SparkPlan, name: String): Long =
    plan.collectFirst { case v if isVarkaNode(v) => v }
      .flatMap(_.metrics.get(name)).map(_.value).getOrElse(0L)

  test("with the guard off, the far batch runs on the kernel - asserted on the " +
      "metric, never on the value") {
    // The reference variant (guardDayProducers = false) is VARKA-51's bytes: the far batch is
    // computed, and computed wrongly past the range. VARKA-51.md section 3 is why no test
    // encodes that answer as green - this asserts only that the batch was not declined, which
    // is what the A/B in VarkaEmitterParityBenchmark measures the cost of.
    cacheDatesFarOffset(spark)
    cacheDatesFarOffset(varkaSpark)
    VarkaColumnarToRowExec.setEmitOptionsForTesting(
      VarkaMatrix.base.withGuardDayProducers(false))
    try {
      val q = "SELECT year(date_add(d, off)) AS y FROM varka_dates_far_offset ORDER BY y"
      val df = varkaSpark.sql(q)
      df.collect()
      val plan = df.queryExecution.executedPlan
      assertFused(plan)
      assert(varkaMetric(plan, "numFallbackBatchesDeclined") === 0L)
      assert(varkaMetric(plan, "numVarkaBatches") > 0L)
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(VarkaMatrix.base)
    }
  }

  test("BETWEEN over a computed input fuses through the common-expression hoist") {
    cacheDatePairs(spark)
    cacheDatePairs(varkaSpark)
    // A non-cheap BETWEEN input hoists into `_common_expr_0` in its own Project; the hoisted
    // arithmetic and the IF over its ref fuse as stacked Varka nodes.
    checkDifferential(spark, varkaSpark,
      "SELECT IF(date_add(d, 7) BETWEEN d2 AND date_add(d2, 40), d, date_sub(d2, 1)) AS a " +
        "FROM varka_date_pairs ORDER BY a",
      expectFused = true)
  }

  test("a fused conjunct that can raise sees only the rows the residual conjuncts before it " +
      "let through, as Spark evaluates them") {
    // VARKA-273. Spark evaluates a filter's conjuncts in order and stops at the first false one,
    // so `make_date(2021, i, 1)` never runs on the row whose `s` is not 'x', and that row's
    // month of 13 raises nothing under ANSI. Varka fuses the `make_date` conjunct and leaves
    // `s = 'x'`, which it cannot compile, in a row filter above its node; the kernel declines
    // the batch the invalid month is in, and the declined batch must still be filtered in
    // Spark's order.
    Seq(spark, varkaSpark).foreach { session =>
      session.createDataFrame(Seq(
          ("x", Int.box(5), date("2021-12-31")),
          ("y", Int.box(13), date("2021-12-31")),
          ("x", Int.box(6), date("2021-01-01"))))
        .toDF("s", "i", "d").coalesce(1)
        .createOrReplaceTempView("varka_filter_order")
      session.catalog.cacheTable("varka_filter_order")
    }
    try {
      withAnsi(true) {
        val q = "SELECT s, i, d FROM varka_filter_order " +
          "WHERE s = 'x' AND make_date(2021, i, 1) < d ORDER BY i"
        val plan = varkaSpark.sql(q).queryExecution.executedPlan
        // The shape under test: the make_date conjunct fused, `s = 'x'` in a row filter above.
        assertFused(plan)
        assert(collectFirst(plan) {
          case f: FilterExec if f.condition.references.exists(_.name == "s") => f
        }.isDefined, s"expected `s = 'x'` in a row filter above the Varka node:\n$plan")
        // The table's one batch holds the invalid month, so the kernel declines it: what is
        // compared is how the declined batch is filtered, not the kernel's answer.
        checkAnswer(varkaSpark.sql(q), spark.sql(q).collect().toSeq)
      }
    } finally {
      Seq(spark, varkaSpark).foreach(_.catalog.uncacheTable("varka_filter_order"))
    }
  }

  test("a residual conjunct that can raise sees every row Spark evaluates it on, so Varka " +
      "raises where Spark raises and fuses only the conjuncts Spark evaluates before it") {
    // VARKA-380, the mirror of the test above. Under ANSI a checked BIGINT product over a column
    // does not fuse (VARKA-104), so `(l * 3) > 0` stays in the row filter above the Varka node;
    // it raises on the row whose `l` is the largest BIGINT, and a fused date conjunct that
    // rejects that row must not run first. Under LEGACY the product wraps, raises nothing and
    // fuses with the date conjuncts; a year-month sum overflows in both modes. One partition, so
    // one error is raised first.
    Seq(spark, varkaSpark).foreach { session =>
      session.sql(
        """SELECT * FROM VALUES
          |  (5, 1L, DATE'2021-03-01', make_ym_interval(1, 0)),
          |  (6, 9223372036854775807L, DATE'2021-12-31', make_ym_interval(178956969, 0)),
          |  (7, 2L, DATE'2021-01-15', make_ym_interval(2, 0))
          |AS t(i, l, d, ym)""".stripMargin)
        .coalesce(1).createOrReplaceTempView("varka_raising_residual")
      session.catalog.cacheTable("varka_raising_residual")
      // The codegen order's case: `d IS NOT NULL` written first runs after `(l * 3) > 0`, which
      // does not read `d`, so Spark raises on the row whose `d` is null.
      session.sql(
        """SELECT * FROM VALUES
          |  (1L, DATE'2021-03-01'),
          |  (9223372036854775807L, CAST(NULL AS DATE))
          |AS t(l, d)""".stripMargin)
        .coalesce(1).createOrReplaceTempView("varka_raising_null_test")
      session.catalog.cacheTable("varka_raising_null_test")
      // The fallback's case: every conjunct fuses, the kernel declines the batch on the month
      // of 13, and the per-row fallback must evaluate `d2 IS NOT NULL` where codegen does, last.
      session.sql(
        """SELECT * FROM VALUES
          |  (13, DATE'2021-12-31', CAST(NULL AS DATE)),
          |  (5, DATE'2021-12-31', DATE'2021-01-01')
          |AS t(i, d, d2)""".stripMargin)
        .coalesce(1).createOrReplaceTempView("varka_raising_fallback")
      session.catalog.cacheTable("varka_raising_fallback")
    }
    def plan(q: String): SparkPlan = varkaSpark.sql(q).queryExecution.executedPlan
    val t = "FROM varka_raising_residual WHERE"
    try {
      withAnsi(true) {
        // Raising first: nothing Spark evaluates after it may fuse.
        val first = s"SELECT i $t (l * 3) > 0 AND d < DATE'2021-06-01'"
        assertNotFused(plan(first))
        checkSparkRaisesTheSame[SparkArithmeticException](first)
        // Between two fused conjuncts: the first stays fused, the overflow row passes it.
        val between = s"SELECT i $t d > DATE'2021-02-01' AND (l * 3) > 0 AND d < DATE'2021-06-01'"
        assertFused(plan(between))
        checkSparkRaisesTheSame[SparkArithmeticException](between)
        // A fused conjunct written first rejects the overflow row before the sum runs, on both.
        val rejected = s"SELECT i $t d < DATE'2021-06-01' AND (l * 3) > 0 AND i > 5 ORDER BY i"
        assertFused(plan(rejected))
        assert(checkSparkAnswerMaybeThrows(rejected) == VarkaMaybeThrows.Answered(Seq(Row(7))))
        val nullTest = "SELECT l FROM varka_raising_null_test WHERE d IS NOT NULL AND (l * 3) > 0"
        assertNotFused(plan(nullTest))
        checkSparkRaisesTheSame[SparkArithmeticException](nullTest)
        val fallback =
          "SELECT i FROM varka_raising_fallback WHERE d2 IS NOT NULL AND make_date(2021, i, 1) < d"
        assertFused(plan(fallback))
        checkSparkRaisesTheSame[SparkDateTimeException](fallback)
        // Without whole-stage codegen Spark evaluates the condition as written and the null test
        // drops the row first: no error on either engine, so the fallback follows that order.
        withBothConf(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, "false") {
          assertFused(plan(fallback))
          assert(checkSparkAnswerMaybeThrows(fallback) == VarkaMaybeThrows.Answered(Seq(Row(5))))
        }
      }
      withAnsi(false) {
        val first = s"SELECT i $t (l * 3) > 0 AND d < DATE'2021-06-01' ORDER BY i"
        assertFused(plan(first))
        assert(checkSparkAnswerMaybeThrows(first) == VarkaMaybeThrows.Answered(Seq(Row(5), Row(7))))
        val interval = s"SELECT i $t (ym + ym) > ym AND d < DATE'2021-06-01'"
        checkSparkRaisesTheSame[SparkArithmeticException](interval)
      }
    } finally {
      Seq(spark, varkaSpark).foreach { session =>
        session.catalog.uncacheTable("varka_raising_residual")
        session.catalog.uncacheTable("varka_raising_null_test")
        session.catalog.uncacheTable("varka_raising_fallback")
        Seq("varka_raising_residual", "varka_raising_null_test", "varka_raising_fallback")
          .foreach(session.catalog.dropTempView)
      }
    }
  }

  // varka-session-lint: allow a plan rule's split between the row filter and the Varka node,
  // and the error as the user meets it, per order and offset
  test("a residual decimal cast that cannot raise leaves the conjuncts after it fused, and one " +
      "that can raise keeps them in Spark's order") {
    // VARKA-542. `CAST(a AS INT) IN (...)` does not fuse, and the order rule demotes a fused
    // conjunct Spark evaluates after a residual one that can raise. The decimals have 19 digits,
    // past the 18 to which a cast to INT fuses, so that it stays residual. A DECIMAL(19, 19) has no
    // integer digits, so its cast cannot raise and `date_add(d, i)` after it fuses, with a column
    // or a literal offset, in either order. A DECIMAL(19, 9) has ten, and its cast overflows on
    // the second row, which the date conjunct rejects: written first the cast raises on Spark, so
    // the date conjunct stays behind it; written second it never sees that row. `d` is nullable,
    // so the optimizer adds the null tests codegen moves, and the third row's null date is one.
    def plan(q: String): SparkPlan = varkaSpark.sql(q).queryExecution.executedPlan
    def dateFused(q: String): Boolean = collect(plan(q)) {
      case f: VarkaFilterExecBase => f.condition
    }.exists(_.exists(_.isInstanceOf[DateAdd]))
    val t = "SELECT i FROM varka_decimal_cast_order WHERE"
    try {
      Seq(spark, varkaSpark).foreach { session =>
        session.sql(
          """SELECT * FROM VALUES
            |  (CAST(0.5 AS DECIMAL(19, 19)), CAST(1 AS DECIMAL(19, 9)), CAST(1 AS DECIMAL(19, 0)),
            |    DATE'2021-01-01', 1),
            |  (CAST(0.25 AS DECIMAL(19, 19)), CAST(3000000000 AS DECIMAL(19, 9)),
            |    CAST(9999999999999999999 AS DECIMAL(19, 0)), DATE'1990-01-01', 2),
            |  (CAST(0 AS DECIMAL(19, 19)), CAST(7 AS DECIMAL(19, 9)), CAST(7 AS DECIMAL(19, 0)),
            |    CAST(NULL AS DATE), 3),
            |  (CAST(0.75 AS DECIMAL(19, 19)), CAST(7.5 AS DECIMAL(19, 9)),
            |    CAST(7 AS DECIMAL(19, 0)), DATE'2021-03-01', 4)
            |AS t(a, b, c, d, i)""".stripMargin)
          .coalesce(1).createOrReplaceTempView("varka_decimal_cast_order")
        session.catalog.cacheTable("varka_decimal_cast_order")
      }
      withAnsi(true) {
        for (offset <- Seq("i", "3")) {
          val date = s"date_add(d, $offset) > DATE'2000-01-01'"
          for (q <- Seq(s"$t CAST(a AS INT) IN (0, 2147483647) AND $date ORDER BY i",
              s"$t $date AND CAST(a AS INT) IN (0, 2147483647) ORDER BY i")) {
            assert(dateFused(q), s"$q\n${plan(q).treeString}")
            assert(checkSparkAnswerMaybeThrows(q) ==
              VarkaMaybeThrows.Answered(Seq(Row(1), Row(4))), q)
          }
          // `b` overflows an INT, and `c`, a DECIMAL(19, 0), a BIGINT, though Cast.canUpCast
          // counts DECIMAL(19, 0) to BIGINT a widening: both raise on Spark when written first.
          // `c` is compared with a column, since the optimizer unwraps that upcast against
          // literals (`c IN (0, 7)`), and the cast would be gone.
          for (cast <- Seq("CAST(b AS INT) IN (0, 7)", "CAST(c AS BIGINT) > i")) {
            val raising = s"$t $cast AND $date"
            assert(!dateFused(raising), s"$raising\n${plan(raising).treeString}")
            val reasons = collect(plan(raising)) {
              case f: FilterExec => VarkaFusionReport.predicateLines(f.condition, f.child.output,
                VarkaEmitOptions.DEFAULTS, VarkaAdmission.NO_HOST_REFUSAL)
            }.flatten
            assert(reasons.exists(r => r.startsWith("(date_add") &&
              r.contains(VarkaConjunctOrder.OUT_OF_ORDER)), reasons)
            checkSparkRaisesTheSame[SparkArithmeticException](raising)
          }
          val rejected = s"$t $date AND CAST(b AS INT) IN (0, 7) ORDER BY i"
          assert(dateFused(rejected), s"$rejected\n${plan(rejected).treeString}")
          assert(checkSparkAnswerMaybeThrows(rejected) == VarkaMaybeThrows.Answered(Seq(Row(4))))
        }
      }
    } finally {
      Seq(spark, varkaSpark).foreach { session =>
        if (session.catalog.tableExists("varka_decimal_cast_order")) {
          session.catalog.uncacheTable("varka_decimal_cast_order")
          session.catalog.dropTempView("varka_decimal_cast_order")
        }
      }
    }
  }

  /**
   * Runs `f` in the four combinations of whole-stage codegen and
   * `spark.sql.legacy.filterShortCircuitOnNullConjunct` on both sessions, passing it whether
   * Spark's filter drops a row at its first NULL conjunct: only with both on (SPARK-60315).
   */
  private def withNullConjunctModes(f: Boolean => Unit): Unit = {
    for (codegen <- Seq(true, false); legacy <- Seq(true, false)) {
      withBothConf(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, codegen.toString) {
        withBothConf(SQLConf.LEGACY_FILTER_SHORT_CIRCUIT_ON_NULL_CONJUNCT.key, legacy.toString) {
          withClue(s"wholeStage=$codegen, legacy=$legacy: ") {
            f(codegen && legacy)
          }
        }
      }
    }
  }

  /**
   * Compares `query` on both engines and asserts the outcome they share: `rows` where
   * `answers`, and otherwise an error whose condition starts with `condition`.
   */
  private def checkNullConjunctOutcome(
      query: String, answers: Boolean, rows: Seq[Row], condition: String): Unit = {
    checkSparkAnswerMaybeThrows(query) match {
      case VarkaMaybeThrows.Answered(got) if answers =>
        QueryTest.sameRows(rows, got).foreach(d => fail(s"$query\n$d"))
      case r: VarkaMaybeThrows.Raised if !answers =>
        assert(r.condition.startsWith(condition), s"$query\n$r")
      case other => fail(s"$query\nexpected ${if (answers) rows else condition}, both gave $other")
    }
  }

  /** The conjuncts the Varka filter node of `plan` fuses, or none without one. */
  private def fusedConjuncts(plan: SparkPlan): Seq[String] =
    collectFirst(plan) { case v: VarkaFilterExecBase => v.condition }.toSeq
      .flatMap(c => splitConjunctivePredicates(c).map(_.sql))

  // varka-session-lint: allow the error or the rows as the user meets them, in the four sessions
  // of codegen and the legacy NULL setting
  test("a NULL conjunct does not stop a filter before a later one that raises, unless " +
      "Spark's legacy codegen setting says so, with codegen on and off") {
    // VARKA-386, after SPARK-60315. On the first row `NOT (year(d) = 2021 AND i > 0)` is NULL,
    // and each raising conjunct below raises on it: the year-month subtraction in every mode,
    // `(l * 3) > 0` and `make_date(2021, m, 1)` under ANSI. Spark evaluates the conjuncts after a
    // NULL one and raises, except with whole-stage codegen on under
    // `spark.sql.legacy.filterShortCircuitOnNullConjunct`, where it drops the row at the NULL
    // conjunct. `x` is NULL on the first row. The second row passes every condition below, and
    // the first row fails `year(d) > 2022`. One partition, so one error is raised first.
    Seq(spark, varkaSpark).foreach { session =>
      session.sql(
        """SELECT * FROM VALUES
          |  (DATE'2021-03-15', CAST(NULL AS INT), 9223372036854775807L,
          |   make_ym_interval(-178956970, 0), 13, CAST(NULL AS INT)),
          |  (DATE'2023-12-27', 12, 1L, make_ym_interval(1, 0), 5, 1)
          |AS t(d, i, l, ym, m, x)""".stripMargin)
        .coalesce(1).createOrReplaceTempView("varka_null_conjunct")
      session.catalog.cacheTable("varka_null_conjunct")
    }
    def plan(q: String): SparkPlan = varkaSpark.sql(q).queryExecution.executedPlan
    val t = "SELECT i FROM varka_null_conjunct WHERE"
    val nullOnFirst = "NOT (year(d) = 2021 AND i > 0)"
    val ymRaises = "ym >= INTERVAL '1' YEAR - ym"
    val productRaises = "(l * 3) > 0"
    val dateRaises = "make_date(2021, m, 1) < d"
    val interval = "INTERVAL_ARITHMETIC_OVERFLOW"
    try {
      withNullConjunctModes { skipsAtNull =>
        withAnsi(false) {
          // (a) Every conjunct fused: the kernel declines the batch on the overflowing lane, so
          // the per-row fallback decides, in the order and with the NULL rule Spark's filter has.
          val fused = s"$t $nullOnFirst AND $ymRaises"
          assert(fusedConjuncts(plan(fused)).size == 2, plan(fused))
          assert(collectFirst(plan(fused)) { case f: FilterExec => f }.isEmpty, plan(fused))
          checkNullConjunctOutcome(fused, skipsAtNull, Seq(Row(12)), interval)
          // (d) A FALSE conjunct after the NULL one stops the row before the raising one in
          // every mode, and so does a null test, which is never NULL itself.
          checkNullConjunctOutcome(s"$t $nullOnFirst AND year(d) > 2022 AND $ymRaises",
            answers = true, Seq(Row(12)), interval)
          checkNullConjunctOutcome(s"$t i IS NOT NULL AND $nullOnFirst AND $ymRaises",
            answers = true, Seq(Row(12)), interval)
          // (f) A null test written between the NULL conjunct and the raising one, of a column
          // the raising one does not read: after the NULL conjunct codegen evaluates it where it
          // is written, before the subtraction, so every session drops the row. The fallback
          // follows that placement rather than the lazy one, which would put it last.
          val between = s"$t $nullOnFirst AND x IS NOT NULL AND $ymRaises"
          assert(fusedConjuncts(plan(between)).size == 3, plan(between))
          checkNullConjunctOutcome(between, answers = true, Seq(Row(12)), interval)
        }
        withAnsi(true) {
          // (b) The NULL conjunct comes before a residual conjunct that raises: fused, it would
          // drop the row before the residual filter sees it, so it is not fused, while
          // `d > DATE'2000-01-01'`, which cannot be NULL, still is.
          val residual = s"$t d > DATE'2000-01-01' AND $nullOnFirst AND $productRaises"
          val fusedThere = fusedConjuncts(plan(residual))
          assert(fusedThere.size == 1 && !fusedThere.exists(_.contains("year")), plan(residual))
          checkNullConjunctOutcome(residual, skipsAtNull, Seq(Row(12)), "ARITHMETIC_OVERFLOW")
          // Written after the product, the null test runs before it only in codegen's order, so
          // Spark's answer depends on codegen; nothing fuses, and Varka answers as Spark does.
          val late = s"$t $nullOnFirst AND $productRaises AND i IS NOT NULL"
          assertNotFused(plan(late))
          withClue("the null test written last: ") {
            val codegen = varkaSpark.conf.get(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key).toBoolean
            checkNullConjunctOutcome(late, codegen, Seq(Row(12)), "ARITHMETIC_OVERFLOW")
          }
          // (c) The per-row fallback under ANSI, on a fused conjunct of another family.
          val date = s"$t $nullOnFirst AND $dateRaises"
          assert(fusedConjuncts(plan(date)).size == 2, plan(date))
          checkNullConjunctOutcome(date, skipsAtNull, Seq(Row(12)), "DATETIME_FIELD_OUT_OF_BOUNDS")
          // (e) The FILTER clause of an aggregate is Spark's own codegen: no Varka node runs it.
          val aggregate = s"SELECT count(i) FILTER (WHERE $nullOnFirst AND $productRaises) " +
            "FROM varka_null_conjunct"
          assert(collectFirst(plan(aggregate)) { case v: VarkaFilterExecBase => v }.isEmpty,
            plan(aggregate))
          checkNullConjunctOutcome(aggregate, skipsAtNull, Seq(Row(1)), "ARITHMETIC_OVERFLOW")
        }
      }
    } finally {
      Seq(spark, varkaSpark).foreach { session =>
        session.catalog.uncacheTable("varka_null_conjunct")
        session.catalog.dropTempView("varka_null_conjunct")
      }
    }
  }

  test("a projection over a Varka filter's compacted batch answers through the row " +
      "path, because the filter compacts a string column generically (recorded limitation)") {
    // The filter's compaction (VARKA-21) rebuilds fixed-width Arrow columns as Arrow and every
    // other column through the generic on-heap pass, so the string column reaches the stacked
    // projection as a non-Arrow vector and the derived leaf's batch is refused - correctly,
    // and counted under the non-Arrow cause. Pinned so the day the compaction learns strings
    // this test says so; the plan's section 9 records it for the debt register.
    cacheDatesWeekday(spark)
    cacheDatesWeekday(varkaSpark)
    withAnsi(false) {
      val q = "SELECT next_day(d, s) AS a FROM varka_dates_weekday WHERE d2 IS NOT NULL ORDER BY a"
      val expected = spark.sql(q)
      val actual = varkaSpark.sql(q)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      checkAnswer(actual, expected)
      assert(varkaMetric(plan, "numFallbackBatchesNonArrow") > 0L,
        "the compacted string column should have refused the projection's batch")
      assert(varkaMetric(plan, "numFallbackBatchesRowPath") === 0L)
    }
  }

  test("under ANSI the valid rows fuse, a non-name beside a live date raises the " +
      "row engine's own error, and one beside a null date is NULL with no error") {
    // The error a user sees: the leaf declines the batch on the first non-name and the row
    // engine raises ILLEGAL_DAY_OF_WEEK for the same row, so the two errors are one error. The
    // valid rows' and the null dates' answers are VarkaDifferentialHarnessSuite's.
    cacheDatesWeekday(spark)
    cacheDatesWeekday(varkaSpark)
    withAnsi(true) {
      val q = "SELECT next_day(d, s) AS a FROM varka_dates_weekday ORDER BY a"
      assertFused(varkaSpark.sql(q).queryExecution.executedPlan)
      checkSparkRaisesTheSame[SparkIllegalArgumentException](q)
    }
  }

  test("the rule fires and the kernels run under AQE") {
    // Every Varka session disables AQE for plan determinism, so this pins the default-config
    // path. With AQE on the fused node sits inside a query stage, which a plain
    // SparkPlan.collect never descends into: the shared assertions are stage-aware since
    // VARKA-17, and these two tests are what keeps them that way.
    cacheDatePairs(spark)
    cacheDatePairs(varkaSpark)
    varkaSpark.conf.set(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key, "true")
    try {
      val query = "SELECT CASE WHEN d < d2 THEN date_add(d, 3) ELSE d2 END AS a " +
        "FROM varka_date_pairs ORDER BY a"
      val expected = spark.sql(query)
      val actual = varkaSpark.sql(query)
      checkAnswer(actual, expected)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      assertKernelsRan(plan)
    } finally {
      varkaSpark.conf.set(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key, "false")
    }
  }

  test("the rule fires and the kernels run under AQE on a mixed projection") {
    cacheDates(spark)
    cacheDates(varkaSpark)
    varkaSpark.conf.set(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key, "true")
    try {
      val query =
        "SELECT date_add(d, 3) AS a, i, int(string(i)) % 7 AS inc FROM varka_dates ORDER BY a"
      val expected = spark.sql(query)
      val actual = varkaSpark.sql(query)
      checkAnswer(actual, expected)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      assertKernelsRan(plan)
    } finally {
      varkaSpark.conf.set(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key, "false")
    }
  }

  test("a declined batch falls back with the row engine's answers, counted as its own cause") {
    // VARKA-26: a partial lowering (the narrowed civil-from-days one) reports a batch it cannot
    // compute, and the evaluator recomputes it row by row. The VARKA-52 tests reach that path
    // with real out-of-range days and no hook; this one uses the hook to make a whole-query
    // fallback cheap to assert without depending on any expression's range. What
    // it proves is the routing - that a declined batch answers correctly, and lands under its
    // own metric rather than the ghost fallback's, which is a defect count and must stay
    // clean.
    cacheDates(spark)
    cacheDates(varkaSpark)
    VarkaColumnarToRowExec.setDeclineKernelForTesting(true)
    try {
      val q = "SELECT year(d) AS a, date_add(d, 3) AS b FROM varka_dates ORDER BY a, b"
      val expected = spark.sql(q)
      val actual = varkaSpark.sql(q)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      checkAnswer(actual, expected)
      def metric(name: String): Long = plan.collectFirst { case v: VarkaColumnarToRowExec => v }
        .flatMap(_.metrics.get(name)).map(_.value).getOrElse(0L)
      assert(metric("numVarkaBatches") === 0L, "no batch should have been served by the kernel")
      assert(metric("numFallbackBatchesDeclined") > 0L, "the declined metric should have fired")
      assert(metric("numFallbackBatchesKernel") === 0L,
        "a declined batch is not a kernel failure and must not be counted as one")
    } finally {
      VarkaColumnarToRowExec.setDeclineKernelForTesting(false)
    }
  }

  test("a kernel failure on a mixed projection falls back whole-batch with correct results") {
    cacheDates(spark)
    cacheDates(varkaSpark)
    VarkaColumnarToRowExec.setFailKernelForTesting(true)
    try {
      val q =
        "SELECT date_add(d, 3) AS a, i, int(string(i)) % 7 AS inc FROM varka_dates ORDER BY a"
      val expected = spark.sql(q)
      val actual = varkaSpark.sql(q)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      checkAnswer(actual, expected)
      val batches = plan.collectFirst { case v: VarkaColumnarToRowExec => v }
        .flatMap(_.metrics.get("numVarkaBatches")).map(_.value).getOrElse(0L)
      assert(batches === 0L, s"expected the fallback to serve every batch, got $batches")
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
    }
  }

  test("a kernel failure on a predicated plan falls back per batch with correct results") {
    cacheDatePairs(spark)
    cacheDatePairs(varkaSpark)
    VarkaColumnarToRowExec.setFailKernelForTesting(true)
    try {
      val q = "SELECT CASE WHEN d < d2 THEN date_add(d, 1) ELSE d2 END AS a " +
        "FROM varka_date_pairs ORDER BY a"
      val expected = spark.sql(q)
      val actual = varkaSpark.sql(q)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      checkAnswer(actual, expected)
      val batches = plan.collectFirst { case v: VarkaColumnarToRowExec => v }
        .flatMap(_.metrics.get("numVarkaBatches")).map(_.value).getOrElse(0L)
      assert(batches === 0L, s"expected the fallback to serve every batch, got $batches")
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
    }
  }

  test("a kernel failure on a nested plan falls back per batch with correct results") {
    cacheDates(spark)
    cacheDates(varkaSpark)
    VarkaColumnarToRowExec.setFailKernelForTesting(true)
    try {
      val query = "SELECT datediff(date_add(d, 1), d) AS a FROM varka_dates ORDER BY a"
      val expected = spark.sql(query)
      val actual = varkaSpark.sql(query)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      checkAnswer(actual, expected)
      val batches = plan.collectFirst { case v: VarkaColumnarToRowExec => v }
        .flatMap(_.metrics.get("numVarkaBatches")).map(_.value).getOrElse(0L)
      assert(batches === 0L, s"expected the fallback to serve every batch, got $batches")
    } finally {
      VarkaColumnarToRowExec.setFailKernelForTesting(false)
    }
  }

  test("the differential check fails on a planted wrong answer, fused and unfused, and on a " +
      "row engine that reads no cache where Varka reads one") {
    // VARKA-504's planted faults. The row engine answers `date_add(d, 8)` where Varka computes
    // `date_add(d, 7)`: the comparison must fail on the fused path and on the vanilla one. The
    // fused path fails at its first comparison, so the warm-cache rerun's has no plant here.
    cacheDatesBig(spark, 1024)
    cacheDatesBig(varkaSpark, 1024)
    val filtered = "SELECT date_add(d, %d) AS a FROM varka_dates_big WHERE d IS NOT NULL ORDER BY a"
    val fused = intercept[TestFailedException](checkDifferential(spark, varkaSpark,
      filtered.format(7), expectFused = true, expectedQuery = Some(filtered.format(8))))
    assert(fused.getMessage.contains("Results do not match"), fused.getMessage)
    val max = "SELECT max(date_add(d, %d)) AS m FROM varka_dates_big"
    val unfused = intercept[TestFailedException](checkDifferential(spark, varkaSpark,
      max.format(7), expectFused = false, expectedQuery = Some(max.format(8))))
    assert(unfused.getMessage.contains("Results do not match"), unfused.getMessage)
    // Row 501's fault: a comparison of a cached plan with an uncached one, which can agree on
    // rows neither reads. The row engine over the uncached rows must fail the comparison.
    spark.catalog.uncacheTable("varka_dates_big")
    val e = try intercept[TestFailedException](checkDifferential(spark, varkaSpark,
        filtered.format(7), expectFused = true))
      finally cacheDatesBig(spark, 1024)
    assert(e.getMessage.contains("the row engine reads the cached tables"), e.getMessage)
  }

  test("filters and aggregation match the row engine") {
    cacheDatesBig(spark, 1024)
    cacheDatesBig(varkaSpark, 1024)
    // The WHERE below fuses (VARKA-21): the filter runs the mask kernel and the projection
    // stacks on the compacted batches.
    checkDifferential(spark, varkaSpark,
      "SELECT date_add(d, 7) AS a FROM varka_dates_big WHERE d IS NOT NULL ORDER BY a",
      expectFused = true)
    checkDifferential(spark, varkaSpark,
      "SELECT max(date_add(d, 1)) AS m, count(*) AS c FROM varka_dates_big",
      expectFused = false)
    checkDifferential(spark, varkaSpark,
      "SELECT d, count(*) AS c FROM varka_dates_big GROUP BY d ORDER BY d",
      expectFused = false)
  }

  test("the survey's filter shapes match the row engine, warm cache included") {
    cacheDatesBig(spark, 2048)
    cacheDatesBig(varkaSpark, 2048)
    // BETWEEN - the survey's dominant date predicate; the optimizer hands it over as paired
    // comparisons on the AND spine. A bare-column output keeps the plan on the row-boundary
    // filter node (no compaction).
    checkDifferential(spark, varkaSpark,
      "SELECT d FROM varka_dates_big " +
        "WHERE d BETWEEN DATE'2020-02-01' AND DATE'2020-06-01' ORDER BY d",
      expectFused = true)
    // The dominant end-to-end shape: WHERE plus an aggregate.
    checkDifferential(spark, varkaSpark,
      "SELECT count(*) AS c FROM varka_dates_big " +
        "WHERE d BETWEEN DATE'2020-02-01' AND DATE'2020-06-01'",
      expectFused = true)
    // IN - the VARKA-20 lowering, at a filter root (the benchmark's anchor shape).
    checkDifferential(spark, varkaSpark,
      "SELECT count(*) AS c FROM varka_dates_big " +
        "WHERE d IN (DATE'2020-01-02', DATE'2020-03-04', DATE'2020-11-30')",
      expectFused = true)
    // A projection stacked on the filter: the compacted batch must keep the Arrow
    // invariant, so the projection's kernels run over it rather than falling back.
    val stacked = checkDifferential(spark, varkaSpark,
      "SELECT date_add(d, 7) AS a FROM varka_dates_big " +
        "WHERE d < DATE'2020-06-01' ORDER BY a",
      expectFused = true)
    val filterNode = stacked.collectFirst { case f: VarkaFilterExec => f }
    assert(filterNode.isDefined, s"expected a compacting filter node:\n${stacked.treeString}")
    assert(filterNode.get.metrics("numVarkaBatches").value > 0L)
    assert(filterNode.get.metrics("numFallbackBatchesNonArrow").value === 0L)
  }

  test("a column that only the predicate reads is not in the filter's batch") {
    cacheDatesBig(spark, 1024)
    cacheDatesBig(varkaSpark, 1024)
    // The predicates keep some of the rows or every row; `d` has nulls and `i` has none.
    for {
      (output, read) <- Seq(
        "date_add(d, 7) AS a, d" -> Seq("d"),
        "i + 1 AS a, i" -> Seq("i"),
        "date_add(d, 7) AS a, i" -> Seq("d", "i"),
        // An entry that no kernel computes reads the filter's batch by row.
        "date_add(d, 7) AS a, length(string(d)) AS b" -> Seq("d"))
      predicate <- Seq("i > 100", "i >= 0", "d < DATE'2020-06-01'", "d IS NULL OR i > 9",
        "d < DATE'2020-06-01' AND i > 100")
    } {
      val query = s"SELECT $output FROM varka_dates_big WHERE $predicate ORDER BY 1, 2"
      val plan = checkDifferential(spark, varkaSpark, query, expectFused = true)
      val filter = collectFirst(plan) { case f: VarkaFilterExec => f }
        .getOrElse(fail(s"expected a compacting filter of $query:\n${plan.treeString}"))
      // Spark's own pruning leaves one column where both read only that one.
      val both = filter.child.output.map(_.name)
      assert(filter.output.map(_.name) === both.filter(read.contains), query)
    }
  }

  test("caching a view that drops its predicate's column keeps the view's rows") {
    // The cache takes the filter's batches: the serializer turns the row node into its columnar
    // sibling, whose filter does not copy `i`.
    Seq(spark, varkaSpark).foreach { session =>
      cacheDatesBig(session, 256)
      session.sql("SELECT d FROM varka_dates_big WHERE i > 100")
        .createOrReplaceTempView("varka_cached_narrow")
      session.catalog.cacheTable("varka_cached_narrow")
    }
    try {
      checkDifferential(spark, varkaSpark,
        "SELECT d FROM varka_cached_narrow ORDER BY d", expectFused = false)
    } finally {
      Seq(spark, varkaSpark).foreach(_.catalog.uncacheTable("varka_cached_narrow"))
    }
  }

  test("a mixed predicate splits - the residual conjunct stays above, correct") {
    cacheDatesBig(spark, 1024)
    cacheDatesBig(varkaSpark, 1024)
    val plan = checkDifferential(spark, varkaSpark,
      "SELECT i FROM varka_dates_big WHERE d < DATE'2020-06-01' AND int(string(i)) % 3 = 0 " +
        "ORDER BY i",
      expectFused = true)
    // The int conjunct cannot fuse: it must survive as a row FilterExec above the Varka
    // node, seeing only the rows the mask kernel let through.
    assert(collectFirst(plan) { case f: FilterExec => f }.isDefined,
      s"expected the residual conjunct's row filter in the plan:\n${plan.treeString}")
  }

  test("the driver-side residual count reaches the SQL UI store") {
    // The listener aggregates task-end updates and posted driver updates only: a driver-side
    // `+=` that is not posted is visible to plan.metrics (what the exec suites read) but
    // never to the UI. This goes through a real tracked execution on the Arrow-backed varka
    // session - the default cache serializer has no columnar output for DateType at all, so
    // only this harness can plan the Varka node - and asserts on the status store, the same
    // surface the SQL tab renders.
    cacheDates(varkaSpark)
    // One fused entry keeps the projection eligible; `int(string(i)) % 7` is residual beside
    // it, since no lane holds a STRING.
    varkaSpark.sql("SELECT date_add(d, 1) AS a, int(string(i)) % 7 AS b FROM varka_dates")
      .collect()
    varkaSpark.sparkContext.listenerBus.waitUntilEmpty()
    val statusStore = varkaSpark.sharedState.statusStore
    val executionId = statusStore.executionsList().reverse
      .find(_.physicalPlanDescription.contains("VarkaColumnarToRow"))
      .map(_.executionId)
      .getOrElse(fail("no tracked execution with a Varka node found"))
    val metricId = statusStore.execution(executionId).get.metrics
      .find(_.name.contains("residual")).map(_.accumulatorId)
      .getOrElse(fail("the residual metric is not registered on the execution"))
    val posted = statusStore.executionMetrics(executionId)
    assert(posted.get(metricId).exists(_.contains("1")),
      s"expected the posted residual count in the store, got: $posted")
  }

  test("caching a view over fused Varka work keeps the work") {
    // The cache builder strips a topmost columnar-to-row transition to reach the columnar plan
    // underneath - sound for the stock transition, silently wrong for the fused Varka nodes,
    // which carry a projection or filter inside it. The Arrow serializer converts them to
    // their columnar siblings instead; this pins it, because the failure mode is vicious:
    // every direct query is right and only a CACHED view materializes the dropped work.
    cacheDatesBig(spark, 256)
    cacheDatesBig(varkaSpark, 256)
    for (session <- Seq(spark, varkaSpark)) {
      session.sql("SELECT date_add(d, 5) AS a FROM varka_dates_big WHERE d IS NOT NULL")
        .createOrReplaceTempView("varka_cached_fused")
      session.catalog.cacheTable("varka_cached_fused")
    }
    // The query over the cache has no Varka work of its own; what it checks is the cache's
    // content - built through the converted VarkaProjectExec-over-VarkaFilterExec plan on
    // the varka session, and through the row engine on the baseline.
    checkDifferential(spark, varkaSpark,
      "SELECT a FROM varka_cached_fused ORDER BY a", expectFused = false)
    for (session <- Seq(spark, varkaSpark)) {
      session.catalog.uncacheTable("varka_cached_fused")
    }
  }

  test("a nondeterministic conjunct keeps the whole filter unfused") {
    // The conjunct split would hoist the date predicate below rand(), changing which rows
    // the seeded stream sees; the compiler declines the whole predicate instead. Plan-shape
    // assertion only: an always-true rand comparison gets optimized away entirely (leaving a
    // deterministic filter that legitimately fuses), and a live rand makes answers
    // uncomparable; the reorder semantics themselves
    // are pinned in the compiler suite.
    cacheDatesBig(varkaSpark, 256)
    val plan = varkaSpark.sql(
      "SELECT i FROM varka_dates_big WHERE rand(42) < 0.5 AND d IS NOT NULL ORDER BY i")
      .queryExecution.executedPlan
    assertNotFused(plan)
  }

  test("filters over multiple batches and tasks share one mask kernel class") {
    // The Arrow cache's own knob (VARKA-301): it ignores COLUMN_BATCH_SIZE, which an earlier
    // version set here and whose assertion held only through the second partition. Restored to
    // what it was, so the batch-size axis's setting survives the test.
    val key = SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key
    val before = Seq(spark, varkaSpark).map(_.conf.getOption(key))
    try {
      spark.conf.set(key, "32")
      varkaSpark.conf.set(key, "32")
      cacheDatesBig(spark, 1024, parts = 4)
      cacheDatesBig(varkaSpark, 1024, parts = 4)
      // The case is the row filter's mask kernel, so plan it with the fused count off; with the
      // default on the count node would be the first Varka node, and the batches read below
      // would be its counter, not the filter's.
      val plan = withBothConf(SQLConf.VARKA_FUSED_COUNT_ENABLED.key, "false") {
        checkDifferential(spark, varkaSpark,
          "SELECT count(*) AS c FROM varka_dates_big WHERE d < DATE'2020-06-01'",
          expectFused = true)
      }
      val batches = plan.collectFirst { case v if isVarkaNode(v) => v }
        .flatMap(_.metrics.get("numVarkaBatches")).map(_.value).getOrElse(0L)
      assert(batches > 1L, s"expected more than one kernel batch, got $batches")
    } finally {
      Seq(spark, varkaSpark).zip(before).foreach {
        case (session, Some(value)) => session.conf.set(key, value)
        case (session, None) => session.conf.unset(key)
      }
    }
  }

  test("multi-batch: every cached Arrow batch is processed by the kernels") {
    // The Arrow cache's own knob (VARKA-301): it ignores COLUMN_BATCH_SIZE, which an earlier
    // version set here and whose assertion held only through the second partition. Restored to
    // what it was, so the batch-size axis's setting survives the test.
    val key = SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key
    val before = Seq(spark, varkaSpark).map(_.conf.getOption(key))
    try {
      spark.conf.set(key, "32")
      varkaSpark.conf.set(key, "32")
      cacheDatesBig(spark, 1024)
      cacheDatesBig(varkaSpark, 1024)
      val plan = checkDifferential(spark, varkaSpark,
        "SELECT date_add(d, 1) AS a FROM varka_dates_big ORDER BY a",
        expectFused = true)
      val batches = plan.collectFirst { case v: VarkaColumnarToRowExec => v }
        .flatMap(_.metrics.get("numVarkaBatches")).map(_.value).getOrElse(0L)
      assert(batches > 1L, s"expected more than one kernel batch, got $batches")
    } finally {
      Seq(spark, varkaSpark).zip(before).foreach {
        case (session, Some(value)) => session.conf.set(key, value)
        case (session, None) => session.conf.unset(key)
      }
    }
  }

  test("the cached batches hold the rows the batch-size axis names (VARKA-301)") {
    // The axis cannot pass vacuously: under arrowBatchSize=<rows> every cached batch holds at most
    // that many rows and a table of 100 is split, and under the defaults no batch exceeds the
    // default. Read off the cache itself, which is what the kernels are handed.
    cacheDatesBig(varkaSpark, 100)
    val relation = varkaSpark.table("varka_dates_big").queryExecution.withCachedData
      .collectFirst { case r: columnar.InMemoryRelation => r }
      .getOrElse(fail("expected varka_dates_big to be cached"))
    val rows = relation.cacheBuilder.cachedColumnBuffers.map(_.numRows).collect().toSeq
    assert(rows.sum === 100)
    val limit = VarkaMatrix.arrowBatchSize
      .getOrElse(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.defaultValue.get)
    assert(rows.max <= limit, s"a cached batch of ${rows.max} rows past the limit $limit")
    VarkaMatrix.arrowBatchSize.foreach { size =>
      assert(rows.size >= 100 / size, s"$size rows a batch gave ${rows.size} batches: $rows")
    }
  }

  test("multi-task: tasks sharing one cached kernel class produce correct results") {
    cacheDatesBig(spark, 1024, parts = 4)
    cacheDatesBig(varkaSpark, 1024, parts = 4)
    checkDifferential(spark, varkaSpark,
      "SELECT date_add(d, 1) AS a FROM varka_dates_big ORDER BY a",
      expectFused = true)
  }

  test("a non-Arrow columnar source never runs the kernels and matches the row engine") {
    withTempPath { dir =>
      val rows = Seq((date("2024-01-01"), 0), (date("2023-12-01"), 1), (null, 2))
      spark.createDataFrame(rows).toDF("d", "i").write.parquet(dir.getCanonicalPath)
      val expected = spark.read.parquet(dir.getCanonicalPath).selectExpr("date_add(d, 3) AS a")
      val actual = varkaSpark.read.parquet(dir.getCanonicalPath).selectExpr("date_add(d, 3) AS a")
      val plan = actual.queryExecution.executedPlan
      checkAnswer(actual, expected)
      plan.collectFirst { case v: VarkaColumnarToRowExec => v }.foreach { v =>
        val batches = v.metrics.get("numVarkaBatches").map(_.value).getOrElse(0L)
        assert(batches === 0L, s"expected no kernel batches on a non-Arrow source, got $batches")
      }
    }
  }

  // varka-session-lint: allow the path is a hundred tasks of one shape through the cache
  test("many distinct-literal Varka tasks are one cached shape, Metaspace bounded") {
    cacheDates(spark)
    cacheDates(varkaSpark)
    val before = metaspaceUsed()
    val missesBefore = VarkaShapeCache.missCount
    val hitsBefore = VarkaShapeCache.hitCount
    (0 until 100).foreach { i =>
      checkDifferential(spark, varkaSpark,
        s"SELECT date_add(d, $i) AS a FROM varka_dates ORDER BY a", expectFused = true)
    }
    // VARKA-18 inverted what this test proves. The hundred queries differ only in their
    // literal, which never enters the shape key - they are one shape, so at most one task
    // emitted a class (zero if an earlier test already cached the shape) and the rest hit the
    // JVM-wide cache. The deterministic eviction guarantee lives in VarkaShapeCacheSuite.
    assert(VarkaShapeCache.missCount - missesBefore <= 1,
      s"expected at most one emission for one shape, got ${VarkaShapeCache.missCount} misses")
    assert(VarkaShapeCache.hitCount - hitsBefore >= 100,
      "the repeated shape must be served from the cache")
    System.gc()
    System.runFinalization()
    System.gc()
    val delta = metaspaceUsed() - before
    // Lenient: one cached kernel class (a few KB) must stay far below this bound.
    assert(delta < 64L * 1024 * 1024, s"Metaspace grew by $delta bytes across 100 Varka tasks")
  }

  test("a trunc projection over a Varka filter's compacted batch answers through the " +
      "row path, the string-column limitation VARKA-59 recorded") {
    cacheDatesTruncFormats(spark)
    cacheDatesTruncFormats(varkaSpark)
    withAnsi(false) {
      val q = "SELECT trunc(d, fmt) AS a FROM varka_dates_trunc_formats WHERE d IS NOT NULL " +
        "ORDER BY a"
      val expected = spark.sql(q)
      val actual = varkaSpark.sql(q)
      val plan = actual.queryExecution.executedPlan
      assertFused(plan)
      checkAnswer(actual, expected)
      assert(varkaMetric(plan, "numFallbackBatchesNonArrow") > 0L,
        "the compacted string column should have refused the projection's batch")
      assert(varkaMetric(plan, "numFallbackBatchesRowPath") === 0L)
    }
  }

  // VARKA-541: where the per-row fallback, and the residual filter above a Varka node, evaluate a
  // common subexpression, against Spark's filter in the same session. The tables are step 1's
  // (`m8/results/VARKA-541-step1.txt`): one partition, the case's row (i = 1) and a row every
  // condition keeps (i = 2), so an answer is [2]; nullability as the schema gives it, since
  // whether a common AND is a prefix of the fallback's chain depends on the `IS NOT NULL` checks
  // the optimizer adds.
  private def cacheCseTables(): Unit = {
    import org.apache.spark.sql.types._
    def fields(nullable: Boolean, columns: (String, DataType)*) =
      StructType(columns.map { case (n, t) => StructField(n, t, nullable) })
    val arr = ArrayType(IntegerType, containsNull = false)
    val wide = Seq("i" -> IntegerType, "s" -> StringType, "m" -> IntegerType, "d" -> DateType,
      "d0" -> DateType, "d1" -> DateType, "d2" -> DateType)
    val wideRows = Seq(
      Row(1, "y", 13, date("2021-06-01"), date("2020-01-01"), date("2020-01-01"),
        date("2022-01-01")),
      Row(2, "x", 1, date("2021-06-01"), date("2020-01-01"), date("2023-01-01"),
        date("2022-01-01")))
    val tables = Seq(
      ("varka_cse_388", fields(true, wide.take(5): _*),
        wideRows.map(r => Row(r.toSeq.take(5): _*))),
      ("varka_cse_arr", fields(true, "i" -> IntegerType, "s" -> StringType, "b" -> IntegerType,
        "d" -> DateType, "arr" -> arr), Seq(
        Row(1, "x", 1, date("2021-03-01"), Seq(1, 2)),
        Row(2, "x", -1, date("2021-03-01"), Seq(1, 2, 3, 4, 5, 6)))),
      // Of its first row's sums, `a + c` alone overflows.
      ("varka_cse_sum", fields(false, "a" -> IntegerType, "b" -> IntegerType,
        "c" -> IntegerType, "s" -> StringType), Seq(
        Row(Int.MaxValue, -1, 1, "9"), Row(1, 2, 3, "9"))),
      // The same over the widest decimals.
      ("varka_cse_sum38", fields(false, "a" -> DecimalType(38, 0), "b" -> DecimalType(38, 0),
        "c" -> DecimalType(38, 0)), Seq(
        Row(BigDecimal("9" * 38), BigDecimal(-1), BigDecimal(1)),
        Row(BigDecimal(1), BigDecimal(2), BigDecimal(3)))),
      ("varka_cse_and", fields(true, wide: _*), wideRows),
      ("varka_cse_and_nn", fields(false, wide: _*), wideRows))
    for ((name, schema, rows) <- tables; session <- Seq(spark, varkaSpark)) {
      session.createDataFrame(spark.sparkContext.parallelize(rows, 1), schema)
        .createOrReplaceTempView(name)
      session.catalog.cacheTable(name)
    }
  }

  private def uncacheCseTables(): Unit = for (session <- Seq(spark, varkaSpark);
      name <- Seq("varka_cse_388", "varka_cse_arr", "varka_cse_sum", "varka_cse_sum38",
        "varka_cse_and", "varka_cse_and_nn")) {
    session.catalog.uncacheTable(name)
    session.catalog.dropTempView(name)
  }

  /**
   * Runs `query`, under ANSI unless `ansi` is false, in the four cells, whole-stage codegen on and
   * off and the kernel serving and declined (`setDeclineKernelForTesting`), and fails where
   * Varka's outcome differs from Spark's in the same codegen setting. Returns Spark's outcome per
   * codegen setting and Varka's executed plan per cell, keyed (codegen, declined). The suite reads
   * the cache unpruned where every batch holds one row ([[beforeAll]]), so the row whose shared
   * extract can raise reaches the filters.
   */
  private def checkFourCells(query: String, filterExecCse: Boolean = true, ansi: Boolean = true)
      : (Map[Boolean, VarkaMaybeThrows.Outcome], Map[(Boolean, Boolean), SparkPlan]) = {
    def cell(codegen: Boolean): Seq[(Boolean, Boolean, VarkaMaybeThrows.Outcome, SparkPlan)] = {
      val onSpark = outcome(spark, query)
      Seq(false, true).map { declined =>
        VarkaColumnarToRowExec.setDeclineKernelForTesting(declined)
        val (onVarka, plan) = try runOutcome(varkaSpark, query) finally {
          VarkaColumnarToRowExec.setDeclineKernelForTesting(false)
        }
        val name = s"codegen=$codegen declined=$declined filterExec=$filterExecCse"
        VarkaMaybeThrows.difference(onSpark, onVarka).foreach(d => fail(s"$name: $query\n$d"))
        (codegen, declined, onSpark, plan.getOrElse(fail(s"$name: no plan for $query")))
      }
    }
    val cells = withAnsi(ansi) {
      withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_ENABLED.key, "true") {
        withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_FILTER_EXEC_ENABLED.key,
            filterExecCse.toString) {
          Seq(true, false).flatMap { codegen =>
            withBothConf(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, codegen.toString) {
              cell(codegen)
            }
          }
        }
      }
    }
    (cells.map(c => c._1 -> c._3).toMap, cells.map(c => (c._1, c._2) -> c._4).toMap)
  }

  private val answered = VarkaMaybeThrows.Answered(Seq(Row(2)))

  private def raisedWith(condition: String)(o: VarkaMaybeThrows.Outcome): Boolean = o match {
    case r: VarkaMaybeThrows.Raised => r.condition.startsWith(condition)
    case _ => false
  }

  // varka-session-lint: allow the per-row fallback's elimination, only seen in a declined
  // batch through the plan Spark compiles, against Spark's filter in each of the four cells
  test("the fallback eliminates a common subexpression only where Spark's compiled filter " +
      "would, so a short-circuited OR keeps a later conjunct's raising extract unread") {
    cacheCseTables()
    try {
      // The shared make_date is first referenced by the conjunct after `s = 'x'`, which drops
      // the row whose month is 13; the kernel declines that batch itself.
      val (s388, p388) = checkFourCells("SELECT i FROM varka_cse_388 WHERE i > 0 AND s = 'x' " +
        "AND make_date(2021, m, 1) < d AND make_date(2021, m, 1) > d0")
      assert(s388.values.forall(_ == answered), s388)
      p388.values.foreach(assertFused)
      // The OR stops at `s = 'x'` and `b < 0` drops the row. The last conjunct is the first that
      // always evaluates `arr[5]`, so neither Spark's compiled filter, which takes no CSE branch
      // for a cheap `arr[5]`, nor its `Predicate.create`, which eliminates it, reads it earlier.
      val cheap = "SELECT i FROM varka_cse_arr WHERE i > 0 AND (s = 'x' OR arr[5] > 0) " +
        "AND b < 0 AND arr[5] < 10"
      for (filterExecCse <- Seq(true, false)) {
        val (onSpark, plans) = checkFourCells(cheap, filterExecCse)
        assert(onSpark.values.forall(_ == answered), onSpark)
        plans.values.foreach(assertFused)
        assertKernelsRan(plans((true, false)))
      }
      // A non-cheap shared `arr[5] + 1` opens Spark's CSE branch with the conf on, which also
      // reads it just before the last conjunct (SPARK-60774).
      val noncheap = "SELECT i FROM varka_cse_arr WHERE i > 0 AND (s = 'x' OR arr[5] + 1 > 0) " +
        "AND b < 0 AND arr[5] + 1 < 10"
      for (filterExecCse <- Seq(true, false)) {
        val (onSpark, plans) = checkFourCells(noncheap, filterExecCse)
        assert(onSpark.values.forall(_ == answered), onSpark)
        plans.values.foreach(assertFused)
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow the per-row fallback's elimination, only seen in a declined
  // batch through the plan Spark compiles, against Spark's filter in each of the four cells
  test("the fallback of a condition of one conjunct leaves a common subexpression that only a " +
      "branch of its OR holds to the rows that reach it") {
    cacheCseTables()
    try {
      // `year(d) > 2020` keeps the row whose month is 13. Spark's compiled filter shares
      // `year(d)`, which the OR always evaluates, and leaves `make_date` in its branches
      // (SPARK-60774). Without codegen `Predicate.create` evaluates every common subexpression
      // of a condition that is not an AND first, and raises. The columns are not nullable, so the
      // optimizer adds no `IS NOT NULL` conjunct.
      val (onSpark, plans) = checkFourCells("SELECT i FROM varka_cse_and_nn WHERE " +
        "year(d) > 2020 OR year(d) < 1990 OR make_date(2021, m, 1) > d OR " +
        "make_date(2021, m, 1) < d0")
      assert(onSpark(true) == VarkaMaybeThrows.Answered(Seq(Row(1), Row(2))), onSpark)
      assert(raisedWith("DATETIME_FIELD_OUT_OF_BOUNDS")(onSpark(false)), onSpark)
      plans.values.foreach(assertFused)
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a filter whose residual filter skips the subexpression elimination of Spark's compiled " +
      "filter stays fused, but where that would skip an error behind a NULL") {
    cacheCseTables()
    try {
      def query(shared: String): String = "SELECT i FROM varka_cse_arr WHERE year(d) > 2000 AND " +
        s"year(d) < 2030 AND (s = 'x' OR $shared > 0) AND b < 0 AND $shared < 10"
      // `year(d)` opens Spark's CSE branch with the conf on, which shares the cheap `arr[5]` too
      // and reads it just before the last conjunct (SPARK-60774), after `b < 0` drops the row; the
      // residual filter, sharing only `arr[5]`, takes no such branch and evaluates it there too.
      // With a non-cheap `arr[5] + 1` the residual filter takes the branch itself.
      for (shared <- Seq("arr[5]", "arr[5] + 1"); filterExecCse <- Seq(true, false)) {
        val (s, p) = checkFourCells(query(shared), filterExecCse)
        assert(s.values.forall(_ == answered), s)
        p.values.foreach(assertFused)
        assertKernelsRan(p((true, false)))
      }
      // Behind a NULL operand Spark's compiled filter raises, as the branch `year(d)` opens reads
      // `arr[5]` before the sum, which a filter that shares nothing skips; so Spark keeps it.
      // Without codegen both share `arr[5]`, cheap or not. A division evaluates its divisor first,
      // so a NULL divisor skips the dividend as a NULL first operand of the sum skips the second.
      for (hidden <- Seq("nullif(b, 1) + arr[5]", "arr[5] / nullif(b, 1)",
          "pmod(arr[5], nullif(b, 1))")) {
        val (s, p) = checkFourCells("SELECT i FROM varka_cse_arr WHERE year(d) > 2000 AND " +
          s"year(d) < 2030 AND coalesce($hidden, 1) > 0 AND b < 0 AND arr[5] < 10")
        assert(s.values.forall(raisedWith("INVALID_ARRAY_INDEX")(_)), s)
        assertNotFused(p((true, false)))
        assertFused(p((false, false)))
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a subexpression that a fused conjunct shares with one residual conjunct raises behind a " +
      "NULL as Spark's filter does") {
    cacheCseTables()
    try {
      // On the row whose month is 13, `nullif(s, 'y')` is NULL, so the comparison alone would not
      // evaluate its right operand.
      def query(lead: String, shared: String): String = "SELECT i FROM varka_cse_and_nn WHERE " +
        s"$lead AND coalesce(nullif(s, 'y') < CAST($shared AS STRING), true)"
      val date = "make_date(2021, m, 1)"
      // The OR does not always evaluate `make_date`, so Spark's filter, compiled or not, does so
      // just before the last conjunct. The residual filter holds it once, so it would skip it.
      val (s, p) = checkFourCells(query(s"(i < 2 OR $date > d0)", date))
      assert(s.values.forall(raisedWith("DATETIME_FIELD_OUT_OF_BOUNDS")(_)), s)
      p.values.foreach(assertNotFused)
      // So does a first conjunct that evaluates it behind a NULL of its own: `nullif(i, 1)`. It
      // does not fuse, as the first operand of its `coalesce` is no column.
      val (sBehind, pBehind) =
        checkFourCells(query(s"coalesce(nullif(i, 1) + year($date), 0) >= 0", date))
      assert(sBehind.values.forall(raisedWith("DATETIME_FIELD_OUT_OF_BOUNDS")(_)), sBehind)
      pBehind.values.foreach(assertNotFused)
      // A fused conjunct that evaluates it first raises through the fallback.
      val (sFirst, pFirst) = checkFourCells(query(s"$date > d0", date))
      assert(sFirst.values.forall(raisedWith("DATETIME_FIELD_OUT_OF_BOUNDS")(_)), sFirst)
      pFirst.values.foreach(assertFused)
      // And `year(d)` cannot raise, so where it is evaluated does not matter.
      val (sYear, pYear) = checkFourCells(query("(i < 2 OR year(d) > 2000)", "year(d)"))
      assert(sYear.values.forall(_ == VarkaMaybeThrows.Answered(Seq(Row(1)))), sYear)
      pYear.values.foreach(assertFused)
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a residual conjunct does not raise on a sum that Spark's filter reads from a fused " +
      "conjunct, which adds the same operands in another order") {
    cacheCseTables()
    try {
      // `a + b + c` and `a + c + b` are one common subexpression, which Spark computes as the first
      // conjunct writes it. On the first row only `a + c` overflows, so Spark keeps the row.
      val (s, p) = checkFourCells(
        "SELECT c FROM varka_cse_sum WHERE a + b + c > 0 AND s > CAST(a + c + b AS STRING)")
      assert(s.values.forall(_ == VarkaMaybeThrows.Answered(Seq(Row(1), Row(3)))), s)
      p.values.foreach(assertNotFused)
      // Written alike, the residual filter computes what Spark's filter shares.
      val (sAlike, pAlike) = checkFourCells(
        "SELECT c FROM varka_cse_sum WHERE a + b + c > 0 AND s > CAST(a + b + c AS STRING)")
      assert(sAlike.values.forall(_ == VarkaMaybeThrows.Answered(Seq(Row(1), Row(3)))), sAlike)
      pAlike.values.foreach(assertFused)
      // Both filters share the sum, but the residual one computes it first for the conjunct after
      // the CASE, whose branch would then add `a + c` itself.
      val (sBranch, pBranch) = checkFourCells("SELECT c FROM varka_cse_sum WHERE a + b + c > 0 " +
        "AND s > CASE WHEN s = 'x' THEN '0' ELSE CAST(a + c + b AS STRING) END AND " +
        "s > CAST(a + b + c AS STRING) AND s <> CAST((a + b + c) - 1 AS STRING)")
      assert(sBranch.values.forall(_ == VarkaMaybeThrows.Answered(Seq(Row(1), Row(3)))), sBranch)
      pBranch.values.foreach(assertNotFused)
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a projection of one sum in two orders raises where Spark's raises and nowhere else") {
    cacheCseTables()
    try {
      // `a + b + c` and `a + c + b` are one common subexpression, which Spark computes as the
      // projection's first use writes it. On the first row only `a + c` overflows.
      val (s, p) = checkFourCells(
        "SELECT a + b + c AS x, CAST(a + c + b AS STRING) AS y FROM varka_cse_sum")
      assert(s.values.forall(_ == VarkaMaybeThrows.Answered(
        Seq(Row(Int.MaxValue, Int.MaxValue.toString), Row(6, "6")))), s)
      p.values.foreach(assertNotFused)
      // The first use is an arm that no row takes, and Spark computes it on every row, since both
      // arms hold the sum. They subtract different numbers, so that the optimizer keeps the IF.
      val arms = "IF(c > 5, (a + c + b) - 1, (a + b + c) - 2) AS x"
      for (rest <- Seq("CAST(a + b + c AS STRING) AS y", "(a + b + c) - 1 AS y")) {
        val (sArm, pArm) = checkFourCells(s"SELECT $arms, $rest FROM varka_cse_sum")
        assert(sArm.values.forall(raisedWith("ARITHMETIC_OVERFLOW")(_)), sArm)
        pArm.values.foreach(assertNotFused)
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a projection whose kernel computes the first of two orders on every row, or whose sums " +
      "are written alike or overflow alike, keeps the kernel") {
    cacheCseTables()
    try {
      // The kernel declines the batch where either order overflows, and the fallback computes the
      // first one alone, as Spark does: the first query answers and the second raises.
      val (s, p) = checkFourCells("SELECT a + b + c AS x, a + c + b AS y FROM varka_cse_sum")
      assert(s.values.forall(_ == VarkaMaybeThrows.Answered(
        Seq(Row(Int.MaxValue, Int.MaxValue), Row(6, 6)))), s)
      p.values.foreach(assertFused)
      val (sFirst, pFirst) =
        checkFourCells("SELECT a + c + b AS x, a + b + c AS y FROM varka_cse_sum")
      assert(sFirst.values.forall(raisedWith("ARITHMETIC_OVERFLOW")(_)), sFirst)
      pFirst.values.foreach(assertFused)
      // Under ANSI a decimal sum that keeps its scale raises past 38 digits, as an INT one does.
      val (s38, p38) =
        checkFourCells("SELECT a + b + c AS x, a + c + b AS y FROM varka_cse_sum38")
      val (nines, six) = (new java.math.BigDecimal("9" * 38), new java.math.BigDecimal(6))
      assert(s38.values.forall(_ == VarkaMaybeThrows.Answered(
        Seq(Row(nines, nines), Row(six, six)))), s38)
      // Three such terms are too deep a chain for two long lanes, where one order alone is left
      // to Spark too. So the pair has to fuse wherever its first order does.
      val (_, alone) = checkFourCells("SELECT a + b + c AS x FROM varka_cse_sum38")
      p38.foreach { case (cell, plan) =>
        if (find(alone(cell))(isVarkaNode(_)).isDefined) assertFused(plan)
      }
      for (query <- Seq(
          "SELECT a + b + c AS x, CAST(a + b + c AS STRING) AS y FROM varka_cse_sum",
          "SELECT a + b + c AS x, CAST(A + B + C AS STRING) AS y FROM varka_cse_sum",
          "SELECT a + b AS x, CAST(b + a AS STRING) AS y FROM varka_cse_sum",
          "SELECT try_add(a, c) AS x, try_add(c, a) AS y FROM varka_cse_sum")) {
        val (_, plans) = checkFourCells(query)
        plans.values.foreach(assertFused)
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a sum that is NULL on overflow has one value in both its orders, as Spark's has") {
    cacheCseTables()
    try {
      // `a + c` overflows on the first row, so the sum written first is NULL there, and Spark
      // gives that value to the other order too, whose own sum is `a`.
      val sums = "try_add(try_add(a, c), b) AS x, try_add(try_add(a, b), c) AS y"
      for (ansi <- Seq(true, false)) {
        val (s, p) = checkFourCells(s"SELECT $sums FROM varka_cse_sum", ansi = ansi)
        assert(s.values.forall(_ == VarkaMaybeThrows.Answered(
          Seq(Row(null, null), Row(6, 6)))), s)
        p.values.foreach(assertNotFused)
      }
      // The coalesces keep the optimizer from taking the two conjuncts for one.
      val (sFilter, pFilter) = checkFourCells("SELECT a FROM varka_cse_sum WHERE " +
        "coalesce(try_add(try_add(a, c), b), 0) = 0 AND " +
        "coalesce(try_add(try_add(a, b), c), 1) = 1")
      assert(sFilter.values.forall(
        _ == VarkaMaybeThrows.Answered(Seq(Row(Int.MaxValue)))), sFilter)
      pFilter.values.foreach(assertNotFused)
      // Outside ANSI a decimal sum is NULL where it passes 38 digits.
      val six = new java.math.BigDecimal(6)
      val (s38, p38) = checkFourCells(
        "SELECT a + c + b AS x, a + b + c AS y FROM varka_cse_sum38", ansi = false)
      assert(s38.values.forall(_ == VarkaMaybeThrows.Answered(
        Seq(Row(null, null), Row(six, six)))), s38)
      p38.values.foreach(assertNotFused)
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("fused conjuncts that share a subexpression keep the kernel beside a residual conjunct " +
      "that does not hold it") {
    cacheCseTables()
    try {
      // Spark evaluates `make_date` before the first conjunct. The kernel declines the batch of the
      // row whose month is 13, and the fallback raises, also where the comparison's other operand
      // is NULL, as `nullif(i, 1)` is on that row.
      val date = "make_date(2021, m, 1)"
      val (s, p) = checkFourCells(
        s"SELECT i FROM varka_cse_and_nn WHERE d > $date AND d0 < $date AND s = 'x'")
      assert(s.values.forall(raisedWith("DATETIME_FIELD_OUT_OF_BOUNDS")(_)), s)
      p.values.foreach(assertFused)
      val (sBehind, pBehind) = checkFourCells("SELECT i FROM varka_cse_and_nn WHERE " +
        s"coalesce(nullif(i, 1) > month($date), false) AND d0 < $date AND s = 'x'")
      assert(sBehind.values.forall(raisedWith("DATETIME_FIELD_OUT_OF_BOUNDS")(_)), sBehind)
      pBehind.values.foreach(assertFused)
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a filter is left to Spark where the kernel checks the shared sum under an arm alone") {
    cacheCseTables()
    try {
      // Both arms hold the sum, so Spark computes it before the first conjunct, as the first arm
      // writes it, and raises on the first row, where `a + c` overflows. That row takes the other
      // arm, so the kernel would not check `a + c` there. The arms subtract different numbers, so
      // that the optimizer does not take them for one value and drop the IF.
      val arms = "IF(c > 5, (a + c + b) - 1, (a + b + c) - 2) > 0"
      for (rest <- Seq("(s = '9' OR s > CAST(a + c + b AS STRING))", "a + b + c > 1")) {
        val (s, p) = checkFourCells(s"SELECT c FROM varka_cse_sum WHERE $arms AND $rest")
        assert(s.values.forall(raisedWith("ARITHMETIC_OVERFLOW")(_)), s)
        p.values.foreach(assertNotFused)
      }
      // Arms that write the sum alike check it on every row, and two conjuncts that do not are
      // both checked on every row: the kernel declines, and the fallback answers.
      for (where <- Seq("IF(c > 5, a + b + c, (a + b + c) - 1) > 0 AND " +
          "(s = '9' OR s > CAST(a + b + c AS STRING))", "a + b + c > 0 AND a + c + b > 1")) {
        val (s, p) = checkFourCells(s"SELECT c FROM varka_cse_sum WHERE $where")
        assert(s.values.forall(_ == VarkaMaybeThrows.Answered(Seq(Row(1), Row(3)))), s)
        p.values.foreach(assertFused)
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("the residual filter does not raise on a subexpression that it alone shares, on a row " +
      "that the fallback let through") {
    cacheCseTables()
    try {
      // The CASE, shared by the first two conjuncts, holds the year in a branch, so Spark's filter
      // does not share the year (SPARK-60774), and each use of it is skipped on the row whose month
      // is 13. The residual filter, without the CASE, would share it and raise on that row.
      val year = "year(make_date(2021, m, 1))"
      val choice = s"CASE WHEN i > 5 THEN $year ELSE i END"
      val (s, p) = checkFourCells(s"SELECT i FROM varka_cse_and_nn WHERE $choice >= 0 AND " +
        s"$choice < 3000 AND coalesce(nullif(i, 1) > $year, true) AND " +
        s"coalesce(nullif(s, 'y') < CAST($year AS STRING), true) AND " +
        s"(s = 'y' OR s > CAST($year + 1 AS STRING))")
      assert(s.values.forall(_ == VarkaMaybeThrows.Answered(Seq(Row(1)))), s)
      p.values.foreach(assertNotFused)
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("without codegen the residual filter shares what Spark's predicate of the whole AND tree " +
      "shares, under skipForShortcutExpr too") {
    cacheCseTables()
    try {
      withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_SKIP_FOR_SHORTCUT_EXPR.key, "true") {
        // The conf lets Spark's predicate share only what the first conjunct repeats, so it skips
        // `arr[5]` where `nullif(b, 1)` is NULL. The residual conjunct is the first of its own
        // filter, which would share `arr[5]` and raise on that row's two-element `arr`.
        val (s, p) = checkFourCells("SELECT i FROM varka_cse_arr WHERE i > 0 AND " +
          "coalesce(nullif(b, 1) + arr[5] + arr[5], 1) > 0")
        assert(s.values.forall(_ == VarkaMaybeThrows.Answered(Seq(Row(1), Row(2)))), s)
        assertNotFused(p((false, false)))
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow the residual filter's own predicate, which only a session plans,
  // against Spark's filter in each of the four cells
  test("a single residual conjunct leaves a common subexpression that only a branch of its OR " +
      "holds to the rows that reach it") {
    cacheCseTables()
    try {
      // `year(d)` fuses and the OR is the one residual conjunct. Its first branch keeps the row
      // whose month is 13, so make_date must not run there, with codegen or without.
      val (s, p) = checkFourCells("SELECT i FROM varka_cse_and_nn WHERE year(d) > 2000 AND " +
        "(s = 'y' OR make_date(2021, m, 1) > d OR make_date(2021, m, 1) < d0)")
      assert(s.values.forall(_ == VarkaMaybeThrows.Answered(Seq(Row(1)))), s)
      p.values.foreach(assertFused)
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a filter whose fallback keeps a common AND as one conjunct stays fused, and the " +
      "fallback evaluates nothing of the AND before its first operand") {
    cacheCseTables()
    try {
      def query(table: String, lead: String): String = s"SELECT i FROM $table WHERE $lead" +
        "s = 'x' AND make_date(2021, m, 1) < d AND " +
        "IF(s = 'x' AND make_date(2021, m, 1) < d, d0, d1) < d2 AND make_date(2021, m, 1) > d0"
      // Over non-nullable columns the first two conjuncts are a prefix of the fallback's chain
      // and the IF's condition, and make_date is common on its own. Without codegen the
      // fallback shares the AND and leaves make_date inside it behind `s = 'x'` (SPARK-60774), so
      // it answers as Spark's compiled filter does. Over nullable columns, or behind a leading
      // conjunct, no AND of the chain is common.
      for (q <- Seq(query("varka_cse_and_nn", ""), query("varka_cse_and", ""),
          query("varka_cse_and_nn", "i > 0 AND "))) {
        val (s, p) = checkFourCells(q)
        assert(s.values.forall(_ == answered), s)
        p.values.foreach(assertFused)
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow the fallback's evaluation order, read against Spark's uncompiled
  // filter of the same tree, which only a session plans
  test("a filter with no residual conjunct falls back on Spark's condition tree, not its " +
      "conjuncts' fold") {
    import org.apache.spark.sql.catalyst.expressions.{And, Expression}
    import org.apache.spark.sql.catalyst.optimizer.{PushDownPredicates,
      PushPredicateThroughNonJoin}
    cacheCseTables()
    // The parenthesised AND is a node of the tree and the IF's condition, so it is common, and
    // so is make_date. Spark's uncompiled predicate over the tree, with elimination on, keeps
    // that AND as one conjunct, and shares make_date over neither the tree nor the fold before
    // `i > 1` drops the row whose month is 13 (SPARK-60774). So the two answer this query alike,
    // and the test reads the tree off the plan. The kernel declines the batch holding that row
    // itself (make_date's guard), so the fallback serves it.
    val where = "i > 0 AND (i > 1 AND make_date(2021, m, 1) < d) AND " +
      "IF(i > 1 AND make_date(2021, m, 1) < d, d0, d1) < make_date(2021, m, 1)"
    // A filter over a scan reaches the rule as its conjuncts' fold: the planner rebuilds it from
    // the split conjuncts (`pruneFilterProject`). Over a union, which is columnar when its
    // children are, the filter keeps the optimizer's tree, and with `PushDownPredicates`
    // excluded, and `PushPredicateThroughNonJoin`, which `SparkOptimizer`'s "Extract UDFs" batch
    // runs again on its own, the optimizer leaves it above the union; either one pushes it into
    // the union's children as a fold. `SELECT *` leaves no column to prune.
    val overUnion = "SELECT * FROM (SELECT * FROM varka_cse_and_nn UNION ALL " +
      s"SELECT * FROM varka_cse_and_nn) WHERE $where"
    val overScan = s"SELECT * FROM varka_cse_and_nn WHERE $where"
    // The `i` of every row a query answers with, or None where it raised.
    def answeredIs(o: VarkaMaybeThrows.Outcome): Option[Seq[Int]] = o match {
      case VarkaMaybeThrows.Answered(rows) => Some(rows.map(_.getInt(0)))
      case _ => None
    }
    def conjunctsOf(e: Expression): Seq[Expression] = e match {
      case And(left, right) => conjunctsOf(left) ++ conjunctsOf(right)
      case other => Seq(other)
    }
    try {
      withAnsi(true) {
        withBothConf(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, "false") {
          // The control, on Spark alone: over the scan its filter evaluates the fold and answers.
          val control = outcome(spark, overScan)
          assert(answeredIs(control).contains(Seq(2)),
            s"Spark's filter over the scan should answer [2]: $overScan\n$control")
        }
        withBothConf(SQLConf.OPTIMIZER_EXCLUDED_RULES.key,
            Seq(PushDownPredicates, PushPredicateThroughNonJoin).map(_.ruleName).mkString(",")) {
          val sparkPlan = spark.sql(overUnion).queryExecution.executedPlan
          val tree = collectFirst(sparkPlan) { case f: FilterExec => f.condition }
            .getOrElse(fail(s"no FilterExec in Spark's plan:\n${sparkPlan.treeString}"))
          // Structural, not `semanticEquals`, which equates every AND tree with its fold.
          assert(tree != conjunctsOf(tree).reduceLeft(And(_, _)),
            s"Spark's filter condition is its own left fold, so the test shows nothing: $tree\n" +
              sparkPlan.treeString)
          val varkaPlan = varkaSpark.sql(overUnion).queryExecution.executedPlan
          val varkaFilter = collectFirst(varkaPlan) { case f: VarkaFilterExecBase => f }
          val rowFilter = collectFirst(varkaPlan) { case f: FilterExec => f }
          assert(varkaFilter.isDefined && rowFilter.isEmpty,
            s"expected one Varka filter and no FilterExec:\n${varkaPlan.treeString}\n" +
              s"Spark's condition: $tree")
          // The fallback carries the same tree, which the cells below evaluate. The two sessions
          // number their attributes apart, so the trees compare as SQL text.
          assert(varkaFilter.get.wholeCondition.map(_.sql).contains(tree.sql),
            s"the Varka filter's fallback condition is not Spark's tree $tree: " +
              varkaFilter.get.wholeCondition)
          for (elimination <- Seq(true, false)) {
            withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_ENABLED.key, elimination.toString) {
              val (onSpark, plans) = checkFourCells(overUnion)
              assert(onSpark.values.forall(answeredIs(_).contains(Seq(2, 2))),
                s"elimination=$elimination: $onSpark")
              plans.values.foreach(assertFused)
            }
          }
        }
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow a plan rule's decision, read in the plan and against Spark's
  // answer in each of the four cells
  test("a split filter is left to Spark where its condition writes a common AND in two orders") {
    import org.apache.spark.sql.catalyst.optimizer.{PushDownPredicates,
      PushPredicateThroughNonJoin}
    cacheCseTables()
    try {
      // Without codegen Spark keeps the parenthesised AND as one conjunct and evaluates it in the
      // order of its first copy, where the residual filter evaluates the operands as written. On
      // the row whose month is 13, `i > 1` is false and the other operand raises. The union and the
      // excluded rules keep the optimizer's tree, as in the test of the tree above.
      val late = "s < CAST(make_date(2021, m, 1) AS STRING)"
      def query(where: String): String = "SELECT * FROM (SELECT * FROM varka_cse_and_nn UNION " +
        s"ALL SELECT * FROM varka_cse_and_nn) WHERE d > d0 AND $where"
      withBothConf(SQLConf.OPTIMIZER_EXCLUDED_RULES.key,
          Seq(PushDownPredicates, PushPredicateThroughNonJoin).map(_.ruleName).mkString(",")) {
        // The copy evaluates the raising operand first, and the conjunct `i > 1`.
        val (s, p) = checkFourCells(query(s"(s = 'y' OR ($late AND i > 1)) AND (i > 1 AND $late)"))
        assert(raisedWith("DATETIME_FIELD_OUT_OF_BOUNDS")(s(false)), s)
        // The copy evaluates `i > 1` first, and the conjunct the raising operand.
        val (sIf, pIf) = checkFourCells(query(s"IF(i > 1 AND $late, d1, d2) > d AND " +
          s"($late AND i > 1)"))
        assert(sIf(false) == VarkaMaybeThrows.Answered(Nil), sIf)
        for (plans <- Seq(p, pIf); declined <- Seq(false, true)) {
          assertNotFused(plans((false, declined)))
          // A compiled filter shares no AND of its chain, so nothing is read in another order.
          assertFused(plans((true, declined)))
        }
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow UUID and OBJECT columns beside a fused filter's, which are behind
  // confs of the session, with the filter's copy of them read through Spark's own vectors
  test("UUID and OBJECT columns pass through a fused filter and its row fallback") {
    withBothConf(SQLConf.UUID_TYPE_ENABLED.key, "true") {
      withBothConf(SQLConf.OBJECT_TYPE_ENABLED.key, "true") {
        val sessions = Seq(spark, varkaSpark)
        try {
          sessions.foreach { session =>
            session.sql("SELECT CAST(id AS INT) AS i, IF(id % 3 = 0, NULL, " +
              "CAST('00112233-4455-6677-8899-aabbccddee0' || CAST(id AS STRING) AS UUID)) AS u, " +
              "object('a', id, 'b', CAST(id AS STRING)) AS o FROM range(0, 10, 1, 1)")
              .createOrReplaceTempView("varka_uuid_object")
            session.catalog.cacheTable("varka_uuid_object")
          }
          val q = "SELECT i, u, o FROM varka_uuid_object WHERE i > 2 AND i < 8"
          // checkAnswer builds an encoder, which reads the switches of the active session, and
          // the suite leaves none active.
          for (declined <- Seq(false, true)) varkaSpark.withActive {
            VarkaColumnarToRowExec.setDeclineKernelForTesting(declined)
            try {
              val rows = varkaSpark.sql(q)
              assertFused(rows.queryExecution.executedPlan)
              checkAnswer(rows, spark.sql(q).collect().toSeq)
              if (!declined) assertKernelsRan(rows.queryExecution.executedPlan)
              // A projection above takes the filter's batches, not its rows.
              val above = s"SELECT i + 1 AS j, u, o FROM ($q)"
              checkAnswer(varkaSpark.sql(above), spark.sql(above).collect().toSeq)
            } finally {
              VarkaColumnarToRowExec.setDeclineKernelForTesting(false)
            }
          }
        } finally {
          sessions.foreach { session =>
            session.catalog.uncacheTable("varka_uuid_object")
            session.catalog.dropTempView("varka_uuid_object")
          }
        }
      }
    }
  }

  // varka-session-lint: allow the filter node's own fields, which only a session plans
  test("a filter over a scan, whose condition is its conjuncts' fold, keeps no whole condition") {
    cacheCseTables()
    try {
      val plan = varkaSpark.sql("SELECT i FROM varka_cse_and_nn WHERE i > 0 AND m > 0 AND " +
        "d > d0").queryExecution.executedPlan
      val filter = collectFirst(plan) { case f: VarkaFilterExecBase => f }
        .getOrElse(fail(s"no Varka filter:\n${plan.treeString}"))
      assert(filter.wholeCondition.isEmpty, filter.treeString)
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow the rule's decline of a filter whose tree is not its fold, read in
  // the plan, which only a session plans
  test("a filter whose tree is not its fold and whose conjuncts hold both orders of a floating " +
      "greatest is left to Spark") {
    import org.apache.spark.sql.catalyst.optimizer.{PushDownPredicates,
      PushPredicateThroughNonJoin}
    // VARKA-341 meets VARKA-608. Spark's filter, not whole-stage compiled, eliminates common
    // subexpressions under the session's setting and gives greatest(x, y) and greatest(y, x)
    // one value, which the kernel would compute apart, so with elimination on the rule leaves
    // the filter to Spark. The condition reaches the rule as the optimizer's tree, not its
    // fold, over the union shape of the test above; with elimination off the same filter fuses
    // whole and carries that tree as its whole condition, which shows the shape holds.
    Seq(spark, varkaSpark).foreach { session =>
      session.createDataFrame(Seq((1, 0.0, -0.0), (2, -0.0, 0.0), (3, 1.0, 2.0)))
        .toDF("i", "x", "y").coalesce(1)
        .createOrReplaceTempView("varka_shared_order_tree")
      session.catalog.cacheTable("varka_shared_order_tree")
    }
    try {
      val q = "SELECT * FROM (SELECT * FROM varka_shared_order_tree UNION ALL " +
        "SELECT * FROM varka_shared_order_tree) " +
        "WHERE i > 0 AND (greatest(x, y) >= -1.0D AND greatest(y, x) < 5.0D)"
      withBothConf(SQLConf.WHOLESTAGE_CODEGEN_ENABLED.key, "false") {
        withBothConf(SQLConf.OPTIMIZER_EXCLUDED_RULES.key,
            Seq(PushDownPredicates, PushPredicateThroughNonJoin).map(_.ruleName).mkString(",")) {
          withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_ENABLED.key, "false") {
            val plan = varkaSpark.sql(q).queryExecution.executedPlan
            val filter = collectFirst(plan) { case f: VarkaFilterExecBase => f }
              .getOrElse(fail(s"no Varka filter with elimination off:\n${plan.treeString}"))
            assert(collectFirst(plan) { case f: FilterExec => f }.isEmpty, plan.treeString)
            assert(filter.wholeCondition.isDefined,
              s"the filter's condition reached the rule as its fold:\n${plan.treeString}")
          }
          withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_ENABLED.key, "true") {
            val actual = varkaSpark.sql(q)
            assertNotFused(actual.queryExecution.executedPlan)
            checkAnswer(actual, spark.sql(q).collect().toSeq)
          }
        }
      }
    } finally {
      Seq(spark, varkaSpark).foreach { session =>
        session.catalog.uncacheTable("varka_shared_order_tree")
        session.catalog.dropTempView("varka_shared_order_tree")
      }
    }
  }

  // varka-session-lint: allow the per-row fallback's elimination, only seen in a declined
  // batch through the plan Spark compiles, against Spark's filter in each of the four cells
  test("the fallback shares no subexpression with a null test where Spark compiles the filter") {
    cacheCseTables()
    try {
      // `year(d)` is not cheap, so the compiled filter eliminates common subexpressions. Of
      // `arr[i + i]` it counts one use, since it evaluates the null test apart, and does not read
      // it on the row whose NULL operand hides it and which `b < 0` drops. The predicate of a
      // filter that is not compiled counts both uses, and reads it before the sum.
      withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_SKIP_FOR_SHORTCUT_EXPR.key, "false") {
        val (sArr, pArr) = checkFourCells("SELECT i FROM varka_cse_arr WHERE " +
          "year(d) > 2000 AND year(d) < 2030 AND coalesce(nullif(b, 1) + arr[i + i], 1) > 0 AND " +
          "b < 0 AND arr[i + i] IS NOT NULL")
        assert(sArr(true) == answered, sArr)
        assert(raisedWith("INVALID_ARRAY_INDEX")(sArr(false)), sArr)
        for (declined <- Seq(true, false)) assertFused(pArr((true, declined)))
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow the per-row fallback's elimination, only seen in a declined
  // batch through the plan Spark compiles, against Spark's filter in each of the four cells
  test("the fallback finds the subexpressions that several conjuncts share under " +
      "skipForShortcutExpr where Spark compiles the filter") {
    cacheCseTables()
    try {
      // The compiled filter searches each conjunct, so it evaluates `make_date` before the first
      // one and raises on the row whose month is 13. The predicate of a filter that is not
      // compiled searches the first conjunct alone, whose NULL operand hides `make_date` there.
      withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_SKIP_FOR_SHORTCUT_EXPR.key, "true") {
        val (s, p) = checkFourCells("SELECT i FROM varka_cse_and_nn WHERE " +
          "coalesce(nullif(i, 1) > month(make_date(2021, m, 1)), false) AND " +
          "d0 < make_date(2021, m, 1) AND s = 'x'")
        assert(raisedWith("DATETIME_FIELD_OUT_OF_BOUNDS")(s(true)), s)
        assert(s(false) == answered, s)
        for (declined <- Seq(true, false)) assertFused(p((true, declined)))
      }
    } finally {
      uncacheCseTables()
    }
  }

  // varka-session-lint: allow the gate read off Spark's generated code, which only a session
  // compiles
  test("the fallback's elimination gate is the branch Spark's compiled filter takes") {
    import org.apache.spark.sql.execution.debug.codegenString
    cacheCseTables()
    // Spark's branch, read from its generated code: the CSE branch is taken exactly where the
    // code differs from the code generated with subexpression elimination off.
    def sparkCode(q: String, cse: Boolean): String =
      withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_ENABLED.key, cse.toString) {
        codegenString(spark.sql(q).queryExecution.executedPlan).replaceAll("#\\d+", "#")
      }
    try {
      withAnsi(true) {
        for {
          where <- Seq("i > 0 AND b < 0", "i > 0 AND (s = 'x' OR arr[5] > 0) AND arr[5] < 10",
            "i > 0 AND (s = 'x' OR arr[5] + 1 > 0) AND arr[5] + 1 < 10",
            "year(d) > 2000 AND year(d) < 2030 AND b < 0")
          filterExecCse <- Seq(true, false)
        } {
          withBothConf(SQLConf.SUBEXPRESSION_ELIMINATION_FILTER_EXEC_ENABLED.key,
              filterExecCse.toString) {
            val q = s"SELECT i FROM varka_cse_arr WHERE $where"
            val sparkBranch = sparkCode(q, cse = true) != sparkCode(q, cse = false)
            val node = collectFirst(varkaSpark.sql(q).queryExecution.executedPlan) {
              case f: VarkaFilterExecBase => f
            }.getOrElse(fail(s"no Varka filter for $q"))
            // Read with Varka's session active, as the node reads it when its plan runs: the
            // `FilterExec` it asks takes its conf from the session active when it is built.
            val varkaGate = varkaSpark.withActive(node.fallbackEliminatesSubexpressions)
            assert(varkaGate == sparkBranch,
              s"filterExec=$filterExecCse, Spark's branch $sparkBranch: $q")
          }
        }
        // The non-cheap case must take the branch, or the comparison above holds vacuously.
        assert(sparkCode("SELECT i FROM varka_cse_arr WHERE year(d) > 2000 AND year(d) < 2030",
          cse = true) != sparkCode("SELECT i FROM varka_cse_arr WHERE year(d) > 2000 AND " +
          "year(d) < 2030", cse = false))
      }
    } finally {
      uncacheCseTables()
    }
  }
}
