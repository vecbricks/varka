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
"""Figure 99: the post on TIMESTAMP in a kernel. The time a row of CAST(ts AS DATE) and of hour(ts)
under America/Los_Angeles, Spark's row path against Varka, over a year and over ten years of values
in no order, the ten years by the table of the zone (VARKA-686). Read from the Per Row(ns) column of
the runs of pull request 2598 on a Xeon 6975P-C and an EPYC 7763, under plans/m9/results or the
directory given as the argument. The script asserts each file's CPU, and that a kernel ran for every
bar of Varka's."""

import os
import re
import sys

from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
BENCH = os.path.join(HERE, "..", "m9", "results")
if len(sys.argv) > 1:
    BENCH = sys.argv[1]
GREY, BLUE = "#5c5f66", "#1c7ed6"
FILLS = {"Spark": "#ced4da", "Varka": "#74c0fc"}
RUNS = [
    (
        "VARKA-686-table-casts-6975p-c-results.txt",
        "CAST(ts AS DATE)",
        "Intel(R) Xeon(R) 6975P-C",
        "Intel Xeon 6975P-C, 512-bit vectors",
    ),
    (
        "VARKA-686-table-fields-epyc7763-results.txt",
        "hour(ts)",
        "AMD EPYC 7763 64-Core Processor",
        "AMD EPYC 7763, 256-bit vectors",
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
    assert not declined, title
    out = []
    for label in ("spark row path (varka off)", "varka on"):
        row = re.search(r"^%s\s+(.*)$" % re.escape(label), table, re.M).group(1).split()
        out.append(float(row[4]))
    return out


X0, SCALE = 270, 7.0
r = Rough(1000, 760, seed=9901)
r.text(40, 44, "Nanoseconds a row, over one year and over ten", size=30)
r.text(40, 80, "2 million cached rows in no order, Los Angeles, one core", size=20, color=GREY)
y, drawn = 128, {}
for name, form, cpu, host in RUNS:
    r.text(40, y, form, size=24)
    r.text(X0, y, host, size=19, color=GREY)
    y += 26
    for data, label in (("a year", "one year"), ("ten years", "ten years")):
        spark, varka = drawn[form, data] = read(name, form, cpu, data)
        for who, value, color in (("Spark", spark, GREY), ("Varka", varka, BLUE)):
            r.text(X0 - 14, y + 14, "%s, %s" % (label, who), size=19, anchor="end", color=color)
            r.rect(X0, y, SCALE * value, 28, fill=FILLS[who], color=color, width=2.2, solid=True)
            words = "%.1f" % value
            r.text(X0 + SCALE * value + 12, y + 14, words, size=19, color=color)
            y += 40
        y += 14
    y += 26
r.h = y
finish(r, "fig99-time-per-row")
print("fig99", drawn)
