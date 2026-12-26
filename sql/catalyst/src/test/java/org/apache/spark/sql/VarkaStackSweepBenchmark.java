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

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

import io.github.vecbricks.vfdlibm.VFdlibm;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.VarkaHyperbolicPortBenchmark.Inputs;
import org.apache.spark.sql.VarkaPowPortBenchmark.PairInputs;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * Times Varka's math kernels at every stack depth of two recursive helpers, in one JVM (row 715,
 * part 715a, {@code VARKA-715.md}). vecbricks/vfdlibm#202 found that on an AVX2 host (an AMD EPYC
 * 7763, JDK 25) one C2-compiled vector kernel runs about twice as slowly at a few narrow stack
 * positions, with the same machine code, so a run at one depth can read a kernel slow or fast by
 * where its frame happens to sit. Two math defaults of milestone 8 are set from such runs; this
 * sweep reads each decisive kernel at 1,024 positions, so that a default reads a median.
 *
 * <p><b>The kernels</b>, over one {@code DOUBLE} column, each emitted as
 * {@code VarkaHyperbolicPortBenchmark} emits its kernels (no lane override): the port inline and
 * the per-lane call of {@code sinh} and of {@code cosh}, the port of {@code exp} (a port with no
 * call), and a control, {@code x * x + x}, with no call and few live vectors. Each is swept on
 * the three classes of {@link VarkaHyperbolicPortBenchmark#inputs()}. At two lanes on x86 the
 * ports are not swept (there a port boxes, and its timings would be the allocator's).
 *
 * <p><b>{@code sin} and {@code cos}</b> (part 774c, {@code VARKA-774.md} 6.1) join them: the
 * Intel port inline and the per-lane {@code Math} call of each, swept, beside the control, on
 * {@link VarkaHyperbolicPortBenchmark#sinCosRuleInputs()}, the ordinary, one-row-in-64-special
 * and every-row-special classes {@code VARKA-357.md} 12.6 reads, and the rule's inputs section
 * gives the call's median over the port's on each.
 *
 * <p><b>{@code pow}</b> joins them (part 715c, {@code VARKA-715.md} 8.3): the port inline,
 * 358f2's expansion with its {@code MathFinish}, and the per-lane {@code StrictMath.pow} call,
 * over the two columns {@code x} and {@code y}. They are emitted with two inputs as
 * {@link VarkaPowPortBenchmark} emits its kernels, and swept on its four classes
 * ({@link VarkaPowPortBenchmark#inputs()}). The ports' two-lane x86 skip above covers this port
 * too.
 *
 * <p><b>Two library arms</b>, at 256 bits only: {@code VFdlibm.atan2} and the package-private
 * {@code Atan2.atan2Guarded}, each a plain loop over the same {@code y} and {@code x} buffers
 * ({@code atan2 common}: both uniform in {@code [-4, 4)}), their raw bits checked equal first.
 * They need {@link VarkaHyperbolicPortBenchmark#INLINE_FLAG} on a timed run. They are a candidate
 * positive control and decide no default.
 *
 * <p><b>The helpers.</b> {@link #descendA} calls itself {@code depth} times and then times
 * {@code reps} drives of the kernel; {@link #descendB} is the same with one more {@code long}.
 * Both stay interpreted ({@link #EXCLUDE_FLAG}; a timed run fails at setup without it), so each
 * level is one interpreter frame of a fixed size, and the extra {@code long} makes B's frame two
 * 8-byte slots larger, so at least one of the two steps is not a multiple of 32 bytes. Over 512
 * depths of such a step every 16-byte position of a 4 KB page is met.
 *
 * <p><b>The reading.</b> A timing is the least of {@link #PASSES} passes, each pass timing every
 * depth of both helpers once, in order, so that one burst of noise cannot hit all four timings of
 * a depth. Per kernel and class the report gives the median over the 1,024 timings, the least,
 * the greatest and the <i>slow depths</i>: those at least {@link #SLOW} times the median. A
 * <i>window</i> is a depth slow in both of two launches at one width, and a slow depth in one
 * launch is <i>noise</i>; a kernel is <i>clear</i> at a width with no window and <i>exposed</i>
 * with one. This class prints no verdict: it takes two runs (715b). The section {@code the rule's
 * inputs} gives, for {@code sinh} and {@code cosh}, the per-lane call's median over the port's
 * on each class, which {@code VARKA-715.md} 3.3 reads in place of the probe's best times; for
 * {@code pow} it gives the same ratio on the three classes {@code VARKA-358.md} 12.6 names (not
 * {@code negative x, y = 3}, which decides nothing).
 *
 * <p><b>Settled first.</b> Each kernel is driven until its dense loops are C2 code, then the
 * timing path (both helpers at depth 0, {@code time}, every drive) runs {@link #WARM_CALLS} times
 * so that it is compiled before depth 0 is read. After each sweep the loops must still be C2
 * code, or a timed run fails.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) runs the reading's self-check, emits and
 * settles every kernel and sweeps depths 0 to 3 of each helper once; it needs no flag. To run
 * this benchmark on a GitHub runner, at 256 and at 128 bits (the shell variable names the flag
 * of {@link #EXCLUDE_FLAG}):
 * <pre>
 *   EXCLUDE="-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaStackSweepBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="$EXCLUDE \
 *     -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaStackSweepBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="-XX:MaxVectorSize=16 $EXCLUDE"
 * </pre>
 * and on the laptop, to check that the helpers stay interpreted (on a host of four lanes the
 * library arms are built, so add {@link VarkaHyperbolicPortBenchmark#INLINE_FLAG} too):
 * <pre>
 *   build/sbt "project catalyst" \
 *     "set Test/javaOptions ++= Seq(\"$EXCLUDE\", \"-XX:+PrintCompilation\")" \
 *     "Test/runMain org.apache.spark.sql.VarkaStackSweepBenchmark"
 * </pre>
 */
public class VarkaStackSweepBenchmark extends VarkaBenchmarkBase {

  /** The JVM flag that keeps the helpers (and the sweep's pass loop) interpreted. */
  static final String EXCLUDE_FLAG =
      "-XX:CompileCommand=exclude,org.apache.spark.sql.VarkaStackSweepBenchmark::descend*";

  /** The depths each helper is swept over; their positions repeat after this many levels. */
  static final int DEPTHS = 512;

  /** Passes over every depth; a depth's timing is the least of them. */
  static final int PASSES = 4;

  /** A depth is slow when its timing is at least this many times the median. */
  static final double SLOW = 1.25;

  /** The nanoseconds one timing takes, about, by the choice of its repeat count. */
  static final long ROUND_NANOS = 1_000_000L;

  private static final int CHUNK = VarkaHyperbolicPortBenchmark.CHUNK;
  private static final int BUFFER_ROWS = VarkaHyperbolicPortBenchmark.BUFFER_ROWS;

  /** Calls of each helper at depth 0 that compile the timing path before the first sweep. */
  private static final int WARM_CALLS = 20_000;

  /** Passes over the buffer a settle drives at a time: the probe's rows an iteration over it. */
  private static final int SETTLE_PASSES = 256;

  /**
   * The classes of {@link VarkaPowPortBenchmark#inputs()} that {@code VARKA-358.md} 12.6 reads a
   * rule on, in their order; its fourth class, {@code negative x, y = 3}, decides nothing.
   */
  private static final int POW_RULE_CLASSES = 3;

  private static final int MIN_WARM_DRIVES = 8;
  private static final double STEADY_FRACTION = 0.3;
  private static final long WARM_WAIT_MILLIS = 30_000;

  private static final VectorSpecies<Double> SPECIES = DoubleVector.SPECIES_PREFERRED;
  private static final ByteOrder ORDER = ByteOrder.nativeOrder();

  /**
   * The kernels, in the report's order: a label, whether it is a port, whether it is swept on the
   * {@code sin} and {@code cos} classes (part 774c) and not the hyperbolic ones, and its root.
   * The control is swept on both sets of classes.
   */
  enum Arm {
    SINH_PORT("sinh, the port inline", true, false, VarkaMathPort::sinh),
    SINH_CALL("sinh, the per-lane call", false, false, (p, x) -> new MathUnary(MathFn.SINH, x)),
    COSH_PORT("cosh, the port inline", true, false, VarkaMathPort::cosh),
    COSH_CALL("cosh, the per-lane call", false, false, (p, x) -> new MathUnary(MathFn.COSH, x)),
    EXP_PORT("exp, the port inline", true, false, VarkaMathPort::exp),
    CONTROL("control, x * x + x", false, false, (p, x) -> new IntArith(IntOp.ADD, Overflow.WRAP,
        new IntArith(IntOp.MUL, Overflow.WRAP, x, x), x)),
    SIN_PORT("sin, the port inline", true, true, VarkaMathPort::sin),
    SIN_CALL("sin, the per-lane call", false, true, (p, x) -> new MathUnary(MathFn.SIN, x)),
    COS_PORT("cos, the port inline", true, true, VarkaMathPort::cos),
    COS_CALL("cos, the per-lane call", false, true, (p, x) -> new MathUnary(MathFn.COS, x));

    final String label;
    final boolean port;
    final boolean trig;
    private final BiFunction<VarkaMathPort, ColumnRef, VarkaVectorIR> root;

    Arm(String label, boolean port, boolean trig,
        BiFunction<VarkaMathPort, ColumnRef, VarkaVectorIR> root) {
      this.label = label;
      this.port = port;
      this.trig = trig;
      this.root = root;
    }

    /** Whether this arm is swept on the classes of the {@code trigClasses} set or the other. */
    boolean sweptOn(boolean trigClasses) {
      return this == CONTROL || trig == trigClasses;
    }

    VarkaVectorIR root(VarkaMathPort port, ColumnRef x) {
      return root.apply(port, x);
    }
  }

  /** A root over the two {@code pow} columns. */
  @FunctionalInterface
  interface PairRoot {
    VarkaVectorIR apply(VarkaMathPort port, ColumnRef x, ColumnRef y);
  }

  /** The two {@code pow} kernels, in the report's order: a label, whether a port, and its root. */
  enum PairArm {
    POW_PORT("pow, the port inline", true, VarkaMathPort::pow),
    POW_CALL("pow, the per-lane call", false, (p, x, y) -> new MathBinary(MathFn.POW, x, y));

    final String label;
    final boolean port;
    private final PairRoot root;

    PairArm(String label, boolean port, PairRoot root) {
      this.label = label;
      this.port = port;
      this.root = root;
    }

    VarkaVectorIR root(VarkaMathPort port, ColumnRef x, ColumnRef y) {
      return root.apply(port, x, y);
    }
  }

  /** One emitted kernel: its arm, instance, long literals and class bytes. */
  private record Kernel(Arm arm, VarkaFusedKernel kernel, long[] lits, byte[] bytes) {}

  /** One emitted {@code pow} kernel: its arm, instance, long literals and class bytes. */
  private record PairKernel(PairArm arm, VarkaFusedKernel kernel, long[] lits, byte[] bytes) {}

  /** One slow depth: {@code A:<depth>} or {@code B:<depth>}, and its ratio to the median. */
  record Slow(String index, double ratio) {}

  /** The reading of one series of timings. */
  record Reading(double median, double least, double greatest, List<Slow> slow) {}

  /** A report row: a label, its timings in order (null where not swept) and their reading. */
  private record Row(String label, double[] timings, Reading reading) {}

  private int nextId = 0;

  // ---------------------------------------------------------------------------------------
  // The helpers: one interpreter frame a level, of two sizes
  // ---------------------------------------------------------------------------------------

  // Both stay interpreted (EXCLUDE_FLAG), so each level is one interpreter frame of a
  // fixed size. descendB's extra long makes its frame two 8-byte slots larger, so at
  // least one of the two steps is not a multiple of 32 bytes (VARKA-715.md 3.1).
  static long descendA(int depth, long a, long b, Runnable drive, int reps) {
    if (depth == 0) {
      return time(drive, reps);
    }
    long t = descendA(depth - 1, a + 1, b ^ a, drive, reps);
    return a + b == Long.MIN_VALUE ? t + 1 : t;
  }

  static long descendB(int depth, long a, long b, long c, Runnable drive, int reps) {
    if (depth == 0) {
      return time(drive, reps);
    }
    long t = descendB(depth - 1, a + 1, b ^ a, c + b, drive, reps);
    return a + b + c == Long.MIN_VALUE ? t + 1 : t;
  }

  /** The nanoseconds of {@code reps} drives, at the depth the caller reached. */
  static long time(Runnable drive, int reps) {
    long t0 = System.nanoTime();
    for (int r = 0; r < reps; r++) {
      drive.run();
    }
    return System.nanoTime() - t0;
  }

  /**
   * One pass over every depth of both helpers, each timing in nanoseconds a row, the least with
   * {@code best}'s. Its name starts with {@code descend} so that it stays interpreted too: a loop
   * of 1,024 calls compiled mid-sweep would move the base every depth stands on.
   */
  static void descendPass(Runnable drive, int reps, int depths, double[] best) {
    double perTiming = reps * (double) BUFFER_ROWS;
    for (int d = 0; d < depths; d++) {
      best[d] = Math.min(best[d], descendA(d, 1, 2, drive, reps) / perTiming);
    }
    for (int d = 0; d < depths; d++) {
      best[depths + d] = Math.min(best[depths + d], descendB(d, 1, 2, 3, drive, reps) / perTiming);
    }
  }

  /** The timings of {@code drive}: {@code depths} of helper A, then of B, least of the passes. */
  private static double[] sweep(Runnable drive, int depths, int passes) {
    int reps = 1;
    if (!dryRun()) {
      // The least of five single drives: one stall in a single sample would set reps too low
      // for the whole series.
      long one = Long.MAX_VALUE;
      for (int i = 0; i < 5; i++) {
        one = Math.min(one, descendA(0, 1, 2, drive, 1));
      }
      one = Math.max(1L, one);
      reps = (int) Math.min(Integer.MAX_VALUE, Math.max(1L, ROUND_NANOS / one));
    }
    double[] best = new double[2 * depths];
    Arrays.fill(best, Double.MAX_VALUE);
    for (int pass = 0; pass < passes; pass++) {
      descendPass(drive, reps, depths, best);
    }
    return best;
  }

  /** Runs both helpers at depth 0 over every drive until the timing path is compiled. */
  private static void warmTimingPath(List<Runnable> drives, int calls) {
    for (int i = 0; i < calls; i++) {
      Runnable drive = drives.get(i % drives.size());
      descendA(0, 1, 2, drive, 1);
      descendB(0, 1, 2, 3, drive, 1);
    }
  }

  // ---------------------------------------------------------------------------------------
  // The reading
  // ---------------------------------------------------------------------------------------

  /**
   * The median (the mean of the middle two when the count is even), least, greatest and slow
   * depths of {@code timings}: helper A's {@code depths}, then helper B's.
   */
  static Reading read(int depths, double[] timings) {
    double[] sorted = timings.clone();
    Arrays.sort(sorted);
    int n = sorted.length;
    double median = n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
    var slow = new ArrayList<Slow>();
    for (int i = 0; i < n; i++) {
      if (timings[i] >= SLOW * median) {
        String index = i < depths ? "A:" + i : "B:" + (i - depths);
        slow.add(new Slow(index, timings[i] / median));
      }
    }
    return new Reading(median, sorted[0], sorted[n - 1], slow);
  }

  /** Fails the run unless {@link #read} reads the four series of the sheet as it says. */
  private static void selfCheck() {
    double[] series = new double[2 * DEPTHS];
    Arrays.fill(series, 1.0);
    require(read(DEPTHS, series).slow().isEmpty(), "a flat series reads a slow depth");
    series[5] = 1.3;
    var one = read(DEPTHS, series).slow();
    require(one.size() == 1 && one.get(0).index().equals("A:5")
        && Math.abs(one.get(0).ratio() - 1.3) < 1e-9, "a spike of 1.3 reads " + one);
    series[5] = 1.2;
    require(read(DEPTHS, series).slow().isEmpty(), "a rise of 1.2 reads as slow");
    double[] small = new double[8];
    Arrays.fill(small, 1.0);
    small[6] = 2.0;
    var b = read(4, small).slow();
    require(b.size() == 1 && b.get(0).index().equals("B:2"), "index 6 of 4 depths reads " + b);
  }

  // ---------------------------------------------------------------------------------------
  // The drives
  // ---------------------------------------------------------------------------------------

  /** A kernel over the buffer in chunks of {@link #CHUNK}, each call's status checked. */
  private static final class KernelDrive implements Runnable {
    private final VarkaFusedKernel kernel;
    private final long[] lits;
    private final MemorySegment in;
    private final MemorySegment out;
    private final MemorySegment validity;
    private final long[] src = new long[1];
    private final long[] srcValidity = new long[1];
    private final int[] nulls = new int[1];
    private final long[] dst = new long[1];
    private final long[] dstValidity = new long[1];
    private final int[] intLits = new int[0];
    private final long scratch;

    KernelDrive(Kernel k, MemorySegment in, Arena arena) {
      this.kernel = k.kernel();
      this.lits = k.lits();
      this.in = in;
      this.out = arena.allocate(BUFFER_ROWS * 8L, 64);
      // A word-writing kernel owns the whole last word of its validity.
      this.validity = arena.allocate(BUFFER_ROWS / 8 + 8, 64);
      this.scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
    }

    int drive() {
      int status = 0;
      for (int off = 0; off < BUFFER_ROWS; off += CHUNK) {
        src[0] = in.address() + off * 8L;
        dst[0] = out.address() + off * 8L;
        dstValidity[0] = validity.address() + off / 8;
        status |= kernel.run(src, srcValidity, nulls, dst, dstValidity, intLits, lits, CHUNK,
            scratch);
      }
      return status;
    }

    void driveChecked() {
      int status = drive();
      if (status != 0) {
        throw requirementFailed("the kernel declined a batch: status " + status);
      }
    }

    @Override
    public void run() {
      driveChecked();
    }
  }

  /**
   * A {@code pow} kernel over the two columns in chunks of {@link #CHUNK}, each call's status
   * checked: {@code src} holds two input addresses, as {@link VarkaPowPortBenchmark}'s drive has
   * them.
   */
  private static final class PairKernelDrive implements Runnable {
    private final VarkaFusedKernel kernel;
    private final long[] lits;
    private final MemorySegment inX;
    private final MemorySegment inY;
    private final MemorySegment out;
    private final MemorySegment validity;
    private final long[] src = new long[2];
    private final long[] srcValidity = new long[2];
    private final int[] nulls = new int[2];
    private final long[] dst = new long[1];
    private final long[] dstValidity = new long[1];
    private final int[] intLits = new int[0];
    private final long scratch;

    PairKernelDrive(PairKernel k, MemorySegment inX, MemorySegment inY, Arena arena) {
      this.kernel = k.kernel();
      this.lits = k.lits();
      this.inX = inX;
      this.inY = inY;
      this.out = arena.allocate(BUFFER_ROWS * 8L, 64);
      // A word-writing kernel owns the whole last word of its validity.
      this.validity = arena.allocate(BUFFER_ROWS / 8 + 8, 64);
      this.scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
    }

    int drive() {
      int status = 0;
      for (int off = 0; off < BUFFER_ROWS; off += CHUNK) {
        src[0] = inX.address() + off * 8L;
        src[1] = inY.address() + off * 8L;
        dst[0] = out.address() + off * 8L;
        dstValidity[0] = validity.address() + off / 8;
        status |= kernel.run(src, srcValidity, nulls, dst, dstValidity, intLits, lits, CHUNK,
            scratch);
      }
      return status;
    }

    void driveChecked() {
      int status = drive();
      if (status != 0) {
        throw requirementFailed("the kernel declined a batch: status " + status);
      }
    }

    @Override
    public void run() {
      driveChecked();
    }
  }

  /** The handle to vfdlibm's package-private {@code Atan2.atan2Guarded}, constant to C2. */
  private static final class Guarded {
    static final MethodHandle ATAN2 = lookup();

    private static MethodHandle lookup() {
      try {
        var type = MethodType.methodType(DoubleVector.class, DoubleVector.class,
            DoubleVector.class, VectorMask.class);
        return MethodHandles.privateLookupIn(
            Class.forName("io.github.vecbricks.vfdlibm.Atan2"), MethodHandles.lookup())
            .findStatic(Class.forName("io.github.vecbricks.vfdlibm.Atan2"), "atan2Guarded", type);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("cannot reach vfdlibm's Atan2.atan2Guarded", e);
      }
    }
  }

  /** One library arm over {@code y} and {@code x}: the public entry or the guarded one. */
  private static final class LibraryDrive implements Runnable {
    private final boolean guarded;
    private final MemorySegment y;
    private final MemorySegment x;
    private final MemorySegment out;

    LibraryDrive(boolean guarded, MemorySegment y, MemorySegment x, Arena arena) {
      this.guarded = guarded;
      this.y = y;
      this.x = x;
      this.out = arena.allocate(BUFFER_ROWS * 8L, 64);
    }

    private static DoubleVector guardedAtan2(DoubleVector y, DoubleVector x,
        VectorMask<Double> all) {
      try {
        return (DoubleVector) Guarded.ATAN2.invokeExact(y, x, all);
      } catch (RuntimeException | Error e) {
        throw e;
      } catch (Throwable t) {
        throw new IllegalStateException(t);
      }
    }

    private void drivePublic() {
      for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
        long at = i * 8L;
        VFdlibm.atan2(DoubleVector.fromMemorySegment(SPECIES, y, at, ORDER),
            DoubleVector.fromMemorySegment(SPECIES, x, at, ORDER))
            .intoMemorySegment(out, at, ORDER);
      }
    }

    private void driveGuarded() {
      var all = SPECIES.maskAll(true);
      for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
        long at = i * 8L;
        guardedAtan2(DoubleVector.fromMemorySegment(SPECIES, y, at, ORDER),
            DoubleVector.fromMemorySegment(SPECIES, x, at, ORDER), all)
            .intoMemorySegment(out, at, ORDER);
      }
    }

    @Override
    public void run() {
      if (guarded) {
        driveGuarded();
      } else {
        drivePublic();
      }
    }
  }

  // ---------------------------------------------------------------------------------------
  // Setup
  // ---------------------------------------------------------------------------------------

  private Kernel emit(Arm arm, VarkaGeneratedClassLoader loader) {
    var table = new VarkaMathPort.Table();
    var root = arm.root(new VarkaMathPort(table), new ColumnRef(0, LaneType.DOUBLE));
    long[] lits = table.values();
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaStackSweepBench" + id;
    byte[] bytes = VarkaLoopEmitter.emit(name, List.of(root), 1, lits.length, null, null,
        VarkaEmitOptions.DEFAULTS.withStripCalls(false));
    return new Kernel(arm, defineKernel(loader, name, bytes), lits, bytes);
  }

  private PairKernel emitPair(PairArm arm, VarkaGeneratedClassLoader loader) {
    var table = new VarkaMathPort.Table();
    var x = new ColumnRef(0, LaneType.DOUBLE);
    var y = new ColumnRef(1, LaneType.DOUBLE);
    var root = arm.root(new VarkaMathPort(table), x, y);
    long[] lits = table.values();
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaStackSweepPowBench" + id;
    byte[] bytes = VarkaLoopEmitter.emit(name, List.of(root), 2, lits.length, null, null,
        VarkaEmitOptions.DEFAULTS.withStripCalls(false));
    return new PairKernel(arm, defineKernel(loader, name, bytes), lits, bytes);
  }

  /**
   * The lane count the kernel runs at, or a failure when it would differ from the preferred
   * species': every species constant its bytecode reads must be as wide in bits as it.
   */
  private static int lanes(String label, byte[] bytes) {
    var read = new TreeMap<String, Integer>();
    for (MethodModel m : ClassFile.of().parse(bytes).methods()) {
      for (CodeElement e : m.code().map(c -> c.elementList()).orElse(List.of())) {
        if (e instanceof FieldInstruction f
            && f.owner().asInternalName().startsWith("jdk/incubator/vector/")
            && f.name().stringValue().startsWith("SPECIES_")) {
          String owner = f.owner().asInternalName().replace('/', '.');
          read.put(owner + "." + f.name().stringValue(), speciesBits(owner, f.name()
              .stringValue()));
        }
      }
    }
    require(!read.isEmpty(), label + " reads no species constant");
    require(read.values().stream().allMatch(n -> n == SPECIES.vectorBitSize()), label
        + "'s species, by bits, " + read + " and the preferred " + SPECIES.vectorBitSize()
        + " bits differ");
    require(CHUNK % SPECIES.length() == 0, SPECIES.length() + " lanes do not divide " + CHUNK);
    return SPECIES.length();
  }

  private static int speciesBits(String owner, String field) {
    try {
      return ((VectorSpecies<?>) Class.forName(owner).getField(field).get(null)).vectorBitSize();
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot read " + owner + "." + field, e);
    }
  }

  /** Drives the kernel until the tier witness reads every dense loop as C2 code. */
  private static String settle(Class<?> kernelClass, Runnable drive) {
    var s = new Settle(kernelClass, VarkaEmitterTestSupport.loopLevels(kernelClass).keySet(),
        Map.of(), () -> {
          for (int p = 0; p < SETTLE_PASSES; p++) {
            drive.run();
          }
        },
        new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS), true);
    TierState t = Settle.drive(s);
    require(dryRun() || t.settled(), "a kernel did not settle before its sweep: " + t.why());
    return (t.settled() ? "settled" : "not settled" + t.why()) + " after " + t.drives()
        + " drives, loops C2 " + t.loopsC2() + ", kernel code " + t.kernelLevels();
  }

  /** Fails a timed run whose kernel is no longer C2 code after its sweep; a dry run prints. */
  private static void checkTier(String label, VarkaFusedKernel kernel, String cls) {
    var levels = VarkaEmitterTestSupport.loopLevels(kernel.getClass());
    boolean c2 = VarkaEmitterTestSupport.allLoopsC2(levels);
    if (dryRun()) {
      System.out.println("dry run, tier of " + label + ", " + cls + ": loops " + levels);
    } else {
      require(c2, "the " + label + " kernel is not C2 code after its sweep on " + cls
          + ": loops " + levels);
    }
  }

  // ---------------------------------------------------------------------------------------
  // The run
  // ---------------------------------------------------------------------------------------

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    var jvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
    require(dryRun() || jvmArgs.contains(EXCLUDE_FLAG), "a timed run needs " + EXCLUDE_FLAG
        + " on the JVM, or the helpers compile and the depths move by steps nobody knows");
    selfCheck();
    int depths = dryRun() ? 4 : DEPTHS;
    int passes = dryRun() ? 1 : PASSES;
    boolean ports = !(SPECIES.length() == 2
        && VarkaHostIsa.isX86(System.getProperty("os.arch")));
    boolean library = SPECIES.length() == 4;
    require(dryRun() || !library || jvmArgs.contains(VarkaHyperbolicPortBenchmark.INLINE_FLAG),
        "a timed run of the library arms needs " + VarkaHyperbolicPortBenchmark.INLINE_FLAG
        + " on the JVM, or they time their vectors boxed across a call");
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      var kernels = new ArrayList<Kernel>();
      for (Arm arm : Arm.values()) {
        if (ports || !arm.port) {
          kernels.add(emit(arm, loader));
        }
      }
      var powKernels = new ArrayList<PairKernel>();
      for (PairArm arm : PairArm.values()) {
        if (ports || !arm.port) {
          powKernels.add(emitPair(arm, loader));
        }
      }
      kernels.forEach(k -> lanes(k.arm().label, k.bytes()));
      powKernels.forEach(k -> lanes(k.arm().label, k.bytes()));
      reportCaseIds();
      // The witness records from before any kernel runs, so it sees every compile of each.
      var witness = VarkaTierWitness.get();
      kernels.forEach(k -> witness.watch(k.kernel().getClass().getName()));
      powKernels.forEach(k -> witness.watch(k.kernel().getClass().getName()));
      List<Inputs> classes = VarkaHyperbolicPortBenchmark.inputs();
      MemorySegment in = arena.allocate(BUFFER_ROWS * 8L, 64);
      in.copyFrom(MemorySegment.ofArray(classes.get(0).xs()));
      var drives = new ArrayList<KernelDrive>();
      var all = new ArrayList<Runnable>();
      kernels.forEach(k -> drives.add(new KernelDrive(k, in, arena)));
      all.addAll(drives);
      require(VarkaPowPortBenchmark.BUFFER_ROWS == BUFFER_ROWS, "the pow probe's "
          + VarkaPowPortBenchmark.BUFFER_ROWS + " rows and the sweep's " + BUFFER_ROWS + " differ");
      List<PairInputs> powClasses = VarkaPowPortBenchmark.inputs();
      require(powClasses.size() == POW_RULE_CLASSES + 1, "VarkaPowPortBenchmark returns "
          + powClasses.size() + " classes; VARKA-358.md 12.6 reads the first "
          + POW_RULE_CLASSES + " of its four");
      MemorySegment inX = arena.allocate(BUFFER_ROWS * 8L, 64);
      MemorySegment inY = arena.allocate(BUFFER_ROWS * 8L, 64);
      inX.copyFrom(MemorySegment.ofArray(powClasses.get(0).xs()));
      inY.copyFrom(MemorySegment.ofArray(powClasses.get(0).ys()));
      var powDrives = new ArrayList<PairKernelDrive>();
      powKernels.forEach(k -> powDrives.add(new PairKernelDrive(k, inX, inY, arena)));
      all.addAll(powDrives);
      var atan2 = library ? atan2Drives(arena) : List.<LibraryDrive>of();
      all.addAll(atan2);
      section("settle and warm-up", () -> {
        note(SPECIES.length() + " doubles a vector (" + SPECIES.vectorBitSize() + "-bit), "
            + depths + " depths of each helper, " + passes + " passes");
        if (!ports) {
          note("the ports are not swept at two lanes on x86: there a port boxes");
        }
        if (!VarkaMathPort.answersSparksCall(MathFn.SIN)
            || !VarkaMathPort.answersSparksCall(MathFn.COS)) {
          note("the sin and cos ports do not answer Math's bits on this host (an x86 JDK 25 "
              + "does), so their rows measure the ports' own cost, not a form a flag selects");
        }
        for (int i = 0; i < kernels.size(); i++) {
          // A sin or cos port finishes its flagged lanes with a Math call, a path C2 would
          // compile as a trap if the settle never took it: settle those on the sparse class.
          in.copyFrom(MemorySegment.ofArray((kernels.get(i).arm().trig
              ? VarkaHyperbolicPortBenchmark.sinCosRuleInputs().get(1) : classes.get(0)).xs()));
          note("tier of " + kernels.get(i).arm().label + ": "
              + settle(drives.get(i).kernel.getClass(), drives.get(i)));
        }
        in.copyFrom(MemorySegment.ofArray(classes.get(0).xs()));
        for (int i = 0; i < powKernels.size(); i++) {
          note("tier of " + powKernels.get(i).arm().label + ": "
              + settle(powKernels.get(i).kernel().getClass(), powDrives.get(i)));
        }
        // The hyperbolic kernels have no data-dependent path C2 could compile as a trap (the
        // port blends every branch, the call has none), so their ordinary class settles them for
        // all three; the sin and cos ports have one, the finish, and are settled above on their
        // sparse class; pow's arms are settled on pow's ordinary class as the probe settles
        // them. The library loops are driven as long as a settle drives a kernel.
        for (var d : atan2) {
          for (int p = 0; p < SETTLE_PASSES; p++) {
            d.run();
          }
        }
        warmTimingPath(all, dryRun() ? 50 : WARM_CALLS);
        sleepQuietly(dryRun() ? 0 : 2_000);
      });
      var rule = new ArrayList<String>();
      // The hyperbolic classes sweep the hyperbolic arms; the sin and cos classes of part 774c
      // sweep the sin and cos arms (VARKA-357.md 12.6 reads their rule on the same three kinds).
      for (boolean trig : new boolean[] {false, true}) {
        for (Inputs cls : trig ? VarkaHyperbolicPortBenchmark.sinCosRuleInputs() : classes) {
          String title = trig ? "sweep over sin and cos, " + cls.label()
              : "sweep over " + cls.label();
          section(title, () -> {
            in.copyFrom(MemorySegment.ofArray(cls.xs()));
            var readings = new EnumMap<Arm, Reading>(Arm.class);
            var byArm = new EnumMap<Arm, Row>(Arm.class);
            for (int i = 0; i < kernels.size(); i++) {
              var k = kernels.get(i);
              if (!k.arm().sweptOn(trig)) {
                continue;
              }
              note("sweeping " + k.arm().label);
              var timings = sweep(drives.get(i), depths, passes);
              checkTier(k.arm().label, k.kernel(), cls.label());
              var reading = read(depths, timings);
              readings.put(k.arm(), reading);
              byArm.put(k.arm(), new Row(k.arm().label, timings, reading));
            }
            var rows = new ArrayList<Row>();
            // The control last in every section, as it is in the hyperbolic one.
            for (Arm arm : Arm.values()) {
              if (arm != Arm.CONTROL && arm.sweptOn(trig)) {
                rows.add(byArm.getOrDefault(arm, new Row(arm.label, null, null)));
              }
            }
            rows.add(byArm.getOrDefault(Arm.CONTROL, new Row(Arm.CONTROL.label, null, null)));
            report(rows, depths);
            if (ports && trig) {
              rule.add("sin, " + cls.label() + ": "
                  + ratio(readings.get(Arm.SIN_CALL), readings.get(Arm.SIN_PORT)));
              rule.add("cos, " + cls.label() + ": "
                  + ratio(readings.get(Arm.COS_CALL), readings.get(Arm.COS_PORT)));
            } else if (ports) {
              rule.add("sinh, " + cls.label() + ": "
                  + ratio(readings.get(Arm.SINH_CALL), readings.get(Arm.SINH_PORT)));
              rule.add("cosh, " + cls.label() + ": "
                  + ratio(readings.get(Arm.COSH_CALL), readings.get(Arm.COSH_PORT)));
            }
          });
        }
      }
      section("pow, VarkaPowPortBenchmark's four classes", () -> {
        for (int c = 0; c < powClasses.size(); c++) {
          PairInputs cls = powClasses.get(c);
          note("class " + cls.label());
          inX.copyFrom(MemorySegment.ofArray(cls.xs()));
          inY.copyFrom(MemorySegment.ofArray(cls.ys()));
          var rows = new ArrayList<Row>();
          var readings = new EnumMap<PairArm, Reading>(PairArm.class);
          for (int i = 0; i < powKernels.size(); i++) {
            var k = powKernels.get(i);
            note("sweeping " + k.arm().label);
            var timings = sweep(powDrives.get(i), depths, passes);
            checkTier(k.arm().label, k.kernel(), cls.label());
            var reading = read(depths, timings);
            readings.put(k.arm(), reading);
            rows.add(new Row(k.arm().label, timings, reading));
          }
          for (PairArm arm : PairArm.values()) {
            if (!readings.containsKey(arm)) {
              rows.add(arm.ordinal(), new Row(arm.label, null, null));
            }
          }
          report(rows, depths);
          // VARKA-358.md 12.6 reads the rule on the first three classes; the fourth, negative
          // x, y = 3, decides nothing and gets a table but no ratio.
          if (ports && c < POW_RULE_CLASSES) {
            rule.add("pow, " + cls.label() + ": "
                + ratio(readings.get(PairArm.POW_CALL), readings.get(PairArm.POW_PORT)));
          }
        }
      });
      section("the rule's inputs", () -> {
        if (ports) {
          rule.forEach(this::note);
        } else {
          note("not swept: the ports are not swept at two lanes on x86, so there is no ratio");
        }
      });
      section("atan2 common", () -> {
        if (!library) {
          note("the library arms are swept at 256 bits only: this run has " + SPECIES.length()
              + " lanes");
          return;
        }
        sweepAtan2(atan2, depths, passes);
      });
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  private static void sleepQuietly(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static String ratio(Reading call, Reading port) {
    return String.format(Locale.ROOT, "per-lane call median over the port's %.2f",
        call.median() / port.median());
  }

  /** The two library arms over fresh {@code y} and {@code x} buffers, their bits checked equal. */
  private static List<LibraryDrive> atan2Drives(Arena arena) {
    var rnd = new SplittableRandom(0x715L);
    MemorySegment y = arena.allocate(BUFFER_ROWS * 8L, 64);
    MemorySegment x = arena.allocate(BUFFER_ROWS * 8L, 64);
    for (int i = 0; i < BUFFER_ROWS; i++) {
      y.set(ValueLayout.JAVA_DOUBLE, i * 8L, rnd.nextDouble(-4.0, 4.0));
      x.set(ValueLayout.JAVA_DOUBLE, i * 8L, rnd.nextDouble(-4.0, 4.0));
    }
    var pub = new LibraryDrive(false, y, x, arena);
    var guarded = new LibraryDrive(true, y, x, arena);
    pub.run();
    guarded.run();
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long a = pub.out.get(ValueLayout.JAVA_LONG, i * 8L);
      long b = guarded.out.get(ValueLayout.JAVA_LONG, i * 8L);
      require(a == b, "atan2 row " + i + ": 0x" + Long.toHexString(a) + " by VFdlibm.atan2 and 0x"
          + Long.toHexString(b) + " by Atan2.atan2Guarded");
    }
    return List.of(pub, guarded);
  }

  private void sweepAtan2(List<LibraryDrive> drives, int depths, int passes) {
    var rows = new ArrayList<Row>();
    String[] labels = {"vfdlibm VFdlibm.atan2", "vfdlibm Atan2.atan2Guarded"};
    for (int i = 0; i < drives.size(); i++) {
      note("sweeping " + labels[i]);
      var timings = sweep(drives.get(i), depths, passes);
      rows.add(new Row(labels[i], timings, read(depths, timings)));
    }
    report(rows, depths);
  }

  // ---------------------------------------------------------------------------------------
  // The report
  // ---------------------------------------------------------------------------------------

  /** The table of {@code rows}, then each swept row's timings in lines of 16. */
  private void report(List<Row> rows, int depths) {
    note("| kernel | median ns/row | least | greatest | slow depths |");
    for (Row row : rows) {
      if (row.reading() == null) {
        note("| " + row.label() + " | not swept |");
        continue;
      }
      var r = row.reading();
      String slow = r.slow().stream()
          .map(s -> String.format(Locale.ROOT, "%s %.2f", s.index(), s.ratio()))
          .collect(Collectors.joining(", "));
      note(String.format(Locale.ROOT, "| %s | median %.3f | least %.3f | greatest %.3f | %d%s |",
          row.label(), r.median(), r.least(), r.greatest(), r.slow().size(),
          slow.isEmpty() ? "" : ": " + slow));
    }
    for (Row row : rows) {
      if (row.timings() == null) {
        continue;
      }
      note("timings, " + row.label() + ", ns/row:");
      for (int helper = 0; helper < 2; helper++) {
        for (int first = 0; first < depths; first += 16) {
          var line = new StringBuilder((helper == 0 ? "A " : "B ") + first + ":");
          for (int d = first; d < Math.min(first + 16, depths); d++) {
            line.append(String.format(Locale.ROOT, " %.3f", row.timings()[helper * depths + d]));
          }
          note(line.toString());
        }
      }
    }
  }
}
