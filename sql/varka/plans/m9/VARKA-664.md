# VARKA-664: a year-month `time_bucket` over `TIMESTAMP_NTZ`

## 1. Where this came from

Row 664 of milestone 9, item 117 of `m10/SCOPE.md`. Row 339 fused `time_bucket` by a day-time
width and declines a year-month width by name. **Done when** `time_bucket(INTERVAL 'n' MONTH,
ntz[, origin])` fuses with Spark's answer at every origin, proven over the sweep row 339 builds,
or the record says why it stays declined. The `TIMESTAMP_LTZ` half waits for row 657 and is not
here.

## 2. The admission check, done

### 2.1 What Spark computes

`TimeBucket.nullSafeEval` (`datetimeExpressions.scala`) calls
`DateTimeUtils.timeBucketYMInterval(months, ts, origin, zone)`; the zone is UTC for NTZ.

    d = (year(ts) * 12 + month(ts)) - (year(origin) * 12 + month(origin))
    k = floorDiv(d, n)
    c = origin.plusMonths(multiplyExact(k, n))
    if c > ts: k -= 1, c = origin.plusMonths(k * n)

* **Origin**: the third argument, foldable, default 1970-01-01 00:00:00.
* **Width**: foldable; `checkInputDataTypes` rejects `n <= 0`. A `ts` before the origin gives a
  negative `d`, which `floorDiv` rounds down.
* **Month ends**: `plusMonths` clamps the origin's day to the month's length and keeps its time of
  day. The clamp is from the origin each time, so it does not accumulate.
* **Overflow**: `plusMonths` and `instantToMicros` raise far outside the calendar; inside the two
  guards of 3 neither can.
* **Null**: `nullIntolerant`; a null width or origin makes every row null.
* **ANSI**: `TimeBucket` has no ANSI flag, so both modes answer alike.

### 2.2 Vechrono

`vecbricks/vechrono` at `a683ded`, and its `main` at `354a60b` on 28 December, has no month
arithmetic, month floor or `plusMonths` kernel. Its `CalendarFields` does have the year and month
of a day, as `VarkaChrono`'s formulas over long lanes; the lowering here asks the same of Varka's
own int-lane `Year` and `Month` nodes. Nothing is taken.

### 2.3 The chain depth, which decides what fuses

A kernel holding int and long lanes is capped at `MAX_CHAIN_DEPTH` = 16 levels. Found by
compiling at rising `maxChainDepth`, on a laptop (see 9 for the build used):

| form | one month | wider |
|---|---|---|
| candidate, step back, second `AddMonths` in sequence | 23 | 28 |
| both candidates side by side, chosen on the int lane | 15 or 16 | 18 or 19 |

The second form is the one built. The higher figure of each pair is for an origin with a time of
day. So a width of one month fuses at the default cap, and a wider width, whose division of the
month difference adds three levels, does not. An origin with a time of day stands at exactly 16.

So an expression around the bucket mostly declines too: `year(...)` and `CAST(... AS DATE)` of the
bucket do at the default cap, and with a time of day in the origin also a `CASE` arm, `ntz` minus
the bucket, and the bucket of `ntz + INTERVAL '1' HOUR`. The answers stay the row engine's.

This corrects the plan's first commit, which said that no reshaping with today's nodes reaches 16:
it had measured the sequential form only.

## 3. The design

### 3.1 The lowering

No new IR node. In the calendar family (`VarkaChronoCompiler`, as `timestampadd`'s month units;
the time family's arm keeps the day-time widths):

* `Year` and `Month` of the guarded date of the count (`ntzDay`, as `ntz + ym` uses) give `d`; a
  wider width divides by `n` after a bias that makes the dividend non-negative.
* Two `AddMonths` over the origin's day: `k * n` and `k * n - n`.
* The step back: `c > ts` holds exactly where the candidate's date is past the date of `ts` less
  the origin's time of day, so an int-lane compare and `IfElse` choose, with no long-lane mask.
* The chosen date times a day, plus the origin's time of day.

Shared with the day-time bucket: the folding of the origin (`foldedQuantity`) and the day's floor
division. Its remainder forms and range guard are not used.

A batch goes to the row engine where a date is outside `ntzDay`'s range or a bucket starts more
than `MONTH_ARITH_*` months (about 2048 years) from the origin. An origin whose date is outside
the calendar lowering's range, and a width past the month range, decline at compile time.

The first shift sits in a condition. An arm around the whole bucket qualifies its month guard
because a guard in an `IfElse` condition inherits the arms around it (VARKA-609, on master since
27 December); without that a row Spark skips under `CASE` or `coalesce` would decline its batch.
`VarkaAnsiForm` expects both positions served.

The second shift, `k * n - n`, is under the step back's arm, so its guard is checked where the arm
is taken. With `guardUnderArm` off it is checked on every row, and a batch holding a value of the
lowest admitted bucket declines.

At a two-lane host whose long-to-double conversions fall back, an origin with a time of day
declines with `TWO_LANE_TIME_BUCKET_REASON`: it divides by a day twice on the long lane, the form
row 790 measured at 0.60x of the row path for the day-time bucket. The month form itself was not
timed there.

### 3.2 What is deliberately unchanged

`TIMESTAMP_LTZ` (row 657 first); the day-time widths; `AddMonths` and its guard; the chain cap.

## 4. Files

`VarkaChronoCompiler`, `VarkaTimeCompiler`, `VarkaFamily`, `VarkaKernelPlan`, the two NTZ bucket
and month suites,
`VarkaCoverageSuite`, `VarkaAnsiForm`, `VarkaCatalystGrammar`, `census_curated.txt`, and the
generated `coverage.json`, `emitted_bytes.json`, `census.tsv`, `docs/sql-varka.md` and
`VARKA-612-refused.txt`.

## 5. Tests, and what each is for

In `VarkaTimestampNtzMonthSuite` (its own JVM, for the two lane widths): the scalar composition
against Spark over widths and origins on month ends, a leap day and both ends of the date guard;
the emitted kernels against Spark, each declining value beside two served ones; which widths the
default cap takes; the compile-time declines and the two-lane refusal. Widths past one month are
emitted under a raised cap, so the lowering is proven for every width. Under `-Dvarka.sweep=true`
the bucket tests take every 101st day in scalar form and every 1009th emitted, not every day: they
run 63 width and origin pairs.

## 6. The measurement

*1 January 2027.* `VarkaChainDepthBenchmark` times the month buckets of a `TIMESTAMP_NTZ` in its
section "chain depth past the cap: INT and BIGINT lanes, month buckets": the bucket of one month,
its day number, and the bucket of a quarter of `x + INTERVAL '1' MONTH`, brought to 16, 24 and 32
levels. Nanoseconds a row, the kernel against Spark's row path, no nulls, 30 December 2026:

| CPU, bits | 16 levels | 24 levels | 32 levels |
| :--- | ---: | ---: | ---: |
| EPYC 7763, 256 | 15.1 / 136.4 | 17.0 / 111.6 | 33.5 / 263.6 |
| EPYC 7763, 128 | 109.5 / 136.7 | 122.0 / 111.4 | 196.2 / 262.5 |
| Xeon 6975P-C, 128 | 57.2 / 97.9 | 49.1 / 81.5 | 108.1 / 179.7 |

The files are `sql/catalyst/benchmarks/VarkaChainDepthBenchmark-jdk25-runner-`, then
`epyc7763-results.txt`, `epyc7763-128bit-results.txt` (run 52710463787) and
`intel-r-xeon-r-6975p-c-128bit-results.txt` (run 52703699266). `VARKA-671.md` 9 has the readings at
256 and 512 bits on the other CPUs. No rung is the bucket of a quarter alone, 18 levels high, and no
batch holds a null.

### 6.1 Predictions, registered before the run

`VARKA-671.md` 6.2 has them, six for both sections. Prediction 5 expected every rung at 128 bits
between 1 and 3 times faster than the row path. For the month buckets it holds on the Xeon 6975P-C
and is missed on the EPYC 7763 at 24 levels, 0.91.

## 7. A width over one month, and why it declines at 128 bits

Settled on 30 December 2026 for 256 bits and wider: the cap of a tree of the int and the long lane
is 32 there (`VARKA-671.md` 9, part f), and every width fuses. This was the first of the three ways
that this section named on 26 December, the others being an IR node for the month index and
`TruncDate` for widths of 3 and 12 months.

At 128 bits the cap is 16, and a width over one month, 18 or 19 levels high, stays on Spark's row
path. The cap is one number for every tree of both lanes, so its evidence is of such trees and not
of this bucket:

- **The rule** of `VARKA-671.md` 6.2, fixed before the runs: a width of vector takes a cap of 32
  where the kernel is faster than the row path at 24 and at 32 levels in both sections. A ratio
  under 1.3 is run again first, and one under 1.5 needs a reading with nulls as well.
- **On the EPYC 7763** the month buckets read 1.25, 0.91 and 1.34 at 16, 24 and 32 levels, and the
  months between two timestamps, in the same file, 1.07, 1.05 and 1.24. So the month buckets lose
  at 24 levels, and no reading at 24 or 32 levels reaches the 1.5 that would do without nulls.
- **On the Xeon 6975P-C** at 128 bits the month buckets read 1.7 at each of the three. By that CPU
  alone the width would pass. It turns a long into a double in one instruction, which the EPYC 7763
  lacks, so a long divided by a day runs through Java's fallback on the EPYC alone. A mask of two
  longs falls back on both. The cap reads the width and not the CPU.
- The owner kept 16 at 128 bits on 30 December 2026.

**What this does not show.**

- *That a bucket of a quarter is slower than Spark.* It was not timed alone. The reading that lost
  is the day number of a bucket of one month, which divides a long by a day twice; a wider bucket
  from a midnight origin does so once. The one rung that holds a wider width, 32 levels, reads 1.34.
  And the rungs at 16 and 32 levels hold one and two sums that only fill them up, each with a mask
  of two longs, so the bucket alone may be faster than they say.
- *The spread.* Each figure is one run. Five of the six on the EPYC 7763 are under 1.3 and are
  owed the second run that the rule asks for, and none was taken with nulls.
- *Arm.* A Neoverse has 128 bits, so its cap is 16 too, by the width alone. No Arm CPU was measured,
  and neither fallback is one there.

**The other two ways are open at 128 bits.** `TruncDate` for a width of 3 or 12 months from an
origin that starts such a period works from the date alone and needs neither `AddMonths` nor the
step back. Its depth and its speed are not measured. An IR node for the month index keeps both
`AddMonths`, and the bucket of one month, which has them and fits the cap, is the nearest reading of
it.

An origin with a time of day declines at two lanes whatever the width, by
`TWO_LANE_TIME_BUCKET_REASON`, on a host whose long-to-double conversions fall back (3.1). That
rests on the day-time bucket's figure: every rung here starts at midnight, so the month form there
is still unmeasured.

## 8. Sequencing

One change.

## 9. Outcome

Built on `varka-664-ym-bucket` for a width of one month, at every origin the calendar range
holds; wider widths stay declined for the reason in 7. Run on a laptop by `javac` and `scalac`
against the classes of the `varka-609-if-guard` worktree at `281025dc207`, with `Analysis` and
`VarkaBodyEmitter`, the two main files that branch changes, recompiled from this one: the NTZ
bucket and month suites, `VarkaCoverageSuite` and `VarkaEmittedBytesSuite` passed, as did the
coverage row's ANSI form in `VarkaCoverageHarnessSuite` and the month suite with
`guardUnderArm=false` and with `cse=false`. No sbt build, no other `sql/core` test, no option
matrix. On 28 December master was merged in; the node records had moved to their family files
(VARKA-807), and the lowering names them there. On that merge the catalyst
codegen main sources, its Varka Java tests and `VarkaCoverageSuite` compile with `javac` and
`scalac`; `sql/core` was not compiled and no test was run on it, so CI verifies it.

*29 December 2026.* Merged as #2523, with a green Build and full option matrix 52323634528 of the
fork, so `sql/core` has compiled and its tests have run. The `TIMESTAMP_LTZ` half still waits for
row 657.

*30 December 2026.* The first way of section 7 was taken: `VARKA-671.md`, section 9, part f raises the
cap of such a tree to 32 where the long vector has 256 bits or more, so every width fuses there. At
128 bits a width over one month still declines.

*1 January 2027.* The reason for the decline at 128 bits is in section 7 with its readings. The
`TIMESTAMP_LTZ` half is part j of row 668, built on `varka-668j-year-month-bucket` (`VARKA-668.md`
9). Two things are left. One is the sweep: `VarkaTimestampNtzMonthSuite` takes its finer sample of
the buckets under `-Dvarka.sweep=true` alone, in the weekly workflow `varka-sweeps.yml`, whose last
run on master, 51921295888 of 26 December, is older than the bucket. The other is part j on master.
The row is **Done** when the next sweep is green with that suite in it and part j is merged.

Not asked by the row's done-when, and owed to a run of `benchmark.yml` on an EPYC 7763 with
`-XX:MaxVectorSize=16`, for whoever takes up 128 bits again: the bucket of a quarter alone, with
and without nulls, and a bucket from an origin with a time of day, to keep or lift 3.1's refusal.
