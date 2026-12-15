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

"""Figure 72: per type, the coverage rows by how each is verified - over every input, by a
proof, by the differential suites alone, or owed. The numbers are the generated "How each row
is verified" table of docs/sql-varka.md (between its BEGIN and END generated verification counts
markers), which VarkaCoverageSuite writes from the `verified` field of sql/varka/coverage.json
and the columns each row reads; a row counts once for each type it reads. The script asserts
that each type's kinds sum to its row count and that, per kind, the table holds at least as many
rows as coverage.json holds of that kind (a row reading two types counts twice), so a misread or
a stale table fails. The table it draws goes to data/verification-by-type.tsv."""

import collections
import json
import os

from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", "..", ".."))

GREY = "#5c5f66"
EVERY, PROOF, DIFF, OWED = "#2f9e44", "#1c7ed6", "#868e96", "#e8590c"
KINDS = ["refinement", "rendered", "proof", "exhaustive", "owed", "differential"]
NAMES = {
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
    "ym": "INTERVAL Y-M",
    "dt": "INTERVAL D-S",
}

with open(os.path.join(ROOT, "docs/sql-varka.md")) as fh:
    doc = fh.read()
block = doc.split("<!-- BEGIN generated verification counts -->")[1]
block = block.split("<!-- END generated verification counts -->")[0]
table = {}
for line in block.splitlines():
    if not line.startswith("| `"):
        continue
    cells = [c.strip(" `") for c in line.strip().strip("|").split("|")]
    nums = [int(c) for c in cells[1:]]
    assert len(nums) == 7, line
    table[cells[0]] = dict(zip(["rows"] + KINDS, nums))
assert sorted(table) == sorted(NAMES), sorted(table)
for t, v in table.items():
    assert v["rows"] == sum(v[k] for k in KINDS), (t, v)

with open(os.path.join(ROOT, "sql/varka/coverage.json")) as fh:
    coverage = json.load(fh)["expressions"]
for k in KINDS:
    held = sum(1 for e in coverage if e["verified"].split(":")[0] == k)
    assert held > 0 and sum(v[k] for v in table.values()) >= held, (k, held)
assert sum(1 for e in coverage if e["verified"].split(":")[0] not in KINDS) == 0

# Four kinds a reader tells apart: a proof is a refinement, a rendered refinement or a lowering
# proof, all by a solver.
rows = []
for t, v in table.items():
    rows.append(
        (
            t,
            v["rows"],
            v["exhaustive"],
            v["refinement"] + v["rendered"] + v["proof"],
            v["differential"],
            v["owed"],
        )
    )
rows.sort(key=lambda r: -(r[2] + r[3]) / r[1])

os.makedirs(os.path.join(HERE, "data"), exist_ok=True)
with open(os.path.join(HERE, "data", "verification-by-type.tsv"), "w") as fh:
    fh.write("type\trows\texhaustive\tproof\tdifferential_only\towed\n")
    for t, n, e, p, d, o in rows:
        fh.write("%s\t%d\t%d\t%d\t%d\t%d\n" % (t, n, e, p, d, o))

X0, BAR = 250, 360
COLS = [(640, "every\ninput", EVERY), (712, "proved", PROOF), (790, "suites\nonly", DIFF)]
COLS.append((862, "owed", OWED))
COLS.append((940, "rows", GREY))
Y0, STEP = 214, 38
r = Rough(1000, Y0 + STEP * len(rows) + 120, seed=7201)
r.text(40, 44, "How each coverage row is verified", size=32)
r.text(
    40,
    80,
    "per type, a row counted once for each type it reads; bars are shares of the type's rows",
    size=18,
    color=GREY,
)
for x, label, colour in COLS:
    r.text(x, 158, label, size=16, anchor="middle", color=colour)
for i, (t, n, e, p, d, o) in enumerate(rows):
    y = Y0 + i * STEP
    r.text(X0 - 14, y + 12, NAMES[t], size=19, anchor="end")
    x = X0
    for count, colour in [(e, EVERY), (p, PROOF), (d, DIFF), (o, OWED)]:
        if count:
            w = BAR * count / n
            r.rect(x, y, w, 24, color=colour, width=2.0)
            x += w
    for (cx, _, colour), count in zip(COLS, (e, p, d, o, n)):
        r.text(cx, y + 12, "%d" % count if count else "-", size=17, anchor="middle", color=colour)
kinds = collections.Counter(e["verified"].split(":")[0] for e in coverage)
assert sum(kinds.values()) == len(coverage)
r.note(
    40,
    Y0 + STEP * len(rows) + 16,
    "of the %d coverage rows, %d are held by the differential suites alone"
    % (len(coverage), kinds["differential"]),
    size=17,
)
r.note(
    40,
    Y0 + STEP * len(rows) + 52,
    "%d are tried over every input, %d proved by a solver, %d owed to a later row"
    % (
        kinds["exhaustive"],
        kinds["refinement"] + kinds["rendered"] + kinds["proof"],
        kinds["owed"],
    ),
    size=17,
)
r.h = Y0 + STEP * len(rows) + 100
finish(r, "fig72-verification-by-type")
