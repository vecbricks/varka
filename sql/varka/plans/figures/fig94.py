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
"""Figure 94: a DECIMAL above 18 digits as a pair of 64-bit lanes (row 359's layout P). Arrow
stores each value as sixteen bytes, the low word first; a 256-bit kernel loads two vectors of four
longs and splits them with the even and the odd shuffle into one vector of low words and one of
high words, one row per lane, so every operator is lanewise. A DECIMAL of 18 digits or fewer is one
long a row and needs no pair. A diagram: it reads no data."""

from rough import STROKE as STROKE_DARK
from rough import Rough, finish

GREY = "#5c5f66"
LO = "#1c7ed6"
HI = "#e8590c"
W = 64
H = 44
r = Rough(1000, 600, seed=9401)
r.text(40, 44, "A 38-digit decimal is two 64-bit lanes", size=32)
r.text(
    40,
    80,
    "how a 256-bit kernel reads Arrow's sixteen-byte decimals: four rows, one per lane",
    size=18,
    color=GREY,
)


def cell(x, y, word, c):
    r.rect(x, y, W - 6, H, color=c, width=1.8)
    r.text(x + (W - 6) / 2, y + 29, word, size=20, anchor="middle", color=c)


# Arrow's buffer: eight longs, (lo, hi) per row, read as two 256-bit loads.
x0, y0 = 40, 176
r.text(x0, 122, "Arrow's buffer, sixteen bytes a row, low word first", size=20)
for k in range(8):
    row, hi = divmod(k, 2)
    cell(x0 + k * W, y0, ("hi" if hi else "lo") + str(row), HI if hi else LO)
for j, name in enumerate(("load a", "load b")):
    xa, xb = x0 + j * 4 * W, x0 + (j + 1) * 4 * W - 6
    r.line(xa, y0 - 8, xb, y0 - 8, color=GREY, width=1.4)
    r.text((xa + xb) / 2, y0 - 18, name, size=18, anchor="middle", color=GREY)

# The two shuffles, one vector each, side by side.
y1 = 330
xs = (x0, x0 + 4 * W + 120)
for i, (name, c, word) in enumerate(
    (("a.rearrange(EVEN, b)", LO, "lo"), ("a.rearrange(ODD, b)", HI, "hi"))
):
    for lane in range(4):
        cell(xs[i] + lane * W, y1, word + str(lane), c)
    # Each shuffle reads both loads, so its arrow leaves the middle of the buffer.
    r.arrow(
        x0 + 4 * W - 3 + (i * 2 - 1) * 14,
        y0 + H + 8,
        xs[i] + 2 * W - 3,
        y1 - 34,
        color=c,
        width=1.6,
    )
    r.text(xs[i] + 2 * W - 3, y1 - 12, name, size=18, anchor="middle", color=c)
    r.text(
        xs[i] + 2 * W - 3,
        y1 + H + 26,
        ("low" if i == 0 else "high") + " words, lanes 0 to 3",
        size=17,
        anchor="middle",
        color=GREY,
    )

# What it buys.
y2 = 450
r.text(x0, y2, "then every operator is lanewise, one row per lane:", size=20)
notes = [
    "compare: the high words signed, then the low words unsigned",
    "add: the carry is a compare in the same lane",
    "store: the inverse interleave",
]
for i, t in enumerate(notes):
    r.text(x0 + 16, y2 + 34 + i * 30, t, size=18, color=GREY)
r.rect(700, 176, 260, 110, color=STROKE_DARK, width=1.4)
r.text(716, 210, "DECIMAL(18) and below:", size=18)
r.text(716, 240, "one long a row, no pair", size=18, color=GREY)
r.text(716, 268, "(the unscaled value)", size=18, color=GREY)
finish(r, "fig94-decimal-lane-pair")
print("fig94")
