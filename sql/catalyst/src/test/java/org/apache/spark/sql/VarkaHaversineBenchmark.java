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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;
import java.util.stream.Collectors;

import scala.collection.immutable.Seq;

import com.sun.management.HotSpotDiagnosticMXBean;
import io.github.vecbricks.vfdlibm.VFdlibm;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.catalyst.expressions.Add;
import org.apache.spark.sql.catalyst.expressions.Atan2;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cos;
import org.apache.spark.sql.catalyst.expressions.Divide;
import org.apache.spark.sql.catalyst.expressions.EvalMode$;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.Multiply;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext;
import org.apache.spark.sql.catalyst.expressions.NumericEvalContext$;
import org.apache.spark.sql.catalyst.expressions.Sin;
import org.apache.spark.sql.catalyst.expressions.Sqrt;
import org.apache.spark.sql.catalyst.expressions.Subtract;
import org.apache.spark.sql.catalyst.expressions.UnsafeProjection;
import org.apache.spark.sql.catalyst.expressions.UnsafeRow;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaGeneratedClassLoader;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.Settle;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterTestSupport.TierState;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaFusedKernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaHostIsa;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathUnary;
import org.apache.spark.sql.types.DataTypes;

/**
 * A real query, not a function: the haversine great-circle distance between two points, in
 * kilometres (row 770 of {@code sql/varka/plans/m8/PLAN.md}, part 770b):
 *
 * <pre>
 *   2 * R * atan2(sqrt(a), sqrt(1 - a)),  R = 6371.0
 *   a = s1 * s1 + cos(lat1) * cos(lat2) * s2 * s2
 *   s1 = sin((lat2 - lat1) / 2),  s2 = sin((lon2 - lon1) / 2)
 * </pre>
 *
 * over four {@code DOUBLE} columns in radians. The squares are written as products, so that
 * {@code pow} and its port do not enter the measure. {@code 2 * R} is the literal 12742.0, what
 * Spark's constant folding makes of {@code 2 * 6371.0}. The query holds four {@code sin} and
 * {@code cos} calls that Varka keeps as per-lane {@code Math} calls on x86 (row 774 will port
 * them), one {@code atan2}, two {@code sqrt}s and the arithmetic, so the table says what share
 * of a real query the per-lane trigonometry holds (row 771's question).
 *
 * <ul>
 *   <li>{@code vanilla Spark, stock codegen}: Spark's own {@link UnsafeProjection} of the
 *       Catalyst tree, one row at a time.</li>
 *   <li>{@code Varka kernel, atan2 the per-lane call}: the tree compiled by
 *       {@link VarkaExpressionCompiler} under
 *       {@code DEFAULTS.withStripCalls(false).withMathPortAtan2(false)}, so {@code atan2} is a
 *       {@code Math.atan2} call a lane (the port flag and the strip are on at the
 *       defaults); the control arms also set {@code withMathPortSin(false)} and
 *       {@code withMathPortCos(false)}, so their {@code sin} and {@code cos} stay calls.</li>
 *   <li>{@code Varka kernel, atan2 the fdlibm port}: the same tree under
 *       {@code DEFAULTS.withStripCalls(false).withMathPortAtan2(true)}: {@code atan2} is vector
 *       work inline in the
 *       kernel. Where the compile keeps the call (a JDK other than 25), the arm is left out
 *       with a note. At two lanes on x86 (as under {@code -XX:MaxVectorSize=16}) a session
 *       would keep the call, but the options do not say so, so the arm is built and timed, and
 *       a note says its row measures the port's own cost.</li>
 *   <li>{@code Varka kernel, stripCalls} (VARKA-784), each of the two kernels above again with
 *       {@code withStripCalls(true)}: the per-lane {@code sin}, {@code cos} and {@code atan2}
 *       calls run as scalar loops over a chunk, away from the vector loop (the form the
 *       {@code scalar strip prototype} below bounds). A kernel whose scratch holds no strip
 *       planes did not take the form, and its arm is left out with a note.</li>
 *   <li>{@code the Intel sin and cos ports} (VARKA-774c), the tree compiled with
 *       {@code withMathPortSin(true)} and {@code withMathPortCos(true)} (row 774d sets their
 *       defaults): with the per-lane {@code atan2} call, with the {@code atan2} port, with the call
 *       under {@code stripCalls}, and, on a host wider than 256 bits, the all-port kernel at a
 *       256-bit species. On a host where the compile keeps the {@code sin} and {@code cos} calls
 *       (not an x86 JDK 25, or a probe that found a difference from {@code Math}) the arms are
 *       left out with a note. Each taken arm is held to vanilla Spark's raw bits like the
 *       others.</li>
 *   <li>{@code the budget-lifted all-port kernel} (a diagnostic, VARKA-774): the kernel with
 *       the sin, cos and atan2 ports all on, built with {@code withMethodByteBudget(1 << 20)}
 *       and {@code withMaxChainDepth(256)}, so that neither the emitter's 8,000-byte method
 *       check nor the ports' chain-depth cap of 64 ({@code VarkaEmitBudget}) declines it, and
 *       again at a 256-bit species on a host wider than 256 bits. At the defaults the depth cap
 *       keeps the {@code atan2} call;
 *       this arm shows what the kernel would cost with every function vectorized. It is a
 *       ceiling, never a shipped setting: HotSpot compiles a method over 8,000 bytes only with
 *       {@code -XX:-DontCompileHugeMethods}, so the arm is built and timed only when the JVM
 *       runs with that flag (add it to the workflow's {@code extra-java-options}); otherwise it
 *       is left out with a printed note, so that a normal run never times an interpreted
 *       method. It is held to vanilla Spark's raw bits like the others.</li>
 *   <li>{@code the ceiling arms} (VARKA-785), each bounding a fix before it is built: the two
 *       Varka kernels again at a 256-bit species ({@code lanesOverride} 4, where the host's own
 *       is wider); {@code scalar strip prototype}, per strip of 512 rows the vector parts write
 *       the arguments of {@code sin}, {@code cos} and {@code atan2} to scratch and tight
 *       scalar {@code Math} loops run over them; {@code vfdlibm atan2 vector} in place of the
 *       per-lane {@code atan2}; {@code scalar loop, StrictMath} (stock Spark's form on the
 *       other class); {@code scalar loop, Math} (the same loop on stock's own functions, with
 *       no row, to separate the loop from the projection's row writes); and {@code Vector API
 *       lanewise}, {@code SIN}, {@code COS} and {@code ATAN2} throughout. The last five are
 *       written in this class, not by the emitter, over the preferred species.</li>
 * </ul>
 *
 * <p><b>The inputs</b>, two classes over {@link #BUFFER_ROWS} rows, seeded: {@code world}, a
 * latitude in [-90, 90) and a longitude in [-180, 180) degrees for each point, converted to
 * radians; and {@code nearby}, the common real case, a point with a latitude in [-80, 80) and a
 * second point at a random bearing and a distance in [0, 1) km from it, where {@code a} is
 * about 1e-8 or less.
 *
 * <p><b>Before timing</b>, each class is run through all arms and every row's raw bits must be
 * those of vanilla Spark, with the kernel's validity all set; any difference fails the run, for
 * the kernels and the scalar strip and {@code Math} loop (the others print their count of
 * differing rows and the largest distance in ulps, and are labelled where they differ). A
 * kernel is checked only once it has settled, as {@code VarkaHyperbolicPortBenchmark} does, since
 * a port has answered wrong bits while its class compiled by OSR (VARKA-716). Setup also fails
 * unless the per-lane arm's kernel holds the {@code atan2} call and the port arm's does not.
 *
 * <p>A dry run ({@code -Dvarka.bench.dryRun=true}) builds every arm, settles each kernel on each
 * class, runs the bit check over both classes and times nothing.
 *
 * <p>To run this benchmark, on a GitHub runner (the results come back as an artifact):
 * <pre>
 *   gh workflow run benchmark.yml -f class=VarkaHaversineBenchmark -f jdk=25 \
 *     -f expected-cpu="AMD EPYC 7763"
 *   gh workflow run benchmark.yml -f class=VarkaHaversineBenchmark -f jdk=25 \
 *     -f expected-cpu="AMD EPYC 7763" -f extra-java-options="-XX:MaxVectorSize=16"
 * </pre>
 * and, for VARKA-785's arms, add the flag that inlines vfdlibm's bodies (without it the library
 * arm's vectors are heap objects) to each, the 9V45 once with {@code -XX:MaxVectorSize=64} and
 * once with {@code =32} (the 256-bit species of a 512-bit host), and on Arm {@code -f
 * runner=ubuntu-24.04-arm}:
 * <pre>
 *   -f extra-java-options="-XX:MaxVectorSize=32 \
 *     -XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"
 * </pre>
 * and on the laptop:
 * <pre>
 *   build/sbt "project catalyst" "Test/runMain org.apache.spark.sql.VarkaHaversineBenchmark"
 * </pre>
 */
public class VarkaHaversineBenchmark extends VarkaBenchmarkBase {

  /** Spark's {@code COLUMN_BATCH_SIZE}: the chunk the kernels are driven in. */
  static final int CHUNK = 4096;

  /**
   * The buffer every arm re-drives: two chunks, 64 KB a column, so the four input columns and
   * the output are 320 KB, inside a core's L2 (512 KB on the EPYC 7763).
   */
  static final int BUFFER_ROWS = 2 * CHUNK;

  /** The rows of a timed iteration: 512 passes over the buffer. */
  private static int numRows = 1 << 22;

  private static final int MIN_WARM_DRIVES = 8;
  private static final double STEADY_FRACTION = 0.3;
  private static final long WARM_WAIT_MILLIS = 30_000;

  /** Passes of the Spark loop over each class before any table is timed. */
  private static final int WARM_ROUNDS = 100;

  /** The Earth's mean radius in kilometres, and twice it, the literal the query multiplies by. */
  private static final double RADIUS_KM = 6371.0;
  private static final double TWICE_RADIUS_KM = 2 * RADIUS_KM;

  /** Kilometres in one degree of latitude, for the nearby class. */
  private static final double KM_PER_DEGREE = Math.PI * RADIUS_KM / 180.0;

  private static final int COLUMNS = 4;

  private static final NumericEvalContext ANSI =
      NumericEvalContext$.MODULE$.apply(EvalMode$.MODULE$.ANSI(), false);

  /** A class of inputs: its label and the four columns lat1, lon1, lat2, lon2, in radians. */
  private record Inputs(String label, double[][] cols) {}

  /** One Varka arm: its label, its compiled projection and its loaded kernel. */
  private record Arm(String label, CompiledVarkaProjection fused, byte[] bytes,
      VarkaFusedKernel kernel) {}

  private int nextId = 0;

  // ---------------------------------------------------------------------------------------
  // The inputs
  // ---------------------------------------------------------------------------------------

  static List<Inputs> inputs() {
    var rnd = new SplittableRandom(0x770L);
    double[][] world = new double[COLUMNS][BUFFER_ROWS];
    double[][] nearby = new double[COLUMNS][BUFFER_ROWS];
    for (int i = 0; i < BUFFER_ROWS; i++) {
      world[0][i] = Math.toRadians(rnd.nextDouble(-90.0, 90.0));
      world[1][i] = Math.toRadians(rnd.nextDouble(-180.0, 180.0));
      world[2][i] = Math.toRadians(rnd.nextDouble(-90.0, 90.0));
      world[3][i] = Math.toRadians(rnd.nextDouble(-180.0, 180.0));
      double lat = rnd.nextDouble(-80.0, 80.0);
      double lon = rnd.nextDouble(-180.0, 180.0);
      double km = rnd.nextDouble(0.0, 1.0);
      double bearing = rnd.nextDouble(0.0, 2 * Math.PI);
      double dLat = km * Math.cos(bearing) / KM_PER_DEGREE;
      double dLon = km * Math.sin(bearing) / (KM_PER_DEGREE * Math.cos(Math.toRadians(lat)));
      nearby[0][i] = Math.toRadians(lat);
      nearby[1][i] = Math.toRadians(lon);
      nearby[2][i] = Math.toRadians(lat + dLat);
      nearby[3][i] = Math.toRadians(lon + dLon);
    }
    return List.of(new Inputs("world, any two points", world),
        new Inputs("nearby, two points within 1 km", nearby));
  }

  // ---------------------------------------------------------------------------------------
  // The query
  // ---------------------------------------------------------------------------------------

  private static Expression half(Expression e) {
    return new Divide(e, Literal.create(2.0, DataTypes.DoubleType), ANSI);
  }

  private static Expression square(Expression e) {
    return new Multiply(e, e, ANSI);
  }

  /** The Catalyst tree, with {@code a} one shared subtree, as Spark's common-subexpression pass
   * and Varka's {@code cse} both see a query that repeats it. */
  static Expression haversine(Expression lat1, Expression lon1, Expression lat2,
      Expression lon2) {
    Expression s1 = new Sin(half(new Subtract(lat2, lat1, ANSI)));
    Expression s2 = new Sin(half(new Subtract(lon2, lon1, ANSI)));
    Expression coses = new Multiply(new Cos(lat1), new Cos(lat2), ANSI);
    Expression a = new Add(square(s1),
        new Multiply(new Multiply(coses, s2, ANSI), s2, ANSI), ANSI);
    Expression one = Literal.create(1.0, DataTypes.DoubleType);
    Expression c = new Atan2(new Sqrt(a), new Sqrt(new Subtract(one, a, ANSI)));
    return new Multiply(Literal.create(TWICE_RADIUS_KM, DataTypes.DoubleType), c, ANSI);
  }

  private static final List<Attribute> ATTRIBUTES = List.of(
      VarkaSqlResolve.column("lat1", DataTypes.DoubleType),
      VarkaSqlResolve.column("lon1", DataTypes.DoubleType),
      VarkaSqlResolve.column("lat2", DataTypes.DoubleType),
      VarkaSqlResolve.column("lon2", DataTypes.DoubleType));

  private static final Expression TREE = haversine(ATTRIBUTES.get(0), ATTRIBUTES.get(1),
      ATTRIBUTES.get(2), ATTRIBUTES.get(3));

  /** The stock Spark projection of the tree over the four columns. */
  private static UnsafeProjection sparkProjection() {
    return UnsafeProjection.create(seq(List.of(TREE)), seq(ATTRIBUTES));
  }

  /** Whether a tree holds a one- or two-operand math node of {@code fn}. */
  private static boolean holds(VarkaVectorIR root, MathFn fn) {
    Set<VarkaVectorIR> seen = new HashSet<>();
    List<VarkaVectorIR> todo = new ArrayList<>(List.of(root));
    while (!todo.isEmpty()) {
      VarkaVectorIR n = todo.remove(todo.size() - 1);
      if (!seen.add(n)) {
        continue;
      }
      if (n instanceof MathBinary b && b.fn() == fn || n instanceof MathUnary u && u.fn() == fn) {
        return true;
      }
      todo.addAll(List.of(VarkaVectorIR.childrenOf(n)));
    }
    return false;
  }

  /** Compiles the tree under {@code options}, emits it and loads the kernel. */
  private Arm arm(String label, VarkaEmitOptions options, VarkaGeneratedClassLoader loader) {
    Seq<Attribute> columns = seq(ATTRIBUTES);
    Seq<NamedExpression> project = seq(List.of(VarkaSqlResolve.named(TREE, "km")));
    CompiledVarkaProjection fused = VarkaExpressionCompiler.compile(project, columns, options)
        .orElseThrow(() -> requirementFailed(label + " did not fuse: "
            + VarkaExpressionCompiler.declines(project, columns, options)));
    require(fused.outputs().size() == 1 && fused.derivedInputs().isEmpty()
        && fused.inputOrdinals().size() == COLUMNS, label + " compiled to "
        + fused.outputs().size() + " outputs, inputs " + fused.inputOrdinals()
        + " and derived inputs " + fused.derivedInputs());
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaHaversineBench" + id;
    byte[] bytes = VarkaLoopEmitter.emit(name, new ArrayList<>(fused.outputs()),
        fused.inputOrdinals().size(), fused.numLiterals(), null, null, options);
    return new Arm(label, fused, bytes, defineKernel(loader, name, bytes));
  }

  /** Whether the arm's compiled tree holds neither a {@code sin} nor a {@code cos} call. */
  private static boolean noTrigCalls(Arm a) {
    return !holds(a.fused().outputs().get(0), MathFn.SIN)
        && !holds(a.fused().outputs().get(0), MathFn.COS);
  }

  /**
   * Whether this JVM runs with {@code -XX:-DontCompileHugeMethods}, so that C2 compiles a method
   * over 8,000 bytes. False when the flag is on (the default) or cannot be read.
   */
  private static boolean compilesHugeMethods() {
    try {
      var bean = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
      return bean != null
          && "false".equals(bean.getVMOption("DontCompileHugeMethods").getValue());
    } catch (RuntimeException | LinkageError e) {
      return false;
    }
  }

  /** The lane count of the kernel's species constants, which must all be one width. */
  private static int lanes(Arm a) {
    var bits = new TreeSet<Integer>();
    for (MethodModel m : ClassFile.of().parse(a.bytes()).methods()) {
      for (CodeElement e : m.code().map(c -> c.elementList()).orElse(List.of())) {
        if (e instanceof FieldInstruction f
            && f.owner().asInternalName().startsWith("jdk/incubator/vector/")
            && f.name().stringValue().startsWith("SPECIES_")) {
          String owner = f.owner().asInternalName().replace('/', '.');
          try {
            bits.add(((VectorSpecies<?>) Class.forName(owner)
                .getField(f.name().stringValue()).get(null)).vectorBitSize());
          } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("cannot read " + owner, ex);
          }
        }
      }
    }
    require(bits.size() == 1, a.label() + ": the kernel reads species of widths " + bits);
    return bits.first() / 64;
  }

  // ---------------------------------------------------------------------------------------
  // The arms
  // ---------------------------------------------------------------------------------------

  /** The columns of one class, off the heap, and each arm's output. */
  private record Buffers(MemorySegment[] in, double[] spark, UnsafeRow row,
      MemorySegment out, MemorySegment outValidity) {

    static Buffers of(Arena arena) {
      long bytes = BUFFER_ROWS * 8L;
      var in = new MemorySegment[COLUMNS];
      for (int k = 0; k < COLUMNS; k++) {
        in[k] = arena.allocate(bytes, 64);
      }
      // An eight-byte bit set and four eight-byte DOUBLEs. A bare UnsafeRow(numFields) has no
      // backing buffer and faults on its first write.
      UnsafeRow row = UnsafeRow.createFromByteArray(8 + 8 * COLUMNS, COLUMNS);
      // A word-writing kernel owns the whole last word of its validity.
      return new Buffers(in, new double[BUFFER_ROWS], row, arena.allocate(bytes, 64),
          arena.allocate(BUFFER_ROWS / 8 + 8, 64));
    }

    void fill(Inputs inputs) {
      for (int k = 0; k < COLUMNS; k++) {
        for (int i = 0; i < BUFFER_ROWS; i++) {
          in[k].set(ValueLayout.JAVA_DOUBLE, i * 8L, inputs.cols()[k][i]);
        }
      }
    }
  }

  /** Spark's generated projection over the buffer, one row at a time. */
  private static void sparkDrive(UnsafeProjection projection, Buffers b, Inputs in) {
    UnsafeRow row = b.row();
    double[][] c = in.cols();
    for (int i = 0; i < BUFFER_ROWS; i++) {
      row.setDouble(0, c[0][i]);
      row.setDouble(1, c[1][i]);
      row.setDouble(2, c[2][i]);
      row.setDouble(3, c[3][i]);
      b.spark()[i] = projection.apply(row).getDouble(0);
    }
  }

  /** A kernel over the buffer in chunks of {@link #CHUNK}; the status of every call ORed. */
  private static final class KernelDrive {
    private final Arm arm;
    private final Buffers b;
    private final long[] src = new long[COLUMNS];
    private final long[] srcValidity = new long[COLUMNS];
    private final int[] nulls = new int[COLUMNS];
    private final long[] dst = new long[1];
    private final long[] dstValidity = new long[1];
    private final int[] intLits;
    private final long[] longLits;
    private final int[] ordinals;
    private final long scratch;

    KernelDrive(Arm arm, Buffers b) {
      this.arm = arm;
      this.b = b;
      this.intLits = arm.fused().literals().stream().mapToInt(Integer::intValue).toArray();
      this.longLits = arm.fused().longLiterals().stream().mapToLong(Long::longValue).toArray();
      this.ordinals = arm.fused().inputOrdinals().stream().mapToInt(Integer::intValue).toArray();
      this.scratch = VarkaEmitterTestSupport.scratch(arm.kernel(), CHUNK);
    }

    int drive() {
      int status = 0;
      for (int off = 0; off < BUFFER_ROWS; off += CHUNK) {
        for (int k = 0; k < ordinals.length; k++) {
          src[k] = b.in()[ordinals[k]].address() + off * 8L;
        }
        dst[0] = b.out().address() + off * 8L;
        dstValidity[0] = b.outValidity().address() + off / 8;
        status |= arm.kernel().run(src, srcValidity, nulls, dst, dstValidity, intLits, longLits,
            CHUNK, scratch);
      }
      return status;
    }

    void driveChecked() {
      int status = drive();
      if (status != 0) {
        throw requirementFailed("the kernel declined a batch: status " + status);
      }
    }

    boolean valid(int i) {
      return (b.outValidity().get(ValueLayout.JAVA_BYTE, i / 8) & (1 << (i % 8))) != 0;
    }
  }

  /** A settle's verdict and the note that says how it ended. */
  private record SettleResult(boolean settled, String text) {}

  /** Drives the kernel until the tier witness reads every dense loop as C2 code. */
  private static SettleResult settle(KernelDrive drive, int passes) {
    Class<?> kernelClass = drive.arm.kernel().getClass();
    var s = new Settle(kernelClass, VarkaEmitterTestSupport.loopLevels(kernelClass).keySet(),
        Map.of(), () -> {
          for (int p = 0; p < passes; p++) {
            drive.driveChecked();
          }
        },
        new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS), true);
    TierState t = Settle.drive(s);
    String why = t.why().replace("; timed as it is)", ")");
    return new SettleResult(t.settled(), (t.settled() ? "settled" : "not settled" + why)
        + " after " + t.drives() + " drives, loops C2 " + t.loopsC2() + ", kernel code "
        + t.kernelLevels());
  }

  // ---------------------------------------------------------------------------------------
  // The hand-written arms (VARKA-785): ceilings, built in the benchmark, not in the emitter
  // ---------------------------------------------------------------------------------------

  /** The species the hand-written arms run at: the JVM's preferred one, the kernels' default. */
  private static final VectorSpecies<Double> SP = DoubleVector.SPECIES_PREFERRED;
  private static final int L = SP.length();

  /**
   * Rows a strip of the scalar-strip arm holds: four {@code double[]} of this length are 16 KB,
   * inside a 32 KB L1 beside the streams that feed it (VARKA-784 names the size; 1024 would leave
   * 32 KB of scratch alone).
   */
  static final int STRIP = 512;

  private static final DoubleVector TWO = DoubleVector.broadcast(SP, 2.0);
  private static final DoubleVector ONE = DoubleVector.broadcast(SP, 1.0);
  private static final DoubleVector TWICE_R = DoubleVector.broadcast(SP, TWICE_RADIUS_KM);

  /** A pass of a hand-written arm over the columns of one class, writing every row's answer. */
  private interface HandBody {
    void run(double[][] cols, double[] out);
  }

  /**
   * A hand-written arm: its timed label, the static method that holds its loops (whose tier the
   * settle reports), its pass, its output and whether bit equality with vanilla Spark is
   * required (the run fails on a difference) or only reported, with the reason it may differ.
   */
  private record Hand(String label, String method, HandBody body, double[] out,
      boolean required, String caveat) {}

  /** What differs between an arm's answers and vanilla Spark's: rows, and the worst distance. */
  private record Exact(int rows, int differing, long maxUlps, int firstRow) {
    String line(String what) {
      return differing == 0 ? what + ": bits equal on all " + rows + " rows"
          : String.format(Locale.ROOT, "%s: %d of %d rows differ from vanilla Spark's bits, the "
              + "largest by %s (first at row %d)", what, differing, rows,
              maxUlps == Long.MAX_VALUE ? "a NaN against a number" : maxUlps + " ulps", firstRow);
    }
  }

  /** The distance in units in the last place between two doubles; MAX for a NaN's difference. */
  static long ulps(double a, double b) {
    // Raw bits are the claim counted, a NaN of other bits included.
    if (Double.doubleToRawLongBits(a) == Double.doubleToRawLongBits(b)) { // nan-compare: ok
      return 0;
    }
    if (Double.isNaN(a) || Double.isNaN(b)) {
      return Long.MAX_VALUE;
    }
    try {
      return Math.absExact(Math.subtractExact(ordered(a), ordered(b)));
    } catch (ArithmeticException e) {
      return Long.MAX_VALUE;
    }
  }

  /** The doubles' bit patterns as integers that grow with the value, -0.0 beside +0.0. */
  private static long ordered(double d) {
    long bits = Double.doubleToRawLongBits(d);
    return bits < 0 ? Long.MIN_VALUE - bits : bits;
  }

  static Exact compare(double[] spark, double[] got) {
    int differing = 0;
    int first = -1;
    long max = 0;
    for (int i = 0; i < spark.length; i++) {
      long u = ulps(spark[i], got[i]);
      long want = Double.doubleToRawLongBits(spark[i]);
      if (want != Double.doubleToRawLongBits(got[i])) { // nan-compare: ok
        differing++;
        max = Math.max(max, u);
        first = first < 0 ? i : first;
      }
    }
    return new Exact(spark.length, differing, max, first);
  }

  /** {@code Math.sin} in every lane, a lane at a time through {@code tmp}: the per-lane call. */
  private static DoubleVector sinLanes(DoubleVector v, double[] tmp) {
    v.intoArray(tmp, 0);
    for (int j = 0; j < L; j++) {
      tmp[j] = Math.sin(tmp[j]);
    }
    return DoubleVector.fromArray(SP, tmp, 0);
  }

  private static DoubleVector cosLanes(DoubleVector v, double[] tmp) {
    v.intoArray(tmp, 0);
    for (int j = 0; j < L; j++) {
      tmp[j] = Math.cos(tmp[j]);
    }
    return DoubleVector.fromArray(SP, tmp, 0);
  }

  /** {@code a} of the query from its four trigonometric values, the order the tree has. */
  private static DoubleVector halfChordSquare(DoubleVector s1, DoubleVector c1, DoubleVector c2,
      DoubleVector s2) {
    return s1.mul(s1).add(c1.mul(c2).mul(s2).mul(s2));
  }

  /**
   * Arm (a), the scalar strip (VARKA-784's idea): per strip of {@link #STRIP} rows the vector parts
   * of the kernel write the arguments of {@code sin}, {@code cos} and {@code atan2} to scratch
   * with vector stores, a tight scalar loop of {@code Math} calls runs over each, and the next
   * vector part loads the results. The {@code cos} arguments are the input columns, read in
   * place. The same functions on the same values as stock Spark, so the same bits.
   */
  static void stripPass(double[][] c, double[] out) {
    double[] a = new double[STRIP];
    double[] b = new double[STRIP];
    double[] k1 = new double[STRIP];
    double[] k2 = new double[STRIP];
    for (int base = 0; base < BUFFER_ROWS; base += STRIP) {
      for (int i = 0; i < STRIP; i += L) {
        int at = base + i;
        DoubleVector.fromArray(SP, c[2], at).sub(DoubleVector.fromArray(SP, c[0], at))
            .div(TWO).intoArray(a, i);
        DoubleVector.fromArray(SP, c[3], at).sub(DoubleVector.fromArray(SP, c[1], at))
            .div(TWO).intoArray(b, i);
      }
      for (int i = 0; i < STRIP; i++) {
        a[i] = Math.sin(a[i]);
      }
      for (int i = 0; i < STRIP; i++) {
        b[i] = Math.sin(b[i]);
      }
      for (int i = 0; i < STRIP; i++) {
        k1[i] = Math.cos(c[0][base + i]);
      }
      for (int i = 0; i < STRIP; i++) {
        k2[i] = Math.cos(c[2][base + i]);
      }
      for (int i = 0; i < STRIP; i += L) {
        DoubleVector av = halfChordSquare(DoubleVector.fromArray(SP, a, i),
            DoubleVector.fromArray(SP, k1, i), DoubleVector.fromArray(SP, k2, i),
            DoubleVector.fromArray(SP, b, i));
        av.sqrt().intoArray(a, i);
        ONE.sub(av).sqrt().add(0.0).intoArray(b, i);
      }
      for (int i = 0; i < STRIP; i++) {
        k1[i] = Math.atan2(a[i], b[i]);
      }
      for (int i = 0; i < STRIP; i += L) {
        TWICE_R.mul(DoubleVector.fromArray(SP, k1, i)).intoArray(out, base + i);
      }
    }
  }

  /**
   * Arm (b): the whole query as vectors, {@code sin} and {@code cos} a lane at a time as the
   * kernel does, {@code atan2} vfdlibm's vector port. It answers {@code StrictMath.atan2}'s bits.
   */
  static void vfdlibmPass(double[][] c, double[] out) {
    double[] tmp = new double[L];
    for (int at = 0; at < BUFFER_ROWS; at += L) {
      DoubleVector lat1 = DoubleVector.fromArray(SP, c[0], at);
      DoubleVector lat2 = DoubleVector.fromArray(SP, c[2], at);
      DoubleVector s1 = sinLanes(lat2.sub(lat1).div(TWO), tmp);
      DoubleVector s2 = sinLanes(DoubleVector.fromArray(SP, c[3], at)
          .sub(DoubleVector.fromArray(SP, c[1], at)).div(TWO), tmp);
      DoubleVector av = halfChordSquare(s1, cosLanes(lat1, tmp), cosLanes(lat2, tmp), s2);
      DoubleVector r = VFdlibm.atan2(av.sqrt(), ONE.sub(av).sqrt().add(0.0));
      TWICE_R.mul(r).intoArray(out, at);
    }
  }

  /**
   * Arm (d): the Vector API's own {@code SIN}, {@code COS} and {@code ATAN2} throughout, the
   * counterpart of an engine that does not keep Spark's bits. Not bit-exact to {@code Math}.
   */
  static void lanewisePass(double[][] c, double[] out) {
    for (int at = 0; at < BUFFER_ROWS; at += L) {
      DoubleVector lat1 = DoubleVector.fromArray(SP, c[0], at);
      DoubleVector lat2 = DoubleVector.fromArray(SP, c[2], at);
      DoubleVector s1 = lat2.sub(lat1).div(TWO).lanewise(VectorOperators.SIN);
      DoubleVector s2 = DoubleVector.fromArray(SP, c[3], at)
          .sub(DoubleVector.fromArray(SP, c[1], at)).div(TWO).lanewise(VectorOperators.SIN);
      DoubleVector av = halfChordSquare(s1, lat1.lanewise(VectorOperators.COS),
          lat2.lanewise(VectorOperators.COS), s2);
      DoubleVector r = av.sqrt().lanewise(VectorOperators.ATAN2, ONE.sub(av).sqrt().add(0.0));
      TWICE_R.mul(r).intoArray(out, at);
    }
  }

  /** Arm (c)'s control: stock Spark's form as a plain loop of {@code Math} calls, no row. */
  static void scalarMathPass(double[][] c, double[] out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      double s1 = Math.sin((c[2][i] - c[0][i]) / 2.0);
      double s2 = Math.sin((c[3][i] - c[1][i]) / 2.0);
      double a = s1 * s1 + Math.cos(c[0][i]) * Math.cos(c[2][i]) * s2 * s2;
      out[i] = TWICE_RADIUS_KM * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a) + 0.0);
    }
  }

  /** Arm (c): the same loop on {@code StrictMath}, what stock Spark would be if it adopted it. */
  static void scalarStrictPass(double[][] c, double[] out) {
    for (int i = 0; i < BUFFER_ROWS; i++) {
      double s1 = StrictMath.sin((c[2][i] - c[0][i]) / 2.0);
      double s2 = StrictMath.sin((c[3][i] - c[1][i]) / 2.0);
      double a = s1 * s1 + StrictMath.cos(c[0][i]) * StrictMath.cos(c[2][i]) * s2 * s2;
      out[i] = TWICE_RADIUS_KM
          * StrictMath.atan2(StrictMath.sqrt(a), StrictMath.sqrt(1.0 - a) + 0.0);
    }
  }

  private static List<Hand> hands() {
    return List.of(
        new Hand("scalar strip prototype, Math.sin/cos/atan2 in " + STRIP + "-row strips",
            "stripPass", VarkaHaversineBenchmark::stripPass, new double[BUFFER_ROWS], true, ""),
        new Hand("vfdlibm atan2 vector, sin and cos per-lane calls", "vfdlibmPass",
            VarkaHaversineBenchmark::vfdlibmPass, new double[BUFFER_ROWS], false,
            "bit-exact to StrictMath.atan2; a difference means Math.atan2 is not StrictMath's "
                + "on this host"),
        new Hand("scalar loop, StrictMath", "scalarStrictPass",
            VarkaHaversineBenchmark::scalarStrictPass, new double[BUFFER_ROWS], false,
            "StrictMath's bits are not Math's where they differ"),
        new Hand("scalar loop, Math, no row (control)", "scalarMathPass",
            VarkaHaversineBenchmark::scalarMathPass, new double[BUFFER_ROWS], true, ""),
        new Hand("Vector API lanewise SIN/COS/ATAN2, not bit-exact", "lanewisePass",
            VarkaHaversineBenchmark::lanewisePass, new double[BUFFER_ROWS], false,
            "not bit-exact: the Vector API's own sin, cos and atan2"));
  }

  /** The highest tier of {@code method} in this class's code list now, -1 if unreadable. */
  private static int tierOf(String method) {
    try {
      int level = 0;
      for (var e : VarkaTierWitness.parse(VarkaTierWitness.readCodeList(),
          VarkaHaversineBenchmark.class.getName())) {
        if (e.inUse() && e.method().equals(method)) {
          level = Math.max(level, e.level());
        }
      }
      return level;
    } catch (IllegalStateException e) {
      return -1;
    }
  }

  /**
   * Drives a hand arm until two drives take the same time (the tier witness has no loop of a
   * hand arm to name, so the settle is on drive times, C2 idle after each), and says the tier
   * its method reads at: 4 is C2's code; less may be OSR or inlining into the pass's caller.
   */
  private static SettleResult settleHand(Hand h, Inputs in, int passes) {
    var s = new Settle(VarkaHaversineBenchmark.class, Set.of(), Map.of(), () -> {
      for (int p = 0; p < passes; p++) {
        h.body().run(in.cols(), h.out());
      }
    }, new Settle.Bounds(MIN_WARM_DRIVES, STEADY_FRACTION, WARM_WAIT_MILLIS), false);
    TierState t = Settle.drive(s);
    return new SettleResult(t.settled(), (t.settled() ? "settled" : "not settled" + t.why())
        + " after " + t.drives() + " drives, " + h.method() + " at tier " + tierOf(h.method())
        + (tierOf(h.method()) == 4 ? "" : " (NOT C2's code: OSR, inlined or still C1)"));
  }

  // ---------------------------------------------------------------------------------------
  // The checks
  // ---------------------------------------------------------------------------------------

  /** A kernel arm, its drive, whether the compile took it and, once settled, how it ended. */
  private record Slot(String label, String what, KernelDrive drive, boolean taken,
      String leftOut) {

    Slot(String label, String what, KernelDrive drive, boolean taken) {
      this(label, what, drive, taken, "the compiler kept the atan2 call");
    }
  }

  private record Settled(Slot slot, SettleResult result) {}

  /**
   * Runs the arms once over {@code inputs}: a kernel that settled must give vanilla Spark's raw
   * bits on every row, with its validity set, or the run fails; a required hand arm likewise; a
   * reported one says how many rows differ and by how many ulps. Every arm prints its line. An
   * unsettled kernel is not compared: it is the arm the caller leaves out.
   */
  private void checkBits(UnsafeProjection projection, Buffers b, Inputs inputs,
      List<Settled> kernels, List<Hand> hands, Set<Hand> handsSettled) {
    b.fill(inputs);
    sparkDrive(projection, b, inputs);
    for (Settled k : kernels) {
      if (k.result().settled()) {
        check(b, inputs, k.slot().drive(), k.slot().what());
        note("exactness, " + inputs.label() + ", " + k.slot().what() + ": bits equal on all "
            + BUFFER_ROWS + " rows");
      }
    }
    for (Hand h : hands) {
      if (!handsSettled.contains(h)) {
        continue;
      }
      h.body().run(inputs.cols(), h.out());
      Exact x = compare(b.spark(), h.out());
      String line = x.line(h.label()) + (h.caveat().isEmpty() || x.differing() == 0 ? ""
          : " (" + h.caveat() + ")");
      require(!h.required() || x.differing() == 0, inputs.label() + ": " + line);
      note("exactness, " + inputs.label() + ", " + line);
    }
  }

  private static void check(Buffers b, Inputs inputs, KernelDrive drive, String what) {
    b.out().fill((byte) 0x5A);
    b.outValidity().fill((byte) 0);
    drive.driveChecked();
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long spark = Double.doubleToRawLongBits(b.spark()[i]);
      long got = b.out().get(ValueLayout.JAVA_LONG, i * 8L);
      if (spark != got || !drive.valid(i)) {
        throw requirementFailed(String.format(Locale.ROOT,
            "%s, row %d (lat1 %s, lon1 %s, lat2 %s, lon2 %s): 0x%016x by vanilla Spark, 0x%016x "
                + "(valid %b) by %s", inputs.label(), i, inputs.cols()[0][i], inputs.cols()[1][i],
            inputs.cols()[2][i], inputs.cols()[3][i], spark, got, drive.valid(i), what));
      }
    }
  }

  // ---------------------------------------------------------------------------------------
  // The run
  // ---------------------------------------------------------------------------------------

  @Override
  public void runBenchmarkSuite(String[] mainArgs) {
    var loader = new VarkaGeneratedClassLoader(getClass().getClassLoader());
    try (Arena arena = Arena.ofConfined()) {
      // The control arms keep the sin and cos calls whatever the defaults of mathPortSin and
      // mathPortCos are (row 774d), so each arm's one difference stays the one it names.
      VarkaEmitOptions calls = VarkaEmitOptions.DEFAULTS.withStripCalls(false)
          .withMathPortSin(false).withMathPortCos(false);
      Arm call = arm("the per-lane atan2 call", calls.withMathPortAtan2(false), loader);
      Arm port = arm("the atan2 port", calls.withMathPortAtan2(true), loader);
      require(holds(call.fused().outputs().get(0), MathFn.ATAN2),
          "the mathPortAtan2-off kernel holds no atan2 call");
      // The compiler keeps the call where the port is not Spark's bits or would box; then the
      // port arm is the call again, and is left out rather than timed under its name.
      boolean portTaken = !holds(port.fused().outputs().get(0), MathFn.ATAN2);
      require(holds(call.fused().outputs().get(0), MathFn.SIN)
          && holds(call.fused().outputs().get(0), MathFn.COS),
          "the kernel holds no sin or cos call: they are what this query's table is about");
      int lanes = lanes(call);
      require(!portTaken || lanes(port) == lanes, "the two kernels run at different lane counts");
      // Arm (e): the same two kernels at a 256-bit species, where the host's own is wider.
      boolean narrow = lanes > 4;
      // Arm (f), VARKA-784: the two kernels with their per-lane calls run as a scalar strip loop
      // (stripCalls). The kernel takes the form only where its scratch holds the strip's planes.
      Arm strip = arm("the per-lane atan2 call, stripCalls",
          calls.withStripCalls(true).withMathPortAtan2(false), loader);
      Arm stripPort = portTaken ? arm("the atan2 port, stripCalls",
          calls.withStripCalls(true).withMathPortAtan2(true), loader) : null;
      // The strip's planes are the scratch the same kernel does not need without the option.
      boolean stripTaken =
          strip.kernel().scratchBytesPerRow() > call.kernel().scratchBytesPerRow();
      boolean stripPortTaken = portTaken
          && stripPort.kernel().scratchBytesPerRow() > port.kernel().scratchBytesPerRow();
      require(!stripTaken || lanes(strip) == lanes && holds(strip.fused().outputs().get(0),
          MathFn.ATAN2), "the stripCalls arm runs at other lanes or holds no atan2 call");
      require(!stripPortTaken || lanes(stripPort) == lanes, "the stripCalls port arm runs at "
          + "other lanes");
      // Part 774c: the Intel sin and cos ports (mathPortSin and mathPortCos, set on here),
      // alone and with the atan2 port, and with the remaining atan2 call stripped. The compile
      // keeps the call where the port is not Spark's bits on this host (not an x86 JDK 25, or a
      // probe that found a difference) or would box, so an arm is taken only where no sin or
      // cos call is left in its tree.
      // stripCalls is on at the defaults (row 784): the trig arms start with it off, so the
      // per-lane atan2 call arm keeps its call and the stripCalls arm below differs in that one
      // option.
      // The Intel ports are built from AVX-512 up only (VARKA-774 part 774e), so on a host
      // whose conversions fall back (AVX2, the EPYC 7763) these arms carry its level 2 and the
      // compile keeps the calls: they are left out with the note below. Elsewhere the level stays
      // the defaults' unknown one.
      VarkaEmitOptions trig = VarkaEmitOptions.DEFAULTS.withStripCalls(false)
          .withMathPortSin(true).withMathPortCos(true)
          .withUseAVX(VarkaHostIsa.host().conversionsFallBack()
              ? 2 : VarkaEmitOptions.USE_AVX_UNKNOWN);
      Arm trigCall = arm("the sin and cos ports, the per-lane atan2 call",
          trig.withMathPortAtan2(false), loader);
      boolean trigTaken = !holds(trigCall.fused().outputs().get(0), MathFn.SIN)
          && !holds(trigCall.fused().outputs().get(0), MathFn.COS);
      require(!trigTaken || holds(trigCall.fused().outputs().get(0), MathFn.ATAN2),
          "the sin and cos ports arm lost its atan2 call");
      // At the defaults the compile keeps the atan2 call, because the atan2 port is 49 levels
      // over operands holding the sin and cos ports, past the ports' chain-depth cap of 64
      // (VarkaEmitBudget.PORT_MAX_CHAIN_DEPTH), so this arm is left out with a note; the arm
      // stays so a later cap or chain change shows up in a run. The budget-lifted arm below
      // measures what the all-port kernel would cost.
      Arm trigPort = arm("the sin, cos and atan2 ports", trig.withMathPortAtan2(true), loader);
      boolean trigPortTaken = trigTaken && noTrigCalls(trigPort)
          && !holds(trigPort.fused().outputs().get(0), MathFn.ATAN2);
      Arm trigStrip = arm("the sin and cos ports, the atan2 call, stripCalls",
          trig.withMathPortAtan2(false).withStripCalls(true), loader);
      boolean trigStripTaken = trigTaken && noTrigCalls(trigStrip)
          && trigStrip.kernel().scratchBytesPerRow() > trigCall.kernel().scratchBytesPerRow();
      require(!trigTaken || lanes(trigCall) == lanes && lanes(trigPort) == lanes
          && lanes(trigStrip) == lanes, "a sin and cos port arm runs at other lanes");
      Arm trig256 = narrow ? arm("the sin, cos and atan2 ports, 256-bit",
          trig.withMathPortAtan2(true).withLanesOverride(4), loader) : null;
      boolean trig256Taken = narrow && trigTaken && noTrigCalls(trig256)
          && !holds(trig256.fused().outputs().get(0), MathFn.ATAN2);
      Arm call256 = narrow ? arm("the per-lane atan2 call, 256-bit",
          calls.withMathPortAtan2(false).withLanesOverride(4), loader)
          : null;
      Arm port256 = narrow ? arm("the atan2 port, 256-bit",
          calls.withMathPortAtan2(true).withLanesOverride(4), loader) : null;
      boolean port256Taken = narrow && !holds(port256.fused().outputs().get(0), MathFn.ATAN2);
      require(!narrow || lanes(call256) == 4 && (!port256Taken || lanes(port256) == 4),
          "a 256-bit arm does not run at four lanes");
      String noTrig = "the compiler kept the sin and cos calls (mathPortSin and mathPortCos "
          + "decline on this host: not an x86 JDK 25 whose probe agrees, or below AVX-512, "
          + "VARKA-774 part 774e)";
      // Diagnostic: the all-port kernel with the method check and the depth cap lifted, a
      // ceiling for what the ports cost once both limits are out of the way. Built only where C2
      // would compile the oversized method, so a normal run never times an interpreted one.
      boolean hugeOk = compilesHugeMethods();
      // The port's own chain-depth cap (64 for a tree holding a port) is what keeps the atan2
      // call: the atan2 port alone is 49 levels over the sin and cos ports' operands, so the
      // ceiling lifts the depth cap as well as the byte budget.
      VarkaEmitOptions lifted =
          trig.withMathPortAtan2(true).withMethodByteBudget(1 << 20).withMaxChainDepth(256);
      Arm trigLift = trigTaken && hugeOk ? arm("the sin, cos and atan2 ports, budget lifted",
          lifted, loader) : null;
      boolean trigLiftTaken = trigLift != null && noTrigCalls(trigLift)
          && !holds(trigLift.fused().outputs().get(0), MathFn.ATAN2);
      require(!trigLiftTaken || lanes(trigLift) == lanes,
          "the budget-lifted arm runs at other lanes");
      Arm trigLift256 = narrow && trigTaken && hugeOk ? arm(
          "the sin, cos and atan2 ports, budget lifted, 256-bit", lifted.withLanesOverride(4),
          loader) : null;
      boolean trigLift256Taken = trigLift256 != null && noTrigCalls(trigLift256)
          && !holds(trigLift256.fused().outputs().get(0), MathFn.ATAN2);
      String noLift = !trigTaken ? noTrig : !hugeOk
          ? "the JVM runs with DontCompileHugeMethods on: a method over 8,000 bytes would stay "
              + "interpreted (add -XX:-DontCompileHugeMethods to extra-java-options)"
          : "the compiler kept a sin, cos or atan2 call although the budget and cap are lifted";
      require(!trigLift256Taken || lanes(trigLift256) == 4,
          "the budget-lifted 256-bit arm does not run at four lanes");
      reportCaseIds();
      UnsafeProjection projection = sparkProjection();
      List<Inputs> classes = inputs();
      Buffers b = Buffers.of(arena);
      var witness = VarkaTierWitness.get();
      witness.watch(call.kernel().getClass().getName());
      witness.watch(port.kernel().getClass().getName());
      witness.watch(strip.kernel().getClass().getName());
      if (portTaken) {
        witness.watch(stripPort.kernel().getClass().getName());
      }
      witness.watch(trigCall.kernel().getClass().getName());
      witness.watch(trigPort.kernel().getClass().getName());
      witness.watch(trigStrip.kernel().getClass().getName());
      if (trigLift != null) {
        witness.watch(trigLift.kernel().getClass().getName());
      }
      witness.watch(VarkaHaversineBenchmark.class.getName());
      var slots = new ArrayList<Slot>();
      slots.add(new Slot("Varka kernel, atan2 the per-lane call", "the per-lane atan2 kernel",
          new KernelDrive(call, b), true));
      slots.add(new Slot("Varka kernel, atan2 the fdlibm port", "the atan2 port kernel",
          new KernelDrive(port, b), portTaken));
      String noStrip = "the kernel did not take stripCalls: its scratch holds no strip planes";
      slots.add(new Slot("Varka kernel, stripCalls, atan2 the per-lane call",
          "the stripCalls kernel with the atan2 call", new KernelDrive(strip, b), stripTaken,
          noStrip));
      slots.add(new Slot("Varka kernel, stripCalls, atan2 the fdlibm port",
          "the stripCalls kernel with the atan2 port",
          portTaken ? new KernelDrive(stripPort, b) : null, stripPortTaken,
          portTaken ? noStrip : "the compiler kept the atan2 call"));
      slots.add(new Slot("Varka kernel, sin and cos the Intel port, atan2 the per-lane call",
          "the sin and cos port kernel with the atan2 call", new KernelDrive(trigCall, b),
          trigTaken, noTrig));
      slots.add(new Slot("Varka kernel, sin, cos and atan2 the ports",
          "the sin, cos and atan2 port kernel", new KernelDrive(trigPort, b), trigPortTaken,
          trigTaken ? "the compiler kept the atan2 call" : noTrig));
      slots.add(new Slot("Varka kernel, stripCalls, sin and cos the Intel port, atan2 the call",
          "the stripCalls kernel with the sin and cos ports", new KernelDrive(trigStrip, b),
          trigStripTaken, trigTaken ? noStrip : noTrig));
      if (narrow) {
        witness.watch(trig256.kernel().getClass().getName());
        slots.add(new Slot("Varka kernel, sin, cos and atan2 the ports, 256-bit species",
            "the sin, cos and atan2 port kernel at 256 bits", new KernelDrive(trig256, b),
            trig256Taken, trigTaken ? "the compiler kept the atan2 call" : noTrig));
      }
      slots.add(new Slot("Varka kernel, sin, cos and atan2 the ports, budget lifted",
          "the budget-lifted sin, cos and atan2 port kernel",
          trigLift == null ? null : new KernelDrive(trigLift, b), trigLiftTaken, noLift));
      if (narrow) {
        if (trigLift256 != null) {
          witness.watch(trigLift256.kernel().getClass().getName());
        }
        slots.add(new Slot(
            "Varka kernel, sin, cos and atan2 the ports, budget lifted, 256-bit species",
            "the budget-lifted sin, cos and atan2 port kernel at 256 bits",
            trigLift256 == null ? null : new KernelDrive(trigLift256, b), trigLift256Taken,
            noLift));
      }
      if (narrow) {
        witness.watch(call256.kernel().getClass().getName());
        witness.watch(port256.kernel().getClass().getName());
        slots.add(new Slot("Varka kernel, atan2 the per-lane call, 256-bit species",
            "the per-lane atan2 kernel at 256 bits", new KernelDrive(call256, b), true));
        slots.add(new Slot("Varka kernel, atan2 the fdlibm port, 256-bit species",
            "the atan2 port kernel at 256 bits", new KernelDrive(port256, b), port256Taken));
      }
      // The hand-written arms run at the preferred species, the kernels' own width.
      boolean handsRun = SP.vectorBitSize() == lanes * 64 && STRIP % L == 0;
      List<Hand> hands = handsRun ? hands() : List.of();
      int passes = numRows / BUFFER_ROWS;
      String decline = portTaken && lanes <= 2 && VarkaHostIsa.isX86(System.getProperty("os.arch"))
          ? "arm 3 is not a form a session selects on this host: x86 at " + lanes + " doubles a "
              + "vector runs every 64-bit mask as the Vector API's Java fallback, so a "
              + "session keeps the atan2 call and the row measures the port's own cost"
          : "";
      String form = "haversine(form): DontCompileHugeMethods "
          + (hugeOk ? "off, so every row of this run compiles huge methods and is not "
              + "comparable with a default run; " : "on; ")
          + "arm 1 vanilla Spark, stock codegen ("
          + projection.getClass().getSimpleName() + "); arm 2 Varka kernel, atan2 the per-lane "
          + "call (mathPortAtan2 off), sin and cos per-lane calls; arm 3 Varka "
          + "kernel, atan2 the fdlibm port inline (mathPortAtan2 on), sin and cos per-lane "
          + "calls; " + lanes + " lanes (" + lanes * 64 + "-bit), " + call.fused().literals().size()
          + " int and " + call.fused().longLiterals().size() + " long literals in arm 2, "
          + port.fused().literals().size() + " and " + port.fused().longLiterals().size()
          + " in arm 3; Intel sin and cos ports (VARKA-774c, mathPortSin and mathPortCos on, "
          + (trigTaken ? "taken" : "declined on this host") + "): the port kernel with the atan2 "
          + "call, with the atan2 port and with the atan2 call stripped; arms 4 and 5 the same "
          + "two kernels under stripCalls (VARKA-784), scratch "
          + strip.kernel().scratchBytesPerRow() + " and "
          + (portTaken ? stripPort.kernel().scratchBytesPerRow() : "no")
          + " bytes a row; ceiling arms (VARKA-785): "
          + (narrow ? "the two kernels again at a 256-bit species (lanesOverride 4), "
              : "no 256-bit arm, the host's species is " + lanes * 64 + "-bit, ")
          + (handsRun ? hands.stream().map(Hand::label).collect(Collectors.joining(", "))
              : "no hand-written arm: the preferred species is " + SP.vectorBitSize()
                  + "-bit, not the kernels' " + lanes * 64) + "; vfdlibm jar " + vfdlibmJar();
      if (dryRun()) {
        System.out.println("dry run, " + form);
        if (!decline.isEmpty()) {
          System.out.println("dry run, " + decline);
        }
        if (!trigLiftTaken) {
          System.out.println("dry run, budget-lifted arm left out: " + noLift);
        }
        for (Inputs in : classes) {
          runClass(projection, b, in, slots, hands, passes, null);
        }
        System.out.println("dry run, " + lanes + " lanes");
        return;
      }
      // The Spark loop sees every class before any table, so none depends on the order.
      for (int round = 0; round < WARM_ROUNDS; round++) {
        for (Inputs in : classes) {
          b.fill(in);
          sparkDrive(projection, b, in);
        }
      }
      section("haversine(lat1, lon1, lat2, lon2): vanilla Spark, Varka's kernel with atan2 as "
          + "the call and as the port, and the ceiling arms of VARKA-785", () -> {
            note(form);
            if (!decline.isEmpty()) {
              note(decline);
            }
            if (!trigLiftTaken) {
              note("the budget-lifted arm left out: " + noLift);
            }
            if (!stripTaken || portTaken && !stripPortTaken) {
              note("a stripCalls arm left out: its kernel did not take the strip form");
            }
            if (!portTaken) {
              note("arm 3 left out: the compiler kept the atan2 call on this host (a JDK other "
                  + "than 25, or two 64-bit lanes on x86)");
            }
            for (Inputs in : classes) {
              runClass(projection, b, in, slots, hands, passes, this);
            }
          });
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  /** The vfdlibm jar's file name, for the note: which build the vector atan2 arm ran. */
  private static String vfdlibmJar() {
    var source = VFdlibm.class.getProtectionDomain().getCodeSource();
    String path = source == null ? "" : source.getLocation().getPath();
    return path.substring(path.lastIndexOf('/') + 1);
  }

  /**
   * One class: the settles, the bit check, the arms timed and the tier notes. {@code timed} is
   * null in a dry run, which settles and checks but times nothing.
   */
  private void runClass(UnsafeProjection projection, Buffers b, Inputs in, List<Slot> slots,
      List<Hand> hands, int passes, VarkaHaversineBenchmark timed) {
    b.fill(in);
    var kernels = new ArrayList<Settled>();
    for (Slot s : slots) {
      kernels.add(new Settled(s, s.taken() ? settle(s.drive(), passes)
          : new SettleResult(false, s.leftOut())));
    }
    var handsSettled = new LinkedHashSet<Hand>();
    var handNotes = new ArrayList<String>();
    for (Hand h : hands) {
      SettleResult r = settleHand(h, in, passes);
      handNotes.add(h.label() + " " + r.text());
      if (r.settled()) {
        handsSettled.add(h);
      }
    }
    Settled first = kernels.get(0);
    require(first.result().settled(), in.label() + ": the per-lane call arm did not settle: "
        + first.result().text());
    for (Settled k : kernels) {
      if (k.slot().taken() && !k.result().settled()) {
        note(in.label() + ": " + k.slot().label() + " declined: " + k.result().text());
      }
    }
    for (Hand h : hands) {
      if (!handsSettled.contains(h)) {
        note(in.label() + ": " + h.label() + " did not settle and is left out");
      }
    }
    checkBits(projection, b, in, kernels, hands, handsSettled);
    var tierNotes = new ArrayList<String>();
    kernels.forEach(k -> tierNotes.add(k.slot().label() + " " + k.result().text()));
    tierNotes.addAll(handNotes);
    String tiers = String.join("; ", tierNotes);
    if (timed == null) {
      System.out.println("dry run, tier, " + in.label() + ": " + tiers);
      System.out.println("dry run, " + in.label() + ": " + BUFFER_ROWS + " rows checked; vanilla "
          + "Spark's first answer " + b.spark()[0] + " km");
      return;
    }
    var benchmark = benchmark(in.label() + ", " + passes + " passes over " + BUFFER_ROWS
        + " rows", (long) passes * BUFFER_ROWS).timed().build();
    benchmark.addCase("vanilla Spark, stock codegen", iteration -> {
      for (int p = 0; p < passes; p++) {
        sparkDrive(projection, b, in);
      }
    });
    for (Settled k : kernels) {
      if (k.result().settled()) {
        KernelDrive d = k.slot().drive();
        benchmark.addTimerCase(k.slot().label(), timer -> {
          timer.startTiming();
          for (int p = 0; p < passes; p++) {
            d.drive();
          }
          timer.stopTiming();
        });
      }
    }
    for (Hand h : handsSettled) {
      benchmark.addTimerCase(h.label(), timer -> {
        timer.startTiming();
        for (int p = 0; p < passes; p++) {
          h.body().run(in.cols(), h.out());
        }
        timer.stopTiming();
      });
    }
    runCases(benchmark);
    note("every row of " + in.label() + " answers vanilla Spark's raw bits in each kernel and "
        + "each required hand arm timed, checked before timing; the exactness lines above "
        + "count the rows of the others; vanilla Spark's first row " + b.spark()[0] + " km");
    note("tier, " + in.label() + ": " + tiers);
  }
}
