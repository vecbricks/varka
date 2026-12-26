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

A change is of the rate, as dev/varka_bench_pair.py prints it: + faster and - slower. The 128-bit
runs are one before and one after on two virtual machines, so their changes are not a pair's.
"""

import pathlib
import statistics
import sys

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[4] / "dev"))
import varka_bench_pair as pair

PREDICTED = ["date_add", "date_sub", "date_add, column offset (VARKA-56 control)"]
ARMS = ["varka (SIMD)", "baseline (Janino)"]


def runs(directory, side):
    return pair.rates(sorted(directory.glob(side + "-[0-9].txt")))


def row(table, changes, arm):
    """The change of the one row of `arm` whose section is `table` over 2000000 rows."""
    (key,) = [k for k in changes if k[0].startswith(table + " over ") and k[1] == arm]
    return changes[key]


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

    print()
    timed = [k for k in median if "year(date_add" in k[0]]
    print("Rows that time year(date_add(d, i)): %d" % len(timed))


if __name__ == "__main__":
    main()
