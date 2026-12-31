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

; The day-time interval's quotients that round half away from zero (VARKA-103 2.4, 2.5).
;
; By n / d in lowest terms, d no divisor of a day: under the guard |x| <= most,
;
;   m = n * x + h where x >= 0, n * x - h elsewhere     h = d >> 1
;   q = m / d truncated                                 ConstDivide, exact for |m| < 2^52
;
; By a column y, q = x / y and r = x - q * y as Java computes them, and q moves one from
; zero where |r| - (|y| - |r|) >= 0 in wrapping arithmetic. JLS 15.17.3 gives |r| < |y|.
;
; By a decimal column u / 10^s, the form of a column y = u over 10^s * x, under the guard
; that keeps 10^s * x a long. Spark cuts the quotient at 39 digits before it rounds.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)

(declare-const x Int)
(declare-const y Int)
(declare-const r Int)
(define-fun abs2 ((v Int)) Int (ite (>= v 0) v (- v)))

(push 1)
(assert (and (<= (- 4503599627370492) x) (<= x 4503599627370492)))
(define-fun m () Int (ite (>= x 0) (+ (* 1 x) 3) (- (* 1 x) 3)))
(define-fun up () Int (div (+ (* 2 (abs2 (* 1 x))) 7) 14))

(echo "x * 1/7: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs2 m) 4503599627370496)))
(check-sat)
(pop 1)

(echo "x * 1/7: the truncated quotient is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div m 7) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)

(echo "x * 1/7: half added to a negative x too is wrong: expect sat")
(push 1)
(assert (not (= (trunc.div (+ (* 1 x) 3) 7) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (and (<= (- 4503599627370488) x) (<= x 4503599627370488)))
(define-fun m () Int (ite (>= x 0) (+ (* 1 x) 7) (- (* 1 x) 7)))
(define-fun up () Int (div (+ (* 2 (abs2 (* 1 x))) 14) 28))

(echo "x * 1/14: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs2 m) 4503599627370496)))
(check-sat)
(pop 1)

(echo "x * 1/14: the truncated quotient is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div m 14) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)

(echo "x * 1/14: half added to a negative x too is wrong: expect sat")
(push 1)
(assert (not (= (trunc.div (+ (* 1 x) 7) 14) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (and (<= (- 4503599627370313) x) (<= x 4503599627370313)))
(define-fun m () Int (ite (>= x 0) (+ (* 1 x) 182) (- (* 1 x) 182)))
(define-fun up () Int (div (+ (* 2 (abs2 (* 1 x))) 365) 730))

(echo "x * 1/365: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs2 m) 4503599627370496)))
(check-sat)
(pop 1)

(echo "x * 1/365: the truncated quotient is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div m 365) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)

(echo "x * 1/365: half added to a negative x too is wrong: expect sat")
(push 1)
(assert (not (= (trunc.div (+ (* 1 x) 182) 365) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (and (<= (- 450359962737048) x) (<= x 450359962737048)))
(define-fun m () Int (ite (>= x 0) (+ (* 10 x) 6) (- (* 10 x) 6)))
(define-fun up () Int (div (+ (* 2 (abs2 (* 10 x))) 13) 26))

(echo "x * 10/13: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs2 m) 4503599627370496)))
(check-sat)
(pop 1)

(echo "x * 10/13: the truncated quotient is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div m 13) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)

(echo "x * 10/13: half added to a negative x too is wrong: expect sat")
(push 1)
(assert (not (= (trunc.div (+ (* 10 x) 6) 13) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (and (<= (- 1125899906842441) x) (<= x 1125899906842441)))
(define-fun m () Int (ite (>= x 0) (+ (* 4 x) 730) (- (* 4 x) 730)))
(define-fun up () Int (div (+ (* 2 (abs2 (* 4 x))) 1461) 2922))

(echo "x * 4/1461: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs2 m) 4503599627370496)))
(check-sat)
(pop 1)

(echo "x * 4/1461: the truncated quotient is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div m 1461) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)

(echo "x * 4/1461: half added to a negative x too is wrong: expect sat")
(push 1)
(assert (not (= (trunc.div (+ (* 4 x) 730) 1461) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (and (<= (- 4503599127370492) x) (<= x 4503599127370492)))
(define-fun m () Int (ite (>= x 0) (+ (* 1 x) 500000003) (- (* 1 x) 500000003)))
(define-fun up () Int (div (+ (* 2 (abs2 (* 1 x))) 1000000007) 2000000014))

(echo "x * 1/1000000007: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs2 m) 4503599627370496)))
(check-sat)
(pop 1)

(echo "x * 1/1000000007: the truncated quotient is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div m 1000000007) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)

(echo "x * 1/1000000007: half added to a negative x too is wrong: expect sat")
(push 1)
(assert (not (= (trunc.div (+ (* 1 x) 500000003) 1000000007) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (and (<= (- 86401650436) x) (<= x 86401650436)))
(define-fun m () Int (ite (>= x 0) (+ (* 52124 x) 3) (- (* 52124 x) 3)))
(define-fun up () Int (div (+ (* 2 (abs2 (* 52124 x))) 7) 14))

(echo "x * 52124/7: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs2 m) 4503599627370496)))
(check-sat)
(pop 1)

(echo "x * 52124/7: the truncated quotient is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div m 7) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)

(echo "x * 52124/7: half added to a negative x too is wrong: expect sat")
(push 1)
(assert (not (= (trunc.div (+ (* 52124 x) 3) 7) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (and (<= (- 3940649673949183) x) (<= x 3940649673949183)))
(define-fun m () Int (ite (>= x 0) (+ (* 1 x) 562949953421312) (- (* 1 x) 562949953421312)))
(define-fun up () Int (div (+ (* 2 (abs2 (* 1 x))) 1125899906842625) 2251799813685250))

(echo "x * 1/1125899906842625: the moved product is inside the division's bound: expect unsat")
(push 1)
(assert (not (< (abs2 m) 4503599627370496)))
(check-sat)
(pop 1)

(echo "x * 1/1125899906842625: the truncated quotient is HALF_UP: expect unsat")
(push 1)
(assert (not (= (trunc.div m 1125899906842625) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)

(echo "x * 1/1125899906842625: half added to a negative x too is wrong: expect sat")
(push 1)
(assert (not (= (trunc.div (+ (* 1 x) 562949953421312) 1125899906842625) (ite (>= x 0) up (- up)))))
(check-sat)
(pop 1)
(pop 1)

(push 1)
(assert (and (jlong.in y) (not (= y 0)) (jlong.in r) (< (abs2 r) (abs2 y))))
(define-fun jabs ((v Int)) Int (ite (>= v 0) v (jlong.neg v)))
(define-fun past () Int (jlong.sub (jabs r) (jlong.sub (jabs y) (jabs r))))

(echo "x / y: the wrapping test is |r| >= |y| / 2, for the least y too: expect unsat")
(push 1)
(assert (not (= (>= past 0) (>= (* 2 (abs2 r)) (abs2 y)))))
(check-sat)
(pop 1)

(echo "x / y: an exact quotient does not move: expect unsat")
(push 1)
(assert (and (= r 0) (>= past 0)))
(check-sat)
(pop 1)

(echo "x / y: the doubled remainder against |y| wraps: expect sat")
(push 1)
(assert (not (= (>= (jlong.mul 2 (jabs r)) (jabs y)) (>= (* 2 (abs2 r)) (abs2 y)))))
(check-sat)
(pop 1)

(echo "x / y: the remainder against (|y| + 1) >> 1 is wrong at the greatest y: expect sat")
(push 1)
(assert (= y 9223372036854775807))
(assert (not (= (>= (jlong.sub (jabs r) (jlong.shr (jlong.add (jabs y) 1) 1)) 0) (>= (* 2 (abs2 r)) (abs2 y)))))
(check-sat)
(pop 1)

(echo "x / y: and right at every y whose magnitude is less: expect unsat")
(push 1)
(assert (< (abs2 y) 9223372036854775807))
(assert (not (= (>= (jlong.sub (jabs r) (jlong.shr (jlong.add (jabs y) 1) 1)) 0) (>= (* 2 (abs2 r)) (abs2 y)))))
(check-sat)
(pop 1)
(pop 1)

(echo "x / a decimal of scale 0: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 9223372036854775807) x) (<= x 9223372036854775807)))
(assert (not (jlong.in (* 1 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 0: one past the bound it is none: expect sat")
(push 1)
(assert (= x 9223372036854775808))
(assert (not (jlong.in (* 1 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 1: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 922337203685477580) x) (<= x 922337203685477580)))
(assert (not (jlong.in (* 10 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 1: one past the bound it is none: expect sat")
(push 1)
(assert (= x 922337203685477581))
(assert (not (jlong.in (* 10 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 2: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 92233720368547758) x) (<= x 92233720368547758)))
(assert (not (jlong.in (* 100 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 2: one past the bound it is none: expect sat")
(push 1)
(assert (= x 92233720368547759))
(assert (not (jlong.in (* 100 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 3: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 9223372036854775) x) (<= x 9223372036854775)))
(assert (not (jlong.in (* 1000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 3: one past the bound it is none: expect sat")
(push 1)
(assert (= x 9223372036854776))
(assert (not (jlong.in (* 1000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 4: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 922337203685477) x) (<= x 922337203685477)))
(assert (not (jlong.in (* 10000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 4: one past the bound it is none: expect sat")
(push 1)
(assert (= x 922337203685478))
(assert (not (jlong.in (* 10000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 5: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 92233720368547) x) (<= x 92233720368547)))
(assert (not (jlong.in (* 100000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 5: one past the bound it is none: expect sat")
(push 1)
(assert (= x 92233720368548))
(assert (not (jlong.in (* 100000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 6: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 9223372036854) x) (<= x 9223372036854)))
(assert (not (jlong.in (* 1000000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 6: one past the bound it is none: expect sat")
(push 1)
(assert (= x 9223372036855))
(assert (not (jlong.in (* 1000000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 7: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 922337203685) x) (<= x 922337203685)))
(assert (not (jlong.in (* 10000000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 7: one past the bound it is none: expect sat")
(push 1)
(assert (= x 922337203686))
(assert (not (jlong.in (* 10000000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 8: the dividend is a long inside the bound: expect unsat")
(push 1)
(assert (and (<= (- 92233720368) x) (<= x 92233720368)))
(assert (not (jlong.in (* 100000000 x))))
(check-sat)
(pop 1)

(echo "x / a decimal of scale 8: one past the bound it is none: expect sat")
(push 1)
(assert (= x 92233720369))
(assert (not (jlong.in (* 100000000 x))))
(check-sat)
(pop 1)

; w is a quotient's magnitude times 10^39 and t its whole part, where Spark cuts it; n is
; the long that t's digits round to.
(push 1)
(declare-const w Real)
(declare-const t Int)
(declare-const n Int)
(assert (and (<= 0.0 w) (<= (to_real t) w) (< w (to_real (+ t 1)))))

(echo "cut at 39 digits, then rounded HALF_UP, is HALF_UP of the quotient: expect unsat")
(push 1)
(assert (and (<= (* 1000000000000000000000000000000000000000 n) (+ t 500000000000000000000000000000000000000)) (< (+ t 500000000000000000000000000000000000000) (* 1000000000000000000000000000000000000000 (+ n 1)))))
(assert (not (and (<= (to_real (* 1000000000000000000000000000000000000000 n)) (+ w 500000000000000000000000000000000000000.0)) (< (+ w 500000000000000000000000000000000000000.0) (to_real (* 1000000000000000000000000000000000000000 (+ n 1)))))))
(check-sat)
(pop 1)

(echo "rounded up at 39 digits first, it is not: expect sat")
(push 1)
(assert (and (<= (* 1000000000000000000000000000000000000000 n) (+ t 1 500000000000000000000000000000000000000)) (< (+ t 1 500000000000000000000000000000000000000) (* 1000000000000000000000000000000000000000 (+ n 1)))))
(assert (not (and (<= (to_real (* 1000000000000000000000000000000000000000 n)) (+ w 500000000000000000000000000000000000000.0)) (< (+ w 500000000000000000000000000000000000000.0) (to_real (* 1000000000000000000000000000000000000000 (+ n 1)))))))
(check-sat)
(pop 1)
(pop 1)
