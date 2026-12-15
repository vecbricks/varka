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
per-lane library call. The counts (two sin, two cos, one atan2 a row) are read from the
diagnosis of row 789, and the formula from the benchmark's own javadoc; the script stops if
either has moved."""

import os

from haversine import AFTER, BEFORE, M8, STOCK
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

r = Rough(1000, 700, seed=8201)
r.text(40, 44, "The query as a tree", size=36)
r.text(40, 84, "five library calls a row; the rest is arithmetic", size=22, color=STOCK)


def box(x, y, w, h, color, label, size=24):
    r.rect(x, y, w, h, color=color, width=2.4)
    r.text(x + w / 2, y + h / 2, label, size=size, anchor="middle", color=color)


def link(x1, y1, x2, y2):
    r.line(x1, y1, x2, y2, color=STOCK, width=1.6)


box(330, 115, 340, 56, AFTER, "2R * atan2(...)")
link(500, 171, 500, 200)
box(400, 200, 200, 56, BEFORE, "atan2")
link(450, 256, 350, 290)
link(550, 256, 650, 290)
box(250, 290, 200, 56, AFTER, "sqrt(a)")
box(550, 290, 200, 56, AFTER, "sqrt(1 - a)")
link(350, 346, 440, 380)
link(650, 346, 560, 380)
box(220, 380, 560, 60, AFTER, "a = s1*s1 + c1*c2*s2*s2", size=26)
for i, (label, sub) in enumerate(
    [("sin", "(lat2 - lat1) / 2"), ("cos", "lat1"), ("cos", "lat2"), ("sin", "(lon2 - lon1) / 2")]
):
    x = 30 + i * 240
    link(500, 440, x + 100, 490)
    box(x, 490, 200, 56, BEFORE, label)
    r.text(x + 100, 576, sub, size=20, anchor="middle", color=STOCK)
r.rect(40, 626, 20, 20, color=AFTER, width=2.4)
r.text(70, 636, "arithmetic: eight rows at a time", size=20, color=AFTER)
r.rect(480, 626, 20, 20, color=BEFORE, width=2.4)
r.text(510, 636, "Math call: one lane at a time", size=20, color=BEFORE)
finish(r, "fig82-the-query-as-a-tree")
