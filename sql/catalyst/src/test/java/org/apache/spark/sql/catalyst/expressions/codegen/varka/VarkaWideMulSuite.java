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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalStoreTables.label;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.BoolOutput;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.IsNotNull;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalLowering.PlantedFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalNodes.WideMul;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalSignWord;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.DecimalWideMulLow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.DecimalColumn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Word;
import org.apache.spark.sql.types.DecimalType;

/**
 * {@link WideMul} by a constant multiplier (`VARKA-360.md` 3 item 9, 11.5 parts 360b1 and 360b1p),
 * and of two long columns (`VARKA-361.md` 3 items 1 and 2, 361a):
 * its two words from the lowered limb network against {@link BigInteger}'s product, through the
 * reference and through emitted kernels at one, two, four and eight long lanes, both bodies, every
 * null pattern the harness draws; and the network's helper under each reading of its operands. The
 * constants are {@code 10^k} for {@code k = 0..18}, which the rescale up takes, a limb of exactly
 * {@code 2^32 - 1}, {@code Long.MAX_VALUE}, whose two limbs are both large, and negative ones,
 * which only the second sign correction answers. In a JVM of its own: several species of the long
 * lane. The planted middle column of `VarkaDecimalLowering.PlantedFault` is held to fail where a
 * negative operand's all-ones high limb meets two large limbs.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaWideMulSuite {

  private static final int[] WIDTHS = {1, 2, 4, 8};
  private static final int[] LENGTHS = {1, 3, 37, 64};

  /** {@code 2^128}, the modulus of a product word pair read as one unsigned value. */
  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);

  /** The multipliers: the powers of ten a rescale takes, an all-ones limb and two large limbs. */
  private static List<Long> constants() {
    var out = new ArrayList<Long>();
    for (int k = 0; k <= 18; k++) {
      out.add(BigInteger.TEN.pow(k).longValueExact());
    }
    out.add(0xFFFFFFFFL);
    out.add(0xFFFFFFFFL << 20);
    out.add(Long.MAX_VALUE);
    // Negative ones, which only the second sign correction answers (row 361's column product).
    out.add(-1L);
    out.add(-12345678901L);
    out.add(Long.MIN_VALUE);
    return out;
  }

  /**
   * The operands: the decimal bounds {@code +-(10^p - 1)} at 9, 15, 17 and 18 digits, the long's
   * ends (a {@code BIGINT} under its cast), zero and one of each sign, low limbs of 0, 1,
   * {@code 2^31} and {@code 2^32 - 1} under high limbs of each sign, and random longs.
   */
  private static long[] operands(int length, long seed) {
    var fixed = new ArrayList<Long>();
    for (int p : new int[] {9, 15, 17, 18}) {
      long b = BigInteger.TEN.pow(p).longValueExact() - 1;
      fixed.add(b);
      fixed.add(-b);
    }
    for (long v : new long[] {Long.MIN_VALUE, Long.MAX_VALUE, 0, 1, -1}) {
      fixed.add(v);
    }
    for (long low : new long[] {0, 1, 1L << 31, 0xFFFFFFFFL}) {
      fixed.add((5L << 32) | low);
      fixed.add((-5L << 32) | low);
    }
    var random = new Random(seed);
    long[] out = new long[length];
    for (int i = 0; i < length; i++) {
      out[i] = i < fixed.size() ? fixed.get((int) ((i + seed) % fixed.size())) : random.nextLong();
    }
    return out;
  }

  /** The word of the exact product, from {@link BigInteger}. */
  private static long exact(long a, long b, Word word) {
    BigInteger p = BigInteger.valueOf(a).multiply(BigInteger.valueOf(b));
    return word == Word.LOW ? p.longValue() : p.shiftRight(64).longValueExact();
  }

  private static WideMul mul(long c, Word word) {
    return new WideMul(new ColumnRef(0, LaneType.LONG), new LiteralSlot(0, LaneType.LONG), word,
        c >= 0 && c < 1L << 32);
  }

  /** {@code node}'s value on one row of one long column, with {@code c} in literal slot 0. */
  private static long eval(VarkaVectorIR node, long x, long c) {
    OptionalLong v = VarkaReference.longValue(node, new long[] {x}, new boolean[1], new long[] {c});
    return v.orElseThrow();
  }

  /** {@code v} as a 64-bit integer, read signed or as its unsigned bit pattern. */
  private static BigInteger read(long v, boolean signed) {
    BigInteger b = BigInteger.valueOf(v);
    return signed || v >= 0 ? b : b.add(BigInteger.ONE.shiftLeft(64));
  }

  @Test
  @DisplayName("the reference and the lowered network give BigInteger's two words")
  void loweredNetworkIsTheExactProduct() {
    long[] xs = operands(4000, 7L);
    for (long c : constants()) {
      for (Word word : Word.values()) {
        WideMul n = mul(c, word);
        VarkaVectorIR lowered = VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE, Set.of());
        for (long x : xs) {
          long want = exact(x, c, word);
          assertEquals(want, eval(n, x, c), () -> "reference " + n + " at " + x);
          assertEquals(want, eval(lowered, x, c), () -> "lowered " + n + " at " + x + " * " + c);
        }
      }
    }
  }

  @Test
  @DisplayName("the planted middle column misses the carry of a negative operand")
  void plantedMiddleColumnIsWrong() {
    // Long.MAX_VALUE has two large limbs: the fault throws on a one-limb node by design.
    long c = Long.MAX_VALUE;
    var faults = Set.of(PlantedFault.MIDDLE_COLUMN_ONE_WORD);
    WideMul hi = mul(c, Word.HIGH);
    VarkaVectorIR real = VarkaDecimalLowering.lower(hi, VarkaMatrixRuns.BASE, Set.of());
    VarkaVectorIR planted = VarkaDecimalLowering.lower(hi, VarkaMatrixRuns.BASE, faults);
    // Pinned draws: the planted order loses the carry at each, the real one does not
    // (`VARKA-360.md` 16.4: Python replays both draws).
    for (long x : new long[] {-1L, -774389111720876485L}) {
      assertEquals(exact(x, c, Word.HIGH), eval(real, x, c), "real order at " + x);
      assertNotEquals(exact(x, c, Word.HIGH), eval(planted, x, c), "planted at " + x);
    }
    // A non-negative operand never meets the fault: its middle sum stays below 2^64.
    for (long x : new long[] {0, 1, 12345, 0xFFFFFFFFL, Long.MAX_VALUE}) {
      assertEquals(exact(x, c, Word.HIGH), eval(planted, x, c), "non-negative " + x);
    }
    // The low word is right either way.
    VarkaVectorIR lo = VarkaDecimalLowering.lower(mul(c, Word.LOW), VarkaMatrixRuns.BASE,
        faults);
    assertEquals(exact(-1, c, Word.LOW), eval(lo, -1, c));
    // The kernel emitted with the fault fails the cross-check the default one passes.
    List<VarkaVectorIR> roots = List.of(mul(c, Word.LOW), hi);
    long[] xs = {-1, 3, -12345, Long.MIN_VALUE};
    var batch = new VarkaKernelChecks.LongBatch(xs.length, new boolean[1][xs.length],
        new long[][] {xs}, false);
    String name = "org.apache.spark.sql.varka.execution.VarkaPlantedWideMul";
    byte[] bytes = VarkaLoopEmitter.emitPlantedForTest(name, roots, 1, 1, at(4), faults);
    assertThrows(IllegalStateException.class, () -> VarkaKernelChecks.runAndCompareLong(
        "planted", name, bytes, roots, 1, new long[] {c}, batch, false, null));
    var e = VarkaEmitterFixtures.emit(roots, 1, 1, at(4));
    assertTrue(VarkaKernelChecks.runAndCompareLong("default", e.className(), e.bytes(),
        roots, 1, new long[] {c}, batch, false, null));
  }

  @Test
  @DisplayName("both words of a constant product fuse at every width, length and body")
  void kernelsAgreeWithTheReference() {
    long seed = 0;
    for (long c : constants()) {
      List<VarkaVectorIR> roots = List.of(mul(c, Word.LOW), mul(c, Word.HIGH));
      for (int lanes : WIDTHS) {
        var e = VarkaEmitterFixtures.emit(roots, 1, 1, at(lanes));
        assertTrue(VarkaEmitterTestSupport.verify(e.bytes()).isEmpty(), "the class verifies");
        for (int length : LENGTHS) {
          var random = new Random(++seed);
          boolean[][] nulls = {new boolean[length]};
          for (int i = 0; i < length; i++) {
            nulls[0][i] = random.nextInt(4) == 0;
          }
          var batch = new VarkaKernelChecks.LongBatch(length, nulls,
              new long[][] {operands(length, seed)}, false);
          assertTrue(VarkaKernelChecks.runAndCompareLong(label(lanes) + ", length " + length
              + ", times " + c, e.className(), e.bytes(), roots, 1, new long[] {c}, batch, false,
              null));
        }
      }
    }
  }

  @Test
  @DisplayName("a product word reads each operand signed or unsigned")
  void productWordReadsEachOperandAsItsFlagSays() {
    // Two columns, so each operand is a value the network cannot fold. The pair (hi, lo) is read
    // as one unsigned 128-bit value and held to the product modulo 2^128: with both operands
    // unsigned the high word is an unsigned word, which a signed reading would get wrong.
    // The one-limb form is held where y is in [0, 2^32), the range its flag promises.
    var x = new ColumnRef(0, LaneType.LONG);
    var y = new ColumnRef(1, LaneType.LONG);
    long[] xs = operands(160, 11L);
    var ys = new ArrayList<Long>();
    for (long v : operands(160, 13L)) {
      ys.add(v);
    }
    ys.addAll(constants());
    for (boolean oneLimb : new boolean[] {false, true}) {
      for (boolean xSigned : new boolean[] {false, true}) {
        for (boolean ySigned : new boolean[] {false, true}) {
          VarkaVectorIR lo = VarkaDecimalLowering.productWord(VarkaMatrixRuns.BASE, x, y,
              Word.LOW, oneLimb, xSigned, ySigned, Set.of());
          VarkaVectorIR hi = VarkaDecimalLowering.productWord(VarkaMatrixRuns.BASE, x, y,
              Word.HIGH, oneLimb, xSigned, ySigned, Set.of());
          for (long a : xs) {
            for (long b : ys) {
              if (oneLimb && (b >>> 32) != 0) {
                continue;
              }
              long[] row = {a, b};
              long l = VarkaReference.longValue(lo, row, new boolean[2], new long[0])
                  .orElseThrow();
              long h = VarkaReference.longValue(hi, row, new boolean[2], new long[0])
                  .orElseThrow();
              BigInteger got = read(h, false).shiftLeft(64).add(read(l, false)).mod(TWO_128);
              BigInteger want = read(a, xSigned).multiply(read(b, ySigned)).mod(TWO_128);
              String what = "x " + a + (xSigned ? " signed" : " unsigned") + ", y " + b
                  + (ySigned ? " signed" : " unsigned") + (oneLimb ? ", one limb" : "");
              assertEquals(want, got, what);
            }
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the two words share one limb network, and a tree without a product is kept")
  void wordsShareTheirNetwork() {
    // The subject is the default lowering's own network, so pin LIMBS whatever the matrix
    // configuration emits with (VARKA-361.md 361b).
    var base = VarkaMatrixRuns.BASE.withDecimalWideMulLow(DecimalWideMulLow.LIMBS);
    var lo = VarkaDecimalLowering.lower(mul(Long.MAX_VALUE, Word.LOW), base, Set.of());
    var hi = VarkaDecimalLowering.lower(mul(Long.MAX_VALUE, Word.HIGH), base, Set.of());
    assertEquals(3, multiplies(lo, new HashSet<>()), "the low word reads p0, p1 and p2");
    var seen = new HashSet<VarkaVectorIR>();
    int both = multiplies(lo, seen) + multiplies(hi, seen);
    assertEquals(4, both, "the two words build one set of four limb products");
    assertEquals(2, multiplies(
        VarkaDecimalLowering.lower(mul(100, Word.HIGH), base, Set.of()), new HashSet<>()),
        "one limb drops two products");
    List<VarkaVectorIR> plain = List.of(new IntArith(IntOp.ADD, Overflow.WRAP,
        new ColumnRef(0, LaneType.LONG), new LiteralSlot(0, LaneType.LONG)));
    assertSame(plain, VarkaDecimalLowering.lowerAll(plain, base, Set.of()));
    assertEquals(VarkaDecimalLowering.laneCalls(mul(100, Word.LOW)),
        VarkaEmitBudget.weightOf(mul(100, Word.LOW)));
    // The plan read off the composite, as admission reads it, is the lowered graph's.
    List<VarkaVectorIR> roots = List.of(mul(Long.MAX_VALUE, Word.LOW), mul(100, Word.HIGH));
    var composite = VarkaKernelPlan.of(roots, at(4));
    var lowered = VarkaKernelPlan.of(VarkaDecimalLowering.lowerAll(roots, base, Set.of()),
        at(4));
    assertEquals(composite.drive(), lowered.drive());
    assertEquals(composite.refusal(), lowered.refusal());
  }

  @Test
  @DisplayName("a product's comparison and its null test fit HugeMethodLimit with CSE off, and "
      + "answer Spark's: the two words share one network by construction")
  void oneNetworkWithoutCse() {
    // VARKA-361.md 10.4: with common-subexpression elimination off, each word of one product,
    // and each of its repeated uses, re-emitted the whole limb network including the decimal
    // columns' loads and checks, so `a * b > 0` alone crossed the budget in its masked epilogue
    // (8122 bytes) and the DECIMAL widening multiply rows declined under `cse=false`. The
    // lowering hands the analysis the nodes the two words share (sharedWords), and a body shares
    // them whatever the CSE setting.
    var t = new DecimalType(9, 2);
    var x = new DecimalColumn(0, LaneType.LONG, 9);
    var y = new DecimalColumn(1, LaneType.LONG, 9);
    var low = new WideMul(x, y, Word.LOW, false);
    var high = new WideMul(x, y, Word.HIGH, false);
    var zero = new WordConst(0);
    var greater = DecimalWords.compare(CompareOp.GT, low, high, zero, zero);
    List<VarkaVectorIR> roots = List.of(new BoolOutput(greater));
    var cseOff = VarkaMatrixRuns.BASE.withCse(false)
        .withMethodByteBudget(VarkaEmitBudget.HUGE_METHOD_LIMIT);
    assertFalse(VarkaDecimalLowering.lowerAllAndShared(roots, cseOff, Set.of()).sharedWords()
        .isEmpty(), "the two words share their limb products");
    fits(roots, 2, cseOff, "a * b > 0");
    // The coverage harness's shape, which the failure named: the product's comparison under
    // `IS NULL` as a CASE condition, its arms two BIGINT columns (VARKA-361.md 10.4).
    var caseRoots = List.<VarkaVectorIR>of(new IfElse(new Not(new IsNotNull(greater)),
        new ColumnRef(2, LaneType.LONG), new ColumnRef(3, LaneType.LONG)));
    fits(caseRoots, 4, cseOff, "CASE WHEN (a * b > 0) IS NULL THEN l ELSE l2 END");
    // And the answers, at every width, under the same options: the compiler fuses the predicate
    // and each kernel's rows match Spark's, so the sharing moves bytes and no value.
    VarkaDecimalPairSuite.check("a * b > 0", t, t, VarkaDecimalPairSuite.rows(t, t), cseOff);
  }

  /** Asserts every method of {@code roots}' kernel fits the budget, naming the shape. */
  private static void fits(List<VarkaVectorIR> roots, int inputs, VarkaEmitOptions options,
      String what) {
    byte[] bytes = VarkaLoopEmitter.emit("VarkaWideMulBudget" + inputs, roots, inputs, 0, null,
        null, options);
    var measured = VarkaEmittedClass.measure(bytes);
    assertTrue(VarkaEmitBudget.overLimits(measured).isEmpty(),
        () -> "CSE off, " + what + ": " + VarkaEmitBudget.overLimits(measured));
    assertTrue(VarkaEmitterTestSupport.codeSize(bytes, "epilogueMasked0")
        < VarkaEmitBudget.HUGE_METHOD_LIMIT, what + ": the masked epilogue fits the budget");
  }

  /** The column product {@code x * y} of two long columns (row 361a), both corrections live. */
  private static WideMul columns(Word word) {
    return new WideMul(new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG), word,
        false);
  }

  /** {@code node}'s value on one row of two long columns. */
  private static long eval2(VarkaVectorIR node, long x, long y) {
    return VarkaReference.longValue(node, new long[] {x, y}, new boolean[2], new long[0])
        .orElseThrow();
  }

  @Test
  @DisplayName("a column product's reference and lowered network give BigInteger's two words, "
      + "and the planted middle column fails both sign classes' witnesses")
  void columnProductIsExact() {
    long[] xs = operands(600, 11L);
    long[] ys = operands(600, 12L);
    for (Word word : Word.values()) {
      WideMul n = columns(word);
      VarkaVectorIR lowered = VarkaDecimalLowering.lower(n, VarkaMatrixRuns.BASE, Set.of());
      for (long x : xs) {
        for (long y : ys) {
          long want = exact(x, y, word);
          assertEquals(want, eval2(n, x, y), () -> "reference " + n + " at " + x + ", " + y);
          assertEquals(want, eval2(lowered, x, y), () -> "lowered at " + x + " * " + y);
        }
      }
    }
    VarkaVectorIR planted = VarkaDecimalLowering.lower(columns(Word.HIGH), VarkaMatrixRuns.BASE,
        Set.of(PlantedFault.MIDDLE_COLUMN_ONE_WORD));
    // The first witness of each sign class in results/VARKA-361-planted-carry.txt is caught, in
    // either operand order; -(10^18 - 1) squared, the row text's draw, is not.
    for (long[] w : VarkaWideningProductSuite.WITNESSES) {
      for (long[] pair : new long[][] {w, {w[1], w[0]}}) {
        boolean caught = eval2(planted, pair[0], pair[1]) != exact(pair[0], pair[1], Word.HIGH);
        assertEquals(w[0] != w[1], caught, () -> "the planted order at " + pair[0] + " * "
            + pair[1]);
      }
    }
  }

  @Test
  @DisplayName("the planted middle column fails a column product at a witness of each sign class")
  void plantedMiddleColumnFailsColumnProducts() {
    // The witnesses of results/VARKA-361-planted-carry.txt (VARKA-361.md 11.3 decision 8): one
    // with a negative operand, one with two, and the row text's -(10^18 - 1) squared, which the
    // planted order answers right and so cannot detect it.
    long[][] draws = {
        {818970913745787777L, -37375742756067484L},
        {-122646352919130545L, -34701017952321210L},
        {-999999999999999999L, -999999999999999999L}};
    boolean[] caughtByPlant = {true, true, false};
    var faults = Set.of(PlantedFault.MIDDLE_COLUMN_ONE_WORD);
    List<VarkaVectorIR> roots = List.of(columns(Word.LOW), columns(Word.HIGH));
    VarkaVectorIR plantedHigh = VarkaDecimalLowering.lower(columns(Word.HIGH),
        VarkaMatrixRuns.BASE, faults);
    String name = "org.apache.spark.sql.varka.execution.VarkaPlantedColumnWideMul";
    byte[] bytes = VarkaLoopEmitter.emitPlantedForTest(name, roots, 2, 0, at(4), faults);
    var e = VarkaEmitterFixtures.emit(roots, 2, 0, at(4));
    for (int i = 0; i < draws.length; i++) {
      long[] pair = draws[i];
      String what = pair[0] + " * " + pair[1];
      long want = exact(pair[0], pair[1], Word.HIGH);
      assertEquals(caughtByPlant[i], eval2(plantedHigh, pair[0], pair[1]) != want,
          () -> "the planted order at " + what);
      // The kernel emitted with the fault fails the cross-check the default one passes, at the
      // two witnesses and not at the square.
      var batch = new VarkaKernelChecks.LongBatch(1, new boolean[2][1],
          new long[][] {{pair[0]}, {pair[1]}}, false);
      if (caughtByPlant[i]) {
        assertThrows(IllegalStateException.class, () -> VarkaKernelChecks.runAndCompareLong(
            "planted", name, bytes, roots, 2, new long[0], batch, false, null), what);
      } else {
        assertTrue(VarkaKernelChecks.runAndCompareLong("planted", name, bytes, roots, 2,
            new long[0], batch, false, null), what);
      }
      assertTrue(VarkaKernelChecks.runAndCompareLong("default", e.className(), e.bytes(), roots,
          2, new long[0], batch, false, null), "default at " + what);
    }
  }

  @Test
  @DisplayName("both words of a column product fuse at every width, length and body")
  void columnKernelsAgreeWithTheReference() {
    List<VarkaVectorIR> roots = List.of(columns(Word.LOW), columns(Word.HIGH));
    long seed = 100;
    for (int lanes : WIDTHS) {
      var e = VarkaEmitterFixtures.emit(roots, 2, 0, at(lanes));
      assertTrue(VarkaEmitterTestSupport.verify(e.bytes()).isEmpty(), "the class verifies");
      for (int length : LENGTHS) {
        var random = new Random(++seed);
        boolean[][] nulls = {new boolean[length], new boolean[length]};
        for (int c = 0; c < 2; c++) {
          for (int i = 0; i < length; i++) {
            nulls[c][i] = random.nextInt(4) == 0;
          }
        }
        var batch = new VarkaKernelChecks.LongBatch(length, nulls,
            new long[][] {operands(length, seed), operands(length, seed + 7)}, false);
        assertTrue(VarkaKernelChecks.runAndCompareLong(label(lanes) + ", length " + length
            + ", columns", e.className(), e.bytes(), roots, 2, new long[0], batch, false, null));
      }
    }
  }

  @Test
  @DisplayName("every arm of the low word and of the sign word gives BigInteger's two words")
  void everyArmOfTheLowWordAndTheSignWordIsExact() {
    // VARKA-361.md 2.1, 11.5 part 361b: decimalWideMulLow's two forms and decimalSignWord's
    // three, in every pair, over a constant product and a column product, at the suite's widths
    // and lengths, each word against BigInteger. The defaults are LIMBS and ASHR; 361c moves
    // them only by the spike's rule, and every arm here must answer the same words either way.
    long[] xs = operands(300, 21L);
    long[] ys = operands(300, 22L);
    // A negative constant, so both sign corrections are live under every sign word.
    long c = -12345678901L;
    for (DecimalWideMulLow low : DecimalWideMulLow.values()) {
      for (DecimalSignWord sign : DecimalSignWord.values()) {
        var options = at(4).withDecimalWideMulLow(low).withDecimalSignWord(sign);
        String what = low + ", " + sign;
        // The lowered networks: the low word is one multiply under MULVL, and the sign word is
        // each arm's own node, so the answer test below covers the arm it names.
        VarkaVectorIR lowWord = VarkaDecimalLowering.lower(columns(Word.LOW), options, Set.of());
        VarkaVectorIR highWord = VarkaDecimalLowering.lower(columns(Word.HIGH), options, Set.of());
        if (low == DecimalWideMulLow.MULVL) {
          assertEquals(new IntArith(IntOp.MUL, Overflow.WRAP, new ColumnRef(0, LaneType.LONG),
              new ColumnRef(1, LaneType.LONG)), lowWord, what + ": one long multiply");
          assertEquals(4, multiplies(highWord, new HashSet<>()),
              what + ": the high word is the network's");
        }
        switch (sign) {
          case ASHR -> assertTrue(holdsSignBit(highWord, new HashSet<>()),
              what + ": no arithmetic shift");
          case NEG_LSHR -> assertTrue(holdsKind(highWord, IntNeg.class, new HashSet<>()),
              what + ": no negation of a logical shift");
          case BLEND -> assertTrue(holdsKind(highWord, IfElse.class, new HashSet<>()),
              what + ": no compare and choice");
        }
        for (Word word : Word.values()) {
          VarkaVectorIR constant = VarkaDecimalLowering.lower(mul(c, word), options, Set.of());
          for (long x : xs) {
            long want = exact(x, c, word);
            assertEquals(want, eval(constant, x, c), () -> what + ", constant " + x);
          }
          VarkaVectorIR column = VarkaDecimalLowering.lower(columns(word), options, Set.of());
          for (long x : xs) {
            for (long y : ys) {
              long want = exact(x, y, word);
              assertEquals(want, eval2(column, x, y), () -> what + ", column " + x + " * " + y);
            }
          }
        }
        // The emitted kernels, over both shapes at every width and length.
        List<VarkaVectorIR> constantRoots = List.of(mul(c, Word.LOW), mul(c, Word.HIGH));
        List<VarkaVectorIR> columnRoots = List.of(columns(Word.LOW), columns(Word.HIGH));
        long seed = 300;
        for (int lanes : WIDTHS) {
          var constantKernel = VarkaEmitterFixtures.emit(constantRoots, 1, 1,
              options.withLanesOverride(lanes));
          assertTrue(VarkaEmitterTestSupport.verify(constantKernel.bytes()).isEmpty(),
              "the class verifies");
          var columnKernel = VarkaEmitterFixtures.emit(columnRoots, 2, 0,
              options.withLanesOverride(lanes));
          assertTrue(VarkaEmitterTestSupport.verify(columnKernel.bytes()).isEmpty(),
              "the class verifies");
          for (int length : LENGTHS) {
            var random = new Random(++seed);
            boolean[][] constantNulls = {new boolean[length]};
            for (int i = 0; i < length; i++) {
              constantNulls[0][i] = random.nextInt(4) == 0;
            }
            var constantBatch = new VarkaKernelChecks.LongBatch(length, constantNulls,
                new long[][] {operands(length, seed)}, false);
            assertTrue(VarkaKernelChecks.runAndCompareLong(
                label(lanes) + ", " + what + ", constant, length " + length,
                constantKernel.className(), constantKernel.bytes(), constantRoots, 1,
                new long[] {c}, constantBatch, false, null));
            boolean[][] columnNulls = {new boolean[length], new boolean[length]};
            for (int c0 = 0; c0 < 2; c0++) {
              for (int i = 0; i < length; i++) {
                columnNulls[c0][i] = random.nextInt(4) == 0;
              }
            }
            var columnBatch = new VarkaKernelChecks.LongBatch(length, columnNulls,
                new long[][] {operands(length, seed), operands(length, seed + 7)}, false);
            assertTrue(VarkaKernelChecks.runAndCompareLong(
                label(lanes) + ", " + what + ", column, length " + length,
                columnKernel.className(), columnKernel.bytes(), columnRoots, 2, new long[0],
                columnBatch, false, null));
          }
        }
      }
    }
  }

  /** Whether {@code node} holds an arithmetic shift, the {@code ASHR} sign word. */
  private static boolean holdsSignBit(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return false;
    }
    if (node instanceof BitOp b && b.op() == BitOpKind.SHR) {
      return true;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      if (holdsSignBit(child, seen)) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code node} holds a node of {@code kind}. */
  private static boolean holdsKind(VarkaVectorIR node, Class<? extends VarkaVectorIR> kind,
      Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return false;
    }
    if (kind.isInstance(node)) {
      return true;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      if (holdsKind(child, kind, seen)) {
        return true;
      }
    }
    return false;
  }

  /** The distinct multiplies under {@code node}, {@code seen} shared across calls. */
  private static int multiplies(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (!seen.add(node)) {
      return 0;
    }
    int n = node instanceof IntArith a && a.op() == IntOp.MUL ? 1 : 0;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      n += multiplies(child, seen);
    }
    return n;
  }

  private static VarkaEmitOptions at(int lanes) {
    return VarkaMatrixRuns.BASE.withLanesOverride(lanes);
  }
}
