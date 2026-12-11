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

"""Figures 79a to 79d: one arm each, four SVGs. Every figure is drawn on the same canvas, with
the same eight input seats and the same eight output seats, so the four can be read side by
side and each stands alone under its own paragraph. What differs is the middle: stock Spark's
scalar row loop, vfdlibm's one call with a range test and a scalar tail, Varka's eight `Math`
calls in one loop, and the port's one fused kernel. The drawings carry no run numbers; they
show the form the benchmark describes."""

from rough import Rough, finish

DARK = "#343a40"  # stock Spark's codegen
BLUE = "#1c7ed6"  # vfdlibm's public entry
GREY = "#868e96"  # Varka's per-lane call
ORANGE = "#e8590c"  # Varka's port
RED = "#c92a2a"  # the port's overflow path
AMBER = "#f59f00"  # the port's underflow path
MUTED = "#5c5f66"

W, H = 760, 480
X0, SEAT_W, STEP, SEAT_H = 77, 60, 78, 46
MID = W / 2
BOX_X, BOX_Y, BOX_W, BOX_H = 56, 196, 648, 136


def seats(r, y, colour, letter):
    """The same eight seats in every figure: the shared input, or the output it fills."""
    for s in range(8):
        x = X0 + s * STEP
        r.rect(x, y, SEAT_W, SEAT_H, color=colour, width=1.4)
        r.text(x + SEAT_W / 2, y + SEAT_H / 2, letter, size=20, anchor="middle", color=colour)


def frame(seed, title, subtitle, colour, note):
    """The four figures' common frame: title, the shared input seats, an empty middle, the
    shared output seats, and the arm's one-line note."""
    r = Rough(W, H, seed=seed)
    r.text(32, 40, title, size=28)
    r.text(32, 74, subtitle, size=16, color=MUTED)
    r.text(X0, 106, "input: eight doubles", size=15, color=MUTED)
    seats(r, 118, colour, "x")
    r.arrow(MID, 168, MID, 192, color=colour)
    seats(r, 356, colour, "y")
    r.arrow(MID, 334, MID, 352, color=colour)
    r.text(MID, 424, "output: eight doubles", size=15, anchor="middle", color=MUTED)
    r.note(32, 452, note, size=16)
    return r


def arm1():
    title = "Arm 1: stock Spark"
    r = frame(
        7901,
        title,
        "Janino-generated Java, a row at a time",
        DARK,
        "the baseline: no vector, one scalar call a row",
    )
    r.rect(BOX_X, BOX_Y, BOX_W, BOX_H, color=DARK, width=1.6)
    r.text(72, 214, "Janino-generated Java", size=16, color=DARK)
    for i, s in enumerate(["row 1", "row 2", "row 3"]):
        y = 240 + i * 22
        r.text(76, y, s, size=15, color=MUTED)
        r.text(160, y, "x -> Math.sinh -> y", size=15, color=DARK)
    r.text(160, 312, ". . . eight rows a vector", size=14, color=MUTED)
    finish(r, "fig79a-arm1-stock-spark")


def arm2():
    r = frame(
        7902,
        "Arm 2: vfdlibm's public entry",
        "one VFdlibm call a vector, its bodies inlined",
        BLUE,
        "wins sinh and cosh on ordinary data",
    )
    r.rect(BOX_X, BOX_Y, BOX_W, BOX_H, color=BLUE, width=1.8)
    r.text(72, 214, "VFdlibm.sinh: one call a vector", size=16, color=BLUE)
    stages = [
        (72, 176, "range test", "once"),
        (286, 200, "common-range body", "over eight seats"),
        (524, 168, "outside it: StrictMath", "one seat at a time"),
    ]
    for x, w, top, bottom in stages:
        r.rect(x, 228, w, 80, color=BLUE, width=1.2)
        r.text(x + w / 2, 256, top, size=14, anchor="middle", color=BLUE)
        r.text(x + w / 2, 282, bottom, size=13, anchor="middle", color=MUTED)
    r.arrow(250, 268, 284, 268, color=BLUE, width=1.0)
    r.arrow(488, 268, 522, 268, color=BLUE, width=1.0)
    finish(r, "fig79b-arm2-vfdlibm")


def arm3():
    r = frame(
        7903,
        "Arm 3: Varka's per-lane call",
        "the emitted loop, one Math call a seat",
        GREY,
        "the form the port replaces: eight calls a vector",
    )
    # The loop's frame is open at the bottom, where its one output leaves.
    r.line(BOX_X, BOX_Y, BOX_X + BOX_W, BOX_Y, color=GREY, width=1.2)
    r.line(BOX_X, BOX_Y, BOX_X, BOX_Y + BOX_H, color=GREY, width=1.2)
    r.line(BOX_X + BOX_W, BOX_Y, BOX_X + BOX_W, BOX_Y + BOX_H, color=GREY, width=1.2)
    centres = [X0 + s * STEP + SEAT_W / 2 for s in range(8)]
    for c in centres:
        r.arrow(c, 168, c, 218, color=GREY, width=0.9)
        r.rect(c - 24, 220, 48, 26, color=GREY, width=1.0)
        r.text(c, 233, "Math", size=13, anchor="middle", color=GREY)
        r.arrow(c, 248, c, 270, color=GREY, width=0.9)
    r.line(centres[0], 272, centres[-1], 272, color=GREY, width=1.4)
    r.text(72, 312, "Varka's emitted loop: eight calls a vector, one a seat", size=14, color=MUTED)
    r.arrow(MID, 274, MID, 352, color=GREY)
    finish(r, "fig79c-arm3-per-lane-call")


def arm4():
    r = frame(
        7904,
        "Arm 4: Varka's fdlibm port",
        "one fused kernel as IR, no call at all",
        ORANGE,
        "no call: three paths, blended one a seat",
    )
    r.rect(BOX_X, BOX_Y, BOX_W, BOX_H, color=ORANGE, width=1.8)
    r.text(72, 214, "fused kernel: no call", size=16, color=ORANGE)
    for j, (word, path) in enumerate(
        [("ordinary", ORANGE), ("overflow", RED), ("underflow", AMBER)]
    ):
        y = 242 + j * 24
        r.text(76, y, word, size=14, color=path)
        r.line(188, y, 500, y, color=path, width=2.4)
        # Eight ticks on each path say it is computed for all eight seats, not one.
        for s in range(8):
            x = 188 + s * 44
            r.line(x, y - 5, x, y + 5, color=path, width=0.8)
        r.arrow(504, y, 536, 245 + j * 17, color=path, width=0.9)
    r.rect(540, 228, 150, 68, color=ORANGE, width=1.4)
    r.text(615, 252, "blend", size=15, anchor="middle", color=ORANGE)
    r.text(615, 276, "one path a seat", size=13, anchor="middle", color=MUTED)
    r.text(76, 312, "every path runs for every seat", size=14, color=MUTED)
    finish(r, "fig79d-arm4-varka-port")


arm1()
arm2()
arm3()
arm4()
