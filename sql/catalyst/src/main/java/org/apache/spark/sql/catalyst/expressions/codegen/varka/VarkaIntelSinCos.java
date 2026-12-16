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

import java.util.function.DoubleUnaryOperator;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.MathFn;

/**
 * Intel's {@code sin} and {@code cos} for x86_64 as scalar Java, the operation order of {@code
 * s_sin.S} and {@code s_cos.S} (VARKA-774): the twin the start-up probe ({@link VarkaMathProbe})
 * holds against {@code Math} on the running JVM, and the oracle the vector port's tests hold the
 * kernel to beside {@code Math}. On an x86 JDK 25 each result is {@code Math}'s, bit for bit; on
 * other hosts {@code Math.sin} is another algorithm and nothing here applies.
 *
 * <p>The main path, {@code 2^-252 <= |x| < 90112}, reduces {@code x = N*(pi/32) + r} with three
 * parts of pi/32 and sums four parts picked by {@code N mod 64}, two of them by compensated
 * sums, every operation a separately rounded add, subtract or multiply in the assembly's order,
 * with no fused multiply-add. Below the window the files return a scaled {@code x} ({@code sin})
 * or {@code 1 - |x|} ({@code cos}); {@code |x| >= 90112}, NaN and the infinities (a
 * Payne-Hanek loop in the assembly) are {@code Math}'s call.
 */
final class VarkaIntelSinCos {
  private static final long SIGN = Long.MIN_VALUE;

  /** The assembly's window test: {@code (high word & 0x7fff0000) - 0x30300000}, unsigned. */
  private static final int WINDOW_LOW = 0x3030_0000;

  /** The window's width in the same units: {@code 2^-252 <= |x| < 90112}. */
  private static final int WINDOW_SIZE = 281346048;

  private VarkaIntelSinCos() {}

  /** The probes of the running JVM, run once, when the first compile asks (VARKA-774.md 3.4). */
  private static final class Probes {
    static final VarkaMathProbe.Verdict SIN = probe(VarkaIntelSinCos::sin, Math::sin);
    static final VarkaMathProbe.Verdict COS = probe(VarkaIntelSinCos::cos, Math::cos);

    private static VarkaMathProbe.Verdict probe(DoubleUnaryOperator port,
        DoubleUnaryOperator math) {
      return VarkaMathProbe.probe(System.getProperty("os.arch"), port, math,
          VarkaMathProbe.sinCosInputs());
    }
  }

  /**
   * Whether the port of {@code fn} ({@code SIN} or {@code COS}) may stand for {@code Math}'s call
   * on the running JVM: the twin and {@code Math} gave the same bits on every probe input.
   */
  static boolean probeSaysPort(MathFn fn) {
    return (fn == MathFn.SIN ? Probes.SIN : Probes.COS).usePort();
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
    double y = x * PI32INV;
    y = y + Double.longBitsToDouble(Double.doubleToRawLongBits(ONEHALF) | (bits & SIGN));
    int n = (int) y;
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
    double y = x * PI32INV;
    y = y + Double.longBitsToDouble(Double.doubleToRawLongBits(ONEHALF) | (bits & SIGN));
    int n = (int) y;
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
}
