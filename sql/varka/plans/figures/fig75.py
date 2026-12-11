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

"""Figure 75: four arms, one dataset - the four forms of `sinh`, `cosh` and `tanh` on the
ordinary input class, with each arm's every-row-special value as the thin bar under it. The
numbers are the Per Row(ns) column of VARKA-753's run 48633342835
(sql/catalyst/benchmarks/VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-results.txt)."""

from hyperbolic import cases, machine
from rough import Rough, finish

GREY = "#5c5f66"
COLOUR = {
    "arm1": "#343a40",  # stock Spark's codegen
    "arm2": "#1c7ed6",  # vfdlibm's public entry - the arm a fused port beats only for tanh
    "arm3": "#868e96",  # Varka's per-lane call
    "arm4": "#e8590c",  # Varka's port, emitted as IR inline
}
NAME = {
    "arm1": "stock Spark",
    "arm2": "vfdlibm entry",
    "arm3": "per-lane call",
    "arm4": "Varka port",
}

data = cases()
FNS = ["sinh", "cosh", "tanh"]
TOP = 32.0
X0, X1 = 300, 860


def px(ns):
    return X0 + (X1 - X0) * ns / TOP


r = Rough(1000, 900, seed=7001)
r.text(40, 44, "Four arms, one dataset", size=32)
r.text(
    40,
    80,
    "nanoseconds per row, %s; top bar ordinary x in [-10, 10), thin bar every row special"
    % machine(),
    size=18,
    color=GREY,
)
r.text(
    40,
    108,
    "blue: vfdlibm's public entry; orange: Varka's port; lower is better",
    size=16,
    color=GREY,
)

# The scale, once, over the groups.
r.arrow(X0, 132, X1 + 24, 132)
for v in range(0, int(TOP) + 1, 10):
    r.line(px(v), 126, px(v), 138)
    r.text(px(v), 150, "%d" % v, size=14, anchor="middle", color=GREY)
r.text(X1 + 32, 132, "ns", size=15, color=GREY)

y = 186
for fn in FNS:
    ordinary = data[(fn, "ordinary x in [-10, 10)")]
    special = data[(fn, "every row special")]
    r.text(40, y + 82, fn, size=30)
    for i, arm in enumerate(["arm1", "arm2", "arm3", "arm4"]):
        top = y + i * 42
        r.text(X0 - 12, top + 8, NAME[arm], size=15, anchor="end", color=COLOUR[arm])
        r.rect(X0, top, max(px(ordinary[arm]) - X0, 2), 16, color=COLOUR[arm])
        r.text(px(ordinary[arm]) + 8, top + 8, "%.1f" % ordinary[arm], size=15, color=GREY)
        r.rect(X0, top + 21, max(px(special[arm]) - X0, 2), 9, color=COLOUR[arm], width=1.0)
        r.text(px(special[arm]) + 8, top + 25, "%.1f" % special[arm], size=12, color=GREY)
    ratios = "port vs the per-lane call %.1fx, vs stock Spark %.1fx, vs vfdlibm %.1fx" % (
        ordinary["arm3"] / ordinary["arm4"],
        ordinary["arm1"] / ordinary["arm4"],
        ordinary["arm2"] / ordinary["arm4"],
    )
    r.text(X0, y + 186, ratios, size=16, color="#6741d9")
    y += 222

r.note(
    40,
    y + 6,
    "tanh's port is a measured form on this x86 host, not the code the compiler emits",
    size=16,
)
r.note(
    40,
    y + 34,
    "every arm timed in one JVM over one 16,384-row dataset",
    size=16,
)
r.note(
    40,
    y + 62,
    "a near-1 ratio is inside the run's spread, not a claimed win",
    size=16,
)
r.h = int(y + 110)
finish(r, "fig75-four-arms")
