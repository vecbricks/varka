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

"""Figure 80: the port's three paths over one vector of eight real values. Every path row shows
every seat's value; a seat's value is solid on the path that keeps it and dashed on the paths
that compute it and throw it away, so the blend's cost is visible seat by seat. One arrow per
seat carries the kept value into the blend's output, and the two other values that were
computed are named in the note. The solid and dashed treatments are a second encoding beside
colour, so the figure says what is kept without relying on the colours alone."""

from rough import Rough, finish

ORANGE = "#e8590c"  # the ordinary path, the port's own colour
RED = "#c92a2a"  # the overflow path
AMBER = "#f59f00"  # the underflow path
MUTED = "#5c5f66"
DARK = "#343a40"
FADED = "#adb5bd"

SEAT_W, SEAT_H, STEP, X0 = 46, 24, 72, 172
VALUES = ["0.4", "-1.2", "3.0", "88", "-90", "1e-30", "0.0", "5.5"]
PATHS = [
    ("ordinary", "the common formula", ORANGE),
    ("overflow", "large |x|", RED),
    ("underflow", "tiny |x|", AMBER),
]
ROWS = [182, 252, 322]
KEPT = [0, 0, 0, 1, 1, 2, 0, 0]  # five ordinary, two overflow, one underflow
BLEND_Y = 410


def seat(r, x, y, value, colour, kept=True):
    """One 46x24 seat holding a double. Kept values are solid; computed and discarded values
    are drawn dashed in a faded ink, which is the second encoding beside the path's colour."""
    if kept:
        r.rect(x, y, SEAT_W, SEAT_H, color=colour, width=1.5)
        r.text(x + SEAT_W / 2, y + SEAT_H / 2, value, size=12, anchor="middle", color=colour)
    else:
        for x1, y1, x2, y2 in [
            (x, y, x + SEAT_W, y),
            (x, y, x, y + SEAT_H),
            (x + SEAT_W, y, x + SEAT_W, y + SEAT_H),
            (x, y + SEAT_H, x + SEAT_W, y + SEAT_H),
        ]:
            r.line(x1, y1, x2, y2, color=colour, width=1.0, dash="3 3")
        r.text(x + SEAT_W / 2, y + SEAT_H / 2, value, size=12, anchor="middle", color=FADED)


def legend(r):
    r.rect(32, 88, 16, 12, color=MUTED, width=1.2)
    r.text(56, 94, "kept", size=12, color=MUTED)
    x, y = 120, 88
    for x1, y1, x2, y2 in [
        (x, y, x + 16, y),
        (x, y, x, y + 12),
        (x + 16, y, x + 16, y + 12),
        (x, y + 12, x + 16, y + 12),
    ]:
        r.line(x1, y1, x2, y2, color=MUTED, width=1.0, dash="3 3")
    r.text(144, 94, "computed, thrown away", size=12, color=MUTED)


r = Rough(760, 540, seed=8001)
r.text(32, 38, "The port's three paths", size=27)
r.text(32, 68, "all three paths run for every seat; the blend keeps one", size=15, color=MUTED)
legend(r)

# The input: eight doubles a reader can classify before seeing any answer.
r.text(32, 132, "input: eight doubles", size=13, color=MUTED)
for s, value in enumerate(VALUES):
    seat(r, X0 + s * STEP, 120, value, DARK)

# Each path computes every seat; only the seats it keeps are solid.
for i, (name, note, colour) in enumerate(PATHS):
    y = ROWS[i]
    r.text(32, y + 8, name, size=15, color=colour)
    r.text(32, y + 22, note, size=11, color=MUTED)
    for s, value in enumerate(VALUES):
        seat(r, X0 + s * STEP, y, value, colour, kept=KEPT[s] == i)

# The blend: one output seat a column, each fed by one arrow from the path it kept.
r.text(32, BLEND_Y + 12, "blend", size=15, color=MUTED)
for s, value in enumerate(VALUES):
    x = X0 + s * STEP
    y = ROWS[KEPT[s]]
    colour = PATHS[KEPT[s]][2]
    gap = x - 9
    r.line(x, y + SEAT_H / 2, gap, y + SEAT_H / 2, color=colour, width=1.2)
    r.line(gap, y + SEAT_H / 2, gap, BLEND_Y + SEAT_H / 2, color=colour, width=1.2)
    r.arrow(gap, BLEND_Y + SEAT_H / 2, x - 2, BLEND_Y + SEAT_H / 2, color=colour, width=1.2, head=8)
    r.rect(x, BLEND_Y, SEAT_W, SEAT_H, color=DARK, width=1.3)
    r.text(x + SEAT_W / 2, BLEND_Y + SEAT_H / 2, value, size=12, anchor="middle", color=DARK)

r.text(
    X0 + 3.5 * STEP + SEAT_W / 2,
    470,
    "one value per seat; the other two were computed",
    size=14,
    anchor="middle",
    color=MUTED,
)
finish(r, "fig80-three-paths")
