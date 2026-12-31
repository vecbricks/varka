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

/**
 * The fields and the date functions of a nanosecond timestamp against the row engine. That each
 * is its microsecond twin's kernel is `VarkaNanosTwinSuite`'s.
 */
class VarkaNanosFieldsSuite extends VarkaNanosTable {

  private def fields(c: String, w: String): Seq[String] = Seq(
    s"hour($c)", s"minute($c)", s"second($c)", s"year($c)", s"quarter($c)", s"month($c)",
    s"day($c)", s"dayofyear($c)", s"dayofweek($c)", s"weekday($c)", s"weekofyear($c)",
    s"extract(YEAROFWEEK FROM $c)", s"date_part('DOW_ISO', $c)", s"last_day($c)",
    s"next_day($c, 'MONDAY')", s"trunc($c, 'QUARTER')", s"date_add($c, k)", s"date_sub($c, k)",
    s"datediff($c, $w)", s"datediff(d, $c)", s"add_months($c, k)")

  test("the fields and the date functions of each precision, in a zone of one offset") {
    inZone("+05:45") {
      checkServed(precisions.flatMap(p => fields(s"n$p", "nw") ++ fields(s"z$p", "zw")))
    }
  }

  test("the fields and the date functions of an instant follow a zone's changes of offset") {
    inZone("America/Los_Angeles")(checkServed(fields("z9", "zw")))
  }

  test("a field in a filter's condition") {
    inZone("America/Los_Angeles") {
      for (c <- Seq("n9", "z9");
          condition <- Seq(s"hour($c) >= 2", s"month($c) = 3", s"datediff($c, d) > 0")) {
        val query = s"SELECT i FROM varka_ns WHERE $condition"
        val actual = varkaSpark.sql(query)
        checkAnswer(actual, expectedSql(query, actual))
        val plan = actual.queryExecution.executedPlan
        assertKernelsRan(plan)
        // Spark adds a null test, which fuses by itself: no condition may be left to a row filter.
        assert(find(plan)(_.isInstanceOf[FilterExec]).isEmpty, s"$condition:\n$plan")
      }
    }
  }
}
