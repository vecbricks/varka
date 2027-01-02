# VARKA-881: The generator for levels 4 and 5

*Planned on 1 January 2027. Code was read at `d900de4e1a4`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.* `TC` is
`sql/catalyst/src/test/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`, and `BOOK` is
`sql/varka/book`. "The records" are the files under `sql/varka/rows` that row 653 of milestone 9
brings; "the specs" are row 891's.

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
   394 rows have pinned filters that no tool prints (430 on 2 January 2027).
4. **Times by row exist since milestone 9.** `PLAN.md` 2.2 says that the benchmark case of a row is
   unknown. Row 680 changed that: `VarkaNeverSlowerBenchmark` times each row by its SQL, on Spark's
   row path and on Varka, and writes one line a row, `row <sql> <consumer> <form> ...`. At this
   plan's commit its workflow runs, two partial results are in `m9/results/`, and the full
   committed results at 128 and 256 bits are its last part, 680d. So no map from rows to benchmark
   cases is made by hand. Three things to know of its files: a row is named by its `executable`
   text, which differs from `sql` in 14 rows; a line holds the best and the median time **of one
   query over 1,000,000 rows** (`NUM_ROWS`), in ns; and the `run` line has width and CPU but no
   commit, which is in the provenance file beside it.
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
- It is a new kind, `ir`, of `dev/varka_rows.py`, **without a view**: nobody reads all of them as
  one file but this generator, and it reads the folder.

*Why committed*: a pull request that moves a kernel's IR then shows it in words. Today it shows a
changed digest.

**What `dev/varka_rows.py` must learn.** As it is, it would destroy these files: `owned("coverage",
...)` takes every other `.json` of a family for a coverage record, so the next `--split coverage`
would delete them, and `check` would report each as "no row's record". So:

- `SUFFIX` gets `"ir": ".ir.json"`, and `owned` asks for it beside `bytes` and `audit`, before the
  coverage record.
- `--split ir --from FILE` takes `{<sql>: <record>}` and writes one file a row, through
  `split_keyed`'s `place`, which refuses a text that is no row. `ir` is in the list of kinds that
  `--split` accepts and not in `VIEWS`, so `assemble`, `write_views` and `--show` leave it alone.
- `check` wants one `ir` record for every row, in `dump`'s form, and none without a row.
- `move_with_coverage` moves it with its row, as the other two.

**One lane count, and which options.** The bytes suite pins two widths, 4 and 16 lanes of an int.
This record takes **16**, 512 bits, and with it 8 for a long lane, by that suite's own
`emitOptions`, which becomes a helper that both call, here over the set `avx512` of `VARKA-880.md`
3.5. `shape` is the hash under that set without a forced lane count, the one that a user's log
shows on such a host. *Not the emitter's defaults*: they name no machine (`useAVX=-1`), refuse the
conversions between BIGINT and floating point, and no session takes them on an AVX-512 host
(`SQLConf.VARKA_EMIT_USE_AVX`, default -2). Where both admit a row the bytes are the same, which
`VarkaEmittedBytesSuite` already asserts. So a row's page can show an IR where the `bytes` record
says `<declined>`, and a sentence says why. Other hosts have other forms; a row's page names its
host, and row 882's `forms.json` has the others for the deep set.

`VarkaIrRecordsSuite` renders all records and compares each with its file. With
`VARKA_IR_REGEN=true` it writes them: `VarkaRowFiles.write("ir", text)`, which calls `--split ir`.
`dev/varka_regen_generated.sh` gets the step after the coverage step, since a record needs its row.

### 3.2 The dump as a filter

`dev/varka_emit.sh "<condition>" --filter` compiles by `compilePredicate` and prints the same
report. `--asm` with it prints the filter's hot loop. Row 882 needs it for a condition's listing.

### 3.3 The generator

`dev/varka_book.py`, plain Python, no JVM:

    dev/varka_book.py build [--out DIR] [--only FAMILY]   # the pages; target/varka-book by default
    dev/varka_book.py changed --base REV                  # the pages that a change moves
    dev/varka_book.py --self-test

`build` first calls `varka_rows.views()`, which writes the coverage view: git does not hold it
after row 653. It reads: that view, the `ir` records, `dev/varka_spec.py --json`, the results of
3.5, and the style folder of row 880. It writes:

| path | what |
| :--- | :--- |
| `expressions/index.html` | all families, and a field that filters by text, with a script of ours; without scripts it is the whole list |
| `expressions/<family>/index.html` | the family's text and rules from its spec, then its rows; last, under "Not yet supported", the waiting rows and open rules that `varka_spec.py --json` gives, each with its task |
| `expressions/<family>/<slug>.html` | levels 4 and 5 of one row, on one page |
| `expressions/index.json` | SQL, slug and family: what row 886's tool and agents look up |

`<family>` and `<slug>` are `family_slug` and `slug` of `dev/varka_rows.py`, so a page's address
depends on its row alone and stays when others are added.

**No template library.** HTML is made by one small set of functions that escape every text given to
them; raw HTML has its own type and cannot be made by mistake from a string.

**Markdown of a spec is turned into HTML by the package `markdown`**, as the owner chose (section
10); `dev/varka_post_page.py` uses it too. It is published on PyPI by the Python-Markdown project
under the BSD licence. On 1 January 2027 the newest is 3.11.5, which needs Python 3.11 and no other
package. `BOOK/requirements.txt` names one version with the SHA-256 of its file, and the docs job
installs from that with `--require-hashes`; a newer version is a change of its own, with the list
of pages that moved.

- **Its own documentation says that it does not clean its output.** So our rules stand around it,
  in one function `spec_html`. Its two steps that let raw HTML through (`html_block`, `html`) are
  taken out, so a tag in a spec comes out as text.
- **Then the output is read by Python's `html.parser` against a list**: headings, paragraphs,
  lists, code, emphasis, tables and links, with no attribute but a link's `href` and a heading's
  `id`. A link leads to `https:` or to a page of ours. Anything else stops the build with the file
  and the piece. So what a new version lets through is found by the list, and not by a reader.
- **Without the package** `build` says in one line how to install it, and stops. The other commands
  work without it.


### 3.4 What a row's page says

In this order; a part without content is left out, but for those marked *always*.

1. *Always:* the answer in two sentences, by rule: what the row is, whether it fuses, in which
   lane. For `hour(t)`: "`hour(t)` runs as one loop over 64-bit lanes and gives an INT. It never
   declines a batch."
2. **When it declines**: the domain, and the sentence that outside it the batch goes to Spark with
   the same answer. If the domain is one range of one column, a number line.
3. The note, and the rules of the family's spec whose `Rows:` list this row (`VARKA-891.md` 3.4). A
   rule without `Rows:` is the whole family's: it stands on the family's page, and the row's page
   has one link there.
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
   deep set. **Two targets come later**: the overview with row 884 and level 6 with row 882. The
   generator has a list `LATER` of targets that may be missing, these two. A link to one of them is
   written only if the page exists; else its name stands there as text. **`build` itself fails when
   an entry of `LATER` names a page that this run wrote**, and the docs job runs `build` on the
   real tree. So row 882 or 884 cannot bring the page and forget the entry. The self-test shows the
   rule on its small tree, but could not hold it there, since that tree never gets the page.

### 3.5 Times

Row 680's committed results are read by `read_results` of `dev/varka_never_slower.py`, the function
that its verdict uses. Today its `Reading` keeps the status and the ratio and drops the times. 881d
adds the four times to `Reading` (`row_best`, `row_median`, `varka_best`, `varka_median`), filled
in `parse_row`; the verdict does not use them.

- **The key** is the row's `executable`. The page is found by `sql`, so the generator joins by
  `executable` and never by `sql`.
- **The number shown**: for each width and consumer, the median over the JVMs of their median
  times, divided by 1,000,000: "ns a row, for a query over a million rows". The query's fixed cost
  is in it, and the page says so once. The divisor is read from the benchmark's `NUM_ROWS`, and the
  self-test fails if the two differ.
- **The ratio** is the verdict's own median, and not the quotient of the two numbers shown.
- **Commit, CPU and date** come from the provenance file that stands beside the results, its lines
  `commit:`, `cpu:` and `date:`. A results file without one is refused.

Statuses: `declined` and `fallback` have no ratio, and the page says that Spark's code ran. A ratio
under 1 is shown like any other. A row that the results do not have says "Not measured." **A time
is never rounded to look better**: two digits, toward the slower side.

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
| `dev/varka_book.py` | c1, c2 | 3.3, 3.4 |
| `BOOK/requirements.txt`; its line in the docs job of `build_and_test.yml` | c1 | 3.3 |
| `sql/varka/book/nodes.tsv` | c2 | 3.4 |
| `dev/varka_never_slower.py` | d | `Reading` and `parse_row` keep the times (3.5) |

Hand-kept lists: `sql/varka/.agents/tools.md`; `sql/varka/.gitattributes` must mark `.ir.json` as
generated (row 653's pattern `rows/**/*.json` covers it: check with `git check-attr`);
`dev/sparktestsupport/modules.py` for the records and for `sql/varka/book/`; the regeneration table
of `sql/varka/ADDING_AN_EXPRESSION.md`; `dev/varka_rows_demo.py`, which counts a row's records;
`MAP.md`; the docs job.

## 5. Tests, and what each is for

1. `VarkaIrRecordsSuite`: the records equal what the compiler gives. *Fails when a change moves a
   kernel's IR and the records were not made again.* Also: every condition has a `filter` part that
   is no error, and the digests of the methods that the record describes equal those in the row's
   `.bytes.json` at 16 lanes. *So the book and the pinned bytes speak of one kernel.*
2. `varka_rows.py --self-test`: after a split of coverage the `ir` records are still there; a row
   without one, and one without a row, are findings; a family that is renamed takes them along.
3. `varka_book.py --self-test`, on a tree of five rows kept in the tool: a projection, a condition,
   a row that declines, a row without a time, a row with a time under 1. Each has all parts marked
   *always*. An SQL text with `<`, `&` and a quote comes out as text. **What comes out of
   Markdown**: `<img onerror=...>` and `<script>` in a spec come out as text; a link to
   `javascript:` stops the build, and so does a tag outside the list, planted by putting
   `html_block` back. `BOOK/requirements.txt` has one version and its digest, and the version that
   runs is that one. A kind of node without a sentence fails. A rule with `Rows:` stands on those
   rows' pages and on no other. A waiting row stands under "Not yet supported". One of the five
   rows has an `executable` that differs from its `sql`, and gets its time. A results file without
   provenance is refused.
4. In the same: no page names an outside address but in a link to click on (`VARKA-880.md` 5, test
   3, over every page); every link of every page leads to a file that was written (a target of
   `LATER` has no link, see 3.4), and each page is reached from the index by links alone.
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
   and class names. They are listed for row 885 (8, part c2), and not rewritten here.

## 7. Risks

1. *Over 1,500 pages look alike and teach nothing* (`PLAN.md` 2.2; 1,534 rows on 2 January 2027).
   They are a reference that is looked up; the deep set teaches. The index puts the deep set first.
2. *Records of the IR move with every rule of the compiler*, and two branches conflict. One file a
   row keeps that small, and a regeneration settles it. If milestones after 13 change the IR often,
   the lead may decide to keep the records out of git, and then the docs job makes them.
3. *The times get old.* Each names its commit and date; row 883 decides after how long a page says
   that its time is old.
4. *The results of 680d hold few rows*, for instance only the slow ones. Then most pages say "Not
   measured", and the lead is asked for one full run.
5. *The book cannot be built without a package of others.* If PyPI does not answer, the docs job
   fails, and nothing of ours is wrong. A fault in the package is a fault in our pages until it is
   raised; the list of 3.3 is what stands between.

## 8. Sequencing

It waits for 880, for the page's style, and for 891's part d, after which the specs hold all rows.
Parts a and b need neither. Part a may start at once after milestone 11.

**Part b is blocked by row 653's part B**, which makes the folder of records and has
`dev/varka_rows.py` write it. Without it, stop and tell the lead.

**Check again before you start:** (1) `owned`, `split_keyed` and `check` of `dev/varka_rows.py` are
as 3.1 says; (2) row 680 is done: where its full results are and what their lines hold; (3) the
text form of the IR after row 828, and the line map after row 830; (4) whether row 846's graph is
on by default: the record is of the IR that is emitted, after it; (5) milestone 10 added `GROUP
BY`: if aggregates are rows of `coverage.json` with a form of their own, a third part beside
`projection` and `filter` is needed, so tell the lead; (6) the JSON that `dev/varka_spec.py`
prints; (7) the docs job's Python, which the chosen version of `markdown` must accept.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-881] Print the kernel of a condition as a filter`; `varka-881a-filter-dump`, from `master` | 450 |
| b | `[VARKA-881] Record the IR of every coverage row`; `varka-881b-ir-records`, from `master` after 881a merged | 600 |
| c1 | `[VARKA-881] Make the book's index and its family pages`; `varka-881c1-book-index`, from `master` after 891d merged | 700 |
| c2 | `[VARKA-881] Make a page for every expression`; `varka-881c2-book-pages`, from `master` after 881b and 881c1 merged | 750 |
| d | `[VARKA-881] Show each expression's measured time on its page`; `varka-881d-book-times`, from `master` after 881c2 merged | 450 |

- **a** moves the report into a class of its own first, in a commit that changes no output.
- **b** runs the regeneration on GitHub, never by hand-written records.
- **c1**: the functions that make HTML, `spec_html` with its list, `BOOK/requirements.txt`, the
  index, the family pages, `LATER`, tests 3 and 4 for them, the step of the docs job.
- **c2**: a row's page, `nodes.tsv`, the tree and the number line. It shows "Not measured."
  everywhere; d fills it. It also lists in section 9 the SQL of each row whose note names a
  `VARKA-<n>`, a class of ours or a word of the glossary in `docs/sql-varka.md`; a small script
  finds them. Row 885 rewrites those notes.

## 9. Outcome

Not started.

## 10. A question for the owner

**May CI install the Python package `markdown` to build the book?** (a) *No: our own 60 lines, for
the few forms that a spec has.* Nothing to approve or to update; a form that we forgot must be
added. Recommended. (b) Yes: all of Markdown works, and a package of others is part of the build.

**Answer (1 January 2027): (b), against the recommendation.** One version is named with its digest,
and the rules of the pages are checked by test (3.3).
