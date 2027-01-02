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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import jdk.incubator.vector.LongVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link LongRangeOps#leastAndGreatest} and each of its forms against a scalar loop, over
 * columns laid out as Arrow lays them: every length up to three vectors of the widest host, the
 * 64-row words of the bitmap all live, all null and mixed, the two ends of a long live and as the
 * storage of null rows, and a column with no live row. It runs at the host's width, and
 * {@link VarkaLongRangeNarrowOpsSuite} again at 128 bits. Under
 * {@code -Dvarka.sanitizeMemory=true} every mapping is checked against the buffers' real sizes.
 */
@VarkaSuite
public class VarkaLongRangeOpsSuite {

  /** An entry of the pass: the public method, or both forms named. */
  private record Entry(String name, LongRangeOps.Dense dense, LongRangeOps.Nulls nulls) { }

  private static final Entry PUBLIC = new Entry("public", null, null);

  /** The public method, then every form of each kind of column. */
  private static final List<Entry> ENTRIES = entries();

  /** Three vectors of eight lanes are 24 rows; past them, the edges of the bitmap's words. */
  private static final int[] LENGTHS = IntStream.concat(IntStream.rangeClosed(0, 25),
      IntStream.of(31, 32, 33, 63, 64, 65, 127, 128, 129, 191, 192, 193, 257, 1000, 4096, 4097))
      .toArray();

  private static final String[] PATTERNS = {"no nulls", "every other row", "one row in ten",
      "only the first", "only the last", "all but the first", "all but the last",
      "a random half", "whole words", "every row"};

  @Test
  @DisplayName("random columns agree with a scalar loop at every length and null pattern")
  void randomColumns() {
    for (int length : LENGTHS) {
      var random = new Random(683L * 1_000_003L + length);
      for (String pattern : PATTERNS) {
        long[] values = new long[length];
        boolean[] isNull = new boolean[length];
        for (int i = 0; i < length; i++) {
          values[i] = random.nextLong();
          isNull[i] = isNull(pattern, i, length, random);
        }
        check(values, isNull, "length " + length + ", nulls " + pattern);
      }
    }
  }

  @Test
  @DisplayName("an end of a long is a value where it is live and is not read under a null row")
  void endsOfALong() {
    int[] lengths = {1, 2, 3, 4, 5, 8, 9, 16, 17, 33, 64, 65, 193, 300};
    long[] ends = {Long.MIN_VALUE, Long.MAX_VALUE};
    for (int length : lengths) {
      for (int at : new int[] {0, length / 2, length - 1}) {
        for (long end : ends) {
          long other = end == Long.MIN_VALUE ? Long.MAX_VALUE : Long.MIN_VALUE;
          String what = "length " + length + ", " + end + " at row " + at;
          long[] values = ramp(length);
          boolean[] isNull = new boolean[length];
          values[at] = end;
          check(values, isNull, what + " live");
          isNull[at] = true;
          check(values, isNull, what + " null");
          if (length > 1) {
            values[at == 0 ? 1 : at - 1] = other;
            check(values, isNull, what + " null, the other end live beside it");
          }
          // Every live value is one end, and every other row is null and holds the other.
          for (int i = 0; i < length; i++) {
            isNull[i] = i % 2 == 1;
            values[i] = isNull[i] ? other : end;
          }
          check(values, isNull, "length " + length + ", every live value " + end);
          for (Entry entry : ENTRIES) {
            long[] out = {7L, 7L};
            assertTrue(range(values, isNull, entry, out), entry.name());
            assertArrayEquals(new long[] {end, end}, out,
                "length " + length + ", every live value " + end + ", " + entry.name());
          }
        }
      }
    }
  }

  @Test
  @DisplayName("no row, and every row null, give false and the empty range, and read no address")
  void noRowAndEveryRowNull() {
    for (Entry entry : ENTRIES) {
      for (int length : new int[] {0, 5}) {
        long[] out = {7L, 7L};
        assertFalse(call(entry, 0L, 0L, length, length, out), entry.name());
        assertArrayEquals(new long[] {Long.MAX_VALUE, Long.MIN_VALUE}, out,
            "length " + length + ", " + entry.name());
      }
    }
  }

  @Test
  @DisplayName("a bitmap with no live row gives false, whatever the null count says")
  void noLiveRowInTheBitmap() {
    for (int length : new int[] {2, 9, 17, 65, 129}) {
      long[] values = ramp(length);
      boolean[] isNull = new boolean[length];
      for (int i = 0; i < length; i++) {
        isNull[i] = true;
      }
      for (Entry entry : ENTRIES) {
        long[] out = {7L, 7L};
        assertFalse(rangeClaimed(values, isNull, 1, entry, out),
            "length " + length + ", " + entry.name());
        assertArrayEquals(new long[] {Long.MAX_VALUE, Long.MIN_VALUE}, out,
            "length " + length + ", " + entry.name());
      }
    }
  }

  @Test
  @DisplayName("a lane group skips nulls with a mask on x86 above two long lanes, and nowhere else")
  void whichLoopSkipsNulls() {
    assertTrue(LongRangeOps.noMask(true, 1));
    assertTrue(LongRangeOps.noMask(true, 2));
    assertTrue(LongRangeOps.noMask(false, 2));
    assertTrue(LongRangeOps.noMask(false, 4));
    assertFalse(LongRangeOps.noMask(true, 4));
    assertFalse(LongRangeOps.noMask(true, 8));
    assertEquals(
        LongRangeOps.noMask(VarkaHostIsa.isX86(System.getProperty("os.arch", "")),
            LongVector.SPECIES_PREFERRED.length()),
        LongRangeOps.NO_MASK);
  }

  @Test
  @DisplayName("an end of a long is found in every 64-row word, beside words of the other kinds")
  void endsInEveryWord() {
    // Seven whole words and a tail. Words of every kind come before and after one another, and the
    // rows that are null hold the end that no live row has.
    int length = 7 * 64 + 13;
    var random = new Random(811);
    for (long end : new long[] {Long.MIN_VALUE, Long.MAX_VALUE}) {
      for (int word = 0; word <= 7; word++) {
        for (int shift = 0; shift < 4; shift++) {
          long[] values = ramp(length);
          boolean[] isNull = new boolean[length];
          for (int i = 0; i < length; i++) {
            isNull[i] = isNull("whole words", i + 64 * shift, length, random);
            if (isNull[i]) {
              values[i] = -1L - end;
            }
          }
          for (int row : new int[] {word * 64, word * 64 + 12, Math.min(word * 64 + 63,
              length - 1)}) {
            boolean wasNull = isNull[row];
            long was = values[row];
            values[row] = end;
            isNull[row] = false;
            check(values, isNull, end + " at row " + row + ", shift " + shift);
            values[row] = was;
            isNull[row] = wasNull;
          }
        }
      }
    }
  }

  @Test
  @DisplayName("the default forms are chosen by the architecture and the count of long lanes")
  void whichFormIsTheDefault() {
    assertEquals(LongRangeOps.Dense.ONE_PAIR, LongRangeOps.defaultDense("amd64", 1));
    assertEquals(LongRangeOps.Dense.TWO_PAIRS, LongRangeOps.defaultDense("amd64", 2));
    assertEquals(LongRangeOps.Dense.TWO_PAIRS, LongRangeOps.defaultDense("amd64", 4));
    assertEquals(LongRangeOps.Dense.ONE_PAIR, LongRangeOps.defaultDense("amd64", 8));
    assertEquals(LongRangeOps.Nulls.NO_MASK, LongRangeOps.defaultNulls("amd64", 1));
    // An Arm host is measured at two long lanes alone, and no other architecture at any.
    assertEquals(LongRangeOps.Dense.TWO_PAIRS, LongRangeOps.defaultDense("aarch64", 2));
    assertEquals(LongRangeOps.Nulls.WORDS, LongRangeOps.defaultNulls("aarch64", 2));
    for (int lanes : new int[] {1, 4, 8}) {
      assertEquals(LongRangeOps.Dense.ONE_PAIR, LongRangeOps.defaultDense("aarch64", lanes));
      assertEquals(LongRangeOps.Nulls.NO_MASK, LongRangeOps.defaultNulls("aarch64", lanes));
    }
    for (int lanes : new int[] {2, 4, 8}) {
      assertEquals(LongRangeOps.Nulls.WORDS, LongRangeOps.defaultNulls("amd64", lanes));
      assertEquals(LongRangeOps.Dense.ONE_PAIR, LongRangeOps.defaultDense("riscv64", lanes));
      assertEquals(LongRangeOps.Nulls.NO_MASK, LongRangeOps.defaultNulls("riscv64", lanes));
    }
    String arch = System.getProperty("os.arch", "");
    int lanes = LongVector.SPECIES_PREFERRED.length();
    assertEquals(LongRangeOps.defaultDense(arch, lanes), LongRangeOps.DEFAULT_DENSE);
    assertEquals(LongRangeOps.defaultNulls(arch, lanes), LongRangeOps.DEFAULT_NULLS);
  }

  private static List<Entry> entries() {
    var entries = new ArrayList<Entry>();
    entries.add(PUBLIC);
    for (LongRangeOps.Dense dense : LongRangeOps.Dense.values()) {
      entries.add(new Entry("dense " + dense, dense, LongRangeOps.DEFAULT_NULLS));
    }
    for (LongRangeOps.Nulls nulls : LongRangeOps.Nulls.values()) {
      entries.add(new Entry("nulls " + nulls, LongRangeOps.DEFAULT_DENSE, nulls));
    }
    return List.copyOf(entries);
  }

  private static boolean isNull(String pattern, int i, int length, Random random) {
    return switch (pattern) {
      case "no nulls" -> false;
      case "every other row" -> i % 2 == 1;
      case "one row in ten" -> random.nextInt(10) == 0;
      case "only the first" -> i == 0;
      case "only the last" -> i == length - 1;
      case "all but the first" -> i != 0;
      case "all but the last" -> i != length - 1;
      case "a random half" -> random.nextBoolean();
      // By 64-row word: two of all live rows, one of all null, one mixed, then again.
      case "whole words" -> switch (i / 64 % 4) {
        case 0, 1 -> false;
        case 2 -> true;
        default -> random.nextInt(3) == 0;
      };
      case "every row" -> true;
      default -> throw new IllegalArgumentException(pattern);
    };
  }

  private static long[] ramp(int length) {
    long[] values = new long[length];
    for (int i = 0; i < length; i++) {
      values[i] = (i * 37L) % 2001 - 1000;
    }
    return values;
  }

  /** Every entry's return value and range equal the scalar loop's. */
  private static void check(long[] values, boolean[] isNull, String what) {
    long[] expected = new long[2];
    boolean any = scalar(values, isNull, expected);
    for (Entry entry : ENTRIES) {
      long[] out = {7L, 7L};
      String message = what + ", " + entry.name();
      assertEquals(any, range(values, isNull, entry, out), message);
      assertArrayEquals(expected, out, message);
    }
  }

  /** The definition: the least and greatest of the rows that are not null. */
  private static boolean scalar(long[] values, boolean[] isNull, long[] out) {
    out[0] = Long.MAX_VALUE;
    out[1] = Long.MIN_VALUE;
    boolean any = false;
    for (int i = 0; i < values.length; i++) {
      if (!isNull[i]) {
        out[0] = Math.min(out[0], values[i]);
        out[1] = Math.max(out[1], values[i]);
        any = true;
      }
    }
    return any;
  }

  /** The pass over the column, with the null count counted and the address as the contract. */
  private static boolean range(long[] values, boolean[] isNull, Entry entry, long[] out) {
    int nulls = 0;
    for (boolean n : isNull) {
      nulls += n ? 1 : 0;
    }
    return column(values, isNull, nulls, true, entry, out);
  }

  /** The pass over the column with a claimed null count and always the real bitmap. */
  private static boolean rangeClaimed(long[] values, boolean[] isNull, int claimedNulls,
      Entry entry, long[] out) {
    return column(values, isNull, claimedNulls, false, entry, out);
  }

  /**
   * Lays the values out as an Arrow column and runs {@code entry} over it, in a sanitizer window.
   * Every bit of the bitmap's last byte past the last row is set: such bits are stale and are no
   * rows.
   */
  private static boolean column(long[] values, boolean[] isNull, int nullCount,
      boolean noAddressWhereAllowed, Entry entry, long[] out) {
    int n = values.length;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment data = arena.allocate(Math.max(n * 8L, 1L), 8);
      MemorySegment validity = arena.allocate(Math.max((n + 7) / 8L, 1L), 8);
      for (int i = 0; i < n; i++) {
        data.set(ValueLayout.JAVA_LONG, i * 8L, values[i]);
        if (!isNull[i]) {
          setBit(validity, i);
        }
      }
      for (int i = n; i < 8 * ((n + 7) / 8); i++) {
        setBit(validity, i);
      }
      boolean noAddress = noAddressWhereAllowed && (nullCount == 0 || nullCount == n);
      long validityAddress = noAddress ? 0L : validity.address();
      VarkaMemorySanitizer.begin();
      try {
        VarkaMemorySanitizer.register("input data", 0, data.address(), n * 8L);
        VarkaMemorySanitizer.register("input validity", 0, validity.address(), (n + 7) / 8L);
        long checked = VarkaMemorySanitizer.checked();
        boolean any = call(entry, data.address(), validityAddress, nullCount, n, out);
        if (VarkaMemorySanitizer.ENABLED && n > 0 && nullCount < n) {
          assertTrue(VarkaMemorySanitizer.checked() > checked,
              "the sanitizer checked no mapping");
        }
        return any;
      } finally {
        VarkaMemorySanitizer.end();
      }
    }
  }

  private static void setBit(MemorySegment bitmap, int row) {
    long at = row / 8;
    int old = bitmap.get(ValueLayout.JAVA_BYTE, at);
    bitmap.set(ValueLayout.JAVA_BYTE, at, (byte) (old | (1 << (row % 8))));
  }

  private static boolean call(Entry entry, long data, long validity, int nullCount, int length,
      long[] out) {
    return entry == PUBLIC
        ? LongRangeOps.leastAndGreatest(data, validity, nullCount, length, out)
        : LongRangeOps.leastAndGreatest(
            data, validity, nullCount, length, out, entry.dense(), entry.nulls());
  }
}
