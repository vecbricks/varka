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
"""The arithmetic of VARKA-908, in whole numbers cut to 64 bits: to_number by constants of a format.

The oracle is ToNumberParser.parse of Spark, written again here step by step for formats without PR.
The calculation must take exactly the texts of the plan's list and give Spark's number for each.
Formats and texts are drawn with a fixed seed. A format with a sign at both ends is declined; for it
the oracle alone is asked, whether it negates once for each minus.

    python3 VARKA-908-to-number-check.py [formats, 2000]
"""

import random
import re
import sys

M = (1 << 64) - 1
HIGH = 0x8080808080808080


def words(text, count):
    return [int.from_bytes(text[8 * i : 8 * i + 8].ljust(8, b"\0"), "little") for i in range(count)]


def eight(x):
    """The number of eight digits, the first in the lowest byte."""
    x = (10 * x + (x >> 8)) & 0x00FF00FF00FF00FF
    x = (100 * x + (x >> 16)) & 0x0000FFFF0000FFFF
    return (10000 * x + (x >> 32)) & 0xFFFFFFFF


def window(w, at):
    """Eight bytes of the words w from byte 'at' on, which may be before the first or the last."""
    k, b = at >> 3, 8 * (at & 7)
    low = w[k] if 0 <= k < len(w) else 0
    high = w[k + 1] if 0 <= k + 1 < len(w) else 0
    return (low >> b | high << 1 << 63 - b) & M


# --- Spark ---------------------------------------------------------------------------------------


def tokens(pattern):
    """The tokens; digits with the count, and whether all of them must be there."""
    out, point = [], False
    for t in re.findall(r"[09]+|MI|.", pattern):
        if t[0] in "09":
            out.append(("digits", len(t), t[0] == "0" and not point))
        else:
            out.append(({"D": ".", "G": ","}.get(t, t), 0, False))
            point = point or t in ".D"
    return out


def spark(pattern, text):
    """What ToNumberParser.parse gives: the unscaled number, or None where nothing matches."""
    groups = []  # digits and commas that stand together are one token, read from the right
    for t in tokens(pattern):
        if t[0] in ("digits", ","):
            if not groups or groups[-1][0] != "group":
                groups.append(("group", []))
            if t[0] == "digits":
                groups[-1][1].insert(0, t[1:])
        else:
            groups.append(t)
    names = [g[0] for g in groups]
    behind = groups[names.index(".") :] if "." in names else []
    scale = sum(size for g in behind if g[0] == "group" for size, _ in g[1])
    at, point, negative, before, after = 0, False, False, "", ""
    for g in groups:
        c = text[at] if at < len(text) else None
        if g[0] == "group":
            sizes, n = [], 0
            while at < len(text):
                c = text[at]
                if c.isdigit():
                    n += 1
                    if point:
                        after += c
                    else:
                        before += c
                elif c == ",":
                    sizes.insert(0, n)
                    n = 0
                elif not c.isspace():
                    sizes.insert(0, n)
                    break
                at += 1
            if at == len(text):
                sizes.insert(0, n)
            if len(sizes) > len(g[1]):
                return None
            for i, (most, all_of_them) in enumerate(g[1]):
                n = sizes[i] if i < len(sizes) else 0
                if n > most or all_of_them and n != most:
                    return None
        elif g[0] == "." and c == ".":
            point = True
            at += 1
        elif g[0] == "$" and c is not None:
            if c != "$":
                return None
            at += 1
        elif g[0] in ("S", "MI") and (c == "-" or c == "+" and g[0] == "S"):
            negative = negative != (c == "-")
            at += 1
    if at < len(text) or not before + after:
        return None
    v = int(before + after.ljust(scale, "0"))
    return -v if negative else v


# --- VARKA-908: a format becomes constants --------------------------------------------------------


class Declined(Exception):
    pass


class Format:
    def __init__(self, pattern):
        t = tokens(pattern)
        self.lead = t[0][0] if t[0][0] in ("S", "MI") else None
        self.trail = t[-1][0] if t[-1][0] in ("S", "MI") else None
        if self.lead and self.trail:
            raise Declined("a sign at both ends")
        names = [x[0] for x in t]
        self.dollar = "$" in names
        whole = t[: names.index(".")] if "." in names else t
        whole = [x[1:] for x in whole if x[0] == "digits"]
        self.scale = sum(x[1] for x in t[names.index(".") :]) if "." in names else 0
        self.whole = whole
        # the body from the right: digits after the point, the point, the groups
        body = "0" * self.scale + "." * (self.scale > 0)
        lengths = set() if whole else {self.scale + 1}
        for i, (size, exact) in enumerate(reversed(whole)):
            body += "," * (i > 0)
            left = whole[: len(whole) - 1 - i]
            if not any(x[1] for x in left):  # the text may begin in this group
                lengths |= {len(body) + n for n in range(size if exact else 1, size + 1)}
            body += "0" * size
        body = body[::-1]
        self.count = -(-(len(body) + 2) // 8)
        assert self.count <= 4
        self.valid = sum(1 << n for n in lengths)  # a bit for each length that a body may have
        laid = body.rjust(8 * self.count, "0").encode()
        self.literal = words(laid, self.count)
        self.room = words(bytes(0x76 if c == 0x30 else 0x7F for c in laid), self.count)
        # the digits go to the end of 24 bytes; those that go as far are one move
        self.moves = {}
        to = 24
        for at in range(8 * self.count - 1, 8 * self.count - 1 - len(body), -1):
            if laid[at] == 0x30:
                to -= 1
                key = (to >> 3, at - to)
                self.moves[key] = self.moves.get(key, 0) | 0xFF << 8 * (to & 7)

    def read(self, text):
        n, top = len(text), 8 * self.count
        w = words(text, self.count)
        sign = {None: (), "S": (0x2B, 0x2D), "MI": (0x2D,)}
        first = w[0] & 0xFF
        lead = first in sign[self.lead]
        last = window(w, n - 1) & 0xFF if 0 < n <= top else 0
        trail = last in sign[self.trail]
        body = n - lead - trail - self.dollar
        if n > top or body < 0 or not self.valid >> body & 1:
            return None
        odd = self.dollar and w[0] >> 8 * lead & 0xFF != 0x24
        t = top - (n - trail)  # the body ends with the last word
        w = [window(w, 8 * k - t) for k in range(self.count)]
        number = [0, 0, 0]
        x = []
        for k in range(self.count):
            before = min(max(top - body - 8 * k, 0), 8)
            mask = ~((1 << 8 * before) - 1) & M
            x.append((w[k] ^ self.literal[k]) & mask)
            odd |= (x[k] | x[k] + self.room[k]) & HIGH != 0
        for (k, distance), mask in self.moves.items():
            number[k] |= window(x, 8 * k + distance) & mask
        if odd:
            return None
        v = (eight(number[0]) * 10**8 + eight(number[1])) * 10**8 + eight(number[2])
        return -v if 0x2D in (first * lead, last * trail) else v


def listed(pattern, f):
    """The plan's list: all groups but the first whole, the point and all digits after it."""
    whole = []
    for i in range(len(f.whole)):
        if any(x[1] for x in f.whole[:i]):
            break
        size, exact = f.whole[i]
        head = "[0-9]{%d}" % size if exact else "[0-9]{1,%d}" % size
        whole.append(head + "".join(",[0-9]{%d}" % x[0] for x in f.whole[i + 1 :]))
    sign = {None: "", "S": "[+-]?", "MI": "-?"}
    return re.compile(
        sign[f.lead]
        + r"\$" * f.dollar
        + "(?:%s)" % "|".join(whole)
        + (r"\.[0-9]{%d}" % f.scale if f.scale else "")
        + sign[f.trail]
    )


SIGNS = ("%s", "%s", "%s", "S%s", "S%s", "%sS", "%sS", "MI%s", "MI%s", "%sMI", "%sMI")
SIGNS += ("MI%sS", "S%sMI")


def a_group(r, size):
    if r.random() < 0.2:
        return "".join(r.choice("09") for _ in range(size))
    return r.choice("9990") * size


def a_format(r):
    """At most 18 digits; a sign at one end, at none or at both; some points with nothing behind."""
    while True:
        scale = r.choice((0, 0, 1, 2, 2, 2, 4, 9))
        left = r.randrange(0 if scale else 1, 19 - scale)
        sizes = []
        while left:
            sizes.insert(0, min(left, r.choice((3, 3, 3, 3, 1, 2, 4, 18))))
            left -= sizes[0]
        out = r.choice(",G").join(a_group(r, n) for n in sizes)
        out = r.choice(("", "", "$")) + out
        if scale or r.random() < 0.1:
            out += r.choice(".D") + r.choice("90") * scale
        out = r.choice(SIGNS) % out
        if len(out) <= 30:
            return out


def a_text(r, pattern):
    """A number written by the format, its zeros in front often left out; then maybe changed."""
    t = re.sub("MI|S", lambda _: r.choice(("-", "+", "", "")), pattern)
    t = t.replace("D", ".").replace("G", ",")
    sign = re.match(r"[+-]?\$?", t)[0]
    rest = t[len(sign) :]
    rest = re.sub("[09]", lambda _: r.choice("0123456789"), rest)
    if r.random() < 0.6:
        rest = rest[r.randrange(len(rest)) :]
    t = sign + rest
    for _ in range(r.choice((0, 0, 1, 2))):
        i = r.randrange(len(t) + 1)
        c = r.choice(("", r.choice("0123456789,.$+- \0x")))
        t = t[:i] + c + t[i + r.choice((0, 1)) :]
    return t + "0" * 256 if r.random() < 0.02 else t


def negates_twice(r, pattern):
    """Whether spark() gives for a sign at each end what it gives for the middle, by both signs."""
    first, middle, last = re.fullmatch("(MI|S)(.*?)(MI|S)", pattern).groups()
    text = a_text(r, middle)
    plain = spark(middle, text)
    if not text or plain is None:
        return True
    a, b = (r.choice(("-", "", "+") if s == "S" else ("-", "")) for s in (first, last))
    return spark(pattern, a + text + b) == (-plain if (a == "-") != (b == "-") else plain)


def main():
    count = int(sys.argv[1]) if len(sys.argv) > 1 else 2000
    r = random.Random(908)
    fixed = [
        "999",
        "$9,999",
        "999,999.99",
        "000.00",
        "$99.99",
        "99,999.9S",
        "MI9,999",
        ".99",
        "0,999",
    ]
    fixed += ["9,099", "9,000", "S$999,999,999,999,999.999", "999999999999999999"]
    fixed += ["MI999S", "S999MI", "999.", "S999D", "$9000,099.90"]
    declined = 0
    taken = sparks = wrong = moves = 0
    drawn = fixed + [a_format(r) for _ in range(count)]
    for pattern in drawn:
        try:
            f = Format(pattern)
        except Declined:
            declined += 1
            if not all(negates_twice(r, pattern) for _ in range(200)):
                wrong += 1
                print("  ", pattern, "the copy of Spark does not negate twice")
            continue
        good = listed(pattern, f) if f.whole else None
        moves = max(moves, len(f.moves))
        for _ in range(200):
            t = a_text(r, pattern)
            want = spark(pattern, t)
            sparks += want is not None
            on_list = good.fullmatch(t) is not None if good else None
            got = f.read(t.encode())
            taken += got is not None
            bad = got is not None and got != want
            if good:
                bad |= on_list != (got is not None)
            if bad:
                wrong += 1
                if wrong < 4:
                    print("  ", pattern, repr(t), got, want, on_list)
    print(f"formats {len(drawn)}, declined {declined}, at most {moves} moves in one")
    texts = 200 * (len(drawn) - declined)
    print(f"texts {texts} taken {taken} good for Spark {sparks} differences {wrong}")
    assert spark("9,999", "1,25") == 125 and Format("9,999").read(b"1,25") is None
    assert spark("99.99", "1.5") == 150 and Format("99.99").read(b"1.5") is None
    assert Format("$9,999").read(b"$1,250") == 1250
    assert spark("MI999S", "-5-") == 5 and spark("S999MI", "+5-") == -5
    assert spark("999.", "5.") == 5 and Format("999.").read(b"5.") is None
    assert Format("999D").read(b"5") == 5
    sys.exit(wrong != 0)


if __name__ == "__main__":
    main()
