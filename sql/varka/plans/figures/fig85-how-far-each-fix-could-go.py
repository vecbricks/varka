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

"""Figure 85: how far each fix went - the EPYC 7763's run of the strip (row 784b's run, world
class), every arm of it from that one run, as a ladder from the slowest to the fastest, the kernel
before the lane-read fix from the earlier run, stock Spark a line. Every number is a Per Row(ns)
of the committed files, and the count of differing rows is read from the exactness line of the
same run."""

import re

from haversine import AFTER, BEFORE, STOCK, WRONG, path, read
from rough import Rough, finish

# Row 784b's run (benchmark.yml 49860826986): every arm after the fix, the strip's two included.
text = open(path("epyc7763-784b")).read()
d = read("epyc7763-784b", lanes=4)["world"]
before = read("epyc7763", lanes=4)["world"]
m = re.search(r"world, any two points, Vector API lanewise[^:]*: (\d+) of 8192 rows differ", text)
assert m, "lanewise exactness line"
ROWS = int(m.group(1))

RUNGS = [
    (before["call"], "Varka kernel, before the fix", BEFORE, ""),
    (d["call"], "Varka kernel, after the fix", AFTER, ""),
    (d["port"], "the same, atan2 inline", AFTER, ""),
    (d["stripk"], "stripCalls", AFTER, ""),
    (d["stripp"], "stripCalls, atan2 inline", AFTER, ""),
    (d["strip"], "hand-written: calls over a buffer", AFTER, "not the kernel"),
    (d["lanewise"], "Vector API's own sin, cos, atan2", WRONG, "%d of 8,192 rows differ" % ROWS),
]
assert [t for t, *_ in RUNGS] == sorted((t for t, *_ in RUNGS), reverse=True)

r = Rough(1000, 760, seed=8501)
r.text(40, 44, "How far each fix went", size=36)
r.text(40, 84, "ns a row on an EPYC 7763; red does not give Spark's bits", size=22, color=STOCK)
X0, SCALE = 380, 5.0
xs = X0 + d["stock"] * SCALE
for i, (ns, label, colour, note) in enumerate(RUNGS):
    y = 130 + i * 80
    r.text(40, y + 26, label, size=22, color=STOCK)
    r.rect(X0, y, ns * SCALE, 52, color=colour, width=2.6)
    tail = "%.1f" % ns + (", " + note if note else "")
    if X0 + ns * SCALE + 10 + len(tail) * 9 > 990:
        r.text(X0 + ns * SCALE - 10, y + 26, tail, size=20, anchor="end", color=colour)
    else:
        r.text(X0 + ns * SCALE + 12, y + 26, tail, size=20, color=colour)
r.line(xs, 112, xs, 700, color=STOCK, width=2.2, dash="8 6")
r.text(xs + 8, 716, "stock Spark: %.1f" % d["stock"], size=21, color=STOCK)
finish(r, "fig85-how-far-each-fix-could-go")
