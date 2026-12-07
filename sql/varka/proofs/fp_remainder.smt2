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

; Claim B of VARKA-346 part 346p1: the float sum of pmod over FLOAT (2.5). The
; remainder lowering widens the two float operands exactly to binary64, and pmod's
; "r < 0 ? (r + n) % n : r" adds the float remainder and divisor there and narrows the
; sum to binary32. The claim: RN32(RN64(a + b)) = RN32(a + b) for every binary32 a and
; b, which is Figueroa's condition 53 >= 2 * 24 + 2: a binary32 addition rounds once
; through binary64, and Spark's float sum is that one rounding.
;
; The unsat check takes the operands in the order |a| <= |b| when neither is NaN, which
; loses nothing: addition and both roundings commute in their operands, so a pair with
; |a| > |b| is the swapped pair's case. A NaN operand satisfies the assumption
; explicitly, so that check covers the NaN pairs too.
;
; Decided by cvc5 alone. With that order cvc5 proves it in about 7 s, under the runner's
; 10 s per-check limit, while Z3 does not decide it. So dev/varka_prove.sh's
; CVC5_IN_LINT names this file, and --lint runs it under cvc5.
;
; The second check refutes the narrowing toward zero: the double sum narrowed to
; binary32 with RTZ in place of RNE is not the binary32 sum.
;
; Claim C, the remainder's construction, is part 346p2 of VARKA-346, January 2027 (the
; owner's E1 of 28 November 2026); until then 346a's tests hold it.
;
; The logic is ALL and each check runs after a (reset), as fp_round.smt2 runs its own:
; nothing here uses java.smt2.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)

(echo "sum32: the double sum narrowed is the float sum: expect unsat")
(reset)
(set-logic ALL)
(declare-const a (_ FloatingPoint 8 24))
(declare-const b (_ FloatingPoint 8 24))
(define-fun s64 () (_ FloatingPoint 11 53) (fp.add RNE ((_ to_fp 11 53) RNE a) ((_ to_fp 11 53) RNE b)))
(assert (or (fp.isNaN a) (fp.isNaN b) (fp.leq (fp.abs a) (fp.abs b))))
(assert (not (= ((_ to_fp 8 24) RNE s64) (fp.add RNE a b))))
(check-sat)

(echo "sum32: narrowed toward zero it is not the float sum: expect sat")
(reset)
(set-logic ALL)
(declare-const a (_ FloatingPoint 8 24))
(declare-const b (_ FloatingPoint 8 24))
(define-fun s64 () (_ FloatingPoint 11 53) (fp.add RNE ((_ to_fp 11 53) RNE a) ((_ to_fp 11 53) RNE b)))
(assert (not (= ((_ to_fp 8 24) RTZ s64) (fp.add RNE a b))))
(check-sat)
