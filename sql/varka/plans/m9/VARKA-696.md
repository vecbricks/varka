# VARKA-696: A census claim, a cast pair's probe lines and the census's rendered files, one file an entry

*Planned on 31 December 2026. The code facts were read at `9f8b787a344`, the tip of batch 4 of the
milestone (branch `varka-batch4-31dec`, which holds batch 3), because batches 3 and 4 change the
census tool and three of its five files. They are not master's facts until that batch is merged:
premise 1 of 3.6. No JVM ran.*

## 1. Where this came from

The row was split from row 653 by the owner's word of 27 November 2026. Row 653 gives each coverage
row files of its own; the census's files stay whole, and two branches that fuse neighbouring entries
or sibling casts still conflict in them. The measurements are in `VARKA-653.md` 4.9, and its
appendix A holds design notes that this plan checked and in part corrects (2.2).

## 2. The admission check, done

### 2.1 What conflicts today

`python3 dev/varka_rows_demo.py` on master `c17d85f4e7a`, where parts B to F of row 653 are not
built: round 1 finds 6 files in conflict, round 2 finds 8, and the two it adds are
`census_curated.txt` and `census.tsv`. That is the first line of the table in `VARKA-653.md` 4.10,
unchanged since November.

The script has no cast among its branches, so three were modelled here on the cast tables of
`9f8b787a344`: each branch moves every line of one pair, for the neighbours TIMESTAMP to DATE, to
TIMESTAMP_NTZ and to TIME, and the three are merged in all six orders with `git merge-tree`.

| layout | files in conflict in some order |
| :--- | :--- |
| the tables whole, as they are | `casts.tsv`, `casts_fused.tsv` |
| `casts_fused.tsv` and `casts_suites.tsv` one file a pair, `casts.tsv` not committed | none |

### 2.2 The design of appendix A, run on today's files

**The split of the two cast tables is exact.** `split_casts` and `assemble_casts` give both files
back byte for byte: `casts_fused.tsv` from 139 files, one a pair, and `casts_suites.tsv` from 133.
Each pair is one run of lines in the first; in the second, sorted by suite first, a pair's lines are
spread, so its records are joined and sorted as text.

**The fold of a claim is exact, with one correction.** For each of the 52 registered entries whose
last fused type and last row number can be taken off the line, they were taken off, given back as a
claim and folded in: `census.tsv` came out the same and with no error for all 52, and for 39 of them
the fold also put back the need `done`.

The correction is the rule for `done`. Appendix A says that an entry fused over every type it admits
is `done`. Since milestone 9's census holds the two nanosecond types, `ALL` admits them too, and the
entry's own line leaves them to the section `[nanos]`. With the rule as written the fold failed for
entries such as `coalesce` ("need plumbing disagrees with fused"). The rule must compare without
`ntz_ns` and `ltz_ns`, unless the line lists no other type (`unix_nanos`). `[nanos]` then raises the
need by itself, as `owe_nanos` does today.

A claim of a type that the entry does not admit still fails: BOOLEAN over `hour` gives "fused type
bool is not among its types".

### 2.3 What would have rejected it

A table that did not come back byte for byte, or a fold that needed a rule of the census weakened.
Neither happened.

## 3. The design

### 3.1 A claim is a file (part A)

`sql/varka/plans/m9/census_claims/<slug of the entry>.<type>.claim`, with the lines

        entry: hour
        fused: ltz
        row: 657
        note: ltz in the session time zone

`note` is optional, and lines that start with `#` are comments. The slug is `varka_rows.slug`,
whose hash keeps `<` and `<=` apart. `fused` is one census type with the marks `~` and `^` of the
curated file. `dev/varka_census.py` folds each claim into its entry's parsed line before any rule
runs, so every rule holds a claim as it holds a line.

The fold, as it was run (`at` is the index of the fused types: 3 for a registered entry, 5 for an
implicit one):

        held = [p for p in line[at].split(",") if p]
        line[at] = ",".join([p for p in held if p != t + "^"] + [fused])
        rows = [r for r in line[at + 2].split(",") if r]
        line[at + 2] = ",".join(rows + ([row] if row not in rows else []))
        line[at + 3] = "; ".join(p for p in (line[at + 3], note) if p)
        own = types_without_declined(line[at - 2])
        own = (own - set(NS)) or own
        if own <= fused_in_full(line[at]):
            line[at + 1] = "done"

Choices, each with the default this plan takes:

1. **A claim over a type held in part.** A claim of `t` takes the place of `t^` in the line. A claim
   of a type that the line holds in full is an error: "delete the claim".
2. **A cast entry** (`cast`, `try_cast` and the aliases) takes its fused types from the matrix, so
   it has no type to claim. Its claim says `fused: matrix`, is named `<slug>.row<row>.claim`, and
   adds the row and the note alone. `matrix` over another entry is an error, and so is a type over
   a cast entry.
3. **Two rows of one entry's type** name one file, so they conflict. They should: they claim one
   cell.
4. **`[nanos]`** stays in the curated file. A row that fuses `ntz_ns` for an entry writes a claim,
   and `owe_nanos` takes the type out of what is owed. A wave that is given new entries edits the
   section, which is planning work and not a row's.
5. **`nanos_admission.tsv`** is out of the row. Its lines follow the entries, and a claim adds none.
6. **The close of a milestone** folds the claims into the curated file (`--fold`) and deletes them,
   so that the next milestone starts from one file. Never in between: the fold rewrites lines that
   open branches read.
7. **Lines edited as before stay valid**, so branches open when part A lands need no change.
8. **The matrix's scope** of a claim is the curated file's: `dev/varka_matrix_scope.py` asks the
   whole matrix for a change to it, since `VarkaTypeConformance` reads what the census renders.

`dev/varka_fanout.py` writes the claim where it edits the line today (`curated_edits`,
`given_files`), its plan's file list names it (`names`), and `MOVED` maps an old pull request's
`census_curated.txt` to it. A new entry still adds its line to the curated file.

### 3.2 A cast pair's lines are two files (part B)

`sql/varka/plans/m9/casts/<from>-<to>.fused.tsv` and `<from>-<to>.suites.tsv`, with `none` for the
target `-`, beside `_casts_fused.tsv` and `_casts_suites.tsv` that hold the headers. The two whole
tables become views: assembled by `dev/varka_census.py --views` and ignored by git.

- `VarkaCastMatrixSuite` and `VarkaSuiteRecord` keep their code that renders a table, and hand the
  text to `dev/varka_census.py --split fused|suites --from <file>`, as `VarkaRowFiles.write` does.
- Two jobs hold the committed record with `git diff --exit-code` on `casts_suites.tsv`
  (`varka-fuzz.yml` and `dev/varka_nightly.sh`). On a folder that command passes over a new file, so
  it becomes `git status --porcelain -- sql/varka/plans/m9/casts`, which must print nothing.
- `cast` and `try_cast` of one pair share a file. They are one row of the matrix.

### 3.3 The rendered files are views (part C)

`census.tsv` and `casts.tsv` are rendered from committed files in 0.3 seconds. They leave git, and
`--views` writes them with the cast tables.

- **The door.** `VarkaCensusFiles.of` runs `--views` once a JVM before it gives the path of a view.
  `VarkaRowFiles.run` has the process, the budget and the lock already; it takes the script's name.
- **`--views` writes even where a rule fails**, and exits 0: the suite that regenerates the cast
  probe reads `casts.tsv` first, and a broken claim must fail `--check`, not every test JVM.
- **`dev/varka_fanout.py` reads `census.tsv` at the merge base**, where git no longer has it. It
  takes from it only an entry's class, which no task changes, so it reads the view of the tree.
- **A closed milestone keeps its five files whole and committed.** `M8_CLOSED` holds milestone 8's
  by digest. Closing milestone 9 folds the claims, writes the four tables, commits them, deletes the
  records and records the digests.
- `dev/varka_generated_merge.py` and `sql/varka/.gitattributes` lose their lines for the four
  tables, and `casts/*.tsv` is marked `linguist-generated`, so that the size check does not count it.

### 3.4 The demonstration (part D)

`dev/varka_rows_demo.py` gets a sixth and a seventh branch, two sibling casts, merged with the three
siblings' round; round 2 writes claims where the tree has the folder; and round 2 decides the exit
status with round 1.

### 3.5 What is deliberately unchanged

The rules of the census, the columns of its tables, milestone 8's files, the docs' support table
(row 653, part D), and the matrix skips (row 653, part F).

### 3.6 Premises, each checked before a part starts

1. Batches 2, 3 and 4 are on master. For 3 and 4,
   `git grep -c 'def owe_nanos' origin/master -- dev/varka_census.py` prints a count of 1.
2. `python3 dev/varka_census.py --check` exits 0 on the base.
3. The round trip of 2.2 holds on the base's files: `--split`, then `--views`, then `cmp`.

## 4. The parts, and when each can land

| part | what | needs | counted lines, estimate |
| :--- | :--- | :--- | ---: |
| A | claims, their fold, `--fold`, the fan-out's writer, the documents | batches 2, 3 and 4 merged | 450 |
| B | cast records, `--split`, `--views`, the two suites' writers, the two jobs | A | 400 |
| C | the two rendered files as views, the door, the readers of 3.3 | B | 300 |
| D | the demonstration, and the row **Done** | C, and row 653 through its part F | 150 |

**The order after the batches.** Batch 2 changes `coverage.json` and the coverage suite; batch 3
changes `dev/varka_census.py` (about 550 lines), `dev/varka_fanout.py`, `census_curated.txt` and
`census.tsv`; batch 4, which holds batch 3, adds lines to `casts.tsv` and `casts_fused.tsv`. So no
part starts before batch 4 is merged, and batch 2 before it or after it is the same to this row.

**Row 653 is not needed before part D.** The row's text puts 653 first. What A to C take from it is
the slug and the test JVM's door, both merged with its part A2 (#2361). Only the done-when needs its
last part, since round 2 holds round 1's files too. A to C and 653's parts B to F change the same
five tools (`varka_generated_merge.py`, `varka_regen_generated.sh`, `varka_regen_inputs.py`, the
attributes, `MAP.md`), so they are built one after the other, never side by side.

**Which first.** Part A, right after batch 4: it is the one that parallel builders meet today, it
moves no file, and open branches stay valid. Parts B and C move files that every cast task
regenerates, so they land when no cast task is open.

## 5. Files

| file | part | what |
| :--- | :--- | :--- |
| `dev/varka_census.py` | A, B, C | the claims, `--fold`, `--split`, `--views`, `READERS` |
| `dev/varka_fanout.py` | A, B, C | the claim's writer, the file lists, the class from the view |
| `dev/varka_rows.py` | B | `Disk` and `Revision` read a second folder |
| `dev/varka_rows_demo.py` | D | 3.4 |
| `dev/varka_generated_merge.py`, `dev/varka_regen_generated.sh`, `dev/varka_regen_inputs.py` | B, C | the tables leave the driver; the owed list names the folder |
| `dev/varka_new_lane.py`, `dev/varka_matrix_scope.py`, `dev/sparktestsupport/modules.py` | A, C | the claims' path beside the curated file's; the view first |
| `dev/varka_nightly.sh`, `.github/workflows/varka-fuzz.yml` | B | the comparison of 3.2 |
| `VarkaCensusFiles`, `VarkaRowFiles` | B, C | the door |
| `VarkaCastMatrixSuite`, `VarkaSuiteRecord` | B | the writers |
| `sql/varka/.gitattributes`, `.gitignore`, `dev/.rat-excludes` | A, B, C | the views; `.*\.claim`, a name that no file has today |
| `ADDING_AN_EXPRESSION.md`, `ADDING_A_TYPE.md`, `MAP.md`, `AGENTS.md`, `TEMPLATE_FANOUT.md`, `skills/working-in-this-repo.md` | each | where a claim goes, and that the tables are views |

`VarkaTypeConformance` and `VarkaNanosAdmissionSuite` read through `VarkaCensusFiles.of` and do not
change. `READERS` keeps the files that still name the milestone's folder and drops the others; its
own rule fails on a file that names none.

## 6. Tests, and what each is for

1. **The fold's doctest**, with a planted fault for each of these: a claim that its line already
   holds, a claim in full over one in part, a cast entry with a type, a claim whose name is not its
   entry's, an entry that does not exist, and `done` for an entry that admits `ALL`. The last is the
   fault found in 2.2, and the old rule must fail it.
2. **Every reader gives the same output before and after.** In parts B and C, the four tables of the
   parent commit against `--views`, with `cmp`, printed in the pull request. For the JVM: the
   suites of section 5 in the matrix.
3. **The record's jobs.** A planted new file under `casts/` must fail the comparison of 3.2.
4. **`--views` with a broken claim** writes the four files and exits 0, and `--check` exits 1.
5. **`dev/varka_rows_demo.py`** in part D.

No generated kernel changes, so no pinned bytes move and no benchmark is owed. Parts B and C change
suites' readers and owe the option matrix that `dev/varka_merge_check.py` asks of them; part A is
Python and documents alone.

### 6.1 Predictions, registered before the build

1. After part C, round 2 of the demonstration, run with 653 as it then is, names none of the five
   files.
2. `--views` takes under one second, so the suites' time does not move.
3. Part A changes no line of `census.tsv`, `casts.tsv` or the docs' support table.

## 7. Risks

1. *A view that is stale.* A tool that reads `census.tsv` without `--views` reads the last one
   written, or none. Section 5 lists the readers; `git grep` for the four names is part C's check.
2. *A test JVM that cannot start.* `python3` must be in every bin of the matrix and of Build. It is
   today where `VarkaRowFilesSuite` passes, and that suite is in both.
3. *Two JVMs that write one record.* `VarkaSuiteRecord` reads the table, replaces its suite's lines
   and writes it back. With two of its suites in two JVMs one would lose, as today. The lock is held
   over the read and the write.
4. *A claim that is forgotten at the close.* `--milestone <n> --check` of a closed milestone fails
   if its folder holds a claim or a record.

## 8. Sequencing

A, B, C, D of section 4, each green alone. Part A is one commit for the tool with its doctests and
one for the fan-out and the documents. Part B splits the tables in the commit that adds the writers.
Each part's sheet is written against the master it starts from, since the batches move the lines
that this plan names.

## 9. Outcome

*Not built.*

## 10. Questions for the owner

1. **May parts A to C be built before row 653's parts B to F?** Recommended: yes. The row says 653
   first, but only part D needs it, and the claim is what parallel type tasks conflict in now.

## 11. Done when

As in the row: round 2 of `dev/varka_rows_demo.py` prints no file in conflict or stale, with a cast
among its branches; a newly fused type for an entry is a file of its own and no edit of the curated
file; no row-adding branch changes a line of `census.tsv`, `casts.tsv`, `casts_fused.tsv` or
`casts_suites.tsv` that another changes; and every reader of the five files gives the same output
before and after.
