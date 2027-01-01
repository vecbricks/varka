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

import com.fasterxml.jackson.databind.ObjectMapper
import org.scalatest.exceptions.TestFailedException

import org.apache.spark.SparkArithmeticException
import org.apache.spark.sql.{QueryTest, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaCoverageRows,
  VarkaTestWatchdog}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.PinsDefaults
import org.apache.spark.sql.catalyst.util.DateTimeConstants
import org.apache.spark.sql.execution.VarkaMaybeThrows.{difference => outcomeDifference,
  Answered, Outcome, Raised}
import org.apache.spark.sql.execution.columnar.InMemoryTableScanExec
import org.apache.spark.sql.internal.SQLConf

/**
 * Every row of the published coverage table, run through both engines (VARKA-120).
 *
 * `VarkaCoverageSuite` proves each row of `sql/varka/coverage.json` compiles to a fused kernel
 * and that the table names every expression the compiler admits. This suite and
 * `VarkaCoverageHarnessSuite` prove the kernel behind each row answers what the row engine
 * answers. Both read the committed JSON and nothing else, so a row added to the coverage suite
 * and regenerated into the file is run without a change to either: adding an arm without a row
 * fails the coverage suite, adding a row without correctness fails these, and together they are
 * the guarantee the table makes.
 *
 * The fixtures cover the table's sixteen source columns, plus the derived BOOLEAN columns `b`
 * and `b2` - nulls sprinkled per column, with a narrow pair null on the left only and another on
 * the right only, no nulls, and every column null in every row. Every row's answer under both
 * consumers a Varka node can have - rows, the plan every direct query gets, and columns, which
 * the Arrow cache builder takes when a view over the query is cached - runs below the session,
 * in `VarkaCoverageHarnessSuite` (VARKA-509), with the stronger forms over the rows: the
 * partition oracle of every predicate row (VARKA-138), the ANSI form, where each row runs where
 * Spark evaluates it and where it skips it over a fixture of the types' extremes, and the
 * domains of the rows whose kernel can decline a batch (VARKA-279). This suite keeps the answer
 * form for the first row of each family, the plumbing only a session has: the columnar rule's
 * plan, the cache and the two nodes; and the error comparison a user meets over a session,
 * [[VarkaMaybeThrows]]'s (VARKA-317): two tests of the comparison itself, and one row through it
 * for each error condition the table's rows raise. The hand-chosen shapes in
 * `VarkaDifferentialSuite` (extreme offsets, overflow, cache conversion) stay there;
 * this is the floor under them.
 */
class VarkaCoverageDifferentialSuite extends QueryTest with VarkaMaybeThrows
  with VarkaTestWatchdog {

  /** One row of the table: what it prints, what runs, and which form it takes. */
  private case class CoverageRow(sql: String, executable: String, family: String, form: String)

  private lazy val rows: Seq[CoverageRow] = {
    val file = getWorkspaceFilePath("sql", "varka", "coverage.json").toFile
    val doc = new ObjectMapper().readTree(file)
    doc.get("expressions").elements().asScala.toSeq.map { e =>
      CoverageRow(e.get("sql").asText(), e.get("executable").asText(),
        e.get("family").asText(), e.get("form").asText())
    }
  }

  /** The three answer fixtures, shared with the harness's suite (VARKA-509). */
  private val fixtures: Seq[(String, String)] = VarkaCoverageDifferentialSuite.fixtures

  /** The ANSI form's fixture, shared with the harness's suite (VARKA-509). */
  private val extremes: (String, String) = VarkaCoverageDifferentialSuite.extremes

  private def cacheFixtures(session: SparkSession): Unit = {
    fixtures.foreach { case (name, sql) =>
      session.sql(sql).createOrReplaceTempView(name)
      session.catalog.cacheTable(name)
      session.sql(sql).coalesce(1).createOrReplaceTempView(onePartition(name))
      session.catalog.cacheTable(onePartition(name))
    }
    // One partition, so both rows are one batch and an error is the same row's on both engines
    // rather than whichever failing task reaches the driver first (VARKA-42's discipline).
    session.sql(extremes._2).coalesce(1).createOrReplaceTempView(extremes._1)
    session.catalog.cacheTable(extremes._1)
  }

  private def isColumnarVarkaNode(plan: SparkPlan): Boolean = plan match {
    case _: VarkaProjectExec | _: VarkaFilterExec => true
    case _ => false
  }

  /**
   * Whether Varka's kernels evaluated the whole of a plan that ran: they served a batch, and
   * nothing was left to the row engine - no projection entry declined to the residual, and no
   * row `FilterExec` holding a conjunct the rule split off. A Varka node in the plan is not
   * enough: it can decline every batch, or fuse a guard while Spark evaluates the rest.
   */
  private def kernelServed(plan: SparkPlan): Boolean = {
    val nodes = collect(plan) { case v if isVarkaNode(v) => v }
    def sum(metric: String): Long = nodes.flatMap(_.metrics.get(metric)).map(_.value).sum
    sum("numVarkaBatches") > 0 && sum("numResidualEntries") == 0 &&
      find(plan) { case _: FilterExec => true; case _ => false }.isEmpty
  }

  private def queryFor(row: CoverageRow, fixture: String): String = row.form match {
    case "predicate" => s"SELECT d, d2, i FROM $fixture WHERE ${row.executable}"
    case _ => s"SELECT ${row.executable} AS v FROM $fixture"
  }

  /**
   * How the two consumers' outcomes differ, or nothing. Answers compare as
   * [[outcomeDifference]] compares them. Two raises agree when they carry the same condition,
   * SQLSTATE, exception class and parameters other than `value`: over a multi-row fixture a cast
   * row raises on every row whose value leaves the type - `CAST(x AS INT)` over `x` = NaN,
   * `Double.Max` and `Infinity` among them - and the error names whichever offending row the
   * engine met first, the row engine in row order and a kernel by lane, so that one parameter is
   * not part of the agreement. A raise where the other answers still differs, and so does
   * another condition. The field-by-field comparison stays
   * [[VarkaMaybeThrows.checkSparkAnswerMaybeThrows]]'s, where a fixture row raises alone.
   */
  private def sameOutcome(expected: Outcome, actual: Outcome): Option[String] =
    (expected, actual) match {
      case (e: Raised, a: Raised)
          if e.condition != null && e.condition == a.condition && e.sqlState == a.sqlState &&
            e.exceptionClass == a.exceptionClass &&
            (e.parameters - "value") == (a.parameters - "value") => None
      case _ => outcomeDifference(expected, actual)
    }

  /** The view of `fixture`'s rows, in their order, in one partition. */
  private def onePartition(fixture: String): String = s"${fixture}_one_partition"

  /**
   * [[sameOutcome]] of a query over a fixture, held to one partition where only the raising row
   * may tell the two errors apart. A fixture's rows lie in several partitions, so where two of
   * them raise, the error that reaches the driver is that of whichever task fails first, on
   * either engine, and some errors carry the row's value inside a parameter that is not `value`:
   * `timestamp_seconds(l)` names its count in `operation`. So two raises of one condition,
   * SQLSTATE and exception class that differ elsewhere are compared again as `inOnePartition`
   * gives them, Spark's and Varka's outcome over the same rows in one task, where both engines
   * meet the same row first and every parameter has to agree.
   */
  private def sameOutcome(expected: Outcome, actual: Outcome,
      inOnePartition: => (Outcome, Outcome)): Option[String] =
    sameOutcome(expected, actual).flatMap { diff =>
      (expected, actual) match {
        case (e: Raised, a: Raised)
            if e.condition == a.condition && e.sqlState == a.sqlState &&
              e.exceptionClass == a.exceptionClass =>
          val (onSpark, onVarka) = inOnePartition
          sameOutcome(onSpark, onVarka).map(d => s"in one partition, $d")
        case _ => Some(diff)
      }
    }

  /** The row consumer: the plan a direct query gets, checked warm as well as cold. */
  private def checkRowConsumer(row: CoverageRow, fixture: String): Unit = {
    val query = queryFor(row, fixture)
    def inOnePartition: (Outcome, Outcome) = {
      val again = queryFor(row, onePartition(fixture))
      (outcome(spark, again), outcome(varkaSpark, again))
    }
    val context = s"row consumer, $fixture, ${row.family}: ${row.sql}"
    val actual = varkaSpark.sql(query)
    val expected = expectedSql(query, actual)
    withClue(context) {
      // `runOutcome` returns the plan its outcome ran, whose metrics the batch count reads; the
      // plan `actual` holds above only gave `expectedSql` its frame and never executed.
      val (expectedOutcome, _) = runOutcome(spark, query)
      val (varkaOutcome, varkaPlan) = runOutcome(varkaSpark, query)
      val plan = varkaPlan.getOrElse(fail(s"$context: Varka planned no query: $varkaOutcome"))
      assertFused(plan)
      // A row whose value over the fixture leaves the type raises under ANSI (CAST(x AS INT)
      // over x = Double.Max is one), and both consumers must raise the same condition; a row
      // that answers must answer alike. `sameOutcome` compares the two, values or raises.
      val diff = sameOutcome(expectedOutcome, varkaOutcome, inOnePartition)
      assert(diff.isEmpty, diff.getOrElse(""))
      // A predicate that selects nothing on a fixture may never reach the kernel: the in-memory
      // scan prunes a batch its column statistics rule out - an all-null batch under a
      // null-rejecting predicate, a null-free batch under `IS NULL` - before the Varka node
      // sees it. The node is in the plan and the empty answer is checked; only the batch
      // metric has nothing to count. The batch count is skipped where the row engine raises,
      // never merely where Varka answered nothing: a Varka that wrongly raises would be a
      // difference the comparison above catches first, and a Varka that wrongly answers
      // nothing where the row engine answers must still fail the batch-count assertion.
      if (!(row.form == "predicate" && expected.isEmpty)) {
        expectedOutcome match {
          case _: Raised =>
            logInfo(s"$context: skipped where the row engine raises, so the batch count " +
              "is not asserted")
          case _: Answered => assertKernelsRan(plan)
        }
      }
      val warmDiff = sameOutcome(expectedOutcome, outcome(varkaSpark, query), inOnePartition)
      assert(warmDiff.isEmpty, warmDiff.getOrElse(""))
    }
  }

  /**
   * A predicate row this suite runs through a session must select a row of some fixture. The
   * in-memory scan prunes a batch whose column statistics rule the predicate out, so at one row
   * a batch (`arrowBatchSize=1`) a literal no fixture row holds leaves no batch for the kernel:
   * the row fuses nothing under that configuration while every answer agrees, and only the
   * option matrix's "fuses nothing" report shows it. This fails it at the defaults instead. The
   * row engine's answer decides: pruning drops only batches that select nothing.
   */
  private def checkSelectsARow(row: CoverageRow): Unit = {
    if (row.form == "predicate") {
      val selected = fixtures.exists { case (fixture, _) =>
        !spark.sql(queryFor(row, fixture)).isEmpty
      }
      assert(selected, s"${row.family}: ${row.sql} selects no row of any fixture: at one row a " +
        "batch the cache prunes every batch and no kernel runs; name a value a fixture row " +
        "holds")
    }
  }

  /**
   * The columnar consumer: a cached view over the query, which the Arrow cache builder feeds
   * from the columnar Varka node rather than through rows.
   */
  private def checkColumnarConsumer(row: CoverageRow, fixture: String): Unit = {
    val query = queryFor(row, fixture)
    val context = s"columnar consumer, $fixture, ${row.family}: ${row.sql}"
    val view = "varka_coverage_out"
    withCachedView(view, query) {
      withClue(context) {
        val cached = varkaSpark.table(view).queryExecution.executedPlan.collectFirst {
          case scan: InMemoryTableScanExec => scan.relation.cachedPlan
        }
        assert(cached.isDefined, "expected the view to be served from the cache")
        assert(cached.get.find(isColumnarVarkaNode).isDefined,
          s"expected a columnar Varka node under the cache:\n${cached.get.treeString}")
        val served = varkaSpark.table(view)
        sameCacheReads(spark.table(view).queryExecution.executedPlan,
          served.queryExecution.executedPlan, view, mustRead = true)
        def outcomesOf(name: String): (Outcome, Outcome) =
          (outcome(spark, s"SELECT * FROM $name"), outcome(varkaSpark, s"SELECT * FROM $name"))
        val (onSpark, onVarka) = outcomesOf(view)
        val diff = sameOutcome(onSpark, onVarka, {
          val again = onePartition(view)
          withCachedView(again, queryFor(row, onePartition(fixture)))(outcomesOf(again))
        })
        assert(diff.isEmpty, diff.getOrElse(""))
      }
    }
  }

  /** Runs `body` with `query` cached as `view` in both sessions. */
  private def withCachedView[T](view: String, query: String)(body: => T): T = {
    for (session <- Seq(spark, varkaSpark)) {
      session.sql(query).createOrReplaceTempView(view)
      session.catalog.cacheTable(view)
    }
    try body finally {
      for (session <- Seq(spark, varkaSpark)) session.catalog.uncacheTable(view)
    }
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cacheFixtures(spark)
    cacheFixtures(varkaSpark)
  }

  test("the coverage table has rows to run") {
    assert(rows.size >= 57, s"only ${rows.size} rows read from sql/varka/coverage.json")
    assert(rows.forall(_.executable.nonEmpty))
  }

  test("every fixture holds every column of coverage.json, at its type") {
    // A type's column joins the table in `VarkaCoverageSuite`, which writes the file; a fixture
    // that lacks it would fail only the rows over it, one by one, rather than here.
    val columns =
      VarkaCoverageRows.columns(getWorkspaceFilePath("sql", "varka", "coverage.json"))
    (fixtures.map(_._1) :+ extremes._1).foreach { name =>
      val schema = spark.table(name).schema
      columns.foreach { a =>
        assert(schema.find(_.name == a.name).map(_.dataType) === Some(a.dataType),
          s"$name.${a.name}")
      }
    }
  }

  /**
   * The first row of each family, which this suite still runs through a session under both
   * consumers: the end-to-end layer over the harness (VARKA-509), whose
   * `VarkaCoverageHarnessSuite` holds every row's answers to Spark's below the session and so
   * leaves this suite the plumbing only a session has - the columnar rule's plan, the cache, the
   * row and the columnar nodes.
   */
  private lazy val sampleRows: Seq[CoverageRow] =
    rows.filter(r => rows.find(_.family == r.family).contains(r))

  // varka-session-lint: allow one row a family through both nodes and the cache; every row
  // is answered in VarkaCoverageHarnessSuite
  sampleRows.foreach { row =>
    test(s"${row.family}: ${row.sql} matches the row engine under both consumers") {
      withFloatingPruningOff(row) {
        fixtures.foreach { case (fixture, _) =>
          checkRowConsumer(row, fixture)
          checkColumnarConsumer(row, fixture)
        }
        checkSelectsARow(row)
      }
    }
  }

  // varka-session-lint: allow the check of a session-run row is the row engine's answer over
  // the cached fixtures
  test("a session-run predicate row that selects no fixture row fails, naming the cause") {
    def planted(literal: String): CoverageRow =
      CoverageRow(s"ntz = $literal", s"ntz = $literal", "a planted family", "predicate")
    val unheld = intercept[TestFailedException] {
      checkSelectsARow(planted("TIMESTAMP_NTZ '1888-08-08 08:08:08'"))
    }
    assert(unheld.getMessage.contains("selects no row of any fixture"), unheld.getMessage)
    checkSelectsARow(planted("TIMESTAMP_NTZ '2021-06-01 12:00:00'"))
  }

  /** A reference to a floating column of the fixtures: `x`, `x2`, `f`, `f2`, `xrid`, `frid`. */
  private val floatingColumn = """\b(x|x2|f|f2|xrid|frid)\b""".r

  /**
   * Runs `body` with both sessions reading the cached fixtures without the batch pruning of
   * their column statistics when `row` reads a floating column. The statistics leave NaN out
   * (SPARK-58482): a batch whose only value is NaN records an empty range, so a filter a NaN
   * row passes, `x IN (..., NaN)`, prunes that batch, and at one row a batch
   * (`arrowBatchSize=1`) the kernel never sees the row the test is about. The expected side
   * may also plan over the uncached rows, which prunes nothing, so the two answers would
   * differ on a fact about the cache, not about either engine. The wrap is not a workaround
   * for a lost cache: with both sides cached they would agree on the pruned answer and leave
   * the NaN row untested. `VarkaFloatingLaneSuite`'s SPARK-58482 test pins the pruning.
   */
  private def withFloatingPruningOff[T](row: CoverageRow)(body: => T): T =
    if (floatingColumn.findFirstIn(row.executable).isEmpty) body
    else withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, "false")(body)

  // The partition oracle (VARKA-138) and the null tests as CASE conditions run below the
  // session, in VarkaCoverageHarnessSuite and VarkaPartitionOracle (VARKA-509).

  // ---------------------------------------------------------------------------------------------
  // The ANSI form (VARKA-138)
  // ---------------------------------------------------------------------------------------------

  private val extremesTable = extremes._1

  // Each row's ANSI form - where Spark evaluates it and where it skips it, and the reach check
  // of the skipped positions with its declined list - runs below the session, in
  // VarkaCoverageHarnessSuite and VarkaAnsiForm (VARKA-509). The tests below keep the error
  // comparison a user meets, VarkaMaybeThrows' over a session: two of the comparison itself, and
  // one row a condition.

  test("the ANSI form fails a raise where the row engine skips, and a missing one") {
    // No kernel raises on purpose, so the fault is planted in the outcomes, which are real:
    // `i + 1` overflows alone on the extremes row and is skipped in the untaken arm. A kernel
    // that evaluated the arm and raised would give the CASE the lone outcome, and one that
    // wrapped instead of raising would give the lone query rows.
    withAnsi(enabled = true) {
      withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, "false") {
        val alone = outcome(spark, s"SELECT i + 1 AS v FROM $extremesTable")
        val skipped = outcome(spark,
          s"SELECT CASE WHEN rid < 0 THEN i + 1 ELSE i END AS v FROM $extremesTable")
        val raised = alone match {
          case r: Raised => r
          case other => fail(s"expected i + 1 to overflow on the extremes row, got $other")
        }
        assert(raised.condition === "ARITHMETIC_OVERFLOW")
        assert(skipped.isInstanceOf[Answered])
        assert(outcomeDifference(skipped, skipped).isEmpty)
        assert(outcomeDifference(skipped, alone).exists(_.startsWith("only Varka raises")))
        assert(outcomeDifference(alone, skipped).exists(_.startsWith("only Spark raises")))
        // The same condition with other parameters, another message or another exception class
        // is a different error.
        for (moved <- Seq(raised.copy(parameters = raised.parameters + ("planted" -> "1")),
            raised.copy(message = raised.message + " (planted)"),
            raised.copy(exceptionClass = classOf[ArithmeticException].getName))) {
          assert(outcomeDifference(alone, moved).exists(_.startsWith("errors differ")), moved)
        }
        // Another condition, from a real query: `make_date(2021, i, 1)` leaves the month range
        // on the same row (VARKA-317).
        val otherCondition =
          outcome(spark, s"SELECT make_date(2021, i, 1) AS v FROM $extremesTable")
        otherCondition match {
          case r: Raised => assert(r.condition.startsWith("DATETIME_FIELD_OUT_OF_BOUNDS"), r)
          case other => fail(s"expected make_date to raise on the extremes row, got $other")
        }
        assert(outcomeDifference(alone, otherCondition).exists(_.startsWith("errors differ")))
      }
    }
  }

  test("the ANSI form fails a kernel planted to answer an overflowing row") {
    // The fault the form exists for, planted in a kernel rather than in the outcomes (VARKA-317):
    // with `checkIntOverflow` off, a checked int add emits as LEGACY and wraps, so the kernel
    // answers the extremes row's `Int.MaxValue + 1` where Spark raises ARITHMETIC_OVERFLOW. The
    // options are laid over the current base, which the option matrix sets, and they are part of
    // the kernel cache's key, so the checked kernel compiled by the row's own test is not reused.
    val q = s"SELECT i + 1 AS v FROM $extremesTable"
    withAnsi(enabled = true) {
      withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, "false") {
        val previous = VarkaColumnarToRowExec.currentEmitOptions
        if (previous.checkIntOverflow()) {
          // The shipped kernel declines the batch and the row engine raises: one error.
          assert(checkSparkRaisesTheSame[SparkArithmeticException](q).condition ===
            "ARITHMETIC_OVERFLOW")
        }
        VarkaColumnarToRowExec.setEmitOptionsForTesting(previous.withCheckIntOverflow(false))
        try {
          // The plant took: a kernel served the whole query and answered the wrapped value. An
          // inert plant - a reused checked kernel, a declined batch - fails here, not as a catch.
          val (planted, plan) = runOutcome(varkaSpark, q)
          assert(plan.exists(kernelServed), plan.map(_.treeString).getOrElse("(no plan)"))
          planted match {
            case Answered(rows) => assert(rows.exists(r => !r.isNullAt(0) &&
              r.getInt(0) == Int.MinValue), s"expected the wrapped Int.MinValue in $rows")
            case other => fail(s"expected the planted kernel to answer, got $other")
          }
          val e = intercept[TestFailedException](checkSparkAnswerMaybeThrows(q))
          assert(e.getMessage.contains("only Spark raises"), e.getMessage)
          assert(e.getMessage.contains("ARITHMETIC_OVERFLOW"), e.getMessage)
        } finally {
          VarkaColumnarToRowExec.setEmitOptionsForTesting(previous)
        }
      }
    }
  }

  /**
   * One row a condition: each error condition a coverage row raises on the extremes fixture, by
   * the first row that raises it, the list `VarkaCoverageHarnessSuite` holds to the table. Each
   * runs through both sessions, so the error a user meets - condition, SQLSTATE, parameters,
   * message and exception class - is Spark's for every condition, and a Varka node must be in
   * the plan, or the row engine alone would pass it.
   */
  // varka-session-lint: allow one row an error condition, the error as a user meets it
  // Pinned to the defaults: the check is that Spark's own error reaches the user, and the plan
  // assertion that a Varka node stands in it is the defaults' - under cse=false or
  // methodByteBudget=0 the checked product's body is over the budget and the planner leaves the
  // query on the row path, which is the configuration's decision and not the schema's
  // (VARKA-362b2).
  VarkaAnsiForm.RAISES.asScala.toSeq.sortBy(_._1).foreach { case (condition, sql) =>
    test(s"$condition reaches the user as the row engine raises it, from $sql", PinsDefaults) {
      val row = rows.find(_.sql == sql).getOrElse(fail(s"no coverage row $sql"))
      val q = s"SELECT ${row.executable} AS v FROM $extremesTable"
      // A cast that converts a double to a long has a kernel only at a named emit level, which
      // these sessions leave unnamed.
      val level = if (condition == "CAST_INVALID_INPUT") "2"
        else varkaSpark.conf.get(SQLConf.VARKA_EMIT_USE_AVX.key)
      withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, level) {
        withAnsi(enabled = true) {
          withBothConf(SQLConf.IN_MEMORY_PARTITION_PRUNING.key, "false") {
            val (_, plan) = runOutcome(varkaSpark, q)
            assert(plan.exists(p => find(p)(isVarkaNode).isDefined),
              plan.map(_.treeString).getOrElse("(no plan)"))
            checkSparkAnswerMaybeThrows(q) match {
              case r: Raised => assert(r.condition === condition, r)
              case other => fail(s"expected $condition, got $other")
            }
          }
        }
      }
    }
  }

  // The domains (VARKA-279), and date_add(d, i)'s lack of one, run below the session, in
  // VarkaCoverageHarnessSuite and VarkaDomains (VARKA-509).
}

private object VarkaCoverageDifferentialSuite {

  /**
   * The ANSI form's fixture: one row at the extremes of every column's type beside a second row
   * that carries the narrow columns' other bound, so the byte and short arithmetic has a
   * raising row for each of its two directions. Under ANSI, the extremes make the rows that can
   * overflow or leave a range raise, so the form can tell a skipped position from an evaluated
   * one. Column `i` at `Int.MaxValue` is not
   * a valid month, so `make_date(2021, i, 1)` raises too, which is a fair cell: both engines
   * must raise it alone and neither where it is skipped.
   *
   * The two rows hold no null, so `coalesce(<column>, e)` never needs `e` on Spark. A third row
   * of nulls is filtered out again by `rid`, which keeps every column nullable: over a column
   * Spark knows to be non-nullable the optimizer would fold that COALESCE to the column, and
   * Varka would never see `e` (the dense fixture's trick above).
   */
  lazy val extremes: (String, String) = {
    val rows = Seq(
      "(DATE'9999-12-31', DATE'0001-01-01', 2147483647, -2147483648, 178956970, 7, " +
        "CAST('9223372036854775807' AS BIGINT), CAST('-9223372036854775808' AS BIGINT), " +
        "TIME'23:59:59.999999', TIME'00:00:00', " +
        "INTERVAL '106751991 04:00:54.775807' DAY TO SECOND, " +
        "INTERVAL '-106751991 04:00:54.775808' DAY TO SECOND, " +
        "CAST(-128 AS TINYINT), CAST(-128 AS TINYINT), " +
        "CAST(-32768 AS SMALLINT), CAST(-32768 AS SMALLINT))",
      "(DATE'2024-02-29', DATE'2024-01-31', 3, 3, 1, 2, CAST('5000000000' AS BIGINT), " +
        "CAST('1' AS BIGINT), TIME'12:34:56.789', TIME'00:00:00', " +
        "INTERVAL '1 02:03:04.5' DAY TO SECOND, INTERVAL '0 00:00:00' DAY TO SECOND, " +
        "CAST(127 AS TINYINT), CAST(-128 AS TINYINT), " +
        "CAST(32767 AS SMALLINT), CAST(-32768 AS SMALLINT))",
      "(NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, " +
        "NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)")
    // `lrid` is `rid` as a BIGINT, the guard of a long-lane expression: one kernel holds one
    // lane, so `CASE WHEN rid < 0 THEN greatest(l, l2) ...` mixes the int and long lanes and is
    // never fused, where `CASE WHEN lrid < 0 ...` is.
    val view = fixtureView(rows, "\nWHERE rid < 2")
    // `xrid` and `frid` are its DOUBLE and FLOAT twins (VARKA-341): a floating kernel holds no
    // integral value until a mask crosses between the kinds.
    "varka_coverage_extremes" -> (s"SELECT *, CAST(rid AS BIGINT) AS lrid, " +
      s"CAST(rid AS DOUBLE) AS xrid, CAST(rid AS FLOAT) AS frid FROM ($view)")
  }

  /**
   * The three fixtures, each a view with the table's columns: `d`, `d2` (dates), `i` (int),
   * `ymm`, `ymy`, `ym` (the three year-month interval units), the long lane's `l`, `l2`
   * (bigint, across its range), `t`, `t2` (`TIME(6)`) and `dt`, `dt2` (day-time intervals of
   * both signs), and the narrow lanes' `y1`, `y2` (`TINYINT`) and `s1`, `s2` (`SMALLINT`) -
   * built through SQL because an interval column has no plain Scala literal. The
   * dates are the ones the other fixtures use
   * - leap days, a 31st, 1969-12-31, the dates the table's `IN` rows name, 2021 dates for its
   * `year(d) = 2021` rows, a far date inside the contract - `d2` is shifted against `d` or
   * equal to it, `i` stays in 1..12 (inside the day-offset guard, and a valid month for
   * `make_date(2021, i, 1)`), and the month counts stay inside the emitter's guard. The narrow
   * pairs stay inside their type under `+`, `-`, `*` and the negation: the form that compares
   * the two engines runs under the session's ANSI mode, where a pair that leaves the type is an
   * error on the row engine rather than an answer to compare (the narrow rows' domains are cut
   * on `VarkaDomains`' edges fixture, which holds the values that leave it).
   */
  lazy val fixtures: Seq[(String, String)] = {
    // `i` stays in 1..12: it doubles as the month of `make_date(2021, i, 1)`, and under the
    // session's default ANSI mode an invalid month is an error on the row engine rather than
    // a null, which is `VarkaDifferentialSuite`'s `varka_date_parts` business, not a shape in
    // the table.
    val dense = Seq(
      "(DATE'2024-01-31', DATE'2024-02-29',  3,   3,  1,  2, CAST('5000000000' AS BIGINT), " +
        "CAST('1' AS BIGINT), TIME'12:34:56.789', TIME'00:00:00', " +
        "INTERVAL '1 02:03:04.5' DAY TO SECOND, INTERVAL '0 00:00:00' DAY TO SECOND, " +
        "CAST(3 AS TINYINT), CAST(4 AS TINYINT), " +
        "CAST(18 AS SMALLINT), CAST(-4 AS SMALLINT))",
      "(DATE'2024-02-29', DATE'2024-02-29',  1, -14, -2,  0, CAST('-5000000000' AS BIGINT), " +
        "CAST('-5000000000' AS BIGINT), TIME'00:00:00', TIME'23:59:59.999999', " +
        "INTERVAL '-3 00:00:00.000001' DAY TO SECOND, INTERVAL '0 00:00:01' DAY TO SECOND, " +
        "CAST(-2 AS TINYINT), CAST(6 AS TINYINT), " +
        "CAST(-300 AS SMALLINT), CAST(7 AS SMALLINT))",
      "(DATE'2023-12-27', DATE'2024-01-02', 12,  24,  3,  1, " +
        "CAST('9223372036854775807' AS BIGINT), CAST('-9223372036854775808' AS BIGINT), " +
        "TIME'23:59:59.999999', TIME'12:34:56.789', INTERVAL '100000 00:00:00' DAY TO SECOND, " +
        "INTERVAL '-100000 00:00:00' DAY TO SECOND, " +
        "CAST(-11 AS TINYINT), CAST(11 AS TINYINT), " +
        "CAST(-181 AS SMALLINT), CAST(181 AS SMALLINT))",
      "(DATE'2021-01-01', DATE'2020-12-31',  4,   0,  0, 11, CAST('0' AS BIGINT), " +
        "CAST('0' AS BIGINT), TIME'06:00:00', TIME'06:00:00', " +
        "INTERVAL '0 00:00:00' DAY TO SECOND, INTERVAL '0 00:00:00' DAY TO SECOND, " +
        "CAST(10 AS TINYINT), CAST(-11 AS TINYINT), " +
        "CAST(4 AS SMALLINT), CAST(3 AS SMALLINT))",
      "(DATE'2021-06-01', DATE'2021-06-01',  6,   7,  2,  3, CAST('2147483648' AS BIGINT), " +
        "CAST('2147483647' AS BIGINT), TIME'12:00:00', TIME'12:00:00.000001', " +
        "INTERVAL '7 12:00:00' DAY TO SECOND, INTERVAL '7 12:00:00' DAY TO SECOND, " +
        "CAST(-11 AS TINYINT), CAST(9 AS TINYINT), " +
        "CAST(-181 AS SMALLINT), CAST(3 AS SMALLINT))",
      "(DATE'2021-03-15', DATE'2021-03-14', 11,   1,  1,  5, CAST('-1' AS BIGINT), " +
        "CAST('1' AS BIGINT), TIME'01:02:03.456', TIME'01:02:03.457', " +
        "INTERVAL '-0 00:00:00.5' DAY TO SECOND, INTERVAL '0 00:00:00.5' DAY TO SECOND, " +
        "CAST(11 AS TINYINT), CAST(11 AS TINYINT), " +
        "CAST(181 AS SMALLINT), CAST(-1 AS SMALLINT))",
      "(DATE'1969-12-31', DATE'1970-01-01',  5,  -1,  0,  0, CAST('42' AS BIGINT), " +
        "CAST('-42' AS BIGINT), TIME'18:00:00', TIME'06:00:00', " +
        "INTERVAL '1 00:00:00' DAY TO SECOND, INTERVAL '-1 00:00:00' DAY TO SECOND, " +
        "CAST(0 AS TINYINT), CAST(0 AS TINYINT), " +
        "CAST(0 AS SMALLINT), CAST(0 AS SMALLINT))",
      "(DATE'2000-02-29', DATE'1999-12-31',  2,  12,  4,  6, CAST('-2147483649' AS BIGINT), " +
        "CAST('-2147483648' AS BIGINT), TIME'09:30:00', TIME'09:29:59.999', " +
        "INTERVAL '0 00:00:00.000001' DAY TO SECOND, INTERVAL '0 00:00:00' DAY TO SECOND, " +
        "CAST(5 AS TINYINT), CAST(-6 AS TINYINT), " +
        "CAST(5 AS SMALLINT), CAST(-7 AS SMALLINT))",
      "(DATE'9999-12-01', DATE'0001-01-15',  7,   5,  1,  1, CAST('12345678901234' AS BIGINT), " +
        "CAST('12345678901234' AS BIGINT), TIME'12:34:56.789', TIME'12:34:56.789', " +
        "INTERVAL '2 00:00:00' DAY TO SECOND, INTERVAL '2 00:00:00' DAY TO SECOND, " +
        "CAST(-1 AS TINYINT), CAST(1 AS TINYINT), " +
        "CAST(-1 AS SMALLINT), CAST(1 AS SMALLINT))",
      "(DATE'2021-11-01', DATE'2021-11-01',  9, 100,  2,  4, CAST('7' AS BIGINT), " +
        "CAST('11' AS BIGINT), TIME'00:00:00.000001', TIME'00:00:00', " +
        "INTERVAL '0 00:01:00' DAY TO SECOND, INTERVAL '0 00:00:59' DAY TO SECOND, " +
        "CAST(9 AS TINYINT), CAST(7 AS TINYINT), " +
        "CAST(8191 AS SMALLINT), CAST(2 AS SMALLINT))")
    val allNullRow =
      "(NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, " +
        "NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)"
    val mixed = Seq(
      "(DATE'2024-01-31', DATE'2024-02-29',  3,   3,  1,  2, CAST('5000000000' AS BIGINT), " +
        "CAST('1' AS BIGINT), TIME'12:34:56.789', TIME'00:00:00', " +
        "INTERVAL '1 02:03:04.5' DAY TO SECOND, INTERVAL '0 00:00:00' DAY TO SECOND, " +
        "CAST(3 AS TINYINT), CAST(4 AS TINYINT), " +
        "CAST(18 AS SMALLINT), CAST(-4 AS SMALLINT))",
      "(NULL,             DATE'2024-02-29',  1, -14, -2,  0, NULL, " +
        "CAST('-5000000000' AS BIGINT), TIME'00:00:00', TIME'23:59:59.999999', " +
        "INTERVAL '-3 00:00:00.000001' DAY TO SECOND, INTERVAL '0 00:00:01' DAY TO SECOND, " +
        "NULL, CAST(-61 AS TINYINT), " +
        "NULL, CAST(300 AS SMALLINT))",
      "(DATE'2023-12-27', NULL,             12,  24,  3,  1, " +
        "CAST('9223372036854775807' AS BIGINT), CAST('-9223372036854775808' AS BIGINT), " +
        "TIME'23:59:59.999999', TIME'12:34:56.789', INTERVAL '100000 00:00:00' DAY TO SECOND, " +
        "INTERVAL '-100000 00:00:00' DAY TO SECOND, " +
        "CAST(-11 AS TINYINT), CAST(11 AS TINYINT), " +
        "CAST(-181 AS SMALLINT), CAST(181 AS SMALLINT))",
      "(DATE'2021-01-01', DATE'2020-12-31', NULL, 0,  0, 11, CAST('0' AS BIGINT), " +
        "CAST('0' AS BIGINT), NULL, TIME'06:00:00', INTERVAL '0 00:00:00' DAY TO SECOND, " +
        "INTERVAL '0 00:00:00' DAY TO SECOND, " +
        "CAST(10 AS TINYINT), CAST(-11 AS TINYINT), " +
        "CAST(4 AS SMALLINT), CAST(3 AS SMALLINT))",
      "(DATE'2021-06-01', DATE'2021-06-01',  6, NULL, 2,  3, CAST('2147483648' AS BIGINT), " +
        "CAST('2147483647' AS BIGINT), TIME'12:00:00', TIME'12:00:00.000001', " +
        "INTERVAL '7 12:00:00' DAY TO SECOND, INTERVAL '7 12:00:00' DAY TO SECOND, " +
        "CAST(-11 AS TINYINT), NULL, " +
        "CAST(-181 AS SMALLINT), NULL)",
      "(DATE'2021-03-15', DATE'2021-03-14', 11,   1, NULL, 5, CAST('-1' AS BIGINT), " +
        "CAST('1' AS BIGINT), TIME'01:02:03.456', TIME'01:02:03.457', NULL, " +
        "INTERVAL '0 00:00:00.5' DAY TO SECOND, " +
        "CAST(11 AS TINYINT), CAST(11 AS TINYINT), " +
        "CAST(181 AS SMALLINT), CAST(-1 AS SMALLINT))",
      "(DATE'1969-12-31', DATE'1970-01-01',  5,  -1,  0, NULL, CAST('42' AS BIGINT), " +
        "CAST('-42' AS BIGINT), TIME'18:00:00', TIME'06:00:00', " +
        "INTERVAL '1 00:00:00' DAY TO SECOND, INTERVAL '-1 00:00:00' DAY TO SECOND, " +
        "CAST(0 AS TINYINT), CAST(0 AS TINYINT), " +
        "CAST(0 AS SMALLINT), CAST(0 AS SMALLINT))",
      allNullRow,
      "(DATE'9999-12-01', DATE'0001-01-15',  7,   5,  1,  1, CAST('-2147483649' AS BIGINT), " +
        "NULL, TIME'09:30:00', TIME'09:29:59.999', INTERVAL '0 00:00:00.000001' DAY TO SECOND, " +
        "INTERVAL '0 00:00:00' DAY TO SECOND, " +
        "CAST(5 AS TINYINT), CAST(-6 AS TINYINT), " +
        "CAST(5 AS SMALLINT), CAST(-7 AS SMALLINT))",
      "(DATE'2021-11-01', DATE'2021-11-01',  9, 100,  2,  4, CAST('12345678901234' AS BIGINT), " +
        "CAST('12345678901234' AS BIGINT), TIME'12:34:56.789', TIME'12:34:56.789', " +
        "INTERVAL '2 00:00:00' DAY TO SECOND, INTERVAL '2 00:00:00' DAY TO SECOND, " +
        "CAST(-1 AS TINYINT), CAST(1 AS TINYINT), " +
        "CAST(-1 AS SMALLINT), CAST(1 AS SMALLINT))")
    val allNull = Seq.fill(8)(
      "(CAST(NULL AS DATE), CAST(NULL AS DATE), CAST(NULL AS INT), CAST(NULL AS INT), " +
        "CAST(NULL AS INT), CAST(NULL AS INT), CAST(NULL AS BIGINT), CAST(NULL AS BIGINT), " +
        "CAST(NULL AS TIME(6)), CAST(NULL AS TIME(6)), " +
        "CAST(NULL AS INTERVAL DAY TO SECOND), CAST(NULL AS INTERVAL DAY TO SECOND), " +
        "CAST(NULL AS TINYINT), CAST(NULL AS TINYINT), " +
        "CAST(NULL AS SMALLINT), CAST(NULL AS SMALLINT))")
    // Each row gets its position as `rid`, so the partition test can tell rows apart by id -
    // the all-null fixture's rows are otherwise identical.
    def view(values: Seq[String], where: String = ""): String =
      fixtureView(values, where)
    // The dense fixture carries the all-null row in its VALUES and filters it out again, so
    // its columns stay nullable: over a column Spark knows to be non-nullable, `d IS NULL`
    // folds to false, `coalesce(d, d2)` to `d`, and the optimizer leaves nothing for Varka to
    // fuse - a fact about the optimizer, not about the table.
    Seq("varka_coverage_mixed" -> view(mixed), "varka_coverage_dense" -> view(dense :+ allNullRow,
      "\nWHERE d IS NOT NULL AND d2 IS NOT NULL AND i IS NOT NULL AND m IS NOT NULL AND " +
        "y IS NOT NULL AND mm IS NOT NULL AND l IS NOT NULL AND l2 IS NOT NULL AND " +
        "t IS NOT NULL AND t2 IS NOT NULL AND dt IS NOT NULL AND dt2 IS NOT NULL"),
      "varka_coverage_nulls" -> view(allNull))
  }

  /** The last day whose midnight is a long count of microseconds: the NTZ cast's bound. */
  val lastNtzDay: Long = Long.MaxValue / DateTimeConstants.MICROS_PER_DAY

  /**
   * An instant of 2021 in UTC from the columns `i` and `t`: the start of the year plus as many
   * twelfths of it as `i` says, modulo twelve, plus the time `t`; null where one of them is. No
   * value of `i` overflows it. The rows lie on both sides of both changes of 2021 in a zone with
   * daylight saving time, and no batch of them spans more, which is what a kernel follows.
   */
  val instantOf2021: String =
    "timestamp_micros(1609459200000000L + pmod(i, 12) * 2629800000000L + time_to_micros(t))"

  /**
   * A local time of 2021 from the same columns, null where one of them is: a day of twelve, thirty
   * days apart from the first of January, at the time `t` (VARKA-690).
   */
  val localTimeOf2021: String =
    "CAST(date_add(DATE'2021-01-01', pmod(i, 12) * 30) AS TIMESTAMP_NTZ) + (t - TIME'00:00:00')"

  /** The day of [[localTimeOf2021]], null where `i` is. */
  val dayOf2021: String = "date_add(DATE'2021-01-01', pmod(i, 12) * 30)"

  /**
   * The nanosecond timestamps of a fixture (VARKA-699), as SELECT entries: [[localTimeOf2021]] and
   * [[instantOf2021]] with up to 999 nanoseconds more by `l`, at 7, 8 and 9 digits, a second
   * column of each kind that differs from the first by less than three microseconds by `l2`, so
   * that some pairs differ in the nanoseconds within a microsecond alone, and a `TIME(9)`.
   */
  val nanosColumns: Seq[String] = {
    def moved(by: String, to: String, base: String): String =
      s"timestampadd(NANOSECOND, $by, CAST($base AS TIMESTAMP_$to(9)))"
    Seq(("n", "NTZ", localTimeOf2021), ("z", "LTZ", instantOf2021)).flatMap {
      case (letter, kind, base) =>
        val value = moved("pmod(l, 1000)", kind, base)
        Seq(s"CAST($value AS TIMESTAMP_$kind(7)) AS ${letter}7",
          s"CAST($value AS TIMESTAMP_$kind(8)) AS ${letter}8", s"$value AS ${letter}9",
          s"${moved("pmod(l2, 3000) - 1000", kind, base)} AS ${letter}9b")
    } :+ s"CAST(${moved("pmod(l, 1000)", "NTZ", localTimeOf2021)} AS TIME(9)) AS t9"
  }

  /** How many values each floating column picks from: `floatingColumns`' lists. */
  val floatingPicks: Int = 10

  /**
   * The floating columns of a fixture (VARKA-341), `x`, `x2` (`DOUBLE`) and `f`, `f2` (`FLOAT`),
   * as SELECT entries: Spark's special values, each column's picked by the int under `picks`, in
   * `0 until floatingPicks`, and null where that is. Over the same pick the pairs meet NaN
   * against NaN and against negative infinity, a NaN with its sign bit set against the
   * canonical one, both zeros both ways round, the two infinities, an equal pair, the extremes
   * and the smallest subnormal; `1.5`, `-2.5` and `0.0` are literals the coverage rows name.
   * Every ordered pair of the special values, NaN against positive infinity among them, is
   * `VarkaFloatingLaneSuite`'s, and the Spark fuzz picks each column by a different value.
   * Other NaN payloads cannot be written in SQL: `VarkaFloatingLaneSuite` builds them from
   * their bits, and the catalyst fuzzers draw them.
   */
  def floatingColumns(picks: Seq[String]): String = {
    def dbl(v: String): String = v match {
      case "NaN" | "Infinity" | "-Infinity" => s"CAST('$v' AS DOUBLE)"
      case "-NaN" => "-CAST('NaN' AS DOUBLE)"
      case _ => s"${v}D"
    }
    def flt(v: String): String = v match {
      case "NaN" | "Infinity" | "-Infinity" => s"CAST('$v' AS FLOAT)"
      case "-NaN" => "-CAST('NaN' AS FLOAT)"
      case _ => s"CAST(${v}D AS FLOAT)"
    }
    val first = Seq("NaN", "-0.0", "0.0", "Infinity", "-Infinity", "1.5", "-2.5", "-NaN")
    val second = Seq("NaN", "0.0", "-0.0", "-Infinity", "NaN", "1.5", "1.5", "NaN", "-0.0")
    val (dMax, dMin) = ("1.7976931348623157E308", "4.9E-324")
    val (fMax, fMin) = ("3.4028235E38", "1.4E-45")
    val lists = Seq(
      "x" -> (first :+ dMax :+ dMin).map(dbl), "x2" -> (second :+ s"-$dMax").map(dbl),
      "f" -> (first :+ fMax :+ fMin).map(flt), "f2" -> (second :+ s"-$fMax").map(flt))
    lists.zip(picks).map { case ((name, values), pick) =>
      assert(values.size == floatingPicks)
      s"element_at(array(${values.mkString(", ")}), ($pick) + 1) AS $name"
    }.mkString(",\n       ")
  }

  /**
   * A DECIMAL(p, s) column (VARKA-347, VARKA-348) from a bigint: its last p digits over 10^s,
   * an exact product that always fits the type, null where the bigint is, and of both signs.
   */
  def decimalColumn(long: String, precision: Int, scale: Int = 2): String =
    s"CAST(CAST($long % ${BigInt(10).pow(precision)} AS DECIMAL(${precision + 1}, 0)) * " +
      s"${BigDecimal(1).bigDecimal.movePointLeft(scale).toPlainString} " +
      s"AS DECIMAL($precision, $scale))"

  /**
   * The edges fixture's DECIMAL(38, 2) (VARKA-719): the bigint's digits followed by seventeen
   * zeros and a two-digit fraction, so the unscaled value is `10^19` times the bigint and reaches
   * the thirty-eight digits a capped sum can carry past the check. Null where it is.
   */
  def wideColumn(long: String): String =
    s"CAST(CONCAT(CAST($long AS STRING), '${"0" * 17}', '.00') AS DECIMAL(38, 2))"

  /**
   * A DECIMAL(p, s) of the 128-bit pair (VARKA-359): the unscaled value is `hi * 10^k` plus the
   * last k digits of `lo`, over 10^s, so both words carry bits and the sign of `hi` leads; `k`
   * keeps it within `digits`, and `digits + s + 1 <= 38` keeps the product with 10^-s exact at
   * its own type. Null where `hi` is.
   */
  def pairColumn(hi: String, lo: String, k: Int, digits: Int, precision: Int,
      scale: Int): String = {
    val p = BigInt(10).pow(k)
    s"CAST(CAST(CAST($hi AS DECIMAL(19, 0)) * $p + coalesce($lo, 7) % $p " +
      s"AS DECIMAL($digits, 0)) * " +
      s"${BigDecimal(1).bigDecimal.movePointLeft(scale).toPlainString} " +
      s"AS DECIMAL($precision, $scale))"
  }

  /**
   * The table's twenty-four DECIMAL columns, each `<expression> AS <name>`, over `l`, `l2` and the
   * unscaled value `d9s4` is built from, which each fixture gives: the differential suite's
   * reads its row id, the Spark-level fuzzer's cannot (VARKA-352 part 352d). `wideDecimals`
   * gives `d38` and `d38b` the edges fixture's wide form (VARKA-719) in place of the pair.
   */
  def decimalColumns(d9s4Unscaled: String, wideDecimals: Boolean = false): Seq[String] = Seq(
    s"${decimalColumn("l", 9)} AS d9",
    s"${decimalColumn("l2", 9)} AS d9b",
    s"${decimalColumn("l", 18)} AS d18",
    s"${decimalColumn("l2", 18)} AS d18b",
    s"${decimalColumn(d9s4Unscaled, 9, 4)} AS d9s4",
    s"${decimalColumn("l2", 16, 9)} AS d16s9",
    s"${decimalColumn("l2", 8)} AS d8",
    "CAST(CAST(CAST(l AS DECIMAL(20, 0)) + l DIV 13 AS DECIMAL(19, 0)) * 0.01 " +
      "AS DECIMAL(19, 2)) AS d19",
    // A 20-digit pair column: a BIGINT's low eighteen digits at scale 2, so its unscaled value
    // has twenty digits and a product with `l` can pass 10^38 - 1 (VARKA-362b2).
    "CAST(l % 1000000000000000000 AS DECIMAL(20, 2)) AS d20",
    s"${if (wideDecimals) wideColumn("l") else pairColumn("l", "l2", 16, 35, 38, 2)} AS d38",
    s"${if (wideDecimals) wideColumn("l2") else pairColumn("l2", "l", 16, 35, 38, 2)} AS d38b",
    s"${pairColumn("l", "l2", 8, 27, 38, 10)} AS d3810",
    // Row 363's cut by one digit (part 363a3): two DECIMAL(19, 8)s whose product is
    // DECIMAL(38, 15), and a second DECIMAL(38, 10) for a one-scale sum.
    s"${decimalColumn("l", 19, 8)} AS d19s8",
    s"${decimalColumn("l2", 19, 8)} AS d19s8b",
    s"${pairColumn("l2", "l", 8, 27, 38, 10)} AS d3810b",
    // Part 363b2's 256-bit cut product: two DECIMAL(38, 10)s (a live check), two DECIMAL(20, 10)s
    // (a dead one) and two DECIMAL(38, 38)s (the 39-digit cut). The 38, 38 pair is the bigint's
    // digits and nineteen zeros scaled by 10^-38 through a string, so its unscaled value has
    // thirty-eight digits and its value is below one; a direct integral cast would need 39 digits
    // at +-1 and overflow ANSI.
    s"${pairColumn("l", "l2", 8, 27, 38, 10)} AS d38s10",
    s"${pairColumn("l2", "l", 8, 27, 38, 10)} AS d38s10b",
    s"${pairColumn("l", "l2", 1, 20, 20, 10)} AS d20s10",
    s"${pairColumn("l2", "l", 1, 20, 20, 10)} AS d20s10b",
    "CAST(CONCAT(CAST(l AS STRING), '0000000000000000000', 'e-38') AS DECIMAL(38, 38)) AS d38s38",
    "CAST(CONCAT(CAST(l2 AS STRING), '0000000000000000000', 'e-38') AS DECIMAL(38, 38)) "
      + "AS d38s38b",
    // Part 363c1's split sum: the coarser operand of DECIMAL(30, 2) beside `d38s10`.
    s"${decimalColumn("l", 30)} AS d30s2",
    // Part 363c2's digit form: a DECIMAL(38, 9) beside `d38s10`, the bigint rescaled up by
    // nine digits, within 28 digits and so exact.
    "CAST(l2 AS DECIMAL(38, 9)) AS d38s9",
    // Part 363c3's guarded split form: a DECIMAL(38, 0) whose guard, |a| <= 10^32 - 1, the
    // bigint's digits and nineteen zeros can cross either way, beside `d38s10`.
    "CAST(CONCAT(CAST(l AS STRING), '0000000000000000000') AS DECIMAL(38, 0)) AS d38s0")

  /**
   * A fixture's view over `values`, rows of the sixteen source columns in parentheses, each
   * given its position as an int `rid` that no coverage row names; `where` filters the rows.
   * The TIMESTAMP_NTZ columns are derived: `ntz` is `d` at the time of day `t`, `ntz2` is `d2`
   * at `t2`, so they span the calendar and are null where a source is. A day the conversion
   * cannot take, which only `VarkaDomains`' edges fixture holds, gives a null rather than an
   * error. Both sides read the cached view ([[sameCacheReads]]), so neither evaluates the CASE
   * again: an uncached row engine would inline it, infer no `isnotnull(ntz)`, and raise on a
   * cast the cached plans never evaluate (VARKA-498).
   *
   * `dtd` (`INTERVAL DAY`, VARKA-666) is `dt` cut to whole days.
   * The floating columns are derived too (VARKA-341), `floatingColumns` picked by `rid`, null
   * where `d`, `d2`, `i` and `l2` are. The DECIMAL columns are derived from the bigints:
   * `d9` and `d18` from `l`, `d9b`, `d18b`, `d16s9` and `d8` from `l2`. `d9s4` is no multiple of
   * either, so a comparison that rescales it answers on more than the operands' signs: its
   * unscaled value is the last seven digits of `coalesce(l, l2)` times 100 on an even `rid`,
   * equal to `d9`'s rescaled where `l` is short, and times 50 on an odd one, between `d9`
   * times 10 and times 100, so a wrong rescale factor flips the answer. It is null where `i`
   * or both bigints are, which leaves rows where only `d9`, only `d9s4` or only `d16s9` is.
   * `ts` and `ts2` are the instants of the same counts as `ntz` and `ntz2`, built by
   * `timestamp_micros`, which reads no time zone (VARKA-656).
   * `ltzy` is [[instantOf2021]] (VARKA-657), read in the session time zone by the zoned rows,
   * and `ntzy` is [[localTimeOf2021]], a local time that those rows turn into an instant, as
   * they do `dy`, [[dayOf2021]].
   * `n7` to `n9b`, `z7` to `z9b` and `t9` are [[nanosColumns]] (VARKA-699): `ntzy` and `ltzy` with
   * nanoseconds added by `l`, or by `l2` in `n9b` and `z9b`, null where either source is.
   * The 128-bit pair's columns (VARKA-359) are derived from both bigints, so their two words
   * both carry bits: `d38` and `d3810` from `l` and `l2`, `d38b` the other way round, null where
   * their first bigint is; `d19` is `l` plus a thirteenth of it, so that near the bigint's
   * extremes its low word has the sign bit set under a high word of 0.
   */
  def fixtureView(values: Seq[String], where: String = ""): String =
    fixtureView(values, where, wideDecimals = false)

  /**
   * {@link fixtureView} as the edges fixture builds it (VARKA-719): `d38` and `d38b` are the
   * bigint scaled by `10^19`, so their unscaled values reach thirty-eight digits and the capped
   * sum's `10^38 - 1` check has rows on both sides of it. Only the domains read this view; the
   * answer fixtures keep the thirty-five-digit pair VARKA-359's comparisons were written on.
   */
  def wideDecimalView(values: Seq[String]): String =
    fixtureView(values, "", wideDecimals = true)

  private def fixtureView(values: Seq[String], where: String, wideDecimals: Boolean): String = {
    val withIds = values.zipWithIndex.map { case (v, rid) => s"($rid, ${v.stripPrefix("(")}" }
    def ntz(day: String, time: String): String =
      s"CASE WHEN abs(unix_date($day)) < $lastNtzDay " +
        s"THEN CAST($day AS TIMESTAMP_NTZ) + ($time - TIME'00:00:00') END"
    def ltz(day: String, time: String): String =
      s"CASE WHEN abs(unix_date($day)) < $lastNtzDay " +
        s"THEN timestamp_micros(unix_date($day) * 86400000000L + time_to_micros($time)) END"
    val floating = floatingColumns(Seq("d", "d2", "i", "l2").map(c =>
      s"CASE WHEN $c IS NOT NULL THEN rid % $floatingPicks END"))
    // Within nine digits: seven digits times 100 at most.
    val d9s4Unscaled =
      "CASE WHEN i IS NOT NULL THEN coalesce(l, l2) % 10000000 * (100 - rid % 2 * 50) END"
    s"""SELECT rid, d, d2, i,
       |       CAST(m AS INTERVAL MONTH) AS ymm,
       |       CAST(y AS INTERVAL YEAR) AS ymy,
       |       make_ym_interval(y, mm) AS ym,
       |       l, l2, CAST(t AS TIME(6)) AS t, CAST(t2 AS TIME(6)) AS t2, dt, dt2,
       |       CAST(dt AS INTERVAL DAY) AS dtd,
       |       y1, y2, s1, s2,
       |       CASE WHEN rid % 4 = 3 THEN NULL ELSE rid % 2 = 0 END AS b,
       |       CASE WHEN rid % 5 = 4 THEN NULL ELSE rid % 3 = 0 END AS b2,
       |       ${ntz("d", "t")} AS ntz,
       |       ${ntz("d2", "t2")} AS ntz2,
       |       ${ltz("d", "t")} AS ts,
       |       ${ltz("d2", "t2")} AS ts2,
       |       $instantOf2021 AS ltzy,
       |       $localTimeOf2021 AS ntzy,
       |       $dayOf2021 AS dy,
       |       ${nanosColumns.mkString(",\n       ")},
       |       $floating,
       |       ${decimalColumns(d9s4Unscaled, wideDecimals).mkString(",\n       ")}
       |FROM VALUES ${withIds.mkString(",\n  ")}
       |AS v(rid, d, d2, i, m, y, mm, l, l2, t, t2, dt, dt2, y1, y2, s1, s2)$where""".stripMargin
  }
}
