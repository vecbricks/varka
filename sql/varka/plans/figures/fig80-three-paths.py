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

"""Figure 80: the port's three paths - one vector of eight seats drawn once per path, then a
selection strip that keeps one path's value a seat. The drawing shows the blend the port pays
for: every path is computed for every seat before any is chosen, which is work a per-lane
form does not do. It has no numbers from a run."""

from rough import Rough, finish

ORANGE = "#e8590c"  # the ordinary path, the port's own colour
RED = "#c92a2a"  # the overflow path
AMBER = "#f59f00"  # the underflow path
MUTED = "#5c5f66"
DARK = "#343a40"

SEAT_W, SEAT_H, STEP = 62, 58, 76
SX = 260
ROWS = [
    ("ordinary path", "the common-range formula", "computed for every seat", ORANGE),
    ("overflow path", "|x| at or past the", "function's overflow threshold", RED),
    ("underflow path", "|x| below the", "function's tiny threshold", AMBER),
]
# The seat each path wins: five ordinary, two overflow, one underflow.
WINNERS = [ORANGE] * 5 + [RED, RED, AMBER]

r = Rough(1080, 790, seed=8001)
r.text(40, 44, "The port's three paths", size=32)
r.text(
    40,
    80,
    "one vector, eight seats: every path is computed, then a blend keeps one value a seat",
    size=18,
    color=MUTED,
)

for i, (name, line1, line2, colour) in enumerate(ROWS):
    y = 160 + i * 140
    r.text(40, y + 20, name, size=19, color=colour)
    r.text(40, y + 44, line1, size=12, color=MUTED)
    r.text(40, y + 60, line2, size=12, color=MUTED)
    for s in range(8):
        x = SX + s * STEP
        r.rect(x, y, SEAT_W, SEAT_H, color=colour, width=1.3)

# The three paths all feed the selection; the strips are column-aligned with the seats.
r.text(SX, 520, "blend: all three computed, one kept a seat", size=15, color=MUTED)
for s in range(8):
    x = SX + s * STEP
    r.rect(x, 545, SEAT_W, 42, color=DARK, width=1.2)
    r.rect(x + 8, 553, SEAT_W - 16, 26, fill=WINNERS[s], solid=True)

for s in range(8):
    x = SX + s * STEP
    r.arrow(x + SEAT_W / 2, 589, x + SEAT_W / 2, 652, color=DARK, width=1.1)

r.text(40, 692, "output: one value a seat", size=15, color=MUTED)
for s in range(8):
    x = SX + s * STEP
    r.rect(x, 660, SEAT_W, SEAT_H, color=DARK, width=1.3)
    r.text(x + SEAT_W / 2, 689, "y", size=15, anchor="middle", color=DARK)

# The legend for the strip's colours.
r.text(890, 160, "kept value", size=14, color=MUTED)
for i, (word, colour) in enumerate([("ordinary", ORANGE), ("overflow", RED), ("underflow", AMBER)]):
    yy = 190 + i * 30
    r.rect(890, yy - 10, 20, 20, fill=colour, solid=True)
    r.text(918, yy, word, size=13, color=MUTED)

r.note(
    40,
    748,
    "every seat pays for all three paths before the blend keeps one; that is the cost a "
    "per-lane form does not pay",
    size=15,
)
finish(r, "fig80-three-paths")
