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

import org.apache.spark.sql.{QueryTest, Row, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaKernelPlan, VarkaMatrix, VarkaMatrixRuns, VarkaTestWatchdog}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types._

/**
 * A cached table of nanosecond timestamps, `varka_ns`, on both sessions, and the comparison of a
 * query's kernels over it with the row engine, for the suites of one group of functions each.
 *
 * The table holds `i`, a row number; `k`, a small count; `q`, a count of either sign past a
 * microsecond's thousand; `d`, a date; `dt` and `ym`, an interval of each kind; `n7` to `n9` and
 * `z7` to `z9`, one value a row as `TIMESTAMP_NTZ(p)` and `TIMESTAMP_LTZ(p)`; and `nw` and `zw`,
 * another row's value of 9 digits, with `tm` its `TIME(9)`.
 */
trait VarkaNanosTable extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {

  /**
   * Four rows a cached batch: both sides of the epoch and the ends of a microsecond; the change of
   * America/Los_Angeles in March 2021, with a null; the change in November, whose hour comes
   * twice; local times in the hour that March skips and in the one that November repeats; the ends
   * of a day, a month and a year; and nulls alone. No batch of either column spans more than two
   * changes of offset, which a kernel follows on every host.
   */
  private val texts: Seq[String] = Seq(
    "1969-12-31 23:59:59.999999999", "1970-01-01 00:00:00", "1970-01-01 00:00:00.000000001",
    "1969-12-31 23:59:59.999999",
    "2021-03-14 09:59:59.999999999", "2021-03-14 10:00:00", null, "2021-03-14 10:00:00.000000999",
    "2021-11-07 08:30:00.123456789", "2021-11-07 09:30:00.123456789", "2021-11-07 09:00:00.5",
    "2021-11-07 08:59:59.999999901",
    "2021-03-14 01:59:59.999999999", "2021-03-14 02:30:00.000000001", "2021-11-07 01:30:00.5",
    "2021-11-07 01:59:59.999999999",
    "2020-02-29 23:59:59.999999999", "2020-12-31 00:00:00.000000500", "2021-01-31 12:34:56.789",
    null,
    null, null, null, null)

  protected val precisions: Seq[Int] = Seq(7, 8, 9)

  private def cacheTable(session: SparkSession): Unit = {
    // The second text is the next row's of the batch, so a null meets a value and a null.
    val others = texts.grouped(4).flatMap(batch => batch.tail :+ batch.head).toSeq
    val rows = texts.zip(others).zipWithIndex.map { case ((s, w), i) =>
      Row(i, if (i % 7 == 3) null else i % 5 - 2, if (i % 6 == 4) null else (i - 9) * 1234567L,
        s, w)
    }
    val schema = StructType(Seq(StructField("i", IntegerType), StructField("k", IntegerType),
      StructField("q", LongType), StructField("s", StringType), StructField("w", StringType)))
    val columns = Seq("i", "k", "q", "CAST(w AS DATE) AS d",
      "make_dt_interval(k, k, k, k + 0.000001) AS dt", "make_ym_interval(k, k) AS ym",
      "CAST(w AS TIMESTAMP_NTZ(9)) AS nw", "CAST(concat(w, 'Z') AS TIMESTAMP_LTZ(9)) AS zw",
      "CAST(CAST(w AS TIMESTAMP_NTZ(9)) AS TIME(9)) AS tm") ++
      precisions.flatMap(p => Seq(s"CAST(s AS TIMESTAMP_NTZ($p)) AS n$p",
        s"CAST(concat(s, 'Z') AS TIMESTAMP_LTZ($p)) AS z$p"))
    session.createDataFrame(session.sparkContext.parallelize(rows, 1), schema)
      .selectExpr(columns: _*).createOrReplaceTempView("varka_ns")
    session.catalog.cacheTable("varka_ns")
    assert(session.table("varka_ns").count() === texts.length)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    withBothConf(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED.key, "true") {
      withBothConf(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH.key, "4") {
        Seq(spark, varkaSpark).foreach(cacheTable)
      }
    }
  }

  /**
   * Runs `body` under each ANSI mode with the session zone `zone` on both sessions, and with
   * `java.time` values in the collected rows. A DataFrame picks its row encoder from the active
   * session's settings, and the shared sessions leave none active. The kernels follow a zone's
   * changes in the default form, since some configurations take a form that leaves a batch with a
   * change to the row engine.
   */
  protected def inZone(zone: String)(body: => Unit): Unit = {
    val before = SparkSession.getActiveSession
    val options = VarkaColumnarToRowExec.currentEmitOptions
    SparkSession.setActiveSession(varkaSpark)
    VarkaColumnarToRowExec.setEmitOptionsForTesting(
      VarkaMatrix.base.withZoneForm(ZoneForm.LADDER))
    try {
      for (ansi <- Seq("true", "false")) {
        withBothConf(SQLConf.ANSI_ENABLED.key, ansi) {
          withBothConf(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED.key, "true") {
            withBothConf(SQLConf.DATETIME_JAVA8API_ENABLED.key, "true") {
              // A host of two long lanes refuses some of these forms for their speed alone.
              withBothConf(SQLConf.VARKA_DECLINE_TWO_LANE_CONDITIONS.key, "false") {
                withBothConf(SQLConf.SESSION_LOCAL_TIMEZONE.key, zone)(body)
              }
            }
          }
        }
      }
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(options)
      before match {
        case Some(active) => SparkSession.setActiveSession(active)
        case None => SparkSession.clearActiveSession()
      }
    }
  }

  /**
   * `entries` over the table: every one runs in a kernel, none of which declines a batch, and
   * answers as the row engine does. A query holds four of them, since a kernel's budgets leave a
   * longer list's last entries to the row engine under some configurations.
   */
  protected def checkServed(entries: Seq[String]): Unit = for (some <- entries.grouped(4)) {
    withClue(some.mkString("", "; ", ": ")) {
      val plan = checkAnswers(some)
      assertFused(plan)
      assertKernelsRan(plan)
      val node = collectFirst(plan) { case v if isVarkaNode(v) => v }.get
      assert(node.metrics("numResidualEntries").value === 0L)
      assert(node.metrics("numFallbackBatchesDeclined").value === 0L)
    }
  }

  /** Holds the answers of `entries` alone, whichever engine gives them, and returns the plan. */
  protected def checkAnswers(entries: Seq[String]): SparkPlan = {
    val list = entries.zipWithIndex.map { case (e, n) => s"$e AS v$n" }
    val query = s"SELECT i, ${list.mkString(", ")} FROM varka_ns"
    val actual = varkaSpark.sql(query)
    checkAnswer(actual, expectedSql(query, actual))
    actual.queryExecution.executedPlan
  }

  /**
   * Whether the configuration under test counts the long lanes. One that does not leaves an entry
   * that reads or writes the nanoseconds within a microsecond to the row engine.
   */
  protected val pairsFuse: Boolean =
    !VarkaMatrixRuns.isUnbakedWidthDecline(VarkaMatrix.base, VarkaKernelPlan.NO_BAKED_LONG_LANES)

  /** [[checkServed]] of entries that read or write both words, or their answers alone. */
  protected def checkPairs(entries: Seq[String]): Unit =
    if (pairsFuse) checkServed(entries) else checkAnswers(entries)
}
