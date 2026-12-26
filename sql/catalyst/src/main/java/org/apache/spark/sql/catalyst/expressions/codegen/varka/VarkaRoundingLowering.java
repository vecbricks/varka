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
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorWalk.*;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.util.Objects;
import java.util.Set;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.WideConversionForm;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaRoundingNodes.RoundToIntegral;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.RoundMode;

/**
 * The lowering of {@link RoundToIntegral}. No host offers a lane rounding instruction through the
 * Vector API (HotSpot's rounding vector node is made only by SuperWord from the scalar
 * intrinsics), so the rounding is built from IEEE additions, which are correctly rounded in a
 * lane exactly as in scalar code and which C2 neither reassociates nor contracts.
 *
 * <p><b>{@code RINT}.</b> With {@code C = 2^52} and {@code a = |x|}: for {@code a < C} the sum
 * {@code a + C} lies in {@code [2^52, 2^53)}, where doubles are spaced exactly 1 apart, so the
 * addition rounds {@code a} to the nearest integer and sends a tie to the even sum, which is the
 * even integer because {@code C} is even; the subtraction {@code (a + C) - C} is then exact. That
 * is {@code rint(a)}, and {@code +0.0} when {@code a} is zero or subnormal. The sign is put back
 * by OR-ing the operand's sign bit into the result's bits, so {@code rint(-0.3)} is {@code -0.0}
 * as {@code Math.rint} answers. From {@code 2^52} on every double is an integer and a NaN is not
 * below {@code C}, so the compare {@code a < C} (false for NaN) keeps {@code x} with its bits.
 * The bitwise operators refuse a floating lane, so the sign handling reinterprets the lanes as
 * longs; a reinterpretation changes no bits and emits no instruction. {@code fp_round.smt2}
 * proves the construction against {@code fp.roundToIntegral RNE} at the formats it decides.
 *
 * <p><b>The NaN.</b> Spark's {@code Rint} answers {@code MathUtils.rint}, which returns the
 * canonical {@code Double.NaN} ({@code 0x7ff8000000000000}) for every NaN, whatever its sign or
 * payload (SPARK-61175). The construction keeps a NaN's bits, so one compare, {@code x != x}
 * (true exactly on the NaN lanes, an unordered {@code vcmppd} on x86), and one blend of the
 * canonical NaN into those lanes follow it, wherever the operand can be a NaN of other bits
 * ({@link #mayHoldOtherNaN}).
 */
final class VarkaRoundingLowering {

  /**
   * {@code 2^52}: from here on every double is an integer. {@code VarkaDivisionLowering}'s magic
   * form rounds its quotient by it too ({@link #emitRoundToNearest}), and {@code VarkaProofFiles}
   * renders it into {@code fp_round.smt2}.
   */
  static final double TWO_52 = 0x1.0p52;

  /** {@code DoubleVector.blend(double, VectorMask)}: a scalar into the mask's lanes. */
  private static final MethodTypeDesc BLEND_SCALAR =
      MethodTypeDesc.of(DOUBLE_VECTOR, ConstantDescs.CD_double, VECTOR_MASK);

  /** {@code Double.MIN_VALUE}'s bits, which are the long 1: the MAGIC arm's correction step. */
  private static final double ONE_BIT = Double.longBitsToDouble(1L);

  /** The MAGIC arm's window, {@code |x| < 2^51}: {@code M = 0x1.8p52} is exact in it. */
  private static final double MAGIC_LO = Math.nextUp(-0x1.0p51);
  private static final double MAGIC_HI = Math.nextDown(0x1.0p51);

  private VarkaRoundingLowering() {
  }

  /**
   * Whether {@code n} takes the bounded MAGIC arm: a {@code FLOOR} or a {@code CEIL} to the long
   * lane, on a level whose {@code D2L} the Vector API answers as its Java loop (AVX2), with
   * {@code wideConversionForm} resolving to {@code MAGIC}
   * ({@link VarkaConversionLowering#wideForm}). The form reads the operand's bits directly and
   * is exact only for {@code |x| < 2^51}, so its emission adds the window guard
   * {@link #emitFloorOrCeil} carries. Slots, the refusal registration and the emission all ask
   * this one predicate.
   */
  static boolean takesMagic(Analysis analysis, RoundToIntegral n) {
    return takesMagic(analysis.options, n);
  }

  /** {@link #takesMagic(Analysis, RoundToIntegral)} from the options the budget weighs with. */
  static boolean takesMagic(VarkaEmitOptions options, RoundToIntegral n) {
    return n.result() == LaneType.LONG && options.convertsFallBack()
        && VarkaConversionLowering.wideForm(options) == WideConversionForm.MAGIC;
  }

  /**
   * Whether {@code n}, a {@code FLOOR} or a {@code CEIL} to the long lane, takes the default
   * arm's last step by the scalar lanes of {@link VarkaConversionLowering#emitScalarToLong}
   * ({@code wideConversionForm} resolving to {@code SCALAR}, below level 3 or at the unknown
   * level) in place of {@code convertShape}'s Java loop, as far as the options say. The emission
   * also needs a baked long lane count; the grouping weighs {@code weighedOptions}.
   */
  static boolean takesScalarLanes(VarkaEmitOptions options, RoundToIntegral n) {
    return n.result() == LaneType.LONG && (options.convertsFallBack() || options.levelUnknown())
        && VarkaConversionLowering.wideForm(options) == WideConversionForm.SCALAR;
  }

  /** {@link #takesScalarLanes(VarkaEmitOptions, RoundToIntegral)} for this emission's lanes. */
  static boolean takesScalarLanes(Analysis analysis, RoundToIntegral n) {
    return analysis.lanesOf(Lane.LONG) > 0 && takesScalarLanes(analysis.options, n);
  }

  /**
   * How many scratch locals {@code n} parks: the operand for {@code RINT}, and the operand, the
   * rounded integer and the correction's mask for a {@code FLOOR} or a {@code CEIL}.
   */
  static int scratch(RoundToIntegral n) {
    return n.result() == LaneType.LONG ? 3 : 1;
  }

  /**
   * Whether {@code n}'s operand can be a NaN other than the canonical one, which is where
   * {@link #emitRint} blends the canonical NaN in. A pure function of the node's shape, so that
   * the budget's weight ({@code VarkaEmitBudget}) and the emitted code agree and a cached kernel
   * holds for every batch: the range lattice tracks no floating value, so the shape is the one
   * fact there is. Two operands cannot: a conversion from an integral lane, which is never a NaN,
   * and another {@code rint}, whose NaN is already the canonical one, which the construction
   * keeps. The mode is checked, so a later mode whose NaN is not canonical takes the blend.
   * Any other operand, a node added to the IR among them, takes the blend, which is never
   * wrong, only one compare and one blend more than needed.
   */
  static boolean mayHoldOtherNaN(RoundToIntegral n) {
    VarkaVectorIR child = n.child();
    if (child instanceof VarkaConversionNodes.ConvertLane c) {
      return c.child().laneType().isFloating();
    }
    return !(child instanceof RoundToIntegral r && r.mode() == VarkaVectorIR.RoundMode.RINT);
  }

  /** The node's emission: {@code rint}'s construction, or a floor or a ceiling to the long. */
  static void emit(CodeBuilder cb, RoundToIntegral n, boolean dense, Analysis analysis, Slots s,
      Set<VarkaVectorIR> computed) {
    if (n.result() == LaneType.DOUBLE) {
      emitRint(cb, n, dense, analysis, s, computed);
    } else {
      emitFloorOrCeil(cb, n, dense, analysis, s, computed);
    }
  }

  /**
   * Spark's {@code rint(child)} per lane: {@code Math.rint}'s bits, and the canonical NaN for a
   * NaN. The operand is parked in the node's scratch local, since the construction reads it
   * three times: as the blend's receiver, whose lanes the false lanes of {@code |x| < 2^52}
   * keep, for the magnitude and for the sign, and the NaN compare reads it twice more. The
   * magnitude is taken once and duplicated, for the compare and for the rounding. The validity
   * is the child's.
   */
  static void emitRint(CodeBuilder cb, RoundToIntegral n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    int x = Objects.requireNonNull(s.roundTmp.get(n), "the node's scratch local")[0];
    emitValue(cb, n.child(), dense, analysis, s, computed);
    line(cb, analysis, n);
    cb.astore(x);                                               // []
    cb.aload(x);
    cb.aload(x);
    emitAbs(cb);                                                // [x, a]
    cb.dup();
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    cb.loadConstant(TWO_52);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);  // [x, a, a<C]
    cb.swap();                                                  // [x, a<C, a]
    emitRoundToNearest(cb);                                     // [x, a<C, rint(a)]
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
    cb.aload(x);
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
    cb.loadConstant(Long.MIN_VALUE);
    cb.invokevirtual(LONG_VECTOR, "and", Lane.LONG.lanewiseVI); // [x, a<C, rint(a), sign of x]
    cb.invokevirtual(LONG_VECTOR, "or", Lane.LONG.lanewiseVV);
    cb.invokevirtual(VECTOR, "reinterpretAsDoubles", REINTERPRET_D); // [x, a<C, rint(x)]
    cb.swap();                                                  // [x, rint(x), a<C]
    cb.invokevirtual(DOUBLE_VECTOR, "blend", Lane.DOUBLE.blend); // [r]
    if (mayHoldOtherNaN(n)) {
      cb.loadConstant(Double.NaN);
      cb.aload(x);
      cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
      cb.aload(x);
      cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVV); // [r, NaN, x != x]
      cb.invokevirtual(DOUBLE_VECTOR, "blend", BLEND_SCALAR);   // [r, a NaN canonical]
    }
  }

  /**
   * Spark's {@code floor} or {@code ceil} to {@code BIGINT}: the nearest integer {@code r}
   * ({@code rint(x)}, its sign kept by the construction above), moved one away from zero where it
   * passed the operand - {@code r - 1} where {@code r > x} for the floor, {@code r + 1} where
   * {@code r < x} for the ceiling - and then Java's {@code (long)}. The correction is exact: at
   * {@code |x| >= 2^52} the keep arm gives an integral {@code x}, so the compare is equal and the
   * conversion saturates an infinity and sends a NaN to 0, Java's cast.
   *
   * <p><b>The MAGIC arm.</b> Where {@link #takesMagic} holds, the integer comes from the bits
   * instead: with {@code t = x + M} and {@code M = 0x1.8p52}, for {@code |x| < 2^51} the sum lies
   * in {@code [2^52, 2^53)} where doubles are spaced 1, so {@code t} is {@code M + rint(x)}
   * exactly and {@code bits(t) - bits(M)} is that integer as a long. The correction picks the bit
   * pattern 0 or 1 as a double ({@code 0.0} and {@code Double.MIN_VALUE}, reinterpreted), so no
   * mask crosses between the kinds. The emission first blends a NaN operand to {@code 0.0} -
   * Spark's answer over the guard's {@code nanvl} - and declines a batch with a live lane outside
   * {@code |x| < 2^51}, which the option's reference arm owns.
   */
  static void emitFloorOrCeil(CodeBuilder cb, RoundToIntegral n, boolean dense, Analysis analysis,
      Slots s, Set<VarkaVectorIR> computed) {
    int[] tmp = Objects.requireNonNull(s.roundTmp.get(n), "the node's scratch locals");
    int x = tmp[0];
    int r = tmp[1];
    int mask = tmp[2];
    emitValue(cb, n.child(), dense, analysis, s, computed);
    line(cb, analysis, n);
    boolean magic = takesMagic(analysis, n);
    cb.astore(x);
    if (magic) {
      // Recompute xn from the parked x: x.blend(0.0, x != x).
      cb.aload(x);
      cb.loadConstant(0.0);
      cb.aload(x);
      cb.getstatic(VECTOR_OPERATORS, "NE", VO_COMPARISON);
      cb.aload(x);
      cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVV);
      cb.invokevirtual(DOUBLE_VECTOR, "blend", BLEND_SCALAR);
      cb.astore(x);
      // The window guard on xn: a lane below lo or above hi declines the batch. The compares
      // are false for NaN, which xn has none of.
      cb.aload(x);
      cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
      cb.loadConstant(MAGIC_LO);
      cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);
      cb.aload(x);
      cb.getstatic(VECTOR_OPERATORS, "GT", VO_COMPARISON);
      cb.loadConstant(MAGIC_HI);
      cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);
      cb.invokevirtual(VECTOR_MASK, "or", MASK_BINARY);
      VarkaVectorWalk.emitGuardCollect(cb, n, dense ? null : s.wordRef.get(n.child()), dense,
          analysis, s);
      // t = x + M; n = bits(t) - bits(M); r = t - M.
      cb.aload(x);
      cb.loadConstant(VarkaConversionLowering.MAGIC);
      cb.invokevirtual(DOUBLE_VECTOR, "add", LANEWISE_VD);
      cb.dup();
      cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
      cb.loadConstant(VarkaConversionLowering.MAGIC_BITS);
      cb.invokevirtual(LONG_VECTOR, "sub", Lane.LONG.lanewiseVI);
      cb.swap();
      cb.loadConstant(VarkaConversionLowering.MAGIC);
      cb.invokevirtual(DOUBLE_VECTOR, "sub", LANEWISE_VD);    // [n, r]
      cb.astore(r);
      emitCorrection(cb, n.mode(), x, r, mask, analysis);       // [n, step]
      cb.invokevirtual(LONG_VECTOR, n.mode() == RoundMode.FLOOR ? "sub" : "add",
          Lane.LONG.lanewiseVV);
      return;
    }
    // r = rint(x), sign kept: the RINT construction without its canonical NaN blend, since a
    // NaN's answer here is the conversion's 0.
    cb.aload(x);
    emitAbs(cb);
    cb.dup();
    cb.getstatic(VECTOR_OPERATORS, "LT", VO_COMPARISON);
    cb.loadConstant(TWO_52);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVI);
    cb.swap();
    emitRoundToNearest(cb);
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
    cb.aload(x);
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
    cb.loadConstant(Long.MIN_VALUE);
    cb.invokevirtual(LONG_VECTOR, "and", Lane.LONG.lanewiseVI);
    cb.invokevirtual(LONG_VECTOR, "or", Lane.LONG.lanewiseVV);
    cb.invokevirtual(VECTOR, "reinterpretAsDoubles", REINTERPRET_D); // [a<C, rint(x)]
    // r = x.blend(rint(x), |x| < 2^52): the keep arm is the operand itself.
    cb.astore(r);
    cb.astore(mask);
    cb.aload(x);
    cb.aload(r);
    cb.aload(mask);
    cb.invokevirtual(DOUBLE_VECTOR, "blend", Lane.DOUBLE.blend);
    cb.astore(r);
    // The correction on the doubles: r.blend(r -+ 1.0, r > x | r < x), then the conversion.
    cb.aload(r);
    cb.aload(r);
    cb.loadConstant(1.0);
    cb.invokevirtual(DOUBLE_VECTOR, n.mode() == RoundMode.FLOOR ? "sub" : "add", LANEWISE_VD);
    cb.aload(r);
    cb.getstatic(VECTOR_OPERATORS, n.mode() == RoundMode.FLOOR ? "GT" : "LT", VO_COMPARISON);
    cb.aload(x);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVV);
    cb.invokevirtual(DOUBLE_VECTOR, "blend", Lane.DOUBLE.blend);   // [r']
    if (takesScalarLanes(analysis, n)) {
      // x holds a double vector and is dead here, so the scalar lanes park r' in it.
      VarkaConversionLowering.emitScalarToLong(cb, x, analysis);
      return;
    }
    VarkaVectorWalk.emitShapeConversion(cb, Lane.DOUBLE, Lane.LONG, analysis);
  }

  /**
   * The MAGIC arm's correction step: {@code 0} or {@code 1} as a long, with the mask built on
   * the double lane ({@code r > x} for a floor, {@code r < x} for a ceiling) and the bit pattern
   * {@code 0.0} or {@code Double.MIN_VALUE} reinterpreted, so no mask crosses between the kinds.
   * The value {@code n} is left on the stack; the step is pushed above it.
   */
  private static void emitCorrection(CodeBuilder cb, RoundMode mode, int x, int r, int mask,
      Analysis analysis) {
    cb.aload(r);
    cb.getstatic(VECTOR_OPERATORS, mode == RoundMode.FLOOR ? "GT" : "LT", VO_COMPARISON);
    cb.aload(x);
    cb.invokevirtual(DOUBLE_VECTOR, "compare", Lane.DOUBLE.compareVV);
    cb.astore(mask);
    cb.getstatic(Lane.DOUBLE.vector, Lane.DOUBLE.speciesField(analysis.lanesOf(Lane.DOUBLE)),
        VECTOR_SPECIES);
    cb.loadConstant(0.0);
    cb.invokestatic(DOUBLE_VECTOR, "broadcast", Lane.DOUBLE.broadcast);
    cb.loadConstant(ONE_BIT);
    cb.aload(mask);
    cb.invokevirtual(DOUBLE_VECTOR, "blend", BLEND_SCALAR);
    cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
  }

  /**
   * {@code [v] -> [(v + 2^52) - 2^52]}: for {@code 0 <= v < 2^52}, {@code v} rounded to the
   * nearest integer with a tie to the even one, exactly (the class doc says why).
   */
  static void emitRoundToNearest(CodeBuilder cb) {
    cb.loadConstant(TWO_52);
    cb.invokevirtual(DOUBLE_VECTOR, "add", LANEWISE_VD);
    cb.loadConstant(TWO_52);
    cb.invokevirtual(DOUBLE_VECTOR, "sub", LANEWISE_VD);
  }

  /** {@code [v] -> [|v|]}: the sign bit cleared, NaN included, as {@code Math.abs}. */
  private static void emitAbs(CodeBuilder cb) {
    cb.getstatic(VECTOR_OPERATORS, "ABS", VO_UNARY);
    cb.invokevirtual(DOUBLE_VECTOR, "lanewise", MethodTypeDesc.of(DOUBLE_VECTOR, VO_UNARY));
  }
}
