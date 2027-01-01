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


; The split of a count of nanoseconds and its carry, as VarkaNanosCompiler emits them for
; timestampadd(NANOSECOND, q, ts) (VARKA-675). Written by hand; run by dev/varka_prove.sh, which
; inserts java.smt2 after the set-logic line.
;
;   splitCount:  lifted = q + LIFT * 1000,  d = lifted / 1000,  a = d - LIFT,  r = lifted - d * 1000
;                for q guarded to [-LIFT * 1000, LIFT * 1000 - 1], LIFT = floor(2^51 / 1000)
;   plusNanos:   s = n + r,  carry = (999 - s) >> 63,  micros = m + (a - carry),
;                nanos = s + (carry & -1000)
;
; The division is exact under ConstDivide.EXACT_DIVIDEND_BOUND, 2^52, which long_divide.smt2
; holds; here it is Java's quotient.

(set-logic QF_NIA)

(define-fun lift () Int 2251799813685)
(define-fun lifted ((q Int)) Int (jlong.add q (* lift 1000)))
(define-fun quot ((q Int)) Int (jlong.div (lifted q) 1000))
(define-fun a ((q Int)) Int (jlong.sub (quot q) lift))
(define-fun r ((q Int)) Int (jlong.sub (lifted q) (jlong.mul (quot q) 1000)))
(define-fun carry ((s Int)) Int (jlong.shr (jlong.sub 999 s) 63))
(define-fun nanos ((s Int)) Int (jlong.add s (jlong.and.sign (carry s) (- 1000))))

(echo "a guarded count lifted is not negative and under the bound the division is exact to: expect unsat")
(push 1)
(declare-const q Int)
(assert (and (<= (- (* lift 1000)) q) (< q (* lift 1000))))
(assert (not (and (= (lifted q) (+ q (* lift 1000))) (<= 0 (lifted q))
  (< (lifted q) 4503599627370496))))
(check-sat)
(pop 1)

(echo "one count below the guard lifts to a negative dividend: expect sat")
(push 1)
(declare-const q Int)
(assert (= q (- (- (* lift 1000)) 1)))
(assert (< (lifted q) 0))
(check-sat)
(pop 1)

(echo "every int count is inside the guard: expect unsat")
(push 1)
(declare-const q Int)
(assert (and (<= (- 2147483648) q) (<= q 2147483647)))
(assert (not (and (<= (- (* lift 1000)) q) (< q (* lift 1000)))))
(check-sat)
(pop 1)

(echo "the two parts of a guarded count are its floor quotient and remainder by 1000: expect unsat")
(push 1)
(declare-const q Int)
(assert (and (<= (- (* lift 1000)) q) (< q (* lift 1000))))
(assert (not (and (= (a q) (div q 1000)) (= (r q) (mod q 1000)))))
(check-sat)
(pop 1)

(echo "the words of a sum are the floor quotient and remainder of the nanoseconds' sum: expect unsat")
(push 1)
(declare-const n Int) (declare-const r0 Int) (declare-const a0 Int)
(assert (and (<= 0 n) (<= n 999) (<= 0 r0) (<= r0 999)))
(assert (and (<= (- 9223372036854776) a0) (<= a0 9223372036854775)))
(define-fun s () Int (+ n r0))
(assert (not (and (= (jlong.sub a0 (carry s)) (+ a0 (div s 1000))) (= (nanos s) (mod s 1000)))))
(check-sat)
(pop 1)

(echo "a carry taken at 1000 and not past 999 is wrong: expect sat")
(push 1)
(declare-const s Int)
(assert (and (<= 0 s) (<= s 1998)))
(assert (not (= (ite (< (jlong.sub 1000 s) 0) 1 0) (div s 1000))))
(check-sat)
(pop 1)

; unix_nanos(ts), DECIMAL(21, 0), as VarkaDecimalCompiler emits it: the product m * 1000 over two
; words, then lo = product.lo + n and hi = product.hi + (lo <u product.lo). The words are here the
; unsigned low one and the signed high one of an integer.
;
;   guard:  |m| <= 10^18 - 1

(define-fun word () Int 18446744073709551616)
(define-fun lowOf ((v Int)) Int (mod v word))
(define-fun highOf ((v Int)) Int (div v word))
(define-fun lowSum ((m Int) (n Int)) Int (mod (+ (lowOf (* m 1000)) n) word))
(define-fun highSum ((m Int) (n Int)) Int
  (+ (highOf (* m 1000)) (ite (< (lowSum m n) (lowOf (* m 1000))) 1 0)))
(define-fun guarded ((m Int)) Bool
  (and (<= (- 999999999999999999) m) (<= m 999999999999999999)))

(echo "the two words of unix_nanos are m * 1000 + n, of 21 digits at most: expect unsat")
(push 1)
(declare-const m Int) (declare-const n Int)
(assert (and (guarded m) (<= 0 n) (<= n 999)))
(assert (not (and (= (+ (* (highSum m n) word) (lowSum m n)) (+ (* m 1000) n))
  (< (- 1000000000000000000000) (+ (* m 1000) n))
  (< (+ (* m 1000) n) 1000000000000000000000))))
(check-sat)
(pop 1)

(echo "past the guard the value has 22 digits, but for 999 values of one microsecond: expect unsat")
(push 1)
(declare-const m Int) (declare-const n Int)
(assert (and (not (guarded m)) (<= 0 n) (<= n 999)))
(assert (not (and (= m (- 1000000000000000000)) (>= n 1))))
(assert (and (< (- 1000000000000000000000) (+ (* m 1000) n))
  (< (+ (* m 1000) n) 1000000000000000000000)))
(check-sat)
(pop 1)

(echo "a high word without the carry is wrong: expect sat")
(push 1)
(declare-const m Int) (declare-const n Int)
(assert (and (guarded m) (<= 0 n) (<= n 999)))
(assert (not (= (highOf (* m 1000)) (highOf (+ (* m 1000) n)))))
(check-sat)
(pop 1)
