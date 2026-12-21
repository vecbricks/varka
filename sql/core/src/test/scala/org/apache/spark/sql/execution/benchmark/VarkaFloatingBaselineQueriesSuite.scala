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
import org.apache.spark.sql.execution.{VarkaSessionEmit, VarkaSharedSessions}

/**
 * The floating baseline's sections, run at a small scale on both sessions in every build, so a
 * section that no longer parses or that the two sessions answer differently fails a pull request
 * rather than the runner dispatch that times it (VARKA-377 5). It also makes the benchmark's own
 * fuse check, that each section's plan on the Varka session has the section's fusion class and
 * that a `WHOLE` section runs every batch as a kernel, so a row that changes how a section fuses
 * sets the section's new class in the same pull request.
 */
class VarkaFloatingBaselineQueriesSuite extends QueryTest with VarkaSharedSessions {

  /** Runs `body` with the benchmark's table, at `rows` rows, cached on both sessions. */
  private def withTable(rows: Int)(body: => Unit): Unit = {
    for (session <- Seq(spark, varkaSpark)) {
      session.sql(VarkaFloatingBaselineBenchmark.tableSql(rows))
        .createOrReplaceTempView("varka_floating")
      session.catalog.cacheTable("varka_floating")
    }
    try body finally {
      Seq(spark, varkaSpark).foreach(_.catalog.uncacheTable("varka_floating"))
    }
  }

  test("every section of the floating baseline runs, and both sessions answer it alike") {
    withTable(2000) {
      // The remainder sections' divisors are never zero, so no section raises under ANSI.
      val zeros = spark.sql(
        "select count_if(w = 0 or wf = 0), count_if(wn is null), count_if(wfn is null) " +
          "from varka_floating").head()
      assert(zeros.getLong(0) === 0 && zeros.getLong(1) === 200 && zeros.getLong(2) === 200)
      val sections = VarkaFloatingBaselineBenchmark.sections(false, false, false).asScala
      assert(sections.size === 30)
      for (s <- sections) {
        withClue(s.title) {
          checkAnswer(varkaSpark.sql(s.query), spark.sql(s.query))
        }
      }
    }
  }

  test("each section of the floating baseline fuses as its class lists it", PinsDefaults) {
    // The benchmark's own fuse check, made here too, so a change to how a section fuses fails a
    // pull request rather than the runner dispatch that times it. The benchmark plans under the
    // emitter's default options, so the classes pin the defaults, and an option matrix
    // configuration, under which a section may fuse differently, cancels the test; so does the
    // run that lifts the benchmark's check. The benchmark lists its classes at the two-lane
    // refusal the host resolves (VARKA-503), which the shared sessions leave off, so both lists
    // are checked here by setting the refusal each way.
    assume(VarkaSqlBenchmarkBase.fuseCheck(),
      s"-D${VarkaSqlBenchmarkBase.FUSE_CHECK_PROPERTY}=false times the sections fused")
    withTable(100) {
      forEachTwoLaneRefusal { declines =>
        // Whether D2L fuses is the session's, as the benchmark derives it: at two long lanes the
        // default takes the scalar lanes, which the unknown level admits (VARKA-796).
        val emit = VarkaSessionEmit.of(varkaSpark.sessionState.conf)
        val sections = VarkaFloatingBaselineBenchmark.sections(declines,
          VarkaFloatingCastBaselineBenchmark.fusesToBigint(emit),
          varkaSpark.sessionState.conf.ansiEnabled).asScala
        for (s <- sections) {
          withClue(s"${s.title}, refusal $declines") {
            VarkaSqlBenchmarkBase.requireSection(varkaSpark, s.title, s.query, s.fusion)
          }
        }
      }
    }
  }
}
