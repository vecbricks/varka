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
; the long for microseconds. With a / b the unit over 10^s less the zeros they share, the
; kernel guards v to the values Spark does not raise on, and then computes
;
;   b = 1:                             v * a
;   |v| * a + b / 2 < 2^52:            ConstDivide(v * a +- b / 2, b)
;   b <= 10^8, a divisor of a day D:   the day split, wrapping, with the product inside it:
;     qF = floorDiv(v, D), rF = v - qF * D
;     y  = rF * a + (v >> 63) + b / 2           in [0, 2^52)
;     q  = qF * (D / b * a) + y / b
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

(echo "DECIMAL(9, 2) by 86400000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999) v) (<= v 999999999)) (and (<= (- 9223372036854775808) (half.up (* v 86400000000) 100)) (<= (half.up (* v 86400000000) 100) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999) v) (<= v 999999999)))

(echo "DECIMAL(9, 2) by 86400000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 864000000) (half.up (* v 86400000000) 100))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 2) by 86400000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 10675199116) v) (<= v 10675199116)) (and (<= (- 9223372036854775808) (half.up (* v 86400000000) 100)) (<= (half.up (* v 86400000000) 100) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 10675199116) v) (<= v 10675199116)))

(echo "DECIMAL(18, 2) by 86400000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 864000000) (half.up (* v 86400000000) 100))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 9999999999))

(echo "DECIMAL(10, 10) by 86400000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 9999999999) v) (<= v 9999999999)) (and (<= (- 9223372036854775808) (half.up (* v 86400000000) 10000000000)) (<= (half.up (* v 86400000000) 10000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 9999999999) v) (<= v 9999999999)))

(echo "DECIMAL(10, 10) by 86400000000: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 864) 50) (+ (* v 864) 50))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(10, 10) by 86400000000: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 864) 50) (+ (* v 864) 50)) 100) (half.up (* v 86400000000) 10000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(10, 10) by 86400000000: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 864) 100) (half.up (* v 86400000000) 10000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 14) by 86400000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999999999999) v) (<= v 999999999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 86400000000) 100000000000000)) (<= (half.up (* v 86400000000) 100000000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999999999999) v) (<= v 999999999999999999)))
(define-fun qF () Int (jlong.floorDiv v 86400000000))
(define-fun y ((bias Int)) Int (jlong.add (jlong.mul (jlong.sub v (jlong.mul qF 86400000000)) 864) bias))
(define-fun q ((bias Int)) Int (jlong.add (jlong.mul qF 74649600) (jlong.div (y bias) 1000000)))

(echo "DECIMAL(18, 14) by 86400000000: the day split's dividend is in [0, 2^52): expect unsat")
(push 1)
(assert (not (and (<= 0 (y (jlong.add (jlong.shr v 63) 500000))) (< (y (jlong.add (jlong.shr v 63) 500000)) 4503599627370496))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 14) by 86400000000: the day split is HALF_UP: expect unsat")
(push 1)
(assert (not (= (q (jlong.add (jlong.shr v 63) 500000)) (half.up (* v 86400000000) 100000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 14) by 86400000000: with half of b for a negative v too it is not: expect sat")
(push 1)
(assert (not (= (q 500000) (half.up (* v 86400000000) 100000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 16) by 86400000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999999999999) v) (<= v 999999999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 86400000000) 10000000000000000)) (<= (half.up (* v 86400000000) 10000000000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999999999999) v) (<= v 999999999999999999)))
(define-fun qF () Int (jlong.floorDiv v 86400000000))
(define-fun y ((bias Int)) Int (jlong.add (jlong.mul (jlong.sub v (jlong.mul qF 86400000000)) 864) bias))
(define-fun q ((bias Int)) Int (jlong.add (jlong.mul qF 746496) (jlong.div (y bias) 100000000)))

(echo "DECIMAL(18, 16) by 86400000000: the day split's dividend is in [0, 2^52): expect unsat")
(push 1)
(assert (not (and (<= 0 (y (jlong.add (jlong.shr v 63) 50000000))) (< (y (jlong.add (jlong.shr v 63) 50000000)) 4503599627370496))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 16) by 86400000000: the day split is HALF_UP: expect unsat")
(push 1)
(assert (not (= (q (jlong.add (jlong.shr v 63) 50000000)) (half.up (* v 86400000000) 10000000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 16) by 86400000000: with half of b for a negative v too it is not: expect sat")
(push 1)
(assert (not (= (q 50000000) (half.up (* v 86400000000) 10000000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 8) by 3600000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 256204778801521550) v) (<= v 256204778801521550)) (and (<= (- 9223372036854775808) (half.up (* v 3600000000) 100000000)) (<= (half.up (* v 3600000000) 100000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 256204778801521550) v) (<= v 256204778801521550)))

(echo "DECIMAL(18, 8) by 3600000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 36) (half.up (* v 3600000000) 100000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999))

(echo "DECIMAL(12, 11) by 3600000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999999) v) (<= v 999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 3600000000) 100000000000)) (<= (half.up (* v 3600000000) 100000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999999) v) (<= v 999999999999)))

(echo "DECIMAL(12, 11) by 3600000000: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 36) 500) (+ (* v 36) 500))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(12, 11) by 3600000000: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 36) 500) (+ (* v 36) 500)) 1000) (half.up (* v 3600000000) 100000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(12, 11) by 3600000000: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 36) 1000) (half.up (* v 3600000000) 100000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 16) by 3600000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999999999999) v) (<= v 999999999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 3600000000) 10000000000000000)) (<= (half.up (* v 3600000000) 10000000000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999999999999) v) (<= v 999999999999999999)))
(define-fun qF () Int (jlong.floorDiv v 86400000000))
(define-fun y ((bias Int)) Int (jlong.add (jlong.mul (jlong.sub v (jlong.mul qF 86400000000)) 36) bias))
(define-fun q ((bias Int)) Int (jlong.add (jlong.mul qF 31104) (jlong.div (y bias) 100000000)))

(echo "DECIMAL(18, 16) by 3600000000: the day split's dividend is in [0, 2^52): expect unsat")
(push 1)
(assert (not (and (<= 0 (y (jlong.add (jlong.shr v 63) 50000000))) (< (y (jlong.add (jlong.shr v 63) 50000000)) 4503599627370496))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 16) by 3600000000: the day split is HALF_UP: expect unsat")
(push 1)
(assert (not (= (q (jlong.add (jlong.shr v 63) 50000000)) (half.up (* v 3600000000) 10000000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 16) by 3600000000: with half of b for a negative v too it is not: expect sat")
(push 1)
(assert (not (= (q 50000000) (half.up (* v 3600000000) 10000000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 2) by 60000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 15372286728091) v) (<= v 15372286728091)) (and (<= (- 9223372036854775808) (half.up (* v 60000000) 100)) (<= (half.up (* v 60000000) 100) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 15372286728091) v) (<= v 15372286728091)))

(echo "DECIMAL(18, 2) by 60000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 600000) (half.up (* v 60000000) 100))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 99999999999999))

(echo "DECIMAL(14, 9) by 60000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 99999999999999) v) (<= v 99999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 60000000) 1000000000)) (<= (half.up (* v 60000000) 1000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 99999999999999) v) (<= v 99999999999999)))

(echo "DECIMAL(14, 9) by 60000000: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 6) 50) (+ (* v 6) 50))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(14, 9) by 60000000: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 6) 50) (+ (* v 6) 50)) 100) (half.up (* v 60000000) 1000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(14, 9) by 60000000: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 6) 100) (half.up (* v 60000000) 1000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 15) by 60000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999999999999) v) (<= v 999999999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 60000000) 1000000000000000)) (<= (half.up (* v 60000000) 1000000000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999999999999) v) (<= v 999999999999999999)))
(define-fun qF () Int (jlong.floorDiv v 86400000000))
(define-fun y ((bias Int)) Int (jlong.add (jlong.mul (jlong.sub v (jlong.mul qF 86400000000)) 6) bias))
(define-fun q ((bias Int)) Int (jlong.add (jlong.mul qF 5184) (jlong.div (y bias) 100000000)))

(echo "DECIMAL(18, 15) by 60000000: the day split's dividend is in [0, 2^52): expect unsat")
(push 1)
(assert (not (and (<= 0 (y (jlong.add (jlong.shr v 63) 50000000))) (< (y (jlong.add (jlong.shr v 63) 50000000)) 4503599627370496))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 15) by 60000000: the day split is HALF_UP: expect unsat")
(push 1)
(assert (not (= (q (jlong.add (jlong.shr v 63) 50000000)) (half.up (* v 60000000) 1000000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 15) by 60000000: with half of b for a negative v too it is not: expect sat")
(push 1)
(assert (not (= (q 50000000) (half.up (* v 60000000) 1000000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 2) by 1000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 922337203685477) v) (<= v 922337203685477)) (and (<= (- 9223372036854775808) (half.up (* v 1000000) 100)) (<= (half.up (* v 1000000) 100) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 922337203685477) v) (<= v 922337203685477)))

(echo "DECIMAL(18, 2) by 1000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 10000) (half.up (* v 1000000) 100))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 6) by 1000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999999999999) v) (<= v 999999999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 1000000) 1000000)) (<= (half.up (* v 1000000) 1000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999999999999) v) (<= v 999999999999999999)))

(echo "DECIMAL(18, 6) by 1000000: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 1) (half.up (* v 1000000) 1000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999))

(echo "DECIMAL(15, 9) by 1000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999999999) v) (<= v 999999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 1000000) 1000000000)) (<= (half.up (* v 1000000) 1000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999999999) v) (<= v 999999999999999)))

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

(echo "DECIMAL(18, 14) by 1000000: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999999999999) v) (<= v 999999999999999999)) (and (<= (- 9223372036854775808) (half.up (* v 1000000) 100000000000000)) (<= (half.up (* v 1000000) 100000000000000) 9223372036854775807)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999999999999) v) (<= v 999999999999999999)))
(define-fun qF () Int (jlong.floorDiv v 86400000000))
(define-fun y ((bias Int)) Int (jlong.add (jlong.mul (jlong.sub v (jlong.mul qF 86400000000)) 1) bias))
(define-fun q ((bias Int)) Int (jlong.add (jlong.mul qF 864) (jlong.div (y bias) 100000000)))

(echo "DECIMAL(18, 14) by 1000000: the day split's dividend is in [0, 2^52): expect unsat")
(push 1)
(assert (not (and (<= 0 (y (jlong.add (jlong.shr v 63) 50000000))) (< (y (jlong.add (jlong.shr v 63) 50000000)) 4503599627370496))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 14) by 1000000: the day split is HALF_UP: expect unsat")
(push 1)
(assert (not (= (q (jlong.add (jlong.shr v 63) 50000000)) (half.up (* v 1000000) 100000000000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 14) by 1000000: with half of b for a negative v too it is not: expect sat")
(push 1)
(assert (not (= (q 50000000) (half.up (* v 1000000) 100000000000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 0) by 12: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 178956970) v) (<= v 178956970)) (and (<= (- 2147483648) (half.up (* v 12) 1)) (<= (half.up (* v 12) 1) 2147483647)))))
(check-sat)
(pop 1)
(assert (and (<= (- 178956970) v) (<= v 178956970)))

(echo "DECIMAL(18, 0) by 12: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 12) (half.up (* v 12) 1))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999))

(echo "DECIMAL(9, 4) by 12: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999) v) (<= v 999999999)) (and (<= (- 2147483648) (half.up (* v 12) 10000)) (<= (half.up (* v 12) 10000) 2147483647)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999) v) (<= v 999999999)))

(echo "DECIMAL(9, 4) by 12: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 12) 5000) (+ (* v 12) 5000))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(9, 4) by 12: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 12) 5000) (+ (* v 12) 5000)) 10000) (half.up (* v 12) 10000))))
(check-sat)
(pop 1)

(echo "DECIMAL(9, 4) by 12: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 12) 10000) (half.up (* v 12) 10000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 5) by 12: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 17895697070833) v) (<= v 17895697062499)) (and (<= (- 2147483648) (half.up (* v 12) 100000)) (<= (half.up (* v 12) 100000) 2147483647)))))
(check-sat)
(pop 1)
(assert (and (<= (- 17895697070833) v) (<= v 17895697062499)))

(echo "DECIMAL(18, 5) by 12: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 12) 50000) (+ (* v 12) 50000))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 5) by 12: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 12) 50000) (+ (* v 12) 50000)) 100000) (half.up (* v 12) 100000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 5) by 12: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 12) 100000) (half.up (* v 12) 100000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 8) by 12: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 17895697070833333) v) (<= v 17895697062499999)) (and (<= (- 2147483648) (half.up (* v 12) 100000000)) (<= (half.up (* v 12) 100000000) 2147483647)))))
(check-sat)
(pop 1)
(assert (and (<= (- 17895697070833333) v) (<= v 17895697062499999)))
(define-fun qF () Int (jlong.floorDiv v 86400000000))
(define-fun y ((bias Int)) Int (jlong.add (jlong.mul (jlong.sub v (jlong.mul qF 86400000000)) 12) bias))
(define-fun q ((bias Int)) Int (jlong.add (jlong.mul qF 10368) (jlong.div (y bias) 100000000)))

(echo "DECIMAL(18, 8) by 12: the day split's dividend is in [0, 2^52): expect unsat")
(push 1)
(assert (not (and (<= 0 (y (jlong.add (jlong.shr v 63) 50000000))) (< (y (jlong.add (jlong.shr v 63) 50000000)) 4503599627370496))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 8) by 12: the day split is HALF_UP: expect unsat")
(push 1)
(assert (not (= (q (jlong.add (jlong.shr v 63) 50000000)) (half.up (* v 12) 100000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 8) by 12: with half of b for a negative v too it is not: expect sat")
(push 1)
(assert (not (= (q 50000000) (half.up (* v 12) 100000000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 0) by 1: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 2147483648) v) (<= v 2147483647)) (and (<= (- 2147483648) (half.up (* v 1) 1)) (<= (half.up (* v 1) 1) 2147483647)))))
(check-sat)
(pop 1)
(assert (and (<= (- 2147483648) v) (<= v 2147483647)))

(echo "DECIMAL(18, 0) by 1: the product is Spark's: expect unsat")
(push 1)
(assert (not (= (* v 1) (half.up (* v 1) 1))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999))

(echo "DECIMAL(9, 4) by 1: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 999999999) v) (<= v 999999999)) (and (<= (- 2147483648) (half.up (* v 1) 10000)) (<= (half.up (* v 1) 10000) 2147483647)))))
(check-sat)
(pop 1)
(assert (and (<= (- 999999999) v) (<= v 999999999)))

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

(echo "DECIMAL(18, 5) by 1: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 214748364849999) v) (<= v 214748364749999)) (and (<= (- 2147483648) (half.up (* v 1) 100000)) (<= (half.up (* v 1) 100000) 2147483647)))))
(check-sat)
(pop 1)
(assert (and (<= (- 214748364849999) v) (<= v 214748364749999)))

(echo "DECIMAL(18, 5) by 1: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs (ite (< v 0) (- (* v 1) 50000) (+ (* v 1) 50000))) 4503599627370496)))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 5) by 1: one division is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div (ite (< v 0) (- (* v 1) 50000) (+ (* v 1) 50000)) 100000) (half.up (* v 1) 100000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 5) by 1: without the half it is not: expect sat")
(push 1)
(assert (not (= (trunc.div (* v 1) 100000) (half.up (* v 1) 100000))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (<= (abs v) 999999999999999999))

(echo "DECIMAL(18, 8) by 1: the guard admits v exactly where the interval is in the target: expect unsat")
(push 1)
(assert (not (= (and (<= (- 214748364849999999) v) (<= v 214748364749999999)) (and (<= (- 2147483648) (half.up (* v 1) 100000000)) (<= (half.up (* v 1) 100000000) 2147483647)))))
(check-sat)
(pop 1)
(assert (and (<= (- 214748364849999999) v) (<= v 214748364749999999)))
(define-fun qF () Int (jlong.floorDiv v 86400000000))
(define-fun y ((bias Int)) Int (jlong.add (jlong.mul (jlong.sub v (jlong.mul qF 86400000000)) 1) bias))
(define-fun q ((bias Int)) Int (jlong.add (jlong.mul qF 864) (jlong.div (y bias) 100000000)))

(echo "DECIMAL(18, 8) by 1: the day split's dividend is in [0, 2^52): expect unsat")
(push 1)
(assert (not (and (<= 0 (y (jlong.add (jlong.shr v 63) 50000000))) (< (y (jlong.add (jlong.shr v 63) 50000000)) 4503599627370496))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 8) by 1: the day split is HALF_UP: expect unsat")
(push 1)
(assert (not (= (q (jlong.add (jlong.shr v 63) 50000000)) (half.up (* v 1) 100000000))))
(check-sat)
(pop 1)

(echo "DECIMAL(18, 8) by 1: with half of b for a negative v too it is not: expect sat")
(push 1)
(assert (not (= (q 50000000) (half.up (* v 1) 100000000))))
(check-sat)
(pop 1)
(pop 1)
