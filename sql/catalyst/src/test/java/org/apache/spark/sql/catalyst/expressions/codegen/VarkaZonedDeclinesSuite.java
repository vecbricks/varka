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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.InSet;
import org.apache.spark.sql.catalyst.expressions.KnownNotNull;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.TryEval;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;

/**
 * The declines by name of the expressions over a {@code TIMESTAMP} (VARKA-656): what no arm
 * claims names the row that fuses it, by the exact text, at whichever site answers first - the
 * floating check, the decimal compiler, the hash's word, or one of the two ends of the fallback.
 * The tables are written out rather than read from {@code VarkaZonedDeclines}, so a class it
 * forgets, or gives another row, fails here.
 *
 * <p>A cast, a zone-reading form or a zone-free form that fuses is not judged here, so a row that
 * fuses one changes nothing in those tests. The column, the literal and the IN list are row
 * 656's own, and their test holds them to their texts.
 */
@VarkaSuite
public final class VarkaZonedDeclinesSuite {

  private static final Seq<Attribute> COLUMNS = CollectionConverters.asScala(List.<Attribute>of(
      VarkaSqlResolve.column("ts", DataTypes.TimestampType),
      VarkaSqlResolve.column("ts2", DataTypes.TimestampType),
      VarkaSqlResolve.column("ntz", DataTypes.TimestampNTZType),
      VarkaSqlResolve.column("d", DataTypes.DateType),
      VarkaSqlResolve.column("l", DataTypes.LongType),
      VarkaSqlResolve.column("i", DataTypes.IntegerType),
      VarkaSqlResolve.column("y1", DataTypes.ByteType),
      VarkaSqlResolve.column("s1", DataTypes.ShortType),
      VarkaSqlResolve.column("f", DataTypes.FloatType),
      VarkaSqlResolve.column("x", DataTypes.DoubleType),
      VarkaSqlResolve.column("d18", DataTypes.createDecimalType(18, 2)),
      VarkaSqlResolve.column("b", DataTypes.BooleanType),
      VarkaSqlResolve.column("t", new TimeType(6)),
      VarkaSqlResolve.column("dt", DataTypes.createDayTimeIntervalType()),
      VarkaSqlResolve.column("ym", DataTypes.createYearMonthIntervalType()))).toSeq();

  private static final String LTZ_COLUMN =
      "a timestamp column: the TIMESTAMP lane is row 656's";

  /** The reason the resolved expression {@code e} declines with, or empty where it fuses. */
  private static Optional<String> outcome(Expression e, Set<VarkaFamily> off,
      VarkaEmitOptions options) {
    Seq<NamedExpression> entries =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
    var declines =
        VarkaExpressionCompiler.declines(entries, COLUMNS, options, new VarkaAdmission(off, false));
    return declines.containsKey(0) ? Optional.of(declines.get(0).reason()) : Optional.empty();
  }

  private static Optional<String> outcome(Expression e) {
    return outcome(e, Set.of(), VarkaMatrixRuns.BASE);
  }

  private static Expression parse(String sql) {
    return VarkaSqlResolve.parse(sql, COLUMNS);
  }

  /** {@code sql} resolved with ANSI off, for a cast that is illegal under it. */
  private static Expression parseLegacy(String sql) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), "false");
    return SQLConf.withExistingConf(conf, () -> parse(sql));
  }

  private static Attribute column(String name) {
    return CollectionConverters.asJava(COLUMNS).stream()
        .filter(a -> a.name().equals(name)).findFirst().orElseThrow();
  }

  private static String later(String what, int row) {
    return what + " is row " + row + "'s: not fused yet";
  }

  private static void put(Map<String, String> forms, String text, String... sql) {
    for (String s : sql) {
      forms.put(s, text);
    }
  }

  /** Every form that declines has its text; a form that fuses is not judged. */
  private static void assertDeclines(Map<String, String> forms) {
    var failures = new ArrayList<String>();
    forms.forEach((sql, text) -> outcome(parse(sql))
        .filter(why -> !why.equals(text))
        .ifPresent(why -> failures.add(sql + ": " + why)));
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("each cast of a TIMESTAMP that is no identity declines naming the row of its pair, "
      + "while it declines")
  void eachCastNamesItsRow() {
    var casts = new LinkedHashMap<Expression, String>();
    casts.put(parseLegacy("CAST(b AS TIMESTAMP)"), later("CAST(BOOLEAN AS TIMESTAMP)", 669));
    casts.put(parseLegacy("CAST(ts AS BOOLEAN)"), later("CAST(TIMESTAMP AS BOOLEAN)", 669));
    casts.put(parse("CAST(y1 AS TIMESTAMP)"), later("CAST(TINYINT AS TIMESTAMP)", 669));
    casts.put(parse("CAST(ts AS TINYINT)"), later("CAST(TIMESTAMP AS TINYINT)", 669));
    casts.put(parse("CAST(s1 AS TIMESTAMP)"), later("CAST(SMALLINT AS TIMESTAMP)", 669));
    casts.put(parse("CAST(ts AS SMALLINT)"), later("CAST(TIMESTAMP AS SMALLINT)", 669));
    casts.put(parse("CAST(i AS TIMESTAMP)"), later("CAST(INT AS TIMESTAMP)", 669));
    casts.put(parse("CAST(ts AS INT)"), later("CAST(TIMESTAMP AS INT)", 669));
    casts.put(parse("CAST(l AS TIMESTAMP)"), later("CAST(BIGINT AS TIMESTAMP)", 669));
    casts.put(parse("CAST(ts AS BIGINT)"), later("CAST(TIMESTAMP AS BIGINT)", 669));
    casts.put(parse("CAST(f AS TIMESTAMP)"), later("CAST(FLOAT AS TIMESTAMP)", 669));
    casts.put(parse("CAST(ts AS FLOAT)"), later("CAST(TIMESTAMP AS FLOAT)", 669));
    casts.put(parse("CAST(x AS TIMESTAMP)"), later("CAST(DOUBLE AS TIMESTAMP)", 669));
    casts.put(parse("CAST(ts AS DOUBLE)"), later("CAST(TIMESTAMP AS DOUBLE)", 669));
    casts.put(parse("CAST(d18 AS TIMESTAMP)"), later("CAST(DECIMAL(18,2) AS TIMESTAMP)", 669));
    casts.put(parse("CAST(ts AS DECIMAL(18, 6))"),
        later("CAST(TIMESTAMP AS DECIMAL(18,6))", 669));
    casts.put(parse("CAST(ts AS DECIMAL(20, 6))"),
        later("CAST(TIMESTAMP AS DECIMAL(20,6))", 669));
    casts.put(parse("CAST(d AS TIMESTAMP)"), later("CAST(DATE AS TIMESTAMP)", 690));
    casts.put(parse("CAST(ts AS DATE)"), later("CAST(TIMESTAMP AS DATE)", 657));
    casts.put(parse("CAST(ntz AS TIMESTAMP)"), later("CAST(TIMESTAMP_NTZ AS TIMESTAMP)", 690));
    casts.put(parse("CAST(ts AS TIMESTAMP_NTZ)"), later("CAST(TIMESTAMP AS TIMESTAMP_NTZ)", 669));
    casts.put(VarkaSqlResolve.parseAsWritten("CAST(t AS TIMESTAMP)", COLUMNS),
        later("CAST(TIME(6) AS TIMESTAMP)", 669));
    // As a query hands it: the optimizer's rewrite of the TIME cast, which row 670 builds.
    casts.put(parse("CAST(t AS TIMESTAMP)"), later("make_timestamp", 670));
    casts.put(parse("CAST(ts AS TIME)"), later("CAST(TIMESTAMP AS TIME(6))", 669));

    var failures = new ArrayList<String>();
    casts.forEach((e, text) -> outcome(e)
        .filter(why -> !why.equals(text))
        .ifPresent(why -> failures.add(e.sql() + ": " + why)));
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("every other expression that reads the session time zone over a TIMESTAMP "
      + "declines naming its row, while it declines")
  void eachZoneReadingFormNamesItsRow() {
    var forms = new LinkedHashMap<String, String>();
    put(forms, later("hour of a TIMESTAMP", 657), "hour(ts)", "extract(HOUR FROM ts)");
    put(forms, later("minute of a TIMESTAMP", 657), "minute(ts)");
    put(forms, later("second of a TIMESTAMP", 657), "second(ts)");
    put(forms, later("CAST(TIMESTAMP AS DATE)", 657),
        "year(ts)", "last_day(ts)", "date_part('YEAR', ts)");
    put(forms, later("CAST(DATE AS TIMESTAMP)", 690), "d < ts");
    put(forms, later("CAST(TIMESTAMP_NTZ AS TIMESTAMP)", 690), "ntz < ts");
    put(forms, later("the fractional second of a TIMESTAMP", 668), "extract(SECOND FROM ts)");
    put(forms, later("time_bucket of a TIMESTAMP", 668), "time_bucket(INTERVAL '1' HOUR, ts)");
    put(forms, later("date_trunc", 670), "date_trunc('HOUR', ts)");
    put(forms, later("months_between", 670), "months_between(ts, ts2)");
    put(forms, later("from_utc_timestamp", 670), "from_utc_timestamp(ts, 'Asia/Kathmandu')");
    put(forms, later("to_utc_timestamp", 670), "to_utc_timestamp(ts, 'Asia/Kathmandu')");
    put(forms, later("convert_timezone", 670), "convert_timezone('Asia/Kathmandu', ts)",
        "convert_timezone('UTC', 'Asia/Kathmandu', ntz)");
    put(forms, later("make_timestamp", 670), "make_timestamp(i, i, i, i, i, i)",
        "try_make_timestamp(i, i, i, i, i, i)", "make_timestamp_ltz(i, i, i, i, i, i)",
        "make_timestamp(d, t)", "make_timestamp_ltz(d, t)", "try_make_timestamp(d, t)");
    put(forms, later("TIMESTAMP minus TIMESTAMP", 671), "ts - ts2", "ts - d");
    put(forms, later("a TIMESTAMP plus a day-time interval", 671), "ts + dt", "ts - dt");
    put(forms, later("a TIMESTAMP plus a year-month interval", 671), "ts + ym");
    put(forms, later("timestampadd of a TIMESTAMP", 671), "timestampadd(HOUR, i, ts)");
    put(forms, later("timestampdiff of a TIMESTAMP", 671), "timestampdiff(HOUR, ts, ts2)");
    assertDeclines(forms);
  }

  @Test
  @DisplayName("every expression over a TIMESTAMP that reads no time zone and is a later row's "
      + "declines naming that row, while it declines")
  void eachZoneFreeFormNamesItsRow() {
    var forms = new LinkedHashMap<String, String>();
    put(forms, later("timestamp_seconds", 667),
        "timestamp_seconds(l)", "timestamp_seconds(x)", "timestamp_seconds(f)");
    put(forms, later("timestamp_millis", 667), "timestamp_millis(l)");
    put(forms, later("timestamp_micros", 667), "timestamp_micros(l)");
    put(forms, later("unix_seconds", 667), "unix_seconds(ts)");
    put(forms, later("unix_millis", 667), "unix_millis(ts)");
    put(forms, later("unix_micros", 667), "unix_micros(ts)");
    put(forms, later("a hash of a TIMESTAMP", 667), "hash(ts)", "xxhash64(ts)");
    put(forms, "DateFormatClass over a TIMESTAMP: no row of milestone 9 fuses it",
        "date_format(ts, 'yyyy')");
    put(forms, "CAST(TIMESTAMP AS STRING): a STRING side is out by the owner's decision of "
        + "14 October 2026", "CAST(ts AS STRING)");
    assertDeclines(forms);
  }

  @Test
  @DisplayName("arithmetic over a TIMESTAMP that is NULL on an error names the type and what "
      + "declines, while it declines")
  void nullOnErrorFormsNameTheType() {
    var forms = new LinkedHashMap<String, String>();
    String tail = " that is NULL on an error: no row fuses it yet";
    put(forms, "a TIMESTAMP plus a day-time interval" + tail,
        "try_add(ts, dt)", "try_subtract(ts, dt)");
    put(forms, "a TIMESTAMP plus a year-month interval" + tail,
        "try_add(ts, ym)", "try_subtract(ts, ym)");
    put(forms, "TIMESTAMP minus TIMESTAMP" + tail,
        "try_subtract(ts, ts2)", "try_subtract(ts, d)", "try_subtract(d, ts)");
    assertDeclines(forms);
  }

  @Test
  @DisplayName("a cast between a TIMESTAMP and a nanosecond timestamp names row 674")
  void nanosecondCastsName674() {
    Attribute ts = column("ts");
    for (DataType nanos : List.of(new TimestampLTZNanosType(9), new TimestampNTZNanosType(9))) {
      Expression to = new Cast(ts, nanos, Option.empty(), EvalMode.LEGACY());
      outcome(to).ifPresent(why ->
          assertEquals(later("CAST(TIMESTAMP AS " + nanos.sql() + ")", 674), why));
      Expression from = new Cast(Literal.create(null, nanos), DataTypes.TimestampType,
          Option.empty(), EvalMode.LEGACY());
      assertEquals(Optional.of(later("CAST(" + nanos.sql() + " AS TIMESTAMP)", 674)),
          VarkaZonedDeclines.reason(from));
    }
  }

  @Test
  @DisplayName("a TIMESTAMP column, a literal and an IN list decline naming row 656")
  void columnLiteralAndInName656() {
    var forms = new LinkedHashMap<String, String>();
    put(forms, LTZ_COLUMN, "ts < ts2", "ts = ts2", "ts <=> ts2", "ts IS NULL",
        "greatest(ts, ts2)", "coalesce(ts, ts2)", "if(ts IS NULL, ts2, ts)");
    put(forms, later("a TIMESTAMP literal", 656), "TIMESTAMP '2021-06-01 12:00:00Z' < ts");
    put(forms, later("IN over a TIMESTAMP", 656),
        "ts IN (TIMESTAMP '2021-06-01 12:00:00Z', TIMESTAMP '1969-12-31 18:00:00Z')");
    var failures = new ArrayList<String>();
    forms.forEach((sql, text) -> {
      Optional<String> why = outcome(parse(sql));
      if (!why.equals(Optional.of(text))) {
        failures.add(sql + ": " + why.orElse("fused"));
      }
    });
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("the arms that no SQL reaches answer by their class")
  void armsNoSqlReaches() {
    Attribute ts = column("ts");
    scala.collection.immutable.Set<Object> two =
        CollectionConverters.asScala(Set.<Object>of(1L, 2L)).<Object>toSet();
    assertEquals(Optional.of(later("known_not_null of a TIMESTAMP", 667)),
        VarkaZonedDeclines.reason(new KnownNotNull(ts)));
    assertEquals(Optional.of(later("try_eval of a TIMESTAMP", 667)),
        VarkaZonedDeclines.reason(new TryEval(ts)));
    assertEquals(Optional.of(later("IN over a TIMESTAMP", 656)),
        VarkaZonedDeclines.reason(new InSet(ts, two)));
    assertEquals(Optional.of("Cast over a TIMESTAMP: no row of milestone 9 fuses it"),
        VarkaZonedDeclines.reason(
            new Cast(ts, DataTypes.BinaryType, Option.empty(), EvalMode.LEGACY())));
  }

  @Test
  @DisplayName("an expression with no TIMESTAMP operand or result is not this table's")
  void noTimestampIsNotAnswered() {
    for (String sql : List.of(
        "hour(ntz)", "hour(t)", "ntz - ntz", "i % 7", "CAST(ntz AS DATE)")) {
      assertEquals(Optional.empty(), VarkaZonedDeclines.reason(parse(sql)), sql);
    }
    // The one answer the table gives with no TIMESTAMP in the tree, on purpose: row 670 owns
    // convert_timezone for both timestamp types.
    assertEquals(Optional.of(later("convert_timezone", 670)),
        VarkaZonedDeclines.reason(parse("convert_timezone('UTC', 'Asia/Kathmandu', ntz)")));
  }
}
