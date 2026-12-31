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

import org.apache.spark.SparkDateTimeException
import org.apache.spark.sql.{QueryTest, Row, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.execution.columnar.InMemoryTableScanExec
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{IntegerType, LongType, StructField, StructType}

/**
 * The `TIMESTAMP` lane (VARKA-656) through a query, against the row engine: comparisons, `IN` and
 * the null tests as filters, the choices as projections, and a Varka projection through Spark's
 * cache. None of these forms reads a time zone, so a kernel answers alike whatever the session
 * zone and the label of the cached vector are. The zone loop below shows the answers under three
 * zones; `VarkaTimestampTwinSuite` is what holds that no zone is read.
 */
class VarkaTimestampSuite extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {

  /**
   * The long's ends and their neighbours, the epoch's neighbours, the first and the last instant of
   * the years 0001 and 9999, the two changes of America/Los_Angeles in 2021 with the microsecond
   * before each, and nulls.
   */
  private val values: Seq[java.lang.Long] = Seq[java.lang.Long](Long.MinValue, Long.MinValue + 1,
    -1L, 0L, 1L, Long.MaxValue - 1, Long.MaxValue, -62135596800000000L, 253402300799999999L,
    1615715999999999L, 1615716000000000L, 1636275599999999L, 1636275600000000L, null, null, null)

  /**
   * 20 rows of `(i, v, w)`: `v` is `values` and then four nulls, `w` is `values` moved by one row
   * and then `0`, `1`, null, `-1`. So every value meets its neighbour, a null meets a value and a
   * null, and the last batch of four has no live `v`.
   */
  private def rows: Seq[Row] = {
    val v = values ++ Seq.fill[java.lang.Long](4)(null)
    val w = values.tail ++ Seq(values.head) ++ Seq[java.lang.Long](0L, 1L, null, -1L)
    v.zip(w).zipWithIndex.map { case ((a, b), i) => Row(i, a, b) }
  }

  private val schema = StructType(Seq(StructField("i", IntegerType), StructField("v", LongType),
    StructField("w", LongType)))

  /** Four rows a cached batch. */
  private val batchKey = SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key

  private def cache(session: SparkSession): Unit = {
    session.createDataFrame(session.sparkContext.parallelize(rows, 1), schema)
      .selectExpr("i", "timestamp_micros(v) AS ts", "timestamp_micros(w) AS ts2")
      .createOrReplaceTempView("varka_ts")
    session.catalog.cacheTable("varka_ts")
  }

  private var batchesBefore: Seq[Option[String]] = Nil

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    batchesBefore = Seq(spark, varkaSpark).map(_.conf.getOption(batchKey))
    for (session <- Seq(spark, varkaSpark)) {
      session.conf.set(batchKey, "4")
      cache(session)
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

  private def varkaNode(plan: SparkPlan): SparkPlan =
    collectFirst(plan) { case v if isVarkaNode(v) => v }.getOrElse(fail(s"no Varka node:\n$plan"))

  /** `query` fused and answered as the row engine answers, with no batch declined. */
  private def checkServed(query: String): Unit = {
    val actual = varkaSpark.sql(query)
    val plan = actual.queryExecution.executedPlan
    assertFused(plan)
    checkAnswer(actual, expectedSql(query, actual))
    assertKernelsRan(plan)
    val declined = varkaNode(plan).metrics("numFallbackBatchesDeclined").value
    assert(declined === 0L, s"$query: $declined batch(es) declined")
  }

  /**
   * Runs `body` with the session zone `zone` on both sessions, and with `java.time` values in the
   * collected rows: an `Instant` holds every long of microseconds, and `java.sql.Timestamp` does
   * not. A DataFrame picks its row encoder from the active session's settings, and the shared
   * sessions leave none active, so one is made active here; both have the same setting.
   */
  private def inZone(zone: String)(body: => Unit): Unit = {
    val before = SparkSession.getActiveSession
    SparkSession.setActiveSession(varkaSpark)
    try {
      withBothConf(SQLConf.DATETIME_JAVA8API_ENABLED.key, "true") {
        withBothConf(SQLConf.SESSION_LOCAL_TIMEZONE.key, zone)(body)
      }
    } finally {
      before match {
        case Some(active) => SparkSession.setActiveSession(active)
        case None => SparkSession.clearActiveSession()
      }
    }
  }

  test("a TIMESTAMP filter fuses and answers as the row engine does, under UTC, a fixed offset " +
      "and a zone with changes") {
    val conditions = Seq(
      "ts < ts2",
      "ts = TIMESTAMP '2021-03-14 10:00:00Z'",
      "ts <=> ts2",
      "ts IN (TIMESTAMP '2021-03-14 09:59:59.999999Z', TIMESTAMP '2021-11-07 09:00:00Z')",
      "ts IS NULL",
      "ts BETWEEN ts2 AND TIMESTAMP '2100-01-01 00:00:00Z'")
    for (zone <- Seq("UTC", "+05:45", "America/Los_Angeles")) inZone(zone) {
      conditions.foreach(c => checkServed(s"SELECT i FROM varka_ts WHERE $c"))
    }
  }

  test("from_utc_timestamp and to_utc_timestamp of a zone id that names no zone raise Spark's " +
      "error beside a kernel") {
    for (f <- Seq("from_utc_timestamp", "to_utc_timestamp"); s <- Seq(spark, varkaSpark)) {
      val query = s"SELECT greatest(ts, ts2) AS g, $f(ts, 'Nowhere/Land') AS v FROM varka_ts"
      val df = s.sql(query)
      if (s eq varkaSpark) varkaNode(df.queryExecution.executedPlan)
      val e = intercept[Exception](df.collect())
      val raised = Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null).collectFirst {
        case t: SparkDateTimeException => t.getCondition
      }
      assert(raised === Some("INVALID_TIMEZONE"), s"$query: $e")
    }
  }

  test("a TIMESTAMP choice is written by the kernel and read back as the row engine's") {
    val choices = Seq(
      "greatest(ts, ts2)",
      "least(ts, ts2)",
      "CASE WHEN ts < ts2 THEN ts ELSE ts2 END",
      "CASE WHEN ts < ts2 THEN ts END",
      "coalesce(ts, ts2)",
      "nullif(ts, ts2)")
    inZone("America/Los_Angeles") {
      choices.foreach(e => checkServed(s"SELECT i, $e AS g FROM varka_ts"))
    }
  }

  // The answers at every edge are VarkaTimestampEpochSuite's, with no session.
  test("the conversions with the epoch and the hashes of a TIMESTAMP are served through a query") {
    // Set, so that a host of two long lanes builds the kernels it would leave to the row engine.
    withBothConf(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false") {
      inZone("America/Los_Angeles") {
        checkServed("SELECT i, unix_seconds(ts) AS s, unix_millis(ts) AS m, " +
          "unix_micros(ts) AS u, timestamp_seconds(i) AS a, timestamp_millis(i) AS b, " +
          "timestamp_micros(unix_micros(ts)) AS c, hash(ts, ts2) AS h, xxhash64(ts, ts2) AS x " +
          "FROM varka_ts")
      }
    }
  }

  test("timestamp_seconds past a long raises through a query as the row engine does") {
    // The least instant's whole seconds, rounded down, are one second below a long's.
    val query = "SELECT timestamp_seconds(unix_seconds(ts)) AS v FROM varka_ts"
    withBothConf(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false") {
      for (s <- Seq(spark, varkaSpark)) {
        val df = s.sql(query)
        if (s eq varkaSpark) assertFused(df.queryExecution.executedPlan)
        val e = intercept[Exception](df.collect())
        assert(Iterator.iterate[Throwable](e)(_.getCause).takeWhile(_ != null)
          .exists(_.isInstanceOf[ArithmeticException]), e)
      }
    }
  }

  test("a cached Varka projection of a TIMESTAMP reads back as the row engine's") {
    val q = "SELECT i, greatest(ts, ts2) AS g FROM varka_ts"
    inZone("Asia/Kathmandu") {
      // Collected before anything is cached, so that both sides read `varka_ts` alone.
      val expected = expectedRows(q)
      val df = varkaSpark.sql(q)
      df.cache()
      try {
        checkAnswer(df, expected)
        // The plan that filled the cache: a kernel built what was read back.
        val built = collectFirst(df.queryExecution.executedPlan) {
          case scan: InMemoryTableScanExec => scan.relation.cachedPlan
        }.getOrElse(fail("the query does not read the projection's cache"))
        assertFused(built)
        assertKernelsRan(built)
      } finally {
        df.unpersist()
      }
    }
  }
}
