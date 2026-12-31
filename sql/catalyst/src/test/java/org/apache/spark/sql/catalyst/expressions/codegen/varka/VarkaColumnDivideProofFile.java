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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaProofFiles.LICENSE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaProofFiles.rendered;

/**
 * {@code long_column_divide.smt2}: the quotient of two {@code BIGINT} columns
 * ({@link VarkaLongDivideLowering}, VARKA-30, part 30b2).
 */
final class VarkaColumnDivideProofFile {

  private VarkaColumnDivideProofFile() {
  }

  static String render() {
    if (VarkaLongDivideLowering.TWO_52 != 0x1p52
        || VarkaLongDivideLowering.THREE_2_51 != 3 * 0x1p51) {
      throw new IllegalStateException("long_column_divide.smt2 is stated for 2^52 and 3 * 2^51; "
          + "restate it");
    }
    return LICENSE + """
        ; The quotient of two BIGINT columns, after Monniaux and Pain's Algorithm 2 (VARKA-30, part
        ; 30b2), as VarkaLongDivideLowering emits it, with no mask. Per lane, a and b
        ; the magnitudes of the dividend and the divisor, b not 0, each at most 2^63, read unsigned:
        ;
        ;   double r0 = 1f / (float) b;                      L2D and its abs, D2F, div, F2D
        ;   double r  = fma(fma(-b, r0, 1), r0, r0);
        ;   long   q1 = (long) ((a * r0 + 2^52) - 2^52);     mul, add, sub, D2L
        ;   long   r1 = a - b * q1;
        ;   long   q3 = bits(r1 * r + 3 * 2^51) - bits(3 * 2^51);
        ;   long   r3 = r1 - b * q3;                         q = q1 + q3 + (r3 >> 63)
        ;
        ; An operation of binary64 multiplies its exact answer by a factor within u = 2^-53 of 1,
        ; and one of binary32 by a factor within 2^-24; every value here is 0 or normal. z = a / b,
        ; p = b * r0, and the reals are otherwise named as above. The sums that round to an integer
        ; are exact but for that: q1 is an integer within 1/2 of a * r0 below 2^52 and within a
        ; factor of 1 +- 2u above, and q3 one within 1/2 of r1 * r, which is below 2^51.
        ;
        ; The file declares ALL so that the prelude, which it does not use, can be inserted.
        """ + rendered("ALL") + """

        (define-fun u () Real (/ 1.0 9007199254740992.0))
        (define-fun near ((x Real) (e Real)) Bool (and (<= (- 1.0 e) x) (<= x (+ 1.0 e))))
        (define-fun d0 () Real (/ 1025.0 8589934592.0))
        (define-fun d1 () Real (/ 1.0 35184372088832.0))
        (define-fun d2 () Real (/ 1026.0 8589934592.0))
        (define-fun p63 () Real 9223372036854775808.0)
        (define-fun half ((h Real)) Bool (and (<= (/ (- 1.0) 2.0) h) (<= h (/ 1.0 2.0))))

        (echo "b * r0 is within d0 = 2^-23 * (1 + 2^-10) of 1: expect unsat")
        (push 1)
        (declare-const p Real) (declare-const e1 Real)
        (declare-const e2 Real) (declare-const e3 Real)
        (assert (and (near e1 u) (near e2 (/ 1.0 16777216.0)) (near e3 (/ 1.0 16777216.0))))
        (assert (= (* p (* e1 e2)) e3))
        (assert (not (near p d0)))
        (check-sat)
        (pop 1)

        (echo "the first FMA is 1 - b * r0 within 4u: expect unsat")
        (push 1)
        (declare-const p Real) (declare-const e1 Real) (declare-const e2 Real)
        (assert (and (near p d0) (near e1 u) (near e2 u)))
        (define-fun s () Real (- (* (- 1.0 (* p e1)) e2) (- 1.0 p)))
        (assert (not (and (<= (* (- 4.0) u) s) (<= s (* 4.0 u)))))
        (check-sat)
        (pop 1)

        (echo "so b * r is within d1 = 2^-45 of 1: expect unsat")
        (push 1)
        (declare-const d Real) (declare-const s Real) (declare-const e Real)
        (assert (and (near (+ 1.0 d) d0) (<= (* (- 4.0) u) s) (<= s (* 4.0 u)) (near e u)))
        (assert (not (near (* (* (+ 1.0 d) (+ (- 1.0 d) s)) e) d1)))
        (check-sat)
        (pop 1)

        (echo "the float reciprocal alone is not: expect sat")
        (push 1)
        (declare-const p Real)
        (assert (and (near p d0) (not (near p d1))))
        (check-sat)
        (pop 1)

        (echo "a * r0 is a / b by a factor within d2 = 2^-23 * (1 + 2^-9) of 1: expect unsat")
        (push 1)
        (declare-const p Real) (declare-const e1 Real)
        (declare-const e2 Real) (declare-const e3 Real)
        (assert (and (near p d0) (near e1 u) (near e2 u) (near e3 (* 2.0 u))))
        (assert (not (near (* p (* e1 (* e2 e3))) d2)))
        (check-sat)
        (pop 1)

        (echo "for 2 <= b, r1 does not wrap and r1 / b is below 2^29 * 1026 + 1: expect unsat")
        (push 1)
        (declare-const a Real) (declare-const b Real) (declare-const z Real)
        (declare-const f Real) (declare-const h Real)
        (assert (and (<= 0.0 a) (<= a p63) (<= 2.0 b) (<= b p63) (= (* z b) a)
          (near f d2) (half h)))
        (define-fun w () Real (- (* z (- 1.0 f)) h))
        (assert (not (and (< (* b w) p63) (< (- p63) (* b w))
          (< w 550829555713.0) (< (- 550829555713.0) w))))
        (check-sat)
        (pop 1)

        (echo "for b = 1, q1 is a rounded, or 2^63 - 1 for 2^63, so r1 is small: expect unsat")
        (push 1)
        (declare-const a Real) (declare-const e Real) (declare-const e2 Real)
        (assert (and (<= 0.0 a) (<= a p63) (near e u) (near e2 (* 2.0 u))))
        (assert (not (and (< (- a (* a (* e e2))) 4096.0) (< (- 4096.0) (- a (* a (* e e2)))))))
        (check-sat)
        (pop 1)

        (echo "q3 is less than 1 from r1 / b, and r1 * r below 2^51: expect unsat")
        (push 1)
        (declare-const w Real) (declare-const e1 Real) (declare-const e2 Real)
        (declare-const f Real) (declare-const h Real)
        (assert (and (< w 550829555713.0) (< (- 550829555713.0) w)))
        (assert (and (near e1 u) (near f d1) (near e2 u) (half h)))
        (define-fun x () Real (* w (* e1 (* f e2))))
        (assert (not (and (< (- 1.0) (- w (+ x h))) (< (- w (+ x h)) 1.0)
          (< x 2251799813685248.0) (< (- 2251799813685248.0) x))))
        (check-sat)
        (pop 1)

        (echo "with the float reciprocal in its place it is not: expect sat")
        (push 1)
        (declare-const w Real) (declare-const f Real)
        (assert (and (< w 550829555713.0) (< (- 550829555713.0) w) (near f d0)))
        (assert (< 1.0 (- w (* w f))))
        (check-sat)
        (pop 1)

        (echo "so -b < r3 < b, and one correction by its sign floors: expect unsat")
        (push 1)
        (declare-const a Int) (declare-const b Int) (declare-const q Int) (declare-const r3 Int)
        (assert (and (< 0 b) (= a (+ (* b q) r3)) (< (- b) r3) (< r3 b)))
        (define-fun c () Int (ite (< r3 0) 1 0))
        (define-fun m () Int (+ r3 (* c b)))
        (assert (not (and (<= 0 m) (< m b) (= a (+ (* b (- q c)) m)))))
        (check-sat)
        (pop 1)

        (echo "(q ^ s) - s with s = (x ^ y) >> 63 negates where the signs differ: expect unsat")
        (push 1)
        (declare-const x (_ BitVec 64)) (declare-const y (_ BitVec 64))
        (declare-const q (_ BitVec 64))
        (define-fun s () (_ BitVec 64) (bvashr (bvxor x y) (_ bv63 64)))
        (assert (not (= (bvsub (bvxor q s) s)
          (ite (= (bvslt x (_ bv0 64)) (bvslt y (_ bv0 64))) q (bvneg q)))))
        (check-sat)
        (pop 1)
        """;
  }
}
