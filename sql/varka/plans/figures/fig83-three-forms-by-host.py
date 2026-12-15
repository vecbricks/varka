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

"""Figure 83: the time of Varka's default kernel over stock Spark's projection, before and after
the lane-read fix, on each committed host, as a multiple of stock's time per row on the world
class (stock is the line at 1). Every number is the Per Row(ns) column of the host's
VarkaHaversineBenchmark results file, before and after the fix."""

from haversine import AFTER, BEFORE, HOSTS, MUTED, NOTES, STOCK, read
from rough import Rough, finish

data = {}
for label, before, after, lanes in HOSTS:
    b = read(before, lanes=lanes)["world"]
    a = read(after, lanes=lanes)["world"] if after else None
    data[label] = (b, a)

r = Rough(1000, 680, seed=8301)
r.text(40, 44, "Varka's kernel against stock Spark", size=36)
r.text(
    40,
    84,
    "time a row, stock Spark = 1; same bits on every row; lower is faster",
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

for g, (label, _, after, lanes) in enumerate(HOSTS):
    b, a = data[label]
    x0 = 90 + g * 225
    bars = [("before", BEFORE, b["call"] / b["stock"], b["call"])]
    if a:
        bars.append(("after", AFTER, a["call"] / a["stock"], a["call"]))
    for i, (name, colour, ratio, ns) in enumerate(bars):
        h = ratio * SCALE
        x = x0 + i * 92
        r.rect(x, BASE - h, 80, h, color=colour, width=2.6)
        r.text(x + 40, BASE - h - 24, "%.2f" % ratio, size=26, anchor="middle", color=colour)
        r.text(x + 40, BASE - 20, "%.0f ns" % ns, size=17, anchor="middle", color=colour)
        r.text(x + 40, BASE + 24, name, size=18, anchor="middle", color=colour)
    r.text(x0 + 86, BASE + 64, label, size=21, anchor="middle", color=STOCK)
    note = "%d lanes" % lanes + ("; " + NOTES[label] if label in NOTES else "")
    r.text(x0 + 86, BASE + 90, note, size=17, anchor="middle", color=MUTED)
finish(r, "fig83-three-forms-by-host")
