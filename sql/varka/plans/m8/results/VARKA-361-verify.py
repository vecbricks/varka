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
"""Row 361's algorithms on exact integers: the 64 by 64 to 128 limb network, its one-limb
form, the MULVL low word, the three sign words, the partial products row 362 reads, the
planted middle column, the zero-limb and all-ones-limb rewrites, and the type rule.
Words are Java longs modelled as ints in [0, 2^64). Run: python3 VARKA-361-verify.py"""

import os
import random
import re
import sys

M64 = (1 << 64) - 1
M32 = (1 << 32) - 1
W = 1 << 64
rng = random.Random(361)
checks = 0


def ok(cond, what):
    global checks
    checks += 1
    if not cond:
        raise AssertionError(what)


def s64(u):
    return u - W if u >> 63 else u


def add(a, b):
    return (a + b) & M64


def sub(a, b):
    return (a - b) & M64


def mul(a, b):
    return (a * b) & M64


# ---- the three sign words of decimalSignWord ---------------------------------------------------
def sign_ashr(x):  # x >> 63
    return M64 if x >> 63 else 0


def sign_neg_lshr(x):  # 0 - (x >>> 63)
    return sub(0, x >> 63)


def sign_blend(x):  # IfElse(x < 0, -1, 0)
    return M64 if s64(x) < 0 else 0


# ---- the network, as VarkaDecimalLowering builds it --------------------------------------------
def network(
    x, y, signed_x=True, signed_y=True, one_limb=False, low="LIMBS", planted=False, sign=sign_ashr
):
    """(lo, hi) of x * y. signed_x / signed_y say how each 64-bit pattern is read; the
    unsigned readings are the partial products of row 362's column sum."""
    xl, xh, yl = x & M32, x >> 32, y & M32
    p0, p1 = mul(xl, yl), mul(xh, yl)
    ok(xl * yl < W and xh * yl < W, "p0 and p1 fit a word")
    corr = 0
    if signed_x:
        corr = add(corr, y & sign(x))
    if one_limb:
        t = add(p1, p0 >> 32)
        ok(xh * yl + (p0 >> 32) < W, "t fits a word")
        lo = ((t << 32) & M64) | (p0 & M32)
        hi = sub(t >> 32, corr)
    else:
        yh = y >> 32
        p2, p3 = mul(xl, yh), mul(xh, yh)
        ok(xl * yh < W and xh * yh < W, "p2 and p3 fit a word")
        if signed_y:
            corr = add(corr, x & sign(y))
        if planted:  # MIDDLE_COLUMN_ONE_WORD: t = p1 + p2 + (p0 >>> 32), hi = p3 + (t >>> 32)
            t = add(add(p1, p2), p0 >> 32)
            lo = ((t << 32) & M64) | (p0 & M32)
            hi = sub(add(p3, t >> 32), corr)
        else:
            t = add(p1, p0 >> 32)
            u = add(p2, t & M32)
            ok(xh * yl + (p0 >> 32) < W and xl * yh + (t & M32) < W, "t and u fit a word")
            ok(xh * yh + (t >> 32) + (u >> 32) < W, "hi before the correction fits a word")
            lo = ((u << 32) & M64) | (p0 & M32)
            hi = add(sub(add(p3, t >> 32), corr), u >> 32)
    if low == "MULVL":
        lo = mul(x, y)
    return lo, hi


def signed_value(lo, hi):
    return s64(hi) * W + lo


def unsigned_value(lo, hi):
    return hi * W + lo


EDGES = [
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
    (1 << 31) - 1,
    1 << 32,
    -(1 << 32),
    1 << 62,
    -(1 << 62),
]
for p in (9, 15, 17, 18):
    EDGES += [10**p - 1, 1 - 10**p]
EDGES += [10**k for k in range(0, 19)]
RANDOM = [rng.randint(-(1 << 63), (1 << 63) - 1) for _ in range(1500)]
RANDOM += [rng.randint(-(10**18 - 1), 10**18 - 1) for _ in range(1500)]

# ---- 1. the signed product, both low-word forms, the three sign words --------------------------
for xv in EDGES + RANDOM:
    for yv in EDGES + RANDOM[:60]:
        x, y = xv & M64, yv & M64
        ok(sign_ashr(x) == sign_neg_lshr(x) == sign_blend(x), "the three sign words agree")
        want = xv * yv
        for low in ("LIMBS", "MULVL"):
            ok(signed_value(*network(x, y, low=low)) == want, f"signed product {xv} {yv} {low}")
        ok(abs(want) <= 1 << 126, "the product fits 128 bits with room")
        if 0 <= yv <= M32:
            for low in ("LIMBS", "MULVL"):
                got = network(x, y, one_limb=True, low=low)
                ok(signed_value(*got) == want, f"one-limb product {xv} {yv} {low}")

# ---- 2. the partial products of row 362: unsigned and mixed readings ---------------------------
for xv in EDGES + RANDOM[:600]:
    for yv in EDGES + RANDOM[:40]:
        x, y = xv & M64, yv & M64
        ok(
            unsigned_value(*network(x, y, signed_x=False, signed_y=False)) == x * y,
            "unsigned by unsigned",
        )
        ok(
            signed_value(*network(x, y, signed_x=True, signed_y=False)) == xv * y,
            "signed by unsigned",
        )
        ok(
            signed_value(*network(x, y, signed_x=False, signed_y=True)) == x * yv,
            "unsigned by signed",
        )

# ---- 3. the planted middle column --------------------------------------------------------------
wrong = {"none": 0, "one": 0, "two": 0}
total = {"none": 0, "one": 0, "two": 0}
witness = {}
b18 = 10**18 - 1
for _ in range(200000):
    xv, yv = rng.randint(-b18, b18), rng.randint(-b18, b18)
    cls = ("none", "one", "two")[(xv < 0) + (yv < 0)]
    total[cls] += 1
    got = signed_value(*network(xv & M64, yv & M64, planted=True))
    if got != xv * yv:
        wrong[cls] += 1
        witness.setdefault(cls, (xv, yv))
ok(wrong["none"] == 0, "the planted order is right for two non-negative operands")
ok(wrong["one"] > 0 and wrong["two"] > 0, "and wrong for one and for two negative operands")
ok(
    signed_value(*network(-b18 & M64, -b18 & M64, planted=True)) == b18 * b18,
    "-(10^18 - 1) squared does not detect the planted order",
)
ok(signed_value(*network(b18, b18, planted=True)) == b18 * b18, "nor does its positive square")
# the witnesses the suite pins: the first of each sign class in the draw above, and for the
# constant form row 360's plan names (a constant with two large limbs, Long.MAX_VALUE) a draw
W1, W2 = witness["one"], witness["two"]
LMAX = (1 << 63) - 1
W3 = next(
    x
    for x in (rng.randint(-b18, -1) for _ in range(200000))
    if signed_value(*network(x & M64, LMAX, planted=True)) != x * LMAX
)
for x, y in (W1, W2, (W3, LMAX)):
    ok(signed_value(*network(x & M64, y & M64, planted=True)) != x * y, "a pinned witness fails")
    ok(signed_value(*network(x & M64, y & M64)) == x * y, "and the real order is right on it")
# The committed witnesses themselves, read from results/VARKA-361-planted-carry.txt (the file
# beside this script once it is committed, or a path given as the first argument): the first
# wrong pair of each sign class fails under the planted order and passes under the real one,
# and each pair the file calls "right" is right under the planted order.
HERE = os.path.dirname(os.path.abspath(__file__))
COMMITTED = next(
    (
        f
        for f in (
            sys.argv[1] if len(sys.argv) > 1 else "",
            os.path.join(HERE, "VARKA-361-planted-carry.txt"),
        )
        if f and os.path.exists(f)
    ),
    None,
)
ok(COMMITTED is not None, "the committed witness file is found")
record = open(COMMITTED).read().split("Script:")[0]
C_WRONG = [(int(a), int(b)) for a, b in re.findall(r"first \((-?\d+), (-?\d+)\)", record)]
C_RIGHT = [
    (int(a), int(b)) for a, b in re.findall(r"planted order at \((-?\d+), (-?\d+)\): right", record)
]
ok(len(C_WRONG) == 2 and len(C_RIGHT) == 4, "two wrong pairs and four right ones are committed")
ok(sorted((x < 0) + (y < 0) for x, y in C_WRONG) == [1, 2], "one of each negative sign class")
for x, y in C_WRONG:
    ok(
        signed_value(*network(x & M64, y & M64, planted=True)) != x * y,
        "a committed witness fails under the planted order",
    )
    ok(signed_value(*network(x & M64, y & M64)) == x * y, "and passes under the real order")
for x, y in C_RIGHT:
    ok(
        signed_value(*network(x & M64, y & M64, planted=True)) == x * y,
        "a pair the committed file calls right is right under the planted order",
    )

# ---- 4. the constant limbs C2 folds: zero, and exactly 0xFFFFFFFF ------------------------------
for xv in EDGES + RANDOM[:500]:
    x = xv & M64
    xl, xh = x & M32, x >> 32
    # a limb of exactly 0xFFFFFFFF: limb * 0xFFFFFFFF = (limb << 32) - limb, no multiply
    ok(mul(xl, M32) == sub((xl << 32) & M64, xl), "all-ones limb as a shift and a subtraction")
    ok(mul(xh, M32) == sub((xh << 32) & M64, xh), "all-ones limb, high")
    # a zero high limb of the constant: the one-limb form equals the two-limb form
    for c in (0, 1, 7, 10**9, M32):
        ok(network(x, c, one_limb=True) == network(x, c), "zero high limb drops p2 and p3")
    # a zero low limb of the constant (c = ch * 2^32): p0 = p1 = 0
    for ch in (1, 5, M32 >> 1):
        c = ch << 32
        lo = (mul(xl, ch) << 32) & M64
        ok(lo == network(x, c)[0], "zero low limb: lo is (xl * ch) << 32")


# ---- 5. the type rule ---------------------------------------------------------------------------
def adjust(p, s):
    if p <= 38:
        return p, s
    return 38, max(38 - (p - s), min(s, 6))


def bounded(p, s):
    return min(p, 38), min(s, 38)


def product_type(p1, s1, p2, s2, loss):
    p, s = p1 + p2 + 1, s1 + s2
    return adjust(p, s) if loss else bounded(p, s)


forms = {}
# an operand: (precision, scale, bound of |value|, long-valued)
OPERANDS = [(p, s, 10**p - 1, True) for p in range(1, 19) for s in range(0, p + 1)]
OPERANDS.append((20, 0, 1 << 63, True))  # a BIGINT under coercion's cast
for loss in (True, False):
    for p1, s1, b1, _ in OPERANDS:
        for p2, s2, b2, _ in OPERANDS:
            pr, sr = product_type(p1, s1, p2, s2, loss)
            if pr <= 18:
                form = "LONG"
            elif sr == s1 + s2:
                form = "WIDENING"
                # the check is dead: the exact product has at most pr digits
                ok(b1 * b2 <= 10**pr - 1 and b1 * b2 < 1 << 127, f"dead check {p1},{s1} {p2},{s2}")
            else:
                form = "CUT"
                ok(
                    loss and 20 in (p1, p2) and 18 in (p1, p2) and s1 + s2 > 6,
                    "only BIGINT * DECIMAL(18, s > 6) under precision loss is cut",
                )
            forms[(loss, form)] = forms.get((loss, form), 0) + 1
ok(product_type(15, 2, 15, 2, True) == (31, 4), "q6's type")
ok(product_type(20, 0, 18, 4, True) == (38, 4), "l * x18 keeps its scale")
ok(product_type(20, 0, 18, 7, True) == (38, 6), "l * DECIMAL(18, 7) is cut by one digit")
ok(product_type(20, 0, 20, 0, True) == (38, 0), "two BIGINTs")
ok(product_type(20, 0, 18, 7, False) == (38, 7), "l * DECIMAL(18, 7) keeps its scale without loss")
ok(product_type(10, 2, 9, 2, True) == (20, 4), "the arithmetic chain's product")
ok(product_type(15, 2, 16, 2, True) == (32, 4), "x15 * (1 - y15)")
print("forms (allowPrecisionLoss, form) -> operand pairs:", dict(sorted(forms.items())))


# ---- 6. the heights -----------------------------------------------------------------------------
def h(*kids):
    return 1 + max(kids)


def h_widemul(x, y, word, one_limb, mulvl=False):
    xl, xh, yl = h(x, 0), h(x, 0), h(y, 0)
    p0, p1 = h(xl, yl), h(xh, yl)
    yneg = h(y, h(x, 0))
    t = h(p1, h(p0, 0))
    if word == "LOW" and mulvl:
        return h(x, y)
    if one_limb:
        return h(h(t, 0), h(p0, 0)) if word == "LOW" else h(h(t, 0), yneg)
    yh = h(y, 0)
    p2, p3 = h(xl, yh), h(xh, yh)
    corr = h(yneg, h(x, h(y, 0)))
    u = h(p2, h(t, 0))
    if word == "LOW":
        return h(h(u, 0), h(p0, 0))
    return h(h(h(p3, h(t, 0)), corr), h(u, 0))


def h_less(xlo, xhi, ylo, yhi):
    return h(h(xhi, yhi), h(h(xhi, yhi), h(xlo, ylo)))


plo, phi = h_widemul(0, 0, "LOW", False), h_widemul(0, 0, "HIGH", False)
print("height", h(plo, phi), " x15 * y15 stored (InterleaveDecimal root)")
print("height", h_less(plo, phi, 0, 0), " x15 * y15 < z15 (filter)")
one_minus = 1  # 1 - y15 on the long lane
print(
    "height",
    h(h_widemul(0, one_minus, "LOW", False), h_widemul(0, one_minus, "HIGH", False)),
    " x15 * (1 - y15) stored",
)
s9 = 1  # x9 + y9 on the long lane
clo, chi = h_widemul(s9, 0, "LOW", False), h_widemul(s9, 0, "HIGH", False)
# then minus x9 * 10^2 sign-extended: widePair over (clo, chi) and (1, 2)
lo = h(clo, 1)
hi = h(h(chi, 2), h(h(clo, 1)))
print("height", h(lo, hi), " (x9 + y9) * z9 - x9 stored, the arithmetic chain")
print("planted wrong / drawn:", {k: (wrong[k], total[k]) for k in wrong})
print("pinned witnesses: one negative", W1, "two negative", W2, "constant Long.MAX_VALUE x", W3)
print("committed witnesses, wrong under the plant:", C_WRONG, "right under it:", C_RIGHT)
print(f"OK: {checks} checks, 0 failures")
