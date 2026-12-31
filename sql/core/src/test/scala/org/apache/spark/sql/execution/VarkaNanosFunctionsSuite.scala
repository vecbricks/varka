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

/** The functions of a nanosecond timestamp, other than its fields, against the row engine. */
class VarkaNanosFunctionsSuite extends VarkaNanosTable {

  test("the counts since the epoch round down on both sides of it") {
    // No zone moves an instant, and Los Angeles would show one that did.
    inZone("America/Los_Angeles") {
      checkServed(for (c <- precisions.flatMap(p => Seq(s"n$p", s"z$p"));
          unit <- Seq("seconds", "millis", "micros")) yield s"unix_$unit($c)")
    }
  }

  /** The forms of `c`, of the first letter's kind, that keep the second word or write 0 there. */
  private def moved(c: String): Seq[String] = Seq(
    s"$c + INTERVAL '1' DAY", s"$c + INTERVAL '1' MONTH", s"$c - INTERVAL '0.000001' SECOND",
    s"$c + dt", s"$c - dt",
    s"timestampadd(MICROSECOND, q, $c)", s"timestampadd(MINUTE, k, $c)",
    s"timestampadd(DAY, k, $c)", s"timestampadd(QUARTER, k, $c)",
    s"date_trunc('MICROSECOND', $c)", s"date_trunc('SECOND', $c)", s"date_trunc('HOUR', $c)",
    s"date_trunc('DAY', $c)", s"date_trunc('WEEK', $c)", s"date_trunc('MONTH', $c)",
    s"from_utc_timestamp($c, 'America/Los_Angeles')", s"to_utc_timestamp($c, 'Asia/Tokyo')") ++
    (if (c.startsWith("n")) {
      Seq(s"convert_timezone('America/Los_Angeles', $c)",
        s"convert_timezone('America/Los_Angeles', 'Asia/Kolkata', $c)")
    } else {
      Nil
    })

  /**
   * Sums that spread a batch over four years: more changes of offset than any form of steps
   * covers, so whether a kernel serves the batch depends on the host.
   */
  private def movedByYears(c: String): Seq[String] = Seq(s"$c + ym", s"$c - ym")

  test("the sums, the cuts and the changes of zone, in a zone of one offset") {
    inZone("+05:45") {
      checkPairs(Seq("n7", "z7", "n9", "z9").flatMap(c => moved(c) ++ movedByYears(c)))
    }
  }

  test("the sums, the cuts and the changes of zone, in a zone whose offset changes") {
    inZone("America/Los_Angeles") {
      checkPairs(Seq("n8", "z8").flatMap(moved))
      checkAnswers(Seq("n8", "z8").flatMap(movedByYears))
    }
  }

  test("a sum that leaves the range raises Spark's error") {
    inZone("UTC") {
      for (c <- Seq("n9", "z9")) {
        val query = s"SELECT $c + make_ym_interval(2000000 * k, 0) FROM varka_ns"
        val errors = Seq(spark, varkaSpark).map(session =>
          intercept[SparkArithmeticException](session.sql(query).collect()))
        assert(errors(0).getCondition === errors(1).getCondition)
        assert(errors(0).getMessage === errors(1).getMessage)
      }
    }
  }
}
