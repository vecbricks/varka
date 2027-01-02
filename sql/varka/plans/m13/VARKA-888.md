# VARKA-888: The post, and the close of milestone 13

*Planned on 1 January 2027. Code was read at `d900de4e1a4`. Nothing was run for this plan.* `BOOK`
is `sql/varka/book`.

## 1. Where this came from

Row I of `PLAN.md`, its last row, and the closing task that `CONTRIBUTING.md` ("Finding work") asks
of every milestone.

**Done when** the post is published, the results are written into `PLAN.md`, and the milestone's
close is recorded in `sql/varka/plans/README.md`. And the key of the model's questions is deleted:
the provider refused it in a call after 888b merged, and section 9 has the date (3.4).

## 2. The admission check, done

1. **What a close must do is written down**: `CONTRIBUTING.md`, "Finding work": the text that names
   the milestone in flight, the lessons, the generated files on the closing commit, the entry in
   `CHANGELOG.md`, the tag `varka-m13`, worktrees and branches. Row 261 (`m7/VARKA-261.md`) and the
   entry for milestone 8 in `CHANGELOG.md` are the models.
2. **The book is not public before this row.** Row 881 keeps the pages out of the site's index,
   with a line "in work" on each (its 3.6). `varka_book.py build --public` refuses while a listing
   is marked old (`VARKA-883.md` 3.2).
3. **A post is made by `dev/varka_post_page.py`** from Markdown and SVG files. Figures of a post
   have an outline and no fill, and a chart's bars are solid.
4. **Nothing proves G1 and G2 over the whole book in one run.** Each page's links are tested where
   they are made (881, 882, 884). 3.1 adds the one walk that the goal speaks of.
5. **Goal G9 may be open then.** `PLAN.md` 1.1 allows it.

## 3. The design

### 3.1 The goals, one by one

`dev/varka_book.py goals` prints one line for each goal that a tool can decide, and exits 1 if one
fails. A new section 6 of `PLAN.md`, "Results", gets that output and, for the others, the count and
the file that holds it:

| goal | shown by |
| :--- | :--- |
| G1 | `goals`: from `index.html`, by links alone, to the row's page, its class and its assembly, for each of the 21 |
| G2 | `goals`: every page but the overview links to the one above it; and the shares of 882's check, with the rows that are under the number |
| G3 | the faults that 883 planted, from its section 9, and that `check` is clean today |
| G4, G5, G7 | section 9 of `VARKA-887.md` |
| G6 | 889's test of marks and steps over the 21 pages, and 890's check; or the owner's word that 890 was dropped |
| G8 | section 9 of `VARKA-892.md`, with the owner's answer for later changes |
| G9 | section 9 of `VARKA-895.md`, or "open", with what it waits for |

A goal that was missed is written down as missed, with the number reached. Predictions of all
sixteen plans are scored in their own sections 9 by then; the results name how many held.

### 3.2 The release of the book

In this order, each by the lead, and the last after the owner's word:

1. `varka-book-capture.yml` on the closing commit for the rows marked old, on three hosts.
2. Times: row 680's results of the release, if newer ones exist; else the date stands on each page.
3. `varka_book.py check`, `goals`, and `build --public`. The site's font files are held against the
   digests of `BOOK/style/fonts.tsv`, by `sha256sum`. The line "in work" goes.
4. The pages are copied into the site's repository under `varka/`, and the index links them. The
   address goes into `README.md`, `docs/sql-varka.md` and `WALKTHROUGH.md`.
5. On the public address: twenty links by hand, a phone, scripts off. And that `play/typed.html`
   says "off" and gives the command of the local tool, unless row 895 is done.

The copy is made by the same commands for every later release; `dev/varka_ops/README.md` gets them
as a list. When the next one is due is the owner's, at least once a milestone.

### 3.3 The post

`sql/varka/plans/m13/POST.md`, 900 words at most, for readers who know Spark and not Varka. One
story: *a reader picks `hour(t)` and goes down until the single instruction that replaces a loop,
and comes back up.* It opens on that instruction and its measured time. Then: what the book shows,
how it is kept true by checks that fail a build, what three readers did not understand at first and
what was changed for it, and what the book does not say. Three figures from the book. It ends on
the link and on one invitation: type an expression of your own, here if the service is open, else
by the local tool.

- Each number with its file, by `dev/varka_quote_check.py`.
- No word of milestones, rows or tasks. Nothing is promised that is not there.
- A short form for LinkedIn beside it, `POST_SHORT.md`. The owner posts it.

### 3.4 The housekeeping

By the list of `CONTRIBUTING.md`. What is special to this milestone:

- **Item 159** of `m10/SCOPE.md`: steps 1 and 2 are done by 881 and 886, step 3 stands at row 895.
- **The switch to specs first**: if the owner said yes in 892d, `ADDING_AN_EXPRESSION.md` starts
  with the spec, and the plan of milestone 14 says it for its rows.
- **Three dates are handed over** to the next milestone's closing row, as they fall after this one:
  how often the interpreter had to follow the IR (`VARKA-890.md` section 7), how often `looked` was
  asked for (`VARKA-883.md` section 6), and whether anybody uses the service (`VARKA-895.md` 3.6).
- **The key of the model's questions is deleted, and this row owns that.** Its last use is in 888b
  (section 5, point 3), so nobody deletes it before 888b is merged. Then the owner deletes it at
  the provider, and the lead runs `varka_book_ask.py --key-refused`, one short call with the old
  key. When that passes, the lead deletes the file with the key, and 888c writes the date and
  "refused" into section 9, without the key or the account. **888c is not merged without that
  line.** If 888b is given up, the key is deleted in the same way before 888c.
- Lessons for `sql/varka/skills/`: at least how C2 keeps positions, from row 880.
- Rows that are not done move with a reason to a later milestone, and the lead files them.

### 3.5 What is deliberately unchanged

No kernel, no spec, no op count. Row 895 stays open if it is open, and the milestone closes.

## 4. Files

| file | part | what |
|---|---|---|
| `dev/varka_book.py`: `goals` | a | 3.1 |
| `sql/varka/plans/m13/POST.md`, `POST_SHORT.md`, figures | b | 3.3 |
| `dev/varka_book_ask.py`: `--page` and `--key-refused`, with their self-tests | b | 3.4; 5, points 3 and 6 |
| `PLAN.md` section 6; `sql/varka/plans/README.md`; `CHANGELOG.md`; `README.md`; `docs/sql-varka.md`; `m10/SCOPE.md`; `sql/varka/skills/`; `dev/varka_ops/README.md` | c | 3.1, 3.2, 3.4 |

## 5. Tests, and what each is for

1. `goals` in the self-test, on the small book of 883: one link on the way down taken out, one page
   without a link up, one share under the number: each fails with the page's name. An empty set of
   expressions fails.
2. `goals` in the docs job from 888a on, so that G1 and G2 hold after the close too.
3. The post, read by a model through `varka_book_ask.py --page <file>`, since an agent of this
   project knows Varka. This way of the tool is new in 888b: `VARKA-887.md` 3.4 lets it answer over
   the built book alone, and the post is not in it. It sends the text of that one file with the
   question, gives no other tool, and keeps the limit of calls and the record of each; its
   self-test shows that a second file is refused. It uses the key of row 887, and what is left of
   its 20 dollars. The questions: what is it about, what can I do with it? And
   `varka_quote_check.py`.
4. 3.2, step 5, by hand, on the public address.
5. In c: `dev/varka_plan_rows.py check m13`; every row of the table is done, moved or named as
   open; no file but records names milestone 13 as the one in flight.
6. `varka_book_ask.py --key-refused`, in the self-test against a server that is played: it passes
   when the server says that it does not know the key, and fails when the server answers, when it
   says that the limit is used up, and when it does not reply. *A key at its limit is refused too,
   and still exists.*

## 6. The measurement

None new. The size of the site and the seconds of `build --public` are noted in section 9.

### 6.1 Predictions, registered before the run

1. `goals` finds at least one broken way down that the tests of single pages did not.
2. Of the milestone's predictions under two thirds held.

## 7. Risks

1. *The close waits for an AVX-512 draw.* The capture is started a week before. If none comes, the
   rows concerned go out with an older listing only if the owner says so; the tool refuses by
   itself.
2. *The post promises the service.* Its last paragraph has two forms, and the lead takes the one
   that is true on the day.

## 8. Sequencing

Row 888 waits for 887c and for 894c, which gives the page its word "off". **It waits neither for
894d nor for 895**: 895 needs the owner's seven choices, and by G9 no other goal waits for the
owner's choices. Part a needs only 883b, 884c and 885c, and may be built earlier.

**Check again before you start:** (1) the list in `CONTRIBUTING.md`; (2)
`sql/varka/plans/README.md` for the milestone that is next, since 14 may have begun; (3) the site's
form and its index; (4) which rows of the table are still open.

| part | title and branch | size, counted lines |
| :--- | :--- | ---: |
| a | `[VARKA-888] Check that the book leads from a query to its instructions`; `varka-888a-goals`, from `master` | 250 |
| b | `[VARKA-888] Tell how a reader gets from hour(t) to one instruction`; `varka-888b-post`, from `master` after 887c merged | 410 |
| c | `[VARKA-888] Close milestone 13: results, changelog, the public book`; `varka-888c-close`, from `master` after 888b and 894c merged and the key is refused | 350 |

## 9. Outcome

Not started.
