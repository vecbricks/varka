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
// Row 798, "Other forms that lose at two lanes": whether `signum` over a double at two lanes has
// a form C2 lowers there. maskForm is a reduced form of the kernel's (one test(IS_NAN), two
// compares, or, blend; the kernel has four tests and three compares). longForm uses no
// VectorMask: long-lane and/or/neg/sub/shift only. Not Varka code (no Arrow, no MemorySegment);
// run with --add-modules jdk.incubator.vector -XX:UseAVX=2 -XX:MaxVectorSize=16, and
// -XX:+PrintIntrinsics to read what C2 declines. longForm is checked bit for bit against
// Math.signum on the edge values and a seeded random draw; maskForm is checked the same way.
import jdk.incubator.vector.*;

/** Signum at two double lanes: a reduced mask form against a long-lane mask-free form. */
public class SignumTwoLane798 {
  static final VectorSpecies<Double> D = DoubleVector.SPECIES_128;
  static final VectorSpecies<Long> L = LongVector.SPECIES_128;

  static void maskForm(double[] x, double[] out) {
    DoubleVector one = DoubleVector.broadcast(D, 1.0), neg = DoubleVector.broadcast(D, -1.0);
    DoubleVector zero = DoubleVector.broadcast(D, 0.0);
    for (int i = 0; i < D.loopBound(x.length); i += 2) {
      DoubleVector v = DoubleVector.fromArray(D, x, i);
      VectorMask<Double> keep =
          v.test(VectorOperators.IS_NAN).or(v.compare(VectorOperators.EQ, zero));
      VectorMask<Double> lt = v.compare(VectorOperators.LT, zero);
      DoubleVector r = one.blend(neg, lt).blend(v, keep);
      r.intoArray(out, i);
    }
  }

  static void longForm(double[] x, double[] out) {
    final long MAXB = Long.MAX_VALUE, INF = 0x7ff0000000000000L, SIGN = Long.MIN_VALUE;
    final long ONE = 0x3ff0000000000000L;
    for (int i = 0; i < D.loopBound(x.length); i += 2) {
      LongVector b = DoubleVector.fromArray(D, x, i).reinterpretAsLongs();
      LongVector a = b.and(MAXB);
      // 1 where |x| is nonzero: (a | -a) >>> 63 ; 1 where NaN: (INF - a) >>> 63
      LongVector nz = a.or(a.neg()).lanewise(VectorOperators.LSHR, 63);
      LongVector nan = LongVector.broadcast(L, INF).sub(a).lanewise(VectorOperators.LSHR, 63);
      LongVector m = nz.and(nan.not()).neg();           // all ones where the result is +-1
      LongVector pm = b.and(SIGN).or(ONE).and(m);        // copysign(1.0, x) where m
      LongVector r = b.and(m.not()).or(pm);
      r.reinterpretAsDoubles().intoArray(out, i);
    }
  }

  public static void main(String[] a) {
    int n = 1 << 20;
    double[] x = new double[n], o1 = new double[n], o2 = new double[n];
    double[] edge = {0.0, -0.0, 1.5, -1.5, Double.NaN, Double.longBitsToDouble(0x7ff8000000000123L),
        Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.MIN_VALUE, -Double.MIN_VALUE,
        Double.MAX_VALUE, -Double.MAX_VALUE, Double.longBitsToDouble(0xfff0000000000001L)};
    java.util.Random r = new java.util.Random(1);
    for (int i = 0; i < n; i++) {
      x[i] = i < edge.length * 2 ? edge[i % edge.length] : (r.nextInt(100003) / 7.0 - 7000.25);
    }
    longForm(x, o2);
    maskForm(x, o1);
    int bad = 0;
    int badMask = 0;
    for (int i = 0; i < n; i++) {
      long e = Double.doubleToRawLongBits(Math.signum(x[i]));
      if (Double.doubleToRawLongBits(o2[i]) != e && bad++ < 5) {
        System.out.println("longForm diff at " + i + " " + x[i]);
      }
      if (Double.doubleToRawLongBits(o1[i]) != e) {
        badMask++;
      }
    }
    System.out.println("bit-exact vs Math.signum on " + n + " values: longForm bad=" + bad
        + ", maskForm bad=" + badMask);
    for (int rep = 0; rep < 3; rep++) {
      long t = System.nanoTime(); for (int k = 0; k < 20; k++) maskForm(x, o1);
      double m1 = (System.nanoTime() - t) / (20.0 * n);
      t = System.nanoTime(); for (int k = 0; k < 20; k++) longForm(x, o2);
      double m2 = (System.nanoTime() - t) / (20.0 * n);
      System.out.printf("ns/elt: maskForm %.2f  longForm %.2f%n", m1, m2);
    }
  }
}
