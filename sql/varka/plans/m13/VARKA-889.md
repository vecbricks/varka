# VARKA-889: The interactive page: steps, marks and comparison

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled or run for this
plan.* `BOOK` is `sql/varka/book`. The deep set is the table of `VARKA-882.md` 3.1; `varka_book.py`
is `VARKA-881.md` 3.3; the links are `VARKA-893.md` 3.4.

## 1. Where this came from

Row J of `PLAN.md`: points 1, 2 and 4 of its 2.5, for goal G6.

**Done when** a reader steps through each expression of the deep set, sees the same part marked in
every form, and compares two widths or Varka with Spark, with no server.

## 2. The admission check, done

1. **Every form is recorded by then.** `BOOK/deep/<slug>/` (row 882) holds `links-<host>.json`,
   with Spark's two trees, Spark's Java, the IR's nodes, the bytecode of each method with its node,
   and one marked listing for each host.
2. **The key of all marks exists**: the number of an IR node, which is the line number that the
   emitter writes (`EM/VarkaVectorWalk.java:129`). SQL, IR, bytecode and assembly carry it.
3. **A host may have a form of its own.** On AVX2 the class of `hour(t)` is another one, and
   `sin(x)` has another IR on AVX2 and Arm (`VARKA-882.md` section 2, point 6). Node numbers belong
   to a form.
4. **Two forms did not carry it.** In `VARKA-893.md` 3.4 Spark's trees were plain text. I changed
   that plan in this commit: each line of a tree now has its place in the SQL, by the recorder of
   its 3.1. So a tree is marked by place. Spark's Java has no such link, and its page says so
   (3.3).
5. **The trial page of row 880 showed the format** for one expression. Its script is under 200
   lines and was deleted by 882c; its outcome says what readers and the owner said about it.
6. **Tools for a test in a browser are there.** GitHub's Linux image has Chrome:
   `dev/free_disk_space:56` removes it to save space. `build_and_test.yml:2700` sets up Node for
   Spark's UI tests. Neither has to be added to the project.

## 3. The design

### 3.1 One page an expression

`varka_book.py build` writes `play/<slug>.html` for each row of `BOOK/deep.tsv`, and
`play/index.html`, which lists them with what each shows. The row's page (881) links to it, "Step
through it", and it links back. It holds no text that stands on another page; it links to levels 4
to 7.

All forms are in the HTML, in order, each in a `<section>`:

| step | form | from | what the sentence says |
| ---: | :--- | :--- | :--- |
| 1 | SQL | the row | what the reader sees in a query |
| 2 | Spark's tree | `spark.analyzed` | the types that Spark chose, and the casts it put in |
| 3 | the tree that Varka gets | `spark.compiled` | what Spark's optimizer replaced |
| 4 | the IR | `nodes` | how many steps, in which lane, and the first guard |
| 5 | the lowered IR, for decimals alone | `nodes`, and the `ir` record of 881 | which node became which |
| 6 | the bytecode of the shown method | `methods` | how many instructions a step has |
| 7 | the assembly | the host's listing | how many are vector instructions, and the share that leads back |

**One host at a time.** Steps 1 to 3 are the same for all. Steps 4 to 7 are written once a form,
`data-form="avx512"`, and a switch over the steps chooses the host; AVX-512 is first. So the
listing of a host never stands beside the IR of another. Where the forms of two hosts are equal,
one section serves both and names them.

**The sentences.** Each step has one or two, made by rule from the recorded data, with the numbers
in them counted and not typed. The patterns are in `BOOK/steps.tsv`, one line a step and case. Step
3 says "nothing changed" if the two trees are equal. Each node of the IR has its own sentence from
`nodes.tsv` (881, 3.4), shown when the node is marked. The reasons for a form are row 885's text;
the page links to it once it exists.

**Where the two IRs differ.** For a decimal, `nodes` are the emitter's, and 881's record has the
tree of the compile step. Step 4 shows the record's tree then, and step 5 the nodes. An arrow from
old to new comes from `origins` (893, 3.1), which the links hold as `"from"` on a node.

### 3.2 The marks

Everything that belongs to a node carries `data-node="2 5"`. What belongs to a place of the SQL,
but to no node, carries `data-at="0 7"`: the lines of Spark's trees. The script turns a chosen
thing into a set of nodes and a place, and marks:

- each part that shares a node, **strongly** if the node was made from it ("own"), **weakly** if
  only inside it;
- each line of a tree whose place is the chosen one or lies inside it;
- each instruction of the assembly, with its sign for "own" or "next" from row 880's key.

A mark is a class with a border and a background, never a colour alone. **A line under the page's
head says it in words**: "`divc:3600000000000`: `hour(t)` in the SQL, 3 instructions of the class,
1 of the CPU". It is a live region, so a screen reader says it too. What has no node says "not
known" there.

**Without a choice the whole mapping is there too**: each instruction has the number of its node in
the margin, as text, and each part of the SQL has its numbers below it: a part lies inside another,
so there is one line of numbers for each depth, the outermost last. So it stands on paper and
without scripts, and needs no colour. An instruction with several nodes shows the first number and
a plus.

### 3.3 Steps, comparison, and the address

- **Pointing marks and never scrolls.** A click or Enter keeps the mark until Escape or another
  click; it does not go away by itself. If marked parts lie outside of what is seen, the line under
  the head says so, "12 instructions, 9 further down", and a button goes to the next one. In
  `sin(x)` the marks would be of little use without it.
- **Steps.** With the script, one step shows, with "down" and "up" and a list of all. "All" shows
  them under each other, as without the script.
- **Two widths.** The listings of two hosts beside each other, chosen by two buttons. The same node
  is marked in both if the hosts share a form; else a node is marked where its text and its place
  in the SQL are equal, and a sentence says that the two kernels differ and why. A host where the
  kernel is declined shows the reason in its column.
- **Varka beside Spark.** The IR and the hot loop on the left, Spark's Java on the right. The Java
  cannot be marked, and a sentence says so and what to look for: one row at a time, and the null
  check before each step.
- On a phone the columns stand below each other.
- **The address** holds the state behind the `#`: `#step=7&node=2&with=avx2,avx512`. So a text can
  link to one instruction. A state that does not fit the page, such as a node that is gone, falls
  back to the page's start and says so.

### 3.4 The script

Two files in `BOOK/style/`, ours, without a library:

- `play_state.js`, about 200 lines, **touches no page**: it takes the state and a list of parts and
  returns which are shown and marked, and the sentence. So Node can test it.
- `play.js`, about 150 lines: reads the parts from the page, calls the first file, sets classes.
  Mouse, touch, and keys: the arrows move inside a form, Tab moves between forms, Escape clears.

Both are written into the page by `build`. The page makes no request, so it opens from a folder
too.

### 3.5 What is deliberately unchanged

The records, the pages of levels 4 to 7, the emitter, every emitted byte. Values are row 890's, a
typed expression is row 886's. No op count changes.

## 4. Files

| file | part | what |
|---|---|---|
| `dev/varka_book_play.py`, called by `varka_book.py build` | a | 3.1, the sections and parts |
| `BOOK/steps.tsv` | a | the patterns |
| `BOOK/style/play_state.js`, `play.js` | b, c | 3.4 |
| `BOOK/style/` (the CSS file of row 880) | a, b, c | marks, columns |
| `dev/varka_book_play_test.mjs` | b, c | the tests in Node and Chrome |

Hand-kept lists: `dev/.rat-excludes` is not needed, since `.js`, `.mjs` and `.css` take a licence
comment; `sql/varka/.agents/tools.md`; the docs job of `build_and_test.yml`, a step for the two
tests, with the pinned `setup-node` that the UI job uses.

## 5. Tests, and what each is for

1. `varka_book_play.py --self-test`, on two rows of real records, `hour(t)` and a decimal: seven
   steps for the decimal and six for the other; each sentence's numbers equal a count made another
   way, from the JSON; a pattern without its data fails and prints no empty sentence.
2. **The marks are complete**, in `build` on the real tree, for all 21 rows: each node of the IR
   has at least one part in the SQL or is on the list of `VARKA-893.md` section 5, test 4; each
   `data-node` names a node of its form; each form but Spark's Java has parts. *Planted:* a node's
   number changed in one form; the AVX2 listing of `sin(x)` put under the form `avx512`. Each must
   be reported.
3. `node --test` on `play_state.js`: choosing the division of `hour(t)` marks the whole SQL, one
   line of each tree, its bytecode, its instructions; choosing a guard, which has no place of its
   own, marks weakly; two hosts at once; a wrong address falls back. Each with the expected sets
   written by hand from the records of `hour(t)`. And the count of marked parts outside of a given
   window, above and below it.
4. In Chrome, without its window, by `--dump-dom` on three pages with an address behind the `#`:
   the marked classes in the printed page equal what test 3's function returns. *It fails if
   `play.js` is not called at all.* If the image has no Chrome any more, the step fails and says
   so; it is not skipped.
5. The page's text without scripts holds all steps and both comparisons: `build` counts the
   sections in the HTML.
6. By hand, in the pull request: keyboard alone, the button to the next marked part on `sin(x)`, a
   screen reader on one page, a phone's width, dark mode, print.

## 6. The measurement

None of speed. Section 9 gets the size of each page and the time from load to marks on the largest
one, read once by hand in Chrome's panel.

### 6.1 Predictions, registered before the run

1. The largest page is `sin(x)` or `round(x, 2)`, and it stays under 1 MB.
2. In at most three of the 21 rows Spark's two trees are equal.
3. Marking takes under 50 ms on every page on the laptop.

## 7. Risks

1. *Too much on one page.* The steps show one form at a time. If the largest page is over 2 MB, it
   holds the hot loop only and links to level 7 for the rest.
2. *Marks by place mislead* where the SQL repeats a part, as in `d < d2 AND d < d2`. Equal nodes
   are one node with two places, and both are marked. The sentence names both.
3. *The sentences are dull.* They are made by rule. The reader's test (row 887) tells which steps
   need a line by hand; 885's text is where it goes.

## 8. Sequencing

Row 889 waits for 882c and 893c, and through them for 881. It does not wait for 883, 884 or 885.

**Check again before you start:** (1) the forms of the links and of the listings as they were
merged, above all the places in Spark's trees; (2) what the owner said about the trial page,
section 9 of `VARKA-880.md`; (3) row 846: if a graph chooses the form, step 5 is for every row and
not for decimals alone; (4) `dev/free_disk_space` is not run in the docs job, or Chrome is gone.

### 8.1 Part 889a: all forms on one page

**Title:** `[VARKA-889] Show all forms of an expression on one page`
**Branch:** `varka-889a-play-page`, from `master`
**Size:** about 720 counted lines: the generator 370, its tests 250, patterns and CSS 100.

It is whole without a script.

### 8.2 Part 889b: steps and marks

**Title:** `[VARKA-889] Step through an expression and mark a part in every form`
**Branch:** `varka-889b-play-marks`, from `master` after 889a merged
**Size:** about 760 counted lines: the scripts 335, tests 325, CSS and the job's step 100.

### 8.3 Part 889c: the comparisons

**Title:** `[VARKA-889] Compare two widths, and Varka with Spark, on one page`
**Branch:** `varka-889c-play-compare`, from `master` after 889b merged
**Size:** about 450 counted lines: script 120, generator 100, tests 180, CSS 50.

## 9. Outcome

Not started.
