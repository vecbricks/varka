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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

import scala.Option;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.SparkPlan;
import org.apache.spark.sql.execution.VarkaColumnarToRowExec;
import org.apache.spark.sql.execution.VarkaProjectExec;

/**
 * End-to-end throughput benchmark (VARKA-7): rows/sec for {@code date_add} / {@code date_sub} /
 * {@code datediff} over ~2M Arrow-cached date rows with Varka on (SIMD kernels, {@code
 * VarkaColumnarRule} fused into {@link VarkaColumnarToRowExec}) vs the standard Janino row path,
 * plus a mixed projection that is not Varka-eligible (fallback) to show the non-fused path has
 * no regression.
 *
 * <p>The cache serializer is resolved process-wide on first use, so this benchmark manages its
 * own sessions (two Arrow-backed sessions on a shared context: a baseline without the Varka rule
 * and a fused varka session) and never makes the default one. The active and default session
 * are cleared after each {@code getOrCreate}, without which the second call returns the first
 * session with the Varka config applied to it - two names for one session, and a "baseline" that
 * is not one.
 *
 * <p>The {@code runQueries} cases write to {@code noop}, and {@code noop} accepts columnar
 * batches, so their varka sides hand the kernels' own Arrow batches to the sink through {@link
 * VarkaProjectExec} - no columnar-to-row conversion is inside the measurement. That includes the
 * mixed projection, Varka-eligible (VARKA-12; one fused entry, one forwarded, one residual).
 * The {@code runRowQueries} cases force the row path instead ({@code toRdd}), measuring {@link
 * VarkaColumnarToRowExec}'s batch assembly plus the read back to rows - the number behind
 * VARKA-12's escape-hatch decision (assemble-then-read vs merge-at-row, {@code VARKA-12.md}
 * section 2.3).
 *
 * <p>VARKA-14 added the milestone-2 fusion cases (nested chains, the shared subchain that DAG-CSE
 * serves, {@code CASE WHEN} on predictable and pseudo-random data, {@code dayofweek}) and the
 * chain-depth scaling pairs on both consumers, and moved every case to the committed-run
 * methodology of {@code VARKA-14.md} 2.1: five iterations minimum over two-second warmup and
 * measurement windows, replacing the single-run 2x1s settings whose day-to-day swing the debt
 * register recorded. The two {@code CASE WHEN} tables differ only in data: over {@code
 * varka_date_pairs} the condition is constant ({@code d2 - d} is a fixed 366 days), so a per-row
 * branch predicts perfectly and the case prices pure fusion; over {@code varka_date_pairs_rand}
 * the condition flips pseudo-randomly, adding the branch-free win. The gap between the two
 * committed relatives is the misprediction cost.
 *
 * <p>To run this benchmark:
 * <pre>
 *   dev/varka_bench_regen.sh sql VarkaThroughputBenchmark
 * </pre>
 */
public class VarkaThroughputBenchmark extends VarkaSqlBenchmarkBase {

  private static final int NUM_ROWS = 2_000_000; // 2M Arrow-cached date rows

  /** Caches {@code view} from {@code query} and materialises it. */
  private static void cache(SparkSession session, String view, String query) {
    session.sql(query).createOrReplaceTempView(view);
    session.catalog().cacheTable(view);
    // `cacheTable` is lazy, and the first case measured would otherwise pay for building the
    // whole 2M-row Arrow cache.
    session.sql("select count(*) from " + view).collect();
  }

  private static void cacheDates(SparkSession session) {
    cache(session, "varka_dates", """
        select case when id % 31 = 0 then null
               else date_add(date'2020-01-01', cast(id as int) % 1460) end as d,
               cast(id as int) as i
        from range(0, 2000000)""");
  }

  /** VARKA-42's table: the year, month and day of the dates {@code cacheDates} builds. */
  private static void cacheDateParts(SparkSession session) {
    cache(session, "varka_date_parts", """
        select year(d) as y, month(d) as m, day(d) as dd
        from (select date_add(date'2020-01-01', cast(id as int) % 1460) as d
              from range(0, 2000000))""");
  }

  private static void cacheDatePairs(SparkSession session) {
    cache(session, "varka_date_pairs", """
        select date_add(date'2020-01-01', cast(id as int) % 1500) as d,
               date_add(date'2021-01-01', cast(id as int) % 1500) as d2,
               cast(id as int) as i
        from range(0, 2000000)""");
  }

  /**
   * Like {@code varka_date_pairs} but with pseudo-random day offsets, so {@code d < d2} flips
   * irregularly row to row. On {@code varka_date_pairs} that comparison is constant ({@code d2 -
   * d} is a fixed 366 days) and a per-row branch predicts perfectly; this table is the one where
   * branchiness costs, which is what the blend-based {@code CASE WHEN} case needs to show
   * separately.
   */
  private static void cacheRandomDatePairs(SparkSession session) {
    cache(session, "varka_date_pairs_rand", """
        select date_add(date'2020-01-01', pmod(hash(id), 1500)) as d,
               date_add(date'2020-01-01', pmod(hash(id + 7), 1500)) as d2,
               cast(id as int) as i
        from range(0, 2000000)""");
  }

  /**
   * A date column {@code d} and an int month count {@code m} in {@code [-120, 120]} - well inside
   * {@code VarkaChrono.MONTH_ARITH_MIN/MAX_MONTHS} - for VARKA-60's {@code add_months}
   * column-count pair.
   */
  private static void cacheDatesMonthCounts(SparkSession session) {
    cache(session, "varka_date_months", """
        select date_add(date'2020-01-01', cast(id as int) % 1460) as d,
               cast(pmod(id, 241) - 120 as int) as m
        from range(0, 2000000)""");
  }

  /**
   * VARKA-67's fixture: {@code cacheDatesMonthCounts}' generator exactly, plus the same count
   * spelled as a {@code MONTH}-unit interval. Its own table rather than a column added to {@code
   * varka_date_months}, so VARKA-60's committed rows keep the fixture they were measured on - a
   * cached table with one more column is not the same cached table, even for a query that never
   * reads it.
   */
  private static void cacheDatesIntervalCounts(SparkSession session) {
    cache(session, "varka_date_interval_counts", """
        select date_add(date'2020-01-01', cast(id as int) % 1460) as d,
               cast(pmod(id, 241) - 120 as int) as m,
               cast(cast(pmod(id, 241) - 120 as int) as interval month) as ym
        from range(0, 2000000)""");
  }

  /**
   * VARKA-68's fixture: two month counts, each spelled once as an int column and once as a
   * {@code MONTH}-unit interval, so the binary algebra has a genuine second operand. Its own table
   * rather than two columns added to {@code varka_date_interval_counts}, for the reason that table
   * itself records - a cached table with one more column is not the same cached table, so
   * VARKA-67's committed rows keep the fixture they were measured on.
   *
   * <p>The second count is the first generator shifted by 97 within a period of 241, which is
   * prime, so {@code m2} differs from {@code m} on every row and no row is a disguised {@code x +
   * x}. That is asserted here rather than argued, per this project's fixture rule; both counts
   * stay inside {@code [-120, 120]}, so their sum cannot overflow and the pair measures the
   * arithmetic rather than a fallback.
   */
  private static void cacheIntervalPairs(SparkSession session) {
    session.sql("""
        select date_add(date'2020-01-01', cast(id as int) % 1460) as d,
               cast(pmod(id, 241) - 120 as int) as m,
               cast(pmod(id + 97, 241) - 120 as int) as m2,
               cast(cast(pmod(id, 241) - 120 as int) as interval month) as ym,
               cast(cast(pmod(id + 97, 241) - 120 as int) as interval month) as ym2
        from range(0, 2000000)""")
        .createOrReplaceTempView("varka_interval_pairs");
    session.catalog().cacheTable("varka_interval_pairs");
    long same = session.sql("select count(*) from varka_interval_pairs where m = m2")
        .collectAsList().getFirst().getLong(0);
    require(same == 0L,
        "varka_interval_pairs' two counts must differ on every row, got " + same + " equal rows");
  }

  /**
   * {@code spellings} in upper case, then lower case, then capitalised, as the elements of a SQL
   * {@code array(...)}, with how many there are.
   */
  private record Styled(String array, int size) {
    static Styled of(List<String> spellings) {
      var styled = new ArrayList<String>(spellings);
      for (String s : spellings) {
        styled.add(s.toLowerCase(Locale.ROOT));
      }
      for (String s : spellings) {
        styled.add(s.charAt(0) + s.substring(1).toLowerCase(Locale.ROOT));
      }
      return new Styled(styled.stream().map(s -> "'" + s + "'")
          .collect(Collectors.joining(", ", "array(", ")")), styled.size());
    }
  }

  /**
   * {@code varka_dates_weekday} for VARKA-59: dates {@code d} and {@code d2} beside a weekday name
   * {@code s} cycling through the 21 spellings in three case styles, every name valid, so the
   * derived leaf's parse is the whole of the pre-pass and nothing declines.
   */
  private static void cacheDatesWeekday(SparkSession session) {
    Styled names = Styled.of(List.of("SU", "SUN", "SUNDAY", "MO", "MON", "MONDAY", "TU", "TUE",
        "TUESDAY", "WE", "WED", "WEDNESDAY", "TH", "THU", "THURSDAY", "FR", "FRI", "FRIDAY", "SA",
        "SAT", "SATURDAY"));
    cache(session, "varka_dates_weekday", """
        select date_add(date'2020-01-01', cast(id as int) %% 1500) as d,
               date_add(date'2021-01-01', cast(id as int) %% 1500) as d2,
               element_at(%s, cast(id %% %d as int) + 1) as s
        from range(0, 2000000)""".formatted(names.array(), names.size()));
  }

  /**
   * {@code varka_dates_trunc_formats} for VARKA-61: dates {@code d} beside a trunc format {@code
   * fmt} cycling through the eight accepted spellings in three case styles, every format valid,
   * so the derived leaf's parse is the whole of the pre-pass and every row is a live lane.
   */
  private static void cacheDatesTruncFormats(SparkSession session) {
    Styled formats = Styled.of(
        List.of("YEAR", "YYYY", "YY", "MON", "MONTH", "MM", "QUARTER", "WEEK"));
    cache(session, "varka_dates_trunc_formats", """
        select date_add(date'2020-01-01', cast(id as int) %% 1500) as d,
               element_at(%s, cast(id %% %d as int) + 1) as fmt
        from range(0, 2000000)""".formatted(formats.array(), formats.size()));
  }

  /**
   * An alternating {@code date_add}/{@code date_sub} chain of the given depth over column {@code
   * d}, every literal distinct, so neither Catalyst constant-folding nor C2 reassociation can
   * shorten it - each depth really is {@code depth} dependent ops per row.
   */
  private static String chainExpr(int depth) {
    String expr = "d";
    for (int k = 0; k < depth; k++) {
      expr = (k % 2 == 0 ? "date_add(" : "date_sub(") + expr + ", " + (k + 1) + ")";
    }
    return expr;
  }

  /**
   * Every varka-side case must actually run the kernels: a query the compiler declines would
   * run the stock plan, and one the emitter rejects at run time would take the ghost fallback -
   * either way the committed "varka" number would measure nothing. So this executes the query
   * once (row consumer; the kernels are the same on both consumers) and asserts the plan fused
   * <i>and</i> {@code numVarkaBatches} counted, before any timing starts.
   */
  private static void requireFused(SparkSession varka, String name, String query) {
    Dataset<Row> df = varka.sql(query);
    df.queryExecution().toRdd().count();
    SparkPlan plan = df.queryExecution().executedPlan();
    Option<SparkPlan> node = plan.find(
        p -> p instanceof VarkaProjectExec || p instanceof VarkaColumnarToRowExec);
    if (node.isEmpty()) {
      throw new IllegalStateException(
          "case '" + name + "' did not fuse on the varka session:\n" + plan.treeString());
    }
    long batches = node.get().metrics().apply("numVarkaBatches").value();
    require(batches > 0, "case '" + name + "' fused but fell back at run time "
        + "(numVarkaBatches = " + batches + ")");
  }

  private void runQueries(SparkSession baseline, SparkSession varka, String name, String query) {
    requireFused(varka, name, query);
    section(name, () -> {
      // The committed-run methodology of VARKA-14.md 2.1: at least five measured iterations
      // over two-second windows, so a committed number is a distribution, not a single draw.
      VarkaBenchmark benchmark = benchmark(
          name + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS).timed().build();
      benchmark.addCase("baseline (Janino)", i -> noop(baseline.sql(query)));
      benchmark.addCase("varka (SIMD)", i -> noop(varka.sql(query)));
      runCases(benchmark);
    });
  }

  /**
   * Like {@link #runQueries} but consuming rows ({@code toRdd} forces the row-output plan), so the
   * varka side runs {@code VarkaColumnarToRowExec}: kernels, batch assembly, then per-row
   * read-back. The assemble-then-read variant of the VARKA-12 escape hatch is what this prices.
   */
  private void runRowQueries(
      SparkSession baseline, SparkSession varka, String name, String query) {
    requireFused(varka, name, query);
    section(name, () -> {
      VarkaBenchmark benchmark = benchmark(
          name + " over " + NUM_ROWS + " Arrow-cached rows", NUM_ROWS).timed().build();
      benchmark.addCase("baseline (Janino)",
          i -> baseline.sql(query).queryExecution().toRdd().count());
      benchmark.addCase("varka (SIMD)", i -> varka.sql(query).queryExecution().toRdd().count());
      runCases(benchmark);
    });
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    // These benchmarks own their Arrow-backed sessions (see the class javadoc), with the warm-up
    // off on the Varka arm: steady state, checked to have run on the kernel before timing.
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "VarkaThroughputTrace-baseline", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "VarkaThroughputTrace-varka", true, false, "local[1]");
    clearSessions();
    require(baseline != varka, "the two sessions must be distinct or there is no baseline");
    try {
      cacheDates(baseline);
      cacheDates(varka);
      cacheDatePairs(baseline);
      cacheDatePairs(varka);
      cacheDateParts(baseline);
      cacheDateParts(varka);
      cacheRandomDatePairs(baseline);
      cacheRandomDatePairs(varka);
      cacheDatesMonthCounts(baseline);
      cacheDatesMonthCounts(varka);
      cacheDatesIntervalCounts(baseline);
      cacheDatesIntervalCounts(varka);
      cacheIntervalPairs(baseline);
      cacheIntervalPairs(varka);
      cacheDatesWeekday(baseline);
      cacheDatesWeekday(varka);
      cacheDatesTruncFormats(baseline);
      cacheDatesTruncFormats(varka);
      cases(baseline, varka);
    } finally {
      baseline.stop();
      varka.stop();
    }
  }

  private void cases(SparkSession baseline, SparkSession varka) {
    runQueries(baseline, varka, "date_add", "SELECT date_add(d, 3) AS a FROM varka_dates");
    runQueries(baseline, varka, "date_sub", "SELECT date_sub(d, 5) AS a FROM varka_dates");
    // VARKA-56's pair: the same column-offset kernel with and without the evaluator's per-batch
    // bound check. `date_add(d, i)` (VARKA-38) records no bound and is the control;
    // `d + CAST(i AS INTERVAL DAY)` compiles to the same node with a bound on `i`, because
    // Spark's cast throws past 106751991 days, so its varka row pays one vector compare pass
    // over the offset column before the kernel runs. The difference between the two varka rows
    // is the check's price on the cheapest shape that pays it.
    runQueries(baseline, varka, "date_add, column offset (VARKA-56 control)",
        "SELECT date_add(d, i) AS a FROM varka_dates");
    runQueries(baseline, varka, "date + CAST(i AS INTERVAL DAY), bound checked (VARKA-56)",
        "SELECT d + CAST(i AS INTERVAL DAY) AS a FROM varka_dates");
    // VARKA-60's pair, the same A/B shape on add_months' heavier kernel: the month count
    // widened from a compile-time-bounded literal to a column carrying a per-batch runtime
    // guard instead. `add_months(d, 13)` is the literal control, on the same fixture so the
    // two rows differ only in the offset's shape, not the underlying dates.
    runQueries(baseline, varka, "add_months, literal (VARKA-60 control)",
        "SELECT add_months(d, 13) AS a FROM varka_date_months");
    runQueries(baseline, varka, "add_months, column count (VARKA-60)",
        "SELECT add_months(d, m) AS a FROM varka_date_months");
    // VARKA-67's pair, and what it is for: the same count, once as an int column and once as
    // a MONTH-unit interval, on one fixture holding both. The two compile to the identical
    // node over the identical lanes - a year-month interval is a month count in an int32
    // buffer - so the rows should agree, and the measurement is that admitting the type
    // costs nothing rather than that it is fast. A gap between them is a finding about the
    // Arrow read path, not about the lane.
    runQueries(baseline, varka, "add_months, int count (VARKA-67 control)",
        "SELECT add_months(d, m) AS a FROM varka_date_interval_counts");
    runQueries(baseline, varka, "d + interval column (VARKA-67)",
        "SELECT d + ym AS a FROM varka_date_interval_counts");
    // VARKA-68's two pairs, and what they are for. The type exists only above the kernel, in
    // `outputTypes` and `allocateVector`, and not in the IR, so an emitter-level parity row
    // cannot see it at all: an interval arm and its int twin are the same nodes over the same
    // lanes. Only an end-to-end row can, and what it prices is the Arrow write path - whether
    // filling an `IntervalYearVector` costs what filling an `IntVector` costs. A gap between
    // the halves of a pair is therefore a finding about that path, not about the lane.
    //
    // The addition pair is VARKA-63's checked add, whose interval spelling is checked in every
    // ANSI mode because Spark computes it with `addExact` unconditionally. The composite pair
    // is the shape that fuses with no check at all, both operands being calendar fields the
    // compile-time bound proves safe.
    runQueries(baseline, varka, "interval add, int count (VARKA-68 control)",
        "SELECT m + m2 AS a FROM varka_interval_pairs");
    runQueries(baseline, varka, "interval add, interval columns (VARKA-68)",
        "SELECT ym + ym2 AS a FROM varka_interval_pairs");
    runQueries(baseline, varka, "month composite, int form (VARKA-68 control)",
        "SELECT year(d) * 12 + month(d) AS a FROM varka_interval_pairs");
    runQueries(baseline, varka, "make_ym_interval (VARKA-68)",
        "SELECT make_ym_interval(year(d), month(d)) AS a FROM varka_interval_pairs");
    // VARKA-42: a date built from three int columns, under the session's default (ANSI) mode.
    runQueries(baseline, varka, "make_date",
        "SELECT make_date(y, m, dd) AS a FROM varka_date_parts");
    runQueries(baseline, varka, "datediff",
        "SELECT datediff(d2, d) AS diff FROM varka_date_pairs");
    // The milestone-2 fusion cases (VARKA-14.md 2.2). The nested projection is the query
    // the milestone plan opens with - milestone 1's per-op kernels could not fuse it at all.
    runQueries(baseline, varka, "nested projection",
        "SELECT datediff(date_add(d, 1), d2) AS n FROM varka_date_pairs");
    // The interned subtree (`date_add(d, 1)`) is computed once per lane group across both
    // outputs by DAG-CSE; Janino's per-row subexpression elimination redoes it per row.
    runQueries(baseline, varka, "shared subchain (DAG-CSE)",
        "SELECT date_add(d, 1) AS a, datediff(date_add(d, 1), d2) AS b FROM varka_date_pairs");
    // The CASE WHEN pair: same query, two data patterns (see the class doc). The committed
    // headline is the unpredictable one; the predictable run prices pure fusion.
    runQueries(baseline, varka, "case when, predictable data",
        "SELECT CASE WHEN d < d2 THEN date_add(d, 7) ELSE date_sub(d2, 7) END AS c "
            + "FROM varka_date_pairs");
    runQueries(baseline, varka, "case when, unpredictable data",
        "SELECT CASE WHEN d < d2 THEN date_add(d, 7) ELSE date_sub(d2, 7) END AS c "
            + "FROM varka_date_pairs_rand");
    // The one case that replaces an allocating path (Janino's LocalDate round trip) rather
    // than just fusing arithmetic - the kernel-level 36x of VARKA-11.md at query level.
    runQueries(baseline, varka, "dayofweek", "SELECT dayofweek(d) AS dw FROM varka_dates");
    // VARKA-59's three rows: the literal weekday is the control (VARKA-33's kernel, one input);
    // the column weekday pays the derived leaf - the row engine's parse per row, before the
    // kernel - so its varka row is the leaf plus the kernel against Janino's parse plus
    // arithmetic per row; the reuse row pays one leaf for two kernels, which section 2.26
    // predicts is where the mechanism's value lies.
    runQueries(baseline, varka, "next_day, literal weekday (VARKA-59 control)",
        "SELECT next_day(d, 'MON') AS a FROM varka_dates_weekday");
    runQueries(baseline, varka, "next_day, weekday column (VARKA-59)",
        "SELECT next_day(d, s) AS a FROM varka_dates_weekday");
    runQueries(baseline, varka, "next_day, weekday column reused by two outputs (VARKA-59)",
        "SELECT next_day(d, s) AS a, next_day(d2, s) AS b FROM varka_dates_weekday");
    // VARKA-61's two rows: the literal format is the control (VARKA-35's one-input kernel);
    // the format column pays the derived leaf - parseTruncLevel per row - and a kernel that
    // computes all four periods and blends on the level.
    runQueries(baseline, varka, "trunc, literal format (VARKA-61 control)",
        "SELECT trunc(d, 'MONTH') AS a FROM varka_dates_trunc_formats");
    runQueries(baseline, varka, "trunc, format column (VARKA-61)",
        "SELECT trunc(d, fmt) AS a FROM varka_dates_trunc_formats");
    // VARKA-37: the ISO week by the Thursday rule, the widest single-field kernel.
    runQueries(baseline, varka, "weekofyear", "SELECT weekofyear(d) AS w FROM varka_dates");
    runQueries(baseline, varka, "yearofweek",
        "SELECT extract(YEAROFWEEK FROM d) AS y FROM varka_dates");
    // VARKA-63's int arithmetic, end to end. The composite key is the shape its plan is
    // about: both operands are bounded by the calendar, so the compiler proves overflow
    // out and emits no check even under ANSI, and the row engine decomposes the date twice
    // where Varka decomposes it once. `datediff + 1` is the same arithmetic over a shape
    // with almost no prefix, so it prices the add against the `datediff` row above it, and
    // `try_add` is the mode that nulls the lane rather than condemning the batch.
    runQueries(baseline, varka, "year * 100 + month (VARKA-63)",
        "SELECT year(d) * 100 + month(d) AS k FROM varka_dates");
    runQueries(baseline, varka, "datediff + 1 (VARKA-63)",
        "SELECT datediff(d, DATE'2000-01-01') + 1 AS a FROM varka_dates");
    runQueries(baseline, varka, "try_add over datediff (VARKA-63)",
        "SELECT try_add(datediff(d, DATE'2000-01-01'), i) AS a FROM varka_dates");
    // The same projection twice, which is the end-to-end worth of lowering arithmetic.
    // The first row is one fused date entry, one forwarded column and `i + 1`, which fuses
    // (VARKA-63), so the projection is whole and the row prices that. The second keeps a
    // residual entry by sending its operand through STRING, which no lane holds, so the
    // partial-fusion shape the file tracks stays tracked as `%` fuses (VARKA-30).
    // Read together they say what the residual entry costs the whole projection.
    runQueries(baseline, varka, "mixed projection, arithmetic entry fused (VARKA-63)",
        "SELECT date_add(d, 3) AS a, i, i + 1 AS inc FROM varka_dates");
    runQueries(baseline, varka, "mixed projection (partial fusion, STRING residual)",
        "SELECT date_add(d, 3) AS a, i, int(string(i)) % 7 AS inc FROM varka_dates");
    // Chain-depth scaling (VARKA-14.md 2.3): the fused loop pays one load and one store
    // whatever the depth; Janino pays per-row per-op overhead. Columnar consumer here, the
    // same chains through the row consumer below - their crossing is the break-even depth
    // milestone 3's fuse-profitability item needs.
    for (int depth : List.of(1, 2, 4, 8)) {
      runQueries(baseline, varka, "chain depth " + depth,
          "SELECT " + chainExpr(depth) + " AS a FROM varka_dates");
    }
    for (int depth : List.of(1, 2, 4, 8)) {
      runRowQueries(baseline, varka, "chain depth " + depth + ", row consumer",
          "SELECT " + chainExpr(depth) + " AS a FROM varka_dates");
    }
    // The all-fused control for the row-consumer pair below: how much of their gap is the
    // per-row read-back this node always pays, as opposed to the merge itself.
    runRowQueries(baseline, varka, "date_add, row consumer",
        "SELECT date_add(d, 3) AS a FROM varka_dates");
    runRowQueries(baseline, varka, "mixed projection, STRING residual, row consumer",
        "SELECT date_add(d, 3) AS a, i, int(string(i)) % 7 AS inc FROM varka_dates");
    // A projection with more residual entries than fused ones is no case here: it is left whole
    // to Spark (VarkaPartialDecline), so there is no kernel to time.
    // The heavy-op row twins (VARKA-19): every row-consumer case above fuses only cheap
    // adds, where the ~6 ns/row read-back is most likely to dominate - deciding the
    // profitability rule on them alone would decide it on the worst case. These four reuse
    // their columnar cases' SQL verbatim, so each pair differs only in the consumer.
    runRowQueries(baseline, varka, "dayofweek, row consumer",
        "SELECT dayofweek(d) AS dw FROM varka_dates");
    runRowQueries(baseline, varka, "case when unpredictable, row consumer",
        "SELECT CASE WHEN d < d2 THEN date_add(d, 7) ELSE date_sub(d2, 7) END AS c "
            + "FROM varka_date_pairs_rand");
    runRowQueries(baseline, varka, "datediff, row consumer",
        "SELECT datediff(d2, d) AS diff FROM varka_date_pairs");
    runRowQueries(baseline, varka, "nested projection, row consumer",
        "SELECT datediff(date_add(d, 1), d2) AS n FROM varka_date_pairs");
  }
}
