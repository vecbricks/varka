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

/*
 * This file is written from bionic's s_sin.S and s_cos.S (sql/varka/third_party/intel-libm/),
 * Intel's sin and cos, which carry this notice:
 *
 * Copyright (c) 2014, Intel Corporation
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 *     * Redistributions of source code must retain the above copyright notice,
 *     * this list of conditions and the following disclaimer.
 *
 *     * Redistributions in binary form must reproduce the above copyright notice,
 *     * this list of conditions and the following disclaimer in the documentation
 *     * and/or other materials provided with the distribution.
 *
 *     * Neither the name of Intel Corporation nor the names of its contributors
 *     * may be used to endorse or promote products derived from this software
 *     * without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT OWNER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
 * ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 * SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.ALL_ONES;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.CTABLE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.ONE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.ONEHALF;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.PI32INV;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.P_1;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.P_2;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.P_3;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.SC_1_HI;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.SC_1_LO;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.SC_2_HI;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.SC_2_LO;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.SC_3_HI;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.SC_3_LO;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.SC_4_HI;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.SC_4_LO;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.TWO_POW_55;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.IntelSinCosTables.TWO_POW_M55;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort.add;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort.blend;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort.mul;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathPort.sub;

import java.util.function.DoubleUnaryOperator;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaCondNodes.Or;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.ConvertLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.NarrowLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaConversionNodes.WidenLane;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.BitOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.WordConst;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.Fma;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.MathFinish;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaMathNodes.TableLookup;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.BitOpKind;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Cond;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * Intel's {@code sin} and {@code cos} for x86_64 (VARKA-774), from {@code s_sin.S} and
 * {@code s_cos.S}, twice in the assembly's operation order: as scalar Java, which the start-up
 * probe ({@link VarkaMathProbe}) holds to {@code Math} on the running JVM and the tests hold the
 * kernel to, and as IR nodes in every lane. The main path {@code 2^-252 <= |x| < 90112} is in the
 * vector, the zero, subnormal and tiny arguments are blends, and the lanes at or above 90112,
 * NaN and the infinities are a per-lane {@code Math} call ({@link MathFinish}), so those lanes
 * are the function itself.
 *
 * <p>The reduction's {@code N} is one {@code D2I} ({@link ConvertLane}) and never a {@code D2L},
 * which the Vector API runs as a Java loop and boxes below AVX512DQ: {@code |N|} is at most
 * about 917,000 on the main path. The table's four columns are four lookups at one index,
 * {@code N mod 64}, taken as a narrowed AND of the widened {@code N} so that the index is in
 * range on every lane ({@link TableLookup#indexIsTotal}); {@link VarkaTableLookup} picks the
 * gather or the per-lane loads. Nothing is fused: every add, subtract and multiply is separately
 * rounded.
 */
final class VarkaMathIntelSinCos {
  private static final long SIGN = Long.MIN_VALUE;

  private static final long HALF_BITS = Double.doubleToRawLongBits(ONEHALF);

  /** The assembly's window test: {@code (high word & 0x7fff0000) - 0x30300000}, unsigned. */
  private static final int WINDOW_LOW = 0x3030_0000;

  /** The window's width in the same units: {@code 2^-252 <= |x| < 90112}. */
  private static final int WINDOW_SIZE = 281346048;

  /** The probes of the running JVM, run once, when the first compile asks (VARKA-774.md 3.4). */
  private static final class Probes {
    static final boolean SIN = probe(VarkaMathIntelSinCos::sin, Math::sin);
    static final boolean COS = probe(VarkaMathIntelSinCos::cos, Math::cos);

    private static boolean probe(DoubleUnaryOperator port, DoubleUnaryOperator math) {
      return VarkaMathProbe.probe(System.getProperty("os.arch"), port, math,
          VarkaMathProbe.sinCosInputs()).usePort();
    }
  }

  /**
   * Whether the port of {@code fn} ({@code SIN} or {@code COS}) may stand for {@code Math}'s call
   * on the running JVM: the twin and {@code Math} gave the same bits on every probe input.
   */
  static boolean probeSaysPort(MathFn fn) {
    return fn == MathFn.SIN ? Probes.SIN : Probes.COS;
  }

  /** Intel's {@code sin}: {@code Math.sin(x)} on an x86 JDK, bit for bit. */
  static double sin(double x) {
    long bits = Double.doubleToRawLongBits(x);
    int w = ((int) (bits >>> 32) & 0x7fff0000) - WINDOW_LOW;
    if (Integer.compareUnsigned(w, WINDOW_SIZE) > 0) {
      if (w > 0) {
        return Math.sin(x);
      }
      // Below the window: x * 0.111...1 where the exponent field is zero (a zero or a
      // subnormal), else 2^-55 * (2^55 * x - x).
      if ((w >>> 20) == 3325) {
        return x * ALL_ONES;
      }
      return (TWO_POW_55 * x - x) * TWO_POW_M55;
    }
    int n = (int) (x * PI32INV + Double.longBitsToDouble(HALF_BITS | (bits & SIGN)));
    return sum(x, n, (n & 63) << 2);
  }

  /** Intel's {@code cos}: {@code Math.cos(x)} on an x86 JDK, bit for bit. */
  static double cos(double x) {
    long bits = Double.doubleToRawLongBits(x);
    int w = ((int) (bits >>> 32) & 0x7fff0000) - WINDOW_LOW;
    if (Integer.compareUnsigned(w, WINDOW_SIZE) > 0) {
      if (w > 0) {
        return Math.cos(x);
      }
      return ONE - Double.longBitsToDouble(bits & ~SIGN);
    }
    int n = (int) (x * PI32INV + Double.longBitsToDouble(HALF_BITS | (bits & SIGN)));
    // s_cos.S adds 1865232 (16 mod 64) to N for the table index and reduces by N itself.
    return sum(x, n, ((n + 1865232) & 63) << 2);
  }

  /**
   * The rest of both main paths, which differ only in the table entry {@code e}, the index of
   * its first double. {@code s_cos.S} writes the final additions in another order, which is the
   * same value: each addition's two operands are the same two doubles.
   */
  private static double sum(double x, int n, int e) {
    double nd = n;
    double m1 = nd * P_1;
    double m2 = nd * P_2;
    double m3 = nd * P_3;
    double r1 = x - m1;
    double r = r1 - m2;
    double c1 = r1 - r;
    double c2 = c1 - m2;
    double negC = m3 - c2;
    double chl = CTABLE[e];
    double shi = CTABLE[e + 1];
    double slo = CTABLE[e + 2];
    double sigma = CTABLE[e + 3];
    // The polynomial's two lanes: lo is scaled by (C_hl + sigma) r^3, hi by S_hi r^2.
    double msc4Lo = (SC_4_LO * r1) * r;
    double msc4Hi = (SC_4_HI * r1) * r;
    double r2 = r * r;
    double r4 = r2 * r2;
    double sincosLo = (SC_2_LO * r2 + SC_1_LO) + ((msc4Lo + SC_3_LO) * r4);
    double sincosHi = (SC_2_HI * r2 + SC_1_HI) + ((msc4Hi + SC_3_HI) * r4);
    double chlSigma = chl + sigma;
    double polsLo = sincosLo * ((chlSigma * r) * r2);
    double polsHi = sincosHi * (shi * r2);
    double corr = negC * (shi * r - chlSigma) + slo;
    double rs = sigma * r;
    double med = r * chl;
    double resInt = rs + shi;
    double resHi = med + resInt;
    double k2 = (shi - resInt) + rs;
    double k3 = (resInt - resHi) + med;
    double s = corr + k2;
    s = s + k3;
    s = s + polsLo;
    s = s + polsHi;
    return resHi + s;
  }


  /** Planted faults, one per kind of mistake the bit-identity tests must catch. */
  enum Fault {
    NONE,
    /** The second part of pi/32 one ulp off: a constant's last bit. */
    CONSTANT_OFF_BY_ONE_ULP,
    /** The compensated sums' low parts swapped: {@code rs} and {@code med} change places. */
    SWAPPED_SUM,
    /** A multiply and an add fused, which the assembly does not do. */
    FUSED_MULTIPLY_ADD
  }

  /** The high words of the window's ends, and of the first normal number. */
  static final int HX_WINDOW_END = 0x40F6_0000;
  static final int HX_WINDOW_START = 0x3030_0000;
  static final int HX_NORMAL = 0x0010_0000;

  /** {@code 1865232 mod 64}: {@code s_cos.S} adds 1865232 to {@code N} to index the table. */
  private static final long COS_SHIFT = 16;

  private static final long TABLE_MASK = 63;

  private final VarkaMathPort frame;

  VarkaMathIntelSinCos(VarkaMathPort frame) {
    this.frame = frame;
  }

  /** {@code Math.sin(x)} in every lane of the double node {@code x}, bit for bit on x86. */
  VarkaVectorIR sin(VarkaVectorIR x, Fault fault) {
    return port(MathFn.SIN, x, fault);
  }

  /** {@code Math.cos(x)} in every lane of the double node {@code x}, bit for bit on x86. */
  VarkaVectorIR cos(VarkaVectorIR x, Fault fault) {
    return port(MathFn.COS, x, fault);
  }

  /**
   * {@code Math.sin(x)} or {@code Math.cos(x)} as a shape dispatch (VARKA-774, in the form of
   * {@link VarkaMathPort#sinhDispatched}): the main path alone in every lane, and the call over
   * every lane outside the window {@code 2^-252 <= |x| < 90112}: the tiny arms, NaN and the
   * infinities, which {@link MathFinish} makes only where one is. The body is the main path
   * and the finish's one compare, so the tree holds the call sites of one path, where the
   * blended form's 107 passed the budget of 93.
   */
  VarkaVectorIR dispatched(MathFn fn, VarkaVectorIR x) {
    requireDouble(fn, x);
    VarkaVectorIR bits = VarkaMathPort.bits(x);
    VarkaVectorIR absBits = frame.absBits(bits);
    Cond outside = new Or(frame.hiBelow(absBits, HX_WINDOW_START),
        frame.hiAtLeast(absBits, HX_WINDOW_END));
    return MathFinish.unary(fn, VarkaMathPort.at(outside, LaneType.DOUBLE),
        mainPath(fn, x, bits, Fault.NONE), x);
  }

  private static void requireDouble(MathFn fn, VarkaVectorIR x) {
    if (x.laneType() != LaneType.DOUBLE) {
      throw VarkaErrors.illegalArgument(fn + " takes a DOUBLE operand, not " + x.laneType());
    }
  }

  private VarkaVectorIR port(MathFn fn, VarkaVectorIR x, Fault fault) {
    requireDouble(fn, x);
    VarkaVectorIR bits = VarkaMathPort.bits(x);
    VarkaVectorIR absBits = frame.absBits(bits);
    VarkaVectorIR main = mainPath(fn, x, bits, fault);
    VarkaVectorIR body;
    if (fn == MathFn.SIN) {
      // Zero and subnormals (exponent field zero): x * 0.111...1; the other tiny values:
      // 2^-55 * (2^55 * x - x).
      VarkaVectorIR scaled = mul(sub(mul(frame.lit(TWO_POW_55), x), x), frame.lit(TWO_POW_M55));
      VarkaVectorIR tiny = blend(frame.hiBelow(absBits, HX_NORMAL),
          mul(x, frame.lit(ALL_ONES)), scaled);
      body = blend(frame.hiBelow(absBits, HX_WINDOW_START), tiny, main);
    } else {
      // Below the window: 1 - |x|.
      body = blend(frame.hiBelow(absBits, HX_WINDOW_START),
          sub(frame.lit(ONE), VarkaMathPort.fromBits(absBits)), main);
    }
    return MathFinish.unary(fn,
        VarkaMathPort.at(frame.hiAtLeast(absBits, HX_WINDOW_END), LaneType.DOUBLE), body, x);
  }

  /** The main path: the reduction, the four table columns and the sum of four parts. */
  private VarkaVectorIR mainPath(MathFn fn, VarkaVectorIR x, VarkaVectorIR bits, Fault fault) {
    // N = trunc(x*32/pi + copysign(0.5, x)): one D2I, and N as a double by one I2D.
    VarkaVectorIR half = VarkaMathPort.fromBits(new BitOp(BitOpKind.OR,
        new BitOp(BitOpKind.AND, bits, frame.lit(Long.MIN_VALUE)),
        frame.lit(HALF_BITS)));
    VarkaVectorIR n = new ConvertLane(add(mul(x, frame.lit(PI32INV)), half), LaneType.INT);
    VarkaVectorIR nd = new ConvertLane(n, LaneType.DOUBLE);
    double p2 = fault == Fault.CONSTANT_OFF_BY_ONE_ULP ? Math.nextUp(P_2) : P_2;
    VarkaVectorIR m1 = mul(nd, frame.lit(P_1));
    VarkaVectorIR m2 = mul(nd, frame.lit(p2));
    VarkaVectorIR m3 = mul(nd, frame.lit(P_3));
    VarkaVectorIR r1 = sub(x, m1);
    VarkaVectorIR r = sub(r1, m2);
    VarkaVectorIR negC = sub(m3, sub(sub(r1, r), m2));
    // The index, N mod 64 (for cos (N + 16) mod 64), in range on every lane by its mask.
    VarkaVectorIR wide = new WidenLane(n);
    if (fn == MathFn.COS) {
      wide = add(wide, frame.lit(COS_SHIFT));
    }
    VarkaVectorIR index = new NarrowLane(
        new BitOp(BitOpKind.AND, wide, new WordConst(TABLE_MASK)));
    VarkaVectorIR chl = column(index, 0);
    VarkaVectorIR shi = column(index, 1);
    VarkaVectorIR slo = column(index, 2);
    VarkaVectorIR sigma = column(index, 3);
    // The polynomial's two lanes: lo is scaled by (C_hl + sigma) r^3, hi by S_hi r^2.
    VarkaVectorIR r2 = mul(r, r);
    VarkaVectorIR r4 = mul(r2, r2);
    VarkaVectorIR msc4Lo = mul(mul(frame.lit(SC_4_LO), r1), r);
    VarkaVectorIR msc4Hi = mul(mul(frame.lit(SC_4_HI), r1), r);
    VarkaVectorIR psc3Lo = add(msc4Lo, frame.lit(SC_3_LO));
    VarkaVectorIR psc3Hi = add(msc4Hi, frame.lit(SC_3_HI));
    VarkaVectorIR sincosLo = add(add(mul(frame.lit(SC_2_LO), r2), frame.lit(SC_1_LO)),
        mul(psc3Lo, r4));
    VarkaVectorIR sincosHi = add(add(mul(frame.lit(SC_2_HI), r2), frame.lit(SC_1_HI)),
        mul(psc3Hi, r4));
    VarkaVectorIR chlSigma = add(chl, sigma);
    VarkaVectorIR polsLo = mul(sincosLo, mul(mul(chlSigma, r), r2));
    VarkaVectorIR scaleHi = mul(shi, r2);
    VarkaVectorIR polsHi = mul(sincosHi, scaleHi);
    // The correction (-c) * (-d) + S_lo.
    VarkaVectorIR corr = add(mul(negC, sub(mul(shi, r), chlSigma)), slo);
    // The two compensated sums, their low parts joining the rest in the assembly's order.
    VarkaVectorIR rs = mul(sigma, r);
    VarkaVectorIR med = mul(r, chl);
    VarkaVectorIR resInt = add(rs, shi);
    VarkaVectorIR resHi = add(med, resInt);
    boolean swapped = fault == Fault.SWAPPED_SUM;
    VarkaVectorIR k2 = add(sub(shi, resInt), swapped ? med : rs);
    VarkaVectorIR k3 = add(sub(resInt, resHi), swapped ? rs : med);
    VarkaVectorIR s = add(corr, k2);
    s = add(s, k3);
    s = add(s, polsLo);
    s = fault == Fault.FUSED_MULTIPLY_ADD ? new Fma(sincosHi, scaleHi, s) : add(s, polsHi);
    return add(resHi, s);
  }

  /** Column {@code c} of the table, {@code C_hl}, {@code S_hi}, {@code S_lo} or sigma. */
  private static VarkaVectorIR column(VarkaVectorIR index, int c) {
    double[] values = new double[64];
    for (int j = 0; j < values.length; j++) {
      values[j] = CTABLE[4 * j + c];
    }
    return TableLookup.of(index, values);
  }
}
