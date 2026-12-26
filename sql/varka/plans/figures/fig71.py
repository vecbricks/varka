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

"""Figure 71: the legal casts among the thirteen types, by how each is known to match Spark.
The three counts are read from `python3 dev/varka_census.py --milestone 8 --summary`, its "by proof"
and "legal" lines, which come from sql/varka/plans/m8/casts.tsv; their sum is asserted against the
legal count, and against the file's own rows, so a misread fails."""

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

m = re.search(r"by proof: exhaustion (\d+), SMT (\d+), sampled (\d+)", summary)
ex, smt, sa = map(int, m.groups())
legal = int(re.search(r"(\d+) legal\n", summary).group(1))
assert ex + smt + sa == legal, (ex, smt, sa, legal)
with open(os.path.join(ROOT, "sql/varka/plans/m8/casts.tsv")) as fh:
    assert len(fh.read().splitlines()) - 1 == legal
GREY = "#5c5f66"
seg = [
    ("every input tried", ex, "#2f9e44"),
    ("proved by an SMT solver", smt, "#1c7ed6"),
    ("sampled and fuzzed", sa, "#e8590c"),
]
r = Rough(1000, 300, seed=7101)
r.text(40, 44, "How each legal cast is known to be right", size=32)
r.text(
    40,
    80,
    "the %d legal casts among thirteen types, by how each is known to match Spark" % legal,
    size=18,
    color=GREY,
)
x = 40
full = 920.0
for lab, n, c in seg:
    w = full * n / legal
    r.rect(x, 112, w - 4, 56, color=c, width=2.0)
    r.text(x + (w - 4) / 2, 140, "%d" % n, size=26, anchor="middle", color=c)
    x += w
y = 206
for lab, n, c in seg:
    r.rect(40, y, 28, 28, color=c, width=2.0)
    r.text(84, y + 14, "%s: %d" % (lab, n), size=20, color=c)
    y += 40
r.h = y + 10
finish(r, "fig71-cast-proofs")
print("fig71", ex, smt, sa, legal)
