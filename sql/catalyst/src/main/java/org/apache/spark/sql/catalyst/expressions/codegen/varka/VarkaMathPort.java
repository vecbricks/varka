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

/*
 * The exp, expm1 and pow expansions below follow fdlibm 5.3's e_exp.c, s_expm1.c and e_pow.c,
 * which carry this notice:
 *
 * ====================================================
 * Copyright (C) 2004 by Sun Microsystems, Inc. All rights reserved.
 *
 * Permission to use, copy, modify, and distribute this
 * software is freely granted, provided that this notice
 * is preserved.
 * ====================================================
 *
 * The log, log10, log1p, sinh, cosh, tanh, asin, acos, atan, atan2 and hypot expansions follow
 * e_log.c, e_log10.c, s_log1p.c, e_sinh.c, e_cosh.c, s_tanh.c, e_asin.c, e_acos.c, s_atan.c,
 * e_atan2.c and e_hypot.c, which carry this one:
 *
 * ====================================================
 * Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
 *
 * Developed at SunSoft, a Sun Microsystems, Inc. business.
 * Permission to use, copy, modify, and distribute this
 * software is freely granted, provided that this notice
 * is preserved.
 * ====================================================
 */

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import javax.annotation.Nullable;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaChoiceNodes.IfElse;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Compare;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.CrossLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Not;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ReinterpretLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntNeg;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.LiteralSlot;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathUnary;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.CompareOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The {@code PORT} form's expansion frame (`VARKA-345.md` 2.2): an fdlibm 5.3 function written
 * as ordinary IR nodes over a {@code DOUBLE} operand, which the emitter lowers inline in the
 * kernel's method as it lowers any other node. Nothing here runs per batch: each method builds
 * nodes once, when a shape compiles, and the kernel holds no call into a library.
 *
 * <p>The helpers are fdlibm's word access on the long view of a lane ({@link ReinterpretLane}):
 * {@code __HI(x)} and {@code __LO(x)} as a shift and a mask, {@code __HI(x) = h} and
 * {@code __LO(x) = l} as a mask and an or, a double from two words, and fdlibm's compares of
 * {@code |x|}'s high word against a constant as one signed compare of {@code |x|}'s bits. They are
 * the lane helpers of the vector fdlibm library, {@code vfdlibm}'s {@code Lanes}, node for node,
 * and its {@code PROOFS.md} lemma L3 is the proof of the compares.
 *
 * <p>A port's constants are literals of the kernel's 64-bit table, interned through
 * {@link Constants}: a double as its raw bits on the {@code DOUBLE} lane, as the compiler interns
 * a double literal, and a long on the {@code LONG} lane, so a port drives its kernel at the long
 * lane ({@code VarkaKernelPlan.emissionLane}).
 *
 * <p>{@link #exp} is the template: the sequence {@code vfdlibm} proves for {@code StrictMath.exp},
 * its arm with every branch blended ({@code Exp.expBlended}), so no lane is finished by a call.
 * {@link #expm1} follows it, on the same reduction, from {@code Expm1.expm1Blended}, and
 * {@link #log} and {@link #log10} from {@code Log.logBlended} and {@code Log10.log10Blended}, on
 * e_log.c's common path ({@link #logCore}), and {@link #log1p} from {@code Log1p.log1pBlended}.
 * {@link #sinh} and {@link #cosh} follow e_sinh.c and e_cosh.c over {@link #expm1} and
 * {@link #exp}, and {@link #tanh} follows s_tanh.c over {@link #expm1Core}. {@link #asin} follows
 * e_asin.c: the three ranges below 1 in one pass over {@code t}, and the {@code |x| >= 1} lanes
 * answered in the vector too, by the C's {@code x*pio2_hi+x*pio2_lo} and
 * {@code (x-x)/(x-x)}. {@link #acos} follows e_acos.c: the same three ranges over {@code z}, the
 * forms below and above {@code 0.5} split by the sign of the high word, and the {@code |x| >= 1}
 * lanes answered in the vector by the C's {@code 0.0}, {@code pi+2.0*pio2_lo} and
 * {@code (x-x)/(x-x)}. {@link #atan} follows s_atan.c: the four reductions above 7/16 through one
 * division and the one polynomial, and the {@code |x| >= 2^66} lanes answered in the vector by
 * the C's constant with {@code x}'s sign or {@code x+x}. {@link #atan2} follows e_atan2.c: the
 * general path is {@link #atan} over {@code |y/x|}, the two {@code k} shortcuts and the four
 * quadrants blended over it, and the zero, infinite and NaN arguments answered in the vector.
 * {@link #hypot} follows e_hypot.c over
 * {@code vfdlibm}'s {@code Hypot}: the arguments ordered by magnitude, the scalings by words held
 * apart from the values, one square root, and the infinite and NaN lanes answered in the vector.
 * {@link #pow} follows
 * {@code vfdlibm}'s {@code Pow.pow}: e_pow.c's common
 * path in the vector, and every other lane finished per lane by the call ({@link MathFinish});
 * its guard is {@code PROOFS.md}'s L19 and its words in long lanes are L25's.
 */
public final class VarkaMathPort {

  /**
   * Where a port's constants go: the slot of {@code bits} on {@code lane}, one of the 64-bit
   * lanes. The compiler passes its decline sink's long table ({@code DeclineSink.longSlot}); a
   * kernel built outside the compiler passes a {@link Table}.
   */
  @FunctionalInterface
  public interface Constants {
    LiteralSlot slot(long bits, LaneType lane);
  }

  /** A literal table of its own, for a kernel a test or a benchmark emits from a port. */
  public static final class Table implements Constants {
    private final Map<Long, Integer> index = new HashMap<>();
    private final List<Long> values = new ArrayList<>();

    @Override
    public LiteralSlot slot(long bits, LaneType lane) {
      Integer slot = index.get(bits);
      if (slot == null) {
        slot = values.size();
        index.put(bits, slot);
        values.add(bits);
      }
      return new LiteralSlot(slot, lane);
    }

    /** The table's values in slot order: the kernel's long literals. */
    public long[] values() {
      return values.stream().mapToLong(Long::longValue).toArray();
    }
  }

  /**
   * A fault an expansion can be built with, for the cross-checks to catch: {@code vfdlibm}'s own
   * planted faults of each function ({@code Exp.DROP_CORRECTION}, {@code CONSTANT_OFF_BY_ONE_ULP},
   * {@code THRESHOLD_MOVED}, and {@code Expm1}'s, {@code Log}'s and {@code Log10}'s of the same
   * names, with {@code Log10}'s fourth, and {@code Log1p}'s with its fifth), here as arguments
   * of a package-private overload, so the production expansion has none. {@code Sinh}'s are
   * {@code splitMoved}, {@code halfOneUlpOff} and {@code thresholdMoved}, here
   * {@link #SPLIT_MOVED}, {@link #CONSTANT_OFF_BY_ONE_ULP} and {@link #THRESHOLD_MOVED};
   * {@code Cosh}'s are {@code splitMoved}, {@code halfOneUlpOff} and {@code dropHalfOverT}, here
   * {@link #SPLIT_MOVED}, {@link #CONSTANT_OFF_BY_ONE_ULP} and {@link #DROP_CORRECTION};
   * {@code Tanh}'s are {@code splitMoved}, {@code twoOneUlpOff} and {@code thresholdMoved}, here
   * {@link #SPLIT_MOVED}, {@link #CONSTANT_OFF_BY_ONE_ULP} and {@link #THRESHOLD_MOVED}.
   * {@code Asin}'s are {@code dropPio2Lo}, {@code splitMoved} and {@code skipLowClear}, here
   * {@link #DROP_PIO2_LO}, {@link #SPLIT_MOVED} and {@link #SKIP_LOW_CLEAR}; {@code Acos}'s are
   * {@code dropPio2Lo}, {@code halfMoved} and {@code skipLowClear}, here
   * {@link #DROP_PIO2_LO}, {@link #HALF_MOVED} and {@link #SKIP_LOW_CLEAR}.
   * {@code Atan}'s are {@code dropLo}, {@code splitMoved} and {@code hiOneUlpOff}, here
   * {@link #DROP_ATAN_LO}, {@link #SPLIT_MOVED} and {@link #ATAN_HI_ONE_ULP_OFF}.
   * {@code Pow}'s are {@code dropT2}, here {@link #DROP_CORRECTION}, {@code guardAdmitsNegativeX}
   * and {@code guardMissesSubnormal}, here {@link #GUARD_ADMITS_NEGATIVE_X} and
   * {@link #GUARD_MISSES_SUBNORMAL}. {@code Atan2}'s are {@code quadrantSwapped}, {@code dropPiLo}
   * and {@code swapArgument}, here {@link #ATAN2_QUADRANT_SWAPPED}, {@link #ATAN2_DROP_PI_LO}
   * and {@link #ATAN2_SWAP_ARGUMENT}.
   */
  enum Fault {
    NONE, DROP_CORRECTION, CONSTANT_OFF_BY_ONE_ULP, THRESHOLD_MOVED,
    /**
     * {@code vfdlibm}'s {@code splitMoved} of each function: the split between two forms moved
     * to the next binade's word.
     */
    SPLIT_MOVED,
    /** {@code Log10.SUBNORMAL_THRESHOLD_MOVED}: line 80's subnormal bound one high word down. */
    SUBNORMAL_THRESHOLD_MOVED,
    /**
     * {@code Log1p.FOLD_SHORT_PATH}: the lanes with {@code hu == 0} and {@code f != 0} take the
     * general path, which differs there on about one input in 2^29 ({@code vfdlibm}'s L12).
     */
    FOLD_SHORT_PATH,
    /**
     * {@code Asin.dropPio2Lo} and {@code Acos.dropPio2Lo}: {@code pio2_lo} as zero in the forms
     * of {@code |x| < 1}.
     */
    DROP_PIO2_LO,
    /** {@code Asin.skipLowClear} and {@code Acos.skipLowClear}: a root's low word kept. */
    SKIP_LOW_CLEAR,
    /** {@code Acos.halfMoved}: the {@code 0.5} split moved to {@code 0.75}'s word. */
    HALF_MOVED,
    /**
     * {@code Atan.dropLo}: {@code atanlo[id]} as zero in the reduced forms. {@code Atan}'s other
     * two are {@link #SPLIT_MOVED}, the {@code 19/16} bound moved to {@code 2.0}'s word, and
     * {@link #ATAN_HI_ONE_ULP_OFF}.
     */
    DROP_ATAN_LO,
    /** {@code Atan.hiOneUlpOff}: the {@code id = 1} entry of {@code atanhi} one ulp up. */
    ATAN_HI_ONE_ULP_OFF,
    /** {@code Pow.guardAdmitsNegativeX}: the guard's part 1 reads {@code |x|}'s bits. */
    GUARD_ADMITS_NEGATIVE_X,
    /** {@code Pow.guardMissesSubnormal}: the guard has no part 7, line 306's subnormal result. */
    GUARD_MISSES_SUBNORMAL,
    /**
     * {@code Atan2.dropPiLo}: {@code pi_lo} as zero in the quadrant forms, lines 119 and 121.
     * {@code Atan2}'s other two are {@link #ATAN2_QUADRANT_SWAPPED} and
     * {@link #ATAN2_SWAP_ARGUMENT}.
     */
    ATAN2_DROP_PI_LO,
    /** {@code Atan2.quadrantSwapped}: the case 1 and case 2 arms, lines 117-119, exchanged. */
    ATAN2_QUADRANT_SWAPPED,
    /** {@code Atan2.swapArgument}: {@code atan(|x/y|)} in place of {@code atan(|y/x|)}. */
    ATAN2_SWAP_ARGUMENT,
    /**
     * {@code Hypot}'s planted faults, here {@code HYPOT_}-prefixed: {@code dropEarlyReturn}
     * (line 63's {@code a+b} dropped), {@code refreshedWords} (lines 80-84's words read again
     * from the scaled values), {@code dropT2} (line 99's {@code t2*(a+t1)} dropped),
     * {@code dropY2} (line 108's {@code t1*y2} dropped), {@code highWordOrder} (line 60 as
     * written, by the high words alone) and {@code dropInfinityOverNan} (line 69 dropped).
     */
    HYPOT_DROP_EARLY_RETURN, HYPOT_REFRESHED_WORDS, HYPOT_DROP_T2, HYPOT_DROP_Y2,
    HYPOT_HIGH_WORD_ORDER, HYPOT_DROP_INFINITY_OVER_NAN
  }

  /** fdlibm's {@code __LO} word of a long lane, its low 32 bits. */
  static final long LOW_WORD = 0xffff_ffffL;

  private final Constants constants;

  public VarkaMathPort(Constants constants) {
    this.constants = Objects.requireNonNull(constants, "constants");
  }

  // -------------------------------------------------------------------------------------------
  // Leaves and lane arithmetic
  // -------------------------------------------------------------------------------------------

  /** The double {@code v} as a literal, by its raw bits. */
  VarkaVectorIR lit(double v) {
    return constants.slot(Double.doubleToRawLongBits(v), LaneType.DOUBLE);
  }

  /** The long {@code v} as a literal. */
  VarkaVectorIR lit(long v) {
    return constants.slot(v, LaneType.LONG);
  }

  /** {@code a + b}, IEEE's at a floating lane and wrapping at an integral one. */
  static VarkaVectorIR add(VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(IntOp.ADD, Overflow.WRAP, a, b);
  }

  static VarkaVectorIR sub(VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(IntOp.SUB, Overflow.WRAP, a, b);
  }

  static VarkaVectorIR mul(VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(IntOp.MUL, Overflow.WRAP, a, b);
  }

  /** IEEE's {@code a / b} at the double lane; a zero divisor gives the IEEE result, not a null. */
  static VarkaVectorIR div(VarkaVectorIR a, VarkaVectorIR b) {
    return new IntArith(IntOp.DIV, Overflow.WRAP, a, b);
  }

  /**
   * {@code cond ? then : otherwise}, lane by lane, with {@code cond} read at the values' lane:
   * a long compare of a port's bits crosses to the double lane by {@link CrossLane}, which at one
   * width is the mask's cast. Where {@code cond} is unknown, over a null operand, the lane takes
   * {@code otherwise}, as {@link IfElse} does, and the lane's validity is that branch's. So a
   * port keeps a null operand null only where the {@code otherwise} chain of each of its blends
   * ends in a value computed from the operand, never in a literal alone: a port written on this
   * frame has to check that rule itself over null lanes, as the helpers' suite does for a view.
   */
  static VarkaVectorIR blend(Cond cond, VarkaVectorIR then, VarkaVectorIR otherwise) {
    return new IfElse(at(cond, then.laneType()), then, otherwise);
  }

  /** {@code cond} read at {@code lane}: itself on its own lane, crossed to another. */
  static Cond at(Cond cond, LaneType lane) {
    return cond.laneType() == lane ? cond : new CrossLane(cond, lane);
  }

  // -------------------------------------------------------------------------------------------
  // The word helpers (vfdlibm's Lanes)
  // -------------------------------------------------------------------------------------------

  /** The raw bits of each double lane, {@code Double.doubleToRawLongBits}. */
  static VarkaVectorIR bits(VarkaVectorIR x) {
    return new ReinterpretLane(x, LaneType.LONG);
  }

  /** The doubles whose raw bits are the long lanes {@code b}. */
  static VarkaVectorIR fromBits(VarkaVectorIR b) {
    return new ReinterpretLane(b, LaneType.DOUBLE);
  }

  /**
   * {@code __HI(x)}: each lane's high word, unsigned, its sign bit included, at the long lane.
   * fdlibm's is a signed {@code int}, so arithmetic or a shift transcribed from the C onto this
   * word differs for a negative {@code x}: take {@link #absBits} first, as the compares do.
   */
  VarkaVectorIR hi(VarkaVectorIR x) {
    return new BitOp(BitOpKind.USHR, bits(x), lit(32L));
  }

  /** {@code __LO(x)}: each lane's low word, unsigned, at the long lane. */
  VarkaVectorIR lo(VarkaVectorIR x) {
    return new BitOp(BitOpKind.AND, bits(x), lit(LOW_WORD));
  }

  /** {@code __HI(x) = h}: {@code x} with its high word replaced by {@code h}'s low 32 bits. */
  VarkaVectorIR withHi(VarkaVectorIR x, VarkaVectorIR h) {
    return fromBits(new BitOp(BitOpKind.OR, new BitOp(BitOpKind.AND, bits(x), lit(LOW_WORD)),
        new BitOp(BitOpKind.SHL, h, lit(32L))));
  }

  /** {@code __LO(x) = l}: {@code x} with its low word replaced by {@code l}'s low 32 bits. */
  VarkaVectorIR withLo(VarkaVectorIR x, VarkaVectorIR l) {
    return fromBits(new BitOp(BitOpKind.OR, new BitOp(BitOpKind.AND, bits(x), lit(~LOW_WORD)),
        new BitOp(BitOpKind.AND, l, lit(LOW_WORD))));
  }

  /** The doubles whose high and low words are the low 32 bits of {@code h} and {@code l}. */
  VarkaVectorIR fromHiLo(VarkaVectorIR h, VarkaVectorIR l) {
    return fromBits(new BitOp(BitOpKind.OR, new BitOp(BitOpKind.SHL, h, lit(32L)),
        new BitOp(BitOpKind.AND, l, lit(LOW_WORD))));
  }

  /** The bits of {@code |x|}: {@code bits} with the sign cleared, a NaN's included. */
  VarkaVectorIR absBits(VarkaVectorIR bits) {
    return new BitOp(BitOpKind.AND, bits, lit(Long.MAX_VALUE));
  }

  /** The bits of the double whose high word is {@code h} and whose low word is zero. */
  static long fromHiBits(int h) {
    return (h & LOW_WORD) << 32;
  }

  /**
   * fdlibm's {@code hx < h} on {@code |x|}'s bits, one signed 64-bit compare. {@code absBits} must
   * be non-negative, that is {@link #absBits} of the bits: a negative double's raw bits compare
   * below every threshold. The same holds for {@link #hiAtLeast} and {@link #hiAbove}.
   */
  Cond hiBelow(VarkaVectorIR absBits, int h) {
    requireHighWord(h);
    return new Compare(CompareOp.LT, absBits, lit(fromHiBits(h)));
  }

  /**
   * fdlibm's {@code hx >= h} on {@code |x|}'s bits, as {@code absBits > fromHiBits(h) - 1}: exact
   * for every lane, NaN lanes included, for {@code h} from 0 to {@code 0x7fffffff}
   * ({@code vfdlibm}'s {@code PROOFS.md}, L3).
   */
  Cond hiAtLeast(VarkaVectorIR absBits, int h) {
    requireHighWord(h);
    return new Compare(CompareOp.GT, absBits, lit(fromHiBits(h) - 1));
  }

  /** fdlibm's {@code hx > h}, as {@code hx >= h + 1}, for {@code h} below {@code 0x7fffffff}. */
  Cond hiAbove(VarkaVectorIR absBits, int h) {
    if (h == Integer.MAX_VALUE) {
      throw VarkaErrors.illegalArgument("no high word of |x| is above 0x7fffffff");
    }
    return hiAtLeast(absBits, h + 1);
  }

  /**
   * fdlibm's {@code hx < h} for the signed high word {@code hx} of the raw {@code bits}, one
   * signed 64-bit compare, for every int {@code h}: {@code bits = hx * 2^32 + lo} with
   * {@code 0 <= lo < 2^32}, so {@code hx < h} iff {@code bits < h * 2^32} ({@code vfdlibm}'s L18).
   */
  Cond signedHiBelow(VarkaVectorIR bits, int h) {
    return new Compare(CompareOp.LT, bits, lit(fromHiBits(h)));
  }

  /** fdlibm's {@code hx >= h} for the signed high word of the raw {@code bits}, as above (L18). */
  Cond signedHiAtLeast(VarkaVectorIR bits, int h) {
    if (h == Integer.MIN_VALUE) {
      throw VarkaErrors.illegalArgument("every high word is at least 0x80000000");
    }
    return new Compare(CompareOp.GT, bits, lit(fromHiBits(h) - 1));
  }

  /**
   * The compares read {@code |x|}'s high word, which is never negative; fdlibm's {@code hx} of
   * {@code |x|} compared with a negative constant is a compare this frame does not write.
   */
  private static void requireHighWord(int h) {
    if (h < 0) {
      throw VarkaErrors.illegalArgument("a high word of |x| is at least 0, not "
          + Integer.toHexString(h));
    }
  }

  /**
   * {@code __HI(y) += k << 20}: {@code k}, a long lane, added to each lane's binary exponent by
   * adding {@code k << 52} to {@code y}'s bits. The low word of {@code k << 52} is zero, so the
   * high word is the C's {@code int} sum modulo 2^32 and the low word is unchanged.
   */
  VarkaVectorIR addExponent(VarkaVectorIR y, VarkaVectorIR k) {
    return fromBits(add(bits(y), new BitOp(BitOpKind.SHL, k, lit(52L))));
  }

  // -------------------------------------------------------------------------------------------
  // The reduction e_exp.c and s_expm1.c share
  // -------------------------------------------------------------------------------------------

  /**
   * {@code x = k*ln2 + r}, {@code r = hi - lo}: {@code k} at the long lane, {@code t} its double,
   * and {@code hi}, {@code lo} and {@code r} at the double lane.
   */
  record Reduction(VarkaVectorIR k, VarkaVectorIR t, VarkaVectorIR hi, VarkaVectorIR lo,
      VarkaVectorIR r) {}

  /**
   * The far form of the reduction for every lane, as e_exp.c's lines 128-142 and s_expm1.c's
   * lines 162-175 both write it: {@code k = (int)(invln2*x + (xsb==0 ? 0.5 : -0.5))},
   * {@code t = k}, {@code hi = x - t*ln2_hi}, {@code lo = t*ln2_lo}. A lane whose {@code |x|} is
   * not above {@code 0.5 ln2} gets {@code k = 0} from the blend before the cast, so
   * {@code t = +0}, {@code hi = x} and {@code lo = +0} ({@code vfdlibm}'s L1); the near band takes
   * the far form's values exactly (L2, L10); and {@code (xsb==0 ? 0.5 : -0.5)} is 0.5 with
   * {@code x}'s sign bit (L5). The cast is one {@code D2L}, Java's {@code (long)} of the double,
   * which truncates toward zero as the C's {@code (int)} does: every lane whose result is kept
   * has {@code |kArg|} below {@code 2^11} ({@code exp} keeps the lanes below {@code o_threshold},
   * 709.78; {@code expm1} those below its filter; {@code sinh}, {@code cosh} and {@code tanh}
   * call {@code expm1Core} where {@code |x|}, or {@code 2|x|} for tanh, is below 22, and the
   * exp that {@code sinh} and {@code cosh} also run keeps {@code |x|} below 710.5, so
   * {@code |k|} is at most about 1024; the other lanes are blended over), so {@code D2L}'s
   * longer range changes no kept answer. Where
   * C2 does not lower {@code D2L} (level 2, {@link VarkaEmitOptions#convertsFallBack()}) and the
   * kernel bakes two or four long lanes, the emitter forms it as {@code D2I} then {@code I2L},
   * the C's own {@code int k} ({@code VarkaConversionLowering.takesIntForm}); at eight lanes or
   * an unbaked width it keeps the whole-range assembly. A NaN gives 0 and a huge lane
   * saturates under {@code D2I}, and those are the lanes a later blend replaces.
   * {@code t = (double)k} is the magic sum {@code dk} reads without {@code L2D} (L7).
   */
  Reduction reduce(VarkaVectorIR x, VarkaVectorIR bits, VarkaVectorIR absBits, double ln2hi) {
    Cond reduced = hiAbove(absBits, HX_HALF_LN2);
    VarkaVectorIR halF = fromBits(new BitOp(BitOpKind.OR,
        new BitOp(BitOpKind.AND, bits, lit(Long.MIN_VALUE)), lit(HALF_BITS)));
    VarkaVectorIR kArg = blend(reduced, add(mul(x, lit(INVLN2)), halF), lit(0.0));
    VarkaVectorIR k = new ConvertLane(kArg, LaneType.LONG, true);
    VarkaVectorIR t = dk(add(k, lit(DK_MAGIC_BITS)));
    VarkaVectorIR hi = sub(x, mul(t, lit(ln2hi)));
    VarkaVectorIR lo = mul(t, lit(LN2LO_0));
    return new Reduction(k, t, hi, lo, sub(hi, lo));
  }

  // -------------------------------------------------------------------------------------------
  // exp, from e_exp.c
  // -------------------------------------------------------------------------------------------

  // The constants of e_exp.c, each in its shortest decimal form (errorprone wants no digit the
  // double does not hold) with the C's two words beside it; VarkaMathPortSuite checks the bits.
  static final double ONE = 1.0;
  static final double TWOM1000 = 9.332636185032189e-302; // 2**-1000=0x01700000,0
  static final double O_THRESHOLD = 709.782712893384; // 0x40862E42, 0xFEFA39EF
  static final double U_THRESHOLD = -745.1332191019411; // 0xc0874910, 0xD52D3051
  static final double LN2HI_0 = 0.6931471803691238; // 0x3fe62e42, 0xfee00000
  static final double LN2LO_0 = 1.9082149292705877e-10; // 0x3dea39ef, 0x35793c76
  static final double INVLN2 = 1.4426950408889634; // 0x3ff71547, 0x652b82fe
  static final double P1 = 0.16666666666666602; // 0x3FC55555, 0x5555553E
  static final double P2 = -0.0027777777777015593; // 0xBF66C16C, 0x16BEBD93
  static final double P3 = 6.613756321437934e-05; // 0x3F11566A, 0xAF25DE2C
  static final double P4 = -1.6533902205465252e-06; // 0xBEBBBD41, 0xC5D26BF1
  static final double P5 = 4.1381367970572385e-08; // 0x3E663769, 0x72BEA4D0

  /** {@code |x| >= 709.78...}: the filter on non-finite, overflowing and underflowing lanes. */
  static final int HX_FILTER = 0x40862E42;
  /** {@code |x| > 0.5 ln2}: the lanes that are reduced. */
  static final int HX_HALF_LN2 = 0x3fd62e42;
  /** {@code |x| < 2**-28}: the lanes whose result is {@code one + x}. */
  static final int HX_TINY = 0x3e300000;
  /** {@code hx >= 0x7ff00000}: NaN or an infinity. */
  static final int HX_NON_FINITE = 0x7ff00000;
  /** The quiet bit of a double NaN: the bit {@code one/x +- one} sets in a NaN {@code x}. */
  static final long QUIET_BIT = 0x0008000000000000L;
  /** The smallest k whose scale-back is a plain exponent add; below it the result is tiny. */
  static final long K_MIN_NORMAL = -1021;
  /** The raw bits of 0.5, {@code halF[0]}; {@code halF[1]} is the same with the sign bit set. */
  static final long HALF_BITS = 0x3fe00000_00000000L;

  /** {@code StrictMath.exp(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR exp(VarkaVectorIR x) {
    return exp(x, Fault.NONE);
  }

  /**
   * The expansion, node for node {@code vfdlibm}'s {@code Exp.expBlended}, with its line
   * references to e_exp.c and its lemmas in {@code vfdlibm}'s {@code PROOFS.md}: every lane takes
   * the far reduction and the general tail (L1, L2), the high-word tests are signed compares of
   * {@code |x|}'s bits (L3), {@code halF[xsb]} is 0.5 with {@code x}'s sign (L5), the tiny lanes
   * keep {@code one + x} (L4), and the filter and the subnormal scale-back are computed in every
   * lane and blended in the C's order of precedence, the last blend winning.
   *
   * <p>Two compares are the IEEE forms the IR has, with the same masks as the library's: the
   * library's {@code x > O_THRESHOLD} is {@code O_THRESHOLD < x}, and its {@code IS_NAN} test is
   * {@code !(x == x)}, both false or true at exactly the same lanes, NaN included. The cast's
   * {@code k} is {@link #reduce}'s: one {@code D2L}, or {@code D2I} then {@code I2L} at a known
   * level 2 as that method says, and {@code (double)k} by {@link #dk} without {@code L2D}.
   *
   * <p>A null {@code x} answers null because the arm each blend chooses for it reads {@code x}:
   * a condition over {@code x} is unknown there, so the lane takes the {@code otherwise} arm,
   * which reads {@code x}; and the scale-back's condition reads {@code k}, which the reduction's
   * blend makes a valid 0 for a null lane, so it is known false and chooses
   * {@code addExponent(y, k)}, whose {@code y} reads {@code x}.
   */
  VarkaVectorIR exp(VarkaVectorIR x, Fault fault) {
    ExpBody b = expBody(x, fault, true);
    VarkaVectorIR result = b.result();
    // The filter, lines 117-125, in the C's order of precedence: overflow to +inf (huge*huge),
    // underflow to +0 (twom1000*twom1000), and the non-finite lanes last: x+x for a NaN, x for
    // +inf and 0.0 for -inf.
    Cond filterAtDouble = at(b.filter(), LaneType.DOUBLE);
    result = blend(new VarkaCondNodes.And(filterAtDouble,
        new Compare(CompareOp.IEEE_LT, lit(O_THRESHOLD), x)), lit(Double.POSITIVE_INFINITY),
        result);
    result = blend(new VarkaCondNodes.And(filterAtDouble,
        new Compare(CompareOp.IEEE_LT, x, lit(U_THRESHOLD))), lit(0.0), result);
    Cond isNaN = new Not(new Compare(CompareOp.IEEE_EQ, x, x));
    VarkaVectorIR special = blend(isNaN, add(x, x),
        blend(new Compare(CompareOp.LT, bits(x), lit(0L)), lit(0.0), x));
    return blend(Objects.requireNonNull(b.nonFinite()), special, result);
  }

  /**
   * What {@link #expBody} leaves to its callers: {@code result} is the lanes' answer through the
   * {@code |x| < 2^-28} blend, {@code filter} the lanes line 117's test sends to the C's rare
   * paths, {@code belowNormal} those whose scale-back is the subnormal one ({@code k < -1021}),
   * and {@code nonFinite} the NaN and infinite lanes; the last is null unless the body was built
   * blended.
   */
  private record ExpBody(VarkaVectorIR result, Cond filter, Cond belowNormal,
      @Nullable Cond nonFinite) {}

  /**
   * The body {@link #exp} and {@link #expDispatched} share, through the {@code |x| < 2^-28}
   * blend. Blended, it also computes the subnormal scale-back in every lane and blends it, and
   * builds the non-finite test; dispatched, it does neither, and a lane in {@code filter} or
   * {@code belowNormal} holds a value no one reads.
   */
  private ExpBody expBody(VarkaVectorIR x, Fault fault, boolean blended) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("exp takes a DOUBLE operand, not " + x.laneType());
    }
    double ln2hi = fault == Fault.CONSTANT_OFF_BY_ONE_ULP
        ? Math.nextUp(LN2HI_0) : LN2HI_0;
    long kMin = fault == Fault.THRESHOLD_MOVED ? K_MIN_NORMAL - 1 : K_MIN_NORMAL;
    VarkaVectorIR bits = bits(x);
    // Lines 112-114: xsb and hx, here the bits of |x| the long compares read (L3).
    VarkaVectorIR absBits = absBits(bits);
    // Lines 117, 118, 128 and 139: the filter, the reduced lanes, the tiny ones and the
    // non-finite ones; the near band, line 129, needs no test (L2).
    Cond filter = hiAtLeast(absBits, HX_FILTER);
    Cond isTiny = hiBelow(absBits, HX_TINY);
    Cond nonFinite = blended ? hiAtLeast(absBits, HX_NON_FINITE) : null;

    // Lines 128-142 in the far form for every lane: k = (int)(invln2*x+halF[xsb]); t = k;
    // hi = x - t*ln2HI[0]; lo = t*ln2LO[0].
    Reduction red = reduce(x, bits, absBits, ln2hi);
    VarkaVectorIR k = red.k();
    VarkaVectorIR hi = red.hi();
    VarkaVectorIR lo = red.lo();
    VarkaVectorIR r = red.r();

    // Lines 145-146: t = x*x; c = x - t*(P1+t*(P2+t*(P3+t*(P4+t*P5)))).
    VarkaVectorIR tt = mul(r, r);
    VarkaVectorIR poly = add(mul(tt, add(mul(tt, add(mul(tt, add(mul(tt, lit(P5)), lit(P4))),
        lit(P3))), lit(P2))), lit(P1));
    VarkaVectorIR c = sub(r, mul(tt, poly));
    // Line 148, y = one-((lo-(x*c)/(2.0-c))-hi), for every lane (L1).
    VarkaVectorIR loTerm = fault == Fault.DROP_CORRECTION ? lit(0.0) : lo;
    VarkaVectorIR y = sub(lit(ONE),
        sub(sub(loTerm, div(mul(r, c), sub(lit(2.0), c))), hi));

    // Lines 149-155, the scale-back: k >= -1021 adds k to y's exponent; below, k + 1000, then
    // the product with twom1000. Lines 139-141: |x| < 2**-28 returns one+x (L4).
    VarkaVectorIR result = addExponent(y, k);
    VarkaVectorIR subnormal = blended
        ? mul(addExponent(y, add(k, lit(1000L))), lit(TWOM1000)) : null;
    Cond belowNormal = new Compare(CompareOp.LT, k, lit(kMin));
    if (subnormal != null) {
      result = blend(belowNormal, subnormal, result);
    }
    result = blend(isTiny, add(lit(ONE), x), result);
    return new ExpBody(result, filter, belowNormal, nonFinite);
  }

  /**
   * {@code StrictMath.exp(x)} in every lane of the double node {@code x}, bit for bit, as a shape
   * dispatch (VARKA-358g), {@code vfdlibm}'s {@code Exp} finish arm: the common path in every
   * lane ({@link #expBody}, with no subnormal scale-back, overflow, underflow or non-finite
   * blend), and {@code StrictMath.exp}'s call over the lanes it does not answer, the lanes with
   * {@code |x| >= 709.78...} (line 117's filter: overflow, underflow, the infinities, NaN) or
   * {@code k < -1021} (the subnormal scale-back), which {@link MathFinish} makes only where one
   * is. A vector with none pays the common path and one compare. A null {@code x} answers null,
   * the finish's validity being the body's.
   */
  public VarkaVectorIR expDispatched(VarkaVectorIR x) {
    ExpBody b = expBody(x, Fault.NONE, false);
    return VarkaMathNodes.MathFinish.unary(MathFn.EXP,
        at(new VarkaCondNodes.Or(b.filter(), b.belowNormal()), LaneType.DOUBLE), b.result(), x);
  }

  // -------------------------------------------------------------------------------------------
  // expm1, from s_expm1.c
  // -------------------------------------------------------------------------------------------

  // The constants of s_expm1.c, lines 115-127, that e_exp.c does not share; its o_threshold,
  // ln2_hi, ln2_lo and invln2 are e_exp.c's O_THRESHOLD, LN2HI_0, LN2LO_0 and INVLN2.
  static final double HUGE = 1.0e+300;
  static final double TINY = 1.0e-300;
  static final double Q1 = -0.03333333333333313; // 0xBFA11111, 0x111110F4
  static final double Q2 = 0.0015873015872548146; // 0x3F5A01A0, 0x19FE5585
  static final double Q3 = -7.93650757867488e-05; // 0xBF14CE19, 0x9EAADBB7
  static final double Q4 = 4.008217827329362e-06; // 0x3ED0CFCA, 0x86E65239
  static final double Q5 = -2.0109921818362437e-07; // 0xBE8AFDB7, 0x6E09C32D

  /** {@code |x| >= 56*ln2}: the filter's outer test (line 146). */
  static final int HX_56_LN2 = 0x4043687A;
  /** {@code |x| < 2^-54}: the lanes whose result is {@code x} (line 177). */
  static final int HX_TINY_EXPM1 = 0x3c900000;
  /** {@code k > 56}: with {@code k <= -2}, the form that returns {@code 2^k*y - 1} (line 197). */
  static final long K_FAR = 56;
  /** {@code k < 20}: the form with {@code t = 1-2^-k}; from it on, {@code t = 2^-k} (line 203). */
  static final long K_SPLIT = 20;
  /** {@code __HI(1.0)}, the high word of {@code t} on the lanes neither form rewrites. */
  static final long ONE_HI = 0x3ff00000L;

  // sinh and cosh, from e_sinh.c and e_cosh.c

  // The constants of e_sinh.c and e_cosh.c, with the C's words beside them; the two files'
  // one, half and huge are ONE, 0.5 and HUGE, and the filter and the non-finite word are exp's.
  /**
   * {@code |x| < 1}: sinh's split between its two forms (e_sinh.c line 65), and asin's rare
   * bound {@code |x| >= 1} (e_asin.c line 80).
   */
  static final int HX_ONE = 0x3ff00000;
  /** {@code |x| < 22}: where both functions stop using expm1 and exp of {@code |x|} (line 61). */
  static final int HX_22 = 0x40360000;
  /**
   * {@code |x| < 0.5*ln2}, e_cosh.c line 62's word; {@link #HX_HALF_LN2} is one word lower and is
   * not it.
   */
  static final int HX_COSH_SMALL = 0x3fd62e43;
  /** {@code |x| < 2^-55}: the lanes whose cosh is {@code one + t} (e_cosh.c line 65). */
  static final int HX_TINY_55 = 0x3c800000;
  /** The bits of 710.4758600739439, both files' overflow threshold: 0x408633ce, 0x8fb9f87d. */
  static final long OVERFLOW_WINDOW_BITS = 0x408633CE_8FB9F87DL;
  /** e_sinh.c's {@code shuge}. */
  static final double SHUGE = 1.0e307;

  /** {@code StrictMath.expm1(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR expm1(VarkaVectorIR x) {
    return expm1(x, Fault.NONE);
  }

  /**
   * The expansion, node for node {@code vfdlibm}'s {@code Expm1.expm1Blended}, with its line
   * references to s_expm1.c and its lemmas in {@code vfdlibm}'s {@code PROOFS.md}: the reduction is
   * exp's ({@link #reduce}, L10), the {@code k == 0} return {@code x - (x*e-hxs)} is the other
   * forms' {@code x - e} with {@code c = +0} on those lanes (L11), the seven forms chosen by
   * {@code k} are computed in every lane and blended in the C's order, and the early returns, the
   * filter and {@code |x| < 2^-54}, are blended over them last.
   *
   * <p>The library holds the C's {@code int} words in int lanes; here they are long lanes, as in
   * {@link #exp}: the high-word tests are signed compares of {@code |x|}'s bits (L3), {@code k}'s
   * tests are long compares of {@code k} widened, and the words {@code 0x3ff00000-(0x200000>>k)}
   * and {@code (0x3ff-k)<<20} are long arithmetic, shifted by {@code k} lane by lane. On a lane
   * whose form reads a word the two agree: {@code 2 <= k < 20} keeps {@code 0x200000>>k} positive,
   * so the unsigned shift written here is the C's signed one, and {@code 20 <= k <= 56} keeps
   * {@code (0x3ff-k)<<20} in {@code [0, 2^31)}; {@code __HI(t) = w} on a zero low word is
   * {@code w << 32}, whose bits above the word shift out. A word on a lane that does not read it
   * is never kept, whatever the shift count there.
   *
   * <p>A null {@code x} answers null as {@code exp}'s does: the reduction's blend makes {@code k}
   * a valid 0 there, so each test of {@code k} is known and the {@code k == 0} blend takes
   * {@code x - e}, which reads {@code x}; every other condition reads {@code x}, is unknown, and
   * takes its {@code otherwise} arm.
   */
  VarkaVectorIR expm1(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("expm1 takes a DOUBLE operand, not " + x.laneType());
    }
    VarkaVectorIR result = expm1Core(x, fault);
    VarkaVectorIR bits = bits(x);
    // Lines 140-143: hx = __HI(x); xsb = hx&0x80000000; hx &= 0x7fffffff.
    VarkaVectorIR absBits = absBits(bits);
    Cond negative = new Compare(CompareOp.LT, bits, lit(0L));
    // Lines 146, 147, 148 and 177; line 162's test is the reduction's, and line 163's near band
    // needs no test of its own (L10).
    Cond big = hiAtLeast(absBits, HX_56_LN2);
    Cond filter = hiAtLeast(absBits, HX_FILTER);
    Cond nonFinite = hiAtLeast(absBits, HX_NON_FINITE);
    Cond isTiny = hiBelow(absBits, HX_TINY_EXPM1);

    // The early returns, lines 146-158 and 177-179, a later blend winning where two overlap, as
    // the C's earlier return does. Lines 155-157: x < -56*ln2 returns tiny-one (-1.0) where
    // x+tiny < 0.0, which every such finite x is.
    result = blend(new VarkaCondNodes.And(at(new VarkaCondNodes.And(negative, big),
        LaneType.DOUBLE), new Compare(CompareOp.IEEE_LT, add(x, lit(TINY)), lit(0.0))),
        lit(TINY - ONE), result);
    // Line 153: x > o_threshold returns huge*huge, +inf.
    result = blend(new VarkaCondNodes.And(at(filter, LaneType.DOUBLE),
        new Compare(CompareOp.IEEE_LT, lit(O_THRESHOLD), x)), lit(HUGE * HUGE), result);
    // Lines 148-151: x+x for a NaN, x for +inf and -1.0 for -inf.
    Cond isNaN = new Not(new Compare(CompareOp.IEEE_EQ, x, x));
    result = blend(nonFinite, blend(isNaN, add(x, x), blend(negative, lit(-1.0), x)), result);
    return blend(isTiny, expm1Tiny(x), result);
  }

  /**
   * Lines 177-179 of s_expm1.c, {@code |x| < 2^-54}: {@code t = huge+x; return x - (t-(huge+x))}.
   */
  private VarkaVectorIR expm1Tiny(VarkaVectorIR x) {
    VarkaVectorIR tinyT = add(x, lit(HUGE));
    return sub(x, sub(tinyT, add(x, lit(HUGE))));
  }

  /**
   * s_expm1.c's common path: every form of {@code k} blended, without the early returns of lines
   * 146-158 and 177-179, which {@link #expm1} blends over it. A caller whose lanes take none of
   * those returns reads {@code expm1}'s value here ({@code VARKA-357.md} 12.3.2).
   */
  VarkaVectorIR expm1Core(VarkaVectorIR x, Fault fault) {
    double ln2hi = fault == Fault.CONSTANT_OFF_BY_ONE_ULP
        ? Math.nextUp(LN2HI_0) : LN2HI_0;
    long kFar = fault == Fault.THRESHOLD_MOVED ? K_FAR - 1 : K_FAR;
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);

    // Lines 162-175: the reduction, then x = hi - lo (here r) and c = (hi-x)-lo.
    Reduction red = reduce(x, bits, absBits, ln2hi);
    VarkaVectorIR k = red.k();
    VarkaVectorIR r = red.r();
    VarkaVectorIR c = fault == Fault.DROP_CORRECTION
        ? lit(0.0) : sub(sub(red.hi(), r), red.lo());

    // Lines 184-188: hfx = 0.5*x; hxs = x*hfx; r1 = one+hxs*(Q1+hxs*(Q2+hxs*(Q3+hxs*(Q4+hxs*
    // Q5)))); t = 3.0-r1*hfx; e = hxs*((r1-t)/(6.0 - x*t)), each product with the library's
    // operand order, the same rounding of the same exact product.
    VarkaVectorIR hfx = mul(r, lit(0.5));
    VarkaVectorIR hxs = mul(r, hfx);
    VarkaVectorIR r1 = add(lit(ONE), mul(add(mul(add(mul(add(mul(add(mul(hxs, lit(Q5)),
        lit(Q4)), hxs), lit(Q3)), hxs), lit(Q2)), hxs), lit(Q1)), hxs));
    VarkaVectorIR tt = sub(lit(3.0), mul(r1, hfx));
    VarkaVectorIR e = mul(hxs, div(sub(r1, tt), sub(lit(6.0), mul(r, tt))));
    // Lines 191-192: e = (x*(e-c)-c); e -= hxs; and x - e, line 189's return on k == 0 (L11).
    VarkaVectorIR em = sub(sub(mul(r, sub(e, c)), c), hxs);
    VarkaVectorIR rMinusE = sub(r, em);

    // The masks of k. Line 197: k <= -2 || k > 56. Line 203: k < 20, among the rest of k >= 2.
    Cond far = new VarkaCondNodes.Or(new Compare(CompareOp.LE, k, lit(-2L)),
        new Compare(CompareOp.GT, k, lit(kFar)));
    Cond mid = new VarkaCondNodes.And(new Compare(CompareOp.GE, k, lit(2L)),
        new Compare(CompareOp.LT, k, lit(K_SPLIT)));
    Cond high = new VarkaCondNodes.And(new Compare(CompareOp.GE, k, lit(K_SPLIT)), new Not(far));
    // Lines 202-208: __HI(t) = 0x3ff00000 - (0x200000>>k) below k = 20, (0x3ff-k)<<20 from it
    // on, and one's high word on the far lanes; t's low word is one's, 0.
    VarkaVectorIR midWord = sub(lit(ONE_HI), new BitOp(BitOpKind.USHR, lit(0x200000L), k));
    VarkaVectorIR highWord = new BitOp(BitOpKind.SHL, sub(lit(0x3ffL), k), lit(20L));
    VarkaVectorIR tWord = blend(high, highWord, blend(mid, midWord, lit(ONE_HI)));
    VarkaVectorIR tv = fromBits(new BitOp(BitOpKind.SHL, tWord, lit(32L)));
    // Line 198, y = one-(e-x), and line 205, y = t-(e-x): one operation, t's word picked per
    // lane. Lines 209-210: y = x-(e+t); y += one.
    VarkaVectorIR y = blend(high, add(sub(r, add(em, tv)), lit(ONE)), sub(tv, sub(em, r)));
    // Lines 199, 206 and 211: __HI(y) += (k<<20); line 200: the far lanes return y-one.
    VarkaVectorIR scaled = addExponent(y, k);
    VarkaVectorIR result = blend(far, sub(scaled, lit(ONE)), scaled);
    // Lines 194-196, k == 1: -2.0*(e-(x+0.5)) for x < -0.25, else one+2.0*(x-e).
    VarkaVectorIR kOne = blend(new Compare(CompareOp.IEEE_LT, r, lit(-0.25)),
        mul(sub(em, add(r, lit(0.5))), lit(-2.0)), add(mul(rMinusE, lit(2.0)), lit(ONE)));
    result = blend(new Compare(CompareOp.EQ, k, lit(1L)), kOne, result);
    // Line 193, k == -1: 0.5*(x-e)-0.5.
    result = blend(new Compare(CompareOp.EQ, k, lit(-1L)),
        sub(mul(rMinusE, lit(0.5)), lit(0.5)), result);
    // Line 189, k == 0: x - (x*e-hxs), here x-e (L11).
    result = blend(new Compare(CompareOp.EQ, k, lit(0L)), rMinusE, result);
    return result;
  }

  // -------------------------------------------------------------------------------------------
  // log, from e_log.c
  // -------------------------------------------------------------------------------------------

  // The constants of e_log.c that e_exp.c does not share, in their shortest decimal forms with
  // the C's words beside them; its ln2_hi and ln2_lo are e_exp.c's LN2HI_0 and LN2LO_0.
  static final double TWO54 = 1.8014398509481984e16; // 0x43500000, 0x00000000
  static final double LG1 = 0.6666666666666735; // 0x3FE55555, 0x55555593
  static final double LG2 = 0.3999999999940942; // 0x3FD99999, 0x9997FA04
  static final double LG3 = 0.2857142874366239; // 0x3FD24924, 0x94229359
  static final double LG4 = 0.22222198432149784; // 0x3FCC71C5, 0x1D8E78AF
  static final double LG5 = 0.1818357216161805; // 0x3FC74664, 0x96CB03DE
  static final double LG6 = 0.15313837699209373; // 0x3FC39A09, 0xD078C69F
  static final double LG7 = 0.14798198605116586; // 0x3FC2F112, 0xDF3E5244
  /** Line 117's {@code 0.33333333333333333}, the double 0x3fd5555555555555. */
  static final double THIRD = 0.3333333333333333;

  /** The bits of {@code Double.MIN_NORMAL}, the lowest common lane: high word 0x00100000. */
  static final long COMMON_LO = 0x00100000_00000000L;
  /** The bits of +inf, above the highest common lane: high word {@code 0x7ff00000}. */
  static final long COMMON_HI = 0x7ff00000_00000000L;
  /** Line 110's {@code 0x95f64}: it carries into bit 20 when {@code 1+f >= sqrt(2)}. */
  static final long SQRT2_SPLIT = 0x95f64;
  /** Line 124's {@code 0x6147a}: the lowest {@code hx} with {@code i > 0}. */
  static final long HX_BAND_LO = 0x6147a;
  /** Line 126's {@code 0x6b851}: the highest {@code hx} with {@code i > 0}. */
  static final long HX_BAND_HI = 0x6b851;
  /** {@code 0x1.8p52}, whose ulp is 1, and its bits: {@code (double)k} without {@code L2D}. */
  static final double DK_MAGIC = 0x1.8p52;
  static final long DK_MAGIC_BITS = 0x43380000_00000000L;
  /** The significand bits of a high word, {@code 0x000fffff}. */
  static final long HI_SIGNIFICAND = 0x000fffffL;

  /** {@code StrictMath.log(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR log(VarkaVectorIR x) {
    return log(x, Fault.NONE);
  }

  /** {@code lo <= b < hi} for the long node {@code b}, one signed compare (L9). */
  private Cond inRange(VarkaVectorIR b, long lo, long hi) {
    return new Compare(CompareOp.LT, add(b, lit(Long.MIN_VALUE - lo)),
        lit(Long.MIN_VALUE + (hi - lo)));
  }

  /** The double {@code k} for the long node {@code kBits = k + DK_MAGIC_BITS}, exactly (L7). */
  private VarkaVectorIR dk(VarkaVectorIR kBits) {
    return sub(fromBits(kBits), lit(DK_MAGIC));
  }

  /**
   * The expansion, node for node {@code vfdlibm}'s {@code Log.logBlended}, with its line
   * references to e_log.c and its lemmas: the C's int words in long lanes (L8), {@code dk} without
   * {@code L2D} (L7), the common and subnormal lanes by one biased compare (L9), and every return
   * in its {@code k != 0} form, which with {@code dk = +0} gives the {@code k == 0} form's bits
   * (L6). The rare lanes, {@code x <= 0}, the subnormals, the NaNs and {@code +inf}, are computed
   * in every lane and blended last; a subnormal is scaled by {@code 2^54} first, as the C does.
   *
   * <p>A null {@code x} answers null: every condition reads {@code x}, so it is unknown there and
   * each blend takes its {@code otherwise} arm, and the chain of those arms ends in the general
   * form, which reads {@code x}.
   */
  VarkaVectorIR log(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("log takes a DOUBLE operand, not " + x.laneType());
    }
    VarkaVectorIR bits = bits(x);
    // Lines 100 and 107: the common lanes, 0x00100000 <= hx < 0x7ff00000 for the C's signed hx;
    // line 104: the subnormals, bits in [1, COMMON_LO), scaled by two54 with k starting at -54.
    Cond common = inRange(bits, COMMON_LO, COMMON_HI);
    Cond subnormal = inRange(bits, 1L, COMMON_LO);
    VarkaVectorIR xs = blend(subnormal, mul(x, lit(TWO54)), x);
    VarkaVectorIR result = logCore(xs, subnormal, fault);
    // The rare paths, in the C's order of precedence, the last blend winning. Line 107: x+x for
    // +inf and a positive NaN. Line 103: (x-x)/zero for a set sign bit, -inf and a negative NaN
    // among them. Line 102: -two54/zero, -inf, for +-0.
    Cond negative = new Compare(CompareOp.LT, bits, lit(0L));
    Cond positiveNonFinite = new Not(new VarkaCondNodes.Or(
        new VarkaCondNodes.Or(common, subnormal), negative));
    result = blend(positiveNonFinite, add(x, x), result);
    result = blend(negative, div(sub(x, x), lit(0.0)), result);
    return blend(new Compare(CompareOp.IEEE_EQ, x, lit(0.0)), lit(-TWO54 / 0.0), result);
  }

  /**
   * e_log.c's common path in every lane, {@code vfdlibm}'s {@code Log.logCore}: the C's result for
   * each lane holding a positive normal finite {@code xs}, an unspecified value elsewhere.
   * {@code scaled}, when not null, marks the lanes whose {@code xs} is a subnormal scaled by
   * {@code 2^54}, whose {@code k} starts at -54.
   */
  VarkaVectorIR logCore(VarkaVectorIR xs, @Nullable Cond scaled, Fault fault) {
    double ln2hi = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? Math.nextUp(LN2HI_0) : LN2HI_0;
    long split = fault == Fault.THRESHOLD_MOVED ? SQRT2_SPLIT + 1 : SQRT2_SPLIT;
    // Lines 105-112 in the long lanes of the bits (L8): hx = __HI(x); k += (hx>>20)-1023, held
    // as k plus the bits of 0x1.8p52 (L7), the two constants added as one; hx &= 0x000fffff;
    // i = (hx+0x95f64)&0x100000; __HI(x) = hx|(i^0x3ff00000); k += (i>>20). The shifts are
    // logical: hx and i are never negative as longs.
    VarkaVectorIR xsBits = bits(xs);
    VarkaVectorIR hx = new BitOp(BitOpKind.USHR, xsBits, lit(32L));
    VarkaVectorIR kBits = add(new BitOp(BitOpKind.USHR, hx, lit(20L)),
        lit(DK_MAGIC_BITS - 1023));
    if (scaled != null) {
      kBits = blend(scaled, add(kBits, lit(-54L)), kBits);
    }
    VarkaVectorIR hxm = new BitOp(BitOpKind.AND, hx, lit(HI_SIGNIFICAND));
    VarkaVectorIR i = new BitOp(BitOpKind.AND, add(hxm, lit(split)), lit(0x100000L));
    VarkaVectorIR xn = fromBits(new BitOp(BitOpKind.OR,
        new BitOp(BitOpKind.AND, xsBits, lit(LOW_WORD)),
        new BitOp(BitOpKind.SHL, new BitOp(BitOpKind.OR, hxm,
            new BitOp(BitOpKind.XOR, i, lit(ONE_HI))), lit(32L))));
    kBits = add(kBits, new BitOp(BitOpKind.USHR, i, lit(20L)));
    // Line 114: (0x000fffff&(2+hx))<3, |f| < 2**-20. Lines 124-131: i = hx-0x6147a;
    // j = 0x6b851-hx; i |= j; i > 0.
    Cond small = new Compare(CompareOp.LT,
        new BitOp(BitOpKind.AND, add(hxm, lit(2L)), lit(HI_SIGNIFICAND)), lit(3L));
    Cond band = new Compare(CompareOp.GT, new BitOp(BitOpKind.OR, sub(hxm, lit(HX_BAND_LO)),
        sub(lit(HX_BAND_HI), hxm)), lit(0L));
    VarkaVectorIR dk = dk(kBits);

    // Line 113: f = x-1.0, and k*ln2 in two parts.
    VarkaVectorIR f = sub(xn, lit(ONE));
    VarkaVectorIR dkHi = mul(dk, lit(ln2hi));
    VarkaVectorIR dkLo = fault == Fault.DROP_CORRECTION ? lit(0.0) : mul(dk, lit(LN2LO_0));
    // Lines 121-130: s = f/(2.0+f); z = s*s; w = z*z; t1 = w*(Lg2+w*(Lg4+w*Lg6));
    // t2 = z*(Lg1+w*(Lg3+w*(Lg5+w*Lg7))); R = t2+t1.
    VarkaVectorIR s = div(f, add(lit(2.0), f));
    VarkaVectorIR z = mul(s, s);
    VarkaVectorIR w = mul(z, z);
    VarkaVectorIR t1 = mul(w, add(mul(w, add(mul(w, lit(LG6)), lit(LG4))), lit(LG2)));
    VarkaVectorIR t2 = mul(z, add(mul(w, add(mul(w, add(mul(w, lit(LG7)), lit(LG5))),
        lit(LG3))), lit(LG1)));
    VarkaVectorIR r = add(t2, t1);

    // Every return in its k != 0 form (L6). Lines 136-137, i <= 0:
    // dk*ln2_hi-((s*(f-R)-dk*ln2_lo)-f).
    VarkaVectorIR result = sub(dkHi, sub(sub(mul(s, sub(f, r)), dkLo), f));
    // Lines 132-134, i > 0: hfsq = 0.5*f*f; dk*ln2_hi-((hfsq-(s*(hfsq+R)+dk*ln2_lo))-f).
    VarkaVectorIR hfsq = mul(mul(f, lit(0.5)), f);
    result = blend(band, sub(dkHi, sub(sub(hfsq, add(mul(s, add(hfsq, r)), dkLo)), f)), result);
    // Lines 117-119, |f| < 2**-20: R = f*f*(0.5-0.33333333333333333*f);
    // dk*ln2_hi-((R-dk*ln2_lo)-f). Lines 115-116, f == 0: dk*ln2_hi+dk*ln2_lo.
    VarkaVectorIR rSmall = mul(mul(f, f), sub(lit(0.5), mul(f, lit(THIRD))));
    result = blend(small, sub(dkHi, sub(sub(rSmall, dkLo), f)), result);
    Cond fIsZero = new VarkaCondNodes.And(new Compare(CompareOp.IEEE_EQ, f, lit(0.0)),
        at(small, LaneType.DOUBLE));
    return blend(fIsZero, add(dkHi, dkLo), result);
  }

  // -------------------------------------------------------------------------------------------
  // log10, from e_log10.c
  // -------------------------------------------------------------------------------------------

  // The constants of e_log10.c, lines 54-57, in their shortest decimal forms; its two54 is
  // e_log.c's TWO54.
  static final double IVLN10 = 0.4342944819032518; // 0x3FDBCB7B, 0x1526E50E
  static final double LOG10_2HI = 0.30102999566361177; // 0x3FD34413, 0x509F6000
  static final double LOG10_2LO = 3.694239077158931e-13; // 0x3D59FEF3, 0x11F12B36

  /** {@code StrictMath.log10(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR log10(VarkaVectorIR x) {
    return log10(x, Fault.NONE);
  }

  /**
   * The expansion, node for node {@code vfdlibm}'s {@code Log10.log10Blended} with the C's int
   * words in long lanes, as {@link #logCore} holds them (L8): read {@code k} from the high word,
   * set {@code i = 1} when {@code k < 0}, rewrite the high word's exponent so the lane lies in
   * {@code [1, 2)} or {@code [0.5, 1)}, and return
   * {@code (y*log10_2lo + ivln10*log(x)) + y*log10_2hi} with {@code y = k + i}, {@code log} being
   * e_log.c's common path of the rescaled lane, a positive normal double in every lane.
   *
   * <p>Three forms differ from the library's int lanes, on the lanes whose result is kept, the
   * positive finite ones, without changing a value: {@code hx} is the bits' high word by a logical
   * shift, the C's signed one there; {@code i = ((unsigned)k&0x80000000)>>31} is {@code k}'s sign
   * bit as a long, 1 exactly where {@code k < 0}; and {@code y = (double)(k+i)} is L7's exact add
   * and subtract of {@code 0x1.8p52}, where the library writes an exact {@code I2D}. The rare
   * tests are on the scaled lane's bits: {@code hx >= 0x7ff00000} for the signed {@code hx} is the
   * signed {@code bits >= 0x7ff00000_00000000}, and {@code hx < 0} is {@code bits < 0} (L9's
   * argument on the raw bits).
   *
   * <p>A null {@code x} answers null: every condition reads {@code x}, so each blend takes its
   * {@code otherwise} arm, and those arms end in the general form, which reads {@code x}.
   */
  VarkaVectorIR log10(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("log10 takes a DOUBLE operand, not " + x.laneType());
    }
    double ivln10 = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? Math.nextUp(IVLN10) : IVLN10;
    double subnormalBound = fault == Fault.SUBNORMAL_THRESHOLD_MOVED
        ? Double.longBitsToDouble(fromHiBits(0x000fffff)) : Double.MIN_NORMAL;
    // Line 80: a subnormal is scaled by two54, and k starts at -54.
    Cond subnormal = new VarkaCondNodes.And(new Compare(CompareOp.IEEE_LT, lit(0.0), x),
        new Compare(CompareOp.IEEE_LT, x, lit(subnormalBound)));
    VarkaVectorIR xs = blend(subnormal, mul(x, lit(TWO54)), x);
    // Lines 81 and 84: hx = __HI(x); k += (hx>>20)-1023.
    VarkaVectorIR xsBits = bits(xs);
    VarkaVectorIR hx = new BitOp(BitOpKind.USHR, xsBits, lit(32L));
    VarkaVectorIR k = sub(new BitOp(BitOpKind.USHR, hx, lit(20L)), lit(1023L));
    k = blend(subnormal, add(k, lit(-54L)), k);
    // Line 85: i = ((unsigned)k&0x80000000)>>31.
    VarkaVectorIR i = new BitOp(BitOpKind.USHR,
        fault == Fault.THRESHOLD_MOVED ? sub(k, lit(1L)) : k, lit(63L));
    // Lines 86 and 88: hx = (hx&0x000fffff)|((0x3ff-i)<<20); __HI(x) = hx.
    VarkaVectorIR hxn = new BitOp(BitOpKind.OR, new BitOp(BitOpKind.AND, hx, lit(HI_SIGNIFICAND)),
        new BitOp(BitOpKind.SHL, sub(lit(0x3ffL), i), lit(20L)));
    VarkaVectorIR xn = fromBits(new BitOp(BitOpKind.OR,
        new BitOp(BitOpKind.AND, xsBits, lit(LOW_WORD)),
        new BitOp(BitOpKind.SHL, hxn, lit(32L))));
    // Line 89's __ieee754_log(x) of the rescaled x, and line 87's y = (double)(k+i) (L7).
    VarkaVectorIR logx = logCore(xn, null, Fault.NONE);
    VarkaVectorIR y = dk(add(add(k, i), lit(DK_MAGIC_BITS)));
    // Lines 89-90: z = y*log10_2lo + ivln10*log(x); return z+y*log10_2hi, the product written
    // log(x)*ivln10 as the library writes it, the same rounding of the same exact product.
    VarkaVectorIR yLo = fault == Fault.DROP_CORRECTION ? lit(0.0) : mul(y, lit(LOG10_2LO));
    VarkaVectorIR result = add(add(yLo, mul(logx, lit(ivln10))), mul(y, lit(LOG10_2HI)));
    // The rare paths, the last blend winning. Line 83: x+x for +inf and a positive NaN. Line 79:
    // (x-x)/zero for a set sign bit. Line 78: -two54/zero, -inf, for +-0.
    result = blend(new Compare(CompareOp.GT, xsBits, lit(COMMON_HI - 1)), add(x, x), result);
    result = blend(new Compare(CompareOp.LT, xsBits, lit(0L)), div(sub(x, x), lit(0.0)), result);
    return blend(new Compare(CompareOp.IEEE_EQ, x, lit(0.0)), lit(-TWO54 / 0.0), result);
  }

  // -------------------------------------------------------------------------------------------
  // pow, from e_pow.c
  // -------------------------------------------------------------------------------------------

  // The constants of e_pow.c, each in its shortest decimal form with the C's words beside it;
  // its P1 to P5 are e_exp.c's, and its ln2 terms are POW_LG2, POW_LG2_H and POW_LG2_L (LG2 is
  // e_log.c's). VarkaPowPortSuite checks the bits.
  static final double BP1 = 1.5;
  static final double DP_H1 = 0.5849624872207642; // 0x3FE2B803, 0x40000000
  static final double DP_L1 = 1.350039202129749e-08; // 0x3E4CFDEB, 0x43CFD006
  static final double POW_L1 = 0.5999999999999946; // 0x3FE33333, 0x33333303
  static final double POW_L2 = 0.4285714285785502; // 0x3FDB6DB6, 0xDB6FABFF
  static final double POW_L3 = 0.33333332981837743; // 0x3FD55555, 0x518F264D
  static final double POW_L4 = 0.272728123808534; // 0x3FD17460, 0xA91D4101
  static final double POW_L5 = 0.23066074577556175; // 0x3FCD864A, 0x93C9DB65
  static final double POW_L6 = 0.20697501780033842; // 0x3FCA7E28, 0x4A454EEF
  static final double POW_LG2 = 0.6931471805599453; // 0x3FE62E42, 0xFEFA39EF
  static final double POW_LG2_H = 0.6931471824645996; // 0x3FE62E43, 0x00000000
  static final double POW_LG2_L = -1.904654299957768e-09; // 0xBE205C61, 0x0CA86C39
  static final double CP = 0.9617966939259756; // 0x3FEEC709, 0xDC3A03FD
  static final double CP_H = 0.9617967009544373; // 0x3FEEC709, 0xE0000000
  static final double CP_L = -7.028461650952758e-09; // 0xBE3E2FE0, 0x145B01F5

  /** Line 220's {@code j <= 0x3988E}: the highest {@code j} of {@code k = 0}. */
  static final long SPLIT_LOW = 0x3988E;
  /** Line 221's {@code j < 0xBB67A}: the first {@code j} above {@code k = 1} is {@code 0xBB67A}. */
  static final long SPLIT_HIGH = 0xBB67A;
  /** Line 266's {@code 0x40900000}: {@code z >= 1024}. */
  static final long OVERFLOW_WORD = 0x40900000L;
  /** Line 272's {@code 0x4090cc00}: {@code |z|} at or above 1075's word. */
  static final long UNDERFLOW_WORD = 0x4090cc00L;
  /** Line 282's {@code 0x3fe00000}: {@code |z|} above one half. */
  static final long HALF_WORD = 0x3fe00000L;
  /** Line 191's {@code 0x41e00000}: {@code |y|} above 2**31. */
  static final int HY_HUGE = 0x41e00000;
  /** The bits of 1.0, the lane {@code x == 1} (line 169's early returns). */
  static final long X_ONE_BITS = 0x3ff00000_00000000L;
  /** The bits of 1, -1, 2 and 0.5: the {@code y} the C answers before its general path. */
  static final long[] Y_SPECIAL_BITS = {
    0x3ff00000_00000000L, 0xbff00000_00000000L, 0x40000000_00000000L, 0x3fe00000_00000000L};
  /** The mask of {@code __LO(v) = 0}: the high word's 32 bits. */
  static final long HIGH_WORD = 0xffffffff_00000000L;

  /** {@code a & b}, the long lane's. */
  private static VarkaVectorIR bitAnd(VarkaVectorIR a, VarkaVectorIR b) {
    return new BitOp(BitOpKind.AND, a, b);
  }

  private static VarkaVectorIR bitOr(VarkaVectorIR a, VarkaVectorIR b) {
    return new BitOp(BitOpKind.OR, a, b);
  }

  private static VarkaVectorIR bitXor(VarkaVectorIR a, VarkaVectorIR b) {
    return new BitOp(BitOpKind.XOR, a, b);
  }

  /** {@code a << b}, by a node. */
  private static VarkaVectorIR shl(VarkaVectorIR a, VarkaVectorIR b) {
    return new BitOp(BitOpKind.SHL, a, b);
  }

  /** {@code a >> b}, arithmetic: the C's signed {@code int} shift on a sign-extended word. */
  private static VarkaVectorIR sar(VarkaVectorIR a, VarkaVectorIR b) {
    return new BitOp(BitOpKind.SHR, a, b);
  }

  /** {@code a >>> b}, logical. */
  private static VarkaVectorIR ushr(VarkaVectorIR a, VarkaVectorIR b) {
    return new BitOp(BitOpKind.USHR, a, b);
  }

  /** {@code a == bits}, on the long lane. */
  private Cond eq(VarkaVectorIR a, long bits) {
    return new Compare(CompareOp.EQ, a, lit(bits));
  }

  /** {@code __LO(v) = 0}. */
  private VarkaVectorIR lowCleared(VarkaVectorIR v) {
    return fromBits(bitAnd(bits(v), lit(HIGH_WORD)));
  }

  /**
   * {@code c_0 + t*(c_1 + t*(... + t*c_n))} in the C's order, from the coefficients given
   * highest first, {@code c_n, ..., c_0}.
   */
  private VarkaVectorIR horner(VarkaVectorIR t, double... highestFirst) {
    VarkaVectorIR acc = lit(highestFirst[0]);
    for (int i = 1; i < highestFirst.length; i++) {
      acc = add(lit(highestFirst[i]), mul(t, acc));
    }
    return acc;
  }

  /** {@code StrictMath.pow(x, y)} in every lane of the double nodes {@code x} and {@code y}. */
  public VarkaVectorIR pow(VarkaVectorIR x, VarkaVectorIR y) {
    return pow(x, y, Fault.NONE);
  }

  /**
   * The expansion, node for node {@code vfdlibm}'s {@code Pow.pow}, with its line references to
   * e_pow.c and its lemmas in {@code vfdlibm}'s {@code PROOFS.md}: the guard is L19's seven
   * parts as one condition and the lanes it names are finished by {@code StrictMath.pow}
   * ({@link MathFinish}, the call {@code MathBinary} makes); every other lane takes lines 210 to
   * 307 with the C's choices as blends (L13). {@code vfdlibm}'s {@code int} words are held in
   * long lanes, sign-extended where the C's word is signed (L25, with L8, L15, L17 and L18), the
   * shift counts stay in range on a lane the guard keeps (L25 b), {@code (double)n} is L7's, the
   * common lanes are one biased compare (L9), the compares of {@code |y|}'s word are L3's, and
   * line 307's {@code __HI(z) += (n<<20)} is L20's.
   *
   * <p>A null operand answers null: every condition is unknown on it, so the finish makes no
   * call there, and the finish's word is its vector's. The vector is a chain of strict
   * operations from {@code x} and {@code y}: each blend's arms end in an add or a multiply with
   * a value made from an operand (its literal arms, {@code bp}, {@code dp_h}, {@code dp_l},
   * {@code k<<18} and the zero of {@code nExp}, all flow into one).
   */
  VarkaVectorIR pow(VarkaVectorIR x, VarkaVectorIR y, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE || y.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("pow takes DOUBLE operands, not " + x.laneType()
          + " and " + y.laneType());
    }
    VarkaVectorIR xb = bits(x);
    VarkaVectorIR yb = bits(y);
    VarkaVectorIR ay = absBits(yb);
    // L19 parts 1 to 5, on the arguments (L25 a). Part 1: 0x00100000 <= hx < 0x7ff00000 for the
    // C's signed hx, one biased compare of x's bits (L9); the fault reads |x|'s bits.
    Cond common = inRange(fault == Fault.GUARD_ADMITS_NEGATIVE_X ? absBits(xb) : xb,
        COMMON_LO, COMMON_HI);
    Cond rare = new VarkaCondNodes.Or(new Not(common), eq(xb, X_ONE_BITS));  // part 2, x == 1
    rare = new VarkaCondNodes.Or(rare, eq(ay, 0L));                            // part 3, y zero
    rare = new VarkaCondNodes.Or(rare, hiAbove(ay, HY_HUGE));                  // part 4, line 191
    for (long special : Y_SPECIAL_BITS) {
      rare = new VarkaCondNodes.Or(rare, eq(yb, special));                     // part 5
    }
    // Lines 214-215 (line 212 is not taken on a common lane, where ix = hx > 0):
    // n = (ix>>20)-0x3ff; j = ix&0x000fffff.
    VarkaVectorIR ix = ushr(xb, lit(32L));
    VarkaVectorIR n = sub(ushr(ix, lit(20L)), lit(0x3ffL));
    VarkaVectorIR j = bitAnd(ix, lit(HI_SIGNIFICAND));
    // Lines 217-221: ix = j|0x3ff00000; k = 0, 1, or 0 with n += 1 and ix -= 0x00100000.
    VarkaVectorIR ixn = bitOr(j, lit(ONE_HI));
    Cond pastLow = new Compare(CompareOp.GT, j, lit(SPLIT_LOW));
    Cond belowHigh = new Compare(CompareOp.LT, j, lit(SPLIT_HIGH));
    Cond k1 = new VarkaCondNodes.And(pastLow, belowHigh);
    Cond k2 = new VarkaCondNodes.And(pastLow, new Not(belowHigh));
    n = blend(k2, add(n, lit(1L)), n);
    ixn = blend(k2, sub(ixn, lit(0x00100000L)), ixn);
    VarkaVectorIR ax = fromBits(bitOr(shl(ixn, lit(32L)), bitAnd(xb, lit(LOW_WORD))));
    // Lines 224-233: u = ax-bp[k]; v = one/(ax+bp[k]); ss = u*v; s_h = ss, __LO(s_h) = 0;
    // __HI(t_h) = ((ix>>1)|0x20000000)+0x00080000+(k<<18); t_l; s_l.
    VarkaVectorIR bp = blend(k1, lit(BP1), lit(ONE));
    VarkaVectorIR u = sub(ax, bp);
    VarkaVectorIR v = div(lit(ONE), add(ax, bp));
    VarkaVectorIR ss = mul(u, v);
    VarkaVectorIR sH = lowCleared(ss);
    VarkaVectorIR thWord = add(add(bitOr(sar(ixn, lit(1L)), lit(0x20000000L)),
        lit(0x00080000L)), blend(k1, lit(1L << 18), lit(0L)));
    VarkaVectorIR tH = fromBits(shl(thWord, lit(32L)));
    VarkaVectorIR tL = sub(ax, sub(tH, bp));
    VarkaVectorIR sL = mul(v, sub(sub(u, mul(sH, tH)), mul(sH, tL)));
    // Lines 235-241: r = s2*s2*(L1+s2*(...L6)); r += s_l*(s_h+ss); t_h = 3+s2+r, low cleared.
    VarkaVectorIR s2 = mul(ss, ss);
    VarkaVectorIR r = mul(mul(s2, s2),
        horner(s2, POW_L6, POW_L5, POW_L4, POW_L3, POW_L2, POW_L1));
    r = add(r, mul(sL, add(sH, ss)));
    VarkaVectorIR s2h = mul(sH, sH);
    VarkaVectorIR tH2 = lowCleared(add(add(lit(3.0), s2h), r));
    VarkaVectorIR tL2 = sub(r, sub(sub(tH2, lit(3.0)), s2h));
    // Lines 243-250.
    VarkaVectorIR u2 = mul(sH, tH2);
    VarkaVectorIR v2 = add(mul(sL, tH2), mul(tL2, ss));
    VarkaVectorIR pH = lowCleared(add(u2, v2));
    VarkaVectorIR pL = sub(v2, sub(pH, u2));
    VarkaVectorIR zH = mul(pH, lit(CP_H));
    VarkaVectorIR zL = add(add(mul(pH, lit(CP_L)), mul(pL, lit(CP))),
        blend(k1, lit(DP_L1), lit(0.0)));
    // Lines 252-255: t = (double)n by L7; t1 = (((z_h+z_l)+dp_h[k])+t), low cleared; t2.
    VarkaVectorIR t = dk(add(n, lit(DK_MAGIC_BITS)));
    VarkaVectorIR dpH = blend(k1, lit(DP_H1), lit(0.0));
    VarkaVectorIR t1 = lowCleared(add(add(add(zH, zL), dpH), t));
    VarkaVectorIR t2 = sub(zL, sub(sub(sub(t1, t), dpH), zH));
    // Lines 259-264: y1 = y, low cleared; p_l = (y-y1)*t1+y*t2; p_h = y1*t1; z = p_l+p_h;
    // j = __HI(z), the C's signed int, by an arithmetic shift (L25 a).
    VarkaVectorIR y1 = fromBits(bitAnd(yb, lit(HIGH_WORD)));
    VarkaVectorIR pL2 = mul(sub(y, y1), t1);
    if (fault != Fault.DROP_CORRECTION) {
      pL2 = add(pL2, mul(y, t2));
    }
    VarkaVectorIR pH2 = mul(y1, t1);
    VarkaVectorIR jz = sar(bits(add(pL2, pH2)), lit(32L));
    // L19 part 6: lines 266 and 272, each whole.
    VarkaVectorIR iz = bitAnd(jz, lit(0x7fffffffL));
    Cond bounds = new VarkaCondNodes.Or(new Compare(CompareOp.GE, jz, lit(OVERFLOW_WORD)),
        new Compare(CompareOp.GE, iz, lit(UNDERFLOW_WORD)));
    // Lines 282-293 under i > 0x3fe00000: n = j+(0x00100000>>(k+1)); k = new k for n;
    // __HI(t) = n&~(0x000fffff>>k); n = ((n&0x000fffff)|0x00100000)>>(20-k); j<0: n = -n;
    // p_h -= t. The counts are in range on the kept lanes (L25 b).
    VarkaVectorIR kz = sub(sar(iz, lit(20L)), lit(0x3ffL));
    Cond aboveHalf = new Compare(CompareOp.GT, iz, lit(HALF_WORD));
    VarkaVectorIR nz = add(jz, sar(lit(0x00100000L), add(kz, lit(1L))));
    VarkaVectorIR kn = sub(sar(bitAnd(nz, lit(0x7fffffffL)), lit(20L)), lit(0x3ffL));
    VarkaVectorIR tz = fromBits(shl(bitAnd(nz, bitXor(sar(lit(HI_SIGNIFICAND), kn),
        lit(-1L))), lit(32L)));
    VarkaVectorIR nAbs = sar(bitOr(bitAnd(nz, lit(HI_SIGNIFICAND)), lit(0x00100000L)),
        sub(lit(20L), kn));
    VarkaVectorIR nExp = blend(aboveHalf, blend(new Compare(CompareOp.LT, jz, lit(0L)),
        new VarkaIntNodes.IntNeg(Overflow.WRAP, nAbs), nAbs), lit(0L));
    pH2 = blend(aboveHalf, sub(pH2, tz), pH2);
    // Lines 294-303.
    VarkaVectorIR te = lowCleared(add(pL2, pH2));
    VarkaVectorIR ue = mul(te, lit(POW_LG2_H));
    VarkaVectorIR ve = add(mul(sub(pL2, sub(te, pH2)), lit(POW_LG2)), mul(te, lit(POW_LG2_L)));
    VarkaVectorIR ze = add(ue, ve);
    VarkaVectorIR we = sub(ve, sub(ze, ue));
    VarkaVectorIR tt = mul(ze, ze);
    VarkaVectorIR t1e = sub(ze, mul(tt, horner(tt, P5, P4, P3, P2, P1)));
    VarkaVectorIR re = sub(div(mul(ze, t1e), sub(t1e, lit(2.0))), add(we, mul(ze, we)));
    VarkaVectorIR zr = sub(lit(ONE), sub(re, ze));
    // Lines 304-307: j = __HI(z) + (n<<20); L19 part 7, (j>>20) <= 0; __HI(z) = j (L20).
    VarkaVectorIR zrb = bits(zr);
    VarkaVectorIR jr = add(sar(zrb, lit(32L)), shl(nExp, lit(20L)));
    Cond late = fault == Fault.GUARD_MISSES_SUBNORMAL ? bounds
        : new VarkaCondNodes.Or(bounds, new Compare(CompareOp.LE, sar(jr, lit(20L)), lit(0L)));
    VarkaVectorIR result = fromBits(bitOr(shl(jr, lit(32L)), bitAnd(zrb, lit(LOW_WORD))));
    return new VarkaMathNodes.MathFinish(MathFn.POW,
        at(new VarkaCondNodes.Or(rare, late), LaneType.DOUBLE), result, x, y);
  }

  /**
   * Whether the guard finishes every lane whatever the other operand is, for operands the
   * compiler knows as literals ({@code null} for one that is not): an {@code x} that is not
   * positive, normal and finite, or is 1; a {@code y} that is a zero, 1, -1, 2, 0.5, or above
   * 2**31 in size, the infinities and NaNs among them. The port then costs the call and its
   * vector body too, so the compiler keeps the call.
   */
  public static boolean powFinishesEveryLane(@Nullable Double x, @Nullable Double y) {
    if (x != null) {
      long xb = Double.doubleToRawLongBits(x);
      if (xb < COMMON_LO || xb >= COMMON_HI || xb == X_ONE_BITS) {
        return true;
      }
    }
    if (y != null) {
      long yb = Double.doubleToRawLongBits(y);
      long ay = yb & Long.MAX_VALUE;
      if (ay == 0L || ay >= fromHiBits(HY_HUGE + 1)) {
        return true;
      }
      for (long special : Y_SPECIAL_BITS) {
        if (yb == special) {
          return true;
        }
      }
    }
    return false;
  }

  // -------------------------------------------------------------------------------------------
  // log1p, from s_log1p.c
  // -------------------------------------------------------------------------------------------

  // The constants of s_log1p.c that e_log.c does not share, the double in its shortest decimal
  // form; its ln2_hi, ln2_lo and two54 are e_exp.c's LN2HI_0 and LN2LO_0 and e_log.c's TWO54,
  // and its Lp1..Lp7 are e_log.c's Lg1..Lg7.
  /** Line 156's {@code 0.66666666666666666}, the double 0x3fe5555555555555. */
  static final double TWO_THIRDS = 0.6666666666666666;

  /** {@code hx < 0x3FDA827A}: {@code x < sqrt(2)-1} (line 113). */
  static final int HX_BELOW_SQRT2_M1 = 0x3FDA827A;
  /** {@code ax >= 0x3ff00000}: {@code x <= -1.0} among those (line 114). */
  static final int AX_MINUS_ONE = 0x3ff00000;
  /** {@code ax < 0x3e200000}: {@code |x| < 2^-29} (line 118). */
  static final int AX_TINY = 0x3e200000;
  /** {@code ax < 0x3c900000}: {@code |x| < 2^-54}, which returns {@code x} (line 120). */
  static final int AX_TINIEST = 0x3c900000;
  /** {@code hx <= 0xbfd2bec3}, signed: with {@code hx > 0}, the lanes of k = 0 (line 125). */
  static final int HX_NEGATIVE_K_ZERO = 0xbfd2bec3;
  /** {@code hx >= 0x43400000}: {@code x >= 2^53}, where {@code u = x} (line 130). */
  static final int HX_HUGE = 0x43400000;
  /** {@code hu < 0x6a09e}: {@code u}'s significand below {@code sqrt(2)}'s (line 143). */
  static final long HU_SQRT2 = 0x6a09e;
  /** {@code __HI(0.5)}, the high word a halved {@code u} takes (line 147). */
  static final long HALF_HI = 0x3fe00000L;

  /** {@code StrictMath.log1p(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR log1p(VarkaVectorIR x) {
    return log1p(x, Fault.NONE);
  }

  /**
   * The expansion, node for node {@code vfdlibm}'s {@code Log1p.log1pBlended}, with its line
   * references to s_log1p.c. The library holds the C's {@code int} words in int lanes; here they
   * are long lanes, as in {@link #logCore}. The tests of the signed {@code hx} are signed compares
   * of the raw bits ({@link #signedHiBelow}), those of {@code ax} compares of {@code |x|}'s bits
   * (L3), and {@code u}'s words are read by logical shifts, the C's arithmetic ones on every lane
   * whose result is kept, where {@code u = 1+x} is positive. {@code k} stays a long lane and
   * {@code (double)k} is L7's exact add and subtract of {@code 0x1.8p52}, where the library
   * writes an exact {@code I2D}.
   *
   * <p>A null {@code x} answers null: every condition reads {@code x}, so each blend takes its
   * {@code otherwise} arm, and those arms end in the general form, which reads {@code x}.
   */
  VarkaVectorIR log1p(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("log1p takes a DOUBLE operand, not " + x.laneType());
    }
    double lp1 = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? Math.nextUp(LG1) : LG1;
    int hxHuge = fault == Fault.THRESHOLD_MOVED ? 0x43300000 : HX_HUGE;
    // Lines 109-110: hx = __HI(x), ax = hx&0x7fffffff.
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);
    // Every branch on hx and ax. Line 113: hx < 0x3FDA827A. Line 114: of those, ax >= 0x3ff00000.
    // Line 118: of those, ax < 0x3e200000. Line 125: hx > 0 or hx <= (int)0xbfd2bec3, k = 0.
    // Line 128: hx >= 0x7ff00000. Line 130: hx >= 0x43400000, u = x.
    Cond below = signedHiBelow(bits, HX_BELOW_SQRT2_M1);
    Cond atMostMinusOne = new VarkaCondNodes.And(below, hiAtLeast(absBits, AX_MINUS_ONE));
    Cond tiny = new VarkaCondNodes.And(below, hiBelow(absBits, AX_TINY));
    Cond kZeroPath = new VarkaCondNodes.And(below, new VarkaCondNodes.Or(
        signedHiAtLeast(bits, 1), signedHiBelow(bits, HX_NEGATIVE_K_ZERO + 1)));
    Cond nonFinite = signedHiAtLeast(bits, HX_NON_FINITE);
    Cond huge = signedHiAtLeast(bits, hxHuge);

    // Lines 131 and 137: u = 1.0+x, or u = x for x >= 2^53. Lines 132-133 and 138-139:
    // hu = __HI(u); k = (hu>>20)-1023.
    VarkaVectorIR u = blend(huge, x, add(lit(ONE), x));
    VarkaVectorIR uBits = bits(u);
    VarkaVectorIR hu = new BitOp(BitOpKind.USHR, uBits, lit(32L));
    VarkaVectorIR k = sub(new BitOp(BitOpKind.USHR, hu, lit(20L)), lit(1023L));
    // Lines 134-135: c = (k>0)? 1.0-(u-x):x-(u-1.0); c /= u. Line 140: c = 0 for x >= 2^53.
    VarkaVectorIR c = fault == Fault.DROP_CORRECTION ? lit(0.0)
        : blend(huge, lit(0.0), div(blend(new Compare(CompareOp.GT, k, lit(0L)),
            sub(lit(ONE), sub(u, x)), sub(x, sub(u, lit(ONE)))), u));
    // Lines 142-149: hu &= 0x000fffff; below sqrt(2), __HI(u) = hu|0x3ff00000; at or above it,
    // k += 1, __HI(u) = hu|0x3fe00000 and hu = (0x00100000-hu)>>2.
    VarkaVectorIR hum = new BitOp(BitOpKind.AND, hu, lit(HI_SIGNIFICAND));
    Cond halve = new Compare(CompareOp.GE, hum, lit(HU_SQRT2));
    k = blend(halve, add(k, lit(1L)), k);
    VarkaVectorIR uHi = blend(halve, new BitOp(BitOpKind.OR, hum, lit(HALF_HI)),
        new BitOp(BitOpKind.OR, hum, lit(ONE_HI)));
    VarkaVectorIR huQuarter = blend(halve,
        new BitOp(BitOpKind.USHR, sub(lit(0x00100000L), hum), lit(2L)), hum);
    VarkaVectorIR uNormal = fromBits(new BitOp(BitOpKind.OR,
        new BitOp(BitOpKind.AND, uBits, lit(LOW_WORD)),
        new BitOp(BitOpKind.SHL, uHi, lit(32L))));
    // Line 150: f = u-1.0. Line 126: the k = 0 lanes take k = 0, f = x and hu = 1.
    VarkaVectorIR f = blend(kZeroPath, x, sub(uNormal, lit(ONE)));
    k = blend(kZeroPath, lit(0L), k);
    VarkaVectorIR huFinal = blend(kZeroPath, lit(1L), huQuarter);
    VarkaVectorIR dk = dk(add(k, lit(DK_MAGIC_BITS)));
    Cond kIsZero = new Compare(CompareOp.EQ, k, lit(0L));
    Cond huIsZero = new Compare(CompareOp.EQ, huFinal, lit(0L));
    // Line 152: hfsq = 0.5*f*f, and k*ln2 in two parts, the low one with c.
    VarkaVectorIR hfsq = mul(mul(f, lit(0.5)), f);
    VarkaVectorIR kLn2Hi = mul(dk, lit(LN2HI_0));
    VarkaVectorIR kLn2LoPlusC = add(mul(dk, lit(LN2LO_0)), c);
    // Lines 160-162: s = f/(2.0+f); z = s*s; R = z*(Lp1+z*(Lp2+z*(Lp3+z*(Lp4+z*(Lp5+z*(Lp6+
    // z*Lp7)))))), each product z times its sum, as the library writes it.
    VarkaVectorIR s = div(f, add(lit(2.0), f));
    VarkaVectorIR z = mul(s, s);
    VarkaVectorIR p = add(mul(z, lit(LG7)), lit(LG6));
    for (double lp : new double[] {LG5, LG4, LG3, LG2, lp1}) {
      p = add(mul(z, p), lit(lp));
    }
    VarkaVectorIR r = mul(z, p);
    // Lines 163-164: k == 0 gives f-(hfsq-s*(hfsq+R)); otherwise
    // k*ln2_hi-((hfsq-(s*(hfsq+R)+(k*ln2_lo+c)))-f).
    VarkaVectorIR sTimes = mul(s, add(hfsq, r));
    VarkaVectorIR result = blend(kIsZero, sub(f, sub(hfsq, sTimes)),
        sub(kLn2Hi, sub(sub(hfsq, add(sTimes, kLn2LoPlusC)), f)));
    // Lines 153-159, |f| < 2^-20: R = hfsq*(1.0-0.66666666666666666*f); k == 0 gives f-R,
    // otherwise k*ln2_hi-((R-(k*ln2_lo+c))-f); and for f == 0, zero when k == 0, otherwise
    // c += k*ln2_lo, k*ln2_hi+c.
    VarkaVectorIR rNear = mul(hfsq, sub(lit(ONE), mul(f, lit(TWO_THIRDS))));
    VarkaVectorIR near = blend(kIsZero, sub(f, rNear),
        sub(kLn2Hi, sub(sub(rNear, kLn2LoPlusC), f)));
    VarkaVectorIR exact = blend(kIsZero, lit(0.0), add(kLn2Hi, kLn2LoPlusC));
    Cond fIsZero = new Compare(CompareOp.IEEE_EQ, f, lit(0.0));
    near = blend(fIsZero, exact, near);
    // The fold keeps lines 154-155's f == 0 returns and sends the other hu == 0 lanes down the
    // general path. A condition joins lanes of one type only, so the f == 0 test nests.
    result = blend(huIsZero, fault == Fault.FOLD_SHORT_PATH ? blend(fIsZero, exact, result)
        : near, result);
    // The early returns, lines 114-128; their masks are disjoint. Line 128: x+x.
    result = blend(nonFinite, add(x, x), result);
    // Lines 119-123: x for |x| < 2^-54, else x - x*x*0.5.
    result = blend(tiny, blend(hiBelow(absBits, AX_TINIEST), x,
        sub(x, mul(mul(x, x), lit(0.5)))), result);
    // Lines 115-116: -two54/zero for x == -1.0, else Double.NaN, StrictMath.log1p's NaN for
    // every such lane (the library's Log1pTest checks it at every width).
    return blend(atMostMinusOne, blend(new Compare(CompareOp.IEEE_EQ, x, lit(-1.0)),
        lit(-TWO54 / 0.0), lit(Double.NaN)), result);
  }

  /**
   * {@code expm1(x)} for {@code 0 <= x < 0.5*ln2} without the reduction, s_expm1.c's lines 184-189
   * on the {@code k == 0} path: {@code x - (x*e - hxs)}. Below {@code 0.5*ln2} the C takes
   * {@code k = 0} for every {@code x} above its tiny return, so the reduction's values there are
   * {@code hi = x}, {@code lo = +0} and {@code c = +0}, and {@link #expm1Core}'s
   * {@code x - ((x*(e-c) - c) - hxs)} is this expression: {@code e - (+0)} is {@code e}, and
   * {@code x*e - (+0)} is {@code x*e}, each bit for bit (a {@code -0} stays {@code -0}). The
   * lanes at or above {@code 0.5*ln2} compute a value no caller reads. The caller blends
   * {@link #expm1Tiny} over {@code |x| < 2^-54}, as the C returns before these lines.
   */
  private VarkaVectorIR expm1Unreduced(VarkaVectorIR x) {
    VarkaVectorIR hfx = mul(x, lit(0.5));
    VarkaVectorIR hxs = mul(x, hfx);
    VarkaVectorIR r1 = add(lit(ONE), mul(add(mul(add(mul(add(mul(add(mul(hxs, lit(Q5)),
        lit(Q4)), hxs), lit(Q3)), hxs), lit(Q2)), hxs), lit(Q1)), hxs));
    VarkaVectorIR tt = sub(lit(3.0), mul(r1, hfx));
    VarkaVectorIR e = mul(hxs, div(sub(r1, tt), sub(lit(6.0), mul(x, tt))));
    return sub(x, sub(mul(x, e), hxs));
  }

  // -------------------------------------------------------------------------------------------
  // sinh and cosh, from e_sinh.c and e_cosh.c
  // -------------------------------------------------------------------------------------------

  /** {@code StrictMath.sinh(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR sinh(VarkaVectorIR x) {
    return sinh(x, Fault.NONE);
  }

  /**
   * The expansion of e_sinh.c, in the idiom of {@link #exp}: every branch is computed in every
   * lane and a blend keeps each lane's, in the C's order of precedence. {@code h}, 0.5 with
   * {@code x}'s sign bit, is exp's L5. {@code t = expm1(fabs(x))} is {@link #expm1Core}: the
   * early returns of {@code expm1} hold for no lane the C keeps {@code t} on, {@code 2^-28 <=
   * |x| < 22} ({@code VARKA-357.md} 12.3.2), so its value is {@code expm1}'s there. The two
   * forms of lines 65-66 are one division, the numerator {@code t*t} below 1 and {@code t} from
   * it, over {@code t+one}. Lines 70 and 75 are one {@link #exp} over an operand blend,
   * {@code |x|} below o_threshold's word and {@code 0.5*|x|} from it, and the overflow window of
   * line 74 is one signed compare of {@code |x|}'s bits (L24 of {@code vfdlibm}'s
   * {@code PROOFS.md}, parts a and b); the non-finite lanes' {@code x+x} is computed in the
   * vector (L24 c, observed).
   *
   * <p>A null {@code x} answers null: every condition reads {@code x}, so it is unknown there
   * and each blend takes its {@code otherwise} arm, and every chain of those ends in a value
   * computed from {@code x} ({@code x*shuge}, {@code t+q}), never in a literal alone.
   */
  VarkaVectorIR sinh(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("sinh takes a DOUBLE operand, not " + x.laneType());
    }
    int limit = fault == Fault.THRESHOLD_MOVED ? 0x40400000 : HX_22;
    int oneWord = fault == Fault.SPLIT_MOVED ? 0x40000000 : HX_ONE;
    long halfBits = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? HALF_BITS + 1 : HALF_BITS;
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);
    VarkaVectorIR ax = fromBits(absBits);
    // Lines 58-59: h = 0.5 with x's sign bit (exp's L5).
    VarkaVectorIR h = fromBits(new BitOp(BitOpKind.OR,
        new BitOp(BitOpKind.AND, bits, lit(Long.MIN_VALUE)), lit(halfBits)));
    VarkaVectorIR small = sinhBelow22(x, absBits, ax, h, oneWord);
    // Lines 70-77: one exp, over |x| below o_threshold's word and 0.5*|x| from it (L24 b).
    Cond belowFilter = hiBelow(absBits, HX_FILTER);
    VarkaVectorIR w = exp(blend(belowFilter, ax, mul(lit(0.5), ax)));
    VarkaVectorIR hw = mul(h, w);
    // Line 70 h*exp(|x|); lines 73-77 the window, t = h*w, t*w; line 81 x*shuge (L24 a).
    VarkaVectorIR large = blend(belowFilter, hw,
        blend(new Compare(CompareOp.LE, absBits, lit(OVERFLOW_WINDOW_BITS)), mul(hw, w),
            mul(x, lit(SHUGE))));
    // Line 56: x+x for a non-finite x.
    large = blend(hiAtLeast(absBits, HX_NON_FINITE), add(x, x), large);
    return blend(hiBelow(absBits, limit), small, large);
  }

  /**
   * Lines 62-66 of e_sinh.c, the lanes with {@code |x| < 22}: {@code ax} is {@code |x|}, {@code h}
   * is 0.5 with {@code x}'s sign, and {@code oneWord} is line 65's split. Every operation is
   * total, so a lane at or above 22 computes a value no one reads.
   */
  private VarkaVectorIR sinhBelow22(VarkaVectorIR x, VarkaVectorIR absBits, VarkaVectorIR ax,
      VarkaVectorIR h, int oneWord) {
    // Line 64: t = expm1(fabs(x)), expm1's core (no early return holds below 22).
    VarkaVectorIR t = expm1Core(ax, Fault.NONE);
    Cond belowOne = hiBelow(absBits, oneWord);
    // Lines 65-66 with one division: numerator t*t below 1 and t from 1, over t+one.
    VarkaVectorIR q = div(blend(belowOne, mul(t, t), t), add(t, lit(ONE)));
    VarkaVectorIR small = mul(h, blend(belowOne, sub(mul(lit(2.0), t), q), add(t, q)));
    // Lines 62-63: |x| < 2^-28 returns x.
    return blend(hiBelow(absBits, HX_TINY), x, small);
  }

  /**
   * {@code StrictMath.sinh(x)} in every lane of the double node {@code x}, bit for bit, as a shape
   * dispatch (VARKA-760): the ordinary body of lines 62-66, with no overflow, window or
   * non-finite path, in every lane, and {@code Math.sinh}'s call over the lanes with
   * {@code |x| >= 22} or no finite value, which {@link MathFinish} makes only where one is. The
   * call is the library's own method on those lanes, so the lanes the body does not cover are
   * not this port's but the function's, and an {@code x} with none pays the ordinary body and
   * one compare. A null {@code x} answers null, the finish's validity being the body's.
   */
  public VarkaVectorIR sinhDispatched(VarkaVectorIR x) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("sinh takes a DOUBLE operand, not " + x.laneType());
    }
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);
    VarkaVectorIR ax = fromBits(absBits);
    VarkaVectorIR h = fromBits(new BitOp(BitOpKind.OR,
        new BitOp(BitOpKind.AND, bits, lit(Long.MIN_VALUE)), lit(HALF_BITS)));
    VarkaVectorIR ordinary = sinhBelow22(x, absBits, ax, h, HX_ONE);
    // Line 56 and lines 61-81: |x| >= 22, the infinities and NaN are one compare.
    return VarkaMathNodes.MathFinish.unary(MathFn.SINH,
        at(hiAtLeast(absBits, HX_22), LaneType.DOUBLE), ordinary, x);
  }

  /** {@code StrictMath.cosh(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR cosh(VarkaVectorIR x) {
    return cosh(x, Fault.NONE);
  }

  /**
   * The expansion of e_cosh.c, in the idiom of {@link #sinh}. {@code t = expm1(fabs(x))} is
   * {@link #expm1Unreduced} under expm1's tiny return, the only early return a lane that reads
   * {@code t} can take (the comment at {@code t}). One {@link #exp} serves lines 71, 76 and
   * 82 over an operand blend (L24 b), and one division serves {@code (t*t)/(w+w)} below
   * {@code 0.5*ln2} and {@code half/t} up to 22. The window and the overflow are one signed
   * compare of {@code |x|}'s bits (L24 a), and the non-finite lanes' {@code x*x} is computed in
   * the vector (L24 c, observed).
   *
   * <p>A null {@code x} answers null as {@link #sinh}'s does: every chain of {@code otherwise}
   * arms ends in {@code x*x} or in a value computed from {@code x}, and the overflow's literal
   * sits in a {@code then} arm.
   */
  VarkaVectorIR cosh(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("cosh takes a DOUBLE operand, not " + x.laneType());
    }
    int smallWord = fault == Fault.SPLIT_MOVED ? HX_ONE : HX_COSH_SMALL;
    double half = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? Math.nextUp(0.5) : 0.5;
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);
    VarkaVectorIR ax = fromBits(absBits);
    // Lines 62-66: t = expm1(fabs(x)), as expm1's unreduced lines and its tiny return (177-179).
    // cosh reads t only on the lanes of line 62, |x| < 0.5*ln2 (HX_COSH_SMALL): the other lanes
    // take half/e from the exp and the blends below, never t. On those lanes none of expm1's
    // other early returns of s_expm1.c can fire: lines 146-158 (the |x| >= 56*ln2 test, its
    // o_threshold overflow and the NaN, +-inf and x < -56*ln2 returns) need hx >= 0x4043687A,
    // and fabs(x) is never negative, while hx < 0x3fd62e43 here. So t is the tiny form where
    // |x| < 2^-54 and the unreduced lines of line 189 elsewhere (expm1Unreduced, VARKA-761): the
    // reduction (a D2L, a multiply and a long shift) is computed for no lane that reads t.
    VarkaVectorIR t = blend(hiBelow(absBits, HX_TINY_EXPM1), expm1Tiny(ax),
        expm1Unreduced(ax));
    VarkaVectorIR w1 = add(lit(ONE), t);
    Cond small = hiBelow(absBits, smallWord);
    // Lines 70-84: one exp, over |x| below o_threshold's word and half*|x| from it (L24 b).
    Cond belowFilter = hiBelow(absBits, HX_FILTER);
    VarkaVectorIR e = exp(blend(belowFilter, ax, mul(lit(half), ax)));
    VarkaVectorIR he = mul(lit(half), e);
    // One division: (t*t)/(w+w) in the small range, half/t up to 22.
    VarkaVectorIR q = div(blend(small, mul(t, t), lit(half)), blend(small, add(w1, w1), e));
    // Lines 76 and 79-84: half*exp(|x|), then t = half*w, t*w; line 88 huge*huge (L24 a).
    VarkaVectorIR r = blend(belowFilter, he, mul(he, e));
    r = blend(new Compare(CompareOp.GT, absBits, lit(OVERFLOW_WINDOW_BITS)),
        lit(HUGE * HUGE), r);
    // Line 72: half*t + half/t; the fault drops half/t (vfdlibm's cosh.dropHalfOverT).
    r = blend(hiBelow(absBits, HX_22),
        fault == Fault.DROP_CORRECTION ? he : add(he, q), r);
    // Lines 65-66: w below 2^-55, one + (t*t)/(w+w) above it.
    r = blend(small, blend(hiBelow(absBits, HX_TINY_55), w1, add(lit(ONE), q)), r);
    // Line 59: x*x for a non-finite x.
    return blend(hiAtLeast(absBits, HX_NON_FINITE), mul(x, x), r);
  }

  // -------------------------------------------------------------------------------------------
  // tanh, from s_tanh.c
  // -------------------------------------------------------------------------------------------

  /** {@code StrictMath.tanh(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR tanh(VarkaVectorIR x) {
    return tanh(x, Fault.NONE);
  }

  /**
   * The expansion of s_tanh.c, in the idiom of {@link #sinh}. Lines 71 and 74 are one
   * {@link #expm1Core} over an operand blend, {@code two*fabs(x)} from {@code |x| = 1} and
   * {@code -two*fabs(x)} below it, and lines 72 and 75 are one division, {@code two} or
   * {@code -t} over {@code t+two} (L23 of {@code vfdlibm}'s {@code PROOFS.md}, parts a and b).
   * The core's early returns hold for no lane the C keeps {@code t} on, {@code 2^-55 <= |x| < 22}
   * ({@code VARKA-357.md} 12.3.2). The non-finite lanes' {@code one/x +- one} needs no division
   * (VARKA-791, {@code VARKA-357.md} 12.3.2): an infinity is answered by the saturation and the
   * sign, a NaN by the integer blend {@code bits | quiet bit}, below.
   *
   * <p>A null {@code x} answers null as {@link #sinh}'s does: every chain of {@code otherwise}
   * arms ends in a value computed from {@code x}, and the saturation's literal sits in a
   * {@code then} arm.
   */
  VarkaVectorIR tanh(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("tanh takes a DOUBLE operand, not " + x.laneType());
    }
    int limit = fault == Fault.THRESHOLD_MOVED ? 0x40300000 : HX_22;        // 22 moved to 16
    int oneWord = fault == Fault.SPLIT_MOVED ? 0x40000000 : HX_ONE;          // 1 moved to 2
    double twoNum = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? Math.nextUp(2.0) : 2.0;
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);
    VarkaVectorIR ax = fromBits(absBits);
    Cond negative = new Compare(CompareOp.LT, bits, lit(0L));
    Cond atLeastOne = hiAtLeast(absBits, oneWord);
    // Lines 71 and 74: expm1(two*fabs(x)) from 1, expm1(-two*fabs(x)) below it, as one expm1
    // over the operand blend; -two*fabs(x) is (-2.0)*|x| (L23 a).
    VarkaVectorIR t = expm1Core(blend(atLeastOne, mul(lit(2.0), ax), mul(lit(-2.0), ax)),
        Fault.NONE);
    // Lines 72 and 75: z = one - two/(t+two), or z = -t/(t+two): one division (L23 b).
    VarkaVectorIR q = div(blend(atLeastOne, lit(twoNum), new IntNeg(Overflow.WRAP, t, false)),
        add(t, lit(2.0)));
    VarkaVectorIR z = blend(atLeastOne, sub(lit(ONE), q), q);
    // Line 79: from 22 up z = one - tiny, which is 1.0.
    z = blend(hiAtLeast(absBits, limit), lit(ONE - TINY), z);
    // Line 81: return (jx>=0)? z: -z.
    VarkaVectorIR result = blend(negative, new IntNeg(Overflow.WRAP, z, false), z);
    // Lines 68-69: |x| < 2^-55 returns x*(one+x).
    result = blend(hiBelow(absBits, HX_TINY_55), mul(x, add(lit(ONE), x)), result);
    // Lines 61-63: one/x+one for jx >= 0, one/x-one below, for a non-finite x, with no division
    // (VARKA-791). An infinity: 1/+inf+1 is 1 and 1/-inf-1 is -1, and the lane already holds
    // them, because ix >= 0x7ff00000 is past the limit 22 (line 79's 1.0, then line 81's sign
    // under jx < 0) and past the tiny bound; the limit is 22 or, in the fault, 16, always far
    // below the non-finite word. A NaN: one/x is x's NaN quieted (the one NaN
    // operand propagates, its sign and payload kept), and +-one leaves it, so the lane is x's
    // bits with the quiet bit set, by an integer OR. That holds on a host whose division quiets a
    // NaN and keeps its sign and payload (x86 and AArch64, which CI runs); it is observed, not
    // proven (L24 (c)), and the fixed vectors hold it for NaNs of both signs, quiet or not.
    VarkaVectorIR quieted = fromBits(new BitOp(BitOpKind.OR, bits, lit(QUIET_BIT)));
    return blend(new Compare(CompareOp.GT, absBits, lit(fromHiBits(HX_NON_FINITE))),
        quieted, result);
  }

  // -------------------------------------------------------------------------------------------
  // asin, from e_asin.c
  // -------------------------------------------------------------------------------------------

  // The constants of e_asin.c, each in its shortest decimal form with the C's two words beside
  // it; VarkaMathPortSuite checks the bits.
  static final double PIO2_HI = 1.5707963267948966; // 0x3FF921FB, 0x54442D18
  static final double PIO2_LO = 6.123233995736766e-17; // 0x3C91A626, 0x33145C07
  static final double PIO4_HI = 0.7853981633974483; // 0x3FE921FB, 0x54442D18
  static final double PS0 = 0.16666666666666666; // 0x3FC55555, 0x55555555
  static final double PS1 = -0.3255658186224009; // 0xBFD4D612, 0x03EB6F7D
  static final double PS2 = 0.20121253213486293; // 0x3FC9C155, 0x0E884455
  static final double PS3 = -0.04005553450067941; // 0xBFA48228, 0xB5688F3B
  static final double PS4 = 0.0007915349942898145; // 0x3F49EFE0, 0x7501B288
  static final double PS5 = 3.479331075960212e-05; // 0x3F023DE1, 0x0DFDF709
  static final double QS1 = -2.403394911734414; // 0xC0033A27, 0x1C8A2D4B
  static final double QS2 = 2.0209457602335057; // 0x40002AE5, 0x9C598AC8
  static final double QS3 = -0.6882839716054533; // 0xBFE6066C, 0x1B8D0159
  static final double QS4 = 0.07703815055590194; // 0x3FB3B8C5, 0xB12E9282

  /** {@code |x| < 0.5}: the lanes of the {@code x+x*w} form (line 85). */
  static final int HX_HALF = 0x3fe00000;
  /** {@code |x| < 2^-27}: the lanes whose result is {@code x} (line 86). */
  static final int HX_ASIN_TINY = 0x3e400000;
  /** {@code ix >= 0x3FEF3333}: {@code |x| > 0.975}, the lanes of the root form (line 101). */
  static final int HX_ASIN_SPLIT = 0x3FEF3333;

  /** {@code StrictMath.asin(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR asin(VarkaVectorIR x) {
    return asin(x, Fault.NONE);
  }

  /**
   * The expansion of e_asin.c, in the idiom of {@link #exp}: every branch is computed in every
   * lane and a blend keeps each lane's, in the C's order of precedence. The three ranges below 1
   * share one pass (lines 89-93, 96-99 and 102 or 108): {@code t} is {@code x*x} below 0.5 and
   * {@code (one-fabs(x))*0.5} from it on, and the polynomials and the first division are the
   * same operations on it; {@code s} is the lane's {@code SQRT} (line 100). The split range's
   * second division is computed on every lane, and its root's low word is cleared by the C's own
   * AND on the bits (lines 105-106). The rare lanes, {@code |x| >= 1}, the infinities and the
   * NaNs, are answered in the vector by lines 80-84: exactly {@code +-1} takes
   * {@code x*pio2_hi+x*pio2_lo}, anything else the C's {@code (x-x)/(x-x)}, here as
   * {@code (x-x)*inf}, the same bits with no third division (below). The sign is line 113's,
   * {@code hx > 0 ? t : -t}, one blend of the value and its exact negation.
   *
   * <p>Why {@code (x-x)*inf} is {@code (x-x)/(x-x)} in every lane of {@code |x| > 1}, an
   * infinity or a NaN, the C's answer there (e_asin.c line 84, e_acos.c line 76; VARKA-791).
   * Let {@code d = x-x}, one operation, as in the C. (a) A finite {@code x}: {@code d} is
   * {@code +0.0} (round to nearest, equal operands), and {@code 0.0/0.0} and {@code 0.0*inf}
   * are both invalid operations, whose result is the host's default NaN, the one
   * {@code StrictMath} returns there. (b) An infinity: {@code d} is that default NaN, and
   * {@code NaN/NaN} and {@code NaN*inf} each return their one NaN operand, quieted; the
   * division's two operands are the same value, so no choice between payloads arises. (c) A NaN
   * {@code x}: {@code d} is {@code x} quieted, and both forms return it again, for the same
   * reason. The multiplication has one NaN operand at most, so no host rule for two NaNs of
   * different payloads is read. {@code VarkaMathPortSuite}'s fixed vectors hold each class
   * (finite above 1, both infinities, NaNs of both signs and several payloads, quiet and
   * signalling) and compare raw bits with {@code StrictMath}.
   *
   * <p>A null {@code x} answers null: every condition reads {@code x}, so it is unknown there
   * and each blend takes its {@code otherwise} arm, and every chain of those ends in a value
   * computed from {@code x}.
   */
  VarkaVectorIR asin(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("asin takes a DOUBLE operand, not " + x.laneType());
    }
    double pio2Lo = fault == Fault.DROP_PIO2_LO ? 0.0 : PIO2_LO;
    int splitWord = fault == Fault.SPLIT_MOVED ? 0x3FFF3333 : HX_ASIN_SPLIT;
    long keepLow = fault == Fault.SKIP_LOW_CLEAR ? -1L : HIGH_WORD;
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);
    VarkaVectorIR ax = fromBits(absBits);
    // Lines 80, 85 and 86: |x| >= 1 (rare), |x| < 0.5 (small) and |x| < 2^-27 (tiny).
    Cond rare = hiAtLeast(absBits, HX_ONE);
    Cond small = hiBelow(absBits, HX_HALF);
    Cond tiny = hiBelow(absBits, HX_ASIN_TINY);
    // Lines 89 and 96-97: t = x*x below 0.5, and (one-fabs(x))*0.5 from it on (L13 H2).
    VarkaVectorIR t = blend(small, mul(x, x), mul(sub(lit(ONE), ax), lit(0.5)));
    // Lines 90-91 and 98-99: p = t*(pS0+t*(...)), q = one+t*(qS1+t*(...)), the C's order.
    VarkaVectorIR pInner = horner(t, PS5, PS4, PS3, PS2, PS1);
    VarkaVectorIR p = mul(t, add(lit(PS0), mul(t, pInner)));
    VarkaVectorIR q = horner(t, QS4, QS3, QS2, QS1, ONE);
    // Lines 92, 102 and 108: w = p/q, one division in all three forms.
    VarkaVectorIR w = div(p, q);
    // Line 93: the first form, x+x*w.
    VarkaVectorIR first = add(x, mul(x, w));
    // Line 100: s = sqrt(t), the lane's SQRT; a discarded lane's is a value (L13 H3).
    VarkaVectorIR s = new MathUnary(MathFn.SQRT, t);
    // Lines 102-103, |x| > 0.975: pio2_hi-(2.0*(s+s*w)-pio2_lo).
    VarkaVectorIR root = sub(lit(PIO2_HI),
        sub(mul(add(s, mul(s, w)), lit(2.0)), lit(pio2Lo)));
    // Lines 105-106: w = s; __LO(w) = 0, the C's clear of the low word.
    VarkaVectorIR wl = fromBits(new BitOp(BitOpKind.AND, bits(s), lit(keepLow)));
    // Line 107: c = (t-w*w)/(s+w), the split range's second division.
    VarkaVectorIR c = div(sub(t, mul(wl, wl)), add(s, wl));
    // Lines 109-111: p = 2.0*s*r-(pio2_lo-2.0*c); q = pio4_hi-2.0*w; t = pio4_hi-(p-q).
    VarkaVectorIR pSplit = sub(mul(mul(lit(2.0), s), w),
        sub(lit(pio2Lo), mul(lit(2.0), c)));
    VarkaVectorIR qSplit = sub(lit(PIO4_HI), mul(lit(2.0), wl));
    VarkaVectorIR split = sub(lit(PIO4_HI), sub(pSplit, qSplit));
    // Line 101: the two forms above half, the root from 0.975.
    VarkaVectorIR second = blend(hiAtLeast(absBits, splitWord), root, split);
    // Line 113: if (hx > 0) return t; else return -t.
    VarkaVectorIR signed = blend(new Compare(CompareOp.LT, bits, lit(0L)),
        new IntNeg(Overflow.WRAP, second), second);
    // Line 85: below 0.5, x+x*w.
    VarkaVectorIR result = blend(small, first, signed);
    // Lines 86-87: |x| < 2^-27 returns x (huge+x > one holds for every such x).
    result = blend(tiny, x, result);
    // Lines 80-84: exactly +-1 is x*pio2_hi+x*pio2_lo; above it, and a NaN, (x-x)/(x-x),
    // which is (x-x)*inf in every lane, bit for bit (asin's javadoc).
    VarkaVectorIR edge = blend(new Compare(CompareOp.EQ, absBits, lit(fromHiBits(HX_ONE))),
        add(mul(x, lit(PIO2_HI)), mul(x, lit(PIO2_LO))),
        mul(sub(x, x), lit(Double.POSITIVE_INFINITY)));
    return blend(rare, edge, result);
  }

  // -------------------------------------------------------------------------------------------
  // acos, from e_acos.c
  // -------------------------------------------------------------------------------------------

  // e_acos.c's pi; its pS0 to qS4 are e_asin.c's PS0 to QS4 above, and its pio2_hi and pio2_lo
  // are PIO2_HI and PIO2_LO. VarkaMathPortSuite checks the bits.
  static final double PI = 3.141592653589793; // 0x400921FB, 0x54442D18
  /**
   * {@code ix <= 0x3c600000}: the lanes whose result is the constant {@code pio2_hi+pio2_lo} -
   * {@code 2^-57} itself, and every double of its high word up to just under
   * {@code 2^-57*(1 + 2^-20)} (line 79).
   */
  static final int HX_ACOS_TINY = 0x3c600000;

  /** {@code StrictMath.acos(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR acos(VarkaVectorIR x) {
    return acos(x, Fault.NONE);
  }

  /**
   * The expansion of e_acos.c, in the idiom of {@link #exp}: every branch is computed in every
   * lane and a blend keeps each lane's, in the C's order of precedence. The three ranges below 1
   * share one pass: {@code z} is {@code x*x} below 0.5, {@code (one+x)*0.5} for {@code x < -0.5}
   * and {@code (one-x)*0.5} from 0.5 on, and the polynomials and the first division {@code r = p/q}
   * are the same operations on it; {@code s} is the lane's {@code SQRT}. The positive range
   * divides a second time, for {@code c}, and clears the root's low word with the C's own AND on
   * the bits (lines 96-98). The rare lanes, {@code |x| >= 1}, the infinities and the NaNs, are
   * answered in the vector by lines 71-76: exactly {@code +-1} takes {@code 0.0} or
   * {@code pi+2.0*pio2_lo}, anything else the C's {@code (x-x)/(x-x)}, here as
   * {@code (x-x)*inf}, the same bits with no third division, by the argument in {@link
   * #asin(VarkaVectorIR, Fault)}.
   *
   * <p>A null {@code x} answers null: every condition reads {@code x}, so it is unknown there
   * and each blend takes its {@code otherwise} arm, and every chain of those ends in a value
   * computed from {@code x}.
   */
  VarkaVectorIR acos(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("acos takes a DOUBLE operand, not " + x.laneType());
    }
    double pio2Lo = fault == Fault.DROP_PIO2_LO ? 0.0 : PIO2_LO;
    int halfWord = fault == Fault.HALF_MOVED ? 0x3fe80000 : HX_HALF;
    long keepLow = fault == Fault.SKIP_LOW_CLEAR ? -1L : HIGH_WORD;
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);
    // Lines 70-71, 78 and 79: |x| >= 1 (rare), |x| < 0.5 (small) and ix <= 0x3c600000 (tiny).
    Cond rare = hiAtLeast(absBits, HX_ONE);
    Cond small = hiBelow(absBits, halfWord);
    Cond tiny = hiBelow(absBits, HX_ACOS_TINY + 1);
    Cond negative = new Compare(CompareOp.LT, bits, lit(0L));
    // Lines 80, 86 and 94: z = (one-x)*0.5 above 0.5, (one+x)*0.5 below -0.5 and x*x below 0.5.
    VarkaVectorIR z = mul(sub(lit(ONE), x), lit(0.5));
    z = blend(negative, mul(add(lit(ONE), x), lit(0.5)), z);
    z = blend(small, mul(x, x), z);
    // Lines 81-82, 87-88 and 99-100: p = z*(pS0+z*(...)), q = one+z*(qS1+...), the C's order.
    VarkaVectorIR pInner = horner(z, PS5, PS4, PS3, PS2, PS1);
    VarkaVectorIR p = mul(z, add(lit(PS0), mul(z, pInner)));
    VarkaVectorIR q = horner(z, QS4, QS3, QS2, QS1, ONE);
    // Lines 83, 90 and 101: r = p/q, one division in all three forms.
    VarkaVectorIR r = div(p, q);
    // Lines 89 and 95: s = sqrt(z), the lane's SQRT.
    VarkaVectorIR s = new MathUnary(MathFn.SQRT, z);
    // Line 84: pio2_hi - (x - (pio2_lo - x*r)), the first form.
    VarkaVectorIR first = sub(lit(PIO2_HI), sub(x, sub(lit(pio2Lo), mul(x, r))));
    // Lines 91-92: w = r*s - pio2_lo; pi - 2.0*(s+w), for x < -0.5.
    VarkaVectorIR wSecond = sub(mul(r, s), lit(pio2Lo));
    VarkaVectorIR second = sub(lit(PI), mul(add(s, wSecond), lit(2.0)));
    // Lines 96-97: df = s; __LO(df) = 0, the C's clear of the low word.
    VarkaVectorIR df = fromBits(new BitOp(BitOpKind.AND, bits(s), lit(keepLow)));
    // Line 98: c = (z-df*df)/(s+df), the positive range's second division.
    VarkaVectorIR c = div(sub(z, mul(df, df)), add(s, df));
    // Lines 102-103: w = r*s + c; 2.0*(df+w), for x > 0.5.
    VarkaVectorIR third = mul(add(df, add(mul(r, s), c)), lit(2.0));
    // The C's precedence: the form above 0.5, then below -0.5, then below 0.5, then the constant.
    VarkaVectorIR result = blend(negative, second, third);
    result = blend(small, first, result);
    result = blend(tiny, lit(PIO2_HI + PIO2_LO), result);
    // Lines 71-76: exactly +-1 takes 0.0 or pi+2.0*pio2_lo; above it, and a NaN, (x-x)/(x-x),
    // which is (x-x)*inf in every lane, bit for bit (asin's javadoc).
    VarkaVectorIR edge = blend(new Compare(CompareOp.EQ, absBits, lit(fromHiBits(HX_ONE))),
        blend(negative, lit(PI + 2.0 * PIO2_LO), lit(0.0)),
        mul(sub(x, x), lit(Double.POSITIVE_INFINITY)));
    return blend(rare, edge, result);
  }

  // -------------------------------------------------------------------------------------------
  // atan, from s_atan.c
  // -------------------------------------------------------------------------------------------

  // The constants of s_atan.c's atanhi[], atanlo[] and aT[], each in its shortest decimal form
  // with the C's two words beside it; VarkaMathPortSuite checks the bits. atanhi[1], atanhi[3]
  // and atanlo[3] hold the doubles of PIO4_HI, PIO2_HI and PIO2_LO; the port keeps its own names
  // because the C selects them as a table.
  static final double ATANHI_0 = 0.4636476090008061; // 0x3FDDAC67, 0x0561BB4F
  static final double ATANHI_1 = 0.7853981633974483; // 0x3FE921FB, 0x54442D18
  static final double ATANHI_2 = 0.982793723247329; // 0x3FEF730B, 0xD281F69B
  static final double ATANHI_3 = 1.5707963267948966; // 0x3FF921FB, 0x54442D18
  static final double ATANLO_0 = 2.2698777452961687e-17; // 0x3C7A2B7F, 0x222F65E2
  static final double ATANLO_1 = 3.061616997868383e-17; // 0x3C81A626, 0x33145C07
  static final double ATANLO_2 = 1.3903311031230998e-17; // 0x3C700788, 0x7AF0CBBD
  static final double ATANLO_3 = 6.123233995736766e-17; // 0x3C91A626, 0x33145C07
  static final double AT0 = 0.3333333333333293; // 0x3FD55555, 0x5555550D
  static final double AT1 = -0.19999999999876483; // 0xBFC99999, 0x9998EBC4
  static final double AT2 = 0.14285714272503466; // 0x3FC24924, 0x920083FF
  static final double AT3 = -0.11111110405462356; // 0xBFBC71C6, 0xFE231671
  static final double AT4 = 0.09090887133436507; // 0x3FB745CD, 0xC54C206E
  static final double AT5 = -0.0769187620504483; // 0xBFB3B0F2, 0xAF749A6D
  static final double AT6 = 0.06661073137387531; // 0x3FB10D66, 0xA0D03D51
  static final double AT7 = -0.058335701337905735; // 0xBFADDE2D, 0x52DEFD9A
  static final double AT8 = 0.049768779946159324; // 0x3FA97B4B, 0x24760DEB
  static final double AT9 = -0.036531572744216916; // 0xBFA2B444, 0x2C6A6C2F
  static final double AT10 = 0.016285820115365782; // 0x3F90AD3A, 0xE322DA11

  /** {@code |x| >= 2^66}: the lanes the C answers with a constant or {@code x+x} (line 97). */
  static final int HX_ATAN_BIG = 0x44100000;
  /** {@code |x| < 2^-29}: the lanes whose result is {@code x} (line 104). */
  static final int HX_ATAN_TINY = 0x3e200000;
  /** {@code |x| < 0.4375}: the lanes with no reduction, {@code id = -1} (line 103). */
  static final int HX_ATAN_NO_REDUCTION = 0x3fdc0000;
  /** {@code |x| < 11/16}: the lanes of {@code id = 0} (line 111). */
  static final int HX_ATAN_ID0 = 0x3fe60000;
  /** {@code |x| < 19/16}: the lanes of {@code id = 0} and {@code id = 1} (line 110). */
  static final int HX_ATAN_ID1 = 0x3ff30000;
  /** {@code |x| < 39/16}: the lanes up to {@code id = 2} (line 117). */
  static final int HX_ATAN_ID2 = 0x40038000;

  /** {@code StrictMath.atan(x)} in every lane of the double node {@code x}, bit for bit. */
  public VarkaVectorIR atan(VarkaVectorIR x) {
    return atan(x, Fault.NONE);
  }

  /**
   * The expansion of s_atan.c, in the idiom of {@link #exp}: every branch is computed in every
   * lane and a blend keeps each lane's, in the C's order of precedence. Below {@code |x| = 7/16}
   * there is no reduction and the result is {@code x - x*(s1+s2)}; from it on the four intervals
   * share one division, each lane's numerator and denominator blended from the widest down, and
   * the {@code atanhi[id]}/{@code atanlo[id]} pair by blend. The polynomial is the C's two sums,
   * {@code s1} over the even coefficients and {@code s2} over the odd, in the C's order of
   * multiplications and additions. The rare lanes, {@code |x| >= 2^66}, the infinities and the
   * NaNs, are answered in the vector by lines 97-102: a NaN takes {@code x+x}, anything else the
   * constant {@code atanhi[3]+atanlo[3]} with {@code x}'s sign. The sign is line 132's,
   * {@code hx < 0 ? -z : z}, one blend of the value and its exact negation, over the reduced forms
   * alone.
   *
   * <p>A null {@code x} answers null: every condition reads {@code x}, so it is unknown there
   * and each blend takes its {@code otherwise} arm, and every chain of those ends in a value
   * computed from {@code x}.
   */
  VarkaVectorIR atan(VarkaVectorIR x, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("atan takes a DOUBLE operand, not " + x.laneType());
    }
    int id1Word = fault == Fault.SPLIT_MOVED ? 0x40000000 : HX_ATAN_ID1;
    double hi1 = fault == Fault.ATAN_HI_ONE_ULP_OFF ? Math.nextUp(ATANHI_1) : ATANHI_1;
    double lo0 = fault == Fault.DROP_ATAN_LO ? 0.0 : ATANLO_0;
    double lo1 = fault == Fault.DROP_ATAN_LO ? 0.0 : ATANLO_1;
    double lo2 = fault == Fault.DROP_ATAN_LO ? 0.0 : ATANLO_2;
    double lo3 = fault == Fault.DROP_ATAN_LO ? 0.0 : ATANLO_3;
    VarkaVectorIR bits = bits(x);
    VarkaVectorIR absBits = absBits(bits);
    VarkaVectorIR ax = fromBits(absBits);
    Cond negative = new Compare(CompareOp.LT, bits, lit(0L));
    // Lines 97, 103, 104 and 110-117: the ranges, all on |x|'s high word (L3).
    Cond big = hiAtLeast(absBits, HX_ATAN_BIG);
    Cond tiny = hiBelow(absBits, HX_ATAN_TINY);
    Cond noReduction = hiBelow(absBits, HX_ATAN_NO_REDUCTION);
    Cond id0 = hiBelow(absBits, HX_ATAN_ID0);
    Cond upTo1 = hiBelow(absBits, id1Word);
    Cond upTo2 = hiBelow(absBits, HX_ATAN_ID2);
    // Lines 112-121: the four reductions through one division. id 3's operands first, then 2, 1
    // and 0 override in their nested lanes, as the C's if chain selects them.
    VarkaVectorIR numerator = lit(-1.0);
    VarkaVectorIR denominator = ax;
    numerator = blend(upTo2, sub(ax, lit(1.5)), numerator);
    denominator = blend(upTo2, add(lit(ONE), mul(lit(1.5), ax)), denominator);
    numerator = blend(upTo1, sub(ax, lit(ONE)), numerator);
    denominator = blend(upTo1, add(ax, lit(ONE)), denominator);
    numerator = blend(id0, sub(mul(lit(2.0), ax), lit(ONE)), numerator);
    denominator = blend(id0, add(lit(2.0), ax), denominator);
    // Below 7/16 the C does not reduce: x keeps its sign, and the division's lane is dropped.
    VarkaVectorIR reduced = blend(noReduction, x, div(numerator, denominator));
    // Lines 124-128: z = x*x; w = z*z; the even and the odd polynomial, in the C's order.
    VarkaVectorIR z = mul(reduced, reduced);
    VarkaVectorIR w = mul(z, z);
    VarkaVectorIR a8 = add(mul(w, lit(AT10)), lit(AT8));
    VarkaVectorIR a6 = add(mul(w, a8), lit(AT6));
    VarkaVectorIR a4 = add(mul(w, a6), lit(AT4));
    VarkaVectorIR a2 = add(mul(w, a4), lit(AT2));
    VarkaVectorIR s1 = mul(z, add(mul(w, a2), lit(AT0)));
    VarkaVectorIR b7 = add(mul(w, lit(AT9)), lit(AT7));
    VarkaVectorIR b5 = add(mul(w, b7), lit(AT5));
    VarkaVectorIR b3 = add(mul(w, b5), lit(AT3));
    VarkaVectorIR s2 = mul(w, add(mul(w, b3), lit(AT1)));
    VarkaVectorIR product = mul(reduced, add(s1, s2));
    // Line 129: id < 0 returns x - x*(s1+s2), on the signed x.
    VarkaVectorIR plain = sub(reduced, product);
    // Lines 131-132: atanhi[id] - ((x*(s1+s2) - atanlo[id]) - x), the table selected by blend.
    VarkaVectorIR hi = lit(ATANHI_3);
    VarkaVectorIR lo = lit(lo3);
    hi = blend(upTo2, lit(ATANHI_2), hi);
    lo = blend(upTo2, lit(lo2), lo);
    hi = blend(upTo1, lit(hi1), hi);
    lo = blend(upTo1, lit(lo1), lo);
    hi = blend(id0, lit(ATANHI_0), hi);
    lo = blend(id0, lit(lo0), lo);
    VarkaVectorIR result = sub(hi, sub(sub(product, lo), reduced));
    // Line 132: the reduced forms are negated for a negative x. Line 129's plain form, being
    // already signed, is blended over this and not negated.
    result = blend(negative, new IntNeg(Overflow.WRAP, result), result);
    result = blend(noReduction, plain, result);
    // Lines 104-105: |x| < 2^-29 returns x (huge+x > one holds for every such x).
    result = blend(tiny, x, result);
    // Lines 97-102: a NaN takes x+x; anything else atanhi[3]+atanlo[3] with x's sign.
    VarkaVectorIR special = lit(ATANHI_3 + ATANLO_3);
    VarkaVectorIR edge = blend(new Compare(CompareOp.GT, absBits, lit(fromHiBits(HX_NON_FINITE))),
        add(x, x), blend(negative, new IntNeg(Overflow.WRAP, special), special));
    return blend(big, edge, result);
  }

  // -------------------------------------------------------------------------------------------
  // hypot, from e_hypot.c
  // -------------------------------------------------------------------------------------------

  // The words of e_hypot.c, each as the C's int constant; the port holds them in long lanes.
  // VarkaMathPortSuite's differential reaches each of them: a wrong word moves a threshold.
  /** Line 63: {@code ha-hb > 0x3c00000}, a ratio above {@code 2^60}. */
  static final int HYPOT_RATIO_WORD = 0x3c00000;
  /** Line 65: {@code ha > 0x5f300000}, {@code a > 2^500}. */
  static final int HYPOT_HA_BIG = 0x5f300000;
  /** Line 66: {@code ha >= 0x7ff00000}, an infinity or a NaN. */
  static final int HYPOT_HA_INF = 0x7ff00000;
  /** Lines 68 and 69: an argument's bits, sign cleared, of an infinity. */
  static final long HYPOT_INF_BITS = 0x7ff00000_00000000L;
  /** Line 77: {@code hb < 0x20b00000}, {@code b < 2^-500}. */
  static final int HYPOT_HB_SMALL = 0x20b00000;
  /** Line 78: {@code hb <= 0x000fffff}, a subnormal {@code b} or zero. */
  static final int HYPOT_HB_SUBNORMAL = 0x000fffff;
  /** Lines 73 and 86-87: the words' scaling by {@code 2^-600} and {@code 2^600}. */
  static final int HYPOT_SCALE_WORD = 0x25800000;
  /** Line 106: {@code ha+0x00100000}, the word of {@code 2a}'s split. */
  static final int HYPOT_TWICE_WORD = 0x00100000;
  /** Line 81: {@code __HI(t1) = 0x7fd00000}, {@code t1 = 2^1022}. */
  static final double HYPOT_TWO1022 = Double.longBitsToDouble(fromHiBits(0x7fd00000));
  /** The high word of {@code 1.0}, which line 112 adds {@code k<<20} to. */
  static final int HYPOT_ONE_WORD = 0x3ff00000;

  /** {@code StrictMath.hypot(x, y)} in every lane of the double nodes {@code x} and {@code y}. */
  public VarkaVectorIR hypot(VarkaVectorIR x, VarkaVectorIR y) {
    return hypot(x, y, Fault.NONE);
  }

  /**
   * The expansion, node for node {@code vfdlibm}'s {@code Hypot.hypot}, with its line references
   * to e_hypot.c and its lemmas in {@code vfdlibm}'s {@code PROOFS.md}: every branch is computed
   * in every lane and a blend keeps each lane's, from the last of the C's returns to the first,
   * so the first that matches wins (L13); the lanes of an infinity or a NaN are answered in the
   * vector (L22) and no lane is finished by a call. The words are long lanes, as in
   * {@link #pow}: {@code ha} and {@code hb} are the high words of the larger and the smaller
   * magnitude, held apart from the values as the C holds them, so that the {@code 2^1022}
   * scaling of lines 80-84, which multiplies {@code a} and {@code b} and leaves the words as
   * they were, is read stale by lines 97, 103 and 106 (L16). The arguments are ordered by their
   * sign-cleared bits compared as longs, not by line 60's high words alone (L21): where the high
   * words are equal the larger comes first, as {@code StrictMath.hypot} does. The one square
   * root is a {@link MathFn#SQRT} of the radicand of each lane's form (lines 99 and 108).
   *
   * <p>A null operand answers null. The arms below read both operands through the ordering, so a
   * null in one can leave a blend's arm valid (the other operand's value, an infinity or a
   * zero, taken as the larger): the root is gated once, by a condition that holds on every
   * valid lane of both operands and is unknown on a null one, with the sum {@code x + y}, null
   * there, as its {@code otherwise}.
   */
  VarkaVectorIR hypot(VarkaVectorIR x, VarkaVectorIR y, Fault fault) {
    if (x.laneType() != LaneType.DOUBLE || y.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("hypot takes DOUBLE operands, not " + x.laneType()
          + " and " + y.laneType());
    }
    VarkaVectorIR xAbs = absBits(bits(x));
    VarkaVectorIR yAbs = absBits(bits(y));
    // Lines 58-62: a is the larger of |x| and |y| by their sign-cleared bits, b the other; a
    // lane of equal magnitudes keeps a = x, b = y. Clearing the sign is __HI(a) = ha.
    Cond swap = fault == Fault.HYPOT_HIGH_WORD_ORDER
        ? new Compare(CompareOp.GT, highWord(yAbs), highWord(xAbs))
        : new Compare(CompareOp.GT, yAbs, xAbs);
    VarkaVectorIR aBits = blend(swap, yAbs, xAbs);
    VarkaVectorIR bBits = blend(swap, xAbs, yAbs);
    VarkaVectorIR a1 = fromBits(aBits);
    VarkaVectorIR b1 = fromBits(bBits);
    VarkaVectorIR ha = highWord(aBits);
    VarkaVectorIR hb = highWord(bBits);
    // Line 63: ha-hb > 0x3c00000 returns a+b.
    Cond ratio = new Compare(CompareOp.GT, sub(ha, hb), lit((long) HYPOT_RATIO_WORD));
    // Lines 65 and 73-75: ha > 0x5f300000 takes both words down by 0x25800000, k = 600. The
    // words stay signed: a long holds the C's int, and hb - 0x25800000 may be negative, which
    // the compares below read signed as the C does.
    Cond big = new Compare(CompareOp.GT, ha, lit((long) HYPOT_HA_BIG));
    VarkaVectorIR scale = lit((long) HYPOT_SCALE_WORD);
    VarkaVectorIR ha2 = blend(big, sub(ha, scale), ha);
    VarkaVectorIR hb2 = blend(big, sub(hb, scale), hb);
    VarkaVectorIR k = blend(big, lit(600L), lit(0L));
    VarkaVectorIR a2Bits = blend(big, withHighWord(aBits, ha2), aBits);
    VarkaVectorIR b2Bits = blend(big, withHighWord(bBits, hb2), bBits);
    VarkaVectorIR a2 = fromBits(a2Bits);
    // Lines 77-90, on hb after line 73: hb < 0x20b00000, then hb <= 0x000fffff (a subnormal b,
    // times 2^1022, k -= 1022, the words left stale) or not (both words up by 0x25800000, 2^600,
    // k -= 600).
    Cond low = new Compare(CompareOp.LT, hb2, lit((long) HYPOT_HB_SMALL));
    Cond subnormal = new VarkaCondNodes.And(low,
        new Compare(CompareOp.LE, hb2, lit((long) HYPOT_HB_SUBNORMAL)));
    Cond small = new VarkaCondNodes.And(low, new Not(subnormal));
    // Line 79, inside the subnormal branch: (hb|__LO(b))==0, b's bits being zero, returns a.
    Cond zeroB = new VarkaCondNodes.And(subnormal, new Compare(CompareOp.EQ, b2Bits, lit(0L)));
    VarkaVectorIR ha3 = blend(small, add(ha2, scale), ha2);
    VarkaVectorIR hb3 = blend(small, add(hb2, scale), hb2);
    k = blend(subnormal, sub(k, lit(1022L)), k);
    k = blend(small, sub(k, lit(600L)), k);
    // Lines 89-90: __HI(a) = ha; __HI(b) = hb. Lines 82-83: b *= t1; a *= t1, t1 = 2^1022.
    VarkaVectorIR twoPow1022 = lit(HYPOT_TWO1022);
    VarkaVectorIR a = blend(subnormal, mul(a2, twoPow1022),
        fromBits(blend(small, withHighWord(a2Bits, ha3), a2Bits)));
    VarkaVectorIR b = blend(subnormal, mul(fromBits(b2Bits), twoPow1022),
        fromBits(blend(small, withHighWord(b2Bits, hb3), b2Bits)));
    VarkaVectorIR ha3High = shl32(ha3);
    VarkaVectorIR hb3High = shl32(hb3);
    if (fault == Fault.HYPOT_REFRESHED_WORDS) {
      // The fault: ha and hb read again from the values as they now are, their low words zero.
      ha3 = highWord(bits(a));
      ha3High = new BitOp(BitOpKind.AND, bits(a), lit(~LOW_WORD));
      hb3High = new BitOp(BitOpKind.AND, bits(b), lit(~LOW_WORD));
    }
    // Line 94: w = a-b; line 95: w > b picks the form.
    VarkaVectorIR w = sub(a, b);
    Cond above = new Compare(CompareOp.IEEE_LT, b, w);
    // Lines 96-99: t1 = 0, __HI(t1) = ha; t2 = a-t1; sqrt(t1*t1-(b*(-b)-t2*(a+t1))).
    VarkaVectorIR t1 = fromBits(ha3High);
    VarkaVectorIR t2 = sub(a, t1);
    VarkaVectorIR bb = mul(b, new IntNeg(Overflow.WRAP, b));
    VarkaVectorIR r1 = sub(mul(t1, t1),
        fault == Fault.HYPOT_DROP_T2 ? bb : sub(bb, mul(t2, add(a, t1))));
    // Lines 101-108: a = a+a; y1 = 0, __HI(y1) = hb; y2 = b-y1; t1 = 0, __HI(t1) =
    // ha+0x00100000; t2 = a-t1; sqrt(t1*y1-(w*(-w)-(t1*y2+t2*b))).
    VarkaVectorIR twoA = add(a, a);
    VarkaVectorIR y1 = fromBits(hb3High);
    VarkaVectorIR y2 = sub(b, y1);
    VarkaVectorIR t1b = fromBits(shl32(add(ha3, lit((long) HYPOT_TWICE_WORD))));
    VarkaVectorIR t2b = sub(twoA, t1b);
    VarkaVectorIR inner = fault == Fault.HYPOT_DROP_Y2
        ? mul(t2b, b) : add(mul(t1b, y2), mul(t2b, b));
    VarkaVectorIR r2 = sub(mul(t1b, y1), sub(mul(w, new IntNeg(Overflow.WRAP, w)), inner));
    // Lines 99 and 108: one square root, of the radicand of each lane's form.
    VarkaVectorIR root = new MathUnary(MathFn.SQRT, blend(above, r1, r2));
    // Lines 110-114: if (k!=0) t1 = 1.0 with k<<20 added to its high word; return t1*w.
    VarkaVectorIR twoK = fromBits(shl32(add(new BitOp(BitOpKind.SHL, k, lit(20L)),
        lit((long) HYPOT_ONE_WORD))));
    VarkaVectorIR result = blend(new Not(new Compare(CompareOp.EQ, k, lit(0L))),
        mul(twoK, root), root);
    // The returns before the medium path, from the last to the first, so that the first that
    // matches wins (L13): line 79's a, then lines 66-70's w, then line 63's a+b of the unscaled a
    // and b.
    result = blend(zeroB, a2, result);
    // Lines 66-70: where ha >= 0x7ff00000 (an infinity or a NaN in either argument), w = a+b;
    // then w = a where a is an infinity, then w = b where b is one. a and b are the unscaled a1
    // and b1, since lines 66-70 come before line 73's scaling (L22). The sum is line 63's too.
    VarkaVectorIR sum = add(a1, b1);
    VarkaVectorIR special = blend(new Compare(CompareOp.EQ, aBits, lit(HYPOT_INF_BITS)), a1, sum);
    if (fault != Fault.HYPOT_DROP_INFINITY_OVER_NAN) {
      special = blend(new Compare(CompareOp.EQ, bBits, lit(HYPOT_INF_BITS)), b1, special);
    }
    result = blend(hiAtLeast(aBits, HYPOT_HA_INF), special, result);
    if (fault != Fault.HYPOT_DROP_EARLY_RETURN) {
      result = blend(ratio, sum, result);
    }
    // A null operand: x == x or its negation holds on every valid lane, NaN included, and is
    // unknown on a null one, where the lane takes x + y, null there.
    return blend(new VarkaCondNodes.And(known(x), known(y)), result, add(x, y));
  }

  /** {@code __HI(bits)} of a sign-cleared long lane: its high word, a non-negative long. */
  private VarkaVectorIR highWord(VarkaVectorIR absBits) {
    return new BitOp(BitOpKind.USHR, absBits, lit(32L));
  }

  /** {@code h << 32}: the long whose high word is {@code h}'s low 32 bits and low word zero. */
  private VarkaVectorIR shl32(VarkaVectorIR h) {
    return new BitOp(BitOpKind.SHL, h, lit(32L));
  }

  /** {@code __HI(v) = h} on the bits: the high word replaced by {@code h}'s low 32 bits. */
  private VarkaVectorIR withHighWord(VarkaVectorIR bits, VarkaVectorIR h) {
    return new BitOp(BitOpKind.OR, shl32(h), new BitOp(BitOpKind.AND, bits, lit(LOW_WORD)));
  }

  // -------------------------------------------------------------------------------------------
  // atan2, from e_atan2.c
  // -------------------------------------------------------------------------------------------

  // The constants of e_atan2.c that s_atan.c's port does not hold, each in its shortest decimal
  // form with the C's two words beside it; VarkaMathPortSuite checks the bits. pi_o_4, pi_o_2
  // and pi are PIO4_HI, PIO2_HI and PI above; TINY is e_exp.c's 1e-300, the C's tiny.
  /** Line 54's {@code pi_lo}, twice asin's {@code pio2_lo}: {@code 0x3CA1A626, 0x33145C07}. */
  static final double ATAN2_PI_LO = 1.2246467991473532e-16; // 0x3CA1A626, 0x33145C07
  // What the C returns by expression, evaluated by the same operations: `pi+tiny` is not assumed
  // to be `pi`, nor `3.0*pi_o_4+tiny` to be a constant of its own.
  static final double ATAN2_PI_P = PI + TINY;
  static final double ATAN2_N_PI = -PI - TINY;
  static final double ATAN2_PI_O_2_P = PIO2_HI + TINY;
  static final double ATAN2_N_PI_O_2 = -PIO2_HI - TINY;
  static final double ATAN2_PI_O_4_P = PIO4_HI + TINY;
  static final double ATAN2_N_PI_O_4 = -PIO4_HI - TINY;
  static final double ATAN2_THREE_PI_O_4_P = 3.0 * PIO4_HI + TINY;
  static final double ATAN2_N_THREE_PI_O_4 = -3.0 * PIO4_HI - TINY;
  /** Line 112's {@code pi_o_2+0.5*pi_lo}, the shortcut for {@code |y/x| > 2^60}. */
  static final double ATAN2_Z_HIGH = PIO2_HI + 0.5 * ATAN2_PI_LO;
  /** {@code 0x7ff00000 << 32}: the bits of an infinity; a NaN's are above it. */
  static final long ATAN2_INF_BITS = 0x7ff00000_00000000L;
  /** Line 112's and line 113's {@code 60}: the exponent gap of the two shortcuts. */
  static final long ATAN2_K_MAX = 60L;

  /** {@code StrictMath.atan2(y, x)} in every lane of the double nodes {@code y} and {@code x}. */
  public VarkaVectorIR atan2(VarkaVectorIR y, VarkaVectorIR x) {
    return atan2(y, x, Fault.NONE);
  }

  /**
   * A condition that holds on every valid lane of {@code v}, a NaN included, and is unknown on a
   * null one: {@code v == v} or its negation, one of which holds wherever {@code v} is valid. It
   * is written as a compare rather than the emitter's {@code IsNotNull}, whose child must be a
   * column leaf or a condition, not a computed value such as the {@code + 0.0} sum the compiler
   * passes for an operand.
   */
  private static Cond known(VarkaVectorIR v) {
    Cond self = new Compare(CompareOp.IEEE_EQ, v, v);
    return new VarkaCondNodes.Or(self, new Not(self));
  }

  /**
   * The lanes both forms of atan2 share, e_atan2.c's lines 67-122: the conditions the special
   * lanes read, the two operands' magnitude bits, and {@code result}, the general path's answer
   * (line 114's {@code atan(fabs(y/x))}, the shortcuts of lines 112-113, the quadrants of lines
   * 115-122). The blended form blends the special lanes over {@code result}; the dispatched form
   * (VARKA-784e) takes it as is and finishes the special lanes by the call.
   */
  private record Atan2Lanes(Cond nan, Cond negX, Cond negY, Cond yZero, Cond xZero, Cond xInf,
      Cond yInf, Cond case1, Cond case2, Cond case3, VarkaVectorIR ax, VarkaVectorIR ay,
      VarkaVectorIR result) {}

  /** The shared half of {@link #atan2(VarkaVectorIR, VarkaVectorIR, Fault)}, in the C's order. */
  private Atan2Lanes atan2General(VarkaVectorIR y, VarkaVectorIR x, Fault fault) {
    double piLo = fault == Fault.ATAN2_DROP_PI_LO ? 0.0 : ATAN2_PI_LO;
    VarkaVectorIR xb = bits(x);
    VarkaVectorIR yb = bits(y);
    VarkaVectorIR ax = absBits(xb);
    VarkaVectorIR ay = absBits(yb);
    // Lines 67-72: the NaN test is `(absBits > infinity's bits)` for each operand (L3's compare).
    Cond nan = new VarkaCondNodes.Or(
        new Compare(CompareOp.GT, ax, lit(ATAN2_INF_BITS)),
        new Compare(CompareOp.GT, ay, lit(ATAN2_INF_BITS)));
    // Line 75: m's two sign bits, read once as the operands' signs.
    Cond negX = new Compare(CompareOp.LT, xb, lit(0L));
    Cond negY = new Compare(CompareOp.LT, yb, lit(0L));
    // Lines 78 and 87: `(iy|ly)==0` and `(ix|lx)==0`, the zeros of either sign.
    Cond yZero = new Compare(CompareOp.EQ, ay, lit(0L));
    Cond xZero = new Compare(CompareOp.EQ, ax, lit(0L));
    // Lines 90 and 108: `ix == 0x7ff00000` and `iy == 0x7ff00000`, after the NaN test.
    Cond xInf = new Compare(CompareOp.EQ, ax, lit(ATAN2_INF_BITS));
    Cond yInf = new Compare(CompareOp.EQ, ay, lit(ATAN2_INF_BITS));
    // Line 114: z = atan(fabs(y/x)); the quotient's magnitude, its bits' sign cleared.
    VarkaVectorIR q = fault == Fault.ATAN2_SWAP_ARGUMENT ? div(x, y) : div(y, x);
    VarkaVectorIR z = atan(fromBits(absBits(bits(q))), Fault.NONE);
    // Line 111: k = (iy - ix) >> 20, on the high words of |y| and |x|; the long lane wraps as
    // the C's int does and the shift is the C's arithmetic one.
    VarkaVectorIR k = sar(sub(ushr(ay, lit(32L)), ushr(ax, lit(32L))), lit(20L));
    Cond kHigh = new Compare(CompareOp.GT, k, lit(ATAN2_K_MAX));
    Cond kLow = new Compare(CompareOp.LT, k, lit(-ATAN2_K_MAX));
    // Lines 112-113: |y/x| > 2^60 takes the constant; |y|/x < -2^60, x negative, takes zero.
    z = blend(kHigh, lit(ATAN2_Z_HIGH), z);
    z = blend(new VarkaCondNodes.And(negX, kLow), lit(0.0), z);
    // Lines 115-122: the quadrant, m = 2*sign(x)+sign(y); z - pi_lo one operation, shared.
    Cond case1 = new VarkaCondNodes.And(negY, new Not(negX));
    Cond case2 = new VarkaCondNodes.And(new Not(negY), negX);
    Cond case3 = new VarkaCondNodes.And(negY, negX);
    VarkaVectorIR w = sub(z, lit(piLo));
    VarkaVectorIR result = z;
    result = blend(fault == Fault.ATAN2_QUADRANT_SWAPPED ? case2 : case1,
        new IntNeg(Overflow.WRAP, z), result);
    result = blend(fault == Fault.ATAN2_QUADRANT_SWAPPED ? case1 : case2,
        sub(lit(PI), w), result);
    result = blend(case3, sub(w, lit(PI)), result);
    return new Atan2Lanes(nan, negX, negY, yZero, xZero, xInf, yInf, case1, case2, case3, ax, ay,
        result);
  }

  /**
   * The expansion of e_atan2.c, in the idiom of {@link #atan}: every branch is computed in every
   * lane and a blend keeps each lane's, from the last of the C's tests to the first, so the first
   * that matches wins as in the C. The general path is line 114's {@code atan(fabs(y/x))}, the
   * port of s_atan.c over the quotient's magnitude, with line 111's {@code k = (iy-ix)>>20} and
   * its two shortcuts blended over it (lines 112-113). The quadrant is {@code m}'s, lines
   * 115-122: {@code z}, {@code -z}, {@code pi-(z-pi_lo)} or {@code (z-pi_lo)-pi}. The special
   * lanes follow: {@code y} infinite (line 108), {@code x} infinite with the diagonals when
   * {@code y} is too (lines 90-106), {@code x} zero (line 87), {@code y} zero (lines 78-85) and a
   * NaN in either argument, answered {@code x+y} (lines 71-73). Line 74's {@code x == 1.0} early
   * return is not a lane of its own: the general path answers {@code atan(y)} there, its
   * {@code k} shortcut's {@code pi_o_2+0.5*pi_lo} being {@code atan}'s constant at every
   * {@code |y|} the shortcut names ({@code vfdlibm}'s {@code PROOFS.md}, L14).
   *
   * <p>A lane with a NaN in either operand answers the C's {@code x+y}, so two NaNs of different
   * payloads answer one of them quieted, as {@code Math.atan2} does (row 356's open NaN).
   *
   * <p>A null operand answers null, since Spark's call is null for a null argument. Every
   * condition over one operand alone is here gated by {@link #known} of the other
   * ({@code yInf} and {@code yZero} by {@code x}'s, {@code xInf} and {@code xZero} by
   * {@code y}'s): a null other operand makes the gate unknown, so the blend takes its
   * {@code otherwise} arm instead of a literal, and every chain of those ends in the general
   * path's {@code z}, which the quotient makes null.
   */
  VarkaVectorIR atan2(VarkaVectorIR y, VarkaVectorIR x, Fault fault) {
    if (y.laneType() != LaneType.DOUBLE || x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("atan2 takes DOUBLE operands, not " + y.laneType()
          + " and " + x.laneType());
    }
    Atan2Lanes lanes = atan2General(y, x, fault);
    Cond nan = lanes.nan();
    Cond negX = lanes.negX();
    Cond negY = lanes.negY();
    Cond yZero = lanes.yZero();
    Cond xZero = lanes.xZero();
    Cond xInf = lanes.xInf();
    Cond yInf = lanes.yInf();
    Cond case1 = lanes.case1();
    Cond case2 = lanes.case2();
    Cond case3 = lanes.case3();
    VarkaVectorIR result = lanes.result();
    // The gates that keep a null operand's lane null in the single-operand tests below: a
    // tautology that is true on every valid lane, NaN included, and unknown on a null one. It
    // reads the value, so a computed operand is no special case for the emitter.
    Cond xKnown = known(x);
    Cond yKnown = known(y);
    // Line 108: y infinite -> +-(pi_o_2 + tiny) by y's sign; gated by x's validity.
    VarkaVectorIR pio2 = blend(negY, lit(ATAN2_N_PI_O_2), lit(ATAN2_PI_O_2_P));
    result = blend(new VarkaCondNodes.And(yInf, at(xKnown, LaneType.LONG)), pio2, result);
    // Lines 90-106: x infinite -> the diagonals when y is too, else +-0 and +-pi, by m.
    VarkaVectorIR finite = blend(case1, lit(-0.0), lit(0.0));
    finite = blend(case2, lit(ATAN2_PI_P), finite);
    finite = blend(case3, lit(ATAN2_N_PI), finite);
    VarkaVectorIR diagonal = blend(case1, lit(ATAN2_N_PI_O_4), lit(ATAN2_PI_O_4_P));
    diagonal = blend(case2, lit(ATAN2_THREE_PI_O_4_P), diagonal);
    diagonal = blend(case3, lit(ATAN2_N_THREE_PI_O_4), diagonal);
    result = blend(new VarkaCondNodes.And(xInf, at(yKnown, LaneType.LONG)),
        blend(yInf, diagonal, finite), result);
    // Line 87: x = +-0 -> +-(pi_o_2 + tiny) by y's sign; gated by y's validity.
    result = blend(new VarkaCondNodes.And(xZero, at(yKnown, LaneType.LONG)), pio2, result);
    // Lines 78-85: y = +-0 -> y itself for x positive, +-(pi + tiny) for x negative.
    VarkaVectorIR zero = blend(negX,
        blend(negY, lit(ATAN2_N_PI), lit(ATAN2_PI_P)), y);
    result = blend(new VarkaCondNodes.And(yZero, at(xKnown, LaneType.LONG)), zero, result);
    // Lines 71-73: x + y for a NaN in either argument.
    return blend(nan, add(x, y), result);
  }

  /**
   * {@code StrictMath.atan2(y, x)} in every lane of the double nodes {@code y} and {@code x}, bit
   * for bit, as a shape dispatch (VARKA-784e): the general path of lines 67-122 in every lane,
   * with none of the special lanes' blends (lines 71-108), and {@code Math.atan2}'s call over the
   * lanes those blends answer, which {@link VarkaMathNodes.MathFinish} makes only where one is.
   * This is vfdlibm's guarded arm ({@code Atan2.atan2Guarded}: the special blends behind one
   * {@code anyTrue}) in the one form this IR has, a finish. The call is the library's own method
   * on those lanes, so a lane of two NaNs of different payloads answers {@code Math.atan2}'s
   * payload and not one the port picks, and the lanes the body does not cover are the
   * function's, not this port's.
   *
   * <p>The rare lanes are the C's special ones: a NaN or an infinity in either operand
   * ({@code |bits| >= 0x7ff0...}, which holds for the infinities and for every NaN) or a zero in
   * either. Where a lane is not rare the body answers it, so a vector with none pays the body
   * and four compares. A null operand answers null: the finish's validity is the body's, whose
   * every chain of blends ends in the quotient, null where either operand is.
   */
  public VarkaVectorIR atan2Dispatched(VarkaVectorIR y, VarkaVectorIR x) {
    if (y.laneType() != LaneType.DOUBLE || x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument("atan2 takes DOUBLE operands, not " + y.laneType()
          + " and " + x.laneType());
    }
    Atan2Lanes lanes = atan2General(y, x, Fault.NONE);
    Cond nonFinite = new VarkaCondNodes.Or(
        new Compare(CompareOp.GE, lanes.ax(), lit(ATAN2_INF_BITS)),
        new Compare(CompareOp.GE, lanes.ay(), lit(ATAN2_INF_BITS)));
    Cond zero = new VarkaCondNodes.Or(lanes.xZero(), lanes.yZero());
    return new VarkaMathNodes.MathFinish(MathFn.ATAN2,
        at(new VarkaCondNodes.Or(nonFinite, zero), LaneType.DOUBLE), lanes.result(), y, x);
  }

  /**
   * Whether an operand known as a literal makes {@link #atan2Dispatched}'s finish call in every
   * lane whatever the other operand is ({@code null} for one the compiler does not know): a zero
   * of either sign, an infinity or a NaN, each of which is a special lane. The dispatched form
   * would then cost the call and its body too, so the compiler keeps the blended port, which a
   * literal of that kind folds to a few blends. The operands are the {@code + 0.0} sums, and
   * {@code -0.0 + 0.0} is a zero too.
   */
  public static boolean atan2FinishesEveryLane(@Nullable Double y, @Nullable Double x) {
    return isAtan2Special(y) || isAtan2Special(x);
  }

  private static boolean isAtan2Special(@Nullable Double v) {
    return v != null && (v == 0.0 || v.isNaN() || v.isInfinite());
  }

  // -------------------------------------------------------------------------------------------
  // Which port answers a function, and where it is Spark's bits
  // -------------------------------------------------------------------------------------------

  /**
   * The port of {@code fn} over {@code x}: {@link #sinh} for {@code SINH}, {@link #cosh} for
   * {@code COSH}, {@link #tanh} for {@code TANH}, {@link #asin} for {@code ASIN}, {@link #acos}
   * for {@code ACOS}, {@link #atan} for {@code ATAN}, {@link #exp} for {@code EXP},
   * {@link #expm1} for {@code EXPM1}, {@link #log} for {@code LOG}, {@link #log10} for
   * {@code LOG10}, {@link #log1p} for {@code LOG1P}, and {@link #sin} and {@link #cos} for
   * {@code SIN} and {@code COS}. Any other function has no port here.
   * The logarithmic ports answer {@code StrictMath.log}'s, {@code log10}'s and {@code log1p}'s
   * bits, which the caller keeps under Spark's domain null ({@link VarkaMathDomain}).
   */
  public VarkaVectorIR of(MathFn fn, VarkaVectorIR x) {
    return switch (fn) {
      case SINH -> sinh(x);
      case COSH -> cosh(x);
      case ASIN -> asin(x);
      case ACOS -> acos(x);
      case ATAN -> atan(x);
      case TANH -> tanh(x);
      case EXP -> exp(x);
      case EXPM1 -> expm1(x);
      case LOG -> log(x);
      case LOG10 -> log10(x);
      case LOG1P -> log1p(x);
      case SIN -> sin(x);
      case COS -> cos(x);
      default -> throw VarkaErrors.illegalArgument("no port of " + fn);
    };
  }

  /** {@code Math.sin(x)} in every lane of {@code x}: Intel's {@code s_sin.S} (VARKA-774). */
  public VarkaVectorIR sin(VarkaVectorIR x) {
    return new VarkaMathIntelSinCos(this).sin(x, VarkaMathIntelSinCos.Fault.NONE);
  }

  /** {@code Math.cos(x)} in every lane of {@code x}: Intel's {@code s_cos.S} (VARKA-774). */
  public VarkaVectorIR cos(VarkaVectorIR x) {
    return new VarkaMathIntelSinCos(this).cos(x, VarkaMathIntelSinCos.Fault.NONE);
  }

  /**
   * {@code Math.sin(x)} or {@code Math.cos(x)} (per {@code fn}) in every lane of {@code x} as a
   * shape dispatch (VARKA-774): the main path in every lane, and the call over the lanes outside
   * its window, as {@link #sinhDispatched} does for {@code sinh}.
   */
  public VarkaVectorIR sinCosDispatched(MathFn fn, VarkaVectorIR x) {
    if (!finishesByCall(fn)) {
      throw VarkaErrors.illegalArgument("no dispatched port of " + fn);
    }
    return new VarkaMathIntelSinCos(this).dispatched(fn, x);
  }

  /** The JDK feature version these ports were compared with Spark's methods on. */
  static final int PORTS_EXACT_ON_JDK = 25;

  /**
   * Whether the port of fn answers the bits of the method Spark's code calls on a JVM of
   * feature version jdk on os.arch arch: sinh, cosh, asin, acos, atan, atan2, exp, expm1, log,
   * log10, log1p and pow on JDK 25 on every architecture. For the hyperbolics Math delegates to
   * StrictMath there (on JDK 26 Math.sinh has its own x86 routine); asin, acos, atan, atan2 and
   * pow answer e_asin.c's, e_acos.c's, s_atan.c's, e_atan2.c's and e_pow.c's bits; exp, expm1
   * and the logarithm answer StrictMath's fdlibm bits. tanh on aarch64 only, where Math.tanh is
   * fdlibm; on x86 it is Intel's stub, and the port is no answer of Spark's there. m8/PLAN.md
   * 2.7.1 keeps every port off any other version. VARKA-345.md 2.1, VARKA-357.md 12.3.4,
   * VARKA-358.md 12.3.5. sin and cos on x86 only, and only where {@link VarkaMathProbe} finds
   * the scalar twin of the port equal to Math on its fixed inputs (VARKA-774.md 3.4).
   */
  static boolean answersSparksCall(MathFn fn, int jdk, String arch) {
    return switch (fn) {
      case SINH, COSH, EXP, EXPM1, LOG, LOG10, LOG1P -> jdk == PORTS_EXACT_ON_JDK;
      case TANH -> jdk == PORTS_EXACT_ON_JDK && VarkaHostIsa.AARCH64.equals(arch);
      case ASIN, ACOS, ATAN, ATAN2, POW -> jdk == PORTS_EXACT_ON_JDK;
      // Intel's library on an x86 JDK 25 that the start-up probe finds still answering the
      // port's bits; on other hosts Math.sin and Math.cos are another algorithm (VARKA-774).
      case SIN, COS -> jdk == PORTS_EXACT_ON_JDK && VarkaHostIsa.isX86(arch)
          && VarkaMathIntelSinCos.probeSaysPort(fn);
      default -> false;
    };
  }

  /**
   * Whether {@code options} bake the 64-bit lane count that {@link MathFinish} unrolls its calls
   * over ({@link Lane#emitLanes}): false where {@code validityByWidth} is off, or where the
   * pinned count names no species or validity pair at the long lane, such as a
   * {@code lanesOverride} of 1 or 16. The pow gate asks the double lane's count
   * ({@link #bakesCallLanes}) and declines the whole shape where it is 0, since the call it
   * would keep cannot be emitted either ({@code VARKA-358.md} 12.3.5).
   */
  public static boolean bakesLongLanes(VarkaEmitOptions options) {
    return Lane.emitLanes(options, Lane.LONG) != 0;
  }

  /**
   * Whether {@code options} bake the 64-bit lane count that a per-lane two-operand call
   * ({@code MathBinary}) is unrolled over ({@link Lane#emitLanes}): false where
   * {@code validityByWidth} is off, or where the pinned count names no species or validity pair
   * at the {@code DOUBLE} lane, such as a {@code lanesOverride} of 1 or 16. The two 64-bit
   * species share a preferred width, so this answers as {@link #bakesLongLanes} does; the call
   * is unrolled at the {@code DOUBLE} lane, so the gate asks for that lane's count. A
   * two-operand call cannot be emitted without it, so the gate declines the whole shape where
   * this is false ({@code VARKA-358.md} 12.3.5).
   */
  public static boolean bakesCallLanes(VarkaEmitOptions options) {
    return Lane.emitLanes(options, Lane.DOUBLE) != 0;
  }

  /**
   * Whether the port of {@code hypot} answers the bits of the method Spark's code calls,
   * {@code Math.hypot}, on a JVM of feature version {@code jdk}: on JDK 25, where {@code
   * Math.hypot} is {@code StrictMath.hypot}, fdlibm's, on every architecture. There is no
   * {@link MathFn} for it, since there is no per-lane call to substitute the port for.
   */
  static boolean hypotAnswersSparksCall(int jdk) {
    return jdk == PORTS_EXACT_ON_JDK;
  }

  /** {@link #hypotAnswersSparksCall(int)} for the running JVM. */
  public static boolean hypotAnswersSparksCall() {
    return hypotAnswersSparksCall(Runtime.version().feature());
  }

  /**
   * Whether the port of {@code fn} finishes its rare lanes by a per-lane call ({@link
   * MathFinish}), which is unrolled over a baked lane count: {@code sin} and {@code cos}.
   */
  public static boolean finishesByCall(MathFn fn) {
    return fn == MathFn.SIN || fn == MathFn.COS;
  }

  /** {@link #answersSparksCall(MathFn, int, String)} for the running JVM. */
  public static boolean answersSparksCall(MathFn fn) {
    return answersSparksCall(fn, Runtime.version().feature(), VarkaHostIsa.host().arch());
  }
}
