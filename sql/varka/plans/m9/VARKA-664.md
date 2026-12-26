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

`vecbricks/vechrono` at `a683ded` has no month arithmetic, month floor or `plusMonths` kernel on
any ref: its README lists `plusMonths` among what it does not have. Nothing is taken.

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

The first shift sits in a condition. An arm around the whole bucket qualifies its month guard only
with VARKA-609's change, which makes a guard in an `IfElse` condition inherit the arms around it;
without it a row Spark skips under `CASE` or `coalesce` declines its batch. **This row therefore
merges after #2397**, whose branch is merged into this one, and `VarkaAnsiForm` expects both
positions served.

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

Owed. No benchmark section times a month bucket: add `time_bucket(INTERVAL '1' MONTH, ...)` to
`VarkaTimestampNtzArithmeticBaselineBenchmark` and run it from `benchmark.yml`.

### 6.1 Predictions, registered before the run

None registered: nothing was measured.

## 7. Risks and the open decision

A width past one month (quarter and year among them) stays declined, by the fused budget, because
it stands 18 or 19 levels high against a cap of 16. Three ways on, not chosen here: raise the cap
for this shape, which needs a reading of mixed-lane chains; an IR node for the month index, one
level high; or `TruncDate` for widths of 3 and 12 months from an origin whose date starts such a
period, whose depth was not measured.

Unmeasured: the two-lane refusal of 3.1 rests on the day-time bucket's figure. The benchmark of 6
should also run with `-XX:MaxVectorSize=16`, to keep or lift it.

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
matrix. `width_audit.json` is owed on its host: it has no entry for
the new coverage row at 128, 256 or 512 bits, so the docs check fails until it is regenerated.
Its two day-time `time_bucket` rows also quote the two-lane reason as it read before 3.1.
