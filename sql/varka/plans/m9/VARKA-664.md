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
* **Overflow**: `plusMonths` and `instantToMicros` raise far outside the calendar.
* **Null**: `nullIntolerant`; a null width or origin makes every row null.
* **ANSI**: `TimeBucket` has no ANSI flag, so both modes answer alike.

### 2.2 Vechrono

`vecbricks/vechrono` at `a683ded` has no month arithmetic, month floor or `plusMonths` kernel
(searched every ref): it holds instants, local date-times and zones. Nothing is taken.

### 2.3 The nodes, and what the day-time bucket shares

No new IR node is needed for the answer. `Year` and `Month` over the guarded date of the count
(`ntzDay`, as `ntz + ym` uses), a bounded int division for `floorDiv(d, n)`, and two `AddMonths`
over the origin's day. The step back is the sign of `ts - c` on the long lane narrowed to the int
lane, so no long-lane mask is built. Shared with the day-time bucket: the folding of the origin
(`foldedQuantity`) and the day's floor division. Its remainder forms and guard are not used.

### 2.4 Checked, and what stops the row

A draft of the lowering, run on this laptop against classes built from the same master commit in
another worktree (not an sbt build of this branch):

* The scalar model and the emitted kernels answer as `timeBucketYMInterval` over 9 widths and
  7 origins (month ends, a leap day, both ends of the date guard), and decline a batch past a
  guard. The bucket and month suites passed, **only with `maxChainDepth` set to 64**.
* At the default the compiler declines: "exceeds the emitter's fused budget". The kernel holds
  int and long lanes, whose cap is `MAX_CHAIN_DEPTH` = 16. The draft needs 23 at one month and 28
  at any wider width (`ntz + INTERVAL '1' MONTH` needs 12).
* No reshaping with today's nodes reaches 16 for a general width. The date of the count is 8
  levels, `Year` and the month index 4 more, the division 4, `AddMonths` 1 and the recombination
  3: 20 before the step back.

So the row as filed (every width, every origin) cannot fuse at the default cap with today's IR.

## 3. The design

Waits on the decision of section 7. In every option the lowering belongs to the calendar family
(`VarkaChronoCompiler`, as `timestampadd`'s month units do) and the time family's arm keeps the
day-time widths. A batch goes to the row engine where a date is outside `ntzDay`'s range or a
bucket starts more than about 2048 years from the origin (`AddMonths`' guard); an origin outside
the calendar range declines at plan time.

## 4. Files

The draft touches `VarkaChronoCompiler`, `VarkaTimeCompiler`, `VarkaFamily`,
`VarkaTimestampNtzMonthSuite`, `VarkaTimestampNtzBucketSuite`, `VarkaCoverageSuite`,
`VarkaAnsiForm`, `VarkaCatalystGrammar`, `m9/census_curated.txt` and `docs/sql-varka.md`.

## 5. Tests, and what each is for

In the draft, in `VarkaTimestampNtzMonthSuite` (its own JVM, for the two lane widths): the scalar
composition against Spark, the emitted kernels against Spark with each declining value beside two
served ones, and the compile-time declines.

## 6. The measurement

None yet. No benchmark times a year-month bucket.

## 7. Risks and the open decision

1. **A. Raise the cap for this shape.** The draft as it is. The cap's readings are of single-lane
   chains, so a mixed-lane calendar chain of depth 28 needs a benchmark before the default moves.
2. **B. A new IR node** for the month index or the month bucket, one level high. It needs an
   emitter lowering and waits for the node files of VARKA-807 to merge.
3. **C. Fuse only the calendar-aligned cases** with `TruncDate`: widths of 1, 3 and 12 months from
   an origin whose date starts such a period, as `TruncDate(date(ts - time of origin))`. About 12
   levels, so under the cap, and no month guard. Every other width and origin stays declined,
   with this record as the reason.
4. **D. Leave the form declined**, with section 2.4 as the record.

Recommendation: C now if the default origin's month, quarter and year are what users need, since
it costs no policy change; A if the row must hold for every origin.

## 8. Sequencing

The decision, then the lowering with its tests, then the generated files and the benchmark.

## 9. Outcome

Not built: stopped at the decision of section 7.
