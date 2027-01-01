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
Which jobs of build_and_test.yml a change of Varka's files selects. The table below is run through
the workflow's own "Check all modules" shell, over commits of a scratch repository, and the files
that select no suite are searched for again in the suites, the build and the jobs.
"""

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import varka_matrix_scope

from sparktestsupport import SPARK_HOME, modules

WORKFLOW = ".github/workflows/build_and_test.yml"
# The flags of the precondition's answer that switch a job on, of those a Varka change can reach.
JOBS = (
    "build pyspark pyspark-pandas pyspark-periodic tpcds-1g docker-integration-tests java25 docs "
    "rust-sdk varka-engine varka-bench varka-asm varka-scoped varka-docs"
).split()
DOCS = {"varka-docs"}
EVERY = set(JOBS)
SUITES = {"varka-scoped", "varka-asm"}
# What a file that no module claims adds to a change of Varka's alone, through `root`.
ROOT = {"rust-sdk", "varka-engine", "varka-bench", "varka-asm"}
RESULTS = "benchmarks/VarkaFilterBenchmark-jdk25-results.txt"
EMITTER = (
    "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
    "VarkaLoopEmitter.java"
)
REGISTRY = (
    "sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/analysis/FunctionRegistry.scala"
)
SQL_CONF = "sql/catalyst/src/main/scala/org/apache/spark/sql/internal/SQLConf.scala"
# The files of a change and the jobs it selects, beside the linters, which run on every change.
# `<workflow>#<job>` is an edit inside that job, and `<old> > <new>` moves a file.
TABLE = [
    (["dev/varka_cpu_class.py"], DOCS),
    (["dev/varka_regen_apply.sh", "dev/varka_ops/pre-pr.sh"], DOCS),
    (["dev/varka_msg_check.py", f"{WORKFLOW}#varka-docs", "sql/varka/ci/step-budget.tsv"], DOCS),
    ([".github/workflows/benchmark.yml", "dev/varka_bench_diff.py"], DOCS),
    ([f"sql/core/{RESULTS}", f"sql/catalyst/{RESULTS}"], DOCS),
    (["sql/varka/plans/m9/PLAN.md", "sql/varka/plans/m9/rows/655.md"], DOCS),
    (["sql/varka/plans/m9/results/VARKA-662/nanos_representation_costs.tsv"], DOCS),
    (["sql/varka/plans/m9/results/VARKA-662-rule.txt"], DOCS),
    # Inputs of the docs job that the suites read as well.
    (["sql/varka/coverage.json"], SUITES | DOCS),
    ([REGISTRY, "sql/varka/plans/m9/PLAN.md"], SUITES | DOCS),
    (["docs/sql-varka.md"], {"varka-scoped", "docs"} | DOCS),
    (["sql/varka/plans/m8/rows/780.md"], {"varka-scoped"} | DOCS),
    (["sql/varka/plans/figures/fig21.py"], {"varka-scoped"} | DOCS),
    # What a suite or a Varka job reads, and what is not Varka's, keeps its jobs.
    (["dev/varka_emit.sh"], SUITES | DOCS),
    (["dev/varka_emit.sh > dev/varka_emit_kernel.sh"], SUITES | DOCS),
    (["sql/varka/ci/never-slower-compositions.tsv", f"{WORKFLOW}#varka-docs"], SUITES),
    (["dev/varka_msg_check.py", f"{WORKFLOW}#varka-scoped"], EVERY),
    (["dev/varka_msg_check.py", f"{WORKFLOW}#lint"], EVERY),
    ([EMITTER], SUITES),
    ([EMITTER, "dev/varka_regen_apply.sh"], ROOT | DOCS | {"varka-scoped"}),
    ([EMITTER, f"{WORKFLOW}#varka-docs"], EVERY),
    (
        [SQL_CONF, f"sql/core/{RESULTS}"],
        EVERY - {"pyspark-periodic", "rust-sdk", "varka-engine", "varka-bench", "varka-docs"},
    ),
]


def workflow_step(name):
    """The shell of a step of the build, without the expressions of the workflow."""
    text = Path(SPARK_HOME, WORKFLOW).read_text(encoding="utf-8")
    body = text.split(f"    - name: {name}\n", 1)[1].split("      run: |\n", 1)[1]
    shell = re.match(r"(?: {8}.*\n|\n)+", body).group()
    return re.sub(r"\$\{\{.*?\}\}", "", re.sub(r"(?m)^ {8}", "", shell))


class Scratch:
    """A repository with the scripts and the workflow the precondition reads, in one commit."""

    def __init__(self, root, plant=None):
        self.root = Path(root)
        for path in ("dev/is-changed.py", "dev/varka_scope.py", "dev/varka_emit.sh", WORKFLOW):
            (self.root / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy(Path(SPARK_HOME, path), self.root / path)
        support = "dev/sparktestsupport"
        shutil.copytree(Path(SPARK_HOME, support), self.root / support)
        if plant:
            path = self.root / "dev/sparktestsupport/modules.py"
            text = path.read_text(encoding="utf-8")
            assert plant[0] in text
            path.write_text(text.replace(*plant), encoding="utf-8")
        # The step calls `python`, which a machine may have as `python3` only.
        (self.root / ".bin").mkdir()
        (self.root / ".bin/python").symlink_to(sys.executable)
        # Neither the caller's settings nor its variables, such as this build's own diff.
        self.env = {
            "PATH": f"{self.root / '.bin'}{os.pathsep}{os.environ['PATH']}",
            "GIT_CONFIG_GLOBAL": os.devnull,
            "PYTHONDONTWRITEBYTECODE": "1",
            "GITHUB_OUTPUT": str(self.root / ".git/output"),
            **{f"GIT_{who}_NAME": "t" for who in ("AUTHOR", "COMMITTER")},
            **{f"GIT_{who}_EMAIL": "t@example.com" for who in ("AUTHOR", "COMMITTER")},
        }
        self.git("init", "-q")
        self.base = self.commit()

    def git(self, *args):
        done = subprocess.run(
            ["git", *args], cwd=self.root, env=self.env, check=True, capture_output=True, text=True
        )
        return done.stdout.strip()

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "x")
        return self.git("rev-parse", "HEAD")

    def jobs(self, files):
        """The jobs the step selects for a commit that changes the files."""
        self.git("checkout", "-q", self.base)
        for name in files:
            if " > " in name:
                self.git("mv", *name.split(" > "))
                continue
            path, _, job = name.partition("#")
            path = self.root / path
            path.parent.mkdir(parents=True, exist_ok=True)
            text = path.read_text(encoding="utf-8") if path.exists() else ""
            if job:
                changed = text.replace(f"\n  {job}:\n", f"\n  {job}:\n    # An edit.\n")
                assert changed != text
            else:
                changed = text + "x\n"
            path.write_text(changed, encoding="utf-8")
        env = {**self.env, "VARKA_DIFF_BASE": self.base, "VARKA_DIFF_HEAD": self.commit()}
        Path(env["GITHUB_OUTPUT"]).write_text("", encoding="utf-8")
        step = ["bash", "-eo", "pipefail", "-c", workflow_step("Check all modules")]
        done = subprocess.run(step, cwd=self.root, env=env, capture_output=True, text=True)
        assert done.returncode == 0 and "Ignored exception" not in done.stderr, done.stderr
        answer = Path(env["GITHUB_OUTPUT"]).read_text(encoding="utf-8").split("required=", 1)[1]
        flags = json.loads(re.sub(r",\s*\}", "}", answer))
        return {job for job in JOBS if flags[job] == "true"}


@unittest.skipUnless(Path(SPARK_HOME, "sql/varka").is_dir(), "not a tree of Varka's")
class VarkaScopeTests(unittest.TestCase):
    def test_jobs_of_a_change(self):
        with tempfile.TemporaryDirectory() as root:
            scratch = Scratch(root)
            for files, expected in TABLE:
                with self.subTest(files=files):
                    self.assertEqual(scratch.jobs(files), expected)

    def test_table_fails_without_the_rule(self):
        # A rule of modules.py without its effect, and a change of the table that needs it.
        plants = (
            (('    r"dev/varka_",\n', ""), "dev/varka_regen_apply.sh"),
            (("in varka_docs_suite_regexes", "in ()"), "sql/varka/coverage.json"),
            (("in varka_docs_suite_regexes", "in ()"), REGISTRY),
            (("in varka_docs_suite_regexes", "in ()"), "docs/sql-varka.md"),
            (("in varka_docs_suite_regexes", "in ()"), "sql/varka/plans/m8/rows/780.md"),
            (("in varka_docs_suite_regexes", "in ()"), "sql/varka/plans/figures/fig21.py"),
        )
        for planted, first in plants:
            with self.subTest(first=first), tempfile.TemporaryDirectory() as root:
                files, expected = next(row for row in TABLE if row[0][0] == first)
                self.assertNotEqual(Scratch(root, planted).jobs(files), expected)

    def test_suite_free_files_have_no_reader(self):
        tracked = git_lines("ls-files", "dev", "sql", "docs", "*.md")
        free = [f for f in tracked if modules.is_suite_free(f)]
        self.assertIn("dev/varka_msg_check.py", free)
        read = files_read(tracked)
        # One read by a suite, one that it imports, and one that a script of a job calls.
        for known in ("rows", "generated_merge", "matrix_report"):
            self.assertIn(f"dev/varka_{known}.py", read)
        self.assertEqual([f for f in free if f in read], [])

    def test_suite_free_files_need_no_matrix(self):
        # The matrix would compile for itself what the Build no longer archives.
        for f in git_lines("ls-files", "dev", "sql", ".github", "*.md"):
            if modules.is_suite_free(f):
                self.assertEqual(varka_matrix_scope.kind([f]), "none", f)


def git_lines(*args):
    done = subprocess.run(["git", "-C", SPARK_HOME, *args], capture_output=True, text=True)
    return done.stdout.splitlines()


def code_of(path):
    """A file's lines without the comments that stand on lines of their own."""
    text = Path(SPARK_HOME, path).read_text(encoding="utf-8", errors="replace")
    return re.sub(r"(?m)^\s*(\*|//|/\*|#).*$", "", text)


def files_read(tracked):
    """
    The tracked files that a suite, the build or a job besides the docs checks and the linters
    reads: those that a string of a source is the path of, or the directory of, those that a step
    runs, and the tools those call. A path put together from variables is not seen, nor one inside
    a longer string, which is a message.
    """
    sources = ["*.java", "*.scala", "*.sbt", "*pom.xml", ":!sql/varka/plans", ":!dev"]
    named = set()
    for path in git_lines("grep", "-lE", "varka", "--", *sources):
        text = code_of(path)
        # `"sql", "varka"` is `"sql/varka"` too.
        for form in (text, re.sub(r'"\s*[,/]\s*"', "/", text)):
            for name in re.findall(r'"([\w.-]+/[\w./-]+)"', form):
                # A suite may name the file from sql/varka, as `varkaFile("ci/x.tsv")` does.
                named.update((name, f"sql/varka/{name}"))
    # Roots that suites complete: for a source under src/main, and for a .tsv of the census.
    named -= {"sql/catalyst", "sql/core", "sql/varka", "sql/varka/plans"}
    text = "\n" + code_of(WORKFLOW).split("\njobs:\n", 1)[1]
    for job in re.split(r"\n(?=  [\w-]+:\n)", text):
        for step in re.split(r"\n(?=    - )", job):
            # A lint step that a change of documents skips counts as a suite does.
            other = not re.match(r"\s*(precondition|admit|lint|varka-docs):", job)
            if other or "lint-code !=" in step:
                named.update(re.findall(r"dev/varka_[\w./-]+\w", step))
    read = {f for f in tracked if any(f == n or f.startswith(n.rstrip("/") + "/") for n in named)}
    todo = sorted(read)
    while todo:
        path = todo.pop()
        if not re.match(r"dev/varka_\w+\.(py|sh)$", path):
            continue
        call = r"^\s*(?:import|from) (varka_\w+)" if path.endswith(".py") else r"(varka_\w+\.\w+)"
        for name in re.findall(call, code_of(path), re.MULTILINE):
            tool = f"dev/{name}" + (".py" if path.endswith(".py") else "")
            if tool in tracked and tool not in read:
                read.add(tool)
                todo.append(tool)
    return read
