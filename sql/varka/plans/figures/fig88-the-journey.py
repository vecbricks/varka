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

"""Figure 88: the journey on the 256-bit AVX2 server (AMD EPYC 7763) - how many times as fast as
Spark the projection ran with Varka's first vector kernel, after the first fix, and after the
second fix; Spark is 1.0 and higher is better. Every number is the Per Row(ns) column of a
committed VarkaHaversineBenchmark results file, world class, as the post's Table 1 reads them:
the first kernel from the run before the first fix (epyc7763), the first and second fix from run
epyc7763-784b (Table 1's 61.2 and 51.3 ns); every bar is the arm with atan2 in vector code,
Varka's default, as the post's headline; each ratio is within its own run, Spark's time over
the arm's. The last bar, the exact vector sin and cos, is not measured yet and stays empty."""

from haversine import AFTER, BEFORE, STOCK, STRIP, read
from readerfig import box
from rough import Rough, finish

before = read("epyc7763", lanes=4)["world"]
later = read("epyc7763-784b", lanes=4)["world"]
bars = [
    ("Spark", STOCK, 1.0),
    ("our first\nvector kernel", BEFORE, before["stock"] / before["port"]),
    ("after the\nfirst fix", AFTER, later["stock"] / later["port"]),
    ("after the\nsecond fix", STRIP, later["stock"] / later["stripp"]),
]
assert bars[1][2] < 1.0 < bars[2][2] < bars[3][2]

r = Rough(1000, 640, seed=8801)
r.text(40, 44, "Slower first, then faster than Spark", size=36)
r.text(
    40,
    84,
    "times as fast as Spark on one server; 1.0 = Spark, higher is better",
    size=22,
    color=STOCK,
)

BASE, SCALE, W, GAP, X0 = 520, 250, 130, 52, 50
r.line(30, BASE, 975, BASE, color=STOCK, width=1.4)
yone = BASE - SCALE
r.line(30, yone, 975, yone, color=STOCK, width=1.6, dash="8 6")
for i, (name, colour, ratio) in enumerate(bars):
    x = X0 + i * (W + GAP)
    h = ratio * SCALE
    r.rect(x, BASE - h, W, h, color=colour, width=2.4)
    r.text(x + W / 2, BASE - h - 22, "%.2f" % ratio, size=26, anchor="middle", color=colour)
    r.text(x + W / 2, BASE + 44, name, size=20, anchor="middle", color=colour)
x = X0 + 4 * (W + GAP)
box(r, x, BASE - 200, W, 200, STRIP, dash="8 6")
r.text(x + W / 2, BASE - 225, "?", size=26, anchor="middle", color=STRIP)
r.text(
    x + W / 2,
    BASE + 44,
    "exact vector sin\nand cos (measuring)",
    size=20,
    anchor="middle",
    color=STRIP,
)
r.text(500, 612, "one 256-bit AVX2 server (AMD EPYC 7763)", size=22, anchor="middle", color=STOCK)
finish(r, "fig88-the-journey")
