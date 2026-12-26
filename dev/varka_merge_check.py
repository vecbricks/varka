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
  dev/varka_merge_check.py --selftest                  the rules, on fixtures

It exits 0 for a pass, 1 for a refusal, 3 to wait and 2 for an error, which never passes. It
prints the head it judged with the scope its diff needs, then the `Varka-Matrix:` line of a
pass, or why not. A pass needs a green Build of the head and, unless that scope is `none`, a green
run of the option matrix whose record covers it, on this head or on an older one that only clean
merges of master and changes no configuration tests lie between. A line `Matrix-Exception:` of
the description names a line of master's dev/varka_ops/merge-exceptions.tsv, or the owner's words.
The rules are in sql/varka/plans/m9/VARKA-802.md 3.4.

It reads GitHub with `gh`, writes nothing there, and fetches the commits it lacks into no ref.
"""

import argparse
import contextlib
import dataclasses
import datetime
import importlib.util
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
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


class CheckError(Exception):
    """An answer that cannot be judged: GitHub, git, or a shape this file does not know."""


@dataclasses.dataclass(frozen=True)
class Pull:
    number: int
    head: str
    fork: str  # "owner/name" of the head's repository, or "" if it is gone
    ref: str
    body: str
    created_at: str


@dataclasses.dataclass(frozen=True)
class Build:
    state: str  # green, red (failed jobs), broken, running or none
    failed: tuple = ()
    said: str = ""


@dataclasses.dataclass(frozen=True)
class Record:
    head: str
    scope: str
    matrix: str
    configs: str


@dataclasses.dataclass(frozen=True)
class Run:
    url: str
    created_at: str
    state: str  # running, green, red or none (no evidence)
    record: Record = None
    why: str = ""  # why a run is no evidence


@dataclasses.dataclass(frozen=True)
class Grant:
    id: str
    row: int
    granted: datetime.date
    expires: datetime.date
    pr: str
    words: str


@dataclasses.dataclass(frozen=True)
class Verdict:
    code: int
    line: str
    head: str = ""
    need: str = ""


class GitHub:
    """The API, read only. A path starts with `repos/`."""

    def _gh(self, args):
        try:
            done = subprocess.run(
                ["gh", "api", *args], capture_output=True, text=True, timeout=120, check=False
            )
        except (OSError, subprocess.TimeoutExpired) as e:
            raise CheckError(f"gh api {args[0]}: {e}") from e
        if done.returncode != 0:
            raise CheckError(f"gh api {args[0]}: {done.stderr.strip() or done.stdout.strip()}")
        return json.loads(done.stdout)

    def get(self, path):
        return self._gh([path])

    def items(self, path, key=None):
        """Every item of a list over all its pages: of the lists themselves, or of their `key`."""
        pages = self._gh([path, "--paginate", "--slurp"])
        items = [item for page in pages for item in (page[key] if key else page)]
        # A filtered listing stops at 1000 results and says how many there are.
        if key and pages and pages[0]["total_count"] > len(items):
            total = pages[0]["total_count"]
            raise CheckError(f"gh api {path}: {len(items)} of {total} listed")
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


def required_scope(repo, master, head, rule=None):
    """`full`, `changed` or `none`, as the script's `--kind` answers it for the pull request."""
    rule = rule or scope_module(repo, master)
    base = git(repo, "merge-base", master, head).stdout.strip()
    paths = rule.all_paths(base, head, cwd=repo)
    kept = rule.changed_paths(base, head, cwd=repo) if paths is not None else None
    if kept is None:
        return "full"
    used = rule.bench_users(base, head, paths, cwd=repo)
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
    return rule.kind(paths, deleted, rule.bench_users(base, head, paths, cwd=repo)) == "none"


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
        jobs = api.items(f"repos/{repo}/actions/runs/{last['id']}/jobs?per_page=100", "jobs")
        failed = tuple(sorted(j["name"] for j in jobs if j["conclusion"] in (*RED, "cancelled")))
        if failed:
            return Build("red", failed, url)
    return Build("broken", said=f"{last['conclusion']}, {url}")


def record_of(api, repo, job):
    """The record of a verdict job, or None."""
    check = job["check_run_url"].rsplit("/", 1)[1]
    notes = api.items(f"repos/{repo}/check-runs/{check}/annotations?per_page=100")
    found = [n for n in notes if n["title"] == RECORD_TITLE]
    if not found:
        return None
    match = RECORD.fullmatch(found[0]["message"])
    if len(found) > 1 or not match:
        raise CheckError(f"check run {check} of {repo}: not one record that this file reads")
    return Record(*match.groups())


def read_run(api, repo, raw):
    """A run of the matrix workflow, judged by its latest attempt."""
    url, created = raw["html_url"], raw["created_at"]
    conclusion = raw["conclusion"]
    if raw["status"] != "completed":
        return Run(url, created, "running")
    if conclusion in RED:
        return Run(url, created, "red")
    if conclusion in QUIET:
        return Run(url, created, "none", why=f"{conclusion}")
    if conclusion not in ("success", "cancelled"):
        raise CheckError(f"{url}: the conclusion {conclusion!r} is unknown")
    jobs = api.items(
        f"repos/{repo}/actions/runs/{raw['id']}/jobs?filter=latest&per_page=100", "jobs"
    )
    if conclusion == "cancelled":
        # The verdict runs with always() and fails when a stage was cancelled.
        failed = [j for j in jobs if j["name"] != VERDICT_JOB and j["conclusion"] in RED]
        return Run(url, created, "red" if failed else "none", why="cancelled")
    verdicts = [j for j in jobs if j["name"] == VERDICT_JOB]
    if not verdicts:
        return Run(url, created, "none", why="it has no verdict job")
    verdict = max(verdicts, key=lambda j: (j["run_attempt"], j["id"]))
    if verdict["conclusion"] != "success":
        return Run(url, created, "none", why=f"its verdict is {verdict['conclusion']}")
    record = record_of(api, repo, verdict)
    if record is None:
        return Run(url, created, "none", why="green without a record")
    return Run(url, created, "green", record)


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
    return [read_run(api, repo, raw) for repo, raw in tied]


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
            last_green = max(green, key=lambda r: r.created_at) if green else None
            last_red = max(red, key=lambda r: r.created_at) if red else None
            if last_red and not (last_green and last_green.created_at > last_red.created_at):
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


def check(api, number, repo, exceptions=None, allow_unstable=False, today=None):
    """Judge a pull request. It raises CheckError when it cannot."""
    raw = api.get(f"repos/{REPO}/pulls/{number}")
    at, body = raw["head"], raw["body"] or ""
    fork = (at["repo"] or {}).get("full_name", "")
    pr = Pull(number, at["sha"], fork, at["ref"], body, raw["created_at"])
    master = api.get(f"repos/{REPO}/commits/master")["sha"]
    fetch(repo, number, master, pr.head)
    rule = scope_module(repo, master)
    need = required_scope(repo, master, pr.head, rule)
    build = build_of(api, pr, pr.head)
    runs = Runs(api, pr)
    heads = (
        (h, tied_runs(api, pr, h, runs))
        for h in (carried_heads(repo, master, pr.head, rule) if need != "none" else [])
    )
    day = today or datetime.datetime.now(datetime.timezone.utc).date()

    def grant():
        return parse_exception(pr.body, read_registry(repo, master, exceptions), number, day)

    verdict = judge(need, build, heads, grant, allow_unstable)
    return dataclasses.replace(verdict, head=pr.head)


def main(argv, api=None):
    parser = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    parser.add_argument("number", type=int, nargs="?")
    parser.add_argument("--repo", default=str(Path(__file__).resolve().parent.parent))
    parser.add_argument("--exceptions")
    parser.add_argument("--allow-unstable", action="store_true")
    parser.add_argument("--selftest", action="store_true")
    args = parser.parse_args(argv)
    if args.selftest:
        return self_test()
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
        attributes = here.parent / "sql/varka/.gitattributes"
        files["sql/varka/.gitattributes"] = attributes.read_text()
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
        self.commit("later", {MAIN_B: "b2\n"})
        self.master_clean = self.head()
        self.git("rm", "-q", MAIN_C)
        self.commit("later coverage", {COVERAGE: "master\n"})
        self.master = self.head()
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

    def head(self):
        return self.git("rev-parse", "HEAD").strip()

    def commit(self, message, files):
        for path, text in files.items():
            Path(self.root, path).parent.mkdir(parents=True, exist_ok=True)
            Path(self.root, path).write_text(text, encoding="utf-8")
            self.git("add", "--", path)
        self.git("commit", "-q", "-m", message)
        return self.head()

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
        self.builds = []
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

    def run(
        self,
        conclusion="success",
        head=None,
        where=None,
        status="completed",
        record="",
        title=None,
        jobs=None,
        day=1,
    ):
        """A run of the matrix on `head`; `record` is what differs from a full one."""
        head = head or self.head
        where = where or self.fork
        ident = 1000 + sum(len(r) for r in self.matrix.values())
        here = where == REPO
        self.matrix[where].append(
            {
                "id": ident,
                "head_sha": self.scratch.master if here else head,
                "head_branch": "master" if here else "work",
                "display_title": title
                or (f"Varka option matrix of #7 at {head}" if here else "Varka option matrix"),
                "status": status,
                "conclusion": conclusion if status == "completed" else None,
                "created_at": f"2026-12-2{day}T00:00:00Z",
                "html_url": f"run/{ident}",
            }
        )
        verdict = self.job(ident, VERDICT_JOB, "success" if conclusion == "success" else "failure")
        self.jobs[ident] = [verdict] + [
            self.job(ident, name, said) for name, said in (jobs or {}).items()
        ]
        if record is not None:
            fields = {"head": head, "scope": "full", "matrix": "auto", "configs": "all"}
            fields.update(dict(f.split("=") for f in record.split()))
            message = " ".join(f"{k}={v}" for k, v in fields.items())
            self.notes[verdict["id"]] = [{**REAL_ANNOTATIONS[0], "message": message}]
        return self

    def job(self, run, name, conclusion, attempt=1):
        ident = run * 100 + len(self.jobs.get(run, [])) + len(self.notes) + len(name) + attempt
        url = f"https://api.github.com/repos/x/y/check-runs/{ident}"
        said = {"id": ident, "name": name, "conclusion": conclusion, "run_attempt": attempt}
        return {**said, "check_run_url": url}

    def get(self, path):
        self.asked.append(path)
        if path.endswith("/commits/master"):
            return {"sha": self.scratch.master}
        head = {"sha": self.head, "ref": "work", "repo": {"full_name": self.fork}}
        return {"head": head, "body": self.body, "created_at": "2026-12-19T00:00:00Z"}

    def items(self, path, key=None):
        self.asked.append(path)
        repo = path.split("/actions/")[0].split("/check-runs/")[0].partition("repos/")[2]
        if "/annotations" in path:
            return self.notes.get(int(path.split("/")[-2]), [])
        if "/jobs" in path:
            return self.jobs.get(int(path.split("/runs/")[1].split("/")[0]), [])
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

    def test_done_when_refuses_a_code_diff_without_a_green_run(self):
        head = self.scratch.heads["code"]

        def titled(rest):
            return self.hub().run(where=REPO, title=f"Varka option matrix of {rest}")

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

    def test_done_when_a_plan_passes_with_no_matrix(self):
        hub = self.hub("plan")
        self.expect(hub, PASS, "Varka-Matrix: none")
        self.assertFalse([p for p in hub.asked if MATRIX in p])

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
        stopped = {"Option matrix: b001": "cancelled"}
        failed = {"Option matrix: b001": "failure"}
        for code, said, hub in (
            (PASS, "green", self.hub().run().run("cancelled", jobs=stopped, day=2)),
            (REFUSE, "red", self.hub().run().run("cancelled", jobs=failed, day=2)),
            (REFUSE, "red", self.hub().run().run("failure", day=2)),
            (PASS, "green", self.hub().run("failure").run(day=2)),
            (WAIT, "running", self.hub().run().run(status="in_progress", day=2)),
            (WAIT, "running", self.hub().run(status="queued", where=REPO)),
        ):
            with self.subTest(said):
                self.expect(hub, code, said)

    def test_a_rerun_is_judged_by_its_latest_attempt(self):
        hub = self.hub().run()
        verdict = hub.jobs[1000][0]
        again = hub.job(1000, VERDICT_JOB, "success", attempt=2)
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
            self.expect(hub.run(day=2, **run), code, said)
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


def self_test():
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(Tests)
    return 0 if unittest.TextTestRunner().run(suite).wasSuccessful() else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
