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

"""Merge a pull request into master, with its title and description as the commit message.

  dev/varka_merge_pr.py NUMBER                show the message and the checks, ask, merge
  dev/varka_merge_pr.py NUMBER --dry-run      show them and what would refuse it, change nothing
  dev/varka_merge_pr.py NUMBER --squash       one commit in place of a merge commit
  dev/varka_merge_pr.py NUMBER --allow-red    merge over a failed check, which you have read
  dev/varka_merge_pr.py --self-test           the checks, on made-up pull requests

What Apache Spark's dev/merge_spark_pr.py does for its commit messages, on GitHub's merge call.
The message is the title, the description, and these trailers:

  Closes #<number> from <owner>/<branch>.

  Authored-by: <each author of the pull request's own commits, one line each>
  Generated-by: <the line from the last section of the description>
  Signed-off-by: <who merges>

A commit counts if its subject starts with [VARKA, so that a sync with Apache Spark does not list
Spark's authors, who keep their commits. One made under a placeholder address (example.com) counts
as the account's that opened the pull request. Names and addresses of accounts are those of their
public GitHub profiles.

It refuses a pull request that is closed, a draft, based on a branch other than master, in
conflict, or whose Build is not green, and a message that would make GitHub skip master's run. A
failed Build passes with --allow-red alone, for a failure known to be another's, and only if the
run behind it ended in a failure: a run that never started, or runs again, reads as failed too.

The option matrix is shown and not enforced, and the check run `Matrix verdict`
(dev/varka_merge_check.py --post) refuses nothing here: which scope the diff
needs, by master's own dev/varka_matrix_scope.py, and the last run for this pull request, here or
on its fork, with a warning unless that run is green on this very head. GitHub does not say which
scope a run had, so its number of jobs is shown, and a run with few does not pass for a full one.
VARKA-802 is the row that enforces it. It needs `gh`, logged in, and a clone of the repository.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import time

from varka_merge_check import CHECK_NAME as MATRIX_CHECK

REPO = "vecbricks/varka"
TITLE = re.compile(r"(\[VARKA(-[0-9]+)?\])+ \S")
AI_SECTION = "### Was this patch authored or co-authored using generative AI tooling?"
GENERATED = re.compile(r"^Generated-by: \S.*$", re.MULTILINE)
PLACEHOLDER = re.compile(r"@(.*\.)?example\.(com|org|net)$", re.IGNORECASE)
# What makes GitHub skip the runs of a push, anywhere in the message.
SKIPS_CI = re.compile(
    r"\[(skip ci|ci skip|no ci|skip actions|actions skip)\]|^skip-checks: *true",
    re.IGNORECASE | re.MULTILINE,
)
MATRIX = "actions/workflows/varka-option-matrix.yml/runs?per_page=100"
MASTER = "actions/workflows/varka-master.yml/runs?branch=master&per_page=20"
GREEN = ("success", "skipped", "neutral")
# A full matrix run has about 47 jobs, and one of the changed suites about 10.
FULL_JOBS = 30


class Refused(Exception):
    pass


def run(args, stdin=None, cwd=None):
    """The output of a command. A failure is an exception that says why."""
    try:
        done = subprocess.run(
            args, input=stdin, capture_output=True, text=True, timeout=120, check=False, cwd=cwd
        )
    except subprocess.TimeoutExpired as e:
        raise Refused("no answer in 120 seconds: " + " ".join(args[:4])) from e
    if done.returncode != 0:
        raise Refused(done.stderr.strip() or done.stdout.strip() or "failed: " + " ".join(args))
    return done.stdout


def api(path, method="GET", payload=None):
    """One call of GitHub's API. A list is its first page, of 100 at most."""
    whole = path.startswith(("user", "repos/"))
    args = ["gh", "api", path if whole else f"repos/{REPO}/{path}"]
    if method == "GET":
        return json.loads(run(args))
    return json.loads(run(args + ["--method", method, "--input", "-"], json.dumps(payload)))


def pages(path):
    """Every page of a list."""
    return json.loads(run(["gh", "api", f"repos/{REPO}/{path}", "--paginate", "--slurp"]))


def quiet(text):
    """A name after an @ in a commit message would notify its owner; an address stays whole."""
    return re.sub(r"(?<!\w)@+(?=\w)", "", text)


def description(body):
    """The description as it goes into the commit, and its Generated-by lines."""
    body = re.sub(r"<!--.*?-->", "", (body or "").replace("\r\n", "\n"), flags=re.DOTALL)
    body = quiet(body)
    text, heading, last = body.partition(AI_SECTION)
    generated = GENERATED.findall(last)
    last = GENERATED.sub("", last).strip()
    # The lines move to the trailers; the section stays only if it says something else.
    if last and (generated or last.rstrip(".").lower() != "no"):
        text += heading + "\n\n" + last
    return re.sub(r"\n{3,}", "\n\n", text).strip(), list(dict.fromkeys(generated))


def person(user):
    """An account by its public profile, or by GitHub's own address when that shows none."""
    email = user["email"] or f"{user['id']}+{user['login']}@users.noreply.github.com"
    return f"{user['name'] or user['login']} <{email}>"


def authors(commits, opener):
    """Who wrote the pull request's own commits, in order; who opened it, if none is seen."""
    people = {}
    for c in commits:
        if len(c["parents"]) > 1 or not c["commit"]["message"].startswith("[VARKA"):
            continue
        a = c["commit"]["author"]
        who = f"{a['name']} <{a['email']}>"
        if PLACEHOLDER.search(a["email"]):
            who = opener
        people.setdefault(who.rpartition(" <")[2].lower(), who)
    return list(people.values()) or [opener]


def signer(people, me):
    """Who merges. An author keeps the address of the commits, not a second one."""
    name = me.rpartition(" <")[0]
    return next((p for p in people if p.rpartition(" <")[0] == name), me)


def message(pr, commits, opener, me):
    """The title and the body of the commit."""
    text, generated = description(pr["body"])
    people = authors(commits, opener)
    trailers = [f"Authored-by: {p}" for p in people] + generated
    trailers.append("Signed-off-by: " + signer(people, me))
    closes = f"Closes #{pr['number']} from {pr['head']['label'].replace(':', '/', 1)}."
    return quiet(pr["title"]), "\n\n".join(p for p in (text, closes, "\n".join(trailers)) if p)


def refusals(pr, checks, allow_red=False):
    """Why the pull request may not merge now; empty if it may.

    `allow_red` says that the run behind the Build is known to have ended in a failure.
    """
    if pr["merged"] or pr["state"] != "open":
        return ["it is " + ("merged" if pr["merged"] else "closed")]
    why = []
    if pr["draft"]:
        why.append("it is a draft")
    if not TITLE.match(pr["title"]):
        why.append("the title must start with [VARKA-<row>] or [VARKA]")
    text = description(pr["body"])[0]
    if not text:
        why.append("the description is empty")
    skip = SKIPS_CI.search(pr["title"] + "\n" + text)
    if skip:
        why.append(f"GitHub would skip master's run for {skip.group()!r} in the description")
    if pr["base"]["ref"] != "master":
        why.append(f"its base is {pr['base']['ref']}, not master")
    # A check that was run again is listed once, by its last run.
    last = {c["name"]: c for c in sorted(checks, key=lambda c: c["id"])}
    if "Build" not in last:
        why.append("it has no Build")
    red = False
    for name, c in sorted(last.items()):
        if name == MATRIX_CHECK:
            # Not required, and GitHub calls the state unstable while it is not green.
            red = red or c["status"] != "completed" or c["conclusion"] not in GREEN
            continue
        if c["status"] != "completed":
            why.append(f"the check {name} is {c['status']}")
        elif c["conclusion"] not in (("success",) if name == "Build" else GREEN):
            red = True
            if not (allow_red and name == "Build" and c["conclusion"] == "failure"):
                why.append(f"the check {name} is {c['conclusion']}")
    state = pr["mergeable_state"]
    if state != "clean" and not (state == "unstable" and red) and not why:
        why.append(
            {
                "dirty": "it is in conflict with master",
                "blocked": "a check or a review that master requires is missing",
                "unknown": "GitHub has not worked out whether it merges; run this again",
            }.get(state, f"GitHub calls its state {state}")
        )
    return why


def really_failed(checks):
    """Whether the run on the fork that the Build check stands for ended in a failure."""
    builds = sorted((c for c in checks if c["name"] == "Build"), key=lambda c: c["id"])
    try:
        at = json.loads(builds[-1]["output"]["text"])
        path = f"repos/{at['owner']}/{at['repo']}/actions/runs/{int(at['run_id'])}"
    except (IndexError, KeyError, TypeError, ValueError) as e:
        raise Refused(
            "the Build check does not name its run, so --allow-red cannot judge it"
        ) from e
    build = api(path)
    return build["status"] == "completed" and build["conclusion"] == "failure"


def matrix_runs(pr):
    """The matrix runs for a pull request, as (head, run), the newest first."""
    title = re.compile(rf"Varka option matrix of #{pr['number']} at ([0-9a-f]+)")
    here = api(MATRIX)["workflow_runs"]
    runs = [(m.group(1), r) for r in here if (m := title.match(r["display_title"]))]
    fork = (pr["head"]["repo"] or {}).get("full_name")
    if fork and fork != REPO:
        # A run on the fork is of the branch it was started on, and its title names nothing.
        sha = pr["head"]["sha"]
        there = api(f"repos/{fork}/{MATRIX}&head_sha={sha}")["workflow_runs"]
        runs += [(sha, r) for r in there]
    return sorted(runs, key=lambda r: r[1]["created_at"], reverse=True)


def matrix(sha, scope, runs, jobs_of):
    """What to say of the option matrix, and whether it is a warning."""
    if scope == "none":
        return "Option matrix: this diff needs none.", False
    needs = f"Option matrix: this diff needs one of scope {scope}"
    if not runs:
        return f"{needs}, and no recent run is for this pull request.", True
    # A cancelled run says nothing, so the one before it still counts.
    told = [(at, r) for at, r in runs if at == sha and r["conclusion"] != "cancelled"]
    at, last = (told or runs)[0]
    where = "this head" if at == sha else f"an older head, {at[:11]}"
    said = last["conclusion"] or last["status"]
    text = f"{needs}; the last is {said} on {where}: {last['html_url']}"
    if at != sha or said != "success":
        return text, True
    jobs = jobs_of(last)
    if scope == "full" and jobs < FULL_JOBS:
        return f"{text}. It has {jobs} jobs, too few for a full run.", True
    return f"{text} ({jobs} jobs)", False


def jobs_of(r):
    return api(r["jobs_url"].partition("api.github.com/")[2] + "?per_page=1")["total_count"]


def read(number):
    """The pull request, once GitHub knows whether it merges, which it works out when asked."""
    for _ in range(5):
        pr = api(f"pulls/{number}")
        if pr["state"] != "open" or pr["mergeable_state"] != "unknown":
            break
        time.sleep(3)
    return pr


def checks_of(ref):
    return [
        c for page in pages(f"commits/{ref}/check-runs?per_page=100") for c in page["check_runs"]
    ]


def master_state(head, runs):
    """What is wrong with master's own Build, or None. A cancelled run says nothing."""
    told = [r for r in runs if r["head_sha"] == head and r["conclusion"] != "cancelled"]
    if not told:
        return "has no Build that ended on its newest commit"
    last = told[0]
    if last["status"] != "completed":
        return f"is still building its newest commit: {last['html_url']}"
    if last["conclusion"] != "success":
        return f"is red ({last['conclusion']}): {last['html_url']}"
    return None


def yes(question):
    try:
        return input(question + " (y/N) ").strip().lower() == "y"
    except EOFError:
        return False


def local(number, head, master):
    """The scope the diff needs, and the titles on master's own line that the head lacks."""
    here = os.path.dirname(os.path.abspath(__file__))
    git = ["git", "-C", here]
    url = f"https://github.com/{REPO}"
    # Into no ref of the clone: the commits are named by their hashes below.
    run(git + ["fetch", "-q", "--no-write-fetch-head", url, "master", f"refs/pull/{number}/head"])
    base = run(git + ["merge-base", master, head]).strip()
    with tempfile.TemporaryDirectory() as d:
        # Master's rule, not that of this checkout, which may be old or the pull request's own.
        tool = os.path.join(d, "varka_matrix_scope.py")
        with open(tool, "w", encoding="utf-8") as f:
            f.write(run(git + ["show", f"{master}:dev/varka_matrix_scope.py"]))
        root = os.path.dirname(here)
        scope = run([sys.executable, tool, base, head, "--kind"], cwd=root).strip()
    if scope not in ("none", "changed", "full"):
        raise Refused(f"varka_matrix_scope.py answered {scope!r}")
    log = git + ["log", "--first-parent", "--format=%s", f"{head}..{master}"]
    return scope, run(log).splitlines()


def merge(number, squash=False, dry_run=False, allow_red=False):
    pr = read(number)
    head = pr["head"]["sha"]
    commits = [c for page in pages(f"pulls/{number}/commits?per_page=100") for c in page]
    opener = person(api(f"users/{pr['user']['login']}"))
    title, body = message(pr, commits, opener, person(api("user")))
    print(f"{title}\n\n{body}\n")
    checks = checks_of(head)
    why = refusals(pr, checks)
    if why and allow_red and not refusals(pr, checks, True):
        if not really_failed(checks):
            raise Refused(f"#{number} may not merge: the Build's run did not end in a failure")
        print("Warning: the Build failed, and --allow-red passes over it.")
        why = []
    if why:
        raise Refused(f"#{number} may not merge: " + "; ".join(why))
    # The lead's rule: a red master comes before every other merge.
    master = api("commits/master")["sha"]
    wrong = master_state(master, api(MASTER)["workflow_runs"])
    if wrong:
        print("Warning: master " + wrong)
    scope, missing = local(number, head, master)
    said, warn = matrix(head, scope, matrix_runs(pr) if scope != "none" else [], jobs_of)
    print(("Warning. " if warn else "") + said)
    if missing:
        print(f"Warning: the checks ran without {len(missing)} later merge(s) of master:")
        print("\n".join("  " + m for m in missing[:10]))
    method = "squash" if squash else "merge"
    how = "as one squashed commit" if squash else "with a merge commit"
    if dry_run:
        print(f"A dry run: #{number} could merge into master {how}. Nothing was changed.")
        return
    if not yes(f"Merge #{number} at {head[:11]} into master {how}?"):
        raise Refused("nothing was merged")
    # The sha makes GitHub refuse if something was pushed since the checks were read.
    payload = {
        "commit_title": title,
        "commit_message": body,
        "merge_method": method,
        "sha": head,
    }
    unknown = f"#{number} may have merged: look at https://github.com/{REPO}/pull/{number}"
    try:
        done = api(f"pulls/{number}/merge", "PUT", payload)
        print(f"Merged as {done['sha'][:11]}: https://github.com/{REPO}/commit/{done['sha']}")
    except KeyboardInterrupt:
        raise Refused("stopped during the merge. " + unknown) from None
    except Refused as e:
        # GitHub's own refusal is an answer. A lost one does not say that nothing happened.
        if re.search(r"HTTP 4(03|04|05|09|22)\b", str(e)):
            raise
        if not merged_later(number):
            raise Refused(f"{e}\n{unknown}") from e
        print(f"Merged, though the call failed: {e}")


def merged_later(number):
    """Whether a merge whose answer was lost shows within half a minute."""
    try:
        for _ in range(6):
            time.sleep(5)
            if api(f"pulls/{number}")["merged"]:
                return True
    except (KeyboardInterrupt, Refused):
        pass
    return False


def self_test():
    import unittest
    from unittest.mock import patch

    def commit(name, email, parents=1, subject="[VARKA-3] Do"):
        author = {"name": name, "email": email}
        return {"parents": [{}] * parents, "commit": {"author": author, "message": subject}}

    def pull(**changes):
        pr = {
            "number": 7,
            "title": "[VARKA-3] Do a thing",
            "body": "### What?\n\nIt.\n\n" + AI_SECTION + "\n\nGenerated-by: Tool (Model 1)\n",
            "state": "open",
            "merged": False,
            "draft": False,
            "user": {"login": "ann"},
            "base": {"ref": "master"},
            "head": {"label": "ann:work", "sha": "a" * 40, "repo": {"full_name": "ann/spark"}},
            "mergeable_state": "clean",
        }
        return {**pr, **changes}

    def check(conclusion="success", status="completed", name="Build", id=1):
        return {"name": name, "status": status, "conclusion": conclusion, "id": id}

    def ran(conclusion="success", status="completed", **more):
        return {"conclusion": conclusion, "status": status, "html_url": "url", **more}

    ann, bob = commit("Ann", "ann@x.org"), commit("Bob", "bob@x.org")
    opener, cy = "Ann <ann@x.org>", "Cy <cy@x.org>"

    class Tests(unittest.TestCase):
        def test_message(self):
            commits = [commit("t", "t@example.com"), commit("Z", "z@x.org", 2)]
            title, body = message(pull(), commits, opener, "Ann <other@y.org>")
            self.assertEqual(title, "[VARKA-3] Do a thing")
            self.assertEqual(
                body,
                "### What?\n\nIt.\n\nCloses #7 from ann/work.\n\n"
                "Authored-by: Ann <ann@x.org>\nGenerated-by: Tool (Model 1)\n"
                "Signed-off-by: Ann <ann@x.org>",
            )
            # git reads the last paragraph as trailers, every line of it.
            parsed = run(["git", "interpret-trailers", "--parse"], f"{title}\n\n{body}\n")
            self.assertEqual(parsed.strip(), body.split("\n\n")[-1])

        def test_two_authors_and_another_merger(self):
            commits = [ann, bob, commit("t", "t@example.com"), ann]
            body = message(pull(), commits, opener, cy)[1]
            self.assertIn("Authored-by: Ann <ann@x.org>\nAuthored-by: Bob <bob@x.org>\n", body)
            self.assertEqual(body.count("Ann"), 1)
            self.assertTrue(body.endswith("\nSigned-off-by: Cy <cy@x.org>"))
            self.assertNotIn("co-authored-by", body.lower())

        def test_a_sync_lists_none_of_sparks_authors(self):
            spark = commit("Eve", "eve@x.org", subject="[SPARK-1][SQL] Do")
            self.assertEqual(authors([spark, ann], cy), [opener])
            self.assertEqual(authors([spark] * 250, cy), [cy])

        def test_title(self):
            title = message(pull(title="[VARKA-3] Drop @Nullable"), [ann], opener, cy)[0]
            self.assertEqual(title, "[VARKA-3] Drop Nullable")
            self.assertEqual(description("see @@ann")[0], "see ann")

        def test_person(self):
            user = {"login": "ann", "id": 5, "name": None, "email": None}
            self.assertEqual(person(user), "ann <5+ann@users.noreply.github.com>")
            self.assertEqual(person({**user, "name": "Ann", "email": "ann@x.org"}), opener)

        def test_description(self):
            self.assertEqual(description("a <!-- b\nc --> d\r\n\r\n\r\n\r\ne"), ("a  d\n\ne", []))
            self.assertEqual(
                description("ask @ann of `@Test`, a@b.org, 1 @ 2")[0],
                "ask ann of `Test`, a@b.org, 1 @ 2",
            )
            self.assertEqual(description("x\n\n" + AI_SECTION + "\n\nNo.")[0], "x")
            said = AI_SECTION + "\n\nThe tests only."
            self.assertEqual(description("x\n\n" + said), ("x\n\n" + said, []))
            self.assertEqual(description(None), ("", []))
            # A line quoted in another section is no trailer.
            self.assertEqual(description("Generated-by: a")[1], [])

        def test_refusals(self):
            self.assertEqual(refusals(pull(), [check(), check("skipped", name="other")]), [])
            self.assertEqual(refusals(pull(title="[VARKA-1][VARKA-2] It"), [check()]), [])
            for why, pr, checks in (
                ("merged", pull(state="closed", merged=True), []),
                ("closed", pull(state="closed"), []),
                ("draft", pull(draft=True), [check()]),
                ("title", pull(title="Do a thing"), [check()]),
                ("empty", pull(body="<!-- say what -->"), [check()]),
                ("skip master", pull(body="It adds [skip CI] to a title"), [check()]),
                ("skip master", pull(body="It.\n\nskip-checks: true"), [check()]),
                ("base is below", pull(base={"ref": "below"}), [check()]),
                ("conflict", pull(mergeable_state="dirty"), [check()]),
                ("requires", pull(mergeable_state="blocked"), [check()]),
                ("run this again", pull(mergeable_state="unknown"), [check()]),
                ("state behind", pull(mergeable_state="behind"), [check()]),
                ("state unstable", pull(mergeable_state="unstable"), [check()]),
                ("no Build", pull(), [check(name="other")]),
                ("Build is failure", pull(), [check("failure")]),
                ("Build is cancelled", pull(), [check("cancelled")]),
                ("Build is skipped", pull(), [check("skipped")]),
                ("Build is neutral", pull(), [check("neutral")]),
                ("Build is in_progress", pull(), [check(None, "in_progress")]),
                ("Build is failure", pull(), [check("failure", id=2), check(id=1)]),
            ):
                with self.subTest(why):
                    found = refusals(pr, checks)
                    self.assertEqual(len(found), 1, found)
                    self.assertIn(why, found[0])
            self.assertEqual(refusals(pull(), [check("failure", id=1), check(id=2)]), [])

        def test_the_matrix_verdict_refuses_nothing(self):
            unstable = pull(mergeable_state="unstable")
            for verdict in (check("failure"), check(None, "in_progress")):
                verdict["name"] = MATRIX_CHECK
                self.assertEqual(refusals(unstable, [check(), verdict]), [])
                self.assertEqual(len(refusals(pull(), [verdict])), 1)  # no Build

        def test_allow_red(self):
            red = pull(mergeable_state="unstable")
            self.assertEqual(refusals(red, [check("failure")], allow_red=True), [])
            other = [check(), check("failure", name="other")]
            for checks in (
                [check("cancelled")],
                [check("skipped")],
                [check(None, "queued")],
                other,
            ):
                self.assertEqual(len(refusals(red, checks, allow_red=True)), 1)
            conflict = pull(mergeable_state="dirty")
            self.assertIn("conflict", refusals(conflict, [check("failure")], True)[0])

        def test_really_failed(self):
            text = json.dumps({"owner": "ann", "repo": "spark", "run_id": 5})
            build = [{**check("failure"), "output": {"text": text}}]
            for run_, failed in (
                (ran("failure"), True),
                (ran("startup_failure"), False),
                (ran(None, "in_progress"), False),
            ):
                asked = []
                with patch.dict(globals(), api=lambda p, r=run_, a=asked: a.append(p) or r):
                    self.assertEqual(really_failed(build), failed)
                self.assertEqual(asked, ["repos/ann/spark/actions/runs/5"])
            with self.assertRaisesRegex(Refused, "does not name its run"):
                really_failed([{**check("failure"), "output": {"text": None}}])

        def test_master_state(self):
            def on(sha, *args):
                return ran(*args, head_sha=sha)

            for runs, said in (
                ([on("new")], None),
                ([on("new", "cancelled"), on("new")], None),
                ([on("new", "failure"), on("old")], "red (failure)"),
                ([on("new", None, "queued"), on("old")], "still building"),
                ([on("new", "cancelled"), on("old")], "no Build"),
                ([], "no Build"),
            ):
                found = master_state("new", runs)
                self.assertTrue(found is None if said is None else said in found, found)

        def test_matrix_runs(self):
            def titled(title, created):
                return ran(display_title=title, created_at=created)

            here = [
                titled("Varka option matrix of #77 at ab", "4"),
                titled("Varka option matrix of #7 at cd", "1"),
            ]
            there = [titled("Varka option matrix", "2")]
            sha = "a" * 40
            answers = {MATRIX: here, f"repos/ann/spark/{MATRIX}&head_sha={sha}": there}
            with patch.dict(globals(), api=lambda p: {"workflow_runs": answers[p]}):
                self.assertEqual(matrix_runs(pull()), [(sha, there[0]), ("cd", here[1])])
                self.assertEqual(
                    matrix_runs(pull(head={**pull()["head"], "repo": None}))[0][0], "cd"
                )

        def test_matrix(self):
            head, old = "a" * 40, "b" * 40
            good, bad, stopped = (head, ran()), (head, ran("failure")), (head, ran("cancelled"))
            for scope, runs, jobs, warn, said in (
                ("none", [], 0, False, "needs none"),
                ("full", [], 0, True, "no recent run"),
                ("full", [good], 47, False, "scope full; the last is success on this head"),
                ("full", [good], 10, True, "10 jobs, too few"),
                ("changed", [good], 10, False, "success on this head"),
                ("full", [(old, ran())], 47, True, "success on an older head, " + old[:11]),
                ("full", [bad, good], 47, True, "failure on this head"),
                ("full", [good, bad], 47, False, "success on this head"),
                ("full", [stopped, good], 47, False, "success on this head"),
                ("full", [stopped, bad, good], 47, True, "failure on this head"),
                ("full", [stopped], 47, True, "cancelled on this head"),
                ("full", [(head, ran(None, "queued")), good], 47, True, "queued on this head"),
                ("full", [(old, ran()), good], 47, False, "success on this head"),
            ):
                with self.subTest(said):
                    text, warned = matrix(head, scope, runs, lambda r, jobs=jobs: jobs)
                    self.assertIn(said, text)
                    self.assertEqual(warned, warn)

        def merged(self, answers, pr=None, lost=None, checks=None, failed=True, **options):
            """What a merge wrote to GitHub, with these answers to its questions."""
            pr, wrote = pr or pull(), []

            def fake_api(path, method="GET", payload=None):
                if method != "GET":
                    wrote.append((method, path, payload))
                    if lost == "stopped":
                        raise KeyboardInterrupt
                    if lost:
                        pr["merged"] = lost == "but merged"
                        raise Refused(lost)
                    return {"sha": "b" * 40}
                if path.startswith("user"):
                    return {"login": "ann", "id": 5, "name": "Ann", "email": "ann@x.org"}
                if path == "commits/master":
                    return {"sha": "c" * 40}
                if path.startswith("actions/") or "/actions/" in path:
                    return {"workflow_runs": []}
                if wrote and lost == "no network":
                    raise Refused("no network")
                return pr

            with (
                patch.dict(
                    globals(),
                    api=fake_api,
                    pages=lambda path: [[ann]],
                    checks_of=lambda ref: checks or [check()],
                    really_failed=lambda checks: failed,
                    local=lambda number, head, master: ("full", ["Another"]),
                ),
                patch("time.sleep"),
                patch("builtins.input", side_effect=answers),
                patch("builtins.print"),
            ):
                try:
                    merge(7, **options)
                except Refused as e:
                    wrote.append(str(e))
            return wrote

        def test_merge(self):
            (put,) = self.merged(["y"])
            self.assertEqual(put[:2], ("PUT", "pulls/7/merge"))
            self.assertEqual(put[2]["merge_method"], "merge")
            self.assertEqual(put[2]["sha"], "a" * 40)
            self.assertEqual(put[2]["commit_title"], "[VARKA-3] Do a thing")
            self.assertIn("Closes #7", put[2]["commit_message"])
            self.assertEqual(self.merged(["y"], squash=True)[0][2]["merge_method"], "squash")

        def test_merge_over_a_red_check(self):
            red = {"pr": pull(mergeable_state="unstable"), "checks": [check("failure")]}
            self.assertIn("Build is failure", self.merged([], **red)[0])
            self.assertEqual(self.merged(["y"], allow_red=True, **red)[0][0], "PUT")
            never_ran = self.merged([], allow_red=True, failed=False, **red)
            self.assertIn("did not end in a failure", never_ran[0])

        def test_nothing_written(self):
            self.assertEqual(self.merged([], dry_run=True), [])
            for answer in ("n", "", "yes please", EOFError):
                self.assertEqual(self.merged([answer]), ["nothing was merged"])
            refused = self.merged([], pr=pull(draft=True))
            self.assertEqual(refused, ["#7 may not merge: it is a draft"])

        def test_lost_answer(self):
            refused = "Head branch was modified (HTTP 409)"
            self.assertEqual(self.merged(["y"], lost=refused)[1:], [refused])
            self.assertEqual(len(self.merged(["y"], lost="but merged")), 1)
            # Nothing says whether it merged, and the message must not say that it did not.
            for lost in ("Bad gateway (HTTP 502)", "no network", "stopped"):
                self.assertIn("#7 may have merged", self.merged(["y"], lost=lost)[-1])

    suite = unittest.defaultTestLoader.loadTestsFromTestCase(Tests)
    return 0 if unittest.TextTestRunner().run(suite).wasSuccessful() else 1


def main():
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("number", type=int, nargs="?")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--squash", action="store_true")
    parser.add_argument("--allow-red", action="store_true")
    parser.add_argument("--self-test", action="store_true")
    args = parser.parse_args()
    if args.self_test:
        return self_test()
    if args.number is None:
        parser.error("name a pull request")
    try:
        merge(args.number, args.squash, args.dry_run, args.allow_red)
    except Refused as e:
        print(f"varka_merge_pr.py: {e}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("\nvarka_merge_pr.py: stopped", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    sys.exit(main())
