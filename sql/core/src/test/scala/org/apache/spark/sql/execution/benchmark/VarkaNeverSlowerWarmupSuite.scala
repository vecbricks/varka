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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.{VarkaKernelWarmup, VarkaShapeCache}
import org.apache.spark.sql.execution.VarkaSharedSessions
import org.apache.spark.sql.execution.benchmark.VarkaNeverSlowerBenchmark.{Consumer, Row, Status, Values}
import org.apache.spark.sql.internal.SQLConf

/**
 * How the never-slower benchmark waits for a kernel's warm-up before it times a row (VARKA-680).
 * The tests run real warm-ups, which a loaded machine or a held JIT tier moves, so this suite is
 * among those that the scripts under `dev/` run apart, and the benchmark's other tests are in
 * `VarkaNeverSlowerQueriesSuite`.
 */
class VarkaNeverSlowerWarmupSuite extends QueryTest with VarkaSharedSessions {

  /** On a loaded runner a compile can wait in C2's queue for longer than production's minute. */
  private val deadlineProperty = "varka.warmup.deadlineSeconds"
  private val waitMillis = 200000L

  override protected def beforeAll(): Unit = {
    super.beforeAll()
    VarkaNeverSlowerBenchmark.configure(varkaSpark)
    for (values <- Seq(Values.WIDE, Values.NARROW)) {
      varkaSpark.sql(VarkaNeverSlowerBenchmark.tableSql(500, values))
        .createOrReplaceTempView(values.view())
      varkaSpark.catalog.cacheTable(values.view())
    }
  }

  /** Runs `body` with the kernel warm-up on and no kernel compiled before it. */
  private def withColdKernels(body: => Unit): Unit = {
    assume(VarkaKernelWarmup.canWarm(), "this JVM cannot warm a kernel")
    val previous = sys.props.get(deadlineProperty)
    varkaSpark.conf.set(SQLConf.VARKA_WARMUP_ENABLED.key, "true")
    sys.props(deadlineProperty) = "150"
    VarkaShapeCache.invalidateAll()
    try body finally {
      VarkaKernelWarmup.awaitIdle(waitMillis)
      previous match {
        case Some(value) => sys.props(deadlineProperty) = value
        case None => sys.props.remove(deadlineProperty)
      }
      varkaSpark.conf.set(SQLConf.VARKA_WARMUP_ENABLED.key, "false")
    }
  }

  private def query(sql: String, values: Values): String =
    new Row(sql, "projection", "F", Consumer.COUNT).query(values.view())

  private def lastOutcome(): Option[VarkaKernelWarmup.Outcome] =
    VarkaKernelWarmup.recentOutcomes().asScala.lastOption

  test("a row's status is read once its kernel is compiled") {
    val sum = query("i + 11 + i", Values.WIDE)
    withColdKernels {
      // The first run is the row path's, which the gate would read as a kernel that hands back.
      assert(VarkaNeverSlowerBenchmark.plan(varkaSpark, sum).status() === Status.FALLBACK)
      VarkaShapeCache.invalidateAll()
      assert(VarkaKernelWarmup.awaitIdle(waitMillis))
      val served = VarkaNeverSlowerBenchmark.planWarmed(varkaSpark, sum, waitMillis)
      assert(served.status() === Status.KERNEL, served)
      assert(served.kernelBatches() > 0 && served.otherBatches() === 0)
      assert(served.rdd().isPresent)
    }
  }

  test("a row whose warm-up has not ended is cold, and the next one of its shape warms again") {
    val difference = query("i - 11 - i", Values.WIDE)
    withColdKernels {
      val before = lastOutcome()
      // No wait at all: a compile takes longer than the end of a query over 500 rows.
      val cold = VarkaNeverSlowerBenchmark.planWarmed(varkaSpark, difference, 0)
      assert(cold.status() === Status.COLD)
      assert(!cold.rdd().isPresent, "uncompiled code is not to be timed")
      assert(cold.error().contains("has not ended"))
      val abandoned = lastOutcome()
      assert(abandoned.isDefined && abandoned !== before, "its outcome is not the next row's")
      VarkaNeverSlowerBenchmark.planWarmed(varkaSpark, difference, waitMillis)
      assert(lastOutcome() !== abandoned, "the kernel was not warmed again")
    }
  }

  test("a row that raises on one table is warmed again on the next") {
    // WIDE's `i` is no month, so the row is left to NARROW, whose kernel is of the same shape.
    withColdKernels {
      val raised = VarkaNeverSlowerBenchmark.planWarmed(
        varkaSpark, query("make_date(2021, i, 1)", Values.WIDE), waitMillis)
      assert(raised.status() === Status.ERROR)
      val before = lastOutcome()
      VarkaNeverSlowerBenchmark.planWarmed(
        varkaSpark, query("make_date(2021, i, 1)", Values.NARROW), waitMillis)
      assert(lastOutcome() !== before, "the kernel was not warmed again")
    }
  }
}
