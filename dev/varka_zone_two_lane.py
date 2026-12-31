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
# The record of which zone conversions an x86 host with two 64-bit lanes keeps
# as kernels and which it leaves to the row path (VARKA-689).
#
#   dev/varka_zone_two_lane.py --render RESULTS...   # print the record of these runs
#   dev/varka_zone_two_lane.py --check [RECORD]      # the record is what its runs give
#   dev/varka_zone_two_lane.py --ratios RESULTS...   # the five lines of any runs, no record
#   dev/varka_zone_two_lane.py --selftest
#
# A run is a results file of one of the timestamp baselines, measured at 128
# bits with every conversion fused and its steps written with no mask, and the
# provenance file beside it, which must name its workflow run, the CPU, the
# width and the two options that make it so, and may not say that sections of
# the file are of another run. Two files of one benchmark that name one
# workflow run are one run, so --render refuses them: a copy of a run is no
# second run. Each section must be noted in its file as timing a kernel, or,
# over ten years, which no kernel of a two-lane host covers, as timing the
# fallback. A section belongs to a form by its title. A section's ratio is the
# least best time of `spark row path (varka off)` over the least best time of
# `varka on`, each taken over the runs that hold the section. A form is
# refused when one of its sections reads under THRESHOLD percent, and kept
# otherwise: no other input, and no judgement. The ratio is whole percents,
# rounded down, so the number printed is the number compared.
#
# A record is of RUNS runs or more of every section, and of exactly the sections
# of SECTIONS: --render refuses anything else, and so does --check, which renders
# the record again from the runs it names and compares. --check holds the record to
# its runs and nothing else to the record.
# --ratios prints the same five lines for any runs, one run of an Arm host
# included, and holds them to nothing.

import pathlib
import re
import sys

THRESHOLD = 95  # percent of the row path's rate; under it a form is refused
RUNS = 2  # the least count of runs that hold each section of a record
RECORD = "sql/varka/plans/m9/results/VARKA-689-two-lanes.txt"
DST = "America/Los_Angeles"
FIXED = "+01:00"
# The first kernels of each conversion (VARKA-657, VARKA-690), as a section's title shows them.
FORMS = {
    "hour(ts)": "TO_LOCAL",
    "minute(ts)": "TO_LOCAL",
    "second(ts)": "TO_LOCAL",
    "CAST(ts AS DATE)": "TO_LOCAL",
    "CAST(ntz AS TIMESTAMP)": "EARLIER",
    "CAST(d AS TIMESTAMP)": "GAP_END",
    "ts + INTERVAL '1' DAY": "KEPT",
}
# The sections of each form: a kernel in four data sets under DST and in one under FIXED,
# each with and without nulls (VARKA-655). The sum of a day under FIXED reads no zone, so it is
# a section of no form.
SECTIONS = {"TO_LOCAL": 32, "EARLIER": 8, "GAP_END": 8, "KEPT": 8, "FIXED": 12}
ORDER = list(SECTIONS)
NOT_MEASURED = "not measured"
# What a run's provenance file must say: the CPU, the width, the refusal turned off, and the
# steps with no mask, which C2 compiles at two lanes where it compiles no masked one
# (VARKA-689.md 0.4).
CPU = "AMD EPYC 7763"
WIDTH = "-XX:MaxVectorSize=16"
REFUSAL_OFF = "-Dspark.sql.codegen.varka.declineTwoLaneConditions=false"
NO_MASK = "-Dspark.sql.codegen.varka.emit.zoneStepMask=false"
# Notes of a results file and of a provenance (VarkaSqlBenchmarkBase, benchmark.yml).
KERNEL = re.compile(r"^(TIMESTAMP .*): fuses whole on the varka on arm, so it times a kernel there")
FALLBACK = re.compile(r"^(TIMESTAMP .*): fuses whole on .* so it times the fallback there")
MAY_FALL_BACK = ", ten years in no order, "
SPLICED = re.compile(r"^\s*(?:spliced:|sections:(?!.*not spliced))", re.MULTILINE)
RULE = re.compile(r"^={20,}\s*$")
ROW = re.compile(r"^(.*?)\s+(\d+)\s+(\d+)\s+(\d+)\s+([\d.]+)\s+([\d.]+)\s+([\d.]+)X\s*$")
OFF, ON = "spark row path (varka off)", "varka on"
HEADER = [
    "# The zone conversions at two 64-bit lanes on x86 (VARKA-689): kept as kernels, or",
    "# refused and left to the row path. Rendered by dev/varka_zone_two_lane.py --render",
    "# from the runs named below, and held to them by its --check. A form is refused when",
    "# a section of it reads under 0.%02d times the row path's rate, by the least best" % THRESHOLD,
    "# time of each arm over the runs. The runs ask for steps with no mask. A",
    "# verdict is of the runs named here and of their day: nothing measures again on a",
    "# schedule, so `refused` does not say that a form loses today (VARKA-689.md 4.10).",
]
COLUMNS = "# form\tverdict\tsections\tleast ratio\tthe section of the least ratio"


def form_of(title):
    """The form a section's title decides, or None.

    >>> form_of("TIMESTAMP hour(ts), America/Los_Angeles, a week, no nulls")
    'TO_LOCAL'
    >>> form_of("TIMESTAMP CAST(d AS TIMESTAMP), +01:00, a year in no order, no nulls")
    'FIXED'
    >>> form_of("TIMESTAMP ts + INTERVAL '1' DAY, +01:00, a year in no order, no nulls") is None
    True
    >>> form_of("TIMESTAMP hour(ts), UTC, a year in no order, no nulls") is None
    True
    >>> form_of("TIMESTAMP_NTZ twin hour(ntz), a year in no order, no nulls") is None
    True
    >>> form_of("TIMESTAMP year(ts), America/Los_Angeles, a year in no order, no nulls") is None
    True
    """
    if not title.startswith("TIMESTAMP "):
        return None
    for shown, form in FORMS.items():
        if title.startswith("TIMESTAMP " + shown + ", " + DST + ", "):
            return form
        if form != "KEPT" and title.startswith("TIMESTAMP " + shown + ", " + FIXED + ", "):
            return "FIXED"
    return None


def sections(text):
    """{title: (best off, best on)} of a results file's text, in milliseconds."""
    out, lines = {}, text.splitlines()
    i = 0
    while i + 2 < len(lines):
        if RULE.match(lines[i]) and RULE.match(lines[i + 2]):
            title = lines[i + 1].strip()
            best = {}
            j = i + 3
            while j < len(lines) and not RULE.match(lines[j]):
                m = ROW.match(lines[j])
                if m and m.group(1).strip() in (OFF, ON):
                    best[m.group(1).strip()] = int(m.group(2))
                j += 1
            if OFF in best and ON in best:
                out[title] = (best[OFF], best[ON])
            i = j
        else:
            i += 1
    return out


def last_of(options, wanted):
    """Whether the option WANTED is given and its last value, the one a JVM takes, is WANTED's.

    >>> last_of("-Da=1 -XX:MaxVectorSize=16", WIDTH)
    True
    >>> last_of("-XX:MaxVectorSize=16 -XX:MaxVectorSize=32", WIDTH)
    False
    """
    name = wanted.split("=", 1)[0] + "="
    given = [o for o in options.split() if o.startswith(name)]
    return given[-1:] == [wanted]


def measured(provenance):
    """The line a record holds for a run's provenance text; ValueError if it is no reading.

    >>> ok = "commit: a1 (b)\\ncpu:   AMD EPYC 7763 64-Core Processor\\n"
    >>> ok += "inputs: jdk=25 extra-java-options="
    >>> all_on = " ".join([WIDTH, REFUSAL_OFF, NO_MASK])
    >>> measured(ok + all_on + "\\n") == "AMD EPYC 7763 64-Core Processor, a1, " + all_on
    True
    >>> measured(ok + all_on + "\\nsections: x (the rest of the file is as committed)\\n")
    Traceback (most recent call last):
    ...
    ValueError: sections of the file are of another run
    >>> measured(ok + "-XX:MaxVectorSize=16\\n")
    Traceback (most recent call last):
    ...
    ValueError: the two-lane refusal was not turned off: -XX:MaxVectorSize=16
    """
    cpu, options, commit = "", "", ""
    for line in provenance.splitlines():
        if line.startswith("cpu:"):
            cpu = line[len("cpu:") :].strip()
        if line.startswith("inputs:") and "extra-java-options=" in line:
            options = line.split("extra-java-options=", 1)[1].strip()
        if line.startswith("commit:"):
            commit = (line[len("commit:") :].split() or [""])[0]
    if CPU not in cpu:
        raise ValueError("the CPU is not an %s: %s" % (CPU, cpu or "none named"))
    if not last_of(options, WIDTH):
        raise ValueError("the width is not %s: %s" % (WIDTH, options or "no options"))
    if not last_of(options, REFUSAL_OFF):
        raise ValueError("the two-lane refusal was not turned off: " + options)
    if not last_of(options, NO_MASK):
        raise ValueError("the steps were not written with no mask: " + options)
    if not commit:
        raise ValueError("the provenance names no commit")
    if SPLICED.search(provenance):
        raise ValueError("sections of the file are of another run")
    return ", ".join([cpu, commit, options])


def unlike(text):
    """What in a results file's TEXT is no reading of a kernel on CPU, or None."""
    lines = text.splitlines()
    for i, line in enumerate(lines[:-1]):
        if line.startswith("OpenJDK 64-Bit Server VM") and CPU not in lines[i + 1]:
            return "a section was timed on another CPU: " + lines[i + 1]
    kernel = {m.group(1) for m in map(KERNEL.match, lines) if m}
    fallback = {m.group(1) for m in map(FALLBACK.match, lines) if m}
    for title in sections(text):
        by_design = title in fallback and MAY_FALL_BACK in title
        if form_of(title) and title not in kernel and not by_design:
            return "no kernel is noted for the section " + title
    return None


def run_of(provenance):
    """The benchmark and the workflow run a provenance text names; ValueError if it names no run.

    >>> run_of("benchmark: *.B\\nrun:         https://github.com/o/r/actions/runs/7\\n")
    '*.B in https://github.com/o/r/actions/runs/7'
    >>> run_of("run:\\ncpu: AMD EPYC 7763\\n")
    Traceback (most recent call last):
    ...
    ValueError: the provenance names no run
    """
    named = dict(line.split(":", 1) for line in provenance.splitlines() if ":" in line)
    if named.get("run", "").strip():
        return "%s in %s" % (named.get("benchmark", "").strip(), named["run"].strip())
    raise ValueError("the provenance names no run")


def ratios(texts):
    """{form: [(percent, title, runs that hold the title)], least first} of results texts."""
    best, held = {}, {}
    for text in texts:
        for title, (off, on) in sections(text).items():
            old = best.get(title)
            best[title] = (off, on) if old is None else (min(old[0], off), min(old[1], on))
            held[title] = held.get(title, 0) + 1
    forms = {f: [] for f in ORDER}
    for title, (off, on) in best.items():
        form = form_of(title)
        if form is not None:
            forms[form].append(((100 * off) // max(on, 1), title, held[title]))
    return {f: sorted(rows) for f, rows in forms.items()}


def form_lines(forms):
    """One line a form of ORDER; a form with no section reads `-`."""
    lines = []
    for form in ORDER:
        rows = forms[form]
        if not rows:
            lines.append("\t".join([form, "-", "0", "-", "no section"]))
            continue
        percent, title, _ = rows[0]
        verdict = "refused" if percent < THRESHOLD else "kept"
        shown = "%d.%02d" % divmod(percent, 100)
        lines.append("\t".join([form, verdict, str(len(rows)), shown, title]))
    return lines


def render(runs):
    """The record's text for {path: (results text, provenance text)} runs, in the order given.

    ValueError where the runs are no reading: a run on another CPU or with other options, a file
    whose sections are not all of its run or have no kernel, two files of one run, a form whose
    count of sections is not SECTIONS', a section that fewer than RUNS runs hold.
    """
    lines, named = list(HEADER), {}
    for path, (text, provenance) in runs.items():
        try:
            problem = unlike(text)
            if problem:
                raise ValueError(problem)
            lines += ["# runs: " + path, "#   on " + measured(provenance)]
            run = run_of(provenance)
        except ValueError as e:
            raise ValueError("%s: %s" % (path, e)) from None
        if run in named:
            raise ValueError("%s and %s are one run, %s: measure again" % (named[run], path, run))
        named[run] = path
    forms = ratios([text for text, _ in runs.values()])
    for form in ORDER:
        rows = forms[form]
        if len(rows) != SECTIONS[form]:
            raise ValueError(
                "the runs hold %d sections of %s, not %d: measure every class"
                % (len(rows), form, SECTIONS[form])
            )
        for _, title, count in rows:
            if count < RUNS:
                raise ValueError(
                    "%d run holds the section %s, not %d: measure its class again"
                    % (count, title, RUNS)
                )
    return "\n".join(lines + [COLUMNS] + form_lines(forms)) + "\n"


def provenance_of(results):
    """The provenance file beside a results file."""
    name = results.name
    if not name.endswith("-results.txt"):
        raise ValueError("not a results file: " + name)
    return results.with_name(name[: -len("-results.txt")] + "-provenance.txt")


def read_run(results):
    """(results text, provenance text) of a results file; ValueError if either is missing."""
    provenance = provenance_of(results)
    for file in (results, provenance):
        if not file.is_file():
            raise ValueError("no such file: %s" % file)
    return results.read_text(encoding="utf-8"), provenance.read_text(encoding="utf-8")


def check(record_path, root):
    """The differences between the record and what its runs render; empty when it holds."""
    if not record_path.is_file():
        return ["no such record: %s" % record_path]
    text = record_path.read_text(encoding="utf-8")
    lines = text.splitlines()
    named = [line[len("# runs: ") :].strip() for line in lines if line.startswith("# runs: ")]
    rows = [line.split("\t") for line in lines if line and not line.startswith("#")]
    problems = []
    if [r[0] for r in rows] != ORDER:
        problems.append("the record's forms are %s, not %s" % ([r[0] for r in rows], ORDER))
    for r in rows:
        if len(r) != 5 or r[1] not in ("kept", "refused"):
            problems.append("not a line of five fields with a verdict: " + "\t".join(r))
    if not named:
        for r in rows:
            if len(r) == 5 and (r[2:4] != ["0", "-"] or not r[4].startswith(NOT_MEASURED)):
                problems.append("a record that names no run is not measured: " + "\t".join(r))
        if [line for line in lines if line.startswith("#")] != HEADER + [COLUMNS]:
            problems.append("the record's header is not this tool's")
        return problems
    runs = {}
    for path in named:
        try:
            runs[path] = read_run(root / path)
        except ValueError as e:
            problems.append("the record names a run that is not committed: %s" % e)
    if problems:
        return problems
    try:
        again = render(runs)
    except ValueError as e:
        return [str(e)]
    if again != text:
        want = again.splitlines()
        for a, b in zip(lines + [""] * len(want), want + [""] * len(lines)):
            if a != b:
                problems.append("record: %s\n  runs:   %s" % (a, b))
    return problems


def selftest():
    import doctest
    import tempfile

    failed = doctest.testmod()[0]
    rule = "=" * 96
    data = ["a week", "a year in time order", "a year in no order", "ten years in no order"]
    titles = []
    for shown in FORMS:
        cells = [(DST, d) for d in data] + [(FIXED, "a year in no order")]
        for zone, d in cells:
            for nulls in ("no nulls", "one row in ten null"):
                titles.append("TIMESTAMP %s, %s, %s, %s" % (shown, zone, d, nulls))
    titles.append("TIMESTAMP hour(ts), UTC, a year in no order, no nulls")
    titles.append("TIMESTAMP_NTZ twin hour(ntz), a year in no order, no nulls")
    cast = "TIMESTAMP CAST(d AS TIMESTAMP), " + DST + ", a week, no nulls"
    plus = "TIMESTAMP ts + INTERVAL '1' DAY, " + DST + ", a week, no nulls"
    fixed = "TIMESTAMP hour(ts), +01:00, a year in no order, no nulls"

    def run(times, leave_out=()):
        parts, notes = [], []
        for title in titles:
            if title in leave_out:
                continue
            off, on = times.get(title, (300, 100))
            ten = MAY_FALL_BACK in title
            end = "declines every batch of its data, so it times the fallback there (0)"
            end = "and its kernel's guard " + end if ten else "so it times a kernel there, not"
            notes.append("%s: fuses whole on the varka on arm, %s" % (title, end))
            head = "%s over 2000000 Arrow-cached rows:  Best Time(ms)   Avg Time(ms)" % title
            parts += [rule, title, rule, "", "OpenJDK 64-Bit Server VM 25", CPU, head, "-" * 80]
            parts += ["%s  %d  %d  3  12.4  80.5  1.0X" % (OFF, off, off + 9)]
            parts += ["%s  %d  %d  5  12.2  81.6  1.0X" % (ON, on, on + 9), "", ""]
        return "\n".join(notes + parts)

    def prov(options, cpu=CPU + " 64-Core Processor", run=2):
        head = "run:         https://github.com/vecbricks/varka/actions/runs/%d\n" % run
        head += "benchmark:   *.B\ncommit:      a1 (master)\n"
        rest = "cpu:         %s\ninputs:      jdk=25 extra-java-options=%s\n" % (cpu, options)
        return head + rest

    fused = " ".join([WIDTH, REFUSAL_OFF, NO_MASK])
    good = prov(fused, run=1)
    again = prov(fused)
    hour = "TIMESTAMP hour(ts), " + DST + ", a week, no nulls"
    one = run({hour: (290, 100), cast: (100, 301), plus: (189, 200), fixed: (95, 100)})
    two = run({hour: (295, 102), cast: (110, 291), plus: (195, 198), fixed: (96, 101)})

    def lines_of(text, prefix):
        return [line for line in text.splitlines() if line.startswith(prefix)]

    def refuses(what, runs, message):
        try:
            render(runs)
        except ValueError as e:
            if message in str(e):
                return 0
            print("selftest: %s was refused with %s" % (what, e))
            return 1
        print("selftest: %s was rendered" % what)
        return 1

    both = {"a-results.txt": (one, good), "b-results.txt": (two, again)}
    got = [line for line in render(both).splitlines() if not line.startswith("#")]
    ntz = "TIMESTAMP CAST(ntz AS TIMESTAMP), " + DST + ", a week, no nulls"
    want = [
        "TO_LOCAL\tkept\t32\t2.90\t" + hour,
        "EARLIER\tkept\t8\t3.00\t" + ntz,
        "GAP_END\trefused\t8\t0.34\t" + cast,
        "KEPT\tkept\t8\t0.95\t" + plus,
        "FIXED\tkept\t12\t0.95\t" + fixed,
    ]
    if got != want:
        print("selftest: rendered\n  " + "\n  ".join(got) + "\nwanted\n  " + "\n  ".join(want))
        failed += 1
    # One run alone reads the sum at 189 / 200, 94 percent, under the threshold: --ratios
    # says refused. Both runs read it at 189 / 198, 95 percent: kept, as it is compared.
    alone = [line for line in form_lines(ratios([one])) if line.startswith("KEPT")]
    if alone != ["KEPT\trefused\t8\t0.94\t" + plus]:
        print("selftest: one run alone read " + repr(alone))
        failed += 1
    # What is no reading is refused: one run, two copies of one run, a run that lacks a
    # section, a form with a section too few, another CPU, the full width, the refusal left on,
    # masked steps, a provenance that names no run.
    failed += refuses("one run", {"a-results.txt": (one, good)}, "1 run holds the section")
    failed += refuses(
        "two copies of one run",
        {"a-results.txt": (one, good), "b-results.txt": (one, good)},
        "a-results.txt and b-results.txt are one run",
    )
    short = run({}, leave_out=(hour,))
    failed += refuses(
        "a run without a section",
        {"a-results.txt": (one, good), "b-results.txt": (short, again)},
        "1 run holds the section " + hour,
    )
    failed += refuses(
        "two runs without a section",
        {"a-results.txt": (short, good), "b-results.txt": (short, again)},
        "the runs hold 31 sections of TO_LOCAL, not 32",
    )
    for what, bad, message in [
        ("another CPU", prov(fused, "Neoverse-N2"), "the CPU is not"),
        ("an Arm file's empty CPU", prov(fused, ""), "the CPU is not"),
        ("the full width", prov(REFUSAL_OFF + " " + NO_MASK), "the width is not"),
        ("the refusal left on", prov(WIDTH + " " + NO_MASK), "the two-lane refusal was not"),
        ("masked steps", prov(WIDTH + " " + REFUSAL_OFF), "the steps were not written with no"),
        ("a run that names no run", again.split("\n", 1)[1], "the provenance names no run"),
    ]:
        runs = {"a-results.txt": (one, good), "b-results.txt": (two, bad)}
        failed += refuses(what, runs, "b-results.txt: " + message)
    # So is a file with a section that no kernel answered, or that another CPU timed, or that
    # was spliced in from another run.
    unfused = one.replace(hour + ": fuses whole", hour + ": was not fused")
    row_path = one.replace("so it times a kernel there", "but the arm times the row path", 1)
    for what, text, provenance, message in [
        ("a section with no kernel", unfused, good, "no kernel is noted for the section " + hour),
        ("a section on the row path", row_path, good, "no kernel is noted for the section"),
        ("a section of another CPU", one.replace(CPU, "Neoverse-N2", 1), good, "another CPU"),
        ("a spliced file", one, good + "spliced: one section\n", "of another run"),
    ]:
        runs = {"a-results.txt": (text, provenance), "b-results.txt": (two, again)}
        failed += refuses(what, runs, message)
    # Two benchmarks of one workflow run are two files to read, not a copy.
    other = good.replace("*.B", "*.C")
    render({"a-results.txt": (one, good), "b-results.txt": (two, other)})
    with tempfile.TemporaryDirectory() as tmp:
        root = pathlib.Path(tmp)

        def write(first, second, provenance=again):
            for name, text, named in (("a", first, good), ("b", second, provenance)):
                (root / (name + "-results.txt")).write_text(text, encoding="utf-8")
                (root / (name + "-provenance.txt")).write_text(named, encoding="utf-8")

        write(one, two)
        record = root / "record.txt"
        record.write_text(render(both), encoding="utf-8")
        if lines_of(record.read_text(encoding="utf-8"), "# runs: ") != [
            "# runs: a-results.txt",
            "# runs: b-results.txt",
        ]:
            print("selftest: the record does not name its two runs")
            failed += 1
        if check(record, root):
            print("selftest: a rendered record does not hold: %s" % check(record, root))
            failed += 1
        # A later reading in which a kept form loses, or a refused form wins, fails the check.
        write(one, two.replace("  195  204", "  150  159"))
        if not any("KEPT\trefused" in p for p in check(record, root)):
            print("selftest: a kept form that starts to lose passed the check")
            failed += 1
        write(one.replace("  301  310", "  90  99"), two.replace("  291  300", "  91  100"))
        if not any("GAP_END\tkept" in p for p in check(record, root)):
            print("selftest: a refused form that starts to win passed the check")
            failed += 1
        # So do a record whose second run is a copy of its first, whose runs lost a section,
        # one of whose runs is gone, runs measured with the refusal on, and a record made of
        # one run.
        write(one, one, good)
        if not any("are one run" in p for p in check(record, root)):
            print("selftest: a record of two copies of one run passed the check")
            failed += 1
        write(one, short)
        if not any("1 run holds the section" in p for p in check(record, root)):
            print("selftest: runs that lost a section passed the check")
            failed += 1
        write(one, two, prov(WIDTH))
        if not any("was not turned off" in p for p in check(record, root)):
            print("selftest: runs with the refusal on passed the check")
            failed += 1
        write(one, two)
        (root / "b-provenance.txt").unlink()
        if not any("is not committed" in p for p in check(record, root)):
            print("selftest: a run without its provenance passed the check")
            failed += 1
        write(one, two)
        text = record.read_text(encoding="utf-8")
        kept = [x for x in text.splitlines() if not x.startswith(("# runs: b-", "#   on "))]
        record.write_text("\n".join(kept) + "\n", encoding="utf-8")
        if not any("1 run holds the section" in p for p in check(record, root)):
            print("selftest: a record made of one run passed the check")
            failed += 1
        unmeasured = [
            "\t".join([f, "kept", "0", "-", NOT_MEASURED + ": fuses there"]) for f in ORDER
        ]
        record.write_text("\n".join(HEADER + [COLUMNS] + unmeasured) + "\n", encoding="utf-8")
        if check(record, root):
            print("selftest: an unmeasured record does not hold: %s" % check(record, root))
            failed += 1
        text = record.read_text(encoding="utf-8")
        for what, bad in [
            ("a ratio", text.replace("\t-\t", "\t1.20\t", 1)),
            ("another header", text.replace("0.95", "0.97")),
        ]:
            record.write_text(bad, encoding="utf-8")
            if not check(record, root):
                print("selftest: an unmeasured record with %s passed the check" % what)
                failed += 1
        if check(root / "none.txt", root) != ["no such record: %s" % (root / "none.txt")]:
            print("selftest: a record that is not there passed the check")
            failed += 1
    print("varka_zone_two_lane selftest: %s" % ("failed" if failed else "ok"))
    return 1 if failed else 0


def main(argv):
    root = pathlib.Path(__file__).resolve().parent.parent
    usage = (
        "usage: varka_zone_two_lane.py --render RESULTS... | --check [RECORD]"
        " | --ratios RESULTS... | --selftest"
    )
    if "-h" in argv or "--help" in argv:
        print(usage)
        return 0
    if argv[:1] == ["--selftest"]:
        return selftest()
    if argv[:1] == ["--render"] and len(argv) > 1:
        try:
            runs = {}
            for name in argv[1:]:
                path = pathlib.Path(name).resolve()
                if not path.is_relative_to(root):
                    raise ValueError("a run is a file of this repository: %s" % name)
                runs[str(path.relative_to(root))] = read_run(path)
            sys.stdout.write(render(runs))
        except ValueError as e:
            print("varka_zone_two_lane: %s" % e, file=sys.stderr)
            return 1
        return 0
    if argv[:1] == ["--ratios"] and len(argv) > 1:
        texts = []
        for name in argv[1:]:
            path = pathlib.Path(name)
            if not path.is_file():
                print("varka_zone_two_lane: no such file: %s" % name, file=sys.stderr)
                return 1
            texts.append(path.read_text(encoding="utf-8"))
        print("\n".join(form_lines(ratios(texts))))
        return 0
    if argv[:1] == ["--check"] and len(argv) <= 2:
        record = pathlib.Path(argv[1]).resolve() if len(argv) == 2 else root / RECORD
        problems = check(record, root)
        for p in problems:
            print("varka_zone_two_lane: " + p)
        if not problems:
            print("varka_zone_two_lane: the record holds")
        return 1 if problems else 0
    print(usage, file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
