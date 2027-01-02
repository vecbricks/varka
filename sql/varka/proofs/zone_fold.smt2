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

; The local time of an instant x in a zone of one offset o (VARKA-657), both in
; microseconds: VarkaZoneCompiler.plusOffset emits x + o in wrapping long arithmetic under
; a guard on x alone, the same for every offset. An offset is at most 18 hours either way
; (ZoneOffset.MAX). Beside each claim its neighbour, one microsecond outside the guard.
;
; A field of the clock reads the local time up to whole days (VARKA-879):
; VarkaZoneCompiler.clockOperand emits x + (((x >> 63) & day) + (o mod day - day)), with no
; guard. The and with the sign's word is the day before 1970 and 0 after it. Below c is
; o mod day - day, stated by its quotient: o = c + day * q.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic QF_NIA)

(echo "x + o does not wrap for a guarded x and any offset: expect unsat")
(push 1)
(declare-const o Int)
(assert (and (<= (- 64800000000) o) (<= o 64800000000)))
(declare-const x Int)
(assert (and (<= (- 9223371972054775808) x) (<= x 9223371972054775807)))
(assert (not (= (jlong.add x o) (+ x o))))
(check-sat)
(pop 1)

(echo "x + o wraps for some offset one microsecond over the guard: expect sat")
(push 1)
(declare-const o Int)
(assert (and (<= (- 64800000000) o) (<= o 64800000000)))
(declare-const x Int)
(assert (= x 9223371972054775808))
(assert (not (= (jlong.add x o) (+ x o))))
(check-sat)
(pop 1)

(echo "x + o wraps for some offset one microsecond under the guard: expect sat")
(push 1)
(declare-const o Int)
(assert (and (<= (- 64800000000) o) (<= o 64800000000)))
(declare-const x Int)
(assert (= x (- 9223371972054775809)))
(assert (not (= (jlong.add x o) (+ x o))))
(check-sat)
(pop 1)

(echo "the clock's count does not wrap, and is the local time less whole days: expect unsat")
(push 1)
(declare-const o Int)
(assert (and (<= (- 64800000000) o) (<= o 64800000000)))
(declare-const x Int)
(assert (and (<= (- 9223372036854775808) x) (<= x 9223372036854775807)))
(declare-const c Int) (declare-const q Int)
(assert (and (= o (+ c (* 86400000000 q))) (<= (- 86400000000) c) (< c 0)))
(define-fun up () Int (jlong.add (ite (< x 0) 86400000000 0) c))
(assert (not (and (= (jlong.add x up) (+ x up))
  (= (- (+ x up) (+ x o)) (* 86400000000 (- (ite (< x 0) 1 0) q))))))
(check-sat)
(pop 1)

(echo "with no day added before 1970 the clock's count wraps for some instant: expect sat")
(push 1)
(declare-const o Int)
(assert (and (<= (- 64800000000) o) (<= o 64800000000)))
(declare-const x Int)
(assert (and (<= (- 9223372036854775808) x) (<= x 9223372036854775807)))
(declare-const c Int) (declare-const q Int)
(assert (and (= o (+ c (* 86400000000 q))) (<= (- 86400000000) c) (< c 0)))
(assert (not (= (jlong.add x c) (+ x c))))
(check-sat)
(pop 1)
