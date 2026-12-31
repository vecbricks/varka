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

package org.apache.spark.sql.execution.benchmark;

import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.QueryExecution;
import org.apache.spark.sql.execution.SparkPlan;
import org.apache.spark.sql.execution.VarkaColumnarToRowExec;
import org.apache.spark.sql.execution.VarkaFusionReport;
import org.apache.spark.sql.execution.VarkaProjectExec;
import org.apache.spark.sql.util.QueryExecutionListener;

/**
 * The cost of a projection that fuses in part under a columnar consumer, a {@code noop} write
 * (VARKA-613), over the day-time baseline's table at each null density, each query timed on both
 * sessions. Four shapes tell the candidate decline rules apart: (a) the baseline's blend,
 * {@code extract(DAY)} fused beside three products of the same column by an int column,
 * {@code dt * i2} the first, residual entries on the row path since a product by a column has no
 * lowering; (b) the same with the three residual products over the other column {@code dt2};
 * (c) three fused arithmetic entries, {@code -dt}, {@code abs(dt)} and {@code dt * 3}, beside
 * the residual {@code dt * i2} of their column; and (d) the same three
 * beside {@code make_dt_interval(i, i2, i3)}, which reads none of their columns. The control is
 * {@code extract(DAY FROM dt)} alone, which fuses whole. Each query's plan on the Varka session
 * is written to the results file with the Varka node's line per entry, so the output shows each
 * shape is the split it is named for.
 * The plan is the {@code noop} write's, the one the arms time; a declined shape has no Varka node
 * there, and the others list their entries. A diagnosis probe, not a baseline: its output is
 * committed under {@code sql/varka/plans/m8/results/}, and nothing checks its plans' classes.
 */
public class VarkaPartialProjectionProbe extends VarkaSqlBenchmarkBase {

  static final int NUM_ROWS = VarkaDayTimeIntervalBaselineBenchmark.NUM_ROWS;

  /** The shapes over one density's columns, each a title and a query. */
  static List<String[]> shapes(String nulls) {
    String dt = "dt" + nulls;
    String i = "i" + nulls;
    String from = " FROM " + VarkaDayTimeIntervalBaselineBenchmark.VIEW;
    String arithmetic = "-" + dt + " AS a, abs(" + dt + ") AS b, " + dt + " * 3 AS c, ";
    return List.of(
        new String[] {"control, extract(DAY FROM dt) alone" + nulls,
            "SELECT extract(DAY FROM " + dt + ") AS a" + from},
        new String[] {"a. the blend" + nulls,
            "SELECT extract(DAY FROM " + dt + ") AS a, " + products(dt) + from},
        new String[] {"b. other inputs" + nulls,
            "SELECT extract(DAY FROM " + dt + ") AS a, " + products("dt2") + from},
        new String[] {"c. heavy, shared" + nulls,
            "SELECT " + arithmetic + dt + " * i2 AS d" + from},
        new String[] {"d. heavy, other" + nulls,
            "SELECT " + arithmetic + "make_dt_interval(" + i + ", i2, i3) AS d" + from});
  }

  /**
   * Three residual entries over {@code interval}: it is at most 2^31 seconds in the baseline's
   * table and {@code i2} at most 1000, so no product overflows.
   */
  private static String products(String interval) {
    return interval + " * i2 AS b, " + interval + " * (i2 + 1) AS c, " + interval
        + " * (i2 - 1) AS d";
  }

  /** The plan's tree, then each Varka projection node's line per entry. */
  static String describe(SparkPlan plan) {
    var out = new StringBuilder(plan.treeString());
    for (SparkPlan p : operators(plan)) {
      if (p instanceof VarkaColumnarToRowExec node) {
        out.append("  entries: ").append(VarkaFusionReport.lines(node.classification(),
            node.projectList(), node.child().output()).mkString("; ")).append('\n');
      } else if (p instanceof VarkaProjectExec node) {
        out.append("  entries: ").append(VarkaFusionReport.lines(node.classification(),
            node.projectList(), node.child().output()).mkString("; ")).append('\n');
      }
    }
    return out.toString();
  }

  /**
   * Runs {@code q} through the {@code noop} write the arms time, and returns that write's plan,
   * from a listener, as {@code VarkaColdPathBenchmark.noopPlan} does.
   */
  private static SparkPlan noopPlan(SparkSession session, String q) {
    var captured = new AtomicReference<SparkPlan>();
    QueryExecutionListener listener = new QueryExecutionListener() {
      @Override
      public void onSuccess(String funcName, QueryExecution qe, long durationNs) {
        captured.set(qe.executedPlan());
      }

      @Override
      public void onFailure(String funcName, QueryExecution qe, Exception error) {}
    };
    session.listenerManager().register(listener);
    try {
      noop(session.sql(q));
      session.sparkContext().listenerBus().waitUntilEmpty();
    } catch (TimeoutException e) {
      throw new IllegalStateException("the listener bus did not drain after the write: " + q, e);
    } finally {
      session.listenerManager().unregister(listener);
    }
    SparkPlan plan = captured.get();
    if (plan == null) {
      throw new IllegalStateException("no plan for the write: " + q);
    }
    return plan;
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "varka-613-off", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "varka-613-on", true, false, "local[1]");
    clearSessions();
    try {
      for (SparkSession session : List.of(baseline, varka)) {
        session.sql(VarkaDayTimeIntervalBaselineBenchmark.tableSql(NUM_ROWS))
            .createOrReplaceTempView(VarkaDayTimeIntervalBaselineBenchmark.VIEW);
        VarkaArrowSessions.cache(session, VarkaDayTimeIntervalBaselineBenchmark.VIEW);
      }
      for (String nulls : List.of("", "_n")) {
        for (String[] q : shapes(nulls)) {
          note("PLAN " + q[0] + ", the noop write's:");
          for (String line : describe(noopPlan(varka, q[1])).split("\n")) {
            note("  " + line);
          }
          section(q[0], () -> {
            VarkaBenchmark benchmark =
                benchmark(q[0] + " over " + NUM_ROWS + " rows", NUM_ROWS).timed().build();
            benchmark.addCase("spark row path (varka off)", i -> noop(baseline.sql(q[1])));
            benchmark.addCase("varka on", i -> noop(varka.sql(q[1])));
            runCases(benchmark);
          });
        }
      }
    } finally {
      baseline.stop();
      varka.stop();
    }
  }
}
