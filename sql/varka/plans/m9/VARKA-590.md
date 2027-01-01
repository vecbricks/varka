# VARKA-590: a pull request's Build tests its head merged with Varka's master

*Moved to milestone 9 on 23 November 2026 with row 590 (`m10/SCOPE.md` item 138). A bare
`PLAN.md`, `results/` path or other `VARKA-<n>.md` below names milestone 8's, in `m8/`,
unless that plan moved too (`m10/SCOPE.md` item 138).*

*25 November 2026: milestone 9's task plan takes the row (`m9/PLAN.md` 3).*

*25 November 2026: milestone 9's task plan takes the row (`m9/PLAN.md` 3).*

## 1. Where this came from

Row 590 of `PLAN.md`, added on 9 November 2026 on the owner's word, from the Builds of that day.
`.github/actions/checkout-and-sync` checks out the triggering commit with no merge. It stopped
merging onto apache/spark's master, which had failed every branch whenever upstream edited a
file Varka rewrote. So a branch is tested without the fixes master gained after it forked. On 9
November #1413's Build hung 2.5 hours, and #1418's and #1426's failed, in `VarkaWidthAuditSuite`'s
forced-width census. That was the hang #1416 had fixed on master that morning, and each branch
needed a merge of master and a re-push. And two pull requests green alone can break master
together (#1392 and #1393, 8 November).

## 2. The admission check, done

* **The problem holds on master.** The action's step "Checkout this repository's commit" checks
  out `github.sha` for every repository but apache/spark, and nothing after it merges.
  `.github/workflows/build_and_test.yml` calls the action in 18 jobs: the precondition job, and
  17 that pass `ref: needs.precondition.outputs.head_sha`, an input the action ignores outside
  apache/spark.
  No Varka workflow merges master into a branch.
* **The base the change is measured against is computed once per job, from HEAD.** The action's
  step "Find the base the branch's change is measured against" fetches vecbricks/varka's master
  and sets `VARKA_DIFF_BASE` to its merge base with HEAD, and `VARKA_DIFF_HEAD` to HEAD. Change
  detection (`dev/is-changed.py`, `dev/run-tests.py`, the "Check changes" job), the size cap
  (`dev/varka_msg_check.py size --base`), the emitted-bytes check (`git diff "$base" HEAD`), the
  scoped-test listing (`dev/varka_new_tests.py`) and the commit-message range
  (`git merge-base HEAD refs/varka/master`) all read HEAD or these two variables;
  `dev/varka_new_tests.py`'s base, listing and `fails-on-base` overlay diff against HEAD itself.
* **A merge would rarely conflict.** The last 60 merged pull requests' heads, each merged with
  master as it stood just before its merge (`results/VARKA-590-merges.txt`): 13 already contained
  master, and 47 lacked 1 to 26 of its commits. All 47 merge without a conflict, with the
  varka-generated merge driver configured. That is an undercount for earlier pushes, since the
  heads that merged often had master merged in by hand.
* **What the check would have rejected.** Merging in each job against master's head at that moment.
  Master moves while branches build (the 47 heads above lacked up to 26 commits), so two jobs of
  one run could test two different trees.

## 3. The design

### 3.1 One master commit per run, merged in every job

The precondition job's call of the action fetches vecbricks/varka's master once and outputs its
commit as `varka_master`. It does not merge: its checkout stays the pushed commit, so its
`head_sha` output, which the "Admit a full-matrix run" job checks out with `actions/checkout`,
names a commit GitHub has. The action takes a new input, `master`, which the 17 other jobs pass
as `needs.precondition.outputs.varka_master`. Every one of those jobs then:

1. checks out `github.sha` as today;
2. installs the varka-generated merge driver (`dev/varka_precommit.sh --install-merge-driver`,
   a narrower form of `--install-hook` that installs no hook);
3. unless `master` is already an ancestor of the head, or the branch is `master`, merges it with
   `git merge --no-ff --no-edit`, with the author, committer and date fixed to the head's. The
   merge commit is then the same commit in every job of the run;
4. on a conflict, runs `git merge --abort`, keeps the head, and prints
   `::warning title=Not merged with master::<files>; this Build tests the head alone`. Every job
   meets the same conflict, so the run tests one tree either way;
5. after a clean merge, runs `dev/varka_generated_merge.py --owed`. The driver leaves some
   generated files owed (`option_arms`, the docs counts) until `dev/varka_regen_generated.sh`
   runs, which needs sbt that most jobs never start, and the Build's staleness checks would then
   fail a tree the branch never committed. So a merge that owes anything is undone with
   `git reset --hard` to the head, and the job falls back with the same warning, naming the owed
   files. The owed list is the same in every job, so this too gives one tree per run.

`head_sha` stays the checked-out commit before any merge, as today. A new output, `tree_sha`,
is the merge's commit or the head, and `merged` says which (`true` or `false`). The run's summary
says which tree was built.

### 3.2 The pull request's own change is measured as before

In "Find the base", `VARKA_DIFF_HEAD` becomes the branch's head (`github.sha`) and `VARKA_DIFF_BASE`
its merge base with the pinned master. These are the values they have today, so change detection and
every reader of the two variables see the same diff. The readers that diff against HEAD directly are
pointed at `VARKA_DIFF_HEAD`: the size cap (`size --head "$VARKA_DIFF_HEAD"`, with `size_findings`
reading the branch name from the environment for any head, so a sync branch is still recognised),
the emitted-bytes check, the commit-message range, `dev/varka_new_tests.py`, which lists and reruns
the branch's new tests and would otherwise count master's as the branch's,
`dev/varka_matrix_pick.py` (its `git diff -U0 <base> HEAD`, which picks the matrix configuration
through `dev/varka_matrix_ci.sh`), the "Config binding policy exceptions check" (`git diff
"$APACHE_SPARK_REF" HEAD`, which would fail every merged branch on an entry a master commit added),
and change detection's fallback for unset variables (`git diff --name-only "$APACHE_SPARK_REF"
HEAD`). A grep of `.github/workflows` and `dev/varka_*` for HEAD-relative diffs found no other
reader that CI runs on the checkout. The `range` check already skips merge commits (`--no-merges`),
so the synthetic merge is never checked as a commit of the branch.

Alternatives considered:

* **A base of the pinned master and a head of the merge**, so that HEAD-relative readers need no
  edit. Rejected: where master and the branch touch the same lines, the diff is the merge's, not
  the pull request's, and a sync branch's own-commit count would include master's merge.
* **GitHub's `refs/pull/N/merge`.** Rejected: the Build runs on a push to the fork, where no pull
  request ref exists, and that ref merges into the pull request's base at GitHub's moment, not
  the run's.
* **Merging only in the Varka-scoped jobs.** Rejected: the size, lint and Spark jobs would then
  build another tree than the tests.

### 3.3 What is deliberately unchanged

apache/spark's path. The option matrix's checkout (`varka-option-matrix.yml`): it reuses the
Build's test classes, which are now the merged tree's, but its scripts come from the head. That
is the risk in 7.2, and it is worth a row of its own if it bites. `maven_test.yml` and
`python_hosted_runner_test.yml`, which call the action on their own triggers and pass no
`master`. With no `master` given, the action does what it does today.

## 4. Files

| file | what |
|---|---|
| `.github/actions/checkout-and-sync/action.yml` | `master` input, merge, fallback, outputs |
| `.github/workflows/build_and_test.yml` | `varka_master`, 17 call sites, 5 HEAD readers |
| `dev/varka_precommit.sh` | `--install-merge-driver` |
| `dev/varka_msg_check.py` | the branch name for `size --head` |
| `dev/varka_new_tests.py`, `dev/varka_matrix_pick.py` | the head from `VARKA_DIFF_HEAD` |
| `dev/varka_ci_merge_test.sh` | the local test of 5 |
| `.github/workflows/README.md` | what the action checks out |

## 5. Tests, and what each is for

* `dev/varka_ci_merge_test.sh`: it runs the action's merge script (moved into
  `dev/varka_ci_checkout.sh` so a shell can run it) in a scratch clone over five branches. A branch
  that lacks a master commit is merged, and the merge's commit is identical on two runs. A branch
  that contains master is left alone. A branch that conflicts falls back with the warning line.
  A branch that changes `sql/varka/types.tsv` beside master's change merges through the driver.
  A branch that adds `coverage.json` rows beside master's, so the merge owes a regeneration,
  falls back with the owed files named. These catch a non-deterministic merge, which would split
  one run over two trees, a missing driver, which would turn every generated-file edit into a
  fallback, and a merged tree that the staleness checks would fail.
* `python3 dev/varka_msg_check.py --selftest`, with a case for `size --head <sha>` on a sync
  branch.
* `actionlint` over the two workflow files.

## 6. The measurement

### 6.1 Predictions, registered before the run

1. A replay of #1413's case: a scratch branch cut from `d1e1a2c48f0^1`, the commit before #1416's
   fix, with a one-line comment in a catalyst Varka file. Its Build merges master, says
   `merged=true` in its summary, and passes `VarkaWidthAuditSuite`. On the head alone, the suite
   hung, as #1413's did.
2. The same run's size cap and "Check changes" read the branch's one-line change: one changed
   line and the catalyst modules, not master's commits since `d1e1a2c48f0^1`.
3. The merge adds under 30 s to a job: one fetch of master, which the action already makes,
   and one merge of a few commits.

## 7. Risks

1. **A conflict on every push of a long branch.** Its Builds fall back to the head with the
   warning, which is today's behaviour plus a notice. The notice is the cue to merge master by
   hand.
2. **The option matrix after a merged Build** runs the merged tree's classes with the head's
   `skips.tsv` and scripts. A master change to `skips.tsv` that its own classes need would then be
   missing. Step 4's dispatch shows whether this happens on a real branch.
3. **The `tree_sha` output names a commit that exists only on runners.** Nothing checks it out:
   the jobs check out `github.sha` and merge themselves, and `head_sha`, which the admission job
   checks out, stays the pushed commit. `update_build_status` matches runs by the run's
   `head_sha`, which is the pushed commit too.
4. **A merge that owes a regeneration falls back**, so a branch beside a master change to the
   same generated rows tests its head alone until master is merged by hand, as on a conflict.

## 8. Sequencing

One pull request, about 250 counted lines.

1. The merge script, `--install-merge-driver` and the local test. Done when
   `dev/varka_ci_merge_test.sh` passes its five branches.
2. The action and the workflow: the input, the outputs, 17 call sites and the five HEAD readers.
   Done when `actionlint` passes and `python3 dev/varka_msg_check.py --selftest` passes.
3. On the owner's word, the pull request's own Build, then the scratch branch of prediction 1
   pushed to the fork. Done when the scratch Build passes on the merged tree, with predictions 1
   and 2 scored from its logs.
4. On the owner's word, one option-matrix dispatch on the scratch branch. Done when it is green or
   7.2 is written up as a row.

## 9. Questions for the owner

1. **Merge in every job or build once?** Recommended: merge in every job, from one pinned master
   commit. It keeps each job's checkout self-contained, as today, and costs seconds. Building
   the merge once and handing it on would need an artifact that each of 17 jobs downloads.
   This is a cost call only the owner can weigh against the fork's slots and minutes. The plan is
   built on merging in every job.
2. **A conflict: fall back or fail?** Recommended: fall back with the warning, as the row's
   done-when says. Failing would block a branch for a reason its own change may not cause. This
   is listed because failing is the stricter reading of "test the merge".
3. **What may the option matrix reuse from a merged Build?** Added on 26 December 2026.
   Answered on 27 December 2026: nothing (11).

## 10. Done when

A pull request's Build checks out the merge of its head into Varka's current master, never
apache/spark's. It falls back to the head with a visible notice when the merge conflicts. Its
change detection and size check still measure the pull request's own change. A branch that
predates a master fix passes on the merged tree.

## 11. Step 1 as built, and the question before step 2

*26 December 2026.* Step 1 is built on `varka-590-merged-build`:
`dev/varka_ci_checkout.sh`, `dev/varka_precommit.sh --install-merge-driver` and
`dev/varka_ci_merge_test.sh`. No workflow calls them, so no Build changes yet.

One thing differs from 3.1. Rows added since this plan leave a debt that `--owed` does not list:
the census is rendered from its inputs (`dev/varka_census.py`), and the driver notes it on no
list. So the script also runs `dev/varka_census.py --check` and
`dev/varka_generated_merge.py --check` on the merged tree, and keeps the head when either fails.

**The question, answered on 27 December 2026: the matrix reuses nothing from a merged
Build** (the owner). Row 802, built after this plan, makes the option matrix's record
(`head=<commit>`) the evidence a merge is judged on (`dev/varka_merge_check.py`), and on a fork
`dev/varka_matrix_reuse.py` takes the Build's test classes and reach record by the commit's id.
A merged Build's are not that commit's, while the matrix lists its suites, reads `skips.tsv` and
records `head=` from the head. So the Build marks which tree it ran, the script answers
`missing=merged`, and the matrix compiles the head: the record stays exact. A Build whose head
already contained the pinned master is not merged and stays reusable, which is what keeps the
price small: a fork matrix of a branch behind master compiles for itself, about 12 minutes, and
runs without the reach record, about 136 bin-minutes (both from the script's header). 47 of the
60 heads of 2 were behind master.

Rejected:

* **The record names both commits** (`master=`): keeps reuse, but the matrix would have to run the
  merged tree's scripts, and `dev/varka_merge_check.py`'s record would change.
* **The classes and scoped jobs build the head alone**: the Build's Varka suites would not test
  the merge, which is the row's point.
* **Accept 7.2**: a reused run could be green where the head alone is red.

**Prediction 1 cannot run as 6.1 writes it.** A push Build runs the workflow and the action of
the pushed commit, so a branch cut at `d1e1a2c48f0^1` has no merge step, and copying this row's
files onto it makes them differ from master's on both sides of the merge. The same holds for any
branch forked before the workflow step merges: it is tested merged only after it takes master
once. Step 3's replay must instead be a branch cut from a commit that has the step, taken after
master gains a later fix.


## 12. Step 2 as built

*27 December 2026*, on `varka-590-step2`. Where it differs from 3 to 8:

* **The precondition job merges too.** Its `head_sha` output is read before the merge, so the
  reason in 3.1 for leaving it on the head does not hold, and it decides once for the run: it
  outputs `varka_master` and `tree_sha`, and every other job gets both. A job given `tree_sha`
  must end on that commit or fail. Where the precondition job fell back to the head, the others
  merge nothing; where it merged, they merge without repeating the checks of the generated files.
  So a job can neither test another tree than the rest, nor turn a fetch, a merge or a driver
  that failed into a green run.
* **Only a stale merged tree falls back.** `--check` of the census and of the merge driver exit
  3 for files a regeneration would fix. Any other failure, such as a census row that names a class
  the branch renamed, or a file that cannot be read, keeps the merge and makes the Build run the
  docs job, which fails on it: falling back would end green and turn master red.
* **The counts.** `build_and_test.yml` called the action in 18 jobs, as 2 says. Three more jobs
  check the repository out with no action, so they would have tested the head: `java25`, `ui` and
  `varka-docs`. All three now call it, 21 calls in all. `admit` stays on its sparse checkout of
  one script, which builds nothing. `dev/varka_action_check.py`, a step of the lint job since
  that job runs on every change, fails when a call lacks the pin and the tree, or a job other than
  `admit` checks out without the action.
* **The mark** is the name of an artifact the precondition job uploads before any job builds,
  `varka-build-tree-head` or `varka-build-tree-merged`; `dev/varka_matrix_reuse.py` reuses only
  from the first alone. No mark, an expired one or both reuse nothing.
* **The readers of 3.2** have grown (row 805's flips) and are listed below. A reader that compares
  two commits takes `VARKA_DIFF_BASE` and `VARKA_DIFF_HEAD`, which are what they were. A reader
  that compares the working tree with a base takes `VARKA_TREE_BASE`: the pinned master when it
  is merged in, `VARKA_DIFF_BASE` otherwise. With the branch's merge base it would take master's
  files since the fork for the branch's own.
* **`dev/varka_matrix_pick.py` is unchanged**: no workflow runs `dev/varka_matrix_ci.sh`. The
  matrix's own choice of configurations is made in its workflow, on the head.

| reader | what it sees |
|---|---|
| "Check changes", `dev/is-changed.py`, `dev/run-tests.py`, cache-save, the `docs` job | `VARKA_DIFF_BASE` and `_HEAD`: the branch's change. Their `HEAD` fallback runs only with no shared history, which is never merged |
| size cap, `flips`, binding policy exceptions, emitted-bytes verdict, commit range | `VARKA_DIFF_HEAD` in place of `HEAD`; the size cap still knows a sync branch by its name |
| `dev/varka_new_tests.py` list, rerun, fails-on-base | the head; the base overlay is built on the head, not on the merge |
| plan lint `--dated`, Error Prone's pending list, `varka_fanout.py check` | `VARKA_TREE_BASE`; Error Prone's `--master` is the pinned one |
| plan lint's `--master`, and Error Prone's on an unmerged run | master's tip when the step runs, as before: a rerun hours later judges against a later master |
| `dev/varka_matrix.sh` (the harness store's stamp) | the merge commit, the same in each of a job's JVMs; no matrix reuses it |
| `dev/varka_errorprone.sh`, `varka_fanout.py`, `varka_plan_lint.py` run with no base, `dev/varka_ops/`, `dev/varka_precommit.sh` | local use only |
| option matrix (`github.sha`, `inputs.sha`), `varka_matrix_reuse.py` | the head, the commit the Build ran for |
| `update_build_status`, `varka-pr-update`, `dev/varka_merge_check.py` | the run's `head_sha`, the pushed commit |
| `report-scheduled-failure`, the benchmark, mutation, tier-split, demo, silent give-ups and surface workflows | their own checkouts, not this Build's |

One gap is left. `dev/varka_new_tests.py` lists the new tests from the head and runs them on the
merged build, so a test added to a suite that master renamed or moved since the fork is left out of
the five-times rerun. The Build's own suite jobs still run it once.

**What each run does.** A push of a branch, on the fork or on `vecbricks/varka`, merges
`vecbricks/varka`'s master, as does any other run of the Build on a branch but `master`. A push to
`master`, a scheduled run of `master`, the
fork's `varka-master.yml` and a dispatch of `master` merge nothing and pin nothing; their mark
says `head`. apache/spark, `maven_test.yml` and `python_hosted_runner_test.yml` pass no `master`
and behave as before. A rerun of failed jobs keeps the precondition job's pin, so it tests the
tree of the first attempt though master has moved; a rerun of all jobs pins anew, and may leave
both marks, which reuses nothing.

**A branch older than this step** runs its own workflow and action, so its Build tests the head,
and its matrix runs its own scripts at the same commit: there is no skew between them. It is
tested merged after it takes master once.

**What only a Build can show:** that the containers and the arm runner make the same merge
commit; that a matrix finds the mark; and that a head's workflow works with the local actions and
`dev/` scripts of the merged tree (a change of their contract on master fails a branch until it
takes master).

## 13. Steps 3 and 4, closed by runs that had already happened

*31 December 2026.* No branch was pushed and no matrix dispatched for these steps: by then 48 Builds
of the fork carried the mark of a merged tree, and two of them are the replay. The lines quoted from
the logs are in `results/VARKA-590-merged-builds.txt`. These runs were found after the fact, not
predicted, so the scores below say where they differ from 6.1.

**Step 3, the replay.** `98254895878` is the master fix: three Error Prone warnings had turned
master's lint job red from `aad693cbec7` on. `varka-95b-checked-mul-r` had last taken master at that
commit, by a merge that morning, and never took the fix. Its Build before the fix, 52935868492,
failed on the three warnings; its Build after it, 52979899792, merged `7c377a3b7fd`, which holds the
fix, and passed. The head alone was never built. That it would fail is inferred: it holds the same
`VarkaOperandRange.java` as master's two red Builds.

| prediction | score |
|---|---|
| 1. A branch cut before the fix passes on the merged tree | **Held**, in the form 11 gave it. The case of #1413 was not replayed, and the fix is of a lint failure, not of a hung suite. `VarkaWidthAuditSuite` ran in the same Build and passed |
| 2. Size and "Check changes" read the branch's change alone | **Held** in substance; the one-line change was not replayed. Build 52979899792 counted the branch's 644 lines and ran its modules, catalyst and sql, where master's own delta is 2129. For the scope, Build 52968419760 tells more: a branch of two plan files stayed at `docs` though master's delta changed main Java |
| 3. Under 30 s added to a job | **Held.** 0.15 to 2.51 s over 18 jobs |

**Step 4, the matrix.** Matrices 52602210361, 52818151030 and 52997454537 each ran in full on a head
whose Build was merged, and were green. Each found the Build's mark, reused nothing, compiled the
head and recorded `head=` as the pushed commit. Two of the three Builds were red themselves, for
lint and in one also a Spark sql job; the mark is written before any of that runs. They are not runs
of the replay's branch. That no longer matters: since the answer in 11 the matrix never runs a
merged tree's classes, so the risk of 7.2 cannot arise, and what was left to show is that a matrix
finds the mark.

**The list of 12, "what only a Build can show".** The containers and the arm runner made the same
merge commit (52979899792: 18 jobs, one tree). A matrix finds the mark. A head's workflow worked
with the merged tree's `dev/` scripts, where master had changed `dev/sparktestsupport/modules.py`
since the fork; a master change that breaks that contract has not been met yet. The local actions
under `.github/actions` were the same on both sides, so that half is not shown.

**Section 10, clause by clause.**

| clause | run |
|---|---|
| The Build checks out the merge with Varka's master | 52979899792 |
| It falls back to the head with a visible notice on a conflict | 52613850630, green; 52741423623. For stale generated files, 52682970823 |
| Change detection and size measure the branch's own change | 52979899792, 52968419760 |
| A branch that predates a master fix passes on the merged tree | 52979899792 |
