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
The rules dev/varka_precommit.sh runs that need more than a line's regex: mistakes Varka made
more than once, each caught by CI, a reviewer or a red night after the commit (VARKA-492).

Each rule has a name, and a commit can skip named rules with VARKA_LINT_SKIP=name[,name] when a
finding is answered some other way (a new dependency declared in the pom, say). As in the
pre-commit script, a line-anchored finding is raised only for a line the commit writes, and
naming files on the command line turns that scoping off.

  license-header   a new Java, Scala, Python or shell file has no Apache license header and is
                   not excluded by dev/.rat-excludes (CI's license check fails on it)
  import-root      a Java or Scala file imports a third-party package no other file of its
                   module imports: sbt may resolve it transitively where Maven does not, so the
                   Maven build fails to compile (VarkaMaskOfWordSuite and ASM, VARKA-491)
  ci-module        a new file that no module of dev/sparktestsupport/modules.py claims and that
                   is neither ignored nor Varka-scoped, so a pull request runs Spark's whole
                   test matrix
  skips-tsv        a line of sql/varka/matrix/skips.tsv that names no option, no suite or no
                   test, has a kind other than fails or declines, has no reason, or repeats a
                   line (a merge that brings lines back leaves them twice)
  task-number      "task 236" where the house form is VARKA-236
  ci-gates         in build_and_test.yml's precondition, a job's file gate (`x=false` unless a
                   changed file matches) followed in the same branch by `x=true`, which undoes
                   the gate, so the job runs on every pull request (buf and UI, row 558)
  bench-ids        two literal case ids in one benchmark file (dev/varka_bench_ids.sh also sees
                   the computed ones)
  binding-policy   a spark.sql.codegen.varka conf built without .withBindingPolicy
  shell-usage      a script printing its usage with a hard-coded line range of "$0"
  shell-java-opts  JAVA_OPTS or SBT_OPTS given a -XX flag in a script that runs build/sbt: the
                   test JVMs sbt forks never see it (build-and-environment.md)
  guava            a Guava import in Varka code (sql/varka/.agents/java.md)
  nan-compare      in Varka code, two floating answers held equal by their raw bits or two NaNs
                   accepted by `isNaN(a) && isNaN(b)` outside VarkaSameAnswer and its contract
                   suites: a comparator states its NaN rule there, at a level (VARKA-556)
  arch-list        in Varka code, a line naming two or more of the os.arch literals "amd64",
                   "x86_64" and "aarch64" outside VarkaHostIsa and its suite: a second list of
                   architectures drifts from the compiler's host fact; for an x86 check call
                   VarkaHostIsa.isX86(arch), and mark a line that pins the names on purpose
                   `arch-list: ok` (VARKA-548)
  global-fault     in a .java file under sql/catalyst/src/main, a static field that is not final
                   in a type whose name holds Fault: a JVM-wide fault leaks into other compiles,
                   and a class emitted under it can be cached under a clean key; hold the fault
                   in VarkaEmitOptions instead (VARKA-548)
  upstream-register
                  sql/varka/UPSTREAM.md names a file, a class or a test case that is not there;
                  read whole on every run, since the rename that breaks it is elsewhere
                  (VARKA-681)

  dev/varka_lint.py [--cached | --working-tree | --range A..B | FILE...]
  dev/varka_lint.py --selftest

Exit status is the number of findings.
"""

import fnmatch
import os
import re
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LICENSE_MARK = "Licensed to the Apache Software Foundation"
SKIPS = "sql/varka/matrix/skips.tsv"
OPTIONS_FILE = (
    "sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
    "VarkaEmitOption.java"
)
# The files that predate the Guava rule; any other Varka file stays off Guava.
GUAVA_ALLOWED = (
    "VarkaShapeCacheImpl.java",
    "VarkaProofFiles.java",
    "VarkaEmitterYmDivideSuite.scala",
)
# Packages a module may import without declaring them: the JDK, Scala and Spark itself.
STANDARD_ROOTS = ("java.", "javax.", "jdk.", "sun.", "com.sun.", "scala.", "org.apache.spark.")
# The one definition of "the same answer" and the suites that hold comparators to it (VARKA-556).
SAME_ANSWER_FILES = (
    "VarkaSameAnswer.java",
    "VarkaSameAnswerContractSuite.java",
    "VarkaSameAnswerCoreContractSuite.java",
)
# Two answers held equal by their bits, by Java's NaN-blind compare, or by a NaN on each side; an
# operand that is a constant (a sign-of-zero test) or a negated `isNaN` (a guard) is not an answer.
_ARG = r"\((?:[^()]|\([^()]*\))*\)"
_BITS = r"(?:[\w.]+\.)?(?:double|float)To(?:Raw)?(?:Long|Int)Bits(?!\(\s*-?[\d.]+[dDfF]?\s*\))"
_NAN = rf"(?<![!\w.])(?:[\w.]+\.)?(?:isNaN(?:{_ARG})?|nanBits{_ARG}|\w+NaN\b(?!\())"
# Between two NaN tests joined by `&&`: a third condition, with `||` only inside parentheses.
_MID = r"(?:[^&|;{}()]|\((?:[^()]|\([^()]*\))*\))*?"
NAN_COMPARES = (
    re.compile(
        rf"(?<![\w.]){_BITS}{_ARG}\s*[!=]=\s*{_BITS}(?!\(\s*(?:Double|Float)\.(?:NaN|[A-Z_]+)\b){_ARG}"
    ),
    re.compile(rf"\b(?:Double|Float)\.compare{_ARG}\s*[!=]=\s*0\b"),
    re.compile(rf"\b0\s*[!=]=\s*(?:Double|Float)\.compare{_ARG}"),
    re.compile(rf"{_NAN}\s*&&\s*(?:{_MID}&&\s*)*{_NAN}"),
)
_RUN_ON = re.compile(r"(&&|\|\||[!=]=|\(|,)\s*$")
_RUN_FROM = re.compile(r"\s*(&&|\|\||[!=]=|\.)")
REGISTER = "sql/varka/UPSTREAM.md"
MATRIX_RUNS = (
    "sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka/"
    "VarkaMatrixRuns.java"
)


def git(*args, check=True):
    out = subprocess.run(["git", *args], cwd=ROOT, capture_output=True, text=True)
    if check and out.returncode != 0:
        raise RuntimeError(f"git {' '.join(args)}: {out.stderr.strip()}")
    return out.stdout


class Change:
    """The files a commit (or range, or explicit list) touches, and the lines it writes."""

    def __init__(self, argv):
        self.scoped = True
        self.range = None
        self.new = set()
        self.written = {}
        # Each parent the change is measured against: one, or during a merge both, since the
        # lines a merge brings in from the other side are not the commit's.
        self.bases = []
        if argv and argv[0] == "--range":
            self.range = argv[1]
            status = git("diff", "--name-status", "--diff-filter=ACMR", self.range)
            self.bases = [[self.range]]
        elif argv and argv[0] == "--working-tree":
            status = git("diff", "--name-status", "--diff-filter=ACMR", "HEAD")
            for f in git("ls-files", "--others", "--exclude-standard").split():
                status += f"A\t{f}\n"
            self.bases = [["HEAD"]]
        elif argv and argv[0] != "--cached":
            self.scoped = False
            self.files = [f for f in argv if os.path.isfile(os.path.join(ROOT, f))]
            return
        else:
            status = git("diff", "--cached", "--name-status", "--diff-filter=ACMR")
            self.bases = [["--cached"]]
            merge_head = git("rev-parse", "-q", "--verify", "MERGE_HEAD", check=False).strip()
            if merge_head:
                self.bases.append(["--cached", merge_head])
        self.files = []
        for line in status.splitlines():
            kind, _, path = line.partition("\t")
            path = path.split("\t")[-1]
            self.files.append(path)
            if kind.startswith("A"):
                self.new.add(path)
        if len(self.bases) > 1:
            # A file the other side already has is not this merge's, and neither is it new.
            theirs = git("diff", "--name-status", "--diff-filter=ACMR", *self.bases[1])
            changed = {line.split("\t")[-1] for line in theirs.splitlines()}
            added = {line.split("\t")[-1] for line in theirs.splitlines() if line[:1] == "A"}
            self.files = [f for f in self.files if f in changed]
            self.new &= added

    def wrote(self, path, lineno):
        if not self.scoped or path in self.new:
            return True
        if path not in self.written:
            written = None
            for base in self.bases:
                lines = set()
                diff = git("diff", "-U0", *base, "--", path, check=False)
                for m in re.finditer(r"^@@ -\S+ \+(\d+)(?:,(\d+))? @@", diff, re.M):
                    start, count = int(m.group(1)), int(m.group(2) or "1")
                    lines.update(range(start, start + count))
                written = lines if written is None else written & lines
            self.written[path] = written or set()
        return lineno in self.written[path]

    def is_new(self, path):
        return not self.scoped or path in self.new


def read(path):
    try:
        with open(os.path.join(ROOT, path), encoding="utf-8", errors="replace") as f:
            return f.read()
    except OSError:
        return ""


def is_varka(path):
    return "/varka/" in path or path.startswith("sql/varka/") or "Varka" in os.path.basename(path)


def rat_excluded(path):
    patterns = [p.strip() for p in read("dev/.rat-excludes").splitlines()]
    parts = path.split("/")
    for p in patterns:
        if not p or p.startswith("#"):
            continue
        if "/" in p:
            if any(fnmatch.fnmatch("/".join(parts[i:]), p) for i in range(len(parts))):
                return True
        else:
            # RAT matches a bare pattern against every name on the path, directories included.
            for part in parts:
                try:
                    if re.fullmatch(p, part):
                        return True
                except re.error:
                    if fnmatch.fnmatch(part, p):
                        return True
    return False


def rule_license_header(ch):
    for path in ch.files:
        if not ch.is_new(path) or not re.search(r"\.(java|scala|py|sh|proto|xml|ya?ml|R)$", path):
            continue
        if LICENSE_MARK in "\n".join(read(path).splitlines()[:40]) or rat_excluded(path):
            continue
        yield (
            f"{path}:1: license-header: no Apache license header; CI's license check (Apache "
            "RAT) fails on it - copy the header of a neighbouring file, or list a file that "
            "cannot carry one in dev/.rat-excludes"
        )


IMPORT = re.compile(r"^\s*import\s+(?:static\s+)?([A-Za-z_][\w.]*)")


def import_root(name):
    """The package an import comes from, cut at three names: org.objectweb.asm, org.scalatest."""
    parts = []
    for part in name.split("."):
        if not part or not part[0].islower():
            break
        parts.append(part)
    depth = 3 if parts and parts[0] in ("org", "com", "io", "net", "dev", "edu") else 2
    return ".".join(parts[:depth])


# Package names start with these; a Scala import of a value (`session.implicits._`) does not.
PACKAGE_STARTS = ("org", "com", "io", "net", "dev", "edu", "jakarta", "ai", "it", "de", "fr")


def declared_groups(module):
    """The groupIds a module depends on: its own pom's, and the root pom's own dependencies,
    which every module inherits. Not the root pom's dependencyManagement, which only pins a
    version, nor its plugins, nor the parent's groupId."""
    root_pom = read("pom.xml")
    root_pom = re.sub(r"<dependencyManagement>.*?</dependencyManagement>", "", root_pom, flags=re.S)
    root_pom = re.sub(r"<build>.*?</build>", "", root_pom, flags=re.S)
    root_pom = re.sub(r"<parent>.*?</parent>", "", root_pom, flags=re.S)
    module_pom = re.sub(r"<parent>.*?</parent>", "", read(f"{module}/pom.xml"), flags=re.S)
    module_pom = re.sub(r"<build>.*?</build>", "", module_pom, flags=re.S)
    groups = set(re.findall(r"<groupId>\s*([\w.-]+)\s*</groupId>", module_pom + root_pom))
    return groups - {"org.apache", "org.apache.spark"}


def declared(root, module):
    """Whether a groupId the module depends on is a prefix of the package, or the other way."""
    groups = declared_groups(module)
    return any(root == g or root.startswith(g + ".") or g.startswith(root + ".") for g in groups)


def rule_import_root(ch):
    seen = set()
    for path in ch.files:
        if not re.search(r"\.(java|scala)$", path) or "/src/" not in path:
            continue
        module = path.split("/src/")[0]
        for n, line in enumerate(read(path).splitlines(), 1):
            m = IMPORT.match(line)
            if not m or not ch.wrote(path, n):
                continue
            name = m.group(1)
            # A Scala import of a member of something already in scope (`import Analysis._`)
            # names no package.
            if name.startswith(STANDARD_ROOTS) or name.split(".")[0] not in PACKAGE_STARTS:
                continue
            root = import_root(name)
            if not root or declared(root, module):
                continue
            if (module, root) in seen:
                continue
            seen.add((module, root))
            pattern = r"^[[:space:]]*import[[:space:]]+(static[[:space:]]+)?"
            pattern += re.escape(root) + r"[.;[:space:]{]"
            users = git(
                "grep", "-l", "-E", pattern, "HEAD", "--", f"{module}/src", check=False
            ).split()
            users = [u.split(":", 1)[1] for u in users if not u.endswith(":" + path)]
            if not users:
                yield (
                    f"{path}:{n}: import-root: the first import of {root} in {module}: sbt "
                    f"may resolve it transitively where Maven does not - declare its "
                    f"artifact in {module}/pom.xml, then commit with VARKA_LINT_SKIP=import-root"
                )


def rule_ci_module(ch):
    new = [p for p in ch.files if ch.is_new(p)]
    if not new:
        return
    sys.path.insert(0, os.path.join(ROOT, "dev"))
    try:
        from sparktestsupport import modules
    except Exception as e:  # a broken modules.py is CI's to report, not this rule's
        print(f"varka_lint: ci-module: cannot import modules.py ({e}); rule skipped")
        return
    for path in new:
        if modules.is_ignored_file(path) or modules.is_varka_scoped(path):
            continue
        if any(m.contains_file(path) for m in modules.all_modules):
            continue
        yield (
            f"{path}:1: ci-module: no module of dev/sparktestsupport/modules.py claims this "
            "file and it is not Varka-scoped, so a pull request with it runs Spark's whole "
            "test matrix - name the file in a module or in varka_scoped_regexes"
        )


def option_names():
    """The emit options, and the matrix's other axes (arrowBatchSize, say)."""
    names = set(re.findall(r'new\s+\w+(?:<>)?\(\s*"(\w+)"', read(OPTIONS_FILE)))
    names.update(re.findall(r'static final String \w+ = "(\w+)"', read(MATRIX_RUNS)))
    return names


def joined(text):
    """A source with its string literals split by `+` joined back, so a test name written across
    lines reads as the one name the suite runs it under."""
    return re.sub(r'"\s*\+\s*s?"', "", text)


def suite_text(suite):
    """The joined source (see `joined`) of the file named for the suite, or else of the test
    source that declares its class, as one file declares a base and its suites; None if neither."""
    named = (f"*/src/test/*/{suite}.scala", f"*/src/test/*/{suite}.java")
    hits = git("ls-files", *named).split()
    if not hits:
        sources = ("*/src/test/*.scala", "*/src/test/*.java")
        mentions = git("grep", "-l", "-w", "-F", f"class {suite}", "--", *sources, check=False)
        declares = re.compile(rf"""^[^*/"\n]*\bclass +{re.escape(suite)}\b""", re.M)
        hits = [f for f in mentions.split() if declares.search(read(f))]
    if not hits:
        return None
    return joined(read(hits[0]))


_JOINED_SOURCES = {}


def names_test(test, text):
    """Whether a source names the test, as written or with its escapes undone."""
    return test in text or test in unescape(text)


def inherited_test(test):
    """Whether some test source names the test: a suite may take its tests from a parent. Every
    test source is searched as written, and the Varka ones also joined like the suite's own (see
    `joined`), so a name a parent splits across lines is found. Like every file this lint reads,
    the sources are read from the working tree, so a rename and its skip line can land together."""
    if git("grep", "-l", "-F", test, "--", "sql/*/src/test/*", check=False):
        return True
    if ROOT not in _JOINED_SOURCES:
        files = git("ls-files", "sql/*/src/test/*.scala", "sql/*/src/test/*.java").split()
        _JOINED_SOURCES[ROOT] = [joined(read(f)) for f in files if "Varka" in f]
    return any(names_test(test, text) for text in _JOINED_SOURCES[ROOT])


def names_tests_at_run_time(text):
    """Whether a suite builds some test names at run time, which a literal search cannot see: a
    ScalaTest name that is not a literal, or a JUnit dynamic test's computed display name."""
    return (
        re.search(r'\btest\((?!\s*")', text) is not None
        or 'test(s"' in text
        or re.search(r'\bdynamicTest\((?!\s*")', text) is not None
    )


TEMPLATE = re.compile(r"^\s*@(?:ParameterizedTest|RepeatedTest)\b", re.M)


def names_template_invocation(test, text):
    """Whether `test` can be an invocation of one of a JUnit suite's templates: its key is the
    template's display name, a space and its rendered name (VARKA-477), so the name starts with
    the display name of a template, read from the blank line before the annotation to the next."""
    for m in TEMPLATE.finditer(text):
        start = text.rfind("\n\n", 0, m.start())
        end = text.find("\n\n", m.end())
        block = text[max(start, 0) : end if end >= 0 else len(text)]
        for d in re.finditer(r'@DisplayName\(\s*"((?:[^"\\]|\\.)*)"', block):
            if test.startswith(unescape(d.group(1)) + " "):
                return True
    return False


def unescape(name):
    return name.replace('\\"', '"').replace("\\\\", "\\")


def platform_names():
    """The option matrix's platform configurations, `PLATFORMS` of dev/varka_matrix_bins.py."""
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    try:
        import varka_matrix_bins

        return set(varka_matrix_bins.PLATFORMS)
    finally:
        sys.path.pop(0)


def seeded_draws():
    """The tests a `draws` line may name, by suite: the start of each one's name, read from the
    SEEDED_DRAWS block of VarkaMatrixRuns."""
    text = read(MATRIX_RUNS)
    block = text[text.find("seeded-draws-begin") : text.find("seeded-draws-end")]
    out = {}
    for m in re.finditer(r'"(\w+Suite)",\s*List\.of\(([^)]*)\)', joined(block)):
        out[m.group(1)] = re.findall(r'"((?:[^"\\]|\\.)*)"', m.group(2))
    return out


def seeded(suite, test):
    return any(test.startswith(p) for p in seeded_draws().get(suite, []))


def rule_skips_tsv(ch):
    if SKIPS not in ch.files:
        return
    options = option_names()
    seen, keys = {}, {}
    for n, line in enumerate(read(SKIPS).splitlines(), 1):
        if not line.strip() or line.startswith("#"):
            continue
        if line in seen:
            yield f"{SKIPS}:{n}: skips-tsv: repeats line {seen[line]}"
            continue
        seen[line] = n
        # Git merges the file by union, which keeps both the old and the new form of a line one
        # side edited; the matrix acts on the first fails line for a test and ignores the rest.
        key = tuple(line.split("\t")[:3])
        if key in keys:
            yield f"{SKIPS}:{n}: skips-tsv: names the test of line {keys[key]} again"
            continue
        keys[key] = n
        if not ch.wrote(SKIPS, n):
            continue
        fields = line.split("\t")
        if len(fields) != 5:
            yield f"{SKIPS}:{n}: skips-tsv: {len(fields)} tab-separated fields, not 5"
            continue
        config, suite, test, kind, reason = fields
        # A platform configuration (VARKA-505) is the defaults under JVM flags, not an option.
        for part in [] if config in platform_names() else config.split(","):
            key = part.split("=")[0].strip()
            if key and options and key not in options:
                yield f"{SKIPS}:{n}: skips-tsv: '{key}' is not an option of VarkaEmitOption"
        text = suite_text(suite)
        if text is None:
            yield f"{SKIPS}:{n}: skips-tsv: no suite named {suite}"
        elif (
            not names_test(test, text)
            and not names_tests_at_run_time(text)
            and not names_template_invocation(test, text)
            and not inherited_test(test)
        ):
            yield f"{SKIPS}:{n}: skips-tsv: {suite} has no test named '{test}'"
        if kind not in ("fails", "declines", "draws"):
            yield f"{SKIPS}:{n}: skips-tsv: kind '{kind}' is not fails, declines or draws"
        elif kind == "draws" and not seeded(suite, test):
            yield (
                f"{SKIPS}:{n}: skips-tsv: a draws line names '{test}' of {suite}, which draws "
                "nothing from a seed: only the tests SEEDED_DRAWS of VarkaMatrixRuns names may "
                "carry one, and any other takes a fails line, which goes stale when it passes"
            )
        if not reason.strip():
            yield f"{SKIPS}:{n}: skips-tsv: no reason"


# Not inside quotes or backticks, where a document names the form the rule replaces.
TASK_NUMBER = re.compile(r"(?<![\"`])\b[Tt]asks? (\d{2,4})\b")


def rule_task_number(ch):
    for path in ch.files:
        if not is_varka(path) or not re.search(r"\.(java|scala|py|sh|md)$", path):
            continue
        if path.startswith("dev/"):
            continue
        for n, line in enumerate(read(path).splitlines(), 1):
            m = TASK_NUMBER.search(line)
            # Spark's own tasks ("task 1234 failed", "task 3 of stage 2") are not Varka's.
            if m and re.search(r"\b(stage|attempt|executor|failed|TID)\b", line, re.I):
                continue
            if m and ch.wrote(path, n):
                yield f"{path}:{n}: task-number: '{m.group(0)}'; a Varka task is VARKA-{m.group(1)}"


CASE_ID = re.compile(r"\bloader(?:\(\))?,\s*(\d+)\b(?!\s*[+*])")


def rule_bench_ids(ch):
    for path in ch.files:
        if not re.search(r"Benchmark\.(java|scala)$", path):
            continue
        first = {}
        for n, line in enumerate(read(path).splitlines(), 1):
            for m in CASE_ID.finditer(line):
                cid = m.group(1)
                if cid in first:
                    yield (
                        f"{path}:{n}: bench-ids: case id {cid} is also used on line "
                        f"{first[cid]}; run dev/varka_bench_ids.sh for the computed ones too"
                    )
                else:
                    first[cid] = n


def rule_binding_policy(ch):
    for path in ch.files:
        if not path.endswith(".scala"):
            continue
        text = read(path)
        for m in re.finditer(r'buildConf\(\s*s?"spark\.sql\.codegen\.varka', text):
            end = re.search(r"\.create\w*", text[m.end() :])
            block = text[m.end() : m.end() + end.start()] if end else text[m.end() :]
            if ".withBindingPolicy(" not in block:
                n = text.count("\n", 0, m.start()) + 1
                yield (
                    f"{path}:{n}: binding-policy: a Varka conf without .withBindingPolicy; "
                    "the config audit fails on it (run-config-audit-suite-after-adding-configs)"
                )


USAGE_RANGE = re.compile(r"""sed\s+-n\s+['"]?\d+,\d+p['"]?\s+["']?\$\{?0\}?""")
JAVA_OPTS = re.compile(r"\b(JAVA_OPTS|SBT_OPTS)=.*-XX")


def rule_shell(ch):
    for path in ch.files:
        if not (path.endswith(".sh") or path.startswith(".github/workflows/")):
            continue
        text = read(path)
        runs_sbt = "build/sbt" in text
        for n, line in enumerate(text.splitlines(), 1):
            if not ch.wrote(path, n):
                continue
            if USAGE_RANGE.search(line):
                yield (
                    f"{path}:{n}: shell-usage: usage printed from a fixed line range of the "
                    "script, which truncates as the comment grows; end it at the first "
                    "non-comment line instead: sed -n '17,/^[^#]/p'"
                )
            if runs_sbt and JAVA_OPTS.search(line):
                yield (
                    f"{path}:{n}: shell-java-opts: the test JVMs sbt forks never read "
                    "JAVA_OPTS or SBT_OPTS; pass the flag through Test/javaOptions "
                    "(build-and-environment.md)"
                )


CI_GATE = re.compile(r'^(\s+)if ! echo "\$changed_files" \| grep -q')
CI_WORKFLOW = ".github/workflows/build_and_test.yml"


def rule_ci_gates(ch):
    """A gate sets its job's flag false unless a changed file matches; a later `x=true` at the
    gate's own depth, before the branch ends, runs unconditionally and undoes it (row 558)."""
    if CI_WORKFLOW not in ch.files:
        return
    lines = read(CI_WORKFLOW).splitlines()
    for n, line in enumerate(lines):
        m = CI_GATE.match(line)
        if not m or n + 1 >= len(lines):
            continue
        flag = re.match(r"\s+(\w+)=false\s*$", lines[n + 1])
        if not flag:
            continue
        indent, name = m.group(1), flag.group(1)
        for k in range(n + 2, len(lines)):
            later = lines[k]
            depth = len(later) - len(later.lstrip())
            if later.strip() and depth < len(indent):
                break  # the branch ends: an else, a fi or the step's end
            if later == f"{indent}{name}=true":
                yield (
                    f"{CI_WORKFLOW}:{k + 1}: ci-gates: {name}=true after its file gate at line "
                    f"{n + 1} undoes the gate, so the job runs on every pull request; set the "
                    "default before the gate"
                )


def rule_guava(ch):
    for path in ch.files:
        if not re.search(r"\.(java|scala)$", path) or not is_varka(path):
            continue
        if os.path.basename(path) in GUAVA_ALLOWED:
            continue
        for n, line in enumerate(read(path).splitlines(), 1):
            if re.match(r"\s*import\s+com\.google\.common\b", line) and ch.wrote(path, n):
                yield (
                    f"{path}:{n}: guava: Varka code does not take new Guava dependencies "
                    "(sql/varka/.agents/java.md); use the JDK"
                )


def without_comment(line):
    """The line without its comments: `/* ... */` and a trailing `// ...`, outside string
    literals."""
    out, i, quote = [], 0, None
    while i < len(line):
        c = line[i]
        if quote:
            out.append(c)
            if c == "\\" and i + 1 < len(line):
                out.append(line[i + 1])
                i += 1
            elif c == quote:
                quote = None
        elif c in "\"'":
            quote = c
            out.append(c)
        elif line.startswith("//", i):
            break
        elif line.startswith("/*", i):
            end = line.find("*/", i + 2)
            if end < 0:
                break
            out.append(" ")
            i = end + 1
        else:
            out.append(c)
        i += 1
    return "".join(out).rstrip()


def statements(text):
    """The text split at each `;` outside braces, so a lambda's body stays in its statement."""
    parts, depth, start = [], 0, 0
    for i, c in enumerate(text):
        if c == "{":
            depth += 1
        elif c == "}":
            depth = max(0, depth - 1)
        elif c == ";" and depth == 0:
            parts.append(text[start:i])
            start = i + 1
    parts.append(text[start:])
    return parts


def expression_runs(text):
    """Each run of (line number, line) one expression continues across: a line ending in an
    operator, `(` or `,` before any trailing comment, or followed by one opening with an operator
    or `.`; a comment line ends it."""
    run = []
    for n, line in enumerate(text.splitlines(), 1):
        code = not re.match(r"\s*(//|\*|/\*)", line)
        if run and code and (_RUN_ON.search(without_comment(run[-1][1])) or _RUN_FROM.match(line)):
            run.append((n, line))
            continue
        if run:
            yield run
        run = [(n, line)] if code else []
    if run:
        yield run


def rule_nan_compare(ch):
    for path in ch.files:
        if not re.search(r"\.(java|scala)$", path):
            continue
        if not (is_varka(path) or path.startswith("dev/varka_canary/")):
            continue
        if os.path.basename(path) in SAME_ANSWER_FILES:
            continue
        for run in expression_runs(read(path)):
            # A comparison that is not of two answers (an input chosen, two Java results held
            # to the same bits) says so, `nan-compare: ok`, on one of its lines.
            if any("nan-compare: ok" in line for _, line in run):
                continue
            text = " ".join(without_comment(line).strip() for _, line in run)
            # A NaN pair `openNaN` decides is held to VarkaSameAnswer's row level, in the
            # statement it is called in: one call does not excuse the rest of a long run.
            if not any(
                any(p.search(part) for p in NAN_COMPARES) and "openNaN(" not in part
                for part in statements(text)
            ):
                continue
            if any(ch.wrote(path, n) for n, _ in run):
                yield (
                    f"{path}:{run[0][0]}: nan-compare: two floating answers compared by their bits "
                    "or their NaNs; use VarkaSameAnswer at a named level, or register the "
                    "comparator in its contract suites (m8/VARKA-556.md 3.4)"
                )


ARCH_LITERAL = re.compile(r'"(amd64|x86_64|aarch64)"')


def rule_arch_list(ch):
    for path in ch.files:
        if not re.search(r"\.(java|scala)$", path):
            continue
        # The canary probes read the host's architecture beside the Varka code nan-compare lints.
        if not (is_varka(path) or path.startswith("dev/varka_canary/")):
            continue
        # VarkaHostIsa holds the list, and its suite pins the names HotSpot's os.arch uses
        # (m8/VARKA-548.md 8, question 1).
        if os.path.basename(path).startswith("VarkaHostIsa"):
            continue
        # Whether the line is inside a text block or a triple-quoted string, whose content is
        # text a message reads rather than a list the code compares against.
        in_text = False
        for n, line in enumerate(read(path).splitlines(), 1):
            starts_in_text, in_text = in_text, in_text ^ (line.count('"""') % 2 == 1)
            # A comment line names no code, and `without_comment` leaves a block comment's
            # middle lines (`* ...`) as they are; a text block's lines name no list either.
            if starts_in_text or '"""' in line or re.match(r"\s*(//|\*|/\*)", line):
                continue
            # A line that pins the os.arch names on purpose says so, as nan-compare's do.
            if "arch-list: ok" in line:
                continue
            if len(set(ARCH_LITERAL.findall(without_comment(line)))) >= 2 and ch.wrote(path, n):
                yield (
                    f"{path}:{n}: arch-list: a second list of os.arch names drifts from the "
                    "compiler's host fact; for an x86 check call VarkaHostIsa.isX86(arch), and "
                    "mark a line that pins the names `arch-list: ok` (m8/VARKA-548.md)"
                )


JAVA_TYPE = re.compile(r"\b(?:class|interface|enum|record)\s+([A-Za-z_$][\w$]*)|[{}]")


def comment_free_java(text):
    """`text` with comments blanked and string and character literal contents blanked, every
    newline kept, so an offset and a line number are the source's."""
    out = []
    i, n = 0, len(text)
    while i < n:
        c = text[i]
        if c in "\"'":
            quote = c
            out.append(c)
            i += 1
            while i < n:
                if text[i] == "\\" and i + 1 < n:
                    out.extend((" ", " "))
                    i += 2
                elif text[i] == quote:
                    out.append(quote)
                    i += 1
                    break
                else:
                    out.append("\n" if text[i] == "\n" else " ")
                    i += 1
        elif text.startswith("//", i):
            end = text.find("\n", i)
            end = n if end < 0 else end
            out.append(" " * (end - i))
            i = end
        elif text.startswith("/*", i):
            end = text.find("*/", i + 2)
            end = n if end < 0 else end + 2
            out.extend("\n" if ch == "\n" else " " for ch in text[i:end])
            i = end
        else:
            out.append(c)
            i += 1
    return "".join(out)


def blank_annotations(text):
    """`text` with every annotation blanked, its name and its balanced argument list, every
    newline kept; `text` is already comment- and literal-free, so the parentheses balance."""
    out = list(text)
    for m in re.finditer(r"@\s*[\w$.]+", text):
        if text.startswith("interface", m.start() + 1):
            continue
        end = m.end()
        j = end
        while j < len(text) and text[j] in " \t\n":
            j += 1
        if j < len(text) and text[j] == "(":
            depth = 0
            while j < len(text):
                depth += {"(": 1, ")": -1}.get(text[j], 0)
                j += 1
                if depth == 0:
                    break
            end = j
        for k in range(m.start(), end):
            if out[k] != "\n":
                out[k] = " "
    return "".join(out)


def rule_global_fault(ch):
    for path in ch.files:
        if not path.endswith(".java") or not path.startswith("sql/catalyst/src/main/"):
            continue
        clean = comment_free_java(read(path))
        # The innermost enclosing type's name at every offset, from each type declaration and
        # the brace depth: a nested type counts by its own name, which need not hold Fault.
        owner = [None] * len(clean)
        stack = []
        pending, start = None, 0
        for m in JAVA_TYPE.finditer(clean):
            name = m.group(1)
            if name is not None:
                pending = name
                continue
            current = next((s for s in reversed(stack) if s), None)
            owner[start : m.start()] = [current] * (m.start() - start)
            start = m.end()
            if m.group() == "{":
                stack.append(pending)
                pending = None
            elif stack:
                stack.pop()
        current = next((s for s in reversed(stack) if s), None)
        owner[start:] = [current] * (len(clean) - start)
        # Annotations are blanked with their balanced argument lists, so an `=`, a brace or a
        # parenthesis inside one neither ends a head nor hides the field it annotates.
        fields = blank_annotations(clean)
        # A field declaration ends at its `;`, and its head is what sits since the previous
        # `;`, `{` or `}` - except a `{` or `}` after `=`, which is its initializer's.
        last = 0
        for m in re.finditer(r"[{};]", fields):
            seg = fields[last : m.start()]
            if m.group() == ";":
                head = seg.split("=", 1)[0]
                if (
                    re.search(r"\bstatic\b", head)
                    and not re.search(r"\bfinal\b", head)
                    and not re.search(r"[{}()]", head)
                ):
                    where = last + re.search(r"\bstatic\b", seg).start()
                    owner_name = owner[where]
                    # The field's declared type, its head less the trailing name: a fault held
                    # by a type whose own name lacks Fault is as JVM-wide as one in a Fault type.
                    declared = re.sub(r"[\w$]+\s*(?:\[\s*\])*\s*$", "", head)
                    if (owner_name is not None and "Fault" in owner_name) or "Fault" in declared:
                        line = fields.count("\n", 0, where) + 1
                        if ch.wrote(path, line):
                            yield (
                                f"{path}:{line}: global-fault: a static non-final field of, or "
                                "in, a type whose name holds Fault is JVM-wide state another "
                                "compile can see; hold the fault in VarkaEmitOptions instead "
                                "(m8/VARKA-548.md)"
                            )
                last = m.end()
            elif "=" not in seg:
                last = m.end()


def declared_classes(names):
    """Which of `names` a Scala or Java source under sql/ declares, found in one search."""
    if not names:
        return set()
    # git finds the lines that mention a name, which takes a fraction of a regular expression's
    # search of the tree; Python then keeps the declarations.
    words = [arg for name in sorted(names) for arg in ("-e", name)]
    found = git("grep", "-h", "-w", "-F", *words, "--", "sql/*.java", "sql/*.scala", check=False)
    # No `*`, `/` or quote before the keyword, so that a comment or a string declares nothing.
    declares = r"""^[^*/"\n]*\b(?:class|object|interface|record|trait|enum) +(\w+)"""
    return names & set(re.findall(declares, found, re.M))


def rule_upstream_register(ch):
    """Every backticked path, class and test case of the upstream register exists."""
    register = read(REGISTER)
    if not register:
        return
    # A case's name wraps over lines in the register and is joined by `+` in the source.
    flat = " ".join(register.split())

    def finding(token, message):
        at = register.find(token.split()[0])
        line = register.count("\n", 0, at) + 1 if at >= 0 else 1
        return f"{REGISTER}:{line}: upstream-register: {message}"

    cases = re.findall(r'`(\w+)` case "([^"]+)"', flat)
    if not cases:
        yield finding(REGISTER, 'no test case is named in the form `Suite` case "name"')
    for suite, test in cases:
        text = suite_text(suite)
        if text is None:
            unread = f"no test source declares {suite}, so its case '{test}' cannot be checked"
            yield finding(f"`{suite}`", unread)
        elif not any(form in text for form in (f'test("{test}"', f'@DisplayName("{test}"')):
            yield finding(f"`{suite}`", f"{suite} has no test case '{test}'")
    tokens = sorted(set(re.findall(r"`([^`]+)`", flat)))
    classes = {t: m[0] for t in tokens if (m := re.match(r"[A-Z]\w*[a-z]\w*(?=$|\.\w)", t))}
    declared = declared_classes(set(classes.values()))
    for token in tokens:
        if re.fullmatch(r"[\w.-]+(/[\w.-]+)+", token) and re.search(r"\.[a-z0-9]+$", token):
            if not os.path.isfile(os.path.join(ROOT, token)):
                yield finding(f"`{token}`", f"no file {token}")
        elif token in classes and classes[token] not in declared:
            yield finding(f"`{token}`", f"no class {classes[token]} is declared")


RULES = {
    "license-header": rule_license_header,
    "import-root": rule_import_root,
    "ci-module": rule_ci_module,
    "skips-tsv": rule_skips_tsv,
    "task-number": rule_task_number,
    "bench-ids": rule_bench_ids,
    "binding-policy": rule_binding_policy,
    "shell": rule_shell,
    "ci-gates": rule_ci_gates,
    "guava": rule_guava,
    "nan-compare": rule_nan_compare,
    "arch-list": rule_arch_list,
    "global-fault": rule_global_fault,
    "upstream-register": rule_upstream_register,
}


def run(argv):
    skip = {s.strip() for s in os.environ.get("VARKA_LINT_SKIP", "").split(",") if s.strip()}
    ch = Change(argv)
    findings = []
    for name, rule in RULES.items():
        for finding in rule(ch):
            rule_name = finding.split(": ")[1] if ": " in finding else name
            if rule_name not in skip and name not in skip:
                findings.append(finding)
    for f in findings:
        print(f)
    # An exit status wraps at 256; a count past that would read as success.
    return min(len(findings), 100)


def selftest():
    """Each rule against a small repository: a case it must report and one it must not."""
    fails = 0
    # A hook runs with GIT_DIR and GIT_INDEX_FILE exported, and every git call below would
    # inherit them and read the repository being committed to instead of the fixture.
    for key in [k for k in os.environ if k.startswith("GIT_")]:
        del os.environ[key]
    env = dict(os.environ)
    lic = "// " + LICENSE_MARK + "\n"
    with tempfile.TemporaryDirectory() as tmp:

        def sh(*cmd):
            subprocess.run(cmd, cwd=tmp, env=env, check=True, capture_output=True)

        def write(path, text):
            full = os.path.join(tmp, path)
            os.makedirs(os.path.dirname(full) or tmp, exist_ok=True)
            with open(full, "w") as f:
                f.write(text)

        sh("git", "init", "-q", ".")
        sh("git", "config", "user.email", "t@example.com")
        sh("git", "config", "user.name", "t")
        os.makedirs(os.path.join(tmp, "dev"), exist_ok=True)
        write("dev/.rat-excludes", ".*\\.json\n")
        write("m/src/main/java/A.java", lic + "import org.known.lib.Thing;\nclass A {}\n")
        write("m/src/test/java/VarkaBenchmark.java", lic + "emit(r, 1, loader, 7);\n")
        sh("git", "add", "-A")
        sh("git", "-c", "core.hooksPath=/dev/null", "commit", "-qm", "base")

        cases = []

        def case(name, files, expect_rule, expect):
            nonlocal fails
            for path, text in files.items():
                write(path, text)
            sh("git", "add", "-A")
            _JOINED_SOURCES.clear()
            global ROOT
            saved, ROOT = ROOT, tmp
            try:
                ch = Change(["--cached"])
                rule = RULES[expect_rule.split(":")[0]]
                got = any(expect_rule.split(":")[-1] in f for f in rule(ch))
            finally:
                ROOT = saved
            if got != expect:
                print(f"varka_lint selftest: {name}: expected {expect}, got {got}")
                fails += 1
            sh("git", "reset", "-q", "--hard", "HEAD")
            sh("git", "clean", "-qfd")
            cases.append(name)

        case(
            "a new Java file without a header",
            {"m/src/main/java/B.java": "class B {}\n"},
            "license-header",
            True,
        )
        case(
            "a new Java file with a header",
            {"m/src/main/java/B.java": lic},
            "license-header",
            False,
        )
        case("a new excluded JSON file", {"m/x.json": "{}\n"}, "license-header", False)
        case(
            "a first import of a library",
            {"m/src/test/java/C.java": lic + "import org.objectweb.asm.Type;\n"},
            "import-root",
            True,
        )
        case(
            "an import the module already has",
            {"m/src/test/java/C.java": lic + "import org.known.lib.Other;\n"},
            "import-root",
            False,
        )
        case(
            "a JDK import",
            {"m/src/test/java/C.java": lic + "import java.util.List;\n"},
            "import-root",
            False,
        )
        tables = "sql/m/src/test/java/VarkaShapeTables.java"
        suite = "sql/m/src/test/java/VarkaShapeSuite.java"
        split = lic + '@DisplayName("a name split "\n      + "across two lines")\nvoid t() {}\n'
        skip = "a=1\tVarkaShapeSuite\t%s\tfails\tthe reason\n"
        case(
            "a skip line naming a test its parent splits across lines",
            {
                tables: split,
                suite: lic + "class VarkaShapeSuite {}\n",
                SKIPS: skip % "a name split across two lines",
            },
            "skips-tsv",
            False,
        )
        case(
            "a skip line naming no test",
            {
                tables: split,
                suite: lic + "class VarkaShapeSuite {}\n",
                SKIPS: skip % "a name nobody wrote",
            },
            "skips-tsv:has no test named",
            True,
        )
        case(
            "a skip line naming a template's invocation",
            {
                tables: split,
                suite: lic + 'class VarkaShapeSuite {\n@ParameterizedTest(name = "of {0}")\n'
                '@DisplayName("a template")\nvoid t(int i) {}\n}\n',
                SKIPS: skip % "a template of 1",
            },
            "skips-tsv",
            False,
        )
        runs = lic + (
            "// varka-lint: seeded-draws-begin\n"
            'Map.of("VarkaShapeSuite", List.of("a name split"));\n'
            "// varka-lint: seeded-draws-end\n"
        )
        draws = "a=1\tVarkaShapeSuite\t%s\tdraws\tthe reason\n"
        case(
            "a draws line naming a test that draws from a seed",
            {
                tables: split,
                suite: lic + "class VarkaShapeSuite {}\n",
                MATRIX_RUNS: runs,
                SKIPS: draws % "a name split across two lines",
            },
            "skips-tsv",
            False,
        )
        case(
            "a draws line naming a test that draws nothing from a seed",
            {
                tables: split + '@DisplayName("a fixed case")\nvoid u() {}\n',
                suite: lic + "class VarkaShapeSuite {}\n",
                MATRIX_RUNS: runs,
                SKIPS: draws % "a fixed case",
            },
            "skips-tsv:which draws nothing from a seed",
            True,
        )
        case(
            "a skip line naming no test of a suite with a template",
            {
                tables: split,
                suite: lic + 'class VarkaShapeSuite {\n@ParameterizedTest(name = "of {0}")\n'
                '@DisplayName("a template")\nvoid t(int i) {}\n}\n',
                SKIPS: skip % "another template of 1",
            },
            "skips-tsv:has no test named",
            True,
        )
        case(
            "a skip line kept in its old and its edited form, as a union merge leaves it",
            {
                tables: split,
                suite: lic + "class VarkaShapeSuite {}\n",
                SKIPS: skip % "a name split across two lines"
                + (skip % "a name split across two lines").replace("the reason", "another"),
            },
            "skips-tsv:names the test of line",
            True,
        )
        case(
            "'task 236' in a Varka file",
            {"sql/varka/plans/X.md": "Done in task 236.\n"},
            "task-number",
            True,
        )
        case(
            "'VARKA-236' in a Varka file",
            {"sql/varka/plans/X.md": "Done in VARKA-236.\n"},
            "task-number",
            False,
        )
        case(
            "a duplicate literal case id",
            {
                "m/src/test/java/VarkaBenchmark.java": lic + "emit(r, 1, loader, 7);\n"
                "emit(q, 1, loader, 7);\n"
            },
            "bench-ids",
            True,
        )
        case(
            "a computed block after a literal",
            {
                "m/src/test/java/VarkaBenchmark.java": lic + "emit(r, 1, loader, 7);\n"
                "emit(q, 1, loader, 7 + i);\n"
            },
            "bench-ids",
            False,
        )
        conf = 'buildConf("spark.sql.codegen.varka.x")\n  .doc("d")\n'
        case(
            "a Varka conf without a binding policy",
            {"m/Conf.scala": conf + "  .createWithDefault(1)\n"},
            "binding-policy",
            True,
        )
        case(
            "a Varka conf with one",
            {"m/Conf.scala": conf + "  .withBindingPolicy(P)\n  .createWithDefault(1)\n"},
            "binding-policy",
            False,
        )
        case(
            "a hard-coded usage range",
            {"dev/x.sh": "usage() { sed -n '17,40p' \"$0\"; }\n"},
            "shell:shell-usage",
            True,
        )
        case(
            "a usage range ended by a pattern",
            {"dev/x.sh": "usage() { sed -n '17,/^[^#]/p' \"$0\"; }\n"},
            "shell:shell-usage",
            False,
        )
        case(
            "JAVA_OPTS with -XX before build/sbt",
            {"dev/x.sh": "JAVA_OPTS=-XX:MaxVectorSize=16 build/sbt test\n"},
            "shell:shell-java-opts",
            True,
        )
        # A merge: a file the other side brings in is not the merge's, however it breaks a rule.
        sh("git", "checkout", "-q", "-b", "side")
        write("m/src/main/java/FromSide.java", "class FromSide {}\n")
        sh("git", "add", "-A")
        sh("git", "-c", "core.hooksPath=/dev/null", "commit", "-qm", "side")
        sh("git", "checkout", "-q", "-")
        write("m/src/main/java/Ours.java", lic + "class Ours {}\n")
        sh("git", "add", "-A")
        sh("git", "-c", "core.hooksPath=/dev/null", "commit", "-qm", "ours")
        sh("git", "merge", "-q", "--no-commit", "--no-ff", "side")
        saved_root = ROOT
        globals()["ROOT"] = tmp
        try:
            got = any("FromSide" in f for f in rule_license_header(Change(["--cached"])))
        finally:
            globals()["ROOT"] = saved_root
        if got:
            print("varka_lint selftest: a file a merge brings in: expected False, got True")
            fails += 1
        cases.append("a file a merge brings in")
        sh("git", "merge", "--abort")
        sh("git", "reset", "-q", "--hard", "HEAD~1")
        wf = ".github/workflows/build_and_test.yml"
        opens = "          if true; then\n"
        gate = (
            "            if ! echo \"$changed_files\" | grep -qE 'x$'; then\n"
            "              buf=false\n"
            "            fi\n"
        )
        closes = "          else\n            buf=false\n          fi\n"
        case(
            "a file gate undone by a later default",
            {wf: opens + gate + "            buf=true\n" + closes},
            "ci-gates",
            True,
        )
        case(
            "a default set before its file gate",
            {wf: opens + "            buf=true\n" + gate + closes},
            "ci-gates",
            False,
        )
        case(
            "a Guava import in Varka code",
            {"m/src/main/java/VarkaX.java": lic + "import com.google.common.base.X;\n"},
            "guava",
            True,
        )
        y, same = "m/src/test/java/VarkaY.java", "m/src/main/java/VarkaSameAnswer.java"
        for path, text, flagged in (
            ("m/src/test/scala/VarkaY.scala", "ok = a.isNaN && b.isNaN\n", True),
            (y, "return isNaN(t, want)\n    && isNaN(t, got);\n", True),
            (y, "if (leftNaN && rightNaN) {\n", True),
            (y, "Double.isNaN(s.get(L, at))\n    && Double.isNaN(o.get(L, at));\n", True),
            (y, "s = doubleToRawLongBits(w.get(o))\n    == Double.doubleToRawLongBits(g);\n", True),
            (y, "ok = a == b || two(r)\n    && nanBits(a, f) && nanBits(b, f);\n", True),
            (y, "ok = doubleToLongBits(a) == floatToIntBits(b);\n", True),
            (y, "ok = Double.compare(a, b) == 0;\n", True),
            (y, "ok = 0 == Double.compare(a, b);\n", True),
            (y, "ok = isNaN(a) && y > 0\n    && isNaN(b);\n", True),
            (y, "ok = isNaN(a) && // both\n    isNaN(b);\n", True),
            (y, "f(oracle.openNaN(0, r));\nok = isNaN(a) && isNaN(b);\n", True),
            ("dev/varka_canary/P.java", "ok = isNaN(a) && isNaN(b);\n", True),
            (y, "ok = isNaN(a) && y > 0 || isNaN(b);\n", False),
            (y, "ok = isNaN(a) && (y > 0 || z) && isNaN(b);\n", True),
            (y, 'ok = isNaN(a) && s.equals("a // b") && isNaN(b);\n', True),
            (y, "ok = isNaN(a) && /* c */ isNaN(b);\n", True),
            (y, "ok = isNaN(a) &&// c\n    isNaN(b);\n", True),
            (y, "ok = isNaN(a) && any(x -> { return x; }) && isNaN(b);\n", True),
            (y, "if (isNaN(a) && isNaN(b)) { return openNaN(root, row); }\n", False),
            (y, "ok = isNaN(a) // nan-compare: ok\n    && isNaN(b);\n", False),
            (y, "ok = !Double.isNaN(a) && !Double.isNaN(b);\n", False),
            (y, "ok = isNaN(a) && !isNaN(b);\n", False),
            (y, "z = doubleToRawLongBits(x) == doubleToRawLongBits(-0.0);\n", False),
            (y, "z = doubleToRawLongBits(x) != doubleToRawLongBits(Double.NaN);\n", False),
            (y, "long b = Double.doubleToRawLongBits(a);\n", False),
            (same, "doubleToRawLongBits(a) == doubleToRawLongBits(b)\n", False),
            (y, "ok = isNaN(a) && isNaN(b)\n    && oracle.openNaN(0, row);\n", False),
        ):
            case(f"nan-compare {flagged}: {text!r}", {path: text}, "nan-compare", flagged)
        for path, text, flagged in (
            (
                "m/src/test/java/VarkaZSuite.java",
                'for (String a : List.of("amd64", "x86_64")) {\n',
                True,
            ),
            (
                "m/src/test/java/VarkaZSuite.java",
                'var r = new Reading("amd64", "", null, 256);\n',
                False,
            ),
            (
                "m/src/test/java/VarkaZSuite.java",
                'List.of("amd64", "x86_64") // arch-list: ok\n',
                False,
            ),
            (
                "m/src/test/java/VarkaHostIsaSuite.java",
                'ok = isX86("amd64") && isX86("x86_64");\n',
                False,
            ),
            ("m/src/main/scala/Native.scala", 'case "amd64" | "x86_64" => "x86_64"\n', False),
            (
                "m/src/main/scala/VarkaNative.scala",
                'val a = arch == "amd64" || arch == "x86_64"\n',
                True,
            ),
            (
                "m/src/test/java/VarkaZSuite.java",
                'if (a.equals("aarch64") || a.equals("x86_64")) {\n',
                True,
            ),
            # One name twice is one architecture: the rule counts the distinct literals.
            ("m/src/test/java/VarkaZSuite.java", 'case "amd64" => 1\ncase "amd64" => 2\n', False),
            # A comment line names no list, wherever it sits in the comment.
            (
                "m/src/test/java/VarkaZSuite.java",
                ' * os.arch is "amd64" on Linux and "x86_64" on macOS\n',
                False,
            ),
            # Neither does a text block, whose content is text a message reads.
            (
                "m/src/test/java/VarkaZSuite.java",
                'String s = """\n  "amd64" or "x86_64"\n  """;\n',
                False,
            ),
            (
                "dev/varka_canary/MathHostProbe.java",
                'if (a.equals("amd64") || a.equals("x86_64")) {\n',
                True,
            ),
        ):
            case(f"arch-list {flagged}: {path}: {text!r}", {path: lic + text}, "arch-list", flagged)
        for path, text, flagged in (
            (
                "sql/catalyst/src/main/java/varka/XFault.java",
                "enum XFault {\n  private static volatile XFault planted = NONE;\n}\n",
                True,
            ),
            (
                "sql/catalyst/src/main/java/varka/XFault.java",
                "enum XFault {\n  private static final int OK = 1;\n}\n",
                False,
            ),
            # An annotation's `=`, braces or parentheses neither end a head nor hide a field.
            (
                "sql/catalyst/src/main/java/varka/XFault.java",
                'class XFault {\n  @SuppressWarnings({"x"}) static XFault planted;\n}\n',
                True,
            ),
            (
                "sql/catalyst/src/main/java/varka/XFault.java",
                'class XFault {\n  @Deprecated(since = "1")\n  static XFault planted;\n}\n',
                True,
            ),
            (
                "sql/catalyst/src/main/java/varka/XFault.java",
                "class XFault {\n  @Foo(a = 1) void m() { }\n  static XFault planted;\n}\n",
                True,
            ),
            # A fault held elsewhere is reported by its declared type.
            (
                "sql/catalyst/src/main/java/varka/Compiler.java",
                "class Compiler {\n  static volatile Options.FloatingFault planted = NONE;\n}\n",
                True,
            ),
            (
                "sql/catalyst/src/main/java/varka/Compiler.java",
                "class Compiler {\n  static final Options.FloatingFault NONE_ = NONE;\n}\n",
                False,
            ),
            # The name must hold Fault case-sensitively: a Defaults is no fault type.
            (
                "sql/catalyst/src/main/java/varka/Defaults.java",
                "class Defaults {\n  private static volatile Defaults planted;\n}\n",
                False,
            ),
        ):
            case(f"global-fault {flagged}: {path}", {path: lic + text}, "global-fault", flagged)
        suite = "sql/m/src/test/java/VarkaPinSuite.java"
        source = lic + 'class VarkaPinSuite {\n  @DisplayName("a long "\n      + "name")\n}\n'
        good = (
            '`VarkaPinSuite` case "a long\n  name", in `sql/m/src/test/java/VarkaPinSuite.java`.\n'
        )
        for label, register, flagged in (
            ("every name exists", good, False),
            ("a case of no such name", good.replace("a long", "a short"), True),
            ("only the start of a case's name", good.replace("\n  name", ""), True),
            ("a suite that is gone", good + '`VarkaGoneSuite` case "a long name"\n', True),
            ("a class that is gone", good + "`VarkaGone.member` holds it.\n", True),
            ("a file that is gone", good + "`sql/m/Gone.java`\n", True),
            ("no test case at all", "`VarkaPinSuite`\n", True),
        ):
            case(
                f"upstream register: {label}",
                {suite: source, REGISTER: register},
                "upstream-register",
                flagged,
            )
        base = "sql/m/src/test/scala/VarkaBaseSuite.scala"
        declared = (
            lic + 'abstract class VarkaBase {\n  test("a case") {}\n}\n'
            "class VarkaOnSuite extends VarkaBase\n"
        )
        other = "sql/m/src/main/java/VarkaMain.java"
        for label, register, expected, flagged in (
            ("a suite declared in another file", '`VarkaOnSuite` case "a case"\n', "", False),
            (
                "no such case in a suite declared in another file",
                '`VarkaOnSuite` case "no case"\n',
                "has no test case",
                True,
            ),
            (
                "a case of a class no test source declares",
                '`VarkaMain` case "a case"\n',
                "cannot be checked",
                True,
            ),
        ):
            case(
                f"upstream register: {label}",
                {base: declared, other: lic + "class VarkaMain {}\n", REGISTER: register},
                f"upstream-register:{expected or 'upstream-register'}",
                flagged,
            )
    if fails == 0:
        print(f"varka_lint selftest: ok ({len(cases)} cases)")
    return fails


if __name__ == "__main__":
    if "-h" in sys.argv[1:] or "--help" in sys.argv[1:]:
        print(__doc__)
        sys.exit(0)
    if sys.argv[1:2] == ["--selftest"]:
        sys.exit(selftest())
    sys.exit(run(sys.argv[1:]))
