# VARKA-666: d + dt over a stored INTERVAL DAY column

## 1. Where this came from

Row 666 (`m9/rows/666.md`, filed 25 November 2026), whose text is item 126 of `m10/SCOPE.md`,
added on 30 October from `m9/VARKA-103.md` section 8, open point 4: the date arm reads a stored
`INTERVAL DAY` column as its day offset. **Done when** `d + dt` over a stored `INTERVAL DAY`
column fuses with a coverage row, a day beyond the date arm's guard declining to the row engine's
error. No benchmark is part of it.

## 2. The admission check, done

**What vanilla Spark computes.** `BinaryArithmeticWithDatetimeResolver.resolve` picks by the
interval's end field:

| form | Catalyst | result type |
|---|---|---|
| `d + dt`, `dt + d`, `dt` of `INTERVAL DAY` | `DateAdd(d, ExtractANSIIntervalDays(dt))` | `DATE` |
| `d - dt`, the same type | `DateAdd(d, negate(ExtractANSIIntervalDays(dt)))` | `DATE` |
| `d +- dt`, a wider day-time type | `TimestampAddInterval(Cast(d, TIMESTAMP), dt)` | a timestamp |

The last row is not this task's: `dateToTimestamp` casts the date to the zoned `TimestampType`
by name, whatever `spark.sql.timestampType` says, and that type's arithmetic is not lane
arithmetic (`m10/SCOPE.md` item 31).

- **Microseconds to days**: `IntervalUtils.getDays` is `(int) (micros / MICROS_PER_DAY)`, Java's
  division toward zero. The magnitude is at most 106,751,991, so the narrowing is exact. The
  column need not hold whole days, so the division is kept as it is, not assumed exact.
- **Overflow**: `DateTimeUtils.dateAddDays` is `Math.addExact(days, numDays)`; past INT it raises
  `DATETIME_OVERFLOW` in every evaluation mode (`try_add` answers null).
- **Null**: null in, null out (`nullIntolerant`).

**What master already did** (read at `6134ecbf527`):

- `d - dt` fuses: its day count is `UnaryMinus(ExtractANSIIntervalDays(dt))`, which
  `compileOffset`'s arithmetic arm lowers to `IntNeg` over the interval family's
  `NarrowLane(quotient)`, and `IntNeg` fills `DAY_OFFSET`. `VarkaDayTimeArithmeticSuite` pinned
  it, and pinned `d + dt` as declined; no coverage row named either.
- `d + dt` declines, "day interval is not an int column cast to days": the count is a bare
  `NarrowLane`, which fills `DAY_OFFSET` only over a `bigint` column.

**Vechrono** (the reference for datetime kernels, `origin/main`): its long divisions are
`java.time`'s floor forms, such as `SplitNanos`, which splits nanoseconds into seconds by
`floorDiv`. `getDays` divides toward zero, and nothing there counts an interval's days, so
nothing was taken. The division is VARKA-103's `truncDivLong`, proved in `long_divide.smt2`.

## 3. The design

### 3.1 The arm

`VarkaChronoCompiler.dateAdd` gains one case: a day count that is `ExtractANSIIntervalDays` over
a day-time **column**. It compiles the count through the interval family's arm (so its switch
applies) and shifts by `SubDays`, or the checked int difference, over `IntNeg(WRAP, count)`:
`d + x = d - (-x)`. `x` is at most 106,751,991 in magnitude, so `-x` is exact and the difference
leaves INT exactly where Spark's sum does. No new IR node, no emitter change, no option.

The other way, rejected for now: let `NarrowLane.props` fill `DAY_OFFSET` over a quotient, so the
shift stays an add. It saves one lane negation beside a 64-bit division, needs a structural rule
about which quotients fit an int, and edits `VarkaVectorIR.java` while its records were moving
into family files (#2381).

The case takes any day-time end field, since `date_add(d, extract(DAY FROM dt))` is the same
expression over a wider column and `getDays` is the same division.

### 3.2 What is deliberately unchanged

- The days of anything but a column: a short cast to days, or interval arithmetic such as
  `d + (dt + dt2)`, still declines.
- `date_sub(d, extract(DAY FROM dt))` declines with the same reason as before.
- `try_add(d, dt)` declines: a day offset carries no null mode.
- A wider day-time type's sum is a zoned timestamp (section 2).

### 3.3 Registered op counts

No node's lowering changes. No emitter count is pinned for the new tree.

## 4. Files

| file | what |
|---|---|
| `VarkaChronoCompiler.java` | the arm |
| `VarkaStoredDayIntervalSuite.java` | new: trees and answers |
| `VarkaExpressionCompilerSuite.scala` | the two assertions that a stored column declines, removed |
| `VarkaDayTimeArithmeticSuite.scala`, `VarkaDifferentialHarnessSuite.java` | the two end-to-end cases that expected the row engine |
| `m9/census_curated.txt` | the `extract_dt_days` note |
| `VarkaCoverageSuite.scala` | the column `dtd` (`INTERVAL DAY`), the row `d + dtd`, a note |
| `VarkaCoverageDifferentialSuite.scala`, `VarkaSparkFuzz.scala` | derive `dtd` from `dt` |
| `docs/sql-varka.md` | the prose that said a stored column declines |

No `VarkaAnsiForm` entry was added: under every position of the ANSI form the shape compiles
(probed). `matrix/skips.tsv` lists the domain test of `d + dtd` and `pastInt` under
`checkIntOverflow=false`, and `pastCalendarRange` under `guardDayProducers=false`, each of which
turns off the check the test is about.

`coverage.json` had no `INTERVAL DAY` column (`dt` is `DAY TO SECOND`, whose sum with a date is a
timestamp), so the coverage row needs `dtd`. It is the last column, so no ordinal moves.

## 5. Tests, and what each is for

`VarkaStoredDayIntervalSuite`, in its own JVM:

- `trees`: `d + dt` and `dt + d` in both modes are the checked difference over `IntNeg`; `d - dt`
  keeps its sum over `IntNeg`; `try_add` declines; over a `DAY TO SECOND` column `DateAdd` of
  its days fuses and `DateSub` does not.
- `answersAsSpark`: raw microseconds, which no `INTERVAL DAY` literal writes, at `MIN`, `MAX`,
  `+-DAY`, `+-(DAY - 1)`, `+-1` and 0, with a null on either side and both, at the default lane
  count and 2, against Spark's `eval`; `year` and `dayofweek` of the moved day.
- `pastCalendarRange`: `year` of a day moved past the calendar range declines.
- `pastInt`: each INT end, one inside and one past, for `+` and `-`.

The coverage row carries the fusion, the domain (`VarkaCoverageHarnessSuite`) and the
differential against the row engine.

## 6. The measurement

None: the done-when names no benchmark and no existing kernel changes.

## 7. Risks

1. A generated file is stale until `dev/varka_regen_generated.sh --all` runs: the column and the
   row reach `coverage.json`, `emitted_bytes.json`, `width_audit.json`, the census files and the
   docs' blocks.
2. The new column reaches every suite that reads the coverage table. A suite with its own list
   of columns would fail on `dtd` by name.

## 8. Sequencing

One change, one pull request. #2381 does not touch the arm.

## 9. Outcome

Built on `varka-666-stored-day`. `VarkaStoredDayIntervalSuite`'s four tests pass when run in a
plain JVM against another worktree's build with this compiler class compiled over it, at the
default width and under `-XX:UseAVX=2`; a copy of the arm without the negation failed all three it then had.
The Scala suites, the generated files and CI have not run.

*29 December 2026.* Merged as #2399; Build 52019249415 and the full option matrix 52046696396 of the
fork are green, so the Scala suites and the generated files have run.
