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

; The bucket table of a time zone's offsets, VarkaZoneTable (VARKA-686). Per row, for an
; instant x in microseconds, over a table that starts at index first of a long array:
;
;   int b = min((int) ((x - ORIGIN) >>> SHIFT), BUCKETS - 1);
;   long at = args[first + (b << 1)], w = args[first + (b << 1) + 1];
;   long half = x >= at ? w : w >>> 32;
;   return x + ((half << 32) >> (32 - UNIT_SHIFT));
;
; w = (before << 32) | (after & 0xFFFFFFFF), the offset before the bucket's change and the
; one from it on, each at most 18 hours either way in units of 64 microseconds. A bucket
; with no change has the same offset in both halves, so there the compare decides nothing.
; That a table holds the offsets of java.time is not claimed here: VarkaZoneTableSuite
; tests it.
;
; The logic is ALL, since cvc5 does not decide the shifts of a word under QF_NIA.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)

(define-fun raw ((x Int)) Int (jlong.ushr (jlong.sub x (- 2208988800000000)) 39))
(define-fun bucket ((x Int)) Int (ite (< (l2i (raw x)) 11481) (l2i (raw x)) 11481))
; An int as the low half of a long holds it, and the int such a half holds.
(define-fun low ((a Int)) Int (ite (>= a 0) a (+ a 4294967296)))
(define-fun signed ((l Int)) Int (ite (>= l 2147483648) (- l 4294967296) l))
(define-fun micros ((half Int)) Int (jlong.shr (jlong.shl half 32) 26))

(echo "the bucket of an instant from 1900 to 2100 is its floor quotient by the bucket's width from the origin, and is not the spare one: expect unsat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(assert (not (and (= (bucket x) (div (- x (- 2208988800000000)) 549755813888)) (<= 0 (bucket x)) (< (bucket x) 11481))))
(check-sat)
(pop 1)

(echo "the bucket of every long is inside the table: expect unsat")
(push 1)
(declare-const x Int)
(assert (jlong.in x))
(assert (not (and (<= 0 (bucket x)) (<= (bucket x) 11481))))
(check-sat)
(pop 1)

(echo "before the clamp the shifted difference of every long is below 2^25, so the cast to an int keeps it: expect unsat")
(push 1)
(declare-const x Int)
(assert (jlong.in x))
(assert (not (and (<= 0 (raw x)) (< (raw x) 33554432) (= (l2i (raw x)) (raw x)))))
(check-sat)
(pop 1)

(echo "twice the bucket of every long does not wrap an int, and it and the next index are inside the table: expect unsat")
(push 1)
(declare-const x Int)
(assert (jlong.in x))
(assert (not (and (= (jint.shl (bucket x) 1) (* 2 (bucket x)))
  (<= (+ (* 2 (bucket x)) 1) (+ (* 2 11481) 1)))))
(check-sat)
(pop 1)

(echo "with no clamp some long leaves the table: expect sat")
(push 1)
(declare-const x Int)
(assert (jlong.in x))
(assert (> (l2i (raw x)) 11481))
(check-sat)
(pop 1)

(echo "the last bucket but the spare one is read by an instant before 2100, so a table two buckets shorter is wrong: expect sat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(assert (= (div (- x (- 2208988800000000)) 549755813888) (- 11481 1)))
(check-sat)
(pop 1)

(echo "an offset of whole seconds within 18 hours fits half a word in units of 64 microseconds, and is its microseconds: expect unsat")
(push 1)
(declare-const s Int)
(assert (and (<= (- 64800) s) (<= s 64800)))
(assert (not (and (= (* 64 (* s 15625)) (* s 1000000))
  (jint.in (* s 15625)) (<= (- 1012500000) (* s 15625)) (<= (* s 15625) 1012500000))))
(check-sat)
(pop 1)

(echo "the parts of a word do not overlap and their sum is a long: the offset before is a multiple of 2^32, and the masked one after is below it: expect unsat")
(push 1)
(declare-const b Int)
(assert (and (<= (- 1012500000) b) (<= b 1012500000)))
(declare-const a Int)
(assert (and (<= (- 1012500000) a) (<= a 1012500000)))
(assert (not (and (= (jlong.shl b 32) (* b 4294967296))
  (= (jlong.and.low a 4294967296) (low a)) (<= 0 (low a)) (< (low a) 4294967296)
  (jlong.in (+ (* b 4294967296) (low a))))))
(check-sat)
(pop 1)

(echo "the low half read as an int is the offset after: expect unsat")
(push 1)
(declare-const a Int)
(assert (and (<= (- 1012500000) a) (<= a 1012500000)))
(assert (not (= (signed (low a)) a)))
(check-sat)
(pop 1)

(echo "the low half of a word, shifted to the top and down, is 64 times its int: expect unsat")
(push 1)
(declare-const h Int)
(declare-const l Int)
(assert (and (jint.in h) (<= 0 l) (< l 4294967296)))
(define-fun w () Int (+ (* h 4294967296) l))
(assert (not (= (micros w) (* 64 (signed l)))))
(check-sat)
(pop 1)

(echo "a word shifted right by 32 has the high half as its low one: expect unsat")
(push 1)
(declare-const h Int)
(declare-const l Int)
(assert (and (jint.in h) (<= 0 l) (< l 4294967296)))
(define-fun w () Int (+ (* h 4294967296) l))
(assert (not (= (jlong.ushr w 32) (low h))))
(check-sat)
(pop 1)

(echo "a row from the bucket's change on has the offset after it, and one before the change the offset before it: expect unsat")
(push 1)
(declare-const x Int)
(assert (jlong.in x))
(declare-const b Int)
(assert (and (<= (- 1012500000) b) (<= b 1012500000)))
(declare-const a Int)
(assert (and (<= (- 1012500000) a) (<= a 1012500000)))
(declare-const at Int)
(assert (jlong.in at))
(define-fun w () Int (+ (* b 4294967296) (low a)))
(define-fun half () Int (ite (>= x at) w (jlong.ushr w 32)))
(assert (not (= (micros half) (* 64 (ite (>= x at) a b)))))
(check-sat)
(pop 1)

(echo "a half one past an int is not given back: expect sat")
(push 1)
(declare-const a Int)
(assert (= a 2147483648))
(assert (not (= (signed (jlong.and.low a 4294967296)) a)))
(check-sat)
(pop 1)

(echo "two changes 601200 s apart, the closest of any zone, are in two buckets: expect unsat")
(push 1)
(declare-const t Int)
(declare-const u Int)
(assert (and (<= (- 2208988800000000) t) (< t u) (< u 4102444800000000)))
(assert (>= (- u t) 601200000000))
(assert (= (bucket t) (bucket u)))
(check-sat)
(pop 1)

(echo "two changes one microsecond less than a bucket's width apart can share one: expect sat")
(push 1)
(declare-const t Int)
(declare-const u Int)
(assert (and (<= (- 2208988800000000) t) (< t u) (< u 4102444800000000)))
(assert (= (- u t) (- 549755813888 1)))
(assert (= (bucket t) (bucket u)))
(check-sat)
(pop 1)

(echo "an instant from 1900 to 2100 plus an offset does not wrap: expect unsat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const a Int)
(assert (and (<= (- 1012500000) a) (<= a 1012500000)))
(assert (not (= (jlong.add x (* 64 a)) (+ x (* 64 a)))))
(check-sat)
(pop 1)
