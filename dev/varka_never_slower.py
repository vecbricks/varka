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
"""Is a coverage row's kernel slower than Spark's row path? The gate's verdict (VARKA-680).

    dev/varka_never_slower.py check --width 128 [--out FILE] RESULTS...
    dev/varka_never_slower.py suspects --width 128 RESULTS...   # the rows to time again
    dev/varka_never_slower.py lint                              # the two committed lists
    dev/varka_never_slower.py --selftest

VarkaNeverSlowerBenchmark times each row of `sql/varka/coverage.json`, and each composition of
`sql/varka/ci/never-slower-compositions.tsv`, on the row path and on Varka, under each consumer
of its values, and writes one file a JVM. A line that starts with one of three words is read, tab
separated; any other is skipped:

    run    <vector width in bits>  <cpu>  <on or off: the kernel warm-up>
    floor  <best ns>  <median ns>     # Varka on, a query that computes nothing; before the rows
    row    <sql>  <consumer>  <form>  <family>  <status>  <fusion class>  <values>
           <kernel batches>  <other batches>  <row path best ns>  <row path median ns>
           <varka best ns>  <varka median ns>  [<bytes a row>]

The consumer is `count`, which counts the query's rows, so that Spark writes each one too, or
`max`, the maximum of each column, which Spark's generated code reads with no row between. A row
is judged under each apart, and below a row is one under one consumer.

A row's status is `kernel` (a kernel served every batch), `declined` (Varka leaves the row to
Spark, so both arms run the same path), `fallback` (a kernel is planned and hands batches back),
`error` (the row raises on the benchmark's values) or `cold` (the kernel's warm-up ended without a
compiled kernel, so the row was not timed). A `kernel` line can end in the bytes that the kernel
allocates for a row though C2 has compiled it, as where the CPU lacks an operation and the Vector
API's own Java code runs in its place. Its times are production's, so it is judged like any other,
and the report names it. Its values are `wide`, ordinary ones of both
signs; `narrow`, small ones above zero, tried where the row raises on the first; or `tiny`, tried
after those for a few casts, whose times lie in the first 127 seconds of their day and whose days
are all the first of 1970. They are `narrow-after-fallback` or `tiny-after-fallback` where the
kernel handed batches of an earlier table back.

The kernel warm-up is on in production and in the nightly: a kernel is compiled before it is timed.
A run can have it off, for a comparison; a `run` line without the word had it off. The two time
different code, so files of both are never judged together, each output says which it is, and the
list, whose ratios are those of warmed runs, is not applied to a run with the warm-up off.

One JVM's reading of a row is the larger of its best and its median ratio, row path over Varka, so
a row reads slow only by both. Two JVMs can compile one kernel to different speeds, so a row under
SUSPECT is timed in MIN_READINGS JVMs. Its band is the spread of its readings, MIN_BAND at least,
and it is slow when its median reading plus the band is under 1.

A kernel that C2 compiles late has a fast best run and a slow median, so its reading hides the loss.
A row is therefore slow by its median when the median ratio alone, the middle one of the JVMs', is
under MEDIAN_FLOOR, whatever the best ratio. A JVM whose median ratio is under 1 makes the row a
suspect too. The list holds the two apart, so that a line for a late compile does not excuse a
kernel that is slow once compiled: its ratio is the reading's, `0.80`, or the reading's and the
median's, `0.60/0.45`, with `1/0.04` for a row that is slow by its median alone.
`check` fails on

  * a slow row that `sql/varka/ci/never-slower.tsv` does not list for this width and consumer;
  * a listed row that got worse than its line: the median plus the band, here a tenth of the listed
    ratio at least, is under that ratio;
  * a row slow by its median that is not listed with a median ratio, or whose median ratio plus the
    spread of its JVMs', a tenth of the listed one at least, is under that one;
  * a suspect with fewer than MIN_READINGS readings, since its repeats were lost;
  * a row with status `fallback` or `error`, or with a different status in two JVMs, unless it is
    listed with the ratio `-`;
  * a row that any JVM found `cold`, which no line of the list excuses: nothing says that
    C2 is done with its kernel, which has to be mended or declined;
  * a finding of `lint`: a list line that does not parse, repeats a row, has no owner, or names a
    row that is in neither the table nor the compositions.

It names, without failing, the rows whose compiled kernel allocates, the rows no file holds, the
rows under 1 within the band, the listed rows that no longer need their line, the rows judged on
small values only because their kernel handed the ordinary ones back, and the rows whose time is
near the floor, where a query's fixed cost hides the kernel's. It counts the listed rows that are
temporal: none may be at 256 bits, and those at 128 are losses the owner keeps until milestone 10.
`--out` writes one line a row, which is the committed
result of a width.

The exit status is 1 for a finding, and 2 for arguments or files it cannot judge: no row in any
file, a file of another width, or files of two CPUs or of both kinds of warm-up.
"""

import argparse
import dataclasses
import json
import os
import re
import statistics
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
COVERAGE = os.path.join(ROOT, "sql/varka/coverage.json")
COMPOSITIONS = os.path.join(ROOT, "sql/varka/ci/never-slower-compositions.tsv")
LISTED = os.path.join(ROOT, "sql/varka/ci/never-slower.tsv")

WIDTHS = (128, 256)
# A row whose first reading is under this is timed again. `sql/varka/.agents/measurements.md`
# asks for the same care under the same ratio.
SUSPECT = 1.30
MIN_READINGS = 3
MIN_BAND = 0.03
# A median ratio under this fails whatever the best run says: half the runs took twice Spark's time.
MEDIAN_FLOOR = 0.5
MEDIAN_SUSPECT = 1.0
# A listed row has to lose this part of its ratio before it has got worse: between two runs of one
# kernel the median moves by more than MIN_BAND.
LISTED_BAND = 0.1
# A Varka arm under this many times the floor is mostly the fixed cost of running a query.
NEAR_FLOOR = 2.0

AFTER_FALLBACK = "-after-fallback"
VALUES = ("wide", "narrow", "narrow" + AFTER_FALLBACK, "tiny", "tiny" + AFTER_FALLBACK)
STATUSES = ("kernel", "declined", "fallback", "error", "cold")
WARM_UP = ("on", "off")
# A composition of form `columns` is a list of entries, named `AS v1`, `AS v2` and on.
FORMS = ("projection", "predicate", "columns")
CONSUMERS = ("count", "max")
UNMEASURED = "-"
OWNER = re.compile(r"VARKA-\d+")
# The reading's ratio under 1, and the median's after a slash; 1 for a reading that is not slow.
LISTED_RATIO = re.compile(r"(0\.\d+|1(?=/))(?:/(0\.\d+))?")
TEMPORAL_TYPE = re.compile(r"date|time|interval")
TEMPORAL_CAST = re.compile(r"\bAS (DATE|TIME|INTERVAL)")
TEMPORAL_FAMILY = re.compile(r"calendar|day|month|time", re.IGNORECASE)


class Unusable(Exception):
    """Input no verdict can be taken from."""


@dataclasses.dataclass(frozen=True)
class Reading:
    """One JVM's line for one row; the ratios are None unless its status is `kernel`."""

    status: str
    ratio: float | None
    near_floor: bool
    values: str = "wide"
    median_ratio: float | None = None
    allocates: int = 0

    @property
    def suspect(self):
        """Whether the row has to be timed in MIN_READINGS JVMs."""
        return self.ratio is not None and (
            self.ratio < SUSPECT or self.median_ratio < MEDIAN_SUSPECT
        )


@dataclasses.dataclass(frozen=True)
class Entry:
    """A line of the committed list; the ratio is None for a row that cannot be measured."""

    ratio: float | None
    owner: str
    by_median: float | None = None


@dataclasses.dataclass(frozen=True)
class Verdict:
    """What `check` says of one row. A verdict in FAILING fails the gate."""

    kind: str
    status: str
    readings: tuple
    median: float | None = None
    band: float | None = None
    by_median: float | None = None


BY_MEDIAN = "slow by its median"
SLOW = ("slow", BY_MEDIAN)
FAILING = (*SLOW, "fell further", "not repeated", "not warmed", "not measured")


def fields(path):
    """The (line number, fields) of a tab separated file, comments and blank lines skipped."""
    with open(path, encoding="utf-8") as f:
        for number, line in enumerate(f, 1):
            line = line.rstrip("\n")
            if line.strip() and not line.startswith("#"):
                yield number, line.split("\t")


def unnamed(entries):
    """Whether a list of entries is not each `<expression> AS v<k>`, k counted from 1.

    `max` reads the columns by these names, so an entry without its own would not be timed.
    """
    depth, parts = 0, [""]
    for c in entries:
        depth += (c == "(") - (c == ")")
        if c == "," and depth == 0:
            parts.append("")
        else:
            parts[-1] += c
    return any(not p.endswith(f" AS v{k}") for k, p in enumerate(parts, 1))


def read_table(coverage, compositions):
    """({sql: family}, the temporal rows' sql, findings) of the table and the compositions."""
    with open(coverage, encoding="utf-8") as f:
        table = json.load(f)
    temporal_columns = {c for c, t in table["columns"].items() if TEMPORAL_TYPE.match(t)}
    rows = {e["executable"]: e["family"] for e in table["expressions"]}
    findings = []
    name = os.path.basename(compositions)
    for number, cells in fields(compositions):
        if len(cells) != 2 or cells[0] not in FORMS:
            findings.append(f"{name}:{number}: not `<{'|'.join(FORMS)}><tab><sql>`")
        elif cells[0] == "columns" and unnamed(cells[1]):
            findings.append(f"{name}:{number}: entries not named AS v1, AS v2 and on: {cells[1]}")
        elif cells[1] in rows:
            findings.append(f"{name}:{number}: already a row: {cells[1]}")
        else:
            rows[cells[1]] = "composition"
    temporal = {
        sql
        for sql, family in rows.items()
        if TEMPORAL_FAMILY.search(family)
        or TEMPORAL_CAST.search(sql)
        or temporal_columns & set(re.findall(r"\w+", sql))
    }
    return rows, temporal, findings


def read_listed(path, rows):
    """({(width, consumer, sql): Entry}, findings) of the committed list."""
    entries, findings = {}, []
    name = os.path.basename(path)
    for number, cells in fields(path):
        where = f"{name}:{number}"
        if len(cells) != 6:
            findings.append(
                f"{where}: {len(cells)} fields, not width, consumer, ratio, owner, sql, note"
            )
            continue
        width, consumer, ratio, owner, sql, note = cells
        if width not in map(str, WIDTHS):
            findings.append(f"{where}: width {width} is not one of {WIDTHS}")
            continue
        if consumer not in CONSUMERS:
            findings.append(f"{where}: consumer {consumer} is not one of {CONSUMERS}")
            continue
        parts = LISTED_RATIO.fullmatch(ratio)
        if ratio != UNMEASURED and not parts:
            findings.append(f"{where}: ratio {ratio} is not 0.87, 0.60/0.45, 1/0.04 or `-`")
            continue
        if not OWNER.fullmatch(owner):
            findings.append(f"{where}: no owner of the form VARKA-<n>: {sql}")
        if not note.strip():
            findings.append(f"{where}: no note: {sql}")
        if sql not in rows:
            findings.append(f"{where}: in neither the table nor the compositions: {sql}")
        key = (int(width), consumer, sql)
        if key in entries:
            findings.append(f"{where}: listed twice for {width} bits under {consumer}: {sql}")
        reading, by_median = (x and float(x) for x in parts.groups()) if parts else (None, None)
        entries[key] = Entry(reading, owner, by_median)
    return entries, findings


def parse_row(cells, floor):
    """The ((consumer, sql), Reading) of a `row` line's fields."""
    if len(cells) not in (14, 15):
        raise ValueError(f"{len(cells)} fields, not 14 or 15")
    row, status, values = (cells[2], cells[1]), cells[5], cells[7]
    if row[0] not in CONSUMERS:
        raise ValueError(f"consumer {row[0]}")
    if status not in STATUSES:
        raise ValueError(f"status {status}")
    if values not in VALUES:
        raise ValueError(f"values {values}")
    allocates = int(cells[14]) if len(cells) > 14 else 0
    if status != "kernel":
        return row, Reading(status, None, False, values)
    row_best, row_median, best, median = map(float, cells[10:14])
    if min(row_best, row_median, best, median) <= 0:
        raise ValueError("a time that is not above zero")
    by_median = row_median / median
    ratio = max(row_best / best, by_median)
    near_floor = median < NEAR_FLOOR * floor
    return row, Reading(status, ratio, near_floor, values, by_median, allocates)


def run_line(cells):
    """(width, CPU, warm-up) of a `run` line's fields; ValueError for a wrong one."""
    warm_up = cells[3] if len(cells) > 3 else "off"
    if warm_up not in WARM_UP:
        raise ValueError(f"warm-up {warm_up}")
    return int(cells[1]), cells[2].strip(), warm_up


def read_run(path):
    """`run_line` of a file; Unusable if it has none."""
    with open(path, encoding="utf-8") as f:
        for line in f:
            if line.startswith("run\t"):
                try:
                    return run_line(line.rstrip("\n").split("\t"))
                except (ValueError, IndexError) as e:
                    raise Unusable(f"{path}: {e}") from e
    raise Unusable(f"{path}: no `run` line")


def read_results(paths, width):
    """{(consumer, sql): [Reading, one a JVM]} of the files: one width, CPU and warm-up."""
    out, cpus, warm_ups = {}, set(), set()
    for path in paths:
        ran, floor, seen = None, None, set()
        with open(path, encoding="utf-8") as f:
            for number, line in enumerate(f, 1):
                cells = line.rstrip("\n").split("\t")
                if len(cells) == 1 or cells[0] not in ("run", "floor", "row"):
                    continue
                try:
                    if cells[0] == "run":
                        ran, cpu, warm_up = run_line(cells)
                        cpus.add(cpu)
                        warm_ups.add(warm_up)
                    elif cells[0] == "floor":
                        floor = float(cells[2])
                    elif floor is None:
                        raise ValueError("a row before the floor")
                    else:
                        row, reading = parse_row(cells, floor)
                        if row in seen:
                            raise ValueError(f"a second line for {' '.join(row)}")
                        seen.add(row)
                        out.setdefault(row, []).append(reading)
                except (ValueError, IndexError) as e:
                    raise Unusable(f"{path}:{number}: {e}") from e
        if ran != width:
            raise Unusable(f"{path}: ran at {ran} bits, not {width}")
    if len(cpus) > 1:
        raise Unusable(f"files of {len(cpus)} CPUs: {', '.join(sorted(cpus))}")
    if len(warm_ups) > 1:
        raise Unusable("files with the kernel warm-up on and off, whose times do not compare")
    if not out:
        raise Unusable("no row in any file")
    return out


def judge(readings, entry):
    """The Verdict on one row's readings, given its line of the list or None."""
    statuses = {r.status for r in readings}
    if "cold" in statuses:
        return Verdict("not warmed", "cold", ())
    status = readings[0].status if len(statuses) == 1 else "mixed"
    if status == "declined":
        return Verdict("declined", status, ())
    if status != "kernel":
        listed = entry is not None and entry.ratio is None
        return Verdict("listed" if listed else "not measured", status, ())
    ratios = tuple(r.ratio for r in readings)
    median = statistics.median(ratios)
    band = max(MIN_BAND, max(ratios) - min(ratios))

    medians = tuple(r.median_ratio for r in readings)
    by_median = statistics.median(medians)

    def verdict(kind):
        return Verdict(kind, status, ratios, median, band, by_median)

    if len(ratios) < MIN_READINGS and any(r.suspect for r in readings):
        return verdict("not repeated")
    at = None if entry is None else entry.ratio
    slow = median + band < 1
    if slow and at is None:
        return verdict("slow")
    # A ratio of 1 says that the row's best run wins, so it leaves no loss to allow for.
    if slow and median + (band if at == 1 else max(band, LISTED_BAND * at)) < at:
        return verdict("fell further")
    if by_median < MEDIAN_FLOOR:
        covered = at is not None and entry.by_median is not None
        if covered:
            spread = max(LISTED_BAND * entry.by_median, max(medians) - min(medians))
            covered = by_median + spread >= entry.by_median
        return verdict("listed" if covered else BY_MEDIAN)
    return verdict("listed" if slow else "unsettled" if median < 1 else "passes")


def most_allocated(readings):
    """The most bytes a row that a JVM's compiled kernel still allocated, 0 for none."""
    return max(r.allocates for r in readings)


def check(results, rows, temporal, entries, width, warm_up="on"):
    """({(consumer, sql): Verdict}, the report's lines, how many rows fail)."""
    if warm_up == "off":
        entries = {}
    all_rows = {(consumer, sql) for consumer in CONSUMERS for sql in rows}
    unknown = sorted(results.keys() - all_rows)
    if unknown:
        raise Unusable(f"{len(unknown)} rows are in no table, the first: {' '.join(unknown[0])}")
    verdicts = {row: judge(r, entries.get((width, *row))) for row, r in results.items()}
    lines, failing = [], 0

    def name(title, found, say):
        if found:
            lines.append(f"{title}: {len(found)}")
            lines.extend(f"  {say(row)}" for row in found)

    def of(kind):
        found = [row for row, v in verdicts.items() if v.kind == kind]
        return sorted(found, key=lambda row: (verdicts[row].median or 0, row))

    def show(row):
        v, text = verdicts[row], " ".join(row)
        entry = entries.get((width, *row))
        listed = ""
        if entry:
            at = f"/{entry.by_median:g}" if entry.by_median else ""
            listed = f"  [{entry.owner}, {f'{entry.ratio:g}{at}' if entry.ratio else UNMEASURED}]"
        if v.median is None:
            return f"{v.status}  {text}{listed}"
        late = f", by the median {v.by_median:.2f}X" if v.by_median < MEDIAN_FLOOR else ""
        return f"{v.median:.2f}X +- {v.band:.2f} of {len(v.readings)}{late}  {text}{listed}"

    for kind in FAILING:
        found = of(kind)
        failing += len(found)
        name(f"FAIL, {kind}", found, show)
    name("unsettled, under 1X within the band", of("unsettled"), show)
    name("listed", of("listed"), show)
    mine = {(consumer, sql) for w, consumer, sql in entries if w == width}
    idle = [r for r in mine if r in verdicts and verdicts[r].kind in ("passes", "declined")]
    name("listed, and needs its line no longer", sorted(idle), show)
    boxes = {row: most_allocated(r) for row, r in results.items()}
    boxing = sorted(row for row, most in boxes.items() if most)
    name(
        "compiled, and its kernel still allocates",
        boxing,
        lambda row: f"{boxes[row]} bytes a row, {verdicts[row].kind}  {' '.join(row)}",
    )
    near = [s for s, r in results.items() if any(x.near_floor for x in r)]
    name(f"Varka's time is under {NEAR_FLOOR:g} times an empty query's", sorted(near), show)
    small = [s for s, r in results.items() if any(x.values.endswith(AFTER_FALLBACK) for x in r)]
    name("judged on small values only, ordinary ones fall back", sorted(small), show)
    name("unread, no file holds them", sorted(all_rows - results.keys()), " ".join)
    counts = {k: len(of(k)) for k in ("passes", "declined", "listed", "unsettled")}
    lines.append(
        f"{width} bits, kernel warm-up {warm_up}: "
        + f"{len(results)} of {len(all_rows)} rows read, {failing} fail; "
        + ", ".join(f"{n} {k}" for k, n in counts.items())
        + f"; {sum(sql in temporal for _, sql in mine)} temporal rows on the list"
    )
    return verdicts, lines, failing


def suspects(results):
    """The (consumer, sql) that a JVM read as suspect and that MIN_READINGS have not timed."""
    return sorted(
        row
        for row, readings in results.items()
        if len(readings) < MIN_READINGS and any(r.suspect for r in readings)
    )


def write_summary(path, verdicts, results, width, warm_up):
    """One line a row, in the order of its text, so that two runs compare line by line."""
    with open(path, "w", encoding="utf-8") as f:
        f.write(f"# dev/varka_never_slower.py check --width {width}: row path over Varka\n")
        f.write(f"# kernel warm-up {warm_up}; its times do not compare with a run's of the other\n")
        f.write(
            "# sql\tconsumer\tverdict\tstatus\tvalues\tmedian\tband\treadings\tby median"
            "\tallocates, bytes a row\n"
        )
        for (consumer, sql), v in sorted(verdicts.items(), key=lambda item: item[0][::-1]):
            measured = v.median is not None
            values = ",".join(sorted({r.values for r in results[consumer, sql]}))
            median = f"{v.median:.3f}" if measured else UNMEASURED
            band = f"{v.band:.3f}" if measured else UNMEASURED
            readings = ",".join(f"{r:.3f}" for r in v.readings) or UNMEASURED
            late = f"{v.by_median:.3f}" if measured else UNMEASURED
            boxes = str(most_allocated(results[consumer, sql]))
            cells = [sql, consumer, v.kind, v.status, values, median, band, readings, late, boxes]
            f.write("\t".join(cells) + "\n")


def selftest():
    """Each rule of the module's first lines, over a table, lists and results made here."""

    def row(sql, ratio, status="kernel", consumer="count", values="wide", by_median=None):
        median = (by_median or ratio) * 1.1e6
        times = [ratio * 1e6, median, 1e6, 1.1e6] if status == "kernel" else ["-"] * 4
        cells = ["row", sql, consumer, "projection", "F", status, "WHOLE", values, 8, 0, *times]
        return "\t".join(map(str, cells))

    with tempfile.TemporaryDirectory() as tmp:

        def put(name, *lines):
            path = os.path.join(tmp, name)
            with open(path, "w", encoding="utf-8") as f:
                f.write("".join(line + "\n" for line in lines))
            return path

        families = {"date_add(d, 3)": "Day arithmetic", "make_date(i, 1, 1)": "Calendar fields"}
        families |= {f"i + {k}": "Integer arithmetic" for k in range(6)}
        families["d = d2"] = "Predicates"
        families["CAST(l AS INTERVAL SECOND)"] = "Integral casts"
        coverage = put(
            "coverage.json",
            json.dumps(
                {
                    "columns": {"d": "date", "d2": "date", "i": "int", "l": "bigint"},
                    "expressions": [{"executable": s, "family": f} for s, f in families.items()],
                }
            ),
        )
        rows, temporal, found = read_table(coverage, put("c.tsv", "# x", "predicate\tl < i"))
        assert found == [] and rows["l < i"] == "composition" and len(rows) == 11
        assert temporal == {
            "date_add(d, 3)",
            "make_date(i, 1, 1)",
            "d = d2",
            "CAST(l AS INTERVAL SECOND)",
        }
        _, _, found = read_table(coverage, put("c2.tsv", "predicate\ti + 1", "filter\tl"))
        assert len(found) == 2, found
        bad = ("columns\td, i AS v1", "columns\td AS v1, i AS v3", "columns\td AS v1, i as v2")
        good = "columns\tif(d < d2, d, d2) AS v1, i AS v2"
        _, _, found = read_table(coverage, put("c3.tsv", good, *bad))
        assert len(found) == 3, found

        def listed(*lines):
            return read_listed(put("listed.tsv", "# width", *lines), rows)

        good = "128\tmax\t0.80\tVARKA-1\ti + 1\twhy"
        assert listed(good) == ({(128, "max", "i + 1"): Entry(0.8, "VARKA-1")}, [])
        for bad in (
            "128\t0.80\tVARKA-1\ti + 1\twhy",
            "512\tmax\t0.80\tVARKA-1\ti + 1\twhy",
            "128\tmin\t0.80\tVARKA-1\ti + 1\twhy",
            "128\tmax\t1.20\tVARKA-1\ti + 1\twhy",
            "128\tmax\t1\tVARKA-1\ti + 1\twhy",
            "128\tmax\t0.80/\tVARKA-1\ti + 1\twhy",
            "128\tmax\t0.80\t\ti + 1\twhy",
            "128\tmax\t0.80\tVARKA-1\ti + 1\t ",
            "128\tmax\t0.80\tVARKA-1\ti + 99\twhy",
        ):
            assert len(listed(bad)[1]) == 1, bad
        for cell, pair in (("0.60/0.45", (0.6, 0.45)), ("1/0.04", (1.0, 0.04))):
            (entry,) = listed(good.replace("0.80", cell))[0].values()
            assert (entry.ratio, entry.by_median) == pair
        assert len(listed(good, good)[1]) == 1
        assert listed(good, good.replace("max", "count"))[1] == []

        def files(*jvms, width=128, cpu="A", warm_up="\ton"):
            head = f"run\t{width}\t{cpu}{warm_up}"
            return [
                put(f"r{k}.txt", "a log line", head, "floor\t1\t1", *lines)
                for k, lines in enumerate(jvms)
            ]

        def run(sql, *ratios, entry=None, status="kernel"):
            """(verdict, rows failing) of one row timed in a JVM for each ratio."""
            results = read_results(files(*([row(sql, r, status)] for r in ratios)), 128)
            entries = {(128, "count", sql): entry} if entry else {}
            verdicts, _, failing = check(results, rows, temporal, entries, 128)
            kind = verdicts["count", sql].kind
            assert failing == (kind in FAILING)
            return kind

        at = Entry(0.8, "VARKA-1")
        blind = Entry(None, "VARKA-1")
        assert run("i + 1", 3.0) == "passes"
        assert run("i + 1", 1.1) == "not repeated"
        assert run("i + 1", 1.1, 1.12, 1.11) == "passes"
        assert run("i + 1", 0.8, 0.81, 0.8) == "slow"
        assert run("i + 1", 0.8, 0.81, 0.8, entry=blind) == "slow"
        assert run("i + 1", 0.8, 0.81, 0.8, entry=at) == "listed"
        assert run("i + 1", 0.78, 0.79, 0.78, entry=at) == "listed"
        assert run("i + 1", 0.73, 0.74, 0.73, entry=at) == "listed"
        assert run("i + 1", 0.71, 0.72, 0.71, entry=at) == "fell further"
        assert run("i + 1", 0.6, 0.61, 0.6, entry=at) == "fell further"
        assert run("i + 1", 0.8, 1.2, 0.9) == "unsettled"
        assert run("i + 1", 0.98, 0.98, 0.98) == "unsettled"
        assert run("i + 1", 1.2, 1.2, 1.2, entry=at) == "passes"
        assert run("i + 1", 1.0, status="declined") == "declined"
        assert run("i + 1", 1.0, status="fallback") == "not measured"
        assert run("i + 1", 1.0, status="error", entry=at) == "not measured"
        assert run("i + 1", 1.0, status="error", entry=blind) == "listed"

        # A kernel no warm-up compiled fails by its own name, in one JVM of three, listed or not.
        assert run("i + 1", 1.0, status="cold") == "not warmed"
        assert run("i + 1", 1.0, status="cold", entry=blind) == "not warmed"
        assert run("i + 1", 1.0, status="cold", entry=at) == "not warmed"
        two = files([row("i + 1", 2)], [row("i + 1", 2, "cold")])
        _, lines, failing = check(read_results(two, 128), rows, temporal, {}, 128)
        assert failing == 1 and lines[:2] == ["FAIL, not warmed: 1", "  cold  count i + 1"]

        # A compiled kernel that allocates is judged by its times, which the list can excuse, and
        # is named, also when one JVM of three says so.
        def boxing(ratio, *allocated, entry=None):
            jvms = [[row("i + 1", ratio) + (f"\t{b}" if b else "")] for b in allocated]
            entries = {(128, "count", "i + 1"): entry} if entry else {}
            found = check(read_results(files(*jvms), 128), rows, temporal, entries, 128)
            return found[0]["count", "i + 1"].kind, found[1]

        said = "compiled, and its kernel still allocates: 1"
        for kind, *timed in (("passes", 3, 11), ("slow", 0.8, 0, 11, 0)):
            found, lines = boxing(*timed)
            at_line = lines.index(said) + 1
            assert (found, lines[at_line]) == (kind, f"  11 bytes a row, {kind}  count i + 1")
        assert boxing(0.8, 11, 11, 11, entry=at)[0] == "listed"
        assert boxing(0.8, 11)[0] == "not repeated"
        assert said not in boxing(3, 0)[1]

        # A line that its row needs no longer is named, and one of another width excuses nothing.
        for width, ratio, kind in ((128, 1.4, "passes"), (256, 0.8, "slow")):
            results = read_results(files(*([row("i + 1", ratio)] for _ in range(3))), 128)
            entries = {(width, "count", "i + 1"): at}
            verdicts, lines, failing = check(results, rows, temporal, entries, 128)
            assert verdicts["count", "i + 1"].kind == kind and failing == (kind == "slow")
            stale = "listed, and needs its line no longer: 1"
            assert (stale in lines) == (kind == "passes")

        # What a run's line says of the warm-up. A file from before it said so had it off.
        for word, said in (("\ton", "on"), ("\toff", "off"), ("", "off")):
            (path,) = files([row("i + 1", 0.8)], warm_up=word)
            assert read_run(path) == (128, "A", said)
        # The list's ratios are those of warmed runs, so it excuses no row of another.
        for said, kind in (("on", "listed"), ("off", "slow")):
            results = read_results(files(*([row("i + 1", 0.8)] for _ in range(3))), 128)
            entries = {(128, "count", "i + 1"): at}
            verdicts, lines, _ = check(results, rows, temporal, entries, 128, said)
            assert verdicts["count", "i + 1"].kind == kind
            assert lines[-1].startswith(f"128 bits, kernel warm-up {said}: 1 of 22 rows read")

        # A row the benchmark planted reads as its true ratio turned over, here a 4X row.
        planted = files(*([row("i + 2", 1 / 4), row("i + 3", 4)] for _ in range(3)))
        _, lines, failing = check(read_results(planted, 128), rows, temporal, {}, 128)
        assert failing == 1 and lines[:2] == [
            "FAIL, slow: 1",
            "  0.25X +- 0.03 of 3, by the median 0.25X  count i + 2",
        ]

        # A loss under one consumer is not hidden by a win under the other, nor by its line.
        apart = files(*([row("i + 1", 3), row("i + 1", 0.5, consumer="max")] for _ in range(3)))
        results = read_results(apart, 128)
        for consumer, kind in (("count", "slow"), ("max", "listed")):
            entries = {(128, consumer, "i + 1"): Entry(0.5, "VARKA-1")}
            verdicts, _, failing = check(results, rows, temporal, entries, 128)
            assert verdicts["count", "i + 1"].kind == "passes"
            assert verdicts["max", "i + 1"].kind == kind and failing == (kind == "slow")

        # Slow by the best and not by the median is not slow.
        by_best = "\t".join(
            ["row", "i + 1", "count", "projection", "F", "kernel", "WHOLE", "wide", "8", "0"]
        )
        results = read_results(files([by_best + "\t80\t150\t100\t100"]), 128)
        assert results["count", "i + 1"][0].ratio == 1.5

        # A kernel compiled late: its best run wins and its median loses. One JVM does not settle
        # it, one JVM of three does not fail it, and a line of the list has to cover the median.
        def late(*medians, best=3, entry=None):
            jvms = files(*([row("i + 1", best, by_median=m)] for m in medians))
            results = read_results(jvms, 128)
            entries = {(128, "count", "i + 1"): entry} if entry else {}
            verdicts, lines, failing = check(results, rows, temporal, entries, 128)
            kind = verdicts["count", "i + 1"].kind
            assert failing == (kind in FAILING)
            assert (suspects(results) == [("count", "i + 1")]) == (kind == "not repeated")
            return kind, lines

        def line(ratio, by_median=None):
            return Entry(ratio, "VARKA-1", by_median)

        assert late(0.04)[0] == late(0.52)[0] == "not repeated"
        kind, lines = late(0.04, 0.05, 0.04)
        assert kind == BY_MEDIAN
        shown = "  3.00X +- 0.03 of 3, by the median 0.04X  count i + 1"
        assert lines[:2] == [f"FAIL, {BY_MEDIAN}: 1", shown]
        assert late(0.04, 3, 3)[0] == late(0.5, 0.5, 0.5)[0] == "passes"
        assert late(0.04, 0.04, 0.04, entry=blind)[0] == BY_MEDIAN
        assert late(0.04, 0.04, 0.04, best=0.8, entry=at)[0] == BY_MEDIAN
        assert late(0.04, 0.04, 0.04, entry=line(1, 0.04))[0] == "listed"
        assert late(0.01, 0.01, 0.01, entry=line(1, 0.04))[0] == BY_MEDIAN
        assert late(0.45, 0.45, 0.45, best=0.6, entry=line(0.6, 0.45))[0] == "listed"
        assert late(0.3, 0.4, 0.48, best=0.6, entry=line(0.6, 0.45))[0] == "listed"
        # The median too has to lose a tenth of what is listed.
        for now, kind in ((0.452, "listed"), (0.44, "fell further")):
            assert late(now, now, now, best=now, entry=line(0.5, 0.5))[0] == kind
        assert late(0.44, 0.44, 0.44, best=0.6, entry=line(0.6, 0.5))[0] == BY_MEDIAN
        # A line for the late compile does not cover a kernel that is slow once compiled.
        assert late(0.04, 0.04, 0.04, best=0.92, entry=line(1, 0.04))[0] == "fell further"
        assert late(0.04, 0.04, 0.04, best=0.06, entry=line(1, 0.04))[0] == "fell further"

        first = files([row("i + 1", 0.9, consumer="max"), row("i + 1", 3)])
        assert suspects(read_results(first, 128)) == [("max", "i + 1")]
        first = files([row("i + 1", 0.9), row("i + 2", 3), row("i + 3", 1, "error")])
        assert suspects(read_results(first, 128)) == [("count", "i + 1")]
        mixed = read_results(files([row("i + 1", 2)], [row("i + 1", 2, "fallback")]), 128)
        assert judge(mixed["count", "i + 1"], None).kind == "not measured"

        small = [row(f"i + {k}", 3, values=values) for k, values in enumerate(VALUES)]
        _, lines, failing = check(read_results(files(small), 128), rows, temporal, {}, 128)
        assert failing == 0
        assert "judged on small values only, ordinary ones fall back: 2" in lines

        near = put("n.txt", "run\t128\tA", "floor\t9e5\t9e5", row("d = d2", 0.8))
        entries = {
            (128, "count", "d = d2"): at,
            (256, "count", "date_add(d, 3)"): at,
            (128, "max", "i + 1"): at,
        }
        results = read_results([near] * 3, 128)
        verdicts, lines, failing = check(results, rows, temporal, entries, 128)
        assert failing == 0 and "unread, no file holds them: 21" in lines
        assert "Varka's time is under 2 times an empty query's: 1" in lines
        assert lines[-1].endswith("; 1 temporal rows on the list")
        out = os.path.join(tmp, "out.tsv")
        write_summary(out, verdicts, results, 128, "on")
        with open(out, encoding="utf-8") as f:
            assert "kernel warm-up on" in f.read().splitlines()[1]
        line_of = "d = d2,count,listed,kernel,wide,0.800,0.030".split(",")
        late_of = ["0.800,0.800,0.800", "0.800", "0"]
        assert [cells for _, cells in fields(out)] == [[*line_of, *late_of]]

        two_cpus = [
            put(f"{cpu}.txt", f"run\t128\t{cpu}", "floor\t1\t1", row("i + 1", 2)) for cpu in "AB"
        ]
        two_kinds = [
            put(f"w{k}.txt", f"run\t128\tA{word}", "floor\t1\t1", row("i + 1", 2))
            for k, word in enumerate(("", "\ton"))
        ]
        odd = put("odd.txt", "run\t128\tA\tno", "floor\t1\t1", row("i + 1", 2))
        early = [put("early.txt", "run\t128\tA", row("i + 1", 2), "floor\t1\t1")]
        no_row = [put("e.txt", "run\t128\tA")]
        twice = files([row("i + 1", 2), row("i + 1", 2)])
        for name, call in (
            ("cpus", lambda: read_results(two_cpus, 128)),
            ("warm-ups", lambda: read_results(two_kinds, 128)),
            ("warm-up", lambda: read_run(odd)),
            ("no run line", lambda: read_run(put("x.txt", "floor\t1\t1"))),
            ("early", lambda: read_results(early, 128)),
            ("no row", lambda: read_results(no_row, 128)),
            ("twice", lambda: read_results(twice, 128)),
            ("width", lambda: read_results(files([row("i + 1", 2)], width=256), 128)),
            ("short", lambda: read_results(files(["row\ti + 1\tcount\tkernel"]), 128)),
            ("table", lambda: check({("count", "gone"): []}, rows, temporal, {}, 128)),
        ):
            try:
                call()
            except Unusable:
                continue
            raise AssertionError(f"read: {name}")
    print("varka_never_slower: selftest passed")


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--selftest", action="store_true", help="run the tool's own cases")
    commands = parser.add_subparsers(dest="command", metavar="COMMAND")
    for name in ("check", "suspects"):
        command = commands.add_parser(name)
        command.add_argument("--width", type=int, choices=WIDTHS, required=True)
        command.add_argument("results", nargs="+", metavar="RESULTS")
        if name == "check":
            command.add_argument("--out", help="write one line a row to this file")
    commands.add_parser("lint")
    args = parser.parse_args()
    if args.selftest:
        selftest()
        return 0
    if args.command is None:
        parser.error("a command, or --selftest")
    try:
        if args.command == "suspects":
            for row in suspects(read_results(args.results, args.width)):
                print("\t".join(row))
            return 0
        rows, temporal, findings = read_table(COVERAGE, COMPOSITIONS)
        entries, more = read_listed(LISTED, rows)
        findings += more
        for finding in findings:
            print(finding)
        if args.command == "lint":
            print(f"{len(entries)} listed rows, {len(findings)} findings")
            return 1 if findings else 0
        results = read_results(args.results, args.width)
        _, _, warm_up = read_run(args.results[0])
        verdicts, lines, failing = check(results, rows, temporal, entries, args.width, warm_up)
    except (Unusable, OSError) as e:
        print(f"varka_never_slower: {e}", file=sys.stderr)
        return 2
    print("\n".join(lines))
    if args.out:
        write_summary(args.out, verdicts, results, args.width, warm_up)
    return 1 if failing or findings else 0


if __name__ == "__main__":
    sys.exit(main())
