# The cold-start audit of 28 November 2026, third rerun

*Row 708 of `m8/PLAN.md` reruns the audit tasks that read "mostly" in `VARKA-708-readiness-audit-2.md`, with a cheaper model, on master `5d9a3a186e1`. The verdicts: (1) `unix_seconds` over NTZ, mostly; (2a) the red matrix unit, yes; (2b) the kernel no slower, mostly; (3a) start row 342's next part, mostly. The three reports follow, as written. Their fixes are in the change that commits this file; tasks 1, 2b and 3a are rerun after it merges.*

---

## Audit 708, rerun 3, report 1: make unix_seconds over a TIMESTAMP_NTZ column fuse

Repository head: 5d9a3a186e1

### 1. Verdict

From the repository alone I could start this task with no question: **mostly**. I knew the correct first action ("stop and report, do not port") after about 46 KB, and every fact came from a document. The one wrinkle is that the stop rule gives a firm answer and the census gives a wrong-looking one.

Biggest obstacle: the task as worded ("make it fuse") is blocked by the documents themselves. `unix_seconds` is census scope `out` with a reason that names only the zoned type (LTZ). Its owning row, 667, is **Filed** in milestone 9. It waits on rows 656 (**Planned**) and 659 (**Filed**). Milestone 9 "has not started" (`sql/varka/plans/m9/PLAN.md` decision 18, line 74). Under the "stop and report" rule of `ADDING_AN_EXPRESSION.md` lines 53-62, I port nothing. The census `reason` column says nothing about NTZ, so an agent that read only the census would not learn that the NTZ half is deferred to 667.

### 2. The path I took (documents, in order, bytes)

1. `AGENTS.md` (root; `CLAUDE.md` is the same file): 8,188 bytes. It says to read `sql/varka/AGENTS.md` next.
2. `sql/varka/AGENTS.md`: 19,819 bytes. It says "Starting a row", "Adding an expression ... `ADDING_AN_EXPRESSION.md`", and "coverage.json lookup".
3. `sql/varka/ADDING_AN_EXPRESSION.md`: 17,822 bytes. Step 0 gave the exact lookup commands.
4. `sql/varka/MAP.md`: 18,663 bytes. It was not needed for this answer, and I read it only to locate the compiler family (see OVERLOAD).
5. Targeted reads (excerpts): `coverage.json` (grep only, 507 KB file), `plans/m8/census.tsv` (one line), `dev/varka_census.py` lines 190-206, `plans/m9/PLAN.md` lines 60-80, 228-238 and the row 667 line, `plans/README.md`, `plans/m9/VARKA-654.md` and `VARKA-656.md` (grep lines).

I knew my first action after documents 1 to 3: about 45.8 KB, 3 files. Documents 4 and 5 only confirmed.

### 3. Plan for the task

Step 0 outcome (all from `ADDING_AN_EXPRESSION.md` Step 0, commands run, no JVM):

- No coverage row: `grep -n '"sql" : ".*unix_seconds(' sql/varka/coverage.json` printed nothing. [from a document, ADDING_AN_EXPRESSION.md:25]
- Census: `awk -F'\t' '$1=="unix_seconds"' sql/varka/plans/m8/census.tsv` printed `unix_seconds UnixSeconds datetimeExpressions out TIMESTAMP with local time zone: owner's decision, 14 October 2026`. [from a document, line 29]
- Owning row: `dev/varka_census.py:197-202` comment says the NTZ half is "not LTZ's decision: row 667 opens it after row 654's part b". `grep -nw unix_seconds sql/varka/plans/m*/PLAN.md` led me to `plans/m9/PLAN.md:732`, row 667. [from a document, lines 38-45]
- Row 667: **Filed**, "rows 656 and 659 first", in a milestone that has not started. 656 is **Planned**, 659 is **Filed**. [from a document, lines 46-62]

Verdict by the document's rule: stop and report. Port nothing, create no worktree. `dev/varka_task_new.sh` is not run: the task did not name a row I may take, and rule 5 in lines 62-64 says "the row is yours when you were given it". I was given a function name, not a row. [my reading of lines 53-64]

If the owner then says "build row 667 now" (hypothetical, and the owner's word is required by `plans/README.md` line 14-16):

1. `dev/varka_plan_rows.py row 667` (reads the row). [from a document, sql/varka/AGENTS.md:20]
2. `ls sql/varka/plans/m*/VARKA-667.md`: none exists, so run origin/master's `dev/varka_task_new.sh 667 "<title>"` (`--help` for arguments; AGENTS.md:28). [from a document]
3. Read `.agents/plans.md`, fill the admission check; first commit is the plan. [from a document, AGENTS.md:31]
4. Compiler: the arm for `UnixSeconds` goes in `VarkaTimeCompiler.java` (holds NTZ and TIME fields, `ADDING_AN_EXPRESSION.md:148`); path `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/`. There is no `UnixSeconds` in any compiler today (`grep -rn UnixSeconds sql/catalyst/src/main/java` is empty). [from a document + my grep]
5. Lowering: floor division of the microsecond long by 1,000,000. The long-lane rule at `ADDING_AN_EXPRESSION.md:90-101` says `10^6 = 2^6 * 15,625` is refused by `floorDivLong` unguarded, so wrap the child in a `GuardedRange` (`VarkaTimeCompiler.dayTimeToLong` is the model). It needs a `domain` in the coverage row. A new IR node is probably not needed (`ConstDivide` exists). [from a document; "no new node" is my guess]
6. Guard against the other input types: `case UnixSeconds u when VarkaTypes.isNtz(...)` (line 103-106). [from a document]
7. Check: `dev/varka_emit.sh "unix_seconds(ntz)" --columns ntz:timestamp_ntz` should end `FusedOutput(<n>)` (JVM); `build/sbt 'catalyst/testOnly *VarkaExpressionCompilerSuite -- -z "<words>"'`. [from a document, lines 151-156]
8. Step 6: `build/sbt 'sql/testOnly *VarkaDifferentialHarnessSuite'`. Step 7: add a row to `VarkaCoverageSuite` `families` (family "TIMESTAMP_NTZ columns") with `domain`; maybe fixtures in `VarkaCoverageDifferentialSuite`; edit the `unix_seconds` line in `plans/m8/census_curated.txt` and the exclusion in `dev/varka_census.py` (its `NAME_EXCLUSIONS` entry). [from a document, lines 33-36, 172-186; the exclusion edit is my inference, see log]
9. Regenerate: `dev/varka_bg.sh start regen -- dev/varka_regen_generated.sh --all`, then `dev/varka_bg.sh wait regen 100`; done at `varka regen: done`. [from a document, ADDING_AN_EXPRESSION.md:204-209; AGENTS.md:211-227]
10. Step 8 benchmark: `dev/varka_bench_ids.sh <Class>` (my guess for the class: the NTZ one; no document names it for this function).
11. Close: `python3 dev/varka_plan_lint.py --offline`, `dev/varka_precommit.sh --install-hook`, `dev/varka_ops/pre-pr-slot.sh <w>`, `/code-review high`, `dev/varka_ops/mark-reviewed.sh`, `dev/varka_ops/open-pr.sh ...`. [from a document, lines 230-253]

"Done" for the real task: the coverage row and `coverage.json`/docs block regenerated, census `fused_today` has `ntz`, plan lint at `0 finding(s)`, row marked in bold, Build and matrix green, merged by the owner. "Done" for this audit: stop and report as in the first paragraph.

Tools used and how I found them:
- `dev/varka_plan_rows.py`, `dev/varka_task_new.sh`: named in `sql/varka/AGENTS.md`; arguments for `task_new` given there (`<n> "<title>"`, `--part`, `--dry-run`, `--help`); `plan_rows` `row <n>` given there. I ran only `plan_rows row 667` (read-only).
- `dev/varka_census.py`: named in `ADDING_AN_EXPRESSION.md:36`; `--check` and no-arg arguments given there.
- `dev/varka_emit.sh`: argument form in `ADDING_AN_EXPRESSION.md:151` and its own header comment; I read the header only.
- `dev/varka_regen_generated.sh --all`, `dev/varka_bg.sh start|wait`: arguments given in documents.
- `dev/varka_ops/*`: named in `ADDING_AN_EXPRESSION.md:230-253`; `dev/varka_ops/AGENTS.md` and `INDEX.md` exist and I did not read them (not needed to stop).

### 4. Log

GOOD
- `ADDING_AN_EXPRESSION.md` Step 0 (lines 21-67): exact commands, each column of `census.tsv` named, and an explicit stop rule. It answered the whole question in minutes. Keep.
- `ADDING_AN_EXPRESSION.md:43-45`: names `unix_seconds` explicitly and points to the comment in `NAME_EXCLUSIONS`. It saved a search.
- `sql/varka/AGENTS.md:7-8` and MAP.md "Which file holds one expression's arm" (line ~ 250 of MAP.md): lookup chains are short.
- `sql/varka/AGENTS.md:56-58`, "Read before acting" list: every pointer has a trigger condition.
- `plans/README.md:8-16`: one text names the milestone in flight.

GUESS
- `ADDING_AN_EXPRESSION.md:64`: "the row is yours when you were given it". My task gave a function, not a row. I guessed that does not count. One sentence in Step 0: "a task phrased as a function name is not a row: look it up, and if the row's milestone has not started, report".
- Which exclusion entry to edit once 667 opens: `dev/varka_census.py` `NAME_EXCLUSIONS` (line ~200, `"unix_seconds": LTZ`) versus `census_curated.txt`. Lines 33-36 explain the two inputs but do not say which changes when an `out` function becomes `in`. A sentence there would fix it.
- Which benchmark class carries an NTZ conversion case (Step 8 says "a new family gets its own class" and nothing about NTZ).

SEARCH
- Finding the owning row of `unix_seconds`: three greps (`plans/m*/PLAN.md`, then m9/m10 plans). The doc at Step 0 item 3 gives this chain, so only about 2 minutes. Not a defect, but the census row should carry the row number (see change 2).

CONFLICT
- `plans/m8/census.tsv` (generated from `dev/varka_census.py:200`): `unix_seconds ... out ... TIMESTAMP with local time zone: owner's decision, 14 October 2026`. Versus `dev/varka_census.py:197-199`: "their NTZ half is not LTZ's decision: row 667 opens it". The census says `out` for the function with an LTZ-only reason, so a reader sees an NTZ exclusion that the code comment says does not exist. The rule at `ADDING_AN_EXPRESSION.md:59-61` says "a reason that looks wrong for your type is a finding to report", so the document covers it, but the census reason cell should say "NTZ: row 667 (milestone 9)".
- `ADDING_AN_EXPRESSION.md:56-58`: "Milestone 8 is the open one. Milestone 9's rows are planned and not started" versus `plans/m9/PLAN.md:732` row 667 "Filed" and `VARKA-654.md:1035` ("`unix_seconds ... admit ntz beside ltz`", the census rule of part b). Not contradictory, but a reader could think part b already moved the NTZ half into scope. Check the census_curated state: I did not open `census_curated.txt`.
- `VARKA-656.md:949` has `case UnixSeconds _ -> notYet("unix_seconds", 667)` in a plan sketch, while the real compiler has no `UnixSeconds` arm (grep empty). Plan code versus tree; it is a plan, so fine, but I could not tell whether it is meant to land in 656.

STALE
- None found in the commands I ran. The `grep` in Step 0 item 1 prints nothing and is correct for "does not fuse"; Step 0 item 2 prints exactly as described. `plans/m8/rows/` does not exist (no rows moved yet) and the doc says "or" so that is fine.

DEAD END
- `ADDING_AN_EXPRESSION.md:44`: "`plans/m9/VARKA-654.md` (the census of the zoned TIMESTAMP)" is 1,600+ lines. It names `unix_seconds` at lines 629, 644, 970, 1035, 1495, 1643; only line 644 and 1035 answer the question. No pointer says which section. Not a dead end, but costly.
- There is no `plans/m9/VARKA-667.md`; row 667 has only the one table line, and its "Done when" is generic. A reader who wanted the lowering design finds none (expected for a Filed row).

OVERLOAD
- `MAP.md` (18.6 KB): I read it whole because `AGENTS.md:7-8` says to read it "to find where something lives". For this task it was not needed (Step 0 decided). `AGENTS.md` itself (19.8 KB) includes long sections (processes, pull requests, TODO policy) that a stop-and-report task did not need: about 12 KB. The root `AGENTS.md` repeats Spark's pre-flight (about 1.5 KB) it says to skip.
- `coverage.json` is 507 KB; the grep approach given by Step 0 avoided it. Good.

### 5. The five changes to the documents that would help most

1. `plans/m8/census.tsv` source (`dev/varka_census.py` line ~197-202, `reason` text for `unix_seconds`, `unix_millis`, `unix_micros`): reason should read "NTZ and LTZ microsecond: row 667 (milestone 9, not started); LTZ: owner's decision 14 Oct 2026". Then Step 0 item 2 alone answers, with the row number in the cell.
2. Add a `rows` value to those `out` census lines (the `rows` column exists and is empty for `out`), so Step 0 item 3's greps are not needed.
3. `ADDING_AN_EXPRESSION.md` Step 0, before the numbered list: "If you were given a function and no row number, a Step 0 stop is the correct finished result; write it as `<f>: out/owner row <n>/milestone <m>` and end."
4. `ADDING_AN_EXPRESSION.md:44`: give the sections of `VARKA-654.md` (4.x numbers) instead of the file, or drop the pointer now that `dev/varka_census.py`'s comment answers.
5. `sql/varka/AGENTS.md` top, after the MAP pointer: "Whether a function may be ported now is `ADDING_AN_EXPRESSION.md` Step 0 (five commands, no JVM); read nothing else until it answers." It would have cut about 19 KB of reading for this kind of task.

### 6. Did the code's structure block me?

No. I met no code in the end, because the stop rule applied. The only code facts I used were `dev/varka_census.py:190-206` (clear comment) and a grep showing no `UnixSeconds` arm in `sql/catalyst/src/main/java` (that is the compiler side, so the answer "not fused today" is consistent with `coverage.json`). Documents were the only issue.

---

## Audit 708, rerun 3, report 2: debug a matrix failure, and show a kernel got no slower
Repository head: 5d9a3a186e1

## 1. Verdicts
- (a) From the repository alone I could start this task with no question: **yes**. The path from a red run to a failing test, its configuration, its log and a local rerun is a numbered recipe.
- (b) From the repository alone I could start this task with no question: **mostly**. The recipe is exact, but no entry document points to it. It sits in the middle of a 70 KB file.
- Biggest obstacle: the pointer for (b). `sql/varka/AGENTS.md` has no line for "show a kernel got no slower". The recipe (`sql/varka/skills/benchmarking.md`, "Start here", point 4) is reached only through `.agents/measurements.md`, which is listed for "making a performance claim". A second, smaller obstacle: no document says whether an agent may itself dispatch `gh workflow run benchmark.yml`. The root says external operations need user approval, and the benchmark docs only show the command.

## 2. Path (bytes read before I knew the first action)
1. `AGENTS.md` (root, 8188 B; I read the first 60 lines): "Read `sql/varka/AGENTS.md` next".
2. `sql/varka/AGENTS.md` (19819 B): section "A red option matrix" answers (a) in full. After 2 files and about 28 KB I knew my first action for (a).
3. `sql/varka/.agents/ci-triage.md` (5922 B), `.agents/option-matrix.md` (2787 B), `.agents/measurements.md` (4848 B): about 13.5 KB. Measurements has the one-sentence pointer for (b).
4. `sql/varka/skills/benchmarking.md`, lines 1-140 of 70916 B ("Start here"): about 8 KB. This answers (b).
5. Checked against the tree: headers of `dev/varka_matrix.sh` and `dev/varka_bench_pair.sh`, inputs of `.github/workflows/benchmark.yml`, artifact layout in `.github/workflows/varka-option-matrix.yml`, `.agents/tools.md` lines 33-50 and 165-210, `dev/varka_ops/INDEX.md`, `MAP.md` lines 104-113.
Total: about 14 files and 75 KB to be sure of both halves; under 30 KB before the first action of (a).

## 3. Plan
Neither half edits a file unless the red test needs a fix. Each line is "doc" (from a document) or "guess".

(a) Debug a red matrix
1. Find the run (doc: `sql/varka/AGENTS.md` "A red option matrix" 1-2; `.agents/ci-triage.md`). The run link is on the PR, posted by `matrix-link.sh`. List runs with `gh run list -R vecbricks/varka --workflow varka-option-matrix.yml --json databaseId,displayTitle`. The title reads "Varka option matrix of #<pr> at <sha>" (doc: ci-triage).
2. The "Option matrix: report" job summary lists each configuration's result, which gives the red bin, e.g. `b021` (doc).
3. `gh run download <run id> -R <repo> -n varka-option-matrix-<bin>`. If the bin was rerun, fetch the earlier artifact by id: `gh api repos/<repo>/actions/runs/<id>/artifacts` (doc: ci-triage).
4. Read `<bin>-failed/units.txt`. Each line is `exit N: <configuration>|<module>|<suites>`, which gives configuration, module and suite (doc). Rule out a non-test failure first (straggler, download, cancel); rerun with `gh run rerun <id> -R <repo> --failed` (doc: ci-triage).
5. The log is `<bin>-u<k>/runs/<configuration>/<module>-<bin>-<k>[-<part>]/run.log`, plus `junit/*.xml`. Run `grep -n 'FAILED \*\*\*' run.log` for the test's full name and message (doc: AGENTS and ci-triage; I checked the layout against `varka-option-matrix.yml` lines 670 and 816-830 and it matches). For an `isa=...` configuration, read `skills/testing-and-debugging.md` line 1694 first (doc).
6. Rerun locally from the worktree root, started with `dev/varka_bg.sh` (doc: AGENTS "Processes"):
   `dev/varka_bg.sh start repro -- dev/varka_matrix.sh --module <module> --config <configuration> --suites <Suite> --test "<test name text>" --jvm-arg -Dvarka.series.size=4`
   then `dev/varka_bg.sh wait repro 100`, repeated until it prints "repro: exited N". Output is `target/varka-matrix/runs-test/<configuration>/<module>[-<k>]/run.log` (doc). For a platform, use `--defaults --platform isa=avx2 --jvm-arg -XX:UseAVX=2 --jvm-arg -XX:MaxVectorSize=32` instead of `--config` (doc).
7. Debug: compare with the defaults, which the runner runs beside the configuration (doc: matrix.sh header). The method is "Progressive Isolation" (`testing-and-debugging.md` line 51; my guess that it is the right section). For a fuzz failure, replay with `-Dvarka.fuzz.seed=<seed> -Dvarka.fuzz.only=<iteration>` (doc: option-matrix.md), passed as `--jvm-arg` (my guess). For a kernel failure, replay with `dev/varka_emit.sh --replay <file>` (doc: testing-and-debugging line 1494).
8. Decide: a wrong answer is a bug; a configuration that breaks the test by design gets a `skips.tsv` line (doc: option-matrix.md; worked recipe in ci-triage, "A failed unit that a configuration breaks by design"). Check with `python3 dev/varka_lint.py sql/varka/matrix/skips.tsv` (doc).
9. Before commit: `.agents/checks.md`. Before push: `.agents/pull-requests.md`, then `dev/varka_ops/pre-pr-slot.sh`. Run `/code-review high` before opening a PR (doc; not read in full, out of scope).
10. Done: the unit is green locally under that configuration, and the matrix rerun is green on the branch (doc: AGENTS step 6).

(b) Show a kernel got no slower
1. Find the class that times the kernel: `git grep -l '<f>(' -- 'sql/*Varka*Benchmark*'` (doc: measurements.md), or `MAP.md` lines 104-113 (kernel benchmarks are `sql/catalyst/src/test/java/org/apache/spark/sql/Varka*Benchmark.java`, results in `sql/catalyst/benchmarks/`), or `benchmarking.md` "Before pricing a shape, look for the benchmark that already priced it" (doc).
2. CI route, with the PR open: `gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f pair=true -f class=<Class> -f rounds=5`. Leave `expected-cpu` blank for a pair (doc: benchmarking.md "Start here" 2 and 4).
3. Read the verdict in the job summary or in `summary.md` of artifact `benchmark-pair-1-<Class>`. Pass is "no row slower by 10% by both the median and the best". A failed job that has a table is the verdict, not a broken run (doc).
4. Calibrate with an A/A pair, `-f base=HEAD` (doc).
5. Laptop route: `dev/varka_bench_pair.sh <module> <Class> [--rounds N --threshold P]`, where module is `catalyst` or `core` (module choice: my guess from the results directory). Needs an idle machine; start it with `dev/varka_bg.sh` (doc; I read the header).
6. If the class has a band file, read moves against it; to compare stored files use `dev/varka_bench_diff.py --git <rev> <file>` (doc). Quote only numbers that sit in a committed results file (`dev/varka_quote_check.py`, a gate step) (doc).
7. Done: the pass line is quoted in the PR description, with the A/A noise if a row sits near the threshold (doc and my reading).

## 4. Log
GUESS
- G1. `sql/varka/AGENTS.md` "A red option matrix" step 4 and `.agents/tools.md` 33-50: whether the local rerun needs the heavy lock. Tools.md says `dev/varka_matrix.sh` takes none; AGENTS says to start long commands with `varka_bg.sh`. They fit only by reading both. Fix: one sentence under step 4, "no `flock` needed; start it with `dev/varka_bg.sh`".
- G2. How to pass `-Dvarka.fuzz.seed` and `-Dvarka.fuzz.only` through the matrix runner. `option-matrix.md` names the flags and `varka_matrix.sh --jvm-arg` exists, but no document ties them. Fix: one line, "add them as `--jvm-arg`".
- G3. Whether I may dispatch `gh workflow run benchmark.yml`. Root `AGENTS.md` says "Always get user approval before external operations"; `benchmarking.md` lines 9-60 only say "dispatch". Fix: say in "Start here" 4 whether a builder may dispatch or must ask.
- G4. "Debug it": no document says how to get more out of the runner JVM (print, debugger). Only the generic "Progressive Isolation" (`testing-and-debugging.md` 51-58). Fix: a line in AGENTS step 4 naming `--jvm-arg` as the way in.

SEARCH
- S1. Which file holds the (b) recipe. I found it through `measurements.md` line 28, then `benchmarking.md` line 9. `sql/varka/AGENTS.md` "Read before acting" has no line for it, only "Before making a performance claim ... read measurements.md". About five tool calls. Fix: a bullet in "Read before acting".
- S2. The module argument of `dev/varka_bench_pair.sh` for a given class: found in `MAP.md` 104-113 and `ls sql/*/benchmarks`. Neither `measurements.md` nor the pair header says how to derive it. Fix: in `benchmarking.md` "Start here" 4, "module = the directory the class's results are in".

CONFLICT
- C1. Root `AGENTS.md` "Investigations": "A PR's CI failures: `.agents/pr-ci-failures.md`". That file uses `gh api repos/apache/spark/pulls/<PR>` (line 9), wrong for this repo. `ci-triage.md` line 3 says the root's runbook is Spark's, but only a reader already there sees that. Fix: in the root's Varka list, "A Varka branch's red CI: `sql/varka/.agents/ci-triage.md`, not `.agents/pr-ci-failures.md`".
- C2. Root "Pull Requests" still reads as Spark's flow ("Always get user approval ... Use `gh pr create`") while the Varka list says to use `dev/varka_ops/` scripts. The list says it "replaces" the first two bullets, but it is not stated whether "Always get user approval" holds for a workflow dispatch.
- C3. Thresholds: `measurements.md` says re-run any claim under ~1.3x; `benchmarking.md` says the pair fails at 10% and a geometric mean within 3% is noise. The doc says "they do not compete", so it is resolved, but only after reading all three.

STALE
- None found. Checked and present: `dev/varka_bg.sh`, `dev/varka_matrix_bins.py` (PLATFORMS at line 132), `dev/varka_bench_regen.sh`, `dev/varka_bench_diff.py`, `dev/varka_task_new.sh`, the `benchmark.yml` inputs (`pair`, `rounds`, `base`, `threshold`, `expected-cpu`), the `units.txt` path, and the headings cited in `benchmarking.md`.

DEAD END
- D1. Root `AGENTS.md` "Investigations" pointer (C1): leads to a text for another repository.

OVERLOAD
- O1. `testing-and-debugging.md` is 130 KB with about 70 headings in order of learning. The generic debugging heading is at line 51 and the matrix-relevant one at line 1694. I grepped headings; reading it through would not be an option.
- O2. `.agents/tools.md` is 30 KB; I used about 100 lines of it.
- O3. `benchmarking.md` is 70 KB; "Start here" (first 140 lines) was enough, but nothing at the file's top says so beyond that heading.
- O4. `sql/varka/AGENTS.md` (19.8 KB) is mostly sections neither half needs (expressions, TODO policy, process rules); about 70% unused, but they are headed, so skipping was easy.

GOOD
- GD1. `sql/varka/AGENTS.md` "A red option matrix" 1-6: terms defined, artifact name, file names, exact local command, done condition. Every path I checked against the workflow matched.
- GD2. `.agents/ci-triage.md`: the not-a-test-failure list, the rerun-artifact trap, `grep 'FAILED \*\*\*'`, and a worked skips recipe.
- GD3. `benchmarking.md` "Start here": five numbered points with the exact `gh workflow run` line, the pass line and how to read a failed job.
- GD4. `dev/varka_matrix.sh` and `dev/varka_bench_pair.sh` headers: examples for each option; `--help` prints the header.
- GD5. `measurements.md` line 28: a one-sentence pointer to both the CI and the laptop route.

Tools and how I found them
- `dev/varka_matrix.sh`: named in AGENTS step 4 with arguments; confirmed in its header (`--platform`, `--test`). Not run.
- `dev/varka_bg.sh`: AGENTS "Processes", with `start`/`wait`/`stop`; arguments documented.
- `gh run list/download/view`, `gh run rerun`: arguments documented in ci-triage and AGENTS.
- `dev/varka_bench_pair.sh`: found via measurements.md; arguments in its header.
- `gh workflow run benchmark.yml`: command line in benchmarking.md; inputs confirmed in `.github/workflows/benchmark.yml`.
- `dev/varka_lint.py`, `dev/varka_emit.sh --replay`: named in documents; arguments not read.
- `dev/varka_bench_diff.py`: documented in measurements.md.

## 5. Five changes to the documents
1. `sql/varka/AGENTS.md`, "Read before acting": add "To show a kernel got no slower, or to run a before/after benchmark: `skills/benchmarking.md`, 'Start here' (point 4 has the dispatch and the verdict)". It is the missing entry for (b).
2. Root `AGENTS.md`, Varka list: "A red CI run or option matrix of a Varka branch: `sql/varka/.agents/ci-triage.md` and `sql/varka/AGENTS.md` 'A red option matrix', not `.agents/pr-ci-failures.md`".
3. `sql/varka/AGENTS.md`, "A red option matrix" step 4: add that the command is long (start it with `dev/varka_bg.sh`), takes no heavy lock, and how to pass a fuzz seed (`--jvm-arg -Dvarka.fuzz.seed=<seed> --jvm-arg -Dvarka.fuzz.only=<n>`).
4. `skills/benchmarking.md`, "Start here" 4: say whether an agent may dispatch the workflow itself or must ask, and that the laptop tool's module is `catalyst` or `core`, by the class's results directory.
5. `skills/testing-and-debugging.md`, top: an index of its headings by task ("a red matrix unit", "a kernel failure", "a platform bin", "fuzz"). It would remove the need to grep a 130 KB file.

## 6. Did the code's structure block me
No; the documents, not the code, were the issue. I opened no class. The one near-miss is layout: kernel benchmarks (`sql/catalyst/src/test/java/.../Varka*Benchmark.java`) and their results (`sql/catalyst/benchmarks/`) are in different places, and query benchmarks are in `sql/core`. `MAP.md` 104-113 states it correctly, so it did not block me.

---

## Audit 708, rerun 3, report 3a: start row 342's next part
Repository head: 5d9a3a186e1

### 1. Verdict
From the repository alone I could start this task with no question: **mostly**.
Biggest obstacle: the documents name the next part (342d) and say it may start, but the git state
(not any document) shows 342d already built today on a branch held by a live worktree
(`varka-342-intervals`, last commit 14 Dec 16:49, and `varka-342q` stacked on it). No plan or row
text records that. AGENTS.md says a branch someone else holds is theirs and to ask, so the true
answer is "342d is taken; ask". Without the `git branch` check a builder would redo it.

### 2. Path taken (bytes read before the first action was known)
1. `AGENTS.md` (8188 B; CLAUDE.md is the same file) - points to `sql/varka/AGENTS.md`.
2. `sql/varka/AGENTS.md` (19819 B) - "Starting a row" and "A row that already has a plan".
3. `dev/varka_plan_rows.py row 342` (about 8 KB on ONE line).
4. `sql/varka/plans/README.md` (first 60 lines, about 4 KB) - milestone 8 in flight.
5. `sql/varka/plans/m8/VARKA-342.md` lines 1-260 and 762-821 (about 30 KB of its 121 KB) - A.1 "Left",
   A.5 parts table, the 342d sheet, A.8, A.12.
At step 5 (about 60 KB read) I knew the part (342d) and its wait (343b2a2). Then I read
`.agents/pull-requests.md` (4.7 KB), `.agents/checks.md` (1.7 KB), `plans/m8/BUILD_SHEETS.md` (50 lines).
Not read: `.agents/tools.md` (30 KB), `.agents/plans.md`, `.agents/kernels.md`, `VARKA-343.md` A.5.0.

### 3. Plan
Which part: **342d**, "Fuse a year-month interval times a floating factor" (from VARKA-342.md A.1 "Left"
and the A.5 table: order 342d, 342e, 342q, 342r; 342d waits on 343b2a2 only).
May it start: waits on 343b2a2 - merged (PR #2060 `06fce825700` on origin/master; B0 greps below confirm).
342e needs 343b2b: NOT merged (`grep -c emitAssembly VarkaConversionLowering.java` prints 0). 343L
credit-level: merged (#1923). But see section 4, CONFLICT 1: branches already hold 342d.
- B0 premises, all run read-only in this tree: A.3 items 2,3,6,7 print 1,4,2,0 (ok); `static
  GuardedRange floating` 1; `narrowsAnIntAtRoot` 2; `"a conversion from "` 0; the suite file absent;
  `ym_times_num` line 211 has `ym~,int~`; `688414d4e10` exists; `fp_half_up.smt2` exists. (from the sheet)
- Worktree: `dev/varka_task_new.sh 342 --part 342d --dry-run` then without (AGENTS.md "A row that
  already has a plan" step 4; run origin/master's copy from the main checkout). The sheet's branch is
  `varka-342d-ym-product` (sheet). I did not run it (it fetches).
- Hooks: `dev/varka_precommit.sh --install-hook` (BUILD_SHEETS 1.3).
- Edits, in the sheet's order (342d step 1): `VarkaNodeCompiler.java` (pass list, switch split),
  `VarkaIntervalCompiler.java` (imports, `multiply` statement, javadocs, `floatingProduct`,
  `scaledHalfUp`), new `VarkaEmitterIntervalScaleSuite.java` (from `688414d4e10`, minus
  `dayTimeAtAvx2`), `VarkaExpressionCompilerSuite.scala`, `VarkaProofFiles.java`,
  `VarkaCoverageSuite.scala` (3 rows), `VarkaFloatingArithmeticBaselineBenchmark.java`,
  `VarkaFloatingLaneSuite.scala`; then `census_curated.txt` line `ym_times_num`; `m8/PLAN.md` row 342
  prefix; `VARKA-342.md` section 10 "342d as built" (all from the sheet).
- Commands (sheet): `export SPARK_LOCAL_IP=127.0.0.1; export VARKA_HEAVY_LOCK=...` (BUILD_SHEETS 2); 1.
  `flock "$VARKA_HEAVY_LOCK" build/sbt catalyst/Test/compile sql/Test/compile`; 2. `... 'catalyst/testOnly
  *VarkaEmitterIntervalScaleSuite'` (4 of 4); 3. `... *VarkaExpressionCompilerSuite`; 4. `dev/varka_regen_generated.sh
  --all` then the coverage.json grep (3) and the bytes check; 5. `python3 dev/varka_census.py --check`;
  6. `... 'sql/testOnly *VarkaFloatingLaneSuite *VarkaFloatingArithmeticBaselineQueriesSuite
  *VarkaCoverageHarnessSuite'`; 7. commit, `python3 dev/varka_push_check.py`. Long runs through
  `dev/varka_bg.sh start NAME -- ...` / `wait NAME 100` (sql/varka/AGENTS.md "Processes").
- Done: commands 1-7 print what the sheet says, census field `float,double`, planted faults (a) and (b)
  fail as described (sheet). Then the pull-request gate (pre-pr-slot, review, `.agents/pull-requests.md`):
  guess as to which, see CONFLICT 2.

### 4. Log
**CONFLICT**
1. `VARKA-342.md` A.5 table (342d "starts from master ... not on master (checked 5 December 2026)")
   and A.8 versus git: `git log origin/master..varka-342-intervals` shows 342d built on 14 Dec (e2b104844af
   "Fuse a year-month interval times a floating factor" ... `eb14ac9778a`), with worktree
   `/home/max/proj/varka-342-intervals`, and `varka-342q` (worktree `/home/max/proj/varka-342q`, 785e30cb507)
   stacked on it with the year-month quotient. Row 342 in `m8/PLAN.md` and the plan say nothing of
   them. Fix: a line in the row ("in flight: branch X, holder, date") or `dev/varka_plan_rows.py row`
   printing branches whose name starts `varka-342`.
2. `plans/m8/BUILD_SHEETS.md` 1.2 "Do not run `dev/varka_task_new.sh`: the row's plan file exists" versus
   `sql/varka/AGENTS.md` "A row that already has a plan" step 4 "Run `dev/varka_task_new.sh <n> --part
   <part-id>`" (and `plans/README.md` the same). Also BUILD_SHEETS says a sheet saying "Follow
   BUILD_SHEETS.md" stops at a local commit with review/push to the lead, while the 342d sheet's
   command 7 ends at `varka_push_check.py` and AGENTS.md says authors review and open their own PR.
   Fix: in the 342d sheet, one sentence "make the worktree with `task_new --part 342d`; stop at the
   commit" or the reverse.
3. 342d sheet branch `varka-342d-ym-product` ("the name `varka-342d-interval-scaling` is taken") versus
   six existing `varka-342*` branches with other names; task_new's refusal rules cover only exact names.
4. A.5 says 342d "Waits on 343b2a2" yet A.1 says "after 343L and 343b2a2" and the row line says the same;
   A.5 later says every part "runs on a master with 343L merged". Consistent in fact, but three texts.

**GUESS**
1. Which of the in-flight branches counts as "held": the docs give "ask before taking it" but nobody to ask.
2. Whether the builder opens its own PR (later form) or stops at a commit (BUILD_SHEETS form): the 342d
   sheet says "Follow BUILD_SHEETS.md" and also command 7 `varka_push_check.py`.
3. `$VARKA_HEAVY_LOCK` slot name: BUILD_SHEETS 2 says the lead gives it, else `heavy`; the path root
   `/home/max/varka-ops/locks/` is outside the worktree.
4. Whether `dev/varka_task_new.sh --dry-run` is allowed: it "changes nothing but the fetch of origin/master";
   I did not run it (no network).

**SEARCH**
1. Whether 343b2b/343L are merged: no document says; I grepped `git log origin/master --grep VARKA-343`
   and `emitAssembly` (about 4 searches). One line in the row or sheet header "343b2a2 merged as #2060" would fix it.
2. Which branches hold 342 work: `git branch -a --list '*342*'`, `git worktree list`, then reading each log
   (AGENTS.md "A row that already has a plan" step 3 gave the commands: GOOD for the commands, but
   `dev/varka_worktree.sh list` was not run because I did not verify it starts no build; it only reads git/gh).

**STALE**
1. `VARKA-342.md` A.1: "the row's line in `m8/PLAN.md` still calls the last three 'built locally': it is
   stale" - the document itself says so; the row line still says "built locally"-style text in
   the `Started` paragraph (long, run-on).
2. A.1 "Built and not merged ... `varka-342de-r` of `/home/max/proj/vecbricks-varka` (tip `688414d4e10`)":
   the local branch tip is now `c672f1e7533`; only `remotes/fork/varka-342de-r` is at `688414d4e10`. The commit
   still resolves (`git cat-file -t 688414d4e10` prints `commit`), so B0 item 5 holds.
3. A.5 "(checked 5 December 2026)" is 9 days old and wrong in spirit (see CONFLICT 1).
4. `.agents/pull-requests.md` mentions `open-pr.sh`; I did not verify it (not needed).

**DEAD END**
1. `ls sql/varka/plans/m8/rows/342*` fails (no such file): the row is still a table line in `PLAN.md`, as
   AGENTS.md step 1 allowed ("until then it is a table in PLAN.md").
2. 342d sheet cites `scratch-342/check_half_up.py` "of the planning folder" and `VARKA-343.md` A.5.0
   for the bytes check and code origin - not read; outside the repo or in a second 100 KB file.

**OVERLOAD**
1. `dev/varka_plan_rows.py row 342` prints one line of about 8 KB mixing four generations of status; the
   answer (A.1 "Left") is in the plan, 20 lines in.
2. `VARKA-342.md` is 121 KB; A.1-A.13 (1-820) plus the old record 822-1630 (about 100 KB) with no
   pointer saying "stop at line 820". I read about 30 KB of it.
3. `sql/varka/AGENTS.md` (19.8 KB) holds a red option matrix section and a Processes section that a
   start-a-row task did not need (about 9 KB).

**GOOD**
1. `sql/varka/AGENTS.md` "A row that already has a plan": five steps with exact commands, including the
   `git log origin/master --grep` and `git branch --list` checks that exposed the in-flight work.
2. `VARKA-342.md` A.1 "Left" table and A.5 parts table: part, size, builder, waits on, in two screens.
3. The 342d sheet B0: every premise a command with its expected output; all passed here.
4. The 342d sheet's file list with code origin per file, and its "Planted faults" and "Done when".
5. `plans/README.md` "The milestone in flight" names milestone 8 in one sentence.

**Tools** (how found / whether args documented)
- `dev/varka_plan_rows.py row <n>`: AGENTS.md step 1, exact args.
- `dev/varka_task_new.sh`: AGENTS.md; args and refusals in its header comment (read via `--help`).
- `dev/varka_worktree.sh list`: AGENTS.md; header says it reads only git/gh.
- `dev/varka_bg.sh`, `dev/varka_regen_generated.sh --all`, `dev/varka_census.py --check`,
  `dev/varka_push_check.py`, `dev/varka_precommit.sh --install-hook`: named in the sheet/BUILD_SHEETS with args.
- `build/sbt`: the sheet gives exact lines with the heavy lock.

### 5. Five document changes
1. `m8/PLAN.md` row 342 and `VARKA-342.md` A.5: add an "In flight" column or line (branch, worktree
   holder, date) so a part held by a branch is visible without `git branch`; update it when a branch is cut.
2. `BUILD_SHEETS.md` 1.2 versus AGENTS.md: one sentence reconciling "do not run task_new" with
   "run task_new --part"; state which form (stop at commit, or open the PR) each sheet follows.
3. `VARKA-342.md` top: "A.1 to A.13 are for builders; read lines 1-820 and stop" and move the sheets'
   shared shell names (A.3) next to the part sheets.
4. `dev/varka_plan_rows.py row` for a row with parts: print a short head ("next part: 342d, waits on 343b2a2
   (merged)") before the long line; or a `parts` subcommand.
5. Replace date-stamped "not on master (checked 5 December)" with a command the reader runs
   (`git log origin/master --grep '\[VARKA-342\] Fuse a year-month'`).

### 6. Did the code block me
No. I did not open the Java classes beyond B0 greps; the documents (the in-flight work not recorded in them)
were the problem.
