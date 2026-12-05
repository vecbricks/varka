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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.PairMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.WordConst;

/**
 * {@link PairMul}'s lowered network against {@link BigInteger}'s product (`VARKA-362.md` 3
 * items 2 and 3), evaluated by the reference over four long columns, the words of {@code x} and
 * {@code y}: form N's two words modulo {@code 2^128}, for two pairs and for a pair by a long.
 * Form N needs no check of its own beside the product: it is the product modulo {@code 2^128},
 * which is the product itself where {@code p1 + p2 <= 38} (`VARKA-362.md` 11.4.2); its proof
 * layer is part 362a3's. Every 128-bit pattern is a valid operand of the network, so the
 * operands are seeded patterns of every bit length at both signs, beside the limb edges
 * ({@code 0}, {@code 1}, {@code 2^31} and {@code 2^32 - 1} in each limb), the decimal bounds
 * {@code +-(10^38 - 1)}, the pattern extremes {@code -2^127} and {@code 2^127 - 1}, and the
 * row's named draws {@code (2^64 - 1) * (2^34 - 1)} and {@code 2^112 * 2^112}. One test emits
 * the node's kernel over null columns, for the null rule.
 */
@VarkaSuite
public final class VarkaPairMulSuite {

  private static final BigInteger TWO64 = BigInteger.ONE.shiftLeft(64);

  /** The edges of one operand, every one a 128-bit pattern. */
  private static List<BigInteger> edges() {
    var out = new ArrayList<BigInteger>();
    for (long limb : new long[] {0L, 1L, 1L << 31, 0xFFFFFFFFL}) {
      for (int k = 0; k < 4; k++) {
        BigInteger v = BigInteger.valueOf(limb).shiftLeft(32 * k);
        out.add(v);
        out.add(v.negate());
      }
    }
    BigInteger max38 = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    out.add(max38);
    out.add(max38.negate());
    out.add(BigInteger.ONE.shiftLeft(127).negate());
    out.add(BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE));
    out.add(TWO64.subtract(BigInteger.ONE));
    out.add(BigInteger.ONE.shiftLeft(34).subtract(BigInteger.ONE));
    out.add(BigInteger.ONE.shiftLeft(112));
    return out;
  }

  /** A seeded 128-bit pattern of any bit length, either sign. */
  private static BigInteger draw(Random r) {
    BigInteger v = new BigInteger(1 + r.nextInt(127), r);
    return r.nextBoolean() ? v.negate() : v;
  }

  /** {@code v}'s 128-bit pattern read signed, the value the kernel holds for it. */
  private static BigInteger signed(BigInteger v) {
    BigInteger u = v.mod(BigInteger.ONE.shiftLeft(128));
    return u.testBit(127) ? u.subtract(BigInteger.ONE.shiftLeft(128)) : u;
  }

  /** The pairs of operands: every pair of the edges, then seeded ones, each read signed. */
  private static List<BigInteger[]> operands() {
    var out = new ArrayList<BigInteger[]>();
    List<BigInteger> e = edges();
    for (BigInteger x : e) {
      for (BigInteger y : e) {
        out.add(new BigInteger[] {signed(x), signed(y)});
      }
    }
    var r = new Random(362);
    for (int i = 0; i < 20000; i++) {
      out.add(new BigInteger[] {draw(r), draw(r)});
    }
    return out;
  }

  private static long[] words(BigInteger x, BigInteger y) {
    return new long[] {x.longValue(), x.shiftRight(64).longValue(), y.longValue(),
        y.shiftRight(64).longValue()};
  }

  /**
   * The node's word over columns 0 to 3, {@code y}'s high word its sign under a long
   * right.
   */
  private static PairMul node(int word, boolean rightLong) {
    VarkaVectorIR yLo = new ColumnRef(2, LaneType.LONG);
    VarkaVectorIR yHi = rightLong ? new BitOp(BitOpKind.SHR, yLo, new WordConst(63))
        : new ColumnRef(3, LaneType.LONG);
    return new PairMul(new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG), yLo,
        yHi, 2, word, rightLong);
  }

  private static long eval(VarkaVectorIR n, long[] row) {
    return VarkaReference.longValue(n, row, new boolean[4], new long[0]).orElseThrow();
  }

  private static void checkForm(boolean rightLong) {
    for (int word = 0; word < 2; word++) {
      PairMul n = node(word, rightLong);
      VarkaVectorIR lowered = VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE, Set.of());
      for (BigInteger[] xy : operands()) {
        BigInteger y = rightLong ? BigInteger.valueOf(xy[1].longValue()) : xy[1];
        long want = xy[0].multiply(y).shiftRight(64 * word).longValue();
        long[] row = words(xy[0], y);
        int w = word;
        assertEquals(want, eval(n, row), () -> "reference " + n + " at " + xy[0] + ", " + y);
        assertEquals(want, eval(lowered, row), () -> "lowered word " + w + " at " + xy[0]
            + " * " + y);
      }
    }
  }

  @Test
  @DisplayName("form N's two words are the product modulo 2^128, a pair by a pair")
  void pairByPair() {
    checkForm(false);
  }

  @Test
  @DisplayName("form N's two words are the product modulo 2^128, a pair by a long")
  void pairByLong() {
    checkForm(true);
  }

  @Test
  @DisplayName("a word is null where any of the four operand words is, read by it or not")
  void nullWhereAnyOperandWordIsNull() {
    for (int word = 0; word < 2; word++) {
      for (int nullAt = 0; nullAt < 4; nullAt++) {
        List<VarkaVectorIR> roots = List.of(node(word, false));
        int length = 24;
        boolean[][] nulls = new boolean[4][length];
        long[][] data = new long[4][length];
        var random = new Random(word * 4L + nullAt);
        for (int i = 0; i < length; i++) {
          for (int col = 0; col < 4; col++) {
            data[col][i] = random.nextLong();
          }
          nulls[nullAt][i] = i % 3 != 2;     // null on two rows in three, valid on the rest
        }
        var batch = new VarkaKernelChecks.LongBatch(length, nulls, data, false);
        var e = VarkaEmitterFixtures.emit(roots, 4, 0, VarkaDecimalPairSuite.DEEP);
        assertTrue(VarkaKernelChecks.runAndCompareLong("word " + word + ", null in column "
            + nullAt, e.className(), e.bytes(), roots, 4, new long[0], batch, false, null));
      }
    }
    // A long right: word 1, the null rule over yHi = yLo >> 63 (valid where yLo is), with the
    // null in each of the three real columns in turn.
    for (int nullAt : new int[] {0, 1, 2}) {
      List<VarkaVectorIR> roots = List.of(node(1, true));
      int length = 24;
      boolean[][] nulls = new boolean[4][length];
      long[][] data = new long[4][length];
      var random = new Random(100 + nullAt);
      for (int i = 0; i < length; i++) {
        for (int col = 0; col < 4; col++) {
          data[col][i] = random.nextLong();
        }
        nulls[nullAt][i] = i % 3 != 2;
      }
      var batch = new VarkaKernelChecks.LongBatch(length, nulls, data, false);
      var e = VarkaEmitterFixtures.emit(roots, 4, 0, VarkaDecimalPairSuite.DEEP);
      assertTrue(VarkaKernelChecks.runAndCompareLong("long right, null in column "
          + nullAt, e.className(), e.bytes(), roots, 4, new long[0], batch, false, null));
    }
    // And the reference: one null operand word nulls the word, whichever it is.
    for (int nullAt = 0; nullAt < 4; nullAt++) {
      boolean[] isNull = new boolean[4];
      isNull[nullAt] = true;
      assertTrue(VarkaReference.longValue(node(0, false), new long[] {5, 7, 11, 13}, isNull,
          new long[0]).isEmpty(), "reference, null in column " + nullAt);
    }
  }

  @Test
  @DisplayName("the canonical text parses back, with and without a long right")
  void canonicalTextParsesBack() {
    for (boolean rightLong : new boolean[] {false, true}) {
      for (int word = 0; word < 2; word++) {
        PairMul n = node(word, rightLong);
        String text = VarkaVectorIR.canonical(n);
        assertTrue(text.startsWith("(pmul2:" + word + (rightLong ? ":l" : "") + " "), text);
        assertEquals(n, VarkaCanonicalIr.parse(text), text);
      }
    }
  }
}
