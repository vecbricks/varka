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
"""The cost table of the nanosecond timestamp's forms, and the rule that picks one (VARKA-662).

  dev/varka_nanos_costs.py table FILE...   # write the cost table of vechrono's results files
  dev/varka_nanos_costs.py check FILE...   # the committed table is the one of these files
  dev/varka_nanos_costs.py rule            # what the rule decides from the committed table
  dev/varka_nanos_costs.py --selftest      # made-up files and tables, then planted faults

The forms: R1, epoch microseconds in a long and the nanoseconds within one in a short (Spark's
parts); R2, one long of epoch nanoseconds; R3, epoch seconds and the nanosecond of the second; R4,
epoch days and the nanosecond of the day. The rule is section 7 of
sql/varka/plans/m9/VARKA-662-PARTS.md over VARKA-662.md 4.10.

A FILE is a results file of the two benchmarks NanosFormsBenchmark and NanosWiderFormsBenchmark
of vecbricks/vechrono: a path, or <commit>:bench/results/<name>, which `git show` reads in
--vechrono, a clone beside this checkout by default. Each CPU takes two files, two runs, at each
vector width it is measured at; 128, 256 and 512 bits each need one CPU at least; and every file is
of one commit. A file that lacks a loop or has one this tool does not know is refused, and nothing
is written.

A loop that fell back is refused too, by name, whatever its form, body and operation: `table`
writes nothing, and `rule` reads no table that holds one. A loop fell back where a run allocated a
tenth of a byte a value or more, so that a call stayed in Java with its vectors on the heap for a
part of the run at least: the number is JMH's mean over the run's iterations. That says how C2
compiled the loop, such as that it had made too many nodes to inline one more call, and nothing of
the form. So a fallback is neither a time nor a lost class: the loop is written so that it
fits, and the files are measured again.

The table is tab-separated, one line a loop, host and width:

  host, width     the file's host, and its JVM's MaxVectorSize in bits
  form, arrival   the form the loop computes in, and the one its values arrive in (a result is
                  stored as they arrive); for `convert`, the form converted to, and from
  operation       less, choose, add, hour, second, year, truncate, zone, micros, chain, copy or
                  convert
  body            vector; narrow, which chooses between the shorts as shorts; or scalar. At 128
                  bits the narrow loop is the vector loop called by another name, since no species
                  has two shorts, and `rule` leaves it out there
  ns              nanoseconds a value: the lesser of the two runs' means, run1 and run2
  alloc           bytes a value, the greater of the two runs
  loop            the benchmark's method; then the two files, and the commit they measured

Exit status: 0; 1 where a file or a table is refused, `check` differs or the self-test fails.
"""

import argparse
import math
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TABLE = "sql/varka/plans/m9/results/VARKA-662/nanos_representation_costs.tsv"
HEADER = (
    "host width form arrival operation body ns run1 run2 alloc loop file1 file2 commit"
).split()

# The methods of the two benchmarks, in the order of the table.
LOOPS = {
    "NanosFormsBenchmark": """
        copyParts lessParts chooseParts choosePartsNarrow addParts hourParts secondParts yearParts
        truncateParts zoneParts microsParts chainParts
        lessOneLong chooseOneLong addOneLong chainOneLong
        lessOneLongFromOneLong lessPartsFromOneLong chainOneLongFromOneLong chainPartsFromOneLong
        convertPartsToOneLong convertOneLongToParts
        lessPartsScalar choosePartsScalar addPartsScalar hourPartsScalar secondPartsScalar
        yearPartsScalar truncatePartsScalar zonePartsScalar microsPartsScalar chainPartsScalar
        lessOneLongScalar chooseOneLongScalar addOneLongScalar chainOneLongScalar
        """.split(),
    "NanosWiderFormsBenchmark": """
        lessSeconds chooseSeconds addSeconds hourSeconds secondSeconds yearSeconds truncateSeconds
        zoneSeconds microsSeconds chainSeconds
        lessSecondsFromSeconds lessPartsFromSeconds chainSecondsFromSeconds chainPartsFromSeconds
        convertPartsToSeconds convertSecondsToParts convertOneLongToSeconds convertSecondsToOneLong
        lessDays chooseDays addDays hourDays secondDays yearDays truncateDays zoneDays microsDays
        chainDays lessDaysFromDays lessPartsFromDays chainDaysFromDays chainPartsFromDays
        convertPartsToDays convertDaysToParts convertOneLongToDays convertDaysToOneLong
        convertSecondsToDays convertDaysToSeconds
        """.split(),
}
FORMS = {"Parts": "R1", "OneLong": "R2", "Seconds": "R3", "Days": "R4"}
OPERATIONS = "copy|less|choose|add|hour|second|year|truncate|zone|micros|chain"
FORM = "|".join(FORMS)
NAME = re.compile(rf"({OPERATIONS})({FORM})(Narrow|Scalar)?(?:From({FORM}))?")
CONVERT = re.compile(rf"convert({FORM})To({FORM})")

FIELDS = ("Host", "CPU", "Vectors", "Commit", "Run", "JDK", "Command", "Load at end")
COLUMNS = re.compile(r"^Benchmark +Mode +Cnt +Score +Error +Units *$", re.MULTILINE)
# JMH writes a score too small for its three decimals as an almost equal sign and a power of ten.
ROW = re.compile(
    r"(\w+)\.(\w+)(:\S+)? +avgt +\d+ +(\u2248 \S+|\d+\.\d+)(?: +\u00b1 +\d+\.\d+)? +(\S+)"
)
ALLOCATED = ":gc.alloc.rate.norm"
# Bytes a value, of a run's mean. A loop that keeps its vectors off the heap reads under 0.001 and
# one that does not reads 12 or more, so 0.1 is passed by a hundredth of a run in Java, and by one
# vector of 512 bits a call of 512 values, 0.188. vechrono's bench/alloc-check.py has 1.0, over
# each single iteration, which a results file does not give.
FALLBACK = 0.1
WIDTHS = (128, 256, 512)  # what the study measures

BAND = 1.3  # a ratio under it is a tie
ORDER = ("R1", "R3", "R4", "R2")  # the first of a tie is the default
WHOLE = ("R1", "R3", "R4")  # the forms that hold every value of Spark's
CLASSES = {
    "compare": ("less",),
    "choice": ("choose",),
    "interval": ("add",),
    "clock": ("hour", "second"),
    "date": ("year",),
    "truncate": ("truncate",),
    "zone": ("zone",),
    "stored": ("micros",),
    "chain": ("chain",),
}
R2_CLASSES = ("compare", "choice", "interval", "chain")  # where R2 has loops over Spark's parts
ARRIVING = ("compare", "chain")  # the classes timed on values that arrive as R2, R3 or R4
R2_RANGE = "R2 holds 1677 to 2262 alone: a batch with a value outside goes to the row path"
RUNNER = "epyc7763"  # its 256 bits are the project's reading after those at 512 bits


class Refused(Exception):
    """Input that the tool does not read, with the reason."""


# ---- The table. ----------------------------------------------------------------------------------


def refuse_fallbacks(readings):
    """Refuses readings, each a loop, its bytes a value and where it is from, if one fell back."""
    fell = {}
    for loop, alloc, at in readings:
        if alloc >= FALLBACK:
            fell.setdefault(at, []).append(f"{loop} {alloc:.3f}")
    if fell:
        raise Refused(
            "loops that fell back, whose times say how C2 compiled them and nothing of their "
            "forms. Read C2's log and write each so that every call is inlined, then measure all "
            "the files again. A loop with the same bytes in both runs would fall back again as it "
            "is written. Bytes a value:"
            + "".join(f"\n  {at}: {', '.join(loops)}" for at, loops in fell.items())
        )


def refuse_missing_widths(widths):
    """Refuses readings or a table that lack a width: a default would come from the others."""
    if missing := [str(width) for width in WIDTHS if width not in widths]:
        raise Refused(f"no reading at {' and '.join(missing)} bits")


def meaning(loop):
    """The form, the arrival, the operation and the body that a method's name gives."""
    if m := CONVERT.fullmatch(loop):
        return FORMS[m[2]], FORMS[m[1]], "convert", "vector"
    m = NAME.fullmatch(loop)
    return FORMS[m[2]], FORMS[m[4] or "Parts"], m[1], (m[3] or "vector").lower()


def parse(name, text):
    """One results file: its header's fields, its width, and each loop's time and allocation."""
    run = dict(re.findall(r"^# ([^:\n]+): (.+)$", text, re.MULTILINE))
    if missing := [field for field in FIELDS if field not in run]:
        raise Refused(f"{name}: not a whole results file, it lacks {', '.join(missing)}")
    size = re.search(r"\bMaxVectorSize=(\d+)", run["Vectors"])
    commit = re.match(r"[0-9a-f]{40}\b", run["Commit"])
    columns = COLUMNS.search(text)
    if not (size and commit and columns):
        what = "MaxVectorSize" if not size else "commit" if not commit else "table without params"
        raise Refused(f"{name}: no {what}")
    times, allocs = {}, {}
    for line in text[columns.end() :].splitlines():
        if not line.strip() or line.startswith("# Load at end: "):
            continue
        m = ROW.fullmatch(line.rstrip())
        if not m:
            raise Refused(f"{name}: a row that cannot be read: {line.strip()}")
        benchmark, loop, metric, score, unit = m.groups()
        if loop not in LOOPS.get(benchmark, ()):
            raise Refused(f"{name}: a loop that is not of the study: {benchmark}.{loop}")
        if metric not in (None, ALLOCATED):
            continue
        into, wanted = (allocs, "B/op") if metric else (times, "ns/op")
        tiny = score.startswith("\u2248")
        if unit != wanted or loop in into or (not metric and (tiny or float(score) == 0)):
            raise Refused(f"{name}: a row given twice, or no {wanted}: {line.strip()}")
        into[loop] = 0.0 if tiny else float(score)
    every = [loop for loops in LOOPS.values() for loop in loops]
    if missing := [loop for loop in every if loop not in times or loop not in allocs]:
        raise Refused(f"{name}: no time or no allocation of {', '.join(missing)}")
    return dict(
        run, name=name, width=8 * int(size[1]), commit=commit[0], times=times, allocs=allocs
    )


def tabulate(files):
    """The rows of the cost table of results files, each given as its name and its text."""
    runs = sorted((parse(*f) for f in files), key=lambda r: r["Run"])
    if len({r["Run"] for r in runs}) < len(runs):
        raise Refused("one run is given twice")
    if len(commits := {r["commit"] for r in runs}) > 1:
        each = "; ".join(f"{r['name']} is of {r['commit'][:11]}" for r in runs)
        raise Refused(f"files of {len(commits)} commits: {each}")
    refuse_fallbacks(
        (loop, alloc, f"{r['name']}, {r['width']} bits")
        for r in runs
        for loop, alloc in r["allocs"].items()
    )
    refuse_missing_widths({r["width"] for r in runs})
    rows = []
    for host, width in sorted({(r["Host"], r["width"]) for r in runs}):
        pair = [r for r in runs if (r["Host"], r["width"]) == (host, width)]
        if len(pair) != 2:
            names = ", ".join(r["name"] for r in pair)
            raise Refused(f"{host} at {width} bits takes two runs and has {len(pair)}: {names}")
        for field in ("CPU", "Vectors", "JDK", "Command"):
            if pair[0][field] != pair[1][field]:
                each = " and ".join(f"{r['name']}: {r[field]}" for r in pair)
                raise Refused(f"the two runs of {host} at {width} bits differ in {field}: {each}")
        for loop in (loop for loops in LOOPS.values() for loop in loops):
            form, arrival, operation, body = meaning(loop)
            run1, run2 = (r["times"][loop] for r in pair)
            alloc = max(r["allocs"][loop] for r in pair)
            names = [r["name"] for r in pair]
            values = [pair[0]["Host"], width, form, arrival, operation, body, min(run1, run2)]
            values += [run1, run2, alloc, loop, *names, pair[0]["commit"]]
            rows.append(dict(zip(HEADER, values)))
    return sorted(rows, key=lambda r: (r["host"], r["width"]))


def render(rows):
    def cell(value):
        return f"{value:.3f}" if isinstance(value, float) else str(value)

    lines = [HEADER] + [[cell(r[column]) for column in HEADER] for r in rows]
    return "".join("\t".join(line) + "\n" for line in lines)


def read_table(text):
    lines = [line.split("\t") for line in text.splitlines()]
    if not lines or lines[0] != HEADER or any(len(line) != len(HEADER) for line in lines):
        raise Refused(f"not a cost table: its columns are not {', '.join(HEADER)}")
    rows = [dict(zip(HEADER, line)) for line in lines[1:]]
    for r in rows:
        r["width"] = int(r["width"])
        r.update({column: float(r[column]) for column in ("ns", "run1", "run2", "alloc")})
    refuse_missing_widths({r["width"] for r in rows})
    refuse_fallbacks((r["loop"], r["alloc"], f"{r['host']}, {r['width']} bits") for r in rows)
    return rows


# ---- The rule. -----------------------------------------------------------------------------------


def vector_by_name(body, width):
    """Whether the narrow loop is the vector loop called by another name, at 128 bits."""
    return body == "narrow" and width == 128


def times_of(rows, host, width, arrival):
    """{(form, operation, body): ns} of one host, width and arrival, less the narrow loop at 128
    bits, which runs the vector loop there."""
    return {
        (r["form"], r["operation"], r["body"]): r["ns"]
        for r in rows
        if (r["host"], r["width"], r["arrival"]) == (host, width, arrival)
        and not vector_by_name(r["body"], width)
    }


def reading(loops, form, operations):
    """A form's time in a class and the body that gives it. None without its vector loops."""

    def mean(body):
        times = [loops.get((form, operation, body)) for operation in operations]
        return None if None in times else math.prod(times) ** (1 / len(times))

    vector, narrow, scalar = (mean(body) for body in ("vector", "narrow", "scalar"))
    # A narrow or a scalar body stands for the form only where it is measured to be the faster by
    # the band, the scalar one than each vector loop, and never for want of a vector loop.
    if not vector:
        return None
    if scalar and all(time / scalar >= BAND for time in (vector, narrow) if time):
        return scalar, "scalar"
    if narrow and vector / narrow >= BAND:
        return narrow, "narrow"
    return vector, "vector"


def shown(form, body):
    return form if body == "vector" else f"{form} {body}"


def first_of_tie(have, forms):
    """The default among the forms, and the forms within the band of the fastest."""
    forms = [f for f in ORDER if f in forms and f in have]
    best = min(have[f][0] for f in forms)
    tied = [f for f in forms if have[f][0] / best < BAND]
    return tied[0], tied


def judge(loops):
    """One host and width: {class: the default's form and body, or None}, and the lines."""
    chosen, lines = dict.fromkeys(CLASSES), []
    for name, operations in CLASSES.items():
        forms = WHOLE + (("R2",) if name in R2_CLASSES else ())
        have = {f: got for f in forms if (got := reading(loops, f, operations))}
        lacking = [f for f in forms if f not in have]
        label = f"default   {name:<9}"
        if lacking:
            times = [f"{shown(f, have[f][1])} {have[f][0]:.3f}" for f in have]
            lines.append(
                f"{label} undecided: "
                + "; ".join(
                    [f"no data for {', '.join(lacking)}"] + ([", ".join(times)] if times else [])
                )
            )
        else:
            form, tied = first_of_tie(have, forms)
            ns, body = have[form]
            chosen[name] = (form, body)
            parts = [
                f"{label} {shown(form, body)} {ns:.3f} "
                + ("wins" if len(tied) == 1 else f"first of a tie of {', '.join(tied)}")
            ]
            others = [
                f"{shown(f, have[f][1])} {have[f][0]:.3f} ({have[f][0] / ns:.2f} times)"
                for f in have
                if f != form
            ]
            parts += [", ".join(others)] if others else []
            if form == "R2":
                whole = first_of_tie(have, WHOLE)[0]
                parts += [R2_RANGE]
                parts += [f"of the forms that hold every value: {shown(whole, have[whole][1])}"]
            lines.append("; ".join(parts))
        for f in have:
            if have[f][1] == "scalar":
                vector = reading(
                    {k: v for k, v in loops.items() if k[2] != "scalar"}, f, operations
                )
                lines.append(
                    f"scalar    {name:<9} the scalar loop stands for {f}: its vector loop takes "
                    f"{vector[0] / have[f][0]:.2f} times its time"
                )
    return chosen, lines


def arriving(rows, host, width):
    """Values that arrive as R2, R3 or R4: the form they arrive in against R1, which converts them
    first. {(arrival, class): how many times as fast as R1, or None}, and the lines."""
    ratios, lines = {}, []
    for arrival in ("R2", "R3", "R4"):
        loops = times_of(rows, host, width, arrival)
        for name in ARRIVING:
            own, first = (reading(loops, f, CLASSES[name]) for f in (arrival, "R1"))
            ratio = ratios[(arrival, name)] = first[0] / own[0] if own and first else None
            label = f"arriving  {name:<9} as {arrival}:"
            if ratio is None:
                lacking = [f for f, got in ((arrival, own), ("R1", first)) if not got]
                lines.append(f"{label} undecided: no data for {', '.join(lacking)}")
                continue
            if ratio >= BAND:
                verdict = f"{arrival} wins, {ratio:.2f} times as fast"
            elif 1 / ratio >= BAND:
                verdict = f"R1 wins, {1 / ratio:.2f} times as fast"
            else:
                verdict = "a tie, which goes to R1"
            lines.append(f"{label} {arrival} {own[0]:.3f}, R1 {first[0]:.3f}: {verdict}")
    return ratios, lines


def settings(rows):
    return sorted({(r["host"], r["width"]) for r in rows})


def rule(rows):
    """The rule's text: the defaults of each host and width, then the project's."""
    keys, out, chosen = settings(rows), [], {}
    for host, width in keys:
        here = [r for r in rows if (r["host"], r["width"]) == (host, width)]
        chosen[(host, width)], lines = judge(times_of(here, host, width, "R1"))
        lines += arriving(here, host, width)[1]
        lines += [
            f"apart     {r['loop']}: its two runs gave {r['run1']:.3f} and {r['run2']:.3f}"
            for r in here
            if max(r["run1"], r["run2"]) / min(r["run1"], r["run2"]) >= BAND
            and not vector_by_name(r["body"], width)
        ]
        out += [f"{host} at {width} bits"] + ["  " + line for line in lines]
    first = [k for k in keys if k[1] == 512] + [k for k in keys if k == (RUNNER, 256)]
    if not first:
        out.append(
            "the project's defaults: none, for want of a reading at 512 bits or of the "
            f"{RUNNER} at 256 bits"
        )
        return "\n".join(out) + "\n"
    out.append(
        "the project's defaults, each from the first of these readings that has one: "
        + "; ".join(f"{host} at {width} bits" for host, width in first)
    )
    count = dict.fromkeys(ORDER, 0)
    for name in CLASSES:
        key = next((k for k in first if chosen[k][name]), None)
        if key:
            form, body = chosen[key][name]
            count[form] += 1
            out.append(f"  project   {name:<9} {shown(form, body)} ({key[0]} at {key[1]} bits)")
        else:
            out.append(f"  project   {name:<9} undecided: no reading of the order has a default")
    later = sorted(("R3", "R4"), key=lambda f: -count[f])
    out.append(
        f"  order     R1 (the storage; {count['R1']} classes), "
        + ", ".join(f"{f} ({count[f]})" for f in later)
    )
    r2 = [
        f"{name} on {host} at {width} bits"
        for host, width in keys
        for name, got in chosen[(host, width)].items()
        if got and got[0] == "R2"
    ]
    out.append(
        "  r2        "
        + (f"a default, behind its batch guard: {'; '.join(r2)}" if r2 else "nowhere a default")
    )
    return "\n".join(out) + "\n"


# ---- The self-test. ------------------------------------------------------------------------------

COMMIT = "c0" * 20
COMMAND = (
    "mvn -Pjmh test-compile exec:exec -Djmh.args='NanosFormsBenchmark|NanosWiderFormsBenchmark'"
)


def sample(host, width, run, times=None, allocs=None, commit=COMMIT, drop=()):
    """The text of a made-up results file, in the layout of JMH and of vechrono's bench/record.py.
    A loop takes 1 ns if it is a vector loop and 4 ns if it is scalar, or what `times` says."""
    lines = [
        "# What and why: made up",
        f"# Host: {host}",
        f"# CPU: the CPU of {host}, 4 threads",
        f"# Vectors: MaxVectorSize={width // 8} UseAVX=2",
        f"# Commit: {commit} (main)",
        f"# Run: https://github.com/vecbricks/vechrono/actions/runs/{run}",
        "# JDK: made up",
        f"# Command: {COMMAND}",
        "#",
        "# Benchmark: io.github.vecbricks.vechrono.NanosFormsBenchmark.addParts",
        "Iteration   1: 9.000 ns/op",
        "",
        f"{'Benchmark':<70}  Mode  Cnt   Score    Error   Units",
    ]
    for benchmark, loops in LOOPS.items():
        for loop in (loop for loop in loops if loop not in drop):
            time = (times or {}).get(loop, 4.0 if loop.endswith("Scalar") else 1.0)
            alloc = (allocs or {}).get(loop, "\u2248 10\u207b\u2075       ")
            alloc = f"{alloc:.3f} \u00b1  0.001" if isinstance(alloc, float) else alloc
            for metric, score, unit in (
                ("", f"{time:.3f} \u00b1  0.004", "ns/op"),
                (":gc.alloc.rate", "0.003 \u00b1  0.001", "MB/sec"),
                (ALLOCATED, alloc, "B/op"),
                (":gc.count", "\u2248 0        ", "counts"),
            ):
                name = f"{benchmark}.{loop}{metric}"
                lines.append(f"{name:<70}  avgt   10  {score}  {unit:>6}")
    return "\n".join([*lines, "# Load at end: 1.00 1.00 1.00"]) + "\n"


def six(**changes):
    """The study's six files, as names and texts, f1 to f6, each with its `changes`."""
    plan = [("epyc7763", 256), ("epyc7763", 128), ("epyc9v74", 512)]
    files = []
    for i, (host, width) in enumerate((host, width) for host, width in plan for _ in range(2)):
        given = dict({"host": host, "width": width, "run": 101 + i}, **changes.get(f"f{i + 1}", {}))
        files.append((f"f{i + 1}.txt", sample(**given)))
    return files


def flat(ns, **changes):
    return dict({op: ns for ops in CLASSES.values() for op in ops}, **changes)


def made_up(forms, host="epyc7763", width=256, scalar=4.0, narrow=None, drop=(), arrive=None):
    """Rows over Spark's parts: {form: {operation: ns}} for the vector loops, the scalar loops of
    R1 and R2 at `scalar` times those, `narrow` ns for R1's narrow choice; `arrive` the times of
    the loops over the other arrivals, {(arrival, form, operation): ns}. The loops over Spark's
    parts in `drop`, each its form, operation and body, have no row."""
    loops = {}
    for form, times in forms.items():
        for op, ns in times.items():
            if form != "R2" or any(op in CLASSES[name] for name in R2_CLASSES):
                loops[("R1", form, op, "vector")] = ns
                if form in ("R1", "R2"):
                    loops[("R1", form, op, "scalar")] = ns * scalar
    if narrow:
        loops[("R1", "R1", "choose", "narrow")] = narrow
    loops.update({(*key, "vector"): ns for key, ns in (arrive or {}).items()})
    rows = []
    for (arrival, form, op, body), ns in loops.items():
        if arrival == "R1" and (form, op, body) in drop:
            continue
        values = [host, width, form, arrival, op, body, ns, ns, ns, 0.0, f"{op} {form} {body}"]
        rows.append(dict(zip(HEADER, [*values, "a", "b", COMMIT])))
    return rows


R1 = flat(2.0)
BASE = {"R1": R1, "R3": flat(3.0), "R4": flat(3.0), "R2": flat(3.0)}
CLOCK4 = flat(3.0, hour=0.5, second=0.5)
# The tables of VARKA-662.md 4.10 that still apply, by its names, and then the ones of section 7 of
# VARKA-662-PARTS.md: the rows, and texts that the rule's output holds, or with a ! does not. N, S
# and P2 are not as 4.10 has them: a loop that 4.10 marks as a fallback has no row here, so S has
# another outcome, no default for want of vector loops where 4.10 names a scalar body.
CASES = {
    "1": (
        made_up(BASE),
        "default   compare   R1 2.000 wins; R3 3.000 (1.50 times), R4 3.000 (1.50 times), "
        "R2 3.000 (1.50 times)\n",
        "default   clock     R1 2.000 wins; R3 3.000 (1.50 times), R4 3.000 (1.50 times)\n",
        "  project   clock     R1 (epyc7763 at 256 bits)\n",
        "  order     R1 (the storage; 9 classes), R3 (0), R4 (0)\n",
        "  r2        nowhere a default\n",
        "!scalar  ",
        "!apart",
    ),
    "2": (
        made_up({"R1": R1, "R3": flat(2.2, hour=1.25, second=1.25), "R4": flat(3.0)}),
        "clock     R3 1.250 wins; R1 2.000 (1.60",
        "date      R1 2.000 first of a tie of R1, R3;",
    ),
    "3": (
        made_up(dict(BASE, R4=flat(3.0, hour=0.5, second=0.6, year=1.0, truncate=0.8))),
        "clock     R4 0.548 wins",
        "  order     R1 (the storage; 6 classes), R4 (3), R3 (0)\n",
    ),
    "4": (
        made_up(
            dict(BASE, R2=flat(2.4)),
            arrive={("R2", "R2", "less"): 1.0, ("R2", "R1", "less"): 3.0},
        ),
        "compare   R1 2.000 first of a tie of R1, R2; ",
        "arriving  compare   as R2: R2 1.000, R1 3.000: R2 wins, 3.00 times as fast\n",
        "arriving  chain     as R2: undecided: no data for R2, R1\n",
    ),
    "5": (
        made_up({"R1": R1, "R3": flat(2.2, year=1.1), "R4": flat(3.0, year=1.0)}),
        "date      R3 1.100 first of a tie of R3, R4; ",
    ),
    "7": (
        made_up({"R1": R1, "R3": flat(2.5), "R4": flat(2.4)}),
        "clock     R1 2.000 first of a tie of R1, R3, R4; ",
        "compare   undecided: no data for R2; R1 2.000, R3 2.500, R4 2.400\n",
    ),
    "8": (
        made_up(dict(BASE, R2=flat(3.0, less=1.0, choose=1.6))),
        "compare   R2 1.000 wins; R1 2.000 (2.00 times), R3 3.000 (3.00 times), R4 3.000 "
        f"(3.00 times); {R2_RANGE}; of the forms that hold every value: R1\n",
        "choice    R1 2.000 first of a tie of R1, R2; ",
        "  r2        a default, behind its batch guard: compare on epyc7763 at 256 bits\n",
    ),
    "A": (
        made_up(dict(BASE, R3=flat(2.2, hour=1.5, second=1.5, less=2.8))),
        "clock     R3 1.500 wins",
        "compare   R1 2.000 wins; ",
    ),
    "B2": (
        made_up(dict(BASE, R3=flat(1.6))),
        "clock     R1 2.000 first of a tie of R1, R3; R3 1.600 (0.80 times)",
    ),
    "N": (
        made_up(dict(BASE, R3=flat(1.0)), drop=[("R3", "hour", "vector")]),
        "default   clock     undecided: no data for R3; R1 2.000, R4 3.000\n",
        "date      R3 1.000 wins",
    ),
    "Z": (
        made_up({f: {op: ns for op, ns in t.items() if op != "zone"} for f, t in BASE.items()}),
        "default   zone      undecided: no data for R1, R3, R4\n",
        "  project   zone      undecided: no reading of the order has a default\n",
    ),
    "D": (
        made_up(dict(BASE, R4=CLOCK4)) + made_up(dict(BASE, R3=CLOCK4), width=128),
        "clock     R4 0.500 wins",
        "clock     R3 0.500 wins",
        "project   clock     R4 ",
    ),
    "E": (
        made_up(BASE, arrive={("R2", "R2", "chain"): 1.5, ("R2", "R1", "chain"): 6.0}),
        "arriving  chain     as R2: R2 1.500, R1 6.000: R2 wins, 4.00 times as fast\n",
    ),
    # R2 is a candidate only where it has loops, so its rows elsewhere, which no file has, change
    # nothing.
    "Q": (
        made_up(BASE)
        + [
            dict(r, form="R2", ns=0.5)
            for r in made_up({"R1": R1})
            if not any(r["operation"] in CLASSES[name] for name in R2_CLASSES)
        ],
        "clock     R1 2.000 wins; R3 3.000 (1.50 times), R4 3.000 (1.50 times)\n",
        "  r2        nowhere a default\n",
    ),
    # A scalar or a narrow loop never stands for a form for want of its vector loop.
    "S": (
        made_up(dict(BASE, R2=flat(3.0, less=1.0)), drop=[(f, "less", "vector") for f in ORDER]),
        "default   compare   undecided: no data for R1, R3, R4, R2\n",
        "!scalar  ",
    ),
    "S2": (
        made_up(BASE, scalar=0.7),
        "clock     R1 scalar 1.400 wins; R3 3.000 (2.14 times)",
        "scalar    clock     the scalar loop stands for R1: its vector loop takes 1.43 times",
    ),
    "S3": (made_up(BASE, scalar=0.8), "clock     R1 2.000 wins; ", "!scalar  "),
    "P1": (
        made_up(BASE)
        + made_up(dict(BASE, R4=flat(1.0)), "xeon8573c", 512)
        + made_up(dict(BASE, R3=flat(1.0)), "epyc9v74", 512),
        "one: epyc9v74 at 512 bits; xeon8573c at 512 bits; epyc7763 at 256 bits\n",
        "  project   clock     R3 (epyc9v74 at 512 bits)\n",
        "  order     R1 (the storage; 0 classes), R3 (9), R4 (0)\n",
    ),
    "P2": (
        made_up(dict(BASE, R4=flat(1.0)))
        + made_up(
            dict(BASE, R3=flat(1.0)),
            "epyc9v74",
            512,
            drop=[("R1", "hour", "vector")],
        ),
        "clock     undecided: no data for R1; R3 1.000, R4 3.000\n",
        "  project   clock     R4 (epyc7763 at 256 bits)\n",
        "  project   date      R3 (epyc9v74 at 512 bits)\n",
        "  order     R1 (the storage; 0 classes), R3 (8), R4 (1)\n",
    ),
    "P3": (
        made_up(BASE, width=128),
        "the project's defaults: none, for want of a reading at 512 bits or of the epyc7763",
    ),
    "a narrow choice, the faster by the band": (
        made_up(BASE, narrow=1.5),
        "choice    R1 narrow 1.500 wins; ",
    ),
    "a narrow choice without the other vector loop": (
        made_up(BASE, narrow=0.5, drop=[("R1", "choose", "vector")]),
        "choice    undecided: no data for R1; R3 3.000, R4 3.000, R2 3.000\n",
    ),
    "a narrow choice inside the band": (
        made_up(BASE, narrow=1.6),
        "choice    R1 2.000 wins; ",
        "!narrow",
    ),
    "a narrow choice at 128 bits, which is the vector loop": (
        made_up(BASE, narrow=1.0, width=128),
        "choice    R1 2.000 wins; ",
        "!narrow",
    ),
    "a scalar choice inside the band of the narrow one": (
        made_up(BASE, narrow=1.6, scalar=0.75),
        "choice    R1 2.000 first of a tie of R1, R2; ",
        "compare   R1 scalar 1.500 wins; ",
    ),
    "values that arrive as R3 and R4": (
        made_up(
            BASE,
            arrive={
                ("R3", "R3", "less"): 2.0,
                ("R3", "R1", "less"): 1.0,
                ("R4", "R4", "less"): 1.0,
                ("R4", "R1", "less"): 1.2,
            },
        ),
        "arriving  compare   as R3: R3 2.000, R1 1.000: R1 wins, 2.00 times as fast\n",
        "arriving  compare   as R4: R4 1.000, R1 1.200: a tie, which goes to R1\n",
    ),
}

# What `tabulate` refuses: the files, and a part of its message.
REFUSED = {
    "a file with a loop missing": (six(f1={"drop": ["zoneDays"]}), "no allocation of zoneDays"),
    "a file with a loop it does not know": (
        [(n, t.replace("k.lessParts ", "k.lessPartz ")) for n, t in six()],
        "not of the study: NanosFormsBenchmark.lessPartz",
    ),
    "a loop in the other benchmark": (
        [
            (n, t.replace("NanosFormsBenchmark.addParts", "NanosWiderFormsBenchmark.addParts"))
            for n, t in six()
        ],
        "not of the study: NanosWiderFormsBenchmark.addParts",
    ),
    "a row that JMH could not score": (
        [(n, t.replace("4.000 \u00b1", "NaN \u00b1")) for n, t in six()],
        "a row that cannot be read",
    ),
    "a row given twice": (
        [(n, re.sub(r"(\S+copyParts .*\n)", r"\1\1", t)) for n, t in six()],
        "given twice",
    ),
    "another unit": ([(n, t.replace(" ns/op", " us/op")) for n, t in six()], "or no ns/op"),
    "a table with parameters": (
        [(n, t.replace("  Mode ", "  (size)  Mode ")) for n, t in six()],
        "no table without params",
    ),
    "a run that did not end": (
        [(n, t.replace("# Load at end", "# Load")) for n, t in six()],
        "it lacks Load at end",
    ),
    "files of two commits": (six(f6={"commit": "d1" * 20}), "files of 2 commits"),
    "a pair on two CPUs": (
        six(f2={"host": "epyc9v45"}),
        "epyc7763 at 256 bits takes two runs and has 1: f1.txt",
    ),
    "a pair on two JDKs": (
        [(n, t.replace("JDK: made up", "JDK: other") if n == "f3.txt" else t) for n, t in six()],
        "the two runs of epyc7763 at 128 bits differ in JDK: f3.txt: other and f4.txt: made up",
    ),
    "a run without its pair": (six()[:5], "epyc9v74 at 512 bits takes two runs and has 1"),
    "a width without a file": (six()[:4], "no reading at 512 bits"),
    "two widths without a file": (six()[2:4], "no reading at 256 and 512 bits"),
    "three runs at one width": (
        six() + [("f7.txt", sample("epyc7763", 256, 107))],
        "epyc7763 at 256 bits takes two runs and has 3",
    ),
    "one run given twice": (six(f2={"run": 101}), "one run is given twice"),
    "a tenth of a byte a value in the first run alone": (
        six(f1={"allocs": {"zoneDays": 0.1}}),
        "as it is written. Bytes a value:\n  f1.txt, 256 bits: zoneDays 0.100",
    ),
    "fallbacks at two widths": (
        six(
            f4={"allocs": {"lessParts": 24.0, "addParts": 12.0}},
            f5={"allocs": {"chainOneLong": 36.0}},
        ),
        ":\n  f4.txt, 128 bits: lessParts 24.000, addParts 12.000"
        "\n  f5.txt, 512 bits: chainOneLong 36.000",
    ),
}

# Each fault, planted in the part of this file above the self-test, must fail a check below.
FAULTS = (
    ("BAND = 1.3 ", "BAND = 1.01 "),
    ("BAND = 1.3 ", "BAND = 1.6 "),
    ("FALLBACK = 0.1\n", "FALLBACK = 0.11\n"),
    ("alloc >= FALLBACK", "alloc > FALLBACK"),
    ('for loop, alloc in r["allocs"].items()', "for loop, alloc in ()"),
    ("    refuse_fallbacks((r[", "    list((r["),
    ("alloc = max(", "alloc = min("),
    ("body, min(run1, run2)]", "body, max(run1, run2)]"),
    ("return FORMS[m[2]], FORMS[m[1]], ", "return FORMS[m[1]], FORMS[m[2]], "),
    ('FORMS[m[4] or "Parts"]', "FORMS[m[4] or m[2]]"),
    ("width=8 * int(size[1])", "width=int(size[1])"),
    ("if loop not in LOOPS.get(benchmark, ()):", "if False:"),
    ("if loop not in times or loop not in allocs]", "if False]"),
    ("if not m:\n            raise", "if not m:\n            continue\n            raise"),
    ("unit != wanted or ", ""),
    ("loop in into or ", ""),
    ('if len({r["Run"] for r in runs}) < len(runs):', "if False:"),
    ('if len(commits := {r["commit"] for r in runs}) > 1:', "if commits := False:"),
    ("if len(pair) != 2:", "if len(pair) < 2:"),
    ("if width not in widths]", "if False]"),
    ('(r["Host"], r["width"]) == (host, width)]', 'r["width"] == width]'),
    ('body == "narrow" and width == 128', "False"),
    ("if pair[0][field] != pair[1][field]:", "if False:"),
    ("None if None in times else", "1.0 if None in times else"),
    ('ORDER = ("R1", "R3", "R4", "R2")', 'ORDER = ("R2", "R1", "R4", "R3")'),
    ('(("R2",) if name in R2_CLASSES else ())', '("R2",)'),
    ('(("R2",) if name in R2_CLASSES else ())', "()"),
    ("if lacking:", "if False:"),
    ('if form == "R2":', "if False:"),
    (
        "ratio = ratios[(arrival, name)] = first[0] / own[0]",
        "ratio = ratios[(arrival, name)] = own[0] / first[0]",
    ),
    ("elif 1 / ratio >= BAND:", "elif False:"),
    (
        "[k for k in keys if k[1] == 512] + [k for k in keys if k == (RUNNER, 256)]",
        "[k for k in keys if k == (RUNNER, 256)] + [k for k in keys if k[1] == 512]",
    ),
    ("key=lambda f: -count[f]", "key=lambda f: count[f]"),
    ('r["run2"]) / min(', 'r["run2"]) * min('),
    ("if scalar and all(", "if False and all("),
    ("for time in (vector, narrow) if time", "for time in (vector,) if time"),
    ("time / scalar >= BAND", "time > scalar"),
    (
        "if not vector:\n        return None",
        "if not vector:\n        return scalar and (scalar, 'scalar')",
    ),
    (
        "if not vector:\n        return None",
        "if not vector:\n        return narrow and (narrow, 'narrow')",
    ),
    ("if narrow and ", "if False and "),
    ("vector / narrow >= BAND", "vector > narrow"),
)


def refusal(given, reader=tabulate):
    try:
        reader(given)
        return "not refused"
    except Refused as e:
        return str(e)


def failures():
    """The checks that fail, over made-up files and tables."""
    failed = []

    def check(what, got, want):
        if got != want:
            failed.append(f"{what}: got {got!r}, want {want!r}")

    check("the loops", [len(loops) for loops in LOOPS.values()], [36, 38])
    for loop, want in {
        "choosePartsNarrow": ("R1", "R1", "choose", "narrow"),
        "chainOneLongScalar": ("R2", "R1", "chain", "scalar"),
        "secondSeconds": ("R3", "R1", "second", "vector"),
        "lessPartsFromDays": ("R1", "R4", "less", "vector"),
        "chainOneLongFromOneLong": ("R2", "R2", "chain", "vector"),
        "convertSecondsToOneLong": ("R2", "R3", "convert", "vector"),
    }.items():
        check(loop, meaning(loop), want)
    check("the meanings differ", len({meaning(x) for loops in LOOPS.values() for x in loops}), 74)

    # From files to the rule, by way of the table's text.
    f1 = {"times": {"hourParts": 0.8}, "allocs": {"lessDays": 0.099}}
    files = six(f1=f1, f2={"times": {"hourParts": 1.2}})
    text = render(tabulate(files))
    rows = read_table(text)
    check("the table reads back", render(rows), text)
    check("the files' order is nothing", render(tabulate(files[::-1])), text)
    check("the rows", len(rows), 3 * 74)
    at = {(r["width"], r["loop"]): r for r in rows}
    row = [at[(256, "hourParts")][column] for column in HEADER]
    want = ["epyc7763", 256, "R1", "R1", "hour", "vector", 0.8, 0.8, 1.2, 0.0, "hourParts"]
    check("a row", row, want + ["f1.txt", "f2.txt", COMMIT])
    check("under the limit in one run", at[(256, "lessDays")]["alloc"], 0.099)
    held = rule(rows)
    for want in (
        "  apart     hourParts: its two runs gave 0.800 and 1.200\n",
        "chain     R1 1.000 first of a tie of R1, R3, R4, R2; ",
    ):
        check(want, want in held or held, True)

    # A second CPU at a width has its own pair, its own rows and its own default.
    more = [("f7.txt", sample("xeon8573c", 512, 107)), ("f8.txt", sample("xeon8573c", 512, 108))]
    got = rule(tabulate(files + more))
    for want in ("epyc9v74 at 512 bits\n", "xeon8573c at 512 bits\n"):
        check(f"two CPUs at one width: {want!r}", want in got or got, True)

    # A fallback is refused alike in every loop, and in a table that is given to the rule.
    every = {loop: 1.0 for loops in LOOPS.values() for loop in loops}
    got = refusal(six(f3={"allocs": every}))
    check("every loop", [x for x in every if f" {x} 1.000" not in got], [])
    check("one line a file", got.splitlines()[1].split(" copyParts")[0], "  f3.txt, 128 bits:")
    for loop in ("lessParts", "lessOneLong", "lessSeconds", "lessDays", "lessPartsScalar"):
        fell = [dict(r, alloc=1.0) if r is at[(256, loop)] else r for r in rows]
        got = refusal(render(fell), read_table)
        check(
            f"a table with a fallback of {loop}",
            got.split("value:")[1:],
            [f"\n  epyc7763, 256 bits: {loop} 1.000"],
        )

    got = refusal(render([r for r in rows if r["width"] != 512]), read_table)
    check("a table without a width", got, "no reading at 512 bits")

    for name, (files, want) in REFUSED.items():
        got = refusal(files)
        check(name, want in got or got, True)
    for name, (rows, *texts) in CASES.items():
        got = rule(rows)
        for want in texts:
            found = want.lstrip("!") in got
            check(f"table {name}: {want!r} in\n{got}", found, not want.startswith("!"))
    return failed


def unseen():
    """The planted faults that no check sees."""
    with open(__file__, encoding="utf-8") as f:
        tool, title, tests = f.read().partition("# ---- The self-test. ")
    out = []
    for old, new in FAULTS:
        if tool.count(old) != 1:
            out.append(f"the fault's line is there {tool.count(old)} times: {old!r}")
            continue
        scope = {"__name__": "planted", "__file__": __file__}
        exec(compile(tool.replace(old, new) + title + tests, "planted", "exec"), scope)
        try:
            seen = scope["failures"]()
        except Exception as e:  # a fault that stops the tool is seen too
            seen = [repr(e)]
        if not seen:
            out.append(f"no check sees the fault {old!r} made {new!r}")
    return out


def selftest():
    problems = failures() or unseen()
    for problem in problems:
        print(f"varka_nanos_costs selftest: {problem}")
    if not problems:
        print(f"varka_nanos_costs selftest: ok ({len(FAULTS)} planted faults seen)")
    return 1 if problems else 0


# ---- The command line. ---------------------------------------------------------------------------


def read(name, vechrono):
    """A results file's name and text, by its path or out of vechrono's git."""
    if re.fullmatch(r"\w[\w./-]*:bench/results/[\w.-]+", name) and not os.path.exists(name):
        done = subprocess.run(["git", "-C", vechrono, "show", name], capture_output=True)
        if done.returncode != 0:
            raise Refused(f"{name}: {done.stderr.decode().strip()}")
        return os.path.basename(name), done.stdout.decode()
    with open(name, encoding="utf-8") as f:
        return os.path.basename(name), f.read()


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--selftest", action="store_true", help="run the tool's own checks")
    commands = parser.add_subparsers(dest="command")
    for command in ("table", "check", "rule"):
        sub = commands.add_parser(command)
        sub.add_argument("--table", default=os.path.join(ROOT, TABLE), help="the cost table's path")
        if command in ("table", "check"):
            sub.add_argument("files", nargs="+", metavar="FILE")
            beside = os.path.join(os.path.dirname(ROOT), "vechrono")
            sub.add_argument("--vechrono", default=beside, help="a clone of vecbricks/vechrono")
    args = parser.parse_args()
    if args.selftest:
        return selftest()
    if not args.command:
        parser.error("a command or --selftest is required")
    try:
        if args.command == "rule":
            with open(args.table, encoding="utf-8") as f:
                sys.stdout.write(rule(read_table(f.read())))
            return 0
        text = render(tabulate([read(name, args.vechrono) for name in args.files]))
        if args.command == "table":
            os.makedirs(os.path.dirname(os.path.abspath(args.table)), exist_ok=True)
            with open(args.table, "w", encoding="utf-8") as f:
                f.write(text)
            print(f"wrote {args.table}")
            return 0
        with open(args.table, encoding="utf-8") as f:
            if f.read() == text:
                return 0
        raise Refused(f"{args.table} is not the table of these files; `table` writes it")
    except (Refused, OSError) as e:
        print(f"varka_nanos_costs: {e}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
