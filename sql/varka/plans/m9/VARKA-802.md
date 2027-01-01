# VARKA-802: Show on a pull request whether its diff has its green matrix

## 1. Where this came from

Milestone 9's row 802, filed from `m8/PLAN.md` 14.5 item 7 by the owner's answer 2(a) of
21 December 2026 (14.7): "The merge checks the matrix its diff needs: row 802". The row's
admission figure is that of 283 `[VARKA-n]` pull requests merged from 1 December 2026, 108 have
a green option matrix on their final head. Its **Done when**: a test refuses a code merge with
no green matrix on its head, passes one naming an exception and logs it, and passes a plan-only
head with none.

**The owner's answer of 24 December 2026.** He merges code with GitHub's merge button, which no
script sees: #2334 and #2332 are squashes of that day, and a merge script would guard only the
plan and results merges, which need no matrix. So the verdict is shown as a check on the pull
request (3.6), before the click. It is not required: master has no branch rule today, and one
can name the check later with no change here. The row's "refuses" then holds for the lead's
script and for the check's red state, and `m9/PLAN.md`'s text is amended to say so.

## 2. The admission check, done

All counts are offline, on `origin/master` at `b9236404ffb`, with
`dev/varka_matrix_scope.py`'s `kind()` over each first-parent commit since 1 December (the
diff from the merge base to the merged head). The row's 283 and 108 were not reproduced: they
need GitHub. My population is 339 first-parent commits, which holds squashes and any direct
commits too.

| count | value |
|---|---|
| first-parent commits since 1 December | 339 (247 merge commits, 92 others) |
| diff needs `full` / `changed` / `none` | 170 / 26 / 143 |
| merge commits whose diff needs a matrix | 141 |
| of those, the walk of 3.4 goes back across a master merge | 65 |
| of those, it stops at the head, on a commit that changes tested files | 66 |
| of those, it stops at the head, on a merge that differs in tested files | 4 |
| of those, the rest (no master merge before the walk ends) | 6 |

So 196 of 339 needed a matrix. For 65 of the 141 merge commits that needed one, a run on an
older head could count under 3.4, and a check of the exact head alone would refuse them unless
a run was dispatched after the last master merge. The count does not say on which head each run
was, or whether it was green. The owner lets a clean master merge run the Build alone
(1 November, and 18 December for two green matrices; both are in the lead's notes, and I found
neither merge rule in the repository). The gate has a test of the same shape, `why_full` in
`dev/varka_ops/pre-pr.sh`, for its own "merge-only" re-gate.

The shell copy of the scope rule that the owner's dispatchers use,
`~/varka-ops/matrix-scope.sh`, disagrees with `kind()` on 4 of the 339 diffs: twice it says
`full` for `changed`, twice `none` for `changed` (a benchmark class that a suite names, for
example `08d9d5b4890`). The check uses `kind()`, as the row says.

## 3. The design

### 3.1 The inventory

Commands: `git grep -n "gh pr merge" -- dev .github sql/varka/.agents sql/varka/AGENTS.md`;
`git grep -n -E "headSha|head_sha|Option matrix run" -- dev/varka_ops`;
`git grep -n varka_matrix_scope.py -- dev .github`; and in `~/varka-ops`,
`grep -n "gh pr merge" *.sh` and `grep -n "headSha\|displayTitle" merge-*.{sh,py} green-*.sh`.

**Sites that merge. In the repository: 0.** The merge step is outside it, so no repository CI
tests it today. Outside: 11 scripts, each with one `gh pr merge`.

| file:line in `~/varka-ops` | reads a matrix? | what it needs |
|---|---|---|
| `merge-verified.sh:23` | no | replaced by the repository's script |
| `merge-verified-unstable.sh:24` | no | replaced by `--allow-unstable` |
| `merge-when-green.sh:21`, `merge-plan-when-green.sh:19`, `merge-plan-pr.sh:16` | no | call it |
| `merge-loop.sh:24` | by `merge-ready.py` | call it |
| `chain-1799.sh:16`, `merge-1753-when-green.sh:11` | no | one-off PR: delete |
| `merge-1768-size-only.sh:23`, `merge-1768-size-only-b.sh:23` | no | one-off PR: delete |
| `merge-1769-1768-when-green.sh:15` | no | one-off PR: delete |

Eleven more scripts call `merge-verified*.sh` and merge only through it
(`grep -lE "merge-verified(-unstable)?\.sh" *.sh`, less the two themselves).

**Sites that tie a matrix run to a head, outside:** `merge-when-matrix-green.sh:8,11`,
`merge-ready.py:31-32`, `merge-on-vb-run.sh`, `merge-after-matrix-and-build.sh`,
`green-then-remerge-merge.sh:11`, `green-then-remerge-merge-vb.sh:11`,
`merge-repush-build-only.sh:10`. They take the first run in a `--limit 5` to `300` listing and
match a sha prefix. None checks the run's scope or configurations.

**Sites in the repository:** `dev/varka_ops/watch-any-ready.sh:32-33` (fork runs only) and
`ops-status.sh:29` (the comment's text). `watch-infra.sh:47-48` reruns failed matrix jobs, the
usual source of a partly rerun run. Scope consumers: the workflow (lines 348, 352, 413-475),
`decl-gate.sh:111` and the self-test step at `build_and_test.yml:1918`.

**Rules in prose:** `sql/varka/.agents/pull-requests.md`, "Who merges".

### 3.2 What is deliberately unchanged

- `dev/varka_matrix_scope.py`: it is imported, not edited.
- `watch-any-ready.sh`, `ops-status.sh`, `watch-infra.sh`: they report and merge nothing. A
  wrong "READY" is now caught at the merge.
- What the Build runs. The check only asks whether it passed on the head (3.4).
- Who merges. The owner still merges code.
- Everything in `~/varka-ops` until the row's last step (section 8): no builder edits it.

### 3.3 Registered op counts

Does not apply: no emitter change. `emitted_bytes.json` and the shape hashes are not touched.

### 3.4 The mechanism

Two files hold it: `dev/varka_merge_check.py` decides, `dev/varka_merge_pr.py` merges.

**The Build, for every kind.** The head `H` must have a successful `Build` run of its own, in
the fork, found by `head_sha == H`; one still running waits. `mergeStateStatus` does not prove
it: `update_build_status.yml` adds the `Build` check to a pull request after the push, with a
cron as the backstop, so a head can have no check yet, and `master` does not require it (no branch
rule on 24 December 2026). `--allow-unstable` accepts a completed Build with
failed jobs, never a running or missing one, and records their names.

**The scope a run had (the workflow change).** A run's dispatch inputs are not in the runs API
as far as I know, so a green run could be `scope=changed` or `configs=defaults` where the diff
needs `full`. The build job adds an output `record`, and the verdict step prints it as a
second notice, `title=Option matrix record`, on a green run:

    head=<40 hex> scope=full|changed|none matrix=auto|core|full configs=all|named

`head` is `inputs.sha || github.sha`. `scope` is read from `plan.json` in the workflow's own
shell, so a pull request's older scripts cannot set it: `none` when both lists are empty,
`changed` when `rest` is empty and the resolved scope was `changed`, else `full`. `named`
means `configs` was not blank. The check reads the notice from the verdict job's annotations.

**Required scope.** `need = kind(...)` of the diff from `merge-base(origin/master, H)` to
`H`, the pull request's head. A record covers it when `matrix` is `auto` or `full`,
`configs` is `all`, and `scope` is `full`, or is `changed` and `need` is `changed`. `core` is
refused: it omits the configurations of an option the diff adds. `need == none` passes with no
matrix lookup.

**Tying a run to `H`**, by the workflow's own run listing, paginated, never `gh run list -L`:

- **Fork** (the pull request's `head.repo`):
  `runs?head_sha=H&event=workflow_dispatch`. `head_sha` is the branch's commit.
- **vecbricks/varka**: the run's `head_sha` is master's, because it is dispatched with
  `--ref master`. The tie is the exact title `Varka option matrix of #<n> at <H>` and
  `head_branch == master`, over `runs?event=workflow_dispatch&created=>=<PR opened>`.
- In both, the record's `head` must equal `H`. The workflow fails a vecbricks run whose
  `sha` is not the pull request's head.

**Run states.** Over all tied runs on `H`, both repositories:

| state | effect |
|---|---|
| any run not `completed` | wait (exit 3), even beside an older green one |
| `success`, verdict job `success`, record covers `need` | green candidate |
| `success` without a record, or one that does not cover | no evidence, reason printed |
| `failure`, `timed_out`, `startup_failure` | red |
| `cancelled` with a job but the verdict failed or timed out, in an attempt no later one passed | red |
| other `cancelled`, `neutral`, `skipped`, `stale`, `action_required` | no evidence |

The verdict job is left out of the `cancelled` rows: it runs with `always()` and fails when a
stage was cancelled, so every cancelled run holds a failed job. It passes when a green candidate
exists and no red run started after it. A **partly rerun**
run is judged by its latest attempt: the run's conclusion, the latest verdict job and its
record; a cancelled one also by the red jobs of earlier attempts. A job cut at its time limit
ends `cancelled`, and its annotation alone says it timed out. Runs are ordered by
`run_started_at`. `head` and the inputs cannot change between attempts. An API error or an unknown
shape exits 2: it never passes.

**A merge of master after the run.** The new head has no run. The check walks the first
parents from `H` while each step changes nothing a matrix tests:

- a merge commit whose second parent is on `origin/master`: take the files where it differs
  from `git merge-tree --write-tree p1 p2`, drop the paths master's `sql/varka/.gitattributes`
  marks `merge=varka-generated` or `linguist-generated`, and `kind()` of the rest is `none`;
- any other commit with one parent: `kind()` of all the files it changes is `none`. Nothing is
  dropped: `kind()` says `full` for `coverage.json` and `types.tsv`, which suites read, so a
  commit that edits or regenerates them needs its own run;
- anything else stops the walk: an octopus merge, a hand-resolved conflict in a tested file.

This is `why_full` of `pre-pr.sh` with `kind()` in place of its file pattern, which also lets
through generated files in any commit and `sql/varka/matrix/*.tsv`.

The check goes from `H` to older heads and stops at the first head that has a **green run
covering `need`** or a **red run**; the later of the two on that head decides. A head with only
cancelled, neutral or narrower runs is passed over, so a `configs=` run on the head does not
hide an older green. A run still going on any head it looks at makes it wait. A pass from an
older head is recorded as `carried`. Master moving without a merge into the branch changes
nothing: the run tested `H`, as today.

**The exception.** One line of the description, outside code fences:

    Matrix-Exception: <id>
    Matrix-Exception: owner -- <the owner's words> (<day Month year>)

`<id>` names a line of `dev/varka_ops/merge-exceptions.tsv`, read from `origin/master`, so a
pull request cannot grant itself one. It is tab-separated, with `#` comments and the columns `id
row granted expires pr words`, as `VARKA-805.md` reads them: dates are `yyyy-mm-dd`, `row` is a
row of a milestone's table (802 for the first two), `pr` is a number or `any`. An unknown,
expired or other-PR id, a malformed line or two lines refuse. It is read only when the runs do
not pass; with a valid one the merge proceeds whatever the matrix runs say (the Build rule
stands), and the record states what was seen (no run, a red run's URL, running). The `owner`
form is for a word given for one pull request. **Nothing authenticates either form**: agents act
with the owner's account. The control is that every use is on record.

**Red runs.** 14.5 item 7 gives the "count green" rules as the example: a matrix whose only
failures are named tests counts as green. The check does not read which tests failed. Such a
rule is a grant whose `words` name the tests; whoever merges checks the failed bins, and the
record says `saw red <url>`. A rule that ends "when #n merges" gets a date too, and its row is
deleted when the condition is met. The matrix rules I know of (12, 16, 18 and 19 December) each
end at a merge that master now holds (#2138, #2205, #2249, #2266, #2241, #2248), so I seed none
of them. The `torch.jit` rule of 22 December is about the Build, not the matrix.
`--allow-unstable` is recorded as `unstable: <job names>` at the end of the trailer.

First rows: `pre-record` (runs dispatched before 802a have no record; expires seven days after
802c merges; an open fork branch gets a record sooner by dispatching on vecbricks, or by merging
master and dispatching on the fork) and `both-green-keep-both` (18 December: two green matrices
and a hand-resolved conflict keeping both sides; master gets a full matrix after; a standing
rule gets a date that the owner renews).

**The record.** The script prints one line and appends it to
`$VARKA_OPS_HOME/logs/merge-matrix.log`; after the merge it posts it as a PR comment; and the
commit on master carries it as a trailer, which outlives the laptop:

    Varka-Matrix: none
    Varka-Matrix: green full <run url>
    Varka-Matrix: carried full <run url> from <old head>
    Varka-Matrix: exception <id>; saw <state>

`gh pr merge --body` carries it. A merge commit's body is otherwise the title, so it becomes
the title, a blank line and the trailer. A squash keeps the branch's `Generated-by:` line
beside it, and no `Co-Authored-By:`. `dev/varka_plan_lint.py` reads commit subjects only
(`git log --format=%s`), which stay as they are.

**Signatures** (the API is injected, so the self-test needs no network):

    def required_scope(repo: Path, master: str, head: str) -> str      # full|changed|none
    def carried_heads(repo: Path, master: str, head: str) -> list[str]  # head first
    def build_of(api, pr: PullRequest, head: str) -> Build  # state, failed jobs
    def tied_runs(api, pr: PullRequest, head: str) -> list[Run]
    def parse_exception(body: str, registry: list[Grant], pr: int, today: date) -> Grant | None
    def judge(need: str, build: Build, heads: list[list[Run]], grant: Grant | None) -> Verdict

    dev/varka_merge_check.py PR [--repo DIR] [--exceptions FILE] [--allow-unstable] | --selftest
        # 0 pass, 1 refuse, 3 wait, 2 error
    dev/varka_merge_pr.py PR [--squash] [--allow-red] [--dry-run] | --self-test

`parse_exception` raises `ValueError` on a bad line. `dev/varka_merge_pr.py` calls the checker's
`check` and merges only on its pass, for the head it printed. It runs master's copy of the
checker, which reads master's scope rule and registry: a stale checkout or the pull request's own
copy decides nothing.

*Added on 25 December 2026.* `dev/varka_merge_pr.py`, made at the owner's word before 802c, merged
with the pull request's description as the commit message and showed the matrix without enforcing
it. 802c puts its check into that script in place of a second one, `merge-pr.sh`, which this sheet
planned; every mention of it below is now of `dev/varka_merge_pr.py`. `--allow-red` is that
script's name for `--allow-unstable`, and it passes the checker that flag.

*Corrected on 26 December 2026, in 802c. This holds over "The record" above.* The merge is the
API's call, with the head as `sha`, so the trailer is the last line of the commit message the
script builds from the description, for a squash too. The comment holds the line as a code span,
since its words may be the author's. The log line adds the time, the pull request and its head.

### 3.5 Alternatives rejected

- **A required status check.** It would block the web button too. It needs a branch rule that
  master does not have, and a way round it for each exception. The check of 3.6 is the same work
  without the rule, which can follow.
- **A report after the merge.** It finds the gap when it can no longer be stopped.
- **The scope in the run's name.** A run name sees only inputs, not what `auto` resolved to.
- **Inferring the scope from the job list.** Bins of both stages have the same names.
- **Fixing `matrix-scope.sh` and `merge-verified.sh` in place.** Outside the repository there
  is no test in CI, so **Done when** could not be met.
- **No carry, an exception per master merge.** Up to 65 of 141 merge commits that needed a
  matrix could call for one, and a line typed that often stops meaning anything. Question 2
  gives its size, since the row's text asks for it.

### 3.6 The check on the pull request

`varka_merge_check.py PR --post` writes a check run named `Matrix verdict` on the head it judged:

| the checker says | the check |
|---|---|
| pass (`none`, green, carried, an exception) | `success`, its title the `Varka-Matrix:` line |
| refuse | `failure`, its title what is missing: no run, a red run, a scope too small |
| wait | `in_progress`, with the run's link |
| error | `failure`, with the error: a required check counts `neutral` as passed |

It judges the matrix alone. The Build has its own check, so a red Build does not turn this one red.

`.github/workflows/varka-matrix-check.yml` runs it, from the default branch, with `checks: write`.
It checks out master with its history and fetches each open pull request's head as
`refs/pull/<n>/head`, for the diff only: it never checks out or runs that code. It judges every
open pull request, or the one that a `workflow_dispatch` names. It starts:

- on `workflow_run`, when "On pull request update" completes, which is a new head;
- on `workflow_run`, when "Varka option matrix" is requested or completes on vecbricks/varka;
- on `workflow_dispatch`, for what sends no event here: a matrix on the fork, and an edited
  description. The lead's script that dispatches a fork matrix dispatches this one too.

While a verdict is "wait" the job stays and judges again every five minutes, one loop at a time,
and dispatches itself again at its time cap, as `update_build_status.yml` does. So a fork matrix
that ends after the Build still updates the check. `update_build_status.yml` is not edited: its
loop ends with the last fork Build.

Self-test, beside 802b's: each of the four states maps to its row of the table, and a head with
no run is `failure`. **Planted:** `error` mapped to
`neutral`.

*Corrected on 26 December 2026, before and in the review of 802d. This holds over the text above.*

- `--post` neither reads nor judges the Build: the merged `judge` refuses a red one. The head is
  fetched into no ref, as 802b merged it, and a shallow clone is an error.
- An error is "unknown": `failure`, titled so, with the read that failed. A 404 for the fork's
  matrix runs alone means none. A read is tried three times.
- A completed check stays completed on GitHub, so only one in progress is patched; another state
  or title is a new check run, and neither changed writes nothing.
- A check run is of a commit: one verdict a head, the worst of its pull requests', naming them.
- The Details link is a run of this repository or of the head's, or none; the line is a code span
  in the summary, since its words may be the author's.
- An exception counts only from an owner, member or collaborator, and shows as `neutral`.
- `varka_merge_pr.py` refused every check that was not green, and passes over this one. A check
  that is not green makes GitHub call the state unstable, so `watch-any-ready.sh` takes that as
  clean when this check is all that is not green; `matrix-after-build-link.sh` starts the
  workflow after it dispatches a matrix on the fork.
- Each git command has 120 s and each pull request 300 s; more than 50 changed benchmark classes
  under `src/test` need a full matrix; a changed file name that starts with a dash is an error.
  The scope script's own `git grep` needs `-F -e`: that change needs a full matrix, so it is a
  pull request of its own.
- The workflow runs on master alone, on `completed` events, on dispatch and hourly, and passes
  every ten minutes: about 35 requests a pass at ten open pull requests, under a third of the
  token's 1000 an hour. A head that waited is waited for until a pass reads it. No job
  dispatches the next loop: the schedule does, so no job may start workflows.
- The checkout takes every blob: without them the scope rule's `git grep` fetched one at a time.

*Corrected on 27 December 2026. This holds over the text above on where the check runs.* The
loop of `varka-matrix-check.yml` and the loop of `update_build_status.yml` held two of the 20
runner slots between them (in the 16.8 hours measured, 32.7 slot-hours, with one of the two
running at every moment). The updater's job now runs both.

- It runs `varka_merge_check.py --post --watch` as a child beside its passes, started again within
  ten minutes of its end and for a new head. A verdict waits from a child that ends with 3 until a
  later one ends with 0.
- The child clones master with its history for itself, so the Build sync waits for and fails with
  nothing but its own small checkout.
- It takes the matrix's `workflow_run` events and the cron, and runs on vecbricks/varka alone.
- The loop ends 330 minutes into the job at the latest. A second job, `again`, dispatches the
  next run when work was left or the first job was cut off, and only after one that ran 300
  minutes or more, so runs that fail at once cannot chain. It alone holds `actions: write`: the
  checker, which reads what pull request authors wrote, runs without it.
- `varka-matrix-check.yml` is left with `workflow_dispatch` alone: one pass, whose completion
  starts the updater. So two writers may meet. `post_check` ends every older run of its own that
  is still in progress, and leaves a run added since its verdict's reads began.

*Corrected on 31 December 2026. This holds over "an exception counts only from an owner, member or
collaborator" above.* GitHub shows a private membership of the organization to its members alone, so
the token of the workflow read the owner's own pull requests as an outsider's, while
`varka_merge_pr.py`, which runs with the owner's token, took the same line. The check now also
counts an exception of an author who may write to the repository, which it asks GitHub for
(`collaborators/<login>/permission`). It asks only where a description names an exception and the
association does not settle it. A 404, for an author who
is no user, is a plain refusal; any other answer that cannot be read is "unknown", a `failure`.
`varka_merge_pr.py` keeps its reading.

### 3.7 One green matrix for a batch of pull requests

*Added on 29 December 2026.* The owner's words of that day: "test first, then merge". Pull requests
that each need a full matrix are merged on one test branch, up to four on top of master, one full
matrix runs there, and when it is green all of them are merged. The rule for that run:

**Which runs.** Only the fork can test a branch that is no pull request. The branch is
`varka-batch-<n>-<n>[-<n>[-<n>]].<8 hex of the tree>`, so the runs of a batch are found by name in
the fork's listing. The name only finds them: every number in it is proved below. They are read
when the pull request's own runs do not decide: its own green, red or running run comes first, so
another member's failure does not take back a green one. The newest batch with evidence decides; a
red or running one is red or running for each member.

**What the run must have done.** Its record is of the batch's tip `T`, and covers the member's
need by the test of 3.4: full, or `changed` for a member that needs no more, and `configs=all`.

**What `T` must be.** From `T` down the first parents there is one merge commit for each number, in
the name's order from the bottom, and below them a commit of master. Each is exactly the merge git
makes of its two parents, without a conflict, in a repository without settings or attributes, which
is how GitHub merges. So a resolution or a fix made only there does not count, in a generated file
either: the merge driver of a clone could make a tree that GitHub's merge does not.

**Whose commits.** The second parent of each merge is what was tested of that pull request:

- of the one being judged, and of any other that is open, it is the head or an older one that
  `carried_heads` reaches from it: only clean merges of master and changes no configuration tests
  lie between;
- of one that is merged, it is the head or an ancestor of it;
- one that was closed unmerged, or pushed again, ends the batch for all, since what was tested
  will not land.

**What master may gain.** 3.4 does not cover this: there, master moving changes nothing, because
the run tested the head alone. A batch's run tested the tree that is to land. So the
check merges the tested heads of the members that landed into the master commit below `T`. Where
today's master differs from that is what it gained besides. A member that landed as it was tested,
by a merge commit or a squash and in any order, adds nothing there. The rest must be paths that no
configuration tests, by the same `kind()` that lets an older run stand for a newer head; a
conflict refuses. So code, a suite or a revert that lands between two members stops the
second, and a plan does not.

**What the verdict says**, on the check, in the commit and in the log:

    Varka-Matrix: batch full <run url> of #<n>, #<n> and #<n> at <T>

**The command**, `dev/varka_batch.py`, which writes nothing to GitHub:

- `build N N [N [N]]` makes the branch from master and the heads, in that order, with the merge
  above. It refuses a conflict, a pull request that is closed, a draft, not based on master,
  without a green Build, or whose own matrix is red or running, and more than four. It prints the
  branch, its tree and the commands that push it, dispatch its matrix and post the verdicts.
  The push skips `dev/varka_push_check.py`, whose size cap and generated-file rule are for one
  pull request.
- `compare BRANCH` after the merges: whether master's tree is the tested one. Only files that no
  configuration tests may differ.

Each pull request whose own runs do not decide costs one more listing a pass, and each that a batch
passes one request for each other member, so the budget of 3.6 holds.

Not covered: a commit that lands between the verdict and the merge call, which `compare` shows
afterwards; a member that never lands after the others did, which `compare` shows too; and master
between two merges, which holds some members without the rest and which no run tested.

Rejected: today's master merged with `T` and compared with `T`, the first build of this rule,
since a member squashed and then reverted shows no difference there; a batch as a pull request of
its own on vecbricks/varka, whose runs need one; the merge's subject for the numbers, which costs
a fetch of each batch to find a member.

## 4. Files

| file | what | part |
|---|---|---|
| `.github/workflows/varka-option-matrix.yml` | the `record` output and notice | 802a |
| `dev/varka_bin_units_test.py` | the record's four fields; the verdict prints it | 802a |
| `dev/varka_merge_check.py` (new) | the decision and its self-test | 802b, 802c |
| `.github/workflows/build_and_test.yml` | the self-test in "The house rules' checks" | 802b, 802c |
| `sql/varka/.agents/tools.md` | the checker's bullet, which the tools lint requires | 802b |
| `dev/varka_merge_pr.py` | the check before the merge, the record, and its self-test | 802c |
| `dev/varka_ops/merge-exceptions.tsv` (new) | the registry, with a licence header | 802d |
| `sql/varka/.agents/pull-requests.md` | "Who merges": agents only by this script; the line forms | 802c |
| `sql/varka/.agents/tools.md` | the script's bullet | 802c |
| `.github/workflows/varka-matrix-check.yml` (new) | post the verdict on each open pull request (3.6) | 802d |
| `dev/varka_merge_check.py` | `--post` and its self-test | 802d |
| `dev/varka_merge_check.py`, `dev/varka_batch.py` (new) | batches (3.7) | 802f |

## 5. Tests, and what each is for

**802a**, in `dev/varka_bin_units_test.py`, running the workflow's step text as its
`Verdict` class does:

- The plan step's `scope` for: full; changed with bins; changed with none, which must say
  `full`; none; `configs` given, which must say `named`.
- A green verdict prints the record; a red one does not.
- **Planted:** drop the `changed with no bins` branch; the second case must fail.

**802b**, `dev/varka_merge_check.py --selftest`, on fixture API responses and a scratch
repository. Each case has a green Build of the head unless it says otherwise.

- **Done when 1:** a code diff with no run refuses. Also: a red run, a `changed` record for a
  `full` need, `configs=named`, `matrix=core`, no record, a neutral run, a cancelled run.
- **Done when 2:** the same code diff naming a registry id passes, and its record line holds
  the id and the state seen. The `owner` form too. Expired, unknown and doubled lines refuse.
- **Done when 3:** a plan-only diff passes with `need == none`, and the matrix runs were not
  listed.
- The Build: none, red or of another head refuses, even for `none`; running waits; red passes
  with `--allow-unstable`.
- The tie: a title whose sha is a prefix, a fork run of another head, and a record whose `head`
  differs are each no evidence.
- States: a fork run, a vecbricks run (other `head_sha`) and a rerun green on attempt 2 pass; a
  cancelled run whose only failed job is the verdict does not turn a green red; one with a
  failed bin does. A run in progress waits. Red after green refuses. An API error exits 2.
- Carry: a clean master merge; a merge with only a generated file resolved; a merge with a code
  file edited (refuses); a plan-only commit after the run; a commit of `coverage.json` alone
  after it (refuses); a `configs=` run on the head over an older green (passes, carried).

**802c**, `dev/varka_merge_pr.py --self-test`: a stub `gh` on `PATH` logs its calls, and the
ops home is a temporary directory. On a refuse, wait or error from the checker, no merge
call. On a pass, one call with the head's `sha` and the trailer, then one comment. **With
an exception:** a body naming a fixture id goes through the real checker, and the log line, the
trailer in `--body` and the comment all hold the id and the state seen.

**Planted failures**, run once each and quoted in the pull request; each self-test must fail:

- 802b: `judge` accepts a `cancelled` run; it ignores the record; it matches the vecbricks
  title by prefix (the tie); it compares no head with the record's (the tie); the walk drops
  generated files from an ordinary commit (the carry); it skips the `merge-tree` comparison (the
  carry).
- 802c: `varka_merge_pr.py` ignores the checker's verdict; it posts no comment.

**If it is undone later.** From 802c on, the checker's self-test fails when `build_and_test.yml`
no longer runs `varka_merge_pr.py --self-test`, and the script's when it no longer runs the
checker's, so removing one line shows in the other. The checker's also fails on a `gh pr merge`
or a merge API call in any tracked file under `dev/` or `.github/` other than the script, and
on "Who merges" no longer naming the script. Neither sees a merge by the web button or by a
script outside the repository; the check of 3.6 shows the verdict before one.

**Added CI time.** Both self-tests use fixtures, a scratch repository and a stub; my estimate is
under 30 s together in "The house rules' checks". No run measured it. *1 January 2027:* it held, by
about 19 s ("The close" in 9).

## 6. The measurement

Does not apply: no kernel or benchmark change. After 802c, run `varka_merge_pr.py --dry-run` on
every open pull request and record what each would get.

### 6.1 Predictions, registered before the run

1. Of the open pull requests needing a matrix, none passes on a run dispatched before 802a.
   A vecbricks run dispatched after 802a has a record. A fork branch has none until it merges
   master, since a fork dispatch runs the branch's own workflow; it needs that merge and a
   dispatch, or a dispatch on vecbricks, or `pre-record`.
2. Over the first ten code merges after 802c, at most one uses an exception.

## 7. Risks

1. **The annotations API or the run listing behaves otherwise than assumed.** The check then
   refuses (fail closed). 802a's own pull request is the first live record; read it through
   the API before 802b opens.
2. **A fork's branch can edit its workflow and print any record.** The diff then holds the
   workflow and is reviewed. vecbricks runs master's workflow.
3. **Carry accepts a clean merge that breaks behaviour.** This is the owner's rule of
   1 November; the Build and master's run after the merge remain.
4. **`merge-tree` depends on the clone's merge driver.** Differences in generated files are
   allowed either way, so only the other files' answer matters.
5. **Old vecbricks runs share the title form.** Exact match and the record's head bound it.
6. **A cancelled run's report job may fail on partial records**, which counts as red. It errs
   towards refusing; a run dispatched afterwards clears it.

Open questions, each with a recommendation:

1. **Does the owner merge by the web button?** Yes, and he keeps it: the verdict is a check on
   the pull request (3.6), his answer of 24 December 2026.
2. **The row's text says "without that run green on the head"; the carry relaxes it.** The lead
   amends the row's text before 802b is built, on the owner's standing rule of 1 November, by
   which a clean merge of master runs the Build alone. The carry stays. Without it, 802b is about
   420 counted lines in place of 550: no `carried_heads`, no `.gitattributes` reading, and the
   carry tests and their two planted failures go. In their place: a clean master merge after a
   green run refuses, and passes with an exception line. Each such head then needs a new dispatch
   or a line.
3. **Is the free `owner -- words` form allowed, or registry ids only?** Recommend allowing it:
   a word for one pull request should not cost another pull request.

**Not checked on GitHub (no network):** that the verdict's notice is returned by
`check-runs/<job id>/annotations`; the `head_sha` and `created` filters and their result cap;
what `mergeStateStatus` says for a head with no check; a
vecbricks run's `head_sha`, `head_branch` and `display_title` (taken from the workflow and the
owner's scripts); that a failed-jobs rerun keeps the build job's outputs; that `--body` leaves
the merge subject alone; the states of open pull requests; the row's 283 and 108.

## 8. Sequencing

Four parts, one pull request each, in the order 802a, 802b, 802d, 802c, then the switch: the
check that the owner sees comes before the lead's script. Each part
merges alone and leaves master working.

- **802a, the run says what it ran.** The workflow and its test, about 100 counted lines.
  **Title:** `[VARKA-802] The option matrix records the scope it ran`.
  **Branch:** `varka-802a-record`, from master.

  *Sheet refresh (26 December 2026).* The workflow, its test and the scope script are unchanged
  since `b9236404ffb`, so the anchors hold. The branch is `varka-802a`, not
  `varka-802a-record`. The first assumption of risk 1 holds for notices: the annotations API
  returned the title and message of the verdict's `Option matrix green` notice of run
  51835802159 on vecbricks/varka. The record's own notice is still to be read there.

- **802b, the check.** The checker and its self-test, about 550 counted lines, over half of
  them tests. It reads no registry until 802d adds one.
  **Title:** `[VARKA-802] Check that a pull request has the green matrix it needs`.
  **Branch:** `varka-802b-check`, from master after 802a merged.
  *Since 802b.* The merged checker already reads master's registry and takes a missing file for
  an empty one, so 802d adds the file alone. `pre-record` cannot expire "seven days after 802c
  merges" before 802c exists: 802d dates it 2 January 2027, and 802c may move it.
- **802d, the pull request shows it.** The workflow, `--post`, its self-test and the exception list
  with its `pre-record` line, without which each run from before 802a would show red. About 250
  counted lines. **Title:** `[VARKA-802] Show the matrix verdict as a check on the pull request`.
  **Branch:** `varka-802d-post`, from master after 802b merged.
- **802c, the merge asks.** `dev/varka_merge_pr.py` and the documents, about 230
  counted lines.
  **Title:** `[VARKA-802] The merge refuses a diff without its green matrix`.
  **Branch:** `varka-802c-merge`, from master after 802b merged.
- **The switch, the row's last step** (the lead, no pull request). The lead's scripts in
  `~/varka-ops` merge only through `dev/varka_merge_pr.py`: the four that call `gh pr merge` and the
  live callers of `merge-verified*.sh` point at it, the one-off ones and `merge-verified*.sh` go,
  and dispatches take `scope=auto` in place of `matrix-scope.sh`. Until then nothing is enforced, so
  the row is not **Done**. *1 January 2027:* this step is not finished, and the row closes without
  it: its done-when does not name the step, and since 31 December the row's text puts it outside.
  What is left is a debt in `m9/PLAN.md` 7; see "The close" in 9.

- **802f, a batch.** 3.7: the rule in the checker, `dev/varka_batch.py` and the documents.
  **Title:** `[VARKA-802] Accept one green matrix for a batch of pull requests`.
  **Branch:** `varka-802-batch-check`, from master.

- **802g, the owner's exception** (added on 31 December 2026). The correction in 3.6.
  **Title:** `[VARKA-802] Count the owner's exception in the matrix check on a pull request`.
  **Branch:** `varka-802g-owner-exception`, from master.

After 802d merges, the lead reads the check on three open pull requests: one whose matrix is green,
one with no run, and a plan.

The commands that prove them: the first two for 802a, with its full matrix; then each part's
own `--selftest` and the last two.

    python3 dev/varka_bin_units_test.py --selftest
    python3 dev/varka_matrix_scope.py --selftest
    python3 dev/varka_merge_check.py --selftest
    python3 dev/varka_merge_pr.py --self-test
    python3 dev/varka_tools_lint.py
    python3 dev/varka_msg_check.py size

- **802a** changes the workflow, so `kind()` says `full`. `matrix-vb.sh` refuses it, since
  vecbricks runs master's workflow: dispatch it on the fork.
- **802b**, **802c** and **802d** touch `dev/`, `build_and_test.yml`, a new workflow and documents
  only, so they need no matrix. None touches `dev/varka_bin_units_test.py`, for which `kind()`
  says `full`. The checker's name must not start with `dev/varka_matrix`, which `FULL` matches.
  All are merged the old way, the new one being what they add.

**Beside other rows.** 802a shares no file I found with rows 642, 646, 653, 803, 804 or 807;
only the workflow's line numbers in others' plans may shift. 802b and 802c share
`build_and_test.yml` with 646, 653 and row 805's parts, `tools.md` with 646 and 803, and
`INDEX.md` with 653 and 805. Each edit is a few separate lines, so they can run beside those
and take the second merge. The plans of 642, 804 and 807 name none of these files (803, 804
and 807 read from their local branches).

**Row 805.** Its check (a) is this row; 805 only cites the self-test. Left to 805: checks (b)
to (f) and the review stamp's findings file. Row 805's plan (`VARKA-805.md`) owns the lint on
this list's expiry dates: its `--dated` check reads `row` and `expires` from
`merge-exceptions.tsv` once 802d lands. 802 only refuses an expired entry at merge time.

## 9. Outcome

### 802a, built on `varka-802a`

The build job's planning step writes the output `record`
(`head=... scope=... matrix=... configs=...`, as 3.4 gives it), and the verdict job prints it as
the notice `Option matrix record` on a green run. A green run of no bin prints it too, with
`scope=none`. `dev/varka_bin_units_test.py` runs the planning step's text over a stub planner's
plan and the real scope script, and the verdict step's text green and red.

Planted on the workflow, each failing one case and then restored:

- `changed` recorded without looking for an empty second list: the run with no changed-suite bin
  says `changed`;
- the record printed before the red verdict's exit: the red run publishes it;
- `configs` always `all`: the named list is not recorded;
- `auto` recorded for a diff that could not be read: such a run plans the core list and says
  `matrix=core`.

Not yet seen: a live run's record through the annotations API, and that a rerun of failed jobs
keeps the build job's outputs. The sheet estimated about 100 counted lines; the tests took it
over that.

### 802d, built on `varka-802d-post`

The check of 3.6, as corrected there, with `dev/varka_ops/merge-exceptions.tsv` (`pre-record` and
`both-green-keep-both`). Each correction has a case in the checker's self-test.

Not yet seen, since the workflow starts only once it is on master: that its events start it; that
its token creates a check run on a fork's head and reads the fork's runs and annotations; a new
check run in progress after a completed one, as GitHub's page shows it; the requests an hour.

### 802c, built on `varka-802c-merge-step`

`dev/varka_merge_pr.py` calls master's copy of the checker's `check` and merges only on its pass;
a refusal, a wait and anything that cannot be judged print the reason and merge nothing. Its own
reading of the matrix runs and of the scope is gone. A merge puts the `Varka-Matrix:` line in the
commit's trailers, `merge-matrix.log` and a comment. The self-test runs the script against a stub
`gh`, a scratch clone and the real checker; the checker's self-test now fails if CI stops running
the script's, if "Who merges" stops naming it, or if another file under `dev/` or `.github/`
merges.

Planted, each failing the script's self-test and then restored:

- the checker's verdict ignored: eight cases failed (`missing`, `red`, `narrow`,
  `wait`, `error`, `no clone`, a pass of another head, and master's checker refusing);
- no comment posted: five cases failed.

Not done: the `--dry-run` over the open pull requests of section 6, and the switch of the scripts
in `~/varka-ops`, the row's last step. `VARKA-805.md` 3.1 still names `merge-pr.sh`.

*29 December 2026.* All five parts are merged and the check run has since refused and passed open
pull requests. No pass by a named exception has been shown on one, which the row's done-when asks.

### 802f, built on `varka-802-batch-check`

The rule of 3.7 is in `dev/varka_merge_check.py`, and `dev/varka_batch.py` holds the command and the
self-test of both, over the checker's scratch repository. A scratch clone merged #2547, #2550,
#2551 and #2553 of 29 December 2026 without a conflict; `build` itself refused them, since the
Build of #2547 was running.

Planted in the checker, each failing that self-test and then restored: the merges of the test
branch not compared with git's own; what master gained ignored; another member's new push ignored;
the judged head not looked for in the branch; a branch that starts beside master; a member closed
unmerged; a red batch skipped; a narrower scope accepted; the pull request's own red run
overridden; the oldest batch first; the clone's merge drivers used; master merged with the tip in
place of the landed members; the landed members left out; a merge later than the read of master.

The review found that the push check of the pre-push hook refuses a batch of two pull requests
that pass the size cap apart, and that a squashed member reverted on master went unnoticed; both
are fixed above. The hook then passed the four merged heads in the scratch clone.

Replayed on two pull requests that had landed one after the other: #2543 and #2546 merged by this
rule onto the master before them give the tree master had after both (`5f1406ca077`), so GitHub
merged them as git does without settings. With master at #2543's merge the rule accepts such a
batch for #2546, and with today's master, which holds #2540 as well, it refuses.

Not yet seen: a live run of a batch, and members landing after one.

### 802g, built on `varka-802g-owner-exception`

*31 December 2026.* Why no pass by an exception has shown on an open pull request, although 27
merges from 29 to 31 December have one in their `Varka-Matrix:` trailer. The check run was read on
the last head of each pull request whose description names an exception. None of them ever got a
`neutral` one. On those that were judged after the line was written, the check says "the exception
does not count: its author is not a member of the repository": sixteen while they
were open (#2535, #2566, #2568, #2570, #2576, #2579, #2581 to #2584, #2586, #2588 to #2591 and
#2595) and four after their merge. The author is the owner, whose membership of the organization is
private: the API gives `MEMBER` for such a pull request to his own token and `NONE` to a reader
without one.

The correction is in 3.6. Its self-test has an author who may write, one who may only read, a bot,
an author GitHub knows as no user, a deleted account and an endpoint that fails. Planted, each
failing that self-test and then restored: a 404 let through as an error; `read` counted as writing;
any permission counted; the association alone, as before.

Read on GitHub for the other two showings of the done-when: a refusal on an open pull request
(#2551's check 162693571112, "the diff needs a full matrix: saw no covering run", 29 December) and
a pass with no matrix needed (#2613's check 164078502190, "Varka-Matrix: none", 31 December).

Left as it was: a member or a collaborator who may only read still counts, by the rule of 3.6.

Still owed from 802c, and outside the done-when: the `--dry-run` over the open pull requests of
section 6, which scores prediction 1 of 6.1.

Not yet seen: that the workflow's token may read the permission. GitHub's documentation asks for
"Metadata" read, which every workflow token has. The first open pull request that names an
exception after this merges shows it, and is the third showing.

Also read: no merge has a `Varka-Matrix: batch` trailer, so the rule of 3.7 has not passed a pull
request yet. The batches of 30 and 31 December were merged by the owner's exception instead: the
first holds more pull requests than the four that 3.7 allows, and the second was fixed after its
matrix, by the words of the exception.

### The close, 1 January 2027

The row's done-when, clause by clause.

**"A test refuses a code merge with no green matrix, passes one naming an exception and logs it, and
passes a plan-only head with none."** Met. `dev/varka_merge_check.py --selftest` (35 cases) and
`dev/varka_merge_pr.py --self-test` (25 cases) pass on master `680609c30e3`. In the script's,
`test_an_exception_merges_and_is_recorded` reads the exception back from the log, and
`test_no_verdict_but_a_pass_merges` refuses a missing and a red run; the checker's has the plan-only
head.

**"The check has shown each of the three on an open pull request."** Met, by the check run `Matrix
verdict` read on GitHub:

| showing | pull request, while it was open | check run | what it says |
|---|---|---|---|
| a refusal | #2551, 29 December 2026 | 162693571112, `failure` | "the diff needs a full matrix: saw no covering run" |
| a plan-only head | #2611, 31 December, `m13/PLAN.md` alone | 164012489085, `success` | "Varka-Matrix: none" |
| an exception | #2622, 31 December, 19:34 UTC | 164191401910, `neutral` | "exception, not a green matrix: owner -- ..." |
| the same, by the watcher | #2622, 31 December, 23:39 UTC | 164291774956, `neutral` | the same |

An exception shows as `neutral` by design (3.6, the correction of 26 December).

**The third showing did not hold at first.** The run that showed it, 53026117961, was a dispatch of
`varka-matrix-check.yml` in the minute after 802g merged. Twenty minutes later the watcher of
`update_build_status.yml` turned the same head back to `failure` with the words from before 802g,
"its author is not a member of the repository", and gave four others of that batch the same on new
heads, #2618 to #2621. Its run, 53013038574, had started at 18:00 UTC, before the merge at 19:33,
and a job clones master once, at its start. The next run, 53055849295, has the fixed checker. After
it started, #2622 and #2619 went to `neutral` on heads that had read `failure`; no other run was
there to write it. So **a change to the checker reaches the check only with the watcher's next job,
up to about five hours and forty minutes after its merge,** or later if that job waits for a runner.
Until then a dispatch of `varka-matrix-check.yml` shows the new verdict, and the old watcher may
overwrite it. `m9/PLAN.md` 7 has this as a debt, with what closing it takes.

**What stays outside the done-when.**

- *The switch of section 8 is followed and not enforced.* Each of the 184 commits on master's
  first-parent line after 802c (`b2d852d682b`) up to `680609c30e3` has the `Varka-Matrix:` trailer
  that `dev/varka_merge_pr.py` writes, so no merge has gone around the script so far. But one still
  can: in `~/varka-ops`, `merge-verified.sh` calls `gh pr merge` with no word from the checker, and
  `matrix-vb.sh`, `fork-matrix-after-build.sh`, `fork-matrix-serial3.sh`, `rearm-all.sh` and others
  still reach it. Nor do all dispatches take `scope=auto`: the same drivers ask `matrix-scope.sh`.
  Both are a debt in `m9/PLAN.md` 7.
- *The check of a green matrix on an open pull request,* which section 8 asks the lead to read
  beside a refusal and a plan: check run 163658772994, `success`, on #2597 at 06:18 UTC on 31
  December, "Varka-Matrix: green full" with the link of run 52862093153, 75 minutes before the
  merge.
- *The cost prediction of section 5 holds.* "The house rules' checks pass their own cases" took 52 s
  on 802a's head, before either self-test (run 51866611509), 60 s on 802b's (51912914237) and 71 s
  on 802c's (51980706512): 19 s for both, one run each, with whatever else merged between them.
  Predicted: under 30 s. It is in the calibration table.
- *The `--dry-run` over the open pull requests of section 6 was not taken,* so prediction 1 of 6.1
  has no score. It was about the pull requests open when 802c merged.
- *Prediction 2 of 6.1 holds:* of the first ten merges after 802c whose diff needed a matrix, none
  names an exception. Later ones do: 32 of the 93 up to `680609c30e3`, 31 of them for a batch or a
  stack tested as one.
