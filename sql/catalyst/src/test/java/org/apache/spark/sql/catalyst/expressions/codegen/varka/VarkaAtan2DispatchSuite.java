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

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.function.IntPredicate;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * {@code atan2}'s shape dispatch (VARKA-784e): {@link VarkaMathPort#atan2Dispatched}, the general
 * path in every lane and {@code Math.atan2}'s call over the lanes with a zero, an infinity or a
 * NaN in either operand, emitted as a kernel over two {@code DOUBLE} columns, against
 * {@code StrictMath.atan2} (Spark's call) and against the kernel of the blended port, bit for bit
 * over every class of input the benchmark measures. It mirrors {@code VarkaMathDispatchSuite}'s
 * cases for {@code sinh}. Its option and its compiler gate are {@code VarkaMathCompilerSuite}'s.
 *
 * <p>Every lane is compared by its raw bits, NaN payloads included, but a lane whose two
 * operands are both NaN: which payload {@code x+y} keeps is the hardware's, and a compiled
 * reference may swap the operands, so that lane is checked to be a NaN in all three forms.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaAtan2DispatchSuite {

  private static final int BATCH = 1 << 12;

  private static final ColumnRef Y = new ColumnRef(0, LaneType.DOUBLE);
  private static final ColumnRef X = new ColumnRef(1, LaneType.DOUBLE);

  /** A port's root with its literal table. */
  private record Built(VarkaVectorIR root, long[] lits) {}

  private static Built dispatched() {
    var table = new VarkaMathPort.Table();
    return new Built(new VarkaMathPort(table).atan2Dispatched(Y, X), table.values());
  }

  private static Built blended() {
    var table = new VarkaMathPort.Table();
    return new Built(new VarkaMathPort(table).atan2(Y, X), table.values());
  }

  /**
   * The matrix's configuration with what the port needs put back: its size (an arm that caps the
   * depth or the bytes declines it by design, and {@code cse} off expands it) and a baked lane
   * count, which the finish unrolls its calls over.
   */
  private static VarkaEmitOptions portBase() {
    var base = VarkaMatrixRuns.BASE.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
        .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
        .withCse(true).withValidityByWidth(true);
    return Lane.emitLanes(base, Lane.DOUBLE) == 0 ? base.withLanesOverride(0) : base;
  }

  private static String hex(long bits) {
    return String.format(Locale.ROOT, "%s (0x%016x)", Double.longBitsToDouble(bits), bits);
  }

  private static boolean isNan(long bits) {
    return Double.isNaN(Double.longBitsToDouble(bits));
  }

  // -------------------------------------------------------------------------------------------
  // Running a kernel
  // -------------------------------------------------------------------------------------------

  /** A kernel over columns 0 ({@code y}) and 1 ({@code x}), loaded once and run batch by batch. */
  private static final class Kernel implements AutoCloseable {
    private final VarkaEmitterFixtures.Loaded loaded;
    private final long[] lits;

    Kernel(Built built, VarkaEmitOptions options) {
      this.loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
          List.of(built.root()), 2, built.lits().length, options));
      this.lits = built.lits();
    }

    void run(Col y, Col x, Output out, int length) {
      VarkaFusedKernel kernel = loaded.kernel();
      int status = kernel.run(new long[] {y.data().address(), x.data().address()},
          new long[] {y.validityAddress(length), x.validityAddress(length)},
          new int[] {y.nullCount(), x.nullCount()},
          new long[] {out.data().address()}, new long[] {out.validity().address()},
          new int[0], lits, length, VarkaEmitterTestSupport.scratch(kernel, length));
      if (status != 0) {
        fail("the kernel declined a batch, status " + status);
      }
    }

    @Override
    public void close() {
      loaded.loader().release();
    }
  }

  // -------------------------------------------------------------------------------------------
  // The input classes
  // -------------------------------------------------------------------------------------------

  /** An input class: the benchmark's, and the ones that stress the dispatch's edges. */
  private enum Shape {
    /** Both operands in {@code [-10, 10)}: no lane takes the call. */
    ORDINARY,
    /** The ratio {@code |y/x|} spans {@code 2^-62..2^62}: the shortcuts of lines 112-113. */
    WIDE_RATIO,
    /** One row in 64 holds a special operand, the rest are ordinary. */
    ONE_IN_64,
    /** Every row holds a special operand: every lane takes the call. */
    EVERY_ROW_SPECIAL,
    /** Tiny and subnormal operands, which the general path answers by its own blends. */
    TINY,
    /** Every bit pattern, uniform, for both operands. */
    ANY_BITS;

    /** The operand pair of one row, {@code y} then {@code x}. */
    long[] draw(SplittableRandom rnd) {
      return switch (this) {
        case ORDINARY -> new long[] {ordinary(rnd), ordinary(rnd)};
        case WIDE_RATIO -> {
          double y = rnd.nextDouble(1.0, 2.0) * (rnd.nextBoolean() ? 1.0 : -1.0);
          double x = Math.scalb(rnd.nextDouble(1.0, 2.0) * (rnd.nextBoolean() ? 1.0 : -1.0),
              rnd.nextInt(-62, 63));
          yield new long[] {Double.doubleToRawLongBits(y), Double.doubleToRawLongBits(x)};
        }
        case ONE_IN_64 -> rnd.nextInt(64) == 0 ? special(rnd) : ORDINARY.draw(rnd);
        case EVERY_ROW_SPECIAL -> special(rnd);
        case TINY -> new long[] {tiny(rnd), tiny(rnd)};
        case ANY_BITS -> new long[] {rnd.nextLong(), rnd.nextLong()};
      };
    }

    private static long ordinary(SplittableRandom rnd) {
      return Double.doubleToRawLongBits(rnd.nextDouble(-10.0, 10.0));
    }

    private static long tiny(SplittableRandom rnd) {
      return Double.doubleToRawLongBits(
          Math.scalb(rnd.nextDouble(-1.0, 1.0), -rnd.nextInt(1, 1075)));
    }

    /** A row with one special operand, the other ordinary or special too. */
    private static long[] special(SplittableRandom rnd) {
      long odd = specialBits(rnd);
      long other = rnd.nextInt(3) == 0 ? specialBits(rnd) : ordinary(rnd);
      return rnd.nextBoolean() ? new long[] {odd, other} : new long[] {other, odd};
    }

    private static long specialBits(SplittableRandom rnd) {
      return switch (rnd.nextInt(5)) {
        case 0 -> Double.doubleToRawLongBits(Double.POSITIVE_INFINITY);
        case 1 -> Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY);
        case 2 -> Double.doubleToRawLongBits(Double.NaN) | (rnd.nextLong() & 0x7_ffff_ffff_ffffL)
            | (rnd.nextBoolean() ? Long.MIN_VALUE : 0L);
        case 3 -> 0L;
        default -> Long.MIN_VALUE;
      };
    }
  }

  /**
   * The operand values at and around the dispatch's lines: the zeros, the infinities, NaN of both
   * signs and two payloads, one and its neighbours (line 74), the subnormal and normal limits,
   * and the powers of two where {@code k} crosses {@code +-60} (lines 112-113) and where
   * {@code |y/x|} crosses {@code 2^66} (the core's constant).
   */
  private static long[] edgeValues() {
    var list = new ArrayList<Long>();
    double[] centers = {0.0, 1.0, 2.0, 0x1p60, 0x1p61, 0x1p-60, 0x1p-61, 0x1p66, 0x1p-66,
        Double.MIN_NORMAL, Double.MIN_VALUE, Double.MAX_VALUE, Double.POSITIVE_INFINITY};
    for (double c : centers) {
      long bits = Double.doubleToRawLongBits(c);
      for (long d = -1; d <= 1; d++) {
        if (c == 0.0 && d < 0) {
          continue;
        }
        list.add(bits + d);
        list.add((bits + d) | Long.MIN_VALUE);
      }
    }
    list.add(Double.doubleToRawLongBits(Double.NaN));
    list.add(0x7ff0000000000001L);
    list.add(0xfff8000000000001L);
    list.add(0x7ff4000000000000L);
    return list.stream().mapToLong(Long::longValue).toArray();
  }

  // -------------------------------------------------------------------------------------------
  // The differential
  // -------------------------------------------------------------------------------------------

  /** Runs the pairs through {@code kernel}, a batch at a time, into {@code got}. */
  private static void runAll(Kernel kernel, long[] ys, long[] xs, long[] got,
      IntPredicate yNull, IntPredicate xNull, boolean[] valid) {
    try (Arena arena = Arena.ofConfined()) {
      for (int base = 0; base < ys.length; base += BATCH) {
        int length = Math.min(BATCH, ys.length - base);
        int from = base;
        Col y = VarkaEmitterFixtures.makeLongInput(arena, length, i -> yNull.test(from + i),
            i -> ys[from + i], true);
        Col x = VarkaEmitterFixtures.makeLongInput(arena, length, i -> xNull.test(from + i),
            i -> xs[from + i], true);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
        kernel.run(y, x, out, length);
        for (int i = 0; i < length; i++) {
          got[base + i] = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
          valid[base + i] = (out.validity().get(ValueLayout.JAVA_BYTE, i / 8)
              & (1 << (i % 8))) != 0;
        }
      }
    }
  }

  /**
   * The mismatches of the dispatched kernel against {@code StrictMath.atan2} and against the
   * blended kernel over the pairs, with a null {@code y} every {@code nullEvery} rows, a null
   * {@code x} at an offset of it, and both at a third, when it is above zero; the first few are
   * listed.
   */
  private static int mismatches(String where, long[] ys, long[] xs, int nullEvery,
      List<String> firstFew) {
    long[] fast = new long[ys.length];
    long[] blend = new long[ys.length];
    boolean[] fastValid = new boolean[ys.length];
    boolean[] blendValid = new boolean[ys.length];
    IntPredicate yNull = i -> nullEvery > 0 && (i % nullEvery == 3 || i % nullEvery == 4);
    IntPredicate xNull = i -> nullEvery > 0 && (i % nullEvery == 2 || i % nullEvery == 4);
    try (Kernel dispatch = new Kernel(dispatched(), portBase());
        Kernel blended = new Kernel(blended(), portBase())) {
      runAll(dispatch, ys, xs, fast, yNull, xNull, fastValid);
      runAll(blended, ys, xs, blend, yNull, xNull, blendValid);
    }
    int bad = 0;
    for (int i = 0; i < ys.length; i++) {
      boolean nullRow = yNull.test(i) || xNull.test(i);
      boolean ok;
      String why;
      if (nullRow) {
        ok = !fastValid[i] && !blendValid[i];
        why = "a null row answered valid";
      } else {
        long strict = Double.doubleToRawLongBits(
            StrictMath.atan2(Double.longBitsToDouble(ys[i]), Double.longBitsToDouble(xs[i])));
        boolean twoNans = isNan(ys[i]) && isNan(xs[i]);
        if (twoNans) {
          // Which payload x+y keeps is the hardware's, and a compiled reference may swap the
          // operands: the lane is a NaN in every form.
          ok = fastValid[i] && isNan(fast[i]) && isNan(strict) && isNan(blend[i]);
        } else {
          ok = fastValid[i] && fast[i] == strict && fast[i] == blend[i];
        }
        why = "StrictMath " + hex(strict) + ", blended " + hex(blend[i]) + ", dispatched "
            + hex(fast[i]);
      }
      if (!ok) {
        bad++;
        if (firstFew.size() < 5) {
          firstFew.add(where + ": atan2(" + hex(ys[i]) + ", " + hex(xs[i]) + "): " + why);
        }
      }
    }
    return bad;
  }

  @Test
  @DisplayName("the dispatched atan2 kernel answers StrictMath's bits, and the blended port's, on "
      + "every input class")
  void answersEveryClassBitForBit() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.ATAN2), "atan2's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    var firstFew = new ArrayList<String>();
    int bad = 0;
    var rnd = new SplittableRandom(0x784eL);
    for (Shape shape : Shape.values()) {
      long[] ys = new long[BATCH * 64];
      long[] xs = new long[BATCH * 64];
      for (int i = 0; i < ys.length; i++) {
        long[] pair = shape.draw(rnd);
        ys[i] = pair[0];
        xs[i] = pair[1];
      }
      bad += mismatches(shape.name(), ys, xs, 0, firstFew);
    }
    assertEquals(0, bad, "mismatches: " + firstFew);
  }

  @Test
  @DisplayName("the dispatched atan2 kernel is exact on every pair of edge values, in every "
      + "lane position, and under null rows")
  void answersTheEdgesAndNulls() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.ATAN2), "atan2's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    var firstFew = new ArrayList<String>();
    long[] edges = edgeValues();
    int pairs = edges.length * edges.length;
    // Every pair, repeated with a drift of one pair a round, so that it lands in every lane
    // position of the widest species.
    long[] ys = new long[pairs * 16];
    long[] xs = new long[pairs * 16];
    for (int i = 0; i < ys.length; i++) {
      int pair = (i + i / pairs) % pairs;
      ys[i] = edges[pair / edges.length];
      xs[i] = edges[pair % edges.length];
    }
    int bad = mismatches("edges", ys, xs, 0, firstFew);
    // A null row beside special and ordinary rows: null stays null, whichever operand is null
    // or both, and no lane's call or body reads the poison a null lane holds.
    long[] mixedY = new long[BATCH * 8];
    long[] mixedX = new long[BATCH * 8];
    var rnd = new SplittableRandom(0x784fL);
    for (int i = 0; i < mixedY.length; i++) {
      long[] pair = Shape.ONE_IN_64.draw(rnd);
      mixedY[i] = pair[0];
      mixedX[i] = pair[1];
    }
    bad += mismatches("nulls", mixedY, mixedX, 7, firstFew);
    assertEquals(0, bad, "mismatches: " + firstFew);
  }

  // -------------------------------------------------------------------------------------------
  // The shape
  // -------------------------------------------------------------------------------------------

  /** The number of distinct nodes under {@code root}, a shared subtree counted once. */
  private static int distinctNodes(VarkaVectorIR root) {
    var seen = new HashSet<VarkaVectorIR>();
    var pending = new ArrayDeque<VarkaVectorIR>();
    pending.add(root);
    while (!pending.isEmpty()) {
      VarkaVectorIR node = pending.poll();
      if (seen.add(node)) {
        Collections.addAll(pending, VarkaVectorIR.childrenOf(node));
      }
    }
    return seen.size();
  }

  /** Whether a {@link MathBinary} call is anywhere under {@code node}. */
  private static boolean holdsCall(VarkaVectorIR node) {
    if (node instanceof MathBinary) {
      return true;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      if (holdsCall(child)) {
        return true;
      }
    }
    return false;
  }

  @Test
  @DisplayName("the dispatched atan2 is a finish of the general path over its two operands, with "
      + "no special-lane blend and no call under it")
  void rootIsTheFinish() {
    VarkaVectorIR root = dispatched().root();
    assertTrue(root instanceof MathFinish f && f.fn() == MathFn.ATAN2 && f.left().equals(Y)
        && f.right().equals(X), "not a two-operand finish: " + root);
    assertTrue(!holdsCall(root), "a call below the finish");
    assertTrue(VarkaLoopEmitter.fitsBudgets(List.of(root), 2, portBase()),
        "the dispatched atan2 does not fit the budgets");
    // The special lanes' blends are the finish's: the body holds fewer distinct nodes than the
    // blended port's tree does.
    assertTrue(distinctNodes(root) < distinctNodes(blended().root()),
        "the dispatched atan2 is not smaller than the blended port: " + distinctNodes(root)
            + " nodes against " + distinctNodes(blended().root()));
    // Rebuilding a node over its own children is the node.
    assertEquals(root, VarkaVectorIR.withChildren(root, VarkaVectorIR.childrenOf(root)));
  }

  @Test
  @DisplayName("every method of the dispatched atan2 kernel stays under the method byte budget "
      + "HotSpot compiles")
  void everyMethodFitsTheHugeMethodLimit() {
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    Built built = dispatched();
    byte[] bytes = VarkaEmitterFixtures.emit(List.of(built.root()), 2, built.lits().length,
        portBase()).bytes();
    var largest = VarkaEmittedClass.measure(bytes).largestMethod();
    assertTrue(largest.getValue() < VarkaEmitBudget.HUGE_METHOD_LIMIT,
        largest.getKey() + " is " + largest.getValue() + " bytes");
  }

  // -------------------------------------------------------------------------------------------
  // No allocation
  // -------------------------------------------------------------------------------------------

  /**
   * The bytes a warmed kernel allocates a row over {@code shape}, the smallest of a few windows,
   * or -1 where the sampler is unavailable.
   */
  private static double allocatedPerRow(Built built, Shape shape) {
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
        List.of(built.root()), 2, built.lits().length, portBase()));
    try (Arena arena = Arena.ofConfined()) {
      int rows = 1024;
      var rnd = new SplittableRandom(0x7850L);
      long[] ys = new long[rows];
      long[] xs = new long[rows];
      for (int i = 0; i < rows; i++) {
        long[] pair = shape.draw(rnd);
        ys[i] = pair[0];
        xs[i] = pair[1];
      }
      Col y = VarkaEmitterFixtures.makeLongInput(arena, rows, i -> false, i -> ys[i], false);
      Col x = VarkaEmitterFixtures.makeLongInput(arena, rows, i -> false, i -> xs[i], false);
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, rows);
      VarkaFusedKernel kernel = loaded.kernel();
      long[] data = {y.data().address(), x.data().address()};
      long[] validity = {y.validityAddress(rows), x.validityAddress(rows)};
      int[] nulls = {y.nullCount(), x.nullCount()};
      long[] outData = {out.data().address()};
      long[] outValidity = {out.validity().address()};
      int[] ints = new int[0];
      long scratch = VarkaEmitterTestSupport.scratch(kernel, rows);
      long allocated = Long.MAX_VALUE;
      int batches = 2000;
      for (int round = 0; round < 6 && VarkaAllocationSampler.suspect(allocated,
          rows * batches); round++) {
        for (int b = 0; b < 20000; b++) {
          kernel.run(data, validity, nulls, outData, outValidity, ints, built.lits(), rows,
              scratch);
        }
        long before = VarkaAllocationSampler.allocatedBytes();
        for (int b = 0; b < batches; b++) {
          kernel.run(data, validity, nulls, outData, outValidity, ints, built.lits(), rows,
              scratch);
        }
        allocated = VarkaAllocationSampler.allocatedBytes() - before;
      }
      assertTrue(!VarkaAllocationSampler.suspect(allocated, rows * batches),
          shape + ": " + allocated + " bytes over " + batches + " batches of " + rows
              + " rows, " + (double) allocated / (rows * batches) + " a row");
      return (double) allocated / (rows * batches);
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @DisplayName("a warmed dispatched atan2 kernel allocates nothing a batch, on ordinary rows and "
      + "on rows with a call")
  void allocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.ATAN2), "atan2's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    assumeTrue(!VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host()),
        "the compiler keeps the call where 64-bit masks fall back");
    for (Shape shape : new Shape[] {Shape.ORDINARY, Shape.WIDE_RATIO, Shape.ONE_IN_64,
        Shape.EVERY_ROW_SPECIAL}) {
      allocatedPerRow(dispatched(), shape);
    }
  }
}
