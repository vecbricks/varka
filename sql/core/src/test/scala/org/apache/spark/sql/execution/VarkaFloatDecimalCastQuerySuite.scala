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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.execution.VarkaMaybeThrows.{Answered, Raised}
import org.apache.spark.sql.types.{DoubleType, FloatType, StructField, StructType}

/**
 * The casts of `DOUBLE` and `FLOAT` into a decimal of 18 digits or fewer (VARKA-346, part 346c)
 * over an Arrow-cached table, Varka against vanilla Spark in LEGACY, ANSI and TRY: the rows both
 * answer, or the error both raise. Spark's cast is `HALF_UP` of the double's shortest decimal, a
 * float widened first, NaN and the infinities null in every mode and an overflow null under
 * LEGACY and TRY and `NUMERIC_VALUE_OUT_OF_RANGE` under ANSI. The `x` column holds
 * spark-rapids' vectors (`9.95`, `3527.61953125`, `10.3`), the ties `2.675`, `1.005` and
 * `0.125`, the signed zeros, the carry that overflows `DECIMAL(2, 1)`, NaN, the infinities and a
 * null; the `f` column the float `9.95f`, which widens to 9.949999809265137. The `band` column
 * holds a value of `DECIMAL(18, 2)`'s band, `1.0E13 + 0.5`, whose batch the row engine answers.
 *
 * A cast into a decimal has no output of its own yet (row 348b's decimal values), so its value
 * is read back through a cast to `BIGINT` and through comparisons at its scale, as
 * `VarkaDecimalCastQuerySuite` reads 350's casts.
 */
// varka-session-lint: allow the casts are held to vanilla Spark's answers and errors in every
// mode over the Arrow cache
class VarkaFloatDecimalCastQuerySuite extends VarkaMaybeThrows with VarkaTestWatchdog {

  private val view = "varka_float_decimal_casts"

  private val xs: Seq[Any] = Seq(9.95, 3527.61953125, 10.3, 2.675, 1.005, 0.125, -0.0, 0.0,
    -0.004, -0.5, 2.5, -2.5, 9.94, -9.95, 99.5, 12345678.9, 1.0E15, Double.NaN,
    Double.PositiveInfinity, Double.NegativeInfinity, null)

  private val fs: Seq[Any] = Seq(9.95f, 2.675f, -0.5f, 0.125f, 1.0E7f, Float.NaN,
    Float.PositiveInfinity, null)

  private val bands: Seq[Any] = Seq(1.0E13 + 0.5, 1.5, null)

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    val schema = StructType(Seq(StructField("x", DoubleType), StructField("f", FloatType),
      StructField("band", DoubleType)))
    val rows = Seq(xs, fs, bands).map(_.length).max
    val data = (0 until rows).map(r =>
      Row(xs.lift(r).orNull, fs.lift(r).orNull, bands.lift(r).orNull))
    Seq(spark, varkaSpark).foreach { session =>
      session.createDataFrame(session.sparkContext.parallelize(data, 1), schema)
        .createOrReplaceTempView(view)
      session.catalog.cacheTable(view)
    }
  }

  override protected def afterAll(): Unit = {
    try {
      Seq(spark, varkaSpark).foreach(_.catalog.uncacheTable(view))
    } finally {
      super.afterAll()
    }
  }

  private val modes = Seq("LEGACY" -> "false", "ANSI" -> "true")

  /** Checks `cast AS a` in LEGACY, ANSI and as `try_cast`: both engines alike, the entry fused. */
  private def checkProjection(cast: String): Unit = {
    val forms = modes.map { case (mode, ansi) => (mode, ansi, cast) } :+
      (("TRY", "true", cast.replace("CAST(CAST(", "CAST(try_cast(")))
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
        val query = s"SELECT x, f FROM $view WHERE $condition"
        withClue(s"$mode: $query") {
          checkSparkAnswerMaybeThrows(query)
          assertFused(varkaSpark.sql(query).queryExecution.executedPlan)
        }
      }
    }
  }

  test("a double cast to a decimal is HALF_UP of its shortest decimal at every target, NaN and " +
      "the infinities null, an overflow null or Spark's error") {
    for (to <- Seq("DECIMAL(10, 2)", "DECIMAL(9, 1)", "DECIMAL(2, 1)", "DECIMAL(3, 0)",
        "DECIMAL(18, 0)", "DECIMAL(18, 7)", "DECIMAL(5, 5)", "DECIMAL(17, 3)")) {
      checkProjection(s"CAST(CAST(x AS $to) AS BIGINT)")
    }
  }

  test("a float widens to its double first: 9.95f casts to 9.9 at scale 1") {
    for (to <- Seq("DECIMAL(9, 1)", "DECIMAL(10, 2)", "DECIMAL(3, 0)")) {
      checkProjection(s"CAST(CAST(f AS $to) AS BIGINT)")
    }
    checkFilter("CAST(f AS DECIMAL(9, 1)) = 9.9")
  }

  test("the fraction is pinned by comparisons: spark-rapids' vectors, the ties and the carry") {
    checkFilter("CAST(x AS DECIMAL(3, 1)) = 10.0")
    checkFilter("CAST(x AS DECIMAL(10, 2)) = 2.68")
    checkFilter("CAST(x AS DECIMAL(10, 2)) = 1.01")
    checkFilter("CAST(x AS DECIMAL(10, 2)) = 0.13")
    checkFilter("CAST(x AS DECIMAL(18, 7)) = 3527.6195313")
    checkFilter("CAST(x AS DECIMAL(10, 2)) < 0")
    checkFilter("CAST(x AS DECIMAL(2, 1)) > 9.8")
    withAnsi(false) {
      val rows = checkSparkAnswerMaybeThrows(
        s"SELECT x FROM $view WHERE CAST(x AS DECIMAL(10, 2)) = 2.68").asInstanceOf[Answered]
      assert(rows.rows === Seq(Row(2.675)))
    }
  }

  test("under ANSI a double past the target's digits raises Spark's error from the row engine") {
    withAnsi(true) {
      checkSparkAnswerMaybeThrows(s"SELECT CAST(CAST(x AS DECIMAL(2, 1)) AS BIGINT) AS a " +
        s"FROM $view") match {
        case r: Raised =>
          assert(r.condition.startsWith("NUMERIC_VALUE_OUT_OF_RANGE"), r)
        case a => fail(s"expected NUMERIC_VALUE_OUT_OF_RANGE, both answered $a")
      }
    }
  }

  test("a batch holding a value of the band answers as Spark does, through the row engine") {
    for ((mode, ansi) <- modes) {
      withAnsi(ansi.toBoolean) {
        val query = s"SELECT CAST(CAST(band AS DECIMAL(18, 2)) AS BIGINT) AS a FROM $view"
        withClue(s"$mode: $query")(checkSparkAnswerMaybeThrows(query))
      }
    }
  }
}
