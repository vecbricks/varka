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

import java.time.LocalDate;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;

/**
 * The count benchmark (VARKA-650): the Monte Carlo estimate of pi over a stored pair of uniform
 * {@code DOUBLE} columns, and the two {@code COUNT(*)} rungs of {@link VarkaFilterBenchmark}
 * repeated over the same date table, against the same Janino session.
 *
 * <p>A point drawn uniformly in the unit square falls inside the quarter circle
 * {@code x * x + y * y < 1} with probability pi / 4, so four times the share of the rows that pass
 * the filter estimates pi. The query is one fused filter under a {@code count(*)}, the shape row
 * 651 fuses the count into; this benchmark measures it before that change. The pi table is two
 * columns of uniform values in [0, 1), hashed from the row id, because an inline {@code rand()}
 * is nondeterministic and the compiler declines it. It has ten times the rows of the date table,
 * since its kernel does so little per row that at two million rows the job's fixed cost would be
 * most of the time.
 *
 * <p>The three sections are:
 * <ul>
 *   <li>{@code pi: 4 * count(*) / n where x * x + y * y < 1}: the estimate over the pi table;
 *   <li>{@code COUNT(*) over the filter, 15% selected}: {@code countQuery(219)} over the date
 *       table, one rung {@link VarkaFilterBenchmark} times;
 *   <li>{@code COUNT(*) over the filter, 85% selected}: {@code countQuery(1241)}, the other.
 * </ul>
 *
 * <p>Both arms answer each query before either is timed, and the pi table's estimate is checked
 * against {@link Math#PI} within 0.01. A section whose plan holds a Varka node is checked to run
 * as a kernel and is named {@code varka (SIMD)}; one whose filter the compiler leaves to Spark,
 * as it leaves every 64-bit-lane condition at two lanes, is named {@code varka (filter left to
 * Spark)} instead, so the file says which arm timed what.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaCountBenchmark -f jdk=25 \
 *     -f expected-cpu="AMD EPYC 7763"
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaCountBenchmark extends VarkaSqlBenchmarkBase {

  private static final int UNIT_ROWS = 20_000_000;
  private static final int DATE_ROWS = 2_000_000;

  private static final String PI_QUERY = "SELECT 4 * count(*) / " + UNIT_ROWS
      + " AS pi FROM varka_unit WHERE x * x + y * y < 1";

  /** Two DOUBLE columns of uniform values in [0, 1), hashes of the row id; no nulls. */
  private static void cacheUnit(SparkSession session) {
    session.sql("""
        select (hash(id, 1) + 2147483648.0D) / 4294967296.0D as x,
               (hash(id, 2) + 2147483648.0D) / 4294967296.0D as y
        from range(0, %d)""".formatted(UNIT_ROWS))
        .createOrReplaceTempView("varka_unit");
    VarkaArrowSessions.cache(session, "varka_unit");
  }

  private static void cacheDates(SparkSession session) {
    session.sql("""
        select case when id %% 31 = 0 then null
               else date_add(date'2020-01-01', cast(id as int) %% 1460) end as d,
               cast(id as int) as i
        from range(0, %d)""".formatted(DATE_ROWS))
        .createOrReplaceTempView("varka_dates");
    session.catalog().cacheTable("varka_dates");
    session.sql("select count(*) from varka_dates").collect();
  }

  private static String cutoff(int days) {
    return "date'" + LocalDate.of(2020, 1, 1).plusDays(days) + "'";
  }

  private static String predicate(int days) {
    return days == 0 ? "d > date'2020-01-05' AND d < date'2020-01-06'" : "d < " + cutoff(days);
  }

  private static String countQuery(int days) {
    return "SELECT COUNT(*) AS c FROM varka_dates WHERE " + predicate(days);
  }

  private static long run(SparkSession session, String query) {
    return session.sql(query).queryExecution().toRdd().count();
  }

  private void runSection(
      SparkSession baseline, SparkSession varka, String name, String query, int rows) {
    // Both engines must give one answer before either is timed.
    require(baseline.sql(query).collectAsList().equals(varka.sql(query).collectAsList()),
        "section '" + name + "': Varka's answer differs from the row engine's");
    // A filter over 64-bit lanes is left to Spark at two lanes (the two-lane refusal), and
    // then no kernel runs: the arm says so instead of carrying the kernel's name.
    boolean fused = holdsVarkaNode(varka.sql(query).queryExecution().executedPlan());
    if (fused) {
      requireKernel(varka, name, query);
    }
    section(name, () -> {
      VarkaBenchmark benchmark = benchmark(
          name + " over " + rows + " Arrow-cached rows", rows).timed().build();
      benchmark.addCase("baseline (Janino)", i -> run(baseline, query));
      benchmark.addCase(fused ? "varka (SIMD)" : "varka (filter left to Spark)",
          i -> run(varka, query));
      runCases(benchmark);
    });
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "VarkaCount-baseline", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "VarkaCount-varka", true, false, "local[1]");
    clearSessions();
    require(baseline != varka, "the two sessions must be distinct or there is no baseline");
    try {
      cacheUnit(baseline);
      cacheUnit(varka);
      cacheDates(baseline);
      cacheDates(varka);
      // The date sections are INT-lane kernels, so they fuse at every width; a host that leaves
      // one to Spark would make the class time the row path under a kernel's section title.
      require(holdsVarkaNode(varka.sql(countQuery(219)).queryExecution().executedPlan()),
          "the 15% section must fuse on every host: " + countQuery(219));

      double pi = ((Number) varka.sql(PI_QUERY).collectAsList().get(0).get(0)).doubleValue();
      require(Math.abs(pi - Math.PI) < 0.01, "the pi table estimates " + pi);

      runSection(baseline, varka, "pi: 4 * count(*) / n where x * x + y * y < 1", PI_QUERY,
          UNIT_ROWS);
      runSection(baseline, varka, "COUNT(*) over the filter, 15% selected", countQuery(219),
          DATE_ROWS);
      runSection(baseline, varka, "COUNT(*) over the filter, 85% selected", countQuery(1241),
          DATE_ROWS);
    } finally {
      baseline.stop();
      varka.stop();
    }
  }
}
