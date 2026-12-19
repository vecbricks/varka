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

"""Figure 82: the opening measurement, one filtered count over two DOUBLE columns on stock Spark
4.3.0 and on Varka. Every number is read from the two committed result files
`CountSurface-spark-4.3.0-jdk25-zen3-results.txt` and `CountSurface-varka-jdk25-zen3-results.txt`
under sql/varka/bench/benchmarks/: the best wall time and the best executor time of their
"filter, counted" row. The script asserts that the baseline file is stock 4.3.0, that both files
come from one run, one commit and one row count, and that the two checksum lines are equal, so a
figure from mismatched files fails to render."""

import os
import re

from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
BENCH = os.path.join(HERE, "..", "..", "bench", "benchmarks")


def read(name):
    with open(os.path.join(BENCH, name)) as fh:
        text = fh.read()
    head = dict(re.findall(r"^([a-z ]+):\s+(\S.*)$", text, re.M))
    # The first "filter, counted" row is the wall table, the second the executor table.
    best = [int(m) for m in re.findall(r"^filter, counted\s+(\d+)\s", text, re.M)]
    assert len(best) == 2, (name, best)
    checksum = re.search(r"^# checksum: (.*)$", text, re.M).group(1)
    return head, best, checksum


sh, (s_wall, s_exec), s_sum = read("CountSurface-spark-4.3.0-jdk25-zen3-results.txt")
vh, (v_wall, v_exec), v_sum = read("CountSurface-varka-jdk25-zen3-results.txt")
assert sh["spark"] == "4.3.0", sh["spark"]
assert s_sum == v_sum, (s_sum, v_sum)
for key in ("run", "commit", "rows", "cpu"):
    assert sh[key].split("/attempts")[0] == vh[key].split("/attempts")[0], key
rows = int(sh["rows"])

GREY, BLUE, ORANGE = "#5c5f66", "#1c7ed6", "#e8590c"
X0, BAR = 190, 600.0
top = max(s_wall, s_exec)
r = Rough(1000, 330, seed=8201)
r.text(40, 44, "One query, counted", size=32)
r.text(
    40,
    80,
    "x*x + y*y < 1 over %d million DOUBLE rows, one core, EPYC 7763 runner" % (rows // 10**6),
    size=18,
    color=GREY,
)
y = 118
for label, s, v in (("wall time", s_wall, v_wall), ("executor time", s_exec, v_exec)):
    r.text(X0 - 14, y + 13, label, size=19, anchor="end")
    r.rect(X0, y, BAR * s / top, 26, color=ORANGE, width=2.0)
    r.text(X0 + BAR * s / top + 14, y + 13, "stock Spark 4.3.0: %d ms" % s, size=18, color=ORANGE)
    r.rect(X0, y + 34, BAR * v / top, 26, color=BLUE, width=2.0)
    r.text(
        X0 + BAR * v / top + 14, y + 47, "Varka: %d ms  (%.1fx)" % (v, s / v), size=18, color=BLUE
    )
    y += 100
r.note(
    40,
    y - 6,
    "the 256-bit run: the runner's 512-bit datapath is no wider, so no AVX-512 here",
    size=17,
)
r.h = y + 34
finish(r, "fig82-pi-count")
print("fig82", s_wall, v_wall, s_exec, v_exec)
