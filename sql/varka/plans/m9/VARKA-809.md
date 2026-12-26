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

Built, and measured only in part (26 December 2026). No kernel answers a wrapped day and the
`try_` forms answer Spark's NULLs (the tests of section 5 passed in the run of master after the
merge, 51738839671). The pair that section 4 asks for, over the predicted rows on an EPYC 7763,
has not run, so the row stays open.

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

"Tests" is what `spark.testing` sets, which `BenchmarkBase.main` turns on. The last run set
`singlePassResolver.enabledTentatively` and `dualRunWithLegacy` to false on both sides.
`VarkaSyncStepsBenchmark`, its class, is on scratch commits of MaxGekk/spark alone (base
`d7103f1f038`, head `b3d3a69ea2d`), and times one `date_add` query, three ways. Each probe's
`-provenance.txt` files name its run and commits. Run 51791165263 is read at its fourth attempt.

### 6.2 The predictions

`VARKA-809-score.txt` holds the numbers, a change of the rate, + faster.

| prediction | read | score |
| :--- | :--- | :--- |
| 1. literal shifts 3 to 7% slower | 9V74 pair: `date_add` +0.9%, `date_sub` -2.0% by median; 128 bits: -12.0%, -10.7% | not settled |
| 2. `date_add(d, i)` up to 25% slower | 9V74 pair: -1.1% by median, -8.0% by best; 128 bits: -13.3% | within it in each reading |
| 3. `year(date_add(d, i))` under 3% | no query of the class has it | not measured |

For prediction 3, `VarkaThroughputBenchmark.java` at `3765c834c11`, the head of the 9V74 pair,
times no query with a calendar field over a column shift. Its `year(d)` over such a `date_add`
builds a cached view (`cacheDateParts`), which no case times.

None of the three is scored by the run section 4 names. The 9V74 pair is another CPU, and both it
and the 128-bit runs carry the cost of section 6.3; the 128-bit runs are also two machines, where
the row path's rows moved too (`date_add` -6.0%, `VARKA-809-score.txt`). Rows such as
`year(d) * 100 + month(d)`, which the 9V74 pair read slower, are not prediction 3: they call no
`date_add`, and this row changes nothing they compile to.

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
SPARK-62750 is its cause is **not** proven, and the throughput rows were not rerun with these
settings.

Since #2360 `VarkaBenchmarkBase` turns off `singlePassResolver.enabledTentatively` and
`spark.sql.planChangeValidation` (`OFF_IN_PRODUCTION`), so Varka's later runs of a commit after
the sync do not carry that cost. It leaves `dualRunWithLegacy`, which the sync turned off.

### 6.4 What is owed

The pair of section 4: `VarkaThroughputBenchmark` on an EPYC 7763 at both widths. The head has
the settings of #2360 already. The base, a commit before the sync, needs them and
`dualRunWithLegacy=false` too: that setting defaulted to `Utils.isTesting` there, so #2360's two
alone would leave both analyzers running. A benchmark row for `year(date_add(d, i))` is needed
to score prediction 3.
