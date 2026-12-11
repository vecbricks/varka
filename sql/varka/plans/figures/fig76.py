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

"""Figure 76: a full-width 512-bit datapath - the same integer vector loop timed at 128, 256
and 512 bits, in lane-operations per nanosecond, from the datapath line of VARKA-753's
provenance file. The right-hand note is the 512:256 ratios of the hosts HARDWARE.md records."""

from hyperbolic import datapath, machine
from rough import Rough, finish

GREY = "#5c5f66"
BAR = "#1c7ed6"
dp = datapath()

r = Rough(1000, 660, seed=7101)
r.text(40, 44, "A full-width 512-bit datapath", size=32)
r.text(
    40,
    80,
    "one integer vector loop, lane-operations per nanosecond, %s" % machine(),
    size=18,
    color=GREY,
)

X0, Y0, W, STEP, TOP = 80, 520, 110, 160, 260.0


def wy(v):
    return Y0 - (Y0 - 150) * v / TOP


for i, (bits, value) in enumerate([("128", dp["w128"]), ("256", dp["w256"]), ("512", dp["w512"])]):
    x = X0 + i * STEP
    r.rect(x, wy(value), W, Y0 - wy(value), color=BAR)
    r.text(x + W / 2, wy(value) - 20, "%.1f" % value, size=26, anchor="middle", color=BAR)
    r.text(x + W / 2, Y0 + 28, "%s-bit" % bits, size=22, anchor="middle")

# The two doublings: the control the probe checks itself with, and the number that qualifies
# the host.
r.arrow(X0 + W + 8, 210, X0 + STEP - 8, 210, color=GREY)
r.text(X0 + W + (STEP - W) / 2, 190, "%.2fx" % dp["control"], size=17, anchor="middle", color=GREY)
r.arrow(X0 + STEP + W + 8, 120, X0 + 2 * STEP - 8, 120, color=GREY)
r.text(
    X0 + STEP + W + (STEP - W) / 2,
    100,
    "%.2fx" % dp["ratio"],
    size=17,
    anchor="middle",
    color=GREY,
)

r.line(X0 - 10, Y0, X0 + 2 * STEP + W + 10, Y0)

r.note(600, 250, "512:256 = %.2f" % dp["ratio"], size=24)
r.text(600, 300, "256:128 = %.2f, the probe's control" % dp["control"], size=16, color=GREY)
r.text(
    600,
    356,
    "the same ratio on the hosts we have measured:",
    size=16,
    color=GREY,
)
for i, (host, ratio) in enumerate(
    [
        ("the owner's laptop", "1.14"),
        ("Intel 8573C", "1.34 to 1.36"),
        ("Intel 6973P-C", "1.33 to 1.35"),
        ("EPYC 9V74", "0.91 to 1.00"),
        ("EPYC 7763", "1.00"),
    ]
):
    r.text(600, 388 + i * 28, host, size=16)
    r.text(880, 388 + i * 28, ratio, size=16, anchor="end")
r.text(600, 388 + 5 * 28, "a host qualifies at 1.50 and above", size=16, color="#6741d9")

r.h = 640
finish(r, "fig76-full-width-datapath")
