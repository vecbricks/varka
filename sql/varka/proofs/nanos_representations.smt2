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

; The representations of a nanosecond timestamp and the conversions between them
; (VARKA-662). R1 is (m, n): epoch microseconds and the nanoseconds within one, 0 to 999.
; R2 is x: epoch nanoseconds. R3 is (s, f): epoch seconds and the nanoseconds of the
; second. R4 is (d, t): epoch days, an int, and the nanoseconds of the day. Each conversion
; below is written with Java's wrapping long operators and is the exact value under its
; range condition; one step outside the condition it is not. The quotient and the rest
; of a second word are the exception: written with exact operators, they are Java's only
; because f and t are never negative and are far inside a long. The order of the first
; words and then the second is the order of the values. No kernel converts yet (row
; 699).
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)
(define-fun DAYNS () Int 86400000000000)
(define-fun DAYUS () Int 86400000000)
(declare-const m Int)
(declare-const nn Int)
(declare-const x Int)
(declare-const s Int)
(declare-const f Int)
(declare-const d Int)
(declare-const t Int)
(assert (and (jlong.in m) (jlong.in x) (jlong.in s) (jint.in d)))
(assert (and (<= 0 nn) (<= nn 999) (<= 0 f) (< f 1000000000) (<= 0 t) (< t DAYNS)))
; The exact count of nanoseconds of each form.
(define-fun v1 () Int (+ (* m 1000) nn))
(define-fun v3 () Int (+ (* s 1000000000) f))
(define-fun v4 () Int (+ (* d DAYNS) t))

(define-fun x12 () Int (jlong.add (jlong.mul m 1000) nn))

(echo "E12, R1 to R2: exact for m in the range: expect unsat")
(push 1)
(assert (and (<= (- 9223372036854775) m) (<= m 9223372036854774)))
(assert (not (= x12 v1)))
(check-sat)
(pop 1)

(echo "E12: one step under the range it wraps for some n: expect sat")
(push 1)
(assert (= m (- 9223372036854776)))
(assert (not (= x12 v1)))
(check-sat)
(pop 1)

(echo "E12: one step over the range it wraps for some n: expect sat")
(push 1)
(assert (= m 9223372036854775))
(assert (not (= x12 v1)))
(check-sat)
(pop 1)

(define-fun m21 () Int (jlong.floorDiv x 1000))
(define-fun n21 () Int (jlong.sub x (jlong.mul m21 1000)))

(echo "E21, R2 to R1: exact for every value: expect unsat")
(push 1)
(assert (not (and (<= 0 n21) (<= n21 999) (= (+ (* m21 1000) n21) x))))
(check-sat)
(pop 1)

(echo "E21 then E12: the first word is in E12's range for x from -9223372036854775000 to 9223372036854774999: expect unsat")
(push 1)
(assert (and (<= (- 9223372036854775000) x) (<= x 9223372036854774999)))
(assert (not (and (<= (- 9223372036854775) m21) (<= m21 9223372036854774))))
(check-sat)
(pop 1)

(echo "E21 then E12: at 9223372036854775000 the first word is past E12's range: expect sat")
(push 1)
(assert (= x 9223372036854775000))
(assert (not (and (<= (- 9223372036854775) m21) (<= m21 9223372036854774))))
(check-sat)
(pop 1)

(echo "E21 then E12: at -9223372036854775001 the first word is under E12's range: expect sat")
(push 1)
(assert (= x (- 9223372036854775001)))
(assert (not (and (<= (- 9223372036854775) m21) (<= m21 9223372036854774))))
(check-sat)
(pop 1)

(define-fun s13 () Int (jlong.floorDiv m 1000000))
(define-fun f13 () Int
  (jlong.add (jlong.mul (jlong.sub m (jlong.mul s13 1000000)) 1000) nn))

(echo "E13, R1 to R3: exact for every value: expect unsat")
(push 1)
(assert (not (and (<= 0 f13) (< f13 1000000000) (= (+ (* s13 1000000000) f13) v1))))
(check-sat)
(pop 1)

(define-fun q31 () Int (div f 1000))
(define-fun m31 () Int (jlong.add (jlong.mul s 1000000) q31))
(define-fun n31 () Int (- f (* q31 1000)))

(echo "E31, R3 to R1: exact for s in the range: expect unsat")
(push 1)
(assert (and (<= (- 9223372036854) s) (<= s 9223372036853)))
(assert (not (and (<= 0 n31) (<= n31 999) (= (+ (* m31 1000) n31) v3))))
(check-sat)
(pop 1)

(echo "E31: one step under the range it wraps for some f: expect sat")
(push 1)
(assert (= s (- 9223372036855)))
(assert (not (and (<= 0 n31) (<= n31 999) (= (+ (* m31 1000) n31) v3))))
(check-sat)
(pop 1)

(echo "E31: one step over the range it wraps for some f: expect sat")
(push 1)
(assert (= s 9223372036854))
(assert (not (and (<= 0 n31) (<= n31 999) (= (+ (* m31 1000) n31) v3))))
(check-sat)
(pop 1)

(define-fun d14 () Int (jlong.floorDiv m DAYUS))
(define-fun t14 () Int
  (jlong.add (jlong.mul (jlong.sub m (jlong.mul d14 DAYUS)) 1000) nn))

(echo "E14, R1 to R4: exact for every value: expect unsat")
(push 1)
(assert (not (and (<= 0 t14) (< t14 DAYNS) (= (+ (* d14 DAYNS) t14) v1) (and (<= (- 106751992) d14) (<= d14 106751991)))))
(check-sat)
(pop 1)

(define-fun q41 () Int (div t 1000))
(define-fun m41 () Int (jlong.add (jlong.mul d DAYUS) q41))
(define-fun n41 () Int (- t (* q41 1000)))

(echo "E41, R4 to R1: exact for d in the range: expect unsat")
(push 1)
(assert (and (<= (- 106751991) d) (<= d 106751990)))
(assert (not (and (<= 0 n41) (<= n41 999) (= (+ (* m41 1000) n41) v4))))
(check-sat)
(pop 1)

(echo "E41: one step under the range it wraps for some t: expect sat")
(push 1)
(assert (= d (- 106751992)))
(assert (not (and (<= 0 n41) (<= n41 999) (= (+ (* m41 1000) n41) v4))))
(check-sat)
(pop 1)

(echo "E41: one step over the range it wraps for some t: expect sat")
(push 1)
(assert (= d 106751991))
(assert (not (and (<= 0 n41) (<= n41 999) (= (+ (* m41 1000) n41) v4))))
(check-sat)
(pop 1)

(define-fun s23 () Int (jlong.floorDiv x 1000000000))
(define-fun f23 () Int (jlong.sub x (jlong.mul s23 1000000000)))

(echo "E23, R2 to R3: exact for every value: expect unsat")
(push 1)
(assert (not (and (<= 0 f23) (< f23 1000000000) (= (+ (* s23 1000000000) f23) x))))
(check-sat)
(pop 1)

(define-fun x32 () Int (jlong.add (jlong.mul s 1000000000) f))

(echo "E32, R3 to R2: exact for s in the range: expect unsat")
(push 1)
(assert (and (<= (- 9223372036) s) (<= s 9223372035)))
(assert (not (= x32 v3)))
(check-sat)
(pop 1)

(echo "E32: one step under the range it wraps for some f: expect sat")
(push 1)
(assert (= s (- 9223372037)))
(assert (not (= x32 v3)))
(check-sat)
(pop 1)

(echo "E32: one step over the range it wraps for some f: expect sat")
(push 1)
(assert (= s 9223372036))
(assert (not (= x32 v3)))
(check-sat)
(pop 1)

(define-fun d24 () Int (jlong.floorDiv x DAYNS))
(define-fun t24 () Int (jlong.sub x (jlong.mul d24 DAYNS)))

(echo "E24, R2 to R4: exact for every value: expect unsat")
(push 1)
(assert (not (and (<= 0 t24) (< t24 DAYNS) (jint.in d24) (= (+ (* d24 DAYNS) t24) x))))
(check-sat)
(pop 1)

(define-fun x42 () Int (jlong.add (jlong.mul d DAYNS) t))

(echo "E42, R4 to R2: exact for d in the range: expect unsat")
(push 1)
(assert (and (<= (- 106751) d) (<= d 106750)))
(assert (not (= x42 v4)))
(check-sat)
(pop 1)

(echo "E42: one step under the range it wraps for some t: expect sat")
(push 1)
(assert (= d (- 106752)))
(assert (not (= x42 v4)))
(check-sat)
(pop 1)

(echo "E42: one step over the range it wraps for some t: expect sat")
(push 1)
(assert (= d 106751))
(assert (not (= x42 v4)))
(check-sat)
(pop 1)

(define-fun d34 () Int (jlong.floorDiv s 86400))
(define-fun t34 () Int
  (jlong.add (jlong.mul (jlong.sub s (jlong.mul d34 86400)) 1000000000) f))

(echo "E34, R3 to R4: exact for every value: expect unsat")
(push 1)
(assert (not (and (<= 0 t34) (< t34 DAYNS) (= (+ (* d34 DAYNS) t34) v3) (=> (and (<= (- 185542587187200) s) (<= s 185542587187199)) (jint.in d34)))))
(check-sat)
(pop 1)

(echo "E34: one second over the range the day is no int: expect sat")
(push 1)
(assert (= s 185542587187200))
(assert (not (jint.in d34)))
(check-sat)
(pop 1)

(echo "E34: one second under the range the day is no int: expect sat")
(push 1)
(assert (= s (- 185542587187201)))
(assert (not (jint.in d34)))
(check-sat)
(pop 1)

(define-fun q43 () Int (div t 1000000000))
(define-fun s43 () Int (jlong.add (jlong.mul d 86400) q43))
(define-fun f43 () Int (- t (* q43 1000000000)))

(echo "E43, R4 to R3: exact for every value: expect unsat")
(push 1)
(assert (not (and (<= 0 f43) (< f43 1000000000) (= (+ (* s43 1000000000) f43) v4))))
(check-sat)
(pop 1)

; A second value of each form, for the orders.
(declare-const m2 Int)
(declare-const nn2 Int)
(declare-const s2 Int)
(declare-const f2 Int)
(declare-const d2 Int)
(declare-const t2 Int)
(assert (and (jlong.in m2) (jlong.in s2) (jint.in d2)))
(assert (and (<= 0 nn2) (<= nn2 999) (<= 0 f2) (< f2 1000000000) (<= 0 t2) (< t2 DAYNS)))

(echo "order of R1: the first word, then the second, is the order of the exact values: expect unsat")
(push 1)
(assert (not (= (or (< m m2) (and (= m m2) (< nn nn2))) (< v1 (+ (* m2 1000) nn2)))))
(check-sat)
(pop 1)

(echo "equality of R1: equal words are equal values and the reverse: expect unsat")
(push 1)
(assert (not (= (and (= m m2) (= nn nn2)) (= v1 (+ (* m2 1000) nn2)))))
(check-sat)
(pop 1)

(echo "order of R3: the first word, then the second, is the order of the exact values: expect unsat")
(push 1)
(assert (not (= (or (< s s2) (and (= s s2) (< f f2))) (< v3 (+ (* s2 1000000000) f2)))))
(check-sat)
(pop 1)

(echo "equality of R3: equal words are equal values and the reverse: expect unsat")
(push 1)
(assert (not (= (and (= s s2) (= f f2)) (= v3 (+ (* s2 1000000000) f2)))))
(check-sat)
(pop 1)

(echo "order of R4: the first word, then the second, is the order of the exact values: expect unsat")
(push 1)
(assert (not (= (or (< d d2) (and (= d d2) (< t t2))) (< v4 (+ (* d2 DAYNS) t2)))))
(check-sat)
(pop 1)

(echo "equality of R4: equal words are equal values and the reverse: expect unsat")
(push 1)
(assert (not (= (and (= d d2) (= t t2)) (= v4 (+ (* d2 DAYNS) t2)))))
(check-sat)
(pop 1)

(echo "cast to microseconds: the first word of R1 is the floor of the exact value by 1000: expect unsat")
(push 1)
(assert (not (= m (div v1 1000))))
(check-sat)
(pop 1)

(echo "cast to microseconds: the truncating quotient differs for some value: expect sat")
(push 1)
(assert (not (= m (trunc.div v1 1000))))
(check-sat)
(pop 1)
