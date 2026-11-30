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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.SplittableRandom;
import java.util.function.BiFunction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.Pmod;
import org.apache.spark.sql.catalyst.expressions.Remainder;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.types.DataTypes;

/**
 * {@code FloatRemainder} (VARKA-346, part 346a): Spark's {@code %}, {@code mod} and
 * {@code try_mod} (one {@code Remainder} in LEGACY, ANSI and TRY) and {@code pmod} over two
 * {@code DOUBLE} columns and over a literal divisor, compiled from Spark's own expressions and
 * held to its {@code eval}: the same bits, or both NaN, since Java's {@code %} answers a
 * computed NaN. The cells of {@code VARKA-346.md} 3.1 - {@code 5.0 % -inf} is 5.0,
 * {@code inf % 2.0} NaN, exact multiples with the dividend's signed zero, {@code MIN_VALUE} and
 * {@code MAX_VALUE} operands, the window's edge, {@code pmod(-0.0, 3.0)} and
 * {@code pmod(-3.0, 3.0)} {@code -0.0}, {@code pmod(-1e-300, 1.0)} {@code 0.0} and
 * {@code pmod(-1.0, -3.0)} -1.0 - and 3.7's exponent pairs, {@code ex - ey} from -3 to 60 with
 * seeded mantissas in all four signs, against the exact remainder by {@code BigDecimal} as a
 * second oracle; a zero divisor is null under LEGACY and TRY and declines the batch under ANSI;
 * a batch with a quotient past {@code 2^53} declines with the band's bit.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterFloatRemainderSuite {

  private static final Attribute X = VarkaSqlResolve.column("x", DataTypes.DoubleType);
  private static final Attribute Y = VarkaSqlResolve.column("y", DataTypes.DoubleType);

  private static NumericEvalContext mode(scala.Enumeration.Value m) {
    return NumericEvalContext.apply(m, false);
  }

  /** A compiled two-column expression, its kernel and Spark's bound expression. */
  private record Case(String name, VarkaEmitterFixtures.Loaded loaded, Expression spark,
      int[] ints, long[] longs) {

    static Case of(String name, Expression e) {
      var cols = CollectionConverters.asScala(List.of(X, Y)).toSeq();
      var entry = CollectionConverters.asScala(List.of(VarkaSqlResolve.named(e, "c"))).toSeq();
      Optional<CompiledVarkaProjection> plan =
          VarkaExpressionCompiler.compile(entry, cols, VarkaMatrixRuns.BASE);
      assertTrue(plan.isPresent(), name + " does not compile");
      var emitted = VarkaEmitterFixtures.emit(plan.get().outputs(), 2,
          plan.get().numLiterals(), VarkaMatrixRuns.BASE);
      int[] ints = plan.get().literals().stream().mapToInt(Integer::intValue).toArray();
      long[] longs = plan.get().longLiterals().stream().mapToLong(Long::longValue).toArray();
      return new Case(name, VarkaEmitterFixtures.load(emitted), VarkaSqlResolve.bind(e, cols),
          ints, longs);
    }

    /** Spark's answer over {@code (x, y)}, its bits, or null. */
    Long spark(double x, double y) {
      Object v = spark.eval(new GenericInternalRow(new Object[] {x, y}));
      return v == null ? null : Double.doubleToRawLongBits((Double) v);
    }

    /** Runs the kernel, every row valid; the status, and each row's bits or null in out. */
    int run(double[] xs, double[] ys, Long[] out) {
      return run(xs, ys, out, i -> false);
    }

    /**
     * Runs the kernel with the rows {@code isNull} holds of null in both columns, their data the
     * given values, not poison; the status, and each row's bits or null in out.
     */
    int run(double[] xs, double[] ys, Long[] out, java.util.function.IntPredicate isNull) {
      int n = xs.length;
      try (Arena arena = Arena.ofConfined()) {
        var a = VarkaEmitterFixtures.makeLongInput(arena, n, isNull,
            i -> Double.doubleToRawLongBits(xs[i]), false);
        var b = VarkaEmitterFixtures.makeLongInput(arena, n, isNull,
            i -> Double.doubleToRawLongBits(ys[i]), false);
        var o = VarkaEmitterFixtures.makeLongOutput(arena, n);
        int status = loaded.kernel().run(new long[] {a.data().address(), b.data().address()},
            new long[] {a.validityAddress(n), b.validityAddress(n)},
            new int[] {a.nullCount(), b.nullCount()},
            new long[] {o.data().address()}, new long[] {o.validity().address()}, ints, longs, n,
            VarkaEmitterTestSupport.scratch(loaded.kernel(), n));
        for (int i = 0; i < n; i++) {
          boolean valid = (o.validity().get(ValueLayout.JAVA_BYTE, i / 8L) & (1 << (i % 8))) != 0;
          out[i] = valid ? o.data().get(ValueLayout.JAVA_LONG, i * 8L) : null;
        }
        return status;
      }
    }

    void release() {
      loaded.loader().release();
    }
  }

  /** The forms: {@code %} in its three modes and {@code pmod} in two. */
  private static List<Case> forms() {
    var out = new ArrayList<Case>();
    for (scala.Enumeration.Value m : List.of(EvalMode.LEGACY(), EvalMode.TRY(), EvalMode.ANSI())) {
      out.add(Case.of("x % y (" + m + ")", new Remainder(X, Y, mode(m))));
    }
    for (scala.Enumeration.Value m : List.of(EvalMode.LEGACY(), EvalMode.ANSI())) {
      out.add(Case.of("pmod(x, y) (" + m + ")", new Pmod(X, Y, mode(m))));
    }
    return out;
  }

  /** The cells of 3.1, as pairs. */
  private static double[][] cells() {
    double inf = Double.POSITIVE_INFINITY;
    double min = Double.MIN_VALUE;
    double max = Double.MAX_VALUE;
    double nan = Double.NaN;
    return new double[][] {{5.0, -inf}, {5.0, inf}, {-5.0, inf}, {inf, 2.0}, {-inf, 2.0},
        {nan, 2.0}, {2.0, nan}, {6.0, 3.0}, {-6.0, 3.0}, {6.0, -3.0}, {-0.0, 3.0}, {0.0, -3.0},
        {-3.0, 3.0}, {-1e-300, 1.0}, {-1.0, -3.0}, {1.0, -3.0}, {7.5, 2.0}, {-7.5, 2.0},
        {min, min}, {3 * min, 2 * min}, {max, max}, {max, 1.0E300}, {1.0, max}, {min, 1.0},
        {5.3, 0.1}, {-5.3, 0.1}, {0x1.0p53 - 1, 1.0}, {Math.nextDown(0x1.0p53), 1.0},
        {0x1.fffffffffffffp52 * 0.5, 0.5}, {1.0E10, 3.0}, {123.456, 7.89}, {0.1, 0.3}};
  }

  /** 3.7's exponent pairs inside the window, in all four signs. */
  private static double[][] pairs() {
    var out = new ArrayList<double[]>();
    var rnd = new SplittableRandom(3467L);
    for (int d = -3; d <= 60; d++) {
      for (int k = 0; k < 24; k++) {
        int ey = rnd.nextInt(-1060, 960);
        double y = Math.scalb(1.0 + rnd.nextDouble(), ey);
        double x = Math.scalb(1.0 + rnd.nextDouble(), ey + d);
        if (Double.isInfinite(x) || VarkaFloatRemainderLowering.inBand(x, y)) {
          continue;
        }
        out.add(new double[] {x, y});
        out.add(new double[] {-x, y});
        out.add(new double[] {x, -y});
        out.add(new double[] {-x, -y});
        // An exact multiple, whose remainder is a signed zero.
        double m = y * Math.floor(Math.scalb(1.0 + rnd.nextDouble(), Math.max(d, 0)) % 1.0E6);
        if (!Double.isInfinite(m) && !VarkaFloatRemainderLowering.inBand(m, y)) {
          out.add(new double[] {m, y});
          out.add(new double[] {-m, y});
        }
      }
    }
    return out.toArray(new double[0][]);
  }

  /** Whether two answers agree: the same bits, both NaN, or both null. */
  private static boolean same(Long want, Long got) {
    if (want == null || got == null) {
      return want == got;
    }
    // The type level: Java's % answers a computed NaN, whose payload the host picks.
    return want.equals(got) || VarkaSameAnswer.bothNaN(Double.BYTES, want, got);
  }

  private static void check(Case c, double[][] values) {
    double[] xs = new double[values.length];
    double[] ys = new double[values.length];
    for (int i = 0; i < values.length; i++) {
      xs[i] = values[i][0];
      ys[i] = values[i][1];
    }
    Long[] got = new Long[values.length];
    assertEquals(0, c.run(xs, ys, got), c.name() + " declined a batch outside its band");
    for (int i = 0; i < values.length; i++) {
      Long want = c.spark(xs[i], ys[i]);
      int k = i;
      assertTrue(same(want, got[i]), () -> c.name() + " over (" + xs[k] + ", " + ys[k]
          + "): Spark " + bits(want) + ", the kernel " + bits(got[k]));
    }
  }

  private static String bits(Long v) {
    return v == null ? "null" : Double.longBitsToDouble(v) + " (0x" + Long.toHexString(v) + ")";
  }

  @Test
  @DisplayName("x % y and pmod(x, y) over doubles are Spark's on the cells and the exponent "
      + "pairs, in every mode")
  void matchesSpark() {
    double[][] cells = cells();
    double[][] pairs = pairs();
    for (Case c : forms()) {
      try {
        check(c, cells);
        check(c, pairs);
      } finally {
        c.release();
      }
    }
  }

  @Test
  @DisplayName("the remainder is the exact one: x - trunc(x / y) * y by BigDecimal, with x's "
      + "sign on a zero")
  void matchesTheExactRemainder() {
    for (double[] p : pairs()) {
      double x = p[0];
      double y = p[1];
      BigDecimal bx = new BigDecimal(x);
      BigDecimal by = new BigDecimal(y);
      BigDecimal exact = bx.subtract(bx.divideToIntegralValue(by).multiply(by));
      double r = x % y;
      assertEquals(0, exact.compareTo(new BigDecimal(r)), "(" + x + ", " + y + ")");
      if (r == 0.0) {
        assertEquals(Math.copySign(1.0, x), Math.copySign(1.0, r), "(" + x + ", " + y + ")");
      }
    }
  }

  @Test
  @DisplayName("a literal divisor needs no zero test, and x % 2.5 is Spark's")
  void literalDivisor() {
    Case c = Case.of("x % 2.5", new Remainder(X, Literal.create(2.5, DataTypes.DoubleType),
        mode(EvalMode.ANSI())));
    try {
      var values = new ArrayList<double[]>();
      for (double[][] set : new double[][][] {cells(), pairs()}) {
        for (double[] p : set) {
          if (!VarkaFloatRemainderLowering.inBand(p[0], 2.5)) {
            values.add(new double[] {p[0], 2.5});
          }
        }
      }
      check(c, values.toArray(new double[0][]));
    } finally {
      c.release();
    }
  }

  @Test
  @DisplayName("a zero divisor of either sign is null under LEGACY and TRY and declines the "
      + "batch under ANSI, which the row engine raises on")
  void zeroDivisor() {
    double[] xs = {1.0, 5.0, -2.0, 0.0};
    double[] ys = {3.0, 0.0, -0.0, 2.0};
    for (Case c : forms()) {
      try {
        Long[] got = new Long[xs.length];
        int status = c.run(xs, ys, got);
        if (c.name().contains("ANSI")) {
          // The kernel's own refusals share one accumulator, which reports each of their bits.
          assertTrue((status & VarkaFusedKernel.STATUS_DIVIDE_BY_ZERO) != 0, c.name() + ": "
              + status);
        } else {
          assertEquals(0, status, c.name());
          for (int i = 0; i < xs.length; i++) {
            assertTrue(same(c.spark(xs[i], ys[i]), got[i]), c.name() + " row " + i);
          }
          assertEquals(null, got[1], c.name());
          assertEquals(null, got[2], c.name());
        }
      } finally {
        c.release();
      }
    }
  }

  @Test
  @DisplayName("a batch whose quotient reaches 2^53 declines with the band's bit")
  void declinesTheBand() {
    BiFunction<Double, Double, double[][]> batch =
        (x, y) -> new double[][] {{1.0, 3.0}, {x, y}, {-0.5, 2.0}};
    double[][] band = {{0x1.0p53, 1.0}, {1.0E300, 1.0E-10}, {Double.MAX_VALUE, 0.5},
        {-0x1.0p60, 3.0}};
    for (Case c : forms()) {
      try {
        for (double[] v : band) {
          assertTrue(VarkaFloatRemainderLowering.inBand(v[0], v[1]));
          double[][] b = batch.apply(v[0], v[1]);
          double[] xs = {b[0][0], b[1][0], b[2][0]};
          double[] ys = {b[0][1], b[1][1], b[2][1]};
          int status = c.run(xs, ys, new Long[3]);
          // Under ANSI the division's zero test shares the band's accumulator and its bit.
          assertTrue((status & VarkaFusedKernel.STATUS_REMAINDER_BAND) != 0,
              c.name() + " over (" + v[0] + ", " + v[1] + "): " + status);
        }
      } finally {
        c.release();
      }
    }
  }

  @Test
  @DisplayName("a null row's band value declines nothing, and a null row stays null")
  void nullRowsNeitherDeclineNorAnswer() {
    // 37 rows, so the last group is partial: a band pair on every row that is null, and the
    // cells of 3.1 on the others.
    double[][] cells = cells();
    int n = 37;
    double[] xs = new double[n];
    double[] ys = new double[n];
    for (int i = 0; i < n; i++) {
      boolean isNull = i % 3 == 1;
      xs[i] = isNull ? 1.0E300 : cells[i % cells.length][0];
      ys[i] = isNull ? 1.0E-10 : cells[i % cells.length][1];
    }
    for (Case c : forms()) {
      try {
        Long[] got = new Long[n];
        int status = c.run(xs, ys, got, i -> i % 3 == 1);
        assertEquals(0, status, c.name() + " declined over a band pair on a null row");
        for (int i = 0; i < n; i++) {
          if (i % 3 == 1) {
            assertEquals(null, got[i], c.name() + ": the null row " + i);
          } else {
            Long want = c.spark(xs[i], ys[i]);
            int k = i;
            assertTrue(same(want, got[i]), () -> c.name() + " over (" + xs[k] + ", " + ys[k]
                + "): Spark " + bits(want) + ", the kernel " + bits(got[k]));
          }
        }
      } finally {
        c.release();
      }
    }
  }
}
