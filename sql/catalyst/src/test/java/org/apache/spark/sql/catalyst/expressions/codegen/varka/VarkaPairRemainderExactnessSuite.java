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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalWordSuite.Answer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaPairRemainderSuite.Batch;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * {@link VarkaPairRemainderLowering}'s answers at the edges its error bound rests on
 * (`m8/VARKA-577.md` 3.1): the kernel's two words against {@link BigInteger} over pairs chosen
 * where an estimate's error would show, up to {@code 10^38 - 1}. The lowering's bound is
 * {@code 2^127 - 1}, but a {@code DECIMAL(38)} column's slot check declines a value at or past
 * {@code 10^38} before the remainder sees it, so the draws stop at the decimal's own bound.
 *
 * <p>The families: a dividend at the top of the range over a divisor of 1, 2, 3 or near
 * {@code 2^k}; a quotient at {@code 2^j +- d} or with the all-ones 53-bit mantissa shifted by
 * {@code j}, the largest shift 74 among them; a dividend one below, at and one above a multiple
 * of the divisor; and uniform bit patterns of random lengths, runs of ones and zeros. Signs are
 * drawn.
 */
@VarkaSuite(ownJvm = true, watchdogMinutes = 20)
public final class VarkaPairRemainderExactnessSuite {

  /** The draws of each kernel. */
  private static final int DRAWS = 200_000;
  private static final int BATCH = 4096;
  private static final BigInteger TOP = BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
  private static final BigInteger MAX38 = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
  private static final int[] WIDTHS = {1, 4, 8};

  private static BigInteger pow2(int k) {
    return BigInteger.ONE.shiftLeft(k);
  }

  private static BigInteger signed(Random r, BigInteger magnitude) {
    return r.nextBoolean() ? magnitude : magnitude.negate();
  }

  /** A magnitude of {@code bits} bits with a pattern: uniform, runs of ones, or one-hot-ish. */
  private static BigInteger pattern(Random r, int bits) {
    BigInteger v;
    switch (r.nextInt(5)) {
      case 0 -> v = pow2(bits).subtract(BigInteger.ONE);
      case 1 -> v = pow2(bits - 1).add(BigInteger.valueOf(r.nextInt(5)));
      case 2 -> {
        v = BigInteger.ZERO;
        int at = bits;
        while (at > 0) {
          int run = 1 + r.nextInt(Math.min(at, 40));
          v = v.shiftLeft(run);
          if (r.nextBoolean()) {
            v = v.add(pow2(run).subtract(BigInteger.ONE));
          }
          at -= run;
        }
      }
      default -> v = new BigInteger(bits, r);
    }
    return v.signum() == 0 ? BigInteger.ONE : v;
  }

  private static BigInteger near(Random r, BigInteger v, int spread) {
    return v.add(BigInteger.valueOf(r.nextInt(2 * spread + 1) - spread));
  }

  /** Clamps a magnitude into {@code [1, bound]} by reducing it, keeping its low bits. */
  private static BigInteger fit(BigInteger v, BigInteger bound) {
    BigInteger a = v.abs();
    if (a.signum() == 0) {
      return BigInteger.ONE;
    }
    return a.compareTo(bound) > 0 ? a.mod(bound).max(BigInteger.ONE) : a;
  }

  /** One pair of the draw {@code i}, both within {@code +-bound}, the divisor not zero. */
  static BigInteger[] draw(Random r, int i, BigInteger bound) {
    int bits = bound.bitLength();
    BigInteger x;
    BigInteger y;
    switch (i % 12) {
      case 0 -> {
        x = bound.subtract(BigInteger.valueOf(r.nextInt(4)));
        y = BigInteger.valueOf(1 + r.nextInt(3));
      }
      case 1 -> {
        x = near(r, bound, 3);
        y = near(r, bound.divide(BigInteger.valueOf(1 + r.nextInt(4))), 3);
      }
      case 2 -> {
        x = pattern(r, 1 + r.nextInt(bits));
        y = near(r, pow2(1 + r.nextInt(bits - 1)), 3);
      }
      case 3 -> {
        // A quotient near a power of two.
        y = pattern(r, 1 + r.nextInt(bits - 1));
        int room = Math.max(1, bound.divide(y).bitLength() - 1);
        BigInteger q = near(r, pow2(r.nextInt(room)), 2).max(BigInteger.ONE);
        BigInteger t = switch (r.nextInt(4)) {
          case 0 -> BigInteger.ZERO;
          case 1 -> BigInteger.ONE;
          case 2 -> y.subtract(BigInteger.ONE);
          default -> y.subtract(BigInteger.TWO).max(BigInteger.ZERO);
        };
        x = q.multiply(y).add(t);
      }
      case 4 -> {
        // A quotient with the all-ones 53-bit mantissa, or one past it, shifted by j.
        y = pattern(r, 1 + r.nextInt(60));
        int room = Math.max(0, bound.divide(y).bitLength() - 54);
        BigInteger m = near(r, pow2(53), 2).subtract(BigInteger.ONE).max(BigInteger.ONE);
        BigInteger q = m.shiftLeft(room == 0 ? 0 : r.nextInt(room + 1));
        x = q.multiply(y).add(near(r, BigInteger.ZERO, 1).abs().min(y.subtract(BigInteger.ONE)));
      }
      case 5 -> {
        // Just below, at and above a multiple.
        y = pattern(r, 1 + r.nextInt(bits - 1));
        BigInteger q = pattern(r, 1 + r.nextInt(Math.max(1, bound.divide(y).bitLength() - 1)));
        x = q.multiply(y).add(BigInteger.valueOf(r.nextInt(3) - 1));
      }
      case 6 -> {
        // The largest shifts: a small divisor under a dividend near the top.
        y = pattern(r, 1 + r.nextInt(8));
        x = near(r, pattern(r, bits - r.nextInt(3)), 2);
      }
      case 7 -> {
        x = pattern(r, 1 + r.nextInt(bits));
        y = pattern(r, 1 + r.nextInt(bits));
      }
      case 8 -> {
        // A divisor just above half, a third and a quarter of the dividend.
        x = pattern(r, 1 + r.nextInt(bits));
        y = near(r, x.divide(BigInteger.valueOf(2 + r.nextInt(3))), 2);
      }
      case 9 -> {
        x = bound;
        y = near(r, pow2(r.nextInt(bits)), 2);
      }
      case 10 -> {
        y = pattern(r, 1 + r.nextInt(bits));
        x = y.multiply(pow2(r.nextInt(Math.max(1, bound.divide(y).bitLength()))))
            .add(near(r, BigInteger.ZERO, 2));
      }
      default -> {
        x = new BigInteger(bits, r);
        y = new BigInteger(1 + r.nextInt(bits), r);
      }
    }
    return new BigInteger[] {signed(r, fit(x, bound)), signed(r, fit(y, bound))};
  }

  /** Runs {@link #DRAWS} draws through {@code kernel}, returning the first mismatch or null. */
  private static String sweep(DivKind kind, VarkaFusedKernel kernel, long seed, String where) {
    var r = new Random(seed);
    for (int done = 0; done < DRAWS; done += BATCH) {
      int from = done;
      int n = Math.min(BATCH, DRAWS - done);
      List<BigInteger[]> pairs =
          IntStream.range(0, n).mapToObj(i -> draw(r, from + i, MAX38)).toList();
      Answer got = Batch.of(pairs, 0, n, false).run(kernel, 2);
      if (got.status() != 0) {
        return where + ": declined with status " + got.status();
      }
      for (int i = 0; i < n; i++) {
        BigInteger x = pairs.get(i)[0];
        BigInteger y = pairs.get(i)[1];
        BigInteger want = VarkaPairRemainderSuite.spark(kind, x, y);
        BigInteger answer = new DecimalWords(got.values()[0][i], got.values()[1][i]).value();
        if (!answer.equals(want)) {
          return where + ", seed " + seed + ", draw " + (from + i) + ": " + kind + " of " + x
              + " by " + y + " is " + want + ", the kernel answers " + answer;
        }
      }
    }
    return null;
  }

  private static String sweepAll(DivKind kind) {
    var loaded = new ArrayList<VarkaEmitterFixtures.Loaded>();
    try {
      for (int lanes : WIDTHS) {
        VarkaFusedKernel k = VarkaPairRemainderSuite.kernel(
            VarkaPairRemainderSuite.roots(kind, Overflow.WRAP), lanes, loaded);
        String m = sweep(kind, k, 4242L + lanes + 100L * kind.ordinal(),
            kind + " at " + lanes + " lanes");
        if (m != null) {
          return m;
        }
      }
    } finally {
      loaded.forEach(l -> l.loader().release());
    }
    return null;
  }

  @Test
  @DisplayName("x % y and pmod(x, y) are exact at the edges of a 38-digit decimal")
  void exactWithinDecimal38() {
    assertNull(sweepAll(DivKind.REM));
    assertNull(sweepAll(DivKind.PMOD));
  }

  @Test
  @DisplayName("the draws reach the corners they are named for")
  void drawsReachTheirCorners() {
    var r = new Random(1);
    boolean bTop = false;
    boolean unit = false;
    boolean bigShift = false;
    for (int i = 0; i < 20_000; i++) {
      BigInteger[] p = draw(r, i, TOP);
      bTop |= p[0].abs().bitLength() == 127;
      unit |= p[1].abs().equals(BigInteger.ONE);
      bigShift |= p[0].abs().divide(p[1].abs()).bitLength() >= 120;
    }
    assertTrue(bTop && unit && bigShift, "top " + bTop + ", unit " + unit + ", shift " + bigShift);
  }
}
