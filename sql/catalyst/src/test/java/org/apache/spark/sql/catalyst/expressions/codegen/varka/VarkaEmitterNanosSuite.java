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

package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Murmur3Hash;
import org.apache.spark.sql.catalyst.expressions.Murmur3HashFunction;
import org.apache.spark.sql.catalyst.expressions.SecondWithFractionNanos;
import org.apache.spark.sql.catalyst.expressions.XxHash64;
import org.apache.spark.sql.catalyst.expressions.XxHash64Function;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.NullSafeEqual;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WidenDecimal;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHashNodes.HashStep;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.util.DateTimeUtils;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.TimestampNTZNanosType;
import org.apache.spark.unsafe.types.TimestampNanosVal;

/**
 * The comparisons of {@link NanosWords} over the two words of a nanosecond timestamp, a long
 * column and a short one: every ordered pair of the values below, at two, four and eight long
 * lanes, against {@code TimestampNanosVal}'s own order and equality, and {@code extract(SECOND)}
 * and the hashes against Spark's. In a JVM of its own, for the several species.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterNanosSuite {

  private static final int[] WIDTHS = {2, 4, 8};

  private static final DataType NTZ9 = new TimestampNTZNanosType(9);

  // The words of x are columns 0 and 1, those of y columns 2 and 3.
  private static final VarkaVectorIR X = new ColumnRef(0, LaneType.LONG);
  private static final VarkaVectorIR XN =
      new WidenLane(new ColumnRef(1, LaneType.SHORT), LaneType.LONG);
  private static final VarkaVectorIR Y = new ColumnRef(2, LaneType.LONG);
  private static final VarkaVectorIR YN =
      new WidenLane(new ColumnRef(3, LaneType.SHORT), LaneType.LONG);

  /** Both ends of a long, each side of the epoch, and a value of 2021; each second word's ends. */
  private static List<TimestampNanosVal> values() {
    var values = new ArrayList<TimestampNanosVal>();
    for (long micros : new long[] {Long.MIN_VALUE, Long.MIN_VALUE + 1, -1L, 0L, 1L,
        1615716000000000L, Long.MAX_VALUE - 1, Long.MAX_VALUE}) {
      for (int nanos : new int[] {0, 1, 999}) {
        values.add(TimestampNanosVal.fromParts(micros, (short) nanos));
      }
    }
    return values;
  }

  /** Every ordered pair of {@link #values}, as a row of the four columns. */
  private static List<long[]> pairs() {
    var rows = new ArrayList<long[]>();
    for (TimestampNanosVal x : values()) {
      for (TimestampNanosVal y : values()) {
        rows.add(new long[] {x.epochMicros, x.nanosWithinMicro, y.epochMicros,
            y.nanosWithinMicro});
      }
    }
    return rows;
  }

  private static TimestampNanosVal value(long[] row, int first) {
    return TimestampNanosVal.fromParts(row[first], (short) row[first + 1]);
  }

  /** {@code x op y} by the values' own order. */
  private static boolean ordered(CompareOp op, long[] row) {
    int order = value(row, 0).compareTo(value(row, 2));
    return switch (op) {
      case LT -> order < 0;
      case LE -> order <= 0;
      case GT -> order > 0;
      case GE -> order >= 0;
      case EQ -> order == 0;
      case ULT, ULE, UGT, UGE, IEEE_EQ, IEEE_LT, IEEE_LE ->
          throw new IllegalArgumentException("no comparison of two timestamps: " + op);
    };
  }

  private static Cond compare(CompareOp op) {
    return NanosWords.compare(op, X, XN, Y, YN);
  }

  /** The null patterns of a batch: the rows where {@code x} is null, and where {@code y} is. */
  private record Nulls(String name, IntPredicate x, IntPredicate y) {
    boolean at(int column, int row) {
      return (column < 2 ? x : y).test(row);
    }
  }

  private static final List<Nulls> NULLS = List.of(
      new Nulls("no null", i -> false, i -> false),
      new Nulls("nulls on one side", i -> i % 3 == 1, i -> false),
      new Nulls("nulls on both sides", i -> i % 3 == 1, i -> i % 5 < 2),
      new Nulls("all null on one side", i -> false, i -> true));

  private static VarkaKernelChecks.LongBatch batch(List<long[]> rows, int length, Nulls pattern) {
    int columns = rows.getFirst().length;
    var nulls = new boolean[columns][length];
    var data = new long[columns][length];
    for (int c = 0; c < columns; c++) {
      for (int i = 0; i < length; i++) {
        nulls[c][i] = pattern.at(c, i);
        data[c][i] = rows.get(i)[c];
      }
    }
    return new VarkaKernelChecks.LongBatch(length, nulls, data, false);
  }

  /** The values' own answers for {@code ops}, and {@code <=>} for the output after them. */
  private static VarkaKernelChecks.SparkAnswers spark(List<CompareOp> ops) {
    return new VarkaKernelChecks.SparkAnswers() {
      @Override public VarkaKernelChecks.Answer answer(int output, long[] row, boolean[] isNull) {
        boolean safe = output == ops.size();
        if (isNull[0] || isNull[2]) {
          return safe ? answer(isNull[0] && isNull[2]) : new VarkaKernelChecks.Answer.Null();
        }
        return answer(ordered(safe ? CompareOp.EQ : ops.get(output), row));
      }

      private VarkaKernelChecks.Answer answer(boolean v) {
        return new VarkaKernelChecks.Answer.Value(v ? 1L : 0L);
      }

      @Override public String sql(int output) {
        return output == ops.size() ? "x <=> y" : "x " + ops.get(output) + " y";
      }
    };
  }

  private static void check(String name, List<VarkaVectorIR> roots,
      VarkaKernelChecks.SparkAnswers spark) {
    var rows = pairs();
    for (int lanes : WIDTHS) {
      // The load of the short word names its species by the lane count, so the count is kept.
      var options = VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(lanes);
      var emitted = VarkaEmitterFixtures.emit(roots, 4, 0, options);
      for (int length : new int[] {1, 7, 65, rows.size()}) {
        for (Nulls pattern : NULLS) {
          VarkaKernelChecks.runAndCompareMixed(name + " at " + lanes + " long lanes, length "
              + length + ", " + pattern.name(), emitted.className(), emitted.bytes(), roots, 4,
              new int[0], new long[0], batch(rows, length, pattern), false, spark);
        }
      }
    }
  }

  @Test
  @DisplayName("each comparison as a filter's selection orders every pair as Spark's value does")
  void selections() {
    for (CompareOp op : CompareOp.signed()) {
      check("x " + op + " y", List.of(compare(op)), spark(List.of(op)));
    }
    check("x <=> y", List.of(NanosWords.nullSafeEqual(X, XN, Y, YN)), spark(List.of()));
  }

  @Test
  @DisplayName("the comparisons as BOOLEAN outputs are null where an operand is, and <=> never")
  void outputs() {
    var roots = new ArrayList<VarkaVectorIR>();
    for (CompareOp op : CompareOp.signed()) {
      roots.add(new BoolOutput(compare(op)));
    }
    roots.add(new BoolOutput(NanosWords.nullSafeEqual(X, XN, Y, YN)));
    check("every comparison", roots, spark(CompareOp.signed()));
  }

  /** The pairs on which {@code cond} differs from {@code x op y}. */
  private static long wrong(Cond cond, CompareOp op) {
    return pairs().stream().filter(row -> VarkaReference.mixedCond(cond, row, new boolean[4],
        new int[0], new long[0]) != VarkaReference.Truth.of(ordered(op, row))).count();
  }

  @Test
  @DisplayName("the pairs tell a wrong comparison: a first word's equality or strictness dropped")
  void plantedFaults() {
    for (CompareOp op : CompareOp.signed()) {
      assertEquals(0L, wrong(compare(op), op), op.toString());
    }
    var less = new Compare(CompareOp.LT, X, Y);
    var same = new Compare(CompareOp.EQ, X, Y);
    var lessNanos = new Compare(CompareOp.LT, XN, YN);
    Map<Cond, CompareOp> faults = new LinkedHashMap<>();
    faults.put(new Or(less, lessNanos), CompareOp.LT);
    faults.put(new Or(new Compare(CompareOp.LE, X, Y), new And(same, lessNanos)), CompareOp.LT);
    faults.put(less, CompareOp.LT);
    faults.put(same, CompareOp.EQ);
    faults.put(new NullSafeEqual(X, Y), CompareOp.EQ);
    faults.forEach((cond, op) -> assertTrue(wrong(cond, op) > 0, cond.toString()));
  }

  /** The ends of minutes on each side of the epoch and at the ends of the type's years. */
  private static List<long[]> minuteEnds() {
    var rows = new ArrayList<long[]>();
    for (long minute : new long[] {-1_035_593_280L, -1441L, -1440L, -1L, 0L, 1L, 26_928_599L,
        4_223_371_679L}) {
      for (long micros : new long[] {0L, 1L, 59_999_999L}) {
        for (long nanos : new long[] {0L, 1L, 999L}) {
          rows.add(new long[] {minute * 60_000_000L + micros, nanos});
        }
      }
    }
    return rows;
  }

  /** The unscaled value of Spark's {@code extract(SECOND)} of a value on a local clock. */
  private static long sparkSeconds(long[] row) {
    return DateTimeUtils.getSecondsWithFractionNanos(value(row, 0), ZoneOffset.UTC)
        .toUnscaledLong();
  }

  /** The kernel's {@code extract(SECOND)} of a {@code TIMESTAMP_NTZ(9)} column. */
  static CompiledVarkaProjection seconds(VarkaEmitOptions options) {
    var column = VarkaSqlResolve.column("t", NTZ9);
    return compiled(new SecondWithFractionNanos(column, Option.apply("UTC")), options, column);
  }

  private static CompiledVarkaProjection compiled(
      Expression entry, VarkaEmitOptions options, Attribute... columns) {
    return VarkaExpressionCompiler.compile(
        CollectionConverters.asScala(List.of(VarkaSqlResolve.named(entry, "o"))).toSeq(),
        CollectionConverters.asScala(List.of(columns)).toSeq(), options).orElseThrow();
  }

  @Test
  @DisplayName("extract(SECOND) is Spark's at the ends of a minute, before 1970 and after")
  void seconds() {
    var spark = new VarkaKernelChecks.SparkAnswers() {
      @Override public VarkaKernelChecks.Answer answer(int output, long[] row, boolean[] isNull) {
        return isNull[0] ? new VarkaKernelChecks.Answer.Null()
            : new VarkaKernelChecks.Answer.Value(sparkSeconds(row));
      }

      @Override public String sql(int output) {
        return "extract(SECOND FROM x)";
      }
    };
    var rows = minuteEnds();
    for (int lanes : WIDTHS) {
      var options = VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(lanes);
      var plan = seconds(options);
      var emitted = VarkaEmitterFixtures.emit(
          plan.outputs(), 2, plan.longLiterals().size(), options);
      // The last two lengths leave rows past the last whole group at every width.
      for (int length : new int[] {1, rows.size(), rows.size() - 1, 7}) {
        for (Nulls pattern : NULLS.subList(0, 2)) {
          VarkaKernelChecks.runAndCompareMixed("extract(SECOND) at " + lanes + " long lanes, "
              + "length " + length + ", " + pattern.name(), emitted.className(), emitted.bytes(),
              plan.outputs(), 2, new int[0], longs(plan), batch(rows, length, pattern), false,
              spark);
        }
      }
    }
  }

  static long[] longs(CompiledVarkaProjection plan) {
    return plan.longLiterals().stream().mapToLong(Long::longValue).toArray();
  }

  static int[] ints(CompiledVarkaProjection plan) {
    return plan.literals().stream().mapToInt(Integer::intValue).toArray();
  }

  @Test
  @DisplayName("the ends of a minute tell the second word added before the multiplication")
  void plantedSeconds() {
    var plan = seconds(VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(4));
    var right = ((WidenDecimal) plan.outputs().getFirst()).child();
    var sum = (IntArith) right;
    var product = (IntArith) sum.left();
    var fault = new IntArith(IntOp.MUL, Overflow.WRAP,
        new IntArith(IntOp.ADD, Overflow.WRAP, product.left(), sum.right()), product.right());
    assertEquals(0L, wrongSeconds(right, plan));
    assertTrue(wrongSeconds(fault, plan) > 0);
  }

  private static long wrongSeconds(VarkaVectorIR tree, CompiledVarkaProjection plan) {
    return minuteEnds().stream().filter(row -> VarkaReference.mixedValue(tree, row, new boolean[2],
        new int[0], longs(plan)).getAsLong() != sparkSeconds(row)).count();
  }

  /** {@code hash(x, y, x)} or {@code xxhash64(x, y, x)}, of {@code x} alone where {@code one}. */
  static CompiledVarkaProjection hash(boolean xxh64, boolean one, VarkaEmitOptions options) {
    var x = VarkaSqlResolve.column("x", NTZ9);
    var y = VarkaSqlResolve.column("y", NTZ9);
    var children = CollectionConverters.asScala(
        one ? List.<Expression>of(x) : List.<Expression>of(x, y, x)).toSeq();
    return compiled(xxh64 ? new XxHash64(children, 42L) : new Murmur3Hash(children, 42), options,
        x, y);
  }

  /** Spark's own fold of the hash over {@code values}, a null left out. */
  private static long sparkHash(boolean xxh64, List<TimestampNanosVal> values) {
    long h = 42L;
    for (TimestampNanosVal v : values) {
      h = xxh64 ? XxHash64Function.hash(v, NTZ9, h, false, false)
          : (int) Murmur3HashFunction.hash(v, NTZ9, (int) h, false, false);
    }
    return h;
  }

  /** {@link #sparkHash} of a row of {@link #pairs}, of {@code x} alone where {@code one}. */
  private static long sparkHash(boolean xxh64, boolean one, long[] row, boolean[] isNull) {
    var of = new ArrayList<TimestampNanosVal>();
    for (int first : one ? new int[] {0} : new int[] {0, 2, 0}) {
      if (!isNull[first]) {
        of.add(value(row, first));
      }
    }
    return sparkHash(xxh64, of);
  }

  @Test
  @DisplayName("both hashes are Spark's, of one value and of three, and a null is skipped")
  void hashes() {
    var rows = pairs();
    for (boolean xxh64 : List.of(false, true)) {
      for (boolean one : List.of(true, false)) {
        var spark = new VarkaKernelChecks.SparkAnswers() {
          @Override public VarkaKernelChecks.Answer answer(
              int output, long[] row, boolean[] isNull) {
            return new VarkaKernelChecks.Answer.Value(sparkHash(xxh64, one, row, isNull));
          }

          @Override public String sql(int output) {
            return (xxh64 ? "xxhash64" : "hash") + (one ? "(x)" : "(x, y, x)");
          }
        };
        for (int lanes : WIDTHS) {
          var options = VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(lanes);
          var plan = hash(xxh64, one, options);
          int inputs = one ? 2 : 4;
          var emitted = VarkaEmitterFixtures.emit(plan.outputs(), inputs,
              Math.max(plan.literals().size(), plan.longLiterals().size()), options);
          for (Nulls pattern : NULLS) {
            var all = batch(rows, rows.size(), pattern);
            var read = new VarkaKernelChecks.LongBatch(rows.size(),
                Arrays.copyOf(all.nulls(), inputs), Arrays.copyOf(all.data(), inputs), false);
            VarkaKernelChecks.runAndCompareMixed(spark.sql(0) + " at " + lanes + " long lanes, "
                + pattern.name(), emitted.className(), emitted.bytes(), plan.outputs(), inputs,
                ints(plan), longs(plan), read, false, spark);
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the pairs tell a hash of the words in the other order")
  void plantedHash() {
    for (boolean xxh64 : List.of(false, true)) {
      var plan = hash(xxh64, true,
          VarkaMatrixRuns.BASE.withValidityByWidth(true).withLanesOverride(4));
      // The step of the nanoseconds is the last, over the microseconds' one step under XXH64 and
      // two under Murmur3.
      var nanos = (HashStep) plan.outputs().getFirst();
      var high = (HashStep) nanos.seed();
      VarkaVectorIR fault;
      if (xxh64) {
        fault = new HashStep(high.mix(), new HashStep(nanos.mix(), high.seed(), nanos.word()),
            high.word());
      } else {
        var low = (HashStep) high.seed();
        fault = new HashStep(high.mix(), new HashStep(low.mix(),
            new HashStep(nanos.mix(), low.seed(), nanos.word()), low.word()), high.word());
      }
      assertEquals(0L, wrongHashes(xxh64, nanos, plan));
      assertTrue(wrongHashes(xxh64, fault, plan) > 0);
    }
  }

  /** The pairs on which {@code tree}, of {@code plan}'s literals, is not Spark's hash of x. */
  private static long wrongHashes(boolean xxh64, VarkaVectorIR tree, CompiledVarkaProjection plan) {
    return pairs().stream().filter(row -> VarkaReference.mixedValue(tree, row, new boolean[4],
        ints(plan), longs(plan)).getAsLong() != sparkHash(xxh64, true, row, new boolean[4]))
        .count();
  }

  @Test
  @DisplayName("an unsigned or a bare IEEE comparison of two values is refused")
  void otherComparisons() {
    for (CompareOp op : CompareOp.values()) {
      if (!CompareOp.signed().contains(op)) {
        assertThrows(IllegalArgumentException.class, () -> compare(op), op.toString());
      }
    }
  }
}
