# `sql/varka/plans`

One folder for each milestone, `m<n>/`. A folder holds the milestone's own document, `PLAN.md`
(a numbered task table) or `SCOPE.md` (a catalogue with no task numbers yet), and one plan file
for each task, `VARKA-<n>.md`. How a plan is written and kept is in `sql/varka/.agents/plans.md`,
"Plans are records, not scratch space".

## The milestone in flight

**Milestone 9 is the milestone in flight.** Its task table is one file a row under `m9/rows/`
(`dev/varka_plan_rows.py table m9` prints it; a row file is the row's own table line, and two pull
requests editing two rows never touch one file). Its rows are built from the owner's word
(`m9/PLAN.md` section 1, decision 18).

Milestone 8 closed on 23 December 2026 (row 354, tag `varka-m8`). The scope catalogue, the work no
milestone has taken yet, is `m10/SCOPE.md`.

The plans written ahead, none of them in flight: milestone 10, whole aggregation queries; 11,
e-graphs in the compiler; 12, Parquet in and out; 13, the public documentation; 14, typed values
from text, and dates as text (`m14/PLAN.md`, opened 1 January 2027, to start after 13).

This section is the one text that names the milestone in flight; every other document points
here. The milestone in flight is not "the highest-numbered `m<n>/PLAN.md`": the next milestone's
plan is opened while the current one runs. A milestone's closing task changes this section, and
`DEFAULT_PLAN` in `dev/varka_plan_lint.py`, which checks the table of the milestone in flight.

## A task's plan file

A task's plan is `m<k>/VARKA-<n>.md`, in the folder of the milestone whose task table holds row
`<n>`. It starts from the one template, `TEMPLATE_TASK.md` in this directory: keep its headings
in its order, replace the guidance under each, and add a section after the last one when the
task needs it (`m8/VARKA-611.md` adds "Questions for the owner" and "Done when").

Start a task whose row is on master and has no plan file yet with

    dev/varka_task_new.sh <n> "<title>"

It makes a worktree and a branch from `origin/master` (their names:
`sql/varka/.agents/pull-requests.md`, "The branch"), writes the plan file from the template and
installs the commit hooks. It commits nothing: the first commit is the plan, once its admission
check (section 2 of the template) is done.

The script reads the row from `origin/master`. Two cases it does not cover:

- **The row has a plan file already.** The script exits 1 with "this task has a plan". Start
  one of the plan's parts with `dev/varka_task_new.sh <n> --part <part-id>` and continue the plan
  file that exists (`sql/varka/AGENTS.md`, "A row that already has a plan").
- **No task table holds the row yet.** The script falls back to the newest `m<k>/PLAN.md`, which
  is milestone 9's, not the milestone in flight. File the row in its table first, by a plan-only
  pull request, then run the script.

## A part's build sheet

A plan that hands a part to another agent gives it a build sheet: the part's branch, title,
builder, size, steps and commands in order (`m8/BUILD_SHEETS.md` holds the rules milestone 8's
sheets share; `m8/VARKA-711.md` 8.1 is a compact sheet of the later form, the model to copy, and
`m8/VARKA-357.md` 5 a long one). The cold builder of part 357a1, on 28 November 2026, lost time
on six slips (`m8/results/VARKA-708-sheet-sweep.txt` lists them and the sweep that fixed them in
milestone 8's sheets), its pull request, #1847, on two more (rules 7 and 8, which that sweep
predates), part 332c's builder, that evening, on one more (rule 9), and eight cold builders on
29 November on three more (rules 10 to 12; the rules every builder follows are in
`m8/BUILD_SHEETS.md`), so a sheet:

1. **Regenerates before it reads.** A suite that reads a generated file (`coverage.json`,
   `emitted_bytes.json`, `width_audit.json`, `types.tsv`, the census and cast tables, the
   generated blocks of `docs/sql-varka.md`, the two-lane census
   `m8/results/VARKA-612-refused.txt`; `python3 dev/varka_generated_merge.py --list` lists them)
   fails until `dev/varka_regen_generated.sh --all` has run on the change. The sheet runs that
   command before such a suite, or says the suite passes only after it. It does not write the
   proof files of `sql/varka/proofs/`: those take
   `VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`.
2. **Asks only for what master lacks.** Before handing the sheet out, check each "add this file"
   and each edit it names against `origin/master`; drop or reword what is already there.
3. **Leaves "merged as #n" to the lead.** The builder writes "built on `<branch>`" and no pull
   request number: the branch finds the pull request, and filling the number in later costs a
   commit and a whole CI build. The lead writes "merged as #<n>" at the merge. An older sheet's
   "PR #<n> open" is read the same way: the builder leaves it out.
4. **Names every hand-kept list the change touches**, or says the list stays: the tables of
   `sql/varka/ADDING_AN_EXPRESSION.md` ("What a port touches") and `ADDING_AN_OPTION.md` (step
   5), and, for a new IR record, the suites that walk every node type
   (`git grep -l -E 'getPermittedSubclasses|a node type was added' sql/catalyst/src/test`).
5. **Gives each class its tree.** A path the sheet names is checked with `git ls-files`: main or
   test, and which module (`VarkaReference` is a test class of catalyst).
6. **Estimates its size in counted lines**: what `dev/varka_msg_check.py size` prints, added plus
   removed lines of hand-written source, text and data, no generated or results file. The
   estimate is the sum of the sheet's own steps; the trial's ~220 came out at 90.
7. **No hard-coded JDK or host facts.** A test that depends on how a JDK or host behaves (which
   class's math agrees with which, an intrinsic, the vector width, a CPU feature) derives it at
   run time, or names the JDK it is pinned to and fails clearly elsewhere. #1847's
   `classesDiffer=false` for `sinh` held on JDK 25 and broke on JDK 26.
8. **Prose that counts or lists what fuses is a hand-kept list.** The math paragraph of
   `docs/sql-varka.md` ("Today Varka fuses ...") and `VarkaFamily`'s family
   descriptions, which render into the docs' config table, name what fuses by hand; a sheet
   names them among the lists of rule 4 its change touches.
9. **Names `ownJvm` when a suite gains a second lane width.** In the shared test JVM a catalyst
   suite fails on a kernel whose lanes differ in lane count, an int or float lane beside a long
   or double one (`VarkaSpeciesGuard.mixedLanesMessage`), since a lane configuration of the
   option matrix would put a second vector species into that JVM. A part that makes such a
   kernel fuse in a suite that runs none (a cast between an int-lane and a long-lane type, say)
   adds `@VarkaSuite(ownJvm = true)` to the JUnit suite, or mixes `VarkaOwnJvm` in last on a
   ScalaTest one, and its sheet names that step; `git grep -c -E 'ownJvm = true|VarkaOwnJvm'
   -- <suite file>` prints nothing for a suite without it. Part 332c's builder met it only as a
   failed run of `VarkaYearMonthIntervalConformanceSuite`, once `YEAR TO MONTH` to `BIGINT` fused
   as a long kernel.
10. **Writes its branch so `dev/varka_task_new.sh --part` reads it.** The script takes the first
    line ``**Branch:** `varka-<part>-<topic>` `` and the clause after it, up to the next bold, `(`,
    `;` or blank line. It refuses a clause that does not say `from master` (`master after
    #1833`), or whose words after `after` are not part ids alone (`357b0`, `343b2a1 and 343L`;
    not `after #1847 and 357b0 merged`), with "the sheet's base is ..., which this script cannot
    check"; a sheet with no such line makes it ask for `--branch` and `--base` (parts 358f1, 357b1
    and 345e). Other words after `from master` pass unchecked, so the clause is `from master` or
    `from master after <part ids> merged`, and a wait on a pull request goes in the sheet's
    waits, outside the branch line.
    `dev/varka_task_new.sh <n> --part <part-id> --dry-run` shows what it read.
11. **Reads another repository at `origin/main`.** A B0 line over `vfdlibm` fetches first and
    reads `git -C <vfdlibm checkout> show origin/main:<path>`, never the local branch,
    which can lag: part 357b1's B0 grep printed 0 on a local `main` four commits behind and 1 on
    `origin/main`.
12. **Plants on a copy, and caps what a planted failure prints.** A planted check copies the file
    to the scratch directory, plants, runs, and copies it back (or runs after a commit); never
    `git checkout -- <file>` on uncommitted work, which wipes the part's own edits with the plant
    (part 710a's builder caught it). A test a plant should fail reports a few failing rows per
    lane count, not all of them: JUnit's report cuts a long assertion message (part 358f1).
