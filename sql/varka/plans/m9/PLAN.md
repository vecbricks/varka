# Varka Milestone 9 Plan: every timestamp, in every time zone

*Opened 25 November 2026, while milestone 8 runs. The owner set the theme the same day:
`TIMESTAMP_LTZ` at precision 6 to 9, `TIMESTAMP_NTZ` with nanoseconds, and the remaining features
of the ANSI intervals, `TIME`, and `TIMESTAMP_NTZ` and `TIMESTAMP_LTZ` with `DATE`. The decisions
in section 1 are the owner's and fixed; this plan works inside them. Milestone 8 closed on
23 December 2026 (tag `varka-m8`).*

This is a task plan, not a scope catalogue. Under the house rule (`sql/varka/AGENTS.md`), the
catalogue that sat in this folder (`SCOPE.md`, with its reading note and the plans of the rows it
holds) moved forward to `m10/` by `dev/varka_catalogue_move.sh 9 10` on 25 November 2026, with
its item numbers unchanged and every inbound reference rewritten: `m10/SCOPE.md` below is that
catalogue. By the owner's choice the move was a pull request of its own, since its mechanical
rewrite alone is over the size cap. The same pull request moved the plans of the six rows this
milestone takes from milestone 8 (section 3) into this folder, as the house rule asks of a plan
whose row changes milestone.

The plan holds the goals and what "done" means (section 1), the design each foundation row starts
from (section 2), the task table (section 3), the order (section 4), the risks (section 5) and
the predictions registered before the work (section 6). A row's own plan is written in the pull
request that opens the row.

## 1. The question, and what "done" means

Can Varka answer Spark's datetime surface - every timestamp kind Spark has, in every session time
zone, and the interval, `TIME` and `DATE` expressions milestone 8 leaves - bit for bit with
Spark, and much faster than Spark where a time zone is read? And can most of that work be done by
cheaper models from written task plans?

**The owner's decisions (25 November 2026).**

1. The theme above. Precision 6 is today's microsecond `TIMESTAMP` and `TIMESTAMP_NTZ`; precision
   7 to 9 is Spark's `TimestampLTZNanosType(p)` and `TimestampNTZNanosType(p)` (SPARK-56876),
   which store a value as a long of microseconds and a short of nanoseconds, so "6 to 9" is
   Spark's whole range.
2. Two phases: microseconds first (`TIMESTAMP_LTZ`, and the remaining features), nanoseconds
   second.
3. The work is built mostly by cheaper models: DeepSeek Flash, Kimi K2.7 Code and GigaChat Pro.
   They are not Claude models, so a task plan they take is self-contained: the files to edit in
   order, the shell commands to run, a one-command oracle with the output it must print, and the
   house rules it must keep, with the repository's `AGENTS.md` files as their only other input.
   The same review holds their pull requests to the same bar as any other.
   *29 December 2026:* this no longer holds, by the owner's word of that day: "assign to Claude
   Opus agents". The pilot (row 659) and the fan-out rows (667 to 669 and 672 to 674) are built
   by Claude Opus agents. The pilot's first code was written earlier that day by a Claude Sonnet
   agent; an Opus agent reviews and finishes it, and the ledger takes the builder from the
   commits' `Generated-by` lines. What the decision changes elsewhere in this plan is marked where it
   stands, with the same date; the text before each mark is what was planned.
   The same day the owner widened it: every part that the plans of rows 655, 661, 662, 679 and 682
   give to "a cheaper model", and that is not built yet, is built by a Claude Opus agent.
4. Delivery by cheaper models is a goal of the milestone (G5), not only its method.
   *29 December 2026:* it rested on decision 3 and ends with it; G5 below says what stays.
5. The milestone ends in a post (G6).
6. The rows milestone 8 leaves - 30, 95, 103, 351, 364 and 366 - are this milestone's (section
   3). Rows 30, 95, 364 and 366 are not datetime rows; they come as milestone 8's carry-over.
   *21 December 2026:* rows 351 and 364 moved on to milestone 10 (`m10/SCOPE.md` item 154), by
   the owner's answer 4 of 21 December 2026 to the review at milestone 8's close (`m8/PLAN.md` 14);
   row 366 followed by the owner's word of the same day, since it takes 364's form above
   precision 18.
7. How precisions 7, 8 and 9 enter the census (one type per kind with a precision band, as
   `DECIMAL` has, or one type per precision) is designed, not assumed: row 660's design answers
   it.
   *27 November 2026:* the owner chose two types with a band, choice (b) of `VARKA-660.md`, and
   that the seven date functions that take a `DATE` count over the two types.
8. Varka's timestamps with a time zone outperform vanilla Spark significantly (G7).
9. "Significantly" is five times the row path's rate where a kernel reads the zone and twice
   elsewhere, with nothing slower (1.2, item 10).
10. The cheaper models implement on the laptop (2.7).
    *23 December 2026:* the owner confirmed it: the whole task is done there, the one named
    exception to the rule that the laptop runs no suite before a push.
    *29 December 2026:* the exception was made for those models. A Claude Opus agent works on
    the laptop too. The oracle and `ready` stay the end of a task; where the lead's brief allows
    no sbt, which the oracle needs, 2.7 says what stands in for them.
11. The rows that bring a new type into the census, 654 and 656, wait for milestone 8's close
    (section 4).
12. The pilot's first task goes to one of the three models, not to all three (2.7).
    *23 December 2026:* the owner confirmed the reading: the other two take theirs once it has
    merged.
    *29 December 2026:* with decision 3 gone there is one builder, and the four casts are one
    task (2.7).
13. The batch forms of `java.time` get a library of their own, as vfdlibm is for the math: the
    first implementation of a form, and what Varka's tests check against (2.10).
14. The milestone takes five more items of the scope catalogue, each for a goal (2.11): the gate
    that no fused shape is slower than the row path (row 680), the register of upstream
    behaviours (row 681), a pull request's Build merged with master (row 590), a stock arm over
    the Arrow cache (in row 655) and `make_ym_interval` over plain int columns (in row 672). The
    rest of the catalogue moves to milestone 10.
15. At two 64-bit lanes on x86 a section that would run slower than the row path declines
    there, as G7 has it. The catalogue's lowering without masks for every long-lane kernel (its
    item 101) is not this milestone's; row 689 builds that form for the zone steps alone:
    `ToLocal`'s, and those of the three rules of a local time to an instant.
16. The library of decision 13 is `vechrono`, and its repository is `vecbricks/vechrono`
    (decided on 25 November 2026, after this plan merged, as decisions 17 and 18 were).
17. The zone conversions are IR nodes, as 2.2 has them, and what several fields share they share
    through the node. The work of row 657 is regular rows, 657 and 682 to 692, not lettered
    parts of one row (`VARKA-657.md` 1).
18. While milestone 8 runs, only planning goes on: no row of this plan is built before the
    owner's word (section 4).
    *23 December 2026:* milestone 8 is closed, so the wait on it is over. On that day the
    owner had row 679 started and put row 806 first; section 4 has what follows.

### 1.1 Goals

- **G1. `TIMESTAMP_LTZ` at microseconds (phase 1).** It is a census type. The entries that read
  no time zone fuse over it: choice, null tests, comparisons, `IN`, `greatest`, `least` and the
  hashes, as they do over `TIMESTAMP_NTZ`, and the conversions between a timestamp and a count
  since the epoch (`timestamp_seconds` and its kin, and the `unix_*` functions). Under the
  session time zone, the calendar and clock fields, `date_trunc`, `months_between`,
  `from_utc_timestamp`, `to_utc_timestamp`, `convert_timezone`, `make_timestamp` and its forms
  and the timestamp arithmetic fuse.
- **G2. Every time zone, proven.** A kernel's answer equals Spark's in every zone the session
  can name - every region in the time-zone data of the JDK that CI runs, Spark's short names
  and fixed offsets - at the gaps and overlaps of each change of a zone's offset too, checked by
  a sweep that runs in CI. A kernel answers there itself: instants in no order must not send
  every batch back to the row engine (2.2).
- **G3. The remaining datetime features (phase 1).** The temporal pairs milestone 8 leaves
  unfused - interval `div`, `extract` over a day-time interval, `time_bucket` (its year-month
  width is `m10/SCOPE.md` item 117), `width_bucket`, the interval and `TIME` casts, the `try_`
  functions over intervals (item 125), and a `DATE` mixed with a timestamp; the one feature with
  no census row, `d + dt` over a stored interval column (item 126); and `TIME` plus or minus an
  interval without its range guard (item 50), a fused form that loses its guard once SPARK-57853
  merges upstream. Items 117, 125 and 126 are tasks (rows 664 to 666); item 50 is taken only if
  SPARK-57853 merges before the close, and stays in the catalogue otherwise. The six rows
  carried over from milestone 8 (decision 6) are part of G3.
- **G4. Nanosecond `TIMESTAMP_NTZ` and `TIMESTAMP_LTZ`, precision 7 to 9 (phase 2).** Admitted
  while Spark's `spark.sql.timestampNanosTypes.enabled` is on, as Spark itself admits them; the
  functions Spark accepts over them fuse, and the casts among `DATE`, `TIME`, the microsecond and
  the nanosecond timestamps.
- **G5. Delivery by cheaper models.** After the foundation, each fan-out task is one task plan
  from a template, with a one-command oracle; most fan-out pull requests are built by the cheaper
  models, each through the same review, and a ledger (row 658) records each one's builder and
  what its review found.
  *29 December 2026* (decision 3): the builders are Claude Opus agents, so "most by the cheaper
  models" is no longer sought. The rest of the goal stays: one task plan a task from the
  template, a one-command oracle, the same review, and the ledger.
- **G6. The post.** What of Spark's datetime surface now runs in kernels, how that is known, how
  much faster it is, and how much of it the cheaper models built. *29 December 2026*
  (decision 3): in place of the last, how the fan-out was built, from the ledger.
  *30 December 2026*, by the owner's word: two posts, one on `TIMESTAMP` with microseconds, drafted
  now (row 869), and one on the nanosecond timestamps at the milestone's end (row 676).
- **G7. Speed where a time zone is read.** A fused `TIMESTAMP_LTZ` expression runs significantly
  faster than vanilla Spark: than the row path of the same build, section by section, and than
  the newest stock Spark release on a timestamp surface. No fused shape is slower than the row
  path on a measured host; a shape that would be declines there.

### 1.2 Done when

The census items are read from `dev/varka_census.py --summary`, which prints the pairs fused and
admitted for each type; row 654 gives it this milestone's files. The ratios below are fixed; the
counts beside them are 25 November 2026's and move with the census, as the upstream sync adds
entries and rows 654 and 661 add the new types.

1. **G1:** at least three quarters of `TIMESTAMP_LTZ`'s (entry, type) pairs fused (about 66
   entries are expected to admit it; 76 admit it since row 654, 26 December 2026).
2. **G2:** the every-zone sweep passes in CI under each rule by which Spark resolves a local
   time in a gap or an overlap (2.1); every kernel that reads a time zone has a test whose rows
   straddle both of a year's changes of offset; and over ten years of instants in no order in a
   daylight-saving zone the kernels of the fields, of the casts and of the sum with an interval
   decline no batch.
3. **G3:** at least nine tenths of the (entry, type) pairs over `DATE`, `TIMESTAMP_NTZ`, `TIME`
   and the two interval types fused (203 of 278 on 27 November 2026, where nine tenths is 251; 265
   of 291 on 31 December 2026, where it is 262, `VARKA-672.md`), and at least two thirds of the
   microsecond temporal casts fused or declined with their reason: the 42 legal pairs of
   `m8/casts.tsv` with a temporal side, plus `TIMESTAMP_LTZ`'s pairs row 654 adds (23).
   *27 November 2026:* milestone 9's census counts the seven date functions that take a `DATE`
   over `TIMESTAMP_NTZ` and `TIMESTAMP_LTZ` too (`VARKA-660.md` 16): 7 pairs more in this
   item's count, and 7 more in item 1's, which then reads 77 entries.
   *30 December 2026,* by the owner's word: `try_eval`, which no function builds any more, leaves
   the count, as the optimizer's own entries did on 13 December; the fractional `SECOND` of a
   `TIMESTAMP_NTZ` comes back from milestone 10 (row 351) for its three pairs, in row 672; and the
   eight casts of a `DATE` that are always null under `LEGACY` stay declined.
4. **G4:** at least three quarters of each nanosecond type's pairs fused under the flag, and at
   least two thirds of the nanosecond types' cast pairs row 661 adds (20, `VARKA-660.md` 4.2)
   fused or declined with their reason. On the counts of `VARKA-660.md` 4.2 that is 52 of
   `ntz_ns`'s 69 pairs, 51 of `ltz_ns`'s 68, and 14 of the 20 cast pairs.
   *30 December 2026:* the census as row 661 builds it admits 65 `ntz_ns` pairs and 64 `ltz_ns`
   pairs, so three quarters are 49 and 48. `unix_nanos`, not in scope yet, adds one pair to each.
5. The carried-over rows (30, 95 and 103; 351, 364 and 366 moved to milestone 10 on 21 December
   2026) meet their own done-when.
6. Rows 664 to 666 meet the done-when their catalogue items state, and item 50 too if it is
   taken.
7. Every pair left unfused carries its reason in the census: a declined band, an owner's
   decision, a function Spark itself rejects over the type, or a named row of the next milestone.
8. **G5:** the share of fan-out pull requests the cheaper models built, and their review finding
   counts, reported from row 658's ledger; no threshold.
   *29 December 2026* (decision 3): the item counts, from the same ledger, the fan-out pull
   requests of each builder that landed, with their fix rounds and their review finding counts;
   still no threshold. They are counted from the ledger's lines of kind `fanout` whose outcome is
   `merged` or `taken-over`: the summary's line a builder adds up every kind but `reference`. The
   ledger's own line for the cheaper models' share stays, and is expected to read 0.
   *1 January 2027:* the nine such lines so far carry no kernel; `VARKA-658.md` 14 says why, and what
   the summary leaves out.
9. **G6:** the post is published. *30 December 2026:* both posts are, rows 869 and 676.
10. **G7:** on the AMD EPYC 7763 at 256 bits, in the baseline classes of row 655 under a
    daylight-saving zone with a year of instants in no order, every `TIMESTAMP_LTZ` section whose
    kernel reads the zone runs at least five times the row path's rate and every other section at
    least twice; no section is slower than the row path at 256 or at 128 bits; and the timestamp
    surface against the newest stock Spark release is committed for the post. The nanosecond
    `TIMESTAMP_LTZ` sections meet the same bars in phase 2. The bars are the owner's (decision
    9). *31 December 2026:* the owner decided that the bar of twice the row path's rate holds in every
    zone, not only under daylight saving. Of the sections timed in more than one zone it adds the
    comparison filters under UTC and +01:00, which miss it with nulls (`VARKA-870.md` 9.1).
11. Rows 590, 680 and 681, which decision 14 added, meet their own done-when.

### 1.3 Out of scope

- The datetime functions that read or write a string (`date_format`, `to_char`,
  `from_unixtime`, `to_date`, `to_timestamp` and its forms, `dayname`, `monthname`,
  `unix_timestamp` of a string): the `STRING` decision stands.
- A time zone read from a column: `from_utc_timestamp`, `to_utc_timestamp`, `convert_timezone`
  and `make_timestamp` take the zone as a `STRING`, so a literal zone is in and a zone column is
  out under the same decision.
- Casts to and from `STRING`; aggregates and window functions; the coverage spine (TPC-H q6 and
  q1), which moved with the catalogue to milestone 10.
- A function Spark rejects over the nanosecond types (today `ts - ts`, `months_between` and
  `timestampdiff`): Varka follows Spark as Spark's support moves.

### 1.4 Order

Section 4 has the waves. In short:

0. **Before the fan-out:** milestone 8 closes (done, 23 December 2026); the upstream sync (row 663,
   done on 27 November 2026; it brought SPARK-61538's nanosecond fix among others); the shared-file
   fixes (row 642; milestone 8's row 646, one file per plan row; and row 653, the files every type
   row appends to or regenerates); the baselines (row 655); the census and the cast matrix with
   `TIMESTAMP_LTZ` (row 654); the task template, its oracle and its ledger (row 658); the pilot
   (row 659); the register of upstream behaviours and the Build merged with master (rows 681 and
   590); the never-slower gate from the close (row 680). Milestone 8's open rows that waited on a
   carried row (340's `SECOND` as a decimal on 351; 349's narrowing casts on 364) closed in
   milestone 8 with that part named as milestone 9's (milestone 10's since 21 December 2026, when
   351 and 364 moved there). *21 December 2026, from the review at milestone 8's close
   (`m8/PLAN.md` 14):* rows 653 and 646 first among the shared-file fixes, then the harness rows
   801, 802 and 805 and the function table 804; the lane refactoring 803 before row 662 (since 23
   December 2026 before row 661), and row 807, the IR's split, before row 682. *23 December 2026:*
   the start is row 806, a new sync with apache/spark, rows 646 and 653, then the refactoring rows
   642, 807, 803 and 804 (section 4).
1. **Phase 1:** the carried-over rows; the `TIMESTAMP_LTZ` lane and the time-zone design
   (rows 656, 657 and 682 to 692), built at full strength; then the fan-out over G1 and G3
   (rows 667 to 669 and 672), with the full-strength rows 664 to 666, 670 and 671 beside it.
2. **Phase 2:** how precisions 7 to 9 enter the census (row 660), then the census with the
   nanosecond types (row 661), the measurement of their layouts (row 662) and the kernels (row 699);
   then the
   fan-out over G4 (rows 673 and 674), with row 675 at full strength.

### 1.5 Defaults, until a row's design says otherwise

- **Time zones:** the offset is a step function of the instant, evaluated over the changes of
  offset a batch spans. One offset a batch is the first form built; it serves UTC, fixed offsets
  and instants in time order, and declines nearly every batch of instants in no order (2.2).
  Steps written out for the changes a batch spans serve those, and a table serves a batch that
  spans many years; each is built and measured, and the default at each vector width is the
  fastest that passes G2's sweep.
- **The nanosecond layout:** the cache's pair of a microsecond long and a nanosecond short, and
  one long at the column's precision, both built and measured.
- **The oracle:** Spark's row engine; `java.time` a second reference at the edges.
- **Speed:** a baseline on the unchanged engine before a kernel, in its own pull request; a number is
  compared only within its CPU class (`VARKA-801.md`), and one set against a stored number pins
  that CPU; a ratio under 1.3 run again and compared by
  minimums. The bar of decision 9 has this behind it: on the EPYC 7763 the fused `BIGINT`
  arithmetic sections average 7.0X over their 50 sections
  (`VarkaBigintArithmeticBaselineBenchmark`'s committed results), and row 340 registered five
  times for `year(ntz)`.

### 1.6 Still open for the owner

Nothing. The owner confirmed on 23 December 2026 the two readings of the 25 November answers
that stood here: "impl on the laptop" is the whole task there (the compile, the suites the task
names and the regeneration), with CI verifying the pull request as it does every pull request.
The laptop's run is the one named exception to the rule of `dev/varka_ops/AGENTS.md` that CI, and
not the laptop, tests a change: a cheaper model needs a pass or a fail before the lead reads its
work. And "one of" is the pilot's first task going to one model, the other two models taking theirs
once it has merged.

## 2. Design

What each foundation row starts from. Spark was read on 25 November 2026 at master
`ceef882ae45`; names are given in place of line numbers, which move.

### 2.1 What Spark does with a time zone

- **The value.** A `TIMESTAMP` is a long of microseconds since the epoch in UTC, the same eight
  bytes as a `TIMESTAMP_NTZ`. In Arrow it is a `TimeStampMicroTZVector` whose field names the
  session zone; the zone there is a label, and the values are instants.
- **Where the zone enters.** A `TimeZoneAwareExpression` takes the session zone at analysis, one
  zone for the query. `zoneIdForType` gives the `TIMESTAMP_NTZ` family UTC, which is why
  milestone 8's kernels read no zone. The session accepts any name `DateTimeUtils.getZoneId`
  resolves: a region, a fixed offset, or one of `ZoneId.SHORT_IDS`.
- **What reads no zone.** Comparisons, null tests, choice, `IN`, `greatest`, `least` and the
  hashes read the long. So do `timestamp_seconds`, `timestamp_millis`, `timestamp_micros`,
  `unix_seconds`, `unix_millis` and `unix_micros`, which are not `TimeZoneAwareExpression`s,
  and the casts between `TIMESTAMP` and the numeric types and `BOOLEAN`. `timestamp_nanos` and
  `unix_nanos` are the nanosecond types' alone: one returns `TimestampLTZNanosType(9)` and the
  other takes no microsecond timestamp.
- **Instant to local** is a function of the instant: the fields, `CAST(ts AS DATE)`,
  `CAST(ts AS TIMESTAMP_NTZ)` and `from_utc_timestamp` add the zone's offset at that instant.
  An offset has second granularity, and before a zone's first standard time it is a local mean
  time that is no whole minute, so even `minute` and `second` read the zone.
- **Local to instant** meets a gap where the clocks go forward and an overlap where they go
  back. `java.time` resolves them by three rules, and Spark uses each:
  - *the earlier offset* in an overlap, and a time in a gap moved later by the gap's length
    (`LocalDateTime.atZone`): a cast from `TIMESTAMP_NTZ` and `to_utc_timestamp` (`convertTz`),
    and `make_timestamp` (`DateTimeExpressionUtils`);
  - *the offset kept* in an overlap while it is valid there (`ZonedDateTime.plusDays`,
    `plusMonths`): `ts + INTERVAL DAY`, whose whole days are calendar days
    (`timestampAddDayTime`), and `ts + INTERVAL MONTH` (`timestampAddMonths`);
  - *the gap's end* when midnight falls in a gap (`LocalDate.atStartOfDay`): a cast from `DATE`
    (`daysToMicros`).
- **A difference** of two timestamps is the microseconds between their two local date-times
  (`subtractTimestamps`), so it reads the offset at both ends.
- **Spark's own fast path.** `truncTimestamp` reads the offset at the input, truncates in local
  time, reads the offset again at the result, and takes `truncTimestampSlow` when the two
  differ. That is a guard and a fallback in scalar form, and it is why vanilla `date_trunc` is
  cheaper than the fields, which call `java.time` for every row.
- **A zone argument** (`from_utc_timestamp`, `to_utc_timestamp`, `convert_timezone`, the seventh
  argument of `make_timestamp`) is a `STRING`: a literal is one zone for the query, and a column
  is a zone a row (1.3).

### 2.2 The session time zone in a kernel (rows 678 and 657)

Two probes measured this section on 25 November 2026 (`sql/varka/spikes/zone-offset`, pull
request #1713): `results/facts.txt` over every zone id of JDK 25's time-zone data 2026f, 604 of
them, to the year 2100; and `results/forms.txt`, timings on the laptop, an AMD Ryzen AI 9 HX PRO
370. The runners' numbers are row 691's.

**The offset is a step function.** A zone is a sorted list of instants `T[i]` and the offset
`O[i]` that holds from `T[i]` on. For instant to local, `local = instant + O[#{T <= instant}]`.
For local to instant under the earlier-offset rule, `instant = local - O[#{LT <= local}]` with
`LT[i] = T[i] + max(O[i-1], O[i])`. The catalogue's item 89, bullet 7, had that formula from a
survey, "to be repeated before a design leans on it". The probe repeated it: `LT` rises strictly
in every zone, and the formula equals `LocalDateTime.atZone` at each of 257,568,575 local times
around the 65,794 changes. The kept-offset rule is the same formula with one exception, inside
an overlap, where the source's own offset wins if it is one of the two; that equals
`ZonedDateTime.ofLocal` at each of 237,632,993 local times inside a gap or an overlap, with
each offset a source could keep. The gap's-end rule differs only when midnight is strictly
inside a gap: one day, 31 March 1919, in six zone ids.

**What the data allows.** The closest two changes of one zone are 601,200 s apart, so a bucket
of 2^39 microseconds holds at most one, on either time line. No zone has more than 5 changes in
any 365 days or 42 in any ten years, and none has more than 8 distinct offsets. The last offset
that is no whole minute ended in 1972 and the last that is no whole quarter hour in 1979; 562
ids have had whole-hour offsets since 1970. The 604 ids are 349 distinct sets of rules, and 397
ids have no change after 2025.

**One offset a batch is not enough.** With one offset a batch, a batch whose instants lie on
both sides of a change must decline. In `America/Los_Angeles`, 1000 of 1000 batches of a year of
instants in no order span a change, at 4096 rows and at 10000; in time order 2 of 1000 do. So
the entries would count as fused in the census and gain nothing on such data (G2, G7). One
offset is right for UTC, for a fixed offset and for a zone that has stopped changing, and it is
the first form built.

**The zone database (row 678).** `java.time` keeps a zone for one lookup at a time: a binary
search, then a rule worked out for a year past its table. Row 678 lays the same data out for vector
code, once a zone in each JVM, from that JVM's own `ZoneRules`: the zone's class (fixed; no change
after a given instant; yearly changes), its changes sorted on both time lines with the window of
each gap and overlap, the instants from which its offsets are whole minutes and whole hours, the
rule years written out as they are needed and repeated by the 400-year cycle, and the bucket table
(11,482 buckets a zone from 1900 to 2100: 89 KB at eight bytes a bucket, and three times that as
the probe's three arrays). Ids with the same rules share an entry. It is special data structures
over the JVM's data, not a second time-zone database: a shipped copy would let a kernel and the row
engine disagree after an update of either. The library (2.10) builds it first, and row 678, which
the evaluator reads, ports the library's merged files (the owner, 23 December 2026). (26 November
2026: the packed table of `VARKA-686.md` is 183,712 bytes a zone, 16 a bucket.)

**The forms, and what each cost on the laptop:** nanoseconds a row to write `instant + offset`
for a batch of 4096 instants in no order, each form equal to `java.time` on every row.

| form | 8 lanes | 4 lanes, AVX2 | 2 lanes, AVX2 |
| :--- | ---: | ---: | ---: |
| `java.time`: the offset | 10 | 10 | 11 |
| `java.time`: the hour of the day, as the row engine reads it | 27 | 26 | 26 |
| one offset | 0.078 | 0.077 | 0.088 |
| steps written out, 1 change | 0.087 | 0.077 | 7.007 |
| steps written out, 2 changes | 0.086 | 0.148 | 13 |
| steps written out, 4 changes | 0.145 | 0.382 | 29 |
| steps written out, 8 changes | 0.289 | 0.755 | 63 |
| steps read in a loop, 8 changes | 1.199 | 1.440 | 51 |
| 2 steps over a year, their range not checked | 0.084 | 0.145 | 12 |
| 2 steps over a year, their range checked by an OR | 0.096 | 0.232 | 14 |
| 2 steps over a year, their range checked by least and greatest | 0.104 | 0.250 | 14 |
| 2 steps with no mask, checked by an OR | 0.139 | 0.346 | 0.685 |
| a pass for the least and greatest instant, alone | 0.058 | 0.232 | 0.393 |
| the table, three gathers | 0.78 | 0.88 to 0.95 | 39 |

- **Steps written out** (a compare and a masked add for each change the batch spans, the
  change points and deltas in the kernel's slots) cost little more than one offset and under a
  fiftieth of `java.time`'s lookup. Read in a loop they cost twice as much at four lanes and
  four times at eight, so a kernel is emitted for its number of steps: a few sizes, the unused
  steps padded with a change that never comes.
- **The table** costs the same at any number of changes. At four lanes it wins past about nine
  changes a batch, at eight lanes past about twenty. It is the form for a batch that spans many
  years. The probe's two table rows touch a few kilobytes of the table, so the cost of a batch
  spread over all of it is still to be measured.
- **Knowing the batch's range is the dear part.** A pass before the kernel costs more than two
  steps at four lanes, and milestone 7's date bound cost 10% to 17% on the cheapest date kernels
  until its check was folded into the loop. The Arrow cache already records each batch's least
  and greatest value of a `TIMESTAMP` column (`ArrowCachedBatchSerializer`'s statistics): where
  the input is a cached column the range is free, and that comes first. Where it is not, steps
  carried from the batch before are checked in the loop by one OR a vector: every instant is
  inside a power-of-two range the steps cover exactly when the OR of every `instant - from` has
  no high bit, and a batch that leaves the range runs again with steps of its own. That check
  is not free either: over two steps it costs 0.09 ns a row at four lanes and 0.01 at eight, by
  the minimums of two runs. A zone that has stopped changing needs one bound.
- **At two 64-bit lanes this JVM compiles no mask** (`sql/varka/skills/the-jit.md`). The masked
  steps and the table's gathers ran as Java loops there: two steps cost more than `java.time`'s
  own lookup, and the table more than three times as much. The step written as a subtract, a
  shift and an AND has no mask. A kernel takes that form at two lanes or declines there, as row
  503 does for a long-lane condition.

**What needs no offset.** A field finer than the offset's own grain reads the instant alone:
`second` wherever every offset in the batch's range is whole minutes, and `minute` wherever
they are whole hours. ClickHouse keeps the two as flags of a zone; here the database holds the
instant from which each holds, and the kernel's range check covers it. Spark itself reads no
zone to truncate to a second or finer.

**How the values reach a kernel.** A kernel's constants are literal slots
(`VarkaVectorIR.LiteralSlot`): scalars it receives in an array on every call and broadcasts
once, with their values outside the shape key. Today the compiler fills them from the plan's
literals, once a query. The offset, the change points and the range are the first slots the
evaluator fills from the batch, so row 657 designs that kind of slot: who computes it, in which
table (one a task, since two tasks run one compiled projection), and how a batch that leaves
the range runs again or declines. The only per-batch mechanism today, `VarkaInputBound`, checks
an int interval fixed at compile time and can only decline.

**What stays out of the kernel's bytes.** The zone is a property of the compiled plan, as an
input bound is, so two sessions in two zones share a kernel class. The offsets come from the
executor's `ZoneRules`, the rules Spark's row engine reads there, never from the driver
(catalogue item 127's rule, applied to zone data). A literal zone argument is a second zone with
its own slots. A zone with a constant rule is a fixed offset from the plan on
(`ZoneId.normalized`).

**Two nodes carry the family.** `ToLocal` (instant to local) and `ToInstant` (local to instant,
with its rule) are IR nodes; a zone-aware expression over a `TIMESTAMP` lowers to the
`TIMESTAMP_NTZ` kernel between them. So the fields need no kernel of their own, and a fan-out
task over a field is its admission, its coverage rows and its tests.

**The proof.** A unit suite sweeps every region of CI's JDK, Spark's short names and a sample of
fixed offsets: each change of offset, two hours either side at a one-second step, and the far
past and future, under each of the three rules, against `java.time`. The probe ran that sweep
for the formulas in under a minute, so it runs in every Build. The Spark-level suites take a
fixture whose rows straddle both changes of a year, because on any other rows a wrong kernel
agrees with Spark (catalogue item 31). The fuzzers draw the session zone from a list with
daylight saving, a half-hour change (`Australia/Lord_Howe`), a 45-minute offset
(`Asia/Kathmandu`) and a zone that crossed the date line (`Pacific/Apia`).

**Names.** New zone classes take the `Chrono` name, as the house rule has it.

*25 November 2026, from row 657's plan (`VARKA-657.md` 1 and 2.9), which read the code and ran
two more probes:* the two nodes stay (decision 17), with a second record for the kept offset; the
values a batch brings are arguments of their own after the literals, not literal slots; a form
is an emit option; the cache's statistics stop at the scan today, so the first source of a
batch's range is a pass over the column; and a form is chosen from that range, so no batch runs
twice. The work is rows 657 and 682 to 692.

### 2.3 `TIMESTAMP_LTZ` on the long lane (row 656)

The registry (`VarkaTypes`) declines `TIMESTAMP` today with the reason "its arithmetic is in the
session time zone, which is not lane arithmetic". The row turns the entry to the long lane, with
the census name `ltz` (*27 November 2026:* row 654's part b gives the entry that name first,
while it still declines, `VARKA-654.md` 4.5), and takes the path of
`sql/varka/ADDING_A_TYPE.md` for a type that joins a
lane: the registry and `types.tsv` (step 4), the fuzzers' entry and fixture column (step 9),
`TimeStampMicroTZVector` in `VarkaLaneArrow` in and out (step 10), the coverage rows (step 11),
the benchmark (step 14), the matrix and the linters (steps 15 and 16). The one new piece of
plumbing is the output: Arrow needs the session zone in the field of a `TIMESTAMP` vector, so
the evaluator carries the zone's name to `allocateVector`.

The row fuses what reads no zone and needs no new node: the load, the comparisons and null-safe
equality, the null tests, `IN`, `greatest`, `least`, `CASE`, `IF`, `coalesce` and the output.
Milestone 8's row 338 is the model: one plan and one code pull request (#1028, #1031), 40
files, most of its lines generated.

### 2.4 The census and the cast matrix (rows 654 and 661)

- `dev/varka_census.py` writes `m8/census.tsv` and reads `m8/census_curated.txt` by fixed
  paths. Row 654 gives it the milestone as an argument and a census and a curated file in this
  folder; its `--summary` already prints the pairs fused and admitted for each type, which is
  what 1.2 reads. Milestone 8's census and cast files are named by fixed paths in other readers
  too: `dev/varka_new_lane.py`, `dev/varka_regen_generated.sh`, `dev/varka_nightly.sh`, the fuzz
  workflow, the merge driver's list in `sql/varka/.gitattributes` and `VarkaCastMatrixSuite`.
  *27 November 2026:* the readers are thirteen, not these six; `VARKA-654.md` 4.3 lists each
  with its edit.
  Row 654 brings each to the milestone's files, since row 656's `dev/varka_new_lane.py --check`
  looks for its lane in the census.
- 20 entries are out of scope today with the reason "`TIMESTAMP` with local time zone".
  `current_timestamp` and `now` fold to literals before Varka sees them. The other 18 come into
  scope: 6 conversions with the epoch that read no zone; `timestamp_nanos` and `unix_nanos`,
  which are phase 2's (row 675); and `from_utc_timestamp`, `to_utc_timestamp`,
  `convert_timezone`, `date_trunc`, `months_between`, `make_timestamp`, `try_make_timestamp`,
  `make_timestamp_ltz`, `try_make_timestamp_ltz` and the cast alias `timestamp`.
  *27 November 2026:* Spark's `convert_timezone` takes and returns `TIMESTAMP_NTZ`, so the
  census holds it as an `ntz` entry (`VARKA-654.md` 4.6).
- The cast table gains `TIMESTAMP_LTZ`'s 23 legal pairs, from `Cast.canCast` and
  `Cast.canAnsiCast`: the seven numeric types in both directions, `BOOLEAN` in both directions
  under LEGACY only, `DATE`, `TIMESTAMP_NTZ` and `TIME` in both directions, and the identity.
  The 16 with a number or a boolean read no zone. `VarkaCastMatrixSuite` holds the table to
  Spark's three legality functions, as it does today.
- **After milestone 8's close** (decision 11). Row 654 writes this milestone's census beside
  milestone 8's, which stays as its close left it, so no new type moves a count the close
  read.
- **The nanosecond types (row 661).** Spark's support moves weekly, so admission is not a hand
  list: a suite asks Spark's own type check, with the preview flag on, whether an entry accepts
  the type, and writes the answer as a table the census reads, as `VarkaTypesSuite` writes
  `types.tsv`. An entry Spark rejects carries that as its reason, and a later sync then moves
  cells by itself. The flag is on by default under tests and off in production, so the
  census sets it and does not rely on the default. The nanosecond types add 20 cast pairs
  (`VARKA-660.md` 4.6): with `DATE`, `TIME`, the two microsecond timestamps and each other. Row
  681's register of upstream behaviours takes SPARK-56822, the preview, as a moving dependency.

### 2.5 The nanosecond timestamps (rows 660 and 662)

- **Spark's value** is a `TimestampNanosVal`: `epochMicros`, a long, and `nanosWithinMicro`, a
  short from 0 to 999. Its range is the microsecond types' whole range, not a long of
  nanoseconds. The flag `spark.sql.timestampNanosTypes.enabled` is internal and off in
  production; SPARK-60335 made every function without nanosecond support reject the type in
  place of narrowing it.
- **What a kernel sees.** The Arrow cache stores the value as a struct of two children, a long
  and a short. It is the first Spark column that is two Arrow vectors, and `isArrowBacked`
  admits only lane vectors today. One value is two words, as a 128-bit decimal is in the
  registry; the output is a struct of two vectors.
- **Precision** is in the type, not in the value's layout: a cast to a lower precision floors
  the nanoseconds to a power of ten. Row 660 decides how that enters the census and the cast
  table. The plan's lean is one type per kind, `ntz_ns` and `ltz_ns`, with the precision a band
  only where an answer depends on it, as `dec` carries its two bands; six types would multiply
  rows whose kernels are the same.
  *27 November 2026:* the owner chose two types with a band (`VARKA-660.md`): 137 (entry, type)
  pairs and 20 cast pairs, where six types give 411 and 84. The answer depends on the
  precision in `timestampadd` with the `NANOSECOND` unit and in six cast pairs. The seven date
  functions that take a `DATE` count over the two types, by his word of the same day.
- **Two layouts (row 662), both built.** (a) Two words, the cache's own form: exact over the whole
  range, and every field reads the microsecond word alone, so the fields are the microsecond
  kernels. Only `second` with its fraction and the arithmetic touch the second word. (b) One long at
  the column's precision, as ClickHouse's `DateTime64`, QuestDB's nanosecond type and DuckDB's and
  Arrow's unit types hold a timestamp: one word and plain arithmetic, a multiply and an add on load
  and a division on store. Its range is the years 1677 to 2262 at nine digits, ten times as wide at
  eight and a hundred times at seven, and a batch outside it declines. The measurement is on the
  baselines of row 655. The library (row 679) holds both layouts first, outside Spark, and its
  benchmark of the two shapes on the same values (`VARKA-679.md` 5.2, L14 and L17) is their first
  measurement.
  *28 November 2026:* the owner asked that the representation be measured for vectors before it
  is built, as SPARK-56822 analysed it for a scalar engine. Row 662 is now that measurement
  alone: four representations in hand loops (Spark's two parts, one long, seconds with
  nanoseconds, days with nanoseconds), their cost table, and their conversions as proved
  equalities. Row 699 builds the cache's struct in and out and the kernels: over all three
  representations that hold the whole range, by the owner's answer of the same day, and over one
  long where it is the fastest, with the measurement naming each class's default. Where this
  section or a row's line says that row 662 builds the struct, a layout or a kernel, read row
  699. The two layouts above are no longer assumed. A representation is not fixed for the type:
  the table and the equalities are kept so that a choice by query and by source (`m10/SCOPE.md`
  item 11) stays open.
  *29 December 2026:* the study runs in `vechrono`, in five parts (`VARKA-662-PARTS.md`).
  *1 January 2027:* it is read. Spark's two parts are the default of every class at 128, 256 and 512
  bits, by a win or a tie, and one long of none; at 128 bits five classes take a scalar body
  (`VARKA-662-PARTS.md` 11).
- **Floor, never round.** A cast to a lower precision floors in Spark. Trino rounds half up,
  DuckDB rounds half away from zero and Arrow truncates toward zero, so none of the three is a
  reference here.
- **Edges.** SPARK-57838, in the fork, says where Spark raises at the range's ends; the tests
  pin those values against `TimestampNanosVal`.
- **Zones.** A nanosecond `TIMESTAMP_LTZ` takes row 657's offset on its microsecond word; an
  offset is whole seconds, so the nanosecond word is untouched.

### 2.6 Shared files (rows 642 and 653, and milestone 8's row 646)

Parallel rows conflict in three kinds of file, and the fan-out multiplies each.

- **The task table.** Two rows that edit neighbouring lines of `PLAN.md` conflict. Row 646 of
  milestone 8 moved each row to a file of its own, for this plan and milestone 8's (25 December
  2026), and `dev/varka_plan_rows.py table` prints the table.
- **The option files.** Row 642: an emit option is declared in one place.
- **What every type row appends to or regenerates.** A cast task of milestone 8 (#1434) touched
  23 files. Its own were five: a compiler family, two suites, the row's plan and a benchmark.
  The rest were shared: `VarkaCoverageSuite.scala`'s rows, `VarkaExpressionCompilerSuite.scala`,
  `census_curated.txt`, one line of `casts.tsv`, `skips.tsv`, and the generated `coverage.json`,
  `emitted_bytes.json`, `width_audit.json`, `census.tsv`, `casts_fused.tsv` and the docs table.
  Row 546's merge driver (#1293) merges the generated ones in a local clone, but GitHub's
  mergeability check and its squash merge run no driver, so each merge to master leaves the
  other open type rows in conflict, and each then costs a merge, a regeneration on the laptop
  and a new Build. Regenerating in CI after a merge is excluded: the fork has no token.

Row 653's rule: a task adds files of its own and edits only its family's. The lists a task
appends to become one file an entry (a coverage row, a compiler expectation, a curated claim, a
cast pair, a skip line), read by the suites and the tools that hold the lists today; a generated
file and each of its digests are split the same way, so a regeneration writes only the task's
own files. Sibling casts sit on neighbouring lines of `casts.tsv`, so a split by family alone
is not enough.

*27 November 2026:* `VARKA-653.md` is the plan. The three generated JSON files stay where a reader
opens them, as views that git ignores, and what is committed is one record a row; the coverage table
and the skip list keep what they hold and take a new entry as a file; the docs' row tables are
rendered in a commit of their own. By the owner's word the census's files are row 696's.

### 2.7 The cheaper models' work (rows 658 and 659)

*29 December 2026, by the owner's decision of that day (decision 3):* the builders of the pilot
and of the fan-out are Claude Opus agents, not the three cheaper models. Read "a model" below as
the agent that builds the task. What stays: the generated task plan, the oracle, `ready`, the
lead's review with one fix round, the lead opening every pull request, and the ledger. What
ends, marked again where it stands: the choice among three models and the admission rule. A
brief may allow no sbt on the laptop, as the pilot's did. Then the oracle and `ready` cannot run:
the builder's report names them as not run and lists what ran instead, the Build and the option
matrix verify the pull request before it merges, and the lead, not `ready`, takes the task as
ended. The rest of this section is the text as it was planned.

**The task plan** is generated, not written by hand, so that it holds nothing to decide. For one
entry and one type it names:

1. Spark's class and the methods that define the answer.
2. The sibling to copy: the merged kernel of the nearest type, with its tests.
3. The files to add and the files to edit, in order, and what goes in each.
4. The commands, in order, each with the output it must print: `dev/varka_emit.sh` on the
   expression must read `FusedOutput`; the family's suites; the differential suite; the
   regeneration; `python3 dev/varka_census.py --check`; `dev/varka_msg_check.py pr`.
5. The declines to keep, each by its reason and its test.
6. The house rules that bind the change, quoted from the `AGENTS.md` files, and the attribution
   line with the model's own tool name.
7. What not to do: no new IR node the plan does not name, no edit outside the listed files, no
   change to a default.
8. How to open the pull request: the branch, the title, the body's sections, the ledger line.

`sql/varka/ADDING_AN_EXPRESSION.md` is the page such a plan points at, and it describes
milestone 4's engine: int lanes only, `m4/PLAN.md` as the task table, `dev/varka_gate.sh` as the
gate. Row 658 brings it to today's tree.

**The oracle** is one command for an entry and a type: the compile, the suites the task names,
the regeneration, and the checks. It fails on an unfused entry, on a stale generated file, on a
pull request over the size cap, and on a benchmark section slower than the row path.

**Where a model works** (decision 10): on the laptop, where it runs the oracle. The laptop runs
one heavy JVM at a time, so a model's run takes the lock the coordinator's runs take, and the
tasks go through it in turn. That makes the oracle's time the fan-out's rate: the pilot
measures it, and row 653 keeps a task's regeneration to its own files. CI verifies each pull
request, as it does every pull request.

**The loop.** The coordinator generates the plan. The owner gives it to a model. The model
builds, runs the oracle and opens the pull request. The review (`/code-review high`) posts its
findings on the pull request, and the model fixes them: one review and one fix round. Then the
pull request merges, or the coordinator takes it over, or the task returns to the pool. The
ledger records which, with the builder, the rounds and the finding counts; a pull request the
coordinator had to rewrite does not count as built by the model.

*27 November 2026, the owner's answer to `VARKA-658.md`'s question 2:* the model does not
open the pull request. It builds, runs the oracle, runs `dev/varka_fanout.py ready` and
stops at `READY` with a report. The lead then gates and reviews the branch and opens the
pull request through `open-pr.sh`, as for every pull request; it gives the review's
findings to a builder as a file, and that fix round ends at `READY` again.

**The pilot (row 659).** The four casts from `TIME` to the integral types are legal, unfused
and claimed by no row. Each is a floor division by the nanoseconds in a second, the narrower
targets checking their range; `dt -> bigint` is the fused sibling, and they need no new type and
no zone.

- *First* (decision 12), one model builds `time -> int` from its generated plan, and the pull
  request goes through the loop above. What it teaches goes into the template before the next.
- *Then* the other two models take `time -> smallint` and `time -> tinyint`, and the first
  takes `time -> bigint`, in flight together. Three siblings of one family are row 653's
  hardest case.
- *Admission:* a model joins the fan-out when its pilot pull request merges within two fix
  rounds. One that does not gets a second task, one of the five always-null casts from `DATE`;
  after that its share goes to the others or to the coordinator, and G5 reports the share as it
  is.
- *29 December 2026* (decision 3): there is no second and third model, so the four casts are one
  task with one card, `fanout/VARKA-659-time-to-integral.txt`, and no model is admitted or
  refused: the fan-out rows follow the pilot. The casts of row 669 that read no zone start beside
  it, on the lead's order of the same day, since they need nothing the pilot decides.

*27 November 2026:* `VARKA-658.md` is the plan. One tool, `dev/varka_fanout.py`, renders a
task's plan from a card, holds a change to the files that plan names, runs the oracle and
prints the ledger. Four things differ from the list above. The oracle asks
`VarkaCoverageSuite` whether the task's coverage rows fuse, not `dev/varka_emit.sh`, whose
default columns are not the coverage table's. The model writes no ledger line: its pull
request's body carries the oracle's line, and the lead writes the ledger. A benchmark
section whose numbers the branch does not bring is reported as owed and does not fail; it
fails once the runner's numbers are committed on the branch. And the model opens no pull
request (item 8, and "The loop" below): it stops when `dev/varka_fanout.py ready` prints
`READY`, and the lead opens the pull request after its own gate and review. The library's
pull requests (2.10) are ledger lines of a kind of their own, counted beside the fan-out's
share.

### 2.8 The upstream sync (row 663)

*Done on 27 November 2026 (#1773, row 663); this is the text it was planned from.* The fork's base
is apache/spark of 10 November 2026, 345 commits back. The sync brings
SPARK-61538 (special datetime values in casts to the nanosecond types), SPARK-62149 (`try_abs`
and `try_negative`, which take the two interval types and so add census pairs to G3),
SPARK-61352 (the query context of interval errors, which ends the reason of three
interval-division declines) and SPARK-56076 (the types framework's row access, to be read for
what it changes under Varka's readers). The census fails on the three registry names the sync
adds until each is curated in or out. The sync waits for #1708 and #1675, and for the owner's
answers on those names.

*21 December 2026, from milestone 8's debt register (`m8/PLAN.md` 11), by the owner's answer 2(a)
at its close:* the sync merged (#1773), but the three declines still name VARKA-414
(`VarkaIntervalCompiler`: `ym / -1`, `dt / -1` and the day-time decimal divisor under one), and no
test runs a residual division that raises in a mixed query. Lifting them, with that test, a
residual `ym / 0` and the same-type ANSI cast `CAST(ym / -1 AS INTERVAL YEAR TO MONTH)`
(`m8/VARKA-414.md` 10), is row 103's. *1 January 2027:* row 873 lifts them, with a test
of the raise of each, of the mixed query, of the residual `ym / 0` and of the cast.

### 2.9 What other engines do

Read on 25 November 2026 in the local checkouts of ClickHouse, QuestDB, Trino, Druid, Velox,
Gluten, Comet, DuckDB, StarRocks, Arrow, DataFusion and abseil's cctz. None of them converts a
named zone in vector code: each reads the zone a value at a time. ClickHouse was read directly
and the others by a survey; a row checks a claim again before it leans on it. The reading note
behind this table comes after the catalogue's move, since `dev/varka_catalogue_move.sh` took every
reading note of this folder with the catalogue.

| engine | how it reads a zone | what this plan takes |
| :--- | :--- | :--- |
| ClickHouse | a table for each zone with one entry a local day from 1900 to 2299: the day's first instant, its calendar fields and the day's change of offset; a lookup is a division and two compares, with no search (`DateLUTImpl`); two flags say that a zone's offsets are whole hours or whole minutes | a table whose bucket holds at most one change, read with no search; the two flags, which free `minute` and `second` of the zone |
| cctz | sorted changes, each with its local time on both sides, so one compare says whether a local time is unique, skipped or repeated; a hint remembers the last change found; the yearly rule written out for 400 years, later instants moved back by whole cycles | both local times in the database; the carried steps, which are its hint for a batch; the 400-year cycle |
| QuestDB | the JDK's own change arrays, copied, with a cache of each year's rule; it remembers the interval it is in and when that ends, and starts doing so only after two near misses; one long of nanoseconds for its nanosecond type | the database read from the JVM's own rules; the guard against thrashing on instants in no order |
| Trino | Joda for every value; a `timestamp(p)` past six digits is a pair, microseconds and the picoseconds of the microsecond, and a field reads the first word alone | the two-word layout and its rule for fields |
| Druid | Joda for every value; truncates in UTC when every offset of the zone is a multiple of the unit | the same test, over the offsets in the batch's own range |
| Velox, Gluten | a binary search for every value and no cache; fixed offsets in whole minutes, and `second` reads no zone | its gaps as tests: an offset with seconds, and Spark's own daylight-saving test for `timestampadd`, which Gluten excludes |
| Comet | UTC is arithmetic and any other zone a library call a value; `date_trunc` outside UTC, `from_utc_timestamp`, `make_timestamp`, `months_between` and `timestampadd` run in Spark's own code; a zone with a constant rule becomes a fixed offset when the plan is built | the fixed-offset test at plan time (`ZoneId.normalized`) |
| DuckDB, Arrow, DataFusion, StarRocks | a calendar or library call a value; one long at the type's precision for nanoseconds; in an overlap DuckDB takes the later instant | the long at the column's precision as the second nanosecond layout; each difference from Spark as a test |

### 2.10 A library for the batch forms of `java.time` (row 679)

The owner's decisions 13 and 16: the library is `vechrono`, at `vecbricks/vechrono`, a
repository that row 679 creates when it starts. vfdlibm is the model: its own repository, a
release on Maven Central,
a test-scope dependency of `sql/catalyst`, and never a runtime dependency of a kernel.

- **What it holds.** For each `java.time` method that Spark's datetime expressions call, a form over
  arrays with the same answer in every lane: the zone database of 2.2 and the offset forms, local to
  instant under the three rules, the calendar and clock fields, the sums with days and months, the
  difference of two local date-times, and truncation. Every form has nanosecond precision from the
  library's first release, in two shapes (the owner, 27 November 2026): the two words of 2.5, a long
  of microseconds and the nanoseconds within it, which is the contract over the whole range; and one
  long of nanoseconds, a measured arm over the years 1677 to 2262. It holds no parsing, no
  formatting and no `java.time` objects.
- **Its contract** is `java.time`'s answer to the nanosecond, bit for bit, in every zone of the
  running JVM. The every-zone sweep of 2.2 is its test, and the forms' benchmarks at each vector
  width are its record. The probes of 2.2 are its first content.
- **The first implementation.** A form is built there first: a build takes seconds and needs no
  Spark, and a function with `java.time` as its oracle is the smallest task a cheaper model can
  take. Varka then lowers the form in its own IR, by its own measurement, since fused code calls
  no library; the port is paired with the library's pull request.
- **The test reference.** Varka's suites check a kernel against the library's form and against
  `java.time`, as the math ports' suites check against vfdlibm and `StrictMath`.
- **What waits, and what does not.** *23 December 2026, the owner:* "We should check all our ideas
  and approaches on vechrono first of all." A row that builds a datetime algorithm or layout waits
  until the library's form of it has merged, and a choice among forms until it is measured
  (`VARKA-679.md` 4.0b). No row but 662 waited on a release, and 0.1.0 is out: a
  suite reads `java.time` alone until the release holds what it calls.
- *27 November 2026, from the plan of row 679:* a Varka suite can name only a class of the
  library's pinned release, so the cross-check against the library joins with the Varka pull
  request that raises the pinned version. And the cheaper models' pull requests in the library
  count for G5 only if row 658's ledger takes them: that row's plan decides how.
  *29 December 2026:* decision 3's new text names the pilot and the fan-out rows, not the
  library; who builds there is row 679's to say.

### 2.11 What the scope catalogue gives this plan

The scope catalogue was read item by item on 25 November 2026 against the goals. An item is this
milestone's when it serves one: the datetime surface (G1 to G4), the speed of the long-lane
kernels the timestamps run on and the comparison with stock Spark (G7), or what the fan-out's
rate and safety rest on (G5).

- **Taken** (decision 14). Item 120 as row 680; item 123 as row 681; row 590 of item 138's
  table, which tests a pull request merged with master, item 129's subject; item 132 as a part of
  row 655; and, from item 39's table, `make_ym_interval` over plain int columns as a part of row
  672. Items 31, 117, 121, 125 and 126, bullet 7 of item 89 and row 642 were taken when this
  plan opened, and item 50 on its condition (G3).
- **Read by a row's plan, with no row of their own.** Row 657 reads three: where a form is
  chosen (item 127 wants each CPU-dependent form chosen on the executor that runs it, and
  today's three are chosen on the driver); how the session zone reaches the compiler (item
  106's one value for the per-compile settings); and the range from the cache's statistics (the
  statistics-directed guards of item 15's table and the batch bounds of item 39's). Row 678
  reads item 10, where one table entry holds a day's fields beside its offset. Row 662 reads
  item 11, which makes a physical representation the compiler's decision. Row 658 reads the
  checks of item 112.
- **Related, and left in the catalogue.** The mechanisms for a choice by host (items 73, 101,
  118, 119, 131 and 134), by decision 15. The levers that a missed bar of G7 would call for
  (items 14, 37 and 99; item 13 is rows 871 and 872 since 31 December 2026). The tuning of
  calendar kernels that already fuse (item 87, and the calendar rows of item 15's table). Fork-only date functions (item 12) and a date column's
  bound past the year 9999 (item 102), which are not Spark's surface and not Spark's data. CI
  throughput (item 122 and the matrix and harness rows of item 138's table): the length of
  section 4 needs about four merges a working day, and the last 200 merges took 17 days.

## 3. Tasks

Sizes are the house's small, medium and large. A row opens **Filed** and has no plan file until
its first pull request. Whoever takes a row says so on its issue before starting, the owner
included, so that no row is built twice. Rows 667 to 669, 672 to 674 and part c of 873 are
fan-out rows: one row a family, one part a pull request, two to four sibling entries a part, each
part from a generated plan.

The table is one file a row under `rows/`, named by the row's number; `dev/varka_plan_rows.py table` prints it and `row <n>` prints one row.

<!-- varka-task-table -->

### 3.1 Goals to rows

| goal | rows |
| :--- | :--- |
| G1 `TIMESTAMP_LTZ` | 654, 656, 678, 657, 682, 683, 688, 690, 811, 667 to 671 |
| G2 every zone | 679, 678, 657, 684, 686, 693, and the tests of 668 to 671 |
| G3 remaining features | 30, 89, 95, 103, 664 to 666, 672, 873 for the two parts 672 left, and 681 for the upstream they wait on (351, 364 and 366 moved to milestone 10 on 21 December 2026) |
| G4 nanoseconds | 660 to 662, 673 to 675, 681 and 699 |
| G5 delivery from task plans (cheaper models until 29 December 2026, decision 3) | 653, 696, 658, 659, 590, the fan-out rows (667 to 669, 672 to 674 and part c of 873), the library's functions (679), and 642 and 646 under them; 801 to 805, from the review at milestone 8's close; 807 and 808; 810 |
| G6 the posts | 869 (`TIMESTAMP` with microseconds), 676 (the nanosecond timestamps, at the end) |
| G7 speed | 655, 678, 657, 685 to 687, 689, 691, 692, 680, 712 for the Arm host's answers, 713 for the two-lane shapes' speed on Arm, 870 for the copy a filter makes of 8-byte columns, 871 and 872 for the handover of a projection's rows, 874 for what row 809 cost `date_add`, and a benchmark section in every `TIMESTAMP_LTZ` row |

### 3.2 What the carried rows hold

Rows 30, 95, 103, 351, 364 and 366 are mostly built: 31 local branches from 20 to 23 November
2026 hold their parts, each named for its row and part (`varka-30a1-r` to `varka-366a3-fuzz-r`).
The statuses of rows 30, 95 and 103 name their parts; those of rows 351, 364 and 366 still read
Planned, and each takes its parts with its first pull request. Landing a part is a merge of
master, a review, a push and CI, in the merge queue's order; the parts over the 128-bit decimal
(351's last, 364 and 366) wait for milestone 8's rows 360 to 363.

*21 December 2026:* rows 351 and 364 moved on to milestone 10 (`m10/SCOPE.md` item 154), by
the owner's answer 4 of 21 December 2026 to the review at milestone 8's close (`m8/PLAN.md` 14);
row 366 followed by the owner's word of the same day. Their branches stay as they are.

*27 November 2026:* five more rows came from milestone 8 with its close path (`m8/PLAN.md` 12.5),
each with its number, and its state and record still in `m8/PLAN.md`: 577 and 604, the decimal
remainder and its two-lane option (577a waits on row 30; 577b, and 604's part 2 with it, on
milestone 8's rows 359 to 363); 579, the fuzzer's calendar node over a narrowed long; 609, the
guard in an `IfElse` condition that row 103's build found; and 646, one file a plan row, which 1.4
already lists before the fan-out. Their plans stay in `m8/`. Four are built in part on local
branches, kept unmerged: `varka-577b2-remainder-arm-r` (8 commits, 22 November 2026),
`varka-577-pair-remainder` (2 commits, 20 November 2026), `varka-604c-remainder-option` (19
commits, 20 November 2026), `varka-579-fuzz-calendar-narrow` and `varka-609-ifelse-guard-arms` (5
commits each, 23 November 2026). Row 646 has no branch.

*20 December 2026:* two more rows came from milestone 8 by the owner's answers of that day
(`m8/VARKA-354.md` 13): 89, the year-month interval divided by `-1`, a zero or `long` literal, a
column, a fraction or a decimal (`m8/VARKA-89.md` 9), beside rows 30, 95 and 103 under G3; and
646 again, whose move of milestone 8's table to `m8/rows/` (part 2; the tool merged as #2167)
waits for that table to freeze at the close.

## 4. Order

*23 December 2026, the owner's order for the start,* milestone 8 being closed and wave 1 open:

1. Row 806.
2. A new sync with apache/spark, which gets a row of its own.
3. Rows 646 and 653, two of the shared-file fixes, built: of row 653 the parts A1 and A2, since its
   parts B to F wait for rows 654 and 656 (`VARKA-653.md` 12). The plans of rows 801, 802 and 805
   are written meanwhile.
4. The refactoring rows, on the owner's word of the same day, next after those two: row 642, the
   third shared-file fix; row 807, the split of the IR's nodes; row 803, the lane switches; and row
   804, the table of the math functions.

Row 654 comes next, then row 655's `TIMESTAMP_LTZ` classes, which row 656 needs, then row 656. What
wave 0 left unbuilt has its state in the task table.

**Wave 0, while milestone 8 ran.** Nothing here adds a type to the census. This plan; the
catalogue's move; rows 646 and 642, which are milestone 8's throughput work too; the plans of rows
653, 657 and 660; row 678, which is new classes and their tests (the library, row 679, was to start
after milestone 8's close, on the owner's word of 27 November 2026; since 23 December 2026 row 678
ports the library's files instead); row 655's `TIMESTAMP_LTZ` classes, the second run of the
`TIMESTAMP_NTZ` ones and its timestamp surface (`VARKA-655.md`, parts A to E); the carried rows'
built parts; rows 590 and 681, which move no census cell; row 663, once #1708 and #1675 had merged.
The carried parts and the sync moved cells of milestone 8's census while it was open, as its own
rows did; its note of 25 November 2026 says how its close reads them.

**Wave 1, from milestone 8's close** (decision 11): the census opens to the new type. Rows 654
and 656; row 653's code, its parts that move a list after row 656's part B
(`VARKA-653.md` 12); row 658; and row 680, whose findings before the close would fall on
rows milestone 8 was still building. Row 806 goes first: until it lands, a wave 1 pull
request that runs Spark's matrix can time out in the catalyst job.

**Wave 2.** Behind row 807, rows 682 and 683, then row 657, and behind it rows 684 to 690; the pilot
(row 659); then the fan-out that reads no zone: row 672, row 667 and the first 16 pairs of row 669.
*29 December 2026:* the first 16 pairs of row 669 start beside the pilot, not behind it (2.7).
Row 696 (the census's files, split from row 653), behind rows 654, 656 and 653, and before the
pilot's second round where it is ready by then.

**Wave 3.** Behind the zone: the fan-out rows 668 and 669, and the full-strength rows 670, 671 and
664 to 666; rows 669 to 671 wait for row 690. Rows 691 and 692, the zone's measurement, and row 693
after row 690.

**Wave 4, phase 2's foundation, beside wave 3.** Behind row 803, rows 660, 661, 655's nanosecond
classes, 662.

**Wave 5.** Rows 673 to 675.

**Wave 6.** Rows 676 and 677. Row 869, the first post, waits for waves 2 and 3 alone.

*31 December 2026:* the handover of rows goes beside the waves, in this order: part R3 of row 872,
row 871, a run of the gate, and part R2 of row 872 if that run asks for it. Row 680 closes after them.

**The paths that set the length.** Zones: row 806 and the new sync, then 654, 655 and 656, with
679's L2 to L7 and then 678 beside them, 807, then 682, 657 and 690, then 668 to 671. The cheaper
models' machinery: 646, 642 and 653, then 658, 659, then every fan-out row. Nanoseconds: 660, 803,
661, 662, 699, then 673 to 675 (`vechrono`'s 0.1.0, which 662 waited for, is out; what of 699 needs
no numbers of 662 is in `VARKA-662-PARTS.md` section 8). The carried decimals: none left (351, 364
and 366 moved to milestone 10).

**The length.** About 130 pull requests and about seven working weeks from row 663's merge (section
6), at the rate of 9 to 25 November 2026, when the last 200 merges took 17 days and 37 of them were
plans, and with milestone 8's tail then sharing the slots. Decision 14's five additions are about
eight pull requests more; prediction 1 of section 6 stays as registered and is scored so.

## 5. Risks

- **Milestone 8's close slips.** *Past: it closed on 23 December 2026.* It had 102 open rows when
  this plan was written, and every wave after wave 0 waited for it (decision 11).
- **The per-batch slot is a new kind of kernel argument,** and a pass before the kernel has cost
  10% to 17% before. The row's plan comes first, and "steps, carried" has no pass.
- **Two 64-bit lanes.** This JVM compiles no mask there, and the probe's masked steps ran slower
  than `java.time`. A zone kernel takes the form with no mask at that width or declines, and
  G7's 128-bit bar is read with that.
- **A kernel that declines.** A form that sends most batches to the row engine meets the census
  and fails G2 and G7; both name the fixture that shows it.
- **One laptop.** The cheaper models, the coordinator's regenerations and the owner's own rows
  share one heavy JVM at a time (decision 10). The oracle's time a task is the fan-out's rate;
  the pilot measures it before the fan-out is sized.
- **The cheaper models fail the pilot.** The generated plans and the oracle still pay: the
  coordinator builds the same tasks at less cost, and G5 has no threshold. *29 December 2026:*
  the risk is gone with decision 3; no cheaper model took the pilot.
- **Row 653 is late.** Then the fan-out runs one pull request at a time, each merge costing the
  others a regeneration.
- **Spark's nanosecond surface moves.** Row 661 reads Spark at the last sync; one sync is fixed
  before wave 5.
- **The first column of two Arrow vectors.** Row 699 leans on row 359's two words; if that
  path does not carry a struct, the row grows.
- **The review's load.** About 50 pull requests from the cheaper models, each with one review;
  the findings go on the pull request so that a model can act on them.
- **Time-zone data differs** between CI's JDK and an executor's. Offsets are read on the
  executor, and the sweep names its JDK.
- **A library of its own** (decision 13) is a second repository to keep. vfdlibm's rule is the
  control: a port here is paired with the pull request there, and nothing here waits on a
  release.
- **The gate finds losers outside the datetime families.** Row 680 puts each on its committed
  list with the row that owns it and fixes none of them here; the gate then fails on a new
  loser or a worse one only, so a `TIMESTAMP_LTZ` row that loses is not hidden among them.
- **A benchmark's runner.** G7 is stated on the EPYC 7763, so a run made for it pins that CPU
  (`expected-cpu`); a run on another CPU is kept under its own class and is no G7 number.

## 6. Predictions, registered 25 November 2026

Scored at the close, each against the record.

1. The milestone takes about 130 pull requests, between 100 and 160: the carried rows about 30,
   the foundation and the shared files about 35, the fan-out rows about 35, the full-strength
   datetime rows about 25, the close 3.
2. Row 656 lands in one plan and at most two code pull requests, as row 338 did.
3. One offset a batch declines every batch of a year of instants in no order in a
   daylight-saving zone, and none under UTC. This is arithmetic, and the measurement is its
   check. *Scored the same day by the probe of 2.2, which ran after this was written: 1000 of
   1000 batches span a change, at 4096 rows and at 10000.*
4. Over such instants the fields run at least ten times the row path at 256 bits on the EPYC
   7763, twice G7's bar: the row path pays `java.time`'s zone lookup for every row on top of
   what a `TIMESTAMP_NTZ` field costs it, and the kernel adds a few compares.
5. The fastest form at two changes a batch is "steps, carried"; the table wins only past eight.
   *Scored the same day on the laptop: right at four lanes, where the table wins past about nine
   changes; at eight lanes it wins only past about twenty. The runner's score is row 691's.*
6. Both nanosecond layouts run the fields at the same rate, and the single long wins only on
   the arithmetic.
7. The pilot's first pull request merges within two fix rounds, and not with no finding.
8. The cheaper models build at least half of the fan-out's pull requests. *29 December 2026:*
   decision 3 changed before the first fan-out pull request, so the close scores this as not
   tested, not as wrong.
9. The close is seven working weeks after the sync's merge, between five and ten.

## 7. Debt register

One bullet per debt: what it is, why it is a debt, and what closing it would take. Opened on 1
January 2027, at the close of row 802. Per `sql/varka/AGENTS.md`, a swept entry is rewritten in the
past tense with what the sweep found, never deleted.

* **Scripts outside the repository can merge without the matrix checker.** In the lead's
  `~/varka-ops`, `merge-verified.sh` and a few like it call `gh pr merge`, and matrix drivers that
  are still in use reach them, `matrix-vb.sh` when the scope is `none`. No merge has gone that way
  since the merge script was in place (`VARKA-802.md` 9, "The close"), but nothing stops one, and it
  would leave no verdict, no trailer and no line in the log. Closing it: point the live callers at
  `dev/varka_merge_pr.py`, delete `merge-verified*.sh` and the one-off scripts, and dispatch with
  `scope=auto` in place of `matrix-scope.sh`. It is the lead's work, with no pull request.
* **A change to the matrix checker reaches the check on a pull request hours late.** The job of
  `update_build_status.yml` clones master once and runs `varka_merge_check.py --post --watch` from
  that clone, for up to 340 minutes. On 31 December 2026 the old code turned a right verdict on
  #2622 back to a `failure`, 20 minutes after the fix had shown it. Closing it: refresh the clone
  when the checker on master changes, and start the child again, since a running one keeps the code
  it loaded.

## 8. Mid-course review (1 January 2027)

The owner asked on 1 January 2027 for a self-review in the middle of the milestone. It covers 23
December 2026 to 1 January 2027; the facts were read until 00:03 on 2 January (EET), and what landed
later is not counted, but for the matrix of 8.3 that says so. An agent wrote it, not the lead. The
owner approved it on 2 January and answered its four questions (8.4). **H** is the lead's handover
log (day and time) and **audit** the close audit of that evening; both are kept outside the
repository. **Count** is a count made for this review from GitHub's API, `git` or the plan files. A
"batch" joins several pull requests for one test run.

### 8.1 Verdict

The engine's goals are nearly reached. Coverage went from 696 of 877 pairs on 25 December to 973 of
1,129 on 1 January; the total grew as new types joined the census. Goals G1 to G4 meet their
measures of 1.2 on master. Their text in 1.1 asks for a little more, which is still open: the
six-field `make_timestamp`, most forms of `months_between`, and the year-month `time_bucket` over a
`TIMESTAMP`. The speed goal G7, the second post and the close are not. The work arrives faster than
it is proven: of twelve combined branches one passed its first full matrix, and seven of the other
eleven failed at the default options, which an ordinary Build shows. The ten days brought to light
four wrong results on master, all found by our own reading and proofs; one is still there.

### 8.2 Report 1: the milestone against section 1.2

| Item | Verdict | Evidence | Left |
| :--- | :--- | :--- | :--- |
| 1, G1: `TIMESTAMP_LTZ` | **met** | 73 of 76 pairs on master, 57 needed (count) | not asked by the item: `make_timestamp` of six fields, most forms of `months_between` (`census.tsv`) |
| 2, G2: every zone | **met** | the sweeps and ten-year tests run in the Build (audit) | - |
| 3, G3: other datetime types | **met** | 272 of 291, 262 needed (count) | - |
| 4, G4: nanoseconds | **met** | 63 of 66 and 62 of 65; 49 and 48 needed (count) | - |
| 5: carried rows 30, 95, 103 | **not met** | all built; runs are owed, and for row 95 tests too (audit) | the runs, and the tests of row 95 |
| 6: rows 664 to 666 | **met but for 664** | 666 is Done; 665's last parts landed with #2652, its row still says Started; 664 is done in part: the year-month `time_bucket` fuses over a `TIMESTAMP_NTZ` (`rows/664.md`) | for 664: part j, the same over a `TIMESTAMP`, on master, and a green run of `varka-sweeps.yml` that holds the buckets. The first is the weekly run due on 2 January |
| 7: a reason for every gap | **not met** | `gcd` and `lcm`, 8 pairs, name no row on master or in batch 8 (count) | row 913 is written, not landed |
| 8, G5: fan-out ledger | **met** | nine ledger lines; cheaper models built none, as decided on 29 December | - |
| 9, G6: two posts | **half met** | the microsecond post is out (row 869); the nanosecond one is a draft | the surface run, then publish |
| 10, G7: speed | **not met** | next table | code, runs, the surface |
| 11: rows 590, 680, 681 | **met but for 680** | 590 and 681 are Done; the gate must run again after batch 7 | one gate run |

**G7 by section**, recounted from the audit's list of sections (EPYC 7763):

| Width, and what item 10 asks there | Sections | Meet it | Short of it |
| :--- | ---: | ---: | ---: |
| 256 bits: twice the row path, five times in a zone kernel. Without the `Casts` class: its only 256-bit file is of 26 December, older than its kernels | 398 | 390 | 8 |
| 128 bits: not slower than the row path | 470 | 441 | 29 |

The 128-bit files are older than three kernel changes that should help, so 29 says what to measure
again, not what holds. At 256 bits, six of the eight are `months_between` and the six-field
`make_timestamp`; two are `timestampadd(MONTH, ...)`. No timestamp surface result is committed
(count).

**Coverage** (count, `census.tsv`): 696 pairs fused on master on 25 December, 720 on the 30th, 818
on the 31st, 973 on 1 January; the census itself grew from 877 pairs to 1,129. Almost all the gain
came in two pull requests, #2597 on 31 December and #2652 on 1 January. The sync takes two pairs
away and row 911 gives them back.
**Rows** (count, `rows/` of batch 8): 84, of which 37 Done, 5 moved away and 42 open. Of the 62 rows
of 22 December, 31 are still open; 22 rows were added since (five of them, 801 to 805, were agreed
at milestone 8's close), and 11 of the 22 are open. By kind the audit has 43, the same 42 and row
89, whose file is in milestone 8's folder: 16 need a text, 13 a run, 6 a merge, 6 code, 2 are the
close. **Merges** (count): 272 pull requests in ten days, 27 a day, most on 28 December (52): 160
with code, 85 plans alone, 27 results alone. 51 touch only later milestones.

**Built, not landed** (count): the sync #2653 (1,592 counted lines), batch 7 (14 branches), batch 8
(7 more), and for batch 9 eight branches: 670e, 95e, 699m, 699s, 689n and 689o (230 to 990 counted
lines each, H), 670f and 670g. 653 B to F are built and planned last.
**The critical chain**: sync, batch 7, the gate, batch 8, batch 9, the last measurements, the post,
the close. The evening's audit had called batch 8 the last. Each link is a full matrix (7 h 36 min
the last time) or a run of 2.5 to 3 hours.

**What the plan expected**

| The plan said | What happened |
| :--- | :--- |
| 100 to 160 pull requests in all | 183 touched milestone 9's plans in these ten days alone (count) |
| Fields at least ten times the row path at 256 bits | 19 of 60 sections in Los Angeles are; all meet the bar of five |
| Cheaper models build half the fan-out | dropped on 29 December before the first try |
| The close five to ten weeks after the sync of 27 November | still possible: five weeks were up on 1 January |

**Spot-checks of the audit**: the census counts of items 1, 3 and 4, and 971 pairs on batch 7
against 973 (census tool); matrix 53118931838, 7 h 36 min, only its report red; Build 53144815083,
13 Varka jobs green and the linters red; master run 53172257438 green; spike runs 53111264920 at 128
and 53111282370 at 256 bits; `gcd` and `lcm` without a row; no timestamp surface; 29 slower
sections; 41 open rows, which are the 40 in batch 7's `rows/` and row 89 (batch 8 adds 879 and 911,
hence 43). All twelve hold but for one wording: the `Casts` class has a 256-bit file, of 26
December, older than the kernels.

### 8.3 Report 2: how we worked

**First outcomes.** For each merged pull request, the first Build of its branch that came to an end,
judged at its first attempt. All 272 were read, no sample. **207 passed (76%)**: 103 of 160 with
code (64%), 104 of 112 without.

| Why the other 65 did not pass | All | Code |
| :--- | ---: | ---: |
| Over the 1,000-line cap alone; mostly stacked pull requests, red until their parent lands | 22 | 19 |
| Infrastructure or a flaky Spark test | 21 | 18 |
| Stopped by the lead | 6 | 6 |
| Style lint (names, patterns, warnings) | 5 | 5 |
| Master was already red | 4 | 4 |
| A wrong test | 3 | 3 |
| A gap in the code (#2601, warm-up list; closed by another pull request) | 1 | 0 |
| Stale generated files; the rules on a default's flip and on a title | 3 | 2 |

So 12 of 65 were faults in the work. This flatters us: 29 first Builds were cancelled and not
counted, and the hard failures had moved to the batches, which the table does not see.

**The combined branches** (count, GitHub runs): `690c`, `690f`, `timestamp-parts`, `686f`, the batch
of 30 December and batches 1, 2 and 4 to 8. Batch 3 went into batch 4.

| | |
| :--- | :--- |
| Option matrix runs, full and partial, in the period | 148: 93 green, 23 red, 27 cancelled, 5 running or skipped |
| Combined branches whose first full matrix passed | 1 of 12 (`690c`) |
| Of the other eleven, failing at the default options | 7: the batch of 30 December, `timestamp-parts`, batches 4 to 8 |
| Failing only under an option, or for one test's set-up | 4: `690f`, `686f`, batches 1 and 2 |
| Builds of the branches `varka-batch*` | 35: 31 stopped before their end, 1 running; the 3 that ended had no failed test and were red at the size cap, one at Scala lint too |
| Machine hours of the red and cancelled matrices | 711 in the 44 runs that could be read; of the 559 on combined branches, 224 are two runs that merges rest on, 158 failures at the defaults (the most that a Build before the matrix could have saved), 177 the rest |

**The practices of milestone 8's close**

| Practice | State | Evidence |
| :--- | :--- | :--- |
| 801, compare within a CPU class | **half kept** | the tool refuses mixed classes; the owner's rule of 25 December, pin only a before and an after, has no check: 94 of 284 benchmark runs were started again, 376 times in all (count); a wrong CPU is the usual cause (H) |
| 802, no merge without its matrix | **kept by its check, with a wide door** | since the check, 57 code merges on a green matrix, 36 on an owner's exception (count) |
| 803, 804, one table for lanes and for math | **kept by a check** | both Done; the nanosecond types came in on them |
| 805.1, age limit of three days | **kept, but it measures the wrong thing** | no pull request was open over 72 hours; work waits as branches instead (below) |
| 805.2, a row says why it is here | **kept by a check** | but "the lead's decision" passes (874, 875, 879) |
| 805.3, dates on skips; 805.4, flip a default only on a run | **kept by checks** | `varka_plan_lint.py --dated` runs in the Build; the flip rule turned #2581 red |
| 805.5, a draft post at midpoint | **kept** | both drafts existed in time |
| 805.6, the stamp carries the review | **lapsed in substance** | an empty answer satisfied it on 29 to 31 December (below) |
| 653 and 646 first | **half kept** | 646 Done on 25 December; 653 merged 2 parts, B to F wait for the end |

**What went wrong, and its cost**
- **Four wrong results on master**, three fixed (H 26 Dec 23:35, 27 Dec 00:58 and 04:48). The
  fourth, found by reading on 1 January at 18:59, holds at default settings since 8 September: two
  `try_add` sums of the same values in another order share one overflow. Its fix waits behind the
  sync, in batch 7. Row 875 holds a fault found the same way: a script's thread can read freed
  memory; no crash was seen, and its fix is not on master.
- **Master red twice through our merges**: 25 December (#2349; four pull requests red with it) and
  31 December (#2597, merged over two red lints when only one had been read).
- **Tests never run before the batch.** Agents write without Java since 29 December. Batch 4 had 7
  failing tests, batch 6 six causes, batch 7 one (`VarkaNeverSlowerQueriesSuite`, Build
  53197008284).
- **Wrong statements, corrected later: at least 15** in H. The worst: a question to the owner with
  the fact reversed (30 December, a spill called faster that is slower), and "ready" said of two
  pull requests that were not.
- **Runs that could measure nothing**: a matrix on old code (52693687471), one that failed in
  planning (52445551380), three "128-bit" runs at full width, a benchmark whose own check fails
  (53090858217), six invalid nanosecond readings.
- **Machines held by waiting**: on 1 January at 14:45, 15 of 20 machines of `vecbricks` were held by
  jobs that only waited to rerun a benchmark; at least 533 such jobs ran in the period (count). The
  fix is in batch 7.
- **Reviews that lost findings**: `/code-review` answered "nothing" while its reviewers had written
  543 findings (29 to 31 December; counted in the lead's two lists of them, kept outside the
  repository). Triage: no wrong answer, one failing query, four untested shapes.
- **Agents**: the merge loop hung 12 hours on 28 December (`git fetch` without a time limit); three
  agents hung on 1 January; the review of 689 dropped four times.
- **Merges by exception: 40.** 37 rest on a batch's or a stack's matrix. Three had no green run of
  their own: #2535 (a helper no test used), #2607 (repair of master), #2652 (report red for six
  missing lines). **Over the size cap: at least 11** (#2340, #2381, #2583, #2584, #2586, #2588,
  #2589, #2597, #2598, #2645, #2652); #2653 will be next.
- **Spark's master**: merged on 25 December, next on 1 January, still open. By then 167 commits
  waited, one of them a repair of wrong rows (SPARK-63330, 28 December).
- **A matrix that could not end green ran on** (2 January). Run 53226433338 had its first red bin,
  b045, at 04:55. It was stopped at 08:18. A failed unit in the first part of a matrix stops the
  second part, and this one had 350 bins, 256 and 94. So from 04:55 it could not end green, and 35
  of its 56 machine hours came after that (count). It also tested 1927fc46689, not the head that was
  to land. **The rule from it:** dispatch the full matrix on the head that lands, and at the first
  red bin read whether the run can still end green.

**What worked**
- **The laptop rule** of 29 December was kept: agents run no Java there, and H names no agent that
  did. The lead may compile and regenerate there, and did at least six times.
- **One matrix for many.** Five green matrices carried 37 merges. The plan to land batches 3 to 6
  one by one named 65 pull requests and 43 regeneration runs; #2652 replaced them.
- **Proofs and reading**: they found all four wrong results. The sync #2653 brings a new rule, which
  leaves a filter to Spark where a kernel would raise an error that Spark does not. A check of that
  rule against a model found two more wrong cases before the merge (H 1 Jan 18:34).
- **The never-slower gate** (row 680): its first run found 46 of 160 cases slow, and a second run
  found the planted fault. Rows 871 and 872 come from it.
- **vechrono first**: three releases in six days (0.1.0, 0.2.0, 0.3.0), and algorithms tested there
  before Varka.

**Is work growing faster than it lands?** Plans: yes. Code: it did until one large pull request
landed on 1 January. Commits written but not on master at the end of each day (count, a floor:
branches given up, and a few held ones, are left out). Four branches hold 14,506 unpublished lines
of plans for milestones 10 to 14:

| | 25 Dec | 26 | 27 | 28 | 29 | 30 | 31 | 1 Jan |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Code commits waiting | 6 | 70 | 97 | 68 | 121 | 133 | 195 | 108 |
| Plan, text and result commits waiting | 1 | 21 | 42 | 18 | 59 | 53 | 43 | 141 |

907 code commits were written and 801 landed. Of the rows, 33 were closed from 24 December to 1
January and 17 new ones filed since 23 December. **The additions of 1 January**: row 911 (466 lines)
rides in batch 8 and added no link. The six-field `make_timestamp` and the 512-bit cast go to batch
9, which was needed anyway for 689n and 689o. But these two are new kernels, so they lengthen it,
and eleven of twelve first matrices did not pass.

### 8.4 Report 3: what the owner decided, and the proposals left

**The owner's answers, 2 January 2027.**

1. **The scope of milestone 9 is not frozen.** New tasks may still join it, as before.
2. **Nothing has to pass before a full matrix.** The Build and the full matrix of a branch start
   together.
3. **Spark's master is merged at a milestone's start and at its end**, and not every week.
4. **The three-day age limit of a pull request stays** (805.1).

**The proposals left.** None is filed as a task by this section.

| # | Change | Fact behind it | Cost | The check that keeps it |
| ---: | :--- | :--- | :--- | :--- |
| 1 | **New tests run on GitHub as soon as their branch is built**: one job compiles the branch and runs the suites it touched. No batch or matrix waits for it (answer 2) | batches 4, 6 and 7 | about one machine hour a branch | the merge report lists the branches of a batch without that job |
| 2 | **A wrong answer lands alone, the same day**; one whose fix costs speed still waits, by the owner's rule | the `try_add` fix waits behind the sync, in a batch | one matrix of the changed suites | each merge report lists such fixes with their hours open, and red after 24 |
| 3 | **The review stamp reads the reviewers, not only the answer** | 543 lost findings | more to triage, most of it small | the stamp refuses an empty record when a reviewer wrote findings, or a head that moved |
| 4 | **Give the rule of 25 December a check**: pin the CPU only for a before and an after, and for G7 | 376 repeats; 533 jobs that only waited, which on 1 January held 15 of the 20 machines of `vecbricks` | readings on mixed CPUs, compared within a class | the workflow takes a pin only with a stated reason |
| 5 | **The matrix tests the head that lands, and its first red bin is read at once** | 35 machine hours of run 53226433338 | a look at the first red bin | the matrix watcher prints the tested head beside the branch's head, and at a red bin of the first part that the run cannot end green |

### 8.5 What could not be counted

Six red or cancelled matrices gave no times. The waiting jobs on `vecbricks` before 29 December are
missing. Lost agents and corrections are known from H alone. Of 352 local `varka-*` branches not on
master, 129 were touched since 23 December; they were not read one by one.
