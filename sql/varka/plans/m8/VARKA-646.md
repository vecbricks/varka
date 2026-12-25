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

The repository made this move once before: `dev/varka_calibration.py` keeps
`sql/varka/skills/calibration/` one file an entry and prints the table instead of committing it;
row 653 (`m9/VARKA-653.md`) takes the same road for the generated JSON files. This row takes that
as its model.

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
The script is `~/varka-ops/scratch/646/replay.py` (it reads the merge list of `git log
--since=2026-12-10 --merges --format='%h %s' origin/master`, minus the pull request merges). It
covers every branch merge of the window, the five pull requests the owner named included.

**Cost of the move, counted.** The row's "about 530 counted lines" was for 264 rows. On a
throwaway branch (one file `rows/<n>.md` of the row's own table line, the table replaced by a
marker, m8 and m9 together) `python3 dev/varka_msg_check.py size --base origin/master` says 830
counted lines, room for about eight days of new rows at two lines a row; section 8 splits m9 into
its own pull request when the room is short. A row file with its own table header would be 1,400
lines, which is why a row file is the bare line (3.1).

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
| `sql/varka/AGENTS.md` ("Starting a row" 1), `plans/README.md`, `.agents/plans.md`, `.agents/tools.md`, `ISSUES.md`, `.github/ISSUE_TEMPLATE/varka-take-a-task.md` | prose: `grep -n '^| <n> | ' sql/varka/plans/m*/PLAN.md` is the first instruction an agent reads | a command that works on both layouts, `dev/varka_plan_rows.py row <n>`; the tools index bullet (`dev/varka_tools_lint.py` fails without one) |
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
the bare line rather than a Markdown list of four fields: "text unchanged" becomes a byte
comparison, and a reader that splits a line today splits it the same way tomorrow; wrapping a
row's one long line would put thousands of changed lines in the move and rewrap on every edit; and
the move is 830 counted lines against 1,400 (section 2).

Two pull requests that edit one row's line conflict, which is the real conflict the row names.
A pull request that edits row 604 changes `rows/604.md`, one that edits 578 changes
`rows/578.md`, and two that add a row add two files.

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

The row compares two options. **(a)** commits no table (the calibration table's and row 653's
choice): every tool reads the row files and the table is printed on demand, so nothing rewrites a
shared file and nothing conflicts; the cost is that a reader on GitHub sees no table in one place
(the issue mirror and `table` give it back) and the tools of section 2 change. **(b)** keeps the
table in `PLAN.md` as a view that a render-only commit refreshes: every row edit makes it stale, a
pull request that includes the render conflicts with every other that does, the push check must
refuse the render elsewhere, and the render reaches master by a hand step of the lead.
Recommendation: (a).

**Decision, 13 December 2026, the owner's answer: (a).** No committed table; `dev/varka_plan_rows.py
table` prints it on demand. Part 1 is built to that (the render commit and the push check's refusal
of (b) are not built).

### 3.4 The move (part 2)

`dev/varka_plan_rows.py split m8 m9` reads each `PLAN.md`'s table, writes `rows/<n>.md` (the
table line verbatim), replaces the table with the sentence and marker of 3.2, and reads both back:
the printed table must equal the old one sorted by number, byte for byte, and each tool of
section 2 must give the output captured before. It lands when few pull requests are open, since
it conflicts once with every open branch that edits or adds a row: `cross` (3.5) is for those.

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

The cases that need hand resolution are those where master and the branch both changed one row.

### 3.6 What is deliberately unchanged

The cells and text of every row, the prose of `PLAN.md` outside the table, the plan lint's checks
(only where its lines come from changes), the mirror's rules but the fix of section 2, the order of
a rendering (by number), `m10/SCOPE.md`, the calibration tool (the model, not merged in), and rows
642 and 653.

## 4. Files

`dev/varka_plan_rows.py` is new (the shared reader, `table`, `row`, `check`, `split`, `cross`,
`--self-test`). The plan lint, the mirror (`expanded_text`; `rows_of_plans` skips a `Moved` row
when another plan holds the number), `dev/varka_task_new.sh` and `dev/varka_catalogue_move.sh`
(a row in a file as well as in the table), the quote check and `dev/varka_bench_diff.py`
(`rows/*.md` in `DOC_GLOBS`), the pre-commit hook, the workflow's `paths:`, and the prose of
section 2's last reader row change as that table says. Part 2 adds `m8/rows/*.md` (350),
`m9/rows/*.md` (62) and changes the two `PLAN.md`.

## 5. Tests

`--self-test` builds temporary git repositories and checks: (1) a round trip, a table out of
order with a `|` in a row's text splitting to files and printing back byte for byte; (2) the
conflicts the row names, two branches adding a row after the same last row and two editing rows
604 and 578, merging clean on the file layout and conflicting on the table layout (the control);
(3) `cross`: a branch that edited, added and edited prose crossing a moved master clean, a row
both changed and a number both added stopping with the three lines, a base that has not moved left
alone, a conflict outside the table stopping it with `--finish` writing the saved rows, a second
run and an early `--finish` refused; (4) `check` refusing two lines, a wrong number, three cells,
a stray file, a leading zero, a missing marker and a marker with no `rows/`; (5) the
`rows_of_plans` doctest for a row moved back. At the move (part 2) section 2's 55 merges are
replayed on the converted trees by hand.

## 6. Predictions, registered before the run

1. The move is 830 counted lines of m8 and m9 together and grows by about two lines a row; part 2
   is one pull request if it opens within about eight days, two (m9 alone is 124) otherwise.
2. Of the 55 merges of section 2 with row edits on both sides, 51 merge clean on the file layout.
3. Every tool of section 2 gives the output captured before the move (`before-*.txt`), apart from
   the line numbers in a lint finding.

## 7. Risks

1. A tool outside the repository that reads `PLAN.md` (a script, a page generator) sees no table
   after the move; the lead names them before it lands, and `table` is their command.
2. The move conflicts once with each open branch that edits or adds a row: `cross` is built and
   tested first, and the move is timed for few open pull requests.
3. The mirror closes row 646's issue when the plan commit merges, unless the mirror fix merges
   with it: the two are one branch.
4. A row file whose number does not match its name, or holding two lines, is a silent loss in a
   reader that takes the first line: `check` runs in the pre-commit hook.

## 8. Sequencing

0. **The plan**, with the two row states and the mirror fix, in one pull request (risk 3).
1. **Part 1, the tools**: the readers working on both layouts, the docs and the tools index.
   Nothing changes layout, so it merges at any time with no `PLAN.md` conflict.
2. **Part 2, the move**: `split m8 m9`, the instruction in `AGENTS.md` made true; 830 counted
   lines; lands when few pull requests are open, announced to every open branch with
   `dev/varka_plan_rows.py cross` as the one command to run before its next merge of master.

## 9. Outcome

Part 1 built (13 December 2026) on master `ce5f0f235e6`. The plan lint, the quote check and the
mirror's dry run give the same output on the current tables and on a clone after `split m8 m9`
(the mirror's lines compared sorted), and the lint's output equals the one captured before. The
mirror differs from `before-issues.txt` in three rows by design: 646 (its states changed in this
branch) and 694 and 695 (taken from milestone 8, where they are Done, not from milestone 9's
`Moved` line, by the fix of section 2).

Part 2 built (25 December 2026) on master `1e656dd857f`, while one other pull request was open and
touched no plan. `split m8 m9` wrote 371 and 73 row files. Read against the predictions of
section 6:

1. Prediction 1 held in part: the move is one pull request under the size cap, but its size is
   over the 830 lines predicted, since this file and the documents that name the table changed too.
2. The merges were replayed again, over the 260 branch merges since 13 December 2026: 170 tables
   were edited on both sides, and in 147 of them no row was edited two ways, so as files they have
   nothing to resolve. The other 23 are two edits of one row, all in milestone 8's table. That is
   86 percent against the 93 of section 2. This compares the rows of the two sides; the merges of
   prediction 2 were not made again on converted trees, so it is not scored. None of the three
   merges of 23 November 2026 (`8550a0025c3`, `a76f3aab990`, `2d23127b91e`) edits a row two ways.
3. Prediction 3 held: the plan lint and the quote check print the same before and after, and each
   printed table holds the same lines as before, now in number order. The issue mirror's dry run
   differs in row 646 alone.

No open branch edited a row when the move was built, so `cross` has met only its self-test.
