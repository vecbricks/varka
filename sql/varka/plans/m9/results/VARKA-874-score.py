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
"""The numbers of VARKA-874.md section 9, from the pairs beside this file.

usage: python3 VARKA-874-score.py > VARKA-874-score.txt

A time is that of 20 million rows in milliseconds, 20000 over the column Rate(M/s), since the file
prints whole milliseconds. A side's time is the median over its JVMs of each one's best time, and a
difference is the head's less the base's, so + is slower. The band of a row is the larger of 3% and
what the A/A pair of its width moves it (VARKA-874.md 6.2).
"""

import pathlib
import re
import statistics

HERE = pathlib.Path(__file__).resolve().parent
AA = {"default": "53115040919", "128 bits": "53115053291"}
PAIRS = {"default": ["53115015458", "53132576770"], "128 bits": ["53115002922"]}
SECTION = re.compile(r"^(.*) over 20000000 Arrow-cached rows:")
ROW = re.compile(r"^(baseline \(Janino\)|varka \(SIMD\))\s+\d+\s+\d+\s+\d+\s+([\d.]+)")


def read(path):
    times, section = {}, None
    for line in path.read_text(encoding="utf-8").splitlines():
        if match := SECTION.match(line):
            section = match.group(1).strip()
        elif match := ROW.match(line):
            arm = "row path" if match.group(1).startswith("baseline") else "varka"
            times[(section, arm)] = 20000 / float(match.group(2))
    return times


def side(run, name):
    files = sorted((HERE / f"VARKA-874-pair-{run}").glob(f"{name}-[0-9].txt"))
    return [read(path) for path in files]


def medians(run):
    base, head = side(run, "base"), side(run, "head")
    rows = {}
    for key in base[0]:
        rows[key] = tuple(statistics.median(jvm[key] for jvm in jvms) for jvms in (base, head))
    return rows, len(base), len(head)


def percent(base, head):
    return 100 * (head - base) / base


for width, run in AA.items():
    rows, bases, heads = medians(run)
    bands = {key: max(3.0, abs(percent(*times))) for key, times in rows.items()}
    print(f"== {width}: the A/A pair, run {run}, {bases} and {heads} JVMs")
    print("== section | arm | base ms | head ms | difference ms | percent | band percent")
    for key, (base, head) in rows.items():
        print(
            f"{key[0]} | {key[1]} | {base:.2f} | {head:.2f} | {head - base:+.2f} | "
            f"{percent(base, head):+.1f} | {bands[key]:.1f}"
        )
    for pair in PAIRS[width]:
        rows, bases, heads = medians(pair)
        print(f"== {width}: the check against none, run {pair}, {bases} and {heads} JVMs")
        print("== section | arm | base ms | head ms | difference ms | percent | against the band")
        for key, (base, head) in rows.items():
            change = percent(base, head)
            verdict = "past" if abs(change) > bands[key] else "within"
            print(
                f"{key[0]} | {key[1]} | {base:.2f} | {head:.2f} | {head - base:+.2f} | "
                f"{change:+.1f} | {verdict}"
            )
