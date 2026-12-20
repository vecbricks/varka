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

"""Figure 90: one row at a time against four rows at once. Left, Spark's generated code takes the
rows through the expression one by one. Right, Varka holds four rows' values in the four seats
(lanes) of one vector register, and one arithmetic step works on all four; a Math.sin call takes
one seat out at a time. Four lanes is the 256-bit AVX2 server (AMD EPYC 7763). No numbers beyond
the lane count."""

from readerfig import CALL, SPARK, VECTOR, box
from rough import Rough, finish

r = Rough(1000, 640, seed=9001)
r.text(40, 44, "Four rows at once, but a Math call takes one", size=34)
r.line(500, 100, 500, 560, color=SPARK, width=1.2, dash="6 6")

# Left: Spark, one row at a time.
r.text(250, 120, "Spark: one row at a time", size=26, anchor="middle", color=SPARK)
for i in range(4):
    y = 170 + i * 80
    box(r, 40, y, 90, 50, SPARK, "row %d" % (i + 1), size=20)
    r.arrow(132, y + 25, 190, y + 25, color=SPARK, width=1.8)
    box(r, 192, y, 170, 50, SPARK, "the expression", size=20)
    r.arrow(364, y + 25, 408, y + 25, color=SPARK, width=1.8)
    r.text(412, y + 25, "answer", size=18, anchor="start", color=SPARK)
r.text(250, 520, "four steps for four rows", size=22, anchor="middle", color=SPARK)

# Right: Varka, one register of four seats.
r.text(750, 120, "Varka: four rows at once", size=26, anchor="middle", color=VECTOR)
r.text(750, 160, "one vector register, four seats (lanes)", size=20, anchor="middle", color=VECTOR)
for i in range(4):
    box(r, 560 + i * 90, 190, 80, 56, VECTOR, "row %d" % (i + 1), size=20)
r.arrow(750, 250, 750, 300, color=VECTOR, width=2.0)
box(r, 560, 304, 350, 50, VECTOR, "add, multiply: one step", size=22)
r.arrow(750, 358, 750, 400, color=VECTOR, width=2.0)
for i in range(4):
    colour = CALL if i == 1 else VECTOR
    box(r, 560 + i * 90, 404, 80, 50, colour, "row %d" % (i + 1), size=20)
# A Math.sin call: one seat leaves the register, is worked on alone, and goes back.
r.arrow(695, 454, 695, 486, color=CALL, width=2.0)
box(r, 610, 488, 170, 46, CALL, "Math.sin", size=22)
r.arrow(780, 511, 830, 511, color=CALL, width=2.0)
r.text(850, 511, "back in\nthe seat", size=18, anchor="start", color=CALL)
r.text(750, 580, "a Math call: one seat at a time", size=22, anchor="middle", color=CALL)
r.text(960, 612, "eight seats on AVX-512", size=18, anchor="end", color=SPARK)
finish(r, "fig90-rows-and-lanes")
