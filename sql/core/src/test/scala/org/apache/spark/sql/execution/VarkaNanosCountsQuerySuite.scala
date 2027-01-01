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

import org.apache.spark.SparkArithmeticException
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.CheckedIntMultiply

/** The counts of nanoseconds added to a timestamp or read as one, against the row engine. */
class VarkaNanosCountsQuerySuite extends VarkaNanosTable {

  private val columns = precisions.flatMap(p => Seq(s"n$p", s"z$p"))

  test("timestampadd of nanoseconds carries into the microsecond and borrows from it") {
    for (zone <- Seq("+05:45", "America/Los_Angeles")) {
      inZone(zone) {
        checkPairs(columns.flatMap(c => Seq(s"timestampadd(NANOSECOND, q, $c)",
          s"timestampadd(NANOSECOND, CAST(k AS BIGINT) * 1000003, $c)",
          s"timestampadd(NANOSECOND, k, $c)",
          s"timestampadd(NANOSECOND, 1, $c)", s"timestampadd(NANOSECOND, -1001, $c)")))
      }
    }
  }

  test("timestamp_nanos of a count of each integral type") {
    inZone("UTC") {
      // Under ANSI the product of two ints is three levels deeper where checkedIntMultiply is
      // LONG_TREE, and the last entry's second word is 17, one past the cap of a tree with a SHORT
      // lane. Every other configuration holds the entry to its own cap; inZone puts the options
      // back.
      val options = VarkaColumnarToRowExec.currentEmitOptions
      if (options.checkedIntMultiply == CheckedIntMultiply.LONG_TREE) {
        VarkaColumnarToRowExec.setEmitOptionsForTesting(options.withMaxChainDepth(32))
      }
      checkPairs(Seq("timestamp_nanos(q)", "timestamp_nanos(CAST(k AS BIGINT) * 1000000007)",
        "timestamp_nanos(CAST(k AS TINYINT))", "timestamp_nanos(CAST(k * 1000 AS SMALLINT))"))
    }
  }

  test("unix_nanos, its arithmetic and its comparison") {
    inZone("America/Los_Angeles") {
      checkPairs(columns.map(c => s"unix_nanos($c)") ++
        Seq("unix_nanos(n9) - unix_nanos(nw)", "unix_nanos(z9) + q",
          "unix_nanos(z9) > unix_nanos(zw)", "unix_nanos(n7) = 0"))
      checkAnswers(Seq("coalesce(unix_nanos(n9), q)", "unix_nanos(z9) IS NULL"))
    }
  }

  test("counts past a kernel's range and at the ends of a BIGINT") {
    inZone("UTC") {
      checkAnswers(Seq("n9", "z9").flatMap(c =>
        Seq(s"timestampadd(NANOSECOND, q * 100000000000, $c)",
          s"timestampadd(NANOSECOND, 9223372036854775807, $c)",
          s"timestampadd(NANOSECOND, CAST(NULL AS BIGINT), $c)")) ++
        Seq("timestamp_nanos(9223372036854775807 - abs(k))",
          "timestamp_nanos(-9223372036854775807 + abs(k))"))
    }
  }

  /** Both sessions raise one error for `entry` over the table. */
  private def checkRaises(entry: String): Unit = withClue(entry + ": ") {
    val errors = Seq(spark, varkaSpark).map(session =>
      intercept[SparkArithmeticException](session.sql(s"SELECT $entry FROM varka_ns").collect()))
    assert(errors(0).getCondition === errors(1).getCondition)
    assert(errors(0).getMessage === errors(1).getMessage)
  }

  /** The timestamp of `micros` microseconds, read from a column and not folded. */
  private def instant(micros: String): String =
    s"CAST(timestamp_micros($micros + 0 * k) AS TIMESTAMP_LTZ(9))"

  test("a sum past the last microsecond raises Spark's error") {
    inZone("UTC") {
      checkRaises(s"timestampadd(NANOSECOND, 1000 + abs(k), ${instant("9223372036854775807")})")
    }
  }

  test("unix_nanos at the last count of 21 digits and past it") {
    inZone("UTC") {
      val ends = Seq("999999999999999999", "-999999999999999999").map(instant)
      checkPairs(ends.map(t => s"unix_nanos($t)"))
      // The one microsecond that the kernel leaves to the row engine, which answers it.
      val last = s"timestampadd(NANOSECOND, 1, ${instant("-1000000000000000000")})"
      checkAnswers(Seq(s"unix_nanos($last)"))
      for (micros <- Seq("1000000000000000000", "-1000000000000000000")) {
        checkRaises(s"unix_nanos(${instant(micros)})")
      }
    }
  }

  test("every nanosecond of a microsecond with counts of every remainder") {
    inZone("UTC") {
      val sessions = Seq(spark, varkaSpark)
      try {
        for (session <- sessions) {
          session.sql("SELECT id AS i, pmod(id * 7919, 4001) - 2000 AS b, " +
            "timestamp_nanos(id * 1001 - 10000000) AS z9, " +
            "CAST(timestamp_nanos(id * 1001 - 10000000) AS TIMESTAMP_NTZ(7)) AS n7 " +
            "FROM range(0, 20000, 1, 1)").createOrReplaceTempView("varka_ns_counts")
          session.catalog.cacheTable("varka_ns_counts")
        }
        val query = "SELECT i, timestampadd(NANOSECOND, b, z9) AS z, " +
          "timestampadd(NANOSECOND, b, n7) AS n, timestamp_nanos(i * 999983 - b) AS t " +
          "FROM varka_ns_counts"
        val actual = varkaSpark.sql(query)
        checkAnswer(actual, expectedSql(query, actual))
        if (pairsFuse) assertKernelsRan(actual.queryExecution.executedPlan)
      } finally {
        for (session <- sessions) {
          session.catalog.uncacheTable("varka_ns_counts")
          session.catalog.dropTempView("varka_ns_counts")
        }
      }
    }
  }
}
