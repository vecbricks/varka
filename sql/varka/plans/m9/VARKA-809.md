# VARKA-809: date_add and date_sub raise Spark's DATETIME_OVERFLOW where the day leaves INT

*Written and built on 24 December 2026 inside the sync with apache/spark of that day (row 808),
which brings the behaviour it answers. It follows `../m8/VARKA-711.md`, the same change for
`datediff`.*

## 1. Where this came from

SPARK-59859 (`958ae043f2b`) makes `DateAdd` and `DateSub` raise `DATETIME_OVERFLOW` where the day
leaves INT, with ANSI on or off. They wrapped before, and Varka's kernels wrap. SPARK-62950 gives
those two and the other datetime and interval arithmetic a `nullOnError` flag, which the analyzer
sets for `try_add`, `try_subtract`, `try_multiply` and `try_divide`. Until then such a call was a
`TryEval`, which Varka does not compile; now it is the ordinary node, which Varka does.

## 2. The admission check

- `VarkaChronoCompiler` builds `AddDays` and `SubDays`, a plain int add and subtraction, for every
  shift.
- A calendar field over a column shift is guarded on its result alone (`Refusal.DAY_PRODUCER`).
  The guard passes a day that wrapped back: `year(date_add(d, i))` over day 2147483647 and `i`
  2147483647 is day -2, in 1969. That was Spark's answer; Spark now raises.
- `IntArith` under `Kind.DAY` is unknown to `VarkaRangeAnalysis`, so a calendar field over a checked
  sum would decline. The plain node therefore stays under a calendar field.
- `VarkaConjunctOrder` lists both functions as error-free.
- No kernel node holds the NULL that `try_add(d, i)` gives where the day overflows; a kernel could
  only decline the batch. 24 queries over `try_add` and `try_subtract` ran with the refusal of
  section 3 taken out and none differed from Spark's, since `compileValidity` takes a null test
  over a bare column, a predicate or a decimal only. The other `try_` forms were not run so.

## 3. The design

`shiftedDay` in `VarkaChronoCompiler` chooses among three forms:

| offset | consumer | form |
| :--- | :--- | :--- |
| literal | any | the plain node, where the range analysis keeps the day inside INT; the date column gets the column bound as a guard |
| column | a calendar field | the plain node, where the date is within 2^30 days of the epoch, with the column bound as a guard; the field's own guard then refuses every wrapped day |
| any other | any | `IntArith` in `FAIL` mode, whose sign test declines the batch |

A declined batch goes to the row engine, which raises. Datetime and interval arithmetic with
`nullOnError` set, and an add or a subtraction of two intervals in the TRY mode, decline at compile
time, so they stay where they were before the sync. Both functions
come off the error-free list. No IR node, emitter method or option is added.

`day_count_wraps` ends as a departure from the SQL standard: 22008 past the range is the standard's
own answer (`DELTAS.md` 1.5).

### 3.1 What is deliberately unchanged

- Fusing the `try_` forms, which were not fused before the sync. Serving a batch that overflows
  needs a node whose validity carries the overflow; `IntArith` in `NULL` mode has it for the
  shifts, and a row can take it when a workload asks.
- A byte or short offset is checked as an int one is, although the column bound would prove it
  exact. Teaching `dayShift` the narrow columns' ranges would remove that check.

## 4. The cost, predicted before a run

1. `date_add(d, 3)` and `date_sub(d, 5)` read 3 to 7% slower than on the merge base, the cost
   `VARKA-711.md` predicted for the same guard.
2. `date_add(d, i)` reads up to 25% slower: its one add gains the sign test's three operations and a
   mask.
3. `year(date_add(d, i))` moves by under 3%: a guard on one more column beside a calendar
   decomposition.

The run is `VarkaThroughputBenchmark` on an EPYC 7763 at both widths, in a results pull request
after the sync merges. A real slowdown past these is this row's to remove.

## 5. Tests

- `VarkaDateMinusDateSuite`: literal shifts, a column shift, a column shift under `year` and under
  `datediff`, over days at both ends of INT whose wrapped sum lies near 1970, in both ANSI modes.
  Each fuses and raises what Spark raises. A second test holds the `try_` forms, their null tests
  and a `coalesce` over one to Spark's answers.
- `VarkaStandardDeltasSuite`: 22008 over three spellings.
- `VarkaCoverageHarnessSuite`: `date_add(d, i)` declines over the edges fixture.
- `VarkaConjunctOrderSuite`: `date_add` can raise.
- `VarkaRefinementFile`: the checked add declines exactly where the specification raises.

## 6. Outcome

Built and measured (26 December 2026). No kernel answers a wrapped day and the `try_` forms
answer Spark's NULLs (the tests of section 5 passed in the run of master after the merge,
51738839671). The pair that section 4 asks for, over the predicted rows on an EPYC 7763, ran at
both widths. Two of its rows read slower than predicted, `date_add` by a literal and `year` over
`date_add`, so the row stays open.

Sheet refresh: the predictions are section 4, and this section scores them. The files below are
under `results/`.

### 6.1 The runs

| run | class, CPU, width | analyzer settings | files |
| :--- | :--- | :--- | :--- |
| 51748554221 | `VarkaThroughputBenchmark`, 9V74, default | tests | `VARKA-809-pair-51748554221/` |
| 51749923791, 51753489277 | the same, 7763, 128 bits, one a side | tests | `VARKA-809-128bit/` |
| 51760785862, 51760793400 | a scratch probe, Xeon 8573C and 9V45 | tests | `VARKA-809-probe-5176*-summary.txt` |
| 51771825723 | a scratch probe of queries, 7763, default | tests | `VARKA-809-probe-51771825723-summary.txt` |
| 51791165263 | the same, fewer rows | see below | `VARKA-809-pair-51791165263/` |
| 51872559270 | `VarkaThroughputBenchmark`, 7763, default | production | `VARKA-809-pair-51872559270/` |
| 51872562557 | the same, 7763, 128 bits | production | `VARKA-809-pair-51872562557/` |

"Tests" is what `spark.testing` sets, which `BenchmarkBase.main` turns on. Run 51791165263
set `singlePassResolver.enabledTentatively` and `dualRunWithLegacy` to false on both sides.
`VarkaSyncStepsBenchmark`, its class, is on scratch commits of MaxGekk/spark alone (base
`d7103f1f038`, head `b3d3a69ea2d`), and times one `date_add` query, three ways. Each probe's
`-provenance.txt` files name its run and commits. Run 51791165263 is read at its fourth attempt.

The last two runs are the pair of section 4, on scratch commits of MaxGekk/spark: base
`ea7f0cf2b8d` and head `7dbf39a8908` at the default width, base `12fa02f9615` and head
`567228f9709` at 128 bits. "Production" is both sides with the three settings of section 6.3 off.
Each base is a commit before the sync and each head one after #2360, so a change between them is
of everything merged in between, the sync included, not of this row alone. Run 51872559270 is read
at its third attempt and 51872562557 at its fourth. The attempts before those stopped at the CPU
probe, and the one after each was cancelled. The two attempts that were read ended red because a
row reads 10% or more slower.

Neither width was recorded. The scratch commits print `MaxVectorSize` from the benchmark's
`main`, but `dev/varka_bench_regen.sh` sends the wide run's output to `/dev/null`, so no log holds
the line. The `MaxVectorSize = 32` in the job logs is the CPU probe's, in both runs. That the second
run is at 128 bits rests on its two commits, which add `-XX:MaxVectorSize=16` to the tests' JVM
options in `SparkBuild.scala`.

### 6.2 The predictions

`VARKA-809-score.txt` holds the numbers, a change of the rate, + faster. The two runs of
section 4, the Varka rows, by each side's median over three JVMs and by its best JVM:

| row | default width, median / best | 128 bits, median / best |
| :--- | :--- | :--- |
| `date_add(d, 3)` | -9.6% / -12.0% | -8.1% / -6.8% |
| `date_sub(d, 5)` | +0.2% / -8.8% | +1.4% / +1.7% |
| `date_add(d, i)` | -7.4% / -12.0% | -11.8% / -10.7% |
| `year(date_add(d, i))` | -9.3% / -7.2% | -4.6% / -9.4% |
| median of the 46 Varka rows | -7.0% / -5.7% | -0.6% / +2.8% |

| prediction | score |
| :--- | :--- |
| 1. literal shifts 3 to 7% slower | **missed** for `date_add`: past 7% in three of the four readings. `date_sub` is not slower by median, and reads -8.8% by best at the default width |
| 2. `date_add(d, i)` up to 25% slower | **within it** in all four |
| 3. `year(date_add(d, i))` under 3% | **missed**: over 3% in all four |

At the default width the whole run reads lower: rows that call no `date_add` moved as far, such as
`dayofweek` (-9.0% by median, -3.7% by best). So the median of `date_add` is not far from the rest
of that run, and its best is. At 128 bits the median of the Varka rows is near zero. At both widths
every head JVM's `date_add` is slower than every base JVM's. `year(date_add(d, i))` overlaps at
both: at 128 bits it reads 92.5 to 103.5 million rows a second on the base and 90.1 to 93.8 on the
head (`VARKA-809-pair-51872562557/`).

The Janino arm of `date_add` reads -13.8% / -7.7% at the default width and -5.1% / -5.7% at 128
bits. All these ratios are under 1.3, which `.agents/measurements.md` asks to run again before a
claim, and neither width was run twice.

The runs made before these do not score any prediction, and are kept:

| prediction | read | then |
| :--- | :--- | :--- |
| 1 | 9V74 pair: `date_add` +0.9%, `date_sub` -2.0% by median; 128 bits: -12.0%, -10.7% | not settled |
| 2 | 9V74 pair: -1.1% by median, -8.0% by best; 128 bits: -13.3% | within it in each reading |
| 3 | no query of the class had it | not measured |

The 9V74 pair is another CPU, and both it and the earlier 128-bit runs carry the cost of section
6.3; those 128-bit runs are also two machines, where the row path's rows moved too (`date_add`
-6.0%, `VARKA-809-score.txt`).

### 6.3 What the first pairs read

The 9V74 pair failed (`VARKA-809-pair-51748554221/summary.txt`): three Varka rows were 10 to 18%
slower by median (10 to 15% by best), and six, all with a row consumer, 10 to 11% faster by median
(13 to 15% by best). At 128 bits the median change over the 45 Varka rows was -10.3%
(`VARKA-809-score.txt`).

The probes read a cost that each query pays, on plain Spark as on Varka. On the Xeon only
parsing, analyzing and planning got slower by 10% or more, and no row that runs rows did
(`VARKA-809-probe-51760785862-summary.txt`). On the 9V45 the loss shrank as the rows grew: -44% for
Varka's parse and analyze, -13% for its `date_add` over 20 million rows
(`VARKA-809-probe-51760793400-summary.txt`).

The sync changed how the analyzer runs under `spark.testing`. Before it, `dualRunWithLegacy`
defaulted to `Utils.isTesting`; after it (SPARK-62750) that defaults to false and
`enabledTentatively` to `Utils.isTesting`. The scratch probe of queries has six rows in common
between its two 7763 runs. With the tests' settings, two of the six were 10% or more slower by
median and best, the counted query on Varka by -20.1% (run 51771825723,
`VARKA-809-probe-51771825723-summary.txt`). With both settings false on both sides, on newer scratch
commits, none was, and all six were still slower by median, by 6.0% at most (run 51791165263,
`VARKA-809-pair-51791165263/summary.txt`). So the large cost is one of test settings. That
SPARK-62750 is its cause is **not** proven.

Since #2360 `VarkaBenchmarkBase` turns off `singlePassResolver.enabledTentatively` and
`spark.sql.planChangeValidation` (`OFF_IN_PRODUCTION`), so Varka's later runs of a commit after
the sync do not carry that cost. It leaves `dualRunWithLegacy`, which the sync turned off.

### 6.4 What the last pairs read besides the predictions

At the default width, nine of the ten Varka rows with a row consumer read 21.4% to 23.6% slower
by median and 12.9% to 15.2% by best; `mixed projection, row consumer` reads -2.2% / -3.1%. The
Janino arm of those nine is slower by median too, by 10.6% to 19.2%, and `chain depth 1` and
`chain depth 4` without a row consumer read 21.1% and 19.0% slower by median alone. At 128 bits
the same Varka rows with a row consumer read between -2.9% and +2.3% by median, and 9.6% to 13.9%
faster by best.

The two widths disagree, and at 128 bits single JVMs of one commit differ by more than the change at
the default width. In millions of rows a second, base JVMs first, then head, from
`VARKA-809-pair-51872559270/` and `VARKA-809-pair-51872562557/`:

| `date_add, row consumer` | base | head |
| :--- | :--- | :--- |
| Janino, default width | 25.2, 25.4, 24.9 | 21.1, 21.3, 24.4 |
| Varka, default width | 26.8, 23.2, 26.6 | 20.5, 20.4, 23.0 |
| Janino, 128 bits | 22.1, 25.3, 25.7 | 25.0, 24.4, 22.7 |
| Varka, 128 bits | 22.2, 23.2, 22.9 | 25.5, 20.5, 23.1 |

So three JVMs a side do not settle these rows. This row changes how `date_add` and `date_sub` by a
literal compile, which several of them call; `dayofweek` and `datediff`, which call neither, read
as slow with a row consumer (-22.5% and -21.4%).

`shared subchain (DAG-CSE)`, which calls `date_add`, is not settled either. At the default width it
reads -17.6% by median and -20.0% by best: the base JVMs read 142.8, 182.6 and 175.8, the head's
144.9, 144.7 and 146.0 (`VARKA-809-pair-51872559270/`). At 128 bits it reads -5.6% / +5.7%, over
140.7 to 167.7 (`VARKA-809-pair-51872562557/`).

### 6.5 What is left

The rows that read past section 4: `date_add` by a literal and `year` over `date_add`. No run
here shows where their time goes. `VARKA-812.md` section 9 asks for a larger table before a change
of this benchmark at 2 million rows is read as a change of a kernel.

The query of prediction 3 is on the scratch commits alone. `VarkaThroughputBenchmark` on master has
no case for `year(date_add(d, i))`.

### 6.6 The row is closed, 31 December 2026

Section 6 left the row open over the two rows of 6.5. Its "Done when" asks for three things, and
master has them: no kernel answers a wrapped day, the `try_` forms answer Spark's NULLs (section 5's
tests), and the pair on the EPYC 7763 is read against section 4.

Section 4 also said that a real slowdown past its predictions is this row's to remove, and none was
removed. `date_add` by a literal is probably slower: it lost at 128 bits in both readings, and in the
last pairs every JVM of the head was slower than every JVM of the base at both widths (6.2). What is
not known is how much of that is this row's, since the pairs hold every change merged between their
two commits, and most Varka rows moved with it at the default width. A pair of this change alone,
over the larger table that `VARKA-812.md` 9 asks for and with a case for `year(date_add(d, i))`,
would settle it. No row holds that yet: whether to file one is a question for the lead.
