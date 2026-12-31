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

; The checked int multiply (VARKA-95 2.2). Math.multiplyExact raises where the product of
; two ints is no int. Both forms read the product at 64 bits, where the first check shows
; it is exact; the rest are over any p in the products' range. Per lane,
;
;   HALVES      hi = L2I(p >>> 32), lo = x * y on the int lane, overflow: hi != lo >> 31
;   LONG_TREE   the guard MIN <= p <= MAX on the long lane, then L2I(p)
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)

(declare-const x Int)
(declare-const y Int)
(declare-const p Int)
(define-fun mul.lo () Int (jint.wrap p))
(define-fun mul.hi () Int (l2i (jlong.ushr p 32)))

(echo "the product of two ints is within 2^62, so a long holds it: expect unsat")
(push 1)
(assert (and (jint.in x) (jint.in y)))
(assert (not (and (<= (- 4611686018427387904) (* x y)) (<= (* x y) 4611686018427387904))))
(check-sat)
(pop 1)

(push 1)
(assert (and (<= (- 4611686018427387904) p) (<= p 4611686018427387904)))

(echo "HALVES: the high word differs from the low word's sign exactly where p is no int: expect unsat")
(push 1)
(assert (= (= mul.hi (jint.shr mul.lo 31)) (not (jint.in p))))
(check-sat)
(pop 1)

(echo "HALVES: with a logical shift of the low word a product that fits is refused: expect sat")
(push 1)
(assert (jint.in p))
(assert (not (= mul.hi (jint.ushr mul.lo 31))))
(check-sat)
(pop 1)

(echo "HALVES: the high word against zero refuses a product that fits: expect sat")
(push 1)
(assert (jint.in p))
(assert (not (= mul.hi 0)))
(check-sat)
(pop 1)

(echo "both forms give p where it is an int: expect unsat")
(push 1)
(assert (jint.in p))
(assert (not (and (= mul.lo p) (= (l2i p) p))))
(check-sat)
(pop 1)

(echo "with no guard the narrowed product is wrong: expect sat")
(push 1)
(assert (not (= (l2i p) p)))
(check-sat)
(pop 1)
(pop 1)
