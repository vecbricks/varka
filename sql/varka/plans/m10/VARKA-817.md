# VARKA-817: Sums, averages, min and max of wide decimals

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md` (`EJ`, `ES`, `CG`, `ST`), whose sections 3.2 to 3.8 are the interfaces used
here, and the bound is `VARKA-816.md` 2.1.

## 1. Where this came from

Every decimal buffer of the target queries is wider than 18 digits (`m10/PLAN.md` 2.1): q6 sums a
(31, 4) product into (38, 4), and q1 sums into (25, 2), (38, 4) and (38, 6). So q6 runs whole only
after this row, and q1 only after it and rows 818 to 820. The products are ready: `x * y` at (15, 2)
over 2 million rows takes 24 ms against Spark's 398
(`VarkaDecimalBaselineBenchmark-jdk25-runner-epyc7763-results.txt`).

## 2. The admission check, done

### 2.1 Two answers in Spark, read from the code and run on a release

A decimal sum adds with no check (`DecimalAddNoOverflowCheck`, `Sum.scala`, `add`; `Average.scala`,
`add`). What happens past 38 digits depends on where the buffer is:

- **Written.** `UnsafeRow.setDecimal` nulls a value that does not fit its precision
  (`UnsafeRow.java:271`). Null plus a value is null, so it stays null.
- **Held.** Whole-stage code with no keys keeps a Java `Decimal` (`AggregateCodegenSupport.scala`,
  `createAggBufVars`), whose `+` goes to an unbounded `BigDecimal` past a long. `UnsafeRowWriter
  .write` (:189-215) checks it once, when the partial row is made.

**Run on the released Spark 4.3.0, not on master** (27 December 2026,
`sql/varka/plans/m10/results/VARKA-817-spark-4.3.0-decimal-sums.txt`, with the program). The rows
9e37, 9e37, -9e37, -9e37 of `DECIMAL(38, 0)`, in one partition with no keys:

| whole-stage code, `factoryMode` | `sum` | `avg` |
| :--- | :--- | :--- |
| on, `FALLBACK` (the defaults) | 0, ANSI or not | 0.0000, ANSI or not |
| on, `NO_CODEGEN` | null; ANSI: `ARITHMETIC_OVERFLOW` | the same |
| off, either | null; ANSI: `ARITHMETIC_OVERFLOW` | the same |

That is what the code says. `NO_CODEGEN` needs nothing special: `WholeStageCodegenExec.compiles`
(:622) reads it, so the planner picks `WRITTEN` there. **Varka gives the answer of the compiled
stage, Spark's default.** The grouped paths were not run, and nothing was run on master: part A does
both. The row is planned for the result above; section 3.7 says what changes if master gives
another.

### 2.2 What each form asks of a kernel

**Held needs no bound.** The held sum is the exact sum, checked once at the end, so any order is
right. It needs room: 38 digits are under 2^127, and 2^63 rows of them are under 2^190. So three
words hold every partition, and `VarkaBufferForm.HELD` has three words (`VARKA-815.md` 3.3). **This
is q6's form**, so q6 pays for no bound.

**Written needs the bound**, `VARKA-816.md` 2.1, with `U = 10^P - 1`, `L = -U` and `P` the buffer's
precision. Where it holds, no running sum leaves `P` digits in any order. Ungrouped sums are written
only with whole-stage code off; grouped ones always are, so rows 818 and 819 live on this path.

- **The guard.** With `p <= 28` the buffer has ten digits more, so while `rowsBefore + rows <=
  10^10` no pass is needed: the magnitude is at most `10^10 * (10^p - 1) = 10^(p + 10) - 10^10`,
  which is under `U`.
- **Past it, and for `p > 28`,** the batch gives its least and greatest *high word*, `a` and `b`. A
  value with high word `h` lies in `[h * 2^64, h * 2^64 + 2^64 - 1]`, so `m = min(0, a * 2^64)` and
  `M = max(0, b * 2^64 + 2^64 - 1)`. For q6's data the product has 9 digits, so `b` is 0 and `M` is
  `2^64 - 1`: ten thousand rows of it are 24 digits, far from 38.

### 2.3 Adding in lanes

An Arrow decimal is 16 bytes, low word first, at every precision. A vector of longs holds low and
high words by turns.

**To 18 digits**, the low word is the value. The high words are masked off with an AND, and the sum
of `n` rows cannot wrap while `n <= N = floor((2^63 - 1) / (10^p - 1))`, whichever lanes they are
in: 9,223 rows at 15 digits and 9 at 18. After `N` rows the lanes are folded into the state. The
item was proven in a spike, `sql/varka/proofs/decimal_sum_chunk.smt2`, written by
`dev/varka_sum_chunk_proof.py`; `m10/SCOPE.md` item 168 says the row that builds the sums may take
it over. This row does.

**Above 18 digits**, a high word is up to about 5.4 * 10^18, so two rows can wrap a lane of high
words. A carry a row would need an unsigned compare each, which AVX2 lacks for longs, and would
still wrap. So the carry is taken once a batch. Flip the sign bit of each high word, which makes it
unsigned, and add each word's two halves of 32 bits apart:

```
x  = v XOR (0, 2^63, 0, 2^63, ..)       x = x AND live
lowHalves  += x AND 0xFFFFFFFF          highHalves += x >>> 32
sum = L0 + 2^32 * L1 + 2^64 * H0 + 2^96 * H1 - n * 2^127
```

`L0`, `L1` are the even lanes' totals, `H0`, `H1` the odd ones', `n` the live rows. Each total is at
most `rows * (2^32 - 1)`, under 2^63 for any batch. Five instructions a vector, no compare, no
carry. A dead row is zeroed with its flipped bit, so it adds nothing and is not in `n`. **Checked
now:** the formula against Python's integers on 20,000 random batches of 0 to 40 values of up to 38
digits, both signs: equal each time.

`m10/PLAN.md` 2.4 says "added as two words with a carry". This is that sum with the carry at the end
of the batch, and it is right for both forms, since it loses no bit.

### 2.4 What a complete aggregate changes

`VARKA-815.md` 3.8 names both cases. For an ungrouped, held sum in a complete aggregate under ANSI,
the partial node must raise Spark's own error. For an ungrouped, held average with a capped sum type
(`p > 28`) in a complete aggregate, the plan declines. No target query has the second.

## 3. The design

### 3.1 The state

`EJ/VarkaDecimalState.java`: 192-bit signed arithmetic over three longs, scalar, once a batch or a
chunk: `add(long[] s, long lo, long mid, long hi)`, `addLong`, `holds(..)` for the bound,
`fits(long[] s, int precision)`, and to and from `BigInteger` for the row view. The words live in
`VarkaAggregateBuffers`: three a group in `HELD`, two in `WRITTEN`, one for `P <= 18`, which only
`min` and `max` have: a sum or an average whose buffer is that narrow is one the optimizer has
turned into longs, and with its rule off the planner declines it. `VarkaBufferRow.getDecimal` gives
a `Decimal` of any size, as Spark's variable would hold.

### 3.2 The folds

`CG/varka/DecimalSumOps.java`, the shape of `LongRangeOps`: a scalar reference, a form with no
nulls, a form under a bitmap; each row's bit is spread over its two lanes.

- `sumLowWords(long data, @Nullable MemorySegment live, int rows, int precision, long[] out)`: 2.3's
  first way. `CHUNK[p]` is a constant table the proof file reads. `out` is a 128-bit total.
- `sumWords(long data, live, int rows, int count, long[] out)`: the second way, three words out.
- `highRange(long data, live, int rows, long[] out)`: the least and greatest high word.

`sumLowWords` serves arguments to 18 digits, `sumWords` the rest. `DEFAULT_*` forms are constants,
as in `LongRangeOps`.

### 3.3 The function

`EJ/VarkaDecimalSumFunction.java`, a record in 815's sealed list: `(int input, int mask, int
argumentPrecision, int bufferPrecision, boolean average, VarkaBufferForm form)`. Fields: `sum` and
`isEmpty` for a sum, `sum` and `count` for an average. Order FREE. Splittable where
`argumentPrecision <= 28` and the form is `WRITTEN`.

`prepare`: no live row, true; a `WRITTEN` buffer that is null after an overflow, true, and `commit`
only clears `isEmpty` or adds to the count; `HELD`, or within the guard, fold and true; else
`highRange` and the bound, false if it fails (`STATUS_SUM_BOUND`); fold. `commit` adds the batch to
the state. In `WRITTEN` the result fits by the bound, so it is stored with no check; a Java `assert`
says so in tests. If it fails, the evaluator wraps it as a commit error and the task fails
(`VARKA-815.md` 3.1); it is never answered by the fallback.

### 3.4 The output, and the error of a complete aggregate

The output projection reads the view and nulls a held sum that does not fit, by the same
`UnsafeRowWriter.write` Spark uses. For `completeOrigin`, `HELD` and ANSI, the iterator first
evaluates the `evaluateExpression` of each decimal `Sum` over the view and drops the result: that is
`CheckOverflowInSum` with its own query context, and it raises exactly what Spark raises. Without
the flag it is not evaluated.

### 3.5 `min` and `max`

`VarkaExtremeFunction` of row 816 gets decimals; the buffer has the argument's own type.

- To 18 digits: least and greatest of the even lanes, in `CG/varka/DecimalRangeOps.java`.
- Above: two passes. `highRange` finds the winning high word; then, over the live rows with that
  high word, the least or greatest low word as unsigned, by flipping its sign bit. Most batches have
  one high word throughout, so the second pass is a full one, and that is accepted.
- `commit` compares 128-bit values, strictly.

### 3.6 The planner

The arms `Sum`, `Average`, `Min` and `Max` over `DecimalType`. A bare column is forwarded as it lies
in the cache. It declines, with the reason: a negative scale; the average of 2.4. **At 128 bits it
adds no decline** (`m10/PLAN.md` 2.4). A bare column's sum runs there: B1 times the lane folds and
the scalar form at 128 bits too, the faster is the default at that width, and a loss against Spark
is listed with row 800 or this row as its owner. A *computed* decimal argument is an entry of a
projection (`VARKA-815.md` 2), which declines there already on x86 (`TWO_LANE_READ_REASON`,
`CG/VarkaDecimalCompiler.java:226`, VARKA-597), and the aggregate stays Spark's with it. That
decline stays as it is.

### 3.7 If part A finds something else

- **As 2.1 reads** - ungrouped with whole-stage code held, all else written: build as planned.
- **An ungrouped sum is null too, with whole-stage code on:** the form is always `WRITTEN`. The
  third word, 3.4 and the declined average go, and q6 pays for the bound.
- **A grouped sum keeps its value on some path** (a sort aggregate should, by the code, and Varka
  leaves those to Spark): that path's condition joins the planner's choice of form, and row 818's
  plan is told.
- **The answer changes from run to run:** stop. The lead asks the owner which one is the reference.

### 3.8 The proofs

1. **`decimal_sum_chunk.smt2` becomes rendered.** `VarkaProofFiles` writes it, with the checks the
   script has today and `DecimalSumOps.CHUNK` as its constants. `dev/varka_sum_chunk_proof.py` goes,
   with its line in `sql/varka/.agents/tools.md:155`. The first rendered file is compared with the
   old one: the same checks, the same verdicts.
2. **`wide_decimal_sum.smt2`**, new, integers and literal powers of two only, so linear:
   - *The halves*: with `lo = l0 + 2^32 * l1` and `hi + 2^63 = h0 + 2^32 * h1`, each half in
     `[0, 2^32 - 1]`, the row's term equals `hi * 2^64 + lo + 2^127`: the negation is unsat.
   - *No lane wraps*: `(2^31 - 1) * (2^32 - 1) <= 2^63 - 1`.
   - *Three words hold it*: 2^63 values of 38 digits are inside 192 bits signed, and two words do
     not hold them: unsat, and sat.
   - *The add of a batch*: the three-word add with its two carries equals the integer sum when that
     is in range. Its carries are Java's `Long.compareUnsigned`, which
     `java.smt2` gets if it has none, with a line in `java_check.smt2`.
   - *The high word's interval* of 2.2, for every `lo` in range.
   - *The guard*: at 10^10 rows the sum fits, for each `p` from 1 to 28; at `p = 29`, whose buffer
     is capped at 38 digits, it does not: sat.
3. **`sum_bound.smt2`** of row 816 gets the ranges `+-(10^P - 1)` for `P` from 11 to 38. The step is
   the same.

Planted checks, expected `sat`: a chunk one row longer; the halves without the flipped bit's `n *
2^127`; the bound with `b * 2^64` for the greatest value in place of `b * 2^64 + 2^64 - 1`.

### 3.9 What is deliberately unchanged

The products, the arguments' kernels and `DecimalWords`; Spark. An average still divides in Spark's
final aggregate. No kernel changes, so no op count is registered.

## 4. Files

| file | what | part |
|---|---|---|
| `ST/DecimalSumRunningOverflowSuite.scala` | the test on stock Spark | A |
| `sql/varka/plans/m10/results/VARKA-817-stock-sums.txt` | its table | A |
| `EJ/VarkaDecimalState.java`, `VarkaDecimalSumFunction.java` | 3.1, 3.3 | B2 |
| `CG/varka/DecimalSumOps.java` | 3.2 | B1 |
| `VarkaProofFiles.java`, `wide_decimal_sum.smt2`, `decimal_sum_chunk.smt2` | 3.8 | B1 |
| `EJ/VarkaAggregateIterator.java` | 3.4 | B2 |
| `EJ/VarkaDecimalSumFunction.java`, the planner | averages | C |
| `CG/varka/DecimalRangeOps.java`, `EJ/VarkaExtremeFunction.java` | 3.5 | D |
| the results of `VarkaTargetQueriesBenchmark` | q6 | E |

**Hand-kept lists:** row 814's curated rules for the decimal cells; `sql/varka/proofs/README.md` and
`sql/varka/.agents/tools.md`; `m10/SCOPE.md` item 168, a dated line that it was taken; `MAP.md`.

## 5. Tests, and what each is for

- **`DecimalSumRunningOverflowSuite`** (A; no Varka class in it, `SharedSparkSession`). Over 9e37,
  9e37, -9e37, -9e37 and over 9e37, 2e37, -3e37, each in one partition and in that order: `sum`,
  `try_sum`, `avg`, `try_avg`; ungrouped, and by a constant key and by a column key; whole-stage
  code on and off; `spark.sql.codegen .aggregate.map.twolevel.enabled` on and off; the merge of
  adjacent aggregates on and off; a sorted child, which makes a sort aggregate; ANSI on and off. It
  prints a table of value, null or error class, held to the committed file, so an upstream change of
  Spark shows itself.
- **`VarkaDecimalStateSuite`** (B2): `add`, `holds`, `fits` against `BigInteger`: corners of each
  word, 1,000,000 random cases.
- **`DecimalSumOpsSuite`** (B1): each form against `BigInteger` over 0 to 130 rows and over 9,223
  and 9,224 rows of the greatest 15-digit value, which fails if a chunk is one row too long; dead
  slots hold the greatest value; both signs; every `p` from 1 to 38.
- **`the sum that leaves and comes back`** (B2, `ST/VarkaDecimalSumSuite`): part A's rows, cut
  across batches at each place, whole-stage code on and off, a fallback on either side: Spark's
  partial rows each time. *It fails if the row view ignores the form*, and, in `WRITTEN`, if there
  is no bound.
- **`a complete sum past 38 digits raises Spark's error`** (B2): one partition, ANSI; the error
  class and the message's parameters are Spark's. Fails without 3.4.
- **`the guard at 10^10 rows`** (B2): `rowsBefore` preset by the hook.
- **`averages`** (C): `p` of 12, 18, 19, 28, 29 and 38, ungrouped; the last two in a complete
  aggregate decline with their reason and in a partial one run.
- **`min and max at every precision`** (D): values that differ in the low word alone, with a low
  word past 2^63, which fails for a signed compare.
- **`q6 runs whole`** (E): over `VarkaTargetData` at 100,000 orders: no Spark aggregate below the
  final one, 0 fallbacks, Spark's answer, ANSI on and off.

Every query test uses `VarkaAggregateOracle`. At 128 bits one test holds that the sum of a bare
decimal column runs, and that a computed argument declines with VARKA-597's reason.

## 6. The measurement

1. **The folds** (B1): `VarkaDecimalSumOpsBenchmark` in the catalyst tests, on the EPYC 7763, 10,000
   rows a call, both widths: the scalar form, `sumLowWords` at 15 digits, `sumWords` at 31,
   `highRange`, each with no nulls, 1 in 31 null, and 2% live, which is q6's filter.
2. **q6** (E): `VarkaTargetQueriesBenchmark` of row 813 again, whole, both widths. At 128 bits q6
   stays Spark's aggregate over Varka's filter, and the file says so.

### 6.1 Predictions, registered before the run

1. q6 takes under 250 ms in Varka over 6 million rows. The parts, from committed files: the product
   24 ms and a filter with a count 14 ms
   (`VarkaCountBenchmark-jdk25-runner-epyc7763-fused-count-results.txt`) for 2 million rows, so
   about 115 ms for 6 million, and the fold. The filter has three conditions and not one, so the
   bound is twice that.
2. `sumWords` costs less than half of the product's time a row.
3. *The product is computed for every row and the filter keeps about 2 in 100.* Spark computes it
   for the kept rows alone. So the arguments are the largest step of q6 in Varka.

*The rule on the third:* E reports the split from the ladder of row 813. If the arguments take more
than half of q6's time, that finding goes to the lead with a proposal, compacting the inputs of a
selective filter with `VarkaFilterEvaluator.filterCompact` before the arguments' kernel. It is not
built here: `m10/PLAN.md` 2.5 decides that nothing is compacted.

## 7. Risks

1. *Part A contradicts 2.1.* 3.7.
2. *Spark drops the compiled stage at run time.* Then its form is written and Varka's is held
   (`VARKA-815.md` 3.3). It shows only for a sum that leaves 38 digits and returns. Accepted and
   documented: the lead's default after advice, not the owner's own words. B2 says it in
   `docs/sql-varka.md`.
3. *Two planned proofs are slow.* Every check here is linear; a check over 10 s is split by
   precision.
4. *Row 818 needs a fold a group.* `sumWords` is ungrouped. Its halves work a group too, with an
   array of totals for each; 818's plan decides.

## 8. Sequencing

Six pull requests. **A can start before row 816, at once when the milestone opens**: it needs no
Varka code, and what it finds may change B2. B1 waits for 816A alone, B2 for A and B1. **C, D and E
may run side by side after B2**; D also waits for 816C. q6 has no average, so E does not wait for C.
**What a builder re-checks first**: that `VarkaBufferForm` and its two readers exist (815A1); that
`TWO_LANE_READ_REASON` still says what 3.6 quotes; milestone 9's row 680, whose gate times no
aggregate before row 824.

### 8.1 Part A: what stock Spark does

**Title:** `[VARKA-817] Pin what Spark does when a decimal sum leaves 38 digits`
**Branch:** `varka-817a-stock-decimal-sums` from `master`
**Size:** about 200 counted lines.

Write the suite, run it with the file's variable set, commit the table, and compare it with 3.7.
Write which line of 3.7 holds as a dated note under it. If it is not the first, the lead hears
before B2.

### 8.2 Part B1: the folds and their proofs

**Title:** `[VARKA-817] Add wide decimals in lanes with one carry a batch`
**Branch:** `varka-817b1-decimal-folds` from `master` after 816a merged
**Size:** about 650 counted lines: 250 of code, 200 of proof rendering, 200 of tests.

1. `DecimalSumOps` and `DecimalSumOpsSuite`, with its 128-bit twin (`ownJvm`, `MaxVectorSize=16`).
2. The proofs of 3.8: `VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly *VarkaProofFilesSuite'`,
   then `dev/varka_prove.sh wide_decimal_sum.smt2 decimal_sum_chunk.smt2 sum_bound.smt2`. Delete the
   script only after the rendered chunk file has the old one's checks and verdicts.
3. The benchmark of the folds. Dispatch it.

Nothing calls the folds yet, so this part does not wait for A.

### 8.3 Part B2: the sum in the node

**Title:** `[VARKA-817] Sum decimals of every precision in the aggregate node`
**Branch:** `varka-817b2-decimal-sums` from `master` after 817a, 817b1 merged
**Size:** about 600 counted lines: 300 of code, 300 of tests.

1. `VarkaDecimalState` and its suite.
2. `VarkaDecimalSumFunction` for sums, the planner's `Sum` arm with the declines of 3.6.
3. 3.4 in the iterator, the note of risk 2 in `docs/sql-varka.md`, then `VarkaDecimalSumSuite`:
   `build/sbt 'sql/testOnly *VarkaDecimalSum* *VarkaAggregate*'`.
4. Regenerate the aggregate census and remove the rules no cell needs.

### 8.4 Parts C and D: averages, and `min` and `max`

**Title:** `[VARKA-817] Average decimals in the aggregate node`
**Branch:** `varka-817c-decimal-averages` from `master` after 817b2 merged
**Size:** about 300 counted lines.

The `average` flag of the record, with its count; the planner's `Average` arm from 12 digits; the
decline of 2.4; the tests; the census. The same command as B2's.

**Title:** `[VARKA-817] Find min and max of decimals at every precision`
**Branch:** `varka-817d-decimal-min-max` from `master` after 817b2, 816c merged
**Size:** about 450 counted lines.

`DecimalRangeOps` with its suite and 128-bit twin; the decimal types in `VarkaExtremeFunction` and
the arms `Min` and `Max`; the tests; the census.

### 8.5 Part E: q6

**Title:** `[VARKA-817] Time TPC-H q6 whole in Varka`
**Branch:** `varka-817e-q6` from `master` after 817b2 merged
**Size:** about 150 counted lines and the results files.

The test of section 5, the two runs, section 9 with the split, the note to the lead under 6.1's
rule, and q6's line in row 813's `VARKA-813-queries.txt`, regenerated.

## 9. Outcome

Not started.
