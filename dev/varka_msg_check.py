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
The house rules for commit messages and pull request text (VARKA-492), each a slip that reached
vecbricks/varka more than once.

Commit messages and pull request bodies alike:
  * the only attribution is one `Generated-by: <tool> (<model>)` line (ASF generative tooling
    guidance): no Co-Authored-By or Claude-Session trailer, no session link, no robot footer,
    which a tool's default text adds and the ASF does not ask for.

Pull requests also:
  * every section heading of .github/PULL_REQUEST_TEMPLATE, verbatim and in order;
  * paragraphs soft-wrapped: GitHub renders a hard-wrapped body with its line breaks;
  * a title of at most 80 characters, with no "Step N" or "Task N" (it names the goal);
  * "Why are the changes needed?" opening with the reason, not a task id or plan row, which a
    reader outside the project cannot follow;
  * under 1000 changed lines (VARKA-554): added plus removed against the merge base, counting
    hand-written source, text and data (.java .scala .py .sh .yml .yaml .xml .sql .properties
    .md .txt .tsv), never a generated or results file, a transcribed paper or a READING note;
    a sync of Apache Spark's master counts its own commits, and of its merge only the lines
    that differ from both parents (VARKA-588).

A pull request that changes an emit option's default names the runs that justify it (VARKA-805):
an existing option of VarkaEmitOption.TABLE whose default's text or VarkaEmitBudget value
changes, or a new Flag that is on. For each flipped option the description holds one line for
each of avx2, avx512, w128 and arm, outside code blocks and comments:

  Default run: <option> <isa> sql/<module>/benchmarks/<name>-results.txt
  Default run: <option> <isa> unchanged: <reason>

At least one of an option's lines names a results file the pull request adds or changes. A named
file is at the head, has a -provenance.txt sibling whose `where:` line names a GitHub-hosted
runner, and was measured on <isa>: `-arm` in its name is arm; else `-128bit` in its name or
MaxVectorSize=16 in the provenance's `inputs:` is w128; else the class (dev/varka_cpu_class.py)
of the `cpu:` line, with the `vector:` line's width, which a 9V74 needs. An AVX-512 machine
counts only at 512 bits and UseAVX=3, an AVX2 one at UseAVX=2 or more: a 256-bit run on an
AVX-512 machine is neither. Every table of the file is of the claimed set. It does not see a
default resolved in code (an AUTO form, a per-width cap), nor whether the run is of the affected
workload: the review does.

  dev/varka_msg_check.py commit FILE         # a commit message (the commit-msg hook)
  dev/varka_msg_check.py range A..B [--not REF...]
                                             # the branch's own commit messages in a range:
                                             # never one reachable from a REF, such as Varka's
                                             # or Apache Spark's master, whose commits a merge
                                             # brings in and which follow their own rules
  dev/varka_msg_check.py pr --title T --body-file F [--base REF]
                                             # with HEAD's size against REF, by default
                                             # $VARKA_DIFF_BASE or the merge base with
                                             # origin/master
  dev/varka_msg_check.py pr --number N [--base REF]
                                             # a pull request of vecbricks/varka, through gh
  dev/varka_msg_check.py pr --this-branch    # the open pull request of a CI run's branch, if
                                             # any; its size is the `size` step's, in the lint job
  dev/varka_msg_check.py size [--base REF] [--head REF]  # the size alone
  dev/varka_msg_check.py flips [--base REF] [--head REF] [--this-branch | --body-file F]
                                             # the default flips of HEAD (or --head) against
                                             # REF alone, over
                                             # the description of F or of this CI run's pull
                                             # request; `pr --title` and `--number` include it
  dev/varka_msg_check.py --selftest

Exit status is the number of findings.
"""

import codecs
import contextlib
import importlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import urllib.parse
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# The merge driver's list of generated files and its docs-block reader (VARKA-554).
sys.path.insert(0, os.path.join(ROOT, "dev"))
generated = importlib.import_module("varka_generated_merge")
cpu_classes = importlib.import_module("varka_cpu_class")
TEMPLATE = os.path.join(ROOT, ".github", "PULL_REQUEST_TEMPLATE")
TITLE_LIMIT = 80

FORBIDDEN = [
    (re.compile(r"^Co-Authored-By:", re.I | re.M), "a Co-Authored-By trailer"),
    (re.compile(r"^Claude-Session:", re.I | re.M), "a Claude-Session trailer"),
    (re.compile(r"https?://claude\.ai/code\S*"), "a session link"),
    (re.compile(r"Generated with \[?Claude Code"), "the tool's default footer"),
    (re.compile("\U0001f916"), "the robot footer"),
]
GENERATED_BY = re.compile(r"^Generated-by:.*$", re.M)
GENERATED_BY_FORM = re.compile(r"^Generated-by: \S.*\(.+\)\s*$")


def attribution(text, where):
    out = []
    for pattern, what in FORBIDDEN:
        if pattern.search(text):
            out.append(f"{where}: {what}; the only attribution is one Generated-by line")
    lines = GENERATED_BY.findall(text)
    if len(lines) > 1:
        out.append(f"{where}: {len(lines)} Generated-by lines; one names every tool")
    for line in lines:
        if not GENERATED_BY_FORM.match(line):
            out.append(f"{where}: '{line.strip()}' is not 'Generated-by: <tool> (<model>)'")
    return out


SCISSORS = "# ------------------------ >8 ------------------------"


def commit_message(text, where="commit message"):
    # git drops everything below the scissors line (`git commit -v` puts the diff there) and
    # strips comment lines before it records the message; so does this.
    text = text.split(SCISSORS)[0]
    text = "\n".join(line for line in text.splitlines() if not line.startswith("#"))
    return attribution(text, where)


def headings():
    with open(TEMPLATE, encoding="utf-8") as f:
        return [line.rstrip() for line in f if line.startswith("### ")]


def prose_blocks(body):
    """Paragraphs outside code fences, as lists of lines, without lists, tables and headings."""
    block, fenced = [], False
    for line in body.splitlines():
        if line.lstrip().startswith("```"):
            fenced = not fenced
            if block:
                yield block
            block = []
            continue
        structural = re.match(r"\s*([-*+>|#]|\d+\.\s|<!--|Default run:)", line)
        if fenced or not line.strip() or structural:
            if block:
                yield block
            block = []
        else:
            block.append(line)
    if block:
        yield block


def pull_request(title, body):
    out = attribution(body, "pull request body")
    found = [line.rstrip() for line in body.splitlines() if line.startswith("### ")]
    wanted = headings()
    missing = [h for h in wanted if h not in found]
    for h in missing:
        out.append(f"pull request body: the template heading '{h}' is missing or reworded")
    if not missing and [h for h in found if h in wanted] != wanted:
        out.append("pull request body: the template's headings are out of order")
    for block in prose_blocks(body):
        # A paragraph of three or more lines all broken near one width was wrapped by hand.
        if len(block) >= 3 and all(55 <= len(line) <= 100 for line in block[:-1]):
            out.append(
                f"pull request body: a hard-wrapped paragraph ('{block[0][:40]}...'); "
                "write each paragraph on one line"
            )
            break
    if len(title) > TITLE_LIMIT:
        out.append(f"pull request title: {len(title)} characters, over {TITLE_LIMIT}")
    if re.search(r"\b(Step|Task) \d", title):
        out.append("pull request title: names a step or task; name the goal")
    why = re.search(r"^### Why are the changes needed\?\s*\n+(.*)", body, re.M)
    if why and re.match(r"\s*(Rows?|VARKA-|Tasks?|Steps?|Item)\s*[-#]?\d", why.group(1)):
        out.append(
            "pull request body: 'Why' opens with a task id or plan row; open with the reason"
        )
    return out


def from_gh(number):
    fields = "title,body,headRefOid,headRefName"
    out = subprocess.run(
        ["gh", "pr", "view", str(number), "--repo", "vecbricks/varka", "--json", fields],
        capture_output=True,
        text=True,
        check=True,
    )
    pr = json.loads(out.stdout)
    return pr["title"], pr["body"], pr["headRefOid"], pr["headRefName"]


def open_pr_of_this_branch():
    """The open pull request of vecbricks/varka whose head is this CI run's branch, or None.

    A pull_request event names it; a push build on a fork does not know its pull request, so it
    is found by the branch, as dev/varka_new_tests.py finds a fix label.
    """
    event = os.environ.get("GITHUB_EVENT_PATH")
    if event and os.path.exists(event):
        with open(event, encoding="utf-8") as f:
            pr = json.load(f).get("pull_request")
        if pr:
            return pr.get("title", ""), pr.get("body") or ""
    branch = os.environ.get("GITHUB_HEAD_REF") or os.environ.get("GITHUB_REF_NAME") or ""
    owner = (os.environ.get("GITHUB_REPOSITORY") or "/").split("/")[0]
    if not branch or not owner:
        return None
    head = urllib.parse.quote(f"{owner}:{branch}", safe=":")
    url = f"https://api.github.com/repos/vecbricks/varka/pulls?state=open&head={head}"
    req = urllib.request.Request(url, headers={"Accept": "application/vnd.github+json"})
    token = os.environ.get("GH_TOKEN") or os.environ.get("GITHUB_TOKEN")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(req, timeout=60) as resp:
        pulls = json.loads(resp.read().decode())
    return (pulls[0]["title"], pulls[0]["body"] or "") if pulls else None


def commits_in(rev_range, exclude=()):
    excluded = []
    for ref in exclude:
        ok = subprocess.run(
            ["git", "rev-parse", "--verify", "-q", ref + "^{commit}"], cwd=ROOT, capture_output=True
        )
        if ok.returncode == 0:
            excluded.append("^" + ref)
    shas = subprocess.run(
        ["git", "rev-list", "--no-merges", rev_range, *excluded],
        cwd=ROOT,
        capture_output=True,
        text=True,
        check=True,
    ).stdout.split()
    for sha in shas:
        msg = subprocess.run(
            ["git", "log", "-1", "--format=%B", sha], cwd=ROOT, capture_output=True, text=True
        ).stdout
        yield sha[:11], msg


# --- the size of a pull request (VARKA-554) ------------------------------------------------

SIZE_CAP = 1000
# Hand-written source, plans and notes, and hand-curated data; within these, the generated files
# are told apart below. A JSON, SMT-LIB or binary file never counts.
COUNTED = re.compile(r"\.(java|scala|py|sh|yml|yaml|xml|sql|properties|md|txt|tsv)$")
SOURCE = re.compile(r"\.(java|scala|py|sh|yml|yaml|xml|sql|properties)$")
# Results and golden files: the text under a results/ or benchmarks/ directory, or Spark's plan
# stability goldens; source there still counts.
RESULTS = re.compile(r"(^|/)(results|benchmarks|[^/]*-plan-stability)/")
# Not counted by the owner's word: transcribed papers and the READING notes.
EXEMPT = re.compile(r"^sql/varka/papers/|(^|/)READING_[^/]*\.md$")
# A file a tool writes says so in its first lines ("Generated by", "Generated, not written");
# a markdown or data file in its first five, past which the phrase is a plan's prose.
# "Automatically generated by" is Spark's suites' header, in any case.
GENERATED_MARK = re.compile(
    r"^\W*(<p>)?(?i:(automatically )?generated(,| by\b| with\b))|DO NOT EDIT", re.M
)
# Spark's SQL test inputs are written by hand, though one carries a golden's header.
HAND_INPUTS = re.compile(r"(^|/)sql-tests/inputs/")
# A sync merges Apache Spark's master, so its merge-base diff is upstream's work, not Varka's.
SYNC_BRANCH = "varka-sync-apache-"


def git(cwd, *args, env=None):
    # Outside this repository (the self-test's fixture) a hook's GIT_DIR or GIT_INDEX_FILE
    # would send the command into the outer repository; the fixture's environment drops them.
    if env is None and cwd != ROOT:
        env = generated.fixture_env()
    return subprocess.run(
        ["git", *args], cwd=cwd, env=env, capture_output=True, text=True, errors="replace"
    )


_ATTR_SOURCE_GIT = []  # whether this git has `--attr-source`, once asked


def attr_source_git():
    """Whether this git takes `git --attr-source=<tree>` (git 2.42's)."""
    if not _ATTR_SOURCE_GIT:
        got = re.search(r"(\d+)\.(\d+)", git(ROOT, "--version").stdout)
        _ATTR_SOURCE_GIT.append(bool(got) and tuple(map(int, got.groups())) >= (2, 42))
    return _ATTR_SOURCE_GIT[0]


def show(cwd, rev, path):
    out = git(cwd, "show", f"{rev}:{path}")
    return out.stdout if out.returncode == 0 else None


def attr_git(cwd, attrs, *args):
    """`git <args>` reading attributes from the tree `attrs` alone (None: none at all)."""
    pre = ["-c", f"core.attributesFile={os.devnull}"]
    if attrs is not None:
        if not attr_source_git():
            raise ValueError("git 2.42 or later is needed for --attr-source")
        pre = [f"--attr-source={attrs}", *pre]
    env = generated.fixture_env() if cwd != ROOT else dict(os.environ)
    env["GIT_ATTR_NOSYSTEM"] = "1"
    return git(cwd, *pre, *args, env=env)


def as_text(cwd, base, head, old, path):
    """(added, removed) of one file diffed as text whatever its bytes: `--numstat` ignores
    `--text`, so the counts are summed from the `-U0` patch's hunk headers."""
    out = attr_git(cwd, base, "diff", "--text", "-U0", "-M", base, head, "--", old, path)
    if out.returncode:
        raise ValueError(f"git diff --text failed: {out.stderr.strip()}")
    added = removed = 0
    for m in re.finditer(r"^@@ -\d+(?:,(\d+))? \+\d+(?:,(\d+))? @@", out.stdout, re.M):
        removed += int(m.group(1) or 1)
        added += int(m.group(2) or 1)
    return added, removed


def numstat(cwd, attrs, *args, ok=(0,)):
    """(added, removed) or None for a binary file, the new path and the old, per changed file
    of `git <args> --numstat -z -M`; a git exit outside `ok`, a count that is not a number, or
    output left over (git's warning that it skips an octopus merge) raises ValueError, which
    the check reports as a count it could not make. Whether a file diffs as binary is read
    from the attributes of the tree `attrs` only (None: no repository, so none), never the
    head's, the user's or the system's: a pull request's `-diff` line would hide its edit."""
    out = attr_git(cwd, attrs, *args, "--numstat", "-z", "-M")
    if out.returncode not in ok:
        raise ValueError(f"git {args[0]} failed: {out.stderr.strip()}")
    tokens, rows = out.stdout.split("\0"), []
    while len(tokens) > 1:
        added, removed, path = (tokens.pop(0).split("\t", 2) + ["", ""])[:3]
        old = path
        if not path:  # a rename: the old path, then the new
            old, path = tokens[:2]
            del tokens[:2]
        if (added, removed) == ("-", "-"):
            rows.append((None, path, old))
        elif added.isdigit() and removed.isdigit():
            rows.append(((int(added), int(removed)), path, old))
        else:
            raise ValueError(f"git {args[0]} gave {added!r} {removed!r} for {path!r}")
    if tokens and tokens[0]:
        raise ValueError(f"git {args[0]} gave {tokens[0].strip()!r}, not a count")
    return rows


def text_diff(a, b):
    """Lines added plus removed between two line lists, as git counts them."""
    with tempfile.TemporaryDirectory() as tmp:
        for name, lines in (("a", a), ("b", b)):
            with open(os.path.join(tmp, name), "w", encoding="utf-8") as f:
                f.write("".join(line + "\n" for line in lines))
        # Exit 1: they differ. Not a repository, so no tree to read attributes from.
        rows = numstat(tmp, None, "diff", "--no-index", "a", "b", ok=(0, 1))
    if any(n is None for n, _, _ in rows):
        raise ValueError("git diff --no-index read a generated block's prose as binary")
    return sum(sum(n) for n, _, _ in rows)


def exempt_why(path, text, marked):
    """Why one side of a changed file counts nothing, or None: `text` is that side's content
    (None where the file is not on it) and `marked` whether that side's attributes mark it."""
    if not COUNTED.search(path):
        return "not hand-written"
    if EXEMPT.search(path):
        return "a paper or a reading note"
    if RESULTS.search(path) and not SOURCE.search(path):
        return "results"
    if path in generated.BLOCKS:
        return None  # its prose counts, whatever a clone's info/attributes says of it
    if marked:
        return "generated"
    window = "\n".join((text or "").split("\n")[: 40 if SOURCE.search(path) else 5])
    if GENERATED_MARK.search(window) and not HAND_INPUTS.search(path):
        return "generated"
    return None


def counted_lines(row, base, head, cwd, marks):
    """(the lines of one changed file the cap counts, why it counts none, a note to print). A
    file the base has is judged by the base's path, attributes and text, so a pull request
    cannot exempt its own edit by changing them; a file new in the head by the head's."""
    n, path, old = row
    texts = [show(cwd, base, old), show(cwd, head, path)]
    if n is None and texts[0] is not None and "\0" not in texts[0] and "\0" in (texts[1] or ""):
        # A text file the head makes binary with a NUL: counted as text, by the base's rules.
        n = as_text(cwd, base, head, old, path)
    if n is None:
        return 0, "binary", None
    head_why = exempt_why(path, texts[1], path in marks[1])
    if texts[0] is None:
        note = None
        if head_why and path in marks[1] and old not in marks[0]:
            note = f"{path}: new, marked generated by attributes this pull request adds"
        return (0, head_why, note) if head_why else (sum(n), None, None)
    why = exempt_why(old, texts[0], old in marks[0])
    if why:
        return 0, why, None
    note = (
        f"{path}: exemption added by this pull request ({head_why}), counted" if head_why else None
    )
    if path in generated.BLOCKS:
        # A file with generated blocks counts its prose: both sides drop the blocks.
        a, b = (generated.hand_lines(path, t or "") for t in texts)
        if a is not None and b is not None:
            return text_diff(a, b), None, note
    return sum(n), None, note


def marked(cwd, rev, paths):
    """The `paths` that `rev`'s attributes mark generated: git's reading, or the hand reading
    of `generated.ATTRIBUTES` where this git cannot read attributes at a revision."""
    env = None if cwd == ROOT else generated.fixture_env()
    got = generated.git_generated(paths, rev, cwd, env)
    if got is None:
        rules = generated.attribute_rules(lambda path: show(cwd, rev, path))
        got = {p for p in paths if generated.is_generated(p, rules)}
    return got


def size_rows(base, head, cwd, rows=None):
    """((counted, changed, path, why) per changed file of head against base, the notes to
    print); `rows` gives the changed files where they are not `base..head`'s diff."""
    rows = numstat(cwd, base, "diff", base, head) if rows is None else rows
    marks = (marked(cwd, base, [r[2] for r in rows]), marked(cwd, head, [r[1] for r in rows]))
    out, notes = [], []
    for row in rows:
        c, why, note = counted_lines(row, base, head, cwd, marks)
        out.append((c, sum(row[0] or (0,)), row[1], why))
        notes += [note] if note else []
    return out, notes


def apache_ref(cwd):
    """Apache Spark's master: the CI step's fetched ref, or a remote of apache/spark."""
    if git(cwd, "rev-parse", "-q", "--verify", "refs/apache/master").returncode == 0:
        return "refs/apache/master"
    for remote in git(cwd, "remote").stdout.split():
        url = git(cwd, "remote", "get-url", remote).stdout.strip()
        if re.search(r"github\.com[:/]apache/spark(\.git)?$", url):
            return f"{remote}/master"
    return None


def sync_commits(base, head, cwd):
    """A sync's own commits, its merges included, or None when base..head merges no commit of
    Apache Spark's master; raises ValueError when there is no Apache Spark master to tell."""
    apache = apache_ref(cwd)
    if not apache:
        raise ValueError("no Apache Spark master to check the sync's merge against")
    for merge in git(cwd, "rev-list", "--merges", f"{base}..{head}").stdout.split():
        parents = git(cwd, "rev-list", "--parents", "-n1", merge).stdout.split()[1:]
        if any(git(cwd, "merge-base", "--is-ancestor", p, apache).returncode == 0 for p in parents):
            out = git(cwd, "rev-list", f"{base}..{head}", "--not", apache)
            return out.stdout.split()
    return None


def own_rows(commit, cwd):
    """A sync's commit against its first parent, or a merge's own changes: its conflict
    resolutions and any edit made in it, the merge against git's automatic merge of its
    parents (`--remerge-diff`, git 2.36's)."""
    parents = len(git(cwd, "rev-list", "--parents", "-n1", commit).stdout.split()) - 1
    if parents > 2:
        raise ValueError(f"{commit} is an octopus merge, which --remerge-diff cannot replay")
    if parents < 2:
        return size_rows(f"{commit}^", commit, cwd)
    rows = numstat(cwd, f"{commit}^1", "show", "--remerge-diff", "--format=", commit)
    return size_rows(f"{commit}^1", commit, cwd, both_parents_rows(commit, cwd, rows))


def both_parents_rows(merge, cwd, rows):
    """`rows`, a merge's `--remerge-diff` counts, each cut to the lines of the merge that
    differ from both parents (VARKA-588): a conflict resolved by keeping one side, hunk by
    hunk, counts nothing, though `--remerge-diff` counts the other side and the markers,
    while a line written by hand matches neither parent and counts in full. The combined
    diff (`--cc`) shows those lines as `++` and `--`, and leaves out a file in which every
    hunk equals one parent or the other, which so counts nothing. A binary row keeps its
    None. The rule cannot tell a side kept from work dropped: a merge that deletes lines or a
    file only one parent has counts them as nothing, as it would count a conflict kept whole."""
    out = attr_git(
        cwd, f"{merge}^1", "show", "--cc", "-U0", "--no-color", "--no-ext-diff", "--format=", merge
    )
    if out.returncode:
        raise ValueError(f"git show --cc failed: {out.stderr.strip()}")
    both, path, in_hunk = {}, None, False
    for line in out.stdout.split("\n"):
        if line.startswith("diff --cc "):
            path, in_hunk = unquote(line[len("diff --cc ") :]), False
            both[path] = [0, 0]
        elif line.startswith("@@@ "):
            in_hunk = True
        elif in_hunk:
            if line.startswith("++"):
                both[path][0] += 1
            elif line.startswith("--"):
                both[path][1] += 1
    cut = []
    for n, path, old in rows:
        if n is not None:
            mine = both.get(path, [0, 0])
            n = tuple(mine) if sum(mine) < sum(n) else n
        cut.append((n, path, old))
    return cut


def unquote(path):
    """A path as git prints it in a patch header: as is, or C-quoted in double quotes when it
    holds a quote, a backslash or a control character (`core.quotePath` also quotes any byte
    past ASCII, as an octal escape)."""
    if not (len(path) > 1 and path[0] == path[-1] == '"'):
        return path
    return codecs.escape_decode(path[1:-1].encode("utf-8"))[0].decode("utf-8", "replace")


def pr_size(base, head="HEAD", cwd=ROOT, branch=None):
    """(findings, the line to print, notes): the counted size of head against base."""
    if git(cwd, "rev-parse", f"{base}^{{commit}}").stdout == git(cwd, "rev-parse", head).stdout:
        return [], "pull request size: the head is its base; nothing to count", []
    # Both revisions in the line: a count read from a gate's log is of the head the gate ran on,
    # which a later commit leaves behind (#1847's gate printed 76, its pull request 90).
    short = [git(cwd, "rev-parse", "--short=11", r).stdout.strip() for r in (head, base)]
    where = f"in {short[0]} against {short[1]}"
    own = None
    if branch and branch.startswith(SYNC_BRANCH):
        own = sync_commits(base, head, cwd)
    if own is None:
        rows, notes = size_rows(base, head, cwd)
    else:  # each of the sync's own commits, merges by their own changes; the rest is upstream's
        rows, notes = [], []
        for c in own:
            r, n = own_rows(c, cwd)
            rows, notes = rows + r, notes + n
        where = (
            f"in the {len(own)} commit(s) of sync {branch} up to {short[0]} that are not "
            "Apache Spark's"
        )
    count, total = sum(r[0] for r in rows), sum(r[1] for r in rows)
    if count < SIZE_CAP:
        line = f"pull request size: {count} counted lines of {total} changed {where}"
        return [], line + f", under the cap of {SIZE_CAP}", notes
    top = ", ".join(f"{p} ({c})" for c, _, p, _ in sorted(rows, reverse=True)[:5] if c)
    return (
        [
            f"pull request size: {count} counted lines {where} ({total} changed in all), at or "
            f"over the cap of {SIZE_CAP}; the largest: {top}; split it into pull requests under "
            "the cap"
        ],
        None,
        notes,
    )


def default_base(head="HEAD", cwd=ROOT):
    env = os.environ.get("VARKA_DIFF_BASE")
    if env:
        return env
    out = git(cwd, "merge-base", head, "origin/master")
    return out.stdout.strip() if out.returncode == 0 else None


def size_findings(base, head="HEAD", branch=None, cwd=ROOT):
    """pr_size for a run of this script: the base found, the line printed."""
    base = base or default_base(head, cwd)
    if not base:
        return ["pull request size: no merge base with origin/master; name one with --base"]
    # VARKA_DIFF_HEAD is the run's own branch head, checked out merged with master (VARKA-590).
    if head in ("HEAD", os.environ.get("VARKA_DIFF_HEAD")) and not branch:
        branch = os.environ.get("GITHUB_HEAD_REF") or os.environ.get("GITHUB_REF_NAME")
        branch = branch or git(cwd, "rev-parse", "--abbrev-ref", "HEAD").stdout.strip()
    branch = branch or head  # `size --head X`: a branch named X may be a sync
    try:
        findings, line, notes = pr_size(base, head, cwd, branch)
    except ValueError as e:
        return [f"pull request size: could not count {base}..{head}: {e}"]
    for note in notes:
        print(f"pull request size: {note}")
    if line:
        print(line)
    return findings


def size_selftest():
    """pr_size over a temporary repository: (name, got, want) cases."""
    with tempfile.TemporaryDirectory() as tmp:
        env = generated.fixture_env()

        def run(*args):
            subprocess.run(args, cwd=tmp, env=env, check=True, capture_output=True)

        def write(rel, text, mode="w"):
            os.makedirs(os.path.dirname(os.path.join(tmp, rel)) or tmp, exist_ok=True)
            with open(os.path.join(tmp, rel), mode) as f:
                f.write(text)

        def commit():
            run("git", "add", "-A")
            run("git", "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "c")
            return git(tmp, "rev-parse", "HEAD").stdout.strip()

        def lines(k, tag="x"):
            return "".join(f"{tag} {i}\n" for i in range(k))

        def block(name, body):
            return f"<!-- BEGIN generated {name} -->\n{body}<!-- END generated {name} -->\n"

        run("git", "init", "-q", "-b", "main")
        attrs = "/types.tsv merge=varka-generated\n/matrix/*seconds.tsv linguist-generated\n"
        write("sql/varka/.gitattributes", attrs)
        write("A.java", lines(10))
        write("b.py", lines(30))
        write("D.scala", lines(6, "d"))
        write("old.md", lines(5, "o"))
        write(generated.DOCS, "prose\n-- x\n" + block("coverage table", lines(20)) + "tail\n")
        write("SKILLS.md", block("contents", lines(3)) + "prose\n")
        write("sql/varka/coverage/r.md", "# r\n\nGenerated by a tool.\n" + lines(3))
        write("Hand.java", lines(4))
        write("sql/varka/matrix/hand.tsv", lines(4))
        write("moved.md", lines(4))
        write("Turned.txt", lines(5, "t"))
        base = commit()
        expect = {
            "A.java": 5,  # 5 added
            "c.py": 2,  # renamed from b.py with one line edited
            "D.scala": 6,  # deleted
            "old.md": 5,  # a deleted markdown file
            "sql/varka/types.tsv": 0,  # on the merge driver's list, though a .tsv
            "sql/varka/matrix/seconds.tsv": 0,  # linguist-generated
            "sql/varka/matrix/skips.tsv": 4,  # hand-curated data
            "notes.txt": 4,
            generated.DOCS: 2,  # its prose; its block's rows are not counted
            "SKILLS.md": 9,  # an edited END marker: the whole file, not its prose's 3
            "notes.md": 6,  # a marker not BLOCKS names is prose
            "sql/varka/coverage/r.md": 0,  # a report that says a tool wrote it
            "Gen.java": 0,  # "Generated, not written" past a licence header
            "sql/varka/plans/m8/results/r.md": 0,
            "sql/varka/plans/m8/results/R/S.java": 7,  # source under results/
            "sql/varka/papers/p.md": 0,
            "sql/varka/plans/m8/READING_X.md": 0,
            "data.txt": 0,  # binary
            # The head cannot exempt a file the base has: a header it adds, an attribute line
            # it adds, a move into results/. A file new in the head is read by the head's.
            "Hand.java": 9,
            "sql/varka/matrix/hand.tsv": 2,
            "sql/varka/plans/m8/results/moved.md": 2,
            "sql/varka/gen/a.txt": 0,
            "sql/core/src/test/resources/c/map.md": 0,  # Spark's "Automatically generated by"
            "sql/core/src/test/resources/sql-tests/inputs/e.sql": 3,  # a hand input, so headed
            "Turned.txt": 1,  # a text file the head makes binary with a NUL: counted as text
        }
        write("A.java", lines(15))
        os.rename(os.path.join(tmp, "b.py"), os.path.join(tmp, "c.py"))
        write("c.py", "edited\n" + lines(30)[4:])
        os.remove(os.path.join(tmp, "D.scala"))
        os.remove(os.path.join(tmp, "old.md"))
        for path in ("sql/varka/types.tsv", "sql/varka/matrix/seconds.tsv"):
            write(path, lines(40))
        write("sql/varka/matrix/skips.tsv", lines(4, "s"))
        write("notes.txt", lines(4, "n"))
        write(generated.DOCS, "prose!\n-- x\n" + block("coverage table", lines(20, "y")) + "tail\n")
        skills = block("contents", lines(3, "y")).replace("END generated c", "END generated C")
        write("SKILLS.md", skills)
        write("notes.md", "<!-- BEGIN generated coverage table -->\n" + lines(5))
        write("sql/varka/coverage/r.md", "# r\n\nGenerated by a tool.\n" + lines(10))
        write("Gen.java", lines(20) + " * <p>Generated, not written: a suite.\n" + lines(50))
        write("sql/varka/plans/m8/results/r.md", lines(9))
        write("sql/varka/plans/m8/results/R/S.java", lines(7, "j"))
        write("sql/varka/papers/p.md", lines(8))
        write("sql/varka/plans/m8/READING_X.md", lines(8))
        write("data.txt", b"\0\1\2" * 40, "wb")
        write("Hand.java", "// DO NOT EDIT\n" + lines(4, "h"))
        write("sql/varka/matrix/hand.tsv", lines(3) + "e\n")
        write("sql/varka/.gitattributes", attrs + "/matrix/hand.tsv linguist-generated\n")
        write("sql/varka/.gitattributes", "/gen/*.txt linguist-generated=true\n", "a")
        os.rename(
            os.path.join(tmp, "moved.md"), os.path.join(tmp, "sql/varka/plans/m8/results/moved.md")
        )
        write("sql/varka/plans/m8/results/moved.md", lines(3) + "e\n")
        write("sql/varka/gen/a.txt", lines(6))
        write("sql/core/src/test/resources/c/map.md", "<!-- Automatically generated by S -->\n")
        hand_input = "-- Automatically generated by SQLQueryTestSuite\nSELECT 1;\nSELECT 2;\n"
        write("sql/core/src/test/resources/sql-tests/inputs/e.sql", hand_input)
        write("Turned.txt", "\0\n" + lines(5, "t"))
        write(".gitattributes", "*.java -diff\n")  # the head's: A.java still diffs as text
        head = commit()
        rows, notes = size_rows(base, head, tmp)
        got = {r[2]: r[0] for r in rows}
        # The user's attributes file does not change a count: it marks the TSVs binary here.
        xdg = os.path.join(tmp, ".git", "xdg")
        os.makedirs(os.path.join(xdg, "git"))
        with open(os.path.join(xdg, "git", "attributes"), "w") as f:
            f.write("*.tsv binary\n*.java -diff\n")
        saved = dict(os.environ)
        os.environ["XDG_CONFIG_HOME"] = xdg
        try:
            user_attrs = {r[2]: r[0] for r in size_rows(base, head, tmp)[0]}
        finally:
            os.environ.clear()
            os.environ.update(saved)
        user_attrs = {p: (c, got[p]) for p, c in user_attrs.items() if c != got[p]}
        added = sorted(n.split(":")[0] for n in notes if "exemption added" in n)
        hand_tsv, moved = "sql/varka/matrix/hand.tsv", "sql/varka/plans/m8/results/moved.md"
        new_marked = [n.split(":")[0] for n in notes if "new, marked" in n]
        under = pr_size(base, head, tmp)
        # A BEGIN that never closes: the whole file counts, not only the line before it.
        write(generated.DOCS, "prose\n<!-- BEGIN generated verification counts -->\n" + lines(50))
        lone_head = commit()
        lone = {r[2]: r for r in size_rows(head, lone_head, tmp)[0]}[generated.DOCS]
        # A gate's count and a later one of the same branch differ by the commits between them,
        # as #1847's 76 and 90 did; each line names the head it counted.
        later = pr_size(base, lone_head, tmp)
        heads = [git(tmp, "rev-parse", "--short=11", h).stdout.strip() for h in (head, lone_head)]
        named_heads = [under[1], later[1]]
        if (
            f"in {heads[0]} against" in (under[1] or "")
            and f"in {heads[1]} against" in (later[1] or "")
            and under[1].split(" counted")[0] != later[1].split(" counted")[0]
        ):
            named_heads = []
        write("Big.scala", lines(SIZE_CAP))
        over = pr_size(base, commit(), tmp)
        # A sync: a commit of its own, Apache Spark's master merged with a conflict in A.java
        # and one in a generated file, then one more commit of its own.
        seconds, a_java = "sql/varka/matrix/seconds.tsv", lines(10).replace("x 5", "{} 5")
        # Five more conflicts, in files Apache Spark's master had before the sync began.
        k_java = lines(10).replace("x 3", "{} 3")
        h_java = lines(10).replace("x 7", "{} 7")
        run("git", "checkout", "-q", "-b", "apache", base)
        quoted = 'q"x.java'  # a name git C-quotes in a patch header
        for name in ("K.java", "H.java", "Both.java", quoted):
            write(name, lines(10))
        write("Gone.java", lines(8, "g"))  # unlike Both.java, so no rename pairs them
        upstream_had = commit()
        write("Up.java", lines(2000))
        write("A.java", a_java.format("a"))
        write(seconds, lines(3, "a"))
        write("K.java", k_java.format("a").replace("x 9", "a 9"))  # 9 merges cleanly
        write(quoted, a_java.format("a"))
        write("H.java", h_java.format("a"))
        os.remove(os.path.join(tmp, "Gone.java"))
        write("Both.java", lines(10).replace("x 0", "a 0"))
        run("git", "update-ref", "refs/apache/master", commit())
        run("git", "checkout", "-q", "-b", SYNC_BRANCH + "1", upstream_had)
        write("A.java", a_java.format("s"))  # 2 lines
        write(seconds, lines(3, "s"))
        write("K.java", k_java.format("s"))  # 2 lines each
        write(quoted, a_java.format("s"))
        write("H.java", h_java.format("s"))
        write("Both.java", lines(10).replace("x 9", "s 9"))
        commit()
        git(tmp, "-c", "user.name=t", "-c", "user.email=t@t", "merge", "-q", "apache")
        # The resolutions: A.java's one line written by hand (--remerge-diff, which counts
        # the conflict's markers and both sides, gives 6) and the generated file's none;
        # K.java keeps the sync's side of its conflict and Apache Spark's clean hunk, so it
        # equals neither parent but each hunk equals one, and Gone.java, which Apache Spark
        # deleted, is restored as the sync had it, both nothing; H.java's conflict is
        # rewritten as four lines of hand, counted in full; Both.java, which both parents
        # have, the merge deletes: the 8 lines the parents share; q"x.java, as A.java, 1.
        write("A.java", a_java.format("r"))
        write(seconds, lines(3, "r"))
        write("K.java", k_java.format("s").replace("x 9", "a 9"))
        write(quoted, a_java.format("r"))
        write("H.java", h_java.replace("{} 7\n", lines(4, "h")))
        write("Gone.java", lines(8, "g"))
        os.remove(os.path.join(tmp, "Both.java"))
        merge = commit()
        merged = {p: c for c, _, p, _ in own_rows(merge, tmp)[0]}
        remerged = {
            r[1]: sum(r[0])
            for r in numstat(tmp, None, "show", "--remerge-diff", "--format=", merge)
        }
        write("Own.java", lines(3))
        sync_head = commit()
        saved = dict(os.environ)
        os.environ.update(GITHUB_HEAD_REF="", GITHUB_REF_NAME=SYNC_BRANCH + "1")
        try:
            sync = size_findings(base, "HEAD", cwd=tmp)
            # CI names the branch's head by id where the checkout is merged with master.
            os.environ["VARKA_DIFF_HEAD"] = sync_head
            printed = io.StringIO()
            with contextlib.redirect_stdout(printed):
                size_findings(base, sync_head, cwd=tmp)
            by_id = [] if "of sync " in printed.getvalue() else [printed.getvalue()]
            sync_line = pr_size(base, sync_head, tmp, SYNC_BRANCH + "1")[1] or ""
            sync_short = git(tmp, "rev-parse", "--short=11", sync_head).stdout.strip()
        finally:
            os.environ.clear()
            os.environ.update(saved)
        # An octopus merge, which --remerge-diff cannot replay, is a count not made.
        for name in ("o1", "o2"):
            run("git", "checkout", "-q", "-b", name, sync_head)
            write(f"{name}.java", lines(2))
            commit()
        run("git", "checkout", "-q", SYNC_BRANCH + "1")
        write("o3.java", lines(2))
        commit()
        run("git", "-c", "user.name=t", "-c", "user.email=t@t", "merge", "-q", "o1", "o2")
        octopus = git(tmp, "rev-parse", "HEAD").stdout.strip()
        octopus_counted = []
        for bad in (
            lambda: own_rows(octopus, tmp),
            lambda: numstat(tmp, None, "show", "--remerge-diff", "--format=", octopus),
        ):
            try:
                octopus_counted.append(bad())
            except ValueError:
                pass
        octopus_sync = size_findings(base, octopus, SYNC_BRANCH + "1", tmp)
        octopus_sync = [] if "could not count" in "".join(octopus_sync) else [octopus_sync]
        # The name alone, with no merge of Apache Spark's master, is counted as any change.
        named = pr_size(base, head, tmp, SYNC_BRANCH + "2")
        # A count git does not give as numbers, or a failed git, is a count not made.
        unreadable = []
        for bad in (
            lambda: text_diff(["\0"], []),
            lambda: numstat(tmp, None, "diff", "no-such-rev"),
        ):
            try:
                unreadable.append(bad())
            except ValueError:
                pass
        not_counted = size_findings("no-such-rev", "HEAD", cwd=tmp)
        not_counted = [] if "could not count" in "".join(not_counted) else [not_counted]
    # #1427's first merge, the shape row 588 was written from: 1335 lines by --remerge-diff,
    # 52 that differ from both parents. #1427 was squashed, so the merge is in a clone that
    # fetched its branch, varka-sync-apache-1109, and not in CI's; elsewhere the case passes.
    pin = "8149ab82419d6224c57298d8f2630ef8b9c97535"
    pinned = []
    if git(ROOT, "merge-base", f"{pin}^1", f"{pin}^2").returncode == 0:
        try:
            pinned = sum(c for c, _, _, _ in own_rows(pin, ROOT)[0])
            pinned = [] if pinned == 52 else [pinned]
        except ValueError as e:
            pinned = [str(e)]
    merge_want = {
        "A.java": 1,
        "K.java": 0,
        "H.java": 4,
        "Gone.java": 0,
        "Both.java": 8,
        'q"x.java': 1,
        "sql/varka/matrix/seconds.tsv": 0,
    }
    wrong = {p: (got.get(p), c) for p, c in expect.items() if got.get(p) != c}
    return [
        ("each file's counted lines", [wrong] if wrong else [], 0),
        ("the user's attributes file changes no count", [user_attrs] if user_attrs else [], 0),
        ("a pull request under the cap", under[0], 0),
        ("each count names the head it counted", named_heads, 0),
        ("an unclosed BEGIN counts the file", [] if lone[0] == lone[1] > 50 else [lone], 0),
        ("a pull request at the cap", over[0], 1),
        ("the largest file named", [] if f"Big.scala ({SIZE_CAP})" in over[0][0] else [1], 0),
        ("a sync read from GITHUB_REF_NAME", sync, 0),
        ("... and with its head named by id", by_id, 0),
        (
            "a sync counts its own commits",
            [] if "27 counted lines" in sync_line else [sync_line],
            0,
        ),
        ("... its merge's among them", [] if "3 commit(s)" in sync_line else [sync_line], 0),
        (
            "... up to the head it counted",
            [] if f"up to {sync_short} that" in sync_line else [sync_line],
            0,
        ),
        ("#1427's merge counts 52 lines", pinned, 0),
        (
            "a merge counts the lines that differ from both parents",
            [] if merged == merge_want else [merged],
            0,
        ),
        (
            "... where --remerge-diff counts more",
            [] if remerged.get("K.java") and remerged.get("Gone.java") else [remerged],
            0,
        ),
        ("exemptions the head adds", [] if added == ["Hand.java", hand_tsv, moved] else added, 0),
        (
            "a new file the head marks",
            [] if new_marked == ["sql/varka/gen/a.txt"] else new_marked,
            0,
        ),
        ("a sync branch with no sync merge", named[0], 0),
        ("... counted as any change", [] if named[1] == under[1] else [named[1]], 0),
        ("a count git cannot give raises", unreadable, 0),
        ("... and is a finding", not_counted, 0),
        ("an octopus merge raises", octopus_counted, 0),
        ("... and in a sync is a finding", octopus_sync, 0),
    ]


# --- a flipped emit option names its runs (VARKA-805) --------------------------------------

VARKA_JAVA = "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
OPTION_JAVA = VARKA_JAVA + "VarkaEmitOption.java"
BUDGET_JAVA = VARKA_JAVA + "VarkaEmitBudget.java"
OPTIONS_JAVA = VARKA_JAVA + "VarkaEmitOptions.java"
ISAS = ("avx2", "avx512", "w128", "arm")
JAVA_SKIP = re.compile(r""""(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|(//[^\n]*|/\*.*?\*/)""", re.S)
OPTION_NEW = re.compile(r"\s*new\s+(?:Flag|Count|Choice)\s*(?:<[^<>()]*>)?\s*\(")
RUN_PATH = re.compile(r"sql/.+/benchmarks/[^/]+-results\.txt")


def uncommented(java):
    return JAVA_SKIP.sub(lambda m: " " if m.group(1) else m.group(0), java)


def arguments(java, start):
    """The parts, split at its own commas, of the bracketed list that opens before `start`."""
    parts, depth, last, i = [], 0, start, start
    while i < len(java):
        c = java[i]
        if c in "\"'":
            i = JAVA_SKIP.match(java, i).end()
            continue
        if c in "([{":
            depth += 1
        elif c in ")]}" and depth:
            depth -= 1
        elif c == ")":
            return [p for p in parts + [java[last:i]] if p.strip()]
        elif c == "," and not depth:
            parts.append(java[last:i])
            last = i + 1
        i += 1
    raise ValueError("an unclosed bracket")


def budget_value(name, constants, seen=()):
    """The initializer of VarkaEmitBudget's `name`, with the constants it names put in."""
    if name not in constants or name in seen:
        raise ValueError(f"cannot resolve VarkaEmitBudget.{name}")
    return re.sub(
        r"\b[A-Z][A-Z0-9_]*\b",
        lambda m: budget_value(m.group(0), constants, seen + (name,))
        if m.group(0) in constants
        else m.group(0),
        constants[name],
    )


def record_default(name, options_java):
    """What `VarkaEmitOptions.DEFAULTS` sets for `name`, a flag's literal."""
    chain = re.search(r"\bDEFAULTS\s*=\s*new\s+Builder\(\)([^;]*);", uncommented(options_java))
    value = chain and re.search(rf"\.{name}\(\s*(true|false)\s*\)", chain.group(1))
    if not value:
        raise ValueError(f"cannot resolve VarkaEmitOptions.DEFAULTS.{name}()")
    return value.group(1)


def emit_options(option_java, budget_java, options_java=""):
    """{name: (kind, default's text, default's value)} of VarkaEmitOption.TABLE. It fails
    closed: an entry it cannot read, or an option built outside the table, raises."""
    java = uncommented(option_java)
    table = re.search(r"\bTABLE\s*=\s*List\.of\(", java)
    if not table:
        raise ValueError("no `TABLE = List.of(`")
    declared = re.findall(r"\bstatic final int (\w+)\s*=\s*([^;]+);", uncommented(budget_java))
    constants = {name: " ".join(init.split()) for name, init in declared}
    out = {}
    entries = arguments(java, table.end())
    for entry in entries:
        new = OPTION_NEW.match(entry)
        args = [" ".join(a.split()) for a in arguments(entry, new.end())] if new else []
        at = 3 if len(args) > 3 and args[2].endswith(".class") else 2
        if len(args) <= at or not re.fullmatch(r'"\w+"', args[0]) or args[0][1:-1] in out:
            raise ValueError(f"cannot read the entry '{' '.join(entry.split())[:60]}'")
        # A default read from the record's defaults is the literal it sets there.
        args[at] = re.sub(
            r"\bVarkaEmitOptions\.DEFAULTS\.(\w+)\(\)",
            lambda m: record_default(m.group(1), options_java),
            args[at],
        )
        value = re.sub(
            r"\bVarkaEmitBudget\.(\w+)", lambda m: budget_value(m.group(1), constants), args[at]
        )
        out[args[0][1:-1]] = (
            entry.split("new", 1)[1].split("(")[0].split("<")[0].strip(),
            args[at],
            value,
        )
    built = len(re.findall(r"\bnew\s+(?:Flag|Count|Choice)\s*(?:<[^<>()]*>)?\s*\(", java))
    if built != len(out):
        raise ValueError(f"{built} options are built and the table holds {len(out)}")
    return out


def default_flips(base, head):
    """[(option, what changed)] between two readings of `emit_options`."""
    out = []
    for name, (kind, text, value) in head.items():
        if name not in base:
            if kind == "Flag" and text != "false":
                out.append((name, f"a new flag, {text}"))
        elif base[name][1] != text:
            out.append((name, f"{base[name][1]} -> {text}"))
        elif base[name][2] != value:
            out.append((name, f"{text}: {base[name][2]} -> {value}"))
    return out


def class_isa(cls):
    """The instruction set of a `varka_cpu_class` slug at that class's own vector width; None
    for the laptop, an unknown CPU or a listed one at another width."""
    if cls in ("epyc7763", "epyc9v74"):
        return "avx2"
    if cls in ("epyc9v45", "epyc9v74avx512") or "xeon" in (cls or ""):
        return "avx512"
    # An unlisted Neoverse has a class of its own, and is Arm all the same.
    return "arm" if cls == "arm" or (cls or "").startswith("neoverse") else None


def run_isa(path, provenance):
    """(the instruction set a results file was measured on, None), or (None, why not)."""

    def line(key):
        m = re.search(rf"^{key}:[ \t]*(.*)$", provenance, re.M)
        return m.group(1).strip() if m else ""

    name = os.path.basename(path)
    if re.search(r"-arm(?=[-.])", name):
        return "arm", None
    sizes = re.findall(r"MaxVectorSize=(\d+)", line("inputs"))
    if "-128bit" in name or sizes[-1:] == ["16"]:
        return "w128", None
    vector = re.search(r"MaxVectorSize=(\d+)", line("vector"))
    default = int(vector.group(1)) if vector else None
    cls = cpu_classes.cpu_class(line("cpu"), default) or ""
    # The class of the machine at the width its JVM picks; the run may have narrowed it.
    host = class_isa(re.sub(r"vec\d+$", "", cls))
    if host is None:
        return None, "names no CPU of a known class (a 9V74 needs a `vector:` line)"
    if host == "arm":
        return host, None
    avx = re.findall(r"UseAVX=(\d+)", line("inputs"))
    if avx and int(avx[-1]) < (3 if host == "avx512" else 2):
        return None, f"ran an {host} machine with UseAVX={avx[-1]}, which measures neither"
    width = 32 if "-256bit" in name else int(sizes[-1]) if sizes else default
    if host == "avx512" and width not in (None, 64):
        return None, f"ran an AVX-512 machine at {width * 8} bits, which measures neither"
    return host, None


def table_problem(path, isa, text, provenance):
    """Why a table of the results file is not of the claimed set, or None: a file spliced from
    several runs has a CPU for each table, and its provenance names only one of them."""
    wanted = ("avx2", "avx512") if isa == "w128" else (isa,)
    for section, table, cls in cpu_classes.tables(text, path, provenance):
        # A 128-bit run is one on either x86 set, and a 9V74 table has no class without the
        # width: the run's own class was judged above.
        if isa == "w128":
            cls = re.sub(r"vec\d+$", "", cls) if cls else "epyc7763"
        if class_isa(cls) not in wanted:
            found = cls or "of no known class"
            return f"holds a table of another class ({found}: '{table}' of '{section}')"
    return None


def run_problem(path, isa, read):
    """Why `path` is no committed runner run of `isa`, or None. `read` gives a head's file."""
    if not RUN_PATH.fullmatch(path):
        return "is not sql/<module>/benchmarks/<name>-results.txt"
    text = read(path)
    if text is None:
        return "is not at the head"
    provenance = read(path[: -len("-results.txt")] + "-provenance.txt")
    if provenance is None:
        return "has no -provenance.txt beside it"
    if not re.search(r"^where:.*GitHub-hosted runner", provenance, re.M):
        return "has no `where:` line naming a GitHub-hosted runner"
    found, why = run_isa(path, provenance)
    if found is None:
        return why
    if found != isa:
        return f"was measured on {found}, not {isa}"
    return table_problem(path, isa, text, provenance)


def run_lines(body):
    """The words of each `Default run:` line outside code blocks and comments."""
    fenced = False
    for line in re.sub(r"<!--.*?-->", "", body, flags=re.S).splitlines():
        if line.lstrip().startswith(("```", "~~~")):
            fenced = not fenced
        elif not fenced and line.startswith("Default run:"):
            yield line[len("Default run:") :].split(None, 2)


def default_run_findings(flipped, body, changed, read):
    """The findings on `body` for the flipped options; `changed` is the pull request's files."""
    out, lines = [], list(run_lines(body))
    for words in lines:
        if len(words) < 3 or words[1] not in ISAS or words[2].strip() == "unchanged:":
            out.append(
                f"pull request body: 'Default run: {' '.join(words)}' is not '<option> "
                "<avx2|avx512|w128|arm> <results file>' or '... unchanged: <reason>'"
            )
    for name, what in flipped:
        mine = [w for w in lines if len(w) == 3 and w[0] == name and w[1] in ISAS]
        said = f"pull request body: {name}'s default changes ({what})"
        missing = [isa for isa in ISAS if isa not in [w[1] for w in mine]]
        if missing:
            out.append(f'{said} and no "Default run:" line covers {", ".join(missing)}')
        for isa in ISAS:
            if [w[1] for w in mine].count(isa) > 1:
                out.append(f'{said}: two "Default run:" lines cover {isa}')
        paths = []
        for _, isa, value in mine:
            if not value.startswith("unchanged:"):
                paths.append(value.strip().strip("`"))
                problem = run_problem(paths[-1], isa, read)
                if problem:
                    out.append(f"{said}: {paths[-1]} {problem}")
        if mine and not set(paths) & changed:
            out.append(f"{said}: no line names a results file this pull request adds or changes")
    return out


def changed_defaults(base, head="HEAD", cwd=ROOT):
    """(the default flips of head against base, the findings of a table it could not read)."""
    if not base:
        return [], ["default flips: no merge base to compare with; name one with --base"]
    tables = []
    for rev in (base, head):
        if git(cwd, "rev-parse", "-q", "--verify", f"{rev}^{{commit}}").returncode:
            return [], [f"default flips: {rev} is not a commit here"]
        option = show(cwd, rev, OPTION_JAVA)
        if option is None and not tables:
            return [], []  # no emit options at the base: nothing can flip
        try:
            budget = show(cwd, rev, BUDGET_JAVA) or ""
            tables.append(emit_options(option or "", budget, show(cwd, rev, OPTIONS_JAVA) or ""))
        except (ValueError, AttributeError) as e:
            return [], [f"default flips: cannot read the emit options of {rev}: {e}"]
    return default_flips(*tables), []


def flip_findings(base, body, head="HEAD", cwd=ROOT):
    flipped, findings = changed_defaults(base, head, cwd)
    if not flipped:
        return findings
    diff = git(cwd, "diff", "--name-only", "--no-renames", "-z", base, head)
    if diff.returncode:
        return [f"default flips: git diff failed: {diff.stderr.strip()}"]
    changed = set(diff.stdout.split("\0"))
    return default_run_findings(flipped, body, changed, lambda path: show(cwd, head, path))


def flips_command(argv):
    """`flips`: CI's own step. Unlike `pr --this-branch`, a failed read of the pull request is
    a finding when a default flips."""
    this_branch = "--this-branch" in argv
    rest = [a for a in argv if a != "--this-branch"]
    opts = dict(zip(rest[::2], rest[1::2]))
    base = opts["--base"] if "--base" in opts else default_base()
    # A run of master has no change to read, and checkout-and-sync may find it no base; the
    # size cap step skips it too.
    master = os.environ.get("GITHUB_REF_NAME") == "master"
    if not base and master and os.environ.get("GITHUB_EVENT_NAME") != "pull_request":
        print("default flips: a run of master has no change to read")
        return []
    head = opts.get("--head", "HEAD")
    flipped, findings = changed_defaults(base, head)
    if flipped:
        body = None
        if "--body-file" in opts:
            with open(opts["--body-file"], encoding="utf-8") as f:
                body = f.read()
        elif this_branch:
            try:
                pr = open_pr_of_this_branch()
                if pr is None:
                    print("default flips: no open pull request for this branch yet")
                    return []
                body = pr[1]
            except (OSError, ValueError) as e:
                findings = [f"default flips: could not read the pull request ({e})"]
        for name, what in flipped:
            print(f"default flips: {name} ({what})")
        if body is not None:
            findings = flip_findings(base, body, head)
        elif not findings:
            findings = ["default flips: no description to check; --this-branch or --body-file"]
    elif not findings:
        print(f"default flips: none against {base}")
    return findings


def flips_selftest():
    """(name, findings, how many) cases over in-memory tables, files and descriptions."""

    def table(*entries, budget="16"):
        options = emit_options(
            f"List<X> TABLE = List.of({', '.join(entries)});",
            f"static final int GROUP = {budget};",
        )
        return options

    def flag(name, on):
        return f'new Flag("{name}", Reason.MACHINE, {on}, O::{name}, B::{name}) // , "(\n'

    count = 'new Count("budget", Reason.KNOB, VarkaEmitBudget.GROUP, g, s, List.of(1, 2))'
    choice = 'new Choice<>("form", Reason.MACHINE, F.class, F.{}, g, s, new Tag("a)="))'
    before = table(flag("a", "false"), count, choice.format("OLD"))

    def flipped(*entries, budget="16"):
        return [n for n, _ in default_flips(before, table(*entries, budget=budget))]

    def unread(java):
        try:
            emit_options(java, "")
        except (ValueError, AttributeError):
            return []
        return [java]

    same = (flag("a", "false"), count, choice.format("OLD"))

    def wrong(got, want):
        return [] if got == want else [(got, want)]

    d = "sql/catalyst/benchmarks/V-jdk25-runner-"
    runner = "where:       a GitHub-hosted runner, through benchmark.yml\n"
    z3 = runner + "cpu:         AMD EPYC 7763 64-Core Processor\n"
    z5 = runner + "cpu:         AMD EPYC 9V45 96-Core Processor, the pool's\n"
    v74 = runner + "cpu:         AMD EPYC 9V74 80-Core Processor\n"
    files = {}
    for name, provenance in (
        ("epyc7763", z3),
        ("epyc9v45", z5),
        ("epyc7763-128bit", z3),
        ("arm", runner + "cpu:         \n"),
        ("xeon", runner + "cpu:         Intel(R) Xeon(R) Platinum 8573C\n"),
        ("9v74", v74),
        ("9v74v", v74 + "vector:      MaxVectorSize=64 UseAVX=3\n"),
        ("narrow", z5 + "inputs:      extra-java-options=-XX:MaxVectorSize=16\n"),
        ("laptop", "where:       the owner's laptop\n" + z3.split("\n", 1)[1]),
        ("bare", None),
    ):
        files[f"{d}{name}-results.txt"] = "numbers"
        if provenance:
            files[f"{d}{name}-provenance.txt"] = provenance

    def table_text(cpu):
        return f"OpenJDK on Linux 6\n{cpu}\nt:    Best Time(ms)   Avg Time(ms)\n"

    xeon_cpu = "Intel(R) Xeon(R) Platinum 8573C"
    laptop_cpu = "AMD Ryzen AI 9 HX PRO 370"
    for name, provenance, text in (
        ("wide", z5 + "inputs:      extra-java-options=-XX:MaxVectorSize=32\n", ""),
        ("epyc9v45-256bit", z5, ""),
        ("vec32", z5 + "vector:      MaxVectorSize=32 UseAVX=3\n", ""),
        ("avx2on9v45", z5 + "inputs:      extra-java-options=-XX:UseAVX=2\n", ""),
        ("sse", z3 + "inputs:      extra-java-options=-XX:UseAVX=1\n", ""),
        ("spliced", z3, table_text("AMD EPYC 7763") + table_text(laptop_cpu)),
        ("mixed512", z5, table_text("AMD EPYC 9V45") + table_text(xeon_cpu)),
        ("spliced-128bit", z3, table_text("AMD EPYC 9V45") + table_text("Neoverse-N2")),
        ("arm-mixed", "where:       a GitHub-hosted runner\n", table_text("Neoverse-V3")),
    ):
        files[f"{d}{name}-results.txt"] = text
        files[f"{d}{name}-provenance.txt"] = provenance
    good = {
        isa: f"{d}{n}-results.txt"
        for isa, n in zip(ISAS, ("epyc7763", "epyc9v45", "epyc7763-128bit", "arm"))
    }
    changed = {good["avx2"]}

    def check(lines, head_changed=changed):
        body = "".join(f"Default run: a {isa} {what}\n" for isa, what in lines.items() if what)
        return default_run_findings([("a", "false -> true")], body, head_changed, files.get)

    def one(isa, name):
        return check(dict(good, **{isa: f"{d}{name}-results.txt"}), set(files))

    unchanged = {isa: "unchanged: not lowered there" for isa in ISAS}
    lines = "".join(f"Default run: a {isa} {path}\n" for isa, path in good.items())
    with open(os.path.join(ROOT, ".github/workflows/build_and_test.yml"), encoding="utf-8") as f:
        workflow = f.read()

    def steps(text):
        calls = (r"varka_msg_check\.py flips --base", r"varka_msg_check\.py --selftest")
        return [c for c in calls if not re.search(rf"^[^#\n]*{c}", text, re.M)]

    with open(os.path.join(ROOT, OPTION_JAVA), encoding="utf-8") as f:
        option_java = f.read()
    with open(os.path.join(ROOT, BUDGET_JAVA), encoding="utf-8") as f:
        budget_java = f.read()
    with open(os.path.join(ROOT, OPTIONS_JAVA), encoding="utf-8") as f:
        options_java = f.read()
    committed = emit_options(option_java, budget_java, options_java)
    raised = re.sub(r"(\bGROUP_BUDGET\s*=)[^;]+;", r"\1 999;", budget_java)
    raised = default_flips(committed, emit_options(option_java, raised, options_java))
    names = len(re.findall(r'\(\s*"\w+",\s*Reason\.', uncommented(option_java)))
    # A default an entry reads from the record's defaults: the literal it sets is what flips.
    by_record = 'new Flag("a", Reason.MACHINE, VarkaEmitOptions.DEFAULTS.a(), O::a, B::a)'

    def recorded(on):
        chain = f"VarkaEmitOptions DEFAULTS = new Builder().a({on}).build();"
        return emit_options(f"List<X> TABLE = List.of({by_record});", "", chain)

    moved = [n for n, _ in default_flips(recorded("false"), recorded("true"))]
    literal = default_flips(table(flag("a", "false")), recorded("false"))
    cases = [
        ("a default read from DEFAULTS flips with it", wrong(moved, ["a"]), 0),
        ("... and moving a literal there is no flip", wrong(literal, []), 0),
        ("... one DEFAULTS does not set", unread(f"TABLE = List.of({by_record});"), 0),
        ("the committed table is read whole", wrong(len(committed), names), 0),
        ("a committed budget changed", wrong([n for n, _ in raised], ["groupBudget"]), 0),
        ("the lint and docs jobs run the check", steps(workflow), 0),
        ("... and a commented-out line does not", steps(workflow.replace("python3", "# ")), 2),
        ("no flip", wrong(flipped(*same), []), 0),
        ("a flipped flag", wrong(flipped(flag("a", "true"), *same[1:]), ["a"]), 0),
        ("a changed constant", wrong(flipped(*same, budget="32"), ["budget"]), 0),
        ("a changed choice", wrong(flipped(*same[:2], choice.format("NEW")), ["form"]), 0),
        ("a new flag that is on", wrong(flipped(*same, flag("b", "true")), ["b"]), 0),
        ("a new flag that is off", wrong(flipped(*same, flag("b", "false")), []), 0),
        ("an entry not built in place", unread("TABLE = List.of(SHARED);"), 0),
        (
            "an option built outside the table",
            unread(f"TABLE = List.of({flag('a', 'true')}); X = {flag('b', 'true')};"),
            0,
        ),
        ("no table", unread("TABLE = Stream.of().toList();"), 0),
        ("an unknown constant", unread(f"TABLE = List.of({count});"), 0),
        ("four good lines", check(good), 0),
        ("a missing isa", check(dict(good, arm=None)), 1),
        ("no line at all", check({}), 1),
        ("a path absent", one("arm", "gone-arm"), 1),
        ("an avx512 file named avx2", one("avx2", "epyc9v45"), 1),
        ("a Xeon is avx512", one("avx512", "xeon"), 0),
        ("a 9V74 with no vector line", one("avx512", "9v74"), 1),
        ("... and with one", one("avx512", "9v74v"), 0),
        ("a 128-bit input is w128", one("w128", "narrow"), 0),
        ("a 256-bit option on an AVX-512 host", one("avx512", "wide"), 1),
        ("... is not avx2 either", one("avx2", "wide"), 1),
        ("a -256bit file of an AVX-512 host", one("avx512", "epyc9v45-256bit"), 1),
        ("a 32-byte vector line on a 9V45", one("avx512", "vec32"), 1),
        ("UseAVX=2 on an AVX-512 host", one("avx512", "avx2on9v45"), 1),
        ("UseAVX=1 on an AVX2 host", one("avx2", "sse"), 1),
        ("a laptop table under a runner's provenance", one("avx2", "spliced"), 1),
        ("two AVX-512 machines in one file", one("avx512", "mixed512"), 0),
        ("an Arm table in a 128-bit file", one("w128", "spliced-128bit"), 1),
        ("a Neoverse-V3 table is Arm", one("arm", "arm-mixed"), 0),
        ("a laptop file", one("avx2", "laptop"), 1),
        ("a file with no provenance", one("avx2", "bare"), 1),
        ("four unchanged", check(unchanged), 1),
        ("a file the pull request leaves alone", check(good, set()), 1),
        ("no reason", check(dict(good, arm="unchanged:")), 1),
        (
            "the same isa twice",
            default_run_findings([("a", "x")], lines + lines.splitlines()[0], changed, files.get),
            1,
        ),
        (
            "lines in a code block do not count",
            default_run_findings([("a", "x")], f"```\n{lines}```\n", changed, files.get),
            1,
        ),
        (
            "lines in a comment do not count",
            default_run_findings([("a", "x")], f"<!--\n{lines}-->\n", changed, files.get),
            1,
        ),
        (
            "the lines are no wrapped paragraph",
            [
                f
                for f in pull_request("t", "".join(f"{h}\n\nText.\n\n" for h in headings()) + lines)
                if "wrapped" in f
            ],
            0,
        ),
    ]
    return cases + flips_git_selftest(flag) + flips_main_selftest()


def flips_main_selftest():
    """Both commands that reach the check, and a run of master with no base, through `main`."""
    saved = dict(globals()), dict(os.environ)
    with tempfile.NamedTemporaryFile("w", suffix=".md", encoding="utf-8") as f:
        f.write("".join(f"{h}\n\nText.\n\n" for h in headings()))
        f.flush()
        try:
            globals().update(
                size_findings=lambda *a: [], flip_findings=lambda *a, **k: ["planted"] * 2
            )
            through_pr = main(["pr", "--title", "t", "--body-file", f.name, "--base", "HEAD"])
            globals().update(flips_command=lambda argv: ["planted"])
            through_flips = main(["flips", "--base", "HEAD"])
            globals().update(flips_command=saved[0]["flips_command"])
            os.environ.update(GITHUB_REF_NAME="master", GITHUB_EVENT_NAME="push")
            on_master = flips_command(["--base", "", "--this-branch"])
            os.environ.update(GITHUB_EVENT_NAME="pull_request")
            on_pull_request = flips_command(["--base", "", "--this-branch"])
        finally:
            globals().update(saved[0])
            os.environ.clear()
            os.environ.update(saved[1])
    return [
        ("`pr` runs the check", [] if through_pr == 2 else [through_pr], 0),
        ("`flips` runs the check", [] if through_flips == 1 else [through_flips], 0),
        ("a run of master with no base", on_master, 0),
        ("a pull request with no base", on_pull_request, 1),
    ]


def flips_git_selftest(flag):
    """The git side over a temporary repository, and a flip whose pull request cannot be read."""
    with tempfile.TemporaryDirectory() as tmp:
        env = generated.fixture_env()

        def commit(on):
            for path, text in (
                (OPTION_JAVA, f"TABLE = List.of({flag('a', on)});"),
                (BUDGET_JAVA, ""),
            ):
                os.makedirs(os.path.dirname(os.path.join(tmp, path)), exist_ok=True)
                with open(os.path.join(tmp, path), "w") as f:
                    f.write(text)
            for args in (
                ("add", "-A"),
                (
                    "-c",
                    "user.name=t",
                    "-c",
                    "user.email=t@t",
                    "commit",
                    "--allow-empty",
                    "-qm",
                    "c",
                ),
            ):
                subprocess.run(["git", *args], cwd=tmp, env=env, check=True)
            return git(tmp, "rev-parse", "HEAD").stdout.strip()

        subprocess.run(["git", "init", "-q"], cwd=tmp, env=env, check=True)
        off, on = commit("false"), commit("true")
        found = flip_findings(off, "", on, tmp)
        none = flip_findings(on, "", on, tmp)
        unreadable = flip_findings("no-such-rev", "", on, tmp)

    def unread():
        raise OSError("no network")

    saved = changed_defaults, open_pr_of_this_branch
    globals().update(changed_defaults=lambda *a: ([("a", "x")], []), open_pr_of_this_branch=unread)
    seen = []
    try:
        failed = flips_command(["--base", "b", "--this-branch"])
        globals().update(changed_defaults=lambda *a: (seen.append(a), ([], []))[1])
        flips_command(["--base", "b", "--head", "h"])
    finally:
        globals().update(changed_defaults=saved[0], open_pr_of_this_branch=saved[1])
    return [
        ("a flip read through git", found, 1),
        ("flips reads the head it is given", [] if seen == [("b", "h")] else [seen], 0),
        ("a run of master", none, 0),
        ("a base that is not here", unreadable, 1),
        ("a flip whose pull request cannot be read", failed, 1),
    ]


def selftest():
    good = "[VARKA-1] Do a thing\n\nBody.\n\nGenerated-by: Claude Code (Opus 5.5)\n"
    cases = [
        ("a clean message", commit_message(good), 0),
        ("a co-author trailer", commit_message(good + "Co-Authored-By: X <x@y>\n"), 1),
        ("a session link", commit_message(good + "Claude-Session: https://claude.ai/code/s\n"), 2),
        ("two Generated-by lines", commit_message(good + "Generated-by: Other (1)\n"), 1),
        ("a Generated-by without a model", commit_message("x\n\nGenerated-by: Claude Code\n"), 1),
        ("a comment line git strips", commit_message(good + "# Co-Authored-By: x\n"), 0),
        (
            "a diff below the scissors",
            commit_message(good + SCISSORS + "\n+Co-Authored-By: x\n"),
            0,
        ),
    ]
    body = "".join(f"{h}\n\nText.\n\n" for h in headings())
    body += "Generated-by: Claude Code (Opus 5.5)\n"
    wrapped = body.replace("Text.", ("word " * 14 + "\n") * 3 + "end.", 1)
    why_row = body.replace(
        "### Why are the changes needed?\n\nText.", "### Why are the changes needed?\n\nRow 12."
    )
    cases += [
        ("a clean pull request", pull_request("[VARKA-1] Short goal", body), 0),
        ("a missing heading", pull_request("t", body.replace(headings()[0], "### What")), 1),
        ("a hard-wrapped paragraph", pull_request("t", wrapped), 1),
        ("a long title", pull_request("x" * 81, body), 1),
        ("a step in the title", pull_request("[VARKA-1] Step 2 of the thing", body), 1),
        ("'Why' opening with a row", pull_request("t", why_row), 1),
        ("a footer", pull_request("t", body + "\U0001f916 Generated with [Claude Code](u)\n"), 2),
    ]
    cases += size_selftest()
    cases += flips_selftest()
    fails = 0
    for name, got, want in cases:
        if len(got) != want:
            print(f"varka_msg_check selftest: {name}: expected {want} finding(s), got {got}")
            fails += 1
    if fails == 0:
        print(f"varka_msg_check selftest: ok ({len(cases)} cases)")
    return fails


def main(argv):
    # `-h` or `--help` anywhere prints the usage: after a subcommand too, as in `pr --help`,
    # which would otherwise be read as that subcommand's options.
    if not argv or "-h" in argv or "--help" in argv:
        print(__doc__)
        return 0 if argv else 2
    if argv[0] == "--selftest":
        return selftest()
    if argv[0] == "commit":
        with open(argv[1], encoding="utf-8") as f:
            findings = commit_message(f.read())
    elif argv[0] == "range":
        findings = []
        exclude = argv[3:] if argv[2:3] == ["--not"] else []
        for sha, msg in commits_in(argv[1], exclude):
            findings += commit_message(msg, f"commit {sha}")
    elif argv[0] == "pr":
        if argv[1:2] == ["--this-branch"]:
            try:
                pr = open_pr_of_this_branch()
            except (OSError, ValueError) as e:
                print(f"::warning::could not read the pull request ({e}); not checked")
                return 0
            if pr is None:
                print("no open pull request for this branch; nothing to check")
                return 0
            findings = pull_request(*pr)
            for f in findings:
                print(f)
            return len(findings)
        opts = dict(zip(argv[1::2], argv[2::2]))
        head, branch = "HEAD", None
        if "--number" in opts:
            title, body, head, branch = from_gh(opts["--number"])
        else:
            title = opts.get("--title", "")
            with open(opts["--body-file"], encoding="utf-8") as f:
                body = f.read()
        if "--number" in opts and git(ROOT, "cat-file", "-e", f"{head}^{{commit}}").returncode:
            pull = f"refs/pull/{opts['--number']}/head"
            git(ROOT, "fetch", "-q", "https://github.com/vecbricks/varka.git", pull)
        if git(ROOT, "cat-file", "-e", f"{head}^{{commit}}").returncode == 0:
            findings = size_findings(opts.get("--base"), head, branch)
            findings += flip_findings(opts.get("--base") or default_base(head), body, head)
        else:
            findings = [f"pull request size: could not count; its head {head} is not here"]
        findings += pull_request(title, body)
    elif argv[0] == "flips":
        findings = flips_command(argv[1:])
    elif argv[0] == "size":
        opts = dict(zip(argv[1::2], argv[2::2]))
        findings = size_findings(opts.get("--base"), opts.get("--head", "HEAD"))
    else:
        print(__doc__)
        return 2
    for f in findings:
        print(f)
    # An exit status wraps at 256; a count past that would read as success.
    return min(len(findings), 100)


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
