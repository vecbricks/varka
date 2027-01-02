# VARKA-818: Grouping with few groups

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`. Its sections 3.2 to 3.8 are the interfaces used
here. The functions grouped here are those of `VARKA-816.md` and `VARKA-817.md`.

*1 January 2027, from `READING_GROUPING.md`, before anything was built or run:* part E also times
two copies, and 3, 4 and 8 groups; two new parts, F and G, time the sums of a row added together
(3.9.1). Nothing waits for F and G, and each ends at a rule that can drop it.

## 1. Where this came from

Rows 815 to 817 fold a partition into one group. This row gives the node its keys. Spark's own hash
aggregation costs, a row, 51.1 ns over linear `BIGINT` keys in whole-stage code without its fast map
and 85.3 ns without whole-stage code (`sql/core/benchmarks/AggregateBenchmark-jdk25-results.txt`).
T2 groups by a passenger count, a handful of values, and needs no hash at all: the key itself is an
index into an array (`m10/PLAN.md` 2.6).

## 2. The admission check, done

1. **The contract holds for a key.** `VarkaAggregateGroups.assign` writes a group number a row, and
   every function reads them. Three things are added to 815's code: a key field says whether it can
   be null (3.1); `append` copies a row of start values instead of running Spark's projection (3.2);
   and an update is told when its buffers were written or emptied by another hand (3.8).
2. **A group number, not a slot, indexes the buffers.** The buffers could be indexed by the slot of
   the key's range. Then each growth of the range would move every buffer, and the hash table would
   need another numbering. With numbers given in order of first appearance, a small directory maps a
   slot to its group, a growth rebuilds only the directory, and a move to another table moves
   nothing but keys.
3. **One interval bounds every group's sum.** 816's rule needs the sum carried in. With many groups
   that is one a group, and a pass over all of them a batch costs too much at many groups. So the
   function keeps an interval `[lo, hi]` that holds every group's running sum. With `R` live rows,
   `m = min(0, least)` and `M = max(0, greatest)`, a batch is taken if `lo + R * m >= L` and
   `hi + R * M <= U`, and the interval becomes `[lo + R * m, hi + R * M]`.
   *Why it is right:* a group takes a subset of the batch's rows, so 816's proof holds for it with
   its own `S` in `[lo, hi]`. **Checked now** on 200,000 random runs of up to three batches over
   four groups in the range -128 to 127: of the 81,678 batches the rule took, none let a group leave
   the range at any row (`results/VARKA-818-grouped-bound.txt`).
4. **The key's two wrappers compile already.** Spark's planner wraps a floating key
   (`SparkStrategies.scala:646-652`).
   `KnownFloatingPointNormalized` compiles as its child (`CG/VarkaNodeCompiler.java:308`) and
   `NormalizeNaNAndZero` has its arm (`CG/VarkaFloatingCompiler.java:122`). So a floating key
   compiles here and declines only because its table is row 819's.
5. **A table keyed by Spark's rows exists.** `BytesToBytesMap` takes any key as bytes, `append`
   (`:1036`) answers false when memory is refused, and a record does not move while the map lives.
   3.5 uses it as the one way out for a key that no form of ours can hold yet.
6. **What the check rejected.** Handing the buffers to Spark's own aggregation map when a key leaves
   the range: it needs a merge of two halves, and a merge changes the answer of the functions in
   the right column of 2.6's table (a `DOUBLE` sum, a checked sum).

*What still needs a run:* the two buffer layouts, part E, with its rule in section 6.

## 3. The design

### 3.1 Packed keys

```java
/** 815's record, with one more component. */
public record VarkaKeyField(int input, DataType type, boolean nullable) implements Serializable {}

/** Where each key sits in a group's fixed words. Made once a plan. */
public final class VarkaKeyLayout implements Serializable {
  static VarkaKeyLayout of(List<VarkaKeyField> keys);
  int words();                       // words a key
  int word(int key);                 // the word its value starts in
  int shift(int key);                // the bit its value starts at
  int bits(int key);                 // 1, 8, 16, 32, 64 or 128
  int nullBit(int key);              // the bit of its null flag, counted over all words; -1 if none
  void pack(InternalRow keys, long[] out);
}

/** The keys of the groups: g's words start at g * 8 * words. */
public final class VarkaKeyStore implements AutoCloseable {
  VarkaKeyStore(VarkaKeyLayout layout, VarkaAggregateMemory memory);
  boolean reserve(int groups);       // false: refused; what is held is unharmed
  void set(int group, long[] words);
  long address(int group);
  InternalRow row(int group);        // one reused row over the words, for the output
  void clear();
}
```

- **The layout.** Values are placed widest first, each at the first word with room; then the null
  bits, one for each nullable key, at the first free bits. A value never crosses a word, but for 128
  bits, which take two whole words. So one nullable `INT` is one word, T3's two are two, and one
  nullable `BIGINT` is two. The last is accepted: it costs 8 bytes a group.
- **A null key has its value bits zero**, so equal keys are equal words.
- `nullable` is that of the original grouping expression, not of a guarded one (3.4).
- This row uses 1 to 64 bits. The 128-bit form and the floats are row 819's.

### 3.2 The start values

815 runs Spark's initial-value projection on each new group. The values are constants of the
functions, so `VarkaAggregateBuffers` runs it once, on group 0 of a scratch buffer, keeps the words
and null bytes as a template, and `append()` copies them. `append` stays the only way to add a
group. This is a change of 815's code and not of its meaning.

### 3.3 The groups

`EJ/VarkaKeyedGroups.java implements VarkaAggregateGroups` holds the partition's present form and
moves it on:

```java
/** One way to find the group of a key. All share one buffers object and one numbering. */
interface VarkaKeyForm extends AutoCloseable {
  enum Took { ALL, TOO_WIDE, NO_MEMORY }
  Took assign(VarkaAggregateBatch batch, ColumnarBatch inputs, VarkaLive selected);
  int group(InternalRow keys);       // -1: no memory; -2: this form cannot hold the key
  InternalRow key(int group);
  /** Takes over groups 0 to n - 1 of `from`; false when memory is refused, `from` then whole. */
  boolean takeOver(VarkaKeyForm from, int n);
  void clear();
}
final class VarkaRangeGroups implements VarkaKeyForm {}      // below
final class VarkaRowKeyGroups implements VarkaKeyForm {}     // 3.5
```

On `TOO_WIDE` it makes the next form, calls `takeOver`, closes the old one and asks again with the
same batch. A form answers `TOO_WIDE` before it adds a group. The order of the forms is fixed: the
range, then the table (row 819), then the map keyed by rows, 3.5. A form never goes back, `clear`
included. All forms share the buffers and the group numbers.

**The range form**, `EJ/VarkaRangeGroups.java`:

- For each key: `lo` and `size`, the least value seen and the length of the range, plus one code at
  its end for null if the key is nullable. `BOOLEAN` has `lo = 0`, `size = 2`.
- `slot = sum((key_i - lo_i) * stride_i)`, `stride_i` the product of the sizes before it, null codes
  counted. All of it fits an `INT`, since the product of the sizes is at most `MAX_SLOTS = 4096`.
- `directory`: an `INT` a slot, the group number or -1. 4,096 of them are 16 KB. The constant is a
  choice, which `VARKA-819.md` part A3 measures against the table: a year of dates is 366 slots,
  eleven years are 4,018.

`assign`, in order:

1. The least and greatest live value of each key, by its width: `NarrowRangeOps` (816 A) or
   `LongRangeOps.leastAndGreatest`. No live value leaves the range as it is. `BOOLEAN` skips it.
2. A value outside the range widens it to the union. The width `hi - lo + 1` is computed with
   `Math.subtractExact`; an overflow is "too wide". If the product of the sizes passes `MAX_SLOTS`,
   the form is left (3.5). Else the directory is filled anew: for each group, its slot from the key
   store. At most 4,096 groups, so this costs less than a batch.
3. `reserve(groups + min(live, slots - groups))` of buffers and key store. After this nothing can be
   refused.
4. `CG/varka/KeySlotOps`: an `INT` slot a row into a scratch segment, in `INT` lanes, a key at a
   time: `first(..)` writes `(key - lo)`, `add(..)` adds `(key - lo) * stride`, one method a width
   (`BIGINT` subtracts in `LONG` lanes and narrows); a nullable key blends its null code in under
   the validity bitmap. A row that is not live gets a slot with no meaning, which step 5 never
   reads. The form with no lanes is the reference.
5. The lookup, scalar: over the words of the selection, all set by a straight loop, mixed by
   `numberOfTrailingZeros`. `g = directory[slot]`; -1 appends a group and stores its key. The number
   goes to `groups`, and -1 to each row that is not live.

`oneGroup()` is true while there is one group, keys or not, so that a batch then takes 816's folds.

`group(InternalRow keys)`, the fallback's way in, packs the row and takes the same steps for one
row, in the same directory.

### 3.4 The grouping expressions in the plan

`VarkaAggregatePlanner` puts each grouping expression in `inputs`, as it does an argument, a bare
column forwarded and a computed one compiled. In order:

1. `KnownFloatingPointNormalized(NormalizeNaNAndZero(e))` and every other expression go to the
   compiler as they are.
2. A computed key that can raise is guarded by the filter alone, `If(condition, key, null)`, as
   `VARKA-815.md` 3.6 step 3 does for an argument. A `FILTER` clause belongs to one function and
   never guards a key.
3. **The types here:** `TINYINT`, `SMALLINT`, `INT`, `BIGINT`, `BOOLEAN`, `DATE`. The others decline
   by name: `FLOAT`, `DOUBLE`, `TIME`, the timestamps, the intervals and the decimals with "key of
   type ..: row 819"; `STRING` and `BINARY` with rows 820 and 821; a non-default collation and the
   complex types with their own words.
4. A literal key, which `GROUP BY 1 + 1` leaves when the optimizer keeps it, declines.
5. `SessionWindow.marker` in a key's metadata, streaming and `PartialMerge` decline.

**An aggregate with keys and no function** (`SELECT DISTINCT`, `GROUP BY` alone) has no expression
whose mode can be read. It is partial where `requiredChildDistributionExpressions` is `None`
(`ES/aggregate/AggUtils.scala:179`), and complete otherwise. Splitting a complete one is safe, since
grouping twice by the same keys changes nothing.

**A complete aggregate with keys** is split by `VARKA-815.md` 3.8. T2 on one partition is one. The
final half asks for a distribution by the keys. The partial node keeps its child's, through
`PartitioningPreservingUnaryExecNode`, so the requirement still holds; a test asks
`ValidateRequirements`. Grouped decimals are `WRITTEN` in Spark in both plans, so the two cases that
3.8 names as different do not arise.

**The form** is always `WRITTEN` with keys (`m10/PLAN.md` 2.4).

### 3.5 The way out: a map keyed by rows

`EJ/VarkaRowKeyGroups.java`. The key is the `UnsafeRow` of the grouping attributes and the value one
long, the group number, in a `BytesToBytesMap` made with the task's memory manager and its page
size. To move into it, each group's key row is appended with the number it has; the buffers stay
where they are, so every function goes on with its state whole, a `DOUBLE` sum too.

- `assign` projects the key columns of each live row to an `UnsafeRow`, looks it up, appends if new.
- `group(InternalRow)` does the same with the row it gets.
- `key(g)` needs the record of a group: per group an `int` index into a list of the pages' base
  objects and a `long` offset, taken from `Location.getKeyBase` and `getKeyOffset` after `append`.
- `append` false gives `NO_MEMORY`. So does the map's constructor, which throws
  `SparkOutOfMemoryError` when its first array is refused: it is caught there.
- **Who frees it.** `BytesToBytesMap` registers no listener; Spark's own user of it does
  (`UnsafeFixedWidthAggregationMap.java:114`). Here `VarkaRowKeyGroups.close` calls `map.free()`,
  which may be called twice. It is called when the iterator ends, and by 3.6 when it does not.

It is slow, one projection and one lookup a row, and always right. Row 819's table takes over the
keys of this row, and then only a string over 16 bytes reaches it, until row 821 deletes it.

### 3.6 Memory

Until row 819 part D the buffers come from the task's Arrow allocator, as in 815, which never
refuses short of an error. So `NO_MEMORY` can only come from 3.5's map. The iterator then throws
`QueryExecutionErrors.aggregateOutOfMemoryError()` (`QueryExecutionErrors.scala:1492`), which is
what Spark throws when its map cannot hold one row (`TungstenAggregationIterator.scala:276`).

**A task that is killed, fails or stops early** never reaches the iterator's end. The cleanup hangs
on the listener that exists: `VarkaBatchLedger.ensureCleanup` (`EJ/varka/VarkaBatchLedger.java:89`)
registers one task completion listener, which closes the open batches, runs the evaluator's cleanups
and **then** closes the Arrow allocator (`:107-122`). So `VarkaAggregateEvaluator` overrides
`onTaskCleanup()` (`EJ/VarkaEvaluatorBase.java:1031`) and closes there, each by `closeQuietly`: the
groups, 3.5's map among them, then the buffers. It calls `ensureCleanup()` before it makes either.

*Why not a listener of its own.* Spark runs completion listeners in reverse order of registration
(`TaskContextImpl.scala:573`), and the ledger's is registered when its allocator is first asked for.
A listener registered before that would run after the allocator has closed, with our buffers still
open, and Arrow's close raises a leak. The hook does not depend on the order. The executor frees
Spark's pages only after all listeners (`Executor.scala:919`), and reports what is left as a leak.

### 3.7 The switch

`spark.sql.codegen.varka.aggregate.grouping.enabled`, internal, `VARKA_AGGREGATE_GROUPING_ENABLED`
beside `VARKA_AGGREGATE_ENABLED`, **false** until row 819's part E. Between this row and 819, an
`INT` key with a long range would run through 3.5, and be slower than Spark, which G6 forbids; and a
partition with more groups than memory would fail where Spark spills. The tests, the probe of row
814 and the benchmarks set it to true. With it false an aggregate with keys declines, "grouping is
off".

### 3.8 The grouped folds

With many groups `prepare` checks and `commit` folds in place. A throw in `commit` fails the task
(`VARKA-815.md` 3.1), so all that can refuse or allocate is done before it: the bound and the
scratch of 3.9 in `prepare`, the room for new groups in `assign`. The folds are scalar loops in
`CG/varka`, one update a row, in row order, over the function's live rows by bitmap words. The state
is a field's segment and its null bytes; `groups` gives the row's group.

| class | methods | for |
| :--- | :--- | :--- |
| `GroupedSumOps` | `countRows`; `addLongs` by argument width; `addDoubles`, `addFloats` | A, B |
| `GroupedRangeOps` | `least`, `greatest` by type | C |
| `GroupedDecimalOps` | `addWords`, `leastWords`, `greatestWords` | D |

- **Counts** add 1. **Integer sums** add with wrapping, as 816 commits after its bound.
- **`DOUBLE` sums and averages, and averages of integers, need no bound here.** The loop is Spark's
  own order and Spark's own operation, `sum + (double) v`, so its bits are Spark's. 816's bound is
  for lanes, which this loop does not use.
- **`min` and `max`** replace only on a strict comparison in Spark's order
  (`SQLOrderingUtil.compareDoubles`), so the first zero and the first NaN stay with no second look.
- **Checked sums** (`BIGINT` under ANSI and `TRY`, both intervals, decimals): the interval of 2, in
  `EJ/VarkaGroupedBound.java`:

```java
final class VarkaGroupedBound {
  /** True if no group can leave [L, U] in this batch; then the interval is widened by it. */
  boolean take(int rows, long least, long greatest);
  /** The interval is not known: the next `take` starts with a pass over the groups. */
  void stale();
  /** No group holds a value: the interval is [0, 0], as it is at first. */
  void empty();
}
```

  `take` is called in `prepare`; widening an interval for a batch that is then declined is safe, as
  a wider interval still holds every sum. **Who says that the interval is stale:**
  `VarkaAggregateUpdate` gets two methods with empty defaults, `buffersWritten()`, which the
  evaluator calls on every update after a batch, or a part of one, went through the fallback, and
  `buffersCleared()`, which it calls after `clear`. The first calls `stale`, the second `empty`. The
  arm for one group writes a sum that the interval has not seen, so its `commit` calls `stale` too.
  (`rowsBefore` cannot serve as the sign: it starts again at a `clear`, so an old value can return.)
  **Every interval contains 0**, the pass's too, since a new group starts there. `take` first tries
  the interval. If it fails or is stale, one pass over the field's groups finds the true least and
  greatest sums, and it tries once more. False declines the batch with `STATUS_SUM_BOUND`. The
  type's guard on `rowsBefore` comes before it, as in 816, and **a batch taken under the guard calls
  `stale`**: its sums grow and the interval has not seen them, so the first `take` past the guard
  must start with a pass. The class works over two longs, high and low, so that decimals share it.
- **`TRY`, and decimals in every mode.** A group that has overflowed is null for good: a decimal sum
  starts at 0 and not at null (`Sum.scala`, `initialValues`), so a null one has overflowed, under
  legacy and ANSI as well, and null plus a value is null. The pass above also counts such groups;
  while there are none, the loop does not look, and under the guard there can be none. Otherwise the
  loop skips a group that has overflowed: `sum` null with `isEmpty` false, or, for an average, which
  has no `isEmpty`, `sum` null.
- **Decimals.** The state has two words, the argument one (to 18 digits) or two. `addWords` adds low
  words, then high words with the carry from `Long.compareUnsigned(sum, addend) < 0`. In `WRITTEN`,
  a bound that holds means that the result fits. `isEmpty` is cleared a row. **`addWords` never
  writes the null byte of `sum`**: it skips the words of an overflowed group and leaves its null, in
  legacy, ANSI and `TRY` alike. An average still counts the row.

`splittable`, `order`, `fields` and `newUpdate` of the functions do not change. Each update chooses
by `batch.oneGroup()`.

### 3.9 Buffers kept several times

Neighbouring rows of one group make each addition wait for the last one's store. `PLAN.md` 2.6 has
the buffers whose order is free kept in a few copies at 64 groups or fewer. It is built as `c`
copies of the state for one batch, on the heap, where `c` is 2 or 4 and section 6 chooses:

- `CG/varka/ReplicatedSumOps`: row `i` adds to `scratch[g * c + (i & (c - 1))]`, a `long[]` of
  `groups * c`, zeroed before. After the loop the `c` copies are added into the buffers.
- **Which groups got a value:** the loop also stores 1 in `seen[g]`, a `byte[]` of `groups`, zeroed
  before. A total of 0 cannot tell "no value" from values that add up to 0. Only a group that was
  seen is merged: its null byte is cleared where null means "no value yet" (an integer sum with no
  `isEmpty`), or its `isEmpty` is cleared. A group that was not seen keeps every byte. A seen group
  that has overflowed (3.8) keeps its null. `count` needs no `seen`: its buffer is never null.
- So the buffers keep the one layout both paths write, and the scratch never outlives a `commit`.
- **For:** `count`; the integer sums, after their bound; decimal sums with an argument of up to 18
  digits, in chunks of 817's `CHUNK[p]` rows. **Not for** floats, the averages of integers (their
  buffer is a `DOUBLE`), wider decimals, `min` and `max`.
- At most four, and not the lane count: the loop is scalar, as the Vector API has no scatter to
  off-heap memory and no lane form of a histogram, and four chains hide a latency of about four
  cycles. **Two copies** may do: for a count, BIPie's two arrays removed the whole loss (1.65 to 1.8
  cycles a row at every number of groups, against 5.4 at one and 2.9 at two; i7-6700, AVX2, read
  from a plot; `READING_GROUPING.md` 6). So the copies are a parameter of the loop, 2 or 4, and
  section 6 chooses.
- `VarkaKeyedGroups.REPLICATED_GROUPS` is the most groups it is used for; 0 turns it off. Its value
  is set by section 6's rule. `setReplicatedGroupsForTesting(int)` chooses a form in a benchmark or
  a test.

#### 3.9.1 The sums of a row together (parts F and G)

Copies are forbidden to a `DOUBLE` sum. This form is not: for each row it adds all the sums, then
goes to the next row. Each sum still takes its own rows in order, from its buffer's value, so the
bits are those of `m10/PLAN.md` 2.3. **That it is exact is our argument and no paper's**; the oracle
of partial rows is the check.

*Why it may pay.* At 32 groups BIPie's scalar loop takes 2.7 cycles a row and sum one column at a
time, 1.67 by row at two sums and 1.35 at eight (i7-6700, AVX2, read from a plot;
`READING_GROUPING.md` 6). Those are integers in C++, and the paper changed the layout and the loop
together. So it is an arm.

- `EJ/VarkaJointUpdate.java`, a shared update of `VARKA-815.md` 3.2. When the task starts,
  `updatesOf` joins the functions by class: those that are `sum` or `avg` of `DOUBLE`, and apart
  from them those whose argument is one word (`sum(BIGINT)`, `sum` and `avg` of decimals to 18
  digits). `count(*)` joins either. It calls each member's `prepare`, and passes `buffersWritten`
  and `buffersCleared` on to each. What its loop needs of a member is a package interface that the
  updates of both sum functions implement:

```java
interface VarkaJoinedSum {
  long sum();             // address of the sum's field, read anew each batch
  long noValue();         // address of the byte that says "no value yet"
  long count();           // address of an average's count, 0 for a sum
  boolean boundHeld();    // whether the last `prepare` took this batch by its bound or guard
}
```

- **One loop for each set of members over the same live rows.** In `prepare` the members are sorted
  by their `VarkaLive`, by identity. Arguments without nulls and without a `FILTER` clause share the
  selection's. `sum(x)` and `avg(x)` of one column with nulls share that column's, and **one count
  of its valid rows a group serves both**. A member alone in its set, or whose bound has not held,
  commits by itself; so does each when there are more groups than `VarkaJointUpdate.JOINT_GROUPS`.
  *Not joined:* two columns with the same nulls, and two columns under one `FILTER` clause.
- **The scratch** is one record a group, on the heap: the sums side by side, in a `double[]` or a
  `long[]`, and one count a group for the whole set. It is filled from the buffers before the loop
  and written back after. At 64 groups and 8 sums that is 512 values each way a batch. A group whose
  count grew loses its "no value yet", as `seen` does in 3.9. The one-word sums start at 0 and are
  added to the buffers in `CHUNK[p]` rows, as in 3.9.
- `CG/varka/RowSumOps`: loops written out for 1, 2 and 4 sums. Others are taken in pieces of 4, 2
  and 1, each piece a pass over the batch.
- **Rows that are not live.** The loop walks the set's bitmap. **Only when the set's `VarkaLive` is
  the selection itself** may it use a spare record instead: group -1 marks the rows that the query's
  filter dropped, and no others; a row whose argument is null, or whose `FILTER` clause is not true,
  keeps its group's number. The record of group `g` is at `g + 1`, so a dropped row adds into record
  0, which is never written back. That saves the walk over the bitmap. BIPie does this with a spare
  group and wins from 30 to 40% of the rows kept at 8 groups, and from 60 to 70% at 12 and 32
  (pp.9-10, Figs.8-10; i7-6700, AVX2, read from plots). It is an arm of its own.

**In lanes (part G, 512 bits only).** Two forms:

- *The sums of a row in one vector:* load, `add`, store on a record of 8 sums. Each lane is a
  function, so the order holds. The columns must first be turned into rows, by rearranging two
  vectors at a time. In JDK 25 this is one instruction only with AVX-512; with AVX2 it is two
  `rearrange` and a `blend`, and a vector of two lanes is refused (`x86.ad:1726-1729`, `:1833-1845`,
  read and not run). So the EPYC 7763 and 128 bits are left out.
- *A register of partial sums for each group:* `compare(EQ)` on the group numbers, then an `add`
  under the mask. It splits a group over the lanes, so it is for `count(*)` and the one-word sums,
  never for `DOUBLE`. By the paper's scale an 8-byte sum breaks even near 15 groups at 512 bits, 5
  at 256 and 2 at 128 [our inference].

### 3.10 What is deliberately unchanged

Every ungrouped fold; the emitter and the IR; Spark's aggregation. No kernel changes, so no op count
is registered. `EXPLAIN` gains the keys' line, which 815's node prints already.

## 4. Files

| file | what | part |
|---|---|---|
| `EJ/VarkaKeyLayout.java`, `VarkaKeyStore.java`, `VarkaKeyField.java` | 3.1 | A1 |
| `CG/varka/KeySlotOps.java` | 3.3 | A1 |
| `EJ/VarkaRangeGroups.java` | 3.3 | A1 |
| `EJ/VarkaAggregateBuffers.java` | the template of 3.2 | A1 |
| `EJ/VarkaKeyedGroups.java`, `VarkaRowKeyGroups.java` | 3.3, 3.5 | A2 |
| `EJ/VarkaAggregatePlanner.java`, `ES/VarkaAggregateRewrite.scala` | 3.4 | A2 |
| `EJ/VarkaAggregateEvaluator.java`, `VarkaAggregateIterator.java` | keys; 3.6 | A2 |
| `SQLConf.scala` | the switch | A2 |
| `CG/varka/GroupedSumOps.java`, `EJ/VarkaGroupedBound.java` | 3.8 | A2, B |
| `CG/varka/GroupedRangeOps.java` | 3.8 | C |
| `CG/varka/GroupedDecimalOps.java` | 3.8 | D |
| `CG/varka/ReplicatedSumOps.java` | 3.9 | E |
| `J/benchmark/VarkaFewGroupsBenchmark.java` | section 6 | E, F, G |
| `EJ/VarkaJointUpdate.java`, `CG/varka/RowSumOps.java` | 3.9.1 | F |
| `EJ/VarkaAggregateEvaluator.java` | `updatesOf` joins | F |
| `CG/varka/RowSumLaneOps.java`, `RegisterSumOps.java` | 3.9.1, lanes | G |

`J` is as in `VARKA-813.md`. **Hand-kept lists:** `aggregates_curated.txt` of row 814, a rule goes
when its last cell fuses, and the probe sets the switch of 3.7; the options table of
`docs/sql-varka.md`; `sql/varka/MAP.md` for the new classes; `sql/varka/ci/suite-times.tsv`.

## 5. Tests, and what each is for

Query tests use `VarkaAggregateOracle` (815): partial rows as bytes, sorted by key. It pins
`spark.sql.execution.aggregate.adaptivePartialAggregation.enabled` to false, Spark's default, so
that Spark gives one row a group; part A2 adds that line.

- **`VarkaKeyLayoutSuite`** (A1): every type and pair of types of this row, null and not: pack, then
  read back; no two fields share a bit; equal keys give equal words, the null with garbage under it
  among them, which fails if the value is not zeroed.
- **`KeySlotOpsSuite`** (A1, and its twin at 128 bits, `ownJvm`): lanes against scalar for each
  width, 0 to 130 rows, null codes, `lo` at `Long.MIN_VALUE` and `hi` at `Long.MAX_VALUE`.
- **`VarkaRangeGroupsSuite`** (A1): random batches against a `HashMap`; the range grows down, up and
  by a null; exactly 4,096 slots stay, 4,097 leave.
- **`each form of grouping expression`** (A2, `ST/VarkaGroupingSuite`): a bare column of each type;
  `a + b`; `year(d)`; `a > b`; `coalesce(a, 0)`; a floating key; a string; a literal; two keys; no
  function at all; each is compiled, or declined with the reason the test states.
- **`a key outside the range`** (A2): `BIGINT` values that leave the range in the first, a middle
  and the last batch, with `count` and, in B, `sum(DOUBLE)` of rows whose order shows: Spark's
  partial rows. *Fails if the move splits a buffer.* A spread of `Long.MIN_VALUE` to `MAX_VALUE`
  fails if the width wraps.
- **`a random fallback between batches`**: 815's hook with keys, so that both paths add groups.
- **`a grouped complete aggregate is split`** (A2): one partition; `ValidateRequirements.validate`
  is true of the plan; AQE on and off.
- **`a key that raises on a rejected row`** (A2): `GROUP BY a div b .. WHERE b <> 0`, ANSI.
- **`sums a group overflow in three modes`** (B): 816's table of sequences, in one group of three,
  the others near the other limit; cut across batches; with a fallback. The case for the interval:
  group 1 near `MAX`, group 2 near `MIN`, small values: taken by the pass, not by the interval.
- **`a grouped bound that fails declines and does not throw`** (B): one batch counted as one
  fallback, no `VarkaAggregateCommitError`, and the next batch folds again after a new pass.
- **`VarkaGroupedBoundSuite`** (B): the program of the results file, with a clear, a fallback and a
  new group between any two batches. The case for 0: all sums near `MAX`, then a new group with
  negative values. The case for the sign: a batch, a clear, a fallback batch of as many rows with
  values near `MAX`, then a batch that must decline.
- **`the interval after the guard`** (B, over `VarkaLongSumFunction` by hand, with no session):
  `sum(INT)` under ANSI, two groups. The test writes group 1's sum near `MAX` through the row view,
  standing for the many rows a guard allows, and hands over batches with `rowsBefore` just under the
  guard. The first batch is taken by the guard; the second crosses it and would overflow group 1:
  `prepare` must answer false. *Fails if the guarded batch leaves the interval at [0, 0].* The same
  for a decimal in D.
- **`a task that stops early leaves nothing`** (A2): `LIMIT 1` over a map keyed by rows, a kill and
  a failure in the middle of a batch, with `spark.unsafe.exceptionOnMemoryLeak` true: no leak from
  Spark or Arrow.
- **`a TRY group stays null`** (B): it overflows, then gets values that would bring it back.
- **`doubles and averages in row order`** (B): 816 B's rows, interleaved over 1, 3 and 100 groups.
- **`the first of equal values stays, a group`** (C): zeros and NaN payloads interleaved.
- **`decimals`** (D): `sum` and `avg` of `DECIMAL(15, 2)` by an `INT` key; every precision from 12
  to 38; a grouped sum of `DECIMAL(38, 2)` that leaves 38 digits and returns, in one group of two,
  legacy, ANSI and `try_sum`: Spark's null or error. *Fails with no bound.* A fallback batch that
  overflows a group, then kernel batches with values for it: still null in each mode. *Fails if
  `addWords` clears the null.*
- **`the replicated form`** (E): each function of 3.9 in both forms over 1, 2, 63, 64 and 65 groups:
  equal buffers, null bytes included. A `DOUBLE` sum never takes it. Batches in which one group has
  only null values, and one has 5 and -5: null and 0. *Fails without `seen`.* Both with two copies
  and with four.
- **`RowSumOpsSuite`** (F): 1, 2, 3, 4, 7 and 8 sums over 1, 3, 16 and 64 groups, 0 to 130 rows,
  against one plain loop a function, compared as raw bits. Values of mixed size and sign, both
  zeros and infinities; a NaN need only be a NaN, since its payload depends on the operands' places.
  *Fails if a sum starts at 0.0 and is added to its buffer after.*
- **`joined sums equal Spark's partial rows`** (F): eight `avg(DOUBLE)`; q1's functions without its
  strings; one argument with nulls; one `FILTER` clause; a batch that sends one member to the
  fallback; a filter that keeps 0, 1, half and all rows. *Fails if record 0 is written back.*
- **`sum(x) and avg(x) of a column with nulls`** (F): one `DOUBLE` column, values other than 0 under
  its nulls, 4 groups, one of them all null, with a filter and without: Spark's partial rows. *Fails
  if the spare record stands for the bitmap.*
- **`which sums join`** (F): a hook counts the sets. Two columns without nulls: one set. One of them
  gets a null in the second batch: none there. *Fails if equal live rows are two objects.*
- **`RowSumLaneOpsSuite`, `RegisterSumOpsSuite`** (G, `ownJvm`): against the scalar loops, at each
  width the JVM has; the register form has no method for `DOUBLE`.

## 6. The measurement

`VarkaFewGroupsBenchmark` (E), 20 million cached rows, one partition, an `INT` key of 1, 2, 3, 4, 6,
8, 16, 64, 256 and 4,096 values, drawn at random, and the 6 values again in long runs. Functions:
`count(*)`; `sum(BIGINT)` under ANSI; `sum(DECIMAL(15, 2))`; `avg(DOUBLE)`, the control, which has
one form. Arms: Spark; Varka in place; Varka with two copies; Varka with four. EPYC 7763, both
widths, dispatched as `VARKA-813.md` 6 says, with the class's name.

**The number of copies** is the one with the lower geometric mean over 1 to 16 groups and the long
runs, for the three functions; within 3% it is two, the smaller scratch. Then:

**The rule for `REPLICATED_GROUPS`.** For each number of groups, take the ratio in place over
replicated, by best times, for the three functions that have both. The constant is the greatest
number of groups up to 64 such that at it and at every smaller one the geometric mean is at least
1.05 and no ratio is under 0.95. If there is none it is 0, and the class stays as the tested
variant.

**Parts F and G** add function sets to the same class: two, four and eight `avg(DOUBLE)` of
different columns, and q1's sums and averages at `DECIMAL(15, 2)` by an `INT` key of four values. F
runs on the EPYC 7763 at both widths and once on a CPU with 512 bits. G runs on a CPU with 512 bits
alone, drawn as `VARKA-825.md` 3.1 draws one. A filter that keeps 50, 90 and 98% of the rows is
timed at 6 groups.

**What drops each arm.** The time is the best time over that of the best arm built so far at the
same shape.

| arm | part | what it asks | dropped if |
| :--- | :--- | :--- | :--- |
| two copies | E | is a smaller scratch enough | the rule above picks four |
| four copies | E | is 64 groups reached | the number of copies above is two, or the rule gives 0 |
| sums of a row, scalar | F | does one loop beat one a function | unless, for at least one of the sets of two, four and eight, it is at most 0.95 at every number of groups from 2 to 16 on the 7763 |
| the spare record | F | does no branch beat the bitmap's walk | over 0.95 at 90 or at 98% kept, or over 1.05 at 50% |
| sums of a row, lanes | G | do lanes beat the scalar row loop | over 0.95 of part F's loop at eight sums, or no 512-bit CPU is drawn in six dispatches |
| a register a group | G | do lanes beat the copies | unless, for `count(*)` or for `sum(BIGINT)`, it is at most 0.95 of the copies at every number of groups from 2 to 8 |

`JOINT_GROUPS` is the greatest number of groups up to 64 such that at it and at every smaller one
from 2 on the scalar arm is at most 0.95, for the same set; with two such sets, the one that reaches
further. One group takes 816's folds. If the arm is dropped it is 0, and the class stays as the
tested variant. No 512-bit CPU in six dispatches: F is decided on the 7763 alone, as it is when the
two differ. **If F's arm is dropped, part G builds only its register form.**

T2 whole: `VarkaTargetQueriesBenchmark` again, with the switch on in its Varka session.

### 6.1 Predictions, registered before the run

1. The replicated form wins at 1 and 2 groups and in the long runs, and is even at 64.
2. T2 is faster than Spark. By how much is not predicted: row 813's times are not known yet.
3. At 4,096 groups Varka still beats Spark, since its lookup is one load from 16 KB.

*Added on 1 January 2027, also before any run:*

4. The gain of the copies ends near 6 groups at random keys, as in BIPie's Fig.2, and two copies do
   as well as four for `count(*)`.
5. The scalar row loop gains nothing for one `avg(DOUBLE)` and gains for four and eight.
6. No prediction for the lanes of part G: turning columns into rows may cost what they save.

*The rule on the second and third:* a section where Varka is slower than Spark goes to the lead with
the ladder of row 813, before row 819's part E turns the switch on.

## 7. Risks

1. *`WRITTEN` is wrong for some grouped path.* `VARKA-817.md` 2.1 has run the ungrouped paths on a
   released Spark; its part A runs the grouped ones. If its result is the third line
   of `VARKA-817.md` 3.7, the planner takes that path's condition into its choice of form, and the
   grouped fold for `HELD` is `addWords` with a third word and no bound; part D adds it.
2. *Runs of sorted dates widen the range each batch.* Each time costs one filling of the directory,
   up to 4,096 stores for a batch of 10,000 rows.
3. *The interval is spent and the pass comes each batch.* That is for sums near a limit, or for so
   many rows that `rows * greatest` passes the range. A pass is one read a group.
4. *The on-heap scratch of 3.9 cannot grow.* It is kept by the update and grown in `prepare`, where
   an error still falls back.
5. *One loop over several columns is a new shape for the JIT.* Four data addresses, one array of
   records and one of counts are in use at once. If it does not compile well, F's arm says so and is
   dropped; nothing depends on it.

## 8. Sequencing

Eight pull requests: A1, A2, then **B and C side by side**, D after B, then E. **F and G, in that
order, are beside the critical path**: no row waits for them, and row 825 takes them in only if they
are merged before its part A. The premises of each:
the part before it is on `master`; `git grep -n "record VarkaKeyField" -- sql/core` finds 815's
record; `STATUS_SUM_BOUND` exists (816 A).

Commands: `build/sbt 'catalyst/testOnly *KeySlotOps* *Grouped*Ops* *ReplicatedSumOps*'`, then
`build/sbt 'sql/testOnly *VarkaKey* *VarkaRangeGroups* *VarkaGrouping* *VarkaAggregate*'`. Parts A2
to E end with the regeneration of the aggregate probe (`VARKA_AGGREGATES_REGEN=true build/sbt
'sql/testOnly *VarkaAggregateCensusSuite'`), the removal of the curated rules no cell needs, and
`dev/varka_aggregate_census.py --check`.

### 8.1 Part A1: packed keys and the range

**Title:** `[VARKA-818] Number the groups of short-range keys without a hash`
**Branch:** `varka-818a1-range-groups` from `master` after 816a merged
**Size:** about 800 counted lines: 430 of code, 370 of tests. Nothing calls it yet.

1. `VarkaKeyField`'s component; `VarkaKeyLayout`, `VarkaKeyStore` and their suite.
2. `KeySlotOps`: the scalar form, the lanes, the suite and its 128-bit twin.
3. `VarkaRangeGroups` and its suite. The template of 3.2, with a test that `append` gives what the
   projection gives for each function there is.

### 8.2 Part A2: keys in the node

**Title:** `[VARKA-818] Group count(*) by integer, boolean and date keys`
**Branch:** `varka-818a2-keyed-node` from `master` after 818a1 merged
**Size:** about 950 counted lines: 460 of code, 490 of tests.

1. The switch, off; the config audit suite.
2. `VarkaRowKeyGroups`, `VarkaKeyedGroups`; `countRows` and the grouped arm of `VarkaCountFunction`.
3. The planner's keys and declines; the rewrite for keys, for no function, for a complete aggregate.
4. The iterator's error and `onTaskCleanup()` of 3.6; the oracle's line; `VarkaGroupingSuite`.

If the count passes 1,000, step 3's complete aggregate and its test become a pull request of their
own, `varka-818a3-grouped-split`, before B.

### 8.3 Part B: sums and averages

**Title:** `[VARKA-818] Sum and average a group, raising where Spark does`
**Branch:** `varka-818b-grouped-sums` from `master` after 818a2, 816b, 816d merged
**Size:** about 750 counted lines: 330 of code, 420 of tests.

`GroupedSumOps`; `VarkaGroupedBound` and its suite; the two methods of `VarkaAggregateUpdate` and
the evaluator's two calls; the grouped arms of `VarkaLongSumFunction` and
`VarkaDoubleSumFunction`, the tests marked B.

### 8.4 Part C: `min` and `max`

**Title:** `[VARKA-818] Find min and max a group`
**Branch:** `varka-818c-grouped-min-max` from `master` after 818a2, 816c merged
**Size:** about 400 counted lines. `GroupedRangeOps` and the grouped arm of `VarkaExtremeFunction`,
every type of `VARKA-816.md` 3.3 but the decimals.

### 8.5 Part D: decimals

**Title:** `[VARKA-818] Sum, average and compare wide decimals a group`
**Branch:** `varka-818d-grouped-decimals` from `master` after 818b, 818c, 817c, 817d merged
**Size:** about 650 counted lines: 280 of code, 370 of tests.

First read the dated note under `VARKA-817.md` 3.7, then risk 1. `GroupedDecimalOps`, the grouped
arms of `VarkaDecimalSumFunction` and of `VarkaExtremeFunction` for decimals, the tests marked D.

### 8.6 Part E: the two layouts, and T2

**Title:** `[VARKA-818] Choose the buffer layout for few groups by measurement`
**Branch:** `varka-818e-few-groups-layout` from `master` after 818d merged
**Size:** about 590 counted lines: 180 of code, 160 of tests, 250 of the benchmark.

`ReplicatedSumOps` with its number of copies, the hook, the benchmark; the runs; the two constants
by section 6's rules; T2's times by `VarkaTargetQueriesBenchmark`; section 9.

### 8.7 Part F: the sums of a row together

**Title:** `[VARKA-818] Add all sums of a row in one loop at few groups`
**Branch:** `varka-818f-row-sums` from `master` after 818e merged
**Size:** about 750 counted lines: 280 of code, 260 of tests, 210 of the benchmark.

1. Premise: `git grep -n "updatesOf" -- sql/core/src/main` finds 815's list of updates.
2. `RowSumOps` and its suite; `VarkaJointUpdate`; the join in `updatesOf`, off while `JOINT_GROUPS`
   is 0; `setJointGroupsForTesting(int)`.
3. The benchmark's sets and arms; the runs; the table of section 6 filled in, each arm kept or
   dropped; the constant; section 9.

### 8.8 Part G: the two forms in 512-bit lanes

**Title:** `[VARKA-818] Time sums in 512-bit lanes for grouping with few groups`
**Branch:** `varka-818g-row-sum-lanes` from `master` after 818f merged
**Size:** about 450 counted lines: 190 of code, 130 of tests, 130 of the benchmark.

1. Read F's result in section 9: it says whether `RowSumLaneOps` is built at all.
2. The ops, their suites, the arms, the run on a 512-bit CPU. A kept form is used only where the
   vector species has 512 bits; a dropped one is deleted, with its numbers in section 9.

## 9. Outcome

Not started.
