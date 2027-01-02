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

import java.util.Optional

import scala.jdk.CollectionConverters._

import com.fasterxml.jackson.databind.ObjectMapper

import org.apache.spark.sql.{QueryTest, SparkSession}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaEmitterTestSupport, VarkaHostIsa, VarkaKernelWarmup}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmth.State
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrix.PinsDefaults
import org.apache.spark.sql.catalyst.parser.CatalystSqlParser
import org.apache.spark.sql.execution.{VarkaSessionEmit, VarkaSharedSessions}
import org.apache.spark.sql.execution.benchmark.VarkaNeverSlowerBenchmark.{Consumer, Planned, Row, Status, Times, Values}
import org.apache.spark.sql.internal.SQLConf

/**
 * The never-slower benchmark's tables and rows in every build (VARKA-680), so that a coverage
 * column the tables lack, or a row that does not resolve on them, fails the pull request that
 * adds it rather than the nightly that times it. It times nothing.
 */
class VarkaNeverSlowerQueriesSuite extends QueryTest with VarkaSharedSessions {

  private val rows = 500

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    for (session <- Seq(disabledSpark, varkaSpark)) {
      VarkaNeverSlowerBenchmark.configure(session)
      for (values <- Values.values()) {
        session.sql(VarkaNeverSlowerBenchmark.tableSql(rows, values))
          .createOrReplaceTempView(values.view())
        session.catalog.cacheTable(values.view())
      }
    }
  }

  private def plan(session: SparkSession, row: Row, values: Values): Planned =
    VarkaNeverSlowerBenchmark.plan(session, row.query(values.view()))

  test("every table holds every coverage column at its type, with nulls and values") {
    val columns = new ObjectMapper()
      .readTree(VarkaNeverSlowerBenchmark.varkaFile("coverage.json").toFile).get("columns")
    val types = columns.properties().asScala.map(e => e.getKey -> e.getValue.asText()).toSeq
    assert(types.nonEmpty)
    for (values <- Values.values()) {
      val table = varkaSpark.table(values.view())
      for ((name, sqlType) <- types) {
        assert(table.schema(name).dataType === CatalystSqlParser.parseDataType(sqlType),
          s"$name of $values")
      }
      val counts = table.selectExpr(types.map { case (name, _) => s"count($name)" }: _*).head()
      for (((name, _), k) <- types.zipWithIndex) {
        val held = counts.getLong(k)
        assert(held > rows / 2 && held < rows, s"$name of $values holds $held values")
      }
    }
  }

  test("every row to time resolves on every table") {
    val all = VarkaNeverSlowerBenchmark.allRows().asScala
    assert(all.map(_.sql()).distinct.size === all.size)
    assert(all.exists(_.sql() == "(d < d2) AND (l < l2)"))
    val each = VarkaNeverSlowerBenchmark.underEach(all.asJava).asScala
    assert(each.size === 2 * all.size)
    for (row <- each; values <- Values.values()) {
      withClue(s"$row on $values: ") {
        varkaSpark.sql(row.query(values.view())).queryExecution.assertAnalyzed()
      }
    }
  }

  test("what ran is read from the plan and its batches, and a raise is not a failure") {
    val sum = new Row("i + 1", "projection", "Integer arithmetic", Consumer.COUNT)
    val month = new Row("make_date(2021, i, 1)", "projection", "Calendar fields", Consumer.COUNT)
    assert(plan(disabledSpark, sum, Values.WIDE).status() === Status.DECLINED)
    val served = plan(varkaSpark, sum, Values.WIDE)
    assert(served.status() === Status.KERNEL)
    assert(served.kernelBatches() > 0 && served.otherBatches() === 0)
    // WIDE's `i` is no month, so the row is left to NARROW.
    assert(plan(disabledSpark, month, Values.WIDE).status() === Status.ERROR)
    assert(plan(disabledSpark, month, Values.NARROW).status() === Status.DECLINED)
  }

  // Pinned to the defaults, as the gate runs: another emit setting may leave a cast to Spark.
  test("the casts that only small times fit are timed on the last table", PinsDefaults) {
    // These raise on the other two, so without the last table the gate cannot measure them.
    // The other two are casts to a floating type, whose kernel hands back a batch with a value
    // past the year 2041 below AVX-512.
    val raising = Seq("CAST(t AS TINYINT)", "CAST(t AS SMALLINT)", "CAST(ts AS INT)",
      "CAST(ts AS SMALLINT)")
    val small = VarkaNeverSlowerBenchmark.SMALL_TIMES.asScala
    val all = VarkaNeverSlowerBenchmark.underEach(VarkaNeverSlowerBenchmark.allRows()).asScala
    val (casts, others) = all.partition(row => small.contains(row.sql()))
    assert(casts.size === 2 * small.size)
    assert(casts.forall(VarkaNeverSlowerBenchmark.triedAfter(_, Values.NARROW)))
    assert(!others.exists(VarkaNeverSlowerBenchmark.triedAfter(_, Values.NARROW)))
    // At two 64-bit lanes some of them are left to Spark's row path.
    val wide = VarkaHostIsa.host().longBits() >= 256
    // The shared sessions leave the emit level unnamed, at which a cast to a floating type
    // declines on every host. The gate's sessions take the host's, as a user's do.
    val hostLevel = VarkaSessionEmit.USE_AVX_FROM_HOST.toString
    withBothConf(SQLConf.VARKA_EMIT_USE_AVX.key, hostLevel) {
      for (row <- casts) withClue(s"$row: ") {
        if (raising.contains(row.sql())) {
          for (values <- Seq(Values.WIDE, Values.NARROW)) {
            assert(plan(disabledSpark, row, values).status() === Status.ERROR, values)
          }
        }
        assert(plan(disabledSpark, row, Values.TINY).status() === Status.DECLINED)
        val served = plan(varkaSpark, row, Values.TINY)
        assert(served.otherBatches() === 0)
        assert(served.status() === Status.KERNEL || (!wide && served.status() === Status.DECLINED),
          served)
      }
    }
  }

  test("under max a kernel serves the row too, and no plan holds an exchange") {
    val sum = new Row("i + 1", "projection", "Integer arithmetic", Consumer.MAX)
    assert(sum.query("t") === "SELECT max(v) FROM (SELECT i + 1 AS v FROM t)")
    val less = new Row("d < d2", "predicate", "Predicates", Consumer.MAX)
    assert(less.query("t") === "SELECT max(d), max(d2), max(i) FROM t WHERE d < d2")
    for (row <- Seq(sum, less)) {
      // An exchange in the plan would fail the call.
      val served = plan(varkaSpark, row, Values.WIDE)
      assert(served.status() === Status.KERNEL, row)
      assert(served.fusion() === "WHOLE", "the aggregate above counts as no part of the row")
      assert(plan(disabledSpark, row, Values.WIDE).status() === Status.DECLINED, row)
    }
  }

  // Pinned to the defaults, as the gate runs: another emit setting may leave an entry to Spark.
  test("a composition of several columns runs as a kernel under both consumers", PinsDefaults) {
    val columns = VarkaNeverSlowerBenchmark.allRows().asScala.filter(_.form() == "columns")
    val mixed = "d AS v1, date_add(d, 3) AS v2"
    assert(columns.map(_.sql()).contains(mixed))
    val max = new Row(mixed, "columns", "composition", Consumer.MAX)
    assert(max.query("t") === s"SELECT max(v1), max(v2) FROM (SELECT $mixed FROM t)")
    for (row <- VarkaNeverSlowerBenchmark.underEach(columns.asJava).asScala) withClue(s"$row: ") {
      val served = plan(varkaSpark, row, Values.WIDE)
      assert(served.status() === Status.KERNEL)
      assert(served.fusion() === "WHOLE", "no entry is left to rows")
      assert(plan(disabledSpark, row, Values.WIDE).status() === Status.DECLINED)
    }
  }

  test("a kernel is warmed if C2 compiled it or it had nothing to wait for") {
    val deadline = VarkaEmitterTestSupport.warmupDeadlineSeconds() * 1000000000L
    def warmed(state: State, queued: Long, ran: Long, firstProbe: Long,
        settled: Boolean = false): Boolean =
      VarkaNeverSlowerBenchmark.warmed(new VarkaKernelWarmup.Outcome(
        "hash", state, 100, 3200L, queued, ran, firstProbe, 9L, settled))
    assert(warmed(State.COMPILED, 0, deadline + 5, 9L))
    assert(warmed(State.RELEASED, 5, 1000000, 9L), "it had nothing to wait for")
    assert(!warmed(State.RELEASED, 0, deadline, 9L), "it gave up")
    assert(!warmed(State.RELEASED, deadline - 5, 5, 9L), "the time in the queue counts")
    assert(!warmed(State.RELEASED, 5, 1000000, -1L), "its kernel failed")
    assert(warmed(State.RELEASED, deadline, 5, 9L, settled = true), "C2 is done with it")
  }

  test("the run's line says whether the kernel warm-up is on, as it is by default") {
    assert(VarkaNeverSlowerBenchmark.kernelWarmUp(""))
    assert(VarkaNeverSlowerBenchmark.kernelWarmUp("on"))
    assert(!VarkaNeverSlowerBenchmark.kernelWarmUp("off"))
    intercept[IllegalArgumentException](VarkaNeverSlowerBenchmark.kernelWarmUp("no"))
    assert(VarkaNeverSlowerBenchmark.runLine(256, "AMD EPYC ", true) === "run\t256\tAMD EPYC\ton")
    assert(VarkaNeverSlowerBenchmark.runLine(128, "A", false) === "run\t128\tA\toff")
  }

  test("a line holds the fields dev/varka_never_slower.py reads") {
    val row = new Row("i + 1", "projection", "Integer arithmetic", Consumer.MAX)
    val planned = new Planned(Status.KERNEL, "WHOLE", 3, 0, Optional.empty(), "")
    val times = java.util.List.of(new Times(40, 50), new Times(10, 20))
    assert(VarkaNeverSlowerBenchmark.line(row, Values.WIDE, false, planned,
      Optional.of(times)) ===
      "row\ti + 1\tmax\tprojection\tInteger arithmetic\tkernel\tWHOLE\twide\t3\t0" +
      "\t40\t50\t10\t20")
    assert(VarkaNeverSlowerBenchmark.line(row, Values.WIDE, false, planned.allocating(11),
      Optional.of(times)).endsWith("\t40\t50\t10\t20\t11"), "its compiled kernel allocates")
    val raised = new Planned(Status.ERROR, "-", 0, 0, Optional.empty(), "why")
    assert(VarkaNeverSlowerBenchmark.line(row, Values.NARROW, true, raised,
      Optional.empty()) === "row\ti + 1\tmax\tprojection\tInteger arithmetic\terror\t-\t" +
      "narrow-after-fallback\t0\t0\t-\t-\t-\t-")
    val cold = new Planned(Status.COLD, "WHOLE", 0, 0, Optional.empty(), "why")
    assert(VarkaNeverSlowerBenchmark.line(row, Values.WIDE, false, cold, Optional.empty()) ===
      "row\ti + 1\tmax\tprojection\tInteger arithmetic\tcold\tWHOLE\twide\t0\t0\t-\t-\t-\t-")
  }

  test("a slice and a list of names select rows, and refuse what they cannot read") {
    val all = Seq("a", "b", "c", "e").map(new Row(_, "projection", "F", Consumer.COUNT))
      .asJava
    def names(selected: java.util.List[Row]): Seq[String] =
      selected.asScala.map(_.sql()).toSeq
    assert(names(VarkaNeverSlowerBenchmark.slice(all, "")) === Seq("a", "b", "c", "e"))
    assert(names(VarkaNeverSlowerBenchmark.slice(all, "1/3")) === Seq("b"))
    assert(names(VarkaNeverSlowerBenchmark.slice(all, "0/3")) === Seq("a", "e"))
    for (bad <- Seq("3/3", "-1/3", "1")) {
      intercept[IllegalArgumentException](VarkaNeverSlowerBenchmark.slice(all, bad))
    }
    val each = VarkaNeverSlowerBenchmark.underEach(all)
    val found =
      VarkaNeverSlowerBenchmark.named(each, java.util.List.of("max\te", "", "count\tb"))
    assert(found.asScala.map(row => row.sql() -> row.consumer()) ===
      Seq("b" -> Consumer.COUNT, "e" -> Consumer.MAX))
    intercept[IllegalArgumentException] {
      VarkaNeverSlowerBenchmark.named(each, java.util.List.of("max\tgone"))
    }
  }
}
