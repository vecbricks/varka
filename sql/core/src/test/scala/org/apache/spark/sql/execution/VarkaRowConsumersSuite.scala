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

import scala.jdk.CollectionConverters._

import org.apache.spark.sql.{Row, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaOutputSpec.FusedOutput
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTestWatchdog
import org.apache.spark.sql.types.{DateType, IntegerType, LongType, StructField, StructType}

/**
 * The operators that read the rows of a [[VarkaColumnarToRowExec]], against the row engine. The
 * node hands out one row object over a block it writes again, so an operator that keeps a row it
 * did not copy, or a row whose bytes are not Spark's, shows as a wrong answer here.
 */
class VarkaRowConsumersSuite extends VarkaMaybeThrows with VarkaTestWatchdog {

  private val table = "varka_row_consumers"

  /** One partition whose batches hold more rows than a block does, with few distinct keys. */
  private def cache(session: SparkSession): Unit = {
    val rows = (0 until 7000).map { i =>
      Row(if (i % 7 == 3) null else LocalDate.ofEpochDay(i * 37 % 500 - 250),
        if (i % 11 == 5) null else i * 31 % 300 - 150,
        if (i % 5 == 1) null else (i * 9973L % 400 - 200) * 1000000007L)
    }
    val schema = StructType(Seq(
      StructField("d", DateType), StructField("i", IntegerType), StructField("l", LongType)))
    session.createDataFrame(session.sparkContext.parallelize(rows, 1), schema)
      .createOrReplaceTempView(table)
    session.catalog.cacheTable(table)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    cache(spark)
    cache(varkaSpark)
  }

  /** The long lane: a long, a decimal of one word and one of over 18 digits, all fused. */
  private val longs = "SELECT l + 1 AS a, CAST(l AS DECIMAL(16, 2)) AS b, " +
    s"CAST(l AS DECIMAL(38, 4)) AS c FROM $table"

  /** The int lane: a date and two ints, all fused. */
  private val ints = s"SELECT date_add(d, 3) AS a, i + 1 AS b, i - 7 AS c FROM $table"

  /**
   * Varka's answer is Spark's, over a plan with a node all of whose entries one kernel computes,
   * the form whose rows are written a block at a time, and each such node's kernel ran.
   */
  private def check(query: String): Unit = {
    val actual = varkaSpark.sql(query)
    checkAnswer(actual, expectedSql(query, actual))
    val plan = actual.queryExecution.executedPlan
    val blocks = collect(plan) {
      case v: VarkaColumnarToRowExec if v.classification.isPresent &&
        v.classification.get.specs.asScala.forall(_.isInstanceOf[FusedOutput]) => v
    }
    assert(blocks.nonEmpty, s"no Varka row node that fuses whole in the plan of $query:\n$plan")
    blocks.foreach(node => assert(node.metrics("numVarkaBatches").value > 0, node))
  }

  test("collect, limit, a sort, a grouping, a shuffle and a union over the node's rows") {
    // A union of two Varka projections passes their batches on, and no row node is in its plan. A
    // range gives rows alone, so beside it the union reads the rows of the other side's node.
    val rangeLongs = "SELECT id, CAST(id AS DECIMAL(16, 2)), CAST(id AS DECIMAL(38, 4)) " +
      "FROM range(10)"
    val rangeInts = "SELECT date_add(DATE'2021-01-01', CAST(id AS INT)), CAST(id AS INT), " +
      "CAST(id AS INT) FROM range(10)"
    for ((rows, rowsOnly) <- Seq(longs -> rangeLongs, ints -> rangeInts)) {
      Seq(
        rows,
        s"SELECT * FROM ($rows) ORDER BY c, b, a",
        s"SELECT * FROM ($rows) ORDER BY c, b, a LIMIT 50",
        s"SELECT DISTINCT * FROM ($rows)",
        s"SELECT a, b, c, count(*) FROM ($rows) GROUP BY a, b, c",
        s"SELECT /*+ REPARTITION(3, c) */ * FROM ($rows)",
        s"($rows) UNION ALL ($rowsOnly)").foreach(check)
    }
  }

  test("joins on the node's rows: hashed, sorted and nested") {
    for (rows <- Seq(longs, ints)) {
      // On all three columns, so that equal values in unequal bytes would not meet. The outer side
      // keeps its null keys, so no filter on them is pushed under its projection.
      Seq("BROADCAST", "MERGE", "SHUFFLE_HASH").foreach { hint =>
        check(s"SELECT /*+ $hint(y) */ x.a, x.b, x.c, y.n FROM ($rows) x " +
          s"LEFT JOIN (SELECT a, b, c, count(*) AS n FROM ($rows) GROUP BY a, b, c) y " +
          "ON x.a = y.a AND x.b = y.b AND x.c = y.c")
      }
      check(s"SELECT x.a, x.b, y.c FROM ($rows LIMIT 60) x LEFT JOIN ($rows LIMIT 60) y " +
        "ON x.b < y.b")
    }
  }
}
