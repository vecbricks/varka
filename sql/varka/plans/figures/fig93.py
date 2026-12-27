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
"""Figure 93: the cast matrix of the thirteen types as a grid, one cell per ordered pair. A legal
cast's cell is drawn in the colour of how it is held to Spark (every input tried, proved by an SMT
solver, sampled and fuzzed); a circle marks a cast that fuses today, a small one a cast that fuses
in some of its forms only; an illegal pair is a dot. The cells are read from
sql/varka/plans/m8/casts.tsv, and the totals are asserted against
`dev/varka_census.py --milestone 8 --summary`, so a misread fails."""

import csv
import os
import re
import subprocess

from rough import STROKE as STROKE_DARK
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
m = re.search(r"by proof: exhaustion (\d+), SMT (\d+), sampled (\d+)", summary)
want = dict(zip(("exhaustion", "SMT", "sampled"), map(int, m.groups())))
legal = int(re.search(r"(\d+) legal\n", summary).group(1))
fused = int(re.search(r"fused today, at least in part: (\d+)", summary).group(1))

TYPES = [
    ("bool", "BOOLEAN"),
    ("byte", "TINYINT"),
    ("short", "SMALLINT"),
    ("int", "INT"),
    ("bigint", "BIGINT"),
    ("float", "FLOAT"),
    ("double", "DOUBLE"),
    ("dec", "DECIMAL"),
    ("date", "DATE"),
    ("ntz", "TIMESTAMP_NTZ"),
    ("time", "TIME"),
    ("ym", "YEAR-MONTH"),
    ("dt", "DAY-TIME"),
]
KEYS = [k for k, _ in TYPES]
cells = {}
with open(os.path.join(ROOT, "sql/varka/plans/m8/casts.tsv")) as fh:
    for row in csv.DictReader(fh, delimiter="\t"):
        # The proof column is prose; its first word names the class, as the census's
        # "by proof" line reads it.
        row["proof"] = {"exhaustion": "exhaustion", "SMT": "SMT", "sampled": "sampled"}[
            row["proof"].split()[0]
        ]
        cells[(row["from"], row["to"])] = row
assert len(cells) == legal, (len(cells), legal)
assert all(a in KEYS and b in KEYS for a, b in cells)
counts = {p: sum(1 for c in cells.values() if c["proof"] == p) for p in want}
assert counts == want, (counts, want)
assert sum(1 for c in cells.values() if c["fused_today"]) == fused

GREY = "#5c5f66"
COLOUR = {"exhaustion": "#2f9e44", "SMT": "#1c7ed6", "sampled": "#e8590c"}
LABEL = {
    "exhaustion": "every input tried",
    "SMT": "proved by an SMT solver",
    "sampled": "sampled and fuzzed",
}
CELL = 46
LEFT = 200
TOP = 250
r = Rough(LEFT + CELL * 13 + 330, TOP + CELL * 13 + 60, seed=9301)
r.text(40, 44, "Every cast between the thirteen types", size=32)
r.text(
    40,
    80,
    "%d legal casts, each held to Spark one way; %d of them fuse, at least in part"
    % (legal, fused),
    size=18,
    color=GREY,
)
r.text(LEFT - 16, TOP - 14, "from", size=18, anchor="end", color=GREY)
r.text(LEFT + CELL * 13 + 8, TOP - 14, "to", size=18, color=GREY)
for j, (_, name) in enumerate(TYPES):
    r.text(LEFT + j * CELL + CELL / 2 + 6, TOP - 12, name, size=17, rotate=-60)
for i, (a, name) in enumerate(TYPES):
    y = TOP + i * CELL
    r.text(LEFT - 16, y + CELL / 2 + 6, name, size=17, anchor="end")
    for j, b in enumerate(KEYS):
        x = LEFT + j * CELL
        c = cells.get((a, b))
        cx, cy = x + CELL / 2, y + CELL / 2
        if c is None:
            r.ellipse(cx, cy, 2, 2, color=GREY, width=1.2)
            continue
        r.rect(x + 3, y + 3, CELL - 6, CELL - 6, color=COLOUR[c["proof"]], width=1.8)
        if c["fused_today"]:
            rad = 12 if c["fused_forms"] == "all" else 6
            r.ellipse(cx, cy, rad, rad, color=STROKE_DARK, width=1.6)
lx = LEFT + CELL * 13 + 40
y = TOP + 10
for p in ("exhaustion", "SMT", "sampled"):
    r.rect(lx, y, 26, 26, color=COLOUR[p], width=1.8)
    r.text(lx + 40, y + 19, "%s: %d" % (LABEL[p], counts[p]), size=18, color=COLOUR[p])
    y += 42
y += 16
part = sum(1 for c in cells.values() if c["fused_today"] and c["fused_forms"] != "all")
r.ellipse(lx + 13, y + 13, 12, 12, color=STROKE_DARK, width=1.6)
r.text(lx + 40, y + 19, "fuses in every form: %d" % (fused - part), size=18)
y += 42
r.ellipse(lx + 13, y + 13, 6, 6, color=STROKE_DARK, width=1.6)
r.text(lx + 40, y + 19, "fuses in some forms: %d" % part, size=18)
y += 42
r.ellipse(lx + 13, y + 13, 2, 2, color=GREY, width=1.2)
r.text(lx + 40, y + 19, "not a legal cast: %d" % (169 - legal), size=18, color=GREY)
finish(r, "fig93-cast-grid")
print("fig93", counts, legal, fused, part)
