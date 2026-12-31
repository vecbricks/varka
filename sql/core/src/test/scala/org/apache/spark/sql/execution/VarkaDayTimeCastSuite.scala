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

import java.time.Duration
import java.time.temporal.ChronoUnit

import org.apache.spark.sql.{QueryTest, Row, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.types.{DayTimeIntervalType, DecimalType, StructField, StructType}

/**
 * A day-time interval cast to another field range, against the row engine. Spark truncates the
 * count of microseconds to the target's end field, toward zero, whatever the source's own end
 * field is, and raises in neither ANSI mode. The source's end field matters because a stored
 * count need not be whole units of it: `CAST(1.0001 AS INTERVAL HOUR)` keeps the 0.36 seconds,
 * so the table holds an HOUR and a DAY column made that way.
 */
class VarkaDayTimeCastSuite extends QueryTest with VarkaSharedSessions with VarkaTestWatchdog {

  /** One target an end field; `VarkaEmitterIntervalCastSuite` runs every pair of types. */
  private val casts = for {
    column <- Seq("dt", "h", "dy")
    target <- Seq("DAY", "DAY TO HOUR", "HOUR TO MINUTE")
    // A cast to the column's own type is not in the plan, so nothing is left to compile.
    if !(column == "dy" && target == "DAY")
  } yield (column, target)

  private def rows: Seq[Row] = {
    val units = Seq(86400000000L, 3600000000L, 60000000L)
    val near = for {
      unit <- units
      k <- Seq(0L, 1L, 2L, 25L, 1000L, Long.MaxValue / unit)
      off <- Seq(-1L, 0L, 1L)
      sign <- Seq(1L, -1L)
    } yield sign * (k * unit + off)
    val ends = Seq(Long.MinValue, Long.MinValue + 1, Long.MaxValue, Long.MaxValue - 1)
    val spread = (0 until 2000).map(i => (i * 0x9E3779B97F4A7C15L) >> (i % 50))
    (near ++ ends ++ spread).zipWithIndex.map { case (micros, i) =>
      // The decimal is a number of hours or of days with a part of a unit left over.
      val part = java.math.BigDecimal.valueOf((i - 1000) * 1000037L, 7)
      Row(if (i % 13 == 3) null else Duration.of(micros, ChronoUnit.MICROS),
        if (i % 17 == 5) null else part)
    }
  }

  private def cache(session: SparkSession): Unit = {
    val schema = StructType(Seq(
      StructField("dt", DayTimeIntervalType()), StructField("part", DecimalType(18, 7))))
    session.createDataFrame(session.sparkContext.parallelize(rows, 1), schema)
      .createOrReplaceTempView("varka_dtc_source")
    session.sql("SELECT dt, CAST(part AS INTERVAL HOUR) AS h, CAST(part AS INTERVAL DAY) AS dy " +
      "FROM varka_dtc_source").createOrReplaceTempView("varka_dtc")
    session.catalog.cacheTable("varka_dtc")
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cache(spark)
    cache(varkaSpark)
  }

  for (ansi <- Seq(true, false)) {
    test(s"a day-time interval casts to a coarser end as the row engine does, ANSI $ansi") {
      withAnsi(ansi) {
        for ((column, target) <- casts) {
          val query = s"SELECT CAST($column AS INTERVAL $target) AS c, " +
            s"TRY_CAST($column AS INTERVAL $target) AS t FROM varka_dtc"
          val actual = varkaSpark.sql(query)
          checkAnswer(actual, spark.sql(query).collect().toSeq)
          val plan = actual.queryExecution.executedPlan
          assertKernelsRan(plan)
          val node = collectFirst(plan) { case v if isVarkaNode(v) => v }.get
          assert(node.metrics("numFallbackBatchesDeclined").value === 0L, query)
        }
      }
    }
  }

  test("a stored count holds a part of its type's unit, which a cast to a finer type drops") {
    val parts = spark.sql("SELECT count(*) FROM varka_dtc WHERE " +
      "CAST(h AS INTERVAL HOUR TO SECOND) <> CAST(h AS INTERVAL HOUR TO MINUTE)").head()
    assert(parts.getLong(0) > 0L)
  }
}
