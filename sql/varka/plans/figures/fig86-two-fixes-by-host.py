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

"""Figure 86: the two fixes on each committed host - Varka's kernel before the lane-read fix (the
earlier run), then, from one later run of the host, the kernel after it, under the second fix
(the calls in loops of their own, stripCalls) and under the second fix with atan2 as vector code,
Varka's default; each bar its time a row over stock Spark's in its own run, on the world class
(stock is the line at 1). Every number is the Per Row(ns) column of a committed
VarkaHaversineBenchmark results file. No nanoseconds are drawn: the bars come from two runs, and
a 9V45 runner's speed differs between runs, so only each run's ratio to its own Spark compares."""

from haversine import AFTER, BEFORE, HOSTS, MUTED, STOCK, STRIP, STRIP_RUNS, read
from rough import Rough, finish

r = Rough(1000, 700, seed=8601)
r.text(40, 44, "Two fixes, server by server", size=36)
r.text(
    40,
    84,
    "time a row, stock Spark = 1 in each run; same bits on every row; lower is faster",
    size=22,
    color=STOCK,
)

BASE = 560
SCALE = 270
yone = BASE - SCALE
r.line(60, BASE, 960, BASE, color=STOCK, width=1.4)
r.line(60, yone, 960, yone, color=STOCK, width=2.0, dash="8 6")
r.text(960, yone - 70, "stock Spark = 1", size=20, anchor="end", color=STOCK)
r.arrow(950, yone - 56, 950, yone - 6, color=STOCK, width=1.4)

for g, (label, before, _, lanes) in enumerate(HOSTS):
    b = read(before, lanes=lanes)["world"]
    d = read(STRIP_RUNS[label], lanes=lanes)["world"]
    bars = [
        ("before", BEFORE, b["call"] / b["stock"]),
        ("fix 1", AFTER, d["call"] / d["stock"]),
        ("fix 2", STRIP, d["stripk"] / d["stock"]),
    ]
    if "stripp" in d:
        bars.append(("+atan2", STRIP, d["stripp"] / d["stock"]))
    x0 = 70 + g * 225
    for i, (name, colour, ratio) in enumerate(bars):
        h = ratio * SCALE
        x = x0 + i * 50
        r.rect(x, BASE - h, 44, h, color=colour, width=2.4)
        # A label that would sit on the stock line goes just inside its bar's top instead.
        y = BASE - h - 18 if abs(BASE - h - 18 - yone) > 14 else BASE - h + 22
        r.text(x + 22, y, "%.2f" % ratio, size=19, anchor="middle", color=colour)
        r.text(x + 22, BASE + 24, name, size=15, anchor="middle", color=colour)
    if "stripp" not in d:
        r.text(x0 + 172, BASE - 18, "not run", size=14, anchor="middle", color=MUTED)
    r.text(x0 + 97, BASE + 64, label, size=21, anchor="middle", color=STOCK)
    r.text(x0 + 97, BASE + 90, "%d lanes" % lanes, size=17, anchor="middle", color=MUTED)
finish(r, "fig86-two-fixes-by-host")
