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
"""The numbers of VARKA-809.md section 6, from the files beside this one.

usage: python3 VARKA-809-score.py > VARKA-809-score.txt

A change is of the rate, as dev/varka_bench_pair.py prints it: + faster and - slower. The earlier
128-bit runs are one before and one after on two virtual machines, so their changes are not a
pair's.
"""

import pathlib
import statistics
import sys

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[4] / "dev"))
import varka_bench_pair as pair

PREDICTED = ["date_add", "date_sub", "date_add, column offset (VARKA-56 control)"]
# The last two pairs have the query of prediction 3 too, which the scratch commits added.
PREDICTED_LAST = PREDICTED + ["year of date_add, column offset"]
LAST_PAIRS = [("51872559270", "default width"), ("51872562557", "128 bits")]
# The rows whose rates of single JVMs section 6.4 quotes.
PER_JVM = ["date_add, row consumer", "datediff, row consumer", "shared subchain (DAG-CSE)"]
ARMS = ["varka (SIMD)", "baseline (Janino)"]


def runs(directory, side):
    return pair.rates(sorted(directory.glob(side + "-[0-9].txt")))


def row(table, changes, arm):
    """The change of the one row of `arm` whose section is `table` over 2000000 rows."""
    (key,) = [k for k in changes if k[0].startswith(table + " over ") and k[1] == arm]
    return changes[key]


def last_pair(run, width):
    print()
    print("Throughput pair %s (EPYC 7763, %s, production analyzer settings)" % (run, width))
    d = HERE / ("VARKA-809-pair-" + run)
    base, head = runs(d, "base"), runs(d, "head")
    median = pair.changes(base, head)
    best = pair.changes(base, head, best=True)
    for table in PREDICTED_LAST:
        for arm in ARMS:
            print(
                "  %-45s %-18s median %+6.1f%%  best %+6.1f%%"
                % (table, arm, row(table, median, arm), row(table, best, arm))
            )
    for arm in ARMS:
        values = [c for k, c in median.items() if k[1] == arm]
        bests = [c for k, c in best.items() if k[1] == arm]
        print(
            "  median change of the %d rows of %s: by median %+.1f%%, by best %+.1f%%"
            % (len(values), arm, statistics.median(values), statistics.median(bests))
        )
    print("  row consumer rows, and the two columnar rows 6.4 names")
    for key in sorted(median):
        table = key[0].split(" over ")[0]
        if "row consumer" in table or table in ("chain depth 1", "chain depth 4"):
            print(
                "  %-45s %-18s median %+6.1f%%  best %+6.1f%%"
                % (table, key[1], median[key], best[key])
            )
    print("  rates of single JVMs, M rows/s: base-1, base-2, base-3 | head-1, head-2, head-3")
    files = [d / ("%s-%d.txt" % (side, n)) for side in ("base", "head") for n in (1, 2, 3)]
    each = [rates for rates, _ in pair.rates(files)]
    for table in PER_JVM:
        for arm in ARMS:
            (key,) = [k for k in median if k[0].startswith(table + " over ") and k[1] == arm]
            values = []
            for one in each:
                values.append("%.1f" % one[key])
            print(
                "  %-45s %-18s %s | %s" % (table, arm, ", ".join(values[:3]), ", ".join(values[3:]))
            )


def main():
    print("Throughput pair 51748554221 (EPYC 9V74, default width, test analyzer settings)")
    d = HERE / "VARKA-809-pair-51748554221"
    median = pair.changes(runs(d, "base"), runs(d, "head"))
    best = pair.changes(runs(d, "base"), runs(d, "head"), best=True)
    for table in PREDICTED:
        for arm in ARMS:
            print(
                "  %-45s %-18s median %+6.1f%%  best %+6.1f%%"
                % (table, arm, row(table, median, arm), row(table, best, arm))
            )

    print()
    print("128 bits (two EPYC 7763 VMs, one run a side, test analyzer settings)")
    d = HERE / "VARKA-809-128bit"
    before = pair.rates([d / "before-results.txt"])
    after = pair.rates([d / "after-results.txt"])
    changes = pair.changes(before, after)
    for table in PREDICTED:
        for arm in ARMS:
            print("  %-45s %-18s %+6.1f%%" % (table, arm, row(table, changes, arm)))
    for arm in ARMS:
        values = [c for k, c in changes.items() if k[1] == arm]
        print(
            "  median change of the %d rows of %s: %+.1f%%"
            % (len(values), arm, statistics.median(values))
        )

    for run, width in LAST_PAIRS:
        last_pair(run, width)


if __name__ == "__main__":
    main()
