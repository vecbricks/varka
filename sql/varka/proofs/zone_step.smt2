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

; A step of a time zone kernel with no mask (VARKA-689). x is a live instant of a batch from
; least to greatest, at the instant of a change inside it, and delta what the offset changes
; by. VarkaZoneLowering.emitToLocalNoMask adds, in wrapping long arithmetic,
;
;   ((~x + at) >> 63) & delta
;
; which is delta where x >= at and 0 elsewhere as long as at - 1 - x is a long. A batch
; whose span is over STEP_NO_MASK_MAX_SPAN is declined: VarkaBatchArgs.dataOf finds it by
; the sign of the wrapped greatest - least. The bound is one microsecond inside the widest
; span the step is exact for, and the check past that has a counterexample.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic QF_NIA)

(echo "~x + at is the wrapped at - 1 - x for every two longs: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int)
(assert (and (jlong.in x) (jlong.in at)))
(assert (not (= (jlong.add (jlong.not x) at) (jlong.wrap (- (- at 1) x)))))
(check-sat)
(pop 1)

(echo "over a batch the caller lets through the sign word is -1 where the change is reached and 0 elsewhere: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int)
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest) (<= least x) (<= x greatest)))
(assert (and (< least at) (<= at greatest)))
(define-fun sign () Int (jlong.shr (jlong.add (jlong.not x) at) 63))
(define-fun reached () Int (ite (>= x at) (- 1) 0))
(assert (<= (- greatest least) 9223372036854775807))
(assert (not (= sign reached)))
(check-sat)
(pop 1)

(echo "and it is still so one microsecond past that bound: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int)
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest) (<= least x) (<= x greatest)))
(assert (and (< least at) (<= at greatest)))
(define-fun sign () Int (jlong.shr (jlong.add (jlong.not x) at) 63))
(define-fun reached () Int (ite (>= x at) (- 1) 0))
(assert (= (- greatest least) 9223372036854775808))
(assert (not (= sign reached)))
(check-sat)
(pop 1)

(echo "two microseconds past it a row before the change takes the step: expect sat")
(push 1)
(declare-const x Int) (declare-const at Int)
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest) (<= least x) (<= x greatest)))
(assert (and (< least at) (<= at greatest)))
(define-fun sign () Int (jlong.shr (jlong.add (jlong.not x) at) 63))
(define-fun reached () Int (ite (>= x at) (- 1) 0))
(assert (= (- greatest least) 9223372036854775809))
(assert (not (= sign reached)))
(check-sat)
(pop 1)

(echo "for least <= greatest the wrapped difference is negative exactly where the span is over the bound: expect unsat")
(push 1)
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest) (<= least greatest)))
(assert (not (= (< (jlong.sub greatest least) 0) (> (- greatest least) 9223372036854775807))))
(check-sat)
(pop 1)

(echo "a step to spare, whose difference is 0, adds 0 to every long, a null row's too: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int)
(assert (and (jlong.in x) (= at 9223372036854775807)))
(define-fun sign () Int (jlong.shr (jlong.add (jlong.not x) at) 63))
(define-fun reached () Int (ite (>= x at) (- 1) 0))
(assert (not (= (jlong.and.sign sign 0) 0)))
(check-sat)
(pop 1)

(echo "with a difference of 1 in its place some long takes it: expect sat")
(push 1)
(declare-const x Int) (declare-const at Int)
(assert (and (jlong.in x) (= at 9223372036854775807)))
(define-fun sign () Int (jlong.shr (jlong.add (jlong.not x) at) 63))
(define-fun reached () Int (ite (>= x at) (- 1) 0))
(assert (not (= (jlong.and.sign sign 1) 0)))
(check-sat)
(pop 1)
