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

"""Figure 74: the unfused (function, type) pairs by the class of their reason. The pairs are
those of sql/varka/plans/m8/census.tsv: each in-scope entry's `types` minus its `fused_today`.
The class is derived as `left_reason` in dev/varka_census.py derives the support table's
reason: the type is in the entry's `fused_in_part` column (one form of the type fuses, the
other does not), else the entry's `rows` column names the rows it is owed to (and `need` says
whether the work is semantics, plumbing or a last-bit question), else it names none. The
script asserts the classes sum to the pairs `python3 dev/varka_census.py --summary` reports
as admitted minus fused, so a misread fails. The table goes to data/unfused-by-reason.tsv."""

import collections
import csv
import os
import re
import subprocess

from rough import Rough, finish

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", "..", ".."))

GREY = "#5c5f66"
CLASSES = [
    ("part", "one form fuses, the other does not", "#1c7ed6"),
    ("semantics", "owed to a named row: the rule is not built yet", "#e8590c"),
    ("other", "owed to a named row: plumbing or a last-bit question", "#868e96"),
    ("norow", "owed, and no row names it", "#c92a2a"),
]
ORDER = "bool byte short int bigint float double dec date ntz time ym dt".split()

with open(os.path.join(ROOT, "sql/varka/plans/m8/census.tsv")) as fh:
    census = [r for r in csv.DictReader(fh, delimiter="\t") if r["scope"] == "in"]
counts = collections.Counter()
by_type = collections.defaultdict(collections.Counter)
for r in census:
    fused = r["fused_today"].split(",")
    part = r["fused_in_part"].split(",")
    named = [x for x in r["rows"].split(",") if x]
    for t in filter(None, r["types"].split(",")):
        if t in fused:
            continue
        if t in part:
            k = "part"
        elif not named:
            k = "norow"
        elif r["need"] == "semantics":
            k = "semantics"
        else:
            k = "other"
        counts[k] += 1
        by_type[k][t] += 1
unfused = sum(counts.values())

summary = subprocess.run(
    ["python3", "dev/varka_census.py", "--summary"],
    cwd=ROOT,
    capture_output=True,
    text=True,
    check=True,
).stdout
m = re.search(r"\(entry, type\) pairs: (\d+), fused today (\d+)", summary)
assert unfused == int(m.group(1)) - int(m.group(2)), (unfused, m.groups())

os.makedirs(os.path.join(HERE, "data"), exist_ok=True)
with open(os.path.join(HERE, "data", "unfused-by-reason.tsv"), "w") as fh:
    fh.write("class\ttotal\t" + "\t".join(ORDER) + "\n")
    for k, _, _ in CLASSES:
        fh.write("%s\t%d\t" % (k, counts[k]) + "\t".join(str(by_type[k][t]) for t in ORDER))
        fh.write("\n")


def box(r, x, y, w, h, label, size, color):
    """A box with its label centred: `Rough.rect`'s own label reuses its width argument for the
    stroke width, which puts the label at the box's left edge."""
    r.rect(x, y, w, h, color=color, width=2.0)
    r.text(x + w / 2, y + h / 2, label, size=size, anchor="middle", color=color)


X0, SCALE = 60, 880.0 / unfused
r = Rough(1000, 330, seed=7401)
r.text(40, 44, "What stays Spark's, and why", size=32)
r.text(
    40,
    80,
    "the %d (function, type) pairs that do not fuse, by the class of their reason" % unfused,
    size=18,
    color=GREY,
)
x = X0
for k, label, colour in CLASSES:
    w = counts[k] * SCALE
    r.rect(x, 112, w - 3, 44, color=colour, width=2.0)
    if w > 40:
        r.text(x + w / 2, 134, "%d" % counts[k], size=22, anchor="middle", color=colour)
    x += w
y = 196
for k, label, colour in CLASSES:
    box(r, 60, y, 64, 32, "%d" % counts[k], 20, colour)
    r.text(140, y + 16, label, size=19, color=colour)
    top = by_type[k].most_common(3)
    r.text(
        640,
        y + 16,
        "largest: " + ", ".join("%s %d" % (t.upper(), n) for t, n in top),
        size=15,
        color=GREY,
    )
    y += 44
r.h = y + 20
finish(r, "fig74-unfused-by-reason")
