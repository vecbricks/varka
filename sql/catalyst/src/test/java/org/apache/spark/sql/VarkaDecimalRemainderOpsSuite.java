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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDecimalRemainderOps;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMemorySanitizer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSuite;

/**
 * {@link VarkaDecimalRemainderOps}, split F behind its own transpose (VARKA-604), against
 * {@code BigInteger} over the remainder spike's edge rows ({@link
 * VarkaDecimalRemainderSpikeBenchmark#row}): one-word and two-word values, low words with the
 * sign bit set, divisors of 1, {@code 10^k} and {@code 2^k}, the dividend, zero, every sign pair.
 * The lengths cover one block, many, and a short last block, which the driver pads; a wrong word
 * of a slot, a pad that sets a zero-divisor bit or a copy past the batch fails here.
 */
@VarkaSuite
public final class VarkaDecimalRemainderOpsSuite {

  private static final ValueLayout.OfLong WORD =
      ValueLayout.JAVA_LONG.withOrder(ByteOrder.LITTLE_ENDIAN);

  /** The bytes past a batch's last slot, which the driver must leave as they are. */
  private static final int GUARD = 64;

  private static final byte UNWRITTEN = VarkaDecimalRemainderSpikeBenchmark.UNWRITTEN;

  /** One row, one block, many blocks, and lengths whose last block is short. */
  private static final int[] LENGTHS = {1, 3, 63, 64, 65, 4096, 4096 + 37};

  /** Lengths whose validity ends inside a 64-bit word, and some where it ends with one. */
  private static final int[] COLUMN_LENGTHS = {1, 7, 8, 9, 57, 63, 64, 65, 72, 4096 + 37};

  @Test
  @DisplayName("x % y and pmod agree with BigInteger at every length, short last block included")
  void agreesWithBigInteger() {
    for (boolean pmod : new boolean[] {false, true}) {
      for (int n : LENGTHS) {
        check(n, pmod, false);
      }
    }
  }

  @Test
  @DisplayName("a short block after a full one is padded again, its zero divisors masked")
  void reusedBlockIsPaddedAgain() {
    // The block is the thread's and reused: a full block of zero divisors, then a short one,
    // whose padding rows must read as 0 % 1 and set no bit, whatever the last call left.
    for (boolean pmod : new boolean[] {false, true}) {
      check(4096, pmod, false);
      check(5, pmod, false);
      check(128, pmod, false);
      check(70, pmod, false);
    }
  }

  @Test
  @DisplayName("the output may be the dividend's own slots")
  void outputMayBeTheDividend() {
    check(4096 + 37, false, true);
    check(4096 + 37, true, true);
  }

  @Test
  @DisplayName("too few zero-divisor words are refused, and no rows is nothing to do")
  void refusesTooFewWords() {
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment s = arena.allocate(65 * 16L, 64);
      long a = s.address();
      assertThrows(IllegalArgumentException.class,
          () -> VarkaDecimalRemainderOps.remainder(a, a, a, new long[1], 65, false));
      VarkaDecimalRemainderOps.remainder(a, a, a, new long[0], 0, false);
    }
  }

  @Test
  @DisplayName("the 64-row loop is too large for C2 to inline into the driver")
  void loopStaysOutOfLine() throws IOException {
    // The loop runs 64 rows a call only while it is a compile of its own (the class doc, "Why
    // 64 rows a call"); C2 inlines no method past FreqInlineSize, 325 bytes on x86, at a hot
    // call site, and no larger default exists on any platform C2 runs on.
    String resource = VarkaDecimalRemainderOps.class.getName().replace('.', '/') + ".class";
    byte[] bytes;
    try (InputStream in = VarkaDecimalRemainderOps.class.getClassLoader()
        .getResourceAsStream(resource)) {
      bytes = in.readAllBytes();
    }
    ClassModel model = ClassFile.of().parse(bytes);
    int length = model.methods().stream()
        .filter(m -> m.methodName().equalsString("loop64"))
        .map(m -> m.findAttribute(Attributes.code()).orElseThrow().codeLength())
        .findFirst().orElseThrow();
    assertTrue(length > 4 * 325, "loop64 is " + length + " bytes of bytecode");
  }

  @Test
  @DisplayName("a kernel's output column agrees with BigInteger under nulls, and writes its whole "
      + "validity")
  void columnAgreesWithBigInteger() {
    for (int n : COLUMN_LENGTHS) {
      checkColumn(n);
    }
  }

  @Test
  @DisplayName("a kernel's output column maps no byte past the last row's validity")
  void columnMapsItsValidityAlone() {
    // The extra bits would be masked, so only the sanitizer's check of each mapping sees them.
    assumeTrue(VarkaMemorySanitizer.ENABLED, "run with -Dvarka.sanitizeMemory=true");
    for (int n : COLUMN_LENGTHS) {
      long checked = VarkaMemorySanitizer.checked();
      checkColumn(n);
      assertTrue(VarkaMemorySanitizer.checked() > checked, "the sanitizer checked no mapping");
    }
  }

  /**
   * Runs {@link VarkaDecimalRemainderOps#column} over {@code n} rows in a sanitizer window whose
   * buffers have their least sizes, {@code (n + 7) / 8} bytes for a validity: under
   * {@code -Dvarka.sanitizeMemory=true} a wider mapping fails. Every seventh dividend from row 3
   * and every fifth divisor from row 4 is null, and the bits past the last row are set.
   */
  private static void checkColumn(int n) {
    var r = new Random(6040 + n);
    int bitmap = (n + 7) / 8;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment x = arena.allocate(n * 16L, 64);
      MemorySegment y = arena.allocate(n * 16L, 64);
      MemorySegment out = arena.allocate(n * 16L, 64);
      MemorySegment xValid = arena.allocate(bitmap, 8);
      MemorySegment yValid = arena.allocate(bitmap, 8);
      MemorySegment outValid = arena.allocate(bitmap, 8);
      xValid.fill((byte) -1);
      yValid.fill((byte) -1);
      int xNulls = 0;
      int yNulls = 0;
      var expected = new BigInteger[n];
      for (int i = 0; i < n; i++) {
        BigInteger[] pair = VarkaDecimalRemainderSpikeBenchmark.row(i, r);
        setSlot(x, i, pair[0]);
        setSlot(y, i, pair[1]);
        boolean xNull = i % 7 == 3;
        boolean yNull = i % 5 == 4;
        if (xNull) {
          clearBit(xValid, i);
          xNulls++;
        }
        if (yNull) {
          clearBit(yValid, i);
          yNulls++;
        }
        expected[i] = xNull || yNull || pair[1].signum() == 0 ? null
            : answer(pair[0], pair[1], false);
      }
      // A count that is neither 0 nor n has the bitmap read, whatever it holds.
      int[] nullCounts = n == 1 ? new int[] {0, 0}
          : new int[] {Math.max(xNulls, 1), Math.max(yNulls, 1)};
      // Stale contents, as in a reused buffer: a byte the kernel leaves unwritten shows.
      out.fill(UNWRITTEN);
      outValid.fill((byte) -1);
      VarkaMemorySanitizer.begin();
      try {
        VarkaMemorySanitizer.register("input data", 0, x.address(), n * 16L);
        VarkaMemorySanitizer.register("input data", 1, y.address(), n * 16L);
        VarkaMemorySanitizer.register("input validity", 0, xValid.address(), bitmap);
        VarkaMemorySanitizer.register("input validity", 1, yValid.address(), bitmap);
        VarkaMemorySanitizer.register("output data", 0, out.address(), n * 16L);
        VarkaMemorySanitizer.register("output validity", 0, outValid.address(), bitmap);
        assertEquals(0, VarkaDecimalRemainderOps.column(
            new long[] {x.address(), y.address()},
            new long[] {xValid.address(), yValid.address()}, nullCounts, 0, 1,
            new long[] {out.address()}, new long[] {outValid.address()}, 0, n, false, true,
            false), n + " rows: the status");
      } finally {
        VarkaMemorySanitizer.end();
      }
      for (int i = 0; i < bitmap * 8; i++) {
        boolean valid = (outValid.get(ValueLayout.JAVA_BYTE, i / 8) >> (i % 8) & 1) != 0;
        assertEquals(i < n && expected[i] != null, valid, n + " rows: the validity of row " + i);
        if (valid) {
          assertEquals(expected[i], VarkaDecimalRemainderSpikeBenchmark.slot(out, i),
              n + " rows: row " + i);
        }
      }
    }
  }

  private static void clearBit(MemorySegment bitmap, int row) {
    long at = row / 8;
    int old = bitmap.get(ValueLayout.JAVA_BYTE, at);
    bitmap.set(ValueLayout.JAVA_BYTE, at, (byte) (old & ~(1 << (row % 8))));
  }

  /**
   * Runs {@code n} rows of the spike's edge rows through the driver and checks every slot, every
   * zero-divisor word and the bytes past the batch.
   */
  private static void check(int n, boolean pmod, boolean inPlace) {
    var r = new Random(604 + n);
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment x = arena.allocate(n * 16L + GUARD, 64);
      MemorySegment y = arena.allocate(n * 16L + GUARD, 64);
      MemorySegment out = inPlace ? x : arena.allocate(n * 16L + GUARD, 64);
      if (!inPlace) {
        out.fill(UNWRITTEN);
      } else {
        x.asSlice(n * 16L).fill(UNWRITTEN);
      }
      var expected = new BigInteger[n];
      long[] expectedWords = new long[(n + 63) / 64];
      for (int i = 0; i < n; i++) {
        BigInteger[] pair = VarkaDecimalRemainderSpikeBenchmark.row(i, r);
        setSlot(x, i, pair[0]);
        setSlot(y, i, pair[1]);
        expected[i] = answer(pair[0], pair[1], pmod);
        if (pair[1].signum() == 0) {
          expectedWords[i >>> 6] |= 1L << (i & 63);
        }
      }
      long[] words = new long[expectedWords.length];
      Arrays.fill(words, -1L);
      VarkaDecimalRemainderOps.remainder(x.address(), y.address(), out.address(), words, n,
          pmod);
      String what = (pmod ? "pmod" : "x % y") + " at " + n + " rows";
      for (int i = 0; i < n; i++) {
        assertEquals(expected[i], VarkaDecimalRemainderSpikeBenchmark.slot(out, i),
            what + ", row " + i);
      }
      assertArrayEquals(expectedWords, words, what + ": the zero divisors' words");
      for (long b = n * 16L; b < n * 16L + GUARD; b++) {
        assertEquals(UNWRITTEN, out.get(ValueLayout.JAVA_BYTE, b), what + ": byte " + b
            + " past the batch was written");
      }
    }
  }

  /** Spark's answer: {@code x % y} keeps the dividend's sign, pmod is {@code (r + y) % y}. */
  private static BigInteger answer(BigInteger x, BigInteger y, boolean pmod) {
    if (y.signum() == 0) {
      return BigInteger.ZERO;
    }
    BigInteger rem = x.remainder(y);
    return pmod && rem.signum() < 0 ? rem.add(y).remainder(y) : rem;
  }

  private static void setSlot(MemorySegment s, int row, BigInteger v) {
    s.set(WORD, row * 16L, v.longValue());
    s.set(WORD, row * 16L + 8, v.shiftRight(64).longValue());
  }
}
