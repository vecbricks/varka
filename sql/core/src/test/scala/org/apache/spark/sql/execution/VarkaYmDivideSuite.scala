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

import java.time.Period

import org.apache.spark.SparkArithmeticException
import org.apache.spark.sql.{QueryTest, Row, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaIntervalCompiler
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.PinsDefaults
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{IntegerType, StructField, StructType, YearMonthIntervalType}

/**
 * `ym / num` for a literal integral `num`, the two YEAR-unit casts, and the errors of
 * `make_ym_interval` and `make_dt_interval` over int columns, against the row engine.
 * Spark rounds the quotient half away from zero (`IntMath.divide(.., HALF_UP)`) and raises on a
 * zero divisor and on `Int.MinValue / -1`; the kernel keeps the rounding on the int lane and
 * leaves both errors to the row engine, so the error tests run both engines and compare what each
 * did rather than naming an exception class. Beside them, `try_multiply(ym, k)`, NULL where the
 * product leaves the int (VARKA-103).
 */
class VarkaYmDivideSuite extends QueryTest with VarkaMaybeThrows with VarkaTestWatchdog {

  private val yearOnly = YearMonthIntervalType(YearMonthIntervalType.YEAR,
    YearMonthIntervalType.YEAR)
  private val monthOnly = YearMonthIntervalType(YearMonthIntervalType.MONTH,
    YearMonthIntervalType.MONTH)

  private val schema = StructType(Seq(
    StructField("ym", YearMonthIntervalType()), StructField("ymy", yearOnly),
    StructField("ymm", monthOnly), StructField("i", IntegerType)))

  private def months(n: Int): Period = Period.ofMonths(n)

  /**
   * Month counts that put the quotient on both sides of every half point for the small divisors
   * (a dense run around zero), spread across the range, at its edges, with a null on some rows.
   */
  private def rows: Seq[Row] = {
    val edges = Seq(Int.MinValue, Int.MinValue + 1, Int.MaxValue, Int.MaxValue - 1, 0, 1, -1)
    val values = (-1500 until 1500) ++ (0 until 3000).map(i => (i * 1431655765L).toInt) ++ edges
    values.zipWithIndex.map { case (v, i) =>
      Row(if (i % 13 == 3) null else months(v), if (i % 17 == 5) null else months(v),
        if (i % 19 == 7) null else months(v), i)
    }
  }

  private val errorTables: Map[String, Seq[Row]] = {
    def table(v: Int) = Seq(Row(months(v), months(v), months(v), 0), Row(months(12), months(12),
      months(12), 1))
    Map("varka_ymd_min" -> table(Int.MinValue), "varka_ymd_ok" -> table(Int.MinValue + 1))
  }

  private val pairSchema = StructType(Seq(
    StructField("ym", YearMonthIntervalType()), StructField("ym2", YearMonthIntervalType())))

  /**
   * Two interval columns for the dividends that are themselves checked arithmetic: one table
   * whose sums, doubles and shifts by a literal interval all fit, one with a row of each that
   * overflows, among rows that do not. The month counts include rows near half points of 7.
   */
  private val pairTables: Map[String, Seq[Row]] = {
    val fits = (-300 until 300).map(i => Row(months(i * 37), months(i * 11 - 5))) :+
      Row(months(Int.MaxValue / 4), months(Int.MaxValue / 4)) :+ Row(null, months(3)) :+
      Row(months(3), null)
    Map("varka_ymd_fits" -> fits,
      "varka_ymd_sum_overflows" -> (fits :+ Row(months(Int.MaxValue), months(1))),
      "varka_ymd_double_overflows" -> (fits :+ Row(months(Int.MaxValue / 2 + 1), months(0))),
      "varka_ymd_literal_overflows" -> (fits :+ Row(months(Int.MaxValue - 1), months(0))))
  }

  /**
   * Int columns for the YEAR extraction over int arithmetic that wraps with ANSI off: `bit_count`
   * of -1 is 64 and of -65536 is 48, which is what carries the sums below past `Int.MaxValue`.
   */
  private val wrapSchema = StructType(Seq(StructField("a", IntegerType),
    StructField("b", IntegerType), StructField("c", IntegerType)))

  private val wrapRows: Seq[Row] = Seq(
    Row(-65536, -1, -1), Row(3, -1, 5), Row(0, 0, 0), Row(Int.MinValue, Int.MaxValue, 1),
    Row(null, null, null))

  /** The factors of `try_multiply(ym, k)`: both signs, and a `BIGINT` one past the int. */
  private val tryFactors = Seq(2L, -2L, 1L << 31)

  /** The month counts at each factor's guard's ends and one past each, one inside, and a null. */
  private def productRows: Seq[Row] = tryFactors.flatMap { k =>
    val Array(lo, hi) = VarkaIntervalCompiler.yearMonthProductBounds(k)
    Seq(lo - 1, lo, hi, hi + 1).map(v => Row(months(Math.toIntExact(v)), months(0)))
  } ++ Seq(Row(months(7), months(0)), Row(null, months(0)))

  /**
   * Years and months, one table a pair whose count is no int, after a pair that fits: a product
   * past the int, one that the months would bring back, and a sum past each end.
   */
  private val makeSchema =
    StructType(Seq(StructField("y", IntegerType), StructField("m", IntegerType)))

  private val makeTables: Map[String, Seq[Row]] = Seq((178956971, 0), (178956971, Int.MinValue),
      (178956970, 8), (-178956970, -9)).zipWithIndex.map { case ((y, m), k) =>
    s"varka_ymd_make_$k" -> Seq(Row(1, 2), Row(y, m))
  }.toMap

  private def cache(session: SparkSession): Unit = {
    def register(name: String, data: Seq[Row], rowSchema: StructType): Unit = {
      session.createDataFrame(session.sparkContext.parallelize(data, 1), rowSchema)
        .createOrReplaceTempView(name)
      session.catalog.cacheTable(name)
    }
    for ((name, data) <- Map("varka_ymd_rows" -> rows) ++ errorTables) {
      register(name, data, schema)
    }
    for ((name, data) <- pairTables) register(name, data, pairSchema)
    register("varka_ymd_products", productRows, pairSchema)
    register("varka_ymd_wrap", wrapRows, wrapSchema)
    for ((name, data) <- makeTables) register(name, data, makeSchema)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cache(spark)
    cache(varkaSpark)
  }

  /** The kernel serves the query and agrees with the row engine, with no batch declined. */
  private def checkFused(query: String, declinesAllowed: Boolean = false): Unit = {
    val actual = varkaSpark.sql(query)
    val plan = actual.queryExecution.executedPlan
    assertFused(plan)
    checkAnswer(actual, expectedSql(query, actual))
    assertKernelsRan(plan)
    if (!declinesAllowed) {
      val node = collectFirst(plan) { case v if isVarkaNode(v) => v }.get
      val declined = node.metrics("numFallbackBatchesDeclined").value
      assert(declined === 0L, s"$query: $declined batch(es) declined")
    }
  }

  test("ym / num rounds half away from zero like the row engine, for every divisor class") {
    checkFused("SELECT ym / 2 AS a, ym / -2 AS b, ym / 3 AS c, ym / -3 AS d, ym / 7 AS e, " +
      "ym / 12 AS f, ym / -12 AS g, ym / 100 AS h, ym / 1000 AS i FROM varka_ymd_rows")
    checkFused("SELECT ym / 1 AS a, ym / 4 AS b, ym / 1024 AS c, ym / 65536 AS d, " +
      "ym / 1073741824 AS e, ym / 2147483647 AS f, ym / -1073741824 AS g, " +
      "ym / -2147483647 AS h FROM varka_ymd_rows")
    checkFused("SELECT ymy / 12 AS a, ymm / -5 AS b, ymm / 2 AS c, ym / 5 + ym / 6 AS d " +
      "FROM varka_ymd_rows")
  }

  test("ym / num takes Int, Short and Byte literals, and Int.MinValue") {
    checkFused("SELECT ym / CAST(7 AS SMALLINT) AS a, ym / CAST(-100 AS TINYINT) AS b, " +
      "ym / CAST(-128 AS TINYINT) AS c, ym / CAST(32767 AS SMALLINT) AS d " +
      "FROM varka_ymd_rows")
    checkFused("SELECT ym / CAST(-2147483648 AS INT) AS a FROM varka_ymd_rows")
  }

  test("ym / -1 is the negated interval, and try_divide(ym, -1) is NULL at the least one") {
    checkFused("SELECT ym / -1 AS a, ym / CAST(-1 AS TINYINT) AS b FROM varka_ymd_ok")
    checkFused("SELECT try_divide(ym, -1) AS a FROM varka_ymd_min")
  }

  test("a zero divisor, a long, decimal or column divisor stays unfused, and the zero raises " +
      "the same error in both engines") {
    val zero = "SELECT ym / 0 AS a FROM varka_ymd_ok"
    assertNotFused(varkaSpark.sql(zero).queryExecution.executedPlan)
    assert(checkSparkAnswerMaybeThrows(zero).isInstanceOf[VarkaMaybeThrows.Raised],
      s"$zero: the row engine answered where Spark raises")
    for (query <- Seq("SELECT ym / 2L AS a FROM varka_ymd_rows",
        "SELECT ym / 2.5 AS a FROM varka_ymd_rows",
        "SELECT ym / (i % 7 + 1) AS a FROM varka_ymd_rows")) {
      val actual = varkaSpark.sql(query)
      assertNotFused(actual.queryExecution.executedPlan)
      checkAnswer(actual, expectedSql(query, actual))
    }
  }

  test("a double literal divisor fuses and answers as the row engine does, in ANSI and " +
      "legacy mode (VARKA-342, part 342q)") {
    for (ansi <- Seq(false, true)) withAnsi(ansi) {
      checkFused("SELECT ym / 2.5D AS a FROM varka_ymd_rows")
    }
  }

  test("make_ym_interval over int columns raises INTERVAL_ARITHMETIC_OVERFLOW with the query's " +
      "context, as the row engine does, after the kernel declines its batch", PinsDefaults) {
    for (ansi <- Seq(false, true); table <- makeTables.keys) withAnsi(ansi) {
      val query = s"SELECT make_ym_interval(y, m) AS a FROM $table"
      withClue(s"$query, ansi $ansi") {
        val actual = varkaSpark.sql(query)
        assertFused(actual.queryExecution.executedPlan)
        val got = intercept[SparkArithmeticException](actual.collect())
        val want = intercept[SparkArithmeticException](spark.sql(query).collect())
        assert(got.getCondition === "INTERVAL_ARITHMETIC_OVERFLOW.WITHOUT_SUGGESTION")
        assert(got.getMessage === want.getMessage)
        assert(got.getMessage.contains("== SQL"), got.getMessage)
        assert(got.getMessage.contains("make_ym_interval(y, m)"), got.getMessage)
      }
    }
  }

  /** Both engines raise `condition` with one message, whose query context holds `fragment`. */
  private def checkRaise(query: String, condition: String, fragment: String): Unit = {
    for (ansi <- Seq(false, true)) withAnsi(ansi) {
      withClue(s"$query, ansi $ansi") {
        val actual = varkaSpark.sql(query)
        assertFused(actual.queryExecution.executedPlan)
        val got = intercept[SparkArithmeticException](actual.collect())
        val want = intercept[SparkArithmeticException](spark.sql(query).collect())
        assert(got.getCondition === condition)
        assert(got.getMessage === want.getMessage)
        assert(got.getMessage.contains("== SQL"), got.getMessage)
        assert(got.getMessage.contains(fragment), got.getMessage)
      }
    }
  }

  test("ym / -1 raises INTERVAL_ARITHMETIC_OVERFLOW with the query's context, as the row " +
      "engine does, alone, beside a fused entry and under a cast", PinsDefaults) {
    for (output <- Seq("ym / -1 AS a", "ym / 2 AS b, ym / -1 AS a",
        "CAST(ym / -1 AS INTERVAL YEAR TO MONTH) AS a")) {
      checkRaise(s"SELECT $output FROM varka_ymd_min",
        "INTERVAL_ARITHMETIC_OVERFLOW.WITH_SUGGESTION", "ym / -1")
    }
  }

  test("a residual ym / 0 beside a fused entry raises INTERVAL_DIVIDED_BY_ZERO with the " +
      "query's context, as the row engine does", PinsDefaults) {
    checkRaise("SELECT ym / 2 AS b, ym / 0 AS a FROM varka_ymd_ok", "INTERVAL_DIVIDED_BY_ZERO",
      "ym / 0")
  }

  test("make_dt_interval over an int column raises INTERVAL_ARITHMETIC_OVERFLOW with the " +
      "query's context, as the row engine does, after the kernel declines its batch",
      PinsDefaults) {
    // The first row's days are the last that fit a long, and its five hours pass it.
    val query = "SELECT make_dt_interval(i + 106751991, 5) AS a FROM varka_ymd_rows"
    for (ansi <- Seq(false, true)) withAnsi(ansi) {
      withClue(s"$query, ansi $ansi") {
        val actual = varkaSpark.sql(query)
        assertFused(actual.queryExecution.executedPlan)
        val got = intercept[SparkArithmeticException](actual.collect())
        val want = intercept[SparkArithmeticException](spark.sql(query).collect())
        assert(got.getCondition === "INTERVAL_ARITHMETIC_OVERFLOW.WITHOUT_SUGGESTION")
        assert(got.getMessage === want.getMessage)
        assert(got.getMessage.contains("make_dt_interval(i + 106751991, 5)"), got.getMessage)
      }
    }
  }

  test("a day-time interval over a zero column raises INTERVAL_DIVIDED_BY_ZERO with the " +
      "query's context, as the row engine does, after the kernel declines its batch",
      PinsDefaults) {
    // By the decimal the quotient is 17 levels deep, one past the chain cap at two long lanes, so
    // the cap is that of a plan from a driver whose long vector has 256 bits, whatever this host's.
    val options = VarkaColumnarToRowExec.currentEmitOptions
    VarkaColumnarToRowExec.setEmitOptionsForTesting(options.withChainCapLongBits(256))
    try {
      // The level whose long conversions a column's division needs.
      withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, "3") {
        for (ansi <- Seq(false, true); divisor <- Seq("i", "CAST(i AS DECIMAL(12, 2))")) {
          val query = s"SELECT CAST(i AS INTERVAL DAY) / $divisor AS a FROM varka_ymd_rows"
          withAnsi(ansi) {
            withClue(s"$query, ansi $ansi") {
              val actual = varkaSpark.sql(query)
              assertFused(actual.queryExecution.executedPlan)
              val got = intercept[SparkArithmeticException](actual.collect())
              val want = intercept[SparkArithmeticException](spark.sql(query).collect())
              assert(got.getCondition === "INTERVAL_DIVIDED_BY_ZERO")
              assert(got.getMessage === want.getMessage)
              assert(got.getMessage.contains(s"CAST(i AS INTERVAL DAY) / $divisor"), got.getMessage)
            }
          }
        }
      }
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(options)
    }
  }

  test("CAST(ymy AS INT) and the YEAR narrowing agree with the row engine") {
    checkFused("SELECT CAST(ymy AS INT) AS a, CAST(ymm AS INTERVAL YEAR) AS b, " +
      "CAST(ym AS INTERVAL YEAR) AS c FROM varka_ymd_rows")
    checkFused("SELECT CAST(ymy AS INT) + 1 AS a FROM varka_ymd_rows")
  }

  /**
   * Both engines on `query` over `table`: they answer the same rows or raise the same error. When
   * the answer is rows the kernel serves the query; the raise is the row engine's, after the
   * kernel declined the batch the checked arithmetic could not finish.
   */
  private def checkComposed(query: String, table: String, raises: Boolean): Unit = {
    val sql = query.replace("TABLE", table)
    val (onVarka, plan) = runOutcome(varkaSpark, sql)
    val onSpark = expectedOutcome(sql, plan)
    VarkaMaybeThrows.difference(onSpark, onVarka).foreach(d => fail(s"$sql\n$d"))
    assert(onSpark.isInstanceOf[VarkaMaybeThrows.Raised] === raises, s"$sql: $onSpark")
    // The plan is the executed one even when the query raised: the kernel is in it, and the
    // raise came out of the row engine after the kernel declined the batch.
    assertFused(plan.get)
    if (!raises) assertKernelsRan(plan.get)
  }

  test("a division over a checked sum, product, literal interval or narrowing answers or " +
      "raises as the row engine does") {
    val queries = Seq(
      "SELECT (ym + ym2) / 7 AS a, (ym + ym2) / -12 AS b FROM TABLE",
      // The product of a stored column by a literal is range-guarded.
      "SELECT (ym * 2) / 7 AS a, (ym * 2) / 100 AS b FROM TABLE",
      "SELECT (ym + INTERVAL '1' MONTH) / 7 AS a FROM TABLE",
      "SELECT CAST(ym + ym2 AS INTERVAL YEAR) / 7 AS a FROM TABLE",
      "SELECT CAST(CAST(ym * 2 AS INTERVAL YEAR) / 12 AS INT) AS a FROM TABLE")
    for (query <- queries) {
      checkComposed(query, "varka_ymd_fits", raises = false)
    }
    for (query <- queries.take(1) ++ queries.slice(3, 4)) {
      checkComposed(query, "varka_ymd_sum_overflows", raises = true)
    }
    for (query <- queries.slice(1, 2) ++ queries.slice(4, 5)) {
      checkComposed(query, "varka_ymd_double_overflows", raises = true)
    }
    checkComposed("SELECT (ym + INTERVAL '2147483647' MONTH) / 7 AS a FROM TABLE",
      "varka_ymd_literal_overflows", raises = true)
  }

  test("try_multiply of a year-month interval by an integral literal is NULL one past each end " +
      "of the guard, and the kernel declines no batch") {
    // The guard's bounds are the products an int holds: the count at each end answers and the
    // next one is NULL, so a wider or a narrower guard would differ from the row engine.
    for (k <- tryFactors) {
      val query = s"SELECT ym, try_multiply(ym, $k) AS a FROM varka_ymd_products"
      checkFused(query)
      for (row <- spark.sql(query).collect()) {
        val fits = !row.isNullAt(0) &&
          (BigInt(row.getAs[Period](0).toTotalMonths) * k).isValidInt
        assert(row.isNullAt(1) === !fits, s"$query: $row")
      }
    }
  }

  test("the YEAR unit of a month count that wrapped keeps the overflow checks above it") {
    // With ANSI off the int arithmetic under the cast wraps, so the quotient by 12 is negative
    // where the unwrapped count would be positive, and the checked subtraction above it
    // overflows on the first row. Int.MinValue is where the wrapped lane lands on that row.
    def years(months: String): String = s"extract(YEAR FROM CAST(CAST($months AS " +
      "INTERVAL MONTH) AS INTERVAL YEAR TO MONTH))"
    val p = Seq.fill(5)("bit_count(c)").mkString(" * ")
    val queries = Seq(
      s"SELECT try_subtract(9223372036854775807L, CAST(${years(s"$p + $p")} AS BIGINT)) AS r " +
        "FROM varka_ymd_wrap",
      s"SELECT try_subtract(${years("bit_count(a) + 2147483600")} - bit_count(b), " +
        "1968526617) AS r FROM varka_ymd_wrap")
    withAnsi(false) {
      for (query <- queries) {
        checkFused(query)
        assert(spark.sql(query).head() === Row(null), s"$query: the first row no longer wraps")
      }
    }
  }
}
