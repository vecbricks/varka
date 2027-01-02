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

package org.apache.spark.sql.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.Dataset;
import org.apache.spark.sql.Row;
import org.apache.spark.sql.SparkSession;
import org.apache.spark.sql.catalyst.expressions.And;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.PartialVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecline;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaTwoLaneFormsSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaOutputSpec;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChildJvm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.execution.benchmark.VarkaArrowSessions;
import org.apache.spark.sql.execution.metric.SQLMetric;
import org.apache.spark.sql.internal.SQLConf;

/**
 * The two-lane refusal at its production default, on the host it is for (VARKA-503): a JVM of its
 * own under AVX2 at 128 bits, where the 64-bit species have two lanes, with sessions that leave
 * {@code spark.sql.codegen.varka.declineTwoLaneConditions} unset. Every other sql/core suite that
 * checks the kernels' answers sets the refusal off ({@code VarkaSharedSessions}), so that the
 * gate's 128-bit step still tests kernels, and nothing else would run the refusal as a user meets
 * it.
 *
 * <p>Each query runs over columns with no nulls and over columns with one row in ten null; both
 * are nullable in type, so Spark infers an {@code IS NOT NULL} beside each comparison, which is
 * refused with it where the column is long or {@code DOUBLE}. It checks the answers against a
 * session with Varka off, that no conjunct over a long or a {@code DOUBLE} column is a Varka
 * filter's, and that the plan's classification and the tasks' agree: the Varka node's own compile
 * of its condition under the plan's settings fuses every conjunct, and its kernels served the
 * batches, which the filter evaluator in a task does only where its compile, under the settings
 * the plan carried to it, fused every conjunct too ({@code VarkaFilterEvaluator.predicate}).
 *
 * <p>The projections the refusal covers are checked the same way: a projection entry that reads
 * a decimal column (VARKA-597), a checked day-time interval entry (VARKA-612), a day-time
 * quotient that divides twice and {@code make_timestamp_ntz} over a date column (VARKA-710), a
 * truncating {@code CAST(ntz AS TIME(3))} (VARKA-709), {@code CAST(dt AS BIGINT)} at a
 * sub-day end field (VARKA-729), and {@code signum(x)}, the ANSI {@code CAST(x AS INT)} of a
 * {@code DOUBLE} and {@code ym * x} (VARKA-798), {@code extract(SECOND)} of a timestamp
 * (VARKA-699), and the date, time and interval forms of {@code VarkaTwoLaneForms} with the
 * floating remainders and the other forms of {@code VarkaTwoLaneMathSuite} (VARKA-689), each beside
 * an entry that stays fused, so that the node and its {@code EXPLAIN}
 * remain.
 *
 * <p>On a JVM that is not x86 the flags are ignored and nothing is refused; the session's default
 * is checked false there and the queries are not run.
 */
@VarkaSuite(ownJvm = true,
    jvmFlags = {"-XX:+IgnoreUnrecognizedVMOptions", "-XX:UseAVX=2", "-XX:MaxVectorSize=16"})
public final class VarkaTwoLaneDefault128Suite {

  private static final int ROWS = 20_000;

  /**
   * The start of {@code VarkaDecimalCompiler.TWO_LANE_READ_REASON}, a constant of a class this
   * package cannot see.
   */
  private static final String READ_REASON_START = "a DECIMAL operand of a projection entry";

  /** The columns a Varka filter may hold on this host: dates and ints. */
  private static final Set<String> ADMITTED = Set.of("d", "d2", "i", "i2");

  private static SparkSession varka;
  private static SparkSession off;

  @BeforeAll
  static void start() {
    // An own-JVM class runs its tests in a child JVM, so the parent, which may share a JVM with
    // other suites and their SparkContext, starts no session: one it built would join that
    // context, whose cache serializer is Spark's default, and the Arrow cache check would fail.
    if (!VarkaTwoLaneHostCheck.isX86() || !VarkaChildJvm.inChild()) {
      return;
    }
    off = VarkaArrowSessions.createSession("two-lane-default-off", false, false, "local[2]");
    SparkSession.clearActiveSession();
    SparkSession.clearDefaultSession();
    varka = VarkaArrowSessions.createSession("two-lane-default-on", true, false, "local[2]");
    SparkSession.clearActiveSession();
    SparkSession.clearDefaultSession();
    for (SparkSession session : List.of(off, varka)) {
      session.sql(tableSql()).createOrReplaceTempView("two_lane_default");
      VarkaArrowSessions.cache(session, "two_lane_default");
      // The TIME column's type is behind its flag outside the test harness's own default.
      session.conf().set(SQLConf.TIME_TYPE_ENABLED().key(), "true");
      session.conf().set(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
      session.sql(checksTableSql()).createOrReplaceTempView("two_lane_checks");
      VarkaArrowSessions.cache(session, "two_lane_checks");
      for (String view : List.of("two_lane_forms", "two_lane_forms_nulls")) {
        session.sql(formsTableSql(view.endsWith("nulls"))).createOrReplaceTempView(view);
        VarkaArrowSessions.cache(session, view);
      }
    }
  }

  @AfterAll
  static void stop() {
    if (varka != null) {
      varka.stop();
    }
  }

  /**
   * Dates, longs, ints, doubles, {@code DECIMAL(9, 2)} ({@code p}) and {@code DECIMAL(38, 10)}
   * ({@code w}, whose high words are not the low words' sign) from {@code xxhash64} of the row
   * id with a seed per column, then each column again with {@code n} appended, null one row in
   * ten.
   */
  private static String tableSql() {
    List<String> names = List.of("d", "d2", "l", "l2", "i", "i2", "x", "x2", "p", "p2", "w",
        "w2");
    List<String> values = new ArrayList<>();
    List<String> columns = new ArrayList<>(names);
    for (int seed = 0; seed < names.size(); seed++) {
      String h = "xxhash64(id, " + seed + ")";
      String name = names.get(seed);
      String value = switch (name.charAt(0)) {
        case 'd' -> "date_add(date '2000-01-01', cast(pmod(" + h + ", 20000) as int))";
        case 'i' -> "cast(pmod(" + h + ", 2000000000) as int)";
        case 'x' -> "cast(pmod(" + h + ", 3000000) as double) / 1000000D";
        case 'p' -> "cast(pmod(" + h + ", 1000000000) / 100 as decimal(9, 2))";
        case 'w' -> "cast(cast(" + h + " as decimal(20, 0)) * 1000000 as decimal(38, 10))";
        default -> "pmod(" + h + ", 1000000000000)";
      };
      values.add(value + " as " + name);
      columns.add("case when id % 10 = " + seed % 10 + " then null else " + name + " end as "
          + name + "n");
    }
    return "select " + String.join(", ", columns) + " from (select id, "
        + String.join(", ", values) + " from range(0, " + ROWS + "))";
  }

  /**
   * The checked forms' columns: {@code dt} and {@code dt2} day-time intervals of either sign up to
   * about 24855 days, as the day-time baseline makes them; {@code dts}, an interval inside an hour
   * either way; {@code days}, an int under 100,000; {@code sdays}, the day count a DAY-end interval
   * is built of inside the projection, since Arrow carries every day-time interval as DAY TO
   * SECOND; {@code t}, a {@code TIME} between 01:00 and 22:59:59, so {@code t + dts} stays in
   * the day; {@code ntz}, a {@code TIMESTAMP_NTZ} within 20000 days after 2020; {@code d}, a date
   * between 1970 and 2024; {@code ym}, a year-month interval under a hundred years; {@code x}, a
   * {@code DOUBLE} between 1 and 4, never zero and far inside the int and the interval types; and
   * {@code dtn}, {@code tn}, {@code ntzn}, {@code dn}, {@code daysn}, {@code sdaysn},
   * {@code ymn} and {@code xn}, the same with one row in ten null.
   */
  private static String checksTableSql() {
    return """
        select dt, dt2, dts, days, sdays, t, ntz, d, ym, x,
               case when id %% 10 = 1 then null else dt end as dtn,
               case when id %% 10 = 2 then null else ym end as ymn,
               case when id %% 10 = 4 then null else x end as xn,
               case when id %% 10 = 9 then null else days end as daysn,
               case when id %% 10 = 9 then null else sdays end as sdaysn,
               case when id %% 10 = 3 then null else t end as tn,
               case when id %% 10 = 5 then null else ntz end as ntzn,
               case when id %% 10 = 7 then null else d end as dn
        from (select id,
                     make_dt_interval(0, 0, 0, cast(cast(hash(id, 1) as decimal(18, 6))
                         + pmod(hash(id, 2), 1000000) * 0.000001 as decimal(18, 6))) as dt,
                     make_dt_interval(0, 0, 0, cast(cast(hash(id, 3) as decimal(18, 6))
                         + pmod(hash(id, 4), 1000000) * 0.000001 as decimal(18, 6))) as dt2,
                     make_dt_interval(0, 0, 0,
                         cast(pmod(hash(id, 5), 7200) - 3600 as decimal(18, 6))) as dts,
                     cast(pmod(hash(id, 11), 100000) as int) as days,
                     cast(pmod(hash(id, 11), 30000) as smallint) as sdays,
                     make_time(cast(pmod(hash(id, 6), 22) + 1 as int),
                         cast(pmod(hash(id, 7), 60) as int),
                         cast(pmod(hash(id, 8), 60) as decimal(16, 6))) as t,
                     timestamp_ntz'2020-01-01 00:00:00'
                         + make_dt_interval(cast(pmod(hash(id, 9), 20000) as int), 0, 0, 0)
                         as ntz,
                     date_from_unix_date(cast(pmod(hash(id, 10), 20000) as int)) as d,
                     interval '1' month * cast(pmod(hash(id, 12), 1200) as int) as ym,
                     (pmod(hash(id, 13), 3000000) + 1) / 1000000D + 1.0D as x
              from range(0, %d))""".formatted(ROWS);
  }

  /**
   * The columns {@code VarkaTwoLaneFormsSuite} names its expressions over, each null one row in ten
   * where {@code nulls}. The integers are under 1,000, or 100 for {@code y1}, and not negative, and
   * {@code dt} is under 30,000 seconds either way, so that every cast and sum of the forms fits and
   * none raises.
   */
  private static String formsTableSql(boolean nulls) {
    List<String> names = List.of("d", "d2", "i", "s1", "y1", "l", "x", "f", "t", "t2", "dt", "ym",
        "ntz", "ltzy");
    List<String> columns = new ArrayList<>();
    for (int seed = 0; seed < names.size(); seed++) {
      String name = names.get(seed);
      String h = "pmod(xxhash64(id, " + seed + "), ";
      String value = switch (name) {
        case "d", "d2" -> "date_from_unix_date(cast(" + h + "20000) as int))";
        case "i" -> "cast(" + h + "1000) as int)";
        case "s1" -> "cast(" + h + "1000) as smallint)";
        case "y1" -> "cast(" + h + "100) as tinyint)";
        case "l" -> h + "1000)";
        case "x" -> "cast(" + h + "3000000) as double) / 1000000D + 1.0D";
        case "f" -> "cast(cast(" + h + "3000) as double) / 1000D + 1.0D as float)";
        case "t", "t2" -> "time_from_micros(" + h + "86400000000))";
        case "dt" -> "make_dt_interval(0, 0, 0, cast((" + h
            + "60000000000) - 30000000000) * 0.000001 as decimal(18, 6)))";
        case "ym" -> "make_ym_interval(0, cast(" + h + "1200) as int))";
        case "ntz" -> "timestamp_ntz'2020-01-01 00:00:00' + make_dt_interval(0, 0, 0, cast("
            + h + "100000000000000) * 0.000001 as decimal(18, 6)))";
        default -> "timestamp_micros(1609459200000000 + " + h + "31536000000000))";
      };
      columns.add((nulls ? "case when id % 10 = " + seed % 10 + " then null else " + value + " end"
          : value) + " as " + name);
    }
    return "select " + String.join(", ", columns) + " from range(0, " + ROWS + ")";
  }

  @Test
  @DisplayName("the date, time and interval forms timed slower at two lanes are the row path's at "
      + "the default, named in EXPLAIN, with Spark's answers, and the int sums beside them fuse")
  void timedTemporalFormsDecline() {
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    // The cast of a TIME reads the current date; measuredLongLaneFormsDecline has it.
    List<String> forms = VarkaTwoLaneFormsSuite.timedOverACachedTable().stream()
        .filter(form -> !form.equals("CAST(t AS TIMESTAMP_NTZ)")).toList();
    String zone = SQLConf.SESSION_LOCAL_TIMEZONE().key();
    Option<String> varkaWas = varka.conf().getOption(zone);
    Option<String> offWas = off.conf().getOption(zone);
    // Four of the forms have their guard under ANSI alone.
    String ansi = SQLConf.ANSI_ENABLED().key();
    Option<String> varkaAnsiWas = varka.conf().getOption(ansi);
    Option<String> offAnsiWas = off.conf().getOption(ansi);
    int together = 4;
    try {
      varka.conf().set(zone, "America/Los_Angeles");
      off.conf().set(zone, "America/Los_Angeles");
      varka.conf().set(ansi, "true");
      off.conf().set(ansi, "true");
      for (String view : List.of("two_lane_forms", "two_lane_forms_nulls")) {
        for (int first = 0; first < forms.size(); first += together) {
          var query = new LinkedHashMap<String, String>();
          for (String form : forms.subList(first, Math.min(first + together, forms.size()))) {
            query.put(form, VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON);
          }
          declinesBesideSums(query, view);
        }
      }
    } finally {
      putBack(varka, zone, varkaWas);
      putBack(off, zone, offWas);
      putBack(varka, ansi, varkaAnsiWas);
      putBack(off, ansi, offAnsiWas);
    }
  }

  @Test
  @DisplayName("a remainder of two floating values, factorial, asinh and acosh are the row path's "
      + "at the default, named in EXPLAIN, with Spark's answers, and the int sums beside them fuse")
  void timedMathFormsDecline() {
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    for (String view : List.of("two_lane_forms", "two_lane_forms_nulls")) {
      // No divisor but try_mod's is ever zero; both signs of a dividend, and acosh's below 1 too.
      declinesBesideSums(new LinkedHashMap<>(Map.ofEntries(
          Map.entry("x % (x * 0.3D)", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
          Map.entry("-x % 2.5D", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
          Map.entry("pmod(-x, x * 0.3D)", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
          Map.entry("try_mod(x, x - 1.0D)", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
          Map.entry("f % (f * 0.3F)", VarkaKernelPlan.TWO_LANE_FLOATING_REMAINDER_REASON),
          Map.entry("factorial(i)", VarkaKernelPlan.TWO_LANE_FACTORIAL_REASON),
          Map.entry("asinh(x - 2.0D)", VarkaKernelPlan.TWO_LANE_INVERSE_HYPERBOLIC_REASON),
          Map.entry("acosh(x - 0.5D)", VarkaKernelPlan.TWO_LANE_INVERSE_HYPERBOLIC_REASON))),
          view);
    }
  }

  @Test
  @DisplayName("the logarithms, roundings and casts timed slower are the row path's at the "
      + "default, with Spark's answers, and so is a filter by a FLOAT remainder")
  void timedLogarithmsRoundingsAndCastsDecline() {
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    String ansi = SQLConf.ANSI_ENABLED().key();
    Option<String> varkaWas = varka.conf().getOption(ansi);
    Option<String> offWas = off.conf().getOption(ansi);
    varka.conf().set(ansi, "true");
    off.conf().set(ansi, "true");
    try {
      for (String view : List.of("two_lane_forms", "two_lane_forms_nulls")) {
        declinesBesideSums(new LinkedHashMap<>(Map.ofEntries(
            // Some arguments are outside the domain, for which the answer is null.
            Map.entry("ln(x - 2.0D)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
            Map.entry("log(x, x - 2.0D)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
            Map.entry("log1p(x - 3.0D)", VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON),
            Map.entry("rint(x * 2.0D)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
            Map.entry("bround(x, 2)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
            Map.entry("round(l, -1)", VarkaKernelPlan.TWO_LANE_ROUND_REASON),
            Map.entry("CAST(x AS BOOLEAN)", VarkaKernelPlan.TWO_LANE_BOOLEAN_CAST_REASON),
            Map.entry("CAST(l > 500 AS DOUBLE)", VarkaKernelPlan.TWO_LANE_BOOLEAN_CAST_REASON),
            Map.entry("CAST(l > 500 AS BIGINT)", VarkaKernelPlan.TWO_LANE_BOOLEAN_CAST_REASON),
            Map.entry("CAST(l AS SMALLINT)", VarkaKernelPlan.TWO_LANE_CHECK_REASON),
            Map.entry("CAST(CAST(l AS INT) AS FLOAT)", VarkaKernelPlan.TWO_LANE_CHECK_REASON),
            Map.entry("CAST(x AS TINYINT)", VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON),
            Map.entry("CAST(f AS BIGINT)", VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON))), view);
        check("SELECT i FROM " + view + " WHERE f % (f * 0.3F) > 0.5F", false);
      }
    } finally {
      putBack(varka, ansi, varkaWas);
      putBack(off, ansi, offWas);
    }
  }

  /**
   * Runs {@code forms}, each with the reason it declines with, in one projection over {@code view}
   * beside as many sums that fuse, so that the rule that leaves a residual-heavy projection to
   * Spark keeps the node (VARKA-613).
   */
  private static void declinesBesideSums(Map<String, String> forms, String view) {
    List<String> entries = new ArrayList<>(forms.keySet());
    List<String> reasons = List.copyOf(forms.values());
    for (int k = 1; k <= reasons.size(); k++) {
      entries.add("i + " + k);
    }
    String query = IntStream.range(0, entries.size())
        .mapToObj(k -> entries.get(k) + " AS c" + k)
        .collect(Collectors.joining(", ", "SELECT ", " FROM " + view));
    Dataset<Row> actual = varka.sql(query);
    List<String> got = sorted(actual.collectAsList());
    SparkPlan plan = actual.queryExecution().executedPlan();
    String clue = query + "\n" + plan.treeString();
    assertEquals(sorted(off.sql(query).collectAsList()), got, clue);
    List<SparkPlan> projections = new ArrayList<>();
    collectProjections(plan, projections);
    assertEquals(1, projections.size(), clue);
    SparkPlan node = projections.get(0);
    PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
        ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
        .orElseThrow(() -> new AssertionError("no classification: " + clue));
    assertEquals(IntStream.range(0, reasons.size()).boxed().collect(Collectors.toSet()),
        partial.declines().keySet(), clue);
    String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
    partial.declines().forEach((at, d) -> {
      assertEquals(reasons.get(at), d.reason(), clue);
      assertTrue(explained.contains(d.reason()), explained);
    });
    SQLMetric batches = node.metrics().get("numVarkaBatches").get();
    assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
  }

  @Test
  @DisplayName("date_trunc to a day is the row path's in a zone of one offset, with its answers")
  void dayCutDeclines() {
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    String query = "SELECT date_trunc('DAY', CAST(ntz AS TIMESTAMP)) AS a, i + 1 AS b, i + 2 AS c "
        + "FROM two_lane_forms_nulls";
    String zone = SQLConf.SESSION_LOCAL_TIMEZONE().key();
    Option<String> varkaWas = varka.conf().getOption(zone);
    Option<String> offWas = off.conf().getOption(zone);
    try {
      for (String id : List.of("UTC", "+01:00")) {
        varka.conf().set(zone, id);
        off.conf().set(zone, id);
        Dataset<Row> actual = varka.sql(query);
        assertEquals(sorted(off.sql(query).collectAsList()), sorted(actual.collectAsList()), id);
        String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
        assertTrue(explained.contains("date_trunc to a day in a time zone of one offset"), id);
      }
    } finally {
      putBack(varka, zone, varkaWas);
      putBack(off, zone, offWas);
    }
  }

  @Test
  @DisplayName("the session's default is the host's: the refusal on x86 at 128 bits")
  void sessionDefault() {
    VarkaTwoLaneHostCheck.check(0, true);
  }

  @Test
  @DisplayName("long and DOUBLE filters are the row filter's at the default, with Varka's answers")
  void sixtyFourBitFiltersDecline() {
    for (String n : List.of("", "n")) {
      check("SELECT l" + n + " FROM two_lane_default WHERE l" + n + " < l2" + n, false);
      check("SELECT x" + n + " FROM two_lane_default WHERE x" + n + " < x2" + n, false);
      check("SELECT x" + n + " FROM two_lane_default WHERE x" + n + " > 1.5D", false);
      check("SELECT x" + n + " FROM two_lane_default WHERE x" + n + " > 1.5D AND l" + n
          + " > l2" + n, false);
    }
  }

  @Test
  @DisplayName("a date or int conjunct beside them keeps its kernel, and the tasks agree")
  void otherConjunctsFuse() {
    for (String n : List.of("", "n")) {
      check("SELECT i" + n + " FROM two_lane_default WHERE i" + n + " < i2" + n, true);
      // `i < l` compares on the long lane and is the row filter's; the `isnotnull(i)` Spark
      // infers beside it would be an int kernel of its own (m8/VARKA-503.md 9), but an
      // IS NOT NULL alone beside a residual is not worth one, so the filter stays whole on the
      // row path (VARKA-598).
      check("SELECT l" + n + " FROM two_lane_default WHERE i" + n + " < l" + n, false);
      check("SELECT d" + n + " FROM two_lane_default WHERE d" + n + " < d2" + n + " AND l" + n
          + " < l2" + n, true);
      check("SELECT d" + n + " FROM two_lane_default WHERE d" + n + " < d2" + n + " AND x" + n
          + " > 1.5D", true);
    }
  }

  @Test
  @DisplayName("a decimal comparison as a value is the row path's at the default, a long one "
      + "fused beside it, and the tasks agree")
  void decimalValuesDecline() {
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    for (String n : List.of("", "n")) {
      String query = "SELECT p" + n + " < p2" + n + " AS a, w" + n + " < w2" + n + " AS b, l" + n
          + " < l2" + n + " AS c, l" + n + " <= l2" + n + " AS d FROM two_lane_default";
      Dataset<Row> actual = varka.sql(query);
      List<String> got = sorted(actual.collectAsList());
      SparkPlan plan = actual.queryExecution().executedPlan();
      String clue = query + "\n" + plan.treeString();
      assertEquals(sorted(off.sql(query).collectAsList()), got, clue);
      List<SparkPlan> projections = new ArrayList<>();
      collectProjections(plan, projections);
      assertEquals(1, projections.size(), clue);
      SparkPlan node = projections.get(0);
      PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
          ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
          .orElseThrow(() -> new AssertionError("no classification: " + clue));
      // The two decimal entries are the row path's, with the reason; the two long ones are
      // fused, so the rule that leaves a residual-heavy projection to Spark keeps this one.
      assertEquals(Set.of(0, 1), partial.declines().keySet(), clue);
      for (VarkaDecline d : partial.declines().values()) {
        assertTrue(d.reason().startsWith(READ_REASON_START), d.reason() + "\n" + clue);
      }
      assertTrue(partial.specs().get(2) instanceof VarkaOutputSpec.FusedOutput, clue);
      // A task's compile, under the settings the plan carried: the evaluator the node builds in
      // a task declines the same entries, and the kernels served the batches.
      VarkaSessionEmit emit = node instanceof VarkaProjectExec p ? p.sessionEmit()
          : ((VarkaColumnarToRowExec) node).sessionEmit();
      Seq<NamedExpression> list = node instanceof VarkaProjectExec p ? p.projectList()
          : ((VarkaColumnarToRowExec) node).projectList();
      var task = new VarkaKernelEvaluator(list, node.children().head().output(), false,
          "two-lane-default", Option.empty(), VarkaExecMetrics.NONE, emit, false, false);
      assertEquals(partial.declines().keySet(),
          task.partialPlan().orElseThrow().declines().keySet(), clue);
      SQLMetric batches = node.metrics().get("numVarkaBatches").get();
      assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
    }
  }

  @Test
  @DisplayName("a projection entry that reads a decimal column is the row path's at the default, "
      + "and the fused entries beside it keep the node")
  void decimalProjectionEntriesDecline() {
    // VARKA-597: every decimal value declines through the decimal readers, beside the long-lane
    // values that read none, and the tasks' compile declines the same positions.
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    for (String n : List.of("", "n")) {
      String query = "SELECT p" + n + " + p2" + n + " AS a, CASE WHEN p" + n + " < p2" + n
          + " THEN p" + n + " ELSE p2" + n + " END AS b, CAST(p" + n + " < p2" + n
          + " AS INT) AS c, IF(w" + n + " < w2" + n + ", l" + n + ", l2" + n + ") AS d, "
          + "greatest(l" + n + ", 5) AS e, least(l" + n + ", l2" + n + ") AS f, greatest(l" + n
          + ", l2" + n + ") AS g, CASE WHEN l" + n + " < l2" + n + " THEN l" + n + " ELSE l2" + n
          + " END AS h, i" + n + " + 1 AS k FROM two_lane_default";
      Dataset<Row> actual = varka.sql(query);
      List<String> got = sorted(actual.collectAsList());
      SparkPlan plan = actual.queryExecution().executedPlan();
      String clue = query + "\n" + plan.treeString();
      assertEquals(sorted(off.sql(query).collectAsList()), got, clue);
      List<SparkPlan> projections = new ArrayList<>();
      collectProjections(plan, projections);
      assertEquals(1, projections.size(), clue);
      SparkPlan node = projections.get(0);
      PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
          ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
          .orElseThrow(() -> new AssertionError("no classification: " + clue));
      // The four entries that read a decimal column are the row path's, with the readers' reason;
      // the five that read none are fused, so the rule that leaves a residual-heavy projection
      // to Spark keeps this one (VARKA-613).
      assertEquals(Set.of(0, 1, 2, 3), partial.declines().keySet(), clue);
      for (VarkaDecline d : partial.declines().values()) {
        assertTrue(d.reason().startsWith(READ_REASON_START), d.reason() + "\n" + clue);
      }
      // The five that read no decimal are fused, in the long lane's kernel or, for the int
      // sum, a kernel of its own, so the rule that leaves a residual-heavy projection to Spark
      // keeps this one.
      for (int fused = 4; fused < 9; fused++) {
        var spec = partial.specs().get(fused);
        assertTrue(spec instanceof VarkaOutputSpec.FusedOutput
            || spec instanceof VarkaOutputSpec.KernelOutput, spec + "\n" + clue);
      }
      // A task's compile, under the settings the plan carried: the evaluator the node builds in
      // a task declines the same entries, and the kernels served the batches.
      VarkaSessionEmit emit = node instanceof VarkaProjectExec p ? p.sessionEmit()
          : ((VarkaColumnarToRowExec) node).sessionEmit();
      Seq<NamedExpression> list = node instanceof VarkaProjectExec p ? p.projectList()
          : ((VarkaColumnarToRowExec) node).projectList();
      var task = new VarkaKernelEvaluator(list, node.children().head().output(), false,
          "two-lane-default", Option.empty(), VarkaExecMetrics.NONE, emit, false, false);
      assertEquals(partial.declines().keySet(),
          task.partialPlan().orElseThrow().declines().keySet(), clue);
      SQLMetric batches = node.metrics().get("numVarkaBatches").get();
      assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
    }
  }

  @Test
  @DisplayName("the day-time interval arms and the TIME sum measured slower at two lanes are the "
      + "row path's at the default, and the TIMESTAMP_NTZ sum and the choices fuse beside them")
  void longLaneChecksDecline() {
    // The checked day-time arms ran slower than the row path at two lanes (VARKA-612), so they
    // decline, and so does the TIME sum (VARKA-689); TIMESTAMP_NTZ's, whose row path is dearer,
    // keeps fusing, as do the blends and the int sum beside them. Four fused entries against the
    // four declined ones keep the node under the rule that leaves a residual-heavy projection to
    // Spark (VARKA-613).
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    for (String n : List.of("", "n")) {
      String dt = "dt" + n;
      String query = "SELECT " + dt + " + dt2 AS a, abs(" + dt + ") AS b, " + dt + " * 3 AS c, t"
          + n + " + dts AS e, ntz" + n + " + dt AS f, CASE WHEN " + dt + " > dt2 THEN " + dt
          + " ELSE dt2 END AS g, CASE WHEN " + dt + " < dt2 THEN " + dt + " ELSE dt2 END AS h, "
          + "ntz" + n + " - dt AS k FROM two_lane_checks";
      Dataset<Row> actual = varka.sql(query);
      List<String> got = sorted(actual.collectAsList());
      SparkPlan plan = actual.queryExecution().executedPlan();
      String clue = query + "\n" + plan.treeString();
      assertEquals(sorted(off.sql(query).collectAsList()), got, clue);
      List<SparkPlan> projections = new ArrayList<>();
      collectProjections(plan, projections);
      assertEquals(1, projections.size(), clue);
      SparkPlan node = projections.get(0);
      PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
          ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
          .orElseThrow(() -> new AssertionError("no classification: " + clue));
      assertEquals(Set.of(0, 1, 2, 3), partial.declines().keySet(), clue);
      partial.declines().forEach((at, d) -> assertEquals(at == 3
          ? VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON : VarkaKernelPlan.TWO_LANE_CHECK_REASON,
          d.reason(), clue));
      for (int fused = 4; fused < 8; fused++) {
        assertTrue(partial.specs().get(fused) instanceof VarkaOutputSpec.FusedOutput, clue);
      }
      String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
      assertTrue(explained.contains(VarkaKernelPlan.TWO_LANE_CHECK_REASON), explained);
      SQLMetric batches = node.metrics().get("numVarkaBatches").get();
      assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
    }
  }

  @Test
  @DisplayName("a day-time quotient that divides twice, make_timestamp_ntz over a date column and "
      + "CAST(time AS TIMESTAMP_NTZ) are the row path's at the default")
  void measuredLongLaneFormsDecline() {
    // The 128-bit run measured dt / 24 and make_timestamp_ntz(d, tm) over a date column slower
    // than the row path (VARKA-710), so they decline, and dt / 1.5 with dt / 24, its reciprocal
    // 2 / 3 dividing twice too; dt / 2, dt * 1.5, a
    // blend and a TIME difference fuse beside them, and four fused entries against three declined
    // keep the node under the rule that leaves a residual-heavy projection to Spark (VARKA-613).
    // The cast with the query's date, a literal, declines by the forms of VARKA-689.
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    for (String n : List.of("", "n")) {
      String query = "SELECT dt" + n + " / 24 AS a, make_timestamp_ntz(d" + n + ", t" + n
          + ") AS b, dt" + n + " / 1.5 AS c, dt" + n + " / 2 AS e, dt" + n + " * 1.5 AS f, "
          + "CASE WHEN dt" + n + " > dt2 THEN dt" + n + " ELSE dt2 END AS g, t" + n
          + " - TIME'00:30:00' AS h FROM two_lane_checks";
      Dataset<Row> actual = varka.sql(query);
      List<String> got = sorted(actual.collectAsList());
      SparkPlan plan = actual.queryExecution().executedPlan();
      String clue = query + "\n" + plan.treeString();
      assertEquals(sorted(off.sql(query).collectAsList()), got, clue);
      List<SparkPlan> projections = new ArrayList<>();
      collectProjections(plan, projections);
      assertEquals(1, projections.size(), clue);
      SparkPlan node = projections.get(0);
      PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
          ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
          .orElseThrow(() -> new AssertionError("no classification: " + clue));
      assertEquals(Set.of(0, 1, 2), partial.declines().keySet(), clue);
      assertEquals(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON,
          partial.declines().get(0).reason(), clue);
      assertEquals(VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON,
          partial.declines().get(1).reason(), clue);
      assertEquals(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON,
          partial.declines().get(2).reason(), clue);
      for (int fused = 3; fused <= 6; fused++) {
        assertTrue(partial.specs().get(fused) instanceof VarkaOutputSpec.FusedOutput, clue);
      }
      String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
      assertTrue(explained.contains(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON), explained);
      assertTrue(explained.contains(VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON), explained);
      SQLMetric batches = node.metrics().get("numVarkaBatches").get();
      assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);

      // The cast is collected on the Varka session only: its answer reads the current date, so
      // two sessions' answers can differ over a midnight.
      String cast = "SELECT CAST(t" + n + " AS TIMESTAMP_NTZ) AS a, hour(t" + n + ") AS b, "
          + "CASE WHEN dt" + n + " > dt2 THEN dt" + n + " ELSE dt2 END AS c "
          + "FROM two_lane_checks";
      Dataset<Row> casted = varka.sql(cast);
      casted.collectAsList();
      SparkPlan castPlan = casted.queryExecution().executedPlan();
      String castClue = cast + "\n" + castPlan.treeString();
      List<SparkPlan> castNodes = new ArrayList<>();
      collectProjections(castPlan, castNodes);
      assertEquals(1, castNodes.size(), castClue);
      SparkPlan castNode = castNodes.get(0);
      PartialVarkaProjection castPartial = (castNode instanceof VarkaProjectExec p
          ? p.classification() : ((VarkaColumnarToRowExec) castNode).classification())
          .orElseThrow(() -> new AssertionError("no classification: " + castClue));
      assertEquals(Set.of(0), castPartial.declines().keySet(), castClue);
      assertEquals(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON,
          castPartial.declines().get(0).reason(), castClue);
      assertTrue(castNode.metrics().get("numVarkaBatches").get().value() > 0, castClue);
      String castExplained = casted.queryExecution().explainString(FormattedMode$.MODULE$);
      assertTrue(!castExplained.contains(VarkaKernelPlan.TWO_LANE_DAY_TIME_DIVIDE_REASON)
          && !castExplained.contains(VarkaKernelPlan.TWO_LANE_NTZ_MAKE_REASON), castExplained);
    }
  }

  @Test
  @DisplayName("a truncating NTZ-to-TIME cast declines at the default, its untruncated forms "
      + "fuse")
  void truncatingNtzTimeCastDeclines() {
    // The 128-bit run measured CAST(ntz AS TIME(3)) slower than the row path: the truncation
    // adds a second long constant division (VARKA-709). It declines, and CAST(ntz AS TIME) and
    // CAST(ntz AS TIME(6)) - one floor division, which measured a win there - fuse beside it.
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    for (String n : List.of("", "n")) {
      String query = "SELECT CAST(ntz" + n + " AS TIME(3)) AS a, CAST(ntz" + n
          + " AS TIME) AS b, CAST(ntz" + n + " AS TIME(6)) AS c FROM two_lane_checks";
      Dataset<Row> actual = varka.sql(query);
      List<String> got = sorted(actual.collectAsList());
      assertEquals(sorted(off.sql(query).collectAsList()), got, query);
      SparkPlan plan = actual.queryExecution().executedPlan();
      String clue = query + "\n" + plan.treeString();
      List<SparkPlan> projections = new ArrayList<>();
      collectProjections(plan, projections);
      assertEquals(1, projections.size(), clue);
      SparkPlan node = projections.get(0);
      PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
          ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
          .orElseThrow(() -> new AssertionError("no classification: " + clue));
      assertEquals(Set.of(0), partial.declines().keySet(), clue);
      assertEquals(VarkaKernelPlan.TWO_LANE_NTZ_TIME_TRUNCATE_REASON,
          partial.declines().get(0).reason(), clue);
      for (int fused = 1; fused <= 2; fused++) {
        assertTrue(partial.specs().get(fused) instanceof VarkaOutputSpec.FusedOutput, clue);
      }
      String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
      assertTrue(explained.contains(VarkaKernelPlan.TWO_LANE_NTZ_TIME_TRUNCATE_REASON),
          explained);
      SQLMetric batches = node.metrics().get("numVarkaBatches").get();
      assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
    }
  }

  @Test
  @DisplayName("extract(SECOND) of a timestamp of either precision is the row path's at the "
      + "default, and hour, minute and second of a timestamp and of a TIME beside it fuse")
  void fractionDeclines() {
    // The fraction is stored as a decimal, by rearranges that C2 does not lower at this width; the
    // others are ints, fractions of a turn (VARKA-879) but for hour(t), whose division has no mask
    // here (VARKA-699).
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    for (String n : List.of("", "n")) {
      String ntz = "ntz" + n;
      String ts = "CAST(ntz" + n + " AS TIMESTAMP)";
      String t = "t" + n;
      String query = "SELECT extract(SECOND FROM " + ntz + ") AS a, extract(SECOND FROM " + ts
          + ") AS b, hour(" + ntz + ") AS c, minute(" + ntz + ") AS d, second(" + ntz
          + ") AS e, hour(" + t + ") AS f, minute(" + t + ") AS g, second(" + t
          + ") AS h, extract(SECOND FROM CAST(" + ntz + " AS TIMESTAMP_NTZ(9))) AS i, "
          + "extract(SECOND FROM CAST(" + ts + " AS TIMESTAMP_LTZ(9))) AS j FROM two_lane_checks";
      Dataset<Row> actual = varka.sql(query);
      List<String> got = sorted(actual.collectAsList());
      assertEquals(sorted(off.sql(query).collectAsList()), got, query);
      SparkPlan plan = actual.queryExecution().executedPlan();
      String clue = query + "\n" + plan.treeString();
      List<SparkPlan> projections = new ArrayList<>();
      collectProjections(plan, projections);
      assertEquals(1, projections.size(), clue);
      SparkPlan node = projections.get(0);
      PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
          ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
          .orElseThrow(() -> new AssertionError("no classification: " + clue));
      assertEquals(Set.of(0, 1, 8, 9), partial.declines().keySet(), clue);
      for (int declined : partial.declines().keySet()) {
        assertEquals(VarkaKernelPlan.TWO_LANE_FRACTION_REASON,
            partial.declines().get(declined).reason(), clue);
      }
      // In one kernel or in several.
      for (int fused = 2; fused < 8; fused++) {
        assertTrue(partial.specs().get(fused) instanceof VarkaOutputSpec.FusedOutput
            || partial.specs().get(fused) instanceof VarkaOutputSpec.KernelOutput, clue);
      }
      String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
      assertTrue(explained.contains(VarkaKernelPlan.TWO_LANE_FRACTION_REASON), explained);
      SQLMetric batches = node.metrics().get("numVarkaBatches").get();
      assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
    }
  }

  @Test
  @DisplayName("a day-time interval cast to BIGINT declines at a sub-day end field at the "
      + "default, the DAY end fuses")
  void dayTimeCastDeclines() {
    // The 128-bit run measured CAST(dt AS BIGINT) over a DAY TO SECOND interval slower than the
    // row path: the sub-day form guards its dividend to 2^52 microseconds on the long lane, and
    // C2 does not lower that mask at two lanes (VARKA-729). The DAY end divides exactly with no
    // guard, which measured a win there, so it fuses beside it. Its interval is built of a
    // SMALLINT, whose days no guard checks; of an INT it would decline for that guard (VARKA-689).
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    for (String n : List.of("", "n")) {
      String dt = "n".equals(n) ? "dtn" : "dt";
      String days = "n".equals(n) ? "sdaysn" : "sdays";
      // The DAY-end twin is built inside the projection: an INTERVAL DAY column would be cached
      // as DAY TO SECOND, since Arrow carries every day-time interval so.
      String query = "SELECT CAST(" + dt + " AS BIGINT) AS a, CAST(CAST(" + days
          + " AS INTERVAL DAY) AS BIGINT) AS b FROM two_lane_checks";
      Dataset<Row> actual = varka.sql(query);
      List<String> got = sorted(actual.collectAsList());
      assertEquals(sorted(off.sql(query).collectAsList()), got, query);
      SparkPlan plan = actual.queryExecution().executedPlan();
      String clue = query + "\n" + plan.treeString();
      List<SparkPlan> projections = new ArrayList<>();
      collectProjections(plan, projections);
      assertEquals(1, projections.size(), clue);
      SparkPlan node = projections.get(0);
      PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
          ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
          .orElseThrow(() -> new AssertionError("no classification: " + clue));
      assertEquals(Set.of(0), partial.declines().keySet(), clue);
      assertEquals(VarkaKernelPlan.TWO_LANE_DAY_TIME_CAST_REASON,
          partial.declines().get(0).reason(), clue);
      assertTrue(partial.specs().get(1) instanceof VarkaOutputSpec.FusedOutput, clue);
      String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
      assertTrue(explained.contains(VarkaKernelPlan.TWO_LANE_DAY_TIME_CAST_REASON), explained);
      SQLMetric batches = node.metrics().get("numVarkaBatches").get();
      assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
    }
  }

  @Test
  @DisplayName("a double cast to BIGINT fuses at the default at two long lanes in LEGACY and "
      + "TRY, declines in ANSI (0.78 times the row path), and answers Spark's")
  void doubleToBigintFuses() {
    // The default form at two long lanes is the scalar lanes (VARKA-796), which the plan admits
    // at the level a session resolves here, where D2L is no instruction: the cast is a Varka
    // kernel's and no refusal names it. Where the host resolves level 3 one conversion does it,
    // and the plan is the same. LEGACY saturates the doubles past the long and sends NaN to 0,
    // TRY nulls them, and ANSI casts what stays inside, since Spark's raises past it.
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    String ansiKey = SQLConf.ANSI_ENABLED().key();
    String before = varka.conf().get(ansiKey);
    try {
      for (String n : List.of("", "n")) {
        String x = "x" + n;
        // Saturated past the long, an infinity either way, and NaN where x is 0.
        String legacy = "CAST(" + x + " * 6.0E18D - 6.0E18D AS BIGINT) AS a, CAST(" + x
            + " * double('Infinity') AS BIGINT) AS b, CAST(" + x
            + " * -double('Infinity') AS BIGINT) AS c, try_cast(" + x
            + " * 8.0E18D AS BIGINT) AS e";
        for (boolean ansi : new boolean[] {false, true}) {
          for (SparkSession session : List.of(off, varka)) {
            session.conf().set(ansiKey, Boolean.toString(ansi));
          }
          String query = ansi
              ? "SELECT CAST((" + x + " - 1.5D) * 1.0E18D AS BIGINT) AS a, -" + x + " AS d FROM "
                + "two_lane_default"
              : "SELECT " + legacy + " FROM two_lane_default";
          Dataset<Row> actual = varka.sql(query);
          List<String> got = sorted(actual.collectAsList());
          assertEquals(sorted(off.sql(query).collectAsList()), got, query);
          SparkPlan plan = actual.queryExecution().executedPlan();
          String clue = query + "\n" + plan.treeString();
          List<SparkPlan> projections = new ArrayList<>();
          collectProjections(plan, projections);
          assertEquals(1, projections.size(), clue);
          SparkPlan node = projections.get(0);
          PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
              ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
              .orElseThrow(() -> new AssertionError("no classification: " + clue));
          assertEquals(ansi ? Set.of(0) : Set.of(), partial.declines().keySet(), clue);
          String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
          assertTrue(!explained.contains("at an unknown emit level"), explained);
          SQLMetric batches = node.metrics().get("numVarkaBatches").get();
          assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
        }
      }
    } finally {
      for (SparkSession session : List.of(off, varka)) {
        session.conf().set(ansiKey, before);
      }
    }
  }

  @Test
  @DisplayName("signum, the ANSI cast of a DOUBLE to INT and ym * x are the row path's at the "
      + "default, the arithmetic beside them fuses")
  void doubleLaneMaskFormsDecline() {
    // The 128-bit run measured each of these slower than the row path or no faster: signum at 0.2
    // times, the ANSI cast to INT at 0.97 and 0.66 and ym * x at 0.69 and 0.58. Each is built
    // from double-lane masks, which C2 does not lower at two 64-bit lanes (VARKA-798). The plain
    // double arithmetic beside them has no mask and stays fused. dt / x and dt * x are not
    // here: this host's default level declines their long conversions whatever the refusal
    // says; only at emit level 3 does the refusal decline them (VarkaExpressionCompilerSuite).
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    String ansi = SQLConf.ANSI_ENABLED().key();
    // The ANSI cast is the query's own mode, so both sessions are set to it, and put back.
    Option<String> varkaWas = varka.conf().getOption(ansi);
    Option<String> offWas = off.conf().getOption(ansi);
    varka.conf().set(ansi, "true");
    off.conf().set(ansi, "true");
    try {
      for (String n : List.of("", "n")) {
        String x = "x" + n;
        String query = "SELECT signum(" + x + ") AS a, ym" + n + " * " + x + " AS b, CAST(" + x
            + " AS INT) AS c, " + x + " * 2.0D AS d, -" + x + " AS e, abs(" + x + ") AS f, " + x
            + " + 1.0D AS g, " + x + " / 3.0D AS h, sqrt(" + x + ") AS i FROM two_lane_checks";
        Dataset<Row> actual = varka.sql(query);
        List<String> got = sorted(actual.collectAsList());
        assertEquals(sorted(off.sql(query).collectAsList()), got, query);
        SparkPlan plan = actual.queryExecution().executedPlan();
        String clue = query + "\n" + plan.treeString();
        List<SparkPlan> projections = new ArrayList<>();
        collectProjections(plan, projections);
        assertEquals(1, projections.size(), clue);
        SparkPlan node = projections.get(0);
        PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
            ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
            .orElseThrow(() -> new AssertionError("no classification: " + clue));
        assertEquals(Set.of(0, 1, 2), partial.declines().keySet(), clue);
        assertEquals(VarkaKernelPlan.TWO_LANE_SIGNUM_REASON,
            partial.declines().get(0).reason(), clue);
        for (int declined = 1; declined <= 2; declined++) {
          assertEquals(VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON,
              partial.declines().get(declined).reason(), clue);
        }
        for (int fused = 3; fused <= 8; fused++) {
          assertTrue(partial.specs().get(fused) instanceof VarkaOutputSpec.FusedOutput, clue);
        }
        String explained = actual.queryExecution().explainString(FormattedMode$.MODULE$);
        assertTrue(explained.contains(VarkaKernelPlan.TWO_LANE_SIGNUM_REASON), explained);
        assertTrue(explained.contains(VarkaKernelPlan.TWO_LANE_FLOATING_GUARD_REASON), explained);
        SQLMetric batches = node.metrics().get("numVarkaBatches").get();
        assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
      }
    } finally {
      putBack(varka, ansi, varkaWas);
      putBack(off, ansi, offWas);
    }
  }

  @Test
  @DisplayName("floor and ceil of a DOUBLE to BIGINT are the row path's at the default in both "
      + "modes, floor of an INT and the arithmetic beside them fuse")
  void floorAndCeilOfDoubleDecline() {
    // The 128-bit baseline read them at 0.8 and 0.9 times the row path under LEGACY and 0.2 under
    // ANSI, and floor of an INT at 4.4 times and more (VARKA-796): the rounding and the ANSI
    // range guard are double-lane masks, which C2 does not lower at two 64-bit lanes.
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    String ansi = SQLConf.ANSI_ENABLED().key();
    Option<String> varkaWas = varka.conf().getOption(ansi);
    Option<String> offWas = off.conf().getOption(ansi);
    try {
      for (String mode : List.of("false", "true")) {
        varka.conf().set(ansi, mode);
        off.conf().set(ansi, mode);
        for (String n : List.of("", "n")) {
          String x = "x" + n;
          String query = "SELECT floor(" + x + ") AS a, ceil(" + x + ") AS b, floor(days" + n
              + ") AS c, " + x + " * 2.0D AS d FROM two_lane_checks";
          String clue = "ansi=" + mode + ": " + query;
          Dataset<Row> actual = varka.sql(query);
          assertEquals(sorted(off.sql(query).collectAsList()), sorted(actual.collectAsList()),
              clue);
          SparkPlan plan = actual.queryExecution().executedPlan();
          List<SparkPlan> projections = new ArrayList<>();
          collectProjections(plan, projections);
          assertEquals(1, projections.size(), clue + "\n" + plan.treeString());
          SparkPlan node = projections.get(0);
          PartialVarkaProjection partial = (node instanceof VarkaProjectExec p
              ? p.classification() : ((VarkaColumnarToRowExec) node).classification())
              .orElseThrow(() -> new AssertionError("no classification: " + clue));
          assertEquals(Set.of(0, 1), partial.declines().keySet(), clue);
          for (int declined = 0; declined <= 1; declined++) {
            assertEquals(VarkaKernelPlan.TWO_LANE_FLOOR_CEIL_REASON,
                partial.declines().get(declined).reason(), clue);
          }
          for (int fused = 2; fused <= 3; fused++) {
            assertTrue(partial.specs().get(fused) instanceof VarkaOutputSpec.FusedOutput, clue);
          }
        }
      }
    } finally {
      putBack(varka, ansi, varkaWas);
      putBack(off, ansi, offWas);
    }
  }

  /** Sets {@code key} on {@code session} to {@code was}, or unsets it where it had no value. */
  private static void putBack(SparkSession session, String key, Option<String> was) {
    if (was.isDefined()) {
      session.conf().set(key, was.get());
    } else {
      session.conf().unset(key);
    }
  }

  private static void collectProjections(SparkPlan plan, List<SparkPlan> out) {
    if (plan instanceof VarkaProjectExec || plan instanceof VarkaColumnarToRowExec) {
      out.add(plan);
    }
    for (SparkPlan child : CollectionConverters.asJava(plan.children())) {
      collectProjections(child, out);
    }
  }

  /**
   * Runs {@code query} in both sessions and checks the Varka session's plan: a Varka filter
   * exactly when {@code fuses}, holding only date and int conjuncts, classified alike by the
   * driver and the tasks; and the answers, against Varka off.
   */
  private static void check(String query, boolean fuses) {
    assumeTrue(varka != null, "not x86: the refusal does not apply");
    Dataset<Row> actual = varka.sql(query);
    List<String> got = sorted(actual.collectAsList());
    List<String> expected = sorted(off.sql(query).collectAsList());
    SparkPlan plan = actual.queryExecution().executedPlan();
    String clue = query + "\n" + plan.treeString();
    assertEquals(expected, got, clue);
    List<VarkaFilterExecBase> filters = new ArrayList<>();
    collect(plan, filters);
    assertEquals(fuses, !filters.isEmpty(), clue);
    for (VarkaFilterExecBase filter : filters) {
      assertTrue(filter.sessionEmit().declineTwoLaneConditions(), clue);
      for (Expression conjunct : conjuncts(filter.condition())) {
        for (Attribute a : CollectionConverters.asJava(conjunct.references().toSeq())) {
          assertTrue(ADMITTED.contains(a.name().replaceAll("n$", "")),
              "a conjunct over " + a.name() + " is a Varka filter's: " + clue);
        }
      }
      // The driver's compile of the node's condition, as the tasks compile it.
      assertTrue(filter.classification().isPresent(), clue);
      assertTrue(filter.classification().get().residualConjuncts().isEmpty(), clue);
      // The tasks' compile: an evaluator whose compile left a conjunct out serves no batch.
      SQLMetric batches = ((SparkPlan) filter).metrics().get("numVarkaBatches").get();
      assertTrue(batches.value() > 0, "the kernels served no batch: " + clue);
    }
  }

  private static void collect(SparkPlan plan, List<VarkaFilterExecBase> out) {
    if (plan instanceof VarkaFilterExecBase filter) {
      out.add(filter);
    }
    for (SparkPlan child : CollectionConverters.asJava(plan.children())) {
      collect(child, out);
    }
  }

  private static List<Expression> conjuncts(Expression condition) {
    if (condition instanceof And and) {
      List<Expression> out = new ArrayList<>(conjuncts(and.left()));
      out.addAll(conjuncts(and.right()));
      return out;
    }
    return List.of(condition);
  }

  private static List<String> sorted(List<Row> rows) {
    return rows.stream().map(Row::toString).sorted().toList();
  }
}
