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

"""Figure 89: where Varka runs in a physical plan, as explain() shows it - one node, the Project
with the haversine expression, is compiled by Varka; Scan, Filter and Exchange stay Spark's.
No numbers."""

from readerfig import SPARK, VECTOR, box
from rough import Rough, finish

r = Rough(1000, 600, seed=8901)
r.text(40, 44, "Varka compiles one step of the plan", size=36)
r.text(40, 84, "a physical plan as explain() prints it, bottom to top", size=22, color=SPARK)

X, W, H = 330, 340, 70
nodes = [
    (110, "Exchange", SPARK),
    (230, "Project\nhaversine(lat1, lon1, lat2, lon2)", VECTOR),
    (370, "Filter", SPARK),
    (490, "Scan", SPARK),
]
for y, label, colour in nodes:
    box(r, X, y, W, H, colour, label, size=22)
for (y1, _, _), (y2, _, _) in zip(nodes, nodes[1:]):
    r.arrow(X + W / 2, y2, X + W / 2, y1 + H + 2, color=SPARK, width=1.8)
# Rows flow upward: the arrows point from child to parent.
r.text(X + W + 40, 265, "Varka compiles\nthis step", size=26, color=VECTOR)
r.arrow(X + W + 36, 265, X + W + 6, 265, color=VECTOR, width=2.0)
for y, _, colour in nodes:
    if colour == SPARK:
        r.text(X - 30, y + H / 2, "Spark, unchanged", size=24, anchor="end", color=SPARK)
finish(r, "fig89-where-it-runs")
