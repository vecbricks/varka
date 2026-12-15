# The cold-start audit of 28 November 2026, fifth rerun

*Row 708 of `m8/PLAN.md` reruns task 2b, which read "mostly" in `VARKA-708-readiness-audit-4.md`, with a cheaper model on master `8438cc3443f` (after #2197). The verdict: mostly. The class and the recipe were found (`VarkaFloatingBaselineBenchmark` and `VarkaFloatingCastBaselineBenchmark` for a `DOUBLE` to `BIGINT` change, through the grep of point 4 and a class's Javadoc), but the two sentences of `sql/varka/AGENTS.md` on who dispatches read as a conflict, and the grep's example did not say to search the source and target together. The report follows, as written. Its fixes are in the change that commits this file.*

---

## Audit 708, rerun 5, report 2b: show a kernel got no slower
Repository head: 8438cc3443f

### 1. Verdict
From the repository alone I could start this task with no question: **mostly**.
Biggest obstacle: the documents disagree on who dispatches the measurement and who opens the pull request it needs. The measurement itself is well specified.

### 2. Path (bytes read before the first action was known)
1. `CLAUDE.md` (8415 B): points to `sql/varka/AGENTS.md`.
2. `sql/varka/AGENTS.md` (21060 B): the "Read before acting" line "To show that a change made no kernel slower..." points to `skills/benchmarking.md`, "Start here", point 4.
3. `skills/benchmarking.md` (71360 B file; I read about 8 KB, lines 1-140): "Start here" points 1-4 answered the task.
Cross-checks: `.agents/measurements.md` (4848 B), `.agents/pull-requests.md` (4762 B), `.github/workflows/benchmark.yml` inputs, `dev/varka_bench_pair.sh` header, `dev/varka_ops/AGENTS.md` (4072 B).
About 47 KB of documents before the first action, of which the task needed roughly 15 KB.

### 3. Plan (what I would do)
Important: I may not start the measurement unless my task lets me open a PR (see CONFLICT 1). I would end with the class and command in my report.

- **Which class** (from benchmarking.md point 4 plus the class Javadoc).
  - The grep point 4 gives (`grep -il '<operator or type>' sql/*/benchmarks/Varka*-jdk25*results.txt`) lands on `VarkaFloatingCastBaselineBenchmark`, whose titles read "DOUBLE try_cast(w AS BIGINT)".
  - That class's Javadoc (lines 39-40) says `VarkaFloatingBaselineBenchmark` "already times DOUBLE to BIGINT under the session's mode".
  - The sections are "DOUBLE cast to BIGINT, no nulls" and "..., one row in ten null" (results lines 26 and 74).
  - So the primary class is `VarkaFloatingBaselineBenchmark` (core). I would add `VarkaFloatingCastBaselineBenchmark` for the `try_cast` path. The list is my guess from the Javadoc, not from a document.
- **Which machine.** `AMD EPYC 7763`, 256-bit (benchmarking.md point 2). A pair run needs no expected-cpu, because both sides share one runner (point 2).
- **Commands** (point 4, verbatim form), after the lead has opened the PR as `<n>`:

      gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f pair=true \
        -f class=VarkaFloatingBaselineBenchmark,VarkaFloatingCastBaselineBenchmark -f rounds=5

  - Optionally add an A/A run for the noise: `-f base=HEAD`.
  - Laptop alternative, not counted by the owner's rule: `dev/varka_bench_pair.sh core VarkaFloatingBaselineBenchmark --rounds 5`.
- **Where the numbers come from.** The job summary page, and `summary.md` in the artifact `benchmark-pair-1-<Class>`, fetched with `gh run download <run-id> -R vecbricks/varka`. `pair.log` and each round's files are beside it.
- **What counts as "no slower".** The summary says `pass: no row slower by 10% by both the median and the best` (default threshold 10, a workflow input). A row marked `<-- slower` is read against the A/A pair, not called a regression at once.
  - A geometric mean within 3% is the pair's noise, and one row can move up to 14% (point 5).
  - The emitter change affects more than one operator, so I would also use the PR's CI bench if the lead wants other classes. That is my guess.
- **Pull request.**
  - Who opens it: the lead, or me if my task says so. `pull-requests.md`: "A builder agent ... does not push, open a pull request or merge unless its task says so".
  - How: `dev/varka_ops/AGENTS.md` steps 1-6: `pre-pr-slot.sh`, `/code-review high`, `mark-reviewed.sh`, `open-pr.sh <body>`. Never a hand `git push`.
  - Title: `[VARKA-<n>] <goal>`, at most 80 characters.
  - Body: the sections of `.github/PULL_REQUEST_TEMPLATE` verbatim, checked by `dev/varka_msg_check.py pr`.
- **What goes in the PR description** (my guess, from the rules scattered across documents):
  - The class names and the exact dispatch command.
  - The run link, also posted on the PR.
  - The pair's verdict line, copied from `summary.md`.
  - The per-row table.
  - The A/A noise when a row is marked.
  - The review's findings.
  - The line `Generated-by: <tool> (<model>)`.
- **Done** is the `pass:` verdict, or a flagged row explained against the A/A run, in the PR description.

### 4. Log
**GOOD**
- `sql/varka/AGENTS.md` "Read before acting", line "To show that a change made no kernel slower": one line, one pointer, to point 4.
- `skills/benchmarking.md` "Start here" points 1-4: the command, the pass line, the artifact name and the three outcomes.
- `.agents/measurements.md` also points to point 4.
- `dev/varka_bench_pair.sh` header: a full option list. `.github/workflows/benchmark.yml` input descriptions: `pair`, `base`, `rounds`, `threshold`.

**CONFLICT**
1. Who dispatches. `sql/varka/AGENTS.md` ("Read before acting", benchmark line): "a builder dispatches `benchmark.yml` on `vecbricks/varka` itself when a task needs numbers". The next sentence says: "The pair run reads a pull request; a builder whose task does not let it open one ends with the class and the command in its report, and the lead opens the pull request and dispatches". `.agents/pull-requests.md` says a builder "does not push, open a pull request ... unless its task says so". The first sentence reads as a yes, and the rest of the line and the second document make it conditional. A fix: one sentence in benchmarking.md point 4, "You dispatch only if your task lets you open the PR; otherwise report class+command".
2. Attribution. `dev/varka_msg_check.py` header: "no Co-Authored-By or Claude-Session trailer ... the only attribution is one `Generated-by:` line". My session's own instructions ask for a Co-Authored-By trailer. The repo wins for repo text. This one is not a repository inconsistency.
3. Which class. The grep method of point 4 finds the `try_cast` rows of `VarkaFloatingCastBaselineBenchmark` first. The class that times plain `DOUBLE cast to BIGINT` is `VarkaFloatingBaselineBenchmark`, and only that Javadoc says so.

**SEARCH**
- Finding the class for a DOUBLE to BIGINT cast: the point-4 grep (`grep -il` on results files) names 30+ files for "cast". I needed 3 more searches, and the Javadoc of the cast class, to land on `VarkaFloatingBaselineBenchmark` (results line 26). A fix: a table "operator or type to class" in benchmarking.md point 4, or a pointer to `MAP.md`.
- A second class list: `measurements.md` suggests `git grep -l '<f>(' -- 'sql/*Varka*Benchmark*'`. This is a different method from point 4.

**GUESS**
- Whether to run more than one class when an emitter change touches several operators. No document says how many classes are enough for "no kernel slower". Point 4 treats it per class.
- `rounds=5`. The document example uses it, but `workflow rounds` default is 3 and the script default is 5.
- Whether the PR must exist before I may dispatch (`pr=<n>` is required for a pair), and whether the branch must be pushed to the fork first. `pr` names a PR of `vecbricks/varka`, yet branches go only to `fork` and the PR opens from there. The path is implied across documents, not stated in one place.
- What exactly the PR description must carry for a benchmark claim.

**OVERLOAD**
- `benchmarking.md` is 71 KB. "Start here" is good, but nothing says "stop reading after point 5" to a reader whose task is only the pair run.
- `sql/varka/AGENTS.md` is 21 KB, mostly rows, matrices and processes that this task did not need.

**STALE, DEAD END**: none found. The file names, the workflow inputs and the script header matched the tree.

**Tools** (found how, documented arguments?)
- `gh workflow run benchmark.yml`: from benchmarking.md point 4, with arguments. The input list was in the workflow file.
- `dev/varka_bench_pair.sh`: from `.agents/tools.md` line 252 and benchmarking.md, with arguments in its header.
- `open-pr.sh`: named in `dev/varka_ops/AGENTS.md`. I did not read its arguments (my guess: see `INDEX.md`).

### 5. Five document changes
1. `sql/varka/AGENTS.md` benchmark line: replace the two-sentence ambiguity with one rule: "If your task lets you open a PR, open it and dispatch the pair yourself. If not, end your report with the class list and the dispatch command."
2. `skills/benchmarking.md` point 4: add "an emitter change to an operator: pick classes from `sql/varka/MAP.md` or this table (operator, class, results file)", with at least casts, arithmetic, intervals, decimal and dates.
3. `skills/benchmarking.md` point 4: add a worked example. For DOUBLE to BIGINT: `VarkaFloatingBaselineBenchmark` ("DOUBLE cast to BIGINT"), plus `VarkaFloatingCastBaselineBenchmark` for `try_cast`.
4. `.agents/pull-requests.md`: add a short "A PR that carries a benchmark claim" section: what the body shows (class, command, run link, verdict, A/A noise) and when the lead dispatches.
5. `dev/varka_ops/INDEX.md` and benchmarking.md: say that the pair run needs a PR already open from the fork branch, and how `pr=<n>` relates to the fork PR.

### 6. Did the code structure block me?
No, the documents were the problem. The only code reading I needed was the cast benchmark class's Javadoc (`sql/core/src/test/java/org/apache/spark/sql/execution/benchmark/VarkaFloatingCastBaselineBenchmark.java` lines 39-45), which pointed to the right sibling class.
