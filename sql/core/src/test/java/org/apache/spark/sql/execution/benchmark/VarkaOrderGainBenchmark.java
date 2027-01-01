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

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.VarkaBenchmark;
import org.apache.spark.sql.execution.SparkPlan;
import org.apache.spark.sql.execution.columnar.InMemoryTableScanExec;
import org.apache.spark.sql.internal.SQLConf;

/**
 * What a query gains when the rows it reads are in order: experiment 2 of {@code
 * sql/varka/plans/m10/SPIKE_ROW_ORDER.md}, which has the question, the rule that reads the numbers
 * and a prediction for each arm.
 *
 * <p>The same rows are cached three times ({@link Order}): in no order, with each cached batch in
 * order, which is what a sort inside a query gives, and with the whole table in order, which is
 * what a sort at the time of caching gives. A section is one {@link Use}, a query, timed over the
 * three tables with Varka off and on. All its columns follow one hidden rank, so one order serves
 * every use. The rank is no column of the tables, so Spark is not told that one is in order and
 * plans the three alike.
 *
 * <p>Before anything is timed, {@link #check} fails the run unless the six answers of a use hold
 * the same rows, whatever their order, each session plans the use alike over the three tables, and
 * the scan reads the batches that the section says. {@link #cacheTables} fails it unless each table
 * is in the order it is named for. The notes say how many batches the Varka nodes ran as a kernel:
 * the run requires none, since a table in order may reach a kernel that the table in no order does
 * not, which is then the gain. The answers are read as rows and the timed runs write to the {@code
 * noop} sink, as the baselines do.
 *
 * <p>Spark compiles a query once for each text of its generated class, and the text names no table,
 * so C2 would compile the branches of a query for the table it ran over first. {@link #under} gives
 * the table in no order a class of its own. The two others share one, since the branches of both
 * are predictable. What the generated class calls, such as a hash table's lookup, all three share.
 *
 * <p>A scan skips a cached batch whose statistics rule out a filter. That is off, but for the one
 * section that is about it. The join builds its hash table in every run, over each table alike, so
 * read the differences between the orders and not the times.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) makes every check over {@link #DRY_ROWS} rows
 * and times nothing. The workflow cannot dispatch one, since it writes a results file: {@code
 * VarkaOrderGainBenchmarkSuite} makes the checks in every build. To run this benchmark:
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaOrderGainBenchmark
 * </pre>
 * and again with {@code -f extra-java-options=-XX:MaxVectorSize=16}, and with {@code -f
 * runner=ubuntu-24.04-arm}.
 */
public class VarkaOrderGainBenchmark extends VarkaSqlBenchmarkBase {

  private static final int ROWS = 2_000_000;
  static final int DRY_ROWS = 40_000;

  /** The rows of a cached batch, Spark's default, set all the same: a table is sorted by it. */
  private static final int BATCH = 10_000;

  static final String ZONE = "America/Los_Angeles";
  private static final String KEYS = "varka_order_keys";

  /**
   * The order that a table's rows are cached in, by {@code r}, the rank, and {@code p}, a place in
   * a shuffle of the rows that is the same for every table.
   */
  enum Order {
    NONE("no order", "p"),
    BATCH_IN_ORDER("each batch in order", "p div " + BATCH + ", r"),
    TABLE_IN_ORDER("the table in order", "r");

    private final String label;
    private final String sortBy;

    Order(String label, String sortBy) {
      this.label = label;
      this.sortBy = sortBy;
    }

    String view() {
      return "varka_order_" + name().toLowerCase(Locale.ROOT);
    }
  }

  /** A query over a table, {@code %s}; {@code skips} says whether a scan may skip batches. */
  record Use(String title, String sql, boolean skips) {
    String over(Order order) {
      return sql.formatted(order.view());
    }
  }

  static List<Use> uses() {
    String few = "SELECT v FROM %s WHERE k BETWEEN 40000 AND 40999";
    return List.of(
        new Use("CAST(ts AS DATE), ten years", "SELECT CAST(ts AS DATE) AS a FROM %s", false),
        new Use("hour(ts), ten years", "SELECT hour(ts) AS a FROM %s", false),
        new Use("date_trunc('DAY', ts), ten years",
            "SELECT date_trunc('DAY', ts) AS a FROM %s", false),
        new Use("date_trunc('DAY', ty), a year",
            "SELECT date_trunc('DAY', ty) AS a FROM %s", false),
        new Use("GROUP BY of a day, 3654 groups", "SELECT CAST(ts AS DATE) AS a, count(*) AS c, "
            + "sum(v) AS s FROM %s GROUP BY CAST(ts AS DATE)", false),
        new Use("GROUP BY of an INT, 100000 groups",
            "SELECT k, count(*) AS c, sum(v) AS s FROM %s GROUP BY k", false),
        new Use("a filter that keeps 1 percent, every batch read", few, false),
        new Use("a filter that keeps 1 percent, batches skipped", few, true),
        new Use("a filter that keeps half, every batch read",
            "SELECT v FROM %s WHERE k < 50000", false),
        new Use("CASE of four branches", "SELECT CASE WHEN k < 25000 THEN v + 1 "
            + "WHEN k < 50000 THEN v * 3 WHEN k < 75000 THEN v - 7 ELSE -v END AS a FROM %s",
            false),
        new Use("a join's probe, 100000 keys", "SELECT /*+ BROADCAST(d) */ t.v, d.w FROM %s t "
            + "JOIN " + KEYS + " d ON t.k = d.k", false));
  }

  // ---------------------------------------------------------------------------------------
  // The tables
  // ---------------------------------------------------------------------------------------

  /** SQL of a timestamp that rises with {@code r}, from {@code start} over {@code seconds}. */
  private static String instant(long start, long seconds, int rows, int seed) {
    long step = seconds * 1_000_000L / rows;
    return "timestamp_micros(" + start * 1_000_000L + "L + r * " + step
        + "L + pmod(xxhash64(r, " + seed + "), " + step + "L))";
  }

  /**
   * A table of {@code rows} rows: {@code ts} over the ten years from 2020 and {@code ty} over 365
   * days from 2024, the baselines' spans, {@code k} with 100,000 values where there are rows
   * enough, and {@code v}, which follows no order.
   */
  private static String tableSql(Order order, int rows) {
    return "SELECT " + instant(1_577_836_800L, 315_619_200L, rows, 1) + " AS ts, "
        + instant(1_704_067_200L, 31_536_000L, rows, 2) + " AS ty, "
        + "cast(r * 100000L div " + rows + "L as int) AS k, "
        + "cast(pmod(xxhash64(r, 3), 1000000L) as int) AS v FROM (SELECT r, p FROM (SELECT id AS r,"
        + " row_number() OVER (ORDER BY xxhash64(id, 178)) - 1 AS p FROM range(0, " + rows
        + ", 1, 1)) SORT BY " + order.sortBy + ")";
  }

  /** Caches the three tables and the join's keys, and fails unless each is in its order. */
  static void cacheTables(SparkSession session, int rows) {
    withConf(session, Map.of(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        String.valueOf(BATCH)), () -> {
      session.sql("SELECT cast(id as int) AS k, id * 7 AS w FROM range(0, 100000, 1, 1)")
          .createOrReplaceTempView(KEYS);
      VarkaArrowSessions.cache(session, KEYS);
      for (Order order : Order.values()) {
        session.sql(tableSql(order, rows)).createOrReplaceTempView(order.view());
        VarkaArrowSessions.cache(session, order.view());
      }
    });
    for (Order order : Order.values()) {
      Falls falls = falls(session, order);
      boolean right = switch (order) {
        case NONE -> falls.inside() > rows / 4;
        case BATCH_IN_ORDER -> falls.inside() == 0 && falls.between() == rows / BATCH - 1;
        case TABLE_IN_ORDER -> falls.inside() == 0 && falls.between() == 0;
      };
      require(right, order.view() + " is not in its order: " + falls);
    }
  }

  static void uncacheTables(SparkSession session) {
    var views = new ArrayList<String>(List.of(KEYS));
    for (Order order : Order.values()) {
      views.add(order.view());
    }
    for (String view : views) {
      if (session.catalog().tableExists(view)) {
        session.catalog().uncacheTable(view);
        session.catalog().dropTempView(view);
      }
    }
  }

  /** How often {@code ts} falls from a row to the next, inside a batch and between two. */
  private record Falls(long inside, long between) {}

  private static Falls falls(SparkSession session, Order order) {
    Iterator<Row> rows =
        session.sql("SELECT unix_micros(ts) FROM " + order.view()).toLocalIterator();
    long inside = 0;
    long between = 0;
    long before = Long.MIN_VALUE;
    for (long row = 0; rows.hasNext(); row++) {
      long at = rows.next().getLong(0);
      if (at < before) {
        if (row % BATCH == 0) {
          between++;
        } else {
          inside++;
        }
      }
      before = at;
    }
    return new Falls(inside, between);
  }

  // ---------------------------------------------------------------------------------------
  // The checks
  // ---------------------------------------------------------------------------------------

  /** The rows of an answer in any order: their number, and two sums of a hash of each. */
  private record Digest(long rows, long sum, long xor) {}

  private static Digest digest(Dataset<Row> answer) {
    long count = 0;
    long sum = 0;
    long xor = 0;
    Iterator<Row> rows = answer.toLocalIterator();
    while (rows.hasNext()) {
      Row row = rows.next();
      long hash = 178;
      for (int i = 0; i < row.size(); i++) {
        // A Timestamp's own hash leaves out what is below a millisecond.
        Object value = row.get(i) instanceof Timestamp ts ? ts.toInstant() : row.get(i);
        hash = (hash ^ (value == null ? 0 : value.hashCode())) * 0x9E3779B97F4A7C15L;
        hash ^= hash >>> 32;
      }
      count++;
      sum += hash;
      xor ^= hash;
    }
    return new Digest(count, sum, xor);
  }

  /** The classes of a plan's operators, which name no table. */
  private static List<String> shape(SparkPlan plan) {
    return operators(plan).stream().map(p -> p.getClass().getSimpleName()).toList();
  }

  /**
   * Runs {@code body}, a use over the table of {@code order}, with the scan skipping batches or
   * not, and with a name for the generated class that the table in no order shares with no other.
   */
  private static void under(SparkSession session, Use use, Order order, Runnable body) {
    withConf(session, Map.of(
        SQLConf.IN_MEMORY_PARTITION_PRUNING().key(), String.valueOf(use.skips()),
        SQLConf.WHOLESTAGE_CODEGEN_USE_ID_IN_CLASS_NAME().key(),
        String.valueOf(order == Order.NONE)), body);
  }

  /** Whether a scan of {@code plan} read all {@code rows} rows of a table. */
  private static boolean readsAll(SparkPlan plan, int rows) {
    return operators(plan).stream().filter(p -> p instanceof InMemoryTableScanExec)
        .anyMatch(p -> p.metrics().apply("numOutputRows").value() == rows);
  }

  /** What the Varka nodes of a use ran over the table of {@code order}. */
  record Fact(String use, Order order, KernelRun run) {
    String line() {
      return use + ", " + order.label + ", varka on: " + run.counts();
    }
  }

  /**
   * Fails unless {@code use} answers with the same rows over every table on both sessions, each
   * session plans it alike over them, and a scan reads every batch of a table of {@code rows} rows,
   * but for a use that skips batches, over the table in order. Gives a fact for each table.
   */
  static List<Fact> check(SparkSession baseline, SparkSession varka, Use use, int rows) {
    var facts = new ArrayList<Fact>();
    var digests = new ArrayList<Digest>();
    for (SparkSession session : List.of(baseline, varka)) {
      var shapes = new ArrayList<List<String>>();
      for (Order order : Order.values()) {
        under(session, use, order, () -> {
          Dataset<Row> answer = session.sql(use.over(order));
          digests.add(digest(answer));
          SparkPlan plan = answer.queryExecution().executedPlan();
          shapes.add(shape(plan));
          String where = use.title() + ", " + order.label + ", varka "
              + (session == varka ? "on" : "off");
          require(digests.getLast().equals(digests.getFirst()), where + ": answers "
              + digests.getLast() + ", and the first table " + digests.getFirst());
          require(shapes.getLast().equals(shapes.getFirst()),
              where + ": is planned in another way than over the first table:\n" + plan);
          boolean skipped = use.skips() && order == Order.TABLE_IN_ORDER;
          require(readsAll(plan, rows) != skipped, where + ": the scan "
              + (skipped ? "skips no batch" : "does not read every row") + ":\n" + plan);
          if (session == varka) {
            facts.add(new Fact(use.title(), order, kernelRun(plan)));
          }
        });
      }
    }
    require(digests.getFirst().rows() > 0, use.title() + " answers no row");
    return facts;
  }

  // ---------------------------------------------------------------------------------------
  // The run
  // ---------------------------------------------------------------------------------------

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    int rows = dryRun() ? DRY_ROWS : ROWS;
    stopLeftoverSessions();
    SparkSession baseline = VarkaArrowSessions.createSession(
        "VarkaOrderGain-off", false, false, "local[1]");
    clearSessions();
    SparkSession varka = VarkaArrowSessions.createSession(
        "VarkaOrderGain-on", true, false, "local[1]");
    clearSessions();
    require(baseline != varka, "the two sessions must be distinct or there is no baseline");
    try {
      for (SparkSession session : List.of(baseline, varka)) {
        session.conf().set(SQLConf.SESSION_LOCAL_TIMEZONE().key(), ZONE);
        cacheTables(session, rows);
      }
      // Every use is checked before the first is timed.
      for (Use use : uses()) {
        check(baseline, varka, use, rows).forEach(fact -> note(fact.line()));
      }
      for (Use use : uses()) {
        section(use.title(), () -> time(baseline, varka, use, rows));
      }
    } finally {
      baseline.stop();
      varka.stop();
    }
  }

  private void time(SparkSession baseline, SparkSession varka, Use use, int rows) {
    VarkaBenchmark benchmark = benchmark(
        use.title() + " over " + rows + " Arrow-cached rows", rows).timed().build();
    for (Order order : Order.values()) {
      benchmark.addCase("varka off, " + order.label, i -> timed(baseline, use, order));
    }
    for (Order order : Order.values()) {
      benchmark.addCase("varka on, " + order.label, i -> timed(varka, use, order));
    }
    runCases(benchmark);
  }

  private static void timed(SparkSession session, Use use, Order order) {
    under(session, use, order, () -> noop(session.sql(use.over(order))));
  }
}
