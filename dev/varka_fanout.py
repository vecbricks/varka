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
"""A fan-out task: its plan from a card, its oracle and its ledger (VARKA-658).

  dev/varka_fanout.py check [--branch NAME] [--base REV]   # what the docs job holds, below
  dev/varka_fanout.py scope CARD [--against REV]    # is every changed file one the plan names?
  dev/varka_fanout.py plan CARD [--write|--check]   # print, write or compare the task's plan
  dev/varka_fanout.py files CARD                    # write the lines the plan gives for them
  dev/varka_fanout.py oracle CARD [--only STEPS] [--full-regen]   # is the task done?
  dev/varka_fanout.py ready CARD --body-file FILE   # may the pull request open, or merge?
  dev/varka_fanout.py ledger [--summary]            # the ledger's table, or G5's counts
  dev/varka_fanout.py ledger --add KEY=VALUE...     # write one line's file
  dev/varka_fanout.py --self-test

A fan-out task fuses one to four (entry, type) pairs from a plan nobody writes by hand
(sql/varka/plans/m9/PLAN.md 2.7). The coordinator writes a card,
`sql/varka/plans/m<n>/fanout/<id>.txt`: what needs judgement, one `key: value` a line. `scope`
holds a change to the files the card's plan names and to the tests the card names; with
--against it holds a merged commit to them, through the table of the paths that have moved
since (`MOVED`). Today every task writes the same few shared files (`SHARED`); VARKA-653's
unbuilt parts give a row, its records and a skip files of their own, and change `SHARED` and
`MOVED` when they land. `check` is what the docs job runs: every card parses, a pilot's merged
commit touched only files its plan names and added the card's tests, and with --branch the same
holds for the branch that a card names.

`plan` renders sql/varka/plans/TEMPLATE_FANOUT.md with the card and the tree's own facts (the
census line of each entry at the branch's merge base, the files the sibling's commit changed)
into `<id>.md` beside the card. `files` writes the census's lines and the matrix skips that the
plan gives; the coverage rows are written by hand. A card's line `unit: entry year ltz~ |
year(ltzy)` marks the type `~` in the census, fused over a derived operand, and quotes the row
in the entry's note, as dev/varka_census.py asks of that mark; a plain type may quote one too.

`check` also holds every path and every `Varka...` class that sql/varka/ADDING_AN_EXPRESSION.md
and the template name in backticks to the tree, and every house rule the template quotes to the
AGENTS.md files.

`oracle` is the one command that says whether the task is done: it runs its steps in order,
stops at the first that fails and exits 1 naming it, and on success prints `fanout: PASSED <id>
tree <tree> in <n> s`, the line a pull request's body carries. `ready` reads that line back
against the head.

`ledger` prints one line a pull request from one file a line, as dev/varka_calibration.py
prints its table, and --summary prints the counts of m9/PLAN.md 1.2, item 8. `check` also holds
every line's form.

Exit status: 0 passed; 1 a check or a step failed; 2 a usage error or a card that does not
parse.
"""

import collections
import contextlib
import datetime
import glob
import hashlib
import html
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
GUIDE = "sql/varka/ADDING_AN_EXPRESSION.md"
TEMPLATE = "sql/varka/plans/TEMPLATE_FANOUT.md"
# Where a quoted house rule may live: the index files and the detail files beside them.
RULE_FILES = ("CLAUDE.md", "AGENTS.md", "sql/varka/AGENTS.md", "dev/varka_ops/AGENTS.md")
RULE_DIRS = (".agents", "sql/varka/.agents")
COMMANDS = {}
SELF_TESTS = []
# --base REV, before or after the command's own arguments: the commit a branch is compared with.
OPTIONS = {"base": None}
# What `check` runs: functions that return error lines, and functions of a branch's name.
CHECKS = []
BRANCH_CHECKS = []


class Fail(Exception):
    """A usage error or a card that does not parse: exit status 2."""


def read(rel, root=ROOT):
    with open(os.path.join(root, rel), encoding="utf-8") as f:
        return f.read()


def git(*args, root=ROOT):
    out = subprocess.run(["git", *args], cwd=root, capture_output=True, text=True)
    if out.returncode != 0:
        raise Fail(f"git {' '.join(args)}: {out.stderr.strip()}")
    return out.stdout


def milestone(root=ROOT):
    """The number of the milestone whose census the tools write (dev/varka_census.py)."""
    found = re.search(r"^CURRENT = (\d+)$", read("dev/varka_census.py", root), re.M)
    if not found:
        raise Fail("dev/varka_census.py has no line `CURRENT = <n>`")
    return int(found.group(1))


def fanout_dir(root=ROOT):
    return f"sql/varka/plans/m{milestone(root)}/fanout"


def tracked(root=ROOT):
    return git("ls-files", root=root).split("\n")


# ---- Cards and scope (part A) ---------------------------------------------------------------

ID = re.compile(r"^VARKA-(\d+)-[a-z0-9]+(-[a-z0-9]+)*$")
ONCE = ("id", "row", "title", "branch", "sibling", "lowering")
MANY = ("unit", "spark", "edit", "add", "suite", "bench", "not-here", "merged", "test")
MANY += ("no-own-test",)
# A `unit` line: a cast pair, or an entry over a type with the mark the census gives the type and
# the coverage row its note quotes. `~` says that the row reads the type through another
# expression, as `year(ltzy)` reads the date of `ltzy` (dev/varka_census.py).
UNIT = re.compile(
    r"^(?:(?P<entry>entry) (?P<name>\S+) (?P<type>[a-z_]+)(?P<mark>~?)(?: \| (?P<row>[^|`]+))?"
    r"|cast (?P<source>[a-z_]+) (?P<target>[a-z_]+))$"
)
UNIT_FORM = "`entry <name> <type>[~][ | <coverage row>]` or `cast <from> <to>`"
Unit = collections.namedtuple("Unit", "kind a b mark row")
# What an `edit` or `add` line holds after its bar: the place, the condition, the code to copy
# and the result, so that the builder decides none of them.
WHAT_FORM = "where: <place>; when: <condition>; copy: <code to copy>; result: <what it does>"
WHAT = re.compile(r"^where: .+; when: .+; copy: .+; result: .+$")
# The files that every task's new coverage rows write: the Scala table, what its regeneration
# writes (dev/varka_regen_generated.sh), and the matrix's skips. The two-lane census stays in
# milestone 8's folder, where VarkaCoverageSuite renders it.
COVERAGE_SUITE = (
    "sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
    "VarkaCoverageSuite.scala"
)
SKIPS = "sql/varka/matrix/skips.tsv"
SHARED = (
    "sql/varka/coverage.json",
    "sql/varka/emitted_bytes.json",
    "sql/varka/width_audit.json",
    "docs/sql-varka.md",
    "sql/varka/plans/m8/results/VARKA-612-refused.txt",
)
# How VarkaCoverageHarnessSuite names the tests it makes from a coverage row, as sbt's report
# writes them: `<factory>():<family>: <sql> <sentence>`. The third field says which rows the
# factory takes: every row, a row with a domain, or a row whose form is `predicate`.
HARNESS_TESTS = (
    ("everyRow", "matches the row engine under both consumers", "every"),
    ("ansiForm", "raises under ANSI only where the row engine does", "every"),
    (
        "domains",
        "is answered inside its domain and where it is unknown, and declined outside with the "
        "verdict's status, in a projection and a filter",
        "domain",
    ),
    ("partitions", "splits every fixture into true, false and unknown rows", "predicate"),
    ("nullTestConditions", "under IS NULL and IS NOT NULL fuses as a CASE condition", "predicate"),
    ("booleanOutputs", "as a boolean output matches the row engine", "predicate"),
)
# A JUnit test's name in sbt's report: `<method>()`, a factory's `<factory>():<sentence>`, or a
# parameterized test's `<method>(<parameter types>):<n>`.
JUNIT_NAME = re.compile(r"^([A-Za-z_]\w*)\(([^()]*)\)(:.+)?$")
JUNIT_FORM = "`<method>()`, `<factory>():<sentence>` or `<method>(<types>):<n>`"
BLOCKS = {
    "coverage": ("family", "form", "note", "domain", "executable", "verified", "ansi-declined"),
    "decline": ("reason", "test"),
    "skip": ("suite", "test", "verdict", "reason"),
}
# What a merged pull request's paths have become since. A path is matched before it is looked up
# among the plan's own names; the class is what the plan must then name. Each line names the row
# that moved the path.
MOVED = (
    (r"sql/varka/plans/m\d+/census_curated\.txt", "curated", "VARKA-654 part a"),
    (r"sql/varka/plans/m\d+/census\.tsv", "census", "VARKA-654 part a"),
    (r"sql/varka/plans/m\d+/casts(_fused|_suites)?\.tsv", "casts", "VARKA-654 part a"),
    (
        r"sql/varka/plans/m\d+/PLAN\.md",
        "lead",
        "VARKA-646: a row's status is a file the lead keeps",
    ),
    (r"sql/varka/plans/m\d+/VARKA-\d+\.md", "plan", "VARKA-658: the task's plan is generated"),
    (
        r"sql/catalyst/src/test/scala/.*/VarkaExpressionCompilerSuite\.scala",
        "suite",
        "VARKA-658: a task's compile tests are in its own suite",
    ),
)


def parse_unit(name, value):
    """A `unit` line's value: an entry, its type, the type's mark ("" or "~") and the coverage
    row to quote ("" for none), or a cast's two types."""
    found = UNIT.match(value)
    if not found:
        why = "; a `^` type, fused in part, is not counted as fused" if "^" in value else ""
        raise Fail(f"{name}: `unit: {value}` is no {UNIT_FORM}{why}")
    if not found["entry"]:
        return Unit("cast", found["source"], found["target"], "", "")
    if found["mark"] and not found["row"]:
        raise Fail(f"{name}: `unit: {value}`: a `~` type names the coverage row its note quotes")
    return Unit("entry", found["name"], found["type"], found["mark"], found["row"] or "")


def units_of(card):
    return [parse_unit(card["id"][0], value) for value in card["unit"]]


def parse_card(text, name="card"):
    """A card's lines as {key: [value, ...]}; a block key's value is a dict of its own lines."""
    card, block = {}, None
    for n, line in enumerate(text.split("\n"), 1):
        if not line.strip() or line.startswith("#"):
            continue
        if re.search(r"[^\x20-\x7e]", line):
            raise Fail(f"{name}:{n}: a character that is not printable ASCII")
        key, sep, value = line.partition(": ")
        if not sep or not value.strip():
            raise Fail(f"{name}:{n}: not `key: value`")
        value = value.strip()
        head, _, tail = key.partition("-")
        if key in BLOCKS:
            block = {key: value}
            card.setdefault(key, []).append(block)
        elif head in BLOCKS and tail in BLOCKS[head]:
            if block is None or head not in block:
                raise Fail(f"{name}:{n}: `{key}` before its `{head}` line")
            block.setdefault(tail, []).append(value)
        elif key in ONCE or key in MANY:
            block = None
            card.setdefault(key, []).append(value)
        else:
            raise Fail(f"{name}:{n}: unknown key `{key}`")
    for key in ONCE:
        if len(card.get(key, [])) != 1:
            raise Fail(f"{name}: `{key}` must be given once")
    found = ID.match(card["id"][0])
    if not found or found.group(1) != card["row"][0] or len(card["id"][0]) > 60:
        raise Fail(f"{name}: `id` must be VARKA-<row>-<words>, at most 60 characters")
    if len(f"[VARKA-{card['row'][0]}] {card['title'][0]}") > 80:
        raise Fail(f"{name}: the title with its `[VARKA-<row>] ` is over 80 characters")
    if not 1 <= len(card.get("unit", [])) <= 4:
        raise Fail(f"{name}: one to four `unit` lines")
    for unit in card["unit"]:
        parse_unit(name, unit)
    if re.search(r'["`$\\]', card["title"][0]):
        raise Fail(f"{name}: the title holds a quote, a backtick, a dollar or a backslash")
    for key in ("spark", "coverage", "bench"):
        if not card.get(key):
            raise Fail(f"{name}: at least one `{key}` line")
    for key in ("edit", "add", "suite", "bench"):
        for value in card.get(key, []):
            if " | " not in value:
                raise Fail(f"{name}: `{key}: {value}` needs ` | ` and a second field")
            what = value.partition(" | ")[2]
            if key in ("edit", "add") and not re.match(WHAT, what):
                raise Fail(f"{name}: `{key}: {value[:60]}...` is not `{WHAT_FORM}`")
    for row in card["coverage"]:
        forms = (["projection"], ["predicate"])
        if len(row.get("family", [])) != 1 or row.get("form") not in forms:
            raise Fail(f"{name}: `coverage: {row['coverage']}` needs one family and one form")
    for skip in card.get("skip", []):
        if any(len(skip.get(k, [])) != 1 for k in BLOCKS["skip"]):
            raise Fail(f"{name}: `skip: {skip['skip']}` needs suite, test, verdict and reason")
    for decline in card.get("decline", []):
        if any(len(decline.get(k, [])) != 1 for k in BLOCKS["decline"]):
            raise Fail(f"{name}: `decline: {decline['decline']}` needs a reason and a test")
    sibling = card["sibling"][0].split(" | ", 2)
    if len(sibling) != 3 or "/src/test/" not in sibling[1]:
        raise Fail(f"{name}: `sibling` is `<commit> | <a test file of it> | <what to copy>`")
    for value in card.get("suite", []):
        if value.partition(" | ")[0] not in ("catalyst", "sql"):
            raise Fail(f"{name}: `suite: {value}`: the module is catalyst or sql")
    test_errors(name, card)
    return card


def harness_names(row):
    """The names sbt's report gives the tests that the coverage harness makes from one row."""
    kinds = {"every"} | ({"domain"} if row.get("domain") else set())
    kinds |= {"predicate"} if row.get("form") == ["predicate"] else set()
    stem = f"{row['family'][0]}: {row['coverage']}"
    return [f"{factory}():{stem} {tail}" for factory, tail, kind in HARNESS_TESTS if kind in kinds]


def test_errors(name, card):
    """The rule of a card's tests: every card names a test, by the name sbt's report gives it;
    a card that changes main source names one in a test file of its own, or says with
    `no-own-test` why its coverage rows' tests are enough."""
    own = [v.partition(" | ")[0] for key in ("edit", "add") for v in card.get(key, [])]
    suites = [v.partition(" | ")[2] for v in card.get("suite", [])]
    made = [test for row in card["coverage"] for test in harness_names(row)]
    files = 0
    for value in card.get("test", []):
        where, sep, test = value.partition(" | ")
        if where == "coverage":
            if test not in made:
                raise Fail(f"{name}: `test: {value[:60]}...` is no name the harness gives a row")
        elif not sep or where not in own or "/src/test/" not in where:
            raise Fail(f"{name}: `test: {value}` names no test file of the card's `edit` and `add`")
        elif os.path.basename(where).rsplit(".", 1)[0] not in suites:
            raise Fail(f"{name}: `test: {value}`: no `suite` line names the file's suite")
        elif where.endswith(".java") and not JUNIT_NAME.match(test):
            raise Fail(f"{name}: `test: {value[:60]}...`: a JUnit test is {JUNIT_FORM}")
        else:
            files += 1
    if not card.get("test"):
        raise Fail(f"{name}: at least one `test` line")
    claims = card.get("no-own-test", [])
    if len(claims) > 1 or (claims and files):
        raise Fail(f"{name}: `no-own-test` is given once, on a card whose tests are all `coverage`")
    if any("/src/main/" in path for path in own) and not files and not claims:
        raise Fail(f"{name}: main source changes, so a `test` in a test file, or `no-own-test`")


def load_card(path, root=ROOT):
    rel = os.path.relpath(os.path.abspath(path), root)
    card = parse_card(read(rel, root), rel)
    if os.path.basename(rel) != card["id"][0] + ".txt":
        raise Fail(f"{rel}: the file is not named for its id")
    return rel, card


def names(card, m):
    """Every file the task's plan names, as {path: (class, what)}, in the order they are met."""
    out = {}
    for key, cls in (("edit", "edit"), ("add", "add")):
        for value in card.get(key, []):
            path, _, what = value.partition(" | ")
            out[path] = (cls, what)
    out[COVERAGE_SUITE] = ("row", "the coverage rows, in the Scala table")
    for path in SHARED:
        out[path] = ("record", "written by the regeneration")
    if card.get("skip"):
        out[SKIPS] = ("skip", "the matrix skips")
    folder = f"sql/varka/plans/m{m}"
    if any(u.startswith("entry ") for u in card["unit"]):
        out[f"{folder}/census_curated.txt"] = ("curated", "each entry's line")
    out[f"{folder}/census.tsv"] = ("census", "written by the regeneration")
    if any(u.startswith("cast ") for u in card["unit"]):
        for name in ("casts.tsv", "casts_fused.tsv", "casts_suites.tsv"):
            out[f"{folder}/{name}"] = ("casts", "written by the regeneration")
    out[f"{folder}/fanout/{card['id'][0]}.md"] = ("plan", "its Outcome section alone")
    return out


def classify(path, named, moved=False):
    """How the plan names `path`: its class, or None. With `moved`, a path of a merged commit
    is first taken through MOVED."""
    if moved:
        for pattern, cls, _ in MOVED:
            if re.fullmatch(pattern, path):
                if cls == "lead":
                    return cls
                if cls == "suite":
                    own = [p for p, (c, _) in named.items() if c in ("add", "edit")]
                    return cls if any("/src/test/" in p for p in own) else None
                return cls if any(c == cls for c, _ in named.values()) else None
    return named[path][0] if path in named else None


def merge_base(root=ROOT):
    """The commit a branch's changes are counted from: --base, else VARKA_DIFF_BASE, which CI
    sets, else the merge base with origin/master."""
    given = OPTIONS["base"] or os.environ.get("VARKA_DIFF_BASE")
    return given or git("merge-base", "HEAD", "origin/master", root=root).strip()


def changed_paths(root=ROOT):
    paths = git("diff", "--name-only", "--no-renames", merge_base(root), root=root).split("\n")
    paths += git("ls-files", "--others", "--exclude-standard", root=root).split("\n")
    return sorted({p for p in paths if p})


def scope(card, against=None, root=ROOT):
    """(lines, unnamed): one line a changed path with how the plan names it."""
    named = names(card, milestone(root))
    if against:
        # Against the first parent: `git show` of a clean merge lists no file.
        paths = git("diff", "--name-only", "--no-renames", against + "^1", against, root=root)
        paths = sorted(p for p in paths.split("\n") if p)
        if not paths:
            raise Fail(f"{against} changes no file, so there is nothing to check")
    else:
        paths = changed_paths(root)
    lines, unnamed = [], 0
    for path in paths:
        cls = classify(path, named, moved=bool(against))
        unnamed += cls is None
        lines.append(f"{path}\t{cls or 'NOT NAMED'}")
    return lines, unnamed


def added_text(diff):
    """The lines a diff adds, joined by spaces, with the `"..." + "..."` of a Java or Scala
    string written over several lines closed up."""
    lines = [x[1:].strip() for x in diff.split("\n") if x.startswith("+") and x[:3] != "+++"]
    return re.sub(r'"\s*\+\s*"', "", " ".join(lines))


def sought(where, test):
    """What the scope check seeks in the lines a change adds to a test file. In a `.java` file a
    test `<method>()` is sought as `void <method>(`, and a factory-made or a parameterized test
    by its method alone, ` <method>(`: the source holds no such test's whole name. Any other
    name, a ScalaTest sentence, is sought as written."""
    found = JUNIT_NAME.match(test) if where.endswith(".java") else None
    if not found:
        return test
    plain = not found.group(2) and not found.group(3)
    return f"void {found.group(1)}(" if plain else f" {found.group(1)}("


def tests_missing(card, diff_of):
    """The card's tests that the change does not add. `diff_of(path)` is the change's diff of a
    file. A `coverage` test is the row file's own and is not sought."""
    missing = []
    for value in card.get("test", []):
        where, _, test = value.partition(" | ")
        if where != "coverage" and sought(where, test) not in " " + added_text(diff_of(where)):
            missing.append(f"the test `{test}` is not in the lines the change adds to {where}")
    return missing


def change_diff(against=None, root=ROOT):
    """A function of a path: the diff of a merged commit, or of the branch against its base,
    where a file git does not track yet is added whole."""

    def diff_of(path):
        if against:
            return git("diff", against + "^1", against, "--", path, root=root)
        if git("ls-files", "--others", "--exclude-standard", "--", path, root=root).strip():
            return "".join("+" + line for line in read(path, root).splitlines(keepends=True))
        return git("diff", merge_base(root), "--", path, root=root)

    return diff_of


def scope_errors(card, against=None, root=ROOT):
    """(lines, errors): the changed paths with their classes, and one error a path the plan does
    not name and a test of the card that the change does not add. A pilot's card is held to its
    tests against its merged commit alone."""
    lines, _ = scope(card, against, root)
    errors = [
        x.split("\t")[0] + " is changed and the plan does not name it"
        for x in lines
        if x.endswith("NOT NAMED")
    ]
    if against or not card.get("merged"):
        errors += tests_missing(card, change_diff(against, root))
    return lines, errors


def cmd_scope(argv):
    if not argv:
        raise Fail("usage: scope CARD [--against REV]")
    _, card = load_card(argv[0])
    against = argv[argv.index("--against") + 1] if "--against" in argv else None
    lines, errors = scope_errors(card, against)
    for line in lines:
        print(line)
    for e in errors[sum(x.endswith("NOT NAMED") for x in lines) :]:
        print(f"fanout: scope: {e}")
    unnamed = sum(x.endswith("NOT NAMED") for x in lines)
    print(f"fanout: scope: {len(lines)} file(s), {unnamed} not named by the plan")
    return 1 if errors else 0


COMMANDS["scope"] = cmd_scope


# What an `edit` line's `where` names as there already: `the <kind> <Name>`, a name with a capital.
NAMED = re.compile(r"\bthe (record|class|object|enum|interface|method|table) ([a-z_]*[A-Z]\w*)")


def where_errors(card, text_of):
    """One error for each type that an `edit` line's `where` names and its file does not declare,
    and each method or table that the file does not mention. `text_of(path)` is the file's text."""
    errors = []
    for value in card.get("edit", []):
        path, _, what = value.partition(" | ")
        for kind, name in NAMED.findall(what.partition("; when: ")[0]):
            declared = kind not in ("method", "table")
            pattern = rf"\b{kind}\s+{name}\b" if declared else rf"\b{name}\b"
            if not re.search(pattern, text_of(path)):
                errors.append(f"`edit: {path}`: the file has no {kind} {name}")
    return errors


def card_errors(root=ROOT):
    """Every card parses; a pilot's merged commit touched only files its plan names; what an
    `edit` line names is in its file, in a pilot's merged commit or in the working tree."""
    errors = []
    folder = fanout_dir(root)
    top = os.path.join(root, folder)
    for name in sorted(os.listdir(top)) if os.path.isdir(top) else []:
        if not name.endswith(".txt"):
            continue
        try:
            _, card = load_card(os.path.join(top, name), root)
            merged = card.get("merged")

            def text_of(path):
                if merged:
                    return git("show", f"{merged[0]}:{path}", root=root)
                there = os.path.exists(os.path.join(root, path))
                return read(path, root) if there else ""

            errors += [f"{folder}/{name}: {e}" for e in where_errors(card, text_of)]
            for commit in card.get("merged", []):
                _, found = scope_errors(card, commit, root)
                errors += [f"{folder}/{name}: {commit}: {e}" for e in found]
        except Fail as e:
            errors.append(str(e))
    return errors


def kept_cards(folder, branch, root=ROOT):
    """One error for each card of the base that names `branch`, is not merged there, and is gone
    or edited in the working tree."""
    base, errors = merge_base(root), []
    held = git("ls-tree", "--name-only", base, folder + "/", root=root).split("\n")
    for rel in (p for p in held if p.endswith(".txt")):
        text = git("show", f"{base}:{rel}", root=root)
        card = parse_card(text, rel)
        if card["branch"][0] != branch or card.get("merged"):
            continue
        if not os.path.exists(os.path.join(root, rel)) or read(rel, root) != text:
            errors.append(f"{rel}: the branch it names removes or edits it")
    return errors


def branch_errors(branch):
    """On the branch a card names, every changed file is one its plan names. A card the base
    already has stays as it is there, so a branch cannot drop or edit its own card."""
    folder = fanout_dir()
    top = os.path.join(ROOT, folder)
    changed = kept_cards(folder, branch) if branch else []
    if changed:
        return changed
    for name in sorted(os.listdir(top)) if branch and os.path.isdir(top) else []:
        if name.endswith(".txt"):
            _, card = load_card(os.path.join(top, name))
            if card["branch"][0] == branch and not card.get("merged"):
                return [f"{folder}/{name[:-4]}.md: {e}" for e in scope_errors(card)[1]]
    return []


CHECKS.append(card_errors)
BRANCH_CHECKS.append(branch_errors)

CARD = """id: VARKA-9-abs-int
row: 9
title: Fuse abs over an int
branch: varka-9a-abs-int
unit: entry abs int
unit: cast time ntz
spark: Abs.nullSafeEval: the answer
sibling: 0000000 | sql/a/src/test/java/VarkaAbsLongSuite.java | the long arm
lowering: one node
edit: sql/a/src/main/java/VarkaNodeCompiler.java | where: w; when: c; copy: k; result: r
add: sql/a/src/test/java/VarkaAbsIntSuite.java | where: w; when: c; copy: k; result: r
test: sql/a/src/test/java/VarkaAbsIntSuite.java | absOverAnInt()
test: coverage | everyRow():Integer arithmetic: abs(i) matches the row engine under both consumers
coverage: abs(i)
coverage-family: Integer arithmetic
coverage-form: projection
coverage-domain: i > -2147483648
skip: checkIntOverflow=false
skip-suite: VarkaCoverageHarnessSuite
skip-test: Integer arithmetic: abs(i) is answered
skip-verdict: fails
skip-reason: the check is off by design
suite: catalyst | VarkaAbsIntSuite
bench: none | no baseline class holds an int abs
"""


def test_history():
    """Over a repository of its own: a merge commit is read against its first parent, and a
    branch that drops or edits its own card is told so."""
    folder = "sql/varka/plans/m9/fanout"
    rel = f"{folder}/VARKA-9-abs-int.txt"
    with tempfile.TemporaryDirectory() as root:

        def commit(name, text, message):
            path = os.path.join(root, name)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w", encoding="utf-8") as f:
                f.write(text)
            run("add", "-A")
            run("commit", "-q", "-m", message)

        def run(*args):
            who = ("-c", "user.name=t", "-c", "user.email=t@example.com")
            return git(*who, "-c", "core.hooksPath=/dev/null", *args, root=root)

        run("init", "-q", "-b", "master")
        commit("dev/varka_census.py", "CURRENT = 9\n", "census")
        commit(rel, CARD, "card")
        run("checkout", "-q", "-b", "side")
        commit("stray/File.java", "class File {}\n", "stray")
        run("checkout", "-q", "master")
        run("merge", "-q", "--no-ff", "-m", "merge", "side")
        lines, unnamed = scope(parse_card(CARD), "HEAD", root)
        assert (lines, unnamed) == (["stray/File.java\tNOT NAMED"], 1), lines
        assert "+class File {}" in change_diff("HEAD", root)("stray/File.java")
        run("commit", "-q", "--allow-empty", "-m", "nothing")
        try:
            scope(parse_card(CARD), "HEAD", root)
            raise AssertionError("a commit that changes no file was accepted")
        except Fail:
            pass
        before, OPTIONS["base"] = OPTIONS["base"], "HEAD"
        try:
            assert kept_cards(folder, "varka-9a-abs-int", root) == []
            for text in (CARD.replace("branch: varka-9a", "branch: varka-9z"), None):
                if text is None:
                    os.remove(os.path.join(root, rel))
                else:
                    with open(os.path.join(root, rel), "w", encoding="utf-8") as f:
                        f.write(text)
                assert len(kept_cards(folder, "varka-9a-abs-int", root)) == 1, text
                assert kept_cards(folder, "another", root) == []
        finally:
            OPTIONS["base"] = before


SELF_TESTS.append(test_history)


def test_cards():
    card = parse_card(CARD)
    named = "where: the record IntNeg, after the method that reads it; when: c; copy: k; result: r"
    spot = card | {"edit": [f"a.java | {named}"]}
    assert where_errors(spot, lambda path: "record IntNeg(int x) {}") == []
    assert where_errors(spot, lambda path: "permits IntNeg,") == [
        "`edit: a.java`: the file has no record IntNeg"
    ]
    assert card["coverage"][0]["domain"] == ["i > -2147483648"], card
    for bad, why in (
        (CARD.replace("row: 9", "row: 8"), "`id` must be"),
        (CARD.replace("unit: entry abs int", "unit: abs int"), "is no `entry"),
        (CARD.replace("abs int\n", "abs int~\n"), "names the coverage row its note quotes"),
        (CARD.replace("abs int\n", "abs int~~ | abs(i)\n"), "is no `entry"),
        (CARD.replace("abs int\n", "abs ~int | abs(i)\n"), "is no `entry"),
        (CARD.replace("abs int\n", "abs int~ | a | b\n"), "is no `entry"),
        (CARD.replace("abs int\n", "abs int^ | abs(i)\n"), "is not counted as fused"),
        (CARD.replace("cast time ntz", "cast time ntz~"), "is no `entry"),
        (CARD.replace("coverage-form: projection\n", ""), "one family and one form"),
        (CARD.replace("skip-verdict: fails\n", ""), "needs suite, test, verdict"),
        (CARD + "colour: red\n", "unknown key"),
        (CARD.replace("suite: catalyst |", "suite: hive |"), "the module is catalyst or sql"),
        (CARD.replace("title: Fuse abs", "title: Fuse `abs`"), "the title holds"),
        (CARD.replace("lowering: one node\n", ""), "`lowering` must be given once"),
        (CARD.replace("; copy: k", "", 1), "is not `where: <place>; when:"),
        (
            CARD.replace("0000000 | sql/a/src/test/java/VarkaAbsLongSuite.java | ", "0000000 | "),
            "`sibling` is",
        ),
        (
            CARD.replace("test: sql/a/src/test/java/VarkaAbsIntSuite.java | absOverAnInt()\n", ""),
            "main source changes",
        ),
        (
            CARD.replace("| absOverAnInt()", "| absOverAnInt()\nno-own-test: the harness"),
            "`no-own-test` is given once",
        ),
        (CARD.replace("| everyRow():", "| partitions():"), "is no name the harness gives"),
        (CARD.replace("| everyRow():Integer", "| Integer"), "is no name the harness gives"),
        (CARD.replace("| absOverAnInt()", "| abs of an int fuses"), "a JUnit test is"),
        (CARD.replace("suite: catalyst | VarkaAbsIntSuite\n", ""), "no `suite` line names"),
        (
            CARD.replace("test: sql/a/src/test/java/VarkaAbsIntSuite.java", "test: sql/b/X.java"),
            "names no test file",
        ),
    ):
        try:
            parse_card(bad)
            raise AssertionError(why)
        except Fail as e:
            assert why in str(e), (why, str(e))
    named = names(card, 9)
    classes = [c for c, _ in named.values()]
    assert classes == [
        "edit",
        "add",
        "row",
        "record",
        "record",
        "record",
        "record",
        "record",
        "skip",
        "curated",
        "census",
        "casts",
        "casts",
        "casts",
        "plan",
    ], classes
    claim = CARD.replace(
        "test: sql/a/src/test/java/VarkaAbsIntSuite.java | absOverAnInt()\n",
        "no-own-test: the harness covers the answers\n",
    )
    assert parse_card(claim)["no-own-test"] == ["the harness covers the answers"]
    diff = '+++ b/X.java\n+  @DisplayName("abs of an int "\n+      + "fuses")\n'
    diff += "+  void absOverAnInt() {\n"
    assert added_text(diff) == '@DisplayName("abs of an int fuses") void absOverAnInt() {'
    assert tests_missing(card, lambda path: diff) == []
    gone = tests_missing(card, lambda path: diff.replace("absOverAnInt", "absOverALong"))
    assert gone == [
        "the test `absOverAnInt()` is not in the lines the change adds to "
        "sql/a/src/test/java/VarkaAbsIntSuite.java"
    ], gone
    scala = card | {"test": ["sql/a/src/test/scala/VarkaAbsSuite.scala | abs of an int fuses"]}
    assert tests_missing(scala, lambda path: diff) == []
    java = "sql/a/src/test/java/VarkaAbsIntSuite.java"
    assert sought(java, "everyCase():t + dt agrees with the row engine") == " everyCase("
    assert sought(java, "slice(String, VarkaA$Mode):1") == " slice("
    assert sought(java, "absOverAnInt()") == "void absOverAnInt("
    made = harness_names(card["coverage"][0])
    assert [name.split("(")[0] for name in made] == ["everyRow", "ansiForm", "domains"], made
    assert made[2].endswith(
        "abs(i) is answered inside its domain and where it is unknown, "
        "and declined outside with the verdict's status, in a projection and a filter"
    )
    filter_row = {"coverage": "d < d2", "family": ["Predicates"], "form": ["predicate"]}
    assert len(harness_names(filter_row)) == 5
    assert (
        "partitions():Predicates: d < d2 splits every fixture into true, false and unknown rows"
        in harness_names(filter_row)
    )
    assert named[COVERAGE_SUITE][0] == "row" and named[SKIPS][0] == "skip"
    assert "sql/varka/plans/m9/fanout/VARKA-9-abs-int.md" in named, list(named)
    then = "sql/varka/plans/m8/census.tsv"
    assert classify(then, named, moved=True) == "census"
    assert classify(then, named) is None
    assert classify("sql/varka/plans/m8/PLAN.md", named, moved=True) == "lead"
    assert classify("sql/varka/plans/m8/PLAN.md", named) is None
    assert classify("sql/varka/plans/m8/VARKA-621.md", named, moved=True) == "plan"
    assert classify("docs/sql-varka.md", named) == "record"
    compiler_suite = "sql/catalyst/src/test/scala/a/VarkaExpressionCompilerSuite.scala"
    assert classify(compiler_suite, named, moved=True) == "suite"
    assert classify("sql/a/VarkaVectorWalk.java", named, moved=True) is None
    no_test = {p: v for p, v in named.items() if "/src/test/" not in p}
    assert classify(compiler_suite, no_test, moved=True) is None


SELF_TESTS.append(test_cards)

# ---- The names and the quoted rules (part B) ------------------------------------------------

PATH_CLAIM = re.compile(r"^(dev|sql|docs|build|\.github)/[A-Za-z0-9_./-]+$")
CLASS_CLAIM = re.compile(r"^(Varka[A-Za-z0-9]+)(\.java|\.scala|\.[a-z][A-Za-z0-9]*)?$")
# A code span: one or two backticks around text that may wrap over one line end.
SPAN = re.compile(r"(?<!`)(``?)(?!`)((?:(?!\1).)+(?:\n(?:(?!\1).)+)?)\1(?!`)")


def code_spans(text):
    """The text of each code span, paired within a paragraph, its white space closed up."""
    paragraphs = re.split(r"\n\s*\n", text)
    return {" ".join(m.group(2).split()) for p in paragraphs for m in SPAN.finditer(p)}


def path_held(token, paths, dirs):
    """Whether the tree has the file or directory `token`. A `/.../` in it stands for any
    directories, so that a long path can be written short."""
    head, elided, tail = token.partition("/.../")
    if elided:
        return any(p.startswith(head + "/") and p.endswith("/" + tail) for p in paths)
    return token in paths or token.rstrip("/") + "/" in dirs


def name_errors(rel, text, files):
    """The names `text` gives in backticks that the tree does not have: a path under dev, sql,
    docs, build or .github, or a class `Varka...` with no source file of that name."""
    paths = set(files)
    dirs = {f[: i + 1] for f in files for i, c in enumerate(f) if c == "/"}
    stems = {os.path.basename(f).rsplit(".", 1)[0] for f in files}
    errors = []
    for token in sorted(code_spans(text)):
        if PATH_CLAIM.match(token):
            if not path_held(token, paths, dirs):
                errors.append(f"{rel}: `{token}` is no file or directory of the tree")
        else:
            cls = CLASS_CLAIM.match(token)
            if cls and cls.group(1) not in stems:
                errors.append(f"{rel}: `{token}`: no source file is named {cls.group(1)}")
    return errors


def squeeze(text):
    return " ".join(text.split())


def quote_errors(rel, text, rules):
    """The template's quoted rules (`> ` lines, joined while they follow each other) that are
    in no rule file as written."""
    errors, quote = [], []
    for line in text.split("\n") + [""]:
        if line.startswith("> "):
            quote.append(line[2:])
        elif quote:
            wanted = squeeze(" ".join(quote))
            if wanted not in rules:
                errors.append(f"{rel}: no AGENTS.md file holds the quoted rule: {wanted[:70]}")
            quote = []
    return errors


def rule_text(root=ROOT):
    texts = [read(rel, root) for rel in RULE_FILES if os.path.exists(os.path.join(root, rel))]
    for rel in RULE_DIRS:
        top = os.path.join(root, rel)
        for name in sorted(os.listdir(top)) if os.path.isdir(top) else []:
            if name.endswith(".md"):
                texts.append(read(f"{rel}/{name}", root))
    return squeeze(" ".join(texts))


def check_errors(root=ROOT):
    files = tracked(root)
    errors = name_errors(GUIDE, read(GUIDE, root), files)
    if os.path.exists(os.path.join(root, TEMPLATE)):
        template = read(TEMPLATE, root)
        errors += name_errors(TEMPLATE, template, files)
        errors += quote_errors(TEMPLATE, template, rule_text(root))
    return errors


CHECKS.append(check_errors)


def test_names():
    files = ["dev/varka_emit.sh", "sql/x/VarkaNodeCompiler.java", "sql/varka/skills/a.md"]
    text = "`dev/varka_emit.sh` `dev/varka_gone.sh` `sql/varka/skills/` `VarkaNodeCompiler`"
    text += " `VarkaLost.emitValue` `m4/PLAN.md` `VarkaNodeCompiler.java` `<Class>.java`"
    text += " `sql/.../VarkaNodeCompiler.java` `sql/.../VarkaLost.java`"
    got = name_errors("g", text, files)
    assert got == [
        "g: `VarkaLost.emitValue`: no source file is named VarkaLost",
        "g: `dev/varka_gone.sh` is no file or directory of the tree",
        "g: `sql/.../VarkaLost.java` is no file or directory of the tree",
    ], got
    wrapped = "run `git show\nHEAD` and ``a ` b``, then `dev/varka_lost.sh`\n\nodd ` one\n\n"
    assert name_errors("g", wrapped + "`VarkaLost`", files) == [
        "g: `VarkaLost`: no source file is named VarkaLost",
        "g: `dev/varka_lost.sh` is no file or directory of the tree",
    ]
    rules = squeeze("**Never `git stash`.** The stash list is one per repository.")
    kept = "> **Never `git stash`.** The stash\n> list is one per repository.\n\ntext\n"
    assert quote_errors("t", kept, rules) == []
    assert len(quote_errors("t", "> Never stash anything.\n", rules)) == 1


SELF_TESTS.append(test_names)

# ---- Plans (part B) -------------------------------------------------------------------------

END = "<!-- end of the generated plan -->"
# The Outcome that `plan --write` leaves below the end marker: its heading and its three
# fields, each empty. The oracle's `card` step fails until each field has text after it.
HEADING = "## 9. Outcome"
FIELDS = ("Built", "Plan gaps", "Oracle failures")
OUTCOME = (
    f"\n{HEADING}\n\nTo be written by the builder before the oracle runs (section 4, step 2).\n"
    "Keep the heading and the three fields. Write after each colon: what was built; each\n"
    "place where the plan was wrong or left a choice; each oracle run that failed, with its\n"
    "step and the fix. Write `none` where there is nothing to say.\n\n"
) + "".join(f"- {field}:\n" for field in FIELDS)
# How the plan's section 2 marks a file of the sibling's commit, by the first pattern that
# matches its path.
SIBLING = (
    (r"/benchmarks/|Benchmark\.(java|scala)$", "benchmark: do not copy"),
    (r"/src/main/", "main source: read what this section's first paragraph names"),
    (r"/src/test/", "test: do not copy; read it for a helper the marked file calls"),
    (
        r"^docs/sql-varka\.md$|^sql/varka/[a-z_]+\.(json|tsv)$"
        r"|^sql/varka/plans/m\d+/(census|casts|casts_fused|casts_suites)\.tsv$|^SKILLS\.md$",
        "generated: never copy, never edit",
    ),
    (r"", "plan, note or tool: do not copy"),
)
# The fields of a row of VarkaCoverageSuite's table that a card gives, in the order written.
ROW_FIELDS = ("note", "domain", "executable")


def completes(types, fused, unit_type):
    """Whether `unit_type` is the last of the types the entry admits (groups expanded, a `!` type
    left out) that is not fused (a `^` type is not), as dev/varka_census.py holds `need`: over the
    types but the nanosecond ones, whose need its section [nanos] gives."""
    if types == "legal" or fused == "matrix":
        return False
    from varka_census import NS, expand

    admitted = expand(",".join(x for x in types.split(",") if x and not x.endswith("!")))
    done = expand(",".join(x for x in fused.split(",") if x and not x.endswith("^")))
    return (set(done) | {unit_type}) - set(NS) == set(admitted) - set(NS)


def marked(fields, unit_type):
    """The type as the entry's line spells it among its fused types, its mark with it, or None."""
    fused = fields[3 if len(fields) == 7 else 5].split(",")
    return next((t for t in fused if t.rstrip("~^") == unit_type), None)


def curated_line(text, entry):
    """The entry's line of the curated census and its fields, or (None, None)."""
    for line in text.split("\n"):
        fields = line.split("|")
        if fields[0] == entry and len(fields) in (7, 9) and not line.startswith("#"):
            return line, fields
    return None, None


def quoting(note, unit_type, quote, row):
    """The entry's note with the coverage row quoted: in place of the words that leave the type
    to the card's row, `ltz is row 668's` or `ltz row 668's`, or else at the note's end."""
    said = f"{unit_type} in `{quote}`"
    new, n = re.subn(rf"\b{unit_type} (is )?row {row}'s", lambda _: said, note, count=1)
    return new if n else "; ".join(x for x in (note, said) if x)


def curated_edit(line, fields, unit_type, row, mark="", quote=""):
    """The entry's line with the type, marked, among its fused types and the row among its rows,
    its need `done` where that was the last type, and the coverage row `quote` in its note."""
    at = 3 if len(fields) == 7 else 5
    fused = [t for t in fields[at].split(",") if t]
    rows = [r for r in fields[at + 2].split(",") if r]
    if marked(fields, unit_type):
        return None
    new = list(fields)
    new[at] = ",".join(fused + [unit_type + mark])
    if quote:
        new[at + 3] = quoting(fields[at + 3], unit_type, quote, row)
    if completes(fields[at - 2], fields[at], unit_type):
        new[at + 1] = "done"
    new[at + 2] = ",".join(rows + ([row] if row not in rows else []))
    return "|".join(new)


def base_text(rel, root=ROOT):
    """A file as the branch's merge base has it: what the task starts from."""
    return git("show", f"{merge_base(root)}:{rel}", root=root)


def curated_edits(rel, card, text):
    """(old line, new line) for each entry unit that `text`, the curated census of the branch's
    merge base, does not count as fused; two units of one entry give one edit."""
    edits = []
    for kind, a, b, mark, quote in units_of(card):
        if kind != "entry":
            continue
        now = text
        for old, new in edits:
            now = now.replace(old + "\n", new + "\n")
        line, fields = curated_line(now, a)
        if line is None:
            raise Fail(f"{rel}: `{a}` is no entry of the curated census")
        new = curated_edit(line, fields, b, card["row"][0], mark, quote)
        if new is None and not card.get("merged"):
            held = marked(fields, b)
            raise Fail(
                f"{rel}: `{a}` is fused over `{held}` already; a pilot's card says `merged:`"
            )
        if new is not None:
            first = [i for i, (_, n) in enumerate(edits) if n == line]
            if first:
                edits[first[0]] = (edits[first[0]][0], new)
            else:
                edits.append((line, new))
    return edits


def quote_error(unit, coverage, census):
    """Why the coverage row that a unit quotes does not show the entry over the type, or None:
    `coverage`, a text of coverage.json, has no such row, or the row has no node of the entry's
    class, by `census`, a text of census.tsv, or no operand of the type. The census checks a
    `~` type by the class alone, which a row over another type passes."""
    from varka_census import check_cls_of

    row = next((r for r in json.loads(coverage)["expressions"] if r["sql"] == unit.row), None)
    if row is None:
        return f"`{unit.row}` is no coverage row of the tree"
    cells = [x.split("\t") for x in census.split("\n")]
    cls = next((check_cls_of(x[0], x[1]) for x in cells if x[0] == unit.a and len(x) > 1), ())
    if not set(cls) & set(row["catalyst"]):
        return f"the coverage row `{unit.row}` has no node of `{unit.a}`"
    if unit.b not in [x.split(":")[1] for x in row["operands"]]:
        return f"the coverage row `{unit.row}` reads no `{unit.b}`"
    return None


def held_quotes(rel, card, coverage, census):
    """Fails on a row that a unit quotes and that does not show it, by the merge base's
    coverage.json and census.tsv. A row the card adds is in no record before the regeneration:
    `unit_errors` checks it after that."""
    added = {r["coverage"] for r in card["coverage"]}
    for unit in units_of(card):
        if unit.row and unit.row not in added:
            error = quote_error(unit, coverage, census)
            if error:
                raise Fail(f"{rel}: {error}")


def skip_cells(card):
    return [
        [s["skip"], s["suite"][0], s["test"][0], s["verdict"][0], s["reason"][0]]
        for s in card.get("skip", [])
    ]


def given_files(card, edits, curated_path, curated_now, skips_now):
    """What `files` writes, as {path: text}: the curated census with the edits applied to its
    text of now, and the skip list with the card's lines added at its end. A line already there
    is left, so a second run writes nothing."""
    written = {}
    for old, new in edits:
        if curated_now.count(new + "\n") == 1 and curated_now.count(old + "\n") == 0:
            continue
        if curated_now.count(old + "\n") != 1:
            raise Fail(f"{curated_path}: the line of `{old.split('|')[0]}` is not there once")
        curated_now = curated_now.replace(old + "\n", new + "\n")
        written[curated_path] = curated_now
    held = {tuple(x.split("\t")[:3]): x for x in skips_now.split("\n")}
    added = []
    for cells in skip_cells(card):
        line = "\t".join(cells)
        old = held.get(tuple(cells[:3]))
        if old is None:
            added.append(line + "\n")
        elif old != line:
            raise Fail(f"{SKIPS}: the test `{cells[2]}` has another skip line under {cells[0]}")
    if added:
        written[SKIPS] = skips_now + "".join(added)
    return written


def tree_errors(card, named, tree):
    """The files the plan would name that `tree`, the merge base's, does not bear out: a shared
    file that is gone, and, on a task's card, an `edit` of no file or an `add` of one that is
    there. A pilot's files are those of its merged commit, so its own are not held."""
    errors = []
    for path, (cls, _) in named.items():
        if cls in ("edit", "add"):
            if not card.get("merged") and (path in tree) != (cls == "edit"):
                there = "has" if path in tree else "does not have"
                errors.append(f"`{cls}: {path}`: the tree {there} it")
        elif cls != "plan" and path not in tree:
            errors.append(f"`{path}`, which the tool names as {cls}: the tree does not have it")
    return errors


def bullets(items):
    return "\n".join(f"- {item}" for item in items) if items else "None."


def table_cell(text):
    return text.replace("|", "\\|")


def row_blocks(rel, card):
    """Each coverage row as the plan gives it, for the builder to write in the table."""
    blocks = []
    for row in card["coverage"]:
        odd = [k for k in ("verified", "ansi-declined") if row.get(k)]
        if odd:
            raise Fail(f"{rel}: `coverage-{odd[0]}`: the coverage table's `Row` has no such field")
        lines = [f"    sql: {row['coverage']}"]
        lines += [f"    {key}: {value}" for key in ROW_FIELDS for value in row.get(key, [])]
        head = f"Family `{row['family'][0]}`, form `{row['form'][0]}`:"
        blocks.append(head + "\n\n" + "\n".join(lines))
    return "\n\n".join(blocks)


def sibling_table(rel, card, root=ROOT):
    """The sibling commit's subject and the files it changed against its first parent, each
    marked by what it is to the task. A file the tree has moved or dropped since says so."""
    commit, sibling_test, _ = card["sibling"][0].split(" | ", 2)
    subject = git("show", "-s", "--format=%s", commit, root=root).strip()
    changed = git("diff", "--name-only", "--no-renames", commit + "^1", commit, root=root)
    changed = [p for p in changed.split("\n") if p]
    if sibling_test not in changed:
        raise Fail(f"{rel}: the sibling {commit} did not change {sibling_test}")
    tree = set(git("ls-tree", "-r", "--name-only", merge_base(root), root=root).split("\n"))
    out = [f"`{commit} {subject}`", "", "| file | what it is to you |", "| :--- | :--- |"]
    for path in changed:
        what = [w for pattern, w in SIBLING if re.search(pattern, path)][0]
        if path == sibling_test:
            what = "test: **the file to copy the shape of your tests from**"
        if path not in tree:
            what += f"; no longer at this path, so read it with `git show {commit}:<file>`"
        out.append(f"| `{path}` | {what} |")
    return "\n".join(out)


def render(rel, card, root=ROOT):
    """The task's plan: the template with the card's and the tree's facts."""
    m = milestone(root)
    folder = f"sql/varka/plans/m{m}"
    named = names(card, m)
    tree = set(git("ls-tree", "-r", "--name-only", merge_base(root), root=root).split("\n"))
    errors = tree_errors(card, named, tree)
    if errors:
        raise Fail(f"{rel}: {errors[0]}")
    template = read(TEMPLATE, root)
    digest = hashlib.sha256(template.encode("utf-8")).hexdigest()[:12]
    merged = card.get("merged", [])
    census = base_text(f"{folder}/census.tsv", root)
    held_quotes(rel, card, base_text(COVERAGE_JSON, root), census)
    units = []
    for kind, a, b, mark, _ in units_of(card):
        if kind == "cast":
            where = f"`{folder}/casts.tsv`, the line of `{a}` and `{b}`"
            units.append(f"| `CAST({a} AS {b})` | cast | {where} |")
        else:
            where = f"`{folder}/census_curated.txt`, the line of `{a}`"
            where += f", marked `{b}~`: read through another expression" if mark else ""
            units.append(f"| `{a}` over `{b}` | entry | {where} |")
    edits = curated_edits(rel, card, base_text(f"{folder}/census_curated.txt", root))
    curated = [f"Old, once in the file:\n\n    {old}\n\nNew:\n\n    {new}" for old, new in edits]
    if edits and any(u.row for u in units_of(card)):
        curated.insert(
            0,
            "The entry's note quotes a coverage row of the type. A `~` after the type says that "
            "the\nrow reads it through another expression, not from a column.",
        )
    files = [
        f"| {n} | `{p}` | {c} | {table_cell(w)} |" for n, (p, (c, w)) in enumerate(named.items(), 1)
    ]
    skips = "None: the card names no skip."
    if card.get("skip"):
        body = "\n".join("    " + "<TAB>".join(c) for c in skip_cells(card))
        skips = f"`{SKIPS}`, one line a skip at its end, `<TAB>` standing for one tab:\n\n{body}"
    tests = []
    for value in card.get("test", []):
        where, _, test = value.partition(" | ")
        made = (
            "a test `VarkaCoverageHarnessSuite` makes from the coverage row"
            if where == "coverage"
            else f"in `{where}`"
        )
        tests.append(f"`{test}`, {made}")
    for claim in card.get("no-own-test", []):
        tests.append(
            f"No test file of its own, by the card's claim, which the lead's review "
            f"confirms or rejects: {claim}"
        )
    suites = {
        "catalyst": ["VarkaCoverageSuite"],
        "sql": ["VarkaCoverageHarnessSuite", "VarkaCoverageDifferentialSuite"],
    }
    mine = {module: [] for module in suites}
    for value in card.get("suite", []):
        module, _, suite = value.partition(" | ")
        if module not in suites:
            raise Fail(f"{rel}: `suite: {value}`: the module is catalyst or sql")
        mine[module].append(suite)
    own = [
        f'        flock "$LOCK" build/sbt {"-Phive " if module == "sql" else ""}'
        f"'{module}/testOnly {' '.join('*' + s for s in wanted)}'"
        for module, wanted in mine.items()
        if wanted
    ]
    declines = [
        f'`{d["decline"]}` declines with "{d["reason"][0]}", held by the test "{d["test"][0]}"'
        for d in card.get("decline", [])
    ]
    bench = [
        b[7:] if b.startswith("none | ") else f"`{b.replace(' | ', '`, the section `')}`"
        for b in card["bench"]
    ]
    values = {
        "id": card["id"][0],
        "row": card["row"][0],
        "title": card["title"][0],
        "branch": card["branch"][0],
        "card": rel,
        "plan": rel[:-4] + ".md",
        "milestone": str(m),
        "lowering": card["lowering"][0],
        "units": "\n".join(units),
        "spark": bullets(card["spark"]),
        "sibling": card["sibling"][0].split(" | ", 2)[2],
        "sibling_files": sibling_table(rel, card, root),
        "tests": bullets(tests),
        "own_suites": "\n".join(own) or "        # none: this task has no suite of its own",
        "files": "\n".join(files),
        "rows": row_blocks(rel, card),
        "curated": "\n\n".join(curated) or "None: no entry's line changes.",
        "skips": skips,
        "declines": bullets(declines),
        "bench": bullets(bench),
        "suites_catalyst": " ".join("*" + s for s in suites["catalyst"] + mine["catalyst"]),
        "suites_sql": " ".join("*" + s for s in suites["sql"] + mine["sql"]),
        "not_here": bullets(card.get("not-here", [])),
        "merged": f"`{merged[0]}`" if merged else "no",
    }
    used = set(re.findall(r"\{\{([a-z_]+)\}\}", template))
    if used != set(values):
        odd = sorted(used ^ set(values))
        raise Fail(f"{TEMPLATE}: placeholders and the generator's values differ: {odd}")
    body = re.sub(r"\{\{([a-z_]+)\}\}", lambda found: values[found.group(1)], template)
    head = f"<!-- Generated by dev/varka_fanout.py plan from {rel}, template {digest}."
    return f"{head} Do not edit above the end marker. -->\n{body.rstrip()}\n\n{END}\n"


def cmd_plan(argv):
    if not argv:
        raise Fail("usage: plan CARD [--write|--check]")
    rel, card = load_card(argv[0])
    text = render(rel, card)
    path = os.path.join(ROOT, rel[:-4] + ".md")
    old = read(rel[:-4] + ".md") if os.path.exists(path) else ""
    if "--check" in argv:
        same = old.split(END)[0] == text.split(END)[0]
        print(f"fanout: {rel[:-4]}.md is {'current' if same else 'behind its card or the tree'}")
        return 0 if same else 1
    if "--write" in argv:
        tail = old.split(END + "\n", 1)[1] if END + "\n" in old else OUTCOME
        with open(path, "w", encoding="utf-8") as f:
            f.write(text + tail)
        print(f"fanout: wrote {rel[:-4]}.md")
        return 0
    sys.stdout.write(text)
    return 0


def cmd_files(argv):
    """Write what the plan gives word for word: the census lines and the skip lines."""
    if not argv:
        raise Fail("usage: files CARD")
    rel, card = load_card(argv[0])
    if card.get("merged"):
        raise Fail(f"{rel}: a pilot's card of a merged entry writes no file")
    folder = f"sql/varka/plans/m{milestone()}"
    held_quotes(rel, card, base_text(COVERAGE_JSON), base_text(f"{folder}/census.tsv"))
    curated = f"{folder}/census_curated.txt"
    edits = curated_edits(rel, card, base_text(curated))
    for path, text in given_files(card, edits, curated, read(curated), read(SKIPS)).items():
        with open(os.path.join(ROOT, path), "w", encoding="utf-8") as f:
            f.write(text)
        print(f"fanout: wrote {path}")
    return 0


COMMANDS["plan"] = cmd_plan
COMMANDS["files"] = cmd_files


def test_plans():
    card = parse_card(CARD)
    line = "abs|NUM,IVL|same|byte,short,bigint|semantics|330,104|the minimum overflows"
    new = curated_edit(line, line.split("|"), "int", "621")
    want = "abs|NUM,IVL|same|byte,short,bigint,int|semantics|330,104,621|the minimum overflows"
    assert new == want, new
    assert curated_edit(new, new.split("|"), "int", "621") is None
    last = "year|date,ntz,ltz|int|date,ntz~|semantics|340,668|note"
    new = curated_edit(last, last.split("|"), "ltz", "999")
    assert new == "year|date,ntz,ltz|int|date,ntz~,ltz|done|340,668,999|note", new
    # The group ALL holds the nanosecond types, which the need of an entry's line leaves out.
    assert completes("NS,ntz,ltz", "ntz", "ltz") and completes("ntz,ltz", "ntz,ntz_ns", "ltz")
    assert not completes("ALL", "ntz", "ltz")
    part = "abs|NUM|same|byte,dec^|semantics|330|note"
    assert curated_edit(part, part.split("|"), "dec", "9") is None
    assert row_blocks("c", card) == (
        "Family `Integer arithmetic`, form `projection`:\n\n"
        "    sql: abs(i)\n    domain: i > -2147483648"
    ), row_blocks("c", card)
    try:
        row_blocks("c", card | {"coverage": [card["coverage"][0] | {"verified": ["x"]}]})
        raise AssertionError("a field the table does not have")
    except Fail as e:
        assert "has no such field" in str(e), str(e)
    assert skip_cells(card)[0][3:] == ["fails", "the check is off by design"]
    base = "# note\n" + line + "\nacos|double|double||ulp|367|Math\n"
    edits = curated_edits("c", card, base)
    wanted = line.replace("bigint|", "bigint,int|").replace("104|", "104,9|")
    assert edits == [(line, wanted)], edits
    skips = "# note\n"
    got = given_files(card, edits, "m/census_curated.txt", base, skips)
    assert got["m/census_curated.txt"] == base.replace(line, edits[0][1])
    assert got[SKIPS].startswith(skips) and got[SKIPS].count("\t") == 4, got[SKIPS]
    again = given_files(
        card, edits, "m/census_curated.txt", got["m/census_curated.txt"], got[SKIPS]
    )
    assert again == {}, again
    try:
        given_files(card, edits, "m/c.txt", base, got[SKIPS].replace("by design", "by chance"))
        raise AssertionError("another reason for the same test")
    except Fail as e:
        assert "has another skip line" in str(e), str(e)
    try:
        curated_edits("c", card, got["m/census_curated.txt"])
        raise AssertionError("fused already")
    except Fail as e:
        assert "is fused over `int` already" in str(e), str(e)
    named = names(card, 9)
    edit, add = [p for p, (c, _) in named.items() if c in ("edit", "add")]
    tree = {p for p, (c, _) in named.items() if c not in ("add", "plan")}
    assert tree_errors(card, named, tree) == []
    assert tree_errors(card, named, tree - {edit} | {add}) == [
        f"`edit: {edit}`: the tree does not have it",
        f"`add: {add}`: the tree has it",
    ]
    assert tree_errors(card | {"merged": ["0"]}, named, tree - {edit} | {add}) == []
    gone = tree_errors(card, named, tree - {COVERAGE_SUITE})
    assert len(gone) == 1 and "which the tool names as row" in gone[0], gone
    assert table_cell("a | b") == "a \\| b"


SELF_TESTS.append(test_plans)


def test_marks():
    """A card with a plain and a marked type: its lines pass the census's own rule, which the
    same line with the mark dropped fails, and a mark the census spells otherwise is told."""
    import varka_census

    units = "unit: entry hour ltz\nunit: entry year ltz~ | year(ltzy)\n"
    units += "unit: entry datediff ltz~ | datediff(ltzy, dy)\n"
    card = parse_card(
        CARD.replace("unit: entry abs int\n", units)
        .replace("row: 9", "row: 668")
        .replace("id: VARKA-9-", "id: VARKA-668-")
    )
    assert units_of(card)[:2] == [
        Unit("entry", "hour", "ltz", "", ""),
        Unit("entry", "year", "ltz", "~", "year(ltzy)"),
    ], units_of(card)
    hour = "hour|time,ltz|int|time|semantics|340|in UTC"
    year = "year|date,ltz|int|date|semantics|340,668|by its date: `year(d)`; ltz is row 668's"
    diff = "datediff|date,ntz,ltz|int|date|semantics|672,668|ntz is row 672's, ltz row 668's"
    edits = dict(curated_edits("c", card, f"{hour}\n{year}\n{diff}\n"))
    assert edits == {
        hour: "hour|time,ltz|int|time,ltz|done|340,668|in UTC",
        year: "year|date,ltz|int|date,ltz~|done|340,668|by its date: `year(d)`; "
        "ltz in `year(ltzy)`",
        diff: "datediff|date,ntz,ltz|int|date,ltz~|semantics|672,668|ntz is row 672's, "
        "ltz in `datediff(ltzy, dy)`",
    }, edits
    assert quoting("", "ltz", "f(x)", "9") == "ltz in `f(x)`"
    assert quoting("ltz is row 67's", "ltz", "f(x)", "9") == "ltz is row 67's; ltz in `f(x)`"
    index = {"Year": {"date"}, "#sql": {"year(ltzy)": {"Year"}}}

    def claim(line):
        _, types, result, fused, need, rows, note = line.split("|")
        errors = []
        varka_census.row(
            "datetimeExpressions",
            "year",
            "Year",
            types,
            result,
            fused,
            need,
            rows,
            note,
            index,
            errors,
            {},
        )
        return errors

    assert claim(edits[year]) == [], claim(edits[year])
    assert claim(edits[year].replace("~", "")) == [
        "year: no coverage row has a Year node over a ltz operand"
    ]
    assert len(claim(edits[year].replace("ltz in `year(ltzy)`", "ltz"))) == 1
    shown = {
        "year(ltzy)": (["Cast", "Year"], ["Cast:ltz", "Year:date"]),
        "datediff(ltzy, dy)": (["Cast", "DateDiff"], ["Cast:ltz", "DateDiff:date"]),
    }
    coverage = json.dumps(
        {"expressions": [{"sql": q, "catalyst": c, "operands": o} for q, (c, o) in shown.items()]}
    )
    census = "\n".join(
        "\t".join([name, cls] + ["x"] * 5 + ["ltz"])
        for name, cls in (
            ("hour", "HourExpressionBuilder"),
            ("year", "Year"),
            ("datediff", "DateDiff"),
        )
    )
    held_quotes("c", card, coverage, census)
    for old, new, why in (
        ("year(ltzy)", "year(ntz)", "`year(ltzy)` is no coverage row of the tree"),
        ('"Year"', '"Month"', "the coverage row `year(ltzy)` has no node of `year`"),
        ("Cast:ltz", "Cast:ntz", "the coverage row `year(ltzy)` reads no `ltz`"),
    ):
        try:
            held_quotes("c", card, coverage.replace(old, new), census)
            raise AssertionError(why)
        except Fail as e:
            assert why in str(e), str(e)
    own = card | {"coverage": [{"coverage": q} for q in shown]}
    held_quotes("c", own, json.dumps({"expressions": []}), census)
    part = year.replace("|date|", "|date,ltz^|")
    try:
        curated_edits("c", card, f"{hour}\n{part}\n{diff}\n")
        raise AssertionError("a type the census marks already")
    except Fail as e:
        assert "`year` is fused over `ltz^` already" in str(e), str(e)
    with tempfile.TemporaryDirectory() as root:

        def told(old="", new="", coverage=coverage):
            files = {
                "dev/varka_census.py": "CURRENT = 9\n",
                "sql/varka/plans/m9/casts.tsv": "\t".join(["time", "ntz"] + ["x"] * 7),
                "sql/varka/plans/m9/census.tsv": census,
                COVERAGE_JSON: coverage,
                "sql/varka/plans/m9/census_curated.txt": "\n".join(edits.values()).replace(
                    old, new
                ),
            }
            for rel, text in files.items():
                os.makedirs(os.path.dirname(os.path.join(root, rel)), exist_ok=True)
                with open(os.path.join(root, rel), "w", encoding="utf-8") as f:
                    f.write(text)
            return [e.partition(": ")[2] for e in unit_errors(card, root)]

        assert told() == [], told()
        assert told("int|date,ltz~|done", "int|date,ltz|done") == [
            "`year` holds `ltz`, the card says `ltz~`"
        ]
        assert told("time,ltz|done", "time,ltz~|done") == [
            "`hour` holds `ltz~`, the card says `ltz`"
        ]
        assert told("int|date,ltz~|done", "int|date|done") == [
            "`year` does not hold `ltz`, the card says `ltz~`"
        ]
        assert told(coverage=coverage.replace("Cast:ltz", "Cast:ntz", 1)) == [
            "the coverage row `year(ltzy)` reads no `ltz`"
        ]


SELF_TESTS.append(test_marks)

# ---- The oracle (part C) --------------------------------------------------------------------

STEPS = ("card", "scope", "fused", "regen", "suites", "checks", "bench")
FUSED_TEST = "every documented expression compiles to a fused kernel"
RESULTS = "sql/core/benchmarks/{cls}-jdk25-runner-epyc7763{narrow}-results.txt"
# Where sbt writes its JUnit reports, one `TEST-<package>.<suite>.xml` a suite, of a ScalaTest
# suite and of a JUnit one alike.
REPORT_DIRS = ("sql/catalyst/target/test-reports", "sql/core/target/test-reports")
HARNESS = "VarkaCoverageHarnessSuite"
# The records that hold one entry a coverage row, in one file for all rows.
COVERAGE_JSON = "sql/varka/coverage.json"
BYTES_JSON = "sql/varka/emitted_bytes.json"
AUDIT_JSON = "sql/varka/width_audit.json"


def lock():
    """The command prefix that takes the heavy lock, whose folder is made where it is missing."""
    default = os.path.expanduser("~/proj/.varka-locks/heavy.lock")
    path = os.environ.get("VARKA_HEAVY_LOCK") or default
    if path == "none":
        return []
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    return ["flock", path]


def run(command, log, locked=False):
    """Run a command with its output in `log` and no input, as `build/sbt -batch` runs; True
    when it exits 0. The log of an earlier run is kept beside it, its time in the name."""
    env = dict(os.environ, SPARK_LOCAL_IP="127.0.0.1")
    os.makedirs(os.path.dirname(log), exist_ok=True)
    if os.path.exists(log):
        stem, ext = os.path.splitext(log)
        os.replace(log, f"{stem}-{os.stat(log).st_mtime_ns}{ext}")
    with open(log, "w", encoding="utf-8") as out:
        full = (lock() if locked else []) + command
        done = subprocess.run(
            full, cwd=ROOT, env=env, stdin=subprocess.DEVNULL, stdout=out, stderr=subprocess.STDOUT
        )
        return done.returncode == 0


def jdk_version():
    """java.runtime.version of the JVM sbt would start, JAVA_HOME's or else the first on PATH,
    read as dev/varka_regen_inputs.py reads it; None when no java starts."""
    home = os.environ.get("JAVA_HOME")
    java = os.path.join(home, "bin", "java") if home else "java"
    try:
        out = subprocess.run(
            [java, "-XshowSettings:properties", "-version"], capture_output=True, text=True
        ).stderr
    except OSError:
        return None
    found = re.search(r"java\.runtime\.version = (\S+)", out)
    return found.group(1) if found else None


def jdk_errors(version):
    """Why no JVM step may start: the records and the results files are JDK 25's."""
    if version and re.match(r"25\b", version):
        return []
    return [
        f"the JDK is {version}, not a JDK 25: export "
        "JAVA_HOME=/usr/lib/jvm/java-25-openjdk-amd64 in the shell that runs the oracle"
    ]


def record_rows(path, doc):
    """A record's entries that belong to one coverage row, as {(place..., sql): value}."""
    if path == COVERAGE_JSON:
        return {(r["family"], r["sql"]): r for r in doc["expressions"]}
    if path == AUDIT_JSON:
        return {(width, sql): v for width, rows in doc["widths"].items() for sql, v in rows.items()}
    lanes = doc["lanes"].items()
    return {
        (n, part, sql): v
        for n, parts in lanes
        for part, rows in parts.items()
        for sql, v in rows.items()
    }


def record_errors(card, path, old, new):
    """What the regeneration changed in a record beyond the card's own coverage rows. Each record
    is one file for every row, so the scope check cannot see that another row's entry moved. The
    width audit also holds a head, of which only the `host` block may move."""
    a, b = json.loads(old), json.loads(new)
    own = {r["coverage"] for r in card["coverage"]}
    before, after = record_rows(path, a), record_rows(path, b)
    moved = sorted({k[-1] for k in set(before) | set(after) if before.get(k) != after.get(k)} - own)
    errors = [f"{path}: the entry of `{sql}` changed and it is no row of the card" for sql in moved]
    head = [k for k in set(a) | set(b) if k not in ("host", "widths") and a.get(k) != b.get(k)]
    if path == AUDIT_JSON and head:
        errors.append(f"{path} changed beyond its `host` block and its rows")
    return errors


def passed_tests(report):
    """The names of the test cases of one JUnit report of sbt's that passed: those with no
    failure, error or skipped element."""
    names = set()
    for attrs, closed, body in re.findall(
        r"<testcase\b([^>]*?)(/?)>(.*?)(?=<testcase\b|\Z)", report, re.S
    ):
        found = re.search(r'\bname="([^"]*)"', attrs)
        if found and (closed or not re.search(r"<(failure|error|skipped)\b", body)):
            names.add(html.unescape(found.group(1)))
    return names


def report_text(suite, began, root=ROOT):
    """The text of sbt's reports of one suite that were written since `began`, the start of the
    step: an older report is another run's."""
    texts = []
    for folder in REPORT_DIRS:
        top = os.path.join(root, folder)
        for name in sorted(os.listdir(top)) if os.path.isdir(top) else []:
            full = os.path.join(top, name)
            if name.endswith(f".{suite}.xml") and os.path.getmtime(full) >= began:
                texts.append(read(f"{folder}/{name}", root))
    return "".join(texts)


def card_tests(card):
    """(suite, test) for each `test` line: a `coverage` test is the harness's, any other is the
    suite's that its file is named for."""
    pairs = []
    for value in card.get("test", []):
        where, _, test = value.partition(" | ")
        suite = HARNESS if where == "coverage" else os.path.basename(where).rsplit(".", 1)[0]
        pairs.append((suite, test))
    return pairs


def canceled(log, suite, test):
    """Whether the run's log says `test` of `suite` was canceled or met a failed assumption.
    sbt's report holds such a test as an empty element, as it holds a passed one."""
    log = re.sub(r"\x1b\[[0-9;]*m", "", log)
    if re.search(rf"- {re.escape(test)} !!! CANCELED !!!", log):
        return True
    found = JUNIT_NAME.match(test)
    method = found.group(1) if found else None
    aborted = re.findall(r"Test assumption in test (.*?) failed:", log)
    return any(method and re.search(rf"\b{suite}\b.*\b{method}\b", name) for name in aborted)


def log_text(rel, root=ROOT):
    path = os.path.join(root, rel)
    if not os.path.exists(path):
        return ""
    with open(path, encoding="utf-8", errors="replace") as f:
        return f.read()


def not_passed(wanted, reports, log=""):
    """Why an sbt run that exited 0 is no pass: `testOnly` exits 0 when no test matched its
    filter. `wanted` is (suite, test) pairs, the test None for any test of the suite;
    `reports(suite)` is the text of the suite's reports of this run. A test is sought by the
    name the report gives it: a ScalaTest test's sentence, a JUnit test's `<method>()`, a
    factory-made test's `<factory>():<sentence>`."""
    errors = []
    for suite, test in wanted:
        text = reports(suite)
        if not text:
            error = f"{suite} wrote no report in this run: sbt ran no test of it"
        elif test is None:
            error = "" if passed_tests(text) else f"no test of {suite} passed in this run's report"
        elif canceled(log, suite, test):
            error = f"the test `{test}` was canceled in {suite}, so it did not run"
        elif test in passed_tests(text):
            error = ""
        else:
            error = f"the test `{test}` did not run and pass in {suite}"
        if error and error not in errors:
            errors.append(error)
    return errors


def section_ratios(text, title):
    """The `Relative` cell of each case of a results file's section, by case name; None when
    the file has no such section."""
    lines = text.split("\n")
    for i, line in enumerate(lines):
        if line.strip() == title and i > 0 and lines[i - 1].startswith("====="):
            out = {}
            for row in lines[i + 2 :]:
                if row.startswith("====="):
                    break
                found = re.match(r"^(\S.*?)\s{2,}.*\s(\d+\.\d+)X\s*$", row)
                if found:
                    out[found.group(1)] = float(found.group(2))
            return out
    return None


def bench_verdict(card, changed, root=ROOT):
    """(failures, notes) of the card's benchmark sections: a section slower than the row path in
    a results file the branch brings fails; one the branch brings no numbers for is owed."""
    failures, notes = [], []
    for value in card["bench"]:
        cls, _, title = value.partition(" | ")
        if cls == "none":
            notes.append(f"no benchmark section: {title}")
            continue
        for narrow in ("", "-128bit"):
            rel = RESULTS.format(cls=cls, narrow=narrow)
            if not os.path.exists(os.path.join(root, rel)):
                failures.append(f"{rel} is not committed: the baseline comes before the kernel")
                continue
            ratios = section_ratios(read(rel, root), title)
            if ratios is None:
                failures.append(f"{rel} has no section `{title}`")
            elif rel not in changed:
                notes.append(f"owed: {rel} holds the baseline's numbers of `{title}`")
            elif "varka on" not in ratios:
                failures.append(f"{rel}: `{title}` has no `varka on` line")
            elif ratios["varka on"] < 1.0:
                failures.append(f"{rel}: `{title}` runs at {ratios['varka on']}X of the row path")
    return failures, notes


def unit_errors(card, root=ROOT):
    """The units the census does not count as fused, and those whose mark its curated half, the
    one file that holds the marks, spells otherwise or whose coverage row does not show it."""
    folder = f"sql/varka/plans/m{milestone(root)}"
    census = [x.split("\t") for x in read(f"{folder}/census.tsv", root).split("\n")]
    casts = [x.split("\t") for x in read(f"{folder}/casts.tsv", root).split("\n")]
    curated = read(f"{folder}/census_curated.txt", root)
    errors = []
    for unit in units_of(card):
        kind, a, b, mark, quote = unit
        error = quote and quote_error(
            unit, read(COVERAGE_JSON, root), read(f"{folder}/census.tsv", root)
        )
        if error:
            errors.append(f"{COVERAGE_JSON}: {error}")
        if kind == "entry":
            fields = curated_line(curated, a)[1]
            # A plain type may be counted through a group, as `NUM`, which spells no type.
            spelt = marked(fields, b) if fields else None
            if (spelt or b) != b + mark:
                holds = f"holds `{spelt}`" if spelt else f"does not hold `{b}`"
                errors.append(
                    f"{folder}/census_curated.txt: `{a}` {holds}, the card says `{b}{mark}`"
                )
            line = [x for x in census if x[0] == a and len(x) >= 8]
            if not line or b not in line[0][7].split(","):
                errors.append(f"{folder}/census.tsv does not count `{a}` as fused over `{b}`")
        else:
            line = [x for x in casts if x[:2] == [a, b] and len(x) >= 9]
            if not line or not line[0][8]:
                errors.append(f"{folder}/casts.tsv does not count the cast `{a}` to `{b}` as fused")
    return errors


def uncommitted_errors(card, changed, root=ROOT):
    """The house checks of the `checks` step read commits, so only what the regeneration writes
    may be uncommitted when it runs."""
    named = names(card, milestone(root))
    written = {p for p, (cls, _) in named.items() if cls in ("record", "census", "casts")}
    return [f"{p} is not committed: commit it, then run again" for p in changed if p not in written]


def tree_of_worktree(root=ROOT):
    """The tree the worktree would commit with `git add -A`, through an index of its own."""
    index = os.path.join(root, "target", "varka-fanout", "index")
    os.makedirs(os.path.dirname(index), exist_ok=True)
    env = dict(os.environ, GIT_INDEX_FILE=index)
    for args in (["read-tree", "HEAD"], ["add", "-A"]):
        subprocess.run(["git", *args], cwd=root, env=env, check=True, capture_output=True)
    done = subprocess.run(["git", "write-tree"], cwd=root, env=env, check=True, capture_output=True)
    return done.stdout.decode().strip()


def oracle_steps(rel, card, full_regen, logs):
    """Each step's name and the function that runs it and returns its failures."""
    suites = {
        "catalyst": ["VarkaCoverageSuite"],
        "sql": ["VarkaCoverageHarnessSuite", "VarkaCoverageDifferentialSuite"],
    }
    for value in card.get("suite", []):
        module, _, suite = value.partition(" | ")
        suites[module].append(suite)

    def step_scope():
        return scope_errors(card)[1]

    def step_fused():
        began = time.time()
        command = ["build/sbt", f'catalyst/testOnly *VarkaCoverageSuite -- -z "{FUSED_TEST}"']
        wrong = jdk_errors(jdk_version())
        if wrong:
            return wrong
        if not run(command, f"{logs}/fused.log", True):
            return ["a coverage row does not fuse"]
        return not_passed(
            [("VarkaCoverageSuite", FUSED_TEST)],
            lambda s: report_text(s, began),
            log_text(f"{logs}/fused.log"),
        )

    def step_regen():
        command = ["dev/varka_regen_generated.sh", "--all"] + (["--full"] if full_regen else [])
        wrong = jdk_errors(jdk_version())
        if wrong:
            return wrong
        done = run(command, f"{logs}/regen.log")
        # Under VARKA_HEAVY_LOCK=none the script's own flock leaves an empty file `none`.
        stray = os.path.join(ROOT, "none")
        if not lock() and os.path.isfile(stray) and os.path.getsize(stray) == 0:
            os.remove(stray)
        if not done:
            return ["the regeneration failed"]
        errors = []
        changed = changed_paths()
        for path in (COVERAGE_JSON, BYTES_JSON, AUDIT_JSON):
            if path in changed:
                errors += record_errors(card, path, base_text(path), read(path))
        if errors:
            return errors
        if AUDIT_JSON in changed:
            if json.loads(base_text(AUDIT_JSON))["host"] != json.loads(read(AUDIT_JSON))["host"]:
                print(f"fanout: regen: the audit's host moved with the JDK: commit {AUDIT_JSON}")
        return step_scope()

    def step_suites():
        began = time.time()
        command = ["build/sbt", "-Phive"]
        command += [
            f"{m}/testOnly " + " ".join("*" + s for s in suites[m]) for m in ("catalyst", "sql")
        ]
        wrong = jdk_errors(jdk_version())
        if wrong:
            return wrong
        if not run(command, f"{logs}/suites.log", True):
            return ["a suite failed"]
        ran = [(suite, None) for m in ("catalyst", "sql") for suite in suites[m]]
        return not_passed(
            ran + card_tests(card),
            lambda s: report_text(s, began),
            log_text(f"{logs}/suites.log"),
        )

    def step_checks():
        failures = []
        command = ["python3", "dev/varka_push_check.py", "--no-jvm", "--base", merge_base()]
        if not run(command, f"{logs}/checks-push.log"):
            failures.append("dev/varka_push_check.py --no-jvm failed")
        dirty = git("diff", "--name-only", "--no-renames", "HEAD").split("\n")
        dirty += git("ls-files", "--others", "--exclude-standard").split("\n")
        failures += uncommitted_errors(card, sorted({p for p in dirty if p}))
        return failures + unit_errors(card)

    def step_bench():
        failures, notes = bench_verdict(card, set(changed_paths()))
        for note in notes:
            print(f"fanout: bench: {note}")
        return failures

    def step_card():
        path = os.path.join(ROOT, rel[:-4] + ".md")
        old = read(rel[:-4] + ".md") if os.path.exists(path) else ""
        if old.split(END)[0] != render(rel, card).split(END)[0]:
            return [f"{rel[:-4]}.md is behind its card or the tree"]
        return outcome_errors(old, bool(card.get("merged")))

    return (
        ("card", step_card),
        ("scope", step_scope),
        ("fused", step_fused),
        ("regen", step_regen),
        ("suites", step_suites),
        ("checks", step_checks),
        ("bench", step_bench),
    )


def outcome_errors(plan, pilot):
    """A task's plan must hold its Outcome before the oracle stamps the tree: below the end
    marker the heading and each field, with text after each. A pilot's card of a merged entry
    has none to write."""
    if pilot:
        return []
    why = "section 9, the Outcome, is not written: "
    lines = plan.split(END, 1)[1].split("\n") if END in plan else []
    if HEADING not in lines:
        return [why + f"no line `{HEADING}` below the end marker"]
    marks = tuple(f"- {field}:" for field in FIELDS)
    errors = []
    for mark in marks:
        at = [i for i, line in enumerate(lines) if line.startswith(mark)]
        if not at:
            errors.append(why + f"no field `{mark}`")
            continue
        text = lines[at[0]][len(mark) :]
        for line in lines[at[0] + 1 :]:
            if line.startswith(marks):
                break
            text += line
        if not text.strip():
            errors.append(why + f"the field `{mark}` is empty")
    return errors


def run_steps(ident, steps, only, logs, clock=time.time):
    """Run the steps in order; (the first failed step or None, seconds)."""
    start = clock()
    for name, step in steps:
        if only and name not in only:
            continue
        began = clock()
        try:
            failures = step()
        except Fail as e:
            failures = [str(e)]
        took = int(clock() - began)
        for failure in failures:
            print(f"fanout: {name}: {failure}")
        print(f"fanout: {ident} step {name}: {'FAILED' if failures else 'passed'} in {took} s")
        if failures:
            return name, int(clock() - start)
    return None, int(clock() - start)


def cmd_oracle(argv):
    if not argv:
        raise Fail("usage: oracle CARD [--only STEPS] [--full-regen]")
    rel, card = load_card(argv[0])
    ident = card["id"][0]
    only = argv[argv.index("--only") + 1 :][:1] if "--only" in argv else []
    only = only[0].split(",") if only else only
    if ("--only" in argv and not only) or [s for s in only if s not in STEPS]:
        raise Fail(f"--only takes steps of: {', '.join(STEPS)}")
    logs = f"target/varka-fanout/{ident}"
    steps = oracle_steps(rel, card, "--full-regen" in argv, logs)
    failed, seconds = run_steps(ident, steps, only, logs)
    if failed:
        print(f"fanout: FAILED {ident} at {failed} in {seconds} s (logs under {logs})")
        return 1
    if only:
        print(f"fanout: {ident}: {', '.join(only)} passed; only a run of every step says PASSED")
        return 0
    line = f"fanout: PASSED {ident} tree {tree_of_worktree()} in {seconds} s"
    with open(os.path.join(ROOT, logs, "stamp"), "w", encoding="utf-8") as f:
        f.write(line + "\n")
    print(line)
    return 0


PASSED = re.compile(r"^fanout: PASSED (\S+) tree ([0-9a-f]{40}) in (\d+) s$", re.M)


def ready_errors(card, body, head_tree, dirty, found, upstream="", pushed=(), false=""):
    """Why a pull request of this card may not open or merge. `found` is the scope check's
    errors; `upstream`, `pushed` and `false` are `push_state`'s."""
    errors = []
    lines = [x for x in PASSED.findall(body) if x[0] == card["id"][0]]
    if dirty:
        errors.append("the worktree has uncommitted changes")
    if len(lines) != 1:
        errors.append(f"the body holds {len(lines)} oracle line(s) of {card['id'][0]}, not one")
    elif lines[0][1] != head_tree:
        errors.append(f"the oracle passed on tree {lines[0][1]}, the head's tree is {head_tree}")
    errors += found
    if upstream:
        errors.append(
            f"the branch has an upstream, {upstream}: a fan-out branch tracks nothing; run "
            "`git branch --unset-upstream`, and do not push"
        )
    if pushed:
        errors.append(
            f"the branch is on {', '.join(pushed)}: it was pushed, or it holds no commit of "
            "its own; a fan-out builder does not push: stop and report this line"
        )
    if false:
        errors.append(
            f"findings.md says the lead pushed {false}, and that is no pushed commit of this "
            "branch: the line is the lead's to write; stop and report this line"
        )
    if len(re.findall(r"^Generated-by: \S.*\(.+\)\s*$", body, re.M)) != 1:
        errors.append("the body needs one line `Generated-by: <tool> (<model>)`")
    return errors


LEAD_PUSHED = re.compile(r"pushed: ([0-9a-f]{40})\n")


def push_state(findings="", root=ROOT):
    """(the upstream of the branch that HEAD is on, or "", the remote-tracking refs that hold
    a commit of the branch, and the commit of a false `pushed:` line, or ""): a fan-out builder
    never pushes, so its branch has none of them. The branch's commits are those since the
    merge base, and the head where there is none. In a fix round the lead's findings start
    `pushed: <the head the lead pushed>`, and the commits are those since that one."""
    ref = git("rev-parse", "--symbolic-full-name", "HEAD", root=root).strip()
    upstream = git("for-each-ref", "--format=%(upstream)", ref, root=root).strip()

    def commits(since):
        return git("rev-list", f"{since}..HEAD", root=root).split()

    def held(commit):
        refs = ["for-each-ref", "--contains", commit, "--format=%(refname)", "refs/remotes"]
        return git(*refs, root=root).split()

    since, lead, false = merge_base(root), LEAD_PUSHED.match(findings), ""
    if lead and lead[1] in commits(since) and held(lead[1]):
        since = lead[1]
    elif lead:
        false = lead[1]
    return upstream, sorted({r for c in commits(since) or ["HEAD"] for r in held(c)}), false


def cmd_ready(argv):
    if len(argv) < 3 or argv[1] != "--body-file":
        raise Fail("usage: ready CARD --body-file FILE")
    _, card = load_card(argv[0])
    # The message check runs in ROOT, so it gets the path as the caller's folder reads it.
    body_file = os.path.abspath(argv[2])
    if not os.path.isfile(body_file):
        raise Fail(f"{argv[2]}: no such body file")
    with open(body_file, encoding="utf-8") as f:
        body = f.read()
    findings = f"target/varka-fanout/{card['id'][0]}/findings.md"
    errors = ready_errors(
        card,
        body,
        git("rev-parse", "HEAD^{tree}").strip(),
        bool(git("status", "--porcelain").strip()),
        scope_errors(card)[1],
        *push_state(read(findings) if os.path.exists(os.path.join(ROOT, findings)) else ""),
    )
    title = f"[VARKA-{card['row'][0]}] {card['title'][0]}"
    check = ["python3", "dev/varka_msg_check.py", "pr", "--title", title, "--body-file", body_file]
    if subprocess.run(check, cwd=ROOT).returncode != 0:
        errors.append("dev/varka_msg_check.py pr failed")
    for e in errors:
        print(f"fanout: ready: {e}")
    if not errors:
        print(f"fanout: READY {card['id'][0]} head {git('rev-parse', 'HEAD').strip()}")
    return 1 if errors else 0


COMMANDS["oracle"] = cmd_oracle
COMMANDS["ready"] = cmd_ready

SECTION = """================
INT abs(i), no nulls
================

OpenJDK 64-Bit Server VM 25.0.5.0.3+1-LTS on Linux 7.0.0-1017-azure
INT abs(i), no nulls over 2000000 Arrow-cached rows:  Best Time(ms)   Avg Time(ms)   Relative
-----------------------------------------------------------------------------------------
spark row path (varka off)                                       89            101       1.0X
varka on                                                         79             88       {r}X


================
INT other
================
varka on                                                         79             88       9.9X
"""


def test_oracle():
    assert section_ratios(SECTION.format(r="1.1"), "INT abs(i), no nulls") == {
        "spark row path (varka off)": 1.0,
        "varka on": 1.1,
    }
    assert section_ratios(SECTION.format(r="1.1"), "INT abs") is None
    seen = []

    def step(name, failures):
        return name, lambda: seen.append(name) or failures

    steps = [step("card", []), step("fused", ["a coverage row does not fuse"]), step("regen", [])]
    ticks = iter(range(0, 1000, 5))
    with contextlib.redirect_stdout(io.StringIO()) as printed:
        failed, seconds = run_steps("T", steps, [], "", clock=lambda: next(ticks))
        assert (failed, seconds, seen) == ("fused", 25, ["card", "fused"]), (failed, seconds, seen)
        seen.clear()
        assert run_steps("T", steps, ["card", "regen"], "", clock=lambda: next(ticks))[0] is None
        assert seen == ["card", "regen"], seen
    assert "fanout: T step fused: FAILED in 5 s" in printed.getvalue()
    card = parse_card(CARD)
    tree = "a" * 40
    body = f"text\nfanout: PASSED VARKA-9-abs-int tree {tree} in 1500 s\n\n"
    body += "Generated-by: Aider (Kimi K2.7 Code)\n"
    assert ready_errors(card, body, tree, False, []) == []
    assert len(ready_errors(card, body, "b" * 40, False, [])) == 1
    unnamed = ["dev/x.txt is changed and the plan does not name it", "the test `t()` is not in"]
    cut = ready_errors(card, body.replace("fanout: PASSED", "PASSED"), tree, True, unnamed)
    assert len(cut) == 4 and cut[2:] == unnamed, cut
    assert len(ready_errors(card, body.replace("Generated-by", "Made-by"), tree, False, [])) == 1
    tracked = ready_errors(card, body, tree, False, [], "refs/remotes/origin/master")
    assert len(tracked) == 1 and "has an upstream, refs/remotes/origin/master" in tracked[0]
    sent = ready_errors(card, body, tree, False, [], "", ["refs/remotes/fork/varka-9a-abs-int"])
    assert len(sent) == 1 and "the branch is on refs/remotes/fork/varka-9a-abs-int" in sent[0]
    wrong = ready_errors(card, body, tree, False, [], "", [], "c" * 40)
    assert len(wrong) == 1 and f"says the lead pushed {'c' * 40}, and that is no" in wrong[0]
    assert LEAD_PUSHED.match(f"pushed: {'c' * 40}\n\nA finding.\n")[1] == "c" * 40
    assert not LEAD_PUSHED.match(f"A finding.\npushed: {'c' * 40}\n")
    assert jdk_errors("25.0.5.1+2-1-26.04.1-Ubuntu") == [] and jdk_errors("25+36-LTS") == []
    assert len(jdk_errors("26.0.1+8")) == 1 and "the JDK is None" in jdk_errors(None)[0]

    def audit(jdk, state, rows):
        return json.dumps({"host": {"jdk": jdk}, "state": state, "widths": {"128": rows}})

    old = audit("25.0.5", "s", {"abs(i)": [], "d + 1": []})
    held = record_errors
    assert held(card, AUDIT_JSON, old, audit("25.0.6", "s", {"abs(i)": ["x"], "d + 1": []})) == []
    moved = held(card, AUDIT_JSON, old, audit("25.0.5", "t", {"abs(i)": [], "d + 1": ["x"]}))
    assert len(moved) == 2 and "`d + 1` changed" in moved[0] and "beyond its" in moved[1], moved
    gone = held(card, AUDIT_JSON, old, audit("25.0.5", "s", {"abs(i)": []}))
    assert len(gone) == 1 and "`d + 1`" in gone[0], gone

    def coverage(*sqls):
        return json.dumps({"expressions": [{"family": "f", "sql": s} for s in sqls]})

    assert held(card, COVERAGE_JSON, coverage("d + 1"), coverage("d + 1", "abs(i)")) == []
    assert len(held(card, COVERAGE_JSON, coverage("d + 1"), coverage("abs(i)"))) == 1

    def digests(row, fuzz, arms):
        lanes = {"4": {"coverage": {"d + 1": row}, "fuzz": {"0": fuzz}}}
        return json.dumps({"lanes": lanes, "option_arms": arms})

    assert held(card, BYTES_JSON, digests("a", "b", "c"), digests("a", "b", "z")) == []
    assert len(held(card, BYTES_JSON, digests("a", "b", "c"), digests("y", "z", "c"))) == 2
    empty_case = '<testsuite><testcase name="a test"/></testsuite>'
    for log in ("[info] - a test \x1b[33m!!! CANCELED !!!\x1b[0m (1 ms)",):
        got = not_passed([("S", "a test")], lambda suite: empty_case, log)
        assert got == ["the test `a test` was canceled in S, so it did not run"], got
    assert (
        not_passed([("S", "a test")], lambda suite: empty_case, "- another !!! CANCELED !!!") == []
    )
    aborted = "Test assumption in test a.b.VarkaAbsIntSuite.absOverAnInt failed: x"
    assert canceled(aborted, "VarkaAbsIntSuite", "absOverAnInt()")
    assert not canceled(aborted, "VarkaAbsIntSuite", "absOverAnIntTwice()")
    with contextlib.redirect_stdout(io.StringIO()) as printed:

        def refuses():
            raise Fail("no such entry")

        assert run_steps("T", [("card", refuses)], [], "")[0] == "card"
    assert "fanout: card: no such entry" in printed.getvalue()
    left = uncommitted_errors(card, ["sql/varka/coverage.json", "sql/a/X.java"])
    assert len(left) == 1 and left[0].startswith("sql/a/X.java is not committed"), left
    with tempfile.TemporaryDirectory() as folder:
        log = os.path.join(folder, "step.log")
        for text in ("first", "second"):
            assert run([sys.executable, "-c", f"print('{text}')"], log)
        older = [n for n in os.listdir(folder) if n != "step.log"]
        assert read("step.log", folder) == "second\n" and len(older) == 1, older
        assert read(older[0], folder) == "first\n"
    stub = f"plan\n{END}\n{OUTCOME}"
    assert outcome_errors(stub, True) == []
    empty = outcome_errors(stub, False)
    assert len(empty) == 3 and empty[0].endswith("the field `- Built:` is empty"), empty
    written = stub.replace("- Built:", "- Built: the arm.").replace("gaps:", "gaps: none")
    written = written.replace("failures:\n", "failures:\n  fused, once: a missing import.\n")
    assert outcome_errors(written, False) == []
    assert outcome_errors(written.replace("- Plan gaps: none\n", ""), False) == [
        "section 9, the Outcome, is not written: no field `- Plan gaps:`"
    ]
    for gone in (f"plan\n{END}\n", "plan\n", written.replace(HEADING, "## Outcome")):
        assert outcome_errors(gone, False) == [
            "section 9, the Outcome, is not written: no line `## 9. Outcome` below the end marker"
        ], gone
    mine = "everyRow():Integer arithmetic: abs(i) matches the row engine under both consumers"
    report = '<testsuite name="s"><testcase classname="c" name="absOverAnInt()" time="1">\n'
    report += f'</testcase><testcase classname="c" name="{mine}" time="0.1"/>'
    report += '<testcase classname="c" name="a &gt; b" time="1">'
    report += '<failure message="m"/></testcase></testsuite>'
    assert passed_tests(report) == {"absOverAnInt()", mine}
    assert card_tests(card) == [("VarkaAbsIntSuite", "absOverAnInt()"), (HARNESS, mine)]
    assert not_passed(card_tests(card) + [("VarkaAbsIntSuite", None)], lambda suite: report) == []
    late = not_passed(card_tests(card), lambda suite: report.replace("absOverAnInt()", "other()"))
    assert late == ["the test `absOverAnInt()` did not run and pass in VarkaAbsIntSuite"], late
    suffix = not_passed([(HARNESS, mine.split(":", 1)[1])], lambda suite: report)
    assert len(suffix) == 1 and "did not run and pass in VarkaCoverageHarnessSuite" in suffix[0]
    fused = [("VarkaCoverageSuite", FUSED_TEST)]
    none_ran = '<testsuite name="s" tests="0"></testsuite>'
    assert not_passed(fused + [("VarkaCoverageSuite", None)], lambda suite: none_ran) == [
        f"the test `{FUSED_TEST}` did not run and pass in VarkaCoverageSuite",
        "no test of VarkaCoverageSuite passed in this run's report",
    ]
    assert not_passed(fused + fused, lambda suite: "") == [
        "VarkaCoverageSuite wrote no report in this run: sbt ran no test of it"
    ]


SELF_TESTS.append(test_oracle)

# ---- The ledger (part D) --------------------------------------------------------------------

COLUMNS = (
    "task",
    "row",
    "kind",
    "repo",
    "pr",
    "units",
    "builder",
    "tool",
    "opened",
    "closed",
    "outcome",
    "fix_rounds",
    "findings",
    "fixed",
    "kept",
    "oracle_s",
    "conflicts",
    "note",
)
KINDS = ("fanout", "pilot", "library", "other", "reference")
OUTCOMES = ("open", "merged", "taken-over", "returned")
# The owner's decision 3 of m9/PLAN.md: the models whose pull requests G5 counts.
CHEAPER = ("DeepSeek Flash", "Kimi K2.7 Code", "GigaChat Pro")
REPOS = ("vecbricks/varka", "vecbricks/vechrono")
NUMBER = re.compile(r"[0-9]+")


def date_of(cell):
    """The day a cell names as 2026-11-27, or None."""
    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", cell):
        return None
    try:
        return datetime.date.fromisoformat(cell)
    except ValueError:
        return None


def ledger_errors(name, cells):
    """What is wrong with one ledger line, given its file's name and its cells."""
    if len(cells) != len(COLUMNS):
        return [f"{name}: {len(cells)} cells, not {len(COLUMNS)}"]
    line = dict(zip(COLUMNS, cells))
    errors = []
    if name != f"{line['repo'].rsplit('/', 1)[-1]}-{line['pr']}.tsv":
        errors.append("the file is not named <repository>-<pr>.tsv")
    if line["kind"] not in KINDS or line["outcome"] not in OUTCOMES:
        errors.append(f"kind is one of {KINDS} and outcome one of {OUTCOMES}")
    if line["repo"] not in REPOS:
        errors.append(f"repo is one of {REPOS}")
    for key in ("row", "pr", "units"):
        if not NUMBER.fullmatch(line[key]):
            errors.append(f"{key} is a number")
    for key in ("fix_rounds", "findings", "fixed", "kept", "oracle_s"):
        if line[key] != "-" and not NUMBER.fullmatch(line[key]):
            errors.append(f"{key} is a number, or - where it is not known")
    opened, closed = date_of(line["opened"]), date_of(line["closed"])
    if not opened or not (closed or line["closed"] == "-"):
        errors.append("opened and closed are dates as 2026-11-27, closed - while open")
    elif closed and closed < opened:
        errors.append("closed is before opened")
    if (line["closed"] == "-") != (line["outcome"] == "open"):
        errors.append("a line is open exactly while it has no closed date")
    counts = [line[k] for k in ("findings", "fixed", "kept")]
    if all(NUMBER.fullmatch(c) for c in counts) and int(counts[1]) + int(counts[2]) > int(
        counts[0]
    ):
        errors.append("fixed and kept are more than the findings")
    if any(not c or c != c.strip() or "\t" in c or len(c.splitlines()) > 1 for c in cells):
        errors.append("a cell is empty, or has a tab, a line end or a space at an end")
    return [f"{name}: {e}" for e in errors]


def ledger_lines(root=ROOT):
    """(lines as dicts in the order they were opened, errors), over every milestone's folder:
    the ledger is not cut when the census moves to the next milestone."""
    lines, errors = [], []
    for path in sorted(glob.glob("sql/varka/plans/m*/fanout/ledger/*", root_dir=root)):
        name = os.path.basename(path)
        text = read(path, root)
        cells = text.rstrip("\n").split("\t")
        found = ledger_errors(name, cells)
        if text.count("\n") != 1:
            found.append(f"{name}: one line, ended by one newline")
        errors += found
        if not found:
            lines.append(dict(zip(COLUMNS, cells)))
    return sorted(lines, key=lambda x: (x["opened"], int(x["pr"]))), errors


def cheaper(line):
    return line["builder"].startswith(CHEAPER)


def summary(lines):
    """G5's report (m9/PLAN.md 1.2, item 8): the share and the finding counts."""
    fan = [x for x in lines if x["kind"] == "fanout"]
    by = {o: [x for x in fan if x["outcome"] == o] for o in OUTCOMES}
    landed = by["merged"] + by["taken-over"]
    out = [
        f"ledger: {len(lines)} line(s), {len(fan)} of them fan-out pull requests",
        f"fan-out: merged {len(by['merged'])}, taken over {len(by['taken-over'])}, "
        f"returned {len(by['returned'])}, open {len(by['open'])}",
        f"built by a cheaper model: {sum(cheaper(x) for x in by['merged'])} of {len(landed)} "
        "fan-out pull requests that landed",
    ]
    for builder in sorted({x["builder"] for x in lines}):
        own = [x for x in lines if x["builder"] == builder and x["kind"] != "reference"]
        if own:
            total = {
                k: sum(int(x[k]) for x in own if x[k].isdigit())
                for k in ("findings", "fixed", "kept")
            }
            rounds = sorted(int(x["fix_rounds"]) for x in own if x["fix_rounds"].isdigit())
            out.append(
                f"{builder}: {len(own)} pull request(s), merged "
                f"{sum(x['outcome'] == 'merged' for x in own)}; "
                f"findings {total['findings']}, fixed {total['fixed']}, "
                f"kept {total['kept']}; fix rounds {rounds}"
            )
    kinds = ", ".join(f"{k} {sum(x['kind'] == k for x in lines)}" for k in KINDS[1:])
    return out + [f"other kinds: {kinds}"]


def cmd_ledger(argv):
    if "--add" in argv:
        pairs = [p.split("=", 1) for p in argv[argv.index("--add") + 1 :]]
        keys = sorted(p[0] for p in pairs)
        given = {p[0]: p[1] for p in pairs if len(p) == 2}
        if keys != sorted(COLUMNS) or len(given) != len(COLUMNS):
            raise Fail(f"--add takes every column once: {' '.join(COLUMNS)}")
        cells = [given[c] for c in COLUMNS]
        name = f"{given['repo'].rsplit('/', 1)[-1]}-{given['pr']}.tsv"
        errors = ledger_errors(name, cells)
        if errors:
            raise Fail("; ".join(errors))
        top = os.path.join(ROOT, fanout_dir(), "ledger")
        os.makedirs(top, exist_ok=True)
        with open(os.path.join(top, name), "w", encoding="utf-8") as f:
            f.write("\t".join(cells) + "\n")
        print(f"fanout: wrote {fanout_dir()}/ledger/{name}")
        return 0
    lines, errors = ledger_lines()
    for e in errors:
        print(f"fanout: {e}")
    if "--summary" in argv:
        print("\n".join(summary(lines)))
    else:
        print("\t".join(COLUMNS))
        print("\n".join("\t".join(x[c] for c in COLUMNS) for x in lines))
    return 1 if errors else 0


COMMANDS["ledger"] = cmd_ledger
CHECKS.append(lambda: ledger_lines()[1])

LINE = (
    "VARKA-621-abs-int\t621\treference\tvecbricks/varka\t1584\t1\tClaude Opus 5.5\tClaude Code"
    "\t2026-11-20\t2026-11-21\tmerged\t-\t6\t4\t2\t-\t-\tthe pilot entry of VARKA-658"
)


def test_ledger():
    cells = LINE.split("\t")
    assert ledger_errors("varka-1584.tsv", cells) == []
    assert len(ledger_errors("varka-1585.tsv", cells)) == 1
    for at, value in ((2, "fan-out"), (4, "x"), (9, "-"), (13, "5"), (16, ""), (17, " late")):
        bad = list(cells)
        bad[at] = value
        assert len(ledger_errors("varka-1584.tsv", bad)) >= 1, (at, value)
    assert len(ledger_errors("varka-1584.tsv", cells[:-1])) == 1
    for at, value in ((3, "x/varka"), (8, "2026-13-45"), (9, "2026-11-19"), (17, "a\nb")):
        bad = list(cells)
        bad[at] = value
        assert len(ledger_errors("varka-1584.tsv", bad)) == 1, (at, value)
    assert ledger_errors("varka-\u00b2.tsv", cells[:4] + ["\u00b2"] + cells[5:])
    with tempfile.TemporaryDirectory() as top:
        for m, pr in (("m9", "1584"), ("m10", "1585")):
            os.makedirs(f"{top}/sql/varka/plans/{m}/fanout/ledger")
            with open(f"{top}/sql/varka/plans/{m}/fanout/ledger/varka-{pr}.tsv", "w") as f:
                f.write("\t".join(cells[:4] + [pr] + cells[5:]) + "\n")
        both, errors = ledger_lines(top)
        assert [x["pr"] for x in both] == ["1584", "1585"] and not errors, errors

    def line(pr, kind, builder, outcome, findings="3", rounds="1"):
        closed = "-" if outcome == "open" else "2026-12-02"
        values = [
            "VARKA-667-x",
            "667",
            kind,
            "vecbricks/varka",
            pr,
            "2",
            builder,
            "Aider",
            "2026-12-01",
            closed,
            outcome,
            rounds,
            findings,
            findings,
            "0",
            "1500",
            "-",
            "none",
        ]
        assert ledger_errors(f"varka-{pr}.tsv", values) == [], values
        return dict(zip(COLUMNS, values))

    lines = [
        dict(zip(COLUMNS, cells)),
        line("1", "fanout", "Kimi K2.7 Code", "merged"),
        line("2", "fanout", "Kimi K2.7 Code", "taken-over", rounds="2"),
        line("3", "fanout", "Claude Opus 5.5", "merged"),
        line("4", "fanout", "GigaChat Pro", "returned"),
        line("5", "fanout", "DeepSeek Flash", "open"),
        line("6", "pilot", "DeepSeek Flash", "merged"),
    ]
    got = summary(lines)
    assert got[0] == "ledger: 7 line(s), 5 of them fan-out pull requests", got[0]
    assert got[1] == "fan-out: merged 2, taken over 1, returned 1, open 1", got[1]
    assert got[2] == "built by a cheaper model: 1 of 3 fan-out pull requests that landed", got[2]
    kimi = "Kimi K2.7 Code: 2 pull request(s), merged 1; findings 6, fixed 6, kept 0; "
    assert kimi + "fix rounds [1, 2]" in got, got
    assert got[-1] == "other kinds: pilot 1, library 0, other 0, reference 1", got[-1]


SELF_TESTS.append(test_ledger)


# ---- The command line (part A) --------------------------------------------------------------


def cmd_check(argv):
    branch = argv[argv.index("--branch") + 1] if "--branch" in argv else ""
    errors = [e for check in CHECKS for e in check()]
    errors += [e for hook in BRANCH_CHECKS for e in hook(branch)]
    for e in errors:
        print(f"fanout: {e}")
    print(f"fanout: check: {len(errors)} error(s)")
    return 1 if errors else 0


COMMANDS["check"] = cmd_check


def main(argv):
    if "-h" in argv[1:] or "--help" in argv[1:]:
        print(__doc__)
        return 0
    if "--base" in argv[:-1]:
        at = argv.index("--base")
        OPTIONS["base"] = argv[at + 1]
        argv = argv[:at] + argv[at + 2 :]
    if argv[1:] == ["--self-test"]:
        for test in SELF_TESTS:
            test()
        print(f"varka_fanout self-test: ok ({len(SELF_TESTS)} groups)")
        return 0
    if len(argv) < 2 or argv[1] not in COMMANDS:
        print(__doc__.split("\n\n")[1], file=sys.stderr)
        return 2
    try:
        return COMMANDS[argv[1]](argv[2:])
    except Fail as e:
        print(f"fanout: {e}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
