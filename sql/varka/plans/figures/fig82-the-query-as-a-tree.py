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

"""Figure 82: the haversine query as an expression tree, each node marked as vector work or a
per-lane library call. The counts (two sin, two cos, one atan2, two sqrt a row) are read from
the diagnosis of row 789, and the formula from the benchmark's own javadoc; the script stops if
either has moved."""

import os

from haversine import BENCH, M8
from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
SRC = open(
    os.path.join(
        HERE, "../../../catalyst/src/test/java/org/apache/spark/sql/VarkaHaversineBenchmark.java"
    )
).read()
assert "2 * R * atan2(sqrt(a), sqrt(1 - a))" in SRC
assert "a = s1 * s1 + cos(lat1) * cos(lat2) * s2 * s2" in SRC
assert "s1 = sin((lat2 - lat1) / 2)" in SRC
DIAG = open(os.path.join(M8, "results/VARKA-789-chained-lane-calls.md")).read()
assert "2 `Math::sin`, 2 `Math::cos`, 1 `Math::atan2`" in DIAG
assert BENCH

BLUE = "#1c7ed6"
ORANGE = "#e8590c"
MUTED = "#5c5f66"
DARK = "#343a40"

r = Rough(1000, 660, seed=8201)
r.text(40, 44, "The query as a tree", size=32)
r.text(
    40, 80, "five library calls a row; everything else is vector arithmetic", size=17, color=MUTED
)


def box(x, y, w, h, color, label, size=18):
    r.rect(x, y, w, h, color=color, width=2.0)
    r.text(x + w / 2, y + h / 2, label, size=size, anchor="middle", color=color)


def link(x1, y1, x2, y2):
    r.line(x1, y1, x2, y2, color=MUTED, width=1.3)


box(380, 110, 240, 50, BLUE, "12742.0 * ...")
link(500, 160, 500, 190)
box(400, 190, 200, 50, ORANGE, "atan2( , )")
link(450, 240, 350, 280)
link(550, 240, 650, 280)
box(250, 280, 200, 50, BLUE, "sqrt(a)")
box(550, 280, 200, 50, BLUE, "sqrt(1 - a)")
link(350, 330, 440, 370)
link(650, 330, 560, 370)
box(260, 370, 480, 56, BLUE, "a = s1*s1 + c1*c2*s2*s2", size=19)
for i, (label, sub) in enumerate(
    [("sin", "(lat2 - lat1) / 2"), ("cos", "lat1"), ("cos", "lat2"), ("sin", "(lon2 - lon1) / 2")]
):
    x = 40 + i * 235
    link(500, 426, x + 100, 480)
    box(x, 480, 200, 50, ORANGE, label)
    r.text(x + 100, 560, sub, size=15, anchor="middle", color=DARK)
r.rect(40, 600, 16, 16, color=BLUE, width=2.0)
r.text(64, 608, "vector arithmetic: eight rows at a time", size=15, color=BLUE)
r.rect(430, 600, 16, 16, color=ORANGE, width=2.0)
r.text(454, 608, "Math call, one lane at a time", size=15, color=ORANGE)
finish(r, "fig82-the-query-as-a-tree")
