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

import org.apache.spark.sql.Row
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaEmitOptions, VarkaMatrix,
  VarkaTestWatchdog}
import org.apache.spark.sql.execution.VarkaMaybeThrows.{Answered, Raised}
import org.apache.spark.sql.internal.SQLConf
import org.apache.spark.sql.types.{BooleanType, ByteType, DataType, DecimalType, IntegerType,
  LongType, ShortType, StructField, StructType}

/**
 * The 64-bit decimal casts (VARKA-350) over an Arrow-cached table, Varka against vanilla
 * Spark in LEGACY, ANSI and TRY: the rows both answer, or the error both raise. Each column
 * holds the named cases of `VARKA-350.md` 3 item 2 for its type - the values a range
 * check through a double gets wrong for INT (`0.999999999999999999` as `DECIMAL(18, 18)`,
 * `2147483647.99999999` as `DECIMAL(18, 8)` and the three first differences of item
 * 0.14, in `f`, `k` and `m`), each target's bounds and one past them, `-0.5`, `-1.5` and
 * `1.5`, Trino's `184467440737095517` at `(18, 0)` into `(18, 2)`, and `9.99` and `9.95`
 * into `(2, 1)` (the rounding carry that overflows), and the magnitudes either side of
 * `2^(52 + k)`, where the division's guard first fires - with a null beside them.
 *
 * A cast into a decimal is read back through a cast to `BIGINT` at scale 0 and through
 * comparisons at its scale, and as a projection's own output through the decimal store (348b).
 * Every query is also checked to run in a Varka kernel: a projection's entry fuses, a filter is a
 * Varka node.
 */
// varka-session-lint: allow the casts are held to vanilla Spark's answers over the Arrow cache,
// whose answers and errors are the ones a Varka-off read of that cache gives (VARKA-365)
class VarkaDecimalCastQuerySuite extends VarkaMaybeThrows with VarkaTestWatchdog {

  private val view = "varka_decimal_casts"

  /** A column: its name, its type, and the values it holds, a null among them. */
  private case class Column(name: String, dataType: DataType, values: Seq[Any])

  private def dec(s: String): java.math.BigDecimal = new java.math.BigDecimal(s)

  private def decimals(scale: Int, values: String*): Seq[Any] =
    values.map(v => dec(v).setScale(scale)) :+ null

  private val columns = Seq(
    Column("a", DecimalType(18, 18), decimals(18, "0.999999999999999999",
      "-0.999999999999999999", "0.5", "-0.5", "0", "0.000000000000000001")),
    Column("b", DecimalType(18, 8), decimals(8, "2147483647.99999999",
      "-2147483648.99999999", "2147483648", "-2147483649", "2147483646.5", "32767.99999999",
      "-32768.5", "32768", "127.9", "-128.99999999", "128", "1.5", "-1.5",
      "9999999999.99999999", "-9999999999.99999999")),
    Column("c", DecimalType(9, 2), decimals(2, "9999999.99", "-9999999.99", "1.50", "-1.50",
      "0.50", "-0.50", "0", "32767.99", "-32768.99", "32768", "127.99", "-129", "9.99", "9.95",
      "9.94", "-9.95")),
    // 2^52 and 2^53 and their neighbours, read at scale 0, where no division runs; the
    // division guard's boundaries are the guard view's.
    Column("d", DecimalType(18, 0), decimals(0, "999999999999999999",
      "-999999999999999999", "184467440737095517", "2147483647", "-2147483648", "2147483648",
      "-2147483649", "4503599627370496", "4503599627370495", "9007199254740991",
      "9007199254740992", "-9007199254740992", "0")),
    Column("e", DecimalType(16, 9), decimals(9, "9999999.999999999", "-9999999.999999999",
      "2147483.5", "0.000000001", "-0.000000001")),
    Column("f", DecimalType(17, 7), decimals(7, "2064370910.9999999", "-2064370910.9999999",
      "2147483647.9999999", "-2147483648.9999999")),
    Column("k", DecimalType(17, 12), decimals(12, "16887.999999999999", "32767.999999999999",
      "-32768.999999999999", "-32769")),
    Column("m", DecimalType(17, 14), decimals(14, "-128.99999999999999",
      "127.99999999999999", "-129", "128")),
    // A mixed-scale sum of these, DECIMAL(18, 15), is BigDecimal-backed in vanilla Spark, which
    // truncates it exactly since SPARK-60843 (#1708).
    Column("x", DecimalType(17, 15), decimals(15, "99.999999999999999", "-99.999999999999999",
      "0.5")),
    Column("z", DecimalType(2, 0), decimals(0, "28", "-29", "0")),
    Column("g", DecimalType(10, 0), decimals(0, "2147483647", "-2147483648", "2147483648",
      "-2147483649", "32767", "-32768", "32768", "127", "-128", "128", "-129")),
    Column("h", DecimalType(3, 2), decimals(2, "9.99", "-9.99", "9.95", "9.94", "0.05",
      "-0.05", "1")),
    // The floating targets' precisions: 7 and 15 are the widest each divides at, 16 is past both,
    // and 64.00001907348633 is where the double quotient narrowed to FLOAT is wrong.
    Column("n7", DecimalType(7, 4), decimals(4, "999.9999", "-999.9999", "0.0001", "-0.0001",
      "0", "838.8608", "167.7215")),
    Column("n15", DecimalType(15, 14), decimals(14, "9.99999999999999", "-9.99999999999999",
      "0.00000000000001", "1.00000000000001", "4.50359962737049")),
    Column("n16", DecimalType(16, 14), decimals(14, "64.00001907348633")),
    Column("l", LongType, Seq(9999999999999999L, -9999999999999999L, 10000000000000000L,
      -10000000000000000L, Long.MaxValue, Long.MinValue, 0L, 99L, -100L, 999L, 1000L, -999L,
      -1000L, 999999999999999999L, 1000000000000000000L, 1L, null)),
    Column("i", IntegerType, Seq(Int.MaxValue, Int.MinValue, 9999999, 10000000, -10000000, 0,
      null)),
    Column("s", ShortType, Seq(Short.MaxValue, Short.MinValue, 99.toShort, 100.toShort,
      (-100).toShort, null)),
    Column("y", ByteType, Seq(Byte.MaxValue, Byte.MinValue, 9.toByte, 10.toByte, (-10).toByte,
      99.toByte, 100.toByte, (-99).toByte, (-100).toByte, null)),
    Column("bo", BooleanType, Seq(true, false, null)))

  private val decimalColumns = columns.filter(_.dataType.isInstanceOf[DecimalType]).map(_.name)

  private def cacheView(): Unit = {
    val schema = StructType(columns.map(c => StructField(c.name, c.dataType)))
    val rows = columns.map(_.values.length).max
    val data = (0 until rows).map(r => Row.fromSeq(columns.map(c => c.values.lift(r).orNull)))
    Seq(spark, varkaSpark).foreach { session =>
      session.createDataFrame(session.sparkContext.parallelize(data, 1), schema)
        .createOrReplaceTempView(view)
      session.catalog.cacheTable(view)
    }
  }

  private val guardView = "varka_decimal_cast_guards"

  /**
   * The division's guard of `2^(52 + k)` over the magnitude, at four of its twelve `(p, k)`:
   * `n`, a `DECIMAL(18, 2)` inside it, `2^54 - 51` in magnitude the largest the rounding's
   * `|u| + 50` admits, and `n2` past it, `2^54`, which declines the batch to the row engine; and
   * at `(16, 1)`, `(17, 3)` and `(18, 7)` a column at `2^(52 + k) - 1`, the last magnitude the
   * truncation's guard admits (`g161`, `g173`, `g187`), and one at `2^(52 + k)`, the first it
   * declines (`x161`, `x173`, `x187`).
   */
  private val guardScales = Seq((16, 1), (17, 3), (18, 7))

  private def cacheGuardView(): Unit = {
    def unscaled(u: BigInt, scale: Int): java.math.BigDecimal =
      new java.math.BigDecimal(u.bigInteger, scale)
    val edges = guardScales.flatMap { case (p, k) =>
      val inside = BigInt(2).pow(52 + k) - 1
      Seq(StructField(s"g$p$k", DecimalType(p, k)) -> Seq(unscaled(inside, k),
        unscaled(-inside, k), unscaled(12345, k)),
        StructField(s"x$p$k", DecimalType(p, k)) -> Seq(unscaled(inside + 1, k),
          unscaled(-inside - 1, k)))
    }
    val schema = StructType(Seq(StructField("n", DecimalType(18, 2)),
      StructField("n2", DecimalType(18, 2))) ++ edges.map(_._1))
    val n = Seq("180143985094819.33", "-180143985094819.33", "12345.45", "-12345.50", "0.49",
      "-0.50").map(v => dec(v)) :+ null
    val n2 = Seq("180143985094819.84", "-180143985094819.84").map(v => dec(v))
    val data = n.indices.map(r =>
      Row.fromSeq(Seq(n(r), n2.lift(r).orNull) ++ edges.map(_._2.lift(r).orNull)))
    Seq(spark, varkaSpark).foreach { session =>
      session.createDataFrame(session.sparkContext.parallelize(data, 1), schema)
        .createOrReplaceTempView(guardView)
      session.catalog.cacheTable(guardView)
    }
  }

  private val wideView = "varka_decimal_cast_wide"

  /**
   * Seconds wider than 18 digits: `w20` and `w28`, whose microseconds wrap a long, at the ends of
   * one and of the types; `w34`, with digits past the microsecond at both sides of zero; and `p34`
   * and `p35`, a digit short of a whole second, which 35 nines reach in a product of 34 digits.
   */
  private def cacheWideView(): Unit = {
    val columns = Seq(
      Column("w20", DecimalType(20, 2), decimals(2, "999999999999999999.99",
        "-999999999999999999.99", "9223372036854.77", "9223372036854.78", "-9223372036854.78",
        "18446744073709.55", "1704067200.12", "0.01", "-0.01")),
      Column("w28", DecimalType(28, 6), decimals(6, "9999999999999999999999.999999",
        "-9999999999999999999999.999999", "9223372036854.775807", "9223372036854.775808",
        "-9223372036854.775808", "-9223372036854.775809", "18446744073709.551616", "0.000001")),
      Column("w34", DecimalType(34, 9), decimals(9, "9999999999999999999999999.999999999",
        "-9999999999999999999999999.999999999", "9223372036854.775807999",
        "9223372036854.775808000", "-9223372036854.775808999", "-9223372036854.775809000",
        "1704067200.123456999", "0.000000999", "-0.000000999", "-0.000001000")),
      Column("p34", DecimalType(34, 34), decimals(34, "0." + "9" * 34, "-0." + "9" * 34,
        "0.0000009" + "9" * 27, "0")),
      Column("p35", DecimalType(35, 35), decimals(35, "0." + "9" * 35, "-0." + "9" * 35, "0")))
    val schema = StructType(columns.map(c => StructField(c.name, c.dataType)))
    val rows = columns.map(_.values.length).max
    val data = (0 until rows).map(r => Row.fromSeq(columns.map(_.values.lift(r).orNull)))
    Seq(spark, varkaSpark).foreach { session =>
      session.createDataFrame(session.sparkContext.parallelize(data, 1), schema)
        .createOrReplaceTempView(wideView)
      session.catalog.cacheTable(wideView)
    }
  }

  private val instantView = "varka_decimal_cast_instants"

  /**
   * Instants by their microseconds: `ts` at the ends of a long and of 18 digits, past the window of
   * the rounding's division at every scale below 5, and `near` inside it, at the halves that
   * round away from zero and at the last of `DECIMAL(10, 2)`'s eight integral digits.
   */
  private def cacheInstantView(): Unit = {
    val far = Seq[Any](Long.MinValue, Long.MaxValue, 999999999999999999L, 1000000000000000000L,
      -999999999999999999L, -1000000000000000000L, 253402300799999999L, -62135596800000000L, 0L,
      1L, -1L, null)
    val near = Seq[Any](500000L, -500000L, 499999L, -499999L, 1704067200123456L, 5L, -5L, 4L,
      99999999994999L, 99999999995000L, -99999999995000L, null)
    val schema = StructType(Seq(StructField("v", LongType), StructField("w", LongType)))
    val data = far.zip(near).map { case (v, w) => Row(v, w) }
    Seq(spark, varkaSpark).foreach { session =>
      session.createDataFrame(session.sparkContext.parallelize(data, 1), schema)
        .selectExpr("timestamp_micros(v) AS ts", "timestamp_micros(w) AS near")
        .createOrReplaceTempView(instantView)
      session.catalog.cacheTable(instantView)
    }
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cacheView()
    cacheGuardView()
    cacheInstantView()
    cacheWideView()
  }

  override protected def afterAll(): Unit = {
    try {
      Seq(spark, varkaSpark).foreach { session =>
        session.catalog.uncacheTable(view)
        session.catalog.uncacheTable(guardView)
        session.catalog.uncacheTable(instantView)
        session.catalog.uncacheTable(wideView)
      }
    } finally {
      super.afterAll()
    }
  }

  // A named emit level, 2: the shared sessions have the unknown one, where a conversion from a
  // BIGINT, which a decimal's unscaled long is, declines (the kernel plan, row 343). Level 2 is
  // the AVX2 form every host lowers, so the cast fuses here as on any runner.
  private val AVX2_LEVEL = "2"

  private val modes = Seq("LEGACY" -> "false", "ANSI" -> "true")

  /**
   * Checks `cast AS a` over the view in every mode: both engines alike, and the entry fused.
   * `tryToo` runs it once more as `try_cast` in place of `CAST`. `from` is another view, and `in`
   * the modes that allow the cast.
   */
  private def checkProjection(cast: String, tryToo: Boolean = true, from: String = view,
      in: Seq[(String, String)] = modes): Unit = {
    val forms = in.map { case (mode, ansi) => (mode, ansi, cast) } ++
      (if (tryToo) Seq(("TRY", "true", cast.replace("CAST(", "try_cast("))) else Nil)
    for ((mode, ansi, sql) <- forms) {
      withAnsi(ansi.toBoolean) {
        val query = s"SELECT $sql AS a FROM $from"
        withClue(s"$mode: $query") {
          checkSparkAnswerMaybeThrows(query)
          val explained = varkaSpark.sql(query).queryExecution
            .explainString(org.apache.spark.sql.execution.ExplainMode.fromString("formatted"))
          assert(explained.contains("a: fused"), explained)
        }
      }
    }
  }

  /**
   * Checks `cast AS a` over the view in every mode: both engines alike, and the entry not fused,
   * the cast declining to the row engine.
   */
  private def checkDeclined(cast: String, from: String = view): Unit = {
    for ((mode, ansi) <- modes) {
      withAnsi(ansi.toBoolean) {
        val query = s"SELECT $cast AS a FROM $from"
        withClue(s"$mode: $query") {
          checkSparkAnswerMaybeThrows(query)
          val explained = varkaSpark.sql(query).queryExecution
            .explainString(org.apache.spark.sql.execution.ExplainMode.fromString("formatted"))
          assert(!explained.contains("a: fused"), explained)
        }
      }
    }
  }

  /** Checks the filter `WHERE condition` in every mode: both engines alike, and a Varka node. */
  private def checkFilter(condition: String): Unit = {
    for ((mode, ansi) <- modes) {
      withAnsi(ansi.toBoolean) {
        val query = s"SELECT * FROM $view WHERE $condition"
        withClue(s"$mode: $query") {
          checkSparkAnswerMaybeThrows(query)
          assertFused(varkaSpark.sql(query).queryExecution.executedPlan)
        }
      }
    }
  }

  test("a decimal cast to each integral type truncates toward zero in every mode, the narrow " +
      "targets checked under ANSI and TRY by the exact rule at every precision") {
    for (c <- decimalColumns; target <- Seq("BIGINT", "INT", "SMALLINT", "TINYINT")) {
      checkProjection(s"CAST($c AS $target)")
    }
  }

  test("a decimal cast to DOUBLE divides two exact doubles to precision 15, and at scale 0 " +
      "converts the unscaled long, in every mode") {
    // VARKA-350.md 11.6. d holds 2^53 - 1, 2^53 and 10^18 - 1 at scale 0: the conversion's
    // rounding cells. n16 is past precision 15 at a scale of 1 or more and declines.
    withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, AVX2_LEVEL) {
      for (c <- Seq("c", "d", "n7", "n15")) {
        checkProjection(s"CAST($c AS DOUBLE)")
      }
      checkDeclined("CAST(n16 AS DOUBLE)")
    }
  }

  test("a decimal cast to FLOAT divides at precision 7 and converts at scale 0, and declines " +
      "between, in every mode") {
    // VARKA-350.md 11.6. 64.00001907348633 at FLOAT is the value on which the double quotient
    // narrowed is wrong: this test fails if EXACT_FLOAT_PRECISION is raised to 16, and n15's
    // declining holds it below 15; the table suite's exactFloatingPrecisions holds the constant
    // itself, whatever the columns.
    withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, AVX2_LEVEL) {
      for (c <- Seq("d", "n7")) {
        checkProjection(s"CAST($c AS FLOAT)")
      }
      for (c <- Seq("c", "n15", "n16")) {
        checkDeclined(s"CAST($c AS FLOAT)")
      }
    }
  }

  test("a computed DECIMAL(18, 15) of 127.999999999999999 narrows to 127 under ANSI and TRY, " +
      "Varka on and off, as vanilla Spark truncates it exactly since SPARK-60843") {
    // VARKA-350.md 11.4 step 1. x + z is a sum of two scales, which vanilla Spark builds
    // BigDecimal-backed; before #1708 that value narrowed through the double, 128.0, and the
    // cast overflowed. Catches a kernel, or a residual cast over a fused sum, that rounds the
    // fraction up, and a Varka answer that differs from vanilla's.
    val sums = "varka_decimal_sums"
    val schema = StructType(Seq(StructField("x", DecimalType(17, 15)),
      StructField("z", DecimalType(2, 0))))
    val data = Seq(Row(dec("99.999999999999999"), dec("28")),
      Row(dec("-99.999999999999999"), dec("-29")), Row(null, dec("0")))
    Seq(spark, varkaSpark).foreach { session =>
      session.createDataFrame(session.sparkContext.parallelize(data, 1), schema)
        .createOrReplaceTempView(sums)
      session.catalog.cacheTable(sums)
    }
    try {
      val forms = Seq(
        ("ANSI", true, s"SELECT CAST(x + z AS TINYINT) AS a FROM $sums"),
        ("TRY", true, s"SELECT try_cast(x + z AS TINYINT) AS a FROM $sums"),
        ("TRY", false, s"SELECT try_cast(x + z AS TINYINT) AS a FROM $sums"),
        ("TRY over a fused sum", true,
          s"SELECT try_cast(s AS TINYINT) AS a, s FROM (SELECT x + z AS s FROM $sums)"))
      for ((mode, ansi, query) <- forms) {
        withAnsi(ansi) {
          withClue(s"$mode, ANSI $ansi: $query") {
            checkSparkAnswerMaybeThrows(query) match {
              case Answered(rows) =>
                assert(rows.map(_.get(0)).toSet === Set[Any](127.toByte, -128.toByte, null))
              case r => fail(s"expected 127, -128 and null, both raised $r")
            }
            val explained = varkaSpark.sql(query).queryExecution
              .explainString(org.apache.spark.sql.execution.ExplainMode.fromString("formatted"))
            if (!mode.startsWith("TRY over")) assert(explained.contains("a: fused"), explained)
          }
        }
      }
    } finally {
      Seq(spark, varkaSpark).foreach(_.catalog.uncacheTable(sums))
    }
  }

  test("0.999999999999999999 as DECIMAL(18, 18) casts to INT as 0, the exact rule, and " +
      "2147483647.99999999 as DECIMAL(18, 8) to Int.MaxValue, as vanilla Spark reads the cache") {
    withAnsi(true) {
      val outcome = checkSparkAnswerMaybeThrows(s"SELECT CAST(a AS INT) AS a FROM $view")
      assert(outcome.asInstanceOf[Answered].rows.take(2) === Seq(Row(0), Row(0)))
      val wide = checkSparkAnswerMaybeThrows(
        s"SELECT try_cast(b AS INT) AS a FROM $view").asInstanceOf[Answered]
      assert(wide.rows.take(4) === Seq(Row(Int.MaxValue), Row(Int.MinValue), Row(null), Row(null)))
    }
  }

  test("an ANSI narrowing past the target's range raises CAST_OVERFLOW from the row engine") {
    withAnsi(true) {
      checkSparkAnswerMaybeThrows(s"SELECT CAST(g AS INT) AS a FROM $view") match {
        case r: Raised => assert(r.condition === "CAST_OVERFLOW", r)
        case a => fail(s"expected CAST_OVERFLOW, both answered $a")
      }
      // The guard is the target's range: Int.MinValue as DECIMAL(10, 0) casts, one past raises.
      checkSparkAnswerMaybeThrows(s"SELECT CAST(g AS INT) AS a FROM $view WHERE g >= -2147483648" +
        " AND g <= 2147483647") match {
        case Answered(rows) => assert(rows.map(_.get(0)).contains(Int.MinValue))
        case r => fail(s"expected an answer, both raised $r")
      }
    }
  }

  test("a decimal cast to BOOLEAN is the unscaled value's test against zero, as a filter") {
    for (c <- decimalColumns) {
      checkFilter(s"CAST($c AS BOOLEAN)")
    }
  }

  test("a decimal cast to a lower scale rounds half up, and overflows into null under LEGACY " +
      "and TRY and an error under ANSI") {
    val casts = Seq(
      "c" -> "DECIMAL(9, 0)", "c" -> "DECIMAL(7, 0)", "c" -> "DECIMAL(2, 0)",
      "h" -> "DECIMAL(2, 1)", "h" -> "DECIMAL(1, 0)", "a" -> "DECIMAL(1, 0)",
      "b" -> "DECIMAL(10, 0)", "b" -> "DECIMAL(18, 0)", "d" -> "DECIMAL(17, 0)",
      "e" -> "DECIMAL(8, 0)", "f" -> "DECIMAL(11, 0)", "k" -> "DECIMAL(5, 0)",
      "m" -> "DECIMAL(3, 0)")
    for ((c, to) <- casts) {
      checkProjection(s"CAST(CAST($c AS $to) AS BIGINT)")
    }
    // At a scale above 0 the BIGINT read hides the fraction, so the comparisons pin it.
    checkFilter("CAST(h AS DECIMAL(2, 1)) = 9.9")
    checkFilter("CAST(h AS DECIMAL(3, 1)) = 10.0")
    checkFilter("CAST(h AS DECIMAL(3, 1)) < -0.1")
    checkFilter("CAST(b AS DECIMAL(17, 2)) > 2147483647.99")
  }

  test("a decimal cast to a higher scale is guarded before its multiply, so no check reads a " +
      "wrapped value: Trino's 184467440737095517 at (18, 0) into (18, 2) is null or raises") {
    val casts = Seq("d" -> "DECIMAL(18, 2)", "d" -> "DECIMAL(18, 1)", "g" -> "DECIMAL(12, 4)",
      "c" -> "DECIMAL(9, 4)", "h" -> "DECIMAL(3, 3)", "h" -> "DECIMAL(4, 3)")
    for ((c, to) <- casts) {
      checkProjection(s"CAST(CAST($c AS $to) AS BIGINT)")
    }
    checkFilter("CAST(d AS DECIMAL(18, 2)) < 0")
    checkFilter("CAST(c AS DECIMAL(9, 4)) > 0")
    checkFilter("CAST(h AS DECIMAL(3, 3)) < 0.5")
  }

  test("a cast into a decimal is a decimal output of its own: rounded, rescaled up or checked at " +
      "one scale, null or an error past the precision") {
    val casts = Seq(
      "c" -> "DECIMAL(9, 0)", "c" -> "DECIMAL(2, 0)", "h" -> "DECIMAL(2, 1)",
      "h" -> "DECIMAL(3, 1)", "b" -> "DECIMAL(17, 2)", "d" -> "DECIMAL(17, 0)",
      "d" -> "DECIMAL(18, 2)", "g" -> "DECIMAL(12, 4)", "c" -> "DECIMAL(9, 4)",
      "h" -> "DECIMAL(3, 3)", "g" -> "DECIMAL(5, 0)", "d" -> "DECIMAL(10, 0)")
    for ((c, to) <- casts) {
      checkProjection(s"CAST($c AS $to)")
    }
  }

  test("a precision change at one scale is the precision check alone") {
    checkProjection("CAST(CAST(g AS DECIMAL(5, 0)) AS BIGINT)")
    checkProjection("CAST(CAST(d AS DECIMAL(10, 0)) AS BIGINT)")
    checkFilter("CAST(b AS DECIMAL(12, 8)) > 0")
  }

  test("an integral value into a decimal is guarded by the target's integral digits and " +
      "multiplied by 10^s; type coercion's int into DECIMAL(10, 0) needs no guard") {
    val casts = Seq("l" -> "DECIMAL(18, 2)", "l" -> "DECIMAL(18, 0)", "l" -> "DECIMAL(5, 2)",
      "l" -> "DECIMAL(3, 0)", "l" -> "DECIMAL(18, 18)", "i" -> "DECIMAL(9, 2)",
      "i" -> "DECIMAL(10, 0)", "i" -> "DECIMAL(18, 18)")
    for ((c, to) <- casts) {
      checkProjection(s"CAST(CAST($c AS $to) AS BIGINT)")
      checkProjection(s"CAST($c AS $to)")
    }
    checkFilter("i < c")
    checkFilter("CAST(l AS DECIMAL(18, 2)) > 0.5")
    // Coercion's CAST(i AS DECIMAL(12, 2)) keeps ten integral digits, so it cannot null and a
    // null test over it reads the column.
    checkFilter("coalesce(i, c) > 0")
  }

  test("a SMALLINT or TINYINT value into a decimal is the same cast on a narrow column, " +
      "widened to the long lane") {
    val casts = Seq("s" -> "DECIMAL(4, 2)", "s" -> "DECIMAL(5, 0)", "s" -> "DECIMAL(5, 5)",
      "y" -> "DECIMAL(3, 1)", "y" -> "DECIMAL(3, 0)", "y" -> "DECIMAL(3, 3)")
    for ((c, to) <- casts) {
      checkProjection(s"CAST(CAST($c AS $to) AS BIGINT)")
      checkProjection(s"CAST($c AS $to)")
    }
    checkFilter("y = h")
    // A narrow column's null test is lifted to the long lane.
    checkFilter("coalesce(y, h) > 0")
  }

  test("a boolean into a decimal is 1 or 0 at its scale, true overflowing only into " +
      "DECIMAL(p, p)") {
    checkProjection("CAST(CAST(bo AS DECIMAL(3, 2)) AS BIGINT)")
    checkProjection("CAST(bo AS DECIMAL(3, 2))")
    checkProjection("CAST(bo AS DECIMAL(2, 2))")
    checkFilter("CAST(bo AS DECIMAL(3, 2)) = 1.00")
    // Against a column: against a literal, Spark's UnwrapCastInBinaryComparison raises a
    // NullPointerException while optimizing, on either engine, as true has no DECIMAL(2, 2).
    checkFilter("CAST(bo AS DECIMAL(2, 2)) < c")
  }

  test("at (18, 2), (16, 1), (17, 3) and (18, 7) the division's magnitude is guarded below " +
      "2^(52 + k): a batch inside it runs in the kernel, and one past it answers as Spark does") {
    for ((mode, ansi) <- modes) {
      withAnsi(ansi.toBoolean) {
        val inside = guardScales.map { case (p, k) => s"CAST(g$p$k AS BIGINT)" }
        for (cast <- Seq("CAST(n AS BIGINT)", "try_cast(n AS INT)",
            "CAST(CAST(n AS DECIMAL(18, 0)) AS BIGINT)") ++ inside) {
          val query = s"SELECT $cast AS a FROM $guardView"
          withClue(s"$mode: $query") {
            checkSparkAnswerMaybeThrows(query)
            val df = varkaSpark.sql(query)
            df.collect()
            assertKernelsRan(df.queryExecution.executedPlan)
          }
        }
        val past = guardScales.map { case (p, k) => s"CAST(x$p$k AS BIGINT)" }
        for (cast <- Seq("CAST(n2 AS BIGINT)", "CAST(CAST(n2 AS DECIMAL(17, 0)) AS BIGINT)") ++
            past) {
          val query = s"SELECT $cast AS a FROM $guardView"
          withClue(s"$mode: $query")(checkSparkAnswerMaybeThrows(query))
        }
      }
    }
  }

  test("a TIMESTAMP into a decimal is its microseconds at scale 6: rounded half up below it, " +
      "guarded and multiplied above it, and two words past 18 digits") {
    val targets = Seq("DECIMAL(18, 6)", "DECIMAL(12, 6)", "DECIMAL(18, 8)", "DECIMAL(7, 7)",
      "DECIMAL(10, 2)", "DECIMAL(15, 2)", "DECIMAL(18, 5)", "DECIMAL(18, 0)", "DECIMAL(19, 6)",
      "DECIMAL(20, 6)", "DECIMAL(38, 10)", "DECIMAL(38, 25)", "DECIMAL(20, 2)", "DECIMAL(19, 5)",
      "DECIMAL(20, 0)", "DECIMAL(20, 8)", "DECIMAL(38, 26)", "DECIMAL(38, 38)")
    for (c <- Seq("ts", "near"); to <- targets) {
      checkProjection(s"CAST($c AS $to)", from = instantView)
    }
    // Every row inside the division's window, so the kernel answers and not the row engine.
    withAnsi(false) {
      for (to <- targets) {
        val df = varkaSpark.sql(s"SELECT CAST(near AS $to) AS a FROM $instantView")
        df.collect()
        assertKernelsRan(df.queryExecution.executedPlan)
      }
    }
    // A cast that cannot overflow is valid where its column is.
    for (to <- Seq("DECIMAL(18, 0)", "DECIMAL(20, 6)", "DECIMAL(20, 2)")) {
      checkProjection(s"CAST(ts AS $to) IS NULL", tryToo = false, from = instantView)
    }
    // One with a check of 12 integral digits can be null where its column is not.
    checkDeclined("CAST(ts AS DECIMAL(20, 8)) IS NULL", instantView)
  }

  test("a decimal of 19 to 34 digits into a TIMESTAMP is the same product, exact in every digit, " +
      "and one of 35 digits, whose product Spark's interpreter rounds, is the row engine's") {
    // The quotient's chain is past the cap of two long lanes, which a host may have, and may be
    // past a cap or a budget that a matrix run sets.
    val defaults = VarkaEmitOptions.DEFAULTS
    VarkaColumnarToRowExec.setEmitOptionsForTesting(VarkaMatrix.base
      .withMaxChainDepth(defaults.maxChainDepth()).withChainCapLongBits(256).withCse(true)
      .withMethodByteBudget(defaults.methodByteBudget()))
    try {
      // The microseconds are read back as a decimal: a java.sql.Timestamp cannot hold the least
      // long.
      val casts = Seq("w20", "w28", "w34", "p34")
        .map(c => s"CAST(CAST($c AS TIMESTAMP) AS DECIMAL(20, 6))") :+ "CAST(p34 AS TIMESTAMP)"
      for (cast <- casts) {
        checkProjection(cast, from = wideView)
        val df = varkaSpark.sql(s"SELECT $cast AS a FROM $wideView")
        df.collect()
        assertKernelsRan(df.queryExecution.executedPlan)
      }
      checkDeclined("CAST(CAST(p35 AS TIMESTAMP) AS DECIMAL(20, 6))", wideView)
    } finally {
      VarkaColumnarToRowExec.setEmitOptionsForTesting(VarkaMatrix.base)
    }
  }

  test("a decimal into a TIMESTAMP is its seconds in microseconds, truncated, the low 64 bits " +
      "past a long, in every mode") {
    // Read back as a decimal, which holds every microsecond: most of these are past year 9999.
    // The division of `b` and `f`, DECIMAL(18, 8) and (17, 7), is exact before 1998 alone.
    val windowed = Set("b", "f")
    for (c <- decimalColumns) {
      val cast = s"CAST(CAST($c AS TIMESTAMP) AS DECIMAL(20, 6))"
      if (windowed(c)) checkDeclined(cast) else checkProjection(cast)
    }
    checkProjection("CAST(c AS TIMESTAMP)")
  }

  test("a boolean into a TIMESTAMP is one microsecond or the epoch, and a TIMESTAMP is true " +
      "unless it is the epoch, where LEGACY alone allows them") {
    val legacy = modes.take(1)
    checkProjection("CAST(bo AS TIMESTAMP)", tryToo = false, in = legacy)
    checkProjection("CAST(ts AS BOOLEAN)", tryToo = false, from = instantView, in = legacy)
    checkProjection("CAST(near AS BOOLEAN)", tryToo = false, from = instantView, in = legacy)
  }

  test("with the decimal cast family off, a cast that rounds runs on the row engine while " +
      "coercion's widening rescale still fuses") {
    withBothConf(org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily
        .DECIMAL_CAST.switchKey(), "false") {
      val query = s"SELECT CAST(c AS BIGINT) AS a, c < e AS b FROM $view"
      checkSparkAnswerMaybeThrows(query)
      val explained = varkaSpark.sql(query).queryExecution
        .explainString(org.apache.spark.sql.execution.ExplainMode.fromString("formatted"))
      val off = org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily.DECIMAL_CAST
        .offReason()
      assert(explained.contains(s"a: residual ($off: "), explained)
      assert(explained.contains("b: fused"), explained)
    }
  }
}
