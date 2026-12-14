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
What the option matrix caught, and which configurations caught it (VARKA-780).

The study behind `sql/varka/plans/m8/results/VARKA-780-matrix-yield.txt`. The option matrix's runs
on vecbricks/varka and MaxGekk/spark are read from the GitHub API into a cache directory, and a
failed bin's artifact for its failed units and `*** FAILED ***` test names. A *catch* is one
failed test name, counted per run or, so that a branch's reruns count once, per branch and test.
The *cover* is the greedy choice of configurations, most new catches first, that sees every catch
whose configuration was recorded: the core matrix (`sql/varka/matrix/core-configs.tsv`).

  dev/varka_matrix_yield.py collect CACHE [--days 30 | --since DATE --until DATE]
      writes the bins (`jobs.tsv`), the failed bins' failures (`failures.tsv`) and the runs
      (`runs.tsv`) of each completed run in the window not in CACHE yet. Every `gh` call is
      retried; a run whose reads fail is named and left for a rerun. GitHub keeps runs for 90
      days and artifacts for fewer: an older window collects what remains.
  dev/varka_matrix_yield.py report CACHE      the results file's body, from the cache alone
  dev/varka_matrix_yield.py cover CACHE [--check FILE]
      the cover by branch with the running total; --check: what FILE (the core list) lacks of it
  dev/varka_matrix_yield.py stale CACHE --configurations FILE [--days 60]
      the configurations of FILE (and the platforms) whose bins in a whole matrix (150 bins or
      more ran) saw no failed test in DAYS days: listed for review, never dropped
  dev/varka_matrix_yield.py --selftest

The cache's `runs*.tsv` (repo, run, branch, sha, status, conclusion, created, event, title),
`jobs*.tsv` (repo, run, branch, sha, event, job, conclusion, seconds, runner) and
`failures*.tsv` (repo, run, branch, bin, units, straggler, test|notest|noartifact, test) are all
read, a bin twice in them counted once. A failing test is credited to every configuration of the
bin's failed units, as the bin's logs do not say which unit named it, and a bin keeps its first 20
failed test names.
"""

import argparse
import collections
import csv
import glob
import json
import os
import re
import statistics
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path

REPOS = (("vecbricks/varka", "Varka option matrix"), ("MaxGekk/spark", "varka-option-matrix.yml"))
BIN_JOB = re.compile(r"Option matrix: b[0-9]+$")
# A run of at least this many bins that ran is a whole matrix, not a changed-suite scope.
WHOLE_MATRIX = 150
# The two tests #2138 fixed, which only maskFromWord broke: a known failure, not a catch's kind.
KNOWN_MASK = (
    "DECIMAL digit sum: d38s10 - d38s9",
    "a family switched off declines exactly the coverage rows",
)
STRAGGLER = re.compile(r"ran [0-9]* min against a plan of [0-9]* min")
TEST_LEN = 90


def read_rows(cache, kind, width):
    """Every row of the cache's `<kind>*.tsv` files with at least `width` fields."""
    rows = []
    for path in sorted(glob.glob(os.path.join(cache, kind + "*.tsv"))):
        with open(path, encoding="utf-8", newline="") as f:
            rows += [
                r for r in csv.reader(f, delimiter="\t", quoting=csv.QUOTE_NONE) if len(r) >= width
            ]
    return rows


class Data:
    """The cache, read: bins once each, failures, and the runs' creation times."""

    def __init__(self, cache, since=None, until=None):
        self.created = {(r[0], r[1]): r[6] for r in read_rows(cache, "runs", 8)}

        def inside(run):
            stamp = self.created.get(run)
            if stamp is None:
                return True
            day = stamp[:10]
            return (since is None or day >= since) and (until is None or day <= until)

        seen, self.jobs = set(), []
        for r in read_rows(cache, "jobs", 9):
            key = (r[0], r[1], r[5])
            if key not in seen and inside((r[0], r[1])):
                seen.add(key)
                self.jobs.append(r)
        self.fails = [r for r in read_rows(cache, "failures", 8) if inside((r[0], r[1]))]
        self.branch = {(r[0], r[1]): r[2] for r in self.jobs}

    def ran(self):
        """The bins that ran, success or failure: a cancelled bin's times hold its queue wait."""
        return [r for r in self.jobs if r[6] in ("success", "failure")]


def seconds(row):
    return float(row[7]) if row[7].replace(".", "", 1).isdigit() else 0.0


def kind(row):
    text, cls = row[7], row[6]
    if cls == "noartifact":
        return "infra: no artifact (runner lost / setup)"
    if row[5] and row[5] != "-":
        return "infra: straggler"
    if cls == "notest":
        return "no test named (watchdog, JVM crash, setup)"
    if any(m in text for m in KNOWN_MASK):
        return "known: maskFromWord"
    return "test failure"


def units_of(row):
    """The configurations of a failed bin's failed units, `exit 1: ` kept as the artifact has it."""
    return {u.split("|")[0] for u in row[4].split(";") if u}


def greedy(catches):
    """The cover of `catches`, {key: set of configurations}: [(configuration, new catches)], most
    new catches first and, at a tie, the name first, so the input's order moves nothing. A catch
    no configuration saw is left out."""
    left = {k for k, v in catches.items() if v}
    chosen = []
    while left:
        count = collections.Counter(c for k in left for c in catches[k])
        best = min(count, key=lambda c: (-count[c], c))
        chosen.append((best, count[best]))
        left = {k for k in left if best not in catches[k]}
    return chosen


def ranked(counter, limit=None):
    """`counter`'s items, the most first and a tie by name, so no input order moves a line."""
    return sorted(counter.items(), key=lambda kv: (-kv[1], kv[0]))[:limit]


class Study:
    """The numbers of the results file, computed from `Data`."""

    def __init__(self, data):
        self.data = data
        self.by_bin = {}
        for r in data.fails:
            self.by_bin.setdefault((r[0], r[1], r[3]), []).append(r)
        self.kinds = collections.Counter()
        self.tests = collections.Counter()
        self.real_configs = collections.Counter()
        self.real_runs = set()
        # (repo, run, test) -> the configurations whose units failed in a bin that named it.
        self.catch = collections.defaultdict(set)
        for (repo, run, _), rows in self.by_bin.items():
            kinds = {kind(r) for r in rows}
            real = "test failure" in kinds
            self.kinds["test failure" if real else sorted(kinds)[0]] += 1
            if not real:
                continue
            configs = units_of(rows[0])
            for r in rows:
                if kind(r) == "test failure":
                    self.tests[r[7][:TEST_LEN]] += 1
                    self.catch[(repo, run, r[7][:TEST_LEN])].update(
                        c.replace("exit 1: ", "") for c in configs
                    )
            self.real_configs.update(configs)
            self.real_runs.add((repo, run))
        # (branch, test) -> configurations: a branch's reruns of one failure count once.
        self.by_branch = collections.defaultdict(set)
        for (repo, run, test), configs in self.catch.items():
            if configs:
                self.by_branch[(data.branch.get((repo, run), "?"), test)].update(configs)

    def per_run(self):
        """{(repo, run): the seconds of each bin that ran}."""
        out = collections.defaultdict(list)
        for r in self.data.ran():
            out[(r[0], r[1])].append(seconds(r))
        return out


def lines_of(study):
    """The results file's body, line by line."""
    d = study.data
    out = []
    ran = d.ran()
    per = study.per_run()
    whole = [sum(v) / 3600 for v in per.values() if len(v) >= WHOLE_MATRIX]
    counts = collections.Counter(r[6] for r in d.jobs)
    runs = {(r[0], r[1]) for r in d.jobs}
    order = ["success", "failure", "cancelled"]
    conclusions = {k: counts[k] for k in order + sorted(set(counts) - set(order)) if counts[k]}
    sizes = [len(v) for v in per.values()]
    hours = statistics.median(sum(v) / 3600 for v in per.values())
    out += [
        f"bin jobs that ran (success or failure): {len(ran)} of {len(d.jobs)};"
        f" {sum(seconds(r) for r in ran) / 3600:.0f} runner-hours",
        f"per run, bin jobs that ran: median {statistics.median(sizes):.0f}, max {max(sizes)}",
        f"per run, runner-hours of bin jobs that ran: median {hours:.1f}",
        f"per run with at least {WHOLE_MATRIX} bins run (a whole matrix): {len(whole)} runs,"
        f" median {statistics.median(whole):.1f} runner-hours",
        "",
    ]
    out.append(
        f"runs {len(runs)}, bin jobs {len(d.jobs)} (all conclusions), conclusions {conclusions};"
        " runner-hours above count only bins that ran"
    )
    out.append("\nfailed bins by kind:")
    out += [f"  {n:4d}  {k}" for k, n in ranked(study.kinds)]
    out.append(f"\nruns with at least one real test failure: {len(study.real_runs)} of {len(runs)}")
    out.append("\nconfigurations in bins with real test failures (top 25):")
    out += [f"  {n:3d}  {c}" for c, n in ranked(study.real_configs, 25)]
    out.append("\nmost frequent failing tests (top 15):")
    out += [f"  {n:3d}  {t}" for t, n in ranked(study.tests, 15)]
    out.append(f"\ndistinct catches (run, test): {len(study.catch)}")
    out.append(
        f"catches with no configuration recorded: {sum(1 for v in study.catch.values() if not v)}"
    )
    chosen = greedy(study.catch)
    out.append(f"greedy cover: {len(chosen)} configurations catch every one:")
    out += [f"  +{n:3d}  {c}" for c, n in chosen]
    solo = collections.Counter(next(iter(v)) for v in study.catch.values() if len(v) == 1)
    out.append("\ncatches only one configuration saw:")
    out += [f"  {n:3d}  {c}" for c, n in ranked(solo)]
    branches = {b for b, _ in study.by_branch}
    out.append(
        f"\ndistinct catches by (branch, test): {len(study.by_branch)} across {len(branches)}"
        " branches"
    )
    chosen = greedy(study.by_branch)
    out.append(f"greedy cover by branch: {len(chosen)} configurations:")
    out += [f"  +{n:3d}  {c}" for c, n in chosen]
    ever = set().union(*study.by_branch.values()) if study.by_branch else set()
    out.append(f"configurations that ever caught something: {len(ever)}")
    return out


def cover_lines(study):
    """The cover by branch with the running total, and the cover's configurations in order."""
    chosen = greedy(study.by_branch)
    total, run, out = len(study.by_branch), 0, []
    out.append(f"the cover by branch: {len(chosen)} configurations, {total} catches")
    for name, new in chosen:
        run += new
        out.append(f"  +{new:3d}  {run:3d} of {total}  {name}")
    return out, [name for name, _ in chosen]


def core_names(path):
    """The names of a configuration list: one a line, `#` and what follows it a comment, and a
    line starting `==` (the build's own notice in `dev/varka_matrix.sh --list`) left out."""
    names = []
    for line in Path(path).read_text(encoding="utf-8").splitlines():
        name = line.split("#", 1)[0].strip()
        if name and not name.startswith("=="):
            names.append(name)
    return names


def stale(study, configurations, days, until):
    """The configurations no failed test of a whole matrix in the last `days` days names, and the
    days the cache covers: [(name)], covered."""
    d = study.data
    whole = {k for k, n in study.per_run().items() if len(n) >= WHOLE_MATRIX}

    def at(run):
        return datetime.fromisoformat(d.created[run].replace("Z", "+00:00"))

    dated = [k for k in whole if k in d.created]
    seen = set()
    for (repo, run, _), configs in study.catch.items():
        if (repo, run) in dated and at((repo, run)) >= until - timedelta(days=days):
            seen.update(configs)
    covered = (until - min(map(at, dated))).days if dated else 0
    return [c for c in configurations if c not in seen], covered


# The collection ---------------------------------------------------------------------------------


def gh(*args, retries=4, pause=8.0):
    """`gh ARGS` standard output, or None after `retries` failures."""
    for attempt in range(retries):
        done = subprocess.run(["gh", *args], capture_output=True, text=True)
        if done.returncode == 0:
            return done.stdout
        if attempt + 1 < retries:
            time.sleep(pause)
    return None


def epoch(stamp):
    return datetime.fromisoformat(stamp.replace("Z", "+00:00")).timestamp()


def failed_rows(repo, run, branch, name, root):
    """The failures rows of one failed bin whose artifact is unpacked at `root`."""
    units = set()
    for path in glob.glob(os.path.join(root, "**", "*-failed", "units.txt"), recursive=True):
        for line in Path(path).read_text(encoding="utf-8", errors="replace").splitlines():
            if line:
                units.add("|".join(line.split("|")[:2]))
    straggler, tests = "", set()
    for base, _, files in os.walk(root):
        for f in files:
            text = Path(base, f).read_text(encoding="utf-8", errors="replace")
            if not straggler:
                found = STRAGGLER.search(text)
                straggler = found.group(0) if found else ""
            for line in text.splitlines():
                if "*** FAILED ***" in line:
                    tests.add(re.sub(r"^- ", "", line.replace(" *** FAILED ***", "", 1)))
    head = [repo, run, branch, name, ";".join(sorted(units)), straggler]
    if not tests:
        return [head + ["notest", "-"]]
    return [head + ["test", t] for t in sorted(tests)[:20]]


def collect(cache, since, until, call=gh, repos=REPOS):
    """Fill `cache` from the API for the runs created from `since` to `until` (dates). Returns the
    runs it could not read."""
    os.makedirs(cache, exist_ok=True)
    known = {(r[0], r[1]) for r in read_rows(cache, "runs", 8) if r[4] == "completed"}
    left = []
    for repo, workflow in repos:
        listed = call(
            "run", "list", "-R", repo, "-w", workflow, "-L", "1000",
            "--created", f"{since}..{until}",
            "--json", "databaseId,headBranch,headSha,status,conclusion,createdAt,event,"
            "displayTitle",
        )  # fmt: skip
        if listed is None:
            left.append(f"{repo}: the run list")
            continue
        if len(json.loads(listed)) >= 1000:
            left.append(f"{repo}: 1000 runs listed, the window may hold more")
        for run in json.loads(listed):
            rid = str(run["databaseId"])
            if (repo, rid) in known or run["status"] != "completed":
                continue
            branch, sha = run["headBranch"], run["headSha"][:11]
            jobs = []
            for page in range(1, 20):
                got = call(
                    "api",
                    f"repos/{repo}/actions/runs/{rid}/jobs?per_page=100&page={page}&filter=latest",
                )
                if got is None:
                    jobs = None
                    break
                page_jobs = json.loads(got)["jobs"]
                jobs += [j for j in page_jobs if BIN_JOB.search(j["name"])]
                if len(page_jobs) < 100:
                    break
            if jobs is None:
                left.append(f"{repo} run {rid}")
                continue
            job_rows, fail_rows = [], []
            for j in jobs:
                took = ""
                if j.get("completed_at") and j.get("started_at"):
                    took = int(epoch(j["completed_at"]) - epoch(j["started_at"]))
                job_rows.append(
                    [repo, rid, branch, sha, run["event"], j["name"], j["conclusion"] or "",
                     str(took), j.get("runner_name") or ""]
                )  # fmt: skip
                if j["conclusion"] != "failure":
                    continue
                name = j["name"].replace("Option matrix: ", "")
                with tempfile.TemporaryDirectory() as root:
                    got = call(
                        "run", "download", rid, "-R", repo, "-n", f"varka-option-matrix-{name}",
                        "-D", root,
                    )  # fmt: skip
                    if got is None:
                        fail_rows.append([repo, rid, branch, name, "-", "-", "noartifact", "-"])
                    else:
                        fail_rows += failed_rows(repo, rid, branch, name, root)
            # The run's rows go in together and the run's row last, so an interrupted run is read
            # again, and a bin read twice counts once.
            append(cache, "jobs.tsv", job_rows)
            append(cache, "failures.tsv", fail_rows)
            append(
                cache,
                "runs.tsv",
                [[repo, rid, branch, sha, run["status"], run["conclusion"] or "",
                  run["createdAt"], run["event"], run["displayTitle"]]],
            )  # fmt: skip
    return left


def append(cache, name, rows):
    """Adds `rows` to a cache file; a tab or line break in a field (a test's name) is a space."""
    with open(os.path.join(cache, name), "a", encoding="utf-8") as f:
        for row in rows:
            f.write("\t".join(re.sub(r"[\t\r\n]", " ", str(x)) for x in row) + "\n")


# The tests --------------------------------------------------------------------------------------


def planted(cache):
    """A cache of three runs: two whole matrices (150 bins that ran) and a changed-suite run."""
    jobs, runs, fails = [], [], []

    def run(repo, rid, branch, bins, created, failed=()):
        runs.append([repo, rid, branch, "sha", "completed", "failure", created, "x", "t"])
        for i in range(bins):
            name = f"Option matrix: b{i:03d}"
            state = "failure" if i in failed else ("cancelled" if i == bins - 1 else "success")
            jobs.append([repo, rid, branch, "sha", "d", name, state, "3600", "r"])

    run("a/b", "1", "pr-1", 151, "2026-12-01T00:00:00Z", failed=(0, 1, 2))
    run("a/b", "2", "pr-1", 151, "2026-12-02T00:00:00Z", failed=(0,))
    run("a/b", "3", "pr-2", 5, "2026-12-03T00:00:00Z", failed=(0,))
    row = ["a/b", "1", "pr-1"]
    fails += [
        row + ["b000", "exit 1: cse=false|sql;exit 1: isa=arm|sql", "", "test", "t one"],
        row + ["b001", "exit 1: cse=false|sql", "", "test", "t one"],
        row + ["b001", "exit 1: cse=false|sql", "", "test", "t two"],
        row + ["b002", "exit 1: a=1|sql", "", "test", "DECIMAL digit sum: d38s10 - d38s9 x"],
        ["a/b", "2", "pr-1", "b000", "exit 1: cse=false|sql", "", "test", "t one"],
        ["a/b", "3", "pr-2", "b000", "exit 1: x=2|sql", "", "test", "t three"],
    ]
    append(cache, "runs.tsv", runs)
    append(cache, "jobs.tsv", jobs)
    append(cache, "failures.tsv", fails)


class YieldSelfTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.cache = self.tmp.name
        planted(self.cache)

    def tearDown(self):
        self.tmp.cleanup()

    def test_the_report_counts_bins_that_ran_and_a_whole_matrix(self):
        out = "\n".join(lines_of(Study(Data(self.cache))))
        self.assertIn("bin jobs that ran (success or failure): 304 of 307; 304 runner-hours", out)
        self.assertIn("(a whole matrix): 2 runs, median 150.0 runner-hours", out)
        self.assertIn("   4  test failure", out)
        self.assertIn("   1  known: maskFromWord", out)

    def test_a_catch_is_counted_per_run_and_per_branch_and_the_cover_is_greedy(self):
        study = Study(Data(self.cache))
        # t one (runs 1 and 2), t two, t three: four per run, three per branch and test.
        self.assertEqual(len(study.catch), 4)
        self.assertEqual(len(study.by_branch), 3)
        self.assertEqual(greedy(study.by_branch), [("cse=false", 2), ("x=2", 1)])
        self.assertEqual(study.by_branch[("pr-1", "t one")], {"cse=false", "isa=arm"})

    def test_the_cover_does_not_depend_on_the_order_of_the_input(self):
        catches = {"p": {"b", "a"}, "q": {"a", "b"}}
        self.assertEqual(greedy(catches), greedy(dict(reversed(list(catches.items())))))
        self.assertEqual(greedy(catches), [("a", 2)])

    def test_a_configuration_silent_in_every_whole_matrix_is_listed_not_dropped(self):
        study = Study(Data(self.cache))
        until = datetime(2026, 12, 13, tzinfo=timezone.utc)
        names, covered = stale(study, ["cse=false", "isa=arm", "w=1", "x=2"], 60, until)
        # x=2 failed only in a changed-suite run, which is no whole matrix.
        self.assertEqual(names, ["w=1", "x=2"])
        self.assertEqual(covered, 12)
        later, _ = stale(study, ["cse=false"], 5, until)
        self.assertEqual(later, ["cse=false"])

    def test_a_window_keeps_the_runs_created_in_it(self):
        data = Data(self.cache, since="2026-12-02", until="2026-12-02")
        self.assertEqual({r[1] for r in data.jobs}, {"2"})

    def test_collect_reads_a_fake_api_once_and_names_what_it_could_not_read(self):
        with tempfile.TemporaryDirectory() as fresh:
            lists = {
                "a/b": [
                    {"databaseId": 7, "headBranch": "br", "headSha": "0123456789abcdef",
                     "status": "completed", "conclusion": "failure",
                     "createdAt": "2026-12-05T00:00:00Z", "event": "workflow_dispatch",
                     "displayTitle": "t"},
                    {"databaseId": 8, "headBranch": "br", "headSha": "ffff", "status": "queued",
                     "conclusion": None, "createdAt": "2026-12-05T00:00:00Z", "event": "e",
                     "displayTitle": "t"},
                ]
            }  # fmt: skip

            def call(*args):
                if args[0] == "run" and args[1] == "list":
                    return json.dumps(lists.get(args[3], []))
                if args[0] == "api":
                    jobs = [
                        {"name": "Option matrix: b000", "conclusion": "failure",
                         "started_at": "2026-12-05T00:00:00Z",
                         "completed_at": "2026-12-05T00:10:00Z", "runner_name": "r"},
                        {"name": "Option matrix: report", "conclusion": "success"},
                    ]  # fmt: skip
                    return json.dumps({"jobs": jobs if "page=1" in args[1] else []})
                root = args[args.index("-D") + 1]
                os.makedirs(os.path.join(root, "b000-failed"))
                Path(root, "b000-failed", "units.txt").write_text("exit 1: cse=false|sql|S\n")
                Path(root, "run.log").write_text("- t one *** FAILED ***\n")
                return ""

            repos = (("a/b", "w"),)
            self.assertEqual(collect(fresh, "2026-12-01", "2026-12-13", call, repos), [])
            self.assertEqual(collect(fresh, "2026-12-01", "2026-12-13", call, repos), [])
            data = Data(fresh)
            self.assertEqual(len(data.jobs), 1)
            self.assertEqual(data.jobs[0][7], "600")
            self.assertEqual(data.fails[0][4], "exit 1: cse=false|sql")
            self.assertEqual(data.fails[0][7], "t one")
            never = lambda *a: None  # noqa: E731
            self.assertEqual(collect(fresh, "x", "y", never, repos), ["a/b: the run list"])


def main(argv):
    if argv[:1] == ["--selftest"]:
        result = unittest.main(argv=[sys.argv[0]], exit=False, verbosity=0).result
        ok = result.wasSuccessful()
        print("varka_matrix_yield selftest: " + ("ok" if ok else "FAILED"))
        return 0 if ok else 1
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    sub = parser.add_subparsers(dest="cmd", required=True)
    for name in ("collect", "report", "cover", "stale"):
        p = sub.add_parser(name)
        p.add_argument("cache")
        p.add_argument("--since", help="first day of the window, YYYY-MM-DD")
        p.add_argument("--until", help="last day of the window, YYYY-MM-DD")
        if name == "collect":
            p.add_argument("--days", type=int, default=30)
        if name == "cover":
            p.add_argument("--check", metavar="FILE", help="the committed core list")
        if name == "stale":
            p.add_argument("--configurations", required=True, metavar="FILE")
            p.add_argument("--days", type=int, default=60)
    args = parser.parse_args(argv)
    today = datetime.now(timezone.utc).date()
    until = args.until or today.isoformat()
    if args.cmd == "collect":
        since = args.since or (datetime.fromisoformat(until) - timedelta(days=args.days)).date()
        left = collect(args.cache, str(since), until)
        for name in left:
            print(f"not read, rerun to retry: {name}", file=sys.stderr)
        return 1 if left else 0
    study = Study(Data(args.cache, args.since, args.until))
    if args.cmd == "report":
        print("\n".join(lines_of(study)))
    elif args.cmd == "cover":
        out, names = cover_lines(study)
        print("\n".join(out))
        if args.check:
            have = core_names(args.check)
            extra = [n for n in have if n not in names and n != "defaults"]
            lacks = [n for n in names if n not in have]
            print(f"\nin {args.check}, not in the cover: {', '.join(extra) or 'none'}")
            print(f"in the cover, not in {args.check}: {', '.join(lacks) or 'none'}")
            return 1 if extra or lacks else 0
    else:
        base = datetime.fromisoformat(until).replace(tzinfo=timezone.utc) + timedelta(days=1)
        from varka_matrix_bins import PLATFORMS

        listed = core_names(args.configurations)
        listed += [p for p in PLATFORMS if p not in listed]
        names, covered = stale(study, listed, args.days, base)
        print(
            f"{len(names)} configuration(s) with no failed test in a whole matrix in"
            f" {args.days} days, for review (none is dropped); the cache covers {covered} days"
        )
        if covered < args.days:
            print(f"the cache reaches back {covered} days only: collect --days {args.days} first")
        for name in names:
            print(f"  {name}")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
