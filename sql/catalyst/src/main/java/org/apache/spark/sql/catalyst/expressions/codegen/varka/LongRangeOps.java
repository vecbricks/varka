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

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * The least and the greatest <i>live</i> value of a 64-bit Arrow column: the range of a batch,
 * which VARKA-682's caller will read to choose what a kernel is given for that batch.
 *
 * <p>It lives beside {@link IntRangeOps} for that class's reason: the engine module is a
 * test-scope dependency, and a kernel helper called on the batch path has to be on the compile
 * classpath.
 *
 * <p>The shape: raw addresses in, the source validity read only when
 * {@code 0 < nullCount < length}, a loop of whole lane groups and a scalar tail. A null lane's
 * storage is undefined and can hold any long, so the lane takes the identity of {@code min} or
 * of {@code max} before it meets the accumulators.
 *
 * <p>The pass has several forms, one set for a column with no null row ({@link Dense}) and one
 * for a column with nulls ({@link Nulls}). They give one answer and differ in cost, which depends
 * on the vector width. The short entry runs the form that {@link #defaultDense} and
 * {@link #defaultNulls} choose for the host, and the long one takes both by name, for the suites
 * and the benchmark. The choice follows the forms' measured costs ({@code VARKA-811.md} 9).
 *
 * <p>A lane group with nulls takes one of two loops, by {@link #noMask}. Where C2 is known to
 * lower a long mask from a word and a blend, x86 above two long lanes, the loop blends the
 * identity in under a mask. Everywhere else, x86 at two lanes or fewer and every other
 * architecture, the loop makes the same blend as bit arithmetic on the validity bits and makes no
 * mask.
 *
 * <p>The vector accumulators are folded one lane at a time with {@code lane(j)}, not with
 * {@code reduceLanes}: a long {@code MIN} or {@code MAX} reduction has no vector instruction
 * below AVX-512 and would run as the Vector API's Java fallback.
 *
 * <p>Each step calls {@code min} and {@code max} on the vector of the rows, with the accumulator
 * as the argument. C2 knows the class of a loaded vector, but that of one the loop carries only
 * from the profile of the call, and it stops trusting profiles once the past traps of all it has
 * inlined add up to a limit ({@code PerMethodTrapLimit}). An accumulator called on would then be
 * an object on the heap in every step, in some JVMs and not in others.
 *
 * <p>A call with no live row returns false and leaves the empty range, {@code Long.MAX_VALUE}
 * and {@code Long.MIN_VALUE}, so {@code out} never keeps the range of an earlier call.
 */
public final class LongRangeOps {

  private static final VectorSpecies<Long> SPECIES = LongVector.SPECIES_PREFERRED;

  static {
    // This class runs vector code on the query path without a kernel, so the shared Vector API
    // templates are warmed before its first use (see VarkaVectorTemplateWarmup).
    VarkaVectorTemplateWarmup.beforeVectorCode();
  }

  private static final ByteOrder ORDER = ByteOrder.LITTLE_ENDIAN;
  private static final ValueLayout.OfLong WORD =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ORDER);
  private static final int LANES = SPECIES.length();

  /** One lane group's validity bits. */
  private static final long GROUP_MASK = (1L << LANES) - 1;

  /** Lane {@code j} holds {@code j}: the shift that brings lane {@code j}'s validity bit down. */
  private static final long[] LANE_INDEX = new long[LANES];

  static {
    for (int j = 0; j < LANES; j++) {
      LANE_INDEX[j] = j;
    }
  }

  private static final String ARCH = System.getProperty("os.arch", "");

  /** Whether this JVM's lane groups skip nulls with no mask: {@link #noMask} of its host. */
  public static final boolean NO_MASK = noMask(VarkaHostIsa.isX86(ARCH), LANES);

  /** The forms of the pass over a column with no null row. */
  public enum Dense {
    /** One row at a time. */
    SCALAR,
    /** A vector a step into one pair of accumulators, one for the least and one for the most. */
    ONE_PAIR,
    /** Two vectors a step, each into its own pair, so that neither waits for the other. */
    TWO_PAIRS
  }

  /** The forms of the pass over a column with nulls. */
  public enum Nulls {
    /** One row at a time. */
    SCALAR,
    /** A null lane takes the identity in a blend under a mask made from the validity bits. */
    MASK,
    /** The same blend as bit arithmetic on the validity bits, with no mask. */
    NO_MASK,
    /** {@link #NO_MASK} with two vectors a step, each into its own pair of accumulators. */
    TWO_PAIRS,
    /**
     * The bitmap read 64 rows at a time: rows all live go through the loop with no validity, rows
     * all null are passed over, and mixed ones are blended with no mask from the word in hand. The
     * rows after the last whole word go through {@link #MASK} or {@link #NO_MASK}, by
     * {@link LongRangeOps#NO_MASK}.
     */
    WORDS
  }

  /** The form the short entry runs over a column of 64 rows or more with no null row. */
  public static final Dense DEFAULT_DENSE = defaultDense(ARCH, LANES);

  /** The form the short entry runs over a column with nulls. */
  public static final Nulls DEFAULT_NULLS = defaultNulls(ARCH, LANES);

  private LongRangeOps() {}

  /**
   * Whether a lane group skips nulls with no mask: everywhere but x86 above two long lanes.
   *
   * @param x86 whether the host is x86
   * @param lanes the preferred species' count of long lanes
   */
  static boolean noMask(boolean x86, int lanes) {
    return !(x86 && lanes > 2);
  }

  /**
   * The form for a column with no null row. Two pairs are the fastest on x86 at two and at four
   * long lanes, and on a 64-bit Arm at two; at any other count, and on another architecture, no
   * measurement chooses them.
   *
   * @param arch the host's {@code os.arch}
   * @param lanes the preferred species' count of long lanes
   */
  static Dense defaultDense(String arch, int lanes) {
    boolean measured = (VarkaHostIsa.isX86(arch) && (lanes == 2 || lanes == 4))
        || (VarkaHostIsa.isAarch64(arch) && lanes == 2);
    return measured ? Dense.TWO_PAIRS : Dense.ONE_PAIR;
  }

  /**
   * The form for a column with nulls: the bitmap by words on x86, measured at two and at four long
   * lanes and carried over to eight, and on a 64-bit Arm at two, as measured; elsewhere the lane
   * group's loop, which makes no mask there.
   *
   * @param arch the host's {@code os.arch}
   * @param lanes the preferred species' count of long lanes
   */
  static Nulls defaultNulls(String arch, int lanes) {
    boolean words = (VarkaHostIsa.isX86(arch) && lanes >= 2)
        || (VarkaHostIsa.isAarch64(arch) && lanes == 2);
    return words ? Nulls.WORDS : Nulls.NO_MASK;
  }

  /**
   * Writes the least live value of {@code src[0 .. length)} to {@code out[0]} and the greatest to
   * {@code out[1]}.
   *
   * @param srcData address of the int64 data buffer, read only where some row is live
   * @param srcValidity address of the validity bitmap, dereferenced only when
   *                    {@code 0 < srcNullCount < length}; a null-free or all-null caller may
   *                    pass {@code 0L}
   * @param srcNullCount how many of the {@code length} rows are null
   * @param length the row count
   * @param out two elements or more; written on every call
   * @return whether any row is live; false leaves {@code out[0] = Long.MAX_VALUE} and
   *         {@code out[1] = Long.MIN_VALUE}
   */
  public static boolean leastAndGreatest(long srcData, long srcValidity, int srcNullCount,
      int length, long[] out) {
    // A few vectors do not repay the second pair's fold. A bitmap of no whole word needs no such
    // test: the form by words is the lane group's loop there.
    Dense dense = length < 64 ? Dense.ONE_PAIR : DEFAULT_DENSE;
    return leastAndGreatest(srcData, srcValidity, srcNullCount, length, out, dense, DEFAULT_NULLS);
  }

  /**
   * {@link #leastAndGreatest(long, long, int, int, long[])} with both forms named, so that a
   * test or a benchmark runs any form in any JVM. {@code dense} runs where {@code srcNullCount}
   * is 0 and {@code nulls} where it is not. Public for the benchmark, whose jar
   * {@code spark-submit} loads with another class loader.
   */
  public static boolean leastAndGreatest(long srcData, long srcValidity, int srcNullCount,
      int length, long[] out, Dense dense, Nulls nulls) {
    out[0] = Long.MAX_VALUE;
    out[1] = Long.MIN_VALUE;
    if (length == 0 || srcNullCount == length) {
      return false;
    }
    long bytes = length * 8L;
    long bits = (length + 7) / 8L;
    // The forms the short entry can run make no segment and give no other method a vector: where
    // C2 leaves a call, each would be an object on the heap for every batch.
    if (srcNullCount > 0) {
      switch (nulls) {
        case SCALAR -> scalarNulls(VarkaSegments.map(srcData, bytes),
            VarkaSegments.map(srcValidity, bits), length, out);
        case MASK -> nullsMasked(srcData, srcValidity, 0, length, out);
        case NO_MASK -> nullsNoMask(srcData, srcValidity, 0, length, out);
        case TWO_PAIRS -> nullsTwoPairs(VarkaSegments.map(srcData, bytes),
            VarkaSegments.map(srcValidity, bits), length, out);
        case WORDS -> nullsByWords(srcData, srcValidity, length, out);
      }
    } else {
      switch (dense) {
        case SCALAR -> scalar(VarkaSegments.map(srcData, bytes), length, out);
        case ONE_PAIR -> dense(srcData, length, out);
        case TWO_PAIRS -> denseTwoPairs(srcData, length, out);
      }
    }
    return out[0] <= out[1];
  }

  /** The loop over a column with no null row. */
  private static void dense(long srcData, int length, long[] out) {
    MemorySegment src = VarkaSegments.memory(srcData, length * 8L);
    LongVector least = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector greatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    long loopBound = SPECIES.loopBound(length);
    long i = 0;
    for (; i < loopBound; i += LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, srcData + i * 8L, ORDER);
      least = v.min(least);
      greatest = v.max(greatest);
    }
    for (int j = 0; j < LANES; j++) {
      take(least.lane(j), greatest.lane(j), out);
    }
    for (; i < length; i++) {
      take(src.get(WORD, srcData + i * 8L), out);
    }
  }

  /** The loop that skips null rows under a mask, from the row {@code from}, a multiple of 64. */
  private static void nullsMasked(long srcData, long srcValidity, long from, int length,
      long[] out) {
    MemorySegment src = VarkaSegments.memory(srcData, length * 8L);
    MemorySegment validity = VarkaSegments.memory(srcValidity, (length + 7) / 8L);
    LongVector noLeast = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector noGreatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    LongVector least = noLeast;
    LongVector greatest = noGreatest;
    long loopBound = SPECIES.loopBound(length);
    long i = from;
    for (; i < loopBound; i += LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, srcData + i * 8L, ORDER);
      VectorMask<Long> live = VectorMask.fromLong(SPECIES, groupBits(validity, srcValidity, i));
      // Both blends are on the loaded vector, off the chain that carries the accumulators.
      least = noLeast.blend(v, live).min(least);
      greatest = noGreatest.blend(v, live).max(greatest);
    }
    for (int j = 0; j < LANES; j++) {
      take(least.lane(j), greatest.lane(j), out);
    }
    nullsTail(srcData, srcValidity, i, length, out);
  }

  /**
   * The loop that skips null rows with bit arithmetic, making no mask, from the row {@code from},
   * a multiple of 64.
   */
  private static void nullsNoMask(long srcData, long srcValidity, long from, int length,
      long[] out) {
    MemorySegment src = VarkaSegments.memory(srcData, length * 8L);
    MemorySegment validity = VarkaSegments.memory(srcValidity, (length + 7) / 8L);
    LongVector noLeast = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector least = noLeast;
    LongVector greatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    LongVector laneIndex = LongVector.fromArray(SPECIES, LANE_INDEX, 0);
    long loopBound = SPECIES.loopBound(length);
    long i = from;
    for (; i < loopBound; i += LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, srcData + i * 8L, ORDER);
      // 0 in a live lane, -1 in a null one: the lane's validity bit, less one.
      LongVector dead = LongVector.broadcast(SPECIES, groupBits(validity, srcValidity, i))
          .lanewise(VectorOperators.LSHR, laneIndex).and(1L).add(-1L);
      // x ^ ((x ^ y) & m) is y where m is all ones: Long.MAX_VALUE in a null lane.
      LongVector forLeast =
          v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.XOR, noLeast).and(dead));
      least = forLeast.min(least);
      // Long.MAX_VALUE ^ -1 is Long.MIN_VALUE: the null lanes become the identity of max.
      greatest = forLeast.lanewise(VectorOperators.XOR, dead).max(greatest);
    }
    for (int j = 0; j < LANES; j++) {
      take(least.lane(j), greatest.lane(j), out);
    }
    nullsTail(srcData, srcValidity, i, length, out);
  }

  /** The rows of a column with no null, one at a time. */
  private static void scalar(MemorySegment src, int length, long[] out) {
    long least = out[0];
    long greatest = out[1];
    for (long i = 0; i < length; i++) {
      long value = src.get(WORD, i * 8L);
      least = Math.min(least, value);
      greatest = Math.max(greatest, value);
    }
    out[0] = least;
    out[1] = greatest;
  }

  /** The rows of a column with nulls, one at a time, the null ones skipped. */
  private static void scalarNulls(MemorySegment src, MemorySegment validity, int length,
      long[] out) {
    long least = out[0];
    long greatest = out[1];
    for (long i = 0; i < length; i++) {
      int bits = validity.get(ValueLayout.JAVA_BYTE, i >>> 3);
      if (((bits >>> (int) (i & 7)) & 1) != 0) {
        long value = src.get(WORD, i * 8L);
        least = Math.min(least, value);
        greatest = Math.max(greatest, value);
      }
    }
    out[0] = least;
    out[1] = greatest;
  }

  /**
   * {@link #dense} with two vectors a step. The rows after the last whole pair of vectors, fewer
   * than two vectors of them, go through the scalar tail.
   */
  private static void denseTwoPairs(long srcData, int length, long[] out) {
    MemorySegment src = VarkaSegments.memory(srcData, length * 8L);
    LongVector least = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector greatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    LongVector least2 = least;
    LongVector greatest2 = greatest;
    long loopBound = length - length % (2L * LANES);
    long i = 0;
    for (; i < loopBound; i += 2L * LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, srcData + i * 8L, ORDER);
      LongVector w = LongVector.fromMemorySegment(SPECIES, src, srcData + (i + LANES) * 8L, ORDER);
      least = v.min(least);
      greatest = v.max(greatest);
      least2 = w.min(least2);
      greatest2 = w.max(greatest2);
    }
    least = least.min(least2);
    greatest = greatest.max(greatest2);
    for (int j = 0; j < LANES; j++) {
      take(least.lane(j), greatest.lane(j), out);
    }
    for (; i < length; i++) {
      take(src.get(WORD, srcData + i * 8L), out);
    }
  }

  /** {@link #nullsNoMask} with two vectors a step, the rest of the rows as its scalar tail. */
  private static void nullsTwoPairs(MemorySegment src, MemorySegment validity, int length,
      long[] out) {
    LongVector noLeast = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector least = noLeast;
    LongVector greatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    LongVector least2 = least;
    LongVector greatest2 = greatest;
    LongVector laneIndex = LongVector.fromArray(SPECIES, LANE_INDEX, 0);
    long loopBound = length - length % (2L * LANES);
    long i = 0;
    for (; i < loopBound; i += 2L * LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, i * 8L, ORDER);
      LongVector w = LongVector.fromMemorySegment(SPECIES, src, (i + LANES) * 8L, ORDER);
      LongVector dead = dead(groupBits(validity, 0L, i), laneIndex);
      LongVector dead2 = dead(groupBits(validity, 0L, i + LANES), laneIndex);
      LongVector forLeast =
          v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.XOR, noLeast).and(dead));
      LongVector forLeast2 =
          w.lanewise(VectorOperators.XOR, w.lanewise(VectorOperators.XOR, noLeast).and(dead2));
      least = forLeast.min(least);
      greatest = forLeast.lanewise(VectorOperators.XOR, dead).max(greatest);
      least2 = forLeast2.min(least2);
      greatest2 = forLeast2.lanewise(VectorOperators.XOR, dead2).max(greatest2);
    }
    fold(least.min(least2), greatest.max(greatest2), out);
    nullsTail(src.address(), validity.address(), i, length, out);
  }

  /**
   * Takes the bitmap a 64-bit word at a time, and each stretch of words of one kind (all rows
   * live, all null, or mixed) to the loop for that kind, so that a loop has its own method and
   * only scalars cross the calls. A word is read only where all 64 of its rows are rows of the
   * column, so its 8 bytes are inside the bitmap; the rows after the last whole word go through
   * the loop that reads the bitmap by bytes.
   */
  private static void nullsByWords(long srcData, long srcValidity, int length, long[] out) {
    long whole = length & ~63L;
    MemorySegment validity = VarkaSegments.memory(srcValidity, whole >>> 3);
    long from = 0;
    while (from < whole) {
      long word = validity.get(WORD, srcValidity + (from >>> 3));
      long to = from + 64;
      if (word == 0L || word == -1L) {
        while (to < whole && validity.get(WORD, srcValidity + (to >>> 3)) == word) {
          to += 64;
        }
        if (word != 0L) {
          liveRows(srcData, from, to, out);
        }
      } else {
        while (to < whole && isMixed(validity.get(WORD, srcValidity + (to >>> 3)))) {
          to += 64;
        }
        mixedWords(srcData, srcValidity, from, to, out);
      }
      from = to;
    }
    if (whole < length) {
      if (NO_MASK) {
        nullsNoMask(srcData, srcValidity, whole, length, out);
      } else {
        nullsMasked(srcData, srcValidity, whole, length, out);
      }
    }
  }

  /** Whether a word of the bitmap has a live row and a null one. */
  private static boolean isMixed(long word) {
    return word != 0L && word != -1L;
  }

  /** {@link #dense}'s loop over the rows {@code [from, to)}, a whole count of vectors. */
  private static void liveRows(long srcData, long from, long to, long[] out) {
    MemorySegment src = VarkaSegments.memory(srcData + from * 8L, (to - from) * 8L);
    LongVector least = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector greatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    for (long i = from; i < to; i += LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, srcData + i * 8L, ORDER);
      least = v.min(least);
      greatest = v.max(greatest);
    }
    for (int j = 0; j < LANES; j++) {
      take(least.lane(j), greatest.lane(j), out);
    }
  }

  /**
   * {@link #nullsNoMask}'s loop over the rows {@code [from, to)}, both multiples of 64, with the
   * validity bits taken from the word of the bitmap that holds them.
   */
  private static void mixedWords(long srcData, long srcValidity, long from, long to, long[] out) {
    MemorySegment src = VarkaSegments.memory(srcData + from * 8L, (to - from) * 8L);
    MemorySegment validity =
        VarkaSegments.memory(srcValidity + (from >>> 3), (to - from) >>> 3);
    LongVector noLeast = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector least = noLeast;
    LongVector greatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    LongVector laneIndex = LongVector.fromArray(SPECIES, LANE_INDEX, 0);
    long word = 0L;
    for (long i = from; i < to; i += LANES) {
      if ((i & 63) == 0) {
        word = validity.get(WORD, srcValidity + (i >>> 3));
      }
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, srcData + i * 8L, ORDER);
      // A shift of a long takes its count modulo 64: the word's bits from row i on.
      LongVector dead = LongVector.broadcast(SPECIES, word >>> i)
          .lanewise(VectorOperators.LSHR, laneIndex).and(1L).add(-1L);
      LongVector forLeast =
          v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.XOR, noLeast).and(dead));
      least = forLeast.min(least);
      greatest = forLeast.lanewise(VectorOperators.XOR, dead).max(greatest);
    }
    for (int j = 0; j < LANES; j++) {
      take(least.lane(j), greatest.lane(j), out);
    }
  }

  /**
   * 0 in a live lane, -1 in a null one, from the lane group's validity bits, lane 0 at bit 0.
   * Higher bits of {@code bits} are not read.
   */
  private static LongVector dead(long bits, LongVector laneIndex) {
    return LongVector.broadcast(SPECIES, bits)
        .lanewise(VectorOperators.LSHR, laneIndex).and(1L).add(-1L);
  }

  /** Folds the accumulators' lanes into {@code out}. */
  private static void fold(LongVector least, LongVector greatest, long[] out) {
    for (int j = 0; j < LANES; j++) {
      out[0] = Math.min(out[0], least.lane(j));
      out[1] = Math.max(out[1], greatest.lane(j));
    }
  }

  /** Folds one live value into {@code out}. */
  private static void take(long value, long[] out) {
    take(value, value, out);
  }

  /** Folds a lane of each accumulator into {@code out}. */
  private static void take(long least, long greatest, long[] out) {
    out[0] = Math.min(out[0], least);
    out[1] = Math.max(out[1], greatest);
  }

  /** The rows from {@code from} to {@code length}, one at a time, the null ones skipped. */
  private static void nullsTail(long srcData, long srcValidity, long from, int length,
      long[] out) {
    MemorySegment src = VarkaSegments.memory(srcData, length * 8L);
    MemorySegment validity = VarkaSegments.memory(srcValidity, (length + 7) / 8L);
    for (long i = from; i < length; i++) {
      int bits = validity.get(ValueLayout.JAVA_BYTE, srcValidity + (i >>> 3));
      if (((bits >>> (int) (i & 7)) & 1) != 0) {
        take(src.get(WORD, srcData + i * 8L), out);
      }
    }
  }

  /**
   * The {@link #LANES} validity bits of the lane group at row {@code row}, lane 0 at bit 0, of the
   * bitmap at the offset {@code bitmap}, reading only the bytes those rows span: Arrow promises no
   * padding past {@code (length + 7) / 8} bytes. {@link IntRangeOps} and {@link SelectionVectorOps}
   * keep the same read over a segment that starts at its bitmap.
   */
  private static long groupBits(MemorySegment validity, long bitmap, long row) {
    long byteOffset = bitmap + row / 8;
    int shift = (int) (row % 8);
    int spanned = (shift + LANES + 7) / 8;
    long bits = 0L;
    for (int b = 0; b < spanned; b++) {
      bits |= (validity.get(ValueLayout.JAVA_BYTE, byteOffset + b) & 0xFFL) << (b * 8);
    }
    return (bits >>> shift) & GROUP_MASK;
  }
}
