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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;

import scala.jdk.javaapi.CollectionConverters;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.BoundReference;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecimalCompiler.Cut;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecimalCompiler.Pair;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaDecimalCompiler.Split;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.DecimalWords;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.ScaleDown;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.ConstDivide;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMatrixRuns;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaReference;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleRound;
import org.apache.spark.sql.types.DecimalType;

/**
 * Row 363's cut, read from Spark's resolved types (`VARKA-363.md` 3 item 4, the compiler's
 * step), and the 128-bit callers' rounding at the IR level (3 items 1 and 2). {@link Cut} over
 * every ordered pair of the 779 decimal types, typed by Spark's own {@code Multiply} and
 * {@code Add}, reproduces `results/VARKA-363-shapes.txt`'s cut counts and its live and dead
 * checks under both settings, and the shapes the 128-bit arms take are exactly the cut products
 * of at most 38 operand digits and the cut sums of one scale, each cut by one digit with its
 * check dead. Then {@code cutSumWords} and {@code rounded}, over long columns, answer Spark's
 * {@code HALF_UP} at the bounds, the ties and seeded values through the reference evaluator,
 * which reads the rescale-down node by {@code BigInteger} division; its lowering is
 * {@code VarkaScaleDownSuite}'s. So are held the floor and the ceiling of an exact comparison.
 */
@VarkaSuite
public final class VarkaDecimalCutSuite {

  private record Census(int cut, int live, int taken, int takenPastOneDigit) { }

  private static NumericEvalContext context(boolean allowPrecisionLoss) {
    return NumericEvalContext$.MODULE$.apply(EvalMode$.MODULE$.LEGACY(), allowPrecisionLoss);
  }

  /** Every type pair's product, or its sum, under one setting. */
  private static Census sweep(boolean product, boolean allowPrecisionLoss) {
    int cut = 0;
    int live = 0;
    int taken = 0;
    int pastOne = 0;
    NumericEvalContext context = context(allowPrecisionLoss);
    for (int p1 = 1; p1 <= 38; p1++) {
      for (int s1 = 0; s1 <= p1; s1++) {
        var t1 = new DecimalType(p1, s1);
        for (int p2 = 1; p2 <= 38; p2++) {
          for (int s2 = 0; s2 <= p2; s2++) {
            var t2 = new DecimalType(p2, s2);
            var l = new BoundReference(0, t1, true);
            var r = new BoundReference(1, t2, true);
            var result = (DecimalType) (product ? new Multiply(l, r, context).dataType()
                : new Add(l, r, context).dataType());
            Optional<Cut> c = product ? Cut.ofProduct(t1, t2, result)
                : Cut.ofSum(t1, t2, result);
            if (c.isEmpty()) {
              continue;
            }
            cut++;
            live += c.get().checked() ? 1 : 0;
            boolean takes = product ? p1 + p2 <= 38 : s1 == s2;
            if (takes && !c.get().checked()) {
              taken++;
              pastOne += c.get().k() == 1 ? 0 : 1;
            }
          }
        }
      }
    }
    return new Census(cut, live, taken, pastOne);
  }

  @Test
  @DisplayName("the cut of every product and sum matches the shapes file, and the 128-bit arms "
      + "take one-digit cuts with a dead check alone")
  void typeSweep() {
    // results/VARKA-363-shapes.txt: products cut at 485478 pairs, 152913 live, under the
    // default and at 101270, 100529 live, under the setting false; class C sums at 234832 under
    // the default and none under false, 29568 of them live, a count the shapes file lacks, taken
    // from the same rule when this suite was written. The 128-bit arms: the 9616 cut products of
    // at most 128 bits and the 1024 class C sums of one scale, every one cut by one digit.
    assertEquals(new Census(485478, 152913, 9616, 0), sweep(true, true));
    assertEquals(new Census(101270, 100529, 0, 0), sweep(true, false));
    assertEquals(new Census(234832, 29568, 1024, 0), sweep(false, true));
    assertEquals(new Census(0, 0, 0, 0), sweep(false, false));
  }

  private record SplitCensus(int split, int splitUnchecked, int splitChecked, int digit,
      int guarded) { }

  /** Every ordered pair's split form under one setting, `VARKA-363.md` 11.4.6. */
  private static SplitCensus sweepSplit(boolean allowPrecisionLoss) {
    int split = 0;
    int unchecked = 0;
    int checked = 0;
    int digit = 0;
    int guarded = 0;
    NumericEvalContext context = context(allowPrecisionLoss);
    for (int p1 = 1; p1 <= 38; p1++) {
      for (int s1 = 0; s1 <= p1; s1++) {
        var t1 = new DecimalType(p1, s1);
        for (int p2 = 1; p2 <= 38; p2++) {
          for (int s2 = 0; s2 <= p2; s2++) {
            var t2 = new DecimalType(p2, s2);
            var result = (DecimalType) new Add(new BoundReference(0, t1, true),
                new BoundReference(1, t2, true), context).dataType();
            Optional<Split> form = Cut.ofSplit(t1, t2, result);
            if (form.isEmpty()) {
              continue;
            }
            switch (form.get().form()) {
              case SPLIT -> {
                split++;
                if (form.get().checked()) {
                  checked++;
                } else {
                  unchecked++;
                }
              }
              case DIGIT -> digit++;
              case GUARDED -> guarded++;
            }
          }
        }
      }
    }
    return new SplitCensus(split, unchecked, checked, digit, guarded);
  }

  @Test
  @DisplayName("the split form of every ordered pair of decimal types takes 200720 pairs, "
      + "10912 the digit form and 22176 the guarded one, and none without precision loss")
  void splitSweep() {
    // `VARKA-363.md` 11.4.6: over the 606841 ordered pairs of the 779 types, the split form takes
    // 200720 (193328 with a dead check, 7392 with a live one), the digit form 10912 and the
    // guarded one 22176, every one of the last two checked alike (11.4.7, 11.4.8); with Spark's
    // setting off no sum is cut, so no pair is any form. Parts 363c2 and 363c3 change no number.
    assertEquals(new SplitCensus(200720, 193328, 7392, 10912, 22176), sweepSplit(true));
    assertEquals(new SplitCensus(0, 0, 0, 0, 0), sweepSplit(false));
  }

  // -------------------------------------------------------------------------------------------
  // The rounding over long columns: a, b as (lo, hi) at columns 0 to 3.
  // -------------------------------------------------------------------------------------------

  private static final BigInteger MAX38 = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);

  private static DeclineSink sink() {
    return new DeclineSink(CollectionConverters.asScala(List.<Attribute>of()).toSeq(),
        VarkaMatrixRuns.BASE);
  }

  private static Pair columns(int first, DecimalType type) {
    return new Pair(new ColumnRef(first, LaneType.LONG), new ColumnRef(first + 1, LaneType.LONG),
        type);
  }

  /** The pair's value over {@code row}, the words read through the reference evaluator. */
  private static BigInteger value(Pair p, long[] row, DeclineSink sink) {
    long[] lits = sink.longLiteralValues().stream().mapToLong(Long::longValue).toArray();
    boolean[] isNull = new boolean[row.length];
    long lo = VarkaReference.longValue(p.lo(), row, isNull, lits).orElseThrow();
    long hi = VarkaReference.longValue(p.hi(), row, isNull, lits).orElseThrow();
    return new DecimalWords(lo, hi).value();
  }

  private static BigInteger halfUp(BigInteger v, int k) {
    return new BigDecimal(v).movePointLeft(k).setScale(0, RoundingMode.HALF_UP)
        .toBigIntegerExact();
  }

  /** Values within {@code bound}, both signs: the bound, ties at one digit and seeded draws. */
  private static List<BigInteger> values(BigInteger bound, Random r) {
    var out = new ArrayList<BigInteger>();
    for (long v : new long[] {0, 1, 5, 14, 15, 16, 25, 95, 94, 96}) {
      out.add(BigInteger.valueOf(v));
    }
    out.add(bound);
    out.add(bound.subtract(BigInteger.ONE));
    out.add(bound.divide(BigInteger.TEN).multiply(BigInteger.TEN).add(BigInteger.valueOf(5)));
    out.add(BigInteger.ONE.shiftLeft(64));
    out.add(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE));
    for (int i = 0; i < 200; i++) {
      out.add(new BigInteger(1 + r.nextInt(bound.bitLength()), r).min(bound));
    }
    var signed = new ArrayList<BigInteger>();
    for (BigInteger v : out) {
      signed.add(v);
      signed.add(v.negate());
    }
    return signed;
  }

  private static long[] words(BigInteger... vs) {
    long[] row = new long[2 * vs.length];
    for (int i = 0; i < vs.length; i++) {
      DecimalWords w = DecimalWords.of(vs[i]);
      row[2 * i] = w.lo();
      row[2 * i + 1] = w.hi();
    }
    return row;
  }

  @Test
  @DisplayName("a product of at most 38 digits rounds half up by one digit at the bound, the "
      + "ties and seeded values")
  void roundedProduct() {
    var type = new DecimalType(38, 15);
    Cut cut = Cut.ofProduct(new DecimalType(19, 8), new DecimalType(19, 8), type).orElseThrow();
    assertEquals(1, cut.k());
    DeclineSink sink = sink();
    Pair v = columns(0, type);
    VarkaVectorIR sign = new BitOp(BitOpKind.SHR, v.hi(), sink.longSlot(63));
    Pair q = VarkaDecimalCompiler.rounded(v.lo(), v.hi(), sign, cut, type, sink);
    for (BigInteger x : values(cut.bound(), new Random(3631))) {
      assertEquals(halfUp(x, 1), value(q, words(x), sink), () -> "at " + x);
    }
  }

  @Test
  @DisplayName("a sum or difference of one scale past 38 digits rounds half up by one digit, "
      + "its 129th bit read from the words")
  void roundedSum() {
    var t = new DecimalType(38, 10);
    var type = new DecimalType(38, 9);
    Cut cut = Cut.ofSum(t, t, type).orElseThrow();
    assertEquals(1, cut.k());
    var r = new Random(3632);
    List<BigInteger> xs = values(MAX38, r);
    for (IntOp op : new IntOp[] {IntOp.ADD, IntOp.SUB}) {
      DeclineSink sink = sink();
      Pair q = VarkaDecimalCompiler.cutSumWords(op, columns(0, t), columns(2, t), cut, type,
          sink);
      for (int i = 0; i < xs.size(); i++) {
        BigInteger x = xs.get(i);
        for (BigInteger y : List.of(xs.get((i * 7 + 3) % xs.size()), x, x.negate(), MAX38,
            MAX38.negate())) {
          BigInteger exact = op == IntOp.ADD ? x.add(y) : x.subtract(y);
          assertEquals(halfUp(exact, 1), value(q, words(x, y), sink),
              () -> op + " at " + x + ", " + y);
        }
      }
    }
  }

  /** Values of {@code p} digits about the multiples of {@code 10^k}, both signs, and seeded. */
  private static List<BigInteger> aboutMultiples(int p, int k, Random r) {
    BigInteger most = BigInteger.TEN.pow(p).subtract(BigInteger.ONE);
    BigInteger d = BigInteger.TEN.pow(k);
    var out = new ArrayList<BigInteger>();
    for (BigInteger m : List.of(BigInteger.ZERO, d, most.divide(d).multiply(d), most,
        new BigInteger(most.bitLength(), r), new BigInteger(most.bitLength(), r))) {
      for (int step = -1; step <= 1; step++) {
        BigInteger v = m.add(BigInteger.valueOf(step));
        if (v.abs().compareTo(most) <= 0) {
          out.add(v);
          out.add(v.negate());
        }
      }
    }
    return out;
  }

  @Test
  @DisplayName("the floor and the ceiling of an exact comparison are Spark's at every k, over "
      + "two words and over one long, at the multiples, next to them and at the bound")
  void exactBounds() {
    var type = new DecimalType(38, 0);
    var r = new Random(810);
    for (int p : new int[] {1, 9, 15, 16, 17, 18, 19, 28, 38}) {
      for (int k = 1; k <= p; k++) {
        List<BigInteger> xs = aboutMultiples(p, k, r);
        for (boolean ceiling : new boolean[] {false, true}) {
          DeclineSink sink = sink();
          Pair x = columns(0, type);
          var forms = new ArrayList<Pair>();
          forms.add(VarkaDecimalCompiler.flooredPair(x, p, k, ceiling, type, sink));
          if (p <= 18) {
            VarkaVectorIR q = VarkaDecimalCastCompiler.flooredQuotient(x.lo(), p, k, ceiling,
                sink);
            forms.add(new Pair(q, new BitOp(BitOpKind.SHR, q, sink.longSlot(63)), type));
          }
          RoundingMode mode = ceiling ? RoundingMode.CEILING : RoundingMode.FLOOR;
          for (BigInteger v : xs) {
            BigInteger spark = new BigDecimal(v, k).setScale(0, mode).unscaledValue();
            for (Pair form : forms) {
              assertEquals(spark, value(form, words(v), sink),
                  mode + " of " + v + " at p = " + p + ", k = " + k);
            }
          }
        }
      }
    }
  }

  /** The guard over the value the long form {@code q} shifts, or null where it has none. */
  private static GuardedRange guardOf(VarkaVectorIR q) {
    var biased = (IntArith) ((ConstDivide) q).child();
    return ((BitOp) biased.left()).left() instanceof GuardedRange g ? g : null;
  }

  @Test
  @DisplayName("the long form of the bound is guarded at twelve (p, k), and keeps its dividend "
      + "below 2^52 at both ends of the guard")
  void guardedBounds() {
    for (boolean ceiling : new boolean[] {false, true}) {
      int guarded = 0;
      for (int p = 1; p <= 18; p++) {
        for (int k = 1; k <= p; k++) {
          DeclineSink sink = sink();
          VarkaVectorIR q = VarkaDecimalCastCompiler.flooredQuotient(
              new ColumnRef(0, LaneType.LONG), p, k, ceiling, sink);
          GuardedRange guard = guardOf(q);
          if (guard == null) {
            continue;
          }
          guarded++;
          long lift = ceiling ? BigInteger.TEN.pow(k).longValueExact() - 1 : 0;
          long[] lits = sink.longLiteralValues().stream().mapToLong(Long::longValue).toArray();
          for (long x : new long[] {guard.lo(), guard.hi()}) {
            long dividend = VarkaReference.longValue(((ConstDivide) q).child(),
                new long[] {x - lift}, new boolean[1], lits).orElseThrow();
            assertTrue(Math.abs(dividend) < ConstDivide.EXACT_DIVIDEND_BOUND,
                "p = " + p + ", k = " + k + ": " + dividend);
          }
        }
      }
      assertEquals(12, guarded);
    }
  }

  /**
   * The wide cut's guard over {@link ScaleDown} at {@code k = 14} (`VARKA-363.md` 11.4.5): the
   * magnitude {@code 10^52 - 5 * 10^13} rounds to {@code 10^38} and sets it, one less rounds to
   * {@code 10^38 - 1} and does not, and {@code 2^128 * 10^14} rounds to {@code 2^128}, whose low
   * pair is zero, so only the quotient's upper words catch it. A check that read the low pair
   * alone would pass the last value, arrow-rs's defect.
   */
  @Test
  @DisplayName("the wide cut's guard at k = 14 sets at 10^52 - 5 * 10^13 and not at one less, "
      + "and reads the quotient's upper words")
  void wideCutGuard() {
    int k = 14;
    BigInteger bound = MAX38.multiply(MAX38);
    DeclineSink sink = sink();
    List<VarkaVectorIR> magnitude = List.of(
        new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG),
        new ColumnRef(2, LaneType.LONG), new ColumnRef(3, LaneType.LONG));
    var q = new VarkaVectorIR[4];
    for (int word = 0; word < 4; word++) {
      q[word] = new ScaleDown(magnitude, k, bound, ScaleRound.HALF_UP, word);
    }
    VarkaVectorIR over = VarkaDecimalCompiler.wideCutOver(q[0], q[1], q[2], q[3],
        new DecimalType(38, 6), sink);
    long[] lits = sink.longLiteralValues().stream().mapToLong(Long::longValue).toArray();
    BigInteger half = BigInteger.TEN.pow(13).multiply(BigInteger.valueOf(5));
    BigInteger n = BigInteger.TEN.pow(52).subtract(half);
    assertTrue(guard(over, n, lits), "10^52 - 5 * 10^13 must round to 10^38 and set the guard");
    assertFalse(guard(over, n.subtract(BigInteger.ONE), lits), "one less must round to 10^38 - 1");
    BigInteger wrapped = BigInteger.ONE.shiftLeft(128).multiply(BigInteger.TEN.pow(14));
    assertTrue(guard(over, wrapped, lits),
        "2^128 * 10^14 must set the guard through the quotient's word 2");
    assertFalse(guard(over, MAX38, lits), "10^38 - 1 rounds below the bound and is not set");
  }

  /**
   * The wide cut's guard takes its bound from the product's type: at {@code DECIMAL(p, s)} it is
   * clear at {@code 10^p - 1}, set at {@code 10^p} (the first value past the type), and set at
   * {@code 2^128}, which only the quotient's upper words see. At 38 digits it is the bound the
   * guard always had.
   */
  @Test
  @DisplayName("the wide cut's guard is clear at 10^p - 1 and set at 10^p of the product's "
      + "type, p = 38 and p = 30")
  void wideCutGuardFollowsTheType() {
    for (int p : new int[] {38, 30}) {
      DeclineSink sink = sink();
      var q = new VarkaVectorIR[4];
      for (int word = 0; word < 4; word++) {
        q[word] = new ColumnRef(word, LaneType.LONG);
      }
      VarkaVectorIR over = VarkaDecimalCompiler.wideCutOver(q[0], q[1], q[2], q[3],
          new DecimalType(p, 6), sink);
      long[] lits = sink.longLiteralValues().stream().mapToLong(Long::longValue).toArray();
      BigInteger bound = BigInteger.TEN.pow(p);
      assertFalse(guard(over, bound.subtract(BigInteger.ONE), lits), "10^" + p + " - 1");
      assertTrue(guard(over, bound, lits), "10^" + p);
      assertTrue(guard(over, BigInteger.ONE.shiftLeft(128), lits), "2^128 at p = " + p);
    }
  }

  /** Whether the guard word {@code over} is nonzero over the 256-bit magnitude {@code m}. */
  private static boolean guard(VarkaVectorIR over, BigInteger m, long[] lits) {
    BigInteger mask = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    long[] row = new long[4];
    for (int word = 0; word < 4; word++) {
      row[word] = m.shiftRight(64 * word).and(mask).longValue();
    }
    return VarkaReference.longValue(over, row, new boolean[4], lits).orElseThrow() != 0;
  }
}
