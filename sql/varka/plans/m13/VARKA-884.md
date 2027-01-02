# VARKA-884: The overview, a query's path and the parts

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled or run for this
plan.* `BOOK` is `sql/varka/book`. `varka_book.py`, its HTML functions and its list `LATER` are
those of `VARKA-881.md` 3.3 and 3.4; the key and the style are row 880's.

## 1. Where this came from

Row E of `PLAN.md`: levels 1 to 3 of its 2.1, with the pictures of its 2.7. Goals G1, G2 and G5.

**Done when** levels 1 to 3 are written with the map and the figures of 2.7, and every page starts
with its answer and links down and up.

## 2. The admission check, done

1. **The facts are written down, for developers.** `MAP.md` section 2 has the 17 steps of a query
   with the class of each. `docs/sql-varka.md` has "Architecture" (`:2480`) and a glossary
   (`:2445`). `README.md` has "Reading the source" (`:511`). They use our words from the first
   line: morsel, epilogue, shape.
2. **Figures exist, for the posts**: 60 and more SVGs in `sql/varka/plans/figures/svg/`, by scripts
   on `rough.py`. Three are near to what is needed: 26 (one query's journey), 3 (a batch is
   columns), 1 (a row loop beside a vector loop). They are drawn for a wide page and follow the
   look of the posts; whether the book has that look is the owner's pick in row 880. So they are
   drawn anew, and their contents may be reused.
3. **Four ways a batch can go**, read in `MAP.md` section 2: the plan leaves the expression to
   Spark (steps 1 to 4); the kernel is not compiled yet, and the batch takes the row path (step
   14); the kernel serves it (15, 16); the kernel refuses it, and Spark's row code answers (17).
   The page on a query's path shows these four.
4. **The generator can hold pages by hand**: `varka_book.py` turns Markdown into HTML by the
   package `markdown`, and lets through what is on its list (881, 3.3). It needs two more forms, a
   figure and a link to a page by its name: both are small extensions of the package, and their
   tags join the list.
5. **The names that 3.3 gives were looked up** with `git ls-files` and `dev/varka_members.py`,
   members too. All are Java in `sql/catalyst` or `sql/core`, but for `VarkaColumnarRule`, which is
   Scala; the tool reads it. `VarkaReference` is a test source. `compilePartial` has three
   overloads and `emit` has four; `VARKA-883.md` 3.3 says what such a name means.

## 3. The design

### 3.1 The pages

| page | source | what it answers, in its first two sentences |
| :--- | :--- | :--- |
| `index.html` | `BOOK/overview.md` | What is Varka, and why is it fast? |
| `path.html` | `BOOK/path.md` | What happens to my SQL? |
| `parts/<name>.html`, ten | `BOOK/parts/<name>.md` | What does this part do, and what goes wrong without it? |
| `words.html` | `BOOK/words.tsv` | the glossary: a word, one sentence, the page that explains it |

**Reader**: has written Spark SQL and some Java, and knows nothing of SIMD (`PLAN.md` section 5,
question 3). Rules for the text, which the builder checks on each page:

1. The answer first, in two or three sentences, without a word from `words.tsv`.
2. A page of the parts has at most 700 words, the overview at most 500.
3. The first use of a word of ours is a link to `words.html`. A tool can hold this (test 3).
4. One example runs through all pages: `SELECT hour(t) FROM times`.
5. Class names appear only under "In the code", the last section, with links.
6. What Varka does *not* do stands on the page where a reader would expect it: no strings, no
   joins, and what else is true by then.
7. A number only with its source, as everywhere.

### 3.2 The map and the path

**The map** (`BOOK/figures/map.svg`) is the overview's figure and the way into the book: SQL at the
top, Spark's plan, then Varka's parts, then the CPU; each part is a link to its page. It shows plan
time on the left and run time on the right. At most twelve boxes, one or two words each.

**Beside it, one row at a time and eight at once**: two small loops over the same column. It moves
by CSS alone; a button (a checkbox and a label) stops it; with `prefers-reduced-motion`, on paper
and when stopped it is a still picture that makes the same point.

**The path** is the map again, with a choice of the four ways of section 2, point 3. Choosing one
draws its line and shows its text. It is made with radio buttons and CSS, so it works without
scripts; without CSS, and on paper, the four stand below each other.

**The owner sees the map first.** Two candidates side by side on one sheet, in the style that row
880 settled: one from top to bottom, one as two columns. The builder of 884a stops there, gives the
sheet to the lead, and goes on with the one that was picked.

### 3.3 The ten parts

| page | its figure shows | classes and members in `figures.tsv` |
| :--- | :--- | :--- |
| `rule` | a plan before and after; what stays Spark's | `VarkaColumnarRule` |
| `compiler` | a tree of Spark becomes a tree of ours, one node declined | `VarkaExpressionCompiler#compilePartial`, `VarkaNodeCompiler#compileNode` |
| `ir` | one tree, each node with its lane's type | `VarkaVectorIR` |
| `emitter` | the tree becomes one loop, and the rest below eight rows | `VarkaLoopEmitter#emit`, `VarkaVectorWalk#emitValue` |
| `cache` | two queries, one shape, one class | `VarkaShapeCache`, `VarkaShapeKey` |
| `nulls` | a batch without nulls and one with; the mask goes along | `VarkaBodyEmitter#emitDriver` |
| `guards` | one lane outside the domain, and the whole batch goes back | `VarkaEvaluatorBase#serveBatch`, `VarkaFallbackAccounting` |
| `warm-up` | batches on Spark's path until C2 is done | `VarkaKernelWarmup`, `VarkaWarmupGate` |
| `zones` | an instant finds its offset in a table | `VarkaZoneTable` |
| `checks` | who checks whom: Spark, the reference, solvers, pins | `VarkaReference` |

Milestones 10 to 12 add parts: grouping, the graph, reading Parquet. Each that is merged by then
gets a page if a query of the example's kind can meet it; section 8 says who decides.

### 3.4 Figures

- SVG files in `BOOK/figures/`, **written by hand or by a small script; the SVG is the source** and
  no other form is committed. They use the symbols of row 880's key by `<use>` and the style's
  colours by CSS variables, so dark mode works.
- `BOOK/figures.tsv`: file, page, **the point in one sentence**, and the classes or members it
  shows. The point is what G5 asks the readers for, so it is written *before* the figure is drawn,
  and its column is not shown on the page.
- Each has a `<title>` and a `<desc>` that say the same as the picture; text in a figure is at
  least as large as the page's text when the figure fills a phone's width.

### 3.5 Up and down

Each page ends with "More detail" and "Back to": the overview leads to the path and the parts; a
part leads to the expressions of the deep set (`VARKA-882.md` 3.1) that show it, by a list in the
head of its file; an expression's page leads up to the overview and to those parts. The overview
leaves `LATER` (`VARKA-881.md` 3.4).

### 3.6 What is deliberately unchanged

`MAP.md`, `docs/sql-varka.md` and `README.md` keep their texts for developers and users. When the
book is public, each gets one sentence with its address, which is row 888's. No text is copied from
one to the other: the book explains, they look up. `WALKTHROUGH.md` is row 885's. No code, no
emitted byte, no op count.

## 4. Files

| file | part | what |
|---|---|---|
| `BOOK/overview.md`, `BOOK/path.md`, `BOOK/words.tsv` | a | 3.1, 3.2 |
| `BOOK/figures/`, `BOOK/figures.tsv` | a, b, c | 3.4 |
| `dev/varka_book.py` | a | the pages by hand, the two forms of Markdown, test 1 to 6 |
| `BOOK/parts/*.md` | b, c | 3.3 |

Hand-kept lists: a licence comment in each SVG, since `dev/.rat-excludes` has no rule for them;
`DOC_GLOBS` in `dev/varka_quote_check.py` gets `sql/varka/book/*.md` and
`sql/varka/book/parts/*.md` (part a), so that a quoted time is held to its results file; `MAP.md`,
the folder; `dev/sparktestsupport/modules.py`, if `BOOK` is not there since row 880; the figures'
`*.looked.json` files, if row 883 is merged (`VARKA-883.md` 3.3).

## 5. Tests, and what each is for

In `varka_book.py --self-test` for the rule, and in `build` for the real pages. Each rule is shown
to fail on a page made for it.

1. Every page by hand has an answer before its first heading or figure, a "More detail" that is not
   empty, and a "Back to" (the overview has none).
2. Every box of the map leads to a page that was written or to a name in `LATER`, where it stands
   as text, and every page of the parts has a box. `build` fails if a name in `LATER` has a page
   (`VARKA-881.md` 3.4). Part c takes the last of the ten names out and makes the test strict: no
   box may lead to `LATER`.
3. The first use of each word of `words.tsv` on a page is a link; a word that no page uses is
   refused.
4. Every figure of `figures.tsv` exists, is used by its page, and has a point, a title and a
   description; an SVG without a line is refused. Every class and member named exists, by
   `dev/varka_members.py`.
5. Without scripts nothing is lost: the pages by hand hold no script at all. A figure that moves
   has a rule for `prefers-reduced-motion`; the test reads the CSS.
6. The counts of words of 3.1, rule 2.
7. By hand, in the pull request: the overview and the path on a phone's width, in dark mode, by
   keyboard, printed.

**A rehearsal for G4 and G5**, which is not their test: an agent that has read nothing of Varka
gets each page's figures alone and states their points, then the page, and explains it. The builder
compares with `figures.tsv` and repairs. A figure whose point is missed twice is drawn anew. The
answers go into the pull request. Row 887 asks people.

## 6. The measurement

None of speed. Section 9 gets: the words of each page, the size of the largest page in KB, and how
many points the rehearsal missed at first.

### 6.1 Predictions, registered before the run

1. The rehearsal misses three or more of the ten points at the first try, `nulls` and `cache` among
   them.
2. No page passes 150 KB, figures included.

## 7. Risks

1. *The pages explain our classes and not the idea.* Rule 5 of 3.1 and the rehearsal are against
   it.
2. *The book says what was true in January 2027.* Milestones 9 to 12 change what fuses. The pages
   speak of ideas; what fuses today is linked to the generated index of 881 and never listed by
   hand.
3. *Animations distract.* There is one, and it can be stopped.
4. *Ten figures in one style take long.* The symbols of the key are shared. None is left out:
   `PLAN.md` 2.7 asks for one a part. If they take too long, c is split.

## 8. Sequencing

Row 884 waits for 880 (style, key, the owner's pick) and for milestone 11, and for part 881c2. Part
887a, the questions of the readers' test, is merged before 884a starts; **whoever builds 884 does
not open its file**. 881c1 brings `varka_book.py` and its functions; 881c2 brings the pages of
expressions that the parts link to.

**Links that come later**: none to levels 6 and 7. A part links to an expression's own page, which
leads down by itself once row 882 is done.

**Check again before you start:** (1) `MAP.md` section 2 for the path: the steps and classes; (2)
which parts milestones 10, 11 and 12 added: propose the list of pages to the lead before writing,
and wait for the word; (3) the names of section 3.3 by `git ls-files`; (4) what fuses by then, for
rule 6.

### 8.1 Part 884a: the overview and the path

**Title:** `[VARKA-884] Explain what Varka is and what happens to a query`
**Branch:** `varka-884a-overview`, from `master`
**Size:** about 750 counted lines: pages 200, words 50, code and tests 400, other 100.

It has the stop of 3.2. Its links to the ten parts go into `LATER`, one entry each; b and c take
out five each, and `build` fails if they forget one (`VARKA-881.md` 3.4).

### 8.2 Part 884b: five parts

**Title:** `[VARKA-884] Explain the rule, the compiler, the IR, the emitter and the cache`
**Branch:** `varka-884b-parts-plan-time`, from `master` after 884a merged
**Size:** about 450 counted lines.

### 8.3 Part 884c: the other parts

**Title:** `[VARKA-884] Explain nulls, guards, warm-up, time zones and the checks`
**Branch:** `varka-884c-parts-run-time`, from `master` after 884b merged
**Size:** about 450 counted lines.

## 9. Outcome

Not started.
