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

"""Figure 83: nine math functions over 100 million DOUBLE rows, stock Spark 4.3.0's wall time
over Varka's, at the runner's 256-bit and 128-bit vector widths. Read from the four committed
files `MathSurface-{spark-4.3.0,varka}-jdk25-zen3[-128bit]-results.txt` under
sql/varka/bench/benchmarks/: the best wall time of each function's "projection, columnar
consumer" row. The script asserts that each baseline file is stock 4.3.0, that the two files of a
pair share a run, a commit and a row count, that the checksum lines agree function by function,
and that the datapath ratio is 1.00 in all four, so no reader credits a wider datapath."""

import os
import re

from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
BENCH = os.path.join(HERE, "..", "..", "bench", "benchmarks")


def read(name):
    with open(os.path.join(BENCH, name)) as fh:
        text = fh.read()
    head = dict(re.findall(r"^([a-z ]+):\s+(\S.*)$", text, re.M))
    best, sums = {}, {}
    # Each block: "<fn> over N rows:" wall table, then the executor table, then "# checksum".
    for block in re.split(r"\n(?=\S+\(\w\) over \d+ rows:)", text)[1:]:
        fn = re.match(r"(\w+)\(", block).group(1)
        best[fn] = int(re.search(r"^projection, columnar consumer\s+(\d+)\s", block, re.M).group(1))
        sums[fn] = re.search(r"^# checksum: (.*)$", block, re.M).group(1)
    return head, best, sums


def pair(suffix):
    sh, sb, ss = read("MathSurface-spark-4.3.0-jdk25-zen3%s-results.txt" % suffix)
    vh, vb, vs = read("MathSurface-varka-jdk25-zen3%s-results.txt" % suffix)
    assert sh["spark"] == "4.3.0" and list(sb) == list(vb) and len(sb) == 9, (suffix, list(sb))
    assert ss == vs, suffix
    for key in ("commit", "rows", "cpu"):
        assert sh[key] == vh[key], (suffix, key)
    assert sh["run"].split("/attempts")[0] == vh["run"].split("/attempts")[0], suffix
    for h in (sh, vh):
        assert h["datapath"].endswith("ratio 1.00"), h["datapath"]
    return {fn: sb[fn] / vb[fn] for fn in sb}


wide, narrow = pair(""), pair("-128bit")
FUNCS = list(wide)

GREY, BLUE, ORANGE = "#5c5f66", "#1c7ed6", "#e8590c"
X0, SCALE, STEP = 130, 80.0, 48
r = Rough(1000, 150 + STEP * len(FUNCS) + 70, seed=8301)
r.text(40, 44, "Math, fused against stock Spark 4.3.0", size=32)
r.text(
    40,
    80,
    "stock wall time over Varka's, 100 million DOUBLE rows, one core, EPYC 7763 runner",
    size=18,
    color=GREY,
)
r.text(X0, 118, "256-bit", size=18, color=BLUE)
r.text(X0 + 120, 118, "128-bit", size=18, color=ORANGE)
for i, fn in enumerate(FUNCS):
    y = 134 + i * STEP
    r.text(X0 - 14, y + 20, fn, size=19, anchor="end")
    r.rect(X0, y, SCALE * wide[fn], 18, color=BLUE, width=2.0)
    r.text(X0 + SCALE * wide[fn] + 10, y + 9, "%.1fx" % wide[fn], size=16, color=BLUE)
    r.rect(X0, y + 22, SCALE * narrow[fn], 18, color=ORANGE, width=2.0)
    r.text(X0 + SCALE * narrow[fn] + 10, y + 31, "%.1fx" % narrow[fn], size=16, color=ORANGE)
base = 134 + STEP * len(FUNCS)
r.line(X0 + SCALE, 128, X0 + SCALE, base, color="#adb5bd", width=1.2, dash="6 6")
r.note(
    40, base + 8, "datapath ratio 256:512 is 1.00 on this runner: no AVX-512 is credited", size=17
)
r.h = base + 50
finish(r, "fig83-math-vs-stock")
print(
    "fig83", {k: round(v, 2) for k, v in wide.items()}, {k: round(v, 2) for k, v in narrow.items()}
)
