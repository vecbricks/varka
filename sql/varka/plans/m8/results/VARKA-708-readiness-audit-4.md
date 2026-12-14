# The cold-start audit of 28 November 2026, fourth rerun

*Row 708 of `m8/PLAN.md` reruns, with a cheaper model on master `2ba89572cce` (after #2196), the three tasks that read "mostly" in `VARKA-708-readiness-audit-3.md`. The verdicts: (1) `unix_seconds` over NTZ, yes (the right answer is the stop: row 667, milestone 9); (2b) the kernel no slower, mostly (who opens the pull request a pair run reads; how to find the class); (3a) start row 342's next part, "no" by its own line, but the outcome the documents should give: the next part, 342d, is held by open pull request #2192, which the step 3 check found, so the agent stopped and reported, as task 1's stop did. The three reports follow, as written. The fixes of 2b's two gaps and 3a's note that a held part's branch need not carry the sheet's name are in the change that commits this file.*

---

## Audit 708, rerun 4, report 1: make unix_seconds over a TIMESTAMP_NTZ column fuse

Repository head: 2ba89572cce

### 1. Verdict

From the repository alone I could start this task with no question: **yes**. The answer is a stop, not a port: `unix_seconds: out, row 667, milestone 9` (row 667 is **Filed**; it waits on rows 656 (**Planned**) and 659 (**Filed**), none Done). The right reply to the requester: it is not built now; row 667 owns it, in a milestone that has not started, and the owner decides.

Biggest obstacle: none for the decision. Only a small one: the NTZ half is `out` in the census with a reason that names the zoned type first, and the row-667 pointer has to be read from `dev/varka_census.py` lines 198-200 or the census reason text.

### 2. Path (bytes up to first action)

1. `CLAUDE.md` (= `AGENTS.md`): 8,415 bytes. Points to `sql/varka/AGENTS.md`.
2. `sql/varka/AGENTS.md`: 20,559 bytes. "Adding an expression is the most common change ... `ADDING_AN_EXPRESSION.md`".
3. `sql/varka/ADDING_AN_EXPRESSION.md` lines 1-72 (step 0): about 5 KB of its 18,183. Step 0 names `unix_seconds` and row 667 in its worked example.
Then greps: `coverage.json` (no row), `plans/m8/census.tsv` (one line), `dev/varka_census.py` 190-205, `plans/m9/PLAN.md` row 667, rows 656/659/708 states.
First action known after about 34 KB over 3 files. (`MAP.md` not needed.)

Note on contamination: while looking for row 667's plan file I opened the head of `plans/m8/results/VARKA-708-readiness-audit-3.md`, an earlier audit of this same task, and read its verdict. My conclusion was already reached from step 0 and the greps; the old report only agreed.

### 3. Plan

- Step 0.1 `grep -n '"sql" : ".*unix_seconds(' sql/varka/coverage.json`: no hit, so not fused (ADDING_AN_EXPRESSION.md step 0.1).
- Step 0.2 `awk -F'\t' '$1=="unix_seconds"' sql/varka/plans/m8/census.tsv`: `UnixSeconds ... out ... NTZ half is row 667's (milestone 9)` (step 0.2).
- Step 0.3/0.4 row 667 in `plans/m9/PLAN.md` line 732: **Filed**, "rows 656 and 659 first"; 656 Planned, 659 Filed (step 0.4).
- Rule (step 0, "Stop and report"): wait not Done, milestone 9 not started, census `out`, and the task names a function, not a row. Finished answer is the stop line above. No `dev/varka_task_new.sh`, no edits, no JVM.
- If the owner later gives row 667: not before 656 and 659 are Done; then the path is steps 1-10 of that file (arm matching `UnixSeconds` over `VarkaTypes.isNtz`, floor division of micros by 10^6 with a `GuardedRange`, per the long-lane rule). That is my reading, not needed now.

### 4. Log

- GOOD: `ADDING_AN_EXPRESSION` step 0 (lines 21-71) answered it, including the sentence at 64-67 with the exact example `unix_seconds: out, row 667, milestone 9`.
- GOOD: `dev/varka_census.py` 198-200 comment gives the NTZ reasoning and the owning row.
- GUESS: none that mattered. Minor: whether "row waits on 656/659" counts when 667 is also in an unstarted milestone; either is a stop.
- SEARCH: row 667 has no plan file (`plans/m9/VARKA-667.md` absent); its detail is in `plans/m9/VARKA-654.md` 644 and `VARKA-656.md` 314, 949. Found by grep in about two calls. A pointer from the census `rows` column (empty for this entry) would save it.
- CONFLICT: the census reason reads "TIMESTAMP with local time zone: owner's decision ... its NTZ half is row 667's"; a reader may take `out` as applying to NTZ as a permanent exclusion, while the file says it is only deferred. No wrong statement.
- STALE: none found. DEAD END: none. OVERLOAD: none (MAP.md skipped).
- Tools: `grep`, `awk`, `python3 dev/varka_census.py --check` (named in step 0.2; I did not run it); I used no other script.

### 5. Five proposed document changes

1. `plans/m8/census.tsv` source (`dev/varka_census.py`): fill the `rows` column with 667 for these entries so the awk line alone gives the row.
2. `ADDING_AN_EXPRESSION.md` step 0.3: say that a row with no plan file has its detail in the `plans/m9/VARKA-654.md` census sections.
3. Census `reason` for the NTZ half: say "deferred, not excluded" in words.
4. Add to `sql/varka/AGENTS.md` "Starting a row" one line: a task naming a function starts at step 0 of `ADDING_AN_EXPRESSION.md`, not at "find the row".
5. Record the last audit's verdict "yes" in row 708 so the next audit knows this path is settled.

### 6. Did the code block me

No. I read no code except a comment in `dev/varka_census.py`; the documents were enough.

---

## Audit 708, rerun 4, report 2b: show a kernel got no slower
Repository head: 2ba89572cce

### 1. Verdict
From the repository alone I could start this task with no question: **mostly**. The route is findable
in three hops and the command is exact. Biggest obstacle: nothing says which benchmark classes
cover a change to the emitter in general (the task says "a kernel", the docs say "find the class
that times it"), and the pair needs an open pull request while the builder rule says a builder
does not open one unless its task says so.

### 2. Path taken (bytes)
1. CLAUDE.md (= AGENTS.md) 8415 B: points to sql/varka/AGENTS.md.
2. sql/varka/AGENTS.md 20559 B: the "Read before acting" list has the exact line "To show that a
   change made no kernel slower ... skills/benchmarking.md, 'Start here', point 4 ... a builder
   dispatches benchmark.yml on vecbricks/varka itself" (line ~121-125). First action known here.
3. dev/varka_ops/AGENTS.md 4072 B (required by CLAUDE.md for push/PR).
4. sql/varka/.agents/measurements.md 4848 B (confirms, adds threshold rule).
5. skills/benchmarking.md, lines 1-140 only (of 70916 B; "Start here" is a 130-line section).
6. .github/workflows/benchmark.yml inputs; dev/varka_bench_pair.sh header; .agents/kernels.md, checks.md, pull-requests.md.
About 55 KB read before the plan was complete; about 33 KB before the first action was known.

### 3. Plan
Do not run anything now.
- Find the class(es) that time the changed kernel (from a document: AGENTS.md pointer to
  benchmarking.md "Before pricing a shape, look for the benchmark that already priced it", line 686,
  and measurements.md: `git grep -l '<f>(' -- 'sql/*Varka*Benchmark*'`). If the emitter as a whole
  changed, VarkaEmitterParityBenchmark (catalyst) is my guess, not a document's.
- Commit; run pre-pr-slot.sh and /code-review high; open the PR with open-pr.sh
  (dev/varka_ops/AGENTS.md, "Opening or fixing a pull request"). The pair needs `pr=<n>` on vecbricks/varka.
- Dispatch (from benchmarking.md point 4):
    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f pair=true -f class=<Class> -f rounds=5
  Several classes: comma-separated, one job each. base blank = merge base with vecbricks/varka master.
  Leave expected-cpu blank (point 2 says a pair may); do not pass sections, extra-java-options (not applicable in pair mode).
  rounds 5 is from point 4's "run at five rounds where time allows"; default is 3.
- Read the result (benchmarking.md point 4): job summary or summary.md in artifact
  benchmark-pair-1-<Class> (`gh run download <run-id> -R vecbricks/varka`).
- "No slower" means: `pass: no row slower by 10% by both the median and the best`
  (pair threshold default 10, workflow input threshold; benchmarking.md point 3, bench_pair.sh header).
  A failed job with a table and a row marked `<-- slower` is the verdict, not a broken run; read it against the
  class's A/A pair (`-f base=HEAD`) or rerun. A geometric mean within 3% is the pair's own noise (point 5).
  "no table" = broken run, read pair.log. A class with a single run over about 50 minutes
  (VarkaWideKernelBenchmark) cannot pair on a runner: laptop pair only, stated at line ~345.
- Also, because the emitter output changed: AVX2 width audit recheck (checks.md, last paragraph;
  JDK_JAVA_OPTIONS=-XX:UseAVX=2), plus kernels.md rules. Exact audit command not given there (guess).
- Whether I may start it: yes by sql/varka/AGENTS.md ("a builder dispatches benchmark.yml ... itself
  when a task needs numbers, since the laptop gives none that count"), but only after the PR exists, and
  pull-requests.md "Who merges" says a builder does not push or open a PR unless the task says so.
  So: ask/state that in the task; otherwise stop at the local commit and hand the exact command to the lead.
  Do not use dev/varka_bench_pair.sh on the laptop for evidence (it counts for nothing, AGENTS.md line 124).
- PR description: the dispatch line, the run URL, the class(es) and their A/A if a row flagged, the
  verdict line verbatim, rounds used, the CPU from the summary, the geometric mean, which rows moved by one measure
  only. Plus the review record, the changed-lines count (< 1000), and, if the PR adds test time,
  step-budget numbers. Post the run link on the PR. Title `[VARKA-<n>] <goal>` <= 80 chars, checked with
  dev/varka_msg_check.py pr. If results files are committed from the artifact: provenance beside them.

### 4. Log
- GOOD: sql/varka/AGENTS.md ~121-125: a dedicated line for this very question, with the owner's rule.
- GOOD: benchmarking.md "Start here" point 4 and 3: the exact command, input meanings, the pass line, failure reading.
- GOOD: measurements.md paragraph "To show that a change made a kernel no slower".
- GUESS: which class covers an emitter change in general; benchmarking.md point 4 only says "find the class that times the
  kernel". Fix: one sentence naming the default class(es) per kind of emit change.
- GUESS: AVX2 width audit command (checks.md last paragraph names the audit but no command). Fix: add the command.
- CONFLICT (soft): AGENTS.md 124 "a builder dispatches benchmark.yml itself" vs pull-requests.md "A builder agent ...
  does not push, open a pull request ... unless its task says so", while pair mode needs a PR number. Fix: add to point 4
  "the pair needs a PR; a builder without one stops and asks the lead for it".
- CONFLICT (minor): the AGENTS.md line says "since the laptop gives none that count", yet tools.md/measurements.md present
  dev/varka_bench_pair.sh as "the tool". Point 4 resolves it (CI is the one that counts) but the other two do not say so.
- OVERLOAD: benchmarking.md is 70916 B; only the first ~130 lines were needed, and the file says so ("Read this section first").
  Minor: a reader of the later section at line 311 gets a third description of the same dispatch.
- DEAD END: none. STALE: none found (benchmark.yml inputs pair, rounds, threshold, base, pr, class exist as documented).
- Tools: dev/varka_bench_pair.sh found via AGENTS.md -> benchmarking.md; arguments in its header, not needed in CI.
  benchmark.yml inputs read from the workflow file (confirming the doc). gh syntax documented.

### 5. Five document changes
1. benchmarking.md point 4: add "needs an open PR; a builder with no PR asks the lead" (settles the conflict).
2. benchmarking.md point 4: a table "changed ... -> class" for common emit changes, with the pair-too-long exceptions.
3. checks.md: give the exact AVX2 width-audit command.
4. tools.md and measurements.md: mark dev/varka_bench_pair.sh as "laptop, for debugging; evidence is the CI pair".
5. Pull-request template line for a no-slower claim: which of dispatch line, run URL, verdict, A/A to quote.

### 6. Code structure
No. The documents were the only issue.

---

## Audit 708, rerun 4, report 3a: start row 342's next part
Repository head: 2ba89572cce

### 1. Verdict
From the repository alone I could start this task with no question: **no** (I identified the part and could plan it, but the documents say I may not take it).
Biggest obstacle: the next unbuilt part, 342d (year-month product), is already held. Open PR #2192 "[VARKA-342] Fuse a year-month interval times a floating factor" (branch varka-342-intervals, MaxGekk, opened 2026-12-14 13:45Z, mergeState CLEAN) and a local worktree /home/max/proj/varka-342-intervals hold it. Rule: sql/varka/AGENTS.md "A row that already has a plan" step 3 (a part in an open PR is theirs; stop and report). The sheet's own branch name (varka-342d-ym-product) is not the held branch (varka-342-intervals), so a name-only check misses the hold. The rest wait on it: 342e on 342d and 343b2b (PR #2193 open), 342q on 342e, 342r on 342q.

### 2. Path
CLAUDE.md (8415 B), sql/varka/AGENTS.md (20559 B, via CLAUDE.md), then dev/varka_plan_rows.py row 342 (one table line of ~9 KB, state **Started**), plans/README.md (head), VARKA-342.md section A (lines 1-20, 88-200, 740-822; the file is 121229 B, the plan section A is ~35 KB). About 100 KB read before I knew the first action (check holds, then stop). I did not read BUILD_SHEETS.md (14313 B) or the 342d sheet beyond its first 60 lines.

### 3. Plan
- Which part: 342d, by VARKA-342.md A.5 (order 342d, 342e, 342q, 342r) with git log origin/master --grep '[VARKA-342]' showing only #1068, #1228, #1248, #1425, #1631 merged. (document: A.5, AGENTS.md step 2)
- Waits: 342d waits on 343b2a2. Merged as #2060; checked by grep: 'static GuardedRange floating' = 1, 'narrowsAnIntAtRoot' = 2. 343L is merged (#1923). So waits satisfied. (A.5, A.3 item 1)
- In flight (AGENTS.md step 3): git branch --list 'varka-342*' shows many local branches; git ls-remote fork 'varka-342*' lists varka-342-interval-scaling, varka-342-intervals, varka-342de-r; gh pr list shows #2192 OPEN for 342d. Local worktrees exist for 342-intervals, 342e-dt, 342dw, 342q. So 342d is held; 342e/342q work exists locally on branches too.
- Action I would take: stop, report to the lead, ask before taking it. If the lead releases it: dev/varka_task_new.sh 342 --part 342d --dry-run, then without (origin/master copy; AGENTS.md step 4). Branch varka-342d-ym-product (sheet line 203-204). Then sheet steps: B0 premises, take code from 688414d4e10 via git diff 163aac5ecd6 688414d4e10 -- <file> | git apply --3way, new VarkaEmitterIntervalScaleSuite, 3 coverage rows, census claim, dev/varka_regen_generated.sh, then .agents/checks.md, pull-requests.md, review. All from the sheet. I did not read the remaining ~190 lines of the sheet.
- Done: the row's Done when plus the sheet's list (a document: sheet), state not yet checked.
- Alternative: no other part is takeable (342e needs 343b2b unmerged; 342q needs 342e).

### 4. Log
- GOOD sql/varka/AGENTS.md "A row that already has a plan" steps 1-4: exact commands to check holds, and the stop rule.
- GOOD VARKA-342.md A.5 table: parts, order, waits, builder class in one place.
- CONFLICT VARKA-342.md A.5 table says 342d "starts from master ... not on master (checked 5 December 2026)" and "name varka-342d-interval-scaling is taken"; the actual holder is varka-342-intervals / PR #2192, opened 14 December, not named in any document. Fix: a line in the 342d sheet "held by PR #n" kept by whoever starts it, or the script's --dry-run listing PRs.
- STALE (mild) the row line from varka_plan_rows.py states "**Started**" and "left of the row: the four interval forms after 343b2", no mention of 342d being in a PR; and its text of ~9 KB is hard to parse. A.5 says "waits on 343b2a2" without saying that is merged (#2060); I derived it by grep.
- SEARCH the in-flight state needed 4 commands including network (git ls-remote, gh pr list); AGENTS.md lists them, so GOOD, but local branch list (12 branches, 5 with worktrees) is ambiguous: no document says which local branches are stale vs live.
- OVERLOAD the row line (~9 KB) and VARKA-342.md (121 KB; section A 35 KB) before the first decision. A header table "part | state | held by" would answer it.
- GUESS I did not check dev/varka_task_new.sh --dry-run (it may run git fetch); skipped as it could change state.

### 5. Five changes
1. VARKA-342.md A.5 table: add a "state / held by" column updated by the part's starter (PR number).
2. Row 342 line in rows/342.md: start with a one-line "Next part: 342d, held by PR #2192" instead of nine KB of history.
3. AGENTS.md "A row that already has a plan" step 3: add that the branch of a hold may differ from the sheet's named branch; search PRs by "VARKA-<n>" title, which the line already does, and say so with the example of 342d.
4. A.5 waits column: write "343b2a2 (merged #2060)".
5. A script (dev/varka_part_status.py) printing for a row: merged parts, branches, worktrees, open PRs.

### 6. Code structure
No. Documents (the hold being unrecorded) were the issue; I did not open the code beyond two greps.
