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
"""Which rule for passing rows through stays near the better of the two pure ways (VARKA-819 3.6)?

  python3 -I verify_819_pass_rule.py > results/VARKA-819-pass-rule.txt   # 30 s on 16 cores

Cost of a partition, in units of one partial row behind the shuffle: r for each row that goes
through the table, 1 for each partial row given out. All through the table: A = sum of r + G, G the
distinct keys. All passed: B = N. A rule's factor is its cost over min(A, B); under 1 it beats both,
which a mix may do when the keys change on the way. "0.25 to 0.75" is an r that steps up when the
table holds 650,000 groups, for the cache it leaves. From 100,000 rows on, but for 130,001, one row
of the program stands for 100; the smaller sizes are run row by row.

The rules. 0 is the plan of 27 December. a estimates the number of keys from the rows in the table
and passes while rows < keys * ratio, a million rows at most, with the ratio at
min(4.5, 1 / (1 - r)): a key must repeat at least 1 / (1 - r) times for the table to win. b passes
when the share of new groups in the last look is over 1 - r, until the rows have doubled. c has b's
test, and passes only while  rows passed <= s * (sum of r over all rows so far + groups held),  a
floor of what the table would have cost. "early" looks first at 10,000, 30,000 and 70,000 rows.
"rows known" passes only if an even draw over the partition's rows says that passing wins. "chosen"
is "c, s 0.5, early", the rule of 3.6; the program stops if a cell breaks a bound given there.
"Looks of 10,000, pass 100,000" looks that often and never passes more at once. Two orders come from
a search for bad cases: 10,050,000 rows of one key, 100,000 new keys, one key again to the end; and
80,000 rows at 5 a key, then 70,000 new keys.
"""

import collections
import itertools
import math
import multiprocessing
import random

R = tuple((x, x) for x in (0.1, 0.25, 0.5, 0.75, 1.0, 1.5))
R += ((0.1, 0.5), (0.25, 0.75), (0.5, 1.0))
SIZES = (10_001, 30_000, 50_000, 100_000, 130_001, 200_000, 2_000_000, 20_000_000)
PER_KEY = (1, 2, 5, 10, 100, 1000)
SEEDS = (1, 2, 3)
ORDERS = "random|sorted|runs of 10|cyclic|few, then many|many, then few|zipf|half on one key"
ORDERS = ORDERS.split("|")
LATE = (("one key, new, one key", 11_350_000), ("one key, new, one key", 13_650_000))
LATE += (("5 a key, then new", 150_000),)


def stream(order, n, k, seed):
    if order == "one key, new, one key":
        return [0] * 100_500 + list(range(1, 1001)) + [0] * (n - 101_500)
    if order == "5 a key, then new":
        return [i // 5 if i < 800 else i for i in range(n)]
    rnd = random.Random(f"{order} {n} {k} {seed}")
    d = max(1, n // k)
    if order == "random":
        if k == 1:
            a = list(range(n))
            rnd.shuffle(a)
            return a
        return [rnd.randrange(d) for _ in range(n)]
    if order == "sorted":
        return [i // k for i in range(n)]
    if order == "runs of 10":
        return [x for _ in range(n // 10) for x in [rnd.randrange(d)] * 10]
    if order == "cyclic":
        return [i % d for i in range(n)]
    many = [10 + (i if k == 1 else rnd.randrange(d)) for i in range(n // 2)]
    few = [rnd.randrange(10) for _ in range(n // 2)]
    if order == "few, then many":
        return few + many
    if order == "many, then few":
        return many + few
    if order == "zipf":
        w = list(itertools.accumulate(1 / (i + 1) for i in range(d)))
        return rnd.choices(range(d), cum_weights=w, k=n)
    return [0 if rnd.random() < 0.5 else 1 + rnd.randrange(d) for _ in range(n)]


def run(
    s, r, scale, w=1, rule="c", share=1.0, keep=True, early=False, known=False, cap=None, grow=2
):
    """The cost, the partial rows, the groups held. The rule works with r * w."""
    CHECK, STEP = 100_000 // scale, 650_000 // scale
    n = len(s)
    t = looked = out = passed = start = 0
    table = set()
    cost = floor = 0.0
    step = CHECK // 10 if early else CHECK
    while t < n:
        e = min(n, t + step)
        before = len(table)
        step = min(CHECK, grow * step)
        table.update(s[t:e])
        m = e - t
        looked += m
        new = (len(table) - before) / m
        t = e
        cost += r[len(table) > STEP] * m
        x = r[len(table) > STEP] * w
        floor += x * m
        if t == n:
            break
        if rule == "0":
            go = n if t < 1.4 * len(table) else 0
        elif rule[0] == "a":
            limit = min(4.5, 1 / max(1 - x, 1e-9))
            go = min(t, 10 * CHECK) if t < keys_of(t - start, len(table)) * limit else 0
        elif new <= 1 - x:
            go = 0
        elif rule == "b":
            go = t
        elif share * x >= 1:
            go = n
        else:
            go = (share * (floor + len(table)) - passed) / (1 - share * x)
        if go and known:
            d = keys_of(looked, len(table))
            rest = fresh = n - t
            if d < math.inf:
                fresh = d * (math.exp(-looked / d) - math.exp(-(looked + rest) / d))
            if x * rest + fresh <= rest:
                go = 0
        go = max(0, min(int(go), n - t, int((cap or n) * CHECK)))
        if go:
            if not keep:
                out += len(table)
                table = set()
                start = t + go
            passed += go
            t += go
            floor += x * go
    return cost + out + len(table) + passed, out + len(table) + passed, len(table)


def keys_of(n, g):
    if g >= n:
        return math.inf
    lo, hi = 1e-9, 1e4
    for _ in range(50):
        x = (lo + hi) / 2
        if -math.expm1(-x) / x > g / n:
            lo = x
        else:
            hi = x
    return n / lo


CHOSEN = "c, s 0.5, early"
HELD, LOST = "(groups chosen holds, a row in)", "(chosen loses, in units of cost)"
RULES = {
    "0: rows a group so far": dict(rule="0", keep=False),
    "a: keys, ratio capped": dict(rule="a", keep=False),
    "b: window, table emptied": dict(rule="b", keep=False),
    "b: window, table kept": dict(rule="b"),
    "c, s 0.5, table emptied": dict(share=0.5, keep=False),
    "c, s 0.25, early": dict(share=0.25, early=True),
    "c, s 0.5, look at 100,000": dict(share=0.5),
    "c, s 0.5, early": dict(share=0.5, early=True),
    "c, s 1, early": dict(early=True),
    "c, s 2, early": dict(share=2.0, early=True),
    "chosen, rows known": dict(share=0.5, early=True, known=True),
    "c, s 1, early, rows known": dict(early=True, known=True),
    "chosen, r taken x 0.5": dict(share=0.5, early=True, w=0.5),
    "chosen, r taken x 2": dict(share=0.5, early=True, w=2),
    "looks of 10,000, pass 100,000": dict(share=0.5, early=True, grow=1, cap=1),
    "the same, r taken x 0.5": dict(share=0.5, early=True, grow=1, cap=1, w=0.5),
    "the same, r taken x 2": dict(share=0.5, early=True, grow=1, cap=1, w=2),
}


def cell(c):
    order, n, k, seed = c
    scale = 1 if n < 100_000 or n % 100 else 100  # the larger ones a hundred times smaller
    n //= scale
    s = stream(order, n, k, seed)
    keys, held_small = list(dict.fromkeys(s)), 650_000 // scale
    small = s.index(keys[held_small]) if len(keys) > held_small else n
    rows = []
    for r in R:
        a, b = r[0] * small + r[1] * (n - small) + len(keys), n
        best = min(a, b)
        f = {"all through the table": a / best, "all passed": b / best}
        out = 0
        for q, how in RULES.items():
            v, o, h = run(s, r, scale, **how)
            f[q] = v / best
            if q == CHOSEN:
                out, held = o / n, h / n
        # The two bounds of 3.6; the second has a window of the table and a pass between two looks.
        x, cost = max(r), f[CHOSEN] * best
        assert cost <= 1.5 * a + 1, (c, r)
        if r[0] == r[1]:
            window = min(n, 100_000 // scale)
            assert cost <= n * (1.005 + x * (1 - x / 2) / 1.5) + x * window + 1, (c, r)
        f |= {HELD: held, LOST: (cost - best) * scale}
        rows.append((c, r, f, out))
    return rows


def rn(r):
    return f"{r[0]}" if r[0] == r[1] else f"{r[0]} to {r[1]}"


def show(c):
    return f"{c[0]}, {c[1]:,} rows, {c[2]} rows a key"


if __name__ == "__main__":
    cells = [(o, n, 1, 1) for o, n in LATE]
    cells += itertools.product(ORDERS, SIZES, PER_KEY, SEEDS)
    with multiprocessing.Pool() as p:
        res = [x for rows in p.imap(cell, cells, 4) for x in rows]
    names = list(res[0][2])
    print("VARKA-819 admission check: the cost of each rule for passing rows through, over the")
    print("better of the two pure ways. Written by verify_819_pass_rule.py, which explains it.\n")
    print(f"{len(res)} cells: {len(cells)} sets of rows, {len(R)} costs r.")

    def table(title, heads, pick):
        print(f"\n{title}\n\n{'rule':32}" + "".join(f"{h:>13}" for h in heads))
        for q in names:
            w = [max((f[q] for c, r, f, _ in res if pick(h, c, r)), default=0) for h in heads]
            print(f"{q:32}" + "".join(f"{x:13.2f}" for x in w))

    table(
        "Worst factor by r, 2 and 20 million rows",
        [rn(r) for r in R],
        lambda h, c, r: rn(r) == h and c[1] >= 2_000_000,
    )
    table(
        "Worst factor by size in rows, every r; the last three are the two orders of the search",
        [f"{n:,}" for n in SIZES + tuple(n for _, n in LATE)],
        lambda h, c, r: f"{c[1]:,}" == h,
    )
    table(
        "As many keys as rows (sorted), 20 million rows: what stays when the first look is paid",
        [rn(r) for r in R],
        lambda h, c, r: rn(r) == h and c[:3] == ("sorted", 20_000_000, 1),
    )
    print("\nThe five worst cells of each rule, each by its worst seed\n")
    for q in names:
        d = collections.defaultdict(float)
        for c, r, f, _ in res:
            d[c[:3], r] = max(d[c[:3], r], f[q])
        print(q)
        for (c, r), v in sorted(d.items(), key=lambda x: -x[1])[:5]:
            print(f"  {v:6.2f}  r {rn(r):<12} {show(c)}")
    print(f'\nEvery cell, by its worst seed: all through the table / all passed / "{CHOSEN}"\n')
    print(f"{'order':15} {'rows':>10} {'a key':>5}" + "".join(f"{rn(r):>16}" for r in R))
    for o, n, k in itertools.product(ORDERS, SIZES, PER_KEY):
        line = f"{o:15} {n:10,} {k:5}"
        for r in R:
            g = [f for c, x, f, _ in res if c[:3] == (o, n, k) and x == r]
            three = [max(f[m] for f in g) for m in (names[0], names[1], CHOSEN)]
            line += "/".join(f"{x:.2f}" for x in three).rjust(16)
        print(line)
    print(
        '\nPartial rows out as a share of the rows in, 20 million rows, "'
        + CHOSEN
        + '": least and greatest of the seeds\n'
    )
    wide = 0
    print(f"{'order':15} {'a key':>5}" + "".join(f"{rn(r):>14}" for r in R[:4]))
    for o, k in itertools.product(ORDERS, PER_KEY):
        line = f"{o:15} {k:5}"
        for r in R[:4]:
            g = [u for c, x, _, u in res if c[:3] == (o, 20_000_000, k) and x == r]
            line += f"{min(g):.3f} {max(g):.3f}".rjust(14)
            wide = max(wide, max(g) - min(g))
        print(line)
    print(f"\nThe widest spread over the seeds: {wide:.3f}")
