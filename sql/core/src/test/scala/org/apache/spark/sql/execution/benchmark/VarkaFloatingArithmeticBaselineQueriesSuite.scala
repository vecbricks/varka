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

/**
 * The floating arithmetic baseline's sections, run at a small scale on both sessions in every
 * build, so a section that no longer parses, raises or that the two sessions answer differently
 * fails a pull request rather than the runner dispatch that times it (VARKA-342 5). Each section
 * runs under its own SQL settings, its mode where it has one. It also makes the benchmark's own
 * fuse check, that each section's plan on the Varka session has the section's fusion class under
 * the section's settings and that a `WHOLE` section runs every batch as a kernel, so a row that
 * changes how a section fuses sets the section's new class in the same pull request.
 *
 * The fixture is the benchmark's table over a few hundred chosen ids rather than its first rows,
 * whose `x` and `y` are all negative and thousands from zero: the ids reach every sign pairing of
 * `x` and `y`, the smallest `|x|` and `|y|` on each side of zero, and the extremes the benchmark's
 * javadoc states, which the suite checks against the fixture before it runs the sections. A
 * section over the columns with no null must answer no null, so a value that left its type into a
 * null fails here rather than going into the timed run as a cheap null.
 */
class VarkaFloatingArithmeticBaselineQueriesSuite extends QueryTest with VarkaSharedSessions {

  /**
   * The fixture's ids: the first 200, for the null pattern and the negative corner, and the ids
   * where `x` is smallest, largest and nearest zero on each side (0, 100002, 49001, 49002), where
   * `y` is the same (0, 71442, 49937, 78514), one where `x < 0 < y` (10000), and where `ym` and
   * `dt` are largest (923, 15247).
   */
  private val ids = "(select id from range(0, 200) union all select id from values " +
    Seq(100002, 49001, 49002, 71442, 49937, 78514, 10000, 923, 15247).map(i => s"(${i}L)")
      .mkString(", ") + " as v(id))"

  /** Runs `body` with the section's SQL settings on both sessions; a section has at most one. */
  private def withSettings(s: VarkaFloatingArithmeticBaselineBenchmark.Section)(
      body: => Unit): Unit = {
    val settings = s.conf.asScala.toSeq
    assert(settings.size <= 1)
    settings.headOption match {
      case Some((key, value)) => withBothConf(key, value)(body)
      case None => body
    }
  }

  /** Runs `body` with the benchmark's table over the fixture's ids, cached on both sessions. */
  private def withTable(body: => Unit): Unit = {
    val view = VarkaFloatingArithmeticBaselineBenchmark.VIEW
    val sessions = Seq(spark, varkaSpark)
    try {
      for (session <- sessions) {
        session.sql(VarkaFloatingArithmeticBaselineBenchmark.tableSql(ids))
          .createOrReplaceTempView(view)
        session.catalog.cacheTable(view)
      }
      body
    } finally {
      for (session <- sessions if session.catalog.tableExists(view)) {
        session.catalog.uncacheTable(view)
        session.catalog.dropTempView(view)
      }
    }
  }

  test("every section of the floating arithmetic baseline runs, and both sessions answer alike") {
    val view = VarkaFloatingArithmeticBaselineBenchmark.VIEW
    withTable {
      val r = spark.sql(
        s"""select min(x), max(x), min(abs(x)), min(y), max(y), min(abs(y)),
           |       count(distinct signum(x), signum(y)),
           |       max(ym) = interval '1199' month, max(dt) = interval '86399' second
           |from $view""".stripMargin).head()
      assert(r.getDouble(0) === -7000.25)
      assert(r.getDouble(1) === 7285.75)
      assert(math.abs(r.getDouble(2) - 1.0 / 28) < 1e-9)
      assert(r.getDouble(3) === -4500.25)
      assert(math.abs(r.getDouble(4) - 4592.295) < 1e-3)
      assert(math.abs(r.getDouble(5) - 1.0 / 44) < 1e-9)
      assert(r.getLong(6) === 4)
      assert(r.getBoolean(7) && r.getBoolean(8))

      val sections = VarkaFloatingArithmeticBaselineBenchmark.sections(false, false, false).asScala
      assert(sections.size === 22)
      for (s <- sections) {
        withClue(s.title) {
          withSettings(s) {
            val answer = spark.sql(s.query)
            checkAnswer(varkaSpark.sql(s.query), answer)
            if (s.title.endsWith("no nulls")) {
              assert(answer.where("a IS NULL").count() === 0)
            }
          }
        }
      }
    }
  }

  test("each section of the floating arithmetic baseline fuses as its class lists it",
      PinsDefaults) {
    // The benchmark's own fuse check, made here too, so a change to how a section fuses fails a
    // pull request rather than the runner dispatch that times it. Each section is planned under
    // its own settings, as the benchmark plans it. The benchmark plans under the emitter's
    // default options, so the classes pin the defaults, and an option matrix configuration,
    // under which a section may fuse differently, cancels the test; so does the run that lifts
    // the benchmark's check.
    // The benchmark lists its classes at the two-lane refusal the host resolves (VARKA-503):
    // signum and ym * x are NONE with it on, as the 128-bit companion runs (VARKA-798),
    // and WHOLE with it off, as the shared sessions leave it, so both lists are checked here.
    assume(VarkaSqlBenchmarkBase.fuseCheck(),
      s"-D${VarkaSqlBenchmarkBase.FUSE_CHECK_PROPERTY}=false times the sections fused")
    withTable {
      val view = VarkaFloatingArithmeticBaselineBenchmark.VIEW
      forEachTwoLaneRefusal { declines =>
        // A probe that the check sees a Varka node at all: a comparison of the two DOUBLE
        // columns fuses with the refusal off. A filter driven at the DOUBLE lane is what the
        // refusal declines, so the same filter with it on proves the setting took effect.
        assert(VarkaSqlBenchmarkBase.fusedPlan(varkaSpark, s"SELECT x FROM $view WHERE x < y")
          .isPresent === !declines)
        // The shared sessions pin the unnamed emit level, -1, which declines the D2L and the
        // L2D of dt / x, so with the refusal on its sections are NONE here; the benchmark reads
        // the class from its host's session, and so does this, after stating the fact.
        val fusesQuotient = VarkaFloatingArithmeticBaselineBenchmark.fusesQuotient(varkaSpark)
        val fusesProduct = VarkaFloatingArithmeticBaselineBenchmark.fusesProduct(varkaSpark)
        if (declines) {
          assert(!fusesQuotient)
          assert(!fusesProduct)
        }
        for (s <- VarkaFloatingArithmeticBaselineBenchmark
            .sections(declines, fusesQuotient, fusesProduct).asScala) {
          withClue(s"${s.title}, refusal $declines") {
            withSettings(s) {
              VarkaSqlBenchmarkBase.requireSection(varkaSpark, s.title, s.query, s.fusion)
            }
          }
        }
      }
    }
  }
}
