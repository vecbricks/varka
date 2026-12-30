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
"""Figure 99: the post on TIMESTAMP in a kernel. The time a row of hour(ts) and of CAST(ts AS DATE)
under America/Los_Angeles, Spark's row path against Varka, over a year and over ten years of values
in no order. Read from the Per Row(ns) column of the committed runs on a Xeon 6975P-C and an EPYC
9V45, under sql/core/benchmarks or the directory given as the argument. The script asserts each
file's CPU, and that no kernel ran over the ten years."""

import os
import re
import sys

from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
BENCH = os.path.join(HERE, "..", "..", "..", "core", "benchmarks")
if len(sys.argv) > 1:
    BENCH = sys.argv[1]
GREY, BLUE = "#5c5f66", "#1c7ed6"
# A bar that no kernel ran for stays empty.
FILLS = {"Spark": "#ced4da", "Varka": "#74c0fc"}
RUNS = [
    (
        "VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-intel-r-xeon-r-6975p-c-results.txt",
        "hour(ts)",
        "Intel(R) Xeon(R) 6975P-C",
        "Intel Xeon 6975P-C",
    ),
    (
        "VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-intel-r-xeon-r-6975p-c-results.txt",
        "dayofweek(ts)",
        "Intel(R) Xeon(R) 6975P-C",
        "Intel Xeon 6975P-C; no run over ten years",
    ),
    (
        "VarkaTimestampCastsBaselineBenchmark-jdk25-runner-epyc9v45-results.txt",
        "CAST(ts AS DATE)",
        "AMD EPYC 9V45 96-Core Processor",
        "AMD EPYC 9V45",
    ),
]


def read(name, form, cpu, data):
    """Nanoseconds a row: (Spark's row path, Varka)."""
    with open(os.path.join(BENCH, name)) as fh:
        text = fh.read()
    title = "TIMESTAMP %s, America/Los_Angeles, %s in no order, no nulls" % (form, data)
    head, table = re.search(
        r"\n(.*)\n%s over 2000000 Arrow-cached rows:.*\n-+\n((?:.+\n)+)" % re.escape(title), text
    ).groups()
    assert head == cpu, head
    declined = re.search(r"^%s: .*ran 0 kernel batches" % re.escape(title), text, re.M)
    assert bool(declined) == (data == "ten years"), title
    out = []
    for label in ("spark row path (varka off)", "varka on"):
        row = re.search(r"^%s\s+(.*)$" % re.escape(label), table, re.M).group(1).split()
        out.append(float(row[4]))
    return out


X0, SCALE = 270, 7.0
r = Rough(1000, 760, seed=9901)
r.text(40, 44, "Nanoseconds a row: fast over a year, not over ten", size=30)
r.text(40, 80, "2 million cached rows in no order, Los Angeles, one core", size=20, color=GREY)
y, drawn = 128, {}
for name, form, cpu, host in RUNS:
    r.text(40, y, form, size=24)
    r.text(X0, y, host, size=19, color=GREY)
    y += 26
    for data, label in (("a year", "one year"), ("ten years", "ten years")):
        if data == "ten years" and form == "dayofweek(ts)":
            continue
        spark, varka = drawn[form, data] = read(name, form, cpu, data)
        kernel = data == "a year"
        for who, value, color in (("Spark", spark, GREY), ("Varka", varka, BLUE)):
            r.text(X0 - 14, y + 14, "%s, %s" % (label, who), size=19, anchor="end", color=color)
            fill = FILLS[who] if kernel or who == "Spark" else "#ffffff"
            r.rect(X0, y, SCALE * value, 28, fill=fill, color=color, width=2.2, solid=True)
            words = "%.1f" % value
            if who == "Varka" and not kernel:
                words += "  no kernel ran"
            r.text(X0 + SCALE * value + 12, y + 14, words, size=19, color=color)
            y += 40
        y += 14
    y += 26
r.h = y
finish(r, "fig99-time-per-row")
print("fig99", drawn)
