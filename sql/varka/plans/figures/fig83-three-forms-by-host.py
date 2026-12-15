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

"""Figure 83: the time of Varka's two kernels over stock Spark's codegen on the world class,
on each committed host, as a multiple of stock's time per row (stock is 1). Every number is the
Per Row(ns) column of the host's VarkaHaversineBenchmark results file."""

from haversine import HOSTS, read
from rough import Rough, finish

BLUE = "#1c7ed6"
ORANGE = "#e8590c"
DARK = "#343a40"
MUTED = "#5c5f66"

data = {label: read(stem, lanes=lanes)["world"] for label, stem, lanes in HOSTS}

r = Rough(1000, 640, seed=8301)
r.text(40, 44, "First kernel against stock Spark", size=32)
r.text(
    40,
    80,
    "time a row over stock's, the world class, bit for bit the same answers",
    size=17,
    color=MUTED,
)

BASE = 540  # y of the baseline (ratio 0)
SCALE = 270  # pixels for a ratio of 1
r.line(60, BASE, 960, BASE, color=DARK, width=1.4)
yone = BASE - SCALE
r.line(60, yone, 960, yone, color=MUTED, width=1.2, dash="6 6")
r.text(64, yone - 14, "stock Spark = 1", size=14, color=MUTED)

BARS = [("stock", DARK, "stock"), ("call", ORANGE, "kernel"), ("port", BLUE, "kernel,\natan2 port")]
for g, (label, _, lanes) in enumerate(HOSTS):
    x0 = 80 + g * 225
    d = data[label]
    for b, (key, colour, name) in enumerate(BARS):
        ratio = d[key] / d["stock"]
        h = ratio * SCALE
        x = x0 + b * 62
        r.rect(x, BASE - h, 52, h, color=colour, width=2.0)
        r.text(x + 26, BASE - h - 26, "%.2f" % ratio, size=15, anchor="middle", color=colour)
        r.text(x + 26, BASE - h - 10, "%.1f ns" % d[key], size=11, anchor="middle", color=MUTED)
        r.text(x + 26, BASE + 22, name, size=11, anchor="middle", color=colour)
    r.text(x0 + 88, BASE + 66, label, size=17, anchor="middle")
    r.text(x0 + 88, BASE + 88, "%d lanes" % lanes, size=13, anchor="middle", color=MUTED)
finish(r, "fig83-three-forms-by-host")
