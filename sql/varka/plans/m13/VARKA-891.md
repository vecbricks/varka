# VARKA-891: The specs, and the coverage rows moved into them

*Planned on 1 January 2027. Code was read at `d900de4e1a4`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.* "The suite" is `VarkaCoverageSuite.scala` under
`sql/catalyst/src/test/scala`, in the package `...codegen.varka`. "A family" is one of its groups
of rows, such as `Time arithmetic`.

## 1. Where this came from

Row L of `PLAN.md`; the reasons and the form are its 2.6. The owner decided on 31 December 2026
that the specs are files of our own in OpenSpec's form, with no tool installed, and on 1 January
2027 that the code is wrong where code and spec disagree, unless vanilla Spark's answer sides with
it.

**Done when** the suite reads every row from files and renders the same `coverage.json` and the
same tables as before; each rule has an id; and a check fails for a rule that no test, proof or pin
names.

## 2. The admission check, done

1. **What moves.** `coverage.json` has 1,534 rows in 97 families: 1,104 projections and 430
   conditions, counted on 2 January 2027 on master (`6f9bc03b098`). At this plan's commit it had
   1,268 in 89, and milestone 9's batches 7 to 9 add more. 415 rows have a domain, 1,018 a note,
   and 14 run another text than they show. No SQL text occurs twice, so the SQL is a key.
2. **Where it is now.** `Row(sql, note, built, executable, domain, math)` at `:254` and `Family` at
   `:316`. The rows are about 2,700 lines of Scala, `:521` to `:3206`, and about 3,070 on 2 January
   2027, in a file of 5,121 lines. Many come from functions (`floatingPredicates` at `:526`).
3. **Domains are partly computed.** Of the places that set one, 70 are plain text and 78 are text
   with a constant in it; the others call one of about 25 helpers, `tryDomain` and `dayBound` most
   often. `PLAN.md` wants the constant named and not copied.
4. **Some trees cannot be written in SQL**: 12 rows build an `InSet`, and 7 more rows use a tree of
   the optimizer's output (`optimized(...)`, `:602`). 31 places give a `math` cell.
5. **The check for a name exists, one level up.** "every row names how it is verified, and what it
   names exists" (`:4198`) looks for the proof's echo, the proof's file, and the test's declaration
   in the suite's source, and refuses a test that runs in no build. Rules get the same check.
6. **Row 653 of milestone 9 brings a row file.** Its part E adds
   `sql/varka/rows/<family>/<slug>.row`: `key: value` lines with `sql`, `family`, `form`, `note`,
   `executable`, `domain`, `verified` and `ansi-declined`, a parser in Java, and a check in
   `dev/varka_rows.py`. It leaves the old rows in Scala. At this plan's commit parts A1 and A2 are
   merged and part E is not.
7. **Many read `coverage.json`**: eight suites or more through `VarkaCoverageRows`, a dozen tools
   under `dev/` and two workflows. So its form must not change.
8. **The suite's constructor is at the JVM's limit of 64 KB.** That is why its rows stand in
   several `coverageRows` values. Moving rows out ends that problem.

## 3. The design

### 3.1 Two kinds of files, and no third

**The row files of row 653 stay what they are, and take all rows.** A spec file stands beside them:

    sql/varka/specs/families.txt              the order of the families, one title a line
    sql/varka/specs/<family>/spec.md          what must hold for the family: text and rules
    sql/varka/specs/changes/<task>/           a change on its way (3.5)
    sql/varka/rows/<family>/<slug>.row        one row, as in row 653

*Why not all rows of a family in its spec file*: two branches that each add a row would then edit
one place of one file, which is the conflict that row 653 was built to end. And its parser, its
check and its demonstration exist. `<family>` is `family_slug(title)` of `dev/varka_rows.py`.

*Why by family and not by Catalyst class*: a row's classes are computed from its tree, a family is
written by a person, and the book's pages and the docs' tables are by family already. `PLAN.md` 2.6
allows either.

### 3.2 Three new keys of a row file

| key | meaning |
| :--- | :--- |
| `after` | the SQL of the row before this one in its family; only the moved rows have it, so that `coverage.json` keeps its order. A new row has none and comes last, as row 653 says |
| `built` | the name of a tree that SQL cannot write; the tree stays in Scala (3.3) |
| `math` | the name of the math function whose cell the row shows, or `hypot`; the cell stays computed |

Row 653 refuses `built` and `math` rows as files; this row lifts that.

**A domain names a constant** in braces: `domain: l BETWEEN 0 AND {dayOf(NANOS_PER_MILLIS)}`.
Inside the braces is a constant's name, or a function's name with arguments. An argument is a whole
number, a text in single quotes, or a constant's name. Nothing else: no call inside a call. The
whole domain may be one call: `domain: {dayBound('3')}`.

### 3.3 The names

`VarkaSpecNames.scala`, a new test file, holds two tables from a name to its value: `constants` and
functions for domains, and `trees` for `built`. The helpers of the suite (`:321` to `:506`) move
there as they are. An unknown name fails with the row file's path. A name that no row uses fails
too, so the tables cannot fill up with leftovers.

### 3.4 A spec file

    # Time arithmetic

    What the family does, in two or three sentences, for a reader of the book.

    ## Rules

    ### time-arithmetic/hour-of-day
    WHEN a row's TIME is not null, the kernel SHALL give the whole hours since midnight, as Spark's
    `hour` does.
    Checked by: proof refinement.smt2, "hour(t), minute(t)"

    #### Scenario: the last nanosecond of an hour
    - WHEN t is 00:59:59.999999999
    - THEN the result is 0

    ### time-arithmetic/count-outside-the-day
    WHEN a count given to `time_from_millis` is outside the day, the kernel SHALL decline the batch.
    Checked by: test VarkaEmitterTimeSuite, "..."

(The second check's test is an example; the builder names the real one.)

- **The id** is `<family>/<a few words>`, in lower case with dashes. It never changes its meaning:
  a rule that is replaced gets a new id.
- **The sentence** is one of EARS's: `WHEN <condition>, the <part> SHALL <response>`, or `The
  <part> SHALL <response>` for what always holds.
- **`Checked by:`**, one or more lines: `test <Suite>, "<start of its name>"`; `proof <file>,
  "<echo>"`; `pin <file>, <row's SQL>` for the files of emitted bytes, width audit and op counts;
  or `open: row <n>` for a rule with no check yet.
- **The other direction**: the test or the proof names the id too, in a comment `// spec:
  time-arithmetic/hour-of-day` right above its declaration, or `; spec: ...` above the echo. So who
  changes a test sees the rule. A pin needs none, since its file is generated.
- What a row file says already, a domain above all, is not said again as a rule. The checks for
  rows cover it: the suite's test at `:3439` holds a row's domain to its guard.

**What "fails without it" means.** A tool can see that names match. It cannot see that a test would
fail if the rule were broken. So a new rule's author shows that once, by a planted fault, and
writes the fault into the pull request's text. Row 892 tries this out in full.

### 3.5 A change on its way

A change that starts with its spec puts the new text in
`sql/varka/specs/changes/<task>/<family>.md`, with three headings, as OpenSpec has them (Added,
Modified, Removed), each holding whole rules. New row files wait there too. The last part of the
task moves the text into the family's file and deletes the folder. The check counts the rules in
`changes/` as open, and fails if the folder's task is marked done in its milestone. This row builds
the check; row 892 is its first user.

### 3.6 The check

`dev/varka_spec.py`, no JVM, run by the docs job:

- `--check`: every id is unique, its family exists, its sentence has the word `SHALL`, and every
  `Checked by` resolves in both directions; no rule cites a test that runs in no build; a family of
  `coverage.json` has a spec file and the other way round (before part 891d, a family without one
  is printed and does not fail); `families.txt` lists each once.
- `--open` prints the open rules and their count, for the book.
- `--json` prints all specs as one JSON text. Row 881 renders from it, so nobody parses the
  Markdown twice.

### 3.7 How the move is made without losing a row

`coverage.json` is the proof: **after every part it is the same, byte for byte**, and so are the
tables of `docs/sql-varka.md`. `dev/varka_spec.py --move <family>...` writes the row files from
`coverage.json` and from the Scala text: the domain's source gives the name for the braces. What it
cannot translate it lists, and the builder writes those by hand. The command is deleted in the last
part. A family moves whole, and its Scala lines go in the same pull request.

### 3.8 What is deliberately unchanged

`coverage.json`, all its readers, and what the suite computes from the compiler: the classes,
casts, operands, switches and math cells. No emitted byte, no op count. No rule is invented: part
891e writes down what the code and its tests hold today. The task plans keep their place.

## 4. Files

| file | what |
|---|---|
| `dev/varka_spec.py` | 3.6, 3.7, with `--self-test` and `--help` |
| `sql/varka/specs/` | 3.1, with a `README.md` of one page on the form |
| `VarkaSpecNames.scala` | 3.3 |
| `VarkaRowFiles.java`, `dev/varka_rows.py` | the three keys; the order by `after` |
| `VarkaCoverageSuite.scala` | reads the files; its rows go, family by family |
| `sql/varka/ADDING_AN_EXPRESSION.md` (step 7), `ADDING_A_TYPE.md` | a row is a file |

Hand-kept lists: `sql/varka/.agents/tools.md`; `MAP.md`; the paths of `sql/varka/specs/` in
`dev/sparktestsupport/modules.py` (the catalyst tests do not read them, the docs job does);
`dev/varka_regen_inputs.py`, which decides from a changed path whether a regeneration is owed;
`dev/varka_fanout.py` and `dev/varka_new_lane.py`, which name the suite as the place of a row; the
docs job of `build_and_test.yml`.

## 5. Tests, and what each is for

1. `varka_spec.py --self-test`, each on a small planted tree: an id used twice; a rule without a
   check; a cited test that does not exist, or whose comment lacks the id; an id in a comment that
   no spec has; an opt-in test; a change folder whose task is done. *Each must fail, with the file
   and the line.*
2. `VarkaRowFilesSuite` (row 653's): the three keys; an `after` that names no row of the family,
   two rows after the same row, and a ring, each refused.
3. `VarkaSpecNamesSuite`: braces with a name, with each kind of argument, with an unknown name,
   with a call inside a call, unclosed.
4. The suite itself: its comparison with `coverage.json` is the test of the move. The regeneration
   must leave no difference in `git diff`; the pull request's text shows the command and its empty
   output.
5. The suite's tests on domains (`:3439`) and on `verified` (`:4198`) run unchanged over the files.

## 6. The measurement

None of speed. Three counts go into section 9 after each part: rows in files, rows in Scala, open
rules. The time of the suite and of the docs job's step is read from the runs before and after.

### 6.1 Predictions, registered before the run

1. `--move` translates nine of ten rows. The rest are domains by helpers over other helpers.
2. Reading 1,534 small files, or what there are by then, adds under five seconds to a test JVM.
3. Part 891e finds at least three rules that nobody has written down and no test names. They become
   open rules, and each gets a row or a test.

## 7. Risks

1. *Every branch in flight edits the suite.* So no expression work may be open while 891c and 891d
   run; the lead says when (`PLAN.md` section 4).
2. *A note or a domain changes by a blank.* The byte comparison shows it.
3. *The rules become noise.* A rule that repeats a row file's line is deleted in review. A family
   whose rows say everything has a spec with text and no rules, and that is allowed.
4. *The comment with the id stays when the test's body changes.* No tool sees that. It is why the
   planted fault of 3.4 is asked for.

## 8. Sequencing

It waits for 880 and for the close of milestone 11.

**Check again before you start:** (1) row 653's part E is merged (`VarkaRowFiles.parseRow` exists).
If it was dropped, build its section 4.6 first, as part 891a0; (2) the three records a row has are
where row 653's part B puts them; (3) milestones 10 and 11 add families and columns: count again
with `coverage.json`; (4) row 877 may have changed how the suite builds a tree; (5) in which folder
the open rows of a milestone stand, for `open: row <n>`.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-891] Check that every rule of a spec is tested`; `varka-891a-spec-check`, from `master` | 700 |
| b | `[VARKA-891] Read coverage rows with constants and built trees from files`; `varka-891b-row-keys`, from `master` after 891a merged | 800 |
| c1 | `[VARKA-891] Move the date and interval rows into files`; `varka-891c1-date-rows`, after the one before | 600 |
| c2 | `[VARKA-891] Move the timestamp rows into files`; `varka-891c2-timestamp-rows`, after c1 | 550 |
| c3 | `[VARKA-891] Move the whole number rows into files`; `varka-891c3-integer-rows`, after c2 | 600 |
| c4 | `[VARKA-891] Move the floating point and math rows into files`; `varka-891c4-math-rows`, after c3 | 650 |
| c5 | `[VARKA-891] Move the decimal rows into files`; `varka-891c5-decimal-rows`, after c4 | 870 |
| d | `[VARKA-891] Move the last coverage rows, and drop the Scala table`; `varka-891d-last-rows`, after c5 | 700 |
| e | `[VARKA-891] Write the rules of the deep set's families`; `varka-891e-rules`, after 891d | 900 |

- **a**: `varka_spec.py` without `--move`, the `README.md` of the form, and one spec,
  `time-arithmetic`, with its real rules.
- **b**: the keys, `VarkaSpecNames`, `--move`, and `Time arithmetic` moved as the first family.
- **c, d**: the size counts removed lines too, about 3,070 in all on 2 January 2027, and a spec
  file of about five lines for each family, empty but true; `.row` files count nothing
  (`dev/varka_msg_check.py:260`). By the lines of each family on that day: c1 takes days, calendar
  fields, intervals, `TIMESTAMP_NTZ` and the rest of TIME; c2 `TIMESTAMP` and the nanosecond
  timestamps; c3 whole numbers and their conversions; c4 floating point, rounding and math; c5
  decimals; d conditions and the rest.
- **Before c1 starts the lines are counted again**, since batches still add rows. A part that comes
  out above 900 gives a family to the next, or is divided.
- **e**: the rules of the families that the deep set of `PLAN.md` 2.2 touches. Row 885 fixes that
  set; if it has not yet, take the seven expressions of `VARKA-880.md` 3.3.

## 9. Outcome

Not started.
