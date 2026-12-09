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

; RoundToIntegral(RINT), the 2^(p-1) construction of VarkaRoundingLowering, over the
; floating-point theory. With C = 2^(p-1) (2^52 for a double), a = |x| and the operations
; correctly rounded to nearest, ties to even:
;
;   r   = (a + C) - C
;   out = a < C ? (x is negative ? -r : r) : x
;
; The claim: out = fp.roundToIntegral RNE x for every x, NaN and both infinities and both
; zeros included. The sign is restored by the negation of r, which for r = +0.0 gives
; -0.0, as the lowering's OR of the sign bit does. SMT-LIB has one NaN, so the blend
; that follows the construction, the canonical NaN into every NaN lane, is a test's
; (VarkaEmitterRoundingSuite), not this file's.
;
; The sat checks show the statement tells the real constant and the real sign handling
; from their neighbours: C a binade lower, or no sign restored (rint(-0.3) = -0.0 is the
; witness), is not rint.
;
; At binary64 C is the lowering's own constant, VarkaRoundingLowering.TWO_52, rendered
; from its bits; binary32's 2^23 is the format's, since no lowering runs at that width.
;
; Two lowerings of VARKA-346 build on the same 2^52 construction (part 346p1):
;
; Claim A, the cast's conversion. VarkaScaleRoundingLowering.emitToLong converts an
; integral 0 <= t <= 2^52 to a long by bits(t + 2^52) - bits(2^52), where the sum is
; exact and the mantissa field of its double counts the units. The claim: for every
; integral double t in [-0, 2^52] it is t; and it is wrong at 2^52 + 1, the first integer
; past the bound, where the sum rounds and the field no longer counts t.
;
; Claim D, the stepped floor. The rounding lowering's floor(y) and the remainder's
; floor(RN(ax / ay)) are both r = rint(Q) = (Q + 2^52) - 2^52, stepped down by one where
; r > Q, and Q itself from 2^52 up. The claim: that is fp.roundToIntegral RTN Q, the
; floor, for every positive or +0 Q, -0 excluded (the lowerings see magnitudes only);
; and without the step it is not.
;
; Both claims are at binary64, the lowerings' width. Claim A's C is
; VarkaScaleRoundingLowering.TWO_52_BITS, the conversion form's own constant; claim D's
; is VarkaRoundingLowering.TWO_52, the rint construction's.
;
; The logic is ALL and each check runs after a (reset), as round_to_odd.smt2 runs its
; own: nothing here uses java.smt2.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)

(echo "binary32: the construction is rint for every x: expect unsat")
(reset)
(set-logic ALL)
(declare-const x (_ FloatingPoint 8 24))
(define-fun C () (_ FloatingPoint 8 24) ((_ to_fp 8 24) RNE 8388608.0))
(define-fun a () (_ FloatingPoint 8 24) (fp.abs x))
(define-fun r () (_ FloatingPoint 8 24) (fp.sub RNE (fp.add RNE a C) C))
(define-fun out () (_ FloatingPoint 8 24) (ite (fp.lt a C) (ite (fp.isNegative x) (fp.neg r) r) x))
(assert (not (= out (fp.roundToIntegral RNE x))))
(check-sat)

(echo "binary32: with C a binade lower it is not rint: expect sat")
(reset)
(set-logic ALL)
(declare-const x (_ FloatingPoint 8 24))
(define-fun C () (_ FloatingPoint 8 24) ((_ to_fp 8 24) RNE 4194304.0))
(define-fun a () (_ FloatingPoint 8 24) (fp.abs x))
(define-fun r () (_ FloatingPoint 8 24) (fp.sub RNE (fp.add RNE a C) C))
(define-fun out () (_ FloatingPoint 8 24) (ite (fp.lt a C) (ite (fp.isNegative x) (fp.neg r) r) x))
(assert (not (= out (fp.roundToIntegral RNE x))))
(check-sat)

(echo "binary32: without the sign restored it is not rint: expect sat")
(reset)
(set-logic ALL)
(declare-const x (_ FloatingPoint 8 24))
(define-fun C () (_ FloatingPoint 8 24) ((_ to_fp 8 24) RNE 8388608.0))
(define-fun a () (_ FloatingPoint 8 24) (fp.abs x))
(define-fun r () (_ FloatingPoint 8 24) (fp.sub RNE (fp.add RNE a C) C))
(define-fun out () (_ FloatingPoint 8 24) (ite (fp.lt a C) r x))
(assert (not (= out (fp.roundToIntegral RNE x))))
(check-sat)

(echo "binary64: the construction is rint for every x: expect unsat")
(reset)
(set-logic ALL)
(declare-const x (_ FloatingPoint 11 53))
(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) #x4330000000000000))
(define-fun a () (_ FloatingPoint 11 53) (fp.abs x))
(define-fun r () (_ FloatingPoint 11 53) (fp.sub RNE (fp.add RNE a C) C))
(define-fun out () (_ FloatingPoint 11 53) (ite (fp.lt a C) (ite (fp.isNegative x) (fp.neg r) r) x))
(assert (not (= out (fp.roundToIntegral RNE x))))
(check-sat)

(echo "binary64: with C a binade lower it is not rint: expect sat")
(reset)
(set-logic ALL)
(declare-const x (_ FloatingPoint 11 53))
(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) #x4320000000000000))
(define-fun a () (_ FloatingPoint 11 53) (fp.abs x))
(define-fun r () (_ FloatingPoint 11 53) (fp.sub RNE (fp.add RNE a C) C))
(define-fun out () (_ FloatingPoint 11 53) (ite (fp.lt a C) (ite (fp.isNegative x) (fp.neg r) r) x))
(assert (not (= out (fp.roundToIntegral RNE x))))
(check-sat)

(echo "binary64: without the sign restored it is not rint: expect sat")
(reset)
(set-logic ALL)
(declare-const x (_ FloatingPoint 11 53))
(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) #x4330000000000000))
(define-fun a () (_ FloatingPoint 11 53) (fp.abs x))
(define-fun r () (_ FloatingPoint 11 53) (fp.sub RNE (fp.add RNE a C) C))
(define-fun out () (_ FloatingPoint 11 53) (ite (fp.lt a C) r x))
(assert (not (= out (fp.roundToIntegral RNE x))))
(check-sat)

(echo "conv52: the form is the long of every integral t in [-0, 2^52]: expect unsat")
(reset)
(set-logic ALL)
(declare-const t (_ FloatingPoint 11 53))
(declare-const b (_ BitVec 64))
(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) #x4330000000000000))
(assert (fp.isZero (fp.sub RNE t (fp.roundToIntegral RTZ t))))
(assert (fp.leq (_ +zero 11 53) t))
(assert (fp.leq t C))
(assert (= ((_ to_fp 11 53) b) (fp.add RNE t C)))
(assert (not (= (bvsub b #x4330000000000000) ((_ fp.to_ubv 64) RTZ t))))
(check-sat)

(echo "conv52: it fails at 2^52 + 1, the first integer past the bound: expect sat")
(reset)
(set-logic ALL)
(declare-const t (_ FloatingPoint 11 53))
(declare-const b (_ BitVec 64))
(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) #x4330000000000000))
(assert (= t ((_ to_fp 11 53) #x4330000000000001)))
(assert (= ((_ to_fp 11 53) b) (fp.add RNE t C)))
(assert (not (= (bvsub b #x4330000000000000) ((_ fp.to_ubv 64) RTZ t))))
(check-sat)

(echo "floor52: rint stepped down where it passed Q is floor, for positive or +0 Q below 2^52, and Q itself above: expect unsat")
(reset)
(set-logic ALL)
(declare-const Q (_ FloatingPoint 11 53))
(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) #x4330000000000000))
(define-fun r () (_ FloatingPoint 11 53) (fp.sub RNE (fp.add RNE Q C) C))
(define-fun stepped () (_ FloatingPoint 11 53) (ite (fp.gt r Q) (fp.sub RNE r ((_ to_fp 11 53) RNE 1.0)) r))
(assert (fp.isPositive Q))
(define-fun qf () (_ FloatingPoint 11 53) (ite (fp.lt Q C) stepped Q))
(assert (not (= qf (fp.roundToIntegral RTN Q))))
(check-sat)

(echo "floor52: without the step it is not floor: expect sat")
(reset)
(set-logic ALL)
(declare-const Q (_ FloatingPoint 11 53))
(define-fun C () (_ FloatingPoint 11 53) ((_ to_fp 11 53) #x4330000000000000))
(define-fun r () (_ FloatingPoint 11 53) (fp.sub RNE (fp.add RNE Q C) C))
(define-fun stepped () (_ FloatingPoint 11 53) (ite (fp.gt r Q) (fp.sub RNE r ((_ to_fp 11 53) RNE 1.0)) r))
(assert (fp.isPositive Q))
(define-fun qf () (_ FloatingPoint 11 53) (ite (fp.lt Q C) r Q))
(assert (not (= qf (fp.roundToIntegral RTN Q))))
(check-sat)
