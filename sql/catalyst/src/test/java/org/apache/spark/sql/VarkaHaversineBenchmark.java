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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.TreeSet;

import scala.collection.immutable.Seq;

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
 *       {@link VarkaExpressionCompiler} under {@link VarkaEmitOptions#DEFAULTS}, in which
 *       {@code mathPortAtan2} is off, so {@code atan2} is a {@code Math.atan2} call a lane.</li>
 *   <li>{@code Varka kernel, atan2 the fdlibm port}: the same tree under
 *       {@code DEFAULTS.withMathPortAtan2(true)}: {@code atan2} is vector work inline in the
 *       kernel. Where the compile keeps the call (a JDK other than 25), the arm is left out
 *       with a note. At two lanes on x86 (as under {@code -XX:MaxVectorSize=16}) a session
 *       would keep the call, but the options do not say so, so the arm is built and timed, and
 *       a note says its row measures the port's own cost.</li>
 * </ul>
 *
 * <p><b>The inputs</b>, two classes over {@link #BUFFER_ROWS} rows, seeded: {@code world}, a
 * latitude in [-90, 90) and a longitude in [-180, 180) degrees for each point, converted to
 * radians; and {@code nearby}, the common real case, a point with a latitude in [-80, 80) and a
 * second point at a random bearing and a distance in [0, 1) km from it, where {@code a} is
 * about 1e-8 or less.
 *
 * <p><b>Before timing</b>, each class is run through all arms and every row's raw bits must be
 * those of vanilla Spark, with the kernel's validity all set; any difference fails the run (a
 * kernel is checked only once it has settled, as {@code VarkaHyperbolicPortBenchmark} does, since
 * a port has answered wrong bits while its class compiled by OSR, VARKA-716). Setup also fails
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

  /**
   * Runs the arms once over {@code inputs} and fails on any row whose raw bits differ from
   * vanilla Spark's, or where a kernel left the row invalid. An unsettled kernel is not
   * compared: it is the arm the caller leaves out.
   */
  private static void checkBits(UnsafeProjection projection, Buffers b, Inputs inputs,
      KernelDrive call, KernelDrive port, boolean portSettled) {
    b.fill(inputs);
    sparkDrive(projection, b, inputs);
    check(b, inputs, call, "the per-lane atan2 kernel");
    if (portSettled) {
      check(b, inputs, port, "the atan2 port kernel");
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
      Arm call = arm("the per-lane atan2 call", VarkaEmitOptions.DEFAULTS, loader);
      Arm port = arm("the atan2 port", VarkaEmitOptions.DEFAULTS.withMathPortAtan2(true), loader);
      require(holds(call.fused().outputs().get(0), MathFn.ATAN2),
          "the default kernel holds no atan2 call");
      // The compiler keeps the call where the port is not Spark's bits or would box; then the
      // port arm is the call again, and is left out rather than timed under its name.
      boolean portTaken = !holds(port.fused().outputs().get(0), MathFn.ATAN2);
      require(holds(call.fused().outputs().get(0), MathFn.SIN)
          && holds(call.fused().outputs().get(0), MathFn.COS),
          "the kernel holds no sin or cos call: they are what this query's table is about");
      reportCaseIds();
      int lanes = lanes(call);
      require(!portTaken || lanes(port) == lanes, "the two kernels run at different lane counts");
      UnsafeProjection projection = sparkProjection();
      List<Inputs> classes = inputs();
      Buffers b = Buffers.of(arena);
      var witness = VarkaTierWitness.get();
      witness.watch(call.kernel().getClass().getName());
      witness.watch(port.kernel().getClass().getName());
      var callDrive = new KernelDrive(call, b);
      var portDrive = new KernelDrive(port, b);
      int passes = numRows / BUFFER_ROWS;
      String decline = portTaken && lanes <= 2 && VarkaHostIsa.isX86(System.getProperty("os.arch"))
          ? "arm 3 is not a form a session selects on this host: x86 at " + lanes + " doubles a "
              + "vector runs every 64-bit mask as the Vector API's Java fallback, so a "
              + "session keeps the atan2 call and the row measures the port's own cost"
          : "";
      String form = "haversine(form): arm 1 vanilla Spark, stock codegen ("
          + projection.getClass().getSimpleName() + "); arm 2 Varka kernel, atan2 the per-lane "
          + "call (mathPortAtan2 off, the default), sin and cos per-lane calls; arm 3 Varka "
          + "kernel, atan2 the fdlibm port inline (mathPortAtan2 on), sin and cos per-lane "
          + "calls; " + lanes + " lanes (" + lanes * 64 + "-bit), " + call.fused().literals().size()
          + " int and " + call.fused().longLiterals().size() + " long literals in arm 2, "
          + port.fused().literals().size() + " and " + port.fused().longLiterals().size()
          + " in arm 3";
      if (dryRun()) {
        System.out.println("dry run, " + form);
        if (!decline.isEmpty()) {
          System.out.println("dry run, " + decline);
        }
        for (Inputs in : classes) {
          b.fill(in);
          SettleResult callResult = settle(callDrive, passes);
          SettleResult portResult = portTaken ? settle(portDrive, passes)
              : new SettleResult(false, "the compiler kept the atan2 call");
          System.out.println("dry run, tier, " + in.label() + ": per-lane call "
              + callResult.text() + "; port " + portResult.text());
          require(callResult.settled(), "the per-lane call arm did not settle");
          checkBits(projection, b, in, callDrive, portDrive, portResult.settled());
          System.out.println("dry run, " + in.label() + ": " + BUFFER_ROWS + " rows give "
              + "vanilla Spark's bits in each kernel; vanilla Spark's first answer "
              + b.spark()[0] + " km, " + (portResult.settled() ? "port arm checked"
              : "port arm not taken"));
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
      section("haversine(lat1, lon1, lat2, lon2): vanilla Spark, and Varka's kernel with atan2 "
          + "as the call and as the port", () -> {
            note(form);
            if (!decline.isEmpty()) {
              note(decline);
            }
            if (!portTaken) {
              note("arm 3 left out: the compiler kept the atan2 call on this host (a JDK other "
                  + "than 25, or two 64-bit lanes on x86)");
            }
            for (Inputs in : classes) {
              runClass(projection, b, in, callDrive, portDrive, portTaken, passes);
            }
          });
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  /** One class: the settles, the bit check, the arms timed and the tier notes. */
  private void runClass(UnsafeProjection projection, Buffers b, Inputs in, KernelDrive call,
      KernelDrive port, boolean portTaken, int passes) {
    b.fill(in);
    SettleResult callResult = settle(call, passes);
    SettleResult portResult = portTaken ? settle(port, passes)
        : new SettleResult(false, "the compiler kept the atan2 call");
    require(callResult.settled(), in.label() + ": the per-lane call arm did not settle: "
        + callResult.text());
    if (portTaken && !portResult.settled()) {
      note(in.label() + ": arm 3 (the port inline) declined: " + portResult.text());
    }
    checkBits(projection, b, in, call, port, portResult.settled());
    var benchmark = benchmark(in.label() + ", " + passes + " passes over " + BUFFER_ROWS
        + " rows", (long) passes * BUFFER_ROWS).timed().build();
    benchmark.addCase("vanilla Spark, stock codegen", iteration -> {
      for (int p = 0; p < passes; p++) {
        sparkDrive(projection, b, in);
      }
    });
    benchmark.addTimerCase("Varka kernel, atan2 the per-lane call", timer -> {
      timer.startTiming();
      for (int p = 0; p < passes; p++) {
        call.drive();
      }
      timer.stopTiming();
    });
    if (portResult.settled()) {
      benchmark.addTimerCase("Varka kernel, atan2 the fdlibm port", timer -> {
        timer.startTiming();
        for (int p = 0; p < passes; p++) {
          port.drive();
        }
        timer.stopTiming();
      });
    }
    runCases(benchmark);
    note("every row of " + in.label() + " answers vanilla Spark's raw bits in each kernel "
        + "timed, checked before timing; vanilla Spark's first row " + b.spark()[0] + " km");
    note("tier, " + in.label() + ": per-lane call " + callResult.text() + "; port "
        + portResult.text());
  }
}
