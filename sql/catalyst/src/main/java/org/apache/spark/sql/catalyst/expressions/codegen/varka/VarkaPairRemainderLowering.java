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
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaPairRemainderLowering.Local.*;

import java.lang.classfile.CodeBuilder;
import java.lang.constant.MethodTypeDesc;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaDivisionNodes.PairRemainder;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.DivKind;

/**
 * The remainder of two 128-bit lane pairs, {@link PairRemainder}'s computation: the spike's form E
 * (`m8/VARKA-577.md` 10.2 and 10.3, {@code VarkaDecimalRemainderSpikeBenchmark.bodyE}), emitted
 * value for value so that its exactness argument holds for the emitted code.
 *
 * <p><b>The form.</b> The remainder is taken of the magnitudes and given the dividend's sign
 * afterwards. From {@code r = |x|}, three rounds each take {@code q}, the floor of a floating
 * estimate of {@code r / b} with {@code b = |y|}, and subtract {@code q * b} exactly; two
 * conditional subtractions of {@code b} then leave {@code 0 <= r < b}. A zero divisor divides by
 * 1 and answers 0, its lane marked in the parked zero mask, which the node's mode reads.
 *
 * <p><b>Why it is exact.</b> With {@code u = 2^-53}, the conversions of {@code r} and {@code b}
 * to doubles (three exact 52-bit chunks, two additions of non-negative terms) are each within a
 * relative {@code 2u + u^2}, and the reciprocal, the shrink by {@code C = 1 - 2^-49 = 1 - 16u} and
 * the product are one rounding each. So the estimate {@code e} of {@code t = r / b} lies in
 * {@code t (1 - 23u - O(u^2))} to {@code t (1 - 9u + O(u^2))}: always below {@code t}, so
 * {@code q = floor(e) <= t} and {@code r - q * b >= 0}, and above {@code t (1 - d)} for
 * {@code d = 24u < 2^-48}, so {@code q > t (1 - d) - 1} and the new {@code r} is below
 * {@code d r + b}. From {@code r0 = |x| < 2^127}, after three rounds
 * {@code r3 < d^3 2^127 + b (1 + d + d^2) < 2^-17 + b (1 + 2^-47)}: below {@code 2b} when
 * {@code b >= 2}, and at most 1, an integer, when {@code b = 1}; so a conditional subtraction
 * leaves {@code r < b}, and the second is the form's margin. Each round's {@code q} is an
 * integer-valued double {@code m 2^s}, {@code m < 2^53}, read from its bits: the product
 * {@code m b} is formed modulo {@code 2^128} by seven 32-bit limb products and shifted left by
 * {@code s <= 74}, exact because {@code q b <= r < 2^127}. It is a hand argument over the
 * rounding errors; the SMT proof is owed (`m8/VARKA-577.md` 3.1). The operands must lie within
 * {@code +-(2^127 - 1)}, which every decimal of 38 digits does.
 *
 * <p><b>What it avoids.</b> The doubles are made by the {@code 0x4330} identity and read back from
 * their bits, never by {@code L2D} or {@code D2L}, which C2 refuses at four long lanes on AVX2
 * ({@code skills/the-jit.md}); a 64-bit {@code MulVL} and the unsigned compares are lowered
 * there. At two long lanes on x86 the compares, blends and masks are the Vector API's Java
 * fallback (`m8/VARKA-577.md` 10.3), which is why the compiler declines the remainder there.
 *
 * <p>The three rounds and the two corrections are unrolled, so the method holds no inner loop;
 * all values live in the locals {@link Slots#remainderTmp} plans, named by {@link Local}.
 */
final class VarkaPairRemainderLowering {

  private VarkaPairRemainderLowering() {
  }

  /**
   * The locals of one remainder, by their ordinals in its planned block: the four operand words;
   * the dividend's and the divisor's sign masks and the zero divisors' mask; the running
   * remainder's words, the answer's after the emission; the divisor's magnitude, its four 32-bit
   * limbs and its shrunk floating reciprocal; then a round's temporaries.
   */
  enum Local {
    XL, XH, YL, YH, SX, SY, ZEROS, RL, RH, BL, BH, B0, B1, B2, B3, RECIP, BITS, K, BELOW, RIGHT,
    M, S, M0, M1, P00, P01, P10, P02, P11, P03, P12, C1, C2, C3, PL, PH, WIDE, PLS, QL, QH, BORROW
  }

  /** The locals a remainder's block holds, each one reference slot. */
  static final int LOCALS = Local.values().length;

  private static final long MASK32 = 0xFFFF_FFFFL;
  private static final long MASK40 = (1L << 40) - 1;
  private static final long MASK52 = (1L << 52) - 1;
  /** The bits of {@code 2^52}: or'ed onto {@code c < 2^52} they are the double {@code 2^52 + c}. */
  private static final long EXP52 = 0x4330_0000_0000_0000L;
  private static final double TWO52 = 0x1p52;
  private static final double TWO104 = 0x1p104;
  /** The shrink of the reciprocal, {@code 1 - 2^-49}, so that no estimate exceeds the quotient. */
  private static final double SHRINK = 1 - 0x1p-49;
  /** The rounds of estimate and multiply-subtract, and the conditional subtractions after. */
  private static final int ROUNDS = 3;
  private static final int FIXES = 2;

  /**
   * Emits the remainder of the four words parked at {@code XL} to {@code YH}, leaving its
   * words at {@code RL} and {@code RH} and its zero divisors' mask at {@code ZEROS}, the
   * operand stack as it was. {@code kind} picks {@code PMOD}'s correction. Each line below is one
   * statement of {@code bodyE}, read left to right as a stack machine.
   */
  static void emit(CodeBuilder cb, DivKind kind, int[] t) {
    if (t.length != LOCALS) {
      throw VarkaErrors.illegalState("a pair remainder needs " + LOCALS + " locals, not "
          + t.length);
    }
    var e = new Asm(cb, t);
    // The signs, and the zero divisors, which divide by 1.
    e.ld(XH).cmp("LT", 0).st(SX);
    e.ld(YH).cmp("LT", 0).st(SY);
    e.ld(YH).cmp("EQ", 0).ld(YL).cmp("EQ", 0).mask("and").st(ZEROS);
    // The magnitudes: -v is ~v + 1, its high word -hi less the borrow of a nonzero low word.
    e.magnitude(XL, XH, SX).st(RH).st(RL);
    e.magnitude(YL, YH, SY).st(BH).ld(ZEROS).blendC(1).st(BL);
    e.ld(BL).opC("and", MASK32).st(B0).ld(BL).shift("LSHR", 32).st(B1);
    e.ld(BH).opC("and", MASK32).st(B2).ld(BH).shift("LSHR", 32).st(B3);
    // The shrunk reciprocal of b, once: [d] -> [d, d.broadcast(1)] -> [1 / d]. The broadcast is
    // the instance one, whose descriptor is a broadcast operand's.
    e.toDouble(BL, BH);
    cb.dup();
    cb.loadConstant(1.0);
    cb.invokevirtual(DOUBLE_VECTOR, "broadcast", LANEWISE_VD);
    cb.swap();
    e.dop("div").dopC("mul", SHRINK).st(RECIP);
    for (int round = 0; round < ROUNDS; round++) {
      e.round();
    }
    for (int fix = 0; fix < FIXES; fix++) {
      // r < b is rh < bh | (rh == bh & rl <u bl); both high words are non-negative here.
      e.ld(RH).cmpV("ULT", BH).ld(RH).cmpV("EQ", BH).ld(RL).cmpV("ULT", BL).mask("and")
          .mask("or").maskNot().st(WIDE);
      e.ld(RL).cmpV("ULT", BL).st(BORROW);
      e.ld(RH).ld(RH).ld(BH).op("sub").subOne(BORROW).ld(WIDE).blend().st(RH);
      e.ld(RL).ld(RL).ld(BL).op("sub").ld(WIDE).blend().st(RL);
    }
    // The dividend's sign put back, then a zero divisor's 0.
    e.magnitude(RL, RH, SX).ld(ZEROS).blendC(0).st(RH).ld(ZEROS).blendC(0).st(RL);
    if (kind == DivKind.PMOD) {
      // y added to a negative remainder where y is positive: r + y is then in (0, y), which is
      // Spark's (r + y) % y. A zero divisor's r is 0 and is left alone. WIDE holds the lanes to
      // correct, QL the low words' sum and BORROW its carry.
      e.ld(RH).cmp("LT", 0).ld(SY).maskNot().mask("and").st(WIDE);
      e.ld(RL).ld(YL).op("add").st(QL);
      e.ld(QL).cmpV("ULT", RL).st(BORROW);
      e.ld(RH).ld(RH).ld(YH).op("add");
      cb.loadConstant(1L);
      e.ld(BORROW).invoke("add", Lane.LONG.lanewiseVIMasked).ld(WIDE).blend().st(RH);
      e.ld(RL).ld(QL).ld(WIDE).blend().st(RL);
    }
  }

  /** The emission's small instructions over the block of locals {@code t}, each returning it. */
  private record Asm(CodeBuilder cb, int[] t) {

    Asm ld(Local local) {
      cb.aload(t[local.ordinal()]);
      return this;
    }

    Asm st(Local local) {
      cb.astore(t[local.ordinal()]);
      return this;
    }

    Asm invoke(String method, MethodTypeDesc desc) {
      cb.invokevirtual(LONG_VECTOR, method, desc);
      return this;
    }

    /** {@code [v] -> [v op c]}, a mask. */
    Asm cmp(String op, long c) {
      cb.getstatic(VECTOR_OPERATORS, op, VO_COMPARISON);
      cb.loadConstant(c);
      return invoke("compare", Lane.LONG.compareVI);
    }

    /** {@code [a] -> [a op t[b]]}, a mask. */
    Asm cmpV(String op, Local b) {
      cb.getstatic(VECTOR_OPERATORS, op, VO_COMPARISON);
      ld(b);
      return invoke("compare", Lane.LONG.compareVV);
    }

    /** {@code [m, n] -> [m op n]} over two masks, {@code op} {@code and} or {@code or}. */
    Asm mask(String op) {
      cb.invokevirtual(VECTOR_MASK, op, MASK_BINARY);
      return this;
    }

    Asm maskNot() {
      cb.invokevirtual(VECTOR_MASK, "not", MASK_NOT);
      return this;
    }

    /** {@code [a, b] -> [a.op(b)]} over two long vectors: add, sub, mul, and, or. */
    Asm op(String op) {
      return invoke(op, Lane.LONG.lanewiseVV);
    }

    /** {@code [a] -> [a.op(c)]} with a broadcast scalar: add, sub, and, or. */
    Asm opC(String op, long c) {
      cb.loadConstant(c);
      return invoke(op, Lane.LONG.lanewiseVI);
    }

    /** {@code [a] -> [a.lanewise(op, by)]}, a shift by a constant count. */
    Asm shift(String op, long by) {
      cb.getstatic(VECTOR_OPERATORS, op, VO_BINARY);
      cb.loadConstant(by);
      return invoke("lanewise", Lane.LONG.integral().lanewiseBinaryI());
    }

    /** {@code [a, by] -> [a.lanewise(op, by)]}, a shift by a vector of counts. */
    Asm shiftV(String op) {
      // The operator goes under the count: [a, by] -> [a, op, by].
      cb.getstatic(VECTOR_OPERATORS, op, VO_BINARY);
      cb.swap();
      return invoke("lanewise", Lane.LONG.integral().lanewiseBinaryV());
    }

    Asm neg() {
      cb.getstatic(VECTOR_OPERATORS, "NEG", VO_UNARY);
      return invoke("lanewise", Lane.LONG.integral().lanewiseUnary());
    }

    /** {@code [a, b, m] -> [a.blend(b, m)]}. */
    Asm blend() {
      return invoke("blend", Lane.LONG.blend);
    }

    /** {@code [a, m] -> [a.blend(c, m)]}, the mask parked in {@code t[BORROW]} around the c. */
    Asm blendC(long c) {
      st(BORROW);
      cb.loadConstant(c);
      ld(BORROW);
      return invoke("blend", Lane.LONG.lanewiseVIMasked);
    }

    /** {@code [a] -> [a.sub(1, t[m])]}, the borrow of a subtraction's low words. */
    Asm subOne(Local m) {
      cb.loadConstant(1L);
      ld(m);
      return invoke("sub", Lane.LONG.lanewiseVIMasked);
    }

    /** {@code [a, b] -> [a.op(b)]} over two double vectors: add, mul, div. */
    Asm dop(String op) {
      cb.invokevirtual(DOUBLE_VECTOR, op, Lane.DOUBLE.lanewiseVV);
      return this;
    }

    /** {@code [a] -> [a.op(c)]} over a double vector and a broadcast double: sub, mul. */
    Asm dopC(String op, double c) {
      cb.loadConstant(c);
      cb.invokevirtual(DOUBLE_VECTOR, op, LANEWISE_VD);
      return this;
    }

    /**
     * {@code [] -> [lo', hi']}: the words of {@code v} or of {@code -v} where {@code t[sign]}, the
     * high word taken first since it reads the low word's sign: {@code hi.blend(-hi - (lo != 0))}
     * and {@code lo.blend(-lo)}. The caller stores the high word, then the low one.
     */
    Asm magnitude(Local lo, Local hi, Local sign) {
      ld(lo).ld(lo).neg().ld(sign).blend();
      ld(hi).ld(hi).neg();
      cb.loadConstant(1L);
      return ld(lo).cmp("NE", 0).invoke("sub", Lane.LONG.lanewiseVIMasked).ld(sign).blend();
    }

    /** {@code [c] -> [bitsToDouble(c | EXP52) - 2^52]}, exact for {@code 0 <= c < 2^52}. */
    Asm chunk() {
      opC("or", EXP52);
      cb.invokevirtual(VECTOR, "reinterpretAsDoubles", REINTERPRET_D);
      return dopC("sub", TWO52);
    }

    /**
     * {@code [] -> [d]}: the non-negative 128-bit value {@code (hi, lo)} below {@code 2^127} as a
     * double, {@code (d2 * 2^104 + d1 * 2^52) + d0} over its three 52-bit chunks.
     */
    Asm toDouble(Local lo, Local hi) {
      ld(hi).shift("LSHR", 40).chunk().dopC("mul", TWO104);
      ld(lo).shift("LSHR", 52).ld(hi).opC("and", MASK40).shift("LSHL", 12).op("or").chunk()
          .dopC("mul", TWO52).dop("add");
      return ld(lo).opC("and", MASK52).chunk().dop("add");
    }

    /** {@code [s] -> [s + (t[local] >>> 32)]}, or {@code s + (t[local] & MASK32)}. */
    Asm addLimb(Local local, boolean high) {
      ld(local);
      return (high ? shift("LSHR", 32) : opC("and", MASK32)).op("add");
    }

    /** One round: {@code r -= floor(estimate(r / b)) * b}, exactly. */
    void round() {
      toDouble(RL, RH).ld(RECIP).dop("mul");
      cb.invokevirtual(VECTOR, "reinterpretAsLongs", REINTERPRET_L);
      st(BITS);
      // The estimate is m 2^k, m the mantissa with its leading bit; its floor is m << k for
      // k >= 0 and m >>> -k otherwise, a shift of 63 or more (a zero estimate too) giving 0.
      ld(BITS).shift("LSHR", 52).opC("sub", 1075).st(K);
      ld(K).cmp("LT", 0).st(BELOW);
      ld(K).neg().st(RIGHT).ld(RIGHT).ld(RIGHT).cmp("GT", 63).blendC(63).st(RIGHT);
      ld(BITS).opC("and", MASK52).opC("or", 1L << 52).st(M);
      ld(M).ld(M).ld(RIGHT).shiftV("LSHR").ld(BELOW).blend().st(M);
      ld(K).ld(BELOW).blendC(0).st(S);
      // m * b modulo 2^128 in 32-bit columns; m's high limb is under 2^21.
      ld(M).opC("and", MASK32).st(M0).ld(M).shift("LSHR", 32).st(M1);
      Local[][] products = {{M0, B0, P00}, {M0, B1, P01}, {M1, B0, P10}, {M0, B2, P02},
          {M1, B1, P11}, {M0, B3, P03}, {M1, B2, P12}};
      for (Local[] p : products) {
        ld(p[0]).ld(p[1]).op("mul").st(p[2]);
      }
      ld(P00).shift("LSHR", 32).addLimb(P01, false).addLimb(P10, false).st(C1);
      ld(P01).shift("LSHR", 32).addLimb(P10, true).addLimb(P02, false).addLimb(P11, false)
          .addLimb(C1, true).st(C2);
      ld(P02).shift("LSHR", 32).addLimb(P11, true).addLimb(P03, false).addLimb(P12, false)
          .addLimb(C2, true).st(C3);
      ld(P00).opC("and", MASK32).ld(C1).shift("LSHL", 32).op("or").st(PL);
      ld(C2).opC("and", MASK32).ld(C3).shift("LSHL", 32).op("or").st(PH);
      // Shifted left by s: the counts are taken modulo 64, so at s >= 64 the low word's shift by
      // s is its shift by s - 64, and the high word's term from it is discarded.
      ld(S).cmp("GE", 64).st(WIDE);
      ld(PL).ld(S).shiftV("LSHL").st(PLS);
      ld(PLS).ld(WIDE).blendC(0).st(QL);
      ld(PH).ld(S).shiftV("LSHL").ld(PL).shift("LSHR", 1).ld(S).neg().opC("add", 63)
          .shiftV("LSHR").op("or").ld(PLS).ld(WIDE).blend().st(QH);
      // r -= q * b over the two words.
      ld(RL).cmpV("ULT", QL).st(BORROW);
      ld(RL).ld(QL).op("sub").st(RL);
      ld(RH).ld(QH).op("sub").subOne(BORROW).st(RH);
    }
  }
}
