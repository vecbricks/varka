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

; time_from_seconds over a DOUBLE x (VARKA-911), as VarkaTimeCompiler.timeFromFloatingSeconds
; builds it. Spark rounds D, the shortest decimal that reads back as x, half up to a microsecond.
; With S = 1.5 * 2^52, every operation an IEEE one:
;
;   low = x * 1e6 - 0.5,  m = (low + S) - S,  t = (m + 0.5) / 1e6,
;   nanos = m * 1000 + (t <= x ? 1000 : 0)
;
; VARKA-911.md 3 shows on paper that t <= x exactly where D >= T, T = (m + 0.5) / 10^6 in exact
; arithmetic: rounding to a double keeps order, and T has too few digits to share its double with
; another decimal as short. These checks are the rest: the candidate m is near enough that the
; answer is m or m + 1, the digits T has, that t is one rounding of T, and where the guard
; (-5.0E-7, 86399.9999995) ends.
;
; The doubles are exact rationals beside their roundings' largest errors, for |x| < 86400 < 2^17:
; half an ulp of x is 2^-37 at most, of x * 1e6 and of the difference, both below 2^37, 2^-17; the
; sum with S, in [2^52, 2^53) where doubles are the integers, is the nearest integer, and taking S
; away is exact. The decimal D is within half an ulp of x.
;
; Written by hand: a change of the kernel's constants must be made here too. Run by
; dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)

(define-fun ts.near ((a Real) (b Real) (e Real)) Bool (and (<= (- a b) e) (<= (- b a) e)))
(define-fun ts.half17 () Real (/ 1 131072))
(define-fun ts.half37 () Real (/ 1 137438953472))
; The rounding of the product and of the difference, and the decimal's distance from x.
(define-fun ts.low ((x Real) (p Real) (low Real)) Bool
  (and (ts.near p (* x 1000000) ts.half17) (ts.near low (- p (/ 1 2)) ts.half17)))
(define-fun ts.guard ((x Real)) Bool (and (< (/ (- 5) 10000000) x) (< x (/ 863999999995 10000000))))
; Spark's count of microseconds for a decimal above -1/2 of one: HALF_UP is floor(v + 1/2) there.
(define-fun ts.spark ((d Real)) Int (to_int (+ (* d 1000000) (/ 1 2))))

(push)
(declare-const x Real) (declare-const p Real) (declare-const low Real)
(declare-const d Real) (declare-const m Int)
(assert (ts.guard x))
(assert (ts.low x p low))
(assert (ts.near (to_real m) low (/ 1 2)))
(assert (ts.near d x ts.half37))
(assert (not (and (<= (- (to_real m) (/ 1 2)) (* d 1000000))
                  (< (* d 1000000) (+ (to_real m) (/ 3 2))))))
(echo "the decimal's microseconds lie in [m - 1/2, m + 3/2) for every x in the guard: expect unsat")
(check-sat)
(pop)

(push)
(declare-const x Real) (declare-const p Real) (declare-const low Real)
(declare-const d Real) (declare-const m Int)
(assert (ts.guard x))
(assert (ts.near p (* x 1000000) ts.half17))
(assert (= low p))
(assert (ts.near (to_real m) low (/ 1 2)))
(assert (ts.near d x ts.half37))
(assert (not (and (<= (- (to_real m) (/ 1 2)) (* d 1000000))
                  (< (* d 1000000) (+ (to_real m) (/ 3 2))))))
(echo "and not with the half left out of the difference: expect sat")
(check-sat)
(pop)

(push)
(declare-const d Real) (declare-const m Int)
(assert (<= (- (to_real m) (/ 1 2)) (* d 1000000)))
(assert (< (* d 1000000) (+ (to_real m) (/ 3 2))))
(assert (not (= (ts.spark d)
                (+ m (ite (>= (* d 1000000) (+ (to_real m) (/ 1 2))) 1 0)))))
(echo "in that interval Spark's count is m + 1 from the half above m, and m below it: expect unsat")
(check-sat)
(pop)

(push)
(declare-const x Real) (declare-const p Real) (declare-const low Real) (declare-const m Int)
(assert (ts.guard x))
(assert (ts.low x p low))
(assert (ts.near (to_real m) low (/ 1 2)))
(assert (not (and (<= (- 1) m) (<= m 86399999999)
                  (< (* 5 (+ (* 2 m) 1)) 1000000000000) (< (* 1000 (+ m 1)) 140737488355328))))
(echo "m is in [-1, 86399999999], so m + 1/2 is exact, T = 5(2m + 1) / 10^7 has at most 12 digits, and the nanoseconds are below 2^47: expect unsat")
(check-sat)
(pop)

(push)
(declare-const d Real)
(assert (or (= d (/ (- 5) 10000000)) (= d (/ 863999999995 10000000))))
(assert (not (or (= (to_int (+ (* d 1000000) (/ 1 2))) 0)
                 (= (to_int (+ (* d 1000000) (/ 1 2))) 86400000000))))
(echo "rounded by the floor, those halves are 0 and the whole day, and HALF_UP takes the negative one to -1: expect unsat")
(check-sat)
(pop)

(push)
(declare-const d Real)
(assert (< (/ (- 5) 10000000) d))
(assert (< d (/ 863999999995 10000000)))
(assert (not (and (<= 0 (ts.spark d)) (< (ts.spark d) 86400000000))))
(echo "every decimal strictly between them is a microsecond of the day: expect unsat")
(check-sat)
(pop)
