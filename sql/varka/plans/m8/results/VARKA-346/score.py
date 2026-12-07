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
"""Row 346's predictions 2 to 4 (VARKA-346.md section 4), scored from committed results files.

usage: python3 score.py <rounding-256> <rounding-128> <floating-256> <floating-128>

The four files are the EPYC 7763 runner results of VarkaRoundingBaselineBenchmark and
VarkaFloatingBaselineBenchmark at 256 bits and at 128 bits. A section's ratio is the row path's
best time over the Varka arm's best time ("spark row path (varka off)" over "varka on"). The
rules, as numbers:

  P2  every rounding section (round, bround, truncate over x) and every cast section, at 256
      bits: ratio >= 10.0
  P3  every remainder section (x % w, x % 2.5, pmod, f % wf), at 256 bits: ratio >= 3.0
  P4  at 128 bits: every rounding section ratio >= 1.1 ("still faster"), and every remainder
      section ratio < 1.1 ("not"); the cast declines there by the two-lane refusal its family
      holds (11.3 decision 7), so its 128-bit sections are printed apart, scored by nothing
  a prediction is HELD when every section it names meets its rule, else FAILED, and each
  section's ratio is printed. FLOAT round(f, 1) is not built (section 12 question 1) and is
  printed apart, scored by nothing.
"""

import re
import sys

ROW = re.compile(r"^(spark row path \(varka off\)|varka on)\s+(\d+)\s")
ROUNDING = re.compile(r"^DOUBLE (round|bround|truncate)\(x, \d\), ")
CAST = re.compile(r"^DOUBLE cast to DECIMAL\(")
REMAINDER = re.compile(r"^(DOUBLE x % |DOUBLE pmod\(|FLOAT f % )")
UNBUILT = re.compile(r"^FLOAT round\(f, ")


def sections(path):
    lines = open(path).read().split("\n")
    out, i = {}, 0
    while i < len(lines):
        if lines[i].startswith("====") and i + 2 < len(lines) and lines[i + 2].startswith("===="):
            title, best, j = lines[i + 1].strip(), {}, i + 3
            while j < len(lines) and not lines[j].startswith("===="):
                m = ROW.match(lines[j])
                if m:
                    best[m.group(1)] = int(m.group(2))
                j += 1
            if len(best) == 2:
                out[title] = best["spark row path (varka off)"] / best["varka on"]
            i = j
        else:
            i += 1
    return out


def pick(table, *patterns):
    return {t: r for t, r in table.items() if any(p.match(t) for p in patterns)}


def verdict(name, rows, ok):
    held = bool(rows) and all(ok(r) for r in rows.values())
    print(f"{name}: {'HELD' if held else 'FAILED'} over {len(rows)} sections")
    for t, r in sorted(rows.items()):
        print(f"    {r:6.2f}  {t}")
    return held


def main(argv):
    r256, r128, f256, f128 = (sections(p) for p in argv[1:5])
    at256 = {**r256, **f256}
    at128 = {**r128, **f128}
    verdict("P2", pick(at256, ROUNDING, CAST), lambda r: r >= 10.0)
    verdict("P3", pick(at256, REMAINDER), lambda r: r >= 3.0)
    p4a = verdict("P4 rounding", pick(at128, ROUNDING), lambda r: r >= 1.1)
    p4b = verdict("P4 remainder", pick(at128, REMAINDER), lambda r: r < 1.1)
    print(f"P4: {'HELD' if p4a and p4b else 'FAILED'}")
    for t, r in sorted(pick(at256, UNBUILT).items()):
        print(f"unscored, 256 bits  {r:6.2f}  {t}")
    for t, r in sorted(pick(at128, UNBUILT, CAST).items()):
        print(f"unscored, 128 bits  {r:6.2f}  {t}")
    return 0


if __name__ == "__main__":
    if len(sys.argv) != 5:
        print(__doc__)
        sys.exit(2)
    sys.exit(main(sys.argv))
