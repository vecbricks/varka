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
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import java.util.function.IntPredicate;
import java.util.stream.LongStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.NarrowConversionForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.WideConversionForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The AVX2 forms of {@code BIGINT} to {@code DOUBLE} and {@code FLOAT} ({@link
 * VarkaConversionLowering}) emitted at {@code useAVX=2} and held bit for bit to Java's casts
 * through the reference: plain vector arithmetic, so any x86 host runs them. Every arm of
 * {@code wideConversionForm}, {@code roundToOddByShifts} and {@code narrowConversionForm}, the
 * bounded one's decline, the windowed one's groups across its window, and 3.4's named failing
 * case.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterWideConversionSuite {

  private static final ColumnRef L = new ColumnRef(0, LaneType.LONG);
  private static final VarkaEmitOptions AVX2 = VarkaMatrixRuns.BASE.withUseAVX(2)
      .withWideConversionForm(WideConversionForm.XOR_SPLIT).withRoundToOddByShifts(false)
      .withNarrowConversionForm(NarrowConversionForm.ROUND_TO_ODD);
  /** The two other L2F forms (VARKA-600). */
  private static final VarkaEmitOptions WINDOWED =
      AVX2.withNarrowConversionForm(NarrowConversionForm.WINDOWED);
  private static final VarkaEmitOptions SCALAR =
      AVX2.withNarrowConversionForm(NarrowConversionForm.SCALAR);
  /** Part 343b1's forms of both conversions, the arms VARKA-583 keeps. */
  private static final VarkaEmitOptions SHIFTS =
      AVX2.withWideConversionForm(WideConversionForm.SPLIT).withRoundToOddByShifts(true);
  private static final int[] WIDE_LANES = {2, 4, 8};
  private static final int[] LENGTHS = {1, 2, 7, 8, 9, 17, 129};
  private static final List<IntPredicate> PATTERNS = List.of(
      i -> false, i -> i % 5 == 0, i -> i % 2 == 1, i -> true);

  /**
   * The cells and their negations: the arms' boundary {@code 2^52}; the float ties and one sticky
   * bit above, which a form without the sticky bit rounds down; the double ties;
   * {@code 2^53 + 2^29 + 1}, which two roundings miss; the extremes; and 3.4's named case.
   */
  private static final long[] CELLS = withNegations(0, 1, 3, (1L << 24) + 1,
      (1L << 24) + 3, 1L << 31, (1L << 32) - 1, 1L << 32, (1L << 52) - 1, 1L << 52, (1L << 52) + 1,
      (1L << 52) + (1L << 28), (1L << 52) + (1L << 28) + 1, (1L << 52) + (3L << 28),
      (1L << 53) + 1, (1L << 53) + 3, (1L << 54) + 2, (1L << 53) + (1L << 29) + 1,
      (1L << 62) + (1L << 38), (1L << 62) + (1L << 38) + (1L << 11), (1L << 62) + (1L << 38) + 1,
      Long.MAX_VALUE - (1L << 38), Long.MAX_VALUE, Long.MIN_VALUE, 4275361147L, 0x123456789ABCDEFL);

  /** The bounded form's window, its edges, and cells well inside it. */
  private static final long[] WINDOW = withNegations(0, 1, (1L << 24) + 1, (1L << 32) - 1,
      4275361147L, (1L << 51) - 1, VarkaConversionLowering.MAGIC_WINDOW);

  private static long[] withNegations(long... values) {
    var all = new long[values.length * 2];
    for (int k = 0; k < values.length; k++) {
      all[2 * k] = values[k];
      all[2 * k + 1] = -values[k];
    }
    return all;
  }

  private static ConvertLane convert(LaneType target) {
    return new ConvertLane(L, target);
  }

  private static VarkaKernelChecks.LongBatch batch(int length, int pattern, long[] cells,
      int offset) {
    var nulls = new boolean[1][length];
    var values = new long[1][length];
    IntPredicate p = PATTERNS.get(pattern);
    for (int i = 0; i < length; i++) {
      nulls[0][i] = p.test(i);
      values[0][i] = cells[(offset + i) % cells.length];
    }
    return new VarkaKernelChecks.LongBatch(length, nulls, values, length > 1 && pattern == 0);
  }

  /**
   * {@code root} over the long column emitted under {@code options} at {@code lanes} and held to
   * the reference over {@code data}, both bodies; no batch may decline.
   */
  private static void check(String name, VarkaVectorIR root, VarkaEmitOptions options, int lanes,
      VarkaKernelChecks.LongBatch data) {
    var emitted = VarkaEmitterFixtures.emit(List.of(root), 1, 0,
        options.withLanesOverride(lanes));
    String context = name + " under " + options.canonical() + " at " + lanes + " lanes, length "
        + data.length();
    assertTrue(VarkaKernelChecks.runAndCompareMixed(context, emitted.className(), emitted.bytes(),
        List.of(root), 1, new int[0], new long[0], data, false, null), context);
  }

  /** {@code root} over {@code cells} at every width, length and null pattern. */
  private static void checkCells(String name, VarkaVectorIR root, VarkaEmitOptions options,
      long[] cells) {
    for (int lanes : WIDE_LANES) {
      for (int length : LENGTHS) {
        for (int pattern = 0; pattern < PATTERNS.size(); pattern++) {
          check(name, root, options, lanes, batch(length, pattern, cells, pattern * 3));
        }
      }
    }
  }

  @Test
  @DisplayName("a bigint to DOUBLE by both exact splits, at its cells, every width and both "
      + "bodies")
  void splitCells() {
    checkCells("cast(l AS double)", convert(LaneType.DOUBLE), AVX2, CELLS);
    checkCells("cast(l AS double)", convert(LaneType.DOUBLE), SHIFTS, CELLS);
  }

  @Test
  @DisplayName("a bigint to FLOAT by rounding to odd, at its cells, every width and both bodies")
  void roundToOddCells() {
    checkCells("cast(l AS float)", convert(LaneType.FLOAT), AVX2, CELLS);
    checkCells("cast(l AS float)", convert(LaneType.FLOAT), SHIFTS, CELLS);
    checkCells("cast(l AS float)", convert(LaneType.FLOAT),
        AVX2.withWideConversionForm(WideConversionForm.MAGIC), CELLS);
  }

  @Test
  @DisplayName("a bigint to FLOAT by the window test and by a scalar cast per lane, at its cells, "
      + "every width and both bodies")
  void windowedAndScalarCells() {
    checkCells("cast(l AS float)", convert(LaneType.FLOAT), WINDOWED, CELLS);
    checkCells("cast(l AS float)", convert(LaneType.FLOAT), WINDOWED.withRoundToOddByShifts(true),
        CELLS);
    checkCells("cast(l AS float)", convert(LaneType.FLOAT), WINDOWED, WINDOW);
    checkCells("cast(l AS float)", convert(LaneType.FLOAT), SCALAR, CELLS);
  }

  /**
   * One lane outside the window among lanes inside it, at every row of a batch two groups and a
   * ragged remainder long, so it falls at every lane index of a group and in the epilogue: a form
   * that took the bounded magic for a group with only some lanes inside rounds the outside one
   * wrong. The window's own edges, {@code 2^51 - 1} and {@code -2^51}, are inside and take the
   * magic; {@code 2^51} and {@code -2^51 - 1} are the first lanes outside.
   */
  @Test
  @DisplayName("the window test sends a group with one lane outside 2^51 to the rounding to odd, "
      + "at every lane of a group and in the epilogue")
  void windowedStraddles() {
    long w = VarkaConversionLowering.MAGIC_WINDOW;
    // Inside, near the edges, where the magic and a wrong arm differ least.
    long[] inside = {w - 1, -w, (1L << 24) + 1, -((1L << 24) + 3), w - 3};
    // Outside: the first lanes past either edge, and values whose float the magic misrounds.
    long[] outside = {w, -w - 1, (1L << 53) + (1L << 29) + 1, Long.MIN_VALUE, Long.MAX_VALUE,
        -((1L << 52) + (1L << 28) + 1)};
    VarkaVectorIR root = convert(LaneType.FLOAT);
    for (VarkaEmitOptions forms : List.of(WINDOWED, WINDOWED.withRoundToOddByShifts(true))) {
      for (int lanes : WIDE_LANES) {
        int length = 2 * lanes + lanes / 2 + 1;
        for (long out : outside) {
          for (int at = 0; at < length; at++) {
            var nulls = new boolean[1][length];
            var values = new long[1][length];
            for (int i = 0; i < length; i++) {
              values[0][i] = i == at ? out : inside[i % inside.length];
            }
            check("cast(l AS float), " + out + " at row " + at, root, forms, lanes,
                new VarkaKernelChecks.LongBatch(length, nulls, values, true));
          }
        }
      }
    }
  }

  @Test
  @DisplayName("a bigint to DOUBLE by the bounded magic inside its window, beside a float one")
  void magicCells() {
    var magic = AVX2.withWideConversionForm(WideConversionForm.MAGIC);
    checkCells("cast(l AS double)", convert(LaneType.DOUBLE), magic, WINDOW);
    // Both conversions of one long in one kernel: the double plus the float widened back.
    var sum = new IntArith(IntOp.ADD, Overflow.WRAP, convert(LaneType.DOUBLE),
        new ConvertLane(convert(LaneType.FLOAT), LaneType.DOUBLE));
    checkCells("cast(l AS double) + cast(cast(l AS float) AS double)", sum, magic, WINDOW);
    checkCells("cast(l AS double) + cast(cast(l AS float) AS double)", sum, AVX2, CELLS);
    checkCells("cast(l AS double) + cast(cast(l AS float) AS double)", sum, SHIFTS, CELLS);
    checkCells("cast(l AS double) + cast(cast(l AS float) AS double)", sum, WINDOWED, CELLS);
    checkCells("cast(l AS double) + cast(cast(l AS float) AS double)", sum, SCALAR, CELLS);
  }

  @Test
  @DisplayName("the bounded magic declines a batch with a live lane past 2^51, and no other")
  void magicDeclines() {
    var magic = AVX2.withWideConversionForm(WideConversionForm.MAGIC);
    VarkaVectorIR root = convert(LaneType.DOUBLE);
    for (int lanes : WIDE_LANES) {
      var emitted = VarkaEmitterFixtures.emit(List.of(root), 1, 0,
          magic.withLanesOverride(lanes));
      for (long outside : new long[] {VarkaConversionLowering.MAGIC_WINDOW + 1,
          -VarkaConversionLowering.MAGIC_WINDOW - 1, Long.MIN_VALUE, Long.MAX_VALUE}) {
        for (int length : new int[] {1, 9, 33}) {
          long[][] values = new long[1][length];
          boolean[][] nulls = new boolean[1][length];
          values[0][length - 1] = outside;
          String context = outside + " at " + lanes + " lanes, length " + length;
          int status = VarkaKernelChecks.runAndCompareMixedStatus(context, emitted.className(),
              emitted.bytes(), List.of(root), 1, new int[0], new long[0],
              new VarkaKernelChecks.LongBatch(length, nulls, values, false), true);
          assertEquals(VarkaFusedKernel.STATUS_VALUE_RANGE, status, context);
          // Null, the lane condemns nothing in the masked body (the second run is the dense one).
          nulls[0][length - 1] = true;
          List<Integer> each = VarkaKernelChecks.runEachBodyMixedStatus(context + ", null",
              emitted.className(), emitted.bytes(), List.of(root), 1, new int[0], new long[0],
              new VarkaKernelChecks.LongBatch(length, nulls, values, true));
          assertEquals(0, each.get(0), context + ", null");
        }
      }
    }
  }

  @Test
  @DisplayName("a seeded draw over every binade of both signs, ties among it, for each form")
  void binades() {
    var random = new Random(343_0002L);
    var values = new ArrayList<Long>();
    for (int j = 0; j < Long.SIZE - 1; j++) {
      long low = 1L << j;
      for (int k = 0; k < 512; k++) {
        long v = j == 0 ? 1 : low | (random.nextLong() & (low - 1));
        values.add(v);
        // The ties: v's bits below the float's (and the double's) last kept bit set to its half.
        for (int precision : new int[] {Float.PRECISION, Double.PRECISION}) {
          int cut = j + 1 - precision;
          if (cut > 0) {
            values.add((v & -(1L << cut)) | (1L << (cut - 1)));
          }
        }
      }
    }
    values.add(Long.MIN_VALUE);
    long[] all = withNegations(values.stream().mapToLong(x -> x).toArray());
    long[] inWindow = Arrays.stream(all)
        .filter(v -> v != Long.MIN_VALUE && Math.abs(v) <= VarkaConversionLowering.MAGIC_WINDOW)
        .toArray();
    var magic = AVX2.withWideConversionForm(WideConversionForm.MAGIC);
    int rows = 4096;
    for (int lanes : new int[] {4, 8}) {
      for (int offset = 0; offset < all.length; offset += rows) {
        var data = batch(rows, 0, all, offset);
        for (VarkaEmitOptions forms : List.of(AVX2, SHIFTS)) {
          check("cast(l AS double)", convert(LaneType.DOUBLE), forms, lanes, data);
          check("cast(l AS float)", convert(LaneType.FLOAT), forms, lanes, data);
        }
        for (VarkaEmitOptions forms : List.of(WINDOWED, SCALAR)) {
          check("cast(l AS float)", convert(LaneType.FLOAT), forms, lanes, data);
        }
      }
      for (int offset = 0; offset < inWindow.length; offset += rows) {
        check("cast(l AS double)", convert(LaneType.DOUBLE), magic, lanes,
            batch(rows, 0, inWindow, offset));
        // Groups inside the window but for 2^51 itself, so mostly the windowed form's magic arm.
        check("cast(l AS float)", convert(LaneType.FLOAT), WINDOWED, lanes,
            batch(rows, 0, inWindow, offset));
      }
    }
  }

  /** 3.4's named failing case (`READING_0X80.md` item 3): the split-and-add rounds twice. */
  @Test
  @DisplayName("the split-and-add conversion misrounds 4275361147 and about 16.5% of [2^31, "
      + "2^32); the kernel's L2F does not")
  void splitAndAddFails() {
    long named = 4275361147L;
    assertEquals(4275361280.0f, splitAndAdd(named));
    assertEquals(4275361024.0f, (float) named);
    var random = new Random(343_0004L);
    int draws = 200_000;
    int wrong = 0;
    for (int k = 0; k < draws; k++) {
      long u = (1L << 31) | (random.nextInt() & 0x7FFFFFFFL);
      if (splitAndAdd(u) != (float) u) {
        wrong++;
      }
    }
    double share = wrong / (double) draws;
    assertTrue(share > 0.16 && share < 0.17, "the split-and-add form misrounds " + share);
    // Two roundings to nearest through the double are the other wrong form 2.3 replaces.
    long twice = (1L << 53) + (1L << 29) + 1;
    assertEquals((float) (1L << 53), (float) (double) twice);
    assertEquals((float) ((1L << 53) + (1L << 30)), (float) twice);
    checkCells("cast(l AS float)", convert(LaneType.FLOAT), AVX2,
        new long[] {named, twice, -named, -twice});
  }

  /** The failing form: the low 31 bits converted and {@code 2^31} added, in float arithmetic. */
  private static float splitAndAdd(long u) {
    return (float) (u & 0x7FFFFFFFL) + 0x1p31f;
  }

  @Test
  @DisplayName("below level 3 the kernel holds no 64-bit conversion; at level 3 it is one")
  void formsHoldNoConversion() {
    for (LaneType target : List.of(LaneType.DOUBLE, LaneType.FLOAT)) {
      String op = target == LaneType.DOUBLE ? "L2D" : "L2F";
      for (VarkaEmitOptions forms : List.of(AVX2, WINDOWED, SCALAR)) {
        for (int level : new int[] {0, 2, VarkaEmitOptions.AVX512_LEVEL}) {
          String text = new String(VarkaEmitterFixtures.emit(List.of(convert(target)), 1, 0,
              forms.withUseAVX(level).withLanesOverride(4)).bytes(),
              StandardCharsets.ISO_8859_1);
          assertEquals(level == VarkaEmitOptions.AVX512_LEVEL, text.contains(op),
              op + " " + level + " under " + forms.canonical());
        }
      }
    }
  }

  /** 2.3's split at half width: an int to float by 16-bit halves, as L2D by 32-bit ones. */
  static float splitTwin(int v) {
    float m = 0x1.8p23f;
    int hi = v >> 16;
    int lo = v & 0xFFFF;
    float dh = (Float.intBitsToFloat(Float.floatToRawIntBits(m) + hi) - m) * 0x1p16f;
    float dl = Float.intBitsToFloat(lo | Float.floatToRawIntBits(0x1p23f)) - 0x1p23f;
    return dh + dl;
  }

  /** f's significand rounded to 11 bits, ties to even, on its bits (binary16's precision). */
  static float round11(float f) {
    int b = Float.floatToRawIntBits(f);
    return Float.intBitsToFloat((b + 0xFFF + ((b >>> 13) & 1)) & ~0x1FFF);
  }

  /**
   * L2F's rounding to odd at half width: an unsigned m, its low 9 bits folded into a sticky bit
   * (the rounding to odd), then rounded to nearest even at 11 bits through binary32.
   */
  static float roundToOddTwin(int m) {
    long u = Integer.toUnsignedLong(m);
    if (u < (1L << 23)) {
      return round11((float) u);
    }
    long t9 = (u >>> 9) | (((u & 0x1FF) + 0x1FF) >>> 9);
    return round11((float) t9 * 0x1p9f);
  }

  /** u rounded to 11 significant bits, ties to even, in integers. */
  static long round11Exact(long u) {
    int n = 64 - Long.numberOfLeadingZeros(u);
    if (n <= 11) {
      return u;
    }
    int shift = n - 11;
    long q = u >>> shift;
    long rem = u & ((1L << shift) - 1);
    long half = 1L << (shift - 1);
    if (rem > half || (rem == half && (q & 1) == 1)) {
      q++;
    }
    return q << shift;
  }

  /** Both twins over every {@code every}-th int, failing with the first bad input in hex. */
  private static void twins(int every) {
    OptionalLong bad = LongStream.range(0, ((1L << 32) + every - 1) / every).parallel()
        .map(k -> k * every).filter(k -> {
          int v = (int) k;
          return splitTwin(v) != (float) v
              || roundToOddTwin(v) != (float) round11Exact(Integer.toUnsignedLong(v));
        }).findFirst();
    if (bad.isPresent()) {
      int v = (int) bad.getAsLong();
      fail("twin differs at 0x" + Integer.toHexString(v) + ": split " + splitTwin(v)
          + " against " + (float) v + ", rounding to odd " + roundToOddTwin(v) + " against "
          + (float) round11Exact(Integer.toUnsignedLong(v)));
    }
  }

  @Test
  @DisplayName("the split and the rounding to odd at half width are Java's cast and the integer "
      + "rounding over every 97th int")
  void twinSlices() {
    twins(97);
  }

  @Test
  @DisplayName("the split and the rounding to odd at half width over every int "
      + "(opt-in: -Dvarka.sweep=true)")
  void twinsWhole() {
    assumeTrue("true".equals(System.getProperty("varka.sweep")),
        "set -Dvarka.sweep=true to run the twins over every int");
    twins(1);
  }
}
