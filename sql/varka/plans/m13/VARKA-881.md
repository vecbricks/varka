# VARKA-881: The generator for levels 4 and 5

*Planned on 1 January 2027. Code was read at `d900de4e1a4`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.* `TC` is
`sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`. "The records"
are the files under `sql/varka/rows` that row 653 of milestone 9 brings; "the specs" are row 891's.

## 1. Where this came from

Row B of `PLAN.md`: levels 4 and 5 (its 2.1) for every row of `coverage.json` (its 2.2). It is also
step 1 of item 159 in `m10/SCOPE.md`, the recorded gallery: "made by a script from `VarkaEmitDump`,
`javap` and the proofs, with no server".

**Done when** one command makes the pages of levels 4 and 5 for every row of `coverage.json`, a
condition's as a filter too, from the spec files, the records, the proofs and the results; and each
page says what verified it and what timed it, or that nothing did.

## 2. The admission check, done

1. **What a page needs is there, but for two things.** `coverage.json` gives SQL, family, form,
   note, domain, Catalyst classes, switches and what verified the row. Missing are its IR and its
   time.
2. **No committed file holds the IR of a row.** `emitted_bytes.json` has digests of methods and
   `width_audit.json` has refusals. `VarkaEmitDump` prints the IR, for one class at a time.
3. **A condition as a filter is a different kernel.** `VarkaEmitDump.main` calls `compilePartial`,
   a projection, alone. A filter goes through `VarkaExpressionCompiler.compilePredicate` (`:251`).
   `VarkaEmittedBytesSuite` already takes that way for a row whose form is `predicate` (`:229`), so
   394 rows have pinned filters that no tool prints.
4. **Times by row exist since milestone 9.** `PLAN.md` 2.2 says that the benchmark case of a row is
   unknown. Row 680 changed that: `VarkaNeverSlowerBenchmark` times each row by its SQL, on Spark's
   row path and on Varka, and writes one line a row, `row <sql> <consumer> <form> ...`. At this
   plan's commit its workflow runs, two partial results are in `m9/results/`, and the full
   committed results at 128 and 256 bits are its last part, 680d. So no map from rows to benchmark
   cases is made by hand.
5. **What verified a row is a name, not a proof's result.** `verified` is one of six kinds: 1,022
   rows differential, 107 a proof, 52 rendered, 32 refinement, 31 exhaustive, 24 owed. The suite
   checks that the name exists (`VarkaCoverageSuite.scala:4198`), and the build runs the proofs.
6. **Two sets of pages must not appear**: `docs/sql-varka.md` has a table of all rows, rendered
   from the same file. It stays, and links to the book (3.6).

## 3. The design

### 3.1 The fourth record of a row

Row 653 gives a row three generated files. This row adds `sql/varka/rows/<family>/<slug>.ir.json`:

    { "sql": "hour(t)",
      "projection": { "ir": "(narrow:INT (divc:3600000000000 col:0:long))", "shape": "<hash>",
                      "inputs": ["t"], "literals": [], "zones": [],
                      "nodes": [ {"line": 1, "text": "col:0:long", "children": []}, ... ],
                      "methods": [ {"name": "loopDense0", "bytes": 194, "ops": {...}} ] },
      "filter": null }

- A condition has both parts, `projection` and `filter`. Where one declines, its value is
  `{"declined": "<the reason>"}`.
- `ir` is the tree that the compile step made. `nodes` is the class's own line map with the edges:
  for decimals the emitter rewrites the tree first, so the two differ there, and the page says so.
  Row 889 draws and marks the tree from it.
- The `bytes` and `ops` are those of `VarkaEmitDump`'s table. `VarkaEmitDump` and the suite below
  share one class for it, `TC/VarkaEmitReport.java`, taken out of the dump.
- It is a new KIND, `ir`, of `dev/varka_rows.py`, **without a view**: nobody reads all of them as
  one file but this generator, and it reads the folder.

*Why committed*: a pull request that moves a kernel's IR then shows it in words. Today it shows a
changed digest.

`VarkaIrRecordsSuite` renders the records and compares them, as `VarkaEmittedBytesSuite` does with
its file: same resolving, same lanes, `VARKA_IR_REGEN=true` to write. The IR does not depend on the
host; the shape is taken at the lane count that the bytes suite pins.
`dev/varka_regen_generated.sh` gets the step.

### 3.2 The dump as a filter

`dev/varka_emit.sh "<condition>" --filter` compiles by `compilePredicate` and prints the same
report. `--asm` with it prints the filter's hot loop. Row 882 needs it for a condition's listing.

### 3.3 The generator

`dev/varka_book.py`, plain Python, no JVM:

    dev/varka_book.py build [--out DIR] [--only FAMILY]   # the pages; target/varka-book by default
    dev/varka_book.py changed --base REV                  # the pages that a change moves
    dev/varka_book.py --self-test

It reads: the coverage view (`varka_rows.views`), the `ir` records, `dev/varka_spec.py --json`, the
results of 3.5, and the style folder of row 880. It writes:

| path | what |
| :--- | :--- |
| `expressions/index.html` | all families, and a field that filters by text, with a script of ours; without scripts it is the whole list |
| `expressions/<family>/index.html` | the family's text and rules from its spec, then its rows |
| `expressions/<family>/<slug>.html` | levels 4 and 5 of one row, on one page |
| `expressions/index.json` | SQL, slug and family: what row 886's tool and agents look up |

`<family>` and `<slug>` are `family_slug` and `slug` of `dev/varka_rows.py`, so a page's address
depends on its row alone and stays when others are added.

**No template library.** HTML is made by one small set of functions that escape every text given to
them; raw HTML has its own type and cannot be made by mistake from a string. Markdown of a spec is
turned into HTML by about 60 lines of our own, for what a spec may hold: headings, paragraphs,
lists, code, links. Anything else, raw HTML too, is refused with its line. *Why not the package
`markdown`*, which `dev/varka_post_page.py` uses on the lead's machine: CI would have to install
it, and a third-party tool there needs the owner's word (section 10).

### 3.4 What a row's page says

In this order; a part without content is left out, but for those marked *always*.

1. *Always:* the answer in two sentences, by rule: what the row is, whether it fuses, in which
   lane. For `hour(t)`: "`hour(t)` runs as one loop over 64-bit lanes and gives an INT. It never
   declines a batch."
2. **When it declines**: the domain, and the sentence that outside it the batch goes to Spark with
   the same answer. If the domain is one range of one column, a number line.
3. The note, and the family's rules that name this row.
4. *Always:* **What shows that it is right**: the kind of `verified` in words that a reader without
   our terms understands, with a link to the proof file, the statement's name or the test. For
   `differential`: "Compared with Spark on random rows, and not proved." For `owed`: what is
   missing.
5. *Always:* **How fast**: 3.5, or "Not measured."
6. *Always:* **The IR**: the line, the tree with one sentence for each kind of node, and for a
   condition the projection and the filter beside each other. The sentences are in
   `sql/varka/book/nodes.tsv`, one line a kind, by hand. A kind without a line fails the build.
7. The methods, with their sizes; which switch turns the family off; how to print all this oneself.
8. *Always:* links up, to the family and the overview, and down, to level 6 if the row is in the
   deep set. Until row 882 merges there is no link down, and the self-test knows that.

### 3.5 Times

Row 680's committed results, one file a width and JVM, are read by the same function that its
verdict uses (`dev/varka_never_slower.py`), so the book and the gate never disagree. For each width
a page shows Spark's time a row, Varka's, and the ratio, for both consumers, and names file, CPU
and commit. Statuses:

- `declined` and `fallback`: no ratio; the page says that Spark's code ran.
- a ratio under 1: shown like any other. Nothing is hidden.
- a row the results do not have: "Not measured."

**A time is never rounded to look better**: two digits, toward the slower side.

### 3.6 Where the pages go

The command writes to `target/`. Publishing them on `vecbricks.github.io/varka/` is one copy into
that site's repository, which is the lead's, with the owner's word. Until milestone 13 closes the
pages carry a line "in work", and the site's index does not link them. In `docs/sql-varka.md` the
table of rows gets one sentence with the book's address, in the part written by hand, when they are
public.

CI builds all pages in the docs job, as a check, and keeps them as an artifact for seven days, so
that a reviewer can look. `changed` prints the list of moved pages into the job's summary. Row 883
adds the checks of G3 on top.

### 3.7 What is deliberately unchanged

The emitter, every emitted byte, `coverage.json` and its readers. Assembly, class listings and
links to sources are row 882's; the steps and marks row 889's; the overview row 884's. Texts by
hand on why a kernel looks as it does are row 885's: a generated page does not pretend to have one.
No op count changes.

## 4. Files

| file | part | what |
|---|---|---|
| `TC/VarkaEmitReport.java`, `TC/VarkaEmitDump.java`, `dev/varka_emit.sh` | a | 3.2 and the shared report |
| `VarkaIrRecordsSuite` (catalyst tests, Java), `dev/varka_rows.py`, `dev/varka_regen_generated.sh`, `dev/varka_regen_inputs.py` | b | 3.1 |
| `sql/varka/rows/**/*.ir.json` | b | generated, not counted |
| `dev/varka_book.py`, `sql/varka/book/nodes.tsv` | c | 3.3, 3.4 |
| `dev/varka_never_slower.py` | d | its reader of results as a function that others can call |

Hand-kept lists: `sql/varka/.agents/tools.md`; `sql/varka/.gitattributes` must mark `.ir.json` as
generated (row 653's pattern `rows/**/*.json` covers it: check with `git check-attr`);
`dev/sparktestsupport/modules.py` for the records and for `sql/varka/book/`; the regeneration table
of `sql/varka/ADDING_AN_EXPRESSION.md`; `dev/varka_rows_demo.py`, which counts a row's records;
`MAP.md`; the docs job.

## 5. Tests, and what each is for

1. `VarkaIrRecordsSuite`: the records equal what the compiler gives. *Fails when a change moves a
   kernel's IR and the records were not made again.* Also: every condition has a `filter` part that
   is no error, and the shape hash of a part equals that of the class that the bytes suite emits.
   *So the book and the pinned bytes speak of one kernel.*
2. `varka_rows.py --check`: a row without its `ir` record, and a record without its row, fail.
3. `varka_book.py --self-test`, on a tree of five rows kept in the tool: a projection, a condition,
   a row that declines, a row without a time, a row with a time under 1. Each has all parts marked
   *always*. An SQL text with `<`, `&` and a quote comes out as text. Raw HTML in a spec is
   refused. A kind of node without a sentence fails.
4. In the same: every link of every page leads to a file that was written, and each page is reached
   from the index by links alone.
5. In the docs job: the whole book builds, and the number of pages of rows equals the number of
   rows.
6. By hand, in the pull request's text: three pages read by somebody who did not build them.

## 6. The measurement

Two numbers for section 9: the time of `build` and the size of all pages, from the docs job's log.
The suite's time is read beside the one of `VarkaEmittedBytesSuite`, which emits the same classes.

### 6.1 Predictions, registered before the run

1. The book builds in under 60 seconds and takes under 60 MB.
2. The new suite takes less time than `VarkaEmittedBytesSuite`, which emits each class at two lane
   counts and adds fuzzed shapes.
3. At least ten rows turn out to have a note that a stranger cannot read, full of our task numbers
   and class names. They are listed for row 885, and not rewritten here.

## 7. Risks

1. *1,268 pages look alike and teach nothing* (`PLAN.md` 2.2). They are a reference that is looked
   up; the deep set teaches. The index puts the deep set first.
2. *Records of the IR move with every rule of the compiler*, and two branches conflict. One file a
   row keeps that small, and a regeneration settles it. If milestones after 13 change the IR often,
   the lead may decide to keep the records out of git, and then the docs job makes them.
3. *The times get old.* Each names its commit and date; row 883 decides after how long a page says
   that its time is old.
4. *The results of 680d hold few rows*, for instance only the slow ones. Then most pages say "Not
   measured", and the lead is asked for one full run.

## 8. Sequencing

It waits for 880, for the page's style, and for 891's part d, after which the specs hold all rows.
Parts a and b need neither and may start at once after milestone 11.

**Check again before you start:** (1) row 653's parts B and E are merged: the records stand under
`sql/varka/rows`, and `dev/varka_rows.py` knows kinds; (2) row 680 is done: where its full results
are and what their lines hold; (3) the text form of the IR after row 828, and the line map after
row 830; (4) whether row 846's graph is on by default: the record is of the IR that is emitted,
after it; (5) milestone 10 added `GROUP BY`: if aggregates are rows of `coverage.json` with a form
of their own, a third part beside `projection` and `filter` is needed, so tell the lead; (6) the
JSON that `dev/varka_spec.py` prints.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-881] Print the kernel of a condition as a filter`; `varka-881a-filter-dump`, from `master` | 450 |
| b | `[VARKA-881] Record the IR of every coverage row`; `varka-881b-ir-records`, from `master` after 881a merged | 600 |
| c | `[VARKA-881] Make a page for every expression`; `varka-881c-book-pages`, from `master` after 881b and 891d merged | 950 |
| d | `[VARKA-881] Show each expression's measured time on its page`; `varka-881d-book-times`, from `master` after 881c merged | 400 |

- **a** moves the report into a class of its own first, in a commit that changes no output.
- **b** runs the regeneration on GitHub, never by hand-written records.
- **c** shows "Not measured." everywhere; d fills it.

## 9. Outcome

Not started.

## 10. A question for the owner

**May CI install the Python package `markdown` to build the book?** (a) *No: our own 60 lines, for
the few forms that a spec has.* Nothing to approve or to update; a form that we forgot must be
added. Recommended, and assumed here. (b) Yes: all of Markdown works, and a package of others is
part of the build.
