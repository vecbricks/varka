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
"""Do the milestone's records hold against the tree? (VARKA-473.)

  dev/varka_plan_lint.py                     # check the m8 plan table
  dev/varka_plan_lint.py --check FILE...     # check these plan files
  dev/varka_plan_lint.py --offline           # skip the run-head check that needs `gh`
  dev/varka_plan_lint.py --require-gh        # a run head that cannot be read is a finding
  dev/varka_plan_lint.py --dated [--base REV] [--master REV] [--today D]
                                             # the checks that compare with the base
  dev/varka_plan_lint.py --self-test         # the cases of --dated, on a temporary repository

A row of a milestone plan is the only record of why a change exists, and it is
prose: nothing stops it naming a run whose head is another commit, citing a
results file that was never committed, pointing at a section of a plan that has
moved, or repeating an id that is already in the table. Each of those was found
by hand in the first week of milestone 8 (row 471 named the wrong run head,
described the wrong failure, cited a suite that pins options per call and left
its provenance cell empty), and none of them is caught by a compiler.

The checks, one per line of the row:

  * the table: a numbered row's provenance cell (the third) is not empty, and no
    two rows of one table share a number;
  * paths: every backticked file the row cites - `results/...`, `VARKA-<n>.md`,
    a source file, a generated JSON - resolves in the tree, as the citing file's
    directory, the plans directory, the repository root, or a unique suffix;
  * sections: a plan file cited with a section number ("`VARKA-329.md` 9.2") has
    a heading that starts with that number;
  * rows: every number a row cites as "row N" or "rows N and M" exists in some
    milestone's table, since a citation crosses milestones without a path;
  * run heads: a row that cites exactly one Actions run and exactly one commit
    has the run's `head_sha` read through `gh api` and compared with the commit;
    with two runs or two commits the pairing is a guess, so the row is left
    unchecked rather than reported;
  * state: a row of the default plan whose work has a commit in the branch's
    history - a `[VARKA-<n>]` subject that does not plan the row or file it -
    opens with its state in bold, `**Done**`, `**Done in part**`,
    `**Started**`, `**Withdrawn**` or `**Moved to milestone <n>**`, so a count of
    the milestone can tell finished rows from part done ones and from rows that
    left it; a started row says in its text what is left.

The table is read through dev/varka_plan_rows.py: a milestone whose table is one file a row
(`m<n>/rows/<n>.md`, VARKA-646) is checked from those files, a finding naming the row file.

The default file is `sql/varka/plans/m9/PLAN.md`, the plan of the milestone in flight
(`sql/varka/plans/README.md` names it, and a milestone's close moves `DEFAULT_PLAN`); the
other milestone plans are read for the row numbers a citation may name, and are checked when
named with `--check`. The exit status is the number of
findings, and `--offline` leaves the run-head check to CI, which has `gh`.

`--dated` is a mode of its own, with none of the checks above and no network (VARKA-805.md
3.1). It reads the default plan in the tree and at the base: `--base`, else `VARKA_DIFF_BASE`,
else the merge base of HEAD and origin/master (with MERGE_HEAD beside it, while a merge is being
committed). A finding the base already has is a warning; only one the change adds counts. So a
run of master, whose base is its head, only warns, and a branch that merges master is not failed
for what master holds. A past date is the exception, below. Its checks:

  * why now: a row numbered above the plan's floor in `MILESTONES` names, in any of its cells,
    `1.2 item <n>`, an item of the plan's "Done when", or `the owner's word of <day month year>`.
    Row numbers are handed out in order, so the floor means "filed after this check". A default
    plan with no entry is a finding.
  * accepted failures (VARKA-805.md 3.1 (d)): `dev/varka_ops/accepted.tsv` gives each group of
    `skips.tsv` lines (and of `skips.d/`), each suite of the scoped suites' `flaky=` array and
    each entry of `known_failures.tsv` a row, or `lead`, and a date. A group is
    `<configuration>:<first VARKA id its reason names, or ->`. A group with no line, more entries
    than the line's `count`, a line with no entry, and an `answers` row that is closed (Done,
    Withdrawn or Moved) or in no table are findings.
  * expiry: a line of `accepted.tsv` or `merge-exceptions.tsv` past its `expires` fails every
    change, whether or not the base holds the line, and only warns where the base is the head (a
    run of master). The date is the later of the line's and of the same line at `--master` (else
    origin/master), and a line master has removed is not expired, so one merge of a new date
    renews it for every branch. The warning starts `WARN_DAYS` days before.
  * the post (3.1 (f)): past the midpoint of the plan's `start` and `close` with no file that
    matches its `posts` pattern, a warning.
"""

import argparse
import collections
import datetime
import fnmatch
import importlib.util
import os
import re
import shlex
import subprocess
import sys
import tempfile

import varka_merge_check
import varka_plan_rows

TOP = subprocess.run(
    ["git", "rev-parse", "--show-toplevel"], check=True, capture_output=True, text=True
).stdout.strip()

DEFAULT_PLAN = "sql/varka/plans/m9/PLAN.md"
PLANS_DIR = "sql/varka/plans"

PATH_WITH_DIR = re.compile(r"[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+\.(?:md|txt|json|tsv)")
PLAN_MD = re.compile(r"(?:[A-Za-z0-9_./-]*/)?VARKA-\d+\.md")
SECTION = re.compile(r"`?([A-Za-z0-9_./-]*VARKA-\d+\.md)`?\s+(?:section\s+)?(\d+(?:\.\d+)*)\b")
ROW_CITE = re.compile(r"\brows? (\d{2,4}[a-z]?)(?: to (\d{2,4}[a-z]?))?(?: and (\d{2,4}[a-z]?))?")
RUN_CITE = re.compile(r"\brun (\d{9,12})\b")
SHA_CITE = re.compile(r"`([0-9a-f]{7,40})`")
HEADING = re.compile(r"^#{1,4}\s+(\d+(?:\.\d+)*)[.:\s]")
WORK_SUBJECT = re.compile(r"^\[VARKA-(\d+)[a-z]?\] (.*)$")
# A commit that plans a row or files one in the table is not work on it.
NOT_WORK = re.compile(
    r"^(?:Plan\b|Re-?plan\b|Rework the plan\b|Add (?:\w+ )?(?:plan )?rows?\b|File \w+ rows?\b)"
)
STATE = re.compile(r"\*\*(?:Done|Done in part|Started|Withdrawn|Moved to milestone \d+)\*\*")

# What `--dated` knows of each plan: rows numbered above `floor` say why they are in it, and past
# the midpoint of `start` and `close` a file under `plans/` should match `posts`.
Milestone = collections.namedtuple("Milestone", "floor start close posts")
MILESTONES = {
    DEFAULT_PLAN: Milestone(
        806, datetime.date(2026, 12, 23), datetime.date(2027, 2, 10), "m9/POST*.md"
    )
}
ACCEPTED = "dev/varka_ops/accepted.tsv"
EXCEPTIONS = "dev/varka_ops/merge-exceptions.tsv"
SKIPS = "sql/varka/matrix/skips.tsv"
SKIPS_D = "sql/varka/matrix/skips.d"
KNOWN = "sql/varka/fuzz/known_failures.tsv"
SCOPED = "dev/varka_scoped_suites.sh"
KINDS = ("skips", "flaky", "fuzz", "rule")
WARN_DAYS = 14
CLOSED = re.compile(r"\*\*(?:Done|Withdrawn|Moved to milestone \d+)\*\*")
# A line of accepted.tsv. `number` is its line in the file.
Accepted = collections.namedtuple("Accepted", "number kind key answers count expires why")
# Not `4.1.2 item 3`, and not an item of another file: a `.md` name before it is caught as one.
ITEM_CITE = re.compile(r"(\.md`?,? (?:section )?)?(?<![\d.])1\.2 item (\d+)\b")
MONTHS = "January|February|March|April|May|June|July|August|September|October|November|December"
OWNERS_WORD = re.compile(rf"the owner's word of \d{{1,2}} (?:{MONTHS}) \d{{4}}\b")


def work_commits():
    """Row number -> the subjects of the commits in HEAD's history that do work on it."""
    out = subprocess.run(
        ["git", "-C", TOP, "log", "--format=%s", "HEAD"],
        check=True,
        capture_output=True,
        text=True,
    ).stdout
    work = {}
    for subject in out.splitlines():
        m = WORK_SUBJECT.match(subject)
        if m and not NOT_WORK.match(m.group(2)):
            work.setdefault(int(m.group(1)), []).append(m.group(2))
    return work


def tree_files():
    out = subprocess.run(
        ["git", "-C", TOP, "ls-files"], check=True, capture_output=True, text=True
    ).stdout
    return out.splitlines()


def plan_files():
    root = os.path.join(TOP, PLANS_DIR)
    return sorted(
        os.path.relpath(os.path.join(root, d, "PLAN.md"), TOP)
        for d in os.listdir(root)
        if os.path.isfile(os.path.join(root, d, "PLAN.md"))
    )


def cells(line):
    """A table line's four cells, or None. The last three separators are counted from the
    right, since a row's text may hold a `|` of its own; a cell may be empty."""
    s = line.strip()
    if not (s.startswith("|") and s.endswith("|")):
        return None
    rest, size = s[1:-1].rsplit("|", 1)
    rest, provenance = rest.rsplit("|", 1)
    if "|" not in rest:
        return None
    ident, text = rest.split("|", 1)
    return [ident.strip(), text.strip(), provenance.strip(), size.strip()]


def table_rows(region):
    """The numbered rows of the task table: id -> [(where, text, provenance, size)], where
    `where` is `file:line`, the plan or the row file."""
    rows = {}
    for number, line in region:
        parts = cells(line)
        if parts and parts[0].isdigit():
            rows.setdefault(int(parts[0]), []).append((number, parts[1], parts[2], parts[3]))
    return rows


def malformed_rows(region):
    """Task-table lines that start like a numbered row but do not have the four cells."""
    bad = []
    for number, line in region:
        if re.match(r"^\| \d+ \|", line) and cells(line) is None:
            bad.append((number, len(line.strip().strip("|").split("|"))))
    return bad


def headings(path):
    found = set()
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            m = HEADING.match(line)
            if m:
                found.add(m.group(1))
    return found


def resolve(token, citing, files):
    """The tree path `token` names, or None: beside the citing file, in plans/, at the root, or
    as a unique suffix."""
    token = token.strip("`.,;:()")
    citing_dir = os.path.dirname(citing)
    for base in (citing_dir, PLANS_DIR, ""):
        candidate = os.path.normpath(os.path.join(base, token)) if base else os.path.normpath(token)
        if os.path.isfile(os.path.join(TOP, candidate)):
            return candidate
    hits = [p for p in files if p == token or p.endswith("/" + token)]
    return hits[0] if len(hits) == 1 else None


def run_head(run_id, cache):
    if run_id not in cache:
        out = subprocess.run(
            ["gh", "api", f"repos/vecbricks/varka/actions/runs/{run_id}", "--jq", ".head_sha"],
            capture_output=True,
            text=True,
        )
        cache[run_id] = out.stdout.strip() if out.returncode == 0 else None
    return cache[run_id]


def done_when_items(text):
    """The numbers of the items under the plan's "### 1.2" heading."""
    items, inside = set(), False
    for line in text.splitlines():
        if line.startswith("#"):
            inside = line.startswith("### 1.2 ")
        elif inside:
            m = re.match(r"(\d+)\. ", line)
            if m:
                items.add(int(m.group(1)))
    return items


def why_now(rows, floor, items):
    """Row number -> (where, message) for the rows above `floor` that do not say why they are in
    the milestone. `rows` is [(where, line)], and the whole line is read, every cell of it."""
    findings = {}
    for number, entries in table_rows(rows).items():
        if number <= floor:
            continue
        lines = [line for where, line in rows if line.startswith(f"| {number} |")]
        named = any(
            OWNERS_WORD.search(x)
            or any(not other and int(n) in items for other, n in ITEM_CITE.findall(x))
            for x in lines
        )
        if not named:
            findings[number] = (
                entries[0][0],
                f'row {number} is above the floor and names neither "1.2 item <n>" nor '
                f'"the owner\'s word of <date>"',
            )
    return findings


def rows_at(top, rev, plan, floor):
    """The table lines of `plan` at `rev`, as [(where, line)]: the row files above `floor`, or
    the table in the plan where there is no rows/ directory."""
    directory = os.path.dirname(plan) + "/rows/"
    names = varka_plan_rows.git(top, "ls-tree", "--name-only", rev, "--", directory).stdout
    if not names:
        table = varka_plan_rows.table_at(top, rev, plan) or []
        return [(plan, line) for line in table]
    out = []
    for path in names.splitlines():
        m = varka_plan_rows.FILE_NAME.match(os.path.basename(path))
        if m and int(m.group(1)) > floor:
            text = varka_plan_rows.git(top, "show", f"{rev}:{path}").stdout
            out += [(path, line) for line in text.splitlines()]
    return out


def base_revs(top, base):
    """The commits the change is compared with, or None when there is no readable base."""
    if not base:
        found = varka_plan_rows.git(top, "merge-base", "HEAD", "origin/master", check=False)
        base = found.stdout.strip()

    def commit(rev):
        args = ("rev-parse", "-q", "--verify", f"{rev}^{{commit}}")
        return varka_plan_rows.git(top, *args, check=False).returncode == 0

    if not base or not commit(base):
        return None
    # A merge being committed brings the other side's rows before any commit holds them.
    return [base] + (["MERGE_HEAD"] if commit("MERGE_HEAD") else [])


class Tree:
    """The files of one side of the comparison: the working tree, or a commit."""

    def __init__(self, top, rev=None):
        self.top, self.rev = top, rev

    def read(self, path):
        if self.rev:
            out = varka_plan_rows.git(self.top, "show", f"{self.rev}:{path}", check=False)
            return out.stdout if out.returncode == 0 else None
        try:
            with open(os.path.join(self.top, path), encoding="utf-8") as f:
                return f.read()
        except FileNotFoundError:
            return None

    def files(self, directory):
        """The paths under `directory`, at any depth."""
        if self.rev:
            args = ("ls-tree", "-r", "--name-only", self.rev, "--", directory + "/")
            return varka_plan_rows.git(self.top, *args).stdout.splitlines()
        found = os.walk(os.path.join(self.top, directory))
        return sorted(
            os.path.relpath(os.path.join(d, f), self.top) for d, _, names in found for f in names
        )

    def closed_rows(self, numbers):
        """Number -> whether every table that has the row says it is closed, for `numbers`."""
        paths = self.files(PLANS_DIR)
        split = {p.split("/rows/")[0] for p in paths if "/rows/" in p}
        closed = {}
        for path in paths:
            row = re.fullmatch(rf"{PLANS_DIR}/m\d+/rows/(\d+)\.md", path)
            plan = re.fullmatch(rf"({PLANS_DIR}/m\d+)/PLAN\.md", path)
            if row and int(row.group(1)) in numbers:
                lines = self.read(path).split("\n")
            elif plan and plan.group(1) not in split:
                lines = self.read(path).split("\n")
                span = varka_plan_rows.table_span(lines)
                lines = lines[slice(*span)] if span else []
            else:
                continue
            for number, entries in table_rows([(path, x) for x in lines]).items():
                if number in numbers:
                    done = all(CLOSED.match(text) for _, text, _, _ in entries)
                    closed[number] = done and closed.get(number, True)
        return closed


def data_lines(text):
    """(line number, tab-separated fields) of a list's lines, comments and blanks left out."""
    for number, line in enumerate((text or "").split("\n"), 1):
        if line.strip() and not line.startswith("#"):
            yield number, line.split("\t")


def parse_accepted(text):
    """(lines by (kind, key), findings as (line number, message))."""
    lines, bad = {}, []
    for number, fields in data_lines(text):
        try:
            kind, key, answers, count, expires, why = fields
            if kind not in KINDS:
                raise ValueError(f"kind {kind!r} is not one of {', '.join(KINDS)}")
            if not (answers == "lead" or answers.isdigit()):
                raise ValueError("answers is a row number or lead")
            if int(count) < 1 or not why.strip():
                raise ValueError("count is at least 1, and why is not empty")
            date = datetime.date.fromisoformat(expires)
        except ValueError as e:
            bad.append((number, f"not an accepted line: {e}"))
            continue
        if (kind, key) in lines:
            bad.append((number, f"{kind} {key} is listed twice"))
        lines[(kind, key)] = Accepted(number, kind, key, answers, int(count), date, why)
    return lines, bad


def first_row(reason):
    m = re.search(r"VARKA-(\d+)", reason)
    return m.group(1) if m else "-"


def flaky_suites(script):
    """The suites of the `flaky=(...)` array, or None when the script has none to read."""
    # Quoted entries, which may hold a `)`, comments and blanks, on one line or several.
    m = re.search(r'^flaky=\(((?:\s|#[^\n]*|"[^"]*")*)\)', script, re.MULTILINE)
    if not m:
        return None
    return [entry.split(":")[0] for entry in shlex.split(m.group(1), comments=True)]


def accepted_entries(tree):
    """((kind, key) -> [where of each entry], findings) of the lists accepted.tsv dates."""
    entries, bad = collections.defaultdict(list), []
    skips = [SKIPS] + [p for p in tree.files(SKIPS_D) if p.endswith(".tsv")]
    for path in skips:
        for number, fields in data_lines(tree.read(path)):
            if len(fields) == 5:
                key = f"{fields[0]}:{first_row(fields[4])}"
                entries[("skips", key)].append(f"{path}:{number}")
            else:
                bad.append((f"{path}:{number}", f"{len(fields)} tab-separated fields, not 5"))
    script = tree.read(SCOPED)
    if script is not None:
        suites = flaky_suites(script)
        if suites is None:
            bad.append((SCOPED, "no flaky=( ... ) array to read"))
        for suite in suites or []:
            entries[("flaky", suite)].append(SCOPED)
    for number, fields in data_lines(tree.read(KNOWN)):
        row = first_row(fields[5]) if len(fields) == 6 else "-"
        if row == "-":
            bad.append((f"{KNOWN}:{number}", "not six fields with a reason that names a row"))
        else:
            entries[("fuzz", f"fuzz:{row}")].append(f"{KNOWN}:{number}")
    return entries, bad


def accepted_findings(tree):
    """identity -> (weight, where, message). A finding the base has with at least this weight
    is not the change's."""
    entries, bad = accepted_entries(tree)
    lines, bad_lines = parse_accepted(tree.read(ACCEPTED))
    bad += [(f"{ACCEPTED}:{number}", message) for number, message in bad_lines]
    # Lines that are wrong in one way weigh by their number, so that one more is the change's.
    found = {}
    for where, message in bad:
        key = ("bad", where.split(":")[0], message)
        weight = found[key][0] + 1 if key in found else 1
        said = f"{message} ({weight} lines)" if weight > 1 else message
        found[key] = (weight, where, said)
    for key, where in entries.items():
        kind, name = key
        line = lines.get(key)
        if line is None:
            message = f"{kind} {name} has no line in {ACCEPTED}"
            found[("missing",) + key] = (1, where[0], message)
        elif len(where) > line.count:
            message = f"{name} holds {len(where)} entries, accepted.tsv counts {line.count}"
            found[("over",) + key] = (len(where) - line.count, where[line.count], message)
    try:
        grants = varka_merge_check.parse_registry(tree.read(EXCEPTIONS) or "")
    except ValueError as e:
        grants = []
        found[("bad", EXCEPTIONS, str(e))] = (1, EXCEPTIONS, str(e))
    cited = {int(x.answers) for x in lines.values() if x.answers != "lead"}
    closed = tree.closed_rows(cited | {g.row for g in grants})
    for key, line in lines.items():
        where = f"{ACCEPTED}:{line.number}"
        # A rule accepts a red job, which no list of the tree holds.
        if line.kind != "rule" and key not in entries:
            found[("empty",) + key] = (1, where, f"{line.kind} {line.key} has no entry: remove it")
        if line.answers != "lead" and closed.get(int(line.answers), True):
            message = f"{line.kind} {line.key} answers row {line.answers}, which is not open"
            found[("row",) + key] = (1, where, message)
    # A standing rule outlives its row, so a grant's row has only to exist.
    for grant in grants:
        if grant.row not in closed:
            message = f"{grant.id} names row {grant.row}, which no table has"
            found[("row", "exception", grant.id)] = (1, EXCEPTIONS, message)
    return found


def dates(tree):
    """(list, name) -> (where, expiry) of every dated line of the two registries."""
    lines, _ = parse_accepted(tree.read(ACCEPTED))
    out = {
        (ACCEPTED, key): (f"{ACCEPTED}:{x.number}", f"{x.kind} {x.key}", x.expires)
        for key, x in lines.items()
    }
    text = tree.read(EXCEPTIONS) or ""
    try:
        grants = varka_merge_check.parse_registry(text)
    except ValueError:
        return out  # `accepted_findings` reports the file
    numbers = {fields[0]: number for number, fields in data_lines(text)}
    for g in grants:
        out[(EXCEPTIONS, g.id)] = (f"{EXCEPTIONS}:{numbers[g.id]}", g.id, g.expires)
    return out


def expiry(head, bases, master, today, on_master):
    """(failures, warnings) for the dates of `head`, renewed or removed by `master`."""
    old = set()
    for tree in bases:
        old |= set(dates(tree))
    renewed = dates(master) if master else None
    failures, warnings = [], []
    for key, (where, name, expires) in dates(head).items():
        if renewed is not None:
            if key in renewed:
                expires = max(expires, renewed[key][2])
            elif key in old:
                continue
        if today > expires:
            found = warnings if on_master else failures
            found.append((where, f"{name} expired on {expires}: re-date or remove"))
        elif (expires - today).days <= WARN_DAYS:
            warnings.append((where, f"{name} expires on {expires}"))
    return failures, warnings


def post_warning(top, plan, milestone, today):
    midpoint = milestone.start + (milestone.close - milestone.start) / 2
    names = Tree(top).files(PLANS_DIR)
    if today <= midpoint or fnmatch.filter(names, f"{PLANS_DIR}/{milestone.posts}"):
        return []
    message = f"the milestone's midpoint {midpoint} has passed and {milestone.posts} has no draft"
    return [(plan, message)]


def dated(top, plan, base, today, master=None, milestones=MILESTONES):
    """(failures, warnings), each a list of (where, message): what the change adds, and what the
    base already had. An expired date fails either way (`expiry`)."""
    if plan not in milestones:
        return [(plan, "the default plan has no entry in MILESTONES")], []
    milestone = milestones[plan]
    revs = base_revs(top, base)
    if revs is None:
        return [(plan, f"cannot read the base {base or 'of HEAD and origin/master'}")], []

    def commit(rev):
        args = ("rev-parse", "-q", "--verify", f"{rev}^{{commit}}")
        return varka_plan_rows.git(top, *args, check=False).stdout.strip()

    if master and not commit(master):
        return [(plan, f"cannot read master's tip {master}")], []
    # Without origin/master the head's own dates count, which is the stricter reading.
    master = master or ("origin/master" if commit("origin/master") else None)
    head, bases = Tree(top), [Tree(top, rev) for rev in revs]
    on_master = bool(base) and commit(base) == commit("HEAD")
    failures, warnings = expiry(head, bases, master and Tree(top, master), today, on_master)
    path = os.path.join(top, plan)
    why = why_now(
        varka_plan_rows.table_region(path, top),
        milestone.floor,
        done_when_items(varka_plan_rows.expanded_text(path)),
    )
    old_why = set()
    for rev in revs:
        text = varka_plan_rows.git(top, "show", f"{rev}:{plan}", check=False).stdout
        rows = rows_at(top, rev, plan, milestone.floor)
        old_why |= set(why_now(rows, milestone.floor, done_when_items(text)))
    for number in sorted(why):
        (warnings if number in old_why else failures).append(why[number])
    old = {}
    for tree in bases:
        # A base without the table had no rule to break, so all it breaks is the change's.
        if tree.read(ACCEPTED) is None:
            continue
        for identity, (weight, _, _) in accepted_findings(tree).items():
            old[identity] = max(weight, old.get(identity, 0))
    for identity, (weight, where, message) in accepted_findings(head).items():
        (failures if weight > old.get(identity, 0) else warnings).append((where, message))
    warnings += post_warning(top, plan, milestone, today)
    return failures, warnings


def print_dated(failures, warnings):
    for where, message in warnings:
        if os.environ.get("GITHUB_ACTIONS"):
            path, _, line = where.partition(":")
            print(f"::warning file={path},line={line or 1}::{message}")
        else:
            print(f"warning: {where}: {message}")
    for where, message in failures:
        print(f"{where}: {message}")
    print(f"{len(failures)} finding(s), {len(warnings)} warning(s)")
    return len(failures)


def main():
    p = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    p.add_argument("files", nargs="*", help=f"plan files to check (default: {DEFAULT_PLAN})")
    p.add_argument("--check", action="store_true", help="the default action; accepted for symmetry")
    p.add_argument("--offline", action="store_true", help="skip the run-head check")
    p.add_argument("--require-gh", action="store_true", help="a run head that cannot be read fails")
    p.add_argument("--dated", action="store_true", help="the checks that compare with the base")
    p.add_argument("--base", help="with --dated: the commit the change is compared with")
    p.add_argument("--master", help="with --dated: Varka's master, whose dates renew the lines")
    p.add_argument("--today", type=datetime.date.fromisoformat, help="with --dated: yyyy-mm-dd")
    p.add_argument("--self-test", action="store_true", help="run the cases of --dated")
    args = p.parse_args()
    if args.self_test:
        return selftest()
    if args.dated:
        if args.files:
            p.error("--dated checks the default plan and takes no files")
        base = args.base or os.environ.get("VARKA_DIFF_BASE")
        today = args.today or datetime.date.today()
        return print_dated(*dated(TOP, DEFAULT_PLAN, base, today, args.master))
    if args.base or args.master or args.today:
        p.error("--base, --master and --today go with --dated")
    files = tree_files()
    plans = args.files or [DEFAULT_PLAN]
    all_rows = set()
    for plan in plan_files():
        region = varka_plan_rows.table_region(os.path.join(TOP, plan), TOP)
        all_rows |= set(table_rows(region))
    findings = []
    unchecked = 0
    heads = {}
    work = work_commits()
    for plan in plans:
        path = os.path.join(TOP, plan)
        if not os.path.isfile(path):
            findings.append(f"{plan}: no such file")
            continue
        region = varka_plan_rows.table_region(path, TOP)
        rows = table_rows(region)
        for line, cells in malformed_rows(region):
            findings.append(f"{line}: a numbered row has {cells} cells, not 4")
        for rid, entries in rows.items():
            for line, _, _, _ in entries[1:]:
                findings.append(
                    f"{line}: row {rid} is already in the table (first at {entries[0][0]})"
                )
        for rid, entries in rows.items():
            for line, body, provenance, _ in entries:
                if plan == DEFAULT_PLAN and rid in work and not STATE.match(body):
                    findings.append(
                        f"{line}: row {rid} has merged work ({work[rid][0]!r}) and does "
                        f"not open with its state, **Done**, **Done in part**, **Started**, "
                        f"**Withdrawn** or **Moved to milestone <n>**"
                    )
                if not provenance.strip():
                    findings.append(f"{line}: row {rid} has an empty provenance cell")
                cited = body + " " + provenance
                for token in PATH_WITH_DIR.findall(cited) + PLAN_MD.findall(cited):
                    if resolve(token, plan, files) is None:
                        findings.append(f"{line}: row {rid} cites {token}, not in the tree")
                for name, number in SECTION.findall(cited):
                    target = resolve(name, plan, files)
                    if target is not None and number not in headings(os.path.join(TOP, target)):
                        findings.append(
                            f"{line}: row {rid} cites {name} {number}, which has no such section"
                        )
                # "output 0 row 1" is a row of data, not a row of a plan.
                prose = re.sub(r"\boutput \d+ rows? \d+", "", cited)
                for group in ROW_CITE.findall(prose):
                    for cited_id in group:
                        if not cited_id:
                            continue
                        n = int(re.match(r"\d+", cited_id).group(0))
                        if n not in all_rows:
                            findings.append(
                                f"{line}: row {rid} cites row {cited_id}, "
                                f"which no milestone's table has"
                            )
                runs = RUN_CITE.findall(cited)
                shas = [s for s in SHA_CITE.findall(cited) if not s.isdigit()]
                if len(runs) == 1 and len(shas) == 1:
                    if args.offline:
                        unchecked += 1
                        continue
                    head = run_head(runs[0], heads)
                    if head is None:
                        if args.require_gh:
                            findings.append(
                                f"{line}: row {rid} cites run {runs[0]} and its head cannot be read"
                            )
                        else:
                            unchecked += 1
                    elif not head.startswith(shas[0]):
                        findings.append(
                            f"{line}: row {rid} cites run {runs[0]} as head {shas[0]}, "
                            f"but the run's head is {head[:11]}"
                        )
    for finding in findings:
        print(finding)
    summary = f"{len(findings)} finding(s) in {len(plans)} plan file(s)"
    if unchecked:
        summary += f"; {unchecked} run citation(s) unchecked" + (
            " (offline)" if args.offline else ""
        )
    print(summary)
    return len(findings)


def invoked(workflow, option):
    """Whether a line of the workflow, not a comment, runs this script with `option`."""
    pattern = rf"^\s*(?:run:\s*)?(?:python3 |\./)?dev/varka_plan_lint\.py {option}(?:\s|$)"
    return re.search(pattern, workflow, re.MULTILINE) is not None


def dated_cases(case, top, git, write, commit):
    """The accepted failures, their expiry and the post, on the temporary repository."""
    today, expires = datetime.date(2026, 12, 26), "2027-02-10"
    day = datetime.timedelta(days=1)
    last = datetime.date.fromisoformat(expires)
    skip = "a=1\tS\t%s\tfails\t%s\n"
    skips = skip % ("one", "by design") + skip % ("two", "by design")

    def table(*changes, **kwargs):
        """accepted.tsv with the lines of `changes`, each (key, column=value...)."""
        lines = {
            "a=1:-": ["skips", "a=1:-", "lead", "2", expires, "by design"],
            "S": ["flaky", "S", "lead", "1", expires, "why"],
            "red-job": ["rule", "red-job", "lead", "1", expires, "why"],
        }
        for key, column, value in changes:
            lines[key][column] = value
        for key in kwargs.get("drop", ()):
            del lines[key]
        return "".join("\t".join(x) + "\n" for x in lines.values())

    grant = "g\t806\t2026-12-01\t%s\tany\twords\n"
    rows = os.path.dirname(DEFAULT_PLAN) + "/rows"
    git("checkout", "-qf", "master")
    git("reset", "-q", "--hard")
    git("rm", "-rq", "--ignore-unmatch", "sql/varka/plans")
    git("clean", "-fdq")
    write(DEFAULT_PLAN, "# Plan\n")
    write(SKIPS, skips)
    write(SCOPED, 'flaky=(\n  "S: a reason\n   on two lines"\n)\n')
    write(ACCEPTED, table())
    write(EXCEPTIONS, grant % expires)
    write(f"{rows}/700.md", "| 700 | A row. **Filed** | origin | small |\n")
    write(f"{rows}/701.md", "| 701 | **Done** (built) | origin | small |\n")
    write(f"{rows}/806.md", "| 806 | **Done** | origin | small |\n")
    base = commit("the lists")

    def run(changes, when=today, against=None, master=None):
        git("checkout", "-qf", base)
        git("clean", "-fdq")
        for path, text in changes.items():
            write(path, text)
        commit("a change")  # HEAD is the base only on master, where a past date warns
        return dated(top, DEFAULT_PLAN, against or base, when, master)

    def counts(result):
        """(failures, warnings), the post's warning left out."""
        return (len(result[0]), len([x for x in result[1] if "midpoint" not in x[1]]))

    case("the lists as they are have no finding", counts(run({})) == (0, 0))
    for name, changes in (
        ("a skip group with no line", {SKIPS: skips + "b=2\tS\tt\tfails\tr\n"}),
        ("a skip in skips.d with no line", {SKIPS_D + "/x.tsv": "c=3\tS\tt\tfails\tr\n"}),
        ("a group one entry over its count", {SKIPS: skips + skip % ("three", "r")}),
        ("an answers row that is Done", {ACCEPTED: table(("a=1:-", 2, "701"))}),
        ("an answers row no table has", {ACCEPTED: table(("a=1:-", 2, "999"))}),
        ("a skips line with no entry", {SKIPS: ""}),
        ("a flaky line with no suite", {SCOPED: "flaky=(\n)\n"}),
        ("a flaky suite with no line", {ACCEPTED: table(drop=["S"])}),
        ("a flaky array that is gone", {SCOPED: "x=1\n", ACCEPTED: table(drop=["S"])}),
        ("a known failure with no line", {KNOWN: "int\t1\t2\ta\tb\tVARKA-700\n"}),
        ("a line that is not six fields", {ACCEPTED: table() + "skips\tx\n"}),
        ("a grant naming no row", {EXCEPTIONS: (grant % expires).replace("806", "999")}),
    ):
        case(f"{name} fails", counts(run(changes))[0] == 1)
    case(
        "an answers row that is open passes",
        counts(run({ACCEPTED: table(("S", 2, "700"))})) == (0, 0),
    )
    # The table's line for no row does not excuse the entry, and is then a line with no entry.
    nameless = {
        KNOWN: "int\t1\t2\ta\tb\tno row\n",
        ACCEPTED: table() + f"fuzz\tfuzz:-\tlead\t1\t{expires}\twhy\n",
    }
    case("a known failure naming no row fails", counts(run(nameless)) == (2, 0))
    write(KNOWN, "int\t1\t2\ta\tb\tno row\n")
    one = commit("a nameless known failure")
    write(KNOWN, "int\t1\t2\ta\tb\tno row\n" * 2)
    case(
        "a second one beside the base's fails", counts(dated(top, DEFAULT_PLAN, one, today))[0] == 1
    )
    over = {SKIPS: skips + skip % ("three", "r")}
    run(over)
    old = commit("a group over its count")
    write(SKIPS, skips + skip % ("three", "r") + skip % ("four", "r"))
    more = dated(top, DEFAULT_PLAN, old, today)
    case("a further entry in a group already over fails", counts(more) == (1, 0))
    git("checkout", "-qf", old)
    case(
        "a group over at base and head only warns",
        counts(dated(top, DEFAULT_PLAN, old + "~0", today)) == (0, 1),
    )

    git("checkout", "-qf", base)
    git("rm", "-q", ACCEPTED)
    write(SKIPS, skips + "b=2\tS\tt\tfails\tr\n")
    before = commit("no table yet")
    write(ACCEPTED, table())
    introduced = dated(top, DEFAULT_PLAN, before, today)
    case("a base without the table excuses nothing", counts(introduced) == (1, 0))

    renewed = "2027-06-30"
    both = {ACCEPTED: table(("S", 4, renewed)), EXCEPTIONS: grant % renewed}
    run(both)
    master = commit("master renews")
    run({ACCEPTED: table(drop=["S"]), SCOPED: "flaky=(\n)\n", EXCEPTIONS: ""})
    removed = commit("master removes")
    emptied = {ACCEPTED: table(drop=["S"]), SCOPED: "flaky=()\n"}
    case("a flaky list emptied on one line passes", counts(run(emptied)) == (0, 0))
    late = last + day
    case("a date past fails untouched lines", counts(run({}, late)) == (4, 0))
    case("a date past fails a touched list", counts(run({SKIPS: skips + "\n"}, late)) == (4, 0))
    case("the last day still passes", counts(run({}, last)) == (0, 4))
    case("the warning starts 14 days before", counts(run({}, last - WARN_DAYS * day)) == (0, 4))
    case("and not earlier", counts(run({}, last - (WARN_DAYS + 1) * day)) == (0, 0))
    git("checkout", "-qf", base)
    on_master = dated(top, DEFAULT_PLAN, "HEAD", late)
    case("a date past only warns on master", counts(on_master) == (0, 4))
    case("a date master renewed passes", counts(run({}, late, master=master)) == (2, 0))
    case("lines master removed pass", counts(run({}, late, master=removed)) == (2, 0))
    new = table() + "rule\tnew\tlead\t1\t2026-01-01\twhy\n"
    added = run({ACCEPTED: new}, master=master)
    case("a new line past its date fails, though master lacks it", counts(added)[0] == 1)
    case("a master that cannot be read is a finding", counts(run({}, master="no-such-rev"))[0] == 1)
    midpoint = datetime.date(2027, 1, 16)
    case("no post warning at the midpoint", run({}, midpoint) == ([], []))
    failures, warnings = run({}, midpoint + day)
    case(
        "past it with no draft, one warning and no finding",
        (len(failures), len(warnings)) == (0, 1) and "midpoint" in warnings[0][1],
    )
    post = os.path.dirname(DEFAULT_PLAN) + "/POST.md"
    case("and none with a draft", run({post: "x\n"}, midpoint + day) == ([], []))
    scope = importlib.util.spec_from_file_location(
        "scope", os.path.join(os.path.dirname(os.path.abspath(__file__)), "varka_matrix_scope.py")
    )
    matrix = importlib.util.module_from_spec(scope)
    scope.loader.exec_module(matrix)
    case("a new date needs no matrix", matrix.kind([ACCEPTED, EXCEPTIONS]) == "none")


def selftest():
    """The cases of --dated on a temporary repository that holds the default plan's path."""
    failed = []

    def case(name, ok):
        print(("ok   " if ok else "FAIL ") + name)
        if not ok:
            failed.append(name)

    floor = MILESTONES[DEFAULT_PLAN].floor
    # Every case names its day, so none changes with the calendar.
    today = datetime.date(2026, 12, 26)
    rows = os.path.dirname(DEFAULT_PLAN) + "/rows"
    items = "".join(f"{i}. item\n" for i in range(1, 12))
    # The decisions of section 1 are numbered too, and are not items of "Done when".
    plan_text = (
        "# Plan\n\n## 1. Why\n\n12. a decision\n\n### 1.2 Done when\n\n"
        f"{items}\n### 1.3 Out\n\n{varka_plan_rows.MARKER}\n"
    )

    def row(n, text="text", origin="origin"):
        return f"| {n} | {text} | {origin} | small |\n"

    with tempfile.TemporaryDirectory() as top:

        def git(*args):
            return varka_plan_rows.git(top, *args).stdout.strip()

        def write(path, text):
            full = os.path.join(top, path)
            os.makedirs(os.path.dirname(full), exist_ok=True)
            with open(full, "w", encoding="utf-8") as f:
                f.write(text)

        def commit(message):
            git("add", "-A")
            git("commit", "-qm", message, "--allow-empty")
            return git("rev-parse", "HEAD")

        git("init", "-q", "-b", "master")
        git("config", "user.email", "t@example.com")
        git("config", "user.name", "t")
        write(DEFAULT_PLAN, plan_text)
        write(f"{rows}/{floor}.md", row(floor))
        base = commit("base")

        def check(text, origin="origin", number=floor + 1):
            git("reset", "-q", "--hard", base)
            git("clean", "-fdq")
            write(f"{rows}/{number}.md", row(number, text, origin))
            return dated(top, DEFAULT_PLAN, base, today)

        word = "the owner's word of 23 December 2026"
        for name, text, origin, want in (
            ("a row that names neither", "text", "origin", 1),
            ("a bare item 12", "item 12", "origin", 1),
            ("an item 1.2 does not have", "1.2 item 12", "origin", 1),
            ("an item of another plan", "text", "`m8/PLAN.md` 1.2 item 4", 1),
            ("an item of a longer section", "text", "`VARKA-660.md` 4.1.2 item 4", 1),
            ("the owner's word with no date", "on the owner's word", "origin", 1),
            ("1.2 item 4", "for 1.2 item 4", "origin", 0),
            ("the owner's word in the last cells", "text", word, 0),
        ):
            failures, warnings = check(text, origin)
            case(f"{name}: {want} finding(s)", (len(failures), len(warnings)) == (want, 0))
        case("a row at the floor is not asked", check("text", number=floor) == ([], []))
        failures, warnings = dated(top, DEFAULT_PLAN, base, today, milestones={})
        case("a default plan with no MILESTONES entry is a finding", len(failures) == 1)
        case("the default plan has its entry", DEFAULT_PLAN in MILESTONES)
        failures, _ = dated(top, DEFAULT_PLAN, "no-such-rev", today)
        case("a base that cannot be read is a finding", len(failures) == 1)

        git("reset", "-q", "--hard", base)
        write(f"{rows}/{floor + 1}.md", row(floor + 1))
        old = commit("a violation lands")
        write(f"{rows}/{floor + 1}.md", row(floor + 1, "edited"))
        edited = dated(top, DEFAULT_PLAN, old, today)
        case("the same violation at base and head only warns", [len(x) for x in edited] == [0, 1])
        write(f"{rows}/{floor + 1}.md", row(floor + 1, word))
        named = commit("the row says why")
        write(f"{rows}/{floor + 1}.md", row(floor + 1))
        failures, _ = dated(top, DEFAULT_PLAN, named, today)
        case("a change that takes the reason away fails", len(failures) == 1)

        # The command itself, as the workflow runs it.
        def command(rev):
            env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
            env.update(VARKA_DIFF_BASE=rev, GITHUB_ACTIONS="true")
            return subprocess.run(
                [sys.executable, os.path.abspath(__file__), "--dated", "--today", str(today)],
                cwd=top,
                env=env,
                capture_output=True,
                text=True,
            )

        out = command(named)
        case(
            "the command exits with its finding count",
            out.returncode == 1 and f"{rows}/{floor + 1}.md:1: row {floor + 1}" in out.stdout,
        )
        out = command(old)
        case(
            "the command annotates a warning and passes",
            out.returncode == 0
            and f"::warning file={rows}/{floor + 1}.md,line=1::row" in out.stdout,
        )

        # A merge being committed: the other side's row is not this change's.
        git("checkout", "-qf", "-B", "side", base)
        write("side.txt", "x\n")
        commit("side")
        git("merge", "-q", "--no-ff", "--no-commit", old)
        merging = dated(top, DEFAULT_PLAN, base, today)
        case("a merged row warns while the merge is open", [len(x) for x in merging] == [0, 1])
        git("merge", "--abort")

        # A base from before the move to row files holds the table in the plan.
        git("checkout", "-qf", "master")
        git("rm", "-rq", rows)
        table = "| task | what | from | size |\n| ---: | :- | :- | :- |\n" + row(floor + 1)
        write(DEFAULT_PLAN, plan_text.replace(varka_plan_rows.MARKER + "\n", table))
        unsplit = commit("a table in the plan")
        git("rm", "-q", DEFAULT_PLAN)
        write(DEFAULT_PLAN, plan_text)
        write(f"{rows}/{floor + 1}.md", row(floor + 1))
        moved = dated(top, DEFAULT_PLAN, unsplit, today)
        case("a base with the table in the plan is read", [len(x) for x in moved] == [0, 1])
        dated_cases(case, top, git, write, commit)

    workflow = os.path.join(os.path.dirname(__file__), "../.github/workflows/build_and_test.yml")
    with open(workflow, encoding="utf-8") as f:
        yml = f.read()
    for option in ("--dated", "--self-test"):
        case(f"the workflow runs {option}", invoked(yml, option))
    case("the workflow reads master's dates", invoked(yml, "--dated --master"))
    print(f"self-test: {len(failed)} failed" if failed else "self-test: all cases passed")
    return len(failed)


if __name__ == "__main__":
    sys.exit(min(main(), 255))
