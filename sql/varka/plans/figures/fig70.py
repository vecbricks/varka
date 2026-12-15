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
from `python3 dev/varka_census.py --summary`, the "pairs by type" lines, which come from
sql/varka/plans/m8/census.tsv; the sum of the per-type counts is asserted against the summary's
own "(entry, type) pairs: N, fused today M" line, so a misread fails."""

import os
import re
import subprocess

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", "..", ".."))
OUT = os.path.join(HERE, "svg")

summary = subprocess.run(
    ["python3", "dev/varka_census.py", "--summary"],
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
W, lh, x0, bw = 820, 30, 230, 440
H = 40 + lh * len(rows) + 30
o = [
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 %d %d" '
    'font-family="Inter, system-ui, sans-serif" font-size="13" role="img" '
    'aria-label="Fused pairs over admitted pairs, per type">' % (W, H)
]
o.append(
    '<text x="%d" y="22" fill="currentColor" opacity=".7">share of (function, type) pairs '
    "a kernel answers bit for bit</text>" % x0
)
for i, (t, f, a) in enumerate(rows):
    f, a = int(f), int(a)
    y = 40 + i * lh
    o.append(
        '<text x="%d" y="%d" text-anchor="end" fill="currentColor">%s</text>'
        % (x0 - 10, y + 15, names[t])
    )
    o.append(
        '<rect x="%d" y="%d" width="%d" height="16" fill="none" stroke="currentColor" '
        'stroke-opacity=".35" rx="3"/>' % (x0, y + 3, bw)
    )
    o.append(
        '<rect x="%d" y="%d" width="%.1f" height="16" fill="none" stroke="#2f7d5b" '
        'stroke-width="2" rx="3"/>' % (x0, y + 3, bw * f / a)
    )
    o.append(
        '<text x="%d" y="%d" fill="currentColor" font-variant-numeric="tabular-nums">'
        "%d of %d  (%.0f%%)</text>" % (x0 + bw + 10, y + 15, f, a, 100 * f / a)
    )
o.append(
    '<text x="%d" y="%d" fill="currentColor" opacity=".7">all thirteen types: %d of %d pairs '
    "(%.0f%%)</text></svg>" % (x0, H - 8, tot_f, tot_a, 100 * tot_f / tot_a)
)
os.makedirs(OUT, exist_ok=True)
with open(os.path.join(OUT, "fig70-share-per-type.svg"), "w") as fh:
    fh.write("\n".join(o))
print("fig70", tot_f, tot_a)
