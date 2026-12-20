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

"""The reader figures 82 to 86 share: the committed runs of VarkaHaversineBenchmark, one results
file for each host, read for their Per Row(ns) column. Every number a figure draws comes from
one of them; the script fails rather than draw an arm a run did not time."""

import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", "..", ".."))
BENCH = os.path.join(ROOT, "sql", "catalyst", "benchmarks")
M8 = os.path.join(ROOT, "sql", "varka", "plans", "m8")
PREFIX = "VarkaHaversineBenchmark-jdk25-runner-"

# One meaning for each colour in all five figures.
STOCK = "#343a40"  # stock Spark
BEFORE = "#e8590c"  # Varka's kernel before the lane-read fix
AFTER = "#1c7ed6"  # Varka's kernel after the first fix, the lane reads; Spark's bits
STRIP = "#2f9e44"  # Varka's kernel after the second fix, the calls' own loops; Spark's bits
WRONG = "#c92a2a"  # not Spark's bits, and nothing else
MUTED = "#5c5f66"  # a reference that is not Varka's kernel, and notes

# The one run of each host of HOSTS that times the lane form and the strip side by side, so
# figure 86 draws every bar after "before" from it: row 784b's runs on the 7763 and the 9V45 at
# 256 bits, the run after part 774d on the 9V45 at 512 bits (the post's headline host, also Table
# 1's row), each with the strip of atan2 as vector code; on the Neoverse N2 row 784c's run.
STRIP_RUNS = {
    "EPYC 7763": "epyc7763-784b",
    "EPYC 9V45, 256-bit": "epyc9v45-256bit-784b",
    "EPYC 9V45, 512-bit": "epyc9v45-774d",
    "Arm Neoverse N2": "arm-784c",
}

# host label, file stem before the fix, file stem after it (None: no run after), lanes: from
# each file's own "N lanes" header, asserted by read().
HOSTS = [
    ("EPYC 7763", "epyc7763", "epyc7763-2", 4),
    ("EPYC 9V45, 256-bit", "epyc9v45-256bit", "epyc9v45-256bit-2", 4),
    ("EPYC 9V45, 512-bit", "epyc9v45", "epyc9v45-2", 8),
    ("Arm Neoverse N2", "arm", "arm-3", 2),
]

# How figures 83 and 86 name a host: its property first, the chip second.
HOST_NAMES = {
    "EPYC 7763": ("256-bit AVX2", "(EPYC 7763)"),
    "EPYC 9V45, 256-bit": ("256-bit (AVX-512 CPU)", "(EPYC 9V45)"),
    "EPYC 9V45, 512-bit": ("512-bit AVX-512", "(EPYC 9V45)"),
    "Arm Neoverse N2": ("128-bit Arm", "(Neoverse N2)"),
}

# A host whose two runs drew different cores: said under its label in figure 83. None now: the
# Arm pair is one Neoverse N2 before and after (arm-2 is a V3 run, kept but not drawn).
NOTES = {}

CLASS = re.compile(r"^(world|nearby), ")
ARMS = {
    "stock": "vanilla Spark, stock codegen",
    "call": "Varka kernel, atan2 the per-lane call  ",
    "port": "Varka kernel, atan2 the fdlibm port  ",
    "intel": "Varka kernel, sin and cos the Intel port, atan2 the per-lane call",
    "stripk": "Varka kernel, stripCalls, atan2 the per-lane call",
    "stripp": "Varka kernel, stripCalls, atan2 the fdlibm port",
    "strip": "scalar strip prototype",
    "vfdlibm": "vfdlibm atan2 vector",
    "strict": "scalar loop, StrictMath",
    "math": "scalar loop, Math, no row",
    "lanewise": "Vector API lanewise",
}


def path(stem, ceilings=False):
    return os.path.join(BENCH, PREFIX + stem + ("-ceilings" if ceilings else "") + "-results.txt")


def read(stem, ceilings=False, lanes=None):
    """{class: {arm key: ns/row}} from one results file; the lane count is checked."""
    text = open(path(stem, ceilings)).read()
    if lanes is not None:
        assert "%d lanes" % lanes in text, (stem, lanes)
    out, cls = {}, None
    for line in text.splitlines():
        m = CLASS.match(line)
        if m and "passes over" in line:
            cls = m.group(1)
            out[cls] = {}
            continue
        if cls:
            for key, prefix in ARMS.items():
                if line.startswith(prefix.rstrip()) and key not in out[cls]:
                    # The first arm whose prefix matches: the kernel arms differ after it.
                    if key == "call" and "fdlibm port" in line:
                        continue
                    if key == "port" and "per-lane call" in line:
                        continue
                    if key in ("call", "port", "intel") and "256-bit species" in line:
                        continue
                    out[cls][key] = float(line.split()[-2])
                    break
    for cls, arms in out.items():
        for k in ("stock", "call", "port"):
            assert k in arms, (stem, cls, k)
    assert set(out) == {"world", "nearby"}, (stem, out.keys())
    return out
