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
import java.util.Random;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link IntRangeOps#leastAndGreatest} against a scalar loop, over int columns laid out as Arrow
 * lays them, with null rows whose storage is at the ends of an int. Under
 * {@code -Dvarka.sanitizeMemory=true} every mapping is checked against the buffers' real sizes.
 */
@VarkaSuite
public final class VarkaIntRangePassSuite {

  private static final int[] LENGTHS =
      IntStream.concat(IntStream.rangeClosed(0, 67), IntStream.of(4096)).toArray();

  @Test
  @DisplayName("the pass equals a scalar loop over random columns at every length, with no nulls")
  void noNulls() {
    for (int length : LENGTHS) {
      var random = new Random(length);
      check(random.ints(length).toArray(), i -> false, "length " + length);
      // A narrow spread, so that the least and the greatest are no accident of the sign.
      check(random.ints(length, -5, 6).toArray(), i -> false, "narrow, length " + length);
    }
  }

  @Test
  @DisplayName("null rows, whatever their storage holds, are left out")
  void nullRows() {
    for (int length : LENGTHS) {
      var random = new Random(length);
      int[] values = random.ints(length, -1000, 1000).toArray();
      int live = length == 0 ? 0 : random.nextInt(length);
      check(values, i -> i % 3 == 1, "one in three, length " + length);
      check(values, i -> i / 11 % 2 == 1, "runs, length " + length);
      check(values, i -> i != live, "all but one, length " + length);
    }
  }

  @Test
  @DisplayName("a column with no live row, or no row, answers false and the empty range")
  void noLiveRow() {
    for (int length : new int[] {0, 1, 5, 64, 71}) {
      long[] out = {7L, 7L};
      assertFalse(IntRangeOps.leastAndGreatest(0L, 0L, length, length, out), "length " + length);
      assertArrayEquals(new long[] {Long.MAX_VALUE, Long.MIN_VALUE}, out, "length " + length);
    }
    // A null count that claims a live row where the bitmap has none.
    for (int length : new int[] {9, 71}) {
      long[] out = {7L, 7L};
      assertFalse(column(new int[length], i -> true, 1, out), "length " + length);
      assertArrayEquals(new long[] {Long.MAX_VALUE, Long.MIN_VALUE}, out, "length " + length);
    }
  }

  @Test
  @DisplayName("the ends of an int as live values come back widened, not wrapped")
  void endsOfAnInt() {
    for (int length : new int[] {1, 4, 17, 64, 71}) {
      for (int end : new int[] {Integer.MIN_VALUE, Integer.MAX_VALUE}) {
        int[] values = new int[length];
        java.util.Arrays.fill(values, end);
        check(values, i -> false, end + ", length " + length);
        check(values, i -> i % 2 == 1, end + " with nulls, length " + length);
      }
    }
  }

  @Test
  @DisplayName("one null row at each position of a column leaves out exactly that row")
  void oneNullRowAtEachPosition() {
    int length = 71;
    for (int at = 0; at < length; at++) {
      int[] values = IntStream.range(0, length).map(i -> 100 + (i * 37) % 71).toArray();
      values[at] = -1_000_000;
      int skipped = at;
      check(values, i -> i == skipped, "null at " + at);
    }
  }

  private static void check(int[] values, IntPredicate isNull, String what) {
    long[] expected = {Long.MAX_VALUE, Long.MIN_VALUE};
    boolean any = false;
    int nulls = 0;
    for (int i = 0; i < values.length; i++) {
      if (isNull.test(i)) {
        nulls++;
      } else {
        expected[0] = Math.min(expected[0], values[i]);
        expected[1] = Math.max(expected[1], values[i]);
        any = true;
      }
    }
    long[] out = {7L, 7L};
    assertEquals(any, column(values, isNull, nulls, out), what);
    assertArrayEquals(expected, out, what);
  }

  /**
   * Lays the values out as an Arrow column, a null row's storage at an end of an int, and runs the
   * pass over it with the null count claimed, in a sanitizer window. The bitmap's bits past the
   * last row are set: they are stale and stand for no rows.
   */
  private static boolean column(int[] values, IntPredicate isNull, int nulls, long[] out) {
    int n = values.length;
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment data = arena.allocate(Math.max(n * 4L, 1L), 4);
      MemorySegment validity = arena.allocate(Math.max((n + 7) / 8L, 1L), 8);
      for (int i = 0; i < 8 * ((n + 7) / 8); i++) {
        if (i >= n || !isNull.test(i)) {
          long at = i / 8;
          validity.set(ValueLayout.JAVA_BYTE, at,
              (byte) (validity.get(ValueLayout.JAVA_BYTE, at) | (1 << (i % 8))));
        }
      }
      for (int i = 0; i < n; i++) {
        int stored = isNull.test(i) ? (i % 2 == 0 ? Integer.MIN_VALUE : Integer.MAX_VALUE)
            : values[i];
        data.set(ValueLayout.JAVA_INT, i * 4L, stored);
      }
      VarkaMemorySanitizer.begin();
      try {
        VarkaMemorySanitizer.register("input data", 0, data.address(), n * 4L);
        VarkaMemorySanitizer.register("input validity", 0, validity.address(), (n + 7) / 8L);
        boolean result = IntRangeOps.leastAndGreatest(data.address(),
            nulls == 0 || nulls == n ? 0L : validity.address(), nulls, n, out);
        assertTrue(!result || out[0] <= out[1]);
        return result;
      } finally {
        VarkaMemorySanitizer.end();
      }
    }
  }
}
