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
"""The arithmetic of VARKA-900 to VARKA-903, in whole numbers cut to 64 bits.

Each part writes one plan's calculation over the words of a text and compares it with Python's own
datetime, int, Decimal or exactly rounded float. Texts are drawn with a fixed seed, and half of them
then get one or two bytes changed. A line gives the part, the texts, those accepted and the
differences. A difference is a value that is not Python's, a text that the plan's list has and the
calculation refuses, or one that it takes and the list has not.

    python3 VARKA-900-number-text-check.py [texts a part, 200000]
"""

import random
import re
import struct
import sys
from datetime import datetime, timedelta
from decimal import ROUND_HALF_UP, Decimal, getcontext
from fractions import Fraction

getcontext().prec = 60
M = (1 << 64) - 1
ONES = 0x0101010101010101
HIGH = 0x80 * ONES
ZEROS = 0x30 * ONES


def words(text, count):
    return [int.from_bytes(text[8 * i : 8 * i + 8].ljust(8, b"\0"), "little") for i in range(count)]


def word(text):
    return int.from_bytes(text, "little")


def below(k):
    """The bytes before byte k of a word, as a mask; k is 0 to 8."""
    return (1 << 8 * k) - 1


def over(x, room):
    """A high bit where a byte of x is over its greatest value, 127 - room."""
    return (x | (x + room)) & HIGH


def eight(x):
    """The number of eight digits, the first in the lowest byte."""
    x = (10 * x + (x >> 8)) & 0x00FF00FF00FF00FF
    x = (100 * x + (x >> 16)) & 0x0000FFFF0000FFFF
    return (10000 * x + (x >> 32)) & 0xFFFFFFFF


# --- VARKA-900: the clock and the fraction --------------------------------------------------------


def clock(w):
    x = w ^ word(b"00:00:00")
    odd = over(x, 0x76767F76767F7676)
    n = (10 * x + (x >> 8)) & 0x00FF0000FF0000FF
    h, m, s = n & 0xFF, n >> 24 & 0xFF, n >> 48
    return None if odd or h > 23 or m > 59 or s > 59 else h * 3600 + m * 60 + s


def fraction(w, k):
    """Micros of the k bytes '.ffffff' in w, k being 0 or 2 to 7, filled up with zeros."""
    if k > 7 or k < 0 or k == 1:
        return None
    x = ((w & below(k)) | (word(b".0000000") & ~below(k) & M)) ^ word(b".0000000")
    if over(x, 0x7676767676767600 | 0x7F):
        return None
    return eight(x << 8 & M)


def time_of(text):
    w = words(text, 2)
    c, f = clock(w[0]), fraction(w[1], len(text) - 8)
    return None if c is None or f is None else c * 1000000 + f


def before_utc(w, length):
    """The length without a Z or a +00:00 at the end; w has the words of the text."""
    tail = (w[2] >> 24 | w[3] << 40) & M  # the bytes 19 to 26
    if 20 <= length <= 27 and tail >> 8 * (length - 20) & 0xFF == 0x5A:
        return length - 1
    if 25 <= length <= 32:
        b = 8 * (length - 25)
        six = (tail >> b | w[3] >> 24 << 1 << 63 - b) & M
        if six & below(6) == word(b"+00:00"):
            return length - 6
    return length


def stretch(text):
    """VARKA-899, its trial: the two words and the length of yyyy-MM-dd, a 0 put where one lacks."""
    w, n = words(text, 2), len(text)
    if n in (8, 9) and w[0] >> 48 & 0xFF == 0x2D:  # a month of one digit
        w = [
            w[0] & below(5) | 0x30 << 40 | (w[0] >> 40 & 0xFF) << 48 | 0x2D << 56,
            (w[0] >> 56 | w[1] << 8) & M,
        ]
        n += 1
    if n == 9:  # a day of one digit
        w[1] = 0x30 | (w[1] & 0xFF) << 8
        n += 1
    return w, n


def short_date(text):
    w, n = stretch(text)
    t = b"".join(x.to_bytes(8, "little") for x in w)
    return t[:10] if n == 10 and re.fullmatch(rb"[0-9]{4}-[0-9]{2}-[0-9]{2}", t[:10]) else None


def want_short_date(text):
    m = re.fullmatch(rb"([0-9]{4})-([0-9]{1,2})-([0-9]{1,2})", text)
    return b"%s-%s-%s" % (m[1], m[2].rjust(2, b"0"), m[3].rjust(2, b"0")) if m else None


def datetime_of(text, three=False):
    """The value and whether a Z or a +00:00 stood there; 'three': the form for 24 bytes at most."""
    w = words(text, 4)
    if three:
        assert len(text) <= 24 and w[3] == 0
    length = before_utc(w, len(text))
    c = clock((w[1] >> 24 | w[2] << 40) & M)
    f = fraction((w[2] >> 24 | (0 if three else w[3] << 40)) & M, length - 19)
    if c is None or f is None or (w[1] >> 16 & 0xFF) not in (0x20, 0x54):
        return None
    try:  # the date is row 899's, which VARKA-899-date-text-sweep.py checks
        t = text[:10]
        if not re.fullmatch(rb"\d{4}-\d\d-\d\d", t) or t[:4] == b"0000":
            return None
        day = datetime.strptime(t.decode(), "%Y-%m-%d").toordinal() - 719163
    except ValueError:
        return None
    return day * 86400000000 + c * 1000000 + f, length != len(text)


def both_forms(text):
    """Four words, and three where they are enough, which must agree."""
    v = datetime_of(text)
    assert len(text) > 24 or datetime_of(text, True) == v, text
    return v


def want_time(text):
    m = re.fullmatch(rb"(\d\d):(\d\d):(\d\d)(?:\.(\d{1,6}))?", text)
    if not m or int(m[1]) > 23 or int(m[2]) > 59 or int(m[3]) > 59:
        return None
    micros = int((m[4] or b"").ljust(6, b"0"))
    return (int(m[1]) * 3600 + int(m[2]) * 60 + int(m[3])) * 1000000 + micros


def want_datetime(text):
    zulu = text[-1:] == b"Z" or text[-6:] == b"+00:00"
    if zulu:
        text = text[:-1] if text[-1:] == b"Z" else text[:-6]
    if len(text) < 19 or text[10:11] not in (b" ", b"T"):
        return None
    c = want_time(text[11:])
    try:
        if c is None or not re.fullmatch(rb"\d{4}-\d\d-\d\d", text[:10]):
            return None
        d = datetime(int(text[:4]), int(text[5:7]), int(text[8:10]))
    except ValueError:
        return None
    return (d - datetime(1970, 1, 1)) // timedelta(microseconds=1) + c, zulu


# --- VARKA-901 to 903: sign, point, digits --------------------------------------------------------


def digits(text, point):
    """(negative, digits as a number, digits after the point), or None for a text not taken."""
    n = len(text)
    if n == 0 or n > 24:
        return None
    w = words(text, 3)
    first = w[0] & 0xFF
    signed = first in (0x2B, 0x2D)
    if signed:  # the sign becomes one more zero in front
        w[0] ^= first ^ 0x30
    scale = 0
    if point:
        found = False
        low = []
        for x in w:
            y = x ^ 0x2E * ONES
            hit = ~(((y & ~HIGH & M) + 0x7F * ONES) | y) & HIGH
            low.append(0 if found else (((hit & -hit) >> 7) - 1) & M)
            found = found or hit != 0
        if found:
            scale = n - 1 - sum(b.bit_count() for b in low) // 8
            after = [(w[i] >> 8 | (w[i + 1] << 56 if i < 2 else 0)) & M for i in range(3)]
            w = [(w[i] & low[i]) | (after[i] & ~low[i] & M) for i in range(3)]
            n -= 1
    if n - signed < 1:
        return None
    for i in range(3):
        k = min(max(n - 8 * i, 0), 8)
        if over((w[i] & below(k) | ZEROS & ~below(k)) ^ ZEROS, 0x76 * ONES):
            return None
        w[i] = (w[i] & 0x0F * ONES) & below(k)
    t = 24 - n  # the last digit goes to the last byte of the third word
    while t >= 8:
        w = [0, w[0], w[1]]
        t -= 8
    b = 8 * t
    w = [
        w[0] << b & M,
        (w[1] << b | w[0] >> 1 >> 63 - b) & M,
        (w[2] << b | w[1] >> 1 >> 63 - b) & M,
    ]
    h = eight(w[0])
    if h >= 100:  # the value has more than 18 digits; zeros in front are not counted
        return None
    return first == 0x2D, (h * 10**8 + eight(w[1])) * 10**8 + eight(w[2]), scale


def integer_of(text):
    d = digits(text, False)
    return None if d is None else -d[1] if d[0] else d[1]


def want_integer(text):
    m = len(text) <= 24 and re.fullmatch(rb"[+-]?0*[0-9]{1,18}", text)
    return int(text) if m else None


NUMBER = re.compile(rb"[+-]?([0-9]*)(?:\.([0-9]*))?")


def want_number(text):
    m = NUMBER.fullmatch(text)
    if not m or len(text) > 24:
        return None
    d = m[1] + (m[2] or b"")
    return m if d and int(d) < 10**18 else None


def decimal_of(text, p, s):
    d = digits(text, True)
    if d is None:
        return None
    k = d[2] - s
    if k > 0:  # half up by one division of doubles, cut to a whole number
        c = d[1] + 5 * 10 ** (k - 1)
        if c >= 1 << 53:
            return None
        v = int(float(c) / float(10**k))
        if v >= 10**p:
            return None
        return -v if d[0] else v
    if d[1] >= 10 ** (p - s + d[2]):
        return None
    v = d[1] * 10 ** (s - d[2])
    assert v < 10**18
    return -v if d[0] else v


def want_decimal(text, p, s):
    m = want_number(text)
    if not m:
        return None
    k = len(m[2] or b"") - s
    if k > 0 and int(m[1] + m[2]) + 5 * 10 ** (k - 1) >= 1 << 53:
        return None
    v = int(Decimal(text.decode()).quantize(Decimal(1).scaleb(-s), ROUND_HALF_UP).scaleb(s))
    return v if abs(v) < 10**p else None


def a_rounded(r, s):
    """A decimal with digits after the scale, often at the middle or one unit beside it."""
    k = r.randrange(1, 17 - s if s < 15 else 3)
    half = r.choice((5 * 10 ** (k - 1), 5 * 10 ** (k - 1), r.randrange(10**k)))
    half = max(half + r.choice((-1, 0, 0, 1)), 0) % 10**k
    t = str(r.randrange(10 ** r.randrange(1, 12)) * 10**k + half).rjust(s + k + 1, "0")
    return (r.choice(("", "-")) + t[: -s - k] + "." + t[-s - k :]).encode()


def a_short_date(r):
    return b"%04d-%d-%d" % (r.randrange(10000), r.randrange(1, 13), r.randrange(1, 32))


# --- VARKA-903: rounding --------------------------------------------------------------------------


def bits(x):
    return struct.unpack("<Q", struct.pack("<d", x))[0]


def unbits(b):
    return struct.unpack("<d", struct.pack("<Q", b))[0]


def narrow(x):
    """The bits of (float) x; Java gives infinity where Python raises."""
    try:
        return struct.unpack("<I", struct.pack("<f", x))[0]
    except OverflowError:
        counts["infinity"] += 1
        return 0x7F800000


TABLE = [None] + [-(-(1 << 127 + (5**s - 1).bit_length()) // 5**s) for s in range(1, 23)]
counts = {
    "second": 0,
    "tie": 0,
    "sticky": 0,
    "long": 0,
    "zeros": 0,
    "up": 0,
    "up tie": 0,
    "infinity": 0,
}


def exact(d, s, odd):
    """RN(d / 10^s), or that value rounded to odd, for 0 < d < 10^18 and 1 <= s <= 22."""
    lz = 64 - d.bit_length()
    w = d << lz
    hi_t, lo_t = TABLE[s] >> 64, TABLE[s] & M
    z = w * hi_t
    if z >> 64 & 0x1FF == 0x1FF:
        counts["second"] += 1
        z += w * lo_t >> 64
    hi, lo = z >> 64, z & M
    b = hi >> 63
    m = hi >> b + 9
    p = (217706 * -s >> 16) + 63 - lz + b
    left = hi & (1 << b + 9) - 1
    if odd:
        m = m >> 1 | (1 if m & 1 or lo > 1 or left else 0)
        counts["sticky"] += lo > 1 or left != 0
    else:
        if lo <= 1 and m & 3 == 1 and s <= 4 and left == 0:
            counts["tie"] += 1
            m -= 1
        m = m + (m & 1) >> 1
        if m == 1 << 53:
            m, p = m >> 1, p + 1
    return unbits(m & (1 << 52) - 1 | p + 1023 << 52)


def exact_up(d, p, odd):
    """RN(d * 10^p), or that value to odd, for 1 <= p <= 22: 5^p fits a word, so nothing is lost."""
    counts["up"] += 1
    five = 5**p
    lz, lf = 64 - d.bit_length(), 64 - five.bit_length()
    z = (d << lz) * (five << lf)
    hi, lo = z >> 64, z & M
    b = hi >> 63
    m = hi >> b + 9  # 54 bits, the last one below the double's
    rest = hi & (1 << b + 9) - 1 | lo
    e = p - lz - lf + 64 + b + 9
    if odd:
        m = m >> 1 | (1 if m & 1 or rest else 0)
    else:
        if rest == 0 and m & 3 == 1:
            counts["up tie"] += 1
            m -= 1
        m = m + (m & 1) >> 1
        if m == 1 << 53:
            m, e = m >> 1, e + 1
    return unbits(m & (1 << 52) - 1 | e + 1 + 52 + 1023 << 52)


def product(d, p, odd):
    """RN(d * 10^p), or to odd, for d <= 2^53 and p <= 22: one product of two exact doubles."""
    q = float(d) * float(10**p)
    if odd and d:
        r = d * 10**p - int(q)  # fma(d, 10^p, -q), which is exact
        if r != 0 and bits(q) & 1 == 0:
            q = unbits(bits(q) + (1 if r > 0 else -1))
    return q


def split(text):
    """903d: the length before an e or E, and the exponent; None where that part is not taken."""
    n = len(text)
    if n > 24:
        return None
    w = words(text, 3)
    at, found = 0, False
    for x in w:
        y = (x | 0x20 * ONES) ^ 0x65 * ONES
        hit = ~(((y & ~HIGH & M) + 0x7F * ONES) | y) & HIGH
        if not found:
            at += ((((hit & -hit) >> 7) - 1) & M).bit_count() // 8
        found = found or hit != 0
    if not found:
        return n, 0
    k, b = at + 1 >> 3, 8 * (at + 1 & 7)  # the bytes behind it, which may lie in two words
    low, high = (w[k] if k < 3 else 0), (w[k + 1] if k < 2 else 0)
    tail = (low >> b | high << 1 << 63 - b) & M
    c = tail & 0xFF
    signed = c in (0x2B, 0x2D)
    tail = tail >> 8 if signed else tail
    count = n - at - 1 - signed
    if count not in (1, 2):
        return None
    tail = tail & 0xFFFF if count == 2 else (tail & 0xFF) << 8 | 0x30
    if over(tail ^ 0x3030, 0x7676):
        return None
    e = (tail & 0x0F) * 10 + (tail >> 8 & 0x0F)
    return at, -e if c == 0x2D else e


def quotient(d, s, odd):
    """The same for d <= 2^53: one division, and for 'odd' the sign of the remainder."""
    q = float(d) / float(10**s)
    if odd and d:
        r = Fraction(d) - Fraction(q) * 10**s  # fma(-q, 10^s, d), which is exact
        if r != 0 and bits(q) & 1 == 0:
            q = unbits(bits(q) + (1 if r > 0 else -1))
    return q


def round32(x):
    """The bits of a positive fraction rounded once to a float."""
    e = x.numerator.bit_length() - x.denominator.bit_length()
    e -= Fraction(2) ** e > x
    unit = Fraction(2) ** (e - 23)
    return narrow(float(round(x / unit) * unit))  # round() takes the even one of two


def long_to(d, size):
    """A long over 2^53 as the CPU converts it: to 'size' bits, the even one in the middle."""
    counts["long"] += 1
    drop = d.bit_length() - size
    m, rest, half = d >> drop, d & (1 << drop) - 1, 1 << drop - 1
    return float(m + (rest > half or rest == half and m & 1) << drop)


def floating_of(text, single, exponent=False):
    """The steps of VARKA-903 3.1, and with 'exponent' those of its part d."""
    cut = split(text) if exponent else (len(text), 0)
    t = digits(text[: cut[0]], True) if cut else None
    if t is None:
        return None
    neg, d, s = t
    p = cut[1] - s
    if not -22 <= p <= 22:
        return None
    counts["zeros"] += s > 18
    if d <= 1 << 53:
        v = quotient(d, -p, single) if p <= 0 else product(d, p, single)
    elif p == 0:
        v = long_to(d, 24 if single else 53)
    else:
        v = exact(d, -p, single) if p < 0 else exact_up(d, p, single)
    return narrow(v) | neg << 31 if single else bits(v) | neg << 63


def want_floating(text, single, exponent=False):
    m = re.fullmatch(rb"(.*?)(?:[eE]([+-]?[0-9]{1,2}))?", text, re.S) if exponent else None
    body, e = (m[1], int(m[2] or 0)) if m else (text, 0)
    n = want_number(body) if len(text) <= 24 else None
    if not n or abs(e - len(n[2] or b"")) > 22:
        return None
    neg = text[:1] == b"-"
    if not single:
        return bits(float(text))
    x = abs(Fraction(Decimal(text.decode())))
    return (round32(x) if x else 0) | neg << 31


# --- VARKA-901: booleans --------------------------------------------------------------------------

WORDS = {b"t": 1, b"true": 1, b"y": 1, b"yes": 1, b"f": 0, b"false": 0, b"n": 0, b"no": 0}
# A load fills up with zero bytes, and the 'or' makes blanks of them.
KEYS = {(words(t, 1)[0] | 0x20 * ONES) & below(7) | len(t) << 56: v for t, v in WORDS.items()}
LOWER = bytes(c + 32 if 65 <= c <= 90 else c for c in range(256))


def boolean_of(text):
    raw = words(text, 1)[0]
    if raw in (0x30, 0x31) and len(text) == 1:  # before the letters are folded
        return raw == 0x31
    if len(text) > 5:  # the next line keeps only the low byte of the length
        return None
    return KEYS.get((words(text, 1)[0] | 0x20 * ONES) & below(7) | len(text) << 56 & M)


def booleans():
    """Every text of 1 and 2 bytes, and each word with one byte changed or put in."""
    texts = [bytes([a]) for a in range(256)]
    texts += [bytes([a, b]) for a in range(256) for b in range(256)]
    for t in (*WORDS, b"1", b"0"):
        for i in range(len(t) + 1):
            for c in range(256):
                texts += [t[:i] + bytes([c]) + t[i + 1 :], t[:i] + bytes([c]) + t[i:]]
        for n in range(257, 262):
            texts += [t.ljust(8, fill) + b"x" * (n - 8) for fill in (b" ", b"\0")]
    want = {**WORDS, b"1": 1, b"0": 0}
    wrong = sum(boolean_of(t) != want.get(t.translate(LOWER)) for t in texts)
    taken = sum(boolean_of(t) is not None for t in texts)
    print(f"{'boolean':28} texts {len(texts)} accepted {taken} differences {wrong}")
    return wrong


# --- Texts ----------------------------------------------------------------------------------------


def changed(r, text):
    for _ in range(r.choice((0, 0, 1, 2))):
        i = r.randrange(len(text) + 1)
        b = bytes([r.choice((r.randrange(256), *b"0123456789.-+: TZe\0"))])
        cut = r.choice((0, 1, 1))
        text = text[:i] + b * r.choice((0, 1, 1)) + text[i + cut :]
    return text


def a_time(r):
    t = "%02d:%02d:%02d" % (r.randrange(25), r.randrange(61), r.randrange(61))
    k = r.randrange(8)
    return (t + ("." + "".join(r.choice("0123456789") for _ in range(k)) if k else "")).encode()


def a_datetime(r):
    d = "%04d-%02d-%02d" % (r.choice((r.randrange(10000), 2024)), r.randrange(1, 13), 0)
    d = d[:8] + "%02d" % r.choice((r.randrange(1, 29), r.randrange(32)))
    return d.encode() + r.choice((b" ", b"T")) + a_time(r) + r.choice((b"", b"", b"Z", b"+00:00"))


def a_number(r, point=True):
    n = r.randrange(0, 21)
    t = "".join(r.choice("0123456789") for _ in range(n))
    if point and r.random() < 0.8:
        i = r.randrange(n + 1)
        t = t[:i] + "." + t[i:]
    return (r.choice(("", "", "-", "+")) + t).encode()


def zeros_in_front(r):
    """As Spark writes DECIMAL(18,18) and small doubles: up to 24 bytes, few of them counting."""
    n = r.randrange(1, 20)
    t = str(r.randrange(10 ** (n - 1), 10**n)).rjust(r.randrange(n, 25), "0")
    i = r.choice((0, 1, 1, 1, r.randrange(len(t) + 1)))
    return (r.choice(("", "", "-")) + t[:i] + "." * r.choice((0, 1, 1, 1)) + t[i:]).encode()


def with_exponent(r):
    """A double as Java writes it, a tie of a product, or any number with an exponent."""
    kind = r.randrange(5)
    if kind == 0:
        x = repr(r.random() * 10.0 ** r.randrange(-12, 30))
        d = Decimal(x)
        t = str(d.as_tuple().digits[0]) + "." + ("".join(map(str, d.as_tuple().digits[1:])) or "0")
        return f"{r.choice(('', '-'))}{t}E{d.adjusted()}".encode()
    if kind == 1:  # the middle of two doubles or floats, or one beside it, as u * 10^p
        size = r.choice((24, 53))
        p = r.randrange(1, 5)
        m = (2 * r.randrange(1 << size - 1, 1 << size) + 1) << r.randrange(0, 40)
        five = 5**p
        if m % five:
            m *= five
        u = m // five >> p if m % (1 << p) == 0 else m // five
        u += r.choice((0, 0, -1, 1))
        return f"{u}e{p}".encode()
    if kind == 2:  # a number times a power, as near to the middle of two as it gets
        size, top = r.choice(((24, 53), (53, 59)))
        p = r.randrange(1, 23)
        m = 2 * r.randrange(1 << size - 1, 1 << size) + 1
        j = (10**p << top).bit_length() - size - 2
        return f"{((m << j) + 10**p // 2) // 10**p + r.choice((0, 0, 1))}e{p}".encode()
    mark = r.choice("eE") + r.choice(("", "+", "-")) + str(r.randrange(r.choice((10, 25, 101))))
    return r.choice((a_number, zeros_in_front))(r) + mark.encode()


def near_float_tie(r):
    """A decimal beside the middle of two floats, with 18 digits."""
    s = r.randrange(0, 18)
    if s == 0:  # a whole number over 2^53, one beside the middle or on it
        e = r.randrange(30, 36)
        return str((2 * r.randrange(1 << 23, 1 << 24) + 1 << e - 1) + r.randrange(-1, 2)).encode()
    x = Fraction((2 * r.randrange(1 << 23, 1 << 24) + 1), 1 << 25) * 2 ** r.randrange(0, 40)
    d = int(x * 10**s) + r.randrange(-1, 2)
    t = str(abs(d)).rjust(s + 1, "0")[-18:].rjust(s + 1, "0")
    return (t[:-s] + "." + t[-s:]).encode()


def double_tie(r):
    """Exactly the middle of two doubles, or one unit beside it, where 18 digits can say it."""
    s = r.randrange(0, 3)
    d = (2 * r.randrange(1 << 52, 1 << 53) + 1) * 5**s
    d += r.randrange(-1, 2)
    t = str(d)
    if s:
        t = t[:-s] + "." + t[-s:]
    return t.encode() if len(t) <= 19 else a_number(r)


def run(name, count, draw, got, want):
    r = random.Random(900)
    taken = wrong = 0
    for i in range(count):
        t = changed(r, draw(r))
        if i % 50 == 0:  # a length whose low byte is that of a good one
            t += b"0" * 256
        a, b = got(t), want(t)
        taken += b is not None
        if a != b:
            wrong += 1
            if wrong <= 3:
                print("  ", name, t, a, b)
    print(f"{name:28} texts {count} accepted {taken} differences {wrong}")
    return wrong


def main():
    n = int(sys.argv[1]) if len(sys.argv) > 1 else 200000
    bad = run("time", n, a_time, time_of, want_time)
    # datetime() has no year 0, which VARKA-899-date-text-sweep.py has
    bad += run("date with time", n, a_datetime, both_forms, want_datetime)
    bad += run("date, one or two digits", n, a_short_date, short_date, want_short_date)
    bad += booleans()
    bad += run("integer", n, lambda r: a_number(r, False), integer_of, want_integer)
    bad += run("integer, zeros in front", n // 2, zeros_in_front, integer_of, want_integer)
    for p, s in ((18, 18), (18, 0), (12, 2), (18, 9)):
        bad += run(
            f"decimal({p},{s})",
            n // 2,
            a_number,
            lambda t, p=p, s=s: decimal_of(t, p, s),
            lambda t, p=p, s=s: want_decimal(t, p, s),
        )
    for p, s in ((18, 18), (18, 2)):
        bad += run(
            f"decimal({p},{s}), zeros",
            n // 2,
            zeros_in_front,
            lambda t, p=p, s=s: decimal_of(t, p, s),
            lambda t, p=p, s=s: want_decimal(t, p, s),
        )
    for p, s in ((18, 0), (12, 2), (4, 2), (18, 9)):
        bad += run(
            f"rounded to ({p},{s})",
            n // 2,
            lambda r, s=s: a_rounded(r, s),
            lambda t, p=p, s=s: decimal_of(t, p, s),
            lambda t, p=p, s=s: want_decimal(t, p, s),
        )
    for single in (False, True):
        for draw in (a_number, double_tie, near_float_tie, zeros_in_front):
            bad += run(
                ("float" if single else "double") + ", " + draw.__name__,
                n // 2,
                draw,
                lambda t, f=single: floating_of(t, f),
                lambda t, f=single: want_floating(t, f),
            )
        bad += run(
            ("float" if single else "double") + ", with_exponent",
            n // 2,
            with_exponent,
            lambda t, f=single: floating_of(t, f, True),
            lambda t, f=single: want_floating(t, f, True),
        )
    print("exact arm:", counts)
    assert all(counts.values())
    assert decimal_of(b"-0.123456789012345678", 18, 18) == -123456789012345678
    assert integer_of(b"000000999999999999999999") == 10**18 - 1
    assert integer_of(b"000001000000000000000000") is None
    by_name = b"0.0032714205467505586 7317770170789331.0 1234567890123456.50 9007199254740991.9"
    by_name = (by_name + b" 16777215.9 16777217 16777219").split()
    for t in by_name:
        for single in (False, True):
            assert floating_of(t, single) == want_floating(t, single) is not None
    print("right by name:", *(t.decode() for t in by_name))
    assert floating_of(b"1.00000005960464478", True) == 0x3F800001
    assert floating_of(b"576460786663161857", True) == narrow(float(2**59 + 2**36))
    assert decimal_of(b"18", 18, 18) is None
    assert decimal_of(b"1.50", 4, 1) == 15 and decimal_of(b"1.005", 10, 2) == 101
    assert decimal_of(b"99.995", 4, 2) is None and decimal_of(b"-0.005", 4, 2) == -1
    sys.exit(bad != 0)


if __name__ == "__main__":
    main()
