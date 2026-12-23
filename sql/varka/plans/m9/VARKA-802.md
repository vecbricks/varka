# VARKA-802: Refuse a merge whose diff lacks its green matrix

## 1. Where this came from

Milestone 9's row 802, filed from `m8/PLAN.md` 14.5 item 7 by the owner's answer 2(a) of
21 December 2026 (14.7): "The merge checks the matrix its diff needs: row 802". The row's
admission figure is that of 283 `[VARKA-n]` pull requests merged from 1 December 2026, 108 have
a green option matrix on their final head. Its **Done when**: a test refuses a code merge with
no green matrix on its head, passes one naming an exception and logs it, and passes a plan-only
head with none.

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
| of those, the walk of 3.4 goes back across a master merge | 77 |
| of those, it stops at the head, on a commit that changes tested files | 43 |
| of those, it stops at the head, on a merge that differs in tested files | 4 |
| of those, the rest (no master merge before the walk ends) | 17 |

So 196 of 339 needed a matrix. For 77 of the 141 merge commits that needed one, a run on an
older head would still count under 3.4, and a check of the exact head alone would refuse them
unless a run was dispatched after the last master merge. The count does not say on which head
each run was, or whether it was green. The owner lets a clean master merge run the Build alone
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
- The Build. The script keeps `merge-verified.sh`'s `mergeStateStatus` rule (question 4).
- Who merges. The owner still merges code.
- Everything in `~/varka-ops`: the row's builder does not edit it (question 5).

### 3.3 Registered op counts

Does not apply: no emitter change. `emitted_bytes.json` and the shape hashes are not touched.

### 3.4 The mechanism

Two new files hold it: `dev/varka_merge_check.py` decides, `dev/varka_ops/merge-pr.sh` merges.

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
lookup.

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
| `cancelled` with a failed job | red |
| `cancelled` without one, `neutral`, `skipped`, `stale`, `action_required` | no evidence |

It passes when a green candidate exists and no red run was created after it. A **partly rerun**
run is judged by its latest attempt: the run's conclusion, the latest verdict job and its
record. `head` and the inputs cannot change between attempts. An API error or an unknown
shape exits 2: it never passes.

**A merge of master after the run.** The new head has no run. The check walks the first
parents from `H` while each step changes nothing a matrix tests:

- a merge commit whose second parent is on `origin/master`: the files where it differs from
  `git merge-tree --write-tree p1 p2` change nothing tested;
- any other commit with one parent: the files it changes change nothing tested;
- "change nothing tested": after dropping `sql/varka/plans/**` and the paths master's
  `sql/varka/.gitattributes` marks `merge=varka-generated` or `linguist-generated`, nothing is
  left, or `kind()` says `none` for the rest (prose, `docs/`, `dev/`). A hand-resolved conflict
  in any other file, `skips.tsv` included, stops the walk; so does an octopus merge.

This is `why_full` of `pre-pr.sh` with `kind()` in place of its file pattern, which also lets
through `sql/varka/matrix/*.tsv`; a matrix run depends on those.

The first commit on that walk with any run is judged by the table above. A pass is recorded as
`carried` with the old head. Master moving without a merge into the branch changes nothing: the
run tested `H`, as today.

**The exception.** One line of the description, outside code fences:

    Matrix-Exception: <id>
    Matrix-Exception: owner -- <the owner's words> (<day Month year>)

`<id>` names a row of `dev/varka_ops/merge-exceptions.tsv`, read from `origin/master`, so a
pull request cannot grant itself one. Columns: `id`, `row`, `granted`, `expires`, `pr` (a
number or `any`), `words`. An unknown, expired or other-PR id, a malformed line or two lines
refuse. It is read only when the runs do not pass; with a valid one the merge proceeds
whatever the runs say, and the record states what was seen (no run, a red run's URL, running).
The `owner` form is for a word given for one pull request. **Nothing authenticates either
form**: agents act with the owner's account. The control is that every use is on record.

**Red runs.** 14.5 item 7 gives the "count green" rules as the example: a matrix whose only
failures are named tests counts as green. The check does not read which tests failed. Such a
rule is a grant whose `words` name the tests; whoever merges checks the failed bins, and the
record says `saw red <url>`. A rule that ends "when #n merges" gets a date too, and its row is
deleted when the condition is met. The matrix rules I know of (12, 16, 18 and 19 December) each
end at a merge that master now holds (#2138, #2205, #2249, #2266, #2241, #2248), so I seed none
of them. The `torch.jit` rule of 22 December is about the Build, not the matrix.
`--allow-unstable` is recorded as `unstable: <check names>` at the end of the trailer.

First rows: `pre-record` (runs dispatched before 802a have no record; expires seven days
after 802b merges) and `both-green-keep-both` (18 December: two green matrices and a
hand-resolved conflict keeping both sides; master gets a full matrix after; a standing rule
gets a date that the owner renews).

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
    def tied_runs(api, pr: PullRequest, head: str) -> list[Run]
    def parse_exception(body: str, registry: list[Grant], pr: int, today: date) -> Grant | None
    def judge(need: str, runs: list[Run], grant: Grant | None) -> Verdict  # code, record

    dev/varka_merge_check.py PR [--repo DIR] | --selftest   # 0 pass, 1 refuse, 3 wait, 2 error
    dev/varka_ops/merge-pr.sh PR [--squash] [--allow-unstable] [--dry] | --selftest

`parse_exception` raises `ValueError` on a bad line. `merge-pr.sh` is `merge-verified.sh`
ported (state polling, `--match-head-commit`, the tree check) plus the check. It runs the
checker, the scope script and the registry as extracted from a fetched `origin/master` into a
temporary directory: a stale main checkout or the pull request's own copy decides nothing. The
head it merges is the one the checker printed.

### 3.5 Alternatives rejected

- **A required status check set by a workflow.** It would also guard the web button. It needs
  branch protection, a workflow reading two repositories' runs and a re-run on every
  description edit. Too much for one merger and one row (question 1).
- **The scope in the run's name.** A run name sees only inputs, not what `auto` resolved to.
- **Inferring the scope from the job list.** Bins of both stages have the same names.
- **Fixing `matrix-scope.sh` and `merge-verified.sh` in place.** Outside the repository there
  is no test in CI, so **Done when** could not be met.
- **No carry, an exception per master merge.** Up to 77 of 141 merge commits that needed a
  matrix could call for one, and a line typed that often stops meaning anything.

## 4. Files

| file | what | part |
|---|---|---|
| `.github/workflows/varka-option-matrix.yml` | the `record` output and notice | 802a |
| `dev/varka_bin_units_test.py` | the record's four fields; the verdict prints it | 802a |
| `dev/varka_merge_check.py` (new) | the decision and its self-test | 802b |
| `dev/varka_ops/merge-pr.sh` (new) | the merge and its self-test | 802b |
| `dev/varka_ops/merge-exceptions.tsv` (new) | the registry, with a licence header | 802b |
| `.github/workflows/build_and_test.yml` | both self-tests in "The house rules' checks" | 802b |
| `sql/varka/.agents/pull-requests.md` | "Who merges": only this script; the line forms | 802b |
| `sql/varka/.agents/tools.md`, `dev/varka_ops/INDEX.md`, `README.md` | the entries | 802b |

## 5. Tests, and what each is for

**802a**, in `dev/varka_bin_units_test.py`, running the workflow's step text as its
`Verdict` class does:

- The plan step's `scope` for: full; changed with bins; changed with none, which must say
  `full`; none; `configs` given, which must say `named`.
- A green verdict prints the record; a red one does not.
- **Planted:** drop the `changed with no bins` branch; the second case must fail.

**802b**, `dev/varka_merge_check.py --selftest`, on fixture API responses and a scratch
repository:

- **Done when 1:** a code diff with no run refuses. Also: a red run, a `changed` record for a
  `full` need, `configs=named`, `matrix=core`, no record, a neutral run, a cancelled run, a
  title whose sha is a prefix, a fork run of another head.
- **Done when 2:** the same code diff naming a registry id passes, and its record line holds
  the id and the state seen. The `owner` form too. Expired, unknown and doubled lines refuse.
- **Done when 3:** a plan-only diff passes with `need == none`, and the fake API was not
  called.
- Passing: a fork run, a vecbricks run (other `head_sha`), a rerun green on attempt 2, a
  cancelled run beside a green one. Waiting: a run in progress beside a green one. Red after
  green refuses. An API error exits 2.
- Carry: clean master merge; merge with only a generated file resolved; merge with a code
  file edited (refuses); a plan-only commit after the run; a code commit after it (refuses).

`dev/varka_ops/merge-pr.sh --selftest`: a stub `gh` on `PATH` logs its calls. On a refuse,
wait or error from the checker, no `pr merge` call. On a pass, one call with
`--match-head-commit` and the trailer, then one comment.

**Planted failures**, run once each and quoted in the pull request: make `judge` accept a
`cancelled` run; make it ignore the record; make `merge-pr.sh` ignore the checker's exit code.
Each self-test must fail.

**If it is undone later.** The self-test fails on a `gh pr merge` or a merge API call in any
tracked file under `dev/` or `.github/` other than `merge-pr.sh`, and on "Who merges" no
longer naming the script. `dev/varka_bin_units_test.py` asserts that `build_and_test.yml` still
runs both self-tests. Neither sees a merge by the web button or by a script outside the
repository; the missing trailer on master shows it (question 1).

**Added CI time.** Both self-tests use fixtures, a scratch repository and a stub; my estimate
is under 30 s together in "The house rules' checks". No run measured it.

## 6. The measurement

Does not apply: no kernel or benchmark change. After 802b, run `merge-pr.sh --dry` on every
open pull request and record what each would get.

### 6.1 Predictions, registered before the run

1. Of the open pull requests needing a matrix, none passes on a run dispatched before 802a;
   each passes after one dispatch or names `pre-record`.
2. Over the first ten code merges after 802b, at most one uses an exception.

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

Open questions, each with a recommendation:

1. **Does the owner merge by the web button?** A script cannot stop it. Recommend: ask the
   owner to merge with `merge-pr.sh`; if a merge lands without the trailer, file a row for a
   master audit or a required status check.
2. **Carry automatically, or by a named exception?** Recommend automatic (3.4): it is the
   owner's standing rule, written here for the first time, and the owner should confirm the
   allowed paths.
3. **Is the free `owner -- words` form allowed, or registry ids only?** Recommend allowing it:
   a word for one pull request should not cost another pull request.
4. **Should `none` also require a green Build on the head?** `merge-when-green.sh` does;
   `merge-verified.sh` relies on the merge state. Recommend not in this row; file it if wanted.
5. **Who moves the outside scripts?** Recommend the lead, after 802b: point the four direct
   mergers and the eleven callers of `merge-verified*.sh` that are still used at `merge-pr.sh`,
   delete the rest, and dispatch with `scope=auto` in place of `matrix-scope.sh`. The row is
   not in use until then.

**Not checked on GitHub (no network):** that the verdict's notice is returned by
`check-runs/<job id>/annotations`; the `head_sha` and `created` filters and their result cap;
a vecbricks run's `head_sha`, `head_branch` and `display_title` (taken from the workflow and
the owner's scripts); that a failed-jobs rerun keeps the build job's outputs; that `--body`
leaves the merge subject alone; the states of open pull requests; the row's 283 and 108.

## 8. Sequencing

Two parts, one pull request each, 802a then 802b. Each merges alone and leaves master working.

- **802a, the run says what it ran.** The workflow and its test, about 100 counted lines.
  **Title:** `[VARKA-802] The option matrix records the scope it ran`.
  **Branch:** `varka-802a-record`, from master.
- **802b, the merge asks.** The rest of section 4, about 700 counted lines, half of them tests.
  **Title:** `[VARKA-802] The merge refuses a diff without its green matrix`.
  **Branch:** `varka-802b-merge`, from master after 802a merged.

The commands that prove them: the first two for 802a, with its full matrix; all, with
`merge-pr.sh --dry`, for 802b.

    python3 dev/varka_bin_units_test.py --selftest
    python3 dev/varka_matrix_scope.py --selftest
    python3 dev/varka_merge_check.py --selftest
    dev/varka_ops/merge-pr.sh --selftest
    python3 dev/varka_tools_lint.py
    python3 dev/varka_msg_check.py size

- **802a** changes the workflow, so `kind()` says `full`. `matrix-vb.sh` refuses it, since
  vecbricks runs master's workflow: dispatch it on the fork.
- **802b** touches `dev/`, `.github/workflows/build_and_test.yml` and documents only, so it needs
  no matrix. It is merged by the old script, being the change that adds the new one. The name
  must not start with `dev/varka_matrix`, which `FULL` matches.

**Beside other rows.** 802a shares no file I found with rows 642, 646, 653, 803, 804 or 807;
only the workflow's line numbers in others' plans may shift. 802b shares `build_and_test.yml`
with 646 and 653, `sql/varka/.agents/tools.md` with 646 and 803, and `dev/varka_ops/INDEX.md`
with 653. Each edit is a few separate lines, so 802b can run beside them and take the second
merge. The plans of 642, 804 and 807 name none of 802b's files (803, 804 and 807 read from
their local branches).

**Row 805.** Its check (a) is this row; 805 only cites the self-test. Left to 805: checks (b)
to (f) and the review stamp's findings file. Its (d) also covers this registry: 802b ships the
`row` and `expires` columns and refuses an expired entry at merge time; the lint that fails on
the date is 805's. A merge round's report (805(b)) may call `varka_merge_check.py`.

## 9. Outcome
