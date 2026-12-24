# VARKA-806: Spark's catalyst job back under its three-hour limit

## 1. Where this came from

Row 806 of `PLAN.md`, filed on 23 December 2026 by the owner's word, after #2318's Build (run
51274111324 of MaxGekk/spark, attempt 2): Spark's job `api, catalyst, hive-thriftserver` (the
**module job** below) was cancelled at its 180-minute limit with every finished suite green. Its
Varka suites were about 130 of the 175 minutes of tests (104 by the JUnit reports, plus the
width audit's set-up, which runs before its first test and no report counts). The fork's sync of
Apache Spark waits on this row.

Two terms. A **scoped job** is one of the seven `Varka suites:` jobs of `build_and_test.yml`'s
`varka-scoped` job. A change's **scope** is what `dev/varka_scope.py` prints: `spark`, `scoped`,
`docs` or `none`.

## 2. The admission check, done

Read on 23 December 2026 from run 51274111324 (job logs, and the `test-results-*` artifacts).

1. **sql's Varka suites run twice today.** For scope `spark` the Build runs sql's three scoped
   jobs, and `sql - other tests` runs the same suites again: its JUnit reports hold the 93
   that `dev/varka_matrix.sh --defaults --list-suites --module sql` prints and the Arrow
   serializer's suite, about 29 minutes in all. The other three `sql -` jobs ran none. The
   comment above `varka-matrix-classes` says so ("the module matrix runs every Varka suite of
   both modules").
2. **A name pattern is not the scoped set.** The module job ran 185 catalyst classes named for
   Varka; `--list-suites --module catalyst` prints 176. Eight of the difference are fixtures
   nested in `VarkaSuiteHarnessSuite`. The ninth is `VarkaConditionLiftSuite`, a JUnit class in
   the `codegen` package with no `@VarkaSuite`, so no scoped job runs it. A filter by name would
   drop it to zero runs.
3. **The weekly run has the same fault.** `varka-weekly-matrix.yml` passes `build` and
   `varka-scoped` and no scope, so it runs the module jobs and all seven scoped jobs, and it
   passes no `build_timeout_minutes`, so its limit is the default 150. On run 50587789248 (20
   December, vecbricks/varka) its catalyst module job was cancelled at 151 minutes.
4. **A scope of `spark` does not mean catalyst is built.** `dev/is-changed.py -m catalyst` is
   false for a change to `sql/core` alone, and true for one to catalyst or core.
5. **The module job without Varka fits.** In two completed module jobs (runs 51106704675 and
   51167129835) catalyst's and api's other suites took 7 to 8 minutes by JUnit, and
   hive-thriftserver 28 to 31; apache/spark runs the same job in 50 to 54.
6. **The scoped catalyst jobs fit.** On four scoped Builds of 21 and 22 December (50773256851,
   50851893006, 50918661298, 51108895744) each of the four jobs took 18 to 41 minutes.
7. **`CHANGELOG.md` maps to `root`.** No entry of `varka_docs_regexes` and none of
   `ignored_file_patterns` matches it, so `determine_modules_for_files` gives `root`.

What the check would have rejected: an exclusion by `Varka*Suite` name (item 2), and a flag
keyed on scope `spark` (items 3 and 4).

## 3. The design

### 3.1 The mechanism

**One list.** The suites a module's jobs run are what `dev/varka_scoped_suites.sh` splits. It
gains `dev/varka_scoped_suites.sh <module> --list`, which prints that list, one fully qualified
name a line (the `--list-suites` output without its `@own ` marks, with sql's `--extra-suite`,
`ArrowCachedBatchSerializerSuite`), and exits before it touches `target/`.

**The module job leaves that list out.** `project/SparkBuild.scala` gains, beside
`VarkaEngineDependency`:

    object VarkaSuitesInOwnJobs {
      def settings(module: String) = Seq(
        (Test / testOptions) ++= {
          val root = (ThisBuild / baseDirectory).value
          val own = sys.env.get("VARKA_SUITES_IN_OWN_JOBS")
            .exists(_.split(',').contains(module))
          if (own) {
            val listed = scala.sys.process.Process(
              Seq(new File(root, "dev/varka_scoped_suites.sh").getPath, module, "--list"),
              root).!!.split('\n').toSet
            println(s"[info] VARKA-806: ${listed.size} suites of $module run in their own jobs")
            Seq(Tests.Filter(name => !listed.contains(name.takeWhile(_ != '$'))))
          } else {
            Nil
          }
        })
    }

enabled by two lines after `enable(VarkaCatalystVector.settings)(catalyst)`, one for `catalyst`
and one for `sql`. `takeWhile` drops a nested fixture with its suite. A script that fails or a
missing bash fails the task, since `!!` throws. With the variable unset, apache/spark, a laptop
and `dev/varka_matrix.sh` see no change. An unlisted suite stays in the module job, so no suite
can run nowhere.

**One output drives both sides.** The `precondition` job writes `varka-modules`: empty when
`varka_scoped` is false; else `catalyst,sql` when the scope is `scoped` or
`./dev/is-changed.py -m catalyst` prints `true`; else `sql`. Then:

- `build`'s job `env` gains `VARKA_SUITES_IN_OWN_JOBS:
  ${{ fromJson(needs.precondition.outputs.required).varka-modules }}`, one line.
- `varka-scoped`'s `matrix.module` becomes
  `fromJson(<required>.varka-modules == 'sql' && '["sql"]' || '["catalyst", "sql"]')`. A caller
  that passes `jobs` with no such key (the Build of master) gets both, as today.
- `varka-weekly-matrix.yml`'s `jobs` gains `"varka-modules": "catalyst,sql"`, so its module
  jobs leave the Varka suites to its scoped jobs.

So for scope `spark`, a change that builds catalyst gets catalyst's four jobs beside sql's
three; a change to `sql/core` alone gets sql's three, as today. `VARKA_JOBS`, the job names and
the cache rules do not change: catalyst's jobs save nothing on scope `spark`.

**The comments that become false** are rewritten in the same edit: the paragraph above
`varka-matrix-classes` that begins "A Spark change that builds catalyst or sql runs this job and
sql's three" (catalyst's jobs now run when catalyst is built; the lane walk, the emitted-bytes
verdict and the new tests' reruns come with them; the sql jobs still alone write the reach
record), the precondition's paragraph on "sql's three Varka jobs", the matrix's comment "sql's
alone beside Spark's module matrix", and the header of `dev/varka_scoped_suites.sh` ("beside it
only sql's varka-scoped jobs").

**`VarkaConditionLiftSuite`** gains `@VarkaSuite` (and its import from the `varka` package), so
the gate, the matrix and the scoped jobs find it; today a scoped change never runs it. It meets
the extension's rules (five `@Test`, each with a `@DisplayName`, no `@Nested`) and builds IR
only, so it asks no `skips.tsv` line.

**`CHANGELOG.md`** joins `varka_docs_regexes` as `r"CHANGELOG\.md$"` (`re.match` anchors it, so
only the root file), with these doctests: in `is_varka_doc`, `CHANGELOG.md` is True; in
`is_ignored_file`, False, beside its `README.md` example near the docstring's top (the sync
with apache/spark rewrites the function's body just below the docstring, so an example at its
end would conflict); in `varka_change_scope`, the four files of #2318 (`CHANGELOG.md`,
`README.md`, `sql/varka/plans/m8/PLAN.md`, `sql/varka/plans/m8/POST_EVERY_NUMBER.md`) give
`'docs'`.

### 3.2 What is deliberately unchanged

- `IntRangeOpsSuite`, `TruncLevelLeafSuite` and `WeekdayLeafSuite` (under `codegen/varka/`) carry
  no `@VarkaSuite` and are in no scoped list: they stay in Spark's module job, so nothing is
  dropped, but a change confined to Varka's files does not run them. Annotating them is a
  follow-up, not this row (each needs its `skips.tsv` reading first).

- The suite split, the weights and `dev/varka_suite_shards.py`: the four catalyst jobs are the
  ones scoped changes run now (row 516 owns their balance).
- `dev/varka_quote_check.py`'s file list: it does not read `CHANGELOG.md` and this row does not
  make it.
- `dev/varka_matrix_run.py` (it already reads both layouts) and `dev/varka_matrix_reuse.py`
  (it waits for the sql jobs only).
- Spark's module list, run-tests and tags.

### 3.3 Registered op counts

None: no kernel changes.

## 4. Files

| file | what |
|---|---|
| `dev/varka_scoped_suites.sh` | `--list`; the header's sentence |
| `project/SparkBuild.scala` | `VarkaSuitesInOwnJobs` and two `enable` lines |
| `.github/workflows/build_and_test.yml` | `varka-modules`, the env line, the matrix, comments |
| `.github/workflows/varka-weekly-matrix.yml` | the `varka-modules` key |
| `dev/varka_matrix_reuse.py` | the docstring's "sql's beside Spark's module matrix" |
| `dev/sparktestsupport/modules.py` | the regex and its doctests |
| `sql/catalyst/.../codegen/VarkaConditionLiftSuite.java` | `@VarkaSuite` |
| `m9/PLAN.md`, this file | the row and section 9 |

The upstream-owned hunks are one line in `build`'s `env` and the two `enable` lines; the rest is
in Varka's own blocks, so a sync of Apache Spark has little to conflict with.

## 5. Tests, and what each is for

- The doctests of 3.1, run by `python3 -m unittest discover -s dev/sparktestsupport/tests -t
  dev` (they fail on the old regexes).
- `dev/varka_scoped_suites.sh catalyst --list` holds `VarkaConditionLiftSuite`, and `sql
  --list` holds `ArrowCachedBatchSerializerSuite`: the two ways the list could miss a suite.
- **Every suite runs once**, on the PR's own Build. A suite of `--list` must have a report with
  a test in a scoped job's artifact and none in a module job's. Reruns by design do not count:
  the quiet step's retry, the assembly gate, the new tests' reruns and the option matrix. This
  is also the only proof that `Tests.Filter` reaches the JUnit suites under Spark's test
  grouping, which no check without a JVM can give. Run after the Build ends, from the worktree,
  with `R` the run id and `<fork>` the repository of `git remote get-url fork`:

      gh run download R -R <fork> -D <scratch>/r -p 'test-results-api*' \
        -p 'test-results-sql--*' -p 'varka-scoped-junit-*'
      python3 - <scratch>/r <<'EOF'
      import glob, subprocess, sys, xml.etree.ElementTree as ET
      def ran(pattern):
          found = set()
          for p in glob.glob(f"{sys.argv[1]}/{pattern}/**/TEST-*.xml", recursive=True):
              s = ET.parse(p).getroot()
              if int(s.get("tests")):
                  found.add(s.get("name").split("$")[0])
          return found
      module = ran("test-results-*")
      for m in ("catalyst", "sql"):
          listed = set(subprocess.check_output(
              ["dev/varka_scoped_suites.sh", m, "--list"], text=True).split())
          scoped = ran(f"varka-scoped-junit-{m}-*")
          print(m, len(listed), "missing:", sorted(listed - scoped),
                "twice:", sorted(listed & module))
      EOF

  Expected: both lines print `missing: [] twice: []`. The comparison was run on 23 December
  2026 over existing artifacts: run 51274111324's sql reports give `missing: []` and all 94
  twice, and run 51108895744's scoped reports give `missing: []` for catalyst's 176 and sql's
  94, none with zero tests. So the report names are the listed names.

`python3 dev/varka_matrix_shards.py --selftest` is about the option matrix's job packing, which
this row does not touch.

## 6. The measurement

The PR's own Build. Its build and workflow files map to the `root` module (on a laptop, set
`GITHUB_ACTIONS=true` to see it for `.github/`), and it edits a catalyst test source, so it is
the `spark`-scope change the row's "Done when" names, and runs every module job and all seven
scoped jobs. Read the job times with

    gh run view R -R <fork> --json jobs --jq '.jobs[] | select(.conclusion != "skipped")
      | "\(.name) \(((.completedAt|fromdate)-(.startedAt|fromdate))/60|floor)"'

and the module job's log for the `VARKA-806:` line of 3.1. Such a Build gains catalyst's four
scoped jobs and its module jobs drop about 160 minutes of tests; the description says both.

`CHANGELOG.md`'s half cannot be read off this Build. The doctest of #2318's files proves the
scope before the merge. The lead reads the first Build of a change to `CHANGELOG.md` alone: it
must run the jobs a documents-only Build runs, as run 51355188107 did (`Check changes`, `Varka
docs checks`, `Base image build`, `Linters, licenses, and dependencies`, and the report), and no
module or PySpark job.

### 6.1 Predictions, registered before the run

Read from the observed times of section 2, so no calibration ratio applies.

1. The catalyst module job takes 45 to 65 minutes (5 of set-up, the rest mostly
   hive-thriftserver). Over 75 fails the row.
2. Each catalyst scoped job takes at most 45 minutes. Over 60 fails the row.
3. `sql - other tests` takes 90 to 110 minutes, against 127 on #2318's Build.
4. The check of section 5 prints no missing and no doubled suite.

## 7. Risks

1. **`Tests.Filter` does not reach a JUnit suite** in the module job (which runs with
   `SERIAL_SBT_TESTS=1`, so without sbt's parallel test grouping). Section
   5's check shows it as `twice`; stop and report, do not add names by hand.
2. **A suite failed under the module job's JVM settings and not under the scoped runner's.**
   For scope `spark` catalyst's suites no longer run under sbt's. Scoped changes already run
   them only so, and the weekly run now does too.
3. **Four more jobs on such a Build** wait for the fork's slots behind the module matrix. The
   scoped jobs end well before the module jobs, so the Build's wall time should not grow.
4. **A catalyst change with long new tests** now reruns them five times in a catalyst job (a
   `fix` also builds the merge base). The job's limit is 150 minutes.
5. **`hive-thriftserver` alone grows.** The module job's margin under 75 minutes is what it
   leaves; a later row, not this one, splits it.
6. **No test stubs `dev/varka_scoped_suites.sh`** (its `VARKA_MATRIX` comment expects one; `git
   grep -n VARKA_MATRIX -- dev` shows only the script's own line), so `--list` is covered
   by the commands of 8.1 and by section 5's check only.

## 8. Sequencing

One part, one pull request, about 120 counted lines. The commit order: `--list` and the
`CHANGELOG.md` regex with its doctests; the suite's annotation; the build and workflow edits.

### 8.1 Part 806, the build sheet

- **Title:** `[VARKA-806] Run Varka's suites once, beside Spark's module jobs`
- **Branch:** `varka-806-catalyst-jobs`, from master.
  **Builder:** Sonnet-class.
- **Size:** about 120 counted lines (`dev/varka_msg_check.py size`): `--list` 8, `SparkBuild`
  30, the workflows 35, `modules.py` 15, the suite 3, the docstring 2, the row and section 9
  30.
- **No JVM on the laptop**: no sbt, no Maven, no `build/mvn`. The Build compiles and tests.
- **The rules of `m8/BUILD_SHEETS.md` sections 4 and 6 to 8 apply**, except their JVM steps.

**B0, the premises, before any edit.** Each prints what it says, or stop and report:

1. `grep -c 'enable(VarkaCatalystVector.settings)(catalyst)' project/SparkBuild.scala` prints
   `1`, and `git grep -c VARKA_SUITES_IN_OWN_JOBS -- ':!sql/varka/plans'` prints nothing.
2. `grep -c "varka-scope == 'spark'" .github/workflows/build_and_test.yml` prints `1`.
3. `dev/varka_matrix.sh --defaults --list-suites --module catalyst | grep -c ConditionLift`
   prints `0`.
4. `grep -c CHANGELOG dev/sparktestsupport/modules.py` prints `0`.

**Steps**, in order, each as 3.1 says:

1. `dev/varka_scoped_suites.sh`: `--list` (before the `mkdir -p target/varka-scoped`), its use
   line in the header, and the header's sentence.
2. `dev/sparktestsupport/modules.py`: the regex in `varka_docs_regexes` and the doctests.
3. `VarkaConditionLiftSuite.java`: `@VarkaSuite` and the import.
4. `project/SparkBuild.scala`: the object and the two `enable` lines. Keep lines within 100.
5. `build_and_test.yml`: `varka_modules` in `precondition` (set after `varka_scoped`, and
   `\"varka-modules\": \"$varka_modules\",` in the JSON right after the `varka-scope` key), the
   `env` line as the last entry of the `build` job's `env`, the matrix and the
   comments.
6. `varka-weekly-matrix.yml`: the key.
7. `dev/varka_matrix_reuse.py`: the docstring. `git grep -n "sql's" -- .github dev` shows the
   other sentences 3.1 lists; fix each that became false.
8. The row opens `**Started**` in `m9/PLAN.md`; section 9 says what was built.

**Checks**, with the expected output:

    bash -n dev/varka_scoped_suites.sh                               # nothing
    dev/varka_scoped_suites.sh catalyst --list | grep -c ConditionLiftSuite   # 1
    dev/varka_scoped_suites.sh sql --list | grep -c ArrowCachedBatch          # 1
    ls target/varka-scoped                       # No such file or directory (fresh worktree)
    python3 -m unittest discover -s dev/sparktestsupport/tests -t dev          # OK
    printf '%s\n' CHANGELOG.md | python3 dev/varka_scope.py           # docs
    python3 -c 'import sys, yaml; [yaml.safe_load(open(f)) for f in sys.argv[1:]]' \
      .github/workflows/build_and_test.yml .github/workflows/varka-weekly-matrix.yml  # nothing
    dev/lint-python --ruff                                            # passes
    actionlint .github/workflows/build_and_test.yml \
      .github/workflows/varka-weekly-matrix.yml     # no finding that origin/master lacks
    dev/varka_msg_check.py size                                       # under 1000

**The builder stops at a local commit** and reports (`m8/BUILD_SHEETS.md` section 7). The lead
reviews (`/code-review high`), runs the push scripts of `dev/varka_ops/` and opens the pull
request. After its Build the lead runs section 5's check and section 6's commands, and after the
merge writes the figures into section 9 and the row's state in a plan-only pull request, so no
second full Build is bought for them.

**Stop rules:** a B0 line that does not print what it says; a `missing` or `twice` suite in
section 5's check; a module job over 75 minutes or a scoped catalyst job over 60.

**Done when** the Build of a `spark`-scope change that touches a catalyst source runs Spark's
catalyst job in at most 75 minutes and each catalyst scoped job in at most 60, every listed suite
runs in exactly one of them, and a change to `CHANGELOG.md` alone runs the documents jobs only
(section 6's list). Not here: splitting `hive-thriftserver`, the weights, `benchmark.yml`.

## 9. Outcome

806 built on `varka-806-catalyst-jobs`, 23 December 2026, with no JVM on the laptop, so its Build
is the first compile and the first test run of it.

Built as 3.1 says: `--list` in `dev/varka_scoped_suites.sh`, `VarkaSuitesInOwnJobs` in
`project/SparkBuild.scala`, `varka-modules` in the two workflows, `CHANGELOG.md` among the
documents and `@VarkaSuite` on `VarkaConditionLiftSuite`. `--list` prints 177 suites for catalyst
(176 before the annotation) and 94 for sql, and the four catalyst shards of
`dev/varka_suite_shards.py` cover the 177 once each.

Adapted: the two branches of the test options are typed `Seq[TestOption]`; the docstring of
`dev/varka_matrix_reuse.py` is reflowed; the weekly workflow's header says what the new key is for.

Beyond section 4's table, from the branch's review: the comments on the fork's job slots in
`dev/varka_ci_admit.py` and on the PySpark jobs' `max-parallel` are recounted. The limits are
unchanged, so two admitted runs can queue at their widest. Left open by the review: the three
suites of 3.2 that no Varka job runs, and the "Report test results" check, which downloads only
`test-*` artifacts and so no longer lists Varka failures on a Spark-scope Build. The change counts
about 165 lines against the 120 of section 8.

Read from the Build, run 51439789240 (merged as #2324, `0b06e70afb2`). It compiles, and the four
predictions of 6.1 hold:

| # | predicted | read |
| ---: | :--- | :--- |
| 1 | the catalyst module job takes 45 to 65 minutes | 54 |
| 2 | each catalyst scoped job takes at most 45 minutes | 36 at most |
| 3 | `sql - other tests` takes 90 to 110 minutes | 98 |
| 4 | no suite is missing and none runs twice | none of 177 for catalyst and 94 for sql |

The `VARKA-806:` line in the module jobs' logs gives the same 177 and 94. The one red job is
`pyspark-ml`, on its four `torch.jit.script` errors, which are not of this change.

Still owed: the first Build of a change to `CHANGELOG.md` alone (section 6), which the lead reads.
