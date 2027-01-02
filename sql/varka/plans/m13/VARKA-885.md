# VARKA-885: The texts of the deep set

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled or run for this
plan.* `BOOK` is `sql/varka/book`. The deep set is the table of `VARKA-882.md` 3.1, 21 rows.

## 1. Where this came from

Row F of `PLAN.md`; its 2.2 says why: "Pages that all look alike teach nothing. That is why the
text by hand goes to a few."

**Done when** each expression of the deep set has a text by hand on why its kernel looks as it
does, and each number in it traces to a committed file.

## 2. The admission check, done

1. **The reasons are written down**, in the plans of the tasks that built the kernels, among much
   else. 3.3 lists which plan to read for each row. Their titles were read for this plan, and not
   each section: step 1 of a text is to find the reason there.
2. **Some reasons are out of date.** `WALKTHROUGH.md` showed it: its code is older than today's
   compiler. A plan is a record of its day. So a reason is checked against today's record (882)
   before it is written.
3. **The generated page has places for it.** 881's page says what, 882's shows the code. Neither
   says why.
4. **Numbers**: `dev/varka_quote_check.py` holds a quoted time to a results file. Counts of
   instructions or nodes are not times, and it does not see them. 3.2 takes them from the records.
5. **Notes that a stranger cannot read.** 881c2 lists, in section 9 of `VARKA-881.md`, the rows
   whose note is full of task numbers and class names.

## 3. The design

### 3.1 A text

`BOOK/deep/<slug>/why.md`, 250 to 500 words, shown on the row's own page after the answer. Five
parts, each with a fixed heading, so that readers learn where to look:

1. **The plain way.** What Spark does for a row, in one or two sentences.
2. **The idea.** What Varka does for eight rows at once, and the one trick that makes it possible.
   For `year(d)`, not each formula but that a date's year comes from multiplications without a
   division.
3. **Why not the obvious way.** The form that one would write first, and what is wrong with it:
   slower, by a measurement that is cited, or wrong, by a value that is given.
4. **When it gives up.** What the domain means in words, and what one row outside does to a batch.
   If it never declines: why it need not.
5. **Where to see it.** Two or three links into levels 5 to 7 with what to look at: "the one
   division in the loop".

The reader is that of `VARKA-884.md` 3.1, and its rules on words hold.

### 3.2 Facts are fetched and not typed

A text may hold names in double braces, which `varka_book.py build` fills:

| name | value | from |
| :--- | :--- | :--- |
| `{{domain}}` | the domain | the row's record |
| `{{ir}}` | the line of the IR | the `ir` record |
| `{{ir <host>}}` | the same as a session on that host has it, where it differs: `sin(x)` | `forms.json` of 882 |
| `{{count <host> <mnemonic>}}` | how often an instruction stands in the hot loop | the record of 882 for that host |
| `{{lanes <host>}}` | the lanes of the kernel there | the same |
| `{{time <width> <consumer>}}` | both times and the ratio | 881, 3.5 |

An unknown name, a host that declined, or a count of zero fails the build: a text that speaks of an
instruction that is gone must not be shown. Any other digit in a text is a finding of `build`,
unless it is in code, in a link, part of a type's name, or followed by a footnote `[source: <path>
"<key>"]`. The key is a fixed text that stands on exactly one line of that file, such as a
benchmark case's name; that line must hold the number as a whole token, so 12 is not found in 312
or 12.5. In a JSON file the key is a list of keys, `["lanes", "16", "coverage", "hour(t)"]`, itself
written as JSON, and the value there must equal the number. A path with dots would break on a SQL
text such as `sin(x) < 0.5D`. No line numbers, since they move. "The file holds the digits
somewhere" would pass for almost any number. So "each number traces to a committed file" is a
check.

### 3.3 Where the reasons are

Files are `sql/varka/plans/m*/VARKA-<n>.md`; find one with `git ls-files
'sql/varka/plans/*/VARKA-<n>.md'`.

| rows of the set | read first |
| :--- | :--- |
| `hour(t)` | 102 (8.3), 88, 156, 162, 241 |
| `date_add(d, 3)`, `i + 1` | 63, 379 |
| `year(d)`, `dayofweek(d)` | 26, 48, 53, 149, 240 |
| `add_months(d, i)`, `make_date(2021, i, 1)` | 40, 42, 60 |
| `hour(ltzy)` | the zone rows of milestone 9: `git grep -l VarkaZoneTable -- sql/varka/plans/m9` |
| `l + l2` | 104, 610 |
| the `CASE`, `coalesce(d, d2)` | 333, 45, 11 |
| `d < d2`, `b AND d < d2` | 21, 24, 331 |
| `CAST(i AS BIGINT)`, `CAST(i AS TINYINT)` | 28, 332, 292 |
| `CAST(x AS INT)`, `round(x, 2)` | 343, 344 |
| `sin(x)` | 345, 356, 774 |
| `d18 + d18b`, `d9 * d9b` | 359, 360, 361, 540 |
| `hash(i)` | 337 |

If no plan gives the reason for a form, **say so in the text**: "We do not know of a measurement
against the plain form." A reason is never made up. Each such gap goes into section 9; the lead
decides whether it becomes a task.

### 3.4 How a text is made

1. Read the row's pages of levels 4 to 7 and the plans above. Write the facts with their places in
   a list, which goes into the pull request.
2. Write the text. Run `build`.
3. **A second agent that did not write it** gets the text and the pages, without the plans, and
   answers three questions: What is the trick? Why not the plain way? When does it give up? A wrong
   or missing answer means a new text. It also names each sentence that the pages contradict.
4. `varka_book.py looked deep/<slug>/why.md` (row 883).

### 3.5 Notes, and the walkthrough

- **Notes**: those on 881's list are rewritten in the row files, for a reader of the docs page:
  what the row does that its SQL does not show. A note says no task number. The change moves
  `coverage.json`'s view and the docs table on purpose, and nothing else: section 5, test 4.
- **`WALKTHROUGH.md`** is replaced by a short file under the same name, since `README.md`,
  `CONTRIBUTING.md` and `MAP.md` link to it: the commands that print each form of `hour(t)`, and
  the command that builds its pages, or their address if row 888 has published them. Forms are no
  longer copied into it, which is how it went stale.

### 3.6 What is deliberately unchanged

The specs: a text explains and promises nothing. No rule stands only here; if a text finds a
promise that no spec has, the rule goes into the spec first. The kernels: a text that finds a
better form files it and does not build it. No emitted byte, no op count.

## 4. Files

| file | part | what |
|---|---|---|
| `dev/varka_book.py` | a | 3.2, and `why.md` on a row's page |
| `BOOK/deep/<slug>/why.md`, 21, each with its `why.md.looked.json` | a, b, c | 3.1 |
| `sql/varka/rows/**/*.row` | d | the notes |
| `sql/varka/WALKTHROUGH.md` | d | 3.5 |

Hand-kept lists: `sql/varka/.gitattributes`: row 882 marks the records beside a `why.md` as
generated. The text must not be: part a checks with `git check-attr linguist-generated`, or its
lines do not count and GitHub folds them. The generated records of the changed notes:
`dev/varka_regen_generated.sh`.

## 5. Tests, and what each is for

1. `varka_book.py --self-test`, each by a text made for it: an unknown name in braces; a count of
   zero; a host that declined; a bare number; a footnote to a file that does not exist; a key that
   is not there, and one that stands on two lines; a list of keys through `sin(x) < 0.5D`, which
   must be found; a number that stands in the file but on another line; one that is only a part of
   a longer number; a heading missing or in another order; too few and too many words. Each is
   refused. A good text passes.
2. In the docs job: each row of `deep.tsv` has a `why.md`, from part c on. Until then the missing
   ones are printed and counted.
3. `dev/varka_quote_check.py` reads the texts: part a adds `sql/varka/book/deep/*/why.md` to its
   `DOC_GLOBS`. A wrong time planted in one text and run once shows that it does; the pull request
   has the output.
4. For part d: the view before and after (`varka_rows.py --show coverage`, as in `VARKA-891.md`
   3.7) differs in `note` fields alone. A short Python comparison in the pull request prints the
   fields that differ, and fails on another one or on none.
5. The answers of 3.4, step 3, for each text, in the pull request.

## 6. The measurement

None. If a text needs a number that no file has, the text goes without it. Section 9 gets: how many
texts passed the second reader at once, and the reasons that nobody had written down.

### 6.1 Predictions, registered before the run

1. For at least four of the 21 no plan has a measurement against the plain form.
2. At least two reasons in the plans no longer hold for today's kernel.
3. The second reader sends back every third text.

## 7. Risks

1. *The texts repeat the generated page.* Part 2 and 3 of a text are what it cannot have. A text
   without them is sent back.
2. *A wrong reason is worse than none*, since it is believed. Hence the list of facts with places,
   and the sentence of 3.3.
3. *A kernel changes while the texts are written.* `looked` asks for it after the merge; before it,
   the builder runs `varka_book.py check` after each merge of `master`.
4. *Twenty-one texts by one hand sound alike, or by three differ.* The headings are fixed; 885a's
   seven are read by the lead before b starts.

## 8. Sequencing

Row 885 waits for 882c and for 884a (the words). It also waits for 883b, which brings `looked`, and
for 887a, the questions of the agents' test, **whose file the builder of 885 does not open**. If
883b is late, parts a to c may merge without step 4 of 3.4, and 883b then makes those files, as
`VARKA-883.md` 3.3 says.

**Check again before you start:** (1) the set in `BOOK/deep.tsv`; (2) what milestone 11 changed in
these kernels: section 9 of `VARKA-852.md`, and row 846's outcome; a reason from before it may not
hold; (3) milestone 9's zone kernels as they were merged; (4) 881's list of notes.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-885] Explain why the date and TIME kernels look as they do`; `varka-885a-why-dates`, from `master` | 850 |
| b | `[VARKA-885] Explain why the integer and choice kernels look as they do`; `varka-885b-why-integers`, from `master` after 885a merged | 450 |
| c | `[VARKA-885] Explain why the math and decimal kernels look as they do`; `varka-885c-why-decimals`, from `master` after 885b merged | 450 |
| d | `[VARKA-885] Write coverage notes that a stranger can read`; `varka-885d-notes`, from `master` after 881c2 merged | 400 |

- **a**: the code of 3.2 with its tests, 350 lines, and `hour(t)`, `date_add(d, 3)`, `year(d)`,
  `add_months(d, i)`, `dayofweek(d)`, `make_date(2021, i, 1)`, `hour(ltzy)`.
- **b**: `i + 1`, `l + l2`, the `CASE`, `coalesce(d, d2)`, `d < d2`, `b AND d < d2`, `hash(i)`.
- **c**: the three casts, `round(x, 2)`, `sin(x)`, `d18 + d18b`, `d9 * d9b`. It switches test 2 to
  strict.
- **d**: the notes and `WALKTHROUGH.md`. Nothing in it needs a to c.

## 9. Outcome

Not started.
