# VARKA-354: Close milestone 8

*Planned 20 November 2026 on master `342ed6851f8`, from milestone 8's row 354 (1.1 item 8). The
close runs after the rows it reads land; this plan writes its steps so they can run then, in the
shape milestone 7's close gave it (`m7/VARKA-261.md`, `m7/PLAN.md` sections 11 and 12, #919 and
#927).*

## 1. Where this came from

`CONTRIBUTING.md` ("Finding work") gives every milestone a closing task as its last row: the
documents that name the milestone in flight corrected, the lessons in the skills files, the
oracles regenerated on the closing commit, the `CHANGELOG.md` entry, an annotated tag `varka-m<n>`,
and the worktrees and branches of merged pull requests removed. Row 354 adds this milestone's own:
1.1 read row by row, the census and the cast matrix regenerated on the milestone's build, and the
README's account updated. Its done-when: each item of 1.1 is met or its gap is named.

The standing decisions this plan follows, each the owner's:

* **The close's five parts** (the owner's decision of 3 October 2026, at milestone 6's end): a tag,
  every document checked against the resolved rows, worktrees and branches cleaned, a changelog
  entry, and a few proposals for him to pick from. A dirty worktree is left and reported; a fork
  branch is deleted only for having a merged or closed vecbricks/varka pull request, never for
  lacking one, since the fork also holds his Apache Spark branches.
* **The close needs no laptop** (the owner's decision of 18 October 2026, superseding for the close
  itself the rule of 4 October that a close regenerates the README's surfaces): from this close on
  it is a documents-only change. It quotes the latest committed surface files with their dates,
  surface regeneration is a row of its own (553 here), the cold-start row quotes the runner pair
  with its spread, and no laptop benchmark arm is queued unless he asks.
* **The census totals are refreshed here, not before** (the owner's decision of 1 November 2026):
  the milestone's text quotes 183 entries and 881 pairs; since row 349's reading they are 180 and
  878, and the close updates them with the other quoted numbers.
* **The tag goes where the close's last fix and post land** (the owner's decision of 18 October
  2026 for milestone 7, taken here as the model): the tag sat on the merge of the post's sources
  behind the fix the close had found, and the close's documents-only pull request merged after it.

## 2. The admission check, done

Read on master `342ed6851f8`, 20 November 2026. The close cannot run yet, and what it will find is
already partly visible:

1. **The rows.** Section 3 of `m8/PLAN.md` holds 240 rows. By each row's first bold marker, the
   rule `dev/varka_issues.py` reads, 103 are **Done**, 62 **Started** and 71 **Planned** (552 and
   553 among them, their marker after a sentence); 180 is marked **From milestone 7**, and 353, 354
   and 355 had no marker before this plan. The close waits on every
   row that 1.1 reads (section 8 below names them), and the owner decides what happens to the rest
   (question 1).
2. **1.1 against today.** Item 2 asks for two thirds of the in-scope entries fused for every type
   and three quarters of the pairs; on 180 and 878 that is 120 entries and 659 pairs, and
   `dev/varka_census.py --summary` reads 65 and 533. Item 3: 42 of the 106 legal cast pairs are
   fused at least in part (`casts_fused.tsv`). Item 5: no math function fuses yet (rows 356 to
   358). Item 7: the post is unwritten (row 355).
3. **Stale documents already known.** The README's status bullet says `DECIMAL` "up to precision
   18" (the owner's decision of 14 October 2026 made it 38) and its Contributing section names
   milestone 8 as the one in flight; `m8/PLAN.md` quotes 183 and 881 in ten places;
   `docs/sql-varka.md`'s Overview and Limitations say three types and no `bigint` (row 353 rewrites
   them); the README's surface tables quote stock 4.2.0 (rows 552 and 553).
4. **The tag and the changelog.** `varka-m6` and `varka-m7` exist, `varka-m8` does not;
   `CHANGELOG.md` ends at milestone 7.
5. **The cleanup.** `git worktree list` shows 159 worktrees and there are 159 local `varka-*`
   branches in the main checkout.

The check would have rejected the row if the close's work were already done or owned elsewhere; it
is not, and only 552 and 553 (the stock comparisons and the surfaces) and 353 (the user table)
take parts of 1.1 item 8 off it.

## 3. The design: the close's steps

Nothing in the engine moves. The order is milestone 7's: the rows are closed or moved before the
tag, so the tagged plan has row 354 alone open; the tag marks the milestone's last code and its
post; and the close's documents, which quote the tag, merge after it. Each step ends in the
command that says it is done.

1. **The rows.** Every row of section 3 reads **Done**, **Withdrawn** or **Moved** (to
   `m10/SCOPE.md` with its plan, as rows 180 and 386 moved at milestone 7's close), on the owner's
   word for each move. Row 180, promotion, is a cadence and moves again. The mirror reads only a
   row's first bold marker, so a move is written at the head of the cell, before **From milestone
   7** in 180 and before the sentence that precedes **Planned** in 552 and 553. These status edits
   are a small pull request of their own, merged before the tag. Row 354 reads **Started** while
   the close runs. Done when `python3 dev/varka_issues.py --plan sql/varka/plans/m8/PLAN.md`
   (dry run) lists row 354 alone as open.
2. **The record.** This file's section 9 scores 1.1 item by item with its evidence, and the
   predictions the plan registered in its own text. The commands per item: (1) for each of the
   thirteen types and both decimal representations: a coverage row for a load, a comparison, a
   choice and an output (`coverage.json`), its Arrow vector in `isArrowBacked` and `allocateVector`,
   `sql/varka/fuzz/types.tsv` with no `Owed` cell (row 352), the emitted-bytes oracle unchanged at
   each lane's landing (the lane rows' records), and the three both-ways measurements with their
   losing arms kept (329, 347, 359); (2) the census counts against 120 and 659, every unfused pair
   with its reason; (3) `casts.tsv` and `casts_fused.tsv`, each of the 106 pairs fused or declined
   with its reason and proof column, and row 368's record; (4) the edge rows' tests, by plan; (5)
   the 27 math entries exact, by `VARKA-345.md` 2.3's three tests; (6) rows 104, 30, 95, 103, 39 and
   89 and catalogue items 32, 33, 34, 55, 93 and 94; (7) the post's address; (8) rows 353, 552, 553
   and this close. Done when every item reads met, or met with a named gap that points at a row of
   `m10/SCOPE.md`.
3. **The numbers.** 183 and 881 become 180 and 878 wherever they are the milestone's current
   count, with the dated originals kept where a sentence records the past; the census and the cast
   matrix are rewritten on the closing commit. Done when `python3 dev/varka_census.py --check` exits
   0, `grep -n '\b183\b\|\b881\b' sql/varka/plans/m8/PLAN.md` lists only dated history, and
   `python3 dev/varka_quote_check.py` finds no orphan.
4. **The documents.** Every sentence that names milestone 8 in flight or carries an older truth:
   the README's status list and Contributing pointer, `CONTRIBUTING.md`'s "as this is written",
   `sql/varka/VISION.md`'s header, `m10/SCOPE.md`'s header, and the skills files the rows overtook.
   The README's numbers are quoted, not regenerated: the surfaces from row 553's committed files
   with their dates, the stock comparisons from row 552's, and the cold-start row from the runner
   pair with its spread. 1.1 item 8 asks for the newest stock feature release at the close, so the
   step first reads the Apache archive's release list; a feature release newer than 4.3.0 is a
   finding for the owner, not a rerun inside the close. Done when the grep of
   `m7/VARKA-261.md` 4 step 3 (`in flight`, `m8/PLAN.md`, `milestone 8`) over the README,
   `CONTRIBUTING.md`, `VISION.md`, the plans' headers and the skills files finds nothing stale, and
   the quote check passes.
5. **The oracles, without a laptop.** The close branch's Build is the evidence: its
   `VarkaEmittedBytesSuite`, `VarkaCoverageSuite` (the coverage table and `coverage.json`), the
   census check and `dev/varka_generated_merge.py --check` fail a stale file with its command. Done
   when that Build is green with no generated file changed by the branch; a red one is a finding
   and a row before the tag, as milestone 7's cold-start regression was.
6. **The lessons.** The lessons of milestone 8's task records that the skills files lack, the
   largest first, into `sql/varka/skills/`; the rest listed as owed by source, as
   `m7/VARKA-261.md` 7 did. Done when `dev/varka_toc.py SKILLS.md --from sql/varka/skills` leaves
   `SKILLS.md` unchanged after the commit.
7. **The debt register.** Each entry of `m8/PLAN.md` section 11 rewritten in the past tense with
   what the sweep found and where it went; fixes in hand go in a pull request of their own before
   the tag, debts without one to `m10/SCOPE.md` items. Done when no entry of section 11 is in the
   present tense without a pointer.
8. **The changelog.** The milestone 8 entry at the top of `CHANGELOG.md`, in the file's style: the
   theme, the counts of rows, the types and the census shares, the wrong answers fixed, what moved
   to milestone 9, and every post's address (the milestone's posts are read from the rows marked
   published, 587's included). Done when the quote check passes on it.
9. **The tag.** An annotated `varka-m8` on master once row 355's post sources and the debt sweep
   have merged, its message the changelog's headline and the posts' addresses; pushed only on the
   owner's word. Done when `git show -s varka-m8` names that merge commit.
10. **The cleanup.** `dev/varka_worktree.sh list` then `gc` for clean worktrees of merged pull
    requests and their local branches; dirty worktrees left and listed in section 9; fork
    branches deleted only for a merged or closed vecbricks/varka pull request. Done when `git
    worktree list` holds only open work and the dirty ones the record names.
11. **The plan's close section and the review.** `m8/PLAN.md` gains section 12, "The close", in
    `m7/PLAN.md` section 11's shape (rows by status, 1.1 item by item, what milestone 9 still
    reads, found at the close inside and outside its scope); row 354 **Done**. A review at the
    close, as `m7/PLAN.md` section 12 was, follows as its own pull request (question 3). Done when
    `python3 dev/varka_plan_lint.py --offline` passes and the issue mirror's dry run closes row
    354's issue.
12. **Proposals.** A short list of further closing items for the owner to pick, per the decision
    of 3 October 2026, in section 9.

### 3.1 What is deliberately not in the close

* Regenerating surfaces or any benchmark (row 553 and the decision of 18 October 2026).
* Opening milestone 9's plan: renaming `m10/SCOPE.md` to a plan is its own task.
* The user support table (row 353) and the post (row 355), which the close reads.

## 4. Files

| file | what |
|---|---|
| `sql/varka/plans/m8/VARKA-354.md` | the record, section 9 |
| `sql/varka/plans/m8/PLAN.md` | the rows' statuses, the counts, section 11's sweep, section 12 |
| `README.md`, `CONTRIBUTING.md`, `sql/varka/VISION.md`, `m10/SCOPE.md` | stale sentences |
| `CHANGELOG.md` | the milestone 8 entry |
| `sql/varka/skills/*.md`, `SKILLS.md` | the lessons |

## 5. Tests, and what each is for

The close adds no test. Its checks are the commands each step ends in, the close branch's Build
(step 5), and `dev/varka_msg_check.py pr` on its pull request body.

## 6. The measurement

None; the close quotes committed files.

### 6.1 Predictions, registered before the close

1. At the close the census reads between 90 and 115 entries fused for every type, short of item
   2's 120, and at least 659 pairs. Today it is 65 and 533. The pairs gain with every type row;
   an entry gains only when its last type fuses, and the 66 in-scope entries that admit `dec`
   wait on the lane pair's rows (359, 360, 363), since the census credits `dec` only when every
   form fuses. The range is the uncertain part: how many of those 66 the decimal rows finish.
2. The document check finds fewer than twenty stale places outside `m8/PLAN.md`'s counts, as
   milestone 7's audit listed fourteen.
3. The close branch's Build is green with no generated file to commit, as milestone 7's oracles
   regenerated byte-identical.
4. The cleanup removes more than 100 worktrees, against 91 at milestone 7's close, since 159 exist
   today.

## 7. Risks

1. The close finds a regression, as milestone 7's did. Step 5's Build is where it shows; the
   owner holds the close for it or files it, and the tag moves behind the fix.
2. Rows keep landing while the close is written, so the counts drift. Steps 2 and 3 are rerun on
   the commit the tag will sit on, and the pull request body names that commit.
3. The documents check is a grep, and a stale sentence that names no milestone escapes it. The
   record reads the README's and `docs/sql-varka.md`'s numeric claims against the census summary
   as well.
4. A worktree removed with uncommitted results. `gc` removes only clean ones, and the dirty ones
   are listed, never forced.

## 8. Sequencing, and what it waits on

The close starts when these rows are **Done**, or moved on the owner's word: every type and
function row that 1.1 items 1 to 6 read (the wave tables of `m8/PLAN.md` 4.1, waves 0 to 4), 352,
368 and 369 (items 1 and 3), 367 (item 5's opt-in mode), 353 (item 8's table), 552 and 553 (item
8's comparisons and surfaces), and 355, whose sources merge before the tag. Row 180 moves; the
harness, CI and test-speed rows of the 400s to 600s that no 1.1 item names are question 1's.

Pull requests, each under 1000 counted lines:

1. The rows' statuses and moves (step 1), before the tag.
2. The debt sweep's fixes, if any, before the tag.
3. The close: steps 2 to 8, 11 and 12, documents and plans only; estimated 600 to 900 counted
   lines, milestone 7's #919 being the model. It merges after the tag.
4. The review at the close, its findings filed where they go.

## 9. Outcome

*Filled at the close; the gates' state on 20 December 2026 is in section 12, and the dispositions
proposed for the open rows are in section 13.*
A dated pre-close audit and the drafts of the changelog entry, row 354's
text, the README lines and the `varka-m8` tag message are in
`results/VARKA-354-close-audit.md` (16 December 2026, master `7f5d1ed5136`); it also lists the rows
whose text is stale, the rows still open that no gate names, and the owner's questions.

## 10. Questions for the owner

1. **Rows still open when the type rows are done.** Recommended: close once every row 1.1 reads
   is done, and move the rest to `m10/SCOPE.md` with their plans and status cells kept, as rows 180
   and 386 moved at milestone 7's close; the alternative, holding the close for all 240 rows, keeps
   milestone 8 open for rows no done-when item needs. Which rows move is the owner's call.
2. **Where the tag sits.** Recommended: milestone 7's shape, on master after row 355's post sources
   and the debt sweep merge, with the close's documents-only pull request after it; milestone 6
   tagged the close's own merge. The owner chose between these once, for milestone 7 only.
3. **A review at the close as its own pull request.** Recommended: yes, as `m7/PLAN.md` section 12
   and #927 did; it found the unread nightly failures there. Not a standing rule yet.
4. **A newer stock feature release at the close.** Recommended: name it as a gap of item 8 and a
   new row, not a rerun inside the close, since the decision of 18 October 2026 keeps benchmarks
   out of it.

## 11. Done when

Each item of `m8/PLAN.md` 1.1 is met or its gap is named in section 9, the census and the cast
matrix are current on the closing commit with the counts quoted as 180 and 878, the documents say
milestone 8 is closed, the changelog entry and the `varka-m8` tag exist, and the worktrees and
branches of merged pull requests are removed.

## 12. The owner's answers of 16 December 2026, and the close's note for rows in flight

The owner answered five questions of milestone 8's close on 16 December 2026; this section is their
record, with the gate list they leave as its sixth item, and it corrects, by date, what sections 2, 3, 8, 10 and 11 say, which are kept as
written (prediction 6.1 (1) is scored at the close, not rewritten).

1. **1.1 item 2 reads met.** The census target (120 entries fused for every admitted type, 658
   pairs: two thirds and three quarters of 180 and 877, since the 13 December decision took four
   optimizer-only entries out of the denominator, so not 659 of 878) is met by building, not closed
   with a named gap: the close waits for the cheapest missing entries to be built. The "named gap"
   escape of this plan's done-when and step 2 no longer applies to item 2, and decision 1 of 27
   November 2026 (`PLAN.md` 12.5) no longer holds for it; the other items keep it. The ranked build
   list is the audit's of branch `varka-354-gaps` (`results/VARKA-354-close-audit.md` section 5), not
   restated here; on master `1d284b77413` the census reads 107 entries and 655 pairs.
2. **`hypot` (#2216, row 751)** merges after its second EPYC 7763 run, which is done; row 751 reads
   **Done** at that merge, with the default of `mathPortHypot` and the figures the pull request
   records. The close's item 5 clause reads from the merged row.
3. **Rows 552 and 553.** Row 552 (stock Spark 4.3.0 comparisons) is finished in milestone 8, on
   runners, and gates the close. Row 553 (the date and `TIME` surfaces against 4.3.0) moved to
   milestone 10, `m10/SCOPE.md` item 148, so 1.1 item 8 is met in part at the close: the README's
   two surface tables stay the dated laptop files with stock 4.2.0, and the changelog and 1.1's
   record name that as the one gap, pointing at item 148. Step 2 (8) drops 553 from the rows it reads and names item 148 as item 8's gap; step 4 quotes the
   README's surfaces from the dated laptop files, with their 4.2.0 column, instead of from row
   553's files; section 8 no longer lists 553 among the rows the close waits for, and lists 552; "surface regeneration
   is a row of its own (553 here)" in section 1 is now item 148.
4. **Row 343 re-cut.** Parts 343b2m and 343b2p are milestone 8 work again and gate the close
   (`VARKA-343.md` A.5.1); E3 (a) changes neither the 2^51 window nor its guard.
5. **Row 774 is in milestone 8** and gates the close, with the parts of `VARKA-774.md` 8
   (774a1, 774a2, 774b, 774c, 774d); the haversine post (row 782) waits for it. The close's
   posts list reads 782 only if it is published before the tag.
6. **The gates**, as the close-path note of `PLAN.md` 12.5 now reads: 342 (342e, the `dt / x` part,
   342r), 343 (343b2m, 343b2p), 751 (#2216), 552, 774 (its parts), the census build list, 355 and
   354.

On 18 December 2026 the census on master reads 131 entries fused for every admitted type and 683
pairs, against the 120 and 658 of item 1: met, and row 751 is done (#2216). The gates left are 342
(the `dt / x` part, 342r), 343 (343b2m's scoring run), 552, 774, 355 and 354.

**State on 20 December 2026**, each gate read against master `7c4e57299ce` (merge dates as the merge commits read in UTC+2; the text of 18 December above, "the gates left are 342, 343, 552, 774, 355 and 354", is kept as the earlier state):

| gate | state | PR (merge commit) | still owed |
|---|---|---|---|
| census build list (item 2) | closed: 131 entries, 696 pairs of 877 against 120 and 658 (683 on 18 December) | #2255 (`62e82a0b770`), #2231 (`df25f4af2d7`) | rerun on the tagged commit (step 3) |
| 751 | closed, row **Done** | #2216 (`6eb42c156e4`, 17 December) | nothing |
| 552 | closed, row **Done** (chain sets A to D against stock 4.3.0, README requoted); row 799 filed from it, merged as #2280 | #2269 (`1af8b25f90b`, 19 December) | nothing |
| 342 | closed, row **Done**: `dt / x` and `dt / f` (#2258, `225b3fff37a`), 342r's results (#2273 `d454e28824b`, #2276 `6fc94c5f06e`), the instruction reading | #2277 (`333aeacc049`, 19 December) | nothing |
| 343 (343b2p, 343b2m, 343b3, 343r) | closed, row **Done**; 343b3 and 343r are gates by the owner's word of 19 December 2026; rule 4.4 scored, `wideConversionForm` defaults to `MAGIC` | #2225 (`905bad576b9`), #2239 (`24c91a71ebe`), #2261 (`1af524f53b6`), #2264 (`76d379b9e55`), #2267 (`2af48c4cd1f`), close #2287 (`7d9497f10ab`, 19 December) | nothing |
| 774 | open: 774a1 (#2219 `9ea3d6698b8`), 774a2 (#2271 `924cb1e0bb2`), 774c (#2274 `8a68c1a73a1`), 774b (#2248 `658729b7ed2`) and 774d (`mathPortSin` and `mathPortCos` on by default) merged | 774d is #2279 (`b020da0266c`, 20 December); 774e is #2298 (open) | Owed: #2298's merge, the haversine and math-surface reruns on master, then row 774 reads Done; the row's own text still says 774d is left, and #2298 owns the row's edit |
| 782 | not a gate; open | #2297 (open) | Owed: the haversine post, merging after #2298; the close reads it only if it is published before the tag |
| 355 | open, **Planned** | none | Owed, as the lead states it from branch `varka-355-figures` (not read here): the census freeze's counts, Figure 5's EPYC 7763 math-surface rerun after 774e, the Handbook's section numbers from the owner |

Not gates, merged since 16 December: #2241 (784c, `stripCalls` on by default, `21aa7e06759`), #2277,
#2280 (799, `c198419a559`), #2281 (795a, `36a83f0bf0f`), #2286 (the triage of 19 December: row 359
**Done in part**, rows 793 and 797 moved to `m10/SCOPE.md` item 150; `6017d5eccab`), #2288
(sweeps, `56ae59172ab`) and, on 20 December, #2279 (774d, `b020da0266c`), #2282 (796a,
`d18141a1dc0`), #2283 (798a, `7c4e57299ce`), #2289 (359d, `d7a1cff9951`), #2290 (794a,
`4daf9cd1202`), #2291 (359e, `6cd9699ba41`), #2293 (795's baseline, `aa86bf33a13`), #2294 (765d,
`27f0587fbd9`) and #2296 (765e, `99f18a46bb4`).

Open pull requests on 20 December, read against master `7c4e57299ce` (the Build is the repository's
Build check as GitHub showed it that day, not re-run): #2298 (774e; its Build failed), #2297 (782;
Build failed), #2292 (795b1; Build failed), #2295 (796b; Build green, conflicting with master) and
#2299 (798b; Build pending). By the owner's answers of 19 December 2026 rows 359's leftovers (now
merged), 765 and 794 stay owed in milestone 8 (answer 1(b)), as do rows 760 and 761 (answer 5(a)).

Row 354 stays **Started**.

**What the rows held by branches in flight need** (as of 16 December; on 18 December 751 and 342e are merged, so
only 342's `dt / x` part and 782 are still pending), written here because this change does not edit
their text (the branches `varka-342e-dt`, `varka-342-dtdiv`, `varka-751-close` and
`varka-782-haversine-post` do): row 342, when it lands, replaces its stale wait on 343b2b (merged
as #2193) and reads **Done** with 342r's results named, or **Done in part** with `dt / x` named;
row 751 reads **Done** at #2216's merge in the shape of rows 747 to 750; row 782, when its post
merges, reads **Done** with the head's "Moved to milestone 10" sentence deleted, not kept (the
mirror reads the first bold marker), and says that the post waited for row 774 and quotes 774d's
numbers if 774 has landed.

## 13. Dispositions of the open rows (20 December 2026)

*Everything in this section is a proposal. Nothing moves, and no row's marker changes for it, until
the owner answers; the move itself is a plan-only pull request on the precedent of #2194 (15 rows to
`m10/SCOPE.md` item 142 on 14 December 2026) and #2286 (19 December 2026).*

Read on master `7c4e57299ce`, 20 December 2026. The rows are those of `m8/PLAN.md` section 3 whose
first bold marker is **Started**, **Done in part**, **Planned** or **Not started**, less the three
gates 774, 355 and 354: 37 rows (14 **Started**, 22 **Done in part**, 1 **Not started**).
`dev/varka_issues.py` keeps the issue of a **Done in part** row open, so each of the 22 must read
**Done**, **Withdrawn** or **Moved** before step 1 of section 3 can finish. Row 180 (**From
milestone 7**, a cadence) is outside the 37: step 1 of section 3 already says it moves again, and
it goes to `m10/SCOPE.md` with the head-of-cell rule.

The dispositions, and what a move does to the row:

* **(a) finish in m8**: a merge or a status-line edit away.
* **(b) Done as is**: the done-when holds on master, or its remainder has no work in it; the
  marker becomes **Done** and the row names what stays open, as rows 597 and 651 did in #2194.
* **(c) move to m9** (`m9/PLAN.md`, the datetime theme).
* **(d) move to m10** (`m10/SCOPE.md`), naming the item the row joins; "new item" means no
  existing item holds it, and the move's pull request writes one (item 150 is the shape). A row
  whose remainder is already in an item takes **Moved to milestone 10** at the head of its cell,
  or **Done** where the merged part meets the row's own done-when and only a gap remains.
* **Not classified**: an owner's word (13 December 2026 for row 646, the answers of 19 December
  2026 for the rest) keeps the row in milestone 8; a disposition other than finishing it needs him
  to reverse it. A reading is given.

### 13.1 The table

| row | what is left | carried by | proposal | reason |
|---:|:---|:---|:---|:---|
| 358 | the committed EPYC 7763 and 9V45 run of `VarkaHyperbolicPortBenchmark`'s `exp` sections that 358g's done-when names; 358g merged as #2235 | none | (d) new item | a runner reading no item of 1.1 names; the item holds the post-merge readings of the 17 December parts (358g, 784e, 791) and points at item 145, which the 9V45 run waits on |
| 646 | part 2, the move of m8's table to `m8/rows/`; the tool merged as #2167 | none | not classified (the owner's word of 13 December 2026) | the owner moved it back to m8 to stop neighbouring-row conflicts; reading: (c) `m9/PLAN.md` 1.4 and 2.6, since the table freezes at the close, so moving it removes no conflict, and m9's table is the one that takes the layout |
| 760 | the done-when's reading of `cosh` and `tanh` (no emitted form) and of the every-row-special clause; 760a, 760b and the 9V45 run merged (#2166, #2226, #2242) | none | not classified (answer 5(a)) | reading: (d), joining the shape dispatch of row 788 (item 142), which waits on this row |
| 761 | 761d, the rescoring of the committed port readings at the unknown level; 761e, `cosh`'s shape dispatch; 761a's EPYC 7763 run; 761a and 761c merged (#2229, #2233) | none | not classified (answer 5(a)) | reading: (d), joining row 788 (item 142) as 760; 761c already covers item 143, which it supersedes |
| 765 | the 9V45 accelerator run under 765e's defaults, and each arm's committed results file with its provenance; 765b, 765d and 765e merged (#2190, #2294, #2296); the first EPYC 7763 run under the new defaults (vecbricks/varka run 50645737583, 20 December 2026, 20M rows, one launch) passed its A/A check at 1.131 ns/row, against 10.3 ns at 2M rows | none | not classified (answer 1(b)) | reading: (a) after the 9V45 run and a results-only pull request committing both runs' files |
| 780 | the full matrix green on master on its schedule, its cost against a third of the full matrix, and a month of runs with no catch outside the cover; #2184 merged | none | (d) item 122 | the done-when needs a month of scheduled runs, and the schedule moves to the fork only with row 522 (item 138); item 122 is the same question |
| 782 | publication of the haversine post | #2297 (Build failed when read) | (a) | it merges after #2298; the row then reads **Done** with the head's "Moved to milestone 10" sentence deleted, per section 12 |
| 784 | 784d, which fits row 783 (item 142) against 784c's runs, and the EPYC readings of 784e; 784a, 784b, 784c, 784e and 784f merged (#2191, #2228, #2241, #2240, #2249) | none | (d) item 142 (row 783) | 784d needs row 783, already moved to that item; the readings join the new item of row 358 |
| 791 | the committed EPYC 7763 and 9V45 run, and the Neoverse N2 run for `tanh`, of the affected sections; merged as #2238 | none | (d) new item | the same runner readings as row 358 |
| 794 | the runs on both runners after row 774's haversine reruns, then the optimizer rule or the closing of the row by the measurement; 794a merged as #2290 | none | not classified (answer 1(b)) | reading: (a) as a results-only pull request after the reruns; the rule itself, if the measurement pays, is a new item |
| 795 | 795b's rest, 795c (the blend) and 795d (the three held tests); 795a merged (#2281), the baseline run (#2293) | #2292 (795b1; Build failed when read) | (d) new item; #2292 merges in m8 | three parts that wait on C2 inlining and runner measurements, and no item of 1.1 reads them; the three zero-allocation tests stay held back meanwhile, as the row says |
| 796 | 796b, whether the scalar `D2L` form joins the default at two lanes (AUTO); 796a merged (#2282) | #2295 (Build green, master merged 20 December) | (a) | its option matrix and the four 796b benchmark runs on an EPYC 7763 the owner holds it on (wide 128 and 256, floating cast, rounding at 128 bits) before it merges |
| 798 | 798b (#2299) declines `dt / x` at two lanes at emit level 3 and adds a `dt * x` section; the mask-free kernels of section 8 (`signum`'s long-lane form, `x / y`'s zero test, the min/max range guard) are not built; 798a merged (#2283) | #2299 (Build green; matrix queued) | (a) for #2299, then (d) item 131 for the mask-free kernels | #2299 merges in m8; the kernels are a cost-model and kernel follow-up no gate needs, beside row 800 |
| 799 | nothing: master's `varka-demo.yml` run 50529403699 on `c198419a559` (19 December 2026) passed its three JDK jobs (`demo (17)`, `demo (21)`, `demo (25)`) and `compiles-times` | none; #2280 merged | (b) | read on 20 December 2026: all four jobs succeeded |
| 104 | option B of the checked multiply (row 611) and option C (row 361, **Done**) | none | (d) item 140 (row 611) | both remainders have owners: 361 is done and 611 moved to item 140 on 27 November; the merged `BIGINT` arithmetic is what the row built |
| 89 | `ym / -1`, a zero or a `long` literal divisor, and the column, fractional and decimal divisors | none | (c) `m9/PLAN.md` 3.1, G3 | "the remaining features of the ANSI intervals" is m9's theme; rows 30, 95 and 103 carry the other divisors there, and the move files this remainder beside them |
| 331 | the larger seeded tree sets of 3.2; the bridge the row named is row 460 | none | (b) | row 460 reads **Done** (24 October 2026) and the boolean column filters, chooses and compares with its coverage rows, so only a test-depth extra remains |
| 337 | 337b, `hash` and `xxhash64` over a decimal above 18 digits | none | (d) item 140 (already there) | moved by the owner's decision 1 of 27 November 2026 under a named gap; the marker flips to **Done** with the gap |
| 344 | 344c (`width_bucket`), `factorial`'s gather arm, the `rint(-NaN)` probe and the measurement against the baseline; 344a3 and 344b merged (#2097, #2106) | none | (d) item 140 (344's line) | item 140's line still lists 344a3 and 344b as unbuilt, which the move's pull request corrects |
| 349 | nothing built; 349c moved to item 140 on 19 December 2026 | none | (b) | the done-when holds for what is built (the row says so, with #1251, #1339 and #1347 and the baseline's runner files) |
| 359 | nothing: 359d (the planted faults and the op-count test) merged as #2289 and 359e (the pair node) as #2291; the 12 cap forms are item 150's | none | (a) | the owner's answer 1(b) kept these leftovers in m8 and they are now merged, so the marker flips to **Done** by a status-line edit |
| 353 | step 4 at the close, the docs build of the cast matrices | none | (a) | step 4 is this close's own work; the row reads **Done** in the close's pull request |
| 393 | a green weekly run on master: the scheduled run of 20 December 2026 failed in the `pyspark-mllib` module group and had one job cancelled (`api`, `catalyst`, `hive-thriftserver`), read by job name only | none | (d) item 138 (row 522) | row 522 moves the scheduled runs to the fork and sits in item 138, which labels it "Moved to milestone 9" but is a catalogue of `m10/SCOPE.md`; the issue-on-failure half is built |
| 403 | nothing of its own: the fix landed and the original done-when is row 434's | none | (b) | rows 434 and 435 read **Moved to milestone 9**, so the gap is named and owned |
| 475 | 3.5, the value shapes with decimal (`ValueShape` is in no main source on master) | none | (d) new item | an architecture clean-up no item of 1.1 names; decimal fuses through the pair nodes (359e) without it |
| 503 | the gate's narrow step | none | (d) item 131 | #1262's hand-written two-lane decline is exactly what item 131 wants the cost model to predict |
| 594 | `VarkaBooleanOutputBenchmark`'s dry run (waits on row 27's step 6) and a dry run on a real AVX2 host | none | (d) item 140 (row 27) | row 27 is **Moved to milestone 10** at that item |
| 720 | the derived configuration list of step 2; row 792's `--select` and the explicit `configs` input are built | none | (d) item 122 | the matrix scoped by what a change can reach is item 122's title |
| 722 | the platform's own run-level status while a job waits | none | (b) | the row says no workflow changes it; the verdict job is built and proven on the fork |
| 735 | the 163 lines the pairing cannot delete: caps of 16 or 32 and `MAX_FUSED_NODES` | none | (d) item 150 | the chain-depth cap is item 150's named gap; the row says its done-when is not met in whole |
| 739 | the observation on a contended four-core runner | none | (b) | the owner's answer 2(a) of 19 December 2026 marked it done in part with the gap named; 55 green runs read the suite far under its budget and nothing can draw the runner on demand |
| 753 | the committed `pow` run on a native 512-bit host | none | (d) new item | the same dispatch serves row 764's twelve-function table, and both wait on item 145 for `exp`; one entry in the item of row 358 |
| 764 | the twelve-function run on an EPYC 9V45 with its per-function table | none | (d) new item | as row 753 |
| 768 | the median CI time of the coverage harness under its target | none | (b) | the done-when has the branch "or the reason it cannot be is stated", and the row states it; the lever left (parallel dynamic tests, which needs `VarkaTestReach` thread-safe first) has no item yet |
| 777 | the entries that still read `dec^` (`dec` fused in part): `zeroifnull`, `in`, `greatest`, `least`, `*`, `try_multiply`, `hash` and `xxhash64` (`census.tsv` on master `7c4e57299ce`, column `fused_in_part`) | none | (d) item 140 (337b's `hash` and `xxhash64`) and item 150 (the chain cap of `*` and `try_multiply`) | read on 20 December 2026: eight entries remain in part, so a status edit alone does not close it |
| 792 | the plan log of a pull request that adds an option | none | (b) | `--select` merged as #2246 with the selftest cases the done-when names; the log is owed to the next such pull request, as the owner's answer 2(a) accepted |
| 800 | the fused forms beyond row 798's three that run under the row path at two 64-bit lanes | none | (d) item 131 | a 128-bit performance arm no item of 1.1 needs, as rows 540 and 543 moved to item 142; the cost model's decline is item 131's |

### 13.2 Counts per disposition

| disposition | rows | count |
|:---|:---|---:|
| (a) finish in m8 | 782, 796, 798 (#2299 only), 359, 353 | 5 |
| (b) Done as is | 331, 349, 403, 722, 739, 768, 792, 799 | 8 |
| (c) move to m9 | 89 | 1 |
| (d) move to m10 | 358, 780, 784, 791, 795, 393, 104, 337, 344, 475, 503, 594, 720, 735, 753, 764, 800, 777 | 18 |
| not classified, kept in m8 by an owner's word | 646, 760, 761, 765, 794 | 5 |
| **total** | | **37** |

Of the 18 in (d), 12 join an existing item (780 and 720 item 122; 393 item 138; 784 item 142; 104,
337, 344, 594 and 777 item 140, 777's capped `*` item 150 too; 735 item 150; 503 and 800 item 131) and 6 need a new one: three items in all, one for
the runner readings of rows 358, 791, 753 and 764, one for row 795's remaining parts and one for
row 475's value shapes. Row 795's pull request #2292 still merges in m8. Row 798 is counted in (a) for
#2299; its mask-free kernels (section 8) go to item 131 beside row 800 when the row closes. Corrected
on 20 December 2026: 799 (its demo jobs read green) moved from (a) to (b), 777 (eight entries still
`dec^`) from (a) to (d), and 796's (a) waits on its matrix and four benchmark runs.

No row defeated the classification. The five not classified (646, 760, 761, 765, 794) are the rows the
owner's words of 13 December (646) and answers 1(b) and 5(a) of 19 December keep in milestone 8:
classifying them as a move would reverse those, and nothing in the rows has changed since to ask him to.

### 13.3 Status lines the merges made stale

Rows with no open pull request were edited minimally in this change: one clause after the row's
opening marker, in the shape of the 16 December clauses ("merged as #n, so 'built on ...' below is
behind master; left: ..."), the marker untouched. These are 358, 760, 761, 765, 784, 791, 794 and
799. Rows with an open pull request are not edited, since that pull request may touch them; the
corrected text, to be written by it or at the merge:

| row | its pull request | corrected text, after the opening marker |
|---:|:---|:---|
| 774 | #2298 | 774a1 to 774d merged, 774d as #2279 (`b020da0266c`, 20 December 2026); left: 774e (#2298), then the haversine and math-surface reruns on master; the row reads **Done** after them |
| 782 | #2297 | the post is drafted on `varka-782-haversine-post` and is #2297; row 774's parts for the `sin` and `cos` arm are merged except 774e (#2298); it merges after #2298 |
| 795 | #2292 | 795a merged as #2281 (`36a83f0bf0f`, 19 December 2026) and the baseline run as #2293 (`aa86bf33a13`, 20 December 2026); 795b1 is #2292; left: 795b's rest, 795c, 795d |
| 796 | #2295 | 796a merged as #2282 (`d18141a1dc0`, 20 December 2026), the run on an EPYC 7763 at 256 and 128 bits committed; left: 796b (#2295), the decision on the default |
| 798 | #2299 | 798a merged as #2283 (`7c4e57299ce`, 20 December 2026), with its 128-bit runs recorded; left: 798b (#2299), which declines `dt / x` at two lanes at level 3, and the mask-free kernels of section 8, which no part builds yet; the other 128-bit losers are row 800's |

Row 359 (**Done in part**) is stale the same way, and its marker is a disposition ((a) above), so it
is not edited here: its text, after the marker, should read "359d merged as #2289 (`d7a1cff9951`)
and 359e as #2291 (`6cd9699ba41`), 20 December 2026: the planted faults, the op-count test and the
pair node are built; the 12 forms the chain-depth cap declines are `m10/SCOPE.md` item 150's".

### 13.4 The owner's answer (20 December 2026)

The owner accepted every proposal of 13.1 as corrected in 13.2, and the readings of the
unclassified rows as follows:

* **(a) finish in m8**: 782, 796, 798 (#2299 only), 359 and 353.
* **(b) Done as is**: 331, 349, 403, 722, 739, 768, 792 and 799; each row reads **Done** with what
  is left named at its head.
* **(c) to milestone 9**: 89, and 646 (reversing the word of 13 December 2026, since the table
  freezes at the close); `m9/PLAN.md` 3.2.
* **(d) to milestone 10**: the 18 rows of 13.2, and 760 and 761 (reversing answer 5(a)), beside
  row 788; all twenty in the new `m10/SCOPE.md` item 151.
* **Kept in m8**: 765, which needs the 9V45 accelerator run and a results-only pull request; and
  794, as a results-only pull request after row 774's haversine reruns, or to milestone 10 if
  those reruns slip past the close.

So milestone 8's open rows are the three gates (774, 355 and 354) and 796, 798, 353, 765 and 794
(*21 December 2026:* 359 reads **Done** since #2300, and 782 since its post was published, so
neither is open; section 14 reads the rest).

## 14. The close's reading of 1.1, and the documents (21 December 2026)

*Drafted on master `08ba0b7d28f` (21 December 2026) before the last pull requests land, so the
close can merge quickly. Each place where an open pull request or run owns the answer reads
`[CLOSE: ...]`: the close replaces it from the merged state, and rereads every number on the tag's
commit (step 3). Nothing here is regenerated; the census and cast figures are
`dev/varka_census.py --summary` read on this commit, the row states `dev/varka_plan_rows.py`.*

### 14.1 `PLAN.md` 1.1, item by item

Counts: 2 items met (1, 2), 5 met in part (3, 4, 5, 6, 8), 1 open (7, the post).

1. **Met.** The seven new types are read and written by kernels in eight representations. The rows:
   329 and 330 (`TINYINT`, `SMALLINT`), 331 and 27 (`BOOLEAN`, its output by #1226 and #1235; steps
   5 and 6 of 27 moved to `m10/SCOPE.md` item 140), 332 (the casts between them), 338 to 340
   (`TIMESTAMP_NTZ`), 341 to 343, 345 and 346 (`FLOAT`, `DOUBLE`; 344 moved to item 151 with its gaps named), 347 to 350 and 359 to 363 (`DECIMAL` on the
   long and on the lane pair), 352 (both fuzzers draw each type: `fuzz/types.tsv` has no `Owed`
   cell), all **Done**. The three both-ways measurements keep their losing arms: 329 (`BYTE` and
   `SHORT`, 11 November), 347 (the decimal load path, 10 December) and 359 (the lane pair's layout,
   **Done** on 20 December). The bytes oracle unchanged at each lane's landing is the lane rows'
   record; the close's own Build runs `VarkaEmittedBytesSuite`, `VarkaCoverageSuite` and the
   generated-file check, and the close merges on it (step 5).
2. **Met**, as section 12 reads it (not a named gap since the owner's answer 1 of 16 December). On
   master `08ba0b7d28f`: 131 of 180 in-scope entries fused for every admitted type, against 120,
   and 696 of 877 pairs, against 658 (65 and 533 on 20 November, 107 and 655 on 16 December, 131
   and 683 on 18 December); 168 entries fused for at least one type. The 181 unfused pairs carry
   their reason in `census.tsv`: 29 of the 66 `dec` pairs are fused, and the entries still
   `dec^` (`zeroifnull`, `in`, `greatest`, `least`, `*`, `try_multiply`, `hash`, `xxhash64`) are
   rows 777's and `m10/SCOPE.md` items 140 and 150. Rerun on master `7dc6367edfd`, the close's
   base, 22 December 2026: unchanged.
3. **Met in part.** 80 of the 106 legal pairs are fused at least in part (`casts_fused.tsv`,
   summary of 21 December 2026); the proofs are the plan's assignment (exhaustion 62, SMT 32,
   sampled 12). Spark's own cast suites agree with the matrix pair by pair: 368's cast half
   (#1636, #1646, #1669). What is left, each with its reason in `casts_fused.tsv`: the 26 unfused
   legal pairs, among them the decimal casts above 18 digits and the float-to-decimal rounding
   (rows 364 and 366, moved to milestone 9 and on to `m10/SCOPE.md` item 154 on 21 December), and the hash suites of 368c, which moved to
   `m10/SCOPE.md` item 140 with row 368.
4. **Met in part.** Delivered: rows 346 (`FLOAT` and `DOUBLE` edges, NaN and both zeros in
   comparison, choice and `IN`), 360 to 363 (decimal rescaling, the precision-loss rule, overflow
   at every precision to 38), 361 (the checked multiply), 365 (casts as vanilla answers) and the
   ANSI error-class comparison on every new type, **Done**. Left: the floating-to-decimal answer
   held to `Double.toString` and the decimal casts' ANSI range rule belong to rows 364 and 366
   (milestone 9), and the rounding band 346 declines (`round`, `bround`, `truncate` over `FLOAT` and
   `DOUBLE`) is `m10/SCOPE.md` item 97. Also left: the floating remainder past a quotient of
   2^53, declined by name (item 141), and part 346p2, the remainder's SMT claim, which is not a
   gate.
5. **Met in part.** The math family is exact by default: rows 345 (the per-lane calls and ports,
   `log1p`), 356 (`atan2`), 357 (the hyperbolic functions), 747 to 751 (`asin`, `acos`, `atan`,
   `atan2`, `hypot`, the defaults chosen by the EPYC runs) are **Done**, and `docs/sql-varka.md`
   names twenty-six fused functions (the plan's 27 entries count `log` twice: its one-argument
   form and `log(b, x)`). Row 774's
   `sin` and `cos` ports are merged (774a1 to 774e, #2298 the last, 20 December) and are on by
   default only at AVX-512 or an unknown level; row 774 is **Done**: the haversine reruns merged
   with #2304 and the math-surface reruns with #2303 (EPYC 7763 and 9V45, master after 774e). Left: the opt-in
   ULP mode has no contracted function, and 367's measurement moved to item 140; row 358's runner
   readings (the `exp` sections on a 9V45) are item 151.
6. **Met in part**, as the note of 25 November counts it. Done: `BIGINT` arithmetic in the three
   modes (104's steps 2 and 3, #1484), `date - date` (39), the bitwise family (item 32, row 335),
   null-safe equality (item 34, row 336), the choice shapes (items 55 and 94, row 333) and `IS
   NULL` over a predicate (item 93, row 334). Counted as milestone 9's: the integral division
   shapes (rows 30 and 95, item 33), the day-time interval expressions (103) and the year-month
   divisions (89, moved on 20 December to `m9/PLAN.md` 3.2). Row 104's option comparison is item
   140's row 611 (item 151).
7. **Open.** The post, row 355, is **Started**: its draft and figures merged as #2303
   (`deb7cf3dca0`, 22 December 2026, before the owner's review, by his answer 2(b) of that day),
   the census frozen at master `6ba300c880a` and Figure 5 redrawn from the math-surface runs of
   21 December; left: the owner's comments and publication. By the owner's answer of 22
   December 2026 (14.9 item 4) the tag comes first: row 355 stays **Started** at the close and the post follows. Published in the milestone and
   named in the changelog: rows 587 (9 November), 754 (11 December) and 782 (21 December,
   https://vecbricks.github.io/faster-spark-math-same-answers/).
8. **Met in part.** Row 353 (the user table: steps 1 to 3 as #1627, the docs build of the cast
   matrices on 10 December; step 4 is this close, **Done** in the close's pull request);
   row 552 **Done** (chain sets A to D against stock 4.3.0, #2269, 19 December); the README's two
   surface tables still quote the dated laptop files against stock 4.2.0: row 553 moved to
   `m10/SCOPE.md` item 148, the one named gap. No feature release newer than 4.3.0 is in the Apache archive's release
   list (read 21 December 2026, step 4). Row 354 is this close.

### 14.2 What stays open at the close, by owner

| what | who owns it | the close reads it as |
|---|---|---|
| row 765 | #2302 (results; marks 765 **Done**), then the 9V45 run | **Done** (21 December 2026, both runs under 765e's defaults) |
| rows 795 (795b1), 796 (796b), 798 (798b) | #2292, #2295, #2299 | 795b1 merged (#2292), the rest in item 151; 796 **Done** (#2295, #2316; its 128-bit default-arm run is item 158); 798 **Done** (#2283, #2299, #2314, #2316; its mask-free kernels joined item 131) |
| row 794 | runs after 774's reruns | **Done** (21 December 2026, by the owner's answer of that day) |
| row 774 | reruns on master | **Done** (22 December 2026: #2304's haversine and #2303's math-surface runs) |
| row 355 | the owner | **Started**: merged as a draft (#2303), published after the tag (14.9 item 4) |
| row 353 step 4 | this close | **Done** in the close's pull request |
| row 180 | cadence | **Moved to milestone 10** at the head of its cell (22 December 2026, step 1) |

### 14.3 The documents against the resolved rows

Read on 21 December 2026. The stale statements found, and what the draft did:

* `README.md`, "Status and roadmap", Milestone 8 bullet: said `DECIMAL` "up to precision 18", no
  closing date, no figures. **Fixed**: precision 38, the census figures with their date, a pointer
  to `CHANGELOG.md`; the date (23 December 2026, the tag's), the figures unchanged at the close.
* `README.md`, the note on the plans' size: "2 MB across 78 files". **Fixed**: 32 MB across 1,026
  files (`du -sk sql/varka/plans` and `find`, 21 December 2026).
* `README.md`, Milestones 4 and 5: no status, where 3 and 6 to 7 read done or closed. **Fixed**:
  "(done)" on the labels (their prose still describes the plans before their re-scopes; left).
* `README.md`, Milestone 10 bullet: "`DateType`, the only type Varka has today". **Fixed** to say it
  was the only type when the census was taken. Its last sentence, "So the milestone is decimals,
  strings as keys, grouped aggregation", still counts decimals as milestone 10's although milestone
  8 built them: **left for the owner** (the milestone's scope is his).
* `README.md`, Milestone 7 bullet: "closed on 17 October 2026"; `CHANGELOG.md`'s heading reads 2 to
  18 October and the `varka-m7` tag's commit is dated 18 October (+0200). **Fixed**: the
  tag message gives "2 to 18 October 2026" and the tag was made on 18 October, so the README
  bullet now reads 18 October.
* `README.md`, the opening paragraph and the "Benchmarks" tables: the paragraph's "coverage is
  uneven" and the tables' "milestone 7 build" are dated or intended (row 553's gap, item 148);
  **left**. A dated census figure could go in the paragraph; left.
* `README.md`, "Contributing": "the milestone in flight is named in `plans/README.md`"; true, and
  `sql/varka/plans/README.md` says "Milestone 8 is the milestone in flight" with `DEFAULT_PLAN` in
  `dev/varka_plan_lint.py` set to `m8/PLAN.md`. **Left**: both change only on the owner's word that
  milestone 9 starts (audit question 5), in the close's pull request or after it.
* `sql/varka/VISION.md` lines 8 to 11 and 205 to 207: `m8/PLAN.md` "(every numeric and temporal
  type)" without a close, and "milestone 8 (`m8/PLAN.md`) adds the numeric and temporal types"
  (present tense). **Fixed**: "closed 23 December 2026" beside m7's; the past tense was already there.
* `CONTRIBUTING.md`, "Finding work": names no milestone, so it is not stale.
* `docs/sql-varka.md`, hand-written parts: the Overview (precision 38 on two representations), the
  math paragraph (twenty-six functions, `mathPortHypot`, 774e) and the config table agree with
  the rows; the generated blocks were not read. **Nothing to fix**; the "milestone 7 build"
  benchmark quote near the end is dated and intended.
* Found on a second pass, on the owner's word of 21 December 2026 to update every doc at the
  close, and fixed in the close's pull request: `sql/varka/ADDING_AN_EXPRESSION.md` named milestone
  8 "the open one" (now it points to `plans/README.md`), `sql/varka/.agents/tools.md` gave the
  lint's default plan as `m8/PLAN.md`, `sql/varka/VISION.md`'s two status notes left milestone 8
  open, the README's milestone 8 bullet listed none of its posts, and `CHANGELOG.md` placed rows
  364 and 366 in milestone 9.
* `ISSUES.md`: does not exist in this tree; the issue mirror is `dev/varka_issues.py`, whose dry
  run is step 11's check.
* `SKILLS.md` and `sql/varka/skills/*.md`: no sentence names milestone 8 in flight (two historic
  mentions of row 375 and of the "milestone in flight" pointer are correct). The lessons of
  milestone 8's records that the skills files lack (step 6) are in 14.6.

### 14.4 The cleanup list

Not executed. `~/varka-ops/scratch/m8-cleanup-list.md` (outside the repository, read on 21
December 2026): 397 clean worktrees of merged pull requests, 1 of a closed one, 1 kept with changes
(`varka-m10-move-w`, one untracked `PLAN.md.resolved`), 4 kept for an open pull request, 120
without a pull request and 8 detached (all kept), 4 local branches of merged pull requests with no
worktree, and 384 fork branches of merged or closed vecbricks/varka pull requests, 2 more whose tip
moved since the pull request head, and 759 fork branches with no vecbricks/varka pull request that
are never listed. All are kept at the close: by the owner's standing word of 21 October 2026, a
worktree is removed only on his request (audit question 3).

### 14.5 The review at the close

By the owner's request of 21 December 2026, the review of the milestone's work is `PLAN.md` 14, as
milestone 7's was its plan's 12: the practices scored, what the numbers show, what the close leaves
unverified, proposals on the compiler, the harness, testing and refactoring, and practices for
milestone 9 with their checks. The owner's answers of that day (`PLAN.md` 14.7) filed milestone 9's
rows 801 to 805, put rows 653 and 646 first in its order, and moved rows 351, 364 and 366 on to
milestone 10 (`m10/SCOPE.md` item 154).

### 14.6 The lessons (step 6)

Six sections were written into the skills files at the close (`SKILLS.md` regenerated, its
`--check` clean), each from re-read sources: in `the-jit.md`, two C2 wrong-answer forms of JDK 25
(rows 396, 491, 716 and 728); in `vector-api-and-width.md`, the lane a value lives in (329, 332,
796); in `testing-and-debugging.md`, a check only as good as its options (#2295, 361, 720) and a
passing check that never ran (475, 334, 348); in `benchmarking.md`, three ways a benchmark times
work it did not mean (765, 613, 549); in `working-in-this-repo.md`, a green conclusion that hides
a red step (356, and a piped check of 21 December 2026).

The audit behind them (six read-only reads of the 189 task records' outcome sections, each
candidate grepped against the skills files) found 99 more, listed below by the file they belong in,
heaviest first, for a later sweep to re-read at the source before writing; the reads are
`file:line` pointers, not verified text. Milestone 7's list of about 140 (`m7/VARKA-261.md` 7) was
never swept either, and the two lists were not compared.

Titles marked [...] were cut at the audit's length limit; the source has the rest.

**`benchmarking.md`**

* `VARKA-552.md:448`, `VARKA-552.md:427`: A benchmark ratio over a moving stock baseline must be
  split by arm; a README ratio can be a [...].
* `VARKA-620.md:230-236`, `VARKA-620.md:246-248`: A scalar control that is not monotone in the swept
  variable makes a "fused over control" decision rule read the control.
* `VARKA-348.md:508-521`: A benchmark section counted as fused when its plan held any Varka node;
  classify by what still runs above it.
* `VARKA-601.md:204-210`: A baseline benchmark's session resolves a named emit level from the host;
  test sessions pin the unnamed one, so a class can pass its suite and differ in the benchmark.
* `VARKA-601.md:176-180`: A split-filter benchmark must run its kernel check before timing, or a
  split whose batches fall back times the row path under the split's label.
* `VARKA-358.md:1882-1884`, `VARKA-358.md:1741-1747`: `StrictMath.pow` allocates 96 bytes a row; its
  `y == 2` fast path allocates nothing, so a constant-2.0 plant proves nothing.
* `VARKA-652.md:191`: A benchmark dispatch can lose its 128-bit CPU to the pool: the vecbricks pool
  served other CPUs to [...].
* `VARKA-599.md:470`: UseAVX=0 forces 128-bit vectors, so a width cannot be inferred from extra JVM
  options that omit MaxVectorSize.
* `VARKA-573.md:162`: Sweep wall-clock does not scale with laptop thread count: the runner was 1.0
  to 1.4x the laptop on narrow sweeps, 2.5 to 3.7x on the float sweep.
* `VARKA-710.md:836-839`, `VARKA-341.md:(23 November reading`: A pair of runs eleven days and a JDK
  build apart cannot show a 15% prediction; the row path alone moves 16-18%.
* `VARKA-602.md:348-352`: A workflow summary block after `java | tee` never runs on a failing night
  under the runner's `bash -e`.

**`build-and-environment.md`**

* `VARKA-639.md:245`: A restored `~/.sbt` boot directory downloads nothing; the repositories file
  reaches sbt itself, not the meta-build's plugins.

**`emitter-and-ir.md`**

* `VARKA-559.md:14-19`, `VARKA-559.md:210-216`: Records that share a child hash and compare in
  2^depth; cache the hash and intern equal subtrees.
* `VARKA-611.md:350-357`, `VARKA-611.md:358-362`: A fix that moves a flag's whole matrix leg to a
  pinned arm must show the arm emits different bytes from its neighbours.
* `VARKA-343.md:3236`: A weight or cost constant pinned in a test goes stale against the emitter;
  hold it to the emitted [...].
* `VARKA-356.md:784`: A lone per-lane call kernel beats the row path by 29-57% for trigonometry, and
  the gain does not [...].
* `VARKA-579.md:30`: A new composition in an existing fuzz draw moves every committed shape after
  it; it goes in a side [...].
* `VARKA-774.md:478`: A ceiling arm for a method over the size budget must lift both limits and set
  [...].
* `VARKA-721.md:82`: An option is local only if every builder of its node kind is in one family; the
  readers alone mislead (`wideConversionForm` reached decimal casts without being named).
* `VARKA-157.md:559-563`, `VARKA-345.md:964-970`: An option only one node kind reads must be left
  out of the general fuzz draws, or it shifts every committed seed.
* `VARKA-346.md:926-934`: Decide whether a pull request moved existing bytes per part with a part-
  parent base, not against the row's pre-row base.
* `VARKA-331.md:412-418`, `VARKA-331.md:463-470`: A bit vector is not a byte a row:
  `BitVector.getTypeWidth()` is 0 and a width-sized segment maps 32 times the buffer.
* `VARKA-375.md:339-346`: A helper method cannot be relied on in a wide kernel: C2 lets only
  `@ForceInline` past the size cutoffs.
* `VARKA-597.md:534-537`: A decline moved from per-arm tests to one reader misses sibling paths that
  skip the reader.
* `VARKA-497.md:376-384`: Spark keeps floating `IN` literals by its own equality, so `-0.0` equals
  `0.0` and every NaN every other NaN.

**`testing-and-debugging.md`**

* `VARKA-414.md:185`, `VARKA-414.md:188`: Spark's `origin` (query context) does not survive
  serialization, so an executor-side fallback loses the `== SQL ==` block.
* `VARKA-346.md:823-836`: Spark's SQL UI store cleans up asynchronously and can delete a new
  execution's stage metrics; a test that reads them pins asyncTracking off.
* `VARKA-495.md:159-162`: `extract[Map]` over a 35-entry JSON object is a hash map, so reading the
  coverage table's columns into a Map loses their order.
* `VARKA-506.md:864`, `VARKA-506.md:786`: A spec template that restates the emitter's decline rule
  by hand drifts; derive the rule from the [...].
* `VARKA-651.md:1760`, `VARKA-608.md:289`: A fixture meant to decline must be shape-checked: Spark's
  optimizer rewrites it into something that.
* `VARKA-651.md:1834`: A test's conf helper must restore absence, not the registered default:
  RuntimeConfig.getOption [...].
* `VARKA-651.md:1833`: Flipping a conf default on needs every suite that asks which conjuncts fuse
  to pin it off, and the [...].
* `VARKA-475.md:277`, `VARKA-475.md:292`: A hand-kept register of type facts drifts while every test
  passes; a harness that recomputes what production computes drifts too.
* `VARKA-618.md:5`, `VARKA-618.md:33`: A test that skips by the host the CI draws makes a
  configuration's coverage depend on the draw; set the probe JVM's width instead.
* `VARKA-349.md:686`: A type-rule sweep that recomputes Spark's formula cannot fail; read the
  quantity off the compiled [...].
* `VARKA-352.md:687`: `WHERE` is a non-reserved word: `FROM fz WHERE (b)` parses as a table alias.
* `VARKA-765.md:212-218`: Under AQE a plan read before the query ran shows row operators, so read it
  after one execution.
* `VARKA-557.md:243-245`: VarkaSuiteRunner's -z and -t filter only @Test methods; a @TestFactory
  runs whole.
* `VARKA-548.md:28-31`, `VARKA-548.md:281-285`: Faults planted through a static mutable field can be
  served by the shape cache under a clean key; they belong in the options record.
* `VARKA-341.md:413-419`: Spark's greatest/least on (-0.0, 0.0) follow subexpression elimination,
  not whole-stage codegen.
* `VARKA-348.md:864-870`: A reachability test must draw at the committed seed, or the night's seed
  fails it for no code [...].
* `VARKA-346.md:729-737`: A range guard over a value computed from a floating input needs a fuzzer
  attempt that draws no special values.
* `VARKA-348.md:1049-1055`: A test position built from `rid < 0 AND (e) = NULL` is folded to an
  empty relation, so no kernel ever sees it.
* `VARKA-577.md:255-257`, `VARKA-442.md:258-263`: A check that cannot answer must stop the run or
  name the reason, never label a verdict or return an empty map.
* `VARKA-338.md:297-301`, `VARKA-495.md:129-134`: A column list copied into several test sources
  fails silently: a missing column put rows in `coverage_rows_skipped` with no error.
* `VARKA-460.md:135-142`: A value node over a condition inherits "skipping" from the condition, so a
  kernel whose only root is that node answers null where Spark answers 1.
* `VARKA-768.md:140-150`: A memo key that drops the tree's origins conflates ANSI errors, because an
  error message quotes the query context of the tree it came from.
* `VARKA-362.md:1024-1026`: A planted fault is caught by some operand classes and missed by others,
  so the plant needs a witness per class.
* `VARKA-365.md:322-336`: Spark's `Decimal.roundToNumeric` answers by the backing of the Decimal,
  which depends on the reader, so one cast changes with a plan's shape.
* `VARKA-505.md:222-230`: A forced-AVX2 platform bin on an AVX-512 host with the guard off did not
  catch the 396 class.
* `VARKA-719.md:110-115`: A fixture that cannot reach a guard's bound leaves the guard's outside
  partition empty.
* `VARKA-358.md:1804-1807`: A planted fault in a speed-path guard cannot fail a bit-exact
  differential; plant it where the bits change.
* `VARKA-605.md:267-269`: A seed names a sample of a table as it stands, so a tier fact read off a
  seed replays only at its commit.
* `VARKA-506.md:851`: A documented invariant ('no operation returns null where the standard raises')
  went false and no [...].
* `VARKA-769.md:99`: A laptop too fast to reproduce a runner-only timeout: show the mechanism with a
  lowered external cap and a pinned core.
* `VARKA-352.md:717`: ANSI narrow-integer arithmetic raises `BINARY_ARITHMETIC_OVERFLOW`, not
  `ARITHMETIC_OVERFLOW`.
* `VARKA-157.md:484-488`, `VARKA-157.md:503-507`: A width-baked kernel's one-lane case needs a JVM
  under MaxVectorSize=8, and an even-lane index formula fails there.
* `VARKA-329.md:1262-1264`, `VARKA-329.md:1291-1293`: A two-arm test must pin both arms, and a
  refusal must cancel the test, not return.
* `VARKA-545.md:246-252`: A differential rerun must compare the run the check recorded, not a re-run
  view: two partitions can raise different conditions whichever task fails first.
* `VARKA-394.md:184-190`, `VARKA-394.md:36-38`: A matrix failure read as "the option slows the
  suite" was the suite's own warm-up waits: predictions about option cost were wrong in both
  directions.
* `VARKA-332.md:601-603`: A hand-run Python/Scala `java.util.Random` over consecutive seeds draws
  nearly the same first value.
* `VARKA-504.md:203-206`: A unit plant that overrides a method in an anonymous subclass of a suite
  is picked up by sbt's discovery, so the stub is a field.
* `VARKA-719.md:115-117`: Spark folds a typed-null comparison to an empty relation before any kernel
  sees it.
* `VARKA-358.md:1845-1846`: A sampling stride must be coprime with the block it samples, or whole
  values never run.
* `VARKA-613.md:263-270`: A hidden second plan: Arrow-cached scan feeds Spark rows, and a declined
  plan with a `ColumnarToRow` is a third nobody measured.

**`the-jit.md`**

* `VARKA-774.md:459`: An allocation read on the rare-lane classes was a harness artefact: settle the
  kernel on every [...].
* `VARKA-557.md:225-228`: CompileCommand exclude does not stop inlining; the held side of a tier
  split needs dontinline.
* `VARKA-576.md:102`: A reference evaluator that computes FLOAT through double quiets a signalling
  NaN, so it is wrong on.
* `VARKA-604.md:287`: A probe that serves one operation per JVM compiles a pruned body; test the
  shape a JVM serving both.
* `VARKA-557.md:217-224`, `VARKA-557.md:229-232`: Scaling thresholds alone never reaches C2 in a
  ten-row test; the factor was 0.0001 and C1 had to be excluded.
* `VARKA-329.md:1112-1118`: The tier gate must not read a kernel's compile level by class name when
  two arms' classes share a name.
* `VARKA-577.md:227-240`, `VARKA-577.md:250-256`: Level 4 is not vector code: read the last non-OSR
  level-4 compile, whose vectors do not arrive boxed from the interpreter.
* `VARKA-695.md:409-420`: An audit census's lines can depend on what ran before them in the JVM, so
  sharding or forcing phases changes the file.
* `VARKA-600.md:225`: With a plain `PrintIntrinsics` run, refusal lines from other compiles
  interleave and cannot be attributed; use `-XX:-TieredCompilation` plus `compileonly`.
* `VARKA-605.md:309-314`: A profile-predicate trap's bytecode is a position in the loop, not the
  failed test's.

**`vector-api-and-width.md`**

* `VARKA-771.md:309`: HotSpot's x86 Math stubs are one stub per function on every tier with no FMA,
  so a Vector-API port [...].
* `VARKA-357.md:783-787`, `VARKA-357.md:736-738`: Math.sinh/cosh are fdlibm (StrictMath) on JDK 25
  but Math.tanh is an intrinsic on x86, and JDK 26 changes sinh.
* `VARKA-104.md:416`, `VARKA-709.md:195`: A refusal keyed on one compiler arm leaves the sibling
  node that builds the same mask fused at two long lanes, unmeasured.
* `VARKA-345.md:1625-1633`: C2 contracts no polynomial into an FMA: 0 vfmadd across 2,089 compiles
  of the ports.
* `VARKA-361.md:746-750`: A spike arm meant to price an emulated multiply tied the native one: C2
  cannot fold the mask but the arm did not separate the forms.
* `VARKA-362.md:866-869`: The two-lane fallback does reach a decimal pair: every pair's load is a
  two-vector `rearrange` that C2 does not lower at two long lanes (142.9 vs 5.4 ns a row).
* `VARKA-358.md:1893-1900`: A port built from mask blends boxes at two long lanes, about nineteen
  times the call it replaces.
* `VARKA-772.md:204-212`, `VARKA-772.md:224-225`: A forced gather at 128 bits boxes and runs 24 to
  30 times slower; the AVX2 gather pays at 256 bits.
* `VARKA-796.md:624-636`: A form that wins unguarded can lose guarded at two lanes: benchmark the
  guarded variants before a default flip.
* `VARKA-342.md:1799`: C2 keeps a Vector API multiply and add as two instructions at every width (no
  `vfmadd`), so `x*y+z` matches Java's two roundings.
* `VARKA-375.md:377-381`: On two-lane x86 the mask-from-word construction allocates more than
  `fromLong` (296 B against 162 B a word).
* `VARKA-796.md:196-206`: Scalar lane reads beat the truncated-magic double-to-long cast 73 times at
  two lanes and tie the assembly at 256.

**`working-in-this-repo.md`**

* `VARKA-617.md:197`: An option-matrix replay must first reproduce the run's own plan: a wrong suite
  list cut 229 bins [...].
* `VARKA-617.md:285`: A stale per-suite timing file under-weighs the suites: a fresh one cut 13.7%
  more bins and a [...].
* `VARKA-717.md:38`: A deadline computed from a plan cannot be right when the plan is low; scaling
  it by cores was checked against the record and rejected.
* `VARKA-563.md:112-116`, `VARKA-563.md:119-124`: A staleness check for generated files should be
  content-addressed, not built on rebase history.
* `VARKA-722.md:154-161`, `VARKA-722.md:195-197`: A run's status reads queued while any job waits:
  GitHub's aggregate, so a verdict job holds the answer.
* `VARKA-460.md:95-106`, `VARKA-331.md (item 8`: A new IR node is found by the defaults gate in
  seven listing tests, not by the compiler's sealed switches.
* `VARKA-570.md:286-288`: The GitHub jobs API answered 502 to pages of 100 jobs and at once to pages
  of 50.
* `VARKA-394.md:138-140`: A runner-class failure cannot be told from the matrix logs: the config's
  own CPU and vector width are not logged.
* `VARKA-610.md:318-322`: Run the regeneration before the matrix when a suite reads `coverage.json`
  at class initialisation.
* `VARKA-570.md:280-285`: Rerunning a job uploads a second artifact of the same name; the download
  takes the newest.
* `VARKA-350.md:2097-2099`: A finding observed on a branch older than a vanilla-behaviour change is
  stale; re-check on master first.
* `VARKA-570.md:267-273`: A TERM to a unit's process group ends its shell before the exit file is
  written.

### 14.7 The owner's answers, 21 December 2026, evening

1. (a) The close's pull request takes a size exception: it is documents only (the lint's default
   plan aside), and the lessons, the debt sweep and the close section stay in it.
2. (a) The residual interval division's `== SQL ==` debt moves to milestone 9 with the interval
   rows (`m9/PLAN.md` 2.8, row 103); the other three debts are `m10/SCOPE.md` item 156. Step 7 is
   met: no entry of `m8/PLAN.md` 11 is in the present tense without a pointer.
3. (a) The issue mirror is applied once, after rows 774, 796, 798, 353 and 355 reach their final
   states; its dry run of 21 December, on this branch, read 13 closes. `varka-issues.yml` applies
   it over every plan on each push to master that touches a `PLAN.md`, so it is applied by this
   pull request's own merge, which therefore merges after those rows' pull requests; the lint's
   default moves to `m9/PLAN.md` in the same merge, so no milestone 8 row is left unlinted. Its good-first list named four rows that are
   all done (81, 247, 253 and 222), so the list is emptied at the close; milestone 9's picks are
   owed.

Also settled that evening: no feature release of Spark newer than 4.3.0 is in the Apache archive
(read 21 December 2026), so the README's stock comparison stands; and row 798's 128-bit run on an
EPYC 9V45 after #2299 was dispatched.


### 14.8 The owner's answers, 22 December 2026, morning

1. (a) A Build whose only red job is `pyspark-mllib, pyspark-ml, pyspark-ml-connect,
   pyspark-pipelines`, failing on `torch.jit.script` (gone in torch 2.16), counts green for a pull
   request that changes no PySpark code, this one and #2314 included. Apache Spark's fixes
   (`bf0248fd763`, a torch pin, and `4686215eefb`) come with the next sync of master.
2. (a) Three rounding forms that read below the row path at two 64-bit lanes on master, outside
   row 796's bar (`factorial` 0.1 times, ANSI `round(l, -3)` 0.9 and 0.6, dense `rint` 0.9; run
   50945493884), move to milestone 10 as `m10/SCOPE.md` item 157.

### 14.9 The owner's answers, 22 December 2026, afternoon

1. (a) Row 796 is marked Done by the close. Its section 10.6 item 1, the `AUTO` arm of
   `VarkaWideConversionBenchmark` at 128 and 256 bits on an EPYC 7763 (runs 51051886326 and
   51051925172, dispatched on master `7502a7228da`), is committed with the close if it has run
   by then. If not, it is named as left in milestone 10, and the close does not wait for it.
2. (b) The post draft #2303 merged before the owner's review (`deb7cf3dca0`). His comments come
   as a follow-up pull request. Publishing waits for his word.
3. (a) The doc of `declineTwoLaneConditions` names row 796's three two-lane declines in milestone
   8 (#2315).
4. (b) The tag comes before the post: row 355 stays **Started** at the close, the changelog and
   the README count three posts, and the milestone's own follows the tag.

Later the same evening:

5. (a) The close carries the date of its merge and tag, 23 December 2026, as milestone 7's
   README was corrected to its tag's date (14.3); if the merge or the tag slips past that day, every
   copy of the date (the changelog, the README, `VISION.md`, `plans/README.md`, row 354 and 14.3)
   moves to the tag's date in a follow-up. The tag `varka-m8` is made on the close's merge
   commit as soon as its Build is green, by the owner's word given in advance.
6. (b) The post's pull request #2317 (the measurement notes moved to a linked page, the cast grid
   and the decimal lane pair) merges on a green Build; the owner's comments come after it.
