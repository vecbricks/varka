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
The three counts are read from `python3 dev/varka_census.py --summary`, its "by proof" and
"legal" lines, which come from sql/varka/plans/m8/casts.tsv; their sum is asserted against the
legal count, and against the file's own rows, so a misread fails."""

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

m = re.search(r"by proof: exhaustion (\d+), SMT (\d+), sampled (\d+)", summary)
ex, smt, sa = map(int, m.groups())
legal = int(re.search(r"(\d+) legal\n", summary).group(1))
assert ex + smt + sa == legal, (ex, smt, sa, legal)
with open(os.path.join(ROOT, "sql/varka/plans/m8/casts.tsv")) as fh:
    assert len(fh.read().splitlines()) - 1 == legal
W2, H2 = 760, 150
seg = [
    ("every input tried", ex, "#2f7d5b"),
    ("proved by an SMT solver", smt, "#2b6cb0"),
    ("sampled and fuzzed", sa, "#c98a1b"),
]
o = [
    '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 %d %d" '
    'font-family="Inter, system-ui, sans-serif" font-size="13" role="img" '
    'aria-label="How each legal cast is known to be right">' % (W2, H2)
]
x = 20
full = W2 - 40
for lab, n, c in seg:
    w = full * n / legal
    o.append(
        '<rect x="%.1f" y="40" width="%.1f" height="34" fill="none" stroke="%s" '
        'stroke-width="2" rx="4"/>' % (x, w - 2, c)
    )
    o.append('<text x="%.1f" y="62" fill="currentColor" font-weight="600">%d</text>' % (x + 8, n))
    o.append('<text x="%.1f" y="96" fill="currentColor">%s</text>' % (x + 8, lab))
    x += w
o.append(
    '<text x="20" y="26" fill="currentColor" opacity=".7">the %d legal casts among thirteen '
    "types, by how each is known to match Spark</text></svg>" % legal
)
os.makedirs(OUT, exist_ok=True)
with open(os.path.join(OUT, "fig71-cast-proofs.svg"), "w") as fh:
    fh.write("\n".join(o))
print("fig71", ex, smt, sa, legal)
