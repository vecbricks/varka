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

"""Write sql/varka/proofs/decimal_sum_chunk.smt2: how many rows a 64-bit lane adds unchecked.

  dev/varka_sum_chunk_proof.py          # rewrite the proof file
  dev/varka_sum_chunk_proof.py --check  # exit 1 if the committed file differs

Then run dev/varka_prove.sh --solver both decimal_sum_chunk.smt2. The checks are written from
the bounds of each type alone: no constant here comes from a kernel, since none reads them yet
(milestone 10, item 168).
"""

import os
import sys
import textwrap

MAX, MIN = 2**63 - 1, -(2**63)
LANES = (1, 2, 4, 8)
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
PROOFS = os.path.join(ROOT, "sql", "varka", "proofs")
PATH = os.path.join(PROOFS, "decimal_sum_chunk.smt2")


def license_lines():
    """The comment block that opens a neighbouring proof file: its license."""
    lines = []
    with open(os.path.join(PROOFS, "decimal128.smt2")) as neighbour:
        for line in neighbour:
            if not line.startswith(";"):
                break
            lines.append(line)
    return "".join(lines)


HEADER = """
; How many rows a sum can add in a 64-bit lane with no overflow check (milestone 10, item 168).
; A spike: written by dev/varka_sum_chunk_proof.py, not rendered by VarkaProofFiles, and no
; kernel reads it yet.
;
; A chunk is a run of rows whose values are added with Java's wrapping long + and then moved to a
; wider total. A NULL row is a row of the chunk that adds nothing, whatever its slot holds:
; (ite valid v 0). For DECIMAL(p, s) with p <= 18 the unscaled value v has |v| <= B = 10^p - 1,
; and the largest chunk is N = floor((2^63 - 1) / B) rows.
;
; The induction. Before row 1 the sum is 0. The step: after k < N rows with |sum| <= k * B, one
; more row does not wrap and leaves |sum| <= (k + 1) * B <= N * B <= 2^63 - 1. So no partial sum
; of at most N rows wraps. B is a literal and k is unknown, so each check is linear.
;
; Lanes. L lanes hold k1..kL rows. "All lanes together": k1 + ... + kL <= N. Then the positive
; lane sums add to at most 2^63 - 1 and the negative ones to at least -2^63, so the final add of
; the lanes cannot wrap in any order. "Per lane": each ki <= N. Each lane is safe by the step,
; but the unchecked add of the lanes is not (the planted checks). Per lane the bound for that add
; is floor(N / L), and one row a lane more can wrap.
;
; INT values in a long have their own bounds, the negative end binding: 2^32 rows. BIGINT values
; have no useful bound: two rows can wrap.
;
; Run by dev/varka_prove.sh, which inserts java.smt2 after the set-logic line.

(set-logic QF_NIA)
"""

out = []


def check(label, want, decls, asserts):
    out.append('(echo "%s: expect %s")\n(push 1)\n' % (label, want))
    out.extend("(declare-const %s %s)\n" % d for d in decls)
    out.extend(
        textwrap.fill(
            "(assert %s)" % a,
            99,
            subsequent_indent="  ",
            break_long_words=False,
            break_on_hyphens=False,
        )
        + "\n"
        for a in asserts
    )
    out.append("(check-sat)\n(pop 1)\n\n")


def num(x):
    return str(x) if x >= 0 else "(- %d)" % -x


def times(k, c):
    return "(* %s %s)" % (k, num(c))


def step(who, lo, hi, rows_below, want, label):
    """One more row after k rows, the sum within [k*lo, k*hi]."""
    s2 = "(+ s (ite valid v 0))"
    check(
        "%s: %s" % (who, label),
        want,
        [("k", "Int"), ("s", "Int"), ("v", "Int"), ("valid", "Bool")],
        [
            "(and (<= 0 k) (< k %d))" % rows_below,
            "(and (<= %s s) (<= s %s))" % (times("k", lo), times("k", hi)),
            "(and (<= %s v) (<= v %s))" % (num(lo), num(hi)),
            "(not (and (= (jlong.add s (ite valid v 0)) %s) (<= %s %s) (<= %s %s)))"
            % (s2, times("(+ k 1)", lo), s2, s2, times("(+ k 1)", hi)),
        ],
    )


def one_more(who, lo, hi, n, end, label):
    v = hi if end > 0 else lo
    check(
        "%s: %s" % (who, label),
        "sat",
        [("s", "Int"), ("v", "Int")],
        [
            "(= s %s)" % num(n * v),
            "(jlong.in s)",
            "(= v %s)" % num(v),
            "(not (= (jlong.add s v) (+ s v)))",
        ],
    )


def lanes(n_lanes):
    return ["s%d" % i for i in range(1, n_lanes + 1)]


def folded(names):
    e = names[0]
    for x in names[1:]:
        e = "(jlong.add %s %s)" % (e, x)
    return e


def plus(terms):
    return terms[0] if len(terms) == 1 else "(+ %s)" % " ".join(terms)


def lane_decls(n):
    return [(s, "Int") for s in lanes(n)] + [("k%d" % i, "Int") for i in range(1, n + 1)]


def lane_ranges(n, lo, hi):
    return [
        "(and (<= 0 k%d) (<= %s s%d) (<= s%d %s))"
        % (i, times("k%d" % i, lo), i, i, times("k%d" % i, hi))
        for i in range(1, n + 1)
    ]


def final_bad(n):
    names = lanes(n)
    pos = plus(["(ite (> %s 0) %s 0)" % (s, s) for s in names])
    neg = plus(["(ite (< %s 0) %s 0)" % (s, s) for s in names])
    return "(not (and (<= %s jlong.MAX) (>= %s jlong.MIN) (= %s %s)))" % (
        pos,
        neg,
        folded(names),
        plus(names),
    )


def all_lanes(who, lo, hi, n, L):
    total = plus(["k%d" % i for i in range(1, L + 1)])
    check(
        "%s, %d lanes: %d rows in all, the lanes add exactly" % (who, L, n),
        "unsat",
        lane_decls(L),
        lane_ranges(L, lo, hi) + ["(<= %s %d)" % (total, n), final_bad(L)],
    )


def per_lane(who, lo, hi, n, L, rows, want, label):
    check(
        "%s, %d lanes: %s" % (who, L, label),
        want,
        lane_decls(L),
        lane_ranges(L, lo, hi)
        + ["(<= k%d %d)" % (i, rows) for i in range(1, L + 1)]
        + ["(jlong.in s%d)" % i for i in range(1, L + 1)]
        + [final_bad(L)],
    )


def bound(who, lo, hi, n):
    out.append("; %s: N = %d.\n\n" % (who, n))
    check(
        "%s: %d rows fit and %d do not" % (who, n, n + 1),
        "unsat",
        [],
        [
            "(not (and (<= %s jlong.MAX) (>= %s jlong.MIN)"
            " (or (> %s jlong.MAX) (< %s jlong.MIN))))"
            % (times(n, hi), times(n, lo), times(n + 1, hi), times(n + 1, lo))
        ],
    )
    step(who, lo, hi, n, "unsat", "no row of a chunk of %d wraps" % n)
    step(who, lo, hi, n + 1, "sat", "planted: %d rows, one too long" % (n + 1))


def lane_checks(who, lo, hi, n):
    for L in LANES:
        all_lanes(who, lo, hi, n, L)
    for L in LANES[1:]:
        per_lane(who, lo, hi, n, L, n, "sat", "planted: %d rows a lane, the lanes' add wraps" % n)
        per_lane(
            who, lo, hi, n, L, n // L, "unsat", "%d rows a lane, the lanes add exactly" % (n // L)
        )
        per_lane(
            who,
            lo,
            hi,
            n,
            L,
            n // L + 1,
            "sat",
            "%d rows a lane, the lanes' add can wrap" % (n // L + 1),
        )


def render():
    """The whole proof file as text."""
    del out[:]
    for p in range(1, 19):
        b = 10**p - 1
        n = MAX // b
        who = "p = %d" % p
        bound(who, -b, b, n)
        one_more(who, -b, b, n, 1, "a full chunk of the largest, and one more wraps")
        one_more(who, -b, b, n, -1, "a full chunk of the smallest, and one more wraps")
        lane_checks(who, -b, b, n)

    lo, hi = -(2**31), 2**31 - 1
    n = min(MIN // lo, MAX // hi)
    assert n == 2**32 and MAX // hi == 2**32 + 2
    bound("INT", lo, hi, n)
    one_more("INT", lo, hi, n, -1, "a full chunk of MIN_VALUE, and one more wraps")
    step("INT, non-negative", 0, hi, MAX // hi, "unsat", "%d rows do not wrap" % (MAX // hi))
    lane_checks("INT", lo, hi, n)

    out.append("; BIGINT: one row is the longest chunk.\n\n")
    step("BIGINT", MIN, MAX, 1, "unsat", "a chunk of 1 row does not wrap")
    step("BIGINT", MIN, MAX, 2, "sat", "a chunk of 2 rows can wrap")
    return license_lines() + HEADER + "\n" + "".join(out).rstrip() + "\n"


def main(argv):
    if "-h" in argv or "--help" in argv:
        print(__doc__)
        return 0
    if argv not in ([], ["--check"]):
        print(__doc__, file=sys.stderr)
        return 2
    text = render()
    if argv:
        with open(PATH) as committed:
            if committed.read() == text:
                return 0
        print("%s differs from what this script writes" % PATH, file=sys.stderr)
        return 1
    with open(PATH, "w") as f:
        f.write(text)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
