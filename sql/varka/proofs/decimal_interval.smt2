; Licensed to the Apache Software Foundation (ASF) under one or more
; contributor license agreements.  See the NOTICE file distributed with
; this work for additional information regarding copyright ownership.
; The ASF licenses this file to You under the Apache License, Version 2.0
; (the "License"); you may not use this file except in compliance with
; the License.  You may obtain a copy of the License at
;
;    http://www.apache.org/licenses/LICENSE-2.0
;
; Unless required by applicable law or agreed to in writing, software
; distributed under the License is distributed on an "AS IS" BASIS,
; WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
; See the License for the specific language governing permissions and
; limitations under the License.

; The casts of a DECIMAL(p, s) to an interval (VARKA-103 2.7). Spark's answer is HALF_UP of
; v * unit / 10^s, v the unscaled value, and it raises past the int for months and past
; the long for microseconds. With a / b the unit over 10^s in lowest terms the kernel is
;
;   b = 1:                      v * a, v guarded to [least / a, greatest / a]
;   10^p * a + b / 2 < 2^52:    ConstDivide(v * a +- (b >> 1), b)
;   b a divisor of a day:       the day split of v * a, |v| guarded to MAX / a
;
; and a quotient of months is checked against the int. The day split is dt_arith.smt2's.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)

(declare-const v Int)
(define-fun half.up ((n Int) (d Int)) Int
  (let ((m (div (+ (* 2 (abs n)) d) (* 2 d)))) (ite (>= n 0) m (- m))))

(push 1)
(assert (<= (abs v) 999999999))

(echo "DECIMAL(9, 2) by 86400000000: the guard admits v exactly where the product is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 10675199116) v) (<= v 10675199116)) (and (<= (- 9223372036854775808) (half.up (* v 86400000000) 100)) (<= (half.up (* v 86400000000) 100) 9223372036854775807)))))
(check-sat)
(pop 1)

(echo "DECIMAL(9, 2) by 86400000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 864000000) (half.up (* v 86400000000) 100))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 2) by 86400000000: the guard admits v exactly where the product is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 10675199116) v) (<= v 10675199116)) (and (<= (- 9223372036854775808) (half.up (* v 86400000000) 100)) (<= (half.up (* v 86400000000) 100) 9223372036854775807)))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 2) by 86400000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 864000000) (half.up (* v 86400000000) 100))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 9999999999))

(echo "DECIMAL(10, 10) by 86400000000: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 216) 12) (+ (* v 216) 12))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(10, 10) by 86400000000: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 216) 12) (+ (* v 216) 12)) 25) (half.up (* v 86400000000) 10000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(10, 10) by 86400000000: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 216) 25) (half.up (* v 86400000000) 10000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))
(assert (<= (abs v) 21350398233460129))

(echo "DECIMAL(18, 9) by 86400000000: the day split is HALF_UP: expect unsat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 432) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 432) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF 2))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 17280000000) (jlong.div dt.y 5)))
(assert (not (= dt.h (half.up (* v 86400000000) 1000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 9) by 86400000000: with the bias one lower it is not: expect sat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 432) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 432) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (ite (< (jlong.mul v 432) 0) 1 1)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 17280000000) (jlong.div dt.y 5)))
(assert (not (= dt.h (half.up (* v 86400000000) 1000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))
(assert (<= (abs v) 341606371735362066))

(echo "DECIMAL(18, 16) by 86400000000: the day split is HALF_UP: expect unsat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 27) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 27) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (jlong.add (jlong.shr (jlong.mul v 27) 63) 1562500)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 27648) (jlong.div dt.y 3125000)))
(assert (not (= dt.h (half.up (* v 86400000000) 10000000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 16) by 86400000000: with the bias one lower it is not: expect sat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 27) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 27) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (ite (< (jlong.mul v 27) 0) 1562498 1562499)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 27648) (jlong.div dt.y 3125000)))
(assert (not (= dt.h (half.up (* v 86400000000) 10000000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 8) by 3600000000: the guard admits v exactly where the product is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 256204778801521550) v) (<= v 256204778801521550)) (and (<= (- 9223372036854775808) (half.up (* v 3600000000) 100000000)) (<= (half.up (* v 3600000000) 100000000) 9223372036854775807)))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 8) by 3600000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 36) (half.up (* v 3600000000) 100000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999))

(echo "DECIMAL(12, 11) by 3600000000: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 9) 125) (+ (* v 9) 125))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(12, 11) by 3600000000: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 9) 125) (+ (* v 9) 125)) 250) (half.up (* v 3600000000) 100000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(12, 11) by 3600000000: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 9) 250) (half.up (* v 3600000000) 100000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))
(assert (<= (abs v) 1024819115206086200))

(echo "DECIMAL(18, 16) by 3600000000: the day split is HALF_UP: expect unsat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 9) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 9) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (jlong.add (jlong.shr (jlong.mul v 9) 63) 12500000)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 3456) (jlong.div dt.y 25000000)))
(assert (not (= dt.h (half.up (* v 3600000000) 10000000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 16) by 3600000000: with the bias one lower it is not: expect sat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 9) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 9) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (ite (< (jlong.mul v 9) 0) 12499998 12499999)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 3456) (jlong.div dt.y 25000000)))
(assert (not (= dt.h (half.up (* v 3600000000) 10000000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 2) by 60000000: the guard admits v exactly where the product is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 15372286728091) v) (<= v 15372286728091)) (and (<= (- 9223372036854775808) (half.up (* v 60000000) 100)) (<= (half.up (* v 60000000) 100) 9223372036854775807)))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 2) by 60000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 600000) (half.up (* v 60000000) 100))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999))

(echo "DECIMAL(15, 9) by 60000000: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 3) 25) (+ (* v 3) 25))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(15, 9) by 60000000: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 3) 25) (+ (* v 3) 25)) 50) (half.up (* v 60000000) 1000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(15, 9) by 60000000: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 3) 50) (half.up (* v 60000000) 1000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))
(assert (<= (abs v) 3074457345618258602))

(echo "DECIMAL(18, 15) by 60000000: the day split is HALF_UP: expect unsat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 3) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 3) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (jlong.add (jlong.shr (jlong.mul v 3) 63) 25000000)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 1728) (jlong.div dt.y 50000000)))
(assert (not (= dt.h (half.up (* v 60000000) 1000000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 15) by 60000000: with the bias one lower it is not: expect sat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 3) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 3) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (ite (< (jlong.mul v 3) 0) 24999998 24999999)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 1728) (jlong.div dt.y 50000000)))
(assert (not (= dt.h (half.up (* v 60000000) 1000000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 2) by 1000000: the guard admits v exactly where the product is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 922337203685477) v) (<= v 922337203685477)) (and (<= (- 9223372036854775808) (half.up (* v 1000000) 100)) (<= (half.up (* v 1000000) 100) 9223372036854775807)))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 2) by 1000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 10000) (half.up (* v 1000000) 100))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 6) by 1000000: the guard admits v exactly where the product is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 9223372036854775808) v) (<= v 9223372036854775807)) (and (<= (- 9223372036854775808) (half.up (* v 1000000) 1000000)) (<= (half.up (* v 1000000) 1000000) 9223372036854775807)))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 6) by 1000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 1) (half.up (* v 1000000) 1000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999))

(echo "DECIMAL(15, 9) by 1000000: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 1) 500) (+ (* v 1) 500))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(15, 9) by 1000000: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 1) 500) (+ (* v 1) 500)) 1000) (half.up (* v 1000000) 1000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(15, 9) by 1000000: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 1) 1000) (half.up (* v 1000000) 1000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))
(assert (<= (abs v) 9223372036854775807))

(echo "DECIMAL(18, 14) by 1000000: the day split is HALF_UP: expect unsat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 1) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 1) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (jlong.add (jlong.shr (jlong.mul v 1) 63) 50000000)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 864) (jlong.div dt.y 100000000)))
(assert (not (= dt.h (half.up (* v 1000000) 100000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 14) by 1000000: with the bias one lower it is not: expect sat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 1) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 1) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (ite (< (jlong.mul v 1) 0) 49999998 49999999)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 864) (jlong.div dt.y 100000000)))
(assert (not (= dt.h (half.up (* v 1000000) 100000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 0) by 12: the guard admits v exactly where the product is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 178956970) v) (<= v 178956970)) (and (<= (- 2147483648) (half.up (* v 12) 1)) (<= (half.up (* v 12) 1) 2147483647)))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 0) by 12: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 12) (half.up (* v 12) 1))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999))

(echo "DECIMAL(9, 4) by 12: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 3) 1250) (+ (* v 3) 1250))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(9, 4) by 12: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 3) 1250) (+ (* v 3) 1250)) 2500) (half.up (* v 12) 10000))))
(check-sat)
(pop 1)

(echo "DECIMAL(9, 4) by 12: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 3) 2500) (half.up (* v 12) 10000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))
(assert (<= (abs v) 3074457345618258602))

(echo "DECIMAL(18, 8) by 12: the day split is HALF_UP: expect unsat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 3) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 3) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (jlong.add (jlong.shr (jlong.mul v 3) 63) 12500000)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 3456) (jlong.div dt.y 25000000)))
(assert (not (= dt.h (half.up (* v 12) 100000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 8) by 12: with the bias one lower it is not: expect sat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 3) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 3) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (ite (< (jlong.mul v 3) 0) 12499998 12499999)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 3456) (jlong.div dt.y 25000000)))
(assert (not (= dt.h (half.up (* v 12) 100000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 0) by 1: the guard admits v exactly where the product is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 2147483648) v) (<= v 2147483647)) (and (<= (- 2147483648) (half.up (* v 1) 1)) (<= (half.up (* v 1) 1) 2147483647)))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 0) by 1: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 1) (half.up (* v 1) 1))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999))

(echo "DECIMAL(9, 4) by 1: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 1) 5000) (+ (* v 1) 5000))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(9, 4) by 1: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 1) 5000) (+ (* v 1) 5000)) 10000) (half.up (* v 1) 10000))))
(check-sat)
(pop 1)

(echo "DECIMAL(9, 4) by 1: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 1) 10000) (half.up (* v 1) 10000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))
(assert (<= (abs v) 9223372036854775807))

(echo "DECIMAL(18, 8) by 1: the day split is HALF_UP: expect unsat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 1) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 1) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (jlong.add (jlong.shr (jlong.mul v 1) 63) 50000000)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 864) (jlong.div dt.y 100000000)))
(assert (not (= dt.h (half.up (* v 1) 100000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 8) by 1: with the bias one lower it is not: expect sat")
(push 1)
(define-fun dt.qF () Int (jlong.floorDiv (jlong.mul v 1) 86400000000))
(define-fun dt.rF () Int (jlong.sub (jlong.mul v 1) (jlong.mul dt.qF 86400000000)))
(define-fun dt.y () Int (jlong.add dt.rF (ite (< (jlong.mul v 1) 0) 49999998 49999999)))
(define-fun dt.h () Int (jlong.add (jlong.mul dt.qF 864) (jlong.div dt.y 100000000)))
(assert (not (= dt.h (half.up (* v 1) 100000000))))
(check-sat)
(pop 1)
(pop 1)
