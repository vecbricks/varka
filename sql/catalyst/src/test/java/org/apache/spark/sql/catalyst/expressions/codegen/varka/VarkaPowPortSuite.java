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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.SplittableRandom;
import java.util.function.IntPredicate;

import io.github.vecbricks.vfdlibm.VFdlibm;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.VectorSpecies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * {@code pow}'s port ({@code VARKA-358.md} 12), emitted as a kernel over two {@code DOUBLE}
 * columns, against {@code StrictMath.pow} (Spark's call) and {@code VFdlibm.pow}, bit for bit. A
 * lane of two NaNs with different payloads passes by {@link VarkaSameAnswer}'s rule for the
 * call's node, as {@code VarkaMathExactSuite} applies it.
 */
@VarkaSuite(ownJvm = true)
public final class VarkaPowPortSuite {

  private static final int SAMPLES = Integer.getInteger("varka.math.samples", 1 << 24);

  private static final int BATCH = 1 << 14;

  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);

  private static final ColumnRef Y = new ColumnRef(1, LaneType.DOUBLE);

  /** The call's node: the row the two-NaN rule reads Spark's answer at. */
  private static final VarkaVectorIR CALL = new MathBinary(MathFn.POW, X, Y);

  private static final VectorSpecies<Double> SPECIES = DoubleVector.SPECIES_PREFERRED;

  /** A port's root with its literal table. */
  private record Built(VarkaVectorIR root, long[] lits) {}

  private static Built build(VarkaMathPort.Fault fault) {
    var table = new VarkaMathPort.Table();
    VarkaVectorIR root = new VarkaMathPort(table).pow(X, Y, fault);
    return new Built(root, table.values());
  }

  private static Built build() {
    return build(VarkaMathPort.Fault.NONE);
  }

  /**
   * The matrix's configuration with what the port needs put back: its size (the arms that cap
   * the depth, the ops or the bytes decline it by design, and {@code cse} off expands it), and a
   * baked lane count, which {@code MathFinish} unrolls its calls over. The arms that unbake the
   * count, {@code validityByWidth} off and a {@code lanesOverride} with no species or validity
   * helpers (16 longs), are not run as such here: the port is built only where the count is
   * baked, which the compiler's gate (358f3) must decide.
   */
  private static VarkaEmitOptions portBase() {
    var base = VarkaMatrixRuns.BASE.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
        .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
        .withCse(true).withValidityByWidth(true);
    return Lane.emitLanes(base, Lane.LONG) == 0 ? base.withLanesOverride(0) : base;
  }

  private static String hex(double v) {
    return String.format(Locale.ROOT, "%s (0x%016x)", v, Double.doubleToRawLongBits(v));
  }

  private static boolean valid(Output out, int i) {
    return (out.validity().get(ValueLayout.JAVA_BYTE, i / 8) & (1 << (i % 8))) != 0;
  }

  // -------------------------------------------------------------------------------------------
  // Running a kernel
  // -------------------------------------------------------------------------------------------

  /** A kernel over the columns {@code X} and {@code Y}, loaded once and run batch by batch. */
  private static final class Kernel implements AutoCloseable {
    private final VarkaEmitterFixtures.Loaded loaded;
    private final long[] lits;

    Kernel(Built built, VarkaEmitOptions options) {
      this.loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(
          List.of(built.root()), 2, built.lits().length, options));
      this.lits = built.lits();
    }

    /** Runs one batch; the output's bits and validity land in {@code out}. */
    void run(Col x, Col y, Output out, int length) {
      VarkaFusedKernel kernel = loaded.kernel();
      int status = kernel.run(new long[] {x.data().address(), y.data().address()},
          new long[] {x.validityAddress(length), y.validityAddress(length)},
          new int[] {x.nullCount(), y.nullCount()}, new long[] {out.data().address()},
          new long[] {out.validity().address()}, new int[0], lits, length,
          VarkaEmitterTestSupport.scratch(kernel, length));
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
  // The oracles
  // -------------------------------------------------------------------------------------------

  private static final String[] ORACLES = {"StrictMath", "VFdlibm"};

  /** The pairs' references as raw bits: {@code StrictMath.pow}'s and {@code VFdlibm.pow}'s. */
  private static long[][] references(long[] xs, long[] ys, int length) {
    long[] strict = new long[length];
    long[] library = new long[length];
    double[] inX = new double[SPECIES.length()];
    double[] inY = new double[SPECIES.length()];
    double[] out = new double[SPECIES.length()];
    for (int base = 0; base < length; base += inX.length) {
      for (int j = 0; j < inX.length; j++) {
        boolean live = base + j < length;
        inX[j] = live ? Double.longBitsToDouble(xs[base + j]) : 1.5;
        inY[j] = live ? Double.longBitsToDouble(ys[base + j]) : 2.5;
      }
      VFdlibm.pow(DoubleVector.fromArray(SPECIES, inX, 0), DoubleVector.fromArray(SPECIES, inY, 0))
          .intoArray(out, 0);
      for (int j = 0; j < inX.length && base + j < length; j++) {
        strict[base + j] = Double.doubleToRawLongBits(StrictMath.pow(inX[j], inY[j]));
        library[base + j] = Double.doubleToRawLongBits(out[j]);
      }
    }
    return new long[][] {strict, library};
  }

  /**
   * Whether {@code got} is {@code want} for the pair: the same bits, or two NaNs where
   * {@link VarkaSameAnswer}'s row level leaves the payload open.
   */
  private static boolean same(long x, long y, long want, long got) {
    if (want == got) {
      return true;
    }
    var row = new VarkaSameAnswer.IrRow() {
      @Override public OptionalLong value(VarkaVectorIR node) {
        return node.equals(CALL) ? OptionalLong.of(want)
            : node.equals(X) ? OptionalLong.of(x)
            : node.equals(Y) ? OptionalLong.of(y)
            : OptionalLong.empty();
      }

      @Override public boolean holds(VarkaVectorIR.Cond cond) {
        return false;
      }
    };
    return VarkaSameAnswer.sameAnswer(CALL, want, got, row);
  }

  /** Adds a line per oracle {@code got} differs from at row {@code i}, up to ten in all. */
  private static void compare(String where, long x, long y, long got, long[][] refs, int i,
      List<String> failures) {
    for (int o = 0; o < refs.length; o++) {
      if (!same(x, y, refs[o][i], got) && failures.size() < 10) {
        failures.add(where + ": pow(" + hex(Double.longBitsToDouble(x)) + ", "
            + hex(Double.longBitsToDouble(y)) + ") " + ORACLES[o] + " "
            + hex(Double.longBitsToDouble(refs[o][i])) + ", kernel "
            + hex(Double.longBitsToDouble(got)));
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // The constants
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("pow's constants are the doubles and words e_pow.c's comments give")
  void constantsMatchTheirWords() {
    Map<Double, Long> words = new HashMap<>();
    words.put(VarkaMathPort.DP_H1, 0x3FE2B803_40000000L);
    words.put(VarkaMathPort.DP_L1, 0x3E4CFDEB_43CFD006L);
    words.put(VarkaMathPort.POW_L1, 0x3FE33333_33333303L);
    words.put(VarkaMathPort.POW_L2, 0x3FDB6DB6_DB6FABFFL);
    words.put(VarkaMathPort.POW_L3, 0x3FD55555_518F264DL);
    words.put(VarkaMathPort.POW_L4, 0x3FD17460_A91D4101L);
    words.put(VarkaMathPort.POW_L5, 0x3FCD864A_93C9DB65L);
    words.put(VarkaMathPort.POW_L6, 0x3FCA7E28_4A454EEFL);
    words.put(VarkaMathPort.POW_LG2, 0x3FE62E42_FEFA39EFL);
    words.put(VarkaMathPort.POW_LG2_H, 0x3FE62E43_00000000L);
    words.put(VarkaMathPort.POW_LG2_L, 0xBE205C61_0CA86C39L);
    words.put(VarkaMathPort.CP, 0x3FEEC709_DC3A03FDL);
    words.put(VarkaMathPort.CP_H, 0x3FEEC709_E0000000L);
    words.put(VarkaMathPort.CP_L, 0xBE3E2FE0_145B01F5L);
    for (var e : words.entrySet()) {
      assertEquals(e.getValue(), Double.doubleToRawLongBits(e.getKey()), hex(e.getKey()));
    }
    assertEquals(1.5, VarkaMathPort.BP1);
    // The words the guard and the thresholds compare with.
    assertEquals(VarkaMathPort.HY_HUGE, (int) (Double.doubleToRawLongBits(0x1p31) >>> 32));
    assertEquals(VarkaMathPort.OVERFLOW_WORD, Double.doubleToRawLongBits(1024.0) >>> 32);
    assertEquals(VarkaMathPort.UNDERFLOW_WORD, Double.doubleToRawLongBits(1075.0) >>> 32);
    assertEquals(VarkaMathPort.HALF_WORD, Double.doubleToRawLongBits(0.5) >>> 32);
    assertEquals(Double.doubleToRawLongBits(1.0), VarkaMathPort.X_ONE_BITS);
    assertEquals(List.of(1.0, -1.0, 2.0, 0.5), java.util.Arrays.stream(VarkaMathPort.Y_SPECIAL_BITS)
        .mapToObj(Double::longBitsToDouble).toList());
    assertEquals(Double.doubleToRawLongBits(Double.MIN_NORMAL), VarkaMathPort.COMMON_LO);
    assertEquals(Double.doubleToRawLongBits(Double.POSITIVE_INFINITY), VarkaMathPort.COMMON_HI);
  }

  // -------------------------------------------------------------------------------------------
  // The sampled differential
  // -------------------------------------------------------------------------------------------

  /**
   * Draw {@code d}'s pair: uniform bit pairs; the baseline's ({@code x} in {@code [1e-6, 1e6)},
   * {@code y} in {@code [-10, 10)}); {@code VarkaMathExactSuite}'s hard pairs; and a negative
   * {@code x} beside integer and half-integer {@code y}.
   */
  private static double[] draw(int d, SplittableRandom rnd) {
    return switch (d) {
      case 0 -> new double[] {Double.longBitsToDouble(rnd.nextLong()),
          Double.longBitsToDouble(rnd.nextLong())};
      case 1 -> new double[] {rnd.nextDouble(1e-6, 1e6), rnd.nextDouble(-10.0, 10.0)};
      case 2 -> powDraw(rnd);
      case 3 -> new double[] {-rnd.nextDouble(0.0, 10.0),
          rnd.nextInt(-20, 21) + (rnd.nextBoolean() ? 0.0 : 0.5)};
      default -> throw new IllegalArgumentException("draw " + d);
    };
  }

  private static double[] powDraw(SplittableRandom rnd) {
    double sign = rnd.nextBoolean() ? 1.0 : -1.0;
    return switch (rnd.nextInt(4)) {
      case 0 -> new double[] {1.0 + sign * Math.scalb(rnd.nextDouble(), -20 - rnd.nextInt(33)),
          (rnd.nextBoolean() ? 1.0 : -1.0) * Math.scalb(1.0 + rnd.nextDouble(),
              31 + rnd.nextInt(30))};
      case 1 -> new double[] {-rnd.nextDouble(0.0, 1e3), rnd.nextInt(-64, 65)};
      case 2 -> new double[] {-rnd.nextDouble(0.0, 1e3), rnd.nextDouble(-64.0, 64.0)};
      default -> new double[] {Double.longBitsToDouble(rnd.nextLong()), rnd.nextInt(-1100, 1100)};
    };
  }

  /** The kernel's mismatches over {@code samples} pairs of the four draws, the first few listed. */
  private static long sampledMismatches(Built built, int samples, List<String> firstFew) {
    long mismatches = 0;
    var rnd = new SplittableRandom(0x358fL);
    try (Kernel k = new Kernel(built, portBase()); Arena arena = Arena.ofConfined()) {
      long[] xs = new long[BATCH];
      long[] ys = new long[BATCH];
      Col x = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> 0L, false);
      Col y = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> 0L, false);
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, BATCH);
      int perDraw = Math.max(1, samples / 4 / BATCH);
      for (int d = 0; d < 4; d++) {
        for (int b = 0; b < perDraw; b++) {
          for (int i = 0; i < BATCH; i++) {
            double[] pair = draw(d, rnd);
            xs[i] = Double.doubleToRawLongBits(pair[0]);
            ys[i] = Double.doubleToRawLongBits(pair[1]);
            x.data().set(ValueLayout.JAVA_LONG, i * 8L, xs[i]);
            y.data().set(ValueLayout.JAVA_LONG, i * 8L, ys[i]);
          }
          k.run(x, y, out, BATCH);
          long[][] refs = references(xs, ys, BATCH);
          for (int i = 0; i < BATCH; i++) {
            var lines = new ArrayList<String>();
            compare("draw " + d, xs[i], ys[i], out.data().get(ValueLayout.JAVA_LONG, i * 8L),
                refs, i, lines);
            if (!lines.isEmpty()) {
              mismatches++;
              if (firstFew.size() < 5) {
                firstFew.add(lines.get(0));
              }
            }
          }
        }
      }
    }
    return mismatches;
  }

  @Test
  @DisplayName("the pow port's kernel answers StrictMath's and vfdlibm's bits on every sampled "
      + "pair")
  void sampledDifferential() {
    var firstFew = new ArrayList<String>();
    long n = sampledMismatches(build(), SAMPLES, firstFew);
    assertEquals(0L, n, "pow: " + n + " mismatches, " + firstFew);
  }

  // -------------------------------------------------------------------------------------------
  // The fixed vectors
  // -------------------------------------------------------------------------------------------

  /** A pair list: parallel arrays of raw bits. */
  private record Pairs(long[] xs, long[] ys) {
    int size() {
      return xs.length;
    }
  }

  private static final long[] NAN_PATTERNS = {0x7ff8000000000000L, 0xfff8000000000000L,
      0x7ff8000000000001L, 0xfff800000000beefL, 0x7ff0000000000001L, 0xfff0000000000001L,
      0x7fffffffffffffffL, 0xffffffffffffffffL};

  /** {@code b} and its {@code span} neighbours each way, in both signs. */
  private static void neighbours(List<Long> out, long b, int span) {
    for (long signed : new long[] {b, b ^ Long.MIN_VALUE}) {
      for (int k = -span; k <= span; k++) {
        out.add(signed + k);
      }
    }
  }

  /**
   * The x values: the nine words {@code 0x00100000}, {@code 0x3fefffff}, {@code 0x3ff00000},
   * {@code 0x3ff3988e}, {@code 0x3ff3988f}, {@code 0x3ffbb679}, {@code 0x3ffbb67a},
   * {@code 0x40000000} and {@code 0x7fefffff}, each with low words 0 and {@code 0xffffffff} and
   * 16 neighbours either way in both signs, with the zeros, subnormals, infinities and NaNs.
   */
  private static long[] baseValues() {
    var all = new ArrayList<Long>();
    for (long hi : new long[] {0x00100000L, 0x3fefffffL, 0x3ff00000L, 0x3ff3988eL, 0x3ff3988fL,
        0x3ffbb679L, 0x3ffbb67aL, 0x40000000L, 0x7fefffffL}) {
      neighbours(all, hi << 32, 16);
      neighbours(all, (hi << 32) | 0xffffffffL, 16);
    }
    for (double v : new double[] {0.0, Double.MIN_VALUE, 0x1p-1060, Double.MIN_NORMAL / 2,
        Double.POSITIVE_INFINITY, 0.5, 1.5, 3.0, 10.0}) {
      neighbours(all, Double.doubleToRawLongBits(v), 2);
    }
    for (long nan : NAN_PATTERNS) {
      all.add(nan);
    }
    return all.stream().mapToLong(Long::longValue).toArray();
  }

  /** The y values the cross runs: the C's special exponents, the weak branch's edges and NaNs. */
  private static long[] exponentValues() {
    var all = new ArrayList<Long>();
    for (double v : new double[] {0.0, 1.0, 2.0, 0.5, 3.0, 3.5, 0x1p31, 0x1p64,
        Double.POSITIVE_INFINITY}) {
      long b = Double.doubleToRawLongBits(v);
      if (v == 0.0 || v == 1.0 || v == 2.0 || v == 0.5 || v == 3.0 || v == 3.5) {
        all.add(b);
        all.add(b ^ Long.MIN_VALUE);
      } else {
        neighbours(all, b, 1);
      }
    }
    all.add(NAN_PATTERNS[0]);
    all.add(NAN_PATTERNS[3]);
    return all.stream().mapToLong(Long::longValue).toArray();
  }

  /**
   * The cross of the x and y values, and the pairs aimed at the thresholds of lines 266, 272 and
   * 306: {@code x = 2} with {@code y} at 1024, -1075 and -1022.5 and 16 neighbours of each
   * either way, and the same {@code z} reached through {@code y = z / log2(x)} for other
   * {@code x}.
   */
  private static Pairs fixedPairs() {
    var xs = new ArrayList<Long>();
    var ys = new ArrayList<Long>();
    long[] xv = baseValues();
    long[] yv = exponentValues();
    for (long x : xv) {
      for (long y : yv) {
        xs.add(x);
        ys.add(y);
      }
    }
    double[] zs = {1024.0, -1075.0, -1022.5, 1023.5, -1074.5, -1022.0};
    for (double base : new double[] {2.0, 3.0, 10.0, 1.5, 0.1, 0.5}) {
      for (double z : zs) {
        double y = z / (Math.log(base) / Math.log(2.0));
        var near = new ArrayList<Long>();
        for (int k = -16; k <= 16; k++) {
          near.add(Double.doubleToRawLongBits(y) + k);
        }
        for (long yb : near) {
          xs.add(Double.doubleToRawLongBits(base));
          ys.add(yb);
        }
      }
    }
    return new Pairs(xs.stream().mapToLong(Long::longValue).toArray(),
        ys.stream().mapToLong(Long::longValue).toArray());
  }

  private static final List<IntPredicate> NULL_PATTERNS = List.of(
      i -> false, i -> i % 5 == 0, i -> i % 2 == 1, i -> true);

  @Test
  @DisplayName("the pow port's kernel answers the oracles' bits on its fixed vectors, over nulls, "
      + "lengths, three widths")
  void fixedVectors() {
    Pairs pairs = fixedPairs();
    long[][] refs = references(pairs.xs(), pairs.ys(), pairs.size());
    var failures = new ArrayList<String>();
    for (int lanes : new int[] {2, 4, 8}) {
      VarkaEmitOptions options = portBase().withLanesOverride(lanes);
      try (Kernel k = new Kernel(build(), options)) {
        for (int length : new int[] {1, 7, 33, pairs.size()}) {
          for (int p = 0; p < NULL_PATTERNS.size(); p++) {
            IntPredicate xNull = NULL_PATTERNS.get(p);
            IntPredicate yNull = NULL_PATTERNS.get((p + 1) % NULL_PATTERNS.size());
            try (Arena arena = Arena.ofConfined()) {
              Col x = VarkaEmitterFixtures.makeLongInput(arena, length, xNull,
                  i -> pairs.xs()[i], true);
              Col y = VarkaEmitterFixtures.makeLongInput(arena, length, yNull,
                  i -> pairs.ys()[i], true);
              Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
              k.run(x, y, out, length);
              for (int i = 0; i < length && failures.size() < 10; i++) {
                String where = "lanes " + lanes + ", length " + length + ", pattern " + p
                    + ", row " + i;
                boolean isNull = xNull.test(i) || yNull.test(i);
                if (valid(out, i) == isNull) {
                  failures.add(where + ": validity " + valid(out, i));
                } else if (!isNull) {
                  compare(where, pairs.xs()[i], pairs.ys()[i],
                      out.data().get(ValueLayout.JAVA_LONG, i * 8L), refs, i, failures);
                }
              }
            }
          }
        }
      }
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("every subset of a vector's lanes guarded, beside common lanes, answers "
      + "StrictMath.pow")
  void everySubsetOfLanesRare() {
    double[][] guarded = {{-2.0, 3.0}, {0.0, 2.5}, {2.0, 2.0}};
    double[] common = {1.5, 3.25};
    var failures = new ArrayList<String>();
    for (int lanes : new int[] {4, 8}) {
      try (Kernel k = new Kernel(build(), portBase().withLanesOverride(lanes));
           Arena arena = Arena.ofConfined()) {
        int length = 3 * lanes;
        for (double[] rare : guarded) {
          for (int mask = 0; mask < 1 << lanes; mask++) {
            long[] xs = new long[length];
            long[] ys = new long[length];
            for (int i = 0; i < length; i++) {
              double[] pair = (mask >> (i % lanes) & 1) != 0 ? rare : common;
              xs[i] = Double.doubleToRawLongBits(pair[0]);
              ys[i] = Double.doubleToRawLongBits(pair[1]);
            }
            Col x = VarkaEmitterFixtures.makeLongInput(arena, length, i -> false,
                i -> xs[i], false);
            Col y = VarkaEmitterFixtures.makeLongInput(arena, length, i -> false,
                i -> ys[i], false);
            Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
            k.run(x, y, out, length);
            for (int i = 0; i < length && failures.size() < 10; i++) {
              long want = Double.doubleToRawLongBits(StrictMath.pow(
                  Double.longBitsToDouble(xs[i]), Double.longBitsToDouble(ys[i])));
              long got = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
              if (!valid(out, i) || !same(xs[i], ys[i], want, got)) {
                failures.add("lanes " + lanes + ", mask " + mask + ", row " + i + ": pow("
                    + Double.longBitsToDouble(xs[i]) + ", " + Double.longBitsToDouble(ys[i])
                    + ") want " + hex(Double.longBitsToDouble(want)) + ", got "
                    + hex(Double.longBitsToDouble(got)));
              }
            }
          }
        }
      }
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("a tree that holds the pow port takes the cap of 128, which no other port's does")
  void powTakesItsOwnCap() {
    var defaults = VarkaEmitOptions.DEFAULTS;
    VarkaVectorIR root = build().root();
    assertEquals(VarkaEmitBudget.POW_PORT_MAX_CHAIN_DEPTH,
        VarkaEmitBudget.chainDepthCap(defaults, root));
    assertEquals(16, VarkaEmitBudget.chainDepthCap(defaults.withMaxChainDepth(16), root));
    assertEquals(VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH, VarkaEmitBudget.chainDepthCap(defaults,
        new VarkaMathPort(new VarkaMathPort.Table()).exp(X)));
    // The budgets' mirror needs a baked lane count, which portBase pins.
    assertTrue(VarkaLoopEmitter.fitsBudgets(List.of(root), 2, portBase()));
    assertFalse(VarkaLoopEmitter.fitsBudgets(List.of(root), 2,
        portBase().withMaxChainDepth(64)));
  }

  // -------------------------------------------------------------------------------------------
  // Depth, cap and budgets
  // -------------------------------------------------------------------------------------------

  private static int depth(VarkaVectorIR node, Map<VarkaVectorIR, Integer> memo) {
    Integer known = memo.get(node);
    if (known != null) {
      return known;
    }
    int max = -1;
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      max = Math.max(max, depth(child, memo));
    }
    int d = max + 1;
    memo.put(node, d);
    return d;
  }

  @Test
  @DisplayName("the pow port is deeper than the port cap and fits its own, 128, with its "
      + "bytes under the budget")
  void depthIsWithinThePowCap() {
    Built built = build();
    VarkaVectorIR root = built.root();
    int d = depth(root, new HashMap<>());
    assertTrue(d > VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH
        && d <= VarkaEmitBudget.POW_PORT_MAX_CHAIN_DEPTH, "the pow port's depth is " + d);
    var emitted = VarkaEmitterFixtures.emit(List.of(root), 2, built.lits().length, portBase());
    int largest = VarkaEmittedClass.measure(emitted.bytes()).codeLength().values().stream()
        .mapToInt(Integer::intValue).max().orElseThrow();
    assertTrue(largest < portBase().methodByteBudget(),
        "height " + d + ", largest method " + largest + " bytes");
  }

  @Test
  @DisplayName("the pow port stops at its cap, 128 levels, which the emitter names")
  void powStopsAtItsCap() {
    var table = new VarkaMathPort.Table();
    var port = new VarkaMathPort(table);
    VarkaVectorIR root = port.pow(X, Y);
    int d = depth(root, new HashMap<>());
    int added = 0;
    var options = portBase();
    // Add one level at a time until the compiler's mirror declines: the stop is the cap.
    boolean declined = false;
    for (int i = 0; i <= 2 * VarkaEmitBudget.POW_PORT_MAX_CHAIN_DEPTH && !declined; i++) {
      VarkaVectorIR next = VarkaMathPort.add(root, port.lit(1.0));
      declined = !VarkaLoopEmitter.fitsBudgets(List.of(next), 2, options);
      if (!declined) {
        root = next;
        added++;
      }
    }
    assertTrue(declined, "the compiler's mirror never declined");
    assertEquals(VarkaEmitBudget.POW_PORT_MAX_CHAIN_DEPTH, d + added);
    var admitted = VarkaEmitterFixtures.emit(List.of(root), 2, table.values().length, options);
    int largest = VarkaEmittedClass.measure(admitted.bytes()).codeLength().values().stream()
        .mapToInt(Integer::intValue).max().orElseThrow();
    assertTrue(largest < options.methodByteBudget(),
        "128 levels, largest method " + largest + " bytes");
    VarkaVectorIR over = VarkaMathPort.add(root, port.lit(1.0));
    var e = assertThrows(IllegalArgumentException.class,
        () -> VarkaEmitterFixtures.emit(List.of(over), 2, table.values().length, options));
    assertTrue(e.getMessage().contains("MAX_CHAIN_DEPTH="
        + VarkaEmitBudget.POW_PORT_MAX_CHAIN_DEPTH), e.getMessage());
  }

  @Test
  @DisplayName("the pow port is declined, with the op cap's name, in the form without a byte "
      + "budget")
  void declinedWithoutAByteBudget() {
    var options = portBase().withMethodByteBudget(0);
    var built = build();
    assertFalse(VarkaLoopEmitter.fitsBudgets(List.of(built.root()), 2, options));
    var e = assertThrows(IllegalArgumentException.class, () -> VarkaEmitterFixtures.emit(
        List.of(built.root()), 2, built.lits().length, options));
    assertTrue(e.getMessage().contains("MAX_FUSED_NODES="
        + VarkaEmitBudget.MAX_FUSED_NODES), e.getMessage());
  }

  // -------------------------------------------------------------------------------------------
  // The reference evaluator
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("the reference evaluator answers StrictMath.pow's bits on the pow port's tree, "
      + "rare lanes included")
  void referenceEvaluatesThePort() {
    Built built = build();
    var rnd = new SplittableRandom(0x358fL);
    var failures = new ArrayList<String>();
    Pairs fixed = fixedPairs();
    // The four draws, then every 17th fixed pair: 17 is coprime with the cross's 32-value y
    // block and with the 33-value threshold runs, so every y value is sampled, rare ones too.
    for (int i = 0; i < 4096 + fixed.size() / 17 && failures.size() < 10; i++) {
      double[] pair = i < 4096 ? draw(i % 4, rnd)
          : new double[] {Double.longBitsToDouble(fixed.xs()[(i - 4096) * 17]),
              Double.longBitsToDouble(fixed.ys()[(i - 4096) * 17])};
      long x = Double.doubleToRawLongBits(pair[0]);
      long y = Double.doubleToRawLongBits(pair[1]);
      var got = VarkaReference.mixedValue(built.root(), new long[] {x, y},
          new boolean[] {false, false}, new int[0], built.lits());
      long want = Double.doubleToRawLongBits(StrictMath.pow(pair[0], pair[1]));
      if (got.isEmpty() || !same(x, y, want, got.getAsLong())) {
        failures.add("pow(" + hex(pair[0]) + ", " + hex(pair[1]) + "): want "
            + hex(Double.longBitsToDouble(want)) + ", reference "
            + (got.isEmpty() ? "empty" : hex(Double.longBitsToDouble(got.getAsLong()))));
      }
    }
    assertEquals(List.of(), failures);
    for (boolean[] nulls : new boolean[][] {{true, false}, {false, true}, {true, true}}) {
      var none = VarkaReference.mixedValue(built.root(),
          new long[] {Double.doubleToRawLongBits(2.0), Double.doubleToRawLongBits(3.0)}, nulls,
          new int[0], built.lits());
      assertTrue(none.isEmpty(), "pow of a null is null, not " + none);
    }
  }

  // -------------------------------------------------------------------------------------------
  // The planted faults
  // -------------------------------------------------------------------------------------------

  /** The fixed pairs' mismatches with {@code StrictMath.pow}, then the sampled draws'. */
  private static long faultMismatches(VarkaMathPort.Fault fault) {
    Pairs pairs = fixedPairs();
    long[][] refs = references(pairs.xs(), pairs.ys(), pairs.size());
    long n = 0;
    try (Kernel k = new Kernel(build(fault), portBase()); Arena arena = Arena.ofConfined()) {
      Col x = VarkaEmitterFixtures.makeLongInput(arena, pairs.size(), i -> false,
          i -> pairs.xs()[i], false);
      Col y = VarkaEmitterFixtures.makeLongInput(arena, pairs.size(), i -> false,
          i -> pairs.ys()[i], false);
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, pairs.size());
      k.run(x, y, out, pairs.size());
      for (int i = 0; i < pairs.size(); i++) {
        if (!same(pairs.xs()[i], pairs.ys()[i], refs[0][i],
            out.data().get(ValueLayout.JAVA_LONG, i * 8L))) {
          n++;
        }
      }
    }
    return n + sampledMismatches(build(fault), Math.min(SAMPLES, 1 << 21), new ArrayList<>());
  }

  @Test
  @DisplayName("each of vfdlibm's three planted faults, built into the pow port, fails the "
      + "differential")
  void plantedFaultsAreCaught() {
    for (var fault : List.of(VarkaMathPort.Fault.DROP_CORRECTION,
        VarkaMathPort.Fault.GUARD_ADMITS_NEGATIVE_X, VarkaMathPort.Fault.GUARD_MISSES_SUBNORMAL)) {
      long n = faultMismatches(fault);
      assertTrue(n > 0, "pow: " + fault + " went unseen");
    }
  }

  // -------------------------------------------------------------------------------------------
  // The gate
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("pow's port is Spark's bits on JDK 25 on every architecture, and on no other JDK")
  void answersSparksCallForPow() {
    // Planted JDKs and architectures only: no other test names a JDK number or an architecture.
    assertTrue(VarkaMathPort.answersSparksCall(MathFn.POW, 25, "amd64"), "pow on 25, amd64");
    assertTrue(VarkaMathPort.answersSparksCall(MathFn.POW, 25, "aarch64"), "pow on 25, aarch64");
    assertFalse(VarkaMathPort.answersSparksCall(MathFn.POW, 26, "amd64"), "pow on 26, amd64");
    assertFalse(VarkaMathPort.answersSparksCall(MathFn.POW, 21, "aarch64"), "pow on 21, aarch64");
  }

  // -------------------------------------------------------------------------------------------
  // The literal rule
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("a literal on which the guard finishes every lane is known, and one on which it "
      + "does not is not")
  void literalsTheGuardAlwaysFinishes() {
    for (double y : new double[] {0.0, -0.0, 1.0, -1.0, 2.0, 0.5, 0x1.00001p31,
        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN}) {
      assertTrue(VarkaMathPort.powFinishesEveryLane(null, y), "y " + y);
      assertTrue(VarkaMathPort.powFinishesEveryLane(3.0, y), "y " + y + " beside x 3");
    }
    for (double x : new double[] {-1.0, 0.0, 1.0, Double.MIN_VALUE, Double.POSITIVE_INFINITY}) {
      assertTrue(VarkaMathPort.powFinishesEveryLane(x, null), "x " + x);
      assertTrue(VarkaMathPort.powFinishesEveryLane(x, 3.0), "x " + x + " beside y 3");
    }
    assertFalse(VarkaMathPort.powFinishesEveryLane(null, 3.0));
    assertFalse(VarkaMathPort.powFinishesEveryLane(2.0, null));
    assertFalse(VarkaMathPort.powFinishesEveryLane(null, -2.0));
    assertFalse(VarkaMathPort.powFinishesEveryLane(2.0, 3.0));
    assertFalse(VarkaMathPort.powFinishesEveryLane(null, null));
  }
}
