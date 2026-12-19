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

## 5. The census to the thresholds and row 343's done-when (16 December 2026)

*Supersedes sections 1.1, 1.2, 1.6 and 2.1 to 2.4 where they differ, in particular their reading of the census target as a named gap and of row 343 as Done. Added 16 December 2026, on master `1d284b77413`, from `dev/varka_census.py --summary` run in this
worktree. The owner's word of 16 December 2026 (relayed in the task that produced this section; no committed record yet): the census target is met in milestone 8, not closed with a
named gap, and row 343 is re-cut into parts 343b2m and 343b2p of milestone 8. So this section files
no `m10/SCOPE.md` item; it ranks what to build.*

### 5.1 The condition, and why `dec` reads 8 of 66

An entry counts as "fused for every type" when `census.tsv`'s `types` minus `fused_today` is empty.
A type reaches `fused_today` only through a claim without the `^` mark in `census_curated.txt`; a
claim marked `dec^` goes to `fused_in_part` and the count reads it as unfused (the header of
`dev/varka_census.py`; row 777's text). The summary's two band lines (46 and 40 of 66) are another
quantity: entries with any coverage row that reads a decimal column of the band, "an upper bound".
Eight entries carry plain `dec` (`isnull`, `isnotnull`, `+`, `-`, `try_add`, `try_subtract`,
`dt_times_num`, `dt_div_num`); 38 more carry `dec^`. The 13 December decision is applied: the four
optimizer-only entries are out of the denominator (the summary lists them under "excluded"), so the
figures are 180 entries and 877 pairs. The thresholds on those are 120 entries (two thirds) and 658
pairs (three quarters, 657.75), one less than the 659 of `m8/PLAN.md` 12.1 and `VARKA-354.md`, which count 878 pairs (before the 13 December decision). Today 107 and
655: **13 entries and 3 pairs short**. Each entry that lacks only `dec` closes one entry and one
pair, so 13 such entries reach both thresholds (120 and 668).

### 5.2 Entries by missing pairs (222 pairs unfused)

Missing one pair: 29 entries. Two: 15. Three: 9. Four: 4. Five: 5. Six: 2. Seven: 5. Eleven to
thirteen: 4 (`cast`, `try_cast`, `decimal`, `try_eval`). The 29 are the cheap ground:

* 24 lack `dec` alone: `coalesce`, `if`, `ifnull`, `nullif`, `nullifzero`, `nvl`, `nvl2`, `when`,
  `between`, `equal_null`, `<=>`, `=`, `==`, `>`, `>=`, `<`, `<=`, `abs`, `negative`, `try_abs`,
  `try_negative`, `*`, `hash`, `xxhash64`.
* 5 lack another type alone: `factorial` (`int`), `hypot` (`double`), `extract` (`dt`), `time`
  (`time`), `date_minus_date` (`date`).

### 5.3 Ranked build list

| rank | group | entries and pairs closed | cost | what it needs |
|---:|---|---|---|---|
| 1 | `date_minus_date` | 1 and 1 | S | the coverage rows `d2 - d` and `datediff(d2, d)` exist and row 39 is Done; the entry's `fused_today` is empty, so the claim is the edit (check, then claim `date`) |
| 2 | the comparisons: `<`, `<=`, `>`, `>=`, `=`, `==`, `<=>`, `equal_null` | 8 and 8 | S to M | wide-decimal rows exist for `<`, `>`, `>=`, `<=`, `=` and `<=>` in `coverage.json` (`<` has 15); the claim moves from `dec^` to `dec` once rows at more than one scale above 18 fuse (row 777's rule); `equal_null` first gains its `dec^` and a row, and `==` shares `=`'s class, so a row is optional |
| 3 | `coalesce`, `if`, `when`, `abs`, `negative` | 5 and 5 | S | rows exist (`coalesce` 3, `CASE` 2, `abs` 2, `-d38` 2); one shared helper, a per-entry probe of the forms the `dec^` notes name (precisions 19 to 38, unequal scales) |
| | **ranks 1 to 3: 14 entries (121), 14 pairs (669)** | | | reaches both thresholds with one entry of margin |
| 4 | `ifnull`, `nvl`, `nvl2`, `nullif`, `nullifzero`, `between`, `try_abs`, `try_negative` | 8 and 8 | S each | rewritten by the optimizer to ranks 2 and 3's nodes; no wide-decimal row of their own yet (none for `between`, `nullif`), so a row each; margin to 129 |
| 5 | `hypot` (#2216, open), `dt * x` (342e) and `dt / x` | 1 entry; 4 pairs | in flight | `hypot` fuses only when row 751's port default is on (the port is off by default); `dt * x` and `dt / x` close `double` and `float` of `dt_times_num` and `dt_div_num` (4 pairs), and the entries stay open for `bigint`, `byte`, `short` (row 103) |
| 6 | `factorial` (1 entry), `extract` over `dt` (1), `time` cast alias (1) | 3 and 3 | M each | a 21-entry table lookup (item 140's 344c); `extract` fields over `dt` with row 103; the `time` narrowing forms, 3 of 6 fuse |
| 7 | `in`, `in_set`, `greatest`, `least` | 4 and 8 | M | `bool` has no coverage row under them, plus `dec` as in rank 2 |
| 8 | `hash`, `xxhash64` over `dec` above 18 | 2 and 2 | L | 337b: Murmur3 and XxHash64 over a variable-length byte array |
| 9 | `*`, `try_multiply` over `dec` | 1 and 2 | not buildable | the 4 product classes at the chain cap; "no row lifts the cap" (`VARKA-777.md` 9) |
| 10 | the rest: `gcd`, `lcm` (8 pairs, no lowering), the `mod` family (28), `div`, rounding, decimal seconds, interval factors, casts (54), `try_eval` (13) | many entries, 150 or more pairs | M to L | none is needed for the thresholds; the groups and their rows are in 5.4 |

**The cheapest set** is ranks 1 to 3, all claim and coverage work over code that master holds: 14
entries and 14 pairs, one pull request of the shape of row 777's part 777c, small. Its risk is the
one `VARKA-777.md` 3.3 states: the 21 other entries "wait on 359's remainder", whose listed
leftovers (the pair-load node, the planted faults, the op-count test) are an optimization and
tests, not a fusion; a per-entry probe on a JVM decides, and an entry whose form declines moves to
rank 4 or 6 in the count. Ranks 1 to 4 give 22 entries of margin. In flight and not counted in the
cheapest set: 342e, the `dt / x` part and #2216 (open when read, 16 December).

### 5.4 The 222 pairs by cause (for the record)

| group | pairs | where it stands |
|---|---:|---|
| `dec` of entries marked `dec^` (ranks 2 to 4 but `equal_null`, `try_abs`, `try_negative`, `zeroifnull`, `in`, `greatest`, `least`: 24); `equal_null` and `in_set` carry no `dec^` yet (2) | 26 | 777, 359's remainder |
| `dec` of `*`, `try_multiply` | 2 | chain cap |
| `hash`, `xxhash64` over `dec` | 2 | 337b, item 140 |
| `bool` under `in`, `in_set`, `greatest`, `least` | 4 | no row |
| `zeroifnull` over `float` | 1 | declined under ANSI by row 578 |
| `ceil`, `ceiling`, `floor`, `factorial`, `width_bucket` | 17 | 344b and 344c, item 140 |
| `ceil`, `ceiling`, `floor`, `round`, `bround`, `truncate` over `dec` | 6 | m9 row 351 |
| `round`, `bround`, `truncate` over `float`, `double` | 6 | row 346's declined band, item 97 |
| `gcd`, `lcm` | 8 | no row, no lowering |
| `hypot` | 1 | #2216 |
| integral `div`, `mod`, `pmod`, `%`, `try_mod` | 20 | m9 row 30 |
| `mod` family over `dec` | 4 | m9 row 577 |
| `mod` family over `float`, `double` | 8 | item 141 |
| `try_multiply` over `bigint`, `int` | 2 | m9 row 95 |
| interval `div`, factors and quotients (`ym`, integral columns, `dec`) | 18 | m9 row 103; `dec` factors (2) no row |
| `dt * x`, `dt / x` over `float`, `double` | 4 | 342e and the quotient part, in flight |
| `try_add`, `try_subtract` over intervals, `try_eval` | 17 | item 125, m9 row 665 (names intervals only) |
| decimal seconds and `dt` extracts (`make_time`, `time_from_seconds`, `make_timestamp_ntz`, `try_make_timestamp_ntz`, `make_dt_interval`, `extract`, `date_part`, `datepart`) | 21 | m9 rows 351 and 103; `time_from_seconds` over `float`, `double` and the integral types is row 343's scope sentence and 351's |
| `date_minus_date` | 1 | rank 1 |
| casts: the generic entries (35), the aliases over `date`, `dec`, `time` (18), `time` (1) | 54 | `casts.tsv`; m9 rows 364, 366, 103; the identity, `date` to number and `time` to integral pairs have no row |

### 5.5 Row 343's done-when, clause by clause

"Such a pair" is read as the 26 pairs of `casts.tsv` whose `rows` column names 343 (floating with
integral, `BOOLEAN` and each other).

1. **Every such pair fuses in the three modes: met in part.** 22 of the 26 read fused in LEGACY,
   ANSI and TRY, `all` forms (`casts_fused.tsv`, `casts.tsv`; credited at emit level 2, 343L).
   Unfused: `FLOAT` to `FLOAT` and `DOUBLE` to `DOUBLE`, identities that Spark's analyzer
   removes (row 332's family, the same nine identity pairs), and `DATE` to `FLOAT` and `DOUBLE`,
   always null under LEGACY and illegal under ANSI and TRY, with no lowering. Also outside the
   clause but in the row's text: `time_from_seconds` over a double (census: no type fused).
   A decision is owed for the four, to build or to read "such pair" without them.
2. **A `FLOAT` source proven over all 2^32 patterns: met by tests whose whole run is scheduled,
   observation owed for one.** `VarkaEmitterFloatingCastSuite` `sweepsWhole` (every `FLOAT` pattern
   to `DOUBLE` and `BOOLEAN`, every `INT` to both) and `VarkaEmitterFloatToIntegralSuite`
   `sweepsWhole` (every `FLOAT` pattern to the four integral types in LEGACY and TRY, `BIGINT` at
   level 3 and both whole-range AVX2 arms), both opt-in under `-Dvarka.sweep=true`, a slice of
   them on every build, both lines in `sql/varka/ci/sweeps.tsv` (job `varka-sweeps`, Saturday
   02:00). The weekly run 48999130522 of 12 December (failure, from the AVX2 128-bit jobs) has
   green jobs for `VarkaEmitterFloatingCastSuite` on both hosts and none for
   `VarkaEmitterFloatToIntegralSuite`: its sweeps line came with `aac47654e1c` (10 December),
   which is not in that run's head `4b24613856d`. The first scheduled run of it is the one of 19
   December. ANSI is not swept for the integral targets (only LEGACY and TRY).
3. **The round-to-odd truncation as an SMT bit-vector claim, exhausted through `binary16`: met.**
   `sql/varka/proofs/round_to_odd.smt2` (rendered by `VarkaProofFiles`, checked by
   `VarkaProofFilesSuite`; not on `NIGHTLY_ONLY`, so `dev/varka_prove.sh` runs it by default):
   `L2F` is `(float) v` for every long, by Boldo and Melquiond's Theorem 3 per binade, the sticky
   bit shown to be the rounding to odd, with its sat checks. The `binary16` exhaustion is the
   half-width twin, `VarkaEmitterWideConversionSuite`'s `twinSlices` and `twinsWhole`: `round11` rounds to binary16's 11
   bits, `roundToOddTwin` is checked over every int (every 97th on each build, all under
   `-Dvarka.sweep=true`), green in run 48999130522 on x86 and Arm (`sweeps.tsv` line 30). The
   proof file has no `D2L` section (see 5.6).
4. **A split-and-add conversion kept as a named failing case: met.**
   `VarkaEmitterWideConversionSuite.splitAndAddFails` asserts 4275361280 for the split-and-add
   form against 4275361024 for the cast and the 16.0 to 17.0 percent misrounding over 200,000
   draws in `[2^31, 2^32)`, and checks the kernel's `L2F` on the named cells; the cell also sits in
   `VarkaEmitterFloatingCastSuite` (`4275361024f`) and in the differential harness.

### 5.6 What 343b2m and 343b2p must contain

The E3 (a) rework of 28 November planned both after 343b2b, as January parts. Master is ahead of
that plan: #2193 (343b2b) merged the truncated-magic `D2L` and `F2L` anyway
(`VarkaConversionLowering` holds `emitTruncatedMagic`, `TRUNCATED_MAGIC_CALLS` and
`MAGIC_WINDOW = 1L << 51`; `VarkaVectorWalk.emitValueRangeGuard`; the option
`wideConversionForm` has `MAGIC`, default `XOR_SPLIT`, so the arm is opt-in). So:

* **343b2p, the proof, is wholly owed.** `round_to_odd.smt2` has no `D2L` section and the
  marker line `; D2L's truncated magic inside |x| <= 2^51 (VARKA-343, part 343b2p)` is absent
  (`grep -c` gives 0), against the house rule (VARKA-242) that a bounded lowering ships with its
  proof. Content per `VARKA-343.md` 343b2p: for every `Float64` with `|x| <= 2^51`, the form equals
  `fp.to_sbv 64 RTZ` of `x`, per binade, zero and subnormals included, under both solvers inside
  300 s (else a file of its own on `NIGHTLY_ONLY`); and two sat checks that the window is tight
  (the first failures at `0x1.0000000000002p+51` and `-0x1.0000000000001p+51`). Its B0 greps
  have to be rewritten, since they assume the arm is absent.
* **343b2m is mostly done by #2193; what is left is the review's list.** Take "Review findings
  deferred to 343b2m" in `VARKA-343.md` by reference (items 1 to 6 and 8 to 13; the list has been
  tightened by two commits since), each re-read against master before it is built, since #2193
  changed the files they cite; add the owed C2 reading under `-XX:UseAVX=2` (`dev/varka_emit.sh
  --asm`: `ymm` code, no call), 2.3's EPYC measurement of the assembly against the magic (rule
  4.4), and the weight pin of the magic's lane calls. Item 143's `k` of the math port is a
  separate follow-up (`takesMagic` excludes `portK()`).
* **E3 (a) does not move the window or the guard.** The window stays 2^51 and the guard stays
  `|x| <= 2^51` on the child, a batch outside it (NaN and the infinities included) declining; the
  only change E3 (a) made is where the arm is built (343b2m, after its proof), and the code is in
  master already. The proof of 343b2p holds `MAGIC_WINDOW` as the constant it is.
* **Decision for the owner:** since the arm merged before its proof, either 343b2p goes first
  with the arm kept opt-in (it is, by default), or the arm is withdrawn until the proof lands.
