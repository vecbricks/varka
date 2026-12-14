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

"""The readers figures 75 and 76 share: VARKA-753's four-arm run 48633342835, committed as the
results and provenance files below. Every number a figure draws comes from one of them; the
script fails rather than draw an arm the run did not time."""

import os
import re

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", "..", ".."))
BENCH = os.path.join(ROOT, "sql", "catalyst", "benchmarks")
RESULTS = os.path.join(BENCH, "VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-results.txt")
PROVENANCE = os.path.join(
    BENCH, "VarkaHyperbolicPortBenchmark-jdk25-runner-epyc9v45-provenance.txt"
)

CASE = re.compile(
    r"^(sinh|cosh|tanh), "
    r"(ordinary x in \[-10, 10\)|one row in 64 special|every row special|narrow x in \(-1, 1\)),"
)
ARMS = [
    ("vanilla Spark, stock codegen", "arm1"),
    ("vfdlibm 0.3.2 VFdlibm.", "arm2"),
    ("Varka kernel, the per-lane call", "arm3"),
    ("Varka kernel, the port inline", "arm4"),
]


def cases(path=RESULTS):
    """{(function, input class): {arm1..arm4: ns/row}}, from the run's Per Row(ns) column."""
    out, key = {}, None
    for line in open(path):
        m = CASE.match(line)
        if m:
            key = (m.group(1), m.group(2))
            out[key] = {}
            continue
        if key and line.strip():
            for prefix, arm in ARMS:
                if line.startswith(prefix):
                    # Best(ms) Avg(ms) Stdev(ms) Rate(M/s) Per Row(ns) Relative
                    out[key][arm] = float(line.split()[-2])
    missing = [(k, a) for k, arms in out.items() for _, a in ARMS if a not in arms]
    if missing:
        raise ValueError("the run did not time: " + ", ".join("%s %s" % m for m in missing))
    return out


def datapath(path=PROVENANCE):
    """The probe's line: the three widths, the 256:128 control and the 512:256 ratio."""
    for line in open(path):
        if line.startswith("datapath:"):
            n = re.findall(r"(\d+\.\d+)", line)
            return {
                "w128": float(n[0]),
                "w256": float(n[1]),
                "w512": float(n[2]),
                "control": float(n[3]),
                "ratio": float(n[4]),
            }
    raise ValueError("no datapath line in " + path)


def machine(path=PROVENANCE):
    """The CPU as the provenance records it."""
    for line in open(path):
        if line.startswith("cpu:"):
            return line.split(":", 1)[1].strip()
    raise ValueError("no cpu line in " + path)
