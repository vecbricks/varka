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

"""Figure 84: the per-lane call before and after the fix, as a lane diagram: chained, where
lane k is read from the vector lane k-1 was inserted into, and independent, where every lane is
read from the untouched source. The ratios drawn are the laptop probe's, read from its record."""

import os

from haversine import M8
from rough import Rough, finish

REC = open(os.path.join(M8, "results/VARKA-789-chained-lane-calls.md")).read()
CHAIN = "1.4-1.8 (4 lanes)"
for s in (CHAIN, "laneI keeps the same extract", "0.85-1.1x scalar"):
    assert s in REC, s

RED = "#c92a2a"
BLUE = "#1c7ed6"
DARK = "#343a40"
MUTED = "#5c5f66"

r = Rough(1000, 640, seed=8401)
r.text(40, 44, "Four calls, in a row or side by side", size=32)
r.text(
    40,
    80,
    "the same extract, call and insert per lane; only where the read comes from moves",
    size=17,
    color=MUTED,
)


def panel(x0, title, colour, chained, footer):
    r.text(x0 + 210, 126, title, size=24, anchor="middle", color=colour)
    r.rect(x0, 150, 420, 50, color=DARK, width=1.6)
    r.text(x0 + 210, 175, "source vector", size=17, anchor="middle", color=DARK)
    for k in range(4):
        x = x0 + 10 + k * 104
        r.arrow(x + 45, 200, x + 45, 262, color=DARK, width=1.2)
        r.rect(x, 262, 90, 44, color=colour, width=1.8)
        r.text(x + 45, 284, "Math.sin", size=15, anchor="middle", color=colour)
        r.arrow(x + 45, 306, x + 45, 386, color=DARK, width=1.2)
        r.rect(x, 386, 90, 40, color=DARK, width=1.4)
        r.text(x + 45, 406, "insert %d" % k, size=14, anchor="middle", color=DARK)
        if chained and k < 3:
            r.arrow(x + 90, 406, x + 104 + 20, 236, color=RED, width=2.0)
    r.rect(x0, 450, 420, 44, color=DARK, width=1.6)
    r.text(x0 + 210, 472, "result vector", size=17, anchor="middle", color=DARK)
    r.text(x0 + 210, 530, footer, size=16, anchor="middle", color=colour)


panel(40, "before: chained", RED, True, "next lane waits for the last result")
panel(540, "after: independent", BLUE, False, "the core overlaps the four calls")
r.note(
    40,
    590,
    "laptop probe: chained 1.4 to 1.8 times a scalar loop at four lanes, independent 0.85 to 1.1",
    size=15,
)
finish(r, "fig84-chained-and-independent-lanes")
