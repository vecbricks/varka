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
import java.util.function.IntToLongFunction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * {@code sinh}'s shape dispatch (VARKA-760): {@link VarkaMathPort#sinhDispatched}, the ordinary
 * body in every lane and {@code Math.sinh}'s call over the lanes with {@code |x| >= 22}, emitted
 * as a kernel over one {@code DOUBLE} column, against {@code StrictMath.sinh} (Spark's call) and
 * against the kernel of today's blended port, bit for bit over every class of input the benchmark
 * measures. Its option and its compiler gate are {@code VarkaMathCompilerSuite}'s.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaMathDispatchSuite {

  private static final int BATCH = 1 << 12;

  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);

  /** A port's root with its literal table. */
  private record Built(VarkaVectorIR root, long[] lits) {}

  private static Built dispatched() {
    return dispatched(MathFn.SINH);
  }

  private static Built cosh() {
    var table = new VarkaMathPort.Table();
    return new Built(new VarkaMathPort(table).cosh(X), table.values());
  }

  private static Built dispatched(MathFn fn) {
    var table = new VarkaMathPort.Table();
    var port = new VarkaMathPort(table);
    return new Built(fn == MathFn.EXP ? port.expDispatched(X) : port.sinhDispatched(X),
        table.values());
  }

  private static Built blended(MathFn fn) {
    var table = new VarkaMathPort.Table();
    return new Built(new VarkaMathPort(table).of(fn, X), table.values());
  }

  /** The call Spark's code makes, which the kernel must match bit for bit. */
  private static double strict(MathFn fn, double x) {
    return fn == MathFn.EXP ? StrictMath.exp(x) : StrictMath.sinh(x);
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

  // -------------------------------------------------------------------------------------------
  // Running a kernel
  // -------------------------------------------------------------------------------------------

  /** A kernel over column 0, loaded once and run batch by batch. */
  private static final class Kernel implements AutoCloseable {
    private final VarkaEmitterFixtures.Loaded loaded;
    private final long[] lits;

    Kernel(Built built, VarkaEmitOptions options) {
      this.loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
          List.of(built.root()), 1, built.lits().length, options));
      this.lits = built.lits();
    }

    void run(Col x, Output out, int length) {
      VarkaFusedKernel kernel = loaded.kernel();
      int status = kernel.run(new long[] {x.data().address()},
          new long[] {x.validityAddress(length)}, new int[] {x.nullCount()},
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

  /** An input class: the benchmark's three, and the ones that stress the dispatch's edges. */
  private enum Shape {
    /** {@code x} in {@code [-10, 10)}: no lane takes the call. */
    ORDINARY,
    /** One row in 64 is special (infinite, NaN or past 22 in size), the rest ordinary. */
    ONE_IN_64,
    /** Every row is special: every lane takes the call. */
    EVERY_ROW_SPECIAL,
    /** Tiny and subnormal operands, which the ordinary body answers by its own blend. */
    TINY,
    /** Every bit pattern, uniform. */
    ANY_BITS;

    long draw(SplittableRandom rnd) {
      return switch (this) {
        case ORDINARY -> Double.doubleToRawLongBits(rnd.nextDouble(-10.0, 10.0));
        case ONE_IN_64 -> rnd.nextInt(64) == 0 ? special(rnd)
            : Double.doubleToRawLongBits(rnd.nextDouble(-10.0, 10.0));
        case EVERY_ROW_SPECIAL -> special(rnd);
        case TINY -> Double.doubleToRawLongBits(
            Math.scalb(rnd.nextDouble(-1.0, 1.0), -rnd.nextInt(1, 1075)));
        case ANY_BITS -> rnd.nextLong();
      };
    }

    private static long special(SplittableRandom rnd) {
      return switch (rnd.nextInt(5)) {
        case 0 -> Double.doubleToRawLongBits(Double.POSITIVE_INFINITY);
        case 1 -> Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY);
        case 2 -> Double.doubleToRawLongBits(Double.NaN) | (rnd.nextLong() & 0x7_ffff_ffff_ffffL)
            | (rnd.nextBoolean() ? Long.MIN_VALUE : 0L);
        case 3 -> Double.doubleToRawLongBits(
            (rnd.nextBoolean() ? 1.0 : -1.0) * rnd.nextDouble(22.0, 800.0));
        default -> Double.doubleToRawLongBits(
            (rnd.nextBoolean() ? 1.0 : -1.0) * rnd.nextDouble(800.0, Double.MAX_VALUE));
      };
    }
  }

  /** The words at and around the dispatch's thresholds: 22, 2^-28, zero, the infinities, NaN. */
  private static long[] boundaries() {
    var list = new ArrayList<Long>();
    double[] centers = {22.0, 1.0, Math.nextDown(1.0), 0x1p-28, Math.nextDown(0x1p-28), 0.0,
        710.4758600739439, 709.0, Double.MIN_NORMAL, Double.MIN_VALUE, Double.MAX_VALUE,
        Double.POSITIVE_INFINITY};
    for (double c : centers) {
      long bits = Double.doubleToRawLongBits(c);
      for (long d = -3; d <= 3; d++) {
        list.add(bits + d);
        list.add((bits + d) | Long.MIN_VALUE);
      }
    }
    list.add(Double.doubleToRawLongBits(Double.NaN));
    list.add(0x7ff0000000000001L);
    list.add(0xfff8000000000001L);
    return list.stream().mapToLong(Long::longValue).toArray();
  }

  // -------------------------------------------------------------------------------------------
  // The differential
  // -------------------------------------------------------------------------------------------

  /** Runs {@code xs} through {@code kernel}, a batch at a time, into {@code got}. */
  private static void runAll(Kernel kernel, long[] xs, long[] got, IntPredicate isNull,
      boolean[] valid) {
    try (Arena arena = Arena.ofConfined()) {
      for (int base = 0; base < xs.length; base += BATCH) {
        int length = Math.min(BATCH, xs.length - base);
        int from = base;
        Col col = VarkaEmitterFixtures.makeLongInput(arena, length, i -> isNull.test(from + i),
            i -> xs[from + i], true);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
        kernel.run(col, out, length);
        for (int i = 0; i < length; i++) {
          got[base + i] = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
          valid[base + i] = (out.validity().get(ValueLayout.JAVA_BYTE, i / 8)
              & (1 << (i % 8))) != 0;
        }
      }
    }
  }

  /**
   * The mismatches of the dispatched kernel against {@code StrictMath.sinh} and against the
   * blended kernel over {@code xs}, with a null every {@code nullEvery} rows when it is above
   * zero; the first few are listed.
   */
  private static int mismatches(MathFn fn, String where, long[] xs, int nullEvery,
      List<String> firstFew) {
    long[] fast = new long[xs.length];
    long[] blend = new long[xs.length];
    boolean[] fastValid = new boolean[xs.length];
    boolean[] blendValid = new boolean[xs.length];
    IntPredicate isNull = i -> nullEvery > 0 && i % nullEvery == 3;
    try (Kernel dispatch = new Kernel(dispatched(fn), portBase());
        Kernel blended = new Kernel(blended(fn), portBase())) {
      runAll(dispatch, xs, fast, isNull, fastValid);
      runAll(blended, xs, blend, isNull, blendValid);
    }
    int bad = 0;
    for (int i = 0; i < xs.length; i++) {
      boolean nullRow = isNull.test(i);
      boolean ok;
      String why = "";
      if (nullRow) {
        ok = !fastValid[i] && !blendValid[i];
        why = "a null row answered valid";
      } else {
        long strict = Double.doubleToRawLongBits(strict(fn, Double.longBitsToDouble(xs[i])));
        ok = fastValid[i] && fast[i] == strict && fast[i] == blend[i];
        why = "StrictMath " + hex(strict) + ", blended " + hex(blend[i]) + ", dispatched "
            + hex(fast[i]);
      }
      if (!ok) {
        bad++;
        if (firstFew.size() < 5) {
          firstFew.add(where + ": " + fn + "(" + hex(xs[i]) + "): " + why);
        }
      }
    }
    return bad;
  }

  @Test
  @DisplayName("the dispatched sinh kernel answers StrictMath's bits, and the blended port's, on "
      + "every input class")
  void answersEveryClassBitForBit() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.SINH), "sinh's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    var firstFew = new ArrayList<String>();
    int bad = 0;
    var rnd = new SplittableRandom(0x760aL);
    for (Shape shape : Shape.values()) {
      long[] xs = new long[BATCH * 64];
      for (int i = 0; i < xs.length; i++) {
        xs[i] = shape.draw(rnd);
      }
      bad += mismatches(MathFn.SINH, shape.name(), xs, 0, firstFew);
    }
    assertEquals(0, bad, "mismatches: " + firstFew);
  }

  @Test
  @DisplayName("the dispatched sinh kernel is exact at the thresholds and under null rows")
  void answersTheBoundariesAndNulls() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.SINH), "sinh's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    var firstFew = new ArrayList<String>();
    long[] edges = boundaries();
    // The thresholds, repeated until a batch holds them in every lane position.
    long[] xs = new long[edges.length * 16];
    for (int i = 0; i < xs.length; i++) {
      xs[i] = edges[(i + i / edges.length) % edges.length];
    }
    int bad = mismatches(MathFn.SINH, "boundaries", xs, 0, firstFew);
    // A null row beside special and ordinary rows: null stays null, and no lane's call or body
    // reads the poison a null lane holds.
    long[] mixed = new long[BATCH * 8];
    var rnd = new SplittableRandom(0x760bL);
    for (int i = 0; i < mixed.length; i++) {
      mixed[i] = Shape.ONE_IN_64.draw(rnd);
    }
    bad += mismatches(MathFn.SINH, "nulls", mixed, 5, firstFew);
    assertEquals(0, bad, "mismatches: " + firstFew);
  }

  // -------------------------------------------------------------------------------------------
  // exp's dispatch (VARKA-358g)
  // -------------------------------------------------------------------------------------------

  /**
   * exp's input classes: ordinary, one row in 64 rare, every row rare (overflow, underflow, the
   * subnormal scale-back, the infinities and NaN), tiny, and every bit pattern.
   */
  private static long expDraw(Shape shape, SplittableRandom rnd) {
    return switch (shape) {
      case ONE_IN_64 -> rnd.nextInt(64) == 0 ? expRare(rnd)
          : Double.doubleToRawLongBits(rnd.nextDouble(-10.0, 10.0));
      case EVERY_ROW_SPECIAL -> expRare(rnd);
      default -> shape.draw(rnd);
    };
  }

  private static long expRare(SplittableRandom rnd) {
    return switch (rnd.nextInt(6)) {
      case 0 -> Double.doubleToRawLongBits(Double.POSITIVE_INFINITY);
      case 1 -> Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY);
      case 2 -> Double.doubleToRawLongBits(Double.NaN) | (rnd.nextLong() & 0x7_ffff_ffff_ffffL)
          | (rnd.nextBoolean() ? Long.MIN_VALUE : 0L);
      case 3 -> Double.doubleToRawLongBits(rnd.nextDouble(709.0, 800.0));
      case 4 -> Double.doubleToRawLongBits(-rnd.nextDouble(708.0, 760.0));
      default -> Double.doubleToRawLongBits(
          (rnd.nextBoolean() ? 1.0 : -1.0) * rnd.nextDouble(800.0, Double.MAX_VALUE));
    };
  }

  /** The words at and around exp's thresholds: overflow, underflow, k = -1021, the reductions. */
  private static long[] expBoundaries() {
    var list = new ArrayList<Long>();
    double[] centers = {709.782712893384, -745.1332191019411, -708.3964185322641, 0x1p-28,
        0.34657359027997264, 1.0397207708399179, -708.0507,
        -1021.5 * 0.6931471805599453, 1.0, 0.0, 22.0, 700.0, -700.0, -708.0, -709.0,
        -746.0, Double.MIN_NORMAL, Double.MIN_VALUE, Double.MAX_VALUE, Double.POSITIVE_INFINITY};
    for (double c : centers) {
      long bits = Double.doubleToRawLongBits(c);
      for (long d = -3; d <= 3; d++) {
        list.add(bits + d);
        list.add((bits + d) | Long.MIN_VALUE);
      }
    }
    list.add(Double.doubleToRawLongBits(Double.NaN));
    list.add(0x7ff0000000000001L);
    list.add(0xfff8000000000001L);
    return list.stream().mapToLong(Long::longValue).toArray();
  }

  @Test
  @DisplayName("the dispatched exp kernel answers StrictMath's bits, and the blended port's, on "
      + "every input class, at the thresholds and under null rows")
  void expAnswersEveryClassBitForBit() {
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.EXP), "exp's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    var firstFew = new ArrayList<String>();
    int bad = 0;
    var rnd = new SplittableRandom(0x358aL);
    for (Shape shape : Shape.values()) {
      long[] xs = new long[BATCH * 64];
      for (int i = 0; i < xs.length; i++) {
        xs[i] = expDraw(shape, rnd);
      }
      bad += mismatches(MathFn.EXP, shape.name(), xs, 0, firstFew);
    }
    long[] edges = expBoundaries();
    long[] xs = new long[edges.length * 16];
    for (int i = 0; i < xs.length; i++) {
      xs[i] = edges[(i + i / edges.length) % edges.length];
    }
    bad += mismatches(MathFn.EXP, "boundaries", xs, 0, firstFew);
    long[] mixed = new long[BATCH * 8];
    for (int i = 0; i < mixed.length; i++) {
      mixed[i] = expDraw(Shape.ONE_IN_64, rnd);
    }
    bad += mismatches(MathFn.EXP, "nulls", mixed, 5, firstFew);
    assertEquals(0, bad, "mismatches: " + firstFew);
  }

  @Test
  @DisplayName("the dispatched exp is a finish of the common path over the one operand, with no "
      + "special-case blend under it, and fits the budgets and the method limit")
  void expRootIsTheFinish() {
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    Built built = dispatched(MathFn.EXP);
    assertTrue(built.root() instanceof MathFinish f && f.fn() == MathFn.EXP
        && f.left().equals(X) && f.right().equals(X), "not a one-operand finish");
    assertTrue(!holdsCall(built.root()), "a call below the finish");
    assertTrue(VarkaLoopEmitter.fitsBudgets(List.of(built.root()), 1, portBase()),
        "the dispatched exp does not fit the budgets");
    // Fewer nodes than the blended port's: no subnormal, overflow, underflow or non-finite blend.
    assertTrue(distinctNodes(built.root()) < distinctNodes(blended(MathFn.EXP).root()),
        "no smaller than the blended port");
    byte[] bytes = VarkaEmitterFixtures.emit(List.of(built.root()), 1, built.lits().length,
        portBase()).bytes();
    var largest = VarkaEmittedClass.measure(bytes).largestMethod();
    assertTrue(largest.getValue() < VarkaEmitBudget.HUGE_METHOD_LIMIT,
        largest.getKey() + " is " + largest.getValue() + " bytes");
  }

  @Test
  @DisplayName("a warmed dispatched exp kernel allocates nothing a batch, on ordinary rows and "
      + "on rows with a call")
  void expAllocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.EXP), "exp's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    // The body's reduction is D2I then I2L at a known level 2 and the D2L at an unknown level,
    // which boxes where x86 lacks AVX512DQ (see allocatesNothing).
    assumeTrue(portBase().convertsFallBack() || !VarkaHostIsa.conversionsFallBack(),
        "an unknown level on a host with no D2L instruction: the D2L boxes");
    assumeTrue(!VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host()),
        "the compiler keeps the call where 64-bit masks fall back");
    for (Shape shape : new Shape[] {Shape.ORDINARY, Shape.ONE_IN_64, Shape.EVERY_ROW_SPECIAL}) {
      allocatedPerRow(dispatched(MathFn.EXP), shape, MathFn.EXP);
    }
  }

  // -------------------------------------------------------------------------------------------
  // The shape
  // -------------------------------------------------------------------------------------------

  /** The number of distinct nodes under {@code root}, itself included. */
  private static int distinctNodes(VarkaVectorIR root) {
    var seen = new HashSet<VarkaVectorIR>();
    var todo = new ArrayDeque<VarkaVectorIR>();
    todo.add(root);
    while (!todo.isEmpty()) {
      VarkaVectorIR node = todo.poll();
      if (seen.add(node)) {
        Collections.addAll(todo, VarkaVectorIR.childrenOf(node));
      }
    }
    return seen.size();
  }

  /** Whether a {@link MathUnary} call is anywhere under {@code node}. */
  private static boolean holdsCall(VarkaVectorIR node) {
    if (node instanceof MathUnary) {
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
  @DisplayName("the dispatched sinh is a finish of the ordinary body over the one operand, with "
      + "no overflow path under it")
  void rootIsTheFinish() {
    VarkaVectorIR root = dispatched().root();
    assertTrue(root instanceof MathFinish f && f.fn() == MathFn.SINH && f.left().equals(X)
        && f.right().equals(X), "not a one-operand finish: " + root);
    // The blended port's exp, the window and the overflow blends are not in the body: the one
    // call is the finish's, and no MathUnary is below it.
    assertTrue(!holdsCall(root), "a call below the finish");
    assertTrue(VarkaLoopEmitter.fitsBudgets(List.of(root), 1, portBase()),
        "the dispatched sinh does not fit the budgets");
  }

  @Test
  @DisplayName("a finish of a one-operand call holds its operand twice, takes only a call, and "
      + "keeps the port's chain cap")
  void oneOperandFinishInvariants() {
    for (MathFn fn : new MathFn[] {MathFn.SINH, MathFn.EXP}) {
      VarkaVectorIR finish = dispatched(fn).root();
      var other = new ColumnRef(1, LaneType.DOUBLE);
      MathFinish f = (MathFinish) finish;
      assertThrows(RuntimeException.class,
          () -> new MathFinish(fn, f.rare(), f.vector(), X, other));
      assertThrows(RuntimeException.class,
          () -> MathFinish.unary(MathFn.SQRT, f.rare(), f.vector(), X));
      // The binary finish's 128-level cap is pow's alone: a one-operand tree keeps the port cap.
      assertEquals(VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH,
          VarkaEmitBudget.chainDepthCap(portBase(), finish), fn.toString());
      // Rebuilding a node over its own children is the node, the operand still held twice.
      assertEquals(finish, VarkaVectorIR.withChildren(finish, VarkaVectorIR.childrenOf(finish)));
    }
  }

  @Test
  @DisplayName("every method of the dispatched sinh kernel stays under the method byte budget "
      + "HotSpot compiles")
  void everyMethodFitsTheHugeMethodLimit() {
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    Built built = dispatched();
    byte[] bytes = VarkaEmitterFixtures.emit(List.of(built.root()), 1, built.lits().length,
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
  private static double allocatedPerRow(Built built, Shape shape, MathFn fn) {
    return allocatedPerRow(built, shape, fn, portBase());
  }

  private static double allocatedPerRow(Built built, Shape shape, MathFn fn,
      VarkaEmitOptions options) {
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
        List.of(built.root()), 1, built.lits().length, options));
    try (Arena arena = Arena.ofConfined()) {
      int rows = 1024;
      var rnd = new SplittableRandom(0x760cL);
      long[] xs = new long[rows];
      for (int i = 0; i < rows; i++) {
        xs[i] = fn == MathFn.EXP ? expDraw(shape, rnd) : shape.draw(rnd);
      }
      IntToLongFunction value = i -> xs[i];
      Col col = VarkaEmitterFixtures.makeLongInput(arena, rows, i -> false, value, false);
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, rows);
      VarkaFusedKernel kernel = loaded.kernel();
      long[] data = {col.data().address()};
      long[] validity = {col.validityAddress(rows)};
      int[] nulls = {col.nullCount()};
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
  @DisplayName("a warmed dispatched sinh kernel allocates nothing a batch, on ordinary rows and "
      + "on rows with a call")
  void allocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.SINH), "sinh's port is not exact here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    // The body's reduction is D2I then I2L at a known level 2, which allocates nothing at
    // -XX:UseAVX=2 (its D2L boxed there: 56 bytes a row of the dispatched body, 112 of the
    // blended port). A test compiles at the unknown level when the matrix names none, where
    // the reduction is the D2L, so a host without AVX512DQ (the EPYC 7763 runners) would box it
    // here although a session there resolves level 2.
    assumeTrue(portBase().convertsFallBack() || !VarkaHostIsa.conversionsFallBack(),
        "an unknown level on a host with no D2L instruction: the D2L boxes");
    assumeTrue(!VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host()),
        "the compiler keeps the call where 64-bit masks fall back");
    for (Shape shape : new Shape[] {Shape.ORDINARY, Shape.ONE_IN_64, Shape.EVERY_ROW_SPECIAL}) {
      allocatedPerRow(dispatched(), shape, MathFn.SINH);
    }
  }

  @Test
  @DisplayName("a warmed cosh port kernel allocates nothing a batch (VARKA-761): the unreduced "
      + "small range casts nothing, and the exp's reduction takes the level's own form")
  void coshPortAllocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.COSH), "cosh's port is not exact here");
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    assumeTrue(!VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host()),
        "the compiler keeps the call where 64-bit masks fall back");
    // A session on a host without AVX512DQ resolves level 2, where D2L has its integer form;
    // a test's own level is unknown, so it names the level a session there would.
    VarkaEmitOptions options = VarkaHostIsa.conversionsFallBack()
        ? portBase().withUseAVX(2) : portBase();
    for (Shape shape : new Shape[] {Shape.ORDINARY, Shape.ONE_IN_64}) {
      allocatedPerRow(cosh(), shape, MathFn.COSH, options);
    }
  }
}
