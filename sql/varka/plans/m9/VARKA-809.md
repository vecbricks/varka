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

Built. The measurement of section 4 is owed.
