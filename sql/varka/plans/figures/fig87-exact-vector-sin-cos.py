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

"""Figure 87 (OWED, row 774): the exact vector sin and cos on each x86 host - per host, time a row
over stock Spark's in the same run, for the first fix, the hand-written loops of Math calls (not
Varka) and Varka's kernel with the Intel sin and cos port (row 774), atan2 still the per-lane
call; every bar from one run of the host, on the world class. Every number is the Per Row(ns)
column of a committed VarkaHaversineBenchmark results file.

OWED: the final values come from the runs on master after row 774 merges (the files named in
RUNS below, committed by the rerun the post's OWED line asks for). The diagnostic runs on an old
base (draft PR #2248) are not committed and are not drawn: until the files exist this script
stops and says so, and the post's Figure 6 has no SVG."""

import os
import sys

from haversine import AFTER, HOSTS, MUTED, STOCK, STRIP, path, read
from rough import Rough, finish

# host label -> file stem of the rerun on master after row 774 (not yet committed).
RUNS = {
    "EPYC 7763": "epyc7763-774",
    "EPYC 9V45, 256-bit": "epyc9v45-256bit-774",
    "EPYC 9V45, 512-bit": "epyc9v45-774",
}
missing = [s for s in RUNS.values() if not os.path.exists(path(s))]
if missing:
    sys.exit("OWED: rerun on master after 774 merges; not committed yet: " + ", ".join(missing))

r = Rough(1000, 640, seed=8701)
r.text(40, 44, "Exact vector sin and cos", size=36)
r.text(
    40,
    84,
    "time a row, stock Spark = 1 in each run; same bits on every row; lower is faster",
    size=22,
    color=STOCK,
)

BASE = 500
SCALE = 270
yone = BASE - SCALE
r.line(60, BASE, 960, BASE, color=STOCK, width=1.4)
r.line(60, yone, 960, yone, color=STOCK, width=2.0, dash="8 6")
r.text(960, yone - 70, "stock Spark = 1", size=20, anchor="end", color=STOCK)
r.arrow(950, yone - 56, 950, yone - 6, color=STOCK, width=1.4)

lanes_of = {label: lanes for label, _, _, lanes in HOSTS}
for g, (label, stem) in enumerate(RUNS.items()):
    d = read(stem, lanes=lanes_of[label])["world"]
    bars = [
        ("fix 1", AFTER, d["call"] / d["stock"]),
        ("by hand", MUTED, d["strip"] / d["stock"]),
        ("exact sin, cos", STRIP, d["intel"] / d["stock"]),
    ]
    x0 = 90 + g * 300
    for i, (name, colour, ratio) in enumerate(bars):
        h = ratio * SCALE
        x = x0 + i * 80
        r.rect(x, BASE - h, 70, h, color=colour, width=2.4)
        y = BASE - h - 18 if abs(BASE - h - 18 - yone) > 14 else BASE - h + 22
        r.text(x + 35, y, "%.2f" % ratio, size=19, anchor="middle", color=colour)
        r.text(x + 35, BASE + 24, name, size=14, anchor="middle", color=colour)
    r.text(x0 + 115, BASE + 64, label, size=21, anchor="middle", color=STOCK)
finish(r, "fig87-exact-vector-sin-cos")
