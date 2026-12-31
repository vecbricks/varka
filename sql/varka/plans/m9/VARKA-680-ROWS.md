# VARKA-680, the row handover: why a cheap projection loses to Spark, and the fix

A section of `VARKA-680.md` in a file of its own. Code was read at master `c17d85f4e7a`. Every
number is in `results/VARKA-680-rows.txt` unless another file is named. `CR` is
`sql/core/src/main/scala/org/apache/spark/sql/execution/VarkaColumnarToRowExec.scala`, `RULE` is
`VarkaColumnarRule.scala` beside it.

## 1. Where this came from

The first run of the gate (52997580073, EPYC 9V45, 256 bits) called 46 of 112 projections slower
than Spark's row path and none of the 47 predicates that are timed there as kernels. A second run
(53004317245, same CPU model, its one slow predicate a planted one) called 38. G7 of `PLAN.md` asks that no fused shape be slower.

**The answer.** The kernel is not the cost: about 1 ns a row. Varka then hands its columns over as
rows for 34 to 45 ns, about what Spark spends on reading the cache, computing and writing rows all
together. Of that, 20 to 28 ns are a chain of nested iterators, not the copy. Writing the rows a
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

Runs 53006349975 (Xeon) and 53014698730 (job 2 is the EPYC 7763, job 3 the 9V74; job 1, also a
9V74, read 48.9 for Varka). Varka's own total differs by up to 10 ns between JVMs of one
machine; the steps before it differ by under 3. That is why the last step is the least certain.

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
5. **Predicates pass** because their node reads rows by the selection bitmap and copies no output
   column (`VarkaFilterColumnarToRowExec`), and because Spark's side pays for the same rows.

### 2.3 Is the measurement fair?

- **To Spark, yes.** Same data, same Arrow cache, same JVM and options. Arrow's bounds and null
  checks are on for both; with them off `date_add` reads 36.5 against 43.8, so they are not the
  cause. One arm alone in its JVM reads 40.6 against 49.3: the shared JVM is not the cause either.
- **It flatters Varka in one respect.** `rdd.count()` never reads a row, and it makes Spark write a
  row that a real query often does not. Under `SELECT max(v)` Spark's generated code reads the value
  directly: on the EPYC 7763 `date_add` takes 23.4 on Spark and 50.9 on Varka, more than twice.
  **The gate does not see this larger loss.**

### 2.4 What was known

`m3/VARKA-19.md` 5 and 6 found the flat floor of about 25 ns on the laptop and kept fusing: no
number at plan time tells winners from losers. `m10/SCOPE.md` item 13 names the two cures used below
and guessed that the accessors carry the cost; its admission check was never run, and this is
that check. `m10/VARKA-823.md` plans the block writer for the aggregate node, and
leaves this node to item 13.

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
| C. generated transition | 32 to 62 ns under `max` | 18 to 38, by a 20 to 25 percent cut | 250 |
| D. a kernel that writes rows | at most what B leaves, 13 to 20 ns | all | over 2000 |
| E. decline cheap projections | to 1.0X at best | those on a list | 300 |

"Of the 46 slow" is a projection onto the 9V45, where the probe has not run: a cut of 30 percent of
Varka's time leaves 2 of the 112 slow, both decimals, and 35 percent leaves none. B cut 45 to 75
percent on the 7763 and A 29 to 38.

**Recommended: B first, then C where the consumer is generated code.** B is the only one that wins
in all five shapes under `count`, and changes no plan. C is the only one that wins in all five under
`max`. A is part of B. E is refused: it needs Spark's cost at plan time, which nothing gives (the
weights of `VarkaPartialDecline` count operators, and both `date_add`, which loses, and `dayofweek`,
which wins, are one), and it gives away gains of 1.5X and more that B gets from the same shapes.

### 3.2 Part R1: the block writer

- `VarkaBlockRowWriter.java`, beside `CR`: from a batch of Arrow vectors it writes up to 32 KB of
  `UnsafeRow`s into one reused `byte[]`, one column down the block at a time, reading the data and
  validity buffers by address. One reused `UnsafeRow` is pointed at each. It is the layout of
  `m10/VARKA-823.md` 3.1 and 3.2; the block size is that plan's choice, not measured.
- One loop for each width: 1 bit, 1, 2, 4, 8 bytes, the low 8 of a decimal's 16, and all 16 for a
  decimal over 18 digits, by 823's formula. A null's word is 0, and a narrow value leaves the rest
  of its word 0, as `UnsafeRowWriter.java:144-181` does: rows are compared and hashed by bytes.
- `CR` returns one iterator that holds the batch, the block and the position, in place of the five.
  It releases a batch when its last row has been *written*; the task listener still closes the rest.
  The mixed projection and the fallback keep their projections and use the same flat iterator.
- **A row lives until the next one is asked for**, as today; a consumer that keeps one copies it.
- A type without a loop, or a big-endian host, takes the projection behind the flat iterator.

### 3.3 Part R2: generated consumers

`RULE:134` turns every `ColumnarToRowExec(VarkaProjectExec)` into the row node. Where every entry of
the projection fuses and the parent will be generated code, it leaves the pair as it is; Spark's
transition then joins the parent's stage and no row is written. The batch lives until the next one
is pulled, and the generated loop pulls after its last row, which is what Spark's own readers rely
on. Exceptions that keep the row node with R1: a mixed projection (its residual entries are evaluated at
the row, `CR` `mergeProjection`), and an output decimal over 18 digits, where C read 78.3 against
Spark's 36.6 on the Xeon. The price: a batch the kernel declines is projected into columns and
read back, which the row node avoids; R2 measures it.

### 3.4 Part R3: the gate sees it

A second pair of arms for each projection, under `max(v)` or `bit_xor(hash(v))` where `max` has no
such type, so that a loss under a generated consumer cannot hide.

### 3.5 What is deliberately unchanged

Predicates and their row node; `VarkaProjectExec`; the aggregate's writer (row 823), which should
share R1's loops when it is built; every emitted kernel.

## 4. Files

| file | what |
|---|---|
| `VarkaBlockRowWriter.java`, new, and its suite | R1: the loops |
| `CR` | R1: the flat iterator, the writer where the types allow |
| `RULE`, `VarkaColumnarToRowExecSuite` | R2 |
| `VarkaNeverSlowerBenchmark.java`, `dev/varka_never_slower.py` | R3 |

## 5. Tests, and what each is for

- Each output type, nulls none, some and all, 1 to 65 columns, batches of 0, 1 and one row over a
  block: the bytes equal those of `UnsafeProjection`. Catches a dirty upper half or null word.
- Wide decimals at the powers of two, their neighbours and both signs: the shortest big-endian form.
- A consumer that stops early, a kernel that fails in the second batch, a task that is killed: no
  vector is left open. Catches a release tied to the last row *read*.
- `collect`, a sort, a shuffle and a join over the node: catches a consumer that kept a row.
- R2: the plan under a generated and under another parent, with adaptive execution on and off, and
  the answers of both; a declined batch in the middle of a partition.

## 6. The measurement

The gate at 256 and 128 bits before and after, with R3's arms first, so that the loss under `max` is
on record. `VarkaThroughputBenchmark`'s row-consumer sections on one CPU model, before and after.

### 6.1 Predictions, registered before the run

1. R1: no projection in the gate's shard 0 is slow at 256 bits, on any CPU of section 2.
2. R1: one fixed-width column takes under 28 ns on the EPYC 7763 where it takes 49 to 51 today.
3. R1 alone: under `max`, some one-column shapes stay slower than Spark. If none does,
   R2 is dropped.
4. R2: under `max` every shape of 3.1 is faster than Spark.

## 7. Risks

1. The 4-byte loop is sometimes slow: `date_add` takes 26.6 where the 8-byte cast takes 21.4, and
   JVMs differ by up to 9 ns. The cause is unknown; R1 reads the compiled loops before it is
   benchmarked. Even the slow reading beats Spark under `count`.
2. *Guesses, not measured:* the wide decimal in R1 (the copy costs over 100 ns today, and shifts
   should cost a few); mixed projections; 128 and 512 bits; more than four columns.
3. 32 KB more a task. One array, reused.

## 8. Sequencing

R3's arms, R1, the gate's run, then R2. R1 and R2 are each one pull request under 1000 lines and
need nothing from each other. No row of the gate's slow list should be filed before R1: the slow
projections have one cause.

## 9. The owner's decisions

1. **Which row owns this?** (a) New rows in milestone 9 for R1 and R2, because G7 cannot hold
   without them; (b) milestone 10's SCOPE item 13, with the slow projections listed until then.
   *Recommended: (a).* Default if unanswered: (a).
2. **Does the gate also judge `max`?** (a) Yes, R3; (b) no, a row consumer stays `count`.
   *Recommended: (a)*, though more rows fail until R2 is in.
