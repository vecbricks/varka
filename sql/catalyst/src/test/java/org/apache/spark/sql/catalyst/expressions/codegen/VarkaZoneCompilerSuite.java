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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.ConvertTimezone;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.FromUTCTimestamp;
import org.apache.spark.sql.catalyst.expressions.Hour;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.Minute;
import org.apache.spark.sql.catalyst.expressions.MonthsBetween;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.Second;
import org.apache.spark.sql.catalyst.expressions.SecondWithFraction;
import org.apache.spark.sql.catalyst.expressions.SubtractTimestamps;
import org.apache.spark.sql.catalyst.expressions.TimeBucket;
import org.apache.spark.sql.catalyst.expressions.TimestampAdd;
import org.apache.spark.sql.catalyst.expressions.TimestampAddInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampAddYMInterval;
import org.apache.spark.sql.catalyst.expressions.TimestampDiff;
import org.apache.spark.sql.catalyst.expressions.ToUTCTimestamp;
import org.apache.spark.sql.catalyst.expressions.TruncTimestamp;
import org.apache.spark.sql.catalyst.expressions.UnaryMinus;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaZoneCompiler.TwoLaneForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.Greatest;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.AddMonths;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.DayOfMonth;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Month;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.TruncDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.Year;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoZone;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaClockTurn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.NextDay;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDateNodes.SubDays;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ClockField;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaOperandRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRangeAnalysis;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.TruncLevel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstantKept;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToLocal;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.DayTimeIntervalType;
import org.apache.spark.sql.types.TimeType;
import org.apache.spark.sql.types.TimestampLTZNanosType;
import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.sql.types.YearMonthIntervalType;

/**
 * What {@link VarkaZoneCompiler} makes of an instant in each kind of time zone - itself, a sum, or
 * a node that names the zone - and the reason it gives where it makes nothing; and the claims of
 * its family, each under the family's switch. The way back, from a local time, is held to the same.
 */
@VarkaSuite
public final class VarkaZoneCompilerSuite {

  private static final Attribute TS = VarkaSqlResolve.column("ts", DataTypes.TimestampType);
  private static final Seq<Attribute> COLUMNS =
      CollectionConverters.asScala(List.of(TS)).toSeq();

  private static final List<String> FIELDS = List.of(
      "hour(ts)", "minute(ts)", "second(ts)", "CAST(ts AS DATE)", "CAST(ts AS TIME)",
      "CAST(ts AS TIME(3))", "CAST(ts AS TIME(0))");

  private static final ColumnRef INSTANT = new ColumnRef(0, LaneType.LONG);

  /** 18 hours in microseconds, written out: the compiler takes it from another constant. */
  private static final long EIGHTEEN_HOURS = 64_800_000_000L;

  private static DeclineSink sink() {
    return new DeclineSink(COLUMNS, VarkaMatrixRuns.BASE);
  }

  private static Optional<VarkaVectorIR> toLocal(
      String zone, VarkaVectorIR instant, DeclineSink sink) {
    Option<String> id = Option.apply(zone);
    return VarkaZoneCompiler.toLocal(new Hour(TS, id), id, instant, sink);
  }

  /** Asserts that {@code zone} gives nothing over {@code instant}, for {@code reason}. */
  private static void assertDeclines(String reason, String zone, VarkaVectorIR instant) {
    var sink = sink();
    assertEquals(Optional.empty(), toLocal(zone, instant, sink), zone);
    assertEquals(reason, sink.take().orElseThrow().reason());
    assertEquals(List.of(), sink.zoneIds(), zone);
    assertEquals(List.of(), sink.longLiteralValues(), zone);
  }

  @Test
  @DisplayName("under UTC the local time is the instant itself, in every spelling of UTC")
  void utcIsTheOperand() {
    for (String zone : List.of("UTC", "Z", "Etc/UTC", "GMT", "UT", "+00:00")) {
      var sink = sink();
      assertSame(INSTANT, toLocal(zone, INSTANT, sink).orElseThrow(), zone);
      assertEquals(List.of(), sink.longLiteralValues(), zone);
      assertEquals(List.of(), sink.zoneIds(), zone);
    }
  }

  @Test
  @DisplayName("a fixed offset is a sum with a literal, inside 18 hours of the ends of a long, "
      + "and every offset has the same tree")
  void fixedOffsetIsSum() {
    var want = new IntArith(IntOp.ADD, Overflow.WRAP,
        new GuardedRange(INSTANT, Long.MIN_VALUE + EIGHTEEN_HOURS,
            Long.MAX_VALUE - EIGHTEEN_HOURS),
        new LiteralSlot(0, LaneType.LONG));
    // The last two are regions whose offset never changes; the sign in Etc/GMT+5 is POSIX's.
    var offsets = Map.of("+01:00", 3_600L, "+1:00", 3_600L, "-08:00", -28_800L, "+05:45", 20_700L,
        "+18:00", 64_800L, "-18:00", -64_800L, "+00:00:01", 1L, "Etc/GMT+5", -18_000L,
        "GMT+1", 3_600L);
    offsets.forEach((zone, seconds) -> {
      var sink = sink();
      assertEquals(want, toLocal(zone, INSTANT, sink).orElseThrow(), zone);
      assertEquals(List.of(seconds * 1_000_000L), sink.longLiteralValues(), zone);
      assertEquals(List.of(), sink.zoneIds(), zone);
    });
  }

  @Test
  @DisplayName("a field of the clock under a fixed offset reads the instant less up to a day, or "
      + "before 1970 plus less than one, with no guard, and every offset has the same tree")
  void clockOfFixedOffset() {
    var before = new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, INSTANT, slot(0)), slot(1));
    var count = wrapping(IntOp.ADD, INSTANT, wrapping(IntOp.ADD, before, slot(2)));
    Map.of("+01:00", -82_800L, "-08:00", -28_800L, "+18:00", -21_600L, "Etc/GMT+5", -18_000L)
        .forEach((zone, seconds) -> {
          var id = Option.apply(zone);
          Map.<Expression, VarkaClockTurn>of(new Hour(TS, id), VarkaClockTurn.HOUR,
              new Minute(TS, id), VarkaClockTurn.MINUTE,
              new Second(TS, id), VarkaClockTurn.SECOND).forEach((field, turn) -> {
                var kernel = compiled(List.of(field), VarkaMatrixRuns.BASE.withClockTurns(true),
                    Set.of());
                assertEquals(List.of(new NarrowLane(new ClockField(count, turn))),
                    kernel.outputs(), zone);
                assertEquals(List.of(63L, MICROS_PER_DAY, seconds * 1_000_000L),
                    kernel.longLiterals(), zone);
              });
        });
  }

  @Test
  @DisplayName("a zone whose offset changes is a node over the column, and is listed once")
  void changingZoneIsNode() {
    // Kathmandu's changes are all past ones, and it is no fixed zone for them.
    for (String zone : List.of("America/Los_Angeles", "Australia/Lord_Howe", "Asia/Kathmandu",
        "Pacific/Apia", "Africa/Casablanca")) {
      var sink = sink();
      assertEquals(new ToLocal(INSTANT, 0), toLocal(zone, INSTANT, sink).orElseThrow(), zone);
      assertEquals(List.of(zone), sink.zoneIds());
      assertEquals(List.of(), sink.longLiteralValues(), zone);
    }
    var sink = sink();
    assertEquals(new ToLocal(INSTANT, 0), toLocal("PST", INSTANT, sink).orElseThrow());
    assertEquals(new ToLocal(INSTANT, 1), toLocal("Europe/Paris", INSTANT, sink).orElseThrow());
    assertEquals(new ToLocal(INSTANT, 0),
        toLocal("America/Los_Angeles", INSTANT, sink).orElseThrow());
    assertEquals(List.of("America/Los_Angeles", "Europe/Paris"), sink.zoneIds());
  }

  @Test
  @DisplayName("a computed instant declines where the offset changes, and not where it is fixed")
  void computedOperand() {
    var computed = new BitOp(BitOpKind.XOR, INSTANT, new ColumnRef(1, LaneType.LONG));
    assertDeclines(
        VarkaZoneCompiler.unrangedReason("BitOp/LONG"), "America/Los_Angeles", computed);
    assertSame(computed, toLocal("UTC", computed, sink()).orElseThrow());
    assertTrue(toLocal("+01:00", computed, sink()).isPresent());
    // A column under a range guard still has the column's range.
    var guarded = new GuardedRange(INSTANT, 0, Long.MAX_VALUE);
    assertEquals(new ToLocal(guarded, 0),
        toLocal("America/Los_Angeles", guarded, sink()).orElseThrow());
  }

  @Test
  @DisplayName("no zone, an unknown zone, a zone with no data and another lane decline by name")
  void declinesByName() {
    assertDeclines("a zone-aware expression with no time zone, which the analyzer sets", null,
        INSTANT);
    assertDeclines("the time zone Mars/Olympus does not resolve on this JVM", "Mars/Olympus",
        INSTANT);
    assertDeclines("a timestamp operand that is not on the long lane", "UTC", new ColumnRef(0));
    VarkaZoneCompiler.setProviderForTesting(id -> null);
    try {
      assertDeclines("the time zone America/Los_Angeles: its rules fail the zone data's check on"
          + " this JVM, so no kernel reads it", "PST", INSTANT);
      // A fixed zone asks for no data.
      assertTrue(toLocal("Etc/GMT+5", INSTANT, sink()).isPresent());
    } finally {
      VarkaZoneCompiler.setProviderForTesting(null);
    }
    assertTrue(toLocal("PST", INSTANT, sink()).isPresent());
  }

  @Test
  @DisplayName("the zone data calls a zone fixed exactly where the compiler folds it")
  void fixedAsTheData() {
    var ids = new ArrayList<>(ZoneId.getAvailableZoneIds());
    ids.addAll(ZoneId.SHORT_IDS.keySet());
    var different = new ArrayList<String>();
    for (String id : ids) {
      var sink = sink();
      boolean folded = !(toLocal(id, INSTANT, sink).orElseThrow() instanceof ToLocal);
      if (folded != VarkaChronoZone.of(id).fixed()
          || folded != DateTimeUtils.getZoneId(id).getRules().isFixedOffset()) {
        different.add(id);
      }
    }
    assertEquals(List.of(), different);
  }

  /** The reason {@code sql} declines with under the switches {@code off}. */
  private static String reason(String sql, Set<VarkaFamily> off) {
    Expression e = VarkaSqlResolve.parse(sql, COLUMNS);
    Seq<NamedExpression> entries =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
    var declines = VarkaExpressionCompiler.declines(
        entries, COLUMNS, VarkaMatrixRuns.BASE, new VarkaAdmission(off, false));
    assertTrue(declines.containsKey(0), sql + " fused");
    return declines.get(0).reason();
  }

  @Test
  @DisplayName("the family's switch covers the three fields and the casts, and the TIME family's "
      + "does not")
  void oneSwitch() {
    for (String sql : FIELDS) {
      assertEquals(VarkaFamily.ZONE.offReason(), reason(sql, Set.of(VarkaFamily.ZONE)), sql);
    }
    for (String sql : FIELDS) {
      var fused = compiled(List.of(VarkaSqlResolve.parse(sql, COLUMNS)), VarkaMatrixRuns.BASE,
          Set.of(VarkaFamily.TIME));
      assertEquals(List.of(VarkaFamily.ZONE), fused.families(), sql);
    }
  }

  /** The kernel of {@code entries}, those that fuse. */
  private static CompiledVarkaProjection compiled(List<? extends Expression> entries,
      VarkaEmitOptions options, Set<VarkaFamily> off) {
    var named = new ArrayList<NamedExpression>();
    entries.forEach(e -> named.add(VarkaSqlResolve.named(e, "o" + named.size())));
    return VarkaExpressionCompiler.compilePartial(CollectionConverters.asScala(named).toSeq(),
        COLUMNS, options, new VarkaAdmission(off, false)).orElseThrow().fused();
  }

  /** {@code tree} with its timestamp, the first column, replaced by {@code by}. */
  private static VarkaVectorIR over(VarkaVectorIR tree, VarkaVectorIR by) {
    if (tree.equals(INSTANT)) {
      return by;
    }
    var children = Arrays.stream(VarkaVectorIR.childrenOf(tree)).map(c -> over(c, by))
        .toArray(VarkaVectorIR[]::new);
    return children.length == 0 ? tree : VarkaVectorIR.withChildren(tree, children);
  }

  @Test
  @DisplayName("a field of a TIMESTAMP is the field of a TIMESTAMP_NTZ over the local time")
  void fieldsAreTheNtzTrees() {
    Attribute column = VarkaSqlResolve.column("ntz", DataTypes.TimestampNTZType);
    Seq<Attribute> ntzColumns = CollectionConverters.asScala(List.of(column)).toSeq();
    for (String sql : FIELDS) {
      Expression over = VarkaSqlResolve.parse(sql.replace("ts", "ntz"), ntzColumns);
      Seq<NamedExpression> entry =
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(over, "o"))).toSeq();
      var twin = VarkaExpressionCompiler.compile(entry, ntzColumns, VarkaMatrixRuns.BASE)
          .orElseThrow();
      // Parsed in Los Angeles, as every expression of a test is.
      var zoned = compiled(List.of(VarkaSqlResolve.parse(sql, COLUMNS)), VarkaMatrixRuns.BASE,
          Set.of());
      assertEquals(List.of(over(twin.outputs().getFirst(), new ToLocal(INSTANT, 0))),
          zoned.outputs(), sql);
      assertEquals(twin.longLiterals(), zoned.longLiterals(), sql);
      assertEquals(List.of("America/Los_Angeles"), zoned.zones(), sql);
    }
    var utc = compiled(List.of(new Hour(TS, Option.apply("UTC"))), VarkaMatrixRuns.BASE, Set.of());
    var hour = VarkaExpressionCompiler.compile(CollectionConverters.asScala(List.of(
        VarkaSqlResolve.named(new Hour(column, Option.apply("UTC")), "o"))).toSeq(), ntzColumns,
        VarkaMatrixRuns.BASE).orElseThrow();
    assertEquals(hour.outputs(), utc.outputs());
    assertEquals(List.of(), utc.zones());
  }

  @Test
  @DisplayName("the cast to DATE is one kernel in every mode")
  void castToDate() {
    var zone = Option.apply("America/Los_Angeles");
    var ansi = compiled(List.of(new Cast(TS, DataTypes.DateType, zone, EvalMode.ANSI())),
        VarkaMatrixRuns.BASE, Set.of());
    for (var mode : List.of(EvalMode.LEGACY(), EvalMode.TRY())) {
      var other = compiled(List.of(new Cast(TS, DataTypes.DateType, zone, mode)),
          VarkaMatrixRuns.BASE, Set.of());
      assertEquals(ansi.outputs(), other.outputs(), mode.toString());
      assertEquals(ansi.longLiterals(), other.longLiterals(), mode.toString());
    }
  }

  @Test
  @DisplayName("the cast to TIMESTAMP_NTZ is the local time itself in every mode, and the cast to "
      + "TIME one kernel")
  void castsToTheLocalTime() {
    var zone = Option.apply("America/Los_Angeles");
    var time = compiled(List.of(new Cast(TS, new TimeType(3), zone, EvalMode.ANSI())),
        VarkaMatrixRuns.BASE, Set.of());
    for (var mode : List.of(EvalMode.ANSI(), EvalMode.LEGACY(), EvalMode.TRY())) {
      var local = compiled(List.of(new Cast(TS, DataTypes.TimestampNTZType, zone, mode)),
          VarkaMatrixRuns.BASE, Set.of());
      assertEquals(List.of(new ToLocal(INSTANT, 0)), local.outputs(), mode.toString());
      assertEquals(List.of(VarkaFamily.ZONE), local.families(), mode.toString());
      assertEquals(List.of("America/Los_Angeles"), local.zones(), mode.toString());
      var other = compiled(List.of(new Cast(TS, new TimeType(3), zone, mode)),
          VarkaMatrixRuns.BASE, Set.of());
      assertEquals(time.outputs(), other.outputs(), mode.toString());
      assertEquals(time.longLiterals(), other.longLiterals(), mode.toString());
    }
    assertEquals(VarkaFamily.ZONE.offReason(),
        reason("CAST(ts AS TIMESTAMP_NTZ)", Set.of(VarkaFamily.ZONE)));
  }

  @Test
  @DisplayName("on a host of two long lanes a cast to a TIME below the microsecond declines by "
      + "name in every zone, and the casts to TIME and to TIMESTAMP_NTZ do not")
  void castsToTheLocalTimeAtTwoLanes() {
    for (String zone : List.of("+01:00", "America/Los_Angeles")) {
      for (boolean twoLanes : new boolean[] {true, false}) {
        for (DataType to : List.of(new TimeType(0), new TimeType(3), new TimeType(5),
            new TimeType(6), DataTypes.TimestampNTZType)) {
          boolean cut = to instanceof TimeType t && t.precision() < 6;
          Seq<NamedExpression> entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(
              new Cast(TS, to, Option.apply(zone), EvalMode.ANSI()), "o"))).toSeq();
          var declines = VarkaExpressionCompiler.declines(
              entry, COLUMNS, VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), twoLanes));
          assertEquals(twoLanes && cut ? VarkaZoneCompiler.TWO_LANE_TIME_TRUNCATE_REASON : null,
              declines.isEmpty() ? null : declines.get(0).reason(), zone + ", " + to);
        }
      }
    }
  }

  /** The kernel of {@code sql} over a column {@code t} of {@code type}, an int and a string. */
  private static CompiledVarkaProjection calendarForm(String sql, DataType type) {
    Seq<Attribute> columns = CollectionConverters.asScala(List.<Attribute>of(
        VarkaSqlResolve.column("t", type), VarkaSqlResolve.column("i", DataTypes.IntegerType),
        VarkaSqlResolve.column("s", DataTypes.StringType))).toSeq();
    Seq<NamedExpression> entry = CollectionConverters.asScala(
        List.of(VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, columns), "o"))).toSeq();
    return VarkaExpressionCompiler.compile(entry, columns, VarkaMatrixRuns.BASE)
        .orElseThrow(() -> new AssertionError(sql + " over " + type + " declines"));
  }

  @Test
  @DisplayName("each calendar form of a TIMESTAMP is the form of a TIMESTAMP_NTZ over the local "
      + "time, the guard on its day included")
  void calendarFieldsAreTheNtzTrees() {
    for (String sql : List.of("year(t)", "quarter(t)", "month(t)", "day(t)", "dayofyear(t)",
        "weekofyear(t)", "extract(YEAROFWEEK FROM t)", "last_day(t)", "next_day(t, 'MONDAY')",
        "next_day(t, s)", "trunc(t, 'YEAR')", "trunc(t, 'QUARTER')", "trunc(t, 'MONTH')",
        "trunc(t, 'WEEK')", "trunc(t, s)", "add_months(t, 1)", "add_months(t, i)")) {
      var twin = calendarForm(sql, DataTypes.TimestampNTZType);
      // Parsed in Los Angeles, as every expression of a test is.
      var zoned = calendarForm(sql, DataTypes.TimestampType);
      assertEquals(List.of(over(twin.outputs().getFirst(), new ToLocal(INSTANT, 0))),
          zoned.outputs(), sql);
      assertEquals(twin.literals(), zoned.literals(), sql);
      assertEquals(twin.longLiterals(), zoned.longLiterals(), sql);
      assertEquals(twin.inputBounds(), zoned.inputBounds(), sql);
      assertEquals(twin.derivedInputs(), zoned.derivedInputs(), sql);
      assertEquals(List.of("America/Los_Angeles"), zoned.zones(), sql);
    }
    // The guard's days, written out: 1 March -12799 and 15 August 33134.
    var guards = new LinkedHashSet<GuardedRange>();
    collect(calendarForm("year(t)", DataTypes.TimestampType).outputs().getFirst(),
        GuardedRange.class, guards);
    assertEquals(List.of(List.of(-5_394_207L, 11_382_643L)),
        guards.stream().map(g -> List.of(g.lo(), g.hi())).toList());
  }

  @Test
  @DisplayName("a calendar field over a day shift of the cast declines, since no range rule covers "
      + "the shifted day")
  void calendarFieldOverADayShiftDeclines() {
    assertEquals("day producer the calendar range analysis does not bound",
        reason("year(date_add(ts, 1))", Set.of()));
  }

  @Test
  @DisplayName("the family's switch covers a calendar field of a TIMESTAMP, through its cast")
  void switchCoversCalendarFields() {
    assertEquals(VarkaFamily.ZONE.offReason(), reason("year(ts)", Set.of(VarkaFamily.ZONE)));
  }

  // ---------------------------------------------------------------------------------------------
  // Over a computed timestamp

  private static final long HOUR = 3_600_000_000L;

  private static final Attribute TS2 = VarkaSqlResolve.column("ts2", DataTypes.TimestampType);
  private static final Attribute DT =
      VarkaSqlResolve.column("dt", DataTypes.createDayTimeIntervalType());

  /** {@code ts} plus {@code interval} in {@code zone}. */
  private static TimestampAddInterval plus(Expression interval, String zone) {
    return new TimestampAddInterval(TS, interval, Option.apply(zone), false);
  }

  private static Literal dayTime(Long micros) {
    return new Literal(micros, DataTypes.createDayTimeIntervalType());
  }

  /** The kernel of {@code entry} over {@code ts}, {@code ts2} and {@code dt}, if it fuses. */
  private static Optional<CompiledVarkaProjection> ofTimestamps(Expression entry) {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2, DT)).toSeq();
    Seq<NamedExpression> entries =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(entry, "o"))).toSeq();
    return VarkaExpressionCompiler.compilePartial(
        entries, columns, VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), false))
        .map(PartialVarkaProjection::fused);
  }

  /** The nodes of type {@code type} in {@code tree}, a shared one once for each path to it. */
  private static <T> void collect(VarkaVectorIR tree, Class<T> type, Set<T> found) {
    if (type.isInstance(tree)) {
      found.add(type.cast(tree));
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(tree)) {
      collect(child, type, found);
    }
  }

  private static Set<ToLocal> localTimes(CompiledVarkaProjection kernel) {
    var found = new LinkedHashSet<ToLocal>();
    kernel.outputs().forEach(o -> collect(o, ToLocal.class, found));
    return found;
  }

  @Test
  @DisplayName("a zoned field over greatest of two timestamps holds one local time over the "
      + "greatest")
  void fieldOverGreatest() {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2, DT)).toSeq();
    var kernel = ofTimestamps(VarkaSqlResolve.parse("hour(greatest(ts, ts2))", columns));
    var found = localTimes(kernel.orElseThrow());
    assertEquals(1, found.size());
    assertEquals(new Greatest(INSTANT, new ColumnRef(1, LaneType.LONG)),
        found.iterator().next().instant());
  }

  @Test
  @DisplayName("a literal that no batch can leave out declines its field, a default of coalesce "
      + "or greatest over a column does not")
  void literalDefaults() {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2, DT)).toSeq();
    String old = "TIMESTAMP '1970-01-01 00:00:00'";
    for (String operand : List.of("CASE WHEN ts < ts2 THEN ts ELSE " + old + " END",
        "IF(ts < ts2, " + old + ", ts)",
        // The CASE is null with no null in any column, so the default is always in the range.
        "greatest(CASE WHEN ts < ts2 THEN ts END, " + old + ")",
        "least(" + old + ", CASE WHEN ts < ts2 THEN ts END)")) {
      Seq<NamedExpression> entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(
          VarkaSqlResolve.parse("hour(" + operand + ")", columns), "o"))).toSeq();
      var declines = VarkaExpressionCompiler.declines(
          entry, columns, VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), false));
      assertEquals(
          VarkaZoneCompiler.FIXED_DEFAULT_REASON, declines.get(0).reason(), operand);
    }
    for (String operand : List.of("coalesce(ts, " + old + ")", "greatest(ts, " + old + ")",
        "CASE WHEN ts IS NOT NULL THEN ts ELSE " + old + " END",
        // The literals of a condition are in no range.
        "IF(CASE WHEN ts < ts2 THEN ts ELSE " + old + " END < ts2, ts, ts2)")) {
      assertTrue(
          ofTimestamps(VarkaSqlResolve.parse("hour(" + operand + ")", columns)).isPresent(),
          operand);
    }
  }

  @Test
  @DisplayName("ts plus a literal under a day is a checked sum on the instant, with no zone node")
  void literalUnderDay() {
    var want = new IntArith(IntOp.ADD, Overflow.FAIL, INSTANT, new LiteralSlot(0, LaneType.LONG));
    for (long micros : new long[] {HOUR, -23 * HOUR}) {
      for (String zone : List.of("America/Los_Angeles", "UTC")) {
        var kernel = ofTimestamps(plus(dayTime(micros), zone)).orElseThrow();
        assertEquals(List.of(want), kernel.outputs(), zone);
        assertEquals(List.of(micros), kernel.longLiterals(), zone);
        assertEquals(List.of(), kernel.zones(), zone);
      }
    }
  }

  @Test
  @DisplayName("hour of ts plus an hour reads the local time of the sum, not the sum of one")
  void hourOfSum() {
    var zone = "America/Los_Angeles";
    var kernel = ofTimestamps(new Hour(plus(dayTime(HOUR), zone), Option.apply(zone)))
        .orElseThrow();
    var sum = new IntArith(IntOp.ADD, Overflow.FAIL, INSTANT, new LiteralSlot(0, LaneType.LONG));
    assertEquals(Set.of(new ToLocal(sum, 0)), localTimes(kernel));
    assertEquals(HOUR, kernel.longLiterals().get(0));
    assertEquals(List.of(zone), kernel.zones());
  }

  private static LiteralSlot slot(int index) {
    return new LiteralSlot(index, LaneType.LONG);
  }

  private static IntArith sum(VarkaVectorIR value, int slot) {
    return new IntArith(IntOp.ADD, Overflow.FAIL, value, slot(slot));
  }

  @Test
  @DisplayName("ts plus a literal of days moves the local time and comes back by the offset it "
      + "had, and the rest of the literal is added to the instant")
  void literalOfDays() {
    long day = 24 * HOUR;
    var local = new ToLocal(INSTANT, 0);
    var back = new ToInstantKept(sum(local, 0),
        new IntArith(IntOp.SUB, Overflow.WRAP, local, INSTANT), 0);
    for (long days : new long[] {day, -2 * day}) {
      var kernel = ofTimestamps(plus(dayTime(days), "America/Los_Angeles")).orElseThrow();
      assertEquals(List.of(back), kernel.outputs());
      assertEquals(List.of(days), kernel.longLiterals());
      assertEquals(List.of("America/Los_Angeles"), kernel.zones());
    }
    for (int sign : new int[] {1, -1}) {
      long rest = sign * 5 * HOUR / 2;
      var kernel = ofTimestamps(plus(dayTime(sign * day + rest), "PST")).orElseThrow();
      assertEquals(List.of(sum(back, 1)), kernel.outputs());
      assertEquals(List.of(sign * day, rest), kernel.longLiterals());
    }
  }

  @Test
  @DisplayName("ts plus a literal of days is one sum in every zone of one offset, where a day is "
      + "24 hours")
  void literalOfDaysInFixedZones() {
    for (long micros : new long[] {48 * HOUR, 49 * HOUR, -53 * HOUR / 2}) {
      for (String zone : List.of("UTC", "+02:00", "+05:30", "-18:00", "Etc/GMT+5")) {
        var kernel = ofTimestamps(plus(dayTime(micros), zone)).orElseThrow();
        assertEquals(List.of(sum(INSTANT, 0)), kernel.outputs(), zone);
        assertEquals(List.of(micros), kernel.longLiterals(), zone);
        assertEquals(List.of(), kernel.zones(), zone);
      }
    }
  }

  @Test
  @DisplayName("ts minus a literal the optimizer did not fold is ts plus the literal negated, "
      + "under the interval family's switch too, and the least interval declines by name")
  void negatedLiteral() {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2, DT)).toSeq();
    for (String zone : List.of("America/Los_Angeles", "UTC")) {
      for (long micros : new long[] {HOUR, 24 * HOUR, -53 * HOUR / 2, Long.MAX_VALUE}) {
        var minus = plus(new UnaryMinus(dayTime(micros), true), zone);
        var kernel = ofTimestamps(minus).orElseThrow();
        var folded = ofTimestamps(plus(dayTime(-micros), zone)).orElseThrow();
        assertEquals(folded.outputs(), kernel.outputs(), zone + ", " + micros);
        assertEquals(folded.longLiterals(), kernel.longLiterals(), zone + ", " + micros);
        assertEquals(folded.zones(), kernel.zones(), zone + ", " + micros);
        assertEquals(Set.of(VarkaFamily.INTERVAL, VarkaFamily.ZONE),
            Set.copyOf(kernel.families()), zone + ", " + micros);
      }
      record Case(Expression interval, Set<VarkaFamily> off, String reason) {}
      for (Case c : List.of(
          new Case(dayTime(Long.MIN_VALUE), Set.of(), VarkaZoneCompiler.LEAST_INTERVAL_REASON),
          new Case(dayTime(null), Set.of(), VarkaZoneCompiler.NULL_INTERVAL_REASON),
          new Case(DT, Set.of(VarkaFamily.INTERVAL), VarkaFamily.INTERVAL.offReason()),
          new Case(dayTime(HOUR), Set.of(VarkaFamily.INTERVAL),
              VarkaFamily.INTERVAL.offReason()))) {
        Seq<NamedExpression> entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(
            plus(new UnaryMinus(c.interval(), true), zone), "o"))).toSeq();
        var declines = VarkaExpressionCompiler.declines(
            entry, columns, VarkaMatrixRuns.BASE, new VarkaAdmission(c.off(), false));
        assertEquals(c.reason(), declines.get(0).reason(), c.toString());
      }
    }
  }

  @Test
  @DisplayName("a null interval, a null count and one past its unit's range decline by name, and "
      + "on a host of two long lanes a sum of days does where the offset changes")
  void declinedIntervals() {
    var zone = "America/Los_Angeles";
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2, DT, L)).toSeq();
    record Case(Expression sum, boolean twoLanes, String reason) {}
    for (Case c : List.of(
        new Case(plus(dayTime(null), zone), false, VarkaZoneCompiler.NULL_INTERVAL_REASON),
        new Case(added("DAY", count(null), zone), false,
            "timestampadd's quantity folds to null or raises"),
        new Case(added("WEEK", count(15_250_285L), zone), false,
            "timestampadd's literal quantity is past the range whose product by the unit is a "
                + "long"),
        new Case(added("NANOSECOND", L, zone), false,
            "timestampadd by NANOSECOND, not a unit of a microsecond timestamp"),
        new Case(added("DAY", L, "Nowhere/Land"), false,
            VarkaZoneCompiler.unresolvedReason("Nowhere/Land")),
        new Case(plus(DT, zone), true, VarkaZoneCompiler.twoLaneReason(TwoLaneForm.KEPT)),
        new Case(plus(DT, "+01:00"), true, null),
        new Case(added("DAY", L, zone), true, VarkaZoneCompiler.twoLaneReason(TwoLaneForm.KEPT)),
        new Case(added("HOUR", L, zone), true, null),
        new Case(plus(dayTime(24 * HOUR), zone), true,
            VarkaZoneCompiler.twoLaneReason(TwoLaneForm.KEPT)),
        new Case(plus(dayTime(23 * HOUR), zone), true, null),
        new Case(plus(dayTime(24 * HOUR), "UTC"), true, null),
        new Case(plus(dayTime(24 * HOUR), "+01:00"), true, null))) {
      Seq<NamedExpression> entry = CollectionConverters.asScala(
          List.of(VarkaSqlResolve.named(c.sum(), "o"))).toSeq();
      var declines = VarkaExpressionCompiler.declines(
          entry, columns, VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), c.twoLanes()));
      assertEquals(c.reason(), declines.isEmpty() ? null : declines.get(0).reason(), c.toString());
    }
  }

  private static final Attribute L = VarkaSqlResolve.column("l", DataTypes.LongType);
  private static final Attribute I = VarkaSqlResolve.column("i", DataTypes.IntegerType);
  private static final Attribute YM =
      VarkaSqlResolve.column("ym", DataTypes.createYearMonthIntervalType());

  private static Literal count(Long value) {
    return new Literal(value, DataTypes.LongType);
  }

  /** {@code timestampadd} of {@code ts} in {@code zone}. */
  private static TimestampAdd added(String unit, Expression quantity, String zone) {
    return new TimestampAdd(unit, quantity, TS, Option.apply(zone));
  }

  /** {@code instant} moved by {@code days} on the clock of zone 0. */
  private static ToInstantKept moved(VarkaVectorIR instant, VarkaVectorIR days) {
    var local = new ToLocal(instant, 0);
    return new ToInstantKept(new IntArith(IntOp.ADD, Overflow.FAIL, local, days),
        wrapping(IntOp.SUB, local, instant), 0);
  }

  @Test
  @DisplayName("ts plus a column moves the local time by its whole days, truncated toward zero, "
      + "and the instant by the rest, and ts minus one takes the column's checked negation")
  void columnOfDays() {
    var zone = "America/Los_Angeles";
    ColumnRef dt = new ColumnRef(1, LaneType.LONG);
    Map.<Expression, VarkaVectorIR>of(
        DT, dt, new UnaryMinus(DT, true), new IntNeg(Overflow.FAIL, dt)).forEach((e, by) -> {
          var kernel = ofTimestamps(plus(e, zone)).orElseThrow();
          var days = wrapping(IntOp.MUL, truncated(by, ODD_DAY), slot(3));
          assertEquals(List.of(new IntArith(IntOp.ADD, Overflow.FAIL, moved(INSTANT, days),
              wrapping(IntOp.SUB, by, days))), kernel.outputs(), e.sql());
          assertEquals(List.of(63L, 8191L, 13L, MICROS_PER_DAY),
              kernel.longLiterals(), e.sql());
          assertEquals(List.of(zone), kernel.zones(), e.sql());
          // 16 is the cap of a kernel at two long lanes, and of one of ints and longs.
          assertEquals(e.equals(DT) ? 9 : 10, height(kernel.outputs().getFirst()), e.sql());
        });
  }

  @Test
  @DisplayName("in a zone of one offset ts plus and minus a column are the checked sum and "
      + "difference of the TIMESTAMP_NTZ")
  void columnInFixedZones() {
    ColumnRef dt = new ColumnRef(1, LaneType.LONG);
    for (String zone : List.of("UTC", "+05:30", "Etc/GMT+5")) {
      var sum = ofTimestamps(plus(DT, zone)).orElseThrow();
      assertEquals(List.of(new IntArith(IntOp.ADD, Overflow.FAIL, INSTANT, dt)), sum.outputs());
      assertEquals(List.of(VarkaFamily.ZONE), sum.families(), zone);
      var minus = ofTimestamps(plus(new UnaryMinus(DT, true), zone)).orElseThrow();
      assertEquals(List.of(new IntArith(IntOp.SUB, Overflow.FAIL, INSTANT,
          new GuardedRange(dt, Long.MIN_VALUE + 1, Long.MAX_VALUE))), minus.outputs(), zone);
      assertEquals(List.of(), sum.zones(), zone);
      assertEquals(List.of(), minus.zones(), zone);
    }
  }

  /** The kernel of {@code entry} over {@code ts}, {@code l}, {@code i} and {@code ym}. */
  private static CompiledVarkaProjection ofCounts(Expression entry) {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, L, I, YM)).toSeq();
    Seq<NamedExpression> entries =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(entry, "o"))).toSeq();
    return VarkaExpressionCompiler.compile(entries, columns, VarkaMatrixRuns.BASE).orElseThrow();
  }

  @Test
  @DisplayName("timestampadd by days or weeks moves the local time by the guarded product, and by "
      + "a shorter unit, or in a zone of one offset, is the sum of the TIMESTAMP_NTZ")
  void countsOfUnits() {
    var zone = "America/Los_Angeles";
    // The quantity is compiled first, so the timestamp is input 1.
    ColumnRef quantity = new ColumnRef(0, LaneType.LONG);
    ColumnRef instant = new ColumnRef(1, LaneType.LONG);
    var units = Map.of("HOUR", HOUR, "DAY", MICROS_PER_DAY, "DAYOFYEAR", MICROS_PER_DAY,
        "WEEK", 7 * MICROS_PER_DAY);
    units.forEach((unit, length) -> {
      long bound = Long.MAX_VALUE / length;
      var amount = wrapping(IntOp.MUL, new GuardedRange(quantity, -bound, bound), slot(0));
      var sum = new IntArith(IntOp.ADD, Overflow.FAIL, instant, amount);
      for (String spelled : List.of(unit, unit.toLowerCase(Locale.ROOT))) {
        for (String id : List.of(zone, "UTC", "+01:00")) {
          boolean clock = id.equals(zone) && length >= MICROS_PER_DAY;
          var kernel = ofCounts(added(spelled, L, id));
          assertEquals(List.of(clock ? moved(instant, amount) : sum), kernel.outputs(), spelled);
          assertEquals(List.of(length), kernel.longLiterals(), spelled);
          assertEquals(clock ? List.of(zone) : List.of(), kernel.zones(), spelled);
          assertEquals(List.of(VarkaFamily.ZONE), kernel.families(), spelled);
        }
      }
    });
    var literal = ofCounts(added("WEEK", count(-3L), zone));
    assertEquals(List.of(moved(INSTANT, slot(0))), literal.outputs());
    assertEquals(List.of(-21 * MICROS_PER_DAY), literal.longLiterals());
    // An int count makes a kernel of ints and longs.
    var widened = new Cast(I, DataTypes.LongType, Option.empty(), EvalMode.ANSI());
    long bound = Long.MAX_VALUE / MICROS_PER_DAY;
    var ofInt = ofCounts(added("DAY", widened, zone)).outputs().getFirst();
    assertEquals(moved(instant, wrapping(IntOp.MUL, new GuardedRange(
        new WidenLane(new ColumnRef(0, LaneType.INT)), -bound, bound), slot(0))), ofInt);
    assertEquals(5, height(ofInt));
  }

  // ---------------------------------------------------------------------------------------------
  // An instant plus months

  private static Literal months(Integer value) {
    return new Literal(value, DataTypes.createYearMonthIntervalType());
  }

  private static TimestampAddYMInterval plusMonths(
      Expression ts, Expression interval, String zone) {
    return new TimestampAddYMInterval(ts, interval, Option.apply(zone), false);
  }

  /** {@code instant} moved by {@code months} in {@code zone}: UTC, +01:00 or one that changes. */
  private static VarkaVectorIR inMonths(
      VarkaVectorIR instant, VarkaVectorIR months, String zone) {
    boolean offset = zone.equals("+01:00");
    boolean changes = !offset && !zone.equals("UTC");
    VarkaVectorIR local = changes ? new ToLocal(instant, 0)
        : !offset ? instant : wrapping(IntOp.ADD, new GuardedRange(instant,
            Long.MIN_VALUE + EIGHTEEN_HOURS, Long.MAX_VALUE - EIGHTEEN_HOURS), slot(0));
    // A fixed offset is the first literal, and the day's are after it.
    int at = offset ? 1 : 0;
    var day = new GuardedRange(new NarrowLane(wholeDays(local, at)),
        VarkaRangeAnalysis.NTZ_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS);
    var moved = new AddMonths(day, months);
    if (!changes) {
      return wrapping(IntOp.ADD, instant, wrapping(IntOp.MUL,
          new WidenLane(wrapping(IntOp.SUB, moved, day)), slot(at + 3)));
    }
    var timeOfDay = wrapping(IntOp.SUB, local, wrapping(IntOp.MUL, wholeDays(local, 0), slot(3)));
    return new ToInstantKept(
        wrapping(IntOp.ADD, wrapping(IntOp.MUL, new WidenLane(moved), slot(3)), timeOfDay),
        wrapping(IntOp.SUB, local, instant), 0);
  }

  @Test
  @DisplayName("ts plus and minus months, and timestampadd by months, quarters and years, move "
      + "the local date and keep the time of day and the offset, or the days of the TIMESTAMP_NTZ "
      + "where the offset is one")
  void monthsMoveTheLocalDate() {
    var first = new ColumnRef(0, LaneType.INT);
    var second = new ColumnRef(1, LaneType.INT);
    var later = new ColumnRef(1, LaneType.LONG);
    var literal = new LiteralSlot(0, LaneType.INT);
    var widened = new Cast(I, DataTypes.LongType, Option.empty(), EvalMode.ANSI());
    record Case(Expression sum, VarkaVectorIR instant, VarkaVectorIR months, List<Integer> ints) {}
    for (String zone : List.of("America/Los_Angeles", "UTC", "+01:00")) {
      for (Case c : List.of(
          new Case(plusMonths(TS, YM, zone), INSTANT, second, List.of()),
          new Case(plusMonths(TS, new UnaryMinus(YM, true), zone), INSTANT,
              new IntNeg(Overflow.FAIL, second), List.of()),
          new Case(plusMonths(TS, months(-13), zone), INSTANT, literal, List.of(-13)),
          // What the optimizer has not folded.
          new Case(plusMonths(TS, new UnaryMinus(months(1), true), zone), INSTANT,
              new IntNeg(Overflow.WRAP, literal), List.of(1)),
          // The count is compiled first, so the timestamp is input 1.
          new Case(added("MONTH", widened, zone), later, first, List.of()),
          new Case(added("quarter", widened, zone), later,
              wrapping(IntOp.MUL, new GuardedRange(first, -8192, 8188), literal), List.of(3)),
          new Case(added("YEAR", L, zone), later, wrapping(IntOp.MUL,
              new NarrowLane(new GuardedRange(INSTANT, -2048, 2047)), literal), List.of(12)),
          new Case(added("YEAR", count(-2L), zone), INSTANT, literal, List.of(-24)))) {
        var kernel = ofCounts(c.sum());
        String at = zone + ": " + c.sum();
        assertEquals(List.of(inMonths(c.instant(), c.months(), zone)), kernel.outputs(), at);
        assertEquals(c.ints(), kernel.literals(), at);
        var days = new ArrayList<>(List.of(13L, 63L, 1 - ODD_DAY, MICROS_PER_DAY));
        if (zone.equals("+01:00")) {
          days.addFirst(HOUR);
        }
        assertEquals(days, kernel.longLiterals(), at);
        assertEquals(zone.startsWith("America") ? List.of(zone) : List.of(), kernel.zones(), at);
        assertEquals(c.months() instanceof IntNeg
            ? Set.of(VarkaFamily.INTERVAL, VarkaFamily.ZONE) : Set.of(VarkaFamily.ZONE),
            Set.copyOf(kernel.families()), at);
        // Under the cap of 16 of a kernel of ints and longs.
        assertEquals(zone.equals("UTC") ? 12 : zone.equals("+01:00") ? 14 : 13,
            height(kernel.outputs().getFirst()), at);
      }
    }
  }

  @Test
  @DisplayName("a null count, one past the month arithmetic, a zone of no rules, a family that is "
      + "off, a host of two long lanes and a tree past the chain cap decline months by name, and "
      + "from 256 bits up the deeper cap admits the tree")
  void declinedMonths() {
    var zone = "America/Los_Angeles";
    Attribute d = VarkaSqlResolve.column("d", DataTypes.DateType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, YM, I, L, d)).toSeq();
    String past = "month count outside the range the emitter's magic multiply covers";
    String deep = "exceeds the emitter's fused budget";
    Set<VarkaFamily> none = Set.of();
    record Case(Expression sum, Set<VarkaFamily> off, boolean twoLanes, String reason) {}
    var cases = new ArrayList<>(List.of(
        new Case(plusMonths(TS, months(24_565), zone), none, false, past),
        new Case(added("MONTH", count(-24_577L), zone), none, false, past),
        new Case(added("QUARTER", count(8_189L), "UTC"), none, false, past),
        new Case(added("YEAR", count(null), zone), none, false,
            "timestampadd's quantity folds to null or raises"),
        new Case(plusMonths(TS, YM, "Nowhere/Land"), none, false,
            VarkaZoneCompiler.unresolvedReason("Nowhere/Land")),
        new Case(plusMonths(TS, YM, zone), Set.of(VarkaFamily.ZONE), false,
            VarkaFamily.ZONE.offReason()),
        new Case(plusMonths(TS, new UnaryMinus(YM, true), zone), Set.of(VarkaFamily.INTERVAL),
            false, VarkaFamily.INTERVAL.offReason()),
        new Case(plusMonths(TS, YM, zone), none, true,
            VarkaZoneCompiler.twoLaneReason(TwoLaneForm.KEPT)),
        new Case(added("MONTH", L, zone), none, true,
            VarkaZoneCompiler.twoLaneReason(TwoLaneForm.KEPT)),
        new Case(plusMonths(TS, YM, "+01:00"), none, true, null)));
    // A DATE is cast to its midnight in the zone, which the sum is over.
    Map.of(zone, deep, "+01:00", deep, "UTC", "").forEach((id, reason) -> {
      var midnight = new Cast(d, DataTypes.TimestampType, Option.apply(id), EvalMode.ANSI());
      cases.add(new Case(plusMonths(midnight, YM, id), none, false,
          reason.isEmpty() ? null : reason));
      // An hour that is a fraction of a turn is within the cap but for the fixed offset's sums.
      boolean fits = VarkaMatrixRuns.BASE.clockTurns() && !id.equals("+01:00");
      cases.add(new Case(new Hour(plusMonths(TS, YM, id), Option.apply(id)), none, false,
          fits ? null : deep));
    });
    for (Case c : cases) {
      var admission = new VarkaAdmission(c.off(), c.twoLanes());
      assertEquals(c.reason(), declineAtWidth(128, c.sum(), columns, admission), c.toString());
      // The deeper cap of a wider vector admits the deep ones and changes no other reason.
      assertEquals(deep.equals(c.reason()) ? null : c.reason(),
          declineAtWidth(256, c.sum(), columns, admission), c.toString());
    }
  }

  /**
   * Why {@code e} declines under the default chain cap of a host whose long vector has {@code
   * bits}, or null where it fuses. The two size budgets that the option matrix varies are at their
   * defaults, so that the cap alone decides.
   */
  private static String declineAtWidth(int bits, Expression e, Seq<Attribute> columns,
      VarkaAdmission admission) {
    return declineAtWidth(bits, e, columns, ofDefaultSize(), admission);
  }

  private static String declineAtWidth(int bits, Expression e, Seq<Attribute> columns,
      VarkaEmitOptions options, VarkaAdmission admission) {
    Seq<NamedExpression> entry =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
    var declines = VarkaExpressionCompiler.declines(entry, columns, options
        .withMaxChainDepth(VarkaEmitOptions.DEFAULTS.maxChainDepth()).withChainCapLongBits(bits),
        admission);
    return declines.isEmpty() ? null : declines.get(0).reason();
  }

  /** The run's options with sharing and the method budget at their defaults. */
  private static VarkaEmitOptions ofDefaultSize() {
    return VarkaMatrixRuns.BASE.withCse(true)
        .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget());
  }

  // ---------------------------------------------------------------------------------------------
  // The difference of two timestamps

  private static final ColumnRef SECOND_INSTANT = new ColumnRef(1, LaneType.LONG);

  private static SubtractTimestamps minus(Expression end, Expression start, String zone) {
    return new SubtractTimestamps(end, start, false, Option.apply(zone), false);
  }

  private static IntArith difference(VarkaVectorIR end, VarkaVectorIR start) {
    return new IntArith(IntOp.SUB, Overflow.FAIL, end, start);
  }

  @Test
  @DisplayName("the difference of two timestamps is a checked one of their local times")
  void differenceOfLocalTimes() {
    var kernel = ofTimestamps(minus(TS, TS2, "America/Los_Angeles")).orElseThrow();
    assertEquals(List.of(difference(new ToLocal(INSTANT, 0), new ToLocal(SECOND_INSTANT, 0))),
        kernel.outputs());
    assertEquals(List.of(0, 1), kernel.inputOrdinals());
    assertEquals(List.of("America/Los_Angeles"), kernel.zones());
    assertEquals(List.of(), kernel.longLiterals());
    assertEquals(List.of(VarkaFamily.ZONE), kernel.families());
  }

  @Test
  @DisplayName("in a zone of one offset the difference is one checked subtraction of the instants")
  void differenceInFixedZones() {
    for (String zone : List.of("UTC", "+01:00", "Etc/GMT+5")) {
      var kernel = ofTimestamps(minus(TS, TS2, zone)).orElseThrow();
      assertEquals(List.of(difference(INSTANT, SECOND_INSTANT)), kernel.outputs(), zone);
      assertEquals(List.of(0, 1), kernel.inputOrdinals(), zone);
      assertEquals(List.of(), kernel.longLiterals(), zone);
      assertEquals(List.of(), kernel.zones(), zone);
    }
  }

  private static IntArith wrapping(IntOp op, VarkaVectorIR left, VarkaVectorIR right) {
    return new IntArith(op, Overflow.WRAP, left, right);
  }

  /**
   * {@code x} over {@code 2^13 * odd}, truncated toward zero: 63 is literal 0, {@code 2^13 - 1} is
   * 1 and 13 is 2.
   */
  private static VarkaVectorIR truncated(VarkaVectorIR x, long odd) {
    var raised = wrapping(IntOp.ADD, x,
        new BitOp(BitOpKind.AND, new BitOp(BitOpKind.SHR, x, slot(0)), slot(1)));
    return new ConstDivide(new BitOp(BitOpKind.SHR, raised, slot(2)), odd, (1L << 50) + 1);
  }

  @Test
  @DisplayName("timestampdiff by each unit up to a week truncates the difference of the local "
      + "times, by a unit under a day after the whole days are out")
  void wholeUnitsOfDifference() {
    var zone = "America/Los_Angeles";
    long day = 86_400_000_000L;
    // A day and a week of microseconds are 2^13 times these.
    long oddDay = 10_546_875L;
    long oddWeek = 73_828_125L;
    var micros = difference(new ToLocal(INSTANT, 0), new ToLocal(SECOND_INSTANT, 0));
    var days = truncated(micros, oddDay);
    var rest = wrapping(IntOp.SUB, micros, wrapping(IntOp.MUL, days, slot(3)));
    record Tree(VarkaVectorIR tree, List<Long> literals) {}
    var want = new LinkedHashMap<String, Tree>();
    want.put("MICROSECOND", new Tree(micros, List.of()));
    want.put("DAY", new Tree(days, List.of(63L, 8191L, 13L)));
    want.put("WEEK", new Tree(truncated(micros, oddWeek), List.of(63L, 8191L, 13L)));
    Map.of("MILLISECOND", 1_000L, "SECOND", 1_000_000L, "MINUTE", 60_000_000L,
        "HOUR", 3_600_000_000L).forEach((unit, length) -> want.put(unit, new Tree(
            wrapping(IntOp.ADD, wrapping(IntOp.MUL, days, slot(4)),
                new ConstDivide(rest, length, day)),
            List.of(63L, 8191L, 13L, day, day / length))));
    // The end is compiled first, so it is input 0 whichever column it is.
    want.forEach((unit, w) -> {
      for (String spelled : List.of(unit, unit.toLowerCase(Locale.ROOT))) {
        for (boolean exchanged : new boolean[] {false, true}) {
          var kernel = ofTimestamps(new TimestampDiff(spelled, exchanged ? TS : TS2,
              exchanged ? TS2 : TS, Option.apply(zone))).orElseThrow();
          assertEquals(List.of(w.tree()), kernel.outputs(), spelled);
          assertEquals(w.literals(), kernel.longLiterals(), spelled);
          assertEquals(exchanged ? List.of(1, 0) : List.of(0, 1), kernel.inputOrdinals(), spelled);
          assertEquals(List.of(zone), kernel.zones(), spelled);
        }
      }
    });
  }

  @Test
  @DisplayName("timestampdiff by a unit Spark does not know, and the legacy interval, decline by "
      + "name and leave no input, zone or literal")
  void declinedDifferences() {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2, DT)).toSeq();
    var zone = Option.apply("America/Los_Angeles");
    var want = new LinkedHashMap<Expression, String>();
    want.put(new TimestampDiff("NANOSECOND", TS2, TS, zone),
        "timestampdiff by NANOSECOND, not a unit of a microsecond timestamp");
    want.put(new SubtractTimestamps(TS, TS2, true, zone, false),
        "legacy CalendarInterval subtraction of two timestamps");
    want.forEach((e, reason) -> {
      var sink = new DeclineSink(columns, VarkaMatrixRuns.BASE);
      var inputs = new VarkaSlotTable();
      var literals = new VarkaSlotTable();
      var arm = VarkaZoneCompiler.arm(VarkaSqlResolve.bind(e, columns), inputs, literals, sink);
      assertEquals(Optional.empty(), arm.compile(), e.sql());
      assertEquals(reason, sink.take().orElseThrow().reason());
      assertEquals(0, inputs.size() + literals.size(), e.sql());
      assertEquals(List.of(), sink.longLiteralValues(), e.sql());
      assertEquals(List.of(), sink.zoneIds(), e.sql());
    });
  }

  /** {@code (12 * year + month) * 32} of {@code day}, over the int literals 384 and 32. */
  private static VarkaVectorIR monthNumber(VarkaVectorIR day) {
    return wrapping(IntOp.ADD,
        wrapping(IntOp.MUL, new Year(day), new LiteralSlot(0, LaneType.INT)),
        wrapping(IntOp.MUL, new Month(day), new LiteralSlot(1, LaneType.INT)));
  }

  private static VarkaVectorIR calendarDay(VarkaVectorIR day) {
    return new GuardedRange(day, VarkaRangeAnalysis.NTZ_MIN_DAYS, VarkaChrono.NARROW_MAX_DAYS);
  }

  @Test
  @DisplayName("timestampdiff by months, quarters and years is the difference of two packed dates, "
      + "the start's and the one its whole days end on, over 32 days a month, and is as deep as "
      + "the chain cap where the offset is not UTC's")
  void monthsOfDifference() {
    for (String zone : List.of("America/Los_Angeles", "UTC", "+01:00")) {
      boolean changes = zone.startsWith("America");
      int at = zone.equals("+01:00") ? 1 : 0;
      var micros = changes
          ? difference(new ToLocal(INSTANT, 0), new ToLocal(SECOND_INSTANT, 0))
          : difference(INSTANT, SECOND_INSTANT);
      VarkaVectorIR start = changes ? new ToLocal(SECOND_INSTANT, 0)
          : at == 0 ? SECOND_INSTANT : wrapping(IntOp.ADD, new GuardedRange(SECOND_INSTANT,
              Long.MIN_VALUE + EIGHTEEN_HOURS, Long.MAX_VALUE - EIGHTEEN_HOURS), slot(0));
      var date = new NarrowLane(wholeDays(start, at));
      // 63 is literal 1 of the date's, 13 is its first, and 2^13 - 1 follows them.
      var raised = wrapping(IntOp.ADD, micros, new BitOp(BitOpKind.AND,
          new BitOp(BitOpKind.SHR, micros, slot(at + 1)), slot(at + 3)));
      var days = new NarrowLane(new ConstDivide(
          new BitOp(BitOpKind.SHR, raised, slot(at)), ODD_DAY, (1L << 50) + 1));
      var from = calendarDay(date);
      var to = calendarDay(wrapping(IntOp.ADD, date, days));
      var rest = wrapping(IntOp.SUB,
          wrapping(IntOp.SUB, new DayOfMonth(to), new DayOfMonth(from)), monthNumber(from));
      var packed = wrapping(IntOp.ADD, monthNumber(to), rest);
      Map.of("MONTH", 32, "quarter", 96, "YEAR", 384).forEach((unit, divisor) -> {
        // The end is compiled first, so it is input 0.
        var kernel = ofTimestamps(
            new TimestampDiff(unit, TS2, TS, Option.apply(zone))).orElseThrow();
        String context = unit + ", " + zone;
        assertEquals(
            List.of(new WidenLane(new ConstDivide(packed, divisor))), kernel.outputs(), context);
        var literals = new ArrayList<>(List.of(13L, 63L, 1 - ODD_DAY, 8191L));
        if (at == 1) {
          literals.addFirst(HOUR);
        }
        assertEquals(literals, kernel.longLiterals(), context);
        assertEquals(List.of(384, 32), kernel.literals(), context);
        assertEquals(changes ? List.of(zone) : List.of(), kernel.zones(), context);
        assertEquals(List.of(VarkaFamily.ZONE), kernel.families(), context);
        assertEquals(zone.equals("UTC") ? 15 : 16, height(kernel.outputs().getFirst()), context);
      });
    }
  }

  @Test
  @DisplayName("timestampdiff by months over a date, over the cast of a TIMESTAMP_NTZ or in a sum "
      + "is past the chain cap of two long lanes where the offset changes, and within that of four")
  void monthsOfDifferencePastTheCap() {
    Attribute d = VarkaSqlResolve.column("d", DataTypes.DateType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2, d, NTZ, L)).toSeq();
    record Case(Expression e, boolean twoLanes, boolean fuses) {}
    var cases = new ArrayList<Case>();
    for (String zone : List.of("America/Los_Angeles", "UTC")) {
      var id = Option.apply(zone);
      boolean utc = zone.equals("UTC");
      var months = new TimestampDiff("MONTH", TS2, TS, id);
      cases.add(new Case(months, true, true));
      var ansi = NumericEvalContext$.MODULE$.apply(EvalMode.ANSI(), false);
      cases.add(new Case(new Add(months, L, ansi), false, utc));
      cases.add(new Case(new TimestampDiff("MONTH", TS2,
          new Cast(NTZ, DataTypes.TimestampType, id, EvalMode.ANSI()), id), false, utc));
      cases.add(new Case(new TimestampDiff("MONTH", TS2,
          new Cast(d, DataTypes.TimestampType, id, EvalMode.ANSI()), id), false, false));
    }
    for (Case c : cases) {
      var admission = new VarkaAdmission(Set.of(), c.twoLanes());
      assertEquals(c.fuses() ? null : "exceeds the emitter's fused budget",
          declineAtWidth(128, c.e(), columns, admission), c.toString());
      assertNull(declineAtWidth(256, c.e(), columns, admission), c.toString());
    }
  }

  @Test
  @DisplayName("each form that is near the chain cap or past it has the depth the plan writes "
      + "down, and fuses exactly where it is no deeper than 16 at two long lanes and 32 at more")
  void depthsAboutTheCap() {
    var zone = "America/Los_Angeles";
    var id = Option.apply(zone);
    Attribute d = VarkaSqlResolve.column("d", DataTypes.DateType);
    Seq<Attribute> columns =
        CollectionConverters.asScala(List.of(TS, DT, YM, d, TS2, L)).toSeq();
    var midnight = new Cast(d, DataTypes.TimestampType, id, EvalMode.ANSI());
    var ansi = NumericEvalContext$.MODULE$.apply(EvalMode.ANSI(), false);
    var plus = plus(DT, zone);
    var months = plusMonths(TS, YM, zone);
    var depths = new LinkedHashMap<Expression, Integer>();
    depths.put(plus, 9);
    depths.put(dateOf(plus, id), 16);
    depths.put(dateOf(plus(new UnaryMinus(DT, true), zone), id), 17);
    depths.put(new org.apache.spark.sql.catalyst.expressions.Year(dateOf(plus, id)), 18);
    depths.put(new Hour(plus, id), 12);
    depths.put(new Minute(plus, id), 12);
    depths.put(new TimestampDiff("DAY", midnight, TS, id), 11);
    depths.put(new TimestampDiff("HOUR", midnight, TS, id), 15);
    depths.put(new TimestampDiff("SECOND", TS, midnight, id), 15);
    depths.put(plusMonths(midnight, YM, zone), 17);
    depths.put(dateOf(months, id), 20);
    depths.put(new org.apache.spark.sql.catalyst.expressions.Year(dateOf(months, id)), 22);
    depths.put(new Hour(months, id), 16);
    depths.put(new Minute(months, id), 16);
    depths.put(new Add(new TimestampDiff("MONTH", TS2, TS, id), L, ansi), 17);
    depths.put(new TimestampDiff("MONTH", TS, midnight, id), 20);
    depths.put(new TruncTimestamp(unit("HOUR"), midnight, id), 17);
    depths.put(new TruncTimestamp(unit("MONTH"), midnight, id), 18);
    depths.put(new TruncTimestamp(unit("WEEK"), midnight, id), 19);
    depths.put(dateOf(cut(unit("DAY"), zone), id), 17);
    depths.put(dateOf(cut(unit("MONTH"), zone), id), 21);
    // By divisions, below, this one is past the deeper cap too.
    depths.put(new Minute(plusMonths(plus, YM, zone), id), 25);
    checkDepths(depths, columns, true);
    // The same fields by divisions.
    checkDepths(Map.of(new Hour(plus, id), 19, new Minute(plus, id), 22, new Hour(months, id), 23,
        new Minute(months, id), 26, new Minute(plusMonths(plus, YM, zone), id), 35), columns,
        false);
  }

  /** Holds each expression to its depth, and to fusing where the cap of a width admits that. */
  private static void checkDepths(Map<Expression, Integer> depths, Seq<Attribute> columns,
      boolean clockTurns) {
    var options = ofDefaultSize().withClockTurns(clockTurns);
    depths.forEach((e, depth) -> {
      Seq<NamedExpression> entry =
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
      var deep = VarkaExpressionCompiler.compile(
          entry, columns, options.withMaxChainDepth(64)).orElseThrow();
      assertEquals(depth, height(deep.outputs().getFirst()), e.toString());
      Map.of(128, 16, 256, 32, 512, 32).forEach((bits, cap) ->
          assertEquals(depth <= cap ? null : "exceeds the emitter's fused budget",
              declineAtWidth(bits, e, columns, options, new VarkaAdmission(Set.of(), false)),
              e + " at " + bits + " bits"));
    });
  }

  private static Cast dateOf(Expression ts, Option<String> zone) {
    return new Cast(ts, DataTypes.DateType, zone, EvalMode.ANSI());
  }

  // ---------------------------------------------------------------------------------------------
  // from_utc_timestamp and to_utc_timestamp, in the zone they are given

  /** The two functions over {@code operand}: the way to a local time and the way back. */
  private static List<Expression> zoneFunctions(Expression operand, Expression zone) {
    return List.of(new FromUTCTimestamp(operand, zone), new ToUTCTimestamp(operand, zone));
  }

  private static Literal zoneId(String id) {
    return Literal.create(id, DataTypes.StringType);
  }

  @Test
  @DisplayName("from_utc_timestamp is one local time and to_utc_timestamp one instant of the "
      + "earlier offset, in the literal zone and under the family's switch")
  void zoneFunctionsAreOneNode() {
    List<VarkaVectorIR> want =
        List.of(new ToLocal(INSTANT, 0), new ToInstant(INSTANT, 0, Resolve.EARLIER));
    // The second is a short id of the first; Kathmandu's changes are all past ones.
    Map.of("America/Los_Angeles", "America/Los_Angeles", "PST", "America/Los_Angeles",
        "Asia/Kathmandu", "Asia/Kathmandu").forEach((id, zone) -> {
          for (int i = 0; i < 2; i++) {
            Expression call = zoneFunctions(TS, zoneId(id)).get(i);
            var kernel = ofTimestamps(call).orElseThrow();
            assertEquals(List.of(want.get(i)), kernel.outputs(), call.toString());
            assertEquals(List.of(zone), kernel.zones(), call.toString());
            assertEquals(List.of(), kernel.longLiterals(), call.toString());
            assertEquals(List.of(VarkaFamily.ZONE), kernel.families(), call.toString());
            assertEquals(Optional.empty(), ofColumn(TS, call, Set.of(VarkaFamily.ZONE)));
          }
        });
  }

  @Test
  @DisplayName("under UTC the two functions are the column, and under a fixed offset a guarded sum "
      + "with it and with its negation")
  void zoneFunctionsInFixedZones() {
    for (String zone : List.of("UTC", "Z", "Etc/UTC", "+00:00")) {
      for (Expression call : zoneFunctions(TS, zoneId(zone))) {
        var kernel = ofTimestamps(call).orElseThrow();
        assertEquals(List.of(INSTANT), kernel.outputs(), call.toString());
        assertEquals(List.of(), kernel.zones(), call.toString());
      }
    }
    var sum = new IntArith(IntOp.ADD, Overflow.WRAP,
        new GuardedRange(INSTANT, Long.MIN_VALUE + EIGHTEEN_HOURS,
            Long.MAX_VALUE - EIGHTEEN_HOURS), slot(0));
    Map.of("+01:00", 3_600L, "+1:00", 3_600L, "-08:00", -28_800L, "+05:45", 20_700L,
        "Etc/GMT+5", -18_000L).forEach((zone, seconds) -> {
          List<Expression> calls = zoneFunctions(TS, zoneId(zone));
          for (int i = 0; i < 2; i++) {
            var kernel = ofTimestamps(calls.get(i)).orElseThrow();
            assertEquals(List.of(sum), kernel.outputs(), zone);
            assertEquals(List.of((i == 0 ? seconds : -seconds) * 1_000_000L),
                kernel.longLiterals(), zone);
            assertEquals(List.of(), kernel.zones(), zone);
          }
        });
  }

  @Test
  @DisplayName("a field over from_utc_timestamp reads the session's zone from the local time in "
      + "the literal one")
  void fieldOverZoneFunction() {
    var call = new FromUTCTimestamp(TS, zoneId("America/Los_Angeles"));
    var kernel = ofTimestamps(new Hour(call, Option.apply("Asia/Kathmandu"))).orElseThrow();
    var inner = new ToLocal(INSTANT, 0);
    assertEquals(Set.of(inner, new ToLocal(inner, 1)), localTimes(kernel));
    assertEquals(List.of("America/Los_Angeles", "Asia/Kathmandu"), kernel.zones());
  }

  @Test
  @DisplayName("a zone column, a null zone and an id of no zone decline by name, and nothing does "
      + "for having two long lanes")
  void zoneFunctionsDeclineByName() {
    Attribute z = VarkaSqlResolve.column("z", DataTypes.StringType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, z)).toSeq();
    record Case(Expression zone, String reason) {}
    for (Case c : List.of(new Case(z, VarkaZoneCompiler.ZONE_COLUMN_REASON),
        new Case(zoneId(null), VarkaZoneCompiler.NULL_ZONE_REASON),
        new Case(zoneId("Nowhere/Land"), VarkaZoneCompiler.unresolvedReason("Nowhere/Land")),
        new Case(zoneId(""), VarkaZoneCompiler.unresolvedReason("")),
        new Case(zoneId("America/Los_Angeles"), null))) {
      for (Expression call : zoneFunctions(TS, c.zone())) {
        Seq<NamedExpression> entry =
            CollectionConverters.asScala(List.of(VarkaSqlResolve.named(call, "o"))).toSeq();
        var declines = VarkaExpressionCompiler.declines(
            entry, columns, VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), true));
        assertEquals(
            c.reason(), declines.isEmpty() ? null : declines.get(0).reason(), call.toString());
      }
    }
  }

  @Test
  @DisplayName("the two functions over a nanosecond timestamp are not the family's")
  void zoneFunctionsOfNanos() {
    for (var type : List.of(new TimestampLTZNanosType(9), new TimestampNTZNanosType(9))) {
      for (Expression call : zoneFunctions(VarkaSqlResolve.column("n", type), zoneId("UTC"))) {
        assertNull(VarkaZoneCompiler.arm(call, new VarkaSlotTable(), new VarkaSlotTable(), sink()),
            call.toString());
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // date_trunc

  private static final long MICROS_PER_DAY = 24 * HOUR;
  /** A day of microseconds is 2^13 times this. */
  private static final long ODD_DAY = 10_546_875L;

  private static TruncTimestamp cut(Expression unit, String zone) {
    return new TruncTimestamp(unit, TS, Option.apply(zone));
  }

  private static Literal unit(String name) {
    return Literal.create(name, DataTypes.StringType);
  }

  /** The whole days of {@code x}: 13 is literal {@code at}, then 63 and one less the odd part. */
  private static VarkaVectorIR wholeDays(VarkaVectorIR x, int at) {
    var shifted = new BitOp(BitOpKind.SHR, x, slot(at));
    return new ConstDivide(wrapping(IntOp.ADD, shifted, new BitOp(BitOpKind.AND,
        new BitOp(BitOpKind.SHR, shifted, slot(at + 1)), slot(at + 2))), ODD_DAY,
        (1L << 50) + ODD_DAY);
  }

  /** {@code x} cut to a day or, by a literal that follows, to {@code length} microseconds. */
  private static VarkaVectorIR cutTo(long length, VarkaVectorIR x) {
    var rest = wrapping(IntOp.SUB, x, wrapping(IntOp.MUL, wholeDays(x, 0), slot(3)));
    if (length < MICROS_PER_DAY) {
      rest = wrapping(IntOp.SUB, rest,
          wrapping(IntOp.MUL, new ConstDivide(rest, length, MICROS_PER_DAY), slot(4)));
    }
    return new IntArith(IntOp.SUB, Overflow.FAIL, x, rest);
  }

  @Test
  @DisplayName("date_trunc to a second or finer cuts the instant in every zone, and to a minute, "
      + "an hour or a day the local time, which comes back by the offset it had")
  void cutsToADay() {
    var zone = "America/Los_Angeles";
    var dayLiterals = List.of(13L, 63L, 1 - ODD_DAY, MICROS_PER_DAY);
    for (String id : List.of("UTC", "+01:00", zone)) {
      var whole = ofTimestamps(cut(unit("MICROSECOND"), id)).orElseThrow();
      assertEquals(List.of(INSTANT), whole.outputs(), id);
      Map.of("MILLISECOND", 1_000L, "second", 1_000_000L).forEach((name, length) -> {
        var kernel = ofTimestamps(cut(unit(name), id)).orElseThrow();
        assertEquals(List.of(cutTo(length, INSTANT)), kernel.outputs(), name);
        assertEquals(List.of(), kernel.zones(), name);
        assertEquals(length, kernel.longLiterals().getLast(), name);
      });
    }
    var local = new ToLocal(INSTANT, 0);
    var kept = wrapping(IntOp.SUB, local, INSTANT);
    Map.of("MINUTE", 60_000_000L, "HOUR", HOUR, "DAY", MICROS_PER_DAY, "dd", MICROS_PER_DAY)
        .forEach((name, length) -> {
          var kernel = ofTimestamps(cut(unit(name), zone)).orElseThrow();
          assertEquals(List.of(new ToInstantKept(cutTo(length, local), kept, 0)),
              kernel.outputs(), name);
          var literals = new ArrayList<>(dayLiterals);
          if (length < MICROS_PER_DAY) {
            literals.add(length);
          }
          assertEquals(literals, kernel.longLiterals(), name);
          assertEquals(List.of(zone), kernel.zones(), name);
          assertEquals(List.of(VarkaFamily.ZONE), kernel.families(), name);
          assertEquals(List.of(cutTo(length, INSTANT)),
              ofTimestamps(cut(unit(name), "UTC")).orElseThrow().outputs(), name);
        });
    assertEquals(Optional.empty(),
        ofColumn(TS, cut(unit("DAY"), zone), Set.of(VarkaFamily.ZONE)));
  }

  @Test
  @DisplayName("date_trunc above a day is the first day trunc gives a DATE, whose midnight goes "
      + "through the gap's end and comes back by the offset the row had; one offset needs neither")
  void cutsAboveADay() {
    var zone = "America/Los_Angeles";
    var local = new ToLocal(INSTANT, 0);
    var kept = wrapping(IntOp.SUB, local, INSTANT);
    var guarded = Map.of("MONTH", TruncLevel.MONTH, "mm", TruncLevel.MONTH,
        "QUARTER", TruncLevel.QUARTER, "YEAR", TruncLevel.YEAR, "yy", TruncLevel.YEAR);
    var names = new ArrayList<>(guarded.keySet());
    names.add("WEEK");
    for (String name : names) {
      for (boolean utc : new boolean[] {true, false}) {
        var day = new NarrowLane(wholeDays(utc ? INSTANT : local, 0));
        // The week's Monday is the one after the day a week before; a weekday counts from Sunday.
        VarkaVectorIR first = name.equals("WEEK")
            ? new GuardedRange(new WidenLane(new NextDay(
                new SubDays(day, new LiteralSlot(0, LaneType.INT)),
                new LiteralSlot(1, LaneType.INT))), -106_751_991, 106_751_991)
            : new WidenLane(new TruncDate(
                new GuardedRange(day, VarkaRangeAnalysis.NTZ_MIN_DAYS,
                    VarkaChrono.NARROW_MAX_DAYS), guarded.get(name)));
        var midnight = wrapping(IntOp.MUL, first, slot(3));
        VarkaVectorIR want = utc ? midnight : new ToInstantKept(
            new ToLocal(new ToInstant(midnight, 0, Resolve.GAP_END), 0), kept, 0);
        var kernel = ofTimestamps(cut(unit(name), utc ? "UTC" : zone)).orElseThrow();
        assertEquals(List.of(want), kernel.outputs(), name);
        assertEquals(List.of(13L, 63L, 1 - ODD_DAY, MICROS_PER_DAY), kernel.longLiterals(), name);
        assertEquals(utc ? List.of() : List.of(zone), kernel.zones(), name);
      }
      var fixed = ofTimestamps(cut(unit(name), "+01:00")).orElseThrow();
      assertEquals(List.of(), fixed.zones(), name);
    }
  }

  /** The longest path of {@code tree} to a leaf, which the chain cap bounds. */
  private static int height(VarkaVectorIR tree) {
    int most = -1;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(tree)) {
      most = Math.max(most, height(child));
    }
    return most + 1;
  }

  @Test
  @DisplayName("every unit of a TIMESTAMP column is within the chain cap of a kernel of two lanes "
      + "at every width, and the date of a month's first instant from 256 bits up")
  void cutsFitTheChainCap() {
    var heights = new LinkedHashMap<String, List<Integer>>();
    for (String name : List.of("SECOND", "MINUTE", "HOUR", "DAY", "WEEK", "MONTH", "QUARTER",
        "YEAR")) {
      var of = new ArrayList<Integer>();
      for (String zone : List.of("UTC", "+01:00", "America/Los_Angeles")) {
        of.add(height(ofTimestamps(cut(unit(name), zone)).orElseThrow().outputs().getFirst()));
      }
      heights.put(name, of);
      assertTrue(of.stream().allMatch(h -> h <= 16), heights.toString());
    }
    // Under UTC, one offset and a zone whose offset changes.
    assertEquals(Map.of("SECOND", List.of(11, 11, 11), "MINUTE", List.of(11, 15, 13),
        "HOUR", List.of(11, 15, 13), "DAY", List.of(8, 12, 10), "WEEK", List.of(11, 15, 15),
        "MONTH", List.of(10, 14, 14), "QUARTER", List.of(10, 14, 14),
        "YEAR", List.of(10, 14, 14)), heights);
    var date = new Cast(cut(unit("MONTH"), "America/Los_Angeles"), DataTypes.DateType,
        Option.apply("America/Los_Angeles"), EvalMode.ANSI());
    var admission = new VarkaAdmission(Set.of(), false);
    assertEquals("exceeds the emitter's fused budget",
        declineAtWidth(128, date, COLUMNS, admission));
    assertNull(declineAtWidth(256, date, COLUMNS, admission));
  }

  /** The run's options at the default size, under the zone form that reads local times too. */
  private static VarkaEmitOptions ladder() {
    return ofDefaultSize().withZoneForm(VarkaEmitOptions.ZoneForm.LADDER);
  }

  private static Expression monthsBetween(boolean roundOff, String zone) {
    return new MonthsBetween(TS, TS2, Literal.create(roundOff, DataTypes.BooleanType),
        Option.apply(zone));
  }

  @Test
  @DisplayName("months_between fuses in every form where a long vector has 256 bits, and at 128 "
      + "and 512, which no run has timed, only with no rounding and under UTC")
  void monthsBetweenAndTheChainCap() {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2)).toSeq();
    var admission = new VarkaAdmission(Set.of(), false);
    var heights = new LinkedHashMap<String, List<Integer>>();
    for (String zone : List.of("UTC", "+01:00", "America/Los_Angeles")) {
      var of = new ArrayList<Integer>();
      for (boolean roundOff : new boolean[] {false, true}) {
        Expression e = monthsBetween(roundOff, zone);
        Seq<NamedExpression> entry =
            CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
        var fused = VarkaExpressionCompiler.compilePartial(entry, columns,
            ladder().withMaxChainDepth(32), admission).orElseThrow().fused();
        assertEquals(List.of(VarkaFamily.ZONE), fused.families(), e.toString());
        int height = height(fused.outputs().getFirst());
        of.add(height);
        for (int bits : new int[] {128, 256, 512}) {
          var declines = VarkaExpressionCompiler.declines(entry, columns, ladder()
              .withMaxChainDepth(VarkaEmitOptions.DEFAULTS.maxChainDepth())
              .withChainCapLongBits(bits), admission);
          assertEquals(height <= (bits == 256 ? 32 : 16) ? null
                  : "exceeds the emitter's fused budget",
              declines.isEmpty() ? null : declines.get(0).reason(), e + " at " + bits);
        }
      }
      heights.put(zone, of);
    }
    assertEquals(Map.of("UTC", List.of(15, 21), "+01:00", List.of(17, 23),
        "America/Los_Angeles", List.of(19, 25)), heights);
  }

  @Test
  @DisplayName("months_between declines by name for a roundOff that is a column or null and for an "
      + "unknown zone, and on a host of two long lanes where the answer is rounded, the offset "
      + "changes or conversions fall back")
  void monthsBetweenDeclinesByName() {
    Attribute b = VarkaSqlResolve.column("b", DataTypes.BooleanType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, TS2, b)).toSeq();
    var los = "America/Los_Angeles";
    record Case(Expression e, boolean twoLanes, int level, String reason) {}
    int fast = VarkaEmitOptions.AVX512_LEVEL;
    for (Case c : List.of(
        new Case(new MonthsBetween(TS, TS2, b, Option.apply(los)), false, fast,
            VarkaZoneCompiler.ROUND_OFF_REASON),
        new Case(new MonthsBetween(TS, TS2, Literal.create(null, DataTypes.BooleanType),
            Option.apply(los)), false, fast, VarkaZoneCompiler.ROUND_OFF_REASON),
        new Case(monthsBetween(true, "Nowhere/Land"), false, fast,
            VarkaZoneCompiler.unresolvedReason("Nowhere/Land")),
        new Case(monthsBetween(false, los), true, fast,
            VarkaZoneCompiler.twoLaneReason(TwoLaneForm.GAP_END)),
        new Case(monthsBetween(false, "UTC"), true, fast, null),
        new Case(monthsBetween(false, "UTC"), true, 2, VarkaZoneCompiler.TWO_LANE_MONTHS_REASON),
        new Case(monthsBetween(true, "UTC"), true, fast, VarkaZoneCompiler.TWO_LANE_MONTHS_REASON),
        new Case(monthsBetween(true, los), false, 2, null))) {
      Seq<NamedExpression> entry =
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(c.e(), "o"))).toSeq();
      var declines = VarkaExpressionCompiler.declines(entry, columns,
          ladder().withMaxChainDepth(32).withUseAVX(c.level()),
          new VarkaAdmission(Set.of(), c.twoLanes()));
      assertEquals(c.reason(), declines.isEmpty() ? null : declines.get(0).reason(), c.toString());
    }
  }

  @Test
  @DisplayName("a unit that is a column, null or no unit declines by name and leaves nothing "
      + "behind, and so does a unit past a second on a host of two long lanes where the offset "
      + "changes, a day in any zone, and one under a day where its conversions fall back too")
  void cutsDeclineByName() {
    var zone = "America/Los_Angeles";
    Attribute u = VarkaSqlResolve.column("u", DataTypes.StringType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, u)).toSeq();
    // With AVX512DQ and without it.
    var fast = VarkaMatrixRuns.BASE.withUseAVX(VarkaEmitOptions.AVX512_LEVEL);
    var slow = VarkaMatrixRuns.BASE.withUseAVX(2);
    record Case(Expression cut, boolean twoLanes, String reason) {}
    var cases = new ArrayList<>(List.of(
        new Case(cut(u, zone), false, VarkaZoneCompiler.UNIT_COLUMN_REASON),
        new Case(cut(unit(null), zone), false, VarkaZoneCompiler.NO_UNIT_REASON),
        new Case(cut(unit("DECADE"), zone), false, VarkaZoneCompiler.NO_UNIT_REASON),
        new Case(cut(unit("DAY"), "Nowhere/Land"), false,
            VarkaZoneCompiler.unresolvedReason("Nowhere/Land")),
        new Case(cut(unit("SECOND"), zone), true, null)));
    for (String name : List.of("MINUTE", "DAY", "WEEK", "MONTH")) {
      // A week or a month is cut to a local date, whose midnight is resolved first.
      boolean date = name.equals("WEEK") || name.equals("MONTH");
      cases.add(new Case(cut(unit(name), zone), true,
          VarkaZoneCompiler.twoLaneReason(date ? TwoLaneForm.GAP_END : TwoLaneForm.KEPT)));
      cases.add(new Case(cut(unit(name), "+01:00"), true,
          name.equals("DAY") ? VarkaZoneCompiler.TWO_LANE_DAY_CUT_REASON : null));
    }
    for (Case c : cases) {
      Seq<NamedExpression> entry =
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(c.cut(), "o"))).toSeq();
      var declines = VarkaExpressionCompiler.declines(
          entry, columns, fast, new VarkaAdmission(Set.of(), c.twoLanes()));
      assertEquals(c.reason(), declines.isEmpty() ? null : declines.get(0).reason(), c.toString());
    }
    Map.of("MICROSECOND", false, "MILLISECOND", true, "SECOND", true, "MINUTE", true, "HOUR", true,
        "DAY", false, "WEEK", false, "YEAR", false).forEach((name, refused) -> {
          Seq<NamedExpression> entry = CollectionConverters.asScala(
              List.of(VarkaSqlResolve.named(cut(unit(name), "UTC"), "o"))).toSeq();
          for (boolean twoLanes : new boolean[] {true, false}) {
            var declines = VarkaExpressionCompiler.declines(
                entry, columns, slow, new VarkaAdmission(Set.of(), twoLanes));
            String day = name.equals("DAY") ? VarkaZoneCompiler.TWO_LANE_DAY_CUT_REASON : null;
            assertEquals(!twoLanes ? null : refused ? VarkaZoneCompiler.TWO_LANE_CUT_REASON : day,
                declines.isEmpty() ? null : declines.get(0).reason(), name);
          }
        });
    // A nanosecond timestamp is no operand of the arm.
    var nanos = new TruncTimestamp(unit("DAY"),
        VarkaSqlResolve.column("n", new TimestampLTZNanosType(9)), Option.apply(zone));
    assertNull(VarkaZoneCompiler.arm(nanos, new VarkaSlotTable(), new VarkaSlotTable(), sink()));
  }

  // ---------------------------------------------------------------------------------------------
  // From a local time to an instant

  private static final Attribute NTZ = VarkaSqlResolve.column("ntz", DataTypes.TimestampNTZType);

  private static Optional<VarkaVectorIR> toInstant(
      String zone, VarkaVectorIR local, Resolve rule, DeclineSink sink) {
    Option<String> id = Option.apply(zone);
    return VarkaZoneCompiler.toInstant(new Hour(TS, id), id, local, rule, sink);
  }

  @Test
  @DisplayName("the way back is the operand under UTC, a sum with the offset negated under a fixed "
      + "one, and a node with its rule where the offset changes")
  void theWayBack() {
    for (Resolve rule : Resolve.values()) {
      for (String zone : List.of("UTC", "Z", "Etc/UTC", "GMT", "+00:00")) {
        var sink = sink();
        assertSame(INSTANT, toInstant(zone, INSTANT, rule, sink).orElseThrow(), zone);
        assertEquals(List.of(), sink.longLiteralValues(), zone);
        assertEquals(List.of(), sink.zoneIds(), zone);
      }
      Map.of("+01:00", -3_600L, "-08:00", 28_800L, "+05:45", -20_700L, "+18:00", -64_800L,
          "-18:00", 64_800L, "Etc/GMT+5", 18_000L).forEach((zone, seconds) -> {
            var sink = sink();
            // The tree of the way there, over another literal.
            assertEquals(
                toLocal(zone, INSTANT, sink()), toInstant(zone, INSTANT, rule, sink), zone);
            assertEquals(List.of(seconds * 1_000_000L), sink.longLiteralValues(), zone);
            assertEquals(List.of(), sink.zoneIds(), zone);
          });
      var sink = sink();
      assertEquals(new ToInstant(INSTANT, 0, rule),
          toInstant("PST", INSTANT, rule, sink).orElseThrow());
      assertEquals(new ToInstant(INSTANT, 1, rule),
          toInstant("Asia/Kathmandu", INSTANT, rule, sink).orElseThrow());
      // One list for both directions.
      assertEquals(new ToLocal(INSTANT, 0),
          toLocal("America/Los_Angeles", INSTANT, sink).orElseThrow());
      assertEquals(List.of("America/Los_Angeles", "Asia/Kathmandu"), sink.zoneIds());
    }
  }

  /** What {@code tree} is, or the reason it was declined for. */
  private static String builtOr(Optional<VarkaVectorIR> tree, DeclineSink sink) {
    return tree.isPresent() ? "built" : sink.take().orElseThrow().reason();
  }

  @Test
  @DisplayName("the way back declines what the way there declines, for the same reason")
  void declinesAsTheWayThere() {
    var computed = new BitOp(BitOpKind.XOR, INSTANT, new ColumnRef(1, LaneType.LONG));
    var outcomes = new ArrayList<String>();
    for (boolean served : new boolean[] {true, false}) {
      VarkaZoneCompiler.setProviderForTesting(served ? null : id -> null);
      try {
        for (String zone : Arrays.asList(null, "Mars/Olympus", "UTC", "+01:00", "PST")) {
          for (VarkaVectorIR operand : List.of(INSTANT, computed, new ColumnRef(0))) {
            var there = sink();
            var back = sink();
            String want = builtOr(toLocal(zone, operand, there), there);
            assertEquals(want, builtOr(toInstant(zone, operand, Resolve.EARLIER, back), back),
                zone + ", " + operand);
            outcomes.add(want);
          }
        }
      } finally {
        VarkaZoneCompiler.setProviderForTesting(null);
      }
    }
    assertEquals(6, outcomes.stream().distinct().count(), outcomes.toString());
  }

  @Test
  @DisplayName("on a host of two long lanes the gap's end declines by name where the offset "
      + "changes, and the earlier offset does not")
  void twoLongLanes() {
    var admission = new VarkaAdmission(Set.of(), true);
    var sink = new DeclineSink(COLUMNS, VarkaMatrixRuns.BASE, admission);
    assertTrue(toInstant("PST", INSTANT, Resolve.EARLIER, sink).isPresent());
    assertTrue(toInstant("+01:00", INSTANT, Resolve.GAP_END, sink).isPresent());
    assertSame(INSTANT, toInstant("UTC", INSTANT, Resolve.GAP_END, sink).orElseThrow());
    assertEquals(Optional.empty(), toInstant("PST", INSTANT, Resolve.GAP_END, sink));
    assertEquals(VarkaZoneCompiler.twoLaneReason(TwoLaneForm.GAP_END),
        sink.take().orElseThrow().reason());
  }

  @Test
  @DisplayName("the conversions the compiler refuses at two long lanes are the record's")
  void theRecordOfTwoLanes() throws IOException {
    String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
    assertTrue(home != null, "spark.test.home or SPARK_HOME is not set.");
    List<String[]> lines = Files.readAllLines(Path.of(home, "sql", "varka", "plans", "m9",
        "results", "VARKA-689-two-lanes.txt")).stream()
        .filter(l -> !l.startsWith("#")).map(l -> l.split("\t")).toList();
    assertEquals(Arrays.stream(TwoLaneForm.values()).map(Enum::name).toList(),
        lines.stream().map(l -> l[0]).toList());
    for (String[] line : lines) {
      boolean refused = VarkaZoneCompiler.TWO_LANE_REFUSED.contains(TwoLaneForm.valueOf(line[0]));
      assertEquals(refused ? "refused" : "kept", line[1], line[0]);
    }
  }

  @Test
  @DisplayName("at two long lanes a conversion declines exactly where the record refuses it, by "
      + "its own reason, and UTC is never refused")
  void whatTwoLanesRefuse() {
    var day = VarkaSqlResolve.column("d", DataTypes.DateType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, NTZ, day)).toSeq();
    var ansi = EvalMode.ANSI();
    record Case(Expression entry, List<TwoLaneForm> forms) {}
    for (String zone : List.of("America/Los_Angeles", "+01:00", "UTC")) {
      Option<String> id = Option.apply(zone);
      // The conversions of each in the order they are built.
      for (Case c : List.of(
          new Case(new Hour(TS, id), List.of(TwoLaneForm.TO_LOCAL)),
          new Case(new Cast(TS, DataTypes.DateType, id, ansi), List.of(TwoLaneForm.TO_LOCAL)),
          new Case(new Cast(NTZ, DataTypes.TimestampType, id, ansi),
              List.of(TwoLaneForm.EARLIER)),
          new Case(new Cast(day, DataTypes.TimestampType, id, ansi),
              List.of(TwoLaneForm.GAP_END)),
          new Case(plus(dayTime(24 * HOUR), zone),
              List.of(TwoLaneForm.TO_LOCAL, TwoLaneForm.KEPT)))) {
        List<TwoLaneForm> forms = switch (zone) {
          case "UTC" -> List.of();
          // A day added there is a plain sum, which converts nothing.
          case "+01:00" -> c.forms().contains(TwoLaneForm.KEPT)
              ? List.of() : List.of(TwoLaneForm.FIXED);
          default -> c.forms();
        };
        String refused = forms.stream().filter(VarkaZoneCompiler.TWO_LANE_REFUSED::contains)
            .findFirst().map(VarkaZoneCompiler::twoLaneReason).orElse(null);
        Seq<NamedExpression> entries = CollectionConverters.asScala(
            List.of(VarkaSqlResolve.named(c.entry(), "o"))).toSeq();
        for (boolean twoLanes : new boolean[] {true, false}) {
          var declines = VarkaExpressionCompiler.declines(entries, columns, VarkaMatrixRuns.BASE,
              new VarkaAdmission(Set.of(), twoLanes));
          assertEquals(twoLanes ? refused : null,
              declines.isEmpty() ? null : declines.get(0).reason(), zone + ", " + c.entry());
        }
      }
    }
  }

  @Test
  @DisplayName("each conversion's reason at two long lanes names it and the host")
  void twoLaneReasons() {
    var reasons = new HashSet<String>();
    for (TwoLaneForm form : TwoLaneForm.values()) {
      String reason = VarkaZoneCompiler.twoLaneReason(form);
      assertTrue(reasons.add(reason), reason);
      assertTrue(reason.endsWith(", on an x86 host whose 64-bit species have two lanes or fewer: "
          + "refused there, since its kernel was not measured faster than the row engine "
          + "(VARKA-689)"), reason);
    }
    assertTrue(VarkaZoneCompiler.twoLaneReason(TwoLaneForm.GAP_END)
        .startsWith("a local time resolved to an instant by the gap's end, on"));
  }

  /** The kernel of {@code entry} over {@link #NTZ} with {@code off} switched off, if it fuses. */
  private static Optional<CompiledVarkaProjection> ofNtz(Expression entry, Set<VarkaFamily> off) {
    return ofColumn(NTZ, entry, off);
  }

  private static Optional<CompiledVarkaProjection> ofColumn(
      Attribute column, Expression entry, Set<VarkaFamily> off) {
    return ofColumns(CollectionConverters.asScala(List.of(column)).toSeq(), entry, off);
  }

  private static Optional<CompiledVarkaProjection> ofColumns(
      Seq<Attribute> columns, Expression entry, Set<VarkaFamily> off) {
    Seq<NamedExpression> entries =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(entry, "o"))).toSeq();
    return VarkaExpressionCompiler.compilePartial(
        entries, columns, VarkaMatrixRuns.BASE, new VarkaAdmission(off, false))
        .map(PartialVarkaProjection::fused);
  }

  @Test
  @DisplayName("the cast of a TIMESTAMP_NTZ to TIMESTAMP takes the earlier offset, in every mode "
      + "and under the family's switch")
  void castOfNtz() {
    for (var mode : List.of(EvalMode.ANSI(), EvalMode.LEGACY(), EvalMode.TRY())) {
      var zoned = new Cast(NTZ, DataTypes.TimestampType, Option.apply("America/Los_Angeles"), mode);
      var kernel = ofNtz(zoned, Set.of()).orElseThrow();
      assertEquals(List.of(new ToInstant(INSTANT, 0, Resolve.EARLIER)), kernel.outputs());
      assertEquals(List.of("America/Los_Angeles"), kernel.zones());
      assertEquals(List.of(VarkaFamily.ZONE), kernel.families());
      assertEquals(Optional.empty(), ofNtz(zoned, Set.of(VarkaFamily.ZONE)));
      var utc = new Cast(NTZ, DataTypes.TimestampType, Option.apply("UTC"), mode);
      assertEquals(List.of(INSTANT), ofNtz(utc, Set.of()).orElseThrow().outputs());
    }
  }

  @Test
  @DisplayName("the cast of a DATE to TIMESTAMP is the gap's end over the day's midnight, which "
      + "under UTC is the cast to TIMESTAMP_NTZ")
  void castOfDate() {
    Attribute day = VarkaSqlResolve.column("d", DataTypes.DateType);
    for (var mode : List.of(EvalMode.ANSI(), EvalMode.LEGACY(), EvalMode.TRY())) {
      var ntz = ofColumn(day, new Cast(day, DataTypes.TimestampNTZType, Option.empty(), mode),
          Set.of()).orElseThrow();
      var midnight = ntz.outputs().getFirst();
      var utc = ofColumn(day, new Cast(day, DataTypes.TimestampType, Option.apply("UTC"), mode),
          Set.of()).orElseThrow();
      assertEquals(ntz.outputs(), utc.outputs());
      assertEquals(ntz.longLiterals(), utc.longLiterals());
      var zoned = new Cast(day, DataTypes.TimestampType, Option.apply("PST"), mode);
      var kernel = ofColumn(day, zoned, Set.of()).orElseThrow();
      assertEquals(List.of(new ToInstant(midnight, 0, Resolve.GAP_END)), kernel.outputs());
      assertEquals(ntz.longLiterals(), kernel.longLiterals());
      assertEquals(List.of("America/Los_Angeles"), kernel.zones());
      assertEquals(Optional.empty(), ofColumn(day, zoned, Set.of(VarkaFamily.ZONE)));
      var fixed = ofColumn(day, new Cast(day, DataTypes.TimestampType, Option.apply("+01:00"),
          mode), Set.of()).orElseThrow();
      assertEquals(new IntArith(IntOp.ADD, Overflow.WRAP, new GuardedRange(midnight,
          Long.MIN_VALUE + EIGHTEEN_HOURS, Long.MAX_VALUE - EIGHTEEN_HOURS),
          new LiteralSlot(1, LaneType.LONG)), fixed.outputs().getFirst());
      assertEquals(List.of(86_400_000_000L, -3_600_000_000L), fixed.longLiterals());
    }
  }

  @Test
  @DisplayName("on a host of two long lanes the cast of a DATE declines by name where the offset "
      + "changes and leaves nothing behind, and fuses under UTC")
  void castOfDateAtTwoLanes() {
    Attribute day = VarkaSqlResolve.column("d", DataTypes.DateType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(day)).toSeq();
    var admission = new VarkaAdmission(Set.of(), true);
    for (boolean utc : new boolean[] {true, false}) {
      var cast = new Cast(day, DataTypes.TimestampType, Option.apply(utc ? "UTC" : "PST"),
          EvalMode.ANSI());
      Seq<NamedExpression> entries =
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(cast, "o"))).toSeq();
      var declines =
          VarkaExpressionCompiler.declines(entries, columns, VarkaMatrixRuns.BASE, admission);
      assertEquals(utc, declines.isEmpty());
      if (!utc) {
        assertEquals(VarkaZoneCompiler.twoLaneReason(TwoLaneForm.GAP_END),
            declines.get(0).reason());
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // convert_timezone, from one zone it is given to another

  private static ConvertTimezone convert(String source, String target) {
    return new ConvertTimezone(zoneId(source), zoneId(target), NTZ);
  }

  /** {@code value} plus the literal {@code slot}, inside 18 hours of the ends of a long. */
  private static IntArith moved(VarkaVectorIR value, int slot) {
    return new IntArith(IntOp.ADD, Overflow.WRAP, new GuardedRange(value,
        Long.MIN_VALUE + EIGHTEEN_HOURS, Long.MAX_VALUE - EIGHTEEN_HOURS), slot(slot));
  }

  @Test
  @DisplayName("convert_timezone is the instant in the source zone and then the local time in the "
      + "target, between equal zones too, and a zone of one offset folds on either side")
  void convertIsBothSteps() {
    record Case(String source, String target, VarkaVectorIR tree, List<String> zones,
        List<Long> literals) {}
    String la = "America/Los_Angeles";
    String amsterdam = "Europe/Amsterdam";
    long hour = 3_600_000_000L;
    var instant = new ToInstant(INSTANT, 0, Resolve.EARLIER);
    for (Case c : List.of(
        new Case(la, amsterdam, new ToLocal(instant, 1), List.of(la, amsterdam), List.of()),
        new Case(amsterdam, la, new ToLocal(instant, 1), List.of(amsterdam, la), List.of()),
        // A skipped time is moved, so the two steps do not cancel.
        new Case(la, la, new ToLocal(instant, 0), List.of(la), List.of()),
        new Case("PST", la, new ToLocal(instant, 0), List.of(la), List.of()),
        new Case("UTC", la, new ToLocal(INSTANT, 0), List.of(la), List.of()),
        new Case(la, "UTC", instant, List.of(la), List.of()),
        new Case("UTC", "Etc/UTC", INSTANT, List.of(), List.of()),
        new Case("+01:00", la, new ToLocal(moved(INSTANT, 0), 0), List.of(la), List.of(-hour)),
        new Case(la, "+01:00", moved(instant, 0), List.of(la), List.of(hour)),
        new Case("UTC", "+1:00", moved(INSTANT, 0), List.of(), List.of(hour)),
        new Case("+01:00", "UTC", moved(INSTANT, 0), List.of(), List.of(-hour)),
        new Case("+01:00", "+01:00", moved(moved(INSTANT, 0), 1), List.of(),
            List.of(-hour, hour)),
        // The two steps take away the same hour, and equal literals share a slot.
        new Case("+01:00", "-01:00", moved(moved(INSTANT, 0), 0), List.of(), List.of(-hour)))) {
      var kernel = ofNtz(convert(c.source(), c.target()), Set.of()).orElseThrow();
      assertEquals(List.of(c.tree()), kernel.outputs(), c.toString());
      assertEquals(c.zones(), kernel.zones(), c.toString());
      assertEquals(c.literals(), kernel.longLiterals(), c.toString());
    }
    var kernel = ofNtz(convert(la, amsterdam), Set.of()).orElseThrow();
    assertEquals(List.of(VarkaFamily.ZONE), kernel.families());
    assertEquals(
        Optional.empty(), ofNtz(convert(la, amsterdam), Set.of(VarkaFamily.ZONE)));
  }

  /** The reason {@code call} declines on a host of two long lanes, or null where it fuses. */
  private static String convertDecline(Expression call, Seq<Attribute> columns) {
    Seq<NamedExpression> entry =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(call, "o"))).toSeq();
    var declines = VarkaExpressionCompiler.declines(
        entry, columns, VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), true));
    return declines.isEmpty() ? null : declines.get(0).reason();
  }

  @Test
  @DisplayName("convert_timezone with no source zone reads the session's, a literal by the time a "
      + "plan is compiled")
  void convertFromTheSessionZone() {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(NTZ)).toSeq();
    String sql = "convert_timezone('Europe/Amsterdam', ntz)";
    var kernel = ofNtz(VarkaSqlResolve.parse(sql, columns), Set.of()).orElseThrow();
    assertEquals(List.of(new ToLocal(new ToInstant(INSTANT, 0, Resolve.EARLIER), 1)),
        kernel.outputs());
    assertEquals(List.of("America/Los_Angeles", "Europe/Amsterdam"), kernel.zones());
    // Before the optimizer it is current_timezone(), which is no literal.
    assertEquals(VarkaZoneCompiler.ZONE_COLUMN_REASON,
        convertDecline(VarkaSqlResolve.parseAsWritten(sql, columns), columns));
  }

  @Test
  @DisplayName("a zone column, a null zone and an id of no zone decline convert_timezone by name "
      + "on either side, and nothing does for having two long lanes")
  void convertDeclinesByName() {
    Attribute z = VarkaSqlResolve.column("z", DataTypes.StringType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(NTZ, z)).toSeq();
    record Case(Expression zone, String reason) {}
    for (Case c : List.of(new Case(z, VarkaZoneCompiler.ZONE_COLUMN_REASON),
        new Case(zoneId(null), VarkaZoneCompiler.NULL_ZONE_REASON),
        new Case(zoneId("Nowhere/Land"), VarkaZoneCompiler.unresolvedReason("Nowhere/Land")),
        new Case(zoneId("Asia/Kathmandu"), null))) {
      for (String other : List.of("America/Los_Angeles", "UTC")) {
        for (Expression call : List.of(new ConvertTimezone(c.zone(), zoneId(other), NTZ),
            new ConvertTimezone(zoneId(other), c.zone(), NTZ))) {
          assertEquals(c.reason(), convertDecline(call, columns), call.toString());
        }
      }
    }
    var nanos = new ConvertTimezone(zoneId("UTC"), zoneId("UTC"),
        VarkaSqlResolve.column("n", new TimestampNTZNanosType(9)));
    assertNull(VarkaZoneCompiler.arm(nanos, new VarkaSlotTable(), new VarkaSlotTable(), sink()));
  }

  @Test
  @DisplayName("convert_timezone of a TIMESTAMP is that of its local time in the session's zone")
  void convertOfAnInstant() {
    var kernel = compiled(List.of(VarkaSqlResolve.parse(
        "convert_timezone('Asia/Kathmandu', 'Europe/Amsterdam', ts)", COLUMNS)),
        VarkaMatrixRuns.BASE, Set.of());
    assertEquals(List.of(new ToLocal(
        new ToInstant(new ToLocal(INSTANT, 0), 1, Resolve.EARLIER), 2)), kernel.outputs());
    assertEquals(List.of("America/Los_Angeles", "Asia/Kathmandu", "Europe/Amsterdam"),
        kernel.zones());
    // With no source zone the session's is read twice, by the cast and as the source.
    var fromSession = compiled(List.of(VarkaSqlResolve.parse(
        "convert_timezone('Europe/Amsterdam', ts)", COLUMNS)), VarkaMatrixRuns.BASE, Set.of());
    assertEquals(List.of(new ToLocal(
        new ToInstant(new ToLocal(INSTANT, 0), 0, Resolve.EARLIER), 1)), fromSession.outputs());
    assertEquals(List.of("America/Los_Angeles", "Europe/Amsterdam"), fromSession.zones());
  }

  @Test
  @DisplayName("convert_timezone to an id of no zone takes its source zone back")
  void convertLeavesNoZone() {
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(NTZ)).toSeq();
    Seq<NamedExpression> entries = CollectionConverters.asScala(List.of(
        VarkaSqlResolve.named(convert("Asia/Kathmandu", "Nowhere/Land"), "a"),
        VarkaSqlResolve.named(convert("UTC", "Europe/Paris"), "b"))).toSeq();
    var kernel = VarkaExpressionCompiler.compilePartial(entries, columns, VarkaMatrixRuns.BASE,
        new VarkaAdmission(Set.of(), false)).orElseThrow().fused();
    assertEquals(List.of(new ToLocal(INSTANT, 0)), kernel.outputs());
    assertEquals(List.of("Europe/Paris"), kernel.zones());
  }

  // ---------------------------------------------------------------------------------------------
  // make_timestamp of a date and a time

  private static final Seq<Attribute> DATE_AND_TIME = CollectionConverters.asScala(
      List.<Attribute>of(VarkaSqlResolve.column("d", DataTypes.DateType),
          VarkaSqlResolve.column("t", new TimeType(TimeType.MICROS_PRECISION())),
          VarkaSqlResolve.column("z", DataTypes.StringType))).toSeq();

  private static CompiledVarkaProjection made(String sql) {
    return ofColumns(DATE_AND_TIME, VarkaSqlResolve.parse(sql, DATE_AND_TIME), Set.of())
        .orElseThrow(() -> new AssertionError(sql + " does not fuse"));
  }

  @Test
  @DisplayName("make_timestamp of a date and a time, in every form, is the earlier instant of the "
      + "local time make_timestamp_ntz makes, in the session's zone or in the literal one")
  void makeIsTheInstantOfTheNtzTree() {
    var ntz = made("make_timestamp_ntz(d, t)");
    var local = ntz.outputs().getFirst();
    var instant = new ToInstant(local, 0, Resolve.EARLIER);
    for (String name : List.of("make_timestamp", "make_timestamp_ltz", "try_make_timestamp",
        "try_make_timestamp_ltz")) {
      var session = made(name + "(d, t)");
      assertEquals(List.of(instant), session.outputs(), name);
      assertEquals(List.of("America/Los_Angeles"), session.zones(), name);
      assertEquals(ntz.longLiterals(), session.longLiterals(), name);
      var given = made(name + "(d, t, 'Asia/Kathmandu')");
      assertEquals(List.of(instant), given.outputs(), name);
      assertEquals(List.of("Asia/Kathmandu"), given.zones(), name);
      var utc = made(name + "(d, t, 'UTC')");
      assertEquals(List.of(local), utc.outputs(), name);
      assertEquals(List.of(), utc.zones(), name);
      var fixed = made(name + "(d, t, '+01:00')");
      assertEquals(List.of(moved(local, 1)), fixed.outputs(), name);
      assertEquals(List.of(86_400_000_000L, -3_600_000_000L), fixed.longLiterals(), name);
    }
  }

  @Test
  @DisplayName("make_timestamp of a date alone is of its midnight, and a TIME cast to TIMESTAMP is "
      + "of the current date, whose literal is not guarded")
  void makeOfADateAndOfATime() {
    var midnight = made("make_timestamp_ntz(d, TIME'00:00:00')");
    for (String name : List.of("make_timestamp", "try_make_timestamp")) {
      var kernel = made(name + "(d)");
      assertEquals(List.of(new ToInstant(midnight.outputs().getFirst(), 0, Resolve.EARLIER)),
          kernel.outputs(), name);
      assertEquals(midnight.longLiterals(), kernel.longLiterals(), name);
    }
    var today = made("CAST(t AS TIMESTAMP_NTZ)").outputs().getFirst();
    assertEquals(List.of(new ToInstant(today, 0, Resolve.EARLIER)),
        made("CAST(t AS TIMESTAMP)").outputs());
    assertEquals(made("CAST(t AS TIMESTAMP)").outputs(),
        made("make_timestamp(DATE'2021-06-01', t)").outputs());
  }

  @Test
  @DisplayName("make_timestamp is under the zone family's switch alone, and its hour and its date "
      + "are within the chain cap")
  void makeSwitchAndReaders() {
    var call = VarkaSqlResolve.parse("make_timestamp(d, t)", DATE_AND_TIME);
    assertEquals(Optional.empty(), ofColumns(DATE_AND_TIME, call, Set.of(VarkaFamily.ZONE)));
    assertTrue(ofColumns(DATE_AND_TIME, call, Set.of(VarkaFamily.TIME)).isPresent());
    assertEquals(List.of(VarkaFamily.ZONE), made("make_timestamp(d, t)").families());
    Map.of("make_timestamp(d, t)", 5, "CAST(make_timestamp(d, t) AS DATE)", 12,
        "hour(make_timestamp(d, t))", VarkaMatrixRuns.BASE.clockTurns() ? 8 : 15)
        .forEach((sql, height) ->
            assertEquals(height, height(made(sql).outputs().getFirst()), sql));
  }

  @Test
  @DisplayName("make_timestamp of a zone column, a null zone, an id of no zone and a literal date "
      + "with no midnight declines by name, and of a date column on a host of two long lanes")
  void makeDeclinesByName() {
    var want = new LinkedHashMap<String, String>();
    want.put("make_timestamp(d, t, z)", VarkaZoneCompiler.ZONE_COLUMN_REASON);
    want.put("make_timestamp(d, t, CAST(NULL AS STRING))", VarkaZoneCompiler.NULL_ZONE_REASON);
    want.put("make_timestamp(DATE'2021-06-01', t, 'Nowhere/Land')",
        VarkaZoneCompiler.unresolvedReason("Nowhere/Land"));
    want.put("make_timestamp(DATE'+294247-01-11', t)", "make_timestamp: the date's "
        + "midnight is not a long count of microseconds, so the row engine answers it, raising "
        + "where Spark does");
    for (String zone : List.of("UTC", "+01:00", "America/Los_Angeles")) {
      want.put("make_timestamp(d, t, '" + zone + "')", VarkaZoneCompiler.TWO_LANE_MAKE_REASON);
      want.put("make_timestamp(DATE'2021-06-01', t, '" + zone + "')", null);
    }
    want.put("CAST(t AS TIMESTAMP)", null);
    want.forEach((sql, reason) -> assertEquals(reason,
        convertDecline(VarkaSqlResolve.parse(sql, DATE_AND_TIME), DATE_AND_TIME), sql));
  }

  // ---------------------------------------------------------------------------------------------
  // The fractional second, and time_bucket

  @Test
  @DisplayName("extract(SECOND) of a TIMESTAMP is the microseconds of the minute of the local "
      + "time, under the zone family's switch alone")
  void fractionalSecond() {
    var call = VarkaSqlResolve.parse("extract(SECOND FROM ts)", COLUMNS);
    var kernel = ofColumn(TS, call, Set.of()).orElseThrow();
    assertEquals(new ToLocal(INSTANT, 0), countOfMinuteRemainder(kernel));
    assertEquals(List.of("America/Los_Angeles"), kernel.zones());
    assertEquals(List.of(VarkaFamily.ZONE), kernel.families());
    assertEquals(Optional.empty(), ofColumn(TS, call, Set.of(VarkaFamily.ZONE)));
    assertTrue(ofColumn(TS, call, Set.of(VarkaFamily.TIME)).isPresent());
  }

  @Test
  @DisplayName("extract(SECOND) of a TIMESTAMP_NTZ is the same tree over the count itself, with no "
      + "zone, under the time family's switch alone")
  void fractionalSecondOfNtz() {
    var call = new SecondWithFraction(NTZ, Option.apply("America/Los_Angeles"));
    var kernel = ofColumn(NTZ, call, Set.of()).orElseThrow();
    assertEquals(INSTANT, countOfMinuteRemainder(kernel));
    assertEquals(List.of(), kernel.zones());
    assertEquals(List.of(VarkaFamily.TIME), kernel.families());
    assertEquals(Optional.empty(), ofColumn(NTZ, call, Set.of(VarkaFamily.TIME)));
    assertTrue(ofColumn(NTZ, call, Set.of(VarkaFamily.ZONE)).isPresent());
  }

  /**
   * The count whose time of day {@code kernel} takes the remainder of by a minute, once its one
   * output is checked to be that remainder.
   */
  private static VarkaVectorIR countOfMinuteRemainder(CompiledVarkaProjection kernel) {
    // The root stores the long as a DECIMAL(8, 6).
    var tree = (IntArith) VarkaVectorIR.childrenOf(kernel.outputs().getFirst())[0];
    long minute = 60_000_000L;
    int slot = kernel.longLiterals().indexOf(minute);
    var ofDay = tree.left();
    assertEquals(wrapping(IntOp.SUB, ofDay, wrapping(IntOp.MUL,
        new ConstDivide(ofDay, minute, 24 * 60 * minute), slot(slot))), tree);
    return ((IntArith) ofDay).left();
  }

  private static TimeBucket bucket(long width, Attribute ts, long origin, String zone) {
    return new TimeBucket(new Literal(width, DayTimeIntervalType.apply()), ts,
        new Literal(origin, ts.dataType()), Option.apply(zone));
  }

  @Test
  @DisplayName("time_bucket of a TIMESTAMP is the TIMESTAMP_NTZ kernel over the instant, under a "
      + "day in every zone and from a day up in a zone of one offset, and by a day and a part of "
      + "one declines by name where the offset changes")
  void buckets() {
    long day = 24 * HOUR;
    for (long width : new long[] {
        1, 15 * 60_000_000L, 7 * HOUR, day - 1, day, 30 * HOUR, 7 * day}) {
      for (long origin : new long[] {0, 8 * HOUR}) {
        var ntz = ofColumn(NTZ, bucket(width, NTZ, origin, "UTC"), Set.of()).orElseThrow();
        for (String zone : List.of("UTC", "+01:00", "America/Los_Angeles")) {
          String context = width + " from " + origin + " in " + zone;
          var call = bucket(width, TS, origin, zone);
          var kernel = ofColumn(TS, call, Set.of());
          if (width >= day && zone.equals("America/Los_Angeles")) {
            if (width % day != 0) {
              assertEquals(Optional.empty(), kernel, context);
              assertEquals(VarkaZoneCompiler.PART_DAY_BUCKET_REASON, convertDecline(call, COLUMNS));
            }
            continue;
          }
          assertEquals(ntz.outputs(), kernel.orElseThrow().outputs(), context);
          assertEquals(ntz.longLiterals(), kernel.get().longLiterals(), context);
          assertEquals(List.of(), kernel.get().zones(), context);
          assertEquals(List.of(VarkaFamily.ZONE), kernel.get().families(), context);
          assertEquals(Optional.empty(), ofColumn(TS, call, Set.of(VarkaFamily.ZONE)), context);
        }
      }
    }
  }

  /**
   * The run's options at the defaults of sharing, budget and chain cap for a long vector of {@code
   * bits}, under the zone form that reads local times too. A month's tree is past the cap at 128.
   */
  private static VarkaEmitOptions deepLadder(int bits) {
    return ofDefaultSize().withMaxChainDepth(VarkaEmitOptions.DEFAULTS.maxChainDepth())
        .withChainCapLongBits(bits).withZoneForm(VarkaEmitOptions.ZoneForm.LADDER);
  }

  private static String declineOf(Expression e, VarkaEmitOptions options) {
    Seq<NamedExpression> entry =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
    var declines = VarkaExpressionCompiler.declines(
        entry, COLUMNS, options, new VarkaAdmission(Set.of(), false));
    return declines.isEmpty() ? null : declines.get(0).reason();
  }

  private static Optional<CompiledVarkaProjection> ofMonths(
      Attribute column, Expression entry, Set<VarkaFamily> off) {
    Seq<NamedExpression> entries =
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(entry, "o"))).toSeq();
    return VarkaExpressionCompiler.compilePartial(entries,
        CollectionConverters.asScala(List.of(column)).toSeq(), deepLadder(256),
        new VarkaAdmission(off, false)).map(PartialVarkaProjection::fused);
  }

  private static TimeBucket monthBucket(Integer months, Attribute ts, Long origin, String zone) {
    return new TimeBucket(new Literal(months, YearMonthIntervalType.apply()), ts,
        new Literal(origin, ts.dataType()), Option.apply(zone));
  }

  @Test
  @DisplayName("time_bucket of a TIMESTAMP by months is the TIMESTAMP_NTZ kernel at UTC, and that "
      + "kernel between the two conversions under another offset that never changes")
  void bucketsOfMonthsUnderOneOffset() {
    for (int months : new int[] {1, 3, 12}) {
      for (long origin : new long[] {0, 8 * HOUR}) {
        String context = months + " from " + origin;
        var ntz = ofMonths(NTZ, monthBucket(months, NTZ, origin, "UTC"), Set.of()).orElseThrow();
        var utc = ofMonths(TS, monthBucket(months, TS, origin, "UTC"), Set.of()).orElseThrow();
        assertEquals(ntz.outputs(), utc.outputs(), context);
        assertEquals(ntz.longLiterals(), utc.longLiterals(), context);
        assertEquals(ntz.literals(), utc.literals(), context);
        assertEquals(List.of(VarkaFamily.ZONE), utc.families(), context);
        // An origin at 08:00 of UTC is at 09:00 of the clock.
        var hour = ofMonths(TS, monthBucket(months, TS, origin - HOUR, "+01:00"), Set.of())
            .orElseThrow();
        assertEquals(ntz.literals(), hour.literals(), context);
        assertTrue(hour.longLiterals().containsAll(List.of(HOUR, -HOUR)), context);
        assertEquals(List.of(), hour.zones(), context);
      }
    }
    assertEquals(Optional.empty(),
        ofMonths(TS, monthBucket(1, TS, 0L, "UTC"), Set.of(VarkaFamily.ZONE)));
  }

  @Test
  @DisplayName("time_bucket by months where the offset changes is the later of two starts that is "
      + "not past the timestamp, both the origin moved on the clock and by its offset an instant")
  void bucketsOfMonths() {
    var zone = "America/Los_Angeles";
    long behind = -8 * HOUR;
    for (int months : new int[] {1, 3}) {
      for (long origin : new long[] {8 * HOUR, SECOND_HALF_PAST_ONE}) {
        String context = months + " from " + origin;
        var kernel = ofMonths(TS, monthBucket(months, TS, origin, zone), Set.of()).orElseThrow();
        var longs = kernel.longLiterals();
        var root = (IfElse) kernel.outputs().getFirst();
        var start = (ToInstantKept) root.thenNode();
        var previous = (ToInstantKept) root.elseNode();
        assertEquals(new Compare(CompareOp.LE, start, INSTANT), root.cond(), context);
        var moved = new ArrayList<AddMonths>();
        for (ToInstantKept s : List.of(start, previous)) {
          assertEquals(slot(longs.indexOf(behind)), s.kept(), context);
          assertNull(VarkaOperandRange.unsupported(s.local()), context);
          VarkaVectorIR midnight = s.local();
          long ofDay = Math.floorMod(origin + behind, MICROS_PER_DAY);
          if (ofDay != 0) {
            assertEquals(slot(longs.indexOf(ofDay)), ((IntArith) midnight).right(), context);
            midnight = ((IntArith) midnight).left();
          }
          assertEquals(slot(longs.indexOf(MICROS_PER_DAY)), ((IntArith) midnight).right(), context);
          moved.add((AddMonths) ((WidenLane) ((IntArith) midnight).left()).child());
        }
        // Both starts are the origin's own day moved, so that no end of a month is kept twice.
        assertEquals(moved.get(0).days(), moved.get(1).days(), context);
        int day = ((LiteralSlot) moved.get(0).days()).index();
        assertEquals((int) Math.floorDiv(origin + behind, MICROS_PER_DAY),
            kernel.literals().get(day), context);
        assertEquals(List.of(zone), kernel.zones(), context);
        assertEquals(List.of(VarkaFamily.ZONE), kernel.families(), context);
      }
    }
  }

  @Test
  @DisplayName("time_bucket by months of a TIMESTAMP column is within the chain cap at 256 bits in "
      + "every kind of zone, and at two lanes by one month at UTC alone")
  void bucketsOfMonthsAndTheChainCap() {
    for (String zone : List.of("UTC", "America/Los_Angeles")) {
      for (int months : new int[] {1, 3}) {
        var bucket = monthBucket(months, TS, zone.equals("UTC") ? 0 : 8 * HOUR, zone);
        assertNull(declineOf(bucket, deepLadder(256)), bucket.toString());
        assertEquals(zone.equals("UTC") && months == 1
            ? null : "exceeds the emitter's fused budget",
            declineOf(bucket, deepLadder(128)), bucket.toString());
      }
    }
  }

  @Test
  @DisplayName("time_bucket by months declines by name for a null width or origin, a width or an "
      + "origin past the calendar's range, no zone and an unknown one, and for two long lanes")
  void bucketsOfMonthsDeclineByName() {
    var zone = "America/Los_Angeles";
    record Case(TimeBucket bucket, boolean twoLanes, String reason) {}
    for (Case c : List.of(
        new Case(monthBucket(null, TS, 0L, zone), false,
            VarkaChronoCompiler.NULL_MONTH_BUCKET_REASON),
        new Case(monthBucket(1, TS, null, zone), false,
            VarkaChronoCompiler.NULL_MONTH_BUCKET_REASON),
        new Case(monthBucket(VarkaChrono.MONTH_ARITH_MAX_MONTHS, TS, 0L, zone), false, null),
        new Case(monthBucket(VarkaChrono.MONTH_ARITH_MAX_MONTHS + 1, TS, 0L, zone), false,
            "time_bucket by a year-month width past the month arithmetic's range"),
        new Case(monthBucket(1, TS, 1L << 60, zone), false,
            VarkaChronoCompiler.FAR_MONTH_ORIGIN_REASON),
        new Case(monthBucket(1, TS, Long.MIN_VALUE, zone), false,
            VarkaChronoCompiler.FAR_MONTH_ORIGIN_REASON),
        new Case(monthBucket(1, TS, 0L, null), false, VarkaZoneCompiler.NO_ZONE_REASON),
        new Case(monthBucket(1, TS, 0L, "Nowhere/Land"), false,
            VarkaZoneCompiler.unresolvedReason("Nowhere/Land")),
        new Case(monthBucket(1, TS, 0L, zone), true,
            VarkaZoneCompiler.twoLaneReason(TwoLaneForm.KEPT)))) {
      Seq<NamedExpression> entry =
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(c.bucket(), "o"))).toSeq();
      var declines = VarkaExpressionCompiler.declines(
          entry, COLUMNS, deepLadder(256), new VarkaAdmission(Set.of(), c.twoLanes()));
      assertEquals(c.reason(), declines.isEmpty() ? null : declines.get(0).reason(), c.toString());
    }
  }

  /** The second 01:30 of 7 November 2021 in Los Angeles, in microseconds. */
  private static final long SECOND_HALF_PAST_ONE = 1_636_277_400_000_000L;

  @Test
  @DisplayName("time_bucket by whole days is the last of three starts on the clock that is not "
      + "past the timestamp, each an instant by the origin's offset where it can be")
  void bucketsOfDays() {
    var zone = "America/Los_Angeles";
    long behind = -8 * HOUR;
    for (long width : new long[] {MICROS_PER_DAY, 7 * MICROS_PER_DAY}) {
      // The default origin, whose local time is 0, and one that a change of offset repeats.
      for (long origin : new long[] {8 * HOUR, SECOND_HALF_PAST_ONE}) {
        String context = width + " from " + origin;
        var kernel = ofColumn(TS, bucket(width, TS, origin, zone), Set.of()).orElseThrow();
        var literals = kernel.longLiterals();
        long first = origin + behind;
        long odd = width >> 13;
        long room = 4 * width + 2 * MICROS_PER_DAY;
        var held = new GuardedRange(
            INSTANT, Long.MIN_VALUE + room + first, Long.MAX_VALUE - room);
        VarkaVectorIR since = new ToLocal(held, 0);
        if (first != 0) {
          since = wrapping(IntOp.ADD, since, slot(literals.indexOf(-first)));
        }
        var shifted = new BitOp(BitOpKind.SHR, since, slot(literals.indexOf(13L)));
        var count = new ConstDivide(wrapping(IntOp.ADD, shifted, new BitOp(BitOpKind.AND,
            new BitOp(BitOpKind.SHR, shifted, slot(literals.indexOf(63L))),
            slot(literals.indexOf(1 - odd)))), odd, (1L << 50) + odd);
        var days = wrapping(IntOp.MUL, count, slot(literals.indexOf(width)));
        var starts = new ArrayList<VarkaVectorIR>();
        for (long from : new long[] {first + width, first, first - width}) {
          starts.add(new ToInstantKept(
              from == 0 ? days : wrapping(IntOp.ADD, days, slot(literals.indexOf(from))),
              slot(literals.indexOf(behind)), 0));
        }
        assertEquals(List.of(new IfElse(new Compare(CompareOp.LE, starts.get(0), held),
            starts.get(0), new IfElse(new Compare(CompareOp.LE, starts.get(1), held),
                starts.get(1), starts.get(2)))), kernel.outputs(), context);
        assertEquals(List.of(zone), kernel.zones(), context);
        assertEquals(List.of(VarkaFamily.ZONE), kernel.families(), context);
      }
    }
    assertEquals(Optional.empty(), ofColumn(
        TS, bucket(MICROS_PER_DAY, TS, 0, zone), Set.of(VarkaFamily.ZONE)));
  }

  @Test
  @DisplayName("time_bucket by whole days of a TIMESTAMP column is within the chain cap of a "
      + "kernel of two lanes in every kind of zone, a bucket of a DATE is at it from the default "
      + "origin and past it from another, and the date of a bucket is past it, but at 256 bits")
  void bucketsFitTheChainCap() {
    var heights = new LinkedHashMap<String, List<Integer>>();
    for (String zone : List.of("UTC", "+01:00", "America/Los_Angeles")) {
      var of = new ArrayList<Integer>();
      for (long width : new long[] {MICROS_PER_DAY, 7 * MICROS_PER_DAY}) {
        // An origin that takes no step of its own, and one that does.
        for (long origin : new long[] {
            zone.equals("America/Los_Angeles") ? 8 * HOUR : 0, SECOND_HALF_PAST_ONE}) {
          of.add(height(ofColumn(TS, bucket(width, TS, origin, zone), Set.of())
              .orElseThrow().outputs().getFirst()));
        }
      }
      heights.put(zone, of);
    }
    assertEquals(Map.of("UTC", List.of(9, 11, 13, 15), "+01:00", List.of(9, 11, 13, 15),
        "America/Los_Angeles", List.of(12, 14, 12, 14)), heights);
    var zone = Option.apply("America/Los_Angeles");
    Attribute d = VarkaSqlResolve.column("d", DataTypes.DateType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, d)).toSeq();
    var midnight = new Cast(d, DataTypes.TimestampType, zone, EvalMode.ANSI());
    var fits = new LinkedHashMap<Expression, Boolean>();
    for (long origin : new long[] {8 * HOUR, 0}) {
      fits.put(new TimeBucket(new Literal(MICROS_PER_DAY, DayTimeIntervalType.apply()), midnight,
          new Literal(origin, DataTypes.TimestampType), zone), origin != 0);
      fits.put(new Cast(bucket(MICROS_PER_DAY, TS, origin, "America/Los_Angeles"),
          DataTypes.DateType, zone, EvalMode.ANSI()), false);
    }
    var admission = new VarkaAdmission(Set.of(), false);
    fits.forEach((e, fuses) -> {
      assertEquals(fuses ? null : "exceeds the emitter's fused budget",
          declineAtWidth(128, e, columns, admission), e.toString());
      assertNull(declineAtWidth(256, e, columns, admission), e.toString());
    });
  }

  @Test
  @DisplayName("time_bucket by whole days where the offset changes declines by name for a width or "
      + "an origin too far, a null origin, no zone and an unknown one, and for two long lanes")
  void bucketsOfDaysDeclineByName() {
    var zone = "America/Los_Angeles";
    // 2^60 microseconds are 13,343,998.9 days.
    long widest = 13_343_998L * MICROS_PER_DAY;
    long farthest = 1L << 61;
    var nullOrigin = new TimeBucket(new Literal(MICROS_PER_DAY, DayTimeIntervalType.apply()), TS,
        new Literal(null, DataTypes.TimestampType), Option.apply(zone));
    record Case(TimeBucket bucket, boolean twoLanes, String reason) {}
    for (Case c : List.of(
        new Case(bucket(widest, TS, farthest, zone), false, null),
        new Case(bucket(widest, TS, -farthest, zone), false, null),
        new Case(bucket(widest + MICROS_PER_DAY, TS, 0, zone), false,
            VarkaZoneCompiler.FAR_BUCKET_REASON),
        new Case(bucket(MICROS_PER_DAY, TS, farthest + 1, zone), false,
            VarkaZoneCompiler.FAR_BUCKET_REASON),
        new Case(bucket(MICROS_PER_DAY, TS, -farthest - 1, zone), false,
            VarkaZoneCompiler.FAR_BUCKET_REASON),
        new Case(nullOrigin, false, VarkaTimeCompiler.NULL_BUCKET_REASON),
        new Case(bucket(MICROS_PER_DAY, TS, 0, null), false, VarkaZoneCompiler.NO_ZONE_REASON),
        new Case(bucket(MICROS_PER_DAY, TS, 0, "Nowhere/Land"), false,
            VarkaZoneCompiler.unresolvedReason("Nowhere/Land")),
        new Case(bucket(MICROS_PER_DAY, TS, 0, zone), true,
            VarkaZoneCompiler.twoLaneReason(TwoLaneForm.KEPT)),
        new Case(bucket(MICROS_PER_DAY, TS, 0, "+01:00"), true, null))) {
      Seq<NamedExpression> entry =
          CollectionConverters.asScala(List.of(VarkaSqlResolve.named(c.bucket(), "o"))).toSeq();
      var declines = VarkaExpressionCompiler.declines(
          entry, COLUMNS, VarkaMatrixRuns.BASE, new VarkaAdmission(Set.of(), c.twoLanes()));
      assertEquals(c.reason(), declines.isEmpty() ? null : declines.get(0).reason(), c.toString());
    }
  }

  @Test
  @DisplayName("beside every change of offset of every zone the last of the three starts of a "
      + "day's bucket is Spark's, whose index is the clock's or one off either way")
  void threeStartsAreEnough() {
    long day = MICROS_PER_DAY;
    var off = new TreeSet<Long>();
    var seen = new HashSet<ZoneRules>();
    for (String id : ZoneId.getAvailableZoneIds()) {
      ZoneId zone = DateTimeUtils.getZoneId(id);
      ZoneRules rules = zone.getRules();
      if (rules.isFixedOffset() || !seen.add(rules)) {
        continue;
      }
      var changes = new ArrayList<>(rules.getTransitions());
      // Two years of the yearly rules, where the zone has them.
      for (int i = 0; i < 4 && !rules.getTransitionRules().isEmpty(); i++) {
        changes.add(rules.nextTransition(changes.getLast().getInstant()));
      }
      // What bounds the index: no two offsets of any five days are more than a day apart.
      for (int i = 0; i < changes.size(); i++) {
        long before = changes.get(i).getOffsetBefore().getTotalSeconds();
        for (int j = i; j < changes.size() && changes.get(j).toEpochSecond()
            - changes.get(i).toEpochSecond() <= 5 * 86_400; j++) {
          long after = changes.get(j).getOffsetAfter().getTotalSeconds();
          assertTrue(Math.abs(after - before) <= 86_400, id + ": " + changes.get(i));
        }
      }
      // Midnight, and a time of day that no change is at.
      for (long first : new long[] {0, 37_230_500_000L}) {
        long origin = DateTimeUtils.toUTCTime(first, id);
        var kept = rules.getOffset(DateTimeUtils.microsToInstant(origin));
        for (var change : changes) {
          for (long by = -2 * day; by <= 2 * day; by += 6 * HOUR) {
            for (long ts : new long[] {change.toEpochSecond() * 1_000_000L + by - 1,
                change.toEpochSecond() * 1_000_000L + by}) {
              var spark = DateTimeUtils.timeBucketFromTimestampDTInterval(day, ts, origin, zone);
              long offset = rules.getOffset(DateTimeUtils.microsToInstant(ts)).getTotalSeconds();
              long k = Math.floorDiv(ts + offset * 1_000_000L - first, day);
              long start = 0;
              for (int j = 1; j >= -1; j--) {
                start = DateTimeUtils.instantToMicros(ZonedDateTime.ofLocal(
                    DateTimeUtils.microsToLocalDateTime(first + (k + j) * day), zone, kept)
                    .toInstant());
                if (start <= ts) {
                  break;
                }
              }
              if ((Long) spark._2() != start) {
                fail(id + ", " + ts + " from " + origin + ": " + start
                    + " is not " + spark._2());
              }
              off.add((Long) spark._1() - k);
            }
          }
        }
      }
    }
    assertEquals(Set.of(-1L, 0L, 1L), off);
  }

  @Test
  @DisplayName("on a host of two long lanes without AVX512DQ the fractional second of either "
      + "timestamp declines in every zone, and the minute and second of a TIMESTAMP in a zone of "
      + "one offset other than zero where they are divisions; hour and a host with AVX512DQ "
      + "decline nothing")
  void fieldsAtTwoLanes() {
    for (boolean turns : new boolean[] {true, false}) {
      fieldsAtTwoLanes(turns);
    }
  }

  private static void fieldsAtTwoLanes(boolean turns) {
    for (boolean twoLanes : new boolean[] {true, false}) {
      for (String zone : List.of("UTC", "+00:00", "+01:00", "Etc/GMT-5",
          "America/Los_Angeles")) {
        boolean moved = zone.equals("+01:00") || zone.equals("Etc/GMT-5");
        // The level an unresolved host has, that of AVX2 and that of AVX512DQ.
        for (int level : new int[] {VarkaEmitOptions.USE_AVX_UNKNOWN, 2,
            VarkaEmitOptions.AVX512_LEVEL}) {
          boolean refused = twoLanes && level < VarkaEmitOptions.AVX512_LEVEL;
          for (Expression ts : List.<Expression>of(TS, NTZ)) {
            var options = twoLaneFields().withClockTurns(turns).withUseAVX(level);
            checkFields(ts, zone, options, twoLanes,
                refused && moved && ts == TS && !turns
                    ? VarkaKernelPlan.TWO_LANE_FIXED_ZONE_MINUTE_REASON : null,
                refused ? VarkaKernelPlan.TWO_LANE_FRACTION_REASON : null);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("where the long division keeps its mask, at one long lane or by an explicit form, "
      + "minute and second of either timestamp decline in every zone as divisions, and in none "
      + "as fractions of a turn")
  void fieldsWithTheDivisionsMask() {
    var divisions = twoLaneFields().withClockTurns(false);
    var oneLane = divisions.withChainCapLongBits(Long.SIZE);
    for (var options : List.of(oneLane,
        divisions.withLongDivide(VarkaEmitOptions.LongDivide.CORRECTED))) {
      for (Expression ts : List.<Expression>of(TS, NTZ)) {
        for (String zone : List.of("UTC", "+01:00", "America/Los_Angeles")) {
          checkFields(ts, zone, options, true, VarkaKernelPlan.TWO_LANE_MINUTE_REASON,
              VarkaKernelPlan.TWO_LANE_FRACTION_REASON);
          checkFields(ts, zone, options.withUseAVX(VarkaEmitOptions.AVX512_LEVEL), true, null,
              null);
          checkFields(ts, zone, options.withClockTurns(true), true, null,
              VarkaKernelPlan.TWO_LANE_FRACTION_REASON);
        }
      }
    }
    // The form with no mask by name has none at one lane either.
    checkFields(TS, "UTC", oneLane.withLongDivide(VarkaEmitOptions.LongDivide.HALF_FIRST), true,
        null, VarkaKernelPlan.TWO_LANE_FRACTION_REASON);
  }

  /** The options of the two tests above, each field a configuration may set at its default. */
  private static VarkaEmitOptions twoLaneFields() {
    return VarkaMatrixRuns.BASE.withUseAVX(2).withLongDivide(VarkaEmitOptions.LongDivide.AUTO)
        .withValidityByWidth(true).withLanesOverride(0).withChainCapLongBits(0);
  }

  /** Holds the clock fields of {@code ts} to their reasons, null for a field that fuses. */
  private static void checkFields(Expression ts, String zone, VarkaEmitOptions options,
      boolean twoLanes, String minute, String fraction) {
    var id = Option.apply(zone);
    var columns = CollectionConverters.asScala(List.of(TS, NTZ)).toSeq();
    var expected = new LinkedHashMap<Expression, String>();
    expected.put(new Hour(ts, id), null);
    expected.put(new Minute(ts, id), minute);
    expected.put(new Second(ts, id), minute);
    expected.put(new SecondWithFraction(ts, id), fraction);
    expected.forEach((field, reason) -> {
      Seq<NamedExpression> entry = CollectionConverters.asScala(
          List.of(VarkaSqlResolve.named(field, "o"))).toSeq();
      var declines = VarkaExpressionCompiler.declines(entry, columns, options,
          new VarkaAdmission(Set.of(), twoLanes));
      assertEquals(reason, declines.isEmpty() ? null : declines.get(0).reason(),
          field + ", " + zone + ", " + options.useAVX() + ", " + twoLanes);
    });
  }

  @Test
  @DisplayName("on a host of two long lanes without AVX512DQ time_bucket by a quarter of an hour "
      + "declines in every zone, by the reason of a TIMESTAMP_NTZ, and by seven hours fuses")
  void bucketsAtTwoLanes() {
    for (int avx : new int[] {2, VarkaEmitOptions.AVX512_LEVEL}) {
      for (long width : new long[] {15 * 60_000_000L, 7 * HOUR}) {
        for (String zone : List.of("UTC", "America/Los_Angeles")) {
          Seq<NamedExpression> entry = CollectionConverters.asScala(
              List.of(VarkaSqlResolve.named(bucket(width, TS, 0, zone), "o"))).toSeq();
          var declines = VarkaExpressionCompiler.declines(entry, COLUMNS,
              VarkaMatrixRuns.BASE.withUseAVX(avx), new VarkaAdmission(Set.of(), true));
          assertEquals(avx == 2 && width != 7 * HOUR
              ? VarkaKernelPlan.TWO_LANE_TIME_BUCKET_REASON : null,
              declines.isEmpty() ? null : declines.get(0).reason(), zone + ", " + width);
        }
      }
    }
  }

  @Test
  @DisplayName("an entry that compiled and is left to the row path takes its zone back")
  void demotedEntryLeavesNoZone() {
    // The first entry is demoted after it compiled, as one over the budgets is.
    var entries = List.of(new Hour(TS, Option.apply("Asia/Kathmandu")),
        new Hour(TS, Option.apply("Europe/Paris")));
    var both = compiled(entries, VarkaMatrixRuns.BASE, Set.of());
    assertEquals(List.of("Asia/Kathmandu", "Europe/Paris"), both.zones());
    var second = compiled(entries, VarkaMatrixRuns.BASE.withForceResidualAt(1), Set.of());
    assertEquals(1, second.outputs().size());
    assertEquals(List.of("Europe/Paris"), second.zones());
    // And one that declines half way: its right side reads a STRING, which no lane holds.
    Expression half = new Add(entries.get(0), new Cast(new Cast(entries.get(0),
        DataTypes.StringType, Option.empty(), EvalMode.LEGACY()), DataTypes.IntegerType,
        Option.empty(), EvalMode.LEGACY()));
    assertEquals(List.of("Europe/Paris"),
        compiled(List.of(half, entries.get(1)), VarkaMatrixRuns.BASE, Set.of()).zones());
  }

  @Test
  @DisplayName("a conjunct refused after it compiled takes its zone back")
  void refusedConjunctLeavesNoZone() {
    // On a host of two long lanes a condition over a 64-bit column is refused, once its tree is
    // built, and one over an int is not. The int one stands first and is never null: otherwise it
    // would be left to the row path too, to keep Spark's order around a conjunct that may raise.
    Attribute i = VarkaSqlResolve.column("i", DataTypes.IntegerType);
    Seq<Attribute> columns = CollectionConverters.asScala(List.of(TS, i)).toSeq();
    Expression both = VarkaSqlResolve.parse("i IS NULL AND hour(ts) < 6", columns);
    var wide = VarkaExpressionCompiler.compilePredicate(both, columns, VarkaMatrixRuns.BASE,
        new VarkaAdmission(Set.of(), false)).orElseThrow();
    assertEquals(List.of("America/Los_Angeles"), wide.fused().zones());
    var narrow = VarkaExpressionCompiler.compilePredicate(both, columns, VarkaMatrixRuns.BASE,
        new VarkaAdmission(Set.of(), true)).orElseThrow();
    assertEquals(1, narrow.residualConjuncts().size());
    assertEquals(List.of(), narrow.fused().zones());
  }

  @Test
  @DisplayName("an expression resolved for a test reads America/Los_Angeles on any machine")
  void resolverPinsTheZone() {
    var hour = (Hour) VarkaSqlResolve.parse("hour(ts)", COLUMNS);
    assertEquals(Option.apply("America/Los_Angeles"), hour.timeZoneId());
  }
}
