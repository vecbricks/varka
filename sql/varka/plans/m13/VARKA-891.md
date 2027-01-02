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
   merged, B to F are not. **Its part B also stops committing `coverage.json`**: git ignores the
   three views from then on, and the tool builds them from one record a row. So `git diff` on that
   file shows nothing and proves nothing (3.7).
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

**The order has one home, the `.row` file.** Today `split` in `dev/varka_rows.py` writes `after`
into the record of a row of the Scala table, and leaves it out of the record of a row that has a
file; `records` then puts such rows last, by slug; and the head's list of families is filled from
rows without a file alone. Moving rows without changing this would shuffle them. So, in part b1:

- `records` takes `after` from the `.row` file where there is one. Two rows after one row, and a
  ring, are findings of `check`, as they are for records.
- `split` writes no `after` for a row with a file, as today, and no longer needs it there.
- the order of families comes from `families.txt`; `split` stops writing `families` into the head
  file.
- `records` still reads the old places, `after` in a record and `families` in the head, where the
  tree has no `.row` file for the row or no `families.txt`. So the new tool can show a revision
  from before the move, which 3.7 needs. Part d removes that.
- `VarkaRowFiles.rows()` gives the rows in the same order, since the suite renders the view from
  them.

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

    #### time-arithmetic/hour-of-day/last-nanosecond
    - WHEN t is 00:59:59.999999999
    - THEN the result is 0

    ### time-arithmetic/count-outside-the-day
    WHEN a count given to `time_from_millis` is outside the day, the kernel SHALL decline the batch.
    Checked by: test VarkaTimeConformanceSuite, "..."

(The second check's test is an example; the builder names the real one.)

- **The id** is `<family>/<a few words>`, in lower case with dashes. It never changes its meaning:
  a rule that is replaced gets a new id.
- **The sentence** is one of EARS's: `WHEN <condition>, the <part> SHALL <response>`, or `The
  <part> SHALL <response>` for what always holds.
- **`Checked by:`**, one or more lines: `test <Suite>, "<start of its name>"`; `proof <file>,
  "<echo>"`; `pin <file>, <row's SQL>` for the files of emitted bytes, width audit and op counts;
  `ir` for a wanted IR (below); or `open: row <n>` for a rule with no check yet.
- **The other direction**: the test or the proof names the id too, in a comment `// spec:
  time-arithmetic/hour-of-day` right above its declaration, or `; spec: ...` above the echo. So who
  changes a test sees the rule. A pin needs none, since its file is generated.
- What a row file says already, a domain above all, is not said again as a rule. The checks for
  rows cover it: the suite's test at `:3439` holds a row's domain to its guard.
- **`Rows:`**, optional, one SQL text a line: the rows that the rule speaks of. Each must be a row
  of `coverage.json`. Without it the rule is the whole family's. Row 881 uses it to choose what a
  row's page shows.
- **A scenario has an id too**, `<the rule's id>/<a word>`, as in
  `time-arithmetic/hour-of-day/last-nanosecond`. **A scenario is what a test names**: each needs at
  least one test with its id in a `// spec:` comment, or a line `Checked by: open: row <n>`. A rule
  with scenarios needs no other check; a rule with neither fails.
- **The wanted IR**, for the rows of the deep set alone (section 3.1 of row 882's plan, which comes
  after this one):

      ### time-arithmetic/hour-compiles-to
      `hour(t)` SHALL compile to `(narrow:INT (divc:3600000000000 col:0:long))`.
      Checked by: ir

  `VarkaSpecIrSuite` compiles the row, as a filter where it is a condition, and compares
  `VarkaVectorIR.canonical` with the text, under the set `avx512` of `VARKA-880.md` 3.5, as row
  881's record does; the page names that host. For `sin(x)` it is the port. Row 881's record of the
  IR is made by the same compile step, so the spec and the record cannot differ while both suites
  are green. Nobody regenerates this text: who changes a lowering changes the spec by hand first.

**What "fails without it" means.** A tool can see that names match. It cannot see that a test would
fail if the rule were broken. So a new rule's author shows that once, by a planted fault, and
writes the fault into the pull request's text. Row 892 tries this out in full.

### 3.5 A change on its way

A change that starts with its spec puts the new text in
`sql/varka/specs/changes/<task>/<family>.md`, with three headings, as OpenSpec has them (Added,
Modified, Removed), each holding whole rules. New row files wait there too, as `<slug>.row`, and
the tools for rows do not read them there, so a form that does not compile yet fails no suite. The
last part of the task moves the text into the family's file and deletes the folder. The check
counts the rules in `changes/` as open, and fails if the folder's task is marked done in its
milestone. This row builds the check; row 892 is its first user.

**Who shows it**: `dev/varka_spec.py --json` lists the open rules and the waiting rows with their
task, and the pages of row 881 show them as "Not yet supported" (`VARKA-881.md` 3.4). The family's
page counts them.

### 3.6 The check

`dev/varka_spec.py`, no JVM, run by the docs job:

- `--check`: every id is unique, its family exists, its sentence has the word `SHALL`, and every
  `Checked by`, `Rows:` and scenario resolves, in both directions where there are two; no rule
  cites a test that runs in no build; a family of `coverage.json` has a spec file and the other way
  round (before part 891d, a family without one is printed and does not fail); `families.txt` lists
  each once.
- `--open` prints the open rules and their count, for the book.
- `--json` prints all specs as one JSON text. Row 881 renders from it, so nobody parses the
  Markdown twice.

### 3.7 How the move is made without losing a row

**The view is the proof, and it is compared with master's.** After every part, on the branch:

    python3 dev/varka_rows.py --show coverage origin/master > /tmp/before.json
    python3 dev/varka_rows.py --show coverage > /tmp/after.json
    cmp /tmp/before.json /tmp/after.json

`--show` builds the view from the records of a revision, or from the disk. Both must hold the same
bytes, and the same for `bytes` and `audit`, since the order of the coverage rows is theirs too.
The records change by design: a moved row's record loses `after`. Three lines of output go into the
pull request's text: the size of `before.json`, of `after.json`, and `cmp`'s exit status. An empty
file is a failure and not a pass. The suite then holds the records to the compiler, as always.

`dev/varka_spec.py --move <family>...` writes the row files from the view and from the Scala text:
the domain's source gives the name for the braces. What it cannot translate it lists, and the
builder writes those by hand. The command is deleted in the last part. A family moves whole, and
its Scala lines go in the same pull request.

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
| `VarkaRowFiles.java` | the three keys, in `parseRow` |
| `dev/varka_rows.py` | `records`, `split`, `check`: the order by `after` and `families.txt` (3.2) |
| `VarkaSpecIrSuite` (catalyst tests, Java) | the wanted IR (3.4) |
| `VarkaCoverageSuite.scala` | reads the files; its rows go, family by family |
| `sql/varka/ADDING_AN_EXPRESSION.md` (step 7), `ADDING_A_TYPE.md` | a row is a file |

Hand-kept lists: `sql/varka/.agents/tools.md`; `MAP.md`; the paths of `sql/varka/specs/` in
`dev/sparktestsupport/modules.py` (the catalyst tests do not read them, the docs job does);
`dev/varka_regen_inputs.py`, which decides from a changed path whether a regeneration is owed;
`dev/varka_fanout.py` and `dev/varka_new_lane.py`, which name the suite as the place of a row; the
docs job of `build_and_test.yml`. There a step `python3 dev/varka_rows.py --views` stands before
the first use of `varka_spec.py --check`, which reads the coverage view: git does not hold it (row
653's part B).

## 5. Tests, and what each is for

1. `varka_spec.py --self-test`, each on a small planted tree: an id used twice; a rule without a
   check; a cited test that does not exist, or whose comment lacks the id; an id in a comment that
   no spec has; an opt-in test; a scenario that no test names; a `Rows:` text that is no row; no
   coverage view on the disk; a change folder whose task is done. *Each must fail, with the file
   and the line.*
2. `VarkaRowFilesSuite` (row 653's): the three keys; an `after` that names no row of the family,
   two rows after the same row, and a ring, each refused.
3. `VarkaSpecNamesSuite`: braces with a name, with each kind of argument, with an unknown name,
   with a call inside a call, unclosed.
4. The comparison of 3.7, in each part that moves rows. Its own test is in `varka_rows.py
   --self-test`: a family of four rows is moved into files and gives the same view; with two
   `after` values exchanged it does not; with one `after` removed `check` names the row.
5. `VarkaSpecIrSuite`; the builder changes one wanted IR, sees it fail, and says so in the pull
   request.
6. The suite's tests on domains (`:3439`) and on `verified` (`:4198`) run unchanged over the files.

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

**Blocked by row 653, parts B and E.** Without B there are no records for `--show` to build a view
from, and without E no row files. If milestone 9 closed without them, stop and tell the lead: they
are built first, by their own plan.

**Check again before you start:** (1) `split` and `records` of `dev/varka_rows.py` still treat
`after` as 3.2 says; (2) the three records a row has are where row 653's part B puts them; (3)
milestones 10 and 11 add families and columns: count again with `coverage.json`; (4) row 877 may
have changed how the suite builds a tree; (5) in which folder the open rows of a milestone stand,
for `open: row <n>`.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-891] Check that every rule of a spec is tested`; `varka-891a-spec-check`, from `master` | 700 |
| b1 | `[VARKA-891] Read coverage rows with constants and built trees from files`; `varka-891b1-row-keys`, from `master` after 891a merged | 850 |
| b2 | `[VARKA-891] Move the TIME rows into files`; `varka-891b2-time-rows`, from `master` after 891b1 merged | 500 |
| c1 | `[VARKA-891] Move the date and interval rows into files`; `varka-891c1-date-rows`, after the one before | 600 |
| c2 | `[VARKA-891] Move the timestamp rows into files`; `varka-891c2-timestamp-rows`, after c1 | 550 |
| c3 | `[VARKA-891] Move the whole number rows into files`; `varka-891c3-integer-rows`, after c2 | 600 |
| c4 | `[VARKA-891] Move the floating point and math rows into files`; `varka-891c4-math-rows`, after c3 | 650 |
| c5 | `[VARKA-891] Move the decimal rows into files`; `varka-891c5-decimal-rows`, after c4 | 870 |
| d | `[VARKA-891] Move the last coverage rows, and drop the Scala table`; `varka-891d-last-rows`, after c5 | 700 |
| e | `[VARKA-891] Write the rules of the deep set's families`; `varka-891e-rules`, after 891d | 900 |

- **a**: `varka_spec.py` without `--move`, the `README.md` of the form, and one spec,
  `time-arithmetic`, with its real rules.
- **b1**: the keys, the order of 3.2, `VarkaSpecNames` with its suite. The helpers' move alone
  counts about 370 lines, since a moved line counts twice.
- **b2**: `--move`, and `Time arithmetic` as the first family, with the proof of 3.7.
- **c, d**: the size counts removed lines too, about 3,070 in all on 2 January 2027, and a spec
  file of about five lines for each family, empty but true; `.row` files count nothing
  (`dev/varka_msg_check.py:260`). By the lines of each family on that day: c1 takes days, calendar
  fields, intervals, `TIMESTAMP_NTZ` and the rest of TIME; c2 `TIMESTAMP` and the nanosecond
  timestamps; c3 whole numbers and their conversions; c4 floating point, rounding and math; c5
  decimals; d conditions and the rest.
- **Before c1 starts the lines are counted again**, since batches still add rows. A part that comes
  out above 900 gives a family to the next, or is divided.
- **e**: the rules of the families that the deep set touches, the wanted IR of its rows, and
  `VarkaSpecIrSuite`. Section 3.1 of row 882's plan lists the set; no code of row 882 is needed. If
  it passes the cap, the suite and the IR go first and the families' rules second.

## 9. Outcome

Not started.
