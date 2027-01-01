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
The scope of an option matrix run: which suites a branch changed, and what a changed run keeps.

Five modes, all called by `.github/workflows/varka-option-matrix.yml`:

  dev/varka_matrix_scope.py BASE HEAD --suites

prints the suites the diff from `BASE` to `HEAD` adds or changes (and those a changed skip-list
line names, or that name a changed benchmark class), one per line, the list the workflow's "Find
the changed suites" step hands to the planner's first stage. A change to the option table or the
matrix's own classes names `VarkaMatrixSuite`, as `dev/varka_ops/pre-pr.sh`'s `pick_suites` does.
A change to the proof renderer `VarkaProofFiles.java` names `VarkaProofFilesSuite` and the suites
that call it, and one to a top-level `sql/varka/proofs/*.smt2` names `VarkaProofFilesSuite` (the
local gate's picker does neither). A diff that fails names nothing, so no suite runs first.

  dev/varka_matrix_scope.py BASE HEAD --kind

prints the scope a pull request's diff needs, for a run dispatched with `scope=auto`: `full` when it
changes main code, the build or the matrix's own tooling; `none` when every path is documentation or
tooling the bins never run (`*.md`, `docs/`, `dev/` and `.github/` outside the matrix's files, a
milestone's `fanout/`, a post's figures), since then no configuration can turn a test red that the
Build ran green; `changed` when every other path is a suite, a proof the proof suite reads, or the
skip list `sql/varka/matrix/skips.tsv` (`--suites` then names the suites its changed lines name), so
that the changed suites' bins cover it. Benchmark-only paths (`BENCH`: `sql/varka/bench/`, the
engine's JMH sources and results, a `*Benchmark` class under `src/test` that no suite names, a
`benchmarks/*.txt` result) count as documentation: no bin runs them. A benchmark class a suite names
(`VarkaDecimalPairSpikeSuite` calls `VarkaDecimalPairSpikeBenchmark.checkAll`) is `changed`, and
`--suites` names those suites. So is a test helper of Varka's that at most MAX_HELPER_SUITES suites
can reach, by name, through other helpers too (`helper_users`); one that nothing uses counts as
documentation, and one the build, a script or a service file names is `full`. Anything else - a
helper more suites share, a test resource, data a suite reads, a deleted file - prints `full`, as do
an empty diff and a diff that fails. The diff here counts deletions, which `--suites` leaves out.

A plain-text result file (`RESULT`: a `.txt` under `sql/varka/plans/**/results/` or
`sql/varka/spikes/`) that nothing reads counts as documentation too, deleted or renamed ones by
their old names (`unread_results`). The head's tree is searched: a result file is read when a file
that is neither Markdown nor a result file names it, or names its directory or one above it up to
`results` or the spike, as a path, as quoted path pieces (`"m99", "results"`) or with a wildcard or
variable for the file. A script kept in a folder below `results` reads all of that folder, and one
directly in `results` reads what starts with its own task id (`VARKA-<n>`), or all of it when it has
none. A script that the diff itself adds or changes there (`SCRIPT`) counts as a result file: when
nothing names it, no bin runs it, and it and the results it writes are documentation. A wildcard in
place of a directory name (`plans/*/results`) names no directory: the quote check globs the result
files directly in every `results` folder that way, and counting it would count all of those. A walk
of a milestone's folder itself (`plans/m99`) is not seen. The generated files are read: their tools
name them.

  dev/varka_matrix_scope.py PLAN.json --scope changed|full|none

(VARKA-718) applies the run's scope to the planner's plan. With `full`, or anything but
`changed` and `none`, the plan is left as the planner wrote it. With `none` both lists are
emptied and the run's verdict is green with no bin: the diff changed nothing a bin runs. With
`changed`, the plan's `rest` list is emptied when its `first` list, the changed suites' bins,
is not empty, and the step prints the summary line. When `first` is empty - no changed suite,
or every name the changed files hold dropped by the planner's exclusions, its stages, or its cap -
the plan is left whole and the line says so: a run of zero bins would be green and cover nothing.
A plan the planner split over both lists for GitHub's cap of jobs (`split`) is left whole too.

  dev/varka_matrix_scope.py PLAN.json --configs "defaults,cse=false"

(VARKA-720) keeps the units of the configurations named, and drops a bin left with none. The
default, an empty list, keeps every configuration as the planner wrote it; a filter that would
leave no bin at all keeps the whole plan, since a run of zero bins would be green and cover
nothing.

A list holding a `;` or a line break is split there instead of at the commas (VARKA-780): a
combined configuration such as `useAVX=2,wideConversionForm=MAGIC` has a comma in its name, so a
list that names one separates its entries with `;`.

  dev/varka_matrix_scope.py --select FILE MATRIX PR_RUN CONFIGS [CHANGED]

(VARKA-780) prints the configuration list a run plans, `;` between its names, or nothing for
every configuration. A non-blank CONFIGS is the caller's own list and wins. Otherwise MATRIX
`full` runs every configuration, `core` the configurations FILE lists (the core matrix,
`sql/varka/matrix/core-configs.tsv`, one name a line, `#` comments), and `auto` the core when
PR_RUN is `true`, a run that tests a pull request's code, and every configuration on master, or
when the file CHANGED (the changed suites, one a line) names `VarkaMatrixSuite`, which a change
to the option table does. The list is `;`-ended, so that one combined name stays whole. A
core list that cannot be read, or holds no name, runs every configuration, with a warning on
stderr: a run of fewer configurations than asked must never be silent.

  dev/varka_matrix_scope.py --select FILE MATRIX PR_RUN CONFIGS CHANGED \\
      --base-tree DIR --configurations LISTING

(VARKA-792) is how an `auto` run that changes the option table plans less than every
configuration. DIR holds the base's copies of `VarkaEmitOption.java`, `VarkaEmitOptions.java`,
`sql/varka/matrix/option-classes.tsv`, `VarkaMatrixRuns.java` and `VarkaMatrix.scala`, each under
its repository path (the workflow's "Find the changed suites" step writes them with `git show`),
the head's are the working tree's, and LISTING is the Build's list of configurations, one name a
line. The run then plans the core list and the configurations of each option the base lacks or
whose entry or enum changed (its values), those that set it in any piece of their name; a removed
option adds none. Each such option is named on stderr with its configurations. Every
configuration runs, with a warning, when a table or `option-classes.tsv` cannot be read at either
side, when an option's kind (flag, count, choice) or class changes, when any `VarkaMatrix*` test
source (the classes that turn the table into configurations and the harness each suite runs
through) differs or is new, when `VarkaEmitOption.java` changes outside its table, or when an
entry names a constant that cannot be read. An entry's named constants, its own file's and the
options record's (`VarkaEmitOptions.USE_AVX_UNKNOWN`), are read through to a fixed point, so a
change to one adds the entries that use it; a cycle, or a `VarkaEmitOptions.NAME` the record does
not define as a constant, plans everything. A default an entry takes from the record's defaults
(`VarkaEmitOptions.DEFAULTS.x()`) is read as the value `DEFAULTS` sets for `x`. A value that lives
in another class, such as
`VarkaEmitBudget.CALL_SITE_BUDGET`, is not read: a change there is not seen.
Without the two flags (an older workflow) the option table's change plans every configuration.

  dev/varka_matrix_scope.py --selftest
"""

import argparse
import contextlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

# The changed test files that are suites, by their simple names (pre-pr.sh's `suites`).
SUITE = re.compile(r"^sql/(?:catalyst|core)/src/test/.*/([^/]+Suite)\.(?:scala|java)$")
# A change to the option table or the matrix's own classes runs the suite that checks them.
OPTIONS = re.compile(r"codegen/varka/VarkaEmitOptions?\.java$|codegen/varka/VarkaMatrix")
OPTIONS_SUITE = "VarkaMatrixSuite"
# The proof renderer and the proofs it writes are checked by one suite that is not named after
# either, so the file-name rule above never finds it. Only `VarkaProofFiles.java` and the
# top-level `*.smt2` files are named: the sibling renderers (`VarkaDecimalCastProofFile`,
# `VarkaRefinementFile`, ...), `README.md` and `spec/` are read by other suites too, and a diff of
# them still falls back to the whole plan, the safe default.
PROOF_FILES = re.compile(r"codegen/varka/VarkaProofFiles\.java$|^sql/varka/proofs/[^/]+\.smt2$")
PROOF_FILES_SUITE = "VarkaProofFilesSuite"
# Other suites call `VarkaProofFiles`'s divisor lists and word laws, so a change to the renderer
# runs them with it.
PROOF_FILES_USERS = (
    "VarkaChronoSuite",
    "VarkaDivisorProofSuite",
    "VarkaEmitterDivisionSuite",
    "VarkaEmitterYmDivideSuite",
    "VarkaSmtTermSuite",
)
RENDERER = re.compile(r"codegen/varka/VarkaProofFiles\.java$")
# What a bin runs besides the code under test: the matrix's workflow, the actions and scripts it
# calls, the build, and main code anywhere. A diff touching any of them needs the whole matrix.
FULL = re.compile(
    r"(^|/)src/main/|^project/|^build/|(^|/)pom\.xml$|^\.github/workflows/varka-option-matrix"
    r"|^\.github/actions/"
    r"|^dev/(varka_matrix|varka_scoped_suites|varka_suite_shards|varka_sweeps|varka_ci_ledger"
    r"|varka_bin_units_test)"
)
# Paths no bin reads under a configuration: documentation, and tooling outside FULL. A suite that
# reads a markdown file (a plan, a skill) checks its text, which no configuration changes. The
# fan-out's cards, plans and ledger are read by `dev/varka_fanout.py` alone, in the docs job. A
# post's figure is a script and the drawing it writes: `VarkaMethodNamesSuite` reads two of the
# scripts for the names of methods, which no configuration changes either. The step budget, the
# never-slower list and the nanosecond forms' cost table are read by one tool each, and what
# its rule says of the table by none. No suite reads any.
NONE = re.compile(
    r"\.md$|^docs/|^dev/|^\.github/|^sql/varka/plans/m\d+/fanout/"
    r"|^sql/varka/plans/figures/(fig[^/]+\.py|svg/fig[^/]+\.svg)$"
    r"|^sql/varka/ci/(step-budget|never-slower)\.tsv$"
    r"|^sql/varka/plans/m9/results/VARKA-662/nanos_representation_costs\.tsv$"
    r"|^sql/varka/plans/m9/results/VARKA-662-rule\.txt$"
)
# Benchmark-only code and its results: the `sql/varka/bench` module and the engine's JMH sources
# and results, a benchmark class under any `src/test`, and a `benchmarks/` results file. No bin
# runs them (the matrix runs the `*Suite` classes of catalyst and core), so a diff of them alone
# needs no matrix bin, as NONE's paths, except a `src/test` class that a suite names, which that
# suite runs (`bench_users`). The bench module's own `src/main` and `pom.xml` are
# exempt from FULL: only that module reads them.
BENCH = re.compile(
    r"^sql/varka/bench/|^sql/varka/engine/(benchmarks/|src/jmh/)"
    r"|(^|/)src/test/.*[^/]Benchmark\.(scala|java)$|(^|/)benchmarks/[^/]+\.txt$"
)
# A plain-text result file, which needs no matrix bin when nothing reads it (`unread_results`).
RESULT = re.compile(r"^sql/varka/(plans/(.*/)?results/(.*/)?|spikes/(.*/)?)[^/]+\.txt$")
# A script a plan keeps beside its results. No bin runs one, unless a file names it.
SCRIPT = re.compile(r"^sql/varka/plans/(.*/)?results/(.*/)?[^/]+\.py$")
# `"sql", "varka"` and `"results" / "x"` become `sql/varka` and `results/x`.
PIECES = re.compile(r"""["']\s*[,/]\s*["']""")
# A run of path characters with a slash in it; `$x` and `{x}` stand for a part not known here.
PATHLIKE = re.compile(r"[\w.*?${}-]+(?:/[\w.*?${}-]+)+")
# `results` as a directory relative to another: quoted, after a variable or `./`, or `results/$x`.
RELATIVE = re.compile(
    r"""(?:["')}]/?|\$\{?\w+\}?/|\./)results(?=[/"'])|(?<![\w/.-])results/(?=[$*{"'])"""
)
# A test helper of Varka's in the two modules the bins run, which the suites that can reach it vouch
# for (`helper_users`), up to a number of suites past which the whole matrix is the simpler answer.
HELPER = re.compile(r"^sql/(?:catalyst|core)/src/test/(?:.*/)?Varka\w*\.(?:java|scala)$")
TEST_SOURCE = re.compile(r"^sql/(?:catalyst|core)/src/test/.*\.(?:java|scala)$")
MAX_HELPER_SUITES = 12
# A type declared at the start of a line, whatever modifiers and annotations come before it.
TOP_TYPE = re.compile(
    r"^(?:@\w+(?:\([^)\n]*\))?\s+|[a-z-]+(?:\[\w+\])?\s+)*"
    r"(?:class|interface|enum|record|trait|object)\s+(\w+)",
    re.MULTILINE,
)
# The skip list: it only marks tests a configuration may not run, so the suites its changed lines
# name, run under every configuration, vouch for it (`skip_suites`).
SKIPS = "sql/varka/matrix/skips.tsv"


def changed_paths(base, head, cwd=None):
    """The paths the diff adds or modifies, or None when `git diff` fails. Renames count as an
    add and a delete, as in pre-pr.sh."""
    got = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", "--diff-filter=AM", base, head],
        cwd=cwd,
        capture_output=True,
        text=True,
    )
    if got.returncode != 0:
        print(
            f"varka_matrix_scope: git diff {base} {head} failed, so no suite is listed:"
            f" {got.stderr.strip()}",
            file=sys.stderr,
        )
        return None
    return [p for p in got.stdout.splitlines() if p]


def suites(paths):
    """The changed suites of `paths`, each once, sorted."""
    out = set()
    for path in paths:
        m = SUITE.match(path)
        if m:
            out.add(m.group(1))
        if OPTIONS.search(path):
            out.add(OPTIONS_SUITE)
        if PROOF_FILES.search(path):
            out.add(PROOF_FILES_SUITE)
        if RENDERER.search(path):
            out.update(PROOF_FILES_USERS)
    return sorted(out)


def all_paths(base, head, cwd=None):
    """Every path the diff touches, deletions included, or None when `git diff` fails."""
    got = subprocess.run(
        ["git", "diff", "--name-only", "--no-renames", base, head],
        cwd=cwd,
        capture_output=True,
        text=True,
    )
    if got.returncode != 0:
        print(
            f"varka_matrix_scope: git diff {base} {head} failed: {got.stderr.strip()}",
            file=sys.stderr,
        )
        return None
    return [p for p in got.stdout.splitlines() if p]


def skip_suites(base, head, cwd=None):
    """The suites named by the added and removed lines of the skip list, each once, sorted. A
    failed diff names none."""
    got = subprocess.run(
        ["git", "diff", "-U0", "--no-renames", base, head, "--", SKIPS],
        cwd=cwd,
        capture_output=True,
        text=True,
    )
    out = set()
    for line in got.stdout.splitlines() if got.returncode == 0 else []:
        if line[:1] not in ("+", "-") or line[:3] in ("+++", "---") or line[1:2] == "#":
            continue
        fields = line[1:].split("\t")
        if len(fields) > 1 and fields[1].strip():
            out.add(fields[1].strip())
    return sorted(out)


# A benchmark's committed results name its class and run nothing.
RESULTS_OUT = ":(exclude,glob)**/benchmarks/*.txt"


def sources_with(head, args, cwd=None):
    """The files of `head` that `git grep` finds with `args`, without the documents, plans and
    benchmark results no test runs; None when it fails or finds a file that is no test source of
    the two modules."""
    got = subprocess.run(
        ["git", "grep", "-l", *args, head, "--", ".", ":!*.md", ":!sql/varka/plans", RESULTS_OUT],
        cwd=cwd,
        capture_output=True,
        text=True,
    )
    files = {line.split(":", 1)[-1] for line in got.stdout.splitlines()}
    return files if got.returncode in (0, 1) and all(map(TEST_SOURCE.match, files)) else None


def users_of(head, file, cwd=None):
    """The test sources that use a test source: for a suite those that extend it or call its
    members, and for any other file those that name it or a type it declares at the top level. None
    when that cannot be told: it cannot be read, may be used unnamed (a package object), or is
    named outside the tests."""
    suite = SUITE.match(file)
    if suite:
        name = suite.group(1)
        if not re.fullmatch(r"\w+", name):
            return None
        # `XSuite.member`, but not the file names `XSuite.java` and `XSuite.scala`.
        member = rf"\b{name}\.([A-Za-ik-rt-z_]|j[^a]|s[^c])"
        return sources_with(head, ["-E", "-e", rf"\b(extends|with)\s+{name}\b|{member}"], cwd)
    got = subprocess.run(["git", "show", f"{head}:{file}"], cwd=cwd, capture_output=True)
    text = got.stdout.decode("utf-8", "replace")
    if got.returncode != 0 or re.search(r"\bpackage\s+object\b", text):
        return None
    names = {file.rsplit("/", 1)[-1].rsplit(".", 1)[0], *TOP_TYPE.findall(text)}
    return sources_with(head, ["-w", "-F"] + [a for n in sorted(names) for a in ("-e", n)], cwd)


def helper_users(head, paths, cwd=None):
    """The suites a changed test helper can reach: {path: [suites]}, with no suite for a helper that
    nothing uses. A helper is a `Varka*` source under catalyst's or core's `src/test` that is no
    suite, benchmark, proof renderer or class of the matrix. Its users are followed by name,
    through other helpers and benchmarks, to the suites and those that use a suite. A helper is
    left out, and so needs the whole matrix, when `head` does not hold it, when `users_of` cannot
    tell a user, and past MAX_HELPER_SUITES suites. A name put together at run time is not seen."""
    out = {}
    others = (SUITE, BENCH, OPTIONS, PROOF_FILES, FULL)
    for path in paths:
        if not HELPER.match(path) or any(rule.search(path) for rule in others):
            continue
        found, seen, todo = set(), {path}, [path]
        while todo and len(found) <= MAX_HELPER_SUITES:
            file = todo.pop()
            users = users_of(head, file, cwd)
            if users is None:
                break
            if SUITE.match(file):
                found.add(SUITE.match(file).group(1))
            todo += users - seen
            seen |= users
        else:
            if len(found) <= MAX_HELPER_SUITES:
                out[path] = sorted(found)
    return out


def bench_users(base_ref, head, paths, cwd=None):
    """The suites that name a changed benchmark class under `src/test`: {path: [suites]}, for the
    paths a suite uses only. A suite may call a benchmark class's kernels (`checkAll`), so a
    change to the class needs that suite's bins. A failed `git grep` that is not a plain
    no-match names every path as used by an unknown suite (`[""]`): the safe side. A test helper
    that suites can reach is given with them too (`helper_users`)."""
    out = {path: found for path, found in helper_users(head, paths, cwd).items() if found}
    for path in paths:
        if not BENCH.search(path) or "/src/test/" not in path:
            continue
        name = re.sub(r"\.(scala|java)$", "", path.rsplit("/", 1)[-1])
        # The name is a file's, which a pull request chooses: `-e` keeps one that starts with a
        # dash from being read as an option (`-O` runs a command), `-F` from being a pattern.
        got = subprocess.run(
            ["git", "grep", "-l", "-w", "-F", "-e", name, head, "--"]
            + ["*Suite.scala", "*Suite.java"],
            cwd=cwd,
            capture_output=True,
            text=True,
        )
        if got.returncode not in (0, 1):
            out[path] = [""]
            continue
        found = set()
        for line in got.stdout.splitlines():
            m = SUITE.match(line.split(":", 1)[-1])
            if m:
                found.add(m.group(1))
        if found:
            out[path] = sorted(found)
    return out


def names_directory(token, directory):
    """Whether the path `token` of some file names `directory` (a list of its parts): the token
    is two or more of its last parts, with nothing after them but patterns."""
    # `{@code a/results/}` leaves a brace behind; `{name}.txt` keeps its pair.
    parts = [p if "{" in p else p.rstrip("}") for p in token.strip(".").split("/")]
    # Last parts that are patterns: `**/*.txt`, `$1.txt`, `{name}.txt`, or the lone brace.
    while parts and (not parts[-1] or any(c in parts[-1] for c in "*?${")):
        parts.pop()
    while parts and (parts[0] in (".", "..", "") or "$" in parts[0] or "{" in parts[0]):
        parts.pop(0)
    if len(parts) < 2 or len(parts) > len(directory) or any("*" in p for p in parts):
        return False
    return all("$" in p or "{" in p or p == d for p, d in zip(parts, directory[-len(parts) :]))


def script_reach(script):
    """The paths a script kept among results may read without naming them, as a pattern."""
    directory, name = script.rsplit("/", 1)
    task = re.match(r"VARKA-\d+[a-z]?", name)
    if task and directory.endswith("/results"):
        return re.compile(re.escape(directory + "/" + task.group()) + r"(?![0-9a-z])")
    return re.compile(re.escape(directory + "/"))


def unread_results(head, paths, cwd=None):
    """The paths no bin reads though their names do not say so: the result files that nothing reads
    (`unread_texts`) and the test helpers that no suite can reach (`helper_users`)."""
    helpers = helper_users(head, paths, cwd)
    return unread_texts(head, paths, cwd) | {p for p, found in helpers.items() if not found}


def unread_texts(head, paths, cwd=None):
    """The result files of `paths` that nothing in the tree of `head` reads. A failed search
    names none, which leaves them all to the matrix."""
    scripts = {p for p in paths if SCRIPT.match(p)}
    results = {p for p in paths if RESULT.match(p)} | scripts
    if not results:
        return set()
    # The folder that holds a `results` directory, or the spike: `plans/m99`, `spikes/name`.
    owners = {p: re.match(r"sql/varka/((?:plans|spikes)(?:/[^/]+)?)", p).group(1) for p in results}
    needles = {"results", "spikes"} | {p.rsplit("/", 1)[1] for p in results}
    # A script may be imported, by its name without the `.py`.
    stems = {p: p.rsplit("/", 1)[1][: -len(".py")] for p in scripts}
    needles.update(stems.values())
    for owner in owners.values():
        needles.update((owner, '"%s"' % owner.rsplit("/", 1)[-1]))
    args = ["git", "grep", "-I", "-z", "-F", "-C1", "--no-line-number", "--no-column"]
    for needle in sorted(needles):
        args += ["-e", needle]
    got = subprocess.run(
        args + [head, "--", ":(top)", ":(top,exclude)*.md"],
        cwd=cwd,
        capture_output=True,
        text=True,
        errors="replace",
    )
    if got.returncode not in (0, 1):
        print(f"varka_matrix_scope: git grep {head} failed: {got.stderr.strip()}", file=sys.stderr)
        return set()
    texts = {}
    for line in got.stdout.split("\n"):
        name, nul, text = line.partition("\0")
        path = name[len(head) + 1 :]
        if nul and not RESULT.match(path) and path not in scripts:
            texts.setdefault(path, []).append(text)
    listed = subprocess.run(
        ["git", "ls-tree", "-r", "-z", "--full-tree", "--name-only", head, "--", "sql/varka/plans"],
        cwd=cwd,
        capture_output=True,
        text=True,
    )
    if listed.returncode != 0:
        return set()
    # A script among results finds the files beside and below it by itself.
    scripted = [
        script_reach(f)
        for f in listed.stdout.split("\0")
        if "/results/" in f and f.endswith((".py", ".sh")) and f not in scripts
    ]
    unread = {p for p in results if not any(r.match(p) for r in scripted)}
    for reader, lines in texts.items():
        text = PIECES.sub("/", "\n".join(lines))
        tokens = set(PATHLIKE.findall(text))
        relative = RELATIVE.search("\n".join(lines))
        for path in list(unread):
            directory, name = path.rsplit("/", 1)
            # A directory is read from `results`, or the spike, down.
            parts = directory.split("/")
            top = 4 if parts[2] == "spikes" else parts.index("results") + 1
            above = [parts[:n] for n in range(min(top, len(parts)), len(parts) + 1)]
            owner = owners[path]
            last = owner.rsplit("/", 1)[-1]
            stem = stems.get(path)
            if (
                re.search(r"(?<![\w.${}-])%s(?![\w-])" % re.escape(name), text)
                or stem
                and re.search(r"(?<![\w-])%s(?![\w-])" % re.escape(stem), text)
                or any(names_directory(t, d) for t in tokens for d in above)
                or relative
                and "results" in parts
                and (
                    reader.startswith("sql/varka/%s/" % owner)
                    or re.search(
                        r"""(?<![\w-])%s(?![\w-]|/(?!results))|["']%s["']"""
                        % (re.escape(owner), re.escape(last)),
                        text,
                    )
                )
            ):
                unread.discard(path)
    # A script of the diff that something names reads its results, as one the diff leaves alone, and
    # may import the diff's other scripts: with one of them read, all are.
    if scripts <= unread:
        return unread
    reach = [script_reach(s) for s in scripts]
    return {p for p in unread - scripts if not any(r.match(p) for r in reach)}


def kind(paths, deleted=(), used=(), unread=()):
    """The scope `paths` need: `full`, `changed` or `none`. A failed diff (`None`), an empty one,
    and any deleted path outside NONE and BENCH are `full`: the changed suites cannot vouch for
    them. A benchmark class in `used` (a suite names it, see `bench_users`) is not benchmark-only:
    its suites vouch for it, as for a suite, and a deleted one is `full`. A result file in `unread`
    (see `unread_results`) is documentation."""
    used = set(used)
    unread = set(unread)

    def bench(p):
        return BENCH.search(p) and p not in used

    if not paths or any(FULL.search(p) and not bench(p) for p in paths):
        return "full"
    rest = [p for p in paths if not (NONE.search(p) or bench(p) or p in unread)]
    if not rest:
        return "none"
    if any(
        p in deleted or not (SUITE.match(p) or PROOF_FILES.search(p) or p == SKIPS or p in used)
        for p in rest
    ):
        return "full"
    return "changed"


def apply(path, scope):
    """Applies `scope` to the plan at `path`, returns the summary line, and whether `rest` went."""
    with open(path, encoding="utf-8") as f:
        plan = json.load(f)
    if scope == "none":
        plan["first"] = []
        plan["rest"] = []
        line = "scope none: the diff changes only documentation and tooling, so no bin runs"
    elif scope != "changed":
        return "", False
    else:
        n = len(plan.get("first", []))
        if n == 0:
            return ("scope changed, no changed-suite bin: the full matrix runs", False)
        if plan.get("split"):
            # `first` is then a part of one list too long for a matrix, not the changed suites.
            return ("scope changed, no changed-suite bin (split plan): full matrix runs", False)
        plan["rest"] = []
        line = "scope changed: the %d changed-suite bin(s) run; the rest are master's" % n
    directory = os.path.dirname(os.path.abspath(path))
    fd, tmp = tempfile.mkstemp(dir=directory, prefix=".plan-", suffix=".json")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(plan, f, sort_keys=True)
        f.write("\n")
    os.replace(tmp, path)
    return (line, True)


def config_list(text):
    """The names in a configuration list, as a set. A list with a `;` or a line break in it is
    split there, since a combined configuration (`useAVX=2,wideConversionForm=MAGIC`) holds a
    comma; a list with neither is split at its commas, as row 720 wrote it."""
    parts = re.split(r"[;\n]", text) if re.search(r"[;\n]", text) else text.split(",")
    return {c.strip() for c in parts if c.strip()}


# The files the option rule reads, as repository paths: the option table, the options record
# whose enums are the choices' values, the options' classes (VARKA-721), and the two classes that
# turn the table into configurations.
_MAIN = "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
_TEST = "sql/catalyst/src/test/"
OPTION_FILE = _MAIN + "VarkaEmitOption.java"
OPTIONS_FILE = _MAIN + "VarkaEmitOptions.java"
CLASSES_FILE = "sql/varka/matrix/option-classes.tsv"
MATRIX_FILES = (
    _TEST + "java/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaMatrixRuns.java",
    _TEST + "scala/org/apache/spark/sql/catalyst/expressions/codegen/varka/VarkaMatrix.scala",
)
TABLE_START = re.compile(r"List<VarkaEmitOption>\s+TABLE\s*=\s*List\.of\(")
ENTRY = re.compile(r"new\s+(Flag|Count|Choice)\b")
CONSTANT = re.compile(r"\b(?:List<[^>]*>|int|long|String)\s+([A-Z][A-Z0-9_]*)\s*=\s*([^;]+);")
# A constant of the options record that an entry names as `VarkaEmitOptions.NAME`.
OPTIONS_CONSTANT = re.compile(
    r"\bstatic\s+final\s+(?:int|long|String)\s+([A-Z][A-Z0-9_]*)\s*=\s*([^;]+);"
)
UNRESOLVED = re.compile(r"\bVarkaEmitOptions\.[A-Z][A-Z0-9_]*\b")
# The record's defaults, `DEFAULTS = new Builder().x(value)...`, and an entry that reads one.
DEFAULTS_START = re.compile(r"\bVarkaEmitOptions\s+DEFAULTS\s*=\s*new\s+Builder\(\)")
DEFAULTS_SETTER = re.compile(r"\s*\.(\w+)\(")
DEFAULT_REF = re.compile(r"\bVarkaEmitOptions\.DEFAULTS\.(\w+)\(\)")


def strip_comments(src):
    """`src` without its line and block comments, string and character literals kept whole."""
    out, i, n = [], 0, len(src)
    while i < n:
        c = src[i]
        if c in "\"'":
            j = i + 1
            while j < n and src[j] != c:
                j += 2 if src[j] == "\\" else 1
            out.append(src[i : j + 1])
            i = j + 1
        elif src.startswith("//", i):
            j = src.find("\n", i)
            i = n if j < 0 else j
        elif src.startswith("/*", i):
            j = src.find("*/", i + 2)
            i = n if j < 0 else j + 2
            out.append(" ")
        else:
            out.append(c)
            i += 1
    return "".join(out)


def balanced(src, start, open_ch, close_ch):
    """The text between the `open_ch` at `start` and its match, or None; literals are skipped."""
    depth, i, n = 0, start, len(src)
    while i < n:
        c = src[i]
        if c in "\"'":
            i += 1
            while i < n and src[i] != c:
                i += 2 if src[i] == "\\" else 1
        elif c == open_ch:
            depth += 1
        elif c == close_ch:
            depth -= 1
            if depth == 0:
                return src[start + 1 : i]
        i += 1
    return None


def split_top(body):
    """`body` split at its commas outside any bracket or literal."""
    parts, depth, last, i, n = [], 0, 0, 0, len(body)
    while i < n:
        c = body[i]
        if c in "\"'":
            i += 1
            while i < n and body[i] != c:
                i += 2 if body[i] == "\\" else 1
        elif c in "([{":
            depth += 1
        elif c in ")]}":
            depth -= 1
        elif c == "," and depth == 0:
            parts.append(body[last:i])
            last = i + 1
        i += 1
    parts.append(body[last:])
    return [p.strip() for p in parts if p.strip()]


def expand(text, constants):
    """`text` with each constant name replaced by its value, again until nothing changes, so that
    a constant built from another one is read through. `constants` maps a name to (its value, the
    pattern that finds it). None when the passes do not settle within one more than the number
    of constants, which is a cycle: the constants cannot be read."""
    for _ in range(len(constants) + 1):
        replaced = 0
        for value, pattern in constants.values():
            text, count = pattern.subn(lambda _: value, text)
            replaced += count
        if not replaced:
            return text
    return None


def read_defaults(options_src):
    """What `DEFAULTS` sets, component -> argument text, from the options record's source; empty
    when the chain is not found, so that a reference to it stays unread."""
    m = DEFAULTS_START.search(options_src)
    out, at = {}, m.end() if m else len(options_src)
    while True:
        setter = DEFAULTS_SETTER.match(options_src, at)
        if not setter:
            return out
        argument = balanced(options_src, setter.end() - 1, "(", ")")
        if argument is None:
            return out
        out[setter.group(1)] = argument.strip()
        at = setter.end() + len(argument) + 1


def read_options(root):
    """The option table under the repository `root`: name -> (kind, signature), where the kind is
    `Flag`, `Count` or `Choice` and the signature is the entry's text, comments out, with the
    table's named constants (`SMALL_BUDGETS`) replaced by their lists and a choice's enum by its
    body: whatever fixes the values the matrix draws. None when a file is missing or the table
    does not parse, so that no change is read from a table that was not understood."""
    try:
        table_src = strip_comments(Path(root, OPTION_FILE).read_text(encoding="utf-8"))
        options_src = strip_comments(Path(root, OPTIONS_FILE).read_text(encoding="utf-8"))
    except OSError:
        return None
    m = TABLE_START.search(table_src)
    body = balanced(table_src, m.end() - 1, "(", ")") if m else None
    if body is None:
        return None
    # A name is looked up bare in the table's own file and, for the options record's constants,
    # also as `VarkaEmitOptions.NAME` (a bare name inside the record's own values).
    constants = {
        name: (value, re.compile(r"(?<![\w.])%s\b" % name))
        for name, value in CONSTANT.findall(table_src[: m.start()])
    }
    for name, value in OPTIONS_CONSTANT.findall(options_src):
        constants["VarkaEmitOptions." + name] = (
            value,
            re.compile(r"\bVarkaEmitOptions\.%s\b|(?<![\w.])%s\b" % (name, name)),
        )
    defaults = read_defaults(options_src)
    out = {}
    for entry in split_top(body):
        kind = ENTRY.match(entry)
        name = re.search(r'"([^"]+)"', entry)
        if not kind or not name or name.group(1) in out:
            return None
        text = expand(
            DEFAULT_REF.sub(lambda m: defaults.get(m.group(1), m.group(0)), entry), constants
        )
        # A reference to a constant the record does not define in a form read here.
        if text is None or UNRESOLVED.search(text):
            return None
        if kind.group(1) == "Choice":
            enum = re.search(r",\s*(?:\w+\.)*(\w+)\.class\b", entry)
            at = enum and re.search(r"\benum\s+%s\s*\{" % enum.group(1), options_src)
            enum_body = balanced(options_src, at.end() - 1, "{", "}") if at else None
            if enum_body is None:
                return None
            text += " enum " + enum_body
        out[name.group(1)] = (kind.group(1), " ".join(text.split()))
    return out or None


def table_rest(root):
    """The option table's file with the table, the named constants the table's entries are read
    through, the imports and the comments taken out, which no
    option's entry covers; None when it cannot be read."""
    try:
        src = strip_comments(Path(root, OPTION_FILE).read_text(encoding="utf-8"))
    except OSError:
        return None
    m = TABLE_START.search(src)
    body = balanced(src, m.end() - 1, "(", ")") if m else None
    if body is None:
        return None
    src = CONSTANT.sub("", src[: m.end()]) + src[m.end() + len(body) :]
    return " ".join(re.sub(r"^\s*import\s.*$", "", src, flags=re.M).split())


def read_classes(root):
    """`option-classes.tsv`'s option -> (scope, family, nodes), or None when it cannot be read."""
    try:
        lines = Path(root, CLASSES_FILE).read_text(encoding="utf-8").splitlines()
    except OSError:
        return None
    rows = [line.split("\t") for line in lines if line and not line.startswith("#")]
    return {r[0]: tuple(r[1:4]) for r in rows if len(r) >= 4} or None


def matrix_files(root):
    """The `VarkaMatrix*` sources under `root`: repository path -> bytes. The paths are those
    the OPTIONS rule matches, in any module, and the build's outputs are not sources."""
    out = {}
    for path in sorted(Path(root, "sql").rglob("codegen/varka/VarkaMatrix*")):
        rel = path.relative_to(root).as_posix()
        if path.is_file() and re.search(r"/src/.*\.(java|scala)$", rel):
            out[rel] = path.read_bytes()
    return out


def option_additions(base_root, head_root, configurations):
    """What the option table adds to the core list (VARKA-792): ({option: (why, [configuration])},
    None), or (None, why) when every configuration must run. An option the base lacks, or whose
    entry or enum changed, brings the configurations in `configurations` (the Build's list) that
    set it, in any piece of their name; an option only the base has brings none. The whole matrix
    runs when either side's table or classes cannot be read, when an option's kind (flag, count,
    choice) or its class in `option-classes.tsv` changes, or when the classes that turn the table
    into configurations changed."""
    base, head = read_options(base_root), read_options(head_root)
    if base is None or head is None:
        side = "base" if base is None else "head"
        return None, "the option table cannot be read at the " + side
    if table_rest(base_root) != table_rest(head_root):
        return None, "VarkaEmitOption.java changed outside its table"
    base_classes, head_classes = read_classes(base_root), read_classes(head_root)
    if base_classes is None or head_classes is None:
        return None, "option-classes.tsv cannot be read at the %s" % (
            "base" if base_classes is None else "head"
        )
    # Every `VarkaMatrix*` file of the test sources: the two classes that build the
    # configurations and the harness every suite runs through under each of them (skip lists,
    # stale-entry failures, the reach record). OPTIONS names them all, so a file the base lacks,
    # or one that differs, plans everything; none at the head means the tree is not understood.
    before, after = matrix_files(base_root), matrix_files(head_root)
    if not after:
        return None, "no VarkaMatrix file can be read at the head"
    for path in sorted(before.keys() | after.keys()):
        if before.get(path) != after.get(path):
            return None, "%s changed, and it makes the configurations" % os.path.basename(path)
    added = {}
    for name, (kind, signature) in head.items():
        if name not in base:
            added[name] = "new"
        elif base[name][0] != kind or base_classes.get(name) != head_classes.get(name):
            return None, "the class of option %s changed" % name
        elif base[name][1] != signature:
            added[name] = "values changed"
    keyed = [(c, {p.split("=", 1)[0] for p in c.split(",")}) for c in configurations]
    return {
        name: (why, [c for c, keys in keyed if name in keys]) for name, why in added.items()
    }, None


def select_configs(core_file, matrix, pr_run, configs, changed=(), tables=None, log=None):
    """The configuration list a run plans, as `config_list` names it: `configs` as given, else
    the core list when `matrix` is `core`, or `auto` on a pull request's run, else none (every
    configuration). An `auto` run whose diff changes the option table (`changed` names the
    matrix suite) plans the core list and the configurations of the options the diff adds or
    changes (`option_additions`; `tables` is (base root, head root, configurations file)), and
    every configuration when `tables` is missing or the additions cannot be told. `log` gets one
    line naming which options added which configurations. Returns the names and the note, or
    None for no note."""
    if config_list(configs):
        return sorted(config_list(configs)), None
    if matrix == "full" or (matrix != "core" and not pr_run):
        return [], None
    extra = {}
    if matrix == "auto" and OPTIONS_SUITE in changed:
        why = "the diff changes the option table and no base table was given"
        if tables:
            try:
                names = Path(tables[2]).read_text(encoding="utf-8").split("\n")
            except OSError as err:
                extra, why = None, "the configurations cannot be read (%s)" % err.strerror
            else:
                listed = [n.strip() for n in names if n.strip()]
                extra, why = option_additions(tables[0], tables[1], listed)
        if extra is None or not tables:
            return [], "%s, so every configuration runs" % why
    try:
        with open(core_file, encoding="utf-8") as f:
            names = [line.split("#", 1)[0].strip() for line in f if line.split("#", 1)[0].strip()]
    except OSError as err:
        names, why = [], "cannot be read (%s)" % err.strerror
    else:
        why = "names no configuration"
    if not names:
        return [], "the core list %s %s, so every configuration runs" % (core_file, why)
    if extra and log:
        for option, (reason, got) in sorted(extra.items()):
            log("option %s (%s) adds %s" % (option, reason, "; ".join(got) or "no configuration"))
    elif tables and OPTIONS_SUITE in changed and matrix == "auto" and log:
        log("the option table's entries are unchanged: the core list only")
    for _, (_, got) in sorted(extra.items()):
        names += [c for c in got if c not in names]
    return names, None


def filter_configs(path, names):
    """Keeps each bin's units of the configurations in `names`; returns the line and whether the
    plan changed. An empty `names` leaves the plan alone, and so does one that would empty it."""
    if not names:
        return "", False
    with open(path, encoding="utf-8") as f:
        plan = json.load(f)
    kept, dropped = 0, 0
    for key in ("first", "rest"):
        bins = []
        for b in plan.get(key, []):
            lines = [u for u in b.get("units", "").split("\n") if u]
            keep = [u for u in lines if u.split("|", 1)[0] in names]
            dropped += len(lines) - len(keep)
            if keep:
                b = dict(b)
                b["units"] = "\n".join(keep)
                bins.append(b)
        kept += len(bins)
        plan[key] = bins
    if kept == 0:
        return (
            "configs: none of %s has a bin; the whole plan runs" % ",".join(sorted(names)),
            False,
        )
    directory = os.path.dirname(os.path.abspath(path))
    fd, tmp = tempfile.mkstemp(dir=directory, prefix=".plan-", suffix=".json")
    with os.fdopen(fd, "w", encoding="utf-8") as f:
        json.dump(plan, f, sort_keys=True)
        f.write("\n")
    os.replace(tmp, path)
    return (
        "configs: the %d bin(s) of %s run; %d unit(s) of other configurations dropped"
        % (kept, ",".join(sorted(names)), dropped),
        True,
    )


class SelectSelfTest(unittest.TestCase):
    """The `--select` mode: which configurations a run plans (VARKA-780)."""

    def select(self, matrix, pr_run, configs="", core="defaults # the report's base\ncse=false\n"):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "core.txt")
            if core is not None:
                Path(path).write_text(core, encoding="utf-8")
            return select_configs(path, matrix, pr_run, configs)

    def test_a_pull_requests_auto_run_plans_the_core_list_and_master_the_full_matrix(self):
        self.assertEqual(self.select("auto", True), (["defaults", "cse=false"], None))
        self.assertEqual(self.select("auto", False), ([], None))

    def test_full_and_core_are_asked_for_whatever_the_run_tests(self):
        self.assertEqual(self.select("full", True), ([], None))
        self.assertEqual(self.select("core", False), (["defaults", "cse=false"], None))

    def test_an_explicit_list_wins_over_the_core(self):
        names, _ = self.select("auto", True, "defaults;useAVX=2,wideConversionForm=MAGIC")
        self.assertEqual(names, ["defaults", "useAVX=2,wideConversionForm=MAGIC"])

    def test_a_diff_that_changes_the_option_table_plans_every_configuration(self):
        with tempfile.TemporaryDirectory() as d:
            core = os.path.join(d, "core.tsv")
            Path(core).write_text("cse=false\n", encoding="utf-8")
            args = [core, "auto", True, ""]
            self.assertEqual(select_configs(*args, [OPTIONS_SUITE])[0], [])
            self.assertEqual(select_configs(*args, ["OtherSuite"])[0], ["cse=false"])
            self.assertEqual(
                select_configs(core, "core", True, "", [OPTIONS_SUITE])[0], ["cse=false"]
            )

    def test_a_core_list_that_is_missing_or_empty_plans_everything_and_says_so(self):
        for core in (None, "# nothing\n\n"):
            names, warning = self.select("auto", True, core=core)
            self.assertEqual(names, [])
            self.assertIn("so every configuration runs", warning)


class OptionTableSelfTest(unittest.TestCase):
    """The `--select` rule on a changed option table (VARKA-792), on scratch repositories."""

    CORE = "defaults\ncse=false\n"
    LISTING = [
        "cse=false",
        "budget=8",
        "budget=24",
        "form=B",
        "cse=false,form=C",
        "newFlag=true",
        "newFlag=false",
    ]

    def tree(
        self, root, flags=("cse",), counts=(("budget", "SMALL"),), form="A, B", cls=None, on=None
    ):
        """A repository holding a table of the flags, the counts and one choice, and the files
        around it; `cls` overrides an option's class line. With `on`, the first flag takes its
        default from the record's `DEFAULTS`, which sets it to `on`."""
        entries = [
            'new Flag("%s", Reason.REFERENCE, true, O::%s, B::%s, POSITIONAL)' % (n, n, n)
            for n in flags
        ]
        if on:
            entries[0] = entries[0].replace(", true,", ", VarkaEmitOptions.DEFAULTS.cse(),")
        defaults = "VarkaEmitOptions DEFAULTS = new Builder().n(f(1)).cse(%s).build(); " % on
        entries += [
            'new Count("%s", Reason.KNOB, 1, O::%s, B::%s, POSITIONAL, %s, List.of(1))'
            % (n, n, n, values)
            for n, values in counts
        ]
        entries.append('new Choice<>("form", Reason.MACHINE, Form.class, Form.A, O::form, B::form)')
        files = {
            OPTION_FILE: 'interface X {\n  // a comment, new Flag("no")\n  List<Integer> SMALL ='
            " List.of(8, 24);\n  List<Integer> AUDIT = List.of(SMALL.get(0), 64);\n"
            "  List<VarkaEmitOption> TABLE = List.of(\n      %s);\n}\n" % ",\n      ".join(entries),
            OPTIONS_FILE: "class O { %spublic static final int UNKNOWN = -1;"
            " public enum Form { %s } }\n" % (defaults if on else "", form),
            CLASSES_FILE: "# header\n"
            + "".join(
                "%s\t%s\t-\t-\tr\tf\treason\n" % (n, (cls or {}).get(n, "global"))
                for n in [*flags, *(c for c, _ in counts), "form"]
            ),
            MATRIX_FILES[0]: "runs\n",
            MATRIX_FILES[1]: "matrix\n",
            MATRIX_FILES[1].replace("VarkaMatrix.scala", "VarkaMatrixTests.scala"): "tests\n",
        }
        for path, text in files.items():
            target = Path(root, path)
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(text, encoding="utf-8")

    def select(self, base, head, listing=None, mutate=None):
        """The names and note of an `auto` run on a pull request that changed the table, and the
        lines it logged. `base` and `head` are `tree` arguments; `mutate(base_root)` then edits
        the base."""
        with tempfile.TemporaryDirectory() as d:
            core = os.path.join(d, "core.tsv")
            Path(core).write_text(self.CORE, encoding="utf-8")
            listed = os.path.join(d, "configurations")
            Path(listed).write_text("\n".join(listing or self.LISTING) + "\n", encoding="utf-8")
            for side, kwargs in (("base", base), ("head", head)):
                self.tree(os.path.join(d, side), **kwargs)
            if mutate:
                mutate(os.path.join(d, "base"))
            logged = []
            tables = (os.path.join(d, "base"), os.path.join(d, "head"), listed)
            names, note = select_configs(
                core, "auto", True, "", [OPTIONS_SUITE], tables, logged.append
            )
            return names, note, logged

    def test_a_new_option_adds_the_configurations_that_set_it(self):
        names, note, logged = self.select({}, {"flags": ("cse", "newFlag")})
        self.assertEqual(names, ["defaults", "cse=false", "newFlag=true", "newFlag=false"])
        self.assertIsNone(note)
        self.assertEqual(logged, ["option newFlag (new) adds newFlag=true; newFlag=false"])

    def test_a_new_option_no_configuration_sets_adds_none_and_says_so(self):
        names, note, logged = self.select({}, {"flags": ("cse", "unlisted")})
        self.assertEqual(names, ["defaults", "cse=false"])
        self.assertIsNone(note)
        self.assertEqual(logged, ["option unlisted (new) adds no configuration"])

    def test_a_changed_value_list_adds_its_own_configurations_only(self):
        head = {"counts": (("budget", "List.of(8, 24, 32)"),)}
        names, note, logged = self.select({}, head)
        self.assertEqual(names, ["defaults", "cse=false", "budget=8", "budget=24"])
        self.assertEqual(logged, ["option budget (values changed) adds budget=8; budget=24"])

    def test_a_default_read_from_the_records_defaults_is_the_literal_it_sets(self):
        names, note, logged = self.select({}, {"on": "true"})
        self.assertEqual((names, note), (["defaults", "cse=false"], None))
        self.assertEqual(logged, ["the option table's entries are unchanged: the core list only"])

    def test_a_flipped_default_of_the_records_defaults_is_a_changed_value(self):
        _, note, logged = self.select({"on": "true"}, {"on": "false"})
        self.assertIsNone(note)
        self.assertEqual(logged, ["option cse (values changed) adds cse=false; cse=false,form=C"])

    def test_a_named_constant_and_an_enum_count_as_value_lists(self):
        head = {"form": "A, B, C"}
        names, _, logged = self.select({}, head)
        self.assertEqual(names, ["defaults", "cse=false", "form=B", "cse=false,form=C"])
        self.assertEqual(len(logged), 1)

        # SMALL's own definition changes, not the entry's text.
        def edit(root):
            path = Path(root, OPTION_FILE)
            path.write_text(path.read_text().replace("8, 24", "8, 16"), encoding="utf-8")

        names, _, _ = self.select({}, {}, mutate=edit)
        self.assertEqual(names, ["defaults", "cse=false", "budget=8", "budget=24"])

    def test_a_removed_option_adds_nothing(self):
        names, note, logged = self.select({"flags": ("cse", "gone")}, {})
        self.assertEqual(names, ["defaults", "cse=false"])
        self.assertIsNone(note)
        self.assertEqual(logged, ["the option table's entries are unchanged: the core list only"])

    def test_an_unchanged_table_plans_the_core_list_only(self):
        names, note, _ = self.select({}, {})
        self.assertEqual((names, note), (["defaults", "cse=false"], None))

    def test_a_base_that_cannot_be_read_plans_every_configuration_and_says_so(self):
        def lose(root):
            os.remove(os.path.join(root, OPTION_FILE))

        names, note, _ = self.select({}, {"flags": ("cse", "newFlag")}, mutate=lose)
        self.assertEqual(names, [])
        self.assertIn("option table cannot be read at the base, so every configuration runs", note)

        def garble(root):
            Path(root, OPTION_FILE).write_text("no table here\n", encoding="utf-8")

        self.assertEqual(self.select({}, {}, mutate=garble)[0], [])

        def lose_classes(root):
            os.remove(os.path.join(root, CLASSES_FILE))

        self.assertIn("option-classes.tsv", self.select({}, {}, mutate=lose_classes)[1])

    def test_a_changed_class_or_kind_plans_every_configuration(self):
        names, note, _ = self.select({}, {"cls": {"cse": "local"}})
        self.assertEqual(names, [])
        self.assertIn("the class of option cse changed", note)
        # cse turns from a flag into a count: its kind.
        names, note, _ = self.select({}, {"flags": (), "counts": (("cse", "SMALL"),)})
        self.assertEqual(names, [])
        self.assertIn("the class of option cse changed", note)

    def test_a_changed_matrix_class_plans_every_configuration(self):
        def edit(root):
            Path(root, MATRIX_FILES[0]).write_text("older runs\n", encoding="utf-8")

        names, note, _ = self.select({}, {}, mutate=edit)
        self.assertEqual(names, [])
        self.assertIn("VarkaMatrixRuns.java changed", note)

    def test_code_outside_the_table_in_the_option_file_plans_every_configuration(self):
        def edit(root):
            path = Path(root, OPTION_FILE)
            path.write_text(path.read_text().replace("interface X {", "interface X { int Y;"))

        names, note, _ = self.select({}, {}, mutate=edit)
        self.assertEqual(names, [])
        self.assertIn("changed outside its table", note)

    def test_a_changed_value_outside_the_enum_bodies_adds_the_entries_that_read_it(self):
        # useAVX's values come from `VarkaEmitOptions.USE_AVX_UNKNOWN`: the entry's text stays.
        counts = (("avx", "List.of(VarkaEmitOptions.UNKNOWN, 0)"),)

        def edit(root):
            path = Path(root, OPTIONS_FILE)
            path.write_text(path.read_text().replace("UNKNOWN = -1", "UNKNOWN = -2"))

        names, note, logged = self.select(
            {"counts": counts}, {"counts": counts}, ["avx=-1", "avx=0", "cse=false"], edit
        )
        self.assertEqual((names, note), (["defaults", "cse=false", "avx=-1", "avx=0"], None))
        self.assertEqual(logged, ["option avx (values changed) adds avx=-1; avx=0"])

    def test_a_constant_of_the_options_file_the_table_cannot_read_plans_everything(self):
        counts = (("avx", "List.of(VarkaEmitOptions.MISSING, 0)"),)
        names, note, _ = self.select({"counts": counts}, {"counts": counts})
        self.assertEqual(names, [])
        self.assertIn("option table cannot be read", note)

    def test_a_changed_matrix_harness_file_plans_every_configuration(self):
        # Not one of the two classes that build the configurations: the harness every suite runs
        # through under each of them.
        tests = MATRIX_FILES[1].replace("VarkaMatrix.scala", "VarkaMatrixTests.scala")

        def edit(root):
            Path(root, tests).write_text("older tests\n", encoding="utf-8")

        names, note, _ = self.select({}, {}, mutate=edit)
        self.assertEqual(names, [])
        self.assertIn("VarkaMatrixTests.scala changed", note)

        def lose(root):
            os.remove(os.path.join(root, tests))

        # A file the base lacks (it is new) is a change too.
        self.assertEqual(self.select({}, {}, mutate=lose)[0], [])

    def test_a_constant_built_from_another_constant_reads_the_inner_one(self):
        counts = (("budget", "AUDIT"),)

        def edit(root):
            path = Path(root, OPTION_FILE)
            path.write_text(path.read_text().replace("8, 24", "8, 16"), encoding="utf-8")

        names, _, _ = self.select({"counts": counts}, {"counts": counts}, mutate=edit)
        self.assertEqual(names, ["defaults", "cse=false", "budget=8", "budget=24"])

    def test_constants_that_refer_to_each_other_plan_every_configuration(self):
        def edit(root):
            path = Path(root, OPTION_FILE)
            text = (
                path.read_text()
                .replace("List.of(8, 24)", "AUDIT")
                .replace("List.of(SMALL.get(0), 64)", "SMALL")
            )
            path.write_text(text, encoding="utf-8")

        names, note, _ = self.select({}, {}, mutate=edit)
        self.assertEqual(names, [])
        self.assertIn("option table cannot be read at the base", note)

    def test_a_missing_configurations_file_plans_every_configuration_and_says_so(self):
        with tempfile.TemporaryDirectory() as d:
            core = os.path.join(d, "core.tsv")
            Path(core).write_text(self.CORE, encoding="utf-8")
            for side in ("base", "head"):
                self.tree(os.path.join(d, side))
            tables = (os.path.join(d, "base"), os.path.join(d, "head"), os.path.join(d, "none"))
            names, note = select_configs(core, "auto", True, "", [OPTIONS_SUITE], tables)
        self.assertEqual(names, [])
        self.assertIn("configurations cannot be read", note)

    def test_a_run_without_the_base_tree_plans_every_configuration_as_before(self):
        with tempfile.TemporaryDirectory() as d:
            core = os.path.join(d, "core.tsv")
            Path(core).write_text(self.CORE, encoding="utf-8")
            names, note = select_configs(core, "auto", True, "", [OPTIONS_SUITE])
        self.assertEqual(names, [])
        self.assertIn("so every configuration runs", note)

    def test_the_head_option_table_parses_whole(self):
        # The repository's own table, so a change to its layout fails here and not in CI.
        root = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")
        table = read_options(root)
        self.assertIsNotNone(table)
        self.assertEqual(set(table), set(read_classes(root)))


class ConfigsSelfTest(unittest.TestCase):
    """The `--configs` mode, on a scratch plan, as the plan step calls it."""

    def plan_of(self, names):
        with tempfile.TemporaryDirectory() as d:
            plan = os.path.join(d, "plan.json")
            bins = {
                "first": [
                    {"bin": "b000", "units": "cse=false|catalyst|ASuite\ndefaults|catalyst|BSuite"}
                ],
                "rest": [{"bin": "b001", "units": "useAVX=3|sql|CSuite"}],
            }
            with open(plan, "w", encoding="utf-8") as f:
                json.dump(bins, f)
            line, changed = filter_configs(plan, names)
            with open(plan, encoding="utf-8") as f:
                after = json.load(f)
        return line, changed, after

    def test_a_named_configuration_keeps_its_units_and_drops_the_rest(self):
        line, changed, after = self.plan_of({"cse=false"})
        self.assertTrue(changed)
        self.assertEqual(after["first"][0]["units"], "cse=false|catalyst|ASuite")
        self.assertEqual(after["rest"], [])
        self.assertIn("2 unit(s) of other configurations dropped", line)

    def test_a_combined_configuration_is_one_name_in_a_semicolon_list(self):
        self.assertEqual(
            config_list("defaults;useAVX=2,wideConversionForm=MAGIC\ncse=false"),
            {"defaults", "useAVX=2,wideConversionForm=MAGIC", "cse=false"},
        )
        self.assertEqual(config_list("defaults, cse=false,"), {"defaults", "cse=false"})
        self.assertEqual(config_list(""), set())

    def test_no_configuration_named_leaves_the_plan_alone(self):
        line, changed, after = self.plan_of(set())
        self.assertFalse(changed)
        self.assertEqual(line, "")
        self.assertEqual(len(after["rest"]), 1)

    def test_a_filter_that_would_empty_the_plan_keeps_it(self):
        line, changed, after = self.plan_of({"lanesOverride=4"})
        self.assertFalse(changed)
        self.assertIn("none of lanesOverride=4 has a bin", line)
        self.assertEqual(len(after["first"]), 1)
        self.assertEqual(len(after["rest"]), 1)


class SuitesSelfTest(unittest.TestCase):
    """The `--suites` mode, on a scratch repository, as the workflow calls it."""

    def git(self, *args):
        subprocess.run(["git", *args], cwd=self.repo, check=True, capture_output=True)

    def commit(self, files):
        for path, text in files.items():
            p = Path(self.repo, path)
            if text is None:
                p.unlink()
                continue
            p.parent.mkdir(parents=True, exist_ok=True)
            p.write_text(text, encoding="utf-8")
        self.git("add", "-A")
        self.git("-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "c")
        return subprocess.run(
            ["git", "rev-parse", "HEAD"], cwd=self.repo, check=True, capture_output=True, text=True
        ).stdout.strip()

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = self.tmp.name
        self.git("init", "-q")
        self.cat = "sql/catalyst/src/test/scala/org/x/codegen/varka/"
        self.core = "sql/core/src/test/java/org/x/"
        self.main = "sql/catalyst/src/main/java/org/x/codegen/varka/"
        self.base = self.commit(
            {
                self.cat + "OldSuite.scala": "a",
                self.cat + "GoneSuite.scala": "a",
                self.cat + "VarkaMatrixSuite.scala": "a",
                self.main + "VarkaEmitOption.java": "a",
                "README.md": "a",
            }
        )

    def tearDown(self):
        self.tmp.cleanup()

    def scope(self, head):
        paths = changed_paths(self.base, head, cwd=self.repo)
        return None if paths is None else suites(paths)

    def test_a_planted_diff_lists_its_added_and_changed_suites_once(self):
        head = self.commit(
            {
                self.cat + "OldSuite.scala": "b",
                self.cat + "GoneSuite.scala": None,
                self.core + "NewSuite.java": "a",
                # A second suite of the same name in the other module is still one suite.
                "sql/core/src/test/scala/org/y/OldSuite.scala": "a",
                self.cat + "VarkaHelper.scala": "a",
                "sql/core/src/main/scala/org/x/MainSuite.scala": "a",
                "core/src/test/scala/org/x/SparkSuite.scala": "a",
                "README.md": "b",
            }
        )
        self.assertEqual(self.scope(head), ["NewSuite", "OldSuite"])

    def test_an_option_change_adds_the_matrix_suite_once(self):
        head = self.commit(
            {self.main + "VarkaEmitOption.java": "b", self.cat + "VarkaMatrixSuite.scala": "b"}
        )
        self.assertEqual(self.scope(head), [OPTIONS_SUITE])
        later = self.commit({self.cat + "VarkaMatrixRunsHelper.java": "a"})
        self.assertEqual(self.scope(later), [OPTIONS_SUITE])

    def test_a_skip_list_change_names_the_suites_of_its_changed_lines(self):
        row = "cse=false\t%s\tsome test\tfails\treason\n"
        first = self.commit({SKIPS: "# note\n" + row % "ASuite" + row % "BSuite"})
        head = self.commit({SKIPS: "# note changed\n" + row % "ASuite" + row % "CSuite"})
        self.assertEqual(skip_suites(first, head, cwd=self.repo), ["BSuite", "CSuite"])
        out = subprocess.run(
            [sys.executable, str(Path(__file__).resolve()), first, head, "--suites"],
            cwd=self.repo,
            capture_output=True,
            text=True,
        ).stdout
        self.assertEqual(out.split(), ["BSuite", "CSuite"])
        self.assertEqual(skip_suites(head, "no-such-rev", cwd=self.repo), [])

    def test_a_file_name_is_a_fixed_string_to_git_grep(self):
        odd = self.cat + "-OtouchBenchmark.java"
        dotted = self.cat + "A.Benchmark.java"
        files = {odd: "a", dotted: "a", self.cat + "OddSuite.java": "-OtouchBenchmark AxBenchmark"}
        base = self.commit(files)
        head = self.commit({odd: "b", dotted: "b"})
        used = bench_users(base, head, changed_paths(base, head, cwd=self.repo), cwd=self.repo)
        self.assertEqual(used, {odd: ["OddSuite"]})

    def scope_of(self, base, head):
        paths = changed_paths(base, head, cwd=self.repo)
        used = bench_users(base, head, paths, cwd=self.repo)
        unread = unread_results(head, paths, cwd=self.repo)
        return kind(paths, used=used, unread=unread), sorted(sum(used.values(), []))

    def test_a_helper_runs_the_suites_that_can_reach_it(self):
        walk, inner = self.cat + "VarkaWalk.java", self.cat + "VarkaInner.java"
        base = self.commit(
            {
                walk: "final class VarkaWalk {}\n@A(1) record Step(int a) {}",
                inner: "public final class VarkaInner { Step s; }",
                self.cat + "FirstSuite.java": "VarkaWalk.go();",
                self.cat + "BaseSuite.scala": "abstract class BaseSuite { VarkaInner.go() }",
                self.core + "ChildSuite.scala": "class ChildSuite extends BaseSuite",
                self.cat + "NotSuite.java": "// VarkaWalker, BaseSuite and BaseSuite.scala",
                self.cat + "CallerSuite.java": "FirstSuite.sample();",
                self.cat + "VarkaPairBenchmark.java": "VarkaInner.go();",
                self.cat + "BenchSuite.java": "VarkaPairBenchmark.checkAll();",
                "sql/varka/plans/m9/VARKA-1.md": "VarkaWalk",
                "sql/core/benchmarks/VarkaPairBenchmark-jdk25-results.txt": "VarkaPairBenchmark",
            }
        )
        head = self.commit({walk: "final class VarkaWalk { int b; }\nrecord Step(int a) {}"})
        self.assertEqual(
            self.scope_of(base, head),
            ("changed", ["BaseSuite", "BenchSuite", "CallerSuite", "ChildSuite", "FirstSuite"]),
        )

    def test_a_helper_that_nothing_uses_needs_no_bin(self):
        base = self.commit({self.cat + "ASuite.java": "a"})
        head = self.commit({self.cat + "VarkaLone.java": "class VarkaLone {}"})
        self.assertEqual(self.scope_of(base, head), ("none", []))

    def test_a_helper_whose_reach_is_not_known_needs_the_whole_matrix(self):
        helper = self.cat + "VarkaShared.scala"
        many = {self.cat + f"S{i}Suite.java": "VarkaShared" for i in range(MAX_HELPER_SUITES + 1)}
        for number, extra in enumerate(
            (
                many,
                {"project/SparkBuild.scala": "VarkaShared"},
                {"sql/catalyst/src/test/resources/META-INF/services/x": "org.a.VarkaShared"},
                {"sql/hive/src/test/java/HiveSuite.java": "VarkaShared"},
                {self.cat + "VarkaMid.java": "VarkaShared", "dev/a.sh": "run VarkaMid"},
                {helper: "package object VarkaShared { }"},
            )
        ):
            head = self.commit({helper: f"object VarkaShared {{ {number} }}", **extra})
            got = helper_users(head, [helper], cwd=self.repo)
            self.assertEqual(got, {}, number)
            self.assertEqual(kind([helper], used=got), "full", number)
            self.commit(dict.fromkeys(extra, "nothing"))
        self.assertEqual(helper_users("no-such-rev", [helper], cwd=self.repo), {})
        gone = self.cat + "VarkaGone.java"
        self.assertEqual(helper_users("HEAD", [gone], cwd=self.repo), {})
        self.assertEqual(kind([gone], deleted=[gone]), "full")

    def test_a_benchmark_class_adds_the_suites_that_name_it(self):
        bench = self.cat + "PairBenchmark.java"
        base = self.commit(
            {
                bench: "a",
                self.cat + "PairSuite.java": "PairBenchmark.checkAll();",
                self.core + "OtherSuite.java": "see PairBenchmarkNot only",
                self.cat + "LoneBenchmark.java": "a",
            }
        )
        head = self.commit({bench: "b", self.cat + "LoneBenchmark.java": "b"})
        paths = changed_paths(base, head, cwd=self.repo)
        used = bench_users(base, head, paths, cwd=self.repo)
        self.assertEqual(used, {bench: ["PairSuite"]})
        self.assertEqual(kind(paths, used=used), "changed")
        out = subprocess.run(
            [sys.executable, str(Path(__file__).resolve()), base, head, "--suites"],
            cwd=self.repo,
            capture_output=True,
            text=True,
        ).stdout
        self.assertEqual(out.split(), ["PairSuite"])
        kinds = subprocess.run(
            [sys.executable, str(Path(__file__).resolve()), base, head, "--kind"],
            cwd=self.repo,
            capture_output=True,
            text=True,
        ).stdout
        self.assertEqual(kinds.split(), ["changed"])
        lone = changed_paths(
            head, self.commit({self.cat + "LoneBenchmark.java": "c"}), cwd=self.repo
        )
        self.assertEqual(kind(lone, used=bench_users(base, "HEAD", lone, cwd=self.repo)), "none")

    def test_a_proof_change_adds_the_proof_files_suite_once(self):
        head = self.commit(
            {"sql/varka/proofs/decimal_scale.smt2": "a", "sql/varka/proofs/casts.smt2": "a"}
        )
        self.assertEqual(self.scope(head), [PROOF_FILES_SUITE])
        # The renderer names the suites that call it too, once each.
        later = self.commit({self.cat + "VarkaProofFiles.java": "a"})
        self.assertEqual(
            suites(changed_paths(head, later, cwd=self.repo)),
            sorted([PROOF_FILES_SUITE, *PROOF_FILES_USERS]),
        )

    def test_a_proof_look_alike_names_nothing(self):
        # The proofs' README and spec, a sibling renderer, a look-alike directory and a helper
        # named for the renderer are read by other suites or by none: the run falls back.
        head = self.commit(
            {
                "sql/varka/proofs/README.md": "a",
                "sql/varka/proofs/spec/STANDARD.md": "a",
                "sql/varka/proofs/spec/other.smt2": "a",
                "sql/varka/proofs_notes/a.smt2": "a",
                self.cat + "VarkaRefinementFile.java": "a",
                self.main + "VarkaProofFilesHelper.java": "a",
            }
        )
        self.assertEqual(self.scope(head), [])

    def test_a_failed_diff_lists_no_suite(self):
        self.assertIsNone(changed_paths("0" * 40, "HEAD", cwd=self.repo))
        self.assertEqual(main(["0" * 40, "HEAD", "--suites"], cwd=self.repo), 0)

    def test_no_change_lists_nothing(self):
        self.assertEqual(self.scope(self.base), [])


class ScopeSelfTest(unittest.TestCase):
    """The `--scope` mode, on a scratch plan, as the plan step calls it."""

    def scope_of(self, first, scope, **more):
        with tempfile.TemporaryDirectory() as d:
            plan = os.path.join(d, "plan.json")
            with open(plan, "w", encoding="utf-8") as f:
                json.dump({"first": first, "rest": [{"bin": "b001"}, {"bin": "b002"}], **more}, f)
            line, emptied = apply(plan, scope)
            with open(plan, encoding="utf-8") as f:
                after = json.load(f)
        return line, emptied, after

    def test_a_changed_run_with_bins_drops_the_rest(self):
        line, emptied, after = self.scope_of([{"bin": "b000"}], "changed")
        self.assertTrue(emptied)
        self.assertEqual(after["rest"], [])
        self.assertIn("scope changed: the 1 changed-suite bin(s)", line)

    def test_a_changed_run_without_bins_keeps_the_whole_plan(self):
        line, emptied, after = self.scope_of([], "changed")
        self.assertFalse(emptied)
        self.assertEqual(len(after["rest"]), 2)
        self.assertIn("no changed-suite bin", line)

    def test_a_changed_run_of_a_split_plan_keeps_the_whole_plan(self):
        line, emptied, after = self.scope_of([{"bin": "b000"}], "changed", split=True)
        self.assertFalse(emptied)
        self.assertEqual((len(after["first"]), len(after["rest"])), (1, 2))
        self.assertIn("no changed-suite bin", line)

    def test_the_full_scope_leaves_the_plan_alone(self):
        line, emptied, after = self.scope_of([{"bin": "b000"}], "full")
        self.assertFalse(emptied)
        self.assertEqual(len(after["rest"]), 2)
        self.assertEqual(line, "")

    def test_the_none_scope_empties_both_lists(self):
        line, emptied, after = self.scope_of([{"bin": "b000"}], "none")
        self.assertTrue(emptied)
        self.assertEqual((after["first"], after["rest"]), ([], []))
        self.assertIn("scope none", line)


class KindSelfTest(unittest.TestCase):
    """The `--kind` decision, on path lists like a pull request's."""

    def test_documentation_and_tooling_alone_need_no_bin(self):
        paths = [
            "sql/varka/plans/m8/PLAN.md",
            "sql/varka/AGENTS.md",
            "dev/varka_issues.py",
            "dev/varka_task_new.sh",
            ".github/workflows/varka-issues.yml",
            ".github/ISSUE_TEMPLATE/varka-take-a-task.md",
            "docs/sql-ref.md",
            "sql/varka/plans/m9/fanout/VARKA-621-abs-int.txt",
            "sql/varka/plans/m9/fanout/ledger/varka-1584.tsv",
        ]
        self.assertEqual(kind(paths), "none")
        self.assertEqual(kind(["sql/varka/plans/m9/fanout.tsv"]), "full")

    def test_a_post_with_its_figures_is_documentation(self):
        figures = "sql/varka/plans/figures/"
        post = ["sql/varka/plans/m10/POST.md", figures + "fig95-a.py", figures + "svg/fig95-a.svg"]
        self.assertEqual(kind(post), "none")
        for other in ("rough.py", "data/size-ladder-a.txt", "svg/fig95-a.svg.tsv"):
            self.assertEqual(kind([figures + other]), "full", other)

    def test_main_code_anywhere_needs_the_whole_matrix(self):
        for path in (
            "sql/catalyst/src/main/java/A.java",
            "core/src/main/scala/B.scala",
            "project/SparkBuild.scala",
            "sql/core/pom.xml",
            "build/sbt",
        ):
            self.assertEqual(kind(["dev/varka_issues.py", path]), "full", path)

    def test_the_matrix_tooling_needs_the_whole_matrix(self):
        for path in (
            ".github/workflows/varka-option-matrix.yml",
            "dev/varka_matrix_bins.py",
            "dev/varka_matrix.sh",
            "dev/varka_scoped_suites.sh",
            "dev/varka_suite_shards.py",
            "dev/varka_sweeps.py",
            "dev/varka_ci_ledger.py",
            "dev/varka_bin_units_test.py",
        ):
            self.assertEqual(kind([path]), "full", path)

    def test_suites_and_proofs_alone_run_the_changed_scope(self):
        for path in (
            "sql/core/src/test/scala/org/a/XSuite.scala",
            "sql/catalyst/src/test/java/org/a/YSuite.java",
            "sql/varka/proofs/a.smt2",
        ):
            self.assertEqual(kind(["sql/varka/plans/m8/PLAN.md", path]), "changed", path)

    def test_what_no_changed_suite_vouches_for_needs_the_whole_matrix(self):
        for path in (
            "sql/catalyst/src/test/java/org/a/VarkaChildProcess.java",
            "sql/core/src/test/resources/a.sql",
            "sql/varka/fuzz/expected_errors.tsv",
            "sql/varka/plans/m9/census_curated.txt",
            "sql/varka/plans/m8/results/VARKA-376-census-neoverse-n2.json",
            "sql/varka/coverage/reach/a.tsv",
            "sql/varka/matrix/core-configs.tsv",
            "sql/varka/matrix/option-classes.tsv",
            "sql/varka/matrix/seconds.tsv",
            ".github/actions/install-varka-engine/action.yml",
        ):
            paths = ["sql/core/src/test/scala/org/a/XSuite.scala", path]
            self.assertEqual(kind(paths), "full", path)

    def test_the_skip_list_alone_runs_the_changed_scope(self):
        self.assertEqual(kind([SKIPS]), "changed")
        self.assertEqual(kind([SKIPS, "sql/core/src/test/scala/org/a/XSuite.scala"]), "changed")
        self.assertEqual(kind([SKIPS], deleted={SKIPS}), "full")
        self.assertEqual(kind([SKIPS, "sql/catalyst/src/main/java/A.java"]), "full")

    def test_benchmark_only_diffs_need_no_bin(self):
        paths = [
            "sql/varka/bench/src/main/java/org/apache/spark/sql/varka/bench/Ladder.java",
            "sql/varka/bench/src/test/java/org/apache/spark/sql/varka/bench/LadderTest.java",
            "sql/varka/bench/pom.xml",
            "sql/varka/bench/benchmarks/a-results.txt",
            "sql/varka/engine/src/jmh/java/org/a/LaneBenchmark.java",
            "sql/varka/engine/benchmarks/b.txt",
            "sql/core/src/test/scala/org/a/benchmark/JoinBenchmark.scala",
            "sql/core/benchmarks/JoinBenchmark-results.txt",
        ]
        for path in paths:
            self.assertEqual(kind([path]), "none", path)
        # The nanosecond forms' cost table is one tool's; another table beside it is anybody's.
        costs = "sql/varka/plans/m9/results/VARKA-662/nanos_representation_costs.tsv"
        self.assertEqual(kind([costs]), "none")
        self.assertEqual(kind(["sql/varka/plans/m9/results/VARKA-662-rule.txt"]), "none")
        self.assertEqual(kind([costs.replace("costs", "times")]), "full")
        self.assertEqual(kind(paths + ["a.md"]), "none")
        # With a suite the changed stage runs; deleting a benchmark needs nothing either.
        suite = "sql/core/src/test/scala/org/a/XSuite.scala"
        self.assertEqual(kind(paths + [suite]), "changed")
        self.assertEqual(kind([paths[6]], deleted={paths[6]}), "none")

    def test_a_benchmark_class_a_suite_names_runs_with_that_suite(self):
        path = "sql/catalyst/src/test/java/org/a/PairBenchmark.java"
        self.assertEqual(kind([path], used={path}), "changed")
        self.assertEqual(kind([path], deleted={path}, used={path}), "full")
        self.assertEqual(kind([path, "a.md"]), "none")

    def test_what_looks_like_a_benchmark_but_is_not_stays_full(self):
        for path in (
            "sql/catalyst/src/main/java/org/a/JoinBenchmark.java",
            "sql/core/src/test/scala/org/a/BenchmarkHelper.scala",
            "sql/core/src/test/resources/Benchmark.sql",
            "sql/varka/benchmark/x.java",
        ):
            self.assertEqual(kind([path]), "full", path)

    def test_a_deleted_suite_needs_the_whole_matrix(self):
        path = "sql/core/src/test/scala/org/a/XSuite.scala"
        self.assertEqual(kind([path], deleted={path}), "full")
        self.assertEqual(kind(["a.md"], deleted={"a.md"}), "none")

    def test_a_failed_or_empty_diff_needs_the_whole_matrix(self):
        self.assertEqual(kind(None), "full")
        self.assertEqual(kind([]), "full")


class ResultsSelfTest(unittest.TestCase):
    """The names are of no real milestone or spike: this file is searched like any other."""

    def scope(self, readers, changes, delete=()):
        with tempfile.TemporaryDirectory() as tmp:

            def git(*args):
                return subprocess.run(
                    ["git", "-c", "user.name=t", "-c", "user.email=t@example.com", *args],
                    cwd=tmp,
                    capture_output=True,
                    text=True,
                    check=True,
                ).stdout.strip()

            def commit(files):
                for name, content in files.items():
                    path = Path(tmp, name)
                    path.parent.mkdir(parents=True, exist_ok=True)
                    path.write_text(content, encoding="utf-8")
                git("add", "-A")
                git("commit", "-q", "--allow-empty", "-m", "c")
                return git("rev-parse", "HEAD")

            git("init", "-q")
            base = commit({**readers, **{name: "old" for name in delete}})
            for name in delete:
                Path(tmp, name).unlink()
            head = commit(changes)
            paths = all_paths(base, head, cwd=tmp)
            kept = changed_paths(base, head, cwd=tmp)
            unread = unread_results(head, paths, cwd=tmp)
            return kind(paths, set(paths) - set(kept), (), unread)

    PLAIN = "sql/varka/plans/m99/results/X-1.txt"
    SPIKE = "sql/varka/spikes/fake/results/y-2.txt"
    NESTED = "sql/varka/plans/m99/results/pair/base.txt"

    def test_a_failed_search_reads_every_file(self):
        run = subprocess.run
        for command in ("grep", "ls-tree"):
            # A stand-in for git failing at one command: a bad head would fail both at once.
            def fail(args, **options):
                if args[1] == command:
                    return subprocess.CompletedProcess(args, 128, "", "no")
                return run(args, **options)

            with self.subTest(command), mock.patch.object(subprocess, "run", fail):
                with contextlib.redirect_stderr(io.StringIO()):
                    self.assertEqual(self.scope({}, {self.PLAIN: "a"}), "full")

    def test_results_nobody_names_need_nothing(self):
        readers = {
            "sql/varka/spikes/fake/README.md": "results/y-2.txt",
            "dev/all.py": 'G = "sql/varka/plans/*/results/*.txt", "sql/varka/spikes/*/results"',
            "dev/cites.py": "# sql/varka/plans/m99/results/other.txt, plans/m99/PLAN.md",
        }
        both = {self.PLAIN: "a", self.SPIKE: "see X-1.txt", "a.md": "x"}
        self.assertEqual(self.scope(readers, both), "none")
        self.assertEqual(self.scope(readers, {}, delete=[self.PLAIN]), "none")

    def test_a_named_result_needs_the_matrix(self):
        for reader, text in (
            ("dev/varka_generated_merge.py", 'FILES = ["%s"]' % self.PLAIN),
            ("sql/core/src/test/scala/ASuite.scala", 'read("m99/results/X-1.txt")'),
            ("dev/read.py", 'open(name + "X-1.txt")'),
        ):
            with self.subTest(reader):
                self.assertEqual(self.scope({reader: text}, {self.PLAIN: "a"}), "full")
                self.assertEqual(self.scope({reader: text}, {}, delete=[self.PLAIN]), "full")

    def test_a_named_directory_needs_the_matrix(self):
        for path, reader, text in (
            (
                self.PLAIN,
                "a/ASuite.java",
                'Path.of(home, "sql", "varka", "plans", "m99",\n    "results");',
            ),
            (self.PLAIN, "dev/a.py", 'glob("sql/varka/plans/m99/results/*.txt")'),
            (self.PLAIN, "dev/a.py", 'M = join(R, "plans", "m99")\nlistdir(join(M, "results"))'),
            (self.SPIKE, "sql/varka/spikes/fake/run.sh", 'cat > "$here/results/$1.txt"'),
            (self.PLAIN, "dev/a.py", 'open(f"sql/varka/plans/m99/results/{name}.txt")'),
            (self.PLAIN, "dev/a.sh", 'cat "sql/varka/plans/m99/results/$1.txt"'),
            (self.PLAIN, "a/A.java", " * in {@code m99/results/}."),
            (self.PLAIN, "sql/varka/plans/m99/results/score.py", "HERE.glob(side)"),
            (self.SPIKE, "sql/varka/spikes/fake/a.sh", 'cat "$here"/results/*.txt'),
            (self.SPIKE, "sql/varka/spikes/fake/a.sh", 'cat "$(dirname "$0")/results/$1.txt"'),
            (self.PLAIN, "dev/a.py", 'M = "sql/varka/plans/m99"\nopen(f"{M}/results/{n}.txt")'),
            (self.PLAIN, "a/A.java", 'M = "sql/varka/plans/m99";\nread(M + "/results/" + n);'),
            (self.NESTED, "dev/a.py", 'glob("sql/varka/plans/m99/results/**/*.txt")'),
            (self.NESTED, "a/A.java", 'Files.walk(Path.of("plans", "m99", "results"))'),
            # The second line holds nothing that is searched for: it comes as context.
            (self.NESTED, "dev/a.py", 'listdir(join(base, "results",\n    "pair"))'),
        ):
            with self.subTest(text):
                self.assertEqual(self.scope({reader: text}, {path: "a"}), "full")

    def test_a_script_among_results_reads_its_own_task(self):
        script = {"sql/varka/plans/m99/results/VARKA-1-score.py": "HERE.glob(side)"}
        for name, scope in (("VARKA-1-pair/base.txt", "full"), ("VARKA-12-x.txt", "none")):
            with self.subTest(name):
                path = "sql/varka/plans/m99/results/" + name
                self.assertEqual(self.scope(script, {path: "a"}), scope)

    def test_a_plan_s_own_script_needs_nothing(self):
        script = "sql/varka/plans/m99/results/VARKA-1-rules.py"
        written = "sql/varka/plans/m99/results/VARKA-1-rules.txt"
        plan = {script: 'OUT = "VARKA-1-rules.txt"', written: "a", "sql/varka/plans/m99/P.md": "x"}
        self.assertEqual(self.scope({}, plan), "none")
        self.assertEqual(self.scope({"b.md": "VARKA-1-rules.py"}, plan), "none")
        for reader, text in (
            ("dev/run.sh", "python3 sql/varka/plans/m99/results/VARKA-1-rules.py"),
            ("a/ASuite.java", 'Path.of("plans", "m99", "results", "VARKA-1-rules.py")'),
            (".github/workflows/w.yml", "run: python3 $DIR/VARKA-1-rules.py"),
        ):
            with self.subTest(reader):
                self.assertEqual(self.scope({reader: text}, plan), "full")
        # Imported by a script that the diff leaves alone, or by one of its own that a file names.
        shared = {"sql/varka/plans/m99/results/bounds.py": "LIMIT = 7"}
        check = "sql/varka/plans/m99/results/VARKA-2-check.py"
        for line in ("import bounds", "from bounds import LIMIT"):
            with self.subTest(line):
                self.assertEqual(self.scope({check: line}, shared), "full")
        named = {"dev/run.sh": "python3 VARKA-2-check.py"}
        self.assertEqual(self.scope(named, {check: "import bounds", **shared}), "full")
        self.assertEqual(self.scope({}, {check: "import bounds", **shared}), "none")
        # A script the diff leaves alone still reads the results of its task.
        self.assertEqual(self.scope({script: "x"}, {written: "a"}), "full")

    def test_a_renamed_result_counts_by_its_old_name(self):
        readers = {"dev/read.py": "X-1.txt"}
        moved = {"sql/varka/plans/m99/results/Z-3.txt": "old"}
        self.assertEqual(self.scope(readers, moved, delete=[self.PLAIN]), "full")

    def test_results_and_code_need_what_the_code_needs(self):
        suite = "sql/core/src/test/scala/ASuite.scala"
        self.assertEqual(self.scope({}, {self.PLAIN: "a", suite: "b"}), "changed")
        self.assertEqual(self.scope({}, {self.PLAIN: "a", "sql/x/src/main/A.scala": "b"}), "full")


def main(argv, cwd=None):
    if argv in (["--help"], ["-h"]):
        print(__doc__.strip())
        return 0
    if argv[:1] == ["--selftest"]:
        result = unittest.main(
            argv=[
                sys.argv[0],
                "SuitesSelfTest",
                "ConfigsSelfTest",
                "SelectSelfTest",
                "OptionTableSelfTest",
                "ScopeSelfTest",
                "KindSelfTest",
                "ResultsSelfTest",
            ],
            exit=False,
            verbosity=0,
        ).result
        ok = result.wasSuccessful()
        print("varka_matrix_scope selftest: " + ("ok" if ok else "FAILED"))
        return 0 if ok else 1
    if "--kind" in argv:
        parser = argparse.ArgumentParser()
        parser.add_argument("base")
        parser.add_argument("head")
        parser.add_argument(
            "--kind", action="store_true", required=True, help="print the scope the diff needs"
        )
        args = parser.parse_args(argv)
        paths = all_paths(args.base, args.head, cwd=cwd)
        kept = changed_paths(args.base, args.head, cwd=cwd) if paths is not None else None
        deleted = set(paths or []) - set(kept or [])
        used = bench_users(args.base, args.head, paths or [], cwd=cwd)
        unread = unread_results(args.head, paths or [], cwd=cwd)
        print(kind(paths, deleted, used, unread) if kept is not None else "full")
        return 0
    if argv[:1] == ["--select"]:
        args = list(argv)
        flags = {}
        for flag in ("--base-tree", "--configurations"):
            if flag in args:
                i = args.index(flag)
                flags[flag] = args[i + 1] if i + 1 < len(args) else ""
                del args[i : i + 2]
        if len(args) not in (5, 6) or ("--base-tree" in flags) != ("--configurations" in flags):
            print(
                "usage: dev/varka_matrix_scope.py --select FILE MATRIX PR_RUN CONFIGS [CHANGED]"
                " [--base-tree DIR --configurations FILE]",
                file=sys.stderr,
            )
            return 2
        changed = ()
        if len(args) == 6 and os.path.isfile(args[5]):
            changed = Path(args[5]).read_text(encoding="utf-8").split()
        tables = None
        if flags:
            tables = (flags["--base-tree"], ".", flags["--configurations"])
        names, warning = select_configs(
            args[1],
            args[2],
            args[3] == "true",
            args[4],
            changed,
            tables,
            # A new option no configuration sets is never run by this pull request: a warning.
            lambda line: print(
                "::%s::%s" % ("warning" if "no configuration" in line else "notice", line),
                file=sys.stderr,
            ),
        )
        if warning:
            print("::warning::" + warning, file=sys.stderr)
        print("".join(n + ";" for n in names))
        return 0
    if "--suites" in argv:
        parser = argparse.ArgumentParser()
        parser.add_argument("base")
        parser.add_argument("head")
        parser.add_argument(
            "--suites", action="store_true", required=True, help="print the changed suites"
        )
        args = parser.parse_args(argv)
        paths = changed_paths(args.base, args.head, cwd=cwd)
        names = set(suites(paths or []))
        if SKIPS in (paths or []):
            names.update(skip_suites(args.base, args.head, cwd=cwd))
        for users in bench_users(args.base, args.head, paths or [], cwd=cwd).values():
            names.update(u for u in users if u)
        for name in sorted(names):
            print(name)
        return 0
    args = list(argv)
    configs = set()
    if "--configs" in args:
        i = args.index("--configs")
        configs = config_list(args[i + 1])
        del args[i : i + 2]
        if len(args) != 1:
            print("usage: dev/varka_matrix_scope.py PLAN.json --configs a,b", file=sys.stderr)
            return 2
        line, _ = filter_configs(args[0], configs)
        if line:
            print(line)
        return 0
    scope = "full"
    if "--scope" in args:
        i = args.index("--scope")
        scope = args[i + 1]
        del args[i : i + 2]
    if len(args) != 1:
        print(
            "usage: dev/varka_matrix_scope.py BASE HEAD --suites|--kind | PLAN.json --scope S",
            file=sys.stderr,
        )
        return 2
    line, _ = apply(args[0], scope)
    if line:
        print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
