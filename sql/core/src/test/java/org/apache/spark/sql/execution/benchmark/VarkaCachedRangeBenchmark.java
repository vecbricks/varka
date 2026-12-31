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
import java.util.Map;

import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.varka.VarkaColumnRange;
import org.apache.spark.sql.internal.SQLConf;

/**
 * What a time zone kernel saves when the least and the greatest value of a batch come from the
 * Arrow cache's statistics and not from a pass over the rows (VARKA-687).
 *
 * <p>Each section reads {@code hour(ts)} in {@code America/Los_Angeles} over an Arrow-cached
 * column, on Spark's row path and on the same kernel twice, once with each source of the range
 * ({@code spark.sql.codegen.varka.cachedRange.enabled}). The two columns are a week with no change
 * of offset, whose kernel has no step, so that the pass is the largest share of it, and a year in
 * no order, whose every batch spans the zone's two changes. Each is read with no null and with one
 * row in ten null.
 *
 * <p>Before a section is timed, each kernel arm is run once and must have taken its ranges from the
 * source its name says, and every batch by a kernel.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaCachedRangeBenchmark -f jdk=25
 *   (and again with -f extra-java-options=-XX:MaxVectorSize=16 for the 128-bit companion)
 * </pre>
 */
public class VarkaCachedRangeBenchmark extends VarkaSqlBenchmarkBase {

  private static final int NUM_ROWS = 2_000_000;

  private static final String VIEW = "varka_cached_range_bench";

  private static final String ZONE = "America/Los_Angeles";

  /** 1 June 2024 and 1 January 2024, both at midnight in UTC, in microseconds. */
  private static final long JUNE = 1_717_200_000_000_000L;
  private static final long NEW_YEAR = 1_704_067_200_000_000L;

  private static final int WEEK_SECONDS = 604_800;
  private static final int YEAR_SECONDS = 31_536_000;

  private record Section(String title, String column) {
    String query() {
      return "SELECT hour(" + column + ") AS h FROM " + VIEW;
    }
  }

  private static final List<Section> SECTIONS = List.of(
      new Section("hour(ts), a week, no nulls", "wk"),
      new Section("hour(ts), a year in no order, no nulls", "yr"),
      new Section("hour(ts), a week, one row in ten null", "wk_n"),
      new Section("hour(ts), a year in no order, one row in ten null", "yr_n"));

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    stopLeftoverSessions();
    SparkSession rows = session(false);
    SparkSession varka = session(true);
    try {
      for (Section s : SECTIONS) {
        requireKernel(varka, s.title(), s.query());
        withRange(varka, true, () -> requireSource(varka, s, true));
        withRange(varka, false, () -> requireSource(varka, s, false));
      }
      for (Section s : SECTIONS) {
        section(s.title(), () -> {
          VarkaBenchmark benchmark = benchmark(
              s.title() + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS).timed().build();
          benchmark.addCase("spark row path (varka off)", i -> noop(rows.sql(s.query())));
          benchmark.addCase("varka on, range from the cache's statistics",
              i -> withRange(varka, true, () -> noop(varka.sql(s.query()))));
          benchmark.addCase("varka on, range by a pass",
              i -> withRange(varka, false, () -> noop(varka.sql(s.query()))));
          runCases(benchmark);
        });
      }
    } finally {
      // The two share one context, which this stops.
      varka.stop();
    }
  }

  /** A session of one core with the table cached in it, with the Varka rule or without. */
  private static SparkSession session(boolean varka) {
    SparkSession session = VarkaArrowSessions.createSession(
        "varka-cached-range", varka, false, "local[1]");
    clearSessions();
    session.conf().set(SQLConf.SESSION_LOCAL_TIMEZONE().key(), ZONE);
    String week = instants(JUNE, WEEK_SECONDS);
    String year = instants(NEW_YEAR, YEAR_SECONDS);
    session.sql("""
        SELECT %1$s AS wk, %2$s AS yr,
               IF(id %% 10 = 3, NULL, %1$s) AS wk_n, IF(id %% 10 = 3, NULL, %2$s) AS yr_n
        FROM range(0, %3$d)""".formatted(week, year, NUM_ROWS)).createOrReplaceTempView(VIEW);
    VarkaArrowSessions.cache(session, VIEW);
    return session;
  }

  /** The seconds of a span from {@code start}, in an order that visits all of it in a batch. */
  private static String instants(long start, int seconds) {
    return "timestamp_micros(" + start + " + (id * 7919 % " + seconds + ") * 1000000)";
  }

  private static void withRange(SparkSession varka, boolean statistics, Runnable body) {
    withConf(varka, Map.of(
        SQLConf.VARKA_CACHED_RANGE_ENABLED().key(), Boolean.toString(statistics)), body);
  }

  /** Runs {@code s} once and fails unless all its ranges came from the source the arm names. */
  private static void requireSource(SparkSession varka, Section s, boolean statistics) {
    long carried = VarkaColumnRange.fromStatistics();
    long passes = VarkaColumnRange.passes();
    noop(varka.sql(s.query()));
    carried = VarkaColumnRange.fromStatistics() - carried;
    passes = VarkaColumnRange.passes() - passes;
    if ((statistics ? carried : passes) == 0 || (statistics ? passes : carried) != 0) {
      throw new IllegalStateException(s.title() + ", ranges wanted from "
          + (statistics ? "the statistics" : "a pass") + ": " + carried
          + " came from the statistics and " + passes + " from a pass");
    }
  }
}
