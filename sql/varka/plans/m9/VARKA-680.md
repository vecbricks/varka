# VARKA-680: Never slower than Spark, a gate at each width

*Written on 29 December 2026 on master `7851da5fbac`. No JVM was run for this plan: every time in
section 2 is an estimate, marked as one, and the first dispatched run replaces it.*

## 1. Where this came from

Row 680 (`rows/680.md`), goal G7 and items 10 and 11 of `PLAN.md` 1.2, from the catalogue's item
120. That a fused shape is not slower than Spark's row path is a rule reviewers keep by hand. The
case that started the row, `(d < d2) AND (l < l2)` at 0.8X at 128 bits, was found because it
happened to be another benchmark's control.

**The coverage table alone would not have found that case.** `coverage.json` has no row that joins
an `int` and a `long` comparison of two columns; the nearest are `b AND d < d2` and
`b AND l < l2`. The benchmark therefore also times a short list of its own compositions (3.2),
and that condition is the first of them.

## 2. What a full pass costs

**The rows.** The table holds 1123 rows, 733 projections and 390 predicates, no two alike. The
time zone stack adds 14. Each is timed at two widths.

**One row.** The house protocol (`.timed()`: two arms, each 2 s of warm-up and at least 2 s of
runs) takes 8 to 9 s a row, about 3 hours a width. This gate asks a coarser question, on which
side of 1.0X a row is, so it spends less on every row and more on the doubtful ones: about 1 s of
warm-up and 1 s of timed runs an arm, near 4.5 s a row with planning (estimate).

| step | a width | both widths |
|---|---:|---:|
| screen all rows, one JVM | 85 min | 170 min |
| screen, over 8 shards | 11 min | 21 min |
| start, cached tables, repeats of doubtful rows, a shard | | 15 to 20 min |
| **one shard, whole** | | **about 40 min** |

**The slots.** vecbricks has 20 slots. The fuzz run (02:00 UTC) and the tier split (03:00, four
jobs at once) are daily; the sweeps take Saturday and the two matrices Sunday. GitHub starts them
hours late, so an hour that is free on paper is not. Default: weekdays only, at most 8 of this
workflow's jobs at once, which leaves 12 slots.

**The machine is the real limit.** The row asks for the EPYC 7763, and a job cannot choose its CPU.
In eight of the nightly runs' logs of December, 9 of 45 x86 jobs drew one: one in five. A shard
that must run on a 7763 needs five draws on average. A draw that misses costs about a minute if
the CPU is read before anything is downloaded. With 8 waves, a shard is read on 83% of nights
(1 - 0.8^8), so on most nights some shard is not read, and the design must not call that a pass.
