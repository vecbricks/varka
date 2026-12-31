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

; The bucket table of a time zone on the line of local times (VARKA-693),
; VarkaZoneTable.packLocal. A change at the instant t, from the offset p to q, has a window
; of local times, from lo = t + min(p, q) to before hi = t + max(p, q): those it skips, a
; gap, where p < q, and those it repeats, an overlap, where p > q. A bucket that meets the
; window holds hi and the two offsets. Per row, for a local time x of that bucket:
;
;   EARLIER  x - (x >= hi ? q : p)
;   GAP_END  x >= hi ? x - q : min(x, hi - max(q - p, 0)) - p
;   KEPT     x - (x >= (k == q ? hi - max(p - q, 0) : hi) ? q : p), k the offset to keep
;
; All are microseconds. The bucket of x and the word that packs the offsets are those of
; the table of instants, and zone_bucket.smt2 has their proofs: any long reads inside the
; table, and a word gives both offsets back. That a table holds the changes of java.time is
; not claimed here: VarkaZoneLocalTableSuite tests it.
;
; Rendered by VarkaProofFiles. VarkaProofFilesSuite fails when this file differs from its
; rendering, and VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'
; rewrites it. Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic ALL)

(define-fun raw ((x Int)) Int (jlong.ushr (jlong.sub x (- 2208988800000000)) 39))
(define-fun bucket ((x Int)) Int (ite (< (l2i (raw x)) 11481) (l2i (raw x)) 11481))
; The three reads of a bucket.
(define-fun atLeast0 ((d Int)) Int (ite (>= d 0) d 0))
(define-fun earlier ((hi Int) (p Int) (q Int) (x Int)) Int
  (jlong.sub x (ite (>= x hi) q p)))
(define-fun least ((a Int) (b Int)) Int (ite (< a b) a b))
(define-fun gapEnd ((hi Int) (p Int) (q Int) (x Int)) Int
  (ite (>= x hi) (jlong.sub x q)
    (jlong.sub (least x (jlong.sub hi (atLeast0 (jlong.sub q p)))) p)))
(define-fun kept ((hi Int) (p Int) (q Int) (x Int) (k Int)) Int (jlong.sub x
  (ite (>= x (ite (= k q) (jlong.sub hi (atLeast0 (jlong.sub p q))) hi)) q p)))

(echo "EARLIER is the local time less the offset before the change up to its window's end, and less the one after it from there on: expect unsat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const p Int)
(declare-const q Int)
(assert (and (<= (- 64800000000) p) (<= p 64800000000) (<= (- 64800000000) q) (<= q 64800000000)))
(declare-const t Int)
(assert (and (<= (- (- 2208988800000000) 64800000000) t) (<= t (+ 4102444800000000 64800000000))))
(define-fun lo () Int (+ t (ite (< p q) p q)))
(define-fun hi () Int (+ t (ite (< p q) q p)))
(define-fun inside () Bool (and (<= lo x) (< x hi)))
(define-fun plain () Int (- x (ite (>= x hi) q p)))
(assert (not (= (earlier hi p q x) plain)))
(check-sat)
(pop 1)

(echo "GAP_END is the change's instant in a gap, and EARLIER anywhere else: expect unsat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const p Int)
(declare-const q Int)
(assert (and (<= (- 64800000000) p) (<= p 64800000000) (<= (- 64800000000) q) (<= q 64800000000)))
(declare-const t Int)
(assert (and (<= (- (- 2208988800000000) 64800000000) t) (<= t (+ 4102444800000000 64800000000))))
(define-fun lo () Int (+ t (ite (< p q) p q)))
(define-fun hi () Int (+ t (ite (< p q) q p)))
(define-fun inside () Bool (and (<= lo x) (< x hi)))
(define-fun plain () Int (- x (ite (>= x hi) q p)))
(assert (not (= (gapEnd hi p q x) (ite (and (< p q) inside) t plain))))
(check-sat)
(pop 1)

(echo "KEPT takes the offset after the change in an overlap where that is the one to keep, and is EARLIER anywhere else, for any long to keep: expect unsat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const p Int)
(declare-const q Int)
(assert (and (<= (- 64800000000) p) (<= p 64800000000) (<= (- 64800000000) q) (<= q 64800000000)))
(declare-const t Int)
(assert (and (<= (- (- 2208988800000000) 64800000000) t) (<= t (+ 4102444800000000 64800000000))))
(define-fun lo () Int (+ t (ite (< p q) p q)))
(define-fun hi () Int (+ t (ite (< p q) q p)))
(define-fun inside () Bool (and (<= lo x) (< x hi)))
(define-fun plain () Int (- x (ite (>= x hi) q p)))
(declare-const k Int)
(assert (jlong.in k))
(assert (not (= (kept hi p q x k)
  (ite (and (> p q) inside (= k q)) (- x q) plain))))
(check-sat)
(pop 1)

(echo "KEPT from the window's start on in a gap too is wrong there: expect sat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const p Int)
(declare-const q Int)
(assert (and (<= (- 64800000000) p) (<= p 64800000000) (<= (- 64800000000) q) (<= q 64800000000)))
(declare-const t Int)
(assert (and (<= (- (- 2208988800000000) 64800000000) t) (<= t (+ 4102444800000000 64800000000))))
(define-fun lo () Int (+ t (ite (< p q) p q)))
(define-fun hi () Int (+ t (ite (< p q) q p)))
(define-fun inside () Bool (and (<= lo x) (< x hi)))
(define-fun plain () Int (- x (ite (>= x hi) q p)))
(assert (and (< p q) inside))
(assert (not (= (jlong.sub x (ite (>= x lo) q p)) plain)))
(check-sat)
(pop 1)

(echo "a bucket that no window meets holds one offset twice and the greatest long, and every rule takes that offset: expect unsat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const p Int)
(declare-const q Int)
(assert (and (<= (- 64800000000) p) (<= p 64800000000) (<= (- 64800000000) q) (<= q 64800000000)))
(declare-const k Int)
(assert (jlong.in k))
(assert (= p q))
(assert (not (and (= (earlier 9223372036854775807 p q x) (- x p))
  (= (gapEnd 9223372036854775807 p q x) (- x p)) (= (kept 9223372036854775807 p q x k) (- x p)))))
(check-sat)
(pop 1)

(echo "the instant of a change, hi less the greater offset, wraps in such a bucket, so GAP_END does not take the lesser of it and x - p: expect sat")
(push 1)
(declare-const p Int)
(declare-const q Int)
(assert (and (<= (- 64800000000) p) (<= p 64800000000) (<= (- 64800000000) q) (<= q 64800000000)))
(assert (= p q))
(assert (not (= (jlong.sub 9223372036854775807 p) (- 9223372036854775807 p))))
(check-sat)
(pop 1)

(echo "a window, 36 hours at the widest, meets one bucket or two next to each other, and never the spare one: expect unsat")
(push 1)
(declare-const lo Int)
(declare-const hi Int)
(assert (and (<= (- 2208988800000000) lo) (< lo hi) (< lo 4102444800000000) (<= (- hi lo) 129600000000)))
(assert (not (and (<= (bucket lo) (bucket (- hi 1)))
  (<= (bucket (- hi 1)) (+ (bucket lo) 1)) (< (bucket (- hi 1)) 11481))))
(check-sat)
(pop 1)

(echo "a window that starts before the table and ends inside it meets the first bucket alone, and a local time of a later bucket is past it: expect unsat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const lo Int)
(declare-const hi Int)
(assert (and (< lo (- 2208988800000000)) (< (- 2208988800000000) hi) (<= (- hi lo) 129600000000)))
(assert (not (and (= (bucket (- hi 1)) 0) (=> (> (bucket x) 0) (>= x hi)))))
(check-sat)
(pop 1)

(echo "a local time inside a window can be in the bucket before that of the window's end, so both hold the change: expect sat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const lo Int)
(declare-const hi Int)
(assert (and (<= (- 2208988800000000) lo) (< lo hi) (< lo 4102444800000000) (<= (- hi lo) 129600000000)))
(assert (and (<= lo x) (< x hi) (< (bucket x) (bucket (- hi 1)))))
(check-sat)
(pop 1)

(echo "a local time in a bucket after those a window meets is past it, and one in a bucket before them is before it: expect unsat")
(push 1)
(declare-const x Int)
(assert (and (<= (- 2208988800000000) x) (< x 4102444800000000)))
(declare-const lo Int)
(declare-const hi Int)
(assert (and (<= (- 2208988800000000) lo) (< lo hi) (< lo 4102444800000000) (<= (- hi lo) 129600000000)))
(assert (or (and (> (bucket x) (bucket (- hi 1))) (< x hi))
  (and (< (bucket x) (bucket lo)) (>= x lo))))
(check-sat)
(pop 1)

(echo "two windows with a bucket's width less a microsecond or more from the end of one to the start of the other meet no bucket together: expect unsat")
(push 1)
(declare-const end Int)
(declare-const start Int)
(assert (and (< (- 2208988800000000) end) (<= end start) (< start 4102444800000000)))
(assert (>= (- start end) (- 549755813888 1)))
(assert (= (bucket (- end 1)) (bucket start)))
(check-sat)
(pop 1)

(echo "with one microsecond less between them they can: expect sat")
(push 1)
(declare-const end Int)
(declare-const start Int)
(assert (and (< (- 2208988800000000) end) (<= end start) (< start 4102444800000000)))
(assert (= (- start end) (- 549755813888 2)))
(assert (= (bucket (- end 1)) (bucket start)))
(check-sat)
(pop 1)
