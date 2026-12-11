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

"""Figure 79: how each arm evaluates one vector - four rows, one an arm, each drawn as input,
processing and output. The input is the same eight doubles in every row, eight seats as
figure 77 draws them; what differs is what the seats pass through. The drawing has no numbers
to take from a run: it shows the form the benchmark describes, not a measured cost."""

from rough import Rough, finish

DARK = "#343a40"  # stock Spark's codegen
BLUE = "#1c7ed6"  # vfdlibm's public entry
GREY = "#868e96"  # Varka's per-lane call
ORANGE = "#e8590c"  # Varka's port
RED = "#c92a2a"  # the port's overflow path
AMBER = "#f59f00"  # the port's underflow path
MUTED = "#5c5f66"

SEAT_W, SEAT_H, STEP = 28, 52, 33
IX, PX, OX = 220, 530, 850
ROWS = [
    ("stock Spark", "Janino-generated Java,", "a row at a time", DARK),
    ("vfdlibm entry", "one VFdlibm call,", "its body inlined", BLUE),
    ("per-lane call", "Varka's emitted loop,", "one call a seat", GREY),
    ("Varka port", "one fused kernel,", "no call at all", ORANGE),
]

r = Rough(1140, 860, seed=7901)
r.text(32, 44, "How each arm evaluates one vector", size=32)
r.text(
    32,
    80,
    "input -> processing -> output, once a vector; the input is the same eight doubles",
    size=18,
    color=MUTED,
)

for x, label in [(IX, "input: eight doubles"), (PX, "processing"), (OX, "output: eight doubles")]:
    r.text(x, 128, label, size=16, color=MUTED)

for i, (name, what, how, colour) in enumerate(ROWS):
    y = 165 + i * 180
    mid = y + SEAT_H / 2
    r.text(32, y + 16, name, size=21, color=colour)
    r.text(32, y + 40, what, size=13, color=MUTED)
    r.text(32, y + 58, how, size=13, color=MUTED)

    # The common input: the same eight seats in every row.
    for s in range(8):
        x = IX + s * STEP
        r.rect(x, y, SEAT_W, SEAT_H, color=colour, width=1.2)
        r.text(x + SEAT_W / 2, y + 26, "x", size=16, anchor="middle", color=colour)

    if i == 0:
        # A row at a time into Janino's Java, one scalar call a row.
        r.arrow(IX + 7 * STEP + SEAT_W + 4, mid, PX - 12, mid, color=colour)
        r.rect(PX - 10, y - 6, 280, 64, color=colour, width=1.4)
        r.text(PX + 4, y + 14, "Janino-generated Java", size=15, color=colour)
        r.text(PX + 4, y + 36, "Math.sinh once a row, a row at a time", size=12, color=MUTED)
        r.arrow(PX + 270, mid, OX - 12, mid, color=colour)
    elif i == 1:
        # One call a vector; a range test, the common body, and a scalar tail.
        r.arrow(IX + 7 * STEP + SEAT_W + 4, mid, PX - 12, mid, color=colour)
        r.rect(PX - 10, y - 10, 280, 94, color=colour, width=1.8)
        r.text(PX + 4, y + 6, "VFdlibm.sinh: one call", size=15, color=colour)
        r.line(PX, y + 22, PX + 268, y + 22, color=colour, width=1.0)
        r.text(PX + 4, y + 38, "range test, once", size=12, color=MUTED)
        r.text(PX + 4, y + 55, "common-range body over all eight seats", size=12, color=MUTED)
        r.text(PX + 4, y + 72, "outside it: StrictMath, one seat at a time", size=11, color=MUTED)
        r.arrow(PX + 270, mid, OX - 12, mid, color=colour)
    elif i == 2:
        # The emitted loop calls Math once a seat: eight calls, drawn as eight rows, each fed
        # by its own arrow and each returning into one collector that leaves the loop.
        r.rect(PX - 10, y - 10, 280, 130, color=colour, width=1.4)
        r.text(PX + 4, y + 6, "Varka's emitted loop: eight calls", size=13, color=colour)
        for s in range(8):
            gy = y + 24 + 12 * s
            r.rect(PX + 2, gy - 6, 24, 12, color=colour, width=1.0)
            r.text(PX + 14, gy, "M", size=11, anchor="middle", color=colour)
            r.arrow(PX + 28, gy, PX + 250, gy, color=colour, width=0.9)
            # All eight arrows leave one point on the input block and fan to their calls, so
            # the lane order is drawn once rather than as a band of near-parallel lines.
            r.arrow(IX + 7 * STEP + SEAT_W + 4, mid, PX - 4, gy, color=colour, width=0.9)
        r.line(PX + 256, y + 24, PX + 256, y + 110, color=colour, width=1.2)
        # The loop returns at the output seats' centre, not below them.
        r.arrow(PX + 256, mid, OX - 12, mid, color=colour)
    else:
        # One kernel, no call: three paths computed and blended per lane.
        r.arrow(IX + 7 * STEP + SEAT_W + 4, mid, PX - 12, mid, color=colour)
        r.rect(PX - 10, y - 10, 280, 94, color=colour, width=1.8)
        r.text(PX + 4, y + 6, "fused kernel: no call", size=15, color=colour)
        for j, (word, path) in enumerate(
            [("ordinary", ORANGE), ("overflow", RED), ("underflow", AMBER)]
        ):
            yy = y + 30 + j * 18
            r.text(PX + 4, yy, word, size=11, color=path)
            r.line(PX + 66, yy, PX + 190, yy, color=path, width=2.2)
        r.line(PX + 194, y + 30, PX + 194, y + 66, color=MUTED, width=1.0)
        r.text(PX + 200, y + 48, "blend", size=12, color=MUTED)
        r.arrow(PX + 270, mid, OX - 12, mid, color=colour)

    # The output: eight doubles, in every row.
    for s in range(8):
        x = OX + s * STEP
        r.rect(x, y, SEAT_W, SEAT_H, color=colour, width=1.2)
        r.text(x + SEAT_W / 2, y + 26, "y", size=16, anchor="middle", color=colour)

r.note(
    32,
    826,
    "the input seats are the same eight doubles in every row; what differs is what fills them",
    size=16,
)
finish(r, "fig79-how-each-arm-evaluates")
