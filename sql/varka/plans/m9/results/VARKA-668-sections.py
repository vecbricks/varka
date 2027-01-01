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
"""Every section of the TIMESTAMP baseline classes on an EPYC 7763, with and before the kernels.

Run: python3 sql/varka/plans/m9/results/VARKA-668-sections.py > .../VARKA-668-sections.txt

It reads <class>-jdk25-runner-epyc7763-kernels[-128bit]-results.txt in sql/core/benchmarks and, for
the time before, the file of the same name without "-kernels". A class with no such file is listed
as missing, so a later run only adds its files. The kind "spliced" is a time before from a run
that noted no kernel: part h's, whose day arithmetic and TIME fields did run one. A percent is the
row path's least best time over
Varka's, rounded down, as VARKA-689.md 4.10 has it: under 95 is slower. One run is in each file, so
a percent under 130 waits for a second run before it is quoted.
"""

import pathlib
import re

ROOT = pathlib.Path(__file__).resolve().parents[5]
FILES = ROOT / "sql/core/benchmarks"
CLASSES = [
    "",
    "Fields",
    "Casts",
    "BooleanCasts",
    "Arithmetic",
    "ZoneFunctions",
    "Nanos",
    "NanosCasts",
    "NanosFields",
    "NanosFunctions",
]
TITLE = re.compile(r"^(.*) over \d+ Arrow-cached rows:\s+Best Time")
ARM = re.compile(
    r"^(spark row path|varka on).*?\s{2,}(\d+)\s+\d+\s+\d+"
    r"\s+[\d.]+\s+([\d.]+)\s+[\d.]+X"
)
# Item 10 of PLAN.md 1.2 asks 5 times the row path of a kernel that reads the zone, over a year in
# no order in a zone with changes, and twice of any other. These classes and forms read no zone.
NO_ZONE_CLASSES = ("", "BooleanCasts", "Nanos")
NO_ZONE = re.compile(
    r"TIMESTAMP(_LTZ\(9\))? (ts \+ INTERVAL '1' HOUR|timestampadd\((HOUR|NANOSECOND),"
    r"|time_bucket\(INTERVAL '15' MINUTE,|date_trunc\('MICROSECOND',"
    r"|CAST\(ts\w* AS (BIGINT|DOUBLE|DECIMAL|FLOAT|INT|SMALLINT|TINYINT|TIMESTAMP_LTZ)\b"
    r"|CAST\((sec|dbl|s[bsifd]|tsm) AS )"
)
G7_CELL = ", America/Los_Angeles, a year in no order, "


def name(cls, width, kernels):
    return (
        f"VarkaTimestamp{cls}BaselineBenchmark-jdk25-runner-epyc7763"
        + ("-kernels" if kernels else "")
        + ("-128bit" if width == 128 else "")
    )


def provenance(path):
    """The commit and the run, once the CPU and the width of the run are checked, and the sections
    that run spliced into an older file, whose other sections are of the run before."""
    text = (FILES / f"{path}-provenance.txt").read_text(encoding="utf-8")
    field = dict(re.findall(r"^(\w+): +(.*)$", text, re.M))
    narrow = "-XX:MaxVectorSize=16" in field["inputs"]
    if "EPYC 7763" not in field["cpu"] or narrow != path.endswith("-128bit"):
        raise SystemExit(f"{path}: not a run of this CPU and width")
    spliced = set(field.get("sections", "").split(" (the rest of the file")[0].split("|")) - {""}
    of = f"{field['commit'].split()[0]}, run {field['run'].rsplit('/', 1)[1]}"
    return of + (", the sections of kind spliced alone" if spliced else ""), spliced


def sections(path):
    """title -> (row path best ms, its ns a row, Varka best ms, its ns a row, kind)."""
    times, notes, title = {}, {}, None
    for line in (FILES / f"{path}-results.txt").read_text(encoding="utf-8").splitlines():
        if m := TITLE.match(line):
            title = m[1]
            times[title] = {}
        elif (m := ARM.match(line)) and title:
            times[title][m[1]] = (int(m[2]), m[3])
        elif ": fuses" in line:
            form, _, how = line.partition(": fuses")
            if how.endswith("so it times a kernel there, not the row path"):
                notes[form] = "kernel"
            elif "so it times the fallback there" in how:
                notes[form] = "fallback"
            else:
                raise SystemExit(f"{path}: no kind for the note: {line}")
    return {
        t: (*a["spark row path"], *a["varka on"], notes.get(t, "declined"))
        for t, a in times.items()
    }


def percent(s):
    return s[0] * 100 // s[2]


def bar(cls, title, width):
    """Item 10 of PLAN.md 1.2: the least percent asked of the section."""
    if width != 256 or not title.startswith(("TIMESTAMP ", "TIMESTAMP_LTZ(9) ")):
        return 95
    reads_zone = cls not in NO_ZONE_CLASSES and not NO_ZONE.match(title)
    return 500 if reads_zone and G7_CELL in title else 200


def verdict(s, least, width):
    if s[4] == "declined":
        return "row path" if width == 128 else "row path, bar open"
    p = percent(s)
    if p < 95:
        return "SLOWER"
    if p < least:
        return f"under {least // 100}x"
    return "met" if p >= 130 or least > 95 else "met, run again"


def main():
    print("# Rendered by VARKA-668-sections.py, whose header says how to read it.")
    missing = []
    for width in (256, 128):
        for cls in CLASSES:
            path = name(cls, width, True)
            if not (FILES / f"{path}-results.txt").exists():
                missing.append(f"{width} {cls or 'zone-free'}")
                continue
            now, old, before = sections(path), name(cls, width, False), {}
            print(f"\n## {width} bits, {cls or 'zone-free'}: {provenance(path)[0]}")
            if (FILES / f"{old}-results.txt").exists():
                of, spliced = provenance(old)
                # A spliced section brings no note of whether a kernel ran.
                before = {
                    t: (*b[:4], "spliced" if t in spliced else b[4])
                    for t, b in sections(old).items()
                }
                print(f"## before: {of}")
            print(
                "# row path ns\tvarka ns\tpercent\tkind\tbar\tverdict\tbefore: row path ns\t"
                "varka ns\tpercent\tkind\tsection"
            )
            for title, s in now.items():
                b = before.get(title)
                least = bar(cls, title, width)
                was = (b[1], b[3], percent(b), b[4]) if b else ("-",) * 4
                print(
                    *(
                        s[1],
                        s[3],
                        percent(s),
                        s[4],
                        least,
                        verdict(s, least, width),
                        *was,
                        title,
                    ),
                    sep="\t",
                )
    print("\n# no run yet: " + ", ".join(missing))


if __name__ == "__main__":
    main()
