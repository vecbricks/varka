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

; One step of the local time of an instant x (VARKA-684), all in microseconds: from the
; instant at on, a zone's offset is greater by delta. VarkaZoneLowering compares, x >= at,
; and adds delta under the mask (ZoneStep.MASKED_ADD) or blends in the offset after the
; change (BLEND). Where two long lanes have no cheap mask the step can be the sign word
; (at - 1 - x) >> 63, and delta. That is the compare exactly where at - 1 - x is a long.
;
; Two instants 18 hours inside the ends of a long do not give that. The span of the batch
; does: a change of the batch has least < at <= greatest, and a row least <= x <= greatest,
; so at - 1 - x is a long while greatest - least is one (STEP_NO_MASK_MAX_SPAN). A step to
; spare, at = Long.MAX_VALUE and delta = 0, adds 0 for every long.
;
; Five checks are of the faults VarkaZonePlantedFaultSuite plants in a batch's
; arguments: a threshold a microsecond later is > for >=, a negated delta is the delta
; subtracted, a step with either moved threshold differs from the step, and the sum with
; a negated delta differs from the sum.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic QF_NIA)

(define-fun signs ((at Int) (x Int)) Int
  (jlong.shr (jlong.sub (jlong.sub at 1) x) 63))
(define-fun unmasked ((at Int) (delta Int) (x Int)) Int
  (jlong.and.sign (signs at x) delta))
(define-fun masked ((at Int) (delta Int) (x Int)) Int (ite (>= x at) delta 0))
(define-fun inside ((v Int)) Bool
  (and (<= (+ jlong.MIN 64800000000) v) (<= v (- jlong.MAX 64800000000))))
(define-fun offset ((v Int)) Bool (and (<= (- 64800000000) v) (<= v 64800000000)))

(echo "the shift of at - 1 - x by 63 is a sign word, 0 or -1, for every pair of longs: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (not (or (= (signs at x) 0) (= (signs at x) (- 1)))))
(check-sat)
(pop 1)

(echo "where at - 1 - x is a long, the step with no mask is the compare and select: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (jlong.in (- (- at 1) x)))
(assert (not (= (unmasked at delta x) (masked at delta x))))
(check-sat)
(pop 1)

(echo "a batch whose span is at most STEP_NO_MASK_MAX_SPAN: for an instant and a change of it, at - 1 and at - 1 - x are longs: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest)))
(assert (and (<= least x) (<= x greatest) (< least at) (<= at greatest)))
(assert (<= (- greatest least) 9223372036854775807))
(assert (not (and (jlong.in (- at 1)) (jlong.in (- (- at 1) x)))))
(check-sat)
(pop 1)

(echo "a batch whose span is at most STEP_NO_MASK_MAX_SPAN: the step with no mask is the compare and select: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest)))
(assert (and (<= least x) (<= x greatest) (< least at) (<= at greatest)))
(assert (<= (- greatest least) 9223372036854775807))
(assert (not (= (unmasked at delta x) (masked at delta x))))
(check-sat)
(pop 1)

(echo "a span one past the bound, 2^63: at - 1 - x is still a long: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest)))
(assert (and (<= least x) (<= x greatest) (< least at) (<= at greatest)))
(assert (= (- greatest least) 9223372036854775808))
(assert (not (jlong.in (- (- at 1) x))))
(check-sat)
(pop 1)

(echo "a span two past the bound, 2^63 + 1: at - 1 - x leaves a long and the step differs: expect sat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest)))
(assert (and (<= least x) (<= x greatest) (< least at) (<= at greatest)))
(assert (= (- greatest least) 9223372036854775809))
(assert (not (jlong.in (- (- at 1) x))))
(assert (not (= (unmasked at delta x) (masked at delta x))))
(check-sat)
(pop 1)

(echo "the bounds of the sums alone do not give the step: an instant and a change 18 hours inside a long's ends: expect sat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (and (inside x) (inside at)))
(assert (not (= (unmasked at delta x) (masked at delta x))))
(check-sat)
(pop 1)

(echo "the witness, x = Long.MIN_VALUE + 18 h, at = 18 h + 1 us, delta = 1 h: the step adds the delta where the select adds 0: expect unsat")
(push 1)
(define-fun x () Int (+ jlong.MIN 64800000000))
(define-fun at () Int 64800000001)
(define-fun delta () Int 3600000000)
(assert (not (and (= (unmasked at delta x) delta) (= (masked at delta x) 0))))
(check-sat)
(pop 1)

(echo "a step that never comes, at = Long.MAX_VALUE and delta = 0, adds 0 for every long: expect unsat")
(push 1)
(declare-const x Int)
(assert (jlong.in x))
(assert (not (and (= (unmasked 9223372036854775807 0 x) 0) (= (masked 9223372036854775807 0 x) 0))))
(check-sat)
(pop 1)

(echo "an instant 18 hours inside a long's ends plus an offset within 18 hours does not wrap: expect unsat")
(push 1)
(declare-const x Int) (declare-const o Int)
(assert (and (inside x) (offset o)))
(assert (not (= (jlong.add x o) (+ x o))))
(check-sat)
(pop 1)

(echo "one microsecond nearer the high end the sum wraps: expect sat")
(push 1)
(declare-const x Int) (declare-const o Int)
(assert (= x (+ (- jlong.MAX 64800000000) 1)))
(assert (offset o))
(assert (not (= (jlong.add x o) (+ x o))))
(check-sat)
(pop 1)

(echo "one microsecond nearer the low end the sum wraps: expect sat")
(push 1)
(declare-const x Int) (declare-const o Int)
(assert (= x (- (+ jlong.MIN 64800000000) 1)))
(assert (offset o))
(assert (not (= (jlong.add x o) (+ x o))))
(check-sat)
(pop 1)

(echo "two wrapping adds are the wrap of the whole sum, so the order of the adds does not matter: expect unsat")
(push 1)
(declare-const a Int) (declare-const b Int) (declare-const c Int)
(assert (and (jlong.in a) (jlong.in b) (jlong.in c)))
(assert (not (= (jlong.add (jlong.add a b) c) (jlong.wrap (+ a b c)))))
(check-sat)
(pop 1)

(echo "MASKED_ADD: the instant plus the offset before, plus the delta where x >= at, is the instant plus the offset in force: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int)
(declare-const before Int) (declare-const after Int)
(assert (and (inside x) (jlong.in at) (offset before) (offset after)))
(define-fun delta () Int (jlong.sub after before))
(define-fun local () Int (+ x (ite (>= x at) after before)))
(assert (not (= (jlong.add (jlong.add x before) (masked at delta x)) local)))
(check-sat)
(pop 1)

(echo "BLEND: the instant plus the offset before, or the offset before plus the delta where x >= at, is the instant plus the offset in force: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int)
(declare-const before Int) (declare-const after Int)
(assert (and (inside x) (jlong.in at) (offset before) (offset after)))
(define-fun delta () Int (jlong.sub after before))
(define-fun local () Int (+ x (ite (>= x at) after before)))
(assert (not (= (jlong.add x (ite (>= x at) (jlong.add before delta) before)) local)))
(check-sat)
(pop 1)

(echo "> for >= is the threshold one microsecond later: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (< at jlong.MAX))
(assert (not (= (ite (> x at) delta 0) (masked (+ at 1) delta x))))
(check-sat)
(pop 1)

(echo "with > for >= the step differs at the change itself: expect sat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (= x at))
(assert (not (= (ite (> x at) delta 0) (masked at delta x))))
(check-sat)
(pop 1)

(echo "with the threshold one microsecond earlier the step differs one microsecond before the change: expect sat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (= x (- at 1)))
(assert (not (= (masked (- at 1) delta x) (masked at delta x))))
(check-sat)
(pop 1)

(echo "the step of a negated delta is the step subtracted, for a delta within 36 hours: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (and (<= (- 129600000000) delta) (<= delta 129600000000)))
(assert (not (= (masked at (- delta) x) (jlong.neg (masked at delta x)))))
(check-sat)
(pop 1)

(echo "with the delta's sign flipped the sum differs where the step fires: expect sat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (and (inside x) (<= (- 129600000000) delta) (<= delta 129600000000)))
(assert (>= x at))
(assert (not (= (jlong.add x (jlong.neg (masked at delta x)))
  (jlong.add x (masked at delta x)))))
(check-sat)
(pop 1)

(echo "~x + at, what VarkaZoneLowering.emitToLocalNoMask emits (VARKA-689), is the wrapped at - 1 - x for every pair of longs: expect unsat")
(push 1)
(declare-const x Int) (declare-const at Int) (declare-const delta Int)
(assert (and (jlong.in x) (jlong.in at) (jlong.in delta)))
(assert (not (= (jlong.add (jlong.not x) at) (jlong.sub (jlong.sub at 1) x))))
(check-sat)
(pop 1)

(echo "for least <= greatest the wrapped greatest - least, which VarkaBatchArgs.dataOf tests, is negative exactly where the span is over STEP_NO_MASK_MAX_SPAN: expect unsat")
(push 1)
(declare-const least Int) (declare-const greatest Int)
(assert (and (jlong.in least) (jlong.in greatest) (<= least greatest)))
(assert (not (= (< (jlong.sub greatest least) 0) (> (- greatest least) 9223372036854775807))))
(check-sat)
(pop 1)

(echo "a step to spare with a delta of 1 in place of 0 changes some long: expect sat")
(push 1)
(declare-const x Int)
(assert (jlong.in x))
(assert (not (= (unmasked 9223372036854775807 1 x) 0)))
(check-sat)
(pop 1)
