# VARKA-822: The second group of functions

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`; `J` is as in `VARKA-813.md` and `AGG` as in
`VARKA-816.md`. The interfaces implemented here are `VARKA-815.md` 3.2 to 3.6, and the grouped
folds follow `VARKA-818.md` 3.8. None of it is repeated.

## 1. Where this came from

Rows 815 to 819 fuse `count`, sums, averages, `min` and `max`. Goal G3 of `m10/PLAN.md` asks for
fifteen names more: the seven of `stddev*` and `var*`, `bit_and`, `bit_or`, `bit_xor`, and the five
of `bool_and` and `bool_or`. Without this row a query with one `stddev` beside six sums stays
Spark's whole, since an aggregate fuses whole or not at all. The gain is that, and not a fast
`stddev`: its additions and its division are a chain (`m10/PLAN.md` 2.3).

## 2. The admission check, done

1. **Seven names are four classes.** `FunctionRegistry.scala:836-843`: `stddev`, `std` and
   `stddev_samp` are `StddevSamp`; `stddev_pop` is `StddevPop`; `variance` and `var_samp` are
   `VarianceSamp`; `var_pop` is `VariancePop`. Seven other classes share their base
   `CentralMomentAgg` and are not of G3: `RegrReplacement`, `Skewness`, `Kurtosis`, `PandasStddev`,
   `PandasVariance`, `PandasSkewness`, `PandasKurtosis` (`AGG/CentralMomentAgg.scala:296-466`). So
   the planner names the four classes and never the base.
2. **The buffer** is `n`, `avg`, `m2`, three `DOUBLE`s that are never null and start at 0.0
   (`:61-63`, `:76-79`). The four classes differ only in `evaluateExpression`, which runs in Spark's
   final aggregate. `spark.sql.legacy.statisticalAggregate` is read there too and changes no buffer.
3. **The update** (`:122-149`), for a value that is not null:

   ```
   newN = n + 1.0;  delta = v - avg;  deltaN = delta / newN
   avg = avg + deltaN;  m2 = m2 + delta * (delta - deltaN);  n = newN
   ```

   A null leaves all three as they are. Java does not contract a multiplication and an addition, so
   the same five operations in the same order give the same bits.
4. **The merge into an empty buffer changes no bit.** `VARKA-815.md` 3.8 item 3 says it recomputes
   `avg` and may change its last bit. In this tree it does not: `:93-97` guard an empty side and
   take the other side's `avg` whole. **Checked now** on 200,000 buffers, 36,387 of them holding a
   NaN: no field changed (`results/VARKA-822-moments-and-bits.txt`). So a complete aggregate split
   by 815's 3.8 answers what Spark's whole one does.
5. **A split of a group does change `m2`**: in 50,815 of 100,000 random groups, and another order
   of the rows in 62,472 (the same file). So the order is `ROW` and the function is not splittable,
   as `m10/PLAN.md` 2.6 has it.
6. **The argument is always a `DOUBLE`.** `ImplicitCastInputTypes` with `DoubleType` (`:50`, `:59`)
   puts a `Cast` over any other number, and the planner sees that cast as a computed argument. From
   the integers, `FLOAT` and decimals of up to 15 digits it compiles (`m9/casts_fused.tsv`, the
   lines with `to` = `double`; `m9/casts.tsv`, `dec` to `double`). Above that it waits for row 366.
7. **`bit_*`** take integers only (`AGG/bitwiseAggregates.scala:35`) and keep one value of the
   argument's type, null at first (`:37-39`). A null value is skipped, and the first value replaces
   the null (`:45-48`). The order is free. **Checked now**: folding in eight lanes with the
   operation's identity in the dead ones gives the plain loop's answer in 60,000 cases (the same
   file). The identity is all ones for AND and 0 for OR and XOR.
8. **`bool_*` need no code.** `BoolAnd` is replaced by `Min(child)` and `BoolOr` by `Max(child)`
   (`AGG/boolAggregates.scala:44`, `:71`) before the planner runs. Rows 816 C and 818 C take `min`
   and `max` of a `BOOLEAN`. This row owes the tests under their own names.

*What the check rejected:* several running moments a group, merged at the end (item 5); a class a
statistical function (item 2).

## 3. The design

### 3.1 The moments

`EJ/VarkaMomentFunction.java`, a record in the sealed list of `VarkaAggregateFunction`:
`(int input, int mask)`. `fields()` is three times `new VarkaBufferField(DoubleType, 1)`, `order()`
is `ROW`, `splittable()` false. One record for the four classes: nothing in a task tells them apart.

The folds, in `CG/varka/MomentOps.java`, both scalar:

```java
/** Takes the live values into state = {n, avg, m2}, in row order. */
static void add(long data, @Nullable MemorySegment live, int rows, double[] state);
/** The same into each row's group; n, avg and m2 are the addresses of the three fields. */
static void addGrouped(long data, @Nullable MemorySegment live, int rows, MemorySegment groups,
    int groupCount, long n, long avg, long m2);
```

Both go through the live rows as `DoubleSumOps` does: a straight loop where `live` is null or a
word of it is all ones, and `Long.numberOfTrailingZeros` over a mixed word. `add` keeps the three in
local variables. Addresses go through `VarkaSegments.map`.

- *`prepare`*, one group: copies the group's three fields to a scratch `double[3]`, runs `add` on
  it, true. Many groups: true. Nothing here can refuse, so no batch declines because of it.
- *`commit`*, one group: stores the scratch. Many groups: `addGrouped`. No live row: neither.
- The null bytes are never touched: they are 0 from the start values on.

No vector form is built. A lane form needs several running moments, which item 5 of section 2 rules
out, and the division a row stays.

### 3.2 The bits

`EJ/VarkaBitFunction.java`, a record: `(int input, int mask, DataType type, VarkaBitOp op)`, with
`enum VarkaBitOp { AND, OR, XOR }` in `CG/varka`, where the folds read it. One field of the
argument's type, one word, sign-extended as every integer there. `order()` is `FREE`, `splittable()`
true.

`CG/varka/BitFoldOps.java`:

```java
/** The fold of the live values, sign-extended; the operation's identity where none is live. */
static long fold(VarkaBitOp op, long data, int width, @Nullable MemorySegment live, int rows);
/** The reference: one row at a time. */
static long foldScalar(VarkaBitOp op, long data, int width, @Nullable MemorySegment live, int rows);
```

- **The width does not matter to the operation.** AND, OR and XOR work bit by bit, so 64 live rows
  of any width are 8, 16, 32 or 64 `LONG`s, folded in `LONG` lanes. At the end the lanes are folded
  with `lane(j)`, as `LongRangeOps` does and explains, and the one word is folded by halves down to
  the width: `w = op(w, w >>> 32)`, then 16, then 8, then sign-extended from the width.
- **By words of the bitmap.** A word of 64 live rows goes to the lanes; a run of them is one loop. A
  word with none is skipped. A mixed word is taken row by row over its set bits, and so are the rows
  after the last whole word. One loop then serves every width. A form with masks is not built;
  section 6 says when it would be.
- The static block calls `VarkaVectorTemplateWarmup.beforeVectorCode()`, as every class of folds.

`CG/varka/GroupedBitOps.java`:

```java
static void fold(VarkaBitOp op, long data, int width, @Nullable MemorySegment live, int rows,
    MemorySegment groups, int groupCount, long values, long nulls);
```

A scalar loop over the live rows alone, by the set bits of `live`. For each, where its group's null
byte is 1 the value is stored and the byte cleared; else the operation is applied. A dead row
touches neither word nor byte, so a group with no live row in the batch keeps its null, or its
value. `switch (op)` stands outside the loop, with one private loop an operation.

`VarkaBitFunction`'s update, with one group: `prepare` is always true. It first asks whether the
batch has a live row (`live` null and `rows > 0`, or a set bit under `rows`) and keeps the answer;
with one it folds into a scratch `long`. **With no live row `commit` does nothing.** The fold's
answer is then the identity, and storing it would turn the NULL of an all-null group into -1 or 0;
the identity cannot be told from a real answer, so the flag is needed. Else `commit` stores the
value and clears the null byte where the buffer is null, and applies the operation where it is not.
With many groups it calls `GroupedBitOps.fold`.

### 3.3 The planner's arms

`VarkaAggregatePlanner.functionOf` gets seven cases, each a class by name:

| case | answer |
| :--- | :--- |
| `StddevSamp`, `StddevPop`, `VarianceSamp`, `VariancePop` | `VarkaMomentFunction` |
| `BitAndAgg`, `BitOrAgg`, `BitXorAgg` | `VarkaBitFunction` with its `VarkaBitOp` |

The argument joins `inputs` as every other does: a bare `DOUBLE` column is read where it lies, a
cast is a computed entry. An argument that does not compile declines the aggregate with the
compiler's reason. The other seven classes of item 1 go on to the arm that declines by name.

### 3.4 What falls back, and what declines

*A batch* falls back only for its arguments' kernel or another function's bound. The fallback is
Spark's own update projection through 815's row view, so nothing is written for it here. *An
aggregate* declines for a decimal argument above 15 digits (row 366). A decimal argument arrives as
a cast to `DOUBLE`, which is a computed entry, so at 128 bits on x86 it meets the decline that a
projection has already (VARKA-597). This row adds none (`m10/PLAN.md` 2.4).

### 3.5 What is deliberately unchanged

The emitter and the IR: no kernel changes, so no op count is registered. `VarkaExtremeFunction`,
which serves `bool_*`. `corr`, `covar_*`, `skewness`, `kurtosis` and `regr_*` stay Spark's
(`m10/PLAN.md` 1.2).

## 4. Files

| file | what | part |
|---|---|---|
| `EJ/VarkaBitFunction.java` | 3.2 | A |
| `CG/varka/VarkaBitOp.java`, `BitFoldOps.java`, `GroupedBitOps.java` | 3.2 | A |
| `EJ/VarkaMomentFunction.java`, `CG/varka/MomentOps.java` | 3.1 | B |
| `EJ/VarkaAggregateFunction.java` | the `permits` list | A, B |
| `EJ/VarkaAggregatePlanner.java` | 3.3 | A, B |
| `J/benchmark/VarkaAggregateFunctionsBenchmark.java` | section 6 | A, B |

**Hand-kept lists:** every `switch` over `VarkaAggregateFunction`, which `javac` names;
`sql/varka/plans/m10/aggregates_curated.txt` of row 814; the list of aggregates in
`docs/sql-varka.md` if a row before this wrote one in prose (`grep -n "try_avg" docs/sql-varka.md`
outside the generated block); `sql/varka/MAP.md` for the new classes; `sql/varka/ci/suite-times.tsv`
for the new suites; and, once `VARKA-824.md` 3.1 is merged, a query for the new record in the table
of `ST/VarkaAggregateFaultSuite.scala` and a SQL name for each new class in
`ST/VarkaAggregateCells.scala`. Both suites fail without them.

## 5. Tests, and what each is for

Query tests use `VarkaAggregateOracle` (815): Spark's partial rows as bytes, with random fallbacks
between batches, ungrouped and by an `INT` key of 1, 3 and 100 values.

- **`BitFoldOpsSuite`** (catalyst, A; a 128-bit twin, `ownJvm`, `-XX:MaxVectorSize=16`): `fold`
  against `foldScalar` for the three operations and four widths, over 0 to 200 rows, with no nulls,
  random, alternating, all but one null, one mixed word between two full ones; the slots of dead
  rows filled with the value that would change the answer (0 for AND, all ones for OR and XOR).
  *Fails if a dead slot is read, or if the halves are folded short of the width.*
- **`GroupedBitOpsSuite`** (A): against a `HashMap` over 1, 2 and 100 groups. The case that fails
  without the null byte: the first value of a group under AND, whose buffer word is 0. And a group
  all of whose rows are dead, beside live groups: its null byte stays 1 and its word is not written;
  a second batch with a live row then stores that row's value.
- **`MomentOpsSuite`** (B): `add` and `addGrouped` against the five lines of section 2 item 3
  written out in the test, over random values from 1e-20 to 1e20, both zeros, infinities and NaN,
  in batches cut at every place.
- **`every bit function over every integer type`** (A, `ST/VarkaSecondFunctionsSuite.scala`), with
  null rates 0, 1 in 31 and 1, an all-null group, an empty input.
- **`a batch with no live row changes nothing`** (A): the three operations, ungrouped and grouped,
  with the batches all null, then live, then all null; every batch all null; and rows left out by a
  `FILTER` alone. An all-null input gives NULL. *Fails if `commit` stores the identity.*
- **`bool_and, every, bool_or, any and some`** (A): each name over a `BOOLEAN` column and over a
  comparison, ungrouped and grouped, all null and none: the plan has a `VarkaAggregateExec` and the
  answer is Spark's. *Fails if a name stops being replaced before the planner runs.*
- **`the seven names of the moments`** (B): over each argument type of section 2 item 6. Fails
  without the row, since the plan then has no Varka node.
- **`the moments keep the row order`** (B): 10,000 rows of mixed magnitude in one group, compared to
  the bit. *Fails for a fold with several accumulators.*
- **`a complete aggregate of a moment is split and answers alike`** (B): one partition, values with
  `avg` under 1e-300, one row, infinities. This is the test 815's 3.8 item 3 asks for. It compares
  the final answer and the merged buffer with Spark's.
- **`the seven neighbours decline by name`** (B): `skewness`, `kurtosis`, `regr_sxx`, and the four
  Pandas classes through a hand-made plan.
- **NaN.** The oracle compares a `DOUBLE` field as equal where both are NaN, because which payload
  an operation keeps is the JIT's choice in Spark too (`VARKA-816.md` 5). Look for it first (`grep
  -n isNaN ST/VarkaAggregateOracle.scala`); if 816 B put it elsewhere, use that; if there is none,
  add it for the fields of `VarkaDoubleSumFunction` and `VarkaMomentFunction` alone. `min` and `max`
  keep comparing payloads.
- **`the aggregate census`** (814): every legal cell of the fifteen names is `fused`, but for the
  moments over `DECIMAL(25,2)` and `DECIMAL(38,6)`.

## 6. The measurement

`VarkaAggregateFunctionsBenchmark` (816 B) gains five sections over its table, Spark and Varka:
`stddev(DOUBLE)`, `var_pop(INT)`, `bit_xor(BIGINT)` and `bit_and(INT)`, ungrouped; `stddev(DOUBLE)`
by a key of 16 values. Dispatch at both widths as `VARKA-813.md` 6 says, with this class. The
control is the `sum(DOUBLE)` section, which this row does not touch.

**The rules.**

1. A section where Varka is slower than Spark, by best times, is run again as a pair
   (`sql/varka/skills/benchmarking.md`, "Start here", point 4). If the pair confirms it, the
   function's arm declines that shape and the census names the reason: G6 allows no shape slower.
2. If `bit_and(INT)`, whose column has 1 null in 31 and so mostly mixed words, is slower than Spark,
   the masked form of `LongRangeOps` is added to `BitFoldOps` for the mixed words, before rule 1
   applies. Else it is not built.

### 6.1 Predictions, registered before the run

1. Every section beats Spark, because Varka builds and reads no row. No size is predicted.
2. `stddev(DOUBLE)` is the slowest of Varka's ungrouped sections: a division a row in a chain.
3. `bit_xor(BIGINT)` costs what `sum(BIGINT)` in legacy mode does, within the spread, on a column
   with no nulls.

## 7. Risks

1. *`stddev` gains little.* Expected, and it is no reason to drop it: section 1.
2. *Row 366 is not built when this row is.* Then the two decimal cells keep a rule naming row 366,
   and that row's pull request removes the rule when they fuse. The script of 814 refuses a rule
   that names a row which is Done, so the cells cannot be forgotten.
3. *C2 does not hoist `switch (width)` out of `foldScalar`'s loop.* It is the reference and serves
   mixed words; rule 2 of section 6 covers it.

## 8. Sequencing

Two pull requests, which **may run side by side**: they share the `permits` line, the planner's
`switch` and the benchmark class, a few lines each. The premises of both: `ls
sql/core/src/main/java/org/apache/spark/sql/execution/VarkaKeyedGroups.java`; `git grep -n "Average"
-- sql/core/src/main/java/org/apache/spark/sql/execution/VarkaAggregatePlanner.java` finds 816's
arms. If one fails, stop and tell the lead.

Commands: `build/sbt 'catalyst/testOnly *BitFoldOps* *GroupedBitOps* *MomentOps*'`, then `build/sbt
'sql/testOnly *VarkaSecondFunctions* *VarkaAggregate*'`. Each part ends with
`VARKA_AGGREGATES_REGEN=true build/sbt 'sql/testOnly *VarkaAggregateCensusSuite'`, the removal of
the curated rules no cell needs, and `python3 dev/varka_aggregate_census.py --check`. If the
grouping switch of `VARKA-818.md` 3.7 is still off by default, the suites set it to true as 818's
do.

### 8.1 Part A: bits and booleans

**Title:** `[VARKA-822] Fold bit_and, bit_or and bit_xor in lanes`
**Branch:** `varka-822a-bit-functions` from `master` after 816b, 818c merged
**Size:** about 600 counted lines: 240 of code, 330 of tests, 30 of the benchmark.

1. `VarkaBitOp`, `BitFoldOps` with the scalar form first, `GroupedBitOps`, their suites and the
   twin.
2. `VarkaBitFunction` and the planner's three arms; the first two query tests.
3. The `bool_*` test. Before it, look at the probe: if the five names' `BOOLEAN` cells read `fused`
   already, 816 C and 818 C did it and only the test is owed. If they read `declined`, stop and tell
   the lead with the reason: the gap is in the `BOOLEAN` arm of `VarkaExtremeFunction`.
4. The two benchmark sections of `bit_*`.

### 8.2 Part B: the moments

**Title:** `[VARKA-822] Fuse stddev and variance in Spark's row order`
**Branch:** `varka-822b-moments` from `master` after 818b merged
**Size:** about 500 counted lines: 180 of code, 290 of tests, 30 of the benchmark.

1. `MomentOps` and its suite.
2. `VarkaMomentFunction`, the planner's four arms, the NaN rule of the oracle if it is missing.
3. The query tests; the three benchmark sections; the curated rule
   `StddevSamp,StddevPop,VarianceSamp,VariancePop | DECIMAL(25,2),DECIMAL(38,6) | * | 366 | the cast
   to DOUBLE`, in one line, if row 366 is open.

The later of the two dispatches the benchmark and writes section 9.

## 9. Outcome

Not started.
