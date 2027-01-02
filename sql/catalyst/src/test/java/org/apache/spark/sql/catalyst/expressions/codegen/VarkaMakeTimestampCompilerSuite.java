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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.collection.immutable.Seq;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaAdmission;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChrono;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChronoNodes.MakeDate;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFamily;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaReference;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.Resolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaZoneNodes.ToInstant;
import org.apache.spark.sql.internal.SQLConf;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Decimal;

/**
 * The tree that {@link VarkaMakeTimestampCompiler} makes of six fields, and the reason it gives
 * where it makes none. The tree, evaluated by {@link VarkaReference}, is held to Spark's own
 * expression row by row, and the same check fails for a tree with one bound moved.
 */
@VarkaSuite
public final class VarkaMakeTimestampCompilerSuite {

  private static final Seq<Attribute> COLUMNS = CollectionConverters.asScala(List.<Attribute>of(
      VarkaSqlResolve.column("y", DataTypes.IntegerType),
      VarkaSqlResolve.column("mo", DataTypes.IntegerType),
      VarkaSqlResolve.column("dd", DataTypes.IntegerType),
      VarkaSqlResolve.column("h", DataTypes.IntegerType),
      VarkaSqlResolve.column("mi", DataTypes.IntegerType),
      VarkaSqlResolve.column("s", DataTypes.createDecimalType(16, 6)),
      VarkaSqlResolve.column("z", DataTypes.StringType))).toSeq();

  private static final String NTZ = "make_timestamp_ntz(y, mo, dd, h, mi, s)";

  private static final long ROLLED = 60_000_000L;

  /** {@code sql} in ANSI mode, in which the forms without {@code try_} raise. */
  private static Expression parse(String sql) {
    SQLConf conf = SQLConf.get().clone();
    conf.setConfString(SQLConf.ANSI_ENABLED().key(), "true");
    return SQLConf.withExistingConf(conf, () -> VarkaSqlResolve.parse(sql, COLUMNS));
  }

  private static Seq<NamedExpression> entry(Expression e) {
    return CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "o"))).toSeq();
  }

  /** The kernel of {@code sql}, on a host of more than two 64-bit lanes whatever this one is. */
  private static CompiledVarkaProjection compiled(String sql) {
    return VarkaExpressionCompiler.compilePartial(entry(parse(sql)), COLUMNS, VarkaMatrixRuns.BASE,
        new VarkaAdmission(Set.of(), false)).map(PartialVarkaProjection::fused)
        .orElseThrow(() -> new AssertionError(sql + " does not fuse"));
  }

  /** The reason {@code sql} declines with, or null, on a host of two 64-bit lanes or not. */
  private static String reason(String sql, Set<VarkaFamily> off, boolean twoLanes) {
    var declines = VarkaExpressionCompiler.declines(
        entry(parse(sql)), COLUMNS, VarkaMatrixRuns.BASE, new VarkaAdmission(off, twoLanes));
    return declines.isEmpty() ? null : declines.get(0).reason();
  }

  private static IntArith wrapping(IntOp op, VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(op, Overflow.WRAP, a, b);
  }

  private static LiteralSlot slot(int index) {
    return new LiteralSlot(index, LaneType.LONG);
  }

  /** The tree of six columns. */
  private static VarkaVectorIR sixColumns(boolean failOnError) {
    Overflow wrong = failOnError ? Overflow.FAIL : Overflow.NULL;
    var date = new MakeDate(new ColumnRef(0, LaneType.INT), new ColumnRef(1, LaneType.INT),
        new ColumnRef(2, LaneType.INT), failOnError);
    var minutes = wrapping(IntOp.ADD,
        wrapping(IntOp.MUL, new GuardedRange(new ColumnRef(3, LaneType.INT), 0, 23, wrong),
            new LiteralSlot(0, LaneType.INT)),
        new GuardedRange(new ColumnRef(4, LaneType.INT), 0, 59, wrong));
    return wrapping(IntOp.ADD,
        wrapping(IntOp.ADD, wrapping(IntOp.MUL, new WidenLane(date), slot(0)),
            wrapping(IntOp.MUL, new WidenLane(minutes), slot(1))),
        new GuardedRange(new DecimalColumn(5, LaneType.LONG, 16), 0, ROLLED, wrong));
  }

  @Test
  @DisplayName("make_timestamp_ntz of six columns is their date's midnight, the minute of the day "
      + "and the seconds, each field held to its range")
  void sixColumnsMakeOneTree() {
    Map.of(NTZ, true, "try_" + NTZ, false).forEach((sql, failOnError) -> {
      var kernel = compiled(sql);
      assertEquals(List.of(sixColumns(failOnError)), kernel.outputs(), sql);
      assertEquals(List.of(60), kernel.literals(), sql);
      assertEquals(List.of(86_400_000_000L, 60_000_000L), kernel.longLiterals(), sql);
      assertEquals(List.of(VarkaFamily.TIME), kernel.families(), sql);
      assertEquals(List.of(), kernel.zones(), sql);
    });
    assertEquals(VarkaFamily.TIME.offReason(), reason(NTZ, Set.of(VarkaFamily.TIME), false));
    assertEquals(null, reason(NTZ, Set.of(VarkaFamily.ZONE), false));
  }

  @Test
  @DisplayName("literal fields add one literal to the kernel and take no check")
  void literalFieldsAreOneLiteral() {
    var noon = compiled("make_timestamp_ntz(y, mo, dd, 12, 30, 1.5)");
    var date = new MakeDate(new ColumnRef(0, LaneType.INT), new ColumnRef(1, LaneType.INT),
        new ColumnRef(2, LaneType.INT), true);
    assertEquals(List.of(wrapping(IntOp.ADD,
        wrapping(IntOp.MUL, new WidenLane(date), slot(0)), slot(1))), noon.outputs());
    assertEquals(List.of(86_400_000_000L, 45_001_500_000L), noon.longLiterals());
    var hour = compiled("make_timestamp_ntz(1970, 1, 2, h, 1, 60)");
    assertEquals(List.of(wrapping(IntOp.ADD, wrapping(IntOp.MUL,
        new WidenLane(new GuardedRange(new ColumnRef(0, LaneType.INT), 0, 23)), slot(0)),
        slot(1))), hour.outputs());
    assertEquals(List.of(3_600_000_000L, 86_520_000_000L), hour.longLiterals());
  }

  @Test
  @DisplayName("a literal field that makes every row wrong, and a host of two long lanes, decline "
      + "by name")
  void declinesByName() {
    var want = new LinkedHashMap<String, String>();
    for (String fields : List.of("y, 13, dd, h, mi, s", "y, mo, 0, h, mi, s",
        "y, mo, dd, 24, mi, s", "y, mo, dd, h, -1, s", "y, mo, dd, h, mi, 60.000001",
        "y, mo, dd, h, mi, -1", "2021, 2, 29, h, mi, s", "33134, mo, dd, h, mi, s",
        "-12800, mo, dd, h, mi, s")) {
      want.put(fields, VarkaMakeTimestampCompiler.LITERAL_FIELD_REASON);
    }
    for (String fields : List.of("y, mo, dd, h, mi, s", "y, mo, dd, h, mi, 60",
        "2020, 2, 29, h, mi, s", "33133, mo, dd, h, mi, s", "-12799, 12, 31, 23, 59, s",
        "y, mo, dd, h, mi, mo")) {
      want.put(fields, null);
    }
    want.forEach((fields, reason) -> {
      for (String name : List.of("make_timestamp_ntz", "try_make_timestamp_ntz")) {
        String sql = name + "(" + fields + ")";
        assertEquals(reason, reason(sql, Set.of(), false), sql);
        assertEquals(VarkaKernelPlan.TWO_LANE_FIELDS_MAKE_REASON, reason(sql, Set.of(), true),
            sql);
      }
    });
  }

  /** What a row gives: a value, a null, or an error of the row or of its batch. */
  private sealed interface Answer {
    record Value(long micros) implements Answer { }

    record Null() implements Answer { }

    record Raise() implements Answer { }
  }

  private static Answer spark(Expression bound, long[] f) {
    var row = new GenericInternalRow(new Object[] {(int) f[0], (int) f[1], (int) f[2],
        (int) f[3], (int) f[4], Decimal.createUnsafe(f[5], 16, 6), null});
    try {
      Object value = bound.eval(row);
      return value == null ? new Answer.Null() : new Answer.Value((Long) value);
    } catch (DateTimeException | ArithmeticException e) {
      return new Answer.Raise();
    }
  }

  /** What the kernel of {@code tree} gives, {@link Answer.Raise} where it declines the batch. */
  private static Answer kernel(VarkaVectorIR tree, long[] f, int[] ints, long[] longs) {
    var isNull = new boolean[f.length];
    if (fails(tree, f, isNull, ints, longs)) {
      return new Answer.Raise();
    }
    OptionalLong value = VarkaReference.mixedValue(tree, f, isNull, ints, longs);
    return value.isPresent() ? new Answer.Value(value.getAsLong()) : new Answer.Null();
  }

  /** Whether a node of {@code tree} that fails its batch meets a live value it fails on. */
  private static boolean fails(
      VarkaVectorIR tree, long[] f, boolean[] isNull, int[] ints, long[] longs) {
    boolean failed = switch (tree) {
      case GuardedRange g when g.mode() == Overflow.FAIL -> {
        OptionalLong v = VarkaReference.mixedValue(g.child(), f, isNull, ints, longs);
        yield v.isPresent() && (v.getAsLong() < g.lo() || v.getAsLong() > g.hi());
      }
      case MakeDate m -> isYearPast(f) || m.failOnError() && !isDate(f);
      default -> false;
    };
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(tree)) {
      failed |= fails(child, f, isNull, ints, longs);
    }
    return failed;
  }

  private static boolean isYearPast(long[] f) {
    return f[0] < VarkaChrono.MAKE_DATE_MIN_YEAR || f[0] > VarkaChrono.MAKE_DATE_MAX_YEAR;
  }

  private static boolean isDate(long[] f) {
    try {
      LocalDate.of((int) f[0], (int) f[1], (int) f[2]);
      return true;
    } catch (DateTimeException e) {
      return false;
    }
  }

  private static List<long[]> rows() {
    var rows = new ArrayList<long[]>();
    // Seconds whose whole part is 60 in an int's low 32 bits, and those past an int.
    for (long s : new long[] {0, 1, 59_999_999, ROLLED, ROLLED + 1, 61_000_000, -1,
        4_294_967_356_000_000L, 2_147_483_647_000_000L, 2_147_483_648_000_000L,
        9_999_999_999_999_999L}) {
      rows.add(new long[] {2019, 12, 31, 23, 59, s});
      rows.add(new long[] {2020, 2, 29, 0, 0, s});
      rows.add(new long[] {2019, 2, 29, 0, 0, s});
    }
    rows.addAll(List.of(new long[] {2021, 13, 1, 0, 0, 0}, new long[] {2021, 0, 1, 0, 0, 0},
        new long[] {2021, 4, 31, 0, 0, 0}, new long[] {2021, 1, 0, 0, 0, 0},
        new long[] {2021, 1, 1, 24, 0, 0}, new long[] {2021, 1, 1, -1, 0, 0},
        new long[] {2021, 1, 1, 0, 60, 0}, new long[] {2021, 1, 1, 0, -1, 0},
        new long[] {1, 1, 1, 0, 0, 0}, new long[] {0, 1, 1, 0, 0, 0},
        new long[] {-1, 12, 31, 23, 59, ROLLED}));
    for (int year : new int[] {VarkaChrono.MAKE_DATE_MIN_YEAR, VarkaChrono.MAKE_DATE_MAX_YEAR,
        294_247, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
      for (int by = -1; by <= 1; by++) {
        rows.add(new long[] {year + by, 1, 1, 0, 0, 0});
        rows.add(new long[] {year + by, 12, 31, 23, 59, ROLLED});
      }
    }
    var random = new Random(670L);
    for (int i = 0; i < 4000; i++) {
      long s = random.nextInt(8) == 0 ? ROLLED : random.nextLong(-1_000_000L, 61_000_001L);
      rows.add(new long[] {random.nextInt(-3000, 12_001), random.nextInt(0, 14),
          random.nextInt(0, 33), random.nextInt(-1, 25), random.nextInt(-1, 61), s});
    }
    return rows;
  }

  /** The rows on which {@code tree} and Spark's {@code sql} differ, one line each. */
  private static List<String> differences(
      String sql, CompiledVarkaProjection kernel, VarkaVectorIR tree) {
    int[] ints = kernel.literals().stream().mapToInt(Integer::intValue).toArray();
    long[] longs = kernel.longLiterals().stream().mapToLong(Long::longValue).toArray();
    Expression bound = VarkaSqlResolve.bind(parse(sql), COLUMNS);
    var out = new ArrayList<String>();
    for (long[] f : rows()) {
      Answer want = spark(bound, f);
      Answer got = kernel(tree, f, ints, longs);
      // A year that is Spark's and no kernel's is the row engine's to answer.
      if (!got.equals(want) && !(got instanceof Answer.Raise && isYearPast(f))) {
        out.add(sql + " of " + Arrays.toString(f) + ": " + got + ", Spark " + want);
      }
    }
    return out;
  }

  /** {@code tree} with each guard to {@code [0, hi]} replaced by what {@code by} makes of it. */
  private static VarkaVectorIR planted(
      VarkaVectorIR tree, long hi, UnaryOperator<GuardedRange> by) {
    var children = Arrays.stream(VarkaVectorIR.childrenOf(tree)).map(c -> planted(c, hi, by))
        .toArray(VarkaVectorIR[]::new);
    var rebuilt = children.length == 0 ? tree : VarkaVectorIR.withChildren(tree, children);
    return rebuilt instanceof GuardedRange g && g.hi() == hi ? by.apply(g) : rebuilt;
  }

  @Test
  @DisplayName("the kernel's answer is Spark's in both modes, its batch declines where Spark "
      + "raises, and a tree with one bound or one mode changed is caught")
  void answersAreSparks() {
    for (String sql : List.of(NTZ, "try_" + NTZ)) {
      var kernel = compiled(sql);
      var tree = kernel.outputs().getFirst();
      var found = differences(sql, kernel, tree);
      assertEquals(List.of(), found.subList(0, Math.min(20, found.size())));
      for (long hi : new long[] {23, 59, ROLLED}) {
        for (long[] moved : new long[][] {{-1, 0}, {1, 0}, {0, -1}, {0, 1}}) {
          var wrong = planted(tree, hi, g ->
              new GuardedRange(g.child(), g.lo() + moved[0], g.hi() + moved[1], g.mode()));
          assertFalse(differences(sql, kernel, wrong).isEmpty(),
              sql + ": the bounds of " + hi + " moved by " + Arrays.toString(moved));
        }
        var other = planted(tree, hi, g -> new GuardedRange(g.child(), g.lo(), g.hi(),
            g.mode() == Overflow.FAIL ? Overflow.NULL : Overflow.FAIL));
        assertFalse(differences(sql, kernel, other).isEmpty(), sql + ": the mode of " + hi);
      }
    }
  }

  @Test
  @DisplayName("no sum or product of the kernel leaves its lane at the ends of its years, so none "
      + "is checked")
  void nothingOverflowsInsideTheYears() {
    long first = LocalDate.of(VarkaChrono.MAKE_DATE_MIN_YEAR, 1, 1).toEpochDay();
    long last = LocalDate.of(VarkaChrono.MAKE_DATE_MAX_YEAR, 12, 31).toEpochDay();
    long day = 86_400_000_000L;
    assertTrue(Math.multiplyExact(first, day) < 0);
    assertTrue(Math.addExact(Math.multiplyExact(last, day), day) > 0);
  }

  private static final String FIELDS = "(y, mo, dd, h, mi, s";

  @Test
  @DisplayName("a TIMESTAMP form is the earlier instant of the local time of make_timestamp_ntz, "
      + "in the session's zone or in the literal one, and that time itself under UTC")
  void zonedFormsAreTheInstant() {
    Map.of("make_timestamp", true, "make_timestamp_ltz", true, "try_make_timestamp", false,
        "try_make_timestamp_ltz", false).forEach((name, failOnError) -> {
          var local = sixColumns(failOnError);
          var instant = List.of(new ToInstant(local, 0, Resolve.EARLIER));
          var session = compiled(name + FIELDS + ")");
          assertEquals(instant, session.outputs(), name);
          assertEquals(List.of("America/Los_Angeles"), session.zones(), name);
          assertEquals(List.of(VarkaFamily.ZONE), session.families(), name);
          var given = compiled(name + FIELDS + ", 'Asia/Kathmandu')");
          assertEquals(instant, given.outputs(), name);
          assertEquals(List.of("Asia/Kathmandu"), given.zones(), name);
          var utc = compiled(name + FIELDS + ", 'UTC')");
          assertEquals(List.of(local), utc.outputs(), name);
          assertEquals(List.of(), utc.zones(), name);
          var fixed = compiled(name + FIELDS + ", '+01:00')");
          assertEquals(List.of(), fixed.zones(), name);
          assertEquals(List.of(86_400_000_000L, 60_000_000L, -3_600_000_000L),
              fixed.longLiterals(), name);
        });
    // Every mix of literal and column fields has a range, which the zone's node asks for.
    for (String fields : List.of("2021, mo, 1, 0, 0, 0", "y, 1, 1, h, 0, s", "2021, 6, 1, h, mi, 0",
        "2021, 6, 1, 0, 0, s", "2021, 6, 1, 12, mi, 60")) {
      compiled("make_timestamp(" + fields + ")");
    }
    String call = "make_timestamp" + FIELDS + ")";
    assertEquals(VarkaFamily.ZONE.offReason(), reason(call, Set.of(VarkaFamily.ZONE), false));
    assertEquals(null, reason(call, Set.of(VarkaFamily.TIME), false));
  }

  @Test
  @DisplayName("a TIMESTAMP form of a zone column, a null zone, an id of no zone or a wrong "
      + "literal field, and on a host of two long lanes, declines by name")
  void zonedDeclinesByName() {
    var want = Map.of(
        "make_timestamp" + FIELDS + ", z)", VarkaZoneCompiler.ZONE_COLUMN_REASON,
        "try_make_timestamp" + FIELDS + ", CAST(NULL AS STRING))",
        VarkaZoneCompiler.NULL_ZONE_REASON,
        "make_timestamp_ltz" + FIELDS + ", 'Nowhere/Land')",
        VarkaZoneCompiler.unresolvedReason("Nowhere/Land"),
        "try_make_timestamp_ltz(y, 13, dd, h, mi, s)",
        VarkaMakeTimestampCompiler.LITERAL_FIELD_REASON);
    want.forEach((sql, reason) -> assertEquals(reason, reason(sql, Set.of(), false), sql));
    for (String zone : List.of("UTC", "+01:00", "America/Los_Angeles")) {
      String sql = "make_timestamp" + FIELDS + ", '" + zone + "')";
      assertEquals(VarkaKernelPlan.TWO_LANE_FIELDS_MAKE_REASON, reason(sql, Set.of(), true), sql);
    }
  }
}
