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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The binary16 twin of {@code RoundToScale}'s construction ({@code VARKA-346.md} 3.3): the tie
 * test of {@code VarkaScaleRoundingLowering}, its three regions and its bounds, restated at
 * binary16 (11 significand bits, {@code 10^s} exact for {@code s <= 4}) with every operation
 * rounded to binary16, run over every positive finite binary16 at scales 0 to 4 in the three
 * modes, against an oracle that selects the shortest decimal by brute force from
 * {@code Double.toString}'s specification and rounds it with {@code BigDecimal}. The construction
 * takes a magnitude, so the sign is outside the twin; the cells suite covers it. The oracle never
 * calls the JDK's own shortest-digits code, so the twin checks the argument of 2.3 rather than the
 * JDK.
 *
 * <p>The twin's bounds are the binary64 ones' definitions at the smaller format: {@code L_s = 2^E}
 * for the largest {@code E} with {@code 2^(E - 11) < 10^-(s + 1)}, and {@code 2^10} at scale 0;
 * {@code K_s = 10^(4 - s)}, since a binary16's shortest decimal has at most five digits, and
 * {@code 2^10} at scale 0. Below {@code L_s} the construction must equal the oracle; from
 * {@code K_s} up, and for an integral value in between, the oracle must be the value itself; a
 * non-integral value in between is the band, counted, which the kernel declines.
 *
 * <p>The binary32 twin ({@code VARKA-346.md} 3.4) runs the construction in Java's float
 * arithmetic over every positive float below its {@code L_s}, at scales 0 to 10, against
 * {@code new BigDecimal(Float.toString(f))} rounded by {@code setScale}. It is opt-in
 * ({@code -Dvarka.sweep=true}): it walks about 1.3 billion floats, too slow for a build.
 */
@VarkaSuite
public final class VarkaShortestRoundTwinSuite {

  private static final int MAX_SCALE = 4;

  private static final RoundingMode[] MODES =
      {RoundingMode.HALF_UP, RoundingMode.HALF_EVEN, RoundingMode.DOWN};

  /** The binary16 value of {@code bits}, as the double that holds it exactly. */
  private static double half(int bits) {
    return Float.float16ToFloat((short) bits);
  }

  /** {@code v} rounded to the nearest binary16, a tie to the even one, as a double. */
  static double rn16(BigDecimal v) {
    if (v.signum() == 0) {
      return 0.0;
    }
    if (v.signum() < 0) {
      return -rn16(v.negate());
    }
    int e = Math.getExponent(v.doubleValue());
    while (pow2(e).compareTo(v) > 0) {
      e--;
    }
    while (pow2(e + 1).compareTo(v) <= 0) {
      e++;
    }
    e = Math.max(e, -14);
    BigDecimal ulp = pow2(e - 10);
    BigInteger q = v.divide(ulp).setScale(0, RoundingMode.HALF_EVEN).toBigIntegerExact();
    return new BigDecimal(q).multiply(ulp).doubleValue();
  }

  private static BigDecimal pow2(int e) {
    return new BigDecimal(Math.scalb(1.0, e));
  }

  private static double rn16(double v) {
    return rn16(new BigDecimal(v));
  }

  /** {@code a / b} rounded once to binary16. */
  private static double div16(double a, double b) {
    return rn16(new BigDecimal(a).divide(new BigDecimal(b), MathContext.DECIMAL128));
  }

  /** The {@code 2^10} construction of {@code rint} at binary16. */
  private static double rint16(double v) {
    return rn16(rn16(v + 1024.0) - 1024.0);
  }

  static double lower(int s) {
    if (s == 0) {
      return 1024.0;
    }
    BigDecimal limit = BigDecimal.ONE.movePointLeft(s + 1);
    int e = 10;
    while (pow2(e - 11).compareTo(limit) >= 0) {
      e--;
    }
    return Math.scalb(1.0, e);
  }

  static double keep(int s) {
    return s == 0 ? 1024.0 : Math.pow(10, 4 - s);
  }

  /** The construction at binary16 over a magnitude {@code a < L_s}: the rounded value. */
  static double construct(double a, int s, RoundingMode mode) {
    double p = Math.pow(10, s);
    double y = rn16(a * p);
    double n;
    if (mode == RoundingMode.DOWN) {
      double m = rint16(y);
      double t = div16(m, p);
      n = a < t ? rn16(m - 1) : m;
    } else {
      double r = rint16(y);
      double k = r > y ? rn16(r - 1) : r;
      double t = div16(rn16(rn16(k * 2) + 1), 2 * p);
      boolean odd = rint16(rn16(k * 0.5)) != rn16(k * 0.5);
      boolean up = mode == RoundingMode.HALF_UP ? a >= t : a > t || (a == t && odd);
      n = up ? rn16(k + 1) : k;
    }
    return div16(n, p) + 0.0;
  }

  /**
   * The shortest decimal of the positive binary16 {@code bits} by {@code Double.toString}'s
   * specification: of the decimals in the rounding interval {@code R}, those of minimal length,
   * or of length 1 or 2 when the minimum is 1, and among them the closest, an even last digit
   * breaking a tie.
   */
  static BigDecimal shortest(int bits) {
    BigDecimal a = new BigDecimal(half(bits));
    BigDecimal pred = bits == 1 ? BigDecimal.ZERO : new BigDecimal(half(bits - 1));
    BigDecimal succ = bits == 0x7bff ? new BigDecimal(65536) : new BigDecimal(half(bits + 1));
    BigDecimal lo = a.add(pred).divide(BigDecimal.valueOf(2));
    BigDecimal hi = a.add(succ).divide(BigDecimal.valueOf(2));
    boolean closed = (bits & 1) == 0;
    for (int n = 1; n <= 8; n++) {
      if (closest(a, lo, hi, closed, n) != null) {
        return closest(a, lo, hi, closed, n == 1 ? 2 : n);
      }
    }
    throw new IllegalStateException("no decimal found for binary16 0x" + Integer.toHexString(bits));
  }

  /** The decimal of at most {@code n} digits in {@code R} closest to {@code a}, or null. */
  private static BigDecimal closest(BigDecimal a, BigDecimal lo, BigDecimal hi, boolean closed,
      int n) {
    BigDecimal best = null;
    int top = hi.precision() - hi.scale();
    for (int e = top; e >= top - 2; e--) {
      BigDecimal step = BigDecimal.ONE.scaleByPowerOfTen(e - n);
      BigDecimal c = lo.divide(step, 0, RoundingMode.CEILING).multiply(step);
      for (; c.compareTo(hi) <= 0; c = c.add(step)) {
        boolean in = closed ? c.compareTo(lo) >= 0 && c.compareTo(hi) <= 0
            : c.compareTo(lo) > 0 && c.compareTo(hi) < 0;
        if (!in || c.signum() == 0 || length(c) > n) {
          continue;
        }
        if (best == null || better(c, best, a)) {
          best = c;
        }
      }
    }
    return best;
  }

  private static boolean better(BigDecimal c, BigDecimal best, BigDecimal a) {
    int d = c.subtract(a).abs().compareTo(best.subtract(a).abs());
    if (d != 0) {
      return d < 0;
    }
    return !c.stripTrailingZeros().unscaledValue().testBit(0);
  }

  private static int length(BigDecimal c) {
    return c.stripTrailingZeros().precision();
  }

  @Test
  @DisplayName("the oracle selects the shortest decimal the specification names")
  void oracleSelectsTheShortestDecimal() {
    // Values whose shortest decimal is their own exact value.
    for (double v : new double[] {1.0, 0.5, 2.5, 1024.0, 0.125}) {
      int bits = Float.floatToFloat16((float) v);
      assertEquals(0, shortest(bits).compareTo(new BigDecimal(v)), "shortest of " + v);
    }
    // 0.1 is not a binary16, yet the nearest one's interval holds 0.1; and the largest
    // binary16, 65504, prints as 65500, the one three-digit decimal in its interval.
    assertEquals(0, shortest(Float.floatToFloat16(0.1f)).compareTo(new BigDecimal("0.1")));
    assertEquals(0, shortest(0x7bff).compareTo(new BigDecimal("65500")));
  }

  @Test
  @DisplayName("the twin's binary16 rounding is the format's own, over every finite value and "
      + "its ties")
  void rn16RoundsLikeBinary16() {
    // Every positive finite binary16 is its own rounding.
    for (int bits = 1; bits < 0x7c00; bits++) {
      double v = half(bits);
      assertEquals(v, rn16(new BigDecimal(v)), "rn16 of 0x" + Integer.toHexString(bits));
    }
    // The midpoint between odd and even neighbours is a tie; the even one wins.
    for (int bits = 1; bits < 0x7bff; bits += 2) {
      BigDecimal mid = new BigDecimal(half(bits)).add(new BigDecimal(half(bits + 1)))
          .divide(BigDecimal.valueOf(2));
      assertEquals(half(bits + 1), rn16(mid), "the tie between 0x" + Integer.toHexString(bits)
          + " and 0x" + Integer.toHexString(bits + 1));
    }
  }

  @Test
  @DisplayName("the construction at binary16 is the shortest decimal's rounding below L_s, the "
      + "value itself from K_s up and on integers, over every positive finite binary16")
  void everyBinary16() {
    int below = 0;
    int kept = 0;
    int band = 0;
    for (int bits = 1; bits < 0x7c00; bits++) {
      double a = half(bits);
      BigDecimal t = shortest(bits);
      for (int s = 0; s <= MAX_SCALE; s++) {
        boolean integral = a == Math.rint(a);
        for (RoundingMode mode : MODES) {
          double want = rn16(t.setScale(s, mode)) + 0.0;
          String ctx = "binary16 0x" + Integer.toHexString(bits) + " (" + a + ", shortest " + t
              + ") at scale " + s + ", " + mode;
          if (a < lower(s)) {
            below++;
            assertEquals(want, construct(a, s, mode), ctx);
          } else if (a >= keep(s) || integral) {
            kept++;
            assertEquals(a, want, ctx + ": the value itself");
          } else {
            band++;
          }
        }
      }
    }
    assertTrue(below > 0, "the twin compares the construction below L_s");
    assertTrue(kept > 0, "the twin checks the value itself from K_s up and on integers");
    assertTrue(band > 0, "the twin has a band");
  }

  /** {@code 2^23} construction of {@code rint} at binary32, in Java's float arithmetic. */
  private static float rint32(float v) {
    return (v + 0x1.0p23f) - 0x1.0p23f;
  }

  /**
   * {@code L_s} at binary32: {@code 2^E} for the largest {@code E} with {@code 2^(E - 24)} below
   * {@code 10^-(s + 1)}, and {@code 2^23} at scale 0.
   */
  static float lower32(int s) {
    if (s == 0) {
      return 0x1.0p23f;
    }
    BigDecimal limit = BigDecimal.ONE.movePointLeft(s + 1);
    int e = 23;
    while (pow2(e - 24).compareTo(limit) >= 0) {
      e--;
    }
    return Math.scalb(1.0f, e);
  }

  /** The construction at binary32 over a magnitude {@code a < L_s}, every operation a float's. */
  static float construct32(float a, int s, RoundingMode mode) {
    float p = (float) Math.pow(10, s);
    float y = a * p;
    float n;
    if (mode == RoundingMode.DOWN) {
      float m = rint32(y);
      n = a < m / p ? m - 1 : m;
    } else {
      float r = rint32(y);
      float k = r > y ? r - 1 : r;
      float t = (k * 2 + 1) / (2 * p);
      boolean odd = rint32(k * 0.5f) != k * 0.5f;
      boolean up = mode == RoundingMode.HALF_UP ? a >= t : a > t || (a == t && odd);
      n = up ? k + 1 : k;
    }
    return n / p + 0.0f;
  }

  @Test
  @DisplayName("the construction at binary32 is the shortest decimal's rounding over every float "
      + "below L_s, at scales 0 to 10 (opt-in: -Dvarka.sweep=true)")
  void everyBinary32BelowTheBound() {
    assumeTrue(Boolean.getBoolean("varka.sweep"), "an opt-in sweep: -Dvarka.sweep=true");
    int maxScale = 10;
    float[] lower = new float[maxScale + 1];
    for (int s = 0; s <= maxScale; s++) {
      lower[s] = lower32(s);
    }
    var failure = new AtomicReference<String>();
    IntStream.range(1, Float.floatToRawIntBits(lower[0])).parallel()
        .forEach(bits -> {
          if (failure.get() != null) {
            return;
          }
          // The shortest decimal once a float, by the JDK's Float.toString, as 3.4 states.
          float a = Float.intBitsToFloat(bits);
          BigDecimal t = new BigDecimal(Float.toString(a));
          for (int s = 0; s <= maxScale && a < lower[s]; s++) {
            for (RoundingMode mode : MODES) {
              float want = t.setScale(s, mode).floatValue() + 0.0f;
              float got = construct32(a, s, mode);
              // The bits, comparing exact answers: both sides are finite and neither is a NaN.
              int wantBits = Float.floatToRawIntBits(want);
              int gotBits = Float.floatToRawIntBits(got);
              if (wantBits != gotBits) {
                failure.compareAndSet(null, "binary32 " + a + " at scale " + s + ", " + mode
                    + ": want " + want + ", got " + got);
              }
            }
          }
        });
    assertNull(failure.get(), "the binary32 twin's answer");
  }
}
