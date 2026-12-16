# VARKA-354: the milestone 8 close, audited and drafted

*16 December 2026, on master `7f5d1ed5136` (#2213 merged). Row 354 of `m8/PLAN.md`; the plan is
`m8/VARKA-354.md`, in the shape `m7/VARKA-261.md` gave a close. This file is a plan-only
deliverable: it edits no row of the table and no live document, so it cannot conflict with the
pull requests in flight. It holds (1) the audit of every row against master, (2) the drafts the
close will land, and (3) the questions. Nothing here regenerates a surface or runs a laptop: every
number is quoted from a committed file with its date, per the owner's decision of 18 October 2026.*

**Rows held by in-flight work, read and not edited.** 342 (342e `dt * x` on `varka-342e-dt-product`, then
342r), 751 (`varka-751-close`), 355 (`varka-355-figures`), 772 (#2212, its results), 782 (the
haversine post on `varka-782-haversine-post`). Their proposed text is in 1.4. Row 790 (#2211) and
356 (#2213) merged while this was written and read **Done** on master.

## 1. The audit

### 1.1 The table today

`python3 dev/varka_plan_rows.py table m8` prints 361 rows (the table is still in `PLAN.md`; the
`rows/` folder `VARKA-646.md` plans does not exist for m8, so a row edit is a line edit and
neighbouring rows conflict). By first bold marker: 202 **Done**, 50 **Moved to milestone 9**, 48
**Moved to milestone 10**, 2 **Withdrawn**, and 59 open: 37 **Started**, 17 **Done in part**, 3
**Planned** (354, 355 and 553), 1 **Filed** (757) and 1 **From milestone 7**
(180). `dev/varka_issues.py --plan sql/varka/plans/m8/PLAN.md` (dry run) reads the same: it would
close 12 issues and keep 307.

**The gates, as the owner's list stands (`PLAN.md` 12.5, last paragraph, and the brief of today):**
done on master are 339, 343 (#2193, 343b2b), 356, 361, 708, 747 to 750 and 790. Open: 342, 751,
355 and 354 itself. One of them, 343, still reads open in the table, below.

### 1.2 Stale gate rows

| row | says | master has | proposed |
|---|---|---|---|
| 343 | **Started**, "343b2b is built ... this branch B (`varka-343b2b-avx2`)" | 343b2b merged as #2193 (the brief; 343b2a2 as #2060) | **Done**, with the merge named; its opening sentence rewritten in the past tense. Gate row, so the owner's word that 343 is closed is the brief's; the row's own done-when is not re-read here. |
| 356 | **Done** | #2213 merged | none |
| 790, 361, 339, 708, 747 to 750 | **Done** | merged | none |

### 1.3 Stale non-gate rows

"Stale" means the row's own text says the work is on a branch, in part, or left, while a pull
request of that row has merged. A merged pull request does not make a row **Done**: the done-when
is read. Plan-only and row-filing pull requests (777 and 779 "Add rows", 720 "Plan") are not
work and are left out. The last column is the proposal, for the owner's word; none is applied.

**Merged, the done-when met by the merge or by committed evidence: propose Done.**

| row | what the text still says | evidence on master |
|---|---|---|
| 719 | Started, "built on `varka-719-harness-pair`" | #1941 |
| 723 | Started, "built on `varka-723`" | #2154; the row's plan records the outcome |
| 734 | Started, "built on `varka-734-session-width`" | #2030; its done-when is the test |
| 738 | Started, "built on `varka-738-work`"; done-when "green on CI" | #2049 |
| 740 | Started, "built on `varka-wd540-work`"; done-when "passes ... which it does here" | #2055 |
| 743 | Started, "built on `varka-743`" | #2155; the done-when is the two tests |
| 746 | Started | #2068 |
| 785 | Started, "left: the committed runs" | #2183 (the arms) and #2185 "Add the haversine ceiling runs on three hosts": the left clause is met |

**Merged, with an observation still owed in the done-when: propose "Done, observation owed" or
read the run history first.** Each one's merge is stated as "built on branch X" in the text.

| row | merged | the observation its done-when waits for |
|---|---|---|
| 736 | #2027 | the next scheduled run of the weekly matrix prints the skip line |
| 737 | #2036 | the option matrix's bin on a four-lane EPYC 7763 runs the suite green; weights refreshed with `--update-weights` |
| 739 | #2050 | the census suite passes on a contended four-core runner |
| 744 | #2065 | the next `sql 3 of 3` run passes the 200-draw test; weights refreshed |
| 745 | #2067 | two quick pushes to one branch leave one Build and one matrix run (many pushes have happened since: readable from `gh run list`) |
| 762 | #2109 | the option matrix reruns the unit green under both configurations |
| 766 | #2111 | #2050's next matrix confirms on a runner |
| 769 | #2148 | a pinned-core local run and the scoped run's raised caps; cost against `step-budget.tsv` |
| 775 | #2162 | the option matrix (the row says "left: the option matrix") |
| 780 | #2184 | the full matrix green on master and the cover's cost, per the done-when |
| 789 | #2182 | committed EPYC 7763 and 9V45 runs of `VarkaHaversineBenchmark` (the row says "left: the committed EPYC runs") |

**Merged, the row is a part-done row and the text is behind: re-mark or rewrite.**

| row | stale text | master |
|---|---|---|
| 344 | the leading sentence (27 November) says 344a3 and 344b are "on no branch, moved to `m10/SCOPE.md` item 140"; the later segments say they were built | #2097 (344a3, `BIGINT` at a negative scale) and #2106 (344b, `floor`/`ceil` over a double, `factorial`) merged on 11 and 13 December. What is left, per the later segment: 344c (`width_bucket`), `factorial`'s GATHER arm with its census cell, the `rint(-NaN)` probe. The leading sentence and the item 140 pointer need the same reading. |
| 715 | "715c built on `varka-715c-pow`, dry run green, not pushed, 9 December" | #2037 "Add pow's two arms to the stack sweep" merged |
| 752 | "left: the laptop dry run ... and `pow`'s arms, which arrive with #2040" | #2076 (the harness) merged; row 764's #2120 builds all four arms for twelve functions; #2040 is merged |
| 753 | **Done in part**, left: `pow`'s four arms | #2092 measured the three hyperbolics on EPYC 9V45 (run 48633342835); `pow` is in 764's table, so the left clause may be met by 764 |
| 778 | Started, "built on `varka-778`" | #2172; the text says `zeroifnull` over `dec` "stays in part": propose **Done in part** |
| 779 | Started, "built on `varka-779`" | #2181; "`dec` in part": propose **Done in part** |
| 784 | "784a built on `varka-784`; left: 784b to 784d" | #2191 (784a) and #2209 (the haversine benchmark's strip arms, 16 December) merged; 784b (strips under a condition, which the atan2 port's arm waits on), 784c and 784d still owed |
| 760 | "760a built on `varka-760`" | #2166 (760a, `sinh`) merged on 16 December; `cosh` and `tanh` and the EPYC 9V45 run owed |
| 770 | "part 770a built on `varka-770`"; "the remainder is 770b" | #2150 (770a) and #2163 (770b) merged; the done-when's committed 512-bit run is the open part |
| 777 | "777a and 777b built on `varka-777a`" | #2188 "Record why `*` keeps partial DECIMAL credit" is on master; #2188 (15 December) is the `varka-777a` branch, carrying 777a and 777b; the head sentence is stale, the row reads Done or Done in part by its done-when (the 24 entries fused or named) |
| 765 | Started | #2113, #2134 and #2190 merged; the done-when needs each arm's committed results file; the Gluten and Comet arms ran on 4.2.x (recorded in #2134) |
| 646 | Started, plan "nothing else is built" | #2167 merged (the row tool, `varka_plan_rows.py`); the move of the table to `rows/` for m8 is not done, so 646's second pull request is open. This also decides how the close edits the table (question 1) |
| 349 | Started, "left: 349c" | #1251, #1339 and #1347 merged in November; 349c (`decimalMulIntInputs`) still owed; no close-path note |
| 359 | Started, left: "the pair-load node, the planted faults and the op-count test" | 14 pull requests merged; the rest named left stays |

**Rows whose text is not behind** (the state is the work's): 89, 104, 331, 337, 353, 393, 403, 475,
503, 594 (all **Done in part** with a named remainder; 12.5 says 104 was read as done and marked **Done in part** on 28 November), 720, 722, 735, 768 (CI rows, **Done in part** with the platform or a lever named).

### 1.4 Proposed text for rows held by in-flight work (not applied)

* **342** (`varka-342e-dt-product`): when 342e lands, replace "342e (`dt * x`) waits for 343b2b to merge"
  with the merge and its pull request; 343b2b is on master, so the wait clause is stale today.
  At the close the row reads **Done** with 342r's results named, or **Done in part** with `dt / x`
  named if 342q's second half is not built (the row says `dt / x` waits with `dt * x`).
* **751** (`varka-751-close`): **Done** when the measurement decides the default, in the shape of
  747 to 750 (the default of `mathPortHypot`, the two 256-bit EPYC 7763 runs, the bytes oracle
  regenerated). Row 751 reads **Started**, with the flag off, until then.
* **355** (`varka-355-figures`): **Done**, with the post's address and its publication date; the
  sources merge before the tag. Its `POST_EVERY_NUMBER.md` draft opens "Of the 66 of Spark's scalar
  functions that take a `DECIMAL`, 46 have a fused coverage row ... yet the census credits only 8",
  numbers read on `f1c0dcc34fc`: they move with every merge, so the draft is refreshed from the
  census at the freeze (the census summary today reads 107 of 180 and 655 of 877).
* **782** (`varka-782-haversine-post`): master still reads **Moved to milestone 10** (14 December,
  item 142); the owner's word of 15 December brought it back to this milestone. When the post
  merges the row reads **Done**, with the head's move sentence deleted, not kept (the mirror reads
  the first bold marker, and it is the stale one).
* **772** (#2212): 772a and 772b are built; the results pull request is open; the row reads
  **Done in part** or **Done** by what #2212 records.

### 1.5 Open rows that are not gates, and what the close-path note says

`PLAN.md` 12.5 (27 November, with its 10, 14, 15 and 16 December paragraphs) names gates, rows moved
to milestone 9 (577, 604, 579, 609, 646) and 10 (34 rows, 344's, 337's and 345's unbuilt parts,
and on 14 December 773, 774, 776, 781 to 783, 786 to 788, 540, 543, 574, 640, 618's leftover, 623,
597 and 651's leftovers: `m10/SCOPE.md` item 142). It says nothing about the rows below, which were
filed after 27 November or read as neither gate nor moved. **No close-path note** is the finding
for every row in this list; I assigned none to milestone 10.

| rows | state | what the close-path note says | the question it raises |
|---|---|---|---|
| 552 (4.3.0 stock comparisons), 553 (surfaces on runners) | Started, Planned | 12.5 does not list them as a gate or a move. 1.1 item 8 and `VARKA-354.md` 8 name both as rows the close waits for. 553 has no branch. | Top question: the README's surfaces quote stock 4.2.0 on the milestone 7 build, so item 8 is met only as a named gap unless these run. |
| 349, 359 | Started | none (the decimal chain's 360 to 363 are done; these are the older halves) | owed parts named in 1.3 |
| 89, 104, 331, 337, 344, 353, 393, 403, 475, 503, 594 | Done in part | 337 and 344: moved in part to item 140 (decision 1); 104: read as done, marked Done in part on 28 November; 353: "step 4 at the close" (this close) | re-mark or move the remainder |
| 646 | Started | 12.5: moved to milestone 9; 13 December: moved back by the owner's word | the move to `rows/` for m8 (question 1) |
| 715, 752, 753, 760, 761, 764, 765, 770, 772, 775 | Started or Done in part | none (the math-port track after 10 December) | each has a named remainder in 1.3; 761 and 757 have no work |
| 757 | Filed | none | nothing built: a plant the label rerun cannot see |
| 761 | Started, "the task itself has not begun" | none | nothing built |
| 777, 778, 779 | Started | none | census moves; part of item 2's count |
| 780, 784, 785, 789 | Started | none | CI cost (780) and the haversine track; 784 has parts b to d owed |
| 719, 720, 722, 723, 734 to 740, 743 to 746, 762, 766, 768, 769 | Started or Done in part | none; CI and tooling rows | 1.3's tables |
| 180 | From milestone 7 | `VARKA-354.md` 3 step 1: "Row 180, promotion, is a cadence and moves again" | move to milestone 10 or 9 with the head-of-cell rule |

The close-path note's own last sentence reads "On 16 December 2026 row 356 is done, so 10 gates
remain: 342, 343, 354, 355 and 361, and the ports 747 to 751". It is stale on its own date: 343
(#2193), 361, 747 to 750 and 790 have merged, so four remain (342, 751, 355, 354); the close ends
the note with a dated sentence.

### 1.6 The census and the casts against 1.1, on master `7f5d1ed5136`

From `dev/varka_census.py --summary` (the census files last changed on 16 December, `3f309475b6b`):
180 in-scope entries; **107** fused for every admitted type, 163 for at least one; **655 of 877**
pairs fused. The plan's thresholds after the 13 December decision to take four entries out of the
denominator (the summary counts 180 and 877, not 180 and 878) are 120 and 658 (two thirds of 180,
three quarters of 877); the gap is 13 entries and 3 pairs. By the owner's decision of 27 November
(12.5, decision 1) the thresholds are not a gate and the close states the gap; the pairs by type
(`bool` 32 of 40, `byte` 58 of 77, `short` 58 of 77, `int` 73 of 92, `bigint` 69 of 87, `float` 46
of 64, `double` 81 of 100, `dec` 8 of 66, `date` 51 of 62, `ntz` 52 of 53, `time` 36 of 48, `ym` 45 of 54, `dt` 46 of 57) say
where: `dec` is the gap, since the census credits it only when every form fuses (the reason row 777's
text records). The pair count is one row of 777 to 779's census work away from 658.

Casts: `--summary` reads 169 ordered pairs, 106 legal, **80 fused at least in part** (`casts.tsv` and `casts_fused.tsv`, last changed on 9
December 2026, `d100198939e`). That is 42 on 20
November, against item 3's every-pair target: the gap is named per pair in `casts_fused.tsv`, each
pair with its mode and its reason.

## 2. The drafts

Everything below is text for the close's own pull request, to land after the gates; the numbers
are today's and are rewritten from the committed files at the close, dated.

### 2.1 The `CHANGELOG.md` entry (to go above Milestone 7)

```
## Milestone 8: every numeric and temporal type (17 October to <close date> 2026)

Tag `varka-m8`. Plan: [`sql/varka/plans/m8/PLAN.md`](sql/varka/plans/m8/PLAN.md),
<n> task rows: <n> done, 50 moved to milestone 9, <n> moved to milestone 10, <n> withdrawn, and
the close. (Counts from `dev/varka_plan_rows.py table m8` at the close; 202 done, 50, 48 and 2 on
16 December 2026, before the gates below.)

* **Seven new types, in eight representations.** `BOOLEAN`, `TINYINT`, `SMALLINT`, `FLOAT`,
  `DOUBLE`, `TIMESTAMP_NTZ` and `DECIMAL` up to precision 38, as an unscaled long to 18 digits
  and as a 128-bit lane pair above, each read and written by kernels with a coverage row, an
  Arrow vector and the fuzzers drawing it. The three machine-dependent representation questions
  built both ways and measured, the losing arms kept.
* **A census that counts.** Of 180 in-scope entries of `m8/census.tsv`, <107> are fused for every
  type they admit and 655 of 877 entry-and-type pairs are fused, against 65 and 533 when the
  census was first read on 20 November. The two-thirds and three-quarters targets (120 and 658)
  were taken as a named gap, not a gate (27 November); every unfused pair carries its reason, and
  the gap is the 58 `DECIMAL` pairs the census credits only when every form fuses. The users'
  support table is generated from it (`docs/sql-varka.md`).
* **The cast matrix.** <80> of the 106 legal pairs fused at least in part under LEGACY, ANSI and
  TRY, each proven as the plan assigned (exhaustion to 32 bits, SMT proofs for 64-bit integers,
  sampled regions and the fuzzer for floating sources).
* **Math, bit-exact by default.** Every math function fuses in the form Spark computes: per-lane
  `StrictMath` or `Math` calls, and lane-wise ports of fdlibm, each behind an emit flag whose
  default the EPYC measurement chose: on for `asin`, `acos`, `atan` and `atan2` (rows 747 to 750)
  <and `hypot`: 751>, and as the rows 345, 357 and 358 record for `exp`, `expm1`, `log`, `log10` and
  `log1p`; off for `sinh`, `cosh`, `tanh` and `pow`, whose ports exist, are measured and lose to
  the per-lane call on some input classes <verify each default against its row at the close>; the
  ULP contract is an opt-in mode, off. The JDK's own answers
  differ between JDK 21 and 25 and between x86 and Arm, which the first post says.
* **The existing types filled in.** `BIGINT` arithmetic in all three modes; `date - date`;
  <the day-time and year-month interval expressions: 342>; `hash` and `xxhash64`; a fused
  `COUNT(*)`, and the pi query as the demonstration.
* **Wrong answers found and fixed.** <from the rows' records: the C2 miscompile of the mask round
  trip on AVX2 (row 396, an upstream HotSpot bug), the decimal scale-down ignoring a NULL in
  words its limbs never read (363), the ANSI double rule (364a0), the constant log base evaluated
  without a guard (358); the close lists each with its row>.
* **CI cost cut.** A pull request's matrix scoped to the suites and the configurations its change
  reaches, a terminal verdict for the matrix run, superseded runs cancelled, a core matrix on pull
  requests and the full one on master (rows 720, 722, 723, 745, 780).
* **<n> posts.** [Your sin() depends on your JDK and your instruction set](https://vecbricks.github.io/your-sin-depends-on-your-jdk/)
  (9 November; the slug is the directory in the site checkout, which carries the title), "Eight lanes at once: where a fused math port wins" (row 754: address to be filled
  from the site; not in the checkout of `vecbricks.github.io` on 16 December), *One engine, every
  number* (row 355) and the haversine post (row 782) <if published>.
* **What moved.** 50 rows to milestone 9 and <n> to `m10/SCOPE.md` (item 140's unbuilt ports and
  decimal remainders, item 142's late rows); the 4.3.0 stock comparisons and the surfaces
  (rows 552 and 553) <moved or done: question 2>.
```

The close's own regressions or findings, if any, go in an entry as milestone 7's cold-start did.

### 2.2 Row 354 as it will read at the close

```
| 354 | **Done** (<close date> 2026, `VARKA-354.md` 9 and `PLAN.md` 14, the close: 1.1 read item by
item, each met or its gap named (item 2's 13 entries and <n> pairs, item 3's <n> pairs, item 5's
<hypot>, item 8's surfaces: rows 552 and 553), the documents corrected, the census and the cast
matrix on the closing commit, the lessons, the debt register, the `CHANGELOG.md` entry, the tag
`varka-m8` on <sha>, the cleanup per the owner's word on keeping merged work). **Planned** (...the
text as today...) | ... |
```

`PLAN.md` already has sections 12 (the review) and 13 (the floating track), so the close's section
is **14, "The close"**, not 12 as `VARKA-354.md` 3 step 11 says; step 11 and section 4's file table
are corrected in the same pull request, in the shape of `m7/PLAN.md` 11: rows by status, 1.1 item
by item, what milestone 9 still reads, found at the close inside and outside its scope.

### 2.3 The README lines the close updates (quote, never regenerate)

| where (`README.md`) | today | at the close |
|---|---|---|
| "Milestone 8" bullet, "Status and roadmap" | no "closed on" date; "`DECIMAL` up to precision 18" | "closed on <date>"; precision 38 (the owner's decision of 14 October); the census share and the cast count, each with the date of its file; the posts as links; a pointer to `CHANGELOG.md` |
| "Milestone 9" bullet | "what milestone 8 leaves of the intervals, `TIME` and `DATE`" | unchanged in meaning; says milestone 9 is next and which rows it carries from 8 (the 50) |
| intro, line 11 and the census sentence | names the census and the thirteen types, "the coverage is uneven" | one dated figure: 107 of 180 entries and 655 of 877 pairs on `7f5d1ed5136`, 16 December 2026, from `dev/varka_census.py --summary` |
| "Contributing" | "the milestone in flight is named in `sql/varka/plans/README.md`" | unchanged, but `plans/README.md`'s "Milestone 8 is the milestone in flight" must change in the same pull request, to milestone 9 only on the owner's word that 9 is started (question 5) |
| "Benchmarks" tables, lines 67, 117 to 153, 212, 252, 312 to 360, 429 | stock Spark 4.2.0, "on the milestone 7 build" | **left as dated**: rows 552 and 553 are not built, so 1.1 item 8's comparisons against the newest stock release are a named gap, with one sentence at the head of "Benchmarks" saying the tables quote the milestone 7 build against stock 4.2.0 and why. The README's rule is "quotes 4.2.0 only where it says so on purpose": the sentence is that purpose |
| "A note ... (2 MB across 78 files)" | plan size and file count | recount (`du -sk sql/varka/plans` reads 31 MB today) |

The other documents `VARKA-354.md` 3 step 4 names: `CONTRIBUTING.md` (lines 29 and 38, "as this is
written"), `sql/varka/VISION.md` (header lines 8 to 11 and 205 to 207, which name `m8/PLAN.md` as in
flight), `m10/SCOPE.md`'s header (its "milestone 8" reads "this milestone" except where dated), and
`sql/varka/plans/README.md` ("The milestone in flight" section). `docs/sql-varka.md`'s Overview and
Limitations were rewritten by row 353 (#1627).

### 2.4 The annotated tag `varka-m8` (not created; not pushed)

```
Varka milestone 8: every numeric and temporal type (17 October to <close date> 2026)

Seven new types in eight representations (BOOLEAN, TINYINT, SMALLINT, FLOAT, DOUBLE,
TIMESTAMP_NTZ, and DECIMAL to precision 38 on a 64-bit lane and a 128-bit lane pair); a census of
Spark's scalar expressions with <107> of 180 entries and 655 of 877 pairs fused and every other
pair carrying its reason; <80> of the 106 legal casts fused at least in part, proven as the plan
assigned; the math family bit-exact to Spark by default, with the fused ports and their measured
defaults; wrong answers found and fixed (<list>); CI cost cut. <n> task rows, <n> done.

Plan: sql/varka/plans/m8/PLAN.md (section 14, the close). Changelog: CHANGELOG.md.
Posts:
  https://vecbricks.github.io/your-sin-depends-on-your-jdk/
  <https://vecbricks.github.io/one-engine-every-number/>   (355, once published)
  <the AVX-512 post's address> <the haversine post's address>
```

The tag sits where milestone 7's sat: on master at the merge of the last code and the post
sources (355's), with this close's documents-only pull request merging after it, per
`VARKA-354.md` 1 and question 2. Pushed only on the owner's word.

## 3. What waits on what

| the close's piece | waits on |
|---|---|
| row 354 **Done**, the CHANGELOG headline counts | the final table: 342 (342e, 342r), 751, 355, and the rows of 1.3 re-marked or moved |
| item 5 in the changelog and the tag message (the `hypot` clause) | 751's measurement and default |
| the interval clause (`dt * x`, `dt / x`) | 342e and 342r |
| the posts list and the tag message's addresses | 355's publication; the AVX-512 post's address; the haversine post (782) if the owner wants it listed |
| census, casts and "latest committed numbers" | frozen at the last merge before the tag (the summary moves with every census-moving row: 777 to 779 are census work) |
| item 8 and the README | the owner's answer to question 2 |
| worktrees and branches | question 3 |
| the tag | the merge of 355's sources; never pushed without the owner |

## 4. Questions

1. **How does the close edit the table?** `rows/` does not exist for m8, so every row edit is a
   line edit in `PLAN.md`, and the status pull request of `VARKA-354.md` 3 step 1 (the rows of 1.3 to
   re-mark) conflicts with every pull request that edits a neighbour. Recommended: the status edit
   goes in one small pull request after 342, 751 and 355 merge, no pull request in flight, or
   after 646's move of m8's table to `rows/`.
2. **Rows 552 and 553, the 4.3.0 stock comparisons and surfaces.** 12.5 is silent, 553 has no
   branch, and the README quotes stock 4.2.0. Options: (a) move both to `m10/SCOPE.md` with their
   plans and read 1.1 item 8 as met in part with the gap named (the owner's decision of 18 October
   keeps a laptop run out of the close; the runner surfaces are 553's own run); (b) hold the close
   for 553's runner run. Recommended: (a).
3. **Worktrees and branches of merged pull requests.** `VARKA-354.md` 2 item 5, step 10 and section
   11, and prediction 4, say the close removes them (the owner's decision of 3 October). A later
   standing rule says keep a merged pull request's worktree and branch. Today: 452 worktrees, 339 of
   them on merged branches and 13 dirty, 577 local `varka-*` branches
   (`dev/varka_worktree.sh list`, 16 December). Proposal: remove nothing; the close lists the
   counts; step 10 and section 11's done-when and prediction 4 are reworded to say "listed, not
   removed". Fork branches are not touched either way.
4. **Rows in 1.3 marked "observation owed".** Re-mark **Done** on the merge, with the observation
   named as an unmet clause, or read the runs first. Recommended: read the run history for the
   eleven (a `gh run list` each) in a single follow-up, since the evidence is already on GitHub.
5. **Which milestone is in flight after the close?** `plans/README.md` names it; milestone 9's plan
   is merged and its owner's word is "m9 not started" until the close. The close's pull request
   changes that sentence only on the owner's word.
6. **The tag's place.** `VARKA-354.md` 10 question 2 recommends milestone 7's shape; the audit
   changes nothing there.
7. **Haversine (782) and the AVX-512 post.** 782 is on a branch and reads moved to milestone 10 on
   master; should the changelog list the haversine post if it is published before the tag? The
   AVX-512 post's published address is not in this checkout (its row says it was built for
   publication on 11 December).
8. **A newer stock feature release than 4.3.0.** `VARKA-354.md` 3 step 4 reads the Apache archive
   at the close; that is a network read, so the close's builder does it, not this draft.
