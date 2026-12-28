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
import java.util.OptionalLong;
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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSameAnswer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * What Varka's fdlibm port of {@code pow} is worth in speed against the per-lane call Spark's
 * code makes (row 358 of {@code sql/varka/plans/m8/PLAN.md}): four ways over the same inputs,
 * all four bit-identical, so the tables compare speed only.
 *
 * <ul>
 *   <li>{@code StrictMath.pow, one call per row}: {@code StrictMath.pow} in a plain loop, the
 *       call Spark's row path makes for each row. It is the first case of every table, so the
 *       {@code Relative} column reads against it.</li>
 *   <li>{@code vfdlibm 0.3.1 VFdlibm.pow, one call per vector}: the library's public entry,
 *       {@code VFdlibm.pow}, called directly over the same two buffers. It computes the common
 *       lanes in vector form and finishes the rare ones with one {@code StrictMath.pow} call
 *       each, so a vector holding a rare pair costs more.</li>
 *   <li>{@code Varka kernel, the per-lane call}: {@link MathBinary}'s {@code POW}, emitted as a
 *       kernel; every lane is a {@code StrictMath.pow} call, Spark's own bits.</li>
 *   <li>{@code Varka kernel, the port inline}: {@link VarkaMathPort#pow}'s expansion emitted as
 *       a kernel: e_pow.c's common path in the vector and every lane the guard rejects finished
 *       per lane by {@code StrictMath.pow}.</li>
 * </ul>
 *
 * <p><b>The kernels</b> are built as {@code VarkaPowPortSuite} builds them, without the SQL
 * layer: the root over two {@code DOUBLE} columns, its constants in a
 * {@link VarkaMathPort.Table}, emitted once by {@link VarkaLoopEmitter} under
 * {@link VarkaEmitOptions#DEFAULTS}, the options a query gets. A timed case calls only the
 * kernel's {@code run}, over the buffers in chunks of {@link #CHUNK} rows, Spark's batch size;
 * the two scalar arms are one loop over the whole buffer.
 *
 * <p><b>Equal widths.</b> The kernels are emitted with no lane override, so they run on the long
 * lane's preferred species, and the library is called on
 * {@code DoubleVector.SPECIES_PREFERRED}; setup reads every species constant in each kernel's
 * bytecode and fails unless each is as wide in bits as the library's, so the 64-bit lanes match
 * in count, and that count divides the chunk. On the runners that is four doubles at 256 bits
 * and two under {@code -XX:MaxVectorSize=16}. Each section notes the lane count, and the labels
 * carry no width, so the 256-bit and 128-bit files diff by label.
 *
 * <p><b>The inputs</b>, four classes over {@link #BUFFER_ROWS} rows, 256 KB in and 128 KB out,
 * inside a core's L2, re-driven {@link #numRows} rows an iteration:
 * <ul>
 *   <li>{@code ordinary}, the math baseline's {@code pow(p, y)}: {@code x} uniform in
 *       {@code [1e-6, 1e6)} and {@code y} in {@code [-10, 10)}, where no lane is guarded but a
 *       {@code y} that lands on one of the guard's special values.</li>
 *   <li>{@code one pair in 64 special}: the ordinary pairs, each replaced by a special pair with
 *       chance 1 in 64, so the special rows fall at scattered positions.</li>
 *   <li>{@code every pair special}: special pairs only, in random order.</li>
 *   <li>{@code negative x, y = 3}: {@code x} uniform in {@code [-10, 10)} beside a column of
 *       {@code 3.0}, so L19's guard finishes half the lanes, the negative {@code x}.</li>
 * </ul>
 * A special pair is one of nine kinds, equally likely: a negative {@code x} with an integer
 * {@code y}, a negative {@code x} with a non-integer one, a zero or subnormal {@code x}, an
 * infinite or NaN {@code x} (sometimes beside a NaN {@code y}), {@code x = 1}, a special
 * {@code y} (0, {@code +-1}, 2, 0.5),
 * {@code |y|} above {@code 2^31}, a pair whose {@code y*log2(x)} is past 1024 or -1075, and a
 * pair whose result is subnormal.
 *
 * <p><b>Once both kernels are settled</b>, each class runs all four arms and their raw bits are
 * compared row by row, with each kernel's validity checked all set; any difference fails the run.
 * The check waits for the settle because a port kernel has answered wrong bits while its class
 * compiled by OSR on the host row 716 names (VARKA-716). A lane of two NaNs with different bits
 * is compared by {@link VarkaSameAnswer}'s row level, since fdlibm's {@code pow} answers their
 * sum and the same method answered either payload on one JVM. Then the two scalar loops are
 * warmed over all four classes, so no table depends on the order the classes run in. After a
 * table, notes record the bytes each arm allocated in a warmed pass, the least of several passes,
 * and both kernels' tier states as {@link VarkaTierWitness} read them after the settle. A vector
 * arm that allocates is boxing its vectors, and the note is how a reader of the file sees it.
 * That is a reading, not a check that fails the run, because it can be the code's own behaviour
 * at a width rather than the harness's: at two 64-bit lanes the JVM lowers no mask
 * ({@code sql/varka/skills/the-jit.md}), and both forms are made of masks. The file names the
 * vfdlibm jar it ran against, and setup fails unless its version is {@link #VFDLIBM_VERSION}.
 *
 * <p><b>The library's body is inlined</b>, as vfdlibm's own benchmarks run it and as Varka's
 * kernel holds its port: a timed run needs {@link #INLINE_FLAG} on the JVM and fails at setup
 * without it. The library's bodies are larger than C2 inlines by default, so without the flag
 * each call is a real call that passes its vectors as heap objects, and the vfdlibm row would
 * time that boxing. The flag names only vfdlibm's classes, so it changes no other arm.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) emits both kernels, runs the bit check over
 * every class, settles the port kernel once, and times nothing; it needs no flag.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaPowPortBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
 *   gh workflow run benchmark.yml -R vecbricks/varka -f pr=&lt;n&gt; -f jdk=25 \
 *     -f class=VarkaPowPortBenchmark -f expected-cpu="AMD EPYC 7763" \
 *     -f extra-java-options="-XX:MaxVectorSize=16 \
 *     -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
 * </pre>
 * and on the laptop:
 * <pre>
 *   build/sbt "project catalyst" \
 *     'set Test/javaOptions += "-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"' \
 *     "Test/runMain org.apache.spark.sql.VarkaPowPortBenchmark"
 * </pre>
 */
public class VarkaPowPortBenchmark extends VarkaBenchmarkBase {

  /** The vfdlibm release the labels name; setup checks the jar on the classpath is this one. */
  static final String VFDLIBM_VERSION = VarkaMathPortBenchmark.VFDLIBM_VERSION;

  /** The JVM flag that inlines vfdlibm's bodies into the library arm's loop. */
  static final String INLINE_FLAG = "-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*";

  /**
   * Spark's {@code COLUMN_BATCH_SIZE}: the chunk the kernels are driven in. Package-visible, like
   * {@link #BUFFER_ROWS}, {@link PairInputs} and {@link #inputs()}, so that part 715c's stack
   * sweep drives this probe's own four classes ({@code VARKA-715.md} 8.3).
   */
  static final int CHUNK = 4096;

  /** The buffer every arm re-drives: four chunks, 128 KB a column, inside a core's L2. */
  static final int BUFFER_ROWS = 4 * CHUNK;

  /**
   * The rows of a timed iteration: 256 passes over the buffer, so the fastest arm's iteration is
   * several milliseconds and the results file's whole-millisecond Best Time column still has
   * digits to compare. Read at run time, never folded into a timed loop.
   */
  private static int numRows = 1 << 22;

  /** On average one pair in this many is special in the sparse class. */
  private static final int SPARSE = 64;

  private static final VectorSpecies<Double> SPECIES = DoubleVector.SPECIES_PREFERRED;

  private static final ByteOrder ORDER = ByteOrder.nativeOrder();

  private static final int MIN_WARM_DRIVES = 8;
  private static final double STEADY_FRACTION = 0.3;
  private static final long WARM_WAIT_MILLIS = 30_000;

  /** Passes of each scalar loop over each class before any table is timed. */
  private static final int WARM_ROUNDS = 200;

  /** The passes an allocation reading takes the least of. */
  private static final int ALLOCATION_PASSES = 8;

  /** The two columns, in Spark's order: {@code pow(x, y)}. */
  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);
  private static final ColumnRef Y = new ColumnRef(1, LaneType.DOUBLE);

  /** The call's node: the row {@link VarkaSameAnswer}'s two-NaN rule reads. */
  private static final VarkaVectorIR CALL = new MathBinary(MathFn.POW, X, Y);

  /** A class of input pairs: its label, as a table's title holds it, and its two columns. */
  record PairInputs(String label, double[] xs, double[] ys) {}

  /** A kernel, its label, its long literals and its class bytes. */
  private record Port(String label, VarkaFusedKernel kernel, long[] lits, byte[] bytes) {}

  private int nextId = 0;

  // ---------------------------------------------------------------------------------------
  // The inputs
  // ---------------------------------------------------------------------------------------

  /** A quiet NaN of the given sign and a random payload. */
  private static double nan(SplittableRandom rnd, double sign) {
    return Double.longBitsToDouble(0x7ff8000000000000L | rnd.nextLong(1L << 51)
        | (sign < 0 ? Long.MIN_VALUE : 0L));
  }

  /** One special pair: a kind drawn evenly from the nine the class Javadoc lists. */
  private static double[] special(SplittableRandom rnd) {
    double sign = rnd.nextBoolean() ? 1.0 : -1.0;
    return switch (rnd.nextInt(9)) {
      // A negative x with an integer y.
      case 0 -> new double[] {-rnd.nextDouble(1e-6, 1e6), rnd.nextInt(-100, 101)};
      // A negative x with a non-integer y.
      case 1 -> new double[] {-rnd.nextDouble(1e-6, 1e6), rnd.nextInt(-64, 64) + 0.5};
      // A zero or subnormal x: exponent bits zero, so zero or subnormal, either sign.
      case 2 -> new double[] {
          sign * Double.longBitsToDouble(rnd.nextLong(1L << 52)),
          rnd.nextDouble(-10.0, 10.0)};
      // An infinite or NaN x, sometimes beside a NaN y of the other sign: the only pairs whose
      // answer the two-NaN rule opens, since fdlibm's pow answers their sum.
      case 3 -> {
        boolean nanX = rnd.nextBoolean();
        double x = nanX ? nan(rnd, sign) : sign * Double.POSITIVE_INFINITY;
        double y = nanX && rnd.nextBoolean() ? nan(rnd, -sign) : rnd.nextDouble(-10.0, 10.0);
        yield new double[] {x, y};
      }
      // x = 1.
      case 4 -> new double[] {1.0, rnd.nextDouble(-10.0, 10.0)};
      // A special y: 0, -0, 1, -1, 2, 0.5.
      case 5 -> new double[] {
          rnd.nextDouble(1e-6, 1e6),
          new double[] {0.0, -0.0, 1.0, -1.0, 2.0, 0.5}[rnd.nextInt(6)]};
      // |y| above 2^31.
      case 6 -> new double[] {
          rnd.nextDouble(1e-6, 1e6),
          sign * Math.scalb(1.0 + rnd.nextDouble(), 31 + rnd.nextInt(30))};
      // y*log2(x) past 1024 (overflow) or -1075 (underflow to zero).
      case 7 -> {
        boolean over = rnd.nextBoolean();
        yield new double[] {over ? 2.0 : 0.5,
            over ? rnd.nextDouble(1024.0, 1100.0) : rnd.nextDouble(1075.0, 1200.0)};
      }
      // A subnormal result: 2^y with y in (-1074, -1022).
      default -> new double[] {2.0, rnd.nextDouble(-1074.0, -1022.0)};
    };
  }

  /** The four classes, the same for both kernels. */
  static List<PairInputs> inputs() {
    var rnd = new SplittableRandom(0x635L);
    double[] ordinaryX = new double[BUFFER_ROWS];
    double[] ordinaryY = new double[BUFFER_ROWS];
    double[] sparseX = new double[BUFFER_ROWS];
    double[] sparseY = new double[BUFFER_ROWS];
    double[] denseX = new double[BUFFER_ROWS];
    double[] denseY = new double[BUFFER_ROWS];
    double[] negativeX = new double[BUFFER_ROWS];
    double[] three = new double[BUFFER_ROWS];
    int specials = 0;
    for (int i = 0; i < BUFFER_ROWS; i++) {
      // The math baseline's draw: 10^u with u uniform in [-6, 6), the same even spread over
      // twelve decades the baseline has, where a linear draw thins the low ones out.
      ordinaryX[i] = Math.pow(10.0, rnd.nextDouble(-6.0, 6.0));
      ordinaryY[i] = rnd.nextDouble(-10.0, 10.0);
      boolean pick = rnd.nextInt(SPARSE) == 0;
      if (pick) {
        double[] pair = special(rnd);
        sparseX[i] = pair[0];
        sparseY[i] = pair[1];
        specials++;
      } else {
        sparseX[i] = ordinaryX[i];
        sparseY[i] = ordinaryY[i];
      }
      double[] dense = special(rnd);
      denseX[i] = dense[0];
      denseY[i] = dense[1];
      negativeX[i] = rnd.nextDouble(-10.0, 10.0);
      three[i] = 3.0;
    }
    require(specials > BUFFER_ROWS / SPARSE / 2,
        "the sparse class drew only " + specials + " special rows");
    return List.of(
        new PairInputs("ordinary, x = 10^u, u in [-6, 6), y in [-10, 10)", ordinaryX, ordinaryY),
        new PairInputs("one pair in " + SPARSE + " special", sparseX, sparseY),
        new PairInputs("every pair special", denseX, denseY),
        new PairInputs("negative x, y = 3", negativeX, three));
  }

  // ---------------------------------------------------------------------------------------
  // The four arms
  // ---------------------------------------------------------------------------------------

  /** The buffers of one class: the two inputs and every arm's output, all off the heap. */
  private record Buffers(MemorySegment inX, MemorySegment inY, MemorySegment strict,
      MemorySegment library, MemorySegment call, MemorySegment callValidity,
      MemorySegment port, MemorySegment portValidity) {

    static Buffers of(Arena arena) {
      long bytes = BUFFER_ROWS * 8L;
      // A word-writing kernel owns the whole last word of its validity.
      return new Buffers(arena.allocate(bytes, 64), arena.allocate(bytes, 64),
          arena.allocate(bytes, 64), arena.allocate(bytes, 64), arena.allocate(bytes, 64),
          arena.allocate(BUFFER_ROWS / 8 + 8, 64), arena.allocate(bytes, 64),
          arena.allocate(BUFFER_ROWS / 8 + 8, 64));
    }

    void fill(PairInputs in) {
      for (int i = 0; i < BUFFER_ROWS; i++) {
        long at = i * 8L;
        inX.set(ValueLayout.JAVA_DOUBLE, at, in.xs()[i]);
        inY.set(ValueLayout.JAVA_DOUBLE, at, in.ys()[i]);
      }
    }
  }

  /** {@code StrictMath.pow} over both columns, the call Spark's row path makes. */
  private static void strict(Buffers b) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      double x = b.inX().get(ValueLayout.JAVA_DOUBLE, at);
      double y = b.inY().get(ValueLayout.JAVA_DOUBLE, at);
      b.strict().set(ValueLayout.JAVA_DOUBLE, at, StrictMath.pow(x, y));
    }
  }

  /** {@code VFdlibm.pow} over both columns, one call per vector. */
  private static void library(Buffers b) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.pow(DoubleVector.fromMemorySegment(SPECIES, b.inX(), at, ORDER),
          DoubleVector.fromMemorySegment(SPECIES, b.inY(), at, ORDER))
          .intoMemorySegment(b.library(), at, ORDER);
    }
  }

  /** A kernel over the two columns, driven in chunks of {@link #CHUNK}; every status ORed. */
  private static final class KernelDrive {
    private final Port port;
    private final Buffers b;
    private final MemorySegment out;
    private final MemorySegment validity;
    private final long[] src = new long[2];
    private final long[] srcValidity = new long[2];
    private final int[] nulls = new int[2];
    private final long[] dst = new long[1];
    private final long[] dstValidity = new long[1];
    private final int[] intLits = new int[0];
    private final long scratch;

    KernelDrive(Port port, Buffers b, MemorySegment out, MemorySegment validity) {
      this.port = port;
      this.b = b;
      this.out = out;
      this.validity = validity;
      this.scratch = VarkaEmitterTestSupport.scratch(port.kernel(), CHUNK);
    }

    int drive() {
      int status = 0;
      for (int off = 0; off < BUFFER_ROWS; off += CHUNK) {
        src[0] = b.inX().address() + off * 8L;
        src[1] = b.inY().address() + off * 8L;
        dst[0] = out.address() + off * 8L;
        dstValidity[0] = validity.address() + off / 8;
        status |= port.kernel().run(src, srcValidity, nulls, dst, dstValidity, intLits,
            port.lits(), CHUNK, scratch);
      }
      return status;
    }

    void driveChecked() {
      int status = drive();
      if (status != 0) {
        throw requirementFailed("the kernel declined a batch: status " + status);
      }
    }
  }

  // ---------------------------------------------------------------------------------------
  // Setup and the checks
  // ---------------------------------------------------------------------------------------

  /** Emits and loads the per-lane call's kernel, {@code MathBinary} over the two columns. */
  private Port callKernel(VarkaGeneratedClassLoader loader) {
    return emit("the per-lane call kernel", new MathBinary(MathFn.POW, X, Y), new long[0], loader);
  }

  /** Emits and loads the port's kernel, {@code VarkaMathPort.pow} over the two columns. */
  private Port portKernel(VarkaGeneratedClassLoader loader) {
    var table = new VarkaMathPort.Table();
    return emit("the port kernel", new VarkaMathPort(table).pow(X, Y), table.values(), loader);
  }

  private Port emit(String label, VarkaVectorIR root, long[] lits,
      VarkaGeneratedClassLoader loader) {
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaPowPortBench" + id;
    byte[] bytes = VarkaLoopEmitter.emit(name, List.of(root), 2, lits.length, null, null,
        VarkaEmitOptions.DEFAULTS.withStripCalls(false));
    return new Port(label, defineKernel(loader, name, bytes), lits, bytes);
  }

  /**
   * The lane count both vector arms run at, or a failure when they would differ: every species
   * constant the kernel's bytecode reads ({@code LongVector.SPECIES_256} and
   * {@code DoubleVector.SPECIES_256}, or {@code SPECIES_PREFERRED} when no width is baked) must
   * be as wide in bits as the library's species.
   */
  private static int lanes(Port port) {
    var read = new TreeMap<String, Integer>();
    for (MethodModel m : ClassFile.of().parse(port.bytes()).methods()) {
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
    require(!read.isEmpty(), port.label() + " reads no species constant");
    require(read.values().stream().allMatch(n -> n == SPECIES.vectorBitSize()), port.label()
        + "'s species, by bits, " + read + " and the library's " + SPECIES.vectorBitSize()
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

  /** Runs all four arms once over {@code in} and fails on any row one kernel got differently. */
  private static void checkBits(KernelDrive call, KernelDrive port, Buffers b, PairInputs in) {
    b.fill(in);
    b.call().fill((byte) 0x5A);
    b.callValidity().fill((byte) 0);
    b.port().fill((byte) 0x5A);
    b.portValidity().fill((byte) 0);
    strict(b);
    library(b);
    call.driveChecked();
    port.driveChecked();
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      long want = b.strict().get(ValueLayout.JAVA_LONG, at);
      long x = Double.doubleToRawLongBits(in.xs()[i]);
      long y = Double.doubleToRawLongBits(in.ys()[i]);
      long lib = b.library().get(ValueLayout.JAVA_LONG, at);
      long callGot = b.call().get(ValueLayout.JAVA_LONG, at);
      long portGot = b.port().get(ValueLayout.JAVA_LONG, at);
      boolean callValid =
          (b.callValidity().get(ValueLayout.JAVA_BYTE, i / 8) & (1 << (i % 8))) != 0;
      boolean portValid =
          (b.portValidity().get(ValueLayout.JAVA_BYTE, i / 8) & (1 << (i % 8))) != 0;
      if (!same(x, y, want, lib) || !same(x, y, want, callGot)
          || !same(x, y, want, portGot) || !callValid || !portValid) {
        throw requirementFailed(String.format(Locale.ROOT,
            "pow, %s, row %d: pow(%s, %s) is %s by StrictMath, %s by vfdlibm, %s (valid %b) by "
                + "the call kernel and %s (valid %b) by the port kernel", in.label(), i,
            hex(x), hex(y), hex(want), hex(lib), hex(callGot), callValid, hex(portGot),
            portValid));
      }
    }
  }

  private static String hex(long bits) {
    return String.format(Locale.ROOT, "0x%016x", bits);
  }

  /**
   * The bytes each arm allocates in a pass over {@code in}, the least of
   * {@link #ALLOCATION_PASSES}, as a line for the results file.
   */
  private static String allocation(Buffers b, KernelDrive call, KernelDrive port, PairInputs in) {
    b.fill(in);
    return "allocated in one pass, pow, " + in.label() + ": StrictMath "
        + allocated(() -> strict(b)) + " B, vfdlibm " + allocated(() -> library(b)) + " B, "
        + "Varka call "
        + allocated(call::driveChecked) + " B, Varka port " + allocated(port::driveChecked) + " B";
  }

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
      Port call = callKernel(loader);
      Port port = portKernel(loader);
      int lanes = lanes(call);
      require(lanes(port) == lanes, "the two kernels run at different lane counts");
      reportCaseIds();
      // The witness records from before any kernel runs, so it sees every compile of each.
      var witness = VarkaTierWitness.get();
      witness.watch(call.kernel().getClass().getName());
      witness.watch(port.kernel().getClass().getName());
      List<PairInputs> classes = inputs();
      Buffers b = Buffers.of(arena);
      var callDrive = new KernelDrive(call, b, b.call(), b.callValidity());
      var portDrive = new KernelDrive(port, b, b.port(), b.portValidity());
      if (dryRun()) {
        // The port is settled before its bits are checked: at eight lanes on the host row 716
        // names, a port's kernel has answered wrong bits while its class compiled by OSR
        // (VARKA-716), and only settled code is the probe's to hold to StrictMath.
        b.fill(classes.get(0));
        // Both kernels, not only the port: the note says the check holds settled code to
        // StrictMath, and the call kernel's own case is what settles it in a timed run.
        String tier = settle(portDrive, numRows / BUFFER_ROWS);
        String callTier = settle(callDrive, numRows / BUFFER_ROWS);
        for (PairInputs in : classes) {
          checkBits(callDrive, portDrive, b, in);
          System.out.println("dry run, pow, " + in.label() + ": " + BUFFER_ROWS
              + " rows give the same bits by all four arms");
        }
        System.out.println("dry run, " + lanes + " lanes, " + jar
            + "; tier of the pow port kernel: " + tier
            + ", of the call kernel: " + callTier);
        return;
      }
      // Both scalar loops see every class before any is timed, so a table does not depend on the
      // order the classes run in: a loop compiled on the ordinary class alone would carry the
      // special lanes' paths as traps, and the first special lane would deoptimize it. The
      // kernels have no such path on the ordinary class; their port blends every branch.
      for (int round = 0; round < WARM_ROUNDS; round++) {
        for (PairInputs in : classes) {
          b.fill(in);
          strict(b);
          library(b);
        }
      }
      section("pow(x, y): StrictMath per row, vfdlibm " + VFDLIBM_VERSION
          + ", Varka's per-lane call and its port", () -> {
            note(lanes + " doubles a vector (" + lanes * 64 + "-bit) for both Varka kernels and "
                + "vfdlibm alike; vfdlibm from " + jar + ", its bodies inlined by " + INLINE_FLAG);
            for (PairInputs in : classes) {
              runClass(b, callDrive, portDrive, in);
            }
          });
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  /** One class: the four arms timed, the bit check on the settled kernels, and the notes. */
  private void runClass(Buffers b, KernelDrive call, KernelDrive port, PairInputs in) {
    String[] callTier = {"not run"};
    String[] portTier = {"not run"};
    boolean[] callSettled = {false};
    boolean[] portSettled = {false};
    int passes = numRows / BUFFER_ROWS;
    // Each arm must time this class, not the one before it: Benchmark runs the cases in the
    // order they are added, and the other fill is inside checkBits, the last case (VARKA-358).
    b.fill(in);
    var benchmark = benchmark("pow, " + in.label() + ", " + passes + " passes over "
        + BUFFER_ROWS + " rows", (long) passes * BUFFER_ROWS).timed().build();
    benchmark.addCase("StrictMath.pow, one call per row", iteration -> {
      for (int p = 0; p < passes; p++) {
        strict(b);
      }
    });
    benchmark.addCase("vfdlibm " + VFDLIBM_VERSION + " VFdlibm.pow, one call per vector",
        iteration -> {
          for (int p = 0; p < passes; p++) {
            library(b);
          }
        });
    benchmark.addTimerCase("Varka kernel, the per-lane call", timer -> {
      if (!callSettled[0]) {
        callSettled[0] = true;
        callTier[0] = settle(call, passes);
      }
      timer.startTiming();
      for (int p = 0; p < passes; p++) {
        call.drive();
      }
      timer.stopTiming();
    });
    benchmark.addTimerCase("Varka kernel, the port inline", timer -> {
      if (!portSettled[0]) {
        portSettled[0] = true;
        portTier[0] = settle(port, passes);
        // Both kernels are settled now, the call by its own case: the check holds settled code
        // to StrictMath, not a class still compiling by OSR (VARKA-716).
        checkBits(call, port, b, in);
      }
      timer.startTiming();
      for (int p = 0; p < passes; p++) {
        port.drive();
      }
      timer.stopTiming();
    });
    runCases(benchmark);
    note(allocation(b, call, port, in));
    note("tier of the call kernel, " + in.label() + ": " + callTier[0]);
    note("tier of the port kernel, " + in.label() + ": " + portTier[0]);
  }

  /** Drives a kernel until the tier witness reads every dense loop as C2 code. */
  private static String settle(KernelDrive drive, int passes) {
    Class<?> kernelClass = drive.port.kernel().getClass();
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
