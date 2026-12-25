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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.storage.RDDInfo;

/**
 * What a query costs before its first row, and what a row costs in a table where that no longer
 * matters (VARKA-812). {@link VarkaThroughputBenchmark} times whole queries over two million rows,
 * from the SQL text to the write, and divides by the rows; a query that Varka runs in a few
 * milliseconds spends most of them outside the kernel.
 *
 * <p>The first four sections run one query over a table of one small batch, and their "Per Row" is
 * nanoseconds a query. The first three stop after the analysis, after the planning and after the
 * job, whose rows are counted, so the difference of two is a step's cost; the fourth writes to
 * {@code noop}, as the throughput does. The others run three projections over two and over
 * twenty million rows, written to {@code noop}: with the fixed cost {@code f} and the cost a row
 * {@code r}, the first reads {@code f / 2M + r} and the second {@code f / 20M + r}.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f pr=<n> -f class=VarkaQueryCostBenchmark -f jdk=25 \
 *     -f expected-cpu="AMD EPYC 7763"
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaQueryCostBenchmark extends VarkaSqlBenchmarkBase {

  private static final int ONE_BATCH = 1_000;
  private static final List<Integer> SIZES = List.of(2_000_000, 20_000_000);

  /** A projection, by the name of its sections. */
  private record Projection(String name, String expression) {
    String over(int rows) {
      return "SELECT " + expression + " FROM " + table(rows);
    }
  }

  private static final List<Projection> PROJECTIONS = List.of(
      new Projection("date_add", "date_add(d, 3)"),
      new Projection("year", "year(d)"),
      new Projection("year * 100 + month", "year(d) * 100 + month(d)"));

  /** Runs of each step on each session before the first section. */
  private static final int WARM_UP_QUERIES = 1_000;

  /** One query on one session, run as far as the section times it. */
  private interface Step {
    void run(SparkSession session, String query);
  }

  private static final Map<String, Step> STEPS = new LinkedHashMap<>();

  static {
    STEPS.put("parse and analyze", (s, q) -> s.sql(q));
    STEPS.put("the same, and plan", (s, q) -> s.sql(q).queryExecution().executedPlan());
    STEPS.put("the same, and run", (s, q) -> s.sql(q).queryExecution().toRdd().count());
    STEPS.put("parse, plan and write to noop", (s, q) -> noop(s.sql(q)));
  }

  private static String table(int rows) {
    return "varka_dates_" + rows;
  }

  /** {@code VarkaThroughputBenchmark}'s dates: four years from 2020, one in 31 null. */
  private static void cacheDates(SparkSession session, int rows) {
    session.sql("""
        select case when id %% 31 = 0 then null
               else date_add(date'2020-01-01', cast(id as int) %% 1460) end as d
        from range(0, %d)""".formatted(rows)).createOrReplaceTempView(table(rows));
    VarkaArrowSessions.cache(session, table(rows));
  }

  /** Times {@code queries} runs of the query an iteration, since one takes a few milliseconds. */
  private void runStep(SparkSession baseline, SparkSession varka, String name, Step step) {
    int queries = 200;
    String query = PROJECTIONS.getFirst().over(ONE_BATCH);
    section(name, () -> {
      VarkaBenchmark benchmark = benchmark(
          name + ", " + ONE_BATCH + " rows, per query", queries).timed().build();
      benchmark.addCase("baseline (Janino)", i -> repeat(queries, baseline, query, step));
      benchmark.addCase("varka (SIMD)", i -> repeat(queries, varka, query, step));
      runCases(benchmark);
    });
  }

  private static void repeat(int queries, SparkSession session, String query, Step step) {
    for (int q = 0; q < queries; q++) {
      step.run(session, query);
    }
  }

  /**
   * Compiles Spark's own code, the parser to the scheduler, on both sessions in turn. The sections
   * warm up for two seconds a case, which is not enough for it: without this, the first case of
   * the first section pays for the compiler, and the baseline reads slower than Varka in a step
   * that is the same code for both.
   */
  private static void warmUp(SparkSession baseline, SparkSession varka) {
    String query = PROJECTIONS.getFirst().over(ONE_BATCH);
    for (int q = 0; q < WARM_UP_QUERIES; q++) {
      for (SparkSession session : List.of(baseline, varka)) {
        STEPS.values().forEach(step -> step.run(session, query));
      }
    }
  }

  /** A table that went to disk, or was not cached, would time the disk or the source. */
  private static void requireInMemory(SparkSession session, int tables) {
    // The storage status is kept by a listener, which hears of the last block later.
    try {
      session.sparkContext().listenerBus().waitUntilEmpty();
    } catch (TimeoutException e) {
      throw new IllegalStateException("the listeners are still behind", e);
    }
    RDDInfo[] cached = session.sparkContext().getRDDStorageInfo();
    // A table with no cached partition is not listed at all.
    require(cached.length == tables, cached.length + " tables are cached, not " + tables);
    for (RDDInfo rdd : cached) {
      require(rdd.diskSize() == 0 && rdd.numCachedPartitions() == rdd.numPartitions(),
          "a cached table is not whole in memory: " + rdd);
    }
  }

  private void runSize(SparkSession baseline, SparkSession varka, Projection p, int rows) {
    String query = p.over(rows);
    requireKernel(varka, p.name(), query);
    String name = p.name() + " over " + rows + " Arrow-cached rows";
    section(name, () -> {
      VarkaBenchmark benchmark = benchmark(name, rows).timed().build();
      benchmark.addCase("baseline (Janino)", i -> noop(baseline.sql(query)));
      benchmark.addCase("varka (SIMD)", i -> noop(varka.sql(query)));
      runCases(benchmark);
    });
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "VarkaQueryCost-baseline", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "VarkaQueryCost-varka", true, false, "local[1]");
    clearSessions();
    require(baseline != varka, "the two sessions must be distinct or there is no baseline");
    try {
      for (SparkSession session : List.of(baseline, varka)) {
        cacheDates(session, ONE_BATCH);
        SIZES.forEach(rows -> cacheDates(session, rows));
      }
      // The two sessions share a context, and each caches its own tables.
      requireInMemory(varka, 2 * (1 + SIZES.size()));
      requireKernel(varka, "one batch", PROJECTIONS.getFirst().over(ONE_BATCH));
      warmUp(baseline, varka);
      STEPS.forEach((name, step) -> runStep(baseline, varka, name, step));
      for (int rows : SIZES) {
        for (Projection p : PROJECTIONS) {
          runSize(baseline, varka, p, rows);
        }
      }
    } finally {
      baseline.stop();
      varka.stop();
    }
  }
}
