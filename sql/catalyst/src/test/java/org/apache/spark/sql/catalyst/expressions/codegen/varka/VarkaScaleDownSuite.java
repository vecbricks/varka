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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalLowering.PlantedFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleDown;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ScaleRound;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.WordConst;

/**
 * {@link ScaleDown}'s lowered network against {@link BigInteger} division (`VARKA-363.md` 3 item
 * 1, over the IR rather than a kernel): every entry of {@code VarkaDecimalScale.TABLE}, each
 * {@code k} from 1 to 39 at each rung, in both roundings and at every word, over 0 and 1, the rung
 * and one below it, the divisor table of `READING_ARROW_RS.md` 3 items 2 and 3, the ties and one
 * either side, Trino's {@code 10^38 - 1} down by 1, and seeded draws. The reference arm answers the
 * same values from {@code BigInteger} alone, and {@code VarkaDecimalScale.halfUpDivide} from the
 * table's limbs. The kernel test runs the lowered word at two, four and eight long lanes.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaScaleDownSuite {

  private static final BigInteger TWO128 = BigInteger.ONE.shiftLeft(128);

  /** The words the node takes for a rung: two up to {@code 2^128 - 1}, four past it. */
  private static int wordsFor(BigInteger rung) {
    return rung.compareTo(TWO128) < 0 ? 2 : 4;
  }

  private static List<VarkaVectorIR> magnitude(int words) {
    var out = new ArrayList<VarkaVectorIR>(words);
    for (int i = 0; i < words; i++) {
      out.add(new ColumnRef(i, LaneType.LONG));
    }
    return out;
  }

  /** The values of one entry, each within {@code [0, bound]}. */
  private static List<BigInteger> values(VarkaDecimalScale.Entry e, Random r) {
    BigInteger bound = e.bound();
    BigInteger ten = BigInteger.TEN.pow(e.k());
    BigInteger half = ten.shiftRight(1);
    BigInteger top = bound.divide(ten).multiply(ten);
    BigInteger fives = e.divisor().shiftLeft(e.k() - 1);
    var candidates = new ArrayList<BigInteger>(List.of(BigInteger.ZERO, BigInteger.ONE, bound,
        bound.subtract(BigInteger.ONE), ten.subtract(BigInteger.ONE), ten,
        ten.add(BigInteger.ONE), half.subtract(BigInteger.ONE), half, half.add(BigInteger.ONE),
        top.subtract(BigInteger.ONE), top, top.add(BigInteger.ONE), top.add(half),
        top.subtract(half), top.subtract(half).subtract(BigInteger.ONE),
        top.subtract(half).add(BigInteger.ONE), fives.subtract(BigInteger.ONE), fives,
        fives.add(BigInteger.ONE), BigInteger.TEN.pow(38).subtract(BigInteger.ONE)));
    for (int i = 0; i < 12; i++) {
      candidates.add(new BigInteger(1 + r.nextInt(bound.bitLength()), r));
    }
    var out = new ArrayList<BigInteger>();
    for (BigInteger v : candidates) {
      if (v.signum() >= 0 && v.compareTo(bound) <= 0) {
        out.add(v);
      }
    }
    return out;
  }

  private static long[] row(BigInteger n, int words) {
    long[] row = new long[words];
    for (int i = 0; i < words; i++) {
      row[i] = n.shiftRight(64 * i).longValue();
    }
    return row;
  }

  private static BigInteger quotient(BigInteger n, int k, ScaleRound round) {
    BigInteger ten = BigInteger.TEN.pow(k);
    return (round == ScaleRound.HALF_UP ? n.add(ten.shiftRight(1)) : n).divide(ten);
  }

  /**
   * A lowered network's value over one row, each node once: the lowerings share their limbs and
   * carried columns, which a tree walk would evaluate again at every use. It knows the four
   * primitive kinds a lowering builds and refuses any other.
   */
  private static long eval(VarkaVectorIR n, long[] row, Map<VarkaVectorIR, Long> memo) {
    Long done = memo.get(n);
    if (done != null) {
      return done;
    }
    long v = switch (n) {
      case ColumnRef c -> row[c.ordinal()];
      case WordConst w -> w.value();
      case BitOp b -> {
        long l = eval(b.left(), row, memo);
        long rr = eval(b.right(), row, memo);
        yield switch (b.op()) {
          case AND -> l & rr;
          case OR -> l | rr;
          case XOR -> l ^ rr;
          case SHL -> l << rr;
          case SHR -> l >> rr;
          case USHR -> l >>> rr;
        };
      }
      case IntArith a -> {
        long l = eval(a.left(), row, memo);
        long rr = eval(a.right(), row, memo);
        yield switch (a.op()) {
          case ADD -> l + rr;
          case SUB -> l - rr;
          case MUL -> l * rr;
          case DIV -> throw new IllegalArgumentException("no lowering builds " + a);
        };
      }
      case VarkaVectorIR.DecimalColumn _, VarkaVectorIR.DecimalWord _,
          VarkaVectorIR.LiteralSlot _, VarkaVectorIR.NullValue _, VarkaVectorIR.AddDays _,
          VarkaVectorIR.SubDays _, VarkaVectorIR.DateDiff _, VarkaVectorIR.IfElse _,
          VarkaVectorIR.CondValue _, VarkaVectorIR.BoolOutput _, VarkaVectorIR.Greatest _,
          VarkaVectorIR.Least _, VarkaVectorIR.DayOfWeek _, VarkaVectorIR.WeekDay _,
          VarkaVectorIR.DayOfWeekIso _, VarkaVectorIR.NextDay _, VarkaVectorIR.ThursdayOf _,
          VarkaVectorIR.Chrono _, VarkaVectorIR.AddMonths _, VarkaVectorIR.MakeDate _,
          VarkaVectorIR.IntNeg _, VarkaVectorIR.WideMul _, VarkaVectorIR.ScaleDown _,
          VarkaVectorIR.PairMul _, VarkaVectorIR.ConstDivide _, VarkaVectorIR.BoundedDivide _,
          VarkaVectorIR.BitCount _, VarkaVectorIR.MathUnary _, VarkaVectorIR.Fma _,
          VarkaVectorIR.MathBinary _, VarkaVectorIR.MathFinish _,
          VarkaVectorIR.RoundToIntegral _, VarkaVectorIR.RoundToScale _, VarkaVectorIR.Cond _,
          VarkaVectorIR.CanonicalFloat _, VarkaVectorIR.CanonicalBits _,
          VarkaVectorIR.HashStep _, VarkaVectorIR.GuardedDay _, VarkaVectorIR.GuardedRange _,
          VarkaVectorIR.WidenLane _, VarkaVectorIR.ConvertLane _,
          VarkaVectorIR.ReinterpretLane _, VarkaVectorIR.NarrowLane _,
          VarkaVectorIR.WidenDecimal _, VarkaVectorIR.InterleaveDecimal _ ->
          throw new IllegalArgumentException("not a lowered node: " + n);
    };
    memo.put(n, v);
    return v;
  }

  private static long lowered(VarkaVectorIR network, long[] row) {
    return eval(network, row, new IdentityHashMap<>());
  }

  @Test
  @DisplayName("every entry's lowered words and the reference's are BigInteger's quotient, "
      + "half up and down")
  void everyEntry() {
    var r = new Random(363);
    for (VarkaDecimalScale.Entry e : VarkaDecimalScale.TABLE) {
      int words = wordsFor(e.bound());
      List<BigInteger> values = values(e, r);
      for (ScaleRound round : ScaleRound.values()) {
        for (int word = 0; word < words; word++) {
          var node = new ScaleDown(magnitude(words), e.k(), e.bound(), round, word);
          VarkaVectorIR network = VarkaDecimalLowering.lower(node, VarkaEmitOptions.DEFAULTS,
              Set.of());
          for (BigInteger n : values) {
            long want = quotient(n, e.k(), round).shiftRight(64 * word).longValue();
            long[] row = row(n, words);
            String at = node + " at " + n;
            assertEquals(want, lowered(network, row), () -> "lowered " + at);
            assertEquals(want, VarkaReference.longValue(node, row, new boolean[words],
                new long[0]).orElseThrow(), () -> "reference " + at);
          }
        }
      }
      for (BigInteger n : values) {
        assertEquals(quotient(n, e.k(), ScaleRound.HALF_UP), VarkaDecimalScale.halfUpDivide(e, n),
            () -> "the table's limbs at k = " + e.k() + ", " + n);
      }
    }
  }

  @Test
  @DisplayName("the reference is null where any magnitude word is")
  void nulls() {
    var node = new ScaleDown(magnitude(4), 6, VarkaDecimalScale.BOUNDS.get(8), ScaleRound.HALF_UP,
        1);
    for (int i = 0; i < 4; i++) {
      boolean[] isNull = new boolean[4];
      isNull[i] = true;
      assertTrue(VarkaReference.longValue(node, new long[4], isNull, new long[0]).isEmpty(),
          "word " + i + " null");
    }
  }

  @Test
  @DisplayName("a bound is held as its rung, renders as its index and parses back")
  void boundAndRendering() {
    BigInteger ten37 = BigInteger.TEN.pow(37);
    var a = new ScaleDown(magnitude(2), 1, ten37, ScaleRound.HALF_UP, 0);
    var b = new ScaleDown(magnitude(2), 1, VarkaDecimalScale.BOUNDS.get(2), ScaleRound.HALF_UP, 0);
    assertEquals(b, a);
    assertEquals(VarkaDecimalScale.BOUNDS.get(2), a.bound());
    for (ScaleRound round : ScaleRound.values()) {
      var n = new ScaleDown(magnitude(4), 39, VarkaDecimalScale.BOUNDS.get(8), round, 3);
      String text = VarkaVectorIR.canonical(n);
      assertTrue(text.startsWith("(sdown4:39:" + round + ":3:r8 "), text);
      assertEquals(n, VarkaCanonicalIr.parse(text));
      assertEquals(n, VarkaVectorIR.withChildren(n, VarkaVectorIR.childrenOf(n)));
    }
    assertThrows(IllegalArgumentException.class,
        () -> new ScaleDown(magnitude(2), 1, VarkaDecimalScale.BOUNDS.get(5), ScaleRound.DOWN, 0));
    assertThrows(IllegalArgumentException.class,
        () -> new ScaleDown(magnitude(2), 0, ten37, ScaleRound.DOWN, 0));
    assertThrows(IllegalArgumentException.class,
        () -> new ScaleDown(magnitude(2), 1, ten37, ScaleRound.DOWN, 2));
    assertThrows(IllegalArgumentException.class,
        () -> new ScaleDown(magnitude(3), 1, ten37, ScaleRound.DOWN, 0));
  }

  /**
   * The planted fault of `VARKA-363.md` 2.7, column 1 of {@code N * c} summed in one word. That
   * sum wraps only where {@code N0 c1 + N1 c0 >= 2^64}, so the plant can fire only where the
   * constant's two low limbs are large: at {@code k = 1} over a bound of a whole number of limbs
   * it does, and {@code 2^64 - 1}, every dividend limb all ones, is its witness. At the class C
   * sum's entry, {@code k = 1} under {@code 2 * 10^38 - 2}, and the 128-bit value's, the
   * constant's two low limbs sum below {@code 2^32}, so the one-word sum never wraps and no
   * value can catch the plant there: its refutation is the proof's, at the entries where it is
   * live.
   */
  @Test
  @DisplayName("the planted column-1 sum is caught by 2^64 - 1 where it can fire, and cannot fire "
      + "at the 128-bit entries")
  void plantedColumnOne() {
    BigInteger witness = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    for (int rung : new int[] {0, 1, 4, 8, 9}) {
      VarkaDecimalScale.Entry e = VarkaDecimalScale.of(1, VarkaDecimalScale.BOUNDS.get(rung));
      assertTrue(plantCaught(e, witness), "the plant missed 2^64 - 1 at rung " + rung);
    }
    for (int rung : new int[] {2, 3}) {
      long[] c = VarkaDecimalScale.of(1, VarkaDecimalScale.BOUNDS.get(rung)).limbs();
      assertTrue(c[0] + c[1] < 1L << 32, "the low limbs at rung " + rung + " sum past 2^32");
      VarkaDecimalScale.Entry e = VarkaDecimalScale.of(1, VarkaDecimalScale.BOUNDS.get(rung));
      assertFalse(plantCaught(e, e.bound()), "the plant fired at rung " + rung);
    }
  }

  private static boolean plantCaught(VarkaDecimalScale.Entry e, BigInteger n) {
    int words = wordsFor(e.bound());
    long[] row = row(n, words);
    for (int word = 0; word < words; word++) {
      var node = new ScaleDown(magnitude(words), e.k(), e.bound(), ScaleRound.HALF_UP, word);
      VarkaVectorIR planted = VarkaDecimalLowering.lower(node, VarkaEmitOptions.DEFAULTS,
          Set.of(PlantedFault.SCALE_COLUMN_ONE_WORD));
      if (lowered(planted, row)
          != lowered(VarkaDecimalLowering.lower(node, VarkaEmitOptions.DEFAULTS, Set.of()), row)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The lowered words at the two entries this row's 128-bit callers take, {@code k = 1} under
   * {@code 10^38 - 1} (a cut product with {@code p1 + p2 = 38}) and under {@code 2 * 10^38 - 2}
   * (a class C sum at equal scales), against {@code VarkaEmitBudget.MAX_CHAIN_DEPTH}: sixteen limb
   * products and a carry pass over nine columns put every word past the emitter's height budget
   * before the magnitude and the sign are counted, as row 362b's four-word product is. A finding
   * pinned for the compiler arms; a one-word bound at {@code k = 6} fits.
   */
  @Test
  @DisplayName("the 128-bit callers' networks are deeper than the emitter's height budget")
  void height() {
    for (int rung : new int[] {2, 3}) {
      for (int word = 0; word < 2; word++) {
        var node = new ScaleDown(magnitude(2), 1, VarkaDecimalScale.BOUNDS.get(rung),
            ScaleRound.HALF_UP, word);
        int h = height(VarkaDecimalLowering.lower(node, VarkaEmitOptions.DEFAULTS, Set.of()));
        assertTrue(h > VarkaEmitBudget.MAX_CHAIN_DEPTH, "rung " + rung + " word " + word
            + " height " + h);
      }
    }
    var narrow = new ScaleDown(magnitude(2), 6, VarkaDecimalScale.BOUNDS.get(0),
        ScaleRound.HALF_UP, 0);
    int h = height(VarkaDecimalLowering.lower(narrow, VarkaEmitOptions.DEFAULTS, Set.of()));
    assertTrue(h <= VarkaEmitBudget.MAX_CHAIN_DEPTH, "a one-word bound's height " + h);
  }

  /**
   * The regression the NULL rule exists for (`VARKA-363.md` 2.7, 11.3 decision 6): at {@code k =
   * 1} under {@code 2^64 - 1}, word 0 of the quotient reads no bit of the second magnitude word,
   * so a kernel without the rule answers a value where that word is null. The kernel and the
   * reference must both answer null, and the other rows' values must not move.
   */
  @Test
  @DisplayName("a scale-down whose second magnitude word is null is null in the kernel and the "
      + "reference, at two, four and eight long lanes")
  void nullSecondWord() {
    for (int words = 0; words < 2; words++) {
      var node = new ScaleDown(magnitude(2), 1, VarkaDecimalScale.BOUNDS.get(0),
          ScaleRound.HALF_UP, words);
      for (int lanes : new int[] {2, 4, 8}) {
        checkNullSecondWord(node, lanes);
      }
    }
  }

  private static void checkNullSecondWord(ScaleDown node, int lanes) {
    int length = lanes;
    VarkaEmitOptions options = VarkaDecimalPairSuite.DEEP.withLanesOverride(lanes);
    var emitted = VarkaEmitterFixtures.emit(List.of(node), 2, 0, options);
    var loaded = VarkaEmitterFixtures.load(emitted);
    try (Arena arena = Arena.ofConfined()) {
      var c0 = VarkaEmitterFixtures.makeLongInput(arena, length, i -> false, i -> 5L, false);
      var c1 = VarkaEmitterFixtures.makeLongInput(arena, length, i -> i == 0, i -> 0L, false);
      MemorySegment data = VarkaEmitterFixtures.alloc(arena, length * 8L);
      MemorySegment validity = VarkaEmitterFixtures.alloc(arena,
          VarkaEmitterFixtures.outputValidityBytes(options, length));
      validity.fill((byte) 0xFF);
      var out = new VarkaEmitterFixtures.Output(data, validity);
      int status = loaded.kernel().run(
          new long[] {c0.data().address(), c1.data().address()},
          new long[] {c0.validityAddress(length), c1.validityAddress(length)},
          new int[] {c0.nullCount(), c1.nullCount()},
          new long[] {out.data().address()}, new long[] {out.validity().address()},
          new int[0], new long[0], length,
          VarkaEmitterTestSupport.scratch(loaded.kernel(), length));
      assertEquals(0, status, "the batch runs");
      for (int i = 0; i < length; i++) {
        boolean[] isNull = new boolean[2];
        isNull[1] = i == 0;
        long[] row = {5L, 0L};
        var want = VarkaReference.longValue(node, row, isNull, new long[0]);
        boolean valid = ((validity.get(ValueLayout.JAVA_BYTE, i / 8) >>> (i % 8)) & 1) != 0;
        int rowIndex = i;
        if (want.isEmpty()) {
          assertFalse(valid, () -> node + " at " + rowIndex + " (word " + node.word()
              + ") is null in the kernel");
        } else {
          assertTrue(valid, () -> node + " at " + rowIndex + " (word " + node.word()
              + ") is not null in the kernel");
          assertEquals(want.getAsLong(), data.get(ValueLayout.JAVA_LONG, i * 8L),
              () -> node + " at " + rowIndex + " (word " + node.word() + ")");
        }
      }
    }
  }

  @Test
  @DisplayName("a null in any magnitude word, read or not, is null in the kernel and the "
      + "reference, at two and four words")
  void nullOtherMagnitudeWords() {
    for (int words : new int[] {2, 4}) {
      for (int nulled = 0; nulled < words; nulled++) {
        var node = new ScaleDown(magnitude(words), 1, VarkaDecimalScale.BOUNDS.get(0),
            ScaleRound.HALF_UP, 0);
        for (int lanes : new int[] {2, 4, 8}) {
          checkNullMagnitudeWord(node, nulled, lanes);
        }
      }
    }
  }

  private static void checkNullMagnitudeWord(ScaleDown node, int nulled, int lanes) {
    int length = lanes;
    int words = node.magnitude().size();
    VarkaEmitOptions options = VarkaDecimalPairSuite.DEEP.withLanesOverride(lanes);
    var emitted = VarkaEmitterFixtures.emit(List.of(node), words, 0, options);
    var loaded = VarkaEmitterFixtures.load(emitted);
    try (Arena arena = Arena.ofConfined()) {
      long[] dataAddresses = new long[words];
      long[] validityAddresses = new long[words];
      int[] nullCounts = new int[words];
      long[] row = new long[words];
      for (int w = 0; w < words; w++) {
        int column = w;
        var input = VarkaEmitterFixtures.makeLongInput(arena, length,
            i -> i == 0 && column == nulled, i -> column == 0 ? 5L : 0L, false);
        dataAddresses[w] = input.data().address();
        validityAddresses[w] = input.validityAddress(length);
        nullCounts[w] = input.nullCount();
        row[w] = w == 0 ? 5L : 0L;
      }
      MemorySegment data = VarkaEmitterFixtures.alloc(arena, length * 8L);
      MemorySegment validity = VarkaEmitterFixtures.alloc(arena,
          VarkaEmitterFixtures.outputValidityBytes(options, length));
      validity.fill((byte) 0xFF);
      var out = new VarkaEmitterFixtures.Output(data, validity);
      int status = loaded.kernel().run(dataAddresses, validityAddresses, nullCounts,
          new long[] {out.data().address()}, new long[] {out.validity().address()},
          new int[0], new long[0], length,
          VarkaEmitterTestSupport.scratch(loaded.kernel(), length));
      assertEquals(0, status, "the batch runs");
      for (int i = 0; i < length; i++) {
        boolean[] isNull = new boolean[words];
        isNull[nulled] = i == 0;
        var want = VarkaReference.longValue(node, row, isNull, new long[0]);
        boolean valid = ((validity.get(ValueLayout.JAVA_BYTE, i / 8) >>> (i % 8)) & 1) != 0;
        int rowIndex = i;
        if (want.isEmpty()) {
          assertFalse(valid, () -> node + " at " + rowIndex + " (word " + node.word()
              + ", null " + nulled + ") is null in the kernel");
        } else {
          assertTrue(valid, () -> node + " at " + rowIndex + " (word " + node.word()
              + ", null " + nulled + ") is not null in the kernel");
          assertEquals(want.getAsLong(), data.get(ValueLayout.JAVA_LONG, i * 8L),
              () -> node + " at " + rowIndex + " (word " + node.word() + ", null " + nulled
                  + ")");
        }
      }
    }
  }

  /**
   * The rule's other half: every magnitude word is read by the lowered graph, so a null in any of
   * them reaches the word's validity. At an entry where a word would otherwise go unread, the AND
   * with a zero constant is the only edge to it.
   */
  @Test
  @DisplayName("every magnitude word is reached by each word's lowered graph at every entry, "
      + "rounding and word")
  void everyMagnitudeWordIsRead() {
    for (VarkaDecimalScale.Entry e : VarkaDecimalScale.TABLE) {
      int words = wordsFor(e.bound());
      for (ScaleRound round : ScaleRound.values()) {
        for (int word = 0; word < words; word++) {
          List<VarkaVectorIR> magnitude = magnitude(words);
          var node = new ScaleDown(magnitude, e.k(), e.bound(), round, word);
          VarkaVectorIR lowered = VarkaDecimalLowering.lower(node, VarkaEmitOptions.DEFAULTS,
              Set.of());
          Set<VarkaVectorIR> reached = new HashSet<>();
          reach(lowered, magnitude, reached);
          for (int i = 0; i < words; i++) {
            int wordIndex = i;
            int quotientWord = word;
            assertTrue(reached.contains(magnitude.get(i)),
                () -> "word " + quotientWord + " of " + node
                    + " reads no bit of magnitude word " + wordIndex);
          }
        }
      }
    }
  }

  /** Marks the magnitude words {@code node} reads, stopping at them. */
  private static void reach(VarkaVectorIR node, List<VarkaVectorIR> magnitude,
      Set<VarkaVectorIR> reached) {
    if (magnitude.contains(node)) {
      reached.add(node);
      return;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      reach(child, magnitude, reached);
    }
  }

  /** A node's height as the analysis counts it: a leaf and a constant 0. */
  private static int height(VarkaVectorIR n) {
    return height(n, new IdentityHashMap<>());
  }

  private static int height(VarkaVectorIR n, Map<VarkaVectorIR, Integer> memo) {
    Integer done = memo.get(n);
    if (done != null) {
      return done;
    }
    VarkaVectorIR[] children = VarkaVectorIR.childrenOf(n);
    int h = 0;
    if (children.length > 0) {
      for (VarkaVectorIR c : children) {
        h = Math.max(h, height(c, memo));
      }
      h++;
    }
    memo.put(n, h);
    return h;
  }
}
