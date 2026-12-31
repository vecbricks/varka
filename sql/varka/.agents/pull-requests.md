# Branches and pull requests of Varka

Varka's pull requests do not follow Spark's flow (a JIRA ticket, a `[SPARK-xxxx]` title, a pull
request against `apache/spark`). The rules below replace it. Each rule is stated here and nowhere
else; other documents point to this file.

## The remotes

- `origin` is `vecbricks/varka`, the base: every pull request opens against its `master`. Never
  push a branch to it; the pre-push hook (`dev/varka_prepush.sh`) refuses one.
- `fork` is the GitHub repository that takes the branches, and where a pull request's Build
  runs. The scripts in `dev/varka_ops/` read its `<owner>/<repo>` from this remote's URL, or
  from `VARKA_FORK`; `VARKA_FORK_REMOTE` gives the remote another name. `dev/varka_ci_times.py`
  and `dev/varka_matrix_run.py` take `--repo` instead, and default to the owner's fork.
- `upstream` is `apache/spark`. Only a sync pull request reads it
  (`sql/varka/skills/working-in-this-repo.md`, "Upstream enters only through a sync pull
  request").

Uncommitted changes in a worktree are committed or saved as a diff, never stashed: the rule and
its reason are the bullet "Never `git stash`" of `sql/varka/AGENTS.md`, under "Processes".

## The branch

One branch for each pull request, each in a worktree of its own, cut from `origin/master`.

| Branch | For |
|---|---|
| `varka-<n>` | row `<n>`, in the worktree `../varka-<n>`: what `dev/varka_task_new.sh` makes |
| `varka-<part>-<topic>` | a part of a row's plan, as its sheet names it: `varka-357a1-calls` |
| `varka-<n>-<topic>` | row `<n>`, made by hand (below), such as `varka-689-plan` |
| `varka-<topic>` | a change that belongs to no row |
| `varka-sync-apache-<mmdd>` | a sync of Apache Spark's master; the size check reads the prefix |

A part of a row's plan takes the branch its sheet names ("**Branch:**"), and
`dev/varka_task_new.sh <n> --part <part-id>` makes it and its worktree. A branch is made by hand
when the change is no part of a plan: the row's second pull request, or a plan-only change.

From the main checkout, with the script's own two steps:

    git fetch origin master
    git worktree add -b varka-<n>-<topic> ../varka-<n>-<topic> origin/master

`dev/varka_worktree.sh list` shows the worktrees, and `gc` removes the merged ones.

## The title

    [VARKA-<n>] <what the change achieves>         a row's pull request
    [VARKA-<n>] Plan: <what the plan decides>      a row's pull request that changes only plans
    [VARKA-<a>][VARKA-<b>] <what it achieves>      one change for two rows
    [VARKA] <what the change achieves>             a change that belongs to no row
    [VARKA] Plan: <what the plan decides>          a plan-only change that belongs to no row

- At most 80 characters, and no "Step N" or "Task N": the title names the goal.
  `dev/varka_msg_check.py pr --title ... --body-file ...` checks both, and `open-pr.sh` runs it.
- `Plan:` is not decoration. The merge gives the commit on master the pull request's title, and
  `dev/varka_plan_lint.py` reads a `[VARKA-<n>]` subject that does not start with `Plan` as work
  on row `<n>`: the row must then open with its state in bold.
- The size cap of `sql/varka/AGENTS.md` ("A pull request stays under 1000 changed lines") is for
  code. A plan-only pull request may pass it by the owner's rule, but the tool has no exemption:
  `dev/varka_msg_check.py size` counts plan files, so its count still fails. The pre-push hook
  runs that count in its rule `R4`, and `VARKA_PUSH_CHECK_SKIP=R4` passes over it for such a push.

The body's rules are in the header of `dev/varka_msg_check.py`.

## A flipped emit option default names its runs

A pull request that changes the default of an option of `VarkaEmitOption.TABLE` (its text or the
`VarkaEmitBudget` value it names), or adds a `Flag` that is on, holds four lines in its
description for each such option, one for each of `avx2`, `avx512`, `w128` and `arm`:

    Default run: <option> <isa> sql/<module>/benchmarks/<name>-results.txt
    Default run: <option> <isa> unchanged: <reason>

At least one line names a results file the pull request itself adds or changes, so take the runs
on a runner before the flip merges (`sql/varka/skills/benchmarking.md`). The header of
`dev/varka_msg_check.py` says what a named file must hold and how its class is read. `open-pr.sh`
refuses a description without the lines, and CI's `lint` job checks them; editing the description
starts no run, so rerun that job.

## The gate, the review and the push

Read `dev/varka_ops/AGENTS.md`: it holds the rule of what a push needs (a recorded high
review; CI's Build and the option matrix are the gate, and `dev/varka_ops/pre-pr.sh` is a local
check for when CI cannot run or the owner asks), and the steps that open or fix a pull request.

## Who merges

- **The owner merges a pull request that changes code.**
- **The lead agent**, the one that hands out the tasks and reports to the owner, merges a
  plan-only or a results-only pull request once its checks are green.
- **A builder agent**, one that was given a single task, commits on its branch and reports. It
  does not push, open a pull request or merge unless its task says so.

Before any merge, read `.agents/master-green.md`. An agent merges by this script alone, never by
GitHub's button, `gh` or the API.

`dev/varka_merge_pr.py <n>` merges with the pull request's title and description as the commit
message. It shows the message, the checks and the verdict of `dev/varka_merge_check.py` on the
option matrix, and asks before it merges; `--dry-run` only shows them. It does not know whose
merge it is. It refuses a diff without its green matrix, whether the runs are missing, red,
narrower than the diff needs or still going. `--allow-red` passes over a failed Build, whose job
names are then recorded. What let the diff in is the last trailer of the commit (`Varka-Matrix:`),
a line of `$VARKA_OPS_HOME/logs/merge-matrix.log` and a comment on the pull request.

Pull requests that each need a full matrix can share one: `dev/varka_batch.py build <n> <n>`
makes their test branch, and its green matrix passes each of them. Merge them one after the
other, in that order, with nothing between them: code that lands in between, or a new push to one
of them, ends the batch, and the check then says why. `dev/varka_batch.py compare <branch>` after
the last merge says whether master is what was tested.

A diff that may merge without its matrix says so on one line of the description, outside code
fences, in one of two forms:

    Matrix-Exception: <id>
    Matrix-Exception: owner -- <the owner's words> (<day Month year>)

`<id>` names a line of `dev/varka_ops/merge-exceptions.tsv` on master, so a pull request cannot
grant itself one. The second form is for a word the owner gave for this pull request.

## A small error found after the pull request opens

Fix it and push, in the same session: a wrong count, a stale word, a missed line. A push costs
little (`push-ci.sh <worktree> <branch> <pr>`, `dev/varka_ops/AGENTS.md`), and an error left for
later reaches master. On 28 November 2026 the builder of part 357a1 left a wrong size in
its plan to save a push.
