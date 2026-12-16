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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.function.DoubleUnaryOperator;
import java.util.function.IntPredicate;
import java.util.function.IntToLongFunction;

import jdk.incubator.vector.DoubleVector;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.TableLookupForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.TableLookup;

/**
 * The vector ports of Intel's {@code sin} and {@code cos} (VARKA-774, part 774a2): the kernel
 * of {@link VarkaMathPort#sin} and {@link VarkaMathPort#cos}, emitted over one {@code DOUBLE}
 * column, against {@code Math.sin} and {@code Math.cos} and against {@link VarkaIntelSinCos}
 * (the scalar twin), bit for bit, over the probe set, the edges of the window, sampled classes
 * of input (the lanes of the finish among them) and null rows; three planted faults each fail
 * the comparison; no {@code D2L} is anywhere in the tree; every method stays under the byte
 * budget at each lane count and both lookup forms; and a warmed kernel allocates nothing.
 *
 * <p>The sampled volume is {@code varka.sincos.samples} inputs a class and function, 2^21 by
 * default. The suite is the first vector gate of the row and runs at the defaults and under
 * {@code isa=avx2} ({@code -XX:UseAVX=2}), where a {@code D2L} would box.
 */
@VarkaSuite(ownJvm = true, watchdogMinutes = 20)
public final class VarkaSinCosPortSuite {

  private static final int SAMPLES = Integer.getInteger("varka.sincos.samples", 1 << 21);

  private static final int BATCH = 1 << 12;

  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);

  /** A port's root with its literal table. */
  private record Built(VarkaVectorIR root, long[] lits) {}

  private static Built build(MathFn fn, VarkaIntelSinCosPort.Fault fault) {
    var table = new VarkaMathPort.Table();
    var port = new VarkaIntelSinCosPort(new VarkaMathPort(table));
    VarkaVectorIR root = fn == MathFn.SIN ? port.sin(X, fault) : port.cos(X, fault);
    return new Built(root, table.values());
  }

  private static Built build(MathFn fn) {
    return build(fn, VarkaIntelSinCosPort.Fault.NONE);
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

  private static DoubleUnaryOperator math(MathFn fn) {
    return fn == MathFn.SIN ? Math::sin : Math::cos;
  }

  private static DoubleUnaryOperator twin(MathFn fn) {
    return fn == MathFn.SIN ? VarkaIntelSinCos::sin : VarkaIntelSinCos::cos;
  }

  private static String hex(long bits) {
    return String.format(Locale.ROOT, "%s (0x%016x)", Double.longBitsToDouble(bits), bits);
  }

  private static String isa() {
    return "conversionsFallBack=" + VarkaHostIsa.conversionsFallBack() + ", preferred "
        + DoubleVector.SPECIES_PREFERRED.length() + " double lanes";
  }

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

  /** An input class: the probe's, the window's, the finish's and the arms below the window. */
  private enum Shape {
    /** Every bit pattern, uniform: nearly all NaN, infinite or huge, so the finish's lanes. */
    ANY_BITS,
    /** Uniform over [-2, 2]: the first reductions, N from -64 to 64. */
    SMALL,
    /** Uniform over [-750, 750], the range row 587 draws. */
    MID,
    /** Uniform over the whole window [-90112, 90112): the largest N, about 917,000. */
    WINDOW,
    /** Log-uniform over 2^-252 to 2^17, both signs: every exponent of the window. */
    LOG_UNIFORM,
    /** Below 2^-252: the zero, subnormal and tiny arms. */
    TINY,
    /** Multiples and half-way points of pi/32 and their neighbours: the reduction's ties. */
    TIES,
    /** One row in 64 is past 90112, NaN or infinite, the rest uniform over [-100, 100]. */
    ONE_IN_64,
    /** Every row is past 90112, NaN or infinite: every lane takes the finish. */
    EVERY_ROW_SPECIAL;

    long draw(SplittableRandom rnd) {
      return switch (this) {
        case ANY_BITS -> rnd.nextLong();
        case SMALL -> Double.doubleToRawLongBits(rnd.nextDouble(-2.0, 2.0));
        case MID -> Double.doubleToRawLongBits(rnd.nextDouble(-750.0, 750.0));
        case WINDOW -> Double.doubleToRawLongBits(rnd.nextDouble(-90112.0, 90112.0));
        case LOG_UNIFORM -> Double.doubleToRawLongBits((rnd.nextBoolean() ? 1.0 : -1.0)
            * Math.scalb(1 + rnd.nextDouble(), rnd.nextInt(269) - 252));
        case TINY -> Double.doubleToRawLongBits(
            Math.scalb(rnd.nextDouble(-1.0, 1.0), -rnd.nextInt(253, 1075)));
        case TIES -> {
          int j = rnd.nextInt(-3000, 3000);
          double x = (j + (rnd.nextBoolean() ? 0.0 : 0.5)) * (Math.PI / 32);
          int steps = rnd.nextInt(-2, 3);
          long bits = Double.doubleToRawLongBits(x);
          yield bits + steps;
        }
        case ONE_IN_64 -> rnd.nextInt(64) == 0 ? special(rnd)
            : Double.doubleToRawLongBits(rnd.nextDouble(-100.0, 100.0));
        case EVERY_ROW_SPECIAL -> special(rnd);
      };
    }

    private static long special(SplittableRandom rnd) {
      return switch (rnd.nextInt(5)) {
        case 0 -> Double.doubleToRawLongBits(Double.POSITIVE_INFINITY);
        case 1 -> Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY);
        case 2 -> Double.doubleToRawLongBits(Double.NaN) | (rnd.nextLong() & 0x7_ffff_ffff_ffffL)
            | (rnd.nextBoolean() ? Long.MIN_VALUE : 0L);
        case 3 -> Double.doubleToRawLongBits(
            (rnd.nextBoolean() ? 1.0 : -1.0) * rnd.nextDouble(90112.0, 1e9));
        default -> Double.doubleToRawLongBits(
            (rnd.nextBoolean() ? 1.0 : -1.0) * rnd.nextDouble(1e9, Double.MAX_VALUE));
      };
    }
  }

  /** The words at the window's edges, the exponent-field edge of sin's tiny arms, 0 and NaN. */
  private static long[] boundaries() {
    var list = new ArrayList<Long>();
    long[] centers = {0x3030000000000000L, 0x40F6000000000000L, 0x0010000000000000L,
        0x0001000000000000L, 0x0000000000000001L, 0x000FFFFFFFFFFFFFL, 0x0000000000000000L,
        0x7FF0000000000000L, 0x4330000000000000L, 0x3FF0000000000000L};
    for (long c : centers) {
      for (long d = -3; d <= 3; d++) {
        list.add(c + d);
        list.add((c + d) | Long.MIN_VALUE);
      }
    }
    // The subnormal band between the top word's zero and its exponent field's end.
    for (int top = 0; top <= 0x10; top++) {
      list.add(((long) top << 48) + 12345);
      list.add(((long) top << 48) | 0x0000FFFFFFFFFFFFL);
    }
    list.add(0x7ff8000000000001L);
    list.add(0xfff8000000000001L);
    list.add(0x7ff0000000000001L);
    for (long b : VarkaMathProbe.sinCosInputs()) {
      list.add(b);
    }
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
   * The rows of {@code xs} where the kernel of {@code built} differs from {@code Math} (the
   * rows holding a null must come back null), the first few listed.
   */
  private static int mismatches(String where, MathFn fn, Built built, VarkaEmitOptions options,
      long[] xs, int nullEvery, List<String> firstFew) {
    long[] got = new long[xs.length];
    boolean[] valid = new boolean[xs.length];
    IntPredicate isNull = i -> nullEvery > 0 && i % nullEvery == 3;
    try (Kernel kernel = new Kernel(built, options)) {
      runAll(kernel, xs, got, isNull, valid);
    }
    DoubleUnaryOperator reference = math(fn);
    int bad = 0;
    for (int i = 0; i < xs.length; i++) {
      boolean ok;
      String why;
      if (isNull.test(i)) {
        ok = !valid[i];
        why = "a null row answered valid";
      } else {
        long want = Double.doubleToRawLongBits(reference.applyAsDouble(
            Double.longBitsToDouble(xs[i])));
        ok = valid[i] && got[i] == want;
        why = "Math " + hex(want) + ", kernel " + hex(got[i]);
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

  private static long[] draws(Shape shape, int count, long seed) {
    var rnd = new SplittableRandom(seed);
    long[] xs = new long[count];
    for (int i = 0; i < count; i++) {
      xs[i] = shape.draw(rnd);
    }
    return xs;
  }

  private static void assumePortRuns(MathFn fn) {
    assumeTrue(VarkaMathPort.answersSparksCall(fn), fn + "'s port is not Math's bits here");
    assumeTrue(VarkaMathPort.bakesCallLanes(portBase()), "no baked double lane count");
  }

  @Test
  @DisplayName("sin and cos kernels answer Math's bits on the probe set, the edges and every "
      + "sampled class")
  void answerMathBitForBit() {
    var firstFew = new ArrayList<String>();
    long inputs = 0;
    int bad = 0;
    for (MathFn fn : new MathFn[] {MathFn.SIN, MathFn.COS}) {
      assumePortRuns(fn);
      Built built = build(fn);
      bad += mismatches("probe set and edges", fn, built, portBase(), boundaries(), 0,
          firstFew);
      inputs += boundaries().length;
      for (Shape shape : Shape.values()) {
        long[] xs = draws(shape, SAMPLES, 0x774a2L + shape.ordinal());
        bad += mismatches(shape.name(), fn, built, portBase(), xs, 0, firstFew);
        inputs += xs.length;
      }
    }
    System.out.println("VarkaSinCosPortSuite bit identity: " + inputs + " inputs, " + bad
        + " differ from Math (" + isa() + ")");
    assertEquals(0, bad, "mismatches: " + firstFew);
  }

  @Test
  @DisplayName("the scalar twin answers Math's bits on the same inputs, and the probe says yes")
  void twinAnswersMath() {
    assumeTrue(VarkaHostIsa.isX86(System.getProperty("os.arch")), "Math is not Intel's here");
    var firstFew = new ArrayList<String>();
    long inputs = 0;
    int bad = 0;
    for (MathFn fn : new MathFn[] {MathFn.SIN, MathFn.COS}) {
      assertTrue(VarkaIntelSinCos.probeSaysPort(fn), fn + ": the probe found a difference");
      DoubleUnaryOperator twin = twin(fn);
      DoubleUnaryOperator math = math(fn);
      for (Shape shape : Shape.values()) {
        for (long b : draws(shape, SAMPLES, 0x774a3L + shape.ordinal())) {
          double x = Double.longBitsToDouble(b);
          inputs++;
          long a = Double.doubleToRawLongBits(twin.applyAsDouble(x));
          long m = Double.doubleToRawLongBits(math.applyAsDouble(x));
          if (a != m) { // nan-compare: ok, raw bits
            bad++;
            if (firstFew.size() < 5) {
              firstFew.add(fn + "(" + hex(b) + ")");
            }
          }
        }
      }
    }
    System.out.println("VarkaSinCosPortSuite twin: " + inputs + " inputs, " + bad
        + " differ from Math");
    assertEquals(0, bad, "mismatches: " + firstFew);
  }

  @Test
  @DisplayName("sin and cos have a port only on an x86 JDK 25: never on Arm, where Math is "
      + "fused, nor on another JDK")
  void noPortOffX86() {
    for (MathFn fn : new MathFn[] {MathFn.SIN, MathFn.COS}) {
      assertFalse(VarkaMathPort.answersSparksCall(fn, 25, "aarch64"));
      assertFalse(VarkaMathPort.answersSparksCall(fn, 26, "amd64"));
      assertFalse(VarkaMathPort.answersSparksCall(fn, 24, "x86_64"));
      assertTrue(VarkaMathPort.finishesByCall(fn));
    }
  }

  @Test
  @DisplayName("null rows stay null and no lane reads the poison a null lane holds")
  void nullRowsStayNull() {
    var firstFew = new ArrayList<String>();
    int bad = 0;
    for (MathFn fn : new MathFn[] {MathFn.SIN, MathFn.COS}) {
      assumePortRuns(fn);
      for (Shape shape : new Shape[] {Shape.ONE_IN_64, Shape.WINDOW, Shape.TINY}) {
        bad += mismatches("nulls " + shape, fn, build(fn), portBase(),
            draws(shape, BATCH * 8, 0x774a4L), 5, firstFew);
      }
    }
    assertEquals(0, bad, "mismatches: " + firstFew);
  }

  @Test
  @DisplayName("each planted fault, a constant's last bit, a swapped compensated sum and a fused "
      + "multiply-add, makes the differential fail")
  void plantedFaultsAreCaught() {
    for (MathFn fn : new MathFn[] {MathFn.SIN, MathFn.COS}) {
      assumePortRuns(fn);
      for (var fault : VarkaIntelSinCosPort.Fault.values()) {
        if (fault == VarkaIntelSinCosPort.Fault.NONE) {
          continue;
        }
        var firstFew = new ArrayList<String>();
        int bad = 0;
        for (Shape shape : new Shape[] {Shape.SMALL, Shape.WINDOW, Shape.LOG_UNIFORM}) {
          bad += mismatches(shape.name(), fn, build(fn, fault), portBase(),
              draws(shape, 1 << 18, 0x774a5L), 0, firstFew);
        }
        assertTrue(bad > 0, fn + " with " + fault + " answered Math's bits on every input");
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // The shape
  // -------------------------------------------------------------------------------------------

  private static void walk(VarkaVectorIR node, java.util.function.Consumer<VarkaVectorIR> visit) {
    visit.accept(node);
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      walk(child, visit);
    }
  }

  @Test
  @DisplayName("the tree is a finish of the port body, has no D2L and four total lookups")
  void treeShape() {
    for (MathFn fn : new MathFn[] {MathFn.SIN, MathFn.COS}) {
      VarkaVectorIR root = build(fn).root();
      assertTrue(root instanceof MathFinish f && f.fn() == fn && f.left().equals(X),
          "not a finish of " + fn + ": " + root);
      var lookups = new java.util.HashSet<TableLookup>();
      var converts = new ArrayList<ConvertLane>();
      walk(root, n -> {
        if (n instanceof TableLookup t) {
          lookups.add(t);
        } else if (n instanceof ConvertLane c) {
          converts.add(c);
        }
      });
      assertEquals(4, lookups.size(), fn + "'s distinct lookups");
      for (TableLookup t : lookups) {
        assertTrue(t.indexIsTotal(), fn + ": a lookup with a clamped index");
        assertEquals(64, t.table().size());
      }
      // The reduction's N is an int conversion; a D2L boxes below AVX512DQ (VARKA-760).
      assertFalse(converts.isEmpty());
      for (ConvertLane c : converts) {
        assertFalse(c.child().laneType() == LaneType.DOUBLE && c.target() == LaneType.LONG,
            fn + " converts a double to a long");
      }
      assertTrue(VarkaLoopEmitter.fitsBudgets(List.of(root), 1, portBase()),
          fn + " does not fit the budgets");
    }
  }

  @Test
  @DisplayName("every method of the kernels stays under the method byte budget at each lane "
      + "count, in both lookup forms")
  void everyMethodFitsTheHugeMethodLimit() {
    int widest = DoubleVector.SPECIES_MAX.length();
    for (MathFn fn : new MathFn[] {MathFn.SIN, MathFn.COS}) {
      Built built = build(fn);
      for (int lanes = 2; lanes <= widest; lanes *= 2) {
        for (TableLookupForm form : TableLookupForm.values()) {
          var options = portBase().withLanesOverride(lanes).withTableLookup(form);
          if (Lane.emitLanes(options, Lane.DOUBLE) == 0) {
            continue;
          }
          byte[] bytes = VarkaEmitterFixtures.emit(List.of(built.root()), 1, built.lits().length,
              options).bytes();
          var largest = VarkaEmittedClass.measure(bytes).largestMethod();
          System.out.println("VarkaSinCosPortSuite size: " + fn + " " + lanes + " lanes " + form
              + ": " + largest.getKey() + " " + largest.getValue() + " bytes, class "
              + bytes.length + " bytes");
          assertTrue(largest.getValue() < VarkaEmitBudget.HUGE_METHOD_LIMIT,
              fn + " " + lanes + " lanes " + form + ": " + largest.getKey() + " is "
                  + largest.getValue() + " bytes");
        }
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // No allocation
  // -------------------------------------------------------------------------------------------

  /** The bytes a warmed kernel allocates a row over {@code shape}. */
  private static double allocatedPerRow(MathFn fn, Shape shape) {
    Built built = build(fn);
    var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
        List.of(built.root()), 1, built.lits().length, portBase()));
    try (Arena arena = Arena.ofConfined()) {
      int rows = 1024;
      long[] xs = draws(shape, rows, 0x774a6L);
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
      double perRow = (double) allocated / (rows * batches);
      System.out.println("VarkaSinCosPortSuite allocation: " + fn + " " + shape + ": "
          + allocated + " bytes over " + batches + " batches of " + rows + " rows, " + perRow
          + " a row (" + isa() + ")");
      assertTrue(!VarkaAllocationSampler.suspect(allocated, rows * batches),
          fn + " " + shape + ": " + allocated + " bytes over " + batches + " batches, "
              + perRow + " a row");
      return perRow;
    } finally {
      loaded.loader().release();
    }
  }

  @Test
  @DisplayName("a warmed sin or cos kernel allocates nothing a batch, on rows of the window and "
      + "on rows with a call")
  void allocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    assumeTrue(!VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host()),
        "the compiler keeps the call where 64-bit masks fall back");
    for (MathFn fn : new MathFn[] {MathFn.SIN, MathFn.COS}) {
      assumePortRuns(fn);
      for (Shape shape : new Shape[] {Shape.WINDOW, Shape.ONE_IN_64, Shape.EVERY_ROW_SPECIAL}) {
        allocatedPerRow(fn, shape);
      }
    }
  }
}
