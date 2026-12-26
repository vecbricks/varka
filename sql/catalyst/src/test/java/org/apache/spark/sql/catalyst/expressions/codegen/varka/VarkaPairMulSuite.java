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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalLowering.PlantedFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.PairMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.PairMul.Sign;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;

/**
 * {@link PairMul}'s lowered networks against {@link BigInteger}'s product (`VARKA-362.md` 3
 * items 2 and 3), evaluated by the reference over four long columns, the words of {@code x} and
 * {@code y}: form N's two words modulo {@code 2^128} and form C's four, the exact 256-bit column
 * sum (11.4.3), for two pairs and for a pair by a long. Form N needs no check of its own beside
 * the product: it is the product modulo {@code 2^128}, which is the product itself where
 * {@code p1 + p2 <= 38} (11.4.2); its proof layer is part 362a3's. Form C's proof layers are
 * part 362b3, January 2027, by the owner's decision E1 of 28 November 2026. Every 128-bit
 * pattern is a valid operand of the networks, so the operands are seeded patterns of every bit
 * length at both signs, beside the limb edges ({@code 0}, {@code 1}, {@code 2^31} and
 * {@code 2^32 - 1} in each limb), the decimal bounds {@code +-(10^38 - 1)}, the pattern extremes
 * {@code -2^127} and {@code 2^127 - 1}, and the row's named draws {@code (2^64 - 1) * (2^34 - 1)}
 * and {@code 2^112 * 2^112}. One test emits the node's kernel over null columns, for the null
 * rule. The unsigned form, which part 363b2 builds over magnitudes, has two tests of its own: its
 * four words against the {@code BigInteger} product of the operands read unsigned, and its
 * canonical text's {@code :u} round trip.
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
   * The node's word over columns 0 to 3, {@code y}'s high word its sign under a long right, and
   * under {@code UNSIGNED} a long right's the magnitude pair's own high word: zero on every
   * valid lane and valid exactly where {@code yLo} is (`VARKA-363.md` 11.4.5).
   */
  private static PairMul node(int words, int word, boolean rightLong, Sign sign) {
    VarkaVectorIR yLo = new ColumnRef(2, LaneType.LONG);
    VarkaVectorIR yHi;
    if (!rightLong) {
      yHi = new ColumnRef(3, LaneType.LONG);
    } else if (sign == Sign.UNSIGNED) {
      yHi = new BitOp(BitOpKind.AND, yLo, new WordConst(0));
    } else {
      yHi = new BitOp(BitOpKind.SHR, yLo, new WordConst(63));
    }
    return new PairMul(new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG), yLo,
        yHi, words, word, rightLong, sign);
  }

  /** The signed node, the form every caller but part 363b2 builds. */
  private static PairMul node(int words, int word, boolean rightLong) {
    return node(words, word, rightLong, Sign.TWOS);
  }

  private static long eval(VarkaVectorIR n, long[] row) {
    return VarkaReference.longValue(n, row, new boolean[4], new long[0]).orElseThrow();
  }

  private static void checkForm(int words, boolean rightLong) {
    for (int word = 0; word < words; word++) {
      PairMul n = node(words, word, rightLong);
      VarkaVectorIR lowered = VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE, Set.of());
      for (BigInteger[] xy : operands()) {
        BigInteger y = rightLong ? BigInteger.valueOf(xy[1].longValue()) : xy[1];
        long want = xy[0].multiply(y).shiftRight(64 * word).longValue();
        long[] row = words(xy[0], y);
        int w = word;
        assertEquals(want, eval(n, row), () -> "reference " + n + " at " + xy[0] + ", " + y);
        assertEquals(want, eval(lowered, row), () -> "lowered word " + w + " of " + words
            + " at " + xy[0] + " * " + y);
      }
    }
  }

  /**
   * One four-word product checked against {@link BigInteger}, word by word, by the reference
   * and by the lowered network.
   */
  private static void checkProduct(BigInteger x, BigInteger y) {
    long[] row = words(x, y);
    for (int word = 0; word < 4; word++) {
      PairMul n = node(4, word, false);
      int w = word;
      long want = x.multiply(y).shiftRight(64 * word).longValue();
      assertEquals(want, eval(n, row), () -> "reference " + n + " at " + x + ", " + y);
      assertEquals(want, eval(VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE, Set.of()),
          row), () -> "lowered word " + w + " at " + x + " * " + y);
    }
  }

  /** The pairs of unsigned operands: 362a1's edges read unsigned, then 20000 seeded pairs. */
  private static List<BigInteger[]> unsignedOperands() {
    BigInteger one28 = BigInteger.ONE.shiftLeft(128);
    var e = new ArrayList<BigInteger>();
    for (BigInteger v : edges()) {
      e.add(v.mod(one28));
    }
    var out = new ArrayList<BigInteger[]>();
    for (BigInteger x : e) {
      for (BigInteger y : e) {
        out.add(new BigInteger[] {x, y});
      }
    }
    var r = new Random(363);
    for (int i = 0; i < 20000; i++) {
      out.add(new BigInteger[] {draw(r).mod(one28), draw(r).mod(one28)});
    }
    return out;
  }

  /**
   * The unsigned product's four words against {@link BigInteger}, by the reference and by the
   * lowered network, read as magnitudes. A long right's {@code y} is one unsigned 64-bit word.
   */
  private static void checkUnsigned(boolean rightLong) {
    // The sign survives withChildren, the rebuild the lowering does over changed children.
    PairMul base = node(4, 0, rightLong, Sign.UNSIGNED);
    VarkaVectorIR[] kids = VarkaVectorIR.childrenOf(base);
    kids[0] = new ColumnRef(4, LaneType.LONG);
    assertEquals(Sign.UNSIGNED, ((PairMul) VarkaVectorIR.withChildren(base, kids)).sign(),
        "withChildren keeps the unsigned sign");
    for (BigInteger[] xy : unsignedOperands()) {
      BigInteger x = xy[0];
      BigInteger y = rightLong ? xy[1].mod(TWO64) : xy[1];
      long[] row = words(x, y);
      for (int word = 0; word < 4; word++) {
        PairMul n = node(4, word, rightLong, Sign.UNSIGNED);
        VarkaVectorIR lowered = VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE, Set.of());
        long want = x.multiply(y).shiftRight(64 * word).longValue();
        int w = word;
        assertEquals(want, eval(n, row), () -> "reference " + n + " at " + x + ", " + y);
        assertEquals(want, eval(lowered, row), () -> "lowered word " + w + " at " + x + " * "
            + y);
      }
    }
  }

  /**
   * arrow-rs's 29 carry corners (`READING_ARROW_RS.md` 3, item 4), each as a signed 128-bit
   * operand pattern. Form C multiplies pairs of 128-bit values, while the reading's corners are
   * 256-bit, so each corner enters as its low and its high 128-bit half: the halves are
   * {@code i128::MAX}, {@code i128::MIN}, {@code u128::MAX} and the powers of two around them,
   * the boundaries a carry crosses.
   */
  private static List<BigInteger> carryCorners() {
    BigInteger one = BigInteger.ONE;
    BigInteger minusOne = one.negate();
    BigInteger u128Max = one.shiftLeft(128).subtract(one);
    BigInteger i128Max = one.shiftLeft(127).subtract(one);
    BigInteger i128Min = one.shiftLeft(127).negate();
    BigInteger i256Min = one.shiftLeft(255).negate();
    BigInteger i256Max = one.shiftLeft(255).subtract(one);
    // The reading's 29 i256 values, in its order (arrow-buffer's `test_i256`).
    List<BigInteger> i256 = List.of(
        BigInteger.ZERO, one, minusOne, BigInteger.ZERO, one,
        one.shiftLeft(1), one.shiftLeft(1).negate(),
        parts(u128Max, one), parts(u128Max, minusOne),
        parts(BigInteger.ZERO, one), parts(BigInteger.ZERO, minusOne),
        parts(one, minusOne), parts(one, one),
        parts(BigInteger.ZERO, i128Max), parts(BigInteger.ZERO, i128Min),
        parts(one, i128Max), parts(one, i128Min),
        parts(u128Max, i128Min),
        parts(BigInteger.valueOf(100), BigInteger.valueOf(32)),
        i256Min, i256Max, i256Min.shiftRight(1), i256Max.shiftRight(1),
        one.shiftLeft(127), one.shiftLeft(128), one.shiftLeft(129),
        minusOne.shiftLeft(127), minusOne.shiftLeft(128), minusOne.shiftLeft(129));
    BigInteger two128 = one.shiftLeft(128);
    var out = new ArrayList<BigInteger>();
    for (BigInteger v : i256) {
      out.add(signed(v.and(two128.subtract(one))));
      out.add(signed(v.shiftRight(128)));
    }
    return out;
  }

  /** {@code hi * 2^128 + lo}, a 256-bit value from its halves as arrow's {@code from_parts}. */
  private static BigInteger parts(BigInteger lo, BigInteger hi) {
    return hi.shiftLeft(128).add(lo);
  }

  @Test
  @DisplayName("form N's two words are the product modulo 2^128, a pair by a pair")
  void pairByPair() {
    checkForm(2, false);
  }

  @Test
  @DisplayName("form N's two words are the product modulo 2^128, a pair by a long")
  void pairByLong() {
    checkForm(2, true);
  }

  @Test
  @DisplayName("form C's four words are the exact product, a pair by a pair and by a long")
  void columnSumWords() {
    checkForm(4, false);
    checkForm(4, true);
  }

  @Test
  @DisplayName("the unsigned form's four words are the exact product of two magnitudes")
  void unsignedProduct() {
    checkUnsigned(false);
    checkUnsigned(true);
  }

  @Test
  @DisplayName("(10^38 - 1)^2 is Trino's multiply256, all eight limbs")
  void tenPow38Squared() {
    BigInteger b = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
    long[] want = {0xecebbb8000000001L, 0xe0ff0ca0bc87870bL, 0x0764b4abe8652978L,
        0x161bcca7119915b5L};
    // The eight 32-bit limbs Trino's multiply256 names, low first.
    long[] limbs = {1L, 0xecebbb80L, 0xbc87870bL, 0xe0ff0ca0L, 0xe8652978L, 0x0764b4abL,
        0x119915b5L, 0x161bcca7L};
    long[] row = words(b, b);
    for (int word = 0; word < 4; word++) {
      PairMul n = node(4, word, false);
      VarkaVectorIR lowered = VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE, Set.of());
      assertEquals(want[word], eval(n, row), "reference word " + word);
      assertEquals(want[word], eval(lowered, row), "lowered word " + word);
    }
    BigInteger product = b.multiply(b);
    for (int limb = 0; limb < 8; limb++) {
      assertEquals(limbs[limb], product.shiftRight(32 * limb).longValue() & 0xFFFFFFFFL,
          "limb " + limb);
      assertEquals(limbs[limb], want[limb / 2] >>> (32 * (limb % 2)) & 0xFFFFFFFFL,
          "limb " + limb + " of the words");
    }
  }

  @Test
  @DisplayName("the carry corners and Trino's 128-bit products are exact at every word")
  void carryCornersAndTrinoProducts() {
    List<BigInteger> corners = carryCorners();
    for (BigInteger x : corners) {
      for (BigInteger y : corners) {
        checkProduct(x, y);
      }
    }
    // Trino's named 128-bit products (READING_TRINO_DECIMAL.md 10, item 2), in both signs.
    BigInteger m64 = TWO64.subtract(BigInteger.ONE);
    BigInteger m56 = BigInteger.ONE.shiftLeft(56).subtract(BigInteger.ONE);
    BigInteger ten24 = BigInteger.TEN.pow(24);
    List<BigInteger[]> named = List.of(
        new BigInteger[] {m64, m56},
        new BigInteger[] {new BigInteger("FFFFFF0096BFB800", 16),
            new BigInteger("39003539D9A51600", 16)},
        new BigInteger[] {BigInteger.valueOf(99999999999999L), ten24.negate()},
        new BigInteger[] {TWO64, TWO64},
        new BigInteger[] {m64, m64},
        new BigInteger[] {BigInteger.ONE.shiftLeft(126), BigInteger.valueOf(2)});
    for (BigInteger[] xy : named) {
      checkProduct(xy[0], xy[1]);
      checkProduct(xy[0].negate(), xy[1]);
      checkProduct(xy[0], xy[1].negate());
      checkProduct(xy[0].negate(), xy[1].negate());
    }
  }

  /**
   * The planted fault of row 504 (`VARKA-362.md` 3 item 3): column 1 summed in one word. The
   * row's draw {@code (2^64 - 1) * (2^34 - 1)} catches it, at a pair and at a long right, and so
   * does the first witness of each sign class `results/VARKA-362-planted-carry.txt` found, both
   * operands non-negative, one negative and both; the single limb product
   * {@code 2^112 * 2^112} does not, its column 1 empty, and only tests the top word.
   */
  @Test
  @DisplayName("the planted column-1 sum is caught by the named draw and a witness of each sign "
      + "class")
  void plantedColumnOne() {
    BigInteger a = TWO64.subtract(BigInteger.ONE);
    BigInteger b = BigInteger.ONE.shiftLeft(34).subtract(BigInteger.ONE);
    List<BigInteger[]> witnesses = List.of(new BigInteger[] {a, b},
        new BigInteger[] {new BigInteger("82651838483695924242833273797594487597"),
            new BigInteger("4091670389732483103571816729014115775")},
        new BigInteger[] {new BigInteger("96319027907003234012233180259590300615"),
            new BigInteger("-65704454891704867278286663596491128227")},
        new BigInteger[] {new BigInteger("-21550814784138061038930494365764864923"),
            new BigInteger("-68186517213248433483274424012153580169")});
    for (BigInteger[] xy : witnesses) {
      assertTrue(plantCaught(xy[0], xy[1], false), () -> "the plant missed " + xy[0] + " * "
          + xy[1]);
    }
    assertTrue(plantCaught(a, b, true), "the plant missed the named draw at a long right");
    BigInteger big = BigInteger.ONE.shiftLeft(112);
    assertTrue(!plantCaught(big, big, false), "2^112 * 2^112 has no column-1 carry");
  }

  /** Whether some word of form C with the column-1 plant differs from the unplanted one. */
  private static boolean plantCaught(BigInteger x, BigInteger y, boolean rightLong) {
    long[] row = words(x, y);
    for (int word = 0; word < 4; word++) {
      PairMul n = node(4, word, rightLong);
      VarkaVectorIR planted =
          VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE,
              Set.of(PlantedFault.COLUMN_ONE_ONE_WORD));
      if (eval(planted, row) != eval(VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE,
          Set.of()), row)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Form C's lowered top word against {@code VarkaEmitBudget.MAX_CHAIN_DEPTH}: the carry pass is
   * seven dependent adds after the column sums, so the top word is 22 deep by the analysis's
   * count (a leaf 0) and past the emitter's 16-level cap; form N's high word is 10 deep, within
   * it. The long lane's cap of 64 admits form C (row 697).
   */
  @Test
  @DisplayName("form C's top word is 22 deep, past the 16-level cap; form N's is within it")
  void columnSumHeight() {
    int top = height(VarkaDecimalLowering.lower(node(4, 3, false), VarkaMatrixRuns.BASE,
        Set.of()));
    assertEquals(22, top, "form C's top word");
    assertTrue(top > VarkaEmitBudget.MAX_CHAIN_DEPTH, "height " + top);
    assertTrue(top <= VarkaEmitBudget.LONG_LANE_MAX_CHAIN_DEPTH, "height " + top);
    int narrow = height(VarkaDecimalLowering.lower(node(2, 1, false), VarkaMatrixRuns.BASE,
        Set.of()));
    assertEquals(10, narrow, "form N's high word");
    assertTrue(narrow <= VarkaEmitBudget.MAX_CHAIN_DEPTH, "form N's height " + narrow);
  }

  /** A node's height, a leaf 0 as the analysis counts. */
  private static int height(VarkaVectorIR n) {
    int h = -1;
    for (VarkaVectorIR c : VarkaVectorIR.childrenOf(n)) {
      h = Math.max(h, height(c));
    }
    return 1 + h;
  }

  @Test
  @DisplayName("a word is null where any of the four operand words is, read by it or not")
  void nullWhereAnyOperandWordIsNull() {
    for (int word = 0; word < 2; word++) {
      for (int nullAt = 0; nullAt < 4; nullAt++) {
        List<VarkaVectorIR> roots = List.of(node(2, word, false));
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
    // Form C: words 2 and 3 reach every operand word, words 0 and 1 may not (VARKA-362.md
    // 11.6), so the rule is checked at the shallowest and the deepest word, null in each column.
    for (int word : new int[] {0, 3}) {
      for (int nullAt = 0; nullAt < 4; nullAt++) {
        List<VarkaVectorIR> roots = List.of(node(4, word, false));
        int length = 24;
        boolean[][] nulls = new boolean[4][length];
        long[][] data = new long[4][length];
        var random = new Random(1000 + word * 4L + nullAt);
        for (int i = 0; i < length; i++) {
          for (int col = 0; col < 4; col++) {
            data[col][i] = random.nextLong();
          }
          nulls[nullAt][i] = i % 3 != 2;
        }
        var batch = new VarkaKernelChecks.LongBatch(length, nulls, data, false);
        var e = VarkaEmitterFixtures.emit(roots, 4, 0, VarkaDecimalPairSuite.DEEP);
        assertTrue(VarkaKernelChecks.runAndCompareLong("form C word " + word + ", null in "
            + "column " + nullAt, e.className(), e.bytes(), roots, 4, new long[0], batch,
            false, null));
      }
    }
    // The unsigned form, at the shallowest and the deepest word, null in each column.
    for (int word : new int[] {0, 3}) {
      for (int nullAt = 0; nullAt < 4; nullAt++) {
        List<VarkaVectorIR> roots = List.of(node(4, word, false, Sign.UNSIGNED));
        int length = 24;
        boolean[][] nulls = new boolean[4][length];
        long[][] data = new long[4][length];
        var random = new Random(3000 + word * 4L + nullAt);
        for (int i = 0; i < length; i++) {
          for (int col = 0; col < 4; col++) {
            data[col][i] = random.nextLong();
          }
          nulls[nullAt][i] = i % 3 != 2;
        }
        var batch = new VarkaKernelChecks.LongBatch(length, nulls, data, false);
        var e = VarkaEmitterFixtures.emit(roots, 4, 0, VarkaDecimalPairSuite.DEEP);
        assertTrue(VarkaKernelChecks.runAndCompareLong("unsigned form C word " + word
            + ", null in column " + nullAt, e.className(), e.bytes(), roots, 4, new long[0],
            batch, false, null));
      }
    }
    // A long right: word 1, the null rule over yHi = yLo >> 63 (valid where yLo is), with the
    // null in each of the three real columns in turn.
    for (int nullAt : new int[] {0, 1, 2}) {
      List<VarkaVectorIR> roots = List.of(node(2, 1, true));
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
    // An unsigned long right: yHi is the magnitude's own high word, valid where yLo is, and
    // word 3 is zero but must still be null where an operand is.
    for (int word : new int[] {0, 3}) {
      for (int nullAt : new int[] {0, 1, 2}) {
        List<VarkaVectorIR> roots = List.of(node(4, word, true, Sign.UNSIGNED));
        int length = 24;
        boolean[][] nulls = new boolean[4][length];
        long[][] data = new long[4][length];
        var random = new Random(5000 + word * 4L + nullAt);
        for (int i = 0; i < length; i++) {
          for (int col = 0; col < 4; col++) {
            data[col][i] = random.nextLong();
          }
          nulls[nullAt][i] = i % 3 != 2;
        }
        var batch = new VarkaKernelChecks.LongBatch(length, nulls, data, false);
        var e = VarkaEmitterFixtures.emit(roots, 4, 0, VarkaDecimalPairSuite.DEEP);
        assertTrue(VarkaKernelChecks.runAndCompareLong("unsigned long right word " + word
            + ", null in column " + nullAt, e.className(), e.bytes(), roots, 4, new long[0],
            batch, false, null));
      }
    }
    // And the reference: one null operand word nulls the word, whichever it is, form C too.
    for (int nullAt = 0; nullAt < 4; nullAt++) {
      boolean[] isNull = new boolean[4];
      isNull[nullAt] = true;
      assertTrue(VarkaReference.longValue(node(2, 0, false), new long[] {5, 7, 11, 13}, isNull,
          new long[0]).isEmpty(), "reference, null in column " + nullAt);
      assertTrue(VarkaReference.longValue(node(4, 3, false), new long[] {5, 7, 11, 13}, isNull,
          new long[0]).isEmpty(), "reference form C, null in column " + nullAt);
      assertTrue(VarkaReference.longValue(node(4, 3, false, Sign.UNSIGNED),
          new long[] {5, 7, 11, 13}, isNull, new long[0]).isEmpty(),
          "reference unsigned form C, null in column " + nullAt);
    }
    for (int nullAt : new int[] {0, 1, 2}) {
      boolean[] isNull = new boolean[4];
      isNull[nullAt] = true;
      assertTrue(VarkaReference.longValue(node(4, 3, true, Sign.UNSIGNED),
          new long[] {5, 7, 11, 13}, isNull, new long[0]).isEmpty(),
          "reference unsigned long right, null in column " + nullAt);
    }
  }

  @Test
  @DisplayName("the canonical text parses back, with and without a long right")
  void canonicalTextParsesBack() {
    for (boolean rightLong : new boolean[] {false, true}) {
      for (int words : new int[] {2, 4}) {
        for (int word = 0; word < words; word++) {
          PairMul n = node(words, word, rightLong);
          String text = VarkaVectorIR.canonical(n);
          assertTrue(text.startsWith("(pmul" + words + ":" + word
              + (rightLong ? ":l" : "") + " "), text);
          assertEquals(n, VarkaCanonicalIr.parse(text), text);
        }
      }
    }
  }

  @Test
  @DisplayName("the unsigned canonical text parses back, :u after :l where both are set")
  void unsignedCanonicalTextParsesBack() {
    for (boolean rightLong : new boolean[] {false, true}) {
      for (int word = 0; word < 4; word++) {
        PairMul n = node(4, word, rightLong, Sign.UNSIGNED);
        String text = VarkaVectorIR.canonical(n);
        assertTrue(text.startsWith("(pmul4:" + word + (rightLong ? ":l" : "") + ":u "), text);
        assertEquals(n, VarkaCanonicalIr.parse(text), text);
      }
    }
  }
}
