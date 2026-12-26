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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import scala.Option;

import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.Cast;
import org.apache.spark.sql.catalyst.expressions.EvalMode;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.GenericInternalRow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToScale;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleMode;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleOut;
import org.apache.spark.sql.types.DataTypes;
import org.apache.spark.sql.types.Decimal;
import org.apache.spark.sql.types.DecimalType;

/**
 * {@code RoundToScale} with the unscaled output (VARKA-346, part 346c): the unscaled value of
 * {@code CAST(d AS DECIMAL(p, s))} for a double {@code d}, behind the nulling guard of the
 * target's digits that the decimal cast compiler puts over it under LEGACY and TRY, held to
 * Spark's own {@code Cast} under LEGACY over each value: the unscaled long of its decimal, or
 * null. The cells of {@code VARKA-346.md} 3.1 for the cast - spark-rapids' vectors {@code 9.95}
 * at scale 1 (100), {@code 3527.61953125} at scale 7 (35276195313) and {@code 10.3} at scale 1
 * (103), the ties {@code 2.675}, {@code 1.005} and {@code 0.125}, the signed zeros and small
 * negatives, NaN payloads and both infinities null, the overflow at {@code 10^(p - s)} and the
 * double below it, the rounding carry that overflows ({@code 9.95} into {@code DECIMAL(2, 1)}),
 * integral values inside the band, which answer themselves - and below each scale's {@code L_s}
 * its powers of two and decimals of {@code s + 1} digits near a tie. A batch with a value of
 * the band declines with the band's bit; the band's ends are 2.4's.
 *
 * <p>The node is built here as the compiler builds it ({@code VarkaDecimalCastCompiler}), with
 * a {@code BIGINT} root reading the unscaled long; the sql/core query suite takes the compiled
 * forms, the decimal output root among them since row 348b's store merged.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterFloatDecimalCastSuite {

  /** The targets, {@code (p, s)}: small and wide, scale 0 and full scale, each band shape. */
  private static final int[][] TARGETS = {{10, 2}, {9, 1}, {2, 1}, {3, 0}, {16, 0}, {18, 0},
      {18, 2}, {17, 3}, {18, 7}, {12, 6}, {5, 5}, {18, 18}, {15, 15}, {18, 16}};

  private static final long[] NANS = {0x7ff8000000000000L, 0xfff8000000000000L,
      0x7ff8000000000001L, 0xfff0000000000001L, 0xffffffffffffffffL};

  /** A kernel computing the guarded unscaled value into {@code DECIMAL(p, s)}. */
  private record Case(int p, int s, VarkaEmitterFixtures.Loaded loaded, Expression spark) {

    static Case of(int p, int s) {
      long most = VarkaScaleRoundingLowering.longPower(p) - 1;
      // The compiler's shape: the operand nulled of NaN and the infinities in every mode, then
      // the unscaled rounding behind the digit guard.
      var operand = GuardedRange.floating(new ColumnRef(0, LaneType.DOUBLE), -Double.MAX_VALUE,
          Double.MAX_VALUE, Overflow.NULL);
      var node = new RoundToScale(ScaleMode.HALF_UP, s, operand, ScaleOut.UNSCALED, p);
      var root = new GuardedRange(node, -most, most, Overflow.NULL);
      var emitted = VarkaEmitterFixtures.emit(List.of(root), 1, 0, VarkaMatrixRuns.BASE);
      Expression cast = new Cast(new BoundReference(0, DataTypes.DoubleType, true),
          DecimalType.apply(p, s), Option.empty(), EvalMode.LEGACY());
      return new Case(p, s, VarkaEmitterFixtures.load(emitted), cast);
    }

    String name() {
      return "CAST(x AS DECIMAL(" + p + ", " + s + "))";
    }

    /** Spark's unscaled answer over {@code d}, or null. */
    Long spark(double d) {
      Object v = spark.eval(new GenericInternalRow(new Object[] {d}));
      return v == null ? null : ((Decimal) v).toUnscaledLong();
    }

    /**
     * Runs the kernel over {@code values}, every row valid; the status, and in {@code out} each
     * row's value, or null where the kernel nulled it.
     */
    int run(double[] values, Long[] out) {
      int n = values.length;
      try (Arena arena = Arena.ofConfined()) {
        var col = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false,
            i -> Double.doubleToRawLongBits(values[i]), true);
        var o = VarkaEmitterFixtures.makeLongOutput(arena, n);
        int status = loaded.kernel().run(new long[] {col.data().address()},
            new long[] {col.validityAddress(n)}, new int[] {col.nullCount()},
            new long[] {o.data().address()}, new long[] {o.validity().address()}, new int[0],
            new long[0], n, VarkaEmitterTestSupport.scratch(loaded.kernel(), n));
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

  /** The cells of 3.1 that every target is fed, beside each target's own values. */
  private static double[] cells() {
    return new double[] {9.95, 3527.61953125, 10.3, 2.675, 1.005, 0.125, -0.0, 0.0, -0.004,
        -0.5, 0.7, 2.5, -2.5, 0.5, 1.5, 0.49999999999999994, 1.0, 99.5, 999.95, 123456.789,
        Double.MIN_VALUE, 2 * Double.MIN_VALUE, 3 * Double.MIN_VALUE, Double.MIN_NORMAL,
        Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1.0E15, 1.0E17,
        0x1.0p52, Math.nextDown(0x1.0p52), 0x1.0p53, 9.999999999999999E17, 1.0E18};
  }

  /** Whether {@code v}'s magnitude is in the band of the cast into {@code (p, s)}. */
  private static boolean inBand(int p, int s, double v) {
    return VarkaScaleRoundingLowering.inCastBand(s, p, Math.abs(v));
  }

  /** The values outside the band into {@code (p, s)}, each in both signs, and the NaNs. */
  private static double[] values(int p, int s) {
    var out = new ArrayList<Double>();
    double lower = VarkaScaleRoundingLowering.lowerBound(s);
    double over = VarkaScaleRoundingLowering.overflowBound(s, p);
    for (double c : cells()) {
      out.add(c);
    }
    for (double v : new double[] {over, Math.nextDown(over), Math.nextUp(over), over * 3.5,
        Math.floor(over * 0.75), lower, Math.nextDown(lower), 1.0E300}) {
      out.add(v);
    }
    for (int e = -1074; Math.scalb(1.0, e) < Math.min(lower, over); e++) {
      double q = Math.scalb(1.0, e);
      for (double v : new double[] {q, Math.nextUp(q), Math.nextDown(q), 1.5 * q}) {
        out.add(v);
      }
    }
    var rnd = new SplittableRandom(3460L + 100L * p + s);
    BigDecimal step = BigDecimal.ONE.movePointLeft(s + 1);
    double top = Math.min(lower, over);
    for (int i = 0; i < 400; i++) {
      // A decimal of s + 1 fractional digits below L_s: a tie when its last digit is 5.
      BigDecimal dec = new BigDecimal(top * rnd.nextDouble()).divideToIntegralValue(step)
          .multiply(step).add(i % 2 == 0 ? step.multiply(BigDecimal.valueOf(5)).movePointLeft(1)
              : BigDecimal.ZERO);
      double d = dec.doubleValue();
      double up = d;
      double down = d;
      for (int k = 0; k < 4; k++) {
        out.add(up);
        out.add(down);
        up = Math.nextUp(up);
        down = Math.nextDown(down);
      }
    }
    var all = new ArrayList<Double>();
    for (double v : out) {
      if (!inBand(p, s, v)) {
        all.add(v);
        all.add(-v);
      }
    }
    for (long nan : NANS) {
      all.add(Double.longBitsToDouble(nan));
    }
    return all.stream().mapToDouble(Double::doubleValue).toArray();
  }

  /** Values of the band into {@code (p, s)}: non-integral ones, and integers from 2^52. */
  private static double[] band(int p, int s) {
    double lower = VarkaScaleRoundingLowering.lowerBound(s);
    double over = VarkaScaleRoundingLowering.overflowBound(s, p);
    var out = new ArrayList<Double>();
    for (double v : new double[] {lower + Math.ulp(lower),
        Math.nextUp(lower), lower * 1.5 + 0.25, Math.sqrt(lower * over) + 0.125,
        0x1.0p52, 0x1.0p52 + 2, Math.nextDown(over)}) {
      if (inBand(p, s, v)) {
        out.add(v);
        out.add(-v);
      }
    }
    return out.stream().mapToDouble(Double::doubleValue).toArray();
  }

  @Test
  @DisplayName("a double cast to a decimal of 18 digits or fewer is Spark's unscaled value, or "
      + "null, at every target outside the band")
  void matchesSparkOutsideTheBand() {
    for (int[] t : TARGETS) {
      Case c = Case.of(t[0], t[1]);
      try {
        double[] values = values(t[0], t[1]);
        Long[] got = new Long[values.length];
        assertEquals(0, c.run(values, got), c.name() + " declined a batch outside its band");
        for (int i = 0; i < values.length; i++) {
          assertEquals(c.spark(values[i]), got[i], c.name() + " over " + values[i] + " (0x"
              + Long.toHexString(Double.doubleToRawLongBits(values[i])) + ")");
        }
      } finally {
        c.release();
      }
    }
  }

  @Test
  @DisplayName("spark-rapids' vectors give their stated unscaled values, 9.95 overflows "
      + "DECIMAL(2, 1) by its carry, and NaN and the infinities are null")
  void namedVectors() {
    Object[][] cases = {
        {10, 1, 9.95, 100L}, {18, 7, 3527.61953125, 35276195313L}, {10, 1, 10.3, 103L},
        {10, 2, 2.675, 268L}, {10, 2, 1.005, 101L}, {10, 2, 0.125, 13L}, {10, 2, -0.004, 0L},
        {10, 0, -0.5, -1L}, {2, 1, 9.95, null}, {2, 1, 9.94, 99L}, {10, 2, Double.NaN, null},
        {10, 2, Double.POSITIVE_INFINITY, null}, {10, 2, Double.NEGATIVE_INFINITY, null},
        {10, 2, 1.0E8, null}, {10, 2, Math.nextDown(1.0E8), null},
        {10, 2, 99999999.99, 9999999999L}};
    for (Object[] k : cases) {
      Case c = Case.of((Integer) k[0], (Integer) k[1]);
      try {
        double v = (Double) k[2];
        Long[] got = new Long[1];
        assertEquals(0, c.run(new double[] {v}, got), c.name() + " over " + v);
        assertEquals(k[3], c.spark(v), "Spark's " + c.name() + " over " + v);
        assertEquals(k[3], got[0], c.name() + " over " + v);
      } finally {
        c.release();
      }
    }
  }

  @Test
  @DisplayName("a batch holding a value of the cast's band declines with the band's bit, and "
      + "the band is empty exactly where L_s reaches 10^(p - s)")
  void declinesTheBand() {
    for (int[] t : TARGETS) {
      int p = t[0];
      int s = t[1];
      double[] band = band(p, s);
      boolean has = VarkaScaleRoundingLowering.lowerBound(s)
          < VarkaScaleRoundingLowering.overflowBound(s, p);
      assertEquals(has, band.length > 0, "(" + p + ", " + s + ") has a band to test");
      if (!has) {
        continue;
      }
      Case c = Case.of(p, s);
      try {
        for (double v : band) {
          double[] batch = {1.0, v, 0.5, -0.0};
          int status = c.run(batch, new Long[batch.length]);
          assertEquals(VarkaFusedKernel.STATUS_ROUNDING_BAND, status, c.name() + " over " + v);
        }
      } finally {
        c.release();
      }
    }
    // The integer arm: an integral value inside the band is its own shortest decimal.
    assertFalse(inBand(18, 2, 1.0E13));
    assertTrue(inBand(18, 2, 1.0E13 + 0.5));
    assertTrue(inBand(18, 0, 0x1.0p52));
    assertFalse(inBand(15, 0, 0x1.0p52));
  }
}
