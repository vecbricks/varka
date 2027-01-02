# VARKA-882: Levels 6 and 7 of the deep set

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was compiled or run for this
plan.* `BOOK` is `sql/varka/book`. The plans `VARKA-880.md`, `VARKA-881.md` and `VARKA-893.md` are
used by the names they give.

## 1. Where this came from

Row C of `PLAN.md`: levels 6 and 7 of its 2.1, for the deep set of its 2.2, with what its 2.4 asks
of a listing.

**Done when** each expression of the deep set has its class and its assembly from an AVX2, an
AVX-512 and an Arm host; every listing names what 2.4 asks for; and its marks lead up by the links
of row 893.

## 2. The admission check, done

1. **The forms come from tools that earlier rows build**: `--links` (893c) gives nodes, SQL parts,
   emitting lines and the instructions of the class; `--marks` (880a) gives the assembly with its
   nodes; `--filter` (881a) gives a condition's real kernel. This row builds no new view of the
   compiler.
2. **Where a changed workflow first runs.** 880a's workflow starts on a push that changes it. So
   this row's change runs on 882a's own branch, in the personal fork, before the merge. Starting a
   branch's version by hand in the fork is done here for `varka-regenerate.yml`
   (`dev/varka_ops/AGENTS.md:15`). Whether GitHub then takes an input that the default branch's
   version does not have yet, I did not find out; 3.2 does not need it.
3. **Every row of the set below is in `coverage.json`**, by its exact SQL. Checked by script.
4. **Narrow vectors refuse a part of the set.** In `width_audit.json`, at 128 bits on x86, four of
   them are declined whole: `l + l2`, `CAST(x AS INT)`, `d18 + d18b` and `d9 * d9b`. For six more
   C2 refuses some vector forms: `hour(t)`, `hour(ltzy)`, the `CASE` over `l`, `CAST(i AS BIGINT)`,
   `sin(x)` and `round(x, 2)`. At 256 and 512 bits nothing of the set is refused. Arm's 128 bits
   are not in that file, so the Arm listings are where we learn it.
5. **A link to a line number goes stale with every edit above it.** 3.3 keeps the text of the line
   too.
6. **One SQL, more than one kernel.** A session on AVX2, AVX-512 and Arm emits with different
   options (`VARKA-880.md` 3.5). Two differences are known from the code: a long division has
   another form on AVX2, as in `hour(t)` and `hour(ltzy)`, and `sin(x)` is a port in IR on AVX-512
   and a call to the library on the other two. There may be more, since the level also steers the
   conversions, the table reads and the mask guards; `forms.json` (3.3) shows which rows differ. So
   the class, its digests and for `sin(x)` the IR belong to a host. *The pinned digests are of the
   default options*: `emitted_bytes.json`, and the `.bytes.json` that part B of row 653 makes of
   it. A change of the AVX2 form alone moves no row's digest there, only one digest over all rows
   (`option_arms`). So this row records its own (3.3).
7. **`loopDense0` does not show null logic.** It runs when a batch has no nulls. For `coalesce(d,
   d2)` and `b AND d < d2` the nulls are the point, and their `loopMasked0` is other code
   (`emitted_bytes.json`). The set is captured with the method that 3.1 names.
8. **Starting sbt is the cost, not the kernel.** 880's seven runs for an expression, each with its
   own sbt, would be 147 starts a host.

## 3. The design

### 3.1 The deep set

Fixed here, for rows 885, 889, 890 and 891 too. `BOOK/deep.tsv` holds it, one line each: the SQL,
why it is in the set, the method to show, and the arguments of its run. The method is `loopDense0`,
but `loopMasked0` with `--nulls 64` for `coalesce(d, d2)` and `b AND d < d2`. Two rows need values
in their domain: `--int-range 1,12` for `make_date(2021, i, 1)` and `--int-range=-128,127` for
`CAST(i AS TINYINT)`. The dump's other made-up values were not tried against every guard: if a run
ends with a status other than 0, which 880a's tool refuses, give that row values too. 21 rows:

| SQL | what it shows |
| :--- | :--- |
| `hour(t)` | division by a constant; narrowing at the store |
| `date_add(d, 3)` | a guard on a column's range |
| `year(d)` | a calendar computed in lanes |
| `add_months(d, i)` | calendar there and back, with two inputs |
| `dayofweek(d)` | a remainder by seven without a division |
| `make_date(2021, i, 1)` | checking the parts of a date |
| `hour(ltzy)` | the table of a time zone |
| `i + 1` | the overflow check in 32-bit lanes |
| `l + l2` | the same in 64-bit lanes, where a mask costs more |
| `CASE WHEN l < l2 THEN l ELSE l2 END` | a choice without a jump |
| `coalesce(d, d2)` | null masks that are data |
| `d < d2` | a condition as a filter: a bitmap comes out |
| `b AND d < d2` | logic with three values |
| `CAST(i AS BIGINT)` | widening: one vector in, two out |
| `CAST(i AS TINYINT)` | narrowing with a range check |
| `CAST(x AS INT)` | from floating point, with its guard |
| `round(x, 2)` | decimal rounding of a double |
| `sin(x)` | a library function written as IR |
| `d18 + d18b` | a decimal in two 64-bit words |
| `d9 * d9b` | a product wider than its inputs |
| `hash(i)` | multiplications and shifts that must wrap |

A change of the set is a change of this table and of the file, in one pull request. *Left out on
purpose*: nested expressions. The set teaches one thing at a time, and the playground shows
combinations.

### 3.2 The capture

The workflow gets one more input, `set`: `deep` reads `BOOK/deep.tsv`; `try` reads two rows of it,
`hour(t)` and `d < d2`. A push that changes the workflow or `dev/varka_book_deep.py` runs `try`, in
place of 880a's single row. `deep` is started by hand, after 882a is merged. A row whose form is
`predicate` runs with `--filter`. For each row **one** run gives everything: `--links`, the class
and the marked assembly, by 880a's `--batch`. So a job starts sbt once and 21 kernels' JVMs after
it. Every run has `--as-session`, so the class and the listing are those of a session on that host.
The repeats of `VARKA-880.md` 3.4 are not made again. **Jobs are split by host and never by rows**:
two jobs draw two CPUs, and one host's listings must share CPU, JDK and commit. If the time is too
long, the job's limit is raised.

The last step of the job runs the converter of 3.3 over what the job made, with `deep --try` after
a push: it takes the rows that are there and one host, converts them with all checks but that of
completeness, and writes nothing into the tree. So a form that the converter cannot read fails on
the branch.

### 3.3 The records

`dev/varka_book.py deep --from <folder of the artifact>` turns a run's output into files that are
committed:

    BOOK/deep/<slug>/links-<host>.json   893's form
    BOOK/deep/<slug>/class-<host>.txt    the listing of javap
    BOOK/deep/<slug>/asm-<host>.json     880's form

`<host>` is `avx512`, `avx2` or `arm`. Where a host's links or class equal those of `avx512`, the
file is left out and the head of its listing says `"form": "avx512"`.

**`BOOK/deep/<slug>/forms.json` is made from the code and not from a capture.**
`VarkaBookFormsSuite` (catalyst tests, Java) emits each row of the set under each of the three sets
of `VarkaBookOptions`, at that host's lanes (8, 16 and 4 of an int), and writes for each the
canonical IR and one digest a method. The suite fails when a file differs;
`VARKA_BOOK_FORMS_REGEN=true` writes, as a step of `dev/varka_regen_generated.sh`. It runs where
`VarkaEmittedBytesSuite` can hold `sin(x)`, on x86 with JDK 25. So the form `arm` is made on x86,
and a choice of the compiler that asks the host and not the options would be missed; the first Arm
capture, whose digests are compared below, confirms it or shows the row.

Each JSON file of a capture begins with a head: host, width, JDK, commit, command, date, and
`kernel`, the digests of that host from `forms.json` **as of the commit of the capture**. Row 883
compares them with today's.

**An emitting line** becomes `{path, member, text, count, line}`. `member` is the method that holds
it, by `dev/varka_members.py`; `text` is the line without the blanks around it, read from the file
at that commit, and `count` says how often it stands in the member. The page links to the line at
the commit, so the link never breaks.

**A host without a kernel** has `"declined": "<reason>"` instead of instructions, and the page
shows the reason.

`deep` without `--try` refuses a folder in which a row, a host's head or a form is missing, so a
half capture cannot be committed. It also refuses rows of one host with two different heads, and a
listing whose class has other digests than `forms.json` gives for that host: then the capture did
not run what a session runs. *Not known*: whether a kernel emitted for the host's own width has the
same bytes as one with that lane count forced, which is how `forms.json` is made. 882a's first run
shows it. If not, the dump prints the digests under the forced count beside its own, and those are
compared.

### 3.4 The pages

One page for each row of the set, `expressions/<family>/<slug>-code.html`, below the row's page of
881; it has two parts.

**Level 6, the class.** First, in two sentences by rule, which methods exist and which one is hot.
The lanes are written into a class, so hosts of different widths have different ones: the page
shows that of `avx512`, and the others folded below. Where a host's kernel **computes** in another
way, `hour(t)`, `hour(ltzy)` and `sin(x)` here, a sentence from `BOOK/forms-why.tsv`, by hand, says
so and why. `build` finds such a row by itself: the vector operations of its methods, counted by
name, differ between two hosts. Without a sentence it fails. Then the hot loop's bytecode,
**grouped by node**: a heading with the node's text, its part of the SQL, and links to the lines of
Varka that emit it; below it the instructions. Instructions between two nodes stand under "the loop
itself". The other methods follow, folded (`<details>`, which works without scripts).

**Level 7, the assembly.** For each host: the head in one line (CPU, width, JDK, commit, command);
which method is shown, and for `loopMasked0` a sentence that it runs when the batch has nulls; the
share of 880, with "own" and "next" apart; the hot loop, each instruction with its node as a link
to level 6 and its mark; the rest of the method, folded. An instruction without a node says "not
known". The JDK's inlined method (`via`) stands in the instruction's title.

Every node has an anchor, `#node-<n>`, in both parts and in the tree of level 5. This is all that
row 889 needs to mark the same part in every form.

`varka_book.py build` makes these pages if the row has records. The entry for level 6 leaves
`LATER` (`VARKA-881.md` 3.4). Spark's tree and Java, which the links hold, get a folded part of
their own at the end.

### 3.5 The goal G2

`build` prints, for each row and host, the share, and fails if one is under G2's number, unless
`BOOK/deep-below.tsv` has a line with the SQL, the host and the reason. A line there that is not
needed fails too. Each such row is also named in section 9, with its share. The number is a
constant, `SHARE` in `dev/varka_book_deep.py`, with a comment that names section 9 of
`VARKA-880.md`; nothing reads it out of `PLAN.md`. A host where there is no share, by the rule of
`VARKA-880.md` 3.3, needs no line: the kernel is declined, or its hot loop holds no vector
instruction. `build` prints the pair with its reason, and the page shows the same reason. So G2 is
a check and not a sentence. If more than three rows need an entry, tell the lead before merging:
the number was then set from too few expressions.

### 3.6 The trial page goes

The page of row 880 is replaced by the generated one of `hour(t)`, which is made again after
milestone 11 as `PLAN.md` says. `dev/varka_book_page.py` and `BOOK/hour-t/` are deleted;
`BOOK/style/` stays. Its steps and marks by script go too, for a time: row 889 brings them for the
whole set.

### 3.7 What is deliberately unchanged

The emitter and every emitted byte. No checks of staleness (row 883), no text by hand (row 885), no
steps, pointing or comparison (row 889). No op count changes.

## 4. Files

| file | part | what |
|---|---|---|
| `BOOK/deep.tsv` | a | 3.1 |
| `VarkaBookFormsSuite`; `BOOK/deep/<slug>/forms.json`; `dev/varka_regen_generated.sh`, `dev/varka_regen_inputs.py` | a | 3.3 |
| `.github/workflows/varka-book-capture.yml` | a | `set` |
| `dev/varka_book.py` | a | `deep`, in a module of its own, `dev/varka_book_deep.py` |
| `BOOK/deep/` | b | records |
| `dev/varka_book_deep.py`, `dev/varka_book.py`, `BOOK/forms-why.tsv` | c | 3.4, 3.5 |
| `dev/varka_book_page.py`, `BOOK/hour-t/` | c | deleted |

Hand-kept lists: `sql/varka/.gitattributes` marks `/book/deep/*/*.json` and
`/book/deep/*/class-*.txt` as `linguist-generated`, and not the whole folder, since rows 883 and
885 put files written by hand there. It keeps the classes out of the counted lines (check with `git
check-attr -a`), and part a merges it, before the records come. `dev/.rat-excludes` covers `.json`,
`.tsv` and `.txt` already; `sql/varka/.agents/tools.md` for the new module and the deleted tool;
`MAP.md`; the docs job's list of self-tests.

## 5. Tests, and what each is for

1. `varka_book_deep.py --self-test`, on a small folder cut from 880b's real results: converted and
   built, it gives the page. Then one thing is broken at a time, and each must be refused with its
   name: a row missing; a host's head missing; two rows of one host with different CPUs; a row of
   `loopMasked0` captured as `loopDense0`; `--try` on the same folder, which passes with a row
   missing and fails on all else; an emitting line whose text is not in the file at that commit; a
   `kernel` digest missing; an AVX2 listing made without `--as-session`.

   `VarkaBookFormsSuite`: for `hour(t)` the digests of `avx2` and `avx512` differ, for `date_add(d,
   3)` the IR is one; the IR of `sin(x)` under `avx2` holds the call and under `avx512` does not.
   *Else the three sets are not in the path.*
2. In the same: a page of a condition shows the filter and not the projection. An instruction
   without a node says "not known". A declined host shows its reason and no empty listing.
3. In the same: 3.5 fails for a share under the number, for a line that is not needed, and passes
   for a right one and for a loop without vector instructions, whose reason is printed.
4. Test 4 of 881, every link leads to a written file, now over these pages; also every `#node-<n>`
   that is linked exists.
5. In the docs job: every row of `deep.tsv` is a row of the coverage view (from part a), and has
   all its records (from part b).
6. By hand: one instruction of `hour(t)` and one of `d < d2` followed up to the SQL by clicks
   alone, written in the pull request.

## 6. The measurement

882b: the workflow for the set until an AVX2, an AVX-512 and an Arm host came. Section 9 gets the
table of shares, 21 rows by three hosts, and the list of declined pairs. No time is measured.

### 6.1 Predictions, registered before the run

1. The lowest share is not one of the seven expressions of row 880: it is `sin(x)` or `round(x,
   2)`, whose long bodies C2 reorders most.
2. At 256 bits and more no row of the set is declined. On Arm at least the four of section 2, point
   4, are **not** all declined, since their refusals are for x86.
3. One host's job takes under 60 minutes: one start of sbt, one compile, and 21 JVMs with 50,000
   rounds each.

## 7. Risks

1. *The listings are large.* `sin(x)` may have thousands of instructions. Only one method is
   captured, and everything outside the hot loop is folded. If a file passes 1 MB, drop the
   instructions outside the hot loop from the record and say so on the page. There are 63 listings.
   882a writes the size of its two rows into section 9; if 882b's records together pass 20 MB, stop
   and ask the lead, since git keeps every version.
2. *A new JDK on the runner changes every listing.* Each names its JDK. They are made again when a
   kernel moves, or for a release, and not for each JDK.
3. *The marks mislead.* 880's pairs are checked there. Here the page shows "own" and "next" in two
   ways, and the key explains them.

## 8. Sequencing

Row 882 waits for 881c2 and for 893c, and through them for 880, 891d and milestone 11. Part B of
row 653 blocks it through 881b. If it is not on master, stop and tell the lead.

**Check again before you start:** (1) the 21 SQL texts are still rows of the coverage view;
milestone 10 may have added aggregates, and then one `GROUP BY` belongs in the set: tell the lead;
(2) whether row 846's graph is on: the emitted IR may then differ from what the SQL suggests, and
the page needs a sentence; (3) the form of `--links` and of `--marks` as they were merged; (4) G2's
number.

### 8.1 Part 882a: the set and its capture

**Title:** `[VARKA-882] Capture the code of 21 expressions on three hosts`
**Branch:** `varka-882a-deep-capture`, from `master`
**Size:** about 850 counted lines: the converter 340, its self-test 250, the suite 150, other 110.

The push starts `try` in the fork, which ends with `deep --try`; that run is the proof that `set`
and the converter work. The pull request links it.

### 8.2 Part 882b: the records

**Title:** `[VARKA-882] Record the code of 21 expressions on three hosts`
**Branch:** `varka-882b-deep-records`, from `master` after 882a merged
**Size:** under 100 counted lines: records are generated.

### 8.3 Part 882c: the pages

**Title:** `[VARKA-882] Show the class and the assembly of 21 expressions`
**Branch:** `varka-882c-deep-pages`, from `master` after 882b merged
**Size:** about 900 counted lines: pages 380, tests 220, 300 removed with the trial tool.

If the trial's tool is larger than planned, delete it in a pull request of its own.

## 9. Outcome

Not started.

## 10. A question for the owner

**May a row of the deep set stay under G2's number, with a written reason?** (a) *Yes, each named
with its share in section 9 and on its page.* One kernel that C2 mixes up does not hold up the
book, and nobody is misled. But G2 is then met with exceptions. Recommended; the lead is asked when
there are more than three. (b) No: the row leaves the set, or the number is lowered for all. G2
stays one plain sentence, but the hardest kernels are the ones that go.

**Answer (1 January 2027): (a).** Each such row has its written reason.
