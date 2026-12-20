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

"""Figure 86: the two fixes on each committed host - how many times as fast as stock Spark Varka's
first kernel ran (the earlier run), then, from one later run of the host, the kernel after the
first fix and after the second fix (the calls in loops of their own, stripCalls); every bar is
the arm with atan2 in vector code ("port", "stripp"), Varka's default and the family of figure
88, and every host's file has it. Each bar is Spark's time over the arm's in its own run, on the
world class (stock is the dashed line at 1.0, higher is better). Every number is the Per Row(ns)
column of a committed VarkaHaversineBenchmark results file. No nanoseconds are drawn: the bars
come from two runs, and a 9V45 runner's speed differs between runs, so only each run's ratio to
its own Spark compares."""

from haversine import AFTER, BEFORE, HOST_NAMES, HOSTS, MUTED, STOCK, STRIP, STRIP_RUNS, read
from rough import Rough, finish

r = Rough(1000, 720, seed=8601)
r.text(40, 44, "Two fixes, server by server", size=36)
r.text(
    40,
    84,
    "times as fast as Spark on each server; 1.0 = Spark in each run, higher is better",
    size=22,
    color=STOCK,
)
# The colours name the bars, since three names do not fit under bars this narrow.
for x, name, colour in (
    (40, "first kernel", BEFORE),
    (270, "after the first fix", AFTER),
    (570, "after the second fix", STRIP),
):
    r.rect(x, 112, 22, 22, color=colour, width=2.4)
    r.text(x + 32, 132, name, size=21, color=colour)

BASE = 580
SCALE = 200
yone = BASE - SCALE
r.line(60, BASE, 960, BASE, color=STOCK, width=1.4)
r.line(60, yone, 960, yone, color=STOCK, width=2.0, dash="8 6")

for g, (label, before, _, lanes) in enumerate(HOSTS):
    b = read(before, lanes=lanes)["world"]
    d = read(STRIP_RUNS[label], lanes=lanes)["world"]
    bars = [
        (BEFORE, b["stock"] / b["port"]),
        (AFTER, d["stock"] / d["port"]),
        (STRIP, d["stock"] / d["stripp"]),
    ]
    x0 = 70 + g * 225
    for i, (colour, ratio) in enumerate(bars):
        h = ratio * SCALE
        x = x0 + i * 62
        r.rect(x, BASE - h, 54, h, color=colour, width=2.4)
        # A label that would sit on the stock line goes just inside its bar's top instead.
        y = BASE - h - 14
        if abs(y - 6 - yone) < 18:
            y = BASE - h + 26
        r.text(x + 27, y, "%.2f" % ratio, size=21, anchor="middle", color=colour)
    cx = x0 + 89
    r.text(cx, BASE + 36, HOST_NAMES[label][0], size=21, anchor="middle", color=STOCK)
    r.text(cx, BASE + 60, HOST_NAMES[label][1], size=21, anchor="middle", color=STOCK)
    r.text(cx, BASE + 86, "%d lanes" % lanes, size=17, anchor="middle", color=MUTED)
finish(r, "fig86-two-fixes-by-host")
