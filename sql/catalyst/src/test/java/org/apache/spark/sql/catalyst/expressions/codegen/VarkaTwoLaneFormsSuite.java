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

package org.apache.spark.sql.catalyst.expressions.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.TimestampDiff;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaTwoLaneForms.Form;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.TimeType;

/**
 * The date, time and interval forms a projection leaves to the row path at two long lanes on x86
 * ({@link VarkaTwoLaneForms}, VARKA-689): the expressions the never-slower gate timed for each,
 * the neighbours of each that keep their kernels, and every one of them on a host with more lanes
 * or on Arm, where the same switch is off. The tables are written out, so a form that goes missing
 * or reaches further fails here. {@code VarkaTwoLaneDefault128Suite} runs the refused ones.
 */
@VarkaSuite
public final class VarkaTwoLaneFormsSuite {

  private static final Seq<Attribute> COLUMNS = CollectionConverters.asScala(List.<Attribute>of(
      VarkaSqlResolve.column("d", DataTypes.DateType),
      VarkaSqlResolve.column("d2", DataTypes.DateType),
      VarkaSqlResolve.column("i", DataTypes.IntegerType),
      VarkaSqlResolve.column("s1", DataTypes.ShortType),
      VarkaSqlResolve.column("y1", DataTypes.ByteType),
      VarkaSqlResolve.column("l", DataTypes.LongType),
      VarkaSqlResolve.column("x", DataTypes.DoubleType),
      VarkaSqlResolve.column("f", DataTypes.FloatType),
      VarkaSqlResolve.column("t", new TimeType(6)),
      VarkaSqlResolve.column("t2", new TimeType(6)),
      VarkaSqlResolve.column("dt", DataTypes.createDayTimeIntervalType()),
      VarkaSqlResolve.column("dt2", DataTypes.createDayTimeIntervalType()),
      VarkaSqlResolve.column("dtd", DataTypes.createDayTimeIntervalType(
          DayTimeIntervalType.DAY(), DayTimeIntervalType.DAY())),
      VarkaSqlResolve.column("ym", DataTypes.createYearMonthIntervalType()),
      VarkaSqlResolve.column("ntz", DataTypes.TimestampNTZType),
      VarkaSqlResolve.column("ntz2", DataTypes.TimestampNTZType),
      VarkaSqlResolve.column("ltzy", DataTypes.TimestampType),
      VarkaSqlResolve.column("ts2", DataTypes.TimestampType))).toSeq();

  /** What the gate timed slower for each form. */
  private static final Map<Form, List<String>> TIMED = new TreeMap<>(Map.ofEntries(
      Map.entry(Form.YM_TIMES_FLOATING, List.of("ym * 0.5D", "ym * f")),
      Map.entry(Form.YM_OVER_FLOATING, List.of("ym / x", "ym / f", "try_divide(ym, x)")),
      Map.entry(Form.SIGNUM_DT, List.of("signum(dt)")),
      Map.entry(Form.NEGATED_DT, List.of("-dt")),
      Map.entry(Form.SECOND_OF_DT, List.of("extract(SECOND FROM dt)")),
      Map.entry(Form.DATES_DIFFERENCE, List.of("d2 - d")),
      Map.entry(Form.DATE_AS_NTZ, List.of("CAST(d AS TIMESTAMP_NTZ)")),
      Map.entry(Form.BIGINT_AS_DAY_TIME,
          List.of("CAST(l AS INTERVAL SECOND)", "try_cast(l AS INTERVAL DAY)")),
      Map.entry(Form.BIGINT_AS_YEAR_MONTH,
          List.of("CAST(l AS INTERVAL MONTH)", "CAST(l AS INTERVAL YEAR)")),
      Map.entry(Form.INT_AS_DAYS, List.of("CAST(i AS INTERVAL DAY)")),
      Map.entry(Form.DT_AS_INT, List.of("CAST(dt AS INT)")),
      Map.entry(Form.DT_AS_SMALLINT, List.of("CAST(dt AS SMALLINT)")),
      Map.entry(Form.TIME_FROM_MICROS, List.of("time_from_micros(i)", "time_from_micros(s1)",
          "time_from_micros(y1)", "time_from_micros(l)", "time_from_micros(time_to_micros(t))")),
      Map.entry(Form.TIME_FROM_MILLIS, List.of("time_from_millis(i)", "time_from_millis(s1)",
          "time_from_millis(y1)", "time_from_millis(l)", "time_from_millis(time_to_millis(t2))")),
      Map.entry(Form.TIME_PLUS_DT, List.of("t + INTERVAL '0 00:00:00' DAY TO SECOND")),
      Map.entry(Form.NTZ_OF_DATE_AND_TIME,
          List.of("make_timestamp_ntz(DATE'2021-06-01', t)", "CAST(t AS TIMESTAMP_NTZ)")),
      Map.entry(Form.MILLIS_OF_TIME_AS_INT, List.of("CAST(time_to_millis(t) AS INT)")),
      Map.entry(Form.HOUR_OF_TIME_PLUS, List.of("hour(t) + 1")),
      Map.entry(Form.DATE_ADD_BIGINT, List.of("date_add(d, CAST(l AS INT))")),
      Map.entry(Form.DATE_SUB_BIGINT, List.of("date_sub(d, CAST(l AS INT))")),
      Map.entry(Form.DATE_PLUS_DAYS_OF_DT, List.of("d + dtd")),
      Map.entry(Form.NTZ_MINUS_YM, List.of("ntz - ym")),
      Map.entry(Form.ADD_BIGINT_MONTHS, List.of("timestampadd(MONTH, l, ntz)")),
      Map.entry(Form.ADD_BIGINT_QUARTERS, List.of("timestampadd(QUARTER, l, ntz)")),
      Map.entry(Form.ADD_BIGINT_YEARS, List.of("timestampadd(YEAR, l, ntz)")),
      Map.entry(Form.ADD_INT_QUARTERS, List.of("timestampadd(QUARTER, i, ntz)")),
      Map.entry(Form.ADD_INT_YEARS, List.of("timestampadd(YEAR, i, ntz)")),
      Map.entry(Form.BUCKET_OF_MONTHS, List.of("time_bucket(INTERVAL '1' MONTH, ntz)")),
      Map.entry(Form.BUCKET_IN_A_WINDOW, List.of("time_bucket(INTERVAL '7' HOUR, ntz)")),
      Map.entry(Form.BUCKET_OF_A_DAY_FROM_A_TIME,
          List.of("time_bucket(INTERVAL '1' DAY, ntz, TIMESTAMP_NTZ '1970-01-01 06:00:00')")),
      Map.entry(Form.HOURS_FROM_A_LITERAL,
          List.of("timestampdiff(HOUR, TIMESTAMP '2021-06-01 00:00:00', ltzy)")),
      Map.entry(Form.MONTHS_FROM_A_LITERAL,
          List.of("timestampdiff(MONTH, TIMESTAMP '2019-08-20 12:00:00', ltzy)")),
      Map.entry(Form.QUARTERS_FROM_A_LITERAL,
          List.of("timestampdiff(QUARTER, ltzy, TIMESTAMP '2019-08-20 12:00:00')")),
      Map.entry(Form.YEARS_FROM_A_LITERAL,
          List.of("timestampdiff(YEAR, TIMESTAMP '2019-08-20 12:00:00', ltzy)"))));

  /** The forms whose kernels were timed ahead with AVX512DQ. */
  private static final Set<Form> BUCKETS = Set.of(
      Form.BUCKET_OF_MONTHS, Form.BUCKET_IN_A_WINDOW, Form.BUCKET_OF_A_DAY_FROM_A_TIME);

  /** The neighbours of the forms above, which keep their kernels. */
  private static final List<String> KEPT = List.of(
      // The row path's own function is the dearer one, a refused form beside it or not.
      "ntz + dt", "ntz - dt", "ntz - ntz2", "-(ntz - ntz2)",
      "timestampadd(HOUR, l, ntz)", "timestampadd(DAY, i, ntz)", "CAST(d AS TIMESTAMP_NTZ) + dt",
      // Choices, hashes and the calendar fields of a TIMESTAMP_NTZ stay whatever they cost.
      "CASE WHEN dt < dt2 THEN dt END", "if(t < t2, t, t2)", "coalesce(ntz, ntz2)",
      "greatest(ltzy, ts2)", "least(t, t2)", "xxhash64(d)", "xxhash64(dt)", "year(ntz)",
      "month(ntz)", "day(ntz)", "trunc(ntz, 'MONTH')", "date_add(ntz, 1)", "date_sub(ntz, 1)",
      // The same operation by another operand, unit or mode.
      "dt * 1.5", "dt / 2", "dt / -1", "signum(ym)", "ntz + ym",
      "timestampadd(MONTH, i, ntz)", "timestampadd(YEAR, 1, ntz)", "timestampadd(QUARTER, 2L, ntz)",
      "extract(DAY FROM dt)", "extract(HOUR FROM dt)", "extract(MINUTE FROM dt)",
      "try_cast(dt AS TINYINT)", "try_cast(dt AS INT)", "CAST(dtd AS INT)",
      "CAST(i AS INTERVAL HOUR)", "CAST(s1 AS INTERVAL DAY)", "CAST(i AS INTERVAL YEAR)",
      "date_add(d, 3)", "date_add(d, i)",
      "xxhash64(d + CAST(i AS INTERVAL DAY))", "xxhash64(d - CAST(i AS INTERVAL DAY))",
      "datediff(ntz, d)", "hour(t)", "minute(t)", "second(t)", "minute(t) + 1", "hour(ntz) + 1",
      "time_to_micros(t)", "time_to_millis(t)", "CAST(t AS INT)", "CAST(t AS BIGINT)",
      "t - t2", "time_trunc('MINUTE', t)", "CAST(ntz AS TIME(6))",
      "time_bucket(INTERVAL '1' DAY, ntz)", "time_bucket(INTERVAL '0.000001' SECOND, ntz)",
      "timestampdiff(HOUR, ltzy, ts2)", "timestampdiff(MONTH, ltzy, ts2)",
      "timestampdiff(DAY, TIMESTAMP '2021-06-01 00:00:00', ltzy)", "hour(ltzy)", "CAST(l AS INT)");

  /**
   * The timed expressions, for the suite that runs them in a session. One is not there: Arrow
   * carries every day-time interval as DAY TO SECOND, so no cached table has a column {@code dtd}.
   */
  public static List<String> timedOverACachedTable() {
    return TIMED.values().stream().flatMap(List::stream).filter(s -> !s.contains("dtd")).toList();
  }

  private static List<String> reasons(Expression e, VarkaEmitOptions options, boolean twoLanes) {
    Seq<NamedExpression> entry =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
    return VarkaExpressionCompiler.declines(
        entry, COLUMNS, options, new VarkaAdmission(Set.of(), twoLanes)).values().stream()
        .map(VarkaDecline::reason).toList();
  }

  private static List<String> reasons(String sql, int avx, boolean twoLanes) {
    return reasons(parse(sql, true), level(avx), twoLanes);
  }

  /** {@code sql} resolved under the ANSI mode {@code ansi}, whatever the run's default is. */
  private static Expression parse(String sql, boolean ansi) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
    return SQLConf.withExistingConf(conf, () -> VarkaSqlResolve.parse(sql, COLUMNS));
  }

  /** Emit level {@code avx}, with chains long enough for every form at two lanes too. */
  private static VarkaEmitOptions level(int avx) {
    return VarkaEmitOptions.DEFAULTS.withMaxChainDepth(64).withUseAVX(avx);
  }

  private static final int UNKNOWN = VarkaEmitOptions.USE_AVX_UNKNOWN;
  private static final int AVX512 = VarkaEmitOptions.AVX512_LEVEL;

  @Test
  @DisplayName("every form has its timed expressions, 48 in all, and each is that form alone")
  void table() {
    assertEquals(Arrays.asList(Form.values()), List.copyOf(TIMED.keySet()));
    assertEquals(48, TIMED.values().stream().mapToInt(List::size).sum());
    var sink = new DeclineSink(COLUMNS, level(2), new VarkaAdmission(Set.of(), true));
    TIMED.forEach((form, expressions) -> {
      for (String sql : expressions) {
        Expression e = VarkaSqlResolve.bind(parse(sql, true), COLUMNS);
        assertEquals(
            Set.of(form), VarkaTwoLaneForms.formsOf(e, sql.startsWith("timestampdiff"), sink), sql);
      }
    });
  }

  @Test
  @DisplayName("a timed expression declines at two long lanes with AVX512DQ and without, a bucket "
      + "only without, and every one fuses where 64-bit masks are instructions")
  void declines() {
    TIMED.forEach((form, expressions) -> {
      for (String sql : expressions) {
        // The session resolves the unknown level on a host without AVX512DQ at 128 bits.
        boolean bucket = BUCKETS.contains(form);
        for (int avx : bucket ? new int[] {UNKNOWN, 2, AVX512} : new int[] {2, AVX512}) {
          assertEquals(avx == AVX512 && bucket
              ? List.of() : List.of(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON),
              reasons(sql, avx, true), sql + ", " + avx);
          assertEquals(List.of(), reasons(sql, avx, false), sql + ", " + avx);
        }
      }
    });
    // Untimed: Spark widens the count to a BIGINT, whose kernel it is.
    for (String sql : List.of("timestampadd(MONTH, s1, ntz)", "timestampadd(YEAR, y1, ntz)")) {
      assertEquals(List.of(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON), reasons(sql, 2, true), sql);
    }
  }

  @Test
  @DisplayName("the neighbours of the forms keep their kernels at two long lanes")
  void kept() {
    for (String sql : KEPT) {
      for (boolean twoLanes : new boolean[] {true, false}) {
        assertEquals(List.of(), reasons(sql, 2, twoLanes), sql + ", " + twoLanes);
      }
    }
  }

  @Test
  @DisplayName("the forms whose guard is ANSI's keep their kernels under LEGACY, which has none")
  void legacy() {
    for (Form form : List.of(Form.HOUR_OF_TIME_PLUS, Form.MILLIS_OF_TIME_AS_INT,
        Form.DATE_ADD_BIGINT, Form.DATE_SUB_BIGINT)) {
      String sql = TIMED.get(form).getFirst();
      assertEquals(List.of(), reasons(parse(sql, false), level(2), true), sql);
    }
  }

  @Test
  @DisplayName("timestampdiff from a literal fuses in a zone of one offset, where no run timed it")
  void zoneOfOneOffset() {
    for (String zone : List.of("UTC", "+01:00", "America/Los_Angeles")) {
      for (Form form : List.of(Form.HOURS_FROM_A_LITERAL, Form.MONTHS_FROM_A_LITERAL,
          Form.QUARTERS_FROM_A_LITERAL, Form.YEARS_FROM_A_LITERAL)) {
        String sql = TIMED.get(form).getFirst();
        var d = (TimestampDiff) parse(sql, true);
        var in = new TimestampDiff(
            d.unit(), d.startTimestamp(), d.endTimestamp(), Option.apply(zone));
        assertEquals(zone.startsWith("America")
            ? List.of(VarkaKernelPlan.TWO_LANE_TEMPORAL_REASON) : List.of(),
            reasons(in, level(2), true), zone + ", " + sql);
      }
    }
  }
}
