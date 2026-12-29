# VARKA-821: Strings of any length, as keys and in filters

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`. This row widens what `VARKA-820.md` 3.2 to 3.4
built for 16 bytes; the table is that of `VARKA-819.md` 3.1.

## 1. Where this came from

`CHAR` and `VARCHAR` are the most frequent keys of the TPC-DS corpus (`m10/SCOPE.md` 1.3), and row
820 stops at 16 bytes. Of the corpus's 97 `CHAR` columns, 27 are longer than that, and its `VARCHAR`
columns go to 200 (`sql/core/src/test/scala/org/apache/spark/sql/TPCDSSchema.scala`). After 820 a
longer value sends its partition through a map keyed by rows, which is slower than it should be.

## 2. The admission check, done

1. **The table needs no change.** It compares fixed words. If each distinct string of a column has a
   number, a string key is a 32-bit field like any other. 3.1 gives the numbers.
2. **Equal strings, equal numbers.** Under the default collation equality is equality of bytes, so a
   number a distinct byte string is exact, and the key's other fields and null flags stay as they
   are.
3. **The numbers are bounded by the groups.** A string is given a number only when a live row holds
   it, and that row's group exists or is added in the same batch. So the store never holds more
   strings than there are groups, for each string key.
4. **The load of 820 serves the ends.** A string of `n > 16` bytes is read as 8-byte words from its
   start and one more word at `n - 8`, overlapping. No read leaves the value.
5. **`BINARY` takes no design of its own.** `VarBinaryVector` and `VarCharVector` share Arrow's
   `BaseVariableWidthVector`, 32-bit offsets and bytes; Spark's grouping compares its bytes; a
   binary literal compares by `=` as bytes. So it is included, keys and filters. It has no collation
   and no padding.
6. **What the corpus asks.** Its queries group by bare columns, and by `substr(..)` of
   `w_warehouse_name`, `i_item_desc` and `s_city`; some filters test `substr(ca_zip, 1, 5)`. A
   function of a string is out by decision 4 of `m10/PLAN.md`. So "the string keys and string
   equality filters of the corpus compile" is read as: every one over a **bare column** compiles,
   and every other is listed with its reason. Most of the corpus's aggregates sit above joins and
   will not run in Varka whatever the key; the test asks the compiler, not the plan.
7. **What the check rejected.** Storing the string's hash, length and first bytes in the key words
   with a pointer to the rest: the table would then need a compare that follows pointers, a second
   kind of growth, and other code for a key with two strings.

*What still needs a run:* section 6's times. No choice hangs on them but the one named there.

## 3. The design

### 3.1 The pool of a string key

`EJ/VarkaStringPool.java`, one for each string key that has passed 16 bytes:

```java
final class VarkaStringPool implements AutoCloseable {
  VarkaStringPool(VarkaAggregateMemory memory);
  /** The number of each live row's string, added if new. False: memory refused, pool whole. */
  boolean number(long offsets, long bytes, VarkaLive live, int rows, MemorySegment numbers);
  int number(byte[] value);          // the fallback; -1 when refused
  long address(int number);          // of its bytes
  int length(int number);
  void clear();
}
```

- **Three pieces of memory**, each from `VarkaAggregateMemory`, so charged and refused as
  `VARKA-819.md` 3.5 has it: the *slots*, a long each, 32 bits of hash and the number plus one, as
  the table's; the *entries*, 16 bytes a number, the place of its bytes and its length; the *arena*,
  the bytes end to end. Each doubles when full.
- **The arena can move** when it grows, so an entry holds a place in it and not an address.
- **A probe** compares the hash, the length, then the bytes. A refusal happens before the string is
  added.
- **`clear`** empties it with the table, and `release` (`VARKA-819.md` 3.4) frees it. A pool never
  outlives a drain, so numbers never mix.
- 2^31 bytes of arena, or 2^29 strings, count as refused.

### 3.2 Hash and equality of bytes

`CG/varka/StringBytesOps.java`, both scalar, a row at a time:

- `hash(long address, int n)`: start with `n` times a constant; for each 8-byte word, then for the
  overlapped last one, the step `h = (h ^ w) * K1; h ^= h >>> 32`; at the end one more multiply, as
  `KeyHashOps`' form `MULTIPLY` (819). Under 8 bytes the word is 820's.
- `same(long a, long b, int n)`: words, then the overlapped last one.

A loop over 8-byte words has nothing for lanes at the corpus's lengths of up to 200 bytes; no lane
form is built.

### 3.3 The key

`VARKA-820.md` 3.4's table of forms gets a last line: `POOL`, any length, a 32-bit number. When a
batch has a value over 16 bytes, the field takes this form by the change of layout of `VARKA-820.md`
3.4, **the pool being one more new thing**: a new pool is made and each group's string goes from the
words into it in the order of the groups; a new key store gets the numbers; a new table is filled;
then all three are swapped in. If any request is refused, what is new is closed, the old layout
stays whole, and the answer is `NO_MEMORY`, or -1 in the fallback. From then on `assign` calls
`number(..)` for the column and packs the numbers as an `INT`.

- **A pool per column**, so two string keys never share numbers, and one column may be in `POOL`
  while another stays in `CODE`.
- **Refused** in the middle of a batch: `assign` answers `NO_MEMORY`, and 819's 3.4 does the rest.
  Strings the batch added go with `clear`.
- **Output:** `row(g)` reads the number and gives a `UTF8String` over a copy of the bytes, since the
  arena may be freed while the row is used.
- **Pass-through** (819 E) keeps the numbers, since it clears the pool with each batch.

With this no key reaches `VarkaRowKeyGroups` any more. **Part A removes the planner's decline of
`CHAR(n)` and `VARCHAR(n)` keys with `n > 16`** (`VARKA-820.md` 3.4); part C deletes the class, the
last form of `VarkaKeyedGroups`.

### 3.4 Filters

`VarkaStringMatch` loses its limit of 16 bytes. `StringMatchOps` (820) compares the length in lanes
first, as before; for a literal over 16 bytes a candidate then compares `same(..)`. For more than 8
literals the set holds `hash(..)` and the length, and compares the bytes on a match. The limit of
1,000 literals stays; past it the test declines.

A `CHAR(n)` literal is padded to `n` before Varka sees it, up to 100 bytes in the corpus. Rows that
differ from it only in their first word are found at once; rows equal in the text and the padding
read all of it.

### 3.5 `BINARY`

- The key: the planner's arm, `VarBinaryVector` read as `VarCharVector` is, the getter `getBinary`,
  and `VarBinaryVector` in the arm of the evaluator's check that `VARKA-820.md` 3.4 adds. Without
  the last, every batch falls back.
- The filter: the arms of 820's table for `BinaryType`, literals as `byte[]`; `isArrowBacked`
  (`EJ/VarkaEvaluatorBase.java:981`) accepts a `VarBinaryVector` for a derived input.

### 3.6 What is deliberately unchanged

The table, the range form, the folds, the emitter and the IR, so no op count is registered.
Functions of strings, other collations, `min` and `max` of strings, dictionaries across batches.

## 4. Files

| file | what | part |
|---|---|---|
| `CG/varka/StringBytesOps.java` | 3.2 | A |
| `EJ/VarkaStringPool.java` | 3.1 | A |
| `EJ/VarkaKeyLayout.java`, `VarkaKeyStore.java`, `VarkaKeyedGroups.java` | 3.3 | A |
| `CG/varka/VarkaStringMatch.java`, `StringMatchOps.java` | 3.4 | B |
| `CG/VarkaConditionCompiler.java`, `EJ/VarkaEvaluatorBase.java` | 3.4, 3.5 | B |
| `EJ/VarkaAggregatePlanner.java`, `VarkaAggregateEvaluator.java` | 3.3, 3.5 | A |
| `EJ/VarkaRowKeyGroups.java` | deleted | C |
| `ST/VarkaTpcdsStringSuite.scala`, `m10/results/VARKA-821-tpcds-strings.txt` | section 5 | C |
| `J/benchmark/VarkaStringFilterBenchmark.java`, `VarkaStringKeyBenchmark.java` | section 6 | B, C |

`J` is as in `VARKA-813.md`. **Hand-kept lists:** `aggregates_curated.txt`, whose rules for `STRING`
and `BINARY` keys go; the text of `STRING_PREDICATE` in `VarkaFamily` and the paragraph of
`docs/sql-varka.md` that says 16 bytes; `coverage.json`'s rows for a long literal and for `BINARY`;
`MAP.md`; `sql/varka/ci/suite-times.tsv`.

## 5. Tests, and what each is for

- **`StringBytesOpsSuite`** (A): `hash` and `same` against a byte loop, lengths 0 to 64 and 200, at
  every offset modulo 8 for each side, a difference planted at every byte in turn, the value ending
  at the segment's last byte: *fails if the last word is dropped or read past the end*.
- **`VarkaStringPoolSuite`** (A): against a `HashMap<String, Integer>`, 1 to 100,000 strings; two
  strings with one hash, made by a hook that cuts the hash to 4 bits; growth of each piece; memory
  refused at each request in turn, after which the strings held are whole.
- **`VarkaStringKeySuite`** (A) grows: lengths 0 to 64 at every alignment; nulls and the empty
  string among them; values that differ in the last byte alone; the first long value in the first, a
  middle and the last batch; two string keys, one long; `CHAR(20)` and `VARCHAR(200)`; `BINARY`,
  with bytes that are no valid text; a fallback between batches. By `VarkaAggregateOracle`.
- **`memory refused with string keys`** (A): 819's suite of refusals with a long key. Each request
  of the move into `POOL` is refused in turn, the pool's, the store's and the table's: Spark's
  partial rows a piece, and nothing leaks. *Fails if anything old is closed before the swap.*
- **`VarkaStringFilterSuite`** (B) grows: literals of 0 to 64 bytes at every alignment of the value;
  `IN` of 9 and more long literals, two of one length; `CHAR(20)` with a shorter literal; `BINARY`.
- **`the string keys and equality filters of the corpus compile`** (C, `VarkaTpcdsStringSuite`, over
  `TPCDSBase`'s empty tables, `ST/../TPCDSBase.scala:22`). It takes the optimized plan of every
  query of `tpcdsQueries` and `tpcdsQueriesV2_7_0`, subqueries too, and collects each grouping
  expression of a string type, and each `=`, `<=>`, `IN`, `IS NULL` and `IS NOT NULL` with a string
  column on one side and literals on the other. For each it asks the planner's key arm or
  `VarkaExpressionCompiler`. It writes query, expression, answer and reason, held to the committed
  file under `VARKA_TARGETS_REGEN=true`, as `VARKA-813.md` 3.6 does. **It fails if one over a bare
  column declines.** It must not pass on nothing: `m10/SCOPE.md` 1.3 counts 275 references to string
  keys (190 `CHAR`, 71 `VARCHAR`, 14 `STRING`) over its benchmarks. The file's head gives the
  suite's counts by declared type and says what makes them differ, and the suite fails under 200.
- **`the census of keys`** (C): `STRING`, `CHAR(4)`, `VARCHAR(4)` and `BINARY` are `fused` in both
  modes, and no rule of the curated file names 820 or 821.

## 6. The measurement

`VarkaStringKeyBenchmark` (C), 20 million rows, `count(*)` and `sum(BIGINT)`: string keys of 10, 20,
50 and 100 bytes with 100 and with 1,000,000 distinct values, and 820's 6 bytes as the control.
Spark and Varka, EPYC 7763, both widths, dispatched as `VARKA-813.md` 6 says.
`VarkaStringFilterBenchmark` (B) gains literals of 20 and 50 bytes, padded, at 15% and 85%.

*Rule:* a section where Varka is slower than Spark by more than 5% goes to the lead before part C
merges. If it is only the 1,000,000 keys, the numbers join those of 819's rule 4.

### 6.1 Predictions, registered before the run

1. With 100 groups Varka beats Spark at every length. Both hash and compare every byte; Spark also
   builds a row.
2. The gain falls with the length, as the bytes come to be most of the work.
3. A long literal costs a filter nothing where few rows have its length. A `CHAR(n)` column has one
   length for all rows, so there every row is read.

## 7. Risks

1. *Two tables a row*, the pool's and the keys', cost two cache misses at many groups. Section 6
   shows it. A cure is known and not planned: with one string key alone, the number can be the
   group's.
2. *A `STRING` column of very long values* fills the arena before the groups are many. Memory is
   then refused and the rows written out, which is right.
3. *The corpus gives a form not read here*, `StringRPad` over a bare column for one. 820 B's first
   step has the rule; the suite's file shows any other, with its reason, and the lead decides.

## 8. Sequencing

Three pull requests, one after another: B uses A's `same` and `hash`, and C deletes what A and B
replace. The premises: 820 B and 820 C are on `master`; `ls EJ/VarkaRowKeyGroups.java` still finds
the class that C deletes.

Commands: `build/sbt 'catalyst/testOnly *StringBytesOps* *StringMatchOps*'`, then
`build/sbt 'sql/testOnly *VarkaString* *VarkaAggregate* *VarkaKey*'`.

### 8.1 Part A: keys of any length

**Title:** `[VARKA-821] Group by strings and binaries of any length`
**Branch:** `varka-821a-long-string-keys` from `master` after 820c merged
**Size:** about 850 counted lines: 420 of code, 430 of tests.

1. `StringBytesOps` and its suite; `VarkaStringPool` and its suite.
2. The form `POOL`, the move into it, the output, the planner's arm for `BINARY`; the decline by
   declared length goes, with 820's test of it.
3. The tests marked A; the probe and its curated rules, as `VARKA-818.md` 8 has it.

### 8.2 Part B: filters of any length

**Title:** `[VARKA-821] Test strings of any length for equality in a filter`
**Branch:** `varka-821b-long-string-filters` from `master` after 820b, 821a merged
**Size:** about 500 counted lines: 190 of code, 260 of tests, 50 of the benchmark.

1. The limit goes; `same` in `StringMatchOps`, the set over hashes; the arms for `BINARY`.
2. `dev/varka_regen_generated.sh --all`, then
   `build/sbt 'catalyst/testOnly *VarkaCoverage* *VarkaFamilySwitch*'`.
3. The benchmark's new sections, and a run.

### 8.3 Part C: the corpus, and the slow map goes

**Title:** `[VARKA-821] Compile the string keys and filters of TPC-DS`
**Branch:** `varka-821c-tpcds-strings` from `master` after 821a, 821b merged
**Size:** about 600 counted lines, a third of them deletions.

1. **See the shapes first.** `TPCDSBase`'s tables are not cached, so a `CHAR` column may sit under
   the padding of a read. Print the optimized plans of q3, q7 and q19. *Rule:* where a key or a test
   holds a bare column, take it as it is. Where a `Project` below computes that column by the read's
   padding (`readSidePadding`), the column is bare: in Varka's case the cache holds the padded
   values. Where the padding stands inside the key or the test, turn
   `spark.sql.readSideCharPadding` off for the suite, say so in the file's head, and look again.
   Anything else: stop and tell the lead.
2. `VarkaTpcdsStringSuite` and its file. Read each decline and check it against section 2 item 6.
3. Delete `VarkaRowKeyGroups` and its tests. *If the class still has a caller*, name it to the lead
   and leave it.
4. The benchmark, the run, section 6's rule, section 9.

## 9. Outcome

Not started.
