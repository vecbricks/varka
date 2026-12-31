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

; Whether one nanosecond timestamp is before another, as a sign and with no mask
; (VARKA-662), for two long lanes, whose masks C2 has no instructions for on x86. A value is
; a first word a and a second word b, from 0 to under a day of nanoseconds, which holds the
; second words of R1, R3 and R4; R2 is one word.
;
;   borrow = (b - b2) >> 63
;   sign   = (a & ~a2) | (~(a ^ a2) & (a - a2 + borrow))      negative where before
;
; Over 64-bit vectors, whose operators here are Java's long operators exactly: the shift's
; count is the constant 63. The prelude is inserted and not used.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)
(declare-const a (_ BitVec 64))
(declare-const a2 (_ BitVec 64))
(declare-const b (_ BitVec 64))
(declare-const b2 (_ BitVec 64))
(define-fun day () (_ BitVec 64) #x00004e94914f0000)
(define-fun zero () (_ BitVec 64) #x0000000000000000)
(define-fun before () Bool (or (bvslt a a2) (and (= a a2) (bvslt b b2))))
(define-fun borrow () (_ BitVec 64) (bvashr (bvsub b b2) #x000000000000003f))
(define-fun sign.of ((difference (_ BitVec 64))) (_ BitVec 64)
  (bvor (bvand a (bvnot a2)) (bvand (bvnot (bvxor a a2)) difference)))
(define-fun sign () (_ BitVec 64) (sign.of (bvadd (bvsub a a2) borrow)))

(echo "the sign is set exactly where the pair is before the other: expect unsat")
(push 1)
(assert (and (bvsge b zero) (bvslt b day) (bvsge b2 zero) (bvslt b2 day)))
(assert (not (= (bvslt sign zero) before)))
(check-sat)
(pop 1)

(echo "with any second words it is not: expect sat")
(push 1)
(assert (not (= (bvslt sign zero) before)))
(check-sat)
(pop 1)

(echo "with the second words' difference in place of its sign it is not: expect sat")
(push 1)
(assert (and (bvsge b zero) (bvslt b day) (bvsge b2 zero) (bvslt b2 day)))
(assert (not (= (bvslt (sign.of (bvadd (bvsub a a2) (bvsub b b2))) zero) before)))
(check-sat)
(pop 1)

(echo "of one word, with no borrow, the sign is set exactly where a is before a2: expect unsat")
(push 1)
(assert (not (= (bvslt (sign.of (bvsub a a2)) zero) (bvslt a a2))))
(check-sat)
(pop 1)
