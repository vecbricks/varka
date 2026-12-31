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
      checkPairs(Seq("timestamp_nanos(q)", "timestamp_nanos(CAST(k AS BIGINT) * 1000000007)",
        "timestamp_nanos(CAST(k AS TINYINT))", "timestamp_nanos(CAST(k * 1000 AS SMALLINT))"))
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

  test("a sum past the last microsecond raises Spark's error") {
    inZone("UTC") {
      val query = "SELECT timestampadd(NANOSECOND, 1000 + abs(k), " +
        "CAST(timestamp_micros(9223372036854775807 - 0 * k) AS TIMESTAMP_LTZ(9))) FROM varka_ns"
      val errors = Seq(spark, varkaSpark).map(session =>
        intercept[SparkArithmeticException](session.sql(query).collect()))
      assert(errors(0).getCondition === errors(1).getCondition)
      assert(errors(0).getMessage === errors(1).getMessage)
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
