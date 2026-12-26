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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.FloatingFault;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.NullValue;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathBinary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The log family's domain null (VARKA-358, {@code VARKA-356.md} 2.3): Spark's {@code ln},
 * {@code log10}, {@code log1p}, {@code log2} and {@code log} answer null where the operand is at or
 * below an asymptote ({@code if (c <= 0.0) isNull = true}, {@code -1.0} for {@code log1p}) and
 * otherwise its value, the {@code StrictMath} call or, under its flag, the fdlibm port
 * ({@code VarkaMathCompiler.logOf}). Java's {@code <=}, so {@code -0.0} is null and a NaN is not:
 * a NaN operand reaches the value, which answers a NaN.
 *
 * <p>The null is composed from nodes the emitter already lowers, rather than carried by a field of
 * {@link MathUnary}: {@code IfElse(x <= t, NULL, value)}, the compare the IEEE one
 * ({@link CompareOp#IEEE_LE}), which is Java's on every input. A null operand makes the compare
 * unknown, so its lane takes the value, whose validity is the operand's: null, as in Spark. Every
 * lane computes, a null lane's too, as every per-lane call does; the call is pure and the blend
 * discards what such a lane answers.
 */
public final class VarkaMathDomain {

  private VarkaMathDomain() {
  }

  /**
   * {@code fn(x)}, null where {@code x <= threshold}; {@code threshold} a {@code DOUBLE} literal
   * slot holding Spark's asymptote; {@code fault} the emission's planted floating fault, which
   * {@link FloatingFault#MATH_DOMAIN_LT} makes the compare {@code <}.
   */
  public static VarkaVectorIR nullAtOrBelow(MathFn fn, VarkaVectorIR x,
      VarkaVectorIR threshold, FloatingFault fault) {
    if (!fn.laneCall()) {
      throw VarkaErrors.illegalArgument(fn + " has no domain null: it is a lanewise operator");
    }
    return nullAtOrBelow(fn, x, threshold, new MathUnary(fn, x), fault);
  }

  /**
   * {@code value}, null where {@code x <= threshold}: the null rule of
   * {@link #nullAtOrBelow(MathFn, VarkaVectorIR, VarkaVectorIR, FloatingFault)} over an arithmetic
   * the caller builds. A port substitutes the call's arithmetic here and never the null, so the
   * compare and the {@link NullValue} stay one definition for both forms.
   */
  public static VarkaVectorIR nullAtOrBelow(MathFn fn, VarkaVectorIR x,
      VarkaVectorIR threshold, VarkaVectorIR value, FloatingFault fault) {
    if (!fn.laneCall()) {
      throw VarkaErrors.illegalArgument(fn + " has no domain null: it is a lanewise operator");
    }
    CompareOp op = fault == FloatingFault.MATH_DOMAIN_LT ? CompareOp.IEEE_LT : CompareOp.IEEE_LE;
    return new IfElse(new Compare(op, x, threshold), new NullValue(LaneType.DOUBLE), value);
  }

  /**
   * Spark's {@code atan2}: {@code Math.atan2(y + 0.0, x + 0.0)}. {@code zero} is a
   * {@code DOUBLE} literal slot holding {@code 0.0}; the sum turns {@code -0.0} into
   * {@code +0.0} before the call, as Spark's code does, and
   * {@link FloatingFault#MATH_ATAN2_BARE} leaves it out.
   */
  public static VarkaVectorIR atan2(VarkaVectorIR y, VarkaVectorIR x, VarkaVectorIR zero,
      FloatingFault fault) {
    if (fault == FloatingFault.MATH_ATAN2_BARE) {
      return new MathBinary(MathFn.ATAN2, y, x);
    }
    return new MathBinary(MathFn.ATAN2, new IntArith(IntOp.ADD, Overflow.WRAP, y, zero),
        new IntArith(IntOp.ADD, Overflow.WRAP, x, zero));
  }
}
