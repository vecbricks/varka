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

; The hour, the minute and the second of a count x, as VarkaClockLowering computes them with
; the constants of VarkaClockTurn (VARKA-879). A turn is N units of 2^s, and the field is
; one of its P equal parts, N = P * U:
;
;   u = x + 2^63, unsigned;  v = (u >>> s) - (u >>> b) * c + ahead
;   p = the double nearest to (2^52 + v) * scale;  f = p + back - 2^52
;   field = ((f mod 2^j) * P) >>> j
;
; Four checks a turn. In the first u = 2^b * h + 2^s * m + k, the digits that the shifts
; read. The scale is the double's own value, a / d, and p = q * M, with M the product's
; significand: the second check shows that q is the product's last place for every v. In the
; third v = N * t + U * g + e, so g is the part that v is in. The sum p + back is a whole
; number from 2^52 to 2^53, and so a double. The fourth is the third with no units added
; against the rounding, which then is wrong for some count.
;
; A TIME's count is within a day: v is x >>> s, and it has no first check.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic QF_NIA)

(echo "HOUR: v is in range, and x - 2^s * v is whole turns and the low bits: expect unsat")
(push 1)
(declare-const h Int) (declare-const m Int) (declare-const k Int)
(assert (and (<= 0 h) (< h 8388608) (<= 0 m) (< m 2147483648) (<= 0 k) (< k 1024)))
(define-fun x () Int (- (+ (* 2199023255552 h) (* 1024 m) k) 9223372036854775808))
(define-fun v () Int (+ (- (+ (* 2147483648 h) m) (* 2109375000 h)) 70259008))
(assert (not (and (<= 0 v) (<= v 319680689115991) (< h 4294967296) (< 2109375000 4294967296)
  (= x (+ (* 86400000000 (+ (* 25 h) (- 106751992))) (* 1024 v) k)))))
(check-sat)
(pop 1)

(echo "HOUR: 8 is the last place of the product: expect unsat")
(push 1)
(declare-const v Int)
(assert (and (<= 0 v) (<= v 319680689115991)))
(define-fun n () Int (* 1791001214243895 (+ 4503599627370496 v)))
(assert (not (and (<= (* 1125899906842624 4503599627370496) n)
  (<= n (* 1125899906842624 9007199254740991)))))
(check-sat)
(pop 1)

(echo "HOUR: the field is the part of the turn that v is in: expect unsat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 319680689115991) (<= 0 t) (= v (+ (* 84375000 t) (* 3515625 g) e))))
(assert (and (<= 0 g) (< g 24) (<= 0 e) (< e 3515625)))
(define-fun f () Int (- (+ (* 8 M) (- 52808439228434136)) 4503599627370496))
(define-fun low () Int (- f (* 1073741824 t)))
(assert (jdouble.rne (* 1791001214243895 (+ 4503599627370496 v)) 140737488355328 M 8 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 1073741824)
  (<= (* 1073741824 g) (* 24 low)) (< (* 24 low) (* 1073741824 (+ g 1))))))
(check-sat)
(pop 1)

(echo "HOUR: with no units added some count gets another field: expect sat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 319680689115991) (<= 0 t) (= v (+ (* 84375000 t) (* 3515625 g) e))))
(assert (and (<= 0 g) (< g 24) (<= 0 e) (< e 3515625)))
(define-fun f () Int (- (+ (* 8 M) (- 52808439228434144)) 4503599627370496))
(define-fun low () Int (- f (* 1073741824 t)))
(assert (jdouble.rne (* 1791001214243895 (+ 4503599627370496 v)) 140737488355328 M 8 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 1073741824)
  (<= (* 1073741824 g) (* 24 low)) (< (* 24 low) (* 1073741824 (+ g 1))))))
(check-sat)
(pop 1)

(echo "MINUTE: v is in range, and x - 2^s * v is whole turns and the low bits: expect unsat")
(push 1)
(declare-const h Int) (declare-const m Int) (declare-const k Int)
(assert (and (<= 0 h) (< h 268435456) (<= 0 m) (< m 268435456) (<= 0 k) (< k 256)))
(define-fun x () Int (- (+ (* 68719476736 h) (* 256 m) k) 9223372036854775808))
(define-fun v () Int (+ (- (+ (* 268435456 h) m) (* 267187500 h)) 13848532))
(assert (not (and (<= 0 v) (<= v 334995918963967) (< h 4294967296) (< 267187500 4294967296)
  (= x (+ (* 3600000000 (+ (* 19 h) (- 2562047789))) (* 256 v) k)))))
(check-sat)
(pop 1)

(echo "MINUTE: 4 is the last place of the product: expect unsat")
(push 1)
(declare-const v Int)
(assert (and (<= 0 v) (<= v 334995918963967)))
(define-fun n () Int (* 2686501821365843 (+ 4503599627370496 v)))
(assert (not (and (<= (* 2251799813685248 4503599627370496) n)
  (<= n (* 2251799813685248 9007199254740991)))))
(check-sat)
(pop 1)

(echo "MINUTE: the field is the part of the turn that v is in: expect unsat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 334995918963967) (<= 0 t) (= v (+ (* 14062500 t) (* 234375 g) e))))
(assert (and (<= 0 g) (< g 60) (<= 0 e) (< e 234375)))
(define-fun f () Int (- (+ (* 4 M) (- 16988414943556246)) 4503599627370496))
(define-fun low () Int (- f (* 67108864 t)))
(assert (jdouble.rne (* 2686501821365843 (+ 4503599627370496 v)) 562949953421312 M 4 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 67108864)
  (<= (* 67108864 g) (* 60 low)) (< (* 60 low) (* 67108864 (+ g 1))))))
(check-sat)
(pop 1)

(echo "MINUTE: with no units added some count gets another field: expect sat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 334995918963967) (<= 0 t) (= v (+ (* 14062500 t) (* 234375 g) e))))
(assert (and (<= 0 g) (< g 60) (<= 0 e) (< e 234375)))
(define-fun f () Int (- (+ (* 4 M) (- 16988414943556248)) 4503599627370496))
(define-fun low () Int (- f (* 67108864 t)))
(assert (jdouble.rne (* 2686501821365843 (+ 4503599627370496 v)) 562949953421312 M 4 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 67108864)
  (<= (* 67108864 g) (* 60 low)) (< (* 60 low) (* 67108864 (+ g 1))))))
(check-sat)
(pop 1)

(echo "SECOND: v is in range, and x - 2^s * v is whole turns and the low bits: expect unsat")
(push 1)
(declare-const h Int) (declare-const m Int) (declare-const k Int)
(assert (and (<= 0 h) (< h 67108864) (<= 0 m) (< m 4294967296) (<= 0 k) (< k 64)))
(define-fun x () Int (- (+ (* 274877906944 h) (* 64 m) k) 9223372036854775808))
(define-fun v () Int (+ (- (+ (* 4294967296 h) m) (* 4294687500 h)) 81628))
(assert (not (and (<= 0 v) (<= v 18781086480871) (< h 4294967296) (< 4294687500 4294967296)
  (= x (+ (* 60000000 (+ (* 4581 h) (- 153722867281))) (* 64 v) k)))))
(check-sat)
(pop 1)

(echo "SECOND: 8 is the last place of the product: expect unsat")
(push 1)
(declare-const v Int)
(assert (and (<= 0 v) (<= v 18781086480871)))
(define-fun n () Int (* 5037190915060955 (+ 4503599627370496 v)))
(assert (not (and (<= (* 4503599627370496 4503599627370496) n)
  (<= n (* 4503599627370496 9007199254740991)))))
(check-sat)
(pop 1)

(echo "SECOND: the field is the part of the turn that v is in: expect unsat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 18781086480871) (<= 0 t) (= v (+ (* 937500 t) (* 15625 g) e))))
(assert (and (<= 0 g) (< g 60) (<= 0 e) (< e 15625)))
(define-fun f () Int (- (+ (* 8 M) (- 35793927693117140)) 4503599627370496))
(define-fun low () Int (- f (* 8388608 t)))
(assert (jdouble.rne (* 5037190915060955 (+ 4503599627370496 v)) 562949953421312 M 8 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 8388608)
  (<= (* 8388608 g) (* 60 low)) (< (* 60 low) (* 8388608 (+ g 1))))))
(check-sat)
(pop 1)

(echo "SECOND: with no units added some count gets another field: expect sat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 18781086480871) (<= 0 t) (= v (+ (* 937500 t) (* 15625 g) e))))
(assert (and (<= 0 g) (< g 60) (<= 0 e) (< e 15625)))
(define-fun f () Int (- (+ (* 8 M) (- 35793927693117144)) 4503599627370496))
(define-fun low () Int (- f (* 8388608 t)))
(assert (jdouble.rne (* 5037190915060955 (+ 4503599627370496 v)) 562949953421312 M 8 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 8388608)
  (<= (* 8388608 g) (* 60 low)) (< (* 60 low) (* 8388608 (+ g 1))))))
(check-sat)
(pop 1)

(echo "MINUTE_OF_TIME: 2 is the last place of the product: expect unsat")
(push 1)
(declare-const v Int)
(assert (and (<= 0 v) (<= v 42187499999)))
(define-fun n () Int (* 2750977865078623 (+ 4503599627370496 v)))
(assert (not (and (<= (* 2251799813685248 4503599627370496) n)
  (<= n (* 2251799813685248 9007199254740991)))))
(check-sat)
(pop 1)

(echo "MINUTE_OF_TIME: the field is the part of the turn that v is in: expect unsat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 42187499999) (<= 0 t) (= v (+ (* 1757812500 t) (* 29296875 g) e))))
(assert (and (<= 0 g) (< g 60) (<= 0 e) (< e 29296875)))
(define-fun f () Int (- (+ (* 2 M) (- 6500311832943995)) 4503599627370496))
(define-fun low () Int (- f (* 4294967296 t)))
(assert (jdouble.rne (* 2750977865078623 (+ 4503599627370496 v)) 1125899906842624 M 2 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 4294967296)
  (<= (* 4294967296 g) (* 60 low)) (< (* 60 low) (* 4294967296 (+ g 1))))))
(check-sat)
(pop 1)

(echo "MINUTE_OF_TIME: with no units added some count gets another field: expect sat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 42187499999) (<= 0 t) (= v (+ (* 1757812500 t) (* 29296875 g) e))))
(assert (and (<= 0 g) (< g 60) (<= 0 e) (< e 29296875)))
(define-fun f () Int (- (+ (* 2 M) (- 6500311832943996)) 4503599627370496))
(define-fun low () Int (- f (* 4294967296 t)))
(assert (jdouble.rne (* 2750977865078623 (+ 4503599627370496 v)) 1125899906842624 M 2 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 4294967296)
  (<= (* 4294967296 g) (* 60 low)) (< (* 60 low) (* 4294967296 (+ g 1))))))
(check-sat)
(pop 1)

(echo "SECOND_OF_TIME: 4 is the last place of the product: expect unsat")
(push 1)
(declare-const v Int)
(assert (and (<= 0 v) (<= v 168749999999)))
(define-fun n () Int (* 2579041748511209 (+ 4503599627370496 v)))
(assert (not (and (<= (* 2251799813685248 4503599627370496) n)
  (<= n (* 2251799813685248 9007199254740991)))))
(check-sat)
(pop 1)

(echo "SECOND_OF_TIME: the field is the part of the turn that v is in: expect unsat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 168749999999) (<= 0 t) (= v (+ (* 117187500 t) (* 1953125 g) e))))
(assert (and (<= 0 g) (< g 60) (<= 0 e) (< e 1953125)))
(define-fun f () Int (- (+ (* 4 M) (- 16128734360719174)) 4503599627370496))
(define-fun low () Int (- f (* 536870912 t)))
(assert (jdouble.rne (* 2579041748511209 (+ 4503599627370496 v)) 562949953421312 M 4 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 536870912)
  (<= (* 536870912 g) (* 60 low)) (< (* 60 low) (* 536870912 (+ g 1))))))
(check-sat)
(pop 1)

(echo "SECOND_OF_TIME: with no units added some count gets another field: expect sat")
(push 1)
(declare-const v Int) (declare-const t Int) (declare-const g Int) (declare-const e Int)
(declare-const M Int)
(assert (and (<= 0 v) (<= v 168749999999) (<= 0 t) (= v (+ (* 117187500 t) (* 1953125 g) e))))
(assert (and (<= 0 g) (< g 60) (<= 0 e) (< e 1953125)))
(define-fun f () Int (- (+ (* 4 M) (- 16128734360719176)) 4503599627370496))
(define-fun low () Int (- f (* 536870912 t)))
(assert (jdouble.rne (* 2579041748511209 (+ 4503599627370496 v)) 562949953421312 M 4 1))
(assert (not (and (<= 0 f) (< f 4503599627370496) (<= 0 low) (< low 536870912)
  (<= (* 536870912 g) (* 60 low)) (< (* 60 low) (* 536870912 (+ g 1))))))
(check-sat)
(pop 1)
