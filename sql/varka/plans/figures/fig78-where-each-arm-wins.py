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

"""Figure 78: where each arm wins - the fastest of the four arms for each of the three
functions and three input classes, with its ratio to Varka's port. Every number is computed
from the Per Row(ns) column of VARKA-753's run 48633342835
(sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-results.txt);
a ratio near 1 is printed as a reading, not a win."""

from hyperbolic import cases, machine
from rough import Rough, finish

BLUE = "#1c7ed6"  # vfdlibm's public entry
ORANGE = "#e8590c"  # Varka's port
GREY_ARM = "#868e96"  # Varka's per-lane call
DARK = "#343a40"  # stock Spark's codegen
NOTE = "#6741d9"

SHORT = {"arm1": "stock Spark", "arm2": "vfdlibm", "arm3": "per-lane call", "arm4": "port"}
COLOUR = {"arm1": DARK, "arm2": BLUE, "arm3": GREY_ARM, "arm4": ORANGE}
FNS = ["sinh", "cosh", "tanh"]
CLASSES = [
    ("ordinary x in [-10, 10)", "ordinary\nx in [-10, 10)"),
    ("one row in 64 special", "one row in 64\nspecial"),
    ("every row special", "every row\nspecial"),
]
X = [270, 510, 750]
Y = [195, 343, 491]
W, H = 220, 128

data = cases()

r = Rough(1000, 740, seed=7801)
r.text(40, 44, "Where each arm wins", size=32)
r.text(
    40, 80, "the fastest arm, and its speed over the port; %s" % machine(), size=18, color="#5c5f66"
)

for c, (key, label) in enumerate(CLASSES):
    r.text(X[c] + W / 2, 150, label, size=15, anchor="middle", color="#5c5f66")

for row, fn in enumerate(FNS):
    y = Y[row]
    r.text(40, y + H / 2, fn, size=28)
    for c, (cls, _) in enumerate(CLASSES):
        x = X[c]
        cost = data[(fn, cls)]
        win = min(cost, key=lambda a: cost[a])
        port = cost["arm4"]
        speed = port / cost[win]
        r.rect(x, y, W, H, color=COLOUR[win], width=2.2)
        r.text(x + 14, y + 32, SHORT[win], size=22, color=COLOUR[win])
        if win == "arm4":
            second = min((a for a in cost if a != "arm4"), key=lambda a: cost[a])
            margin = cost[second] / port
            r.text(x + 14, y + 60, "1.0x - the fastest here", size=15)
            r.text(
                x + 14,
                y + 86,
                "%.1f vs %.1f ns vs %s" % (port, cost[second], SHORT[second]),
                size=13,
                color="#5c5f66",
            )
            tail = ", a reading" if margin < 1.5 else ""
            r.text(
                x + 14,
                y + 108,
                "%.1fx over %s%s" % (margin, SHORT[second], tail),
                size=13,
                color=NOTE,
            )
        else:
            r.text(x + 14, y + 60, "%.1fx faster than the port" % speed, size=15)
            tail = "; a reading" if speed < 1.5 else ""
            r.text(
                x + 14,
                y + 86,
                "%.1f vs %.1f ns%s" % (cost[win], port, tail),
                size=13,
                color="#5c5f66",
            )

legend = [("vfdlibm entry", BLUE), ("Varka port", ORANGE), ("per-lane call", GREY_ARM)]
for i, (label, colour) in enumerate(legend):
    x = 40 + i * 240
    r.rect(x, 656, 16, 16, color=colour, width=2.0)
    r.text(x + 24, 664, label, size=15, color=colour)

r.note(
    40,
    708,
    "the ratio is the winner's speed over the port's; near 1 it is inside the run's spread",
    size=15,
)
r.h = 740
finish(r, "fig78-where-each-arm-wins")
