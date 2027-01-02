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

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.SparkPlan;
import org.apache.spark.sql.execution.VarkaFilterExec;
import org.apache.spark.sql.internal.SQLConf;

/**
 * Whether a Varka filter keeps the columnar path when it narrows its output (VARKA-145).
 *
 * <p>{@code VarkaFilterColumnarToRowExec} carries {@code narrowing}: the projection above it,
 * absorbed, and {@code Some} exactly when the node's output differs from the columns it was
 * given. VARKA-144's crossed experiment found queries differing only in that clause running eight
 * times apart under a {@code noop} sink, and this file was written to price the narrowing. It
 * prices something else, which is why it is committed: with the row read-back forced, narrowing
 * costs nothing - {@code toRdd} puts the narrowed and un-narrowed shapes within 1% of each other -
 * and VARKA-78's {@code VarkaNarrowingBenchmark} had already measured that shape at three
 * selectivities and both widths, finding the narrowed form slightly <i>faster</i> than the
 * two-column control.
 *
 * <p>What the gap actually is: under a columnar sink the un-narrowed shapes stay columnar end to
 * end while the narrowed one does not, so it pays a read-back the others avoid - VARKA-19's
 * floor, arriving through a plan difference rather than through the lane or the column count.
 * The {@code toRdd} arms are the control that says so, and they are the reason this file exists
 * beside VARKA-78's rather than repeating it.
 *
 * <p>The cases vary one thing at a time over one cached table:
 *
 * <pre>
 *   A  one column, filtered and output       - no narrowing
 *   B  two columns, the other one output     - narrowing
 *   C  two columns, both output              - no narrowing, two columns out
 *   D  two columns, both in the predicate    - narrowing
 *   E  one column, no output at all          - an aggregate above the filter, a third path
 *   F  A at about one per cent selectivity
 *   G  B at about one per cent selectivity
 *   and A, B, C again through toRdd, which forces the row path for all three
 * </pre>
 *
 * <p>The sections after that one price what a compacting filter copies, each query beside Spark's
 * row path. Their table has no nulls, and its key {@code k} is at random below 100, so that
 * {@code k >= 99}, {@code k >= 10} and {@code k >= 0} keep one row in a hundred, nine in ten and
 * all. Where a filter keeps every row of a batch it forwards the columns and copies nothing, so
 * under the columnar sink a query's time at a share less its time where all are kept is what its
 * copies cost:
 *
 * <ul>
 *   <li><b>{@code k} dropped</b> and <b>{@code k} read</b>: {@code i2} and {@code i3} without the
 *       key the predicate reads, and with it. The filter copies two INT columns in the first and
 *       three in the second, so the second's time beyond the first's is what one of them costs,
 *       and two equal times say that a column no one reads is copied too.</li>
 *   <li><b>{@code k} dropped, computed, to rows</b>: the whole of a query that one copy less
 *       is a part of. Its kernel and its rows also follow the share, so no copy's cost is read from
 *       it.</li>
 *   <li><b>{@code i2} beside a column</b> of another type. What its copies cost beyond those of
 *       the section with the BIGINT is the price of a copy that takes one value at a time, or
 *       for the BOOLEAN of packing its bitmap 64 rows at a time, where the BIGINT's takes a vector
 *       of values if the host can.</li>
 * </ul>
 *
 * <p>To run this benchmark:
 * <pre>
 *   dev/varka_bench_regen.sh sql VarkaFilterNarrowingBenchmark
 * </pre>
 */
public class VarkaFilterNarrowingBenchmark extends VarkaSqlBenchmarkBase {

  private static final int NUM_ROWS = 20_000_000;

  /** The rows of the table whose filters are timed beside the row path. */
  private static final int COPY_ROWS = 5_000_000;

  /** A share of the rows a filter keeps: its name and the least key kept. */
  private record Kept(String name, int from) {}

  private static final List<Kept> SHARES = List.of(
      new Kept("1% kept", 99), new Kept("90% kept", 10), new Kept("all kept, no copy", 0));

  /** A case of the table: its name and its query. */
  private record Case(String name, String query) {}

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    // Made first: the first session's settings reach the context that both share.
    SparkSession rowPath = VarkaArrowSessions.createSession(
        "varka-filter-narrowing-off", false, false, "local[1]");
    clearSessions();
    // Steady state, checked to have run on the kernel before timing: the warm-up is off, so a
    // new shape's first query does not wait on the row path for its kernel to compile.
    SparkSession varka = VarkaArrowSessions.createSession(
        "varka-filter-narrowing", true, false, "local[1]");
    clearSessions();
    try {
      varka.sql("""
          select cast(id %% 100000 as int) as i,
                 cast((id * 7) %% 100000 as int) as i2
          from range(0, %d)""".formatted(NUM_ROWS))
          .createOrReplaceTempView("varka_narrowing");
      varka.catalog().cacheTable("varka_narrowing");
      varka.sql("select count(*) from varka_narrowing").collect();

      List<Case> cases = List.of(
          new Case("A one column, filtered and output (no narrowing)",
              "SELECT i FROM varka_narrowing WHERE i > 50000"),
          new Case("B two columns, the other output (narrowing)",
              "SELECT i2 FROM varka_narrowing WHERE i > 50000"),
          new Case("C two columns, both output (no narrowing)",
              "SELECT i, i2 FROM varka_narrowing WHERE i > 50000"),
          new Case("D two columns, both in the predicate (narrowing)",
              "SELECT i FROM varka_narrowing WHERE i > 50000 AND i2 >= 0"),
          new Case("E one column, no output (count)",
              "SELECT count(*) FROM varka_narrowing WHERE i > 50000"),
          new Case("F A at about 1% selectivity",
              "SELECT i FROM varka_narrowing WHERE i > 99000"),
          new Case("G B at about 1% selectivity",
              "SELECT i2 FROM varka_narrowing WHERE i > 99000"));

      // The control that decides what the gap above is: `toRdd` forces the row read-back for
      // every shape, so a difference that survives it is the narrowing's and one that does not
      // is the columnar path's.
      List<Case> rowCases = List.of(
          new Case("A through toRdd (row path forced)",
              "SELECT i FROM varka_narrowing WHERE i > 50000"),
          new Case("B through toRdd (row path forced)",
              "SELECT i2 FROM varka_narrowing WHERE i > 50000"),
          new Case("C through toRdd (row path forced)",
              "SELECT i, i2 FROM varka_narrowing WHERE i > 50000"));

      for (Case c : cases) {
        if (!holdsVarkaNode(varka.sql(c.query()).queryExecution().executedPlan())) {
          throw new IllegalStateException(c.name() + " did not fuse: " + c.query());
        }
      }

      section("a filter that narrows its output", () -> {
        VarkaBenchmark benchmark = benchmark(
            "over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS).timed().build();
        for (Case c : cases) {
          benchmark.addCase(c.name(), i -> noop(varka.sql(c.query())));
        }
        for (Case c : rowCases) {
          benchmark.addCase(c.name(), i -> varka.sql(c.query()).queryExecution().toRdd().count());
        }
        runCases(benchmark);
      });

      varka.catalog().clearCache();
      for (SparkSession session : List.of(rowPath, varka)) {
        cacheCopied(session);
      }
      runCopies(rowPath, varka, "filter over INT, k dropped", "i2, i3", false);
      runCopies(rowPath, varka, "filter over INT, k read", "k, i2, i3", false);
      runCopies(rowPath, varka, "filter over INT, k dropped, computed, to rows",
          "i2 + i3 AS v", true);
      runCopies(rowPath, varka, "filter, INT beside BIGINT", "i2, l", false);
      runCopies(rowPath, varka, "filter, INT beside DECIMAL(18,2)", "i2, c", false);
      runCopies(rowPath, varka, "filter, INT beside BOOLEAN", "i2, b", false);
      runCopies(rowPath, varka, "filter, INT beside SMALLINT", "i2, s", false);
    } finally {
      rowPath.stop();
      varka.stop();
    }
  }

  /** Caches the table of the copies; no batch of it is pruned, so each filter reads them all. */
  private static void cacheCopied(SparkSession session) {
    session.conf().set(SQLConf.IN_MEMORY_PARTITION_PRUNING().key(), "false");
    session.sql("""
        select cast(pmod(xxhash64(id), 100) as int) as k,
               cast(id %% 100000 as int) as i2,
               cast((id * 7) %% 100000 as int) as i3,
               id * 3 as l,
               cast(id %% 1000000 as decimal(18, 2)) as c,
               id %% 3 = 0 as b,
               cast(id %% 30000 as smallint) as s
        from range(0, %d)""".formatted(COPY_ROWS))
        .createOrReplaceTempView("varka_filter_copies");
    VarkaArrowSessions.cache(session, "varka_filter_copies");
  }

  /** One section: a table a share, each with the filter on the row path and on Varka. */
  private void runCopies(SparkSession rowPath, SparkSession varka, String title, String columns,
      boolean toRows) {
    section(title, () -> {
      for (Kept kept : SHARES) {
        String name = title + ", " + kept.name();
        String query =
            "SELECT " + columns + " FROM varka_filter_copies WHERE k >= " + kept.from();
        requireCompacted(varka, name, query, toRows);
        VarkaBenchmark benchmark = benchmark(
            name + " over " + COPY_ROWS + " Arrow-cached rows", COPY_ROWS).timed().build();
        benchmark.addCase("row path", i -> run(rowPath, query, toRows));
        benchmark.addCase("varka", i -> run(varka, query, toRows));
        runCases(benchmark);
      }
    });
  }

  /**
   * Fails unless the plan that is timed holds the compacting filter and kernels served all its
   * batches. {@link #requireKernel} plans rows, for which a filter alone does not compact.
   */
  private static void requireCompacted(SparkSession varka, String name, String query,
      boolean toRows) {
    SparkPlan plan;
    if (toRows) {
      var execution = varka.sql(query).queryExecution();
      execution.toRdd().count();
      plan = execution.executedPlan();
    } else {
      plan = VarkaColdPathBenchmark.noopPlan(varka, query);
    }
    require(operators(plan).stream().anyMatch(VarkaFilterExec.class::isInstance)
        && kernelRun(plan).ranAsKernel(),
        name + " has no compacting filter that its kernel served: " + plan.treeString());
  }

  private static void run(SparkSession session, String query, boolean toRows) {
    if (toRows) {
      session.sql(query).queryExecution().toRdd().count();
    } else {
      noop(session.sql(query));
    }
  }
}
