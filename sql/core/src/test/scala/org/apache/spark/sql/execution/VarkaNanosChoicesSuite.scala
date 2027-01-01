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
package org.apache.spark.sql.execution

/** The choices between nanosecond timestamps against the row engine. */
class VarkaNanosChoicesSuite extends VarkaNanosTable {

  // The coverage rows hold each choice at each precision; here they write the cache's struct, of
  // values with nulls and in a batch with the change of a zone.
  test("each choice, and one with a null, a literal and another choice") {
    inZone("UTC") {
      checkPairs(Seq(
        "if(n7 < nw, n7, nw)", "CASE WHEN z9 = zw THEN zw WHEN k > 0 THEN z9 END",
        "nullif(n9, nw)", "nvl2(k, z8, zw)",
        "greatest(n9, NULL, nw)", "least(n7, n8, nw)",
        "greatest(z9, TIMESTAMP_LTZ '2021-03-14 10:00:00.000000001Z')",
        "if(d IS NULL, NULL, z8)",
        "greatest(if(n7 < nw, n7, n8), nw)", "if(greatest(n9, nw) = nw, least(n9, nw), n8)",
        "if(q > 0, n9 + INTERVAL '1' DAY, date_trunc('SECOND', nw))",
        "CASE WHEN k = 1 THEN z9 WHEN k = 2 THEN zw WHEN q > 0 THEN z7 ELSE z8 END"))
    }
  }

  test("a choice under a condition of each type of column") {
    inZone("UTC") {
      checkPairs(Seq("k > 0", "q > 0", "d > DATE '2021-01-01'", "tm IS NULL",
        "n9 IS NULL", "k > 0 AND n9 < nw", "q IN (1234567, -1234567)")
        .map(c => s"if($c, n9, nw)"))
      checkAnswers(Seq("if(k + 0.5D > 1, n9, nw)", "if(i IN (1, 2, 5), n9, nw)",
        "if(CAST(k AS TINYINT) > 0, z9, zw)", "if(CAST(k AS STRING) = '1', n9, nw)",
        "if(CAST(q AS DECIMAL(20, 2)) > 0.5, n9, nw)"))
    }
  }

  test("what reads a choice: a comparison, a cast, a field, a count and a hash") {
    inZone("America/Los_Angeles") {
      checkPairs(Seq("greatest(n9, nw) < nw", "if(z9 < zw, z9, zw) <=> z9",
        "CAST(greatest(z9, zw) AS TIMESTAMP_NTZ(7))", "hash(greatest(n9, nw))",
        "unix_micros(greatest(z9, zw))", "hour(if(k > 0, z9, zw))",
        "CAST(least(z9, zw) AS DATE)"))
      // The seconds of a pick are near the depth a kernel takes.
      checkAnswers(Seq("extract(SECOND FROM least(z9, zw))"))
      val query = "SELECT i FROM varka_ns WHERE greatest(n9, nw) > n9 OR nullif(z9, zw) IS NULL"
      val actual = varkaSpark.sql(query)
      checkAnswer(actual, expectedSql(query, actual))
    }
  }
}
