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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.BiFunction;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;
import java.util.function.IntPredicate;
import java.util.function.LongBinaryOperator;
import java.util.function.UnaryOperator;

import io.github.vecbricks.vfdlibm.VFdlibm;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorSpecies;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;
import jdk.jfr.consumer.RecordingStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * The {@code PORT} form's frame and its ports (`VARKA-345.md` 2.2, 2.3, 3.2): the word helpers
 * of {@link VarkaMathPort} against their definitions on the raw bits, and each port's expansion,
 * {@code exp}'s, {@code expm1}'s, {@code log}'s, {@code log10}'s, {@code log1p}'s, {@code asin}'s,
 * {@code acos}'s, {@code atan}'s, {@code sinh}'s, {@code cosh}'s and {@code tanh}'s, emitted as a
 * kernel, against its {@code StrictMath} method and against the vector fdlibm library's
 * {@code VFdlibm} method and blended arm on the same inputs, bit for bit. {@code atan2} is the
 * two-operand port here too: over the row's {@code y + 0.0} and {@code x + 0.0}, against
 * {@code Math.atan2} and the library's blended {@code Atan2} arm.
 *
 * <p>The library is {@code io.github.vecbricks:vfdlibm}, a test-scope dependency: the
 * reference and the oracle, never a kernel's run-time call. The sampled draws are 2.3's four over
 * {@code varka.math.samples} inputs a function, 2^24 by default; the fixed vectors are every
 * threshold of its C file and its 64 neighbours each way, with the special values, over null
 * patterns, lengths and three widths. Each of the library's planted faults, built into the
 * expansion, fails the differential.
 */
/*
 * {@code watchdogMinutes = 20} gives each test 20 minutes (1,200 s), and the child JVM 19
 * minutes for the whole suite (1,140 s) when this class runs in a shared one. The eleven ports'
 * sampled differential, one test, measures 132.6 s here at two lanes
 * ({@code -XX:MaxVectorSize=16}) and 160.9 s on a four-lane AMD EPYC 7763 runner, where the
 * 128-bit platform's two-lane Vector API fallback multiplies the cost: the runner's
 * {@code isa=w128} unit was still in the test at the 10-minute cap and the watchdog halted the
 * JVM at 645 s (run 48815141155). The runner's whole suite takes 244.1 s at {@code isa=avx2},
 * 4.2 to 5.1 times this laptop's 47.5 to 58.2 s at the same width, so the same suite at 128 bits
 * is about 720 to 880 s and the differential about 560 to 680 s: the 20-minute cap leaves the
 * differential about 76 to 116% headroom and the 19-minute child the whole suite at least 29%,
 * while a hang still hits a cap. The draws and the planted faults are unchanged, so the
 * differential's pass/fail power is too.
 */
@VarkaSuite(ownJvm = true, watchdogMinutes = 20)
public final class VarkaMathPortSuite {

  private static final int SAMPLES = Integer.getInteger("varka.math.samples", 1 << 24);

  private static final int BATCH = 1 << 14;

  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);

  private static final ColumnRef Y = new ColumnRef(1, LaneType.LONG);

  /** A port's root with its literal table. */
  private record Built(VarkaVectorIR root, long[] lits) {}

  /**
   * A ported function: its expansion, its oracles ({@code StrictMath}'s method, {@code VFdlibm}'s
   * and the library's blended arm, reached by reflection since its class is package-private), its
   * fixed vectors, the range of draw 1, the domain where its result is finite and not a limit
   * and, for {@code expm1}, where {@code k} takes each of its forms ({@code |x|} up to 56 ln 2),
   * and the library's planted faults it is built with. {@code sinh}'s library arm is
   * {@code Sinh.sinh}, its only arm, and {@code cosh}'s {@code Cosh.coshSlice}, the arm that
   * computes the small range in the vector.
   */
  private record Fn(String name, BiFunction<VarkaMathPort, VarkaMathPort.Fault, VarkaVectorIR> port,
      DoubleUnaryOperator strict, UnaryOperator<DoubleVector> library, Method blended,
      long[] fixed, double lowest, double highest, List<VarkaMathPort.Fault> faults) {

    Built build(VarkaMathPort.Fault fault) {
      var table = new VarkaMathPort.Table();
      VarkaVectorIR root = port.apply(new VarkaMathPort(table), fault);
      return new Built(root, table.values());
    }

    Built build() {
      return build(VarkaMathPort.Fault.NONE);
    }
  }

  /**
   * The matrix's configuration under test with what a port's size needs put back: an option arm
   * of {@code maxChainDepth} 16 or 32, or of a small or zero {@code methodByteBudget}, declines
   * {@code exp} by design (36 levels, 68 ops), which its own tests below state. So does the arm
   * with {@code cse} off, which the port is written for: its words and reductions are shared
   * nodes, and without sharing the 68 distinct ops expand into methods of about 15 KB, over the
   * 8000-byte budget that HotSpot compiles (measured: {@code loopDense0} 14620 bytes).
   */
  private static VarkaEmitOptions portBase() {
    return VarkaMatrixRuns.BASE.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
        .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
        .withCse(true);
  }

  private static Method blendedArm(String type, String method) {
    try {
      Method m = Class.forName("io.github.vecbricks.vfdlibm." + type)
          .getDeclaredMethod(method, DoubleVector.class, VectorMask.class);
      m.setAccessible(true);
      return m;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The three faults every port's library class plants. */
  private static final List<VarkaMathPort.Fault> FAULTS = List.of(
      VarkaMathPort.Fault.DROP_CORRECTION, VarkaMathPort.Fault.CONSTANT_OFF_BY_ONE_ULP,
      VarkaMathPort.Fault.THRESHOLD_MOVED);

  private static final Fn EXP = new Fn("exp", (p, f) -> p.exp(X, f), StrictMath::exp,
      VFdlibm::exp, blendedArm("Exp", "expBlended"), expFixedVectors(), -745.2, 709.8, FAULTS);

  private static final Fn EXPM1 = new Fn("expm1", (p, f) -> p.expm1(X, f), StrictMath::expm1,
      VFdlibm::expm1, blendedArm("Expm1", "expm1Blended"), expm1FixedVectors(), -38.8, 38.8,
      FAULTS);

  private static final Fn LOG = new Fn("log", (p, f) -> p.log(X, f), StrictMath::log,
      VFdlibm::log, blendedArm("Log", "logBlended"), logFixedVectors(), 0.0, 4.0, FAULTS);

  private static final Fn LOG10 = new Fn("log10", (p, f) -> p.log10(X, f), StrictMath::log10,
      VFdlibm::log10, blendedArm("Log10", "log10Blended"), logFixedVectors(), 0.0, 1e6,
      List.of(VarkaMathPort.Fault.DROP_CORRECTION, VarkaMathPort.Fault.CONSTANT_OFF_BY_ONE_ULP,
          VarkaMathPort.Fault.THRESHOLD_MOVED, VarkaMathPort.Fault.SUBNORMAL_THRESHOLD_MOVED));

  private static final Fn LOG1P = new Fn("log1p", (p, f) -> p.log1p(X, f), StrictMath::log1p,
      VFdlibm::log1p, blendedArm("Log1p", "log1pBlended"), log1pFixedVectors(), -1.0, 4.0,
      List.of(VarkaMathPort.Fault.DROP_CORRECTION, VarkaMathPort.Fault.CONSTANT_OFF_BY_ONE_ULP,
          VarkaMathPort.Fault.THRESHOLD_MOVED, VarkaMathPort.Fault.FOLD_SHORT_PATH));

  private static final Fn ASIN = new Fn("asin", (p, f) -> p.asin(X, f), StrictMath::asin,
      VFdlibm::asin, blendedArm("Asin", "asin"), asinFixedVectors(), -1.0, 1.0,
      List.of(VarkaMathPort.Fault.SPLIT_MOVED, VarkaMathPort.Fault.DROP_PIO2_LO,
          VarkaMathPort.Fault.SKIP_LOW_CLEAR));

  // vfdlibm's Acos plants a fourth fault, tinyMoved (line 79's bound); each Varka port plants
  // three, as tanh leaves its fourth out (VARKA-357.md 12.3.1), so the fixed vectors hold the
  // tiny bound and the three faults here cover the correction, the split and the low clear.
  private static final Fn ACOS = new Fn("acos", (p, f) -> p.acos(X, f), StrictMath::acos,
      VFdlibm::acos, blendedArm("Acos", "acos"), acosFixedVectors(), -1.0, 1.0,
      List.of(VarkaMathPort.Fault.DROP_PIO2_LO, VarkaMathPort.Fault.HALF_MOVED,
          VarkaMathPort.Fault.SKIP_LOW_CLEAR));

  // vfdlibm's Atan plants dropLo, splitMoved and hiOneUlpOff; the port's SPLIT_MOVED is the C's
  // 19/16 bound moved to 2.0, and its other two are DROP_ATAN_LO and ATAN_HI_ONE_ULP_OFF.
  private static final Fn ATAN = new Fn("atan", (p, f) -> p.atan(X, f), StrictMath::atan,
      VFdlibm::atan, blendedArm("Atan", "atan"), atanFixedVectors(), -1e6, 1e6,
      List.of(VarkaMathPort.Fault.DROP_ATAN_LO, VarkaMathPort.Fault.SPLIT_MOVED,
          VarkaMathPort.Fault.ATAN_HI_ONE_ULP_OFF));

  private static final Fn SINH = new Fn("sinh", (p, f) -> p.sinh(X, f), StrictMath::sinh,
      VFdlibm::sinh, blendedArm("Sinh", "sinh"), sinhFixedVectors(), -711, 711,
      List.of(VarkaMathPort.Fault.SPLIT_MOVED, VarkaMathPort.Fault.CONSTANT_OFF_BY_ONE_ULP,
          VarkaMathPort.Fault.THRESHOLD_MOVED));

  private static final Fn COSH = new Fn("cosh", (p, f) -> p.cosh(X, f), StrictMath::cosh,
      VFdlibm::cosh, blendedArm("Cosh", "coshSlice"), coshFixedVectors(), -711, 711,
      List.of(VarkaMathPort.Fault.SPLIT_MOVED, VarkaMathPort.Fault.CONSTANT_OFF_BY_ONE_ULP,
          VarkaMathPort.Fault.DROP_CORRECTION));

  /** The oracle is {@code StrictMath} on every host: the port is fdlibm's bits everywhere. */
  private static final Fn TANH = new Fn("tanh", (p, f) -> p.tanh(X, f), StrictMath::tanh,
      VFdlibm::tanh, blendedArm("Tanh", "tanh"), tanhFixedVectors(), -23, 23,
      List.of(VarkaMathPort.Fault.SPLIT_MOVED, VarkaMathPort.Fault.CONSTANT_OFF_BY_ONE_ULP,
          VarkaMathPort.Fault.THRESHOLD_MOVED));

  private static final List<Fn> FUNCTIONS =
      List.of(EXP, EXPM1, LOG, LOG10, LOG1P, ASIN, ACOS, ATAN, SINH, COSH, TANH);

  /** atan2's operands, the first the C's {@code y} and the second its {@code x}. */
  private static final ColumnRef AY = new ColumnRef(0, LaneType.DOUBLE);
  private static final ColumnRef AX = new ColumnRef(1, LaneType.DOUBLE);

  /** The two-operand port's planted faults, e_atan2.c's four branches among them. */
  private static final List<VarkaMathPort.Fault> ATAN2_FAULTS = List.of(
      VarkaMathPort.Fault.ATAN2_QUADRANT_SWAPPED, VarkaMathPort.Fault.ATAN2_DROP_PI_LO,
      VarkaMathPort.Fault.ATAN2_SWAP_ARGUMENT);

  /**
   * The values draw 3 picks both operands from, so that the axes, both zeros, the infinities,
   * the diagonals' magnitudes and the subnormals are drawn far more often than uniformly.
   */
  private static final double[] ATAN2_SPECIALS = {0.0, -0.0, 1.0, -1.0, 2.0, -2.0,
      Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN, Double.MAX_VALUE,
      -Double.MAX_VALUE, Double.MIN_NORMAL, -Double.MIN_NORMAL, Double.MIN_VALUE,
      -Double.MIN_VALUE, Math.scalb(1.0, 60), -Math.scalb(1.0, 60), Math.scalb(1.0, 61),
      Math.scalb(1.0, 66), Math.scalb(1.0, -60)};

  private static String hex(double v) {
    return String.format(Locale.ROOT, "%s (0x%016x)", v, Double.doubleToRawLongBits(v));
  }

  /** The raw bits of {@code v}, as the constants test reads a value. */
  private static long bits(double v) {
    return Double.doubleToRawLongBits(v);
  }

  // -------------------------------------------------------------------------------------------
  // Running a kernel
  // -------------------------------------------------------------------------------------------

  /** A kernel over the columns {@code X} and {@code Y}, loaded once and run batch by batch. */
  private static final class Kernel implements AutoCloseable {
    private final VarkaEmitterFixtures.Loaded loaded;
    private final VarkaEmitterFixtures.Emitted emitted;
    private final long[] lits;

    Kernel(Built built, int lanes) {
      this(built, lanes == 0 ? portBase() : portBase().withLanesOverride(lanes));
    }

    Kernel(Built built, VarkaEmitOptions options) {
      this(built, options, null);
    }

    /** Names the emitted class to {@code evidence}, if any, before the class is loaded. */
    Kernel(Built built, VarkaEmitOptions options, Evidence evidence) {
      this.emitted = VarkaEmitterFixtures.emit(
          List.of(built.root()), 2, built.lits().length, options);
      if (evidence != null) {
        evidence.emitted = emitted;
      }
      this.loaded = VarkaEmitterFixtures.load(emitted);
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

  private static boolean valid(Output out, int i) {
    return (out.validity().get(ValueLayout.JAVA_BYTE, i / 8) & (1 << (i % 8))) != 0;
  }

  // -------------------------------------------------------------------------------------------
  // The constants
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("the ports' constants are the doubles whose words their C files' comments give")
  void constantsMatchTheirWords() {
    Map<Double, Long> words = new HashMap<>();
    words.put(VarkaMathPort.TWOM1000, 0x01700000_00000000L);
    words.put(VarkaMathPort.O_THRESHOLD, 0x40862E42_FEFA39EFL);
    words.put(VarkaMathPort.U_THRESHOLD, 0xc0874910_D52D3051L);
    words.put(VarkaMathPort.LN2HI_0, 0x3fe62e42_fee00000L);
    words.put(VarkaMathPort.LN2LO_0, 0x3dea39ef_35793c76L);
    words.put(VarkaMathPort.INVLN2, 0x3ff71547_652b82feL);
    words.put(VarkaMathPort.P1, 0x3FC55555_5555553EL);
    words.put(VarkaMathPort.P2, 0xBF66C16C_16BEBD93L);
    words.put(VarkaMathPort.P3, 0x3F11566A_AF25DE2CL);
    words.put(VarkaMathPort.P4, 0xBEBBBD41_C5D26BF1L);
    words.put(VarkaMathPort.P5, 0x3E663769_72BEA4D0L);
    words.put(VarkaMathPort.Q1, 0xBFA11111_111110F4L);
    words.put(VarkaMathPort.Q2, 0x3F5A01A0_19FE5585L);
    words.put(VarkaMathPort.Q3, 0xBF14CE19_9EAADBB7L);
    words.put(VarkaMathPort.Q4, 0x3ED0CFCA_86E65239L);
    words.put(VarkaMathPort.Q5, 0xBE8AFDB7_6E09C32DL);
    words.put(VarkaMathPort.TWO54, 0x43500000_00000000L);
    words.put(VarkaMathPort.LG1, 0x3FE55555_55555593L);
    words.put(VarkaMathPort.LG2, 0x3FD99999_9997FA04L);
    words.put(VarkaMathPort.LG3, 0x3FD24924_94229359L);
    words.put(VarkaMathPort.LG4, 0x3FCC71C5_1D8E78AFL);
    words.put(VarkaMathPort.LG5, 0x3FC74664_96CB03DEL);
    words.put(VarkaMathPort.LG6, 0x3FC39A09_D078C69FL);
    words.put(VarkaMathPort.LG7, 0x3FC2F112_DF3E5244L);
    words.put(VarkaMathPort.THIRD, 0x3fd55555_55555555L);
    words.put(VarkaMathPort.IVLN10, 0x3FDBCB7B_1526E50EL);
    words.put(VarkaMathPort.LOG10_2HI, 0x3FD34413_509F6000L);
    words.put(VarkaMathPort.LOG10_2LO, 0x3D59FEF3_11F12B36L);
    words.put(VarkaMathPort.TWO_THIRDS, 0x3FE55555_55555555L);
    words.put(VarkaMathPort.PIO2_HI, 0x3FF921FB_54442D18L);
    words.put(VarkaMathPort.PIO2_LO, 0x3C91A626_33145C07L);
    words.put(VarkaMathPort.PIO4_HI, 0x3FE921FB_54442D18L);
    words.put(VarkaMathPort.PI, 0x400921FB_54442D18L);
    words.put(VarkaMathPort.PS0, 0x3FC55555_55555555L);
    words.put(VarkaMathPort.PS1, 0xBFD4D612_03EB6F7DL);
    words.put(VarkaMathPort.PS2, 0x3FC9C155_0E884455L);
    words.put(VarkaMathPort.PS3, 0xBFA48228_B5688F3BL);
    words.put(VarkaMathPort.PS4, 0x3F49EFE0_7501B288L);
    words.put(VarkaMathPort.PS5, 0x3F023DE1_0DFDF709L);
    words.put(VarkaMathPort.QS1, 0xC0033A27_1C8A2D4BL);
    words.put(VarkaMathPort.QS2, 0x40002AE5_9C598AC8L);
    words.put(VarkaMathPort.QS3, 0xBFE6066C_1B8D0159L);
    words.put(VarkaMathPort.QS4, 0x3FB3B8C5_B12E9282L);
    // s_atan.c's atanhi[], atanlo[] and aT[].
    words.put(VarkaMathPort.ATANHI_0, 0x3FDDAC67_0561BB4FL);
    words.put(VarkaMathPort.ATANHI_1, 0x3FE921FB_54442D18L);
    words.put(VarkaMathPort.ATANHI_2, 0x3FEF730B_D281F69BL);
    words.put(VarkaMathPort.ATANHI_3, 0x3FF921FB_54442D18L);
    words.put(VarkaMathPort.ATANLO_0, 0x3C7A2B7F_222F65E2L);
    words.put(VarkaMathPort.ATANLO_1, 0x3C81A626_33145C07L);
    words.put(VarkaMathPort.ATANLO_2, 0x3C700788_7AF0CBBDL);
    words.put(VarkaMathPort.ATANLO_3, 0x3C91A626_33145C07L);
    words.put(VarkaMathPort.AT0, 0x3FD55555_5555550DL);
    words.put(VarkaMathPort.AT1, 0xBFC99999_9998EBC4L);
    words.put(VarkaMathPort.AT2, 0x3FC24924_920083FFL);
    words.put(VarkaMathPort.AT3, 0xBFBC71C6_FE231671L);
    words.put(VarkaMathPort.AT4, 0x3FB745CD_C54C206EL);
    words.put(VarkaMathPort.AT5, 0xBFB3B0F2_AF749A6DL);
    words.put(VarkaMathPort.AT6, 0x3FB10D66_A0D03D51L);
    words.put(VarkaMathPort.AT7, 0xBFADDE2D_52DEFD9AL);
    words.put(VarkaMathPort.AT8, 0x3FA97B4B_24760DEBL);
    words.put(VarkaMathPort.AT9, 0xBFA2B444_2C6A6C2FL);
    words.put(VarkaMathPort.AT10, 0x3F90AD3A_E322DA11L);
    for (var e : words.entrySet()) {
      assertEquals(e.getValue(), Double.doubleToRawLongBits(e.getKey()), hex(e.getKey()));
    }
    assertEquals(0x3fe00000_00000000L, Double.doubleToRawLongBits(0.5));
    assertEquals(0x7fac7b1f_3cac7433L, Double.doubleToRawLongBits(VarkaMathPort.SHUGE));
    assertEquals(VarkaMathPort.OVERFLOW_WINDOW_BITS,
        Double.doubleToRawLongBits(710.4758600739439));
    // The high words of sinh's and cosh's thresholds: 1, 22, 2^-55, and cosh's 0.5*ln2, whose
    // word is one above exp's.
    assertEquals(VarkaMathPort.HX_ONE, (int) (Double.doubleToRawLongBits(1.0) >>> 32));
    assertEquals(VarkaMathPort.HX_22, (int) (Double.doubleToRawLongBits(22.0) >>> 32));
    assertEquals(VarkaMathPort.HX_TINY_55,
        (int) (Double.doubleToRawLongBits(Math.scalb(1.0, -55)) >>> 32));
    assertEquals(0x3fd62e43, VarkaMathPort.HX_COSH_SMALL);
    assertEquals(VarkaMathPort.HX_HALF_LN2 + 1, VarkaMathPort.HX_COSH_SMALL);
    // asin's three thresholds: 0.5, 2^-27 and 0.975's own word (e_asin.c lines 85, 86 and 101).
    assertEquals(VarkaMathPort.HX_HALF, (int) (Double.doubleToRawLongBits(0.5) >>> 32));
    assertEquals(VarkaMathPort.HX_ASIN_TINY,
        (int) (Double.doubleToRawLongBits(Math.scalb(1.0, -27)) >>> 32));
    assertEquals(VarkaMathPort.HX_ASIN_SPLIT,
        (int) (Double.doubleToRawLongBits(0.975) >>> 32));
    // acos's tiny bound: 2^-57's own word (e_acos.c line 79); its 0.5 and 1.0 are asin's.
    assertEquals(VarkaMathPort.HX_ACOS_TINY,
        (int) (Double.doubleToRawLongBits(Math.scalb(1.0, -57)) >>> 32));
    // atan's bounds: 2^66 and 2^-29 (s_atan.c lines 97 and 104), and 7/16, 11/16, 19/16 and
    // 39/16, the four reductions' edges (lines 103, 111, 110 and 117).
    assertEquals(VarkaMathPort.HX_ATAN_BIG,
        (int) (Double.doubleToRawLongBits(Math.scalb(1.0, 66)) >>> 32));
    assertEquals(VarkaMathPort.HX_ATAN_TINY,
        (int) (Double.doubleToRawLongBits(Math.scalb(1.0, -29)) >>> 32));
    assertEquals(VarkaMathPort.HX_ATAN_NO_REDUCTION,
        (int) (Double.doubleToRawLongBits(7.0 / 16.0) >>> 32));
    assertEquals(VarkaMathPort.HX_ATAN_ID0,
        (int) (Double.doubleToRawLongBits(11.0 / 16.0) >>> 32));
    assertEquals(VarkaMathPort.HX_ATAN_ID1,
        (int) (Double.doubleToRawLongBits(19.0 / 16.0) >>> 32));
    assertEquals(VarkaMathPort.HX_ATAN_ID2,
        (int) (Double.doubleToRawLongBits(39.0 / 16.0) >>> 32));
    // e_atan2.c's constants and the expressions it returns, evaluated as the C evaluates them.
    assertEquals(0x3CA1A626_33145C07L, bits(VarkaMathPort.ATAN2_PI_LO));
    assertEquals(0x400921FB_54442D18L, bits(VarkaMathPort.ATAN2_PI_P));
    assertEquals(0xC00921FB_54442D18L, bits(VarkaMathPort.ATAN2_N_PI));
    assertEquals(0x3FF921FB_54442D18L, bits(VarkaMathPort.ATAN2_PI_O_2_P));
    assertEquals(0xBFF921FB_54442D18L, bits(VarkaMathPort.ATAN2_N_PI_O_2));
    assertEquals(0x3FE921FB_54442D18L, bits(VarkaMathPort.ATAN2_PI_O_4_P));
    assertEquals(0xBFE921FB_54442D18L, bits(VarkaMathPort.ATAN2_N_PI_O_4));
    assertEquals(0x4002D97C_7F3321D2L, bits(VarkaMathPort.ATAN2_THREE_PI_O_4_P));
    assertEquals(0xC002D97C_7F3321D2L, bits(VarkaMathPort.ATAN2_N_THREE_PI_O_4));
    assertEquals(0x3FF921FB_54442D18L, bits(VarkaMathPort.ATAN2_Z_HIGH));
    assertEquals(0x7FF00000_00000000L, VarkaMathPort.ATAN2_INF_BITS);
    assertEquals(60L, VarkaMathPort.ATAN2_K_MAX);
    assertEquals(bits(1.0e-300), bits(VarkaMathPort.TINY));
  }

  // -------------------------------------------------------------------------------------------
  // The helpers (3.2)
  // -------------------------------------------------------------------------------------------

  /** A helper as a kernel root over {@code X} and {@code Y}, and its definition on the bits. */
  private record Helper(String name, VarkaVectorIR root, long[] lits, LongBinaryOperator def) {}

  private static Helper helper(String name, Function<VarkaMathPort, VarkaVectorIR> build,
      LongBinaryOperator def) {
    var table = new VarkaMathPort.Table();
    VarkaVectorIR root = build.apply(new VarkaMathPort(table));
    return new Helper(name, root, table.values(), def);
  }

  /** A condition as a long value, 1 or 0, so a compare is checked as a helper's lanes are. */
  private static VarkaVectorIR asLong(VarkaMathPort p, Cond c) {
    return VarkaMathPort.blend(c, p.lit(1L), p.lit(0L));
  }

  private static long hx(long bits) {
    return (bits & Long.MAX_VALUE) >>> 32;
  }

  /** The high words the compares are tried at: fdlibm's thresholds and the ends of the range. */
  private static final int[] THRESHOLDS = {0, 0x3e300000, 0x3fd62e42, 0x40862E42, 0x7fefffff,
      0x7ff00000, 0x7ff00001, 0x7fffffff};

  /**
   * The signed high words the raw-bit compares are tried at: s_log1p.c's, among them the negative
   * {@code 0xbfd2bec3 + 1}, and the ends of the int range.
   */
  private static final int[] SIGNED_THRESHOLDS = {1, VarkaMathPort.HX_BELOW_SQRT2_M1,
      VarkaMathPort.HX_NEGATIVE_K_ZERO + 1, VarkaMathPort.HX_HUGE, VarkaMathPort.HX_NON_FINITE,
      Integer.MIN_VALUE, Integer.MAX_VALUE};

  private static List<Helper> helpers() {
    long low = 0xffff_ffffL;
    var list = new ArrayList<Helper>();
    list.add(helper("hi", p -> p.hi(X), (x, y) -> x >>> 32));
    list.add(helper("lo", p -> p.lo(X), (x, y) -> x & low));
    list.add(helper("withHi", p -> p.withHi(X, Y), (x, y) -> (x & low) | (y << 32)));
    list.add(helper("withLo", p -> p.withLo(X, Y), (x, y) -> (x & ~low) | (y & low)));
    list.add(helper("fromHiLo", p -> p.fromHiLo(new VarkaVectorIR.BitOp(
        VarkaVectorIR.BitOpKind.USHR, Y, p.lit(7L)), Y), (x, y) -> ((y >>> 7) << 32) | (y & low)));
    list.add(helper("absBits", p -> p.absBits(VarkaMathPort.bits(X)),
        (x, y) -> x & Long.MAX_VALUE));
    list.add(helper("addExponent", p -> VarkaMathPort.bits(p.addExponent(X, Y)),
        (x, y) -> x + (y << 52)));
    for (int h : THRESHOLDS) {
      list.add(helper("hiBelow " + Integer.toHexString(h),
          p -> asLong(p, p.hiBelow(p.absBits(VarkaMathPort.bits(X)), h)),
          (x, y) -> hx(x) < h ? 1 : 0));
      list.add(helper("hiAtLeast " + Integer.toHexString(h),
          p -> asLong(p, p.hiAtLeast(p.absBits(VarkaMathPort.bits(X)), h)),
          (x, y) -> hx(x) >= h ? 1 : 0));
      if (h != 0x7fffffff) {
        list.add(helper("hiAbove " + Integer.toHexString(h),
            p -> asLong(p, p.hiAbove(p.absBits(VarkaMathPort.bits(X)), h)),
            (x, y) -> hx(x) > h ? 1 : 0));
      }
    }
    for (int h : SIGNED_THRESHOLDS) {
      list.add(helper("signedHiBelow " + Integer.toHexString(h),
          p -> asLong(p, p.signedHiBelow(VarkaMathPort.bits(X), h)),
          (x, y) -> (int) (x >> 32) < h ? 1 : 0));
      if (h != Integer.MIN_VALUE) {
        list.add(helper("signedHiAtLeast " + Integer.toHexString(h),
            p -> asLong(p, p.signedHiAtLeast(VarkaMathPort.bits(X), h)),
            (x, y) -> (int) (x >> 32) >= h ? 1 : 0));
      }
    }
    return list;
  }

  /**
   * The x lanes of the helpers' draw {@code i}: uniform bit patterns, each tested threshold's
   * high word and its two neighbours each way in both signs, each signed threshold and its two
   * neighbours each way (wrapping at the int range's ends, which are thresholds themselves), and
   * every exponent in both signs with its word's neighbours, NaNs included.
   */
  private static long helperInput(SplittableRandom rnd, int i) {
    if (i % 4 == 0) {
      return rnd.nextLong();
    }
    if (i % 8 == 3) {
      int word = SIGNED_THRESHOLDS[rnd.nextInt(SIGNED_THRESHOLDS.length)] + rnd.nextInt(-2, 3);
      return ((long) word << 32) | (rnd.nextLong() & 0xffff_ffffL);
    }
    if (i % 4 == 1) {
      long word = THRESHOLDS[rnd.nextInt(THRESHOLDS.length)] + rnd.nextInt(-2, 3);
      long sign = rnd.nextBoolean() ? Long.MIN_VALUE : 0L;
      return sign | ((word & 0x7fff_ffffL) << 32) | (rnd.nextLong() & 0xffff_ffffL);
    }
    long hiWord = ((long) rnd.nextInt(1 << 12) << 20) + rnd.nextInt(-2, 3);
    return (hiWord << 32) | (rnd.nextLong() & 0xffff_ffffL);
  }

  @Test
  @DisplayName("each word helper answers its definition on the raw bits of every sampled lane")
  void helpersMatchTheirDefinitions() {
    var failures = new ArrayList<String>();
    for (Helper h : helpers()) {
      // 2^24 lanes a word helper; a compare, of which there are 36, an eighth of that each.
      int batches = Math.max(1, SAMPLES / BATCH / (h.name().contains(" ") ? 8 : 1));
      var rnd = new SplittableRandom(0x345bL + h.name().hashCode());
      try (Kernel k = new Kernel(new Built(h.root(), h.lits()), 0);
           Arena arena = Arena.ofConfined()) {
        long[] xs = new long[BATCH];
        long[] ys = new long[BATCH];
        Col x = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> xs[i], false);
        Col y = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> ys[i], false);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, BATCH);
        for (int b = 0; b < batches && failures.size() < 10; b++) {
          for (int i = 0; i < BATCH; i++) {
            xs[i] = helperInput(rnd, i);
            ys[i] = rnd.nextInt(4) == 0 ? rnd.nextInt(-2100, 2100) : rnd.nextLong();
            x.data().set(ValueLayout.JAVA_LONG, i * 8L, xs[i]);
            y.data().set(ValueLayout.JAVA_LONG, i * 8L, ys[i]);
          }
          k.run(x, y, out, BATCH);
          for (int i = 0; i < BATCH; i++) {
            long got = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
            long want = h.def().applyAsLong(xs[i], ys[i]);
            if (got != want && failures.size() < 10) {
              failures.add(String.format(Locale.ROOT, "%s(0x%016x, 0x%016x): want 0x%016x, got "
                  + "0x%016x", h.name(), xs[i], ys[i], want, got));
            }
          }
        }
      }
    }
    assertEquals(List.of(), failures);
  }

  // -------------------------------------------------------------------------------------------
  // exp: the oracles
  // -------------------------------------------------------------------------------------------

  private static final VectorSpecies<Double> SPECIES = DoubleVector.SPECIES_PREFERRED;

  /**
   * The three references of {@code xs}' lanes, as raw bits: {@code fn}'s {@code StrictMath}
   * method, the library's {@code VFdlibm} method and its blended arm, the library over
   * {@code SPECIES} with the tail padded by zeros.
   */
  private static long[][] references(Fn fn, long[] xs, int length) {
    long[] strict = new long[length];
    long[] library = new long[length];
    long[] blended = new long[length];
    double[] in = new double[SPECIES.length()];
    double[] out = new double[SPECIES.length()];
    for (int base = 0; base < length; base += in.length) {
      for (int j = 0; j < in.length; j++) {
        in[j] = base + j < length ? Double.longBitsToDouble(xs[base + j]) : 0.0;
      }
      DoubleVector v = DoubleVector.fromArray(SPECIES, in, 0);
      fn.library().apply(v).intoArray(out, 0);
      double[] outBlended;
      try {
        outBlended = ((DoubleVector) fn.blended().invoke(null, v, null)).toArray();
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
      for (int j = 0; j < in.length && base + j < length; j++) {
        strict[base + j] = Double.doubleToRawLongBits(fn.strict().applyAsDouble(in[j]));
        library[base + j] = Double.doubleToRawLongBits(out[j]);
        blended[base + j] = Double.doubleToRawLongBits(outBlended[j]);
      }
    }
    return new long[][] {strict, library, blended};
  }

  private static final String[] ORACLES = {"StrictMath", "VFdlibm", "the blended arm"};

  /** Adds a line per oracle {@code got} differs from at row {@code i}, up to ten in all. */
  private static void compare(Fn fn, String where, long x, long got, long[][] refs, int i,
      List<String> failures) {
    for (int o = 0; o < refs.length; o++) {
      if (refs[o][i] != got && failures.size() < 10) {
        failures.add(where + ": " + fn.name() + "(" + hex(Double.longBitsToDouble(x)) + ") "
            + ORACLES[o]
            + " " + hex(Double.longBitsToDouble(refs[o][i])) + ", kernel "
            + hex(Double.longBitsToDouble(got)));
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // A failure's evidence (VARKA-716 3.1b)
  // -------------------------------------------------------------------------------------------

  /** A wrong lane, with each oracle's bits and whether each of two re-runs matched all three. */
  private record WrongLane(int draw, int batch, int lane, long input, long kernel, long[] refs,
      boolean rerun1, boolean rerun2) {}

  /** A compilation or deoptimization of the kernel's class, with the batch it fell in. */
  private record JitEvent(Instant time, int batchAtReceipt, String text) {}

  /**
   * What one function's differential records for a failure: the wrong lanes with their re-runs,
   * the compile history of the kernel's class from a JFR stream, and the emitted class. A passing
   * function costs the stream only.
   */
  private static final class Evidence implements AutoCloseable {
    static final int MAX_LANES = 64;

    final List<WrongLane> lanes = new ArrayList<>();
    final List<JitEvent> events = new ArrayList<>();
    final List<Instant> batchStarts = new ArrayList<>();
    volatile VarkaEmitterFixtures.Emitted emitted;
    volatile int batch = -1;
    volatile boolean rerunning;
    int perDraw = 1;
    private RecordingStream stream;
    private String streamNote = "";

    /** Starts the stream before the kernel is built; a stream that cannot start is only noted. */
    void start() {
      try {
        stream = new RecordingStream();
        stream.enable("jdk.Compilation").withoutThreshold();
        stream.enable("jdk.Deoptimization");
        stream.onEvent("jdk.Compilation", this::onEvent);
        stream.onEvent("jdk.Deoptimization", this::onEvent);
        stream.startAsync();
      } catch (Exception | LinkageError e) {
        streamNote = "no JFR stream: " + e;
        close();
      }
    }

    private void onEvent(RecordedEvent event) {
      var kernel = emitted;
      if (kernel == null || !(event.getValue("method") instanceof RecordedMethod m)
          || !m.getType().getName().replace('/', '.').equals(kernel.className())) {
        return;
      }
      var text = new StringBuilder(rerunning ? "[re-run] " : "")
          .append(event.getEventType().getName());
      for (String field : List.of("compileId", "compileLevel", "succeeded", "isOsr", "codeSize",
          "reason", "action", "lineNumber", "bci")) {
        if (event.hasField(field)) {
          text.append(' ').append(field).append('=').append((Object) event.getValue(field));
        }
      }
      text.append(' ').append(m.getName()).append(m.getDescriptor());
      synchronized (events) {
        events.add(new JitEvent(event.getStartTime(), batch, text.toString()));
      }
    }

    void batchStarts(int index) {
      batch = index;
      batchStarts.add(Instant.now());
    }

    /** The index of the batch that was running at {@code t}, the last one started before it. */
    private int batchAt(Instant t) {
      int found = -1;
      for (int i = 0; i < batchStarts.size() && !batchStarts.get(i).isAfter(t); i++) {
        found = i;
      }
      return found;
    }

    private String label(int global) {
      return global < 0 ? "before the first batch"
          : "draw " + global / perDraw + " batch " + global % perDraw;
    }

    /** One block for the run's log: the context, the wrong lanes, the events, the class. */
    String report(String fn, int laneCount) {
      if (stream != null) {
        stream.stop();
        try {
          stream.awaitTermination(Duration.ofSeconds(5));
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      var sb = new StringBuilder("VARKA-716 EVIDENCE ").append(fn).append('\n');
      sb.append("cpu: ").append(VarkaRow716Host.cpuModel()).append('\n');
      sb.append("java.vm.version: ").append(System.getProperty("java.vm.version")).append('\n');
      sb.append("jvm arguments: ")
          .append(ManagementFactory.getRuntimeMXBean().getInputArguments()).append('\n');
      sb.append("lanes: ").append(laneCount).append('\n');
      sb.append("wrong lanes recorded (at most ").append(MAX_LANES).append("), each re-run")
          .append(" twice on the same inputs; rerun=true: matched all three oracles\n");
      for (WrongLane w : lanes) {
        sb.append(String.format(Locale.ROOT,
            "draw %d batch %d lane %d x=0x%016x kernel=0x%016x strict=0x%016x "
                + "vfdlibm=0x%016x blended=0x%016x rerun1=%b rerun2=%b%n", w.draw(), w.batch(),
            w.lane(), w.input(), w.kernel(), w.refs()[0], w.refs()[1], w.refs()[2], w.rerun1(),
            w.rerun2()));
      }
      sb.append("jit events of the kernel's class, in order (the batch each fell in by time, ")
          .append("and the one running at receipt)")
          .append(streamNote.isEmpty() ? "" : ", " + streamNote).append('\n');
      synchronized (events) {
        for (JitEvent e : events) {
          sb.append(String.format(Locale.ROOT, "%s %s, at receipt %s: %s%n", e.time(),
              label(batchAt(e.time())), label(e.batchAtReceipt()), e.text()));
        }
      }
      var kernel = emitted;
      sb.append("class ").append(kernel == null ? "none" : kernel.className())
          .append(" bytes (base64):\n")
          .append(kernel == null ? "" : Base64.getEncoder().encodeToString(kernel.bytes()))
          .append('\n');
      return sb.append("VARKA-716 END ").append(fn).toString();
    }

    @Override
    public void close() {
      if (stream != null) {
        stream.close();
        stream = null;
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // The sampled differential (2.3 test 1)
  // -------------------------------------------------------------------------------------------

  /**
   * Draw {@code d}: uniform bit patterns; {@code fn}'s finite-result domain; {@code [-2, 2]}; and
   * magnitudes down to {@code 2^-60} in both signs.
   */
  private static long draw(Fn fn, int d, SplittableRandom rnd) {
    return switch (d) {
      case 0 -> rnd.nextLong();
      case 1 -> Double.doubleToRawLongBits(rnd.nextDouble(fn.lowest(), fn.highest()));
      case 2 -> Double.doubleToRawLongBits(rnd.nextDouble(-2.0, 2.0));
      case 3 -> Double.doubleToRawLongBits((rnd.nextBoolean() ? 1 : -1)
          * Math.scalb(1.0 + rnd.nextDouble(), -rnd.nextInt(61)));
      default -> throw new IllegalArgumentException("draw " + d);
    };
  }

  /** The kernel's mismatches against every oracle over the four draws, the first few listed. */
  private static long sampledMismatches(Fn fn, Built built, List<String> firstFew) {
    return sampledMismatches(fn, built, firstFew, null);
  }

  /** As above; with {@code evidence}, also records each wrong lane and its re-runs. */
  private static long sampledMismatches(Fn fn, Built built, List<String> firstFew,
      Evidence evidence) {
    long mismatches = 0;
    var rnd = new SplittableRandom(0x345bL);
    try (Kernel k = new Kernel(built, portBase(), evidence); Arena arena = Arena.ofConfined()) {
      long[] xs = new long[BATCH];
      Col x = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> 0L, false);
      Col y = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> 0L, false);
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, BATCH);
      int perDraw = Math.max(1, SAMPLES / 4 / BATCH);
      if (evidence != null) {
        evidence.perDraw = perDraw;
      }
      for (int d = 0; d < 4; d++) {
        for (int b = 0; b < perDraw; b++) {
          for (int i = 0; i < BATCH; i++) {
            xs[i] = draw(fn, d, rnd);
            x.data().set(ValueLayout.JAVA_LONG, i * 8L, xs[i]);
          }
          if (evidence != null) {
            evidence.batchStarts(d * perDraw + b);
          }
          k.run(x, y, out, BATCH);
          long[][] refs = references(fn, xs, BATCH);
          var wrong = new ArrayList<Integer>();
          for (int i = 0; i < BATCH; i++) {
            long got = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
            int before = firstFew.size();
            var lines = new ArrayList<String>();
            compare(fn, "draw " + d, xs[i], got, refs, i, lines);
            if (!lines.isEmpty()) {
              mismatches++;
              wrong.add(i);
              if (before < 5) {
                firstFew.add(lines.get(0));
              }
            }
          }
          if (evidence != null && !wrong.isEmpty()) {
            record(evidence, k, x, y, out, d, b, wrong, xs, refs);
          }
        }
      }
    }
    return mismatches;
  }

  /**
   * Notes a batch's wrong lanes (the first {@code Evidence.MAX_LANES} of the function in all),
   * reading each lane's bits as the batch answered them, then runs the batch twice more on the
   * same inputs to see whether the wrong answer stays.
   */
  private static void record(Evidence evidence, Kernel k, Col x, Col y, Output out, int d, int b,
      List<Integer> wrong, long[] xs, long[][] refs) {
    int room = Evidence.MAX_LANES - evidence.lanes.size();
    if (room <= 0) {
      return;
    }
    int[] lanes = wrong.stream().limit(room).mapToInt(Integer::intValue).toArray();
    long[] first = new long[lanes.length];
    for (int j = 0; j < lanes.length; j++) {
      first[j] = out.data().get(ValueLayout.JAVA_LONG, lanes[j] * 8L);
    }
    var again = new boolean[2][lanes.length];
    evidence.rerunning = true;
    for (int r = 0; r < 2; r++) {
      k.run(x, y, out, BATCH);
      for (int j = 0; j < lanes.length; j++) {
        long bits = out.data().get(ValueLayout.JAVA_LONG, lanes[j] * 8L);
        again[r][j] = bits == refs[0][lanes[j]] && bits == refs[1][lanes[j]]
            && bits == refs[2][lanes[j]];
      }
    }
    evidence.rerunning = false;
    for (int j = 0; j < lanes.length; j++) {
      evidence.lanes.add(new WrongLane(d, b, lanes[j], xs[lanes[j]], first[j],
          new long[] {refs[0][lanes[j]], refs[1][lanes[j]], refs[2][lanes[j]]}, again[0][j],
          again[1][j]));
    }
  }

  @Test
  @DisplayName("each port's kernel answers StrictMath's and vfdlibm's bits on every sampled input")
  void sampledDifferential() {
    for (Fn fn : FUNCTIONS) {
      var firstFew = new ArrayList<String>();
      long n;
      try (Evidence evidence = new Evidence()) {
        evidence.start();
        try {
          n = sampledMismatches(fn, fn.build(), firstFew, evidence);
        } catch (RuntimeException | Error e) {
          System.out.println(evidence.report(fn.name(), SPECIES.length()));
          throw e;
        }
        if (n != 0) {
          System.out.println(evidence.report(fn.name(), SPECIES.length()));
        }
      }
      assertEquals(0L, n, fn.name() + ": " + n + " mismatches, " + firstFew);
    }
  }

  // -------------------------------------------------------------------------------------------
  // The fixed vectors (2.3 test 2)
  // -------------------------------------------------------------------------------------------

  private static double fromHi(int h) {
    return Double.longBitsToDouble(VarkaMathPort.fromHiBits(h));
  }

  /**
   * Every threshold of e_exp.c in both signs with its 64 neighbours each way - the filter, the
   * overflow and underflow bounds, {@code 0.5 ln2} and {@code 1.5 ln2}, {@code 2^-28}, the
   * subnormal scale-back's start near {@code -1021 ln2} - with the special values.
   */
  static long[] expFixedVectors() {
    double ln2 = Math.log(2.0);
    return fixedVectors(VarkaMathPort.O_THRESHOLD, VarkaMathPort.U_THRESHOLD,
        fromHi(VarkaMathPort.HX_FILTER), fromHi(VarkaMathPort.HX_HALF_LN2), fromHi(0x3FF0A2B2),
        fromHi(VarkaMathPort.HX_TINY), fromHi(VarkaMathPort.HX_NON_FINITE), -1021 * ln2,
        -1021.5 * ln2, 0.5 * ln2, 1.5 * ln2);
  }

  /**
   * Every threshold of s_expm1.c in both signs with its 64 neighbours each way - the filter's
   * {@code 56 ln2} and {@code 709.78}, {@code 0.5 ln2} and {@code 1.5 ln2}, {@code 2^-54} - and
   * the edges of {@code k}'s forms: {@code k = 1}'s split at {@code r = -0.25}, and the first
   * lanes of {@code k = 2}, {@code 20}, {@code 56} and {@code 57} - with the special values.
   */
  static long[] expm1FixedVectors() {
    double ln2 = Math.log(2.0);
    return fixedVectors(VarkaMathPort.O_THRESHOLD, fromHi(VarkaMathPort.HX_56_LN2),
        fromHi(VarkaMathPort.HX_FILTER), fromHi(VarkaMathPort.HX_HALF_LN2), fromHi(0x3FF0A2B2),
        fromHi(VarkaMathPort.HX_TINY_EXPM1), fromHi(VarkaMathPort.HX_NON_FINITE), ln2 - 0.25,
        1.5 * ln2, 19.5 * ln2, 55.5 * ln2, 56.5 * ln2);
  }

  /**
   * Every threshold of e_asin.c in both signs with its 64 neighbours each way: {@code 2^-27}
   * (line 86), {@code 0.5} (line 85), {@code 0.975} (line 101) and {@code 1.0} (line 80), the
   * split's moved word {@code 0x3FFF3333} and {@code 0.975} itself, which is the split's own
   * lane; {@code +-1} and the special values are in {@code fixedVectors} already.
   */
  static long[] asinFixedVectors() {
    return fixedVectors(fromHi(VarkaMathPort.HX_ASIN_TINY), fromHi(VarkaMathPort.HX_HALF),
        fromHi(VarkaMathPort.HX_ASIN_SPLIT), fromHi(VarkaMathPort.HX_ONE),
        fromHi(0x3FFF3333), 0.975, -0.975);
  }

  /**
   * Every threshold of e_acos.c in both signs with its 64 neighbours each way: {@code 2^-57}'s
   * word {@code 0x3c600000} (line 79), {@code 0.5} (line 78) and {@code 1.0} (line 71), the
   * half-moved fault's word {@code 0x3fe80000}; {@code +-1} and the special values are in
   * {@code fixedVectors} already.
   */
  static long[] acosFixedVectors() {
    return fixedVectors(fromHi(VarkaMathPort.HX_ACOS_TINY), fromHi(VarkaMathPort.HX_HALF),
        fromHi(VarkaMathPort.HX_ONE), fromHi(0x3fe80000));
  }

  /**
   * Every threshold of s_atan.c in both signs with its 64 neighbours each way: {@code 2^66}
   * (line 97), {@code 2^-29} (line 104), and the four reductions' edges {@code 7/16},
   * {@code 11/16}, {@code 19/16} and {@code 39/16} (lines 103, 111, 110 and 117), with the
   * split-moved fault's word {@code 0x40000000}; {@code +-1} and the special values are in
   * {@code fixedVectors} already.
   */
  static long[] atanFixedVectors() {
    return fixedVectors(fromHi(VarkaMathPort.HX_ATAN_BIG), fromHi(VarkaMathPort.HX_ATAN_TINY),
        fromHi(VarkaMathPort.HX_ATAN_NO_REDUCTION), fromHi(VarkaMathPort.HX_ATAN_ID0),
        fromHi(VarkaMathPort.HX_ATAN_ID1), fromHi(VarkaMathPort.HX_ATAN_ID2),
        fromHi(0x40000000));
  }

  /**
   * Every threshold of e_sinh.c in both signs with its 64 neighbours each way: {@code 2^-28}
   * (line 62), {@code 22} (line 61), the faults' {@code 32} and {@code 2} (words
   * {@code 0x40400000} and {@code 0x40000000}), the filter's {@code 709.78} (line 70), the
   * overflow window's {@code 710.4758600739439} (line 74), and {@code 0.5 ln2}, {@code 1.5 ln2}
   * and {@code 19.5 ln2} for {@code expm1}'s reduction; {@code 1.0} and the special values are in
   * {@code fixedVectors} already.
   */
  static long[] sinhFixedVectors() {
    double ln2 = Math.log(2.0);
    return fixedVectors(fromHi(VarkaMathPort.HX_TINY), fromHi(VarkaMathPort.HX_22),
        fromHi(0x40400000), fromHi(0x40000000), fromHi(VarkaMathPort.HX_FILTER),
        Double.longBitsToDouble(VarkaMathPort.OVERFLOW_WINDOW_BITS), ln2 / 2, 3 * ln2 / 2,
        39 * ln2 / 2);
  }

  /**
   * Every threshold of e_cosh.c in both signs with its 64 neighbours each way: {@code 2^-55}
   * (line 65), {@code 2^-54}, {@code 0.5*ln2}'s word {@code 0x3fd62e43} (line 62) and the one
   * below it, {@code 22} (line 70), the filter's {@code 709.78} (line 76), the overflow window's
   * {@code 710.4758600739439} (line 80), {@code 1.5 ln2} and {@code 56 ln2}'s word (where expm1's
   * early returns begin, which cosh's {@code t} must not read); {@code 1.0} and the special values
   * are in {@code fixedVectors} already.
   */
  static long[] coshFixedVectors() {
    double ln2 = Math.log(2.0);
    return fixedVectors(fromHi(VarkaMathPort.HX_TINY_55), fromHi(VarkaMathPort.HX_TINY_EXPM1),
        fromHi(VarkaMathPort.HX_COSH_SMALL), fromHi(VarkaMathPort.HX_HALF_LN2),
        fromHi(VarkaMathPort.HX_22), fromHi(VarkaMathPort.HX_FILTER),
        Double.longBitsToDouble(VarkaMathPort.OVERFLOW_WINDOW_BITS), 1.5 * ln2,
        fromHi(VarkaMathPort.HX_56_LN2));
  }

  /**
   * Every threshold of s_tanh.c in both signs with its 64 neighbours each way: {@code 2^-55}
   * (line 68), {@code 2.0} and {@code 16.0} (the faults' words), {@code 22} (line 67), and the
   * {@code x} whose {@code 2x} is at expm1's edges of {@code k}, {@code ln2/4}, {@code 3 ln2/4},
   * {@code 39 ln2/4}, {@code 111 ln2/4} and {@code 113 ln2/4}; {@code 1.0} and the special
   * values are in {@code fixedVectors} already.
   */
  static long[] tanhFixedVectors() {
    double ln2 = Math.log(2.0);
    return fixedVectors(fromHi(VarkaMathPort.HX_TINY_55), 2.0, 16.0, fromHi(VarkaMathPort.HX_22),
        ln2 / 4, 3 * ln2 / 4, 39 * ln2 / 4, 111 * ln2 / 4, 113 * ln2 / 4);
  }

  /**
   * The words e_log.c and e_log10.c branch on, in both signs with their 64 neighbours each way:
   * the subnormal and non-finite bounds, {@code 1.0} and its neighbouring binades, the band of
   * {@code i > 0} ({@code 0x6147a} and {@code 0x6b851}), the {@code sqrt(2)} split
   * ({@code 0x6a09c}), the {@code |f| < 2^-20} words around {@code 1.0} and {@code 0.5}, and the
   * subnormals' bottom and top - with the special values. Both ports take the same vectors.
   */
  static long[] logFixedVectors() {
    return fixedVectors(fromHi(0x3ff00000 | (int) VarkaMathPort.HX_BAND_LO),
        fromHi(0x3ff00000 | (int) VarkaMathPort.HX_BAND_HI), fromHi(0x3ff6a09c),
        fromHi(0x3fe6a09c), fromHi(0x3ff00002), fromHi(0x3feffffe), fromHi(0x3fe00002),
        fromHi(0x3fdffffe), fromHi(0x000fffff), fromHi(0x7fefffff), 2.0, 0.5, 10.0, 0.1,
        Math.sqrt(2.0), 0x1p-1060);
  }

  /**
   * The words s_log1p.c branches on, in both signs with their 64 neighbours each way: {@code
   * sqrt(2)-1}, the {@code k = 0} path's negative end, {@code 2^-29}, {@code 2^-54} and {@code
   * 2^53}, and the {@code x} whose {@code u = 1+x} sits at {@code u}'s {@code sqrt(2)} split
   * (below 1, and in {@code [2, 4)} on the general path) or at a power of two, and {@code
   * vfdlibm}'s four L12 witnesses, where the {@code hu == 0} short path and the general path
   * differ - with the special values, which give {@code -1} (from {@code +-1}) and the non-finite
   * bound ({@code +inf}, beside {@code DBL_MAX}).
   */
  static long[] log1pFixedVectors() {
    return fixedVectors(fromHi(VarkaMathPort.HX_BELOW_SQRT2_M1),
        fromHi(VarkaMathPort.HX_NEGATIVE_K_ZERO), fromHi(VarkaMathPort.AX_TINY),
        fromHi(VarkaMathPort.AX_TINIEST), fromHi(VarkaMathPort.HX_HUGE),
        fromHi(0x7fefffff), fromHi(0x3ff6a09e) - 1.0, fromHi(0x3fe6a09e) - 1.0,
        fromHi(0x4006a09e) - 1.0, 3.0, 7.0,
        0.5, 0x1p52, Math.sqrt(2.0) - 1.0,
        Double.longBitsToDouble(0x3feffffd_05263833L),
        Double.longBitsToDouble(0x3ff00001_6fcd0162L),
        Double.longBitsToDouble(0xbfe00001_2cac6e81L),
        Double.longBitsToDouble(0xbfdffffe_92ae1567L));
  }

  /**
   * {@code edges} in both signs with their 64 neighbours each way, and SLEEF's special values with
   * their neighbours: NaNs of both signs and several payloads, both infinities,
   * {@code +-DBL_MAX}, {@code +-DBL_MIN}, {@code +-denorm_min}, both zeros and {@code +-1}.
   */
  private static long[] fixedVectors(double... thresholds) {
    var all = new ArrayList<Double>();
    for (double t : thresholds) {
      all.add(t);
    }
    for (double v : new double[] {Double.MAX_VALUE, Double.MIN_NORMAL, Double.MIN_VALUE, 0.0,
        1.0}) {
      all.add(v);
    }
    var bits = new ArrayList<Long>();
    for (double e : all) {
      for (double signed : new double[] {e, -e}) {
        long b = Double.doubleToRawLongBits(signed);
        for (int k = -64; k <= 64; k++) {
          bits.add(b + k);
        }
      }
    }
    for (long nan : new long[] {0x7ff8000000000000L, 0xfff8000000000000L, 0x7ff8000000000001L,
        0xfff800000000beefL, 0x7ff0000000000001L, 0xfff0000000000001L, 0x7fffffffffffffffL,
        0xffffffffffffffffL}) {
      bits.add(nan);
    }
    return bits.stream().mapToLong(Long::longValue).toArray();
  }

  private static final List<IntPredicate> NULL_PATTERNS = List.of(
      i -> false, i -> i % 5 == 0, i -> i % 2 == 1, i -> true);

  @Test
  @DisplayName("each port's kernel answers the oracles' bits on its fixed vectors, over nulls, "
      + "lengths, three widths")
  void fixedVectorsAnswerTheOracles() {
    var failures = new ArrayList<String>();
    for (Fn fn : FUNCTIONS) {
      fixedVectorFailures(fn, failures);
    }
    assertEquals(List.of(), failures);
  }

  private static void fixedVectorFailures(Fn fn, List<String> failures) {
    long[] vectors = fn.fixed();
    long[][] refs = references(fn, vectors, vectors.length);
    var variants = List.of(portBase().withLanesOverride(2), portBase().withLanesOverride(4),
        portBase().withLanesOverride(8));
    for (VarkaEmitOptions options : variants) {
      String lanes = options.canonical();
      try (Kernel k = new Kernel(fn.build(), options)) {
        for (int length : new int[] {1, 7, 33, vectors.length}) {
          for (int p = 0; p < NULL_PATTERNS.size(); p++) {
            IntPredicate isNull = NULL_PATTERNS.get(p);
            try (Arena arena = Arena.ofConfined()) {
              Col x = VarkaEmitterFixtures.makeLongInput(arena, length, isNull,
                  i -> vectors[i], true);
              Col y = VarkaEmitterFixtures.makeLongInput(arena, length, i -> false, i -> 0L,
                  false);
              Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
              k.run(x, y, out, length);
              for (int i = 0; i < length; i++) {
                String where = "options '" + lanes + "', length " + length + ", pattern " + p
                    + ", row " + i;
                if (valid(out, i) == isNull.test(i)) {
                  failures.add(where + ": validity " + valid(out, i));
                } else if (!isNull.test(i)) {
                  compare(fn, where, vectors[i],
                      out.data().get(ValueLayout.JAVA_LONG, i * 8L), refs, i, failures);
                }
              }
            }
          }
        }
      }
    }
  }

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

  private static void collect(VarkaVectorIR node, Set<VarkaVectorIR> seen) {
    if (seen.add(node)) {
      for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
        collect(child, seen);
      }
    }
  }

  @Test
  @DisplayName("sinh's and cosh's trees hold one expm1Core node, shared under CSE")
  void sinhAndCoshShareTheExpm1Core() {
    var port = new VarkaMathPort(new VarkaMathPort.Table());
    var ax = VarkaMathPort.fromBits(port.absBits(VarkaMathPort.bits(X)));
    VarkaVectorIR core = port.expm1Core(ax, VarkaMathPort.Fault.NONE);
    var sinhNodes = new HashSet<VarkaVectorIR>();
    var coshNodes = new HashSet<VarkaVectorIR>();
    var coreNodes = new HashSet<VarkaVectorIR>();
    collect(port.sinh(X), sinhNodes);
    collect(port.cosh(X), coshNodes);
    collect(core, coreNodes);
    assertTrue(sinhNodes.containsAll(coreNodes), "sinh holds the core");
    assertTrue(coshNodes.containsAll(coreNodes), "cosh holds the core");
    // The whole expm1 holds the core as a subtree, so only its own root tells it from the core
    // under the tiny return, which is all cosh reads.
    assertFalse(coshNodes.contains(port.expm1(ax)), "cosh holds the whole expm1");
    var both = new HashSet<>(sinhNodes);
    both.addAll(coshNodes);
    // The shared nodes are counted once: the union is smaller than the two trees by at least
    // the core's nodes.
    assertTrue(both.size() <= sinhNodes.size() + coshNodes.size() - coreNodes.size(),
        "union " + both.size() + " of " + sinhNodes.size() + " and " + coshNodes.size()
            + " with a core of " + coreNodes.size());
  }

  @Test
  @DisplayName("each port is deeper than a projection's cap, which its auto cap admits")
  void depthIsWithinThePortCap() {
    var defaults = VarkaEmitOptions.DEFAULTS;
    for (Fn fn : FUNCTIONS) {
      var root = fn.build().root();
      int d = depth(root, new HashMap<>());
      assertTrue(d > VarkaEmitBudget.MAX_CHAIN_DEPTH && d <= VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH,
          "the " + fn.name() + " port's depth is " + d);
      assertEquals(VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH,
          VarkaEmitBudget.chainDepthCap(defaults, root));
      assertEquals(16, VarkaEmitBudget.chainDepthCap(defaults.withMaxChainDepth(16), root));
      // The tree passes the compiler's mirror at the default and fails it at 16.
      assertTrue(VarkaLoopEmitter.fitsBudgets(List.of(root), 1, defaults));
      assertFalse(VarkaLoopEmitter.fitsBudgets(List.of(root), 1,
          defaults.withMaxChainDepth(16)));
    }
    // A tree without a port keeps the lane's cap.
    assertEquals(VarkaEmitBudget.MAX_CHAIN_DEPTH, VarkaEmitBudget.chainDepthCap(defaults, X));
  }

  @Test
  @DisplayName("each port is Spark's bits on JDK 25 and on no other version, tanh's on aarch64; "
      + "pow's and atan2's gates are checked here too")
  void answersSparksCallIsTheGate() {
    // Planted JDKs and architectures only: no other test names a JDK number or an architecture.
    for (MathFn fn : List.of(MathFn.SINH, MathFn.COSH, MathFn.ASIN, MathFn.ACOS, MathFn.ATAN,
        MathFn.ATAN2, MathFn.POW, MathFn.EXP, MathFn.EXPM1, MathFn.LOG, MathFn.LOG10,
        MathFn.LOG1P)) {
      assertTrue(VarkaMathPort.answersSparksCall(fn, 25, "amd64"), fn + " on 25, amd64");
      assertTrue(VarkaMathPort.answersSparksCall(fn, 25, "aarch64"), fn + " on 25, aarch64");
      assertFalse(VarkaMathPort.answersSparksCall(fn, 26, "amd64"), fn + " on 26, amd64");
      assertFalse(VarkaMathPort.answersSparksCall(fn, 21, "aarch64"), fn + " on 21, aarch64");
    }
    // Math.tanh is fdlibm on aarch64 and Intel's stub on x86: the port is Spark's bits on the
    // first only.
    assertFalse(VarkaMathPort.answersSparksCall(MathFn.TANH, 25, "amd64"));
    assertTrue(VarkaMathPort.answersSparksCall(MathFn.TANH, 25, "aarch64"));
    assertFalse(VarkaMathPort.answersSparksCall(MathFn.TANH, 26, "amd64"));
    assertFalse(VarkaMathPort.answersSparksCall(MathFn.TANH, 21, "aarch64"));
  }

  @Test
  @DisplayName("of(fn, x) builds the port of the function it names and no other's")
  void ofDispatchesToTheFunctionsOwnPort() {
    // A wrong case in of()'s switch would otherwise ship silently: the suites that emit the
    // ports call the named methods directly, so only a dispatch check ties the switch to them.
    for (MathFn fn : List.of(MathFn.SINH, MathFn.COSH, MathFn.ASIN, MathFn.ACOS, MathFn.ATAN,
        MathFn.EXP, MathFn.EXPM1, MathFn.LOG, MathFn.LOG10, MathFn.LOG1P)) {
      VarkaVectorIR direct = switch (fn) {
        case SINH -> new VarkaMathPort(new VarkaMathPort.Table()).sinh(X);
        case COSH -> new VarkaMathPort(new VarkaMathPort.Table()).cosh(X);
        case ASIN -> new VarkaMathPort(new VarkaMathPort.Table()).asin(X);
        case ACOS -> new VarkaMathPort(new VarkaMathPort.Table()).acos(X);
        case ATAN -> new VarkaMathPort(new VarkaMathPort.Table()).atan(X);
        case EXP -> new VarkaMathPort(new VarkaMathPort.Table()).exp(X);
        case EXPM1 -> new VarkaMathPort(new VarkaMathPort.Table()).expm1(X);
        case LOG -> new VarkaMathPort(new VarkaMathPort.Table()).log(X);
        case LOG10 -> new VarkaMathPort(new VarkaMathPort.Table()).log10(X);
        case LOG1P -> new VarkaMathPort(new VarkaMathPort.Table()).log1p(X);
        default -> fail(fn + " has no one-operand port");
      };
      assertEquals(direct, new VarkaMathPort(new VarkaMathPort.Table()).of(fn, X),
          fn + ": of() built another function's port");
    }
  }

  @Test
  @DisplayName("a port stops at the port cap, 64 levels, and its bytes are far under the budget")
  void portStopsAtTheCap() {
    var table = new VarkaMathPort.Table();
    var port = new VarkaMathPort(table);
    VarkaVectorIR root = port.exp(X);
    int d = depth(root, new HashMap<>());
    int added = 0;
    var defaults = VarkaEmitOptions.DEFAULTS;
    // Add one level at a time until the compiler's mirror declines: the stop is the cap.
    while (true) {
      VarkaVectorIR next = VarkaMathPort.add(root, port.lit(1.0));
      if (!VarkaLoopEmitter.fitsBudgets(List.of(next), 1, defaults)) {
        break;
      }
      root = next;
      added++;
    }
    assertEquals(VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH, d + added);
    // The deepest tree the cap admits emits, and its largest method is far under the byte budget.
    var emitted = VarkaEmitterFixtures.emit(List.of(root), 2, table.values().length, defaults);
    int largest = VarkaEmittedClass.measure(emitted.bytes()).codeLength().values().stream()
        .mapToInt(Integer::intValue).max().orElse(0);
    assertTrue(largest < defaults.methodByteBudget(), "largest method " + largest + " bytes");
    // One level more is declined by the emitter itself, with the cap's value in its name.
    VarkaVectorIR over = VarkaMathPort.add(root, port.lit(1.0));
    var e = assertThrows(IllegalArgumentException.class,
        () -> VarkaEmitterFixtures.emit(List.of(over), 2, table.values().length, defaults));
    assertTrue(e.getMessage().contains("MAX_CHAIN_DEPTH=64"), e.getMessage());
  }

  @Test
  @DisplayName("each port is declined, with the op cap's name, in the form without a byte "
      + "budget")
  void portsDeclinedWithoutAByteBudget() {
    var options = portBase().withMethodByteBudget(0);
    for (Fn fn : FUNCTIONS) {
      var built = fn.build();
      assertFalse(VarkaLoopEmitter.fitsBudgets(List.of(built.root()), 1, options), fn.name());
      var e = assertThrows(IllegalArgumentException.class, () -> VarkaEmitterFixtures.emit(
          List.of(built.root()), 2, built.lits().length, options), fn.name());
      assertTrue(e.getMessage().contains("MAX_FUSED_NODES=64"), e.getMessage());
    }
  }

  @Test
  @DisplayName("the reference evaluator answers StrictMath's bits on each port's tree")
  void referenceEvaluatesThePorts() {
    var failures = new ArrayList<String>();
    for (Fn fn : FUNCTIONS) {
      Built built = fn.build();
      long[] vectors = fn.fixed();
      var rnd = new SplittableRandom(0x345bL);
      for (int i = 0; i < vectors.length + 4000 && failures.size() < 10; i++) {
        long x = i < vectors.length ? vectors[i] : draw(fn, i % 4, rnd);
        var got = VarkaReference.mixedValue(built.root(), new long[] {x, 0L},
            new boolean[] {false, false}, new int[0], built.lits());
        long want = Double.doubleToRawLongBits(
            fn.strict().applyAsDouble(Double.longBitsToDouble(x)));
        if (got.isEmpty() || got.getAsLong() != want) {
          failures.add(fn.name() + "(" + hex(Double.longBitsToDouble(x)) + "): want "
              + hex(Double.longBitsToDouble(want)) + ", reference " + got);
        }
      }
      var none = VarkaReference.mixedValue(built.root(), new long[] {0L, 0L},
          new boolean[] {true, false}, new int[0], built.lits());
      assertTrue(none.isEmpty(), fn.name() + " of a null is null, not " + none);
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("D2I answers Java's (int) of a double, NaN, the infinities and the int range's "
      + "edges included, at three widths")
  void d2iIsJavasCast() {
    var vectors = new ArrayList<Long>();
    for (double e : new double[] {0.0, 0.5, 1.0, 0x1p31, 0x1p31 - 1, 0x1p32, 1e300,
        Double.POSITIVE_INFINITY, Double.MIN_VALUE}) {
      for (double v : new double[] {e, -e}) {
        for (int k = -3; k <= 3; k++) {
          vectors.add(Double.doubleToRawLongBits(v) + k);
        }
      }
    }
    vectors.add(0x7ff8000000000000L);
    vectors.add(0xfff800000000beefL);
    // As a long value, so the int is read by a consumer, the way a port reads its k.
    VarkaVectorIR root = new VarkaVectorIR.WidenLane(
        new VarkaVectorIR.ConvertLane(X, LaneType.INT), LaneType.LONG);
    var failures = new ArrayList<String>();
    for (int lanes : new int[] {2, 4, 8}) {
      try (Kernel k = new Kernel(new Built(root, new long[0]), lanes);
           Arena arena = Arena.ofConfined()) {
        int n = vectors.size();
        Col x = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, vectors::get, false);
        Col y = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, i -> 0L, false);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, n);
        k.run(x, y, out, n);
        for (int i = 0; i < n; i++) {
          double v = Double.longBitsToDouble(vectors.get(i));
          long got = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
          if (got != (int) v) {
            failures.add(lanes + " lanes: (int) " + hex(v) + " is " + (int) v + ", got " + got);
          }
        }
      }
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("the reduction's k is D2I then I2L at level 2 with two or four baked lanes, "
      + "the assembly at eight or unbaked, and one D2L at level 3")
  void reductionCastShape() {
    Built built = SINH.build();
    var baked = portBase().withValidityByWidth(true);
    for (int level : new int[] {2, 3}) {
      for (int lanes : new int[] {2, 4, 8}) {
        var options = baked.withLanesOverride(lanes).withUseAVX(level);
        String bytes = new String(VarkaEmitterFixtures.emit(List.of(built.root()), 2,
            built.lits().length, options).bytes(), StandardCharsets.ISO_8859_1);
        String where = lanes + " long lanes, level " + level;
        // Level 2 at 128 or 256 bits: the Vector API runs D2L as its Java loop, so k is the C's
        // int, D2I then I2L, two instructions on every AVX2 host. At eight lanes the int
        // species would be the 512-bit one of twice the long lane count, which answered wrong
        // bits on AVX-512 hosts (row 716), so k keeps the assembly: no D2L name, no int
        // species. Level 3 keeps the one D2L, which is native there.
        boolean intForm = level == 2 && lanes != 8;
        assertEquals(intForm, bytes.contains("D2I"), where + ": D2I");
        assertEquals(intForm, bytes.contains("I2L"), where + ": I2L");
        assertEquals(level == 3, bytes.contains("D2L"), where + ": D2L");
      }
    }
    // An unbaked width may be 512 bits: the assembly again at level 2.
    String unbaked = new String(VarkaEmitterFixtures.emit(List.of(built.root()), 2,
        built.lits().length, portBase().withValidityByWidth(false).withUseAVX(2)).bytes(),
        StandardCharsets.ISO_8859_1);
    assertFalse(unbaked.contains("D2I") || unbaked.contains("D2L"), "an unbaked width at level 2");
  }

  @Test
  @DisplayName("a warmed port kernel allocates nothing a batch, for every one-operand port")
  void warmedPortsAllocateNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    assumeTrue(!VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host()),
        "64-bit masks fall back on this host: the compiler keeps the call");
    // At the unknown level the reduction is a D2L, which boxes on a host without AVX512DQ.
    assumeTrue(portBase().convertsFallBack() || !VarkaHostIsa.conversionsFallBack(),
        "an unknown level on a host with no D2L instruction: the D2L boxes");
    // The engine runs this before its first vector code, so that the JDK's shared Vector API
    // templates are profiled as the many-operator methods they are. A test that loads kernels
    // through the fixtures does not pass through the engine's entry points: without it the
    // first kernels' operators shape the templates' profiles and trap counts, and a later
    // kernel's compile can keep a virtual call that leaves a blend's box on the heap (an
    // 80-byte double[8] an iteration, sampled at blendTemplate, on 4-core runners).
    VarkaVectorTemplateWarmup.beforeVectorCode();
    var failures = new ArrayList<String>();
    for (Fn fn : FUNCTIONS) {
      try (Kernel k = new Kernel(fn.build(), 0); Arena arena = Arena.ofConfined()) {
        int rows = 1024;
        int batches = 2000;
        var rnd = new SplittableRandom(0x761cL);
        Col x = VarkaEmitterFixtures.makeLongInput(arena, rows, i -> false, i -> 0L, false);
        Col y = VarkaEmitterFixtures.makeLongInput(arena, rows, i -> false, i -> 0L, false);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, rows);
        // The function's finite-result range, with every fourth row a uniform bit pattern.
        for (int i = 0; i < rows; i++) {
          x.data().set(ValueLayout.JAVA_LONG, i * 8L, draw(fn, i % 4 == 0 ? 0 : 1, rnd));
        }
        long allocated = Long.MAX_VALUE;
        for (int round = 0; round < 6
            && VarkaAllocationSampler.suspect(allocated, rows * batches); round++) {
          for (int b = 0; b < 20000; b++) {
            k.run(x, y, out, rows);
          }
          long before = VarkaAllocationSampler.allocatedBytes();
          for (int b = 0; b < batches; b++) {
            k.run(x, y, out, rows);
          }
          allocated = VarkaAllocationSampler.allocatedBytes() - before;
        }
        if (VarkaAllocationSampler.suspect(allocated, rows * batches)) {
          failures.add(fn.name() + ": " + allocated + " bytes over " + batches + " batches of "
              + rows + " rows, " + (double) allocated / (rows * batches) + " a row, from "
              + allocationSites(() -> {
                for (int b = 0; b < 2000; b++) {
                  k.run(x, y, out, rows);
                }
              }));
        }
      }
    }
    assertEquals(List.of(), failures);
  }

  /**
   * Where {@code batches} allocates, for a failure's message only: the top frames and classes
   * of JFR's allocation samples on this thread, heaviest first. It decides nothing, so a JVM
   * that cannot record says so and the assertion stands.
   */
  private static String allocationSites(Runnable batches) {
    Path file = null;
    try (Recording recording = new Recording()) {
      recording.enable("jdk.ObjectAllocationSample").withStackTrace().with("throttle", "5000/s");
      recording.start();
      batches.run();
      recording.stop();
      file = Files.createTempFile("varka-alloc", ".jfr");
      recording.dump(file);
      String me = Thread.currentThread().getName();
      Map<String, Long> bytes = new HashMap<>();
      for (RecordedEvent e : RecordingFile.readAllEvents(file)) {
        if (e.getThread() == null || !me.equals(e.getThread().getJavaName())
            || e.getStackTrace() == null) {
          continue;
        }
        var site = new StringBuilder(e.getClass("objectClass").getName());
        var frames = e.getStackTrace().getFrames();
        for (int i = 0; i < Math.min(4, frames.size()); i++) {
          var m = frames.get(i).getMethod();
          site.append(" < ").append(m.getType().getName()).append('.').append(m.getName())
              .append(':').append(frames.get(i).getLineNumber());
        }
        bytes.merge(site.toString(), e.getLong("weight"), Long::sum);
      }
      return bytes.entrySet().stream()
          .sorted(Map.Entry.<String, Long>comparingByValue().reversed()).limit(4)
          .map(en -> en.getValue() + " B sampled: " + en.getKey())
          .collect(java.util.stream.Collectors.joining("; ", "[", "]"));
    } catch (Exception | LinkageError e) {
      return "[no allocation sites: " + e + "]";
    } finally {
      if (file != null) {
        try {
          Files.deleteIfExists(file);
        } catch (java.io.IOException ignored) {
          // A leftover temporary file does not matter to a failure message.
        }
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // atan2, from e_atan2.c: the two-operand port
  // -------------------------------------------------------------------------------------------

  /** The atan2 port's root with its literal table, over {@link #AY} and {@link #AX} plus 0.0. */
  private static Built atan2Built(VarkaMathPort.Fault fault) {
    var table = new VarkaMathPort.Table();
    var port = new VarkaMathPort(table);
    VarkaVectorIR y = VarkaMathPort.add(AY, port.lit(0.0));
    VarkaVectorIR x = VarkaMathPort.add(AX, port.lit(0.0));
    return new Built(port.atan2(y, x, fault), table.values());
  }

  /** vfdlibm's blended atan2, reached by reflection: its class is package-private. */
  private static Method atan2BlendedArm() {
    try {
      Method m = Class.forName("io.github.vecbricks.vfdlibm.Atan2")
          .getDeclaredMethod("atan2Blended", DoubleVector.class, DoubleVector.class,
              VectorMask.class);
      m.setAccessible(true);
      return m;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final Method ATAN2_BLENDED = atan2BlendedArm();

  /**
   * The two references of each lane's pair, as raw bits, over Spark's {@code + 0.0} operands:
   * {@code Math.atan2(y + 0.0, x + 0.0)} and vfdlibm's blended {@code Atan2} arm.
   */
  private static long[][] atan2References(long[] ys, long[] xs, int length) {
    long[] strict = new long[length];
    long[] blended = new long[length];
    int width = SPECIES.length();
    double[] yv = new double[width];
    double[] xv = new double[width];
    double[] out = new double[width];
    for (int base = 0; base < length; base += width) {
      for (int j = 0; j < width; j++) {
        boolean in = base + j < length;
        yv[j] = in ? Double.longBitsToDouble(ys[base + j]) + 0.0 : 0.0;
        xv[j] = in ? Double.longBitsToDouble(xs[base + j]) + 0.0 : 0.0;
      }
      DoubleVector y = DoubleVector.fromArray(SPECIES, yv, 0);
      DoubleVector x = DoubleVector.fromArray(SPECIES, xv, 0);
      try {
        ((DoubleVector) ATAN2_BLENDED.invoke(null, y, x, null)).intoArray(out, 0);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
      for (int j = 0; j < width && base + j < length; j++) {
        strict[base + j] = Double.doubleToRawLongBits(Math.atan2(yv[j], xv[j]));
        blended[base + j] = Double.doubleToRawLongBits(out[j]);
      }
    }
    return new long[][] {strict, blended};
  }

  /** The two oracles' names, in the order {@link #atan2References} returns them. */
  private static final String[] ATAN2_ORACLES = {"Math.atan2", "vfdlibm's Atan2"};

  /**
   * Adds a line per oracle {@code got} differs from at row {@code i}, up to ten in all. Two NaNs
   * of different bits are one answer (row 356's open two-NaN lane): {@code x+y} on a scalar and
   * on a vector may keep either payload.
   */
  private static void compareAtan2(String where, long y, long x, long got, long[][] refs, int i,
      List<String> failures) {
    for (int o = 0; o < refs.length && failures.size() < 10; o++) {
      if (refs[o][i] == got
          || (Double.isNaN(Double.longBitsToDouble(refs[o][i]))
              && Double.isNaN(Double.longBitsToDouble(got)))) { // nan-compare: ok, open two-NaN
        continue;
      }
      failures.add(where + ": atan2(" + hex(Double.longBitsToDouble(y)) + ", "
          + hex(Double.longBitsToDouble(x)) + ") " + ATAN2_ORACLES[o] + " "
          + hex(Double.longBitsToDouble(refs[o][i])) + ", kernel "
          + hex(Double.longBitsToDouble(got)));
    }
  }

  /** Draw {@code d} of a pair: uniform bits; both finite in [-2, 2]; magnitudes; specials. */
  private static void drawAtan2(int d, SplittableRandom rnd, long[] ys, long[] xs, int i) {
    switch (d) {
      case 0 -> {
        ys[i] = rnd.nextLong();
        xs[i] = rnd.nextLong();
      }
      case 1 -> {
        ys[i] = Double.doubleToRawLongBits(rnd.nextDouble(-2.0, 2.0));
        xs[i] = Double.doubleToRawLongBits(rnd.nextDouble(-2.0, 2.0));
      }
      case 2 -> {
        ys[i] = Double.doubleToRawLongBits((rnd.nextBoolean() ? 1 : -1)
            * Math.scalb(1.0 + rnd.nextDouble(), rnd.nextInt(-1074, 1025)));
        xs[i] = Double.doubleToRawLongBits((rnd.nextBoolean() ? 1 : -1)
            * Math.scalb(1.0 + rnd.nextDouble(), rnd.nextInt(-1074, 1025)));
      }
      case 3 -> {
        ys[i] = Double.doubleToRawLongBits(
            ATAN2_SPECIALS[rnd.nextInt(ATAN2_SPECIALS.length)]);
        xs[i] = Double.doubleToRawLongBits(
            ATAN2_SPECIALS[rnd.nextInt(ATAN2_SPECIALS.length)]);
      }
      default -> throw new IllegalArgumentException("draw " + d);
    }
  }

  /** The kernel's mismatches over the four draws, the first few listed; both operands drawn. */
  private static long sampledAtan2Mismatches(Built built, List<String> firstFew) {
    long mismatches = 0;
    var rnd = new SplittableRandom(0x345b2L);
    try (Kernel k = new Kernel(built, portBase()); Arena arena = Arena.ofConfined()) {
      long[] ys = new long[BATCH];
      long[] xs = new long[BATCH];
      Col y = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> 0L, false);
      Col x = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> 0L, false);
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, BATCH);
      int perDraw = Math.max(1, SAMPLES / 4 / BATCH);
      for (int d = 0; d < 4; d++) {
        for (int b = 0; b < perDraw; b++) {
          for (int i = 0; i < BATCH; i++) {
            drawAtan2(d, rnd, ys, xs, i);
            y.data().set(ValueLayout.JAVA_LONG, i * 8L, ys[i]);
            x.data().set(ValueLayout.JAVA_LONG, i * 8L, xs[i]);
          }
          k.run(y, x, out, BATCH);
          long[][] refs = atan2References(ys, xs, BATCH);
          for (int i = 0; i < BATCH; i++) {
            long got = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
            var lines = new ArrayList<String>();
            compareAtan2("draw " + d, ys[i], xs[i], got, refs, i, lines);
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
  @DisplayName("atan2's port answers Math.atan2's and vfdlibm's bits on every sampled pair")
  void atan2SampledDifferential() {
    var firstFew = new ArrayList<String>();
    long n = sampledAtan2Mismatches(atan2Built(VarkaMathPort.Fault.NONE), firstFew);
    assertEquals(0L, n, "atan2: " + n + " mismatches, " + firstFew);
  }

  /**
   * The pairs at every threshold: each of the C's magnitudes and the axes in both signs with 64
   * neighbours each way, paired with representative values of the other operand, and every
   * pairing of the zeros, the infinities and the diagonals, with NaNs of several payloads.
   */
  static long[][] atan2FixedPairs() {
    double[] thresholds = {0.0, 1.0, Math.scalb(1.0, 60), Math.scalb(1.0, 61),
        Math.scalb(1.0, 66), Double.MAX_VALUE, Double.MIN_NORMAL, Double.MIN_VALUE,
        Double.POSITIVE_INFINITY};
    double[] reps = {1.0, -1.0, 0.5, -0.5, Math.scalb(1.0, 62), Math.scalb(1.0, -62),
        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0.0, -0.0, Double.MAX_VALUE,
        Double.MIN_VALUE};
    var pairs = new ArrayList<long[]>();
    for (double t : thresholds) {
      for (double signed : new double[] {t, -t}) {
        long b = bits(signed);
        for (int k = -64; k <= 64; k++) {
          long tb = b + k;
          for (double r : reps) {
            pairs.add(new long[] {tb, bits(r)});
            pairs.add(new long[] {bits(r), tb});
          }
        }
      }
    }
    double[] specials = {0.0, -0.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1.0, -1.0,
        Double.NaN, Double.MIN_VALUE, -Double.MIN_VALUE};
    for (double y : specials) {
      for (double x : specials) {
        pairs.add(new long[] {bits(y), bits(x)});
      }
    }
    long[] nans = {0x7ff8000000000000L, 0xfff8000000000000L, 0x7ff8000000000001L,
        0xfff0000000000001L, 0x7fffffffffffffffL};
    for (long nan : nans) {
      for (double other : new double[] {1.0, -1.0, 0.0, -0.0, Double.POSITIVE_INFINITY,
          Double.NEGATIVE_INFINITY}) {
        pairs.add(new long[] {nan, bits(other)});
        pairs.add(new long[] {bits(other), nan});
        pairs.add(new long[] {nan, nan});
      }
    }
    return pairs.toArray(long[][]::new);
  }

  @Test
  @DisplayName("atan2's port answers the oracles' bits on its fixed pairs, over nulls, lengths, "
      + "three widths")
  void atan2FixedVectorsAnswerTheOracles() {
    long[][] pairs = atan2FixedPairs();
    int n = pairs.length;
    long[] ys = new long[n];
    long[] xs = new long[n];
    for (int i = 0; i < n; i++) {
      ys[i] = pairs[i][0];
      xs[i] = pairs[i][1];
    }
    long[][] refs = atan2References(ys, xs, n);
    var failures = new ArrayList<String>();
    var variants = List.of(portBase().withLanesOverride(2), portBase().withLanesOverride(4),
        portBase().withLanesOverride(8));
    for (VarkaEmitOptions options : variants) {
      String lanes = options.canonical();
      try (Kernel k = new Kernel(atan2Built(VarkaMathPort.Fault.NONE), options)) {
        for (int length : new int[] {1, 7, 33, n}) {
          for (int p = 0; p < NULL_PATTERNS.size(); p++) {
            IntPredicate yNull = NULL_PATTERNS.get(p);
            IntPredicate xNull = NULL_PATTERNS.get((p + 1) % NULL_PATTERNS.size());
            try (Arena arena = Arena.ofConfined()) {
              Col y = VarkaEmitterFixtures.makeLongInput(arena, length, yNull, i -> ys[i], true);
              Col x = VarkaEmitterFixtures.makeLongInput(arena, length, xNull, i -> xs[i], true);
              Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
              k.run(y, x, out, length);
              for (int i = 0; i < length && failures.size() < 20; i++) {
                String where = "options '" + lanes + "', length " + length + ", pattern " + p
                    + ", row " + i;
                boolean nullLane = yNull.test(i) || xNull.test(i);
                if (valid(out, i) == nullLane) {
                  failures.add(where + ": validity " + valid(out, i) + ", expected "
                      + !nullLane);
                } else if (!nullLane) {
                  compareAtan2(where, ys[i], xs[i],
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
  @DisplayName("atan2's port is deeper than a projection's cap and within a port's, and its "
      + "root passes the compiler's budget")
  void atan2DepthIsWithinThePortCap() {
    var defaults = VarkaEmitOptions.DEFAULTS;
    VarkaVectorIR root = atan2Built(VarkaMathPort.Fault.NONE).root();
    int d = depth(root, new HashMap<>());
    assertTrue(d > VarkaEmitBudget.MAX_CHAIN_DEPTH && d <= VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH,
        "the atan2 port's depth is " + d);
    assertEquals(VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH,
        VarkaEmitBudget.chainDepthCap(defaults, root));
    assertTrue(VarkaLoopEmitter.fitsBudgets(List.of(root), 2, defaults),
        "the atan2 port's depth is " + d);
  }

  @Test
  @DisplayName("the reference evaluator answers Math.atan2's bits on atan2's tree and null for "
      + "a null operand")
  void atan2ReferenceEvaluatesThePort() {
    Built built = atan2Built(VarkaMathPort.Fault.NONE);
    long[][] pairs = atan2FixedPairs();
    var failures = new ArrayList<String>();
    for (int i = 0; i < pairs.length && failures.size() < 10; i++) {
      long[] row = {pairs[i][0], pairs[i][1]};
      var got = VarkaReference.mixedValue(built.root(), row,
          new boolean[] {false, false}, new int[0], built.lits());
      long want = bits(Math.atan2(Double.longBitsToDouble(pairs[i][0]) + 0.0,
          Double.longBitsToDouble(pairs[i][1]) + 0.0));
      boolean same = got.isPresent() && (got.getAsLong() == want
          || (Double.isNaN(Double.longBitsToDouble(got.getAsLong()))
              && Double.isNaN(Double.longBitsToDouble(want))));
      if (!same) {
        failures.add("atan2(" + hex(Double.longBitsToDouble(pairs[i][0])) + ", "
            + hex(Double.longBitsToDouble(pairs[i][1])) + "): want "
            + hex(Double.longBitsToDouble(want)) + ", reference " + got);
      }
    }
    assertEquals(List.of(), failures);
    for (boolean[] nulls : new boolean[][] {{true, false}, {false, true}, {true, true}}) {
      var none = VarkaReference.mixedValue(built.root(), new long[] {0L, 0L}, nulls, new int[0],
          built.lits());
      assertTrue(none.isEmpty(), "atan2 of " + java.util.Arrays.toString(nulls) + " is null, not "
          + none);
    }
  }

  /** atan2's planted faults: each must make a wrong lane somewhere. */
  private static void atan2PlantedFaultsAreCaught() {
    long[][] pairs = atan2FixedPairs();
    int n = pairs.length;
    long[] ys = new long[n];
    long[] xs = new long[n];
    for (int i = 0; i < n; i++) {
      ys[i] = pairs[i][0];
      xs[i] = pairs[i][1];
    }
    long[][] refs = atan2References(ys, xs, n);
    for (VarkaMathPort.Fault fault : ATAN2_FAULTS) {
      long bad = 0;
      try (Kernel k = new Kernel(atan2Built(fault), 0); Arena arena = Arena.ofConfined()) {
        Col y = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, i -> ys[i], false);
        Col x = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, i -> xs[i], false);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, n);
        k.run(y, x, out, n);
        for (int i = 0; i < n; i++) {
          long got = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
          if (refs[0][i] != got
              && !(Double.isNaN(Double.longBitsToDouble(refs[0][i]))
                  && Double.isNaN(Double.longBitsToDouble(got)))) { // nan-compare: ok, open two-NaN
            bad++;
          }
        }
      }
      if (bad == 0) {
        bad = sampledAtan2Mismatches(atan2Built(fault), new ArrayList<>());
      }
      assertTrue(bad > 0, "atan2: " + fault + " went unseen");
    }
  }

  // -------------------------------------------------------------------------------------------
  // hypot, from e_hypot.c: the two-operand port with no per-lane call
  // -------------------------------------------------------------------------------------------

  /** hypot's operands, both double columns, read at the long lane by the port's bits. */
  private static final ColumnRef HX = new ColumnRef(0, LaneType.DOUBLE);
  private static final ColumnRef HY = new ColumnRef(1, LaneType.DOUBLE);

  /** The port's six planted faults, one for each of {@code Hypot}'s. */
  private static final List<VarkaMathPort.Fault> HYPOT_FAULTS = List.of(
      VarkaMathPort.Fault.HYPOT_DROP_EARLY_RETURN, VarkaMathPort.Fault.HYPOT_REFRESHED_WORDS,
      VarkaMathPort.Fault.HYPOT_DROP_T2, VarkaMathPort.Fault.HYPOT_DROP_Y2,
      VarkaMathPort.Fault.HYPOT_HIGH_WORD_ORDER,
      VarkaMathPort.Fault.HYPOT_DROP_INFINITY_OVER_NAN);

  /** The values draw 3 picks both operands from: the C's thresholds, the zeros and non-finites. */
  private static final double[] HYPOT_SPECIALS = {0.0, -0.0, 1.0, -1.0, Double.MIN_VALUE,
      -Double.MIN_VALUE, Double.MIN_NORMAL, Math.nextDown(Double.MIN_NORMAL), Double.MAX_VALUE,
      -Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN,
      Math.scalb(1.0, 500), Math.scalb(1.0, -500), Math.scalb(1.0, 60), Math.scalb(1.0, -60),
      Math.scalb(1.0, 1023), Math.scalb(1.0, -1022), Math.scalb(1.0, 511), Math.scalb(1.0, -511)};

  /**
   * The base pairs of {@code vfdlibm}'s {@code hard-cases/hypot-coremath.txt}: the numeric facts
   * of CORE-MATH's list of hypot's hard cases (commit 185b7dec, {@code src/binary64/hypot/
   * hypot.wc}, MIT), each a sign-cleared pair, larger magnitude first. Run in both orders and
   * every sign, as the file's 160 lines are.
   */
  private static final long[][] HYPOT_CORE_MATH = {
      {0x001c8b5dbd5e4e60L, 0x000e76df526151ffL}, {0x001dc21e4607bbfdL, 0x000bc42a4026ad04L},
      {0x058dc21e4607bbfdL, 0x05778854804d5a08L}, {0x3fe004b4cf2344aaL, 0x3e4bba8e00dcdea8L},
      {0x3fe1732e04bf1488L, 0x3e40b590d18d9545L}, {0x3fe23810a4fe8244L, 0x3e4112d03efd5b11L},
      {0x3fe4b1ed41047c17L, 0x3e42325be3d7708bL}, {0x3fe6861b3ab0bc67L, 0x3e42fbd51cf7b0bcL},
      {0x3fe82e5c2faa9fdcL, 0x3e43ab7223afd2dbL}, {0x3fe85e5ab86aad3eL, 0x3e6d3456f627eaa7L},
      {0x3fe9a4d68bfabb24L, 0x3e4441841c2157f4L}, {0x3fec74ed9638bc16L, 0x3e455683baa0be4fL},
      {0x3fec8b5dbd5e4e60L, 0x3fdcedbea4c2a3feL}, {0x3fedc21e4607bbfdL, 0x3fd78854804d5a08L},
      {0x3feebb047b11d3ccL, 0x3e462c8eb079b539L}, {0x44d2000000000001L, 0x4338000000000001L},
      {0x44de3ffffffffffdL, 0x4335ffffffffffffL}, {0x7f5c8b5dbd5e4e60L, 0x7f4cedbea4c2a3feL},
      {0x7fdc8b5dbd5e4e60L, 0x7fccedbea4c2a3feL}, {0x7fddc21e4607bbfdL, 0x7fc78854804d5a08L}};

  /**
   * The base pairs of {@code hard-cases/hypot-order.txt} ({@code PROOFS.md} L21): equal high
   * words, where e_hypot.c as written gives other bits for the two orders and
   * {@code StrictMath.hypot} the larger-first answer in both. The first is issue 173's.
   */
  private static final long[][] HYPOT_ORDER = {
      {0x5f201b45bbc5eac3L, 0x5f201b45fffffffeL}, {0x249301acc6fd742aL, 0x249301ac29534f2dL},
      {0x45af3c2129a79ebdL, 0x45af3c21f7227e8bL}, {0x4f55af446add5d68L, 0x4f55af44e1a8bed9L},
      {0x6ad652b1ec2c2983L, 0x6ad652b1acaed420L}, {0x645e1c8bd1191f04L, 0x645e1c8b3f1bcc68L},
      {0x7a31ae064147521bL, 0x7a31ae067b10b19eL}, {0x422ce00033c9e37eL, 0x422ce000743b2ed9L},
      {0x0a524611716b630fL, 0x0a5246114bbef314L}, {0x1dda4f80b2825938L, 0x1dda4f805b98b61bL},
      {0x13846f90bc1efa68L, 0x13846f90e295a3f4L}, {0x06628a43572f12a2L, 0x06628a4375087234L},
      {0x604018a646b1e8b2L, 0x604018a6a3f51c42L}, {0x1f9540137ff2f0f1L, 0x1f95401329bdf887L},
      {0x049f146b078736f6L, 0x049f146bc4fab51eL}, {0x58e1c4ba905d7a28L, 0x58e1c4baf9b921b9L},
      {0x36a84888a64d0c40L, 0x36a84888abd4011eL}, {0x5356b2ca451be407L, 0x5356b2cad099fe19L},
      {0x49c90e5c10be8b79L, 0x49c90e5c9fb45233L}, {0x20b000048fa68fdeL, 0x20b00004ffffffffL}};

  /** hypot's root with its literal table, over {@link #HX} and {@link #HY}. */
  private static Built hypotBuilt(VarkaMathPort.Fault fault) {
    var table = new VarkaMathPort.Table();
    var port = new VarkaMathPort(table);
    return new Built(port.hypot(HX, HY, fault), table.values());
  }

  /**
   * The three references of each pair, as raw bits: {@code StrictMath.hypot}, Spark's
   * {@code Math.hypot} and the library's {@code VFdlibm.hypot} over {@code SPECIES}, the tail
   * padded by zeros.
   */
  private static long[][] hypotReferences(long[] xs, long[] ys, int length) {
    long[] strict = new long[length];
    long[] spark = new long[length];
    long[] library = new long[length];
    int width = SPECIES.length();
    double[] xv = new double[width];
    double[] yv = new double[width];
    double[] out = new double[width];
    for (int base = 0; base < length; base += width) {
      for (int j = 0; j < width; j++) {
        boolean in = base + j < length;
        xv[j] = in ? Double.longBitsToDouble(xs[base + j]) : 0.0;
        yv[j] = in ? Double.longBitsToDouble(ys[base + j]) : 0.0;
      }
      VFdlibm.hypot(DoubleVector.fromArray(SPECIES, xv, 0), DoubleVector.fromArray(SPECIES, yv, 0))
          .intoArray(out, 0);
      for (int j = 0; j < width && base + j < length; j++) {
        strict[base + j] = Double.doubleToRawLongBits(StrictMath.hypot(xv[j], yv[j]));
        spark[base + j] = Double.doubleToRawLongBits(Math.hypot(xv[j], yv[j]));
        library[base + j] = Double.doubleToRawLongBits(out[j]);
      }
    }
    return new long[][] {strict, spark, library};
  }

  private static final String[] HYPOT_ORACLES = {"StrictMath.hypot", "Math.hypot",
      "VFdlibm.hypot"};

  /**
   * Whether {@code got} is the answer {@code want} for the operands {@code x} and {@code y}:
   * the same bits, except a lane of two NaNs, where fdlibm's {@code a+b} keeps either payload and
   * which one varies with the tier (the library's contract and row 356's open lane). A NaN beside
   * a finite value or an infinity is held to the bits.
   */
  private static boolean sameHypot(long x, long y, long want, long got) {
    return want == got || (Double.isNaN(Double.longBitsToDouble(x))
        && Double.isNaN(Double.longBitsToDouble(y))
        && Double.isNaN(Double.longBitsToDouble(want))
        && Double.isNaN(Double.longBitsToDouble(got))); // nan-compare: ok, the open two-NaN lane
  }

  /** Adds a line per oracle {@code got} differs from at row {@code i}, up to ten in all. */
  private static void compareHypot(String where, long x, long y, long got, long[][] refs, int i,
      List<String> failures) {
    for (int o = 0; o < refs.length && failures.size() < 10; o++) {
      if (!sameHypot(x, y, refs[o][i], got)) {
        failures.add(where + ": hypot(" + hex(Double.longBitsToDouble(x)) + ", "
            + hex(Double.longBitsToDouble(y)) + ") " + HYPOT_ORACLES[o] + " "
            + hex(Double.longBitsToDouble(refs[o][i])) + ", kernel "
            + hex(Double.longBitsToDouble(got)));
      }
    }
  }

  private static long hypotNumber(SplittableRandom rnd, int exponent) {
    return Double.doubleToRawLongBits((rnd.nextBoolean() ? 1 : -1)
        * Math.scalb(1.0 + rnd.nextDouble(), exponent));
  }

  /**
   * Draw {@code d} of a pair: 0 uniform bits; 1 two normals within three binades of each other
   * over every exponent, so that both scalings and the medium path are reached; 2 two normals
   * whose exponents differ by 55 to 70, around line 63's ratio of 2^60; 3 the specials; 4 two
   * values of one high word and random low words (L21's equal-high-word class, almost all of
   * which no fault of the order changes), over every exponent including the subnormals.
   */
  private static void drawHypot(int d, SplittableRandom rnd, long[] xs, long[] ys, int i) {
    switch (d) {
      case 0 -> {
        xs[i] = rnd.nextLong();
        ys[i] = rnd.nextLong();
      }
      case 1 -> {
        int e = rnd.nextInt(-1074, 1024);
        xs[i] = hypotNumber(rnd, e);
        ys[i] = hypotNumber(rnd, Math.max(-1074, Math.min(1023, e + rnd.nextInt(-3, 4))));
      }
      case 2 -> {
        int e = rnd.nextInt(-950, 960);
        xs[i] = hypotNumber(rnd, e);
        ys[i] = hypotNumber(rnd, e - rnd.nextInt(55, 71));
      }
      case 3 -> {
        xs[i] = Double.doubleToRawLongBits(HYPOT_SPECIALS[rnd.nextInt(HYPOT_SPECIALS.length)]);
        ys[i] = Double.doubleToRawLongBits(HYPOT_SPECIALS[rnd.nextInt(HYPOT_SPECIALS.length)]);
      }
      case 4 -> {
        long high = rnd.nextLong() & 0xffffffff00000000L;
        long mask = rnd.nextBoolean() ? 0xffffffffL : 0xfL;
        xs[i] = high | (rnd.nextLong() & mask);
        ys[i] = high | (rnd.nextLong() & mask);
      }
      default -> throw new IllegalArgumentException("draw " + d);
    }
  }

  private static final int HYPOT_DRAWS = 5;

  /** The kernel's mismatches over the five draws, the first few listed; both operands drawn. */
  private static long sampledHypotMismatches(Built built, List<String> firstFew) {
    long mismatches = 0;
    var rnd = new SplittableRandom(0x751L);
    try (Kernel k = new Kernel(built, portBase()); Arena arena = Arena.ofConfined()) {
      long[] xs = new long[BATCH];
      long[] ys = new long[BATCH];
      Col x = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> 0L, false);
      Col y = VarkaEmitterFixtures.makeLongInput(arena, BATCH, i -> false, i -> 0L, false);
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, BATCH);
      int perDraw = Math.max(1, SAMPLES / HYPOT_DRAWS / BATCH);
      for (int d = 0; d < HYPOT_DRAWS; d++) {
        for (int b = 0; b < perDraw; b++) {
          for (int i = 0; i < BATCH; i++) {
            drawHypot(d, rnd, xs, ys, i);
            x.data().set(ValueLayout.JAVA_LONG, i * 8L, xs[i]);
            y.data().set(ValueLayout.JAVA_LONG, i * 8L, ys[i]);
          }
          k.run(x, y, out, BATCH);
          long[][] refs = hypotReferences(xs, ys, BATCH);
          for (int i = 0; i < BATCH; i++) {
            var lines = new ArrayList<String>();
            compareHypot("draw " + d, xs[i], ys[i], out.data().get(ValueLayout.JAVA_LONG, i * 8L),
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
  @DisplayName("hypot's port answers StrictMath.hypot's, Math.hypot's and vfdlibm's bits on every "
      + "sampled pair")
  void hypotSampledDifferential() {
    var firstFew = new ArrayList<String>();
    long n = sampledHypotMismatches(hypotBuilt(VarkaMathPort.Fault.NONE), firstFew);
    assertEquals(0L, n, "hypot: " + n + " mismatches, " + firstFew);
  }

  /**
   * The pairs at every threshold of e_hypot.c: each of its magnitudes (the ratio 2^60 against 1.0,
   * the scalings at 2^500 and 2^-500, the subnormal bound and the largest finite) in both signs
   * with 16 neighbours each way, paired in both orders with representative values; every pairing
   * of the zeros, infinities, NaNs and subnormals; NaNs of several payloads; and the hard cases
   * of CORE-MATH and of L21, in every sign and both orders.
   */
  static long[][] hypotFixedPairs() {
    double[] thresholds = {1.0, Math.scalb(1.0, -60), Math.scalb(1.0, -61), Math.scalb(1.0, 500),
        Math.scalb(1.0, -500), Double.MIN_NORMAL, Double.MIN_VALUE, Double.MAX_VALUE,
        Math.scalb(1.0, 499), Math.scalb(1.0, -499)};
    double[] reps = {0.0, -0.0, 1.0, -1.0, Math.scalb(1.0, -60), Math.scalb(1.0, -61),
        Math.scalb(1.0, 500), Math.scalb(1.0, -500), Math.scalb(1.0, 560), Math.scalb(1.0, -560),
        Double.MIN_VALUE, Double.MIN_NORMAL, Double.MAX_VALUE, Double.POSITIVE_INFINITY,
        Double.NaN};
    var pairs = new ArrayList<long[]>();
    for (double t : thresholds) {
      for (double signed : new double[] {t, -t}) {
        long b = bits(signed);
        for (int k = -16; k <= 16; k++) {
          for (double r : reps) {
            pairs.add(new long[] {b + k, bits(r)});
            pairs.add(new long[] {bits(r), b + k});
          }
        }
      }
    }
    double[] specials = {0.0, -0.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1.0,
        -1.0, Double.NaN, Double.MIN_VALUE, -Double.MIN_VALUE, Double.MIN_NORMAL};
    for (double x : specials) {
      for (double y : specials) {
        pairs.add(new long[] {bits(x), bits(y)});
      }
    }
    long[] nans = {0x7ff8000000000000L, 0xfff8000000000000L, 0x7ff8000000000001L,
        0xfff0000000000001L, 0x7fffffffffffffffL};
    for (long nan : nans) {
      for (double other : new double[] {1.0, -1.0, 0.0, -0.0, Double.POSITIVE_INFINITY,
          Double.NEGATIVE_INFINITY, Double.MIN_VALUE}) {
        pairs.add(new long[] {nan, bits(other)});
        pairs.add(new long[] {bits(other), nan});
      }
      for (long other : nans) {
        pairs.add(new long[] {nan, other});
      }
    }
    for (long[][] hard : new long[][][] {HYPOT_CORE_MATH, HYPOT_ORDER}) {
      for (long[] p : hard) {
        for (long signs : new long[] {0L, Long.MIN_VALUE}) {
          for (long signs2 : new long[] {0L, Long.MIN_VALUE}) {
            pairs.add(new long[] {p[0] | signs, p[1] | signs2});
            pairs.add(new long[] {p[1] | signs2, p[0] | signs});
          }
        }
      }
    }
    return pairs.toArray(long[][]::new);
  }

  @Test
  @DisplayName("hypot's port answers the oracles' bits on its fixed pairs and the hard cases, "
      + "over nulls, lengths, three widths")
  void hypotFixedVectorsAnswerTheOracles() {
    long[][] pairs = hypotFixedPairs();
    int n = pairs.length;
    long[] xs = new long[n];
    long[] ys = new long[n];
    for (int i = 0; i < n; i++) {
      xs[i] = pairs[i][0];
      ys[i] = pairs[i][1];
    }
    long[][] refs = hypotReferences(xs, ys, n);
    var failures = new ArrayList<String>();
    var variants = List.of(portBase().withLanesOverride(2), portBase().withLanesOverride(4),
        portBase().withLanesOverride(8));
    for (VarkaEmitOptions options : variants) {
      String lanes = options.canonical();
      try (Kernel k = new Kernel(hypotBuilt(VarkaMathPort.Fault.NONE), options)) {
        for (int length : new int[] {1, 7, 33, n}) {
          for (int p = 0; p < NULL_PATTERNS.size(); p++) {
            IntPredicate xNull = NULL_PATTERNS.get(p);
            IntPredicate yNull = NULL_PATTERNS.get((p + 1) % NULL_PATTERNS.size());
            try (Arena arena = Arena.ofConfined()) {
              Col x = VarkaEmitterFixtures.makeLongInput(arena, length, xNull, i -> xs[i], true);
              Col y = VarkaEmitterFixtures.makeLongInput(arena, length, yNull, i -> ys[i], true);
              Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
              k.run(x, y, out, length);
              for (int i = 0; i < length && failures.size() < 20; i++) {
                String where = "options '" + lanes + "', length " + length + ", pattern " + p
                    + ", row " + i;
                boolean nullLane = xNull.test(i) || yNull.test(i);
                if (valid(out, i) == nullLane) {
                  failures.add(where + ": validity " + valid(out, i) + ", expected "
                      + !nullLane);
                } else if (!nullLane) {
                  compareHypot(where, xs[i], ys[i],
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
  @DisplayName("hypot's port is deeper than a projection's cap and within a port's, and its "
      + "root passes the compiler's budget")
  void hypotDepthIsWithinThePortCap() {
    var defaults = VarkaEmitOptions.DEFAULTS;
    VarkaVectorIR root = hypotBuilt(VarkaMathPort.Fault.NONE).root();
    int d = depth(root, new HashMap<>());
    assertTrue(d > VarkaEmitBudget.MAX_CHAIN_DEPTH && d <= VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH,
        "the hypot port's depth is " + d);
    assertEquals(VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH,
        VarkaEmitBudget.chainDepthCap(defaults, root));
    assertTrue(VarkaLoopEmitter.fitsBudgets(List.of(root), 2, defaults),
        "the hypot port's depth is " + d);
  }

  @Test
  @DisplayName("hypot's port is Spark's bits on JDK 25 and on no other version")
  void hypotAnswersSparksCallIsTheGate() {
    assertTrue(VarkaMathPort.hypotAnswersSparksCall(25));
    assertFalse(VarkaMathPort.hypotAnswersSparksCall(26));
    assertFalse(VarkaMathPort.hypotAnswersSparksCall(21));
  }

  /** hypot's planted faults: each must make a wrong lane somewhere. */
  private static void hypotPlantedFaultsAreCaught() {
    long[][] pairs = hypotFixedPairs();
    int n = pairs.length;
    long[] xs = new long[n];
    long[] ys = new long[n];
    for (int i = 0; i < n; i++) {
      xs[i] = pairs[i][0];
      ys[i] = pairs[i][1];
    }
    long[][] refs = hypotReferences(xs, ys, n);
    for (VarkaMathPort.Fault fault : HYPOT_FAULTS) {
      long bad = 0;
      try (Kernel k = new Kernel(hypotBuilt(fault), 0); Arena arena = Arena.ofConfined()) {
        Col x = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, i -> xs[i], false);
        Col y = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, i -> ys[i], false);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, n);
        k.run(x, y, out, n);
        for (int i = 0; i < n; i++) {
          if (!sameHypot(xs[i], ys[i], refs[0][i], out.data().get(ValueLayout.JAVA_LONG, i * 8L))) {
            bad++;
          }
        }
      }
      if (bad == 0) {
        bad = sampledHypotMismatches(hypotBuilt(fault), new ArrayList<>());
      }
      assertTrue(bad > 0, "hypot: " + fault + " went unseen");
    }
  }

  // -------------------------------------------------------------------------------------------
  // The planted faults
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("each of vfdlibm's planted faults, built into each expansion, fails the "
      + "differential")
  void plantedFaultsAreCaught() {
    var listed = EnumSet.noneOf(VarkaMathPort.Fault.class);
    for (Fn fn : FUNCTIONS) {
      listed.addAll(fn.faults());
      plantedFaultsAreCaught(fn);
    }
    atan2PlantedFaultsAreCaught();
    listed.addAll(ATAN2_FAULTS);
    hypotPlantedFaultsAreCaught();
    listed.addAll(HYPOT_FAULTS);
    // Each fault is built into some port: one a port's list left out would go unseen. The two
    // guard faults are pow's, listed by VarkaPowPortSuite, whose binary port this suite's unary
    // Fn does not take.
    assertEquals(EnumSet.complementOf(EnumSet.of(VarkaMathPort.Fault.NONE,
        VarkaMathPort.Fault.GUARD_ADMITS_NEGATIVE_X,
        VarkaMathPort.Fault.GUARD_MISSES_SUBNORMAL)), listed);
  }

  private static void plantedFaultsAreCaught(Fn fn) {
    long[] vectors = fn.fixed();
    long[][] refs = references(fn, vectors, vectors.length);
    for (VarkaMathPort.Fault fault : fn.faults()) {
      long n = 0;
      try (Kernel k = new Kernel(fn.build(fault), 0); Arena arena = Arena.ofConfined()) {
        Col x = VarkaEmitterFixtures.makeLongInput(arena, vectors.length, i -> false,
            i -> vectors[i], false);
        Col y = VarkaEmitterFixtures.makeLongInput(arena, vectors.length, i -> false, i -> 0L,
            false);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, vectors.length);
        k.run(x, y, out, vectors.length);
        for (int i = 0; i < vectors.length; i++) {
          if (out.data().get(ValueLayout.JAVA_LONG, i * 8L) != refs[0][i]) {
            n++;
          }
        }
      }
      if (n == 0) {
        n = sampledMismatches(fn, fn.build(fault), new ArrayList<>());
      }
      assertTrue(n > 0, fn.name() + ": " + fault + " went unseen");
    }
  }

  @Test
  @DisplayName("a view keeps its child's null lanes and values, at the base width and at two and "
      + "four lanes")
  void viewsKeepTheirChildsNulls() {
    // `hi` reads the double column's bits at the long lane, so the view over a column with null
    // lanes is what is run: a null lane stays null and a valid one is the bits' high word.
    Helper h = helper("hi", p -> p.hi(X), (x, y) -> x >>> 32);
    int n = 1000;
    var rnd = new SplittableRandom(0x345b1L);
    long[] xs = new long[n];
    for (int i = 0; i < n; i++) {
      xs[i] = rnd.nextLong();
    }
    for (int lanes : new int[] {0, 2, 4}) {
      try (Kernel k = new Kernel(new Built(h.root(), h.lits()), lanes);
           Arena arena = Arena.ofConfined()) {
        Col x = VarkaEmitterFixtures.makeLongInput(arena, n, i -> i % 3 == 1, i -> xs[i], false);
        Col y = VarkaEmitterFixtures.makeLongInput(arena, n, i -> false, i -> 0L, false);
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, n);
        k.run(x, y, out, n);
        for (int i = 0; i < n; i++) {
          int bit = out.validity().get(ValueLayout.JAVA_BYTE, i >> 3L) >> (i & 7);
          boolean valid = (bit & 1) != 0;
          int lane = i;
          assertEquals(i % 3 != 1, valid, () -> "validity of lane " + lane + " at " + lanes);
          if (valid) {
            assertEquals(xs[i] >>> 32, out.data().get(ValueLayout.JAVA_LONG, i * 8L),
                "value of lane " + i + " at " + lanes);
          }
        }
      }
    }
  }
}
