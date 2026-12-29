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

"""One option matrix for several pull requests: make their test branch, and compare what landed.

  dev/varka_batch.py build 2547 2550 2551     master and these heads, merged in this order
  dev/varka_batch.py compare BRANCH           after the merges: is master the tested tree?
  dev/varka_batch.py --selftest               both, and the checker's rule for a batch

`build` takes two to four open pull requests, each with a green Build of its head. It merges them
as GitHub does, without this clone's settings and merge drivers, and refuses a conflict: resolve it
on the pull request, since a resolution on the test branch would not land. It refuses a pull
request whose own matrix is red or running, because that decides before a batch's. It makes one
local branch, `varka-batch-<numbers>.<8 hex of its tree>`, checks nothing out, and prints the
branch, its tree and the commands that push it, dispatch its matrix and merge its members. It
writes nothing to GitHub.

dev/varka_merge_check.py accepts a green full matrix of that branch for each member, while the
members are as tested and master gains only them and files no configuration tests. So the branch
must be pushed as it is, and be made again when a member changes.

`compare` exits 0 if master has the tested tree, or differs from it only in files no configuration
tests, and 1 if not. Exit 2 is an error, and 1 from `build` a refusal. It reads GitHub with `gh`.
The rules are in sql/varka/plans/m9/VARKA-802.md 3.7.
"""

import argparse
import contextlib
import datetime
import io
import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

import varka_merge_check as check

ROOT = Path(__file__).resolve().parent.parent
MOST = 4


class Refused(Exception):
    """Why there is no batch."""


def member(api, repo, master, number, rule):
    """The open pull request, or Refused when it cannot be tested in a batch."""
    raw = api.get(f"repos/{check.REPO}/pulls/{number}")
    at = raw["head"]
    fork = (at["repo"] or {}).get("full_name", "")
    if raw["state"] != "open" or raw["draft"] or raw["base"]["ref"] != "master":
        raise Refused(f"#{number} is not an open pull request, ready for review, on master")
    if fork in ("", check.REPO):
        raise Refused(f"#{number} is not from a fork, where the test branch must run")
    pr = check.Pull(number, at["sha"], fork, at["ref"], raw["body"] or "", raw["created_at"])
    build = check.build_of(api, pr, pr.head)
    if build.state != "green":
        raise Refused(f"the Build of #{number} is {build.state}: {build.said}")
    check.fetch(repo, number, master, pr.head)
    need = check.required_scope(repo, master, pr.head, rule)
    runs = check.Runs(api, pr)
    heads = check.carried_heads(repo, master, pr.head, rule) if need != "none" else []
    own = ((h, check.tied_runs(api, pr, h, runs)) for h in heads)
    code, _, seen, url = check.judge_matrix(need, own)
    if code != check.PASS and url:
        raise Refused(f"#{number}'s own matrix decides before a batch's: {seen}")
    return pr


def merged(repo, master, members):
    """The commit that merges the (number, head) pairs into master, one after the other."""
    tip, conflicts = check.stacked(repo, master, members)
    if conflicts:
        raise Refused("a conflict with what is below it: " + check.few(conflicts))
    return tip


def tree_of(repo, commit):
    return check.git(repo, "rev-parse", "--verify", commit + "^{tree}").stdout.strip()


def build(api, repo, numbers):
    if not 2 <= len(numbers) <= MOST or len(set(numbers)) != len(numbers):
        raise Refused(f"name two to {MOST} different pull requests")
    master = api.get(f"repos/{check.REPO}/commits/master")["sha"]
    check.fetch(repo, numbers[0], master, master)
    rule = check.scope_module(repo, master)
    members = [member(api, repo, master, n, rule) for n in numbers]
    forks = {pr.fork for pr in members}
    if len(forks) > 1:
        raise Refused(f"they are from different forks: {', '.join(sorted(forks))}")
    tip = merged(repo, master, [(pr.number, pr.head) for pr in members])
    tree = tree_of(repo, tip)
    branch = f"varka-batch-{'-'.join(map(str, numbers))}.{tree[:8]}"
    # The empty old value: git refuses to move a branch that is there.
    check.git(repo, "update-ref", f"refs/heads/{branch}", tip, "")
    fork = members[0].fork
    print(f"branch {branch}\ncommit {tip}\ntree   {tree}\nmaster {master}")
    for pr in members:
        print(f"#{pr.number} at {pr.head}")
    print(f"""
Push it from a worktree that has it checked out, which the pre-push hook asks for. The push check
is off: its size cap and its rule for generated files are for one pull request, and each passed.
  git worktree add ../{branch} {branch}
  VARKA_PUSH_CHECK=off git -C ../{branch} push fork {branch}
When its Build has made the test classes and the reach record:
  gh workflow run varka-option-matrix.yml -R {fork} --ref {branch} -f scope=full
  gh workflow run varka-matrix-check.yml -R {check.REPO} --ref master
When the matrix is green, merge in this order, with merge commits and nothing between them:""")
    for pr in members:
        print(f"  dev/varka_merge_pr.py {pr.number}")
    print(f"  dev/varka_batch.py compare {branch}")
    return 0


def compare(api, repo, tested):
    master = api.get(f"repos/{check.REPO}/commits/master")["sha"]
    if not check.has_commit(repo, master):
        url = f"https://github.com/{check.REPO}"
        check.git(repo, "fetch", "-q", "--no-write-fetch-head", url, master)
    ours, theirs = tree_of(repo, tested), tree_of(repo, master)
    if ours == theirs:
        print(f"master {master} has the tested tree {ours}")
        return 0
    said = check.git(repo, "diff", "--name-only", "--no-renames", "-z", ours, theirs).stdout
    paths = check.names(said)
    rule = check.scope_module(repo, master)
    untested = check.tests_nothing(rule, repo, master, paths, ours, theirs)
    how = "only in files no configuration tests" if untested else "in what the matrix tests"
    print(f"master {master} differs from the tested tree {ours} {how}:")
    print("\n".join("  " + p for p in paths))
    return 0 if untested else 1


def main(argv, api=None):
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("--repo", default=str(ROOT))
    parser.add_argument("--selftest", action="store_true")
    commands = parser.add_subparsers(dest="command")
    commands.add_parser("build", help="make the test branch").add_argument(
        "numbers", type=int, nargs="+", metavar="NUMBER"
    )
    commands.add_parser("compare", help="compare master with it").add_argument("branch")
    args = parser.parse_args(argv)
    if args.selftest:
        return self_test()
    if not args.command:
        parser.error("say build or compare")
    api = api or check.GitHub(tries=3)
    try:
        if args.command == "build":
            return build(api, args.repo, args.numbers)
        return compare(api, args.repo, args.branch)
    except Refused as e:
        print(f"refused: {e}", file=sys.stderr)
        return 1
    except Exception as e:  # An answer of an unknown shape is an error too.
        print(f"varka_batch.py: error: {type(e).__name__}: {e}", file=sys.stderr)
        return 2


# The self-test. #7 is the pull request being judged, #8 and #9 the others of its batch.

SUITE_D = "sql/core/src/test/scala/DSuite.scala"
MAIN_D, MAIN_E = "sql/core/src/main/scala/D.scala", "sql/core/src/main/scala/E.scala"


class Hub(check.FakeGitHub):
    """The checker's stand-in for GitHub, with more pull requests and a master that moves."""

    def __init__(self, scratch, heads):
        super().__init__(scratch, "code")
        self.head, self.master = heads[7], scratch.master
        self.pulls = {n: self.of(n, head) for n, head in heads.items()}

    def of(self, number, head):
        self.build(head=head)
        said = {**super().pull(number), "state": "open", "merged": False, "draft": False}
        fork = {"full_name": self.fork}
        return {
            **said,
            "base": {"ref": "master"},
            "head": {**said["head"], "sha": head, "repo": fork},
        }

    def get(self, path):
        if path.endswith("/commits/master"):
            return {"sha": self.master}
        return self.pulls[int(path.rsplit("/", 1)[1])]

    def land(self, number, commit):
        """Pull request `number` landed as `commit`."""
        self.master = commit
        self.pulls[number].update(state="closed", merged=True, merge_commit_sha=commit)
        return self


class Tests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.env = dict(os.environ)
        # A hook's GIT_DIR would send the fixture's commits to this repository.
        for key in [k for k in os.environ if k.startswith("GIT_")]:
            del os.environ[key]
        os.environ.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_SYSTEM=os.devnull)
        cls.dir = tempfile.mkdtemp()
        cls.s = s = check.Scratch(cls.dir)
        cls.seven = cls.on("master", {check.MAIN_A: "a2\n"})
        cls.eight = cls.on("master", {MAIN_D: "d\n"})
        cls.nine = cls.on("master", {SUITE_D: "s\n"})
        cls.heads = {7: cls.seven, 8: cls.eight, 9: cls.nine}
        cls.tip = merged(cls.dir, s.master, list(cls.heads.items()))
        cls.first = check.git(cls.dir, "rev-parse", cls.tip + "~2").stdout.strip()

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.dir)
        os.environ.clear()
        os.environ.update(cls.env)

    @classmethod
    def on(cls, base, files):
        """A commit of `files` on top of `base`."""
        cls.s.git("checkout", "-q", "--detach", base)
        return cls.s.commit("on " + base, files)

    @classmethod
    def join(cls, ours, theirs):
        return merged(cls.dir, ours, [(1, theirs)])

    def hub(self, *runs, tip=None, numbers=(7, 8, 9), **run):
        """GitHub with one run of the batch, on its branch."""
        hub, tip = Hub(self.s, self.heads), tip or self.tip
        name = f"varka-batch-{'-'.join(map(str, numbers))}.{tree_of(self.dir, tip)[:8]}"
        return hub.run(head=tip, **{"head_branch": name, **run})

    def expect(self, hub, code, *said, number=7):
        day = datetime.date(2026, 12, 29)
        verdict = check.check(hub, number, self.dir, today=day)
        self.assertEqual(verdict.code, code, verdict.line)
        for part in said:
            self.assertIn(part, verdict.line)
        return verdict

    def test_a_green_batch_passes_each_member_and_is_named(self):
        for number in self.heads:
            verdict = self.expect(self.hub(), check.PASS, number=number)
            self.assertEqual(
                verdict.line,
                f"Varka-Matrix: batch full run/1000 of #7, #8 and #9 at {self.tip}",
            )

    def test_the_batch_is_read_only_when_the_own_runs_do_not_decide(self):
        red = self.hub(conclusion="failure")
        self.expect(red.run(), check.PASS, "Varka-Matrix: green full")
        self.expect(self.hub().run("failure"), check.REFUSE, "red run/1001")
        self.expect(self.hub().run(status="queued"), check.WAIT, "running run/1001")
        self.expect(self.hub().run("cancelled"), check.PASS, "batch full")

    def test_what_the_run_did(self):
        for code, said, run in (
            (check.REFUSE, "red run/1000, a batch of #7", {"conclusion": "failure"}),
            (check.WAIT, "running run/1000, a batch of #7", {"status": "in_progress"}),
            (check.REFUSE, "its scope is changed", {"record": "scope=changed"}),
            (check.REFUSE, "configurations it was given", {"record": "configs=named"}),
            (check.REFUSE, "core list", {"record": "matrix=core"}),
            (check.REFUSE, "without a record", {"record": None}),
            (check.REFUSE, "cancelled", {"conclusion": "cancelled"}),
            (check.REFUSE, "its record is of", {"record": "head=" + self.seven}),
        ):
            with self.subTest(said):
                self.expect(self.hub(**run), code, said)
        # #9 changes a suite alone, so a narrower run is enough for it.
        self.expect(self.hub(record="scope=changed"), check.PASS, "batch changed", number=9)

    def test_the_last_batch_decides(self):
        def two(first, last):
            hub = self.hub(conclusion=first)
            name = hub.matrix[hub.fork][0]["head_branch"]
            return hub.run(last, head=self.tip, head_branch=name, run_started_at=check.DAY2)

        self.expect(two("failure", "success"), check.PASS, "batch full run/1001")
        self.expect(two("success", "failure"), check.REFUSE, "red run/1001")
        # So of two batches, whose tested commits differ.
        turned = tuple(reversed(self.heads))
        other = merged(self.dir, self.s.master, [(n, self.heads[n]) for n in turned])
        for days in ({}, {"run_started_at": check.DAY3}):
            hub = self.hub(run_started_at=check.DAY2)
            name = "varka-batch-9-8-7.aaaaaaaa"
            hub.run("failure", head=other, head_branch=name, **days)
            self.expect(hub, *((check.REFUSE, "of #9, #8 and #7") if days else (check.PASS,)))

    def test_the_name_only_finds_a_batch(self):
        lone = "varka-batch-8-9.aaaaaaaa"
        self.expect(self.hub(head_branch=lone), check.REFUSE, "no covering run")
        self.expect(self.hub(head_branch="work"), check.REFUSE, "no covering run")
        # Named for #7, and #7 is not in it.
        tip = merged(self.dir, self.s.master, [(8, self.eight), (9, self.nine)])
        said = "#7 at " + self.eight[:11]
        self.expect(self.hub(tip=tip, numbers=(7, 9)), check.REFUSE, said)

    def test_a_member_head_that_was_not_tested(self):
        # #7 was pushed again: with code, which needs a run, and with a plan, which does not.
        for code, files in (
            (check.REFUSE, {check.MAIN_A: "a9\n"}),
            (check.PASS, {check.PLAN: "x"}),
        ):
            hub = self.hub()
            hub.pulls[7] = hub.of(7, self.on(self.seven, files))
            self.expect(hub, code)
            # So for another member: what was tested with #7 is not what will land.
            hub = self.hub()
            hub.pulls[8] = hub.of(8, self.on(self.eight, files))
            self.expect(hub, code)
        # Master merged cleanly into it is no change either.
        hub = self.hub()
        hub.pulls[7] = hub.of(7, self.join(self.seven, self.s.master))
        self.expect(hub, check.PASS, "batch full")
        hub = self.hub()
        hub.pulls[8]["state"] = "closed"
        self.expect(hub, check.REFUSE, "#8 was closed without a merge")

    def test_a_change_made_on_the_test_branch(self):
        s, git = self.s, check.git
        one, two = (
            self.on("master", {check.MAIN_B: "1\n"}),
            self.on("master", {check.MAIN_B: "2\n"}),
        )
        heads = {7: one, 8: two}

        def by_hand(files):
            s.git("checkout", "-q", "--detach", one)
            s.git("merge", "-q", "--no-commit", "--no-ff", two, codes=(0, 1))
            return s.commit("resolved", files)

        # A conflict resolved there, by an edit and to one side.
        for text in ("both\n", "1\n"):
            tip = by_hand({check.MAIN_B: text})
            base = self.join(s.master, one)
            tree = tree_of(self.dir, tip)
            tip = git(self.dir, "commit-tree", tree, "-p", base, "-p", two, "-m", "m")
            hub = self.hub(tip=tip.stdout.strip(), numbers=(7, 8))
            hub.pulls = {n: hub.of(n, head) for n, head in heads.items()}
            self.expect(hub, check.REFUSE, "is not git's own merge of #8")
        # A fix in a merge without a conflict, and in a generated file.
        below = check.git(self.dir, "rev-parse", self.tip + "^").stdout.strip()
        for files in ({MAIN_E: "fix\n"}, {check.COVERAGE: "fix\n"}):
            tree = tree_of(self.dir, self.on(self.tip, files))
            tip = git(self.dir, "commit-tree", tree, "-p", below, "-p", self.nine, "-m", "m")
            self.expect(
                self.hub(tip=tip.stdout.strip()), check.REFUSE, "is not git's own merge of #9"
            )
        # A commit of its own on top, or between two merges.
        fixed = self.on(self.tip, {MAIN_E: "fix\n"})
        self.expect(self.hub(tip=fixed), check.REFUSE, "is not the merge of #9")
        between = self.join(self.on(below, {MAIN_E: "fix\n"}), self.nine)
        self.expect(self.hub(tip=between), check.REFUSE, "is not the merge of #8")
        # A merge of something that is no pull request, under the name of one.
        fix = self.on("master", {MAIN_E: "fix\n"})
        tip = merged(self.dir, self.first, [(8, fix), (9, self.nine)])
        self.expect(self.hub(tip=tip), check.REFUSE, "#8 is no longer what was tested")
        tip = merged(self.dir, fix, list(self.heads.items()))
        self.expect(self.hub(tip=tip), check.REFUSE, "which is not on master")

    def landed(self, number=7, base=None, squash=False):
        base = base or self.s.master
        commit = self.join(base, self.heads[number])
        if squash:
            tree = tree_of(self.dir, commit)
            commit = check.git(self.dir, "commit-tree", tree, "-p", base, "-m", "s").stdout.strip()
        return commit

    def test_members_land_one_by_one(self):
        for squash in (False, True):
            with self.subTest(squash=squash):
                one = self.landed(squash=squash)
                hub = self.hub().land(7, one)
                self.expect(hub, check.PASS, "batch full", number=8)
                hub.land(8, self.landed(8, one, squash))
                self.expect(hub, check.PASS, "batch full", number=9)
                # In another order too.
                hub = self.hub().land(9, self.landed(9, squash=squash))
                self.expect(hub, check.PASS, "batch full", number=7)

    def test_what_else_lands_in_between(self):
        one = self.landed()
        for code, files in (
            (check.REFUSE, {MAIN_E: "other\n"}),
            (check.REFUSE, {"sql/core/src/test/scala/OtherSuite.scala": "o\n"}),
            (check.REFUSE, {check.COVERAGE: "other\n"}),
            (check.REFUSE, {check.MAIN_A: "a\n"}),  # #7 was reverted
            (check.PASS, {check.PLAN: "another plan\n"}),
        ):
            other = self.on(one, files)
            squash = self.on(self.landed(squash=True), files)
            for master in (other, self.join(one, other), squash):
                with self.subTest(files=files, master=master):
                    hub = self.hub().land(7, master)
                    said = "batch full" if code == check.PASS else "master has"
                    self.expect(hub, code, said, number=8)
        # Before the first merge as well.
        hub = self.hub()
        hub.master = self.on("master", {MAIN_E: "other\n"})
        self.expect(hub, check.REFUSE, f"master has gained since what it did not test: {MAIN_E}")
        # Master merged into #8 after that does not hide it.
        hub = self.hub().land(7, self.on(one, {MAIN_E: "other\n"}))
        hub.pulls[8] = hub.of(8, self.join(self.eight, hub.master))
        self.expect(hub, check.REFUSE, "master has gained", number=8)

    def test_a_merge_later_than_the_master_read_is_unknown(self):
        hub = self.hub().land(7, self.landed())
        hub.master = self.s.master
        with self.assertRaisesRegex(check.CheckError, "#7 was merged after master was read"):
            self.expect(hub, check.PASS, number=8)

    def test_a_member_that_landed_with_more_than_was_tested(self):
        more = self.on(self.seven, {MAIN_E: "late\n"})
        hub = self.hub()
        hub.pulls[7] = hub.of(7, more)
        hub.land(7, self.join(self.s.master, more))
        self.expect(hub, check.REFUSE, "master has gained", number=8)

    def test_the_clones_merge_driver_decides_nothing(self):
        # The driver of this clone would merge both sides of a generated file.
        s = self.s
        one, two = (self.on("master", {check.COVERAGE: t}) for t in ("1\n", "2\n"))
        s.git("config", "merge.varka-generated.driver", "true")
        try:
            self.assertEqual(check.plain_merge(self.dir, one, two)[1], [check.COVERAGE])
        finally:
            s.git("config", "--unset", "merge.varka-generated.driver")

    def command(self, hub, *args):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            code = main(["--repo", self.dir, *map(str, args)], hub)
        return code, out.getvalue()

    def test_build_and_compare(self):
        hub = Hub(self.s, self.heads)
        before = self.s.git("status", "--porcelain"), self.s.git("rev-parse", "HEAD")
        code, out = self.command(hub, "build", 7, 8, 9)
        self.assertEqual(code, 0, out)
        branch = out.split()[1]
        tree = tree_of(self.dir, self.tip)
        self.assertEqual(branch, "varka-batch-7-8-9." + tree[:8])
        self.assertIn("tree   " + tree, out)
        self.assertIn(f"-R ann/spark --ref {branch} -f scope=full", out)
        after = self.s.git("status", "--porcelain"), self.s.git("rev-parse", "HEAD")
        self.assertEqual((before, hub.sent), (after, []))
        # The checker takes the branch as it was built.
        tip = self.s.git("rev-parse", branch).strip()
        self.expect(hub.run(head=tip, head_branch=branch), check.PASS, "batch full")
        # An existing branch is not moved.
        self.assertEqual(self.command(hub, "build", 7, 8, 9)[0], 2)
        self.assertEqual(self.s.git("rev-parse", branch).strip(), tip)
        one = self.landed()
        code, out = self.command(hub.land(7, one), "compare", branch)
        self.assertEqual(code, 1, out)
        self.assertIn("  " + MAIN_D, out)
        last = self.landed(9, self.landed(8, one))
        code, out = self.command(hub.land(9, last), "compare", branch)
        self.assertEqual((code, "has the tested tree" in out), (0, True), out)
        for code, files in ((0, {check.PLAN: "p\n"}), (1, {MAIN_E: "e\n"})):
            hub.master = self.on(last, files)
            self.assertEqual(self.command(hub, "compare", branch)[0], code, files)

    def test_build_refuses(self):
        def hub(**changes):
            hub = Hub(self.s, self.heads)
            hub.pulls[8].update(changes)
            return hub

        def built(*args, **more):
            hub = Hub(self.s, self.heads)
            hub.builds = [b for b in hub.builds if b["head_sha"] != self.eight]
            return hub.build(*args, head=self.eight, **more) if args or more else hub

        fork = {"head": {**hub().pulls[8]["head"], "repo": {"full_name": "eve/spark"}}}
        clash = Hub(self.s, {7: self.seven, 8: self.on("master", {check.MAIN_A: "no\n"})})
        for said, hub, numbers in (
            ("two to 4", hub(), (7,)),
            ("two to 4", hub(), (7, 7)),
            ("two to 4", hub(), (7, 8, 9, 10, 11)),
            ("#8 is not an open", hub(state="closed"), (7, 8)),
            ("#8 is not an open", hub(draft=True), (7, 8)),
            ("#8 is not an open", hub(base={"ref": "other"}), (7, 8)),
            ("the Build of #8 is none", built(), (7, 8)),
            ("the Build of #8 is running", built(status="queued"), (7, 8)),
            ("the Build of #8 is red", built("failure", failed=["b1"]), (7, 8)),
            ("#8's own matrix", hub().run("failure", head=self.eight), (7, 8)),
            ("#8's own matrix", hub().run(status="queued", head=self.eight), (7, 8)),
            (f"a conflict with what is below it: #8 in {check.MAIN_A}", clash, (7, 8)),
            ("different forks: ann/spark, eve/spark", hub(**fork), (7, 8)),
        ):
            with self.subTest(said, numbers=numbers):
                if "eve/spark" in said:
                    hub.matrix["eve/spark"] = []
                code, out = self.command(hub, "build", *numbers)
                self.assertEqual(code, 1, out)
                self.assertIn(said, out)


def self_test():
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(Tests)
    return 0 if unittest.TextTestRunner().run(suite).wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
