# The cold-start audit of 28 November 2026, rerun

*Row 708 of `m8/PLAN.md` reruns the audit of `VARKA-708-readiness-audit.md` after rows 694 and 700 to 707. Three Sonnet-class agents that had never seen the project each got the same brief and one of the same three tasks, read master `5d79844bbe5`, and ran nothing. The verdicts: (1) `unix_seconds` over NTZ, mostly; (2a) the red matrix unit, mostly; (2b) the kernel no slower, mostly; (3a) start row 360, mostly; (3b) `demoOption`, yes; (3c) the map, yes. The three reports follow, as written.*

**The brief** is the one in `VARKA-708-readiness-audit.md`, word for word, with the worktree's path changed. Only the model changed: Sonnet-class agents, not the one that leads the work.

---

## Audit 708, report 1: make `unix_seconds` over a `TIMESTAMP_NTZ` column fuse

### 1. Verdict

From the repository alone I could start this task with no question: **mostly**.

The documents tell me to stop at step 0 and report, and they do so correctly: no row lets me port it now. If the owner overrode the stop, the plan in section 3 is workable.

The biggest obstacle: the generated census marks `unix_seconds` as `out`, reason "TIMESTAMP with local time zone: owner's decision". No row owns the NTZ half. The row that will own it (667, milestone 9, **Filed**) waits on rows 656 and 659, in a milestone that has not started. The brief never says whether an agent may override that stop.

### 2. The path

| # | File | Bytes |
| - | - | - |
| 1 | `AGENTS.md` at the root (`CLAUDE.md` is a symlink to it) | 7,979 |
| 2 | `sql/varka/AGENTS.md`, pointed to by root line 6 | 16,328 |
| 3 | `sql/varka/ADDING_AN_EXPRESSION.md`, pointed to by `sql/varka/AGENTS.md` lines 15 and 123 | 16,203 |

3 files and 40,510 bytes before the first action: step 0's lookups. Step 0 answered in three commands: `coverage.json` has no `unix_seconds` row; `census.tsv` has `unix_seconds UnixSeconds datetimeExpressions out` with reason LTZ; a grep of the m9 plans finds row 667 (**Filed**) via `VARKA-654.md:644` and `VARKA-656.md:314`. About 25 KB more were read to check the conflicts below (m9 `PLAN.md:233`, `dev/varka_census.py:177-190`, `VarkaTimeCompiler.java:300-345`, the `MAP.md` head, `dev/varka_emit.sh`'s header, `.agents/tools.md` by grep).

### 3. Plan (no code written)

**Step 0, from `ADDING_AN_EXPRESSION.md` lines 20-63, run:** the coverage lookup (0.1), the census lookup (0.2), the `PLAN.md` greps (0.3), the row-state check (0.4: 667 Filed, 656 Planned). The rule (lines 49-58): a row waits on rows not Done, in a milestone not started; row 708 also blocks any milestone-9 kernel; the census says `out`. So **stop and report**.

**If the owner overrode the stop and handed over row 667 (not run):**

1. `dev/varka_task_new.sh 667 "<title>"` (guide line 61). It would refuse, since `plans/m9/VARKA-667.md` does not exist but the row says Filed (guess: it then creates the plan file). With a plan, `sql/varka/AGENTS.md` lines 30-45 apply: make the branch by hand as `.agents/pull-requests.md` says.
2. Read `.agents/plans.md` and `.agents/checks.md` (`sql/varka/AGENTS.md` lines 21 and 23).
3. Lowering (step 1): `floorDivLong(micros, 1_000_000)` over the NTZ column (`VarkaNodeCompiler.java:1077`). Guide lines 88-93 require a proved bound of at most 2^52 for `ConstDivide` over a `LONG`; whole-range timestamp micros exceed it, so a `GuardedRange` and a `domain` in the coverage row (guess: the guide does not say which form applies).
4. Compiler arm (step 3): `case UnixSeconds u when VarkaTypes.isNtz(u.child().dataType())` in `VarkaTimeCompiler.java` next to the NTZ `Hour` arm at line 325. Spark's `TimestampToLongBase.inputTypes` is `AnyTimestampType` (`datetimeExpressions.scala:1211`), so NTZ needs no cast.
5. Check (step 3): `dev/varka_emit.sh "unix_seconds(ntz)" --columns ntz:timestamp_ntz` (the guide says NTZ has no spelling, the script does: STALE 1), or `build/sbt 'catalyst/testOnly *VarkaExpressionCompilerSuite -- -z "<words>"'`.
6. Coverage (step 7): a row in `VarkaCoverageSuite.scala`'s `families` (line 403); a line in `plans/m8/census_curated.txt` (`VARKA-654.md:1495` drafts `unix_seconds|ntz,ltz|bigint||plumbing|667|...`); the `unix_seconds` entry in `dev/varka_census.py:187` goes (the guide says an `out` is not the builder's to change: CONFLICT 1).
7. `dev/varka_regen_generated.sh --all` (guide lines 185-189), done at `varka regen: done`.
8. Done: `build/sbt 'catalyst/testOnly *VarkaCoverageSuite'`, `python3 dev/varka_census.py --check`, `python3 dev/varka_plan_lint.py --offline`, then the guide's "Closing a row": `pre-pr-slot.sh`, `/code-review high`, `mark-reviewed.sh`, `open-pr.sh`; the owner merges.

### 4. The log

#### GUESS
1. `ADDING_AN_EXPRESSION.md` 86-96: no rule for the bound a floor division of a whole-range micros column states. Fix: one line under "Two rules of the long lane" naming `floorDivLong` and its bound.
2. Whether an agent may override the census `out` when told to port (guide 55-57 imply stop). Fix: say "stop and report is an acceptable result".
3. Which compiler family `UnixSeconds` belongs to; guessed `VarkaTimeCompiler` from the `Hour` arm (the guide's "grep for a sibling" worked). Fix: a family column in the census.

#### SEARCH
1. Which row owns `unix_seconds`: step 0.2's census `rows` column is empty for an `out`; step 0.3's name grep of `PLAN.md` finds nothing because row 667 names a group; `grep -rnw` over m9 found it after three searches. Fix: step 0.3 says an `out` function's row is named in `plans/m9/VARKA-654.md`.
2. `VarkaEmitDump.java` is named without a path (guide line 141); it is under `sql/catalyst/src/test/java/.../codegen/varka/`, not `C/varka/`. Fix: write the `CGT/varka/` prefix `MAP.md` defines.

#### CONFLICT
1. Census vs the m9 plan on NTZ: `plans/m8/census.tsv` and `dev/varka_census.py:187` say LTZ; `plans/m9/PLAN.md:233` says `unix_seconds`, `unix_millis`, `unix_micros` read no zone; `plans/m9/VARKA-654.md:644` says `ntz,ltz ... plumbing ... 667`; the code accepts NTZ (`datetimeExpressions.scala:1211`). Fix: a comment in the `dev/varka_census.py:177-190` group naming row 654 part b and row 667.
2. Root `AGENTS.md` against itself: line 12 "starts at `origin/master`, not `<upstream>/master`" vs line 43 "create a new git worktree from `<upstream>/master`"; line 9 `origin` is "the base of every pull request" vs line 101 "Open PRs against `master` on the upstream repo". Lines 6-7 make the Varka list win, but Spark's text stays. Fix: mark lines 34-44 and 96-106 as replaced for this repository.
3. `sql/varka/AGENTS.md:18` says to run `task_new.sh` "from the main checkout" (minor).

#### STALE
1. `ADDING_AN_EXPRESSION.md` 141-143: "`TIMESTAMP_NTZ` has none today (row 707 of `m8/PLAN.md`)". Row 707 is Done (`m8/PLAN.md:1459`); `dev/varka_emit.sh:30` shows `--columns ntz:timestamp_ntz`; `VarkaEmitDump.java:472` has `case "timestamp_ntz"`.
2. Step 3's `VarkaEmitDump.java` is not where `C/varka/` implies (SEARCH 2).

#### DEAD END
1. Step 0.2 for an `out` function: the census `rows` column is empty (SEARCH 1).

#### OVERLOAD
1. `sql/varka/AGENTS.md` is 16 KB, about 4 KB needed; the section titles let the rest be skipped.
2. `.agents/tools.md` is 26.7 KB; grepping it worked.

#### GOOD
1. `ADDING_AN_EXPRESSION.md` step 0 (20-63) answered "is this mine to port?" in about six commands with exact stop conditions.
2. The lane table (71-80) and "A function declines every input type it does not lower" (94-96), with `case Hour h when VarkaTypes.isNtz(...)`: straight to `VarkaTimeCompiler.java:325`.
3. `sql/varka/AGENTS.md` 104-114: coverage is a `coverage.json` lookup.
4. "What a port touches" (98-112) and "Regenerating" (183-204).
5. `.agents/tools.md:70-76` on `dev/varka_emit.sh`; the script's header lists the column spellings.

### 5. Five document changes

1. `ADDING_AN_EXPRESSION.md` 141-143: drop "`TIMESTAMP_NTZ` has none today ..."; give `dev/varka_emit.sh "hour(ntz)" --columns ntz:timestamp_ntz`.
2. `ADDING_AN_EXPRESSION.md` 0.2/0.3: an `out` function's row is named in `plans/m9/VARKA-654.md` and the `LTZ` group of `dev/varka_census.py`.
3. `dev/varka_census.py` near 187: `unix_seconds`/`unix_millis`/`unix_micros` take `AnyTimestampType`, so their NTZ half is not LTZ's decision; row 667 opens it after 654 (or split the reason).
4. Root `AGENTS.md` 34-44 and 96-106: mark Spark's pre-flight and PR text as replaced by "Varka: Read This First".
5. `ADDING_AN_EXPRESSION.md` "Two rules of the long lane": the rule for a floor division of a whole-range timestamp, naming `floorDivLong` and its bound.

### 6. Did the code's structure block me?

No: `VarkaTimeCompiler.java:300-345` is readable and the NTZ `Hour`, `Minute`, `Second` arms are an obvious sibling. `VarkaEmitDump.java` sits under `src/test`, and `census.tsv` marks `out` a function whose NTZ half is open: data, not code.

---

## Audit 708, report 2 (task: red option-matrix unit, then "kernel got no slower")

### 1. Verdict
Half (a): From the repository alone I could start this task with no question: **mostly**.
Half (b): **mostly**, but only after a search (tools.md, 26 KB).
Biggest obstacle: the task names neither the failing run, the configuration, nor the kernel. The docs begin at
a downloaded artifact (`units.txt`) or at a known suite, and give no step for finding the run itself.
Half (b) has no document that says which benchmark covers "a kernel" or what "no slower" is measured as.

### 2. Path (documents in order, bytes)
1. /AGENTS.md (7,979): "Varka: Read This First" sends me to sql/varka/AGENTS.md. The rest is Apache
   Spark's text (about 6.5 KB I did not need).
2. sql/varka/AGENTS.md (16,328): the section "A red option matrix" (lines 47-79) answered (a) at once.
   "Read before acting" (81-102) pointed to the rest.
3. sql/varka/.agents/option-matrix.md (2,395), measurements.md (3,517), kernels.md (first ~60 of its 4,700 bytes).
4. skills/testing-and-debugging.md: only the section at line 1694 (about 1 KB; the file is large).
5. grep of tools.md (26,716) for bench_pair/bench_diff/bench_regen. Header of dev/varka_matrix.sh and
   dev/varka_bench_pair.sh (about 3 KB each).
Total about 38 KB read, 6 files, before I knew my first action ("find the failing unit"). First action for (b) was
known only after step 5.

### 3. Plan
(a)
- Find the run and the red bin: "Option matrix: report" job summary. From a document (AGENTS.md:56). The run id: my guess (the task gives none).
- `gh run download <run id> -R <owner>/<repo> -n varka-option-matrix-<bin>`; read `<bin>-failed/units.txt` and
  `<bin>-u<k>/runs/<configuration>/<module>-<bin>-<k>[-<part>]/run.log` and `junit/*.xml`. From a document (AGENTS.md:57-64). Network is needed. `<owner>/<repo>` is not given: guess `vecbricks/varka` (the root AGENTS.md says origin is that).
- If the unit name is `isa=...`: read testing-and-debugging.md:1694 first. From a document.
- Rerun one test: `dev/varka_matrix.sh --module <module> --config <configuration> --suites <Suite> --test "<name>" --jvm-arg -Dvarka.series.size=4`. From a document (AGENTS.md:65-73). Output under `target/varka-matrix/runs-test/...`. A platform: the `--defaults --platform isa=avx2 --jvm-arg ...` line, from a document.
- Before changing test or code: read .agents/option-matrix.md (base / PinsDefaults / C2Code / skips.tsv). From a document. A wrong answer is a bug, not a skip: from a document (AGENTS.md:76).
- Fix in the code. Which file: my guess, found from the stack trace; sql/varka/MAP.md names the classes (I did not read it whole).
- Before commit: .agents/checks.md (not read; pointer from AGENTS.md:89). A new worktree: `dev/varka_task_new.sh <n> "<title>"` needs a row number; the task gives none, so I would first find or ask for a row (GUESS).
- Done: unit green locally under that configuration and the matrix rerun green on the branch. From a document (AGENTS.md:78).
(b)
- Choose the benchmark class covering the kernel: my guess (sql/varka/bench/benchmarks/ holds 77 files; MAP.md or the benchmarks skill may map kernel to class; not read).
- `dev/varka_bench_pair.sh <module> <Class>` (base = merge base with origin/master; `--rounds 7 --threshold 8` as in its header). From dev/varka_bench_pair.sh header and tools.md:226. It is a JVM run: I could not run it, and only the script header told me its arguments.
- Read each row's change by median and by best; exit 1 means slower by threshold on both. Header of the script. A/A control: `--base HEAD` (header).
- Compare with the family's band `<Class>-jdk25-band.txt` if present: measurements.md:56-66.
- Read the idle/canary guards: measurements.md:68-77. Benchmarks run with `--no-sanitizer` (kernels.md): from a document.
- Done for (b): pair exits 0 with every row within threshold; results go in a PR description (AGENTS.md says a benchmark port merges with its pair). What "no slower" means numerically: my guess (threshold 10 default vs 8 in the example; I would state it).

### 4. Log
GUESS
- Task names no run/configuration. sql/varka/AGENTS.md:56 starts at "the summary lists..." with no way to find the run (`gh run list -w varka-option-matrix`?). One sentence: "Latest runs: `gh run list -R vecbricks/varka --workflow varka-option-matrix`".
- AGENTS.md:58 `<owner>/<repo>` unfilled. Say "vecbricks/varka".
- .agents/measurements.md names regen, diff, repeat, canary, but not `dev/varka_bench_pair.sh`, which is the tool for "no slower after my change". Only tools.md:226 and the script header say so.
- Which benchmark class measures a given kernel: no document; GUESS.
- "No slower" has no stated criterion in measurements.md: ratio threshold, median vs best. The pair script's default 10 vs the header example 8.
SEARCH
- Looking for the A/B tool: measurements.md (no), pull-requests.md (grep "pair": no hits), tools.md (found, line 226, in a 377-line file). About 4 greps.
- Root AGENTS.md pre-flight (clean tree, switch branch from `<upstream>/master`) vs the Varka block: see CONFLICT.
CONFLICT
- /AGENTS.md "Pre-flight Checks" 4: "create a new git worktree from `<upstream>/master`" and "Always push to the personal fork. Open PRs against `master` on the upstream repo" vs the Varka block: "A task's worktree starts at `origin/master`, not `<upstream>/master`" and PRs go to `origin`. The block says it overrides ("hold unless that file or this list says otherwise"), but the Spark text still reads as an instruction. Fix: delete or mark the Spark pre-flight and PR sections as superseded.
- AGENTS.md:6 "Open PRs against master on the upstream repo" vs "A title is [VARKA-n]... no JIRA"; same cause.
- sql/varka/AGENTS.md:73 `--jvm-arg -XX:UseAVX=2 ... MaxVectorSize=32` is the example; testing-and-debugging.md:1694 gives the same flags. No conflict found there.
STALE
- Not checked beyond existence: dev/varka_task_new.sh, varka_precommit.sh, varka_matrix.sh, varka_matrix_bins.py, varka_bench_pair.sh, varka_bench_band.py, varka_bench_repeat.sh, varka_bench_canary.sh, varka_lint.py all exist; sql/varka/matrix/skips.tsv exists. No stale name found.
DEAD END
- measurements.md:49-54 "`dev/varka_bench_diff.py` ... A/B pairs inside one file" is not the same as a base-vs-head pair across commits; it sends a reader doing (b) to the wrong tool first.
OVERLOAD
- Root AGENTS.md: about 6.5 KB of Apache Spark text (JIRA, PySpark, golden files, Spark Connect) that the Varka block partly overrides.
- sql/varka/AGENTS.md: 16 KB, of which for (a) only lines 47-79 mattered; "Open work", "Tasks are called by id", "Java first" are unrelated to a test failure.
GOOD
- sql/varka/AGENTS.md:47-79 "A red option matrix": words, artifact paths, rerun command, platform case, when to skip, definition of done. Exactly what (a) needs; keep.
- testing-and-debugging.md:1694: heading says what to read before a platform failure.
- dev/varka_bench_pair.sh header: usage lines, meaning of exit code, A/A control.
- option-matrix.md: one paragraph tells when a test takes `PinsDefaults`/`C2Code`/skips.tsv.
Tools: `dev/varka_matrix.sh` found via AGENTS.md; arguments from AGENTS.md and the script header (flags at lines 146-173; not --help). `dev/varka_bench_pair.sh`: found via tools.md grep; arguments from its header only. `gh run download`: from AGENTS.md. `dev/varka_bench_diff.py`: from measurements.md; arguments from its description and tools.md; not run.

### 5. Five document changes
1. sql/varka/AGENTS.md, "A red option matrix" step 2: add how to find the run (`gh run list -R vecbricks/varka --workflow varka-option-matrix`, and the owner/repo literal).
2. sql/varka/.agents/measurements.md: add a short "Did my change slow a kernel?" paragraph: use `dev/varka_bench_pair.sh <module> <Class>` against the merge base, the threshold, and when a band is needed.
3. sql/varka/AGENTS.md "Read before acting": add a line "To show a change did not slow a kernel: read .agents/measurements.md" (today the line is only "before making a claim").
4. sql/varka/MAP.md or skills/benchmarking.md: a table kernel/family -> benchmark class and module.
5. /AGENTS.md: put the Varka block's overrides in the Spark sections themselves (or fold the Spark Pre-flight and Pull Requests into "superseded by sql/varka/.agents/pull-requests.md").

### 6. Did the code's structure block me?
No. I did not read code; the documents were the only problem. Not checked: the failing test itself.

---

## Audit 708, report 3: structure and process (start row 360, add `demoOption`, draw the map)

### 1. Task and verdict

- **(a) Start row 360 of milestone 8: mostly.** The documents say what to do when the row is already in progress, and it is. But section 11.1 of the plan is out of date, and the open parts belong to "the lead".
- **(b) Add the boolean emit option `demoOption`: yes.** One stale sentence would have put the edits in the wrong place: `uncountedMainLoop` is no longer the last component.
- **(c) Draw the map: yes.** `sql/varka/MAP.md` already is that map; checked against the tree, it needs only small number fixes.

**Biggest obstacle:** `plans/m8/VARKA-360.md` 11.1 describes master `6dafb8bd2f6`, and master has moved: #1799 is merged, and a branch `varka-360b1-widemul` exists that the table does not list. No document says to check which parts have landed before picking one.

### 2. Path (documents in order; bytes)

1. Brief, 3.6k.
2. `/AGENTS.md`, 7,979, which sends to `sql/varka/AGENTS.md`.
3. `sql/varka/AGENTS.md`, 16,328: "Starting a row" and "A row that already has a plan". First action for (a) known here.
4. `plans/m8/PLAN.md` row 360, one line of 5,425 bytes.
5. `plans/README.md`, about 3.7k.
6. `plans/m8/VARKA-360.md`, 167,790 in all; headings, 11.1, 11.2 and the chain order, about 15k.
7. `ADDING_AN_OPTION.md`, 9,058. First action for (b) known here.
8. `.agents/option-matrix.md` (2,395) and `.agents/checks.md` (1,571).
9. `MAP.md`, 18,432.
10. `.agents/plans.md` (about 2.4k) and `.agents/pull-requests.md` (about 2.5k).

About 85k in 14 files before the plan could be written, about 70k without the 360 plan file.

### 3. Plan

#### (a) Row 360, already in progress

- `grep -n '^| 360 | ' sql/varka/plans/m*/PLAN.md` (AGENTS "Starting a row" 1): `plans/m8/PLAN.md:1222`, **Started**.
- Do not run `dev/varka_task_new.sh`: `plans/m8/VARKA-360.md` exists (AGENTS "Starting a row" 3, "A row that already has a plan").
- Read plan sections 8, 9 and 11 whole.
- `git log origin/master --oneline --grep '\[VARKA-360\]'` returned #1799, #1825 and #1213.
- `git branch --list 'varka-360*'` (and `dev/varka_worktree.sh list`, not run): `varka-360b1-widemul`, `varka-360a-sums`, `varka-360a-bigint-cast` and others, several in other worktrees. A branch someone else holds is theirs: ask first (AGENTS "A row that already has a plan" 3).
- Pick the first part in 11.2's chain order whose waits are all merged (**guess**: no document says which parts a non-lead agent may take). 360b1 and 360c1 are "the lead's"; 360s waits on #1799 (merged) and on the lead downloading two artifacts. No clear first part, so stop and report.
- If a part were taken: `git worktree add -b varka-360<part> ../varka-360<part> origin/master` (`.agents/pull-requests.md`, "The branch"); `dev/varka_precommit.sh --install-hook`; steps 5-7 of "Starting a row"; done is the part's "Done when" in 11.5, plus the row's state and the outcome in section 9.

#### (b) `demoOption` (from `ADDING_AN_OPTION.md`, with corrections)

1. `E/VarkaEmitOptions.java`, six places (Javadoc, record header, `DEFAULTS`, `toBuilder()`, `Builder`, `withDemoOption`); the new component goes after `chainCapLongBits`, not `uncountedMainLoop`. Check: `build/sbt catalyst/Test/compile`.
2. `E/VarkaEmitOption.java`: `new Flag("demoOption", Reason.REFERENCE, false, VarkaEmitOptions::demoOption, Builder::demoOption, new FlagTag("demoOption", true))` as the last `TABLE` element. Check: `build/sbt 'catalyst/testOnly *VarkaEmitOptionSuite *VarkaShapeCacheSuite'`. `Reason.REFERENCE` is a guess from the sibling.
3. Read it in `E/VarkaBodyEmitter.java` via `analysis.options.demoOption()`; check `dev/varka_emit.sh "year(d)" --options demoOption=true` (no visible difference for a no-op option).
4. `T/java/.../VarkaDemoOptionSuite.java` modelled on `VarkaUncountedMainLoopSuite.java` from `VarkaMatrixRuns.BASE`; its line in `VarkaEmitOptionSuite` "the reasons the table records". Check: `build/sbt 'catalyst/testOnly *VarkaDemoOptionSuite *VarkaEmitOptionSuite'`.
5. The four hand-kept lists (`C2_OPTIONS`, `FULL` in `VarkaTestReach`, `pairGroups` in `VarkaEmittedBytesSuite.scala`, `skips.tsv`). Check: `build/sbt 'catalyst/testOnly *VarkaMatrixSuite *VarkaIrFuzzSuite'`, then `dev/varka_matrix.sh --config demoOption=true --suites VarkaDemoOptionSuite`. Never touch `streamOptions`.
6. No regeneration (default keeps every kernel): `git status` shows no generated file changed.
7. No session setting.
8. `git grep -n -i uncountedMainLoop`, `git grep -n -i demoOption`, then `dev/varka_gate.sh`.
9. AVX2 recheck from `.agents/checks.md`: guess, does not apply.
10. Title and branch: no row, so no `<n>` for `[VARKA-<n>]`; branch `varka-<topic>` (guess).

#### (c) The map

`sql/varka/MAP.md` is the map; done is rerunning its counts and fixing what is off (STALE below).

### 4. Log

**GUESS**
- G1. `sql/varka/AGENTS.md` "A row that already has a plan" does not say who may take a part marked "the lead" or "full strength". Fix: "Parts marked 'the lead' or 'full strength' are not taken without the owner's word; take a 'Sonnet-class' part whose waits are merged."
- G2. A rowless change has no `<n>` for `[VARKA-<n>]` (`AGENTS.md:14`); `.agents/pull-requests.md` has only `varka-<topic>`. Fix: one line on where a rowless change gets its number.
- G3. `Reason.REFERENCE` (`ADDING_AN_OPTION.md:51`) copied from the sibling, enum Javadoc not opened.

**SEARCH**
- S1. Which part of row 360 is open: three commands and a 15k read of a 167k file. Fix: a dated "parts landed" block at the top of `VARKA-360.md`.
- S2. Where the newest option sits in the record (C1): greps in both option files.

**CONFLICT**
- C1. `ADDING_AN_OPTION.md:35` "each time after `uncountedMainLoop`, the last component" vs `VarkaEmitOptions.java:644-645` `boolean uncountedMainLoop, int chainCapLongBits) {` and the last `TABLE` entry `chainCapLongBits` (`VarkaEmitOption.java:697-699`). Fix: "after the record's last component (today `chainCapLongBits`)".
- C2. `VARKA-360.md` 11.1 lists `varka-360a-spike` as "pull request #1799, open"; `git log origin/master` shows `8bc2e89811b ... (#1799)` merged; `varka-360b1-widemul` not listed. Fix: a "state as of <commit>" line the builder re-checks.
- C3. `/AGENTS.md:36-44` (Pre-flight, `<upstream>/master`) vs `/AGENTS.md:12-13` ("starts at `origin/master`, not `<upstream>/master`"). Fix: delete or shorten the upstream pre-flight.
- C4. `/AGENTS.md:15` says skip `.agents/pr-workflow.md`, `/AGENTS.md:98-99` still says read it before a PR. Same fix.

**STALE**
- T1. `MAP.md:101` names `plans/PLAN_TASK_TEMPLATE.md`, which does not exist (only `TEMPLATE_TASK.md`).
- T2. `MAP.md:200-201`: `VarkaEmitOptions` 1,720 lines and `VarkaEmitOption` 695; `wc -l` gives 1,753 and 710.
- T3. `MAP.md:117`: 106 `dev/varka*` entries; `ls dev | grep -c '^varka'` gives 107.
- T4. "26 options that predate the tags" in `ADDING_AN_OPTION.md` not verified.
- T5. `PLAN.md:1222` names `varka-360a-spike` as the 28 November step (C2).

**DEAD END**
- D1. `ADDING_AN_OPTION.md:69`: `dev/varka_emit.sh --options demoOption=true` gives no signal for a trivially read option. Fix: name the site whose bytes should change.
- D2. Step 8's `git grep -n -i demoOption` hits `plans/m8/results/VARKA-708-readiness-audit.md`. Fix: name `plans/m8/results/` in step 8's exemptions.

**OVERLOAD**
- O1. `VARKA-360.md` is 167,790 bytes, section 11 about 2,100 lines; row 360 in `PLAN.md` is one 5.4k line. Fix: a 10-line "start here" block at the top.
- O2. `sql/varka/AGENTS.md` 16k, about half not needed here.

**GOOD**
- OK1. `sql/varka/AGENTS.md:10-45` answered the in-progress case in one screen.
- OK2. `ADDING_AN_OPTION.md`: numbered steps, a check per step, a sibling to copy, a "nothing missed" search; every class, suite and script it names exists.
- OK3. `MAP.md` says how to recount each number; its path-of-a-query list answered "which class does which step". Most counts matched (24 `Varka*.java` in `CG/`, 82 files in `CG/varka/`, 6 Scala nodes, 16 workflows).
- OK4. `plans/README.md` "A task's plan file" lists exactly the two cases the script does not cover.

### 5. Tools

- `dev/varka_task_new.sh <n> "<title>"`, AGENTS step 4, documented, not run.
- `dev/varka_worktree.sh list`, AGENTS, documented, not run.
- `dev/varka_plan_lint.py --offline`, AGENTS step 7, documented, not run.
- `dev/varka_precommit.sh --install-hook`, AGENTS and `.agents/checks.md`, documented.
- `dev/varka_emit.sh`, `ADDING_AN_OPTION.md` step 3 and `tools.md`; `--help` run once (whether it starts a JVM was not confirmed first: a small breach of the brief).
- `dev/varka_matrix.sh --config ... --suites ...`, documented, not run.
- `dev/varka_regen_generated.sh --all` and `dev/varka_gate.sh`, checked to exist, not run.
- `build/sbt 'catalyst/testOnly ...'`, documented, not run.
- `.agents/tools.md` (26,716 bytes) indexes every tool; grepped, not read whole.

### 6. Five document changes

1. `ADDING_AN_OPTION.md` steps 1 and 2: "after the record's last component", with a command that finds it, not a name that goes stale (C1).
2. `VARKA-360.md` top: a 10-line status block of parts with state and branch, refreshed on each merge; drop the 11.1 table (C2, S1, O1).
3. `sql/varka/AGENTS.md` "A row that already has a plan": who may take which part (G1).
4. `/AGENTS.md`: remove the upstream-Spark pre-flight and the `pr-workflow.md` pointer (C3, C4).
5. `ADDING_AN_OPTION.md` and `.agents/pull-requests.md`: where a rowless change takes its `[VARKA-<n>]` (G2); `plans/m8/results/` in step 8's exemptions (D2); fix the three `MAP.md` numbers (T1-T3) or drop the counts.

### 7. Did the code's structure block me?

No, the documents were the problem. The one code/document disagreement (C1) is a stale name. In `VarkaEmitOptions.java` (1,753 lines) the record header, `DEFAULTS` (positional), `toBuilder()` and `Builder` are far apart, so six edits in one file are error-prone, but `ADDING_AN_OPTION.md` names all six. `VarkaEmitOption` (the table) and `VarkaEmitOptions` (the record) differ by one letter; `MAP.md:200-201` explains both.
