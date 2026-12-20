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

"""Figure 83: how many times as fast as stock Spark's projection Varka's first kernel ran, before
and after the lane-read fix, on each committed host, on the world class (stock is the dashed line
at 1.0, higher is better). Every bar is the arm with atan2 in vector code ("port"), Varka's
default and the family of figure 88; each ratio is Spark's time over the arm's within the same
file. Every number is the Per Row(ns) column of the host's VarkaHaversineBenchmark results file,
the port arm is in every one of them."""

from haversine import AFTER, BEFORE, HOST_NAMES, HOSTS, MUTED, NOTES, STOCK, STRIP_RUNS, read
from rough import Rough, finish

data = {}
for label, before, after, lanes in HOSTS:
    b = read(before, lanes=lanes)["world"]
    # The after-the-first-fix bar comes from the same run as figure 86 (STRIP_RUNS), so the
    # figures and Table 1 agree.
    a = read(STRIP_RUNS[label], lanes=lanes)["world"]
    data[label] = (b, a)

r = Rough(1000, 720, seed=8301)
r.text(40, 44, "Varka's kernel against stock Spark", size=36)
r.text(
    40,
    84,
    "times as fast as Spark on each server; 1.0 = Spark, higher is better",
    size=22,
    color=STOCK,
)

BASE = 560
SCALE = 200
yone = BASE - SCALE
r.line(60, BASE, 960, BASE, color=STOCK, width=1.4)
r.line(60, yone, 960, yone, color=STOCK, width=2.0, dash="8 6")

for g, (label, _, after, lanes) in enumerate(HOSTS):
    b, a = data[label]
    x0 = 90 + g * 225
    bars = [("first\nkernel", BEFORE, b["stock"] / b["port"], b["port"])]
    if a:
        bars.append(("after the\nfirst fix", AFTER, a["stock"] / a["port"], a["port"]))
    for i, (name, colour, ratio, ns) in enumerate(bars):
        h = ratio * SCALE
        x = x0 + i * 92
        r.rect(x, BASE - h, 80, h, color=colour, width=2.6)
        # A label that would sit on the stock line goes just inside its bar's top instead.
        y = BASE - h - 24
        if abs(y - 8 - yone) < 20:
            y = BASE - h + 34
        r.text(x + 40, y, "%.2f" % ratio, size=26, anchor="middle", color=colour)
        r.text(x + 40, BASE - 20, "%.0f ns" % ns, size=17, anchor="middle", color=colour)
        r.text(x + 40, BASE + 24, name, size=18, anchor="middle", color=colour)
    r.text(x0 + 86, BASE + 80, HOST_NAMES[label][0], size=21, anchor="middle", color=STOCK)
    r.text(x0 + 86, BASE + 104, HOST_NAMES[label][1], size=21, anchor="middle", color=STOCK)
    note = "%d lanes" % lanes + ("; " + NOTES[label] if label in NOTES else "")
    r.text(x0 + 86, BASE + 128, note, size=17, anchor="middle", color=MUTED)
finish(r, "fig83-three-forms-by-host")
