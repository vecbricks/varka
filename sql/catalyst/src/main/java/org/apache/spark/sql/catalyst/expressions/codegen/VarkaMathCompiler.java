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
package org.apache.spark.sql.catalyst.expressions.codegen;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import javax.annotation.Nullable;

import scala.util.control.NonFatal;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelPlan;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLoopEmitter;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathDomain;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathHyperbolic;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPortFlag;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

import org.apache.spark.sql.catalyst.expressions.Acos;
import org.apache.spark.sql.catalyst.expressions.Acosh;
import org.apache.spark.sql.catalyst.expressions.Asin;
import org.apache.spark.sql.catalyst.expressions.Asinh;
import org.apache.spark.sql.catalyst.expressions.Atan;
import org.apache.spark.sql.catalyst.expressions.Atan2;
import org.apache.spark.sql.catalyst.expressions.Atanh;
import org.apache.spark.sql.catalyst.expressions.Cbrt;
import org.apache.spark.sql.catalyst.expressions.Cos;
import org.apache.spark.sql.catalyst.expressions.Cosh;
import org.apache.spark.sql.catalyst.expressions.Cot;
import org.apache.spark.sql.catalyst.expressions.Csc;
import org.apache.spark.sql.catalyst.expressions.EulerNumber;
import org.apache.spark.sql.catalyst.expressions.Exp;
import org.apache.spark.sql.catalyst.expressions.Expm1;
import org.apache.spark.sql.catalyst.expressions.Expression;
import org.apache.spark.sql.catalyst.expressions.Hypot;
import org.apache.spark.sql.catalyst.expressions.Literal;
import org.apache.spark.sql.catalyst.expressions.Log;
import org.apache.spark.sql.catalyst.expressions.Log10;
import org.apache.spark.sql.catalyst.expressions.Log1p;
import org.apache.spark.sql.catalyst.expressions.Log2;
import org.apache.spark.sql.catalyst.expressions.Logarithm;
import org.apache.spark.sql.catalyst.expressions.Pow;
import org.apache.spark.sql.catalyst.expressions.Sec;
import org.apache.spark.sql.catalyst.expressions.Sin;
import org.apache.spark.sql.catalyst.expressions.Sinh;
import org.apache.spark.sql.catalyst.expressions.Tan;
import org.apache.spark.sql.catalyst.expressions.Tanh;

/**
 * The math family (VARKA-345): Spark's 27 math functions over {@code DOUBLE} operands, the 26
 * classes of {@code mathExpressions.scala} that compute them ({@code log} with one argument and
 * with two are both {@link Logarithm}, {@code ln} is {@link Log}).
 *
 * <p>By default each function fuses bit for bit Spark's answer, in an exact form its row of the
 * plan defines ({@code VARKA-345.md} 2.1); with
 * {@code spark.sql.codegen.varka.math.ulpContract.enabled} a function may instead take the vector
 * math library within a contracted bound (2.5). The family claims each class so that
 * {@code floatingDecline} lets it through, and a function not yet built declines naming the row
 * that fuses it - 356 the trigonometric functions, 357 the hyperbolic ones, 358 the exponential,
 * logarithmic, power and root ones, 751 {@code hypot} ({@code VARKA-356.md} 2.1).
 *
 * <p>Fused: {@code sin}, {@code cos}, {@code tan}, {@code asin}, {@code acos} and {@code atan},
 * each a {@link MathUnary} whose lanes call the method Spark's code calls (for the inverse
 * three, {@code java.lang.Math}'s, which on JDK 25 is fdlibm's); {@code asin}, {@code acos} and
 * {@code atan} take their fdlibm ports under {@code mathPortAsin}, {@code mathPortAcos} and
 * {@code mathPortAtan}, and {@code sin} and {@code cos} Intel's ports under {@code mathPortSin}
 * and {@code mathPortCos}, on by default on an x86 JDK 25 whose probe agrees, at AVX-512 or an
 * unknown level (rows 774d, 774e) ({@link #portOrCall}); and {@code sec}, {@code csc} and
 * {@code cot} as Spark writes them, {@code 1 / Math.cos(c)} and the rest: Java's division of
 * doubles, never Spark's {@code Divide}, so a zero divisor answers an infinity and is
 * no null, which is the floating division in {@code WRAP} over the call.
 *
 * <p>{@code atan2} (row 356) fuses as its fdlibm port ({@link #atan2}), which {@code mathPortAtan2}
 * turns on by default (row 750), and with the flag off as Spark writes it, a two-operand call of
 * {@code Math.atan2} over each operand plus {@code 0.0} ({@link VarkaMathDomain#atan2}).
 *
 * <p>{@code hypot} (row 751) has no per-lane call arm: it fuses only as its fdlibm port, under
 * {@code mathPortHypot}, on by default ({@link #hypot}), and declines naming the reason
 * otherwise.
 *
 * <p>Row 358's functions but {@code hypot} fuse the same way: {@code pow} as a two-operand call
 * ({@link MathBinary}) of {@code StrictMath.pow}, the method Spark's code names, fdlibm's weak
 * branch included, and its fdlibm port under {@code mathPortPow}; {@code exp}, {@code expm1} and
 * {@code cbrt} as a call; {@code ln},
 * {@code log10}, {@code log1p} and {@code log} with one argument as a call under Spark's domain
 * null ({@link VarkaMathDomain}); {@code exp}, {@code expm1}, {@code ln}, {@code log10} and
 * {@code log1p} take their fdlibm ports under their flags ({@link #portOrCall},
 * {@link #logOf}), the port substituting the arithmetic under the null where the function has
 * one; {@code mathPortLog} gates the {@code LOG} node, so it reaches {@code log2} and
 * {@code log(b, x)} too. {@code log2} and {@code log} with a base as Spark writes them,
 * {@code StrictMath.log(c) / StrictMath.log(2)} and {@code StrictMath.log(x) / StrictMath.log(b)},
 * each logarithm under its null and the divide Java's, a constant divisor folded to the double
 * Spark computes a row. {@code sinh}, {@code cosh} and {@code tanh} (row 357) fuse as a call of
 * {@code java.lang.Math}'s methods, the class Spark's code names; {@code sinh} and {@code cosh}
 * take their fdlibm ports under their flags ({@link #portOrCall}), {@code tanh} too, though on
 * x86 the call stays whatever its flag says; {@code asinh}, {@code acosh} and {@code atanh}
 * (row 357) fuse as Spark writes them, blends over {@code StrictMath.log}, {@code log1p} and
 * the square root ({@link VarkaMathHyperbolic}).
 */
final class VarkaMathCompiler {

  private VarkaMathCompiler() {
  }

  /** A math function's SQL name and the row of the milestone plan that fuses it. */
  record Owner(String function, int row) {
    /** The reason the function declines with until its row lands. */
    String reason() {
      return function + " is row " + row + "'s: not fused yet";
    }
  }

  /**
   * The 26 classes and their functions' owners, in the order of {@code VARKA-356.md} 2.1. A table
   * of classes rather than a {@code switch}, so that {@code VarkaCoverageSuite}'s scan of this
   * file counts as admitted only the classes {@link #arm} lowers. {@code VarkaMathCompilerSuite}
   * holds the hand-written lists of the functions' names to it.
   */
  static final List<Map.Entry<Class<? extends Expression>, Owner>> OWNERS = List.of(
      Map.entry(Sin.class, new Owner("sin", 356)),
      Map.entry(Cos.class, new Owner("cos", 356)),
      Map.entry(Tan.class, new Owner("tan", 356)),
      Map.entry(Asin.class, new Owner("asin", 356)),
      Map.entry(Acos.class, new Owner("acos", 356)),
      Map.entry(Atan.class, new Owner("atan", 356)),
      Map.entry(Atan2.class, new Owner("atan2", 356)),
      Map.entry(Sec.class, new Owner("sec", 356)),
      Map.entry(Csc.class, new Owner("csc", 356)),
      Map.entry(Cot.class, new Owner("cot", 356)),
      Map.entry(Sinh.class, new Owner("sinh", 357)),
      Map.entry(Cosh.class, new Owner("cosh", 357)),
      Map.entry(Tanh.class, new Owner("tanh", 357)),
      Map.entry(Asinh.class, new Owner("asinh", 357)),
      Map.entry(Acosh.class, new Owner("acosh", 357)),
      Map.entry(Atanh.class, new Owner("atanh", 357)),
      Map.entry(Exp.class, new Owner("exp", 358)),
      Map.entry(Expm1.class, new Owner("expm1", 358)),
      Map.entry(Log.class, new Owner("ln", 358)),
      Map.entry(Logarithm.class, new Owner("log", 358)),
      Map.entry(Log10.class, new Owner("log10", 358)),
      Map.entry(Log1p.class, new Owner("log1p", 358)),
      Map.entry(Log2.class, new Owner("log2", 358)),
      Map.entry(Pow.class, new Owner("pow", 358)),
      Map.entry(Hypot.class, new Owner("hypot", 751)),
      Map.entry(Cbrt.class, new Owner("cbrt", 358)));

  /**
   * The function {@code e} computes and its row, or empty for a node that is not one of the 26
   * classes. {@code floatingDecline} lets through exactly these. Every operand is a
   * {@code DOUBLE}: each class takes {@code DOUBLE} inputs by {@code ImplicitCastInputTypes}, so
   * the analyzer has cast any other operand before a plan reaches the compiler.
   */
  static Optional<Owner> ownerOf(Expression e) {
    for (var entry : OWNERS) {
      if (entry.getKey().isInstance(e)) {
        return Optional.of(entry.getValue());
      }
    }
    return Optional.empty();
  }

  /** The family's claim, or null. */
  static @Nullable VarkaFamilyArm arm(
      Expression e,
      VarkaSlotTable inputs,
      VarkaSlotTable literals,
      DeclineSink sink) {
    return switch (e) {
      case Sin f -> () -> portOrCall(MathFn.SIN, f.child(), inputs, literals, sink);
      case Cos f -> () -> portOrCall(MathFn.COS, f.child(), inputs, literals, sink);
      case Tan f -> () -> call(MathFn.TAN, f.child(), inputs, literals, sink);
      case Asin f -> () -> portOrCall(MathFn.ASIN, f.child(), inputs, literals, sink);
      case Acos f -> () -> portOrCall(MathFn.ACOS, f.child(), inputs, literals, sink);
      case Atan f -> () -> portOrCall(MathFn.ATAN, f.child(), inputs, literals, sink);
      case Sec f -> () -> reciprocal(MathFn.COS, f.child(), inputs, literals, sink);
      case Csc f -> () -> reciprocal(MathFn.SIN, f.child(), inputs, literals, sink);
      case Cot f -> () -> reciprocal(MathFn.TAN, f.child(), inputs, literals, sink);
      case Exp f -> () -> portOrCall(MathFn.EXP, f.child(), inputs, literals, sink);
      case Expm1 f -> () -> portOrCall(MathFn.EXPM1, f.child(), inputs, literals, sink);
      case Cbrt f -> () -> call(MathFn.CBRT, f.child(), inputs, literals, sink);
      case Sinh f -> () -> portOrCall(MathFn.SINH, f.child(), inputs, literals, sink);
      case Cosh f -> () -> portOrCall(MathFn.COSH, f.child(), inputs, literals, sink);
      case Tanh f -> () -> portOrCall(MathFn.TANH, f.child(), inputs, literals, sink);
      case Asinh f -> () -> inverseOperand(f, f.child(), inputs, literals, sink).map(v ->
          VarkaMathHyperbolic.asinh(v, d -> VarkaNodeCompiler.doubleSlot(d, sink),
              sink.floatingFault()));
      case Acosh f -> () -> inverseOperand(f, f.child(), inputs, literals, sink).map(v ->
          VarkaMathHyperbolic.acosh(v, d -> VarkaNodeCompiler.doubleSlot(d, sink),
              sink.floatingFault()));
      case Atanh f -> () -> operand(f.child(), inputs, literals, sink).map(v ->
          VarkaMathHyperbolic.atanh(v, d -> VarkaNodeCompiler.doubleSlot(d, sink)));
      case Log f -> () -> logOf(MathFn.LOG, 0.0, f.child(), inputs, literals, sink);
      case Log10 f -> () -> logOf(MathFn.LOG10, 0.0, f.child(), inputs, literals, sink);
      case Log1p f -> () -> logOf(MathFn.LOG1P, -1.0, f.child(), inputs, literals, sink);
      case Log2 f -> () -> logOf(MathFn.LOG, 0.0, f.child(), inputs, literals, sink)
          .map(v -> quotient(v, VarkaNodeCompiler.doubleSlot(StrictMath.log(2), sink)));
      case Logarithm f -> () -> logarithm(f, inputs, literals, sink);
      case Atan2 f -> () -> atan2(f, inputs, literals, sink);
      case Hypot f -> () -> hypot(f, inputs, literals, sink);
      case Pow f -> () -> portOrCall2(MathFn.POW, f.left(), f.right(), inputs, literals, sink);
      default -> ownerOf(e).<VarkaFamilyArm>map(owner -> () -> sink.decline(owner.reason(), e))
          .orElse(null);
    };
  }

  /**
   * {@code fn(x)}, a per-lane call over the double operand. The class's input type is
   * {@code DOUBLE}, so an operand of another type arrives under the analyzer's cast and fuses
   * where the floating casts family lowers it.
   */
  private static Optional<VarkaVectorIR> call(MathFn fn, Expression x, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    return operand(x, inputs, literals, sink).map(v -> new MathUnary(fn, v));
  }

  /**
   * {@code fn(x)} for the functions whose arm is the plain call: the per-lane call, or under the
   * function's flag its fdlibm port, {@link VarkaMathPort#of}, fdlibm's sequence as IR nodes
   * inline in the kernel ({@code VARKA-357.md} 12.3, {@code VARKA-358.md}, {@code VARKA-345.md}
   * 2.1). It serves {@code sinh}, {@code cosh}, {@code tanh}, {@code asin}, {@code acos},
   * {@code atan}, {@code exp} and {@code expm1}, and {@code sin} and {@code cos} (so {@code sec}
   * and {@code csc}) where the probe agrees and a lane count is baked (VARKA-774); {@code ln},
   * {@code log10} and {@code log1p} reach the same gate through {@link #logOf}, which builds
   * the port inside the log family's domain null ({@link #mathValue}). Where built, both answer
   * the bits of Spark's call in every lane ({@code VarkaMathPortSuite}, {@code
   * VarkaMathExactSuite}), so the choice is speed alone, and it is made here, where the node is
   * built, never in the emitter: the port is another tree, so it keys apart from the call by
   * construction. The call stays in four cases.
   *
   * <ul>
   *   <li>Where the function's flag is off. {@code sinh}'s, {@code exp}'s, {@code sin}'s and
   *   {@code cos}'s are also on under {@code mathPortDispatch}, which builds them as their
   *   shape-dispatched forms ({@link VarkaMathPort#sinhDispatched},
   *   {@link VarkaMathPort#expDispatched}, {@link VarkaMathPort#sinCosDispatched}). {@code
   *   sin} and {@code cos} keep the call too below {@code UseAVX} level 3 whatever the flags
   *   say ({@link #intelSinCosPays}, VARKA-774 part 774e).</li>
   *   <li>Where the port is not Spark's bits on this JVM
   *   ({@link VarkaMathPort#answersSparksCall(MathFn)}): a JDK feature version other than 25,
   *   or {@code tanh} on any host but aarch64, where {@code Math.tanh} is an Intel stub.
   *   It reads the running JVM, so each compile chooses for the host that runs the kernel.</li>
   *   <li>Where the port's blends would box: the session's host runs every 64-bit mask as the
   *   Vector API's Java fallback, x86 at two 64-bit lanes or fewer
   *   ({@code DeclineSink.twoLaneMasksFallBack}, VARKA-636), or the options bake two 64-bit
   *   lanes or fewer ({@code lanesOverride} 1 or 2), which boxes on every x86 host.</li>
   *   <li>Where the port with its operand does not fit the budgets by itself: an explicit
   *   {@code maxChainDepth} below its depth with the operand's, or {@code methodByteBudget} 0,
   *   refuses it; the check builds the port over a table of its own, so a port not taken leaves
   *   no literal in the kernel's. With {@code cse} off, a reference form, the port's shared
   *   words are expanded at each use, into methods past the byte budget HotSpot compiles, so
   *   the call stays there too.</li>
   * </ul>
   */
  // InvalidParam reads the doc's {@code sinh} as a typo for this method's sink parameter.
  @SuppressWarnings("InvalidParam")
  private static Optional<VarkaVectorIR> portOrCall(MathFn fn, Expression x,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return operand(x, inputs, literals, sink).map(
        v -> mathValue(fn, v, inputs.size(), sink));
  }

  /**
   * {@code fn(x)} over the compiled operand {@code v}: the per-lane call, or under the function's
   * flag its fdlibm port. This is the one gate {@link #portOrCall} and {@link #logOf} share, so
   * a port substituted under a domain null is chosen by the same rules as one alone. For the log
   * family {@link #logOf} wraps it in the domain null, so the port supplies the arithmetic and
   * never the null rule.
   */
  private static VarkaVectorIR mathValue(MathFn fn, VarkaVectorIR v, int numInputs,
      DeclineSink sink) {
    return portAllowed(fn,
        () -> portOf(new VarkaMathPort(new VarkaMathPort.Table()), fn, v, sink.options()),
        numInputs, sink)
        ? portOf(new VarkaMathPort(sink::longSlot), fn, v, sink.options())
        : new MathUnary(fn, v);
  }

  /**
   * The port of {@code fn} over {@code v}: its shape-dispatched form (VARKA-760) where
   * {@link #dispatches} says so, otherwise {@link VarkaMathPort#of}'s blended one.
   */
  private static VarkaVectorIR portOf(VarkaMathPort port, MathFn fn, VarkaVectorIR v,
      VarkaEmitOptions options) {
    if (!dispatches(fn, options)) {
      return port.of(fn, v);
    }
    return switch (fn) {
      case SINH -> port.sinhDispatched(v);
      case EXP -> port.expDispatched(v);
      default -> port.sinCosDispatched(fn, v);
    };
  }

  /**
   * Whether {@code fn} is built as its dispatched form: {@code sinh} (VARKA-760), {@code exp}
   * (VARKA-358g), {@code sin} and {@code cos} (VARKA-774) under {@code mathPortDispatch}, where
   * the width bakes the double lane count the finish's calls are unrolled over. An unbaked width
   * keeps the blended port, which makes no call. {@code sinh} and {@code exp} are built at level
   * 2 as at level 3: where {@link VarkaEmitOptions#convertsFallBack()} holds the body's
   * reduction forms {@code k} by {@code D2I} then {@code I2L}, two instructions on every AVX2
   * host, where the {@code D2L} the Vector API runs as its Java loop boxed (VARKA-760, 56 bytes a
   * row under {@code -XX:UseAVX=2}). {@code sin} and {@code cos} reduce through D2I and I2D,
   * which have a form at every x86 level, so they dispatch there too. None has a guard on an
   * operand literal ({@code exp} of a literal is folded by Catalyst, and the dispatch pays a
   * vector of rare lanes the common path and the calls). {@code atan2}'s dispatched form does
   * not pass through here: {@link #dispatchesAtan2} decides it, with its literal guard.
   */
  private static boolean dispatches(MathFn fn, VarkaEmitOptions options) {
    return options.mathPortDispatch() && VarkaMathPort.bakesCallLanes(options)
        && switch (fn) {
          // Whether the Vector API runs sin and cos's D2I and I2D unboxed under UseAVX 2 is for
          // CI's option matrix to show (VARKA-774).
          case SINH, EXP, SIN, COS -> true;
          default -> false;
        };
  }

  /**
   * Whether the port of {@code fn} may be substituted for the call: the flag on, the port
   * Spark's bits on this JVM, no boxing (the host's 64-bit masks fall back, or the options bake
   * two long lanes or fewer), {@code cse} on, and the port over its operands within the
   * budgets. This is the one set the unary and two-operand gates share; a caller with a decline
   * of its own, such as {@code pow}'s unbaked lane count or its literal guard, applies it beside
   * this one.
   */
  private static boolean portAllowed(MathFn fn, Supplier<VarkaVectorIR> port, int numInputs,
      DeclineSink sink) {
    VarkaEmitOptions options = sink.options();
    return flagged(fn, options) && VarkaMathPort.answersSparksCall(fn)
        && (!VarkaMathPort.finishesByCall(fn) || VarkaMathPort.bakesCallLanes(options))
        && !sink.twoLaneMasksFallBack() && !bakesTwoLongLanes(options) && options.cse()
        && VarkaLoopEmitter.fitsBudgets(List.of(port.get()), numInputs, options);
  }

  /**
   * {@code pow(x, y)}: the per-lane call, or under {@code mathPortPow} its fdlibm port,
   * {@link VarkaMathPort#pow}, {@code e_pow.c}'s common path as IR nodes with the lanes its guard
   * names finished by a per-lane {@code StrictMath.pow} ({@link VarkaMathNodes.MathFinish}) inline
   * in the kernel ({@code VARKA-358.md} 12.3). Where built, both answer the bits of
   * {@code StrictMath.pow} in every lane ({@code VarkaPowPortSuite}, {@code VarkaMathExactSuite}),
   * so the choice is speed alone, and it is made here, where the node is built, never in the
   * emitter: the port is another tree, so it keys apart from the call by construction. The call
   * stays in the five cases below; where the width bakes no double lane count the whole shape
   * declines instead, since the call is unrolled over that count as the finish is.
   *
   * <ul>
   *   <li>Where the flag is off.</li>
   *   <li>Where the port is not Spark's bits on this JVM
   *   ({@link VarkaMathPort#answersSparksCall(MathFn)}), a JDK feature version other than 25; it
   *   reads the running JVM, so each compile chooses for the host that runs the kernel.</li>
   *   <li>Where the port's blends would box: the session's host runs every 64-bit mask as the
   *   Vector API's Java fallback ({@code DeclineSink.twoLaneMasksFallBack}, VARKA-636), or the
   *   options bake two 64-bit lanes or fewer ({@code lanesOverride} 1 or 2).</li>
   *   <li>Where an operand literal is one the guard finishes in every lane whatever the other
   *   operand is ({@link VarkaMathPort#powFinishesEveryLane}): {@code pow(x, 2.0D)} and
   *   {@code pow(x, 0.5D)} keep the call, since the port would cost the call and its vector body
   *   too.</li>
   *   <li>Where the port with its operands does not fit the budgets by itself: an explicit
   *   {@code maxChainDepth} below its depth with the operands', or {@code methodByteBudget} 0,
   *   refuses it; the check builds the port over a table of its own, so a port not taken leaves
   *   no literal in the kernel's. With {@code cse} off, a reference form, the port's shared words
   *   are expanded at each use, into methods past the byte budget HotSpot compiles, so the call
   *   stays there too.</li>
   * </ul>
   */
  private static Optional<VarkaVectorIR> portOrCall2(MathFn fn, Expression x, Expression y,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    Optional<VarkaVectorIR> left = operand(x, inputs, literals, sink);
    if (left.isEmpty()) {
      return left;
    }
    Optional<VarkaVectorIR> right = operand(y, inputs, literals, sink);
    if (right.isEmpty()) {
      return right;
    }
    VarkaEmitOptions options = sink.options();
    if (!VarkaMathPort.bakesCallLanes(options)) {
      // Neither form can be emitted without a baked lane count: the finish and the call are
      // unrolled over it, so the whole shape declines by the emitter's own reason rather than
      // building a kernel the emitter refuses (VARKA-358.md 12.3.5).
      return sink.decline(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL, x);
    }
    if (!portAllowed(fn,
            () -> new VarkaMathPort(new VarkaMathPort.Table()).pow(left.get(), right.get()),
            inputs.size(), sink)
        || VarkaMathPort.powFinishesEveryLane(literalValue(x), literalValue(y))) {
      return Optional.of(new MathBinary(fn, left.get(), right.get()));
    }
    return Optional.of(new VarkaMathPort(sink::longSlot).pow(left.get(), right.get()));
  }

  /**
   * The value of {@code e} where it is a {@code Literal} of a {@code Double}, otherwise null,
   * which {@link VarkaMathPort#powFinishesEveryLane} reads as an operand it cannot decide.
   */
  private static @Nullable Double literalValue(Expression e) {
    return e instanceof Literal l && l.value() instanceof Double value ? value : null;
  }

  /**
   * Whether the port flag of {@code fn} ({@link VarkaMathPortFlag}) is on in {@code options}, or
   * {@code mathPortDispatch} builds the function as its dispatched form ({@link #dispatches}); for
   * a port of Intel's library, only where {@link #intelSinCosPays} holds.
   */
  private static boolean flagged(MathFn fn, VarkaEmitOptions options) {
    var port = VarkaMathPortFlag.of(fn);
    if (port.isEmpty()) {
      return false;
    }
    boolean on = port.get().portFlagOn(options) || dispatches(fn, options);
    return on && (port.get().source() != VarkaMathPortFlag.Source.INTEL_LIBM
        || intelSinCosPays(options));
  }

  /**
   * Whether Intel's {@code sin} and {@code cos} ports may be built under these options: at
   * {@code UseAVX} level {@link VarkaEmitOptions#AVX512_LEVEL} or above, or where the level is
   * unknown ({@link VarkaEmitOptions#USE_AVX_UNKNOWN}: Arm, and an x86 session whose feature list
   * was not read, which keeps the port as the owner's rule says). On an AVX2 host the
   * port lost to the call: the haversine query measured 117.6 ns/row against Spark's 90.4 on an
   * EPYC 7763, and 55.4 against 53.1 on a laptop forced to {@code -XX:UseAVX=2}, but 21.1
   * against 53.3 on the same laptop with AVX-512 at the same 256 bits, so the instruction set
   * decides, not the width (VARKA-774 part 774e, the owner's decision of 20 December 2026). Below
   * the level the call stays, whatever {@code mathPortSin}, {@code mathPortCos} and
   * {@code mathPortDispatch} say.
   */
  static boolean intelSinCosPays(VarkaEmitOptions options) {
    return options.levelUnknown() || options.useAVX() >= VarkaEmitOptions.AVX512_LEVEL;
  }

  /**
   * Whether {@code options} bake two 64-bit lanes or fewer: a {@code lanesOverride} of 1 or 2,
   * the lane count of the kernel's drive lane, which is the long lane for a port.
   */
  private static boolean bakesTwoLongLanes(VarkaEmitOptions options) {
    return options.lanesOverride() != 0 && options.lanesOverride() <= 2;
  }

  /**
   * {@code hypot(x, y)}: its fdlibm port, {@link VarkaMathPort#hypot}, {@code e_hypot.c}'s
   * sequence as IR nodes inline in the kernel ({@code VARKA-751.md}), or a decline. Unlike
   * {@code pow} and the inverse trigonometric functions there is no per-lane call to keep:
   * the row path is the only other form, so every case that keeps a call elsewhere declines
   * the shape here, each with its reason.
   *
   * <ul>
   *   <li>Where {@code mathPortHypot} is off; it is on by default, since the port measures
   *   faster than the row path on the EPYC runners ({@code VARKA-357.md} 12.6, row 751).</li>
   *   <li>Where the port is not Spark's bits on this JVM
   *   ({@link VarkaMathPort#hypotAnswersSparksCall()}), a JDK feature version other than 25,
   *   where {@code Math.hypot} is {@code StrictMath.hypot}; it reads the running JVM.</li>
   *   <li>Where the port's blends would box: the session's host runs every 64-bit mask as the
   *   Vector API's Java fallback ({@code DeclineSink.twoLaneMasksFallBack}, VARKA-636), or the
   *   options bake two 64-bit lanes or fewer ({@code lanesOverride} 1 or 2).</li>
   *   <li>Where {@code cse} is off, a reference form that expands the port's shared words at
   *   each use, into methods past the byte budget HotSpot compiles, or where the port with its
   *   operands does not fit the budgets by itself: an explicit {@code maxChainDepth} below its
   *   depth with the operands', or {@code methodByteBudget} 0. The check builds the port over a
   *   table of its own, so a port not taken leaves no literal in the kernel's.</li>
   * </ul>
   */
  private static Optional<VarkaVectorIR> hypot(Hypot f, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    VarkaEmitOptions options = sink.options();
    if (!VarkaMathPortFlag.HYPOT.portFlagOn(options)) {
      return sink.decline("hypot fuses only as its port, and mathPortHypot is off (row 751)", f);
    }
    if (!VarkaMathPort.hypotAnswersSparksCall()) {
      return sink.decline("hypot's port is Spark's bits on JDK 25 only", f);
    }
    if (sink.twoLaneMasksFallBack() || bakesTwoLongLanes(options)) {
      return sink.decline("hypot's port would box its blends at two 64-bit lanes", f);
    }
    if (!options.cse()) {
      return sink.decline("hypot's port needs cse: its shared words would be expanded at each "
          + "use", f);
    }
    Optional<VarkaVectorIR> left = operand(f.left(), inputs, literals, sink);
    if (left.isEmpty()) {
      return left;
    }
    Optional<VarkaVectorIR> right = operand(f.right(), inputs, literals, sink);
    if (right.isEmpty()) {
      return right;
    }
    if (!VarkaLoopEmitter.fitsBudgets(List.of(new VarkaMathPort(new VarkaMathPort.Table())
        .hypot(left.get(), right.get())), inputs.size(), options)) {
      return sink.decline("hypot's port does not fit the budgets", f);
    }
    return Optional.of(new VarkaMathPort(sink::longSlot).hypot(left.get(), right.get()));
  }

  /**
   * Spark's {@code atan2(y, x)}: under {@code mathPortAtan2}, on by default since row 750, its
   * fdlibm port, or the per-lane call over each operand plus {@code 0.0} with the flag off;
   * the port is {@link VarkaMathPort#atan2}, {@code e_atan2.c}'s
   * quadrants and its {@code atan} as IR nodes over the same operands inline in the kernel
   * ({@code VARKA-357.md} 12.3). Where built, both answer the bits of {@code Math.atan2} in every
   * lane ({@code VarkaMathPortSuite}, {@code VarkaMathExactSuite}), so the choice is speed alone,
   * and it is made here, where the node is built, never in the emitter: the port is another tree,
   * so it keys apart from the call by construction. The call stays in the same cases as
   * {@link #portOrCall2}'s, its two-operand form's:
   *
   * <ul>
   *   <li>Where the function's flag is off.</li>
   *   <li>Where the port is not Spark's bits on this JVM
   *   ({@link VarkaMathPort#answersSparksCall(MathFn)}), a JDK feature version other than 25.</li>
   *   <li>Where the port's blends would box: the session's host runs every 64-bit mask as the
   *   Vector API's Java fallback ({@code DeclineSink.twoLaneMasksFallBack}, VARKA-636), or the
   *   options bake two 64-bit lanes or fewer ({@code lanesOverride} 1 or 2).</li>
   *   <li>Where the port with its operands does not fit the budgets by itself: an explicit
   *   {@code maxChainDepth} below its depth with the operands', or {@code methodByteBudget} 0,
   *   refuses it; the check builds the port over a table of its own, so a port not taken leaves no
   *   literal in the kernel's. With {@code cse} off, a reference form, the port's shared words
   *   are expanded at each use, into methods past the byte budget HotSpot compiles, so the call
   *   stays there too.</li>
   * </ul>
   *
   * Under {@code mathPortDispatch} the port is built as its dispatched form instead
   * ({@link #dispatchesAtan2}): the general path in every lane and {@code Math.atan2} over the
   * zero, infinite and NaN lanes only (VARKA-784e), the same bits.
   *
   * Where the width bakes no double lane count neither form can be emitted, both being unrolled
   * over it, so the whole shape declines by the emitter's own reason, as {@code pow}'s gate does.
   * The {@code + 0.0} sums are kept either way: the port takes {@code mathPortAtan2}'s operands as
   * Spark's call does, so a {@code -0.0} argument reaches it {@code +0.0}. {@link
   * VarkaEmitOptions.FloatingFault#MATH_ATAN2_BARE}, the test hook, keeps the bare call.
   */
  private static Optional<VarkaVectorIR> atan2(Atan2 f, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    Optional<VarkaVectorIR> y = operand(f.left(), inputs, literals, sink);
    if (y.isEmpty()) {
      return y;
    }
    Optional<VarkaVectorIR> x = operand(f.right(), inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    VarkaEmitOptions options = sink.options();
    if (options.floatingFault() == VarkaEmitOptions.FloatingFault.MATH_ATAN2_BARE) {
      return Optional.of(new MathBinary(MathFn.ATAN2, y.get(), x.get()));
    }
    // Spark's `Math.atan2(y + 0.0, x + 0.0)`, over the same two sums the call form takes.
    VarkaVectorIR zero = VarkaNodeCompiler.doubleSlot(0.0, sink);
    VarkaVectorIR yPlus = new IntArith(IntOp.ADD, Overflow.WRAP, y.get(), zero);
    VarkaVectorIR xPlus = new IntArith(IntOp.ADD, Overflow.WRAP, x.get(), zero);
    if (!VarkaMathPort.bakesCallLanes(options)) {
      // Neither form can be emitted without a baked lane count: both are unrolled over it, so
      // the whole shape declines by the emitter's own reason rather than building a kernel the
      // emitter refuses (VARKA-358.md 12.3.5).
      return sink.decline(VarkaKernelPlan.NO_BAKED_LANES_FOR_A_CALL, f.left());
    }
    boolean dispatched = dispatchesAtan2(options, f);
    if (!(flagged(MathFn.ATAN2, options) || dispatched)
        || !VarkaMathPort.answersSparksCall(MathFn.ATAN2)
        || sink.twoLaneMasksFallBack() || bakesTwoLongLanes(options) || !options.cse()
        || !VarkaLoopEmitter.fitsBudgets(
            List.of(atan2Of(new VarkaMathPort(new VarkaMathPort.Table()), dispatched, yPlus,
                xPlus)),
            inputs.size(), options)) {
      return Optional.of(new MathBinary(MathFn.ATAN2, yPlus, xPlus));
    }
    return Optional.of(atan2Of(new VarkaMathPort(sink::longSlot), dispatched, yPlus, xPlus));
  }

  /**
   * The port of {@code atan2} over the operands: its shape-dispatched form (VARKA-784e) where
   * {@code dispatched}, otherwise {@link VarkaMathPort#atan2}'s blended one.
   */
  private static VarkaVectorIR atan2Of(VarkaMathPort port, boolean dispatched,
      VarkaVectorIR y, VarkaVectorIR x) {
    return dispatched ? port.atan2Dispatched(y, x) : port.atan2(y, x);
  }

  /**
   * Whether {@code atan2} is built as its dispatched form ({@link VarkaMathPort#atan2Dispatched}):
   * under {@code mathPortDispatch}, where the width bakes the double lane count the finish's calls
   * are unrolled over (an unbaked width has declined the shape already), and where no operand
   * literal makes the finish call in every lane ({@link VarkaMathPort#atan2FinishesEveryLane}),
   * which the blended port, a few blends over a constant, answers at less. The option stands for
   * {@code mathPortAtan2}, as it does for {@code sinh}'s flag, so the form is built with the
   * flag off too; the port's other gates ({@link #portAllowed}'s set) apply to it as to the
   * blended one. No level keeps the call, as with {@code sinh}'s (VARKA-761c).
   */
  private static boolean dispatchesAtan2(VarkaEmitOptions options, Atan2 f) {
    return options.mathPortDispatch() && VarkaMathPort.bakesCallLanes(options)
        && !VarkaMathPort.atan2FinishesEveryLane(literalValue(f.left()), literalValue(f.right()));
  }

  /**
   * The operand {@code x} of {@code asinh} or {@code acosh}, {@code f}, or a decline where C2
   * lowers no mask of the double lane (VARKA-689). {@code atanh} was timed slower under a
   * {@code max} alone, by the cost of handing its batch over, and keeps its kernel.
   */
  private static Optional<VarkaVectorIR> inverseOperand(Expression f, Expression x,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return sink.declinesTwoLaneChecks()
        ? sink.decline(VarkaKernelPlan.TWO_LANE_INVERSE_HYPERBOLIC_REASON, f)
        : operand(x, inputs, literals, sink);
  }

  /** The double operand of a math function, compiled; a value on another lane declines. */
  private static Optional<VarkaVectorIR> operand(Expression x, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    Optional<VarkaVectorIR> operand = VarkaNodeCompiler.compileNode(x, inputs, literals, sink);
    if (operand.isPresent() && operand.get().laneType() != LaneType.DOUBLE) {
      return sink.decline("a math operand computed on the " + operand.get().laneType()
          + " lane", x);
    }
    return operand;
  }

  /**
   * {@code fn(x)} under Spark's domain null, null where {@code x <= asymptote}: {@code 0.0} for
   * {@code ln}, {@code log10} and {@code log2}, {@code -1.0} for {@code log1p}
   * ({@code UnaryLogExpression.yAsymptote}). That null is a mask, so it declines where C2 lowers
   * none of the double lane (VARKA-689).
   */
  private static Optional<VarkaVectorIR> logOf(MathFn fn, double asymptote, Expression x,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    if (sink.declinesTwoLaneChecks()) {
      return sink.decline(VarkaKernelPlan.TWO_LANE_LOGARITHM_REASON, x);
    }
    return operand(x, inputs, literals, sink).map(v -> VarkaMathDomain.nullAtOrBelow(fn, v,
        VarkaNodeCompiler.doubleSlot(asymptote, sink), mathValue(fn, v, inputs.size(), sink),
        sink.floatingFault()));
  }

  /** Java's {@code /} on doubles: the bare IEEE quotient, a zero divisor an infinity. */
  private static VarkaVectorIR quotient(VarkaVectorIR dividend, VarkaVectorIR divisor) {
    return new IntArith(IntOp.DIV, Overflow.WRAP, dividend, divisor);
  }

  /**
   * Spark's {@code log}: with {@code EulerNumber} on the left, as {@code log(x)} parses,
   * {@code StrictMath.log(x)} under its null and no divide, as Spark's code generator writes it;
   * otherwise {@code StrictMath.log(x) / StrictMath.log(b)}, null where either operand is at or
   * below {@code 0.0}, which is each logarithm's null carried through the divide. A constant base
   * folds: {@code StrictMath.log(b)} computed here is the double Spark computes a row, and a base
   * at or below {@code 0.0} or null, which nulls every row, declines. So does a base whose
   * evaluation throws, which the row engine raises if a row reaches it. A base folded from
   * {@code EulerNumber} by the optimizer divides by {@code StrictMath.log(Math.E)}, as Spark's code
   * does then.
   */
  private static Optional<VarkaVectorIR> logarithm(Logarithm f, VarkaSlotTable inputs,
      VarkaSlotTable literals, DeclineSink sink) {
    Expression base = f.left();
    if (base instanceof EulerNumber) {
      return logOf(MathFn.LOG, 0.0, f.right(), inputs, literals, sink);
    }
    if (base.foldable()) {
      Object b;
      try {
        b = base.eval(null);
      } catch (Throwable failed) {
        // A base the optimizer left unfolded because its evaluation fails (an ANSI cast in a
        // branch no row takes): the row engine raises it, or never reaches it.
        if (!NonFatal.apply(failed)) {
          throw failed;
        }
        return sink.decline("a log base whose evaluation fails", base);
      }
      if (b == null) {
        return sink.decline("a log with a null base, null on every row", base);
      }
      double v = (Double) b;
      if (v <= 0.0) {
        return sink.decline("a log with a constant base at or below 0.0, null on every row",
            base);
      }
      return logOf(MathFn.LOG, 0.0, f.right(), inputs, literals, sink)
          .map(x -> quotient(x, VarkaNodeCompiler.doubleSlot(StrictMath.log(v), sink)));
    }
    Optional<VarkaVectorIR> x = logOf(MathFn.LOG, 0.0, f.right(), inputs, literals, sink);
    if (x.isEmpty()) {
      return x;
    }
    return logOf(MathFn.LOG, 0.0, base, inputs, literals, sink).map(b -> quotient(x.get(), b));
  }

  /**
   * {@code 1 / fn(x)}, Spark's {@code sec}, {@code csc} and {@code cot}: Java's {@code /} on
   * doubles, the literal {@code 1} on the left as Spark writes it, so {@code csc(0.0)} is
   * {@code +inf} and {@code csc(-0.0)} {@code -inf}.
   */
  private static Optional<VarkaVectorIR> reciprocal(MathFn fn, Expression x,
      VarkaSlotTable inputs, VarkaSlotTable literals, DeclineSink sink) {
    return operand(x, inputs, literals, sink).map(v -> quotient(
        VarkaNodeCompiler.doubleSlot(1.0, sink),
        mathValue(fn, v, inputs.size(), sink)));
  }
}
