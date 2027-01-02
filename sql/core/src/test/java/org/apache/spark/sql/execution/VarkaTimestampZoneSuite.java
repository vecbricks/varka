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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.TemporalAdjusters;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Stream;

import org.apache.arrow.vector.BaseFixedWidthVector;
import org.apache.arrow.vector.BitVectorHelper;
import org.apache.arrow.vector.DateDayVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.TimeNanoVector;
import org.apache.arrow.vector.TimeStampMicroTZVector;
import org.apache.arrow.vector.TimeStampMicroVector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.InternalRow;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.InterpretedUnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.ZoneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLocalLineKernels;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLocalLineKernels.ZoneYear;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLadder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneLadderSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneTable;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Batch;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Consumer;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Options;
import org.apache.spark.sql.execution.VarkaExpressionHarness.Outcome;
import org.apache.spark.sql.execution.columnar.VarkaCacheBatches;
import org.apache.spark.sql.execution.varka.VarkaBatchDeclined;
import org.apache.spark.sql.execution.varka.VarkaKernelRunner;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.util.ArrowUtils;
import org.apache.spark.sql.vectorized.ArrowColumnVector;
import org.apache.spark.sql.vectorized.ColumnVector;
import org.apache.spark.sql.vectorized.ColumnarBatch;
import org.apache.spark.unsafe.types.UTF8String;

/**
 * {@code hour}, {@code minute}, {@code second} and the date of a {@code TIMESTAMP} in the session
 * time zone, the calendar fields of that date, its casts to {@code TIMESTAMP_NTZ} and {@code TIME},
 * the casts of a {@code TIMESTAMP_NTZ} and a {@code
 * DATE} to {@code TIMESTAMP}, a {@code TIMESTAMP} plus an interval or a count of units, a literal
 * or a column, the difference of two, {@code date_trunc}, {@code time_bucket}, and {@code
 * from_utc_timestamp}, {@code to_utc_timestamp} and {@code convert_timezone} in literal zones, each
 * kernel held to Spark's own expression, interpreted and generated ({@link
 * VarkaExpressionHarness}), across the changes of each zone's offset. The changes are read from
 * {@code java.time}, never typed, and say which batches a kernel must serve: those that span no
 * more changes than its form has steps, or that lie inside its tables. Every other batch must be
 * declined whole, by name.
 */
@VarkaSuite
public final class VarkaTimestampZoneSuite {

  private static final String LOS_ANGELES = "America/Los_Angeles";

  private static final String FIELDS =
      "SELECT hour(ts) AS h, minute(ts) AS m, second(ts) AS s FROM t";

  private static final String CALENDAR_FIELDS =
      "SELECT year(ts) AS y, quarter(ts) AS q, month(ts) AS m, day(ts) AS d FROM t";

  private static final long SECOND = 1_000_000L;
  private static final long MINUTE = 60 * SECOND;
  private static final long HOUR = 60 * MINUTE;
  private static final long DAY = 24 * HOUR;

  /** A zone, and the instants of a year or so in it, from the start of a day in UTC to another. */
  private record Window(String zone, long from, long to) {
    Window(String zone, String from, String to) {
      this(zone, LocalDate.parse(from).toEpochDay() * DAY, LocalDate.parse(to).toEpochDay() * DAY);
    }
  }

  private static final List<Window> WINDOWS = List.of(
      new Window("UTC", "2021-01-01", "2022-01-01"),
      new Window("+01:00", "2021-01-01", "2022-01-01"),
      new Window(LOS_ANGELES, "2021-01-01", "2022-01-01"),
      // Three changes, one more than the default form follows.
      new Window(LOS_ANGELES, "2021-01-01", "2022-06-01"),
      // The end of local mean time, 7:52:58 behind UTC.
      new Window(LOS_ANGELES, "1883-07-01", "1884-07-01"),
      // Half an hour of daylight saving.
      new Window("Australia/Lord_Howe", "2021-01-01", "2022-01-01"),
      // Its last change, of a quarter of an hour, and a year of none: it is no fixed zone.
      new Window("Asia/Kathmandu", "1985-07-01", "1986-07-01"),
      new Window("Asia/Kathmandu", "2021-01-01", "2022-01-01"),
      // 44 minutes and 30 seconds behind UTC until January 1972.
      new Window("Africa/Monrovia", "1960-01-01", "1961-01-01"),
      new Window("Africa/Monrovia", "1971-07-01", "1972-07-01"),
      // The last but one day of 2011 is not in its calendar.
      new Window("Pacific/Apia", "2011-01-01", "2012-01-01"),
      // Daylight saving suspended for Ramadan: four changes.
      new Window("Africa/Casablanca", "2017-01-01", "2018-01-01"));

  /** From each change: hours and seconds around it, and the microsecond before, at and after. */
  private static final long[] AROUND = {-2 * HOUR, -HOUR, -30 * MINUTE, -SECOND, -1, 0, 1, SECOND,
      30 * MINUTE, HOUR, 2 * HOUR};

  private static ZoneRules rules(String zone) {
    return DateTimeUtils.getZoneId(zone).getRules();
  }

  /** The instants of the changes of {@code zone} after {@code from} and up to {@code to}. */
  private static List<Long> changes(String zone, long from, long to) {
    var found = new ArrayList<Long>();
    var next = rules(zone).nextTransition(Instant.ofEpochSecond(Math.floorDiv(from, SECOND)));
    while (next != null && next.toEpochSecond() <= Math.floorDiv(to, SECOND)) {
      found.add(next.toEpochSecond() * SECOND);
      next = rules(zone).nextTransition(next.getInstant());
    }
    return found;
  }

  /** Whether this host's ladder ends in the kernel that reads the zones' tables. */
  private static final boolean LADDER_HAS_TABLE =
      !VarkaZoneTable.gatherFallsBack(VarkaHostIsa.host());

  /** What a batch of ten years gets from the ladder. */
  private static final int TEN_YEARS_STATUS =
      LADDER_HAS_TABLE ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS;

  /**
   * What the zone nodes of a kernel meet in a batch: the most changes of its zone's offset that one
   * of them does, and whether the values that each reads are from 1900 to 2100, the years of a
   * table. One form serves them all, so a kernel of several nodes is served by their joint reach.
   */
  private record Reach(int changes, boolean inside) {

    /** The reach of a batch with no live row, and of a zone of one offset, which has no node. */
    static final Reach NONE = new Reach(0, true);

    /** That of live instants from {@code least} to {@code most}. */
    static Reach ofInstants(String zone, long least, long most) {
      return rules(zone).isFixedOffset() ? NONE : new Reach(
          VarkaTimestampZoneSuite.changes(zone, least, most).size(),
          VarkaZoneTable.covers(least, most));
    }

    /** That of live local times from {@code least} to {@code most}. */
    static Reach ofLocals(String zone, long least, long most) {
      return rules(zone).isFixedOffset() ? NONE : new Reach(
          VarkaLocalLineKernels.touched(zone, least, most).size(),
          VarkaZoneTable.covers(least, most));
    }

    Reach and(Reach other) {
      return new Reach(Math.max(changes, other.changes), inside && other.inside);
    }

    boolean servedBy(ZoneForm form) {
      return switch (form) {
        case ONE, STEPS_2, STEPS_8 -> changes <= form.steps();
        case TABLE -> inside;
        case LADDER ->
            changes <= VarkaZoneLadder.ADMISSION.steps() || (LADDER_HAS_TABLE && inside);
      };
    }
  }

  /** Whether a kernel of {@code form} serves live instants from {@code least} to {@code most}. */
  private static boolean covered(String zone, ZoneForm form, long least, long most) {
    return Reach.ofInstants(zone, least, most).servedBy(form);
  }

  /** As {@link #covered}, for live local times. */
  private static boolean coveredLocal(String zone, ZoneForm form, long least, long most) {
    return Reach.ofLocals(zone, least, most).servedBy(form);
  }

  /** The rows of a window in time order: around each change, and every six hours; some null. */
  private static List<Long> instants(Window w) {
    var values = new ArrayList<Long>();
    for (long change : changes(w.zone(), w.from(), w.to())) {
      for (long by : AROUND) {
        values.add(change + by);
      }
    }
    for (long at = w.from(); at < w.to(); at += 6 * HOUR) {
      // A fraction of a second that differs from row to row.
      values.add(at + (at / HOUR * 7919 & 0xFFFFF) % SECOND);
    }
    values.sort(null);
    for (int i = 3; i < values.size(); i += 7) {
      values.set(i, null);
    }
    return values;
  }

  /** {@code values} in an order that has nothing to do with time. */
  private static <T> List<T> shuffled(List<T> values) {
    int n = values.size();
    int step = 7919 % n == 0 ? 7907 : 7919;
    var out = new ArrayList<T>(n);
    for (int i = 0; i < n; i++) {
      out.add(values.get((int) ((long) i * step % n)));
    }
    return out;
  }

  private static VarkaHarnessPlans.Fixture fixture(List<Long> instants) {
    var rows = new ArrayList<Object[]>();
    for (int i = 0; i < instants.size(); i++) {
      rows.add(new Object[] {i, instants.get(i)});
    }
    return VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS TIMESTAMP)) AS v(rid, ts)", rows).fixture();
  }

  /** {@code body} under {@code zone} and {@code form}, given the conf it runs under. */
  private static <T> T under(String zone, ZoneForm form, int batchRows, Function<SQLConf, T> body) {
    return under(zone, VarkaMatrixRuns.BASE.withZoneForm(form), batchRows, body);
  }

  /** {@code body} under {@code zone} and {@code options}, given the conf it runs under. */
  private static <T> T under(String zone, VarkaEmitOptions options, int batchRows,
      Function<SQLConf, T> body) {
    SQLConf conf = VarkaCoverageHarnessSuite.conf(SQLConf.get().ansiEnabled());
    conf.setConfString(SQLConf.SESSION_LOCAL_TIMEZONE().key(), zone);
    conf.setConfString(SQLConf.ARROW_EXECUTION_MAX_RECORDS_PER_BATCH().key(),
        Integer.toString(batchRows));
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(options);
    try {
      return VarkaCoverageHarnessSuite.withConf(conf, () -> body.apply(conf));
    } finally {
      VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaMatrixRuns.BASE);
    }
  }

  /**
   * The status expected of a batch that a range guard declines in a kernel that has checked
   * arithmetic too, in {@link #assertStatus}. A kernel's body has one mask for all its checks and
   * reports the bits of each kind it has, so the overflow bit is set with no overflow on any
   * lane. It is a matter of options: {@code exactRefusalStatus} gives each kind its own mask, and
   * without {@code checkIntOverflow} the arithmetic has no check. The guard's bit is always there.
   */
  private static final int RANGE_BESIDE_CHECK =
      VarkaFusedKernel.STATUS_VALUE_RANGE | VarkaFusedKernel.STATUS_INT_OVERFLOW;

  /** Checks the status of the first batch, exactly but for {@link #RANGE_BESIDE_CHECK}. */
  private static void assertStatus(long expected, Outcome outcome, String context) {
    int status = outcome.batches.getFirst().status();
    if (expected == RANGE_BESIDE_CHECK) {
      assertEquals(VarkaFusedKernel.STATUS_VALUE_RANGE,
          status & ~VarkaFusedKernel.STATUS_INT_OVERFLOW, context);
    } else {
      assertEquals(expected, status, context);
    }
  }

  private static Seq<NamedExpression> planned(String sql, Seq<Attribute> columns) {
    return ((VarkaHarnessPlans.Query.Projection) VarkaHarnessPlans.query(sql, columns)).list();
  }

  /** Checks the three fields over {@code instants} and returns each batch's status. */
  private static List<Integer> check(String zone, ZoneForm form, int batchRows,
      List<Long> instants, Consumer consumer) {
    return check(FIELDS, zone, form, batchRows, instants, consumer);
  }

  private static List<Integer> check(String sql, String zone, ZoneForm form, int batchRows,
      List<Long> instants, Consumer consumer) {
    String context = sql + ": " + zone + ", " + form + ", " + instants.size() + " rows by "
        + batchRows + ", " + consumer;
    var fixture = fixture(instants);
    // The harness answers a declined batch as the row node does, and compares those rows too.
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned(sql, fixture.columns()), fixture, conf, consumer,
        Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var live = instants.subList(batch.start(), batch.start() + batch.rows()).stream()
          .filter(v -> v != null).mapToLong(Long::longValue).summaryStatistics();
      boolean served = live.getCount() == 0 || covered(zone, form, live.getMin(), live.getMax());
      assertEquals(served ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS,
          batch.status(), context + ", from row " + batch.start());
      statuses.add(batch.status());
    }
    return statuses;
  }

  @AfterAll
  static void defaultOptions() {
    VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(VarkaEmitOptions.DEFAULTS);
  }

  @Test
  @DisplayName("the fields equal Spark's across every change of a year, in and out of time order, "
      + "in each form")
  void fieldsAcrossTheChanges() {
    int answered = 0;
    int declined = 0;
    for (Window w : WINDOWS) {
      List<Long> ordered = instants(w);
      for (ZoneForm form : ZoneForm.values()) {
        for (List<Long> instants : List.of(ordered, shuffled(ordered))) {
          for (int batchRows : new int[] {64, 10_000}) {
            for (Consumer consumer : Consumer.values()) {
              for (int status : check(w.zone(), form, batchRows, instants, consumer)) {
                answered += status == Batch.ANSWERED ? 1 : 0;
                declined += status == Batch.ANSWERED ? 0 : 1;
              }
            }
          }
        }
      }
    }
    // Both kinds of batch were seen, or the checks above prove half of what they say.
    assertTrue(answered > 100 && declined > 100, answered + " answered, " + declined);
  }

  @Test
  @DisplayName("year, quarter, month and day equal Spark's across every change of a year, in each "
      + "form")
  void calendarFieldsAcrossTheChanges() {
    // Kathmandu's change of 1986 is at a local midnight, where a wrong offset is a wrong year.
    for (Window w : WINDOWS) {
      List<Long> instants = shuffled(instants(w));
      for (ZoneForm form : ZoneForm.values()) {
        for (int batchRows : new int[] {64, 10_000}) {
          for (Consumer consumer : Consumer.values()) {
            check(CALENDAR_FIELDS, w.zone(), form, batchRows, instants, consumer);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the other calendar forms of a TIMESTAMP equal Spark's across every change of a "
      + "year")
  void calendarFormsAcrossTheChanges() {
    List<String> lists = List.of(
        "dayofyear(ts) AS a, weekofyear(ts) AS b, extract(YEAROFWEEK FROM ts) AS c",
        "last_day(ts) AS a, next_day(ts, 'MONDAY') AS b, trunc(ts, 'WEEK') AS c",
        "trunc(ts, 'YEAR') AS a, trunc(ts, 'QUARTER') AS b, trunc(ts, 'MONTH') AS c",
        "add_months(ts, 1) AS a, CAST(ts AS DATE) - INTERVAL '1' MONTH AS b");
    for (Window w : WINDOWS) {
      List<Long> instants = shuffled(instants(w));
      for (String list : lists) {
        for (int batchRows : new int[] {64, 10_000}) {
          check("SELECT " + list + " FROM t", w.zone(), ZoneForm.LADDER, batchRows, instants,
              Consumer.COLUMNS);
        }
      }
    }
  }

  @Test
  @DisplayName("the calendar fields equal Spark's a microsecond either side of the local midnights "
      + "at which a year, a quarter, a leap day and a month begin")
  void calendarFieldsAtTheTurns() {
    for (String zone : List.of("UTC", "+01:00", "-08:00", LOS_ANGELES, "Asia/Kathmandu",
        "Africa/Monrovia")) {
      for (String day : List.of("0001-01-01", "1582-10-15", "1900-03-01", "1969-12-31",
          "1970-01-01", "2000-02-29", "2000-03-01", "2020-12-31", "2021-01-01", "2021-03-01",
          "2021-07-01", "9999-12-31")) {
        long midnight = DateTimeUtils.daysToMicros(
            (int) LocalDate.parse(day).toEpochDay(), DateTimeUtils.getZoneId(zone));
        assertEquals(List.of(Batch.ANSWERED), check(CALENDAR_FIELDS, zone, ZoneForm.STEPS_2, 1000,
            Arrays.asList(midnight - 1, null, midnight, midnight + 1), Consumer.COLUMNS),
            zone + ", " + day);
      }
    }
  }

  @Test
  @DisplayName("the calendar fields are served on the first and the last local day of the calendar "
      + "lowering, a microsecond past either and near the ends of a long the batch is declined by "
      + "name, and Spark answers it")
  void calendarFieldsAtTheGuard() {
    // 1 March -12799 and 15 August 33134.
    int first = -5_394_207;
    int last = 11_382_643;
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    for (String zone : List.of("UTC", "+01:00", LOS_ANGELES, "Asia/Kathmandu")) {
      var id = DateTimeUtils.getZoneId(zone);
      long from = DateTimeUtils.daysToMicros(first, id);
      long to = DateTimeUtils.daysToMicros(last + 1, id);
      // A zone with changes refuses an instant whose local time may be no long; the day guard, or
      // that of a fixed offset, refuses every other.
      int end = rules(zone).isFixedOffset() ? range : VarkaKernelRunner.STATUS_BATCH_ARGS;
      long[][] cases = {{from, Batch.ANSWERED}, {from - 1, range}, {to - 1, Batch.ANSWERED},
          {to, range}, {Long.MIN_VALUE + 18 * HOUR, range}, {Long.MAX_VALUE - 18 * HOUR, range},
          {Long.MIN_VALUE, end}, {Long.MAX_VALUE, end}};
      for (long[] c : cases) {
        var fixture = fixture(List.of(c[0]));
        String context = zone + ", " + c[0];
        Outcome outcome = under(zone, ZoneForm.STEPS_2, 1000,
            conf -> VarkaExpressionHarness.projection(context,
                planned(CALENDAR_FIELDS, fixture.columns()), fixture, conf, Consumer.ROWS,
                Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertEquals(c[1], outcome.batches.getFirst().status(), context);
      }
    }
  }

  @Test
  @DisplayName("the day of the week, next_day, trunc to a week and the days to a date, whose day "
      + "has no guard, are served up to the ends of a long that the zone serves")
  void weekFormsAtTheEndsOfLong() {
    weekFormsAtTheEndsOfLong("SELECT dayofweek(ts) AS d, weekday(ts) AS e, "
        + "next_day(ts, 'MONDAY') AS n, trunc(ts, 'WEEK') AS w FROM t",
        VarkaFusedKernel.STATUS_VALUE_RANGE);
    weekFormsAtTheEndsOfLong("SELECT datediff(ts, DATE'2021-06-01') AS n, date_add(ts, 1) AS a, "
        + "date_sub(ts, 1) AS s FROM t", RANGE_BESIDE_CHECK);
  }

  /** {@code guarded} is the status of a batch that the guard of a fixed offset declines. */
  private static void weekFormsAtTheEndsOfLong(String sql, int guarded) {
    long room = 18 * HOUR;
    for (String zone : List.of("UTC", "+01:00", LOS_ANGELES)) {
      // UTC adds no offset, so every instant's local time is a long.
      int end = zone.equals("UTC") ? Batch.ANSWERED : zone.equals(LOS_ANGELES)
          ? VarkaKernelRunner.STATUS_BATCH_ARGS : guarded;
      long[][] cases = {{Long.MIN_VALUE + room, Batch.ANSWERED},
          {Long.MAX_VALUE - room, Batch.ANSWERED}, {Long.MIN_VALUE, end}, {Long.MAX_VALUE, end}};
      for (long[] c : cases) {
        var fixture = fixture(List.of(c[0]));
        String context = zone + ", " + c[0];
        Outcome outcome = under(zone, ZoneForm.STEPS_2, 1000,
            conf -> VarkaExpressionHarness.projection(context,
                planned(sql, fixture.columns()), fixture, conf, Consumer.ROWS,
                Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertEquals(0, outcome.residual, context);
        assertStatus(c[1], outcome, context);
      }
    }
  }

  @Test
  @DisplayName("the numbers of the local day, in its month, its year and its week, equal Spark's "
      + "across every change of a year, with ANSI on and off")
  void dayNumbersAcrossTheChanges() {
    servedInBothModes(List.of(
        "dayofmonth(ts) AS a, dayofyear(ts) AS b",
        "dayofweek(ts) AS a, weekday(ts) AS b, extract(DAYOFWEEK_ISO FROM ts) AS c"));
  }

  /** Checks each select list over every window by {@link #servedAcross}, with ANSI on and off. */
  private static void servedInBothModes(List<String> lists) {
    for (Window w : WINDOWS) {
      List<Long> instants = shuffled(instants(w));
      for (boolean ansi : new boolean[] {true, false}) {
        SQLConf conf = SQLConf.get().clone();
        conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
        VarkaCoverageHarnessSuite.withConf(conf, () -> {
          for (String list : lists) {
            servedAcross("SELECT " + list + " FROM t", w, instants);
          }
          return null;
        });
      }
    }
  }

  /** Checks {@code sql} over the rows of {@code w}, one batch that is served and many small. */
  private static void servedAcross(String sql, Window w, List<Long> instants) {
    for (Consumer consumer : Consumer.values()) {
      assertEquals(List.of(Batch.ANSWERED),
          check(sql, w.zone(), ZoneForm.STEPS_8, 10_000, instants, consumer));
      check(sql, w.zone(), ZoneForm.STEPS_2, 64, instants, consumer);
    }
  }

  /**
   * The rows of a window, shuffled, and among them the local midnights of the days that
   * {@code days} gives for the 1 January of each of its years, and the microsecond before each.
   */
  private static List<Long> instantsAndMidnights(Window w,
      Function<LocalDate, List<LocalDate>> days) {
    var id = DateTimeUtils.getZoneId(w.zone());
    var midnights = new ArrayList<Long>();
    int last = LocalDate.ofEpochDay(w.to() / DAY).getYear();
    for (int year = LocalDate.ofEpochDay(w.from() / DAY).getYear(); year <= last; year++) {
      for (LocalDate day : days.apply(LocalDate.of(year, 1, 1))) {
        long midnight = DateTimeUtils.daysToMicros((int) day.toEpochDay(), id);
        if (midnight >= w.from() - 2 * DAY && midnight <= w.to() + 2 * DAY) {
          midnights.addAll(List.of(midnight - 1, midnight));
        }
      }
    }
    assertTrue(midnights.size() >= 6, w + ": " + midnights);
    midnights.addAll(instants(w));
    return shuffled(midnights);
  }

  @Test
  @DisplayName("the week and its year, last_day, next_day and trunc by each unit equal Spark's "
      + "across every change of a year, and where a year and its first week begin")
  void weeksAndTruncationAcrossTheChanges() {
    List<String> lists = List.of(
        "weekofyear(ts) AS a, extract(YEAROFWEEK FROM ts) AS b, last_day(ts) AS c",
        "next_day(ts, 'MONDAY') AS a, next_day(ts, 'SU') AS b, trunc(ts, 'WEEK') AS c",
        "trunc(ts, 'YEAR') AS a, trunc(ts, 'QUARTER') AS b, trunc(ts, 'MONTH') AS c");
    for (Window w : WINDOWS) {
      List<Long> instants = instantsAndMidnights(w, january -> List.of(january.minusDays(1),
          january, january.with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))));
      for (String list : lists) {
        servedAcross("SELECT " + list + " FROM t", w, instants);
      }
    }
  }

  @Test
  @DisplayName("trunc by a column of units and next_day by a column of names equal Spark's across "
      + "every change of a year, and at the local midnights where a unit begins, with ANSI on and "
      + "off; what is no day's name is null with ANSI off, and Spark's to raise with it on")
  void stringColumnsAcrossTheChanges() {
    // A unit under a day and what is no unit are null in either mode.
    List<String> units = Arrays.asList("YEAR", "quarter", "MON", "Week", "HOUR", "no unit", null);
    List<String> days = Arrays.asList("MONDAY", "su", "Thu", null, "SATURDAY");
    List<String> anyNames = Arrays.asList("MONDAY", "su", "no day", null, "SATURDAY");
    for (Window w : WINDOWS) {
      List<Long> instants = instantsAndMidnights(w, january -> List.of(january,
          january.plusMonths(3), january.plusMonths(4),
          january.with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))));
      for (boolean ansi : new boolean[] {true, false}) {
        List<String> names = ansi ? days : anyNames;
        var rows = new ArrayList<Object[]>();
        for (Long instant : instants) {
          for (String unit : units) {
            rows.add(new Object[] {rows.size(), instant, UTF8String.fromString(unit),
                UTF8String.fromString(names.get(rows.size() % names.size()))});
          }
        }
        var fixture = stringFixture(rows);
        SQLConf session = SQLConf.get().clone();
        session.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
        VarkaCoverageHarnessSuite.withConf(session, () -> {
          for (String sql : List.of("trunc(ts, unit)", "next_day(ts, name)")) {
            for (Consumer consumer : Consumer.values()) {
              for (ZoneForm form : List.of(ZoneForm.STEPS_8, ZoneForm.LADDER)) {
                Outcome outcome = checkStrings(sql, w.zone(), form, 100_000, fixture, consumer);
                assertTrue(outcome.served(), sql + ": " + w + ", " + form + ", ANSI " + ansi
                    + ": " + outcome.batches);
              }
              // Many batches, each with vectors of its own for the units and the names. One that
              // spans more than two changes is declined.
              checkStrings(sql, w.zone(), ZoneForm.STEPS_2, 64, fixture, consumer);
            }
          }
          return null;
        });
      }
    }
    SQLConf raising = SQLConf.get().clone();
    raising.setConfString(SQLConf.ANSI_ENABLED().key(), "true");
    VarkaCoverageHarnessSuite.withConf(raising, () -> {
      long june = LocalDate.parse("2021-06-08").toEpochDay() * DAY;
      var fixture = stringFixture(List.<Object[]>of(new Object[] {0, june,
          UTF8String.fromString("YEAR"), UTF8String.fromString("no day")}));
      Outcome outcome = checkStrings("next_day(ts, name)", LOS_ANGELES, ZoneForm.LADDER, 1000,
          fixture, Consumer.ROWS);
      assertEquals(VarkaKernelRunner.STATUS_DERIVED_INPUT, outcome.batches.getFirst().status());
      assertEquals(1, outcome.sparkRaised);
      return null;
    });
  }

  /** A fixture of rows of an id, a timestamp, a unit and a day's name. */
  private static VarkaHarnessPlans.Fixture stringFixture(List<Object[]> rows) {
    return VarkaHarnessCases.source("SELECT * FROM VALUES (0, CAST(NULL AS TIMESTAMP), "
        + "CAST(NULL AS STRING), CAST(NULL AS STRING)) AS v(rid, ts, unit, name)", rows)
        .fixture();
  }

  /** Checks that {@code sql} over {@code fixture} fuses and answers as Spark does. */
  private static Outcome checkStrings(String sql, String zone, ZoneForm form, int batchRows,
      VarkaHarnessPlans.Fixture fixture, Consumer consumer) {
    String context = sql + ": " + zone + ", " + form + ", by " + batchRows + ", " + consumer;
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned("SELECT " + sql + " AS v FROM t", fixture.columns()), fixture, conf,
        consumer, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    return outcome;
  }

  @Test
  @DisplayName("datediff either way round, date_add and date_sub of a TIMESTAMP equal Spark's "
      + "across every change of a year, with ANSI on and off")
  void dayDifferencesAcrossTheChanges() {
    servedInBothModes(List.of(
        "datediff(ts, DATE'2021-06-01') AS a, datediff(DATE'2021-06-01', ts) AS b",
        "date_add(ts, 1) AS a, date_sub(ts, 400) AS b, date_add(ts, rid) AS c"));
  }

  @Test
  @DisplayName("dateadd and add_months of a TIMESTAMP equal Spark's across every change of a year, "
      + "and at the last days of January, which a month on may not hold")
  void dayShiftsAcrossTheChanges() {
    List<String> lists = List.of(
        "dateadd(ts, 7) AS a, add_months(ts, 1) AS b",
        "add_months(ts, -1) AS a, add_months(ts, rid) AS b");
    for (Window w : WINDOWS) {
      // 29, 30 and 31 January, and the ends of 28 to 30 January.
      List<Long> instants = instantsAndMidnights(w, january -> List.of(january.plusDays(28),
          january.plusDays(29), january.plusDays(30)));
      for (String list : lists) {
        servedAcross("SELECT " + list + " FROM t", w, instants);
      }
    }
  }

  @Test
  @DisplayName("the cast to DATE equals Spark's across every change of a year, with ANSI on "
      + "and off")
  void dateAcrossTheChanges() {
    String sql = "SELECT CAST(ts AS DATE) AS d, try_cast(ts AS DATE) AS t FROM t";
    for (Window w : WINDOWS) {
      List<Long> instants = shuffled(instants(w));
      for (boolean ansi : new boolean[] {true, false}) {
        SQLConf conf = SQLConf.get().clone();
        conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
        VarkaCoverageHarnessSuite.withConf(conf, () -> {
          for (Consumer consumer : Consumer.values()) {
            assertEquals(List.of(Batch.ANSWERED),
                check(sql, w.zone(), ZoneForm.STEPS_8, 10_000, instants, consumer));
            check(sql, w.zone(), ZoneForm.STEPS_2, 64, instants, consumer);
          }
          return null;
        });
      }
    }
  }

  // The hour is an output that a kernel computes under UTC too, where the first two are none.
  private static final String TO_LOCAL =
      "CAST(ts AS TIMESTAMP_NTZ) AS n, try_cast(ts AS TIMESTAMP_NTZ) AS t, hour(ts) AS h";

  private static final String TO_TIME =
      "CAST(ts AS TIME) AS a, CAST(ts AS TIME(3)) AS b, try_cast(ts AS TIME(0)) AS c";

  @Test
  @DisplayName("the casts to TIMESTAMP_NTZ and to TIME equal Spark's across every change of a "
      + "year, with ANSI on and off")
  void localTimesAcrossTheChanges() {
    servedInBothModes(List.of(TO_LOCAL, TO_TIME));
  }

  @Test
  @DisplayName("within 18 hours of an end of a long the casts to TIMESTAMP_NTZ and to TIME decline "
      + "their batch by name, and Spark raises where the local time is no long, and only there")
  void localTimesAtTheEnds() {
    record End(String list, String zone, long value, int status, boolean raises) {}
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    long least = Long.MIN_VALUE;
    long greatest = Long.MAX_VALUE;
    for (End end : List.of(
        new End(TO_LOCAL, LOS_ANGELES, least + 18 * HOUR, Batch.ANSWERED, false),
        new End(TO_LOCAL, LOS_ANGELES, least + 18 * HOUR - 1, args, false),
        new End(TO_LOCAL, LOS_ANGELES, least, args, true),
        new End(TO_LOCAL, LOS_ANGELES, greatest, args, false),
        new End(TO_LOCAL, "Asia/Kathmandu", greatest, args, true),
        new End(TO_LOCAL, "+01:00", greatest - 18 * HOUR, Batch.ANSWERED, false),
        new End(TO_LOCAL, "+01:00", greatest, range, true),
        // A time of day is of every instant.
        new End(TO_TIME, LOS_ANGELES, least + 18 * HOUR, Batch.ANSWERED, false),
        new End(TO_TIME, LOS_ANGELES, least, args, false),
        new End(TO_TIME, "Asia/Kathmandu", greatest, args, false),
        new End(TO_TIME, "+01:00", greatest, range, false))) {
      var fixture = fixture(List.of(end.value()));
      Outcome outcome = under(end.zone(), ZoneForm.STEPS_2, 1000,
          conf -> VarkaExpressionHarness.projection(end.toString(),
              planned("SELECT " + end.list() + " FROM t", fixture.columns()), fixture, conf,
              Consumer.ROWS, Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertEquals(end.status(), outcome.batches.getFirst().status(), end.toString());
      assertEquals(end.raises(), outcome.sparkRaised > 0, end.toString());
      assertEquals(end.raises(), !outcome.rowPathErrors.isEmpty(), end.toString());
    }
  }

  @Test
  @DisplayName("what reads the casts to TIMESTAMP_NTZ and to TIME, convert_timezone among them, "
      + "answers as Spark does, in a projection and in a filter")
  void readersOfTheLocalTime() {
    for (Window w : WINDOWS) {
      var fixture = fixture(shuffled(instants(w)));
      for (String list : List.of(
          "year(CAST(ts AS TIMESTAMP_NTZ)) AS y, hour(CAST(ts AS TIME)) AS h",
          "greatest(CAST(ts AS TIME), TIME'06:00:00') AS g, "
              + "CAST(ts AS TIMESTAMP_NTZ) + INTERVAL '1' HOUR AS a")) {
        Outcome outcome = under(w.zone(), ZoneForm.STEPS_8, 10_000,
            conf -> VarkaExpressionHarness.projection(list + ": " + w,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), list + ": " + w + ": " + outcome.batches);
      }
      // Kathmandu has no change in any of the windows but one of its own, and a second zone's
      // instants are counted from 18 hours around the batch's.
      String converted = "SELECT convert_timezone('Asia/Kathmandu', '+01:00', ts) AS c, "
          + "hour(ts) AS h FROM t";
      Outcome both = under(w.zone(), ZoneForm.STEPS_8, 10_000,
          conf -> VarkaExpressionHarness.projection(converted + ": " + w,
              planned(converted, fixture.columns()), fixture, conf, Consumer.COLUMNS,
              Options.COLUMN_PATH));
      assertTrue(both.ok(), String.join("\n", both.findings));
      assertTrue(both.served(), w + ": " + both.batches);
      for (String condition : List.of(
          "CAST(ts AS TIMESTAMP_NTZ) < TIMESTAMP_NTZ'2021-06-01 00:00:00'",
          "CAST(ts AS TIME) < TIME'12:00:00'")) {
        Outcome filter = under(w.zone(), ZoneForm.STEPS_8, 10_000,
            conf -> VarkaExpressionHarness.filter(condition + ": " + w,
                VarkaHarnessPlans.condition(condition, fixture.columns()), fixture, conf));
        assertTrue(filter.ok(), String.join("\n", filter.findings));
        assertTrue(filter.served(), condition + ": " + w + ": " + filter.batches);
      }
    }
  }

  @Test
  @DisplayName("what reads the local date answers as Spark does, in a kernel or beside one")
  void readersOfTheDate() {
    // The first output fuses in every zone, so that a kernel runs whatever the others do.
    String sql = "SELECT hour(ts) AS h, year(ts) AS y, dayofweek(ts) AS w, last_day(ts) AS l, "
        + "datediff(ts, DATE'2021-06-01') AS n, date_add(CAST(ts AS DATE), 1) AS a, "
        + "CAST(ts AS DATE) < DATE'2021-03-14' AS b FROM t";
    for (Window w : WINDOWS) {
      var fixture = fixture(shuffled(instants(w)));
      Outcome outcome = under(w.zone(), ZoneForm.STEPS_8, 10_000,
          conf -> VarkaExpressionHarness.projection(w.toString(),
              planned(sql, fixture.columns()), fixture, conf, Consumer.COLUMNS));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertTrue(outcome.answered > 0 && outcome.declined == 0, w + ": " + outcome.batches);
    }
  }

  private static final String SHIFTED = "ts + INTERVAL '1' HOUR";

  private static final String SHIFTED_FIELDS = "SELECT hour(" + SHIFTED + ") AS h, minute("
      + SHIFTED + ") AS m, second(" + SHIFTED + ") AS s, CAST(" + SHIFTED + " AS DATE) AS d FROM t";

  @Test
  @DisplayName("the fields of ts plus an hour equal Spark's across every change of a year")
  void computedFieldsAcrossTheChanges() {
    // The rows of a window hold the hour before each change, whose sum is past it.
    for (Window w : WINDOWS) {
      List<Long> ordered = instants(w);
      for (List<Long> instants : List.of(ordered, shuffled(ordered))) {
        for (int batchRows : new int[] {64, 10_000}) {
          check(SHIFTED_FIELDS, w.zone(), ZoneForm.LADDER, batchRows, instants, Consumer.COLUMNS);
        }
      }
    }
  }

  @Test
  @DisplayName("hour over a long negative interval, greatest, least, coalesce and CASE of two "
      + "timestamps equals Spark's across the changes")
  void otherOperandsAcrossTheChanges() {
    String earlier = "ts - INTERVAL '90' MINUTE";
    List<String> operands = List.of("ts - INTERVAL '23' HOUR",
        "greatest(ts, " + earlier + ")", "least(ts, " + earlier + ")",
        "coalesce(ts, ts - INTERVAL '1' HOUR)",
        "CASE WHEN ts < TIMESTAMP '2021-06-01 00:00:00' THEN ts - INTERVAL '1' HOUR ELSE ts END");
    for (Window w : WINDOWS) {
      List<Long> instants = shuffled(instants(w));
      for (String operand : operands) {
        check("SELECT hour(" + operand + ") AS h FROM t", w.zone(), ZoneForm.LADDER, 10_000,
            instants, Consumer.COLUMNS);
      }
    }
  }

  @Test
  @DisplayName("a year of instants in no order declines no batch for hour of ts plus an hour")
  void computedFieldServesAYear() {
    var year = new Window(LOS_ANGELES, "2021-01-01", "2022-01-01");
    for (int batchRows : new int[] {64, 10_000}) {
      for (int status : check(SHIFTED_FIELDS, LOS_ANGELES, ZoneForm.LADDER, batchRows,
          shuffled(instants(year)), Consumer.COLUMNS)) {
        assertEquals(Batch.ANSWERED, status, "by " + batchRows);
      }
    }
  }

  @Test
  @DisplayName("ten years of instants in no order, as one batch, are served for hour of ts plus an "
      + "hour where the host compiles a gather")
  void computedFieldServesTenYears() {
    var years = new Window(LOS_ANGELES, "2015-01-01", "2025-01-01");
    assertEquals(List.of(TEN_YEARS_STATUS), check(SHIFTED_FIELDS,
        LOS_ANGELES, ZoneForm.LADDER, 100_000, shuffled(instants(years)), Consumer.COLUMNS));
  }

  @Test
  @DisplayName("a sum that would leave a long declines its batch by name")
  void computedSumAtTheEndOfLong() {
    Seq<Attribute> columns = VarkaHarnessPlans.fixture(
        "SELECT * FROM VALUES (CAST(NULL AS TIMESTAMP)) AS v(ts)").columns();
    under(LOS_ANGELES, ZoneForm.LADDER, 1, conf -> VarkaCacheBatches.inTask(() -> {
      var list = planned("SELECT hour(" + SHIFTED + ") AS h FROM t", columns);
      var evaluator = new VarkaKernelEvaluator(list, columns, false, "VarkaTimestampZoneSuite");
      try (var allocator = ArrowUtils.rootAllocator().newChildAllocator("test", 0, 1L << 24);
          var ts = new TimeStampMicroTZVector("ts", allocator, LOS_ANGELES)) {
        ts.allocateNew(1);
        ts.set(0, Long.MAX_VALUE - 5);
        ts.setValueCount(1);
        var batch = new ColumnarBatch(new ColumnVector[] {new ArrowColumnVector(ts)}, 1);
        assertTrue(evaluator.canRun(batch));
        // Read from the decline, before Spark's row engine, which raises on this row.
        var declined = assertThrows(VarkaBatchDeclined.class, () -> evaluator.project(batch));
        assertEquals(VarkaKernelRunner.STATUS_BATCH_ARGS, declined.status);
      }
      return null;
    }));
  }

  @Test
  @DisplayName("a year of Los Angeles is served in the two-step form, and a year and a half is not")
  void twoStepsServeYear() {
    ZoneForm form = ZoneForm.STEPS_2;
    var year = new Window(LOS_ANGELES, "2021-01-01", "2022-01-01");
    var more = new Window(LOS_ANGELES, "2021-01-01", "2022-06-01");
    assertEquals(2, changes(year.zone(), year.from(), year.to()).size());
    assertEquals(3, changes(more.zone(), more.from(), more.to()).size());
    assertEquals(List.of(Batch.ANSWERED),
        check(LOS_ANGELES, form, 10_000, instants(year), Consumer.COLUMNS));
    assertEquals(List.of(VarkaKernelRunner.STATUS_BATCH_ARGS),
        check(LOS_ANGELES, form, 10_000, instants(more), Consumer.COLUMNS));
  }

  @Test
  @DisplayName("a year of instants in no order under America/Los_Angeles declines no batch under "
      + "the ladder")
  void ladderServesAYear() {
    var year = new Window(LOS_ANGELES, "2021-01-01", "2022-01-01");
    List<Long> values = shuffled(instants(year));
    for (int batchRows : new int[] {64, 10_000}) {
      for (Consumer consumer : Consumer.values()) {
        for (int status : check(LOS_ANGELES, ZoneForm.LADDER, batchRows, values, consumer)) {
          assertEquals(Batch.ANSWERED, status, batchRows + ", " + consumer);
        }
      }
    }
  }

  @Test
  @DisplayName("Africa/Casablanca over 2017, in no order, declines no batch under the ladder")
  void ladderReachesEightSteps() {
    var year = new Window("Africa/Casablanca", "2017-01-01", "2018-01-01");
    int count = changes(year.zone(), year.from(), year.to()).size();
    assertTrue(count > 2 && count <= 8, count + " changes");
    assertEquals(List.of(Batch.ANSWERED),
        check(year.zone(), ZoneForm.LADDER, 10_000, shuffled(instants(year)), Consumer.COLUMNS));
  }

  @Test
  @DisplayName("ten years of America/Los_Angeles as one batch are served under the ladder where "
      + "the host compiles a gather")
  void ladderServesTenYears() {
    var years = new Window(LOS_ANGELES, "2015-01-01", "2025-01-01");
    assertEquals(List.of(TEN_YEARS_STATUS), check(LOS_ANGELES,
        ZoneForm.LADDER, 100_000, shuffled(instants(years)), Consumer.COLUMNS));
  }

  @Test
  @DisplayName("ten years in no order, as one batch, are served for the casts to TIMESTAMP and for "
      + "ts plus and minus a day where the host compiles a gather, and decline with a value past "
      + "2100")
  void ladderServesTenYearsOfLocalTimes() {
    var years = new Window(LOS_ANGELES, "2015-01-01", "2025-01-01");
    // Read as local times by the cast, and as instants by the sums.
    List<Long> values = shuffled(instants(years));
    var days = new ArrayList<Integer>();
    for (Long value : values) {
      days.add(value == null ? null : (Integer) (int) Math.floorDiv(value, DAY));
    }
    var past = new ArrayList<Long>(values);
    past.set(0, LocalDate.parse("2100-07-01").toEpochDay() * DAY);
    var pastDays = new ArrayList<Integer>(days);
    pastDays.set(0, (int) LocalDate.parse("2100-07-01").toEpochDay());
    for (Consumer consumer : Consumer.values()) {
      assertEquals(List.of(TEN_YEARS_STATUS),
          checkLocal(LOS_ANGELES, ZoneForm.LADDER, 100_000, values, consumer));
      assertEquals(List.of(TEN_YEARS_STATUS),
          checkDays(LOS_ANGELES, ZoneForm.LADDER, 100_000, days, consumer));
    }
    assertEquals(List.of(VarkaKernelRunner.STATUS_BATCH_ARGS),
        checkLocal(LOS_ANGELES, ZoneForm.LADDER, 100_000, past, Consumer.COLUMNS));
    assertEquals(List.of(VarkaKernelRunner.STATUS_BATCH_ARGS),
        checkDays(LOS_ANGELES, ZoneForm.LADDER, 100_000, pastDays, Consumer.COLUMNS));
    for (int sign : new int[] {1, -1}) {
      String sum = "ts " + (sign > 0 ? "+" : "-") + " INTERVAL '1' DAY";
      assertEquals(List.of(TEN_YEARS_STATUS),
          checkDaysOn(sum, sign, LOS_ANGELES, ZoneForm.LADDER, 100_000, values), sum);
      assertEquals(List.of(VarkaKernelRunner.STATUS_BATCH_ARGS),
          checkDaysOn(sum, sign, LOS_ANGELES, ZoneForm.LADDER, 100_000, past), sum);
    }
  }

  @Test
  @DisplayName("a batch is served with as many changes as its form has steps, and declined with "
      + "one more")
  void stepsAreTheLimit() {
    for (String zone : List.of(LOS_ANGELES, "Australia/Lord_Howe")) {
      List<Long> at = changes(zone, 1_400_000_000L * SECOND, 1_800_000_000L * SECOND);
      for (ZoneForm form : VarkaZoneLadderSuite.STEP_FORMS) {
        int steps = form.steps();
        // From the microsecond before the first change to the last one itself, which counts.
        var served = new ArrayList<Long>();
        for (int i = 0; i < steps; i++) {
          served.addAll(List.of(at.get(i) - 1, at.get(i)));
        }
        // With no step to spare, a change at the least instant is in the first offset.
        served.addAll(steps == 0 ? List.of(at.get(0), at.get(0) + 1) : List.of(at.get(0) - 1));
        assertEquals(List.of(Batch.ANSWERED),
            check(zone, form, 64, served, Consumer.COLUMNS), zone + ", " + form);
        served.addAll(steps == 0 ? List.of(at.get(0) - 1) : List.of(at.get(steps)));
        assertEquals(List.of(VarkaKernelRunner.STATUS_BATCH_ARGS),
            check(zone, form, 64, served, Consumer.COLUMNS), zone + ", " + form);
      }
    }
  }

  @Test
  @DisplayName("one row, equal rows and a batch with no live row are served in every form")
  void smallBatches() {
    long change = changes(LOS_ANGELES, 1_600_000_000L * SECOND, 1_700_000_000L * SECOND)
        .getFirst();
    var none = new ArrayList<Long>(Collections.nCopies(65, null));
    for (ZoneForm form : ZoneForm.values()) {
      for (List<Long> instants : List.of(List.of(change), List.of(change - 1),
          Collections.nCopies(65, change), none)) {
        for (Consumer consumer : Consumer.values()) {
          assertEquals(List.of(Batch.ANSWERED),
              check(LOS_ANGELES, form, 1000, instants, consumer), form.toString());
        }
      }
    }
  }

  @Test
  @DisplayName("the first and the last second of Spark's range are served, each in its batch")
  void endsOfSparksRange() {
    // The first is in local mean time, whose offset is no whole minute.
    long first = LocalDate.of(1, 1, 1).toEpochDay() * DAY;
    long last = LocalDate.of(10_000, 1, 1).toEpochDay() * DAY - 1;
    for (String zone : List.of("UTC", "-08:00", LOS_ANGELES, "Africa/Monrovia")) {
      for (long end : new long[] {first, last}) {
        assertEquals(List.of(Batch.ANSWERED), check(zone, ZoneForm.STEPS_2, 1000,
            Arrays.asList(end, null, end), Consumer.COLUMNS), zone + ", " + end);
      }
    }
  }

  @Test
  @DisplayName("a batch within 18 hours of an end of a long is declined by name, and Spark "
      + "answers it; fields that are fractions of a turn are served under a fixed offset")
  void endsOfLong() {
    long room = 18 * HOUR;
    for (String zone : List.of("+01:00", LOS_ANGELES)) {
      int declined = zone.equals(LOS_ANGELES) ? VarkaKernelRunner.STATUS_BATCH_ARGS
          : VarkaFusedKernel.STATUS_VALUE_RANGE;
      long[][] cases = {{Long.MIN_VALUE + room, 1}, {Long.MAX_VALUE - room, 1},
          {Long.MIN_VALUE + room - 1, 0}, {Long.MAX_VALUE - room + 1, 0},
          {Long.MIN_VALUE, 0}, {Long.MAX_VALUE, 0}};
      for (long[] c : cases) {
        var fixture = fixture(List.of(c[0]));
        String context = zone + ", " + c[0];
        Outcome outcome = under(zone, ZoneForm.STEPS_2, 1000,
            conf -> VarkaExpressionHarness.projection(context,
                planned(FIELDS, fixture.columns()), fixture, conf, Consumer.ROWS,
                Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        int status = outcome.batches.getFirst().status();
        boolean served = c[1] == 1
            || !zone.equals(LOS_ANGELES) && VarkaMatrixRuns.BASE.clockTurns();
        assertEquals(served ? Batch.ANSWERED : declined, status, context);
      }
    }
  }

  @Test
  @DisplayName("a batch wider than a long that holds a change is declined by name whichever way a "
      + "step is written, and Spark answers it; one inside a long is served")
  void widerThanLong() {
    String zone = "Asia/Kathmandu";
    // Its last change was in 1986, at the greatest instant of the wide batch: 2^63 + 1 wide.
    long change = 504_901_800_000_000L;
    assertEquals(List.of(change), changes(zone, change - DAY, change + DAY));
    long half = 1L << 62;
    record Span(long least, long greatest, int status) {}
    for (Span span : List.of(
        new Span(change - Long.MAX_VALUE - 2, change, VarkaKernelRunner.STATUS_BATCH_ARGS),
        new Span(-half, half - 1, Batch.ANSWERED))) {
      var fixture = fixture(List.of(span.greatest(), span.least()));
      for (boolean mask : new boolean[] {true, false}) {
        String context = span + ", " + (mask ? "a mask" : "no mask");
        Outcome outcome = under(zone, ZoneForm.STEPS_8, 1000, conf -> {
          VarkaColumnarToRowExec$.MODULE$.setEmitOptionsForTesting(
              VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.STEPS_8).withZoneStepMask(mask));
          return VarkaExpressionHarness.projection(context, planned(FIELDS, fixture.columns()),
              fixture, conf, Consumer.ROWS, Options.COLUMN_PATH);
        });
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertEquals(span.status(), outcome.batches.getFirst().status(), context);
      }
    }
  }

  @Test
  @DisplayName("the fractional second equals Spark's across every change of a year, before 1970 "
      + "too")
  void fractionalSecondAcrossTheChanges() {
    String sql = "SELECT extract(SECOND FROM ts) AS s, date_part('SECOND', ts) AS p FROM t";
    for (Window w : WINDOWS) {
      var instants = new ArrayList<Long>();
      // Every row has a fraction, the ones that lie on a whole second too.
      shuffled(instants(w)).forEach(v -> instants.add(
          v == null ? null : (Long) (v % SECOND == 0 ? v + 123_457 : v)));
      for (Consumer consumer : Consumer.values()) {
        assertEquals(List.of(Batch.ANSWERED),
            check(sql, w.zone(), ZoneForm.STEPS_8, 10_000, instants, consumer));
        check(sql, w.zone(), ZoneForm.STEPS_2, 64, instants, consumer);
      }
    }
  }

  @Test
  @DisplayName("time_bucket by a width under a day equals Spark's across every change of a year in "
      + "every form, since it reads no zone, and by days where one offset holds for ever")
  void bucketsAcrossTheChanges() {
    for (Window w : WINDOWS) {
      var fixture = fixture(shuffled(instants(w)));
      var lists = new ArrayList<>(List.of(
          "time_bucket(INTERVAL '15' MINUTE, ts) AS a, time_bucket(INTERVAL '1' HOUR, ts, "
              + "TIMESTAMP '2021-03-14 10:20:30.5') AS b",
          "time_bucket(INTERVAL '7' HOUR, ts) AS a, time_bucket(INTERVAL '0.000007' SECOND, ts) "
              + "AS b"));
      if (List.of("UTC", "+01:00").contains(w.zone())) {
        lists.add("time_bucket(INTERVAL '1' DAY, ts) AS a, time_bucket(INTERVAL '7' DAY, ts) AS b");
        lists.add("time_bucket(INTERVAL '30' HOUR, ts, TIMESTAMP '2021-03-14 10:20:30.5') AS a");
      }
      for (String list : lists) {
        for (Consumer consumer : Consumer.values()) {
          Outcome outcome = under(w.zone(), ZoneForm.ONE, 1000,
              conf -> VarkaExpressionHarness.projection(w + ", " + list,
                  planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                  consumer));
          assertTrue(outcome.ok(), String.join("\n", outcome.findings));
          assertTrue(outcome.served(), w + ", " + list + ": " + outcome.batches);
        }
      }
    }
  }

  /**
   * Checks {@code time_bucket} by {@code days} whole days over {@code instants}, from the default
   * origin where {@code origin} is empty and else from that literal, and returns each batch's
   * status. A batch is served where the form covers the changes of the zone within three buckets
   * and three days of its values: more than the kernel's own ranges are wide. Any other batch may
   * be declined for its changes, and for nothing else.
   */
  private static List<Integer> checkBucket(int days, String origin, String zone, ZoneForm form,
      int batchRows, List<Long> instants, Consumer consumer) {
    String call = "time_bucket(INTERVAL '" + days + "' DAY, ts"
        + (origin.isEmpty() ? "" : ", TIMESTAMP '" + origin + "'") + ")";
    String context = call + ": " + zone + ", " + form + ", by " + batchRows + ", " + consumer;
    var fixture = fixture(instants);
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned("SELECT " + call + " AS b FROM t", fixture.columns()), fixture, conf,
        consumer, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    long room = 3 * (days + 1) * DAY;
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var live = instants.subList(batch.start(), batch.start() + batch.rows()).stream()
          .filter(Objects::nonNull).mapToLong(Long::longValue).summaryStatistics();
      String where = context + ", from row " + batch.start();
      if (live.getCount() == 0
          || coveredLocal(zone, form, live.getMin() - room, live.getMax() + room)) {
        assertEquals(Batch.ANSWERED, batch.status(), where);
      } else if (batch.status() != Batch.ANSWERED) {
        assertEquals(VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(), where);
      }
      statuses.add(batch.status());
    }
    return statuses;
  }

  @Test
  @DisplayName("time_bucket by a day, a week and thirty days equals Spark's across every change of "
      + "a year, from midnight, from a time that a change repeats and from the middle of a day")
  void dayBucketsAcrossTheChanges() {
    for (Window w : WINDOWS) {
      List<Long> ordered = instants(w);
      List<Long> instants = shuffled(ordered);
      for (int days : new int[] {1, 7, 30}) {
        // 09:30 in UTC is the later 01:30 of the day the clocks went back in Los Angeles.
        for (String origin : List.of("", "2021-11-07 09:30:00Z", "2021-03-14 10:20:30.5")) {
          for (Consumer consumer : Consumer.values()) {
            assertEquals(List.of(Batch.ANSWERED), checkBucket(
                days, origin, w.zone(), ZoneForm.LADDER, 10_000, instants, consumer));
          }
          checkBucket(days, origin, w.zone(), ZoneForm.LADDER, 64, ordered, Consumer.COLUMNS);
          checkBucket(days, origin, w.zone(), ZoneForm.STEPS_2, 64, instants, Consumer.COLUMNS);
        }
      }
    }
  }

  @Test
  @DisplayName("a day's bucket starts at its midnight however long the day was, by the origin's "
      + "offset where the clocks repeated it, and after a gap may be the bucket before the clock's")
  void dayBucketsByHand() {
    record Bucket(int days, String zone, String origin, String from, String to) {}
    for (Bucket b : List.of(
        // Half past midnight after a day of 23 hours, and a week that holds that day.
        new Bucket(1, LOS_ANGELES, "", "2021-03-15T07:30:00Z", "2021-03-15T07:00:00Z"),
        new Bucket(7, LOS_ANGELES, "", "2021-03-20T19:00:00Z", "2021-03-18T07:00:00Z"),
        // 01:30 on 7 November 2021 was twice, and the origin is the second.
        new Bucket(1, LOS_ANGELES, "2021-11-07 09:30:00Z", "2021-11-07T09:30:00Z",
            "2021-11-07T09:30:00Z"),
        new Bucket(1, LOS_ANGELES, "2021-11-07 09:30:00Z", "2021-11-07T09:00:00Z",
            "2021-11-06T08:30:00Z"),
        // 23:30 on 30 March 1919 to 00:30 was skipped, and midnight became 01:00.
        new Bucket(1, "America/Montreal", "", "1919-03-31T04:30:00Z", "1919-03-30T05:00:00Z"),
        new Bucket(1, "America/Montreal", "", "1919-03-31T05:00:00Z", "1919-03-31T05:00:00Z"),
        // A minute past midnight the clocks went back to 23:01 of the day before. From an origin in
        // summer the day had begun by then, and from one in winter it begins at the next midnight.
        new Bucket(1, "America/St_Johns", "2010-07-01 02:30:00Z", "2010-11-07T02:31:00Z",
            "2010-11-07T02:30:00Z"),
        new Bucket(1, "America/St_Johns", "", "2010-11-07T02:31:00Z", "2010-11-06T02:30:00Z"),
        // 30 December 2011 was no day in Samoa: its 10:20 is that of the 31st.
        new Bucket(1, "Pacific/Apia", "2011-07-01 21:20:00Z", "2011-12-30T10:00:00Z",
            "2011-12-29T20:20:00Z"),
        new Bucket(1, "Pacific/Apia", "2011-07-01 21:20:00Z", "2011-12-30T20:20:00Z",
            "2011-12-30T20:20:00Z"))) {
      var zone = DateTimeUtils.getZoneId(b.zone());
      long from = DateTimeUtils.instantToMicros(Instant.parse(b.from()));
      long origin = b.origin().isEmpty() ? DateTimeUtils.daysToMicros(0, zone)
          : DateTimeUtils.instantToMicros(Instant.parse(b.origin().replace(' ', 'T')));
      assertEquals(DateTimeUtils.instantToMicros(Instant.parse(b.to())),
          DateTimeUtils.timeBucketDTInterval(b.days() * DAY, from, origin, zone), b.toString());
      assertEquals(List.of(Batch.ANSWERED), checkBucket(b.days(), b.origin(), b.zone(),
          ZoneForm.LADDER, 64, Arrays.asList(from, null, from), Consumer.COLUMNS), b.toString());
    }
  }

  @Test
  @DisplayName("time_bucket by a week is served up to thirty days from the ends of a long, a "
      + "microsecond past that its batch is declined by name, and Spark answers it or raises")
  void dayBucketsAtTheEnds() {
    long least = Long.MIN_VALUE + 30 * DAY;
    long greatest = Long.MAX_VALUE - 30 * DAY;
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    long[][] cases = {{least, Batch.ANSWERED, 0}, {greatest, Batch.ANSWERED, 0},
        {least - 1, range, 0}, {greatest + 1, range, 0}, {Long.MIN_VALUE, args, 1},
        {Long.MAX_VALUE, args, 1}};
    for (long[] c : cases) {
      var fixture = fixture(List.of(c[0]));
      String context = Long.toString(c[0]);
      Outcome outcome = under(LOS_ANGELES, ZoneForm.STEPS_2, 1000,
          conf -> VarkaExpressionHarness.projection(context,
              planned("SELECT time_bucket(INTERVAL '7' DAY, ts) AS b FROM t", fixture.columns()),
              fixture, conf, Consumer.ROWS, Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertEquals(c[1], outcome.batches.getFirst().status(), context);
      assertEquals(c[2] == 1, outcome.sparkRaised > 0, context);
      assertEquals(c[2] == 1, !outcome.rowPathErrors.isEmpty(), context);
    }
  }

  @Test
  @DisplayName("what reads time_bucket by days answers as Spark does, in a projection and a filter")
  void readersOfTheBucket() {
    for (Window w : WINDOWS) {
      var fixture = fixture(shuffled(instants(w)));
      for (String list : List.of(
          "time_bucket(INTERVAL '1' DAY, ts) = ts AS a",
          "ts - time_bucket(INTERVAL '7' DAY, ts) AS a")) {
        String context = list + ": " + w;
        Outcome outcome = under(w.zone(), ZoneForm.LADDER, 10_000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), context + ": " + outcome.batches);
      }
      Outcome filter = under(w.zone(), ZoneForm.LADDER, 10_000,
          conf -> VarkaExpressionHarness.filter(w.toString(), VarkaHarnessPlans.condition(
              "ts < time_bucket(INTERVAL '1' DAY, ts) + INTERVAL '6' HOUR", fixture.columns()),
              fixture, conf));
      assertTrue(filter.ok(), String.join("\n", filter.findings));
      assertTrue(filter.served(), w + ": " + filter.batches);
    }
  }

  /**
   * The outcome of {@code time_bucket} by {@code months} over {@code instants}, under {@link
   * #wideDriver}'s options, since at two lanes the tree is over the chain cap.
   */
  private static Outcome monthBuckets(int months, String origin, String zone, ZoneForm form,
      int batchRows, List<Long> instants, Consumer consumer) {
    String call = "time_bucket(INTERVAL '" + months + "' MONTH, ts"
        + (origin.isEmpty() ? "" : ", TIMESTAMP '" + origin + "'") + ")";
    String context = call + ": " + zone + ", " + form + ", by " + batchRows + ", " + consumer;
    var fixture = fixture(instants);
    Outcome outcome = under(zone, wideDriver().withZoneForm(form), batchRows,
        conf -> VarkaExpressionHarness.projection(context,
            planned("SELECT " + call + " AS b FROM t", fixture.columns()), fixture, conf,
            consumer, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    return outcome;
  }

  @Test
  @DisplayName("time_bucket by one, three and twelve months equals Spark's across every change of "
      + "a year, from midnight, from the end of a month and from a time that a change repeats")
  void monthBucketsAcrossTheChanges() {
    for (Window w : WINDOWS) {
      List<Long> instants = shuffled(instants(w));
      for (int months : new int[] {1, 3, 12}) {
        for (String origin : List.of("", "2020-01-31 10:20:30.5", "2021-11-07 09:30:00Z")) {
          for (Consumer consumer : Consumer.values()) {
            Outcome whole = monthBuckets(
                months, origin, w.zone(), ZoneForm.LADDER, 10_000, instants, consumer);
            // A wider bucket can start more changes of offset before the window than a form has.
            assertTrue(months > 1 || whole.served(), w + ": " + whole.batches);
          }
          monthBuckets(months, origin, w.zone(), ZoneForm.STEPS_2, 64, instants, Consumer.COLUMNS);
        }
      }
    }
  }

  @Test
  @DisplayName("a month's bucket starts at the origin's day held to the month's end, counted from "
      + "the origin each time, by the origin's offset where the clocks repeated it")
  void monthBucketsByHand() {
    record Bucket(int months, String origin, String from, String to) {}
    for (Bucket b : List.of(
        // Midnight of the first in winter, from a day in summer; and a quarter before 1970.
        new Bucket(1, "", "2021-03-15T07:30:00Z", "2021-03-01T08:00:00Z"),
        new Bucket(3, "", "1969-12-31T12:00:00Z", "1969-10-01T07:00:00Z"),
        // From 31 January: 28 February, and the instant before it is of 31 January, not of 28.
        new Bucket(1, "2020-01-31 08:00:00Z", "2021-02-28T08:00:00Z", "2021-02-28T08:00:00Z"),
        new Bucket(1, "2020-01-31 08:00:00Z", "2021-02-28T07:59:59Z", "2021-01-31T08:00:00Z"),
        // 01:30 on 7 November 2021 was twice: the first for an origin in summer, the second for one
        // in winter, which is past 09:00 of UTC, so that the bucket is October's.
        new Bucket(1, "2021-07-07 08:30:00Z", "2021-11-07T09:00:00Z", "2021-11-07T08:30:00Z"),
        new Bucket(1, "2021-01-07 09:30:00Z", "2021-11-07T09:00:00Z", "2021-10-07T08:30:00Z"),
        // 02:30 on 14 March 2021 was skipped, and is 03:30.
        new Bucket(1, "2021-02-14 10:30:00Z", "2021-03-14T10:30:00Z", "2021-03-14T10:30:00Z"),
        new Bucket(1, "2021-02-14 10:30:00Z", "2021-03-14T10:29:59Z", "2021-02-14T10:30:00Z"))) {
      var zone = DateTimeUtils.getZoneId(LOS_ANGELES);
      long from = DateTimeUtils.instantToMicros(Instant.parse(b.from()));
      long origin = b.origin().isEmpty() ? DateTimeUtils.daysToMicros(0, zone)
          : DateTimeUtils.instantToMicros(Instant.parse(b.origin().replace(' ', 'T')));
      assertEquals(DateTimeUtils.instantToMicros(Instant.parse(b.to())),
          DateTimeUtils.timeBucketYMInterval(b.months(), from, origin, zone), b.toString());
      assertTrue(monthBuckets(b.months(), b.origin(), LOS_ANGELES, ZoneForm.LADDER, 64,
          Arrays.asList(from, null, from), Consumer.COLUMNS).served(), b.toString());
    }
  }

  @Test
  @DisplayName("time_bucket by a month is served about 2047 years from the origin, and past that "
      + "and at the ends of a long its batch goes to the row engine, which answers or raises")
  void monthBucketsFarFromTheOrigin() {
    for (String zone : List.of("UTC", LOS_ANGELES)) {
      for (var c : Map.of("4000-01-01T00:00:00Z", true, "0001-01-01T00:00:00Z", true,
          "5000-01-01T00:00:00Z", false, "-0200-01-01T00:00:00Z", false).entrySet()) {
        long ts = DateTimeUtils.instantToMicros(Instant.parse(c.getKey()));
        Outcome outcome = monthBuckets(
            1, "", zone, ZoneForm.LADDER, 1000, List.of(ts), Consumer.ROWS);
        assertEquals(c.getValue(), outcome.served(), zone + ", " + c.getKey());
      }
      for (long ts : new long[] {Long.MIN_VALUE, Long.MAX_VALUE}) {
        Outcome outcome = monthBuckets(
            1, "", zone, ZoneForm.LADDER, 1000, List.of(ts), Consumer.ROWS);
        assertFalse(outcome.served(), zone + ", " + ts);
      }
    }
  }

  @Test
  @DisplayName("what a null row holds changes no row's answer and declines no batch")
  void garbageUnderNulls() {
    garbageUnderNulls(FIELDS, "TIMESTAMP");
    garbageUnderNulls(CALENDAR_FIELDS, "TIMESTAMP");
    garbageUnderNulls("SELECT " + TO_LOCAL + ", " + TO_TIME + " FROM t", "TIMESTAMP");
    garbageUnderNulls(TO_TIMESTAMP, "TIMESTAMP_NTZ");
    garbageUnderNulls(DAY_TO_TIMESTAMP, "DATE");
    garbageUnderNulls("SELECT ts + INTERVAL '1' DAY AS a, "
        + "hour(ts + INTERVAL '-1 02:30:00' DAY TO SECOND) AS h FROM t", "TIMESTAMP");
    garbageUnderNulls("SELECT ts - TIMESTAMP '2021-06-01 00:00:00' AS a, "
        + "timestampdiff(HOUR, TIMESTAMP '2021-06-01 00:00:00', ts) AS h FROM t", "TIMESTAMP");
    garbageUnderNulls("SELECT timestampdiff(MONTH, TIMESTAMP '2019-06-20 00:00:00', ts) AS a "
        + "FROM t", "TIMESTAMP");
    garbageUnderNulls(
        "SELECT ts + (ts - TIMESTAMP '2021-06-01 00:00:00') AS a FROM t", "TIMESTAMP");
    garbageUnderNulls("SELECT extract(SECOND FROM ts) AS s, "
        + "time_bucket(INTERVAL '15' MINUTE, ts) AS b FROM t", "TIMESTAMP");
    garbageUnderNulls("SELECT time_bucket(INTERVAL '1' DAY, ts) AS b FROM t", "TIMESTAMP");
    garbageUnderNulls("SELECT make_timestamp(d) AS a, "
        + "make_timestamp(d, TIME'12:30:00') AS b FROM t", "DATE");
    garbageUnderNulls("SELECT make_timestamp(DATE'2021-06-01', t) AS a FROM t", "TIME(6)");
    garbageUnderNulls("SELECT make_timestamp(y, 6, 1, 12, 30, 1.5) AS a FROM t", "INT");
    garbageUnderNulls("SELECT ts + INTERVAL '1' MONTH AS a, timestampadd(YEAR, -1, ts) AS b FROM t",
        "TIMESTAMP");
  }

  /** {@code sql} over a column of {@code type} whose null rows hold values of any size. */
  private static void garbageUnderNulls(String sql, String type) {
    boolean day = type.equals("DATE");
    boolean time = type.equals("TIME(6)");
    boolean year = type.equals("INT");
    String name = day ? "d" : time ? "t" : year ? "y" : type.equals("TIMESTAMP_NTZ") ? "ntz" : "ts";
    long june = LocalDate.parse("2021-06-01").toEpochDay() * DAY;
    long[] garbage = {Long.MIN_VALUE, Long.MAX_VALUE, june - 200 * DAY, june + 4000 * DAY, 0};
    Seq<Attribute> columns = VarkaHarnessPlans.fixture(
        "SELECT * FROM VALUES (CAST(NULL AS " + type + ")) AS v(" + name + ")").columns();
    int n = 1003;
    for (String zone : List.of("+01:00", LOS_ANGELES, "Africa/Monrovia")) {
      // The kernel of a year takes all its changes, and the others none of their few weeks.
      ZoneForm form = year ? ZoneForm.STEPS_2 : ZoneForm.ONE;
      under(zone, form, n, conf -> VarkaCacheBatches.inTask(() -> {
        var list = planned(sql, columns);
        var bound = new ArrayList<Expression>();
        CollectionConverters.asJava(list).forEach(
            e -> bound.add(VarkaSqlResolve.bind((Expression) e, columns)));
        var spark = InterpretedUnsafeProjection.createProjection(
            CollectionConverters.asScala(bound).toList());
        var evaluator = new VarkaKernelEvaluator(list, columns, false, "VarkaTimestampZoneSuite");
        try (var allocator = ArrowUtils.rootAllocator().newChildAllocator("test", 0, 1L << 24);
            BaseFixedWidthVector column = switch (type) {
              case "DATE" -> new DateDayVector(name, allocator);
              case "TIME(6)" -> new TimeNanoVector(name, allocator);
              case "INT" -> new IntVector(name, allocator);
              case "TIMESTAMP_NTZ" -> new TimeStampMicroVector(name, allocator);
              default -> new TimeStampMicroTZVector(name, allocator, zone);
            }) {
          column.allocateNew(n);
          for (int i = 0; i < n; i++) {
            boolean live = i % 4 != 1;
            long value = live ? june + i * 2_345_678_901L : garbage[i / 4 % garbage.length];
            if (live) {
              BitVectorHelper.setBit(column.getValidityBuffer(), i);
            } else {
              BitVectorHelper.unsetBit(column.getValidityBuffer(), i);
            }
            if (day || year) {
              // The ends of an int for those of a long.
              column.getDataBuffer().setInt(i * 4L, Math.clamp(
                  !live ? value : day ? value / DAY : 2021, Integer.MIN_VALUE, Integer.MAX_VALUE));
            } else {
              column.getDataBuffer().setLong(
                  i * 8L, live && time ? Math.floorMod(value, DAY) * 1000 : value);
            }
          }
          column.setValueCount(n);
          var batch = new ColumnarBatch(new ColumnVector[] {new ArrowColumnVector(column)}, n);
          assertTrue(evaluator.canRun(batch));
          // A declined batch is thrown out of project, and fails the test by its status.
          ColumnarBatch out = evaluator.project(batch);
          try {
            for (int i = 0; i < n; i++) {
              InternalRow want = spark.apply(batch.getRow(i));
              InternalRow got = out.getRow(i);
              for (int c = 0; c < bound.size(); c++) {
                String context = zone + ", row " + i + ", output " + c;
                assertEquals(want.isNullAt(c), got.isNullAt(c), context);
                if (!want.isNullAt(c)) {
                  var output = bound.get(c).dataType();
                  assertEquals(want.get(c, output), got.get(c, output), context);
                }
              }
            }
          } finally {
            evaluator.release(out);
          }
        }
        return null;
      }));
    }
  }

  @Test
  @DisplayName("a filter on a field keeps the rows Spark keeps, in each kind of zone")
  void filterOnField() {
    for (Window w : WINDOWS.subList(0, 4)) {
      var fixture = fixture(shuffled(instants(w)));
      for (int batchRows : new int[] {64, 10_000}) {
        for (String condition : List.of("hour(ts) < 6", "month(ts) = 3")) {
          Outcome outcome = under(w.zone(), ZoneForm.STEPS_8, batchRows,
              conf -> VarkaExpressionHarness.filter(w + ", " + condition,
                  VarkaHarnessPlans.condition(condition, fixture.columns()), fixture, conf));
          assertTrue(outcome.ok(), String.join("\n", outcome.findings));
          assertTrue(outcome.served() && !outcome.sparkTrue.isEmpty(),
              w + ", " + condition + ": " + outcome.batches);
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // From a local time to an instant

  /** The last output reads no zone, so that a kernel runs under UTC too, where a cast is none. */
  private static final String TO_TIMESTAMP = "SELECT CAST(ntz AS TIMESTAMP) AS c, "
      + "try_cast(ntz AS TIMESTAMP) AS t, CAST(ntz AS DATE) AS d FROM t";

  private static VarkaHarnessPlans.Fixture localFixture(List<Long> locals) {
    var rows = new ArrayList<Object[]>();
    for (int i = 0; i < locals.size(); i++) {
      rows.add(new Object[] {i, locals.get(i)});
    }
    return VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS TIMESTAMP_NTZ)) AS v(rid, ntz)", rows).fixture();
  }

  /** The local times of a year, a microsecond around each window's ends among them; some null. */
  private static List<Long> locals(ZoneYear year) {
    var values = new ArrayList<Long>();
    for (long local : year.localTimes()) {
      values.add(values.size() % 7 == 3 ? null : (Long) local);
    }
    return values;
  }

  /**
   * Checks the cast over {@code locals} and returns each batch's status, which must be that of a
   * batch served exactly when the form covers the gaps and overlaps it touches.
   */
  private static List<Integer> checkLocal(String zone, ZoneForm form, int batchRows,
      List<Long> locals, Consumer consumer) {
    String context = zone + ", " + form + ", " + locals.size() + " rows by " + batchRows + ", "
        + consumer;
    var fixture = localFixture(locals);
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned(TO_TIMESTAMP, fixture.columns()), fixture, conf, consumer,
        Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var live = locals.subList(batch.start(), batch.start() + batch.rows()).stream()
          .filter(v -> v != null).mapToLong(Long::longValue).summaryStatistics();
      boolean served =
          live.getCount() == 0 || coveredLocal(zone, form, live.getMin(), live.getMax());
      assertEquals(served ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(),
          context + ", from row " + batch.start());
      statuses.add(batch.status());
    }
    return statuses;
  }

  @Test
  @DisplayName("the cast of a TIMESTAMP_NTZ equals Spark's across every gap and overlap of a year, "
      + "in and out of time order, in each form, with ANSI on and off")
  void toTimestampAcrossTheWindows() {
    int answered = 0;
    int declined = 0;
    for (boolean ansi : new boolean[] {true, false}) {
      SQLConf conf = SQLConf.get().clone();
      conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
      var statuses = VarkaCoverageHarnessSuite.withConf(conf, () -> {
        var seen = new ArrayList<Integer>();
        for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
          List<Long> ordered = locals(year);
          for (ZoneForm form : ZoneForm.values()) {
            for (Consumer consumer : Consumer.values()) {
              seen.addAll(checkLocal(year.zone(), form, 64, ordered, consumer));
              seen.addAll(checkLocal(year.zone(), form, 10_000, shuffled(ordered), consumer));
            }
          }
        }
        return seen;
      });
      for (int status : statuses) {
        answered += status == Batch.ANSWERED ? 1 : 0;
        declined += status == Batch.ANSWERED ? 0 : 1;
      }
    }
    assertTrue(answered > 100 && declined > 50, answered + " answered, " + declined);
  }

  @Test
  @DisplayName("a local time in a gap moves later, and one in an overlap is the first of its two "
      + "instants")
  void toTimestampInWindows() {
    // 02:30 on 14 March 2021 and 01:30 on 7 November, each with the instant Spark gives it.
    long[][] rows = {{1_615_689_000_000_000L, 1_615_717_800_000_000L},
        {1_636_248_600_000_000L, 1_636_273_800_000_000L}};
    for (long[] row : rows) {
      long spark = DateTimeUtils.convertTz(row[0], DateTimeUtils.getZoneId(LOS_ANGELES),
          DateTimeUtils.getZoneId("UTC"));
      assertEquals(row[1], spark);
      for (ZoneForm form : List.of(ZoneForm.STEPS_2, ZoneForm.STEPS_8)) {
        assertEquals(List.of(Batch.ANSWERED),
            checkLocal(LOS_ANGELES, form, 64, List.of(row[0]), Consumer.COLUMNS));
      }
      assertEquals(List.of(VarkaKernelRunner.STATUS_BATCH_ARGS),
          checkLocal(LOS_ANGELES, ZoneForm.ONE, 64, List.of(row[0]), Consumer.COLUMNS));
    }
  }

  @Test
  @DisplayName("the cast serves both ends of Spark's range, equal rows and a batch with no live "
      + "row")
  void toTimestampSmallBatches() {
    long first = LocalDate.of(1, 1, 1).toEpochDay() * DAY;
    long last = LocalDate.of(10_000, 1, 1).toEpochDay() * DAY - 1;
    var none = new ArrayList<Long>(Collections.nCopies(65, null));
    for (String zone : List.of("UTC", "-08:00", LOS_ANGELES, "Africa/Monrovia")) {
      for (List<Long> locals : List.of(Arrays.asList(first, null, first),
          Arrays.asList(last, null, last), Collections.nCopies(65, 0L), none)) {
        assertEquals(List.of(Batch.ANSWERED),
            checkLocal(zone, ZoneForm.STEPS_2, 1000, locals, Consumer.COLUMNS), zone);
      }
    }
  }

  @Test
  @DisplayName("a local time within 36 hours of an end of a long declines its batch by name, 18 "
      + "under a fixed offset, and Spark answers it")
  void toTimestampAtTheEnds() {
    record End(String zone, long local, int status) {}
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    // Each zone at the end where Spark's own answer is a long.
    for (End end : List.of(
        new End(LOS_ANGELES, Long.MIN_VALUE + 36 * HOUR, Batch.ANSWERED),
        new End(LOS_ANGELES, Long.MIN_VALUE + 36 * HOUR - 1, args),
        new End(LOS_ANGELES, Long.MIN_VALUE, args),
        new End("Asia/Kathmandu", Long.MAX_VALUE - 36 * HOUR, Batch.ANSWERED),
        new End("Asia/Kathmandu", Long.MAX_VALUE - 36 * HOUR + 1, args),
        new End("Asia/Kathmandu", Long.MAX_VALUE, args),
        new End("+01:00", Long.MAX_VALUE - 18 * HOUR, Batch.ANSWERED),
        new End("+01:00", Long.MAX_VALUE - 18 * HOUR + 1, VarkaFusedKernel.STATUS_VALUE_RANGE))) {
      var fixture = localFixture(List.of(end.local()));
      Outcome outcome = under(end.zone(), ZoneForm.STEPS_2, 1000,
          conf -> VarkaExpressionHarness.projection(end.toString(),
              planned(TO_TIMESTAMP, fixture.columns()), fixture, conf, Consumer.ROWS,
              Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertEquals(end.status(), outcome.batches.getFirst().status(), end.toString());
    }
  }

  @Test
  @DisplayName("a filter on the cast is served, and what reads the cast answers as Spark does")
  void readersOfTheInstant() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      var rows = new ArrayList<Object[]>();
      for (Long local : shuffled(locals(year))) {
        // The same count as an instant: the two sides of the comparison are an offset apart.
        rows.add(new Object[] {rows.size(), local, rows.size() % 5 == 0 ? null : local});
      }
      var fixture = VarkaHarnessCases.source(
          "SELECT * FROM VALUES (0, CAST(NULL AS TIMESTAMP_NTZ), CAST(NULL AS TIMESTAMP)) "
              + "AS v(rid, ntz, ts)", rows).fixture();
      Outcome filter = under(year.zone(), ZoneForm.STEPS_8, 10_000,
          conf -> VarkaExpressionHarness.filter(year.toString(),
              VarkaHarnessPlans.condition("CAST(ntz AS TIMESTAMP) < ts", fixture.columns()),
              fixture, conf));
      assertTrue(filter.ok(), String.join("\n", filter.findings));
      assertTrue(filter.served(), year + ": " + filter.batches);
      String sql = "SELECT CAST(ntz AS DATE) AS d, hour(CAST(ntz AS TIMESTAMP)) AS h, "
          + "CAST(CAST(ntz AS TIMESTAMP) AS DATE) AS e, ntz < ts AS b, "
          + "greatest(CAST(ntz AS TIMESTAMP), ts) AS g FROM t";
      Outcome outcome = under(year.zone(), ZoneForm.STEPS_8, 10_000,
          conf -> VarkaExpressionHarness.projection(year.toString(),
              planned(sql, fixture.columns()), fixture, conf, Consumer.COLUMNS));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertTrue(outcome.answered > 0 && outcome.declined == 0, year + ": " + outcome.batches);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // from_utc_timestamp and to_utc_timestamp, in the zone they are given

  /** The session's zone below: no literal is it, and it has no change that a batch could span. */
  private static final String SESSION = "+03:30";

  private enum Shift {
    FROM_UTC, TO_UTC;

    String of(String operand, String zone) {
      String function = this == FROM_UTC ? "from_utc_timestamp" : "to_utc_timestamp";
      return function + "(" + operand + ", '" + zone + "')";
    }

    /** Spark's answer for {@code micros}. */
    long answer(long micros, String zone) {
      return this == FROM_UTC
          ? DateTimeUtils.fromUTCTime(micros, zone) : DateTimeUtils.toUTCTime(micros, zone);
    }

    /** Whether a kernel of {@code form} serves a batch of this range. */
    boolean served(String zone, ZoneForm form, long least, long greatest) {
      return this == FROM_UTC ? covered(zone, form, least, greatest)
          : coveredLocal(zone, form, least, greatest);
    }

    /** The function in {@code zone}, beside an output that a kernel computes under UTC too. */
    String query(String zone) {
      return "SELECT " + of("ts", zone) + " AS v, hour(ts) AS h FROM t";
    }
  }

  /**
   * Checks {@code shift} over {@code values} and returns each batch's status, which must be that of
   * a batch served exactly when the form covers its changes in the literal zone.
   */
  private static List<Integer> checkShift(Shift shift, String zone, ZoneForm form, int batchRows,
      List<Long> values, Consumer consumer) {
    String context = shift.of("ts", zone) + ": " + form + ", " + values.size() + " rows by "
        + batchRows + ", " + consumer;
    var fixture = fixture(values);
    Outcome outcome = under(SESSION, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned(shift.query(zone), fixture.columns()), fixture, conf, consumer,
        Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var live = values.subList(batch.start(), batch.start() + batch.rows()).stream()
          .filter(Objects::nonNull).mapToLong(Long::longValue).summaryStatistics();
      boolean served =
          live.getCount() == 0 || shift.served(zone, form, live.getMin(), live.getMax());
      assertEquals(served ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(),
          context + ", from row " + batch.start());
      statuses.add(batch.status());
    }
    return statuses;
  }

  @Test
  @DisplayName("from_utc_timestamp and to_utc_timestamp equal Spark's across every change of a "
      + "year in the zone they are given, in and out of time order, in each form")
  void shiftsAcrossTheChanges() {
    var statuses = new ArrayList<Integer>();
    for (ZoneForm form : ZoneForm.values()) {
      for (Consumer consumer : Consumer.values()) {
        for (Window w : WINDOWS) {
          List<Long> ordered = instants(w);
          statuses.addAll(checkShift(Shift.FROM_UTC, w.zone(), form, 64, ordered, consumer));
          statuses.addAll(checkShift(
              Shift.FROM_UTC, w.zone(), form, 10_000, shuffled(ordered), consumer));
        }
        for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
          List<Long> ordered = locals(year);
          statuses.addAll(checkShift(Shift.TO_UTC, year.zone(), form, 64, ordered, consumer));
          statuses.addAll(checkShift(
              Shift.TO_UTC, year.zone(), form, 10_000, shuffled(ordered), consumer));
        }
      }
    }
    long answered = statuses.stream().filter(s -> s == Batch.ANSWERED).count();
    long declined = statuses.size() - answered;
    assertTrue(answered > 100 && declined > 50, answered + " answered, " + declined);
  }

  @Test
  @DisplayName("a skipped and a repeated time, a zone given as an offset and one with no change "
      + "near give the answers of Spark, written out in seconds")
  void shiftsByHand() {
    record Row(Shift shift, String zone, long from, long to) {}
    for (Row r : List.of(
        // 02:30 on 14 March 2021, skipped, moves an hour later; 01:30 on 7 November is the first.
        new Row(Shift.TO_UTC, LOS_ANGELES, 1_615_689_000L, 1_615_717_800L),
        new Row(Shift.TO_UTC, LOS_ANGELES, 1_636_248_600L, 1_636_273_800L),
        // The seconds on both sides of the gap, and the two instants that are both 01:30.
        new Row(Shift.FROM_UTC, LOS_ANGELES, 1_615_715_999L, 1_615_687_199L),
        new Row(Shift.FROM_UTC, LOS_ANGELES, 1_615_716_000L, 1_615_690_800L),
        new Row(Shift.FROM_UTC, LOS_ANGELES, 1_636_273_800L, 1_636_248_600L),
        new Row(Shift.FROM_UTC, LOS_ANGELES, 1_636_277_400L, 1_636_248_600L),
        new Row(Shift.FROM_UTC, "+05:45", 0, 20_700),
        new Row(Shift.TO_UTC, "+05:45", 0, -20_700),
        // An hour of one digit, which Spark reads, and a region of one offset, five hours behind.
        new Row(Shift.FROM_UTC, "+1:00", 0, 3_600),
        new Row(Shift.TO_UTC, "Etc/GMT+5", 0, 18_000),
        new Row(Shift.FROM_UTC, "UTC", 7, 7),
        new Row(Shift.TO_UTC, "UTC", 7, 7),
        // Its last change was in 1986.
        new Row(Shift.FROM_UTC, "Asia/Kathmandu", 1_622_505_600L, 1_622_526_300L),
        new Row(Shift.TO_UTC, "Asia/Kathmandu", 1_622_526_300L, 1_622_505_600L))) {
      long from = r.from() * SECOND;
      assertEquals(r.to() * SECOND, r.shift().answer(from, r.zone()), r.toString());
      for (ZoneForm form : List.of(ZoneForm.STEPS_2, ZoneForm.LADDER)) {
        assertEquals(List.of(Batch.ANSWERED), checkShift(r.shift(), r.zone(), form, 64,
            Arrays.asList(from, null, from), Consumer.COLUMNS), r.toString());
      }
    }
  }

  @Test
  @DisplayName("what a null row holds changes no answer of from_utc_timestamp or "
      + "to_utc_timestamp, and a batch with no live row is served")
  void shiftsOfNulls() {
    garbageUnderNulls("SELECT " + Shift.FROM_UTC.of("ts", LOS_ANGELES) + " AS f, "
        + Shift.TO_UTC.of("ts", LOS_ANGELES) + " AS t, "
        + Shift.TO_UTC.of("ts", "+01:00") + " AS o FROM t", "TIMESTAMP");
    var none = new ArrayList<Long>(Collections.nCopies(65, null));
    for (Shift shift : Shift.values()) {
      for (String zone : List.of("UTC", "+01:00", LOS_ANGELES)) {
        assertEquals(List.of(Batch.ANSWERED),
            checkShift(shift, zone, ZoneForm.ONE, 1000, none, Consumer.COLUMNS), zone);
      }
    }
  }

  @Test
  @DisplayName("near an end of a long the two functions decline their batch by name, and Spark "
      + "answers it, or raises where its own answer is no long")
  void shiftsAtTheEnds() {
    record End(Shift shift, String zone, long value, int status, boolean raises) {}
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    long least = Long.MIN_VALUE;
    long greatest = Long.MAX_VALUE;
    String kathmandu = "Asia/Kathmandu";
    for (End end : List.of(
        // An instant within 18 hours of an end.
        new End(Shift.FROM_UTC, LOS_ANGELES, least + 18 * HOUR, Batch.ANSWERED, false),
        new End(Shift.FROM_UTC, LOS_ANGELES, least + 18 * HOUR - 1, args, false),
        new End(Shift.FROM_UTC, LOS_ANGELES, least, args, true),
        new End(Shift.FROM_UTC, LOS_ANGELES, greatest, args, false),
        new End(Shift.FROM_UTC, kathmandu, greatest, args, true),
        // A local time within 36.
        new End(Shift.TO_UTC, LOS_ANGELES, least + 36 * HOUR, Batch.ANSWERED, false),
        new End(Shift.TO_UTC, LOS_ANGELES, least + 36 * HOUR - 1, args, false),
        new End(Shift.TO_UTC, LOS_ANGELES, least, args, false),
        new End(Shift.TO_UTC, LOS_ANGELES, greatest, args, true),
        new End(Shift.TO_UTC, kathmandu, least, args, true),
        // Under one offset for ever, a value within 18 hours, whichever way.
        new End(Shift.FROM_UTC, "+01:00", greatest - 18 * HOUR, Batch.ANSWERED, false),
        new End(Shift.FROM_UTC, "+01:00", greatest - 18 * HOUR + 1, range, false),
        new End(Shift.FROM_UTC, "+01:00", greatest, range, true),
        new End(Shift.TO_UTC, "+01:00", least + 18 * HOUR - 1, range, false),
        new End(Shift.TO_UTC, "+01:00", least, range, true),
        // Under UTC every value is its own answer.
        new End(Shift.FROM_UTC, "UTC", least, Batch.ANSWERED, false),
        new End(Shift.TO_UTC, "UTC", greatest, Batch.ANSWERED, false))) {
      if (end.raises()) {
        assertThrows(ArithmeticException.class,
            () -> end.shift().answer(end.value(), end.zone()), end.toString());
      }
      var fixture = fixture(List.of(end.value()));
      // The session under UTC, whose hour declines no value.
      Outcome outcome = under("UTC", ZoneForm.STEPS_2, 1000,
          conf -> VarkaExpressionHarness.projection(end.toString(),
              planned(end.shift().query(end.zone()), fixture.columns()), fixture, conf,
              Consumer.ROWS, Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertEquals(end.status(), outcome.batches.getFirst().status(), end.toString());
      assertEquals(end.raises(), outcome.sparkRaised > 0, end.toString());
      assertEquals(end.raises(), !outcome.rowPathErrors.isEmpty(), end.toString());
    }
  }

  @Test
  @DisplayName("what reads from_utc_timestamp and to_utc_timestamp answers as Spark does, in a "
      + "session whose own zone changes too")
  void readersOfTheShifts() {
    for (Window w : WINDOWS) {
      var fixture = fixture(shuffled(instants(w)));
      String from = Shift.FROM_UTC.of("ts", w.zone());
      String to = Shift.TO_UTC.of("ts", w.zone());
      for (String list : List.of("hour(" + from + ") AS a, CAST(" + from + " AS DATE) AS b",
          "minute(" + to + ") AS a, hour(ts) AS b",
          // There and back, and through a second zone.
          Shift.TO_UTC.of(from, w.zone()) + " AS a, " + Shift.FROM_UTC.of(to, "Europe/Paris")
              + " AS b, hour(ts) AS c",
          "greatest(ts, " + from + ") AS a")) {
        String context = list + ": " + w;
        Outcome outcome = under("Australia/Lord_Howe", ZoneForm.LADDER, 10_000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), context + ": " + outcome.batches);
      }
      Outcome filter = under("Australia/Lord_Howe", ZoneForm.LADDER, 10_000,
          conf -> VarkaExpressionHarness.filter(w.toString(),
              VarkaHarnessPlans.condition(from + " <= " + to, fixture.columns()), fixture, conf));
      assertTrue(filter.ok(), String.join("\n", filter.findings));
      assertTrue(filter.served(), w + ": " + filter.batches);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // convert_timezone, from one zone it is given to another

  private static final String AMSTERDAM = "Europe/Amsterdam";

  private record Conversion(String source, String target) {

    String of(String operand) {
      return "convert_timezone('" + source + "', '" + target + "', " + operand + ")";
    }

    /** Spark's answer for {@code local}. */
    long answer(long local) {
      return DateTimeUtils.convertTimestampNtzToAnotherTz(source, target, local);
    }

    /**
     * Whether a kernel of {@code form} serves a batch of these local times: it covers what each of
     * the two nodes reads. The second reads instants that are known to 18 hours either way, or
     * exactly where the source zone has one offset.
     */
    boolean served(ZoneForm form, long least, long greatest) {
      ZoneRules from = rules(source);
      boolean fixed = from.isFixedOffset();
      long offset = fixed ? from.getOffset(Instant.EPOCH).getTotalSeconds() * SECOND : 0;
      long room = fixed ? 0 : 18 * HOUR;
      return Reach.ofLocals(source, least, greatest)
          .and(Reach.ofInstants(target, least - offset - room, greatest - offset + room))
          .servedBy(form);
    }

    /**
     * The local times of {@code year} around the source zone's gaps and overlaps, and those whose
     * instants are around the target's changes; some null.
     */
    List<Long> locals(int year) {
      var values = new TreeSet<Long>();
      var inSource = new ZoneYear(source, year);
      for (long local : inSource.localTimes()) {
        values.add(local);
      }
      for (long change : changes(target, inSource.first(), inSource.first() + 365 * DAY)) {
        for (long by : AROUND) {
          values.add(DateTimeUtils.fromUTCTime(change + by, source));
        }
      }
      var out = new ArrayList<Long>();
      for (long value : values) {
        out.add(out.size() % 7 == 3 ? null : (Long) value);
      }
      return out;
    }
  }

  /**
   * Checks {@code c} over {@code locals} and returns each batch's status, which must be that of a
   * batch served exactly when the form covers its changes in both zones.
   */
  private static List<Integer> checkConversion(
      Conversion c, ZoneForm form, int batchRows, List<Long> locals, Consumer consumer) {
    String context = c.of("ntz") + ": " + form + ", " + locals.size() + " rows by " + batchRows
        + ", " + consumer;
    var fixture = localFixture(locals);
    // The hour is an output that a kernel computes between two spellings of UTC too.
    String sql = "SELECT " + c.of("ntz") + " AS v, hour(ntz) AS h FROM t";
    Outcome outcome = under(SESSION, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned(sql, fixture.columns()), fixture, conf, consumer, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var live = locals.subList(batch.start(), batch.start() + batch.rows()).stream()
          .filter(Objects::nonNull).mapToLong(Long::longValue).summaryStatistics();
      boolean served = live.getCount() == 0 || c.served(form, live.getMin(), live.getMax());
      assertEquals(served ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(),
          context + ", from row " + batch.start());
      statuses.add(batch.status());
    }
    return statuses;
  }

  /** Two zones and a year in which one of them has a change, but for the pairs of one offset. */
  private record ConversionYear(Conversion zones, int year) {
    ConversionYear(String source, String target, int year) {
      this(new Conversion(source, target), year);
    }
  }

  private static final List<ConversionYear> CONVERSIONS = List.of(
      new ConversionYear(LOS_ANGELES, AMSTERDAM, 2021),
      new ConversionYear(AMSTERDAM, LOS_ANGELES, 2021),
      new ConversionYear(LOS_ANGELES, LOS_ANGELES, 2021),
      new ConversionYear(LOS_ANGELES, "UTC", 2021),
      new ConversionYear("UTC", LOS_ANGELES, 2021),
      new ConversionYear("UTC", "UTC", 2021),
      new ConversionYear("+05:45", LOS_ANGELES, 2021),
      new ConversionYear(LOS_ANGELES, "+05:45", 2021),
      new ConversionYear("+05:45", "-08:00", 2021),
      // Half an hour of daylight saving, and four changes in a year.
      new ConversionYear("Australia/Lord_Howe", "Africa/Casablanca", 2017),
      // A whole day skipped, alone and between equal zones.
      new ConversionYear("Pacific/Apia", "Asia/Kathmandu", 2011),
      new ConversionYear("Pacific/Apia", "Pacific/Apia", 2011),
      new ConversionYear("Asia/Kathmandu", "Australia/Lord_Howe", 1985),
      // Offsets that are no whole minute.
      new ConversionYear(LOS_ANGELES, "Africa/Monrovia", 1972),
      new ConversionYear(LOS_ANGELES, "Europe/Paris", 1883));

  @Test
  @DisplayName("convert_timezone equals Spark's across every gap, overlap and change of a year in "
      + "both of its zones, in and out of time order, in each form")
  void conversionsAcrossTheChanges() {
    var statuses = new ArrayList<Integer>();
    for (ConversionYear c : CONVERSIONS) {
      List<Long> ordered = c.zones().locals(c.year());
      for (ZoneForm form : ZoneForm.values()) {
        for (Consumer consumer : Consumer.values()) {
          statuses.addAll(checkConversion(c.zones(), form, 64, ordered, consumer));
          statuses.addAll(checkConversion(c.zones(), form, 10_000, shuffled(ordered), consumer));
        }
      }
      // The widest form serves each year whole, so every row above was a kernel's once.
      assertEquals(List.of(Batch.ANSWERED), checkConversion(
          c.zones(), ZoneForm.LADDER, 10_000, ordered, Consumer.COLUMNS), c.toString());
    }
    long answered = statuses.stream().filter(s -> s == Batch.ANSWERED).count();
    long declined = statuses.size() - answered;
    assertTrue(answered > 100 && declined > 50, answered + " answered, " + declined);
  }

  @Test
  @DisplayName("a time in a gap or an overlap of the source zone or of the target, equal zones and "
      + "zones of one offset give the answers of Spark, written out in seconds")
  void conversionsByHand() {
    record Row(String source, String target, long from, long to) {}
    for (Row r : List.of(
        // 02:30 on 14 March 2021, skipped, is an hour later: 11:30 there, and 03:30 at home.
        new Row(LOS_ANGELES, AMSTERDAM, 1_615_689_000L, 1_615_721_400L),
        new Row(LOS_ANGELES, LOS_ANGELES, 1_615_689_000L, 1_615_692_600L),
        // 01:30 on 7 November is the first of the two: 09:30 there, and itself at home.
        new Row(LOS_ANGELES, AMSTERDAM, 1_636_248_600L, 1_636_277_400L),
        new Row(LOS_ANGELES, LOS_ANGELES, 1_636_248_600L, 1_636_248_600L),
        // The seconds on both sides of the target's gap, and two instants that are both 02:30.
        new Row("UTC", AMSTERDAM, 1_616_893_199L, 1_616_896_799L),
        new Row("UTC", AMSTERDAM, 1_616_893_200L, 1_616_900_400L),
        new Row("UTC", AMSTERDAM, 1_635_640_200L, 1_635_647_400L),
        new Row("UTC", AMSTERDAM, 1_635_643_800L, 1_635_647_400L),
        // The other way: 02:30 on 28 March, skipped, and 02:30 on 31 October, the first.
        new Row(AMSTERDAM, LOS_ANGELES, 1_616_898_600L, 1_616_869_800L),
        new Row(AMSTERDAM, LOS_ANGELES, 1_635_647_400L, 1_635_615_000L),
        new Row(LOS_ANGELES, "UTC", 1_615_689_000L, 1_615_717_800L),
        new Row("+05:45", LOS_ANGELES, 1_622_526_300L, 1_622_480_400L),
        new Row(LOS_ANGELES, "+05:45", 1_622_480_400L, 1_622_526_300L),
        new Row("+05:45", "+05:45", 7, 7),
        new Row("UTC", "Etc/UTC", 7, 7),
        // An hour of one digit, which Spark reads, and a region five hours behind.
        new Row("+1:00", "Etc/GMT+5", 0, -21_600))) {
      var c = new Conversion(r.source(), r.target());
      long from = r.from() * SECOND;
      assertEquals(r.to() * SECOND, c.answer(from), r.toString());
      for (ZoneForm form : List.of(ZoneForm.STEPS_2, ZoneForm.LADDER)) {
        assertEquals(List.of(Batch.ANSWERED), checkConversion(
            c, form, 64, Arrays.asList(from, null, from), Consumer.COLUMNS), r.toString());
      }
    }
  }

  @Test
  @DisplayName("what a null row holds changes no answer of convert_timezone, and a batch with no "
      + "live row is served")
  void conversionsOfNulls() {
    garbageUnderNulls("SELECT " + new Conversion(LOS_ANGELES, "Asia/Kathmandu").of("ntz")
        + " AS a, " + new Conversion("+01:00", "Asia/Kathmandu").of("ntz") + " AS b, "
        + new Conversion("+01:00", "-08:00").of("ntz") + " AS c FROM t", "TIMESTAMP_NTZ");
    var none = new ArrayList<Long>(Collections.nCopies(65, null));
    for (ConversionYear c : CONVERSIONS) {
      assertEquals(List.of(Batch.ANSWERED), checkConversion(
          c.zones(), ZoneForm.ONE, 1000, none, Consumer.COLUMNS), c.toString());
    }
  }

  @Test
  @DisplayName("near an end of a long convert_timezone declines its batch by name, and Spark "
      + "answers it even where the instant is no long, or raises where its own answer is none")
  void conversionsAtTheEnds() {
    record End(String source, String target, long value, int status, boolean raises) {}
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    long least = Long.MIN_VALUE;
    long greatest = Long.MAX_VALUE;
    String kathmandu = "Asia/Kathmandu";
    for (End end : List.of(
        // From a zone whose offset changes, a local time within 36 hours of an end.
        new End(LOS_ANGELES, AMSTERDAM, least + 36 * HOUR, Batch.ANSWERED, false),
        new End(LOS_ANGELES, AMSTERDAM, least + 36 * HOUR - 1, args, false),
        new End(LOS_ANGELES, AMSTERDAM, greatest, args, true),
        new End(LOS_ANGELES, "+01:00", least + 36 * HOUR, Batch.ANSWERED, false),
        new End(LOS_ANGELES, "+01:00", least + 36 * HOUR - 1, args, false),
        // The instant is past the end, and the answer is the value itself.
        new End(LOS_ANGELES, LOS_ANGELES, greatest, args, false),
        new End(kathmandu, kathmandu, least, args, false),
        // From UTC, an instant within 18.
        new End("UTC", LOS_ANGELES, least + 18 * HOUR, Batch.ANSWERED, false),
        new End("UTC", LOS_ANGELES, least + 18 * HOUR - 1, args, false),
        new End("UTC", LOS_ANGELES, least, args, true),
        new End("UTC", kathmandu, greatest, args, true),
        // From another fixed offset the instant, here an hour before the local time, is known.
        new End("+01:00", LOS_ANGELES, least + 19 * HOUR, Batch.ANSWERED, false),
        new End("+01:00", LOS_ANGELES, least + 19 * HOUR - 1, args, false),
        new End("+01:00", LOS_ANGELES, greatest, args, false),
        // Between two fixed offsets each of the two sums has its guard.
        new End("+01:00", "+01:00", least + 19 * HOUR, Batch.ANSWERED, false),
        new End("+01:00", "+01:00", least + 19 * HOUR - 1, range, false),
        new End("+01:00", "+01:00", least, range, false),
        new End("+01:00", "+01:00", greatest - 18 * HOUR, Batch.ANSWERED, false),
        new End("+01:00", "+01:00", greatest - 18 * HOUR + 1, range, false),
        new End("+01:00", "-08:00", least, range, true),
        new End("UTC", "+01:00", greatest, range, true),
        // Between two spellings of UTC every value is its own answer.
        new End("UTC", "Etc/UTC", least, Batch.ANSWERED, false),
        new End("UTC", "Etc/UTC", greatest, Batch.ANSWERED, false))) {
      var c = new Conversion(end.source(), end.target());
      if (end.raises()) {
        assertThrows(ArithmeticException.class, () -> c.answer(end.value()), end.toString());
      }
      var fixture = localFixture(List.of(end.value()));
      Outcome outcome = under(SESSION, ZoneForm.STEPS_2, 1000,
          conf -> VarkaExpressionHarness.projection(end.toString(),
              planned("SELECT " + c.of("ntz") + " AS v, hour(ntz) AS h FROM t",
                  fixture.columns()), fixture, conf, Consumer.ROWS, Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertEquals(end.status(), outcome.batches.getFirst().status(), end.toString());
      assertEquals(end.raises(), outcome.sparkRaised > 0, end.toString());
      assertEquals(end.raises(), !outcome.rowPathErrors.isEmpty(), end.toString());
    }
  }

  @Test
  @DisplayName("with no source zone convert_timezone reads the session's, and what reads the "
      + "function answers as Spark does")
  void readersOfTheConversions() {
    for (ConversionYear c : CONVERSIONS) {
      String source = c.zones().source();
      String target = c.zones().target();
      String call = c.zones().of("ntz");
      var fixture = localFixture(shuffled(c.zones().locals(c.year())));
      for (String list : List.of(
          "convert_timezone('" + target + "', ntz) AS a, hour(ntz) AS b",
          "hour(" + call + ") AS a, CAST(" + call + " AS DATE) AS b",
          // There and back, and as an instant of the session's zone.
          new Conversion(target, source).of(call) + " AS a, hour(ntz) AS b",
          "CAST(" + call + " AS TIMESTAMP) AS a, greatest(ntz, " + call + ") AS b")) {
        String context = list + ": " + c;
        Outcome outcome = under(source, ZoneForm.LADDER, 10_000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), context + ": " + outcome.batches);
      }
      Outcome filter = under(source, ZoneForm.LADDER, 10_000,
          conf -> VarkaExpressionHarness.filter(c.toString(),
              VarkaHarnessPlans.condition(call + " <= ntz", fixture.columns()), fixture, conf));
      assertTrue(filter.ok(), String.join("\n", filter.findings));
      assertTrue(filter.served(), c + ": " + filter.batches);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // date_trunc

  /** The units of {@code date_trunc}, each with {@code DateTimeUtils}' level of it. */
  private static final Map<String, Integer> LEVELS = new TreeMap<>();

  static {
    for (String unit : List.of("MICROSECOND", "MILLISECOND", "SECOND", "MINUTE", "HOUR", "DAY",
        "WEEK", "MONTH", "QUARTER", "YEAR")) {
      LEVELS.put(unit, DateTimeUtils.parseTruncLevel(UTF8String.fromString(unit)));
    }
  }

  /** What Spark cuts {@code micros} to. */
  private static long cut(long micros, String unit, String zone) {
    return DateTimeUtils.truncTimestamp(micros, LEVELS.get(unit), DateTimeUtils.getZoneId(zone));
  }

  /**
   * Checks {@code date_trunc} to {@code unit} over {@code instants}, beside an output that a kernel
   * computes for every unit, and returns each batch's status. A batch is served where the form
   * covers the changes of the zone from three days before the cut of the batch's least value to
   * three days after its greatest: more than the kernel's own ranges are wide. Any other batch may
   * be declined for its changes, and for nothing else.
   */
  private static List<Integer> checkCut(String unit, String zone, ZoneForm form, int batchRows,
      List<Long> instants) {
    String context = unit + ": " + zone + ", " + form + ", by " + batchRows;
    var fixture = fixture(instants);
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned("SELECT date_trunc('" + unit + "', ts) AS v, hour(ts) AS h FROM t",
            fixture.columns()), fixture, conf, Consumer.COLUMNS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var live = instants.subList(batch.start(), batch.start() + batch.rows()).stream()
          .filter(Objects::nonNull).mapToLong(Long::longValue).summaryStatistics();
      String where = context + ", from row " + batch.start();
      if (live.getCount() == 0 || coveredLocal(zone, form,
          cut(live.getMin() - 3 * DAY, unit, zone) - 3 * DAY, live.getMax() + 3 * DAY)) {
        assertEquals(Batch.ANSWERED, batch.status(), where);
      } else if (batch.status() != Batch.ANSWERED) {
        assertEquals(VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(), where);
      }
      statuses.add(batch.status());
    }
    return statuses;
  }

  @Test
  @DisplayName("date_trunc to each unit equals Spark's across every change of a year, in and out "
      + "of time order, and in each form for a day and a year")
  void cutsAcrossTheChanges() {
    var years = new ArrayList<Map.Entry<String, List<Long>>>();
    WINDOWS.forEach(w -> years.add(Map.entry(w.zone(), instants(w))));
    VarkaLocalLineKernels.YEARS.forEach(
        y -> years.add(Map.entry(y.zone(), instantsBeforeDays(y))));
    var ofForms = new ArrayList<Integer>();
    for (var year : years) {
      String zone = year.getKey();
      List<Long> ordered = year.getValue();
      List<Long> instants = shuffled(ordered);
      for (String unit : LEVELS.keySet()) {
        checkCut(unit, zone, ZoneForm.LADDER, 64, ordered);
        checkCut(unit, zone, ZoneForm.LADDER, 10_000, instants);
      }
      for (ZoneForm form : VarkaZoneLadder.RUNGS) {
        ofForms.addAll(checkCut("DAY", zone, form, 64, ordered));
        ofForms.addAll(checkCut("YEAR", zone, form, 10_000, instants));
      }
    }
    long answered = ofForms.stream().filter(s -> s == Batch.ANSWERED).count();
    long declined = ofForms.size() - answered;
    assertTrue(answered > 100 && declined > 10, answered + " answered, " + declined);
  }

  @Test
  @DisplayName("a year of instants in no order, as one batch, is served for every unit")
  void cutsServeAYear() {
    var year = new Window(LOS_ANGELES, "2021-01-01", "2022-01-01");
    for (String unit : LEVELS.keySet()) {
      assertEquals(List.of(Batch.ANSWERED), checkCut(
          unit, LOS_ANGELES, ZoneForm.LADDER, 10_000, shuffled(instants(year))), unit);
    }
  }

  @Test
  @DisplayName("a cut into a repeated time keeps the row's own offset, and one into a skipped "
      + "midnight is the length of the gap later to a day and the gap's end above it")
  void cutsByHand() {
    record Cut(String unit, String zone, String from, String to) {}
    for (Cut c : List.of(
        // The first of November 2020 began twice. Noon of the 20th has the second one's offset.
        new Cut("MONTH", "America/Havana", "2020-11-20T17:00:00Z", "2020-11-01T05:00:00Z"),
        new Cut("DAY", "America/Havana", "2020-11-01T04:30:00Z", "2020-11-01T04:00:00Z"),
        new Cut("DAY", "America/Havana", "2020-11-01T17:00:00Z", "2020-11-01T05:00:00Z"),
        // Both hours that began at 01:00 on 7 November 2021.
        new Cut("HOUR", LOS_ANGELES, "2021-11-07T08:30:00Z", "2021-11-07T08:00:00Z"),
        new Cut("HOUR", LOS_ANGELES, "2021-11-07T09:30:00Z", "2021-11-07T09:00:00Z"),
        // 23:30 on 30 March 1919 to 00:30 was skipped: the Monday began at 00:30.
        new Cut("WEEK", "America/Montreal", "1919-04-02T16:00:00Z", "1919-03-31T04:30:00Z"),
        new Cut("WEEK", "America/Montreal", "1919-03-31T04:30:00Z", "1919-03-31T04:30:00Z"),
        // And to a day midnight moves the whole hour on, to 01:00, which is past a row of 00:45.
        new Cut("DAY", "America/Montreal", "1919-03-31T04:45:00Z", "1919-03-31T05:00:00Z"),
        new Cut("DAY", "America/Sao_Paulo", "2018-11-04T14:00:00Z", "2018-11-04T03:00:00Z"),
        // A quarter of an hour was skipped at the midnight that began 1986.
        new Cut("YEAR", "Asia/Kathmandu", "1986-06-01T00:00:00Z", "1985-12-31T18:30:00Z"),
        // Before the epoch, and in a zone of one offset.
        new Cut("MINUTE", "UTC", "1969-12-31T23:59:59.999999Z", "1969-12-31T23:59:00Z"),
        new Cut("MILLISECOND", LOS_ANGELES, "1969-12-31T23:59:59.999999Z",
            "1969-12-31T23:59:59.999Z"),
        new Cut("SECOND", LOS_ANGELES, "1880-01-01T00:00:00.000001Z", "1880-01-01T00:00:00Z"),
        new Cut("QUARTER", "+05:30", "2021-06-30T18:29:59Z", "2021-03-31T18:30:00Z"),
        new Cut("QUARTER", "+05:30", "2021-06-30T18:30:00Z", "2021-06-30T18:30:00Z"))) {
      long from = DateTimeUtils.instantToMicros(Instant.parse(c.from()));
      assertEquals(DateTimeUtils.instantToMicros(Instant.parse(c.to())),
          cut(from, c.unit(), c.zone()), c.toString());
      assertEquals(List.of(Batch.ANSWERED), checkCut(c.unit(), c.zone(), ZoneForm.LADDER, 64,
          Arrays.asList(from, null, from)), c.toString());
    }
  }

  @Test
  @DisplayName("what a null row holds changes no answer of date_trunc, and a batch with no live "
      + "row is served")
  void cutsOfNulls() {
    garbageUnderNulls("SELECT date_trunc('SECOND', ts) AS s, date_trunc('HOUR', ts) AS h, "
        + "date_trunc('DAY', ts) AS d, date_trunc('WEEK', ts) AS w, "
        + "date_trunc('MONTH', ts) AS m FROM t", "TIMESTAMP");
    var none = new ArrayList<Long>(Collections.nCopies(65, null));
    for (String unit : LEVELS.keySet()) {
      for (String zone : List.of("UTC", "+01:00", LOS_ANGELES)) {
        assertEquals(List.of(Batch.ANSWERED),
            checkCut(unit, zone, ZoneForm.ONE, 1000, none), unit + ", " + zone);
      }
    }
  }

  @Test
  @DisplayName("near an end of a long, or past the calendar's days, date_trunc declines its batch "
      + "by name, and Spark answers it or raises")
  void cutsAtTheEnds() {
    record End(String unit, String zone, long value, int status) {}
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    int overflow = VarkaFusedKernel.STATUS_INT_OVERFLOW;
    long least = Long.MIN_VALUE;
    long greatest = Long.MAX_VALUE;
    // Midnight of 16 August 33134, one past the calendar lowering's last day.
    long past = 11_382_644 * DAY;
    int raised = 0;
    for (End end : List.of(
        new End("MICROSECOND", "UTC", least, Batch.ANSWERED),
        // The start of the least long's second, or of its day, is no long.
        new End("SECOND", "UTC", least, overflow),
        new End("SECOND", LOS_ANGELES, least, overflow),
        new End("DAY", "UTC", least, overflow),
        new End("WEEK", "UTC", least, range),
        new End("MONTH", "UTC", least, range),
        new End("SECOND", LOS_ANGELES, greatest, Batch.ANSWERED),
        new End("DAY", "UTC", greatest, Batch.ANSWERED),
        new End("WEEK", "UTC", greatest, Batch.ANSWERED),
        new End("MONTH", "UTC", greatest, range),
        new End("MONTH", "UTC", past - 1, Batch.ANSWERED),
        new End("MONTH", "UTC", past, range),
        new End("DAY", LOS_ANGELES, least, args),
        new End("DAY", LOS_ANGELES, greatest, args),
        // The offset's guard declines it. The checked difference beside it does not overflow.
        new End("HOUR", "+01:00", greatest, RANGE_BESIDE_CHECK))) {
      boolean raises = false;
      try {
        cut(end.value(), end.unit(), end.zone());
      } catch (ArithmeticException e) {
        raises = true;
        raised++;
      }
      var fixture = fixture(List.of(end.value()));
      Outcome outcome = under(end.zone(), ZoneForm.STEPS_2, 1000,
          conf -> VarkaExpressionHarness.projection(end.toString(),
              planned("SELECT date_trunc('" + end.unit() + "', ts) AS v, ts > TIMESTAMP "
                  + "'2021-01-01 00:00:00' AS b FROM t", fixture.columns()), fixture, conf,
              Consumer.ROWS, Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertStatus(end.status(), outcome, end.toString());
      assertEquals(raises, outcome.sparkRaised > 0, end.toString());
      assertEquals(raises, !outcome.rowPathErrors.isEmpty(), end.toString());
    }
    assertTrue(raised >= 3, raised + " raised");
  }

  @Test
  @DisplayName("what reads date_trunc answers as Spark does, in a projection and in a filter")
  void readersOfTheCut() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      var fixture = fixture(shuffled(instantsBeforeDays(year)));
      for (String list : List.of(
          "date_trunc('DAY', ts) = ts AS a, ts - date_trunc('DAY', ts) AS b",
          "greatest(ts, date_trunc('HOUR', ts)) AS a, date_trunc('MONTH', ts) < ts AS b",
          "date_trunc('DAY', ts + INTERVAL '1' HOUR) AS a, date_trunc('WEEK', ts) AS b")) {
        String context = list + ": " + year;
        Outcome outcome = under(year.zone(), ZoneForm.LADDER, 10_000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), context + ": " + outcome.batches);
      }
      Outcome filter = under(year.zone(), ZoneForm.LADDER, 10_000,
          conf -> VarkaExpressionHarness.filter(year.toString(), VarkaHarnessPlans.condition(
              "date_trunc('DAY', ts) = date_trunc('HOUR', ts)", fixture.columns()), fixture,
              conf));
      assertTrue(filter.ok(), String.join("\n", filter.findings));
      assertTrue(filter.served(), year + ": " + filter.batches);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // From a day to its first instant

  private static final String DAY_TO_TIMESTAMP = "SELECT CAST(d AS TIMESTAMP) AS c, "
      + "try_cast(d AS TIMESTAMP) AS t FROM t";

  private static VarkaHarnessPlans.Fixture dayFixture(List<Integer> days) {
    var rows = new ArrayList<Object[]>();
    for (int i = 0; i < days.size(); i++) {
      rows.add(new Object[] {i, days.get(i)});
    }
    return VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS DATE)) AS v(rid, d)", rows).fixture();
  }

  /**
   * Checks the cast over {@code days} and returns each batch's status: a batch is served exactly
   * when the form covers the gaps and overlaps that its midnights touch.
   */
  private static List<Integer> checkDays(String zone, ZoneForm form, int batchRows,
      List<Integer> days, Consumer consumer) {
    String context = zone + ", " + form + ", " + days.size() + " days by " + batchRows + ", "
        + consumer;
    var fixture = dayFixture(days);
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned(DAY_TO_TIMESTAMP, fixture.columns()), fixture, conf, consumer,
        Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var live = days.subList(batch.start(), batch.start() + batch.rows()).stream()
          .filter(Objects::nonNull).mapToInt(Integer::intValue).summaryStatistics();
      boolean served = live.getCount() == 0
          || coveredLocal(zone, form, live.getMin() * DAY, live.getMax() * DAY);
      assertEquals(served ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(),
          context + ", from row " + batch.start());
      statuses.add(batch.status());
    }
    return statuses;
  }

  /** Every day of a year in an order that mixes them, each seventh null where asked. */
  private static List<Integer> days(ZoneYear year, boolean nulls) {
    int first = (int) (year.first() / DAY);
    var days = new ArrayList<Integer>();
    for (int i = 0; i < 366; i++) {
      days.add(nulls && i % 7 == 3 ? null : (Integer) (first + i * 151 % 366));
    }
    return days;
  }

  @Test
  @DisplayName("the cast of a DATE equals Spark's on every day of a year, in each form, with ANSI "
      + "on and off")
  void daysOfTheYears() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      for (ZoneForm form : ZoneForm.values()) {
        for (int batchRows : new int[] {64, 10_000}) {
          checkDays(year.zone(), form, batchRows, days(year, false), Consumer.COLUMNS);
          checkDays(year.zone(), form, batchRows, days(year, true), Consumer.ROWS);
        }
      }
      SQLConf conf = SQLConf.get().clone();
      conf.setConfString(SQLConf.ANSI_ENABLED().key(),
          Boolean.toString(!SQLConf.get().ansiEnabled()));
      assertEquals(List.of(Batch.ANSWERED), VarkaCoverageHarnessSuite.withConf(conf,
          () -> checkDays(
              year.zone(), ZoneForm.LADDER, 10_000, days(year, true), Consumer.COLUMNS)));
    }
  }

  @Test
  @DisplayName("a day whose midnight is skipped begins at the end of the gap, and one whose "
      + "midnight is repeated at the first of the two")
  void skippedAndRepeatedMidnights() {
    record First(String zone, String day, String instant) {}
    for (First f : List.of(
        // The clocks went from 00:00 to 01:00.
        new First("America/Sao_Paulo", "2018-11-04", "2018-11-04T03:00:00Z"),
        new First("Asia/Beirut", "2021-03-28", "2021-03-27T22:00:00Z"),
        new First("Africa/Cairo", "2023-04-28", "2023-04-27T22:00:00Z"),
        new First("America/Havana", "2021-03-14", "2021-03-14T05:00:00Z"),
        // From 23:30 to 00:30: the one midnight here that the earlier offset gets wrong.
        new First("America/Toronto", "1919-03-31", "1919-03-31T04:30:00Z"),
        // The day that is in no calendar there begins where the next one does.
        new First("Pacific/Apia", "2011-12-30", "2011-12-30T10:00:00Z"),
        new First("Pacific/Apia", "2011-12-31", "2011-12-30T10:00:00Z"),
        // 00:00 to 01:00 twice.
        new First("America/Havana", "2021-11-07", "2021-11-07T04:00:00Z"))) {
      int day = (int) LocalDate.parse(f.day()).toEpochDay();
      var zone = DateTimeUtils.getZoneId(f.zone());
      assertEquals(DateTimeUtils.instantToMicros(Instant.parse(f.instant())),
          DateTimeUtils.daysToMicros(day, zone), f.toString());
      assertEquals(1, VarkaLocalLineKernels.touched(f.zone(), day * DAY, day * DAY).size()
          + (f.day().equals("2011-12-31") ? 1 : 0), f.toString());
      for (List<Integer> days : List.of(List.of(day), List.of(day - 1, day, day + 1))) {
        assertEquals(List.of(Batch.ANSWERED),
            checkDays(f.zone(), ZoneForm.LADDER, 64, days, Consumer.COLUMNS), f.toString());
      }
    }
    int toronto = (int) LocalDate.parse("1919-03-31").toEpochDay();
    var zone = DateTimeUtils.getZoneId("America/Toronto");
    assertEquals(30 * MINUTE, DateTimeUtils.convertTz(toronto * DAY, zone,
        DateTimeUtils.getZoneId("UTC")) - DateTimeUtils.daysToMicros(toronto, zone));
  }

  @Test
  @DisplayName("the cast of a DATE serves both ends of Spark's range and a batch with no live row, "
      + "and declines the least day whose midnight is a long but under UTC")
  void daysAtTheEnds() {
    int first = (int) LocalDate.of(1, 1, 1).toEpochDay();
    int last = (int) LocalDate.of(9999, 12, 31).toEpochDay();
    for (String zone : List.of("UTC", "+01:00", LOS_ANGELES, "Africa/Monrovia")) {
      for (List<Integer> days : List.of(Arrays.asList(first, null, first),
          Arrays.asList(last, null, last), Collections.nCopies(65, (Integer) null))) {
        assertEquals(List.of(Batch.ANSWERED),
            checkDays(zone, ZoneForm.LADDER, 1000, days, Consumer.COLUMNS), zone);
      }
    }
    // Four hours from the end of a long: Spark's own answers are longs west of Greenwich.
    int least = (int) (Long.MIN_VALUE / DAY);
    for (var end : Map.of("UTC", Batch.ANSWERED, "+01:00",
        VarkaFusedKernel.STATUS_VALUE_RANGE, LOS_ANGELES,
        VarkaKernelRunner.STATUS_BATCH_ARGS).entrySet()) {
      var fixture = dayFixture(List.of(least));
      Outcome outcome = under(end.getKey(), ZoneForm.LADDER, 1000,
          conf -> VarkaExpressionHarness.projection(end.getKey(),
              planned(DAY_TO_TIMESTAMP, fixture.columns()), fixture, conf, Consumer.ROWS,
              Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertEquals(end.getValue(), outcome.batches.getFirst().status(), end.getKey());
    }
  }

  @Test
  @DisplayName("a day compared with an instant and read back through the zone answers as Spark "
      + "does, around each day's first instant")
  void readersOfTheDay() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      var zone = DateTimeUtils.getZoneId(year.zone());
      var rows = new ArrayList<Object[]>();
      for (Integer day : days(year, true)) {
        int i = rows.size();
        // The day's first instant, and a microsecond either side of it.
        Long ts = day == null ? (Long) year.first()
            : i % 11 == 5 ? null : (Long) (DateTimeUtils.daysToMicros(day, zone) + i % 3 - 1);
        rows.add(new Object[] {i, day, ts});
      }
      var fixture = VarkaHarnessCases.source(
          "SELECT * FROM VALUES (0, CAST(NULL AS DATE), CAST(NULL AS TIMESTAMP)) AS v(rid, d, ts)",
          rows).fixture();
      for (String condition : List.of("d <= ts", "d < ts", "d = ts", "ts >= d")) {
        Outcome filter = under(year.zone(), ZoneForm.LADDER, 10_000,
            conf -> VarkaExpressionHarness.filter(year + ", " + condition,
                VarkaHarnessPlans.condition(condition, fixture.columns()), fixture, conf));
        assertTrue(filter.ok(), String.join("\n", filter.findings));
        assertTrue(filter.served() && !filter.sparkTrue.isEmpty(), year + ", " + condition);
      }
      // A skipped midnight reads back as the hour the day began at.
      String sql = "SELECT hour(CAST(d AS TIMESTAMP)) AS h, "
          + "CAST(CAST(d AS TIMESTAMP) AS DATE) AS e, "
          + "greatest(CAST(d AS TIMESTAMP), ts) AS g, d > ts AS b FROM t";
      Outcome outcome = under(year.zone(), ZoneForm.LADDER, 10_000,
          conf -> VarkaExpressionHarness.projection(year.toString(),
              planned(sql, fixture.columns()), fixture, conf, Consumer.COLUMNS));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertTrue(outcome.answered > 0 && outcome.declined == 0, year + ": " + outcome.batches);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // An instant plus a literal of days

  /**
   * Instants of a year for a sum of one or seven days either way, some null: every sixth hour, and
   * for each change those whose local time, that many days on, is an end of the change's window, a
   * microsecond from one or its middle, from either of its two offsets.
   */
  private static List<Long> instantsBeforeDays(ZoneYear year) {
    var values = new TreeSet<Long>();
    for (long at = year.first(); at < year.first() + 365 * DAY; at += 6 * HOUR) {
      values.add(at);
    }
    for (var w : year.windows()) {
      for (long edge : new long[] {w.lo(), (w.lo() + w.hi()) / 2, w.hi()}) {
        for (long offset : new long[] {w.before(), w.after()}) {
          for (int days : new int[] {0, 1, -1, 7, -7}) {
            for (long tick = -1; tick <= 1; tick++) {
              values.add(edge - offset - days * DAY + tick);
            }
          }
        }
      }
    }
    var out = new ArrayList<Long>();
    for (long value : values) {
      out.add(out.size() % 7 == 3 ? null : (Long) value);
    }
    return out;
  }

  /**
   * Checks {@code sql} over {@code instants} and returns each batch's status. A batch is served
   * exactly when the form covers the changes that the instants span and those that the local times
   * {@code days} on touch, which are known to 18 hours either way.
   */
  private static List<Integer> checkDaysOn(String sql, int days, String zone, ZoneForm form,
      int batchRows, List<Long> instants) {
    String context = sql + ": " + zone + ", " + form + ", by " + batchRows;
    var fixture = fixture(instants);
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned("SELECT " + sql + " AS v FROM t", fixture.columns()), fixture, conf,
        Consumer.COLUMNS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var live = instants.subList(batch.start(), batch.start() + batch.rows()).stream()
          .filter(Objects::nonNull).mapToLong(Long::longValue).summaryStatistics();
      boolean served = live.getCount() == 0
          || Reach.ofInstants(zone, live.getMin(), live.getMax())
              .and(Reach.ofLocals(zone, live.getMin() - 18 * HOUR + days * DAY,
                  live.getMax() + 18 * HOUR + days * DAY))
              .servedBy(form);
      assertEquals(served ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(),
          context + ", from row " + batch.start());
      statuses.add(batch.status());
    }
    return statuses;
  }

  /** Sums and the whole days of each. */
  private static final Map<String, Integer> SUMS = Map.of(
      "ts + INTERVAL '1' DAY", 1,
      "ts - INTERVAL '1' DAY", -1,
      "ts + INTERVAL '7' DAY", 7,
      "ts + INTERVAL '-7' DAY", -7,
      "ts + INTERVAL '1 02:30:00' DAY TO SECOND", 1,
      "ts + INTERVAL '-1 02:30:00' DAY TO SECOND", -1);

  @Test
  @DisplayName("ts plus and minus a literal of days, with a time part or not, equals Spark's "
      + "across every change of a year")
  void daysOnAcrossTheChanges() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      List<Long> ordered = instantsBeforeDays(year);
      List<Long> instants = shuffled(ordered);
      SUMS.forEach((sum, days) -> {
        assertEquals(List.of(Batch.ANSWERED),
            checkDaysOn(sum, days, year.zone(), ZoneForm.LADDER, 10_000, instants), sum);
        checkDaysOn(sum, days, year.zone(), ZoneForm.LADDER, 64, ordered);
      });
      for (ZoneForm form : VarkaZoneLadder.RUNGS) {
        checkDaysOn("ts + INTERVAL '1' DAY", 1, year.zone(), form, 64, ordered);
        checkDaysOn("ts - INTERVAL '1' DAY", -1, year.zone(), form, 10_000, instants);
      }
    }
  }

  @Test
  @DisplayName("a day into a repeated hour keeps the offset it came with, one into a skipped hour "
      + "moves later, and one across a change is not 24 hours")
  void dayOnInLosAngeles() {
    record Day(String from, int days, String to) {}
    var zone = DateTimeUtils.getZoneId(LOS_ANGELES);
    for (Day d : List.of(
        // 01:30 on the day before the clocks went back, and on the day after it.
        new Day("2021-11-06T08:30:00Z", 1, "2021-11-07T08:30:00Z"),
        new Day("2021-11-08T09:30:00Z", -1, "2021-11-07T09:30:00Z"),
        // 02:30 on the day before the clocks went forward, and on the day after it.
        new Day("2021-03-13T10:30:00Z", 1, "2021-03-14T10:30:00Z"),
        new Day("2021-03-15T09:30:00Z", -1, "2021-03-14T10:30:00Z"),
        // 20:00 to 20:00: 25 hours, and 23.
        new Day("2021-11-07T03:00:00Z", 1, "2021-11-08T04:00:00Z"),
        new Day("2021-03-14T04:00:00Z", 1, "2021-03-15T03:00:00Z"))) {
      long from = DateTimeUtils.instantToMicros(Instant.parse(d.from()));
      assertEquals(DateTimeUtils.instantToMicros(Instant.parse(d.to())),
          DateTimeUtils.timestampAddDayTime(from, d.days() * DAY, zone), d.toString());
      String sum = "ts + INTERVAL '" + d.days() + "' DAY";
      for (ZoneForm form : List.of(ZoneForm.LADDER, ZoneForm.STEPS_2, ZoneForm.STEPS_8)) {
        assertEquals(List.of(Batch.ANSWERED),
            checkDaysOn(sum, d.days(), LOS_ANGELES, form, 64, List.of(from)), d.toString());
      }
    }
  }

  @Test
  @DisplayName("the fields and the date of ts plus days equal Spark's across every change, alone "
      + "and beside other readers of the local time")
  void readersOfDaysOn() {
    List<String> lists = List.of(
        "hour(ts + INTERVAL '1' DAY) AS a, minute(ts + INTERVAL '1' DAY) AS b",
        "hour(ts - INTERVAL '1' DAY) AS a, CAST(ts - INTERVAL '1' DAY AS DATE) AS b",
        "hour(ts + INTERVAL '-1 02:30:00' DAY TO SECOND) AS a",
        // The sum of a sum, whose second local time is of a computed instant.
        "ts + INTERVAL '1' DAY + INTERVAL '-1' DAY AS a",
        "hour(ts) AS a, ts + INTERVAL '1' DAY AS b, CAST(ts AS DATE) AS c",
        "greatest(ts, ts + INTERVAL '-7' DAY) AS a, ts + INTERVAL '1' DAY > ts AS b");
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      List<Long> instants = shuffled(instantsBeforeDays(year));
      var fixture = fixture(instants);
      for (String list : lists) {
        String context = list + ": " + year;
        Outcome outcome = under(year.zone(), ZoneForm.LADDER, 10_000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertEquals(0, outcome.residual, context);
        assertTrue(outcome.answered > 0 && outcome.declined == 0, context);
      }
    }
  }

  @Test
  @DisplayName("ts plus a day near an end of a long declines its batch by name, and Spark answers "
      + "it; one row, equal rows and none live are served")
  void daysOnAtTheEnds() {
    record End(String zone, long instant) {}
    for (End end : List.of(new End(LOS_ANGELES, Long.MIN_VALUE + 1),
        new End("Asia/Kathmandu", Long.MAX_VALUE - 2 * DAY))) {
      var fixture = fixture(List.of(end.instant()));
      Outcome outcome = under(end.zone(), ZoneForm.LADDER, 1000,
          conf -> VarkaExpressionHarness.projection(end.toString(),
              planned("SELECT ts + INTERVAL '1' DAY AS v FROM t", fixture.columns()), fixture,
              conf, Consumer.ROWS, Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertEquals(VarkaKernelRunner.STATUS_BATCH_ARGS, outcome.batches.getFirst().status(),
          end.toString());
    }
    long june = LocalDate.parse("2021-06-08").toEpochDay() * DAY;
    var none = new ArrayList<Long>(Collections.nCopies(65, null));
    for (String zone : List.of("UTC", "+01:00", LOS_ANGELES)) {
      for (List<Long> instants :
          List.of(List.of(june), Collections.nCopies(65, june), none)) {
        // With no step too: the kept offset is computed and nobody reads it.
        for (ZoneForm form : List.of(ZoneForm.ONE, ZoneForm.LADDER)) {
          assertEquals(List.of(Batch.ANSWERED),
              checkDaysOn("ts + INTERVAL '1' DAY", 1, zone, form, 1000, instants), zone);
        }
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // An instant plus a column of intervals or of counts

  /**
   * A row of a timestamp, a day-time interval in microseconds and a count, each maybe null. The
   * count is the year-month interval {@code ym} too, in months, and the {@code BIGINT} {@code l}.
   */
  private record Sum(Long ts, Long dt, Integer q) {}

  private static VarkaHarnessPlans.Fixture sumFixture(List<Sum> sums) {
    var rows = new ArrayList<Object[]>();
    for (Sum sum : sums) {
      rows.add(new Object[] {rows.size(), sum.ts(), sum.dt(), sum.q(), sum.q(),
          sum.q() == null ? null : (Long) (long) sum.q()});
    }
    return VarkaHarnessCases.source("SELECT * FROM VALUES (0, CAST(NULL AS TIMESTAMP), "
        + "CAST(NULL AS INTERVAL DAY TO SECOND), CAST(NULL AS INT), "
        + "CAST(NULL AS INTERVAL YEAR TO MONTH), CAST(NULL AS BIGINT)) "
        + "AS v(rid, ts, dt, q, ym, l)", rows)
        .fixture();
  }

  /** An output, and the whole days or the months by which it moves the local time of a row. */
  private record Moved(String sql, boolean months, Function<Sum, Long> count) {
    Moved(String sql, Function<Sum, Long> days) {
      this(sql, false, days);
    }

    /** {@code local} moved by {@code count}. */
    long on(long local, long count) {
      return months ? monthsOn(local, (int) count) : local + count * DAY;
    }
  }

  /** {@code local} with its date moved by {@code months} and its time of day kept. */
  private static long monthsOn(long local, int months) {
    int day = (int) Math.floorDiv(local, DAY);
    return DateTimeUtils.dateAddMonths(day, months) * DAY + Math.floorMod(local, DAY);
  }

  private static final Moved PLUS =
      new Moved("ts + dt", s -> s.dt() == null ? null : (Long) (s.dt() / DAY));
  private static final Moved MINUS =
      new Moved("ts - dt", s -> s.dt() == null ? null : (Long) (-s.dt() / DAY));
  private static final Moved DAYS =
      new Moved("timestampadd(DAY, q, ts)", s -> s.q() == null ? null : (Long) (long) s.q());
  private static final Moved WEEKS =
      new Moved("timestampadd(WEEK, q, ts)", s -> s.q() == null ? null : (Long) (7L * s.q()));
  /** It reads no zone, so it asks for no changes. */
  private static final Moved HOURS = new Moved("timestampadd(HOUR, q, ts)", s -> null);

  /** The lists of the tests, two outputs a kernel. */
  private static final List<List<Moved>> COLUMN_SUMS =
      List.of(List.of(PLUS, MINUS), List.of(DAYS, HOURS), List.of(WEEKS, PLUS));

  /**
   * Rows of a year, by their instants: one every sixth hour, and for each change those whose local
   * time, moved by the whole days of the interval, is an end of the change's window, a microsecond
   * from one or its middle, from either of its two offsets. Each of the second kind has the
   * interval in both signs, so {@code ts + dt} and {@code ts - dt} both land there, and the count
   * of its days or of its weeks. Every sixth row is followed by one with a null.
   */
  private static List<Sum> sums(ZoneYear year) {
    // Under a day, a day, one and a half and a week and some hours, either way.
    long[] intervals = {0, 1, -1, 23 * HOUR, -23 * HOUR, DAY, -DAY, 36 * HOUR, -36 * HOUR,
        7 * DAY + 5 * HOUR / 2, -7 * DAY - 5 * HOUR / 2};
    var live = new ArrayList<Sum>();
    int n = 0;
    for (long at = year.first(); at < year.first() + 365 * DAY; at += 6 * HOUR) {
      long dt = intervals[n++ % intervals.length];
      live.add(new Sum(at, dt, (int) (dt / DAY)));
    }
    for (var w : year.windows()) {
      for (long edge : new long[] {w.lo(), (w.lo() + w.hi()) / 2, w.hi()}) {
        for (long offset : new long[] {w.before(), w.after()}) {
          for (long tick = -1; tick <= 1; tick++) {
            for (long dt : intervals) {
              int days = (int) (dt / DAY);
              long ts = edge - offset - days * DAY + tick;
              live.add(new Sum(ts, dt, days));
              live.add(new Sum(ts, -dt, days % 7 == 0 ? days / 7 : days));
            }
          }
        }
      }
    }
    return withNulls(live);
  }

  /** {@code live} by their instants, every sixth row followed by one with a null. */
  private static List<Sum> withNulls(List<Sum> live) {
    live.sort(Comparator.comparing(Sum::ts));
    var out = new ArrayList<Sum>();
    for (Sum sum : live) {
      out.add(sum);
      if (out.size() % 7 == 6) {
        out.add(out.size() % 2 == 0 ? new Sum(null, sum.dt(), sum.q())
            : new Sum(sum.ts(), null, null));
      }
    }
    return out;
  }

  /**
   * Checks {@code list} over {@code sums} and returns each batch's status. A batch is served where
   * the form covers the changes that the instants span and those that the moved local times touch,
   * and declined where it does not. The kernel works the days' range out from the column's, and
   * that of the moved dates from the two, and may take either a day wider at each end, so where the
   * form covers the one range and not the wider one it may do either.
   */
  private static List<Integer> checkSums(List<Moved> list, String zone, ZoneForm form,
      int batchRows, List<Sum> sums, Consumer consumer) {
    var sql = new ArrayList<String>();
    list.forEach(m -> sql.add(m.sql() + " AS c" + sql.size()));
    String context = sql + ": " + zone + ", " + form + ", by " + batchRows + ", " + consumer;
    var fixture = sumFixture(sums);
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned("SELECT " + String.join(", ", sql) + " FROM t", fixture.columns()),
        fixture, conf, consumer, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var rows = sums.subList(batch.start(), batch.start() + batch.rows());
      var ts = rows.stream().map(Sum::ts).filter(Objects::nonNull)
          .mapToLong(Long::longValue).summaryStatistics();
      Reach least = Reach.NONE;
      Reach most = Reach.NONE;
      for (Moved moved : list) {
        var counts = rows.stream().map(moved.count()).filter(Objects::nonNull)
            .mapToLong(Long::longValue).summaryStatistics();
        if (ts.getCount() == 0 || counts.getCount() == 0) {
          continue;
        }
        Reach spanned = Reach.ofInstants(zone, ts.getMin(), ts.getMax());
        long from = moved.on(ts.getMin() - 18 * HOUR, counts.getMin());
        long to = moved.on(ts.getMax() + 18 * HOUR, counts.getMax());
        least = least.and(spanned).and(Reach.ofLocals(zone, from, to));
        most = most.and(spanned).and(Reach.ofLocals(zone, from - DAY, to + DAY));
      }
      boolean served = batch.status() == Batch.ANSWERED;
      String at = context + ", from row " + batch.start() + ": " + least + " to " + most
          + ", status " + batch.status();
      assertTrue(served || batch.status() == VarkaKernelRunner.STATUS_BATCH_ARGS, at);
      assertTrue(served ? least.servedBy(form) : !most.servedBy(form), at);
      statuses.add(batch.status());
    }
    return statuses;
  }

  @Test
  @DisplayName("ts plus and minus an interval column, and timestampadd by a column of days, weeks "
      + "or hours, equal Spark's across every change of a year, in both signs")
  void columnSumsAcrossTheChanges() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      List<Sum> sums = sums(year);
      for (List<Moved> list : COLUMN_SUMS) {
        for (Consumer consumer : Consumer.values()) {
          assertEquals(List.of(Batch.ANSWERED), checkSums(
              list, year.zone(), ZoneForm.LADDER, 100_000, sums, consumer), year + ", " + list);
        }
        checkSums(list, year.zone(), ZoneForm.LADDER, 64, sums, Consumer.COLUMNS);
        checkSums(list, year.zone(), ZoneForm.STEPS_2, 64, sums, Consumer.ROWS);
      }
    }
  }

  @Test
  @DisplayName("a day and a half before noon on the day after a change is a day on the clock and "
      + "then twelve hours, and the days of a column keep an offset as a literal's do")
  void columnSumsInLosAngeles() {
    record Row(String from, long hours, String to) {}
    var zone = DateTimeUtils.getZoneId(LOS_ANGELES);
    var plus = new ArrayList<Sum>();
    var minus = new ArrayList<Sum>();
    for (Row r : List.of(
        // Two days back and twelve hours on, the days floored, is an hour later and one earlier.
        new Row("2021-03-15T19:00:00Z", -36, "2021-03-14T07:00:00Z"),
        new Row("2021-11-08T20:00:00Z", -36, "2021-11-07T08:00:00Z"),
        new Row("2021-03-13T20:00:00Z", 36, "2021-03-15T07:00:00Z"),
        new Row("2021-11-06T19:00:00Z", 36, "2021-11-08T08:00:00Z"),
        // Into the repeated hour from either side, and into the skipped one.
        new Row("2021-11-06T08:30:00Z", 24, "2021-11-07T08:30:00Z"),
        new Row("2021-11-08T09:30:00Z", -24, "2021-11-07T09:30:00Z"),
        new Row("2021-11-08T09:30:00Z", -25, "2021-11-07T08:30:00Z"),
        new Row("2021-03-13T10:30:00Z", 24, "2021-03-14T10:30:00Z"),
        new Row("2021-03-15T09:30:00Z", -24, "2021-03-14T10:30:00Z"),
        // No whole day, from the second of the two hours.
        new Row("2021-11-07T09:30:00Z", 0, "2021-11-07T09:30:00Z"),
        new Row("2021-11-07T09:30:00Z", 23, "2021-11-08T08:30:00Z"))) {
      long from = DateTimeUtils.instantToMicros(Instant.parse(r.from()));
      long dt = r.hours() * HOUR;
      long to = DateTimeUtils.instantToMicros(Instant.parse(r.to()));
      int days = (int) (r.hours() / 24);
      assertEquals(to, DateTimeUtils.timestampAddDayTime(from, dt, zone), r.toString());
      if (r.hours() % 24 == 0) {
        assertEquals(to, DateTimeUtils.timestampAdd("DAY", days, from, zone), r.toString());
      }
      plus.add(new Sum(from, dt, days));
      minus.add(new Sum(from, -dt, -days));
    }
    for (ZoneForm form : List.of(ZoneForm.LADDER, ZoneForm.STEPS_8)) {
      assertEquals(List.of(Batch.ANSWERED), checkSums(
          List.of(PLUS, DAYS), LOS_ANGELES, form, 64, plus, Consumer.COLUMNS), form.toString());
      assertEquals(List.of(Batch.ANSWERED), checkSums(
          List.of(MINUS, HOURS), LOS_ANGELES, form, 64, minus, Consumer.COLUMNS), form.toString());
    }
  }

  @Test
  @DisplayName("a sum with a column past a long, the least interval subtracted and a count past "
      + "its guard decline their batch by name, and the row engine raises or answers")
  void columnSumsAtTheEnds() {
    long june = LocalDate.parse("2021-06-08").toEpochDay() * DAY;
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    record End(String sql, String zone, Sum row, int status, boolean raises) {}
    for (End end : List.of(
        // -1 less the least long is the greatest, a wrong answer that is no overflow of its own.
        new End("ts - dt", "UTC", new Sum(-1L, Long.MIN_VALUE, 0), RANGE_BESIDE_CHECK, true),
        new End("ts - dt", LOS_ANGELES, new Sum(-1L, Long.MIN_VALUE, 0), args, true),
        new End("ts + dt", "UTC", new Sum(june, Long.MAX_VALUE, 0),
            VarkaFusedKernel.STATUS_INT_OVERFLOW, true),
        new End("ts + dt", LOS_ANGELES, new Sum(june, Long.MAX_VALUE, 0), args, true),
        new End("ts + dt", LOS_ANGELES, new Sum(Long.MIN_VALUE + 1, DAY, 0), args, false),
        new End("ts - dt", LOS_ANGELES, new Sum(Long.MAX_VALUE - 1, DAY, 0), args, false),
        new End("timestampadd(DAY, q, ts)", "UTC", new Sum(june, 0L, Integer.MAX_VALUE),
            RANGE_BESIDE_CHECK, true),
        new End("timestampadd(DAY, q, ts)", LOS_ANGELES, new Sum(june, 0L, Integer.MAX_VALUE),
            args, true),
        new End("timestampadd(HOUR, q, ts)", LOS_ANGELES, new Sum(Long.MAX_VALUE, 0L, 1),
            VarkaFusedKernel.STATUS_INT_OVERFLOW, true))) {
      var fixture = sumFixture(List.of(end.row()));
      Outcome outcome = under(end.zone(), ZoneForm.LADDER, 1000,
          conf -> VarkaExpressionHarness.projection(end.toString(),
              planned("SELECT " + end.sql() + " AS v FROM t", fixture.columns()), fixture, conf,
              Consumer.ROWS, Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertStatus(end.status(), outcome, end.toString());
      assertEquals(end.raises() ? 1 : 0, outcome.sparkRaised, end.toString());
      assertEquals(end.raises(), !outcome.rowPathErrors.isEmpty(), end.toString());
    }
    // The ends of a long are served where one offset holds for ever, and so are no live rows.
    assertEquals(List.of(Batch.ANSWERED), checkSums(List.of(PLUS), "UTC", ZoneForm.LADDER, 1000,
        List.of(new Sum(Long.MAX_VALUE - DAY, DAY, 0), new Sum(Long.MIN_VALUE + DAY, -DAY, 0)),
        Consumer.COLUMNS));
    for (Sum half : List.of(new Sum(june, null, null), new Sum(null, DAY, 1))) {
      for (List<Moved> list : COLUMN_SUMS) {
        assertEquals(List.of(Batch.ANSWERED), checkSums(list, LOS_ANGELES, ZoneForm.LADDER, 1000,
            Collections.nCopies(65, half), Consumer.COLUMNS), half.toString());
      }
    }
  }

  @Test
  @DisplayName("a comparison and a choice over ts plus a column, and a field of timestampadd by a "
      + "column of days, equal Spark's across the changes")
  void readersOfColumnSums() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      var fixture = sumFixture(sums(year));
      for (String list : List.of("greatest(ts, ts + dt) AS a, ts - dt > ts AS b",
          "hour(timestampadd(DAY, q, ts)) AS a, CAST(timestampadd(DAY, q, ts) AS DATE) AS b",
          "hour(ts) AS a, CAST(ts + dt AS DATE) AS b")) {
        String context = list + ": " + year;
        Outcome outcome = under(year.zone(), ZoneForm.LADDER, 100_000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), context + ": " + outcome.batches);
      }
    }
  }

  @Test
  @DisplayName("a DATE plus and minus a day-time interval, a literal of a day and some hours or a "
      + "column, equals Spark's on every day of a year")
  void datesPlusIntervalsAcrossTheChanges() {
    // The date becomes its first instant, by the end of the gap where its midnight is skipped, and
    // that instant is moved on the clock by the whole days and then by the hours that are left.
    long[] intervals = {26 * HOUR, -26 * HOUR, 23 * HOUR, DAY, -DAY, 47 * HOUR + 1, 0};
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      var rows = new ArrayList<Object[]>();
      for (Integer day : days(year, true)) {
        for (long interval : intervals) {
          int i = rows.size();
          rows.add(new Object[] {i, day, i % 11 == 5 ? null : (Long) interval});
        }
      }
      var fixture = VarkaHarnessCases.source("SELECT * FROM VALUES (0, CAST(NULL AS DATE), "
          + "CAST(NULL AS INTERVAL DAY TO SECOND)) AS v(rid, d, dt)", rows).fixture();
      for (String list : List.of(
          "d + INTERVAL '1 02:00:00' DAY TO SECOND AS a",
          "d - INTERVAL '1 02:00:00' DAY TO SECOND AS a",
          "d + INTERVAL '02:30:00' HOUR TO SECOND AS a",
          "d + dt AS a", "d - dt AS a")) {
        for (int batchRows : new int[] {64, 100_000}) {
          for (Consumer consumer : Consumer.values()) {
            String context = list + ": " + year + ", by " + batchRows + ", " + consumer;
            Outcome outcome = under(year.zone(), ZoneForm.LADDER, batchRows,
                conf -> VarkaExpressionHarness.projection(context,
                    planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                    consumer, Options.COLUMN_PATH));
            assertTrue(outcome.ok(), String.join("\n", outcome.findings));
            assertEquals(0, outcome.residual, context + ": left to the row path");
            assertTrue(outcome.served(), context + ": " + outcome.batches);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the date of a year of ts plus intervals within 300 days is served, since what is "
      + "left of an interval past its days is known to be under a day")
  void datesOfWideColumnSums() {
    var sums = new ArrayList<Sum>();
    long first = LocalDate.parse("2021-01-01").toEpochDay() * DAY;
    for (long at = first; at < first + 365 * DAY; at += 6 * HOUR) {
      int i = sums.size();
      sums.add(new Sum(at, (i * 7 % 601 - 300) * DAY + (i % 23 - 11) * HOUR + i % 3, 0));
    }
    var fixture = sumFixture(sums);
    String list = "ts > TIMESTAMP '2021-06-01 00:00:00' AS a, CAST(ts + dt AS DATE) AS b";
    Outcome outcome = under(LOS_ANGELES, ZoneForm.LADDER, 100_000,
        conf -> VarkaExpressionHarness.projection(list,
            planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
            Consumer.COLUMNS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertTrue(outcome.served(), outcome.batches.toString());
  }

  // ---------------------------------------------------------------------------------------------
  // An instant plus months

  private static Moved months(String sql, int times) {
    return new Moved(sql, true, s -> s.q() == null ? null : (Long) ((long) times * s.q()));
  }

  private static final Moved PLUS_MONTHS = months("ts + ym", 1);
  private static final Moved MINUS_MONTHS = months("ts - ym", -1);
  private static final Moved ADD_MONTHS = months("timestampadd(MONTH, q, ts)", 1);
  private static final Moved ADD_QUARTERS = months("timestampadd(QUARTER, q, ts)", 3);
  private static final Moved ADD_YEARS = months("timestampadd(YEAR, q, ts)", 12);
  private static final Moved ADD_BIGINT_YEARS = months("timestampadd(YEAR, l, ts)", 12);

  private static Moved literalMonths(int months) {
    return new Moved("ts + INTERVAL '" + months + "' MONTH", true, s -> (Long) (long) months);
  }

  /**
   * As {@link #sums}, with counts of up to two months either way for the intervals: rows whose
   * local time, moved by the count, by its negation or by as many quarters, is at an end of a
   * change's window.
   */
  private static List<Sum> monthSums(ZoneYear year) {
    int[] counts = {0, 1, -1, 2, -2};
    var live = new ArrayList<Sum>();
    int n = 0;
    for (long at = year.first(); at < year.first() + 365 * DAY; at += 6 * HOUR) {
      live.add(new Sum(at, 0L, counts[n++ % counts.length]));
    }
    for (var w : year.windows()) {
      for (long edge : new long[] {w.lo(), (w.lo() + w.hi()) / 2, w.hi()}) {
        for (long offset : new long[] {w.before(), w.after()}) {
          for (long tick = -1; tick <= 1; tick++) {
            for (int months : counts) {
              long ts = monthsOn(edge + tick, -months) - offset;
              live.add(new Sum(ts, 0L, months));
              live.add(new Sum(ts, 0L, -months));
            }
            live.add(new Sum(monthsOn(edge + tick, -3) - offset, 0L, 1));
            live.add(new Sum(monthsOn(edge + tick, 3) - offset, 0L, -1));
          }
        }
      }
    }
    return withNulls(live);
  }

  @Test
  @DisplayName("ts plus and minus months, a column or a literal, and timestampadd by months and "
      + "quarters equal Spark's across every change of a year, in both signs")
  void monthsAcrossTheChanges() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      List<Sum> sums = monthSums(year);
      for (List<Moved> list : List.of(List.of(PLUS_MONTHS, MINUS_MONTHS),
          List.of(ADD_MONTHS, literalMonths(-1)), List.of(literalMonths(1), literalMonths(-13)),
          List.of(ADD_QUARTERS))) {
        for (Consumer consumer : Consumer.values()) {
          var statuses = checkSums(
              list, year.zone(), ZoneForm.LADDER, 100_000, sums, consumer);
          // Nine months either way of a year with four changes are ten of them, past every step.
          if (LADDER_HAS_TABLE || !year.zone().equals("Africa/Casablanca")
              || !list.contains(ADD_QUARTERS)) {
            assertEquals(List.of(Batch.ANSWERED), statuses, year + ", " + list);
          }
        }
        checkSums(list, year.zone(), ZoneForm.LADDER, 64, sums, Consumer.COLUMNS);
        checkSums(list, year.zone(), ZoneForm.STEPS_2, 64, sums, Consumer.ROWS);
      }
    }
  }

  @Test
  @DisplayName("timestampadd by a BIGINT column of years equals Spark's into every change of a "
      + "year, from a year before and from a year after, and a count that is no int is Spark's to "
      + "raise")
  void bigintYearsAcrossTheChanges() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      for (int count : new int[] {1, -1}) {
        var live = new ArrayList<Sum>();
        for (long at = year.first(); at < year.first() + 365 * DAY; at += 6 * HOUR) {
          live.add(new Sum(monthsOn(at, -12 * count), 0L, count));
        }
        for (var w : year.windows()) {
          for (long edge : new long[] {w.lo(), (w.lo() + w.hi()) / 2, w.hi()}) {
            for (long offset : new long[] {w.before(), w.after()}) {
              for (long tick = -1; tick <= 1; tick++) {
                live.add(new Sum(monthsOn(edge + tick, -12 * count) - offset, 0L, count));
              }
            }
          }
        }
        List<Sum> sums = withNulls(live);
        for (Consumer consumer : Consumer.values()) {
          assertEquals(List.of(Batch.ANSWERED), checkSums(List.of(ADD_BIGINT_YEARS), year.zone(),
              ZoneForm.LADDER, 100_000, sums, consumer), year + ", " + count);
        }
        checkSums(List.of(ADD_BIGINT_YEARS), year.zone(), ZoneForm.STEPS_2, 64, sums,
            Consumer.COLUMNS);
      }
      // Counts that differ from row to row, so that a row moved by another's shows. The batch
      // spans three years, whose changes may be more than the ladder follows.
      var moved = new ArrayList<Sum>();
      for (Sum sum : sums(year)) {
        if (sum.ts() != null) {
          moved.add(new Sum(sum.ts(), 0L, moved.size() % 3 - 1));
        }
      }
      List<Sum> mixed = withNulls(moved);
      for (Consumer consumer : Consumer.values()) {
        checkSums(List.of(ADD_BIGINT_YEARS), year.zone(), ZoneForm.LADDER, 100_000, mixed,
            consumer);
      }
      checkSums(List.of(ADD_BIGINT_YEARS), year.zone(), ZoneForm.LADDER, 64, mixed,
          Consumer.COLUMNS);
    }
    // The low half of each count is a small int, which a narrowing with no guard would add: the
    // guard declines the batch in UTC. In Los Angeles the range of the moved times is not known,
    // which declines it before the kernel runs.
    long june = LocalDate.parse("2021-06-08").toEpochDay() * DAY;
    int guards = VarkaFusedKernel.STATUS_VALUE_RANGE | VarkaFusedKernel.STATUS_MONTH_COUNT;
    for (String zone : List.of("UTC", LOS_ANGELES)) {
      for (long count : new long[] {1L << 32, (1L << 32) + 1, -(1L << 32) - 1}) {
        String context = zone + ", " + count;
        var fixture = VarkaHarnessCases.source("SELECT * FROM VALUES (0, CAST(NULL AS TIMESTAMP), "
            + "CAST(NULL AS BIGINT)) AS v(rid, ts, l)",
            List.<Object[]>of(new Object[] {0, june, count})).fixture();
        Outcome outcome = under(zone, ZoneForm.LADDER, 1000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT timestampadd(YEAR, l, ts) AS v FROM t", fixture.columns()),
                fixture, conf, Consumer.ROWS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertEquals(0, outcome.residual, context);
        int status = outcome.batches.getFirst().status();
        if (zone.equals("UTC")) {
          assertTrue(status > 0 && (status & ~guards) == 0, context + ": status " + status);
        } else {
          assertEquals(VarkaKernelRunner.STATUS_BATCH_ARGS, status, context);
        }
        assertEquals(1, outcome.sparkRaised, context);
      }
    }
  }

  @Test
  @DisplayName("a year's batch of ts + INTERVAL '1' MONTH is answered in the form of two steps")
  void yearPlusAMonthAtTwoSteps() {
    var sums = new ArrayList<Sum>();
    long first = LocalDate.parse("2021-01-01").toEpochDay() * DAY;
    for (long at = first; at < first + 365 * DAY; at += 6 * HOUR) {
      sums.add(new Sum(at, 0L, 1));
    }
    for (Moved moved : List.of(literalMonths(1), PLUS_MONTHS, ADD_MONTHS)) {
      assertEquals(List.of(Batch.ANSWERED), checkSums(List.of(moved), LOS_ANGELES,
          ZoneForm.STEPS_2, 100_000, sums, Consumer.COLUMNS), moved.sql());
    }
  }

  @Test
  @DisplayName("a month into a repeated hour keeps the offset it came with, one into a skipped "
      + "hour moves later, and one into a shorter month is held to its end, by the local date")
  void monthsInLosAngeles() {
    record Row(String from, int months, String to) {}
    var zone = DateTimeUtils.getZoneId(LOS_ANGELES);
    var plus = new ArrayList<Sum>();
    var minus = new ArrayList<Sum>();
    for (Row r : List.of(
        // 02:30 a month before the clocks went forward, and a month after.
        new Row("2021-02-14T10:30:00Z", 1, "2021-03-14T10:30:00Z"),
        new Row("2021-04-14T09:30:00Z", -1, "2021-03-14T10:30:00Z"),
        // 01:30 a month before the clocks went back, and a month after.
        new Row("2021-10-07T08:30:00Z", 1, "2021-11-07T08:30:00Z"),
        new Row("2021-12-07T09:30:00Z", -1, "2021-11-07T09:30:00Z"),
        // Noon on 31 January and on 31 March to 28 February, and a leap day a year on.
        new Row("2021-01-31T20:00:00Z", 1, "2021-02-28T20:00:00Z"),
        new Row("2021-03-31T19:00:00Z", -1, "2021-02-28T20:00:00Z"),
        new Row("2020-02-29T20:00:00Z", 12, "2021-02-28T20:00:00Z"),
        // 20:00 on 30 April, which is 1 May in UTC.
        new Row("2021-05-01T03:00:00Z", 1, "2021-05-31T03:00:00Z"),
        // No month, from the second of the two hours.
        new Row("2021-11-07T09:30:00Z", 0, "2021-11-07T09:30:00Z"))) {
      long from = DateTimeUtils.instantToMicros(Instant.parse(r.from()));
      assertEquals(DateTimeUtils.instantToMicros(Instant.parse(r.to())),
          DateTimeUtils.timestampAddMonths(from, r.months(), zone), r.toString());
      var row = new Sum(from, 0L, r.months());
      for (ZoneForm form : List.of(ZoneForm.LADDER, ZoneForm.STEPS_2)) {
        assertEquals(List.of(Batch.ANSWERED), checkSums(List.of(literalMonths(r.months())),
            LOS_ANGELES, form, 64, List.of(row), Consumer.ROWS), r.toString());
      }
      plus.add(row);
      minus.add(new Sum(from, 0L, -r.months()));
    }
    for (ZoneForm form : List.of(ZoneForm.LADDER, ZoneForm.STEPS_8)) {
      assertEquals(List.of(Batch.ANSWERED), checkSums(List.of(PLUS_MONTHS, ADD_MONTHS),
          LOS_ANGELES, form, 64, plus, Consumer.COLUMNS), form.toString());
      assertEquals(List.of(Batch.ANSWERED), checkSums(List.of(MINUS_MONTHS),
          LOS_ANGELES, form, 64, minus, Consumer.COLUMNS), form.toString());
    }
  }

  /**
   * One row of {@code sql}: its batch is served where {@code kinds} is {@code ANSWERED}, and else
   * declined with a bit of {@code kinds} and no other; Spark raises on it where {@code raises}.
   */
  private static void checkEnd(String sql, String zone, Sum row, int kinds, boolean raises) {
    String context = sql + ": " + zone + ", " + row;
    var fixture = sumFixture(List.of(row));
    Outcome outcome = under(zone, ZoneForm.STEPS_2, 1000,
        conf -> VarkaExpressionHarness.projection(context,
            planned("SELECT " + sql + " AS v FROM t", fixture.columns()), fixture, conf,
            Consumer.ROWS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    int status = outcome.batches.getFirst().status();
    assertTrue(kinds == Batch.ANSWERED ? status == Batch.ANSWERED
        : status > 0 && (status & ~kinds) == 0, context + ": status " + status);
    assertEquals(raises ? 1 : 0, outcome.sparkRaised, context);
    assertEquals(raises, !outcome.rowPathErrors.isEmpty(), context);
  }

  @Test
  @DisplayName("months are added from the first and the last local day of the calendar lowering, "
      + "a microsecond past either and at the ends of a long the batch is declined by name, and "
      + "so is a count past the month arithmetic, and Spark answers or raises")
  void monthsAtTheEnds() {
    // 1 March -12799 and 15 August 33134.
    int first = -5_394_207;
    int last = 11_382_643;
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    String month = "ts + INTERVAL '1' MONTH";
    long june = LocalDate.parse("2021-06-08").toEpochDay() * DAY;
    for (String zone : List.of("UTC", "+01:00", LOS_ANGELES)) {
      var id = DateTimeUtils.getZoneId(zone);
      long from = DateTimeUtils.daysToMicros(first, id);
      long to = DateTimeUtils.daysToMicros(last + 1, id);
      boolean changes = zone.equals(LOS_ANGELES);
      checkEnd(month, zone, new Sum(from, 0L, 0), Batch.ANSWERED, false);
      checkEnd(month, zone, new Sum(from - 1, 0L, 0), range, false);
      checkEnd(month, zone, new Sum(to - 1, 0L, 0), Batch.ANSWERED, false);
      checkEnd(month, zone, new Sum(to, 0L, 0), range, false);
      checkEnd(month, zone, new Sum(Long.MIN_VALUE + 1, 0L, 0), changes ? args : range, false);
      checkEnd(month, zone, new Sum(Long.MAX_VALUE - 1, 0L, 0), changes ? args : range, true);
      // A kernel has the bits of the checks beside the one that fails.
      int guards = range | VarkaFusedKernel.STATUS_MONTH_COUNT;
      int negated = guards | VarkaFusedKernel.STATUS_INT_OVERFLOW;
      checkEnd("ts + ym", zone, new Sum(june, 0L, 24_564), Batch.ANSWERED, false);
      checkEnd("ts + ym", zone, new Sum(june, 0L, 24_565), guards, false);
      checkEnd("ts - ym", zone, new Sum(june, 0L, 24_577), negated, false);
      checkEnd("ts - ym", zone, new Sum(june, 0L, Integer.MIN_VALUE),
          changes ? args : negated, true);
      checkEnd("timestampadd(QUARTER, q, ts)", zone, new Sum(june, 0L, 8_189), guards, false);
      checkEnd("timestampadd(YEAR, q, ts)", zone, new Sum(june, 0L, Integer.MAX_VALUE),
          changes ? args : guards, true);
    }
    for (Sum half : List.of(new Sum(june, null, null), new Sum(null, 0L, 1))) {
      for (Moved moved : List.of(PLUS_MONTHS, MINUS_MONTHS, ADD_MONTHS, ADD_YEARS)) {
        assertEquals(List.of(Batch.ANSWERED), checkSums(List.of(moved), LOS_ANGELES,
            ZoneForm.LADDER, 1000, Collections.nCopies(65, half), Consumer.COLUMNS), moved.sql());
      }
    }
  }

  @Test
  @DisplayName("a comparison and a choice over ts plus and minus months, and the midnight of a "
      + "date moved by months, equal Spark's across the changes")
  void readersOfMonths() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      var fixture = sumFixture(monthSums(year));
      for (String list : List.of(
          "greatest(ts, ts + INTERVAL '1' MONTH) AS a, ts - ym > ts AS b",
          "CAST(add_months(ts, 1) AS TIMESTAMP) AS a")) {
        String context = list + ": " + year;
        Outcome outcome = under(year.zone(), ZoneForm.LADDER, 100_000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), context + ": " + outcome.batches);
      }
    }
  }

  @Test
  @DisplayName("two years of a TIMESTAMP_NTZ plus a month, cast to TIMESTAMP, are served beside "
      + "another output")
  void localTimesPlusAMonth() {
    var rows = new ArrayList<Object[]>();
    long first = LocalDate.parse("2021-01-01").toEpochDay() * DAY;
    for (long at = first; at < first + 730 * DAY; at += 6 * HOUR) {
      rows.add(new Object[] {rows.size(), at});
    }
    var fixture = VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS TIMESTAMP_NTZ)) AS v(rid, ntz)", rows).fixture();
    String list = "hour(ntz) AS a, CAST(ntz + INTERVAL '1' MONTH AS TIMESTAMP) AS b";
    Outcome outcome = under(LOS_ANGELES, ZoneForm.LADDER, 100_000,
        conf -> VarkaExpressionHarness.projection(list,
            planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
            Consumer.COLUMNS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertTrue(outcome.served(), outcome.batches.toString());
  }

  // ---------------------------------------------------------------------------------------------
  // The difference of two timestamps

  /** A row of two timestamps, either null. */
  private record Pair(Long ts, Long ts2) {}

  private static VarkaHarnessPlans.Fixture pairFixture(List<Pair> pairs) {
    var rows = new ArrayList<Object[]>();
    for (Pair pair : pairs) {
      rows.add(new Object[] {rows.size(), pair.ts(), pair.ts2()});
    }
    return VarkaHarnessCases.source(
        "SELECT * FROM VALUES (0, CAST(NULL AS TIMESTAMP), CAST(NULL AS TIMESTAMP)) "
            + "AS v(rid, ts, ts2)", rows).fixture();
  }

  /**
   * {@code instants}, each beside the one a third of the list on: months later in time order, and
   * earlier for the last third. The second column has nulls at rows of its own.
   */
  private static List<Pair> pairs(List<Long> instants) {
    var live = instants.stream().filter(Objects::nonNull).toList();
    var out = new ArrayList<Pair>();
    for (int i = 0; i < instants.size(); i++) {
      out.add(new Pair(instants.get(i),
          i % 5 == 2 ? null : live.get((i + live.size() / 3) % live.size())));
    }
    return out;
  }

  /** The reach of the live values of {@code column}. */
  private static Reach reach(String zone, List<Pair> rows, Function<Pair, Long> column) {
    var live = rows.stream().map(column).filter(Objects::nonNull)
        .mapToLong(Long::longValue).summaryStatistics();
    return live.getCount() == 0 ? Reach.NONE
        : Reach.ofInstants(zone, live.getMin(), live.getMax());
  }

  /**
   * Checks the outputs {@code list} over {@code pairs} and returns each batch's status. A batch is
   * served exactly when the form covers the changes that both columns span.
   */
  private static List<Integer> checkPairs(String list, String zone, ZoneForm form, int batchRows,
      List<Pair> pairs, Consumer consumer) {
    String context = list + ": " + zone + ", " + form + ", by " + batchRows + ", " + consumer;
    var fixture = pairFixture(pairs);
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
        consumer, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var rows = pairs.subList(batch.start(), batch.start() + batch.rows());
      boolean served =
          reach(zone, rows, Pair::ts).and(reach(zone, rows, Pair::ts2)).servedBy(form);
      assertEquals(served ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(),
          context + ", from row " + batch.start());
      statuses.add(batch.status());
    }
    return statuses;
  }

  /** Every difference that fuses, two to a query. */
  private static final List<String> DIFFERENCES = List.of(
      "ts - ts2 AS a, ts2 - ts AS b",
      "timestampdiff(MICROSECOND, ts, ts2) AS a, timestampdiff(MILLISECOND, ts, ts2) AS b",
      "timestampdiff(SECOND, ts, ts2) AS a, timestampdiff(MINUTE, ts, ts2) AS b",
      "timestampdiff(HOUR, ts, ts2) AS a, timestampdiff(DAY, ts, ts2) AS b",
      "timestampdiff(WEEK, ts, ts2) AS a, timestampdiff(DAY, ts2, ts) AS b");

  /** The differences by months or longer, which read the calendar. */
  private static final List<String> MONTH_DIFFERENCES = List.of(
      "timestampdiff(MONTH, ts, ts2) AS a, timestampdiff(MONTH, ts2, ts) AS b",
      "timestampdiff(QUARTER, ts, ts2) AS a, timestampdiff(YEAR, ts2, ts) AS b");

  private static final List<String> ALL_DIFFERENCES =
      Stream.concat(DIFFERENCES.stream(), MONTH_DIFFERENCES.stream()).toList();

  @Test
  @DisplayName("the difference of two timestamps, as an interval and in every unit, equals Spark's "
      + "across every change of a year, in both signs")
  void differencesAcrossTheChanges() {
    int answered = 0;
    int declined = 0;
    for (Window w : WINDOWS) {
      List<Long> ordered = instants(w);
      for (List<Long> instants : List.of(ordered, shuffled(ordered))) {
        List<Pair> pairs = pairs(instants);
        var signs = new TreeSet<Integer>();
        for (Pair p : pairs) {
          if (p.ts() != null && p.ts2() != null) {
            signs.add(p.ts().compareTo(p.ts2()));
          }
        }
        assertTrue(signs.containsAll(List.of(-1, 1)), w + ": " + signs);
        for (String list : ALL_DIFFERENCES) {
          for (int batchRows : new int[] {64, 10_000}) {
            var statuses = new ArrayList<Integer>();
            statuses.addAll(checkPairs(
                list, w.zone(), ZoneForm.LADDER, batchRows, pairs, Consumer.COLUMNS));
            statuses.addAll(checkPairs(
                list, w.zone(), ZoneForm.STEPS_2, batchRows, pairs, Consumer.ROWS));
            for (int status : statuses) {
              answered += status == Batch.ANSWERED ? 1 : 0;
              declined += status == Batch.ANSWERED ? 0 : 1;
            }
          }
        }
      }
    }
    assertTrue(answered > 100 && declined > 10, answered + " answered, " + declined);
  }

  @Test
  @DisplayName("two hours across the clocks going forward are three on the clock, two across their "
      + "going back are one, and noon to noon is a day")
  void differencesInLosAngeles() {
    // Seconds since the epoch, and the difference of the local times in microseconds.
    long[][] rows = {{1_615_719_600L, 1_615_712_400L, 10_800_000_000L},
        {1_636_279_200L, 1_636_272_000L, 3_600_000_000L},
        // Noon on 14 March 2021 less noon on the day before: 23 hours apart.
        {1_615_748_400L, 1_615_665_600L, 86_400_000_000L}};
    var zone = DateTimeUtils.getZoneId(LOS_ANGELES);
    var pairs = new ArrayList<Pair>();
    for (long[] row : rows) {
      long end = row[0] * SECOND;
      long start = row[1] * SECOND;
      assertEquals(row[2], DateTimeUtils.subtractTimestamps(end, start, zone));
      assertEquals(-row[2], DateTimeUtils.subtractTimestamps(start, end, zone));
      assertEquals(row[2] / DAY, DateTimeUtils.timestampDiff("DAY", start, end, zone));
      assertEquals(-row[2] / DAY, DateTimeUtils.timestampDiff("DAY", end, start, zone));
      pairs.add(new Pair(end, start));
      pairs.add(new Pair(start, end));
    }
    for (String list : ALL_DIFFERENCES) {
      for (ZoneForm form : List.of(ZoneForm.LADDER, ZoneForm.STEPS_2, ZoneForm.STEPS_8)) {
        assertEquals(List.of(Batch.ANSWERED),
            checkPairs(list, LOS_ANGELES, form, 64, pairs, Consumer.COLUMNS), list);
      }
    }
  }

  @Test
  @DisplayName("a difference past a long declines its batch by name, and the row engine raises for "
      + "it in microseconds and answers it in a longer unit")
  void differencePastLong() {
    // One microsecond past a long either way, and the ends of a long.
    for (Pair pair : List.of(new Pair(Long.MAX_VALUE, -1L), new Pair(Long.MIN_VALUE, 1L),
        new Pair(Long.MAX_VALUE, Long.MIN_VALUE), new Pair(Long.MIN_VALUE, Long.MAX_VALUE))) {
      var fixture = pairFixture(List.of(pair));
      for (var form : Map.of("ts - ts2", true, "timestampdiff(MICROSECOND, ts2, ts)", true,
          "timestampdiff(HOUR, ts2, ts)", false, "timestampdiff(DAY, ts2, ts)", false)
          .entrySet()) {
        String context = form.getKey() + " over " + pair;
        Outcome outcome = under("UTC", ZoneForm.LADDER, 1000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + form.getKey() + " AS v FROM t", fixture.columns()), fixture,
                conf, Consumer.ROWS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertEquals(VarkaFusedKernel.STATUS_INT_OVERFLOW, outcome.batches.getFirst().status(),
            context);
        assertEquals(form.getValue() ? 1 : 0, outcome.sparkRaised, context);
        assertEquals(form.getValue(), !outcome.rowPathErrors.isEmpty(), context);
      }
    }
    // The greatest and the least difference that is a long are served.
    for (String list : DIFFERENCES) {
      assertEquals(List.of(Batch.ANSWERED), checkPairs(list, "UTC", ZoneForm.LADDER, 1000,
          List.of(new Pair(Long.MAX_VALUE, 0L), new Pair(0L, Long.MAX_VALUE),
              new Pair(-1L, Long.MAX_VALUE - 1)), Consumer.COLUMNS), list);
    }
  }

  @Test
  @DisplayName("a month is whole once its day and its time of day are reached, from either side, "
      + "about the ends of months of every length")
  void wholeMonths() {
    record Row(String start, String end, long months) {}
    for (Row r : List.of(new Row("2021-01-31T10:00:00Z", "2021-03-01T09:00:00Z", 0),
        new Row("2021-01-31T10:00:00Z", "2021-03-01T10:00:00Z", 1),
        new Row("2021-03-01T09:00:00Z", "2021-01-31T10:00:00Z", -1),
        new Row("2021-02-28T10:00:00Z", "2021-01-31T10:00:00Z", 0),
        new Row("2020-02-29T00:00:00Z", "2021-02-28T23:00:00Z", 11),
        new Row("2020-02-29T00:00:00Z", "2021-03-01T00:00:00Z", 12))) {
      assertEquals(r.months(), DateTimeUtils.timestampDiff("MONTH",
          DateTimeUtils.instantToMicros(Instant.parse(r.start())),
          DateTimeUtils.instantToMicros(Instant.parse(r.end())),
          DateTimeUtils.getZoneId("UTC")), r.toString());
    }
    for (String zone : List.of("UTC", "+05:30", LOS_ANGELES)) {
      var id = DateTimeUtils.getZoneId(zone);
      var instants = new ArrayList<Long>();
      for (String date : List.of("2019-12-31", "2020-01-31", "2020-02-28", "2020-02-29",
          "2020-03-01", "2021-01-31", "2021-02-28", "2021-03-01", "2021-04-30", "2021-05-31")) {
        long midnight = DateTimeUtils.daysToMicros((int) LocalDate.parse(date).toEpochDay(), id);
        instants.addAll(List.of(midnight, midnight + 9 * HOUR, midnight + 10 * HOUR,
            midnight + 10 * HOUR + 1));
      }
      var pairs = new ArrayList<Pair>();
      instants.forEach(a -> instants.forEach(b -> pairs.add(new Pair(a, b))));
      for (String list : MONTH_DIFFERENCES) {
        assertEquals(List.of(Batch.ANSWERED),
            checkPairs(list, zone, ZoneForm.LADDER, 10_000, pairs, Consumer.COLUMNS), zone);
      }
    }
  }

  @Test
  @DisplayName("a difference by months is served from the first to the last local day of the "
      + "calendar lowering, for the start and for the day its whole days end on, and Spark "
      + "answers a batch past either and at the ends of a long")
  void monthsOfDifferenceAtTheEnds() {
    // 1 March -12799 and 15 August 33134.
    int first = -5_394_207;
    int last = 11_382_643;
    for (String zone : List.of("UTC", "+01:00", LOS_ANGELES)) {
      var id = DateTimeUtils.getZoneId(zone);
      long from = DateTimeUtils.daysToMicros(first, id);
      long to = DateTimeUtils.daysToMicros(last + 1, id);
      int ends = zone.equals(LOS_ANGELES)
          ? VarkaKernelRunner.STATUS_BATCH_ARGS : RANGE_BESIDE_CHECK;
      record End(long start, long end, int status) {}
      for (End end : List.of(new End(from, from + DAY, Batch.ANSWERED),
          new End(to - 1, to - DAY, Batch.ANSWERED),
          // An end outside the days, less than a day from a start inside them.
          new End(to - 1, to, Batch.ANSWERED), new End(from, from - 1, Batch.ANSWERED),
          new End(to - 1, to - 1 + DAY, RANGE_BESIDE_CHECK),
          new End(from, from - DAY, RANGE_BESIDE_CHECK),
          new End(to, to - 1, RANGE_BESIDE_CHECK), new End(from - 1, from, RANGE_BESIDE_CHECK),
          new End(Long.MIN_VALUE, Long.MAX_VALUE, ends),
          new End(Long.MAX_VALUE, Long.MIN_VALUE, ends))) {
        String context = zone + ", " + end;
        var fixture = pairFixture(List.of(new Pair(end.start(), end.end())));
        Outcome outcome = under(zone, ZoneForm.LADDER, 1000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT timestampdiff(MONTH, ts, ts2) AS v FROM t", fixture.columns()),
                fixture, conf, Consumer.ROWS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertStatus(end.status(), outcome, context);
        assertEquals(0, outcome.sparkRaised, context);
      }
    }
  }

  @Test
  @DisplayName("a date on either side of a difference is the instant at which it begins in the "
      + "zone")
  void differencesOfDays() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      if (!List.of("America/Havana", "Pacific/Apia").contains(year.zone())) {
        continue;
      }
      var zone = DateTimeUtils.getZoneId(year.zone());
      var rows = new ArrayList<Object[]>();
      for (Integer day : days(year, true)) {
        int i = rows.size();
        // Up to three days either side of the day's first instant, a microsecond off or not.
        Long ts = day == null ? (Long) year.first() : i % 11 == 5 ? null
            : (Long) (DateTimeUtils.daysToMicros(day, zone) + (i % 7 - 3) * DAY + i % 3 - 1);
        rows.add(new Object[] {i, day, ts});
      }
      var fixture = VarkaHarnessCases.source(
          "SELECT * FROM VALUES (0, CAST(NULL AS DATE), CAST(NULL AS TIMESTAMP)) AS v(rid, d, ts)",
          rows).fixture();
      for (String list : List.of("ts - d AS a, d - ts AS b", "timestampdiff(DAY, d, ts) AS a",
          "timestampdiff(HOUR, d, ts) AS a, timestampdiff(SECOND, ts, d) AS b")) {
        String context = list + ": " + year;
        Outcome outcome = under(year.zone(), ZoneForm.LADDER, 10_000,
            conf -> VarkaExpressionHarness.projection(context,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS, Options.COLUMN_PATH));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), context + ": " + outcome.batches);
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // From a date and a time to an instant

  /** A row of a date and a time of the day in microseconds, either null. */
  private record DateAndTime(Integer d, Long t) {

    static DateAndTime of(String local) {
      return of(DateTimeUtils.localDateTimeToMicros(LocalDateTime.parse(local)));
    }

    static DateAndTime of(long local) {
      return new DateAndTime((int) Math.floorDiv(local, DAY), Math.floorMod(local, DAY));
    }
  }

  private static VarkaHarnessPlans.Fixture dateAndTimeFixture(List<DateAndTime> values) {
    var rows = new ArrayList<Object[]>();
    for (DateAndTime v : values) {
      rows.add(new Object[] {rows.size(), v.d(), v.t() == null ? null : (Long) (v.t() * 1000)});
    }
    return VarkaHarnessCases.source("SELECT * FROM VALUES (0, CAST(NULL AS DATE), "
        + "CAST(NULL AS TIME(6))) AS v(rid, d, t)", rows).fixture();
  }

  /** The local times of a year; one in seven rows has no date, and another one no time. */
  private static List<DateAndTime> datesAndTimes(ZoneYear year) {
    var out = new ArrayList<DateAndTime>();
    for (long local : year.localTimes()) {
      var row = DateAndTime.of(local);
      int at = out.size() % 7;
      out.add(at == 3 ? new DateAndTime(null, row.t())
          : at == 5 ? new DateAndTime(row.d(), null) : row);
    }
    return out;
  }

  /**
   * Checks {@code sql}, a {@code make_timestamp} of {@code d} and {@code t} or of {@code d} alone,
   * and returns each batch's status. The kernel knows the local times of a batch from the range of
   * each column. So a batch is served exactly when the form covers the gaps and overlaps from the
   * least day at the least time to the greatest day at the greatest time.
   */
  private static List<Integer> checkMade(String sql, String zone, ZoneForm form, int batchRows,
      List<DateAndTime> values, Consumer consumer) {
    String context = sql + ": " + zone + ", " + form + ", by " + batchRows + ", " + consumer;
    var fixture = dateAndTimeFixture(values);
    Outcome outcome = under(zone, form, batchRows, conf -> VarkaExpressionHarness.projection(
        context, planned("SELECT " + sql + " AS v FROM t", fixture.columns()), fixture, conf,
        consumer, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    boolean timed = sql.contains("t)");
    var statuses = new ArrayList<Integer>();
    for (Batch batch : outcome.batches) {
      var rows = values.subList(batch.start(), batch.start() + batch.rows());
      var d = rows.stream().map(DateAndTime::d).filter(Objects::nonNull)
          .mapToLong(Integer::longValue).summaryStatistics();
      var t = rows.stream().map(DateAndTime::t).filter(Objects::nonNull)
          .mapToLong(Long::longValue).summaryStatistics();
      boolean served = d.getCount() == 0 || (timed && t.getCount() == 0)
          || coveredLocal(zone, form, d.getMin() * DAY + (timed ? t.getMin() : 0),
              d.getMax() * DAY + (timed ? t.getMax() : 0));
      assertEquals(served ? Batch.ANSWERED : VarkaKernelRunner.STATUS_BATCH_ARGS, batch.status(),
          context + ", from row " + batch.start());
      statuses.add(batch.status());
    }
    return statuses;
  }

  @Test
  @DisplayName("make_timestamp of a date and a time equals Spark's across every gap and overlap of "
      + "a year, in and out of time order, with ANSI on and off")
  void madeAcrossTheWindows() {
    var seen = new ArrayList<Integer>();
    for (boolean ansi : new boolean[] {true, false}) {
      SQLConf conf = SQLConf.get().clone();
      conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
      VarkaCoverageHarnessSuite.withConf(conf, () -> {
        for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
          var ordered = datesAndTimes(year);
          for (String sql : List.of("make_timestamp(d, t)", "try_make_timestamp_ltz(d, t)")) {
            assertEquals(List.of(Batch.ANSWERED), checkMade(sql, year.zone(), ZoneForm.LADDER,
                10_000, shuffled(ordered), Consumer.COLUMNS), year.toString());
          }
          for (ZoneForm form : List.of(ZoneForm.ONE, ZoneForm.STEPS_2, ZoneForm.LADDER)) {
            seen.addAll(checkMade("make_timestamp(d, t)", year.zone(), form, 64, ordered,
                Consumer.ROWS));
          }
          seen.addAll(checkMade("make_timestamp(d)", year.zone(), ZoneForm.STEPS_2, 64, ordered,
              Consumer.COLUMNS));
        }
        return null;
      });
    }
    long answered = seen.stream().filter(s -> s == Batch.ANSWERED).count();
    assertTrue(answered > 100 && answered < seen.size(), answered + " of " + seen.size());
  }

  @Test
  @DisplayName("make_timestamp moves a skipped time later by the length of the gap, a skipped "
      + "midnight too, and takes the first of a repeated time's two instants")
  void madeInWindows() {
    record Row(String sql, String zone, String local, String instant) {}
    for (Row r : List.of(
        new Row("make_timestamp(d, t)", LOS_ANGELES, "2021-03-14T02:30", "2021-03-14T10:30:00Z"),
        new Row("make_timestamp(d, t)", LOS_ANGELES, "2021-11-07T01:30", "2021-11-07T08:30:00Z"),
        // The cast of the DATE is the end of the gap there, half an hour earlier.
        new Row("make_timestamp(d)", "America/Toronto", "1919-03-31T00:00",
            "1919-03-31T05:00:00Z"))) {
      var row = DateAndTime.of(r.local());
      assertEquals(DateTimeUtils.instantToMicros(Instant.parse(r.instant())),
          DateTimeUtils.makeTimestamp(row.d(), row.t() * 1000, UTF8String.fromString(r.zone())),
          r.toString());
      assertEquals(List.of(Batch.ANSWERED), checkMade(
          r.sql(), r.zone(), ZoneForm.LADDER, 64, List.of(row), Consumer.COLUMNS), r.toString());
      // One gap or overlap is more than the form of no change follows.
      assertEquals(List.of(VarkaKernelRunner.STATUS_BATCH_ARGS), checkMade(
          r.sql(), r.zone(), ZoneForm.ONE, 64, List.of(row), Consumer.COLUMNS), r.toString());
    }
  }

  @Test
  @DisplayName("make_timestamp near an end of a long declines its batch by name, and the row "
      + "engine raises, in the try_ form too, or answers")
  void madeAtTheEnds() {
    int last = (int) (Long.MAX_VALUE / DAY);
    int args = VarkaKernelRunner.STATUS_BATCH_ARGS;
    // The greatest long is on the last day at 04:00:54.775807, the least on the day before the
    // first one at 19:59:05.224192.
    String ofLast = "make_timestamp(DATE'+294247-01-10', t)";
    record End(String sql, String zone, int d, long t, int status, boolean raises) {}
    for (End end : List.of(
        new End("make_timestamp(d, t)", "UTC", last, 4 * HOUR, Batch.ANSWERED, false),
        new End("make_timestamp(d, t)", "UTC", last + 1, 0, RANGE_BESIDE_CHECK, true),
        new End("try_make_timestamp(d, t)", "UTC", last + 1, 0, RANGE_BESIDE_CHECK, true),
        new End("make_timestamp(d, t)", "UTC", -last, 0, Batch.ANSWERED, false),
        // Its evening is a long, but the guard is on the day.
        new End("make_timestamp(d, t)", "UTC", -last - 1, 20 * HOUR, RANGE_BESIDE_CHECK, false),
        // A literal date has no guard, so the checked sum is the only check.
        new End(ofLast, "UTC", 0, 4 * HOUR, Batch.ANSWERED, false),
        new End(ofLast, "UTC", 0, 5 * HOUR, VarkaFusedKernel.STATUS_INT_OVERFLOW, true),
        new End("make_timestamp(d, t)", "+01:00", last, 4 * HOUR, RANGE_BESIDE_CHECK, false),
        new End(ofLast, "+01:00", 0, 4 * HOUR, RANGE_BESIDE_CHECK, false),
        new End("make_timestamp(d, t)", LOS_ANGELES, last, 4 * HOUR, args, true),
        new End("make_timestamp(d, t)", LOS_ANGELES, last - 1, 0, args, false),
        new End("make_timestamp(d, t)", LOS_ANGELES, last - 2, 0, Batch.ANSWERED, false),
        new End("make_timestamp(d, t)", LOS_ANGELES, -last, 0, args, false))) {
      var fixture = dateAndTimeFixture(List.of(new DateAndTime(end.d(), end.t())));
      Outcome outcome = under(end.zone(), ZoneForm.LADDER, 1000,
          conf -> VarkaExpressionHarness.projection(end.toString(),
              planned("SELECT " + end.sql() + " AS v FROM t", fixture.columns()), fixture, conf,
              Consumer.ROWS, Options.COLUMN_PATH));
      assertTrue(outcome.ok(), String.join("\n", outcome.findings));
      assertStatus(end.status(), outcome, end.toString());
      assertEquals(end.raises() ? 1 : 0, outcome.sparkRaised, end.toString());
      assertEquals(end.raises(), !outcome.rowPathErrors.isEmpty(), end.toString());
    }
  }

  @Test
  @DisplayName("make_timestamp in a literal zone does not read the session's, and what reads its "
      + "result, a filter among them, answers as Spark does, as does the cast of a TIME")
  void readersOfTheMade() {
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      var fixture = dateAndTimeFixture(datesAndTimes(year));
      String made = "make_timestamp(d, t, '" + year.zone() + "')";
      for (String list : List.of(made + " AS a", "CAST(" + made + " AS DATE) AS a",
          made + " > make_timestamp(d) AS a, greatest(" + made + ", make_timestamp(d)) AS b",
          "CAST(t AS TIMESTAMP) AS a")) {
        Outcome outcome = under(year.zone().equals("UTC") ? "+01:00" : "UTC", ZoneForm.LADDER,
            10_000, conf -> VarkaExpressionHarness.projection(year + ", " + list,
                planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
                Consumer.COLUMNS));
        assertTrue(outcome.ok(), String.join("\n", outcome.findings));
        assertTrue(outcome.served(), year + ", " + list + ": " + outcome.batches);
      }
      String condition = "make_timestamp(d, t) > make_timestamp(d)";
      Outcome filter = under(year.zone(), ZoneForm.LADDER, 10_000,
          conf -> VarkaExpressionHarness.filter(year + ", " + condition,
              VarkaHarnessPlans.condition(condition, fixture.columns()), fixture, conf));
      assertTrue(filter.ok(), String.join("\n", filter.findings));
      assertTrue(filter.served() && !filter.sparkTrue.isEmpty(), year.toString());
    }
    // The cast's date is today's, so what its batch spans depends on the day, and is not asserted.
    var times = dateAndTimeFixture(datesAndTimes(VarkaLocalLineKernels.YEARS.getFirst()));
    Outcome today = under(LOS_ANGELES, ZoneForm.LADDER, 64, conf ->
        VarkaExpressionHarness.projection("CAST(t AS TIMESTAMP)",
            planned("SELECT CAST(t AS TIMESTAMP) AS a FROM t", times.columns()), times, conf,
            Consumer.ROWS, Options.COLUMN_PATH));
    assertTrue(today.ok(), String.join("\n", today.findings));
    assertEquals(0, today.residual);
  }

  // ---------------------------------------------------------------------------------------------
  // Trees of the int and the long lane between 17 and 32 levels

  /**
   * The options of a plan from a driver whose long vector has 256 bits, whatever this host's has:
   * the default chain cap of such a plan admits the trees below (VARKA-671). Sharing and the
   * method budget are at their defaults, since a deep tree with every shared step written out may
   * be past the budget.
   */
  private static VarkaEmitOptions wideDriver() {
    var defaults = VarkaEmitOptions.DEFAULTS;
    return VarkaMatrixRuns.BASE.withZoneForm(ZoneForm.LADDER)
        .withMaxChainDepth(defaults.maxChainDepth()).withChainCapLongBits(256)
        .withCse(true).withMethodByteBudget(defaults.methodByteBudget());
  }

  /**
   * Checks that {@code list} over {@code fixture} fuses whole and answers as Spark does. Every
   * batch must be served where {@code served}, and else some batch of a few rows: one of many may
   * span more changes than any form of steps follows, on a host with no table.
   */
  private static void checkDeep(String list, ZoneYear year, int batchRows, boolean served,
      VarkaHarnessPlans.Fixture fixture) {
    String context = list + ": " + year + ", by " + batchRows;
    Outcome outcome = under(year.zone(), wideDriver(), batchRows,
        conf -> VarkaExpressionHarness.projection(context,
            planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
            Consumer.COLUMNS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    assertTrue(outcome.served() || !served && (batchRows > 64 || outcome.answered > 0),
        context + ": " + outcome.batches);
  }

  @Test
  @DisplayName("a field or the date of a computed timestamp, months between two timestamps inside "
      + "an expression, and a cut of a DATE equal Spark's across every change of a year")
  void deepTreesAcrossTheChanges() {
    // Catches: an outer conversion that reads the offset of the operand and not of the moved
    // instant, or whose batch arguments come from too narrow a range of the operand; a step
    // dropped or shared wrongly between two conversions; the day of a cut taken in UTC.
    for (ZoneYear year : VarkaLocalLineKernels.YEARS) {
      // Four changes a year, which two months more either way take near the most steps.
      boolean served = LADDER_HAS_TABLE || !year.zone().equals("Africa/Casablanca");
      var byMonths = sumFixture(monthSums(year));
      var byDays = sumFixture(sums(year));
      var instants = fixture(shuffled(instantsBeforeDays(year)));
      var pairs = pairFixture(pairs(shuffled(instantsBeforeDays(year))));
      var dates = dayFixture(days(year, true));
      var made = dateAndTimeFixture(datesAndTimes(year));
      for (int batchRows : new int[] {64, 100_000}) {
        for (String list : List.of(
            "hour(ts + ym) AS a, minute(ts - ym) AS b",
            "CAST(ts + ym AS DATE) AS a, year(ts - ym) AS b",
            "day(timestampadd(MONTH, q, ts)) AS a")) {
          checkDeep(list, year, batchRows, served, byMonths);
        }
        for (String list : List.of(
            "hour(ts + dt) AS a, second(ts - dt) AS b",
            "CAST(ts - dt AS DATE) AS a, month(ts + dt) AS b")) {
          checkDeep(list, year, batchRows, served, byDays);
        }
        for (String list : List.of(
            "CAST(date_trunc('MONTH', ts) AS DATE) AS a, hour(date_trunc('DAY', ts)) AS b",
            "CAST(time_bucket(INTERVAL '7' DAY, ts) AS DATE) AS a")) {
          checkDeep(list, year, batchRows, served, instants);
        }
        checkDeep("timestampdiff(MONTH, ts, ts2) + 1 AS a, "
            + "CASE WHEN ts < ts2 THEN timestampdiff(YEAR, ts, ts2) ELSE -1 END AS b",
            year, batchRows, served, pairs);
        for (String list : List.of(
            "date_trunc('MONTH', d) AS a, date_trunc('WEEK', d) AS b",
            "date_trunc('HOUR', d) AS a, timestampadd(MONTH, 1, d) AS b",
            "timestampdiff(MONTH, d, TIMESTAMP '2021-01-31 10:00:00') AS a")) {
          checkDeep(list, year, batchRows, served, dates);
        }
        checkDeep("minute(make_timestamp(d, t)) AS a, second(make_timestamp(d, t)) AS b", year,
            batchRows, served, made);
      }
      String condition = "timestampdiff(MONTH, ts, ts2) > 3";
      Outcome filter = under(year.zone(), wideDriver(), 10_000,
          conf -> VarkaExpressionHarness.filter(year + ", " + condition,
              VarkaHarnessPlans.condition(condition, pairs.columns()), pairs, conf));
      assertTrue(filter.ok(), String.join("\n", filter.findings));
      assertTrue(filter.served() && !filter.sparkTrue.isEmpty(), year + ": " + filter.batches);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // months_between, whose tree of three lanes fuses by default under a driver of 256-bit
  // vectors or wider

  private static final List<String> MONTHS_BETWEEN = List.of(
      "months_between(ts, ts2) AS a, months_between(ts2, ts) AS b",
      "months_between(ts, ts2, false) AS a, months_between(ts2, ts, false) AS b");

  /** Checks {@code list} under a 256-bit driver; returns the outcome, which left nothing over. */
  private static Outcome checkMonths(String list, String zone, int batchRows, List<Pair> pairs) {
    String context = list + ": " + zone + ", by " + batchRows;
    var fixture = pairFixture(pairs);
    Outcome outcome = under(zone, wideDriver(), batchRows,
        conf -> VarkaExpressionHarness.projection(context,
            planned("SELECT " + list + " FROM t", fixture.columns()), fixture, conf,
            Consumer.COLUMNS, Options.COLUMN_PATH));
    assertTrue(outcome.ok(), String.join("\n", outcome.findings));
    assertEquals(0, outcome.residual, context + ": left to the row path");
    return outcome;
  }

  @Test
  @DisplayName("months_between, rounded or not, equals Spark's bit for bit across every change of "
      + "a year, in both signs")
  void monthsBetweenAcrossTheChanges() {
    for (Window w : WINDOWS) {
      List<Pair> pairs = pairs(shuffled(instants(w)));
      for (String list : MONTHS_BETWEEN) {
        for (int batchRows : new int[] {64, 10_000}) {
          Outcome outcome = checkMonths(list, w.zone(), batchRows, pairs);
          assertTrue(batchRows > 64 || outcome.answered > 0, w + ", " + list + ": "
              + outcome.batches);
        }
      }
    }
  }

  @Test
  @DisplayName("months_between is whole on one day of the month and on two last days, counts the "
      + "seconds of a repeated hour twice, and begins a day at the end of a skipped midnight")
  void monthsBetweenByHand() {
    record Row(String zone, String ts, String ts2, double unrounded) {}
    double month = 31 * 86_400.0;
    var rows = List.of(
        new Row("UTC", "2021-03-31T10:00:00Z", "2021-02-28T23:00:00Z", 1.0),
        new Row("UTC", "2021-03-15T10:00:00Z", "2021-02-15T23:00:00Z", 1.0),
        new Row("UTC", "2021-03-30T00:00:00Z", "2021-02-28T00:00:00Z", 1 + 2 * 86_400 / month),
        new Row("UTC", "2021-02-28T00:00:01Z", "2021-03-01T00:00:00Z",
            -1 + (27 * 86_400 + 1) / month),
        new Row("UTC", "2020-12-31T23:59:59.999999Z", "2021-01-30T00:00:00Z",
            -1 + (86_400 + 86_399) / month),
        // Noon after the clocks went back, 13 hours after the day began.
        new Row(LOS_ANGELES, "2021-11-07T20:00:00Z", "2021-11-06T07:00:00Z",
            (86_400 + 13 * 3_600) / month),
        // The clocks of Havana skipped midnight on 8 March 2020: the day began at 01:00.
        new Row("America/Havana", "2020-03-08T05:00:00Z", "2020-03-07T05:00:00Z", 86_400 / month));
    for (Row r : rows) {
      var zone = DateTimeUtils.getZoneId(r.zone());
      long ts = DateTimeUtils.instantToMicros(Instant.parse(r.ts()));
      long ts2 = DateTimeUtils.instantToMicros(Instant.parse(r.ts2()));
      assertEquals(r.unrounded(), DateTimeUtils.monthsBetween(ts, ts2, false, zone), r.toString());
      assertEquals(Math.round(r.unrounded() * 1e8) / 1e8,
          DateTimeUtils.monthsBetween(ts, ts2, true, zone), r.toString());
      for (String list : MONTHS_BETWEEN) {
        Outcome outcome = checkMonths(list, r.zone(), 64, List.of(new Pair(ts, ts2),
            new Pair(null, ts2), new Pair(ts, null), new Pair(ts2, ts2)));
        assertTrue(outcome.served(), r + ": " + outcome.batches);
      }
    }
  }

  @Test
  @DisplayName("months_between is served from the first to the last local day of the calendar "
      + "lowering, and a batch past either goes to the row engine")
  void monthsBetweenAtTheEnds() {
    // 1 March -12799 and 15 August 33134.
    long first = -5_394_207 * DAY;
    long last = 11_382_643 * DAY + DAY - 1;
    for (String list : MONTHS_BETWEEN) {
      assertTrue(checkMonths(list, "UTC", 64, List.of(new Pair(first, last),
          new Pair(last - DAY / 2, first + 3 * DAY))).served(), list);
      for (Pair past : List.of(new Pair(first - 1, 0L), new Pair(0L, last + 1))) {
        assertEquals(0, checkMonths(list, "UTC", 64, List.of(past)).answered, past.toString());
      }
    }
  }
}
