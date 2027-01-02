# VARKA-883: The checks that keep the book true

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled or run for this
plan.* `BOOK` is `sql/varka/book`; `varka_book.py` and its parts are those of `VARKA-881.md` and
`VARKA-882.md`.

## 1. Where this came from

Row D of `PLAN.md`, for goal G3: "It cannot go out of date in silence"; 2.7 asks for the check of
hand-drawn figures.

**Done when** a dead link, a stale page, a moved kernel, a moved source line or domain, and a
figure whose class changed each fail a check that names the command or the file, and each was seen
to fail on a planted change.

## 2. The admission check, done

1. **Much is checked already, and is not built twice.** A changed IR fails `VarkaIrRecordsSuite`
   (881b). A rule without its test fails `varka_spec.py --check` (891a). A domain that differs from
   the kernel's guard fails `VarkaCoverageSuite` (`:3439`). Changed bytes fail
   `VarkaEmittedBytesSuite`. Quoted times fail `dev/varka_quote_check.py`.
2. **What nothing checks**: whether a *deep record* (882) still shows today's kernel; whether an
   emitting line still exists; whether a text or a figure by hand still fits what it speaks of;
   links between pages and out of them.
3. **The docs job can compare revisions.** `.github/actions/checkout-and-sync` fetches the whole
   history (`fetch-depth: 0`), so a file at an older commit can be read there. It has no JVM, and
   needs none here.
4. **Members can be read without a compiler.** `dev/varka_members.py FILE --json` gives each
   member's first and last line. Run on `VarkaEvaluatorBase.java`, it lists fields, types and
   methods with their comments.
5. **Who fixes a stale assembly?** A new capture needs a run on three hosts. A builder who changes
   the emitter cannot be made to wait for an AVX-512 draw. 3.2 deals with it.
6. **How often a deep kernel moves.** From 1 to 31 December 2026, 589 merges reached master, and 61
   of them changed `emitted_bytes.json`. I compared the 21 rows of the deep set before and after
   each of the 61: six merges moved one of them, one row each (`sin(x)` three times, `hour(ltzy)`,
   `add_months(d, i)`, `date_add(d, 3)`). Emitting lines move more often and were not counted: 131
   merges touched the emitter's folder, 28 of them `VarkaVectorWalk.java`. The file has the form of
   the default options alone, so moves of a form that only AVX2 hosts run are not in this count.
7. **The digests come with row 882**: `forms.json`, one set a host. The `.bytes.json` of a row,
   which 3.4 needs, comes with part B of row 653.
8. **The docs job** may take 10 minutes (`timeout-minutes`) and took 46 seconds in the median in
   October (`sql/varka/ci/step-budget.tsv`), so there is room.

## 3. The design

### 3.1 One command

`dev/varka_book.py check`, in the docs job, after `build`. It prints one line a finding, each with
the command or the file that ends it, and exits 1 if there is one.

| check | what is compared | what the finding says |
| :--- | :--- | :--- |
| `link` | each link between pages and each anchor, in the built pages | page, link |
| `outside` | each link out: its host is on the list in `varka_book.py`; if it points into this repository, `git cat-file -e <commit>:<path>` finds it and the file has that line | page, link |
| `kernel` | for each host, the digests in a deep record's head, with the row's `forms.json` of today (`VARKA-882.md` 3.3) | the row; `mark-old --all-moved` (3.2) |
| `line` | each emitting line: `text` still stands in `member` of `path` today, in any overload, `count` times | the row, path, member, text; the same command |
| `looked` | each text and figure by hand: the digests of what it speaks of (3.3) | the file, what changed, the command |
| `old` | no row is marked old (3.2) whose record fits again | the mark |

Nothing outside the repository is fetched. A link to another site can die without a finding; the
list of hosts is short for that reason.

### 3.2 Old on purpose

`BOOK/deep/<slug>/old.json` marks one row as old. It holds the commit of the record and nothing of
today, so it is written once and not again at each later move. **One file a row**, so two branches
meet only if they moved the same kernel, and then they write the same text. For such a row `kernel`
and `line` pass, and its page says at the top of levels 6 and 7: "This is the code of commit <c>.
The kernel has changed since."

**Who writes it.** `dev/varka_book.py mark-old --all-moved` compares every deep record and writes
or removes the files, without a JVM. Who moves a kernel must regenerate `emitted_bytes.json` and
`forms.json` already, so `dev/varka_regen_generated.sh` calls the command as its last step, and
`varka-regenerate.yml` brings the files back in its patch. **So a moved kernel needs no step of its
own.** A moved source line without a moved byte needs no regeneration. There the pre-commit hook
(`dev/varka_precommit.sh`) runs `check --only line`, which reads the records and the staged files,
and prints the command; the docs job finds what the hook missed. Which task made the mark is in the
file's history.

- A mark is **not needed**, and is a finding, when the record fits again. The command removes it,
  and so does a new capture.
- `dev/varka_book.py build --public`, which the lead uses to publish a release of the book, refuses
  while a row is marked. So a release never shows an old listing.
- The capture for all marked rows together is one run of `varka-book-capture.yml` for each host, by
  the lead, before a release.

**What it costs each day.** By section 2, point 6, about six marks a month from moved kernels, all
written by the regeneration. From moved lines more, up to a few a week; section 6 counts them.

*Why not capture in each pull request*: the CPU is drawn by chance. *Why not let old listings pass
in silence*: G3. Section 10 has the owner's answer.

### 3.3 Looked at

For what a person wrote, a tool can only ask for a look. Beside each text and figure by hand stands
a small file, `<its name>.looked.json`, with what it speaks of and a digest of each. One file each,
so that two branches do not meet in one. For a figure and for a text:

    { "VarkaZoneTable": "9f3c...", "VarkaNodeCompiler#compileNode": "41aa..." }
    { "row": "...", "ir": "...", "rules": "..." }

- **For a figure**: the classes or members that it names in `BOOK/figures.tsv` (row 884 writes that
  file), as `Class` or `Class#member`. The digest is of the text without comments and blanks.
  `dev/varka_members.py` gives the lines; it reads Java and Scala. **An overloaded name means all
  its overloads**, in the order of the file: `VarkaLoopEmitter#emit` has four today. A class alone
  means all its members in that order. A class name that two files of the main and test sources
  declare is refused. *Name members and not classes where the class is large*: each change to
  `VarkaLoopEmitter` would else ask for a look, and a question that comes too often is answered
  without reading.
- **For a text** of the deep set (row 885): the row's `.row` file or record, its `ir` record, and
  the rules that its page shows.
- `dev/varka_book.py looked <file>` writes today's digests. The commit that does so says in one
  sentence what was looked at. That sentence is for the reviewer; no tool reads it.
- A named class or member that does not exist is a finding, and `looked` refuses it. So a renamed
  class cannot fall out of the check.
- A figure or text without its file is a finding, and a file without its figure or text.

This row makes the files for what exists by then. If row 884 merged first, this row runs `looked`
for its figures; if not, row 884 does. The same holds for row 885.

### 3.4 The age of a time

A time on a row's page (881d) is of the commit it was measured at. `build` compares the row's
`.bytes.json` at that commit with today's. If they differ, or if the record did not exist at that
commit, the page says "Measured on an older kernel" beside the time. It is no finding: nobody can
measure again in a pull request. There is no limit in days, since a time does not age while the
kernel and the host stay.

### 3.5 What is deliberately unchanged

The checks of section 2, point 1. No check reads a picture or judges a text. No emitted byte and no
op count changes.

## 4. Files

| file | part | what |
|---|---|---|
| `dev/varka_book_check.py` | a, b | the checks, called by `varka_book.py check` |
| `mark-old`, `build --public`; `dev/varka_regen_generated.sh`, `dev/varka_regen_apply.sh`, `dev/varka_precommit.sh` | a | 3.2 |
| the files `*.looked.json`, `looked` | b | 3.3 |
| `dev/varka_book.py` | b | 3.4 |
| `.github/workflows/build_and_test.yml` | a | the step in the docs job |

Hand-kept lists: `dev/sparktestsupport/modules.py`: **the docs job must run when a class that a
figure names changes, or an emitting line's file.** Today a change of Java code alone may skip it.
The place is `varka_docs_check_regexes` (`:195`), which lists code that the docs job reads without
making it a document. Part a adds the Varka sources under `sql/catalyst/src/main`,
`sql/core/src/main` and `sql/varka/engine/src/main`, and `BOOK`, with a case in the tests of
`modules.py`: a change of `VarkaZoneTable.java` alone requires the docs job, and still the catalyst
suites. So the docs job runs on nearly every change of Varka's code. That is the price of G3: under
a minute of a runner today (section 2, point 8), and the new step's time goes into section 9. Also
`sql/varka/.agents/tools.md`; `ADDING_AN_EXPRESSION.md` and `AGENTS.md` of `sql/varka`, one line
each on `mark-old` and `looked`; `dev/varka_ops/AGENTS.md`, the lead's capture before publishing.

## 5. Tests, and what each is for

`varka_book_check.py --self-test` builds a book of three rows in a scratch git repository, checks
it clean, then **plants one fault at a time**, requires exactly one finding with the right name,
and takes it back:

1. `link`: a page deleted after the build; an anchor renamed.
2. `outside`: a path that the commit does not have; a line past the end of the file; a host that is
   not on the list.
3. `kernel`: one digest of a method changed in `forms.json`, for `avx2` alone: the finding names
   that host. Then `mark-old --all-moved`: no finding, the page has its sentence, and `build
   --public` refuses. The digest put back: a finding, `old`, and the command removes the mark. Two
   rows marked on two branches of the scratch repository: git merges them without a conflict.
4. `line`: the emitting line's text changed in the source; the line moved to another member. *And
   no finding* when ten lines are added above it: a check that fails on each edit would be switched
   off.
5. `looked`: a member's code changed, and the second of two overloads changed: a finding each. Only
   its comment changed: none. The member renamed: a finding, and `looked` refuses to settle it.
6. `old`: a mark for a row that fits. A regeneration whose last step is left out: the docs check
   finds the kernel.
7. 3.4: a changed digest puts the sentence on the page; an equal one does not.
8. An empty book, or one without deep records, is a finding: a check that had nothing to read must
   not pass.

**In the real tree**, once, before each part merges: the faults of G3 are planted on a scratch
branch (a page's link, one digest, one emitting line, one named member, one domain) and `check` or
the suite of section 2 is run. The pull request's text has the findings. 883a plants the link, the
digest, the line and the domain; 883b the member. If no figure by hand exists by then, 883b's
scratch branch adds a one-line SVG with its line in `figures.tsv`, and neither is merged. The
domain's fault needs `VarkaCoverageSuite`, so the lead's run of CI on that scratch branch shows it.

## 6. The measurement

The step's time in the docs job, from its log, in section 9. Also, for the first month: the marks
written by the regeneration, the findings of `line`, and the findings answered by `looked`, and how
many of those needed a change of the text. It tells whether the questions are worth asking.

### 6.1 Predictions, registered before the run

1. The step takes under 30 seconds, and reading revisions for 3.4 is most of it.
2. In the first month the regeneration writes under ten marks, and `line` finds more than that:
   code is moved more often than it is changed.
3. Of ten looks, fewer than three lead to a change.

## 7. Risks

1. *Emitter tasks get one more step* where a line moved or a figure's member changed. It is one
   command that the finding prints. If more than one emitter pull request in three needs it, drop
   `line` for rows whose bytes did not move, and name fewer members in `figures.tsv`.
2. *`looked` is run without looking.* No tool can see that (`PLAN.md` section 4). The sentence in
   the commit is what a reviewer asks about.
3. *Marks pile up and the book is never released again.* Each `check` prints how many rows are
   marked and since when.
4. *The text of a line stands twice in a member*, and one is changed. The check passes wrongly. The
   record holds the count (`VARKA-882.md` 3.3), and the check wants the same one.

## 8. Sequencing

Row 883 waits for 881 and 882, and is blocked with them by part B of row 653, whose `.bytes.json`
3.4 reads. It does not wait for 884 or 885 (3.3).

**Check again before you start:** (1) `dev/varka_members.py` still reads the Java that milestone 11
wrote, records and switches among it: run it on the files that the deep records name; (2) where the
digests of a row are after row 653; (3) which suites fail for a changed IR or domain, by section 2,
point 1; (4) `class_digests.tsv` of row 827: if it holds the coverage rows with their line numbers,
it may serve `kernel` better than `forms.json`.

### 8.1 Part 883a: links and captured code

**Title:** `[VARKA-883] Fail when the book links or shows code that is gone`
**Branch:** `varka-883a-book-links`, from `master`
**Size:** about 850 counted lines: the checks 370, the self-test 370, other 110.

### 8.2 Part 883b: what was written by hand

**Title:** `[VARKA-883] Ask for a look when a figure's or a text's subject changes`
**Branch:** `varka-883b-book-looked`, from `master` after 883a merged
**Size:** about 550 counted lines: the checks 230, the self-test 250, other 70.

## 9. Outcome

Not started.

## 10. A question for the owner

**May a listing be marked old, in place of capturing it again at once?** (a) *Yes, but a release of
the book holds none.* A task on the emitter does not wait for an AVX-512 machine, and readers never
see an old listing as new. Between two releases the repository holds some old ones. Recommended.
(b) No: who moves a kernel of the deep set captures it on three hosts in the same
pull request. The records are always today's, but by December's count about six tasks a month would
each wait for three draws of a CPU.

**Answer (1 January 2027): (a).** A release of the book holds none.
