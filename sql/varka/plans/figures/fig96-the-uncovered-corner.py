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
"""Figure 96: the post on a proved range rule. The two theorems about division by a constant that
range_analysis.smt2 held before #2404, as a two by two table of the dividend's range: the same on
both sides of zero or not, inside int32 or not. The fourth cell had no theorem, and the code
divided there as everywhere. A diagram: it reads no data."""

from rough import Rough, finish

GREY = "#5c5f66"
OK = "#1c7ed6"
BAD = "#d9480f"
X, Y, W, H = 270, 150, 340, 130
r = Rough(1000, 470, seed=9601)
r.text(40, 44, "The code divided in all four cells", size=30)
r.text(40, 80, "the theorems about it covered three", size=20, color=GREY)
r.text(X + W / 2, Y - 24, "the range fits an int", size=22, anchor="middle")
r.text(X + W * 1.5, Y - 24, "the range does not fit", size=22, anchor="middle")
r.text(X - 20, Y + H / 2, "same on both sides\nof zero, like -m to m", size=20, anchor="end")
r.text(X - 20, Y + H * 1.5, "not the same\non both sides", size=20, anchor="end")


def cell(col, row, words, color):
    x, y = X + col * W, Y + row * H
    r.rect(x + 8, y + 8, W - 16, H - 16, color=color, width=2.4)
    r.text(x + W / 2, y + H / 2, words, size=21, anchor="middle", color=color)


cell(0, 0, "both theorems", OK)
cell(1, 0, "the first theorem:\nsymmetric range", OK)
cell(0, 1, "the second theorem:\nrange inside an int", OK)
cell(1, 1, "NO THEOREM\nthe wrong answer was here", BAD)
r.text(
    X + W * 1.5,
    Y + 2 * H + 34,
    "x of figure 1: -2,147,483,600 to 2,147,483,664",
    size=18,
    anchor="middle",
    color=BAD,
)
finish(r, "fig96-the-uncovered-corner")
