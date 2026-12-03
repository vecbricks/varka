#!/usr/bin/env python3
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
"""
The scope of an option matrix run (VARKA-718): a pull request's matrix runs the bins its changed
suites make, and the full sweep is master's, on the schedule or a batch.

  dev/varka_matrix_scope.py PLAN.json --scope changed|full

With `full`, or anything but `changed`, the plan is left as the planner wrote it. With `changed`,
the plan's `rest` list is emptied when its `first` list, the changed suites' bins, is not empty,
and the step prints the summary line. When `first` is empty - no changed suite, or every name the
changed files hold dropped by the planner's exclusions, its stages, or its cap - the plan is left
whole and the line says so: a run of zero bins would be green and cover nothing.

  dev/varka_matrix_scope.py --selftest
"""

import json
import os
import sys
import tempfile


def apply(path, scope):
    """Applies `scope` to the plan at `path`, returns the summary line, and whether `rest` went."""
    with open(path, encoding="utf-8") as f:
        plan = json.load(f)
    if scope != "changed":
        return "", False
    n = len(plan.get("first", []))
    if n == 0:
        return ("scope changed, no changed-suite bin: the full matrix runs", False)
    plan["rest"] = []
    directory = os.path.dirname(os.path.abspath(path))
    fd, tmp = tempfile.mkstemp(dir=directory, prefix=".plan-", suffix=".json")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(plan, f, sort_keys=True)
        f.write("\n")
    os.replace(tmp, path)
    return ("scope changed: the %d changed-suite bin(s) run; the rest are master's" % n, True)


def selftest():
    def run(first, scope):
        with tempfile.TemporaryDirectory() as d:
            plan = os.path.join(d, "plan.json")
            with open(plan, "w", encoding="utf-8") as f:
                json.dump({"first": first, "rest": [{"bin": "b001"}, {"bin": "b002"}]}, f)
            line, emptied = apply(plan, scope)
            with open(plan, encoding="utf-8") as f:
                after = json.load(f)
        return line, emptied, after

    cases = [
        # A changed run whose plan found the changed suites drops the rest.
        ([{"bin": "b000"}], "changed", True, 0, "scope changed: the 1 changed-suite bin(s)"),
        # A changed run whose plan found none keeps the whole plan: the run must cover something.
        ([], "changed", False, 2, "no changed-suite bin"),
        # The full scope, and any other value, leaves the plan as the planner wrote it.
        ([{"bin": "b000"}], "full", False, 2, ""),
    ]
    failures = []
    for first, scope, want_empty, want_rest, want_line in cases:
        line, emptied, after = run(first, scope)
        if emptied != want_empty or len(after["rest"]) != want_rest or want_line not in line:
            failures.append((first, scope, line, emptied, after["rest"]))
    if failures:
        for f in failures:
            print(
                "FAIL: first=%d scope=%s line=%r emptied=%s rest=%d"
                % (len(f[0]), f[1], f[2], f[3], len(f[4]))
            )
        return 1
    print("varka_matrix_scope selftest: ok")
    return 0


def main(argv):
    if argv in (["--help"], ["-h"]):
        print(__doc__.strip())
        return 0
    if argv == ["--selftest"]:
        return selftest()
    args = list(argv)
    scope = "full"
    if "--scope" in args:
        i = args.index("--scope")
        scope = args[i + 1]
        del args[i : i + 2]
    if len(args) != 1:
        print(__doc__.strip().splitlines()[3], file=sys.stderr)
        return 2
    line, _ = apply(args[0], scope)
    if line:
        print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
