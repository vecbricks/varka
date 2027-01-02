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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.benchmark.Benchmark;
import org.apache.spark.rdd.RDD;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWarmup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaShapeCache;
import org.apache.spark.sql.execution.QueryExecution;
import org.apache.spark.sql.execution.SparkPlan;
import org.apache.spark.sql.execution.VarkaCoverageDifferentialSuite$;
import org.apache.spark.sql.execution.aggregate.BaseAggregateExec;
import org.apache.spark.sql.execution.exchange.Exchange;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.storage.RDDInfo;

/**
 * Times every row of the coverage table against Spark's row path, to find the kernels that lose
 * to it (VARKA-680, {@code sql/varka/plans/m9/VARKA-680.md}). The rows are those of {@code
 * sql/varka/coverage.json} and the compositions of {@code
 * sql/varka/ci/never-slower-compositions.tsv}, each run as the coverage suites run it: a
 * predicate as a filter, a composition of form {@code columns} as a projection of the entries it
 * names, and any other row as a projection of one entry. Each is timed under both of the {@link
 * Consumer}s of its values, since the one can hide a loss the other shows.
 *
 * <p>This class measures and classifies. It gives no verdict: {@code dev/varka_never_slower.py}
 * reads its lines, whose fields that tool's first lines state, and holds every rule of the gate.
 *
 * <p>A baseline benchmark gives a section seconds of runs and plans its query in each. A thousand
 * rows cannot have that, so a row here is planned once an arm and its RDD is counted repeatedly:
 * the plan whose nodes are read is the plan that is timed. The two arms take turns, so a slow
 * spell of the machine falls on both. The time an arm takes for one row of the coverage table is
 * thus the kernel's or the row path's work, its hand-over to the consumer included, and a job's
 * fixed cost, which the {@code floor} line holds.
 *
 * <p>A row is tried on the {@link Values#WIDE} table first. One that raises there, or whose kernel
 * hands a batch to the row path, is tried on {@link Values#NARROW}, which holds only small values
 * above zero, as the domains of {@code make_date} or a cast to {@code TINYINT} need. The
 * casts of {@link #SMALL_TIMES} are tried on {@link Values#TINY} after that. A table is dropped
 * before the next is cached, so that one at a time is in memory.
 *
 * <p>The kernel warm-up is on, as it is by default: a new kernel's batches take the row path until
 * C2 has compiled it. A row is therefore timed only once the warm-ups its query starts have ended
 * ({@link #planWarmed}). A kernel that C2 has finished with and that allocates all the same is
 * timed like any other, as production serves it, and its line says how much it allocates. With the
 * warm-up off the timed batches themselves get a kernel compiled, which can take many seconds. The
 * {@code run} line says which of the two a run was, since their times do not compare.
 *
 * <p>Properties, each empty by default:
 * <ul>
 *   <li>{@code -Dvarka.neverSlower.slice=k/n} times every n-th row from the k-th, counted from 0,
 *       as {@code varka.coverage.slice} does;</li>
 *   <li>{@code -Dvarka.neverSlower.rows=<file>} times only the rows the file names, one a line by
 *       its consumer, a tab and its SQL: the suspects that {@code dev/varka_never_slower.py
 *       suspects} prints;</li>
 *   <li>{@code -Dvarka.neverSlower.plant=<sql>} exchanges the arms of one row under
 *       {@link Consumer#COUNT}, so that a row its kernel wins reads as one it loses: the check
 *       that the gate fails;</li>
 *   <li>{@code -Dvarka.neverSlower.warmup=off} times the kernels without their warm-up, for a
 *       comparison; {@code on} is the default.</li>
 * </ul>
 */
public class VarkaNeverSlowerBenchmark extends VarkaSqlBenchmarkBase {

  /** The rows whose kernel handed a batch of an earlier table back in this run. */
  private final Set<Row> fellBack = new HashSet<>();

  /**
   * The casts that are tried on {@link Values#TINY}. The list is closed: a kernel that begins to
   * hand back batches of ordinary days must fail, and not be timed on the one day of that table.
   */
  static final List<String> SMALL_TIMES = List.of(
      "CAST(t AS TINYINT)", "CAST(t AS SMALLINT)", "CAST(ts AS INT)", "CAST(ts AS SMALLINT)",
      "CAST(ts AS DOUBLE)", "CAST(ts AS FLOAT)");

  /** The rows of the table each query reads. */
  private static final int NUM_ROWS = 1_000_000;

  /**
   * How long an arm runs before it is timed. Spark's generated code is compiled within it. So is
   * a kernel, if its own warm-up is off; one that C2 compiles later then has a slow median beside
   * a fast best, which the gate fails.
   */
  private static final long WARM_UP_NANOS = 1_000_000_000L;

  /** The runs of each arm that are timed: at least this many, over at least this long in all. */
  private static final int MIN_RUNS = 7;
  private static final long MIN_TIMED_NANOS = 2_000_000_000L;

  /** How long to wait for a kernel's warm-up, which gives up by itself after a minute. */
  private static final long WARM_UP_WAIT_MILLIS = 120_000L;

  /**
   * The runs of a query at most until one starts no warm-up. A node's kernel can start its own only
   * once the node below it sends the batches of a compiled one.
   */
  private static final int MAX_WARM_UP_RUNS = 8;

  /**
   * What reads a row's values. {@code COUNT} counts the query's rows, so each has to exist as a
   * row, which Spark then writes too. {@code MAX} is {@code max} of each column, which Spark reads
   * from the variables of its generated code, and no row is written on the row path. Every type a
   * kernel writes has an order, so {@code max} takes them all.
   */
  enum Consumer {
    COUNT, MAX;

    /** The consumer's name in the lines and the lists of {@code dev/varka_never_slower.py}. */
    String word() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** An output column of a composition of form {@code columns}: {@code v1}, {@code v2} and on. */
  private static final Pattern OUTPUT_COLUMN = Pattern.compile("\\bAS (v\\d+)\\b");

  /** One row to time: the SQL that names it, its form and family in the table, and its consumer. */
  record Row(String sql, String form, String family, Consumer consumer) {

    /** The query the coverage suites run for the row, over {@code view}, under its consumer. */
    String query(String view) {
      boolean max = consumer == Consumer.MAX;
      if (form.equals("predicate")) {
        return "SELECT " + (max ? "max(d), max(d2), max(i)" : "d, d2, i") + " FROM " + view
            + " WHERE " + sql;
      }
      if (form.equals("columns")) {
        String values = "SELECT " + sql + " FROM " + view;
        String maxima = OUTPUT_COLUMN.matcher(sql).results()
            .map(column -> "max(" + column.group(1) + ")").collect(Collectors.joining(", "));
        require(!maxima.isEmpty(), "no output column v1 in the composition " + sql);
        return max ? "SELECT " + maxima + " FROM (" + values + ")" : values;
      }
      String values = "SELECT " + sql + " AS v FROM " + view;
      return max ? "SELECT max(v) FROM (" + values + ")" : values;
    }

    /** The row as a file of suspects names it. */
    String name() {
      return consumer.word() + "\t" + sql;
    }
  }

  // ---------------------------------------------------------------------------------------
  // The rows
  // ---------------------------------------------------------------------------------------

  /** A file of {@code sql/varka}, in the tree the run was built from. */
  static Path varkaFile(String name) {
    String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
    require(home != null, "spark.test.home or SPARK_HOME is not set");
    return Path.of(home, "sql", "varka").resolve(name);
  }

  /** The coverage table's rows, then the compositions, each under {@code COUNT}. */
  static List<Row> allRows() {
    try {
      var rows = new ArrayList<Row>();
      JsonNode table = new ObjectMapper().readTree(varkaFile("coverage.json").toFile());
      for (JsonNode e : table.get("expressions")) {
        rows.add(new Row(
            e.get("executable").asText(), e.get("form").asText(), e.get("family").asText(),
            Consumer.COUNT));
      }
      for (String line : Files.readAllLines(varkaFile("ci/never-slower-compositions.tsv"))) {
        if (!line.isBlank() && !line.startsWith("#")) {
          String[] fields = line.split("\t");
          rows.add(new Row(fields[1], fields[0], "composition", Consumer.COUNT));
        }
      }
      return rows;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Each of {@code rows} under every consumer, the consumers of one row side by side. */
  static List<Row> underEach(List<Row> rows) {
    return rows.stream()
        .flatMap(row -> Arrays.stream(Consumer.values())
            .map(consumer -> new Row(row.sql(), row.form(), row.family(), consumer)))
        .toList();
  }

  /** The rows of {@code all} in the slice {@code k/n}, or all of them for an empty one. */
  static List<Row> slice(List<Row> all, String spec) {
    if (spec.isEmpty()) {
      return all;
    }
    String[] parts = spec.split("/");
    require(parts.length == 2, "varka.neverSlower.slice is not k/n: " + spec);
    int k = Integer.parseInt(parts[0]);
    int n = Integer.parseInt(parts[1]);
    require(0 <= k && k < n, "varka.neverSlower.slice is not k/n with 0 <= k < n: " + spec);
    return IntStream.range(0, all.size()).filter(i -> i % n == k).mapToObj(all::get).toList();
  }

  /** The rows of {@code all} whose {@link Row#name} {@code names} holds; each must be one. */
  static List<Row> named(List<Row> all, List<String> names) {
    Set<String> wanted = names.stream().filter(s -> !s.isBlank()).collect(Collectors.toSet());
    List<Row> found = all.stream().filter(row -> wanted.contains(row.name())).toList();
    var missing = new HashSet<>(wanted);
    found.forEach(row -> missing.remove(row.name()));
    require(missing.isEmpty(), "rows of neither the coverage table nor the compositions: "
        + missing);
    return found;
  }

  private static String property(String name) {
    return System.getProperty("varka.neverSlower." + name, "");
  }

  /** The rows this run times. A slice of the table holds a row under all its consumers. */
  private static List<Row> selectedRows(List<Row> all) {
    String file = property("rows");
    if (file.isEmpty()) {
      return underEach(slice(all, property("slice")));
    }
    try {
      return slice(named(underEach(all), Files.readAllLines(Path.of(file))), property("slice"));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  // ---------------------------------------------------------------------------------------
  // The tables
  // ---------------------------------------------------------------------------------------

  /**
   * The three sets of values. {@code WIDE}: numbers of both signs and ordinary size, none of them
   * zero, since the integers and the floating columns divide; times over the whole day.
   * {@code NARROW}: numbers from 1, at most 7 for the {@code INT}, which is a month, a bit's
   * number and a count of days in turn, and small enough that the product of two DECIMAL(38, 2)
   * fits its type; times from six in the morning to six in the evening, so that no sum of an hour
   * leaves the day. {@code TINY}: the numbers of {@code NARROW}, times in the first 127 seconds of
   * the day, and no day but the first of 1970, so that the seconds of {@code t} and of {@code ts}
   * both fit a {@code TINYINT}. Of {@link #SMALL_TIMES}, which need it, those to an integer raise
   * past its range, and those to a floating type have a kernel that hands a batch with a value
   * past the year 2041 back on a CPU without AVX-512.
   */
  enum Values {
    WIDE(1000, 1_000_000, 60, 150, 1200, 10_000_000_000_000L, 29_220, 0, 86_400),
    NARROW(7, 100, 7, 100, 100, 100_000_000L, 29_220, 21_600, 43_200),
    TINY(7, 100, 7, 100, 100, 100_000_000L, 1, 0, 127);

    private final int ints;
    private final int longs;
    private final int bytes;
    private final int shorts;
    private final int months;
    private final long micros;
    private final int days;
    private final int firstSecond;
    private final int seconds;

    Values(int ints, int longs, int bytes, int shorts, int months, long micros, int days,
        int firstSecond, int seconds) {
      this.ints = ints;
      this.longs = longs;
      this.bytes = bytes;
      this.shorts = shorts;
      this.months = months;
      this.micros = micros;
      this.days = days;
      this.firstSecond = firstSecond;
      this.seconds = seconds;
    }

    String view() {
      return "never_slower_" + name().toLowerCase(Locale.ROOT);
    }

    /** An integer from 1 to {@code limit}, of either sign in {@code WIDE}, by the seed. */
    private String number(int seed, long limit) {
      String magnitude = "(pmod(xxhash64(id, " + seed + "), " + limit + "L) + 1)";
      return this == WIDE ? magnitude + " * if(pmod(hash(id, " + seed + "), 2) = 0, 1, -1)"
          : magnitude;
    }

    private String time(int seed) {
      return "time_from_micros((" + firstSecond + "L + pmod(hash(id, " + seed + "), " + seconds
          + ")) * 1000000L + pmod(hash(id, " + (seed + 1) + "), 1000000))";
    }

    /** A day of the first {@code days} from the first of 1970 on, by the seed. */
    private String day(int seed) {
      return "date_from_unix_date(pmod(hash(id, " + seed + "), " + days + "))";
    }

    private String interval(int seed) {
      return "CAST(INTERVAL '0.000001' SECOND * (" + number(seed, micros)
          + ") AS INTERVAL DAY TO SECOND)";
    }
  }

  /** A column of the tables: its name and its SQL over the columns of the levels below it. */
  private record Column(String name, String sql) {}

  private static Column column(String name, String sql) {
    return new Column(name, sql);
  }

  /** The columns drawn from the row's id, none null. */
  private static List<Column> drawn(Values v) {
    return List.of(
        column("d", v.day(1)),
        column("d2", v.day(2)),
        column("i", "CAST(" + v.number(3, v.ints) + " AS INT)"),
        column("ym", "make_ym_interval(0, CAST(" + v.number(4, v.months) + " AS INT))"),
        column("l", v.number(5, v.longs)),
        column("l2", v.number(6, v.longs)),
        column("t", v.time(7)),
        column("t2", v.time(9)),
        column("dt", v.interval(11)),
        column("dt2", v.interval(12)),
        column("b", "pmod(hash(id, 13), 2) = 0"),
        column("b2", "pmod(hash(id, 14), 2) = 0"),
        column("y1", "CAST(" + v.number(15, v.bytes) + " AS TINYINT)"),
        column("y2", "CAST(" + v.number(16, v.bytes) + " AS TINYINT)"),
        column("s1", "CAST(" + v.number(17, v.shorts) + " AS SMALLINT)"),
        column("s2", "CAST(" + v.number(18, v.shorts) + " AS SMALLINT)"),
        // Quarters, so that a FLOAT holds what the DOUBLE does, and never a whole number.
        column("x", v.number(19, v.shorts) + " - 0.25D"),
        column("x2", v.number(20, v.shorts) + " - 0.25D"),
        column("f", "CAST(" + v.number(21, v.shorts) + " - 0.25D AS FLOAT)"),
        column("f2", "CAST(" + v.number(22, v.shorts) + " - 0.25D AS FLOAT)"));
  }

  /**
   * The columns made of the drawn ones, as the coverage suites' fixtures make them, the DECIMAL
   * and the nanosecond columns by the differential suite's own lists. {@code ltzy}, {@code ntzy}
   * and {@code dy} lie in 2021, on both sides of its two changes to and from daylight saving time,
   * for the rows that read the session time zone.
   */
  private static List<Column> derived() {
    String year = "date_add(DATE'2021-01-01', pmod(i, 12) * 30)";
    return List.of(
        column("ymm", "CAST(ym AS INTERVAL MONTH)"),
        column("ymy", "CAST(ym AS INTERVAL YEAR)"),
        column("dtd", "CAST(dt AS INTERVAL DAY)"),
        column("ntz", "CAST(d AS TIMESTAMP_NTZ) + (t - TIME'00:00:00')"),
        column("ntz2", "CAST(d2 AS TIMESTAMP_NTZ) + (t2 - TIME'00:00:00')"),
        column("ts", "timestamp_micros(unix_date(d) * 86400000000L + time_to_micros(t))"),
        column("ts2", "timestamp_micros(unix_date(d2) * 86400000000L + time_to_micros(t2))"),
        column("ltzy", "timestamp_micros(1609459200000000L + pmod(i, 12) * 2629800000000L"
            + " + time_to_micros(t))"),
        column("ntzy", "CAST(" + year + " AS TIMESTAMP_NTZ) + (t - TIME'00:00:00')"),
        column("dy", year));
  }

  /**
   * The table of {@code rows} rows holding {@code values}: every column of the coverage table at
   * its type, each null in one row of ten, not the same rows for two columns.
   */
  static String tableSql(int rows, Values values) {
    var names = new ArrayList<String>();
    drawn(values).forEach(c -> names.add(c.name()));
    derived().forEach(c -> names.add(c.name()));
    // The argument is the unscaled value of d9s4, which stays under 100 for a cast to TINYINT.
    var suites = new ArrayList<String>(CollectionConverters.asJava(
        VarkaCoverageDifferentialSuite$.MODULE$.decimalColumns("l2 % 1000000", false)));
    suites.addAll(CollectionConverters.asJava(
        VarkaCoverageDifferentialSuite$.MODULE$.nanosColumns()));
    for (String column : suites) {
      names.add(column.substring(column.lastIndexOf(' ') + 1));
    }
    var nullable = new ArrayList<String>();
    for (int k = 0; k < names.size(); k++) {
      String name = names.get(k);
      nullable.add("if(pmod(hash(id, " + (100 + k) + "), 10) = 0, NULL, " + name + ") AS "
          + name);
    }
    return "SELECT " + String.join(",\n  ", nullable)
        + "\nFROM (SELECT *, " + select(derived()) + ",\n  " + String.join(",\n  ", suites)
        + "\n  FROM (SELECT id, " + select(drawn(values))
        + "\n    FROM range(0, " + rows + ", 1, 1)))";
  }

  private static String select(List<Column> columns) {
    return columns.stream().map(c -> c.sql() + " AS " + c.name())
        .collect(Collectors.joining(",\n  "));
  }

  // ---------------------------------------------------------------------------------------
  // One row
  // ---------------------------------------------------------------------------------------

  /**
   * What ran on the varka on arm, as {@code dev/varka_never_slower.py} names it. {@code COLD}: no
   * warm-up got the kernel compiled, so a time would be of uncompiled code.
   */
  enum Status { KERNEL, DECLINED, FALLBACK, ERROR, COLD }

  /**
   * One query planned once on one session, and run once: what ran, its plan's class, the batches
   * its kernels took and those they handed on, and the RDD to time, absent when the run raised.
   * {@code allocates} is what its compiled kernel still allocates, in bytes a row, or 0.
   */
  record Planned(Status status, String fusion, long kernelBatches, long otherBatches,
      Optional<RDD<?>> rdd, String error, long allocates) {

    Planned(Status status, String fusion, long kernelBatches, long otherBatches,
        Optional<RDD<?>> rdd, String error) {
      this(status, fusion, kernelBatches, otherBatches, rdd, error, 0);
    }

    Planned allocating(long bytesPerRow) {
      return new Planned(status, fusion, kernelBatches, otherBatches, rdd, error, bytesPerRow);
    }
  }

  /** The plan of a row's values: {@code plan} below the aggregates of {@link Consumer#MAX}. */
  private static SparkPlan belowConsumer(SparkPlan plan) {
    return operators(plan).stream().filter(BaseAggregateExec.class::isInstance)
        .reduce((above, below) -> below).map(p -> p.children().head()).orElse(plan);
  }

  /** Plans {@code query} on {@code session}, runs it once and reads what ran. */
  static Planned plan(SparkSession session, String query) {
    try {
      QueryExecution execution = session.sql(query).queryExecution();
      // A shuffle's files outlive the job, so all counts after the first would time their reading.
      if (operators(execution.executedPlan()).stream().anyMatch(Exchange.class::isInstance)) {
        throw new IllegalStateException("the plan holds an exchange: " + query);
      }
      RDD<?> rdd = execution.toRdd();
      rdd.count();
      // Read after the first run, so that the counts are one run's.
      KernelRun run = kernelRun(execution.executedPlan());
      Status status = !holdsVarkaNode(execution.executedPlan()) ? Status.DECLINED
          : run.ranAsKernel() ? Status.KERNEL : Status.FALLBACK;
      String fusion =
          fusion(belowConsumer(execution.executedPlan())).map(Enum::name).orElse("OTHER");
      return new Planned(
          status, fusion, run.batches(), run.fallbacks(), Optional.of(rdd), "");
    } catch (Exception e) {
      // A value outside the row's domain, which the other table may not hold. An Error, such as
      // memory that ran out, is the run's and not the row's, and ends it.
      return new Planned(Status.ERROR, "-", 0, 0, Optional.empty(),
          String.valueOf(e.getMessage()).lines().findFirst().orElse(""));
    }
  }

  /**
   * {@link #plan} with the kernel warm-up on. The first run of a new kernel takes the row path and
   * starts the kernel's warm-up, so the query is planned and run again until a run starts none;
   * that run's plan, whose counts hold no batch of a warm-up, is the one to time.
   *
   * <p>A row whose kernel serves every batch, but uncompiled, is {@code COLD}: its warm-up took
   * longer than {@code waitMillis}, gave up or failed. Nothing warms such a kernel again while its
   * class is in the cache. The cache is therefore emptied after that row, and after one that
   * another table may serve, or the next query of the same shape would be timed uncompiled.
   *
   * <p>A kernel that is compiled and still allocates is no such row: its warm-up says so
   * ({@link VarkaKernelWarmup.Outcome#settled}), and the plan returned holds its bytes a row.
   */
  static Planned planWarmed(SparkSession session, String query, long waitMillis) {
    String uncompiled = "";
    long allocates = 0;
    for (int k = 0; k < MAX_WARM_UP_RUNS; k++) {
      Set<VarkaKernelWarmup.Outcome> before = new HashSet<>(VarkaKernelWarmup.recentOutcomes());
      Planned planned = plan(session, query);
      if (planned.status() == Status.ERROR) {
        dropKernels();
        return planned;
      }
      if (!awaitWarmUps(waitMillis)) {
        return cold(planned, "its warm-up has not ended after " + waitMillis + " ms");
      }
      List<VarkaKernelWarmup.Outcome> ended = VarkaKernelWarmup.recentOutcomes().stream()
          .filter(outcome -> !before.contains(outcome)).toList();
      if (!ended.stream().allMatch(VarkaNeverSlowerBenchmark::warmed)) {
        uncompiled = ended + "; " + VarkaKernelWarmup.lastReleaseJitState();
      }
      for (VarkaKernelWarmup.Outcome outcome : ended) {
        if (outcome.settled()) {
          allocates = Math.max(allocates, outcome.lastProbeBytesPerRow());
        }
      }
      if (ended.isEmpty()) {
        if (planned.status() == Status.KERNEL && !uncompiled.isEmpty()) {
          return cold(planned, uncompiled);
        }
        if (planned.status() == Status.FALLBACK) {
          dropKernels();
        }
        return planned.allocating(allocates);
      }
    }
    return cold(plan(session, query), "each of " + MAX_WARM_UP_RUNS + " runs started a warm-up");
  }

  private static Planned cold(Planned planned, String why) {
    dropKernels();
    return new Planned(Status.COLD, planned.fusion(), 0, 0, Optional.empty(), why);
  }

  /**
   * Empties the cache of emitted classes, which ends the warm-ups still running, and waits for
   * their end: an outcome that came later would be read as the next row's.
   */
  private static void dropKernels() {
    VarkaShapeCache.invalidateAll();
    require(awaitWarmUps(WARM_UP_WAIT_MILLIS), "a warm-up runs on after its kernel was dropped");
  }

  private static boolean awaitWarmUps(long waitMillis) {
    try {
      return VarkaKernelWarmup.awaitIdle(waitMillis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  /**
   * Whether a warm-up left its kernel as good as compiled: C2 compiled it, clean or still
   * allocating, or it allocates nothing uncompiled, so that there was nothing to wait for. The
   * last ends after the calls that ask C2 for its compile. A warm-up that gave up had its whole
   * time, and one whose kernel failed has no probe, since the calls before the first take every
   * argument the later ones do.
   */
  static boolean warmed(VarkaKernelWarmup.Outcome outcome) {
    return outcome.state() == VarkaKernelWarmth.State.COMPILED
        || outcome.settled()
        || (outcome.firstProbeBytes() >= 0
            && outcome.queuedNanos() + outcome.runNanos()
                < TimeUnit.SECONDS.toNanos(VarkaEmitterTestSupport.warmupDeadlineSeconds()));
  }

  /** The fastest and the median of an arm's timed runs, in nanoseconds. */
  record Times(long best, long median) {

    static Times of(List<Long> runs) {
      long[] sorted = runs.stream().mapToLong(Long::longValue).sorted().toArray();
      return new Times(sorted[0], sorted[sorted.length / 2]);
    }
  }

  private static long run(RDD<?> rdd) {
    long start = System.nanoTime();
    rdd.count();
    return System.nanoTime() - start;
  }

  private static void warmUp(RDD<?> rdd) {
    long start = System.nanoTime();
    while (System.nanoTime() - start < WARM_UP_NANOS) {
      rdd.count();
    }
  }

  /** Each of {@code arms} warmed up, then timed in turns. */
  private static List<Times> time(List<RDD<?>> arms) {
    arms.forEach(VarkaNeverSlowerBenchmark::warmUp);
    List<List<Long>> runs = arms.stream().<List<Long>>map(arm -> new ArrayList<>()).toList();
    long total = 0;
    while (runs.getFirst().size() < MIN_RUNS || total < MIN_TIMED_NANOS) {
      for (int k = 0; k < arms.size(); k++) {
        long nanos = run(arms.get(k));
        runs.get(k).add(nanos);
        total += nanos;
      }
    }
    return runs.stream().map(Times::of).toList();
  }

  /**
   * The line of one row that {@code dev/varka_never_slower.py} reads; its times may be absent.
   * {@code fellBack} says that the row's kernel handed a batch of an earlier table back, so that
   * its times over this one do not speak for ordinary values. A kernel that still allocates adds a
   * field at the end, its bytes a row.
   */
  static String line(Row row, Values values, boolean fellBack, Planned planned,
      Optional<List<Times>> times) {
    var fields = new ArrayList<Object>(List.of("row", row.sql(), row.consumer().word(),
        row.form(), row.family(), planned.status().name().toLowerCase(Locale.ROOT),
        planned.fusion(),
        values.name().toLowerCase(Locale.ROOT) + (fellBack ? "-after-fallback" : ""),
        planned.kernelBatches(),
        planned.otherBatches()));
    if (times.isPresent()) {
      times.get().forEach(t -> fields.addAll(List.of(t.best(), t.median())));
    } else {
      fields.addAll(List.of("-", "-", "-", "-"));
    }
    if (planned.status() == Status.KERNEL && planned.allocates() > 0) {
      fields.add(planned.allocates());
    }
    return fields.stream().map(String::valueOf).collect(Collectors.joining("\t"));
  }

  // ---------------------------------------------------------------------------------------
  // The run
  // ---------------------------------------------------------------------------------------

  /**
   * The settings both sessions run with: ANSI mode, Spark's default, whatever the environment
   * says; a time zone with daylight saving time; and no pruning of cached batches by their
   * statistics, which would leave a filter that keeps nothing with nothing to do.
   */
  static void configure(SparkSession session) {
    session.conf().set(SQLConf.ANSI_ENABLED().key(), "true");
    session.conf().set(SQLConf.SESSION_LOCAL_TIMEZONE().key(), "America/Los_Angeles");
    session.conf().set(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
    session.conf().set(SQLConf.IN_MEMORY_PARTITION_PRUNING().key(), "false");
  }

  /** Whether the kernel warm-up is on, by the property {@code warmup}. */
  static boolean kernelWarmUp(String asked) {
    return switch (asked) {
      case "", "on" -> true;
      case "off" -> false;
      default -> throw new IllegalArgumentException(
          "varka.neverSlower.warmup is neither on nor off: " + asked);
    };
  }

  /** The line that says what the run is: its vector width, its CPU and its kernel warm-up. */
  static String runLine(long bits, String cpu, boolean warmUp) {
    return "run\t" + bits + "\t" + cpu.strip() + "\t" + (warmUp ? "on" : "off");
  }

  private static SparkSession session(String name, boolean varkaEnabled, boolean warmUp) {
    SparkSession session =
        VarkaArrowSessions.createSession(name, varkaEnabled, warmUp, "local[1]");
    clearSessions();
    configure(session);
    return session;
  }

  /** Fails if part of a cached table is on disk: both arms would time its reading. */
  private static void requireInMemory(SparkSession session) {
    for (RDDInfo info : session.sparkContext().getRDDStorageInfo()) {
      require(info.diskSize() == 0, "the cached table is partly on disk: " + info);
    }
  }

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    List<Row> all = allRows();
    List<Row> rows = selectedRows(all);
    String plant = property("plant");
    require(plant.isEmpty() || all.stream().anyMatch(row -> row.sql().equals(plant)),
        "no row to plant in the coverage table or the compositions: " + plant);
    boolean warmUp = kernelWarmUp(property("warmup"));
    // A JVM that cannot warm runs its kernels as if the warm-up were off, and the run would lie.
    require(!warmUp || VarkaKernelWarmup.canWarm(), "this JVM cannot warm a kernel");
    stopLeftoverSessions();
    SparkSession rowPath = session("varka-never-slower-off", false, false);
    SparkSession varka = session("varka-never-slower-on", true, warmUp);
    try {
      // What the session has and not what was asked: the gate's script compares the two.
      boolean warms = Boolean.parseBoolean(
          varka.conf().get(SQLConf.VARKA_WARMUP_ENABLED().key()));
      note(runLine(VarkaHostIsa.host().longBits(), Benchmark.getProcessorName(), warms));
      Times floor = time(List.of(plan(varka, "SELECT 1 AS v").rdd().orElseThrow())).getFirst();
      note("floor\t" + floor.best() + "\t" + floor.median());
      for (Values values : Values.values()) {
        if (!rows.isEmpty()) {
          rows = timeRows(rows, values, rowPath, varka, warmUp, plant);
        }
      }
    } finally {
      rowPath.stop();
      varka.stop();
    }
  }

  /** Whether a row that the table of {@code values} does not serve is tried on the next one. */
  static boolean triedAfter(Row row, Values values) {
    return switch (values) {
      case WIDE -> true;
      case NARROW -> SMALL_TIMES.contains(row.sql());
      case TINY -> false;
    };
  }

  /**
   * Times {@code rows} over the table of {@code values} and writes their lines.
   *
   * @return the rows to try on the next table, for which no line was written
   */
  private List<Row> timeRows(List<Row> rows, Values values, SparkSession rowPath,
      SparkSession varka, boolean warmUp, String plant) {
    List<SparkSession> sessions = List.of(rowPath, varka);
    for (SparkSession session : sessions) {
      session.sql(tableSql(NUM_ROWS, values)).createOrReplaceTempView(values.view());
      VarkaArrowSessions.cache(session, values.view());
      requireInMemory(session);
    }
    var next = new ArrayList<Row>();
    for (Row row : rows) {
      String query = row.query(values.view());
      Planned planned =
          warmUp ? planWarmed(varka, query, WARM_UP_WAIT_MILLIS) : plan(varka, query);
      Planned baseline = plan(rowPath, query);
      if (baseline.status() == Status.ERROR) {
        planned = baseline;
      }
      boolean unserved =
          planned.status() == Status.ERROR || planned.status() == Status.FALLBACK;
      if (unserved && triedAfter(row, values)) {
        if (planned.status() == Status.FALLBACK) {
          fellBack.add(row);
        }
        next.add(row);
        continue;
      }
      if (planned.status() == Status.ERROR) {
        note("# " + row.sql() + " under " + row.consumer().word() + " raises: "
            + planned.error().replace('\t', ' '));
      }
      if (planned.status() == Status.COLD) {
        note("# " + row.sql() + " under " + row.consumer().word() + " has no compiled kernel: "
            + planned.error().replace('\t', ' ').replace('\n', ' '));
      }
      Optional<List<Times>> times = Optional.empty();
      if (planned.status() == Status.KERNEL) {
        List<Times> timed =
            time(List.of(baseline.rdd().orElseThrow(), planned.rdd().orElseThrow()));
        boolean planted = row.consumer() == Consumer.COUNT && row.sql().equals(plant);
        times = Optional.of(planted ? timed.reversed() : timed);
      }
      note(line(row, values, fellBack.contains(row), planned, times));
      if (planned.allocates() > 0) {
        // Only a warm-up says that the kernel allocates, so the row under the next consumer, whose
        // kernel is the same, needs one of its own.
        dropKernels();
      }
    }
    sessions.forEach(session -> session.catalog().clearCache());
    return next;
  }
}
