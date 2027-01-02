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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDerivedKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;

/**
 * The functions of a nanosecond timestamp that Spark answers from its first word alone, the value
 * floored to a microsecond. Each must compile to the kernel of its twin, the same SQL over the
 * microsecond type, reading the first word where the twin reads its column, or decline for the
 * twin's reason. The twin's answers have tests of their own, so equal kernels need no others.
 *
 * <p>A form that makes a nanosecond timestamp shares its first word alone with the twin. Its
 * kernel has a second root, the operand's nanoseconds within the microsecond, or 0.
 */
@VarkaSuite
public final class VarkaNanosTwinSuite {

  /** An int {@code i}, and {@code t} and {@code t2} of {@code type}: child columns 1 and 2. */
  private static Seq<Attribute> columns(DataType type) {
    return CollectionConverters.asScala(List.<Attribute>of(
        VarkaSqlResolve.column("i", DataTypes.IntegerType),
        VarkaSqlResolve.column("t", type), VarkaSqlResolve.column("t2", type))).toSeq();
  }

  /** The one entry {@code sql} over {@code columns}, analyzed under the ANSI mode {@code ansi}. */
  private static Seq<NamedExpression> entry(Seq<Attribute> columns, String sql, boolean ansi) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.TIMESTAMP_NANOS_TYPES_ENABLED().key(), "true");
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), Boolean.toString(ansi));
    return SQLConf.withExistingConf(conf, () -> CollectionConverters.asScala(
        List.of(VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, columns), "o"))).toSeq());
  }

  /** The kernel's tables that a twin must share, or the reason it declines with. */
  private static List<Object> kernel(DataType type, String sql, boolean ansi) {
    var columns = columns(type);
    var entry = entry(columns, sql, ansi);
    return VarkaExpressionCompiler.compile(entry, columns, VarkaMatrixRuns.BASE)
        .map(k -> List.<Object>of(k.outputs(), k.outputTypes(), k.inputOrdinals(), k.literals(),
            k.longLiterals(), k.inputBounds(), k.zones()))
        .orElseGet(() -> List.of(VarkaExpressionCompiler.declines(
            entry, columns, VarkaMatrixRuns.BASE).get(0).reason()));
  }

  /** Every timestamp column the kernel of {@code sql} reads is read as its first word. */
  private static void assertReadsFirstWords(DataType type, String sql, boolean ansi, String what) {
    var columns = columns(type);
    VarkaExpressionCompiler.compile(entry(columns, sql, ansi), columns, VarkaMatrixRuns.BASE)
        .ifPresent(k -> {
          var words = new ArrayList<VarkaDerivedInput>();
          for (int n = 0; n < k.inputOrdinals().size(); n++) {
            if (k.inputOrdinals().get(n) > 0) {
              words.add(new VarkaDerivedInput(
                  n, k.inputOrdinals().get(n), VarkaDerivedKind.NANOS_MICROS));
            }
          }
          assertTrue(!words.isEmpty(), what);
          assertEquals(words, k.derivedInputs(), what);
          assertTrue(k.families().contains(VarkaFamily.NANOS), what);
        });
  }

  /** Holds each of {@code forms}, of either kind, precision and ANSI mode, to its twin. */
  private static void assertTwins(List<String> forms) {
    assertTwins(forms, List.of(false, true));
  }

  /** {@link #assertTwins(List)} over the kinds that {@code instants} names. */
  private static void assertTwins(List<String> forms, List<Boolean> instants) {
    for (boolean instant : instants) {
      DataType micros = instant ? DataTypes.TimestampType : DataTypes.TimestampNTZType;
      for (String sql : forms) {
        for (boolean ansi : List.of(false, true)) {
          var twin = kernel(micros, sql, ansi);
          for (int precision = 7; precision <= 9; precision++) {
            DataType type = instant
                ? new TimestampLTZNanosType(precision) : new TimestampNTZNanosType(precision);
            String what = sql + " over " + type.sql() + ", ANSI " + ansi;
            assertEquals(twin, kernel(type, sql, ansi), what);
            assertReadsFirstWords(type, sql, ansi, what);
          }
          // Under the defaults a form that fuses no more is a loss, and not a decline two share.
          if (VarkaMatrixRuns.CONFIG.isEmpty()) {
            assertTrue(twin.size() > 1, sql + " over " + micros.sql() + ": " + twin);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the clock and calendar fields, by name, by extract and by date_part")
  void fields() {
    assertTwins(List.of("hour(t)", "minute(t)", "second(t)", "year(t)", "quarter(t)", "month(t)",
        "day(t)", "dayofmonth(t)", "dayofyear(t)", "dayofweek(t)", "weekday(t)", "weekofyear(t)",
        "extract(YEAR FROM t)", "extract(DOW_ISO FROM t)", "extract(MINUTE FROM t)",
        "extract(YEAROFWEEK FROM t)",
        "date_part('HOUR', t)", "date_part('WEEK', t)", "datepart('DOY', t)"));
  }

  @Test
  @DisplayName("the functions of a date: its sums, differences, months, and the days it names")
  void dateFunctions() {
    assertTwins(List.of("last_day(t)", "next_day(t, 'MONDAY')", "trunc(t, 'MONTH')",
        "trunc(t, 'WEEK')", "date_add(t, 1)", "date_add(t, i)", "dateadd(t, i)", "date_sub(t, i)",
        "datediff(t, t2)", "date_diff(t, t2)", "datediff(t, DATE '2021-03-14')",
        "add_months(t, 1)", "add_months(t, i)"));
  }

  @Test
  @DisplayName("the counts of seconds, milliseconds and microseconds since the epoch")
  void epochCounts() {
    assertTwins(List.of("unix_seconds(t)", "unix_millis(t)", "unix_micros(t)",
        "unix_seconds(t) - unix_seconds(t2)"));
  }

  @Test
  @DisplayName("a count since the epoch is under the nanosecond family's switch and its twin's")
  void epochCountSwitches() {
    for (DataType type : List.of(new TimestampNTZNanosType(9), new TimestampLTZNanosType(9))) {
      var columns = columns(type);
      for (VarkaFamily off : List.of(VarkaFamily.NANOS, VarkaFamily.TIME)) {
        for (String sql : List.of("unix_seconds(t)", "unix_millis(t)", "unix_micros(t)")) {
          var declines = VarkaExpressionCompiler.declines(entry(columns, sql, true), columns,
              VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(off), false));
          assertEquals(off.offReason(), declines.get(0).reason(), sql);
        }
      }
    }
  }

  @Test
  @DisplayName("a local time's casts to TIMESTAMP and to a TIME of up to 6 digits")
  void castsOfALocalTime() {
    assertTwins(List.of("CAST(t AS TIMESTAMP_LTZ)", "CAST(t AS TIME(0))", "CAST(t AS TIME(3))",
        "CAST(t AS TIME(6))"), List.of(false));
  }

  @Test
  @DisplayName("a cast to TIME reads the second word past 6 digits alone, and floors it only "
      + "where digits are cut")
  void castsToTime() {
    for (boolean instant : List.of(false, true)) {
      for (int from = 7; from <= 9; from++) {
        DataType type = instant ? new TimestampLTZNanosType(from) : new TimestampNTZNanosType(from);
        for (int to = 0; to <= 9; to++) {
          String what = "TIME(" + to + ") of " + type.sql();
          var columns = columns(type);
          // The second word is a short whose load names its species, so the lanes are counted.
          var kernel = VarkaExpressionCompiler.compile(
              entry(columns, "CAST(t AS TIME(" + to + "))", true), columns,
              VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(0));
          assertTrue(kernel.isPresent(), what);
          var kinds = kernel.get().derivedInputs().stream().map(VarkaDerivedInput::kind).toList();
          assertEquals(to <= 6 ? List.of(VarkaDerivedKind.NANOS_MICROS)
              : List.of(VarkaDerivedKind.NANOS_MICROS, VarkaDerivedKind.NANOS_WITHIN_MICRO),
              kinds, what);
          assertEquals(to >= 7 && from > to,
              kernel.get().longLiterals().contains(to == 7 ? 41L : 205L), what);
        }
      }
    }
  }

  /** The reasons {@code sql} over {@code type} declines for, none where it fuses. */
  private static List<String> reasons(
      DataType type, String sql, String zone, VarkaAdmission admission) {
    var columns = columns(type);
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.SESSION_LOCAL_TIMEZONE().key(), zone);
    return SQLConf.withExistingConf(conf, () -> VarkaExpressionCompiler.declines(
        entry(columns, sql, true), columns, VarkaMatrixRuns.BASE.withValidityByWidth(true)
            .withLanesOverride(0), admission).values().stream().map(d -> d.reason()).toList());
  }

  @Test
  @DisplayName("the zone family's switch stops an instant's casts under every zone, UTC too")
  void zoneSwitch() {
    var off = new VarkaAdmission(Set.of(VarkaFamily.ZONE), false);
    for (String zone : List.of("UTC", "+05:45", "America/Los_Angeles")) {
      for (String to : List.of("TIMESTAMP_NTZ", "TIME(6)", "TIME(9)")) {
        String sql = "CAST(t AS " + to + ")";
        assertEquals(List.of(VarkaFamily.ZONE.offReason()),
            reasons(new TimestampLTZNanosType(9), sql, zone, off), sql + " in " + zone);
      }
    }
  }

  @Test
  @DisplayName("a host of two long lanes declines the casts to a TIME that divide, by the kind")
  void twoLaneTimes() {
    var host = new VarkaAdmission(Set.of(), true);
    assertEquals(List.of(VarkaKernelPlan.TWO_LANE_NTZ_TIME_TRUNCATE_REASON),
        reasons(new TimestampNTZNanosType(9), "CAST(t AS TIME(3))", "UTC", host));
    assertEquals(List.of(VarkaNanosCompiler.TWO_LANE_INSTANT_TIME_REASON),
        reasons(new TimestampLTZNanosType(9), "CAST(t AS TIME(3))", "UTC", host));
    for (DataType type : List.of(new TimestampNTZNanosType(9), new TimestampLTZNanosType(9))) {
      for (String sql : List.of("CAST(t AS TIME(6))", "CAST(t AS TIME(9))")) {
        assertEquals(List.of(), reasons(type, sql, "UTC", host), sql + " of " + type.sql());
      }
    }
  }

  /** The one entry of {@code sql} over {@code type}, with the long lanes counted. */
  private static List<VarkaVectorIR> words(DataType type, String sql, boolean ansi) {
    var columns = columns(type);
    return VarkaExpressionCompiler.compile(entry(columns, sql, ansi), columns,
        VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(0))
        .orElseThrow(() -> new AssertionError(sql + " over " + type.sql() + " declines"))
        .outputs();
  }

  @Test
  @DisplayName("a value moved by whole microseconds: the first word is the twin's, and the second "
      + "is the operand's, null where the first is")
  void movedValues() {
    // Whether another operand can be null, by form.
    var forms = new LinkedHashMap<String, Boolean>();
    forms.put("t + INTERVAL '25:00:01' HOUR TO SECOND", false);
    forms.put("t + INTERVAL '3' MONTH", false);
    forms.put("t + CAST(i AS INTERVAL MONTH)", true);
    forms.put("timestampadd(MICROSECOND, 7, t)", false);
    forms.put("timestampadd(HOUR, i, t)", true);
    forms.put("timestampadd(MONTH, i, t)", true);
    for (boolean instant : List.of(false, true)) {
      DataType micros = instant ? DataTypes.TimestampType : DataTypes.TimestampNTZType;
      DataType nanos = instant ? new TimestampLTZNanosType(8) : new TimestampNTZNanosType(8);
      var here = new LinkedHashMap<>(forms);
      if (instant) {
        here.put("from_utc_timestamp(t, 'Asia/Tokyo')", false);
        here.put("to_utc_timestamp(t, 'America/New_York')", false);
      } else {
        here.put("convert_timezone('Asia/Tokyo', 'America/New_York', t)", false);
      }
      for (boolean ansi : List.of(true, false)) {
        here.forEach((sql, tied) -> {
          String what = sql + " over " + nanos.sql();
          var twin = words(micros, sql, ansi);
          var form = words(nanos, sql, ansi);
          assertEquals(twin.get(0), form.get(0), what);
          var second = ((NarrowLane) form.get(1)).child();
          if (tied) {
            var or = (BitOp) second;
            assertEquals(BitOpKind.OR, or.op(), what);
            assertEquals(BitOpKind.AND, ((BitOp) or.right()).op(), what);
            second = or.left();
          }
          assertInstanceOf(ColumnRef.class, ((WidenLane) second).child(), what);
        });
      }
    }
  }

  @Test
  @DisplayName("date_trunc is the instant's cut, of a local time in UTC, and its second word is 0")
  void truncatedValues() {
    for (String unit : List.of("YEAR", "WEEK", "DAY", "HOUR", "MILLISECOND", "MICROSECOND")) {
      String sql = "date_trunc('" + unit + "', t)";
      var instant = words(new TimestampLTZNanosType(9), sql, true);
      assertEquals(words(DataTypes.TimestampType, sql, true).get(0), instant.get(0), sql);
      for (var form : List.of(instant, words(new TimestampNTZNanosType(9), sql, true))) {
        var zero = (BitOp) ((NarrowLane) form.get(1)).child();
        assertEquals(BitOpKind.AND, zero.op(), sql);
        assertEquals(new ColumnRef(0, LaneType.LONG), zero.left(), sql);
        assertInstanceOf(LiteralSlot.class, zero.right(), sql);
      }
    }
  }

  @Test
  @DisplayName("time_bucket is the first word's bucket, and its second word is the origin's 0")
  void buckets() {
    for (boolean instant : List.of(false, true)) {
      DataType micros = instant ? DataTypes.TimestampType : DataTypes.TimestampNTZType;
      DataType nanos = instant ? new TimestampLTZNanosType(7) : new TimestampNTZNanosType(7);
      var widths = new ArrayList<>(List.of("'15' MINUTE", "'1' DAY", "'7' DAY", "'7' SECOND"));
      if (!instant) {
        widths.add("'1' MONTH");
      }
      for (String width : widths) {
        for (String origin : List.of("", ", CAST(DATE '2021-01-03' AS %s)")) {
          String sql = "time_bucket(INTERVAL " + width + ", t" + origin + ")";
          var twin = words(micros, sql.formatted(micros.sql()), true);
          var form = words(nanos, sql.formatted(nanos.sql()), true);
          assertEquals(twin.get(0), form.get(0), sql);
          var zero = (BitOp) ((NarrowLane) form.get(1)).child();
          assertEquals(BitOpKind.AND, zero.op(), sql);
          assertEquals(new ColumnRef(0, LaneType.LONG), zero.left(), sql);
          assertInstanceOf(LiteralSlot.class, zero.right(), sql);
        }
      }
    }
  }

  @Test
  @DisplayName("time_bucket declines an origin between two microseconds, and a null one")
  void bucketOrigins() {
    for (DataType type : List.of(new TimestampNTZNanosType(9), new TimestampLTZNanosType(9))) {
      var columns = columns(type);
      for (String origin : List.of("'2021-01-01 00:00:00.000000001'", "NULL")) {
        String sql =
            "time_bucket(INTERVAL '1' HOUR, t, CAST(" + origin + " AS " + type.sql() + "))";
        assertEquals(VarkaNanosCompiler.BETWEEN_MICROS_ORIGIN_REASON,
            VarkaExpressionCompiler.declines(entry(columns, sql, true), columns,
                VarkaMatrixRuns.BASE).get(0).reason(), sql);
      }
    }
  }
}
