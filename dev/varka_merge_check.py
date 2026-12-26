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
merges of master and changes no configuration tests lie between. A line `Matrix-Exception:` of
the description names a line of master's dev/varka_ops/merge-exceptions.tsv, or the owner's words.
It reads GitHub with `gh` and fetches the commits it lacks into no ref. It writes nothing there,
but with --post, which judges the matrix alone (the Build has its own check) on one pull request
or on every open one, and writes a check run on each head: success for a pass, failure for a
refusal, in progress for a wait, and failure titled `unknown:` when GitHub or git could not be
read. --post exits 0, or 2 if a verdict is unknown or a write failed, or 3 if one still waits.
The rules are in sql/varka/plans/m9/VARKA-802.md 3.4 and 3.6.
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
# Seconds between two passes of --watch, and how many passes in a row an unknown verdict is
# tried for when nothing else waits.
INTERVAL = 300
UNKNOWN_PASSES = 3


class CheckError(Exception):
    """An answer that cannot be judged: GitHub, git, or a shape this file does not know."""


# `fork` is "owner/name" of the head's repository, "" if it is gone.
Pull = collections.namedtuple("Pull", "number head fork ref body created_at")
# `state`: green, red (failed jobs), broken, running or none.
Build = collections.namedtuple("Build", "state failed said", defaults=((), ""))
Record = collections.namedtuple("Record", "head scope matrix configs")
# `state`: running, green, red or none (no evidence, see `why`); `started_at`: the latest attempt.
Run = collections.namedtuple("Run", "url started_at state record why", defaults=(None, ""))
Grant = collections.namedtuple("Grant", "id row granted expires pr words")
Verdict = collections.namedtuple("Verdict", "code line head need", defaults=("", ""))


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
                    timeout=self.timeout,
                    check=False,
                )
                if done.returncode == 0:
                    return json.loads(done.stdout)
                why, cause = done.stderr.strip() or done.stdout.strip(), None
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


def git(repo, *args, codes=(0,), stdin=None):
    done = subprocess.run(
        ["git", "-C", str(repo), *args], input=stdin, capture_output=True, text=True, check=False
    )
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


def scope_module(repo, master):
    """Master's dev/varka_matrix_scope.py: the rule, not that of this checkout or the branch."""
    source = git(repo, "show", f"{master}:dev/varka_matrix_scope.py").stdout
    with tempfile.TemporaryDirectory() as d:
        path = Path(d, "varka_matrix_scope.py")
        path.write_text(source, encoding="utf-8")
        spec = importlib.util.spec_from_file_location("varka_matrix_scope_of_master", path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
    return module


def bench_users(rule, repo, base, head, paths):
    """The rule's `bench_users`, which hands a changed file's name to `git grep` as its pattern:
    one that starts with a dash would be read as an option, and `-O` runs a command."""
    odd = [p for p in paths if p.rpartition("/")[2].startswith("-")]
    if odd:
        raise CheckError(f"the diff holds a file name that starts with a dash: {odd[0]!r}")
    return rule.bench_users(base, head, paths, cwd=repo)


def required_scope(repo, master, head, rule=None):
    """`full`, `changed` or `none`, as the script's `--kind` answers it for the pull request."""
    rule = rule or scope_module(repo, master)
    base = git(repo, "merge-base", master, head).stdout.strip()
    paths = rule.all_paths(base, head, cwd=repo)
    kept = rule.changed_paths(base, head, cwd=repo) if paths is not None else None
    if kept is None:
        return "full"
    used = bench_users(rule, repo, base, head, paths)
    return rule.kind(paths, set(paths) - set(kept), used)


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
    return rule.kind(paths, deleted, bench_users(rule, repo, base, head, paths)) == "none"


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


def tied_runs(api, pr, head, runs=None):
    """The runs on `head`, on the pull request's fork and on vecbricks/varka."""
    runs = runs or Runs(api, pr)
    tied = []
    if pr.fork and pr.fork != REPO:
        path = f"repos/{pr.fork}/{MATRIX}?head_sha={head}&event=workflow_dispatch&per_page=100"
        listed = api.items(path, "workflow_runs")
        tied += [(pr.fork, r) for r in listed if r["head_sha"] == head]
    # A run on vecbricks is dispatched on master, so its title alone names what it tests.
    title = f"Varka option matrix of #{pr.number} at {head}"
    tied += [
        (REPO, r)
        for r in runs.here()
        if r["display_title"] == title and r["head_branch"] == "master"
    ]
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
    """(code, line of a pass, what was seen) for the runs; `heads` are (head, runs), newest
    first, and are read no further than the answer needs."""
    if need == "none":
        return PASS, "none", ""
    short = []
    for i, (head, runs) in enumerate(heads):
        running = [r for r in runs if r.state == "running"]
        if running:
            return WAIT, "", f"running {running[0].url}"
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
                return REFUSE, "", f"red {last_red.url}"
            said = f"{last_green.record.scope} {last_green.url}"
            if i:
                return PASS, f"carried {said} from {head}", ""
            return PASS, f"green {said}", ""
    return REFUSE, "", "no covering run" + (": " + "; ".join(short) if short else "")


def judge(need, build, heads, grant=None, allow_unstable=False):
    """The verdict. `grant` returns the exception of the description, if the runs do not pass."""
    if build.state in ("none", "broken") or (build.state == "red" and not allow_unstable):
        said = build.said if build.state != "red" else ", ".join(build.failed) + f"; {build.said}"
        return Verdict(REFUSE, f"the Build of the head is not green: {said}", need=need)
    code, line, seen = judge_matrix(need, heads)
    if code != PASS and grant:
        try:
            given = grant()
        except ValueError as e:
            return Verdict(REFUSE, f"the exception does not count: {e}; saw {seen}", need=need)
        if given:
            code, line = PASS, f"exception {given.words if given.id == 'owner' else given.id}"
            line += f"; saw {seen}"
    if code == REFUSE:
        return Verdict(REFUSE, f"the diff needs a {need} matrix: saw {seen}", need=need)
    if code == WAIT:
        return Verdict(WAIT, f"saw {seen}", need=need)
    if build.state == "running":
        return Verdict(WAIT, f"the Build of the head is running: {build.said}", need=need)
    if build.state == "red":
        line += "; unstable: " + ", ".join(build.failed)
    return Verdict(PASS, f"Varka-Matrix: {line}", need=need)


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
    out: it is neither read nor judged. `raw`, the pull request as GitHub lists it, and master's
    commit spare reading them again."""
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
    heads = (
        (h, tied_runs(api, pr, h, runs))
        for h in (carried_heads(repo, master, pr.head, rule) if need != "none" else [])
    )
    day = today or datetime.datetime.now(datetime.timezone.utc).date()

    def grant():
        return parse_exception(pr.body, read_registry(repo, master, exceptions), number, day)

    verdict = judge(need, build, heads, grant, allow_unstable)
    return verdict._replace(head=pr.head)


# The check run.


def clip(text, most):
    return text if len(text) <= most else text[: most - 3] + "..."


def check_run(verdict):
    """What the check run says of a verdict, without its name and head."""
    # No @ reaches GitHub: the line may hold words of the description.
    line = " ".join(verdict.line.split()).replace("@", "")
    conclusion = {PASS: "success", WAIT: None}.get(verdict.code, "failure")
    if verdict.code == ERROR:
        line = f"unknown: {line}"
    elif verdict.code == WAIT:
        line = f"waiting: {line}"
    needs = f"; the diff needs a {verdict.need} matrix" if verdict.need else ""
    summary = f"Head {verdict.head}{needs}.\n\n{line}"
    said = {
        "status": "completed" if conclusion else "in_progress",
        "external_id": EXTERNAL_ID,
        "output": {"title": clip(line, 200), "summary": clip(summary, 60000)},
    }
    if conclusion:
        said["conclusion"] = conclusion
    url = re.search(r"https://[^\s;,]+?(?=:?(?:[\s;,]|$))", line)
    if url:
        said["details_url"] = url.group()
    return said


def post_check(api, head, said):
    """Make the head's check run say `said`; what was done. GitHub keeps a completed check
    completed, so only one in progress is patched, and any other change is a new check run."""
    path = f"repos/{REPO}/commits/{head}/check-runs?check_name={CHECK_NAME.replace(' ', '%20')}"
    listed = api.items(path + "&filter=all&per_page=100", "check_runs")
    ours = [c for c in listed if c["external_id"] == EXTERNAL_ID]
    last = max(ours, key=lambda c: c["id"], default=None)
    if last:
        # Not the summary: a text that GitHub returns otherwise than written would add a check
        # run on every pass.
        was = (last["status"], last["conclusion"], last["output"]["title"])
        if was == (said["status"], said.get("conclusion"), said["output"]["title"]):
            return "unchanged"
        if last["status"] != "completed":
            api.send("PATCH", f"repos/{REPO}/check-runs/{last['id']}", said)
            return "updated"
    api.send("POST", f"repos/{REPO}/check-runs", {"name": CHECK_NAME, "head_sha": head, **said})
    return "created"


def post_pass(api, number, repo, exceptions=None, dry_run=False):
    """Judge `number`, or every open pull request, and write the check runs. The number of
    verdicts that wait, and of those unknown or not written."""
    try:
        if number is None:
            listed = api.items(f"repos/{REPO}/pulls?state=open&per_page=100")
        else:
            listed = [api.get(f"repos/{REPO}/pulls/{number}")]
        targets = [(number or p["number"], p) for p in listed]
    except Exception as e:
        print(f"the pull requests cannot be read: {type(e).__name__}: {e}", flush=True)
        return 0, 1
    waiting = unknown = 0
    master = None
    for n, raw in targets:
        try:
            master = master or api.get(f"repos/{REPO}/commits/master")["sha"]
            verdict = check(api, n, repo, exceptions, matrix_only=True, raw=raw, master=master)
        except Exception as e:  # An answer that cannot be judged is said so, on the listed head.
            verdict = Verdict(ERROR, f"{type(e).__name__}: {e}", raw["head"]["sha"])
        said = check_run(verdict)
        try:
            done = "dry run" if dry_run else post_check(api, verdict.head, said)
        except Exception as e:
            done = f"NOT WRITTEN: {type(e).__name__}: {e}"
        waiting += verdict.code == WAIT
        unknown += verdict.code == ERROR or done.startswith("NOT WRITTEN")
        state = said.get("conclusion") or said["status"]
        print(f"#{n} {verdict.head[:11]} {state} ({done}): {said['output']['title']}", flush=True)
        if dry_run:
            body = {"name": CHECK_NAME, "head_sha": verdict.head, **said}
            print(json.dumps(body, indent=1), flush=True)
    return waiting, unknown


def watch(one_pass, minutes, clock=time.monotonic, sleep=time.sleep):
    """Pass again while a verdict waits or is unknown: 0, ERROR, or WAIT when the time is up."""
    end = clock() + minutes * 60
    failures = 0
    while True:
        waiting, unknown = one_pass()
        failures = failures + 1 if unknown else 0
        if not waiting and (not unknown or failures >= UNKNOWN_PASSES):
            return ERROR if unknown else PASS
        if clock() + INTERVAL > end:
            return WAIT if waiting else ERROR
        sleep(INTERVAL)


def post(api, args):
    def one_pass():
        before = getattr(api, "calls", 0)
        counts = post_pass(api, args.number, args.repo, args.exceptions, args.dry_run)
        print(f"a pass: {getattr(api, 'calls', 0) - before} API requests", flush=True)
        return counts

    if args.watch is not None:
        return watch(one_pass, args.watch)
    waiting, unknown = one_pass()
    return ERROR if unknown else WAIT if waiting else PASS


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
        assert body.get("conclusion") != "neutral", "a required check counts neutral as passed"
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
        return self.pull()

    def pull(self):
        head = {"sha": self.head, "ref": "work", "repo": {"full_name": self.fork}}
        return {"head": head, "body": self.body, "created_at": "2026-12-19T00:00:00Z"}

    def items(self, path, key=None):
        self.asked.append(path)
        if any(part in path for part in self.broken):
            raise CheckError(f"gh api {path}: HTTP 502")
        if path.endswith("/pulls?state=open&per_page=100"):
            return [{"number": 7, **self.pull()}]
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
                self.assertEqual(counts, (0, 1))
                self.assertEqual((body["conclusion"], body["head_sha"]), ("failure", hub.head))
                title = body["output"]["title"]
                self.assertTrue(title.startswith("unknown: CheckError: gh api"), title)
                self.assertNotIn("no covering run", title)
        # Without the list of pull requests there is no head to say it on.
        hub.broken, hub.sent = ("state=open",), []
        counts, out = self.posted(hub)
        self.assertEqual((counts, hub.sent), ((0, 1), []), out)
        # A check run that cannot be written counts as unknown, so the watch tries again.
        hub = self.hub().run()
        hub.broken = ("check_name=",)
        counts, out = self.posted(hub)
        self.assertEqual(counts, (0, 1))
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

    def test_the_line_of_a_check_run(self):
        line = f"Varka-Matrix: exception owner -- @ann said so; saw red {DAY2} " + "x" * 300
        said = check_run(Verdict(PASS, line, "a" * 40, "full"))
        self.assertNotIn("@", json.dumps(said))
        self.assertEqual(len(said["output"]["title"]), 200)
        url = "https://github.com/a/b/actions/runs/1"
        for line in (f"saw running {url}", f"red {url}: its scope is changed", f"{url}; x"):
            self.assertEqual(check_run(Verdict(REFUSE, line))["details_url"], url)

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
        self.assertFalse([p for p in hub.asked if "state=open" in p or "check_name" in p])
        hub = self.hub().run()
        with contextlib.redirect_stdout(io.StringIO()):
            main(["7", "--repo", self.dir], hub)
        self.assertEqual(hub.sent, [])

    def test_watch(self):
        def watched(passes, minutes=60):
            now, left = [0], list(passes)

            def sleep(seconds):
                now[0] += seconds

            code = watch(lambda: left.pop(0), minutes, lambda: now[0], sleep)
            return code, len(passes) - len(left)

        quiet, waits, unknown = (0, 0), (1, 0), (0, 1)
        self.assertEqual(watched([quiet]), (PASS, 1))
        self.assertEqual(watched([waits, waits, quiet]), (PASS, 3))
        self.assertEqual(watched([unknown, quiet]), (PASS, 2))
        self.assertEqual(watched([unknown] * 3), (ERROR, 3))
        self.assertEqual(watched([unknown, unknown, waits, unknown, quiet]), (PASS, 5))
        self.assertEqual(watched([waits] * 3, minutes=10), (WAIT, 3))
        self.assertEqual(watched([unknown] * 2, minutes=5), (ERROR, 2))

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
        args = ["gh", "api", "repos/x", "--method", "POST", "--input", "-"]
        self.assertEqual(calls, [(args, '{"title": "$(no shell)"}')])

    def test_a_shallow_clone_is_an_error(self):
        with tempfile.TemporaryDirectory() as d:
            git(d, "clone", "-q", "--depth", "1", Path(self.dir).as_uri(), "shallow")
            with self.assertRaisesRegex(CheckError, "shallow"):
                check(self.hub(), 7, str(Path(d, "shallow")))

    def test_the_shipped_list_of_exceptions(self):
        root = Path(__file__).resolve().parent.parent
        ids = [g.id for g in parse_registry((root / EXCEPTIONS).read_text(encoding="utf-8"))]
        self.assertIn("pre-record", ids)


def self_test():
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(Tests)
    return 0 if unittest.TextTestRunner().run(suite).wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
