#!/usr/bin/env python3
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
"""Row 360's algorithms on exact integers. Every word is a Java long modelled as an int in
[0, 2^64) with wrapping arithmetic; the reference is Python's int.
Run: python3 VARKA-360-verify.py"""

import random

M64 = (1 << 64) - 1
M32 = (1 << 32) - 1
W = 1 << 64
T127 = 1 << 127
C38 = 10**38 - 1
rng = random.Random(360)
checks = 0


def ok(cond, what):
    global checks
    checks += 1
    if not cond:
        raise AssertionError(what)


def s64(u):  # the long's signed reading
    return u - W if u >> 63 else u


def words(v):  # v in [-2^127, 2^127) -> (lo, hi) as unsigned 64-bit patterns
    v &= (1 << 128) - 1
    return v & M64, v >> 64


def value(lo, hi):  # hi read signed, lo unsigned
    return s64(hi) * W + lo


def add(a, b):
    return (a + b) & M64


def sub(a, b):
    return (a - b) & M64


def mul(a, b):
    return (a * b) & M64


def ashr63(a):
    return M64 if a >> 63 else 0


# ---- 1. the carry and the borrow, both forms -------------------------------------------------
def carry_compare(a, s):  # CondValue(Compare(ULT, s, a))
    return 1 if s < a else 0


def borrow_compare(a, b):  # CondValue(Compare(ULT, a, b))
    return 1 if a < b else 0


def carry_bits(a, b, s):  # ((a & b) | ((a | b) & ~s)) >>> 63
    return ((a & b) | ((a | b) & (s ^ M64))) >> 63


def borrow_bits(a, b, d):  # ((~a & b) | (~(a ^ b) & d)) >>> 63
    return (((a ^ M64) & b) | (((a ^ b) ^ M64) & d)) >> 63


def pair_add(x, y, form):
    lo = add(x[0], y[0])
    c = carry_compare(x[0], lo) if form == "COMPARE" else carry_bits(x[0], y[0], lo)
    return lo, add(add(x[1], y[1]), c)


def pair_sub(x, y, form):
    lo = sub(x[0], y[0])
    b = borrow_compare(x[0], y[0]) if form == "COMPARE" else borrow_bits(x[0], y[0], lo)
    return lo, sub(sub(x[1], y[1]), b)


WORD_EDGES = [0, 1, 2, M64, M64 - 1, 1 << 63, (1 << 63) - 1, (1 << 63) + 1, M32, M32 + 1]
for a in WORD_EDGES:
    for b in WORD_EDGES:
        s, d = add(a, b), sub(a, b)
        ok(carry_compare(a, s) == (a + b) >> 64 == carry_bits(a, b, s), "carry edge")
        ok(borrow_compare(a, b) == (1 if a < b else 0) == borrow_bits(a, b, d), "borrow edge")
for _ in range(200000):
    a, b = rng.getrandbits(64), rng.getrandbits(64)
    s, d = add(a, b), sub(a, b)
    ok(carry_compare(a, s) == (a + b) >> 64 == carry_bits(a, b, s), "carry random")
    ok(borrow_compare(a, b) == (1 if a < b else 0) == borrow_bits(a, b, d), "borrow random")


def pair_values(p):
    b = 10**p - 1
    edges = [
        0,
        1,
        -1,
        b,
        -b,
        b - 1,
        1 - b,
        W - 1,
        W,
        W + 1,
        -W,
        -W + 1,
        -W - 1,
        (1 << 63),
        (1 << 63) - 1,
        -(1 << 63),
        -(1 << 63) - 1,
    ]
    return [v for v in edges if abs(v) <= b] + [rng.randint(-b, b) for _ in range(300)]


# ---- 2. class U: P from 19 to 38, operands of P - 1 digits, no word wraps --------------------
for P in range(19, 39):
    vals = pair_values(P - 1)
    for x in vals:
        for y in vals[:40]:
            for form in ("COMPARE", "BITS"):
                ok(value(*pair_add(words(x), words(y), form)) == x + y, "U sum")
                ok(value(*pair_sub(words(x), words(y), form)) == x - y, "U difference")
            ok(abs(x + y) <= 10**P - 1 < T127 and abs(x - y) <= 10**P - 1, "U bound")
# One digit wider the bound has a witness, and at 38 digits the words wrap.
ok(abs((10**38 - 1) * 2) > T127, "the witness of 38-digit operands wraps 128 bits")


# ---- 3. class K: the wrapped sum fails the 10^38 check exactly where the exact one does ------
def less128(x, y):  # DecimalWords.compare(LT): LT(hi) | (EQ(hi) & ULT(lo))
    return s64(x[1]) < s64(y[1]) or (x[1] == y[1] and x[0] < y[0])


def overflows(w):  # Or(compare(GT, w, C), compare(LT, w, -C)), C = 10^38 - 1 as two slots
    return less128(words(C38), w) or less128(w, words(-C38))


def class_k(x, y, minus, mode):
    """mode LEGACY, TRY or ANSI. Returns ('value', v), ('null',) or ('decline',)."""
    w = (
        pair_sub(words(x), words(y), "COMPARE")
        if minus
        else pair_add(words(x), words(y), "COMPARE")
    )
    if overflows(w):
        return ("decline",) if mode == "ANSI" else ("null",)
    return ("value", value(*w))


def spark_k(x, y, minus, mode):
    exact = x - y if minus else x + y
    if abs(exact) > C38:  # Decimal.changePrecision(38, s) fails
        return ("decline",) if mode == "ANSI" else ("null",)  # ANSI raises on the row path
    return ("value", exact)


k_vals = [
    0,
    1,
    -1,
    C38,
    -C38,
    C38 - 1,
    1 - C38,
    C38 // 2,
    C38 // 2 + 1,
    -(C38 // 2) - 1,
    T127 - C38,
    T127 - C38 - 1,
    T127 - C38 + 1,
    C38 - T127,
    5 * 10**37,
    -5 * 10**37,
    5 * 10**37 - 1,
    W,
    -W,
    W - 1,
] + [rng.randint(-C38, C38) for _ in range(1500)]
seen = set()
for x in k_vals:
    for y in k_vals[:60] + [rng.choice([C38 - abs(x), abs(x) - C38, C38 - abs(x) + 1])]:
        for minus in (False, True):
            for mode in ("LEGACY", "TRY", "ANSI"):
                got, want = class_k(x, y, minus, mode), spark_k(x, y, minus, mode)
                ok(got == want, f"class K {x} {y} {minus} {mode}: {got} != {want}")
                seen.add((got[0], abs(x - y if minus else x + y) >= T127))
ok(
    {("null", True), ("null", False), ("value", False), ("decline", True)} <= seen,
    "class K saw a wrapped overflow, an unwrapped overflow and a fitting sum",
)
# the lemma's margin: 2^128 - 2 * (10^38 - 1) > 10^38 - 1
ok((1 << 128) - 2 * C38 > C38, "lemma margin")


# ---- 4. the limb network of WideMul, as VarkaDecimalLowering.lower builds it -----------------
def wide_mul(x, y, one_limb=False):
    """Words (lo, hi) of the signed product of two longs given as 64-bit patterns."""
    xl, xh, yl = x & M32, x >> 32, y & M32
    p0, p1 = mul(xl, yl), mul(xh, yl)
    ok(xl * yl < W and xh * yl < W, "limb products fit a word")
    y_if_neg_x = y & ashr63(x)
    if one_limb:
        t = add(p1, p0 >> 32)
        ok(xh * yl + (p0 >> 32) < W, "t fits")
        return add((t << 32) & M64, 0) | (p0 & M32), sub(t >> 32, y_if_neg_x)
    yh = y >> 32
    p2, p3 = mul(xl, yh), mul(xh, yh)
    corrections = add(y_if_neg_x, x & ashr63(y))
    t = add(p1, p0 >> 32)
    u = add(p2, t & M32)
    ok(xh * yl + (p0 >> 32) < W and xl * yh + (t & M32) < W, "t and u fit")
    ok(xh * yh + (t >> 32) + (u >> 32) < W, "hi before the correction fits")
    lo = ((u << 32) & M64) | (p0 & M32)
    hi = add(sub(add(p3, t >> 32), corrections), u >> 32)
    return lo, hi


LONG_EDGES = [
    0,
    1,
    -1,
    2,
    -2,
    (1 << 63) - 1,
    -(1 << 63),
    1 - (1 << 63),
    M32,
    -M32,
    M32 + 1,
    -(M32 + 1),
    1 << 31,
    -(1 << 31),
    10**18 - 1,
    1 - 10**18,
    10**18,
    10**17 - 1,
    (1 << 62),
    -(1 << 62),
    0x00000000FFFFFFFF,
    0xFFFFFFFF,
    -0x100000000 + 1,
]
for k in range(0, 19):
    c = 10**k
    for xv in LONG_EDGES + [rng.randint(-(1 << 63), (1 << 63) - 1) for _ in range(3000)]:
        x = xv & M64
        ok(value(*wide_mul(x, c)) == xv * c, f"two-limb constant 10^{k}")
        if c <= M32:
            ok(value(*wide_mul(x, c, one_limb=True)) == xv * c, f"one-limb constant 10^{k}")
for xv in LONG_EDGES:
    for yv in LONG_EDGES:
        ok(value(*wide_mul(xv & M64, yv & M64)) == xv * yv, "column edges")


# ---- 5. the rescales up ----------------------------------------------------------------------
def wide_rescale(xv, k):  # a 64-bit value times 10^k, 1 <= k <= 18: one WideMul, both words
    c = 10**k
    return wide_mul(xv & M64, c, one_limb=c <= M32)


def pair_times_word(x, c):
    """A pair times the 64-bit constant c read UNSIGNED (0 <= c < 2^64), modulo 2^128.
    hi = WideMul.HIGH(lo, c) + (c where lo < 0 as a long) + (lo where c >= 2^63) + x.hi * c."""
    lo, hi = x
    plo, phi = wide_mul(lo, c)
    phi = add(phi, c & ashr63(lo))
    if c >> 63:
        phi = add(phi, lo)
    return plo, add(phi, mul(hi, c))


def long_times_two_words(xv, big):
    """A 64-bit value times the constant big = ch * 2^64 + cl (0 <= big < 2^127), mod 2^128.
    hi = WideMul.HIGH(x, cl) + (x where cl >= 2^63) + x * ch."""
    x = xv & M64
    cl, ch = big & M64, big >> 64
    plo, phi = wide_mul(x, cl)
    if cl >> 63:
        phi = add(phi, x)
    return plo, add(phi, mul(x, ch))


for p in range(1, 19):  # a 64-bit operand of p digits rescaled by k, class U: p + k <= 37
    b = 10**p - 1
    for k in range(1, 38 - p):
        for xv in [0, 1, -1, b, -b, b // 2, -(b // 3)] + [rng.randint(-b, b) for _ in range(40)]:
            got = wide_rescale(xv, k) if k <= 18 else long_times_two_words(xv, 10**k)
            ok(value(*got) == xv * 10**k, f"long rescale p={p} k={k}")
for xv in LONG_EDGES + [rng.randint(-(1 << 63), (1 << 63) - 1) for _ in range(2000)]:
    for k in range(1, 20):  # a BIGINT times 10^k, k to 19: |l * 10^19| < 2^127
        got = wide_rescale(xv, k) if k <= 18 else long_times_two_words(xv, 10**k)
        ok(value(*got) == xv * 10**k, f"bigint rescale k={k}")
for p in range(19, 38):  # a pair of p digits rescaled by k, class U: p + k <= 37
    for k in range(1, 38 - p):
        for xv in pair_values(p)[:120]:
            ok(value(*pair_times_word(words(xv), 10**k)) == xv * 10**k, f"pair rescale {p} {k}")
for k in range(1, 20):  # class K: a pair within the guard 10^(38 - k) - 1 times 10^k, k to 19
    g = 10 ** (38 - k) - 1
    for xv in [0, 1, -1, g, -g, g - 1, 1 - g] + [rng.randint(-g, g) for _ in range(300)]:
        got = pair_times_word(words(xv), 10**k)
        ok(value(*got) == xv * 10**k and abs(xv * 10**k) <= C38, f"class K rescale k={k}")
    # the first value the guard rejects leaves the bound: the guard is exact
    ok(abs((g + 1) * 10**k) > C38, "guard is tight")
for p in list(range(1, 19)) + [19]:  # class K, a 64-bit operand (19 stands for a BIGINT)
    b = (1 << 63) if p == 19 else 10**p - 1
    for k in range(1, 38):
        g = 10 ** (38 - k) - 1
        guarded = b > g  # the guard GuardedRange(x, -g, g, FAIL) is emitted exactly here
        ok(guarded == (p + k > 38), "the guard is emitted exactly where p + k > 38")
        if guarded:
            ok(g <= (1 << 63) - 1, "an emitted guard's bound fits a long")
        top, bottom = min(b, g, (1 << 63) - 1), -min(b, g)
        for xv in [0, 1, -1, top, bottom] + [rng.randint(bottom, top) for _ in range(12)]:
            got = wide_rescale(xv, k) if k <= 18 else long_times_two_words(xv, 10**k)
            ok(value(*got) == xv * 10**k and abs(xv * 10**k) <= C38, f"class K long p={p} k={k}")
# The planted order (multiply, then check the wrapped product) passes a value the guard rejects.
planted = None
for k in range(1, 20):
    g = 10 ** (38 - k) - 1
    for _ in range(4000):
        xv = rng.randint(g + 1, C38)
        wrapped = value(*pair_times_word(words(xv), 10**k))
        if abs(wrapped) <= C38:
            planted = (k, xv, wrapped)
            break
    if planted:
        break
ok(planted is not None, "a witness of the multiply-then-check order exists")
# Trino's vectors (READING_TRINO_DECIMAL.md 9 item 3): a (38, 0) plus a (38, 1), class K with
# k = 1. 17014 * 10^33 times 10 stays below 2^127 and 17015 * 10^33 times 10 passes it; both
# are past the guard 10^37 - 1, so both decline, and Spark's exact sum is 38 nines at scale 1.
tx, ty = 17015 * 10**33, -(7015 * 10**33 * 10 + 1)
ok(tx * 10 > T127 > 17014 * 10**33 * 10, "Trino's 17015 vector wraps the rescale")
ok(tx > 10**37 - 1 and 17014 * 10**33 > 10**37 - 1, "both vectors are past the guard")
ok(tx * 10 + ty == C38 and abs(ty) <= C38, "Spark's exact sum is 38 nines")


# ---- 6. the type rule: Spark's result type of Add and Subtract, and the class ----------------
def adjust(p, s):  # DecimalType.adjustPrecisionScale
    if p <= 38:
        return p, s
    int_digits = p - s
    return 38, max(38 - int_digits, min(s, 6))


def bounded(p, s):
    return min(p, 38), min(s, 38)


def add_type(p1, s1, p2, s2, loss):
    s = max(s1, s2)
    p = max(p1 - s1, p2 - s2) + s + 1
    return (adjust(p, s) if loss else bounded(p, s)), (p, s)


counts = {}
for loss in (True, False):
    for p1 in range(1, 39):
        for s1 in range(0, p1 + 1):
            for p2 in range(1, 39):
                for s2 in range(0, p2 + 1):
                    (pr, sr), (p, s) = add_type(p1, s1, p2, s2, loss)
                    cls = "64" if p <= 18 else "U" if p <= 38 else "K" if sr == s else "C"
                    counts[(loss, cls)] = counts.get((loss, cls), 0) + 1
                    if cls == "U":
                        # each operand at scale S has at most P - 1 digits
                        ok(p1 + (s - s1) <= p - 1 and p2 + (s - s2) <= p - 1, "U operand digits")
                        # a pair operand rescales by at most 18; a long by at most 36
                        for pi, si in ((p1, s1), (p2, s2)):
                            ok(s - si <= (18 if pi >= 19 else 36), "U rescale width")
                    if cls == "K" and loss:
                        ok(s <= 6, "class K under precision loss keeps a scale of 6 or less")
                    if cls == "C":
                        ok(loss and s > 6, "class C needs precision loss and S > 6")
ok(counts[(False, "C")] if (False, "C") in counts else 0 == 0, "no class C without loss")
print("classes (allowPrecisionLoss, class) -> type pairs:", dict(sorted(counts.items())))


# ---- 7. the heights (Analysis: a leaf is 0, a node 1 + its deepest child) --------------------
def h(*kids):
    return 1 + max(kids)


LEAF = 0


def h_widemul(x, y, word, one_limb):
    xl, xh, yl = h(x, LEAF), h(x, LEAF), h(y, LEAF)
    p0, p1 = h(xl, yl), h(xh, yl)
    p0h = h(p0, LEAF)
    yneg = h(y, h(x, LEAF))
    t = h(p1, p0h)
    if one_limb:
        return h(h(t, LEAF), h(p0, LEAF)) if word == "LOW" else h(h(t, LEAF), yneg)
    yh = h(y, LEAF)
    p2, p3 = h(xl, yh), h(xh, yh)
    corr = h(yneg, h(x, h(y, LEAF)))
    u = h(p2, h(t, LEAF))
    if word == "LOW":
        return h(h(u, LEAF), h(p0, LEAF))
    return h(h(h(p3, h(t, LEAF)), corr), h(u, LEAF))


def h_sum(alo, ahi, blo, bhi):  # widePair: (lo, hi)
    lo = h(alo, blo)
    carry = h(h(lo, alo))  # CondValue(Compare)
    return lo, h(h(ahi, bhi), carry)


def h_less(xlo, xhi, ylo, yhi):  # DecimalWords.lessThan
    return h(h(xhi, yhi), h(h(xhi, yhi), h(xlo, ylo)))


def h_pair_times_word(lo, hi, one_limb):
    plo = h_widemul(lo, LEAF, "LOW", one_limb)
    phi = h(h(h_widemul(lo, LEAF, "HIGH", one_limb), h(LEAF, h(lo, LEAF))), h(hi, LEAF))
    return plo, phi


def h_check(lo, hi):  # class K: g = GuardedRange(CondValue(Or(gt, lt))); words + g
    g = h(h(h(h_less(LEAF, LEAF, lo, hi), h_less(lo, hi, LEAF, LEAF))))
    return h(lo, g), h(hi, g)


col = (LEAF, LEAF)
ext = (LEAF, 1)  # a 64-bit value and its sign extension
heights = {}
s_lo, s_hi = h_sum(*col, *col)
heights["x20 + y20 stored (InterleaveDecimal root)"] = h(s_lo, s_hi)
heights["x20 + y20 < z20 (filter)"] = h_less(s_lo, s_hi, *col)
r1 = (h_widemul(LEAF, LEAF, "LOW", True), h_widemul(LEAF, LEAF, "HIGH", True))
r2 = (h_widemul(LEAF, LEAF, "LOW", False), h_widemul(LEAF, LEAF, "HIGH", False))
heights["WideMul one limb (lo, hi)"] = r1
heights["WideMul two limbs (lo, hi)"] = r2
heights["l + x9 stored: l * 10^2 one limb, plus x9 extended"] = h(*h_sum(*r1, *ext))
heights["l + x18 stored: l * 10^4 one limb"] = h(*h_sum(*r1, *ext))
heights["CAST(x18 AS DECIMAL(38, 10)) stored: x * 10^6 one limb"] = h(*r1)
heights["x * 10^12 stored: two limbs"] = h(*r2)
pr1 = h_pair_times_word(*col, True)
pr2 = h_pair_times_word(*col, False)
heights["x20 - y20s4 stored: pair * 10^2 one limb"] = h(*h_sum(*pr1, *col))
heights["x20 - y20s4 < z (filter)"] = h_less(*h_sum(*pr1, *col), *col)
heights["pair * 10^12 two limbs, then a sum, stored"] = h(*h_sum(*pr2, *col))
k_lo, k_hi = h_check(*h_sum(*col, *col))
heights["x38s2 + y38s2 stored, class K at one scale"] = h(k_lo, k_hi)
heights["class K at one scale < z (filter)"] = h_less(k_lo, k_hi, *col)
gp = (1, 1)  # a pair under its FAIL guard: GuardedRange over each word
kk = h_check(*h_sum(*h_pair_times_word(*gp, True), *col))
heights["class K, a guarded pair * 10^k one limb, stored"] = h(*kk)
kk2 = h_check(*h_sum(*h_pair_times_word(*gp, False), *col))
heights["class K, a guarded pair * 10^k two limbs, stored"] = h(*kk2)
for name, v in heights.items():
    print(f"height {v!s:>9}  {name}")

print(f"planted multiply-then-check witness: k={planted[0]} x={planted[1]} wrapped={planted[2]}")
print(f"OK: {checks} checks, 0 failures")
