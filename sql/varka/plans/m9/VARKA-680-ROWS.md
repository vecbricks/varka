# VARKA-680, the row handover: why a cheap projection loses to Spark, and the fix

A section of `VARKA-680.md` in a file of its own. Code was read at master `c17d85f4e7a`. Every
number is in `results/VARKA-680-rows.txt` unless another file is named. `CR` is
`sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaColumnarToRowExec.scala`, `RULE` is
`VarkaColumnarRule.scala` beside it.

## 1. Where this came from

The first run of the gate (52997580073, EPYC 9V45, 256 bits) called 46 of 112 projections slower
than Spark's row path and none of the 47 predicates that are timed there as kernels. A second run
(53004317245, same CPU model, its one slow predicate a planted one) called 38. G7 of `PLAN.md` says:
"No fused shape is slower than the row path on a measured host; a shape that would be declines
there."

**The answer.** The kernel is not the cost: about 1 ns a row. Varka then hands its columns over as
rows for 34 to 45 ns, about what Spark spends on reading the cache, computing and writing rows all
together. The copy itself is 15 of them; the rest is a chain of nested iterators. Writing the rows a
block at a time removes most of it, and beat Spark in all five shapes tried by the gate's method.

## 2. The admission check, done

### 2.1 Where the time goes

`date_add(d, 3)`, one nullable column, 1,000,000 rows, `rdd.count()` at the end as in the gate. The
steps are differences of arms timed in one JVM, rounded to 1 ns; the totals are in the results file.

| step, ns a row | Xeon 8370C | EPYC 7763 | EPYC 9V74 |
|---|---:|---:|---:|
| **Spark:** read the cache, write a row | 25 | 25 | 22 |
| **Spark:** compute, write a second row, buffer it, count | 18 | 16 | 13 |
| **Spark, all** | 42.6 | 41.2 | 35.1 |
| **Varka:** read the cache as batches (3 ms of it is the job) | 6 | 5 | 5 |
| **Varka:** the kernel and its output vector | 1 | 1 | 1 |
| **Varka:** Spark's `rowIterator`, a view of each row | 8 | 9 | 8 |
| **Varka:** `UnsafeProjection` copies the view | 15 | 15 | 14 |
| **Varka:** the node's iterators around it | 20 | 18 | 13 |
| **Varka, all** | 49.5 | 48.7 | 40.6 |

Runs on the fork, `MaxGekk/spark`: 53006349975 (Xeon 8370C) and 53014698730 (job 2 is the EPYC
7763, job 3 the 9V74; job 1, also a 9V74, read 48.9 for Varka). Varka's own total differs by up to
10 ns between JVMs of one machine and the steps before it by under 3, so the last step is the least
certain.

The iterators are `CR:368-423`: `flatMap` over the batches, a `CompletionIterator`, `map(toRow)`, a
`JIteratorWrapper` and `ColumnarBatch`'s own iterator. Each row passes `hasNext` and `next` of all
five. A profile (JFR, run 53006349975) finds 62 percent of the samples in those classes. The same
projection behind one flat iterator needs 29.7 on the Xeon in place of 49.5.

### 2.2 The premises, checked

1. **"The handover costs 20 ns a row or more, whatever the expression."** Right that it is large
   and that it does not follow the expression's arithmetic: the row node less the columns is 42, 42,
   43 and 44 ns on the Xeon for `date_add`, `CAST(l AS TIMESTAMP)`, `x / 3.0D` and `dayofweek`.
   **Wrong for decimals and for more columns.** It follows the output type and the count of
   columns: 80 ns for `coalesce(d9, d9s4)` and 130 for `CAST(l AS DECIMAL(38, 4))`, because
   the accessor builds a `BigDecimal`, and 78 for four plain columns on the 9V74.
2. **"The two floors."** They are not one for each side. The gate times one plan, `SELECT 1 AS v` on
   the Varka session, and prints its best and its median (`VarkaNeverSlowerBenchmark.java:457-458`).
   So 4.3 and 7.0 ms say how noisy an empty query is. Timed here on both sessions, Spark's read
   up to 2 ms higher, but it always ran first, so that is no evidence of a real difference.
3. **What decides a verdict is Spark's cost, not Varka's.** On the 9V45 Varka's times are nearly
   flat, 27.1 to 33.1 ms from the first decile to the eighth; the row path's go from 22.2 to 58.1.
   Under 26 ms on the row path, 39 of 40 projections are slow; at or over it, 7 of 72.
4. **Fixed costs are small.** With one batch of 10,000 rows Varka takes 4.5 ms and Spark 3.9: 0.6 ms
   a query, so 0.6 ns a row here. With batches of 1,000 rows the picture is the same.
5. **Predicates pass because of their query, not of a better node.** The gate times them as
   `SELECT d, d2, i ... WHERE`, so Spark reads three columns and more for every row, 62.7 ms at the
   median, while `VarkaFilterColumnarToRowExec` copies only the selected rows, 24.4. It copies them
   one at a time too (`VarkaFilterExec.scala:628-660`). Under a generated consumer it is untimed.

### 2.3 Is the measurement fair?

- **To Spark, yes.** Same data, same Arrow cache, same JVM and options. Arrow's bounds and null
  checks are on for both; with them off `date_add` reads 36.5 against 43.8, so they are not the
  cause. One arm alone in its JVM reads 40.6 against 49.3: the shared JVM is not the cause either.
- **The loss is not a cold JVM.** The gate warms an arm for one second. Over 1,200 rounds (run
  53019478852) the last 800 of `date_add` read 28.3 on Spark and 32.4 on Varka on a Xeon 6975P, and
  35.2 and 39.7 on the 9V74. With one arm in the JVM both sides settle for longer and a third to a
  half of the first gap goes, but 4 to 5 ns stay.
- **It flatters Varka in one respect.** `rdd.count()` never reads a row, and it makes Spark write a
  row that a real query often does not. Under `SELECT max(v)` Spark's generated code reads the value
  directly: on the EPYC 7763 `date_add` takes 23.4 on Spark and 50.9 on Varka, more than twice.
  **The gate does not see this larger loss.**

### 2.4 What was known

`m3/VARKA-19.md` 5 and 6 found the flat floor of about 25 ns on the laptop and kept fusing: no
number at plan time tells winners from losers. `m10/SCOPE.md` item 13 names the two cures used below
and blames the accessors; its admission check was never run, and this is that check.
`m10/VARKA-823.md` plans the block writer for the aggregate node and leaves this node to item 13.

## 3. The design

### 3.1 The candidates

ns a row, EPYC 7763, run 53014698730 job 2. "4 columns" are two dates, a timestamp and a double.
The first group is read by `count`, the second by `max`.

| read by `count` | `date_add` | to `TIMESTAMP` | `dayofweek` | `coalesce(d9, d9s4)` | 4 columns |
|---|---:|---:|---:|---:|---:|
| Spark | 41.2 | 41.8 | 59.3 | 72.0 | 110.6 |
| Varka today | 48.7 | 50.7 | 50.2 | 102.4 | 102.1 |
| A. one flat iterator | 30.4 | 33.4 | 32.2 | 72.9 | 71.2 |
| **B. a block of rows at a time** | 26.6 | 21.4 | 19.2 | 25.2 | 32.0 |
| C. Spark's generated transition | 38.1 | 39.1 | 38.5 | 82.0 | 79.0 |

| read by `max` | `date_add` | to `TIMESTAMP` | `dayofweek` | `coalesce(d9, d9s4)` | 4 columns |
|---|---:|---:|---:|---:|---:|
| Spark | 23.4 | 23.7 | 39.6 | 50.5 | 86.1 |
| Varka today | 50.9 | 52.8 | 52.6 | 107.3 | 111.2 |
| A | 33.4 | 36.8 | 35.0 | 83.2 | 81.2 |
| B | 29.4 | 23.8 | 21.7 | 32.9 | 42.9 |
| **C** | 18.6 | 19.7 | 18.1 | 45.5 | 55.7 |

| candidate | gain | of the 46 slow | size, counted lines |
|---|---|---|---|
| A. flat iterator | 17 to 31 ns | about 44; the decimals stay | 150 |
| B. block writer | 22 to 77 ns | all, if the wide decimal is written too | 550 |
| C. generated transition | 32 to 62 ns under `max` | 18 to 38, by a 20 to 25 percent cut | 400 |
| D. a kernel that writes rows | at most what B leaves, 13 to 22 ns | all | over 2000 |
| E. decline cheap projections | to 1.0X at best | those on a list | 300 |

"Of the 46 slow" is a projection onto the 9V45, where the probe has not run: a cut of 30 percent of
Varka's time leaves 2 of the 112 slow, both decimals, and 35 percent leaves none. B cut 45 to 75
percent on the 7763 and A 29 to 38.

In the smaller JVMs of run 53019478852, with four arms in place of fourteen, B does better: under
`max` it reads 12.3, 13.7 and 22.7 on the Xeon 6975P for the first, second and fourth shape, where
Spark reads 16.8, 18.4 and 38.5 and C 13.6, 15.1 and 36.4. The 9V74 says the same.

**Recommended: B, and C only if the gate still finds a loss under `max` after it.** B wins in all
five shapes under `count` on every CPU tried and changes no plan. Under `max` its cheapest shapes
win or lose by what else the JVM has run, where C won in every shape but the wide decimal (3.3). A
is part of B. E is refused: it needs Spark's cost at plan time, which nothing gives (the weights of
`VarkaPartialDecline` count operators, `VarkaEmitCost` predicts a method's bytes, and both
`date_add`, which loses, and `dayofweek`, which wins, are one), and it gives away gains of 1.5X and
more that B gets from the same shapes.

### 3.2 Part R1: the block writer

- `VarkaBlockRowWriter.java`, beside `CR`: from a batch of Arrow vectors it writes up to 32 KB of
  `UnsafeRow`s into one reused `byte[]`, one column down the block at a time, reading the data and
  validity buffers by address. One reused `UnsafeRow` is pointed at each. It is the layout of
  `m10/VARKA-823.md` 3.1 and 3.2; the block size is that plan's choice, not measured.
- One loop for each width: 1 bit, 1, 2, 4, 8 bytes, the low 8 of a decimal's 16, and all 16 for a
  decimal over 18 digits, by 823's formula. A narrow value leaves the rest of its word 0 and a
  null's word is 0 (`UnsafeRowWriter.java:144-181`), **except a null decimal over 18 digits**, whose
  word keeps the slot's offset, `slot << 32`, over 16 zero bytes (`:197-223`). Rows are compared and
  hashed by bytes, so each of these matters.
- `CR` returns one iterator that holds the batch, the block and the position, in place of the five.
  It releases a batch when its last row has been *written*; the task listener still closes the rest.
  The mixed projection and the fallback keep their projections and use the same flat iterator
  (since row 914 the writer serves mixed projections too, but for those section 11 names).
- **A row lives until the next `next()`**, as today; a consumer that keeps one copies it. So only
  `next()` fills the block, never `hasNext()`, which a consumer may call while it reads the last
  row.
- A type without a loop, or a big-endian host, takes the projection behind the flat iterator.

### 3.3 Part R2: generated consumers, if prediction 3 of 6.1 leaves a loss

`RULE:134` turns every `ColumnarToRowExec(VarkaProjectExec)` into the row node, bottom-up, so it
cannot see the parent there. R2 adds a second pass after it that matches from the parent: a node
that `CollapseCodegenStages` will generate code for (`WholeStageCodegenExec.scala:1227-1242`: its
own `supportCodegen`, no expression without generated code, not too many fields; that test becomes
visible to the rule rather than copied). Under such a parent a row node goes back to
`ColumnarToRowExec` over its `columnarSibling`, joins the parent's stage, and no row is written.

- An exchange or a sink is no such parent, so under adaptive execution the root of a stage keeps the
  row node and R1. If the test errs, the answers are the same and the cost is candidate C's.
- The batch lives until the next one is pulled, and the generated loop pulls after its last row,
  which is what Spark's own readers rely on.
- Kept as row nodes: a mixed projection, whose residual entries are evaluated at the row, and an
  output decimal over 18 digits, where C read 78.3 against Spark's 36.6 on the Xeon.
- The price: a batch the kernel declines is projected into columns and read back. R2 measures it.

### 3.4 Part R3: the gate sees it

A second pair of arms for each projection and each predicate, under `max(v)`, or `bit_xor(hash(v))`
where `max` has no such type, so that a loss under a generated consumer cannot hide. The list
`never-slower.tsv` holds one line for each width and shape, so it gets a column for the consumer.

### 3.5 What is deliberately unchanged

The filter's row node, until R3 has timed it under `max`; `VarkaProjectExec`; the aggregate's writer
(row 823), which should share R1's loops when it is built; every emitted kernel.

## 4. Files

| file | what |
|---|---|
| `VarkaBlockRowWriter.java`, new, and its suite | R1: the loops |
| `CR` | R1: the flat iterator, the writer where the types allow |
| `RULE`, `WholeStageCodegenExec.scala` (visibility), `VarkaColumnarToRowExecSuite` | R2 |
| `VarkaDifferentialSuite`, `VarkaSqlBenchmarkBase` and about 17 more that match the node | R2 |
| `VarkaNeverSlowerBenchmark.java`, `dev/varka_never_slower.py` | R3 |

## 5. Tests, and what each is for

- Each output type, nulls none, some and all, 1 to 65 columns, batches of 0, 1 and one row over a
  block: the bytes equal those of `UnsafeProjection`. Catches a dirty upper half or null word.
- Wide decimals at the powers of two, their neighbours and both signs: the shortest big-endian form.
- A consumer that stops early, a kernel that fails in the second batch, a task that is killed: no
  vector is left open. Catches a release tied to the last row *read*.
- The last row of a block and of a batch, read again after `hasNext()`: catches a fill in `hasNext`.
- `collect`, a sort, a shuffle and a join over the node: catches a consumer that kept a row.
- R2: the plan under a generated and under another parent, with adaptive execution on and off, and
  the answers of both; a declined batch in the middle of a partition.

## 6. The measurement

The gate at 256 and 128 bits before and after, with R3's arms first, so that the loss under `max` is
on record. `VarkaThroughputBenchmark`'s row-consumer sections on one CPU model, before and after.

### 6.1 Predictions, registered before the run

1. R1: no projection in the gate's shard 0 is slow at 256 bits, on any CPU of section 2.
2. R1: one fixed-width column takes under 28 ns on the EPYC 7763 where it takes 49 to 51 today.
3. R1 alone: under `max` no shape is slower than Spark by more than the gate's band, except a few of
   the cheapest one-column shapes on the EPYC 7763. If there are none, R2 is dropped.
4. R2: under `max` every shape of 3.1 is faster than Spark.

## 7. Risks

1. B is unstable at both widths: on the EPYC 7763 the 8-byte cast differs by 9 ns between JVMs, and
   `date_add` is steadily at the slow end. The cause is unknown; R1 reads the compiled loops of both
   widths before it is benchmarked. The slow readings still beat Spark under `count`.
2. *Guesses, not measured:* the wide decimal in R1 (the copy costs over 100 ns today, and shifts
   should cost a few); mixed projections; 128 and 512 bits; more than four columns.
3. 32 KB more a task. One array, reused.

## 8. Sequencing

Part R1 is row 871; parts R2 and R3 are row 872; the writer for plain columns is row 914. This file
is the plan of the three.

1. The slow projections go on `never-slower.tsv` with R1's row as their owner, so that the gate can
   fail on a new loser meanwhile (`VARKA-680.md` 3.3). They have one cause and need one row.
2. R3's arms, whose losses R2's row owns, and a run of the gate. Then R1 and the gate's run again.
3. R2, only after that run, since prediction 3 may drop it. Each part is one pull request.
4. Row 914, the writer for plain columns (section 11), which a later run of the gate asked for.

## 9. Outcome

*R1, 31 December 2026: written, not measured.* It is 3.2 with one addition. A script's writer thread
can read on after its task freed the batch, and the writer reads by address, so the node uses the
task's memory only under `VarkaBatchLedger.whileOpen`, which the end of the task waits for. After it
the rest of a kernel batch is an error, and a new batch takes the row path, as in Spark.
The wide decimal's shifts are proved in `proofs/wide_decimal_row.smt2`.

## 10. The owner's decisions

*Answered on 31 December 2026, (a) to each:* rows 871 and 872 are milestone 9's (1), the slow shapes
stay fused and listed, an exception to G7 until the writer is in (2), and the gate judges `max` (3).

1. **Which row owns this?** (a) New rows in milestone 9 for R1 and R2, because G7 cannot hold
   without them; (b) milestone 10's SCOPE item 13, with the slow projections listed until then.
   *Recommended: (a).* **Decided: (a).**
2. **Until R1 is in, do the slow shapes stay fused?** G7 says a slower shape declines. (a) They stay
   fused and listed; (b) a decline by a list, taken out again by R1. *Recommended: (a)*: (b) is 300
   lines to be removed, and the count of losers changed by 8 between two runs. **Decided: (a).**
3. **Does the gate also judge `max`?** (a) Yes, R3; (b) no, a row consumer stays `count`.
   *Recommended: (a)*, though more rows fail until R1 is in. **Decided: (a).**

## 11. Row 914: the writer for a projection with plain columns

`SELECT d, date_add(d, 3)` has a plain column beside a computed one. R1 left it on the merge: for
each row a joined view of the input and of the kernel's batch, copied by `UnsafeProjection`.

**The admission check.** The gate's run 53216909286 on 2 January 2027, EPYC 7763 at 256 bits, on
a tree with R1. A ratio is the row path's time over Varka's, a median of three JVMs; under 1 is
slower.

| projection | `count` | `max` |
|---|---:|---:|
| `d`, `date_add(d, 3)` | 0.744 | 0.427 |
| its twin, `date_sub(d, 3)`, `date_add(d, 3)` | 2.161 | 1.183 |
| `d`, `i`, `date_add(d, 3)`, `i + 1` | 0.704 | 0.482 |
| `d9s4`, `date_add(d, 3)` | 1.146 | 0.747 |

The rule was written before the run: build it if a mixed projection is slow by the gate under a
consumer where its all-computed twin is not. The first pair says so under both consumers. The
four-column twin was not read by that run.

**What is built.** The writer takes a column for each field. It is a kernel's column, by its number
among all kernels' columns, or the input's own vector. So several kernels' columns, which are not in
the projection's order, need no merge either; no run has timed those.

- **Which plain column.** Nothing else checks one that no kernel reads. Each batch asks whether it
  is an Arrow vector of the class a kernel writes the type to, with room for the batch's rows, and
  for a decimal of 128 bits at the type's scale. If not, that batch takes the merge, and still counts as served.
- **Its memory.** The scan owns the vector and frees it at the end of the task, which waits for
  `VarkaBatchLedger.whileOpen`; the writer fills blocks only inside it. The next input batch is
  asked for only once the last row of this one is written.
- **What keeps the merge.** An entry evaluated at the row, a string, a nanosecond timestamp, and a
  plain decimal from any scan but Spark's Arrow cache. Spark raises on a value out of the decimal's
  range when it reads such a scan's row, and the writer copies the bytes unchecked.

**Predictions, registered before the run.** On the EPYC 7763 at 256 bits:

1. No mixed composition is slow under `count`, and each ratio there is over 1.3.
2. Under `max` each ratio rises by half or more. Whether all three pass is open: the twin itself
   passes at only 1.183, with a band of 0.104, and the row path does less work for a plain column.
3. A projection with no plain column is as fast as before, within the gate's band.

If 2 leaves a loss, part R2 should take these projections too: `VarkaProjectExec` forwards a plain
column without a copy.

*Outcome, 2 January 2027: written, not measured, and not compiled on the laptop.*
