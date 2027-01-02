# VARKA-816: The core functions with no keys

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`. The interfaces this plan implements are its
sections 3.2 to 3.6, and are not repeated here. `AGG` is
`sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/expressions/aggregate`.

## 1. Where this came from

Row 815 builds the node and gives it `count`. This row gives it `sum`, `avg`, `min`, `max`,
`try_sum`, `try_avg` and `count_if` over every type but the decimals wider than the optimizer turns
into longs (row 817), with no `GROUP BY`. Its hard part is `m10/PLAN.md` 2.4: Spark checks a sum at
every row, and lanes add in another order.

## 2. The admission check, done

### 2.1 The bound, exactly

Let `S` be the sum carried into a batch, `R` its live rows, `v1 .. vR` their values, `[L, U]` the
range the running sum must stay in, and

```
m = min(0, least live value)        M = max(0, greatest live value)
```

**The rule.** `S + R * m >= L` and `S + R * M <= U`. Where it holds, every running sum over any
subset of the live rows, in any order, starting from `S`, stays in `[L, U]`. So Spark's row order
raises nothing and wraps nothing, and the sum is `S + v1 + .. + vR` for any grouping of the rows.

*Proof.* Take any order. After `k` rows let `T` be the running sum. Claim: `T + (R - k) * M <= U`
and `T + (R - k) * m >= L`. At `k = 0` it is the rule. A step adds `v` with `m <= v <= M`, so

```
(T + v) + (R - k - 1) * M  <=  T + M + (R - k - 1) * M  =  T + (R - k) * M  <=  U
```

and the same for `m`. While rows are left, `R - k >= 0` and `M >= 0`, so `(R - k) * M >= 0`, and the
claim gives `T <= U`; likewise `T >= L`. A subset is an order that stops early. QED.

**It is `m10/PLAN.md` 2.4's rule made two-sided.** The plan says "the magnitude carried in, plus the
rows times the largest magnitude". That implies this one, and this one also passes a batch of large
positive values on a large negative sum. Both are correct; the sharper one costs the same pass.

**Lanes.** Each lane adds a subset of the rows from 0, not from `S`, so a lane may pass `[L, U]`.
That does not matter where `[L, U]` is all of `long`: addition is modulo 2^64, so the lanes' total
added to `S` has the bits of the exact sum, and the rule says that sum is in range. An `INT` range
is summed in `long` lanes, where 2^31 rows cannot wrap.

**The limits:**

| buffer | `[L, U]` | when it is asked |
| :--- | :--- | :--- |
| `BIGINT` sum, legacy | none: Spark wraps, so do the lanes | never |
| `BIGINT` sum, ANSI and `TRY`; day-time interval sum and average | `long` | see the guard |
| year-month interval sum and average | `int` | every batch |
| `DOUBLE` average of integers | -2^53 to 2^53, **and `m`, `M` in it too** | see the guard |

The last row's extra condition is needed. Spark casts each integer to `DOUBLE` first, and a value
past 2^53 is rounded by the cast. With `S` negative such a value can pass the rule: `S = -4` and one
value `2^53 + 1` give `2^53 - 3`. Where both hold, `S` is an integer held exactly, every addend is
exact, every running sum is exact, and the result is `(double) ((long) S + lane sum)`. It has no
rescue by wrapping, so it is computed in `long` and converted once.

**The guard that spares the pass.** Finding `m` and `M` reads every value once more. Where the type
gives the largest magnitude `B`, no pass is needed while the rows taken by the partition so far,
this batch included, are at most `floor(limit / B)`:

| argument | `B` | limit | rows |
| :--- | ---: | :--- | ---: |
| `TINYINT`, `SMALLINT`, `INT` into `BIGINT` | 2^31 for `INT` | 2^63 - 1 | 4,294,967,295 for `INT` |
| `UnscaledValue`, 8 digits at most, into `BIGINT` | 10^8 - 1 | 2^63 - 1 | over 90 billion |
| `INT` into a `DOUBLE` average | 2^31 | 2^53 | 4,194,304 |
| `SMALLINT` into the same | 2^15 | 2^53 | 2^38 |
| `UnscaledValue`, 11 digits at most, into the same | 10^11 - 1 | 2^53 | 90,071 |

Past the guard, and always for `BIGINT` and for year-month intervals, the batch is bounded by its
own values. The guard reads `VarkaAggregateBatch.rowsBefore`, the selected rows of both
paths, which is never less than a function's live rows.

**Checked now.** The rule was run against every order of every batch of 1 to 3 values, and 4,000
random batches of 4, over the range -8 to 7: 133,888 batches, and no accepted batch left the range
in any order. The step of the proof was given to the pinned Z3 (5.1.0) in the form of 3.4: `unsat`,
and the planted version with one row fewer, `sat`.

### 2.2 What else reading settled

- **`sum`'s start.** `Sum.scala:112-137`: integers, intervals and floats start at null and add to
  `coalesce(sum, zero)`. With `TRY` they start at 0 with `isEmpty`. So a `DOUBLE` sum is `0.0 + v1`,
  and one `-0.0` sums to `0.0`.
- **An average starts at 0** (`Average.scala:97-102`) and adds 0 for a null, so its sum is never
  null but after a `TRY` overflow of an interval, and then stays null while the count goes on.
- **`min` and `max`** replace only on a strict comparison (`arithmetic.scala:1768`), NaN greatest
  and equal to itself, `0.0` equal to `-0.0`. So the first of equal values stays: that is visible
  for the sign of a zero, and for the payload of a NaN.
- **`count_if(p)`** arrives as `count(nullif(p, false))`, a `count` over a `BOOLEAN` expression. Row
  815 part B already takes it. This row adds its tests and census cells.
- **`UnscaledValue`** has no compiler arm (`git grep -n UnscaledValue -- CG` finds none). A
  `DECIMAL` to 18 digits is read into a long lane already, so the arm is that read with the result
  typed `BIGINT`. The optimizer uses it for `sum` to 8 digits and `avg` to 11 (`Optimizer.scala`,
  `DecimalAggregates`).
- **`LongRangeOps.leastAndGreatest`** (`CG/varka/LongRangeOps.java`) gives `m` and `M` of a long
  column under a bitmap: the live bitmap goes in as the validity, `rows - count` as the null count.

### 2.3 What the check rejected

Summing in lanes and looking for an overflow after the fact, by the sign of each step: it finds a
wrap in the lanes' order, which Spark's order may not have, and misses one that Spark's order has.

## 3. The design

### 3.1 The functions

Three records join the sealed list of `VarkaAggregateFunction`, all in `EJ`:

| record | covers | order | splittable |
| :--- | :--- | :--- | :--- |
| `VarkaLongSumFunction` | a sum in a long, int or exact `DOUBLE` | FREE | `m10/PLAN.md` 2.6 |
| `VarkaDoubleSumFunction` | `sum`, `avg` of `FLOAT` and `DOUBLE` | ROW | no |
| `VarkaExtremeFunction` | `min`, `max` | FREE; ROW for floats | not for floats |

and `VarkaCountFunction` stays as it is. An average is one record with two fields, not two
functions.

`VarkaLongSumFunction(int input, int mask, int width, Kind kind, long largest, Overflow mode)`:

- `width`: bytes of the argument, 1, 2, 4 or 8.
- `kind`: `LONG_SUM`, `INT_SUM` (year-month), `LONG_AVERAGE` (day-time: sum and count),
  `INT_AVERAGE`, `DOUBLE_AVERAGE` (integers). It gives the fields, the way back into
  the buffer, and `[L, U]` as one of the constants `VarkaSumBound.LONG`, `INT` and `EXACT_DOUBLE`.
- `largest`: `B` of 2.1, or `Long.MAX_VALUE` where the type gives none.
- `mode`: `WRAP` (legacy `BIGINT`), `CHECK` (ANSI; intervals in legacy and ANSI), `NULL` (`TRY`).
  Legacy `sum` of `INT` and narrower is `WRAP` too: it cannot wrap, and no guard is kept.

`prepare` for it, in order:

1. No live row: true, and `commit` changes nothing.
2. Mode `NULL` and the buffer has overflowed (for a sum, `sum` null and `isEmpty` false; for an
   average, which has no `isEmpty`, `sum` null): true; `commit` only
   counts, for an average. Null is for good.
3. Mode `WRAP`: sum in lanes. True.
4. Within the guard: sum in lanes. True.
5. `least` and `greatest` of the live values; the rule of 2.1. If it fails, **false**: the batch
   goes to Spark's update expressions, which raise at the right row, or null the sum, or find that
   no running sum leaves after all.
6. Sum in lanes. True.

`commit` writes `S + lanes` and the null byte or `isEmpty`, and adds the live count for an average.

`VarkaDoubleSumFunction(int input, int mask, int width, boolean average)`, `width` 4 for `FLOAT` and
8 for `DOUBLE`:

- *Fields.* A sum has one, `sum DOUBLE`, null until the first live value; `TRY` adds none, since
  `shouldTrackIsEmpty` (`Sum.scala:59`) is for decimals, integers and intervals. An average has two,
  `sum DOUBLE` from 0.0 and `count BIGINT` from 0, neither ever null.
- *`prepare`*: no live row, true, and `commit` changes nothing. Else the start is the buffer's
  `sum`, or `0.0` where it is null; `DoubleSumOps` adds the live values to it in row order; the
  result is kept in the update. Always true: nothing here overflows into an error.
- *`commit`* stores the result over `sum` and clears its null byte, and adds the live count for an
  average. It replaces and does not add, since the fold began at the carried sum.
- An average adds `0.0` for a null in Spark. Skipping the row gives the same bits: no running sum
  that began at `0.0` is `-0.0`.

**The declined batch has its own status**, `VarkaKernelRunner.STATUS_SUM_BOUND = 1 << 13`, after
`STATUS_FORCED` (`EJ/varka/VarkaKernelRunner.java:80`), with a text in the place that names the
other three, so that the metrics and the log say "a sum near its limit" and not "a guard fired".

### 3.2 The folds

New static batch loops in `CG/varka`, one file a family, in the style of `LongRangeOps`: a scalar
form as the reference, one vector form with no nulls, one under a bitmap, the shared template
warm-up in the static block, and every address through `VarkaSegments.map`.

| class | methods | used by |
| :--- | :--- | :--- |
| `LongSumOps` | `sumLongs`, `sumInts`, `sumShorts`, `sumBytes`: a wrapping `long` | A |
| `VarkaSumBound` | `holds(s, rows, least, greatest, lower, upper)`, the rule of 2.1 | A |
| `NarrowRangeOps` | `leastAndGreatest` for 1, 2 and 4 bytes, as `LongRangeOps` | A |
| `DoubleSumOps` | `addDoubles`, `addFloats` from a carried `double`: row order | B |
| `FloatRangeOps` | `leastAndGreatest` of floats and doubles, `firstOf` | C |

Every fold takes `(long data, @Nullable MemorySegment live, int rows)`, a null `live` meaning every
row.

- **Under a bitmap, the sums take a word of 64 rows at a time.** All set: the plain loop. None:
  skip. Mixed: a masked add where `LongRangeOps.NO_MASK` is false, and the value ANDed with a lane
  mask made from the bits where it is true. The accumulators are folded with `lane(j)`, as that
  class explains.
- **`VarkaSumBound.holds`** computes `s + rows * m` in 128 bits with `Math.multiplyHigh`. `rows` is
  under 2^31, so the product has at most 95 bits.
- **`DoubleSumOps` is scalar on purpose** (decision 4): one chain of additions in row order. All
  set: a straight loop. Mixed: over the set bits with `numberOfTrailingZeros`. A `FLOAT` is widened
  first, as Spark casts it. No unrolling with several accumulators.
- **`FloatRangeOps`** maps each value to an integer whose order is Spark's: a NaN becomes the
  canonical NaN, then the bits `x ^ ((x >> 63) >>> 1)` compare as signed integers, `-0.0` just under
  `0.0`. The integer `min` and `max` lanes do the rest. Then, **if the answer is a zero or a NaN**,
  `firstOf` finds the first live row that is a zero (or a NaN) and gives its bits: Spark keeps the
  first of equal values.

### 3.3 `min` and `max`

`VarkaExtremeFunction(int input, int mask, DataType type, boolean greatest)`. One field, null at
first.

- Integers, `DATE`, `TIME`, `TIMESTAMP_NTZ`, `TIMESTAMP`, intervals: the range op of their width.
  `commit` replaces the buffer where it is null or strictly beaten. No type here reads a time zone.
- Floats: as above. `commit` compares as Spark does, with `SQLOrderingUtil.compareDoubles` and
  `compareFloats`, strictly, so a carried zero or NaN stays.
- `BOOLEAN`: its data is a bitmap. `max` is "some live row is true": any word of `live AND data` not
  zero. `min` is "no live row is false". No lanes are needed.
- The nanosecond timestamps, if milestone 9 has given them a lane, are two words and decline here
  with that reason. `STRING` and `BINARY` decline (`m10/PLAN.md` 2.7). Wide decimals are row 817's.

### 3.4 The proof

`sql/varka/proofs/sum_bound.smt2`, rendered by `VarkaProofFiles` from the constants of
`VarkaSumBound`, which are in catalyst, where that class can read them (`VARKA_PROOFS_REGEN=true
build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`), so that a changed limit changes the proof. To
stay linear, the products `(R - k) * M` and `(R - k) * m` are unknowns `X` and `Y`:

1. *The sign*: `r >= 0`, `M >= 0`, `r * M < 0`: unsat. This is the only product in the file.
2. *The step*, for each of the three ranges: from `m <= 0 <= M`, `m <= v <= M`, `T + X <= U`, `T + Y
   >= L`, `X - M >= 0` and `Y - m <= 0`, the four claims for `T + v`, `X - M`, `Y - m`: unsat.
3. *The guard*, for each line of 2.1's second table: `n * B` at the last allowed row is in range:
   unsat, and at one row more, for the values that reach it, sat.
4. *Planted*: the step with the rule asked for one row fewer: sat. A file that cannot fail proves
   nothing.
5. *The cast*: an integer in `[-2^53, 2^53]` is a `DOUBLE` exactly, as `fp.to_real` of `to_fp`, and
   `2^53 + 1` is not: unsat and sat.

The fit of the Java to the formula is a test, not a proof: section 5's `VarkaSumBoundSuite`.
Everything below the Vector API is trusted, as in every proof here.

### 3.5 The planner's arms

`VarkaAggregatePlanner.functionOf` gets the arms `Sum`, `Average`, `Min` and `Max`, each a `switch`
on the argument's type. It reads `evalContext.evalMode` of `Sum` and `evalMode` of `Average`. The
type gives `B`; for an `UnscaledValue(e)` child, `e`'s precision does. Everything not listed
declines by name: "sum over DECIMAL(15,2): row 817".

A bare column is forwarded with no kernel, and a computed one comes from the arguments' kernel. The
narrow widths fold at their own width, so no widening copy is made.

### 3.6 What falls back, and what declines

- *A batch* falls back when a guard in an argument fires, when the bound of 2.1 fails, when a kernel
  fails, or while it warms up. The rest of the partition goes on in lanes.
- *An aggregate* declines, whole, on one function or argument with no arm, and on 815's list.
- **Near the limit for good.** A `BIGINT` ANSI sum close to 2^63 makes every later batch fall back.
  The answer is right and the time is Spark's. Nothing is done about it.

### 3.7 What is deliberately unchanged

`count` and the node; the emitter but for the `UnscaledValue` arm, which reuses the decimal read and
adds no IR node; Spark's functions. Op counts: `UnscaledValue(x)` is the existing column read and
one store, and `VarkaEmittedBytesSuite` pins its row.

## 4. Files

| file | what | part |
|---|---|---|
| `EJ/VarkaLongSumFunction.java` | 3.1 | A |
| `CG/varka/LongSumOps.java`, `VarkaSumBound.java`, `NarrowRangeOps.java` | 3.2 | A |
| `sql/varka/proofs/sum_bound.smt2`, `VarkaProofFiles.java`, `README.md` there | 3.4 | A |
| `EJ/varka/VarkaKernelRunner.java` | the status | A |
| `EJ/VarkaDoubleSumFunction.java`, `CG/varka/DoubleSumOps.java` | | B |
| `EJ/VarkaExtremeFunction.java`, `CG/varka/FloatRangeOps.java` | 3.3 | C |
| `CG/VarkaDecimalCompiler.java`, `coverage.json` | the `UnscaledValue` arm | D |
| `EJ/VarkaAggregatePlanner.java` | 3.5 | all |
| `J/benchmark/VarkaAggregateFunctionsBenchmark.java` | section 6 | B, C, D |

`J` is as in `VARKA-813.md`. **Hand-kept lists**: the sealed list of 815's 3.2; the probe and
curated files of row 814 (a cell that fuses must lose its rule); for the `UnscaledValue` arm every
list of `sql/varka/ADDING_AN_EXPRESSION.md`, and its entry in the scalar census, from `[implicit
excluded]` to `[implicit]`; `docs/sql-varka.md`; the folds' classes in `sql/varka/MAP.md`.

## 5. Tests, and what each is for

Every query test uses row 815's `VarkaAggregateOracle`: partial rows, byte for byte, with random
fallbacks between batches.

- **`VarkaSumBoundSuite`** (catalyst, A): `holds` against `BigInteger` over the corners of each
  range and 1,000,000 random cases; and every order of small batches over a small range, as in 2.1.
  The case that fails on an off-by-one: `S = 0`, 2 rows, `greatest = 2^62`, whose sum is `U + 1`.
- **`LongSumOpsSuite`, `NarrowRangeOpsSuite`, `DoubleSumOpsSuite`, `FloatRangeOpsSuite`**: the
  vector forms against the scalar one over 0 to 130 rows, no nulls, random, alternating and all but
  one null, and the slots of dead rows filled with extreme values: fails if a dead slot is added.
- **`the overflow table in three modes`** (`ST/VarkaAggregateOverflowSuite`): for `BIGINT` and both
  intervals, in legacy, ANSI and `TRY`, the sequences
  `[MAX, 1]`; `[MAX, 1, -1]`, which leaves and comes back; `[MIN, -1, 1]`;
  `[MAX, -1, 1]`, which stays in; `[MAX, null, 1]`; each inside one batch, cut across two batches at
  every place, and with a fallback on either side. Answers and error classes are Spark's.
  *`[MAX, 1, -1]` under ANSI is the case that fails with no bound*: lanes give `MAX`, Spark raises.
- **`an average of integers keeps its order past 2^53`**: `BIGINT` values near 2^53 with mixed
  signs, and the pair of 2.1, `-4` and `2^53 + 1`. Fails if only the sum is bounded.
- **`the guard is counted across batches and paths`**: `rowsBefore` preset near a guard by a test
  hook.
- **`a sum of doubles is in row order`** (B): `[1e16, 1.0, -1e16]` and shuffles, 10,000 random rows
  of mixed magnitude, `FLOAT` too, `-0.0` alone, infinities, NaN. Fails for any lane form. A NaN
  result is compared as NaN, since which payload an addition keeps is the JIT's choice in Spark as
  well.
- **`the first of equal values stays`** (C): `[0.0, -0.0]`, `[-0.0, 0.0]`, each across two batches,
  with the zero dead or live; two NaNs of two payloads; for `min` and `max`.
- **`min and max over every type`** (C, D), with one, none and all rows live.
- **`count_if and the try_ forms`** (A, D).
- **`narrow decimals reach the node`** (D): `sum` at 8 and 9 digits, `avg` at 11 and 12: the second
  of each pair declines until row 817. Fails if the optimizer's threshold moves.
- **`the aggregate census`** (814): every cell of this row is `fused`, or its rule names the reason.

Both widths. **At 128 bits no function of this row declines** (`m10/PLAN.md` 2.4). The
`UnscaledValue` arm over a decimal column is no reader of VARKA-597: it does not ask
`declinesAtTwoLanes`, and a test holds that `sum(DECIMAL(7, 2))` runs at 128 bits. Over a computed
decimal the operand below it still declines there, as in any projection.

## 6. The measurement

`VarkaAggregateFunctionsBenchmark`, new: 20 million cached rows, `local[1]`, one table with a column
a type, 1 in 31 null, and one column without nulls. Sections, each Spark and Varka: `sum`, `avg`,
`max` over `BIGINT`; `sum`, `avg` over `INT`; `sum`, `avg`, `max` over `DOUBLE`; `max` over `DATE`;
`sum(DECIMAL(7, 2))`; and `sum(BIGINT)` under a filter of 15% and of 85%. ANSI on, the default, and
the `BIGINT` sum in legacy too, which shows what the bound's pass costs. Both widths, dispatched as
in `VARKA-813.md` 6.

### 6.1 Predictions, registered before the run

1. Every section beats Spark, since Spark builds and reads a row for each value and Varka reads a
   column. By how much is not predicted: no committed file times a bare column's sum but row 813's.
2. The ANSI `BIGINT` sum costs at most twice the legacy one: two passes in place of one, over a
   batch that fits the second-level cache.
3. `sum(DOUBLE)` is slower a row than `sum(BIGINT)` in Varka, being one chain of additions.

*The rule:* a section where Varka is not faster is named in section 9, its function declines in the
planner under that shape, and the census says why. G6 allows no shape slower.

## 7. Risks

1. *Two passes cost more than thought on `BIGINT`.* Then one loop that sums and finds the range
   together replaces them; the rule does not change.
2. *C2 does not vectorize a masked add at 256 bits well.* `LongRangeOps` measured both forms and has
   its choice; this row starts from it.
3. *Milestone 9's row 656 is not whole.* Then `TIMESTAMP` stays declined in the census with row
   656's number, and D is done without it.

## 8. Sequencing

The commands of every part: `build/sbt 'catalyst/testOnly *SumOpsSuite *RangeOpsSuite
*SumBoundSuite'`, then `build/sbt 'sql/testOnly *VarkaAggregate*'`. Each new catalyst suite of folds
has a 128-bit twin, an `ownJvm` suite with `-XX:MaxVectorSize=16`, as `VarkaLongRangeNarrowOpsSuite`
is for `VarkaLongRangeOpsSuite`.

Four pull requests. A goes first. **B and C may run side by side after A. D waits for A and B**,
since the average of an `UnscaledValue` uses B's kind `DOUBLE_AVERAGE` and its integer `Average`
arm; D and C may run side by side. They share only the planner's `switch`, one arm each. **What a
builder re-checks first**: that 815D is merged (`ls
sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaFilterCountExec.scala` finds no file);
for D, that milestone 9's row 656 has given `TIMESTAMP` its lane (`VarkaTypes.java`, no "declined"
beside it) and what row 807 named the decimal nodes' file; that row 680's gate still times no
aggregate, else add this row's shapes to it.

### 8.1 Part A: sums of integers, and the bound

**Title:** `[VARKA-816] Sum integers in lanes and raise where Spark does`
**Branch:** `varka-816a-integer-sums` from `master` after 815d merged
**Size:** about 950 counted lines: 400 of code, 120 of the proof's rendering, 430 of tests.

1. `VarkaSumBound` and its suite; then the proof file, and `dev/varka_prove.sh sum_bound.smt2`.
2. `LongSumOps`, `NarrowRangeOps` and their suites.
3. `VarkaLongSumFunction` with `LONG_SUM` alone, the planner's `Sum` arm for the integers, the
   status, the overflow suite. `count_if`'s tests.
4. Regenerate the aggregate census; remove the rules that no cell needs.

### 8.2 Part B: sums and averages of floats, averages of integers

**Title:** `[VARKA-816] Sum doubles in row order and average integers exactly`
**Branch:** `varka-816b-double-sums` from `master` after 816a merged
**Size:** about 650 counted lines: 260 of code, 230 of tests, 160 of the benchmark.

1. `DoubleSumOps` and its suite.
2. `VarkaDoubleSumFunction`; the planner's arms `Sum` and `Average` over `FLOAT` and `DOUBLE`.
3. The kind `DOUBLE_AVERAGE` of `VarkaLongSumFunction`, the arm `Average` over integers, and the
   test past 2^53.
4. The benchmark class, with every section but the `max` ones and `sum(DECIMAL(7, 2))`.
5. Regenerate the aggregate census and remove the rules no cell needs.

### 8.3 Part C: `min` and `max`

**Title:** `[VARKA-816] Find min and max in lanes, the first zero's sign kept`
**Branch:** `varka-816c-min-max` from `master` after 816a merged
**Size:** about 700 counted lines: 330 of code, 370 of tests.

1. `FloatRangeOps` and its suite, the first zero and the first NaN in it.
2. `VarkaExtremeFunction` and the planner's arms `Min` and `Max`, every type of 3.3; `TIMESTAMP` by
   the rule in 8.4.
3. The benchmark's `max` sections, if B is merged; else D, which follows B, adds them.
4. Regenerate the aggregate census and remove the rules no cell needs.

### 8.4 Part D: intervals, `TIMESTAMP` and the narrow decimals

**Title:** `[VARKA-816] Sum intervals and narrow decimals in the aggregate node`
**Branch:** `varka-816d-intervals-unscaled` from `master` after 816b merged
**Size:** about 650 counted lines.

1. `INT_SUM` and the interval sums and averages, with the overflow suite's interval cases.
2. `TIMESTAMP` under `min` and `max`, one line of C's `switch`: whichever of C and D merges second
   adds it.
3. The `UnscaledValue` arm by `ADDING_AN_EXPRESSION.md`. No SQL text makes one outside an aggregate,
   so its coverage row is made as an expression. *If the coverage table cannot hold such a row*, the
   scalar census takes the evidence from `aggregates_probe.tsv`: `unscaled_value` counts as fused
   over `DECIMAL` when the four function cells `Sum` and `Average`, `DECIMAL(7,2)`, `ungrouped`,
   `legacy` and `ansi`, are all `fused`. `(7, 2)` is the probe's one decimal the optimizer unscales
   for both. Extend with these cells the read that `VARKA-814.md` 3.4 puts in `coverage_index()`.
4. The benchmark's section `sum(DECIMAL(7, 2))`, and the `max` ones if C left them.
5. Regenerate the aggregate census and remove the rules no cell needs.

The last of C and D to merge dispatches the benchmark and writes section 9.

## 9. Outcome

Not started.
