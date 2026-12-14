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
The scope of an option matrix run: which suites a branch changed, and what a changed run keeps.

Four modes, all called by `.github/workflows/varka-option-matrix.yml`:

  dev/varka_matrix_scope.py BASE HEAD --suites

prints the suites the diff from `BASE` to `HEAD` adds or changes, one per line, the list the
workflow's "Find the changed suites" step hands to the planner's first stage. A change to the
option table or the matrix's own classes names `VarkaMatrixSuite`, as `dev/varka_ops/pre-pr.sh`'s
`pick_suites` does. A change to the proof renderer `VarkaProofFiles.java` names
`VarkaProofFilesSuite` and the suites that call it, and one to a top-level
`sql/varka/proofs/*.smt2` names `VarkaProofFilesSuite` (the local gate's picker does neither). A
diff that fails names nothing, so no suite runs first.

  dev/varka_matrix_scope.py BASE HEAD --kind

prints the scope a pull request's diff needs, for a run dispatched with `scope=auto`: `full` when
it changes main code, the build or the matrix's own tooling; `none` when every path is
documentation or tooling the bins never run (`*.md`, `docs/`, `dev/` and `.github/` outside the
matrix's files), since then no configuration can turn a test red that the Build ran green;
`changed` when every other path is a suite, or a proof the proof suite reads, so that the
changed suites' bins cover it. Anything else - a shared test helper, a test resource, data a suite
reads, a deleted file - prints `full`, as do an empty diff and a diff that fails. The diff here
counts deletions, which `--suites` leaves out.

  dev/varka_matrix_scope.py PLAN.json --scope changed|full|none

(VARKA-718) applies the run's scope to the planner's plan. With `full`, or anything but
`changed` and `none`, the plan is left as the planner wrote it. With `none` both lists are
emptied and the run's verdict is green with no bin: the diff changed nothing a bin runs. With
`changed`, the plan's `rest` list is emptied when its `first` list, the changed suites' bins,
is not empty, and the step prints the summary line. When `first` is empty - no changed suite,
or every name the changed files hold dropped by the planner's exclusions, its stages, or its cap -
the plan is left whole and the line says so: a run of zero bins would be green and cover nothing.

  dev/varka_matrix_scope.py PLAN.json --configs "defaults,cse=false"

(VARKA-720) keeps the units of the configurations named, and drops a bin left with none. The
default, an empty list, keeps every configuration as the planner wrote it; a filter that would
leave no bin at all keeps the whole plan, since a run of zero bins would be green and cover
nothing.

  dev/varka_matrix_scope.py --selftest
"""

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

# The changed test files that are suites, by their simple names (pre-pr.sh's `suites`).
SUITE = re.compile(r"^sql/(?:catalyst|core)/src/test/.*/([^/]+Suite)\.(?:scala|java)$")
# A change to the option table or the matrix's own classes runs the suite that checks them.
OPTIONS = re.compile(r"codegen/varka/VarkaEmitOptions?\.java$|codegen/varka/VarkaMatrix")
OPTIONS_SUITE = "VarkaMatrixSuite"
# The proof renderer and the proofs it writes are checked by one suite that is not named after
# either, so the file-name rule above never finds it. Only `VarkaProofFiles.java` and the
# top-level `*.smt2` files are named: the sibling renderers (`VarkaDecimalCastProofFile`,
# `VarkaRefinementFile`, ...), `README.md` and `spec/` are read by other suites too, and a diff of
# them still falls back to the whole plan, the safe default.
PROOF_FILES = re.compile(r"codegen/varka/VarkaProofFiles\.java$|^sql/varka/proofs/[^/]+\.smt2$")
PROOF_FILES_SUITE = "VarkaProofFilesSuite"
# Other suites call `VarkaProofFiles`'s divisor lists and word laws, so a change to the renderer
# runs them with it.
PROOF_FILES_USERS = (
    "VarkaChronoSuite",
    "VarkaDivisorProofSuite",
    "VarkaEmitterDivisionSuite",
    "VarkaEmitterYmDivideSuite",
    "VarkaSmtTermSuite",
)
RENDERER = re.compile(r"codegen/varka/VarkaProofFiles\.java$")
# What a bin runs besides the code under test: the matrix's workflow, the actions and scripts it
# calls, the build, and main code anywhere. A diff touching any of them needs the whole matrix.
FULL = re.compile(
    r"(^|/)src/main/|^project/|^build/|(^|/)pom\.xml$|^\.github/workflows/varka-option-matrix"
    r"|^\.github/actions/"
    r"|^dev/(varka_matrix|varka_scoped_suites|varka_suite_shards|varka_sweeps|varka_ci_ledger"
    r"|varka_bin_units_test)"
)
# Paths no bin reads under a configuration: documentation, and tooling outside FULL. A suite that
# reads a markdown file (a plan, a skill) checks its text, which no configuration changes.
NONE = re.compile(r"\.md$|^docs/|^dev/|^\.github/")


def changed_paths(base, head, cwd=None):
    """The paths the diff adds or modifies, or None when `git diff` fails. Renames count as an
    add and a delete, as in pre-pr.sh."""
    got = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", "--diff-filter=AM", base, head],
        cwd=cwd,
        capture_output=True,
        text=True,
    )
    if got.returncode != 0:
        print(
            f"varka_matrix_scope: git diff {base} {head} failed, so no suite is listed:"
            f" {got.stderr.strip()}",
            file=sys.stderr,
        )
        return None
    return [p for p in got.stdout.splitlines() if p]


def suites(paths):
    """The changed suites of `paths`, each once, sorted."""
    out = set()
    for path in paths:
        m = SUITE.match(path)
        if m:
            out.add(m.group(1))
        if OPTIONS.search(path):
            out.add(OPTIONS_SUITE)
        if PROOF_FILES.search(path):
            out.add(PROOF_FILES_SUITE)
        if RENDERER.search(path):
            out.update(PROOF_FILES_USERS)
    return sorted(out)


def all_paths(base, head, cwd=None):
    """Every path the diff touches, deletions included, or None when `git diff` fails."""
    got = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", base, head],
        cwd=cwd,
        capture_output=True,
        text=True,
    )
    if got.returncode != 0:
        print(
            f"varka_matrix_scope: git diff {base} {head} failed: {got.stderr.strip()}",
            file=sys.stderr,
        )
        return None
    return [p for p in got.stdout.splitlines() if p]


def kind(paths, deleted=()):
    """The scope `paths` need: `full`, `changed` or `none`. A failed diff (`None`), an empty one,
    and any deleted path outside NONE are `full`: the changed suites cannot vouch for them."""
    if not paths or any(FULL.search(p) for p in paths):
        return "full"
    rest = [p for p in paths if not NONE.search(p)]
    if not rest:
        return "none"
    if any(p in deleted or not (SUITE.match(p) or PROOF_FILES.search(p)) for p in rest):
        return "full"
    return "changed"


def apply(path, scope):
    """Applies `scope` to the plan at `path`, returns the summary line, and whether `rest` went."""
    with open(path, encoding="utf-8") as f:
        plan = json.load(f)
    if scope == "none":
        plan["first"] = []
        plan["rest"] = []
        line = "scope none: the diff changes only documentation and tooling, so no bin runs"
    elif scope != "changed":
        return "", False
    else:
        n = len(plan.get("first", []))
        if n == 0:
            return ("scope changed, no changed-suite bin: the full matrix runs", False)
        plan["rest"] = []
        line = "scope changed: the %d changed-suite bin(s) run; the rest are master's" % n
    directory = os.path.dirname(os.path.abspath(path))
    fd, tmp = tempfile.mkstemp(dir=directory, prefix=".plan-", suffix=".json")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(plan, f, sort_keys=True)
        f.write("\n")
    os.replace(tmp, path)
    return (line, True)


def filter_configs(path, names):
    """Keeps each bin's units of the configurations in `names`; returns the line and whether the
    plan changed. An empty `names` leaves the plan alone, and so does one that would empty it."""
    if not names:
        return "", False
    with open(path, encoding="utf-8") as f:
        plan = json.load(f)
    kept, dropped = 0, 0
    for key in ("first", "rest"):
        bins = []
        for b in plan.get(key, []):
            lines = [u for u in b.get("units", "").split("\n") if u]
            keep = [u for u in lines if u.split("|", 1)[0] in names]
            dropped += len(lines) - len(keep)
            if keep:
                b = dict(b)
                b["units"] = "\n".join(keep)
                bins.append(b)
        kept += len(bins)
        plan[key] = bins
    if kept == 0:
        return (
            "configs: none of %s has a bin; the whole plan runs" % ",".join(sorted(names)),
            False,
        )
    directory = os.path.dirname(os.path.abspath(path))
    fd, tmp = tempfile.mkstemp(dir=directory, prefix=".plan-", suffix=".json")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(plan, f, sort_keys=True)
        f.write("\n")
    os.replace(tmp, path)
    return (
        "configs: the %d bin(s) of %s run; %d unit(s) of other configurations dropped"
        % (kept, ",".join(sorted(names)), dropped),
        True,
    )


class ConfigsSelfTest(unittest.TestCase):
    """The `--configs` mode, on a scratch plan, as the plan step calls it."""

    def plan_of(self, names):
        with tempfile.TemporaryDirectory() as d:
            plan = os.path.join(d, "plan.json")
            bins = {
                "first": [
                    {"bin": "b000", "units": "cse=false|catalyst|ASuite\ndefaults|catalyst|BSuite"}
                ],
                "rest": [{"bin": "b001", "units": "useAVX=3|sql|CSuite"}],
            }
            with open(plan, "w", encoding="utf-8") as f:
                json.dump(bins, f)
            line, changed = filter_configs(plan, names)
            with open(plan, encoding="utf-8") as f:
                after = json.load(f)
        return line, changed, after

    def test_a_named_configuration_keeps_its_units_and_drops_the_rest(self):
        line, changed, after = self.plan_of({"cse=false"})
        self.assertTrue(changed)
        self.assertEqual(after["first"][0]["units"], "cse=false|catalyst|ASuite")
        self.assertEqual(after["rest"], [])
        self.assertIn("2 unit(s) of other configurations dropped", line)

    def test_no_configuration_named_leaves_the_plan_alone(self):
        line, changed, after = self.plan_of(set())
        self.assertFalse(changed)
        self.assertEqual(line, "")
        self.assertEqual(len(after["rest"]), 1)

    def test_a_filter_that_would_empty_the_plan_keeps_it(self):
        line, changed, after = self.plan_of({"lanesOverride=4"})
        self.assertFalse(changed)
        self.assertIn("none of lanesOverride=4 has a bin", line)
        self.assertEqual(len(after["first"]), 1)
        self.assertEqual(len(after["rest"]), 1)


class SuitesSelfTest(unittest.TestCase):
    """The `--suites` mode, on a scratch repository, as the workflow calls it."""

    def git(self, *args):
        subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def commit(self, files):
        for path, text in files.items():
            p = Path(self.repo, path)
            if text is None:
                p.unlink()
                continue
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(text, encoding="utf-8")
        self.git("add", "-A")
        self.git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "c")
        return subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=self.repo, check=True, capture_output=True, text=True
        ).stdout.strip()

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = self.tmp.name
        self.git("init", "-q")
        self.cat = "sql/catalyst/src/test/scala/org/x/codegen/varka/"
        self.core = "sql/core/src/test/java/org/x/"
        self.main = "sql/catalyst/src/main/java/org/x/codegen/varka/"
        self.base = self.commit(
            {
                self.cat + "OldSuite.scala": "a",
                self.cat + "GoneSuite.scala": "a",
                self.cat + "VarkaMatrixSuite.scala": "a",
                self.main + "VarkaEmitOption.java": "a",
                "README.md": "a",
            }
        )

    def tearDown(self):
        self.tmp.cleanup()

    def scope(self, head):
        paths = changed_paths(self.base, head, cwd=self.repo)
        return None if paths is None else suites(paths)

    def test_a_planted_diff_lists_its_added_and_changed_suites_once(self):
        head = self.commit(
            {
                self.cat + "OldSuite.scala": "b",
                self.cat + "GoneSuite.scala": None,
                self.core + "NewSuite.java": "a",
                # A second suite of the same name in the other module is still one suite.
                "sql/core/src/test/scala/org/y/OldSuite.scala": "a",
                self.cat + "VarkaHelper.scala": "a",
                "sql/core/src/main/scala/org/x/MainSuite.scala": "a",
                "core/src/test/scala/org/x/SparkSuite.scala": "a",
                "README.md": "b",
            }
        )
        self.assertEqual(self.scope(head), ["NewSuite", "OldSuite"])

    def test_an_option_change_adds_the_matrix_suite_once(self):
        head = self.commit(
            {self.main + "VarkaEmitOption.java": "b", self.cat + "VarkaMatrixSuite.scala": "b"}
        )
        self.assertEqual(self.scope(head), [OPTIONS_SUITE])
        later = self.commit({self.cat + "VarkaMatrixRunsHelper.java": "a"})
        self.assertEqual(self.scope(later), [OPTIONS_SUITE])

    def test_a_proof_change_adds_the_proof_files_suite_once(self):
        head = self.commit(
            {"sql/varka/proofs/decimal_scale.smt2": "a", "sql/varka/proofs/casts.smt2": "a"}
        )
        self.assertEqual(self.scope(head), [PROOF_FILES_SUITE])
        # The renderer names the suites that call it too, once each.
        later = self.commit({self.cat + "VarkaProofFiles.java": "a"})
        self.assertEqual(
            suites(changed_paths(head, later, cwd=self.repo)),
            sorted([PROOF_FILES_SUITE, *PROOF_FILES_USERS]),
        )

    def test_a_proof_look_alike_names_nothing(self):
        # The proofs' README and spec, a sibling renderer, a look-alike directory and a helper
        # named for the renderer are read by other suites or by none: the run falls back.
        head = self.commit(
            {
                "sql/varka/proofs/README.md": "a",
                "sql/varka/proofs/spec/STANDARD.md": "a",
                "sql/varka/proofs/spec/other.smt2": "a",
                "sql/varka/proofs_notes/a.smt2": "a",
                self.cat + "VarkaRefinementFile.java": "a",
                self.main + "VarkaProofFilesHelper.java": "a",
            }
        )
        self.assertEqual(self.scope(head), [])

    def test_a_failed_diff_lists_no_suite(self):
        self.assertIsNone(changed_paths("0" * 40, "HEAD", cwd=self.repo))
        self.assertEqual(main(["0" * 40, "HEAD", "--suites"], cwd=self.repo), 0)

    def test_no_change_lists_nothing(self):
        self.assertEqual(self.scope(self.base), [])


class ScopeSelfTest(unittest.TestCase):
    """The `--scope` mode, on a scratch plan, as the plan step calls it."""

    def scope_of(self, first, scope):
        with tempfile.TemporaryDirectory() as d:
            plan = os.path.join(d, "plan.json")
            with open(plan, "w", encoding="utf-8") as f:
                json.dump({"first": first, "rest": [{"bin": "b001"}, {"bin": "b002"}]}, f)
            line, emptied = apply(plan, scope)
            with open(plan, encoding="utf-8") as f:
                after = json.load(f)
        return line, emptied, after

    def test_a_changed_run_with_bins_drops_the_rest(self):
        line, emptied, after = self.scope_of([{"bin": "b000"}], "changed")
        self.assertTrue(emptied)
        self.assertEqual(after["rest"], [])
        self.assertIn("scope changed: the 1 changed-suite bin(s)", line)

    def test_a_changed_run_without_bins_keeps_the_whole_plan(self):
        line, emptied, after = self.scope_of([], "changed")
        self.assertFalse(emptied)
        self.assertEqual(len(after["rest"]), 2)
        self.assertIn("no changed-suite bin", line)

    def test_the_full_scope_leaves_the_plan_alone(self):
        line, emptied, after = self.scope_of([{"bin": "b000"}], "full")
        self.assertFalse(emptied)
        self.assertEqual(len(after["rest"]), 2)
        self.assertEqual(line, "")

    def test_the_none_scope_empties_both_lists(self):
        line, emptied, after = self.scope_of([{"bin": "b000"}], "none")
        self.assertTrue(emptied)
        self.assertEqual((after["first"], after["rest"]), ([], []))
        self.assertIn("scope none", line)


class KindSelfTest(unittest.TestCase):
    """The `--kind` decision, on path lists like a pull request's."""

    def test_documentation_and_tooling_alone_need_no_bin(self):
        paths = [
            "sql/varka/plans/m8/PLAN.md",
            "sql/varka/AGENTS.md",
            "dev/varka_issues.py",
            "dev/varka_task_new.sh",
            ".github/workflows/varka-issues.yml",
            ".github/ISSUE_TEMPLATE/varka-take-a-task.md",
            "docs/sql-ref.md",
        ]
        self.assertEqual(kind(paths), "none")

    def test_main_code_anywhere_needs_the_whole_matrix(self):
        for path in (
            "sql/catalyst/src/main/java/A.java",
            "core/src/main/scala/B.scala",
            "project/SparkBuild.scala",
            "sql/core/pom.xml",
            "build/sbt",
        ):
            self.assertEqual(kind(["dev/varka_issues.py", path]), "full", path)

    def test_the_matrix_tooling_needs_the_whole_matrix(self):
        for path in (
            ".github/workflows/varka-option-matrix.yml",
            "dev/varka_matrix_bins.py",
            "dev/varka_matrix.sh",
            "dev/varka_scoped_suites.sh",
            "dev/varka_suite_shards.py",
            "dev/varka_sweeps.py",
            "dev/varka_ci_ledger.py",
            "dev/varka_bin_units_test.py",
        ):
            self.assertEqual(kind([path]), "full", path)

    def test_suites_and_proofs_alone_run_the_changed_scope(self):
        for path in (
            "sql/core/src/test/scala/org/a/XSuite.scala",
            "sql/catalyst/src/test/java/org/a/YSuite.java",
            "sql/varka/proofs/a.smt2",
        ):
            self.assertEqual(kind(["sql/varka/plans/m8/PLAN.md", path]), "changed", path)

    def test_what_no_changed_suite_vouches_for_needs_the_whole_matrix(self):
        for path in (
            "sql/catalyst/src/test/java/org/a/VarkaChildProcess.java",
            "sql/core/src/test/resources/a.sql",
            "sql/varka/fuzz/expected_errors.tsv",
            "sql/varka/plans/m8/census_curated.txt",
            "sql/varka/plans/m8/results/VARKA-376-census-neoverse-n2.json",
            "sql/varka/coverage/reach/a.tsv",
            "sql/varka/matrix/skips.tsv",
            ".github/actions/install-varka-engine/action.yml",
        ):
            paths = ["sql/core/src/test/scala/org/a/XSuite.scala", path]
            self.assertEqual(kind(paths), "full", path)

    def test_a_deleted_suite_needs_the_whole_matrix(self):
        path = "sql/core/src/test/scala/org/a/XSuite.scala"
        self.assertEqual(kind([path], deleted={path}), "full")
        self.assertEqual(kind(["a.md"], deleted={"a.md"}), "none")

    def test_a_failed_or_empty_diff_needs_the_whole_matrix(self):
        self.assertEqual(kind(None), "full")
        self.assertEqual(kind([]), "full")


def main(argv, cwd=None):
    if argv in (["--help"], ["-h"]):
        print(__doc__.strip())
        return 0
    if argv[:1] == ["--selftest"]:
        result = unittest.main(
            argv=[
                sys.argv[0],
                "SuitesSelfTest",
                "ConfigsSelfTest",
                "ScopeSelfTest",
                "KindSelfTest",
            ],
            exit=False,
            verbosity=0,
        ).result
        ok = result.wasSuccessful()
        print("varka_matrix_scope selftest: " + ("ok" if ok else "FAILED"))
        return 0 if ok else 1
    if "--kind" in argv:
        parser = argparse.ArgumentParser()
        parser.add_argument("base")
        parser.add_argument("head")
        parser.add_argument(
            "--kind", action="store_true", required=True, help="print the scope the diff needs"
        )
        args = parser.parse_args(argv)
        paths = all_paths(args.base, args.head, cwd=cwd)
        kept = changed_paths(args.base, args.head, cwd=cwd) if paths is not None else None
        deleted = set(paths or []) - set(kept or [])
        print(kind(paths, deleted) if kept is not None else "full")
        return 0
    if "--suites" in argv:
        parser = argparse.ArgumentParser()
        parser.add_argument("base")
        parser.add_argument("head")
        parser.add_argument(
            "--suites", action="store_true", required=True, help="print the changed suites"
        )
        args = parser.parse_args(argv)
        paths = changed_paths(args.base, args.head, cwd=cwd)
        for name in suites(paths or []):
            print(name)
        return 0
    args = list(argv)
    configs = set()
    if "--configs" in args:
        i = args.index("--configs")
        configs = {c.strip() for c in args[i + 1].split(",") if c.strip()}
        del args[i : i + 2]
        if len(args) != 1:
            print("usage: dev/varka_matrix_scope.py PLAN.json --configs a,b", file=sys.stderr)
            return 2
        line, _ = filter_configs(args[0], configs)
        if line:
            print(line)
        return 0
    scope = "full"
    if "--scope" in args:
        i = args.index("--scope")
        scope = args[i + 1]
        del args[i : i + 2]
    if len(args) != 1:
        print(
            "usage: dev/varka_matrix_scope.py BASE HEAD --suites|--kind | PLAN.json --scope S",
            file=sys.stderr,
        )
        return 2
    line, _ = apply(args[0], scope)
    if line:
        print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
