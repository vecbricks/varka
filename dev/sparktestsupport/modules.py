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

import itertools
import os
import re
from collections.abc import Sequence
from dataclasses import dataclass
from enum import Enum
from functools import total_ordering
from pathlib import Path, PurePath

all_modules = []

# These are `pathlib.PurePath` glob-style patterns with some customization:
#   - Bare patterns match a file name at any depth.
#   - Leading slashes anchor at the repository root.
#   - A trailing slash denotes an ignored directory subtree.
# See: https://docs.python.org/3/library/pathlib.html#pathlib.PurePath.match
#
# Rejected alternatives:
# - Regexes present a footgun in that `.` needs to be carefully escaped but
#   often isn't.
# - `.gitignore`-style patterns would be ideal but don't have support in the
#   standard library.
ignored_file_patterns = (
    # Contributor docs.
    # Keep the agent doc patterns in sync with lint_agent_docs below and with NAMES /
    # is_detail_file in dev/lint/agent_docs/agent_docs_lint.py.
    ".agents/*.md",
    "AGENTS.md",
    "CLAUDE.md",
    "CONTRIBUTING.md",
    "PULL_REQUEST_TEMPLATE",
    "README.md",
    "SKILLS.md",
    "SECURITY.md",
    # License and NOTICE files, including bundled third-party licenses.
    "/LICENSE-binary",
    "/LICENSE",
    "/licenses-binary/",
    "/licenses/",
    "/NOTICE-binary",
    "/NOTICE",
    # Git and ASF metadata.
    ".asf.yaml",
    ".gitattributes",
    ".gitignore",
    ".ignore",
    # GitHub Pages.
    ".nojekyll",
    # GitHub metadata and workflow assets not checked by lint-workflows.
    "/.github/labeler.yml",
    "/.github/workflows/images/",
    # Linters, formatters, and their configs. These are typically triggered by
    # the `precondition` job regardless of modifications to these files.
    ".pre-commit-config.yaml",
    "/dev/.rat-excludes",
    "/dev/.scalafmt.conf",
    "/dev/check-license",
    "/dev/check-protos.py",
    "/dev/connect-jvm-client-mima-check",
    "/dev/lint-scala",
    "/dev/mima",
    "/dev/reformat-python",
    "/dev/scalafmt",
    "/dev/scalastyle",
    "/dev/structured_logging_style.py",
    "/scalastyle-config.xml",
    # Maintainer tools.
    "/dev/*gen-protos.sh",
    "/dev/change-scala-version.sh",
    "/dev/create_jira_and_branch.py",
    "/dev/create_spark_jira.py",
    "/dev/create-release/",
    "/dev/generate_srs_registry.py",
    "/dev/make-distribution.sh",
    "/dev/merge_spark_pr.py",
    "/dev/next_version_candidates.py",
    "/dev/pr_merge_status.py",
    "/dev/prmerge/",
    "/dev/protobuf-breaking-changes-check.sh",
    "/dev/py-cleanup",
    "/dev/requirements.txt",  # legacy, replaced in CI by pyproject.toml
    "/dev/spark_jira_utils.py",
    "/dev/spark_merge_footer.py",
    "/dev/spark-test-image/connect-gen-protos/",
    # Always run by the `precondition` job in build_and_test.yml.
    "/dev/sparktestsupport/tests/",
    "/dev/structured_logging_style.py",
    # Varka's transcribed source papers: documentation only, read by no check, so a change to
    # them should run nothing. Until they were listed here they matched no module, which
    # sends `determine_modules_for_files` to the `root` module and runs the entire CI matrix.
    # Varka's other prose - plans, lessons, the READMEs - is claimed by the `varka-docs` module
    # below and exempted from this list in `is_ignored_file`, because two checks do read it.
    "/sql/varka/papers/",
    # Three more of Varka's committed records that no check reads: the census of Spark's own
    # generated method sizes, the scalar baseline a benchmark once stood against, and the
    # traffic snapshots. Each fell through to `root` the same way.
    "/sql/varka/census/",
    "/sql/varka/baselines/",
    "/sql/varka/traffic/",
    "/sql/create-docs.sh",
    # CLI wrappers and other user executables.
    "/bin/beeline*",
    "/bin/spark-connect-shell",
    "/bin/spark-pipelines",
    # Default config templates. Some CI jobs copy log4j2.properties.template
    # only to reduce log noise; they do not test these templates.
    "/conf/",
    # Binder infra. CI does not test this.
    "/binder/",
)


def _matches_ignore_pattern(path: PurePath, pattern: str) -> bool:
    """Return whether a root-anchored PurePath matches a single ignore pattern."""
    # TODO: When Python 3.13 becomes the minimum supported version, migrate
    # to `PurePath.full_match` and use `**` patterns instead of this custom
    # trailing slash behavior.
    if pattern.endswith("/"):
        ignored_directory = PurePath(pattern)
        return path == ignored_directory or ignored_directory in path.parents
    return path.match(pattern)


# The documents the Varka docs job checks - `dev/varka_quote_check.py` reads them for
# quoted performance numbers and `dev/varka_toc.py` keeps SKILLS.md's index in step with
# the lesson files - plus the two checks and the quote check's allowlist. This tuple is the
# `varka-docs` module's source set and an exemption from `ignored_file_patterns`: the bare
# `README.md`, `SKILLS.md` and `AGENTS.md` patterns there would otherwise drop the root
# documents before any module could claim them, and a documentation change would run no
# job at all. `re.match` anchors each regex at the start of the path, so `README\.md$` is
# the root README and not every README in the tree.
varka_docs_regexes = (
    r"README\.md$",
    # The root changelog is prose too, so an edit of it alone runs no Spark module. The quote
    # check does not read it.
    r"CHANGELOG\.md$",
    r"SKILLS\.md$",
    r"CONTRIBUTING\.md$",
    r"\.github/ISSUE_TEMPLATE/varka-",
    r"docs/sql-varka\.md$",
    r"sql/varka/[^/]+\.md$",
    # The detail files behind the pointers of sql/varka/AGENTS.md, the tool index among them,
    # which the bare `.agents/*.md` pattern of `ignored_file_patterns` would otherwise drop.
    r"sql/varka/\.agents/",
    # Not the nanosecond admission table: a Varka suite holds it to Spark, so it is code.
    r"sql/varka/plans/(?!m\d+/nanos_admission\.tsv$)",
    r"sql/varka/skills/",
    # The demos' committed outputs are results files the quote check reads.
    r"sql/varka/demo/",
    r"dev/varka_quote_check\.py$",
    r"dev/varka_quote_allowlist\.txt$",
    r"dev/varka_toc\.py$",
    # The CI tools whose self-tests the docs job runs (VARKA-255.md 5).
    r"dev/varka_ci_[a-z_]+\.py$",
    # The scheduled-failure reporter and its tests, which the docs job runs.
    r"dev/varka_scheduled_failure(_test)?\.py$",
    # The house rules' checks, whose cases the docs job runs (VARKA-492).
    r"dev/varka_(lint|msg_check|matrix_shards)\.py$",
    r"dev/varka_(precommit|prepush)\.sh$",
    # The census's inputs, which its --check renders again (VARKA-328): the registry it reads
    # every name from and the coverage table its fused claims rest on, beside the two tools.
    r"dev/varka_census\.py$",
    r"dev/varka_catalogue_move\.sh$",
    r"sql/varka/coverage\.json$",
    # The generated files' merge driver and its check (VARKA-546).
    r"dev/varka_generated_merge\.py$",
    r"dev/varka_regen_generated\.sh$",
    # The fan-out task's tool (VARKA-658), whose cases and whose check the docs job runs.
    r"dev/varka_fanout\.py$",
    r"sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/analysis/FunctionRegistry\.scala$",
)

# Code files a docs-job check reads, which run that job without being documents: the per-row
# generated files `dev/varka_generated_merge.py --check` compares with the coverage table
# (VARKA-546). They stay out of `varka_docs_regexes`, so a change confined to them is still
# "scoped" and runs the catalyst suites that write and check them; the `varka-docs` module's
# sources add them, which `is-changed.py -m varka-docs` reads.
varka_docs_check_regexes = (
    r"sql/varka/(width_audit|emitted_bytes)\.json$",
    # The admission table (VARKA-661): the docs job's census reads it, and a catalyst suite
    # holds it to Spark.
    r"sql/varka/plans/m\d+/nanos_admission\.tsv$",
    # The row records' tool and the merge demonstration (VARKA-653): the docs job runs their
    # cases, and every test JVM runs the tool, so a change to either is code.
    r"dev/varka_rows(_demo)?\.py$",
    # Intel's sin and cos table is read off its sources by script, and the docs job checks it
    # (VARKA-774).
    r"dev/varka_intel_table\.py$",
    r"sql/varka/third_party/intel-libm/",
    r"sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
    r"IntelSinCosTables\.java$",
    # The docs job's self-test of the message check parses the committed emit options table and
    # the budget constants its defaults name (VARKA-805).
    r"sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
    r"VarkaEmit(Option|Budget)\.java$",
    # The Build's merge of master into a branch: the docs job runs its test (VARKA-590).
    r"dev/varka_ci_(checkout|merge_test)\.sh$",
    # The docs job's self-test of the CPU class tool holds that no benchmark's text pins a CPU
    # (VARKA-801).
    r"sql/(.*Varka[^/]*|varka/.*)Benchmark\.(java|scala)$",
)


# The files a Varka-only change may touch without reaching Spark's own tests: sources named
# for Varka, the `varka` packages and directories, Varka's committed benchmark and oracle files,
# the Varka development scripts and the Varka workflows. Spark's own tests run with the engine
# off, so a change confined to these files cannot change what they see; a change to any other
# file - the six shared hooks (`SQLConf`, `StaticSQLConf`, `BaseSessionStateBuilder`,
# `datetimeExpressions`, `CodeGenerator`, the Arrow cache serializer) among them - is a Spark
# change and runs Spark's matrix. `build_and_test.yml`'s precondition asks this per changed
# file (VARKA-160); a file that is neither this nor a Varka document nor ignored ends the
# scoping.
varka_scoped_regexes = (
    r"(^|/)[^/]*[Vv]arka[^/]*$",
    r"(^|/)varka/",
    r"^sql/varka/",
    r"^dev/varka_",
    r"^dev/\.gitattributes$",  # its generated Varka files (VARKA-554)
    r"^\.mailmap$",  # names for git log alone; no test reads it
    r"^\.github/workflows/varka-",
    r"^\.github/workflows/build_and_test\.yml#varka-docs$",  # VARKA_DOCS_JOB
    # Varka's compiler classes in Catalyst's codegen package that do not carry the name: only
    # Varka's compilers read them (VARKA-562).
    r"^sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/"
    r"DeclineSink\.java$",
)


# The files under dev/ and sql/varka/ that some job besides `Varka docs checks` and the linters
# reads: a suite or sbt reads or runs it, a step of another Varka job runs it, one of those calls
# it, or the option matrix runs in full for it and wants the classes the Varka jobs archive. A
# change to one keeps the Varka suites. dev/sparktestsupport/tests/test_varka_scope.py finds the
# readers again and fails when a file they read is not here.
varka_suite_read_regexes = (
    r"dev/varka_(matrix|scoped_suites|suite_shards|sweeps|ci_ledger|bin_units_test)",
    r"dev/varka_(canary/|c2_report|ci_checkout|compile_state|datapath|deadline)",
    r"dev/varka_(deopt_cycle\.py|emit\.sh|generated_merge|hsdis_build|inlining_cliff\.py)",
    r"dev/varka_(new_lane|new_tests|platform|prove\.sh|rows|tier_split)",
    r"docs/sql-varka\.md$",
    r"sql/varka/ci/never-slower-compositions\.tsv$",
    r"sql/varka/plans/m8/(results|rows)/",
)

# Inputs of the docs job that suites read as well, so a change to one runs the suites, alone or
# not. Only what a suite opens: the rows of a later milestone are read by none.
varka_docs_suite_regexes = (
    r"sql/varka/coverage\.json$",
    r"sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/analysis/FunctionRegistry\.scala$",
    r"docs/sql-varka\.md$",
    r"sql/varka/plans/m8/rows/[^/]+\.md$",
    r"sql/varka/plans/figures/fig21\.py$",
)

# Benchmark results, which benchmarks write and only the docs job's quote check reads.
varka_results_regex = r"sql/[^/]+/benchmarks/[^/]+\.txt$"

# The files that no suite reads, unless `varka_suite_read_regexes` has them: Varka's tools, the
# data only they read, its prose, benchmark results, workflows of its own and an edit of the
# Build's docs job alone.
varka_suite_free_regexes = (
    r"dev/varka_",
    r"sql/varka/ci/(step-budget|never-slower)\.tsv$",
    r"sql/varka/plans/m9/results/VARKA-662/nanos_representation_costs\.tsv$",
    r"sql/varka/plans/m9/results/VARKA-662-rule\.txt$",
    varka_results_regex,
    r"(README|CHANGELOG|SKILLS|CONTRIBUTING)\.md$",
    r"sql/varka/([^/]+|(\.agents|plans|skills)/.*)\.md$",
    # Workflows that the Build does not call; those left out run it or its suites.
    r"\.github/workflows/benchmark\.yml$",
    r"\.github/workflows/varka-(?!master|weekly-matrix|option-matrix|sweeps|tier-split)"
    r"[a-z-]+\.yml$",
    r"\.github/workflows/build_and_test\.yml#varka-docs$",
)

# What `utils.name_docs_job_edit` calls build_and_test.yml when only its `varka-docs` job changed.
VARKA_DOCS_JOB = ".github/workflows/build_and_test.yml#varka-docs"


def is_suite_free(filename: str) -> bool:
    """
    Return whether no suite and no job but the docs checks and the linters reads a file.

    >>> is_suite_free("dev/varka_msg_check.py"), is_suite_free("dev/varka_emit.sh")
    (True, False)
    >>> is_suite_free("sql/varka/coverage.json"), is_suite_free("dev/run-tests.py")
    (False, False)
    """
    return any(re.match(r, filename) for r in varka_suite_free_regexes) and not any(
        re.match(r, filename) for r in varka_suite_read_regexes
    )


def is_tool_change(filenames) -> bool:
    """
    Return whether a whole change is of Varka's tools, prose, results and data, with a reader
    among the suites or without one, so that Spark's modules cannot see it. One other file, and
    every file of the change selects what it always did.

    >>> is_tool_change(["dev/varka_msg_check.py", "dev/varka_emit.sh"])
    True
    >>> is_tool_change(["dev/varka_msg_check.py", "sql/varka/coverage.json"])
    False
    """
    return all(
        is_ignored_file(f)
        or is_suite_free(f)
        or any(re.match(r, f) for r in varka_suite_read_regexes)
        for f in filenames
    )


def is_suite_free_change(filenames) -> bool:
    """
    Return whether a whole change is of files no suite reads (`is_suite_free`), so that the docs
    checks and the linters are all it needs.
    """
    live = [f for f in filenames if not is_ignored_file(f)]
    return bool(live) and all(is_suite_free(f) for f in live)


def is_varka_scoped(filename: str) -> bool:
    """
    Return whether a repository-relative path belongs to Varka alone, so that a change
    confined to such files runs the Varka jobs and not Spark's module matrix.

    Varka-named sources, tests, benchmark results and documents, anywhere in the tree:

    >>> is_varka_scoped("sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/"
    ...                 "expressions/codegen/varka/VarkaLoopEmitter.java")
    True
    >>> is_varka_scoped("sql/core/src/main/scala/org/apache/spark/sql/execution/"
    ...                 "VarkaKernelEvaluator.scala")
    True
    >>> is_varka_scoped("sql/catalyst/benchmarks/VarkaTimeBenchmark-jdk25-results.txt")
    True
    >>> is_varka_scoped("docs/sql-varka.md")
    True

    The Varka packages and directories, whatever the file is named:

    >>> is_varka_scoped("sql/catalyst/src/test/scala/org/apache/spark/sql/catalyst/"
    ...                 "expressions/codegen/varka/VarkaIrGrammar.scala")
    True
    >>> is_varka_scoped("sql/varka/emitted_bytes.json")
    True
    >>> is_varka_scoped("sql/varka/engine/src/main/java/org/apache/spark/sql/varka/vector/"
    ...                 "VarkaVectorSupport.java")
    True
    >>> is_varka_scoped("dev/varka_bench_regen.sh")
    True
    >>> is_varka_scoped(".github/workflows/varka-canary.yml")
    True

    Varka's codegen classes that do not carry the name, listed one by one:

    >>> is_varka_scoped("sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/"
    ...                 "expressions/codegen/DeclineSink.java")
    True

    The shared hooks, Spark's own files and the build's own workflow are not Varka's alone:

    >>> is_varka_scoped("sql/catalyst/src/main/scala/org/apache/spark/sql/internal/SQLConf.scala")
    False
    >>> is_varka_scoped("sql/core/src/main/scala/org/apache/spark/sql/execution/columnar/"
    ...                 "ArrowCachedBatchSerializer.scala")
    False
    >>> is_varka_scoped(".github/workflows/build_and_test.yml")
    False
    >>> is_varka_scoped("dev/sparktestsupport/modules.py")
    False
    """
    return any(re.search(regex, filename) for regex in varka_scoped_regexes)


def is_varka_doc(filename: str) -> bool:
    """
    Return whether a repository-relative path is one of the Varka documents the docs job checks
    (`varka_docs_regexes`). `varka_change_scope` and `is_ignored_file` both ask this, so the two
    cannot disagree on what a document is.

    >>> is_varka_doc("sql/varka/plans/m8/PLAN.md")
    True
    >>> is_varka_doc("sql/varka/.agents/tools.md")
    True
    >>> is_varka_doc("CHANGELOG.md")
    True
    >>> is_varka_doc("dev/varka_matrix.sh")
    False
    """
    return any(re.match(r, filename) for r in varka_docs_regexes)


def varka_change_scope(filenames) -> str:
    """
    Classify a change by its files, for the build's precondition: ``"spark"`` when any file
    is outside Varka's own (Spark's matrix runs), ``"scoped"`` when every file is Varka's and
    at least one is code (the Varka suites run and the matrix does not), ``"docs"`` when the
    only Varka files are documents or no suite reads any (the docs job runs and no suite),
    ``"none"`` when nothing but ignored files changed.

    >>> varka_change_scope(["sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/"
    ...                     "expressions/codegen/varka/VarkaLoopEmitter.java",
    ...                     "sql/varka/plans/m5/VARKA-160.md"])
    'scoped'
    >>> varka_change_scope(["sql/varka/plans/m5/VARKA-160.md", "SKILLS.md"])
    'docs'
    >>> varka_change_scope(["CONTRIBUTING.md", ".github/ISSUE_TEMPLATE/varka-take-a-task.md",
    ...                     "sql/varka/HARDWARE.md"])
    'docs'
    >>> varka_change_scope(["CHANGELOG.md", "README.md", "sql/varka/plans/m8/PLAN.md",
    ...                     "sql/varka/plans/m8/POST_EVERY_NUMBER.md"])
    'docs'
    >>> varka_change_scope(["sql/core/src/main/scala/org/apache/spark/sql/execution/"
    ...                     "VarkaKernelEvaluator.scala",
    ...                     "sql/catalyst/src/main/scala/org/apache/spark/sql/internal/"
    ...                     "SQLConf.scala"])
    'spark'
    >>> varka_change_scope([".github/workflows/build_and_test.yml"])
    'spark'
    >>> varka_change_scope(["sql/varka/emitted_bytes.json"])
    'scoped'
    >>> varka_change_scope(["sql/varka/plans/m9/nanos_admission.tsv"])
    'scoped'
    >>> varka_change_scope(["sql/varka/plans/m9/census.tsv"])
    'docs'
    >>> varka_change_scope(["sql/varka/papers/neri-schneider-2022.md"])
    'none'
    >>> varka_change_scope([])
    'none'

    Files that no suite reads run what documents run:
    >>> varka_change_scope(["dev/varka_never_slower.py", "sql/varka/plans/m9/VARKA-680.md"])
    'docs'

    A document that the suites check their kernels against runs them:
    >>> varka_change_scope(["sql/varka/coverage.json", "sql/varka/plans/m9/PLAN.md"])
    'scoped'
    """
    if is_suite_free_change(filenames):
        return "docs"
    live = [f for f in filenames if not is_ignored_file(f)]
    if any(not (is_varka_scoped(f) or is_varka_doc(f)) for f in live):
        return "spark"
    if any(
        not is_varka_doc(f) or any(re.match(r, f) for r in varka_docs_suite_regexes) for f in live
    ):
        return "scoped"
    return "docs" if live else "none"


def is_ignored_file(filename: str) -> bool:
    """
    Return whether a repository-relative path is ignored by default when
    selecting test modules. Ignored files trigger no modules (not even `root`),
    unless a module opts in via `match_ignored_files=True`.

    Bare patterns match a file name at any depth:
    >>> is_ignored_file("python/README.md")
    True

    The Varka documents are claimed by the `varka-docs` module and never ignored,
    even where a bare pattern would match them:
    >>> is_ignored_file("README.md")
    False
    >>> is_ignored_file("CHANGELOG.md")
    False
    >>> is_ignored_file("SKILLS.md")
    False
    >>> is_ignored_file("sql/varka/AGENTS.md")
    False
    >>> is_ignored_file("sql/varka/plans/m4/VARKA-31.md")
    False
    >>> is_ignored_file("sql/varka/.agents/tools.md")
    False

    Leading slashes anchor at the repository root:
    >>> is_ignored_file("LICENSE")
    True
    >>> is_ignored_file("docs/LICENSE")
    False

    A trailing slash ignores a directory subtree:
    >>> is_ignored_file("dev/create-release/spark-rm/Dockerfile")
    True
    >>> is_ignored_file("sql/varka/papers/neri-schneider-2022.md")
    True

    Varka's code is not prose, and is not ignored:
    >>> is_ignored_file("sql/varka/engine/src/main/java/X.java")
    False
    """
    if is_varka_doc(filename):
        return False
    path = PurePath("/") / filename
    return any(_matches_ignore_pattern(path, pattern) for pattern in ignored_file_patterns)


class TestStage(Enum):
    """
    When a shell script test goal runs in dev/run-tests.py.
    """

    # Before the Spark build.
    PRE_BUILD = "pre_build"


@dataclass(frozen=True)
class ShellScriptTestGoal:
    """
    Describe a shell script test goal.

    >>> goal = ShellScriptTestGoal("dev/example")
    >>> goal.stage.value
    'pre_build'

    The stage must be a `TestStage`, not its string value. The path may be supplied
    as a `str` or `Path` and is normalized to a `Path`. It must be non-blank,
    repository-relative, and must not contain `..` path components.
    """

    path: Path
    stage: TestStage

    def __init__(self, path: str | Path, stage: TestStage = TestStage.PRE_BUILD) -> None:
        if not isinstance(stage, TestStage):
            raise TypeError(f"Unsupported test stage: {stage!r}")
        original_path = path
        # `Path` rejects non-path types and normalizes spellings like "./dev//x".
        path = Path(path)
        if not str(path).strip() or path == Path() or path.is_absolute() or ".." in path.parts:
            raise ValueError(
                f"Shell script path must be relative to repo root: {str(original_path)!r}"
            )
        # We have to call `object.__setattr__` because the class is frozen.
        object.__setattr__(self, "path", path)
        object.__setattr__(self, "stage", stage)


@total_ordering
class Module(object):
    """
    A module is the basic abstraction in our test runner script. Each module consists of a set
    of source files, a set of test commands, and a set of dependencies on other modules. We use
    modules to define a dependency graph that let us determine which tests to run based on which
    files have changed.
    """

    def __init__(
        self,
        name,
        dependencies,
        source_file_regexes,
        build_profile_flags=(),
        environ=None,
        sbt_test_goals=(),
        python_test_goals=(),
        shell_script_test_goals: Sequence[ShellScriptTestGoal] = (),
        excluded_python_implementations=(),
        test_tags=(),
        match_ignored_files=False,
    ):
        """
        Define a new module.

        :param name: A short module name, for display in logging and error messages.
            Must be unique across modules.
        :param dependencies: A set of dependencies for this module. This should only include direct
            dependencies; transitive dependencies are resolved automatically.
        :param source_file_regexes: a set of regexes that match source files belonging to this
            module. These regexes are applied by attempting to match at the beginning of the
            filename strings.
        :param build_profile_flags: A set of profile flags that should be passed to Maven or SBT in
            order to build and test this module (e.g. '-PprofileName').
        :param environ: A dict of environment variables that should be set when files in this
            module are changed.
        :param sbt_test_goals: A set of SBT test goals for testing this module.
        :param python_test_goals: A set of Python test goals for testing this module.
        :param shell_script_test_goals: A sequence (e.g. a list or tuple) of shell script test
            goals for testing this module.
        :param excluded_python_implementations: A set of Python implementations that are not
            supported by this module's Python components. The values in this set should match
            strings returned by Python's `platform.python_implementation()`.
        :param test_tags A set of tags that will be excluded when running unit tests if the module
            is not explicitly changed.
        :param match_ignored_files: If true, this module's source file patterns are also matched
            against files in `ignored_file_patterns`. Other modules never see ignored files, and
            an ignored file that no opt-in module matches selects no module, not even `root`.
        """
        if any(module.name == name for module in all_modules):
            raise ValueError(f"module name {name!r} is already in use")
        if isinstance(shell_script_test_goals, (str, bytes)) or not isinstance(
            shell_script_test_goals, Sequence
        ):
            raise TypeError(f"{name}: shell_script_test_goals must be a sequence")
        for goal in shell_script_test_goals:
            if not isinstance(goal, ShellScriptTestGoal):
                raise TypeError(f"{name}: expected ShellScriptTestGoal, got {goal!r}")

        self.name = name
        self.dependencies = dependencies
        self.source_file_prefixes = source_file_regexes
        self.sbt_test_goals = sbt_test_goals
        self.build_profile_flags = build_profile_flags
        self.environ = environ or {}
        self.python_test_goals = python_test_goals
        self.shell_script_test_goals = shell_script_test_goals
        self.excluded_python_implementations = excluded_python_implementations
        self.test_tags = test_tags
        self.match_ignored_files = match_ignored_files

        self.dependent_modules = set()
        for dep in dependencies:
            dep.dependent_modules.add(self)
        all_modules.append(self)

    def contains_file(self, filename):
        return any(re.match(p, filename) for p in self.source_file_prefixes)

    def missing_potential_python_test(self, filename):
        """
        Check if the given filename is missing from the module if it is a Python test file.

        Return True if it is a test file and is not included in the module.
        """
        path = Path(filename)
        last_part = path.parts[-1]
        # Anchored: only Python modules are test files, not the files that merely
        # start with a module name (e.g. a `test_x.py.out` golden file).
        if not re.match(r"test_.*\.py$", last_part):
            return False
        module_path = ".".join(path.parts)[:-3]  # Remove the ".py" suffix
        return not any(module_path.endswith(test) for test in self.python_test_goals)

    def __repr__(self):
        return "Module<%s>" % self.name

    def __lt__(self, other):
        return self.name < other.name

    def __eq__(self, other):
        return self.name == other.name

    def __ne__(self, other):
        return not (self.name == other.name)

    def __hash__(self):
        return hash(self.name)


tags = Module(
    name="tags",
    dependencies=[],
    source_file_regexes=[
        "common/tags/",
    ],
)

config = Module(
    name="config",
    dependencies=[tags],
    source_file_regexes=[
        "common/config/",
    ],
    sbt_test_goals=[
        "config/test",
    ],
)

utils_java = Module(
    name="utils-java",
    dependencies=[tags],
    source_file_regexes=[
        "common/utils-java/",
    ],
    sbt_test_goals=[
        "common-utils-java/test",
    ],
)

utils = Module(
    name="utils",
    dependencies=[tags, utils_java, config],
    source_file_regexes=[
        "common/utils/",
    ],
    sbt_test_goals=[
        "common-utils/test",
    ],
)

kvstore = Module(
    name="kvstore",
    dependencies=[tags],
    source_file_regexes=[
        "common/kvstore/",
    ],
    sbt_test_goals=[
        "kvstore/test",
    ],
)

network_common = Module(
    name="network-common",
    dependencies=[tags, utils_java],
    source_file_regexes=[
        "common/network-common/",
    ],
    sbt_test_goals=[
        "network-common/test",
    ],
)

network_shuffle = Module(
    name="network-shuffle",
    dependencies=[tags],
    source_file_regexes=[
        "common/network-shuffle/",
    ],
    sbt_test_goals=[
        "network-shuffle/test",
    ],
)

unsafe = Module(
    name="unsafe",
    dependencies=[tags, utils],
    source_file_regexes=[
        "common/unsafe",
    ],
    sbt_test_goals=[
        "unsafe/test",
    ],
)

launcher = Module(
    name="launcher",
    dependencies=[tags],
    source_file_regexes=[
        "launcher/",
    ],
    sbt_test_goals=[
        "launcher/test",
    ],
)

sketch = Module(
    name="sketch",
    dependencies=[tags],
    source_file_regexes=[
        "common/sketch/",
    ],
    sbt_test_goals=["sketch/test"],
)

variant = Module(
    name="variant",
    dependencies=[tags],
    source_file_regexes=[
        "common/variant/",
    ],
    sbt_test_goals=["variant/test"],
)

udf_worker = Module(
    name="udf-worker",
    dependencies=[tags],
    source_file_regexes=[
        "udf/worker/",
    ],
    sbt_test_goals=[
        "udf-worker-core/test",
        "udf-worker-grpc/test",
    ],
)

core = Module(
    name="core",
    dependencies=[kvstore, network_common, network_shuffle, unsafe, launcher, utils, udf_worker],
    source_file_regexes=[
        "core/",
    ],
    sbt_test_goals=[
        "core/test",
    ],
)

api = Module(
    name="api",
    dependencies=[utils, unsafe],
    source_file_regexes=[
        "sql/api/",
    ],
    sbt_test_goals=[
        "sql-api/test",
    ],
)

# The Varka engine: hand-written Vector API kernels, built by Maven as its own artifact and
# depended on at *test* scope by catalyst and sql. It had no module, so a change to a kernel -
# production code - matched nothing and fell through to `root`, running every job in the matrix.
# It declares no sbt goals because its own tests run under Maven, in the `varka-engine` CI job;
# what this entry buys is that catalyst and sql are its dependents, so changing a kernel tests
# the code that calls it and nothing else.
varka_engine = Module(
    name="varka-engine",
    dependencies=[],
    source_file_regexes=[
        "sql/varka/engine/",
    ],
    sbt_test_goals=[],
)

# The Varka benchmark drivers, `sql/varka/bench`: the Surface and Chains inventories, the
# harness, and the suites that hold their invariants - every entry parses and runs, carries
# the columns it claims, and clears MIN_OPS. Like the engine it had no module, with both
# consequences at once: a change here matched nothing, so it fell through to `root` and ran
# the entire matrix, while the module's own tests ran in neither that matrix nor any other
# job. It declares no sbt goals because it builds under Maven against a *released* Spark
# (`<spark.version>` in its pom, at provided scope), which is also why its CI job needs no
# assembly and no engine jar. Nothing depends on it: it is a leaf, and a change to it should
# test it and nothing else.
varka_bench = Module(
    name="varka-bench",
    dependencies=[],
    source_file_regexes=[
        "sql/varka/bench/",
        # The shell drivers that submit the bench module to a distribution and check the
        # machine it runs on. They are the bench job's own tooling and nothing else's, and
        # like the files above they matched no module until now, so editing one ran the whole
        # matrix. The developer-only scripts - the gate, the pre-commit hook, the worktree
        # helper - are deliberately not here: no CI job runs them, so the honest answer for
        # those is still `root` until someone shows what they should select instead.
        r"dev/varka_bench_[a-z_]+\.sh$",
        r"dev/varka_datapath\.sh$",
    ],
    sbt_test_goals=[],
)

# Varka's documents and the two checks that read them (VARKA-106): every performance number
# a document quotes must trace to a committed results file, and SKILLS.md's index must
# match the lesson files. The job runs both in seconds with no build. A leaf like the bench
# module: a documentation change should run this and nothing else, where before it ran
# either nothing (the root READMEs and the plans were ignored) or the whole matrix (the
# lesson files and sql/varka/VISION.md fell through to `root`).
varka_docs = Module(
    name="varka-docs",
    dependencies=[],
    source_file_regexes=list(varka_docs_regexes) + list(varka_docs_check_regexes),
    sbt_test_goals=[],
)

catalyst = Module(
    name="catalyst",
    dependencies=[tags, sketch, variant, core, api, varka_engine, udf_worker],
    source_file_regexes=[
        "sql/catalyst/",
        # Committed files that live outside a module's tree and belong to catalyst suites:
        # `coverage.json` is generated by `VarkaCoverageSuite` and byte-compared by it,
        # `emitted_bytes.json` is the emitted-bytes oracle's committed digests,
        # `emit_cost_audit.json` is the cost model's audit (`VarkaEmitCostAuditSuite`) and
        # `width_audit.json` the width census (`VarkaWidthAuditSuite`). All are under
        # `sql/varka/`, which no module claimed, so a change to any matched nothing, fell
        # through to the `root` module and ran the entire CI matrix - the residue VARKA-123's
        # base fix could not reach, since the base names the files correctly and the map then
        # decides what they mean. `sql/core`'s differential also reads `coverage.json`, and
        # `sql` depends on catalyst, so claiming it here selects both.
        r"sql/varka/coverage\.json$",
        r"sql/varka/emitted_bytes\.json$",
        r"sql/varka/emit_cost_audit\.json$",
        r"sql/varka/width_audit\.json$",
        # Spark's answers on the nanosecond types (`VarkaNanosAdmissionSuite`).
        r"sql/varka/plans/m\d+/nanos_admission\.tsv$",
        # The row records' tool, which every test JVM runs (VARKA-653).
        r"dev/varka_rows\.py$",
    ],
    sbt_test_goals=[
        "catalyst/test",
    ],
    environ=(
        None if "GITHUB_ACTIONS" not in os.environ else {"ENABLE_DOCKER_INTEGRATION_TESTS": "1"}
    ),
)

sql = Module(
    name="sql",
    dependencies=[catalyst, udf_worker],
    source_file_regexes=[
        "sql/core/",
        "python/pyspark/sql/worker/",  # analyze_udtf is invoked and tested in JVM
    ],
    sbt_test_goals=[
        "sql/test",
    ],
    environ=(
        None if "GITHUB_ACTIONS" not in os.environ else {"ENABLE_DOCKER_INTEGRATION_TESTS": "1"}
    ),
)

hive = Module(
    name="hive",
    dependencies=[sql],
    source_file_regexes=[
        "sql/hive/",
        "bin/spark-sql",
    ],
    build_profile_flags=[
        "-Phive",
    ],
    sbt_test_goals=[
        "hive/test",
    ],
    test_tags=["org.apache.spark.tags.ExtendedHiveTest"],
)

repl = Module(
    name="repl",
    dependencies=[hive],
    source_file_regexes=[
        "repl/",
    ],
    sbt_test_goals=[
        "repl/test",
    ],
)

hive_thriftserver = Module(
    name="hive-thriftserver",
    dependencies=[hive],
    source_file_regexes=[
        "sql/hive-thriftserver",
        "sbin/start-thriftserver.sh",
    ],
    build_profile_flags=[
        "-Phive-thriftserver",
    ],
    sbt_test_goals=[
        "hive-thriftserver/test",
    ],
)

avro = Module(
    name="avro",
    dependencies=[sql],
    source_file_regexes=[
        "connector/avro",
    ],
    sbt_test_goals=[
        "avro/test",
    ],
)

sql_kafka = Module(
    name="sql-kafka-0-10",
    dependencies=[sql],
    source_file_regexes=[
        "connector/kafka-0-10-sql",
    ],
    sbt_test_goals=[
        "sql-kafka-0-10/test",
    ],
)

profiler = Module(
    name="profiler",
    dependencies=[],
    build_profile_flags=["-Pjvm-profiler"],
    source_file_regexes=[
        "connector/profiler",
    ],
)

protobuf = Module(
    name="protobuf",
    dependencies=[sql],
    source_file_regexes=[
        "connector/protobuf",
    ],
    sbt_test_goals=[
        "protobuf/test",
    ],
)

graphx = Module(
    name="graphx",
    dependencies=[tags, core],
    source_file_regexes=[
        "graphx/",
    ],
    sbt_test_goals=["graphx/test"],
)

streaming = Module(
    name="streaming",
    dependencies=[tags, core],
    source_file_regexes=[
        "streaming",
    ],
    sbt_test_goals=[
        "streaming/test",
    ],
)


# Don't set the dependencies because changes in other modules should not trigger Kinesis tests.
# Kinesis tests depends on external Amazon kinesis service. We should run these tests only when
# files in streaming_kinesis_asl are changed, so that if Kinesis experiences an outage, we don't
# fail other PRs.
streaming_kinesis_asl = Module(
    name="streaming-kinesis-asl",
    dependencies=[tags, core],
    source_file_regexes=[
        "connector/kinesis-asl/",
        "connector/kinesis-asl-assembly/",
    ],
    build_profile_flags=[
        "-Pkinesis-asl",
    ],
    environ={"ENABLE_KINESIS_TESTS": "0"},
    sbt_test_goals=[
        "streaming-kinesis-asl/test",
    ],
)


credential_aws = Module(
    name="credential-aws",
    dependencies=[tags, core],
    source_file_regexes=[
        "connector/credential-aws/",
        "connector/credential-aws-integration-tests/",
    ],
    build_profile_flags=[
        "-Pcredential-aws",
    ],
    sbt_test_goals=[
        "credential-aws/test",
    ],
)


streaming_kafka_0_10 = Module(
    name="streaming-kafka-0-10",
    dependencies=[streaming, core],
    source_file_regexes=[
        # The ending "/" is necessary otherwise it will include "sql-kafka" codes
        "connector/kafka-0-10/",
        "connector/kafka-0-10-assembly",
        "connector/kafka-0-10-token-provider",
    ],
    sbt_test_goals=["streaming-kafka-0-10/test", "token-provider-kafka-0-10/test"],
)


mllib_local = Module(
    name="mllib-local",
    dependencies=[tags, core],
    source_file_regexes=[
        "mllib-local",
    ],
    sbt_test_goals=[
        "mllib-local/test",
    ],
)


mllib = Module(
    name="mllib",
    dependencies=[mllib_local, streaming, sql],
    source_file_regexes=[
        "data/mllib/",
        "mllib/",
    ],
    sbt_test_goals=[
        "mllib/test",
    ],
)

graph = Module(
    name="graph",
    dependencies=[sql, graphx],
    source_file_regexes=[
        "graph/",
    ],
    sbt_test_goals=[
        "graph/test",
    ],
)

pipelines = Module(
    name="pipelines",
    dependencies=[sql],
    source_file_regexes=["sql/pipelines"],
    sbt_test_goals=[
        "pipelines/test",
    ],
)

connect = Module(
    name="connect",
    dependencies=[hive, avro, protobuf, mllib],
    source_file_regexes=[
        "sql/connect",
    ],
    sbt_test_goals=[
        "connect/test",
        "connect-client-jvm/test",
        "connect-client-jdbc/test",
    ],
)

examples = Module(
    name="examples",
    dependencies=[graph, graphx, mllib, streaming, hive],
    source_file_regexes=[
        # The Rust examples are tested by the rust-sdk module instead.
        "examples/(?!src/main/rust/)",
    ],
    sbt_test_goals=[
        "examples/test",
    ],
)

# Shared Python test environment.
pyspark_base = Module(
    name="pyspark-base",
    dependencies=[],
    source_file_regexes=[
        "dev/spark-test-image/python-.*/",
        "pyproject.toml",
    ],
)

pyspark_core = Module(
    name="pyspark-core",
    dependencies=[core, pyspark_base],
    source_file_regexes=["python/(?!pyspark/(ml|mllib|sql|streaming|pandas|resource|testing))"],
    python_test_goals=[
        # doctests
        "pyspark.conf",
        "pyspark.core.rdd",
        "pyspark.core.context",
        "pyspark.core.broadcast",
        "pyspark.accumulators",
        "pyspark.core.files",
        "pyspark.serializers",
        "pyspark.profiler",
        "pyspark.shuffle",
        "pyspark.storagelevel",
        "pyspark.taskcontext",
        "pyspark.util",
        # unittests
        "pyspark.tests.test_accumulators",
        "pyspark.tests.test_appsubmit",
        "pyspark.tests.test_broadcast",
        "pyspark.tests.test_conf",
        "pyspark.tests.test_context",
        "pyspark.tests.test_daemon",
        "pyspark.tests.test_join",
        "pyspark.tests.test_memory_profiler",
        "pyspark.tests.test_pin_thread",
        "pyspark.tests.test_profiler",
        "pyspark.tests.test_rdd",
        "pyspark.tests.test_rddbarrier",
        "pyspark.tests.test_rddsampler",
        "pyspark.tests.test_readwrite",
        "pyspark.tests.test_serializers",
        "pyspark.tests.test_shuffle",
        "pyspark.tests.test_spark_message_receiver",
        "pyspark.tests.test_statcounter",
        "pyspark.tests.test_storagelevel",
        "pyspark.tests.test_taskcontext",
        "pyspark.tests.test_util",
        "pyspark.tests.test_worker",
        "pyspark.tests.test_stage_sched",
        "pyspark.tests.test_zero_copy_byte_stream",
    ],
)

pyspark_sql = Module(
    name="pyspark-sql",
    dependencies=[pyspark_core, hive, avro, protobuf],
    source_file_regexes=["python/pyspark/sql"],
    python_test_goals=[
        # doctests
        "pyspark.sql.types",
        "pyspark.sql.context",
        "pyspark.sql.session",
        "pyspark.sql.conf",
        "pyspark.sql.catalog",
        "pyspark.sql.classic.column",
        "pyspark.sql.classic.dataframe",
        "pyspark.sql.classic.window",
        "pyspark.sql.datasource",
        "pyspark.sql.group",
        "pyspark.sql.functions.builtin",
        "pyspark.sql.functions.partitioning",
        "pyspark.sql.merge",
        "pyspark.sql.readwriter",
        "pyspark.sql.udf",
        "pyspark.sql.udtf",
        "pyspark.sql.avro.functions",
        "pyspark.sql.protobuf.functions",
        "pyspark.sql.pandas.conversion",
        "pyspark.sql.pandas.functions",
        "pyspark.sql.pandas.map_ops",
        "pyspark.sql.pandas.group_ops",
        "pyspark.sql.pandas.types",
        "pyspark.sql.pandas.serializers",
        "pyspark.sql.pandas.typehints",
        "pyspark.sql.pandas.utils",
        "pyspark.sql.observation",
        "pyspark.sql.tvf",
        # unittests
        "pyspark.eval_handlers.tests.test_arrow_eval_type_handlers",
        "pyspark.eval_handlers.tests.test_base_eval_type_handlers",
        "pyspark.eval_handlers.tests.test_elementwise_eval_type_handlers",
        "pyspark.eval_handlers.tests.test_pandas_eval_type_handlers",
        "pyspark.eval_handlers.tests.test_stateful_eval_type_handlers",
        "pyspark.eval_handlers.tests.test_udtf_eval_type_handlers",
        "pyspark.eval_handlers.tests.test_vanilla_eval_type_handlers",
        "pyspark.sql.tests.test_artifact",
        "pyspark.sql.tests.test_catalog",
        "pyspark.sql.tests.test_py_builtin_functions",
        "pyspark.sql.tests.test_column",
        "pyspark.sql.tests.test_conf",
        "pyspark.sql.tests.test_context",
        "pyspark.sql.tests.test_sql_context",
        "pyspark.sql.tests.test_dataframe",
        "pyspark.sql.tests.test_pipelined_shuffle",
        "pyspark.sql.tests.test_collection",
        "pyspark.sql.tests.test_dataframe_creation",
        "pyspark.sql.tests.test_conversion",
        "pyspark.sql.tests.test_dataframe_query_context",
        "pyspark.sql.tests.test_listener",
        "pyspark.sql.tests.test_observation",
        "pyspark.sql.tests.test_repartition",
        "pyspark.sql.tests.test_stat",
        "pyspark.sql.tests.test_datasources",
        "pyspark.sql.tests.test_errors",
        "pyspark.sql.tests.test_functions",
        "pyspark.sql.tests.test_group",
        "pyspark.sql.tests.test_sql",
        "pyspark.sql.tests.test_job_cancellation",
        "pyspark.sql.tests.arrow.test_arrow",
        "pyspark.sql.tests.arrow.test_arrow_map",
        "pyspark.sql.tests.arrow.test_arrow_cogrouped_map",
        "pyspark.sql.tests.arrow.test_arrow_cogrouped_map_misc",
        "pyspark.sql.tests.arrow.test_arrow_grouped_map",
        "pyspark.sql.tests.arrow.test_arrow_python_aggregator",
        "pyspark.sql.tests.arrow.test_arrow_python_udf",
        "pyspark.sql.tests.arrow.test_arrow_python_udf_cached",
        "pyspark.sql.tests.arrow.test_arrow_udf",
        "pyspark.sql.tests.arrow.test_arrow_udf_grouped_agg",
        "pyspark.sql.tests.arrow.test_arrow_udf_scalar",
        "pyspark.sql.tests.arrow.test_arrow_udf_window",
        "pyspark.sql.tests.arrow.test_arrow_udf_typehints",
        "pyspark.sql.tests.arrow.test_arrow_udtf",
        "pyspark.sql.tests.pandas.test_pandas_cogrouped_map",
        "pyspark.sql.tests.pandas.test_pandas_cogrouped_map_misc",
        "pyspark.sql.tests.pandas.test_pandas_grouped_map",
        "pyspark.sql.tests.pandas.test_pandas_map",
        "pyspark.sql.tests.pandas.test_pandas_udf",
        "pyspark.sql.tests.pandas.test_pandas_udf_grouped_agg",
        "pyspark.sql.tests.pandas.test_pandas_udf_scalar",
        "pyspark.sql.tests.pandas.test_pipelined_udf",
        "pyspark.sql.tests.pandas.test_pandas_udf_typehints",
        "pyspark.sql.tests.pandas.test_pandas_udf_typehints_with_future_annotations",
        "pyspark.sql.tests.pandas.test_pandas_udf_window",
        "pyspark.sql.tests.pandas.test_pandas_sqlmetrics",
        "pyspark.sql.tests.pandas.test_converter",
        "pyspark.sql.tests.test_python_datasource",
        "pyspark.sql.tests.test_readwriter",
        "pyspark.sql.tests.test_serde",
        "pyspark.sql.tests.test_session",
        "pyspark.sql.tests.test_nearest_by_join",
        "pyspark.sql.tests.test_zip",
        "pyspark.sql.tests.test_subquery",
        "pyspark.sql.tests.test_types",
        "pyspark.sql.tests.test_geo_utils",
        "pyspark.sql.tests.test_geographytype",
        "pyspark.sql.tests.test_filetype",
        "pyspark.sql.tests.test_geometrytype",
        "pyspark.sql.tests.test_python_worker_env",
        "pyspark.sql.tests.test_udf",
        "pyspark.sql.tests.test_udf_combinations",
        "pyspark.sql.tests.test_udf_in_higher_order_function",
        "pyspark.sql.tests.test_udf_profiler",
        "pyspark.sql.tests.test_udf_transpile_hypothesis",
        "pyspark.sql.tests.test_udf_transpile_parity",
        "pyspark.sql.tests.test_udf_transpile_unit",
        "pyspark.sql.tests.test_unified_udf",
        "pyspark.sql.tests.test_udtf",
        "pyspark.sql.tests.test_tvf",
        "pyspark.sql.tests.test_utils",
        "pyspark.sql.tests.test_resources",
        "pyspark.sql.tests.plot.test_frame_plot",
        "pyspark.sql.tests.plot.test_frame_plot_plotly",
        "pyspark.sql.tests.test_connect_compatibility",
        "pyspark.sql.tests.coercion.test_pandas_udf_input_type",
        "pyspark.sql.tests.coercion.test_python_udf_input_type",
        "pyspark.sql.tests.coercion.test_pandas_udf_return_type",
        "pyspark.sql.tests.coercion.test_python_udf_return_type",
        "pyspark.sql.tests.df_golden.inputs.test_group_by",
        "pyspark.sql.tests.df_golden.test_df_golden_framework",
    ],
)

pyspark_testing = Module(
    name="pyspark-testing",
    dependencies=[pyspark_core, pyspark_sql],
    source_file_regexes=["python/pyspark/testing"],
    python_test_goals=[
        # doctests
        "pyspark.testing.utils",
        "pyspark.testing.pandasutils",
        # unittests
        "pyspark.testing.tests.test_changed_files",
        "pyspark.testing.tests.test_fail",
        "pyspark.testing.tests.test_fail_in_set_up_class",
        "pyspark.testing.tests.test_no_tests",
        "pyspark.testing.tests.test_pass_all",
        "pyspark.testing.tests.test_skip_all",
        "pyspark.testing.tests.test_skip_class",
        "pyspark.testing.tests.test_skip_set_up_class",
    ],
)

pyspark_resource = Module(
    name="pyspark-resource",
    dependencies=[pyspark_core],
    source_file_regexes=["python/pyspark/resource"],
    python_test_goals=[
        # doctests
        "pyspark.resource.profile",
        # unittests
        "pyspark.resource.tests.test_resources",
        "pyspark.resource.tests.test_connect_resources",
    ],
)


pyspark_streaming = Module(
    name="pyspark-streaming",
    dependencies=[pyspark_core, streaming, streaming_kinesis_asl],
    source_file_regexes=["python/pyspark/streaming"],
    python_test_goals=[
        # doctests
        "pyspark.streaming.util",
        # unittests
        "pyspark.streaming.tests.test_context",
        "pyspark.streaming.tests.test_dstream",
        "pyspark.streaming.tests.test_kinesis",
        "pyspark.streaming.tests.test_listener",
    ],
)


pyspark_structured_streaming = Module(
    name="pyspark-structured-streaming",
    dependencies=[pyspark_core, pyspark_streaming, pyspark_sql, sql_kafka],
    source_file_regexes=[
        "python/pyspark/sql/streaming",
        "python/pyspark/sql/pandas",
        "python/pyspark/sql/worker",
        # Tested by pyspark.sql.tests.test_python_datasource_lookup.
        "examples/src/main/python/sql/streaming/structured_python_lookup_join.py",
    ],
    python_test_goals=[
        # doctests
        "pyspark.sql.streaming.query",
        "pyspark.sql.streaming.readwriter",
        "pyspark.sql.streaming.listener",
        # unittests
        "pyspark.sql.tests.test_python_streaming_datasource",
        "pyspark.sql.tests.test_python_datasource_lookup",
        "pyspark.sql.tests.streaming.test_streaming",
        "pyspark.sql.tests.streaming.test_streaming_foreach",
        "pyspark.sql.tests.streaming.test_streaming_foreach_batch",
        "pyspark.sql.tests.streaming.test_streaming_kafka_rtm",
        "pyspark.sql.tests.streaming.test_streaming_listener",
        "pyspark.sql.tests.streaming.test_streaming_offline_state_repartition",
        "pyspark.sql.tests.streaming.test_streaming_query_validation",
        "pyspark.sql.tests.pandas.test_pandas_grouped_map_with_state",
        "pyspark.sql.tests.pandas.streaming.test_pandas_transform_with_state",
        "pyspark.sql.tests.pandas.streaming.test_pandas_transform_with_state_checkpoint_v2",
        "pyspark.sql.tests.pandas.streaming.test_pandas_transform_with_state_state_variable",
        "pyspark.sql.tests.pandas.streaming.test_pandas_transform_with_state_state_variable_checkpoint_v2",
        "pyspark.sql.tests.pandas.streaming.test_transform_with_state",
        "pyspark.sql.tests.pandas.streaming.test_transform_with_state_checkpoint_v2",
        "pyspark.sql.tests.pandas.streaming.test_transform_with_state_state_variable",
        "pyspark.sql.tests.pandas.streaming.test_transform_with_state_state_variable_checkpoint_v2",
        "pyspark.sql.tests.pandas.streaming.test_tws_tester",
    ],
)

pyspark_mllib = Module(
    name="pyspark-mllib",
    dependencies=[pyspark_core, pyspark_streaming, pyspark_sql, mllib],
    source_file_regexes=["python/pyspark/mllib"],
    python_test_goals=[
        # doctests
        "pyspark.mllib.classification",
        "pyspark.mllib.clustering",
        "pyspark.mllib.evaluation",
        "pyspark.mllib.feature",
        "pyspark.mllib.fpm",
        "pyspark.mllib.linalg.__init__",
        "pyspark.mllib.linalg.distributed",
        "pyspark.mllib.random",
        "pyspark.mllib.recommendation",
        "pyspark.mllib.regression",
        "pyspark.mllib.stat._statistics",
        "pyspark.mllib.stat.KernelDensity",
        "pyspark.mllib.tree",
        "pyspark.mllib.util",
        # unittests
        "pyspark.mllib.tests.test_algorithms",
        "pyspark.mllib.tests.test_feature",
        "pyspark.mllib.tests.test_linalg",
        "pyspark.mllib.tests.test_stat",
        "pyspark.mllib.tests.test_streaming_algorithms",
        "pyspark.mllib.tests.test_util",
    ],
)


pyspark_ml = Module(
    name="pyspark-ml",
    dependencies=[pyspark_core, pyspark_mllib],
    source_file_regexes=["python/pyspark/ml/"],
    python_test_goals=[
        # doctests
        "pyspark.ml.classification",
        "pyspark.ml.clustering",
        "pyspark.ml.evaluation",
        "pyspark.ml.feature",
        "pyspark.ml.fpm",
        "pyspark.ml.functions",
        "pyspark.ml.image",
        "pyspark.ml.linalg.__init__",
        "pyspark.ml.recommendation",
        "pyspark.ml.regression",
        "pyspark.ml.stat",
        "pyspark.ml.tuning",
        # unittests
        "pyspark.ml.tests.test_algorithms",
        "pyspark.ml.tests.test_als",
        "pyspark.ml.tests.test_fpm",
        "pyspark.ml.tests.test_base",
        "pyspark.ml.tests.test_evaluation",
        "pyspark.ml.tests.test_feature",
        "pyspark.ml.tests.test_functions",
        "pyspark.ml.tests.test_image",
        "pyspark.ml.tests.test_linalg",
        "pyspark.ml.tests.test_model_cache",
        "pyspark.ml.tests.test_param",
        "pyspark.ml.tests.test_persistence",
        "pyspark.ml.tests.test_pipeline",
        "pyspark.ml.tests.test_tuning",
        "pyspark.ml.tests.test_ovr",
        "pyspark.ml.tests.test_stat",
        "pyspark.ml.tests.test_training_summary",
        "pyspark.ml.tests.tuning.test_tuning",
        "pyspark.ml.tests.tuning.test_cv_io_basic",
        "pyspark.ml.tests.tuning.test_cv_io_nested",
        "pyspark.ml.tests.tuning.test_cv_io_pipeline",
        "pyspark.ml.tests.tuning.test_tvs_io_basic",
        "pyspark.ml.tests.tuning.test_tvs_io_nested",
        "pyspark.ml.tests.tuning.test_tvs_io_pipeline",
        "pyspark.ml.tests.test_dl_util",
        "pyspark.ml.tests.test_util",
        "pyspark.ml.tests.test_wrapper",
        "pyspark.ml.torch.tests.test_distributor",
        "pyspark.ml.torch.tests.test_log_communication",
        "pyspark.ml.torch.tests.test_data_loader",
        "pyspark.ml.deepspeed.tests.test_deepspeed_distributor",
        "pyspark.ml.tests.connect.test_legacy_mode_summarizer",
        "pyspark.ml.tests.connect.test_legacy_mode_evaluation",
        "pyspark.ml.tests.connect.test_legacy_mode_feature",
        "pyspark.ml.tests.connect.test_legacy_mode_classification",
        "pyspark.ml.tests.connect.test_legacy_mode_pipeline",
        "pyspark.ml.tests.connect.test_legacy_mode_tuning",
        "pyspark.ml.tests.test_classification",
        "pyspark.ml.tests.test_regression",
        "pyspark.ml.tests.test_clustering",
    ],
)

pyspark_periodic = Module(
    name="pyspark-periodic",
    dependencies=[pyspark_base],
    source_file_regexes=[
        # This module contains tests that are not sensitive to pyspark code changes.
        # We run these on scheduled CIs and pre-merge CIs, not post-merge CIs.
        # Any changes in python/ should trigger this module
        "python/",
    ],
    python_test_goals=[
        "pyspark.tests.test_import_spark",
        "pyspark.tests.test_install_spark",
        # unittests for upstream projects
        "pyspark.tests.upstream.numpy.test_numpy_ufunc_type_coercion",
        "pyspark.tests.upstream.pandas.test_pandas_api_types",
        "pyspark.tests.upstream.pandas.test_pandas_series_astype",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_array_cast",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_array_from_pandas_default",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_array_from_pandas_non_default",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_array_type_inference",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_arrow_to_pandas_default",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_arrow_to_pandas_non_default",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_dataframe_from_pandas",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_ignore_timezone",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_scalar_type_coercion",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_scalar_type_inference",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_table_cast",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_table_to_pandas",
        "pyspark.tests.upstream.pyarrow.test_pyarrow_type_coercion",
    ],
)

pyspark_pandas = Module(
    name="pyspark-pandas",
    dependencies=[pyspark_core, pyspark_sql],
    source_file_regexes=["python/pyspark/pandas/"],
    python_test_goals=[
        # doctests
        "pyspark.pandas.accessors",
        "pyspark.pandas.base",
        "pyspark.pandas.categorical",
        "pyspark.pandas.config",
        "pyspark.pandas.datetimes",
        "pyspark.pandas.exceptions",
        "pyspark.pandas.extensions",
        "pyspark.pandas.groupby",
        "pyspark.pandas.indexing",
        "pyspark.pandas.internal",
        "pyspark.pandas.mlflow",
        "pyspark.pandas.namespace",
        "pyspark.pandas.numpy_compat",
        "pyspark.pandas.sql_processor",
        "pyspark.pandas.sql_formatter",
        "pyspark.pandas.strings",
        "pyspark.pandas.supported_api_gen",
        "pyspark.pandas.utils",
        "pyspark.pandas.window",
        "pyspark.pandas.indexes.base",
        "pyspark.pandas.indexes.category",
        "pyspark.pandas.indexes.datetimes",
        "pyspark.pandas.indexes.timedelta",
        "pyspark.pandas.indexes.multi",
        "pyspark.pandas.spark.accessors",
        "pyspark.pandas.spark.utils",
        "pyspark.pandas.typedef.typehints",
        # unittests
        "pyspark.pandas.tests.test_arrow_interface",
        "pyspark.pandas.tests.test_categorical",
        "pyspark.pandas.tests.test_config",
        "pyspark.pandas.tests.test_extension",
        "pyspark.pandas.tests.test_frame_spark",
        "pyspark.pandas.tests.test_generic_functions",
        "pyspark.pandas.tests.test_indexops_spark",
        "pyspark.pandas.tests.test_internal",
        "pyspark.pandas.tests.test_namespace",
        "pyspark.pandas.tests.test_numpy_compat",
        "pyspark.pandas.tests.test_repr",
        "pyspark.pandas.tests.test_spark_functions",
        "pyspark.pandas.tests.test_scalars",
        "pyspark.pandas.tests.test_sql",
        "pyspark.pandas.tests.test_typedef",
        "pyspark.pandas.tests.test_utils",
        "pyspark.pandas.tests.computation.test_any_all",
        "pyspark.pandas.tests.computation.test_apply_func",
        "pyspark.pandas.tests.computation.test_binary_ops",
        "pyspark.pandas.tests.computation.test_combine",
        "pyspark.pandas.tests.computation.test_compute",
        "pyspark.pandas.tests.computation.test_corr",
        "pyspark.pandas.tests.computation.test_corrwith",
        "pyspark.pandas.tests.computation.test_cov",
        "pyspark.pandas.tests.computation.test_cumulative",
        "pyspark.pandas.tests.computation.test_describe",
        "pyspark.pandas.tests.computation.test_eval",
        "pyspark.pandas.tests.computation.test_idxmax_idxmin",
        "pyspark.pandas.tests.computation.test_melt",
        "pyspark.pandas.tests.computation.test_missing_data",
        "pyspark.pandas.tests.computation.test_pivot",
        "pyspark.pandas.tests.computation.test_pivot_table",
        "pyspark.pandas.tests.computation.test_pivot_table_adv",
        "pyspark.pandas.tests.computation.test_pivot_table_multi_idx",
        "pyspark.pandas.tests.computation.test_pivot_table_multi_idx_adv",
        "pyspark.pandas.tests.computation.test_stats",
        "pyspark.pandas.tests.data_type_ops.test_as_type",
        "pyspark.pandas.tests.data_type_ops.test_base",
        "pyspark.pandas.tests.data_type_ops.test_binary_ops",
        "pyspark.pandas.tests.data_type_ops.test_boolean_ops",
        "pyspark.pandas.tests.data_type_ops.test_categorical_ops",
        "pyspark.pandas.tests.data_type_ops.test_complex_ops",
        "pyspark.pandas.tests.data_type_ops.test_date_ops",
        "pyspark.pandas.tests.data_type_ops.test_datetime_ops",
        "pyspark.pandas.tests.data_type_ops.test_null_ops",
        "pyspark.pandas.tests.data_type_ops.test_num_ops",
        "pyspark.pandas.tests.data_type_ops.test_num_ops_integral_ext",
        "pyspark.pandas.tests.data_type_ops.test_num_ops_integral_ext_astype_cmp",
        "pyspark.pandas.tests.data_type_ops.test_num_ops_fractional_ext",
        "pyspark.pandas.tests.data_type_ops.test_num_ops_fractional_ext_astype_cmp",
        "pyspark.pandas.tests.data_type_ops.test_num_arithmetic",
        "pyspark.pandas.tests.data_type_ops.test_num_mod",
        "pyspark.pandas.tests.data_type_ops.test_num_mul_div",
        "pyspark.pandas.tests.data_type_ops.test_num_pow",
        "pyspark.pandas.tests.data_type_ops.test_num_reverse",
        "pyspark.pandas.tests.data_type_ops.test_string_ops",
        "pyspark.pandas.tests.data_type_ops.test_udt_ops",
        "pyspark.pandas.tests.data_type_ops.test_timedelta_ops",
        "pyspark.pandas.tests.plot.test_frame_plot",
        "pyspark.pandas.tests.plot.test_frame_plot_matplotlib",
        "pyspark.pandas.tests.plot.test_frame_plot_plotly",
        "pyspark.pandas.tests.plot.test_series_plot",
        "pyspark.pandas.tests.plot.test_series_plot_matplotlib",
        "pyspark.pandas.tests.plot.test_series_plot_plotly",
        "pyspark.pandas.tests.frame.test_interpolate",
        "pyspark.pandas.tests.frame.test_interpolate_error",
        "pyspark.pandas.tests.frame.test_attrs",
        "pyspark.pandas.tests.frame.test_axis",
        "pyspark.pandas.tests.frame.test_constructor",
        "pyspark.pandas.tests.frame.test_conversion",
        "pyspark.pandas.tests.frame.test_reindexing",
        "pyspark.pandas.tests.frame.test_reshaping",
        "pyspark.pandas.tests.frame.test_spark",
        "pyspark.pandas.tests.frame.test_take",
        "pyspark.pandas.tests.frame.test_take_adv",
        "pyspark.pandas.tests.frame.test_time_series",
        "pyspark.pandas.tests.frame.test_truncate",
        "pyspark.pandas.tests.series.test_interpolate",
        "pyspark.pandas.tests.series.test_datetime",
        "pyspark.pandas.tests.series.test_string_ops_adv",
        "pyspark.pandas.tests.series.test_string_ops_basic",
        "pyspark.pandas.tests.series.test_all_any",
        "pyspark.pandas.tests.series.test_arg_ops",
        "pyspark.pandas.tests.series.test_as_of",
        "pyspark.pandas.tests.series.test_as_type",
        "pyspark.pandas.tests.series.test_compute",
        "pyspark.pandas.tests.series.test_conversion",
        "pyspark.pandas.tests.series.test_cumulative",
        "pyspark.pandas.tests.series.test_index",
        "pyspark.pandas.tests.series.test_missing_data",
        "pyspark.pandas.tests.series.test_series",
        "pyspark.pandas.tests.series.test_sort",
        "pyspark.pandas.tests.series.test_stat",
        "pyspark.pandas.tests.resample.test_on",
        "pyspark.pandas.tests.resample.test_error",
        "pyspark.pandas.tests.resample.test_frame",
        "pyspark.pandas.tests.resample.test_missing",
        "pyspark.pandas.tests.resample.test_series",
        "pyspark.pandas.tests.resample.test_timezone",
        "pyspark.pandas.tests.reshape.test_get_dummies",
        "pyspark.pandas.tests.reshape.test_get_dummies_kwargs",
        "pyspark.pandas.tests.reshape.test_get_dummies_multiindex",
        "pyspark.pandas.tests.reshape.test_get_dummies_object",
        "pyspark.pandas.tests.reshape.test_get_dummies_prefix",
        "pyspark.pandas.tests.reshape.test_merge_asof",
        "pyspark.pandas.tests.window.test_expanding",
        "pyspark.pandas.tests.window.test_expanding_adv",
        "pyspark.pandas.tests.window.test_expanding_error",
        "pyspark.pandas.tests.window.test_groupby_expanding",
        "pyspark.pandas.tests.window.test_groupby_expanding_adv",
        "pyspark.pandas.tests.window.test_ewm_error",
        "pyspark.pandas.tests.window.test_ewm_mean",
        "pyspark.pandas.tests.window.test_groupby_ewm_mean",
        "pyspark.pandas.tests.window.test_missing",
        "pyspark.pandas.tests.window.test_rolling",
        "pyspark.pandas.tests.window.test_rolling_adv",
        "pyspark.pandas.tests.window.test_rolling_count",
        "pyspark.pandas.tests.window.test_rolling_error",
        "pyspark.pandas.tests.window.test_groupby_rolling",
        "pyspark.pandas.tests.window.test_groupby_rolling_adv",
        "pyspark.pandas.tests.window.test_groupby_rolling_count",
        "pyspark.pandas.tests.io.test_io",
        "pyspark.pandas.tests.io.test_csv",
        "pyspark.pandas.tests.io.test_feather",
        "pyspark.pandas.tests.io.test_stata",
        "pyspark.pandas.tests.io.test_dataframe_conversion",
        "pyspark.pandas.tests.io.test_dataframe_spark_io",
        "pyspark.pandas.tests.io.test_series_conversion",
        # fallback
        "pyspark.pandas.tests.frame.test_asfreq",
        "pyspark.pandas.tests.frame.test_asof",
        "pyspark.pandas.tests.frame.test_combine",
    ],
)

pyspark_pandas_slow = Module(
    name="pyspark-pandas-slow",
    dependencies=[pyspark_core, pyspark_sql],
    source_file_regexes=["python/pyspark/pandas/"],
    python_test_goals=[
        # doctests
        "pyspark.pandas.frame",
        "pyspark.pandas.generic",
        "pyspark.pandas.series",
        # unittests
        "pyspark.pandas.tests.indexes.test_default",
        "pyspark.pandas.tests.indexes.test_category",
        "pyspark.pandas.tests.indexes.test_timedelta",
        "pyspark.pandas.tests.indexes.test_basic",
        "pyspark.pandas.tests.indexes.test_getattr",
        "pyspark.pandas.tests.indexes.test_name",
        "pyspark.pandas.tests.indexes.test_conversion",
        "pyspark.pandas.tests.indexes.test_drop",
        "pyspark.pandas.tests.indexes.test_level",
        "pyspark.pandas.tests.indexes.test_missing",
        "pyspark.pandas.tests.indexes.test_repeat",
        "pyspark.pandas.tests.indexes.test_sort",
        "pyspark.pandas.tests.indexes.test_stat",
        "pyspark.pandas.tests.indexes.test_symmetric_diff",
        "pyspark.pandas.tests.indexes.test_take",
        "pyspark.pandas.tests.indexes.test_unique",
        "pyspark.pandas.tests.indexes.test_asof",
        "pyspark.pandas.tests.indexes.test_astype",
        "pyspark.pandas.tests.indexes.test_delete",
        "pyspark.pandas.tests.indexes.test_diff",
        "pyspark.pandas.tests.indexes.test_insert",
        "pyspark.pandas.tests.indexes.test_map",
        "pyspark.pandas.tests.indexes.test_append",
        "pyspark.pandas.tests.indexes.test_intersection",
        "pyspark.pandas.tests.indexes.test_monotonic",
        "pyspark.pandas.tests.indexes.test_union",
        "pyspark.pandas.tests.indexes.test_datetime",
        "pyspark.pandas.tests.indexes.test_datetime_at",
        "pyspark.pandas.tests.indexes.test_datetime_between",
        "pyspark.pandas.tests.indexes.test_datetime_ceil",
        "pyspark.pandas.tests.indexes.test_datetime_floor",
        "pyspark.pandas.tests.indexes.test_datetime_iso",
        "pyspark.pandas.tests.indexes.test_datetime_map",
        "pyspark.pandas.tests.indexes.test_datetime_property",
        "pyspark.pandas.tests.indexes.test_datetime_round",
        "pyspark.pandas.tests.indexes.test_align",
        "pyspark.pandas.tests.indexes.test_indexing",
        "pyspark.pandas.tests.indexes.test_indexing_adv",
        "pyspark.pandas.tests.indexes.test_indexing_basic",
        "pyspark.pandas.tests.indexes.test_indexing_iloc",
        "pyspark.pandas.tests.indexes.test_indexing_loc",
        "pyspark.pandas.tests.indexes.test_indexing_loc_2d",
        "pyspark.pandas.tests.indexes.test_indexing_loc_multi_idx",
        "pyspark.pandas.tests.indexes.test_reindex",
        "pyspark.pandas.tests.indexes.test_rename",
        "pyspark.pandas.tests.indexes.test_reset_index",
        "pyspark.pandas.tests.groupby.test_aggregate",
        "pyspark.pandas.tests.groupby.test_apply_func",
        "pyspark.pandas.tests.groupby.test_corr",
        "pyspark.pandas.tests.groupby.test_cov",
        "pyspark.pandas.tests.groupby.test_cumulative",
        "pyspark.pandas.tests.groupby.test_describe",
        "pyspark.pandas.tests.groupby.test_groupby",
        "pyspark.pandas.tests.groupby.test_grouping",
        "pyspark.pandas.tests.groupby.test_head_tail",
        "pyspark.pandas.tests.groupby.test_index",
        "pyspark.pandas.tests.groupby.test_missing",
        "pyspark.pandas.tests.groupby.test_missing_data",
        "pyspark.pandas.tests.groupby.test_nlargest_nsmallest",
        "pyspark.pandas.tests.groupby.test_raises",
        "pyspark.pandas.tests.groupby.test_rank",
        "pyspark.pandas.tests.groupby.test_size",
        "pyspark.pandas.tests.groupby.test_split_apply",
        "pyspark.pandas.tests.groupby.test_split_apply_count",
        "pyspark.pandas.tests.groupby.test_split_apply_mean",
        "pyspark.pandas.tests.groupby.test_split_apply_first",
        "pyspark.pandas.tests.groupby.test_split_apply_last",
        "pyspark.pandas.tests.groupby.test_split_apply_min_max",
        "pyspark.pandas.tests.groupby.test_split_apply_skew",
        "pyspark.pandas.tests.groupby.test_split_apply_std",
        "pyspark.pandas.tests.groupby.test_split_apply_var",
        "pyspark.pandas.tests.groupby.test_stat",
        "pyspark.pandas.tests.groupby.test_stat_adv",
        "pyspark.pandas.tests.groupby.test_stat_ddof",
        "pyspark.pandas.tests.groupby.test_stat_func",
        "pyspark.pandas.tests.groupby.test_stat_median",
        "pyspark.pandas.tests.groupby.test_stat_prod",
        "pyspark.pandas.tests.groupby.test_value_counts",
        "pyspark.pandas.tests.diff_frames_ops.test_align",
        "pyspark.pandas.tests.diff_frames_ops.test_arithmetic",
        "pyspark.pandas.tests.diff_frames_ops.test_arithmetic_ext",
        "pyspark.pandas.tests.diff_frames_ops.test_arithmetic_ext_float",
        "pyspark.pandas.tests.diff_frames_ops.test_arithmetic_chain",
        "pyspark.pandas.tests.diff_frames_ops.test_arithmetic_chain_ext",
        "pyspark.pandas.tests.diff_frames_ops.test_arithmetic_chain_ext_float",
        "pyspark.pandas.tests.diff_frames_ops.test_assign_frame",
        "pyspark.pandas.tests.diff_frames_ops.test_assign_series",
        "pyspark.pandas.tests.diff_frames_ops.test_basic",
        "pyspark.pandas.tests.diff_frames_ops.test_bitwise",
        "pyspark.pandas.tests.diff_frames_ops.test_combine_first",
        "pyspark.pandas.tests.diff_frames_ops.test_compare_series",
        "pyspark.pandas.tests.diff_frames_ops.test_concat_inner",
        "pyspark.pandas.tests.diff_frames_ops.test_concat_outer",
        "pyspark.pandas.tests.diff_frames_ops.test_basic_slow",
        "pyspark.pandas.tests.diff_frames_ops.test_cov",
        "pyspark.pandas.tests.diff_frames_ops.test_corrwith",
        "pyspark.pandas.tests.diff_frames_ops.test_dot_frame",
        "pyspark.pandas.tests.diff_frames_ops.test_dot_series",
        "pyspark.pandas.tests.diff_frames_ops.test_error",
        "pyspark.pandas.tests.diff_frames_ops.test_index",
        "pyspark.pandas.tests.diff_frames_ops.test_series",
        "pyspark.pandas.tests.diff_frames_ops.test_setitem_frame",
        "pyspark.pandas.tests.diff_frames_ops.test_setitem_series",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_aggregate",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_apply",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_cumulative",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_diff",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_diff_len",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_fillna",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_filter",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_shift",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_split_apply_combine",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_transform",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_expanding",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_expanding_adv",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_expanding_count",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_rolling",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_rolling_adv",
        "pyspark.pandas.tests.diff_frames_ops.test_groupby_rolling_count",
    ],
)

pyspark_connect = Module(
    name="pyspark-connect",
    dependencies=[pyspark_sql, connect],
    source_file_regexes=[
        "python/pyspark/sql/connect",
        "sbin/start-connect-server.sh",
    ],
    python_test_goals=[
        # sql doctests
        "pyspark.sql.connect.catalog",
        "pyspark.sql.connect.conf",
        "pyspark.sql.connect.group",
        "pyspark.sql.connect.session",
        "pyspark.sql.connect.window",
        "pyspark.sql.connect.column",
        "pyspark.sql.connect.merge",
        "pyspark.sql.connect.readwriter",
        "pyspark.sql.connect.dataframe",
        "pyspark.sql.connect.functions.builtin",
        "pyspark.sql.connect.functions.partitioning",
        "pyspark.sql.connect.observation",
        "pyspark.sql.connect.avro.functions",
        "pyspark.sql.connect.protobuf.functions",
        "pyspark.sql.connect.streaming.readwriter",
        "pyspark.sql.connect.streaming.query",
        "pyspark.sql.connect.tvf",
        # sql unittests
        "pyspark.sql.tests.connect.test_connect_plan",
        "pyspark.sql.tests.connect.test_connect_basic",
        "pyspark.sql.tests.connect.test_connect_dataframe_property",
        "pyspark.sql.tests.connect.test_connect_channel",
        "pyspark.sql.tests.connect.test_connect_clone_session",
        "pyspark.sql.tests.connect.test_parity_python_worker_env",
        "pyspark.sql.tests.connect.test_connect_error",
        "pyspark.sql.tests.connect.test_connect_function",
        "pyspark.sql.tests.connect.test_connect_collection",
        "pyspark.sql.tests.connect.test_connect_column",
        "pyspark.sql.tests.connect.test_connect_dataframe_creation",
        "pyspark.sql.tests.connect.test_connect_readwriter",
        "pyspark.sql.tests.connect.test_connect_retry",
        "pyspark.sql.tests.connect.test_connect_session",
        "pyspark.sql.tests.connect.test_connect_local_server",
        "pyspark.sql.tests.connect.test_connect_local_server_pool",
        "pyspark.sql.tests.connect.test_connect_stat",
        "pyspark.sql.tests.connect.test_parity_geographytype",
        "pyspark.sql.tests.connect.test_parity_filetype",
        "pyspark.sql.tests.connect.test_parity_geometrytype",
        "pyspark.sql.tests.connect.test_parity_datasources",
        "pyspark.sql.tests.connect.test_parity_errors",
        "pyspark.sql.tests.connect.test_connect_context",
        "pyspark.sql.tests.connect.test_parity_sql_context",
        "pyspark.sql.tests.connect.test_parity_catalog",
        "pyspark.sql.tests.connect.test_parity_conf",
        "pyspark.sql.tests.connect.test_parity_serde",
        "pyspark.sql.tests.connect.test_parity_functions",
        "pyspark.sql.tests.connect.test_parity_group",
        "pyspark.sql.tests.connect.test_parity_sql",
        "pyspark.sql.tests.connect.test_parity_job_cancellation",
        "pyspark.sql.tests.connect.test_parity_dataframe",
        "pyspark.sql.tests.connect.test_parity_dataframe_query_context",
        "pyspark.sql.tests.connect.test_parity_collection",
        "pyspark.sql.tests.connect.test_parity_dataframe_creation",
        "pyspark.sql.tests.connect.test_parity_observation",
        "pyspark.sql.tests.connect.test_parity_repartition",
        "pyspark.sql.tests.connect.test_parity_stat",
        "pyspark.sql.tests.connect.test_parity_nearest_by_join",
        "pyspark.sql.tests.connect.test_parity_zip",
        "pyspark.sql.tests.connect.test_parity_subquery",
        "pyspark.sql.tests.connect.test_parity_types",
        "pyspark.sql.tests.connect.test_parity_py_builtin_functions",
        "pyspark.sql.tests.connect.test_parity_column",
        "pyspark.sql.tests.connect.test_parity_readwriter",
        "pyspark.sql.tests.connect.test_parity_udf",
        "pyspark.sql.tests.connect.test_parity_udf_in_higher_order_function",
        "pyspark.sql.tests.connect.test_parity_udf_combinations",
        "pyspark.sql.tests.connect.test_parity_udf_profiler",
        "pyspark.sql.tests.connect.test_parity_unified_udf",
        "pyspark.sql.tests.connect.test_parity_memory_profiler",
        "pyspark.sql.tests.connect.test_parity_udtf",
        "pyspark.sql.tests.connect.test_parity_tvf",
        "pyspark.sql.tests.connect.test_parity_python_datasource",
        "pyspark.sql.tests.connect.test_parity_frame_plot",
        "pyspark.sql.tests.connect.test_parity_frame_plot_plotly",
        "pyspark.sql.tests.connect.test_parity_utils",
        "pyspark.sql.tests.connect.client.test_artifact",
        "pyspark.sql.tests.connect.client.test_artifact_localcluster",
        "pyspark.sql.tests.connect.client.test_client",
        "pyspark.sql.tests.connect.client.test_client_call_stack_trace",
        "pyspark.sql.tests.connect.client.test_client_retries",
        "pyspark.sql.tests.connect.client.test_reattach",
        "pyspark.sql.tests.connect.test_parity_resources",
        "pyspark.sql.tests.connect.shell.test_progress",
        "pyspark.sql.tests.connect.test_df_debug",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_map",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_grouped_map",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_cogrouped_map",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_cogrouped_map_misc",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_python_aggregator",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_python_udf",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_udf",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_udf_scalar",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_udf_grouped_agg",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_udf_window",
        "pyspark.sql.tests.connect.arrow.test_parity_arrow_udtf",
        "pyspark.sql.tests.connect.pandas.test_parity_pandas_map",
        "pyspark.sql.tests.connect.pandas.test_parity_pandas_grouped_map",
        "pyspark.sql.tests.connect.pandas.test_parity_pandas_cogrouped_map",
        "pyspark.sql.tests.connect.pandas.test_parity_pandas_cogrouped_map_misc",
        "pyspark.sql.tests.connect.pandas.test_parity_pandas_udf",
        "pyspark.sql.tests.connect.pandas.test_parity_pandas_udf_scalar",
        "pyspark.sql.tests.connect.pandas.test_parity_pandas_udf_grouped_agg",
        "pyspark.sql.tests.connect.pandas.test_parity_pandas_udf_window",
    ],
)

pyspark_structured_streaming_connect = Module(
    name="pyspark-structured-streaming-connect",
    dependencies=[pyspark_connect, pyspark_structured_streaming],
    source_file_regexes=[
        "python/pyspark/sql/connect",
    ],
    python_test_goals=[
        # unittests
        "pyspark.sql.tests.connect.test_parity_python_streaming_datasource",
        "pyspark.sql.tests.connect.test_parity_python_datasource_lookup",
        "pyspark.sql.tests.connect.streaming.test_listener",
        "pyspark.sql.tests.connect.streaming.test_parity_streaming",
        "pyspark.sql.tests.connect.streaming.test_parity_listener",
        "pyspark.sql.tests.connect.streaming.test_parity_foreach",
        "pyspark.sql.tests.connect.streaming.test_parity_foreach_batch",
        "pyspark.sql.tests.connect.pandas.streaming.test_parity_pandas_grouped_map_with_state",
        "pyspark.sql.tests.connect.pandas.streaming.test_parity_pandas_transform_with_state",
        "pyspark.sql.tests.connect.pandas.streaming.test_parity_pandas_transform_with_state_state_variable",
        "pyspark.sql.tests.connect.pandas.streaming.test_parity_transform_with_state",
        "pyspark.sql.tests.connect.pandas.streaming.test_parity_transform_with_state_state_variable",
    ],
)


pyspark_ml_connect = Module(
    name="pyspark-ml-connect",
    dependencies=[pyspark_connect, pyspark_ml],
    source_file_regexes=[
        "python/pyspark/ml/connect",
    ],
    python_test_goals=[
        # ml doctests
        "pyspark.ml.connect.functions",
        # ml unittests
        "pyspark.ml.tests.connect.test_connect_cache",
        "pyspark.ml.tests.connect.test_connect_function",
        "pyspark.ml.tests.connect.test_parity_torch_distributor",
        "pyspark.ml.tests.connect.test_parity_torch_data_loader",
        "pyspark.ml.tests.connect.test_connect_summarizer",
        "pyspark.ml.tests.connect.test_connect_evaluation",
        "pyspark.ml.tests.connect.test_connect_feature",
        "pyspark.ml.tests.connect.test_connect_classification",
        "pyspark.ml.tests.connect.test_connect_pipeline",
        "pyspark.ml.tests.connect.test_connect_tuning",
        "pyspark.ml.tests.connect.test_connect_model_offloading",
        "pyspark.ml.tests.connect.test_parity_als",
        "pyspark.ml.tests.connect.test_parity_fpm",
        "pyspark.ml.tests.connect.test_parity_classification",
        "pyspark.ml.tests.connect.test_parity_regression",
        "pyspark.ml.tests.connect.test_parity_clustering",
        "pyspark.ml.tests.connect.test_parity_evaluation",
        "pyspark.ml.tests.connect.test_parity_feature",
        "pyspark.ml.tests.connect.test_parity_functions",
        "pyspark.ml.tests.connect.test_parity_pipeline",
        "pyspark.ml.tests.connect.test_parity_tuning",
        "pyspark.ml.tests.connect.test_parity_ovr",
        "pyspark.ml.tests.connect.test_parity_stat",
    ],
)


pyspark_pandas_connect = Module(
    name="pyspark-pandas-connect",
    dependencies=[pyspark_connect, pyspark_pandas, pyspark_pandas_slow],
    source_file_regexes=[
        "python/pyspark/pandas",
    ],
    python_test_goals=[
        # pandas-on-Spark unittests
        "pyspark.pandas.tests.connect.test_parity_arrow_interface",
        "pyspark.pandas.tests.connect.test_parity_categorical",
        "pyspark.pandas.tests.connect.test_parity_config",
        "pyspark.pandas.tests.connect.test_parity_extension",
        "pyspark.pandas.tests.connect.test_parity_frame_spark",
        "pyspark.pandas.tests.connect.test_parity_generic_functions",
        "pyspark.pandas.tests.connect.test_parity_indexops_spark",
        "pyspark.pandas.tests.connect.test_parity_internal",
        "pyspark.pandas.tests.connect.test_parity_namespace",
        "pyspark.pandas.tests.connect.test_parity_numpy_compat",
        "pyspark.pandas.tests.connect.test_parity_repr",
        "pyspark.pandas.tests.connect.test_parity_scalars",
        "pyspark.pandas.tests.connect.test_parity_spark_functions",
        "pyspark.pandas.tests.connect.test_parity_sql",
        "pyspark.pandas.tests.connect.test_parity_typedef",
        "pyspark.pandas.tests.connect.test_parity_utils",
        "pyspark.pandas.tests.connect.computation.test_parity_any_all",
        "pyspark.pandas.tests.connect.computation.test_parity_apply_func",
        "pyspark.pandas.tests.connect.computation.test_parity_binary_ops",
        "pyspark.pandas.tests.connect.computation.test_parity_combine",
        "pyspark.pandas.tests.connect.computation.test_parity_compute",
        "pyspark.pandas.tests.connect.computation.test_parity_cov",
        "pyspark.pandas.tests.connect.computation.test_parity_corr",
        "pyspark.pandas.tests.connect.computation.test_parity_corrwith",
        "pyspark.pandas.tests.connect.computation.test_parity_cumulative",
        "pyspark.pandas.tests.connect.computation.test_parity_describe",
        "pyspark.pandas.tests.connect.computation.test_parity_eval",
        "pyspark.pandas.tests.connect.computation.test_parity_idxmax_idxmin",
        "pyspark.pandas.tests.connect.computation.test_parity_melt",
        "pyspark.pandas.tests.connect.computation.test_parity_missing_data",
        "pyspark.pandas.tests.connect.computation.test_parity_pivot",
        "pyspark.pandas.tests.connect.computation.test_parity_pivot_table",
        "pyspark.pandas.tests.connect.computation.test_parity_pivot_table_adv",
        "pyspark.pandas.tests.connect.computation.test_parity_pivot_table_multi_idx",
        "pyspark.pandas.tests.connect.computation.test_parity_pivot_table_multi_idx_adv",
        "pyspark.pandas.tests.connect.computation.test_parity_stats",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_as_type",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_base",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_binary_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_boolean_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_categorical_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_complex_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_date_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_datetime_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_null_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_ops_integral_ext",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_ops_integral_ext_astype_cmp",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_ops_fractional_ext",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_ops_fractional_ext_astype_cmp",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_reverse",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_string_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_udt_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_timedelta_ops",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_arithmetic",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_mod",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_mul_div",
        "pyspark.pandas.tests.connect.data_type_ops.test_parity_num_pow",
        "pyspark.pandas.tests.connect.plot.test_parity_frame_plot",
        "pyspark.pandas.tests.connect.plot.test_parity_frame_plot_matplotlib",
        "pyspark.pandas.tests.connect.plot.test_parity_frame_plot_plotly",
        "pyspark.pandas.tests.connect.plot.test_parity_series_plot",
        "pyspark.pandas.tests.connect.plot.test_parity_series_plot_matplotlib",
        "pyspark.pandas.tests.connect.plot.test_parity_series_plot_plotly",
        "pyspark.pandas.tests.connect.frame.test_parity_attrs",
        "pyspark.pandas.tests.connect.frame.test_parity_axis",
        "pyspark.pandas.tests.connect.frame.test_parity_constructor",
        "pyspark.pandas.tests.connect.frame.test_parity_conversion",
        "pyspark.pandas.tests.connect.frame.test_parity_reindexing",
        "pyspark.pandas.tests.connect.frame.test_parity_reshaping",
        "pyspark.pandas.tests.connect.frame.test_parity_spark",
        "pyspark.pandas.tests.connect.frame.test_parity_take",
        "pyspark.pandas.tests.connect.frame.test_parity_take_adv",
        "pyspark.pandas.tests.connect.frame.test_parity_time_series",
        "pyspark.pandas.tests.connect.frame.test_parity_truncate",
        "pyspark.pandas.tests.connect.frame.test_parity_interpolate",
        "pyspark.pandas.tests.connect.frame.test_parity_interpolate_error",
        "pyspark.pandas.tests.connect.series.test_parity_datetime",
        "pyspark.pandas.tests.connect.series.test_parity_string_ops_adv",
        "pyspark.pandas.tests.connect.series.test_parity_string_ops_basic",
        "pyspark.pandas.tests.connect.series.test_parity_all_any",
        "pyspark.pandas.tests.connect.series.test_parity_arg_ops",
        "pyspark.pandas.tests.connect.series.test_parity_as_of",
        "pyspark.pandas.tests.connect.series.test_parity_as_type",
        "pyspark.pandas.tests.connect.series.test_parity_compute",
        "pyspark.pandas.tests.connect.series.test_parity_conversion",
        "pyspark.pandas.tests.connect.series.test_parity_cumulative",
        "pyspark.pandas.tests.connect.series.test_parity_index",
        "pyspark.pandas.tests.connect.series.test_parity_missing_data",
        "pyspark.pandas.tests.connect.series.test_parity_series",
        "pyspark.pandas.tests.connect.series.test_parity_sort",
        "pyspark.pandas.tests.connect.series.test_parity_stat",
        "pyspark.pandas.tests.connect.series.test_parity_interpolate",
        "pyspark.pandas.tests.connect.resample.test_parity_frame",
        "pyspark.pandas.tests.connect.resample.test_parity_series",
        "pyspark.pandas.tests.connect.resample.test_parity_error",
        "pyspark.pandas.tests.connect.resample.test_parity_missing",
        "pyspark.pandas.tests.connect.resample.test_parity_on",
        "pyspark.pandas.tests.connect.resample.test_parity_timezone",
        "pyspark.pandas.tests.connect.reshape.test_parity_get_dummies",
        "pyspark.pandas.tests.connect.reshape.test_parity_get_dummies_kwargs",
        "pyspark.pandas.tests.connect.reshape.test_parity_get_dummies_multiindex",
        "pyspark.pandas.tests.connect.reshape.test_parity_get_dummies_object",
        "pyspark.pandas.tests.connect.reshape.test_parity_get_dummies_prefix",
        "pyspark.pandas.tests.connect.reshape.test_parity_merge_asof",
        "pyspark.pandas.tests.connect.window.test_parity_ewm_error",
        "pyspark.pandas.tests.connect.window.test_parity_ewm_mean",
        "pyspark.pandas.tests.connect.window.test_parity_groupby_ewm_mean",
        "pyspark.pandas.tests.connect.window.test_parity_missing",
        "pyspark.pandas.tests.connect.window.test_parity_rolling",
        "pyspark.pandas.tests.connect.window.test_parity_rolling_adv",
        "pyspark.pandas.tests.connect.window.test_parity_rolling_count",
        "pyspark.pandas.tests.connect.window.test_parity_rolling_error",
        "pyspark.pandas.tests.connect.window.test_parity_groupby_rolling",
        "pyspark.pandas.tests.connect.window.test_parity_groupby_rolling_adv",
        "pyspark.pandas.tests.connect.window.test_parity_groupby_rolling_count",
        "pyspark.pandas.tests.connect.window.test_parity_expanding",
        "pyspark.pandas.tests.connect.window.test_parity_expanding_adv",
        "pyspark.pandas.tests.connect.window.test_parity_expanding_error",
        "pyspark.pandas.tests.connect.window.test_parity_groupby_expanding",
        "pyspark.pandas.tests.connect.window.test_parity_groupby_expanding_adv",
        "pyspark.pandas.tests.connect.io.test_parity_io",
        "pyspark.pandas.tests.connect.io.test_parity_csv",
        "pyspark.pandas.tests.connect.io.test_parity_feather",
        "pyspark.pandas.tests.connect.io.test_parity_stata",
        "pyspark.pandas.tests.connect.io.test_parity_dataframe_conversion",
        "pyspark.pandas.tests.connect.io.test_parity_dataframe_spark_io",
        "pyspark.pandas.tests.connect.io.test_parity_series_conversion",
        # fallback
        "pyspark.pandas.tests.connect.frame.test_parity_asfreq",
        "pyspark.pandas.tests.connect.frame.test_parity_asof",
        "pyspark.pandas.tests.connect.frame.test_parity_combine",
    ],
)

pyspark_pandas_slow_connect = Module(
    name="pyspark-pandas-slow-connect",
    dependencies=[pyspark_connect, pyspark_pandas, pyspark_pandas_slow],
    source_file_regexes=[
        "python/pyspark/pandas",
    ],
    python_test_goals=[
        # pandas-on-Spark unittests
        "pyspark.pandas.tests.connect.indexes.test_parity_default",
        "pyspark.pandas.tests.connect.indexes.test_parity_category",
        "pyspark.pandas.tests.connect.indexes.test_parity_timedelta",
        "pyspark.pandas.tests.connect.indexes.test_parity_basic",
        "pyspark.pandas.tests.connect.indexes.test_parity_getattr",
        "pyspark.pandas.tests.connect.indexes.test_parity_name",
        "pyspark.pandas.tests.connect.indexes.test_parity_conversion",
        "pyspark.pandas.tests.connect.indexes.test_parity_drop",
        "pyspark.pandas.tests.connect.indexes.test_parity_level",
        "pyspark.pandas.tests.connect.indexes.test_parity_missing",
        "pyspark.pandas.tests.connect.indexes.test_parity_repeat",
        "pyspark.pandas.tests.connect.indexes.test_parity_sort",
        "pyspark.pandas.tests.connect.indexes.test_parity_stat",
        "pyspark.pandas.tests.connect.indexes.test_parity_symmetric_diff",
        "pyspark.pandas.tests.connect.indexes.test_parity_take",
        "pyspark.pandas.tests.connect.indexes.test_parity_unique",
        "pyspark.pandas.tests.connect.indexes.test_parity_asof",
        "pyspark.pandas.tests.connect.indexes.test_parity_astype",
        "pyspark.pandas.tests.connect.indexes.test_parity_delete",
        "pyspark.pandas.tests.connect.indexes.test_parity_diff",
        "pyspark.pandas.tests.connect.indexes.test_parity_insert",
        "pyspark.pandas.tests.connect.indexes.test_parity_map",
        "pyspark.pandas.tests.connect.indexes.test_parity_align",
        "pyspark.pandas.tests.connect.indexes.test_parity_indexing",
        "pyspark.pandas.tests.connect.indexes.test_parity_indexing_adv",
        "pyspark.pandas.tests.connect.indexes.test_parity_indexing_basic",
        "pyspark.pandas.tests.connect.indexes.test_parity_indexing_iloc",
        "pyspark.pandas.tests.connect.indexes.test_parity_indexing_loc",
        "pyspark.pandas.tests.connect.indexes.test_parity_indexing_loc_2d",
        "pyspark.pandas.tests.connect.indexes.test_parity_indexing_loc_multi_idx",
        "pyspark.pandas.tests.connect.indexes.test_parity_reindex",
        "pyspark.pandas.tests.connect.indexes.test_parity_rename",
        "pyspark.pandas.tests.connect.indexes.test_parity_reset_index",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime_at",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime_between",
        "pyspark.pandas.tests.connect.indexes.test_parity_append",
        "pyspark.pandas.tests.connect.indexes.test_parity_intersection",
        "pyspark.pandas.tests.connect.indexes.test_parity_monotonic",
        "pyspark.pandas.tests.connect.indexes.test_parity_union",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime_ceil",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime_floor",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime_iso",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime_map",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime_property",
        "pyspark.pandas.tests.connect.indexes.test_parity_datetime_round",
        "pyspark.pandas.tests.connect.groupby.test_parity_stat",
        "pyspark.pandas.tests.connect.groupby.test_parity_stat_adv",
        "pyspark.pandas.tests.connect.groupby.test_parity_stat_ddof",
        "pyspark.pandas.tests.connect.groupby.test_parity_stat_func",
        "pyspark.pandas.tests.connect.groupby.test_parity_stat_median",
        "pyspark.pandas.tests.connect.groupby.test_parity_stat_prod",
        "pyspark.pandas.tests.connect.groupby.test_parity_aggregate",
        "pyspark.pandas.tests.connect.groupby.test_parity_apply_func",
        "pyspark.pandas.tests.connect.groupby.test_parity_corr",
        "pyspark.pandas.tests.connect.groupby.test_parity_cov",
        "pyspark.pandas.tests.connect.groupby.test_parity_cumulative",
        "pyspark.pandas.tests.connect.groupby.test_parity_missing_data",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply_count",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply_first",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply_mean",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply_last",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply_min_max",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply_skew",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply_std",
        "pyspark.pandas.tests.connect.groupby.test_parity_split_apply_var",
        "pyspark.pandas.tests.connect.groupby.test_parity_index",
        "pyspark.pandas.tests.connect.groupby.test_parity_describe",
        "pyspark.pandas.tests.connect.groupby.test_parity_head_tail",
        "pyspark.pandas.tests.connect.groupby.test_parity_groupby",
        "pyspark.pandas.tests.connect.groupby.test_parity_grouping",
        "pyspark.pandas.tests.connect.groupby.test_parity_missing",
        "pyspark.pandas.tests.connect.groupby.test_parity_nlargest_nsmallest",
        "pyspark.pandas.tests.connect.groupby.test_parity_raises",
        "pyspark.pandas.tests.connect.groupby.test_parity_rank",
        "pyspark.pandas.tests.connect.groupby.test_parity_size",
        "pyspark.pandas.tests.connect.groupby.test_parity_value_counts",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_rolling",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_rolling_adv",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_rolling_count",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_dot_frame",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_dot_series",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_error",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_align",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_basic_slow",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_cov",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_corrwith",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_index",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_series",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_setitem_frame",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_setitem_series",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_arithmetic",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_arithmetic_ext",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_arithmetic_ext_float",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_arithmetic_chain",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_arithmetic_chain_ext",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_arithmetic_chain_ext_float",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_assign_frame",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_assign_series",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_basic",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_bitwise",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_combine_first",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_compare_series",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_concat_inner",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_concat_outer",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_aggregate",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_apply",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_cumulative",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_diff",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_diff_len",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_fillna",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_filter",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_split_apply_combine",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_expanding",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_expanding_adv",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_expanding_count",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_shift",
        "pyspark.pandas.tests.connect.diff_frames_ops.test_parity_groupby_transform",
    ],
)


pyspark_errors = Module(
    name="pyspark-errors",
    dependencies=[pyspark_core],
    source_file_regexes=[
        "python/pyspark/errors",
    ],
    python_test_goals=[
        # unittests
        "pyspark.errors.tests.test_connect_errors_conversion",
        "pyspark.errors.tests.test_errors",
        "pyspark.errors.tests.test_traceback",
        "pyspark.errors.tests.connect.test_parity_traceback",
    ],
)

pyspark_logger = Module(
    name="pyspark-logger",
    dependencies=[pyspark_base],
    source_file_regexes=["python/pyspark/logger"],
    python_test_goals=[
        # doctests
        "pyspark.logger.logger",
        # unittests
        "pyspark.logger.tests.test_logger",
        "pyspark.logger.tests.connect.test_parity_logger",
    ],
)

pyspark_pipelines = Module(
    name="pyspark-pipelines",
    dependencies=[pyspark_core, pyspark_sql, pyspark_connect],
    source_file_regexes=["python/pyspark/pipelines"],
    python_test_goals=[
        "pyspark.pipelines.tests.test_add_pipeline_analysis_context",
        "pyspark.pipelines.tests.test_auto_cdc_flow",
        "pyspark.pipelines.tests.test_block_session_mutations",
        "pyspark.pipelines.tests.test_cli",
        "pyspark.pipelines.tests.test_decorators",
        "pyspark.pipelines.tests.test_graph_element_registry",
        "pyspark.pipelines.tests.test_init_cli",
        "pyspark.pipelines.tests.test_spark_connect",
    ],
)

docs = Module(
    name="docs",
    dependencies=[],
    source_file_regexes=[
        "docs/",
        "python/docs/",
    ],
)

# The Rust SDK of native data sources, a Cargo workspace that neither Maven nor SBT builds. The
# rust-sdk job of build_and_test.yml tests it with its examples, against the C header it binds.
rust_sdk = Module(
    name="rust-sdk",
    dependencies=[],
    source_file_regexes=[
        "sql/native/rust/",
        "examples/src/main/rust/",
        r"sql/core/src/main/resources/org/apache/spark/sql/datasource/spark_datasource\.h",
        r"dev/test-rust-sdk$",
    ],
    shell_script_test_goals=[ShellScriptTestGoal("dev/test-rust-sdk")],
)

build = Module(
    name="build",
    dependencies=[],
    source_file_regexes=[
        "build/",
        "dev/deps/",
        "project/",
        "tools/",
        r".*pom\.xml$",
        r"\.mvn/",
        r"\.sbtopts$",
        r"dev/test-dependencies\.sh$",
        # The test infrastructure itself. A bug here can break or silently skip tests in
        # every job, and only a full run exercises it. These are listed explicitly because
        # lint-python also claims the .py files, so they would no longer fall through to root.
        # dev/sparktestsupport/tests/ is ignored above, so it selects only lint-python.
        r"dev/run-tests\.py$",
        r"dev/is-changed\.py$",
        "dev/sparktestsupport/",
        # Core PR CI workflows and composite actions affect every job.
        r"\.github/workflows/build_and_test\.yml$",
        r"\.github/workflows/build_main\.yml$",
        r"\.github/actions/",
    ],
    shell_script_test_goals=[ShellScriptTestGoal("dev/test-dependencies.sh")],
)

lint_js = Module(
    name="lint-js",
    dependencies=[],
    source_file_regexes=[
        # Keep in sync with LINT_TARGET_FILES in dev/lint-js. In the future we should expand
        # dev/lint-js to lint all JavaScript in the repo, at which point these can become one rule
        # for all `.js`.
        r"core/src/main/resources/org/apache/spark/ui/static/.*\.js$",
        r"docs/js/.*\.js$",
        r"dev/lint-js$",
        r"dev/eslint\.js$",
        r"dev/package(-lock)?\.json$",
        r"ui-test/tests/.*\.js$",
        r"dev/spark-test-image/lint/",
    ],
    shell_script_test_goals=[ShellScriptTestGoal("dev/lint-js")],
)

lint_python = Module(
    name="lint-python",
    dependencies=[],
    source_file_regexes=[
        # Every Python file, including ones that root also claims.
        r".*\.pyi?$",
        # YAML inputs to the mypy typing tests that dev/lint-python runs through pytest.
        r".*/tests/typing/",
        r"pyproject\.toml$",
        r"python/mypy\.ini$",
        r"dev/lint-python$",
        r"dev/spark-test-image/lint/",
    ],
    shell_script_test_goals=[ShellScriptTestGoal("dev/lint-python")],
    # Ignored Python files (such as maintainer tools under dev/ and sparktestsupport tests)
    # stay ignored so they don't select other modules or break PySpark smart test selection,
    # while still running the Python linter.
    match_ignored_files=True,
)

lint_java = Module(
    name="lint-java",
    dependencies=[],
    source_file_regexes=[
        # This rule is broader than what the linter checks so that a `.java` path in any other
        # directory still selects a module instead of being unclaimed.
        r".*\.java$",
        # `dev/lint-java` runs Maven `checkstyle:check`, whose default resource includes also feed
        # each module's resource `.properties` files to `dev/checkstyle.xml`. This rule is broader
        # than that, so that we don't have to track which directories checkstyle reads.
        r".*\.properties$",
        r"dev/checkstyle\.xml$",
        r"dev/checkstyle-suppressions\.xml$",
        r"dev/java-file-header$",
        r"dev/lint-java$",
        # Only the root pom.xml drives this linter's behavior.
        r"pom\.xml$",
        # The image `dev/lint-java` runs in, which `build/mvn` needs `curl` or `wget` in.
        r"dev/spark-test-image/lint/",
    ],
    shell_script_test_goals=[ShellScriptTestGoal("dev/lint-java")],
)

lint_workflows = Module(
    name="lint-workflows",
    dependencies=[],
    source_file_regexes=[
        # Broader than the lint targets so workflow docs, scripts, and tests do not fall through
        # to the root module. README.md and images/ stay ignored above. actionlint only checks
        # composite actions through the workflows that call them.
        r"\.github/workflows/",
        r"\.github/actions/",
        r"dev/lint-workflows$",
        # The image `dev/lint-workflows` runs in, which provides `actionlint` and `node`.
        r"dev/spark-test-image/lint/",
    ],
    shell_script_test_goals=[ShellScriptTestGoal("dev/lint-workflows")],
)

lint_agent_docs = Module(
    name="lint-agent-docs",
    dependencies=[],
    source_file_regexes=[
        # Keep in sync with NAMES and is_detail_file in dev/lint/agent_docs/agent_docs_lint.py.
        r"(.*/)?(AGENTS(\.override)?|CLAUDE)\.md$",
        r"(.*/)?\.agents/[^/]*\.md$",
        r"dev/lint-agent-docs$",
        "dev/lint/agent_docs/",
        "dev/spark-test-image/lint/",
    ],
    shell_script_test_goals=[ShellScriptTestGoal("dev/lint-agent-docs")],
    # Agent docs are ignored so that editing one doesn't select the modules that own its
    # directory. Only this module needs to see them.
    match_ignored_files=True,
)

ui_test = Module(
    name="ui-test",
    dependencies=[],
    source_file_regexes=[
        r"ui-test/",
        r"core/src/main/resources/org/apache/spark/ui/static/",
        # csp-compliance.test.js scans every CSS file and every Scala file outside `src/test/`.
        r".*\.css$",
        r"(?!(.*/)?src/test/).*\.scala$",
    ],
    shell_script_test_goals=[ShellScriptTestGoal("ui-test/run-tests")],
)

yarn = Module(
    name="yarn",
    dependencies=[],
    source_file_regexes=[
        "resource-managers/yarn/",
        "common/network-yarn/",
    ],
    build_profile_flags=["-Pyarn"],
    sbt_test_goals=[
        "yarn/test",
        "network-yarn/test",
    ],
    test_tags=["org.apache.spark.tags.ExtendedYarnTest"],
)

kubernetes = Module(
    name="kubernetes",
    dependencies=[],
    source_file_regexes=["resource-managers/kubernetes"],
    build_profile_flags=["-Pkubernetes", "-Pvolcano"],
    sbt_test_goals=["kubernetes/test"],
)

hadoop_cloud = Module(
    name="hadoop-cloud",
    dependencies=[],
    source_file_regexes=["hadoop-cloud"],
    build_profile_flags=["-Phadoop-cloud"],
    sbt_test_goals=["hadoop-cloud/test"],
)

spark_ganglia_lgpl = Module(
    name="spark-ganglia-lgpl",
    dependencies=[],
    build_profile_flags=["-Pspark-ganglia-lgpl"],
    source_file_regexes=[
        "connector/spark-ganglia-lgpl",
    ],
)

docker_integration_tests = Module(
    name="docker-integration-tests",
    dependencies=[sql],
    build_profile_flags=["-Pdocker-integration-tests"],
    source_file_regexes=["connector/docker-integration-tests"],
    sbt_test_goals=["docker-integration-tests/test"],
    environ=(
        None if "GITHUB_ACTIONS" not in os.environ else {"ENABLE_DOCKER_INTEGRATION_TESTS": "1"}
    ),
    test_tags=["org.apache.spark.tags.DockerTest"],
)

# The root module is a dummy module which is used to run all of the tests.
# No other modules should directly depend on this module.
root = Module(
    name="root",
    dependencies=[build, core],  # Changes to build should trigger all tests.
    source_file_regexes=[
        # These belong to a PySpark packaging module and to docs respectively. They stay on
        # root, as they were before lint-python claimed every .py file, until a module owns
        # them. Files that no module claims also select root, so this list only matters for
        # files another module claims too, such as the .py files that lint-python claims.
        r"dev/pip-sanity-check\.py$",
        r"sql/gen-sql-[^/]*\.py$",
    ],
    # In order to run all of the tests, enable every test profile:
    build_profile_flags=list(
        set(itertools.chain.from_iterable(m.build_profile_flags for m in all_modules))
    ),
    sbt_test_goals=[
        "test",
    ],
    python_test_goals=list(itertools.chain.from_iterable(m.python_test_goals for m in all_modules)),
    shell_script_test_goals=list(
        itertools.chain.from_iterable(m.shell_script_test_goals for m in all_modules)
    ),
)


def transitive_dependencies(module: Module) -> set[Module]:
    """
    Return all modules that `module` depends on, directly or transitively.
    The module itself is not included.

    `utils-java` is an indirect dependency of `unsafe`:

    >>> sorted(dependency.name for dependency in transitive_dependencies(unsafe))
    ['config', 'tags', 'utils', 'utils-java']
    """
    seen = set()
    pending = list(module.dependencies)
    while pending:
        dependency = pending.pop()
        if dependency in seen or dependency is module:
            continue
        seen.add(dependency)
        pending.extend(dependency.dependencies)
    return seen
