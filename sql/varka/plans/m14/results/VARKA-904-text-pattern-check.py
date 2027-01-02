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
"""The arithmetic of VARKA-904 to VARKA-907, in whole numbers cut to 64 bits.

Reading by a pattern: the pattern is compiled to constants, and one calculation runs them for every
pattern. Writing: a date, a timestamp and a time by CAST, and any pattern by the same constants the
other way round, with the short names of months and days. Then the column: lengths to offsets over
nulls, and rows that overwrite each other. Each part is compared with a slow calculation by strings.
Patterns, texts and values are drawn with a fixed seed.

    python3 VARKA-904-text-pattern-check.py [patterns, 2000]
"""

import random
import re
import sys
from datetime import date

M = (1 << 64) - 1
ONES = 0x0101010101010101
HIGH = 0x80 * ONES
PAIRS = 0x00FF00FF00FF00FF
DAY_MICROS = 86400000000
EPOCH = 719528  # the days from 0000-01-01 to 1970-01-01
MONTHS = 0xBABABBABAB430  # four bits a month: days over 28; 4 is February, 8 a month after it

# letter and count: the number, the first byte, and the bytes among the digits. Number 0 holds
# yyyyMMdd, number 1 HHmmss and two bytes of 0, number 2 two bytes of 0 and the fraction. Number 3
# is for writing alone: the short names of the month and of the day.
FIELDS = {"uuuu": (0, 0, 4), "MM": (0, 4, 2), "dd": (0, 6, 2)}
FIELDS |= {"HH": (1, 0, 2), "mm": (1, 2, 2), "ss": (1, 4, 2)}
FIELDS |= {"S" * n: (2, 2, n) for n in range(1, 7)}
FIELDS |= {"MMM": (3, 0, 3), "E": (3, 3, 3)}
MONTH_NAMES = b"JanFebMarAprMayJunJulAugSepOctNovDec"
DAY_NAMES = b"MonTueWedThuFriSatSun"
DEFAULTS = [b"19700101", b"000000\0\0", b"\0\x00000000", bytes(8)]


def tokens(pattern):
    """The runs of one letter, and the text between them without its quotes."""
    for quoted, run, _, other in re.findall(r"'([^']*)'|(([a-zA-Z])\3*)|(.)", pattern, re.S):
        yield run, quoted + other


def word(text):
    return int.from_bytes(text, "little")


def words(text, count):
    return [word(text[8 * i : 8 * i + 8]) for i in range(count)]


def window(w, at):
    """Eight bytes of the words w from byte 'at' on, which may be before the first or the last."""
    k, b = at >> 3, 8 * (at & 7)
    low = w[k] if 0 <= k < len(w) else 0
    high = w[k + 1] if 0 <= k + 1 < len(w) else 0
    return (low >> b | high << 1 << 63 - b) & M


# --- VARKA-904: a pattern becomes constants ------------------------------------------------------


class Pattern:
    """What of() of the library makes of a pattern: lengths, words and moves."""

    def __init__(self, text):
        self.text, literal, place, self.fields = text, [], 0, []
        for run, other in tokens(text):
            if run:
                number, first, size = FIELDS[run]
                self.fields.append((number, first, size, place))
                literal.append((b"0" if number < 3 else b"\0") * size)
            else:
                literal.append(other.encode())
            place += len(literal[-1])
        self.length = place
        self.count = -(-place // 8)
        text = b"".join(literal)
        self.literal = words(text, self.count)
        room = bytearray(b"\x7f" * 8 * self.count)
        for _, _, size, at in self.fields:
            room[at : at + size] = b"\x76" * size
        self.room = words(room, self.count)
        # fields that move by the same distance into the same number are one move
        moves = {}
        fill = [bytearray(d) for d in DEFAULTS]
        for number, first, size, at in self.fields:
            key = (number, at - first)
            moves[key] = moves.get(key, 0) | ((1 << 8 * size) - 1) << 8 * first
            fill[number][first : first + size] = bytes(size)
        self.moves = [(n, d, mask) for (n, d), mask in moves.items()]
        # a field the text has not got is a constant, and so are the digits after a short fraction
        self.fill = [word(bytes(c & 15 for c in f)) for f in fill]

    def read(self, w, length):
        """Micros of the local time, or None for a text that is reported."""
        if length != self.length:
            return None
        odd = 0
        x = []
        for a, p, r in zip(w, self.literal, self.room):
            x.append(a ^ p)
            odd |= x[-1] | x[-1] + r
        digits = list(self.fill)
        for number, distance, mask in self.moves:
            digits[number] |= window(x, distance) & mask
        if odd & HIGH:
            return None
        return number_of(digits)

    def write(self, digits):
        """The words of the text, from the digits of the three numbers."""
        out = list(self.literal)
        for number, distance, mask in self.moves:
            for k in range(self.count):
                out[k] |= window([digits[number] & mask], 8 * k - distance)
        return out


def number_of(digits):
    """The arithmetic after the moves, which no longer knows the pattern."""
    n = [(10 * d + (d >> 8)) & PAIRS for d in digits]
    century, low, month, day = (n[0] >> 16 * i & 0xFF for i in range(4))
    hour, minute, second = (n[1] >> 16 * i & 0xFF for i in range(3))
    year = 100 * century + low
    leap = ((low | century & (low - 1 & M) >> 62) & 3) - 1 >> 63 & 1
    bits = MONTHS >> 4 * month
    if not 1 <= month <= 12 or hour > 23 or minute > 59 or second > 59:
        return None
    if day < 1 or day > 28 + (bits & 3) + (bits >> 2 & leap):
        return None
    before = 365 * year + (year + 3) // 4 - (year + 99) // 100 + (year + 399) // 400
    before += (489 * month - 480 >> 4) - ((1 if leap else 2) if month > 2 else 0)
    f = (100 * n[2] + (n[2] >> 16)) & 0x0000FFFF0000FFFF
    micros = (10000 * f + (f >> 32)) & 0xFFFFFFFF
    return (
        (before + day - 1 - EPOCH) * DAY_MICROS
        + ((hour * 60 + minute) * 60 + second) * 1000000
        + micros
    )


# --- VARKA-905 to 907: a value becomes digits ----------------------------------------------------


def civil(day):
    """Year, month and day, which the library has; year 0 by a shift of 400 years."""
    shift = day + EPOCH < 366
    d = date.fromordinal(day + EPOCH - 365 + (146097 if shift else 0))
    return d.year - (400 if shift else 0), d.month, d.day


def split(n):
    """Four numbers below 100, 16 bits apart, to two digits each, the first digit first."""
    tens = ((n << 6) + (n << 5) + (n << 3) - n) >> 10 & 0x000F000F000F000F
    return tens | n - 10 * tens << 8


def digits_of(local):
    """The three numbers of a local time in micros, or None outside the years 0 to 9999."""
    day, rest = divmod(local, DAY_MICROS)
    if not -EPOCH <= day < 2932897:
        return None
    y, m, d = civil(day)
    s, f = divmod(rest, 1000000)
    century = y * 5243 >> 19
    top = f * 671089 >> 26  # f / 100
    first = top * 5243 >> 19
    pairs = [
        century | y - 100 * century << 16 | m << 32 | d << 48,
        s // 3600 | s // 60 % 60 << 16 | s % 60 << 32,
        first << 16 | top - 100 * first << 32 | f - 100 * top << 48,
    ]
    names = MONTH_NAMES[3 * m - 3 : 3 * m] + DAY_NAMES[3 * ((day + 3) % 7) :][:3]
    return [split(p) for p in pairs] + [word(names)]


def kept(fraction):
    """The bytes of '.ffffff' that stay when the zeros at the end are cut: 0, or 2 to 7."""
    s = fraction
    for shift in (8, 16, 32):  # every byte before the last digit that is not 0 becomes not 0
        s |= s >> shift
    c = (s + 0x7F * ONES & HIGH) >> 7
    for shift in (32, 16, 8):
        c += c >> shift
    c &= 0xFF  # the fraction is in bytes 2 to 7, so one digit gives 3
    return c - 1 if c else 0


def kept_plain(fraction):
    """The same for one text, by the count of leading zero bits."""
    c = 8 - (64 - fraction.bit_length() >> 3)
    return c - 1 if c else 0


DATE = Pattern("uuuu-MM-dd")
STAMP = Pattern("uuuu-MM-dd HH:mm:ss.SSSSSS")
TIME = Pattern("HH:mm:ss.SSSSSS")


def cast(pattern, digits, base):
    """Words and length of a CAST to text; bytes after the end are 0, as a key needs them."""
    out = pattern.write(digits)
    length = base + (kept(digits[2]) if pattern is not DATE else 0)
    for k in range(len(out)):
        b = min(max(length - 8 * k, 0), 8)
        out[k] &= (1 << 8 * b) - 1
    return out, length


# --- The oracles, by strings ---------------------------------------------------------------------


def want_parts(local):
    day, rest = divmod(local, DAY_MICROS)
    y, m, d = civil(day)
    s, f = divmod(rest, 1000000)
    name = date(y + 400 if y == 0 else y, m, d).strftime("%b%a")
    return {
        "name": name,
        "u": "%04d" % y,
        "M": "%02d" % m,
        "d": "%02d" % d,
        "H": "%02d" % (s // 3600),
    } | {
        "m": "%02d" % (s // 60 % 60),
        "s": "%02d" % (s % 60),
        "S": "%06d" % f,
    }


def want_write(pattern, local):
    parts, out = want_parts(local), ""
    for run, other in tokens(pattern.text):
        if run in ("MMM", "E"):
            out += parts["name"][:3] if run == "MMM" else parts["name"][3:]
        else:
            out += parts[run[0]][: len(run)] if run else other
    return out.encode()


def want_read(pattern, text):
    """The local time of a text with every digit in its place, or None."""
    expression, seen = b"", []
    for run, other in tokens(pattern.text):
        expression += b"([0-9]{%d})" % len(run) if run else re.escape(other.encode())
        seen += [run[0]] if run else []
    m = re.fullmatch(expression, text, re.S)
    if not m:
        return None
    v = {"u": 1970, "M": 1, "d": 1, "H": 0, "m": 0, "s": 0, "S": 0}
    for letter, group in zip(seen, m.groups()):
        v[letter] = int(group.ljust(6, b"0")) if letter == "S" else int(group)
    try:
        shift = v["u"] == 0
        day = date(v["u"] + (400 if shift else 0), v["M"], v["d"]).toordinal() + 365 - EPOCH
        day -= 146097 if shift else 0
    except ValueError:
        return None
    if v["H"] > 23 or v["m"] > 59 or v["s"] > 59:
        return None
    return day * DAY_MICROS + (v["H"] * 3600 + v["m"] * 60 + v["s"]) * 1000000 + v["S"]


# --- The column ----------------------------------------------------------------------------------


def column(texts, slack=32):
    """Words and lengths to offsets and bytes: each row stores whole words, the next overwrites."""
    offsets, at = [0], 0
    for t in texts:
        at += 0 if t is None else t[1]
        offsets.append(at)
    out = bytearray(b"\xee" * (at + slack))
    for i, t in enumerate(texts):
        if t is None:
            continue
        data, length = t
        if isinstance(data, bytes):  # Spark's own text, copied as long as it is
            out[offsets[i] : offsets[i] + length] = data
        else:
            for k, w in enumerate(data):
                out[offsets[i] + 8 * k : offsets[i] + 8 * k + 8] = w.to_bytes(8, "little")
    assert len(out) == at + slack, "a store left the buffer"
    return offsets, bytes(out[:at])


# --- The runs ------------------------------------------------------------------------------------


def a_pattern(r, names=()):
    """Fields in any order, each once, with separators or none; at most 64 bytes."""
    fields = [f for f in ("uuuu", "MM", "dd", "HH", "mm", "ss") if r.random() < 0.75]
    fields += names
    r.shuffle(fields)
    out = ""
    for name in fields:
        between = r.choice(("", "", "-", "/", ".", ":", " ", "'T'", "' at '", ","))
        out += (between or "-" * out.endswith(name[0])) + name  # MM and MMM are not one field
    if r.random() < 0.3:
        out += r.choice((".", ",")) + "S" * r.randrange(1, 7)
    return (out or "uuuu") + r.choice(("", "", "'Z'", " "))


def a_local(r):
    day = r.choice((r.randrange(-EPOCH, 2932897), r.randrange(19000, 21000)))
    f = r.choice((0, r.randrange(1000000), r.randrange(1000) * 1000, r.randrange(10) * 100000))
    return day * DAY_MICROS + r.randrange(86400) * 1000000 + f


def changed(r, text):
    for _ in range(r.choice((0, 0, 1, 2))):
        i = r.randrange(len(text) + 1)
        b = bytes([r.choice((r.randrange(256), *b"0123456789-/:. TZ\0"))])
        text = text[:i] + b * r.choice((0, 1, 1, 1)) + text[i + r.choice((0, 1, 1, 1)) :]
    return text + b"0" * 256 if r.random() < 0.02 else text


EDGES = {4: (b"00", b"02", b"02", b"04", b"12", b"13"), 6: (b"00", b"28", b"29", b"30", b"31")}


def report(name, count, accepted, wrong):
    print(f"{name:31} {count:7} accepted {accepted:7} differences {wrong}")
    return wrong


def main():
    patterns = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
    r = random.Random(904)
    fixed = ["uuuuMMdd", "dd/MM/uuuu", "MM/dd/uuuu", "uuuu-MM", "uuuu-MM-dd HH:mm:ss", "HHmm"]
    fixed += ["uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'", "dd", "SSS", "uuuuMMdd'T'HHmmss"]
    drawn = [Pattern(p) for p in fixed + [a_pattern(r) for _ in range(patterns)]]
    bad = taken = moves = 0
    for p in drawn:
        assert p.length <= 64
        moves = max(moves, len(p.moves))
        for _ in range(100):
            t = changed(r, want_write(p, a_local(r)))
            if r.random() < 0.2:  # the ends of a month, where the calendar is hard
                for number, first, size, at in p.fields:
                    if number == 0 and first:
                        t = t[:at] + r.choice(EDGES[first]) + t[at + size :]
            if r.random() < 0.3:  # digits that no field may have
                t = re.sub(rb"[0-9]", lambda _: b"%d" % r.randrange(10), t, count=r.randrange(1, 9))
            a = p.read(words(t[: 8 * p.count].ljust(8 * p.count, b"\0"), p.count), len(t))
            b = want_read(p, t)
            taken += b is not None
            bad += a != b
    total = report("read by pattern", 100 * len(drawn), taken, bad)
    bad = 0
    for p in drawn:
        for _ in range(50):
            v = a_local(r)
            w = p.write(digits_of(v))
            bad += b"".join(x.to_bytes(8, "little") for x in w)[: p.length] != want_write(p, v)
    total += report("write by pattern", 50 * len(drawn), 50 * len(drawn), bad)
    bad = 0
    for _ in range(patterns):
        p = Pattern(a_pattern(r, r.choice((("MMM",), ("E",), ("MMM", "E")))))
        for _ in range(50):
            v = a_local(r)
            w = p.write(digits_of(v))
            bad += b"".join(x.to_bytes(8, "little") for x in w)[: p.length] != want_write(p, v)
    total += report("write with names", 50 * patterns, 50 * patterns, bad)
    casts = ((DATE, 10, "uuuu-MM-dd"), (STAMP, 19, "uuuu-MM-dd HH:mm:ss.SSSSSS"))
    casts += ((TIME, 8, "HH:mm:ss.SSSSSS"),)
    for p, base, name in casts:
        bad = 0
        n = 50 * patterns
        for i in range(0, n, 50):
            texts, want = [], []
            for _ in range(50):
                v = a_local(r)
                kind = r.randrange(20)
                if kind == 0:
                    texts.append(None)
                    want.append(b"")
                elif kind == 1:  # an odd value: its text is Spark's, of any length
                    odd = bytes(r.choice(b"+-0123456789: ") for _ in range(r.randrange(1, 300)))
                    texts.append((odd, len(odd)))
                    want.append(odd)
                else:
                    texts.append(cast(p, digits_of(v), base))
                    full = want_write(p, v)
                    want.append(full.rstrip(b"0").rstrip(b".") if p is not DATE else full)
                    if p is not DATE and v % 1000000 == 0:
                        want[-1] = full[:base]
                    last = b"".join(x.to_bytes(8, "little") for x in texts[-1][0])
                    bad += last != want[-1].ljust(len(last), b"\0")
            offsets, data = column(texts)
            bad += data != b"".join(want)
            bad += [offsets[k + 1] - offsets[k] for k in range(50)] != [len(x) for x in want]
        total += report("cast " + name, n, n, bad)
    print(f"patterns {len(drawn)}, at most {moves} moves in one")
    assert digits_of(-EPOCH * DAY_MICROS - 1) is None and digits_of(2932897 * DAY_MICROS) is None
    assert all(x // 100 == x * 5243 >> 19 for x in range(10000))
    assert all(x // 100 == x * 671089 >> 26 for x in range(1000000))
    assert all(
        split(x * 0x0001000100010001) == (x // 10 | x % 10 << 8) * 0x0001000100010001
        for x in range(100)
    )
    for f in range(1000000):
        cut = ("%06d" % f).rstrip("0")
        want = len(cut) + 1 if cut else 0
        w = digits_of(f)[2]
        assert kept(w) == want == kept_plain(w), f
    print("length of a fraction, both forms: 1000000 fractions, differences 0")
    sys.exit(total != 0)


if __name__ == "__main__":
    main()
