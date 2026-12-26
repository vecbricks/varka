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
plan gives; the coverage rows are written by hand.

`check` also holds every path and every `Varka...` class that sql/varka/ADDING_AN_EXPRESSION.md
and the template name in backticks to the tree, and every house rule the template quotes to the
AGENTS.md files.

Exit status: 0 passed; 1 a check or a step failed; 2 a usage error or a card that does not
parse.
"""

import hashlib
import os
import re
import subprocess
import sys
import tempfile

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
        if not re.match(r"^(entry \S+ [a-z_]+|cast [a-z_]+ [a-z_]+)$", unit):
            raise Fail(f"{name}: `unit: {unit}` is no `entry <name> <type>` or `cast <from> <to>`")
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
        (CARD.replace("coverage-form: projection\n", ""), "one family and one form"),
        (CARD.replace("skip-verdict: fails\n", ""), "needs suite, test, verdict"),
        (CARD + "colour: red\n", "unknown key"),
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
    left out) that is not fused (a `^` type is not), as dev/varka_census.py holds `need`."""
    if types == "legal" or fused == "matrix":
        return False
    from varka_census import expand

    admitted = expand(",".join(x for x in types.split(",") if x and not x.endswith("!")))
    done = expand(",".join(x for x in fused.split(",") if x and not x.endswith("^")))
    return set(done) | {unit_type} == set(admitted)


def curated_edit(line, fields, unit_type, row):
    """The entry's line with the type among its fused types and the row among its rows, and its
    need `done` where that was the last type."""
    at = 3 if len(fields) == 7 else 5
    fused = [t for t in fields[at].split(",") if t]
    rows = [r for r in fields[at + 2].split(",") if r]
    if unit_type in [t.rstrip("~^") for t in fused]:
        return None
    new = list(fields)
    new[at] = ",".join(fused + [unit_type])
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
    for unit in card["unit"]:
        kind, a, b = unit.split(" ")
        if kind != "entry":
            continue
        now = text
        for old, new in edits:
            now = now.replace(old + "\n", new + "\n")
        line, fields = None, None
        for candidate in now.split("\n"):
            cells = candidate.split("|")
            if cells[0] == a and len(cells) in (7, 9) and not candidate.startswith("#"):
                line, fields = candidate, cells
        if line is None:
            raise Fail(f"{rel}: `{a}` is no entry of the curated census")
        new = curated_edit(line, fields, b, card["row"][0])
        if new is None and not card.get("merged"):
            raise Fail(f"{rel}: `{a}` is fused over `{b}` already; a pilot's card says `merged:`")
        if new is not None:
            first = [i for i, (_, n) in enumerate(edits) if n == line]
            if first:
                edits[first[0]] = (edits[first[0]][0], new)
            else:
                edits.append((line, new))
    return edits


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
    units = []
    for unit in card["unit"]:
        kind, a, b = unit.split(" ")
        if kind == "cast":
            where = f"`{folder}/casts.tsv`, the line of `{a}` and `{b}`"
            units.append(f"| `CAST({a} AS {b})` | cast | {where} |")
        else:
            where = f"`{folder}/census_curated.txt`, the line of `{a}`"
            units.append(f"| `{a}` over `{b}` | entry | {where} |")
    edits = curated_edits(rel, card, base_text(f"{folder}/census_curated.txt", root))
    curated = [f"Old, once in the file:\n\n    {old}\n\nNew:\n\n    {new}" for old, new in edits]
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
    curated = f"sql/varka/plans/m{milestone()}/census_curated.txt"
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
