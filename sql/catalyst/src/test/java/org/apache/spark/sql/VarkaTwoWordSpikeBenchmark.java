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

package org.apache.spark.sql;

import java.io.IOException;
import java.io.Serializable;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntToLongFunction;
import java.util.stream.IntStream;

import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorShuffle;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChildProcess;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;

/**
 * What it costs to load and store a value of two 64-bit words (a wide decimal, a nanosecond
 * timestamp) at two long lanes with no operation that C2 leaves to the Vector API's Java code
 * there: VARKA-698's spike, whose plan has the rule for the verdict and the predictions.
 *
 * <p>On x86 C2 lowers no mask and no rearrange of two lanes. The {@link Form}s avoid both, each
 * its own way, and {@code REARRANGE} is the reference that does not. A value lies in a
 * sixteen-byte slot, the low word first. Every form runs the wide sum (two loads and a store) and
 * {@code x < y} into selection words (two loads). Their arithmetic has no mask and no compare: a
 * carry, a borrow and a sign are the top bit of a word, moved by shifts.
 *
 * <p>The forms work in units of 128 bits, two rows each. From the slots {@code (a0, a1)} and
 * {@code (b0, b1)} of a unit the low words are {@code (a0, b0)} and the high ones {@code (a1,
 * b1)}, and the same step over those two gives the slots back, so one pair of methods is both the
 * load and the store. At more than two lanes a group's rows therefore lie out of order, which the
 * store undoes and the comparison's last shift puts right ({@link #PAIR_SHIFT}).
 *
 * <p>Before it times a loop the run compiles it alone in a child JVM and writes what C2 left in
 * Java into the results file ({@link #fallbacks}); after it, the bytes a row the loop allocates.
 * Run it with {@code -XX:CompileCommand=dontinline,<this class>::loop*} and {@code
 * -XX:CompileCommand=inline,<this class>::body*}, which it requires, and with {@code
 * -XX:MaxVectorSize=16} for two lanes on x86.
 */
public class VarkaTwoWordSpikeBenchmark extends VarkaBenchmarkBase {

  /** The row counts: 48 bytes a row of the sum, so in L2, in L3 and past it. */
  private static final int[] LADDER = {4096, 262144, 4194304};

  /** Rows a timed iteration covers, so that one is long enough for a millisecond clock. */
  private static final long ROWS_PER_ITERATION = 1L << 24;

  private static final Settle.Bounds SETTLE_BOUNDS = new Settle.Bounds(8, 0.3, 30_000);

  /** Calls and rows that take a loop to C2 at its invocation count, here and in the child JVM. */
  private static final int PROBE_CALLS = 20_000;
  private static final int PROBE_ROWS = 64;

  /** What an output holds where no loop has written. */
  private static final byte UNWRITTEN = 0x5A;

  private static final VectorSpecies<Long> LS = LongVector.SPECIES_PREFERRED;
  private static final VectorSpecies<Integer> IS = IntVector.SPECIES_PREFERRED;
  static final int L = LS.length();
  private static final long VB = LS.vectorByteSize();
  private static final ByteOrder LE = ByteOrder.LITTLE_ENDIAN;
  private static final ValueLayout.OfLong WORD = ValueLayout.JAVA_LONG.withOrder(LE);

  /** Rows of one vector of slots. */
  private static final int H = L / 2;

  /** The reference's: the low words of each unit of two vectors, then the high words. */
  private static final VectorShuffle<Long> LOW_WORDS =
      VectorShuffle.fromOp(LS, j -> (j & 1) == 0 ? j : L + j - 1);
  private static final VectorShuffle<Long> HIGH_WORDS =
      VectorShuffle.fromOp(LS, j -> (j & 1) == 0 ? j + 1 : L + j);

  /** Exchanges the two words of each unit. */
  private static final VectorShuffle<Integer> EXCHANGE = VectorShuffle.fromOp(IS, i -> i ^ 2);

  /** The int lanes of each unit's upper word. */
  private static final VectorMask<Integer> UPPER =
      VectorMask.fromLong(IS, 0xCCCC_CCCC_CCCC_CCCCL & (-1L >>> (64 - IS.length())));

  /** The top bit of each unit's low word, and that of its high word. */
  private static final LongVector LOW_SIGN = byLane(j -> (j & 1) == 0 ? Long.MIN_VALUE : 0);
  private static final LongVector HIGH_SIGN = byLane(j -> (j & 1) == 0 ? 0 : Long.MIN_VALUE);

  /**
   * The shift that ends 64 rows of a comparison. A group's bits enter at the accumulator's top
   * and move down by {@code L} with each later group, so group {@code g}'s end at bit {@code g *
   * L + L - 1} in every lane; lane {@code j} holds the group's row {@code (j & 1) * H + j / 2}.
   */
  private static final LongVector PAIR_SHIFT = byLane(j -> L - 1 - ((j & 1) * H + j / 2));

  /** The same for {@code ADJ}, whose vector holds {@code H} rows, a row's bit in its odd lane. */
  private static final LongVector ADJ_SHIFT = byLane(j -> (j & 1) == 0 ? 0 : H - 1 - j / 2);

  private static LongVector byLane(IntToLongFunction value) {
    return LongVector.fromArray(LS, IntStream.range(0, L).mapToLong(value).toArray(), 0);
  }

  // --- The load and store forms. Every method is named body* for the inline command, and takes
  // its form as a constant, so that C2 folds the other forms away.

  /** How a loop takes the words of its slots apart and puts them back. */
  enum Form {
    /** The scalar loop, one row at a time. */
    S,
    /** The scalar comparison with no branch, by the vector forms' formula. */
    S_BITS,
    /** Two lanes only: two vectors of slots, a word of each inserted into the other. */
    LANE,
    /** Two lanes only: scalar loads inserted into lanes, and lanes read into scalar stores. */
    INSERT,
    /** Each unit's words exchanged by an int {@code rearrange} of one vector, then a blend. */
    SWAP,
    /** Two lanes only: a vector of slots blended with a word broadcast from memory. */
    BCAST,
    /** The slots as they lie, a row a unit; a carry moves up a lane. */
    ADJ,
    /** The two-vector {@code rearrange} of long lanes, as the decimal spikes load a pair. */
    REARRANGE
  }

  private static final Set<Form> TWO_LANES_ONLY = Set.of(Form.LANE, Form.INSERT, Form.BCAST);

  private static LongVector bodyVector(MemorySegment s, long at) {
    return LongVector.fromMemorySegment(LS, s, at, LE);
  }

  /** A vector of slots, or for {@code INSERT}, which reads none, a zero nothing uses. */
  private static LongVector bodySlots(MemorySegment s, long at, Form f) {
    return f == Form.INSERT ? LongVector.zero(LS) : bodyVector(s, at);
  }

  private static LongVector bodyExchange(LongVector v) {
    return v.reinterpretAsInts().rearrange(EXCHANGE).reinterpretAsLongs();
  }

  /** The lower word of each unit from {@code a}, the upper from {@code b}. */
  private static LongVector bodyBlend(LongVector a, LongVector b) {
    return a.reinterpretAsInts().blend(b.reinterpretAsInts(), UPPER).reinterpretAsLongs();
  }

  /** {@code (a0, b0)} of each unit: the low words of two vectors of slots, or the first slots. */
  private static LongVector bodyLows(LongVector a, LongVector b, Form f) {
    if (f == Form.LANE) {
      return a.withLane(1, b.lane(0));
    }
    return f == Form.REARRANGE ? a.rearrange(LOW_WORDS, b) : bodyBlend(a, bodyExchange(b));
  }

  /** {@code (a1, b1)} of each unit: the high words of two vectors of slots, or the second slots. */
  private static LongVector bodyHighs(LongVector a, LongVector b, Form f) {
    if (f == Form.LANE) {
      return b.withLane(0, a.lane(1));
    }
    return f == Form.REARRANGE ? a.rearrange(HIGH_WORDS, b) : bodyBlend(bodyExchange(a), b);
  }

  /** The low words of the group at {@code at}, whose slots are {@code a} and {@code b}. */
  private static LongVector bodyLoadLow(MemorySegment s, long at, LongVector a, LongVector b,
      Form f) {
    if (f == Form.INSERT) {
      return LongVector.broadcast(LS, s.get(WORD, at)).withLane(1, s.get(WORD, at + 16));
    }
    return f == Form.BCAST ? bodyBlend(a, LongVector.broadcast(LS, s.get(WORD, at + 16)))
        : bodyLows(a, b, f);
  }

  /** The high words of the same group. */
  private static LongVector bodyLoadHigh(MemorySegment s, long at, LongVector a, LongVector b,
      Form f) {
    if (f == Form.INSERT) {
      return LongVector.broadcast(LS, s.get(WORD, at + 8)).withLane(1, s.get(WORD, at + 24));
    }
    return f == Form.BCAST ? bodyBlend(LongVector.broadcast(LS, s.get(WORD, at + 8)), b)
        : bodyHighs(a, b, f);
  }

  private static void bodyStore(MemorySegment out, long at, LongVector lo, LongVector hi,
      Form f) {
    if (f == Form.INSERT) {
      out.set(WORD, at, lo.lane(0));
      out.set(WORD, at + 8, hi.lane(0));
      out.set(WORD, at + 16, lo.lane(1));
      out.set(WORD, at + 24, hi.lane(1));
    } else {
      bodyLows(lo, hi, f).intoMemorySegment(out, at, LE);
      bodyHighs(lo, hi, f).intoMemorySegment(out, at + VB, LE);
    }
  }

  // --- The arithmetic: a fact about a word is its top bit.

  /** The top bit of each lane as 1 or 0. */
  private static LongVector bodyTop(LongVector v) {
    return v.lanewise(VectorOperators.LSHR, 63);
  }

  /** The carry out of {@code s = a + b}, in the top bit. */
  private static LongVector bodyCarry(LongVector a, LongVector b, LongVector s) {
    return a.and(b).or(a.or(b).and(s.not()));
  }

  /** The borrow of {@code d = a - b}, in the top bit: whether {@code a < b} unsigned. */
  private static LongVector bodyBorrow(LongVector a, LongVector b, LongVector d) {
    return a.not().and(b).or(a.lanewise(VectorOperators.XOR, b).not().and(d));
  }

  /**
   * Whether {@code a < b} signed after a borrow, in the top bit, from {@code d = a - b - borrow}:
   * where the signs differ {@code a}'s says it, and where they agree {@code d} does not overflow.
   */
  private static LongVector bodyLess(LongVector a, LongVector b, LongVector d) {
    return a.and(b.not()).or(a.lanewise(VectorOperators.XOR, b).not().and(d));
  }

  /** {@code ADJ}'s carry: the top bit of each unit's low word, as a 1 in its high word. */
  private static LongVector bodyMovedUp(LongVector v) {
    return bodyExchange(bodyTop(v.and(LOW_SIGN)));
  }

  // --- The operations. A vector body takes the whole groups and leaves the last rows to the
  // scalar one, which is also the scalar loop.

  private static void bodyAdd(Data data, Form f) {
    MemorySegment x = data.x();
    MemorySegment y = data.y();
    MemorySegment out = data.out();
    int n = data.numRows();
    int whole = f == Form.S ? 0 : n - n % L;
    if (f == Form.ADJ) {
      for (int i = 0; i < whole; i += H) {
        long at = i * 16L;
        var xv = bodyVector(x, at);
        var yv = bodyVector(y, at);
        var s = xv.add(yv);
        s.add(bodyMovedUp(bodyCarry(xv, yv, s))).intoMemorySegment(out, at, LE);
      }
    } else {
      for (int i = 0; i < whole; i += L) {
        long at = i * 16L;
        var xa = bodySlots(x, at, f);
        var xb = bodySlots(x, at + VB, f);
        var ya = bodySlots(y, at, f);
        var yb = bodySlots(y, at + VB, f);
        var xl = bodyLoadLow(x, at, xa, xb, f);
        var yl = bodyLoadLow(y, at, ya, yb, f);
        var s = xl.add(yl);
        var hi = bodyLoadHigh(x, at, xa, xb, f).add(bodyLoadHigh(y, at, ya, yb, f))
            .add(bodyTop(bodyCarry(xl, yl, s)));
        bodyStore(out, at, s, hi, f);
      }
    }
    for (int i = whole; i < n; i++) {
      long at = i * 16L;
      long xl = x.get(WORD, at);
      long s = xl + y.get(WORD, at);
      out.set(WORD, at, s);
      out.set(WORD, at + 8, x.get(WORD, at + 8) + y.get(WORD, at + 8)
          + (Long.compareUnsigned(s, xl) < 0 ? 1 : 0));
    }
  }

  private static void bodyLt(Data data, Form f) {
    MemorySegment x = data.x();
    MemorySegment y = data.y();
    long[] words = data.words();
    int n = data.numRows();
    int whole = f == Form.S || f == Form.S_BITS ? 0 : n - n % 64;
    for (int i = 0; i < whole; i += 64) {
      // Made here, not read from a constant: C2 would keep a constant's box alive across the loop.
      var bits = LongVector.zero(LS);
      if (f == Form.ADJ) {
        for (int k = 0; k < 64; k += H) {
          long at = (i + k) * 16L;
          var xv = bodyVector(x, at);
          var yv = bodyVector(y, at);
          var d = xv.sub(yv);
          var less = bodyLess(xv, yv, d.sub(bodyMovedUp(bodyBorrow(xv, yv, d))));
          bits = bits.lanewise(VectorOperators.LSHR, H).or(less.and(HIGH_SIGN));
        }
      } else {
        for (int k = 0; k < 64; k += L) {
          long at = (i + k) * 16L;
          var xa = bodySlots(x, at, f);
          var xb = bodySlots(x, at + VB, f);
          var ya = bodySlots(y, at, f);
          var yb = bodySlots(y, at + VB, f);
          var xl = bodyLoadLow(x, at, xa, xb, f);
          var yl = bodyLoadLow(y, at, ya, yb, f);
          var xh = bodyLoadHigh(x, at, xa, xb, f);
          var yh = bodyLoadHigh(y, at, ya, yb, f);
          var borrow = bodyTop(bodyBorrow(xl, yl, xl.sub(yl)));
          var less = bodyLess(xh, yh, xh.sub(yh).sub(borrow));
          bits = bits.lanewise(VectorOperators.LSHR, L).or(less.and(Long.MIN_VALUE));
        }
      }
      words[i >>> 6] = bits.lanewise(VectorOperators.LSHR,
          f == Form.ADJ ? ADJ_SHIFT : PAIR_SHIFT).reduceLanes(VectorOperators.OR);
    }
    for (int i = whole; i < n; i += 64) {
      long word = 0;
      int rows = Math.min(64, n - i);
      for (int k = 0; k < rows; k++) {
        long at = (i + k) * 16L;
        long xh = x.get(WORD, at + 8);
        long yh = y.get(WORD, at + 8);
        if (f == Form.S_BITS) {
          long xl = x.get(WORD, at);
          long yl = y.get(WORD, at);
          long borrow = ((~xl & yl) | (~(xl ^ yl) & (xl - yl))) >>> 63;
          word |= (((xh & ~yh) | (~(xh ^ yh) & (xh - yh - borrow))) >>> 63) << k;
        } else {
          boolean lt = xh < yh
              || (xh == yh && Long.compareUnsigned(x.get(WORD, at), y.get(WORD, at)) < 0);
          word |= (lt ? 1L : 0L) << k;
        }
      }
      words[i >>> 6] = word;
    }
  }

  // --- The loops: a compile unit an operation and a form.

  static void loopAddS(Data d) { bodyAdd(d, Form.S); }
  static void loopAddLane(Data d) { bodyAdd(d, Form.LANE); }
  static void loopAddInsert(Data d) { bodyAdd(d, Form.INSERT); }
  static void loopAddSwap(Data d) { bodyAdd(d, Form.SWAP); }
  static void loopAddBcast(Data d) { bodyAdd(d, Form.BCAST); }
  static void loopAddAdj(Data d) { bodyAdd(d, Form.ADJ); }
  static void loopAddRearrange(Data d) { bodyAdd(d, Form.REARRANGE); }
  static void loopLtS(Data d) { bodyLt(d, Form.S); }
  static void loopLtSBits(Data d) { bodyLt(d, Form.S_BITS); }
  static void loopLtLane(Data d) { bodyLt(d, Form.LANE); }
  static void loopLtInsert(Data d) { bodyLt(d, Form.INSERT); }
  static void loopLtSwap(Data d) { bodyLt(d, Form.SWAP); }
  static void loopLtBcast(Data d) { bodyLt(d, Form.BCAST); }
  static void loopLtAdj(Data d) { bodyLt(d, Form.ADJ); }
  static void loopLtRearrange(Data d) { bodyLt(d, Form.REARRANGE); }

  @FunctionalInterface
  interface Loop extends Serializable {
    void apply(Data d);
  }

  /** The operations: the wide sum stored, and the comparison into selection words. */
  enum Op { ADD, LT }

  /** One arm: an operation in a form, by the loop that is its compile unit. */
  record Arm(Op op, Form form, String method, Loop loop) {

    Arm(Op op, Form form, Loop loop) {
      this(op, form, VarkaDecimalPairSpikeBenchmark.methodOf(loop), loop);
    }

    String label() {
      return (op == Op.ADD ? "x + y stored, " : "x < y into a selection word, ") + form;
    }
  }

  /** Every arm this width has, each operation's scalar loop first and its reference last. */
  static List<Arm> arms() {
    return List.of(
        new Arm(Op.ADD, Form.S, VarkaTwoWordSpikeBenchmark::loopAddS),
        new Arm(Op.ADD, Form.LANE, VarkaTwoWordSpikeBenchmark::loopAddLane),
        new Arm(Op.ADD, Form.INSERT, VarkaTwoWordSpikeBenchmark::loopAddInsert),
        new Arm(Op.ADD, Form.SWAP, VarkaTwoWordSpikeBenchmark::loopAddSwap),
        new Arm(Op.ADD, Form.BCAST, VarkaTwoWordSpikeBenchmark::loopAddBcast),
        new Arm(Op.ADD, Form.ADJ, VarkaTwoWordSpikeBenchmark::loopAddAdj),
        new Arm(Op.ADD, Form.REARRANGE, VarkaTwoWordSpikeBenchmark::loopAddRearrange),
        new Arm(Op.LT, Form.S, VarkaTwoWordSpikeBenchmark::loopLtS),
        new Arm(Op.LT, Form.S_BITS, VarkaTwoWordSpikeBenchmark::loopLtSBits),
        new Arm(Op.LT, Form.LANE, VarkaTwoWordSpikeBenchmark::loopLtLane),
        new Arm(Op.LT, Form.INSERT, VarkaTwoWordSpikeBenchmark::loopLtInsert),
        new Arm(Op.LT, Form.SWAP, VarkaTwoWordSpikeBenchmark::loopLtSwap),
        new Arm(Op.LT, Form.BCAST, VarkaTwoWordSpikeBenchmark::loopLtBcast),
        new Arm(Op.LT, Form.ADJ, VarkaTwoWordSpikeBenchmark::loopLtAdj),
        new Arm(Op.LT, Form.REARRANGE, VarkaTwoWordSpikeBenchmark::loopLtRearrange))
        .stream().filter(a -> L == 2 || !TWO_LANES_ONLY.contains(a.form())).toList();
  }

  // --- The data and the BigInteger answers.

  /** The edges of a word: around zero, and around the sign bit at both ends. */
  private static final long[] EDGES = {0, 1, -1, 2, Long.MAX_VALUE, Long.MIN_VALUE,
      Long.MIN_VALUE + 1};

  /** Rows after which every pairing of the edges in the four words has been in every lane. */
  static final int EDGE_ROWS = 3 * 7 * 7 * 7 * 7 * L;

  /**
   * Two columns of slots, each exactly as long as its rows, and the outputs: slots, with four past
   * the last row that no loop may write, and selection words.
   */
  record Data(int numRows, MemorySegment x, MemorySegment y, MemorySegment out, long[] words) {}

  /**
   * The columns of {@code n} rows. Each third row pairs the edges, in a cycle of an odd length, so
   * that a pairing meets every lane; the others are random, one in eight of them with {@code y}'s
   * high word {@code x}'s, where the low words decide the comparison.
   */
  static Data data(Arena arena, int n) {
    var d = new Data(n, arena.allocate(n * 16L, 64), arena.allocate(n * 16L, 64),
        arena.allocate(n * 16L + 64, 64), new long[(n + 63) / 64]);
    var r = new Random(698);
    for (int i = 0; i < n; i++) {
      long[] w = r.longs(4).toArray();
      if (i % 3 == 0) {
        for (int k = 0, e = i / 3; k < 4; k++, e /= 7) {
          w[k] = EDGES[e % 7];
        }
      } else if (i % 8 == 1) {
        w[3] = w[1];
      }
      for (int k = 0; k < 4; k++) {
        (k < 2 ? d.x() : d.y()).set(WORD, i * 16L + 8 * (k & 1), w[k]);
      }
    }
    return d;
  }

  /** A sum is exact modulo this. */
  private static final BigInteger MODULUS = BigInteger.ONE.shiftLeft(128);

  /** The signed value of the slot at {@code row}. */
  static BigInteger slot(MemorySegment s, int row) {
    return BigInteger.valueOf(s.get(WORD, row * 16L + 8)).shiftLeft(64)
        .or(new BigInteger(Long.toUnsignedString(s.get(WORD, row * 16L))));
  }

  /** Runs {@code arm} once over cleared outputs and checks its own against {@code BigInteger}. */
  private static void check(Arm arm, Data d) {
    d.out().fill(UNWRITTEN);
    Arrays.fill(d.words(), -1L);
    arm.loop().apply(d);
    int n = d.numRows();
    for (int i = 0; i < n; i++) {
      BigInteger x = slot(d.x(), i);
      BigInteger y = slot(d.y(), i);
      boolean agrees = arm.op() == Op.ADD
          ? x.add(y).subtract(slot(d.out(), i)).mod(MODULUS).signum() == 0
          : (d.words()[i >>> 6] >>> i & 1) == (x.compareTo(y) < 0 ? 1 : 0);
      if (!agrees) {
        throw requirementFailed(arm.label() + " disagrees with BigInteger in row " + i + " of "
            + n);
      }
    }
    long last = arm.op() == Op.LT && n % 64 != 0 ? d.words()[n >>> 6] >>> n : 0;
    require(last == 0, arm.label() + " sets bits past row " + n);
    for (long at = n * 16L; at < d.out().byteSize(); at++) {
      require(d.out().get(ValueLayout.JAVA_BYTE, at) == UNWRITTEN,
          arm.label() + " wrote past the last of " + n + " rows");
    }
  }

  /** Checks every arm over {@code n} rows. */
  static void checkAll(int n) {
    try (Arena arena = Arena.ofConfined()) {
      Data d = data(arena, n);
      arms().forEach(arm -> check(arm, d));
    }
  }

  // --- The evidence: the Vector API calls C2 leaves in Java, read in a child JVM.

  /** Calls {@code arm} until C2 has compiled its loop at its invocation count. */
  private static void prime(Arm arm) {
    try (Arena arena = Arena.ofConfined()) {
      drive(arm, data(arena, PROBE_ROWS), PROBE_CALLS);
    }
  }

  private static void drive(Arm arm, Data d, int reps) {
    for (int r = 0; r < reps; r++) {
      arm.loop().apply(d);
    }
  }

  /** The child JVM: compiles the one loop it is given the name of. */
  static final class Probe {

    public static void main(String[] args) {
      prime(arms().stream().filter(a -> a.method().equals(args[0])).findFirst().orElseThrow());
    }
  }

  private static String command(String command, String methods) {
    return "-XX:CompileCommand=" + command + "," + VarkaTwoWordSpikeBenchmark.class.getName()
        + "::" + methods;
  }

  /**
   * The Vector API calls C2 left in Java in {@code arm}'s loop, counted by method; empty where it
   * lowered every one. A child JVM with this one's flags (the width, any {@code UseAVX}) compiles
   * the loop alone under {@code PrintInlining}, and the remainder spike's parser reads the
   * decisions of its last C2 compile, a body left out of line among them. The parser throws where
   * it finds no such compile, or nothing to read in it, so an empty answer says none was left.
   */
  static Map<String, Integer> fallbacks(Arm arm) {
    var command = new ArrayList<String>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
        .filter(a -> !a.startsWith("-agent") && !a.startsWith("-javaagent")
            && !a.startsWith("-Xrun"))
        .forEach(command::add);
    command.addAll(List.of("-XX:+UnlockDiagnosticVMOptions", "-Xbatch", "-XX:+PrintCompilation",
        "-XX:CompileCommand=quiet", command("dontinline", "loop*"), command("inline", "body*"),
        command("PrintInlining", "loop*"), "-cp",
        VarkaDecimalRemainderSpikeBenchmark.childClassPath(), Probe.class.getName(),
        arm.method()));
    var lines = new ArrayList<String>();
    try {
      VarkaChildProcess.run("the intrinsic check of " + arm.method(),
          new ProcessBuilder(command), 300, lines::add).requireSuccess(true);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    var byMethod = new TreeMap<String, Integer>();
    for (String call : VarkaDecimalRemainderSpikeBenchmark.fallbacks(lines,
        VarkaTwoWordSpikeBenchmark.class.getName(), arm.method(), false)) {
      // A call reads "@ <bci> <class>::<method> (<n> bytes) <verdicts>".
      String site = call.split(" ")[2];
      byMethod.merge(site.substring(site.lastIndexOf('.') + 1), 1, Integer::sum);
    }
    return byMethod;
  }

  /** Whether C2 is known to leave the reference's calls in Java here: two long lanes on x86. */
  static boolean referenceFallsBack() {
    return L == 2 && VarkaHostIsa.isX86(System.getProperty("os.arch", ""));
  }

  /** Writes a vector loop's evidence into the results file; returns the arm's label. */
  private String evidence(Arm arm) {
    if (arm.form() == Form.S || arm.form() == Form.S_BITS) {
      return arm.label();
    }
    Map<String, Integer> left = fallbacks(arm);
    note("intrinsic check, " + arm.method() + ": " + (left.isEmpty()
        ? "no call of the fallback" : "calls left in Java, by method: " + left));
    if (left.isEmpty() && arm.form() == Form.REARRANGE && referenceFallsBack()) {
      note("THE CHECK PROVES NOTHING: it reads no fallback in the reference " + arm.method());
    }
    return arm.label() + (left.isEmpty() ? "" : " [Java fallback]");
  }

  // --- The benchmark.

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    // A filtered run neither probes nor drives the arms it does not time.
    var arms = arms().stream()
        .filter(a -> a.label().contains(only().orElse(""))).toList();
    if (dryRun()) {
      return;
    }
    VarkaTierWitness.readCodeList();
    var flags = ManagementFactory.getRuntimeMXBean().getInputArguments();
    for (String[] c : new String[][] {{"dontinline", "loop*"}, {"inline", "body*"}}) {
      require(flags.stream().anyMatch(a -> VarkaDecimalPairSpikeBenchmark.isCommand(a,
          VarkaTwoWordSpikeBenchmark.class.getName(), c[0], c[1])),
          command(c[0], c[1]) + " is not set");
    }
    // The witness records from before any loop runs, so it knows every compile of the class.
    VarkaTierWitness.get().watch(VarkaTwoWordSpikeBenchmark.class.getName());
    try {
      String at = " at " + LS.vectorBitSize() + " bits";
      section("two-word values, the load and store forms" + at,
          () -> runLadder(arms.stream().filter(a -> a.form() != Form.REARRANGE).toList()));
      // Last, so that its Java code is in no profile the other forms were compiled with.
      section("two-word values, the reference" + at, () -> runLadder(arms.stream()
          .filter(a -> a.form() == Form.REARRANGE || a.form() == Form.S).toList()));
    } finally {
      VarkaTierWitness.close();
    }
  }

  private void runLadder(List<Arm> arms) {
    var labels = new HashMap<Arm, String>();
    arms.forEach(arm -> labels.put(arm, evidence(arm)));
    for (int n : LADDER) {
      for (Op op : Op.values()) {
        try (Arena arena = Arena.ofConfined()) {
          runTable(data(arena, n), op, arms.stream().filter(a -> a.op() == op).toList(), labels);
        }
      }
    }
  }

  private void runTable(Data d, Op op, List<Arm> arms, Map<Arm, String> labels) {
    int n = d.numRows();
    int reps = (int) (ROWS_PER_ITERATION / n);
    var benchmark = benchmark(op + " over " + n + " rows", (long) n * reps).timed().build();
    for (Arm arm : arms) {
      var settled = new AtomicBoolean();
      benchmark.addTimerCase(labels.get(arm), timer -> {
        if (settled.compareAndSet(false, true)) {
          prime(arm);
          TierState state = Settle.drive(new Settle(VarkaTwoWordSpikeBenchmark.class,
              Set.of(arm.method()), Map.of(), () -> drive(arm, d, reps), SETTLE_BOUNDS, true));
          if (!state.settled()) {
            note("NOT SETTLED: " + arm.label() + " at " + n + " rows" + state.why());
          }
          check(arm, d);
        }
        timer.startTiming();
        drive(arm, d, reps);
        timer.stopTiming();
      });
    }
    runCases(benchmark);
    // Read after the timing: a loop the child JVM lowered whole can still box here, compiled
    // with the profiles the other arms left (VARKA-577.md 10.4).
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    for (Arm arm : arms) {
      long before = threads.getCurrentThreadAllocatedBytes();
      drive(arm, d, reps);
      double bytes = (threads.getCurrentThreadAllocatedBytes() - before) / ((double) n * reps);
      note(String.format(Locale.ROOT, "allocated, %s at %d rows: %.1f bytes a row%s",
          arm.label(), n, bytes, bytes > 1 ? ", BOXED" : ""));
    }
  }
}
