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

"""Figure 91: the second fix as three boxes. A vector loop over the batch does the arithmetic four
rows at once; a tight loop of Math.sin calls, row after row, lets the CPU overlap the calls; a
vector loop goes on with the results. Arrows carry the batch's values between them. No numbers."""

from readerfig import CALL, SPARK, VECTOR, box
from rough import Rough, finish

r = Rough(1000, 500, seed=9101)
r.text(40, 44, "Each Math call gets a loop of its own", size=36)
r.text(40, 84, "the second fix: the batch of rows passes through three loops", size=22, color=SPARK)

W, H, Y = 250, 190, 190
xs = [40, 375, 710]
box(r, xs[0], Y, W, H, VECTOR)
r.text(xs[0] + W / 2, Y + 50, "1. Vector loop", size=24, anchor="middle", color=VECTOR)
r.text(
    xs[0] + W / 2, Y + 115, "arithmetic,\nfour rows at once", size=21, anchor="middle", color=VECTOR
)
box(r, xs[1], Y, W, H, CALL)
r.text(xs[1] + W / 2, Y + 50, "2. Tight loop", size=24, anchor="middle", color=CALL)
r.text(
    xs[1] + W / 2,
    Y + 115,
    "Math.sin, row after\nrow; the CPU overlaps\nthe calls",
    size=21,
    anchor="middle",
    color=CALL,
)
box(r, xs[2], Y, W, H, VECTOR)
r.text(xs[2] + W / 2, Y + 50, "3. Vector loop", size=24, anchor="middle", color=VECTOR)
r.text(
    xs[2] + W / 2,
    Y + 115,
    "arithmetic again,\nfour rows at once",
    size=21,
    anchor="middle",
    color=VECTOR,
)
for a, b in [(0, 1), (1, 2)]:
    r.arrow(xs[a] + W + 4, Y + 95, xs[b] - 4, Y + 95, color=SPARK, width=2.2)
    r.text(
        (xs[a] + W + xs[b]) / 2,
        Y + 62,
        "values\nof the\nbatch",
        size=17,
        anchor="middle",
        color=SPARK,
    )
r.text(
    500,
    450,
    "calls no longer wait for vector work between them",
    size=24,
    anchor="middle",
    color=SPARK,
)
finish(r, "fig91-calls-in-loops-of-their-own")
