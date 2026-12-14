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

"""Figures 79a to 79d: one arm each, four SVGs on one canvas with one time axis. Every figure
runs left to right, from load through compute to store, so the reader sees when each arm
touches the eight rows. Arm 1 is eight separate row cycles staggered along the axis, with no
batch; arms 2 to 4 process all eight rows in one batch, marked by the same bracket, and differ
in what the compute step does: one vfdlibm call with a scalar tail, eight `Math` calls in
sequence, or one fused kernel that blends three paths. The drawings carry no run numbers; they
show the form the benchmark describes."""

from rough import Rough, finish

DARK = "#343a40"  # stock Spark's codegen
BLUE = "#1c7ed6"  # vfdlibm's public entry
GREY = "#868e96"  # Varka's per-lane call
ORANGE = "#e8590c"  # Varka's port
RED = "#c92a2a"  # the port's overflow path
AMBER = "#f59f00"  # the port's underflow path
MUTED = "#5c5f66"

W, H = 760, 540
AXIS_X0, AXIS_X1, AXIS_Y = 58, 706, 470
BATCH_X0, BATCH_X1, BATCH_Y = 58, 704, 408
LOAD_X, STORE_X = 60, 640
SEAT_W, SEAT_H, ROW_STEP = 46, 24, 30
COL_TOP = 112
COL_BOT = COL_TOP + 7 * ROW_STEP + SEAT_H
CYCLE_Y = (COL_TOP + COL_BOT) / 2
MID = 382


def column(r, x, colour, letter):
    """One end of the batch: eight rows stacked so the time axis is free to run left to right."""
    for s in range(8):
        y = COL_TOP + s * ROW_STEP
        r.rect(x, y, SEAT_W, SEAT_H, color=colour, width=1.2)
        r.text(x + SEAT_W / 2, y + SEAT_H / 2, letter, size=13, anchor="middle", color=colour)


def batch(r):
    """The one bracket arms 2 to 4 share: the same span, shape and words in all three, so a
    reader sees that each processes eight rows at once. Arm 1 has no such bracket."""
    r.line(BATCH_X0, BATCH_Y, BATCH_X1, BATCH_Y, color=MUTED, width=1.2)
    r.line(BATCH_X0, BATCH_Y, BATCH_X0, BATCH_Y - 12, color=MUTED, width=1.2)
    r.line(BATCH_X1, BATCH_Y, BATCH_X1, BATCH_Y - 12, color=MUTED, width=1.2)
    r.text(
        MID, BATCH_Y + 16, "one batch: eight rows at once", size=14, anchor="middle", color=MUTED
    )


def time_axis(r, ticks):
    """A shared time axis: left to right, with a tick wherever a figure takes a step in time."""
    r.arrow(AXIS_X0, AXIS_Y, AXIS_X1, AXIS_Y, color=MUTED, width=1.2)
    r.text(AXIS_X1 + 10, AXIS_Y, "time", size=15, color=MUTED)
    for x in ticks:
        r.line(x, AXIS_Y - 5, x, AXIS_Y + 5, color=MUTED, width=0.9)


def frame(seed, title, subtitle):
    r = Rough(W, H, seed=seed)
    r.text(32, 38, title, size=27)
    r.text(32, 68, subtitle, size=15, color=MUTED)
    return r


def arm1():
    r = frame(7901, "Arm 1: stock Spark", "eight row cycles, one scalar call at a time")
    x0, stagger = 76, 60
    for i in range(8):
        y = COL_TOP + i * 34
        x = x0 + i * stagger
        r.text(44, y + 12, str(i + 1), size=11, anchor="middle", color=MUTED)
        r.rect(x, y, SEAT_W, SEAT_H, color=DARK, width=1.3)
        r.text(x + SEAT_W / 2, y + SEAT_H / 2, "x", size=13, anchor="middle", color=DARK)
        r.arrow(x + SEAT_W, y + 12, x + 52, y + 12, color=DARK, width=0.9, head=6)
        r.rect(x + 54, y, 60, SEAT_H, color=DARK, width=1.3)
        r.text(x + 84, y + 12, "sinh", size=12, anchor="middle", color=DARK)
        r.arrow(x + 114, y + 12, x + 118, y + 12, color=DARK, width=0.9, head=6)
        r.rect(x + 120, y, SEAT_W, SEAT_H, color=DARK, width=1.3)
        r.text(x + 143, y + 12, "y", size=13, anchor="middle", color=DARK)
    for dx, word in [(23, "load"), (84, "Math.sinh"), (143, "store")]:
        r.text(x0 + dx, 100, word, size=11, anchor="middle", color=MUTED)
    r.text(MID, BATCH_Y + 16, "no batch", size=16, anchor="middle", color=RED)
    time_axis(r, [x0 + i * stagger for i in range(8)])
    r.note(32, 514, "one scalar call at a time; each row's cycle starts a step later", size=14)
    finish(r, "fig79a-arm1-stock-spark")


def arm2():
    r = frame(7902, "Arm 2: vfdlibm's public entry", "one batch, one call, a scalar tail")
    column(r, LOAD_X, BLUE, "x")
    column(r, STORE_X, BLUE, "y")
    r.text(LOAD_X, 100, "load 8", size=13, color=MUTED)
    r.text(STORE_X, 100, "store 8", size=13, color=MUTED)
    # One gate the whole batch passes through, then the common body over all eight seats.
    r.rect(150, COL_TOP, 56, COL_BOT - COL_TOP, color=BLUE, width=1.6)
    r.text(178, 208, "range", size=12, anchor="middle", color=BLUE)
    r.text(178, 228, "test", size=12, anchor="middle", color=BLUE)
    r.text(178, 248, "once", size=12, anchor="middle", color=MUTED)
    r.rect(250, COL_TOP, 150, COL_BOT - COL_TOP, color=BLUE, width=1.6)
    r.text(325, 210, "common-range", size=12, anchor="middle", color=BLUE)
    r.text(325, 230, "body, eight", size=12, anchor="middle", color=BLUE)
    r.text(325, 250, "seats", size=12, anchor="middle", color=BLUE)
    r.arrow(LOAD_X + SEAT_W, CYCLE_Y, 148, CYCLE_Y, color=BLUE)
    r.arrow(208, CYCLE_Y, 248, CYCLE_Y, color=BLUE)
    r.arrow(402, CYCLE_Y, STORE_X - 2, CYCLE_Y, color=BLUE)
    # The body runs over all eight seats; the tail then overwrites the rare seat's value.
    tc = COL_TOP + 5 * ROW_STEP + SEAT_H / 2
    r.line(402, tc, 430, tc, color=BLUE, width=1.2)
    r.line(430, tc, 430, 386, color=BLUE, width=1.2)
    r.arrow(430, 386, 438, 386, color=BLUE, width=1.2, head=6)
    r.rect(440, 374, 34, 24, color=BLUE, width=1.2)
    r.text(457, 386, "x", size=12, anchor="middle", color=BLUE)
    r.arrow(474, 386, 488, 386, color=BLUE, width=1.2, head=6)
    r.rect(490, 370, 130, 32, color=BLUE, width=1.4)
    r.text(555, 386, "StrictMath, one seat", size=12, anchor="middle", color=BLUE)
    r.line(620, 386, 630, 386, color=BLUE, width=1.2)
    r.line(630, 386, 630, tc, color=BLUE, width=1.2)
    r.arrow(630, tc, STORE_X - 2, tc, color=BLUE, width=1.2, head=6)
    r.text(520, 358, "tail", size=12, color=MUTED)
    batch(r)
    time_axis(r, [148, 208, 250, 402, STORE_X])
    r.note(32, 514, "the tail: one out-of-range seat, one StrictMath call", size=14)
    finish(r, "fig79b-arm2-vfdlibm")


def arm3():
    r = frame(7903, "Arm 3: Varka's per-lane call", "one batch, eight Math calls")
    column(r, LOAD_X, GREY, "x")
    column(r, STORE_X, GREY, "y")
    r.text(LOAD_X, 100, "load 8", size=13, color=MUTED)
    r.text(STORE_X, 100, "store 8", size=13, color=MUTED)
    r.arrow(LOAD_X + SEAT_W, CYCLE_Y, 168, CYCLE_Y, color=GREY)
    centres = []
    for s in range(8):
        x = 172 + s * 56
        r.rect(x, 212, 44, 34, color=GREY, width=1.3)
        r.text(x + 22, 224, str(s + 1), size=11, anchor="middle", color=MUTED)
        r.text(x + 22, 238, "Math", size=11, anchor="middle", color=GREY)
        centres.append(x + 22)
    for s in range(7):
        r.arrow(
            centres[s] + 24, CYCLE_Y, centres[s + 1] - 24, CYCLE_Y, color=GREY, width=0.9, head=8
        )
    r.arrow(610, CYCLE_Y, STORE_X - 2, CYCLE_Y, color=GREY)
    batch(r)
    time_axis(r, centres)
    r.note(32, 514, "one batch, but the eight calls run one after another", size=14)
    finish(r, "fig79c-arm3-per-lane-call")


def arm4():
    r = frame(7904, "Arm 4: Varka's fdlibm port", "one batch, one kernel, no call")
    column(r, LOAD_X, ORANGE, "x")
    column(r, STORE_X, ORANGE, "y")
    r.text(LOAD_X, 100, "load 8", size=13, color=MUTED)
    r.text(STORE_X, 100, "store 8", size=13, color=MUTED)
    r.arrow(LOAD_X + SEAT_W, CYCLE_Y, 198, CYCLE_Y, color=ORANGE)
    r.rect(200, COL_TOP, 400, COL_BOT - COL_TOP, color=ORANGE, width=1.8)
    r.text(216, 132, "one fused kernel, no call", size=14, color=ORANGE)
    for word, colour, y in [
        ("ordinary", ORANGE, 180),
        ("overflow", RED, 226),
        ("underflow", AMBER, 272),
    ]:
        r.text(214, y, word, size=12, color=colour)
        r.line(290, y, 520, y, color=colour, width=3.2)
        r.arrow(522, y, 528, y, color=colour, width=0.9, head=6)
    r.rect(530, 160, 60, 130, color=ORANGE, width=1.4)
    r.text(560, 214, "blend", size=11, anchor="middle", color=ORANGE)
    r.text(560, 236, "per seat", size=11, anchor="middle", color=MUTED)
    r.arrow(602, CYCLE_Y, STORE_X - 2, CYCLE_Y, color=ORANGE)
    batch(r)
    time_axis(r, [LOAD_X + SEAT_W, STORE_X])
    r.note(32, 514, "one step over the whole batch, with no call", size=14)
    finish(r, "fig79d-arm4-varka-port")


arm1()
arm2()
arm3()
arm4()
