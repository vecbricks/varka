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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaDecimalCastFault,
  VarkaTestWatchdog}
import org.apache.spark.sql.execution.VarkaMaybeThrows.{Answered, Raised}
import org.apache.spark.sql.types.{BooleanType, ByteType, DataType, DecimalType, IntegerType,
  LongType, ShortType, StructField, StructType}

/**
 * The 64-bit decimal casts (VARKA-350) over an Arrow-cached table, Varka against vanilla Spark in
 * LEGACY, ANSI and TRY: the rows both answer, or the error both raise. Each column holds the
 * named cases of `VARKA-350.md` 3 item 2 for its type - the values where the exact rule and the
 * double rule part (`0.999999999999999999` as `DECIMAL(18, 18)`, `2147483647.99999999` as
 * `DECIMAL(18, 8)` and the three first differences of item 0.14), each target's bounds and one
 * past them, `-0.5`, `-1.5` and `1.5`, Trino's `184467440737095517` at `(18, 0)` into `(18, 2)`,
 * `9.99` and `9.95` into `(2, 1)` (the rounding carry that overflows), and the magnitudes either
 * side of `2^(52 + k)`, where the division's guard first fires - with a null beside them.
 *
 * A cast into a decimal has no output of its own yet (row 157's store over 348b), so its value is
 * read back through a cast to `BIGINT` at scale 0 and through comparisons at its scale. Every
 * query is also checked to run in a Varka kernel: a projection's entry fuses, a filter is a
 * Varka node.
 */
// varka-session-lint: allow the casts are held to vanilla Spark's answers over the Arrow cache,
// whose read path decides between the exact and the double rule (VARKA-365), and to its errors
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
    // A mixed-scale sum of these, DECIMAL(18, 15), is BigDecimal-backed in Spark.
    Column("x", DecimalType(17, 15), decimals(15, "99.999999999999999", "-99.999999999999999",
      "0.5")),
    Column("z", DecimalType(2, 0), decimals(0, "28", "-29", "0")),
    Column("g", DecimalType(10, 0), decimals(0, "2147483647", "-2147483648", "2147483648",
      "-2147483649", "32767", "-32768", "32768", "127", "-128", "128", "-129")),
    Column("h", DecimalType(3, 2), decimals(2, "9.99", "-9.99", "9.95", "9.94", "0.05",
      "-0.05", "1")),
    Column("l", LongType, Seq(9999999999999999L, -9999999999999999L, 10000000000000000L,
      -10000000000000000L, Long.MaxValue, Long.MinValue, 0L, 99L, -100L, null)),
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

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cacheView()
    cacheGuardView()
  }

  override protected def afterAll(): Unit = {
    try {
      Seq(spark, varkaSpark).foreach { session =>
        session.catalog.uncacheTable(view)
        session.catalog.uncacheTable(guardView)
      }
    } finally {
      super.afterAll()
    }
  }

  private val modes = Seq("LEGACY" -> "false", "ANSI" -> "true")

  /**
   * Checks `cast AS a` over the view in every mode: both engines alike, and the entry fused.
   * `tryToo` runs it once more as `try_cast` in place of `CAST`.
   */
  private def checkProjection(cast: String, tryToo: Boolean = true): Unit = {
    val forms = modes.map { case (mode, ansi) => (mode, ansi, cast) } ++
      (if (tryToo) Seq(("TRY", "true", cast.replace("CAST(", "try_cast("))) else Nil)
    for ((mode, ansi, sql) <- forms) {
      withAnsi(ansi.toBoolean) {
        val query = s"SELECT $sql AS a FROM $view"
        withClue(s"$mode: $query") {
          checkSparkAnswerMaybeThrows(query)
          val explained = varkaSpark.sql(query).queryExecution
            .explainString(org.apache.spark.sql.execution.ExplainMode.fromString("formatted"))
          assert(explained.contains("a: fused"), explained)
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

  test("an ANSI or TRY narrowing of a computed decimal of 17 or 18 digits declines, since Spark " +
      "narrows its BigDecimal-backed value through the double: x + z at 127.999999999999999") {
    for (cast <- Seq("CAST(x + z AS TINYINT)", "try_cast(x + z AS TINYINT)",
        "try_cast(x + z AS INT)")) {
      withAnsi(true) {
        val query = s"SELECT $cast AS a FROM $view"
        withClue(query) {
          checkSparkAnswerMaybeThrows(query)
          val explained = varkaSpark.sql(query).queryExecution
            .explainString(org.apache.spark.sql.execution.ExplainMode.fromString("formatted"))
          assert(!explained.contains("a: fused"), explained)
        }
      }
    }
    // Spark's double rule: 127.999999999999999 rounds to 128.0, past TINYINT's range.
    withAnsi(true) {
      val rows = checkSparkAnswerMaybeThrows(
        s"SELECT try_cast(x + z AS TINYINT) AS a FROM $view").asInstanceOf[Answered].rows
      assert(rows.head === Row(null))
    }
    checkProjection("CAST(x AS TINYINT)")
  }

  test("a narrowing of a column a lower projection computed answers as vanilla Spark, which " +
      "takes the double rule for its BigDecimal-backed value") {
    withAnsi(true) {
      val outcome = checkSparkAnswerMaybeThrows(s"SELECT try_cast(s AS TINYINT) AS a, s FROM " +
        s"(SELECT x + z AS s, l + 1 AS q FROM $view)")
      assert(outcome.asInstanceOf[Answered].rows.head.isNullAt(0))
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

  test("the planted fault of row 504, the rescale up checked after its multiply (Trino's " +
      "order), selects Trino's 184467440737095517 into DECIMAL(18, 2) as 0.84") {
    // A filter, so that no division follows the cast: in a projection to BIGINT the other rows'
    // wrapped products trip the truncation's magnitude guard and the batch goes to the row
    // engine, which answers right.
    val query = s"SELECT d FROM $view WHERE CAST(d AS DECIMAL(18, 2)) = 0.84"
    withAnsi(false) {
      assert(spark.sql(query).collect().isEmpty)
      VarkaDecimalCastFault.plantForTesting(VarkaDecimalCastFault.CHECK_AFTER_MULTIPLY)
      try {
        val df = varkaSpark.sql(query)
        // The product 18446744073709551700 wraps to 84, which passes the check as 0.84.
        assert(df.collect().toSeq === Seq(Row(dec("184467440737095517"))))
        assertFused(df.queryExecution.executedPlan)
      } finally {
        VarkaDecimalCastFault.plantForTesting(VarkaDecimalCastFault.NONE)
      }
      checkSparkAnswerMaybeThrows(query)
    }
  }

  test("a precision change at one scale is the precision check alone") {
    checkProjection("CAST(CAST(g AS DECIMAL(5, 0)) AS BIGINT)")
    checkProjection("CAST(CAST(d AS DECIMAL(10, 0)) AS BIGINT)")
    checkFilter("CAST(b AS DECIMAL(12, 8)) > 0")
  }

  test("an integral value into a decimal is guarded by the target's integral digits and " +
      "multiplied by 10^s; type coercion's int into DECIMAL(10, 0) needs no guard") {
    val casts = Seq("l" -> "DECIMAL(18, 2)", "l" -> "DECIMAL(18, 0)", "i" -> "DECIMAL(9, 2)",
      "i" -> "DECIMAL(10, 0)", "s" -> "DECIMAL(4, 2)", "s" -> "DECIMAL(5, 0)",
      "y" -> "DECIMAL(3, 1)", "y" -> "DECIMAL(3, 0)")
    for ((c, to) <- casts) {
      checkProjection(s"CAST(CAST($c AS $to) AS BIGINT)")
    }
    checkFilter("i < c")
    checkFilter("CAST(l AS DECIMAL(18, 2)) > 0.5")
    checkFilter("y = h")
    // Coercion's CAST(i AS DECIMAL(12, 2)) keeps ten integral digits, so it cannot null and a
    // null test over it reads the column; a narrow column's test is lifted to the long lane.
    checkFilter("coalesce(i, c) > 0")
    checkFilter("coalesce(y, h) > 0")
  }

  test("a boolean into a decimal is 1 or 0 at its scale, true overflowing only into " +
      "DECIMAL(p, p)") {
    checkProjection("CAST(CAST(bo AS DECIMAL(3, 2)) AS BIGINT)")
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
