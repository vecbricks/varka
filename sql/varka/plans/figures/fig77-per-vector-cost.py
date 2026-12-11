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

"""Figure 77: what each arm pays per vector - a schematic of the eight lane seats of one
512-bit vector. The four arms are the four of VARKA-753's run 48633342835; the drawing has no
numbers to take from it, only the shape of each arm's price: a call a seat, one call a vector
with a scalar tail, or no call and a blend across the seats."""

from rough import Rough, finish

DARK = "#343a40"  # stock Spark's codegen
BLUE = "#1c7ed6"  # vfdlibm's public entry
GREY = "#868e96"  # Varka's per-lane call
ORANGE = "#e8590c"  # Varka's port
RED = "#c92a2a"  # the port's overflow path
AMBER = "#f59f00"  # the port's underflow path

X0, SEAT_W, GAP = 380, 68, 12
END = X0 + 8 * SEAT_W + 7 * GAP

r = Rough(1100, 800, seed=7701)
r.text(40, 44, "What each arm pays per vector", size=32)
r.text(
    40,
    80,
    "one 512-bit vector, eight doubles, eight seats; paid once a vector or once a seat",
    size=18,
    color="#5c5f66",
)

# The divider between the arm's name and its seats.
r.line(356, 118, 356, 698, color="#5c5f66", width=1.2)

rows = [
    ("stock Spark", "rows, not vectors", DARK),
    ("per-lane call", "one Math call a double", GREY),
    ("vfdlibm entry", "one call, a range test, a scalar tail", BLUE),
    ("Varka port", "no call, three paths blended", ORANGE),
]
for i, (name, price, colour) in enumerate(rows):
    y = 150 + i * 150
    r.text(40, y + 24, name, size=23, color=colour)
    r.text(40, y + 52, price, size=15, color="#5c5f66")

# Arm 1 and arm 2: a call in every seat.
for i, (word, colour, above) in enumerate(
    [("row", DARK, "one call a row, eight a vector"), ("Math", GREY, "8 Math calls a vector")]
):
    y = 150 + i * 150
    r.text(X0, y - 14, above, size=15, color=colour)
    for s in range(8):
        x = X0 + s * (SEAT_W + GAP)
        r.rect(x, y, SEAT_W, 64, color=colour, width=1.2)
        r.text(x + SEAT_W / 2, y + 32, word, size=15, anchor="middle", color=colour)

# Arm 3: one call takes the common range, and a scalar call finishes the tail.
y = 450
r.text(X0, y - 14, "1 call a vector", size=15, color=BLUE)
r.rect(X0 - 8, y - 4, END - X0 + 16, 72, color=BLUE, width=2.0)
for s in range(8):
    x = X0 + s * (SEAT_W + GAP)
    r.rect(x, y, SEAT_W, 64, color=BLUE, width=0.9)
    r.text(
        x + SEAT_W / 2, y + 32, "common" if s < 7 else "tail", size=12, anchor="middle", color=BLUE
    )
r.text(X0, y + 86, "outside the common range: one StrictMath call a lane", size=13, color=BLUE)

# Arm 4: no call; three paths are computed and one is blended into each seat.
y = 600
r.text(X0, y - 14, "0 calls a vector", size=15, color=ORANGE)
for s in range(8):
    x = X0 + s * (SEAT_W + GAP)
    r.rect(x, y, SEAT_W, 64, color=ORANGE, width=1.3)
    for j, colour in enumerate([ORANGE, RED, AMBER]):
        yy = y + 18 + j * 14
        r.line(x + 6, yy, x + SEAT_W - 6, yy, color=colour, width=1.6)
for j, label in enumerate(["ordinary", "overflow", "underflow"]):
    r.text(END + 14, y + 18 + j * 14, label, size=12, color="#5c5f66")

r.note(
    40,
    744,
    "a call is paid a seat at a time; the port pays one blend a seat instead",
    size=17,
)
r.h = 800
finish(r, "fig77-per-vector-cost")
