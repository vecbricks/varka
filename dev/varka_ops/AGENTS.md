# Rules for agents using the operations scripts

These add to `sql/varka/AGENTS.md`. The tools are listed in `INDEX.md` and the flow is in
`README.md`. Branch names, titles and who merges: `sql/varka/.agents/pull-requests.md`.

## Rules the tools enforce, and why

- **CI is the gate, not the laptop** (the owner, 25 November 2026): the Build and the option
  matrix verify a push. Locally: `/code-review high` and `pre-pr-slot.sh <worktree>`, a smoke
  test of the branch's own suites whose stamp the push scripts ask for (the owner, 28 November
  2026: "It must not repeat entire CI."; its steps are in `README.md`). Start it with
  `dev/varka_bg.sh` and poll it in short calls (`sql/varka/AGENTS.md`, "Processes"), from your
  own worktree. When CI reports a generated file stale, run
  `dev/varka_regen_generated.sh --all`. `--full`, the full gate, is for when CI cannot run or
  the owner asks.
- **Review once, then stamp.** `/code-review high` with the branch name, one triaged fix round,
  then `mark-reviewed.sh` on that round's head. Never skip it for a small diff, nor review to
  zero findings.
- **Never `git push` by hand.** Use `open-pr.sh`, `push-ci.sh` or `push-no-ci.sh`; they check
  both stamps and push to the fork remote only.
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

1. Commit; the worktree must be clean.
2. `pre-pr-slot.sh <worktree>`: the smoke test of "CI is the gate" above, which stamps HEAD.
3. On a failure, read its log, fix, commit, go to 2.
4. `/code-review high` on the branch, one fix round, then step 2 again if it committed.
5. `mark-reviewed.sh <worktree> high <findings-file>`.
6. New PR: `open-pr.sh` with an absolute body path whose body records the review; then
   `start-waiter.sh` with the Build's run id. Fix: `push-ci.sh <worktree> <branch> <pr>`.

## Traps seen on 22-23 November 2026

- **The wrong remote.** A push to `origin` reaches the shared repository. The scripts push to
  `VARKA_FORK_REMOTE` only.
- **A relative body path** broke once the script changed directory; `open-pr.sh` resolves it
  first, but pass an absolute path anyway.
- **zsh does not split an unquoted variable.** The agent shell is zsh: `for x in $list` runs
  once. Run multi-word loops under `bash -c` or in a script.
- **Merged master commits counted as fixes.** `review-covers.sh` read master's commits as work
  after the review until it took `--first-parent`; a stale review after a merge means a real
  commit followed it.
- **Duplicate waiters.** Two gates for one worktree, or two matrix waiters for one PR, fight
  over the same files; the worktree lock and the pid file stop the second.
