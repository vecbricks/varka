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

import java.time.LocalDate

import org.apache.spark.SparkArithmeticException
import org.apache.spark.sql.{QueryTest, Row, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.catalyst.util.DateTimeConstants
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{DateType, IntegerType, StructField, StructType}

/**
 * `d1 - d2` over dates, which Spark types as a day-time interval in microseconds, against the row
 * engine. Spark computes `multiplyExact(subtractExact(end, start), MICROS_PER_DAY)` with no ANSI
 * switch, so it raises where either call overflows; the kernel widens both dates, guards the day
 * count to the largest one whose product is a long, and declines the batch outside it, which
 * leaves the row engine to raise its own error on the row. The overflow tests run both engines
 * and compare outcomes, rows or error; the `datediff` test also names Spark's
 * `DATETIME_OVERFLOW` condition. `datediff` raises
 * `DATETIME_OVERFLOW` where its day count leaves INT, in every mode; its kernel rests on the
 * column bound, or checks the subtraction where no bound covers an operand.
 */
class VarkaDateMinusDateSuite extends QueryTest with VarkaMaybeThrows with VarkaTestWatchdog {

  private val maxDays = Long.MaxValue / DateTimeConstants.MICROS_PER_DAY

  private def day(n: Long): LocalDate = LocalDate.ofEpochDay(n)

  private val schema = StructType(Seq(
    StructField("d1", DateType), StructField("d2", DateType), StructField("i", IntegerType)))

  /** Pairs well inside the guard, with a null in either column on some rows. */
  private def pairRows: Seq[Row] = (0 until 5000).map { i =>
    val d1 = if (i % 7 == 3) null else day((i * 9973L) % 2000000 - 1000000)
    val d2 = if (i % 11 == 5) null else day((i * 7919L) % 2000000 - 1000000)
    Row(d1, d2, i)
  }

  /** The edges of the guard that still succeed, and nulls beside values past them. */
  private def edgeRows: Seq[Row] = Seq(
    Row(day(maxDays), day(0), 0),
    Row(day(0), day(maxDays), 1),
    Row(day(maxDays - 1), day(-1), 2),
    Row(null, day(Int.MinValue), 3),
    Row(day(Int.MaxValue), null, 4),
    Row(null, null, 5),
    Row(day(5), day(3), 6))

  private def overflowTables: Map[String, Seq[Row]] = Map(
    "varka_dmd_past" -> Seq(Row(day(maxDays + 1), day(0), 0), Row(day(1), day(0), 1)),
    "varka_dmd_past_negative" -> Seq(Row(day(0), day(maxDays + 1), 0), Row(day(1), day(0), 1)),
    "varka_dmd_int_wrap" -> Seq(Row(day(Int.MaxValue), day(Int.MinValue), 0),
      Row(day(1), day(0), 1)),
    "varka_dmd_int_wrap_negative" -> Seq(Row(day(Int.MinValue), day(Int.MaxValue), 0),
      Row(day(1), day(0), 1)),
    "varka_dmd_int_min" -> Seq(Row(day(Int.MinValue), day(0), 0), Row(day(1), day(0), 1)),
    // Each day moved by its `i` leaves INT, and a wrapping add would answer a day near 1970.
    "varka_dmd_wrap_back" -> Seq(Row(day(Int.MaxValue), day(0), Int.MaxValue),
      Row(day(1), day(0), 1)),
    "varka_dmd_wrap_back_negative" -> Seq(Row(day(Int.MinValue), day(0), Int.MinValue),
      Row(day(1), day(0), 1)))

  private def cache(session: SparkSession): Unit = {
    val tables = Map("varka_dmd_pairs" -> pairRows, "varka_dmd_edges" -> edgeRows) ++
      overflowTables
    for ((name, rows) <- tables) {
      session.createDataFrame(session.sparkContext.parallelize(rows, 1), schema)
        .createOrReplaceTempView(name)
      session.catalog.cacheTable(name)
    }
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cache(spark)
    cache(varkaSpark)
  }

  /**
   * The kernel serves the query and agrees with the row engine. Every table this is run over is
   * inside the guard, so no batch may be declined either: a declined batch would be the row engine
   * answering, which `checkAnswer` alone cannot tell from the kernel.
   */
  private def checkFused(query: String): Unit = {
    val actual = varkaSpark.sql(query)
    val plan = actual.queryExecution.executedPlan
    assertFused(plan)
    checkAnswer(actual, expectedSql(query, actual))
    assertKernelsRan(plan)
    val node = collectFirst(plan) { case v if isVarkaNode(v) => v }.get
    val declined = node.metrics("numFallbackBatchesDeclined").value
    assert(declined === 0L, s"$query: $declined batch(es) declined inside the guard's range")
  }

  test("d1 - d2 agrees with the row engine over pairs with nulls, in either order") {
    checkFused("SELECT d1 - d2 AS v FROM varka_dmd_pairs")
    checkFused("SELECT d2 - d1 AS v FROM varka_dmd_pairs")
    checkFused("SELECT d1 - d1 AS v, d1 - d2 AS w FROM varka_dmd_pairs")
  }

  test("d1 - d2 answers the guard's own edges and a null beside a value past them") {
    checkFused("SELECT d1 - d2 AS v FROM varka_dmd_edges")
    checkFused("SELECT d2 - d1 AS v FROM varka_dmd_edges")
  }

  test("a day count past the multiply's range raises the row engine's error, from either side") {
    for (table <- overflowTables.keys.toSeq.sorted) {
      val query = s"SELECT d1 - d2 AS v FROM $table"
      // Fused first, so the error below is the decline handing the batch to the row engine and
      // not a query that never reached the kernel.
      assertFused(varkaSpark.sql(query).queryExecution.executedPlan)
      assert(checkSparkAnswerMaybeThrows(query).isInstanceOf[VarkaMaybeThrows.Raised],
        s"$query: the row engine answered where Spark raises")
    }
  }

  test("datediff is not date - date: an int day count, fused over the column bound") {
    val query = "SELECT datediff(d1, d2) AS v FROM varka_dmd_pairs"
    val actual = varkaSpark.sql(query)
    val plan = actual.queryExecution.executedPlan
    assertFused(plan)
    checkAnswer(actual, expectedSql(query, actual))
    assert(actual.schema.head.dataType === IntegerType)
    // The pairs reach back to day -1000000, before 0001-01-01: the column bound the
    // day count rests on, so a batch holding them declines and the row engine answers.
    val node = collectFirst(plan) { case v if isVarkaNode(v) => v }.get
    assert(node.metrics("numFallbackBatchesDeclined").value > 0L)
  }

  test("datediff and d1 - d2 raise Spark's DATETIME_OVERFLOW where the day count " +
      "leaves INT, with ANSI on and off") {
    val tables = Seq("varka_dmd_int_wrap", "varka_dmd_int_wrap_negative")
    val exprs = Seq("datediff(d1, d2)", "datediff(date_add(d1, i), d2)", "d1 - d2")
    for (ansi <- Seq(true, false)) {
      withAnsi(enabled = ansi) {
        for (table <- tables; expr <- exprs) {
          val query = s"SELECT $expr AS v FROM $table"
          // Fused first, so the error is the decline handing the batch to the row
          // engine and not a query that never reached the kernel.
          assertFused(varkaSpark.sql(query).queryExecution.executedPlan)
          val raised = checkSparkRaisesTheSame[SparkArithmeticException](query)
          assert(raised.condition === "DATETIME_OVERFLOW", s"$query, ANSI $ansi")
        }
      }
    }
  }

  test("date_add and date_sub raise Spark's DATETIME_OVERFLOW where the day leaves INT, with " +
      "ANSI on and off") {
    // A literal shift, a column shift, and a column shift under a calendar field, whose own guard
    // would pass a day that wrapped back beside 1970.
    val past = Seq("date_add(d1, 1)", "date_sub(d1, -1)", "date_add(d1, i)",
      "year(date_add(d1, i))", "datediff(date_add(d1, i), d2)", "date_sub(date_add(d1, 1), 1)")
      .map("varka_dmd_wrap_back" -> _)
    val before = Seq("date_add(d1, -1)", "date_sub(d1, 1)", "date_add(d1, i)",
      "year(date_add(d1, i))").map("varka_dmd_wrap_back_negative" -> _)
    for (ansi <- Seq(true, false)) {
      withAnsi(enabled = ansi) {
        for ((table, expr) <- past ++ before) {
          val query = s"SELECT $expr AS v FROM $table"
          assertFused(varkaSpark.sql(query).queryExecution.executedPlan)
          val raised = checkSparkRaisesTheSame[SparkArithmeticException](query)
          assert(raised.condition === "DATETIME_OVERFLOW", s"$query, ANSI $ansi")
        }
      }
    }
  }

  test("a try_ form of date and interval arithmetic answers its NULLs as the row engine does") {
    // Its NULL is on a row whose operands are not null. The date forms stay on the row engine;
    // two intervals add in a kernel that nulls the overflowing lane.
    val exprs = Seq("try_add(d1, i)", "try_add(d1, i) IS NULL", "try_subtract(d1, -i)",
      "coalesce(try_add(d1, i), d2)", "try_subtract(d1, d2) IS NULL") ++
      // Two intervals add as a plain Add in the TRY mode, which fuses.
      Seq("%s", "%s IS NULL", "%s IS NOT NULL", "coalesce(%s, INTERVAL '7' MONTH)").map(
        _.format("try_add(CAST(i AS INTERVAL MONTH), CAST(i AS INTERVAL MONTH))"))
    for (ansi <- Seq(true, false)) {
      withAnsi(enabled = ansi) {
        for (expr <- exprs) {
          val query = s"SELECT $expr AS v FROM varka_dmd_wrap_back"
          checkAnswer(varkaSpark.sql(query), expectedSql(query, varkaSpark.sql(query)))
        }
      }
    }
  }

  test("date - date under the legacy interval setting is a CalendarInterval and stays unfused") {
    val key = SQLConf.LEGACY_INTERVAL_ENABLED.key
    val query = "SELECT d1 - d2 AS v FROM varka_dmd_pairs"
    for (session <- Seq(spark, varkaSpark)) session.conf.set(key, "true")
    try {
      val actual = varkaSpark.sql(query)
      assertNotFused(actual.queryExecution.executedPlan)
      checkAnswer(actual, expectedSql(query, actual))
    } finally {
      for (session <- Seq(spark, varkaSpark)) session.conf.unset(key)
    }
  }
}
