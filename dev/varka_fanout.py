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

Exit status: 0 passed; 1 a check or a step failed; 2 a usage error or a card that does not
parse.
"""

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


def card_errors(root=ROOT):
    """Every card parses; a pilot's merged commit touched only files its plan names."""
    errors = []
    folder = fanout_dir(root)
    top = os.path.join(root, folder)
    for name in sorted(os.listdir(top)) if os.path.isdir(top) else []:
        if not name.endswith(".txt"):
            continue
        try:
            _, card = load_card(os.path.join(top, name), root)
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
