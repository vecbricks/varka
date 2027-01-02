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

"""The remainder of two 128-bit decimals (VARKA-577, 10.8) on real doubles, beside its proof.

`sql/varka/proofs/pair_remainder.smt2` bounds the rounding errors of the quotient's estimate. This
runs that arithmetic, form E of `VarkaPairRemainderLowering`, on Python's doubles, which are
binary64, and on exact integers, over seeded pairs below `2^127`: exact multiples and their
neighbours, divisors near a power of two, dividends at the top, and uniform draws. It checks the
answers, and that each estimate and each last remainder is inside the proof's bounds. Then it
counts the wrong answers of each planted fault: those the proof's checks plant in the estimate and
the rounds. One correction for two, and a shrink of `2^-51`, are expected to give none.

Run: python3 sql/varka/plans/verify_pair_remainder.py [seed] [pairs]
Exit status is 0 only when nothing is wrong and every fault that should be caught is.
"""

import random
import sys
from fractions import Fraction

TOP = (1 << 127) - 1
LOW52 = (1 << 52) - 1
SHRINK = 1 - 2.0**-49
U = Fraction(1, 1 << 53)
CAUGHT = {
    "no shrink": {"shrink": 1.0},
    "two rounds": {"rounds": 2},
    "no correction": {"fixes": 0},
}
NOT_CAUGHT = {
    "one correction": {"fixes": 1},
    "a shrink of 2^-51": {"shrink": 1 - 2.0**-51},
}


def to_double(v):
    top = float(v >> 104) * 2.0**104 + float((v >> 52) & LOW52) * 2.0**52
    return top + float(v & LOW52)


def remainder(a, b, shrink=SHRINK, rounds=3, fixes=2, check=False):
    """`a % b` as the kernel computes it, or None where a round leaves a negative remainder."""
    inverse = (1.0 / to_double(b)) * shrink
    r = a
    for _ in range(rounds):
        estimate = to_double(r) * inverse
        if check and r:
            factor = Fraction(estimate) * b / r
            assert 1 - 24 * U < factor < 1, (a, b, factor)
        r -= int(estimate) * b
        if r < 0:
            return None
    assert not check or r < 2 * b, (a, b, r)
    for _ in range(fixes):
        if r >= b:
            r -= b
    return r


def draw(rng):
    kind = rng.randrange(5)
    b = rng.getrandbits(rng.randrange(1, 128))
    if kind == 0:
        b = (1 << rng.randrange(127)) + rng.randrange(-3, 4)
    b = max(1, min(b, TOP))
    if kind in (1, 2):
        a = b * (rng.getrandbits(rng.randrange(1, 128)) % (TOP // b + 1)) + rng.randrange(-1, 2)
    elif kind == 3:
        a = TOP - rng.randrange(4)
    else:
        a = rng.getrandbits(127)
    return max(0, min(a, TOP)), b


def main():
    seed = int(sys.argv[1]) if len(sys.argv) > 1 else 577
    pairs = int(sys.argv[2]) if len(sys.argv) > 2 else 150_000
    rng = random.Random(seed)
    faults = CAUGHT | NOT_CAUGHT
    wrong = dict.fromkeys(faults, 0)
    bad = 0
    for _ in range(pairs):
        a, b = draw(rng)
        bad += remainder(a, b, check=True) != a % b
        for name, change in faults.items():
            wrong[name] += remainder(a, b, **change) != a % b
    print(f"{pairs} pairs, seed {seed}: {bad} wrong")
    for name, count in wrong.items():
        print(f"fault, {name}: {count} wrong")
    return 1 if bad or any(wrong[name] == 0 for name in CAUGHT) else 0


if __name__ == "__main__":
    sys.exit(main())
