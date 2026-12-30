# The hour of a timestamp depends on where you ask

*First draft of row 869's post, 30 December 2026. Not published. It waits for the kernels it speaks
of to be merged. Every number is measured, and
every `CHECK(owner)` in a comment is a sentence for the owner to confirm or strike.*

`hour(ts)` looks like the cheapest question in SQL. On two million cached timestamps, with the
session in Los Angeles, Spark takes 62.1 nanoseconds a row to answer it. Varka, my fork of Spark
that compiles SQL expressions into vector code, takes 5.6.
<!-- 62.1 and 5.6: sql/core/benchmarks/VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-intel-r-xeon-r-6975p-c-results.txt, section "TIMESTAMP hour(ts), America/Los_Angeles, a year in no order, no nulls", Per Row(ns). -->

`dayofweek(ts)`, the day of the week, gains more. Spark takes 91.5 nanoseconds a row, and Varka 5.4.
That is about 17 times faster.
<!-- 91.5 and 5.4: sql/core/benchmarks/VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-intel-r-xeon-r-6975p-c-results.txt, section "TIMESTAMP dayofweek(ts), America/Los_Angeles, a year in no order, no nulls", Per Row(ns). -->

Working out an hour is only a division. But a `TIMESTAMP` does not hold an hour. It holds the
number of microseconds since 1970 in UTC, and the hour, like the day, depends on your time zone and
on the date.

> **In short**
>
> The offset from UTC changes twice a year in Los Angeles. Spark looks it up for every row. Varka
> looks up the changes once for a batch of rows. Each row then pays one comparison for each change,
> and one addition. That works for a year of data. For ten years in no order it does not help yet.

## One question for every row

To get the hour, Spark takes each value to `java.time`, Java's date library, and asks which offset
applied at that instant. In Los Angeles the answer is minus eight hours in winter and minus seven
in summer. Then it can read the hour.

The 62.1 is the time of the whole query, not of that question alone. With the session in UTC,
where the offset is always zero, the same query takes 48.1.
<!-- 48.1: the same file, section "TIMESTAMP hour(ts), UTC, a year in no order, no nulls", Per Row(ns). -->
But the question is what kept the function out of vector code. A vector instruction does the same
arithmetic on several values at once, eight timestamps on the machines used here. It cannot stop
at one of the eight and call a library.
<!-- Eight: MaxVectorSize=64 in both provenance files beside the results, so 8 lanes of 64 bits. -->
<!-- Kept out: VarkaTypes declined TIMESTAMP because "its arithmetic is in the session time zone", sql/varka/plans/m9/VARKA-657.md 2.7. -->

## Ask once for the batch

Spark hands Varka the rows in batches, here of 10,000. A year of data holds at most a few changes
of offset, however many rows there are.
<!-- 10,000: 2000000 rows over the "200 batches" that the header lines of both results files print. -->

![A year of Los Angeles with its two clock changes, and three rows that each find their offset by two questions](figures/svg/fig97-one-year-of-offsets.svg)

*Figure 1. The rows of a batch come in no order. Each needs only two answers: is it after the first
change, and is it after the second?*

So before the batch runs, Varka finds its smallest and largest timestamp. It looks up the changes
between them, and passes them to the kernel, the compiled loop that does the work. For each row the
kernel starts with the first offset. For each change it compares: at or after this instant? If so,
it takes the new offset. At the end it adds the offset it holds. No row waits for a lookup.
<!-- The BLEND step, the default: VarkaZoneLowering.emitToLocal. -->

The same step serves `minute`, `second`, `dayofweek` and `CAST(ts AS DATE)`. The cast goes from 70.5 nanoseconds a row to 5.5, on another machine. `year(ts)`, which needs the
calendar as well, goes from 62.1 to 5.2 on a machine of that kind.
<!-- 70.5 and 5.5: sql/core/benchmarks/VarkaTimestampCastsBaselineBenchmark-jdk25-runner-epyc9v45-results.txt, section "TIMESTAMP CAST(ts AS DATE), America/Los_Angeles, a year in no order, no nulls", Per Row(ns). -->

<!-- 62.1 and 5.2: sql/core/benchmarks/VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc9v45-results.txt, section "TIMESTAMP year(ts), America/Los_Angeles, a year in no order, no nulls", Per Row(ns); pull request 2597, run 52817844199. -->

![Time per row, Spark against Varka, for one year and for ten](figures/svg/fig99-time-per-row.svg)

*Figure 2. Nanoseconds a row for the whole query; shorter is better. An empty bar means that no
kernel ran. The cast ran on another machine, so compare the bars within a group, not between groups.*

## The way back is harder

Every instant has exactly one local time. The other direction is not so kind. On 10 March 2024 the
clocks in Los Angeles went from 02:00 straight to 03:00, so 02:30 never happened. On 3 November
they went back from 02:00 to 01:00, so 01:30 happened twice.

A query can still ask for those times. Spark has three rules for them, and which one applies
depends on the function:

- **A cast from a timestamp without a zone** (`TIMESTAMP_NTZ`) uses the offset from before the
  change. The skipped 02:30 becomes 03:30, and the repeated 01:30 is the first of the two.
- **Adding days** keeps the offset the value already had, if it can. One day before 01:30 winter
  time on 4 November is the *second* 01:30 of 3 November.
- **A cast from a date** wants the start of the day. In some zones the clocks have changed at
  midnight, so that a day began at 01:00. Then the answer is the first moment after the gap.
<!-- The three rules and the functions that call them: sql/varka/plans/m9/VARKA-657.md 2.4. The dates and the first rule's answers: asserted by fig98-skipped-and-repeated-hours.py. -->

![The skipped hour, the repeated hour, and what each rule answers](figures/svg/fig98-skipped-and-repeated-hours.svg)

*Figure 3. One local time, three rules. The first two agree about a skipped hour and can differ
about a repeated one.*

Using the wrong rule gives an answer that is wrong, usually by an hour, for a few rows a year, with
no error. All three rules fit the same idea: a few comparisons for each change, on local time
instead of UTC.

Both casts and adding days run in kernels on the main branch, and `date_trunc` is about to. In
nanoseconds a row, over one year in no order:

| | Spark | Varka | |
|---|---:|---:|---:|
| `CAST(ntz AS TIMESTAMP)` | 112.5 | 5.8 | 19X |
| `CAST(d AS TIMESTAMP)` | 125.9 | 5.6 | 22X |
| `ts + INTERVAL '1' DAY` | 243.7 | 10.7 | 23X |
| `date_trunc('DAY', ts)` | 55.9 | 5.6 | 10X |

These ran on three different machines, so compare Spark with Varka in a row, not one row with
another.
<!-- Measured on pull request 2597, run 52798543459. Casts: VarkaTimestampCastsBaselineBenchmark-jdk25-runner-epyc9v74avx512-results.txt. Adding a day: VarkaTimestampArithmeticBaselineBenchmark-jdk25-runner-intel-r-xeon-r-platinum-8370c-cpu-2-80ghz-results.txt. date_trunc: VarkaTimestampZoneFunctionsBaselineBenchmark-jdk25-runner-epyc9v45-results.txt. Sections "America/Los_Angeles, a year in no order, no nulls", Per Row(ns). -->

## How I know it is right

Time zones are data, and the data is odd. Samoa skipped a whole day in 2011. Casablanca can change
its clocks five times in 365 days. A test on Los Angeles says little about either.
<!-- Samoa (Pacific/Apia, 30 December 2011) and Casablanca: sql/varka/plans/m9/VARKA-657.md 2.5; five: sql/varka/spikes/zone-offset/results/facts.txt, "most changes in any 365 days". -->

So a test in CI, the checks that run on every change to the code, goes through every zone that
Java knows. On my laptop that was 604 names, with 349 different sets of rules.
<!-- 604 and 349: sql/varka/spikes/zone-offset/results/facts.txt, time-zone data 2026f. The test pins no count and prints its own. -->
Around every change before 2100 it runs the real kernels on every second for two hours on each
side, and compares each row with `java.time`. For the changes from 2100 to the year 9999 it checks
the instants beside them.
<!-- VarkaZoneSweepSuite, merged as dbb32892ea5. -->

A test that never fails proves little, so this one also has to fail on purpose. It runs again with
an answer that is one microsecond off, over four zones, and every comparison with `java.time` must
notice.
<!-- The test "a conversion with an answer a microsecond off fails each check against java.time". -->

Solvers, programs that search for a counterexample to a formula, check a smaller point: that adding
or subtracting an offset cannot overflow a 64-bit number where the code relies on it.
<!-- sql/varka/proofs/zone_fold.smt2 (a zone with one offset) and the ToInstant rules of range_analysis.smt2. No proof of equality with java.time is claimed. -->

This covers one direction only, from UTC to local time. The three rules for the way back are
compared with `java.time` around the changes of eleven chosen zones. The run over every zone is
still to be written for them.
<!-- VarkaLocalLineSuite, merged as 0433692b5ef: eleven zones and two fixed offsets, fifteen years. -->

## Where it does not help yet

Take ten years of timestamps in no order. Any 10,000 of them include some from the first year and
some from the last, so every batch holds all ten years and spans twenty changes. A kernel follows at
most eight. Varka does not guess. It gives the batch back to Spark's own code.

Sorted data does not have this problem. If the ten years are stored in time order, a batch of this
size meets at most one change.
<!-- facts.txt, "2016 to 2025, in time order, batches of 10000 rows: 20 of 1000 span a change, at most 1 changes". Not timed: no benchmark section has ten years in time order. -->
<!-- Twenty: facts.txt, "America/Los_Angeles 2016 to 2025, in no order, batches of 10000 rows ... at most 20 changes"; the benchmark's ten years, 2020 to 2029, also hold 20 by zoneinfo. Two: ZoneForm.STEPS_2, the default of VarkaEmitOptions. -->

The benchmark says 1.2X there: 52.3 nanoseconds a row against 62.4 for `hour(ts)`. I do not count
that as a gain, because the kernel ran on none of the 200 batches.
<!-- 52.3, 62.4 and 1.2X: the Xeon file, section "TIMESTAMP hour(ts), America/Los_Angeles, ten years in no order, no nulls"; its header line says "ran 0 kernel batches and handed 200 to another path". CHECK(owner): "I do not count that as a gain". -->

What is being built for the rest is a table. It cuts time into slices of about six days, so short
that no slice holds two changes, and each row looks up its slice.
<!-- Rows 685 and 686: VARKA-686.md 2, buckets of 2^39 microseconds, 6.4 days; the closest two changes of one zone are 601200 s apart, facts.txt. Row 685, a kernel for up to eight changes, merged on 30 December 2026 (#2581); row 686, the table, has not. -->

The table is not on the main branch yet, but it runs. With it, `CAST(ts AS DATE)` over the same ten
years takes 6.9 nanoseconds a row, against 74.6 for Spark. One year on that machine takes 6.4, so the
other nine cost almost nothing. The way back has no table yet.
<!-- 6.9, 74.6 and 6.4: sql/varka/plans/m9/results/VARKA-686-table-casts-6975p-c-results.txt, sections "TIMESTAMP CAST(ts AS DATE), America/Los_Angeles, ten years in no order, no nulls" and "... a year in no order, no nulls", Per Row(ns); pull request 2598, run 52798605492; its header line for ten years says the kernel is timed. The way back: row 693. -->

## How this was measured

Each number is one run on a GitHub-hosted machine, on one core with JDK 25. `hour(ts)` and
`dayofweek(ts)` ran on an Intel Xeon 6975P-C, as did the table. The cast to a date, `year(ts)` and `date_trunc`
ran on an AMD EPYC 9V45, the two casts to `TIMESTAMP` on an EPYC 9V74, and adding a day on an older
Intel Xeon 8370C. All have 512-bit vectors. "Spark" is Spark's own row-by-row code in the same build, with Varka switched off, not a
stock release. The data is two million rows in Spark's cache, so reading files is not part of it.
<!-- The provenance files beside the two results files: runs 52692386130 and 52692381268, commit dbb32892ea5. One core: local[1] in VarkaTimestampBaselineBase. -->

Not every server has vectors of that length. Those of an AMD EPYC 7763 hold four timestamps and not
eight. There `hour(ts)` goes from 88.6 nanoseconds a row to 12.0, and `dayofweek(ts)` from 116.6 to
10.5.
<!-- 88.6, 12.0, 116.6 and 10.5: sql/core/benchmarks/VarkaTimestampFieldsBaselineBenchmark-jdk25-runner-epyc7763-results.txt, sections "TIMESTAMP hour(ts), America/Los_Angeles, a year in no order, no nulls" and "TIMESTAMP dayofweek(ts), America/Los_Angeles, a year in no order, no nulls", Per Row(ns); run 52710577989, commit efd88fc39ad. -->
