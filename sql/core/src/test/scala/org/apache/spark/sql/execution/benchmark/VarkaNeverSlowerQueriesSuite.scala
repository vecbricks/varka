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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaEmitOptions, VarkaEmitterTestSupport, VarkaHostIsa, VarkaKernelWarmup, VarkaMatrix, VarkaShapeCache}
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmth.State
import org.apache.spark.sql.catalyst.parser.CatalystSqlParser
import org.apache.spark.sql.execution.VarkaSharedSessions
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

  test("the casts that only small times fit are timed on the last table") {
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

  /** Runs `body` with the kernel warm-up on, no kernel compiled before it and a long deadline. */
  private def withColdKernels(body: => Unit): Unit = {
    assume(VarkaKernelWarmup.canWarm(), "this JVM cannot warm a kernel")
    assume(VarkaMatrix.base == VarkaEmitOptions.DEFAULTS,
      "some of the matrix's options emit a kernel that no warm-up finishes")
    // On a loaded runner a compile can wait in C2's queue for longer than production's minute.
    val deadline = "varka.warmup.deadlineSeconds"
    val previous = sys.props.get(deadline)
    varkaSpark.conf.set(SQLConf.VARKA_WARMUP_ENABLED.key, "true")
    sys.props(deadline) = "150"
    VarkaShapeCache.invalidateAll()
    try body finally {
      VarkaKernelWarmup.awaitIdle(200000)
      previous.fold(sys.props.remove(deadline))(sys.props.put(deadline, _))
      varkaSpark.conf.set(SQLConf.VARKA_WARMUP_ENABLED.key, "false")
    }
  }

  test("with the warm-up on, a row's status is read once its kernel is compiled") {
    val query = new Row("i + 11 + i", "projection", "F", Consumer.COUNT)
      .query(Values.WIDE.view())
    withColdKernels {
      // The first run is the row path's, which the gate would read as a kernel that hands back.
      assert(VarkaNeverSlowerBenchmark.plan(varkaSpark, query).status() === Status.FALLBACK)
      VarkaShapeCache.invalidateAll()
      assert(VarkaKernelWarmup.awaitIdle(200000))
      val served = VarkaNeverSlowerBenchmark.planWarmed(varkaSpark, query, 200000)
      assert(served.status() === Status.KERNEL, served)
      assert(served.kernelBatches() > 0 && served.otherBatches() === 0)
      assert(served.rdd().isPresent)
    }
  }

  test("a row whose warm-up has not ended is cold, and the next one of its shape warms again") {
    val query = new Row("i - 11 - i", "projection", "F", Consumer.COUNT)
      .query(Values.WIDE.view())
    withColdKernels {
      // No wait at all: a compile takes longer than the end of a query over 500 rows.
      val cold = VarkaNeverSlowerBenchmark.planWarmed(varkaSpark, query, 0)
      assert(cold.status() === Status.COLD)
      assert(!cold.rdd().isPresent, "uncompiled code is not to be timed")
      assert(cold.error().contains("has not ended"))
      assert(VarkaKernelWarmup.awaitIdle(200000))
      val abandoned = VarkaKernelWarmup.recentOutcomes().asScala.last
      val served = VarkaNeverSlowerBenchmark.planWarmed(varkaSpark, query, 200000)
      assert(served.status() === Status.KERNEL, served)
      assert(VarkaKernelWarmup.recentOutcomes().asScala.last !== abandoned, "it warmed again")
    }
  }

  test("a warm-up gave up if it was released at its deadline, and not before") {
    val deadline = VarkaEmitterTestSupport.warmupDeadlineSeconds() * 1000000000L
    def gaveUp(state: State, queued: Long, ran: Long): Boolean =
      VarkaNeverSlowerBenchmark.gaveUp(
        new VarkaKernelWarmup.Outcome("hash", state, 100, 3200L, queued, ran, 9L, 9L))
    assert(gaveUp(State.RELEASED, 0, deadline))
    assert(gaveUp(State.RELEASED, deadline - 5, 5), "the time in the queue counts")
    assert(!gaveUp(State.RELEASED, 5, 1000000), "it had nothing to wait for")
    assert(!gaveUp(State.COMPILED, 0, deadline + 5))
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
