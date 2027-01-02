# VARKA-819: The hash table over fixed-width keys

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`; `UM` is
`core/src/main/java/org/apache/spark/unsafe/map`. The key layout, the key store, the forms of a
partition's groups and the grouped folds are those of `VARKA-818.md` 3.1 to 3.8.

*1 January 2027, from `READING_GROUPING.md`, before anything was built or run:* the rule of 3.6
compares costs and no longer a ratio of rows to groups; part A is four parts, A1a, A1b, A2 and A3,
and "part A" below means all of them; two more ways on, *partitioned* and *frozen*, are measured
(3.9).

## 1. Where this came from

Row 818 groups by keys of a short range and sends any other key through a map keyed by rows, which
is right and slow. This row builds the table for them. Of the six queries T4 needs it: it groups by
three keys, one of them a `DOUBLE`. T3's two keys have a short range and take 818's form. Spark's
hash aggregation costs 60.6 ns a row over randomized keys and 78.9 to 110.5 over several key types
(`sql/core/benchmarks/AggregateBenchmark-jdk25-results.txt`). The row also closes what 818 left
open: memory that is refused, and a grouping that does not reduce its rows.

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
   ratio of 1.05. Its ratio was chosen for Spark's map, so 3.6 has a rule of its own; the 100,000
   is taken over.
6. **What the check rejected.** *The handover into Spark's map as a likely winner.* The remaining
   rows would go through Spark's row code, which takes 85.3 ns a row without whole-stage code
   against 51.1 with it (`sql/core/benchmarks/AggregateBenchmark-jdk25-results.txt`). Part A still
   measures it, as `m10/PLAN.md` 2.6 asks. *The ratio of rows to groups as the test of 3.6*, which
   this plan had until 1 January 2027: item 7. *Reserving room for a whole batch of new groups:*
   near a limit it is refused while there is room.
7. **No ratio of rows to groups, or to keys, makes a good rule.** Of 2 million keys drawn evenly,
   100,000 rows meet 97,500, so 10 rows a key look like 1.025. An estimate of the number of keys,
   tried next, mends that and fails as well: `rows so far < keys * ratio` passes the first
   `keys * ratio` rows of every partition, whatever its rows a key are. Partial rows out as a share
   of 20 million rows in (`results/VARKA-819-pass-budget.txt`, one seed; the cell of 60.8% is 55.3%
   with six others, `results/VARKA-819-pass-side-runs.txt`):

   | keys, drawn evenly | all through the table | ratio 1.4: of groups, of keys | ratio 4.5 |
   | :--- | ---: | ---: | ---: |
   | 10 million, 2 rows each | 43% | 100%, 93.8% | 100%, 100% |
   | 2 million, 10 rows each | 10% | 100%, 27.9% | 100%, 60.8% |
   | 200,000, 100 rows each | 1% | 99.9%, 1.9% | 99.9%, 7.7% |

   So 3.6 starts from the cost. Thirteen forms of rule were compared on a grid of orders, sizes,
   rows a key, costs and seeds (`results/VARKA-819-pass-rule.py`, `results/VARKA-819-pass-rule.txt`).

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
- The probe is a scalar loop over the live rows by bitmap words. There is no form in lanes: the
  Vector API of JDK 25 gathers from heap arrays alone (`LongVector.java:2943`) and has no conflict
  detection.
- **Three variants of the table for part A3**, each dropped by section 6's table: *a slot of two
  longs* for a key of one word, the key and the group number, so that a hit reads one place and not
  two (the null group is held apart, and a growth hashes the keys again); *a block of probes*, 4 or
  64 live rows, which loads all first slots and then compares, so that the cache misses overlap; *a
  load of 1/4*.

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
- **At 128 bits a decimal key runs** (`m10/PLAN.md` 2.4). The gate of `VARKA-824.md` 3.6 times each
  key type there beside Spark, and a loss is listed with row 800 or this row as its owner. A
  *computed* decimal key still declines as an entry of a projection, which it is (VARKA-597).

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

**What the rule minimises.** The cost of a partition, in units of one partial row behind the
shuffle: `r` for each row that goes through the table, 1 for each partial row given out. There are
two pure ways: all `N` rows through the table, `r N + G` for `G` groups, and all passed, `N`. The
rule must stay near the better of the two without knowing `N`, `G` or the order of the keys. `r`
grows with the table, once it leaves the cache; part A1b measures it.

**The rule**, `EJ/VarkaPassThroughRule.java`, if all functions are `splittable`. The table is kept
while rows pass. The rule looks after 10,000 rows, then after 20,000, 40,000 and 80,000 more, then
after each `CHECK_ROWS = 100,000` rows more that went through the table. At a look:

1. If at most `1 - r` of the rows since the last look made a new group, the table pays: go on.
2. Else rows pass, in whole batches, as long as `rows passed <= PASS_SHARE * (sum of r over all rows
   so far + groups so far)`, `PASS_SHARE = 0.5`. The bracket is the least that the table would have
   cost up to now. Then rows go through the table until the next look.

**How near it stays.** *Against all through the table: at most 1.5, in any order, if `r` is right
and no memory was refused.* Proof: the rows through the table and its groups cost no more than they
do in the pure way, since the table is kept and `r` only grows with it; a pass stops when the rows
passed reach half of a floor of that way's cost. *Against all passed,* for one `r` up to 1.5: at
most `1 + r (1 - r / 2) / 1.5`, 1.33 at `r = 1`, **plus `r` times the rows of one look** over `N`:
the table may take a whole look's rows before the rule sees that they were all new. That term is
large in a small partition. The program stops if a cell breaks either.

| rule, worst cell of the grid | from 2 million rows on | as many keys as rows, 20 million, `r` 0.5 |
| :--- | ---: | ---: |
| all through the table; all passed | 2.50; 9.90 | 1.50; 1.00 |
| rows a group so far, 1.4 (27 December) | 9.10 | 1.00 |
| estimate of the keys, ratio at most 4.5 | 9.18 | 1.05 |
| step 1 alone until the rows double, table kept | 5.00 | 1.02 |
| **this rule, `PASS_SHARE` 0.5** | **1.35** | **1.25** |
| the same with the table emptied at each pass | 9.95 | 1.37 |
| `PASS_SHARE` 0.25; 1; 2 | 1.79; 1.88; 2.63 | 1.35; 1.13; 1.00 |

**This rule by size**, the worst over the grid's orders and `r` of 0.1 to 1.5. These are cells and
no bound; "late" is the worse of two orders found by a search, whose keys change just after a look:

| rows | 10,001 | 30,000 | 50,000 | 100,000 | 130,001 | 200,000 | 2 million | 20 million | late |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `r` right | 2.50 | 1.50 | 1.60 | 1.45 | 1.54 | 1.38 | 1.35 | 1.33 | 1.43 |
| `r` taken half | 2.50 | 2.00 | 2.00 | 1.87 | 2.00 | 1.76 | 1.70 | 1.70 | 2.07 |
| `r` taken twice | 2.50 | 1.50 | 1.40 | 1.36 | 1.46 | 1.39 | 1.48 | 1.50 | 1.86 |

- **Why the small sizes may stay.** With keys all new, the loss is the rows that went through the
  table: 10,000 of 10,001, 30,000 of 50,000, 70,000 of 130,001. At Spark's 60.6 ns a row
  (`sql/core/benchmarks/AggregateBenchmark-jdk25-results.txt`) that is 0.6, 1.8 and 4.2 ms a
  partition [our arithmetic].
- A second look at the rule, by a program of its own, found 1.87 with `r` right, where `r` jumps
  from 0.5 to 1.5 at 20,000 groups, 40,001 rows (`results/VARKA-819-pass-side-runs.txt`). Worse
  orders may exist.
- **Tried, not taken.** A first look at 100,000 rows has 2.50 up to there. Looks each 10,000 rows,
  with at most 100,000 passed at once, give 1.40 at 50,000, 1.38 at 130,001 and late 1.21, but 1.51
  in place of 1.36 at 100,000 with `r` taken twice, and 1.22 in place of 1.00 in single cells with
  few keys first and then many (the same file).
- **Its price** is the last column: with as many keys as rows it loses 25% to passing everything
  at `r = 0.5`, up to 33% at `r = 1`, and the loss does not shrink with more rows. No rule avoids
  that: the first rows of keys that come back in a later round look the same.
- **The number of rows**, when the scan knows it, helps this rule in the late orders alone: 1.13 in
  place of 1.43 and 1.36 in the two long ones, nothing in the short one, 1.32. It takes a share of 1
  from 1.88 to 1.44. A scan knows it only before the filter. Not used.
- **`r`** is `ROW_COST`, a step function of the groups held, one for a partial aggregate and one for
  a split complete one (`completeOrigin`), where Spark's final half stands in the same stage and
  hashes every row that passes. It is measured on one machine; the last two lines above say what
  an error costs.
- After a refusal (3.4) the table starts empty, and the rule's sums go on, with the groups given out
  counted among the groups so far.

**Passing through** is a form of the groups, `EJ/VarkaPassThroughGroups.java`: `assign` gives each
live row a group of its own, 0, 1, 2 and on, and stores its key words with no hash and no probe:
that is the unit of cost. Whether the kept table slows passed rows, by the cache it fills, is not in
`r`; part A1b times arm 3 beside a table of 2 million groups too. It has a key store, buffers and a
list of updates (`updatesOf`) of its own, drained and cleared after each batch, so the table's stay
whole. The functions fold as always: **no function has code for it**, and the output is the ordinary
one.

**The way back.** `splittable` holds only under the guards of 816 and 817, and passed rows are not
in the table's `rowsBefore`, so the rule counts the partition's rows. At `PASS_LIMIT_ROWS = 2^32`,
the least of the guards, it goes back to the table for the rest and does not pass again.

**A function that may not be split** keeps the aggregate in the table, whatever the cost. The
handover to Spark's map and the partitioned form of 3.9 are built only if rules 3 and 5 say so.

**Spark's own switch** (item 5 of section 2) is not read: it governs Spark's operator. The oracle
and every grouped test pin it to false, since with it on Spark's partial rows are not one a group.

### 3.7 The switch of row 818

`spark.sql.codegen.varka.aggregate.grouping.enabled` becomes **true** in part E, when none fails for
memory and no shape is left that is slower than Spark at 256 bits, or the owner has **granted** an
exception for each that is. An answer that grants none leaves it false. At 128 bits a slower shape
is listed and does not hold the switch (`m10/PLAN.md` 2.4). `VarkaRowKeyGroups` stays for strings,
until row 821.

### 3.8 What is deliberately unchanged

The folds and the functions; the range form; the emitter and the IR, so no op count is registered;
Spark's aggregation and its spill. No table is shared between tasks.

### 3.9 Two more ways on, as arms of part A2

Both are classes of the test tree, in the package `org.apache.spark.sql.execution` of what they
call, until a rule of section 6 keeps them. The benchmark is in another package, so each has a
public `run`. They need four package-private methods that A2 adds: `VarkaKeyTable.find(..)`, which
is `assign` without new groups, and `rebuild(MemorySegment groups, int count)`, the slots from some
of the groups; and `truncate(int groups)` of the buffers and the key store.

**Partitioned: keep the rows, and group them part by part.** For every function.

- The table takes rows until it holds `VarkaKeyRuns.CACHE_GROUPS` groups, 16,384 or 65,536. From
  then on each row is appended to one of 256 runs by the top 8 bits of its hash; the slot index uses
  the low bits.
- A run is a list of blocks of 512 rows, each block by column: the keys, then each argument. So a
  block is handed to `assign` and to the folds as a batch.
- At the end of the input the runs are taken one by one. **All runs share the key store, the buffers
  and the group numbers; only the slots are made anew for each run**, sized for the cache, and first
  filled with the groups of the first table that belong to this run. So a group has one buffer, and
  its rows reach it in row order.
- *Why it may pay:* in Mueller et al., past the cache, partitioning first takes 36 ns a row where
  hashing takes 84 (p.9, Fig.5: 2^18 groups of 64-bit keys, no aggregate, 20 threads, Xeon E7-8870,
  read from a plot). *Why it may not:* they use stores that go past the cache, and Java
  has none.
- *That it keeps the bits of a `DOUBLE` sum is our argument* (an append keeps the order of rows),
  and a test of this part checks it. It is why this form is allowed where pass-through is not.
- *Its price is memory for every later row:* 16 bytes for a key and one argument, 320 MB for 20
  million rows [our arithmetic].

**Frozen: while rows pass, those whose key the table holds still fold.** It takes pass-through's
place in the rule of 3.6: from a look that says pass until the next one, a batch goes to `find` and
not to `assign`; a row that is found folds into its group, any other is a group of its own past the
table's, given out and dropped by `truncate` after the batch. Only rows given out count as passed.
Each row is hashed and probed, which the budget of 3.6 and its bounds leave out; arm 6 is timed
whole, so rule 6 charges for it.
For splittable functions alone, since it splits the rare keys. If fewer than one row in four is
found over 65,536 rows, it stops looking until the next look at the rule. ClickHouse has the same
test and stops for good (`AdaptiveAggregationImpl.h:25-27`, `AdaptiveAggregationKernels.cpp
:405-408`); its thaw, when the missing keys repeat, is another test, and returns to an ordinary
table.

## 4. Files

| file | what | part |
|---|---|---|
| `EJ/VarkaKeyTable.java`, `CG/varka/KeyHashOps.java` | 3.1, 3.2 | A1a |
| `EJ/VarkaPassThroughRule.java`, `VarkaPassThroughGroups.java` | 3.6; the rule holds all its constants | A1a |
| `J/VarkaKeyTableArms.java` | the arms, with a public `run` for each | A1b, A2, A3 |
| `J/benchmark/VarkaKeyTableBenchmark.java` | section 6 | A1b, A2, A3 |
| `VarkaPartialRowsExec.scala` | section 6 | A1b |
| `J/VarkaKeyRuns.java`, `VarkaFrozenTable.java` | 3.9 | A2 |
| `EJ/VarkaKeyTable.java`, `VarkaKeyStore.java`, `VarkaAggregateBuffers.java` | the four methods of 3.9 | A2 |
| `EJ/VarkaKeyTable.java` | the three variants of 3.1 | A3 |
| `J/VarkaRecordGroups.java` | the arm *records* | A3 |
| `EJ/VarkaRangeGroups.java` | `setMaxSlotsForTesting(int)`; the limit itself | A3; A4 |
| `EJ/VarkaKeyLayout.java`, `VarkaKeyStore.java` | 3.3 | B |
| `CG/varka/KeyPackOps.java` | 3.2, one key and its null | B |
| `EJ/VarkaTableGroups.java`, `VarkaKeyedGroups.java`, `VarkaAggregatePlanner.java` | 3.1 | B, C |
| `EJ/VarkaTaskAggregateMemory.java` | 3.5 | D |
| `EJ/VarkaAggregateEvaluator.java`, `VarkaAggregateIterator.java` | 3.4, 3.6 | D, E |
| `EJ/VarkaAggregateFallback.java` | `fromRow` | D |
| `EJ/VarkaAggregateBuffers.java`, `VarkaKeyStore.java`, `VarkaKeyTable.java` | `release` | D |
| `SQLConf.scala`, `docs/sql-varka.md` | the default; the memory note | E |

`J` is as in `VARKA-813.md`, in the package of `EJ`; `VarkaPartialRowsExec` is in the benchmark tree
of `ST`.
**Hand-kept lists:** `aggregates_curated.txt` of row 814; `census_curated.txt` of the current
milestone, whose two float entries now read the key cells (`VARKA-814.md` 3.4); `sql/varka/MAP.md`;
`sql/varka/ci/suite-times.tsv`.

## 5. Tests, and what each is for

- **`KeyHashOpsSuite`, `KeyPackOpsSuite`** (A1a, B; twins at 128 bits, `ownJvm`): lanes against
  scalar, 0 to 130 rows, one to four words, every width; dead and null slots filled with garbage;
  the mean number of probes over the 17 key sets of `results/VARKA-819-hash-probes.txt` is under 2.
- **`VarkaKeyTableSuite`** (A1a, each variant again in A3): against a `HashMap`, 1 to 1,000,000
  groups; keys chosen to share a hash, which fails if only the hash is compared; keys that share a
  slot at the table's end.
- **`VarkaPassThroughRuleSuite`** (A1a): the shipped rule with no table, at the program's scale:
  looks of 1,000 rows, 200 of them, which stand for 20 million rows, the one size for which
  `results/VARKA-819-pass-rule.txt` lists shares; its orders and rows a key, `r` of 0.1 to 0.75. The
  share of partial rows is within 0.01 of that file's for sorted and cyclic keys, which have no
  seed; for the others it is between the least and the greatest of its seeds, 0.05 to spare on each
  side, since seeds move it by up to 0.089. The two bounds of 3.6 hold in every cell. *Fails with a
  ratio as the test, and if the table is emptied.*
- **`VarkaPassThroughGroupsSuite`** (A1a): 0, 1 and 130 live rows with dead ones between them, twice
  over a table in use: one partial row a live row, and the table's groups unchanged.
- **`VarkaKeyRunsSuite`** (A2): the partitioned arm against one plain loop a group, compared as raw
  bits, for `sum(DOUBLE)` with values of mixed size and sign: 0, 1, `CACHE_GROUPS` and one more
  groups; a key of the first table whose later rows are all in a run. *Fails if a group gets a
  second buffer.* The frozen arm's rows, merged, equal the same loop's for `count` and `sum(INT)`.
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
- **`the rule looks again`** (E): one key for 100,000 rows, then distinct keys; distinct keys, then
  one key; keys in runs of 10: the node passes the rows that the rule class alone names.
- **`T3 and T4 run whole`** (F): over `VarkaTargetData` at 100,000 trips: no Spark aggregate below
  the final one, 0 fallbacks, Spark's answer.

## 6. The measurement

**Part A**, `VarkaKeyTableBenchmark`: 20 million rows, a `BIGINT` key, one partition. The keys: 1,
2, 10, 100 and 1,000 rows a key, drawn evenly; each of 20 million keys once, in random order (an
even draw of one row a key is in truth 1.58 rows a group); and two skewed sets, Zipf with exponent 1
over 2 million keys, and a *heavy hitter*, half of all rows on one key and the rest drawn from 2
million. Two function sets: `count(*)` and `sum(INT)`, which may be split; `count(*)` and
`sum(DOUBLE)`, which may not. The distinct and the skewed keys run at 256 bits alone. Arms, 1 to 3
and 7 in A1b, 4 to 6 in A2:

1. Spark, partial aggregate, whole-stage code; and the same with its own pass-through on.
2. The table: 819's class, 816's and 818's folds, with each hash form.
3. Pass-through, for the first function set; once more with a filled table of 2 million groups kept.
4. The handover: the first 100,000 rows in the table, its rows copied into Spark's
   `UnsafeFixedWidthAggregationMap`, the rest by Spark's row code.
5. Partitioned (3.9), for both function sets, with `CACHE_GROUPS` of 16,384 and of 65,536.
6. Frozen (3.9), under the rule of 3.6, for the first function set.
7. The table and pass-through under the rule of 3.6, for the first function set, after rule 2.

**Part A3** times the table alone, the winning hash, `count(*)` and `sum(INT)`, at 20,000, 200,000,
2 million and 10 million keys, once from empty and once filled before the clock starts: the three
variants of 3.1; *records*, the fields of a group side by side against 815's columns; and 818's
range form with `MAX_SLOTS` of 4,096, 65,536 and 2^20 against the table, over 4,000, 60,000 and 1
million dense keys. The load of 1/4 runs at 1,000 and 20,000 keys, where the slots fit in a cache.

*How arm 4 is made:* `UnsafeFixedWidthAggregationMap`, made as
`HashAggregateCodegenHelper.createHashMap` makes it. For each group of the table: an `UnsafeRow` of
its key, then `getAggregationBufferFromUnsafeRow`, then `copyFrom` of the group's buffer projected
to an `UnsafeRow`. Then for each remaining row: the key projection, the same lookup, and the
`MutableProjection` of the functions' `updateExpressions` over `JoinedRow(buffer, row)`. The task
has memory enough for the map; the arm fails if a lookup gives null.

Each arm of A1b and A2 runs in three ways. *Partial:* its rows are drained by an iterator that
counts them. *Shuffled:* they go through Spark's own hash exchange and its final aggregate, and the
rival is Spark's whole query. Without this way a row that is passed costs nothing after the
operator, and pass-through looks better than it is. *Complete:* they feed the final half of the
query. `VarkaPartialRowsExec(output: Seq[Attribute], rows: () => Iterator[InternalRow]) extends
LeafExecNode` has one partition and gives `rows()` in `doExecute`. The benchmark plans the query
with `COMBINE_ADJACENT_AGGREGATION_ENABLED` off, takes its `Final` `HashAggregateExec`, puts this
leaf in place of the child, and runs `CollapseCodegenStages` over it, so that the final half is
compiled as Spark's is. Its rival is Spark's one complete aggregate. The shuffled way puts the leaf
in place of the partial aggregate below the exchange, with one shuffle partition; on one machine
that leaves out the network, so it still favours pass-through a little. EPYC 7763, both widths,
dispatched as `VARKA-813.md` 6 says.

**The rules**, by best times, at 256 bits:

1. *The hash:* the form with the lower geometric mean over the five even sizes, in the table's arm.
   If the two change places between few and many keys, the note says so, and the sizes of 2 rows a
   key and more decide (Mueller et al. saw that, p.10).
2. *`ROW_COST`,* once from the shuffled way and once from the complete one. At each even set and the
   distinct one let `z`, `t2` and `t3` be the time a row of the same functions with no key, of arm 2
   and of arm 3, and `G / N` the groups a row: `r = (t2 - z) / (t3 - z) - G / N`, and 0 if that is
   less. A table of `g` groups takes the `r` of the largest set with at most `g`, or of the
   smallest. *Then arm 7 runs.* If it takes more than 1.45 of the better of arms 2 and 3 at any set
   (3.6 has 1.33 at 20 million rows), the model of the cost is wrong, and the numbers go to the lead
   before E.
3. *The handover* is built, as a part of its own after E, only if it takes at most 0.9 of the
   table's time at 1 or 2 rows a key, drawn evenly, for the second set.
4. *G6.* If at some size the best arm allowed for a function set (arm 7 in place of 2 and 3, for the
   first set) is slower than Spark by more than 5%, part A's file goes to the owner through the lead
   before part E, with these options: (a) an exception to G6 for that shape, named in the docs; (b)
   for the complete aggregate, a node that gives final results itself and needs no second hash; (c)
   the partitioned form, where rule 5 keeps it. It makes the first hash cheaper and leaves the
   second. B, C and D do not wait for the *answer*, since T4 needs the table whatever it is.
   *Part B starts* after A1b is read, and only if arm 2, in the partial way, is not slower than
   Spark by more than 5% at 10, 100 and 1,000 rows a key. Else the table as designed is wrong, and
   the numbers go to the lead before anything is wired.
5. *Partitioned* becomes part G if in the complete way it takes at most 0.90 of the table's time at
   2 or at 10 million keys for the second function set, with the better `CACHE_GROUPS`.
6. *Frozen* replaces pass-through in part E if in the shuffled way it takes at most 0.90 of arm 7 on
   the Zipf set, and at no even size more than 1.05 of it. The distinct keys are read by rules 2
   and 4; the heavy hitter is recorded and decides nothing.

**What drops each arm.**

| arm | part | dropped if |
| :--- | :--- | :--- |
| the hash that loses | A1b | rule 1; its form stays as the tested variant |
| pass-through, in each way | A1b | arm 7 over 0.95 of arm 2 both at the distinct keys and at 1 row a key: that way then never passes. Dropped in both: *no passing*, below |
| handover | A2 | over 0.9 of the table at 1 and at 2 rows a key (rule 3) |
| partitioned | A2 | over 0.90 of the table at 2 and at 10 million keys (rule 5) |
| frozen | A2 | rule 6 fails; pass-through stays |
| slot of two longs | A3 | over 0.95 at 2 million keys, or over 1.02 at 20,000 |
| a block of 4 or 64 probes | A3 | the same |
| load 1/4 | A3 | over 0.95 at both 1,000 and 20,000 keys |
| records | A3 | over 0.95 at 2 million keys, or over 1.02 at 20,000. If kept it goes to the lead, since it changes 815's layout |
| `MAX_SLOTS` above 4,096 | A3 | over 0.95 of the table's time at that size; the greatest that holds goes to a pull request of its own, A4, in which 818's range grows by doubling |

A dropped class of 3.9 or of A3 is deleted in the same pull request, and its numbers stay.

**If pass-through is dropped in both ways**, the frozen form falls with it and A2 does not build it:
it passes rows by the same rule, and looks each one up besides. Then part E deletes
`VarkaPassThroughRule`, `VarkaPassThroughGroups`, their suites and arms 3 and 7, leaves out step 1
and the iterator's file, and is the node's arm, the switch and the docs, about 200 lines without the
deletions, titled `[VARKA-819] Turn grouping on in Varka by default`. Its two tests of section 5 go
too. At the distinct keys rule 4 then reads arm 2.

**Part F:** `VarkaTargetQueriesBenchmark` for T3 and T4, both widths.

### 6.1 Predictions, registered before the run

1. The table is faster than Spark at 10 and at 1,000 rows a key.
2. `MURMUR3` wins on the EPYC 7763, which has no 64-bit multiply in lanes.
3. Pass-through beats the table at 1 row a key, drawn evenly, in the partial arms.
4. In the complete arms at the distinct keys nothing reaches Spark, since each key is hashed twice.
   This is the likeliest case for rule 4.
5. The handover loses everywhere.

*Added on 1 January 2027, also before any run:*

6. `r` is under 1 in the shuffled way at every set, and larger at 2 million keys than at 20,000.
7. Partitioned beats the table at 2 and 10 million keys by less than the paper's 2.1 to 2.6 times,
   and loses at 200,000, where the table still fits in a 32 MB L3.
8. Frozen wins on the Zipf set. By how much it loses at even keys is not predicted: its nearest
   relative in the paper lost much (`READING_GROUPING.md` 3).
9. The slot of two longs wins at 2 million keys. The blocks and the load are guesses, with no
   prediction.

## 7. Risks

1. *Prediction 4 holds.* Then the owner decides; E is built with the costs of rule 2 meanwhile, and
   the switch of 3.7 stays false until the owner has granted an exception.
2. *A cache miss a probe at millions of groups* costs more than the hash saves. Spark has it too.
   The slot is 8 bytes, so eight are in a line.
3. *The charge goes to the heap's pool and the bytes are native.* A container with little overhead
   memory may be killed. The docs name `spark.executor.memoryOverhead`.
4. *A piece ends at another row than Spark's.* Allowed by `m10/PLAN.md` 2.6; the tests compare a
   piece with the same slice.
5. *Milestone 9's row 668 is late.* Only F waits for it.
6. *One partition has the whole L3 to itself* in the benchmark; in a job many tasks share it. So
   part A shows the kinder case for the plain table, and `CACHE_GROUPS` must not be read as a fact
   of the CPU.
7. *`r` is not one number.* It comes from one machine, one shuffle partition and two functions. A
   network makes it smaller, more functions larger. Taken twice too large or too small it costs the
   factors of 3.6, up to 1.86 and 2.07 from 30,000 rows on.
8. *The kept table grows while rows pass.* With as many keys as rows it ends with half of the rows
   as groups at `r = 0.5`, a third at `r = 1`: 10 million groups of 20 million rows, about 500 MB at
   50 bytes a group, where the rule of 27 December held 100,000. A refusal empties it (3.4). A1b
   records the peak.

## 8. Sequencing

Nine pull requests, and more if `MAX_SLOTS` grows (A4) or rule 5 holds (G). **Measured first, then
built: A1a, A1b, A2, B, C, D, E in a line.** A3 runs beside B and C, and D waits for it. *Why A1a
comes before any time:* A1b has to time something. Arm 2 is the table and its hash, arm 3 the
pass-through groups, arm 7 the rule, and timed as they are to ship they need no second writing. No
node calls them, and what the numbers drop is deleted. *Why this order:* two parts that edit one
file run one after the other (`sql/varka/AGENTS.md`). `VarkaKeyTable` is edited by A2, A3 and D,
`VarkaKeyStore` by A2, B and D, `VarkaAggregateBuffers` by A2 and D, the benchmark and its arms by
A1b, A2, A3 and E. A3 shares no file with B or C. **F may run beside D or E** once C is in. **A4 and
G are beside the critical path**, and row 825 does not wait for them. The premises of each: the part
before it is on `master`; `ls EJ/VarkaKeyedGroups.java`; for F, `year` over a `TIMESTAMP` fuses in
`VarkaTargetQueriesSuite`'s file.

Commands: `build/sbt 'catalyst/testOnly *KeyHashOps* *KeyPackOps*'`, then
`build/sbt 'sql/testOnly *VarkaKey* *VarkaGrouping* *VarkaAggregate* *VarkaPassThrough*'`. B and C
end with the probe's regeneration, as `VARKA-818.md` 8 has it.

### 8.1 Part A1a: the table, the hash and the rule

**Title:** `[VARKA-819] Add a hash table of packed keys and the rule for many groups`
**Branch:** `varka-819a1a-key-table` from `master` after 818b merged
**Size:** about 860 counted lines: 420 of code, 440 of tests. Nothing calls it yet.

`KeyHashOps`, both forms, and its suite; `VarkaKeyTable` over `VarkaKeyStore`, its memory 815's
Arrow one, and its suite; `VarkaPassThroughRule`, its `ROW_COST` 0.5 until A1b sets it, and
`VarkaPassThroughGroups`, with theirs. If the count passes 1,000, the last two and their suites are
a pull request of their own, before A1b.

### 8.1.1 Part A1b: the first measurement

**Title:** `[VARKA-819] Time a hash table against Spark at 1 to 1000 rows a key`
**Branch:** `varka-819a1b-table-measurement` from `master` after 819a1a merged
**Size:** about 680 counted lines: 60 of code, 60 of tests, 560 of the benchmark.

1. The benchmark with arms 1 to 3 in the three ways, whose arms call the classes by hand: nothing in
   the node changes. A key here is one word with no null, so no `KeyPackOps` is needed.
2. Dispatch; set `DEFAULT_FORM` and `ROW_COST`; then arm 7, dispatched again. The numbers and the
   results of rules 1, 2 and 4 go into section 9 as a dated note.

### 8.1.2 Part A2: three ways on

**Title:** `[VARKA-819] Time partitioned, frozen and handed-over groupings`
**Branch:** `varka-819a2-ways-on` from `master` after 819a1b merged
**Size:** about 700 counted lines: 270 of code, 190 of tests, 240 of the benchmark.

`VarkaKeyRuns` and its suite first, then the frozen table, then the handover. Dispatch; rules 3, 5
and 6, and rule 4 read again with the new arms; the table of dropped arms filled in, in section 9.

### 8.1.3 Part A3: the table's form

**Title:** `[VARKA-819] Time other forms of the hash table and of the range`
**Branch:** `varka-819a3-table-form` from `master` after 819a2 merged
**Size:** about 530 counted lines: 210 of code, 120 of tests, 200 of the benchmark.

The three variants of 3.1, records, `MAX_SLOTS`: five arms. If the builder must cut: the slot and
the blocks first, then the load, then `MAX_SLOTS`, records last. A kept variant changes
`VarkaKeyTable` inside and no caller, so B and C, which run beside this part, do not see it.

### 8.1.4 Part A4: more slots for the range, only if A3 keeps them

**Title:** `[VARKA-819] Index more keys of a short range without a hash`
**Branch:** `varka-819a4-range-slots` from `master` after 819a3, 818e merged
**Size:** about 300 counted lines, a first guess: 100 of code, 200 of tests.

`VarkaRangeGroups.MAX_SLOTS` goes from 4,096 to the greatest size that A3 keeps. The directory grows
by doubling and asks for its memory as the buffers do; when that is refused, the keys go to the
table as they do when the range is too wide. `VarkaRangeGroupsSuite` again at the new limit: exactly
that many slots stay, one more leaves; a growth up, down and by a null; a refused growth, with no
row lost or counted twice. 818's timing of few groups is run again and may not be slower.

### 8.2 Part B: one key

**Title:** `[VARKA-819] Group by one key of any fixed-width type in a hash table`
**Branch:** `varka-819b-one-key` from `master` after 819a2, 818d merged
**Size:** about 750 counted lines: 350 of code, 400 of tests. **Waits for:** A1b's numbers (the line
under rule 4).

The types of 3.3, `KeyPackOps`, the move from the range to the table, the planner, the census with
the two float entries: `python3 dev/varka_census.py` after the probe, then `--check`.

### 8.3 Part C: several keys

**Title:** `[VARKA-819] Group by several keys, each null apart`
**Branch:** `varka-819c-several-keys` from `master` after 819b merged
**Size:** about 450 counted lines: 120 of code, 330 of tests. Packing of several columns, two and
more words in the compare, the pairs.

### 8.4 Part D: memory

**Title:** `[VARKA-819] Write partial rows out when Spark refuses memory`
**Branch:** `varka-819d-memory-refused` from `master` after 819c, 819a3 merged
**Size:** about 900 counted lines: 450 of code, 450 of tests.

1. `VarkaTaskAggregateMemory` with its hook and a suite over `TestMemoryManager`.
2. `absorb`, `fromRow` in the fallback, the states, `release`, the cleanup of 3.5, the hook of the
   pieces.
3. The spill during output. If the count passes 1,000, this step is a pull request of its own,
   `varka-819d2-output-spill`, before E.

### 8.5 Part E: many groups, and the switch

**Title:** `[VARKA-819] Pass rows through when a grouping does not reduce them`
**Branch:** `varka-819e-many-groups` from `master` after 819d merged
**Size:** about 500 counted lines. **Waits for:** the owner's answer, if rule 4 asked for one, for
step 3 alone. If pass-through was dropped, section 6 says what this part is.

1. The iterator asks `VarkaPassThroughRule` at each look and hands batches to
   `VarkaPassThroughGroups`, or to the frozen form by rule 6; the way back, the hooks, the suite.
2. `VarkaKeyTableBenchmark` gains the node itself as an arm, `varka (SIMD), aggregate node`, at the
   sizes of A1b and the Zipf set; dispatch it.
3. The switch to true, if that arm is not slower than Spark at 256 bits or the owner has granted the
   exception (3.7); the docs.

### 8.6 Part F: T3 and T4

**Title:** `[VARKA-819] Time the taxi queries of two and three keys whole in Varka`
**Branch:** `varka-819f-taxi-t3-t4` from `master` after 819c merged
**Size:** about 150 counted lines and results. **Waits for:** milestone 9's row 668.

T3's two keys have a short range, so 818's range form takes them and this part only times it; T4's
`DOUBLE` key goes to the table. The test, the runs, section 9, and the two queries' lines in
`VARKA-813-queries.txt`.

### 8.7 Part G: the partitioned form, only if rule 5 keeps it

**Title:** `[VARKA-819] Group many keys part by part, so that each part fits the cache`
**Branch:** `varka-819g-partitioned` from `master` after 819e merged
**Size:** about 900 counted lines, a first guess. The owner allowed its memory, and its
place in this milestone, on 1 January 2027 (`m10/PLAN.md` 7).

Its plan is written after A2, in a section of its own here. *Decided:* kept rows stay in memory and
are never written to disk. When the input ends, the runs are grouped one by one and each is freed,
before the first row is given out; so when a sort above asks for memory, the node holds partial rows
alone, and 3.5's spill writes those. When Spark refuses memory, this form is given up and not Varka:
the runs so far are grouped through the table and freed, and every later row goes to the table. *To
settle:* the null flags and keys of several words in a run; the memory consumer of the runs, charged
to Spark; a refusal while the runs themselves are grouped, where 3.4 gives out partial rows and the
runs not yet grouped wait in memory.

## 9. Outcome

Not started.
