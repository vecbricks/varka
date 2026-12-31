# Rules for agents using the operations scripts

These add to `sql/varka/AGENTS.md`. The tools are listed in `INDEX.md` and the flow is in
`README.md`. Branch names, titles and who merges: `sql/varka/.agents/pull-requests.md`.

## Rules the tools enforce, and why

- **CI is the gate, not the laptop** (the owner, 25 November and 17 December 2026): the Build and
  the option matrix verify a push. A push needs a clean worktree that holds the current
  `origin/master` and a recorded `/code-review high`. But for the runs of the next two bullets it
  needs no compile, lint, suite or `pre-pr-slot.sh` run on the laptop first: heavy JVMs queue there
  one at a time, while CI runs many jobs at once. Since nothing compiled the change, reread each
  changed file for syntax, imports and types before the push. A red run is a normal fix round.
- **Three regenerations a branch may owe,** each `dev/varka_regen_generated.sh --all`. They run on
  a runner: `gh workflow run varka-regenerate.yml -R <fork> --ref <branch>`, then
  `dev/varka_regen_apply.sh -R <fork> <run id>`. The runner reads the branch on the fork, so in
  case 1 push it first with `VARKA_PUSH_CHECK_SKIP=R3`. Only `width_audit.json` needs the laptop, on
  the CPU its `host.cpu` names. Each is committed under a subject that starts
  "Regenerate the generated files" (`review-covers.sh` passes over that subject alone; under any
  other the push asks for a new review):
  1. before the push, when the merge driver or the pre-push hook's rule R3 says one is owed;
  2. before the merge, when the branch changes what the emitter writes: `width_audit.json` is
     compared on the CPU its `host.cpu` names alone, so CI is green on a stale one. On another
     CPU, report it owed;
  3. after a red run that reports a generated file stale.
- **Two checks still run on the laptop before the push,** because no CI job runs them: for a change
  to the main Java of catalyst or `sql/core`, `dev/varka_errorprone.sh` (the lint job computes a
  flag for it and has no step that reads it), and for a change to what the emitter writes, the width
  audit at AVX2 (`sql/varka/.agents/checks.md`).
- **What else the laptop is for:** diagnosing a red run, and a fan-out task's oracle, which its
  builder runs whole there (`sql/varka/plans/m9/PLAN.md` 2.7). `pre-pr-slot.sh <worktree>`, the
  smoke test, and its `--full` gate are for when CI cannot run or the owner asks. Start either with
  `dev/varka_bg.sh` and poll it in short calls (`sql/varka/AGENTS.md`, "Processes"), from your own
  worktree.
- **Review once, then stamp.** `/code-review high` with the branch name, one triaged fix round,
  then `mark-reviewed.sh` on that round's head with its findings file. Never skip it for a small diff, nor review to
  zero findings.
- **Never `git push` by hand.** Use `open-pr.sh`, `push-ci.sh` or `push-no-ci.sh`; they refuse
  a dirty worktree, a head without the current `origin/master` and one no review covers, and push
  to the fork remote only.
- **A fan-out task ends at `READY`, and the lead opens it.** Its builder runs
  `python3 dev/varka_fanout.py ready`, reports and stops; it never pushes. The lead gates
  and reviews the branch and opens the pull request through the scripts above, as for every
  other pull request. A fix round's `findings.md` starts with the lead's own line, `pushed:
  <the head the lead pushed>` (`sql/varka/plans/m9/VARKA-658.md` 4.6).
- **Two full gates at a time.** `PRE_PR_SLOTS` is 2 and the width audit's probes get 2400 s
  (`PRE_PR_WIDTH_AUDIT_TIMEOUT`); do not raise either without a trial. `PRE_PR_EXCLUSIVE=1` runs
  a gate alone. A smoke test and a light full gate take no slot (`README.md`).
- **The full gate's scopes are mechanical.** Its sweep (the defaults, both `useAVX` levels, the
  options the diff names; none after a merge-only change) and its regen skip are in `README.md`;
  widen with `PRE_PR_SWEEP=all` or `PRE_PR_FULL=1`, never narrow or skip by hand. `PRE_PR_DRY=1`
  shows what either mode would do. `PRE_PR_TREE_EQUAL=<sha>` is only for a stacked branch whose
  rehearsed merge `<sha>` passed the full gate in this worktree.
- **Kill only recorded PIDs.** Never `pkill` or `killall`; `start-waiter.sh` keeps the pid.
- **Never print the environment** (`env`, `printenv`, `set`): it holds tokens.
- **Wait on outputs, not by fast polling.** A gate ends with `pre-pr: passed on <sha>` or
  `pre-pr: FAILED at <step>` in its log and a stamp; wait on the command's exit with
  `dev/varka_bg.sh wait NAME 100`, called again until it ends, not with a loop of quick checks.
- **Never edit a running script.** Bash reads it as it runs. Write a new file and swap it in
  with `mv`.
- **A killed waiter can leave its lock held for up to 40 s.** Its child `sleep` inherits the
  worktree's lock, so a requeue right after a kill exits 3; wait a minute and queue again.

## Opening or fixing a pull request

1. Commit, then `git fetch origin` and merge `origin/master`, with the regeneration
   the merge may owe; the worktree must be clean.
2. `/code-review high` on the branch, one fix round, committed.
3. `mark-reviewed.sh <worktree> high <findings-file>`.
4. New PR: `open-pr.sh` with an absolute body path whose body records the review; then
   `start-waiter.sh` with the Build's run id. Fix: `push-ci.sh <worktree> <branch> <pr>`.

## Traps

- **The wrong remote.** A push to `origin` reaches the shared repository. The scripts push to
  `VARKA_FORK_REMOTE` only.
- **A relative body path** broke once the script changed directory; `open-pr.sh` resolves it
  first, but pass an absolute path anyway.
- **zsh does not split an unquoted variable.** The agent shell is zsh: `for x in $list` runs
  once. Run multi-word loops under `bash -c` or in a script.
- **A stale review after a merge means a real commit followed it.** `review-covers.sh` reads
  first-parent commits only, so the commits a merge of master brings in do not void a review. A
  merge whose code you resolved by hand does.
- **Duplicate waiters.** Two gates for one worktree, or two matrix waiters for one PR, fight
  over the same files; the worktree lock and the pid file stop the second.
