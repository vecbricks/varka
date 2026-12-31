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

/** The functions of a nanosecond timestamp, other than its fields, against the row engine. */
class VarkaNanosFunctionsSuite extends VarkaNanosTable {

  test("the counts since the epoch round down on both sides of it") {
    // No zone moves an instant, and Los Angeles would show one that did.
    inZone("America/Los_Angeles") {
      checkServed(for (c <- precisions.flatMap(p => Seq(s"n$p", s"z$p"));
          unit <- Seq("seconds", "millis", "micros")) yield s"unix_$unit($c)")
    }
  }
}
