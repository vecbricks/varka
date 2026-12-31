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

"""Does a pull request have the green option matrix its diff needs, on its head?

  dev/varka_merge_check.py NUMBER                      judge a pull request, change nothing
  dev/varka_merge_check.py NUMBER --allow-unstable     accept a Build that ended with failed jobs
  dev/varka_merge_check.py NUMBER --exceptions FILE    another list of exceptions
  dev/varka_merge_check.py [NUMBER] --post             write the check run `Matrix verdict`
  dev/varka_merge_check.py [NUMBER] --post --dry-run   print what --post would write
  dev/varka_merge_check.py [NUMBER] --post --watch 330 and again while a verdict may change
  dev/varka_merge_check.py --selftest                  the rules, on fixtures

It exits 0 for a pass, 1 for a refusal, 3 to wait and 2 for an error, which never passes. It
prints the head it judged with the scope its diff needs, then the `Varka-Matrix:` line of a
pass, or why not. A pass needs a green Build of the head and, unless that scope is `none`, a green
run of the option matrix whose record covers it, on this head or on an older one that only clean
merges of master and changes no configuration tests lie between, or on a test branch of several
pull requests that dev/varka_batch.py made (3.7 of the plan). A line `Matrix-Exception:` of
the description names a line of master's dev/varka_ops/merge-exceptions.tsv, or the owner's words.
It reads GitHub with `gh` and fetches the commits it lacks into no ref. It writes nothing there,
but with --post, which judges the matrix alone (the Build has its own check) on every open pull
request, or on one's head, and writes a check run on each head: success for a pass, neutral for
an exception (which counts from a member of the repository, or from an author who may write to
it), failure for a refusal, in
progress for a wait, and failure titled `unknown:` when GitHub or git could not be read. A head
that two pull requests share gets the worse of their verdicts. --post exits 0, or 2 if a verdict
is unknown or a write failed, or 3 if one still waits.
The rules are in sql/varka/plans/m9/VARKA-802.md 3.4, 3.6 and 3.7.
"""

import argparse
import collections
import contextlib
import datetime
import importlib.util
import io
import itertools
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import types
import unittest
import unittest.mock
from pathlib import Path

REPO = "vecbricks/varka"
MATRIX = "actions/workflows/varka-option-matrix.yml/runs"
BUILDS = "actions/workflows/build_main.yml/runs"
VERDICT_JOB = "Option matrix: verdict"
RECORD_TITLE = "Option matrix record"
RECORD = re.compile(
    r"head=([0-9a-f]{40}) scope=(full|changed|none) matrix=(auto|core|full) configs=(all|named)"
)
RED = ("failure", "timed_out", "startup_failure")
QUIET = ("neutral", "skipped", "stale", "action_required")
EXCEPTIONS = "dev/varka_ops/merge-exceptions.tsv"
# The branch of a batch: its pull requests in the order they were merged, and its tree.
BATCH = re.compile(r"varka-batch-(\d+(?:-\d+){1,3})\.[0-9a-f]{8}")
OWNER = re.compile(r"owner -- .*\S.* \((\d{1,2} [A-Z][a-z]+ \d{4})\)")
PASS, REFUSE, ERROR, WAIT = 0, 1, 2, 3
# A branch with more heads than this to walk back over is judged on the first of them.
MAX_HEADS = 100
# The shortest time limit of a job of the matrix but the verdict's, in minutes.
SHORTEST_LIMIT = 10
TIMED_OUT = "exceeded the maximum execution time"
CHECK_NAME = "Matrix verdict"
# Tells this file's check run from a job that some workflow names the same.
EXTERNAL_ID = "varka-matrix-verdict"
# What post_check did when a newer run than its verdict is there.
LEFT = "left to a newer run"
# Seconds between two passes of --watch, and how many passes in a row an unknown verdict is
# tried for when nothing else waits. With ten pull requests open a pass is about 35 requests, so
# six passes an hour keep the loop under a third of the 1000 the workflow's token may make.
INTERVAL = 600
UNKNOWN_PASSES = 3
# Whose description may name an exception for the check run: anyone may open a pull request.
TRUSTED = ("OWNER", "MEMBER", "COLLABORATOR")
# GitHub shows a private membership of the organization to its members alone, so the workflow's
# token reads such an author as an outsider. It can read the author's permission here instead.
WRITERS = ("admin", "write")
# Seconds for one git command, and for all that one pull request asks of git and GitHub.
GIT_SECONDS, PR_SECONDS = 120, 300
# The scope rule runs a `git grep` for each changed benchmark class under src/test.
MAX_BENCH = 50


class CheckError(Exception):
    """An answer that cannot be judged: GitHub, git, or a shape this file does not know."""


class NotFound(CheckError):
    """GitHub answered 404."""


# When the pull request being judged has had its time.
_deadline = None


def seconds_left(most):
    """What a command may take: `most`, or less near the pull request's deadline."""
    if _deadline is None:
        return most
    left = _deadline - time.monotonic()
    if left <= 0:
        raise CheckError(f"the pull request took more than {PR_SECONDS}s")
    return min(most, left)


@contextlib.contextmanager
def time_limit(seconds):
    global _deadline
    before, _deadline = _deadline, time.monotonic() + seconds
    try:
        yield
    finally:
        _deadline = before


def run_limited(*args, **options):
    """`subprocess.run` under the time limits."""
    return subprocess.run(*args, timeout=seconds_left(GIT_SECONDS), **options)


# `fork` is "owner/name" of the head's repository, "" if it is gone.
Pull = collections.namedtuple("Pull", "number head fork ref body created_at")
# `state`: green, red (failed jobs), broken, running or none.
Build = collections.namedtuple("Build", "state failed said", defaults=((), ""))
Record = collections.namedtuple("Record", "head scope matrix configs")
# `state`: running, green, red or none (no evidence, see `why`); `started_at`: the latest attempt.
Run = collections.namedtuple("Run", "url started_at state record why", defaults=(None, ""))
Grant = collections.namedtuple("Grant", "id row granted expires pr words")
# `url`: the run a reader is sent to; `excused`: a pass by an exception, not by a matrix.
Verdict = collections.namedtuple(
    "Verdict", "code line head need url excused", defaults=("", "", "", False)
)


class GitHub:
    """The API. A path starts with `repos/`. A read is tried `tries` times; a write, once."""

    def __init__(self, timeout=120, tries=1, pause=5):
        self.timeout, self.tries, self.pause, self.calls = timeout, tries, pause, 0
        # The finished runs already read: a later attempt has another key.
        self.finished = {}

    def _gh(self, args, stdin=None):
        tries = self.tries if stdin is None else 1
        for attempt in range(1, tries + 1):
            self.calls += 1
            try:
                done = subprocess.run(
                    ["gh", "api", *args],
                    input=stdin,
                    capture_output=True,
                    text=True,
                    timeout=seconds_left(self.timeout),
                    check=False,
                )
                if done.returncode == 0:
                    return json.loads(done.stdout)
                why, cause = done.stderr.strip() or done.stdout.strip(), None
                if "HTTP 404" in why:
                    raise NotFound(f"gh api {args[0]}: {why}")
            except (OSError, subprocess.TimeoutExpired, ValueError) as e:
                why, cause = str(e), e
            if attempt < tries:
                time.sleep(self.pause)
        raise CheckError(f"gh api {args[0]}: {why}") from cause

    def get(self, path):
        return self._gh([path])

    def send(self, method, path, body):
        """A write. The body goes on standard input: a title may hold a description's words."""
        return self._gh([path, "--method", method, "--input", "-"], json.dumps(body))

    def items(self, path, key=None):
        """Every item of a list over all its pages: of the lists themselves, or of their `key`."""
        pages = self._gh([path, "--paginate", "--slurp"])
        self.calls += max(len(pages) - 1, 0)
        items = [item for page in pages for item in (page[key] if key else page)]
        # A filtered listing stops at 1000 results and says how many there are.
        if key and pages and pages[0]["total_count"] > len(items):
            raise CheckError(f"gh api {path}: not every item was listed, only {len(items)}")
        return items


# What git says of the branch.


def git(repo, *args, codes=(0,), stdin=None, env=None):
    try:
        done = run_limited(
            ["git", "-C", str(repo), *args],
            input=stdin,
            capture_output=True,
            text=True,
            check=False,
            env=env,
        )
    except subprocess.TimeoutExpired as e:
        raise CheckError(f"git {' '.join(args[:3])}: {e}") from e
    if done.returncode not in codes:
        raise CheckError(f"git {' '.join(args[:3])}: {done.stderr.strip()}")
    return done


def on_master(repo, commit, master):
    return git(repo, "merge-base", "--is-ancestor", commit, master, codes=(0, 1)).returncode == 0


def has_commit(repo, sha):
    return git(repo, "cat-file", "-e", sha + "^{commit}", codes=(0, 1, 128)).returncode == 0


def fetch(repo, number, master, head):
    """The commits of the pull request and of master, into no ref of the clone."""
    if not (has_commit(repo, master) and has_commit(repo, head)):
        url = f"https://github.com/{REPO}"
        ref = f"refs/pull/{number}/head"
        git(repo, "fetch", "-q", "--no-write-fetch-head", url, master, ref)
    if not has_commit(repo, head):
        raise CheckError(f"the head {head} is not on {REPO}; was the branch pushed again?")


def plain_merge(repo, ours, theirs):
    """(tree, paths in conflict) of a merge made as GitHub makes it: without this clone's settings,
    attributes and merge drivers, so in an empty repository that borrows its objects."""
    objects = git(repo, "rev-parse", "--path-format=absolute", "--git-path", "objects").stdout
    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    env.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_SYSTEM=os.devnull)
    with tempfile.TemporaryDirectory() as d:
        git(d, "init", "-q", "--bare", env=env)
        env["GIT_OBJECT_DIRECTORY"] = objects.rstrip("\n")
        args = ("merge-tree", "--write-tree", "--name-only", "--no-messages", "-z", ours, theirs)
        done = git(d, *args, codes=(0, 1), env=env)
    tree, *conflicts = names(done.stdout)
    if done.returncode and not conflicts:
        raise CheckError(f"git merge-tree {ours} {theirs}: a conflict in no file")
    return tree, conflicts


def stacked(repo, base, members):
    """(commit, paths in conflict) of the (number, head) pairs merged into `base` one by one, up
    to the first that conflicts."""
    who = ("-c", "user.name=varka", "-c", "user.email=varka@example.com")
    for number, head in members:
        tree, conflicts = plain_merge(repo, base, head)
        if conflicts:
            return base, [f"#{number} in {path}" for path in conflicts]
        said = f"Merge #{number} at {head} into a batch"
        args = ("commit-tree", tree, "-p", base, "-p", head, "-m", said)
        base = git(repo, *who, *args).stdout.strip()
    return base, []


def scope_module(repo, master):
    """Master's dev/varka_matrix_scope.py: the rule, not that of this checkout or the branch."""
    source = git(repo, "show", f"{master}:dev/varka_matrix_scope.py").stdout
    with tempfile.TemporaryDirectory() as d:
        path = Path(d, "varka_matrix_scope.py")
        path.write_text(source, encoding="utf-8")
        spec = importlib.util.spec_from_file_location("varka_matrix_scope_of_master", path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
    # Its git commands take the pull request's names, and run under the same limits as ours.
    module.subprocess = types.SimpleNamespace(run=run_limited)
    return module


def bench_users(rule, repo, base, head, paths):
    """The rule's `bench_users`, which hands a changed file's name to `git grep` as its pattern:
    one that starts with a dash would be read as an option, and `-O` runs a command. None for
    more benchmark classes than it is asked about."""
    odd = [p for p in paths if p.rpartition("/")[2].startswith("-")]
    if odd:
        raise CheckError(f"the diff holds a file name that starts with a dash: {odd[0]!r}")
    if sum(bool(rule.BENCH.search(p)) and "/src/test/" in p for p in paths) > MAX_BENCH:
        return None
    return rule.bench_users(base, head, paths, cwd=repo)


def unread_results(rule, repo, head, paths):
    """The rule's `unread_results`; none for a master from before it."""
    search = getattr(rule, "unread_results", None)
    return search(head, paths, cwd=repo) if search else set()


def required_scope(repo, master, head, rule=None):
    """`full`, `changed` or `none`, as the script's `--kind` answers it for the pull request."""
    rule = rule or scope_module(repo, master)
    base = git(repo, "merge-base", master, head).stdout.strip()
    paths = rule.all_paths(base, head, cwd=repo)
    kept = rule.changed_paths(base, head, cwd=repo) if paths is not None else None
    if kept is None:
        return "full"
    used = bench_users(rule, repo, base, head, paths)
    if used is None:
        return "full"
    unread = unread_results(rule, repo, head, paths)
    extra = {"unread": unread} if unread else {}
    return rule.kind(paths, set(paths) - set(kept), used, **extra)


def generated(repo, master, paths):
    """The paths that master's .gitattributes mark as written by a tool."""
    args = ("check-attr", f"--source={master}", "-z", "--stdin", "merge", "linguist-generated")
    out = git(repo, *args, stdin="".join(p + "\0" for p in paths)).stdout.split("\0")
    marked = set()
    for path, attr, value in zip(out[0::3], out[1::3], out[2::3]):
        if (attr, value) == ("merge", "varka-generated") or (
            attr == "linguist-generated" and value in ("set", "true")
        ):
            marked.add(path)
    return marked


def tests_nothing(rule, repo, master, paths, base, head):
    """Whether no configuration could answer differently for the change of `paths`."""
    if not paths:
        return True
    deleted = {
        p for p in paths if git(repo, "cat-file", "-e", f"{head}:{p}", codes=(0, 128)).returncode
    }
    used = bench_users(rule, repo, base, head, paths)
    if used is None:
        return False
    unread = unread_results(rule, repo, head, paths)
    extra = {"unread": unread} if unread else {}
    return rule.kind(paths, deleted, used, **extra) == "none"


def names(text):
    return [p for p in text.split("\0") if p]


def carries(rule, repo, master, head, parents):
    """Whether the step from the first parent to `head` changes nothing a matrix tests."""
    first = parents[0]
    if len(parents) == 1:
        changed = names(git(repo, "diff", "--name-only", "--no-renames", "-z", first, head).stdout)
        return tests_nothing(rule, repo, master, changed, first, head)
    if len(parents) != 2 or not on_master(repo, parents[1], master):
        return False
    # The merge as git makes it, with the merge driver switched off: it would run a script of
    # this checkout, and what it merges is dropped below whatever it answers.
    quiet = ("-c", "merge.varka-generated.driver=false")
    args = ("merge-tree", "--write-tree", "--name-only", "--no-messages", "-z", *parents)
    merged = git(repo, *quiet, *args, codes=(0, 1)).stdout
    tree, conflicts = names(merged)[0], names(merged)[1:]
    differs = names(git(repo, "diff", "--name-only", "--no-renames", "-z", tree, head).stdout)
    # A conflict resolved to the side git kept differs in nothing, and is still a resolution.
    by_hand = sorted(set(differs) | set(conflicts))
    rest = sorted(set(by_hand) - generated(repo, master, by_hand))
    return tests_nothing(rule, repo, master, rest, first, head)


def carried_heads(repo, master, head, rule=None):
    """`head` and the older heads of the branch whose runs stand for it, the newest first."""
    rule = rule or scope_module(repo, master)
    heads = [head]
    while len(heads) < MAX_HEADS:
        parents = git(repo, "rev-list", "--parents", "-n", "1", heads[-1]).stdout.split()[1:]
        if not parents or on_master(repo, parents[0], master):
            break
        if not carries(rule, repo, master, heads[-1], parents):
            break
        heads.append(parents[0])
    return heads


def few(paths):
    return ", ".join(paths[:3]) + (f" and {len(paths) - 3} more" if len(paths) > 3 else "")


def hashes(numbers):
    *first, last = (f"#{n}" for n in numbers)
    return ", ".join(first) + " and " + last


def batch_gap(api, repo, master, pr, carried, rule, tip, numbers):
    """Why a run of `tip`, the branch of a batch of these pull requests, does not stand for `pr`,
    whose heads that stand for each other are `carried`; or None."""
    if not has_commit(repo, tip):
        git(repo, "fetch", "-q", "--no-write-fetch-head", f"https://github.com/{pr.fork}", tip)
    at, tested, landed = tip, [], []
    for number in reversed(numbers):
        parents = git(repo, "rev-list", "--parents", "-n", "1", at).stdout.split()[1:]
        if len(parents) != 2:
            return f"{at[:11]} is not the merge of #{number}"
        tree, conflicts = plain_merge(repo, *parents)
        if conflicts or tree != git(repo, "rev-parse", at + "^{tree}").stdout.strip():
            return f"{at[:11]} is not git's own merge of #{number}"
        tested.append((number, parents[1]))
        at = parents[0]
    if not on_master(repo, at, master):
        return f"it starts at {at[:11]}, which is not on master"
    for number, commit in tested:
        if number == pr.number:
            if commit not in carried:
                return f"it holds #{number} at {commit[:11]}, which does not stand for the head"
            continue
        raw = api.get(f"repos/{REPO}/pulls/{number}")
        head = raw["head"]["sha"]
        if raw["state"] != "open" and not raw["merged"]:
            return f"#{number} was closed without a merge"
        fetch(repo, number, master, head)
        if raw["merged"]:
            merge = raw["merge_commit_sha"]
            if not (has_commit(repo, merge) and on_master(repo, merge, master)):
                raise CheckError(f"#{number} was merged after master was read")
            landed.append((number, commit))
            # What it landed as is read off master below; this says that the commit is its own.
            same = on_master(repo, commit, head)
        else:
            same = commit in carried_heads(repo, master, head, rule)
        if not same:
            return f"#{number} is no longer what was tested, {commit[:11]}"
    # Master should be where the batch starts with the members that landed, and nothing else. A
    # merge of master with the tip would not show a member that was squashed and then reverted.
    due, conflicts = stacked(repo, at, reversed(landed))
    if conflicts:
        return "what landed of it does not merge without the rest: " + few(conflicts)
    gained = names(git(repo, "diff", "--name-only", "--no-renames", "-z", due, master).stdout)
    if not tests_nothing(rule, repo, master, gained, due, master):
        return "master has gained since what it did not test: " + few(gained)
    return None


# What GitHub says of the runs.


def build_of(api, pr, head):
    """The Build of `head` on the branch it was pushed to; the newest run decides."""
    repo = pr.fork or REPO
    listed = api.items(f"repos/{repo}/{BUILDS}?head_sha={head}&per_page=100", "workflow_runs")
    runs = [r for r in listed if r["head_sha"] == head and r["head_branch"] == pr.ref]
    if not runs:
        return Build("none", said="no Build run")
    last = max(runs, key=lambda r: (r["created_at"], r["id"]))
    url = last["html_url"]
    if last["status"] != "completed":
        return Build("running", said=url)
    if last["conclusion"] == "success":
        return Build("green", said=url)
    if last["conclusion"] == "failure":
        jobs = api.items(f"repos/{repo}/actions/runs/{last['id']}/jobs?per_page=50", "jobs")
        failed = tuple(sorted(j["name"] for j in jobs if j["conclusion"] in (*RED, "cancelled")))
        if failed:
            return Build("red", failed, url)
    return Build("broken", said=f"{last['conclusion']}, {url}")


def annotations(api, repo, job):
    check = job["check_run_url"].rsplit("/", 1)[1]
    return api.items(f"repos/{repo}/check-runs/{check}/annotations?per_page=100")


def record_of(api, repo, job):
    """The record of a verdict job, or None."""
    found = [n for n in annotations(api, repo, job) if n["title"] == RECORD_TITLE]
    if not found:
        return None
    match = RECORD.fullmatch(found[0]["message"])
    if len(found) > 1 or not match:
        raise CheckError(f"job {job['check_run_url']}: not one record that this file reads")
    return Record(*match.groups())


def timed_out(api, repo, job):
    """Whether a cancelled job hit its time limit, which only its annotation tells from a cancel
    by hand. Not asked: a job with no runner, whose times span its wait, or one under any limit."""
    if job["conclusion"] != "cancelled" or not job["runner_id"]:
        return False
    begun, ended = (datetime.datetime.fromisoformat(job[k]) for k in ("started_at", "completed_at"))
    long = ended - begun >= datetime.timedelta(minutes=SHORTEST_LIMIT)
    return long and any(TIMED_OUT in n["message"] for n in annotations(api, repo, job))


def red_job(api, repo, jobs):
    """Whether a job ended red in an attempt that no later one passed. The verdict is left out:
    it runs with always() and fails when a stage was cancelled."""
    done = sorted((j for j in jobs if j["conclusion"] == "success"), key=lambda j: j["run_attempt"])
    passed = {**{j["name"]: j["run_attempt"] for j in done}, VERDICT_JOB: float("inf")}
    unpassed = (j for j in jobs if j["run_attempt"] > passed.get(j["name"], 0))
    return any(j["conclusion"] in RED or timed_out(api, repo, j) for j in unpassed)


def read_run(api, repo, raw):
    """A run of the matrix workflow, judged by its latest attempt; a cancelled one also by what
    no attempt passed."""
    url, started = raw["html_url"], raw["run_started_at"]
    conclusion = raw["conclusion"]
    if raw["status"] != "completed":
        return Run(url, started, "running")
    if conclusion in RED:
        return Run(url, started, "red")
    if conclusion in QUIET:
        return Run(url, started, "none", why=f"{conclusion}")
    if conclusion not in ("success", "cancelled"):
        raise CheckError(f"{url}: the conclusion {conclusion!r} is unknown")
    # Pages of 100 answer 502 for a rerun of over about 150 jobs.
    path = f"repos/{repo}/actions/runs/{raw['id']}/jobs?filter=all&per_page=50"
    jobs = api.items(path, "jobs")
    if conclusion == "cancelled":
        return Run(url, started, "red" if red_job(api, repo, jobs) else "none", why="cancelled")
    verdicts = [j for j in jobs if j["name"] == VERDICT_JOB]
    if not verdicts:
        return Run(url, started, "none", why="it has no verdict job")
    verdict = max(verdicts, key=lambda j: (j["run_attempt"], j["id"]))
    if verdict["conclusion"] != "success":
        return Run(url, started, "none", why=f"its verdict is {verdict['conclusion']}")
    record = record_of(api, repo, verdict)
    if record is None:
        return Run(url, started, "none", why="green without a record")
    return Run(url, started, "green", record)


class Runs:
    """The runs of the matrix that belong to a head of the pull request."""

    def __init__(self, api, pr):
        self.api, self.pr, self._here = api, pr, None

    def here(self):
        """The dispatches on vecbricks/varka since the pull request was opened."""
        if self._here is None:
            since = "%3E%3D" + self.pr.created_at
            path = f"repos/{REPO}/{MATRIX}?event=workflow_dispatch&created={since}&per_page=100"
            self._here = self.api.items(path, "workflow_runs")
        return self._here

    def batches(self):
        """[(tested commit, numbers, runs)] of the batches whose name holds the pull request, on
        its fork, the last started first."""
        if self.pr.fork in ("", REPO):
            return []
        since = "%3E%3D" + self.pr.created_at
        path = f"repos/{self.pr.fork}/{MATRIX}?event=workflow_dispatch&created={since}&per_page=100"
        try:
            listed = self.api.items(path, "workflow_runs")
        except NotFound:
            return []  # as in tied_runs
        found = {}
        for raw in sorted(listed, key=lambda r: r["run_started_at"], reverse=True):
            name = BATCH.fullmatch(raw.get("head_branch") or "")
            numbers = tuple(map(int, name.group(1).split("-"))) if name else ()
            if self.pr.number in numbers:
                found.setdefault((raw["head_sha"], numbers), []).append((self.pr.fork, raw))
        return [(*key, read_runs(self.api, tied)) for key, tied in found.items()]


def tied_runs(api, pr, head, runs=None):
    """The runs on `head`, on the pull request's fork and on vecbricks/varka."""
    runs = runs or Runs(api, pr)
    tied = []
    if pr.fork and pr.fork != REPO:
        path = f"repos/{pr.fork}/{MATRIX}?head_sha={head}&event=workflow_dispatch&per_page=100"
        try:
            listed = api.items(path, "workflow_runs")
        except NotFound:
            listed = []  # a fork without the workflow ran no matrix
        tied += [(pr.fork, r) for r in listed if r["head_sha"] == head]
    # A run on vecbricks is dispatched on master, so its title alone names what it tests.
    title = f"Varka option matrix of #{pr.number} at {head}"
    tied += [
        (REPO, r)
        for r in runs.here()
        if r["display_title"] == title and r["head_branch"] == "master"
    ]
    return read_runs(api, tied)


def read_runs(api, tied):
    """The runs of (repository, run as GitHub lists it); a finished one is read once."""
    finished = getattr(api, "finished", {})
    read = []
    for repo, raw in tied:
        key = (repo, raw["id"], raw.get("run_attempt"), raw.get("updated_at"))
        run = finished.get(key) or read_run(api, repo, raw)
        if run.state != "running":
            finished[key] = run
        read.append(run)
    return read


# The judgment.


def shortfall(record, head, need):
    """Why a record does not show that `need` ran on `head`, or None."""
    if record.head != head:
        return f"its record is of {record.head[:11]}"
    if record.matrix == "core":
        return "its matrix is the core list"
    if record.configs != "all":
        return "it ran the configurations it was given alone"
    if record.scope != "full" and not record.scope == need == "changed":
        return f"its scope is {record.scope}, and the diff needs {need}"
    return None


def judge_matrix(need, heads):
    """(code, line of a pass, what was seen, the run to look at) for the runs; `heads` are
    (head, runs), newest first, and are read no further than the answer needs."""
    if need == "none":
        return PASS, "none", "", ""
    short = []
    for i, (head, runs) in enumerate(heads):
        running = [r for r in runs if r.state == "running"]
        if running:
            return WAIT, "", f"running {running[0].url}", running[0].url
        green, red = [], [r for r in runs if r.state == "red"]
        for r in runs:
            if r.state == "green":
                why = shortfall(r.record, head, need)
                if why:
                    short.append(f"{r.url}: {why}")
                else:
                    green.append(r)
            elif r.state == "none":
                short.append(f"{r.url}: {r.why}")
        if green or red:
            last_green = max(green, key=lambda r: r.started_at) if green else None
            last_red = max(red, key=lambda r: r.started_at) if red else None
            if last_red and not (last_green and last_green.started_at > last_red.started_at):
                return REFUSE, "", f"red {last_red.url}", last_red.url
            said = f"{last_green.record.scope} {last_green.url}"
            if i:
                return PASS, f"carried {said} from {head}", "", last_green.url
            return PASS, f"green {said}", "", last_green.url
    return REFUSE, "", "no covering run" + (": " + "; ".join(short) if short else ""), ""


def judge_batches(need, batches, gap):
    """`judge_matrix` for the runs of batches, the newest first. `gap(tip, numbers)` says why a
    batch does not stand for the pull request, or None; it is asked only where the runs decide."""
    short = []
    for tip, numbers, runs in batches:
        code, line, seen, url = judge_matrix(need, [(tip, runs)])
        name = f"of {hashes(numbers)} at {tip}"
        why = gap(tip, numbers) if url else seen
        if why:
            short.append(f"batch {name}: {why}")
        elif code == PASS:
            return code, f"batch {line.partition(' ')[2]} {name}", "", url
        else:
            return code, "", f"{seen}, a batch {name}", url
    return REFUSE, "", "; ".join(short), ""


def judge(need, build, heads, grant=None, allow_unstable=False, batches=None):
    """The verdict. `batches` answers for the batches, if the pull request's own runs do not
    decide, and `grant` returns the exception of the description, if no run passes."""
    if build.state in ("none", "broken") or (build.state == "red" and not allow_unstable):
        said = build.said if build.state != "red" else ", ".join(build.failed) + f"; {build.said}"
        return Verdict(REFUSE, f"the Build of the head is not green: {said}", need=need)
    code, line, seen, url = judge_matrix(need, heads)
    # A run that decides, red or running, is named by its link.
    if code == REFUSE and not url and batches:
        code, line, more, url = batches()
        seen = more if url else "; ".join(filter(None, (seen, more)))
    excused = False
    if code != PASS and grant:
        try:
            given = grant()
        except ValueError as e:
            said = f"the exception does not count: {e}; saw {seen}"
            return Verdict(REFUSE, said, need=need, url=url)
        if given:
            code, excused = PASS, True
            line = f"exception {given.words if given.id == 'owner' else given.id}"
            line += f"; saw {seen}"
    if code == REFUSE:
        return Verdict(REFUSE, f"the diff needs a {need} matrix: saw {seen}", need=need, url=url)
    if code == WAIT:
        return Verdict(WAIT, f"saw {seen}", need=need, url=url)
    if build.state == "running":
        return Verdict(WAIT, f"the Build of the head is running: {build.said}", need=need)
    if build.state == "red":
        line += "; unstable: " + ", ".join(build.failed)
    return Verdict(PASS, f"Varka-Matrix: {line}", need=need, url=url, excused=excused)


# The exceptions.


def parse_registry(text):
    """The lines of merge-exceptions.tsv: id row granted expires pr words, tab-separated."""
    grants = []
    for number, line in enumerate(text.split("\n"), 1):
        if not line.strip() or line.startswith("#"):
            continue
        fields = line.split("\t")
        try:
            ident, row, granted, expires, pr, words = fields
            if not (re.fullmatch(r"[a-z0-9][a-z0-9-]*", ident) and ident != "owner"):
                raise ValueError("the id is not words joined by hyphens")
            if not (pr == "any" or pr.isdigit()) or not words.strip():
                raise ValueError("pr is a number or any, and words are not empty")
            days = (datetime.date.fromisoformat(d) for d in (granted, expires))
            grants.append(Grant(ident, int(row), *days, pr, words))
        except ValueError as e:
            raise ValueError(f"line {number} of the registry: {e}") from e
    if len({g.id for g in grants}) != len(grants):
        raise ValueError("an id of the registry is listed twice")
    return grants


def outside_code(body):
    """The description without its comments and fenced blocks."""
    text = re.sub(r"<!--.*?-->", "", (body or "").replace("\r\n", "\n"), flags=re.DOTALL)
    out, fence = [], None
    for line in text.split("\n"):
        mark = re.match(r" {0,3}(`{3,}|~{3,})", line)
        if fence:
            if mark and mark.group(1).startswith(fence):
                fence = None
        elif mark:
            fence = mark.group(1)
        else:
            out.append(line)
    return "\n".join(out)


def parse_exception(body, registry, pr, today):
    """The exception the description names, or None. A bad one raises ValueError."""
    lines = re.findall(r"^Matrix-Exception:(.*)$", outside_code(body), re.MULTILINE)
    if not lines:
        return None
    if len(lines) > 1:
        raise ValueError("the description has two Matrix-Exception lines")
    value = lines[0].strip()
    owner = OWNER.fullmatch(value)
    if owner:
        try:
            day = datetime.datetime.strptime(owner.group(1), "%d %B %Y").date()
        except ValueError as e:
            raise ValueError(f"{owner.group(1)} is not a date") from e
        return Grant("owner", 0, day, day, str(pr), value)
    found = [g for g in registry if g.id == value]
    if not found:
        raise ValueError(f"{value!r} is no exception of master's list, nor the owner form")
    grant = found[0]
    if grant.expires < today:
        raise ValueError(f"{grant.id} expired on {grant.expires}")
    if grant.pr not in ("any", str(pr)):
        raise ValueError(f"{grant.id} is for #{grant.pr}")
    return grant


def read_registry(repo, master, path=None):
    """The list of exceptions: a file, or master's, which may not exist yet."""
    if path:
        return parse_registry(Path(path).read_text(encoding="utf-8"))
    if not git(repo, "ls-tree", master, "--", EXCEPTIONS).stdout:
        return []
    return parse_registry(git(repo, "show", f"{master}:{EXCEPTIONS}").stdout)


def check(
    api,
    number,
    repo,
    exceptions=None,
    allow_unstable=False,
    today=None,
    matrix_only=False,
    raw=None,
    master=None,
):
    """Judge a pull request. It raises CheckError when it cannot. `matrix_only` leaves the Build
    out, and an exception named by someone outside the repository: the check run is shown to
    all. `raw`, the pull request as GitHub lists it, and master's commit spare reading them
    again."""
    with time_limit(PR_SECONDS):
        return _check(
            api, number, repo, exceptions, allow_unstable, today, matrix_only, raw, master
        )


def trusted(api, raw):
    """Whether the author of the pull request `raw` may name an exception: a member as the reader
    sees it, or someone who may write to this repository."""
    if raw.get("author_association") in TRUSTED:
        return True
    login = (raw.get("user") or {}).get("login") or ""
    if not re.fullmatch(r"[A-Za-z0-9_-]+", login):
        return False
    try:
        found = api.get(f"repos/{REPO}/collaborators/{login}/permission")
    except NotFound:  # An author who is no user, as an app without the suffix `[bot]`.
        return False
    return found["permission"] in WRITERS


def run_url(url, fork):
    """`url` if it is a run of this repository or of the head's, else "": it is what the check
    run's Details link opens."""
    repos = "|".join(re.escape(r) for r in (REPO, fork or REPO))
    return url if re.fullmatch(rf"https://github\.com/(?:{repos})/actions/runs/\d+", url) else ""


def _check(api, number, repo, exceptions, allow_unstable, today, matrix_only, raw, master):
    # A shallow clone answers merge-base and the walk of first parents wrongly, not with an error.
    if git(repo, "rev-parse", "--is-shallow-repository").stdout.strip() != "false":
        raise CheckError(f"{repo} is a shallow clone")
    raw = raw or api.get(f"repos/{REPO}/pulls/{number}")
    at, body = raw["head"], raw["body"] or ""
    fork = (at["repo"] or {}).get("full_name", "")
    pr = Pull(number, at["sha"], fork, at["ref"], body, raw["created_at"])
    master = master or api.get(f"repos/{REPO}/commits/master")["sha"]
    fetch(repo, number, master, pr.head)
    rule = scope_module(repo, master)
    need = required_scope(repo, master, pr.head, rule)
    build = Build("green") if matrix_only else build_of(api, pr, pr.head)
    runs = Runs(api, pr)
    carried = carried_heads(repo, master, pr.head, rule) if need != "none" else []
    heads = ((h, tied_runs(api, pr, h, runs)) for h in carried)

    def batches():
        def gap(tip, numbers):
            return batch_gap(api, repo, master, pr, carried, rule, tip, numbers)

        return judge_batches(need, runs.batches(), gap)

    day = today or datetime.datetime.now(datetime.timezone.utc).date()

    def grant():
        given = parse_exception(pr.body, read_registry(repo, master, exceptions), number, day)
        if given and matrix_only and not trusted(api, raw):
            raise ValueError("its author is not a member of the repository and may not write to it")
        return given

    verdict = judge(need, build, heads, grant, allow_unstable, batches)
    return verdict._replace(head=pr.head, url=run_url(verdict.url, pr.fork))


# The check run.


def clip(text, most):
    return text if len(text) <= most else text[: most - 3] + "..."


def code_span(text):
    """Markdown that shows `text` as written: it links, mentions and renders nothing."""
    ticks = "`" * (max(map(len, re.findall("`+", text)), default=0) + 1)
    return f"{ticks} {text} {ticks}"


def check_run(verdict, numbers=(), named=None):
    """What the check run says of a verdict, without its name and head. `numbers` are the pull
    requests with this head, and `named` the one whose verdict this is."""
    # No @ reaches GitHub: the line may hold words of the description.
    line = " ".join(verdict.line.split()).replace("@", "")
    conclusion = {PASS: "success", WAIT: None}.get(verdict.code, "failure")
    if verdict.excused:
        # Neither a green matrix nor a refusal.
        conclusion = "neutral"
        line = "exception, not a green matrix: " + line.partition("exception ")[2]
    elif verdict.code == ERROR:
        line = f"unknown: {line}"
    elif verdict.code == WAIT:
        line = f"waiting: {line}"
    if len(numbers) > 1:
        shared = " and ".join(f"#{n}" for n in numbers)
        line = f"{shared} share this head; #{named}: {line}"
    elif named:
        line = f"#{named}: {line}"
    needs = f"; the diff needs a {verdict.need} matrix" if verdict.need else ""
    summary = f"Head {verdict.head}{needs}.\n\n{code_span(clip(line, 60000))}"
    said = {
        "status": "completed" if conclusion else "in_progress",
        "external_id": EXTERNAL_ID,
        "output": {"title": clip(line, 200), "summary": summary},
    }
    if conclusion:
        said["conclusion"] = conclusion
    if verdict.url:
        said["details_url"] = verdict.url
    return said


def post_check(api, head, said, since=None):
    """Make the head's check run say `said`; what was done. GitHub keeps a completed check
    completed, so only one in progress is patched, and any other change is a new check run.

    A dispatch writes beside the watch. Two of them can each add a run, so every older run of
    ours still in progress is ended here, or it would stay so for ever. A run added since
    `since`, when this verdict's reads began, is another writer's newer word: it is left."""
    path = f"repos/{REPO}/commits/{head}/check-runs?check_name={CHECK_NAME.replace(' ', '%20')}"
    listed = api.items(path + "&filter=all&per_page=100", "check_runs")
    ours = [c for c in listed if c["external_id"] == EXTERNAL_ID]
    last = max(ours, key=lambda c: c["id"], default=None)
    for c in ours:
        if c is not last and c["status"] != "completed":
            title = "superseded by a newer verdict"
            end = {"status": "completed", "conclusion": "cancelled"}
            end["output"] = {"title": title, "summary": title}
            api.send("PATCH", f"repos/{REPO}/check-runs/{c['id']}", end)
    if last:
        # Not the summary: a text that GitHub returns otherwise than written would add a check
        # run on every pass.
        was = (last["status"], last["conclusion"], last["output"]["title"])
        if was == (said["status"], said.get("conclusion"), said["output"]["title"]):
            return "unchanged"
        started = last.get("started_at")
        if since and started and datetime.datetime.fromisoformat(started) >= since:
            return LEFT
        if last["status"] != "completed":
            api.send("PATCH", f"repos/{REPO}/check-runs/{last['id']}", said)
            return "updated"
    api.send("POST", f"repos/{REPO}/check-runs", {"name": CHECK_NAME, "head_sha": head, **said})
    return "created"


def printable(text):
    """One line that the runner reads no command from: `##[...]` anywhere and `::...` at its
    start are commands, and the text holds titles and descriptions."""
    return " ".join(str(text).split()).replace("##[", "## [").replace("::", ": :")


def say(text):
    print(printable(text), flush=True)


def open_heads(api, number):
    """{head: the open pull requests with it}, or those of `number`'s head alone."""
    listed = api.items(f"repos/{REPO}/pulls?state=open&per_page=100")
    if number is not None:
        named = next((p for p in listed if p["number"] == number), None)
        named = named or {**api.get(f"repos/{REPO}/pulls/{number}"), "number": number}
        others = (p for p in listed if p["number"] != number)
        listed = [named] + [p for p in others if p["head"]["sha"] == named["head"]["sha"]]
    heads = {}
    for p in listed:
        heads.setdefault(p["head"]["sha"], []).append(p)
    return heads


def severity(judged):
    """A check run is of a commit, so of two pull requests with one head the worse is said."""
    verdict = judged[1]
    return {PASS: 0, WAIT: 2, REFUSE: 3, ERROR: 4}[verdict.code], verdict.excused


def post_pass(api, number, repo, exceptions=None, dry_run=False):
    """Judge every head of an open pull request, or `number`'s, and write one check run for each.
    The heads whose verdict waits and those unknown or not written, or None if the pull requests
    cannot be listed."""
    try:
        heads = open_heads(api, number)
    except Exception as e:
        say(f"the pull requests cannot be read: {type(e).__name__}: {e}")
        return None
    waiting, unknown = set(), set()
    master = None
    for head, pulls in heads.items():
        judged = []
        # To the second, as GitHub stamps a run.
        since = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0)
        for raw in pulls:
            n = raw["number"]
            try:
                master = master or api.get(f"repos/{REPO}/commits/master")["sha"]
                verdict = check(api, n, repo, exceptions, matrix_only=True, raw=raw, master=master)
            except Exception as e:  # An answer that cannot be judged is said so, on this head.
                verdict = Verdict(ERROR, f"{type(e).__name__}: {e}", head)
            judged.append((n, verdict))
        named, verdict = max(judged, key=severity)
        said = check_run(verdict, [n for n, _ in judged], named)
        try:
            done = "dry run" if dry_run else post_check(api, head, said, since)
        except Exception as e:
            done = f"NOT WRITTEN: {type(e).__name__}: {e}"
        # A head left to another writer is judged again.
        if done == LEFT or any(v.code == WAIT for _, v in judged):
            waiting.add(head)
        if any(v.code == ERROR for _, v in judged) or done.startswith("NOT WRITTEN"):
            unknown.add(head)
        state = said.get("conclusion") or said["status"]
        say(f"{head[:11]} {state} ({done}): {said['output']['title']}")
        if dry_run:
            say(json.dumps({"name": CHECK_NAME, "head_sha": head, **said}))
    return waiting, unknown


def watch(one_pass, minutes, clock=time.monotonic, sleep=time.sleep):
    """Pass again while a verdict waits or is unknown: 0, ERROR, or WAIT when the time is up.
    A head that waited is waited for until a pass reads it, however long GitHub fails."""
    end = clock() + minutes * 60
    pending, failures = set(), 0
    while True:
        result = one_pass()
        if result is not None:
            waiting, unknown = result
            pending = waiting | (pending & unknown)
        failed = result is None or bool(result[1])
        failures = failures + 1 if failed else 0
        if not pending and (not failed or failures >= UNKNOWN_PASSES):
            return ERROR if failed else PASS
        if clock() + INTERVAL > end:
            return WAIT if pending else ERROR
        sleep(INTERVAL)


def post(api, args):
    def one_pass():
        before = getattr(api, "calls", 0)
        result = post_pass(api, args.number, args.repo, args.exceptions, args.dry_run)
        say(f"a pass: {getattr(api, 'calls', 0) - before} API requests")
        return result

    if args.watch is not None:
        return watch(one_pass, args.watch)
    result = one_pass()
    if result is None or result[1]:
        return ERROR
    return WAIT if result[0] else PASS


def main(argv, api=None):
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("number", type=int, nargs="?")
    parser.add_argument("--repo", default=str(Path(__file__).resolve().parent.parent))
    parser.add_argument("--exceptions")
    parser.add_argument("--allow-unstable", action="store_true")
    parser.add_argument("--selftest", action="store_true")
    parser.add_argument("--post", action="store_true")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--watch", type=int, metavar="MINUTES")
    args = parser.parse_args(argv)
    if args.selftest:
        return self_test()
    if (args.dry_run or args.watch is not None) and not args.post:
        parser.error("--dry-run and --watch go with --post")
    if args.post:
        if args.allow_unstable:
            parser.error("--post does not judge the Build")
        return post(api or GitHub(timeout=60, tries=3), args)
    if args.number is None:
        parser.error("name a pull request")
    try:
        verdict = check(
            api or GitHub(), args.number, args.repo, args.exceptions, args.allow_unstable
        )
    except Exception as e:  # An unknown shape is an error too, and no error passes.
        print(f"varka_merge_check.py: error: {type(e).__name__}: {e}", file=sys.stderr)
        return ERROR
    print(f"#{args.number} head={verdict.head} need={verdict.need}")
    word = {PASS: "", REFUSE: "refused: ", WAIT: "wait: "}[verdict.code]
    print(word + verdict.line)
    return verdict.code


# The self-test.

# The annotations of the verdict of run 51876266581 on MaxGekk/spark, as GitHub answered.
REAL_HEAD = "51e1bd3cabfa695f8c33b3740c61c542b8143899"
REAL_ANNOTATIONS = [
    {"title": title, "annotation_level": "notice", "message": message}
    for title, message in (
        (RECORD_TITLE, f"head={REAL_HEAD} scope=full matrix=auto configs=all"),
        ("Option matrix green", "the build, every bin, the gate and the report passed"),
    )
]

BIN = "Option matrix: b001"
DAY2, DAY3 = "2026-12-22T00:00:00Z", "2026-12-23T00:00:00Z"
MAIN_A = "sql/core/src/main/scala/A.scala"
MAIN_B = "sql/core/src/main/scala/B.scala"
MAIN_C = "sql/core/src/main/scala/C.scala"
SUITE_FILE = "sql/core/src/test/scala/ASuite.scala"
BENCH_FILE = "sql/core/src/test/scala/ABenchmark.scala"
COVERAGE = "sql/varka/coverage.json"
PLAN = "sql/varka/plans/m9/VARKA-802.md"


class Scratch:
    """A repository with a master and the branches of the cases, each named for what it holds."""

    def __init__(self, root):
        self.root = Path(root)
        here = Path(__file__).resolve().parent
        self.git("init", "-q", "-b", "master")
        config = {"user.name": "t", "user.email": "t@example.com", "core.hooksPath": os.devnull}
        for key, value in config.items():
            self.git("config", key, value)
        files = {MAIN_A: "a\n", MAIN_B: "b\n", MAIN_C: "c\n", COVERAGE: "1\n", PLAN: "plan\n"}
        files["dev/varka_matrix_scope.py"] = (here / "varka_matrix_scope.py").read_text()
        files["sql/varka/.gitattributes"] = (here.parent / "sql/varka/.gitattributes").read_text()
        self.commit("master", files)
        self.heads = {}

        def branch(name, *steps):
            self.git("checkout", "-q", "-B", name, "master")
            for step in steps:
                self.heads[name] = step()

        def code():
            return self.commit("code", {MAIN_A: "a2\n", COVERAGE: "branch\n"})

        branch("code", code)
        branch("plan", lambda: self.commit("plan", {PLAN: "plan 2\n"}))
        branch("suite", lambda: self.commit("suite", {SUITE_FILE: "s\n"}))
        branch("bench", lambda: self.commit("bench", {BENCH_FILE: "s\n"}))
        result = "sql/varka/plans/m98/results/r.txt"
        branch("result", lambda: self.commit("result", {result: "1\n"}))
        branch("docs-after", code, lambda: self.commit("note", {PLAN: "plan 3\n"}))
        branch("coverage-after", code, lambda: self.commit("regen", {COVERAGE: "2\n"}))
        for name in ("merged", "resolved", "edited", "clash"):
            branch(name, code)
        # Master will delete the file this one edits; git keeps the edit, and the merge does.
        branch("kept", lambda: self.commit("code", {MAIN_C: "c2\n"}))
        branch("side", lambda: self.commit("side", {MAIN_B: "side\n"}))
        # Master moves on: code elsewhere, and the generated file the branches also wrote.
        self.git("checkout", "-q", "master")
        self.master_clean = self.commit("later", {MAIN_B: "b2\n"})
        self.git("rm", "-q", MAIN_C)
        self.master = self.commit("later coverage", {COVERAGE: "master\n"})
        self.merge("merged", self.master_clean)
        self.merge("resolved", self.master, {COVERAGE: "both\n"})
        self.merge("kept", self.master)
        self.merge("edited", self.master_clean, {MAIN_A: "a3\n"})
        self.merge("clash", self.master, {COVERAGE: "both\n", MAIN_B: "mine\n"})
        self.git("checkout", "-q", "code")
        self.git("checkout", "-q", "-B", "not-master")
        self.merge("not-master", self.heads["side"])

    def git(self, *args, codes=(0,)):
        return git(self.root, *args, codes=codes).stdout

    def commit(self, message, files):
        for path, text in files.items():
            Path(self.root, path).parent.mkdir(parents=True, exist_ok=True)
            Path(self.root, path).write_text(text, encoding="utf-8")
            self.git("add", "--", path)
        self.git("commit", "-q", "-m", message)
        return self.git("rev-parse", "HEAD").strip()

    def merge(self, name, other, edits=None):
        """Merge `other` into the branch, then write `edits` into the merge commit."""
        self.git("checkout", "-q", name)
        self.git("merge", "--no-commit", "--no-ff", other, codes=(0, 1))
        self.git("add", "-A")  # a modify/delete conflict is left as git resolved it
        self.heads[name] = self.commit(f"merge into {name}", edits or {})


class FakeGitHub:
    """A pull request of a branch of the scratch repository, and the runs that exist."""

    def __init__(self, scratch, branch, body="", fork="ann/spark"):
        self.scratch, self.head, self.fork = scratch, scratch.heads[branch], fork
        self.body, self.asked, self.jobs, self.notes = body, [], {}, {}
        self.matrix = {fork: [], REPO: []}
        self.builds, self.ids = [], itertools.count(1)
        self.checks, self.sent, self.broken = [], [], ()
        # The other open pull requests with this head, and what GitHub says of the author.
        self.others, self.association = [], "MEMBER"
        # What GitHub says the author may do here.
        self.user, self.permission = {"login": "ann"}, "read"
        self.missing = ()
        self.build()

    def build(self, conclusion="success", status="completed", failed=(), head=None):
        ident = 500 + len(self.builds)
        self.builds.append(
            {
                "id": ident,
                "head_sha": head or self.head,
                "head_branch": "work",
                "status": status,
                "conclusion": conclusion if status == "completed" else None,
                "created_at": f"2026-12-20T00:00:{len(self.builds):02d}Z",
                "html_url": f"build/{ident}",
            }
        )
        self.jobs[ident] = [{"name": n, "conclusion": "failure"} for n in failed]
        return self

    def run(self, conclusion="success", head=None, where=None, record="", jobs=(), **raw):
        """A run of the matrix on `head`; `record` is what differs from a full one, `jobs` are
        its jobs beside the verdict, and `raw` what differs in the run as GitHub lists it."""
        head = head or self.head
        where = where or self.fork
        ident = 1000 + sum(len(r) for r in self.matrix.values())
        here = where == REPO
        title = f"Varka option matrix of #7 at {head}" if here else "Varka option matrix"
        done = raw.get("status", "completed") == "completed"
        self.matrix[where].append(
            {
                "id": ident,
                "head_sha": self.scratch.master if here else head,
                "head_branch": "master" if here else "work",
                "display_title": title,
                "status": "completed",
                "conclusion": conclusion if done else None,
                "created_at": "2026-12-21T00:00:00Z",
                "run_started_at": raw.get("created_at", "2026-12-21T00:00:00Z"),
                "html_url": f"run/{ident}",
                **raw,
            }
        )
        verdict = self.job(VERDICT_JOB, "success" if conclusion == "success" else "failure")
        self.jobs[ident] = [verdict] + [self.job(*job) for job in jobs]
        if record is not None:
            fields = {"head": head, "scope": "full", "matrix": "auto", "configs": "all"}
            fields.update(dict(f.split("=") for f in record.split()))
            message = " ".join(f"{k}={v}" for k, v in fields.items())
            self.notes[verdict["id"]] = [{**REAL_ANNOTATIONS[0], "message": message}]
        return self

    def job(self, name, conclusion, attempt=1, minutes=2):
        ident = next(self.ids)
        url = f"https://api.github.com/repos/x/y/check-runs/{ident}"
        said = {"id": ident, "name": name, "conclusion": conclusion, "run_attempt": attempt}
        ended = f"2026-12-21T{minutes // 60:02d}:{minutes % 60:02d}:00Z"
        times = {"started_at": "2026-12-21T00:00:00Z", "completed_at": ended, "runner_id": 1}
        return {**said, **times, "check_run_url": url}

    def send(self, method, path, body):
        # A required check counts neutral as passed, so it says an exception and nothing else.
        if body.get("conclusion") == "neutral":
            assert "exception, not a green matrix" in body["output"]["title"], body
        self.sent.append((method, path, body))
        if method == "POST":
            self.checks.append({"id": 9000 + len(self.checks), "conclusion": None, **body})
        else:
            self.checks[int(path.rsplit("/", 1)[1]) - 9000].update(body)
        return {}

    def get(self, path):
        self.asked.append(path)
        if any(part in path for part in self.broken):
            raise CheckError(f"gh api {path}: HTTP 502")
        if path.endswith("/commits/master"):
            return {"sha": self.scratch.master}
        if path.endswith("/permission"):
            assert path == f"repos/{REPO}/collaborators/{self.user['login']}/permission", path
            if any(part in path for part in self.missing):
                raise NotFound(f"gh api {path}: HTTP 404")
            return {"permission": self.permission}
        return self.pull()

    def pull(self, number=7):
        head = {"sha": self.head, "ref": "work", "repo": {"full_name": self.fork}}
        said = {"head": head, "body": self.body, "created_at": "2026-12-19T00:00:00Z"}
        said.update(number=number, user=self.user, author_association=self.association)
        return said

    def items(self, path, key=None):
        self.asked.append(path)
        if any(part in path for part in self.broken):
            raise CheckError(f"gh api {path}: HTTP 502")
        if any(part in path for part in self.missing):
            raise NotFound(f"gh api {path}: HTTP 404")
        if path.endswith("/pulls?state=open&per_page=100"):
            return [self.pull(n) for n in [7, *self.others]]
        if "/check-runs?check_name=Matrix%20verdict&filter=all" in path:
            return [c for c in self.checks if c["head_sha"] == path.split("/")[-2]]
        repo = path.split("/actions/")[0].split("/check-runs/")[0].partition("repos/")[2]
        if "/annotations" in path:
            return self.notes.get(int(path.split("/")[-2]), [])
        if "/jobs" in path:
            if "per_page=50" not in path:
                raise CheckError("gh api: HTTP 502")
            jobs = self.jobs.get(int(path.split("/runs/")[1].split("/")[0]), [])
            if "filter=all" in path:
                return jobs
            last = sorted(jobs, key=lambda j: j.get("run_attempt", 1))
            return list({j["name"]: j for j in last}.values())
        if BUILDS in path:
            return self.builds
        assert MATRIX in path, path
        return self.matrix[repo]


class Tests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.env = dict(os.environ)
        # A hook's GIT_DIR or GIT_INDEX_FILE would send the fixture's commits to this repository.
        for key in [k for k in os.environ if k.startswith("GIT_")]:
            del os.environ[key]
        os.environ.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_SYSTEM=os.devnull)
        cls.dir = tempfile.mkdtemp()
        cls.scratch = Scratch(cls.dir)

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.dir)
        os.environ.clear()
        os.environ.update(cls.env)

    def hub(self, branch="code", **more):
        return FakeGitHub(self.scratch, branch, **more)

    def judged(self, hub, **options):
        options.setdefault("today", datetime.date(2026, 12, 26))
        return check(hub, 7, self.dir, **options)

    def expect(self, hub, code, said, **options):
        verdict = self.judged(hub, **options)
        self.assertEqual(verdict.code, code, verdict.line)
        self.assertIn(said, verdict.line)
        return verdict

    def test_green(self):
        line = "Varka-Matrix: green full run/1000"
        verdict = self.expect(self.hub().run(), PASS, line)
        self.assertEqual((verdict.head, verdict.need), (self.scratch.heads["code"], "full"))
        self.expect(self.hub().run(where=REPO), PASS, line)
        self.expect(self.hub(fork=REPO).run(where=REPO), PASS, line)
        self.expect(self.hub("suite"), REFUSE, "a changed matrix")
        self.expect(self.hub("suite").run(record="scope=changed"), PASS, "green changed")
        # Done when 3: a plan-only diff passes, and the matrix runs are not listed.
        plan = self.hub("plan")
        self.expect(plan, PASS, "Varka-Matrix: none")
        self.assertFalse([p for p in plan.asked if MATRIX in p])

    def test_done_when_refuses_a_code_diff_without_a_green_run(self):
        head = self.scratch.heads["code"]

        def titled(rest):
            return self.hub().run(where=REPO, display_title=f"Varka option matrix of {rest}")

        for said, hub in (
            ("no covering run", self.hub()),
            ("red run/1000", self.hub().run("failure")),
            ("red run/1000", self.hub().run("timed_out")),
            ("red run/1000", self.hub().run("startup_failure")),
            ("scope is changed", self.hub().run(record="scope=changed")),
            ("configurations it was given", self.hub().run(record="configs=named")),
            ("core list", self.hub().run(record="matrix=core")),
            ("without a record", self.hub().run(record=None)),
            ("neutral", self.hub().run("neutral")),
            ("cancelled", self.hub().run("cancelled")),
            ("record is of", self.hub().run(record="head=" + "f" * 40)),
            ("no covering run", self.hub().run(head="e" * 40, record="head=" + head)),
            ("no covering run", titled(f"#7 at {head[:12]}")),
            ("no covering run", titled(f"#77 at {head}")),
        ):
            with self.subTest(said):
                self.expect(hub, REFUSE, said)

    def test_the_build(self):
        def built(*args, **more):
            hub = self.hub("plan")
            hub.builds.clear()
            return hub.build(*args, **more) if args or more else hub

        self.expect(built(), REFUSE, "no Build run")
        self.expect(built(head="e" * 40), REFUSE, "no Build run")
        self.expect(built("failure", failed=["b1"]), REFUSE, "b1")
        self.expect(built("cancelled"), REFUSE, "cancelled")
        self.expect(built(status="in_progress"), WAIT, "is running")
        red = built("failure", failed=["b2", "b1"])
        self.expect(red, PASS, "Varka-Matrix: none; unstable: b1, b2", allow_unstable=True)
        for hub in (built(), built("cancelled"), built("failure")):
            self.expect(hub, REFUSE, "not green", allow_unstable=True)
        self.expect(built(status="queued"), WAIT, "is running", allow_unstable=True)
        # A run that waits or refuses does so beside a Build that is still going.
        self.expect(self.hub().build(status="queued"), REFUSE, "full matrix")

    def test_states(self):
        def stopped(*jobs):  # a green run, then a cancelled one
            return self.hub().run().run("cancelled", jobs=jobs, run_started_at=DAY2)

        passed = ((BIN, "failure"), (BIN, "success", 2), ("Option matrix: b002", "cancelled", 2))
        # A rerun keeps the day it was created, and is judged by when it started again.
        rerun = self.hub().run("failure", run_started_at=DAY3).run(created_at=DAY2)
        for code, said, hub in (
            (PASS, "green", stopped((BIN, "cancelled"))),
            (REFUSE, "red", stopped((BIN, "failure"))),
            (REFUSE, "red", stopped((BIN, "failure"), (BIN, "cancelled", 2))),
            (PASS, "green", stopped(*passed)),
            (REFUSE, "red", rerun),
            (REFUSE, "red", self.hub().run().run("failure", run_started_at=DAY2)),
            (PASS, "green", self.hub().run("failure").run(run_started_at=DAY2)),
            (WAIT, "running", self.hub().run().run(status="in_progress", run_started_at=DAY2)),
            (WAIT, "running", self.hub().run(status="queued", where=REPO)),
        ):
            with self.subTest(said):
                self.expect(hub, code, said)

    def test_a_cancelled_job_at_its_limit_is_red(self):
        cut = f"The job has {TIMED_OUT} of 1h30m0s"
        for code, ran, runner, message in (
            (REFUSE, 90, 1, cut),
            (PASS, 90, 1, "The operation was canceled."),
            (PASS, 2, 1, cut),
            (PASS, 90, 0, cut),  # queued until the cancel
        ):
            bins = [(BIN, "cancelled", 1, ran)]
            hub = self.hub().run().run("cancelled", jobs=bins, run_started_at=DAY2)
            job = hub.jobs[1001][1]
            job["runner_id"] = runner
            hub.notes[job["id"]] = [{"title": "", "message": message}]
            self.expect(hub, code, "red" if code == REFUSE else "green")
            # A job that ran less than any limit, or not at all, costs no request.
            asked = any(f"check-runs/{job['id']}/" in p for p in hub.asked)
            self.assertEqual(asked, ran >= SHORTEST_LIMIT and runner > 0)

    def test_a_rerun_is_judged_by_its_latest_attempt(self):
        hub = self.hub().run()
        verdict = hub.jobs[1000][0]
        again = hub.job(VERDICT_JOB, "success", attempt=2)
        verdict["conclusion"] = "failure"
        hub.jobs[1000].append(again)
        hub.notes[again["id"]] = hub.notes[verdict["id"]]
        self.expect(hub, PASS, "green full")
        # The latest verdict's record decides, not an earlier attempt's.
        del hub.notes[again["id"]]
        self.expect(hub, REFUSE, "without a record")

    def test_a_real_record(self):
        api = FakeGitHub(self.scratch, "code")
        api.notes[160408321777] = REAL_ANNOTATIONS
        job = {"check_run_url": "https://api.github.com/repos/x/y/check-runs/160408321777"}
        self.assertEqual(record_of(api, "ann/spark", job), Record(REAL_HEAD, "full", "auto", "all"))
        api.notes[160408321777] = [{**REAL_ANNOTATIONS[0], "message": "scope=full"}]
        with self.assertRaises(CheckError):
            record_of(api, "ann/spark", job)

    def test_carry(self):
        def old(branch, **run):
            hub = self.hub(branch)
            base = self.scratch.git("rev-parse", self.scratch.heads[branch] + "^").strip()
            return hub.run(head=base, **run), base

        for branch in ("merged", "resolved", "docs-after"):
            with self.subTest(branch):
                hub, base = old(branch)
                self.expect(hub, PASS, f"Varka-Matrix: carried full run/1000 from {base}")
        for branch in ("edited", "clash", "kept", "not-master", "coverage-after"):
            with self.subTest(branch):
                self.expect(old(branch)[0], REFUSE, "no covering run")
        # A narrower run on the head does not hide an older green; a red one there does.
        for code, said, run in (
            (PASS, "carried", {"record": "configs=named"}),
            (REFUSE, "red", {"conclusion": "failure"}),
            (WAIT, "running", {"status": "queued"}),
        ):
            hub, _ = old("merged")
            self.expect(hub.run(run_started_at=DAY2, **run), code, said)
        self.expect(old("merged", status="queued")[0], WAIT, "running")
        self.expect(old("merged", conclusion="failure")[0], REFUSE, "red")

    def test_done_when_an_exception_passes_and_is_logged(self):
        registry = Path(self.dir, "exceptions.tsv")
        registry.write_text(
            "# id row granted expires pr words\n"
            "pre-record\t802\t2026-12-25\t2026-12-31\tany\tno record yet\n"
            "old\t802\t2026-12-01\t2026-12-02\tany\tgone\n"
            "other\t802\t2026-12-25\t2026-12-31\t99\tfor one\n"
        )

        def named(body, **more):
            return self.hub(body="Why.\n\n" + body + "\n", **more)

        said = {"exceptions": str(registry)}
        passed = "Varka-Matrix: exception pre-record; saw red run/1000"
        self.expect(named("Matrix-Exception: pre-record").run("failure"), PASS, passed, **said)
        for seen, hub in (
            ("saw no covering run", named("Matrix-Exception: pre-record")),
            ("saw running run/1000", named("Matrix-Exception: pre-record").run(status="queued")),
        ):
            self.expect(hub, PASS, seen, **said)
        owner = "owner -- merge it, the bin is known (26 December 2026)"
        self.expect(named("Matrix-Exception: " + owner), PASS, f"exception {owner}; saw", **said)
        for why, body in (
            ("expired", "Matrix-Exception: old"),
            ("no exception of", "Matrix-Exception: made-up"),
            ("for #99", "Matrix-Exception: other"),
            ("two Matrix-Exception", "Matrix-Exception: pre-record\nMatrix-Exception: old"),
            ("no exception of", "Matrix-Exception: owner -- no date"),
            ("is not a date", "Matrix-Exception: owner -- yes (40 December 2026)"),
        ):
            with self.subTest(why):
                self.expect(named(body), REFUSE, why, **said)
        for body in (
            "```\nMatrix-Exception: pre-record\n```",
            "<!-- say\nMatrix-Exception: pre-record -->",
            "Write `Matrix-Exception: pre-record`.",
            "    Matrix-Exception: pre-record",
        ):
            self.expect(named(body), REFUSE, "no covering run", **said)
        # An exception is read only when the runs do not pass, and master has no list yet.
        self.expect(named("Matrix-Exception: old").run(), PASS, "green", **said)
        self.expect(named("Matrix-Exception: pre-record"), REFUSE, "no exception of")
        for bad in (
            "a\trow",
            "x\t802\t2026-12-25\tsoon\tany\tw",
            "A b\t1\t2026-01-01\t2026-01-01\tany\tw",
        ):
            with self.assertRaisesRegex(ValueError, "line 1"):
                parse_registry(bad)

    def test_exit_codes(self):
        class Broken(FakeGitHub):
            def items(self, path, key=None):
                raise CheckError("gh api: HTTP 500")

        def exits(hub):
            out = io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                return main(["7", "--repo", self.dir], hub), out.getvalue()

        code, out = exits(self.hub().run())
        self.assertEqual(code, PASS, out)
        self.assertIn(f"#7 head={self.scratch.heads['code']} need=full", out)
        for code, hub in (
            (REFUSE, self.hub()),
            (WAIT, self.hub().run(status="queued")),
            (ERROR, Broken(self.scratch, "code")),
            (ERROR, self.hub().run("surprise")),
        ):
            got, out = exits(hub)
            self.assertEqual(got, code, out)

    def posted(self, hub, **options):
        """One pass of --post over the open pull requests: what it counted, and said."""
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            counts = post_pass(hub, None, self.dir, **options)
        return counts, out.getvalue()

    def test_the_check_run_of_each_state(self):
        for hub, status, conclusion, title in (
            (self.hub().run(), "completed", "success", "Varka-Matrix: green full run/1000"),
            (self.hub("plan"), "completed", "success", "Varka-Matrix: none"),
            (self.hub(), "completed", "failure", "the diff needs a full matrix: saw no covering"),
            (self.hub().run("failure"), "completed", "failure", "saw red run/1000"),
            (self.hub().run(record="scope=changed"), "completed", "failure", "scope is changed"),
            (self.hub().run(status="queued"), "in_progress", None, "waiting: saw running run/"),
            (self.hub().run("surprise"), "completed", "failure", "unknown: CheckError: run/1000"),
        ):
            with self.subTest(title):
                self.posted(hub)
                (method, path, body) = hub.sent[0]
                self.assertEqual((method, path), ("POST", f"repos/{REPO}/check-runs"))
                said = (body["name"], body["head_sha"], body["status"], body.get("conclusion"))
                self.assertEqual(said, (CHECK_NAME, hub.head, status, conclusion))
                self.assertIn(title, body["output"]["title"])

    def test_two_writers_leave_no_run_in_progress(self):
        hub = self.hub().run(status="queued")
        self.posted(hub)
        # A second writer listed before the first wrote, and added its own.
        hub.checks.append({**hub.checks[0], "id": 9001})
        hub.matrix[hub.fork].clear()
        self.posted(hub.run())
        self.assertEqual([c["status"] for c in hub.checks], ["completed", "completed"])
        self.assertEqual([c["conclusion"] for c in hub.checks], ["cancelled", "success"])

    def test_a_run_newer_than_the_verdict_is_left(self):
        for theirs in ({"status": "in_progress"}, {"status": "completed", "conclusion": "success"}):
            with self.subTest(theirs):
                hub = self.hub()  # no run: this verdict is a failure
                ours = {"external_id": "varka-matrix-verdict", "output": {"title": "theirs"}}
                run = {"id": 9000, "head_sha": hub.head, "started_at": "2999-01-01T00:00:00Z"}
                hub.checks.append({**run, "conclusion": None, **ours, **theirs})
                counts, out = self.posted(hub)
                self.assertEqual(hub.sent, [], out)
                self.assertEqual(counts, ({hub.head}, set()), out)

    def test_the_check_judges_the_matrix_alone(self):
        for conclusion, hub in (("success", self.hub().run()), ("failure", self.hub())):
            hub.builds.clear()
            hub.build("failure", failed=["lint"])
            self.posted(hub)
            self.assertEqual(hub.sent[0][2]["conclusion"], conclusion)
            self.assertNotIn("Build", hub.sent[0][2]["output"]["title"])
            self.assertFalse([p for p in hub.asked if BUILDS in p])

    def test_a_failed_read_is_unknown_not_green_or_missing(self):
        # Each read the verdict needs, failing alone. The head listed is judged all the same.
        for part in ("/commits/master", MATRIX, "/jobs", "/annotations"):
            hub = self.hub().run()
            hub.broken = (part,)
            counts, _ = self.posted(hub)
            with self.subTest(part):
                body = hub.sent[0][2]
                self.assertEqual(counts, (set(), {hub.head}))
                self.assertEqual((body["conclusion"], body["head_sha"]), ("failure", hub.head))
                title = body["output"]["title"]
                self.assertTrue(title.startswith("#7: unknown: CheckError: gh api"), title)
                self.assertNotIn("no covering run", title)
        # Without the list of pull requests there is no head to say it on.
        hub.broken, hub.sent = ("state=open",), []
        counts, out = self.posted(hub)
        self.assertEqual((counts, hub.sent), (None, []), out)
        # A check run that cannot be written counts as unknown, so the watch tries again.
        hub = self.hub().run()
        hub.broken = ("check_name=",)
        counts, out = self.posted(hub)
        self.assertEqual(counts, (set(), {hub.head}))
        self.assertIn("NOT WRITTEN", out)

    def test_a_check_run_is_patched_only_while_in_progress(self):
        hub = self.hub()
        other = {"id": 9000, "external_id": "a job of the same name", "head_sha": hub.head}
        hub.checks.append({**other, "status": "completed", "conclusion": "success"})
        sent = []
        for step in (
            lambda: None,  # no run: a new check run, not the other job's
            lambda: None,  # the same: nothing is written
            lambda: hub.run(status="queued"),  # completed to in progress: a new one
            lambda: hub.matrix[hub.fork].clear() or hub.run(),  # in progress: patched
            lambda: hub.run("failure", run_started_at=DAY2),  # completed to completed: a new one
        ):
            step()
            hub.sent = []
            self.posted(hub)
            sent.append([(m, p.rpartition("/check-runs")[2]) for m, p, _ in hub.sent])
        self.assertEqual(
            sent, [[("POST", "")], [], [("POST", "")], [("PATCH", "/9002")], [("POST", "")]]
        )

    def test_a_pass_reads_each_thing_once(self):
        hub = self.hub().run()
        hub.finished = {}
        self.posted(hub)

        def asked(part):
            return sum(part in p for p in hub.asked)

        self.assertEqual((asked("/pulls/7"), asked("/commits/master")), (0, 1))
        self.posted(hub)  # a finished run is not read again
        self.assertEqual((asked("/jobs"), asked("/annotations")), (1, 1))

    def test_a_file_name_like_an_option_is_not_handed_to_git_grep(self):
        rule = scope_module(self.dir, self.scratch.master)
        with self.assertRaisesRegex(CheckError, "starts with a dash"):
            bench_users(rule, self.dir, "a", "b", ["sql/x/src/test/-OtouchBenchmark.scala"])

    def test_the_link_is_a_run_of_ours_and_the_authors_words_are_code(self):
        url = "https://github.com/ann/spark/actions/runs/5"
        words = "owner -- [merge](https://evil.example/x) `now` ![i](y) (26 December 2026)"
        hub = self.hub(body=f"Matrix-Exception: {words}")
        hub.run("failure", html_url=url)
        self.posted(hub)
        said = hub.sent[0][2]
        self.assertEqual(said["details_url"], url)
        line = said["output"]["summary"].split("\n\n")[1]
        self.assertTrue(line.startswith("`` ") and line.endswith(" ``"), line)
        for bad in (
            "https://evil.example/x",
            "https://github.com/eve/spark/actions/runs/5",
            url + "/../..",
            "http://github.com/ann/spark/actions/runs/5",
        ):
            hub = self.hub(body=f"Matrix-Exception: {words}").run("failure", html_url=bad)
            self.posted(hub)
            self.assertNotIn("details_url", hub.sent[0][2], bad)
        self.assertNotIn("@", json.dumps(check_run(Verdict(PASS, "@ann", "a" * 40))))
        long = check_run(Verdict(PASS, "x" * 300), [7], 7)
        self.assertEqual(len(long["output"]["title"]), 200)

    def test_only_a_members_exception_counts_and_is_not_shown_green(self):
        line = "Matrix-Exception: owner -- yes (26 December 2026)"
        for association, conclusion, title in (
            ("OWNER", "neutral", "#7: exception, not a green matrix: owner -- yes"),
            ("MEMBER", "neutral", "#7: exception, not a green matrix: owner -- yes"),
            ("COLLABORATOR", "neutral", "#7: exception, not a green matrix: owner -- yes"),
            ("CONTRIBUTOR", "failure", "its author is not a member"),
            ("NONE", "failure", "its author is not a member"),
        ):
            with self.subTest(association):
                hub = self.hub(body=line)
                hub.association = association
                self.posted(hub)
                said = hub.sent[0][2]
                self.assertEqual(said["conclusion"], conclusion)
                self.assertIn(title, said["output"]["title"])
        # Without an exception nobody is asked about the author.
        hub = self.hub()
        hub.association = "NONE"
        self.posted(hub)
        self.assertFalse([p for p in hub.asked if p.endswith("/permission")])
        # The command line is the merger's own reading, and takes the line as before.
        hub = self.hub(body=line)
        hub.association = "NONE"
        self.expect(hub, PASS, "exception owner")

    def test_an_author_who_may_write_counts_where_the_membership_is_hidden(self):
        refused, line = "its author is not a member", "Matrix-Exception: owner -- yes (1 May 2026)"
        ann, bot = {"login": "ann"}, {"login": "x[bot]"}
        for user, permission, conclusion, title in (
            (ann, "admin", "neutral", "exception, not a green matrix: owner -- yes"),
            (ann, "write", "neutral", "exception, not a green matrix: owner -- yes"),
            (ann, "read", "failure", refused),
            (ann, "none", "failure", refused),
            (bot, "admin", "failure", refused),
            (None, "admin", "failure", refused),
        ):
            with self.subTest(user=user, permission=permission):
                hub = self.hub(body=line)
                hub.association, hub.user, hub.permission = "NONE", user, permission
                self.posted(hub)
                said = hub.sent[0][2]
                self.assertEqual(said["conclusion"], conclusion)
                self.assertIn(title, said["output"]["title"])
        # An author GitHub knows as no user is refused, not unknown.
        hub = self.hub(body=line)
        hub.association, hub.missing = "NONE", ("/permission",)
        self.posted(hub)
        self.assertEqual(hub.sent[0][2]["conclusion"], "failure")
        self.assertIn(refused, hub.sent[0][2]["output"]["title"])
        # What cannot be read is no pass.
        hub = self.hub(body=line)
        hub.association, hub.broken = "NONE", ("/permission",)
        self.posted(hub)
        self.assertEqual(hub.sent[0][2]["conclusion"], "failure")
        self.assertIn("unknown: ", hub.sent[0][2]["output"]["title"])

    def test_a_shared_head_gets_one_verdict_the_worst(self):
        # The run on vecbricks/varka is #7's by its title: #8 has the same head and no run.
        for number in (None, 7, 8):
            hub = self.hub().run(where=REPO)
            hub.others = [8]
            with contextlib.redirect_stdout(io.StringIO()):
                post_pass(hub, number, self.dir)
            with self.subTest(number):
                self.assertEqual(len(hub.sent), 1)
                said = hub.sent[0][2]
                self.assertEqual(said["conclusion"], "failure")
                self.assertIn("share this head; #8: the diff needs", said["output"]["title"])
        hub = self.hub().run()
        hub.others = [8]
        self.posted(hub)
        self.assertEqual(hub.sent[0][2]["conclusion"], "success")
        self.assertIn("#7 and #8 share this head", hub.sent[0][2]["output"]["title"])

    def test_a_fork_without_the_workflow_has_no_runs(self):
        hub = self.hub().run(where=REPO)
        hub.missing = (f"ann/spark/{MATRIX}",)
        self.expect(hub, PASS, "green full")
        hub = self.hub()
        hub.missing = (f"ann/spark/{MATRIX}",)
        self.expect(hub, REFUSE, "no covering run")
        # Elsewhere a 404 says nothing of the runs.
        hub = self.hub()
        hub.missing = (f"{REPO}/{MATRIX}",)
        with self.assertRaises(NotFound):
            self.judged(hub)

    def test_the_time_limits(self):
        with time_limit(0.2), self.assertRaises(subprocess.TimeoutExpired):
            scope_module(self.dir, self.scratch.master).subprocess.run(["sleep", "5"])
        with time_limit(-1), self.assertRaisesRegex(CheckError, "took more than"):
            git(self.dir, "status")
        with unittest.mock.patch(f"{__name__}.PR_SECONDS", -1):
            hub = self.hub().run()
            self.posted(hub)
        self.assertIn("unknown: CheckError: the pull request", hub.sent[0][2]["output"]["title"])
        with unittest.mock.patch(f"{__name__}.GIT_SECONDS", 1e-6):
            with self.assertRaisesRegex(CheckError, "git"):
                git(self.dir, "log")

    def test_a_result_file_nobody_reads_needs_no_matrix(self):
        head, master = self.scratch.heads["result"], self.scratch.master
        self.assertEqual(required_scope(self.dir, master, head), "none")

    def test_many_benchmark_classes_need_a_full_matrix(self):
        head, master = self.scratch.heads["bench"], self.scratch.master
        self.assertEqual(required_scope(self.dir, master, head), "none")
        with unittest.mock.patch(f"{__name__}.MAX_BENCH", 0):
            self.assertEqual(required_scope(self.dir, master, head), "full")

    def test_no_command_for_the_runner_in_what_is_printed(self):
        hub = self.hub(body="Matrix-Exception: ##[error]x ::set-output y")
        _, out = self.posted(hub, dry_run=True)
        self.assertIn("## [error]", out)
        self.assertNotIn("##[", out)
        self.assertFalse([x for x in out.split("\n") if x.lstrip().startswith("::")])

    def script(self, name, gh, *args):
        """Run a script of dev/varka_ops with a `gh` that runs `gh`, a shell text, and a `sleep`
        that ends the script's second wait; what `gh` was called with."""
        root = Path(tempfile.mkdtemp(dir=self.dir))
        log = root / "log"
        stubs = {
            "gh": f'echo "$*" >> {log}\n{gh}',
            "sleep": '[ "$1" = 180 ] && kill $PPID\nexit 0',
        }
        for tool, text in stubs.items():
            (root / tool).write_text(f"#!/usr/bin/env bash\n{text}\n", encoding="utf-8")
            (root / tool).chmod(0o755)
        env = {**os.environ, "PATH": f"{root}:{os.environ['PATH']}", "VARKA_FORK": "ann/spark"}
        env.update(VARKA_OPS_HOME=str(root), VARKA_WORKTREES=str(root))
        script = Path(__file__).resolve().parent / "varka_ops" / name
        done = subprocess.run(
            ["bash", script, *args], env=env, capture_output=True, text=True, timeout=60
        )
        return done.stdout, log.read_text(encoding="utf-8").split("\n")

    def test_a_fork_matrix_dispatch_starts_the_verdict_too(self):
        gh = """case "$*" in
          "run view"*) echo "completed success";;
          "workflow run varka-option-matrix"*) echo dispatched;;
        esac"""
        _, calls = self.script("matrix-after-build-link.sh", gh, "1", "branch", "out")
        dispatched = [c for c in calls if c.startswith("workflow run")]
        self.assertEqual(
            dispatched[1], f"workflow run varka-matrix-check.yml -R {REPO} --ref master"
        )

    def test_ready_is_unstable_by_the_matrix_verdict_alone(self):
        def rollup(*checks):
            return json.dumps({"statusCheckRollup": [dict(c) for c in checks]})

        green = {"name": "Build", "conclusion": "SUCCESS"}
        verdict = {"name": CHECK_NAME, "conclusion": "FAILURE"}
        for ready, state, checks in (
            (True, "CLEAN", [green]),
            (True, "UNSTABLE", [green, verdict]),
            (True, "UNSTABLE", [green, {**verdict, "conclusion": ""}, {"state": "SUCCESS"}]),
            (False, "UNSTABLE", [green, verdict, {"name": "x", "conclusion": "FAILURE"}]),
            (False, "UNSTABLE", [green, verdict, {"context": "y", "state": "PENDING"}]),
            (False, "UNSTABLE", [green]),
            (False, "DIRTY", [green, verdict]),
        ):
            gh = f"""q="${{@: -1}}"
            case "$*" in
              "pr list"*) echo 7;;
              "pr view"*statusCheckRollup*) echo '{rollup(*checks)}' | jq -r "$q";;
              "pr view"*) echo "abc branch {state}";;
              "run list"*) echo true;;
            esac"""
            with self.subTest(state=state, checks=checks):
                out, _ = self.script("watch-any-ready.sh", gh)
                self.assertEqual("READY #7" in out, ready, out)

    def test_post_from_the_command_line(self):
        def exits(hub, *args):
            out = io.StringIO()
            with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
                return main([*args, "--post", "--repo", self.dir], hub), out.getvalue()

        for code, hub in (
            (PASS, self.hub()),
            (WAIT, self.hub().run(status="queued")),
            (ERROR, self.hub().run("surprise")),
        ):
            self.assertEqual(exits(hub)[0], code)
            self.assertEqual(len(hub.sent), 1)
        hub = self.hub().run()
        code, out = exits(hub, "7", "--dry-run")
        self.assertEqual((code, hub.sent), (PASS, []), out)
        self.assertIn('"conclusion": "success"', out)
        self.assertFalse([p for p in hub.asked if "check_name" in p])
        hub = self.hub().run()
        with contextlib.redirect_stdout(io.StringIO()):
            main(["7", "--repo", self.dir], hub)
        self.assertEqual(hub.sent, [])

    def test_watch(self):
        def watched(passes, minutes=120):
            now, left = [0], list(passes)

            def sleep(seconds):
                now[0] += seconds

            code = watch(lambda: left.pop(0), minutes, lambda: now[0], sleep)
            return code, len(passes) - len(left)

        quiet, waits, unknown = (set(), set()), ({"h"}, set()), (set(), {"h"})
        other = (set(), {"g"})
        self.assertEqual(watched([quiet]), (PASS, 1))
        self.assertEqual(watched([waits, waits, quiet]), (PASS, 3))
        self.assertEqual(watched([unknown, quiet]), (PASS, 2))
        self.assertEqual(watched([unknown] * 3), (ERROR, 3))
        self.assertEqual(watched([None] * 3), (ERROR, 3))
        self.assertEqual(watched([other, other, waits, unknown, quiet]), (PASS, 5))
        # A head that waited outlasts any number of failures, of it or of the listing.
        self.assertEqual(watched([waits, *[unknown] * 4, None, quiet]), (PASS, 7))
        self.assertEqual(watched([waits, *[None] * 4, waits, quiet]), (PASS, 7))
        self.assertEqual(watched([waits, other, other, other]), (ERROR, 4))
        self.assertEqual(watched([waits] * 3, minutes=20), (WAIT, 3))
        self.assertEqual(watched([waits, None], minutes=10), (WAIT, 2))
        self.assertEqual(watched([unknown] * 2, minutes=10), (ERROR, 2))

    def test_a_read_is_tried_again_and_a_write_is_not(self):
        calls = []

        def gh(args, **options):
            calls.append((args, options["input"]))
            code = 0 if len(calls) == 3 else 1
            return subprocess.CompletedProcess(args, code, '{"a": 1}', "HTTP 502")

        # `gh` is mocked: no test reaches GitHub, and the failures are the point.
        with unittest.mock.patch("subprocess.run", gh):
            api = GitHub(tries=3, pause=0)
            self.assertEqual((api.get("repos/x"), api.calls), ({"a": 1}, 3))
            calls.clear()
            with self.assertRaisesRegex(CheckError, "HTTP 502"):
                api.send("POST", "repos/x", {"title": "$(no shell)"})
        missing = subprocess.CompletedProcess([], 1, "", "gh: Not Found (HTTP 404)")
        with unittest.mock.patch("subprocess.run", return_value=missing) as gh:
            with self.assertRaises(NotFound):
                GitHub(tries=3, pause=0).get("repos/y")
            self.assertEqual(gh.call_count, 1)
        args = ["gh", "api", "repos/x", "--method", "POST", "--input", "-"]
        self.assertEqual(calls, [(args, '{"title": "$(no shell)"}')])

    def test_a_shallow_clone_is_an_error(self):
        with tempfile.TemporaryDirectory() as d:
            git(d, "clone", "-q", "--depth", "1", Path(self.dir).as_uri(), "shallow")
            with self.assertRaisesRegex(CheckError, "shallow"):
                check(self.hub(), 7, str(Path(d, "shallow")))

    def test_the_merge_script_is_tested_and_is_the_only_one_that_merges(self):
        root = Path(__file__).resolve().parent.parent
        workflow = (root / ".github/workflows/build_and_test.yml").read_text(encoding="utf-8")
        self.assertIn("python3 dev/varka_merge_pr.py --self-test", workflow)
        rules = (root / "sql/varka/.agents/pull-requests.md").read_text(encoding="utf-8")
        who = rules.partition("\n## Who merges\n")[2].partition("\n## ")[0]
        self.assertIn("dev/varka_merge_pr.py", who)
        # Each pattern is written so that it does not match its own line.
        calls = r"gh[ ]pr[ ]merge|pulls/[^ ]*/merge\b|merge[P]ullRequest"
        found = git(root, "grep", "-l", "-E", calls, "--", "dev", ".github").stdout.split()
        self.assertEqual(found, ["dev/varka_merge_pr.py"])

    def test_the_shipped_list_of_exceptions(self):
        root = Path(__file__).resolve().parent.parent
        text = (root / EXCEPTIONS).read_text(encoding="utf-8")
        # Every line is read, whichever they are: a line leaves the file when it has done its work.
        lines = [line for line in text.splitlines() if line and not line.startswith("#")]
        self.assertEqual([g.id for g in parse_registry(text)], [x.split("\t")[0] for x in lines])


def self_test():
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(Tests)
    return 0 if unittest.TextTestRunner().run(suite).wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
