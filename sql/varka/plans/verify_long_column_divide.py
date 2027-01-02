#
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements.  See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License.  You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#

"""The quotient of two BIGINT columns (VARKA-30, part 30b2), as VarkaLongDivideLowering emits it.

`long_column_divide.smt2` proves the sequence's bounds over the reals; this script runs it, each
operation rounded as the lane rounds it, against Java's `/`. A binary64 add, multiply and divide
are Python's own; an FMA is the exact value rounded once, through Fraction; and `1f / (float) b`
is the double quotient rounded to a float, the same value, since 53 >= 2 * 24 + 2.

The pairs are every pair of corners (0 and each power of two within 2 of it, both signs, the
powers of ten and the ends of the range) and a seeded draw, three in four of it beside a multiple
of the divisor or half-way between two. Two planted faults, the reciprocal left unrefined and the
last correction left out, must each be caught.

Run: python3 sql/varka/plans/verify_long_column_divide.py [seed] [pairs]   (about 15 seconds)
Exit status is 0 only when no pair is wrong and both faults are caught.
"""

import random
import struct
import sys
from fractions import Fraction

MASK = (1 << 64) - 1
MIN, MAX = -(1 << 63), (1 << 63) - 1
TWO_52 = 2.0**52
THREE_2_51 = 3 * 2.0**51


def wrap(x):
    x &= MASK
    return x - (1 << 64) if x >> 63 else x


def to_float(x):
    return struct.unpack("f", struct.pack("f", x))[0]


def fma(a, b, c):
    return float(Fraction(a) * Fraction(b) + Fraction(c))


def d2l(x):
    return max(MIN, min(MAX, int(x)))


def bits(x):
    return struct.unpack("q", struct.pack("d", x))[0]


def kernel(a, b, fault=None):
    ua, ub = wrap(abs(a)), wrap(abs(b))
    ad, bd = abs(float(a)), abs(float(b))
    r0 = to_float(1.0 / to_float(bd))
    r = r0 if fault == "unrefined" else fma(fma(-bd, r0, 1.0), r0, r0)
    q1 = d2l((ad * r0 + TWO_52) - TWO_52)
    r1 = wrap(ua - ub * q1)
    q3 = wrap(bits(float(r1) * r + THREE_2_51) - bits(THREE_2_51))
    r3 = wrap(r1 - ub * q3)
    q = wrap(q1 + q3 + (0 if fault == "uncorrected" else r3 >> 63))
    s = (a ^ b) >> 63
    return wrap((q ^ s) - s)


def java(a, b):
    q = abs(a) // abs(b)
    return wrap(-q if (a < 0) != (b < 0) else q)


def corners():
    out = {3, 5, 7} | {10**k for k in range(19)}
    for k in range(64):
        for near in range(-2, 3):
            out |= {(1 << k) + near, -(1 << k) + near}
    return sorted(c for c in out if MIN <= c <= MAX)


def draw(rnd):
    b = wrap(rnd.getrandbits(64)) >> rnd.randrange(64) or 1
    place = rnd.randrange(4)
    if place == 0:
        return wrap(rnd.getrandbits(64)) >> rnd.randrange(64), b
    a = abs(b) * rnd.randrange((1 << 63) // abs(b) + 1) + rnd.randrange(-1, 2)
    if place == 3:
        a += abs(b) // 2
    return max(0, min(MAX, a)) * rnd.choice((1, -1)), b


def main():
    seed = int(sys.argv[1]) if len(sys.argv) > 1 else 30
    pairs = int(sys.argv[2]) if len(sys.argv) > 2 else 1000000
    cs = corners()
    wrong = {
        fault: sum(kernel(a, b, fault) != java(a, b) for a in cs for b in cs if b)
        for fault in (None, "unrefined", "uncorrected")
    }
    rnd = random.Random(seed)
    drawn = sum(kernel(a, b) != java(a, b) for a, b in (draw(rnd) for _ in range(pairs)))
    print(f"{len(cs)} corners squared: {wrong[None]} wrong; {pairs} drawn: {drawn} wrong")
    print(f"planted faults: {wrong['unrefined']} and {wrong['uncorrected']} corner pairs wrong")
    return 0 if not wrong[None] and not drawn and wrong["unrefined"] and wrong["uncorrected"] else 1


if __name__ == "__main__":
    sys.exit(main())
