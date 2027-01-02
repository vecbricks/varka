# VARKA-820: Strings of up to 16 bytes, as keys and in filters

Code was read at master `c5ada5e16e9`; every `file:line` below is of that commit. Short names are
those of `VARKA-815.md`: `EJ`, `ES`, `CG` and `ST`. The key layout and the range form are those of
`VARKA-818.md` 3.1 and 3.3, the table that of `VARKA-819.md` 3.1.

## 1. Where this came from

T1 groups by a string, `cab_type`, and q1 by two strings of one character. No kernel reads a string
today: a string filter leaves its rows to Spark, and a string key its whole aggregate. Spark takes
70.3 ns a row over a string key without its fast map
(`sql/core/benchmarks/AggregateBenchmark-jdk25-results.txt`). `m10/PLAN.md` 2.7 decides the way: up
to 16 bytes a string is read into one or two longs and is then a fixed-width key.

## 2. The admission check, done

1. **The layout.** A cached string is an Arrow `Utf8` column, a `VarCharVector`: 32-bit offsets and
   bytes. The serializer copies each buffer into one body, 8-byte aligned
   (`ES/columnar/ArrowCachedBatchSerializer.scala`), so a read past the last value may leave the
   buffer. **Every read stays inside `[0, offset of the last row's end)`.**
2. **The loads are right, checked now** on 85,000 random strings of 0 to 16 bytes
   (`results/VARKA-820-string-loads.txt`, with the program). For `n` bytes at `s`, little-endian,
   the bytes past the end zero:
   - *Two overlapping words.* `n > 8`: `w0 = long(s)`, `w1 = long(s + n - 8) >>> 8 * (16 - n)`.
     `n = 8`: `w0 = long(s)`, and `w1 = 0`; it is apart because Java shifts a long by 64 as by 0.
     4 to 7: `w0 = int(s) | int(s + n - 4) << 8 * (n - 4)`, both as unsigned longs. 1 to 3: the
     bytes 0, `n / 2` and `n - 1` at their places. 0: 0. It never reads outside the value.
   - *A padded block.* `long(s)` and `long(s + 8)` with a mask chosen by `n`. It reads 16 bytes
     whatever `n` is, so a row whose block would pass the buffer's end takes the first form.
   - *Assembly*, a loop over the bytes: the reference.
3. **A length must be kept beside the bytes**, since `'ab'` and `'ab\0'` give the same words.
4. **A filter needs no padding.** The literal's length is known, so only rows of that length are
   read, by the first form with `n` fixed.
5. **A computed input has a place already.** `next_day` and `trunc` take a string column through a
   *derived input* (`CG/VarkaDerivedInput.java`): the evaluator computes a value a row before the
   kernel runs, and the kernel reads it as a column. A string test can be one more kind, a `BOOLEAN`
   read by `BoolColumn` (`CG/varka/VarkaCondNodes.java:131`), so `AND`, `OR`, `NOT`, `IF` and
   `CASE` work over it with no new node.
6. **Null tests come out of the same node.** `IsNotNull` of a condition is whether it is known
   (`CG/VarkaConditionCompiler.java:1383`), and a `BoolColumn` is known where the column is not
   null.
7. **Collation.** `UnsafeRowUtils.isBinaryStable` (`:235`) asks whether equality is that of bytes,
   and today only the default collation says yes (`CollationFactory`, `supportsBinaryEquality`). A
   later one could too, and `m10/PLAN.md` decision 4 takes the default alone, so the test is
   `StringType.isUTF8BinaryCollation` (`StringType.scala:60`).
8. **`CHAR(n)`.** A scan pads the column when it reads it, so the cache holds padded values, and a
   literal shorter than `n` is padded as a constant (`ApplyCharTypePaddingHelper.scala:639`). A
   column is wrapped in `StringRPad` only if the literal is longer than `n` (`:632`), or if the
   padding of reads is off.

*What still needs a run:* the price of the loads, part A; what 8 looks like over the Arrow cache,
part B's first step; what a fused string filter does to a query that returns rows, part B's last.

## 3. The design

### 3.1 The loads

`CG/varka/StringLoadOps.java`:

```java
/** The least and greatest length of the live rows, from the offsets, in INT lanes. */
static long lengthRange(long offsets, long validity, int nullCount, int rows);
/** Two words a row and the length in bytes, for live rows of at most 16 bytes. */
static void words(long offsets, long bytes, MemorySegment live, int rows,
    long w0, long w1, long lengths);
/** The first word alone, for rows of at most 8 bytes. */
static void word(long offsets, long bytes, MemorySegment live, int rows, long w0, long lengths);
/** A SHORT a row where every live value has 1 byte or none: 0 for none, else 1 + the byte. */
static void codes(long offsets, long bytes, MemorySegment live, int rows, long codes);
```

Forms `OVERLAP`, `PADDED` and `ASSEMBLY`; `DEFAULT_FORM` is a constant that part A sets. `lengths`
is a byte a row. A row that is not live writes nothing that is read. `codes` has one more form,
taken when the batch has no null and its bytes are as many as its rows with every length 1: the
data is then the array of characters itself, widened in lanes. 818's `KeySlotOps` reads the codes as
a `SMALLINT` column.

**A second user comes later** (1 January 2027): the parsers of milestone 14 read through this class
and bring no loader of their own. They will ask for a third and a fourth word, for texts of 17
to 32 bytes (`m14/PLAN.md` 3.2, row B). Nothing of that is built here, and no part of this row
changes for it.

### 3.2 Filters

**In the compiler**, `CG/varka/VarkaStringMatch.java`, a record `(int ordinal, List<ByteBuffer>
literals)`, equal by its bytes, at most 1,000 literals of at most 16 bytes. `VarkaConditionCompiler
.condArm` (:971) gets arms before the ones there, each for a bare column with a type by item 7:

| expression | condition built, `b` the match's `BoolColumn` |
| :--- | :--- |
| `s = 'x'`, either order | `b` |
| `s <=> 'x'` | `And(b, IsNotNull(b))` |
| `s IN ('x', ..)`, `InSet` | `b` over all the literals |
| the same with a null in the list | `Or(b, CondConst(NULL))` |
| `s IS NOT NULL`, `s IS NULL` | `IsNotNull(b)`, and `Not` of it; `b` with no literal |

`<>` is `Not` of the first already. **Declined, by name:** a comparison of two columns, `<`, `<=`,
`>` and `>=`, a computed string (`StringRPad` too, see part B), another collation, a literal over 16
bytes ("row 821").

**The derived input.** `VarkaDerivedKind` gets `STRING_MATCH(false)`, and `VarkaDerivedInput` a
fourth component, `@Nullable VarkaStringMatch match`, with the old constructor kept. Its key in the
input table is `Integer.MIN_VALUE + k`, `k` its place in a list of matches that `DeclineSink` holds
and `Marks` (`CG/VarkaExpressionCompiler.java:1363`) truncates with the rest. The keys there are now
are small negative numbers, so the two cannot meet. `VarkaDerivedInput.isMatchKey(int key)` says
that `key` is under `Integer.MIN_VALUE + 2^20`, and at 2^20 matches the test declines. **`tables`
(`VarkaExpressionCompiler.java:1342-1348`) decodes every negative key** by `keySourceOrdinal` and
`keyKind`, which are wrong for a match: it asks `isMatchKey` first, takes the match from the sink's
list at `key - Integer.MIN_VALUE`, and the column from the match. The literals are data and not in
the kernel, so its shape, and the cache's key, do not depend on them.

**In the evaluator**, every site that treats a derived input as a 32-bit value:

| site | change |
| :--- | :--- |
| `VarkaKernelRunner` (:175), `VarkaEvaluatorBase` (:450) | takes each `VarkaDerivedInput` |
| `VarkaKernelRunner.fill` (:275-303) | the arm `STRING_MATCH`, below |
| `VarkaKernelRunner.capture` (:583) | `bits[i]` true, and the width a `BitVector` has |
| `VarkaEvaluatorBase.inputWidths` (:923) | `VarkaKernelWarmup.BIT_WIDTH` for a match |
| `VarkaKernelScratch.ensureDerived` (:85) | none: 4 bytes a row is room enough |
| `VarkaEvaluatorBase.isArrowBacked` (:981) | none: a derived input's `VarCharVector` passes |

The arm in `fill` writes the data bitmap by 3.3, copies the column's validity by whole words, and
gives its null count. The runner needs the inputs and not their kinds, to reach the match.

Suites that `switch` on the kind: `VarkaCoverageCompositionFuzzSuite` (:815, :1124).

**The family.** `VarkaFamily` gets `STRING_PREDICATE("string predicate", "stringPredicate", ..)`,
with its switch, so that string tests can be turned off alone.

### 3.3 The match itself

`CG/varka/StringMatchOps.fill(long offsets, long bytes, int rows, Prepared match, long out)`.
`Prepared` is made once a task: the literals by length, each with its two words.

- One literal: `length == n` in `INT` lanes from the two neighbouring offsets, a mask of candidates
  a word of 64 rows; then, over the set bits, the row's words against the literal's. A length of 0
  is done after the lanes.
- Up to 8 literals: the same for each length, the bitmaps joined by `OR`.
- More: each row whose length some literal has is loaded and looked up in a small open-addressed set
  of `(w0, w1, length)`.

A null row's bit is arbitrary, as in a Spark-written `BitVector`; its offsets are valid and equal or
not, so nothing outside the buffer is read.

### 3.4 Keys

A string key is a field of `VarkaKeyLayout` with a **form**, chosen by the greatest length seen in
the partition. A form only grows:

| form | lengths | in the words |
| :--- | :--- | :--- |
| `CODE` | 0 and 1 | for 818's range: 0 for the empty string, else 1 + the byte; stored in 16 bits |
| `W64` | to 7 | 56 bits of bytes and 8 of length, one word |
| `W128` | to 16 | two whole words and 8 bits of length beside the null bits |

- **`CODE` goes through the range form** of 818 as an integer does: q1's flags are `A` to `R` and
  `F` to `O`, 18 by 10 codes. A mix of `CODE` strings, integers and dates shares one range.
- **A batch with a longer value** makes `VarkaKeyedGroups` take a new layout, before any of its rows
  is assigned and once for all its keys: each group's words are read by the old layout and written
  by the new one, and the slots are made from them. Group numbers and buffers stay. Between two
  drains this happens at most twice.
- **When memory is refused there:** everything new is made first and nothing old is touched.
  `VarkaKeyStore.relayout(VarkaKeyLayout to)` gives a *new* store, or null when refused; then a new
  table over it is made and filled; only then are the two swapped in and the old ones closed. If
  any step is refused, the new ones made so far are closed, the old layout stays, and `assign`
  answers `NO_MEMORY`, `group` -1. `VARKA-819.md` 3.4 then drains the groups by the old layout,
  gives the memory back and offers the batch again, with no group left to convert.
- **A value over 16 bytes** moves the partition to `VarkaRowKeyGroups` (`VARKA-818.md` 3.5), which
  is right and slow, until row 821. *It would break G6 for long keys*, so until 821 A the planner
  declines a string key whose type says it can be long: a `CHAR(n)` or `VARCHAR(n)` with `n > 16`,
  read from the attribute's metadata with `CharVarcharUtils.getRawType`. A plain `STRING` says
  nothing and is taken.
- **The kernel path must let strings in.** `VARKA-815.md` 3.9 tests a bare column whose values are
  read by the body of `isArrowBacked`, which admits a `VarCharVector` for a derived input alone. The
  evaluator's own check gets an arm: a column that is a key of a string type passes if its vector is
  a `VarCharVector` with the batch's row count. Without it every batch falls back.
- **The fallback** packs a `UTF8String` by the same words. The output gives a `UTF8String` over a
  byte array made from them.
- Several string keys, and strings with other keys, need nothing more.

### 3.5 What is deliberately unchanged

No IR node and no change to the emitter: a string is never in a kernel. `LIKE`, `substring` and
every other function of strings (decision 4), `min` and `max` of strings, dictionaries, and
`VarkaFilterEvaluator.compactGeneric`, which copies the selected strings of a filter's output. Op
counts: a filter over a match is the existing read of a `BOOLEAN` column.

## 4. Files

| file | what | part |
|---|---|---|
| `CG/varka/StringLoadOps.java` | 3.1 | A |
| `sql/catalyst` tests: `VarkaStringLoadBenchmark.java` | section 6 | A |
| `CG/varka/VarkaStringMatch.java`, `StringMatchOps.java` | 3.2, 3.3 | B |
| `CG/varka/VarkaDerivedKind.java`, `CG/VarkaDerivedInput.java` | 3.2 | B |
| `CG/VarkaConditionCompiler.java`, `VarkaExpressionCompiler.java`, `VarkaFamily.java` | 3.2 | B |
| `EJ/varka/VarkaKernelRunner.java`, `EJ/VarkaEvaluatorBase.java` | the sites of 3.2 | B |
| `J/benchmark/VarkaStringFilterBenchmark.java` | section 6 | B |
| `EJ/VarkaKeyLayout.java`, `VarkaKeyStore.java`, `VarkaKeyedGroups.java` | 3.4 | C |
| `EJ/VarkaAggregatePlanner.java`, `VarkaAggregateEvaluator.java` | string keys, 3.4 | C |

`J` is as in `VARKA-813.md`. **Hand-kept lists:** for the filters, those of
`sql/varka/ADDING_AN_EXPRESSION.md`, the text of `PREDICATE` in `VarkaFamily` and the paragraph of
`docs/sql-varka.md` on what fuses, `VarkaFamilySwitchQuerySuite`'s query a family (:59), and the
rows of `coverage.json` for the five forms; for the keys, `aggregates_curated.txt`; `MAP.md`.

## 5. Tests, and what each is for

- **`StringLoadOpsSuite`** (A; twin at 128 bits, `ownJvm`): every form against the byte loop,
  lengths 0 to 16, at every offset modulo 16, the first value at byte 0 and **the last one ending at
  the buffer's last byte**, in a segment with bounds: *fails for a block read past the end*. Null
  rows between, with garbage offsets not allowed by Arrow left out.
- **`StringMatchOpsSuite`** (B): 0, 1, 8, 9 and 1,000 literals against a `HashSet`; 0 to 130 rows.
- **`VarkaStringFilterSuite`** (B, `ST`): the table the row asks for. Lengths 0 to 16; for each, a
  value equal to the literal, one that differs in the last byte alone, one a byte shorter, one a
  byte longer, `'ab'` and `'ab\0'`; nulls in the column and in the `IN` list; every form of 3.2,
  under `NOT`, `OR`, in `CASE`, in a `FILTER` clause; non-ASCII text; whole and with fallback
  batches. Answers are Spark's, and each plan has its Varka filter. *`'ab\0'` fails if the length is
  dropped; the list's null fails if it is taken as false.*
- **`CHAR(n) is padded`** (B, C): `CHAR(1)`, `CHAR(8)` and `CHAR(16)` columns written by a table and
  cached; literals shorter, equal and with spaces; as filters and as keys.
- **`another collation declines`** (B, C): `UTF8_LCASE`, `UNICODE` and `UTF8_BINARY_RTRIM`, each
  with the reason.
- **`a reproduction holds the match`** (B): a kernel failure over a match is captured and replayed.
- **`VarkaStringKeySuite`** (C): one and two string keys and a string with an `INT`, over the same
  values; the longest value first, last and in a middle batch, over 1, 7, 8, 16 and 17 bytes, which
  passes each border of 3.4: `VarkaAggregateOracle`, and 0 fallbacks. *Fails if a new layout loses a
  group.*
- **`a new layout is refused`** (C): with 819's hook, each request made while the layout changes is
  refused in turn, from `CODE` to `W64` and from `W64` to `W128`, by a kernel batch and by a
  fallback row: the partial rows are Spark's a piece, no group is lost, nothing leaks. *Fails if the
  old store is closed or written before the new one is whole.*
- **`the census of keys`** (C): `STRING`, `CHAR(4)` and `VARCHAR(4)` are `fused`.
- **`T1 and q1 run whole`** (D): over `VarkaTargetData`: no Spark aggregate below the final one, 0
  fallbacks, Spark's answer, ANSI on and off.

## 6. The measurement

**Part A**, `VarkaStringLoadBenchmark` in the catalyst tests, 10,000 rows a call: the three forms of
`words` over lengths of 1, 6, 10 and 16, and of 0 to 16 mixed, with no nulls and with 1 in 31 null;
`word` over 1 to 8; `codes` in its two forms. EPYC 7763, 256 bits, dispatched as `VARKA-813.md` 6
says. *Rule:* `DEFAULT_FORM` is the form with the lowest geometric mean over the five sets with no
nulls, if it loses to no other by more than 1.3 times on any one. If it does, the next.

**Part B**, `VarkaStringFilterBenchmark`: 20 million rows, a string column of 6 bytes, `=` and `IN`
of 3 and of 20, keeping 15% and 85%: under `count(*)`, and returning the rows of an `INT` and a
string column. Spark and Varka, both widths.

*Rule.* Today's numeric filter that returns 85% of its rows takes 63 ms in Varka against Spark's 52
for 2 million rows (`VarkaCountBenchmark-jdk25-runner-epyc7763-fused-count-results.txt`), so a
string filter may lose there too. If a section that returns rows is slower than Spark by more than
5%, string tests are admitted only below an aggregate: `VarkaAggregateRewrite` compiles with the
family on, and `VarkaFilterExec`'s and the projections' compiles have `STRING_PREDICATE` off through
`VarkaAdmission`. If none is, they fuse everywhere.

**Part D:** T1 and q1 by `VarkaTargetQueriesBenchmark`, both widths. At 128 bits q1 has
computed decimal arguments, which a projection declines already (VARKA-597), so its aggregate stays
Spark's there, and the file says so.

### 6.1 Predictions, registered before the run

1. `PADDED` wins on mixed lengths, where `OVERLAP` branches on the length; at one length they are
   within 1.3 times.
2. A string filter under `count(*)` beats Spark in every section.
3. The filter that returns 85% of the rows loses, and the rule's first arm is taken.
4. T1 and q1 are faster than Spark. q1's time is mostly its sums.

## 7. Risks

1. *`CHAR(n)` in a comparison is not what item 8 reads.* Part B's first step, with its rule.
2. *`large` variable-width vectors.* `spark.sql.execution.arrow.useLargeVarTypes` gives a column
   with 64-bit offsets (`ArrowUtils.scala:108`). `isArrowBacked` refuses it a batch at a time. The
   planner declines a string key or test while that setting is on, with the reason.
3. *Row 818's `CODE` range and nulls.* The empty string, null and byte 0 are three codes; the test
   has all three.
4. *A new kind touches many `switch`es.* `javac` names those with no default; the table of 3.2 has
   the rest.

## 8. Sequencing

Four parts. **A first. B and C may then run side by side**: B touches the compiler and the
evaluators, C the groups. D after both. The premises of each: the part before it is on `master`;
`git grep -n "VarkaDerivedKind kind = derived" -- sql/core/src/main` finds the runner's line (B);
`ls EJ/VarkaKeyTable.java` (C).

Commands: `build/sbt 'catalyst/testOnly *StringLoadOps* *StringMatchOps*'`, then
`build/sbt 'sql/testOnly *VarkaString* *VarkaGrouping* *VarkaAggregate*'`.

### 8.1 Part A: the loads

**Title:** `[VARKA-820] Choose how a short string is read into two words`
**Branch:** `varka-820a-string-loads` from `master`
**Size:** about 550 counted lines: 220 of code, 180 of tests, 150 of the benchmark. It may be built
as soon as the milestone opens: nothing calls it.

The ops and the suite; the benchmark; dispatch; the constant by section 6's rule, in the same pull
request.

### 8.2 Part B: equality filters

**Title:** `[VARKA-820] Fuse equality tests of a string column with literals`
**Branch:** `varka-820b-string-filters` from `master` after 820a merged
**Size:** about 950 counted lines: 430 of code, 370 of tests, 150 of the benchmark.

1. **What `CHAR(n)` gives.** Write the `CHAR(n)` test of section 5 first, with a `println` of each
   optimized plan, and run it: `build/sbt 'sql/testOnly *VarkaStringFilterSuite -- -z "CHAR(n)"'`.
   *Rule:* where the comparison is a bare column against a padded literal, go on. Where the column
   sits in `StringRPad(c, n)` with the literal of `n` characters, `VarkaStringMatch` takes the
   literal with its trailing spaces cut one at a time as further literals, down to its last
   character that is not a space: a value equals the padded literal exactly if it is one of them.
   That is right for a value no longer than `n`, which is what a `CHAR(n)` column holds. *Any other
   shape: stop and tell the lead*, with the plan. Remove the `println`.
2. `VarkaStringMatch`, `StringMatchOps` and its suite.
3. The derived input, the arms, the sites of the table; then the rest of `VarkaStringFilterSuite`.
4. The new family brings a config: `build/sbt 'hive/testOnly *SparkConfigBindingPolicySuite'`. Then
   `dev/varka_regen_generated.sh --all`, and the coverage and family suites:
   `build/sbt 'catalyst/testOnly *VarkaCoverage* *VarkaFamilySwitch*'`.
5. The benchmark, and section 6's rule.

If the count passes 1,000, the benchmark with its rule is a pull request of its own,
`varka-820b2-string-filter-rule`, and the family stays off by default until it merges.

### 8.3 Part C: keys

**Title:** `[VARKA-820] Group by strings of up to 16 bytes`
**Branch:** `varka-820c-string-keys` from `master` after 820a, 819e merged
**Size:** about 750 counted lines: 330 of code, 420 of tests.

1. The three forms in the layout and the store, `relayout` with a suite of its own.
2. `CODE` in the range form, then `W64` and `W128` in the table.
3. The planner, with the declines of 3.4 and of risk 2, and the evaluator's arm of 3.4;
   `VarkaStringKeySuite`; the probe and its curated rules, as `VARKA-818.md` 8 has it.

### 8.4 Part D: T1 and q1

**Title:** `[VARKA-820] Time TPC-H q1 and the cab-type query whole in Varka`
**Branch:** `varka-820d-t1-q1` from `master` after 820b, 820c merged
**Size:** about 150 counted lines and results.

The test, the runs, section 9, the two queries' lines in `VARKA-813-queries.txt`. If q1 misses the
owner's target, the ladder of row 813 goes to the lead with the largest step named.

## 9. Outcome

Not started.
