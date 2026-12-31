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

/** The casts of a nanosecond timestamp against the row engine. */
class VarkaNanosCastsSuite extends VarkaNanosTable {

  /** Runs `body` in UTC, in another zone of one offset, and in one whose offset changes. */
  private def inEachZone(body: => Unit): Unit =
    Seq("UTC", "+05:45", "America/Los_Angeles").foreach(zone => inZone(zone)(body))

  private val columns = precisions.flatMap(p => Seq(s"n$p", s"z$p"))

  test("a cast to the other kind's microsecond type moves the value by the session zone") {
    inEachZone {
      checkServed(precisions.flatMap(p => Seq(s"CAST(n$p AS TIMESTAMP_LTZ)",
        s"CAST(z$p AS TIMESTAMP_NTZ)", s"hour(CAST(z$p AS TIMESTAMP_NTZ))")))
    }
  }

  test("a cast to TIME of each precision") {
    inEachZone {
      checkServed(for (c <- columns; to <- 0 to 6) yield s"CAST($c AS TIME($to))")
      checkPairs(for (c <- columns; to <- 7 to 9) yield s"CAST($c AS TIME($to))")
    }
  }

  /** The two kinds of a nanosecond timestamp, and the first letter of a column of each. */
  private val kinds = Seq("NTZ" -> "n", "LTZ" -> "z")

  test("a cast from a DATE and from a microsecond timestamp of either kind") {
    inEachZone {
      checkPairs(for ((kind, _) <- kinds; to <- precisions;
          c <- Seq("d", "CAST(nw AS TIMESTAMP_NTZ)", "CAST(zw AS TIMESTAMP_LTZ)"))
        yield s"CAST($c AS TIMESTAMP_$kind($to))")
    }
  }

  test("a cast between two nanosecond timestamps") {
    inEachZone {
      checkPairs(for ((kind, letter) <- kinds; to <- precisions; c <- columns
          if c != s"$letter$to") yield s"CAST($c AS TIMESTAMP_$kind($to))")
    }
  }

  test("a cast from TIME keeps the time and takes the query's date") {
    // The date can change between the two sessions' queries, so it is not in the answer.
    inZone("+05:45") {
      checkPairs(for ((kind, _) <- kinds; to <- precisions)
        yield s"CAST(CAST(tm AS TIMESTAMP_$kind($to)) AS TIME(9))")
    }
    // The date itself, and a TIME of fewer digits: against the date the query reads.
    inEachZone {
      checkAnswers(for ((kind, _) <- kinds;
          e <- Seq("datediff(CAST(tm AS TIMESTAMP_%s(9)), current_date())",
            "CAST(CAST(CAST(tm AS TIME(6)) AS TIMESTAMP_%s(9)) AS TIME(9))"))
        yield e.format(kind))
    }
  }

  test("every count of nanoseconds within a microsecond is floored as Spark floors it") {
    inZone("UTC") {
      for (session <- Seq(spark, varkaSpark)) {
        session.sql("SELECT id AS i, timestamp_nanos(id - 500000) AS z9, " +
          "CAST(timestamp_nanos(id * 1001) AS TIMESTAMP_NTZ(9)) AS n9 FROM range(0, 1000, 1, 1)")
          .createOrReplaceTempView("varka_ns_all")
        session.catalog.cacheTable("varka_ns_all")
      }
      try {
        val casts = for (c <- Seq("n9", "z9"); to <- 7 to 9) yield s"CAST($c AS TIME($to))"
        val query = s"SELECT i, ${casts.mkString(", ")} FROM varka_ns_all"
        val actual = varkaSpark.sql(query)
        checkAnswer(actual, expectedSql(query, actual))
        if (pairsFuse) assertKernelsRan(actual.queryExecution.executedPlan)
      } finally {
        for (session <- Seq(spark, varkaSpark)) {
          session.catalog.uncacheTable("varka_ns_all")
          session.catalog.dropTempView("varka_ns_all")
        }
      }
    }
  }
}
