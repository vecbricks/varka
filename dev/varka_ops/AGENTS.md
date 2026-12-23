# Rules for agents using the operations scripts

These add to `sql/varka/AGENTS.md`. The tools are listed in `INDEX.md` and the flow is in
`README.md`. Branch names, titles and who merges: `sql/varka/.agents/pull-requests.md`.

## Rules the tools enforce, and why

- **CI is the gate, not the laptop** (the owner, 25 November and 17 December 2026): the Build and
  the option matrix verify a push. A push needs a clean worktree and a recorded
  `/code-review high`, and no compile, suite, regeneration or `pre-pr-slot.sh` run on the laptop
  first: heavy JVMs queue there one at a time, while CI runs many jobs at once. Since nothing
  compiled the change, reread each changed file for syntax, imports and types before the push. A
  red run is a normal fix round.
- **The laptop does what CI cannot:** diagnosing a red run, and `dev/varka_regen_generated.sh
  --all` when CI reports a generated file stale. `pre-pr-slot.sh <worktree>`, the smoke test, and
  its `--full` gate are for when CI cannot run or the owner asks. Start either with
  `dev/varka_bg.sh` and poll it in short calls (`sql/varka/AGENTS.md`, "Processes"), from your own
  worktree.
- **Review once, then stamp.** `/code-review high` with the branch name, one triaged fix round,
  then `mark-reviewed.sh` on that round's head. Never skip it for a small diff, nor review to
  zero findings.
- **Never `git push` by hand.** Use `open-pr.sh`, `push-ci.sh` or `push-no-ci.sh`; they refuse
  a dirty worktree and a head no review covers, and push to the fork remote only.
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

1. Commit, then `git fetch origin` and merge `origin/master`; the worktree must be clean.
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
  first-parent commits only, so the commits a merge of master brings in do not void a review.
- **Duplicate waiters.** Two gates for one worktree, or two matrix waiters for one PR, fight
  over the same files; the worktree lock and the pid file stop the second.
