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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.GuardedRange;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The floating range guard (VARKA-343, part 343b2a1, `VARKA-343.md` A.4.1): a GuardedRange
 * over a FLOAT or DOUBLE value whose bounds are the lane's own values and whose mask is the
 * complement of v >= lo AND v <= hi, so that a NaN lane is outside. FAIL declines a batch
 * with a live lane outside, NULL nulls the lane. Each kernel is held to the reference at
 * every width, length, null pattern and both bodies, over a float kernel, a double kernel
 * and a float guarded in a double kernel (F2D), whose 32-bit mask has twice the drive's
 * lanes.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaEmitterFloatingGuardSuite {

  private static final ColumnRef F = new ColumnRef(0, LaneType.FLOAT);
  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);

  private static final int[] WIDE_LANES = {2, 4, 8};
  private static final int[] NARROW_LANES = {4, 8, 16};
  private static final int[] LENGTHS = {1, 2, 7, 8, 9, 16, 17, 33, 129};
  private static final List<IntPredicate> PATTERNS = List.of(
      i -> false, i -> i % 5 == 0, i -> i % 2 == 1, i -> true);

  private static final VarkaEmitOptions DQ =
      VarkaMatrixRuns.BASE.withUseAVX(VarkaEmitOptions.AVX512_LEVEL);

  /** Bounds a float holds exactly; the upper one is 2.4's FLOAT to INT bound. */
  private static final double LO = -1.5;
  private static final double HI = 0x1.fffffep30;   // 2147483520

  private static double outward(LaneType source, double v, boolean up) {
    if (source == LaneType.FLOAT) {
      return up ? Math.nextUp((float) v) : Math.nextDown((float) v);
    }
    return up ? Math.nextUp(v) : Math.nextDown(v);
  }

  private static VarkaKernelChecks.LongBatch batch(int length, int pattern, long[] cells) {
    var nulls = new boolean[1][length];
    var values = new long[1][length];
    IntPredicate p = PATTERNS.get(pattern);
    for (int i = 0; i < length; i++) {
      nulls[0][i] = p.test(i);
      values[0][i] = cells[(i * 7) % cells.length];
    }
    return new VarkaKernelChecks.LongBatch(length, nulls, values, length > 1 && pattern == 0);
  }

  /**
   * {@code root} at every width of its drive under {@code base}, held to the reference over every
   * length and null pattern, both bodies; a batch may decline only where {@code declines}, and
   * then some batch of every width must not.
   */
  private static void check(String name, VarkaVectorIR root, long[] cells, VarkaEmitOptions base,
      boolean declines) {
    List<VarkaVectorIR> roots = List.of(root);
    Optional<LaneType> planned = VarkaKernelPlan.driveOf(roots, base.withLanesOverride(4));
    assertTrue(planned.isPresent(), () -> name + ": "
        + VarkaKernelPlan.refusalOf(roots, base.withLanesOverride(4)));
    int[] widths = planned.get().bits() == Long.SIZE ? WIDE_LANES : NARROW_LANES;
    for (int lanes : widths) {
      var emitted = VarkaEmitterFixtures.emit(roots, 1, 0, base.withLanesOverride(lanes));
      int compared = 0;
      for (int length : LENGTHS) {
        for (int pattern = 0; pattern < PATTERNS.size(); pattern++) {
          String context = name + " at " + lanes + " lanes, length " + length + ", pattern "
              + pattern;
          boolean ran = VarkaKernelChecks.runAndCompareMixed(context, emitted.className(),
              emitted.bytes(), roots, 1, new int[0], new long[0],
              batch(length, pattern, cells), declines, null);
          assertTrue(ran || declines, context);
          compared += ran ? 1 : 0;
        }
      }
      assertTrue(compared > 0, name + " at " + lanes + " lanes: every batch declined");
    }
  }

  private static long bitsOf(LaneType source, double v) {
    return source == LaneType.FLOAT ? Float.floatToRawIntBits((float) v)
        : Double.doubleToRawLongBits(v);
  }

  /** NaN, the infinities, both zeros, each bound and its outer neighbour, inside, past. */
  private static long[] cells(LaneType source) {
    double[] values = {Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0,
        -0.0, LO, HI, outward(source, LO, false), outward(source, HI, true), 1.0, -1.0, 0.5,
        1e30, -1e30, 3e9, -3e9};
    long[] bits = new long[values.length];
    for (int k = 0; k < bits.length; k++) {
      bits[k] = bitsOf(source, values[k]);
    }
    return bits;
  }

  /** The three kernels: the guard alone over F and over X, and F's guard widened by F2D. */
  private static List<VarkaVectorIR> roots(double lo, double hi, Overflow mode) {
    return List.of(GuardedRange.floating(F, lo, hi, mode),
        GuardedRange.floating(X, lo, hi, mode),
        new ConvertLane(GuardedRange.floating(F, lo, hi, mode), LaneType.DOUBLE));
  }

  private static LaneType sourceOf(VarkaVectorIR root) {
    return root instanceof ConvertLane ? LaneType.FLOAT : root.laneType();
  }

  @Test
  @DisplayName("a floating guard refuses a NaN bound, unordered bounds and a bound no float "
      + "holds")
  void guardRefusals() {
    assertThrows(IllegalArgumentException.class,
        () -> GuardedRange.floating(X, Double.NaN, 1.0, Overflow.FAIL));
    assertThrows(IllegalArgumentException.class,
        () -> GuardedRange.floating(X, 2.0, 1.0, Overflow.NULL));
    assertThrows(IllegalArgumentException.class,
        () -> GuardedRange.floating(F, 0.0, 0.1, Overflow.FAIL));
    var g = GuardedRange.floating(F, -1.5, 2147483520.0, Overflow.FAIL);
    assertEquals(-1.5, g.loValue());
    assertEquals(2147483520.0, g.hiValue());
    assertEquals(VarkaValueRange.UNKNOWN, VarkaRangeAnalysis.range(g,
        VarkaRangeAnalysis.Kind.INT, VarkaRangeAnalysis.GuardPolicy.NONE, k -> 0, c -> { }));
    assertThrows(IllegalArgumentException.class,
        () -> GuardedRange.floating(new ColumnRef(0, LaneType.INT), 0.0, 1.0, Overflow.FAIL));
    var nulling = GuardedRange.floating(X, LO, HI, Overflow.NULL);
    assertEquals(nulling,
        new GuardedRange(X, nulling.lo(), nulling.hi(), Overflow.NULL));
  }

  @Test
  @DisplayName("NULL: a lane outside the bounds or NaN is null, the rest its own value")
  void nullGuard() {
    for (VarkaVectorIR root : roots(LO, HI, Overflow.NULL)) {
      check("NULL " + VarkaVectorIR.canonical(root), root, cells(sourceOf(root)),
          VarkaMatrixRuns.BASE, false);
    }
  }

  @Test
  @DisplayName("NULL: bounds at a zero or an infinity null the lanes outside them, NaN included")
  void zeroAndInfiniteBounds() {
    double inf = Double.POSITIVE_INFINITY;
    double[][] bounds = {{-0.0, 0.0}, {0.0, -0.0}, {0.0, inf}, {-inf, 0.0}, {-inf, inf}};
    for (double[] b : bounds) {
      for (VarkaVectorIR root : roots(b[0], b[1], Overflow.NULL)) {
        check("NULL " + VarkaVectorIR.canonical(root), root, cells(sourceOf(root)),
            VarkaMatrixRuns.BASE, false);
      }
    }
  }

  @Test
  @DisplayName("FAIL: a batch with a live lane outside the bounds or NaN declines, the "
      + "others answer")
  void failGuard() {
    for (VarkaVectorIR root : roots(LO, HI, Overflow.FAIL)) {
      check("FAIL " + VarkaVectorIR.canonical(root), root, cells(sourceOf(root)),
          VarkaMatrixRuns.BASE, true);
    }
  }

  @Test
  @DisplayName("FAIL: a live NaN, infinity or outer neighbour at row 2, 5 or 16 declines "
      + "both bodies, a null one the other body alone")
  void failDeclinesAtRow() {
    int range = VarkaFusedKernel.STATUS_VALUE_RANGE;
    for (VarkaVectorIR root : roots(LO, HI, Overflow.FAIL)) {
      LaneType source = sourceOf(root);
      var roots = List.of(root);
      var emitted = VarkaEmitterFixtures.emit(roots, 1, 0,
          VarkaMatrixRuns.BASE.withLanesOverride(4));
      double[] outside = {outward(source, LO, false), outward(source, HI, true), Double.NaN,
          Double.POSITIVE_INFINITY};
      for (double bad : outside) {
        for (int at : new int[] {2, 5, 16}) {
          var values = new long[1][17];
          for (int i = 0; i < 17; i++) {
            values[0][i] = bitsOf(source, i == at ? bad : (i % 2 == 0 ? LO : HI));
          }
          var nulls = new boolean[1][17];
          var batch = new VarkaKernelChecks.LongBatch(17, nulls, values, false);
          String ctx = VarkaVectorIR.canonical(root) + ", " + bad + " at row " + at;
          assertEquals(List.of(range, range), VarkaKernelChecks.runEachBodyMixedStatus(ctx,
              emitted.className(), emitted.bytes(), roots, 1, new int[0], new long[0],
              batch), ctx);
          nulls[0][at] = true;
          assertEquals(List.of(0, range), VarkaKernelChecks.runEachBodyMixedStatus(
              ctx + ", null", emitted.className(), emitted.bytes(), roots, 1, new int[0],
              new long[0], batch), ctx + ", null");
        }
      }
    }
  }

  @Test
  @DisplayName("a guard whose bounds hold no zero declines and nulls no row inside it, at "
      + "any length: the lanes past the rows are not read")
  void lanesPastTheRows() {
    for (Overflow mode : List.of(Overflow.FAIL, Overflow.NULL)) {
      for (VarkaVectorIR root : roots(1.0, 2.0, mode)) {
        LaneType source = sourceOf(root);
        long[] inside = {bitsOf(source, 1.0), bitsOf(source, 1.5), bitsOf(source, 2.0),
            bitsOf(source, outward(source, 2.0, false))};
        check(mode + " " + VarkaVectorIR.canonical(root) + " over [1, 2]", root, inside,
            VarkaMatrixRuns.BASE, false);
      }
    }
  }

  @Test
  @DisplayName("the plan admits a floating guard at every emit level")
  void levels() {
    for (VarkaEmitOptions options : List.of(VarkaEmitOptions.DEFAULTS, VarkaMatrixRuns.BASE,
        VarkaMatrixRuns.BASE.withUseAVX(2), DQ)) {
      for (Overflow mode : List.of(Overflow.FAIL, Overflow.NULL)) {
        for (VarkaVectorIR root : roots(LO, HI, mode)) {
          Optional<String> refusal = VarkaKernelPlan.refusalOf(List.of(root), options);
          assertTrue(refusal.isEmpty(), VarkaVectorIR.canonical(root) + " at "
              + options.useAVX() + ": " + refusal);
        }
      }
    }
  }
}
