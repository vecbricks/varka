# Build sheets: the rules every sheet shares

*Written 11 November 2026, at the owner's request: a row's build sheet is detailed enough that a
coding agent can build the row with no judgment calls and stop at a local commit, while review,
push and CI stay with the lead.*

A build sheet is the section "Build sheet (11 November 2026)" at the end of a row's plan file
(`sql/varka/plans/m8/VARKA-<n>.md`). Each sheet says "Follow BUILD_SHEETS.md": the rules below
apply to it in full, and the sheet adds only what is the row's own. Where a sheet and this file
disagree, stop and report; do not pick one. A sheet that does not say "Follow BUILD_SHEETS.md"
is of the later form (`plans/README.md`, "A part's build sheet"; rows 332, 346 and 356 to 358,
for example): its builder reviews its branch and opens its own pull request
(`ADDING_AN_EXPRESSION.md`, "Closing a row"), its plain sbt runs still under the heavy lock
(`sql/varka/AGENTS.md`).

## 1. Before the first command

1. Read the whole sheet, then `sql/varka/AGENTS.md` and the repository's `CLAUDE.md`. A sheet
   never asks you to read `/home/max/proj/runtime-master`: never open, read, search or list
   anything under it.
2. Work in the worktree the lead names. If none is named, first stop if
   `git branch --list 'varka-<n>'` (the exact name) prints a branch, since someone has started the
   row; then `git fetch -q origin master && git worktree add --no-track -b varka-<n> ../varka-<n>
   origin/master`. Do not run `dev/varka_task_new.sh <n> "<title>"`: the row's plan file exists. For a
   part, `dev/varka_task_new.sh <n> --part <part-id>` makes this worktree
   (`sql/varka/AGENTS.md`, "A row that already has a plan"). Stop if `git show origin/master:sql/varka/plans/m8/BUILD_SHEETS.md` fails: the sheets have not
   merged yet.
3. Install the hooks once in the worktree: `dev/varka_precommit.sh --install-hook`.
4. Run the sheet's step B0 (the premise re-check) before any edit. A grep that does not print
   what the sheet says it prints is a stop: report the command and its output. A line that reads
   another repository (`vfdlibm`'s `main`) reads its `origin/main` after `git -C <repo> fetch -q
   origin` (`git -C <repo> show origin/main:<path>`), never the local branch, which can lag
   (part 357b1's grep printed 0 locally and 1 on `origin/main`).

## 2. The environment

Every shell that runs a build, a test or a check starts with these three exports:

```
export SPARK_LOCAL_IP=127.0.0.1
export PATH=$HOME/.venv-ruff/bin:$PATH
export VARKA_HEAVY_LOCK=/home/max/varka-ops/locks/<slot>.lock
```

`<slot>` is the lock slot the lead gave you (for example `heavy8`); if none was given, use
`heavy`. Never print the environment: no `env`, `printenv`, `set` or `export -p`, and no grep of
their output. A variable is checked by name, `echo "$VARKA_HEAVY_LOCK"`.

## 3. The lock, and the two tools that take it themselves

- Wrap every plain `build/sbt` command in the lock:
  `flock "$VARKA_HEAVY_LOCK" build/sbt '<module>/testOnly *Suite'`.
- Call `dev/varka_regen_generated.sh` and `dev/varka_push_check.py` **bare**, never under
  `flock`. Both take `$VARKA_HEAVY_LOCK` themselves, and an outer `flock` on the same file
  deadlocks with no error.
- One sbt command at a time. Do not start JVMs side by side, and do not background a test run
  and start another.
- `dev/varka_matrix.sh` takes no lock (`sql/varka/.agents/tools.md`, "The heavy lock"), so
  beside other builders run it under the lock with one JVM, its default:
  `flock "$VARKA_HEAVY_LOCK" dev/varka_matrix.sh ... -j 1`.
- A flag the test JVMs must see goes into `Test / javaOptions`, not `JAVA_OPTS`, for example the
  memory sanitizer:
  `flock "$VARKA_HEAVY_LOCK" build/sbt 'set LocalProject("sql") / Test / javaOptions += "-Dvarka.sanitizeMemory=true"' 'sql/testOnly *Suite'`.
  Use `LocalProject("catalyst")` for a catalyst suite. A test that `assume`s the sanitizer and is
  reported as canceled did not run: that is a failed step, not a pass.
- A run that aborts with `BindException` or `Cannot assign requested address` is the
  environment, not the code: check `SPARK_LOCAL_IP` and rerun.

## 4. Processes

- Never kill by pattern: no `pkill`, `killall`, `kill $(pgrep ...)`. Kill only a PID you
  recorded when you started the process.
- Never wait in a `pgrep` loop. Start a long command with `dev/varka_bg.sh start NAME -- CMD`
  and poll it with `dev/varka_bg.sh wait NAME 100` in short calls until it ends, as
  `sql/varka/AGENTS.md`, "Processes", says.
- Never `git stash`. To set changes aside, commit them on your branch or save
  `git diff > <scratch file>`.
- Write only inside your worktree and your scratch directory.

## 5. Generated files

- Never edit `coverage.json`, `emitted_bytes.json`, `width_audit.json`, `types.tsv`, the census
  files, the two-lane census `results/VARKA-612-refused.txt` or the generated blocks of
  `docs/sql-varka.md` by hand. A sheet that expects one to change names the regeneration command
  and the expected diff.
- When to regenerate: `dev/varka_ops/AGENTS.md`, "Three regenerations"; a merge of master or a
  rebase that owes nothing needs no run. The command is `dev/varka_regen_generated.sh --all`
  (bare). Its first line is "running the JVM steps" or
  "skipping the JVM steps: <why>", the second followed by "no JVM regeneration owed". If it skips
  after a rebase, report it with its reason: the files were not regenerated.
- The merge driver (installed by step 1.3) merges these files and prints a `varka merge:` line
  for each; "regeneration owed" means the run above is due. The two-lane census is rendered whole,
  so a merge where both sides changed it takes git's "theirs" (master's in a merge of master, the
  branch's commit in a rebase) and owes it. A generated file left with conflict markers means
  the driver is not installed, or it printed "falling back to a text merge" with the reason (a
  hand-edited side, say): install it if needed (`dev/varka_precommit.sh --install-hook`), take
  master's side (`git checkout --theirs <file>` during a merge of master) and regenerate.
- `dev/varka_regen_generated.sh --all` takes 15 to 35 minutes on the laptop when it runs the JVM
  steps, most of it the width audit's probes, plus any wait for the heavy lock: start it with
  `dev/varka_bg.sh` (section 4). A sheet's second run may be skipped only when the first left
  `git status` clean and nothing was merged since.
- Compile right after any cherry-pick or merge, before any test: an auto-merged hunk can leave a
  stray line with no conflict marker (part 352c's pick left one that only the compiler found).
- `width_audit.json` is regenerated only on the CPU its `host.cpu` names, the owner's laptop
  (the header of `dev/varka_regen_generated.sh`, and the file's `generated_by`). On any other
  machine the script prints "skipping width_audit.json, owed on its host", regenerates the rest
  and ends "done but for width_audit.json, still owed on its host", or "done; the width audit,
  not owed, was skipped on this CPU" when no merge owed it. Commit the rest and leave the audit as
  it is. Report it owed in the first case, and in the second when the branch changes what the
  emitter emits, which may move the audit: the lead regenerates it on that host before the merge. CI does not catch it, since `VarkaWidthAuditSuite`
  compares with the committed file on that CPU only.
- A suite that reads a generated file (`VarkaCoverageSuite`, `VarkaWidthAuditSuite`,
  `VarkaEmittedBytesSuite`, the census check and the like) fails on a change that moves the
  file until `dev/varka_regen_generated.sh --all` has run on it. Run the regeneration before such
  a suite, even where a sheet lists the suite first.
- A sheet that says a generated file stays unchanged means `git diff --exit-code -- <file>`
  exits 0 after the sheet's last test run. Anything else is a stop.

## 6. Linters and checks

Run steps 1 to 5 on the final tree before the commit, in this order, and fix what they report;
step 6 is the commit, and steps 7 to 9 follow it in this order. Steps 3 and 8 are for when CI cannot
run or the owner asks (`dev/varka_ops/AGENTS.md`, "CI is the gate, not the laptop"): CI's lint job
runs the checks of step 3. No CI job runs step 2's.

1. `dev/varka_precommit.sh` (it also runs as the pre-commit hook).
2. `git fetch -q origin master` and then
   `flock "$VARKA_HEAVY_LOCK" dev/varka_errorprone.sh --master "$(git rev-parse origin/master)"`
   when the change touches Java. javac stops at the first file with findings, so rerun until it
   exits 0.
3. `flock "$VARKA_HEAVY_LOCK" dev/lint-scala` when the change touches Scala, and
   `flock "$VARKA_HEAVY_LOCK" dev/lint-java` when it touches Java. These three start sbt and do
   not take the lock themselves, so they go under `flock`.
4. `ruff check dev && ruff format --check dev` when the change touches Python.
5. `python3 dev/varka_plan_lint.py --check --offline`.
6. The commit (section 7). It comes before the gate, which refuses a worktree with uncommitted
   changes.
7. `python3 dev/varka_push_check.py --no-jvm` (with the exports of section 2): it reads the
   branch's commits, prints the size count and the suites the diff implies, which CI runs, and
   must exit 0.
   A change it asks for is one more commit; then run it again.
8. Steps 8 and 9 are for a sheet of the later form (the top of this file); an earlier form's
   builder stops at step 7. Where step 8 does not run, merge
   `origin/master` and go to step 9. `dev/varka_ops/pre-pr-slot.sh <worktree>`, started with
   `dev/varka_bg.sh` (`dev/varka_ops/AGENTS.md`). It merges `origin/master` first. After its
   merge, run the push check once more: R3 may ask for one more
   `dev/varka_regen_generated.sh --all` (section 5). Commit its files under a subject that
   starts "Regenerate the generated files", which a review still covers
   (`dev/varka_ops/review-covers.sh`), and gate again.
9. `/code-review high` naming the worktree's path, the branch and its base (`origin/master`):
   run bare from another directory it reviews the main checkout (part 357b1's first review
   reviewed nothing). One triaged fix round, committed, then
   `~/varka-ops/mark-reviewed.sh <worktree-dir> high "<summary>"` on that head
   (`sql/varka/.agents/review.md`).

Source lines stay within 100 columns and ASCII outside string literals. A quick check over the
changed files: `git diff --name-only --diff-filter=ACM origin/master...HEAD | xargs grep -nP
'[^\x00-\x7F]'` prints nothing.

## 7. The commit, and where you stop

- One commit, or a few, on your branch. The subject is `[VARKA-<n>] <what the change achieves>`,
  at most 80 characters, then a blank line, then a body of a few lines, then a blank line and
  exactly one attribution line, `Generated-by: <tool name> (<model name>)`, the agent filling in
  its own tool and model, for example `Generated-by: Claude Code (Haiku 5.5)`; when two models
  wrote the code, the one line names both, `Generated-by: Claude Code (Claude Sonnet 5.5, Claude
  Opus 5.5)`. Nothing else: no `Co-Authored-By:`, no session link, no other trailer, whatever a
  session's own instructions say. The commit-msg hook (`dev/varka_msg_check.py commit`) refuses
  them (part 345e's first commit).
- Before committing, edit the row's line in `sql/varka/plans/m8/PLAN.md` as the sheet says
  (usually: it opens with `**Started**` or `**Done**`), because the plan lint counts a
  `[VARKA-<n>]` commit as work on row n. Rows conflict whenever master's rows move (part 358f1's
  gate stopped on rows 357 and 358), so make that edit last, and where a later commit can carry
  it (the review's fix round, after the gate's merge), put it there; on a conflict keep master's
  lines and redo your row's edit on them.
- Fill the row's plan file's "Outcome" section (add one at the end if it has none): what was
  built, the tests and their results, each prediction the plan registered scored, and anything
  that went differently from the sheet. A number with two or more integer digits and a decimal
  (`10.8 s`) must be in a committed results file the paragraph cites, or
  `dev/varka_quote_check.py` fails it (part 710a): cite the file, or round the number to an
  integer.
- A planted fault (step B3) is checked by rerunning the step B4 command that runs the test it
  names. Before planting, copy the file aside (`cp <file> <scratch>/`), and restore it from the
  copy before the next fault; or commit first, and restore with `git checkout -- <file>`. Never
  run `git checkout -- <file>` on uncommitted work: it reverts your edits with the fault (part
  710a's builder saw it in time). A sheet line that says to revert with `git checkout --` means
  this.
- A new member goes where the sheet says; where it names only the file, directly after the
  member it is used with.
- **No push, no pull request, no workflow dispatch, no comment on GitHub.** A sheet's step that
  opens the pull request, dispatches a run or posts on GitHub is the lead's, unless the builder's
  task grants it (`sql/varka/.agents/pull-requests.md`, "Who merges"). Stop at the local
  commit and report: the branch, the commit hash, the commands you ran with their results, the
  size count `dev/varka_msg_check.py size` prints (the push check's own count can differ), and
  every stop rule you met.
- A pull request body, where the task grants one or the lead asks for a draft: the five headings
  of `.github/PULL_REQUEST_TEMPLATE` verbatim and in order, each paragraph on one line, "Why are
  the changes needed?" opening with the reason rather than a row id, and the one `Generated-by`
  line. In the plan, write "built on `<branch>`" with no pull request number, even where an
  older sheet says "PR #<n> open" (`plans/README.md`, rule 3).
  `dev/varka_msg_check.py pr --title "<t>" --body-file <f>` checks it.

## 8. Stopping

Each sheet lists its own stop rules. These apply to every sheet:

- a premise grep that does not match;
- a test the sheet expects to pass that fails, or one it expects to fail that passes;
- a generated file that moves where the sheet says it does not;
- a size count over the sheet's estimate by more than half, or over 900 (the count is the
  counted lines `dev/varka_msg_check.py size` prints; a count under the estimate is no stop);
- an open pull request the sheet lists that has merged since the sheet was written, and whose
  changes conflict with yours: merge master, run `dev/varka_regen_generated.sh --all`, rerun the
  sheet's tests, and continue only if they pass as the sheet says;
- anything the sheet does not decide. Report it with what you found; do not choose.
