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
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.SplittableRandom;
import java.util.TreeMap;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import io.github.vecbricks.vfdlibm.VFdlibm;
import jdk.incubator.vector.DoubleVector;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

import org.apache.spark.sql.catalyst.expressions.Acos;
import org.apache.spark.sql.catalyst.expressions.Asin;
import org.apache.spark.sql.catalyst.expressions.Atan;
import org.apache.spark.sql.catalyst.expressions.Atan2;
import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.Cos;
import org.apache.spark.sql.catalyst.expressions.Cosh;
import org.apache.spark.sql.catalyst.expressions.Exp;
import org.apache.spark.sql.catalyst.expressions.Expm1;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Hypot;
import org.apache.spark.sql.catalyst.expressions.Log;
import org.apache.spark.sql.catalyst.expressions.Log10;
import org.apache.spark.sql.catalyst.expressions.Log1p;
import org.apache.spark.sql.catalyst.expressions.Pow;
import org.apache.spark.sql.catalyst.expressions.Sin;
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
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSameAnswer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaSqlResolve;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTierWitness;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.types.DataTypes;

/**
 * The arm comparison of every fdlibm port Varka has: the four arms VARKA-752 built for
 * {@code sinh}, {@code cosh} and {@code tanh}, extended to twelve functions by VARKA-764 and to
 * a thirteenth, {@code hypot}, by VARKA-751, to a fourteenth, {@code atan2}, by VARKA-750, and
 * the fifth arm VARKA-759 added for the three hyperbolic functions. In one JVM run, over one
 * dataset and one expression, the forms a reader compares. The functions are
 * {@link VarkaMathPort}'s first twelve - {@code exp}, {@code expm1}, {@code log}, {@code log10},
 * {@code log1p}, {@code pow}, {@code sinh}, {@code cosh}, {@code tanh}, {@code asin},
 * {@code acos} and {@code atan}, with {@code hypot} the thirteenth and {@code atan2} the
 * fourteenth - and the class keeps the
 * name its committed results files carry. The arms are the comparison's, not a
 * measurement's: this class prints no ratio to a
 * file, and the numbers come from the native 512-bit host VARKA-752 rents.
 *
 * <ul>
 *   <li>{@code vanilla Spark, stock codegen}: the function's Catalyst expression - {@link Sinh},
 *       {@link Cosh}, {@link Tanh}, {@link Exp}, {@link Expm1}, {@link Log}, {@link Log10},
 *       {@link Log1p}, {@link Asin}, {@link Acos}, {@link Atan}, {@link Atan2} or {@link Pow} -
 *       compiled by Spark's own {@link UnsafeProjection} over one {@code DOUBLE} column (two
 *       for {@code pow})
 *       and driven a row at a time. It is the first case of every table, so the {@code Relative}
 *       column reads against it. The log family's inputs stay in its domain, where Spark's
 *       generated null test never fires, so the arms compare values only.</li>
 *   <li>{@code vfdlibm 0.3.3 VFdlibm.<fn>, one call per vector}: the library's public entry over
 *       the same buffer, called directly and never through Varka's IR. It finishes the lanes
 *       outside its common range with one {@code StrictMath} call each, so a vector holding such
 *       a lane costs more.</li>
 *   <li>{@code Varka kernel, the per-lane call}: {@code new MathUnary(MathFn.<FN>, x)} emitted
 *       as any kernel is, which calls {@code Math.<fn>} once a lane, or the {@code StrictMath}
 *       method for the exp and log family, or {@code MathBinary} {@code POW} for {@code pow}. It
 *       is what the compiler builds when a function's port flag is off, or where the port does
 *       not answer Spark's bits on the host, as {@code tanh} on x86.</li>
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
 *   <li>{@code arm 6, the emitted shape-dispatched port} (VARKA-760b), {@code sinh}:
 *       {@link VarkaMathPort#sinhDispatched} emitted under {@code mathPortDispatch=true}, the
 *       compiler's own form of arm 5's idea: the slim body in every lane and {@code Math.sinh}'s
 *       call over the lanes with {@code |x| >= 22} or non-finite, one drive loop. It is held to
 *       {@code StrictMath} bit for bit over every class like the other arms, and left out, with
 *       a note naming the reason, on a host where the compiler would not build it: a JDK other
 *       than 25, or two 64-bit lanes on x86. Without AVX512DQ it is built at level 2, where the
 *       reduction's k is D2I then I2L.
 *       Arm 5 stays beside it, so the gap between the preview and the emitted code is on the
 *       page; {@code cosh} and {@code tanh} have no emitted form and keep arm 5 alone.
 *       {@code atan2} has an arm 6 too (VARKA-784e): {@link VarkaMathPort#atan2Dispatched} over
 *       {@code y + 0.0} and {@code x + 0.0}, emitted under {@code mathPortDispatch=true} at the
 *       level a session on the host resolves, the general path in every lane and
 *       {@code Math.atan2}'s call over the lanes with a zero, an infinity or a NaN in either
 *       operand. It is the compiler's form of vfdlibm's guarded {@code Atan2} arm, held to
 *       {@code StrictMath} bit for bit over the four {@code atan2} classes beside the port
 *       inline (arm 4, the blended form) it is meant to beat, and its note says where the
 *       compiler would not build it (a JDK other than 25, or two 64-bit lanes on x86).
 *       {@code exp} has the same arm (VARKA-358g): {@link VarkaMathPort#expDispatched}, the
 *       common path in every lane and {@code StrictMath.exp} over the overflow, underflow,
 *       subnormal and non-finite lanes, as vfdlibm's {@code Exp} finish arm. It is emitted at
 *       the level a session on this host resolves, 3 or, with no AVX512DQ, 2, where the
 *       reduction's k is D2I then I2L.</li>
 * </ul>
 *
 * <p>VARKA-770 adds a narrow class, {@code x} in {@code (-1, 1)}, after the three classes of
 * {@code sinh}, {@code cosh} and {@code tanh}, so a shape dispatch's win is read where every
 * vector holds ordinary lanes only; those three functions' existing rows and names do not move.
 *
 * <p>{@code sin} and {@code cos} (VARKA-774c) are the fifteenth and sixteenth {@code Fn}: the
 * Intel ports of {@code VarkaMathPort.sin} and {@code cos} (behind {@code mathPortSin} and
 * {@code mathPortCos}), against Spark's {@link Sin} and {@link Cos} and the per-lane
 * {@code Math} call kernel. {@code Math} is the oracle where the other functions have
 * {@code StrictMath}, since on an x86 JDK 25 {@code Math.sin} and {@code Math.cos} are Intel's
 * stubs and not fdlibm; vfdlibm 0.3.3's {@code IntelSinCos} is not wired in here, so they have no
 * arm 2. Their classes are the ordinary one, the window {@code [-90112, 90112)} (every lane on
 * the port's main path), one row in {@link #SPARSE} special and every row special, where a
 * special lane is tiny, a zero, a window edge, {@code |x| >= 90112} (the port's per-lane
 * {@code Math} finish), a NaN or an infinity. Before timing, each arm is held to {@code Math}
 * bit for bit, and the allocation notes give each arm's bytes in a pass. {@code
 * -Dvarka.bench.functions=sin,cos} limits a run to the two.
 *
 * <p><b>One section or three.</b> {@code -Dvarka.bench.functions=sinh,cosh,tanh} limits a run to
 * the named functions, in {@link Fn} order: only their kernels are built, warmed and timed, and
 * their inputs and seeds are what the whole run draws ({@code Fn.seed()}). It is for a host
 * where an earlier section does not settle its per-lane call arm (the {@code exp}
 * every-row-special class on the EPYC 9V45 at 128, 256 and 512 bits, m10 item 145): the run
 * reaches the later sections, and its results file holds those sections alone. Unlike
 * {@code varka.bench.only}, it is a whole-section filter, so its file may be committed, under
 * its own name.
 *
 * <p>{@code pow} is the two-operand form: {@link Pow} over two columns and
 * {@code MathBinary(POW, x, y)} as the call. Its port arm is
 * {@link VarkaMathPort#pow(VarkaVectorIR, VarkaVectorIR)}, which finishes the lanes its guard
 * rejects with one {@code StrictMath.pow} call each. {@code mathPortPow} is off by default by
 * part 358f5's decision, so the pow table measures the port's own cost, not a form the defaults
 * select; the section note says so.
 *
 * <p>{@code hypot} (VARKA-751) is the thirteenth function and the one with no arm 3: Varka has
 * no per-lane call for it, since it fuses only as its port, so the row path is its baseline and
 * arm 1, {@link Hypot} compiled by Spark's own generator a row at a time, is what the port is
 * measured against. Its port arm is {@link VarkaMathPort#hypot(VarkaVectorIR, VarkaVectorIR)}
 * and {@code mathPortHypot} was off until this table decided it (on since row 751), so the
 * section note says the row measures the port's own cost. Its two-NaN lanes are compared as
 * the library's contract has them, either payload.
 *
 * <p>{@code atan2} (VARKA-750) is the third two-operand form, {@code y} the first column and
 * {@code x} the second: {@link Atan2} for Spark, {@code VFdlibm.atan2}, and both Varka arms over
 * {@code y + 0.0} and {@code x + 0.0} as the compiler builds them, the call as
 * {@code MathBinary(ATAN2)} and the port as {@link VarkaMathPort#atan2}. Its inputs hold no
 * {@code -0.0}, so those sums change nothing and the bare-column arms agree with them. Since
 * 16 December 2026 {@code ATAN2} is the fourteenth {@code Fn}, after {@code HYPOT}, and keeps
 * seed 12, the one its committed results files were drawn with ({@code Fn.seed()}).
 *
 * <p><b>The kernels</b> are built as {@code VarkaMathPortBenchmark} builds its port, without the
 * SQL layer: the root over one {@code DOUBLE} column (two for {@code pow}), the port's constants
 * in a {@link VarkaMathPort.Table}, emitted once by {@link VarkaLoopEmitter} under
 * {@link #sessionOptions()}. A timed case calls only the kernel's {@code run}, over the
 * buffer in chunks of {@link #CHUNK} rows, Spark's batch size. The Spark arm is one row loop over
 * the same values; the library arm is one loop over the whole buffer.
 *
 * <p><b>Equal widths.</b> The kernels are emitted with no lane override, so they run on the long
 * lane's preferred species, and the library is called on {@code DoubleVector.SPECIES_PREFERRED};
 * setup reads every species constant in each kernel's bytecode and fails unless each is as wide
 * in bits as the library's, and that count divides the chunk. Each section notes the lane count,
 * and the labels carry no width, so a 256-bit and a 128-bit file diff by label.
 *
 * <p><b>The inputs</b> are per function, each class over {@link #BUFFER_ROWS} rows, 128 KB in,
 * inside a core's L2, re-driven {@link #numRows} rows an iteration. Every new unary function has
 * an ordinary class, a threshold class at the branches its ranges and splits read, a
 * one-row-in-64-special class and an every-row-special class; {@code pow} has the four pair
 * classes its own probe and the 358f5 sweeps used. The ordinary and threshold classes name their
 * ranges in the code and in every table title: {@code exp} ordinary {@code [-10, 10)}, near its
 * {@code 709.78} overflow, {@code -745.13} underflow and {@code 2^-28} tiny cutoff;
 * {@code expm1} ordinary {@code [-10, 10)}, near its {@code 56 ln2} filter and {@code 2^-54}
 * cutoff; {@code log} and {@code log10} positive, near {@code 1}, and from {@code 2^-1074} to
 * {@code 2^-1022}; {@code log1p} from {@code -0.5} up, near {@code 0} and just above
 * {@code -1}; {@code asin} and {@code acos} in {@code [-1, 1]}, at {@code +-1}, next to their
 * split thresholds and below their tiny cutoffs; {@code atan} in {@code [-10, 10)}, near its
 * {@code 7/16}, {@code 11/16}, {@code 19/16} and {@code 39/16} bounds, and with magnitudes to
 * {@code 10^300}. The hyperbolic functions keep the three classes the committed table measured
 * (and add VARKA-770's narrow one below), which arm 5's dispatch reads too:
 * {@code ordinary x in [-10, 10)}, the sparse and the dense class, whose special value is one of
 * eight kinds - a tiny {@code |x|} below {@code 2^-55}, one from 22 to {@code 0x1p9}, one in the
 * window from {@code exp}'s overflow word to
 * {@code 710.4758600739439} (where fdlibm halves the argument twice), one past it up to
 * {@code 1e300}, NaN of several payloads, {@code +inf}, {@code -inf} and a zero of either sign.
 * A special value in a new function's sparse or dense class is one of that function's own kinds,
 * each named beside its generator. The log family's inputs stay in the domain of Spark's
 * expression (positive, or above {@code -1} for {@code log1p}); a nonpositive input is a null in
 * Spark's row engine and is a domain test, not a speed comparison, so it is not drawn here. The
 * arms are the bare calls: Spark's generated null test and the compiler's domain-null node never
 * fire on these classes, and the harness does not charge either arm for a test that always takes
 * the call.
 *
 * <p><b>Before timing, once both kernels have settled</b>, each function's arms run over each of
 * its classes and their raw bits are compared row by row, in two groups: the stock Spark
 * projection and the per-lane call kernel must agree (both make the call Spark's expression
 * makes), and {@code StrictMath.<fn>} per row (computed once, not timed), {@code vfdlibm} and the
 * port kernel must agree; any difference inside a group fails the run, as does an invalid kernel
 * row. Arm 5, where a function has one, is held to arm 4 bit for bit over every class.
 * {@code pow}'s two-NaN lanes are compared at {@link VarkaSameAnswer}'s row level in both groups,
 * as its own probe does, since fdlibm's pow answers their sum and one JVM answered either
 * payload. The
 * check waits for the settle because a port kernel has answered wrong bits while its class
 * compiled by OSR ({@code VARKA-716}), and only settled code is the probe's to hold to
 * {@code StrictMath}. Then a note per table says on how many rows the two groups differ: 0 is the
 * expected reading on JDK 25 for {@code sinh} and {@code cosh}, where {@code Math.sinh} and
 * {@code Math.cosh} delegate to {@code StrictMath}, for {@code tanh} on aarch64, where
 * {@code Math.tanh} is fdlibm, and for every other function here, whose Spark call is the
 * {@code StrictMath} method or fdlibm's {@code Math} method; on x86 {@code Math.tanh} is Intel's
 * stub, and its count of rows is not 0. It is a reading, not a check, since another JDK may give
 * another count. After the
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
 * and the hyperbolic sections alone, on the EPYC 9V45 where {@code exp}'s section does not
 * settle (add {@code -Dvarka.bench.functions=sinh,cosh,tanh} to the same
 * {@code extra-java-options}, and {@code -XX:MaxVectorSize=32} for 256 bits); and, for
 * {@code tanh}'s Arm default, the same with {@code -f runner=ubuntu-24.04-arm} and
 * {@code -f expected-cpu="Neoverse-N2"}; and on a machine directly:
 * <pre>
 *   build/sbt "project catalyst" \
 *     'set Test/javaOptions += "-XX:CompileCommand=inline,io.github.vecbricks.vfdlibm.*::*"' \
 *     "Test/runMain org.apache.spark.sql.VarkaHyperbolicPortBenchmark"
 * </pre>
 */
public class VarkaHyperbolicPortBenchmark extends VarkaBenchmarkBase {

  /** The vfdlibm release the labels name; setup checks the jar on the classpath is this one. */
  static final String VFDLIBM_VERSION = "0.3.3";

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

  /**
   * The first {@code |x|} the Intel {@code sin} and {@code cos} ports leave to one {@code Math}
   * call a lane: {@code 0x40F6000000000000}, 90112 (VARKA-774 3.1).
   */
  private static final double SIN_WINDOW_END = Double.longBitsToDouble(0x40F6000000000000L);

  /** The smallest {@code |x|} of fdlibm's overflow window: {@code exp}'s overflow word. */
  private static final double WINDOW_START = Double.longBitsToDouble(0x40862E42_00000000L);

  /** The largest {@code |x|} fdlibm's overflow window of {@code sinh} and {@code cosh} holds. */
  private static final double WINDOW_END = 710.4758600739439;

  /** {@code exp}'s overflow and underflow thresholds, e_exp.c's O_THRESHOLD and U_THRESHOLD. */
  static final double EXP_OVERFLOW = 7.09782712893383973096e+02;
  static final double EXP_UNDERFLOW = -7.45133219101941108420e+02;
  /** {@code 56 ln2}, expm1's outer filter (s_expm1.c line 146). */
  static final double EXPM1_FILTER = 38.816242111356935;
  /** {@code asin}'s split, {@code 0.975}, and {@code acos}'s, {@code 0.5}. */
  static final double ASIN_SPLIT = 0.975;
  /** {@code atan}'s four reduction bounds: 7/16, 11/16, 19/16 and 39/16. */
  static final double[] ATAN_BOUNDS = {7.0 / 16.0, 11.0 / 16.0, 19.0 / 16.0, 39.0 / 16.0};
  /** The tiny cutoffs: exp 2^-28, asin 2^-27, atan 2^-29, acos 2^-57, expm1 and log1p 2^-54. */
  static final double TINY_EXP = 0x1p-28;
  static final double TINY_ASIN = 0x1p-27;
  static final double TINY_ATAN = 0x1p-29;
  static final double TINY_ACOS = 0x1p-57;
  static final double TINY_54 = 0x1p-54;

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

  /**
   * The sixteen functions; the per-row and library arms switch on it outside their timed loops.
   * {@code binary} marks the two-operand forms, {@code pow}, {@code hypot} and {@code atan2};
   * {@code shaped} marks the three hyperbolic functions, whose arm 5 is a hand-written Vector
   * API preview (VARKA-759).
   */
  private enum Fn {
    EXP(false), EXPM1(false), LOG(false), LOG10(false), LOG1P(false), POW(true),
    SINH(false), COSH(false), TANH(false), ASIN(false), ACOS(false), ATAN(false),
    // hypot (VARKA-751) and atan2 (VARKA-750) were each added as the thirteenth function on
    // their own branches; both keep seed 12, the one their committed runs drew with, so the
    // order here moves no draw. hypot has no per-lane call arm: it fuses only as its port.
    HYPOT(true, 12),
    ATAN2(true, 12),
    // sin and cos (VARKA-774c) are appended after atan2: their ordinals, 14 and 15, are their
    // seeds, and no earlier function's draw moves. Their oracle is Math, Intel's stub on x86.
    SIN(false),
    COS(false);

    private final boolean binary;
    private final int seed;

    Fn(boolean binary) {
      this(binary, -1);
    }

    Fn(boolean binary, int seed) {
      this.binary = binary;
      this.seed = seed;
    }

    /** The offset of this function's draws: its ordinal, or the seed it was measured with. */
    int seed() {
      return seed < 0 ? ordinal() : seed;
    }

    boolean binary() {
      return binary;
    }

    /** Whether Varka has a per-lane call for this function: every one but {@code hypot}. */
    boolean hasCall() {
      return this != HYPOT;
    }

    /** Whether a vfdlibm entry that answers this function's bits is timed: not sin, cos. */
    boolean hasLibrary() {
      return this != SIN && this != COS;
    }

    /** Whether the oracle is {@code Math}, Intel's stub, and not {@code StrictMath}. */
    boolean intel() {
      return this == SIN || this == COS;
    }

    boolean shaped() {
      return this == SINH || this == COSH || this == TANH;
    }

    String lower() {
      return name().toLowerCase(Locale.ROOT);
    }
  }

  /** A class of inputs: its label, as a table's title holds it, and its one or two columns. */
  record Inputs(String label, double[] xs, double[] ys) {
    Inputs {
      require(ys.length == 0 || ys.length == xs.length,
          "an input class's second column is empty or as long as the first");
    }

    Inputs(String label, double[] xs) {
      this(label, xs, new double[0]);
    }

    /** Whether this class carries a second column, as {@code pow}'s does. */
    boolean binary() {
      return ys.length > 0;
    }
  }

  /**
   * One function's kernel in one form, with its long literals and class bytes. {@code inline}
   * is the port; otherwise the kernel calls {@code Math.<fn>} once a lane.
   */
  private record Kernel(Fn fn, boolean inline, boolean dispatched, VarkaFusedKernel kernel,
      long[] lits, byte[] bytes) {

    String form() {
      return dispatched ? "the emitted dispatched port"
          : inline ? "the port inline" : "the per-lane call";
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
   * The three classes the hyperbolic functions' committed table measured (VARKA-770's narrow
   * class is appended in {@link #inputs(Fn)}, not here). Package-visible:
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

  /**
   * The three classes {@code VarkaStackSweepBenchmark} sweeps {@code sin} and {@code cos} on, the
   * ones {@code VARKA-357.md} 12.6 reads: ordinary, one row in {@link #SPARSE} special, and every
   * row special, in that order, drawn as this class draws {@code sin}'s.
   */
  static List<Inputs> sinCosRuleInputs() {
    List<Inputs> all = inputs(Fn.SIN);
    return List.of(all.get(0), all.get(2), all.get(3));
  }

  /**
   * The narrow class of VARKA-770, {@code |x| < 1}: every vector sits inside the ordinary range
   * of the hyperbolic functions, so a shape dispatch (row 760) takes its slim body on all of
   * them, and the class tells whether a dispatch's win on {@code [-10, 10)} holds where the
   * vectors never mix paths. Appended after the three classes the committed table measured, so
   * their rows and names do not move; it is not in {@link #inputs()}, which
   * {@code VarkaStackSweepBenchmark} reads.
   */
  private static Inputs narrow() {
    return rows("narrow x in (-1, 1)", new SplittableRandom(0x770L),
        g -> g.nextDouble(-1.0, 1.0));
  }

  // ---------------------------------------------------------------------------------------
  // The classes of each function that is not one of the three above
  // ---------------------------------------------------------------------------------------

  /** A draw over a class's rows: {@code rnd} is advanced once a row. */
  @FunctionalInterface
  private interface Draw {
    double at(SplittableRandom rnd);
  }

  private static Inputs rows(String label, SplittableRandom rnd, Draw draw) {
    double[] xs = new double[BUFFER_ROWS];
    for (int i = 0; i < BUFFER_ROWS; i++) {
      xs[i] = draw.at(rnd);
    }
    return new Inputs(label, xs);
  }

  private static double sign(SplittableRandom rnd) {
    return rnd.nextBoolean() ? 1.0 : -1.0;
  }

  /** A quiet NaN of the given sign and a random payload. */
  private static double nan(SplittableRandom rnd, double sign) {
    return Double.longBitsToDouble(0x7ff8000000000000L | rnd.nextLong(1L << 51)
        | (sign < 0 ? Long.MIN_VALUE : 0L));
  }

  /** One special value of {@code fn}: one of the kinds its branches read, equally likely. */
  private static double special(Fn fn, SplittableRandom r) {
    double s = sign(r);
    return switch (fn) {
      case EXP -> switch (r.nextInt(8)) {
        case 0 -> s * r.nextDouble(0.0, 10.0);
        case 1 -> r.nextDouble(EXP_OVERFLOW - 6.0, EXP_OVERFLOW + 0.2);
        case 2 -> r.nextDouble(EXP_UNDERFLOW - 0.9, EXP_UNDERFLOW + 3.1);
        case 3 -> s * r.nextDouble(EXP_OVERFLOW + 0.2, 1.0e300);
        case 4 -> s * r.nextDouble(0.0, TINY_EXP);
        case 5 -> nan(r, s);
        case 6 -> s * Double.POSITIVE_INFINITY;
        default -> s * 0.0;
      };
      case EXPM1 -> switch (r.nextInt(8)) {
        case 0 -> s * r.nextDouble(0.0, 10.0);
        case 1 -> s * r.nextDouble(EXPM1_FILTER, EXPM1_FILTER + 1.0);
        case 2 -> s * r.nextDouble(EXPM1_FILTER, 1.0e300);
        case 3 -> s * r.nextDouble(0.0, TINY_54);
        case 4 -> nan(r, s);
        case 5 -> s * Double.POSITIVE_INFINITY;
        case 6 -> -1.0;
        default -> s * 0.0;
      };
      case LOG, LOG10 -> switch (r.nextInt(8)) {
        case 0 -> Math.pow(10.0, r.nextDouble(-6.0, 6.0));
        case 1 -> 1.0 + r.nextDouble(-1.0, 1.0) * 0x1p-20;
        case 2 -> Math.scalb(1.0 + r.nextDouble(), -1074 + r.nextInt(52));
        case 3 -> r.nextBoolean() ? Double.MIN_NORMAL : Math.nextUp(Double.MIN_NORMAL);
        case 4 -> r.nextDouble(1.0e-6, 1.0) * 1.0e300;
        case 5 -> nan(r, s);
        case 6 -> Double.POSITIVE_INFINITY;
        default -> Math.scalb(1.0 + r.nextDouble(), -60 + r.nextInt(30));
      };
      case LOG1P -> switch (r.nextInt(8)) {
        case 0 -> r.nextDouble(-0.5, 10.0);
        case 1 -> s * Math.scalb(1.0 + r.nextDouble(), -54 + r.nextInt(26));
        case 2 -> -1.0 + Math.scalb(1.0 + r.nextDouble(), -30 + r.nextInt(10));
        case 3 -> r.nextDouble(0x1p53, 1.0e300);
        case 4 -> nan(r, s);
        case 5 -> Double.POSITIVE_INFINITY;
        case 6 -> s * 0.0;
        default -> Math.scalb(1.0 + r.nextDouble(), -30 + r.nextInt(50));
      };
      case ASIN -> switch (r.nextInt(8)) {
        case 0 -> r.nextDouble(-1.0, 1.0);
        case 1 -> edge(r);
        case 2 -> s * (ASIN_SPLIT + r.nextDouble(-1.0, 1.0) * 0x1p-10);
        case 3 -> s * (0.5 + r.nextDouble(-1.0, 1.0) * 0x1p-10);
        case 4 -> s * r.nextDouble(0.0, TINY_ASIN);
        case 5 -> s * r.nextDouble(Math.nextUp(1.0), 2.0);
        case 6 -> nan(r, s);
        default -> s * Double.POSITIVE_INFINITY;
      };
      case ACOS -> switch (r.nextInt(8)) {
        case 0 -> r.nextDouble(-1.0, 1.0);
        case 1 -> edge(r);
        case 2 -> s * (0.5 + r.nextDouble(-1.0, 1.0) * 0x1p-10);
        case 3 -> s * r.nextDouble(0.0, TINY_ACOS);
        case 4 -> s * r.nextDouble(Math.nextUp(1.0), 2.0);
        case 5 -> nan(r, s);
        case 6 -> s * Double.POSITIVE_INFINITY;
        default -> s * 0.0;
      };
      case ATAN -> switch (r.nextInt(8)) {
        case 0 -> r.nextDouble(-10.0, 10.0);
        case 1 -> s * (ATAN_BOUNDS[r.nextInt(4)] + r.nextDouble(-1.0, 1.0) * 0x1p-10);
        case 2 -> s * Math.pow(10.0, r.nextDouble(-300.0, 300.0));
        case 3 -> s * r.nextDouble(0x1p66, 1.0e300);
        case 4 -> s * r.nextDouble(0.0, TINY_ATAN);
        case 5 -> nan(r, s);
        case 6 -> s * Double.POSITIVE_INFINITY;
        default -> s * 0.0;
      };
      case SIN, COS -> switch (r.nextInt(8)) {
        // The lanes the port blends (tiny, zero) and the lanes it finishes with one Math call
        // (|x| >= 90112, NaN, infinities), and both sides of the window's two edges.
        case 0 -> s * Math.scalb(1.0 + r.nextDouble(), -252 - r.nextInt(70));
        case 1 -> s * r.nextDouble(0.0, Double.MIN_NORMAL);
        case 2 -> s * (SIN_WINDOW_END + r.nextDouble(-1.0, 1.0) * 0x1p-4);
        case 3 -> s * r.nextDouble(SIN_WINDOW_END, 0x1p20);
        case 4 -> s * Math.scalb(1.0 + r.nextDouble(), 20 + r.nextInt(1000));
        case 5 -> nan(r, s);
        case 6 -> s * Double.POSITIVE_INFINITY;
        default -> s * 0.0;
      };
      case SINH, COSH, TANH, POW, HYPOT, ATAN2 ->
          throw new IllegalStateException(fn + " has its own classes");
    };
  }

  /** Exactly {@code +-1}, or one ulp inside it: asin's and acos's rare and edge lanes. */
  private static double edge(SplittableRandom r) {
    return switch (r.nextInt(4)) {
      case 0 -> 1.0;
      case 1 -> -1.0;
      case 2 -> Math.nextDown(1.0);
      default -> Math.nextUp(-1.0);
    };
  }

  /** The ordinary and threshold classes of {@code fn}, in that order. */
  private static Inputs[] ordinaryAndBoundary(Fn fn, SplittableRandom r) {
    return switch (fn) {
      case EXP -> new Inputs[] {
          rows("ordinary x in [-10, 10)", r, g -> g.nextDouble(-10.0, 10.0)),
          rows("x near exp's overflow, underflow and 2^-28 tiny cutoff", r,
              g -> switch (g.nextInt(3)) {
                case 0 -> g.nextDouble(EXP_OVERFLOW - 6.0, EXP_OVERFLOW + 0.2);
                case 1 -> g.nextDouble(EXP_UNDERFLOW - 0.9, EXP_UNDERFLOW + 3.1);
                default -> sign(g) * g.nextDouble(0.0, TINY_EXP);
              })};
      case EXPM1 -> new Inputs[] {
          rows("ordinary x in [-10, 10)", r, g -> g.nextDouble(-10.0, 10.0)),
          rows("x near expm1's 56 ln2 filter and 2^-54 tiny cutoff", r,
              g -> g.nextBoolean()
                  ? sign(g) * g.nextDouble(EXPM1_FILTER, EXPM1_FILTER + 1.0)
                  : sign(g) * g.nextDouble(0.0, TINY_54))};
      case LOG, LOG10 -> new Inputs[] {
          rows("positive x = 10^u, u in [-6, 6)", r, g -> Math.pow(10.0, g.nextDouble(-6, 6))),
          rows("x near 1 and at the subnormal cutoff 2^-1022", r,
              g -> g.nextBoolean() ? 1.0 + g.nextDouble(-1.0, 1.0) * 0x1p-20
                  : Math.scalb(1.0 + g.nextDouble(), -1074 + g.nextInt(52)))};
      case LOG1P -> new Inputs[] {
          rows("ordinary x in [-0.5, 10)", r, g -> g.nextDouble(-0.5, 10.0)),
          rows("x near 0 and just above -1", r,
              g -> g.nextBoolean()
                  ? sign(g) * Math.scalb(1.0 + g.nextDouble(), -54 + g.nextInt(26))
                  : -1.0 + Math.scalb(1.0 + g.nextDouble(), -30 + g.nextInt(10)))};
      case ASIN -> new Inputs[] {
          rows("ordinary x in [-1, 1)", r, g -> g.nextDouble(-1.0, 1.0)),
          rows("x at +-1, one ulp inside, and near the 0.975 split", r,
              g -> switch (g.nextInt(4)) {
                case 0 -> edge(g);
                case 1 -> sign(g) * (ASIN_SPLIT + g.nextDouble(-1.0, 1.0) * 0x1p-10);
                case 2 -> g.nextDouble(-1.0, 1.0);
                default -> sign(g) * g.nextDouble(0.0, TINY_ASIN);
              })};
      case ACOS -> new Inputs[] {
          rows("ordinary x in [-1, 1)", r, g -> g.nextDouble(-1.0, 1.0)),
          rows("x at +-1, one ulp inside, and near the 0.5 split", r,
              g -> switch (g.nextInt(4)) {
                case 0 -> edge(g);
                case 1 -> sign(g) * (0.5 + g.nextDouble(-1.0, 1.0) * 0x1p-10);
                case 2 -> g.nextDouble(-1.0, 1.0);
                default -> sign(g) * g.nextDouble(0.0, TINY_ACOS);
              })};
      case ATAN -> new Inputs[] {
          rows("ordinary x in [-10, 10)", r, g -> g.nextDouble(-10.0, 10.0)),
          rows("x near atan's 7/16, 11/16, 19/16 and 39/16 bounds, and to 10^300", r,
              g -> g.nextBoolean()
                  ? sign(g) * (ATAN_BOUNDS[g.nextInt(4)] + g.nextDouble(-1.0, 1.0) * 0x1p-10)
                  : sign(g) * Math.pow(10.0, g.nextDouble(-300.0, 300.0)))};
      case SIN, COS -> new Inputs[] {
          rows("ordinary x in [-10, 10)", r, g -> g.nextDouble(-10.0, 10.0)),
          rows("window x in [-90112, 90112), every lane the port's main path", r,
              g -> g.nextDouble(-SIN_WINDOW_END, SIN_WINDOW_END))};
      case POW, HYPOT, ATAN2, SINH, COSH, TANH ->
          throw new IllegalStateException(fn + " has its own classes");
    };
  }

  /** The sparse and dense classes over {@code fn}'s own special values. */
  private static List<Inputs> specials(Fn fn, SplittableRandom rnd, Inputs ordinary) {
    double[] sparse = ordinary.xs().clone();
    int count = 0;
    for (int i = 0; i < BUFFER_ROWS; i++) {
      if (rnd.nextInt(SPARSE) == 0) {
        sparse[i] = special(fn, rnd);
        count++;
      }
    }
    require(count > BUFFER_ROWS / SPARSE / 2,
        fn + "'s sparse class drew only " + count + " special rows");
    double[] dense = new double[BUFFER_ROWS];
    for (int i = 0; i < BUFFER_ROWS; i++) {
      dense[i] = special(fn, rnd);
    }
    return List.of(new Inputs("one row in " + SPARSE + " special", sparse),
        new Inputs("every row special", dense));
  }

  /**
   * One special pair for {@code pow}: the nine kinds {@code VarkaPowPortBenchmark} and the 358f5
   * sweeps used - a negative {@code x} with an integer or a fractional {@code y}, a zero or
   * subnormal {@code x}, an infinite or NaN {@code x}, {@code x = 1}, a special {@code y},
   * {@code |y|} above {@code 2^31}, a {@code y*log2(x)} past the overflow or underflow bound, and
   * a subnormal result.
   */
  private static double[] powSpecial(SplittableRandom rnd) {
    double sign = sign(rnd);
    return switch (rnd.nextInt(9)) {
      case 0 -> new double[] {-rnd.nextDouble(1e-6, 1e6), rnd.nextInt(-100, 101)};
      case 1 -> new double[] {-rnd.nextDouble(1e-6, 1e6), rnd.nextInt(-64, 64) + 0.5};
      case 2 -> new double[] {sign * Double.longBitsToDouble(rnd.nextLong(1L << 52)),
          rnd.nextDouble(-10.0, 10.0)};
      case 3 -> {
        boolean nanX = rnd.nextBoolean();
        double x = nanX ? nan(rnd, sign) : sign * Double.POSITIVE_INFINITY;
        double y = nanX && rnd.nextBoolean() ? nan(rnd, -sign) : rnd.nextDouble(-10.0, 10.0);
        yield new double[] {x, y};
      }
      case 4 -> new double[] {1.0, rnd.nextDouble(-10.0, 10.0)};
      case 5 -> new double[] {rnd.nextDouble(1e-6, 1e6),
          new double[] {0.0, -0.0, 1.0, -1.0, 2.0, 0.5}[rnd.nextInt(6)]};
      case 6 -> new double[] {rnd.nextDouble(1e-6, 1e6),
          sign * Math.scalb(1.0 + rnd.nextDouble(), 31 + rnd.nextInt(30))};
      case 7 -> {
        boolean over = rnd.nextBoolean();
        yield new double[] {over ? 2.0 : 0.5,
            over ? rnd.nextDouble(1024.0, 1100.0) : rnd.nextDouble(1075.0, 1200.0)};
      }
      default -> new double[] {2.0, rnd.nextDouble(-1074.0, -1022.0)};
    };
  }

  /** pow's four pair classes, as {@code VarkaPowPortBenchmark} draws them. */
  private static List<Inputs> powInputs(SplittableRandom rnd) {
    double[] ox = new double[BUFFER_ROWS];
    double[] oy = new double[BUFFER_ROWS];
    double[] sx = new double[BUFFER_ROWS];
    double[] sy = new double[BUFFER_ROWS];
    double[] dx = new double[BUFFER_ROWS];
    double[] dy = new double[BUFFER_ROWS];
    double[] nx = new double[BUFFER_ROWS];
    double[] three = new double[BUFFER_ROWS];
    int specials = 0;
    for (int i = 0; i < BUFFER_ROWS; i++) {
      ox[i] = Math.pow(10.0, rnd.nextDouble(-6.0, 6.0));
      oy[i] = rnd.nextDouble(-10.0, 10.0);
      if (rnd.nextInt(SPARSE) == 0) {
        double[] pair = powSpecial(rnd);
        sx[i] = pair[0];
        sy[i] = pair[1];
        specials++;
      } else {
        sx[i] = ox[i];
        sy[i] = oy[i];
      }
      double[] dense = powSpecial(rnd);
      dx[i] = dense[0];
      dy[i] = dense[1];
      // Half the lanes have negative x, which exercises e_pow.c's L19 guard.
      nx[i] = rnd.nextDouble(-10.0, 10.0);
      three[i] = 3.0;
    }
    require(specials > BUFFER_ROWS / SPARSE / 2,
        "pow's sparse class drew only " + specials + " special pairs");
    return List.of(
        new Inputs("ordinary, x = 10^u, u in [-6, 6), y in [-10, 10)", ox, oy),
        new Inputs("one pair in " + SPARSE + " special", sx, sy),
        new Inputs("every pair special", dx, dy),
        new Inputs("x in [-10, 10), y = 3 (half negative)", nx, three));
  }

  /**
   * One special pair for {@code hypot}: the kinds the C's returns and scalings read - a zero, an
   * infinity beside a finite value or a NaN, a NaN of several payloads, a subnormal beside an
   * ordinary value, a pair above {@code 2^500} and one below {@code 2^-500}, and a ratio past
   * {@code 2^60}.
   */
  private static double[] hypotSpecial(SplittableRandom rnd) {
    double sign = sign(rnd);
    return switch (rnd.nextInt(8)) {
      case 0 -> new double[] {sign * 0.0, sign(rnd) * rnd.nextDouble(0.0, 10.0)};
      case 1 -> new double[] {sign * Double.POSITIVE_INFINITY,
          rnd.nextBoolean() ? nan(rnd, sign(rnd)) : rnd.nextDouble(-10.0, 10.0)};
      case 2 -> new double[] {rnd.nextDouble(-10.0, 10.0), nan(rnd, sign)};
      case 3 -> new double[] {sign * Double.longBitsToDouble(rnd.nextLong(1L << 52)),
          sign(rnd) * rnd.nextDouble(1.0, 10.0)};
      case 4 -> {
        int e = rnd.nextInt(500, 1020);
        yield new double[] {sign * Math.scalb(1.0 + rnd.nextDouble(), e),
            sign(rnd) * Math.scalb(1.0 + rnd.nextDouble(), e - rnd.nextInt(0, 4))};
      }
      case 5 -> {
        int e = rnd.nextInt(-1020, -500);
        yield new double[] {sign * Math.scalb(1.0 + rnd.nextDouble(), e),
            sign(rnd) * Math.scalb(1.0 + rnd.nextDouble(), e - rnd.nextInt(0, 4))};
      }
      case 6 -> {
        int e = rnd.nextInt(-100, 100);
        yield new double[] {sign * Math.scalb(1.0 + rnd.nextDouble(), e),
            sign(rnd) * Math.scalb(1.0 + rnd.nextDouble(), e - rnd.nextInt(61, 100))};
      }
      default -> new double[] {sign * Double.POSITIVE_INFINITY, sign(rnd) * 1.0};
    };
  }

  /**
   * hypot's four pair classes: an ordinary one, two operands within three binades of each other
   * over {@code 2^-20} to {@code 2^20}; a threshold one at line 63's ratio of {@code 2^60}, the
   * scalings at {@code 2^500} and {@code 2^-500} and the subnormal bound; one pair in
   * {@link #SPARSE} special; and every pair special.
   */
  private static List<Inputs> hypotInputs(SplittableRandom rnd) {
    double[] ox = new double[BUFFER_ROWS];
    double[] oy = new double[BUFFER_ROWS];
    double[] tx = new double[BUFFER_ROWS];
    double[] ty = new double[BUFFER_ROWS];
    double[] sx = new double[BUFFER_ROWS];
    double[] sy = new double[BUFFER_ROWS];
    double[] dx = new double[BUFFER_ROWS];
    double[] dy = new double[BUFFER_ROWS];
    int specials = 0;
    for (int i = 0; i < BUFFER_ROWS; i++) {
      int e = rnd.nextInt(-20, 20);
      ox[i] = sign(rnd) * Math.scalb(1.0 + rnd.nextDouble(), e);
      oy[i] = sign(rnd) * Math.scalb(1.0 + rnd.nextDouble(), e + rnd.nextInt(-3, 4));
      int kind = rnd.nextInt(4);
      int te = kind == 0 ? 500 : kind == 1 ? -500 : kind == 2 ? 0 : -1022;
      tx[i] = sign(rnd) * Math.scalb(1.0 + rnd.nextDouble(), te + rnd.nextInt(-2, 3));
      ty[i] = sign(rnd) * Math.scalb(1.0 + rnd.nextDouble(),
          kind == 2 ? -rnd.nextInt(58, 64) : te + rnd.nextInt(-3, 2));
      if (rnd.nextInt(SPARSE) == 0) {
        double[] pair = hypotSpecial(rnd);
        sx[i] = pair[0];
        sy[i] = pair[1];
        specials++;
      } else {
        sx[i] = ox[i];
        sy[i] = oy[i];
      }
      double[] dense = hypotSpecial(rnd);
      dx[i] = dense[0];
      dy[i] = dense[1];
    }
    require(specials > BUFFER_ROWS / SPARSE / 2,
        "hypot's sparse class drew only " + specials + " special pairs");
    return List.of(
        new Inputs("ordinary, |x| in 2^[-20, 20) and |y| within three binades", ox, oy),
        new Inputs("near the ratio 2^60, the scalings at 2^500 and 2^-500 and the subnormals",
            tx, ty),
        new Inputs("one pair in " + SPARSE + " special", sx, sy),
        new Inputs("every pair special", dx, dy));
  }

  /**
   * One special pair for {@code atan2}, {@code y} first: the eight kinds of {@code e_atan2.c}'s
   * branches - a zero {@code y} over either sign of {@code x}, a zero {@code x}, {@code x = 1},
   * an infinite operand, both infinite, a NaN operand or two, a subnormal operand, and a ratio
   * past {@code 2^60} either way. No operand is {@code -0.0}: Spark adds {@code 0.0} to each
   * before the call, which turns it into {@code +0.0}, and the library and {@code StrictMath}
   * arms read the bare columns.
   */
  private static double[] atan2Special(SplittableRandom rnd) {
    double sy = sign(rnd);
    double sx = sign(rnd);
    return switch (rnd.nextInt(8)) {
      case 0 -> new double[] {0.0, sx * rnd.nextDouble(1e-6, 1e6)};
      case 1 -> new double[] {sy * rnd.nextDouble(1e-6, 1e6), 0.0};
      case 2 -> new double[] {sy * rnd.nextDouble(1e-6, 1e6), 1.0};
      case 3 -> rnd.nextBoolean()
          ? new double[] {sy * Double.POSITIVE_INFINITY, sx * rnd.nextDouble(1e-6, 1e6)}
          : new double[] {sy * rnd.nextDouble(1e-6, 1e6), sx * Double.POSITIVE_INFINITY};
      case 4 -> new double[] {sy * Double.POSITIVE_INFINITY, sx * Double.POSITIVE_INFINITY};
      case 5 -> {
        boolean both = rnd.nextBoolean();
        yield new double[] {nan(rnd, sy), both ? nan(rnd, sx) : sx * rnd.nextDouble(1e-6, 1e6)};
      }
      case 6 -> rnd.nextBoolean()
          ? new double[] {sy * Double.longBitsToDouble(1 + rnd.nextLong(1L << 52)),
              sx * rnd.nextDouble(1e-6, 1e6)}
          : new double[] {sy * rnd.nextDouble(1e-6, 1e6),
              sx * Double.longBitsToDouble(1 + rnd.nextLong(1L << 52))};
      default -> {
        double big = Math.scalb(1.0 + rnd.nextDouble(), 58 + rnd.nextInt(6));
        yield rnd.nextBoolean() ? new double[] {sy * big * 3.0, sx * 3.0}
            : new double[] {sy * 3.0, sx * big * 3.0};
      }
    };
  }

  /** atan2's four classes, {@code y} the first column and {@code x} the second. */
  private static List<Inputs> atan2Inputs(SplittableRandom rnd) {
    double[] oy = new double[BUFFER_ROWS];
    double[] ox = new double[BUFFER_ROWS];
    double[] by = new double[BUFFER_ROWS];
    double[] bx = new double[BUFFER_ROWS];
    double[] sy = new double[BUFFER_ROWS];
    double[] sx = new double[BUFFER_ROWS];
    double[] dy = new double[BUFFER_ROWS];
    double[] dx = new double[BUFFER_ROWS];
    for (int i = 0; i < BUFFER_ROWS; i++) {
      oy[i] = rnd.nextDouble(-4.0, 4.0);
      ox[i] = rnd.nextDouble(-4.0, 4.0);
      // The ratio classes of the quadrants and of the 2^60 shortcuts: |y| = |x|, |y/x| and
      // |x/y| from 2^-62 to 2^62, with every sign pair.
      double mag = Math.scalb(1.0 + rnd.nextDouble(), rnd.nextInt(-62, 63));
      boolean swap = rnd.nextBoolean();
      by[i] = sign(rnd) * (swap ? mag : 1.0 + rnd.nextDouble());
      bx[i] = sign(rnd) * (swap ? 1.0 + rnd.nextDouble() : mag);
      if (rnd.nextInt(SPARSE) == 0) {
        double[] pair = atan2Special(rnd);
        sy[i] = pair[0];
        sx[i] = pair[1];
      } else {
        sy[i] = oy[i];
        sx[i] = ox[i];
      }
      double[] dense = atan2Special(rnd);
      dy[i] = dense[0];
      dx[i] = dense[1];
    }
    return List.of(
        new Inputs("ordinary, y and x in [-4, 4)", oy, ox),
        new Inputs("y/x from 2^-62 to 2^62, all four quadrants", by, bx),
        new Inputs("one pair in " + SPARSE + " special", sy, sx),
        new Inputs("every pair special", dy, dx));
  }

  /**
   * The classes of {@code fn}: the hyperbolic functions keep the three the committed table
   * measured, then the narrow class of VARKA-770; every other function gets its ordinary and
   * threshold classes, then the sparse and dense classes over its own special values.
   */
  static List<Inputs> inputs(Fn fn) {
    if (fn == Fn.SINH || fn == Fn.COSH || fn == Fn.TANH) {
      var classes = new ArrayList<>(inputs());
      classes.add(narrow());
      return classes;
    }
    var rnd = new SplittableRandom(0x764L + fn.seed());
    if (fn == Fn.POW) {
      return powInputs(rnd);
    }
    if (fn == Fn.ATAN2) {
      return atan2Inputs(rnd);
    }
    if (fn == Fn.HYPOT) {
      return hypotInputs(rnd);
    }
    Inputs[] pair = ordinaryAndBoundary(fn, rnd);
    List<Inputs> mixed = specials(fn, rnd, pair[0]);
    return List.of(pair[0], pair[1], mixed.get(0), mixed.get(1));
  }

  // ---------------------------------------------------------------------------------------
  // The arms
  // ---------------------------------------------------------------------------------------

  /**
   * The buffers of one class: the one or two input columns and each arm's output. The vector
   * arms write off the heap; the stock Spark projection writes to a Java array, its own output
   * form.
   */
  private record Buffers(MemorySegment in, MemorySegment inY, double[] spark, UnsafeRow row,
      MemorySegment strict, MemorySegment library, MemorySegment call, MemorySegment callValidity,
      MemorySegment port, MemorySegment portValidity, MemorySegment shape,
      MemorySegment shapeValidity, MemorySegment emitted, MemorySegment emittedValidity) {

    static Buffers of(Arena arena) {
      long bytes = BUFFER_ROWS * 8L;
      long validity = BUFFER_ROWS / 8 + 8;
      // The Spark arm's input row: an eight-byte bit set and two eight-byte DOUBLEs, so pow's
      // two-column projection and every one-column projection share it. A bare
      // UnsafeRow(numFields) has no backing buffer and faults on its first write.
      UnsafeRow row = UnsafeRow.createFromByteArray(32, 2);
      // A word-writing kernel owns the whole last word of its validity.
      return new Buffers(arena.allocate(bytes, 64), arena.allocate(bytes, 64),
          new double[BUFFER_ROWS], row, arena.allocate(bytes, 64), arena.allocate(bytes, 64),
          arena.allocate(bytes, 64), arena.allocate(validity, 64), arena.allocate(bytes, 64),
          arena.allocate(validity, 64), arena.allocate(bytes, 64), arena.allocate(validity, 64),
          arena.allocate(bytes, 64), arena.allocate(validity, 64));
    }

    void fill(Inputs in) {
      for (int i = 0; i < BUFFER_ROWS; i++) {
        long at = i * 8L;
        this.in.set(ValueLayout.JAVA_DOUBLE, at, in.xs()[i]);
        inY.set(ValueLayout.JAVA_DOUBLE, at, in.binary() ? in.ys()[i] : 0.0);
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

  /** The stock Spark projection of {@code fn} over its one or two DOUBLE columns. */
  private static UnsafeProjection sparkProjection(Fn fn) {
    Attribute x = VarkaSqlResolve.column("x", DataTypes.DoubleType);
    if (fn == Fn.POW || fn == Fn.HYPOT) {
      Attribute y = VarkaSqlResolve.column("y", DataTypes.DoubleType);
      Expression binary = fn == Fn.POW ? new Pow(x, y) : new Hypot(x, y);
      return UnsafeProjection.create(seq(List.of(binary)), seq(List.of(x, y)));
    }
    if (fn == Fn.ATAN2) {
      // The first column is y, the second x: the projection reads atan2(y, x).
      Attribute y = VarkaSqlResolve.column("y", DataTypes.DoubleType);
      Attribute xx = VarkaSqlResolve.column("x", DataTypes.DoubleType);
      return UnsafeProjection.create(seq(List.of(new Atan2(y, xx))), seq(List.of(y, xx)));
    }
    Expression tree = switch (fn) {
      case EXP -> new Exp(x);
      case EXPM1 -> new Expm1(x);
      case LOG -> new Log(x);
      case LOG10 -> new Log10(x);
      case LOG1P -> new Log1p(x);
      case SIN -> new Sin(x);
      case COS -> new Cos(x);
      case SINH -> new Sinh(x);
      case COSH -> new Cosh(x);
      case TANH -> new Tanh(x);
      case ASIN -> new Asin(x);
      case ACOS -> new Acos(x);
      case ATAN -> new Atan(x);
      case POW, HYPOT, ATAN2 -> throw new IllegalStateException(fn + " is built above");
    };
    return UnsafeProjection.create(seq(List.of(tree)), seq(List.of(x)));
  }

  /**
   * Spark's generated projection over the buffer's values, one row at a time. The input row is
   * an {@link UnsafeRow} reused across rows, so the baseline pays neither a boxed
   * {@code Double} a row nor a row object a pass: it times the projection, which is what the
   * other arms time.
   */
  private static void sparkDrive(UnsafeProjection projection, UnsafeRow row, Inputs in,
      double[] out) {
    if (!in.binary()) {
      for (int i = 0; i < BUFFER_ROWS; i++) {
        row.setDouble(0, in.xs()[i]);
        out[i] = projection.apply(row).getDouble(0);
      }
    } else {
      for (int i = 0; i < BUFFER_ROWS; i++) {
        row.setDouble(0, in.xs()[i]);
        row.setDouble(1, in.ys()[i]);
        out[i] = projection.apply(row).getDouble(0);
      }
    }
  }

  /** The node a function's per-lane call names. */
  private static MathFn mathFn(Fn fn) {
    return switch (fn) {
      case EXP -> MathFn.EXP;
      case EXPM1 -> MathFn.EXPM1;
      case LOG -> MathFn.LOG;
      case LOG10 -> MathFn.LOG10;
      case LOG1P -> MathFn.LOG1P;
      case POW -> MathFn.POW;
      case HYPOT -> throw new IllegalStateException("hypot has no per-lane call");
      case SIN -> MathFn.SIN;
      case COS -> MathFn.COS;
      case SINH -> MathFn.SINH;
      case COSH -> MathFn.COSH;
      case TANH -> MathFn.TANH;
      case ASIN -> MathFn.ASIN;
      case ACOS -> MathFn.ACOS;
      case ATAN -> MathFn.ATAN;
      case ATAN2 -> MathFn.ATAN2;
    };
  }

  /**
   * The line that says the compiler would keep the per-lane call for {@code fn} at
   * {@code lanes} doubles a vector on this host, so the port arm measures the port's own cost
   * rather than a form any flag selects; empty when the compiler would select the port. The two
   * gates are the compiler's own ({@code VARKA-357.md} 12.3.4 items 2 and 3): the port's bits on
   * this JDK and arch, and x86's two-lane mask fallback. The five exp and log ports have no emit
   * flag in this checkout, so their line says the row measures the port's own cost; {@code pow}
   * has its flag and it is off by part 358f5's decision.
   */
  private static String portDecline(Fn fn, int lanes) {
    String name = fn.lower();
    if (fn == Fn.EXP || fn == Fn.EXPM1 || fn == Fn.LOG || fn == Fn.LOG10 || fn == Fn.LOG1P) {
      return name + "(form): arm 4 is the port VarkaMathPort emits for " + name
          + "; no emit flag selects it in this checkout, so its row measures the port's own cost";
    }
    if (fn == Fn.HYPOT) {
      String line = "hypot(form): there is no arm 3, since hypot has no per-lane call and fuses "
          + "only as its port: arm 1, the row path, is the baseline, and arm 4 is "
          + "VarkaMathPort.hypot, behind mathPortHypot, off by default until this table decides "
          + "it (row 751)";
      if (!VarkaMathPort.hypotAnswersSparksCall()) {
        return line + "; the port is not Spark's bits on JDK " + Runtime.version().feature()
            + ", so the compiler declines it here and the row measures the port's own cost";
      }
      if (lanes <= 2 && VarkaHostIsa.isX86(System.getProperty("os.arch"))) {
        return line + "; x86 at " + lanes + " doubles a vector runs every 64-bit mask as the "
            + "Vector API's Java fallback, so the compiler declines the port here and the row "
            + "measures the port's own cost (VARKA-357.md 12.3.4 item 3)";
      }
      return line;
    }
    if (fn == Fn.POW) {
      return "pow(form): arm 4 is VarkaMathPort.pow; mathPortPow is off by default by part "
          + "358f5's decision, so its row measures the port's own cost";
    }
    if (fn.intel()) {
      String line = name + "(form): arm 4 is VarkaMathPort." + name + ", Intel's algorithm "
          + "(VARKA-774) as its shape-dispatched form (the compiler's under mathPortDispatch), "
          + "behind mathPort" + Character.toUpperCase(name.charAt(0))
          + name.substring(1) + ", off by default until row 774d decides it; the oracle is "
          + "Math." + name + ", which is Intel's stub on an x86 JDK 25 and the port is built "
          + "only there";
      if (!VarkaMathPort.answersSparksCall(mathFn(fn))) {
        return line + "; the port is not Spark's bits on JDK " + Runtime.version().feature()
            + " " + System.getProperty("os.arch") + ", so the compiler keeps the call and the row "
            + "measures the port's own cost";
      }
      if (lanes <= 2 && VarkaHostIsa.isX86(System.getProperty("os.arch"))) {
        return line + "; x86 at " + lanes + " doubles a vector runs every 64-bit mask as the "
            + "Vector API's Java fallback, so the compiler keeps the call and the row measures "
            + "the port's own cost (VARKA-357.md 12.3.4 item 3)";
      }
      return line;
    }
    if (fn == Fn.ATAN2) {
      return "atan2(form): arm 4 is VarkaMathPort.atan2 over y + 0.0 and x + 0.0, as the "
          + "compiler builds it under mathPortAtan2, which is on by default by row 750's "
          + "decision; arm 3 is the same sums under MathBinary(ATAN2)";
    }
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

  /** {@code StrictMath.<fn>} over the column, the reference the port group is held to. */
  private static void strict(Fn fn, Buffers b) {
    if (fn == Fn.ATAN2) {
      // No input is -0.0, so the sums Spark adds change nothing and StrictMath reads the columns.
      for (int i = 0; i < BUFFER_ROWS; i++) {
        long at = i * 8L;
        b.strict().set(ValueLayout.JAVA_DOUBLE, at,
            StrictMath.atan2(b.in().get(ValueLayout.JAVA_DOUBLE, at),
                b.inY().get(ValueLayout.JAVA_DOUBLE, at)));
      }
      return;
    }
    if (fn == Fn.POW || fn == Fn.HYPOT) {
      for (int i = 0; i < BUFFER_ROWS; i++) {
        long at = i * 8L;
        double x = b.in().get(ValueLayout.JAVA_DOUBLE, at);
        double y = b.inY().get(ValueLayout.JAVA_DOUBLE, at);
        b.strict().set(ValueLayout.JAVA_DOUBLE, at,
            fn == Fn.POW ? StrictMath.pow(x, y) : StrictMath.hypot(x, y));
      }
      return;
    }
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      b.strict().set(ValueLayout.JAVA_DOUBLE, at,
          strictUnary(fn, b.in().get(ValueLayout.JAVA_DOUBLE, at)));
    }
  }

  /** The one-argument {@code StrictMath} call of {@code fn}; the reference, never timed. */
  private static double strictUnary(Fn fn, double x) {
    return switch (fn) {
      case EXP -> StrictMath.exp(x);
      case EXPM1 -> StrictMath.expm1(x);
      case LOG -> StrictMath.log(x);
      case LOG10 -> StrictMath.log10(x);
      case LOG1P -> StrictMath.log1p(x);
      // Math, not StrictMath: on x86 JDK 25 Math.sin and Math.cos are Intel's stubs, which
      // are not fdlibm, and the port is held to them (VARKA-774).
      case SIN -> Math.sin(x);
      case COS -> Math.cos(x);
      case SINH -> StrictMath.sinh(x);
      case COSH -> StrictMath.cosh(x);
      case TANH -> StrictMath.tanh(x);
      case ASIN -> StrictMath.asin(x);
      case ACOS -> StrictMath.acos(x);
      case ATAN -> StrictMath.atan(x);
      case POW, HYPOT, ATAN2 -> throw new IllegalStateException(fn + " is computed above");
    };
  }

  /*
   * One library loop per function, each with a direct call, so each loop has its own profile
   * and C2 inlines the call into it. A call left out of line would box the library's vectors, as
   * the allocation notes would show. The switch above the loops is one branch a pass.
   */

  private static void libraryExp(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.exp(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryExpm1(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.expm1(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryLog(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.log(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryLog10(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.log10(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryLog1p(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.log1p(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryPow(MemorySegment inX, MemorySegment inY, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.pow(DoubleVector.fromMemorySegment(SPECIES, inX, at, ORDER),
          DoubleVector.fromMemorySegment(SPECIES, inY, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryHypot(MemorySegment inX, MemorySegment inY, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.hypot(DoubleVector.fromMemorySegment(SPECIES, inX, at, ORDER),
          DoubleVector.fromMemorySegment(SPECIES, inY, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryAtan2(MemorySegment inY, MemorySegment inX, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.atan2(DoubleVector.fromMemorySegment(SPECIES, inY, at, ORDER),
          DoubleVector.fromMemorySegment(SPECIES, inX, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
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

  private static void libraryAsin(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.asin(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryAcos(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.acos(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void libraryAtan(MemorySegment in, MemorySegment out) {
    for (int i = 0; i < BUFFER_ROWS; i += SPECIES.length()) {
      long at = i * 8L;
      VFdlibm.atan(DoubleVector.fromMemorySegment(SPECIES, in, at, ORDER))
          .intoMemorySegment(out, at, ORDER);
    }
  }

  private static void library(Fn fn, Buffers b) {
    switch (fn) {
      case EXP -> libraryExp(b.in(), b.library());
      case EXPM1 -> libraryExpm1(b.in(), b.library());
      case LOG -> libraryLog(b.in(), b.library());
      case LOG10 -> libraryLog10(b.in(), b.library());
      case LOG1P -> libraryLog1p(b.in(), b.library());
      case POW -> libraryPow(b.in(), b.inY(), b.library());
      case HYPOT -> libraryHypot(b.in(), b.inY(), b.library());
      case SINH -> librarySinh(b.in(), b.library());
      case COSH -> libraryCosh(b.in(), b.library());
      case TANH -> libraryTanh(b.in(), b.library());
      case ASIN -> libraryAsin(b.in(), b.library());
      case ACOS -> libraryAcos(b.in(), b.library());
      case ATAN -> libraryAtan(b.in(), b.library());
      case ATAN2 -> libraryAtan2(b.in(), b.inY(), b.library());
      case SIN, COS -> { } // no library arm: IntelSinCos is not wired in here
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
      default -> throw new IllegalStateException(fn + " has no shape-dispatched arm");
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
        default -> throw new IllegalStateException(fn + " has no shape-dispatched arm");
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
            default -> throw new IllegalStateException(fn + " has no shape-dispatched arm");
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
    private final boolean binary;
    private final MemorySegment in;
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

    KernelDrive(Kernel k, Buffers b) {
      this.kernel = k.kernel();
      this.lits = k.lits();
      this.binary = k.fn().binary();
      this.in = b.in();
      this.inY = b.inY();
      this.out = k.dispatched() ? b.emitted() : k.inline() ? b.port() : b.call();
      this.validity = k.dispatched() ? b.emittedValidity()
          : k.inline() ? b.portValidity() : b.callValidity();
      this.scratch = VarkaEmitterTestSupport.scratch(kernel, CHUNK);
    }

    int drive() {
      int status = 0;
      for (int off = 0; off < BUFFER_ROWS; off += CHUNK) {
        src[0] = in.address() + off * 8L;
        if (binary) {
          src[1] = inY.address() + off * 8L;
        }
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

  /**
   * Emits and loads {@code fn}'s kernel, the port inline or the per-lane call; the call of
   * {@code hypot}, which has none, is not asked for.
   */
  private Kernel kernel(Fn fn, boolean inline, VarkaGeneratedClassLoader loader) {
    require(inline || fn.hasCall(), fn.lower() + " has no per-lane call kernel");
    var table = new VarkaMathPort.Table();
    var x = new ColumnRef(0, LaneType.DOUBLE);
    var y = new ColumnRef(1, LaneType.DOUBLE);
    VarkaVectorIR root;
    // atan2's operands are the first and second columns plus 0.0 (y and x), as the compiler
    // builds Spark's Math.atan2(y + 0.0, x + 0.0). Only atan2 takes the zero slot, so every other
    // function's literal table is what it was.
    VarkaVectorIR yPlus = null;
    VarkaVectorIR xPlus = null;
    if (fn == Fn.ATAN2) {
      var zero = table.slot(0L, LaneType.DOUBLE);
      yPlus = new IntArith(IntOp.ADD, Overflow.WRAP, x, zero); // column 0 is atan2's y
      xPlus = new IntArith(IntOp.ADD, Overflow.WRAP, y, zero); // column 1 is atan2's x
    }
    if (inline) {
      var port = new VarkaMathPort(table);
      root = switch (fn) {
        case EXP -> port.exp(x);
        case EXPM1 -> port.expm1(x);
        case LOG -> port.log(x);
        case LOG10 -> port.log10(x);
        case LOG1P -> port.log1p(x);
        case POW -> port.pow(x, y);
        case HYPOT -> port.hypot(x, y);
        case SIN -> BLENDED_SIN_COS ? port.sin(x) : port.sinCosDispatched(MathFn.SIN, x);
        case COS -> BLENDED_SIN_COS ? port.cos(x) : port.sinCosDispatched(MathFn.COS, x);
        case SINH -> port.sinh(x);
        case COSH -> port.cosh(x);
        case TANH -> port.tanh(x);
        case ASIN -> port.asin(x);
        case ACOS -> port.acos(x);
        case ATAN -> port.atan(x);
        case ATAN2 -> port.atan2(yPlus, xPlus);
      };
    } else {
      root = fn == Fn.ATAN2 ? new MathBinary(MathFn.ATAN2, yPlus, xPlus)
          : fn.binary() ? new MathBinary(MathFn.POW, x, y) : new MathUnary(mathFn(fn), x);
    }
    long[] lits = table.values();
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaHyperbolicBench" + id;
    byte[] bytes = VarkaLoopEmitter.emit(name, List.of(root), fn.binary() ? 2 : 1, lits.length,
        null, null, sessionOptions().withStripCalls(false));
    return new Kernel(fn, inline, false, defineKernel(loader, name, bytes), lits, bytes);
  }

  /**
   * The shape-dispatched port of {@code fn} as the compiler builds it under
   * {@code mathPortDispatch}: {@code sinh}'s {@link VarkaMathPort#sinhDispatched} (VARKA-760),
   * {@code exp}'s {@link VarkaMathPort#expDispatched} (VARKA-358g) or
   * {@code atan2}'s {@link VarkaMathPort#atan2Dispatched} over {@code y + 0.0} and
   * {@code x + 0.0} (VARKA-784e), emitted by {@link VarkaLoopEmitter} under the defaults with the
   * option on, so the call over the flagged lanes is the finish the compiler writes and the
   * kernel is the one a query would run. All are emitted at the level a session on
   * this host resolves ({@link #sessionOptions()}).
   */
  private Kernel dispatchedKernel(Fn fn, VarkaGeneratedClassLoader loader) {
    var table = new VarkaMathPort.Table();
    var x = new ColumnRef(0, LaneType.DOUBLE);
    var y = new ColumnRef(1, LaneType.DOUBLE);
    VarkaVectorIR root;
    var options = sessionOptions().withMathPortDispatch(true);
    if (fn == Fn.ATAN2) {
      // As kernel(): column 0 is atan2's y, column 1 its x, each plus 0.0.
      var zero = table.slot(0L, LaneType.DOUBLE);
      root = new VarkaMathPort(table).atan2Dispatched(
          new IntArith(IntOp.ADD, Overflow.WRAP, x, zero),
          new IntArith(IntOp.ADD, Overflow.WRAP, y, zero));
    } else if (fn == Fn.EXP) {
      root = new VarkaMathPort(table).expDispatched(x);
    } else {
      require(fn == Fn.SINH, fn.lower() + " has no emitted dispatched form");
      root = new VarkaMathPort(table).sinhDispatched(x);
    }
    long[] lits = table.values();
    int id = nextId++;
    claimCaseId(id);
    String name = "org.apache.spark.sql.varka.execution.VarkaHyperbolicBench" + id;
    byte[] bytes = VarkaLoopEmitter.emit(name, List.of(root), fn.binary() ? 2 : 1, lits.length,
        null, null, options);
    return new Kernel(fn, true, true, defineKernel(loader, name, bytes), lits, bytes);
  }

  /**
   * Why the compiler would not build {@code fn}'s dispatched form on this host, or empty where it
   * would: the gate of {@code VarkaMathCompiler.dispatches} (sinh, exp) or
   * {@code dispatchesAtan2} and {@code portAllowed}, read from the host instead of a session's
   * options.
   */
  private static String dispatchDecline(Fn fn, int lanes) {
    MathFn mathFn = fn == Fn.ATAN2 ? MathFn.ATAN2 : fn == Fn.EXP ? MathFn.EXP : MathFn.SINH;
    String call = (fn == Fn.EXP ? "StrictMath." : "Math.") + fn.lower();
    if (!VarkaMathPort.answersSparksCall(mathFn)) {
      return "the port is not Spark's bits on JDK " + Runtime.version().feature();
    }
    if (lanes <= 2 && VarkaHostIsa.isX86(System.getProperty("os.arch"))) {
      return "x86 at " + lanes + " doubles a vector runs every 64-bit mask as the Vector API's "
          + "Java fallback, so the compiler keeps " + call;
    }
    return "";
  }

  /**
   * The emit options a session on this host resolves: {@code DEFAULTS} at the level this JVM's
   * feature list gives, 2 where x86 lacks AVX512DQ (the EPYC 7763), 3 where it has it. The
   * unknown level of bare {@code DEFAULTS} is not what a session runs: it keeps the port's
   * reduction a {@code D2L}, which boxes on the 7763.
   */
  private static VarkaEmitOptions sessionOptions() {
    var host = VarkaHostIsa.host();
    if (host.conversionsFallBack()) {
      return VarkaEmitOptions.DEFAULTS.withUseAVX(2);
    }
    return host.conversionsAreInstructions() && host.x86()
        ? VarkaEmitOptions.DEFAULTS.withUseAVX(3) : VarkaEmitOptions.DEFAULTS;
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
   * when it settled, the port kernel), and holds arm 5 to arm 4 where the function has one. An
   * unsettled port is not compared: it is the arm the caller leaves out, and holding code C2
   * never compiled to {@code StrictMath} is the false failure VARKA-716 warns of.
   */
  private static int checkBits(Fn fn, UnsafeProjection projection, Buffers b,
      @Nullable KernelDrive call,
      KernelDrive port, ShapeDrive shape, boolean portSettled, @Nullable KernelDrive emitted,
      Inputs inputs) {
    b.fill(inputs);
    b.call().fill((byte) 0x5A);
    b.port().fill((byte) 0x5A);
    b.shape().fill((byte) 0x5A);
    b.emitted().fill((byte) 0x5A);
    b.emittedValidity().fill((byte) 0);
    b.callValidity().fill((byte) 0);
    b.portValidity().fill((byte) 0);
    b.shapeValidity().fill((byte) 0);
    sparkDrive(projection, b.row(), inputs, b.spark());
    strict(fn, b);
    library(fn, b);
    if (call != null) {
      call.driveChecked();
    }
    if (portSettled) {
      port.driveChecked();
      if (shape != null) {
        shape.driveChecked();
      }
    }
    if (emitted != null) {
      emitted.driveChecked();
    }
    String name = fn.lower();
    int groupsDiffer = 0;
    for (int i = 0; i < BUFFER_ROWS; i++) {
      long at = i * 8L;
      long spark = Double.doubleToRawLongBits(b.spark()[i]);
      // A function with no per-lane call (hypot) has no arm 3: its baseline, Spark's row path,
      // is held to StrictMath instead, so the speedup is not read against another function.
      long perLane = call == null ? spark : b.call().get(ValueLayout.JAVA_LONG, at);
      long strict = b.strict().get(ValueLayout.JAVA_LONG, at);
      long lib = b.library().get(ValueLayout.JAVA_LONG, at);
      boolean portOk = true;
      boolean shapeOk = true;
      String portPart = " (the port arm did not settle, so it is not compared)";
      if (portSettled) {
        long ported = b.port().get(ValueLayout.JAVA_LONG, at);
        // sin and cos are Intel's bits only where the compiler would take the port (an x86 JDK
        // 25 whose probe agreed): elsewhere the arm times the port's own cost and is not held.
        portOk = fn.intel() && !VarkaMathPort.answersSparksCall(mathFn(fn))
            ? port.valid(i) : same(fn, inputs, i, strict, ported) && port.valid(i);
        portPart = String.format(Locale.ROOT, "; 0x%016x (valid %b) by the port kernel", ported,
            port.valid(i));
        if (shape != null) {
          long shaped = b.shape().get(ValueLayout.JAVA_LONG, at);
          shapeOk = shaped == ported;
          portPart = String.format(Locale.ROOT, "; 0x%016x (valid %b) by the port kernel, "
              + "0x%016x by arm 5's shape-dispatched port", ported, port.valid(i), shaped);
        }
      }
      if (emitted != null) {
        long dispatched = b.emitted().get(ValueLayout.JAVA_LONG, at);
        shapeOk &= same(fn, inputs, i, strict, dispatched) && emitted.valid(i);
        portPart += String.format(Locale.ROOT, "; 0x%016x (valid %b) by the emitted dispatched "
            + "port", dispatched, emitted.valid(i));
      }
      boolean callOk = call == null
          ? same(fn, inputs, i, strict, spark)
          : same(fn, inputs, i, spark, perLane) && call.valid(i);
      boolean libOk = !fn.hasLibrary() || same(fn, inputs, i, strict, lib);
      if (!callOk || !libOk || !portOk || !shapeOk) {
        String args = fn.binary() ? inputs.xs()[i] + ", " + inputs.ys()[i]
            : "" + inputs.xs()[i];
        throw requirementFailed(String.format(Locale.ROOT,
            "%s, %s, row %d: %s(%s) is 0x%016x by vanilla Spark and 0x%016x (valid %b) by the "
                + "per-lane call kernel (none for hypot); 0x%016x by StrictMath, 0x%016x by "
                + "vfdlibm%s", name,
            inputs.label(), i, name, args, spark, perLane, call != null && call.valid(i), strict,
            lib,
            portPart));
      }
      groupsDiffer += same(fn, inputs, i, strict, spark) ? 0 : 1;
    }
    return groupsDiffer;
  }

  /** pow's call node and its two columns: the tree {@link VarkaSameAnswer} reads a NaN lane on. */
  private static final ColumnRef POW_X = new ColumnRef(0, LaneType.DOUBLE);
  private static final ColumnRef POW_Y = new ColumnRef(1, LaneType.DOUBLE);
  private static final VarkaVectorIR POW_CALL = new MathBinary(MathFn.POW, POW_X, POW_Y);
  private static final VarkaVectorIR ATAN2_CALL = new MathBinary(MathFn.ATAN2, POW_X, POW_Y);

  /**
   * Whether {@code got} is {@code want} for row {@code i}: the same bits, or, for {@code pow},
   * {@code hypot} and {@code atan2}, two NaNs where {@link VarkaSameAnswer}'s row level leaves the
   * payload open.
   */
  private static boolean same(Fn fn, Inputs in, int i, long want, long got) {
    if (want == got) {
      return true;
    }
    if (fn == Fn.HYPOT) {
      // Two NaN operands: fdlibm's hypot answers a sum of them, and either payload is the open
      // lane the library and the port tests state; a NaN beside anything else is held to bits.
      return Double.isNaN(in.xs()[i]) && Double.isNaN(in.ys()[i])  // nan-compare: ok, inputs
          && Double.isNaN(Double.longBitsToDouble(want))
          && Double.isNaN(Double.longBitsToDouble(got));
    }
    if (fn != Fn.POW && fn != Fn.ATAN2) {
      return false;
    }
    VarkaVectorIR call = fn == Fn.POW ? POW_CALL : ATAN2_CALL;
    long x = Double.doubleToRawLongBits(in.xs()[i]);
    long y = Double.doubleToRawLongBits(in.ys()[i]);
    var row = new VarkaSameAnswer.IrRow() {
      @Override public OptionalLong value(VarkaVectorIR node) {
        return node.equals(call) ? OptionalLong.of(want)
            : node.equals(POW_X) ? OptionalLong.of(x)
            : node.equals(POW_Y) ? OptionalLong.of(y)
            : OptionalLong.empty();
      }

      @Override public boolean holds(VarkaVectorIR.Cond cond) {
        return false;
      }
    };
    return VarkaSameAnswer.sameAnswer(call, want, got, row);
  }

  /** The note on how many rows vanilla Spark's call and {@code StrictMath} differ on. */
  private static String groupsNote(Fn fn, Inputs in, int differ) {
    String expect = fn.intel()
        ? "0 is the reading: Spark's call is Math." + fn.lower() + " and the oracle is the same "
            + "call, a row differing only through a bug in the harness"
        : fn == Fn.TANH
        ? "0 is the reading on JDK 25 on aarch64; on x86 Math.tanh is Intel's stub, and a "
            + "nonzero count is expected"
        : "0 is the reading on JDK 25";
    return "vanilla Spark's per-row call and " + (fn.intel() ? "Math" : "StrictMath")
        + " differ on " + differ + " of "
        + BUFFER_ROWS + " rows, " + in.label() + " (" + expect + ")";
  }

  /**
   * The bytes each arm allocates in a pass over {@code in}, the least of
   * {@link #ALLOCATION_PASSES}, as a line for the results file.
   */
  private static String allocation(Fn fn, UnsafeProjection projection, Buffers b,
      @Nullable KernelDrive call, KernelDrive port, ShapeDrive shape,
      @Nullable KernelDrive emitted, Inputs in) {
    b.fill(in);
    String line = "allocated in one pass, " + fn.lower() + ", " + in.label()
        + ": vanilla Spark "
        + allocated(() -> sparkDrive(projection, b.row(), in, b.spark()))
        + (fn.hasLibrary() ? " B, vfdlibm " + allocated(() -> library(fn, b)) + " B, "
            : " B, no vfdlibm arm, ")
        + (call == null ? "no per-lane call kernel" : "per-lane call kernel "
            + allocated(call::driveChecked) + " B")
        + ", port kernel " + allocated(port::driveChecked) + " B";
    if (emitted != null) {
      line += ", emitted dispatched port " + allocated(emitted::driveChecked) + " B";
    }
    return shape == null ? line
        : line + ", shape-dispatched port " + allocated(shape::driveChecked) + " B";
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
      List<Kernel[]> pairs = new ArrayList<>(Fn.values().length);
      for (Fn fn : selected()) {
        // The call is null for hypot, which has none.
        pairs.add(new Kernel[] {fn.hasCall() ? kernel(fn, false, loader) : null,
            kernel(fn, true, loader)});
      }
      int lanes = lanes(pairs.get(0)[1]);
      for (Kernel[] pair : pairs) {
        for (Kernel k : pair) {
          require(k == null || lanes(k) == lanes, "the kernels run at different lane counts");
        }
      }
      // Arm 6 (VARKA-760b, VARKA-784e, VARKA-358g): the dispatched port of sinh, exp and
      // atan2 as the compiler emits it, where the compiler would build it on this host;
      // otherwise a decline line says why and the arm is left out.
      Map<Fn, String> dispatchDeclines = new EnumMap<>(Fn.class);
      Map<Fn, Kernel> emittedKernels = new EnumMap<>(Fn.class);
      for (Kernel[] pair : pairs) {
        Fn fn = pair[1].fn();
        if (fn == Fn.SINH || fn == Fn.EXP || fn == Fn.ATAN2) {
          String decline = dispatchDecline(fn, lanes);
          dispatchDeclines.put(fn, decline);
          if (decline.isEmpty()) {
            Kernel emittedKernel = dispatchedKernel(fn, loader);
            require(lanes(emittedKernel) == lanes, "the emitted dispatched kernel runs at "
                + "another lane count");
            emittedKernels.put(fn, emittedKernel);
          }
        }
      }
      reportCaseIds();
      // The stock Spark projections: one catalyst expression a function, compiled by Spark's
      // own generator and reused for every class.
      List<UnsafeProjection> sparks = new ArrayList<>(pairs.size());
      for (Kernel[] pair : pairs) {
        sparks.add(sparkProjection(pair[1].fn()));
      }
      Buffers b = Buffers.of(arena);
      // Arm 5's dispatch exists for the three hyperbolic functions only (VARKA-759).
      List<ShapeDrive> shapes = new ArrayList<>(pairs.size());
      for (Kernel[] pair : pairs) {
        shapes.add(pair[1].fn().shaped() ? new ShapeDrive(pair[1], b) : null);
      }
      Map<Fn, KernelDrive> emittedDrives = new EnumMap<>(Fn.class);
      emittedKernels.forEach((fn, k) -> emittedDrives.put(fn, new KernelDrive(k, b)));
      // The witness records from before any kernel runs, so it sees every compile of each.
      var witness = VarkaTierWitness.get();
      for (Kernel emittedKernel : emittedKernels.values()) {
        witness.watch(emittedKernel.kernel().getClass().getName());
      }
      for (Kernel[] pair : pairs) {
        for (Kernel k : pair) {
          if (k != null) {
            witness.watch(k.kernel().getClass().getName());
          }
        }
      }
      if (dryRun()) {
        int passes = numRows / BUFFER_ROWS;
        for (int f = 0; f < pairs.size(); f++) {
          Kernel[] pair = pairs.get(f);
          Fn fn = pair[1].fn();
          String name = fn.lower();
          List<Inputs> fnClasses = inputs(fn);
          var call = pair[0] == null ? null : new KernelDrive(pair[0], b);
          var port = new KernelDrive(pair[1], b);
          ShapeDrive shape = shapes.get(f);
          System.out.println("dry run, " + formLine(fn, sparks.get(f), lanes, shape != null));
          String decline = portDecline(fn, lanes);
          if (!decline.isEmpty()) {
            System.out.println("dry run, " + decline);
          }
          // Settle both kernels before the check: a port has answered wrong bits while its
          // class compiled by OSR (VARKA-716), and only settled code is held to StrictMath.
          b.fill(fnClasses.get(0));
          SettleResult callResult = call == null ? null : settle(call, passes);
          SettleResult portResult = settle(port, passes);
          KernelDrive emitted = emittedDrives.get(fn);
          SettleResult emittedResult = emitted == null ? null : settle(emitted, passes);
          if (emittedResult != null) {
            System.out.println("dry run, tier of the " + name + " kernel, the emitted "
                + "dispatched port: " + emittedResult.text());
            if (!emittedResult.settled()) {
              emitted = null;
            }
          } else if (dispatchDeclines.containsKey(fn)) {
            System.out.println("dry run, " + name + ": arm 6 (the emitted dispatched port) is "
                + "left out: " + dispatchDeclines.get(fn));
          }
          if (callResult != null) {
            System.out.println("dry run, tier of the " + name + " kernel, " + pair[0].form()
                + ": " + callResult.text());
          }
          System.out.println("dry run, tier of the " + name + " kernel, " + pair[1].form()
              + ": " + portResult.text());
          if (!portResult.settled()) {
            System.out.println("dry run, " + name + ": arm 4 (the port inline) declined: "
                + portResult.text());
          }
          for (Inputs in : fnClasses) {
            // Settle on each class: a kernel with a rare-lane path (the finish of sin, cos and
            // pow) compiled on the ordinary class holds that path as a trap, and the first
            // special lane deoptimizes it into the interpreter, which boxes until C2 returns.
            // That is a warm-up cost, not the steady code's allocation the reading is of.
            if (in != fnClasses.get(0)) {
              b.fill(in);
              if (call != null) {
                settle(call, passes);
              }
              settle(port, passes);
            }
            int differ = checkBits(fn, sparks.get(f), b, call, port, shape,
                portResult.settled(), emitted, in);
            System.out.println("dry run, " + title(fn) + ", " + in.label() + ": "
                + BUFFER_ROWS + " rows give the same bits inside each group; "
                + groupsNote(fn, in, differ));
            System.out.println("dry run, " + allocation(fn, sparks.get(f), b, call, port, shape,
                emitted, in));
            if (shape != null) {
              System.out.println("dry run, arm 5 dispatch, " + name + ", " + in.label() + ": "
                  + fastVectors(fn, in.xs()) + " of " + BUFFER_ROWS / SPECIES.length()
                  + " vectors took the slim body, the rest the fallback");
            }
          }
          if (shape != null) {
            if (portResult.settled()) {
              System.out.println("dry run, arm 5 (" + name + "): a hand-written Vector API "
                  + "preview of a shape-dispatched codegen, held bit for bit to arm 4 over "
                  + "every class");
            } else {
              System.out.println("dry run, " + name + ": arm 5 declined with arm 4: its fallback "
                  + "is arm 4's kernel");
            }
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
        Fn fn = pairs.get(f)[1].fn();
        UnsafeProjection projection = sparks.get(f);
        List<Inputs> classes = inputs(fn);
        for (int round = 0; round < WARM_ROUNDS; round++) {
          for (Inputs in : classes) {
            b.fill(in);
            sparkDrive(projection, b.row(), in, b.spark());
            strict(fn, b);
            library(fn, b);
            if (shapes.get(f) != null) {
              shapes.get(f).drive();
            }
            if (emittedDrives.containsKey(fn)) {
              // Arm 6 has a data-dependent call over the flagged lanes: a loop compiled on the
              // ordinary class alone would prune it and deoptimize on the first special class.
              emittedDrives.get(fn).driveChecked();
            }
          }
        }
      }
      for (int f = 0; f < pairs.size(); f++) {
        Kernel[] pair = pairs.get(f);
        UnsafeProjection projection = sparks.get(f);
        ShapeDrive shape = shapes.get(f);
        List<Inputs> classes = inputs(pair[1].fn());
        section(title(pair[1].fn()), () -> {
          note(lanes + " doubles a vector (" + lanes * 64 + "-bit) for the Varka kernels and "
              + "vfdlibm alike; vfdlibm from " + jar + ", its bodies inlined by " + INLINE_FLAG);
          note(formLine(pair[1].fn(), projection, lanes, shape != null));
          String decline = portDecline(pair[1].fn(), lanes);
          if (!decline.isEmpty()) {
            note(decline);
          }
          if (dispatchDeclines.containsKey(pair[1].fn())) {
            note(emittedLine(pair[1].fn(), emittedDrives.containsKey(pair[1].fn()),
                dispatchDeclines.get(pair[1].fn())));
          }
          for (Inputs in : classes) {
            runClass(pair, projection, shape, b, emittedDrives.get(pair[1].fn()), in);
          }
        });
      }
    } finally {
      VarkaTierWitness.close();
      loader.release();
    }
  }

  /** The line that says which code arm 6 ran, or why the compiler's form is not on this host. */
  private static String emittedLine(Fn fn, boolean built, String decline) {
    if (fn == Fn.ATAN2) {
      return built
          ? "atan2(form): arm 6 Varka kernel, the emitted shape-dispatched port: "
              + "atan2Dispatched over y + 0.0 and x + 0.0, emitted with mathPortDispatch=true at "
              + "the level a session on this host resolves (" + sessionOptions().useAVX()
              + "), the general "
              + "path in every lane and Math.atan2's call over the lanes with a zero, an "
              + "infinity or a NaN in either operand, as the compiler builds it"
          : "atan2(form): arm 6, the emitted shape-dispatched port, is left out: " + decline;
    }
    if (fn == Fn.EXP) {
      return built
          ? "exp(form): arm 6 Varka kernel, the emitted finish port: expDispatched emitted with "
              + "mathPortDispatch=true at the level a session on this host resolves ("
              + sessionOptions().useAVX() + "), the common path in every lane and "
              + "StrictMath.exp's call over the lanes with |x| >= 709.78 (overflow, underflow, "
              + "non-finite) or a subnormal scale-back, as vfdlibm's Exp finish arm"
          : "exp(form): arm 6, the emitted finish port, is left out: " + decline;
    }
    return built
        ? "sinh(form): arm 6 Varka kernel, the emitted shape-dispatched port: sinhDispatched "
            + "emitted with mathPortDispatch=true, the slim body in every lane and Math.sinh's "
            + "call over the lanes with |x| >= 22 or non-finite, as the compiler builds it"
        : "sinh(form): arm 6, the emitted shape-dispatched port, is left out: " + decline;
  }

  /**
   * The functions this run covers, in {@link Fn} order: all of them, or the ones
   * {@code -Dvarka.bench.functions} names (VARKA-760b), a comma-separated list of lower-case
   * names such as {@code sinh,cosh,tanh}. A function's inputs and seed do not depend on the
   * others, so a filtered run draws what the whole run draws; it exists so a host where an
   * earlier section does not settle (the {@code exp} every-row-special class on the EPYC 9V45,
   * row 145) can still reach a later one, and its results file holds the named sections only.
   * An unknown name fails the run.
   */
  private static List<Fn> selected() {
    String names = System.getProperty(FUNCTIONS_PROPERTY, "");
    if (names.isBlank()) {
      return List.of(Fn.values());
    }
    List<Fn> chosen = new ArrayList<>();
    for (String name : names.split(",", -1)) {
      String want = name.strip();
      require(!want.isEmpty(), "-D" + FUNCTIONS_PROPERTY + " holds an empty name: \"" + names
          + "\"");
      Fn found = null;
      for (Fn fn : Fn.values()) {
        if (fn.lower().equals(want)) {
          found = fn;
        }
      }
      require(found != null, "-D" + FUNCTIONS_PROPERTY + " names \"" + want
          + "\", which is none of " + Arrays.stream(Fn.values()).map(Fn::lower).toList());
      if (!chosen.contains(found)) {
        chosen.add(found);
      }
    }
    chosen.sort(null);
    return chosen;
  }

  /**
   * {@code -Dvarka.bench.blendedSinCos=true} builds arm 4 of {@code sin} and {@code cos} as the
   * blended port, the form before the shape dispatch (VARKA-774b), for a before-and-after run.
   */
  private static final boolean BLENDED_SIN_COS = Boolean.getBoolean("varka.bench.blendedSinCos");

  /** The system property that limits a run to some functions ({@link #selected}). */
  static final String FUNCTIONS_PROPERTY = "varka.bench.functions";

  private static String title(Fn fn) {
    String args = fn == Fn.ATAN2 ? "atan2(y, x)"
        : fn.lower() + (fn.binary() ? "(x, y)" : "(x)");
    return args + ": vanilla Spark, "
        + (fn.hasLibrary() ? "vfdlibm " + VFDLIBM_VERSION : "no vfdlibm arm")
        + (fn.hasCall() ? ", and Varka's call and port" : ", and Varka's port");
  }

  /**
   * The line that names each arm's actual form, so a reader sees which code ran and not only a
   * number: the stock projection's generated class, the library's entry point, the kernels' lane
   * count, and, where the function has one, arm 5's hand-written shape dispatch.
   */
  private static String formLine(Fn fn, UnsafeProjection projection, int lanes, boolean shaped) {
    String name = fn.lower();
    String args = fn == Fn.ATAN2 ? "(y, x)" : fn.binary() ? "(x, y)" : "";
    return name + args + "(form): arm 1 vanilla Spark, stock codegen ("
        + projection.getClass().getSimpleName() + "); "
        + (fn.hasLibrary() ? "arm 2 vfdlibm " + VFDLIBM_VERSION + " VFdlibm." + name
            + ", one call per vector; "
            : "no arm 2, no vfdlibm arm for " + name + "; ")
        + (fn.hasCall() ? "arm 3 Varka kernel, the per-lane call; "
            : "no arm 3, there being no per-lane call; ")
        + "arm 4 Varka kernel, the port inline" + (fn.intel() ? " (Intel's algorithm, held to "
            + "Math)" : "") + "; "
        + (shaped ? "arm 5 a hand-written Vector API preview of a shape-dispatched port "
            + "(ordinary vectors run a slim body, rare vectors fall back to arm 4), not the "
            + "compiler's output; " : "")
        + lanes + " doubles a vector (" + lanes * 64 + "-bit)";
  }

  /** One class of one function: the bit check, the arms timed, and the notes. */
  private void runClass(Kernel[] pair, UnsafeProjection projection, ShapeDrive shape, Buffers b,
      @Nullable KernelDrive emittedDrive, Inputs in) {
    Fn fn = pair[1].fn();
    String name = fn.lower();
    var call = pair[0] == null ? null : new KernelDrive(pair[0], b);
    var port = new KernelDrive(pair[1], b);
    int passes = numRows / BUFFER_ROWS;
    b.fill(in);
    // Settle before timing: a rate printed for code C2 has not compiled is noise. The check
    // waits for the settle because a port has answered wrong bits while its class compiled by
    // OSR (VARKA-716), and only settled code is held to StrictMath. The per-lane call is the
    // harness's own and must settle; the port may be declined by a host fact, and then its arm
    // is left out with a line saying so rather than a number that reads as equal.
    SettleResult callResult = call == null ? null : settle(call, passes);
    SettleResult portResult = settle(port, passes);
    if (callResult != null) {
      require(callResult.settled(), name + ", " + in.label()
          + ": the per-lane call arm did not settle: " + callResult.text());
    }
    if (!portResult.settled()) {
      note(name + ", " + in.label() + ": arm 4 (the port inline) declined: "
          + portResult.text());
    }
    // Arm 6 is settled like the others; an arm that does not settle is left out with its line.
    SettleResult emittedResult = emittedDrive == null ? null : settle(emittedDrive, passes);
    KernelDrive emitted = emittedResult != null && emittedResult.settled() ? emittedDrive : null;
    if (emittedResult != null && !emittedResult.settled()) {
      note(name + ", " + in.label() + ": arm 6 (the emitted dispatched port) declined: "
          + emittedResult.text());
    }
    int differ = checkBits(fn, projection, b, call, port, shape, portResult.settled(), emitted,
        in);
    var benchmark = benchmark(name + ", " + in.label() + ", " + passes + " passes over "
        + BUFFER_ROWS + " rows", (long) passes * BUFFER_ROWS).timed().build();
    benchmark.addCase("vanilla Spark, stock codegen", iteration -> {
      for (int p = 0; p < passes; p++) {
        sparkDrive(projection, b.row(), in, b.spark());
      }
    });
    if (fn.hasLibrary()) {
      benchmark.addCase("vfdlibm " + VFDLIBM_VERSION + " VFdlibm." + name
          + ", one call per vector", iteration -> {
            for (int p = 0; p < passes; p++) {
              library(fn, b);
            }
          });
    }
    if (call != null) {
      benchmark.addTimerCase("Varka kernel, the per-lane call", timer -> {
        timer.startTiming();
        for (int p = 0; p < passes; p++) {
          call.drive();
        }
        timer.stopTiming();
      });
    }
    if (portResult.settled()) {
      benchmark.addTimerCase("Varka kernel, the port inline", timer -> {
        timer.startTiming();
        for (int p = 0; p < passes; p++) {
          port.drive();
        }
        timer.stopTiming();
      });
      if (shape != null) {
        benchmark.addTimerCase(
            "Varka kernel, the shape-dispatched port (hand-written preview, arm 5)", timer -> {
              timer.startTiming();
              for (int p = 0; p < passes; p++) {
                shape.drive();
              }
              timer.stopTiming();
            });
      }
    }
    if (emitted != null) {
      benchmark.addTimerCase(
          "Varka kernel, the emitted shape-dispatched port (mathPortDispatch, arm 6)", timer -> {
            timer.startTiming();
            for (int p = 0; p < passes; p++) {
              emitted.drive();
            }
            timer.stopTiming();
          });
    }
    runCases(benchmark);
    note(groupsNote(fn, in, differ));
    note(allocation(fn, projection, b, call, port, shape, emitted, in));
    note("tier of the " + name + " kernels, " + in.label() + ": "
        + (callResult == null ? "" : "per-lane call " + callResult.text() + "; ")
        + "port " + portResult.text()
        + (emittedResult == null ? "" : "; emitted dispatched port " + emittedResult.text()));
    if (shape != null && portResult.settled()) {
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
