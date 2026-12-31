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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDescriptors.*;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.MethodTypeDesc;

/**
 * The quotient of two {@code BIGINT} vectors, truncated as Java's {@code /} (VARKA-30, part
 * 30b2), after Algorithm 2 of Monniaux and Pain's "Formally Verified 32- and 64-bit Integer
 * Division using Double-Precision Floating-Point Arithmetic". Per lane:
 *
 * <pre>
 *   ua = |a|, ub = |b|                                  read unsigned: |Long.MIN_VALUE| is 2^63
 *   ad = |(double) a|, bd = |(double) b|
 *   r0 = (double) (1f / (float) bd)
 *   r  = fma(fma(-bd, r0, 1), r0, r0)
 *   q1 = (long) ((ad * r0 + 2^52) - 2^52)               r1 = ua - ub * q1
 *   q3 = bits(r1 * r + 3 * 2^51) - bits(3 * 2^51)       r3 = r1 - ub * q3
 *   q  = q1 + q3 + (r3 &gt;&gt; 63)
 *   s  = (a ^ b) &gt;&gt; 63, and the answer is (q ^ s) - s
 * </pre>
 *
 * <p>{@code q1} misses {@code ua / ub} by the float reciprocal's error, some 23 bits down, so the
 * remainder {@code r1} is a long and the refined reciprocal finds the rest of the quotient to
 * less than one, which the sign of {@code r3} settles. {@code long_column_divide.smt2} proves
 * these bounds for every {@code a} and every {@code b} but 0. The bounds leave room that the
 * paper's sequence does not use: no special case for a divisor of 1 or {@code 2^63}, and no
 * mask, so the only 64-bit masks of a division are its zero test's and {@code pmod}'s.
 * {@code Long.MIN_VALUE / -1} wraps to {@code Long.MIN_VALUE}, as in Java. A zero divisor's lane
 * computes whatever the conversions make of an infinity or a NaN, and the caller disposes of it.
 *
 * <p>The conversions {@code L2D} and {@code D2L} are instructions with AVX512DQ and on aarch64;
 * elsewhere {@code VarkaKernelPlan} refuses the node.
 */
final class VarkaLongDivideLowering {

  private VarkaLongDivideLowering() {
  }

  /** The locals of one division: {@code a} and {@code b}, the caller's two, and these. */
  static final int LOCALS = 11;

  private static final int UA = 4;
  private static final int UB = 5;
  private static final int BD = 6;
  private static final int R0 = 7;
  private static final int R = 8;
  private static final int Q1 = 9;
  private static final int R1 = 10;

  /** The weight of a quotient, its lane calls. */
  static final int WEIGHT = 34;

  /** Adding and subtracting it rounds a value of {@code [0, 2^52)} to the nearest integer. */
  static final double TWO_52 = 0x1p52;
  /** Added to a value below {@code 2^51} in magnitude, it leaves the integer in the low bits. */
  static final double THREE_2_51 = 0x1.8p52;

  /** {@code [] -> [a / b]} for the vectors in locals {@code t[0]} and {@code t[1]}. */
  static void emit(CodeBuilder cb, String species, int[] t) {
    if (t.length != LOCALS) {
      throw VarkaErrors.illegalState("a bigint division needs " + LOCALS + " locals, not "
          + t.length);
    }
    int a = t[0];
    int b = t[1];
    abs(cb.aload(a), Lane.LONG);
    cb.astore(t[UA]);
    abs(cb.aload(b), Lane.LONG);
    cb.astore(t[UB]);
    convert(cb.aload(b), "L2D", Lane.DOUBLE, species);
    abs(cb, Lane.DOUBLE);
    cb.astore(t[BD]);
    // The reciprocal: the float species of this width holds the lanes in its low half.
    broadcast(cb, Lane.FLOAT, species, 1.0f);
    convert(cb.aload(t[BD]), "D2F", Lane.FLOAT, species);
    vector(cb, Lane.FLOAT, "div");
    convert(cb, "F2D", Lane.DOUBLE, species);
    cb.astore(t[R0]);
    cb.aload(t[BD]);
    cb.getstatic(VECTOR_OPERATORS, "NEG", VO_UNARY);
    cb.invokevirtual(DOUBLE_VECTOR, "lanewise", MethodTypeDesc.of(DOUBLE_VECTOR, VO_UNARY));
    cb.aload(t[R0]);
    broadcast(cb, Lane.DOUBLE, species, 1.0);
    fma(cb);
    cb.aload(t[R0]);
    cb.aload(t[R0]);
    fma(cb);
    cb.astore(t[R]);
    // The first quotient, to nearest, and what it leaves.
    convert(cb.aload(a), "L2D", Lane.DOUBLE, species);
    abs(cb, Lane.DOUBLE);
    cb.aload(t[R0]);
    vector(cb, Lane.DOUBLE, "mul");
    scalar(cb, "add", TWO_52);
    scalar(cb, "sub", TWO_52);
    convert(cb, "D2L", Lane.LONG, species);
    cb.astore(t[Q1]);
    cb.aload(t[UA]);
    lessProduct(cb, t[UB], t[Q1]);
    cb.astore(t[R1]);
    // The second, signed and below 2^40, read from the low bits of the rounding sum.
    convert(cb.aload(t[R1]), "L2D", Lane.DOUBLE, species);
    cb.aload(t[R]);
    vector(cb, Lane.DOUBLE, "mul");
    scalar(cb, "add", THREE_2_51);
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
    cb.loadConstant(Double.doubleToRawLongBits(THREE_2_51));
    cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVI);
    cb.astore(t[R]);                                            // R now holds q3
    cb.aload(t[R1]);
    lessProduct(cb, t[UB], t[R]);
    signs(cb);                                                  // [r3 >> 63]
    cb.aload(t[R]);
    vector(cb, Lane.LONG, "add");
    cb.aload(t[Q1]);
    vector(cb, Lane.LONG, "add");                               // [q]
    // The signs, whose word takes the place of ua.
    cb.aload(a);
    xor(cb, b);
    signs(cb);
    cb.astore(t[UA]);
    xor(cb, t[UA]);
    cb.aload(t[UA]);
    vector(cb, Lane.LONG, "sub");
  }

  /** {@code [v] -> [v - x * y]}, wrapping, for the long vectors in two locals. */
  private static void lessProduct(CodeBuilder cb, int x, int y) {
    cb.aload(x);
    cb.aload(y);
    vector(cb, Lane.LONG, "mul");
    vector(cb, Lane.LONG, "sub");
  }

  /** {@code [v] -> [v >> 63]}: -1 where the long is negative and 0 elsewhere. */
  private static void signs(CodeBuilder cb) {
    cb.getstatic(VECTOR_OPERATORS, "ASHR", VO_BINARY);
    cb.loadConstant(63L);
    cb.invokevirtual(LONG_VECTOR, "lanewise", Lane.LONG.integral().lanewiseBinaryI());
  }

  /** {@code [v] -> [v ^ x]} for the long vector in a local. */
  private static void xor(CodeBuilder cb, int x) {
    cb.getstatic(VECTOR_OPERATORS, "XOR", VO_ASSOCIATIVE);
    cb.aload(x);
    cb.invokevirtual(LONG_VECTOR, "lanewise", Lane.LONG.integral().lanewiseBinaryV());
  }

  private static void abs(CodeBuilder cb, Lane lane) {
    cb.getstatic(VECTOR_OPERATORS, "ABS", VO_UNARY);
    cb.invokevirtual(lane.vector, "lanewise", MethodTypeDesc.of(lane.vector, VO_UNARY));
  }

  private static void fma(CodeBuilder cb) {
    cb.invokevirtual(DOUBLE_VECTOR, "fma", MethodTypeDesc.of(DOUBLE_VECTOR, VECTOR, VECTOR));
  }

  /** {@code [v, w] -> [v op w]} at {@code lane}. */
  private static void vector(CodeBuilder cb, Lane lane, String op) {
    cb.invokevirtual(lane.vector, op, lane.lanewiseVV);
  }

  /** {@code [v] -> [v op c]} at the double lane. */
  private static void scalar(CodeBuilder cb, String op, double c) {
    cb.loadConstant(c);
    cb.invokevirtual(DOUBLE_VECTOR, op, Lane.DOUBLE.lanewiseVI);
  }

  private static void broadcast(CodeBuilder cb, Lane lane, String species, Number value) {
    cb.getstatic(lane.vector, species, VECTOR_SPECIES);
    if (lane == Lane.FLOAT) {
      cb.loadConstant(value.floatValue());
    } else {
      cb.loadConstant(value.doubleValue());
    }
    cb.invokestatic(lane.vector, "broadcast", lane.broadcast);
  }

  /** {@code [v] -> [v converted by op]} into {@code to}'s species of this width, its low half. */
  private static void convert(CodeBuilder cb, String op, Lane to, String species) {
    cb.getstatic(VECTOR_OPERATORS, op, VO_CONVERSION);
    cb.getstatic(to.vector, species, VECTOR_SPECIES);
    cb.loadConstant(0);
    cb.invokevirtual(VECTOR, "convertShape", CONVERT_SHAPE);
    cb.checkcast(to.vector);
  }
}
