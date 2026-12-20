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

"""Figure 92: the exact vector sin and cos. Lanes go through a vector sin or cos that gives the
same bits as Java's Math; the rare lanes it cannot take exactly (a huge angle, NaN or infinity)
branch out to a Math call and come back. No numbers."""

from readerfig import CALL, SPARK, VECTOR, box
from rough import Rough, finish

r = Rough(1000, 540, seed=9201)
r.text(40, 44, "Exact vector sin and cos, Math only for the odd lane", size=34)
r.text(40, 84, "same bits as Java's Math; most lanes never leave the vector code", size=22,
       color=SPARK)

for i in range(4):
    colour = CALL if i == 2 else VECTOR
    box(r, 40 + i * 70, 230, 60, 50, colour, "", size=18)
r.text(170, 200, "four lanes in", size=20, anchor="middle", color=SPARK)
r.arrow(325, 255, 400, 255, color=VECTOR, width=2.2)
box(r, 405, 215, 240, 80, VECTOR, "vector sin / cos\nsame bits as Math", size=22)
r.arrow(647, 255, 720, 255, color=VECTOR, width=2.2)
for i in range(4):
    box(r, 725 + i * 62, 230, 54, 50, VECTOR, "", size=18)
r.text(850, 200, "four lanes out", size=20, anchor="middle", color=SPARK)
r.text(525, 330, "the usual lanes", size=20, anchor="middle", color=VECTOR)
# The rare lane: out to a Math call and back.
r.line(210, 282, 210, 420, color=CALL, width=2.2)
r.arrow(210, 420, 405, 420, color=CALL, width=2.2)
box(r, 410, 390, 230, 60, CALL, "Math.sin / Math.cos", size=22)
r.line(642, 420, 810, 420, color=CALL, width=2.2)
r.arrow(810, 420, 810, 285, color=CALL, width=2.2)
r.text(210, 480, "rare lane: a huge angle,\nNaN or infinity", size=20, anchor="middle",
       color=CALL)
r.text(525, 500, "one lane at a time, then back in its seat", size=20, anchor="middle",
       color=CALL)
finish(r, "fig92-exact-vector-sin-cos")
