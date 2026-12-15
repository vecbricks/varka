# The cold-start audit of 28 November 2026, sixth rerun

*Row 708 of `m8/PLAN.md` reruns task 2b, which read "mostly" in `VARKA-708-readiness-audit-5.md`, with a cheaper model on master `3373ddbab3d` (after #2199). The verdict: yes. With it the four audit tasks stand: task 1 yes (`audit-4`: the stop, row 667), task 2a yes (`audit-3`), task 2b yes (this file) and task 3a a correct stop (`audit-4`: the next part, 342d, held by open pull request #2192, found by the step 3 check and reported), which the owner counted as yes on 15 December 2026, as task 1's stop was. The report follows, as written.*

---

## Audit 708, rerun 6, report 2b: show a kernel got no slower
Repository head: 3373ddbab3d

### 1. Verdict
From the repository alone I could start this task with no question: **yes**.
Biggest obstacle: the one open point is who opens the pull request. `sql/varka/AGENTS.md` ("Read
before acting", last bullet but two) says "if your task lets you open the pull request, open it...
if it does not, end your report with the classes and the dispatch command". This task is plan-only,
so I treat it as "does not let me", and the lead opens the PR. The document gives the rule, but I
had to judge which case I am in (GUESS, below). Second, smaller: `CLAUDE.md` says to get approval
before PRs and external ops; `sql/varka/AGENTS.md` says to dispatch without asking.

### 2. Path (bytes read before the first action was known)
1. `CLAUDE.md` (= `AGENTS.md`, 8415 B): "Varka: Read This First" -> `sql/varka/AGENTS.md`.
2. `sql/varka/AGENTS.md` (21145 B): the "Read before acting" bullet "To show that a change made no
   kernel slower..." names `skills/benchmarking.md`, "Start here", point 4. Knew my action here.
3. `sql/varka/skills/benchmarking.md` (71807 B file; I read the first ~140 lines, ~11 KB, the
   "Start here" section).
4. Checks: `sql/varka/.agents/measurements.md` (4848 B), `dev/varka_ops/AGENTS.md` (4072 B),
   `.github/workflows/benchmark.yml` inputs, `dev/varka_bench_pair.sh` header, the benchmark
   results files and `VarkaFloatingCastBaselineBenchmark.java` Javadoc.
About 34 KB read to know the plan; about 30 KB would do (CLAUDE.md, AGENTS.md section, Start here).
I did not read `.agents/pull-requests.md` or `dev/varka_ops/README.md` in full.

### 3. Plan
Which class (from a document, `benchmarking.md` point 4, and confirmed by me):
- For a change to how `DOUBLE` to `BIGINT` is emitted, point 4 names `VarkaFloatingBaselineBenchmark`
  (sections "DOUBLE cast to BIGINT, no nulls" and "..., one row in ten null") and
  `VarkaFloatingCastBaselineBenchmark` (its `try_cast(w AS BIGINT)` rows; its Javadoc says the
  first class "already times DOUBLE to BIGINT" and this one times the pairs it does not).
  `VarkaCodegenGiveUps` also matches the grep and is not a kernel timing. Pair both.
  Verified: both classes are in `sql/core` (module `core`); committed CI numbers are
  `sql/core/benchmarks/<Class>-jdk25-runner-epyc7763-results.txt` and `...-128bit-results.txt`.
- Verified: the grep `grep -il 'double.*bigint' sql/*/benchmarks/Varka*-jdk25*results.txt` returns
  exactly those files.

Steps:
1. (from a document) Make the change on its branch; commit; the PR is opened with
   `dev/varka_ops/open-pr.sh` after `pre-pr-slot.sh <worktree>`, `/code-review high`,
   `mark-reviewed.sh` (`dev/varka_ops/AGENTS.md`, "Opening or fixing a pull request"). Never
   `git push` by hand. The PR is on `vecbricks/varka` (the `pr` input reads that repo).
2. (document) Dispatch the pair on that PR number, one command with both classes (several classes
   separated by commas are one job each):

       gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f pair=true \
         -f class=VarkaFloatingBaselineBenchmark,VarkaFloatingCastBaselineBenchmark -f rounds=5

   No `expected-cpu` is needed: benchmarking.md point 2 says a pair run may leave it blank, since
   both sides run on one machine. No `sections`/`extra-java-options` (the workflow says they do
   not apply in pair mode). `base` blank = merge base with vecbricks/varka master.
3. (document) Optional spread control: the same with `-f base=HEAD` (A/A) to read any marked row
   against the class's own noise. Run it only if a row is marked slower.
4. (document) Where the numbers come from: the job's summary page, `summary.md` in artifact
   `benchmark-pair-1-<Class>` (`gh run download <run-id> -R vecbricks/varka`), plus `pair.log`
   and every round's files. These are CI numbers on a GitHub runner; the laptop
   (`dev/varka_bench_pair.sh core <Class>`) is exploration only.
5. "No slower" (document): `pass: no row slower by 10% by both the median and the best`. The
   threshold is `dev/varka_bench_pair.sh --threshold` / workflow `threshold`, default 10; raise it
   only when the class's A/A moves more, and say so. A red job with a table and a row marked
   `<-- slower` is a verdict: read the row against the A/A, or rerun; "no table" means a broken
   run (read `pair.log`). A geometric mean within 3% is the pair's own noise (point 5).
6. May I start the measurement? (document, `sql/varka/AGENTS.md`) Yes if my task lets me open
   the pull request: open it and dispatch myself without asking. If not (this audit), I stop and
   end the report with the classes and the command above, and the lead opens the PR and
   dispatches. (GUESS: that this task is the second case; it says plan only and forbids
   dispatching.) Do not start a JVM or workflow here.
7. Put in the PR description (document: `sql/varka/AGENTS.md` "Pull requests", `.agents/review.md`,
   `pull-requests.md`): title `[VARKA-<n>] <what the change achieves>`, 80 characters at most;
   the mechanism of the change; the two class names, the dispatch command and the run link
   (post the link on the PR); the verdict line (`pass: no row slower by 10% by both...`) and,
   for any row marked slower, its A/A reading; the `/code-review high` result; the 1000-line
   count; and "a benchmark port merges with its pair" is not needed here since this is a
   change, not a port. If benchmark results files are committed afterwards, they come back as an
   artifact and are committed by hand; a pair run does not change committed files.
   The PR is opened with `open-pr.sh`, not `gh pr create` by hand (`dev/varka_ops/AGENTS.md`).
8. Done: PR open, pair dispatched, run link posted, verdict `pass` in the description.

### 4. Log
GOOD
- `sql/varka/AGENTS.md` "Read before acting": a bullet with the exact trigger phrase ("To show that
  a change made no kernel slower") and the pointer to point 4. Fastest hit in the audit.
- `benchmarking.md` point 4 gives the grep, the worked DOUBLE-to-BIGINT example with both
  classes, the dispatch command, the artifact name and the pass line. The example I was given
  matches it exactly.
- `benchmark.yml` input descriptions (lines ~68-105) agree with point 4.
- `VarkaFloatingCastBaselineBenchmark.java` Javadoc (line 39) names the sibling class.

GUESS
- `sql/varka/AGENTS.md` (the "if your task lets you open the pull request" bullet): nothing says how
  an agent decides whether its task "lets" it; I read it from the brief. One sentence: "A brief
  that says plan, read-only or do not dispatch is the second case."
- `benchmarking.md` point 4: if the change touches only the 128-bit kernel path, do you also need
  the 128-bit file? The pair is wide width only (`varka_bench_pair.sh` header: "wide width
  only"); so the 128-bit claim has no pair. Not stated in point 4.
- Which `rounds` value: point 4 uses 5, text says the default is 3; I took 5.

CONFLICT
- `CLAUDE.md` "Pull Requests": "Always get user approval before external operations such as
  pushing commits, creating PRs" vs `sql/varka/AGENTS.md`: "dispatch the pair yourself, without
  asking". CLAUDE.md says Varka's own AGENTS.md wins ("unless sql/varka/AGENTS.md ... says
  otherwise"), so it resolves, but the two bullets sit in different files.
- Minor: point 4 says base blank is the merge base "with vecbricks/varka master";
  `varka_bench_pair.sh` says "merge base of HEAD and origin/master". Same thing when origin is
  vecbricks/varka; not a real conflict.

SEARCH
- None over a minute. (The class check was my own verification, 4 greps.)

STALE
- None found: both classes, all six results files, the workflow inputs and `dev/varka_bench_pair.sh`
  flags exist as described.

DEAD END
- None.

OVERLOAD
- `sql/varka/AGENTS.md` is 21 KB and about two thirds of it (processes, TODO rules, Java first)
  does not serve this task; the bullet to follow is the one near the middle. `benchmarking.md` is
  72 KB, but the "Start here" section is self-contained, so reading stops at line ~140.

Tools/scripts: `dev/varka_bench_pair.sh` (found from point 4; its arguments from the file header,
not from a document body), `benchmark.yml` (found from point 4; arguments in point 4 and the
workflow's input descriptions), `dev/varka_ops/open-pr.sh`, `pre-pr-slot.sh`, `mark-reviewed.sh`
(named by `dev/varka_ops/AGENTS.md`; their arguments I did not read beyond its list).

### 5. Five document changes
1. `sql/varka/AGENTS.md`, that bullet: add "A brief that says plan only, read-only or do not
   dispatch is the case 'does not let you': end with the classes and the command."
2. `benchmarking.md` point 4: add one line that the pair measures the wide width only, and what to
   do for a change that affects the 128-bit file (a second `-f extra-java-options` run is not
   available in pair mode).
3. `benchmarking.md` point 4: add a ready-to-fill PR-description paragraph (class names, command,
   run link, verdict line, A/A reading) so a lead can paste it.
4. `CLAUDE.md` "Pull Requests": after "Always get user approval", add "except the pair dispatch of
   `sql/varka/AGENTS.md`" so the two texts do not read as a conflict.
5. `sql/varka/AGENTS.md`: split the 21 KB file so "Read before acting" comes first, before "Starting a
   row".

### 6. Did the code block me?
No. The documents were enough; the classes and sections are named as the documents say.
