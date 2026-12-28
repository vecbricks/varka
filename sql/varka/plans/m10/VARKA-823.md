# VARKA-823: A cheaper handover to rows

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`; `J` is as in `VARKA-813.md`. The key store and
its layout are `VARKA-818.md` 3.1, the buffers `VARKA-815.md` 3.3, the output of the node and its
spill `VARKA-819.md` 3.4 and 3.5.

## 1. Where this came from

The aggregate node ends in rows: one for each group, for Spark's shuffle. With six groups that is
nothing. With as many groups as rows it is paid for every input row, and G6 of `m10/PLAN.md` allows
no shape slower than Spark.

What such a handover costs is known for another node. In
`sql/core/benchmarks/VarkaThroughputBenchmark-jdk25-results.txt`, a projection of chain depth 1
takes 2.2 ns a row when its consumer takes columns, 24.3 when it takes rows, and Spark's own code
20.5. So 22 ns a row are the handover (`m10/SCOPE.md` item 13, which quotes an older run). These are
laptop numbers of September 2026. **What the aggregate's own output costs is not measured**, and
part A measures it before anything is wired in.

## 2. The admission check, done

1. **What the node does today, by plan.** `VarkaAggregateIterator` runs an `UnsafeProjection` over
   `JoinedRow(groups.key(g), view)` for each group (`VARKA-815.md` 3.9). Each field is read through
   two virtual calls and written by `UnsafeRowWriter`, a row at a time.
2. **Both sources are words already.** A key is packed in the words of `VarkaKeyStore`, a buffer
   field lies in a column of 8-byte words with a byte a group for null. No Arrow vector is read.
3. **An `UnsafeRow` of fixed-width fields has one size**: a null word for each 64 fields, then 8
   bytes a field (`UnsafeRow.java:71-73`, `UnsafeRowWriter.java:73-74`), and 16 bytes more for each
   decimal over 18 digits, which are reserved whatever the value (`:197-224`). So row `i` of a block
   stands at `i * rowBytes`, and a column can be written down the block with a fixed step.
4. **The words are not copied as they lie.** The buffers hold an `INT` sign-extended; a row holds it
   zero-extended, since `write(int, int)` zeroes the word first (`:165-169`), and a null field's
   word is 0 (`:114-117`). **Checked now**: of 300,000 random narrow values, copied as they lie
   164,957 would be wrong, and with the mask of 3.2 none is
   (`results/VARKA-823-row-slots.txt`). `UnsafeRow` compares and hashes by bytes, so a wrong upper
   half would split a group in Spark's final aggregate.
5. **A wide decimal's 16 bytes can be computed with shifts.** Spark writes
   `BigInteger.toByteArray()`, the shortest big-endian form, and zeros after it. From the two words
   of the buffer the length and the bytes follow without a `BigInteger`: 3.2 has the formula.
   **Checked now** on 300,767 values up to 38 digits, all the powers of two and their neighbours
   among them: no slot was wrong (the same file).
6. **A string key has no fixed size** in a row. It stays with the projection (3.4).
7. *What the check rejected:* a Spark row format of our own. The consumer above is Spark's shuffle,
   which reads `UnsafeRow`. **The row format does not change**, so the condition of `m10/PLAN.md` 4
   for a stronger planner's review of the format is not met.

*What still needs a run:* part A, with the rule in section 6.

## 3. The design

### 3.1 The writer

`EJ/VarkaGroupRowWriter.java`:

```java
/** Writes groups as UnsafeRows, a block of them at a time, each column down the whole block. */
final class VarkaGroupRowWriter {
  /** Null where a key or a field has no fixed width, or the host is big-endian. */
  static @Nullable VarkaGroupRowWriter of(VarkaKeyLayout layout, List<VarkaKeyField> keys,
      List<VarkaBufferField> fields);
  int rowBytes();
  int blockRows();                   // max(1, BLOCK_BYTES / rowBytes())
  /** Writes groups [from, min(to, from + blockRows())); returns how many. */
  int fill(VarkaKeyStore keys, VarkaAggregateBuffers buffers, int from, int to);
  /** Row i of the block: one reused UnsafeRow, pointed at it. */
  UnsafeRow row(int i);
}
```

- **The block** is one `byte[]` of `BLOCK_BYTES = 32768`, made at the first `fill` (a longer one if
  one row needs it). 32 KB is the first-level data cache of an EPYC 7763; the constant is a choice
  and not measured. It is a `byte[]` because `UnsafeRow.writeToStream` hands an array of
  bytes to the stream with no copy.
- `row(i)` is `row.pointTo(block, Platform.BYTE_ARRAY_OFFSET + i * rowBytes, rowBytes)`.
- **A row lives as long as the projection's did**: until the next one is asked for. A consumer that
  keeps a row copies it, as it must today.

### 3.2 The loops

One private static method a kind of column, each a loop over the groups `from` to `from + n`, over a
`MemorySegment` of the source and `MemorySegment.ofArray(block)`, little-endian. `r` is the row in
the block, `w` its field's offset `nullBytes + 8 * f`.

| source | what is written at `r * rowBytes + w` |
| :--- | :--- |
| a key of up to 64 bits | `(word >>> shift) & mask(bits)`; its value bits are 0 where it is null |
| a field of one word | `value & mask(type) & (b - 1)`, `b` its null byte: 0 or 1 |
| a field or key of two words | the offset and length in the word; the 16 bytes at `slot` |

- `mask(type)` is all ones for 8-byte types and decimals up to 18 digits, 32 bits for `INT`, `DATE`,
  `FLOAT` and the year-month intervals, 16 and 8 for the narrow ones, 1 for `BOOLEAN`.
- **The null words** are written last of all: a loop a word of them, which ORs the bits of its keys
  (from the store's null bits) and of its fields (`(long) b << f`), and stores. A field of a type
  that is never null, `count` or a moment, still goes through its byte, which is 0.
- **The two-word form.** `slot` is `nullBytes + 8 * fields + 16 * k`, `k` counting the two-word
  columns before this one, in the row's order. With `lo` and `hi` the words:

  ```
  bits = hi == (lo >> 63) ? 64 - nlz(lo ^ (lo >> 63)) : 128 - nlz(hi ^ (hi >> 63))
  n = bits / 8 + 1                       the length in bytes
  (h, l) = (hi, lo) shifted left by 128 - 8 * n, as one 128-bit value
  ```

  The word is `(long) slot << 32 | n`; the 16 bytes are `Long.reverseBytes(h)` and
  `Long.reverseBytes(l)`. Where it is null, the word is `(long) slot << 32` and the bytes are 0, as
  `UnsafeRowWriter.java:202-210` leaves them.
- The loops are scalar: a store with a step has no lane form in the Vector API over a segment.

### 3.3 In the iterator (part B)

- `VarkaAggregateIterator` asks `VarkaGroupRowWriter.of` once a task. Null: the projection, as now.
- `next()` returns `row(i)`; only when the block is used up does **`next()`** call `fill`.
  `hasNext()` never fills: a consumer may ask it while it still reads the last row. The metric
  `numOutputRows` counts in `next`, as now.
- **The spill of `VARKA-819.md` 3.5** gets a second writer with a block of its own in place of its
  second projection. The sort above may hold the last row of the first block while `spill` runs, so
  the two must not share one. The spill starts at the first row not yet given out, which is
  `from + i` of the output's block and not the block's end.
- The lock of that section is taken in `next` as before, and covers `fill`. A `fill` allocates only
  the array and asks Spark for nothing, so it cannot call `spill` again.
- `clear` between two pieces comes when the block's rows are all given out, so a block never spans
  two pieces.

### 3.4 What keeps the projection

- an aggregate with no keys: one row, and the held form of a decimal;
- a string or binary key. Its rows differ in size. T1 and q1 have few groups, and **what a grouping
  by many strings loses is not measured**: part A adds one arm for it and only reports it;
- a nanosecond timestamp, if a row before this one made it a key;
- a host that is not little-endian.

### 3.5 What is deliberately unchanged

`UnsafeRow` and its writer; `VarkaColumnarToRowExec` and the filter's row output, whose source is
Arrow vectors: that is the rest of `m10/SCOPE.md` item 13, joining whole-stage code among it, and it
stays in the catalogue. The folds, the table, the emitter: no op count is registered.

## 4. Files

| file | what | part |
|---|---|---|
| `EJ/VarkaGroupRowWriter.java`, in the **test** tree in part A | 3.1, 3.2 | A, moved in B |
| `J/benchmark/VarkaKeyTableBenchmark.java` | the sections of 6 | A |
| `EJ/VarkaAggregateIterator.java` | 3.3 | B |

In part A the class stands in `sql/core/src/test/java/org/apache/spark/sql/execution/`, the same
package, so that main code gains nothing before the measurement; part B moves it with `git mv`.
**Hand-kept lists:** `sql/varka/MAP.md` for the class (B); `sql/varka/ci/suite-times.tsv`.

## 5. Tests, and what each is for

- **`VarkaGroupRowWriterSuite`** (A, `EJ` test tree, no session): for each key type of
  `VARKA-819.md` 3.3 and each field type, null and not, over 0, 1, `blockRows()` and
  `blockRows() + 1` groups: the bytes equal those of `UnsafeProjection` over
  `JoinedRow(keys.row(g), view)`. *The cases a plain copy fails:* a negative `INT`, `SMALLINT` and
  `TINYINT`; a null field over garbage in its word; `-0.0` and a NaN payload in a `FLOAT`.
- **`wide decimals of every length`** (A): `0`, `-1`, `127`, `128`, `-128`, `-129`, `2^63 - 1`,
  `2^63`, `10^38 - 1`, their negatives, null, and 100,000 random ones: the same comparison.
- **`more than 64 fields`** (A): 63, 64, 65 and 130 fields: the second null word.
- **`the last row outlives hasNext`** (B, `ST/VarkaAggregateRowsSuite.scala`): take the last row of
  a block, call `hasNext`, then compare the row. *Fails if `hasNext` fills.*
- **`a spill during output keeps the held row and the rest`** (B): the test of `VARKA-819.md` 5, "a
  sort above the node gets memory", again with a block of 4 rows, set by a test hook, and the spill
  at each row of the block. *Fails if the spill starts at the block's end or shares the block.*
- **`every grouped query of the oracle`** (B): `VarkaAggregateOracle` compares the bytes of the
  partial rows, so 818's and 819's suites run unchanged over the new path.
- **`a string key keeps the projection`** (B), by the counter of the test hook.

## 6. The measurement

`VarkaKeyTableBenchmark` (819 A) gains the family "rows out of the table", a `BIGINT` key, 1,000,000
groups in the table, no input read: only the output is timed. Four shapes: `count(*)`; `count(*),
sum(INT)`, 819's first set of functions; `sum(DECIMAL(15, 2))`, whose buffer has two words; and
`count(*)` by a 12-byte string key, for the report alone. Arms: *projection*, *writer* (not for the
string). Each drains into the sink the class uses already, which counts the rows, and once more into
a sink that reads `hashCode()` of each row, so that the writer's cache effects are not hidden. EPYC
7763, both widths, dispatched as `VARKA-813.md` 6 says, with `VarkaKeyTableBenchmark`.

**The rule for part B.** By best times, at 256 bits, for the first three shapes:

1. `P` and `W` are the times a row of the two arms with the reading sink. `T` is the time a row of
   819 E's arm `varka (SIMD), aggregate node` at 1 row a group.
2. **Built** if `W <= 0.7 * P` in all three and `P - W >= 0.05 * T` for `count(*), sum(INT)`,
   the shape whose `T` 819 measures.
3. **Not built** otherwise. The numbers and this rule go into section 9, the class stays in the test
   tree as a measured variant, the row is Done by its second condition, and item 13 of the catalogue
   gets a dated line with the numbers.

After part B the node's arm is run again at 1, 2, 10 and 1,000 rows a group beside Spark's. If rule
4 of `VARKA-819.md` 6 sent a loss to the owner, the new numbers go to the owner through the lead:
they may take away the reason for an exception.

### 6.1 Predictions, registered before the run

1. `W` is under half of `P`: three loops over arrays against two virtual calls a field.
2. Part B is built, and the node's arm gains at 1 and 2 rows a group and not at 1,000.
3. The reading sink narrows the ratio, since it costs both arms the same.

## 7. Risks

1. *A consumer that keeps a row without a copy.* It would be wrong today too. With a block it may
   seem to work longer and then fail; the test of `hasNext` and the sort's test cover the two known
   consumers.
2. *Two paths of output.* The oracle compares bytes, so a difference between them shows in every
   grouped test.
3. *The layout of a row changes upstream.* `VarkaGroupRowWriterSuite` compares with Spark's own
   projection and fails at the sync that brings it.

## 8. Sequencing

Two pull requests, B after A. Neither blocks another row. Premises of A: `ls
sql/core/src/main/java/org/apache/spark/sql/execution/VarkaPassThroughGroups.java` (819 E), and the
node's arm exists: `git grep -n "aggregate node" -- '*VarkaKeyTableBenchmark.java'`.

Commands: `build/sbt 'sql/testOnly *VarkaGroupRowWriter* *VarkaAggregateRows* *VarkaKey*
*VarkaAggregate*'`.

### 8.1 Part A: the writer, timed beside the projection

**Title:** `[VARKA-823] Time a bulk writer of rows against the projection`
**Branch:** `varka-823a-row-writer` from `master` after 819e merged
**Size:** about 650 counted lines: 260 of the writer, 250 of tests, 140 of the benchmark.

1. `VarkaGroupRowWriter`, one-word columns and the null words first, and the suite.
2. The two-word form, with its test.
3. The benchmark's family. Fill the table once a case by `VarkaKeyTable` over a generated key
   segment, as 819 A's arms do; check first that both arms give equal bytes for the first 10,000
   groups.
4. Dispatch; apply the rule; write section 9 as a dated note with `P`, `W` and `T`.

### 8.2 Part B: the writer in the node

**Title:** `[VARKA-823] Give out groups as rows a block at a time`
**Branch:** `varka-823b-rows-in-blocks` from `master` after 823a merged
**Size:** about 400 counted lines: 130 of code, 270 of tests. **Waits for:** rule 2 of section 6.

1. `git mv` the class to `sql/core/src/main/java/org/apache/spark/sql/execution/`.
2. The iterator's output, then the spill's own writer, the hook for the block's size and the suite.
3. Run the node's arm again; section 9.

## 9. Outcome

Not started.
