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

*Filled at the close; the gates' state on 20 December 2026 is in section 12.*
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

**State on 20 December 2026**, each gate read against master `21aa7e06759` (merge dates from GitHub, UTC):

| gate | state | PR (merge commit) | still owed |
|---|---|---|---|
| census build list (item 2) | closed: 131 entries, 683 pairs against 120 and 658 | #2255 (`62e82a0b770`), #2231 (`df25f4af2d7`) | rerun on the tagged commit (step 3) |
| 751 | closed, row **Done** | #2216 (`6eb42c156e4`, 17 December) | nothing |
| 552 | closed, row **Done** (chain sets A to D against stock 4.3.0, README requoted); row 799 filed from it, merged as #2280 | #2269 (`1af8b25f90b`, 19 December) | nothing |
| 342 | closed, row **Done**: `dt / x` and `dt / f` (#2258, `225b3fff37a`), 342r's results (#2273 `d454e28824b`, #2276 `6fc94c5f06e`), the instruction reading | #2277 (`333aeacc049`, 19 December) | nothing |
| 343 (343b2p, 343b2m, 343b3, 343r) | closed, row **Done**; 343b3 and 343r are gates by the owner's word of 19 December 2026; rule 4.4 scored, `wideConversionForm` defaults to `MAGIC` | #2225 (`905bad576b9`), #2239 (`24c91a71ebe`), #2261 (`1af524f53b6`), #2264 (`76d379b9e55`), #2267 (`2af48c4cd1f`), close #2287 (`7d9497f10ab`, 19 December) | nothing |
| 774 | open: 774a1 (#2219 `9ea3d6698b8`), 774a2 (#2271 `924cb1e0bb2`), 774c (#2274 `8a68c1a73a1`) and 774b (#2248 `658729b7ed2`) merged; the row's own text on master is stale | 774d is #2279 (open) | Owed: #2279's merge (`mathPortSin` and `mathPortCos` on by default), the reruns, then row 774 reads Done |
| 782 | open | none | Owed: the haversine post after 774d |
| 355 | open, **Planned** | none | Owed: the post sources (branch `varka-355-figures`, to be refreshed to master), numbers last |

Not gates, merged since 16 December: #2241 (784c, `stripCalls` on by default, `21aa7e06759`), #2277,
#2280 (799, `c198419a559`), #2281 (795a, `36a83f0bf0f`), #2286 (the triage of 19 December: row 359
**Done in part**, rows 793 and 797 moved to `m10/SCOPE.md` item 150; `6017d5eccab`) and #2288
(sweeps, `56ae59172ab`).

Open work, none of it a gate by any recorded word: 796a (#2282), 798a (#2283), 359d (#2289) and
359e (#2291), 794a (#2290), 795b (being built) and 765 (accelerator runs in flight); by the owner's
answer 1(b) of 19 December 2026 rows 359 (its leftovers), 765 and 794 stay owed in milestone 8.

Row 354 stays **Started**.

**What the rows held by branches in flight need** (as of 16 December; on 19 December #2277 and #2287 merged, so rows 342 and 343 read **Done** and only 774d and 782 are pending; on 18 December 751 and 342e are merged, so
only 342's `dt / x` part and 782 are still pending), written here because this change does not edit
their text (the branches `varka-342e-dt`, `varka-342-dtdiv`, `varka-751-close` and
`varka-782-haversine-post` do): row 342, when it lands, replaces its stale wait on 343b2b (merged
as #2193) and reads **Done** with 342r's results named, or **Done in part** with `dt / x` named;
row 751 reads **Done** at #2216's merge in the shape of rows 747 to 750; row 782, when its post
merges, reads **Done** with the head's "Moved to milestone 10" sentence deleted, not kept (the
mirror reads the first bold marker), and says that the post waited for row 774 and quotes 774d's
numbers if 774 has landed.
