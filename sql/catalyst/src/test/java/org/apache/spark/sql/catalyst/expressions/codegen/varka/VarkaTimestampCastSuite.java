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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Enumeration;
import scala.Option;
import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecline;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.LongBatch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelChecks.SparkAnswers;
import org.apache.spark.sql.catalyst.util.DateTimeConstants;
import org.apache.spark.sql.types.DataType;
import org.apache.spark.sql.types.DataTypes;

/**
 * The casts of a {@code TIMESTAMP} that read no time zone, at their edges (row 669 of
 * `m9/PLAN.md`): to {@code BIGINT}, {@code INT}, {@code SMALLINT} and {@code TINYINT}, to and
 * from {@code DOUBLE} and {@code FLOAT}, and to {@code BOOLEAN} and a {@code DECIMAL} of 18 digits
 * or fewer. Each of the first four is the whole seconds since the
 * epoch, rounded down, and a target that cannot hold them raises under ANSI and is null under
 * LEGACY and TRY. Every kernel's rows are held to {@link VarkaSparkOracle}, Spark's own
 * {@code Cast.eval}, dense and with nulls, on both narrow arms and at two and eight long lanes
 * as well as the default; the floating casts at two, four and eight lanes of both conversion
 * levels.
 *
 * <p>In its own JVM: a cast to a narrower type runs a kernel of two lanes, whose narrow species is
 * the long species' lane count.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaTimestampCastSuite {

  private static final long SECOND = DateTimeConstants.MICROS_PER_SECOND;

  private static final AtomicInteger CLASS_COUNTER = new AtomicInteger();

  private static final Attribute TS = VarkaSqlResolve.column("ts", DataTypes.TimestampType);

  /** A target, with the seconds it holds. */
  private record Target(DataType type, long min, long max) {}

  private static final Target BIGINT =
      new Target(DataTypes.LongType, Long.MIN_VALUE, Long.MAX_VALUE);

  private static final List<Target> NARROWER = List.of(
      new Target(DataTypes.IntegerType, Integer.MIN_VALUE, Integer.MAX_VALUE),
      new Target(DataTypes.ShortType, Short.MIN_VALUE, Short.MAX_VALUE),
      new Target(DataTypes.ByteType, Byte.MIN_VALUE, Byte.MAX_VALUE));

  private static final List<Enumeration.Value> MODES =
      List.of(EvalMode.LEGACY(), EvalMode.ANSI(), EvalMode.TRY());

  /** The options each cast runs at: both narrow arms at the default, 128 and 512 bits. */
  private static List<VarkaEmitOptions> arms() {
    var out = new ArrayList<VarkaEmitOptions>();
    for (int lanes : new int[] {0, 2, 8}) {
      for (boolean narrow : new boolean[] {true, false}) {
        var arm = VarkaMatrixRuns.BASE.toBuilder().narrowLanes(narrow);
        out.add((lanes == 0 ? arm : arm.lanesOverride(lanes)).build());
      }
    }
    return out;
  }

  /** {@code v} and its neighbours, but those past an end of the long range. */
  private static void around(long v, TreeSet<Long> out) {
    for (long delta = -2; delta <= 2; delta++) {
      if (delta < 0 ? v >= Long.MIN_VALUE - delta : v <= Long.MAX_VALUE - delta) {
        out.add(v + delta);
      }
    }
  }

  /**
   * The counts the division is cut at: zero, the long range's ends, the seconds on both sides of
   * the epoch and beside both ends, the counts where the high half steps ({@code 2^38}) at its
   * least, middle and greatest, each power of two, and a spread of every magnitude.
   */
  private static long[] counts() {
    var out = new TreeSet<Long>();
    for (long v : new long[] {0, Long.MIN_VALUE, Long.MAX_VALUE, Long.MAX_VALUE / SECOND * SECOND,
        Long.MIN_VALUE / SECOND * SECOND, -62135596800000000L, 253402300799999999L}) {
      around(v, out);
    }
    for (long s : new long[] {-3, -2, -1, 1, 2, 3, 15_624, 15_625, 15_626}) {
      around(s * SECOND, out);
      around(s << 38, out);
      around(Long.MIN_VALUE + (Math.abs(s) << 38), out);
      around(Long.MAX_VALUE - (Math.abs(s) << 38), out);
    }
    for (int k = 0; k < 63; k++) {
      around(1L << k, out);
      around(-(1L << k), out);
    }
    var random = new Random(669);
    for (int n = 0; n < 4000; n++) {
      long v = random.nextLong() >> random.nextInt(64);
      out.add(v);
      out.add(Math.floorDiv(v, SECOND) == Long.MIN_VALUE / SECOND - 1
          ? v : Math.floorDiv(v, SECOND) * SECOND);
    }
    return out.stream().mapToLong(Long::longValue).toArray();
  }

  /** The first and last microsecond of the seconds at both ends of {@code to}, inside it. */
  private static long[] inside(Target to) {
    return new long[] {to.min() * SECOND, to.min() * SECOND + 1, to.min() * SECOND + SECOND - 1,
        -SECOND - 1, -SECOND, -1, 0, 1, SECOND - 1, SECOND, to.max() * SECOND,
        to.max() * SECOND + SECOND - 1};
  }

  /** The nearest counts past each end of {@code to}, and the long range's ends. */
  private static long[] outside(Target to) {
    return new long[] {to.min() * SECOND - 1, (to.max() + 1) * SECOND, Long.MIN_VALUE,
        Long.MAX_VALUE};
  }

  @Test
  @DisplayName("a TIMESTAMP cast to BIGINT is its seconds rounded down, for counts across the "
      + "whole long range, in each mode; it cannot fail")
  void toBigint() {
    long[] counts = counts();
    for (var mode : MODES) {
      for (VarkaEmitOptions options : arms()) {
        Kernel k = kernel(BIGINT, mode, options);
        assertTrue(k.answers(counts), k.name() + " declined a batch");
      }
    }
  }

  @Test
  @DisplayName("a TIMESTAMP cast to INT, SMALLINT and TINYINT answers every second the type holds; "
      + "one past an end declines the batch under ANSI, where Spark raises, and is null under "
      + "LEGACY and TRY")
  void toNarrower() {
    var cancelled = new ArrayList<String>();
    for (Target to : NARROWER) {
      for (var mode : MODES) {
        for (VarkaEmitOptions options : arms()) {
          Kernel k;
          try {
            k = kernel(to, mode, options);
          } catch (WidthDecline e) {
            cancelled.add(e.getMessage());
            continue;
          }
          assertTrue(k.answers(inside(to)), k.name() + " declined seconds the type holds");
          for (long past : outside(to)) {
            long[] batch = {0, past, -1, SECOND};
            if (mode == EvalMode.ANSI()) {
              assertNotEquals(0, k.status(batch), k.name() + " answered " + past);
              assertEquals(0, k.statusOverNull(past), k.name() + " declined a null row's " + past);
            } else {
              assertTrue(k.answers(batch), k.name() + " declined " + past + "; it is null there");
            }
          }
          if (mode != EvalMode.ANSI()) {
            assertTrue(k.answers(counts()), k.name() + " declined a batch; it cannot raise");
          }
        }
      }
    }
    assumeTrue(cancelled.isEmpty(), "declined by width: " + cancelled);
  }

  /** The levels of the conversions between a long and a double: one instruction, and AVX2's. */
  private static final int[] LEVELS = {VarkaEmitOptions.AVX512_LEVEL, 2};

  /** The options a floating cast runs at: each of {@link #LEVELS} at two, four and eight lanes. */
  private static List<VarkaEmitOptions> floatingArms() {
    var out = new ArrayList<VarkaEmitOptions>();
    for (int level : LEVELS) {
      for (int lanes : new int[] {2, 4, 8}) {
        out.add(VarkaMatrixRuns.BASE.withUseAVX(level).withLanesOverride(lanes));
      }
    }
    return out;
  }

  /** Whether the kernel at {@code options} may decline a batch past 2^51, as AVX2's forms do. */
  private static boolean windowed(VarkaEmitOptions options) {
    return options.useAVX() < VarkaEmitOptions.AVX512_LEVEL;
  }

  @Test
  @DisplayName("a TIMESTAMP cast to DOUBLE and FLOAT is Spark's bits, for counts across the whole "
      + "long range and in each mode; below AVX512DQ a batch past 2^51 may decline")
  void toFloating() {
    long[] near = Arrays.stream(counts()).filter(v -> Math.abs(v / 2) < 1L << 49).toArray();
    for (DataType to : List.of(DataTypes.DoubleType, DataTypes.FloatType)) {
      for (var mode : MODES) {
        for (VarkaEmitOptions options : floatingArms()) {
          Kernel k = kernel(TS, to, mode, options);
          assertTrue(k.answersMixed(near, false), k.name() + " declined counts near the epoch");
          k.answersMixed(counts(), windowed(options));
        }
      }
    }
  }

  /**
   * Seconds as doubles that go in a batch each, since some raise: both zeros, fractions of a
   * microsecond on both sides of zero, instants of 2024 and 9999, the seconds beside both ends of
   * a long of microseconds and far past them, and products that overflow a double.
   */
  private static double[] edgeSeconds() {
    double end = 0x1p63 / SECOND;
    return new double[] {0.0, -0.0, 1.5e-6, -1.5e-6, 9.9e-7, -9.9e-7, 1.0000005,
        1_704_067_200.123456, 253_402_300_799.999999, Double.MIN_VALUE, end, Math.nextDown(end),
        Math.nextUp(end), -end, -Math.nextDown(end), -Math.nextUp(end), 1e13, -1e13, 1e300,
        -1e300, 1e303, Double.MAX_VALUE, -Double.MAX_VALUE};
  }

  /** Seconds of both signs and of every magnitude from {@code 2^-24} to {@code 2^top}. */
  private static double[] spreadSeconds(int top) {
    var random = new Random(6690);
    return random.doubles(2000).map(d -> Math.scalb(1 + d, random.nextInt(top + 24) - 24)
        * (random.nextBoolean() ? 1 : -1)).toArray();
  }

  private static final double[] NOT_FINITE =
      {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};

  /** {@code values} as the bits a column of {@code type} holds. */
  private static long[] bits(DataType type, double... values) {
    return Arrays.stream(values).mapToLong(v -> type.equals(DataTypes.FloatType)
        ? Float.floatToRawIntBits((float) v) : Double.doubleToRawLongBits(v)).toArray();
  }

  @Test
  @DisplayName("a DOUBLE and a FLOAT cast to TIMESTAMP is the seconds in microseconds, truncated; "
      + "NaN, an infinity and a product past a long decline the batch under ANSI, where Spark "
      + "raises, and are null under TRY; LEGACY nulls the first two and saturates the third")
  void fromFloating() {
    for (DataType from : List.of(DataTypes.DoubleType, DataTypes.FloatType)) {
      Attribute column = VarkaSqlResolve.column("x", from);
      for (var mode : MODES) {
        for (VarkaEmitOptions options : floatingArms()) {
          Kernel k = kernel(column, DataTypes.TimestampType, mode, options);
          assertTrue(k.answersMixed(bits(from, 0.0, -0.0, 1.5e-6, -1.5e-6, 0.1, -0.1,
              1_704_067_200.123456, -1e9), false), k.name() + " declined seconds near the epoch");
          for (double v : NOT_FINITE) {
            long[] batch = bits(from, 1.5, v, -1.5);
            assertEquals(mode != EvalMode.ANSI(), k.answersMixed(batch, true),
                k.name() + " over " + v);
          }
          // Their products stay inside 2^51, and inside a long.
          assertTrue(k.answersMixed(bits(from, spreadSeconds(31)), false), k.name());
          k.answersMixed(bits(from, spreadSeconds(43)), windowed(options));
          for (double v : edgeSeconds()) {
            // The runner holds an answered batch to Spark, and Spark raises on no answered row.
            boolean raises = mode == EvalMode.ANSI() && k.raises(bits(from, v)[0]);
            boolean answered = k.answersMixed(bits(from, 1.5, v), raises || windowed(options));
            assertTrue(!(raises && answered), k.name() + " answered " + v);
          }
        }
      }
    }
  }

  /** The options a decimal or boolean cast runs at: two, four and eight long lanes. */
  private static List<VarkaEmitOptions> laneArms() {
    return Arrays.stream(new int[] {2, 4, 8}).mapToObj(VarkaMatrixRuns.BASE::withLanesOverride)
        .toList();
  }

  @Test
  @DisplayName("a TIMESTAMP cast to BOOLEAN is false at the epoch to the microsecond alone, for "
      + "counts across the whole long range")
  void toBoolean() {
    for (VarkaEmitOptions options : laneArms()) {
      Kernel k = kernel(TS, DataTypes.BooleanType, EvalMode.LEGACY(), options);
      assertTrue(k.answers(counts()), k.name() + " declined a batch");
    }
  }

  /** Decimal targets, {@code (p, s)}: scales on both sides of 6, tight and roomy at each. */
  private static final int[][] DECIMALS = {{18, 6}, {12, 6}, {6, 6}, {18, 7}, {18, 12}, {7, 7},
      {18, 18}, {18, 5}, {17, 5}, {14, 4}, {18, 3}, {10, 2}, {15, 2}, {3, 1}, {13, 0}, {12, 0}};

  /** The counts around the greatest {@code DECIMAL(p, s)}, where its rounding carries past it. */
  private static long[] decimalEdges(int p, int s) {
    var out = new TreeSet<Long>();
    BigDecimal end = BigDecimal.TEN.pow(p).movePointLeft(s);
    BigDecimal half = new BigDecimal("0.5").movePointLeft(s);
    for (BigDecimal v : List.of(end, end.subtract(half), half)) {
      BigInteger micros = v.movePointRight(6).toBigInteger();
      if (micros.bitLength() < Long.SIZE - 1) {
        around(micros.longValueExact(), out);
        around(-micros.longValueExact(), out);
      }
    }
    return out.stream().mapToLong(Long::longValue).toArray();
  }

  @Test
  @DisplayName("a TIMESTAMP cast to a DECIMAL is its microseconds at scale 6, rounded half up "
      + "below it; past the precision it declines the batch under ANSI, where Spark raises, and "
      + "is null under LEGACY and TRY; below scale 6 a batch past the division's window declines")
  void toDecimal() {
    long[] counts = counts();
    for (int[] t : DECIMALS) {
      int dropped = 6 - t[1];
      long half = dropped <= 0 ? 0 : BigInteger.TEN.pow(dropped).longValueExact() / 2;
      // magnitudeQuotient's guard: the magnitude and the added half stay below 2^(52 + dropped).
      long most = dropped <= 0 ? Long.MAX_VALUE : (1L << (52 + dropped)) - 1 - half;
      // Every fourth count, for time, and every edge.
      long[] inside = LongStream.concat(
              IntStream.range(0, counts.length / 4).mapToLong(i -> counts[4 * i]),
              Arrays.stream(decimalEdges(t[0], t[1])))
          .filter(v -> dropped <= 0 || v >= -most && v <= most).toArray();
      // The least magnitude past the precision, where the window reaches it.
      boolean overflows = BigInteger.TEN.pow(t[0] - t[1] + 6).subtract(BigInteger.valueOf(half))
          .compareTo(BigInteger.valueOf(most)) <= 0;
      for (var mode : MODES) {
        for (VarkaEmitOptions options : laneArms()) {
          Kernel k = kernel(TS, DataTypes.createDecimalType(t[0], t[1]), mode, options);
          Map<Boolean, List<Long>> byRaise = mode != EvalMode.ANSI()
              ? Map.of(false, Arrays.stream(inside).boxed().toList(), true, List.of())
              : Arrays.stream(inside).boxed().collect(Collectors.partitioningBy(k::raises));
          List<Long> raising = byRaise.get(true);
          assertEquals(mode == EvalMode.ANSI() && overflows, !raising.isEmpty(), k.name());
          assertTrue(k.answers(byRaise.get(false).stream().mapToLong(Long::longValue).toArray()),
              k.name() + " declined counts Spark answers");
          // The raising count nearest zero, which a guard a step too wide would answer.
          raising.stream().min(Comparator.comparingLong(Math::abs)).ifPresent(v ->
              assertNotEquals(0, k.status(new long[] {0, v}), k.name() + " answered " + v));
          if (dropped > 0) {
            for (long v : new long[] {most + 1, -most - 1, Long.MIN_VALUE, Long.MAX_VALUE}) {
              assertNotEquals(0, k.status(new long[] {0, v}), k.name() + " answered " + v);
              assertEquals(0, k.statusOverNull(v), k.name() + " declined a null row's " + v);
            }
          }
        }
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // Running a kernel
  // -------------------------------------------------------------------------------------------

  /** A width the matrix's configuration gives no narrow species at. */
  private static final class WidthDecline extends RuntimeException {
    private static final long serialVersionUID = 1L;

    WidthDecline(String message) {
      super(message);
    }
  }

  private static Kernel kernel(Target to, Enumeration.Value mode, VarkaEmitOptions options) {
    return kernel(TS, to.type(), mode, options);
  }

  private static Kernel kernel(Attribute from, DataType to, Enumeration.Value mode,
      VarkaEmitOptions options) {
    Expression cast = new Cast(from, to, Option.empty(), mode);
    String name = "CAST(" + from.dataType().sql() + " AS " + to.sql() + ") " + mode + " at level "
        + options.useAVX() + ", " + options.lanesOverride()
        + " long lanes, narrow lanes " + options.narrowLanes();
    var entries = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(cast, "c"))).toSeq();
    var columns = CollectionConverters.asScala(List.of(from)).toSeq();
    var plan = VarkaExpressionCompiler.compile(entries, columns, options);
    if (plan.isEmpty()) {
      String reason = VarkaExpressionCompiler.declines(entries, columns, options).values().stream()
          .findFirst().map(VarkaDecline::reason).orElse("no reason");
      if (reason.contains("needs a baked") || reason.contains("has no load at")) {
        throw new WidthDecline(name + ": " + reason);
      }
      return fail(name + " declines: " + reason);
    }
    String className = "org.apache.spark.sql.varka.execution.VarkaTimestampCast"
        + CLASS_COUNTER.incrementAndGet();
    CompiledVarkaProjection p = plan.get();
    return new Kernel(name, className, VarkaLoopEmitter.emit(className, p.outputs(), 1,
        p.numLiterals(), null, null, options), p, new VarkaSparkOracle(
            CollectionConverters.asScala(List.of(cast)).toSeq(), columns));
  }

  /** One emitted cast, with Spark's evaluation of it for the answers. */
  private record Kernel(String name, String className, byte[] bytes, CompiledVarkaProjection plan,
      VarkaSparkOracle oracle) {

    private long[] longLits() {
      return plan.longLiterals().stream().mapToLong(Long::longValue).toArray();
    }

    /** Whether the kernel answers {@code values}, each beside a null, every row as Spark's. */
    boolean answers(long[] values) {
      int n = values.length * 2;
      var data = new long[1][n];
      var nulls = new boolean[1][n];
      Arrays.setAll(data[0], i -> values[i / 2]);
      for (int i = 1; i < n; i += 2) {
        nulls[0][i] = true;
      }
      return VarkaKernelChecks.runAndCompareLong(name, className, bytes, plan.outputs(), 1,
          longLits(), new int[0], new LongBatch(n, nulls, data, false), false, sparkAnswers());
    }

    /**
     * {@link #answers} for a kernel of two kinds of lane, a floating column as its bits; {@code
     * mayDecline} is whether a declined batch passes, and the result whether it answered.
     */
    boolean answersMixed(long[] values, boolean mayDecline) {
      int n = values.length * 2;
      var data = new long[1][n];
      var nulls = new boolean[1][n];
      Arrays.setAll(data[0], i -> values[i / 2]);
      for (int i = 1; i < n; i += 2) {
        nulls[0][i] = true;
      }
      return VarkaKernelChecks.runAndCompareMixed(name, className, bytes, plan.outputs(), 1,
          new int[0], longLits(), new LongBatch(n, nulls, data, false), mayDecline,
          sparkAnswers());
    }

    /** Whether Spark raises on {@code value}. */
    boolean raises(long value) {
      return oracle.answer(0, CollectionConverters.asScala(
          List.of(Option.apply((Object) value))).toList()) instanceof VarkaSparkOracle.Raised;
    }

    /** The kernel's status over {@code values}, none null: other than 0 where it declines. */
    int status(long[] values) {
      return VarkaKernelChecks.runAndCompareLongStatus(name, className, bytes, plan.outputs(), 1,
          longLits(), new LongBatch(values.length, new boolean[1][values.length],
              new long[][] {values}, false), true);
    }

    /** The masked body's status over two live rows and a null one that stores {@code v}. */
    int statusOverNull(long v) {
      return VarkaKernelChecks.runEachBodyLongStatus(name, className, bytes, plan.outputs(), 1,
          longLits(), new LongBatch(3, new boolean[][] {{false, false, true}},
              new long[][] {{0, 1, v}}, false)).get(0);
    }

    private SparkAnswers sparkAnswers() {
      return new SparkAnswers() {
        @Override
        public VarkaKernelChecks.Answer answer(int output, long[] values, boolean[] isNull) {
          Option<Object> cell = isNull[0] ? Option.empty() : Option.apply((Object) values[0]);
          return switch (oracle.answer(output,
              CollectionConverters.asScala(List.of(cell)).toList())) {
            case VarkaSparkOracle.Value v -> new VarkaKernelChecks.Answer.Value(v.v());
            case VarkaSparkOracle.Raised r -> new VarkaKernelChecks.Answer.Raised(r.e());
            default -> new VarkaKernelChecks.Answer.Null();
          };
        }

        @Override
        public String sql(int output) {
          return oracle.sql(output);
        }
      };
    }
  }
}
