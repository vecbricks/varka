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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.SplittableRandom;
import java.util.function.BiFunction;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleFunction;
import java.util.function.DoublePredicate;
import java.util.function.IntPredicate;
import java.util.function.UnaryOperator;

import javax.annotation.Nullable;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import scala.jdk.javaapi.CollectionConverters;

import org.apache.spark.sql.catalyst.expressions.Attribute;
import org.apache.spark.sql.catalyst.expressions.ExpressionImplUtils;
import org.apache.spark.sql.catalyst.expressions.NamedExpression;
import org.apache.spark.sql.catalyst.expressions.codegen.CompiledVarkaProjection;
import org.apache.spark.sql.catalyst.expressions.codegen.VarkaExpressionCompiler;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.FloatingFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Col;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitterFixtures.Output;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;
import org.apache.spark.sql.types.DataTypes;

/**
 * The math functions' exact forms against Spark's generated code (VARKA-356, {@code VARKA-345.md}
 * 2.3): each function's kernel, a per-lane call of the method Spark's code calls, compared bit for
 * bit with that code evaluated by scalar Java on the same JVM - {@code Math.sin(c)} for
 * {@code sin}, {@code 1 / Math.cos(c)} for {@code sec} - by {@code doubleToRawLongBits}.
 *
 * <p>Three checks. The sampled differential draws {@value #SAMPLES} inputs a function (uniform bit
 * patterns, the function's own domain, {@code [-2, 2]}, magnitudes down to {@code 2^-60}, and the
 * function's own hard inputs: for the trigonometric functions arguments from {@code 2^20} up to
 * {@code 1e300}, where the reduction is hardest; for the exponentials the band from underflow to
 * overflow; for the log family subnormals, {@code [0.5, 2]}, the non-positive half and both
 * zeros; for the hyperbolic functions the HYPER draw, either side of {@code sinh}'s and
 * {@code cosh}'s overflow at {@code +-710.4758600739439} and of {@code tanh}'s saturation at
 * {@code +-22}) at the preferred width. The fixed vectors - the special values and their 64
 * neighbours each way, Spark's own edges and NaN payloads of both signs, quiet and signalling -
 * run through every null pattern and several lengths at two and eight lanes. And two planted
 * faults must fail: the other class's method fails the differential exactly where the classes
 * differ on the running JVM, and the log family's null at {@code <} rather than {@code <=} fails
 * the fixed vectors at the asymptote.
 *
 * <p>The log family's domain null is checked as a null: a lane Spark's code nulls must come back
 * null, and a lane it answers must come back valid with Spark's bits.
 *
 * <p>{@code asin}, {@code acos}, {@code atan}, {@code atan2}, {@code sinh}, {@code cosh},
 * {@code tanh} and
 * {@code pow} have a
 * second exact form, their fdlibm ports, which the compiler builds under {@code mathPortAsin},
 * {@code mathPortAcos}, {@code mathPortAtan}, {@code mathPortAtan2}, {@code mathPortSinh},
 * {@code mathPortCosh},
 * {@code mathPortTanh} and
 * {@code mathPortPow} where the port is Spark's bits on this JVM
 * ({@link VarkaMathPort#answersSparksCall(MathFn)}): the port's tests compile the SQL under the
 * flags and run the tree and the long literal table the compiler built, through the same
 * differential and fixed vectors.
 *
 * <p>{@code asinh}, {@code acosh} and {@code atanh} are trees of blends over {@code log},
 * {@code log1p} and the square root ({@link VarkaMathHyperbolic}, built here as the compiler
 * builds them, with a literal table of their own) against {@code ExpressionImplUtils}' code and
 * {@code atanh}'s expression; a third planted fault, the {@code 2^28} test one double low, must
 * fail the fixed vectors of {@code asinh} and {@code acosh} alone, and the tree's depth is held
 * against the chain cap.
 *
 * <p>Every answer is compared by its raw bits, a NaN's too: a NaN passed through from the input
 * keeps its payload, and one the function makes from a number ({@code asin(2.0)}) is the bits the
 * one method computes on this JVM for both sides. The one exception is a two-operand function
 * over two NaNs, whose answer the same method gave as either operand's payload on one JVM; there
 * two NaNs agree, by {@link VarkaSameAnswer}'s row level.
 */
/*
 * {@code watchdogMinutes = 20} gives the child JVM 19 minutes for the whole suite, about 1.8
 * times the 635.7 s the suite took when run directly on the four-lane AMD EPYC 7763 the full
 * Build's sweep draws (run 48250003975, {@code Varka suites: catalyst 4 of 4}); the 10-minute
 * default's 9-minute child killed it at 540 s in the full catalyst sweep (row 737). Each test
 * keeps a 20-minute cap of its own, still a bound on a hang.
 */
@VarkaSuite(ownJvm = true, watchdogMinutes = 20)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public final class VarkaMathExactSuite {

  /** The sampled inputs a function, about 2^24, over the draws below. */
  private static final int SAMPLES = Integer.getInteger("varka.math.samples", 1 << 24);

  /** The rows of one sampled batch. */
  private static final int BATCH = 1 << 14;

  /**
   * The sampled inputs of a two-operand function under the planted other class, about 2^20.
   * {@code Math.pow} is the host's stub on x86 and leaves {@code StrictMath.pow}'s bits on a large
   * share of the inputs, so a sixteenth of the draws sees it; its two columns and the call make
   * its draw the suite's dearest. The one-operand functions keep {@link #SAMPLES}, the
   * differential's own count, since their classes differ on a few inputs in a thousand.
   */
  private static final int PLANT_SAMPLES = SAMPLES >> 4;

  private static final ColumnRef X = new ColumnRef(0, LaneType.DOUBLE);

  /** The second column: the base of {@code log(b, x)}, or the second operand. */
  private static final ColumnRef B = new ColumnRef(1, LaneType.DOUBLE);

  /** The inputs a function's own draw takes, and its fixed vectors' extra edges. */
  private enum Domain { TRIG, UNIT, PLAIN, EXP, LOG, LOG1P, HYPER, POW, POW_BASE, ASINH, ACOSH }

  /**
   * Spark's generated code for a function, evaluated by scalar Java: its answer for the operand
   * {@code x} and, for a two-operand function, the second operand {@code b}, or null where the
   * code sets {@code isNull}.
   */
  @FunctionalInterface
  private interface Code {
    @Nullable Double eval(double x, double b);
  }

  /**
   * A function as the kernel computes it and as Spark's generated code does. {@code columns} is 1,
   * or 2 for {@code log(b, x)} and {@code pow}; {@code base} is the per-lane call the function is
   * built over, whose other class the planted fault calls; {@code logNull} whether the function
   * carries the log family's domain null; {@code differsAt}, for a tree of several calls, whether
   * the classes' methods differ on the operand of the call Spark's code makes for {@code x}
   * (null: the base call's own operand is {@code x}).
   */
  private record Fn(String name, VarkaVectorIR root, long[] lits, int columns, Code spark,
      Domain domain, @Nullable MathFn base, boolean logNull,
      @Nullable DoublePredicate differsAt) {
    Fn(String name, VarkaVectorIR root, long[] lits, int columns, Code spark, Domain domain,
        @Nullable MathFn base, boolean logNull) {
      this(name, root, lits, columns, spark, domain, base, logNull, null);
    }
  }

  private static long[] bits(double... values) {
    long[] out = new long[values.length];
    for (int i = 0; i < values.length; i++) {
      out[i] = Double.doubleToRawLongBits(values[i]);
    }
    return out;
  }

  private static LiteralSlot lit(int index) {
    return new LiteralSlot(index, LaneType.DOUBLE);
  }

  private static Fn call(String name, MathFn fn, Code spark, Domain domain) {
    return new Fn(name, new MathUnary(fn, X), new long[0], 1, spark, domain, fn, false);
  }

  /** {@code 1 / fn(c)}, Spark's {@code sec}, {@code csc} and {@code cot}, the 1.0 a literal. */
  private static Fn reciprocal(String name, MathFn fn, Code spark) {
    var root = new IntArith(IntOp.DIV, Overflow.WRAP, lit(0), new MathUnary(fn, X));
    return new Fn(name, root, bits(1.0), 1, spark, Domain.TRIG, fn, false);
  }

  /** {@code fn(c)} under the domain null at {@code asymptote}, the asymptote literal 0. */
  private static Fn logCall(String name, MathFn fn, double asymptote, Code spark, Domain domain,
      FloatingFault fault) {
    return new Fn(name, VarkaMathDomain.nullAtOrBelow(fn, X, lit(0), fault), bits(asymptote), 1,
        spark, domain, fn, true);
  }

  /** {@code ln(c) / divisor}, the divisor literal 1: {@code log2} and a constant base. */
  private static Fn logOver(String name, double divisor, Code spark, FloatingFault fault) {
    var root = new IntArith(IntOp.DIV, Overflow.WRAP,
        VarkaMathDomain.nullAtOrBelow(MathFn.LOG, X, lit(0), fault), lit(1));
    return new Fn(name, root, bits(0.0, divisor), 1, spark, Domain.LOG, MathFn.LOG, true);
  }

  /**
   * A cell over a tree {@code build} makes of the column, with a literal table of its own;
   * {@code differsAt} says where the planted other class changes the tree's answer.
   */
  private static Fn tree(String name,
      BiFunction<VarkaVectorIR, DoubleFunction<VarkaVectorIR>, VarkaVectorIR> build, Code spark,
      Domain domain, DoublePredicate differsAt) {
    var values = new ArrayList<Long>();
    DoubleFunction<VarkaVectorIR> literal = v -> {
      long raw = Double.doubleToRawLongBits(v);
      int at = values.indexOf(raw);
      if (at < 0) {
        at = values.size();
        values.add(raw);
      }
      return lit(at);
    };
    VarkaVectorIR root = build.apply(X, literal);
    return new Fn(name, root, values.stream().mapToLong(Long::longValue).toArray(), 1, spark,
        domain, MathFn.LOG, false, differsAt);
  }

  private static final MethodHandle MATH_LOG = handle(Math.class, MathFn.LOG);
  private static final MethodHandle STRICT_LOG = handle(StrictMath.class, MathFn.LOG);
  private static final MethodHandle MATH_LOG1P = handle(Math.class, MathFn.LOG1P);
  private static final MethodHandle STRICT_LOG1P = handle(StrictMath.class, MathFn.LOG1P);

  /** Whether {@code Math.log(v)} and {@code StrictMath.log(v)} answer different raw bits. */
  private static boolean logDiffers(double v) {
    return differ(MATH_LOG, STRICT_LOG, v);
  }

  /** Whether {@code Math.log1p(v)} and {@code StrictMath.log1p(v)} differ in raw bits. */
  private static boolean log1pDiffers(double v) {
    return differ(MATH_LOG1P, STRICT_LOG1P, v);
  }

  /**
   * Whether the planted other class changes {@code asinh}'s answer for {@code x}: the call of the
   * branch Spark's code takes ({@code ExpressionImplUtils.asinh}) gets an operand on which the
   * classes differ. The first two branches call nothing.
   */
  private static boolean asinhDiffers(double x) {
    double ax = Math.abs(x);
    if (Double.isInfinite(ax) || Double.isNaN(ax) || ax < 1.0 / (1 << 28)) {
      return false;
    } else if (ax > (1 << 28)) {
      return logDiffers(ax);
    } else if (ax > 2.0) {
      return logDiffers(2.0 * ax + 1.0 / (Math.sqrt(x * x + 1.0) + ax));
    }
    double t = x * x;
    return log1pDiffers(ax + t / (1.0 + Math.sqrt(1.0 + t)));
  }

  /** Whether the planted other class changes {@code acosh}'s answer for {@code x}. */
  private static boolean acoshDiffers(double x) {
    if (x < 1.0 || x == 1.0) {
      return false;
    } else if (x >= (1 << 28)) {
      return logDiffers(x);
    } else if (x > 2.0) {
      return logDiffers(2.0 * x - 1.0 / (x + Math.sqrt(x * x - 1.0)));
    }
    double t = x - 1.0;
    return log1pDiffers(t + Math.sqrt(2.0 * t + t * t));
  }

  /** Whether the planted other class changes {@code atanh}'s answer for {@code x}. */
  private static boolean atanhDiffers(double x) {
    return log1pDiffers(x) || log1pDiffers(-x);
  }

  /** Spark's {@code if (c <= t) null else v}, Java's {@code <=}. */
  private static @Nullable Double nullAtOrBelow(double c, double t, double v) {
    return c <= t ? null : v;
  }

  /**
   * Spark's generated code for each function ({@code mathExpressions.scala}), with the domain
   * null built under {@code fault}, which the planted {@link FloatingFault#MATH_DOMAIN_LT} reads.
   */
  private static List<Fn> functions(FloatingFault fault) {
    double log2 = StrictMath.log(2);
    var logOfBase = new IntArith(IntOp.DIV, Overflow.WRAP,
        VarkaMathDomain.nullAtOrBelow(MathFn.LOG, X, lit(0), fault),
        VarkaMathDomain.nullAtOrBelow(MathFn.LOG, B, lit(0), fault));
    return List.of(
        call("sin", MathFn.SIN, (c, b) -> Math.sin(c), Domain.TRIG),
        call("cos", MathFn.COS, (c, b) -> Math.cos(c), Domain.TRIG),
        call("tan", MathFn.TAN, (c, b) -> Math.tan(c), Domain.TRIG),
        call("asin", MathFn.ASIN, (c, b) -> Math.asin(c), Domain.UNIT),
        call("acos", MathFn.ACOS, (c, b) -> Math.acos(c), Domain.UNIT),
        call("atan", MathFn.ATAN, (c, b) -> Math.atan(c), Domain.PLAIN),
        reciprocal("sec", MathFn.COS, (c, b) -> 1 / Math.cos(c)),
        reciprocal("csc", MathFn.SIN, (c, b) -> 1 / Math.sin(c)),
        reciprocal("cot", MathFn.TAN, (c, b) -> 1 / Math.tan(c)),
        call("exp", MathFn.EXP, (c, b) -> StrictMath.exp(c), Domain.EXP),
        call("expm1", MathFn.EXPM1, (c, b) -> StrictMath.expm1(c), Domain.EXP),
        call("cbrt", MathFn.CBRT, (c, b) -> Math.cbrt(c), Domain.PLAIN),
        call("sinh", MathFn.SINH, (c, b) -> Math.sinh(c), Domain.HYPER),
        call("cosh", MathFn.COSH, (c, b) -> Math.cosh(c), Domain.HYPER),
        call("tanh", MathFn.TANH, (c, b) -> Math.tanh(c), Domain.HYPER),
        logCall("ln", MathFn.LOG, 0.0,
            (c, b) -> nullAtOrBelow(c, 0.0, StrictMath.log(c)), Domain.LOG, fault),
        logCall("log10", MathFn.LOG10, 0.0,
            (c, b) -> nullAtOrBelow(c, 0.0, StrictMath.log10(c)), Domain.LOG, fault),
        logCall("log1p", MathFn.LOG1P, -1.0,
            (c, b) -> nullAtOrBelow(c, -1.0, StrictMath.log1p(c)), Domain.LOG1P, fault),
        logOver("log2", log2,
            (c, b) -> nullAtOrBelow(c, 0.0, StrictMath.log(c) / StrictMath.log(2)), fault),
        logOver("log(2.5, x)", StrictMath.log(2.5),
            (c, b) -> nullAtOrBelow(c, 0.0, StrictMath.log(c) / StrictMath.log(2.5)), fault),
        new Fn("log(b, x)", logOfBase, bits(0.0), 2,
            (c, b) -> c <= 0.0 || b <= 0.0 ? null : StrictMath.log(c) / StrictMath.log(b),
            Domain.LOG, MathFn.LOG, true),
        new Fn("pow", new MathBinary(MathFn.POW, X, B), new long[0], 2,
            (c, y) -> StrictMath.pow(c, y), Domain.POW, MathFn.POW, false),
        tree("asinh", (x, l) -> VarkaMathHyperbolic.asinh(x, l, fault),
            (c, b) -> ExpressionImplUtils.asinh(c), Domain.ASINH,
            VarkaMathExactSuite::asinhDiffers),
        tree("acosh", (x, l) -> VarkaMathHyperbolic.acosh(x, l, fault),
            (c, b) -> ExpressionImplUtils.acosh(c), Domain.ACOSH,
            VarkaMathExactSuite::acoshDiffers),
        tree("atanh", (x, l) -> VarkaMathHyperbolic.atanh(x, l),
            (c, b) -> 0.5 * (StrictMath.log1p(c) - StrictMath.log1p(-c)), Domain.UNIT,
            VarkaMathExactSuite::atanhDiffers),
        new Fn("atan2", VarkaMathDomain.atan2(X, B, lit(0), fault), bits(0.0), 2,
            (c, b) -> Math.atan2(c + 0.0, b + 0.0), Domain.PLAIN, MathFn.ATAN2, false));
  }

  private static final List<Fn> FUNCTIONS = functions(FloatingFault.NONE);

  // -------------------------------------------------------------------------------------------
  // the one-operand ports, pow's and atan2's, as the compiler builds them
  // -------------------------------------------------------------------------------------------

  /**
   * The matrix base with what the port's size needs put back ({@code VarkaMathPortSuite}'s
   * {@code portBase}), and the port arms this suite builds on: an option arm of a smaller chain
   * cap or byte budget, or of {@code cse} off, makes the compiler keep the call, which the
   * compiler suite states.
   */
  private static VarkaEmitOptions portOptions() {
    return VarkaMatrixRuns.BASE.withMaxChainDepth(VarkaEmitBudget.AUTO_CHAIN_DEPTH)
        .withMethodByteBudget(VarkaEmitOptions.DEFAULTS.methodByteBudget())
        .withCse(true)
        .withMathPortSinh(true)
        .withMathPortCosh(true)
        .withMathPortTanh(true)
        .withMathPortPow(true)
        .withMathPortAsin(true)
        .withMathPortLog(true)
        .withMathPortAcos(true)
        .withMathPortAtan(true)
        .withMathPortAtan2(true)
        .withMathPortHypot(true);
  }

  /**
   * {@code sql} over one or two {@code DOUBLE} columns, {@code x} and, for two, {@code y},
   * compiled under {@link #portOptions}: the tree and the long literal table the compiler built,
   * which must hold the port (a lane's bits read, which no call does) and read no int literal.
   */
  private static Fn compiledPort(String sql, MathFn fn, Code spark, int columns, Domain domain) {
    var names = new ArrayList<Attribute>();
    names.add(VarkaSqlResolve.column("x", DataTypes.DoubleType));
    if (columns == 2) {
      names.add(VarkaSqlResolve.column("y", DataTypes.DoubleType));
    }
    var columnsSeq = CollectionConverters.asScala(names).toSeq();
    var entries = CollectionConverters.asScala(List.<NamedExpression>of(
        VarkaSqlResolve.named(VarkaSqlResolve.parse(sql, columnsSeq), "o"))).toSeq();
    // Compiled at the host's lane count: at a lanesOverride of 1 or 2 the compiler keeps the
    // call (VarkaMathCompilerSuite), and the tree, which no lane count shapes otherwise, is then
    // emitted at the arm's lanes by the checks below, as an answer check.
    CompiledVarkaProjection p = VarkaExpressionCompiler.compile(entries, columnsSeq,
        portOptions().withLanesOverride(0))
        .orElseThrow(() -> new AssertionError(sql + " did not fuse under its port flag"));
    VarkaVectorIR root = p.outputs().get(0);
    assertTrue(holdsPort(root), sql + ": the compiler built no port");
    assertEquals(List.of(), p.literals(), sql + ": an int literal");
    long[] lits = p.longLiterals().stream().mapToLong(Long::longValue).toArray();
    return new Fn(sql + " (port)", root, lits, columns, spark, domain, fn, false);
  }

  /** {@code sql} over one column, the hyperbolic port's form. */
  private static Fn compiledPort(String sql, MathFn fn, Code spark) {
    return compiledPort(sql, fn, spark, 1, Domain.HYPER);
  }

  private static boolean holdsPort(VarkaVectorIR node) {
    if (node instanceof VarkaConversionNodes.ReinterpretLane) {
      return true;
    }
    for (VarkaVectorIR child : VarkaVectorIR.childrenOf(node)) {
      if (holdsPort(child)) {
        return true;
      }
    }
    return false;
  }

  /**
   * {@code asin}, {@code acos} and {@code atan} alone, {@code atan2} over two columns,
   * {@code sinh}, {@code cosh} and {@code tanh} alone and under arithmetic, {@code ln} with the
   * port under the log family's domain null, and {@code pow}'s first three cells, each as its
   * port, against the method
   * Spark's code calls; only the cells
   * whose function's port is Spark's bits on this JVM (the gate), since the compiler builds the
   * call elsewhere: on x86 {@code tanh}'s is not, and its cell is absent. {@code pow(x, 3.0D)}
   * draws {@code x} in {@code [-10, 10)}, where about half the lanes are finished per lane, and
   * {@code power(x, y)} is the alias's form of {@code pow(x, y)}.
   */
  private static List<Fn> ports() {
    var cells = new ArrayList<Fn>();
    if (VarkaMathPort.answersSparksCall(MathFn.ASIN)) {
      cells.add(compiledPort("asin(x)", MathFn.ASIN, (c, b) -> Math.asin(c), 1, Domain.UNIT));
    }
    if (VarkaMathPort.answersSparksCall(MathFn.ACOS)) {
      cells.add(compiledPort("acos(x)", MathFn.ACOS, (c, b) -> Math.acos(c), 1, Domain.UNIT));
    }
    if (VarkaMathPort.answersSparksCall(MathFn.ATAN)) {
      cells.add(compiledPort("atan(x)", MathFn.ATAN, (c, b) -> Math.atan(c), 1, Domain.PLAIN));
    }
    if (VarkaMathPort.answersSparksCall(MathFn.ATAN2)
        && VarkaMathPort.bakesCallLanes(portOptions().withLanesOverride(0))) {
      // The two-operand call and the port are unrolled over a baked double lane count: under an
      // arm that bakes none (the matrix's validityByWidth=false) the compiler declines the
      // shape, and no atan2 cell is built. The guard reads the count compiledPort compiles at,
      // the host's, not the arm's.
      cells.add(compiledPort("atan2(x, y)", MathFn.ATAN2,
          (c, b) -> Math.atan2(c + 0.0, b + 0.0), 2, Domain.PLAIN));
    }
    if (VarkaMathPort.hypotAnswersSparksCall()) {
      // hypot fuses only as its port, so the cell has no per-lane call to be the base of: its
      // answer is Spark's, Math.hypot, which is StrictMath.hypot's on JDK 25.
      cells.add(compiledPort("hypot(x, y)", null, (c, b) -> Math.hypot(c, b), 2, Domain.PLAIN));
    }
    if (VarkaMathPort.answersSparksCall(MathFn.SINH)) {
      cells.add(compiledPort("sinh(x)", MathFn.SINH, (c, b) -> Math.sinh(c)));
      cells.add(compiledPort("sinh(x) * 2.0D + 1.0D", MathFn.SINH,
          (c, b) -> Math.sinh(c) * 2.0 + 1.0));
    }
    if (VarkaMathPort.answersSparksCall(MathFn.COSH)) {
      cells.add(compiledPort("cosh(x)", MathFn.COSH, (c, b) -> Math.cosh(c)));
    }
    if (VarkaMathPort.answersSparksCall(MathFn.TANH)) {
      cells.add(compiledPort("tanh(x)", MathFn.TANH, (c, b) -> Math.tanh(c)));
    }
    if (VarkaMathPort.answersSparksCall(MathFn.LOG)) {
      cells.add(compiledPort("ln(x)", MathFn.LOG,
          (c, b) -> nullAtOrBelow(c, 0.0, StrictMath.log(c)), 1, Domain.LOG));
    }
    if (VarkaMathPort.answersSparksCall(MathFn.POW)
        && VarkaMathPort.bakesLongLanes(portOptions().withLanesOverride(0))) {
      // The finish unrolls its calls over a baked lane count: under an arm that bakes none (the
      // matrix's validityByWidth=false) the compiler declines the shape, and no pow cell is
      // built. The guard reads the count compiledPort compiles at, the host's, not the arm's.
      cells.add(compiledPort("pow(x, y)", MathFn.POW, (c, y) -> StrictMath.pow(c, y), 2,
          Domain.POW));
      cells.add(compiledPort("pow(x, 3.0D)", MathFn.POW, (c, b) -> StrictMath.pow(c, 3.0), 1,
          Domain.POW_BASE));
      cells.add(compiledPort("power(x, y)", MathFn.POW, (c, y) -> StrictMath.pow(c, y), 2,
          Domain.POW));
    }
    return cells;
  }

  // -------------------------------------------------------------------------------------------
  // The comparison
  // -------------------------------------------------------------------------------------------

  /**
   * The mismatch, or null where the kernel's answer - {@code valid}, and the bits {@code got} - is
   * Spark's for {@code x} and {@code b} at {@link VarkaSameAnswer.Level#EXACT}, a NaN's raw bits
   * too (the class comment says why), and a null where Spark's code nulls.
   */
  private static @Nullable String mismatch(Fn f, double x, double b, boolean valid, long got) {
    Double want = f.spark().eval(x, b);
    String at = f.name() + "(" + hex(x) + (f.columns() == 2 ? ", " + hex(b) : "") + ")";
    if (want == null) {
      return valid ? at + ": want null, got " + hex(Double.longBitsToDouble(got)) : null;
    }
    if (!valid) {
      return at + ": want " + hex(want) + ", got null";
    }
    if (f.base() == null && Double.isNaN(x) && Double.isNaN(b)  // nan-compare: ok, inputs
        && Double.isNaN(want) && Double.isNaN(Double.longBitsToDouble(got))) {
      // hypot's port over two NaN operands answers the sum of the two, which carries either
      // payload: the open NaN, as in the other two-operand functions below.
      return null;
    }
    if ((f.root() instanceof MathBinary || f.root() instanceof MathFinish
        || VarkaVectorIR.holdsReinterpret(f.root()))
        && VarkaSameAnswer.sameAnswer(f.root(), Double.doubleToRawLongBits(want), got,
            operands(f.root(), want, x, b))) {
      // Two NaN operands: fdlibm's pow answers a sum of the two, and a method of that form
      // answered x's payload in the kernel and y's in this scalar call on one JVM (VARKA-358),
      // so Spark's own answer is either NaN: the open NaN of VarkaSameAnswer's row level. The
      // port's finish is the same call on the lanes L19 rejects, the two NaN operands among them;
      // atan2's port answers the same sum for a NaN in either operand, found through its blends.
      return null;
    }
    return Double.doubleToRawLongBits(want) == got ? null
        : at + ": want " + hex(want) + ", got " + hex(Double.longBitsToDouble(got));
  }

  /**
   * The row {@link VarkaSameAnswer}'s rule reads: Spark's answer {@code want} at {@code root},
   * the two columns' values below it, and the conditions a two-NaN answer is picked by - the pow
   * port's finish, and the branch atan2's port answers {@code x + y} on.
   */
  private static VarkaSameAnswer.IrRow operands(VarkaVectorIR root, double want, double x,
      double b) {
    return new VarkaSameAnswer.IrRow() {
      @Override public OptionalLong value(VarkaVectorIR node) {
        // atan2's operands are the two sums of a column and 0.0.
        if (node instanceof IntArith sum && sum.op() == IntOp.ADD && sum.left().equals(X)) {
          return OptionalLong.of(Double.doubleToRawLongBits(x + 0.0));
        }
        if (node instanceof IntArith sum && sum.op() == IntOp.ADD && sum.left().equals(B)) {
          return OptionalLong.of(Double.doubleToRawLongBits(b + 0.0));
        }
        // The branch atan2's port answers x + y on: its value on the two-NaN row is the answer.
        if (root instanceof VarkaChoiceNodes.IfElse i && node.equals(i.thenNode())) {
          return OptionalLong.of(Double.doubleToRawLongBits(want));
        }
        return node.equals(root) ? OptionalLong.of(Double.doubleToRawLongBits(want))
            : node.equals(X) ? OptionalLong.of(Double.doubleToRawLongBits(x))
            : node.equals(B) ? OptionalLong.of(Double.doubleToRawLongBits(b))
            : OptionalLong.empty();
      }

      @Override public boolean holds(VarkaVectorIR.Cond cond) {
        // The pow port's finish: its rare set is L19's guard, which rejects a lane whose x is a
        // NaN, so the row the two-NaN rule reads is exactly a finished lane. atan2's port: its
        // root blend holds the C's x + y behind the NaN test, both operands' NaN-ness read.
        if (root instanceof VarkaChoiceNodes.IfElse i && i.cond().equals(cond)) {
          return Double.isNaN(x) && Double.isNaN(b);  // nan-compare: ok, inputs
        }
        return root instanceof MathFinish finish && finish.rare().equals(cond)
            && Double.isNaN(x) && Double.isNaN(b);  // nan-compare: ok, inputs
      }
    };
  }

  private static boolean validAt(Output out, int i) {
    return (out.validity().get(ValueLayout.JAVA_BYTE, i / 8) & (1 << (i % 8))) != 0;
  }

  private static String hex(double v) {
    return String.format(Locale.ROOT, "%s (0x%016x)", v, Double.doubleToRawLongBits(v));
  }

  // -------------------------------------------------------------------------------------------
  // The draws
  // -------------------------------------------------------------------------------------------

  /** Draw {@code d} of {@code f}'s sampled inputs, as raw bits. */
  private static long draw(Fn f, int d, SplittableRandom rnd) {
    return switch (d) {
      case 0 -> rnd.nextLong();
      case 1 -> Double.doubleToRawLongBits(f.domain() == Domain.UNIT ? rnd.nextDouble(-1.0, 1.0)
          : rnd.nextDouble(-1e6, 1e6));
      case 2 -> Double.doubleToRawLongBits(rnd.nextDouble(-2.0, 2.0));
      case 3 -> Double.doubleToRawLongBits((rnd.nextBoolean() ? 1 : -1)
          * Math.scalb(1.0 + rnd.nextDouble(), -rnd.nextInt(61)));
      case 4 -> Double.doubleToRawLongBits(ownDraw(f.domain(), rnd));
      default -> throw new IllegalArgumentException("draw " + d);
    };
  }

  /**
   * {@code pow}'s own hard pairs: {@code x} within {@code 2^-20} of 1 with {@code |y|} past
   * {@code 2^31}, fdlibm's weak branch; a negative {@code x} with an integral {@code y} and with a
   * non-integral one; and an integral {@code y} over any {@code x}.
   */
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

  /** The function's own hard inputs. */
  private static double ownDraw(Domain domain, SplittableRandom rnd) {
    return switch (domain) {
      // The trigonometric functions' hard reductions.
      case TRIG -> (rnd.nextBoolean() ? 1 : -1)
          * Math.pow(10.0, rnd.nextDouble(Math.log10(0x1p20), 300.0));
      // The inverse functions' edges near +-1.
      case UNIT, PLAIN -> Math.copySign(1.0 - Math.scalb(rnd.nextDouble(), -rnd.nextInt(53)),
          rnd.nextBoolean() ? 1.0 : -1.0);
      // pow's own draw is a pair, powDraw's, which sampledMismatches takes in place of this.
      case POW -> throw new IllegalArgumentException("pow's own draw is a pair: powDraw");
      // pow's literal-exponent cell: x in [-10, 10), where the guard finishes about half the
      // lanes, the negative x.
      case POW_BASE -> rnd.nextDouble(-10.0, 10.0);
      // From below exp's subnormal edge, -708.05, and its underflow to zero, to past its
      // overflow at 709.78.
      case EXP -> rnd.nextDouble(-750.0, 712.0);
      // Subnormals, [0.5, 2], the non-positive half and both zeros.
      case LOG -> switch (rnd.nextInt(4)) {
        case 0 -> Double.longBitsToDouble(rnd.nextLong() & 0x000fffffffffffffL);
        case 1 -> rnd.nextDouble(0.5, 2.0);
        case 2 -> -rnd.nextDouble(0.0, 1e6);
        default -> rnd.nextBoolean() ? 0.0 : -0.0;
      };
      // Either side of sinh's and cosh's overflow, or of tanh's saturation.
      case HYPER -> rnd.nextBoolean()
          ? rnd.nextDouble(-HYPER_OVERFLOW_BAND, HYPER_OVERFLOW_BAND)
          : rnd.nextDouble(-TANH_SATURATION_BAND, TANH_SATURATION_BAND);
      // asinh's edges: 2^-28, near 0, 2^28 and a wide range of magnitudes, both signs.
      case ASINH -> {
        double sign = rnd.nextBoolean() ? 1.0 : -1.0;
        yield switch (rnd.nextInt(4)) {
          case 0 -> sign * 0x1p-28 * (1.0 + (rnd.nextDouble() - 0.5) * 1e-6);
          case 1 -> rnd.nextDouble(-3.0, 3.0);
          case 2 -> sign * 0x1p28 * (1.0 + (rnd.nextDouble() - 0.5) * 1e-6);
          default -> sign * Math.scalb(1.0 + rnd.nextDouble(), rnd.nextInt(-40, 41));
        };
      }
      // acosh's edges: [1, 3), 2^28, just above 1, and below 1, where it is a NaN.
      case ACOSH -> switch (rnd.nextInt(4)) {
        case 0 -> rnd.nextDouble(1.0, 3.0);
        case 1 -> 0x1p28 * (1.0 + (rnd.nextDouble() - 0.5) * 1e-6);
        case 2 -> 1.0 + Math.scalb(rnd.nextDouble(), -rnd.nextInt(53));
        default -> rnd.nextDouble(-2.0, 1.0);
      };
      // The same about log1p's asymptote, -1.
      case LOG1P -> switch (rnd.nextInt(4)) {
        case 0 -> -1.0 + Math.scalb(rnd.nextDouble(), -rnd.nextInt(53));
        case 1 -> rnd.nextDouble(-0.5, 1.0);
        case 2 -> -1.0 - rnd.nextDouble(0.0, 1e6);
        default -> rnd.nextBoolean() ? -1.0 : Math.nextDown(-1.0);
      };
    };
  }

  /**
   * The magnitude past which {@code sinh} and {@code cosh} overflow to an infinity, one of the
   * fixed vectors' edges.
   */
  private static final double HYPER_OVERFLOW = 710.4758600739439;

  /**
   * The magnitude from which fdlibm's {@code tanh} answers {@code +-1} outright, one of the fixed
   * vectors' edges.
   */
  private static final double TANH_SATURATION = 22.0;

  /** The HYPER draw's wide band, about 10 past {@link #HYPER_OVERFLOW} each way. */
  private static final double HYPER_OVERFLOW_BAND = 720.0;

  /** The HYPER draw's narrow band, about 8 past {@link #TANH_SATURATION} each way. */
  private static final double TANH_SATURATION_BAND = 30.0;

  private static final int DRAWS = 5;

  /**
   * The number of inputs of {@code f}'s sampled differential its kernel answers otherwise than
   * Spark's code, the first few named in {@code firstFew}.
   */
  private static long sampledMismatches(Fn f, VarkaEmitOptions options, int samples,
      List<String> firstFew) {
    return sampled(f, options, samples, firstFew, false).mismatches();
  }

  /**
   * Over {@code f}'s sampled inputs: {@code mismatches}, the inputs its kernel answers otherwise
   * than Spark's code, and {@code classesDiffer}, the inputs Spark's code answers (not null) where
   * {@code Math}'s and {@code StrictMath}'s {@link Fn#base} answer different bits on this JVM for
   * an operand, or for a two-operand base on the pair, counted only when asked.
   */
  private record Sampled(long mismatches, long classesDiffer) {}

  private static Sampled sampled(Fn f, VarkaEmitOptions options, int samples,
      List<String> firstFew, boolean countClassesDiffer) {
    assumeTrue(Lane.emitLanes(options, Lane.DOUBLE) != 0, "no baked lane count for the call");
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(List.of(f.root()), f.columns(), f.lits().length, options));
    long mismatches = 0;
    long classesDiffer = 0;
    // A function with no per-lane call (hypot) has no base, so no planted other class: its
    // handles are never read, since only a count of the classes' differences reads them.
    MathFn handled = f.base() == null ? MathFn.POW : f.base();
    MethodHandle math = handle(Math.class, handled);
    MethodHandle strict = handle(StrictMath.class, handled);
    boolean countable = countClassesDiffer && f.base() != null;
    var rnd = new SplittableRandom(0x356L * 31 + f.name().hashCode());
    try (Arena arena = Arena.ofConfined()) {
      var cols = new Col[f.columns()];
      for (int c = 0; c < cols.length; c++) {
        cols[c] = new Col(VarkaEmitterFixtures.alloc(arena, BATCH * 8L),
            VarkaEmitterFixtures.alloc(arena, BATCH / 8), 0);
      }
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, BATCH);
      int perDraw = Math.max(1, samples / DRAWS / BATCH);
      for (int d = 0; d < DRAWS; d++) {
        for (int b = 0; b < perDraw; b++) {
          for (int i = 0; i < BATCH; i++) {
            if (f.domain() == Domain.POW && d == 4) {
              double[] xy = powDraw(rnd);
              cols[0].data().set(ValueLayout.JAVA_DOUBLE, i * 8L, xy[0]);
              cols[1].data().set(ValueLayout.JAVA_DOUBLE, i * 8L, xy[1]);
            } else {
              for (Col col : cols) {
                col.data().set(ValueLayout.JAVA_LONG, i * 8L, draw(f, d, rnd));
              }
            }
          }
          run(loaded.kernel(), f, cols, out, BATCH);
          for (int i = 0; i < BATCH; i++) {
            double x = valueAt(cols[0], i);
            double baseOperand = cols.length == 2 ? valueAt(cols[1], i) : 0.0;
            String why = mismatch(f, x, baseOperand, validAt(out, i),
                out.data().get(ValueLayout.JAVA_LONG, i * 8L));
            if (why != null && mismatches++ < 5) {
              firstFew.add(why);
            }
            if (countable && f.spark().eval(x, baseOperand) != null
                && (f.differsAt() != null ? f.differsAt().test(x)
                    : handled.binary() ? differ2(f, math, strict, x, baseOperand)
                    : differ(math, strict, x)
                        || (cols.length == 2 && differ(math, strict, baseOperand)))) {
              classesDiffer++;
            }
          }
        }
      }
    } finally {
      loaded.loader().release();
    }
    return new Sampled(mismatches, classesDiffer);
  }

  /**
   * {@code owner}'s static method of {@code fn}'s name: {@code (D)D}, or {@code (DD)D} for a
   * two-operand {@code fn}.
   */
  private static MethodHandle handle(Class<?> owner, MathFn fn) {
    try {
      return MethodHandles.publicLookup().findStatic(owner, fn.method(), fn.binary()
          ? MethodType.methodType(double.class, double.class, double.class)
          : MethodType.methodType(double.class, double.class));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(owner + " has no " + fn.method(), e);
    }
  }

  /**
   * Whether the two methods answer different raw bits for {@code x}: two Java results, held to
   * the raw bits the planted kernel's lane would differ by, a NaN's payload too.
   */
  private static boolean differ(MethodHandle math, MethodHandle strict, double x) {
    try {
      return Double.doubleToRawLongBits((double) math.invokeExact(x))  // nan-compare: ok
          != Double.doubleToRawLongBits((double) strict.invokeExact(x));
    } catch (Throwable t) {
      throw new IllegalStateException("invoking " + math + " or " + strict, t);
    }
  }

  /**
   * Whether the two-operand methods answer differently for {@code (x, y)}: by raw bits, but two
   * NaNs agree where {@link #mismatch} lets the kernel answer either NaN, so a pair the planted
   * kernel cannot fail on is not counted.
   */
  private static boolean differ2(Fn f, MethodHandle math, MethodHandle strict, double x,
      double y) {
    double m;
    double st;
    try {
      m = (double) math.invokeExact(x, y);
      st = (double) strict.invokeExact(x, y);
    } catch (Throwable t) {
      throw new IllegalStateException("invoking " + math + " or " + strict, t);
    }
    long want = Double.doubleToRawLongBits(st);
    long got = Double.doubleToRawLongBits(m);
    return want != got
        && !VarkaSameAnswer.sameAnswer(f.root(), want, got, operands(f.root(), st, x, y));
  }

  private static double valueAt(Col col, int i) {
    return col.data().get(ValueLayout.JAVA_DOUBLE, i * 8L);
  }

  private static void run(VarkaFusedKernel kernel, Fn f, Col[] cols, Output out, int length) {
    run(kernel, f.name(), f.lits(), cols, out, length);
  }

  private static void run(VarkaFusedKernel kernel, String name, long[] lits, Col[] cols,
      Output out, int length) {
    long[] data = new long[cols.length];
    long[] validity = new long[cols.length];
    int[] nulls = new int[cols.length];
    for (int c = 0; c < cols.length; c++) {
      data[c] = cols[c].data().address();
      validity[c] = cols[c].validityAddress(length);
      nulls[c] = cols[c].nullCount();
    }
    int status = kernel.run(data, validity, nulls, new long[] {out.data().address()},
        new long[] {out.validity().address()}, new int[0], lits, length,
        VarkaEmitterTestSupport.scratch(kernel, length));
    if (status != 0) {
      fail(name + ": the kernel declined a batch, status " + status);
    }
  }

  @Test
  @DisplayName("asin, acos and atan name Math, the class Spark's code calls")
  void inverseTrigNamesMath() {
    for (MathFn f : List.of(MathFn.ASIN, MathFn.ACOS, MathFn.ATAN)) {
      assertEquals("java/lang/Math", f.owner(), f.name());
    }
  }

  @Test
  @DisplayName("each function's kernel answers Spark's bits on every sampled input")
  void sampledDifferential() {
    var failures = new ArrayList<String>();
    for (Fn f : FUNCTIONS) {
      var firstFew = new ArrayList<String>();
      long n = sampledMismatches(f, VarkaMatrixRuns.BASE, SAMPLES, firstFew);
      if (n != 0) {
        failures.add(n + " mismatches, " + firstFew);
      }
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("the ports as the compiler builds them answer Spark's bits on every sampled "
      + "input")
  void portSampledDifferential() {
    assumeTrue(!ports().isEmpty(), "no port is exact on this JVM");
    var failures = new ArrayList<String>();
    for (Fn f : ports()) {
      var firstFew = new ArrayList<String>();
      long n = sampledMismatches(f, portOptions(), SAMPLES, firstFew);
      if (n != 0) {
        failures.add(f.name() + ": " + n + " mismatches, " + firstFew);
      }
    }
    assertEquals(List.of(), failures);
  }

  @Test
  @DisplayName("on x86 tanh's port is StrictMath's bits and not Math.tanh's, so its gate is shut")
  void tanhPortIsNotSparksOnX86() {
    assumeTrue(VarkaHostIsa.host().x86(), "Math.tanh is fdlibm on this host");
    var table = new VarkaMathPort.Table();
    VarkaVectorIR root = new VarkaMathPort(table).tanh(X);
    long[] lits = table.values();
    // The port's tree built directly, as no compile builds it here: against the method Spark's
    // code calls it differs, and against StrictMath, fdlibm itself, it does not.
    Fn asSpark = new Fn("tanh port", root, lits, 1, (c, b) -> Math.tanh(c), Domain.HYPER,
        MathFn.TANH, false);
    Fn asStrict = new Fn("tanh port", root, lits, 1, (c, b) -> StrictMath.tanh(c), Domain.HYPER,
        MathFn.TANH, false);
    var firstFew = new ArrayList<String>();
    assertEquals(0L, sampledMismatches(asStrict, portOptions(), SAMPLES, firstFew),
        "against StrictMath: " + firstFew);
    assertTrue(sampledMismatches(asSpark, portOptions(), SAMPLES, new ArrayList<>()) > 0,
        "the port equals Math.tanh on every sampled input: the gate may open on this host");
  }

  // -------------------------------------------------------------------------------------------
  // The fixed vectors
  // -------------------------------------------------------------------------------------------

  /**
   * The fixed vectors of every function: SLEEF's special values ({@code READING_SLEEF.md} 6.3),
   * each with its 64 neighbours each way, Spark's edges for these functions (the zeros of
   * {@code csc} and {@code cot}, {@code +-1} of {@code asin} and {@code acos}, the multiples of
   * {@code pi / 2} near which {@code tan} and {@code sec} blow up, {@code 2^20} where the
   * reduction changes, the log family's asymptotes {@code 0.0}, {@code -0.0} and {@code -1.0}, and
   * {@code exp}'s overflow threshold, its subnormal edge and its underflow to zero,
   * {@code tanh}'s saturation at {@code +-22} and {@code sinh}'s and {@code cosh}'s overflow at
   * {@code +-710.4758600739439}, and {@code asinh}'s and {@code acosh}'s {@code 2^28},
   * {@code 2^-28} and {@code -2.0}; the planted {@code 2^28} test is caught there:
   * {@code asinh} differs at {@code 2^28} itself, {@code acosh} at the double below it, one of
   * the 64 neighbours), and NaN payloads of both signs, quiet and signalling.
   */
  static long[] fixedVectors() {
    double[] edges = {0.0, -0.0, 1.0, -1.0, Double.MAX_VALUE, -Double.MAX_VALUE,
        Double.MIN_NORMAL, -Double.MIN_NORMAL, Double.MIN_VALUE, -Double.MIN_VALUE,
        Math.PI / 2, -Math.PI / 2, Math.PI, -Math.PI, 3 * Math.PI / 2, 0x1p20, -0x1p20,
        Math.PI / 4, 0x1p-28, 1e300, -1e300, 709.782712893384, -708.0498449419841,
        -745.1332191019411, 2.0, 0.5, 0x1p31, -0x1p31, TANH_SATURATION, -TANH_SATURATION,
        HYPER_OVERFLOW, -HYPER_OVERFLOW, 0x1p28, -0x1p28, -0x1p-28, -2.0};
    var bits = new ArrayList<Long>();
    for (double e : edges) {
      long b = Double.doubleToRawLongBits(e);
      // A neighbour past a zero or an infinity steps into the other sign's or the NaNs'
      // patterns, which are inputs too.
      for (int k = -64; k <= 64; k++) {
        bits.add(b + k);
      }
    }
    bits.add(Double.doubleToRawLongBits(Double.POSITIVE_INFINITY));
    bits.add(Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY));
    for (long nan : new long[] {0x7ff8000000000000L, 0xfff8000000000000L, 0x7ff8000000000001L,
        0xfff800000000beefL, 0x7ff0000000000001L, 0xfff0000000000001L, 0x7ff4000000000000L,
        0x7fffffffffffffffL, 0xffffffffffffffffL}) {
      bits.add(nan);
    }
    return bits.stream().mapToLong(Long::longValue).toArray();
  }

  /** The null patterns the emitter suites share: none, every fifth, every odd row, all. */
  private static final List<IntPredicate> NULL_PATTERNS = List.of(
      i -> false, i -> i % 5 == 0, i -> i % 2 == 1, i -> true);

  @Test
  @DisplayName("each function's kernel answers Spark's bits on the fixed vectors, over nulls, "
      + "lengths and both widths")
  void fixedVectorsOverNullsAndWidths() {
    assumeTrue(Lane.emitLanes(VarkaMatrixRuns.BASE, Lane.DOUBLE) != 0, "no baked lane count");
    var failures = new ArrayList<String>();
    for (Fn f : FUNCTIONS) {
      failures.addAll(fixedVectorFailures(f, VarkaMatrixRuns.BASE));
    }
    assertEquals(List.of(), failures.subList(0, Math.min(10, failures.size())));
  }

  @Test
  @DisplayName("the ports as the compiler builds them answer Spark's bits on the fixed vectors, "
      + "over nulls, lengths and both widths")
  void portFixedVectors() {
    assumeTrue(!ports().isEmpty(), "no port is exact on this JVM");
    assumeTrue(Lane.emitLanes(VarkaMatrixRuns.BASE, Lane.DOUBLE) != 0, "no baked lane count");
    var failures = new ArrayList<String>();
    for (Fn f : ports()) {
      failures.addAll(fixedVectorFailures(f, portOptions()));
    }
    assertEquals(List.of(), failures.subList(0, Math.min(10, failures.size())));
  }

  /**
   * {@code f}'s mismatches on the fixed vectors, over every null pattern, three lengths and two
   * and eight lanes, emitted under {@code base} at each; the run at two lanes is an answer check
   * of a port, which the compiler does not build there. A second column, the base of
   * {@code log(b, x)} or {@code y} of {@code pow}, holds the vectors in reverse, nulled by the
   * same pattern one row on, so each edge meets the others as the second operand.
   */
  private static List<String> fixedVectorFailures(Fn f, VarkaEmitOptions base) {
    long[] vectors = fixedVectors();
    var failures = new ArrayList<String>();
    for (int lanes : new int[] {2, 8}) {
      var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(List.of(f.root()),
          f.columns(), f.lits().length, base.withLanesOverride(lanes)));
      try {
        for (int length : new int[] {1, 7, vectors.length}) {
          for (int p = 0; p < NULL_PATTERNS.size(); p++) {
            IntPredicate isNull = NULL_PATTERNS.get(p);
            IntPredicate baseNull = i -> f.columns() == 2 && isNull.test(i + 1);
            int n = length;
            try (Arena arena = Arena.ofConfined()) {
              Col x = VarkaEmitterFixtures.makeLongInput(arena, length, isNull,
                  i -> vectors[i], true);
              Col[] cols = f.columns() == 1 ? new Col[] {x} : new Col[] {x,
                  VarkaEmitterFixtures.makeLongInput(arena, length, baseNull,
                      i -> vectors[n - 1 - i], true)};
              Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
              run(loaded.kernel(), f, cols, out, length);
              for (int i = 0; i < length; i++) {
                boolean valid = validAt(out, i);
                String where = f.name() + " at " + lanes + " lanes, length " + length
                    + ", pattern " + p + ", row " + i;
                if (isNull.test(i) || baseNull.test(i)) {
                  if (valid) {
                    failures.add(where + ": a null operand answered valid");
                  }
                  continue;
                }
                String why = mismatch(f, Double.longBitsToDouble(vectors[i]),
                    f.columns() == 2 ? Double.longBitsToDouble(vectors[n - 1 - i]) : 0.0, valid,
                    out.data().get(ValueLayout.JAVA_LONG, i * 8L));
                if (why != null) {
                  failures.add(where + ": " + why);
                }
              }
            }
          }
        }
      } finally {
        loaded.loader().release();
      }
    }
    return failures;
  }

  /**
   * fdlibm's special pairs of {@code pow}, one or more for each of the nineteen cases of the
   * table in JDK 25's {@code FdLibm.Pow}, and its fast paths at {@code y = 2} and {@code 0.5}:
   * the cases the reversed second column of the fixed vectors pairs only by chance.
   */
  private static final double[][] POW_SPECIAL = {
      // 1. anything ** 0 is 1; 2. anything ** 1 is itself.
      {Double.NaN, 0.0}, {Double.POSITIVE_INFINITY, -0.0}, {-0.0, 0.0}, {-5.0, -0.0},
      {-2.5, 1.0}, {-0.0, 1.0}, {Double.NEGATIVE_INFINITY, 1.0}, {Double.MIN_VALUE, 1.0},
      // 3. anything ** NaN is NaN, 1 and -1 included (Java's, not C99's 1); 4. NaN ** y.
      {2.0, Double.NaN}, {1.0, Double.NaN}, {-1.0, Double.NaN}, {0.0, Double.NaN},
      {Double.NaN, 2.0}, {Double.NaN, -0.5}, {Double.NaN, Double.POSITIVE_INFINITY},
      // 5 to 8: |x| > 1 and |x| < 1 against the infinities.
      {1.5, Double.POSITIVE_INFINITY}, {-1.5, Double.POSITIVE_INFINITY},
      {Double.MAX_VALUE, Double.POSITIVE_INFINITY}, {1.5, Double.NEGATIVE_INFINITY},
      {-3.0, Double.NEGATIVE_INFINITY}, {0.5, Double.POSITIVE_INFINITY},
      {-0.5, Double.POSITIVE_INFINITY}, {Double.MIN_VALUE, Double.POSITIVE_INFINITY},
      {0.5, Double.NEGATIVE_INFINITY}, {-0.25, Double.NEGATIVE_INFINITY},
      {Math.nextUp(1.0), Double.POSITIVE_INFINITY}, {Math.nextDown(1.0), Double.NEGATIVE_INFINITY},
      // 9. +-1 ** +-inf is NaN.
      {1.0, Double.POSITIVE_INFINITY}, {1.0, Double.NEGATIVE_INFINITY},
      {-1.0, Double.POSITIVE_INFINITY}, {-1.0, Double.NEGATIVE_INFINITY},
      // 10 to 14: the zeros, against positive, negative, odd and even integers and the
      // infinities.
      {0.0, 3.0}, {0.0, 0.5}, {0.0, Double.POSITIVE_INFINITY}, {0.0, Double.MIN_VALUE},
      {-0.0, 2.0}, {-0.0, 0.5}, {-0.0, Double.POSITIVE_INFINITY}, {-0.0, 2.5},
      {0.0, -3.0}, {0.0, -0.5}, {0.0, Double.NEGATIVE_INFINITY}, {-0.0, -2.0}, {-0.0, -0.5},
      {-0.0, Double.NEGATIVE_INFINITY}, {-0.0, 3.0}, {-0.0, -3.0}, {-0.0, -1.0},
      // 15 to 17: the infinities as the base.
      {Double.POSITIVE_INFINITY, 2.0}, {Double.POSITIVE_INFINITY, 0.5},
      {Double.POSITIVE_INFINITY, Double.MIN_VALUE}, {Double.POSITIVE_INFINITY, -2.0},
      {Double.POSITIVE_INFINITY, -0.5}, {Double.NEGATIVE_INFINITY, 3.0},
      {Double.NEGATIVE_INFINITY, 2.0}, {Double.NEGATIVE_INFINITY, -3.0},
      {Double.NEGATIVE_INFINITY, -2.0}, {Double.NEGATIVE_INFINITY, 0.5},
      {Double.NEGATIVE_INFINITY, -0.5},
      // 18. a negative base to an integer: odd, even, past 2^53 (even) and overflowing.
      {-2.0, 3.0}, {-2.0, 4.0}, {-3.0, -3.0}, {-1.5, 0x1p53}, {-2.0, 1075.0}, {-2.0, -1075.0},
      {-1.0, 0x1p60}, {-1.0, 0x1p52 + 1},
      // 19. a negative finite base to a non-integer is NaN.
      {-2.0, 0.5}, {-2.0, 2.5}, {-0.5, 1.5}, {-Double.MIN_VALUE, 0.5},
      // The fast paths: y = 2 is x * x, y = 0.5 a square root but at -inf and -0.0.
      {-3.0, 2.0}, {Double.MAX_VALUE, 2.0}, {2.0, 0.5}, {Double.MIN_VALUE, 0.5},
      // An integral result that must be exact, and the edges of overflow and underflow.
      {3.0, 20.0}, {2.0, 1023.0}, {2.0, 1024.0}, {2.0, -1074.0}, {2.0, -1075.0}};

  @Test
  @DisplayName("pow answers StrictMath.pow's bits on fdlibm's special pairs at two and eight "
      + "lanes")
  void powSpecialPairs() {
    assumeTrue(Lane.emitLanes(VarkaMatrixRuns.BASE, Lane.DOUBLE) != 0, "no baked lane count");
    Fn pow = FUNCTIONS.stream().filter(f -> f.name().equals("pow")).findFirst().orElseThrow();
    var failures = new ArrayList<String>();
    int n = POW_SPECIAL.length;
    for (int lanes : new int[] {2, 8}) {
      var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(List.of(pow.root()), 2, 0,
          VarkaMatrixRuns.BASE.withLanesOverride(lanes)));
      try (Arena arena = Arena.ofConfined()) {
        Col[] cols = {
            VarkaEmitterFixtures.makeLongInput(arena, n, i -> false,
                i -> Double.doubleToRawLongBits(POW_SPECIAL[i][0]), true),
            VarkaEmitterFixtures.makeLongInput(arena, n, i -> false,
                i -> Double.doubleToRawLongBits(POW_SPECIAL[i][1]), true)};
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, n);
        run(loaded.kernel(), pow, cols, out, n);
        for (int i = 0; i < n; i++) {
          String why = mismatch(pow, POW_SPECIAL[i][0], POW_SPECIAL[i][1], validAt(out, i),
              out.data().get(ValueLayout.JAVA_LONG, i * 8L));
          if (why != null) {
            failures.add(lanes + " lanes: " + why);
          }
        }
      } finally {
        loaded.loader().release();
      }
    }
    assertEquals(List.of(), failures);
  }

  /**
   * The pairs {@code (y, x)} of {@code atan2}'s zero and sign cells, which the reversed second
   * column of the fixed vectors never pairs: every pair of the two zeros with the zeros, the ones
   * and the infinities, the same with the operands swapped for the four non-zero values, and two
   * pairs of infinities.
   */
  private static double[][] atan2Pairs() {
    double[] zeros = {0.0, -0.0};
    double[] others = {1.0, -1.0, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY};
    var pairs = new ArrayList<double[]>();
    for (double z : zeros) {
      for (double v : zeros) {
        pairs.add(new double[] {z, v});
      }
      for (double v : others) {
        pairs.add(new double[] {z, v});
        pairs.add(new double[] {v, z});
      }
    }
    pairs.add(new double[] {Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY});
    pairs.add(new double[] {Double.NEGATIVE_INFINITY, Double.NEGATIVE_INFINITY});
    return pairs.toArray(double[][]::new);
  }

  /** {@code f}'s mismatches on {@link #atan2Pairs} at two and eight lanes, none of them null. */
  private static List<String> atan2PairFailures(Fn f) {
    double[][] pairs = atan2Pairs();
    int n = pairs.length;
    var failures = new ArrayList<String>();
    for (int lanes : new int[] {2, 8}) {
      var loaded = VarkaEmitterFixtures.load(VarkaEmitterFixtures.emit(List.of(f.root()), 2,
          f.lits().length, VarkaMatrixRuns.BASE.withLanesOverride(lanes)));
      try (Arena arena = Arena.ofConfined()) {
        Col[] cols = {
            VarkaEmitterFixtures.makeLongInput(arena, n, i -> false,
                i -> Double.doubleToRawLongBits(pairs[i][0]), true),
            VarkaEmitterFixtures.makeLongInput(arena, n, i -> false,
                i -> Double.doubleToRawLongBits(pairs[i][1]), true)};
        Output out = VarkaEmitterFixtures.makeLongOutput(arena, n);
        run(loaded.kernel(), f, cols, out, n);
        for (int i = 0; i < n; i++) {
          String why = mismatch(f, pairs[i][0], pairs[i][1], validAt(out, i),
              out.data().get(ValueLayout.JAVA_LONG, i * 8L));
          if (why != null) {
            failures.add(why);
          }
        }
      } finally {
        loaded.loader().release();
      }
    }
    return failures;
  }

  private static Fn atan2Cell(FloatingFault fault) {
    return functions(fault).stream().filter(f -> f.name().equals("atan2")).findFirst()
        .orElseThrow();
  }

  @Test
  @DisplayName("atan2 answers Spark's bits on every pairing of the zeros with the zeros, the "
      + "ones and the infinities")
  void atan2SpecialPairs() {
    assumeTrue(Lane.emitLanes(VarkaMatrixRuns.BASE, Lane.DOUBLE) != 0, "no baked lane count");
    assertEquals(List.of(), atan2PairFailures(atan2Cell(FloatingFault.NONE)));
  }

  /**
   * Spark's {@code + 0.0} left out of {@code atan2}: {@code (-0.0, -1.0)} answers {@code -pi}
   * where Spark answers {@code pi}, which the zero and sign cells hold.
   */
  @Test
  @DisplayName("atan2 without its + 0.0 fails the zero and sign cells")
  void atan2BareIsCaught() {
    assumeTrue(Lane.emitLanes(VarkaMatrixRuns.BASE, Lane.DOUBLE) != 0, "no baked lane count");
    List<String> failures = atan2PairFailures(atan2Cell(FloatingFault.MATH_ATAN2_BARE));
    assertTrue(!failures.isEmpty(), "the planted atan2 answered Spark's bits on every pair");
    // Looked for among all of them: the first mismatch in the pairs' order is (+0.0, -0.0)'s.
    assertTrue(failures.stream().anyMatch(
        why -> why.startsWith("atan2(-0.0 (0x8000000000000000), -1.0")), failures.toString());
  }

  // -------------------------------------------------------------------------------------------
  // The finish node
  // -------------------------------------------------------------------------------------------

  /**
   * The failing rows of {@code root}, a tree over two double columns, at two, four and eight
   * lanes and over every null pattern: column 0 nulled by the pattern and column 1 by the pattern
   * one row on, as {@link #fixedVectorFailures} nulls them. Row {@code i} is null where either
   * operand is, else {@code want} of the two values, by raw bits (the inputs hold no NaN pair, so
   * no lane needs the two-NaN rule).
   */
  private static List<String> finishFailures(VarkaVectorIR root, long[] lits, double[] xs,
      double[] ys, DoubleBinaryOperator want) {
    var failures = new ArrayList<String>();
    int length = xs.length;
    for (int lanes : List.of(2, 4, 8)) {
      int before = failures.size();
      VarkaEmitOptions options = VarkaMatrixRuns.BASE.withLanesOverride(lanes);
      if (Lane.emitLanes(options, Lane.DOUBLE) == 0) {
        continue;
      }
      var loaded = VarkaEmitterFixtures.load(
          VarkaEmitterFixtures.emit(List.of(root), 2, lits.length, options));
      try {
        for (int p = 0; p < NULL_PATTERNS.size(); p++) {
          IntPredicate isNull = NULL_PATTERNS.get(p);
          IntPredicate yNull = i -> isNull.test(i + 1);
          try (Arena arena = Arena.ofConfined()) {
            Col[] cols = {
                VarkaEmitterFixtures.makeLongInput(arena, length, isNull,
                    i -> Double.doubleToRawLongBits(xs[i]), true),
                VarkaEmitterFixtures.makeLongInput(arena, length, yNull,
                    i -> Double.doubleToRawLongBits(ys[i]), true)};
            Output out = VarkaEmitterFixtures.makeLongOutput(arena, length);
            run(loaded.kernel(), "a finish", lits, cols, out, length);
            for (int i = 0; i < length; i++) {
              String where = lanes + " lanes, pattern " + p + ", row " + i;
              boolean valid = validAt(out, i);
              if (isNull.test(i) || yNull.test(i)) {
                if (valid) {
                  failures.add(where + ": a null operand answered valid");
                }
                continue;
              }
              long expected = Double.doubleToRawLongBits(want.applyAsDouble(xs[i], ys[i]));
              long got = out.data().get(ValueLayout.JAVA_LONG, i * 8L);
              if (!valid) {
                failures.add(where + ": want " + hex(Double.longBitsToDouble(expected))
                    + ", got null");
              } else if (got != expected) {
                failures.add(where + ": want " + hex(Double.longBitsToDouble(expected))
                    + ", got " + hex(Double.longBitsToDouble(got)));
              }
            }
          }
        }
      } finally {
        loaded.loader().release();
      }
      // The first three of each lane count, so that a message names every width that fails.
      while (failures.size() > before + 3) {
        failures.remove(failures.size() - 1);
      }
    }
    return failures;
  }

  /** {@code finish(x < 0, x * y, x, y)} with {@code pow} as the call, and its zero literal. */
  private static VarkaVectorIR finishOfProduct() {
    return new MathFinish(MathFn.POW, new Compare(CompareOp.IEEE_LT, X, lit(0)),
        new IntArith(IntOp.MUL, Overflow.WRAP, X, B), X, B);
  }

  @Test
  @DisplayName("a finish replaces exactly its rare lanes by the call")
  void finishReplacesItsRareLanes() {
    double[] xs = new double[64];
    double[] ys = new double[64];
    for (int i = 0; i < 64; i++) {
      xs[i] = -2.0 + i / 16.0;
      ys[i] = 1.0 + (i % 5) * 0.5;
    }
    assertEquals(List.of(), finishFailures(finishOfProduct(), bits(0.0), xs, ys,
        (x, y) -> x < 0 ? StrictMath.pow(x, y) : x * y));
  }

  @Test
  @DisplayName("a finish with no rare lane is its vector")
  void finishWithNoRareLaneIsItsVector() {
    double[] xs = new double[64];
    double[] ys = new double[64];
    for (int i = 0; i < 64; i++) {
      xs[i] = i / 16.0;
      ys[i] = 1.0 + (i % 5) * 0.5;
    }
    assertEquals(List.of(), finishFailures(finishOfProduct(), bits(0.0), xs, ys,
        (x, y) -> x * y));
  }

  // -------------------------------------------------------------------------------------------
  // The planted faults
  // -------------------------------------------------------------------------------------------

  /**
   * The differential's power, by planting the other class's method in the per-lane call
   * (row 504's rule): the differential must fail for a function exactly where {@code Math}'s and
   * {@code StrictMath}'s method answer different bits on its sampled inputs, and must not move
   * where they agree.
   *
   * <p>Which classes differ depends on the JVM and the host, so the test does not hard-code it:
   * it compares the two methods' bits on the very inputs the planted differential draws (a fixed
   * seed, {@value #SAMPLES} of them a one-operand function, {@link #PLANT_SAMPLES} pairs for
   * {@code pow}) and asserts against that. On JDK 25 on x86 {@code Math.sin}, {@code cos},
   * {@code tan}, {@code exp}, {@code log}, {@code log10}, {@code cbrt}, {@code tanh} and
   * {@code pow} are the host's own routines and differ from {@code StrictMath}'s
   * ({@code VARKA-356.md} item 0.3, {@code VARKA-357.md} 4.2), while {@code asin}, {@code acos},
   * {@code atan}, {@code expm1}, {@code log1p}, {@code sinh} and {@code cosh} delegate to
   * {@code StrictMath}; on JDK 26 on x86 {@code Math.sinh} has its own routine too and differs.
   * A tree of several calls ({@code asinh}, {@code acosh}, {@code atanh}) differs where the call
   * its branch makes gets an operand on which the two classes' {@code log} or {@code log1p}
   * differ, which {@link Fn#differsAt} computes from Spark's own branches.
   */
  @Test
  @DisplayName("a call of the other class's method fails the differential where the classes "
      + "differ")
  void otherClassIsCaught() {
    VarkaEmitOptions planted =
        VarkaMatrixRuns.BASE.withFloatingFault(VarkaEmitOptions.FloatingFault.MATH_OTHER_CLASS);
    var failures = new ArrayList<String>();
    for (Fn f : FUNCTIONS) {
      int samples = f.root() instanceof MathBinary ? PLANT_SAMPLES : SAMPLES;
      Sampled s = sampled(f, planted, samples, new ArrayList<>(), true);
      if ((s.mismatches() > 0) != (s.classesDiffer() > 0)) {
        failures.add(f.name() + " under the planted call: " + s.mismatches()
            + " mismatches where the classes differ on " + s.classesDiffer() + " inputs");
      }
    }
    assertEquals(List.of(), failures);
  }

  /**
   * The log family's null at {@code x < t} instead of Spark's {@code x <= t}: at the asymptote
   * itself, {@code ln(0.0)}, {@code ln(-0.0)} and {@code log1p(-1.0)}, the call answers an
   * infinity where Spark answers null, which the fixed vectors hold. Every function with the
   * domain null must fail them, and every other function, built without one, must not move.
   */
  @Test
  @DisplayName("the log family's null at < instead of <= fails the fixed vectors")
  void domainAtLessThanIsCaught() {
    assumeTrue(Lane.emitLanes(VarkaMatrixRuns.BASE, Lane.DOUBLE) != 0, "no baked lane count");
    for (Fn f : functions(FloatingFault.MATH_DOMAIN_LT)) {
      int n = fixedVectorFailures(f, VarkaMatrixRuns.BASE).size();
      assertTrue(f.logNull() ? n > 0 : n == 0, f.name() + " under the planted null: " + n
          + " mismatches");
    }
  }

  /**
   * The {@code 2^28} test of {@code asinh} and {@code acosh} one double low: {@code asinh}'s
   * neighbouring branch answers one step away at {@code 2^28} itself and {@code acosh}'s at the
   * double below it, which the fixed vectors hold through their neighbour windows. Those two
   * must fail them, and every other function must not move.
   */
  @Test
  @DisplayName("the 2^28 test of asinh and acosh one double low fails the fixed vectors")
  void edgeOf2p28IsCaught() {
    assumeTrue(Lane.emitLanes(VarkaMatrixRuns.BASE, Lane.DOUBLE) != 0, "no baked lane count");
    for (Fn f : functions(FloatingFault.MATH_EDGE_2P28)) {
      int n = fixedVectorFailures(f, VarkaMatrixRuns.BASE).size();
      boolean planted = f.name().equals("asinh") || f.name().equals("acosh");
      assertTrue(planted ? n > 0 : n == 0, f.name() + " under the planted edge: " + n
          + " mismatches");
    }
  }

  @Test
  @DisplayName("each inverse hyperbolic tree fits the chain cap up to the operand height the "
      + "plan counts, and no further")
  void inverseTreesFitTheChainCap() {
    // The cap is pinned: the option matrix also runs maxChainDepth=32, which admits deeper trees.
    VarkaEmitOptions options =
        VarkaMatrixRuns.BASE.withMaxChainDepth(VarkaEmitBudget.MAX_CHAIN_DEPTH);
    assumeTrue(Lane.emitLanes(options, Lane.DOUBLE) != 0, "no baked lane count");
    // Height does not depend on a literal's value, so one slot serves every literal.
    DoubleFunction<VarkaVectorIR> slot = v -> lit(0);
    var trees = new LinkedHashMap<String, UnaryOperator<VarkaVectorIR>>();
    trees.put("asinh", x -> VarkaMathHyperbolic.asinh(x, slot, FloatingFault.NONE));
    trees.put("acosh", x -> VarkaMathHyperbolic.acosh(x, slot, FloatingFault.NONE));
    trees.put("atanh", x -> VarkaMathHyperbolic.atanh(x, slot));
    var deepest = new ArrayList<String>();
    trees.forEach((name, build) -> {
      // The operand grows one sum a step: height 0, 1, 2 and so on.
      VarkaVectorIR operand = X;
      int height = 0;
      while (height <= 20 && VarkaLoopEmitter.fitsBudgets(
          List.of(build.apply(operand)), 1, options)) {
        operand = new IntArith(IntOp.ADD, Overflow.WRAP, operand, X);
        height++;
      }
      deepest.add(name + " " + (height - 1));
    });
    assertEquals(List.of("asinh 3", "acosh 4", "atanh 12"), deepest);
  }

  // -------------------------------------------------------------------------------------------
  // No allocation a batch
  // -------------------------------------------------------------------------------------------

  /**
   * The per-lane call keeps the vector in registers: a kernel compiled by C2 allocates nothing a
   * batch, where a vector boxed around the scalar call would allocate one object a lane. The
   * kernel is warmed until a measured window stays under the sampler's allowance, a few times at
   * most.
   */
  @Test
  @Order(1)
  @DisplayName("a warmed per-lane call kernel allocates nothing a batch")
  void noAllocationPerBatch() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    // First, at the preferred species alone: a second species in the JVM boxes every vector.
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    assertNoAllocation(FUNCTIONS.get(0));
  }

  /**
   * The same window over the two-operand call {@code MathBinary}, through {@code Math.pow}: the
   * planted other class's method. {@code StrictMath.pow}, the method Spark calls, allocates about
   * 96 bytes of {@code double[]} a call itself on JDK 25, in a plain scalar loop as in a kernel
   * ({@code m8/results/VARKA-358-pow-allocation.txt}), so its kernel cannot pass the window; the
   * intrinsic {@code Math.pow} on x86 allocates nothing, so this window holds the emitter's shape,
   * the two vectors kept in registers around the call, and not the called method.
   */
  @Test
  @Order(2)
  @DisplayName("a warmed two-operand call kernel allocates nothing a batch")
  void noAllocationPerBatchTwoOperands() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    // The call is unrolled over the baked double lanes as the finish is; where none is baked
    // the emit refuses the shape by design (NO_BAKED_LANES_FOR_A_CALL), and its window is not
    // the emitter's to measure.
    assumeTrue(VarkaMathPort.bakesCallLanes(VarkaMatrixRuns.BASE),
        "no baked double lane count for the call");
    assumeTrue(VarkaHostIsa.isX86(System.getProperty("os.arch")), "Math.pow is the x86 stub");
    assertNoAllocation(
        FUNCTIONS.stream().filter(f -> f.name().equals("pow")).findFirst().orElseThrow(),
        VarkaMatrixRuns.BASE.withFloatingFault(VarkaEmitOptions.FloatingFault.MATH_OTHER_CLASS));
  }

  private static void assertNoAllocation(Fn f) {
    assertNoAllocation(f, VarkaMatrixRuns.BASE, null);
  }

  private static void assertNoAllocation(Fn f, VarkaEmitOptions options) {
    assertNoAllocation(f, options, null);
  }

  /**
   * The window: {@code f}'s kernel over {@code rows} rows a batch, warmed until a measured window
   * stays under the sampler's allowance. Column {@code c}'s values start at {@code starts[c]}
   * (or {@code c} where {@code starts} is null) and rise by {@code 0.001} a row.
   */
  private static void assertNoAllocation(Fn f, VarkaEmitOptions options, double[] starts) {
    var loaded = VarkaEmitterFixtures.load(
        VarkaEmitterFixtures.emit(List.of(f.root()), f.columns(), f.lits().length, options));
    try (Arena arena = Arena.ofConfined()) {
      int rows = 1024;
      long[] data = new long[f.columns()];
      for (int c = 0; c < f.columns(); c++) {
        MemorySegment in = VarkaEmitterFixtures.alloc(arena, rows * 8L);
        double start = starts == null ? c : starts[c];
        for (int i = 0; i < rows; i++) {
          in.set(ValueLayout.JAVA_DOUBLE, i * 8L, start + i * 0.001);
        }
        data[c] = in.address();
      }
      Output out = VarkaEmitterFixtures.makeLongOutput(arena, rows);
      VarkaFusedKernel kernel = loaded.kernel();
      // The arguments built once, so that the window measures the kernel alone.
      long[] validity = new long[f.columns()];
      int[] nulls = new int[f.columns()];
      long[] outData = {out.data().address()};
      long[] outValidity = {out.validity().address()};
      int[] ints = new int[0];
      long[] longs = f.lits();
      long scratch = VarkaEmitterTestSupport.scratch(kernel, rows);
      long allocated = Long.MAX_VALUE;
      int batches = 2000;
      for (int round = 0; round < 6 && VarkaAllocationSampler.suspect(allocated,
          rows * batches); round++) {
        for (int b = 0; b < 20000; b++) {
          kernel.run(data, validity, nulls, outData, outValidity, ints, longs, rows, scratch);
        }
        long before = VarkaAllocationSampler.allocatedBytes();
        for (int b = 0; b < batches; b++) {
          kernel.run(data, validity, nulls, outData, outValidity, ints, longs, rows, scratch);
        }
        allocated = VarkaAllocationSampler.allocatedBytes() - before;
      }
      assertTrue(!VarkaAllocationSampler.suspect(allocated, rows * batches),
          f.name() + ": " + allocated + " bytes over " + batches + " batches of " + rows
              + " rows, " + (double) allocated / ((long) rows * batches) + " a row");
    } finally {
      loaded.loader().release();
    }
  }

  /**
   * pow's port on its common path: L19 admits every row of the window, so the finish's per-lane
   * {@code StrictMath.pow} is never called and the kernel allocates nothing a batch. The bytes
   * {@code StrictMath.pow} itself allocates on a finished lane are the "before" of
   * {@code m8/results/VARKA-358-pow-allocation.txt}; the port's common path is the "after".
   */
  @Test
  @Order(3)
  @DisplayName("pow's port kernel allocates nothing a batch on the common path")
  void powPortAllocatesNothing() {
    assumeTrue(VarkaAllocationSampler.supported(), "thread allocation accounting unavailable");
    assumeTrue(VarkaMathPort.answersSparksCall(MathFn.POW), "pow's port is not exact here");
    assumeTrue(VarkaMathPort.bakesLongLanes(VarkaMatrixRuns.BASE), "no baked long lane count");
    // The compiler declines the port where the host's 64-bit masks fall back, on x86 at two long
    // lanes or fewer (VARKA-636): every blend the port makes would box, and the call is kept.
    assumeTrue(!VarkaKernelPlan.twoLaneMasksFallBack(VarkaHostIsa.host()),
        "the compiler keeps the call where 64-bit masks fall back");
    assumeTrue(VarkaMatrixRuns.BASE.lanesOverride() == 0, "a lane count other than the host's");
    double[] starts = {1.5, 3.25};
    // L19 admits every row: x positive, normal and not 1; y away from its specials and below
    // 2^31 in size; and z = y log2(x) in (0, 6), inside lines 266 and 272 with a normal result.
    // The window's 1024 rows are valueAt's, which assertNoAllocation builds.
    for (int i = 0; i < 1024; i++) {
      double x = starts[0] + i * 0.001;
      double y = starts[1] + i * 0.001;
      double z = y * StrictMath.log(x) / StrictMath.log(2.0);
      assertTrue(Double.isFinite(x) && x > 0.0 && x != 1.0, "x " + x);
      assertTrue(Double.isFinite(y) && y != 0.0 && y != 1.0 && y != -1.0 && y != 2.0
          && y != 0.5 && Math.abs(y) < 0x1p31, "y " + y);
      assertTrue(z > 0.0 && z < 6.0, "z " + z);
    }
    assertNoAllocation(compiledPort("pow(x, y)", MathFn.POW, (c, y) -> StrictMath.pow(c, y), 2,
        Domain.POW), portOptions(), starts);
  }
}
