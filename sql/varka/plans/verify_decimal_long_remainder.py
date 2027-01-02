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

"""The decimal remainder as one long (VARKA-577, part 577a), against Spark's definition.

The kernel's side is what `VarkaDecimalCompiler.longRemainder` builds: both unscaled values times
a power of ten to the larger scale, Java's long remainder, and `pmod`'s second one. Spark's side is
its definition over rationals: the truncated remainder, and `(r + n) % n` where `r` is negative.
They are compared at every pair of values of every pair of types of one or two digits, and at
seeded pairs of the types of up to 18 digits that a long holds at the larger scale.

Over every pair of types of up to 18 digits it also checks what the compiler assumes: a pair that
a long holds has a result type within 18 digits, neither rescale passes 18 digits, and `%` always
fits the result type, as `pmod` does unless its divisor has more integral digits than its
dividend, the shape the compiler declines. And 15 digits are the most whose values are all under
`2^52`, the literal divisor's limit.

A planted fault, the operands taken without their rescale, must be caught.

Run: python3 sql/varka/plans/verify_decimal_long_remainder.py [seed] [pairs]
Exit status is 0 only when nothing is wrong and the fault is caught.
"""

import random
import sys
from fractions import Fraction


def java_rem(a, b):
    r = abs(a) % abs(b)
    return -r if a < 0 else r


def kernel(pmod, x, y):
    """The unscaled answer at the larger scale, or None for a zero divisor."""
    if y == 0:
        return None
    r = java_rem(x, y)
    return java_rem(r + y, y) if pmod and r < 0 else r


def truncated(a, b):
    q = a / b
    whole = abs(q.numerator) // q.denominator
    return a - b * (whole if q >= 0 else -whole)


def spark(pmod, a, b):
    if b == 0:
        return None
    r = truncated(a, b)
    return truncated(r + b, b) if pmod and r < 0 else r


def rule(t1, t2):
    scale = max(t1[1], t2[1])
    return min(t1[0] - t1[1], t2[0] - t2[1]) + scale, scale


def types(digits):
    return [(p, s) for p in range(1, digits + 1) for s in range(p + 1)]


def long_holds(t1, t2):
    return max(t1[0] - t1[1], t2[0] - t2[1]) + max(t1[1], t2[1]) <= 18


def pmod_declined(t1, t2):
    return t2[0] - t2[1] > t1[0] - t1[1]


def wrong_at(t1, t2, a, b, rescaled=True):
    """Whether `%` or an admitted `pmod` differs from Spark's, or leaves the result type."""
    p, s = rule(t1, t2)
    x = a * 10 ** (s - t1[1]) if rescaled else a
    y = b * 10 ** (s - t2[1]) if rescaled else b
    for pmod in (False, True):
        if pmod and pmod_declined(t1, t2):
            continue
        want = spark(pmod, Fraction(a, 10 ** t1[1]), Fraction(b, 10 ** t2[1]))
        want = None if want is None else want * 10**s
        if kernel(pmod, x, y) != want or want is not None and abs(want) >= 10**p:
            return True
    return False


def exhaustive(rescaled):
    return sum(
        wrong_at(t1, t2, a, b, rescaled)
        for t1 in types(2)
        for t2 in types(2)
        for a in range(1 - 10 ** t1[0], 10 ** t1[0])
        for b in range(1 - 10 ** t2[0], 10 ** t2[0])
    )


def drawn(seed, pairs):
    rnd = random.Random(seed)
    held = [(t1, t2) for t1 in types(18) for t2 in types(18) if long_holds(t1, t2)]
    wrong = 0
    for _ in range(pairs):
        t1, t2 = rnd.choice(held)
        a = rnd.randrange(10 ** rnd.randint(1, t1[0])) * rnd.choice((1, -1))
        b = rnd.randrange(10 ** rnd.randint(1, t2[0])) * rnd.choice((1, -1))
        wrong += wrong_at(t1, t2, a, b)
    return wrong


def type_rules():
    """Pairs of types that break what the compiler assumes of them."""
    broken = 0
    for t1 in types(18):
        for t2 in types(18):
            if not long_holds(t1, t2):
                continue
            p, s = rule(t1, t2)
            # Each operand's digits at the larger scale; |r| <= |x| and |r| < |y|.
            d1, d2 = t1[0] + s - t1[1], t2[0] + s - t2[1]
            broken += p > 18 or d1 > 18 or d2 > 18 or min(d1, d2) > p
            broken += not pmod_declined(t1, t2) and d2 > p
    return broken


def main():
    seed = int(sys.argv[1]) if len(sys.argv) > 1 else 577
    pairs = int(sys.argv[2]) if len(sys.argv) > 2 else 200000
    wrong, fault = exhaustive(True), exhaustive(False)
    far, broken = drawn(seed, pairs), type_rules()
    limit = 10**15 - 1 < 2**52 <= 10**16 - 1
    print(f"types of one and two digits, every value: {wrong} wrong; unrescaled: {fault} wrong")
    print(f"{pairs} drawn pairs of types up to 18 digits: {far} wrong")
    print(f"pairs of types that break the type rules: {broken}; 15 digits are the limit: {limit}")
    return 0 if not (wrong or far or broken) and fault and limit else 1


if __name__ == "__main__":
    sys.exit(main())
