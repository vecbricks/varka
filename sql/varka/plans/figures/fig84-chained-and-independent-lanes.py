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

from haversine import AFTER, BEFORE, M8, STOCK
from rough import Rough, finish

REC = open(os.path.join(M8, "results/VARKA-789-chained-lane-calls.md")).read()
for s in ("1.4-1.8 (4 lanes)", "laneI keeps the same extract", "0.85-1.1x scalar"):
    assert s in REC, s

r = Rough(1000, 660, seed=8401)
r.text(40, 44, "Four calls, in a row or side by side", size=36)
r.text(
    40,
    84,
    "the same read, call and insert for each lane; only where the read comes from moves",
    size=20,
    color=STOCK,
)


def panel(x0, title, colour, chained, footer):
    r.text(x0 + 215, 132, title, size=28, anchor="middle", color=colour)
    r.rect(x0, 160, 430, 50, color=STOCK, width=1.8)
    r.text(x0 + 215, 185, "source vector", size=21, anchor="middle", color=STOCK)
    for k in range(4):
        x = x0 + 8 + k * 106
        r.arrow(x + 45, 210, x + 45, 270, color=STOCK, width=1.4)
        r.rect(x, 270, 92, 46, color=colour, width=2.4)
        r.text(x + 46, 293, "sin", size=21, anchor="middle", color=colour)
        r.arrow(x + 46, 316, x + 46, 386, color=STOCK, width=1.4)
        r.rect(x, 386, 92, 42, color=STOCK, width=1.6)
        r.text(x + 46, 407, "put %d" % k, size=18, anchor="middle", color=STOCK)
        if chained and k < 3:
            r.arrow(x + 92, 407, x + 106 + 22, 246, color=colour, width=2.6)
    r.rect(x0, 450, 430, 46, color=STOCK, width=1.8)
    r.text(x0 + 215, 473, "result vector", size=21, anchor="middle", color=STOCK)
    r.text(x0 + 215, 530, footer, size=21, anchor="middle", color=colour)


panel(30, "before: chained", BEFORE, True, "each read waits for the last call")
panel(540, "after: independent", AFTER, False, "the core overlaps the four calls")
r.note(
    40,
    600,
    "laptop probe: chained 1.4 to 1.8 times a plain loop at four lanes, independent 0.85 to 1.1",
    size=19,
)
finish(r, "fig84-chained-and-independent-lanes")
