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
 * {@code long_literal_divide.smt2}: the forms the compiler builds around the long lane's constant
 * division for a {@code BIGINT} divided by a literal (VARKA-30, part 30b1).
 */
final class VarkaLiteralDivideProofFile {

  private VarkaLiteralDivideProofFile() {
  }

  static String render() {
    if (VarkaDivisionNodes.ConstDivide.EXACT_DIVIDEND_BOUND != 1L << 52) {
      throw new IllegalStateException(
          "long_literal_divide.smt2 is stated for a dividend bound of 2^52; restate it");
    }
    return LICENSE + """
        ; div, % and pmod of a BIGINT l by a literal c, the forms VarkaNodeCompiler.longDivide
        ; builds around the constant division (VARKA-30, part 30b1), over 64-bit vectors, whose
        ; operators are Java's on a long:
        ;
        ;   +-2^k, over every l:  y = l + ((l >> 63) & (2^k - 1))
        ;                         div = y >> k          % = l - (y & -2^k)
        ;   |c| >= 2^52, over |l| < 2^52:  div = 0      % = l
        ;   Long.MIN_VALUE:       div = l == c ? 1 : 0  % = l == c ? 0 : l
        ;   pmod, r = l % c:      c = 2^k: l & (2^k - 1)
        ;                         c > 0: r + (c & (r >> 63))
        ;                         c >= -2^62: r
        ;                         below it, t = r + c and u = t + c, both wrapped:
        ;                           r < 0 && t >= 0 ? (u >= 0 ? u : t) : r
        ;
        ; A remainder is stated by what defines it, not computed: the one value of the dividend's
        ; sign, or 0, below the divisor in magnitude and a multiple of it away. The division itself,
        ; for every other c, is long_divide.smt2's. The file declares ALL so that the prelude, which
        ; it does not use, can be inserted.
        """ + rendered("ALL") + """

        (define-fun ld.mag ((v (_ BitVec 64))) (_ BitVec 64) (ite (bvslt v (_ bv0 64)) (bvneg v) v))
        ; r is the remainder of a dividend of a's sign by c, once a - r is a multiple of c.
        (define-fun ld.rem ((r (_ BitVec 64)) (a (_ BitVec 64)) (c (_ BitVec 64))) Bool
          (and (bvult (ld.mag r) (ld.mag c))
               (or (= r (_ bv0 64)) (= (bvslt r (_ bv0 64)) (bvslt a (_ bv0 64))))))
        (declare-const l (_ BitVec 64))
        (declare-const c (_ BitVec 64))
        (declare-const r (_ BitVec 64))
        (declare-const k (_ BitVec 64))
        (define-fun p () (_ BitVec 64) (bvshl (_ bv1 64) k))
        (define-fun y () (_ BitVec 64)
          (bvadd l (bvand (bvashr l (_ bv63 64)) (bvsub p (_ bv1 64)))))
        (define-fun q () (_ BitVec 64) (bvashr y k))
        (define-fun m () (_ BitVec 64) (bvsub l (bvand y (bvneg p))))
        (define-fun t () (_ BitVec 64) (bvadd r c))
        (define-fun u () (_ BitVec 64) (bvadd t c))

        (echo "2^k, k from 1 to 62: l = q * 2^k + m, unwrapped, m the remainder: expect unsat")
        (push 1)
        (assert (and (bvule (_ bv1 64) k) (bvule k (_ bv62 64))))
        (assert (not (and (= (bvadd (bvshl q k) m) l) (= (bvashr (bvshl q k) k) q) (ld.rem m l p))))
        (check-sat)
        (pop 1)

        (echo "the same shift without the move toward zero floors: expect sat")
        (push 1)
        (assert (and (bvule (_ bv1 64) k) (bvule k (_ bv62 64))))
        (assert (not (ld.rem (bvsub l (bvand l (bvneg p))) l p)))
        (check-sat)
        (pop 1)

        (echo "|l| < 2^52 <= |c|: l is its own remainder, so the quotient is 0: expect unsat")
        (push 1)
        (assert (bvult (ld.mag l) (_ bv4503599627370496 64)))
        (assert (bvuge (ld.mag c) (_ bv4503599627370496 64)))
        (assert (not (ld.rem l l c)))
        (check-sat)
        (pop 1)

        (echo "Long.MIN_VALUE: every other l is its own remainder: expect unsat")
        (push 1)
        (assert (= c (bvshl (_ bv1 64) (_ bv63 64))))
        (assert (not (or (= l c) (ld.rem l l c))))
        (check-sat)
        (pop 1)

        (echo "pmod by 2^k is l & (2^k - 1), m or below 0 m + 2^k: expect unsat")
        (push 1)
        (assert (and (bvule (_ bv1 64) k) (bvule k (_ bv62 64))))
        (assert (not (= (bvand l (bvsub p (_ bv1 64))) (ite (bvslt m (_ bv0 64)) (bvadd m p) m))))
        (check-sat)
        (pop 1)

        (echo "pmod by c > 0: r, or below 0 r + c, its own remainder: expect unsat")
        (push 1)
        (assert (and (bvsgt c (_ bv0 64)) (bvult (ld.mag r) (ld.mag c))))
        (define-fun v () (_ BitVec 64) (bvadd r (bvand c (bvashr r (_ bv63 64)))))
        (assert (not (ite (bvslt r (_ bv0 64)) (and (= v t) (ld.rem v t c)) (= v r))))
        (check-sat)
        (pop 1)

        (echo "pmod by -2^62 <= c < 0, r < 0: r + c does not wrap, its remainder r: expect unsat")
        (push 1)
        (assert (and (bvslt c (_ bv0 64)) (bvsge c (bvneg (_ bv4611686018427387904 64)))))
        (assert (and (bvslt r (_ bv0 64)) (bvult (ld.mag r) (ld.mag c))))
        (assert (not (and (bvslt t (_ bv0 64)) (bvsle t c) (= (bvsub t c) r) (ld.rem r t c))))
        (check-sat)
        (pop 1)

        (echo "one below -2^62 the sum can wrap: expect sat")
        (push 1)
        (assert (= c (bvneg (_ bv4611686018427387905 64))))
        (assert (and (bvslt r (_ bv0 64)) (bvult (ld.mag r) (ld.mag c))))
        (assert (bvsge t (_ bv0 64)))
        (check-sat)
        (pop 1)

        (echo "pmod by c < -2^62, r < 0: the two blends are the remainder of t by c: expect unsat")
        (push 1)
        (assert (bvslt c (bvneg (_ bv4611686018427387904 64))))
        (assert (bvult (ld.mag r) (ld.mag c)))
        (define-fun w () (_ BitVec 64) (ite (and (bvslt r (_ bv0 64)) (bvsge t (_ bv0 64)))
          (ite (bvsge u (_ bv0 64)) u t) r))
        (assert (not (=> (bvslt r (_ bv0 64))
          (and (ld.rem w t c) (or (= w t) (= w (bvsub t c)) (= w u))
               (ite (bvslt t (_ bv0 64)) (bvsge w t) (bvsle w t))))))
        (check-sat)
        (pop 1)
        """;
  }
}
