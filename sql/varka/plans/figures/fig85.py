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

"""Figure 85: sixteen math functions over 100 million DOUBLE rows, stock Spark 4.3.0's wall time
over Varka's, on the EPYC 9V45 at 512 bits (AVX-512) and on the EPYC 7763 at 256 bits (AVX2, no
AVX-512). Read from the committed files `MathSurface-{spark-4.3.0,varka}-jdk25-zen5-results.txt`
and `MathSurface-{spark-4.3.0,varka}-jdk25-zen3-m8-results.txt` under sql/varka/bench/benchmarks/:
the best wall time of each function's "projection, columnar consumer" row. The script asserts that
each baseline file is stock 4.3.0, that the two files of a pair share a run, a commit and a row
count, that the checksum lines agree function by function, and that each pair's datapath ratio is
the one its runner should show: 2.00 on the 9V45, 1.00 on the 7763."""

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


def pair(label, ratio):
    sh, sb, ss = read("MathSurface-spark-4.3.0-jdk25-%s-results.txt" % label)
    vh, vb, vs = read("MathSurface-varka-jdk25-%s-results.txt" % label)
    assert sh["spark"] == "4.3.0" and list(sb) == list(vb) and len(sb) == 16, (label, list(sb))
    assert ss == vs, label
    for key in ("commit", "rows", "cpu"):
        assert sh[key] == vh[key], (label, key)
    assert sh["run"].split("/attempts")[0] == vh["run"].split("/attempts")[0], label
    for h in (sh, vh):
        assert h["datapath"].endswith("ratio " + ratio), h["datapath"]
    return {fn: sb[fn] / vb[fn] for fn in sb}


wide, narrow = pair("zen5", "2.00"), pair("zen3-m8", "1.00")
FUNCS = list(wide)

GREY, BLUE, ORANGE = "#5c5f66", "#1c7ed6", "#e8590c"
X0, SCALE, STEP = 130, 80.0, 48
r = Rough(1000, 150 + STEP * len(FUNCS) + 70, seed=8301)
r.text(40, 44, "Math, fused against stock Spark 4.3.0", size=32)
r.text(
    40,
    80,
    "stock wall time over Varka's, 100 million DOUBLE rows, one core",
    size=18,
    color=GREY,
)
r.text(X0, 118, "EPYC 9V45, 512-bit AVX-512", size=18, color=BLUE)
r.text(X0 + 300, 118, "EPYC 7763, 256-bit AVX2", size=18, color=ORANGE)
for i, fn in enumerate(FUNCS):
    y = 134 + i * STEP
    r.text(X0 - 14, y + 20, fn, size=19, anchor="end")
    r.rect(X0, y, SCALE * wide[fn], 18, color=BLUE, width=2.0)
    r.text(X0 + SCALE * wide[fn] + 10, y + 9, "%.1fx" % wide[fn], size=16, color=BLUE)
    r.rect(X0, y + 22, SCALE * narrow[fn], 18, color=ORANGE, width=2.0)
    r.text(X0 + SCALE * narrow[fn] + 10, y + 31, "%.1fx" % narrow[fn], size=16, color=ORANGE)
base = 134 + STEP * len(FUNCS)
r.line(X0 + SCALE, 128, X0 + SCALE, base, color="#adb5bd", width=1.2, dash="6 6")
r.note(40, base + 8, "the dashed line is stock speed (1x); the EPYC 7763 has no AVX-512", size=17)
r.h = base + 50
finish(r, "fig85-math-vs-stock")
print(
    "fig85", {k: round(v, 2) for k, v in wide.items()}, {k: round(v, 2) for k, v in narrow.items()}
)
