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
"""Figure 95: the post on a proved range rule. Three number lines, for x, for x / 12 as the range
analysis bounded it before #2404, and as it bounds it after. The band is the range the analysis
answers, the dot is the value the int lane holds. Not to scale: only the order of the marks and
the gaps named beside them carry meaning. A diagram: it reads no data."""

from rough import Rough, finish

GREY = "#5c5f66"
RANGE = "#1c7ed6"
VALUE = "#d9480f"
LEFT, RIGHT = 60, 940
r = Rough(1000, 640, seed=9501)
r.text(40, 44, "Division brings the range back inside an int, but not around the value", size=28)


def panel(y, title, lo_x, hi_x, lo, hi, dot_x, dot, verdict):
    r.text(40, y - 70, title, size=22)
    r.line(LEFT, y, RIGHT, y, color=GREY, width=1.4)
    r.rect(lo_x, y - 14, hi_x - lo_x, 28, color=RANGE, width=2.2)
    r.text(lo_x, y - 30, lo, size=18, color=RANGE, anchor="middle")
    r.text(hi_x, y - 30, hi, size=18, color=RANGE, anchor="middle")
    r.ellipse(dot_x, y, 7, 7, color=VALUE, width=3.4)
    r.text(dot_x, y + 32, dot, size=18, color=VALUE, anchor="middle")
    r.text(RIGHT, y + 60, verdict, size=18, color=GREY, anchor="end")


def int_end(x, y, word):
    r.line(x, y - 22, x, y + 22, color=GREY, width=2.0, dash="5 5")
    r.text(x, y + 56, word, size=16, color=GREY, anchor="middle")


# x: the range runs past the top of an int, and the value has wrapped to the bottom.
int_end(120, 170, "smallest int")
int_end(850, 170, "largest int")
panel(
    170,
    "x, before the division",
    220,
    920,
    "-2,147,483,600",
    "2,147,483,664",
    120,
    "x holds -2,147,483,648",
    "",
)
panel(
    360,
    "x / 12, the old rule: the ends divided",
    300,
    820,
    "-178,956,966",
    "178,956,972",
    190,
    "x / 12 holds -178,956,970",
    "outside its range, by 4",
)
panel(
    550,
    "x / 12, after the fix: the whole int range divided",
    190,
    810,
    "-178,956,970",
    "178,956,970",
    190,
    "x / 12 holds -178,956,970",
    "inside its range",
)
for x, word in (
    (60, "band: the range Varka answers"),
    (360, "dot: the value in the int"),
    (620, "not to scale"),
):
    r.text(x, 618, word, size=16, color=GREY)
finish(r, "fig95-the-value-outside-its-range")
