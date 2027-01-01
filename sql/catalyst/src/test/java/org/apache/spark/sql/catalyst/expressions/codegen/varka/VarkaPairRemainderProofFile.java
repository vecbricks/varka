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
 * {@code pair_remainder.smt2}: the remainder of two 128-bit decimals, form E as
 * {@link VarkaPairRemainderLowering} emits it (VARKA-577) and form F as
 * {@link VarkaDecimalRemainderOps} runs it at two long lanes (VARKA-604).
 */
final class VarkaPairRemainderProofFile {

  private VarkaPairRemainderProofFile() {
  }

  /** The numbers the proof is stated for, one line a form, so that a moved one names itself. */
  private static final String STATED =
      "shrink 0x1.ffffffffffffp-1, rounds 3, fixes 2, chunks 4330000000000000 0x1.0p52 0x1.0p104, "
          + "masks ffffffff ffffffffff fffffffffffff";

  private static void requireStated(String form, double shrink, int rounds, int fixes,
      long exponent, double two52, double two104, long... masks) {
    String code = "shrink " + Double.toHexString(shrink) + ", rounds " + rounds + ", fixes "
        + fixes + ", chunks " + Long.toHexString(exponent) + " " + Double.toHexString(two52)
        + " " + Double.toHexString(two104) + ", masks";
    for (long mask : masks) {
      code += " " + Long.toHexString(mask);
    }
    if (!code.equals(STATED)) {
      throw new IllegalStateException("pair_remainder.smt2 is stated for " + STATED + ", and "
          + form + " has " + code + "; restate it");
    }
  }

  static String render() {
    requireStated("form E", VarkaPairRemainderLowering.SHRINK, VarkaPairRemainderLowering.ROUNDS,
        VarkaPairRemainderLowering.FIXES, VarkaPairRemainderLowering.EXP52,
        VarkaPairRemainderLowering.TWO52, VarkaPairRemainderLowering.TWO104,
        VarkaPairRemainderLowering.MASK32, VarkaPairRemainderLowering.MASK40,
        VarkaPairRemainderLowering.MASK52);
    requireStated("form F", VarkaDecimalRemainderOps.SHRINK, VarkaDecimalRemainderOps.ROUNDS,
        VarkaDecimalRemainderOps.FIXES, VarkaDecimalRemainderOps.EXP52,
        VarkaDecimalRemainderOps.TWO52, VarkaDecimalRemainderOps.TWO104,
        VarkaDecimalRemainderOps.MASK32, VarkaDecimalRemainderOps.MASK40,
        VarkaDecimalRemainderOps.MASK52);
    return LICENSE + """
        ; The remainder of two 128-bit decimals, x % y and pmod(x, y), each value two 64-bit words
        ; (VARKA-577.md 3.1): form E, which VarkaPairRemainderLowering emits with masks, and form F,
        ; the same values with no mask, which VarkaDecimalRemainderOps runs at two long lanes
        ; (VARKA-604). Per lane, for x and y within +-(2^127 - 1):
        ;
        ;   r = |x|;  b = |y|, or 1 where y is 0
        ;   i = (1 / double(b)) * (1 - 2^-49)
        ;   three times:  q = floor(double(r) * i);  r = r - q * b
        ;   twice:        if (r >= b) r = r - b
        ;   r with the sign of x, 0 where y is 0;  pmod: r + y where r < 0 and y > 0
        ;
        ; The file goes from the rounding errors to the bound on r, then through the words, then to
        ; Spark's definition. An operation of binary64 on non-negative numbers gives its exact
        ; answer within a factor of u = 2^-53: every value here is 0 or normal. That, and that a
        ; chunk less 2^52 is exact, being an integer below 2^53, are IEEE 754's and are not stated.
        ; Each word claim is for every lane value within the range its check asserts, if it asserts
        ; one; "E" and "F" in a label name the form it is about.
        ;
        ; A "fault" is a check that expects sat: the claim before it with one step of the code left
        ; out or changed. "The bound" is one that shows where a claim stops holding.
        """ + rendered("ALL") + """

        (define-sort W () (_ BitVec 64))
        (define-sort P () (_ BitVec 128))
        (define-fun u () Real (/ 1.0 9007199254740992.0))
        (define-fun d () Real (* 24.0 u))
        (define-fun rounds ((x Real) (y Real)) Bool
          (and (<= (* (- 1.0 u) x) y) (<= y (* (+ 1.0 u) x))))
        (define-fun converted ((x Real)) Bool
          (and (<= (- 1.0 (* 2.0 u)) x) (<= x (+ 1.0 (* 2.0 u) (* u u)))))

        ; ---------------------------------------------------------------------------------------
        ; The estimate: below the quotient, and by less than a factor of d = 24u, under 2^-48.
        ; ---------------------------------------------------------------------------------------

        (echo "a double of a value from its chunks is within 2u + u^2 of it: expect unsat")
        (push 1)
        (declare-const top Real) (declare-const low Real)
        (declare-const s Real) (declare-const y Real)
        (assert (and (<= 0.0 top) (<= 0.0 low) (rounds top s) (rounds (+ s low) y)))
        (define-fun v () Real (+ top low))
        (assert (not (and (<= (* (- 1.0 (* 2.0 u)) v) y)
          (<= y (* (+ 1.0 (* 2.0 u) (* u u)) v)))))
        (check-sat)
        (pop 1)

        ; With double(b) = b * f and double(r) = r * g, the estimate is r / b times e below.
        (push 1)
        (declare-const f Real) (declare-const g Real) (declare-const inv Real)
        (declare-const i0 Real) (declare-const i1 Real) (declare-const e Real)
        (assert (and (converted f) (converted g) (= (* inv f) 1.0) (rounds inv i0)))
        (assert (rounds (* i1 g) e))

        (echo "the estimate is the quotient by a factor in (1 - d, 1): expect unsat")
        (push 1)
        (assert (rounds (* (- 1.0 (* 16.0 u)) i0) i1))
        (assert (not (and (< (- 1.0 d) e) (< e 1.0))))
        (check-sat)
        (pop 1)

        (echo "fault: with no shrink it can pass the quotient: expect sat")
        (push 1)
        (assert (= i1 i0))
        (assert (and (= f (- 1.0 u)) (= g (+ 1.0 u)) (= i0 inv)))
        (assert (< 1.0 e))
        (check-sat)
        (pop 1)

        (echo "the bound: with a shrink of 2^-51 these errors allow it: expect sat")
        (push 1)
        (assert (rounds (* (- 1.0 (* 4.0 u)) i0) i1))
        (assert (and (= f (- 1.0 (* 2.0 u))) (= g (+ 1.0 (* 2.0 u))) (= i0 (* inv (+ 1.0 u)))))
        (assert (= i1 (* (- 1.0 (* 4.0 u)) i0)))
        (assert (< 1.0 e))
        (check-sat)
        (pop 1)
        (pop 1)

        ; ---------------------------------------------------------------------------------------
        ; The rounds: r falls below 2b, and one correction leaves the remainder.
        ; ---------------------------------------------------------------------------------------

        (echo "a round leaves r - q * b in [0, d * r + b), its q * b within r: expect unsat")
        (push 1)
        (declare-const r Real) (declare-const b Real)
        (declare-const t Real) (declare-const q Real)
        (assert (and (<= 0.0 r) (<= 1.0 b) (<= 0.0 q)))
        (assert (and (<= (* (- 1.0 d) r) (* t b)) (<= (* t b) r)))
        (assert (and (<= q t) (< t (+ q 1.0))))
        (assert (not (and (<= 0.0 (* q b)) (<= (* q b) r) (< (- r (* q b)) (+ (* d r) b)))))
        (check-sat)
        (pop 1)

        (push 1)
        (declare-const b Int) (declare-const r0 Int) (declare-const r1 Int)
        (declare-const r2 Int) (declare-const r3 Int)
        ; r' < d * r + b, times 2^53.
        (define-fun round ((r Int) (s Int)) Bool
          (and (<= 0 s) (<= s r) (< (* 9007199254740992 s) (+ (* 24 r) (* 9007199254740992 b)))))
        (define-fun fix ((r Int)) Int (ite (< r b) r (- r b)))
        (assert (and (<= 1 b) (<= 0 r0) (< r0 170141183460469231731687303715884105728)))
        (assert (and (round r0 r1) (round r1 r2) (round r2 r3)))

        (echo "three rounds from |x| < 2^127 leave r < 2b: expect unsat")
        (push 1)
        (assert (not (< r3 (* 2 b))))
        (check-sat)
        (pop 1)

        (echo "so two corrections leave r < b, and so does one: expect unsat")
        (push 1)
        (assert (< r3 (* 2 b)))
        (assert (not (and (<= 0 (fix r3)) (< (fix r3) b) (= (fix (fix r3)) (fix r3)))))
        (check-sat)
        (pop 1)

        (echo "fault: with no correction r can be b: expect sat")
        (push 1)
        (assert (and (= b 7) (= r0 700) (= r1 7) (= r2 7)))
        (assert (not (< r3 b)))
        (check-sat)
        (pop 1)

        (echo "fault: two rounds and both corrections can leave b or more: expect sat")
        (push 1)
        (assert (and (= b 1) (= r0 170141183460469231731687303715884105727)))
        (assert (and (= r1 453347182355485940514816) (= r2 1000)))
        (assert (not (< (fix (fix r2)) b)))
        (check-sat)
        (pop 1)
        (pop 1)

        ; ---------------------------------------------------------------------------------------
        ; The words. A shift of a lane takes its count modulo 64.
        ; ---------------------------------------------------------------------------------------

        (define-fun shl ((v W) (n W)) W (bvshl v (bvand n (_ bv63 64))))
        (define-fun shr ((v W) (n W)) W (bvlshr v (bvand n (_ bv63 64))))
        (define-fun bit ((c Bool)) W (ite c (_ bv1 64) (_ bv0 64)))
        (define-fun zero () W (_ bv0 64))
        (define-fun low32 ((v W)) W (bvand v (_ bv4294967295 64)))
        (define-fun low52 ((v W)) W (bvand v (_ bv4503599627370495 64)))

        ; F's conditions, each 1 or 0, and its select by a word that is -1 or 0.
        (define-fun f.borrow ((x W) (y W) (s W)) W
          (bvlshr (bvor (bvand (bvnot x) y) (bvand (bvor (bvnot x) y) s)) (_ bv63 64)))
        (define-fun f.carry ((x W) (y W) (s W)) W
          (bvlshr (bvor (bvand x y) (bvand (bvor x y) (bvnot s))) (_ bv63 64)))
        (define-fun f.isZero ((v W)) W (bvlshr (bvnot (bvor v (bvneg v))) (_ bv63 64)))
        (define-fun f.select ((v W) (w W) (m W)) W (bvxor v (bvand (bvxor v w) m)))

        (declare-const xl W) (declare-const xh W)
        (declare-const yl W) (declare-const yh W)
        (define-fun x () P (concat xh xl))
        (define-fun y () P (concat yh yl))
        (define-fun xNeg () Bool (bvslt xh zero))
        (define-fun yNeg () Bool (bvslt yh zero))

        (echo "the chunks of a value below 2^127, each under 2^52, are the value: expect unsat")
        (push 1)
        (define-fun c0 () W (low52 xl))
        (define-fun c1 () W (bvor (shr xl (_ bv52 64))
          (shl (bvand xh (_ bv1099511627775 64)) (_ bv12 64))))
        (define-fun c2 () W (shr xh (_ bv40 64)))
        (define-fun wide ((v W)) P ((_ zero_extend 64) v))
        (assert (not xNeg))
        (assert (not (and (= (low52 c1) c1) (= (low52 c2) c2)
          (= x (bvadd (bvshl (wide c2) (_ bv104 128)) (bvshl (wide c1) (_ bv52 128)) (wide c0))))))
        (check-sat)
        (pop 1)

        (echo "a chunk under 2^52 or'ed onto the bits of 2^52 is the double 2^52 + c: expect unsat")
        (push 1)
        (define-fun c () W (low52 xl))
        (define-fun bits () W (bvor c (_ bv4841369599423283200 64)))
        (assert (not (and (= ((_ extract 63 52) bits) (_ bv1075 12)) (= (low52 bits) c))))
        (check-sat)
        (pop 1)

        ; The estimate's floor from its bits. A positive normal double is m * 2^k, k its biased
        ; exponent less 1075 and m its low 52 bits with 2^52 added (jdouble.fromBits in java.smt2);
        ; SMT-LIB's bvlshr, unlike a lane's shift, floors by 2^n for every count n.
        (push 1)
        (declare-const bits W)
        (define-fun k () W (bvsub (bvlshr bits (_ bv52 64)) (_ bv1075 64)))
        (define-fun below () Bool (bvslt k zero))
        (define-fun right () W (bvneg k))
        (define-fun clamped () W (ite (bvsgt right (_ bv63 64)) (_ bv63 64) right))
        (define-fun m () W (bvor (low52 bits) (_ bv4503599627370496 64)))
        (define-fun e.m () W (ite below (shr m clamped) m))
        (define-fun e.s () W (ite below zero k))
        (define-fun f.below () W (bvashr k (_ bv63 64)))
        (define-fun f.far () W (bvashr (bvsub (_ bv63 64) right) (_ bv63 64)))
        (define-fun f.m () W (f.select m (bvand (shr m right) (bvnot f.far)) f.below))
        (define-fun f.s () W (bvand k (bvnot f.below)))
        ; The estimate is below 2^127, whose biased exponent is 1023 + 127.
        (assert (bvult bits (bvshl (_ bv1150 64) (_ bv52 64))))

        (echo "E: the floor is m * 2^s with m < 2^53 and 0 <= s <= 74: expect unsat")
        (push 1)
        (assert (not (and (bvult e.m (_ bv9007199254740992 64)) (bvule e.s (_ bv74 64))
          (ite (bvsge k zero) (and (= e.m m) (= e.s k))
            (and (= e.m (bvlshr m right)) (= e.s zero))))))
        (check-sat)
        (pop 1)

        (echo "E: the floor of a zero estimate is 0: expect unsat")
        (push 1)
        (assert (= bits zero))
        (assert (not (= e.m zero)))
        (check-sat)
        (pop 1)

        (echo "F: the same m and s: expect unsat")
        (push 1)
        (assert (not (and (= f.m e.m) (= f.s e.s))))
        (check-sat)
        (pop 1)

        (echo "fault: the count not clamped to 63, a small estimate is not 0: expect sat")
        (push 1)
        (assert (= bits zero))
        (assert (not (= (shr m right) zero)))
        (check-sat)
        (pop 1)
        (pop 1)

        (echo "the product of two limbs is a 64-bit word: expect unsat")
        (push 1)
        (declare-const a Int) (declare-const b Int)
        (assert (and (<= 0 a) (< a 4294967296) (<= 0 b) (< b 4294967296)))
        (assert (not (and (<= 0 (* a b)) (<= (* a b) 18446744065119617025))))
        (check-sat)
        (pop 1)

        (echo "m * b is the limb products, weighted: expect unsat")
        (push 1)
        (declare-const m0 Int) (declare-const m1 Int)
        (declare-const b0 Int) (declare-const b1 Int)
        (declare-const b2 Int) (declare-const b3 Int)
        (assert (not (= (* (+ m0 (* 4294967296 m1)) (+ b0 (* 4294967296 b1)
            (* 18446744073709551616 b2) (* 79228162514264337593543950336 b3)))
          (+ (* m0 b0) (* 4294967296 (+ (* m0 b1) (* m1 b0)))
            (* 18446744073709551616 (+ (* m0 b2) (* m1 b1)))
            (* 79228162514264337593543950336 (+ (* m0 b3) (* m1 b2)))
            (* 340282366920938463463374607431768211456 (* m1 b3))))))
        (check-sat)
        (pop 1)

        ; The carries, over each product's high and low half and each column's.
        (push 1)
        (define-fun half ((v Int)) Bool (and (<= 0 v) (< v 4294967296)))
        (declare-const h00 Int) (declare-const l00 Int)
        (declare-const h01 Int) (declare-const l01 Int)
        (declare-const h10 Int) (declare-const l10 Int)
        (declare-const h02 Int) (declare-const l02 Int)
        (declare-const h11 Int) (declare-const l11 Int)
        (declare-const h03 Int) (declare-const l03 Int)
        (declare-const h12 Int) (declare-const l12 Int)
        (declare-const u1 Int) (declare-const v1 Int)
        (declare-const u2 Int) (declare-const v2 Int)
        (declare-const u3 Int) (declare-const v3 Int)
        (assert (and (half h00) (half l00) (half h01) (half l01) (half h10) (half l10) (half h02)
          (half l02) (half h11) (half l11) (half h03) (half l03) (half h12) (half l12)))
        (assert (and (half v1) (half v2) (half v3)))
        (define-fun c1 () Int (+ h00 l01 l10))
        (define-fun c2 () Int (+ h01 h10 l02 l11 u1))
        (define-fun c3 () Int (+ h02 h11 l03 l12 u2))
        (define-fun sum () Int (+ l00 (* 4294967296 (+ h00 l01 l10))
          (* 18446744073709551616 (+ h01 h10 l02 l11))
          (* 79228162514264337593543950336 (+ h02 h11 l03 l12 (* 4294967296 (+ h03 h12))))))
        (define-fun words () Int (+ l00 (* 4294967296 v1) (* 18446744073709551616 v2)
          (* 79228162514264337593543950336 v3)))
        (assert (and (= c1 (+ (* 4294967296 u1) v1)) (= c3 (+ (* 4294967296 u3) v3))))

        (echo "no column wraps, and the two words are m * b modulo 2^128: expect unsat")
        (push 1)
        (assert (= c2 (+ (* 4294967296 u2) v2)))
        (assert (not (and (< c1 18446744073709551616) (< c2 18446744073709551616)
          (< c3 18446744073709551616)
          (= sum (+ words (* 340282366920938463463374607431768211456 (+ h03 h12 u3)))))))
        (check-sat)
        (pop 1)

        (echo "fault: without the first column's carry they are not: expect sat")
        (push 1)
        (assert (= (- c2 u1) (+ (* 4294967296 u2) v2)))
        (assert (and (= h00 4294967295) (= l00 0) (= l01 4294967295) (= l10 4294967295)))
        (assert (and (= h01 0) (= h10 0) (= l02 0) (= l11 0) (= h02 0) (= h11 0) (= l03 0)))
        (assert (and (= l12 0) (= h03 0) (= h12 0)))
        (assert (not (= sum (+ words (* 340282366920938463463374607431768211456 (+ h03 h12 u3))))))
        (check-sat)
        (pop 1)
        (pop 1)

        ; The words as the code packs them: xl is the product m0 * b0, and xh, yl and yh are the
        ; columns.
        (push 1)
        (define-fun wide ((v W)) P ((_ zero_extend 64) v))
        (define-fun packed () P (bvadd (wide (low32 xl)) (bvshl (wide (low32 xh)) (_ bv32 128))
          (bvshl (wide (low32 yl)) (_ bv64 128)) (bvshl (wide (low32 yh)) (_ bv96 128))))
        (define-fun upper ((v W)) W (shl v (_ bv32 64)))

        (echo "the low halves masked, shifted and or'ed are that sum of words: expect unsat")
        (push 1)
        (assert (not (= packed
          (concat (bvor (low32 yl) (upper yh)) (bvor (low32 xl) (upper xh))))))
        (check-sat)
        (pop 1)

        (echo "fault: without the mask on m0 * b0 they are not: expect sat")
        (push 1)
        (assert (and (= xl (_ bv4294967296 64)) (= xh zero) (= yl zero) (= yh zero)))
        (assert (not (= packed (concat (bvor (low32 yl) (upper yh)) (bvor xl (upper xh))))))
        (check-sat)
        (pop 1)
        (pop 1)

        (echo "q * b = m * b * 2^s is below 2^127, so m * b is its own residue: expect unsat")
        (push 1)
        (declare-const mb Int) (declare-const power Int)
        (assert (and (<= 0 mb) (<= 1 power)))
        (assert (< (* mb power) 170141183460469231731687303715884105728))
        (assert (not (< mb 170141183460469231731687303715884105728)))
        (check-sat)
        (pop 1)

        ; The product's words moved left by s: the product is x here.
        (push 1)
        (declare-const s W)
        (assert (bvule s (_ bv74 64)))
        (define-fun moved () P (bvshl x ((_ zero_extend 64) s)))
        (define-fun low () W (shl xl s))
        (define-fun high () W
          (bvor (shl xh s) (shr (shr xl (_ bv1 64)) (bvadd (bvneg s) (_ bv63 64)))))
        (define-fun f.wide () W (bvneg (bvlshr s (_ bv6 64))))

        (echo "E: the words shifted by s, selected at 64 and up, are the pair's: expect unsat")
        (push 1)
        (define-fun past () Bool (bvsge s (_ bv64 64)))
        (assert (not (= moved (concat (ite past low high) (ite past zero low)))))
        (check-sat)
        (pop 1)

        (echo "F: and with its select: expect unsat")
        (push 1)
        (assert (not (= moved (concat (f.select high low f.wide) (bvand low (bvnot f.wide))))))
        (check-sat)
        (pop 1)

        (echo "fault: without the select a shift of 64 is a shift of 0: expect sat")
        (push 1)
        (assert (and (= s (_ bv64 64)) (= xh zero) (= xl (_ bv1 64))))
        (assert (not (= moved (concat high low))))
        (check-sat)
        (pop 1)
        (pop 1)

        ; r - q * b and r - b: r is x and the other is y.
        (push 1)
        (define-fun dl () W (bvsub xl yl))

        (echo "E: the difference of two pairs, its borrow an unsigned compare: expect unsat")
        (push 1)
        (assert (not (= (bvsub x y) (concat (bvsub (bvsub xh yh) (bit (bvult xl yl))) dl))))
        (check-sat)
        (pop 1)

        (echo "F: and its borrow from the top bits: expect unsat")
        (push 1)
        (assert (not (= (bvsub x y) (concat (bvsub (bvsub xh yh) (f.borrow xl yl dl)) dl))))
        (check-sat)
        (pop 1)

        (echo "fault: a signed compare of the low words is no borrow: expect sat")
        (push 1)
        (assert (and (= xh (_ bv1 64)) (= xl zero) (= yh zero) (= yl (bvnot zero))))
        (assert (not (= (bvsub x y) (concat (bvsub (bvsub xh yh) (bit (bvslt xl yl))) dl))))
        (check-sat)
        (pop 1)

        (define-fun fixed () P (ite (bvult x y) x (bvsub x y)))
        (echo "E: a correction is r - b where r >= b, for words below 2^127: expect unsat")
        (push 1)
        (assert (and (not xNeg) (not yNeg)))
        (define-fun ge () Bool (not (or (bvult xh yh) (and (= xh yh) (bvult xl yl)))))
        (assert (not (= fixed (concat
          (ite ge (bvsub (bvsub xh yh) (bit (bvult xl yl))) xh) (ite ge dl xl)))))
        (check-sat)
        (pop 1)

        (echo "F: and with r < b the borrow of the high words: expect unsat")
        (push 1)
        (assert (and (not xNeg) (not yNeg)))
        (define-fun dh () W (bvsub (bvsub xh yh) (f.borrow xl yl dl)))
        (define-fun ge () W (bvsub (f.borrow xh yh dh) (_ bv1 64)))
        (assert (not (= fixed (concat (f.select xh dh ge) (f.select xl dl ge)))))
        (check-sat)
        (pop 1)
        (pop 1)

        ; The signs. E negates by words, F by an exclusive or and an add.
        (define-fun e.high ((hi W) (lo W)) W (bvsub (bvneg hi) (bit (not (= lo zero)))))
        (define-fun e.pair ((hi W) (lo W) (n Bool)) P
          (concat (ite n (e.high hi lo) hi) (ite n (bvneg lo) lo)))
        (define-fun f.low ((lo W) (s W)) W (bvadd (bvxor lo (bvneg s)) s))
        (define-fun f.high ((hi W) (lo W) (s W)) W
          (bvadd (bvxor hi (bvneg s)) (bvand s (f.isZero lo))))
        (define-fun f.pair ((hi W) (lo W) (s W)) P (concat (f.high hi lo s) (f.low lo s)))
        (define-fun one () P (_ bv1 128))
        (define-fun none () P (_ bv0 128))
        (define-fun e.zero () Bool (and (= yh zero) (= yl zero)))
        (define-fun f.zero () W (f.isZero (bvor yl yh)))
        (define-fun magnitude () P (ite (= y none) one (ite (bvslt y none) (bvneg y) y)))

        (echo "E: the words of |y|, a zero divisor's 1: expect unsat")
        (push 1)
        (define-fun p () P (e.pair yh yl yNeg))
        (assert (not (= magnitude (concat ((_ extract 127 64) p)
          (ite e.zero (_ bv1 64) ((_ extract 63 0) p))))))
        (check-sat)
        (pop 1)

        (echo "F: and with its bits: expect unsat")
        (push 1)
        (define-fun p () P (f.pair yh yl (bvlshr yh (_ bv63 64))))
        (assert (not (= magnitude (concat ((_ extract 127 64) p)
          (bvor ((_ extract 63 0) p) f.zero)))))
        (check-sat)
        (pop 1)

        (echo "fault: a high word negated without the borrow is not it: expect sat")
        (push 1)
        (assert (= y (bvneg one)))
        (assert (not (= magnitude (concat (bvneg yh) (bvneg yl)))))
        (check-sat)
        (pop 1)

        (echo "the bound: the magnitude of -2^127 is negative as a pair: expect sat")
        (push 1)
        (assert (= y (bvshl one (_ bv127 128))))
        (assert (bvslt (e.pair yh yl yNeg) none))
        (check-sat)
        (pop 1)

        ; The sign of x put back on r, a zero divisor's 0, and pmod's y added.
        (push 1)
        (declare-const rl W) (declare-const rh W)
        (define-fun signed () P (ite (= y none) none
          (ite xNeg (bvneg (concat rh rl)) (concat rh rl))))

        (echo "E: r with the sign of x: expect unsat")
        (push 1)
        (define-fun p () P (e.pair rh rl xNeg))
        (assert (not (= signed (concat (ite e.zero zero ((_ extract 127 64) p))
          (ite e.zero zero ((_ extract 63 0) p))))))
        (check-sat)
        (pop 1)

        (echo "F: and with its bits: expect unsat")
        (push 1)
        (define-fun p () P (f.pair rh rl (bvlshr xh (_ bv63 64))))
        (define-fun keep () W (bvsub f.zero (_ bv1 64)))
        (assert (not (= signed (concat (bvand ((_ extract 127 64) p) keep)
          (bvand ((_ extract 63 0) p) keep)))))
        (check-sat)
        (pop 1)

        ; From here r is signed.
        (define-fun r () P (concat rh rl))
        (define-fun moved () P (ite (and (bvslt r none) (not (bvslt y none))) (bvadd r y) r))

        (echo "E: pmod adds y to a negative r where y is not: expect unsat")
        (push 1)
        (define-fun add () Bool (and (bvslt rh zero) (not yNeg)))
        (define-fun sl () W (bvadd rl yl))
        (assert (not (= moved (concat
          (ite add (bvadd rh yh (bit (bvult sl rl))) rh) (ite add sl rl)))))
        (check-sat)
        (pop 1)

        (echo "F: and with its bits: expect unsat")
        (push 1)
        (define-fun add () W (bvashr (bvand rh (bvnot yh)) (_ bv63 64)))
        (define-fun sl () W (bvadd rl (bvand yl add)))
        (assert (not (= moved
          (concat (bvadd rh (bvand yh add) (f.carry rl (bvand yl add) sl)) sl))))
        (check-sat)
        (pop 1)

        (echo "fault: without the carry it does not: expect sat")
        (push 1)
        (assert (and (= r (bvneg one)) (= y (_ bv7 128))))
        (assert (not (= moved (concat (bvadd rh yh) (bvadd rl yl)))))
        (check-sat)
        (pop 1)
        (pop 1)

        ; ---------------------------------------------------------------------------------------
        ; Spark's answers. |x| = n * b + r with b = |y| and 0 <= r < b, by the rounds.
        ; ---------------------------------------------------------------------------------------

        ; w is the remainder of v by y, v = k * y + w: JLS 15.17.3's and BigDecimal.remainder's.
        (define-fun remainder ((v Int) (y Int) (k Int) (w Int)) Bool
          (and (= v (+ (* k y) w)) (< (abs w) (abs y))
            (or (= w 0) (= (< w 0) (< v 0)))))
        (push 1)
        (declare-const n Int) (declare-const b Int) (declare-const r Int)
        (assert (and (<= 0 n) (<= 1 b) (<= 0 r) (< r b)))

        (echo "r with the sign of x is x % y, for either sign of each: expect unsat")
        (push 1)
        (define-fun v () Int (+ (* n b) r))
        (assert (not (and (remainder v b n r) (remainder v (- b) (- n) r)
          (or (= v 0) (and (remainder (- v) b (- n) (- r)) (remainder (- v) (- b) n (- r)))))))
        (check-sat)
        (pop 1)

        ; Spark's pmod is r < 0 ? (r + y) % y : r, and -r stands for a negative r.
        (echo "for a negative r, (r + y) % y is r + y where y > 0 and r where y < 0: expect unsat")
        (push 1)
        (assert (< 0 r))
        (assert (not (and (remainder (+ (- r) b) b 0 (+ (- r) b))
          (remainder (+ (- r) (- b)) (- b) 1 (- r)))))
        (check-sat)
        (pop 1)

        (echo "fault: y added where it is negative too is no remainder: expect sat")
        (push 1)
        (assert (and (= b 7) (= r 3)))
        (assert (not (< (abs (+ (- r) (- b))) b)))
        (check-sat)
        (pop 1)
        (pop 1)
        """;
  }
}
