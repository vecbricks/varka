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

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.FloatRemainder;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.*;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorWalk.*;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.MethodTypeDesc;
import java.util.Objects;
import java.util.Set;


/**
 * The lowering of {@link FloatRemainder}: Java's {@code x % y} over doubles in lanes, by one
 * floor and one FMA ({@code VARKA-346.md} 2.5). Over {@code ax = |x|} and {@code ay = |y|}:
 *
 * <pre>
 *   ax &lt; ay        -&gt;  x                (a finite x over an infinite y too)
 *   otherwise      q  = floor(RN(ax / ay))
 *                  r0 = fma(-q, ay, ax)
 *                  r  = r0 &lt; 0 ? r0 + ay : r0
 *                  answer: bits(r) | sign(x)
 *   declines where ax &lt; inf, y != 0 and RN(ax / ay) &gt;= 2^53
 * </pre>
 *
 * <p><b>Why it is exact.</b> Below {@code 2^53} the true quotient's floor {@code qt} is a
 * double, and rounding is monotone and fixes it, so {@code q} is {@code qt} or {@code qt + 1}.
 * Since {@code ax >= ay}, the quantum of {@code ax} is at least that of {@code ay}, so
 * {@code ax - q * ay} is a multiple of {@code ay}'s quantum of magnitude at most {@code ay}: a
 * double, so the FMA is exact; where {@code q = qt + 1}, {@code r0 + ay = ax - qt * ay} is a
 * double again. {@code r} is then {@code ax % ay}, and {@code x % y} is it with {@code x}'s
 * sign, a zero included. An infinite {@code x} gives NaN through the FMA and a NaN operand
 * propagates, as Java's {@code %} does. A zero divisor answers NaN here; Spark's zero test is
 * the compiler's, around the node.
 *
 * <p>The floor of a quotient below {@code 2^52} is {@code rint} by the {@code 2^52}
 * construction ({@link VarkaRoundingLowering#emitRoundToNearest}) stepped down where it passed
 * the quotient; a quotient from {@code 2^52} up, NaN or infinite is its own floor. The FMA is
 * the lanewise {@code fma} that row 342's {@code Fma} emits, one instruction on every x86 host
 * with FMA3 and aarch64, {@code Math.fma}'s exact computation per lane elsewhere.
 */
final class VarkaFloatRemainderLowering {

  /** The scratch locals: the two operands, their magnitudes and the quotient. */
  static final int SCRATCH = 5;

  /**
   * The lane calls the node emits, which the budget weighs it by: two magnitudes, the division,
   * the floor's {@code rint} (its add and subtract of {@code 2^52}), step and blend, the FMA's
   * negation and FMA, the correction's compare, add and blend, the sign's reinterpretations, and
   * and or, the small-dividend arm's compare and blend, and the band's three compares.
   */
  static final int WEIGHT = 25;

  /** {@code 2^53}, the quotient from which the remainder declines. */
  static final double WINDOW = 0x1.0p53;

  private VarkaFloatRemainderLowering() {
  }

  /**
   * Whether the lane {@code (x, y)} is in the declined band: a finite {@code x}, a non-zero
   * {@code y} and {@code RN(|x| / |y|) >= 2^53}. The predicate the emitted guard computes, for
   * the suites that predict a kernel's declines.
   */
  static boolean inBand(double x, double y) {
    double ax = Math.abs(x);
    double ay = Math.abs(y);
    return ax < Double.POSITIVE_INFINITY && ay != 0.0 && ax / ay >= WINDOW;
  }

  /**
   * {@code x % y} per lane, the band's lanes folded into the batch's accumulator. The node's
   * word, where it owns one, is its operands' AND, stored before the band reads it.
   */
  static void emit(CodeBuilder cb, FloatRemainder n, boolean dense, Analysis analysis, Slots s,
      Set<VarkaVectorIR> computed) {
    int[] tmp = Objects.requireNonNull(s.roundTmp.get(n), "the node's scratch locals");
    int x = tmp[0];
    int y = tmp[1];
    int ax = tmp[2];
    int ay = tmp[3];
    int q = tmp[4];
    emitValue(cb, n.dividend(), dense, analysis, s, computed);
    emitValue(cb, n.divisor(), dense, analysis, s, computed);
    line(cb, analysis, n);
    if (!dense && s.ownWord.contains(n)) {
      loadWord(cb, s, Objects.requireNonNull(s.wordRef.get(n.dividend())));
      loadWord(cb, s, Objects.requireNonNull(s.wordRef.get(n.divisor())));
      cb.land();
      storeWord(cb, s, Objects.requireNonNull(s.wordRef.get(n)));
    }
    cb.astore(y);
    cb.astore(x);
    abs(cb, x, ax);
    abs(cb, y, ay);
    // q = RN(ax / ay), then its floor where it is below 2^52.
    cb.aload(ax);
    cb.aload(ay);
    cb.invokevirtual(DOUBLE_VECTOR, "div", Lane.DOUBLE.lanewiseVV);
    cb.astore(q);
    cb.aload(q);                                                   // [Q]
    cb.aload(q);
    VarkaRoundingLowering.emitRoundToNearest(cb);
    cb.dup();                                                      // [Q, r, r]
    cb.dup();
    cb.loadConstant(1.0);
    cb.invokevirtual(DOUBLE_VECTOR, "sub", LANEWISE_VD);           // [Q, r, r, r - 1]
    cb.swap();
    cb.getstatic(VECTOR_OPERATORS, "GT", VO_COMPARISON);
    cb.aload(q);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVV);   // [Q, r, r-1, r > Q]
    cb.invokevirtual(DOUBLE_VECTOR, "blend", Lane.DOUBLE.blend);   // [Q, floor]
    cb.aload(q);
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    cb.loadConstant(0x1.0p52);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);
    cb.invokevirtual(DOUBLE_VECTOR, "blend", Lane.DOUBLE.blend);   // [qf]
    // r0 = fma(-qf, ay, ax); r = r0 < 0 ? r0 + ay : r0.
    cb.getstatic(VECTOR_OPERATORS, "NEG", VO_UNARY);
    cb.invokevirtual(DOUBLE_VECTOR, "lanewise", MethodTypeDesc.of(DOUBLE_VECTOR, VO_UNARY));
    cb.aload(ay);
    cb.aload(ax);
    cb.invokevirtual(DOUBLE_VECTOR, "fma", MethodTypeDesc.of(DOUBLE_VECTOR, VECTOR, VECTOR));
    cb.dup();                                                      // [r0, r0]
    cb.dup();
    cb.aload(ay);
    cb.invokevirtual(DOUBLE_VECTOR, "add", Lane.DOUBLE.lanewiseVV);   // [r0, r0, r0 + ay]
    cb.swap();
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    cb.loadConstant(0.0);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);   // [r0, r0+ay, r0 < 0]
    cb.invokevirtual(DOUBLE_VECTOR, "blend", Lane.DOUBLE.blend);   // [r]
    // bits(r) | sign(x).
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
    cb.aload(x);
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
    cb.loadConstant(Long.MIN_VALUE);
    cb.invokevirtual(LONG_VECTOR, "and", Lane.LONG.lanewiseVI);
    cb.invokevirtual(LONG_VECTOR, "or", Lane.LONG.lanewiseVV);
    cb.invokevirtual(VECTOR, "reinterpretAsDoubles", REINTERPRET_D);   // [rem]
    // x itself where ax < ay.
    cb.aload(x);
    cb.aload(ax);
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    cb.aload(ay);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVV);
    cb.invokevirtual(DOUBLE_VECTOR, "blend", Lane.DOUBLE.blend);   // [answer]
    // The band: Q >= 2^53, ax < inf and ay != 0, folded into the accumulator.
    cb.aload(q);
    cb.getstatic(VECTOR_OPERATORS, "GE", VO_COMPARISON);
    cb.loadConstant(WINDOW);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);
    cb.aload(ax);
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    cb.loadConstant(Double.POSITIVE_INFINITY);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);
    cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
    cb.aload(ay);
    cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
    cb.loadConstant(0.0);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);
    cb.invokevirtual(VECTOR_MASK, "and", MASK_BINARY);
    emitGuardCollect(cb, n, dense ? null : s.wordRef.get(n), dense, analysis, s);
  }

  /** {@code to = |from|}, both locals. */
  private static void abs(CodeBuilder cb, int from, int to) {
    cb.aload(from);
    cb.getstatic(VECTOR_OPERATORS, "ABS", VO_UNARY);
    cb.invokevirtual(DOUBLE_VECTOR, "lanewise", MethodTypeDesc.of(DOUBLE_VECTOR, VO_UNARY));
    cb.astore(to);
  }
}
