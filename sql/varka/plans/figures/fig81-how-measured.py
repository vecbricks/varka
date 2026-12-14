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

"""Figure 81: how the measurement was made - the three input classes into one JVM that runs
four arms, 256 passes and a tier witness, out to the result file, with the first two draws
(the EPYC 7763 and the EPYC 9V74) falling off the pipeline. The discards are drawn because
they are part of the method: each was rerun, not averaged in."""

import math
import os

from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
BENCH = os.path.join(
    HERE, "../../../catalyst/src/test/java/org/apache/spark/sql/VarkaHyperbolicPortBenchmark.java"
)
RECORD = os.path.join(HERE, "../m8/VARKA-355.md")


def method():
    """The figure draws the harness's method, so read its constants from the harness and the
    discarded draws from the record, and stop if either has moved rather than drawing a method
    the run did not use."""
    src = open(BENCH).read()
    assert "static final int CHUNK = 4096;" in src
    assert "static final int BUFFER_ROWS = 4 * CHUNK;" in src
    assert "private static int numRows = 1 << 22;" in src
    rows = 4 * 4096
    passes = (1 << 22) // rows
    assert (rows, passes) == (16384, 256)
    record = open(RECORD).read()
    assert "EPYC 7763" in record and "EPYC 9V74" in record
    return rows, passes


ROWS, PASSES = method()

DARK = "#343a40"
BLUE = "#1c7ed6"
ORANGE = "#e8590c"
RED = "#c92a2a"
MUTED = "#5c5f66"

r = Rough(1120, 710, seed=8101)
r.text(40, 44, "How the measurement was made", size=32)
r.text(
    40,
    80,
    "one JVM, four arms, three input classes; the first two draws fell off the pipeline",
    size=17,
    color=MUTED,
)

# The three input classes.
CLASSES = [
    ("ordinary", "x in [-10, 10)"),
    ("one row in 64 special", "specials at scattered rows"),
    ("every row special", "eight kinds, random order"),
]
for i, (name, detail) in enumerate(CLASSES):
    y = 140 + i * 100
    r.rect(40, y, 240, 70, color=DARK, width=1.4)
    r.text(56, y + 26, name, size=16, color=DARK)
    r.text(56, y + 48, detail, size=12, color=MUTED)
    r.arrow(284, y + 35, 384, y + 35, color=DARK)
r.text(40, 458, f"{ROWS:,} rows a class, 128 KB in", size=13, color=MUTED)

# One JVM: four arms, 256 passes, a tier witness that refuses an unsettled arm.
r.rect(390, 130, 370, 310, color=BLUE, width=2.0)
r.text(410, 166, "one JVM", size=24, color=BLUE)
r.text(410, 192, "four arms, the same rows", size=14, color=MUTED)
ARMS = ["stock Spark", "vfdlibm", "per-lane call", "port inline"]
for i, arm in enumerate(ARMS):
    x = 410 + (i % 2) * 130
    y = 216 + (i // 2) * 38
    r.rect(x, y, 118, 28, color=BLUE, width=1.1)
    r.text(x + 59, y + 14, arm, size=12, anchor="middle", color=BLUE)
r.text(410, 322, f"{PASSES} passes over each class", size=14, color=DARK)
r.text(410, 352, "a tier witness refuses", size=14, color=DARK)
r.text(410, 372, "an unsettled arm, not timed", size=14, color=DARK)
r.text(410, 410, "one expression a function", size=13, color=MUTED)

# The result file.
r.rect(850, 180, 230, 180, color=ORANGE, width=1.6)
r.text(866, 208, "result file", size=18, color=ORANGE)
for i, line in enumerate(
    [
        "Per Row(ns), four arms",
        "three classes x three functions",
        "provenance: the CPU,",
        "the datapath, the command",
    ]
):
    r.text(866, 236 + i * 20, line, size=12, color=DARK)
r.arrow(764, 300, 844, 300, color=DARK)


# The first two draws fall off the pipeline: tilted boxes below it, discarded, not averaged.
def tilted_box(cx, cy, w, h, degrees, colour):
    a = math.radians(degrees)
    corners = []
    for dx, dy in [(-w / 2, -h / 2), (w / 2, -h / 2), (w / 2, h / 2), (-w / 2, h / 2)]:
        corners.append(
            (cx + dx * math.cos(a) - dy * math.sin(a), cy + dx * math.sin(a) + dy * math.cos(a))
        )
    for i in range(4):
        r.line(
            corners[i][0],
            corners[i][1],
            corners[(i + 1) % 4][0],
            corners[(i + 1) % 4][1],
            color=colour,
            width=1.4,
        )


DISCARDS = [("EPYC 7763", 510, -9), ("EPYC 9V74", 730, 9)]
for name, cx, tilt in DISCARDS:
    tilted_box(cx, 532, 160, 64, tilt, RED)
    r.text(cx, 526, name, size=15, anchor="middle", color=RED)
    r.text(cx, 548, "not a native 512-bit host", size=10, anchor="middle", color=MUTED)
r.curve([(520, 440), (512, 470), (505, 492), (510, 498)], color=RED, arrow=True)
r.curve([(640, 440), (680, 470), (720, 492), (730, 498)], color=RED, arrow=True)

r.note(
    400, 598, "the first two draws were discarded and rerun, not averaged in", size=16, color=RED
)
finish(r, "fig81-how-measured")
