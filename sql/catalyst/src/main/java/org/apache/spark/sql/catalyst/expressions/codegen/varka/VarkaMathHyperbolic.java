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

import java.util.function.DoubleFunction;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.And;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.FloatingFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The inverse hyperbolic functions (VARKA-357, {@code VARKA-357.md} 4.3): the trees of Spark's
 * {@code asinh}, {@code acosh} and {@code atanh}, each a composition of {@code StrictMath.log},
 * {@code StrictMath.log1p} and the lanewise square root over IEEE arithmetic, so the kernel
 * answers the bits Spark's code answers. The compiler and the suites build the trees through
 * this class, so a suite checks the tree the compiler emits and not a copy of it.
 *
 * <p>A kernel has no branch: each branch of Spark's code is a blend ({@link IfElse}) and every
 * branch is computed in every lane, which is harmless since the calls are pure and a lane's
 * other value is discarded. So {@code asinh} and {@code acosh} make two calls a lane, a
 * {@code log} and a {@code log1p}, where Spark's row makes one.
 *
 * <p>{@code asinh} takes {@code ax = abs(x)} and, in Spark's order: an infinity, a NaN or an
 * {@code ax} below {@code 2^-28} answers {@code x} itself (Spark's {@code copySign(ax, x)} is
 * {@code x}'s own bits); above {@code 2^28} it is {@code log(ax) + log(2.0)}; above {@code 2.0}
 * it is {@code log} of {@code 2.0 * ax + 1.0 / (sqrt(x * x + 1.0) + ax)}; otherwise
 * {@code log1p(ax + t / (1.0 + sqrt(1.0 + t)))} with {@code t = x * x}. In the last three the
 * answer is negated where {@code x < 0}. The two {@code log} branches share one call, whose
 * argument is the blend of {@code ax} and the far argument.
 *
 * <p>{@code acosh}: below {@code 1.0} the answer is a NaN; from {@code 2^28} it is
 * {@code log(x) + log(2.0)}; at {@code 1.0} it is {@code 0.0}; above {@code 2.0} it is
 * {@code log(2.0 * x - 1.0 / (x + sqrt(x * x - 1.0)))}; otherwise
 * {@code log1p(t + sqrt(2.0 * t + t * t))} with {@code t = x - 1.0}. A NaN fails every test
 * and takes the last branch, as in Spark, so each compare is written to be false on a NaN.
 *
 * <p>{@code atanh} is {@code 0.5 * (log1p(x) - log1p(-x))} with no domain null: {@code atanh(1)}
 * is {@code +inf}, {@code atanh(2)} a NaN.
 *
 * <p>A null operand makes every test unknown, so its lane takes each blend's last arm, and in
 * all three trees that chain ends in a value computed from the operand, null with it. A literal
 * answer ({@code acosh}'s NaN and zero) is taken only under a test known true.
 */
public final class VarkaMathHyperbolic {

  private VarkaMathHyperbolic() {
  }

  /** {@code 1 << 28} as Spark's code compares it, or the double below it under the plant. */
  private static double twoP28(FloatingFault fault) {
    return fault == FloatingFault.MATH_EDGE_2P28 ? Math.nextDown(0x1p28) : 0x1p28;
  }

  private static VarkaVectorIR add(VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(IntOp.ADD, Overflow.WRAP, a, b);
  }

  private static VarkaVectorIR sub(VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(IntOp.SUB, Overflow.WRAP, a, b);
  }

  private static VarkaVectorIR mul(VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(IntOp.MUL, Overflow.WRAP, a, b);
  }

  private static VarkaVectorIR div(VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(IntOp.DIV, Overflow.WRAP, a, b);
  }

  private static VarkaVectorIR sqrt(VarkaVectorIR a) {
    return new MathUnary(MathFn.SQRT, a);
  }

  /** Java's {@code a < b} on doubles: false where either side is a NaN. */
  private static Cond lt(VarkaVectorIR a, VarkaVectorIR b) {
    return new Compare(CompareOp.IEEE_LT, a, b);
  }

  /** Java's {@code a <= b} on doubles: false where either side is a NaN. */
  private static Cond le(VarkaVectorIR a, VarkaVectorIR b) {
    return new Compare(CompareOp.IEEE_LE, a, b);
  }

  /**
   * Spark's {@code ExpressionImplUtils.asinh(x)}:
   *
   * <pre>
   * ax = abs(x)
   * if (isInfinite(ax) || isNaN(ax)) w = ax
   * else if (ax &lt; 1.0 / (1 &lt;&lt; 28)) w = ax
   * else if (ax &gt; (1 &lt;&lt; 28)) w = log(ax) + log(2.0)
   * else if (ax &gt; 2.0) w = log(2.0 * ax + 1.0 / (sqrt(x * x + 1.0) + ax))
   * else { t = x * x; w = log1p(ax + t / (1.0 + sqrt(1.0 + t))) }
   * return copySign(w, x)
   * </pre>
   *
   * @param x the operand
   * @param lit makes a {@code DOUBLE} literal node of a value
   * @param fault the emission's planted fault, which {@link FloatingFault#MATH_EDGE_2P28} makes
   *     the {@code 2^28} test one double low
   */
  public static VarkaVectorIR asinh(VarkaVectorIR x, DoubleFunction<VarkaVectorIR> lit,
      FloatingFault fault) {
    VarkaVectorIR ax = new IntNeg(Overflow.WRAP, x, true);
    VarkaVectorIR one = lit.apply(1.0);
    VarkaVectorIR t = mul(x, x);
    Cond over2p28 = lt(lit.apply(twoP28(fault)), ax);
    Cond over2 = lt(lit.apply(2.0), ax);
    VarkaVectorIR farArg = add(mul(lit.apply(2.0), ax), div(one, add(sqrt(add(t, one)), ax)));
    VarkaVectorIR log = new MathUnary(MathFn.LOG, new IfElse(over2p28, ax, farArg));
    VarkaVectorIR log1p = new MathUnary(MathFn.LOG1P,
        add(ax, div(t, add(one, sqrt(add(one, t))))));
    VarkaVectorIR w = new IfElse(over2p28, add(log, lit.apply(StrictMath.log(2.0))),
        new IfElse(over2, log, log1p));
    VarkaVectorIR signed = new IfElse(lt(x, lit.apply(0.0)), new IntNeg(Overflow.WRAP, w), w);
    Cond computed = new And(le(lit.apply(0x1p-28), ax),
        lt(ax, lit.apply(Double.POSITIVE_INFINITY)));
    return new IfElse(computed, signed, x);
  }

  /**
   * Spark's {@code ExpressionImplUtils.acosh(x)}:
   *
   * <pre>
   * if (x &lt; 1.0) return NaN
   * else if (x &gt;= (1 &lt;&lt; 28)) return log(x) + log(2.0)
   * else if (x == 1.0) return 0.0
   * else if (x &gt; 2.0) return log(2.0 * x - 1.0 / (x + sqrt(x * x - 1.0)))
   * else { t = x - 1.0; return log1p(t + sqrt(2.0 * t + t * t)) }
   * </pre>
   *
   * @param x the operand
   * @param lit makes a {@code DOUBLE} literal node of a value
   * @param fault the emission's planted fault, which {@link FloatingFault#MATH_EDGE_2P28} makes
   *     the {@code 2^28} test one double low
   */
  public static VarkaVectorIR acosh(VarkaVectorIR x, DoubleFunction<VarkaVectorIR> lit,
      FloatingFault fault) {
    VarkaVectorIR one = lit.apply(1.0);
    VarkaVectorIR two = lit.apply(2.0);
    Cond atLeast2p28 = le(lit.apply(twoP28(fault)), x);
    VarkaVectorIR farArg = sub(mul(two, x), div(one, add(x, sqrt(sub(mul(x, x), one)))));
    VarkaVectorIR log = new MathUnary(MathFn.LOG, new IfElse(atLeast2p28, x, farArg));
    VarkaVectorIR t = sub(x, one);
    VarkaVectorIR log1p = new MathUnary(MathFn.LOG1P,
        add(t, sqrt(add(mul(two, t), mul(t, t)))));
    VarkaVectorIR rest = new IfElse(new Compare(CompareOp.IEEE_EQ, x, one), lit.apply(0.0),
        new IfElse(lt(two, x), log, log1p));
    return new IfElse(lt(x, one), lit.apply(Double.NaN),
        new IfElse(atLeast2p28, add(log, lit.apply(StrictMath.log(2.0))), rest));
  }

  /**
   * Spark's {@code atanh(x)}, {@code 0.5 * (StrictMath.log1p(x) - StrictMath.log1p(-x))}: the
   * bare {@code log1p}, so there is no domain null.
   *
   * @param x the operand
   * @param lit makes a {@code DOUBLE} literal node of a value
   */
  public static VarkaVectorIR atanh(VarkaVectorIR x, DoubleFunction<VarkaVectorIR> lit) {
    return mul(lit.apply(0.5), sub(new MathUnary(MathFn.LOG1P, x),
        new MathUnary(MathFn.LOG1P, new IntNeg(Overflow.WRAP, x))));
  }
}
