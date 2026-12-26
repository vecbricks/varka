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

"""Figure 70: fused (function, type) pairs over admitted pairs, per type. Every number is read
from `python3 dev/varka_census.py --milestone 8 --summary`, the "pairs by type" lines, which come
from sql/varka/plans/m8/census.tsv; the sum of the per-type counts is asserted against the summary's
own "(entry, type) pairs: N, fused today M" line, so a misread fails."""

import os
import re
import subprocess

from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", "..", ".."))

summary = subprocess.run(
    ["python3", "dev/varka_census.py", "--milestone", "8", "--summary"],
    cwd=ROOT,
    capture_output=True,
    text=True,
    check=True,
).stdout

TYPES = r"bool|byte|short|int|bigint|float|double|dec|date|ntz|time|ym|dt"
rows = re.findall(r"^\s+(%s)\s+\w+\s+(\d+) / (\d+)$" % TYPES, summary, re.M)
assert len(rows) == 13, rows
names = {
    "bool": "BOOLEAN",
    "byte": "TINYINT",
    "short": "SMALLINT",
    "int": "INT",
    "bigint": "BIGINT",
    "float": "FLOAT",
    "double": "DOUBLE",
    "dec": "DECIMAL",
    "date": "DATE",
    "ntz": "TIMESTAMP_NTZ",
    "time": "TIME",
    "ym": "INTERVAL YEAR TO MONTH",
    "dt": "INTERVAL DAY TO SECOND",
}
tot_f = sum(int(f) for _, f, _ in rows)
tot_a = sum(int(a) for _, _, a in rows)
m = re.search(r"\(entry, type\) pairs: (\d+), fused today (\d+)", summary)
assert (int(m.group(2)), int(m.group(1))) == (tot_f, tot_a), (m.groups(), tot_f, tot_a)
rows.sort(key=lambda r: -int(r[1]) / int(r[2]))
GREY, GREEN = "#5c5f66", "#2f9e44"
X0, BAR, STEP = 270, 400, 36
r = Rough(1000, 120 + STEP * len(rows) + 70, seed=7001)
r.text(40, 44, "What fuses, per type", size=32)
r.text(
    40,
    80,
    "share of (function, type) pairs a kernel answers bit for bit",
    size=18,
    color=GREY,
)
for i, (t, f, a) in enumerate(rows):
    f, a = int(f), int(a)
    y = 112 + i * STEP
    r.text(X0 - 14, y + 12, names[t], size=19, anchor="end")
    r.rect(X0, y, BAR, 24, color="#adb5bd", width=1.4)
    r.rect(X0, y, BAR * f / a, 24, color=GREEN, width=2.0)
    r.text(X0 + BAR + 20, y + 12, "%d of %d  (%.0f%%)" % (f, a, 100 * f / a), size=18, color=GREY)
r.note(
    40,
    112 + STEP * len(rows) + 12,
    "all thirteen types: %d of %d pairs (%.0f%%)" % (tot_f, tot_a, 100 * tot_f / tot_a),
    size=18,
)
r.h = 112 + STEP * len(rows) + 56
finish(r, "fig70-share-per-type")
print("fig70", tot_f, tot_a)
