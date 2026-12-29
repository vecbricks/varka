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
"""Run before a push what the branch's changed files imply (VARKA-563).

    dev/varka_push_check.py                    # the branch against the base chosen below
    dev/varka_push_check.py --base REV         # against REV instead
    dev/varka_push_check.py --dry-run          # print the findings and steps, start no JVM
    dev/varka_push_check.py --no-jvm           # the rules that need no JVM
    dev/varka_push_check.py --lint             # add Error Prone, scalastyle and lint-java
    dev/varka_push_check.py --full             # add the width audit, which is one CPU's census
    dev/varka_push_check.py --self-test        # each rule over fixture diffs and trees
    dev/varka_push_check.py --print-base [REF]  # the line range's base, for a hook

The rules read two bases. The tree rules (R1 to R3) and the size read Varka's own tree from
its merge base with origin/master, as before: Apache Spark's commits cannot change a Varka
file, and an Apache Spark commit as a tree base would list every Varka file as added, since
its tree has none. A branch that carries Apache Spark reads its line and commit-message range
from the merge that imported upstream instead (a remote's URL names apache/spark, discovered by
URL so no remote name is assumed): upstream's commits, files and trailers are not Varka's work,
the way the pre-push hook has always excluded them from its message check. A branch without
upstream keeps the merge base for both, and --base overrides both. Each base chosen, and why,
is printed in the run's header.

The rules, each a lesson of a lost CI round (m8/VARKA-563.md 1):

  R1  a record of the IR added, removed or with its components changed runs every suite that
      enumerates node types, found by a grep of the test trees at run time, and fails at once
      on a registry whose text names the record nowhere it must (`REGISTRIES`) (#1338);
  R2  a string literal a removed line of a Varka main file held, still in a test, the coverage
      file or the docs, fails at once; the suites holding the old or the new text run (#1317);
  R3  the generated files: nothing owed by a merge, every generated file the branch changes as
      some dev/varka_regen_generated.sh --all wrote it, no coverage row missing, and when a
      Varka main or generated file changed, their suites run without REGEN variables (#1323);
  R4  the house checks a push owes: the pre-commit rules over the range, the plan lint, the
      quote check, the census check and the size cap.

The suites run in one dev/varka_matrix.sh call, under flock on VARKA_HEAVY_LOCK (default
~/proj/.varka-locks/heavy.lock; `none` runs without a lock) with SPARK_LOCAL_IP=127.0.0.1, and a
failed suite is reported under the rules that chose it. Exit status 1 when a rule failed.
VARKA_PUSH_CHECK_SKIP=R2 (or "R2,R3") drops a rule's findings, suites and steps for one run.
"""

import argparse
import glob
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from sparktestsupport.modules import is_varka_scoped

TEST_TREES = ("sql/catalyst/src/test", "sql/core/src/test")
MAIN_TREES = ("sql/catalyst/src/main", "sql/core/src/main", "sql/varka/engine/src/main")
MODULES = {"sql/catalyst/": "catalyst", "sql/core/": "sql"}
IR_FILE = "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
IR_FILE += "VarkaVectorIR.java"
# The files that declare node records beside the IR: a holder for each family of nodes.
IR_HOLDER = re.compile(re.escape(os.path.dirname(IR_FILE)) + r"/Varka\w+Nodes\.java$")
# A suite that enumerates node types says so in one of these words; the named suites walk or
# match every node type too, whatever words they use.
REGISTRY_PATTERN = "getPermittedSubclasses|concreteNodeTypes|a node type was added|never drew"
REGISTRY_NAMED = (
    "VarkaEmitCostSuite",
    "VarkaIrFuzzSuite",
    "VarkaVectorIRSharingSuite",
    "VarkaRangeAnalysisSuite",
)
REASON_PLACES = TEST_TREES + ("sql/varka/coverage.json", "docs")
GENERATED_SUITES = (
    "VarkaCoverageSuite",
    "VarkaEmittedBytesSuite",
    "VarkaTypesSuite",
    "VarkaFuzzTypesSuite",
    "VarkaCastMatrixSuite",
    "VarkaNanosAdmissionSuite",
)
AUDIT_SUITE = "VarkaWidthAuditSuite"
# The generated files are written by catalyst's compilers and the engine's kernels.
GENERATING_TREES = ("sql/catalyst/src/main", "sql/varka/engine/src/main")
REGEN = "dev/varka_regen_generated.sh --all"
WINDOW = 5  # words of a removed literal looked for together
MIN_CHARS = 20  # a shorter window is too common to say anything
OUT = "target/varka-push-check"
RULES = ("R1", "R2", "R3", "R4")
SUITE_CLASS = re.compile(r"^(?:public )?(?:final )?class (\w+Suite)\b", re.M)
RECORD = re.compile(r"\brecord\s+(\w+)\s*(\([^)]*\))\s*(implements\b[^{]*)?\{")
IMPLEMENTS_IR = re.compile(r"\bimplements\b[^{;]*\b(VarkaVectorIR|Cond|Chrono|Zoned)\b")
LITERAL = re.compile(r'"((?:[^"\\\n]|\\.)*)"')
JOIN = re.compile(r'"\s*\+\s*"')
COMMENT = re.compile(r"/\*.*?\*/|//[^\n]*", re.S)
# A test file's literals (a text block, a string, a character) and comments, in one pass.
CODE = re.compile(
    r'"""(?s:.*?)"""|"(?:[^"\\\n]|\\.)*"|\'(?:[^\'\\\n]|\\.)\''
    r"|/\*(?s:.*?)\*/|//[^\n]*"
)


def collapse(text):
    """A file's text with adjacent literals joined (`"a " + "b"` reads `"a b"`), across lines,
    and its whitespace runs made one space, so a sentence is found whatever line breaks the
    source and the test gave it."""
    return re.sub(r"\s+", " ", JOIN.sub("", text))


def module_of(path):
    return next((m for p, m in MODULES.items() if path.startswith(p)), None)


def is_varka_main(path):
    return "/src/main/" in path and is_varka_scoped(path)


# --- the repository the rules read ---------------------------------------------------------


class Repo:
    """The branch's diff and trees, read through git: the base at BASE, and as HEAD the working
    tree, which is what the suites run over, read from disk because it is fast."""

    def __init__(self, root, base):
        self.root, self.base, self.env = root, base, None

    def git(self, *args, check=False):
        return subprocess.run(
            ["git", *args], cwd=self.root, capture_output=True, text=True, check=check, env=self.env
        )

    def diff(self):
        return self.git("diff", "-U0", "--no-renames", "--no-color", self.base, check=True).stdout

    def text(self, rev, path):
        if rev == "HEAD":
            try:
                with open(os.path.join(self.root, path), encoding="utf-8", errors="replace") as f:
                    return f.read()
            except OSError:
                return ""
        out = self.git("show", f"{rev}:{path}")
        return out.stdout if out.returncode == 0 else ""

    def files(self, pattern, places, rev="HEAD", fixed=True, words=()):
        """The paths under places, at rev, holding pattern (or, with words, all of them)."""
        args = ["grep", "-l", "-I", "-F" if fixed else "-E"]
        if words:
            args += ["--all-match", *[a for w in words for a in ("-e", w)]]
        else:
            args += ["-e", pattern]
        at = [] if rev == "HEAD" else [rev]
        out = self.git(*args, *at, "--", *places)
        lines = out.stdout.splitlines()
        return [line.split(":", 1)[1] if at else line for line in lines]

    def tracked(self, places):
        return self.git("ls-files", "--", *places).stdout.split()


def parse_diff(text):
    """{path: (removed lines, added lines)} of a `git diff -U0`."""
    files, path = {}, None
    for line in text.splitlines():
        if line.startswith("diff --git "):
            path = line.split(" b/", 1)[1]
            files[path] = ([], [])
        elif path and line.startswith(("--- ", "+++ ")):
            continue
        elif path and line[:1] in "-+" and line[:1]:
            files[path][0 if line[0] == "-" else 1].append(line[1:])
    return files


# --- the base a branch is read from ---------------------------------------------------------

# The URL of Apache Spark's repository; the remote that holds it is whatever `git config`
# says, so a worktree may call it `upstream`, `apache` or anything else.
APACHE_URL = re.compile(r"github\.com[:/]apache/spark(?:\.git)?/?$")


def apache_ref(repo):
    """Apache Spark's master: the CI fetch's refs/apache/master, else the remote whose URL
    names apache/spark. None when this repository has neither."""
    if repo.git("rev-parse", "-q", "--verify", "refs/apache/master").returncode == 0:
        return "refs/apache/master"
    out = repo.git("config", "--get-regexp", r"^remote\..*\.url$")
    for line in out.stdout.splitlines():
        key, _, url = line.partition(" ")
        if APACHE_URL.search(url.strip()):
            return key[len("remote.") : -len(".url")] + "/master"
    return None


def is_ancestor(repo, rev, of):
    return repo.git("merge-base", "--is-ancestor", rev, of).returncode == 0


def imported_merge(repo, head, origin, apache):
    """The newest merge between origin and head that merged a commit of Apache Spark's master,
    or None when the branch carries none. This is the merge that imported upstream: its tree is
    Varka's with upstream's work in it, so a commit range from it holds only the work done after
    the import. Apache Spark's own commit cannot serve as a tree base: its tree has none of
    Varka's files, so a diff from it would show every one of them as added."""
    if not apache or not origin:
        return None
    for merge in repo.git("rev-list", "--merges", f"{origin}..{head}").stdout.split():
        parents = repo.git("rev-list", "--parents", "-n1", merge).stdout.split()[1:]
        if any(is_ancestor(repo, p, apache) for p in parents[1:]):
            return merge
    return None


def choose_base(repo, explicit=None, head="HEAD"):
    """(diff base, line base, why, line why): the commit Varka's tree rules read from, the
    commit the line and commit-message checks read a range from, and a reason for each.

    The tree base is the merge base with origin/master: Varka's own tree, so a diff against it
    holds no Apache Spark file the rules would misread. On a branch that imports upstream, the
    line and message range starts at the merge that imported it instead, so upstream's commits,
    files and trailers are not Varka's work to check. --base makes both REV. `head` names the
    branch's commit, which the pre-push hook gives as the commit it pushes."""
    if explicit:
        return explicit, explicit, "given by --base", None
    origin = repo.git("merge-base", head, "origin/master").stdout.strip()
    apache = apache_ref(repo)
    imported = imported_merge(repo, head, origin, apache) if apache else None
    if imported:
        return (
            origin or imported,
            imported,
            "the merge base with origin/master",
            f"the merge that imported {apache}",
        )
    return origin, origin, "the merge base with origin/master", None


def short(repo, rev):
    out = repo.git("rev-parse", "--short=11", rev)
    return out.stdout.strip() if out.returncode == 0 else rev


# --- R1: the IR registry -------------------------------------------------------------------


def records(text):
    """{record name: its components and interfaces, spacing normalized} of a Java file."""
    plain = COMMENT.sub(" ", text)
    return {m[1]: " ".join((m[2] + (m[3] or "")).split()) for m in RECORD.finditer(plain)}


def ir_records_changed(repo, changed):
    """The IR records the branch adds, removes or changes, by name."""
    moved = []
    for path in changed:
        if not (path.endswith(".java") and is_varka_main(path)):
            continue
        base, head = repo.text(repo.base, path), repo.text("HEAD", path)
        if path != IR_FILE and not (IMPLEMENTS_IR.search(base) or IMPLEMENTS_IR.search(head)):
            continue
        old, new = records(base), records(head)
        moved += sorted(n for n in old.keys() | new.keys() if old.get(n) != new.get(n))
    return sorted(set(moved))  # a record moved between files is one change, not two


def declared_records(repo, names):
    """Those of names that the IR or a family's holder declares a record under."""
    beside = repo.tracked((os.path.dirname(IR_FILE),))
    paths = [IR_FILE] + [p for p in beside if IR_HOLDER.match(p)]
    ir = "".join(COMMENT.sub(" ", repo.text("HEAD", p)) for p in paths)
    return [n for n in names if f"record {n}(" in ir]


def suites_in(repo, paths, rev="HEAD"):
    """{simple name: (module, fully qualified name)} of the test suites the files declare."""
    found = {}
    for path in paths:
        module = module_of(path)
        if module is None:
            continue
        text = repo.text(rev, path)
        pkg = re.search(r"^package ([\w.]+)", text, re.M)
        for name in SUITE_CLASS.findall(text):
            found[name] = (module, f"{pkg[1]}.{name}" if pkg else name)
    return found


def registry_paths(repo):
    """The test files that enumerate node types: the grep's and the named suites'."""
    paths = repo.files(REGISTRY_PATTERN, TEST_TREES, fixed=False)
    named = [
        p for p in repo.tracked(TEST_TREES) if os.path.basename(p).split(".")[0] in REGISTRY_NAMED
    ]
    return sorted(set(paths) | set(named))


def registry_suites(repo):
    return suites_in(repo, registry_paths(repo))


# What a registry of registry_paths must say of a record, read as text (comments dropped) so that
# no JVM is needed: a pattern over the suite and the files it draws from, {n} the record's name.
# None marks a registry that names no record, enumerating them reflectively (or a grep match that
# is not of nodes); a registry missing here is reported as unchecked, which the JVM run covers.
BUILT = r"new (?:Varka(?:VectorIR|\w+Nodes)\.)?{n}\(|\b{n}\.of\("
TEST_JAVA = "sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
REGISTRIES = {
    "VarkaWithChildrenSuite": ("undrawn entry or draw", r'"{n}"|' + BUILT, ("IrGrammar",)),
    "VarkaIrFuzzSuite": ("unbuilt entry or draw", r'"{n}"|' + BUILT, ("IrGrammar",)),
    "VarkaLaneTypeSuite": ('instance recipe (case "{n}")', r'case "{n}"', ()),
    "VarkaEmitterBudgetSuite": ("register row", BUILT, ()),
    "VarkaReproductionSuite": ("round trip", BUILT, ()),
    "VarkaEmitCostSuite": ("feature or awaiting-refit entry", r'"{n}["/]', ("EmitCostFit",)),
    "VarkaSmtNodesSuite": (
        "template arm or REFUSED entry",
        # an arm of its own that does not throw refused(), which reads REFUSED
        r"entry\({n}\.class|\bcase {n}(?:\(| \w+ *(?:when\b|->(?! *throw refused\()))",
        ("SmtNodes",),
    ),
    # Only admissible's arms count, to the end of its body: the suite's other matches name some
    # nodes too.
    "VarkaRangeAnalysisSuite": (
        "admissible arm (x: {n})",
        r"(?sm)^( *)(?:\w+ )*def admissible\((?:(?!\n\1\S).)*?\b\w+: {n}\b",
        (),
    ),
    "VarkaVectorIRSharingSuite": None,
    "VarkaLaneFuzz": None,
    "VarkaFuzzTypesSuite": None,  # its "never drew" is of a type's edge values, not of nodes
}


def registry_findings(repo, names):
    """(findings, notes): the registries of registry_paths that do not name a record of names,
    and those this check cannot read."""
    found, notes = [], []
    for path in registry_paths(repo):
        suite = os.path.basename(path).split(".")[0]
        if suite not in REGISTRIES:
            notes.append(f"{path} enumerates node types unread here; unchecked, the JVM run is")
            continue
        if REGISTRIES[suite] is None:
            continue
        what, pattern, extra = REGISTRIES[suite]
        texts = [
            repo.text("HEAD", p) for p in [path] + [f"{TEST_JAVA}Varka{e}.java" for e in extra]
        ]
        text = COMMENT.sub(" ", "\n".join(texts))
        for n in names:
            if not re.search(pattern.replace("{n}", n), text):
                found.append(f"{path} names {n} in no {what.replace('{n}', n)}")
    return found, notes


# --- R2: a removed reason still pinned -----------------------------------------------------


def windows(line):
    """The word windows of a line's string literals, comments and interpolations skipped."""
    if line.strip().startswith(("//", "*", "/*")):
        return []
    out = []
    for lit in LITERAL.findall(line):
        words = lit.split()
        spans = (
            [words]
            if len(words) < WINDOW
            else [words[i : i + WINDOW] for i in range(len(words) - WINDOW + 1)]
        )
        for span in spans:
            w = " ".join(span)
            if len(w) >= MIN_CHARS and not re.search(r"\$|%[sd]|\{\}", w):
                out.append(w)
    return out


def code_of(text):
    """A test file's text without its comments, which pin nothing; a `//` in a literal stays."""
    return CODE.sub(lambda m: " " if m[0][0] == "/" else m[0], text)


def holding(repo, window, places, rev="HEAD"):
    """The files under places holding window, joins collapsed and test files' comments dropped;
    a document is read whole, a stale example in it being as wrong as a stale pin."""
    words = [w for w in window.split() if len(w) > 2] or window.split()
    hits = []
    for p in repo.files("", places, rev, words=words[:8]):
        text = repo.text(rev, p)
        if window in collapse(code_of(text) if p.startswith(TEST_TREES) else text):
            hits.append(p)
    return hits


def reason_findings(repo, diff):
    """(findings, suites): a removed literal's text the tests or documents still hold, and the
    suites holding the old or the new text of a changed literal."""
    main = {p: d for p, d in diff.items() if is_varka_main(p)}
    findings, suites, seen = [], {}, set()
    for path, (removed, added) in sorted(main.items()):
        head = collapse(repo.text("HEAD", path))
        base = collapse(repo.text(repo.base, path))
        for side, lines, other, rev in (
            ("old", removed, head, "HEAD"),
            ("new", added, base, repo.base),
        ):
            for w in dict.fromkeys(w for line in lines for w in windows(line)):
                # A window the other side still has moved or stayed; it was not reworded.
                if w in other or repo.files(w, MAIN_TREES, rev):
                    continue
                hits = holding(repo, w, REASON_PLACES)
                suites.update(suites_in(repo, hits))
                for hit in hits if side == "old" else ():
                    if (hit, path) not in seen:
                        seen.add((hit, path))
                        what = hit if hit.startswith(TEST_TREES) else f"the document {hit}"
                        findings.append(f'{what} still holds "{w}", which {path} no longer says')
    return findings, suites


# --- R3: the generated files ---------------------------------------------------------------


def generated_findings(owed, check_rc, check_out):
    """What the merge driver's two checks report, with the command that settles it."""
    out = []
    if owed:
        out.append(f"a merge owes {', '.join(owed)}; run {REGEN}")
    if check_rc != 0:
        tail = check_out.strip().splitlines()[-1:] or ["failed"]
        out.append(f"dev/varka_generated_merge.py --check: {tail[0]}; run {REGEN}")
    return out


def regen_marker(repo):
    """The (path, blob) pairs every dev/varka_regen_generated.sh --all wrote, in any worktree:
    the shared git dir's varka-regen-all, one `blob path` line each (its last 5000 kept)."""
    common = repo.git("rev-parse", "--path-format=absolute", "--git-common-dir").stdout.strip()
    try:
        with open(os.path.join(common, "varka-regen-all"), encoding="utf-8") as f:
            lines = f.read().splitlines()
    except OSError:
        lines = []
    return {(f[1], f[0]) for f in (line.split() for line in lines) if len(f) == 2}


def unregenerated(repo, generated, base=None):
    """The generated files the branch changes against the base whose text at HEAD no --all
    wrote. git's text merge of a rebase, a cherry-pick or a merge records nothing owed, so a file
    the branch changes is paid only by a run that wrote that very blob: a regeneration commit,
    an amend, a reset or a stacked branch keeping it stays paid, and a later edit, a dropped
    regeneration or an uncommitted one is owed. A file as the base has it owes nothing. A git
    call that fails raises RuntimeError, so that R3 fails rather than passes unread."""
    if not generated:
        return []
    base = base or repo.base

    def git(*args):
        done = repo.git(*args)
        if done.returncode != 0:
            tail = done.stderr.strip().splitlines()[-1:] or [f"exit {done.returncode}"]
            raise RuntimeError(f"git {args[0]} failed: {tail[0]}")
        return done.stdout

    changed = git("diff", "--name-only", "--no-renames", base, "HEAD", "--", *generated)
    changed = changed.split()
    tree = git("ls-tree", "-r", "HEAD", "--", *changed).splitlines() if changed else []
    blobs = dict((t.split("\t", 1)[1], t.split()[2]) for t in tree)
    paid = regen_marker(repo)
    return [p for p in changed if (p, blobs.get(p)) not in paid]


def touches_generated(changed, generated):
    return any(
        p in generated or (is_varka_main(p) and p.startswith(GENERATING_TREES)) for p in changed
    )


# --- the plan and the run ------------------------------------------------------------------


def plan(repo, args, line_base=None):
    line_base = line_base or repo.base
    diff = parse_diff(repo.diff())
    changed = sorted(diff)
    findings = []  # (rule, text)
    suites = {}  # simple name -> [module, fully qualified name, rules]

    def want(found, rule):
        for name, (module, fq) in found.items():
            suites.setdefault(name, [module, fq, set()])[2].add(rule)

    moved = ir_records_changed(repo, changed)
    if moved:
        print(f"R1: the IR records {', '.join(moved)} changed; the registry suites run")
        want(registry_suites(repo), "R1")
        found, notes = registry_findings(repo, declared_records(repo, moved))
        findings += [("R1", f) for f in found]
        for note in notes:
            print(f"R1: {note}")
    found, chosen = reason_findings(repo, diff)
    findings += [("R2", f) for f in found]
    want(chosen, "R2")
    py = [sys.executable, "dev/varka_generated_merge.py"]
    owed = subprocess.run([*py, "--owed"], cwd=repo.root, capture_output=True, text=True)
    if owed.returncode != 0:
        tail = (owed.stdout + owed.stderr).strip().splitlines()[-1:] or ["failed"]
        findings.append(("R3", f"dev/varka_generated_merge.py --owed: {tail[0]}; fix it and rerun"))
    check = subprocess.run([*py, "--check"], cwd=repo.root, capture_output=True, text=True)
    findings += [
        ("R3", f)
        for f in generated_findings(
            owed.stdout.split(), check.returncode, check.stdout + check.stderr
        )
    ]
    listed = subprocess.run([*py, "--list"], cwd=repo.root, capture_output=True, text=True)
    generated = set(listed.stdout.split())
    try:
        if listed.returncode != 0:
            tail = (listed.stdout + listed.stderr).strip().splitlines()[-1:] or ["failed"]
            raise RuntimeError(f"dev/varka_generated_merge.py --list: {tail[0]}")
        owed = unregenerated(repo, generated, line_base)
    except RuntimeError as e:
        owed = []
        findings.append(("R3", f"the generated files could not be read, {e}; fix it and rerun"))
    if owed:
        findings.append(
            (
                "R3",
                f"the branch changes {', '.join(owed)}, which no {REGEN} wrote as HEAD holds "
                f"them, so a text merge may have left them stale; run it and commit its files",
            )
        )
    line_changed = repo.git("diff", "--name-only", "--no-renames", line_base, "HEAD").stdout.split()
    if touches_generated(line_changed, generated):
        names = GENERATED_SUITES + ((AUDIT_SUITE,) if args.full else ())
        tests = repo.tracked(TEST_TREES)
        want(
            suites_in(repo, [p for p in tests if os.path.basename(p).split(".")[0] in names]), "R3"
        )
    line_rng = f"{line_base}..HEAD"
    steps = [
        ("R4", cmd)
        for cmd in (
            [] if args.no_precommit else ["dev/varka_precommit.sh", "--range", line_rng],
            ["dev/varka_plan_lint.py", "--check", "--offline"],
            ["dev/varka_quote_check.py"],
            ["python3", "dev/varka_census.py", "--check"],
            ["python3", "dev/varka_msg_check.py", "size", "--base", repo.base],
        )
        if cmd
    ]
    jvm = []
    if args.lint and not args.no_jvm:
        jvm += [
            ("R4", ["dev/varka_errorprone.sh"]),
            ("R4", ["dev/scalastyle"]),
            ("R4", ["dev/lint-java"]),
        ]
    return findings, steps, jvm, suites


def heavy(cmd):
    """cmd under the heavy slot's lock, with the loopback address the house binds to."""
    lock = os.environ.get("VARKA_HEAVY_LOCK", os.path.expanduser("~/proj/.varka-locks/heavy.lock"))
    wrapped = ["env", "SPARK_LOCAL_IP=127.0.0.1", *cmd]
    if lock and lock != "none":
        os.makedirs(os.path.dirname(lock), exist_ok=True)
        wrapped = ["flock", lock, *wrapped]
    return wrapped


def matrix_command(suites):
    modules = {m for m, _, _ in suites.values()}
    cmd = ["dev/varka_matrix.sh", "--defaults", "--out", OUT, "-j", "2"]
    varka = sorted(n for n in suites if n.startswith("Varka"))
    if varka:
        cmd += ["--suites", ",".join(varka)]
    else:
        cmd += ["--suites", "@none"]
    for name, (module, fq, _) in sorted(suites.items()):
        if not name.startswith("Varka"):
            cmd += ["--extra-suite", f"{module}:{fq}"]
    cmd += ["--module", "catalyst"] if modules == {"catalyst"} else ["--sbt-arg", "-Phive"]
    return cmd


def reported_suites(out):
    """(ran, failed): the simple names of the suites the run's JUnit reports name, and of those
    with a failed or errored test."""
    ran, failed = set(), set()
    for xml in glob.glob(os.path.join(out, "runs", "defaults", "*", "junit", "TEST-*.xml")):
        try:
            suite = ET.parse(xml).getroot()
        except ET.ParseError:
            continue
        name = suite.get("name", "").rsplit(".", 1)[-1]
        ran.add(name)
        if int(suite.get("failures", 0) or 0) + int(suite.get("errors", 0) or 0):
            failed.add(name)
    return ran, failed


def show(cmd):
    return " ".join(cmd)


def run(args):
    root = subprocess.run(
        ["git", "rev-parse", "--show-toplevel"], capture_output=True, text=True, check=True
    ).stdout.strip()
    os.chdir(root)
    repo = Repo(root, None)
    base, line_base, why, line_why = choose_base(repo, args.base)
    if not base:
        print(
            "varka push check: no merge base with origin/master and no Apache Spark commit "
            "this branch imported; pass --base",
            file=sys.stderr,
        )
        return 2
    repo.base = base
    print(f"varka push check: base {short(repo, base)} ({why})")
    if line_why:
        print(f"varka push check: line checks from {short(repo, line_base)} ({line_why})")
    if subprocess.run(
        ["git", "status", "--porcelain", "-uno"], capture_output=True, text=True
    ).stdout.strip():
        print(
            "varka push check: note: the tests run over the working tree, which has changes "
            "beyond HEAD"
        )
    findings, steps, jvm, suites = plan(repo, args, line_base)
    # A rule's findings, suites and steps dropped for one push, for a finding read and judged
    # wrong (an R2 hit on a reason that moved, say): VARKA_PUSH_CHECK_SKIP=R2 (or "R2,R3").
    skip = set(RULES) & set(os.environ.get("VARKA_PUSH_CHECK_SKIP", "").replace(",", " ").split())
    if skip:
        print(f"varka push check: skipping {', '.join(sorted(skip))} (VARKA_PUSH_CHECK_SKIP)")
        findings = [f for f in findings if f[0] not in skip]
        steps = [s for s in steps if s[0] not in skip]
        jvm = [j for j in jvm if j[0] not in skip]
        suites = {n: [m, q, r - skip] for n, (m, q, r) in suites.items() if r - skip}
    failed = list(findings)
    for rule, text in findings:
        print(f"{rule}: {text}")
    if suites:
        print(
            "suites: "
            + ", ".join(f"{n} ({'+'.join(sorted(r))})" for n, (_, _, r) in sorted(suites.items()))
        )
    if not args.no_jvm and suites:
        jvm.append(("suites", matrix_command(suites)))
    for rule, cmd in steps + [(r, heavy(c)) for r, c in jvm]:
        print(f"{'would run' if args.dry_run else 'run'} [{rule}]: {show(cmd)}", flush=True)
        if args.dry_run:
            continue
        if rule == "suites":
            shutil.rmtree(os.path.join(OUT, "runs"), ignore_errors=True)
        rc = subprocess.run(cmd, stdin=subprocess.DEVNULL).returncode
        if rule == "suites":
            ran, bad = reported_suites(OUT)
            # A suite the matrix's search does not find runs nowhere, which must not read as a pass.
            for name in sorted(set(suites) - ran):
                failed.append(("+".join(sorted(suites[name][2])), f"{name} did not run"))
        if rc == 0:
            continue
        if rule != "suites":
            failed.append((rule, f"{show(cmd)} exited {rc}"))
            continue
        if not bad:
            failed.append(("suites", f"the suites' run failed without a failed report; see {OUT}"))
        for name in sorted(bad):
            rules = sorted(suites.get(name, [None, None, {"?"}])[2])
            hint = f"; run {REGEN} if the files are stale" if "R3" in rules else ""
            failed.append(("+".join(rules), f"{name} failed{hint}"))
    if failed:
        print("varka push check: FAILED")
        for rule, text in failed:
            print(f"  {rule}: {text}")
        rules = sorted({r for rule, _ in failed for r in rule.split("+") if r in RULES})
        only = f"VARKA_PUSH_CHECK_SKIP={','.join(rules)} (those only) or " if rules else ""
        print(
            f"varka push check: to push past a finding judged wrong, {only}"
            "VARKA_PUSH_CHECK=off (the whole check); git push --no-verify skips the message "
            "and line checks too"
        )
        return 1
    print("varka push check: " + ("planned, nothing run" if args.dry_run else "passed"))
    return 0


# --- self-test -----------------------------------------------------------------------------


class FakeRepo(Repo):
    """Two trees held in maps, for the rules to read without git."""

    def __init__(self, base_files, head_files):
        super().__init__(None, "BASE")
        self.trees = {"BASE": base_files, "HEAD": head_files}

    def text(self, rev, path):
        return self.trees[rev].get(path, "")

    def files(self, pattern, places, rev="HEAD", fixed=True, words=()):
        def has(t):
            if words:
                return all(w in t for w in words)
            return pattern in t if fixed else re.search(pattern, t)

        return sorted(p for p, t in self.trees[rev].items() if p.startswith(places) and has(t))

    def tracked(self, places):
        return sorted(p for p in self.trees["HEAD"] if p.startswith(places))


IR_BASE = """package x;
public sealed interface VarkaVectorIR {
  record Not(Cond child, int hash) implements Cond {
  }
}
"""
PLAN = "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/P.java"
SUITE = "sql/core/src/test/scala/org/apache/spark/sql/execution/VarkaFilterSuite.scala"
OLD = """    return refusal("kernel meets on an integral lane, and a mask crossing from a floating "
        + "lane is not built");
"""
NEW = """    return refusal("kernel meets on an integral lane, and its conjuncts do not cross "
        + "from a floating lane to it yet");
"""
PINNED = """package org.apache.spark.sql.execution
class VarkaFilterSuite {
  val reason = "its kernel meets on an integral lane, and a mask crossing " +
    "from a floating lane is not built"
}
"""


def diff_of(base, head):
    """A -U0 diff of maps, enough for parse_diff: every line of a changed file removed and
    added."""
    out = []
    for path in sorted(base.keys() | head.keys()):
        if base.get(path) != head.get(path):
            out.append(f"diff --git a/{path} b/{path}")
            out += ["-" + x for x in base.get(path, "").splitlines()]
            out += ["+" + x for x in head.get(path, "").splitlines()]
    return "\n".join(out)


class SelfTest(unittest.TestCase):
    def test_r1_fires_on_a_new_record_and_not_on_a_comment(self):
        added = IR_BASE.replace(
            "}\n}", "}\n  record CrossLane(Cond child, int hash) implements Cond {\n  }\n}"
        )
        repo = FakeRepo({IR_FILE: IR_BASE}, {IR_FILE: added})
        self.assertEqual(ir_records_changed(repo, [IR_FILE]), ["CrossLane"])
        comment = IR_BASE.replace("package x;", "package x;\n// a record Foo(int a) {")
        repo = FakeRepo({IR_FILE: IR_BASE}, {IR_FILE: comment})
        self.assertEqual(ir_records_changed(repo, [IR_FILE]), [])

    def test_r1_fires_on_a_changed_component_wrapped_over_lines(self):
        wrapped = IR_BASE.replace("(Cond child, int hash)", "(Cond child,\n      int hash, int z)")
        repo = FakeRepo({IR_FILE: IR_BASE}, {IR_FILE: wrapped})
        self.assertEqual(ir_records_changed(repo, [IR_FILE]), ["Not"])

    def test_r1_reads_a_record_in_a_familys_holder(self):
        nodes = os.path.dirname(IR_FILE) + "/VarkaCondNodes.java"
        holder = "public interface VarkaCondNodes {\n  record Not(Cond child, int hash)"
        holder += " implements Cond {\n  }\n}\n"
        emptied = "public sealed interface VarkaVectorIR {\n}\n"
        repo = FakeRepo({IR_FILE: IR_BASE}, {IR_FILE: emptied, nodes: holder})
        # A move is one change of one record, which the registries still have to name.
        self.assertEqual(ir_records_changed(repo, [IR_FILE, nodes]), ["Not"])
        self.assertEqual(declared_records(repo, ["Not", "Gone"]), ["Not"])
        added = holder[:-2] + "  record Z(Year y) implements Chrono {\n  }\n}\n"
        repo = FakeRepo({nodes: holder}, {nodes: added})
        self.assertEqual(ir_records_changed(repo, [nodes]), ["Z"])
        zones = os.path.dirname(IR_FILE) + "/VarkaZoneNodes.java"
        zoned = "public interface VarkaZoneNodes {\n"
        zoned += "  record L(int zone) implements Zoned {\n  }\n}\n"
        repo = FakeRepo({}, {zones: zoned})
        self.assertEqual(ir_records_changed(repo, [zones]), ["L"])
        for built in ("new VarkaCondNodes.Not(c)", "new VarkaVectorIR.Not(c)", "new Not(c)"):
            self.assertRegex(built, BUILT.format(n="Not"))

    def test_r1_finds_the_registry_suites_by_grep(self):
        t = "sql/catalyst/src/test/scala/a/"
        repo = FakeRepo(
            {},
            {
                t + "VarkaWithChildrenSuite.scala": "package a\nclass VarkaWithChildrenSuite {\n"
                "  getPermittedSubclasses\n}\n",
                t + "VarkaIrFuzzSuite.scala": "package a\nclass VarkaIrFuzzSuite {}\n",
                t + "VarkaOtherSuite.scala": "package a\nclass VarkaOtherSuite {}\n",
            },
        )
        self.assertEqual(
            sorted(registry_suites(repo)), ["VarkaIrFuzzSuite", "VarkaWithChildrenSuite"]
        )

    def test_r1_names_the_registry_that_lacks_a_record_without_a_jvm(self):
        t = "sql/catalyst/src/test/scala/a/"
        repo = FakeRepo(
            {},
            {
                t + "VarkaWithChildrenSuite.scala": 'getPermittedSubclasses - "Not"',
                t + "VarkaLaneTypeSuite.scala": 'a node type was added case "CrossLane" =>',
                t + "VarkaEmitterBudgetSuite.scala": "getPermittedSubclasses BoundedDivide.of(c)",
                t + "VarkaNewSuite.scala": "never drew",
            },
        )
        found, notes = registry_findings(repo, ["CrossLane", "BoundedDivide"])
        self.assertCountEqual(
            [f.split("/")[-1] for f in found],
            [
                "VarkaWithChildrenSuite.scala names CrossLane in no undrawn entry or draw",
                "VarkaWithChildrenSuite.scala names BoundedDivide in no undrawn entry or draw",
                "VarkaLaneTypeSuite.scala names BoundedDivide in no instance recipe "
                '(case "BoundedDivide")',
                "VarkaEmitterBudgetSuite.scala names CrossLane in no register row",
            ],
        )
        self.assertEqual(len(notes), 1)
        self.assertIn("VarkaNewSuite.scala enumerates node types unread here", notes[0])

    def test_r1_reads_the_smt_refusals_and_the_range_suites_admissible_arms(self):
        # 23 Nov 2026: a record in the refused arm but not REFUSED, and one in another match of
        # VarkaRangeAnalysisSuite but not admissible's, each passed the text check before.
        t, s = "sql/catalyst/src/test/scala/a/", TEST_JAVA + "VarkaSmtNodes.java"
        ra = "  def leafRole = n match {\n    case _: Mix =>\n  }\n  private def admissible(\n"
        ra += "    case x: Not => go(x.child())\n    case y: Year => y.days()\n  }\n"
        ra += "  def later = n match {\n    case _: Fold =>\n  }\n"
        repo = FakeRepo(
            {},
            {
                TEST_JAVA + "VarkaSmtNodesSuite.java": "getPermittedSubclasses",
                s: "entry(Year.class, R)\ncase Not _ -> no();\ncase Year _, Mix _ -> refused\n"
                "case Fold f -> throw refused(f);",
                t + "VarkaRangeAnalysisSuite.scala": ra,
            },
        )
        found, notes = registry_findings(repo, ["Not", "Year", "Mix", "Fold"])
        self.assertCountEqual(
            [f.split("/")[-1] for f in found],
            [
                "VarkaSmtNodesSuite.java names Mix in no template arm or REFUSED entry",
                "VarkaSmtNodesSuite.java names Fold in no template arm or REFUSED entry",
                "VarkaRangeAnalysisSuite.scala names Mix in no admissible arm (x: Mix)",
                "VarkaRangeAnalysisSuite.scala names Fold in no admissible arm (x: Fold)",
            ],
        )
        self.assertEqual(notes, [])

    def topic(self, d):
        """A repository whose master and topic both changed g.json, at either end, topic
        checked out over h.json as the base has it: (repo, commit)."""
        repo = Repo(d, "master")
        env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        repo.env = {**env, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}

        def commit(path, text, msg):
            with open(os.path.join(repo.root, path), "w", encoding="utf-8") as f:
                f.write(text)
            repo.git("add", path, check=True)
            repo.git("commit", "-q", "-m", msg, check=True)

        repo.git("init", "-q", "-b", "master", check=True)
        for k, v in (("user.name", "t"), ("user.email", "t@t"), ("core.hooksPath", "/n")):
            repo.git("config", k, v, check=True)
        commit("g.json", "1\n2\n3\n", "base")
        commit("h.json", "h\n", "base h")
        repo.git("checkout", "-q", "-b", "topic", check=True)
        commit("g.json", "1 topic\n2\n3\n", "topic")
        repo.git("checkout", "-q", "master", check=True)
        commit("g.json", "1\n2\n3 m\n", "master")
        repo.git("checkout", "-q", "topic", check=True)
        return repo, commit

    def regen(self, repo, text=None):
        """--all as its marker records it: g.json rewritten to text, if given, then the blob of
        each generated file appended to the shared git dir's marker."""
        if text:
            with open(os.path.join(repo.root, "g.json"), "w", encoding="utf-8") as f:
                f.write(text)
        common = repo.git("rev-parse", "--path-format=absolute", "--git-common-dir").stdout
        with open(os.path.join(common.strip(), "varka-regen-all"), "a", encoding="utf-8") as f:
            for path in ("g.json", "h.json"):
                f.write(f"{repo.git('hash-object', path).stdout.strip()} {path}\n")

    def owed(self, repo):
        """unregenerated's files over the merge base with master, as the push check sees them."""
        repo.base = repo.git("merge-base", "HEAD", "master", check=True).stdout.strip()
        return unregenerated(repo, {"g.json", "h.json"})

    def test_r3_a_changed_generated_file_is_owed_until_all_writes_its_blob(self):
        with tempfile.TemporaryDirectory() as d:
            repo, commit = self.topic(d)
            self.assertEqual(self.owed(repo), ["g.json"])
            # #1323: a rebase text-merged g.json and was pushed without --all.
            repo.git("rebase", "-q", "master", check=True)
            self.assertEqual(self.owed(repo), ["g.json"])
            # Regenerated but not committed: HEAD's blob is still the text merge's.
            self.regen(repo, "1 topic\n2\n3 m regenerated\n")
            self.assertEqual(self.owed(repo), ["g.json"])
            # The regeneration commit holds the blob the run wrote, so it pays itself.
            repo.git("commit", "-q", "-am", "regenerate", check=True)
            self.assertEqual(self.owed(repo), [])
            # A later edit owes; a reset to the regenerated commit or a reworded amend does not.
            commit("g.json", "1 topic prose\n2\n3 m regenerated\n", "prose")
            self.assertEqual(self.owed(repo), ["g.json"])
            repo.git("reset", "-q", "--hard", "HEAD~1", check=True)
            repo.git("commit", "-q", "--amend", "-m", "reworded", check=True)
            self.assertEqual(self.owed(repo), [])
            with open(os.path.join(d, "g.json"), "a", encoding="utf-8") as f:
                f.write("by hand\n")
            repo.git("commit", "-q", "-a", "--amend", "--no-edit", check=True)
            self.assertEqual(self.owed(repo), ["g.json"])

    def test_r3_a_rebase_that_drops_the_regeneration_owes_again(self):
        with tempfile.TemporaryDirectory() as d:
            repo, commit = self.topic(d)
            repo.git("rebase", "-q", "master", check=True)
            self.regen(repo, "1 topic\n2\n3 m regenerated\n")
            repo.git("commit", "-q", "-am", "regen g", check=True)
            commit("z.txt", "z\n", "topic's own file")
            self.assertEqual(self.owed(repo), [])
            env, repo.env = repo.env, dict(repo.env, GIT_SEQUENCE_EDITOR="sed -i '/regen g/d'")
            repo.git("rebase", "-q", "-i", "master", check=True)
            repo.env = env
            self.assertEqual(self.owed(repo), ["g.json"])

    def test_r3_a_reset_to_orig_head_keeps_what_all_wrote_before_the_rebase(self):
        with tempfile.TemporaryDirectory() as d:
            repo, _ = self.topic(d)
            self.regen(repo)
            self.assertEqual(self.owed(repo), [])
            repo.git("rebase", "-q", "master", check=True)
            self.assertEqual(self.owed(repo), ["g.json"])
            repo.git("reset", "-q", "--hard", "ORIG_HEAD", check=True)
            self.assertEqual(self.owed(repo), [])

    def test_r3_a_branch_made_or_stacked_on_a_paid_one_in_another_worktree_is_paid(self):
        with tempfile.TemporaryDirectory() as d, tempfile.TemporaryDirectory() as e:
            repo, commit = self.topic(d)
            repo.git("rebase", "-q", "master", check=True)
            self.regen(repo, "1 topic\n2\n3 m regenerated\n")
            repo.git("commit", "-q", "-am", "regenerate", check=True)
            repo.git("checkout", "-q", "-b", "child", check=True)
            self.assertEqual(self.owed(repo), [])
            # A stacked branch in a second worktree reads the marker the first one wrote.
            wt = os.path.join(e, "wt")
            repo.git("worktree", "add", "-q", "-b", "stacked", wt, "child", check=True)
            other = Repo(wt, "master")
            other.env = repo.env
            with open(os.path.join(wt, "w.txt"), "w", encoding="utf-8") as f:
                f.write("w\n")
            other.git("add", "w.txt", check=True)
            other.git("commit", "-q", "-m", "stacked", check=True)
            self.assertEqual(self.owed(other), [])
            # And a run in the second worktree pays a commit the first one checks.
            self.regen(other, "1 topic\n2\n3 m again\n")
            other.git("commit", "-q", "-am", "again", check=True)
            repo.git("checkout", "-q", "--detach", "stacked", check=True)
            self.assertEqual(self.owed(repo), [])

    AUDIT = "sql/varka/width_audit.json"

    def stub_regen(self, root, listed=None):
        """The regeneration script over stubs in root: a merge driver whose --list names g.json
        and the width audit (or runs listed), a census that rewrites g.json if `dirty` exists."""
        script = os.path.join(
            os.path.dirname(os.path.abspath(__file__)), "varka_regen_generated.sh"
        )
        with open(script, encoding="utf-8") as f:
            regen = f.read()
        if listed is None:
            listed = f"print('g.json\\n{self.AUDIT}')"
        stubs = {
            "dev/varka_regen_generated.sh": regen,
            "dev/varka_generated_merge.py": f"import sys\nif sys.argv[1:] == ['--list']:\n"
            f"    {listed}\n",
            "dev/varka_census.py": "import os\n"
            "if os.path.exists('dirty'):\n"
            "    open('g.json', 'a').write('rewritten\\n')\n",
            "build/sbt": "#!/bin/sh\n",
            self.AUDIT: '{"host": {"cpu": "Audit CPU"}}\n',
        }
        for rel, text in stubs.items():
            os.makedirs(os.path.join(root, os.path.dirname(rel)), exist_ok=True)
            with open(os.path.join(root, rel), "w", encoding="utf-8") as f:
                f.write(text)
            os.chmod(os.path.join(root, rel), 0o755)

    def run_regen(self, repo, root, cpu):
        """--all in root on a CPU of that name, which must pass."""
        with open(os.path.join(repo.root, ".git", "cpuinfo"), "w", encoding="utf-8") as f:
            f.write(f"model name\t: {cpu}\n")
        env = dict(repo.env, VARKA_CPUINFO=os.path.join(repo.root, ".git", "cpuinfo"))
        env["VARKA_HEAVY_LOCK"] = os.path.join(repo.root, ".git", "heavy.lock")
        cmd = [os.path.join(root, "dev", "varka_regen_generated.sh"), "--all"]
        run = subprocess.run(cmd, cwd=root, env=env, capture_output=True, text=True)
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)

    def r3(self, repo):
        """plan()'s R3 findings over the merge base with master."""
        repo.base = repo.git("merge-base", "HEAD", "master", check=True).stdout.strip()
        args = argparse.Namespace(full=False, no_precommit=True, lint=False, no_jvm=True)
        return [f for rule, f in plan(repo, args)[0] if rule == "R3"]

    def test_r3_the_push_check_owes_an_audit_that_all_skipped_on_another_cpu(self):
        with tempfile.TemporaryDirectory() as d:
            repo, _ = self.topic(d)
            self.stub_regen(d)
            repo.git("add", ".", check=True)
            repo.git("commit", "-q", "-m", "stubs", check=True)
            self.assertEqual(len(self.r3(repo)), 1)
            self.assertIn("g.json", self.r3(repo)[0])
            self.run_regen(repo, d, "Another CPU")
            found = self.r3(repo)
            self.assertEqual(len(found), 1, found)
            self.assertIn(f"changes {self.AUDIT}, which no {REGEN}", found[0])
            self.run_regen(repo, d, "Audit CPU")
            self.assertEqual(self.r3(repo), [])

    def test_r3_a_failing_list_fails_the_push_check(self):
        with tempfile.TemporaryDirectory() as d:
            repo, _ = self.topic(d)
            self.stub_regen(d, listed="sys.exit('no driver list')")
            found = self.r3(repo)
            self.assertEqual(len(found), 1, found)
            self.assertIn("--list: no driver list", found[0])
            repo.base = "no-such-rev"
            with self.assertRaisesRegex(RuntimeError, "git diff failed"):
                unregenerated(repo, {"g.json"})

    def test_r3_the_marker_keeps_each_line_once_at_its_last_place_and_its_last_5000(self):
        with tempfile.TemporaryDirectory() as d:
            repo, _ = self.topic(d)
            self.stub_regen(d)
            g = f"{repo.git('hash-object', 'g.json').stdout.strip()} g.json"
            marker = os.path.join(d, ".git", "varka-regen-all")
            with open(marker, "w", encoding="utf-8") as f:
                f.write("".join(f"{i:040x} old{i}\n" for i in range(6000)) + f"{g}\n")
                f.write(f"{g}\n{0:040x} old0\n")
            self.run_regen(repo, d, "Audit CPU")
            self.run_regen(repo, d, "Audit CPU")
            with open(marker, encoding="utf-8") as f:
                lines = f.read().splitlines()
            self.assertEqual(len(lines), 5000)
            self.assertEqual(len(set(lines)), 5000)
            self.assertEqual(lines[-2], g)
            self.assertEqual(lines[-3], f"{0:040x} old0")
            self.assertEqual(lines[0], f"{1003:040x} old1003")

    def test_r3_the_regeneration_marker_appends_blobs_and_leaves_a_skipped_audit_out(self):
        with tempfile.TemporaryDirectory() as d, tempfile.TemporaryDirectory() as e:
            repo, _ = self.topic(d)
            # Run in a second worktree, so that the marker is read back from the shared git dir.
            wt = os.path.join(e, "wt")
            repo.git("worktree", "add", "-q", "--detach", wt, check=True)
            other = Repo(wt, "master")
            other.env = repo.env
            audit = self.AUDIT
            self.stub_regen(wt)
            marker = os.path.join(d, ".git", "varka-regen-all")
            # A rewritten file is listed as the run left it; the last run appends to the first.
            cases = (
                ("Another CPU", "", ["g.json"], True),
                ("Audit CPU", "", ["g.json", audit], True),
                ("Audit CPU", "dirty", ["g.json", audit], True),
                ("Audit CPU", "dirty", ["g.json", audit], False),
            )
            want = set()
            for cpu, flag, listed, fresh in cases:
                if fresh:
                    want = set()
                    if os.path.exists(marker):
                        os.remove(marker)
                if flag:
                    open(os.path.join(wt, flag), "w").close()
                self.run_regen(repo, wt, cpu)
                want |= {(p, other.git("hash-object", p).stdout.strip()) for p in listed}
                self.assertEqual(regen_marker(repo), want, (cpu, flag))
            self.assertEqual(len(want), 3)  # both runs' g.json and the one audit blob

    def test_r2_fires_on_a_removed_reason_a_test_pins_split_elsewhere(self):
        base = {PLAN: OLD, SUITE: PINNED}
        head = {PLAN: NEW, SUITE: PINNED}
        found, suites = reason_findings(FakeRepo(base, head), parse_diff(diff_of(base, head)))
        self.assertTrue(found and SUITE in found[0], found)
        self.assertEqual(list(suites), ["VarkaFilterSuite"])

    def test_r2_is_quiet_when_the_test_holds_the_new_text_but_runs_it(self):
        repinned = PINNED.replace(
            'a mask crossing " +\n    "from a floating lane is not built',
            "its conjuncts do not cross from a floating lane to it",
        )
        base = {PLAN: OLD, SUITE: PINNED}
        head = {PLAN: NEW, SUITE: repinned}
        found, suites = reason_findings(FakeRepo(base, head), parse_diff(diff_of(base, head)))
        self.assertEqual(found, [])
        self.assertEqual(list(suites), ["VarkaFilterSuite"])

    def test_r2_is_quiet_when_the_text_only_moved_or_rewrapped(self):
        rewrapped = OLD.replace('a floating "\n        + "lane', 'a "\n        + "floating lane')
        base = {PLAN: OLD, SUITE: PINNED}
        head = {PLAN: rewrapped, SUITE: PINNED}
        found, _ = reason_findings(FakeRepo(base, head), parse_diff(diff_of(base, head)))
        self.assertEqual(found, [])

    def test_r2_reads_no_comment_of_a_test_but_a_whole_document(self):
        text = "a mask crossing from a floating lane is not built"
        noted = (
            f'class VarkaFilterSuite {{\n  // {text}\n  /* or\n   * {text} */ "http://x" // {text}'
        )
        doc = "docs/sql-varka.md"
        base = {PLAN: OLD, SUITE: noted, doc: f"the reason, {text[:30]}\n{text[30:]}.\n"}
        head = dict(base, **{PLAN: NEW})
        found, _ = reason_findings(FakeRepo(base, head), parse_diff(diff_of(base, head)))
        self.assertTrue(found and all(f.startswith(f"the document {doc} ") for f in found), found)

    def test_r2_skips_comments_and_short_literals(self):
        self.assertEqual(windows('  // "a mask crossing from a floating lane is not built"'), [])
        self.assertEqual(windows('  x("built", "lane")'), [])

    def test_r3_fires_on_an_owed_or_failed_check_with_the_command(self):
        found = generated_findings(["sql/varka/emitted_bytes.json"], 0, "")
        self.assertTrue(found and REGEN in found[0])
        self.assertTrue(REGEN in generated_findings([], 1, "missing a coverage row\n")[0])
        self.assertEqual(generated_findings([], 0, "ok"), [])

    def test_r3_runs_the_suites_for_a_varka_main_or_generated_file_only(self):
        gen = {"sql/varka/emitted_bytes.json"}
        self.assertTrue(touches_generated([PLAN], gen))
        self.assertTrue(touches_generated(["sql/varka/emitted_bytes.json"], gen))
        self.assertFalse(touches_generated(["sql/varka/plans/m8/PLAN.md", SUITE], gen))

    def test_the_matrix_call_builds_catalyst_alone_when_it_can(self):
        cat = {"VarkaIrFuzzSuite": ["catalyst", "a.VarkaIrFuzzSuite", {"R1"}]}
        self.assertIn("--module", matrix_command(cat))
        both = dict(cat, VarkaFilterSuite=["sql", "b.VarkaFilterSuite", {"R2"}])
        self.assertIn("-Phive", matrix_command(both))
        self.assertNotIn("--module", matrix_command(both))

    def test_the_lock_can_be_turned_off(self):
        saved = os.environ.get("VARKA_HEAVY_LOCK")
        try:
            os.environ["VARKA_HEAVY_LOCK"] = "none"
            self.assertEqual(heavy(["x"])[:2], ["env", "SPARK_LOCAL_IP=127.0.0.1"])
            with tempfile.TemporaryDirectory() as d:
                os.environ["VARKA_HEAVY_LOCK"] = os.path.join(d, "l", "heavy.lock")
                self.assertEqual(heavy(["x"])[0], "flock")
        finally:
            os.environ.pop("VARKA_HEAVY_LOCK", None)
            if saved is not None:
                os.environ["VARKA_HEAVY_LOCK"] = saved


class BaseSelfTest(unittest.TestCase):
    """The bases over a scratch repository: Apache Spark's history on its own line from a
    common root, merged into a Varka branch, with its remote discovered by URL."""

    STUBS = {
        # --list names the generated file the merge moves, so the merge base reads it as a
        # file the branch changed and owes a regeneration.
        "dev/varka_generated_merge.py": "#!/usr/bin/env python3\nimport sys\n"
        "if sys.argv[1:] == ['--list']:\n    print('sql/varka/coverage.json')\n",
        "dev/varka_plan_lint.py": "#!/usr/bin/env python3\nimport sys\nsys.exit(0)\n",
        "dev/varka_quote_check.py": "#!/usr/bin/env python3\nimport sys\nsys.exit(0)\n",
        "dev/varka_census.py": "#!/usr/bin/env python3\nimport sys\nsys.exit(0)\n",
        "dev/varka_msg_check.py": "#!/usr/bin/env python3\nimport sys\nsys.exit(0)\n",
    }

    def git(self, repo, *args, check=True):
        done = subprocess.run(
            ["git", *args], cwd=repo, capture_output=True, text=True, env=self.env
        )
        if check:
            self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
        return done.stdout.strip()

    def write(self, repo, path, text):
        full = os.path.join(repo, path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w", encoding="utf-8") as f:
            f.write(text)

    def commit(self, repo, message):
        self.git(repo, "add", "-A")
        self.git(repo, "commit", "-q", "-m", message)

    def fixture(self, d):
        """(repo, origin, the imported Apache Spark commit, the import merge): a common root,
        Varka's `master` from it at origin/master, Apache Spark's next commit on its own line
        (a foreign trailer, a file our rules dislike, and a generated file it moves), and
        `varka-sync` which merges it."""
        repo = os.path.join(d, "repo")
        os.makedirs(repo)
        env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        self.env = {**env, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_NOSYSTEM": "1"}
        self.git(repo, "init", "-q", "-b", "spark")
        for key, value in (
            ("user.name", "t"),
            ("user.email", "t@t"),
            ("core.hooksPath", "/n"),
            ("commit.gpgsign", "false"),
        ):
            self.git(repo, "config", key, value)
        self.write(repo, "common/Spark.scala", "object Spark {}\n")
        self.write(repo, "sql/varka/coverage.json", '{"root": true}\n')
        self.commit(repo, "the common root")
        root = self.git(repo, "rev-parse", "HEAD")
        # Varka's line: its own tree, holding a file Apache Spark never has.
        self.git(repo, "checkout", "-q", "-b", "master", root)
        self.write(repo, "sql/varka/old/VarkaFile.java", "package old;\nclass VarkaFile {}\n")
        for path, text in self.STUBS.items():
            self.write(repo, path, text)
            os.chmod(os.path.join(repo, path), 0o755)
        shutil.copy(
            os.path.join(os.path.dirname(os.path.abspath(__file__)), "varka_precommit.sh"),
            os.path.join(repo, "dev", "varka_precommit.sh"),
        )
        self.commit(repo, "varka base")
        origin = self.git(repo, "rev-parse", "HEAD")
        self.git(repo, "update-ref", "refs/remotes/origin/master", origin)
        self.git(repo, "remote", "add", "upstream", "https://github.com/apache/spark.git")
        # Apache Spark's next commit: a file over the column limit, a generated file it moves,
        # and a foreign trailer.
        self.git(repo, "checkout", "-q", "spark")
        self.write(
            repo, "upstream/Owned.scala", 'object Owned {\n  val long = "' + "x" * 90 + '"\n}\n'
        )
        self.write(repo, "sql/varka/coverage.json", '{"spark": true}\n')
        self.commit(repo, "Upstream work\n\nCo-Authored-By: Upstream <up@example.com>")
        imported = self.git(repo, "rev-parse", "HEAD")
        self.git(repo, "update-ref", "refs/remotes/upstream/master", imported)
        self.git(repo, "checkout", "-q", "master")
        self.git(repo, "checkout", "-q", "-b", "varka-sync")
        self.git(
            repo,
            "merge",
            "-q",
            "--no-ff",
            "-m",
            "Merge apache/spark master",
            "refs/remotes/upstream/master",
        )
        return repo, origin, imported, self.git(repo, "rev-parse", "HEAD")

    def check(self, repo, *args):
        env = dict(self.env, VARKA_HEAVY_LOCK="none")
        env.pop("VARKA_PUSH_CHECK_SKIP", None)
        return subprocess.run(
            [sys.executable, "-I", os.path.abspath(__file__), "--no-jvm", *args],
            cwd=repo,
            env=env,
            capture_output=True,
            text=True,
        )

    def test_the_sync_branch_passes_from_the_merge_that_imported_upstream(self):
        with tempfile.TemporaryDirectory() as d:
            repo, origin, imported, merge = self.fixture(d)
            done = self.check(repo)
            self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
            # Varka's tree rules read the merge base; the line range starts at the import.
            self.assertIn(f"base {origin[:11]} (the merge base with origin/master)", done.stdout)
            self.assertIn(f"line checks from {merge[:11]}", done.stdout)
            self.assertIn("the merge that imported upstream/master", done.stdout)
            # Apache Spark's commit is not in the range the line and message checks read.
            revs = self.git(repo, "rev-list", "--no-merges", f"{merge}..HEAD")
            self.assertNotIn(imported, revs.split())
            # Apache Spark's commit as a tree base would show Varka's own file as added; that
            # is why the tree rules keep the merge base.
            added = self.git(repo, "diff", "--name-only", imported, "HEAD")
            self.assertIn("sql/varka/old/VarkaFile.java", added.split())
            # Forced back to the merge base for both, Apache Spark's file and merged generated
            # file are read as the branch's own, and fail.
            old = self.check(repo, "--base", "origin/master")
            self.assertEqual(old.returncode, 1, old.stdout + old.stderr)
            self.assertIn(f"base {origin[:11]} (given by --base)", old.stdout)
            self.assertIn("line over 100 columns", old.stdout)
            self.assertIn("R3:", old.stdout)
            self.assertIn("sql/varka/coverage.json", old.stdout)

    def test_our_clean_commit_passes_and_our_planted_violation_fails_as_R4(self):
        with tempfile.TemporaryDirectory() as d:
            repo, _, _, merge = self.fixture(d)
            self.write(
                repo, "sql/varka/engine/src/main/java/x/Ours.java", "package x;\nclass Ours {\n}\n"
            )
            self.commit(repo, "our clean change")
            done = self.check(repo)
            self.assertEqual(done.returncode, 0, done.stdout + done.stderr)
            with open(os.path.join(repo, "sql/varka/engine/src/main/java/x/Ours.java"), "a") as f:
                f.write("// " + "y" * 110 + "\n")
            self.commit(repo, "our planted violation")
            done = self.check(repo)
            self.assertEqual(done.returncode, 1, done.stdout + done.stderr)
            self.assertIn("R4:", done.stdout)
            self.assertIn("line over 100 columns", done.stdout)
            self.assertIn(f"line checks from {merge[:11]}", done.stdout)

    def test_a_branch_without_upstream_uses_the_merge_base_for_both(self):
        with tempfile.TemporaryDirectory() as d:
            repo, origin, _, _ = self.fixture(d)
            self.git(repo, "checkout", "-q", "master")
            chosen = Repo(repo, None)
            chosen.env = self.env
            self.assertEqual(
                choose_base(chosen), (origin, origin, "the merge base with origin/master", None)
            )

    def test_base_overrides_both_and_apache_is_found_by_its_url(self):
        with tempfile.TemporaryDirectory() as d:
            repo, _, _, merge = self.fixture(d)
            chosen = Repo(repo, None)
            chosen.env = self.env
            self.assertEqual(choose_base(chosen)[1], merge)
            self.assertEqual(
                choose_base(chosen, explicit="origin/master"),
                ("origin/master", "origin/master", "given by --base", None),
            )
            # The remote is found by its URL, not by the name `upstream`.
            self.git(repo, "remote", "rename", "upstream", "spark-source")
            self.assertEqual(choose_base(chosen)[1], merge)


def main(argv):
    if argv[1:2] == ["--self-test"] or argv[1:2] == ["--selftest"]:
        result = unittest.main(argv=argv[:1], exit=False, verbosity=1).result
        return 0 if result.wasSuccessful() else 1
    if argv[1:2] == ["--print-base"]:
        # The pre-push hook reads the same range base for its message and line checks, so that
        # they cannot disagree about which commits are Varka's. It is the line base: the merge
        # that imported Apache Spark on a sync branch, the merge base otherwise.
        root = subprocess.run(
            ["git", "rev-parse", "--show-toplevel"], capture_output=True, text=True
        )
        if root.returncode != 0:
            return 2
        head = argv[2] if len(argv) > 2 else "HEAD"
        _, line_base, _, _ = choose_base(Repo(root.stdout.strip(), None), head=head)
        if not line_base:
            return 2
        print(line_base)
        return 0
    p = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    p.add_argument("--base")
    p.add_argument("--dry-run", action="store_true")
    p.add_argument("--no-jvm", action="store_true")
    p.add_argument("--lint", action="store_true")
    p.add_argument("--full", action="store_true")
    p.add_argument("--no-precommit", action="store_true", help="the pre-push hook ran it already")
    return run(p.parse_args(argv[1:]))


if __name__ == "__main__":
    sys.exit(main(sys.argv))
