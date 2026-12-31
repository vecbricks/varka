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

; The bytes of a decimal over 18 digits in a row (VARKA-871), as VarkaBlockRowWriter.wideDecimals
; writes them, are those of BigInteger.toByteArray for every 128-bit value: the shortest
; big-endian two's complement form. With the value v = high * 2^64 + low:
;
;   sign = low >> 63
;   bits = high == sign ? 64 - nlz(low ^ sign) : 128 - nlz(high ^ (high >> 63))
;   length = (bits >> 3) + 1,  shift = 128 - 8 * length
;   shift >= 64: first = low << (shift - 64),                              second = 0
;   else:        first = (high << shift) | ((low >>> 1) >>> (63 - shift)), second = low << shift
;
; The writer then stores first and second with their bytes reversed, so in memory the row holds
; first:second from its top byte down. The claim is that these are the value's low 8 * length bits
; at the top of 128, zeros after them, that length of them give the value back by sign extension,
; and that one byte fewer does not. Java's nlz is stated by its definition over a free z, the
; number of zeros above the highest one bit, and Java's shifts mask their count to 6 bits.
;
; Written by hand: a change of wideDecimals must be made here too. Over bit-vectors, so the
; file declares ALL for the prelude, which it does not use. Run by dev/varka_prove.sh, which
; inserts java.smt2 after the set-logic line.

(set-logic ALL)

(define-fun wd.count ((x (_ BitVec 64))) (_ BitVec 64) (bvand x #x000000000000003f))
(define-fun wd.shl ((x (_ BitVec 64)) (n (_ BitVec 64))) (_ BitVec 64) (bvshl x (wd.count n)))
(define-fun wd.ushr ((x (_ BitVec 64)) (n (_ BitVec 64))) (_ BitVec 64) (bvlshr x (wd.count n)))
(define-fun wd.sign ((x (_ BitVec 64))) (_ BitVec 64) (bvashr x #x000000000000003f))
(define-fun wd.nlz ((x (_ BitVec 64)) (z (_ BitVec 64))) Bool
  (ite (= x #x0000000000000000) (= z #x0000000000000040)
    (and (bvult z #x0000000000000040)
         (= (bvlshr x (bvsub #x000000000000003f z)) #x0000000000000001))))
(define-fun wd.narrow ((hi (_ BitVec 64)) (lo (_ BitVec 64))) Bool (= hi (wd.sign lo)))
(define-fun wd.magnitude ((hi (_ BitVec 64)) (lo (_ BitVec 64))) (_ BitVec 64)
  (ite (wd.narrow hi lo) (bvxor lo (wd.sign lo)) (bvxor hi (wd.sign hi))))
(define-fun wd.bits ((hi (_ BitVec 64)) (lo (_ BitVec 64)) (z (_ BitVec 64))) (_ BitVec 64)
  (bvsub (ite (wd.narrow hi lo) #x0000000000000040 #x0000000000000080) z))
(define-fun wd.length ((bits (_ BitVec 64))) (_ BitVec 64)
  (bvadd (bvlshr bits #x0000000000000003) #x0000000000000001))
(define-fun wd.shift ((length (_ BitVec 64))) (_ BitVec 64)
  (bvsub #x0000000000000080 (bvshl length #x0000000000000003)))
(define-fun wd.far ((s (_ BitVec 64))) Bool (bvuge s #x0000000000000040))
(define-fun wd.first ((hi (_ BitVec 64)) (lo (_ BitVec 64)) (s (_ BitVec 64))) (_ BitVec 64)
  (ite (wd.far s) (wd.shl lo (bvsub s #x0000000000000040))
    (bvor (wd.shl hi s)
          (wd.ushr (wd.ushr lo #x0000000000000001) (bvsub #x000000000000003f s)))))
(define-fun wd.second ((lo (_ BitVec 64)) (s (_ BitVec 64))) (_ BitVec 64)
  (ite (wd.far s) #x0000000000000000 (wd.shl lo s)))

; The definition, over the whole value: that length bytes hold it, and the bytes themselves.
(define-fun wd.wide ((s (_ BitVec 64))) (_ BitVec 128) (concat #x0000000000000000 s))
(define-fun wd.top ((v (_ BitVec 128)) (length (_ BitVec 64))) (_ BitVec 128)
  (bvshl v (wd.wide (wd.shift length))))
(define-fun wd.holds ((v (_ BitVec 128)) (length (_ BitVec 64))) Bool
  (= (bvashr (wd.top v length) (wd.wide (wd.shift length))) v))
(define-fun wd.shortest ((v (_ BitVec 128)) (length (_ BitVec 64))) Bool
  (and (bvuge length #x0000000000000001) (bvule length #x0000000000000010) (wd.holds v length)
       (or (= length #x0000000000000001)
           (not (wd.holds v (bvsub length #x0000000000000001))))))

(echo "every word has a count of leading zeros, so no value is left out below: expect unsat")
(push 1)
(declare-const x (_ BitVec 64))
(assert (not (or
  (wd.nlz x #x0000000000000000) (wd.nlz x #x0000000000000001)
  (wd.nlz x #x0000000000000002) (wd.nlz x #x0000000000000003)
  (wd.nlz x #x0000000000000004) (wd.nlz x #x0000000000000005)
  (wd.nlz x #x0000000000000006) (wd.nlz x #x0000000000000007)
  (wd.nlz x #x0000000000000008) (wd.nlz x #x0000000000000009)
  (wd.nlz x #x000000000000000a) (wd.nlz x #x000000000000000b)
  (wd.nlz x #x000000000000000c) (wd.nlz x #x000000000000000d)
  (wd.nlz x #x000000000000000e) (wd.nlz x #x000000000000000f)
  (wd.nlz x #x0000000000000010) (wd.nlz x #x0000000000000011)
  (wd.nlz x #x0000000000000012) (wd.nlz x #x0000000000000013)
  (wd.nlz x #x0000000000000014) (wd.nlz x #x0000000000000015)
  (wd.nlz x #x0000000000000016) (wd.nlz x #x0000000000000017)
  (wd.nlz x #x0000000000000018) (wd.nlz x #x0000000000000019)
  (wd.nlz x #x000000000000001a) (wd.nlz x #x000000000000001b)
  (wd.nlz x #x000000000000001c) (wd.nlz x #x000000000000001d)
  (wd.nlz x #x000000000000001e) (wd.nlz x #x000000000000001f)
  (wd.nlz x #x0000000000000020) (wd.nlz x #x0000000000000021)
  (wd.nlz x #x0000000000000022) (wd.nlz x #x0000000000000023)
  (wd.nlz x #x0000000000000024) (wd.nlz x #x0000000000000025)
  (wd.nlz x #x0000000000000026) (wd.nlz x #x0000000000000027)
  (wd.nlz x #x0000000000000028) (wd.nlz x #x0000000000000029)
  (wd.nlz x #x000000000000002a) (wd.nlz x #x000000000000002b)
  (wd.nlz x #x000000000000002c) (wd.nlz x #x000000000000002d)
  (wd.nlz x #x000000000000002e) (wd.nlz x #x000000000000002f)
  (wd.nlz x #x0000000000000030) (wd.nlz x #x0000000000000031)
  (wd.nlz x #x0000000000000032) (wd.nlz x #x0000000000000033)
  (wd.nlz x #x0000000000000034) (wd.nlz x #x0000000000000035)
  (wd.nlz x #x0000000000000036) (wd.nlz x #x0000000000000037)
  (wd.nlz x #x0000000000000038) (wd.nlz x #x0000000000000039)
  (wd.nlz x #x000000000000003a) (wd.nlz x #x000000000000003b)
  (wd.nlz x #x000000000000003c) (wd.nlz x #x000000000000003d)
  (wd.nlz x #x000000000000003e) (wd.nlz x #x000000000000003f)
  (wd.nlz x #x0000000000000040))))
(check-sat)
(pop 1)

(declare-const hi (_ BitVec 64))
(declare-const lo (_ BitVec 64))
(declare-const z (_ BitVec 64))
(assert (wd.nlz (wd.magnitude hi lo) z))
(define-fun length () (_ BitVec 64) (wd.length (wd.bits hi lo z)))

(echo "the length is that of the shortest form: expect unsat")
(push 1)
(assert (not (wd.shortest (concat hi lo) length)))
(check-sat)
(pop 1)

(echo "the two words are its bytes, then zeros: expect unsat")
(push 1)
(assert (not (= (concat (wd.first hi lo (wd.shift length)) (wd.second lo (wd.shift length)))
                (wd.top (concat hi lo) length))))
(check-sat)
(pop 1)

(echo "10^38 - 1, the largest DECIMAL(38, 0), takes all 16 bytes: expect sat")
(push 1)
(assert (= (concat hi lo) #x4b3b4ca85a86c47a098a223fffffffff))
(assert (= length #x0000000000000010))
(check-sat)
(pop 1)

(echo "-128 takes one byte: expect sat")
(push 1)
(assert (= (concat hi lo) #xffffffffffffffffffffffffffffff80))
(assert (= length #x0000000000000001))
(check-sat)
(pop 1)

(echo "with no bit for the sign 128 would get one byte, which does not hold it: expect sat")
(push 1)
(define-fun unsigned () (_ BitVec 64)
  (bvlshr (bvadd (wd.bits hi lo z) #x0000000000000007) #x0000000000000003))
(assert (= (concat hi lo) #x00000000000000000000000000000080))
(assert (= unsigned #x0000000000000001))
(assert (not (wd.holds (concat hi lo) unsigned)))
(check-sat)
(pop 1)

(echo "one shift by 64 - shift in place of two is wrong, at 16 bytes: expect sat")
(push 1)
(assert (= length #x0000000000000010))
(assert (not (= (bvor (wd.shl hi (wd.shift length))
                      (wd.ushr lo (bvsub #x0000000000000040 (wd.shift length))))
                ((_ extract 127 64) (wd.top (concat hi lo) length)))))
(check-sat)
(pop 1)
