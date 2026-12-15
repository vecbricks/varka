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

"""Figure 85: how far each fix could go - the arms of the ceilings run on the EPYC 7763, world
class, as a ladder from the slowest to the fastest, each marked bit for bit or not. Every number
is a Per Row(ns) of VarkaHaversineBenchmark-jdk25-runner-epyc7763-ceilings-results.txt, and the
count of differing rows is read from its exactness lines."""

import re

from haversine import path, read
from rough import Rough, finish

BLUE = "#1c7ed6"
RED = "#c92a2a"
DARK = "#343a40"
MUTED = "#5c5f66"

text = open(path("epyc7763", True)).read()
d = read("epyc7763", True, 4)["world"]
m = re.search(r"world, any two points, Vector API lanewise[^:]*: (\d+) of 8192 rows differ", text)
assert m, "lanewise exactness line"
LANEWISE_ROWS = int(m.group(1))
m = re.search(r"world, any two points, scalar loop, StrictMath: (\d+) of 8192 rows differ", text)
STRICT_ROWS = int(m.group(1))

RUNGS = [
    ("call", "Varka kernel, per-lane atan2", True),
    ("port", "Varka kernel, atan2 port", True),
    ("stock", "stock Spark", True),
    ("strict", "scalar loop on StrictMath", False),
    ("math", "scalar Math loop, no row", True),
    ("vfdlibm", "vector atan2, sin and cos per lane", True),
    ("strip", "scalar strip of the calls", True),
    ("lanewise", "Vector API sin, cos, atan2", False),
]
assert [d[k] for k, _, _ in RUNGS] == sorted((d[k] for k, _, _ in RUNGS), reverse=True)

r = Rough(1000, 700, seed=8501)
r.text(40, 44, "How far each fix could go", size=32)
r.text(
    40,
    80,
    "ns a row on an EPYC 7763, the world class; red is not bit for bit Spark's",
    size=17,
    color=MUTED,
)
X0, SCALE = 330, 5.6
for i, (key, label, exact) in enumerate(RUNGS):
    y = 120 + i * 62
    colour = BLUE if exact else RED
    r.text(40, y + 22, label, size=18, color=DARK)
    r.rect(X0, y, d[key] * SCALE, 44, color=colour, width=2.0)
    note = "%.1f" % d[key]
    if key == "lanewise":
        note += "  %d of 8,192 rows differ" % LANEWISE_ROWS
    if key == "strict":
        note += "  %d of 8,192 rows differ" % STRICT_ROWS
    r.text(X0 + d[key] * SCALE + 12, y + 22, note, size=15, color=colour)
r.line(
    X0 + d["stock"] * SCALE, 110, X0 + d["stock"] * SCALE, 620, color=MUTED, width=1.2, dash="6 6"
)
r.note(
    40,
    660,
    "the strip and the vector atan2 are hand-written arms: they bound a fix, "
    "they are not the kernel",
    size=15,
)
finish(r, "fig85-how-far-each-fix-could-go")
