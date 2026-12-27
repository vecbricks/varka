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

import org.apache.spark.sql.{QueryTest, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog

/**
 * A column that is NULL on every row of a batch, beside a calculation that fails on one row. The
 * result is NULL on every row, but Spark evaluates the calculation before it reaches the NULL
 * operand and raises, so the kernel may not answer the batch by its all-null shortcut.
 */
class VarkaAllNullShortcutSuite extends QueryTest with VarkaMaybeThrows with VarkaTestWatchdog {

  /** Row 5 holds the values that fail; the columns named `n...` are NULL on every row. */
  private val table =
    "SELECT if(id = 5, 9223372036854775807L, id) AS a, 1L AS b, " +
    "CAST(NULL AS BIGINT) AS n, " +
    "CAST(if(id = 5, 2147483647, id) AS INT) AS i, 1 AS j, CAST(NULL AS INT) AS ni, " +
    "make_ym_interval(0, CAST(if(id = 5, 2147483647, 1) AS INT)) AS ym, " +
    "make_ym_interval(0, 1) AS ym1, CAST(NULL AS INTERVAL YEAR TO MONTH) AS nym, " +
    "if(id = 5, INTERVAL '106751991 04:00:54.775807' DAY TO SECOND, " +
    "INTERVAL '1' SECOND) AS dt, INTERVAL '1' SECOND AS dt1, " +
    "CAST(NULL AS INTERVAL DAY TO SECOND) AS ndt, " +
    "DATE'2024-01-31' AS d, CAST(NULL AS DATE) AS nd, " +
    "CAST(if(id = 5, 2000000000, 1) AS INT) AS m, " +
    "CAST(if(id = 5, 30, 1) AS INT) AS dd, " +
    "if(id = 5, 0.0D, 2.0D) AS z, 1.5D AS x, if(id = 5, 1e300D, 2.0D) AS big, " +
    "CAST(NULL AS DOUBLE) AS nx FROM range(0, 64, 1, 1)"

  private def cache(session: SparkSession): Unit = {
    session.sql(table).createOrReplaceTempView("varka_all_null")
    session.catalog.cacheTable("varka_all_null")
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cache(spark)
    cache(varkaSpark)
  }

  /** Spark raises on `expression`, and the query with the kernel in its plan raises the same. */
  private def checkRaises(expression: String): Unit = {
    val query = s"SELECT $expression AS r FROM varka_all_null"
    val (onVarka, plan) = runOutcome(varkaSpark, query)
    val onSpark = expectedOutcome(query, plan)
    assert(onSpark.isInstanceOf[VarkaMaybeThrows.Raised], s"$query: Spark answered $onSpark")
    VarkaMaybeThrows.difference(onSpark, onVarka).foreach(d => fail(s"$query\n$d"))
    assertFused(plan.get)
  }

  test("an overflow beside an all-NULL column raises, for BIGINT, INT, intervals and dates") {
    withAnsi(true) {
      Seq("(a + b) + n", "(i + j) + ni", "n + (a + b) + (a + b)").foreach(checkRaises)
    }
    // Interval arithmetic and date_add raise on overflow in both modes.
    for (ansi <- Seq(true, false)) withAnsi(ansi) {
      Seq("(ym + ym1) + nym", "(dt + dt1) + ndt", "datediff(date_add(d, i), nd)")
        .foreach(checkRaises)
    }
  }

  test("a failed date, cast or division check beside an all-NULL column raises") {
    withAnsi(true) {
      Seq(
        "datediff(add_months(d, m), nd)",
        "datediff(make_date(2023, 2, dd), nd)",
        "CAST(big AS INT) + ni",
        "(x / z) + nx").foreach(checkRaises)
    }
  }

  test("an all-NULL column over operands that cannot fail answers NULL on every row") {
    for (ansi <- Seq(true, false)) withAnsi(ansi) {
      // The same shapes with NULL in the place of the failing operand, so no row can fail.
      // One query for each lane, so that each is one kernel's.
      for (list <- Seq("(b + b) + n AS a",
          "(j + j) + ni AS a, (ym1 + ym1) + nym AS b, datediff(d, nd) AS c")) {
        val query = s"SELECT $list FROM varka_all_null"
        val actual = varkaSpark.sql(query)
        assertFused(actual.queryExecution.executedPlan)
        checkAnswer(actual, expectedSql(query, actual))
        assertKernelsRan(actual.queryExecution.executedPlan)
      }
    }
  }
}
