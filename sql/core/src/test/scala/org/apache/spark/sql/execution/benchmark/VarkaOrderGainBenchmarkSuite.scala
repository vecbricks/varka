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

package org.apache.spark.sql.execution.benchmark

import scala.jdk.CollectionConverters._

import org.apache.spark.sql.QueryTest
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.PinsDefaults
import org.apache.spark.sql.execution.VarkaSharedSessions
import org.apache.spark.sql.execution.benchmark.VarkaOrderGainBenchmark.Order
import org.apache.spark.sql.internal.SQLConf

/**
 * The checks of [[VarkaOrderGainBenchmark]] at a small size in every build, so that a table that
 * is not in its order, or a query that answers differently over one, fails a pull request and not
 * a runner dispatch. The benchmark runs at the emitter's defaults, so the option matrix runs the
 * suite there alone.
 */
class VarkaOrderGainBenchmarkSuite extends QueryTest with VarkaSharedSessions {

  test("each use answers alike over the rows in every order, with Varka off and on", PinsDefaults) {
    // As in the benchmark's sessions: with adaptive execution on, the scan of a cached table that
    // was sorted sits inside an adaptive plan, where the check of the cache does not look.
    withBothConf(SQLConf.ADAPTIVE_EXECUTION_ENABLED.key, "false") {
      withBothConf(SQLConf.SESSION_LOCAL_TIMEZONE.key, VarkaOrderGainBenchmark.ZONE) {
        val sessions = Seq(spark, varkaSpark)
        try {
          sessions.foreach(VarkaOrderGainBenchmark.cacheTables(_, VarkaOrderGainBenchmark.DRY_ROWS))
          // Also as a run at 128 bits on x86 plans them, where Varka leaves some to the row path.
          forEachTwoLaneRefusal { _ =>
            for (use <- VarkaOrderGainBenchmark.uses().asScala) {
              val facts = VarkaOrderGainBenchmark.check(
                spark, varkaSpark, use, VarkaOrderGainBenchmark.DRY_ROWS).asScala
              assert(facts.map(_.order()).toSeq === Order.values().toSeq)
              // A comparison of ints is a kernel at every width. Were it not one here, the uses
              // would set the row engine against itself. The zone functions may take the row path:
              // a batch of this small table spans years.
              if (use.title().startsWith("a filter that keeps half")) {
                facts.foreach(fact => assert(fact.run().ranAsKernel(), fact.line()))
              }
            }
          }
        } finally {
          sessions.foreach(VarkaOrderGainBenchmark.uncacheTables)
        }
      }
    }
  }
}
