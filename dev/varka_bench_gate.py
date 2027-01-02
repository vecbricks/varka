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
# Assert the invariants a benchmark results file must satisfy, whatever its
# numbers are.
#
#   dev/varka_bench_gate.py sql/catalyst/benchmarks/VarkaEmitterParityBenchmark-jdk25-results.txt
#   dev/varka_bench_gate.py --history          # every committed revision of every gated file
#   dev/varka_bench_gate.py --selftest
#
# Why a gate and not a row. VARKA-77 was opened because a kernel collapsed from
# 273 to 8.8 M rows/s at 128-bit and the number was committed without anyone
# remarking on it. A band cannot catch that - the collapse is far outside any
# band, but so is ordinary noise in the file's loudest cases, and a reader who
# has learned to discount large moves discounts this one too. What separates it
# is not its size but that it broke something that must be true: the fused
# kernel became slower than the sixty-four separate passes it exists to beat.
#
# So each pair below says one arm must beat another, and every pair was DERIVED
# rather than asserted: it holds in every committed revision of both widths of
# its file, 43 to 47 observations each. The single exception is the pair that
# catches the collapse, which holds everywhere except `aef0b82260e` and the two
# regenerations committed while it was still broken.
#
# Tables with no must-beat direction are listed in UNGATED with the reason, and
# a table in neither list fails the run: a section added later must be a
# decision, not an omission.

import pathlib
import re
import subprocess
import sys


def _usage(code: int = 2) -> None:
    """Print this file's header comment, the way the shell tools answer --help."""
    lines = pathlib.Path(__file__).read_text().splitlines()
    for line in lines[16:]:
        if not line.startswith("#"):
            break
        print(line[2:] if line.startswith("# ") else line[1:])
    sys.exit(code)


if "-h" in sys.argv[1:] or "--help" in sys.argv[1:]:
    _usage(0)

ROW = re.compile(r"^(.*?)\s+(\d+)\s+(\d+)\s+(\d+)\s+([\d.]+)\s+([\d.]+)\s+([\d.]+)X\s*$")
HEADER = re.compile(r"^(.*?):\s+Best Time\(ms\)")

# (table, arm, reference): the arm must read a higher rate than the reference.
PARITY_PAIRS = [
    # An emitted loop at or above the hand-written kernel is this project's
    # standing parity gate (m4/PLAN.md section 5).
    ("date_add over 1000000 rows", "emitted loop, null-free", "hand-written kernel, null-free"),
    ("date_add over 1000000 rows", "emitted loop, mixed nulls", "hand-written kernel, mixed nulls"),
    ("datediff over 1000000 rows", "emitted loop, null-free", "hand-written kernel, null-free"),
    ("datediff over 1000000 rows", "emitted loop, mixed nulls", "hand-written kernel, mixed nulls"),
    # A fused chain against the same work as separate kernel passes.
    ("chain over 1000000 rows, mixed nulls", "fused, depth 1", "sequential kernels, depth 1"),
    ("chain over 1000000 rows, mixed nulls", "fused, depth 2", "sequential kernels, depth 2"),
    ("chain over 1000000 rows, mixed nulls", "fused, depth 4", "sequential kernels, depth 4"),
    ("chain over 1000000 rows, mixed nulls", "fused, depth 8", "sequential kernels, depth 8"),
    ("chain over 1000000 rows, mixed nulls", "fused, depth 16", "sequential kernels, depth 16"),
    ("two outputs over 1000000 rows, mixed nulls", "fused, CSE", "sequential kernels (9 passes)"),
    # The pair VARKA-77 exists for.
    ("4 outputs x depth 16 over 1000000 rows", "fused, 64 ops", "sequential kernels, 64 passes"),
    # The shipped lowering against the two reference lowerings.
    (
        "dayofweek over 1000000 rows",
        "magic multiply (shipped), null-free",
        "lanewise DIV, null-free",
    ),
    (
        "dayofweek over 1000000 rows",
        "magic multiply (shipped), null-free",
        "per-row LocalDate (the path Spark uses today)",
    ),
]

PARITY_UNGATED = {
    "depth-4 arms over 1000000 rows": "a blend against plain arithmetic; either may win",
    "20000000 rows in 4096-row chunks": "A/B arms and option variants; no must-beat direction",
    "two outputs over a shared chain, 1000000 rows, mixed nulls": "the VARKA-17 budget pair",
    "20000000 rows in chunks": "chunk-length variants of one shape",
    "20000000 rows, 20 calendar outputs over 5 dates": "shared against unshared epilogue",
    "one output over 1000000 rows, null-free": "the width ladder; every rung is a datum",
    # VARKA-88 step 4's A/B. Gating it would freeze the answer to the question the
    # table exists to ask: whether a machine's vector divider beats its 32-bit
    # multiplier is a property of the machine, and a host where the double form
    # wins is a finding rather than a regression.
    "constant division over 1000000 rows, null-free": (
        "the three lowerings VARKA-88 measures; which wins is the machine's answer"
    ),
    # The vector lowering does beat the scalar loop here, but by 1.28x at the wide
    # width, and this file's pairs are derived from 43 to 47 observations rather
    # than asserted from one. Revisit once there are revisions to derive from.
    "extract(YEAR FROM ym) over 1000000 rows, null-free": (
        "one observation and a thin margin; not yet a derived must-beat"
    ),
    # VARKA-313's A/B: the exact-status arm against the folded one. Which is faster is the
    # question the table asks (runner runs of 15 October 2026 differ by width), so neither
    # arm has a must-beat direction.
    "year(date_add(d, i + i)) under ANSI over 1000000 rows": (
        "the VARKA-313 A/B; which arm is faster is what it measures"
    ),
    # VARKA-826's A/B: the shipped remainder by 7 against the low product. The table decides the
    # default at each width, so neither arm has a must-beat direction.
    "week functions, 20000000 rows in 4096-row chunks": (
        "the VARKA-826 A/B; which arm is faster is what it measures"
    ),
}

# The fused session against the Janino session, for every shape where Varka wins
# in every committed revision. The row-consumer shapes are not here: they lose by
# construction, which is the debt register's own finding.
# Every shape's fused session against its Janino session, for the shapes where
# Varka wins in every committed revision of both widths. Names are written
# without the suffix every table in this file carries.
THRU = " over 2000000 Arrow-cached rows"

THROUGHPUT_WINS = [
    "date_add",
    "date_sub",
    "date_add, column offset (VARKA-56 control)",
    "date + CAST(i AS INTERVAL DAY), bound checked (VARKA-56)",
    "add_months, literal (VARKA-60 control)",
    "add_months, column count (VARKA-60)",
    "make_date",
    "datediff",
    "nested projection",
    "shared subchain (DAG-CSE)",
    "case when, predictable data",
    "case when, unpredictable data",
    "next_day, literal weekday (VARKA-59 control)",
    "next_day, weekday column (VARKA-59)",
    "next_day, weekday column reused by two outputs (VARKA-59)",
    "trunc, literal format (VARKA-61 control)",
    "trunc, format column (VARKA-61)",
    "weekofyear",
    "yearofweek",
    "year * 100 + month (VARKA-63)",
    "datediff + 1 (VARKA-63)",
    "try_add over datediff (VARKA-63)",
    "mixed projection, arithmetic entry fused (VARKA-63)",
    # The committed files' title; the benchmark renamed it for its STRING residual (VARKA-30),
    # and a pair whose table a file lacks is skipped, so it stays gated until the next run.
    "mixed projection (partial fusion)",
    "chain depth 1",
    "chain depth 2",
    "chain depth 4",
    "chain depth 8",
    "dayofweek, row consumer",
    "case when unpredictable, row consumer",
    # New in VARKA-68; one revision each, no loss, and six to eight times the row
    # engine at both widths, so the direction is not in doubt even on thin history.
    "interval add, int count (VARKA-68 control)",
    "interval add, interval columns (VARKA-68)",
    "month composite, int form (VARKA-68 control)",
    "make_ym_interval (VARKA-68)",
    "add_months, int count (VARKA-67 control)",
    "d + interval column (VARKA-67)",
]

THROUGHPUT_PAIRS = [(t + THRU, "varka (SIMD)", "baseline (Janino)") for t in THROUGHPUT_WINS]

# The row-consumer shapes lose by construction and the debt register says why, so
# they are listed rather than gated.
READ_BACK_FLOOR = [
    "chain depth 1, row consumer",
    "chain depth 2, row consumer",
    "chain depth 4, row consumer",
    "chain depth 8, row consumer",
    "date_add, row consumer",
    "mixed projection, STRING residual, row consumer",
    "residual-heavy projection, row consumer",
    "datediff, row consumer",
    "nested projection, row consumer",
]

THROUGHPUT_UNGATED = {
    t + THRU: "the read-back floor; every selected row crosses it (VARKA-19)"
    for t in READ_BACK_FLOOR
}
THROUGHPUT_UNGATED["dayofweek" + THRU] = "not an invariant: 1 loss in 27 revisions, at an early one"
# Row 30 lowers `%` over INT, so this shape's residual entry became `int(string(i)) % 7` and the
# table was renamed (VARKA-30). Its old title won in every revision; the new one has none yet,
# and a pair here is derived, not asserted. Both arms now pay the STRING round trip, so the
# margin may be thin: move it to THROUGHPUT_WINS only if its runs show the win.
THROUGHPUT_UNGATED["mixed projection (partial fusion, STRING residual)" + THRU] = (
    "no committed revision yet: the residual goes through STRING for VARKA-30"
)


# The long lane's end-to-end file (VARKA-144). Every table pairs one shape at two widths, so
# each width's Varka arm is gated against its own baseline: the file's subject is the ratio
# BETWEEN the widths, and gating that would pin a number rather than an invariant - 0.31x on one
# shape and 0.97x on another is the finding, not a rule. What must be true is the same thing the
# throughput file asserts, twice per table: the kernels beat the row engine. One revision so far,
# and the margins are 1.4x to 8.3x, so the direction is not in doubt on thin history.
LONG_LANE_PAIRED = [
    ("filter, column against column", 2000000),
    ("filter, column against literal", 2000000),
    ("filter, two conjuncts and a null check", 2000000),
    ("projection, greatest", 2000000),
    ("projection, CASE WHEN over a comparison", 2000000),
    ("filter, column against column, 20000000 rows", 20000000),
    ("filter, column against literal, 20000000 rows", 20000000),
]

LONG_LANE_SINGLE = [
    ("filter, TIME comparison", 2000000),
    ("projection, greatest over TIME", 2000000),
    ("projection, least over day-time intervals", 2000000),
]

LONG_LANE_PAIRS = [
    (
        f"{t} over {rows} Arrow-cached rows",
        f"{w} lane, varka (SIMD)",
        f"{w} lane, baseline (Janino)",
    )
    for t, rows in LONG_LANE_PAIRED
    for w in ("int32", "int64")
] + [
    (f"{t} over {rows} Arrow-cached rows", "varka (SIMD)", "baseline (Janino)")
    for t, rows in LONG_LANE_SINGLE
]

_CROSSED = "compare and output crossed over 20000000 Arrow-cached rows"

LONG_LANE_UNGATED = {
    # Not an invariant, and the narrow file is how we know. At 128 bits a long lane is two
    # lanes where the int lane still has four, so every long-lane advantage falls - and this
    # shape, the weakest of the family at the host width (1.40x), crosses below the row engine
    # at 0.89x. The pair was derived from the wide file alone, which is exactly the mistake
    # this file's header warns against, and the narrow companion caught it before it was
    # committed. VARKA-144.md 9.4 has the table.
    "filter, day-time interval comparison over 2000000 Arrow-cached rows": (
        "not an invariant: 1.40x at the host width and 0.89x at 128 bits, where a long lane "
        "is two lanes (VARKA-144 section 9.4)"
    ),
    _CROSSED: (
        "no baseline arm: six Varka-only cases whose subject is which of them is "
        "fastest (VARKA-144 section 9.1, and VARKA-145 out of it)"
    ),
}


# Tables that a committed revision holds and the current file does not. They are
# listed so that --history reads clean: a walk back through the record should
# report broken invariants, not the ordinary fact that sections get renamed.
RETIRED = {
    "mixed projection (fallback) over 2000000 Arrow-cached rows",
    # Renamed for its STRING residual, since row 30 lowers `%` over INT (VARKA-30). The
    # committed results files hold this title until the benchmark's next run.
    "mixed projection, row consumer" + THRU,
}


def parse(text):
    """[(table, case, occurrence, rate, relative)] in file order."""
    rows, table, seen = [], "", {}
    for line in text.splitlines():
        line = re.sub(r"^\[info\] ?", "", line)
        h = HEADER.match(line)
        if h:
            table = h.group(1).strip()
            continue
        m = ROW.match(line)
        if m:
            case = m.group(1).strip()
            seen[(table, case)] = seen.get((table, case), 0) + 1
            rows.append((table, case, seen[(table, case)], float(m.group(5)), float(m.group(7))))
    return rows


# VARKA-145's first table: seven Varka-only cases whose subject is which of them is fastest, so
# there is no arm to beat another. Ungated for the same reason as VARKA-144's crossed table.
NARROWING_UNGATED = {
    "over 20000000 Arrow-cached rows": (
        "no baseline arm: seven Varka-only cases separating what a narrowed filter costs "
        "(VARKA-145, and VARKA-144.md 9.3 which opened it)"
    ),
    # What a compacting filter copies, by column type and share of kept rows.
    **{
        f"filter{query}, {kept} over 5000000 Arrow-cached rows": (
            "a measurement of the copies' cost, which promises no lead over the row path"
        )
        for query in (
            " over INT, k dropped",
            " over INT, k read",
            " over INT, k dropped, computed, to rows",
            ", INT beside BIGINT",
            ", INT beside DECIMAL(18,2)",
            ", INT beside BOOLEAN",
            ", INT beside SMALLINT",
        )
        for kept in ("1% kept", "90% kept", "all kept, no copy")
    },
}


def rules_for(path):
    if "ParityBenchmark" in path:
        return PARITY_PAIRS, PARITY_UNGATED
    # Before the ThroughputBenchmark arm, whose name this one contains.
    if "LongLaneThroughputBenchmark" in path:
        return LONG_LANE_PAIRS, LONG_LANE_UNGATED
    if "FilterNarrowingBenchmark" in path:
        return [], NARROWING_UNGATED
    if "ThroughputBenchmark" in path:
        return THROUGHPUT_PAIRS, THROUGHPUT_UNGATED
    return None, None


def check(path, text):
    """[failure strings]; empty when the file satisfies its invariants."""
    pairs, ungated = rules_for(path)
    if pairs is None:
        return []
    rows = parse(text)
    rate = {(t, c, o): r for t, c, o, r, _ in rows}
    tables = list(dict.fromkeys(t for t, _, _, _, _ in rows))
    bad = []
    for table, arm, ref in pairs:
        ka, kr = (table, arm, 1), (table, ref, 1)
        if ka not in rate or kr not in rate:
            continue
        if rate[ka] <= rate[kr]:
            bad.append(
                f"{table}: {arm!r} at {rate[ka]:.1f} does not beat {ref!r} at {rate[kr]:.1f}"
            )
    # A table in neither list is an omission, not a pass.
    covered = {t for t, _, _ in pairs} | set(ungated) | RETIRED
    for table in tables:
        if table not in covered:
            bad.append(
                f"{table}: new table, neither gated by a pair nor listed as ungated; "
                f"decide which and add it to dev/varka_bench_gate.py"
            )
    return bad


GATED_FILES = [
    "sql/catalyst/benchmarks/VarkaEmitterParityBenchmark-jdk25-results.txt",
    "sql/catalyst/benchmarks/VarkaEmitterParityBenchmark-jdk25-128bit-results.txt",
    "sql/core/benchmarks/VarkaThroughputBenchmark-jdk25-results.txt",
    "sql/core/benchmarks/VarkaThroughputBenchmark-jdk25-128bit-results.txt",
]


def history():
    """Every committed revision of every gated file. Prints the ones that fail."""
    failures = 0
    for path in GATED_FILES:
        revs = [
            line
            for line in subprocess.run(
                ["git", "log", "--format=%h %ad", "--date=short", "--reverse", "--", path],
                check=True,
                capture_output=True,
                text=True,
            ).stdout.split("\n")
            if line.strip()
        ]
        print(f"== {path}: {len(revs)} revisions")
        for line in revs:
            rev, date = line.split(None, 1)
            try:
                text = subprocess.run(
                    ["git", "show", f"{rev}:{path}"],
                    check=True,
                    capture_output=True,
                    text=True,
                ).stdout
            except subprocess.CalledProcessError:
                continue
            bad = check(path, text)
            if bad:
                failures += 1
                print(f"   {rev} {date}")
                for b in bad:
                    print(f"       {b}")
    print(f"\n{failures} revision(s) fail the gate")
    return failures


SELFTEST = """\
OpenJDK 64-Bit Server VM
AMD Ryzen
4 outputs x depth 16 over 1000000 rows:  Best Time(ms)   Avg Time(ms)
------------------------------------------------------------------
fused, 64 ops                     0 1 0 2048.4 0.5 1.0X
sequential kernels, 64 passes    32 33 0   30.8 32.4 0.0X
"""


def selftest():
    path = "sql/catalyst/benchmarks/VarkaEmitterParityBenchmark-jdk25-results.txt"
    assert check(path, SELFTEST) == [], "a healthy pair must pass"
    # The collapse: the fused arm falls under the passes it exists to beat.
    broken = SELFTEST.replace("2048.4", "8.8").replace("1.0X", "1.0X", 1)
    bad = check(path, broken)
    assert len(bad) == 1 and "does not beat" in bad[0], bad
    # An unknown table is an omission, not a pass.
    unknown = SELFTEST.replace("4 outputs x depth 16 over 1000000 rows", "brand new section")
    bad = check(path, unknown)
    assert any("new table" in b for b in bad), bad
    print("varka_bench_gate selftest: ok")


def main():
    args = sys.argv[1:]
    if "--selftest" in args:
        selftest()
        return 0
    if "--history" in args:
        history()
        return 0
    if not args:
        args = GATED_FILES
    failures = 0
    for path in args:
        with open(path, encoding="utf-8") as f:
            bad = check(path, f.read())
        if bad:
            failures += len(bad)
            print(f"{path}:")
            for b in bad:
                print(f"   {b}")
        else:
            print(f"{path}: ok")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
