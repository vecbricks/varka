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

import java.time.{Instant, LocalDateTime, ZoneOffset}

import scala.jdk.CollectionConverters._

import org.apache.spark.SparkDateTimeException
import org.apache.spark.sql.{QueryTest, Row}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaHostIsa, VarkaMatrix, VarkaTestWatchdog, VarkaZoneTable}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm
import org.apache.spark.sql.execution.varka.VarkaColumnRange
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{DateType, IntegerType, StructField, StructType, TimestampNTZType, TimestampType}

/**
 * The conversions by the session time zone (VARKA-657, VARKA-690) through a query, for what only
 * a session has: the cache, the plan and its metrics, `EXPLAIN`, and the session's own zone
 * reaching the task. That each field is right is `VarkaTimestampZoneSuite`'s, which has no session.
 */
class VarkaTimestampZoneQuerySuite
    extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {

  private val zoneKey = SQLConf.SESSION_LOCAL_TIMEZONE.key
  private val batchKey = SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key
  private val losAngeles = "America/Los_Angeles"

  /** Rows of a cached batch. */
  private val batchRows = 4

  /**
   * Three batches. In Los Angeles the first spans no change of offset, the second three, from a
   * winter to the summer after the next one, and the third one.
   */
  private val batches: Seq[String] = Seq(
    "2021-06-01T00:00:00Z", "2021-06-02T09:59:59.999999Z", null, "2021-06-30T23:30:00Z",
    "2021-01-15T12:00:00Z", "2021-08-01T12:00:00Z", "2022-01-15T12:00:00Z",
    "2022-06-15T12:00:00Z",
    "2021-11-07T08:59:59.999999Z", "2021-11-07T09:00:00Z", null, "2021-11-08T00:00:00Z")

  /** One batch of a week with no change of offset in any zone here. */
  private val week: Seq[String] =
    Seq("2021-07-05T00:00:00Z", "2021-07-06T06:15:01Z", null, "2021-07-11T23:59:59Z")

  /**
   * Three batches that in Los Angeles span no change of offset, the two of a year, and the six of
   * three years, the last two in no order of time.
   */
  private val forms: Seq[String] = week ++ Seq(
    "2021-12-01T00:00:00Z", "2021-01-01T00:00:00Z", "2021-12-31T12:00:00Z",
    "2021-04-01T00:00:00Z",
    "2023-12-01T00:00:00Z", "2021-01-01T00:00:00Z", "2022-06-01T00:00:00Z",
    "2021-07-01T00:00:00Z")

  /** Forty rows of ten years in no order, one in ten null; each batch spans over six years. */
  private val decade: Seq[String] = Seq.tabulate(40) { i =>
    if (i % 10 == 2) {
      null
    } else {
      LocalDateTime.of(2015 + i * 7 % 10, 1, 1, 0, 0).plusDays(i * 37 % 365)
        .plusSeconds(i * 7919 % 86400).toInstant(ZoneOffset.UTC).toString
    }
  }

  /** Whether this host's ladder ends in the kernel that reads the zone's table. */
  private val hasTable = !VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host())

  private var batchesBefore: Seq[Option[String]] = Nil

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    val schema = StructType(Seq(StructField("i", IntegerType), StructField("ts", TimestampType),
      StructField("ts2", TimestampType), StructField("ntz", TimestampNTZType),
      StructField("d", DateType)))
    batchesBefore = Seq(spark, varkaSpark).map(_.conf.getOption(batchKey))
    for (session <- Seq(spark, varkaSpark)) {
      session.conf.set(batchKey, batchRows.toString)
      for ((name, instants) <- Seq("varka_zone_batches" -> batches, "varka_zone_week" -> week,
          "varka_zone_forms" -> forms, "varka_zone_decade" -> decade,
          "varka_zone_recent" -> week.filter(_ != null))) {
        val rows = instants.zipWithIndex.map { case (text, i) =>
          val instant = Option(text).map(Instant.parse).orNull
          val local = Option(instant).map(LocalDateTime.ofInstant(_, ZoneOffset.UTC)).orNull
          Row(i, instant, instant, local, Option(local).map(_.toLocalDate).orNull)
        }
        session.createDataFrame(session.sparkContext.parallelize(rows, 1), schema)
          .createOrReplaceTempView(name)
        session.catalog.cacheTable(name)
      }
    }
  }

  override protected def afterAll(): Unit = {
    try {
      Seq(spark, varkaSpark).zip(batchesBefore).foreach {
        case (session, Some(value)) => session.conf.set(batchKey, value)
        case (session, None) => session.conf.unset(batchKey)
      }
    } finally {
      super.afterAll()
    }
  }

  /** Runs `body` with kernels that follow two changes of offset in a batch. */
  private def withTwoSteps(body: => Unit): Unit = withZoneForm(ZoneForm.STEPS_2)(body)

  private def withZoneForm(form: ZoneForm)(body: => Unit): Unit = {
    val previous = VarkaColumnarToRowExec.currentEmitOptions
    VarkaColumnarToRowExec.setEmitOptionsForTesting(VarkaMatrix.base.withZoneForm(form))
    try body finally VarkaColumnarToRowExec.setEmitOptionsForTesting(previous)
  }

  /** The rows of a query's first run, and how many tasks of it found or missed their class. */
  private case class Served(rows: Seq[Row], hits: Long, misses: Long)

  /**
   * Runs `query` and checks that kernels computed every batch, then that the answer is the row
   * engine's. The metrics are the first run's: each run of a plan starts them again, and by a
   * second run the class is in the cache whatever its key holds.
   */
  private def served(query: String): Served = {
    val actual = varkaSpark.sql(query)
    val rows = actual.collect().toSeq
    val plan = actual.queryExecution.executedPlan
    assertKernelsRan(plan)
    val node = find(plan)(isVarkaNode).get
    assert(node.metrics("numFallbackBatchesDeclined").value === 0, query)
    val first = Served(rows, node.metrics("numVarkaCacheHits").value,
      node.metrics("numVarkaCacheMisses").value)
    checkAnswer(actual, expectedSql(query, actual))
    first
  }

  test("a cached TIMESTAMP's fields run on the kernel in the session's zone, and the batch that " +
      "spans three changes of offset goes to the row engine alone") {
    withTwoSteps {
      withBothConf(zoneKey, losAngeles) {
        val query =
          "SELECT i, hour(ts) AS h, minute(ts) AS m, second(ts) AS s FROM varka_zone_batches"
        val actual = varkaSpark.sql(query)
        checkAnswer(actual, expectedSql(query, actual))
        val node = find(actual.queryExecution.executedPlan)(isVarkaNode).get
        assert(node.metrics("numVarkaBatches").value === 2)
        assert(node.metrics("numFallbackBatchesDeclined").value === 1)
        val declined = VarkaFallbackReasons.counts(node).asScala.filter(_._2.longValue > 0)
        assert(declined.map { case (reason, n) => reason -> n.longValue } ===
          Map("batch-args" -> 1L))
      }
    }
  }

  test("a cached TIMESTAMP_NTZ is cast to TIMESTAMP on the kernel, and the batch that touches " +
      "three gaps and overlaps goes to the row engine alone") {
    withTwoSteps {
      withBothConf(zoneKey, losAngeles) {
        val query = "SELECT i, CAST(ntz AS TIMESTAMP) AS c FROM varka_zone_batches"
        val actual = varkaSpark.sql(query)
        checkAnswer(actual, expectedSql(query, actual))
        val node = find(actual.queryExecution.executedPlan)(isVarkaNode).get
        assert(node.metrics("numVarkaBatches").value === 2)
        assert(node.metrics("numFallbackBatchesDeclined").value === 1)
      }
    }
  }

  test("the verbose EXPLAIN names the decline of a sum of days on a host of two long lanes, and " +
      "under UTC the sum fuses there") {
    withBothConf("spark.sql.codegen.varka.declineTwoLaneConditions", "true") {
      val query = "SELECT i, ts + INTERVAL '1' DAY AS a, hour(ts) AS h FROM varka_zone_week"
      for ((zone, want) <- Seq(
          losAngeles -> "a: residual (a local time resolved by the gap's end or by the kept offset",
          "UTC" -> "a: fused")) {
        withBothConf(zoneKey, zone) {
          val actual = varkaSpark.sql(query)
          val text = actual.queryExecution.explainString(ExplainMode.fromString("formatted"))
          assert(text.contains(want), text)
          checkAnswer(actual, expectedSql(query, actual))
        }
      }
    }
  }

  test("the plan's metrics name the zone form that served each batch") {
    withZoneForm(ZoneForm.LADDER) {
      // The two-lane cap is the host's reading; off, the eight-step form is taken at any width.
      withBothConf(zoneKey, losAngeles) {
        withBothConf("spark.sql.codegen.varka.declineTwoLaneConditions", "false") {
          val query = "SELECT i, hour(ts) AS h FROM varka_zone_forms"
          val actual = varkaSpark.sql(query)
          checkAnswer(actual, expectedSql(query, actual))
          val node = find(actual.queryExecution.executedPlan)(isVarkaNode).get
          for (form <- Seq("ONE", "STEPS_2", "STEPS_8")) {
            assert(node.metrics(s"numZoneFormBatches[$form]").value === 1, form)
          }
          assert(node.metrics("numZoneFormBatches[TABLE]").value === 0)
          assert(node.metrics("numVarkaBatches").value === 3)
          assert(node.metrics("numFallbackBatchesDeclined").value === 0)
        }
      }
    }
  }

  test("ten years in no order run on the kernel that reads the zone's table, and no batch " +
      "declines") {
    withZoneForm(ZoneForm.LADDER) {
      // The two-lane cap is the host's reading, which would take the table away.
      withBothConf(zoneKey, losAngeles) {
        withBothConf("spark.sql.codegen.varka.declineTwoLaneConditions", "false") {
          val query = "SELECT i, hour(ts) AS h, minute(ts) AS m, second(ts) AS s, " +
            "CAST(ts AS DATE) AS d FROM varka_zone_decade"
          val actual = varkaSpark.sql(query)
          checkAnswer(actual, expectedSql(query, actual))
          val node = find(actual.queryExecution.executedPlan)(isVarkaNode).get
          val count = decade.size / batchRows
          assert(node.metrics("numVarkaBatches").value === (if (hasTable) count else 0))
          assert(node.metrics("numFallbackBatchesDeclined").value === (if (hasTable) 0 else count))
          assert((node.metrics("numZoneFormBatches[TABLE]").value > 0) === hasTable)
          for (form <- Seq("ONE", "STEPS_2", "STEPS_8")) {
            assert(node.metrics(s"numZoneFormBatches[$form]").value === 0, form)
          }
        }
      }
    }
  }

  test("ten years in no order of the casts to TIMESTAMP and of ts plus and minus a day run on " +
      "the kernel that reads the zone's tables, and no batch declines") {
    withZoneForm(ZoneForm.LADDER) {
      withBothConf(zoneKey, losAngeles) {
        // As above; and it would refuse all of these but the first, which is not a kept offset's
        // or a gap's end.
        withBothConf("spark.sql.codegen.varka.declineTwoLaneConditions", "false") {
          for (value <- Seq("CAST(ntz AS TIMESTAMP)", "CAST(d AS TIMESTAMP)",
              "ts + INTERVAL '1' DAY", "ts - INTERVAL '1' DAY",
              "hour(ts + INTERVAL '1' DAY)")) {
            // A week is served by steps on every host.
            served(s"SELECT i, $value AS v FROM varka_zone_week")
            val query = s"SELECT i, $value AS v FROM varka_zone_decade"
            val actual = varkaSpark.sql(query)
            checkAnswer(actual, expectedSql(query, actual))
            val node = find(actual.queryExecution.executedPlan)(isVarkaNode).get
            val count = decade.size / batchRows
            val (byTable, declined) = if (hasTable) (count, 0) else (0, count)
            assert(node.metrics("numVarkaBatches").value === byTable, value)
            assert(node.metrics("numFallbackBatchesDeclined").value === declined, value)
            for (form <- Seq("ONE", "STEPS_2", "STEPS_8")) {
              assert(node.metrics(s"numZoneFormBatches[$form]").value === 0, s"$value, $form")
            }
          }
        }
      }
    }
  }

  test("two session time zones share one kernel class, and each query answers in its own") {
    withTwoSteps {
      val query = "SELECT i, hour(ts) AS h FROM varka_zone_week"
      val first = withBothConf(zoneKey, losAngeles)(served(query))
      // No other query of the suites reads a TIMESTAMP in this zone, so a class keyed on the zone
      // would be missing here.
      val second = withBothConf(zoneKey, "Europe/Paris")(served(query))
      assert(first.rows !== second.rows)
      assert(second.hits > 0 && second.misses === 0, second)
    }
  }

  test("a field of a computed TIMESTAMP runs on the kernel in a zone whose offset changes") {
    val query = "SELECT hour(greatest(ts, ts2)) AS a, hour(ts) AS b FROM varka_zone_week"
    for (zone <- Seq(losAngeles, "UTC")) {
      withBothConf(zoneKey, zone) {
        val text = varkaSpark.sql(query).queryExecution
          .explainString(ExplainMode.fromString("formatted"))
        assert(text.contains("a: fused") && text.contains("b: fused"), text)
        served(query)
      }
    }
  }

  test("a zoned kernel over cached columns runs no pass, and with the cache's ranges off it runs " +
      "one and answers the same") {
    val query = "SELECT i, hour(ts) AS h, second(ts2) AS s, CAST(ntz AS TIMESTAMP) AS c, " +
      "hour(ts + INTERVAL '1' HOUR) AS n FROM varka_zone_week"
    val ofDate = "SELECT i, CAST(d AS TIMESTAMP) AS c FROM varka_zone_week"

    def reads(query: String, on: Boolean): Unit =
      withBothConf(SQLConf.VARKA_CACHED_RANGE_ENABLED.key, on.toString) {
        val (carried, passes) = (VarkaColumnRange.fromStatistics(), VarkaColumnRange.passes())
        served(query)
        assert((VarkaColumnRange.fromStatistics() > carried) === on, query)
        assert((VarkaColumnRange.passes() > passes) === !on, query)
      }

    withBothConf(zoneKey, losAngeles) {
      for (on <- Seq(true, false)) {
        reads(query, on)
        // An x86 host of two long lanes would leave the date's conversion to the row engine.
        withBothConf("spark.sql.codegen.varka.declineTwoLaneConditions", "false") {
          reads(ofDate, on)
        }
      }
    }
  }

  private val oldDefault = "TIMESTAMP '1970-01-01 00:00:00'"

  test("a field over coalesce or greatest with an old default runs on the kernel, every entry, " +
      "where the batch has no null") {
    val query = "SELECT i + 1 AS n, hour(ts) AS h, " +
      s"hour(coalesce(ts, $oldDefault)) AS c, hour(greatest(ts, $oldDefault)) AS g " +
      "FROM varka_zone_recent"
    withBothConf(zoneKey, losAngeles) {
      served(query)
    }
  }

  test("a null under an old default takes that batch to the row engine by name") {
    // Before 1900, so outside the zone's table too.
    val query = "SELECT hour(coalesce(ts, TIMESTAMP '1890-01-01 00:00:00')) AS c " +
      "FROM varka_zone_week"
    withBothConf(zoneKey, losAngeles) {
      val actual = varkaSpark.sql(query)
      checkAnswer(actual, expectedSql(query, actual))
      val node = find(actual.queryExecution.executedPlan)(isVarkaNode).get
      assert(node.metrics("numFallbackBatchesDeclined").value === 1)
      val declined = VarkaFallbackReasons.counts(node).asScala.filter(_._2.longValue > 0)
      assert(declined.map { case (reason, n) => reason -> n.longValue } === Map("batch-args" -> 1L))
    }
  }

  test("a null under a default of 1970 is served by the zone's table, where the host has one") {
    val query = s"SELECT hour(coalesce(ts, $oldDefault)) AS c FROM varka_zone_week"
    withZoneForm(ZoneForm.LADDER) {
      withBothConf(zoneKey, losAngeles) {
        withBothConf("spark.sql.codegen.varka.declineTwoLaneConditions", "false") {
          val actual = varkaSpark.sql(query)
          checkAnswer(actual, expectedSql(query, actual))
          val node = find(actual.queryExecution.executedPlan)(isVarkaNode).get
          val served = if (hasTable) 1 else 0
          assert(node.metrics("numZoneFormBatches[TABLE]").value === served)
          assert(node.metrics("numFallbackBatchesDeclined").value === 1 - served)
        }
      }
    }
  }

  test("a CASE with a literal branch is left to the row engine alone") {
    val query = s"SELECT hour(ts) AS a, hour(CASE WHEN i > 0 THEN ts ELSE $oldDefault END) AS b " +
      "FROM varka_zone_week"
    withBothConf(zoneKey, losAngeles) {
      val text = varkaSpark.sql(query).queryExecution
        .explainString(ExplainMode.fromString("formatted"))
      assert(text.contains("a: fused"), text)
      assert(text.contains("b: residual (a time zone whose offset changes, over a CASE"), text)
      served(query)
    }
  }

  test("convert_timezone runs on the kernel, and with no source zone reads the session's") {
    val query = "SELECT i, convert_timezone('Europe/Amsterdam', ntz) AS a, " +
      s"convert_timezone('$losAngeles', 'UTC', ntz) AS b FROM varka_zone_week"
    val answers = Seq(losAngeles, "UTC").map { zone =>
      withBothConf(zoneKey, zone) {
        val text = varkaSpark.sql(query).queryExecution
          .explainString(ExplainMode.fromString("formatted"))
        assert(text.contains("a: fused") && text.contains("b: fused"), text)
        served(query).rows
      }
    }
    assert(answers.head.map(_.get(1)) !== answers.last.map(_.get(1)))
    assert(answers.head.map(_.get(2)) === answers.last.map(_.get(2)))
  }

  test("convert_timezone of a zone id that names no zone raises Spark's error beside a kernel") {
    for (zones <- Seq("'Nowhere/Land', 'UTC'", "'UTC', 'Nowhere/Land'");
        s <- Seq(spark, varkaSpark)) {
      val query =
        s"SELECT hour(ntz) AS h, convert_timezone($zones, ntz) AS v FROM varka_zone_week"
      val df = s.sql(query)
      if (s eq varkaSpark) {
        assert(find(df.queryExecution.executedPlan)(isVarkaNode).isDefined, query)
      }
      val e = intercept[Exception](df.collect())
      val raised = Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).collectFirst {
        case t: SparkDateTimeException => t.getCondition
      }
      assert(raised === Some("INVALID_TIMEZONE"), s"$query: $e")
    }
  }

  test("a field of ts plus an hour runs on the kernel over a cached table") {
    withBothConf(zoneKey, losAngeles) {
      val query = "SELECT i, hour(ts + INTERVAL '1' HOUR) AS h FROM varka_zone_week"
      served(query)
      val actual = varkaSpark.sql(query)
      actual.collect()
      val node = find(actual.queryExecution.executedPlan)(isVarkaNode).get
      assert(node.metrics("numVarkaBatches").value > 0)
    }
  }
}
