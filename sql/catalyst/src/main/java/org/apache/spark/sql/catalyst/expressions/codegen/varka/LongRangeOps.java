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
 * <p>There are two loops that skip nulls, and {@link #noMask} says which one runs. Where C2 is
 * known to lower a long mask from a word and a blend, x86 above two long lanes, the loop blends
 * the identity in under a mask. Everywhere else, x86 at two lanes or fewer and every other
 * architecture, the loop makes the same blend as bit arithmetic on the validity bits and makes
 * no mask.
 *
 * <p>The vector accumulators are folded one lane at a time with {@code lane(j)}, not with
 * {@code reduceLanes}: a long {@code MIN} or {@code MAX} reduction has no vector instruction
 * below AVX-512 and would run as the Vector API's Java fallback.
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

  /** Which null-skipping loop this JVM runs: {@link #noMask} of its host and lane count. */
  public static final boolean NO_MASK =
      noMask(VarkaHostIsa.isX86(System.getProperty("os.arch", "")), LANES);

  private LongRangeOps() {}

  /**
   * Whether nulls are skipped with no mask: everywhere but x86 above two long lanes.
   *
   * @param x86 whether the host is x86
   * @param lanes the preferred species' count of long lanes
   */
  static boolean noMask(boolean x86, int lanes) {
    return !(x86 && lanes > 2);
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
    return leastAndGreatest(srcData, srcValidity, srcNullCount, length, out, NO_MASK);
  }

  /**
   * {@link #leastAndGreatest(long, long, int, int, long[])} with its null-skipping loop named,
   * so that a test or a benchmark runs either loop in any JVM. Public for the benchmark, whose
   * jar {@code spark-submit} loads with another class loader.
   */
  public static boolean leastAndGreatest(long srcData, long srcValidity, int srcNullCount,
      int length, long[] out, boolean noMask) {
    out[0] = Long.MAX_VALUE;
    out[1] = Long.MIN_VALUE;
    if (length == 0 || srcNullCount == length) {
      return false;
    }
    MemorySegment src = VarkaSegments.map(srcData, length * 8L);
    if (srcNullCount > 0) {
      MemorySegment validity = VarkaSegments.map(srcValidity, (length + 7) / 8L);
      if (noMask) {
        nullsNoMask(src, validity, length, out);
      } else {
        nullsMasked(src, validity, length, out);
      }
    } else {
      dense(src, length, out);
    }
    return out[0] <= out[1];
  }

  /** The loop over a column with no null row. */
  private static void dense(MemorySegment src, int length, long[] out) {
    LongVector least = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector greatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    long loopBound = SPECIES.loopBound(length);
    long i = 0;
    for (; i < loopBound; i += LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, i * 8L, ORDER);
      least = least.min(v);
      greatest = greatest.max(v);
    }
    fold(least, greatest, out);
    for (; i < length; i++) {
      take(src.get(WORD, i * 8L), out);
    }
  }

  /** The loop that skips null rows under a mask. */
  private static void nullsMasked(MemorySegment src, MemorySegment validity, int length,
      long[] out) {
    LongVector noLeast = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector noGreatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    LongVector least = noLeast;
    LongVector greatest = noGreatest;
    long loopBound = SPECIES.loopBound(length);
    long i = 0;
    for (; i < loopBound; i += LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, i * 8L, ORDER);
      VectorMask<Long> live = VectorMask.fromLong(SPECIES, groupBits(validity, i));
      // Both blends are on the loaded vector, off the chain that carries the accumulators.
      least = least.min(noLeast.blend(v, live));
      greatest = greatest.max(noGreatest.blend(v, live));
    }
    fold(least, greatest, out);
    nullsTail(src, validity, i, length, out);
  }

  /** The loop that skips null rows with bit arithmetic, making no mask. */
  private static void nullsNoMask(MemorySegment src, MemorySegment validity, int length,
      long[] out) {
    LongVector noLeast = LongVector.broadcast(SPECIES, Long.MAX_VALUE);
    LongVector least = noLeast;
    LongVector greatest = LongVector.broadcast(SPECIES, Long.MIN_VALUE);
    LongVector laneIndex = LongVector.fromArray(SPECIES, LANE_INDEX, 0);
    long loopBound = SPECIES.loopBound(length);
    long i = 0;
    for (; i < loopBound; i += LANES) {
      LongVector v = LongVector.fromMemorySegment(SPECIES, src, i * 8L, ORDER);
      // 0 in a live lane, -1 in a null one: the lane's validity bit, less one.
      LongVector dead = LongVector.broadcast(SPECIES, groupBits(validity, i))
          .lanewise(VectorOperators.LSHR, laneIndex).and(1L).add(-1L);
      // x ^ ((x ^ y) & m) is y where m is all ones: Long.MAX_VALUE in a null lane.
      LongVector forLeast =
          v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.XOR, noLeast).and(dead));
      least = least.min(forLeast);
      // Long.MAX_VALUE ^ -1 is Long.MIN_VALUE: the null lanes become the identity of max.
      greatest = greatest.max(forLeast.lanewise(VectorOperators.XOR, dead));
    }
    fold(least, greatest, out);
    nullsTail(src, validity, i, length, out);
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
    out[0] = Math.min(out[0], value);
    out[1] = Math.max(out[1], value);
  }

  /** The rows from {@code from} to {@code length}, one at a time, the null ones skipped. */
  private static void nullsTail(MemorySegment src, MemorySegment validity, long from, int length,
      long[] out) {
    for (long i = from; i < length; i++) {
      int bits = validity.get(ValueLayout.JAVA_BYTE, i >>> 3);
      if (((bits >>> (int) (i & 7)) & 1) != 0) {
        take(src.get(WORD, i * 8L), out);
      }
    }
  }

  /**
   * The {@link #LANES} validity bits of the lane group at row {@code row}, lane 0 at bit 0,
   * reading only the bytes those rows span: Arrow promises no padding past
   * {@code (length + 7) / 8} bytes. The same read as {@link IntRangeOps} and
   * {@link SelectionVectorOps} keep privately.
   */
  private static long groupBits(MemorySegment validity, long row) {
    long byteOffset = row / 8;
    int shift = (int) (row % 8);
    int spanned = (shift + LANES + 7) / 8;
    long bits = 0L;
    for (int b = 0; b < spanned; b++) {
      bits |= (validity.get(ValueLayout.JAVA_BYTE, byteOffset + b) & 0xFFL) << (b * 8);
    }
    return (bits >>> shift) & GROUP_MASK;
  }
}
