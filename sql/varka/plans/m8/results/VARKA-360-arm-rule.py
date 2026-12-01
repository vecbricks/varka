#!/usr/bin/env python3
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
"""A spike arm against another, by the house's band of 1.3 (VARKA-360.md 11.3 decision 1).

  python3 VARKA-360-arm-rule.py <results file> "<arm A>" "<arm B>"   the rule
  python3 VARKA-360-arm-rule.py --record <results file> "<arm A>" "<arm B>"
      a reading that decides nothing

The rule reads one file of VarkaDecimalPairSpikeBenchmark from the EPYC 7763 runner at 256 bits
and nothing else. It refuses (exit status 2, no VERDICT line) a file whose title line is not
"decimal lane pair hand loops at 256 bits", whose CPU line is not the EPYC 7763's, or that
holds more than one run of the rungs (a laptop file with a block for each width). --record
prints the same cells for any file, one block for each run, with no VERDICT line.

An arm is the text after the last ", " of a case's name, "P COMPARE" or "L ASHR" for two.
A cell is Rate(M/s) of B over Rate(M/s) of A for one loop at one rung, compared unrounded.
B is the verdict if at least one cell is >= 1.3 and no cell is <= 1 / 1.3; otherwise A."""

import re
import sys

args = sys.argv[1:]
record = args[:1] == ["--record"]
if record:
    args = args[1:]
if len(args) != 3:
    sys.exit(__doc__)
path, arm_a, arm_b = args
lines = open(path).read().splitlines()
titles = [t for t in lines if t.startswith("decimal lane pair hand loops at ")]
blocks, seen, rung = [{}], set(), None
row = re.compile(r"(\d+\. .*), ([^,]+?)\s+\d+\s+\d+\s+\d+\s+([\d.]+)\s+[\d.]+\s+[\d.]+X\s*$")
for line in lines:
    m = re.match(r"(\d+) rows - ", line)
    if m:
        rung = int(m.group(1))
        if rung in seen:
            blocks.append({})
            seen = set()
        seen.add(rung)
    m = row.match(line)
    if m and rung is not None and m.group(2) in (arm_a, arm_b):
        blocks[-1][(rung, m.group(1), m.group(2))] = float(m.group(3))
blocks = [b for b in blocks if b]
if not blocks:
    print(f"REFUSED: {path} has no line with the arms {arm_a!r} or {arm_b!r}")
    sys.exit(2)
if not record:
    why = None
    if len(titles) != 1 or not titles[0].startswith("decimal lane pair hand loops at 256 bits"):
        why = f"its title line is not the 256-bit run's: {titles}"
    elif not any(t.startswith("AMD EPYC 7763") for t in lines):
        why = "no CPU line names the AMD EPYC 7763"
    elif len(blocks) != 1:
        why = f"it holds {len(blocks)} runs of the rungs with these arms, not one"
    if why:
        print(f"REFUSED: {path} is not the 256-bit EPYC 7763 file: {why}")
        sys.exit(2)
for n, rate in enumerate(blocks):
    cells = []
    for (r, loop, arm), v in sorted(rate.items()):
        if arm == arm_b and (r, loop, arm_a) in rate:
            cells.append(v / rate[(r, loop, arm_a)])
            print(f"block {n} {r:>8} rows  {loop:<52} {arm_b} / {arm_a} = {cells[-1]:.4f}")
    if not cells:
        print(f"REFUSED: block {n} of {path} has no loop with both arms")
        sys.exit(2)
    if not record and len(cells) != 9:
        # 11.3 decision 1 reads nine cells: loops 8, 9 and 10 at three rungs.
        print(f"REFUSED: block {n} of {path} has {len(cells)} cells, not the rule's nine")
        sys.exit(2)
    b_ahead = sum(c >= 1.3 for c in cells)
    a_ahead = sum(c <= 1 / 1.3 for c in cells)
    tail = (
        f"block {n}: cells {len(cells)}, {arm_b} ahead by 1.3x in {b_ahead}, {arm_a} ahead "
        f"by 1.3x in {a_ahead}."
    )
    if record:
        print(tail + " A record: no verdict is read from this file.")
    else:
        print(tail + f" VERDICT: {arm_b if b_ahead and not a_ahead else arm_a}")
