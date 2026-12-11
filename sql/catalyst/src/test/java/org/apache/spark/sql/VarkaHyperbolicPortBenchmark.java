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
import java.lang.management.ManagementFactory;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.regex.Pattern;

import io.github.vecbricks.vfdlibm.VFdlibm;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cosh;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Sinh;
import org.apache.spark.sql.catalyst.expressions.Tanh;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.UnsafeRow;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathUnary;
import org.apache.spark.sql.types.DataTypes;

/**
 * The five-arm comparison of Varka's fdlibm ports of {@code sinh}, {@code cosh} and {@code tanh}
 * (VARKA-752, built from VARKA-357's probe; arm 5 is VARKA-759's): in one JVM run, over one
 * dataset and one expression, the forms a reader compares. The arms are the comparison's, not a
 * measurement's: this
 * class prints no ratio to a file, and the numbers come from the native 512-bit host VARKA-752
 * rents.
 *
 * <ul>
 *   <li>{@code vanilla Spark, stock codegen}: {@link Sinh}, {@link Cosh} or {@link Tanh} compiled
 *       by Spark's own {@link UnsafeProjection} over one {@code DOUBLE} column and driven a row
 *       at a time. It is the first case of every table, so the {@code Relative} column reads
 *       against it.</li>
 *   <li>{@code vfdlibm 0.3.2 VFdlibm.<fn>, one call per vector}: the library's public entry over
 *       the same buffer, called directly and never through Varka's IR. It finishes the lanes
 *       outside its common range with one {@code StrictMath} call each, so a vector holding such
 *       a lane costs more.</li>
 *   <li>{@code Varka kernel, the per-lane call}: {@code new MathUnary(MathFn.SINH, x)} emitted
 *       as any kernel is, which calls {@code Math.sinh} once a lane. It is what the compiler
 *       builds when a function's port flag is off, or where the port does not answer Spark's
 *       bits on the host, as {@code tanh} on x86.</li>
 *   <li>{@code Varka kernel, the port inline}: {@link VarkaMathPort}'s expansion of the function,
 *       emitted as a kernel. It computes every branch of fdlibm's C in every lane, so it costs
 *       the same whatever the lanes hold. Where
 *       {@link VarkaMathPort#answersSparksCall(MathFn)} says the compiler would keep the call,
 *       the run prints a decline line for this arm rather than letting its number read as a form
 *       a flag selects.</li>
 *   <li>{@code arm 5, the shape-dispatched port}: a <b>hand-written</b> Vector API preview of
 *       what code generation could emit, not the compiler's output. Each vector's largest and
 *       smallest {@code |x|} are reduced lanewise; when every lane is inside the ordinary range
 *       a slim body runs with the overflow and underflow path not computed at all, and any other
 *       vector falls back to arm 4's emitted kernel one vector at a time. It answers the
 *       question whether the port's loss to vfdlibm's entry is the per-vector path selection or
 *       the polynomial inside the ordinary path, function by function: for {@code sinh} the
 *       selection also pays an entire {@code exp} the ordinary lanes never use (VARKA-759).</li>
 * </ul>
 *
 * <p>{@code pow} belongs to the row that wires its {@code mathPortPow} flag ({@code VARKA-358},
 * part 358f). Until that flag is in the checkout, the run prints a {@code pow} line saying it is
 * not built here rather than a row that would read as a number.
 *
 * <p><b>The kernels</b> are built as {@code VarkaMathPortBenchmark} builds its port, without the
 * SQL layer: the root over one {@code DOUBLE} column, the port's constants in a
 * {@link VarkaMathPort.Table}, emitted once by {@link VarkaLoopEmitter} under
 * {@link VarkaEmitOptions#DEFAULTS}. A timed case calls only the kernel's {@code run}, over the
 * buffer in chunks of {@link #CHUNK} rows, Spark's batch size. The Spark arm is one row loop over
 * the same values; the library arm is one loop over the whole buffer.
 *
 * <p><b>Equal widths.</b> The kernels are emitted with no lane override, so they run on the long
 * lane's preferred species, and the library is called on {@code DoubleVector.SPECIES_PREFERRED};
 * setup reads every species constant in each kernel's bytecode and fails unless each is as wide
 * in bits as the library's, and that count divides the chunk. Each section notes the lane count,
 * and the labels carry no width, so a 256-bit and a 128-bit file diff by label.
 *
 * <p><b>The inputs</b>, three classes per function, each over {@link #BUFFER_ROWS} rows, 128 KB
 * in, inside a core's L2, re-driven {@link #numRows} rows an iteration:
 * <ul>
 *   <li>{@code ordinary}: {@code x} uniform in {@code [-10, 10)}, the range of
 *       {@code VarkaMathBaselineBenchmark}'s {@code x}.</li>
 *   <li>{@code one row in 64 special}: the ordinary rows, each replaced by a special value with
 *       chance 1 in 64, so the special rows fall at scattered positions.</li>
 *   <li>{@code every row special}: special values only, in random order.</li>
 * </ul>
 * A special value is one of eight kinds, equally likely: a tiny {@code |x|} below {@code 2^-55},
 * one from 22 to {@code 0x1p9}, one in the window from {@code exp}'s overflow word to
 * {@code 710.4758600739439} (where fdlibm halves the argument twice), one past it up to
 * {@code 1e300}, NaN of several payloads, {@code +inf}, {@code -inf} and a zero of either sign.
 *
 * <p><b>Before timing, once both kernels have settled</b>, each function's arms run over
 * each class and their raw bits are compared row by row, in two groups: the stock Spark
 * projection and the per-lane call kernel must agree (both are {@code Math.<fn>}), and
 * {@code StrictMath.<fn>} per row (computed once, not timed), {@code vfdlibm} and the port kernel
 * must agree; any difference inside a group fails the run, as does an invalid kernel row. The
 * check waits for the settle because a port kernel has answered wrong bits while its class
 * compiled by OSR ({@code VARKA-716}), and only settled code is the probe's to hold to
 * {@code StrictMath}. Then a note per table says on how many rows the two groups differ: 0 is the
 * expected reading on JDK 25 for {@code sinh} and {@code cosh}, where {@code Math.sinh} and
 * {@code Math.cosh} delegate to {@code StrictMath}, and for {@code tanh} on aarch64, where
 * {@code Math.tanh} is fdlibm; on x86 {@code Math.tanh} is Intel's stub, and its count of rows is
 * not 0. It is a reading, not a check, since another JDK may give another count. After the
 * table, notes record the bytes each arm allocated
 * in a warmed pass, the least of several, and each kernel's tier state as
 * {@link VarkaTierWitness} read it after the settle. A vector arm that allocates is boxing its
 * vectors, but not always the harness's doing: at two 64-bit lanes on x86 the JVM lowers no
 * mask ({@code sql/varka/skills/the-jit.md}), the port is all masks, and the compiler never
 * builds it there ({@code VARKA-357.md} 12.3.4 item 3), so a 128-bit file's port row records only
 * what the port would cost. The check is exact on the sampled inputs only: that every fdlibm
 * threshold and its neighbours give the same bits is {@code VarkaMathPortSuite}'s fixed
 * vectors' to prove, not this class's. The file names the vfdlibm jar it ran against, and
 * setup fails unless its version is {@link #VFDLIBM_VERSION}.
 *
 * <p><b>The library's body is inlined</b>, as vfdlibm's own benchmarks run it: a timed run needs
 * {@link #INLINE_FLAG} on the JVM and fails at setup without it, since without it each call
 * passes its vectors as heap objects and the vfdlibm row would time that boxing. The flag names
 * only vfdlibm's classes, so it changes no other arm.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) builds every kernel and the stock Spark
 * projection, prints every arm's form, runs the bit check over every class, settles each kernel
 * once, and times nothing; it needs no flag. On a 512-bit-capable laptop force the wide
 * datapath so the dry run exercises the form the rented host will:
 * <pre>
 *   build/sbt "project catalyst" \
 *     'set Test/javaOptions += "-XX:MaxVectorSize=64"' \
 *     'set Test/javaOptions += "-Dvarka.bench.dryRun=true"' \
 *     "Test/runMain org.apache.spark.sql.VarkaHyperbolicPortBenchmark"
 * </pre>
 *
 * <p>To time the arms, on a GitHub runner (the results come back as an artifact) whose CPU
 * is the native 512-bit host row 752 rents, at the host's own width and at 128 bits:
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaHyperbolicPortBenchmark -f expected-cpu="&lt;the rented host's model&gt;" \
 *     -f extra-java-options="-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaHyperbolicPortBenchmark -f expected-cpu="&lt;the rented host's model&gt;" \
 *     -f extra-java-options="-XX:MaxVectorSize=16 \
 *     -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
 * </pre>
 * and, for {@code tanh}'s Arm default, the same with {@code -f runner=ubuntu-24.04-arm} and
 * {@code -f expected-cpu="Neoverse-N2"}; and on a machine directly:
 * <pre>
 *   build/sbt "project catalyst" \
 *     'set Test/javaOptions += "-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"' \
 *     "Test/runMain org.apache.spark.sql.VarkaHyperbolicPortBenchmark"
 * </pre>
 */
public class VarkaHyperbolicPortBenchmark extends VarkaBenchmarkBase {

  /** The vfdlibm release the labels name; setup checks the jar on the classpath is this one. */
  static final String VFDLIBM_VERSION = "0.3.2";

  /** The JVM flag that inlines vfdlibm's bodies into the library arm's loops. */
  static final String INLINE_FLAG = "-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*";

  /** Spark's {@code COLUMN_BATCH_SIZE}: the chunk the kernels are driven in. */
  static final int CHUNK = 4096;

  /** The buffer every arm re-drives: four chunks, 128 KB of doubles, inside a core's L2. */
  static final int BUFFER_ROWS = 4 * CHUNK;

  /**
   * The rows of a timed iteration: 256 passes over the buffer, so the fastest arm's iteration is
   * several milliseconds and the results file's whole-millisecond Best Time column still has
   * digits to compare. Read at run time, never folded into a timed loop.
   */
  private static int numRows = 1 << 22;

  /** On average one row in this many is special in the sparse class. */
  private static final int SPARSE = 64;

  /** The smallest {@code |x|} of fdlibm's overflow window: {@code exp}'s overflow word. */
  private static final double WINDOW_START = Double.longBitsToDouble(0x40862E42_00000000L);

  /** The largest {@code |x|} fdlibm's overflow window of {@code sinh} and {@code cosh} holds. */
  private static final double WINDOW_END = 710.4758600739439;

  private static final VectorSpecies<Double> SPECIES = DoubleVector.SPECIES_PREFERRED;

  /**
   * The long species of the same width, which arm 5's reduction casts into: an eight-lane double
   * vector at 512 bits is eight long lanes.
   */
  private static final VectorSpecies<Long> LONG_SPECIES = LongVector.SPECIES_PREFERRED;

  private static final ByteOrder ORDER = ByteOrder.nativeOrder();

  private static final int MIN_WARM_DRIVES = 8;
  private static final double STEADY_FRACTION = 0.3;
  private static final long WARM_WAIT_MILLIS = 30_000;

  /** Passes of each per-row and library loop over each class before any table is timed. */
  private static final int WARM_ROUNDS = 200;

  /** The three functions; the per-row and library arms switch on it outside their loops. */
  private enum Fn { SINH, COSH, TANH }

  /** A class of inputs: its label, as a table's title holds it, and its rows. */
  record Inputs(String label, double[] xs) {}

  /**
   * One function's kernel in one form, with its long literals and class bytes. {@code inline}
   * is the port; otherwise the kernel calls {@code Math.<fn>} once a lane.
   */
  private record Kernel(Fn fn, boolean inline, VarkaFusedKernel kernel, long[] lits,
      byte[] bytes) {

    String form() {
      return inline ? "the port inline" : "the per-lane call";
    }
  }

  private int nextId = 0;

  // ---------------------------------------------------------------------------------------
  // The inputs
  // ---------------------------------------------------------------------------------------

  /** One special value: a kind drawn evenly from the eight the class Javadoc lists. */
  private static double special(SplittableRandom rnd) {
    double sign = rnd.nextBoolean() ? 1.0 : -1.0;
    return switch (rnd.nextInt(8)) {
      case 0 -> sign * Math.scalb(1.0 + rnd.nextDouble(), -56 - rnd.nextInt(20));
      case 1 -> sign * rnd.nextDouble(22.0, 0x1p9);
      case 2 -> sign * rnd.nextDouble(WINDOW_START, Math.nextUp(WINDOW_END));
      case 3 -> sign * Math.scalb(1.0 + rnd.nextDouble(), 10 + rnd.nextInt(986));
      case 4 -> Double.longBitsToDouble(0x7ff8000000000000L | rnd.nextLong(1L << 51)
          | (rnd.nextBoolean() ? Long.MIN_VALUE : 0L));
      case 5 -> Double.POSITIVE_INFINITY;
      case 6 -> Double.NEGATIVE_INFINITY;
      default -> sign * 0.0;
    };
  }

  /**
   * The three classes, the same for every function. Package-visible:
   * {@code VarkaStackSweepBenchmark} sweeps the same classes.
   */
  static List<Inputs> inputs() {
    var rnd = new SplittableRandom(0x357L);
    double[] ordinary = new double[BUFFER_ROWS];
    double[] sparse = new double[BUFFER_ROWS];
    double[] dense = new double[BUFFER_ROWS];
    int specials = 0;
    for (int i = 0; i < BUFFER_ROWS; i++) {
      ordinary[i] = rnd.nextDouble(-10.0, 10.0);
      boolean pick = rnd.nextInt(SPARSE) == 0;
      sparse[i] = pick ? special(rnd) : ordinary[i];
      specials += pick ? 1 : 0;
      dense[i] = special(rnd);
    }
    require(specials > BUFFER_ROWS / SPARSE / 2,
        "the sparse class drew only " + specials + " special rows");
    return List.of(new Inputs("ordinary x in [-10, 10)", ordinary),
        new Inputs("one row in " + SPARSE + " special", sparse),
        new Inputs("every row special", dense));
  }

  // ---------------------------------------------------------------------------------------
  // The arms
  // ---------------------------------------------------------------------------------------

  /**
   * The buffers of one class: the input and each arm's output. The three vector arms write off
   * the heap; the stock Spark projection writes to a Java array, its own output form.
   */
  private record Buffers(MemorySegment in, double[] spark, UnsafeRow row, MemorySegment strict,
      MemorySegment library, MemorySegment call, MemorySegment callValidity,
      MemorySegment port, MemorySegment portValidity, MemorySegment shape,
      MemorySegment shapeValidity) {

    static Buffers of(Arena arena) {
      long bytes = BUFFER_ROWS * 8L;
      long validity = BUFFER_ROWS / 8 + 8;
      // The Spark arm's input row: an eight-byte bit set and one eight-byte DOUBLE. A bare
      // UnsafeRow(numFields) has no backing buffer and faults on its first write.
      UnsafeRow row = UnsafeRow.createFromByteArray(16, 1);
      // A word-writing kernel owns the whole last word of its validity.
      return new Buffers(arena.allocate(bytes, 64), new double[BUFFER_ROWS], row,
          arena.allocate(bytes, 64), arena.allocate(bytes, 64), arena.allocate(bytes, 64),
          arena.allocate(validity, 64), arena.allocate(bytes, 64), arena.allocate(validity, 64),
          arena.allocate(bytes, 64), arena.allocate(validity, 64));
    }

    void fill(double[] xs) {
      for (int i = 0; i < BUFFER_ROWS; i++) {
        in.set(ValueLayout.JAVA_DOUBLE, i * 8L, xs[i]);
      }
    }
  }

  /*
   * The stock Spark arm: a Catalyst Sinh, Cosh or Tanh over one DOUBLE column, compiled by
   * Spark's own generator into a SpecificUnsafeProjection. The driver reuses one row as the row
   * engine does, and writes each answer to a Java array, the projection's own output form.
   *
   * One loop method per function in the other two loop arms, each with a direct call, so each
   * loop has its own profile and C2 inlines the call into it; only the switch above the loops is
   * shared by the two functions, one branch a pass. A call left out of line would box the
   * library's vectors, as the allocation notes would show.
   */

  /** The stock Spark projection of {@code fn(x)} over one DOUBLE column. */
  private static UnsafeProjection sparkProjection(Fn fn) {
    Attribute x = VarkaSqlResolve.column("x", DataTypes.DoubleType);
    Expression tree = switch (fn) {
      case SINH -> new Sinh(x);
      case COSH -> new Cosh(x);
      case TANH -> new Tanh(x);
    };
    return UnsafeProjection.create(seq(List.of(tree)), seq(List.of(x)));
  }

  /**
   * Spark's generated projection over the buffer's values, one row at a time. The input row is
   * an {@link UnsafeRow} reused across rows, so the baseline pays neither a boxed
   * {@code Double} a row nor a row object a pass: it times the projection, which is what the
   * other arms time.
   */
  private static void sparkDrive(UnsafeProjection projection, UnsafeRow row, double[] xs,
      double[] out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      row.setDouble(0, xs[i]);
      out[i] = projection.apply(row).getDouble(0);
    }
  }

  /** The node a function's per-lane call names. */
  private static MathFn mathFn(Fn fn) {
    return switch (fn) {
      case SINH -> MathFn.SINH;
      case COSH -> MathFn.COSH;
      case TANH -> MathFn.TANH;
    };
  }

  /**
   * The line that says the compiler would keep the per-lane call for {@code fn} at
   * {@code lanes} doubles a vector on this host, so the port arm measures the port's own cost
   * rather than a form any flag selects; empty when the compiler would select the port. The two
   * gates are the compiler's own ({@code VARKA-357.md} 12.3.4 items 2 and 3): the port's bits on
   * this JDK and arch, and x86's two-lane mask fallback.
   */
  private static String portDecline(Fn fn, int lanes) {
    String name = fn.name().toLowerCase(Locale.ROOT);
    if (!VarkaMathPort.answersSparksCall(mathFn(fn))) {
      return name + "(form): arm 4 is not a form the compiler selects on this host: the port "
          + "does not answer Spark's bits on JDK " + Runtime.version().feature() + " "
          + System.getProperty("os.arch") + ", so its row measures the port's own cost "
          + "(VARKA-357.md 12.3.4 item 2)";
    }
    if (lanes <= 2 && VarkaHostIsa.isX86(System.getProperty("os.arch"))) {
      return name + "(form): arm 4 is not a form the compiler selects on this host: x86 at "
          + lanes + " doubles a vector runs every 64-bit mask as the Vector API's Java fallback, "
          + "so the compiler keeps Math." + name
          + " and the row measures the port's own cost (VARKA-357.md 12.3.4 item 3)";
    }
    return "";
  }

  private static void strictSinh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      out.set(ValueLayout.JAVA_DOUBLE, at, StrictMath.sinh(in.get(ValueLayout.JAVA_DOUBLE, at)));
    }
  }

  private static void strictCosh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      out.set(ValueLayout.JAVA_DOUBLE, at, StrictMath.cosh(in.get(ValueLayout.JAVA_DOUBLE, at)));
    }
  }

  private static void strictTanh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      out.set(ValueLayout.JAVA_DOUBLE, at, StrictMath.tanh(in.get(ValueLayout.JAVA_DOUBLE, at)));
    }
  }

  private static void librarySinh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.sinh(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryCosh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.cosh(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryTanh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.tanh(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void strict(Fn fn, Buffers b) {
    switch (fn) {
      case SINH -> strictSinh(b.in(), b.strict());
      case COSH -> strictCosh(b.in(), b.strict());
      case TANH -> strictTanh(b.in(), b.strict());
    }
  }

  private static void library(Fn fn, Buffers b) {
    switch (fn) {
      case SINH -> librarySinh(b.in(), b.library());
      case COSH -> libraryCosh(b.in(), b.library());
      case TANH -> libraryTanh(b.in(), b.library());
    }
  }

  // ---------------------------------------------------------------------------------------
  // Arm 5: the port with a vector-shape dispatch, hand-written on the Vector API
  // ---------------------------------------------------------------------------------------

  /*
   * A hand-written preview of what code generation could emit for the port, not the compiler's
   * output. Each buffer is driven a vector at a time: a lanewise reduction takes the vector's
   * largest and smallest |x|, and when every lane is inside the ordinary range the slim body
   * runs, with the overflow and the underflow path not computed at all; any other vector falls
   * back to the emitted port kernel (arm 4) over its own lanes, the blended body. The slim body
   * is written into the drive loop itself and every one of its Vector API operations is in the
   * same method, so no vector crosses a call boundary and C2 compiles the loop as straight-line
   * vector code; a helper that took or returned a vector would box it, as the allocation note
   * shows. The slim body's constants and operations are the port's, in the port's order, and the
   * bit check holds them to arm 4 over every input class.
   */

  // The port's constants the slim body reads, in the port's shortest decimals.
  private static final double ONE = 1.0;
  private static final double LN2HI = 0.6931471803691238;
  private static final double LN2LO = 1.9082149292705877e-10;
  private static final double INVLN2 = 1.4426950408889634;
  private static final double Q1 = -0.03333333333333313;
  private static final double Q2 = 0.0015873015872548146;
  private static final double Q3 = -7.93650757867488e-05;
  private static final double Q4 = 4.008217827329362e-06;
  private static final double Q5 = -2.0109921818362437e-07;
  private static final double P1 = 0.16666666666666602;
  private static final double P2 = -0.0027777777777015593;
  private static final double P3 = 6.613756321437934e-05;
  private static final double P4 = -1.6533902205465252e-06;
  private static final double P5 = 4.1381367970572385e-08;
  private static final long HALF_BITS = 0x3fe00000_00000000L;
  private static final long DK_MAGIC_BITS = 0x43380000_00000000L;
  private static final double DK_MAGIC = 0x1.8p52;
  private static final int HX_HALF_LN2 = 0x3fd62e42;
  private static final int HX_22 = 0x40360000;
  private static final int HX_ONE = 0x3ff00000;
  private static final int HX_TINY_SINH = 0x3e300000;
  private static final int HX_COSH_SMALL = 0x3fd62e43;
  private static final int HX_TINY_EXPM1 = 0x3c900000;
  private static final int HX_TINY_55 = 0x3c800000;
  private static final long K_FAR = 56;
  private static final long K_SPLIT = 20;
  private static final long ONE_HI = 0x3ff00000L;

  /** The bits of the double whose high word is {@code h}, as the port's compares read them. */
  private static long fromHi(int h) {
    return Integer.toUnsignedLong(h) << 32;
  }

  /** How many of the buffer's vectors the slim body would take, a diagnostic, never timed. */
  private static int fastVectors(Fn fn, double[] xs) {
    long tiny = switch (fn) {
      // The port computes expm1Core on |x| for sinh and tanh, whose own tiny return is |x| below
      // 2^-28 (sinh) or x*(1+x) below 2^-55 (tanh); cosh calls expm1, whose tiny return starts
      // at 2^-54.
      case SINH -> fromHi(HX_TINY_SINH);
      case COSH -> fromHi(HX_TINY_EXPM1);
      case TANH -> fromHi(HX_TINY_55);
    };
    int fast = 0;
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      LongVector absBits = ((LongVector) DoubleVector.fromArray(SPECIES, xs, i)
          .viewAsIntegralLanes()).and(Long.MAX_VALUE);
      if (absBits.reduceLanes(VectorOperators.MAX) < fromHi(HX_22)
          && absBits.reduceLanes(VectorOperators.MIN) >= tiny) {
        fast++;
      }
    }
    return fast;
  }

  /**
   * Arm 5's drive, a vector at a time: the slim body when every lane is ordinary, and the
   * emitted port kernel (arm 4) over the vector's own lanes otherwise. The fallback is the
   * blended body verbatim, so a rare vector costs the kernel call's granularity, not a second
   * hand-written body; ordinary data never takes it. The slim body is written out in the loop,
   * not in a method, so its vectors never escape to the heap.
   */
  private static final class ShapeDrive {
    private final Fn fn;
    private final VarkaFusedKernel port;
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
    private final int lanes = SPECIES.length();

    ShapeDrive(Kernel portKernel, Buffers b) {
      this.fn = portKernel.fn();
      this.port = portKernel.kernel();
      this.lits = portKernel.lits();
      this.in = b.in();
      this.out = b.shape();
      this.validity = b.shapeValidity();
      this.scratch = VarkaEmitterTestSupport.scratch(port, CHUNK);
    }

    int drive() {
      int status = 0;
      long tiny = switch (fn) {
        case SINH -> fromHi(HX_TINY_SINH);
        case COSH -> fromHi(HX_TINY_EXPM1);
        case TANH -> fromHi(HX_TINY_55);
      };
      for (int i = 0; i < BUFFER_ROWS; i += lanes) {
        long at = i * 8L;
        DoubleVector x = DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER);
        LongVector bits = (LongVector) x.viewAsIntegralLanes();
        LongVector absBits = bits.and(Long.MAX_VALUE);
        long max = absBits.reduceLanes(VectorOperators.MAX);
        long min = absBits.reduceLanes(VectorOperators.MIN);
        if (max < fromHi(HX_22) && min >= tiny) {
          DoubleVector ax = (DoubleVector) absBits.viewAsFloatingLanes();
          DoubleVector operand;
          if (fn == Fn.TANH) {
            // Lines 71 and 74: expm1(two*fabs(x)) from one, expm1(-two*fabs(x)) below it.
            VectorMask<Double> atLeastOne =
                absBits.compare(VectorOperators.GE, fromHi(HX_ONE)).cast(SPECIES);
            operand = ax.mul(-2.0).blend(ax.mul(2.0), atLeastOne);
          } else {
            operand = ax;
          }
          // The reduction e_exp.c and s_expm1.c share (the port's `reduce`), written out here:
          // no vector leaves this method.
          LongVector rb = (LongVector) operand.viewAsIntegralLanes();
          LongVector rabs = rb.and(Long.MAX_VALUE);
          VectorMask<Double> reduced =
              rabs.compare(VectorOperators.GE, fromHi(HX_HALF_LN2 + 1)).cast(SPECIES);
          DoubleVector halF =
              (DoubleVector) rb.and(Long.MIN_VALUE).or(HALF_BITS).viewAsFloatingLanes();
          DoubleVector kArg =
              DoubleVector.zero(SPECIES).blend(operand.mul(INVLN2).add(halF), reduced);
          LongVector k = (LongVector) kArg.convertShape(VectorOperators.D2L, LONG_SPECIES, 0);
          DoubleVector redT =
              ((DoubleVector) k.add(DK_MAGIC_BITS).viewAsFloatingLanes()).sub(DK_MAGIC);
          DoubleVector hi = operand.sub(redT.mul(LN2HI));
          DoubleVector lo = redT.mul(LN2LO);
          DoubleVector r = hi.sub(lo);
          DoubleVector c = hi.sub(r).sub(lo);
          // The port's `expm1Core`.
          DoubleVector hfx = r.mul(0.5);
          DoubleVector hxs = r.mul(hfx);
          DoubleVector r1 = hxs.mul(Q5).add(Q4);
          r1 = r1.mul(hxs).add(Q3).mul(hxs).add(Q2).mul(hxs).add(Q1).mul(hxs).add(ONE);
          DoubleVector tt = DoubleVector.broadcast(SPECIES, 3.0).sub(r1.mul(hfx));
          DoubleVector e = hxs.mul(r1.sub(tt)
              .div(DoubleVector.broadcast(SPECIES, 6.0).sub(r.mul(tt))));
          DoubleVector em = r.mul(e.sub(c)).sub(c).sub(hxs);
          DoubleVector rMinusE = r.sub(em);
          VectorMask<Long> far = k.compare(VectorOperators.LE, -2L)
              .or(k.compare(VectorOperators.GT, K_FAR));
          VectorMask<Long> mid = k.compare(VectorOperators.GE, 2L)
              .and(k.compare(VectorOperators.LT, K_SPLIT));
          VectorMask<Long> high = k.compare(VectorOperators.GE, K_SPLIT).and(far.not());
          LongVector midWord = LongVector.broadcast(LONG_SPECIES, ONE_HI)
              .sub(LongVector.broadcast(LONG_SPECIES, 0x200000L)
                  .lanewise(VectorOperators.LSHR, k));
          LongVector highWord = LongVector.broadcast(LONG_SPECIES, 0x3ffL).sub(k)
              .lanewise(VectorOperators.LSHL, 20L);
          LongVector tWord = LongVector.broadcast(LONG_SPECIES, ONE_HI).blend(midWord, mid)
              .blend(highWord, high);
          DoubleVector tv = (DoubleVector) tWord.lanewise(VectorOperators.LSHL, 32L)
              .viewAsFloatingLanes();
          DoubleVector y = tv.sub(em.sub(r))
              .blend(r.sub(em.add(tv)).add(ONE), high.cast(SPECIES));
          DoubleVector scaled = (DoubleVector) ((LongVector) y.viewAsIntegralLanes())
              .add(k.lanewise(VectorOperators.LSHL, 52L)).viewAsFloatingLanes();
          DoubleVector t = scaled.blend(scaled.sub(ONE), far.cast(SPECIES));
          DoubleVector kOne = rMinusE.mul(2.0).add(ONE)
              .blend(em.sub(r.add(0.5)).mul(-2.0), r.compare(VectorOperators.LT, -0.25));
          t = t.blend(kOne, k.compare(VectorOperators.EQ, 1L).cast(SPECIES));
          t = t.blend(rMinusE.mul(0.5).sub(0.5),
              k.compare(VectorOperators.EQ, -1L).cast(SPECIES));
          t = t.blend(rMinusE, k.compare(VectorOperators.EQ, 0L).cast(SPECIES));
          DoubleVector value = switch (fn) {
            case SINH -> {
              // Lines 65-66: q = (|x| < 1 ? t*t : t)/(t+1); h*(2t-q) or h*(t+q).
              VectorMask<Double> belowOne =
                  absBits.compare(VectorOperators.LT, fromHi(HX_ONE)).cast(SPECIES);
              DoubleVector q = t.blend(t.mul(t), belowOne).div(t.add(ONE));
              DoubleVector small = t.add(q).blend(t.mul(2.0).sub(q), belowOne);
              DoubleVector h = (DoubleVector) bits.and(Long.MIN_VALUE).or(HALF_BITS)
                  .viewAsFloatingLanes();
              yield h.mul(small);
            }
            case COSH -> {
              // t = expm1(|x|), e = exp(|x|): every operation below runs only on ordinary
              // lanes, so the window, overflow and tiny returns are not computed. A lane below
              // 0.5*ln2 is the small form below, where e is discarded, so this exp needs no
              // tiny return even for |x| in [2^-54, 2^-28).
              LongVector eb = (LongVector) ax.viewAsIntegralLanes();
              LongVector eabs = eb.and(Long.MAX_VALUE);
              VectorMask<Double> ered =
                  eabs.compare(VectorOperators.GE, fromHi(HX_HALF_LN2 + 1)).cast(SPECIES);
              DoubleVector ehalF =
                  (DoubleVector) eb.and(Long.MIN_VALUE).or(HALF_BITS).viewAsFloatingLanes();
              DoubleVector ekArg =
                  DoubleVector.zero(SPECIES).blend(ax.mul(INVLN2).add(ehalF), ered);
              LongVector ek =
                  (LongVector) ekArg.convertShape(VectorOperators.D2L, LONG_SPECIES, 0);
              DoubleVector eredT = ((DoubleVector) ek.add(DK_MAGIC_BITS).viewAsFloatingLanes())
                  .sub(DK_MAGIC);
              DoubleVector ehi = ax.sub(eredT.mul(LN2HI));
              DoubleVector elo = eredT.mul(LN2LO);
              DoubleVector er = ehi.sub(elo);
              DoubleVector ett = er.mul(er);
              DoubleVector epoly = ett.mul(P5).add(P4);
              epoly = epoly.mul(ett).add(P3).mul(ett).add(P2).mul(ett).add(P1);
              DoubleVector ec = er.sub(ett.mul(epoly));
              DoubleVector efrac = er.mul(ec)
                  .div(DoubleVector.broadcast(SPECIES, 2.0).sub(ec));
              DoubleVector ey = DoubleVector.broadcast(SPECIES, ONE)
                  .sub(elo.sub(efrac).sub(ehi));
              DoubleVector ev = (DoubleVector) ((LongVector) ey.viewAsIntegralLanes())
                  .add(ek.lanewise(VectorOperators.LSHL, 52L)).viewAsFloatingLanes();
              DoubleVector w1 = t.add(ONE);
              DoubleVector he = ev.mul(0.5);
              VectorMask<Double> small =
                  absBits.compare(VectorOperators.LT, fromHi(HX_COSH_SMALL)).cast(SPECIES);
              DoubleVector q = DoubleVector.broadcast(SPECIES, 0.5).blend(t.mul(t), small)
                  .div(ev.blend(w1.add(w1), small));
              yield he.add(q).blend(q.add(ONE), small);
            }
            case TANH -> {
              // z = 1 - 2/(t+2) from one, -t/(t+2) below; sign applied last.
              VectorMask<Double> atLeastOne =
                  absBits.compare(VectorOperators.GE, fromHi(HX_ONE)).cast(SPECIES);
              DoubleVector two = DoubleVector.broadcast(SPECIES, 2.0);
              DoubleVector one = DoubleVector.broadcast(SPECIES, ONE);
              DoubleVector q = t.neg().blend(two, atLeastOne).div(t.add(two));
              DoubleVector z = q.blend(one.sub(q), atLeastOne);
              VectorMask<Double> negative =
                  bits.compare(VectorOperators.LT, 0L).cast(SPECIES);
              yield z.blend(z.neg(), negative);
            }
          };
          value.intoMemorySegment(out, at, ORDER);
        } else {
          src[0] = in.address() + at;
          dst[0] = out.address() + at;
          // Arm 5 never reads the output validity: every input row is a value, so each fallback
          // lane is valid. The kernel still writes a whole word of it, so point it at one byte
          // of a dedicated segment instead of at a bit offset, which a lane count below eight
          // cannot express through the pointer's bit zero.
          dstValidity[0] = validity.address();
          status |= port.run(src, srcValidity, nulls, dst, dstValidity, intLits, lits, lanes,
              scratch);
        }
      }
      return status;
    }

    void driveChecked() {
      int status = drive();
      if (status != 0) {
        throw requirementFailed("arm 5's fallback kernel declined a vector: status " + status);
      }
    }
  }

  /** A kernel over the buffer in chunks of {@link #CHUNK}; the status of every call ORed. */
  private static final class KernelDrive {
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

    KernelDrive(Kernel k, Buffers b) {
      this.kernel = k.kernel();
      this.lits = k.lits();
      this.in = b.in();
      this.out = k.inline() ? b.port() : b.call();
      this.validity = k.inline() ? b.portValidity() : b.callValidity();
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

    /** Whether the kernel marked row {@code i} valid, in the output of the last drive. */
    boolean valid(int i) {
      return (validity.get(ValueLayout.JAVA_BYTE, i / 8) & (1 << (i % 8))) != 0;
    }
  }

  // ---------------------------------------------------------------------------------------
  // Setup and the checks
  // ---------------------------------------------------------------------------------------

  /** Emits and loads {@code fn}'s kernel, the port inline or the per-lane call. */
  private Kernel kernel(Fn fn, boolean inline, VarkaGeneratedClassLoader loader) {
    var table = new VarkaMathPort.Table();
    var x = new ColumnRef(0, LaneType.DOUBLE);
    VarkaVectorIR root;
    if (inline) {
      var port = new VarkaMathPort(table);
      root = switch (fn) {
        case SINH -> port.sinh(x);
        case COSH -> port.cosh(x);
        case TANH -> port.tanh(x);
      };
    } else {
      root = new MathUnary(switch (fn) {
        case SINH -> MathFn.SINH;
        case COSH -> MathFn.COSH;
        case TANH -> MathFn.TANH;
      }, x);
    }
    long[] lits = table.values();
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaHyperbolicBench" + id;
    byte[] bytes = VarkaLoopEmitter.emit(name, List.of(root), 1, lits.length, null, null,
        VarkaEmitOptions.DEFAULTS);
    return new Kernel(fn, inline, defineKernel(loader, name, bytes), lits, bytes);
  }

  /**
   * The lane count the vector arms run at, or a failure when they would differ: every species
   * constant the kernel's bytecode reads ({@code LongVector.SPECIES_256} and
   * {@code DoubleVector.SPECIES_256}, or {@code SPECIES_PREFERRED} when no width is baked, and
   * the int species {@code k} passes through) must be as wide in bits as the library's species.
   */
  private static int lanes(Kernel k) {
    var read = new TreeMap<String, Integer>();
    for (MethodModel m : ClassFile.of().parse(k.bytes()).methods()) {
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
    String which = k.fn() + " " + k.form();
    require(!read.isEmpty(), "the " + which + " kernel reads no species constant");
    require(read.values().stream().allMatch(n -> n == SPECIES.vectorBitSize()), "the " + which
        + " kernel's species, by bits, " + read + " and the library's " + SPECIES.vectorBitSize()
        + " bits differ");
    require(CHUNK % SPECIES.length() == 0, SPECIES.length() + " lanes do not divide " + CHUNK);
    // The kernel's own width, not the library's: the caller's cross-kernel check compares what
    // each kernel emits, so a constant here would make that check vacuous.
    return read.values().iterator().next() / 64;
  }

  private static int speciesBits(String owner, String field) {
    try {
      return ((VectorSpecies<?>) Class.forName(owner).getField(field).get(null)).vectorBitSize();
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot read " + owner + "." + field, e);
    }
  }

  /** The vfdlibm jar's file name, checked to be {@link #VFDLIBM_VERSION}'s. */
  private static String vfdlibmJar() {
    var source = VFdlibm.class.getProtectionDomain().getCodeSource();
    String path = source == null ? "" : source.getLocation().getPath();
    String jar = path.substring(path.lastIndexOf('/') + 1);
    require(Pattern.matches("vfdlibm-" + Pattern.quote(VFDLIBM_VERSION) + "\\.jar", jar),
        "VFdlibm was loaded from \"" + path + "\", not a vfdlibm-" + VFDLIBM_VERSION + ".jar");
    return jar;
  }

  /**
   * Runs the arms once over {@code inputs}, fails on any row whose bits differ inside a group
   * (the stock Spark projection with the per-lane call kernel; {@code StrictMath}, vfdlibm and,
   * when it settled, the port kernel), and returns the rows on which the two groups differ. An
   * unsettled port is not compared: it is the arm the caller leaves out, and holding code C2
   * never compiled to {@code StrictMath} is the false failure VARKA-716 warns of.
   */
  private static int checkBits(Fn fn, UnsafeProjection projection, Buffers b, KernelDrive call,
      KernelDrive port, ShapeDrive shape, boolean portSettled, Inputs inputs) {
    b.fill(inputs.xs());
    b.call().fill((byte) 0x5A);
    b.port().fill((byte) 0x5A);
    b.shape().fill((byte) 0x5A);
    b.callValidity().fill((byte) 0);
    b.portValidity().fill((byte) 0);
    b.shapeValidity().fill((byte) 0);
    sparkDrive(projection, b.row(), inputs.xs(), b.spark());
    strict(fn, b);
    library(fn, b);
    call.driveChecked();
    if (portSettled) {
      port.driveChecked();
      shape.driveChecked();
    }
    String name = fn.name().toLowerCase(Locale.ROOT);
    int groupsDiffer = 0;
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      long spark = Double.doubleToRawLongBits(b.spark()[i]);
      long perLane = b.call().get(ValueLayout.JAVA_LONG, at);
      long strict = b.strict().get(ValueLayout.JAVA_LONG, at);
      long lib = b.library().get(ValueLayout.JAVA_LONG, at);
      boolean portOk = true;
      boolean shapeOk = true;
      String portPart = " (the port arm did not settle, so it is not compared)";
      if (portSettled) {
        long ported = b.port().get(ValueLayout.JAVA_LONG, at);
        long shaped = b.shape().get(ValueLayout.JAVA_LONG, at);
        portOk = ported == strict && port.valid(i);
        shapeOk = shaped == ported;
        portPart = String.format(Locale.ROOT, "; 0x%016x (valid %b) by the port kernel, "
            + "0x%016x by arm 5's shape-dispatched port", ported, port.valid(i), shaped);
      }
      if (perLane != spark || !call.valid(i) || lib != strict || !portOk || !shapeOk) {
        throw requirementFailed(String.format(Locale.ROOT,
            "%s, %s, row %d: %s(%s) is 0x%016x by vanilla Spark and 0x%016x (valid %b) by the "
                + "per-lane call kernel; 0x%016x by StrictMath, 0x%016x by vfdlibm%s", name,
            inputs.label(), i, name, inputs.xs()[i], spark, perLane, call.valid(i), strict, lib,
            portPart));
      }
      groupsDiffer += spark != strict ? 1 : 0;
    }
    return groupsDiffer;
  }

  /** The note on how many rows {@code Math} and {@code StrictMath} differ on. */
  private static String groupsNote(Fn fn, Inputs in, int differ) {
    return "Math." + fn.name().toLowerCase(Locale.ROOT) + " (vanilla Spark's per-row call) and "
        + "StrictMath differ on " + differ + " of " + BUFFER_ROWS + " rows, " + in.label()
        + (fn == Fn.TANH
            ? " (0 is the reading on JDK 25 on aarch64; on x86 Math.tanh is Intel's stub, and "
                + "a nonzero count is expected)"
            : " (0 is the reading on JDK 25)");
  }

  /**
   * The bytes each arm allocates in a pass over {@code in}, the least of
   * {@link #ALLOCATION_PASSES}, as a line for the results file.
   */
  private static String allocation(Fn fn, UnsafeProjection projection, Buffers b,
      KernelDrive call, KernelDrive port, ShapeDrive shape, Inputs in) {
    b.fill(in.xs());
    return "allocated in one pass, " + fn.name().toLowerCase(Locale.ROOT) + ", " + in.label()
        + ": vanilla Spark "
        + allocated(() -> sparkDrive(projection, b.row(), in.xs(), b.spark()))
        + " B, vfdlibm " + allocated(() -> library(fn, b)) + " B, per-lane call kernel "
        + allocated(call::driveChecked) + " B, port kernel " + allocated(port::driveChecked)
        + " B, shape-dispatched port " + allocated(shape::driveChecked) + " B";
  }

  /** The passes an allocation reading takes the least of. */
  private static final int ALLOCATION_PASSES = 8;

  /** The fewest bytes the current thread allocates in one run of {@code body}. */
  private static long allocated(Runnable body) {
    var mx = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long least = Long.MAX_VALUE;
    // The least of several passes: a pass that runs while C2 swaps in new code can allocate
    // once, on the thread, where the steady loop allocates nothing.
    for (int pass = 0; pass < ALLOCATION_PASSES; pass++) {
      long before = mx.getCurrentThreadAllocatedBytes();
      body.run();
      least = Math.min(least, mx.getCurrentThreadAllocatedBytes() - before);
    }
    return least;
  }

  // ---------------------------------------------------------------------------------------
  // The run
  // ---------------------------------------------------------------------------------------

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    String jar = vfdlibmJar();
    require(dryRun() || ManagementFactory.getRuntimeMXBean().getInputArguments()
        .contains(INLINE_FLAG), "a timed run needs " + INLINE_FLAG + " on the JVM, or the "
        + "vfdlibm row times its vectors boxed across a call");
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      // One pair of kernels a function: the per-lane call, then the port.
      List<Kernel[]> pairs = List.of(
          new Kernel[] {kernel(Fn.SINH, false, loader), kernel(Fn.SINH, true, loader)},
          new Kernel[] {kernel(Fn.COSH, false, loader), kernel(Fn.COSH, true, loader)},
          new Kernel[] {kernel(Fn.TANH, false, loader), kernel(Fn.TANH, true, loader)});
      int lanes = lanes(pairs.get(0)[0]);
      for (Kernel[] pair : pairs) {
        for (Kernel k : pair) {
          require(lanes(k) == lanes, "the kernels run at different lane counts");
        }
      }
      reportCaseIds();
      // The stock Spark projections: one catalyst expression a function, compiled by Spark's
      // own generator and reused for every class.
      List<UnsafeProjection> sparks = new ArrayList<>(pairs.size());
      for (Kernel[] pair : pairs) {
        sparks.add(sparkProjection(pair[0].fn()));
      }
      List<Inputs> classes = inputs();
      Buffers b = Buffers.of(arena);
      // Arm 5's dispatch drives each function's lanes through the slim body or, for a rare
      // vector, the port kernel it wraps (arm 4).
      List<ShapeDrive> shapes = new ArrayList<>(pairs.size());
      for (Kernel[] pair : pairs) {
        shapes.add(new ShapeDrive(pair[1], b));
      }
      // The witness records from before any kernel runs, so it sees every compile of each.
      var witness = VarkaTierWitness.get();
      for (Kernel[] pair : pairs) {
        for (Kernel k : pair) {
          witness.watch(k.kernel().getClass().getName());
        }
      }
      if (dryRun()) {
        System.out.println(powNote());
        int passes = numRows / BUFFER_ROWS;
        for (int f = 0; f < pairs.size(); f++) {
          Kernel[] pair = pairs.get(f);
          Fn fn = pair[0].fn();
          String name = fn.name().toLowerCase(Locale.ROOT);
          var call = new KernelDrive(pair[0], b);
          var port = new KernelDrive(pair[1], b);
          var shape = shapes.get(f);
          System.out.println("dry run, " + formLine(fn, sparks.get(f), lanes));
          String decline = portDecline(fn, lanes);
          if (!decline.isEmpty()) {
            System.out.println("dry run, " + decline);
          }
          // Settle both kernels before the check: a port has answered wrong bits while its
          // class compiled by OSR (VARKA-716), and only settled code is held to StrictMath.
          b.fill(classes.get(0).xs());
          SettleResult callResult = settle(call, passes);
          SettleResult portResult = settle(port, passes);
          System.out.println("dry run, tier of the " + name + " kernel, " + pair[0].form()
              + ": " + callResult.text());
          System.out.println("dry run, tier of the " + name + " kernel, " + pair[1].form()
              + ": " + portResult.text());
          if (!portResult.settled()) {
            System.out.println("dry run, " + name + ": arm 4 (the port inline) declined: "
                + portResult.text());
          }
          for (Inputs in : classes) {
            int differ = checkBits(fn, sparks.get(f), b, call, port, shape,
                portResult.settled(), in);
            System.out.println("dry run, " + title(fn) + ", " + in.label() + ": "
                + BUFFER_ROWS + " rows give the same bits inside each group; "
                + groupsNote(fn, in, differ));
            System.out.println("dry run, arm 5 dispatch, " + name + ", " + in.label() + ": "
                + fastVectors(fn, in.xs()) + " of " + BUFFER_ROWS / SPECIES.length()
                + " vectors took the slim body, the rest the fallback");
          }
          if (portResult.settled()) {
            System.out.println("dry run, arm 5 (" + name + "): a hand-written Vector API "
                + "preview of a shape-dispatched codegen, held bit for bit to arm 4 over every "
                + "class");
          } else {
            System.out.println("dry run, " + name + ": arm 5 declined with arm 4: its fallback "
                + "is arm 4's kernel");
          }
        }
        System.out.println("dry run, " + lanes + " lanes, " + jar);
        return;
      }
      // Every per-row and library loop sees every class before any is timed, so a table does
      // not depend on the order the classes run in: a loop compiled on the ordinary class alone
      // would carry the rare lanes' paths as traps, and the first special lane would deoptimize
      // it. The kernels have no such path; the port blends every branch, the call has no branch.
      for (int f = 0; f < pairs.size(); f++) {
        Fn fn = pairs.get(f)[0].fn();
        UnsafeProjection projection = sparks.get(f);
        for (int round = 0; round < WARM_ROUNDS; round++) {
          for (Inputs in : classes) {
            b.fill(in.xs());
            sparkDrive(projection, b.row(), in.xs(), b.spark());
            strict(fn, b);
            library(fn, b);
            shapes.get(f).drive();
          }
        }
      }
      for (int f = 0; f < pairs.size(); f++) {
        Kernel[] pair = pairs.get(f);
        UnsafeProjection projection = sparks.get(f);
        ShapeDrive shape = shapes.get(f);
        boolean first = f == 0;
        section(title(pair[0].fn()), () -> {
          if (first) {
            note(powNote());
          }
          note(lanes + " doubles a vector (" + lanes * 64 + "-bit) for the Varka kernels and "
              + "vfdlibm alike; vfdlibm from " + jar + ", its bodies inlined by " + INLINE_FLAG);
          note(formLine(pair[0].fn(), projection, lanes));
          String decline = portDecline(pair[0].fn(), lanes);
          if (!decline.isEmpty()) {
            note(decline);
          }
          for (Inputs in : classes) {
            runClass(pair, projection, shape, b, in);
          }
        });
      }
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  private static String title(Fn fn) {
    String name = fn.name().toLowerCase(Locale.ROOT);
    return name + "(x): vanilla Spark, vfdlibm " + VFDLIBM_VERSION + ", and Varka's call and port";
  }

  /**
   * The line that names each arm's actual form, so a reader sees which code ran and not only a
   * number: the stock projection's generated class, the library's entry point, and the two
   * kernels' lane count.
   */
  private static String formLine(Fn fn, UnsafeProjection projection, int lanes) {
    String name = fn.name().toLowerCase(Locale.ROOT);
    return name + "(form): arm 1 vanilla Spark, stock codegen ("
        + projection.getClass().getSimpleName() + "); arm 2 vfdlibm " + VFDLIBM_VERSION
        + " VFdlibm." + name + ", one call per vector; arm 3 Varka kernel, the per-lane call; "
        + "arm 4 Varka kernel, the port inline; arm 5 a hand-written Vector API preview of a "
        + "shape-dispatched port (ordinary vectors run a slim body, rare vectors fall back to "
        + "arm 4), not the compiler's output; " + lanes + " doubles a vector ("
        + lanes * 64 + "-bit)";
  }

  /**
   * The line that tells a reader what {@code pow} did: its arms arrive with the row that wires
   * {@code mathPortPow}, so on a checkout without that flag the line says it is not built here
   * rather than a row that would read as a number.
   */
  private static String powNote() {
    boolean wired;
    try {
      VarkaEmitOptions.class.getMethod("withMathPortPow", boolean.class);
      wired = true;
    } catch (NoSuchMethodException e) {
      wired = false;
    }
    return wired
        ? "pow: mathPortPow is in this checkout; its four arms are VARKA-358's to add here"
        : "pow: not built here (mathPortPow is not in this checkout; VARKA-358 owns it)";
  }

  /** One class of one function: the bit check, the arms timed, and the notes. */
  private void runClass(Kernel[] pair, UnsafeProjection projection, ShapeDrive shape, Buffers b,
      Inputs in) {
    Fn fn = pair[0].fn();
    String name = fn.name().toLowerCase(Locale.ROOT);
    var call = new KernelDrive(pair[0], b);
    var port = new KernelDrive(pair[1], b);
    int passes = numRows / BUFFER_ROWS;
    b.fill(in.xs());
    // Settle before timing: a rate printed for code C2 has not compiled is noise. The check
    // waits for the settle because a port has answered wrong bits while its class compiled by
    // OSR (VARKA-716), and only settled code is held to StrictMath. The per-lane call is the
    // harness's own and must settle; the port may be declined by a host fact, and then its arm
    // is left out with a line saying so rather than a number that reads as equal.
    SettleResult callResult = settle(call, passes);
    SettleResult portResult = settle(port, passes);
    require(callResult.settled(), name + ", " + in.label()
        + ": the per-lane call arm did not settle: " + callResult.text());
    if (!portResult.settled()) {
      note(name + ", " + in.label() + ": arm 4 (the port inline) declined: "
          + portResult.text());
    }
    int differ = checkBits(fn, projection, b, call, port, shape, portResult.settled(), in);
    var benchmark = benchmark(name + ", " + in.label() + ", " + passes + " passes over "
        + BUFFER_ROWS + " rows", (long) passes * BUFFER_ROWS).timed().build();
    benchmark.addCase("vanilla Spark, stock codegen", iteration -> {
      for (int p = 0; p < passes; p++) {
        sparkDrive(projection, b.row(), in.xs(), b.spark());
      }
    });
    benchmark.addCase("vfdlibm " + VFDLIBM_VERSION + " VFdlibm." + name + ", one call per vector",
        iteration -> {
          for (int p = 0; p < passes; p++) {
            library(fn, b);
          }
        });
    benchmark.addTimerCase("Varka kernel, the per-lane call", timer -> {
      timer.startTiming();
      for (int p = 0; p < passes; p++) {
        call.drive();
      }
      timer.stopTiming();
    });
    if (portResult.settled()) {
      benchmark.addTimerCase("Varka kernel, the port inline", timer -> {
        timer.startTiming();
        for (int p = 0; p < passes; p++) {
          port.drive();
        }
        timer.stopTiming();
      });
      benchmark.addTimerCase(
          "Varka kernel, the shape-dispatched port (hand-written preview, arm 5)", timer -> {
            timer.startTiming();
            for (int p = 0; p < passes; p++) {
              shape.drive();
            }
            timer.stopTiming();
          });
    }
    runCases(benchmark);
    note(groupsNote(fn, in, differ));
    note(allocation(fn, projection, b, call, port, shape, in));
    note("tier of the " + name + " kernels, " + in.label() + ": per-lane call "
        + callResult.text() + "; port " + portResult.text());
    if (portResult.settled()) {
      note("arm 5 (" + name + ", " + in.label() + "): a hand-written Vector API preview of a "
          + "shape-dispatched codegen, not the compiler's output; rare vectors fall back to "
          + "arm 4 one vector at a time, so a class with special rows measures that call's "
          + "granularity");
      note("arm 5 dispatch, " + name + ", " + in.label() + ": " + fastVectors(fn, in.xs())
          + " of " + BUFFER_ROWS / SPECIES.length() + " vectors took the slim body, the rest "
          + "the fallback");
    }
  }

  /** A settle's verdict and the note that says how it ended. */
  private record SettleResult(boolean settled, String text) {}

  /** Drives the kernel until the tier witness reads every dense loop as C2 code. */
  private static SettleResult settle(KernelDrive drive, int passes) {
    Class<?> kernelClass = drive.kernel.getClass();
    var s = new Settle(kernelClass, VarkaEmitterTestSupport.loopLevels(kernelClass).keySet(),
        Map.of(), () -> {
          for (int p = 0; p < passes; p++) {
            drive.driveChecked();
          }
        },
        new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS), true);
    TierState t = Settle.drive(s);
    // A skipped arm is not timed, so drop the settle's "timed as it is" clause: it would tell a
    // reader the number is in a table the arm is not in.
    String why = t.why().replace("; timed as it is)", ")");
    return new SettleResult(t.settled(), (t.settled() ? "settled" : "not settled" + why)
        + " after " + t.drives() + " drives, loops C2 " + t.loopsC2() + ", kernel code "
        + t.kernelLevels());
  }
}
