# VARKA-646: Each row of the task table in its own file, and the table printed from them

*Planned on 13 December 2026 on master `ce5f0f235e6`, by a builder, after the owner moved the row
back from milestone 9 into milestone 8 the same day. Nothing was built at the first commit: section 3.3 held one
choice that is the owner's; he chose (a) on 13 December 2026 and part 1 is built from the next commit.*

## 1. Where this came from

Row 646 of `m8/PLAN.md` (carried to `m9/PLAN.md` on 27 November 2026 and back on 13 December 2026
by the owner's word, the reason being the cost below). Two pull requests that edit neighbouring
rows of `m8/PLAN.md` conflict on GitHub: a three-way line merge cannot tell two edits of
neighbouring rows from two edits of one row. Each conflict costs a master merge, a regeneration, a
re-push and usually a restarted option matrix, about 34 runner-hours. On 13 December 2026 alone
it happened to #2125, #2126, #2132, #2130 and #2150, among others.

The repository made this move once before. `dev/varka_calibration.py` keeps
`sql/varka/skills/calibration/` one file an entry and prints the table instead of committing it.
Row 653 (`m9/VARKA-653.md`, planned, not built) takes the same road for the generated JSON files:
git-ignored views of committed records. This row takes that as its model.

## 2. The admission check, done

The row's own check was made on 23 November 2026 over 264 rows. It is redone here on master
`ce5f0f235e6` (read 13 December 2026), with the method stated so that it can be run again.

**The table.** `m8/PLAN.md` holds 350 rows (`| <n> |` lines between the header `| task |` and the
first line that is not a table line), all with a number alone for an id (no `274a` form), no
number twice, 972,334 bytes of row text on 350 lines, so a row averages 2.8 KB on one line. The
numbers break order in 22 places (`383` before `28`, `104` before `30`, `604` before `578`, `594`
before `589`, and so on down to `766` before `739`). `m9/PLAN.md` holds 62 rows, out of order in
two places (`609` before `590`, `714` before `681`). The order of a table is therefore not a
property git can keep: a rendering sorts by number, and a committed index would conflict as the
row says.

**The conflicts, replayed.** For each of the 61 merges of master into a branch (merge commits
whose subject is not "Merge pull request") made since 10 December 2026, `git merge-tree
--write-tree` of its two parents says whether `PLAN.md` conflicts:

| measure | count |
|---|---|
| branch merges in the window | 61 |
| of them, a conflict in a plan's `PLAN.md` | 22 |
| of them, rows edited on both sides, by comparing each side's table with the merge base's | 55 |
| of those, no row number edited on both sides and no edit of the prose outside the table by both | 51 |
| of those, a real overlap | 4: row 747 twice (two merges of one branch pair), row 358, and one merge in which both sides edited section prose as well (8 and 6 rows) |

So 51 of 55 merges (93 percent) would have had nothing to resolve had each row been a file; the
four that remain are the real conflicts the row names, two edits of one row or of one paragraph.
The script is `~/varka-ops/scratch/646/replay.py` (it reads the merge list on its standard input,
`git log --since=2026-12-10 --merges --format='%h %s' origin/master`, minus the pull request
merges); the PLAN.md check above is the done-when's replay in the large, and section 5 pins the
two cases the row names. The five pull requests the owner named were not replayed one by one: the
replay covers every branch merge of the window instead, which includes theirs.

**Cost of the move, counted.** The row's "about 530 counted lines" was for 264 rows. Done on a
throwaway branch (one file `rows/<n>.md` holding the row's own table line, the table replaced in
`PLAN.md` by a single marker line, m8 and m9 together), `python3 dev/varka_msg_check.py size
--base origin/master` says 830 counted lines of 830 changed (350 and 62 rows removed and as many
added, plus the marker lines). Under the cap of 1000, with room for about eight days of new rows
at two lines a row; section 8 splits m9 into its own pull request when the room is short. A row
file that carried its own table header (three lines) would be 1,400 lines and two pull requests
on its own, which is why a row file is the bare line (3.1).

**What reads the table.** Found by `git grep -l "PLAN.md" dev/ .github/ sql/varka/` and read, not
by name; each is listed with what it needs.

| reader | what it does with the table | what it needs |
|---|---|---|
| `dev/varka_plan_lint.py` (run by `dev/varka_precommit.sh`, `dev/varka_push_check.py` step R4 and the docs job of `build_and_test.yml`) | `task_table` finds the `| task |` header and the table lines; `table_rows` splits four cells from the right; checks provenance, cited paths and sections, `row N` citations against every milestone's table, run heads, and the state marker of a row with merged work | a table of `(where, line)` taken from the row files or from `PLAN.md`; findings that name `rows/<n>.md:1` instead of a `PLAN.md` line |
| `dev/varka_issues.py`, `.github/workflows/varka-issues.yml` | `parse_rows(text)` reads the first table whose header starts with `task`, with its own backtick-aware cell splitter; `rows_of_plans` takes each number from the highest milestone that has it; `classify` reads the first bold marker; the workflow runs on a push that changes `plans/m*/PLAN.md` | the plan's text with the table expanded; the workflow's `paths:` gains `plans/m*/rows/*.md`; one finding of section 2 below |
| `dev/varka_task_new.sh` | `git show origin/master:.../PLAN.md \| grep "^| $n |"` to find the milestone whose table holds row `n` | on a ref, not the working tree: `git cat-file -e origin/master:.../rows/$n.md` as well as the grep |
| `dev/varka_catalogue_move.sh` | `holds_row`: `grep -qE "^\| *$n *\|"` on a milestone's `PLAN.md` decides whether a `VARKA-<n>.md` belongs to a row | `[ -f rows/$n.md ]` as well as the grep |
| `dev/varka_quote_check.py`, `dev/varka_bench_diff.py --requote` | their `DOC_GLOBS` are `plans/m*/*.md`: the quotes of a row are checked against the results files | `plans/m*/rows/*.md` added to both, or every number in a row stops being checked at the move |
| `dev/varka_precommit.sh` | runs the plan lint only when a staged file matches `^sql/varka/plans/.*/PLAN\.md$` | the pattern gains `plans/m[0-9]+/rows/[0-9]+\.md` |
| `dev/varka_msg_check.py size` | counts `.md` lines | nothing; row files count as plan text, which is why 830 above |
| `sql/varka/AGENTS.md` ("Starting a row" 1), `plans/README.md`, `.agents/plans.md`, `.agents/tools.md`, `ISSUES.md`, `.github/ISSUE_TEMPLATE/varka-take-a-task.md` | prose: `grep -n '^| <n> | ' sql/varka/plans/m*/PLAN.md` is the first instruction an agent reads | a command that works on both layouts, `dev/varka_plan_rows.py row <n>`; the tools index bullet (`dev/varka_tools_lint.py` fails without one) |
| `dev/varka_regen_generated.sh`, `dev/varka_regen_inputs.py`, `dev/varka_push_check.py` | name `m8/PLAN.md` only as an example of a changed file in their tests | nothing |
| `dev/varka_census.py`, `dev/varka_pit.sh`, the benchmark scripts and the Java sources | cite `PLAN.md` in comments | nothing |
| outside the repository: `~/varka-ops/pages/` generators and helper scripts that read or edit the table | not read for this plan | the lead names them; they read the table through `dev/varka_plan_rows.py table` |

Captured on master before any change, as the oracle of "the same output before and after": the
plan lint's (`0 finding(s) in 1 plan file(s); 5 run citation(s) unchecked (offline)`), the issue
mirror's dry run and the quote check's output, in `~/varka-ops/scratch/646/before-*.txt`.

**A finding the check made, which the plan commit's own edit triggers.** `rows_of_plans` takes each
row from the highest milestone's plan, and `classify` reads any marker starting `Moved` as
withdrawn. The mandated edit puts `**Moved back to milestone 8**` on `m9/PLAN.md`'s row 646 and
`**Started**` on `m8/PLAN.md`'s. Run through the module (13 December 2026): after the edit the
mirror would take row 646 from milestone 9, read it as withdrawn and, on the push to master that
changes a `PLAN.md`, close the row's issue while the row is started. No earlier row went back
(`grep "Moved back"` finds none). Fix, in the second commit of this branch and not a rewording of
the marker: of the plans that hold a number, `rows_of_plans` takes the highest whose row is not a
`Moved` marker, and the highest when all are. The doctest of `rows_of_plans` holds the case.

## 3. The design

### 3.1 One file a row, the line itself

`sql/varka/plans/m<n>/rows/<number>.md` holds one line: the row exactly as it stands in the table,
`| <number> | <what it is> | <where it came from> | <size> |`, and a newline. A file's name is its
row's number, so a number appears once by construction (a rename cannot make two rows). Reasons for
the bare line rather than a Markdown list of four fields (the calibration entries' form):

- "text unchanged" becomes a byte comparison, and a reader that splits a line today splits it the
  same way tomorrow (lint's right-to-left split and the mirror's backtick-aware split both see
  the lines they see now).
- A row's text is one long line today. Wrapping it would put thousands of changed lines in the
  move and would make every edit rewrap; a field list does not help a merge, since a row's text
  is one field.
- 830 counted lines against 1,400 (section 2).

Two pull requests that edit one row's line conflict, which is the real conflict the row names.
A pull request that edits row 604 changes `rows/604.md`; one that edits 578 changes
`rows/578.md`; two that add a row add two files. `m10/SCOPE.md` and the plan files are untouched.

### 3.2 One reader, in `dev/varka_plan_rows.py`

A new tool, the shared reader every tool above imports, in place of each splitting `PLAN.md`
itself (lint and the mirror split cells differently today, and keep doing so; only where the lines
come from is shared). The layout is chosen by the presence of `m<n>/rows/`, so every reader works
on both layouts and the tools land before the move:

- `table_lines(plan)`: the table's lines with where each is (`PLAN.md:<line>` or `rows/<n>.md:1`),
  in number order for a directory and in file order for an old table.
- `expanded_text(plan)`: `PLAN.md`'s text with the marker line, `<!-- varka-task-table -->`,
  replaced by the rendered table, header and separator included. This is what `varka_issues.py`
  parses, and what a reader who wants the plan whole prints.
- command line: `table [m8|m9]` prints the rendered table (the calibration tool's way);
  `row <n>` prints the row from whichever milestone holds it, on either layout (the instruction in
  `AGENTS.md`); `check` fails on a file not named `<number>.md`, whose line does not start with
  `| <number> |`, with a line count other than one, with four cells not found, or a directory with
  no marker in its `PLAN.md` (and a marker with no directory); `split` makes the move (3.4);
  `cross` is the helper for open branches (3.5); `--self-test`.

After the move, `PLAN.md` section 3 keeps its prose and has, where the table was, one sentence
saying the table is one file a row under `rows/` and printed by `dev/varka_plan_rows.py table`,
and the marker line. A reader browsing the plan on GitHub opens `rows/` (each row is a file whose
name is its number and renders as a pipe line) or reads the issue mirror.

### 3.3 The owner's choice: (a) no committed table, or (b) a committed table

The row compares two options; it does not choose.

- **(a) No committed table** (the calibration table's and row 653's choice). Every tool reads the
  row files, the table is printed on demand. Nothing rewrites a shared file when a row changes, so
  nothing conflicts. Cost: a reader browsing the plan on GitHub does not see the table in one
  place; the tools of section 2 and the issue mirror must change (a list of eight), and the pages
  outside the repository must read the table through the command.
- **(b) A committed table that only a render-only commit refreshes.** The table stays in
  `PLAN.md` as a view. The rows still live in files; a row edit does not touch `PLAN.md`; a render
  commit (as row 653's docs blocks are, `m9/VARKA-653.md` 4.3) rewrites the table from the files.
  Cost: the rendering is one file that every row edit makes stale, so a pull request that includes
  the render would conflict with every other that does, and the push check must refuse the render
  in any other pull request; the render commit must then reach master by itself, which on a
  fork without a token (`m10/VARKA-546.md`) is a hand step by the lead after each batch of
  merges, and meanwhile the table on GitHub is stale. Benefit: the page keeps its table, and
  no reader but the row editors changes.

A shared reader (3.2) serves both: (b) adds the render commit's command and the push check's
refusal, and keeps the table's lines in `PLAN.md`, which the lint and mirror would read from the
files regardless.

**Recommendation: (a).** Its only loss is a table in one place for a reader on GitHub, and the
issue mirror (one issue a row, with the row's text and state) and `table` give it back; (b) keeps
the stale-table cost the row sets out to remove, needs the lead's hand after each merge batch, and
its refusal in the push check is a new rule. The repository has both precedents (a: the
calibration table and row 653's JSON views; b: row 653's docs blocks) because those blocks are
read by suites; the plan table is read by tools that can read files. The question for the owner:
**(a) or (b)?** If (b), section 5's tests and the push check's refusal are added to part 1, and
part 2 is unchanged.

**Decision, 13 December 2026, the owner's answer: (a).** No committed table; `dev/varka_plan_rows.py
table` prints it on demand. Part 1 is built to that (the render commit and the push check's refusal
of (b) are not built); the question text above is kept as asked.

### 3.4 The move (part 2)

`dev/varka_plan_rows.py split m8 m9` reads each `PLAN.md`'s table, writes `rows/<n>.md` (the
table line verbatim, newline added), replaces the table with the sentence and marker of 3.2, and
then reads both back: the printed table must equal the old one in number order (the old table
sorted by number), byte for byte, and each tool of section 2 must give the output captured before.
It lands when few pull requests are open, because it rewrites every row once and so conflicts
once with every open branch that edits or adds a row: the helper below is for those.

### 3.5 The helper for an open branch

`dev/varka_plan_rows.py cross [--base origin/master]`, run in a branch made before the move, on a
clean tree:

1. Compute the branch's row changes against `git merge-base HEAD origin/master`: for each
   plan, the rows added, changed and removed (by number) between the base's table and `HEAD`'s.
2. Restore `PLAN.md`'s table region to the base's, and commit ("take this branch's row edits out of
   the table"), so that the merge below meets a table the branch did not change. The branch's
   prose edits to `PLAN.md` stay.
3. `git merge --no-edit origin/master`. A conflict outside `PLAN.md` stops the helper, which says
   so; the merge is then the author's.
4. For each saved change: an added row becomes `rows/<n>.md` (refused if master has the number,
   with both lines printed); a changed row replaces `rows/<n>.md` when master's line still equals
   the base's, does nothing when master's equals the branch's, and otherwise stops with the three
   lines (a real conflict); a removed row deletes its file. Commit ("write this branch's row edits
   as row files").

No hand resolution in the case that matters; the cases that need one are those where master and
the branch both changed one row.

### 3.6 What is deliberately unchanged

The table's cells, the row text, the `m8` and `m9` `PLAN.md` sections other than the table, and
the plan lint's checks (only where its input lines come from changes); the mirror's rules except
the one fix of section 2; the order of the table (its rendering is by number, which the move
makes of the 22 out-of-order places a one-time reordering of the rendering, not of any row);
`m10/SCOPE.md`; the calibration tool, which is the model and is not merged into this one; rows
642 and 653, which own the option files and the generated files (`m9/PLAN.md` 2.6).

## 4. Files

| file | what |
|---|---|
| `dev/varka_plan_rows.py` | new: the shared reader, `table`, `row`, `check`, `split`, `cross`, `--self-test` |
| `dev/varka_plan_lint.py` | takes its table lines and their places from the reader |
| `dev/varka_issues.py` | reads `expanded_text`; `rows_of_plans` skips a `Moved` row when another plan holds the number |
| `dev/varka_task_new.sh`, `dev/varka_catalogue_move.sh` | find a row in a file as well as in the table |
| `dev/varka_quote_check.py`, `dev/varka_bench_diff.py` | `rows/*.md` in `DOC_GLOBS` |
| `dev/varka_precommit.sh` | runs the plan lint when a row file changes |
| `.github/workflows/varka-issues.yml` | `paths:` gains `plans/m*/rows/*.md` |
| `sql/varka/AGENTS.md`, `plans/README.md`, `.agents/plans.md`, `.agents/tools.md`, `ISSUES.md`, the issue template | the instruction to find a row, and the tools index bullet |
| part 2: `sql/varka/plans/m8/rows/*.md` (350), `m9/rows/*.md` (62), the two `PLAN.md` | the move |

## 5. Tests, and what each is for

The tool's `--self-test` builds temporary repositories (the way `dev/varka_msg_check.py` and
`dev/varka_push_check.py` do) and checks:

1. **Round trip.** A table with rows out of order, a `|` in a row's text and a row ending in a
   backtick splits to files and prints back as the same table in number order, byte for byte. A
   failure here is a row altered by the move.
2. **The two layouts agree.** The lint and the mirror's parse of a plan give the same rows from
   the table and from the files (the done-when's "the same output before and after").
3. **The conflict the row names, replayed.** Two branches that each add a row after the same last
   row merge with master in either order under `git merge-tree` with no conflict, on the file
   layout; the same two branches conflict on the table layout (the control: the test fails if the
   old layout does not conflict).
4. **Neighbouring rows.** Branches editing rows 604 and 578 (neighbours in the old table, 604
   written first) merge clean on files and conflict on the table.
5. **`cross`.** A branch that edited one row and added one, in the old layout, crosses a master
   that moved the table (and edited another row), with no conflict and the right row files; a
   branch and a master that both changed one row stop with the three lines; a branch that added
   a number master now has is refused.
6. **`check` refuses** each malformed case of 3.2 (two lines, a wrong number, a stray file, a
   marker with no directory).
7. **The mirror fix.** `rows_of_plans` doctest: a row `Moved back` in the higher plan and live in
   the lower is taken from the lower; a row moved on stays the higher's.
8. **Replay of master.** At the move (part 2), each merge of section 2's 55 is replayed from its
   parents on the converted trees, and the count of conflicts in a plan file is printed; it is
   run by hand and its output kept in `~/varka-ops/scratch/646/`.

Pinned fixtures: none move; the plan lint and the mirror have no golden file.

## 6. The measurement

None: no emitter, JIT or benchmark is touched. The measures are section 2's counts and the size of
the move, and the done-when of the row.

### 6.1 Predictions, registered before the run

1. The move is 830 counted lines of m8 and m9 together at master `ce5f0f235e6` and grows by about
   two lines a row; part 2 is then one pull request if it opens within about eight days, and
   two (m9 alone is 124) otherwise.
2. Of the 55 merges of section 2 with row edits on both sides, 51 merge clean on the file layout
   and 4 do not.
3. Every tool of section 2 gives the output captured before the move (`before-*.txt`), apart from
   the line numbers in a lint finding, which name a row file after it.

## 7. Risks

1. A tool that reads `PLAN.md` and is not on the list (a script in `~/varka-ops/`, a page
   generator, a future tool) sees no table after the move. Section 5's test 2 covers those in the
   repository; the lead names the outside ones before the move lands, and `table` is their
   command.
2. The move conflicts once with each open branch that edits or adds a row. The helper (3.5) is
   built and tested first and the move is timed for few open pull requests.
3. The issue mirror closes row 646's issue when the plan commit merges, unless the second commit
   (the mirror fix) merges with it. The two are one branch; do not merge the plan commit alone.
4. A merged row file whose number does not match its name or holds two lines is a silent loss in a
   reader that takes the first line: `check` runs in the pre-commit hook and in the docs job.
5. (b), if chosen, keeps a table that is stale between render commits; a reader may mistake it
   for the truth. The render commit then has to say so in a line above the table.

## 8. Sequencing

Two pull requests, as the row says, plus the owner's answer before the first:

0. **This plan**, with the two row states (m8 `**Started**`, m9 `**Moved back to milestone 8**`)
   and the mirror fix: plan and a small tool fix, in one pull request, merged only when it is
   whole (risk 3).
1. **Part 1, the tools** (after the owner's choice in 3.3): `dev/varka_plan_rows.py`, the readers
   of section 2 working on both layouts, the docs and the tools index. Estimated 650 to 800
   counted lines, mostly the tool and its self-test. Nothing in the repository changes layout, so
   it merges at any time and every open branch merges it without a conflict (no `PLAN.md` line).
2. **Part 2, the move**: `split m8 m9`, the table replaced by the marker, the instruction in
   `AGENTS.md` and `plans/README.md` made true. 830 counted lines (prediction 1); lands when few
   pull requests are open, which the lead times, and announced to every open branch with
   `dev/varka_plan_rows.py cross` as the one command to run before its next merge of master.
3. After the move: remove the old-table branch of the readers in a later cleanup (not before every
   branch has crossed), and add the output comparison of 6.1 prediction 3 to Outcome.

## 9. Outcome

Not yet measured. This plan is written before any code.
