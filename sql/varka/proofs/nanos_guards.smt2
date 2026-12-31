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

; The guards of a nanosecond timestamp's conversions and sums (VARKA-662). A guard is one
; lane formula whose sign bit is set where a value is outside its range; a loop ORs it
; into one accumulator and reads the sign once. Three forms: the window,
; (v - lo) | (hi - v); the sum, (x ^ r) & (y ^ r) for r = x + y; and the floor, x & ~r for
; r the floor of x to a multiple. Each is stated over the signs of its wrapping terms: the
; sign of a | b is set where either's is, of a & b where both are, of a ^ b where the two
; differ, and of ~a where a's is not. The literal is 1:00:01.5 and the zone's offset eight
; hours behind UTC, those of the row's study. No kernel holds these guards yet (row 699).
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)
(declare-const v Int)
(declare-const x Int)
(declare-const y Int)
(declare-const lo Int)
(declare-const hi Int)
(declare-const w Int)
(assert (and (jlong.in v) (jlong.in x) (jlong.in y) (jlong.in lo) (jlong.in hi)
  (jint.in w)))
; The window's sign in long lanes and in int lanes; the sum's; the floor's.
(define-fun win ((a Int) (l Int) (h Int)) Bool
  (or (< (jlong.sub a l) 0) (< (jlong.sub h a) 0)))
(define-fun wini ((a Int) (l Int) (h Int)) Bool
  (or (< (jint.sub a l) 0) (< (jint.sub h a) 0)))
(define-fun ovf ((a Int) (b Int)) Bool
  (and (distinct (< a 0) (< (jlong.add a b) 0))
    (distinct (< b 0) (< (jlong.add a b) 0))))
(define-fun flr ((a Int) (h Int)) Int (jlong.mul (jlong.floorDiv a h) h))
(define-fun wrapped ((a Int) (h Int)) Bool (and (< a 0) (>= (flr a h) 0)))

(echo "window: exact for every long, whatever the window, where hi - lo is under 2^63: expect unsat")
(push 1)
(assert (and (<= lo hi) (<= (- hi lo) jlong.MAX)))
(assert (not (= (win v lo hi) (or (< v lo) (> v hi)))))
(check-sat)
(pop 1)

(echo "window: a window of 2^63 or more is not exact, so a bound at an end of a long takes another form: expect sat")
(push 1)
(assert (= lo jlong.MIN))
(assert (= hi 9223372033253275807))
(assert (not (= (win v lo hi) (or (< v lo) (> v hi)))))
(check-sat)
(pop 1)

(echo "window of int lanes: exact for every int where hi - lo is under 2^31: expect unsat")
(push 1)
(assert (and (jint.in lo) (jint.in hi) (<= lo hi) (<= (- hi lo) jint.MAX)))
(assert (not (= (wini w lo hi) (or (< w lo) (> w hi)))))
(check-sat)
(pop 1)

(echo "window R1 to R2, m in -9223372036854775 to 9223372036854774: exact for every long: expect unsat")
(push 1)
(assert (not (= (win v (- 9223372036854775) 9223372036854774) (or (< v (- 9223372036854775)) (> v 9223372036854774)))))
(check-sat)
(pop 1)

(echo "window R1 to R2, m: one under and one over decline, the two ends do not: expect unsat")
(push 1)
(assert (not (and (win (- 9223372036854776) (- 9223372036854775) 9223372036854774) (win 9223372036854775 (- 9223372036854775) 9223372036854774)
  (not (win (- 9223372036854775) (- 9223372036854775) 9223372036854774)) (not (win 9223372036854774 (- 9223372036854775) 9223372036854774)))))
(check-sat)
(pop 1)

(echo "window R3 to R1, s in -9223372036854 to 9223372036853: exact for every long: expect unsat")
(push 1)
(assert (not (= (win v (- 9223372036854) 9223372036853) (or (< v (- 9223372036854)) (> v 9223372036853)))))
(check-sat)
(pop 1)

(echo "window R3 to R1, s: one under and one over decline, the two ends do not: expect unsat")
(push 1)
(assert (not (and (win (- 9223372036855) (- 9223372036854) 9223372036853) (win 9223372036854 (- 9223372036854) 9223372036853)
  (not (win (- 9223372036854) (- 9223372036854) 9223372036853)) (not (win 9223372036853 (- 9223372036854) 9223372036853)))))
(check-sat)
(pop 1)

(echo "window R3 to R2, s in -9223372036 to 9223372035: exact for every long: expect unsat")
(push 1)
(assert (not (= (win v (- 9223372036) 9223372035) (or (< v (- 9223372036)) (> v 9223372035)))))
(check-sat)
(pop 1)

(echo "window R3 to R2, s: one under and one over decline, the two ends do not: expect unsat")
(push 1)
(assert (not (and (win (- 9223372037) (- 9223372036) 9223372035) (win 9223372036 (- 9223372036) 9223372035)
  (not (win (- 9223372036) (- 9223372036) 9223372035)) (not (win 9223372035 (- 9223372036) 9223372035)))))
(check-sat)
(pop 1)

(echo "window R3 to R4, s in -185542587187200 to 185542587187199: exact for every long: expect unsat")
(push 1)
(assert (not (= (win v (- 185542587187200) 185542587187199) (or (< v (- 185542587187200)) (> v 185542587187199)))))
(check-sat)
(pop 1)

(echo "window R3 to R4, s: one under and one over decline, the two ends do not: expect unsat")
(push 1)
(assert (not (and (win (- 185542587187201) (- 185542587187200) 185542587187199) (win 185542587187200 (- 185542587187200) 185542587187199)
  (not (win (- 185542587187200) (- 185542587187200) 185542587187199)) (not (win 185542587187199 (- 185542587187200) 185542587187199)))))
(check-sat)
(pop 1)

(echo "window R4 to R1, d in -106751991 to 106751990: exact for every long: expect unsat")
(push 1)
(assert (not (= (win v (- 106751991) 106751990) (or (< v (- 106751991)) (> v 106751990)))))
(check-sat)
(pop 1)

(echo "window R4 to R1, d: one under and one over decline, the two ends do not: expect unsat")
(push 1)
(assert (not (and (win (- 106751992) (- 106751991) 106751990) (win 106751991 (- 106751991) 106751990)
  (not (win (- 106751991) (- 106751991) 106751990)) (not (win 106751990 (- 106751991) 106751990)))))
(check-sat)
(pop 1)

(echo "window R4 to R2, d in -106751 to 106750: exact for every long: expect unsat")
(push 1)
(assert (not (= (win v (- 106751) 106750) (or (< v (- 106751)) (> v 106750)))))
(check-sat)
(pop 1)

(echo "window R4 to R2, d: one under and one over decline, the two ends do not: expect unsat")
(push 1)
(assert (not (and (win (- 106752) (- 106751) 106750) (win 106751 (- 106751) 106750)
  (not (win (- 106751) (- 106751) 106750)) (not (win 106750 (- 106751) 106750)))))
(check-sat)
(pop 1)

(echo "window the interval of a sum in R2, q in -9223372036854775 to 9223372036854774: exact for every long: expect unsat")
(push 1)
(assert (not (= (win v (- 9223372036854775) 9223372036854774) (or (< v (- 9223372036854775)) (> v 9223372036854774)))))
(check-sat)
(pop 1)

(echo "window the interval of a sum in R2, q: one under and one over decline, the two ends do not: expect unsat")
(push 1)
(assert (not (and (win (- 9223372036854776) (- 9223372036854775) 9223372036854774) (win 9223372036854775 (- 9223372036854775) 9223372036854774)
  (not (win (- 9223372036854775) (- 9223372036854775) 9223372036854774)) (not (win 9223372036854774 (- 9223372036854775) 9223372036854774)))))
(check-sat)
(pop 1)

(echo "window R4 to R1, d in int lanes: exact for every int: expect unsat")
(push 1)
(assert (not (= (wini w (- 106751991) 106751990) (or (< w (- 106751991)) (> w 106751990)))))
(check-sat)
(pop 1)

(echo "window R4 to R2, d in int lanes: exact for every int: expect unsat")
(push 1)
(assert (not (= (wini w (- 106751) 106750) (or (< w (- 106751)) (> w 106750)))))
(check-sat)
(pop 1)

(echo "sum: the sign is set exactly where x + y is no long: expect unsat")
(push 1)
(assert (not (= (ovf x y) (not (jlong.in (+ x y))))))
(check-sat)
(pop 1)

(echo "sum of the literal in R1: declines exactly above 9223372033253275807: expect unsat")
(push 1)
(assert (not (= (ovf x 3601500000) (> x 9223372033253275807))))
(check-sat)
(pop 1)

(echo "sum of the literal in R2: declines exactly above 9223368435354775807: expect unsat")
(push 1)
(assert (not (= (ovf x 3601500000000) (> x 9223368435354775807))))
(check-sat)
(pop 1)

(echo "sum of the zone's offset in R1: declines exactly under -9223372008054775808: expect unsat")
(push 1)
(assert (not (= (ovf x (- 28800000000)) (< x (- 9223372008054775808)))))
(check-sat)
(pop 1)

(echo "sum of the zone's offset in R2: declines exactly under -9223343236854775808: expect unsat")
(push 1)
(assert (not (= (ovf x (- 28800000000000)) (< x (- 9223343236854775808)))))
(check-sat)
(pop 1)

(echo "floor to an hour in R1: the sign is set exactly under -9223372036800000000: expect unsat")
(push 1)
(assert (not (= (wrapped x 3600000000) (< x (- 9223372036800000000)))))
(check-sat)
(pop 1)

(echo "floor to an hour in R1: from -9223372036800000000 on the lanes' floor is the exact one: expect unsat")
(push 1)
(assert (>= x (- 9223372036800000000)))
(assert (not (= (flr x 3600000000) (* (div x 3600000000) 3600000000))))
(check-sat)
(pop 1)

(echo "floor to an hour in R1: after the literal's sum it needs no guard: expect unsat")
(push 1)
(assert (jlong.in (+ x 3601500000)))
(assert (< (+ x 3601500000) (- 9223372036800000000)))
(check-sat)
(pop 1)

(echo "floor to an hour in R2: the sign is set exactly under -9223369200000000000: expect unsat")
(push 1)
(assert (not (= (wrapped x 3600000000000) (< x (- 9223369200000000000)))))
(check-sat)
(pop 1)

(echo "floor to an hour in R2: from -9223369200000000000 on the lanes' floor is the exact one: expect unsat")
(push 1)
(assert (>= x (- 9223369200000000000)))
(assert (not (= (flr x 3600000000000) (* (div x 3600000000000) 3600000000000))))
(check-sat)
(pop 1)

(echo "floor to an hour in R2: after the literal's sum it needs no guard: expect unsat")
(push 1)
(assert (jlong.in (+ x 3601500000000)))
(assert (< (+ x 3601500000000) (- 9223369200000000000)))
(check-sat)
(pop 1)
