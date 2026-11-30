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
import org.apache.spark.sql.execution.VarkaMaybeThrows.Raised
import org.apache.spark.sql.types.{DoubleType, FloatType, StructField, StructType}

/**
 * The floating remainders (VARKA-346, part 346a) over an Arrow-cached table, Varka against
 * vanilla Spark in LEGACY, ANSI and TRY: `%`, `mod`, `try_mod` and `pmod` over `DOUBLE` and
 * `FLOAT` columns and over a literal divisor, the rows both answer or the error both raise. The
 * `x` and `y` columns hold the cells of `VARKA-346.md` 3.1 (an infinite divisor, an infinite
 * dividend, NaN, exact multiples with their signed zeros, `pmod`'s `-0.0`, `-1e-300` and
 * negative-divisor cases) and a null; `z` holds a zero divisor of each sign, which is null under
 * LEGACY and TRY and `REMAINDER_BY_ZERO` under ANSI; `w` a quotient past `2^53`, whose batch the
 * row engine answers.
 */
// varka-session-lint: allow the remainders are held to vanilla Spark's answers and errors in
// every mode over the Arrow cache
class VarkaFloatRemainderQuerySuite extends VarkaMaybeThrows with VarkaTestWatchdog {

  private val view = "varka_float_remainders"

  private val pairs: Seq[(Any, Any)] = Seq((5.0, Double.NegativeInfinity),
    (Double.PositiveInfinity, 2.0), (Double.NaN, 2.0), (2.0, Double.NaN), (6.0, 3.0),
    (-6.0, 3.0), (-0.0, 3.0), (-3.0, 3.0), (-1e-300, 1.0), (-1.0, -3.0), (7.5, 2.0),
    (-7.5, -2.0), (5.3, 0.1), (Double.MinPositiveValue, 1.0), (1.0E10, 3.0), (null, 2.0),
    (3.0, null))

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    val schema = StructType(Seq(StructField("x", DoubleType), StructField("y", DoubleType),
      StructField("f", FloatType), StructField("g", FloatType), StructField("z", DoubleType),
      StructField("w", DoubleType)))
    val zs = Seq(0.0, -0.0)
    val data = pairs.zipWithIndex.map { case ((x, y), i) =>
      def narrow(v: Any): Any = v match {
        case d: Double => d.toFloat
        case other => other
      }
      Row(x, y, narrow(x), narrow(y), zs.lift(i).getOrElse(2.0), if (i == 0) 1.0E300 else 1.0)
    }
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

  /** Checks `form AS a` in both modes: both engines alike, and the entry fused. */
  private def check(form: String): Unit = {
    for ((mode, ansi) <- modes) {
      withAnsi(ansi.toBoolean) {
        val query = s"SELECT $form AS a FROM $view"
        withClue(s"$mode: $query") {
          checkSparkAnswerMaybeThrows(query)
          val explained = varkaSpark.sql(query).queryExecution
            .explainString(org.apache.spark.sql.execution.ExplainMode.fromString("formatted"))
          assert(explained.contains("a: fused"), explained)
        }
      }
    }
  }

  test("x % y, mod, try_mod and pmod over doubles and floats are Spark's in every mode") {
    for (form <- Seq("x % y", "mod(x, y)", "try_mod(x, y)", "pmod(x, y)", "x % 2.5D",
        "pmod(x, -2.5D)", "f % g", "pmod(f, g)", "try_mod(f, g)", "f % 2.5F")) {
      check(form)
    }
  }

  test("a zero divisor of either sign is null under LEGACY and in try_mod, and raises " +
      "REMAINDER_BY_ZERO under ANSI") {
    check("try_mod(x, z)")
    withAnsi(false)(checkSparkAnswerMaybeThrows(s"SELECT x % z AS a, pmod(x, z) AS b FROM $view"))
    withAnsi(true) {
      checkSparkAnswerMaybeThrows(s"SELECT x % z AS a FROM $view") match {
        case r: Raised => assert(r.condition === "REMAINDER_BY_ZERO", r)
        case a => fail(s"expected REMAINDER_BY_ZERO, both answered $a")
      }
    }
  }

  test("a batch whose quotient reaches 2^53 answers as Spark does, through the row engine") {
    for ((mode, ansi) <- modes) {
      withAnsi(ansi.toBoolean) {
        val query = s"SELECT w % 1.0E-10D AS a, pmod(w, 3.0D) AS b FROM $view"
        withClue(s"$mode: $query")(checkSparkAnswerMaybeThrows(query))
      }
    }
    // The batches the guard declined are counted under the band's own reason.
    val df = varkaSpark.sql(s"SELECT w % 1.0E-10D AS a, pmod(w, 3.0D) AS b FROM $view")
    df.collect()
    val node = collectFirst(df.queryExecution.executedPlan) { case v if isVarkaNode(v) => v }
      .getOrElse(fail(s"no Varka node in:\n${df.queryExecution.executedPlan.treeString}"))
    val declined = node.metrics("numFallbackBatchesDeclined").value
    assert(declined > 0L, s"nothing declined:\n${node.treeString}")
    assert(VarkaFallbackReasons.counts(node).get("remainder-band") === declined)
  }
}
