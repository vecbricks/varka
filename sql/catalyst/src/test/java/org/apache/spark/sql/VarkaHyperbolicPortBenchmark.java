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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.regex.Pattern;

import io.github.vecbricks.vfdlibm.VFdlibm;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathUnary;

/**
 * What Varka's fdlibm ports of {@code sinh}, {@code cosh} and {@code tanh} are worth in speed
 * against the per-lane calls Varka emits without them (row 357, parts 357b3 and 357b5): four
 * arms over the same inputs, so the tables compare speed only.
 *
 * <ul>
 *   <li>{@code Math.<fn>, one call per row}: the call Spark's row path makes for each row, in a
 *       plain loop. It is the first case of every table, so the {@code Relative} column reads
 *       against it.</li>
 *   <li>{@code vfdlibm 0.3.2 VFdlibm.<fn>, one call per vector}: the library's public entry over
 *       the same buffer. It finishes the lanes outside its common range with one
 *       {@code StrictMath} call each, so a vector holding such a lane costs more.</li>
 *   <li>{@code Varka kernel, the per-lane call}: {@code new MathUnary(MathFn.SINH, x)} emitted
 *       as any kernel is, which calls {@code Math.sinh} once a lane. It is what the compiler
 *       builds when a function's port flag is off.</li>
 *   <li>{@code Varka kernel, the port inline}: {@link VarkaMathPort}'s expansion of the function,
 *       emitted as a kernel. It computes every branch of fdlibm's C in every lane, so it costs
 *       the same whatever the lanes hold.</li>
 * </ul>
 *
 * <p><b>The kernels</b> are built as {@code VarkaMathPortBenchmark} builds its port, without the
 * SQL layer: the root over one {@code DOUBLE} column, the port's constants in a
 * {@link VarkaMathPort.Table}, emitted once by {@link VarkaLoopEmitter} under
 * {@link VarkaEmitOptions#DEFAULTS}. A timed case calls only the kernel's {@code run}, over the
 * buffer in chunks of {@link #CHUNK} rows, Spark's batch size; the other two arms are one loop
 * over the whole buffer.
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
 * <p><b>Before timing</b>, each function's four arms run over each class and their raw bits are
 * compared row by row, in two groups: the {@code Math} loop and the per-lane call kernel must
 * agree (both are {@code Math.<fn>}), and {@code StrictMath.<fn>} per row (computed once, not
 * timed), {@code vfdlibm} and the port kernel must agree; any difference inside a group fails
 * the run, as does an invalid kernel row. Then a note per table says on how many rows the two
 * groups differ: 0 is the expected reading on JDK 25 for {@code sinh} and {@code cosh}, where
 * {@code Math.sinh} and {@code Math.cosh} delegate to {@code StrictMath}, and for {@code tanh}
 * on aarch64, where {@code Math.tanh} is fdlibm; on x86 {@code Math.tanh} is Intel's stub, and
 * its count of rows is not 0. It is a reading, not a check, since another JDK may give another
 * count. After the table, notes record the bytes each arm allocated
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
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) emits all four kernels, runs the bit check
 * over every class, settles each of the four kernels once, and times nothing; it needs no
 * flag.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact), at 256 and
 * at 128 bits:
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaHyperbolicPortBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaHyperbolicPortBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="-XX:MaxVectorSize=16 \
 *     -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
 * </pre>
 * and, for {@code tanh}'s Arm default, the same with {@code -f runner=ubuntu-24.04-arm} and
 * {@code -f expected-cpu="Neoverse-N2"}; and on the laptop:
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
  // The four arms
  // ---------------------------------------------------------------------------------------

  /** The buffers of one class: the input and each arm's output, all off the heap. */
  private record Buffers(MemorySegment in, MemorySegment math, MemorySegment strict,
      MemorySegment library, MemorySegment call, MemorySegment callValidity,
      MemorySegment port, MemorySegment portValidity) {

    static Buffers of(Arena arena) {
      long bytes = BUFFER_ROWS * 8L;
      long validity = BUFFER_ROWS / 8 + 8;
      // A word-writing kernel owns the whole last word of its validity.
      return new Buffers(arena.allocate(bytes, 64), arena.allocate(bytes, 64),
          arena.allocate(bytes, 64), arena.allocate(bytes, 64), arena.allocate(bytes, 64),
          arena.allocate(validity, 64), arena.allocate(bytes, 64), arena.allocate(validity, 64));
    }

    void fill(double[] xs) {
      for (int i = 0; i < BUFFER_ROWS; i++) {
        in.set(ValueLayout.JAVA_DOUBLE, i * 8L, xs[i]);
      }
    }
  }

  /*
   * One loop method per function in each arm, each with a direct call, so each loop has its own
   * profile and C2 inlines the call into it; only the switch above the loops is shared by the two
   * functions, one branch a pass. A call left out of line would box the library's vectors, as
   * the allocation notes would show.
   */

  private static void mathSinh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      out.set(ValueLayout.JAVA_DOUBLE, at, Math.sinh(in.get(ValueLayout.JAVA_DOUBLE, at)));
    }
  }

  private static void mathCosh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      out.set(ValueLayout.JAVA_DOUBLE, at, Math.cosh(in.get(ValueLayout.JAVA_DOUBLE, at)));
    }
  }

  private static void mathTanh(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      out.set(ValueLayout.JAVA_DOUBLE, at, Math.tanh(in.get(ValueLayout.JAVA_DOUBLE, at)));
    }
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

  private static void math(Fn fn, Buffers b) {
    switch (fn) {
      case SINH -> mathSinh(b.in(), b.math());
      case COSH -> mathCosh(b.in(), b.math());
      case TANH -> mathTanh(b.in(), b.math());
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
    return SPECIES.length();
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
   * Runs the four arms once over {@code inputs}, fails on any row whose bits differ inside a
   * group (the {@code Math} loop with the per-lane call kernel; {@code StrictMath}, vfdlibm and
   * the port kernel), and returns the rows on which the two groups differ.
   */
  private static int checkBits(Fn fn, Buffers b, KernelDrive call, KernelDrive port,
      Inputs inputs) {
    b.fill(inputs.xs());
    b.call().fill((byte) 0x5A);
    b.port().fill((byte) 0x5A);
    b.callValidity().fill((byte) 0);
    b.portValidity().fill((byte) 0);
    math(fn, b);
    strict(fn, b);
    library(fn, b);
    call.driveChecked();
    port.driveChecked();
    String name = fn.name().toLowerCase(Locale.ROOT);
    int groupsDiffer = 0;
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      long math = b.math().get(ValueLayout.JAVA_LONG, at);
      long perLane = b.call().get(ValueLayout.JAVA_LONG, at);
      long strict = b.strict().get(ValueLayout.JAVA_LONG, at);
      long lib = b.library().get(ValueLayout.JAVA_LONG, at);
      long ported = b.port().get(ValueLayout.JAVA_LONG, at);
      if (perLane != math || !call.valid(i) || lib != strict || ported != strict
          || !port.valid(i)) {
        throw requirementFailed(String.format(Locale.ROOT,
            "%s, %s, row %d: %s(%s) is 0x%016x by Math and 0x%016x (valid %b) by the per-lane "
                + "call kernel; 0x%016x by StrictMath, 0x%016x by vfdlibm and 0x%016x (valid %b) "
                + "by the port kernel", name, inputs.label(), i, name, inputs.xs()[i], math,
            perLane, call.valid(i), strict, lib, ported, port.valid(i)));
      }
      groupsDiffer += math != strict ? 1 : 0;
    }
    return groupsDiffer;
  }

  /** The note on how many rows {@code Math} and {@code StrictMath} differ on. */
  private static String groupsNote(Fn fn, Inputs in, int differ) {
    return "Math." + fn.name().toLowerCase(Locale.ROOT) + " and StrictMath differ on " + differ
        + " of " + BUFFER_ROWS + " rows, " + in.label() + (fn == Fn.TANH
            ? " (0 is the reading on JDK 25 on aarch64; on x86 Math.tanh is Intel's stub, and "
                + "a nonzero count is)"
            : " (0 is the reading on JDK 25)");
  }

  /**
   * The bytes each arm allocates in a pass over {@code in}, the least of
   * {@link #ALLOCATION_PASSES}, as a line for the results file.
   */
  private static String allocation(Fn fn, Buffers b, KernelDrive call, KernelDrive port,
      Inputs in) {
    b.fill(in.xs());
    return "allocated in one pass, " + fn.name().toLowerCase(Locale.ROOT) + ", " + in.label()
        + ": Math " + allocated(() -> math(fn, b)) + " B, vfdlibm "
        + allocated(() -> library(fn, b)) + " B, per-lane call kernel "
        + allocated(call::driveChecked) + " B, port kernel " + allocated(port::driveChecked)
        + " B";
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
      // The witness records from before any kernel runs, so it sees every compile of each.
      var witness = VarkaTierWitness.get();
      for (Kernel[] pair : pairs) {
        for (Kernel k : pair) {
          witness.watch(k.kernel().getClass().getName());
        }
      }
      List<Inputs> classes = inputs();
      Buffers b = Buffers.of(arena);
      if (dryRun()) {
        for (Kernel[] pair : pairs) {
          var call = new KernelDrive(pair[0], b);
          var port = new KernelDrive(pair[1], b);
          for (Inputs in : classes) {
            int differ = checkBits(pair[0].fn(), b, call, port, in);
            System.out.println("dry run, " + title(pair[0].fn()) + ", " + in.label() + ": "
                + BUFFER_ROWS + " rows give the same bits inside each group; "
                + groupsNote(pair[0].fn(), in, differ));
          }
        }
        System.out.println("dry run, " + lanes + " lanes, " + jar);
        for (Kernel[] pair : pairs) {
          for (Kernel k : pair) {
            String tier = settle(new KernelDrive(k, b), numRows / BUFFER_ROWS);
            System.out.println("dry run, tier of the " + k.fn().name().toLowerCase(Locale.ROOT)
                + " kernel, " + k.form() + ": " + tier);
          }
        }
        return;
      }
      // Every per-row and library loop sees every class before any is timed, so a table does
      // not depend on the order the classes run in: a loop compiled on the ordinary class alone
      // would carry the rare lanes' paths as traps, and the first special lane would deoptimize
      // it. The kernels have no such path; the port blends every branch, the call has no branch.
      for (Kernel[] pair : pairs) {
        for (int round = 0; round < WARM_ROUNDS; round++) {
          for (Inputs in : classes) {
            b.fill(in.xs());
            math(pair[0].fn(), b);
            strict(pair[0].fn(), b);
            library(pair[0].fn(), b);
          }
        }
      }
      for (Kernel[] pair : pairs) {
        section(title(pair[0].fn()), () -> {
          note(lanes + " doubles a vector (" + lanes * 64 + "-bit) for the Varka kernels and "
              + "vfdlibm alike; vfdlibm from " + jar + ", its bodies inlined by " + INLINE_FLAG);
          for (Inputs in : classes) {
            runClass(pair, b, in);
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
    return name + "(x): Math per row, vfdlibm " + VFDLIBM_VERSION + ", and Varka's call and port";
  }

  /** One class of one function: the bit check, the four arms timed, and the notes. */
  private void runClass(Kernel[] pair, Buffers b, Inputs in) {
    Fn fn = pair[0].fn();
    String name = fn.name().toLowerCase(Locale.ROOT);
    var call = new KernelDrive(pair[0], b);
    var port = new KernelDrive(pair[1], b);
    int differ = checkBits(fn, b, call, port, in);
    String[] tiers = {"not run", "not run"};
    boolean[] settled = {false, false};
    int passes = numRows / BUFFER_ROWS;
    var benchmark = benchmark(name + ", " + in.label() + ", " + passes + " passes over "
        + BUFFER_ROWS + " rows", (long) passes * BUFFER_ROWS).timed().build();
    benchmark.addCase("Math." + name + ", one call per row", iteration -> {
      for (int p = 0; p < passes; p++) {
        math(fn, b);
      }
    });
    benchmark.addCase("vfdlibm " + VFDLIBM_VERSION + " VFdlibm." + name + ", one call per vector",
        iteration -> {
          for (int p = 0; p < passes; p++) {
            library(fn, b);
          }
        });
    KernelDrive[] drives = {call, port};
    for (int k = 0; k < 2; k++) {
      int which = k;
      benchmark.addTimerCase("Varka kernel, " + pair[k].form(), timer -> {
        if (!settled[which]) {
          settled[which] = true;
          tiers[which] = settle(drives[which], passes);
          // The bits are checked again on the settled code: the first check ran before C2 had it.
          checkBits(fn, b, call, port, in);
        }
        timer.startTiming();
        for (int p = 0; p < passes; p++) {
          drives[which].drive();
        }
        timer.stopTiming();
      });
    }
    runCases(benchmark);
    note(groupsNote(fn, in, differ));
    note(allocation(fn, b, call, port, in));
    note("tier of the " + name + " kernels, " + in.label() + ": per-lane call " + tiers[0]
        + "; port " + tiers[1]);
  }

  /** Drives the kernel until the tier witness reads every dense loop as C2 code. */
  private static String settle(KernelDrive drive, int passes) {
    Class<?> kernelClass = drive.kernel.getClass();
    var s = new Settle(kernelClass, VarkaEmitterTestSupport.loopLevels(kernelClass).keySet(),
        Map.of(), () -> {
          for (int p = 0; p < passes; p++) {
            drive.driveChecked();
          }
        },
        new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS), true);
    TierState t = Settle.drive(s);
    return (t.settled() ? "settled" : "not settled" + t.why()) + " after " + t.drives()
        + " drives, loops C2 " + t.loopsC2() + ", kernel code " + t.kernelLevels();
  }
}
