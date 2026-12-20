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

"""Figure 88: the journey on the 512-bit AVX-512 server (AMD EPYC 9V45) - how many times as fast
as Spark the projection ran with Varka's first vector kernel, after the first fix, after the
second fix, and with the exact vector sin and cos; Spark is 1.0 and higher is better. Every
number is the Per Row(ns) column of a committed VarkaHaversineBenchmark results file, world
class, as the post's Table 1 reads them: the first kernel from the run before the first fix
(epyc9v45, the atan2 fdlibm port arm), the other three bars from run epyc9v45-774d (master after
part 774d): the atan2 port arm, the stripCalls arm with the atan2 port, and the arm with sin and
cos the Intel port, atan2 the per-lane call. Each ratio is within its own run, Spark's time over
the arm's."""

from haversine import AFTER, BEFORE, STOCK, STRIP, read
from rough import Rough, finish

before = read("epyc9v45", lanes=8)["world"]
later = read("epyc9v45-774d", lanes=8)["world"]
bars = [
    ("Spark", STOCK, 1.0),
    ("our first\nvector kernel", BEFORE, before["stock"] / before["port"]),
    ("after the\nfirst fix", AFTER, later["stock"] / later["port"]),
    ("after the\nsecond fix", STRIP, later["stock"] / later["stripp"]),
    ("exact vector\nsin and cos", STRIP, later["stock"] / later["intel"]),
]
assert bars[1][2] < 1.0 < bars[2][2] < bars[3][2] < bars[4][2]

r = Rough(1000, 640, seed=8801)
r.text(40, 44, "Slower first, then faster than Spark", size=36)
r.text(
    40,
    84,
    "times as fast as Spark on one server; 1.0 = Spark, higher is better",
    size=22,
    color=STOCK,
)

BASE, SCALE, W, GAP, X0 = 530, 180, 130, 52, 50
r.line(30, BASE, 975, BASE, color=STOCK, width=1.4)
yone = BASE - SCALE
r.line(30, yone, 975, yone, color=STOCK, width=1.6, dash="8 6")
for i, (name, colour, ratio) in enumerate(bars):
    x = X0 + i * (W + GAP)
    h = ratio * SCALE
    r.rect(x, BASE - h, W, h, color=colour, width=2.4)
    # A label above a bar shorter than Spark's would sit on the dashed 1.0 line: put it inside.
    ly = BASE - h + 36 if ratio < 1.0 else BASE - h - 22
    r.text(x + W / 2, ly, "%.2f" % ratio, size=26, anchor="middle", color=colour)
    r.text(x + W / 2, BASE + 44, name, size=20, anchor="middle", color=colour)
r.text(500, 622, "AVX-512, 512 bits (AMD EPYC 9V45)", size=22, anchor="middle", color=STOCK)
finish(r, "fig88-the-journey")
