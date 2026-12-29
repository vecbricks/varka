# VARKA-819: The hash table over fixed-width keys

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`; `UM` is
`core/src/main/java/org/apache/spark/unsafe/map`. The key layout, the key store, the forms of a
partition's groups and the grouped folds are those of `VARKA-818.md` 3.1 to 3.8.

## 1. Where this came from

Row 818 groups by keys of a short range and sends any other key through a map keyed by rows, which
is right and slow. This row builds the table for them: T3 groups by two keys and T4 by three, one of
them a `DOUBLE`. Spark's hash aggregation costs 60.6 ns a row over randomized keys and 78.9 to 110.5
over several key types (`sql/core/benchmarks/AggregateBenchmark-jdk25-results.txt`). The row also
closes what 818 left open: memory that is refused, and a grouping that does not reduce its rows.

## 2. The admission check, done

1. **Two hashes in lanes exist already.** `VarkaHashCompiler` compiles Spark's `hash` and `xxhash64`
   into `HashStep` nodes. It is not used as it is, for three reasons read there: it declines a
   decimal over 18 digits and a `TIMESTAMP`, it has no strings, and it hashes a key's columns and
   not the packed words that the table compares. Its arithmetic is reused: Murmur3's mixing, whose
   32-bit multiply is native on AVX2, where a 64-bit one is seven instructions (`m8/VARKA-337.md` 2
   item 8).
2. **The probe lengths, checked now** (`results/VARKA-819-hash-probes.txt`): 17 key sets of 65,536
   keys, at half load with linear probing. One 64-bit multiply a word is not enough: over doubles
   the mean is above 13 probes, and over multiples of 2^48 nearly every key collides. One multiply a
   word and one more at the end, and Murmur3 over the two halves of each word, stay under 2 probes
   everywhere, against the 1.5 of random keys. Part A chooses between these two by time.
3. **An address and Spark's memory manager.** A kernel needs an address, and a page in on-heap mode
   is a Java array, which has none that stays. An `OFF_HEAP` request is granted nothing where
   `spark.memory.offHeap.size` is 0, the default. So the bytes stay native and only the *charge*
   goes to Spark (3.5).
4. **What Spark does on refusal.** `BytesToBytesMap.append` answers false (`UM/BytesToBytesMap.java
   :1036`) and the aggregation spills or passes through. While it builds, a call of `spill` for
   another consumer frees nothing (`:1147`); while it gives out rows, a destructive iterator writes
   its remaining pages to disk (`:508`).
5. **Spark has a pass-through of its own**, off by default: `spark.sql.execution.aggregate
   .adaptivePartialAggregation.enabled` (`SQLConf.scala:6116`), a check each 100,000 rows and a
   ratio of 1.05. Its ratio was chosen for Spark's map, so 3.6 has its own; the 100,000 is taken
   over.
6. **What the check rejected.** *The handover into Spark's map as a likely winner.* The remaining
   rows would go through Spark's row code, which takes 85.3 ns a row without whole-stage code
   against 51.1 with it (`sql/core/benchmarks/AggregateBenchmark-jdk25-results.txt`). Part A still
   measures it, as `m10/PLAN.md` 2.6 asks. *Reserving room for a whole batch of new groups:* near a
   limit it is refused while there is room.

*What still needs a run:* part A, first, with its rules in section 6.

## 3. The design

### 3.1 The table

`EJ/VarkaKeyTable.java`. Part A builds it alone; part B wraps it as `EJ/VarkaTableGroups.java`, a
`VarkaKeyForm` of `VARKA-818.md` 3.3 that packs, hashes and calls it:

```java
public final class VarkaKeyTable implements AutoCloseable {
  VarkaKeyTable(VarkaKeyLayout layout, VarkaKeyStore keys, VarkaAggregateBuffers buffers,
      VarkaAggregateMemory memory);
  /** Group numbers of the live rows. False: refused; the groups so far are whole. */
  boolean assign(long[] words, long hashes, VarkaLive live, int rows, MemorySegment groups);
  /** One row's key; -1 when refused. */
  int group(long[] key);
  void rebuild();                    // from the key store: a move from the range, a new layout
  void clear();
}
```

- **A slot is one long**: the 32-bit hash in the high half, the group number plus one in the low
  half, 0 for empty. Linear probing. The slot index is the hash's low bits. A probe compares the
  hash, and only on a match the key's words in the store.
- **Capacity** is a power of two from 1,024 and grows by two when the groups pass half of it. A
  growth reads the hashes in the old slots and no key.
- **Growth on demand.** When a new group finds no room in the slots, the key store or the buffers,
  that one doubles. All three are grown before the group is added, so a refusal leaves the table as
  it was. At 2^29 groups a growth counts as refused.
- The probe is a scalar loop over the live rows by bitmap words. No prefetch.

`VarkaKeyedGroups` moves range to table by `rebuild()`: the keys are in the store already, and group
numbers and buffers stay.

### 3.2 Packing and hashing a batch

- `CG/varka/KeyPackOps`: one method a width; ORs a column's values, masked and shifted, into a
  segment of `LONG`s, in `LONG` lanes. A null value is made zero under the validity bitmap, and
  `nullBits(..)` sets the flag. A decimal of up to 18 digits takes the even words of its column; a
  wider one two words, copied. A word a column at a time, so T4's three words are three segments.
- `CG/varka/KeyHashOps.hash(long[] words, int rows, long out)`: an `INT` a row. Forms `MULTIPLY`,
  two 64-bit multiplies (one a word and one at the end), and `MURMUR3`, Spark's mixing over the two
  halves of each word with seed 42. `DEFAULT_FORM` is a constant that part A sets. A scalar form is
  the reference and serves `group(long[])`. **The hash is never seen in an answer**, so it can
  change at any time.
- **A row that is not live** is packed and hashed too, and not probed. Under a filter that keeps few
  rows that is waste, bounded by a few operations a row, and accepted.

### 3.3 The key types

`VarkaKeyLayout` gains every fixed-width type of `m10/PLAN.md` G4: `FLOAT` 32 bits; `DOUBLE`,
`TIME`, `TIMESTAMP`, `TIMESTAMP_NTZ` and the day-time intervals 64; the year-month intervals 32;
decimals 64 to 18 digits and 128 above. The nanosecond timestamps decline by name if milestone 9 has
not given them a lane.

- **Floats.** Spark wraps the key in `NormalizeNaNAndZero`, and the kernel computes it, so the bits
  are canonical when they are packed. The planner accepts a floating key **only with that wrapper**;
  a bare one declines, so that no plan can group `0.0` and `-0.0` apart.
- **Output.** `VarkaKeyStore.row` gives each type back by Spark's getters.
- At 128 bits on x86 a decimal key declines, as `VARKA-817.md` 3.6 has it for sums.

The planner drops 818's reason "row 819" for these. **Which form comes first:** if every key, one or
several, is a `TINYINT`, `SMALLINT`, `INT`, `BIGINT`, `BOOLEAN` or `DATE`, the range form of 818 is
tried, and the table takes over when the range is too wide. If any key has another type, the
partition starts in the table. (Row 820 adds its `CODE` strings to the first list.)

### 3.4 When memory is refused

**The states** of `VarkaAggregateIterator`: `BUILD`, `DRAIN`, `DONE`.

- `VarkaAggregateEvaluator.absorb(ColumnarBatch batch, int fromRow)` returns the row it reached, the
  batch's row count when all of it is in.
- **On the kernel path** a batch is in whole or not at all. `assign` refused gives `fromRow`, with
  the groups it added to be ignored: the iterator notes `groupsBefore`, gives out groups
  `[0, groupsBefore)` as partial rows, calls `clear`, and offers the batch again.
- **If it is refused again with no group held**, the batch alone does not fit. It goes to the
  fallback, which can stop at any row: `groups.group(keys)` gives -1 at row `r`, `absorb` returns
  `r`, the iterator drains, and the fallback goes on from row `r` to the batch's end. **This is a
  change to `VARKA-815.md` 3.4**, which offers the whole batch again; after rows of it are folded
  that would count them twice.
- **-1 with no group held** is Spark's error, `QueryExecutionErrors.aggregateOutOfMemoryError()`
  (`ES/aggregate/TungstenAggregationIterator.scala:276`).
- `clear` sets `rowsBefore` to 0, so the guards start again, as the buffers do.
- **After a refusal the memory is given back too.** 815's `clear` keeps it, and then an empty table
  could be refused because of its own empty arrays. So the drain ends with `release()`, a new method
  of the buffers, the key store and the table: as `clear`, and each frees its memory and starts
  again at its first size. Spark frees its map there as well.
- The metrics count a batch when it is in whole: as a kernel batch, or as one fallback.
- A `NO_MEMORY` comes from `assign`, before any `prepare`, so no `commit` can meet it.

A batch is drained lazily: the iterator holds it while its consumer takes the partial rows. The
child's batch is valid until the child is asked for the next, which is not done in `DRAIN`.

### 3.5 The memory consumer

`EJ/VarkaTaskAggregateMemory.java extends MemoryConsumer implements VarkaAggregateMemory`:

- **The mode** is `taskMemoryManager.getTungstenMemoryMode()`, as Spark's map has. **The bytes**
  come from the evaluator's Arrow allocator, through 815's `VarkaArrowAggregateMemory`. So in
  on-heap mode native memory is charged to the heap's execution pool. That is honest about the
  amount and not about the place, and `docs/sql-varka.md` says it.
- `resize(old, bytes)`: round `bytes` up to a power of two, which is what Arrow allocates;
  `acquireMemory`; if less is granted, `freeMemory` of what was and null; allocate, copy, close the
  old, `freeMemory` of its size. While it copies, both are charged. An allocation that throws frees
  the charge first.
- `spill(long size, MemoryConsumer trigger)`: 0 for itself, 0 while `BUILD` runs, as Spark's map.
  In `DRAIN` and `DONE` it asks the output iterator to write the rows not yet given out to one
  `UnsafeSorterSpillWriter`, frees the table and returns the bytes. Without this a sort or shuffle
  above the node could fail for memory that the node holds.
- **`spill` has an output projection of its own.** A sort above asks for memory while it inserts the
  row it has just been given, and that row is the buffer of the iterator's `UnsafeProjection`.
  Written over by `spill`, it would be stored wrong.
- **Locks**: `VarkaAggregateIterator`'s output takes its own lock in `next` and in `spill`. The task
  memory manager holds its lock when it calls `spill`. So `next` never frees memory while it holds
  the iterator's lock: it notes what to free and frees it after, the rule of SPARK-26265 beside
  `UM/BytesToBytesMap.java:416`.
- **The test hook**: `VarkaTaskAggregateMemory.setRefusalForTesting(LongPredicate byRequest)`, asked
  with the running number of the request. 815 has no such hook.
- **Who frees it all.** `VarkaAggregateEvaluator.onTaskCleanup()`, the hook of `VARKA-818.md` 3.6,
  which runs on every end of the task and before the Arrow allocator closes. In this order, each by
  `closeQuietly`: the output iterator (the spill reader, then the spill file is deleted), the
  groups with their key store, slots and map, the buffers, and last the consumer. Its `close` frees
  any segment it still has and gives back what `getUsed` says. All of them may be closed twice, and
  the iterator's normal end closes them too. After `close`, `spill` returns 0. A spill that fails
  half way deletes its own file before it throws. The task's end finds no charge
  (`Executor.scala:919` reports one as a leak).
- Peak memory and spill size go to the metrics `HashAggregateExec` has, `peakMemory` and
  `spillSize`.

The key store, the slots, the buffers and 818's `VarkaRowKeyGroups`, a consumer of its own, all
follow 3.4.

### 3.6 Many groups

**The rule.** At `CHECK_ROWS = 100,000` rows taken, and at each growth of the slots after that, the
iterator compares `rowsBefore` with the number of groups. If all functions are `splittable` and
`rows < groups * PASS_RATIO`, it gives out the table and passes the rest through. `PASS_RATIO` is
part A's; there is one for a partial aggregate and one for a split complete one (`completeOrigin`),
where Spark's final half stands in the same stage and hashes every row that passes. 0 is "never".

**Passing through** is a form of the groups, `EJ/VarkaPassThroughGroups.java`: `assign` gives each
live row a group of its own, 0, 1, 2 and on, and stores its key words with no hash and no probe.
The functions fold as always, into buffers that are drained and cleared after each batch. So **no
function has code for it**, and the output is the ordinary one.

**The way back.** `splittable` holds only under the guards of 816 and 817, and `clear` resets
`rowsBefore`, so the iterator keeps its own count of the partition's rows. At
`PASS_LIMIT_ROWS = 2^32`, the least of the guards, it goes back to the table for the rest and does
not pass again.

**A function that may not be split** keeps the aggregate in the table, whatever the ratio. The
handover to Spark's map is built only if part A's rule 3 says so.

**Spark's own switch** (item 5 of section 2) is not read: it governs Spark's operator. The oracle
and every grouped test pin it to false, since with it on Spark's partial rows are not one a group.

### 3.7 The switch of row 818

`spark.sql.codegen.varka.aggregate.grouping.enabled` becomes **true** in part E, when no shape is
left that is slow or fails for memory. `VarkaRowKeyGroups` stays for strings, until row 821.

### 3.8 What is deliberately unchanged

The folds and the functions; the range form; the emitter and the IR, so no op count is registered;
Spark's aggregation and its spill. No table is shared between tasks.

## 4. Files

| file | what | part |
|---|---|---|
| `EJ/VarkaKeyTable.java`, `CG/varka/KeyHashOps.java` | 3.1, 3.2 | A |
| `J/benchmark/VarkaKeyTableBenchmark.java`, `VarkaPartialRowsExec.scala` | section 6 | A |
| `EJ/VarkaKeyLayout.java`, `VarkaKeyStore.java` | 3.3 | B |
| `CG/varka/KeyPackOps.java` | 3.2, one key and its null | B |
| `EJ/VarkaTableGroups.java`, `VarkaKeyedGroups.java`, `VarkaAggregatePlanner.java` | 3.1 | B, C |
| `EJ/VarkaTaskAggregateMemory.java` | 3.5 | D |
| `EJ/VarkaAggregateEvaluator.java`, `VarkaAggregateIterator.java` | 3.4, 3.6 | D, E |
| `EJ/VarkaAggregateFallback.java` | `fromRow` | D |
| `EJ/VarkaAggregateBuffers.java`, `VarkaKeyStore.java`, `VarkaKeyTable.java` | `release` | D |
| `EJ/VarkaPassThroughGroups.java` | 3.6 | E |
| `SQLConf.scala`, `docs/sql-varka.md` | the default; the memory note | E |

`J` is as in `VARKA-813.md`; `VarkaPartialRowsExec` is in the benchmark tree of `ST`.
**Hand-kept lists:** `aggregates_curated.txt` of row 814; `census_curated.txt` of the current
milestone, whose two float entries now read the key cells (`VARKA-814.md` 3.4); `sql/varka/MAP.md`;
`sql/varka/ci/suite-times.tsv`.

## 5. Tests, and what each is for

- **`KeyHashOpsSuite`, `KeyPackOpsSuite`** (A, B; twins at 128 bits, `ownJvm`): lanes against
  scalar, 0 to 130 rows, one to four words, every width; dead and null slots filled with garbage;
  the mean number of probes over the 17 key sets of `results/VARKA-819-hash-probes.txt` is under 2.
- **`VarkaKeyTableSuite`** (A): against a `HashMap`, 1 to 1,000,000 groups; keys chosen to share a
  hash, which fails if only the hash is compared; keys that share a slot at the table's end.
- **`grouping by every type`** (B alone, C in pairs; `ST/VarkaKeyTypesSuite`): each type of G4 with
  null, its least and greatest value, NaN of two payloads and both zeros, against
  `VarkaAggregateOracle`. In pairs, `(null, 1)`, `(1, null)`, `(0, 1)` and `(1, 0)`: *fails if a
  null flag is lost or shared.*
- **`which form starts`** (B, C): one and two keys of each type; the form's class is the range's or
  the table's, as 3.3 says.
- **`a floating key without its wrapper declines`** (B), by a hand-made plan.
- **`the census of keys`** (B): each fixed-width key cell of row 814 is `fused`.
- **`memory refused at each request in turn`** (D, `ST/VarkaAggregateMemorySuite`): a query of eight
  small batches makes `N` requests; for each `n` up to `N` the `n`-th alone is refused, then all
  from the `n`-th on for a few. Functions: `count`, `sum(BIGINT)` under ANSI, `sum(DOUBLE)`,
  `sum(DECIMAL(15, 2))`. *The oracle's one row a group no longer holds*, so the iterator tells a
  test hook the input rows of each piece, and **each piece is compared with Spark's partial over the
  same slice of rows**. The final answers of `count` and the decimal sum also equal Spark's.
- **`a batch that does not fit alone`** (D): 10,000 new groups a batch with a limit of 1,000: rows
  are taken one by one, each once: fails if the batch is offered again whole.
- **`refused with nothing held`** (D): the error class is Spark's.
- **`a sort above the node gets memory`** (D): `TestMemoryManager.limit` and a consumer that asks
  while rows are given out, the last row still held and not copied. That row is unchanged, and the
  rows after it are read from disk and are the same. *Fails if `spill` shares the projection.*
- **`no memory is left`** (D): after success, an error, a kill and an early stop (`LIMIT`), each
  during `BUILD`, during `DRAIN`, and while rows are read back from disk: the consumer's `getUsed`
  is 0, no spill file is left, and `spark.unsafe.exceptionOnMemoryLeak` and Arrow's allocator raise
  nothing.
- **`few rows a group pass through`** (E, `ST/VarkaPassThroughSuite`): distinct keys, `CHECK_ROWS`
  set small by a hook; the final answer is Spark's; each piece is compared as above; a second,
  unsplittable function keeps the table; the way back at a small `PASS_LIMIT_ROWS`; T2's shape never
  passes.
- **`T3 and T4 run whole`** (F): over `VarkaTargetData` at 100,000 trips: no Spark aggregate below
  the final one, 0 fallbacks, Spark's answer.

## 6. The measurement

**Part A**, `VarkaKeyTableBenchmark`: 20 million rows, a `BIGINT` key drawn at random, 1, 2, 10 and
1,000 rows a group, one partition. Two function sets: `count(*)` and `sum(INT)`, which may be split;
`count(*)` and `sum(DOUBLE)`, which may not. Arms:

1. Spark, partial aggregate, whole-stage code; and the same with its own pass-through on.
2. The table: 819's class, 816's and 818's folds, with each hash form.
3. Pass-through, for the first function set.
4. The handover: the first 100,000 rows in the table, its rows copied into Spark's
   `UnsafeFixedWidthAggregationMap`, the rest by Spark's row code.

*How arm 4 is made:* `UnsafeFixedWidthAggregationMap`, made as
`HashAggregateCodegenHelper.createHashMap` makes it. For each group of the table: an `UnsafeRow` of
its key, then `getAggregationBufferFromUnsafeRow`, then `copyFrom` of the group's buffer projected
to an `UnsafeRow`. Then for each remaining row: the key projection, the same lookup, and the
`MutableProjection` of the functions' `updateExpressions` over `JoinedRow(buffer, row)`. The task
has memory enough for the map; the arm fails if a lookup gives null.

Each arm runs twice. *Partial:* its rows are drained by an iterator that counts them. *Complete:*
they feed the final half of the query. `VarkaPartialRowsExec(output: Seq[Attribute], rows: () =>
Iterator[InternalRow]) extends LeafExecNode` has one partition and gives `rows()` in `doExecute`.
The benchmark plans the query with `COMBINE_ADJACENT_AGGREGATION_ENABLED` off, takes its `Final`
`HashAggregateExec`, puts this leaf in place of the child, and runs `CollapseCodegenStages` over it,
so that the final half is compiled as Spark's is. Its rival is Spark's one complete aggregate. EPYC
7763, both widths, dispatched as `VARKA-813.md` 6 says.

**The rules**, by best times, at 256 bits:

1. *The hash:* the form with the lower geometric mean over the four sizes, in the table's arm.
2. *`PASS_RATIO`,* once for the partial arms and once for the complete ones: let `R` be the greatest
   of 1, 2 and 10 rows a group at which pass-through takes at most 0.95 of the table's time. The
   ratio is the geometric mean of `R` and the next size: 1.4, 4.5 or 100. No such `R`: 0.
3. *The handover* is built, as a part of its own after E, only if it takes at most 0.9 of the
   table's time at 1 or 2 rows a group for the second set.
4. *G6.* If at some size the best arm allowed for a function set is slower than Spark by more than
   5%, part A's file goes to the owner through the lead before part E, with these options: (a) an
   exception to G6 for that shape, named in the docs; (b) for the complete aggregate, a node that
   gives final results itself and needs no second hash. B, C and D do not wait for the answer.

**Part F:** `VarkaTargetQueriesBenchmark` for T3 and T4, both widths.

### 6.1 Predictions, registered before the run

1. The table is faster than Spark at 10 and at 1,000 rows a group.
2. `MURMUR3` wins on the EPYC 7763, which has no 64-bit multiply in lanes.
3. Pass-through beats the table at 1 row a group in the partial arms: `PASS_RATIO` is 1.4 or 4.5.
4. In the complete arms at 1 row a group nothing reaches Spark, since each key is hashed twice. This
   is the likeliest case for rule 4.
5. The handover loses everywhere.

## 7. Risks

1. *Prediction 4 holds.* Then the owner decides; E is built with the ratio of rule 2 meanwhile, and
   the switch of 3.7 stays false until the answer.
2. *A cache miss a probe at millions of groups* costs more than the hash saves. Spark has it too.
   The slot is 8 bytes, so eight are in a line.
3. *The charge goes to the heap's pool and the bytes are native.* A container with little overhead
   memory may be killed. The docs name `spark.executor.memoryOverhead`.
4. *A piece ends at another row than Spark's.* Allowed by `m10/PLAN.md` 2.6; the tests compare a
   piece with the same slice.
5. *Milestone 9's row 668 is late.* Only F waits for it.

## 8. Sequencing

Six pull requests: A, then B, then C, then D, then E. **F may run beside D or E** once C is in. The
premises of each: the part before it is on `master`; `ls EJ/VarkaKeyedGroups.java`; for F, `year`
over a `TIMESTAMP` fuses in `VarkaTargetQueriesSuite`'s file.

Commands: `build/sbt 'catalyst/testOnly *KeyHashOps* *KeyPackOps*'`, then
`build/sbt 'sql/testOnly *VarkaKey* *VarkaGrouping* *VarkaAggregate* *VarkaPassThrough*'`. B and C
end with the probe's regeneration, as `VARKA-818.md` 8 has it.

### 8.1 Part A: the measurement

**Title:** `[VARKA-819] Time a hash table against Spark at 1 to 1000 rows a group`
**Branch:** `varka-819a-table-measurement` from `master` after 818b merged
**Size:** about 900 counted lines: 330 of code, 200 of tests, 370 of the benchmark.

1. `KeyHashOps`, both forms, and its suite; `VarkaKeyTable` over `VarkaKeyStore`, and its suite. The
   memory is 815's Arrow one.
2. The benchmark, whose arms call the classes by hand: nothing in the node changes. A key here is
   one word with no null, so no `KeyPackOps` is needed: the column is the word.
3. Dispatch; set `DEFAULT_FORM`; write the numbers and the four rules' results into section 9 as a
   dated note.

### 8.2 Part B: one key

**Title:** `[VARKA-819] Group by one key of any fixed-width type in a hash table`
**Branch:** `varka-819b-one-key` from `master` after 819a, 818d merged
**Size:** about 750 counted lines: 350 of code, 400 of tests.

The types of 3.3, `KeyPackOps`, the move from the range to the table, the planner, the census with
the two float entries: `python3 dev/varka_census.py` after the probe, then `--check`.

### 8.3 Part C: several keys

**Title:** `[VARKA-819] Group by several keys, each null apart`
**Branch:** `varka-819c-several-keys` from `master` after 819b merged
**Size:** about 450 counted lines: 120 of code, 330 of tests. Packing of several columns, two and
more words in the compare, the pairs.

### 8.4 Part D: memory

**Title:** `[VARKA-819] Write partial rows out when Spark refuses memory`
**Branch:** `varka-819d-memory-refused` from `master` after 819c merged
**Size:** about 900 counted lines: 450 of code, 450 of tests.

1. `VarkaTaskAggregateMemory` with its hook and a suite over `TestMemoryManager`.
2. `absorb`, `fromRow` in the fallback, the states, `release`, the cleanup of 3.5, the hook of the
   pieces.
3. The spill during output. If the count passes 1,000, this step is a pull request of its own,
   `varka-819d2-output-spill`, before E.

### 8.5 Part E: many groups, and the switch

**Title:** `[VARKA-819] Pass rows through when a grouping does not reduce them`
**Branch:** `varka-819e-many-groups` from `master` after 819d merged
**Size:** about 550 counted lines. **Waits for:** the owner's answer, if rule 4 asked for one, for
step 3 alone.

1. `VarkaPassThroughGroups`, the check, the way back, the hooks, the suite.
2. `VarkaKeyTableBenchmark` gains the node itself as an arm, `varka (SIMD), aggregate node`, at the
   four sizes; dispatch it.
3. The switch to true, if that arm is not slower than Spark or the owner has answered; the docs.

### 8.6 Part F: T3 and T4

**Title:** `[VARKA-819] Time the taxi queries of two and three keys whole in Varka`
**Branch:** `varka-819f-taxi-t3-t4` from `master` after 819c merged
**Size:** about 150 counted lines and results. **Waits for:** milestone 9's row 668.

T3's two keys have a short range, so 818's range form takes them and this part only times it; T4's
`DOUBLE` key goes to the table. The test, the runs, section 9, and the two queries' lines in
`VARKA-813-queries.txt`.

## 9. Outcome

Not started.
