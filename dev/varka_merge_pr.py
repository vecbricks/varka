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

A commit made under a placeholder address (example.com) counts as the account's that opened the
pull request. Names and addresses of accounts are those of their public GitHub profiles.

It refuses a pull request that is closed, a draft, based on a branch other than master, in
conflict, or whose Build is not green, and a message that would make GitHub skip master's run. A
failed Build passes with --allow-red alone, for a failure known to be another's.

The option matrix is no check on GitHub, so it is shown and not enforced: which scope the diff needs
(dev/varka_matrix_scope.py) and the last run for this pull request, with a warning unless that run
is green on this very head. The title does not say which scope a run had. VARKA-802 is the row that
enforces it. It needs `gh`, logged in, and a clone of the repository.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import time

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
GREEN = ("success", "skipped", "neutral")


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
    args = ["gh", "api", path if path.startswith("user") else f"repos/{REPO}/{path}"]
    if method == "GET":
        return json.loads(run(args))
    return json.loads(run(args + ["--method", method, "--input", "-"], json.dumps(payload)))


def description(body):
    """The description as it goes into the commit, and its Generated-by lines."""
    body = re.sub(r"<!--.*?-->", "", (body or "").replace("\r\n", "\n"), flags=re.DOTALL)
    # A name after an @ in a commit message would notify its owner; an address stays whole.
    body = re.sub(r"(?<!\w)@(?=\w)", "", body)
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
    """Who wrote the pull request's commits, in order; merges count only if there is no other."""
    own = [c for c in commits if len(c["parents"]) < 2] or commits
    people = {}
    for c in own:
        a = c["commit"]["author"]
        who = f"{a['name']} <{a['email']}>"
        if PLACEHOLDER.search(a["email"]):
            who = opener
        people.setdefault(who.rpartition(" <")[2].lower(), who)
    return list(people.values())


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
    return pr["title"], "\n\n".join(p for p in (text, closes, "\n".join(trailers)) if p)


def refusals(pr, checks, allow_red=False):
    """Why the pull request may not merge now; empty if it may."""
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
        if c["status"] != "completed":
            why.append(f"the check {name} is {c['status']}")
        elif c["conclusion"] not in GREEN:
            red = True
            if not (allow_red and c["conclusion"] == "failure"):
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


def matrix(number, sha, scope, runs):
    """What to say of the option matrix, and whether it is a warning."""
    if scope == "none":
        return "Option matrix: this diff needs none.", False
    title = re.compile(rf"Varka option matrix of #{number} at ([0-9a-f]+)")
    mine = [(m.group(1), r) for r in runs if (m := title.match(r["display_title"]))]
    needs = f"Option matrix: this diff needs one of scope {scope}"
    if not mine:
        return f"{needs}, and none of the last {len(runs)} runs is for #{number}.", True
    # The newest is first. A green run on this head counts even if a later one was cancelled.
    green = [r for at, r in mine if at == sha and r["conclusion"] == "success"]
    at, last = (sha, green[0]) if green else mine[0]
    where = "this head" if at == sha else f"an older head, {at[:11]}"
    said = last["conclusion"] or last["status"]
    return f"{needs}; the last is {said} on {where}: {last['html_url']}", not green


def read(number):
    """The pull request, once GitHub knows whether it merges, which it works out when asked."""
    for _ in range(5):
        pr = api(f"pulls/{number}")
        if pr["state"] != "open" or pr["mergeable_state"] != "unknown":
            break
        time.sleep(3)
    return pr


def checks_of(ref):
    """Every check of a commit; master's Build alone has more than one page of them."""
    path = f"repos/{REPO}/commits/{ref}/check-runs?per_page=100"
    pages = json.loads(run(["gh", "api", path, "--paginate", "--slurp"]))
    return [c for page in pages for c in page["check_runs"]]


def failed_builds(checks):
    """The failed jobs of master's Build. A benchmark dispatched on master is a check of it too."""
    last = {c["name"]: c for c in sorted(checks, key=lambda c: c["id"])}
    bad = ("failure", "timed_out")
    return sorted(n for n, c in last.items() if n.startswith("Run / ") and c["conclusion"] in bad)


def yes(question):
    try:
        return input(question + " (y/N) ").strip().lower() == "y"
    except EOFError:
        return False


def local(number, head):
    """The scope the diff needs, and the titles on master's own line that the head lacks."""
    here = os.path.dirname(os.path.abspath(__file__))
    git = ["git", "-C", here]
    url = f"https://github.com/{REPO}"
    # Into no ref of the clone: the commits are named by their hashes below.
    run(git + ["fetch", "-q", "--no-write-fetch-head", url, "master", f"refs/pull/{number}/head"])
    master = api("commits/master")["sha"]
    base = run(git + ["merge-base", master, head]).strip()
    tool = os.path.join(here, "varka_matrix_scope.py")
    scope = run([sys.executable, tool, base, head, "--kind"], cwd=os.path.dirname(here)).strip()
    log = git + ["log", "--first-parent", "--format=%s", f"{head}..{master}"]
    return scope, run(log).splitlines()


def merge(number, squash=False, dry_run=False, allow_red=False):
    pr = read(number)
    head = pr["head"]["sha"]
    commits = api(f"pulls/{number}/commits?per_page=100")
    opener = person(api(f"users/{pr['user']['login']}"))
    title, body = message(pr, commits, opener, person(api("user")))
    print(f"{title}\n\n{body}\n")
    why = refusals(pr, checks_of(head), allow_red)
    if why:
        raise Refused(f"#{number} may not merge: " + "; ".join(why))
    if allow_red and pr["mergeable_state"] == "unstable":
        print("Warning: a check of the pull request failed, and --allow-red passes over it.")
    # The lead's rule: a red master comes before every other merge.
    red = failed_builds(checks_of("master"))
    if red:
        print("Warning: master itself is red: " + ", ".join(red))
    scope, missing = local(number, head)
    said, warn = matrix(number, head, scope, api(MATRIX)["workflow_runs"])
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
    except KeyboardInterrupt:
        raise Refused("stopped during the merge. " + unknown) from None
    except Refused as e:
        # An answer that was lost does not say that nothing happened.
        try:
            merged = api(f"pulls/{number}")["merged"]
        except Refused:
            raise Refused(f"{e}\n{unknown}") from e
        if not merged:
            raise
        print(f"Merged, though the call failed: {e}")
    else:
        print(f"Merged as {done['sha'][:7]}: https://github.com/{REPO}/commit/{done['sha']}")


def self_test():
    import unittest
    from unittest.mock import patch

    def commit(name, email, parents=1):
        return {"parents": [{}] * parents, "commit": {"author": {"name": name, "email": email}}}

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
            "head": {"ref": "work", "label": "ann:work", "sha": "a" * 40},
            "mergeable_state": "clean",
        }
        return {**pr, **changes}

    def check(conclusion="success", status="completed", name="Build", id=1):
        return {"name": name, "status": status, "conclusion": conclusion, "id": id}

    def matrix_run(sha, conclusion="success", number=7, status="completed"):
        title = f"Varka option matrix of #{number} at {sha}"
        return {
            "display_title": title,
            "conclusion": conclusion,
            "status": status,
            "html_url": "url-" + sha,
        }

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
                ("Build is in_progress", pull(), [check(None, "in_progress")]),
                ("Build is failure", pull(), [check("failure", id=2), check(id=1)]),
            ):
                with self.subTest(why):
                    found = refusals(pr, checks)
                    self.assertEqual(len(found), 1, found)
                    self.assertIn(why, found[0])
            self.assertEqual(refusals(pull(), [check("failure", id=1), check(id=2)]), [])

        def test_allow_red(self):
            red = pull(mergeable_state="unstable")
            self.assertEqual(refusals(red, [check("failure")], allow_red=True), [])
            for checks in ([check("cancelled")], [check("timed_out")], [check(None, "queued")]):
                self.assertEqual(len(refusals(red, checks, allow_red=True)), 1)
            conflict = pull(mergeable_state="dirty")
            self.assertIn("conflict", refusals(conflict, [check("failure")], True)[0])

        def test_failed_builds(self):
            checks = [
                check("failure", name="Run / a", id=1),
                check(name="Run / a", id=2),
                check("timed_out", name="Run / b"),
                check("cancelled", name="Run / c"),
                check("failure", name="Run benchmarks: X"),
            ]
            self.assertEqual(failed_builds(checks), ["Run / b"])

        def test_matrix(self):
            head, old = "a" * 40, "b" * 40
            for scope, runs, warn, said in (
                ("none", [], False, "needs none"),
                ("full", [], True, "none of the last 0"),
                ("full", [matrix_run(head, number=77)], True, "none of the last 1"),
                ("full", [matrix_run(head)], False, "scope full; the last is success on this head"),
                ("changed", [matrix_run(old)], True, "success on an older head, " + old[:11] + ":"),
                ("full", [matrix_run(head, "failure")], True, "failure on this head"),
                ("full", [matrix_run(head, None, status="queued")], True, "queued on this head"),
                ("full", [matrix_run(head, "cancelled"), matrix_run(head)], False, "success on"),
                ("full", [matrix_run(old), matrix_run(head)], False, "on this head: url-" + head),
            ):
                with self.subTest(said):
                    text, warned = matrix(7, head, scope, runs)
                    self.assertIn(said, text)
                    self.assertEqual(warned, warn)

        def merged(self, answers, pr=None, lost=None, checks=None, **options):
            """What a merge wrote to GitHub, with these answers to its questions."""
            pr, wrote = pr or pull(), []

            def fake_api(path, method="GET", payload=None):
                if method != "GET":
                    wrote.append((method, path, payload))
                    if lost == "stopped":
                        raise KeyboardInterrupt
                    if lost:
                        pr["merged"] = lost == "but merged"
                        raise Refused("no answer")
                    return {"sha": "b" * 40}
                if path.startswith("user"):
                    return {"login": "ann", "id": 5, "name": "Ann", "email": "ann@x.org"}
                if "/commits" in path:
                    return [ann]
                if path == MATRIX:
                    return {"workflow_runs": []}
                if wrote and lost == "unknown":
                    raise Refused("no network")
                return pr

            with (
                patch.dict(
                    globals(),
                    api=fake_api,
                    checks_of=lambda ref: checks or [check()],
                    local=lambda number, head: ("full", ["Another"]),
                ),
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

        def test_nothing_written(self):
            self.assertEqual(self.merged([], dry_run=True), [])
            for answer in ("n", "", "yes please", EOFError):
                self.assertEqual(self.merged([answer]), ["nothing was merged"])
            refused = self.merged([], pr=pull(draft=True))
            self.assertEqual(refused, ["#7 may not merge: it is a draft"])

        def test_lost_answer(self):
            self.assertEqual(self.merged(["y"], lost="and not merged")[1:], ["no answer"])
            self.assertEqual(len(self.merged(["y"], lost="but merged")), 1)
            # Nothing says whether it merged, and the message must not say that it did not.
            for lost in ("unknown", "stopped"):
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
