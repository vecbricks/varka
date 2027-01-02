# VARKA-857: Skipping

*Planned on 28 December 2026. Code was read at `db330e477be`; every `file:line` is of that commit.
Two small programs were run against parquet-java for section 2; no code of Spark was compiled.*
`EX`, `EJ`, `PF`, `PQ`, `V2`, `D`, `T` and `J` are the folders that `VARKA-854.md` and
`VARKA-855.md` name; `CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/
codegen`. The classes of rows 853 to 856 are used by name.

## 1. Where this came from

Row E of `PLAN.md`; the design is its 2.4 and, for old files, 2.10. The order of the parts is that
of 2.4: any filter first, a join's Bloom filter, the range solver both ways.

**Done when** the scan drops rows by any filter that Varka compiles and by a join's Bloom filter,
pages without a wanted row are not decompressed, blocks are skipped by whole expressions, and each
filter gives the answer that it gives with all skipping off, on files where Spark loses rows too.

**It is six parts and not three.** Each is under 1,000 counted lines; three would not be. 857a, b
and c are the "first part" that rows 858 and 863 wait for.

## 2. The admission check, done

1. **What Spark pushes down.** `ParquetFilters.createFilterHelper` (`ParquetFilters.scala:1103`)
   makes a Parquet predicate of `=`, `<=>`, `<`, `<=`, `>`, `>=`, `IN`, null tests and three text
   tests, over one bare column and constants; `And`, `Or` and `Not` of those. Not pushed: any
   expression over a column, `INT96`, decimals of another scale or stored as `BINARY`, a `BIGINT`
   constant that is not an `INT` over `INT32`, unsigned integers. None of what is pushed can raise
   an error. Parquet-java tests it, in order, against row-group statistics, Bloom filters or
   dictionaries, and then the page index. The filter above the scan always runs again.
2. **Four ways in which this loses rows**, found by reading and by running:

   - an old calendar file (`LEGACY`): the constant is moved and not the values
     (`ParquetFilters.scala:469`, `:480`). Evidence:
     `spikes/parquet-scan/results/rebase-pushdown.txt`.
   - `TIMESTAMP_MILLIS` and a constant inside a millisecond: the constant is floored (`:515`); any
     constant in whole microseconds is let through (`:988`). `ts < x.0005` becomes `ts < x.000` and
     loses the row `x.000`; `<>` and a negated `=` lose it too. Evidence: by reading; 857a's test 3.
   - `0.0` against `-0.0`: SQL takes them as equal; parquet-java orders them, in statistics,
     dictionary, Bloom filter and page index. `d = 0.0` finds no `-0.0`. Evidence: Spark 4.3.0 with
     default settings, v1 and v2, finds 0 of 1,000 rows of `-0.0` for `d = 0.0` and for `d >= 0.0`,
     and all without pushdown (`spikes/parquet-scan/results/negzero-pushdown.txt`). There the
     dictionary loses them, so a table of one row, which has none, is right. With parquet-java
     1.18.1, which master uses, the statistics and the page index lose them too
     (`float-pushdown.txt` beside it).
   - two stored days that become one (`LEGACY`): as in the first line; a move of the constant has no
     inverse. Evidence: the same file as the first.

   No line for signed zeros was found in Spark's Parquet sources (`git grep -- "-0\.0"`). Apache
   Spark has tickets with open pull requests: SPARK-61739 (constants in the days of 1582 that the
   calendar lacks), SPARK-61738 (precision of timestamp constants) and SPARK-60322 (zeros). The old
   calendars (the first line above) are SPARK-63352, apache/spark#61907, open on 1 January 2027.
3. **What is guarded already**, by parquet-java 1.18.1 where no other is named, so that it needs a
   test and no code of ours:

   - a NaN that the writer left out of least and greatest: without `nan_count` it keeps the block
     for `>`, `>=`, `<>` and NaN constants (`float-pushdown.txt`); for `<` and `=` with a number NaN
     cannot match.
   - a NaN whose bits differ from the constant's, which SQL takes as equal: no level of 1.18.1
     leaves out a block for `=`, `<=>` (pushed as the same `eq`) or `IN` with a NaN. Bloom filters
     hash raw bits, but `BloomFilterImpl`, `DictionaryFilter` and `StatisticsFilter` ask first
     whether a constant is NaN. 1.17.0, in Spark 4.3.0, did not, and its Bloom filter loses such
     rows (`float-pushdown.txt`, last part). So 3.1 has no rule for NaN, and test 5 fails if the
     library goes back.
   - missing `null_count`: `Statistics.isNumNullsSet()` is asked first.
   - deprecated `min`/`max`: taken only where the signed order is the column's, or both are equal
     (`ParquetMetadataConverter.fromParquetStatisticsInternal`).
   - wrong statistics of old writers of strings (PARQUET-251):
     `CorruptStatistics.shouldIgnoreStatistics`.
   - `TIME`: guarded by Spark. Neither a constant below a microsecond nor a column read at under six
     digits is pushed (`TimeTypeParquetOps.scala:163-173`). No constant of `TIMESTAMP_NTZ` is.
   - truncated strings: in the page index the greatest value is rounded up, so both are still
     bounds, and every test pushed is right for bounds.

4. **Filter first exists in Spark for one filter.** `FileSourceScanExec.storageFilters`
   (`EX/DataSourceScanExec.scala:860`) is "filters evaluated by the storage layer to drive
   value-column IO pruning", with its subqueries prepared (`:992`) and normalized (`:1240`). Only
   `might_contain` of a Bloom filter is taken (`ParquetStorageFilter.isSupportedStorageFilter`), in
   v1, off by default. **The field is what this row needs**, so it is used and none is added.
   `StorageFilterPlanning.offeredConjuncts` (`:43`) already gives nothing when the filter reads
   every column of the scan.
5. **The calls into parquet-java** that late reading needs are public and used by
   `PQ/LateMaterializationParquetRecordReader.java`: `setRequestedSchema(List)`, `getRowRanges(i)`,
   `readFilteredRowGroup(i, RowRanges)`, `readRowGroup(i)`, `RowRanges.builder()`. Two of its
   findings hold here: the full projection must be set before `getRowRanges` (`:527`), and a file
   without offset indexes throws `MissingOffsetIndexException` (`:585`).
6. **The filter kernel exists.** `EJ/VarkaFilterEvaluator.filterMask(ColumnarBatch)` gives a bitmap
   and a count; `canRun` (`EJ/VarkaEvaluatorBase.java:671`) says whether a batch can be served.
   **It does not say that the kernel is warm**: that is `kernelReady` (`:886`), which also starts
   the warm-up and can throw `VarkaBatchDeclined`; `serveBatch` asks both, in this order.
   `filterMask` alone asks neither. The evaluator frees its memory when the task ends.
7. **Its compaction cannot be used.** `SelectionVectorOps.compactInts` (`CG/varka`, `:113`) clears
   the destination's validity first and starts at row 0, so it can neither append nor work in place.
8. **Range analysis on the IR** (`CG/varka/VarkaRangeAnalysis.java:287`) has no rule for decimals
   (`:309`), one fixed range for `year` (`:393`), and magnitudes for literals. Its proofs are about
   lanes that wrap. 3.6 says why the solver stands beside it and not on it.

**What needs a run**: the limits of 3.4, set by 857c's benchmark with the rules of section 6.

## 3. The design

### 3.1 The one place for distrust (857a)

`EJ/varka/VarkaPushdownGuard.java`:

    public final class VarkaPushdownGuard {
      /** The filters that may be tested against the stored values of this file. */
      public static Filter[] trusted(Filter[] pushed, MessageType fileSchema,
          List<BlockMetaData> blocks, RebaseSpec datetime, boolean caseSensitive)
      /** Whether no stored date or timestamp of this column can need the old calendar. */
      static boolean allAfterSwitch(ColumnPath column, List<BlockMetaData> blocks)
    }

`pushed` is split at its top `And`s. A conjunct is kept if **every** comparison in it is trusted,
and else dropped whole, never in part, since under `Not` or `Or` a part can be too narrow. `IsNull`
and `IsNotNull` are always trusted. A comparison is trusted if none of these holds:

1. the file's mode is `LEGACY`, the column is a `DATE`, or a `TIMESTAMP` adjusted to UTC, and
   `allAfterSwitch` is false;
2. the column is `TIMESTAMP` in milliseconds and a constant (one of an `IN` too) is no whole
   millisecond: `Instant.getNano` or `Timestamp.getNanos` modulo 1,000,000;
3. the column is `FLOAT` or `DOUBLE` and a constant is `0.0` or `-0.0`;
4. its name is not that of exactly one flat column of the file, by the session's case rule.

`allAfterSwitch`: in every row group of the footer the column's statistics have a least value
(`!isEmpty() && hasNonNullValue()`) at or after `RebaseDateTime.lastSwitchJulianDay()`, or
`lastSwitchJulianTs()` in the column's unit, or `isNumNullsSet()` and the nulls are all its values.
Then no value moves, and the constant must not either. So **after the guard `ParquetFilters` is made
with `RebaseSpec(CORRECTED)` if the mode was `LEGACY`**, and with the file's own mode otherwise:
`EXCEPTION` pushes as it does today, so no query fails that passes now.

It is called where `ParquetFilters` is made, in `PF` and in `V2/ParquetPartitionReaderFactory`, only
if `OPTION` is present: for our reader and for files on the bridge, whose answers are ours too.
Spark's own reader is not changed: SPARK-61739, SPARK-61738, SPARK-60322 and SPARK-63352 are about
it, all in others' hands (`PLAN.md` section 7, question 5). The filter
reaches parquet-java before `ParquetFileReader` is made, as today, so row groups are pruned by it
there, by dictionaries that parquet-java decompresses itself (`VARKA-855.md` 3.2, two modes).

### 3.2 The filter in the plan (857b for v1, 857c for v2)

`EX/VarkaScanFilters.scala`, an object with `def offer(child: SparkPlan, condition: Expression,
fused: Seq[Expression]): SparkPlan`. `VarkaColumnarRule` calls it wherever it puts a Varka node that
holds a filter on `child`: in `rewriteFilter` (`:467`) after it has decided for Varka, and where
milestone 10's aggregate absorbs a filter. It returns `child`, or, if all of these hold, a copy with
`storageFilters` set and the tags copied (`copyTagsFrom`):

- `child` is a `FileSourceScanExec` with `parquetChoice.arrow`, `supportsColumnar`, no
  `normalization` and no storage filter yet (in v2: a `BatchScanExec` over a `ParquetScan` with the
  same);
- `offeredConjuncts(fused, dataAttrs, dataAttrs, accepts)` is not empty. `dataAttrs` are the first
  `requiredSchema.length` attributes; `accepts` refuses a conjunct with a subquery;
- no conjunct of `condition` that is *not* offered can raise, by `VarkaConjunctOrder.canRaise`
  (`:672`, made public). Else a row dropped in the scan could hide an error that Spark raises.

**A filter that reads every column of the scan**, `SELECT count(*) .. WHERE a AND b`, gets no row
filter here: `offeredConjuncts` gives nothing, as the scan has no other column to spare. So in 857b,
c and d such a query reads as it did after row 855, and the filter above does all the work.

- *Block skipping still applies*: 857f sets the block filter whether or not there is a row filter
  (3.7), so row groups and pages are left out by `a AND b`, and the derived filters are pushed.
- *What is lost*: with conditions on different columns, the first could spare part of the second's
  column. That needs a filter in steps, one kernel after another, which is row 863's. **863b closes
  the gap**, if the measurement of 863a says that steps pay: it offers such a filter if it falls
  into two or more groups of conditions that share no column. Nothing is prepared for it here.
- *One group over all columns*, `WHERE a` or `WHERE x + y > 1`, stays as it is for good. Every value
  is needed to decide its row, so the scan could spare nothing, and the kernel would run twice.

**The filter above stays** and sees the rows that are left. If all of them pass, it forwards the
batch without a copy (`VarkaFilterEvaluator.filterCompact`). The scan's filter may let too much
through and never too little: a kernel that is not ready, a batch it declines, or an error inside it
all mean "every row passes", and the filter above decides, and raises, as it does today.

`EJ/varka/VarkaScanFilter.java`, serializable, made on the driver, one a scan: the condition, the
attributes and the ordinals of its columns, the session's emit settings, the metrics. Its transient
evaluator, a `VarkaFilterEvaluator` over the filter's columns alone, is made at the first file of a
task and serves all files of it. `ParquetFileFormat` gets it by a new method `buildVarkaReader`,
which replaces 854's use of `buildReaderWithStorageFilters`: as that one, with an
`Option[VarkaScanFilter]` in place of the storage filters. Spark's reader under the bridge is made
without any.

**Ours or Spark's.** Until 857d the exec's `storageFilters` can still be Spark's own, if its late
reading is on. They are Spark's if every one passes `ParquetStorageFilter.isSupportedStorageFilter`:
`offer` never gives such a filter before 857d, as it holds a subquery and no kernel takes it. A
`private lazy val varkaStorageFilters: Boolean` says so once, for `fileRDD` (Spark's go to the
reader as in row 854, and the file crosses the bridge) and for `storageFilterMetrics` (`:728`),
which gives the two metrics of 3.3 for ours. From 857d on, all are ours and the check goes.

**Switch:** `spark.sql.codegen.varka.parquet.filterFirst.enabled`, internal, `offer` asks it. False
until 857c has set the limits of 3.4, then true. It is the one switch of this row: with it off
`offer` returns `child`, so there is no Bloom filter and there are no ranges either.

### 3.3 The filter in the reader (857b)

`EJ/varka/VarkaFilteredRowGroups.java`: the row groups of one file under a filter.
`VarkaParquetReader` uses it when there is a `VarkaScanFilter` and the file has all its columns.

**One row group, step by step.**

1. Set the full projection; `R` is `getRowRanges(i)`, or all rows if the page index is off. Nothing
   left: next row group.
2. Set the filter's columns alone; `readFilteredRowGroup(i, R)`; `startRowGroup` on their readers.
3. **Windows.** `at` is the number of rows in the output, first 0. A window has `min(BATCH_ROWS -
   at, rows left)` rows. If `at` is 0 the filter's columns are read straight into the output
   vectors, else into a second set of vectors, made when it is first needed.
4. The evaluator's `canRun`, then `kernelReady`, then `filterMask`, over a batch of these vectors,
   whose value count is the window's. `kernelReady` becomes public. "Cannot", "not ready",
   `VarkaBatchDeclined` from either call, or a kernel failure: all rows pass, and the window is
   marked *not answered*. The next window asks again, so the filter starts once the kernel is warm.
5. The rows that pass are packed together (`CompactRows`), in place or behind the `at` rows. Their
   places in the row group go into `RowRuns`, as (first row, count), through the ranges of `R`.
6. Go on with 3 until the output is at least half full or the row group ends. An output batch never
   holds rows of two row groups.
7. If `at` is over 0, read the other columns for the rows of `RowRuns`. **Their bytes are fetched at
   the first such moment of the row group**: if the row group's windows are done by then,
   `readFilteredRowGroup(i, the runs)`, so that only the pages that are needed are read; else for
   `R`. On `MissingOffsetIndexException`: `readRowGroup(i)`.
8. If the row group ends with `at` at 0, its other columns are never read.

So nothing is decoded twice, no more than one batch is held, and a point query fetches only its
pages. **The projection is set again before every fetch**, as it is state of the file reader.
**Both stores are ours to close**, when the row group is done and in `close()`: `ParquetFileReader`
closes only those of `readNextRowGroup`.

`EJ/varka/RowRuns.java`: a growing `long[]` of (first row, count) pairs, ascending, never touching;
`add(MemorySegment mask, int rows, <the place in R>)`, `runs()`, `rows()`, `toRowRanges()`,
`clear()`.

`VarkaColumnReader` gets `read(RowRuns rows, FieldVector to)`. Today's walk, which alternates
between rows to skip and rows to read by the ranges of the row group, takes the runs in place of the
ranges; all else is as it is. So a page without a wanted row is never given to `load`; `takeSize()`
is still called for it.

`D/CompactRows.java`: `fixed(src, srcValidity, mask, rows, width, dst, dstValidity, at)` and
`bytes(...)` for vectors with offsets. Values of 4 and 8 bytes go through `compress` of their lanes;
the others and strings by the set bits of the mask. **In place is allowed**, `at` 0 and equal
addresses: a store never reaches beyond what has been loaded, as the destination is never ahead, and
validity is written by read and change of whole words after the source's word was loaded. The last
part of a vector is written by a scalar loop, so no row after the last is touched.

**What it must not change.**

- *Errors.* A value of another column in a row that is dropped is not decoded and raises nothing, as
  in Spark's late reading. **One exception, row 859's**: a file in `EXCEPTION` mode, which may hold
  a value before the switch in a column that is asked, is read without the scan's filter.
  `VarkaScanFilter` is ignored if `VarkaParquetFile.mustReadEveryRow(...)` is true; the method is
  859a's (its section 3.2). Until 859a merges such files are on the bridge. Whichever of 857b and
  859a merges second adds this call; `git grep -n mustReadEveryRow` in step 0 tells which it is.
- *Metrics.* `numOutputRows` of the scan counts what leaves it. Two new ones, in v2 as
  `CustomSumMetric`: `numRowsDroppedInScan`, and `numPagesSkipped`, data pages of the other columns
  that were passed over or never fetched (from the offset index; pages not fetched count 0 if there
  is none).

### 3.4 When it costs more than it saves (857c)

Two limits, constants of `VarkaFilteredRowGroups` and `VarkaColumnReader`, set by section 6:

- `KEEP_LIMIT`: after the first window of a row group that the kernel answered, if a larger share of
  its rows passed, the rest of the row group is read without the kernel, all rows passing. The next
  row group tries again. So a filter that drops nothing costs one window a row group. A window that
  passed because the kernel was not ready does not count: it says nothing about the filter.
- `RUN_LIMIT`: in one page, if the wanted rows make runs that are shorter on average, the column is
  read from the first wanted row to the last into a buffer and packed by `CompactRows`; else run by
  run. The mask is made from the runs. Delta encodings always take the first way, since a skip there
  decodes anyway.

### 3.5 A join's Bloom filter (857d)

- `FileSourceStrategy.storageFiltersFor` (`:176`) returns `Nil` when our reader was asked, by the
  configuration or the strict option: then Spark adds no marker column, and the test stays in the
  filter above. If the scan then gets Spark's reader for a reason of `VarkaParquetChoice`, Spark's
  late reading is lost there. It is off by default, and `docs/sql-varka.md` says it.
- `offer` accepts, besides the fused conjuncts, a residual one that
  `ParquetStorageFilter.isSupportedStorageFilter` takes, if its value is `xxhash64` with one child,
  a bare column of `INT`, `DATE` or `BIGINT`. v1 only, as a v2 scan cannot hold a subquery. The
  exec prepares the subquery as it does today.
- `EJ/varka/VarkaBloomProbe.java`: `of(BloomFilter filter, DataType key)` and `and(FieldVector key,
  int rows, MemorySegment mask)`, which clears the bit of each row that is null or not in the
  filter. It runs after the kernel and only on rows whose bit is set. It is a scalar loop over the
  vector's memory: `XXH64.hashInt` or `hashLong` with the expression's seed, then
  `filter.mightContainLong`. Spark's own classes give the bits, for all three versions of the
  filter, so nothing can differ. A null filter means that every row passes.
- *Why no lanes.* Each probe needs three 64-bit multiplies and the high half of a fourth, which the
  Vector API does not have, and one load from a large table. Section 6
  says when lanes are tried.
- **It switches itself off** by `KEEP_LIMIT`, counted apart from the kernel's filter; after four row
  groups in a row that it gave up, it stays off for the file.
- The reason "a storage filter is present" goes from `whyBridge`, and its line from
  `VarkaParquetBridgeReasonsSuite`.

### 3.6 What an expression says about a block (857e)

`CG/VarkaBlockRanges.java`, over Catalyst expressions, in exact integers:

    public final class VarkaBlockRanges {
      /** What a column holds in a block: unscaled values, both ends included. */
      public record Range(@Nullable BigInteger lo, @Nullable BigInteger hi, boolean mayBeNull) {
        static final Range ALL_NULL;           // no value at all
      }
      public interface Columns { @Nullable Range of(Attribute column); }  // null: not known
      /** True only if no row of such a block passes and none can raise an error. */
      public static boolean noRow(Expression condition, Columns columns)
      /** Narrower ranges outside of which noRow holds; only columns that got narrower. */
      public static Map<ExprId, Range> narrow(Expression condition, Columns columns)
    }

*Why not `VarkaRangeAnalysis`.* It works on the kernel's IR, where a decimal is two words and a lane
wraps, and only for what fused. A filter of a decimal and a date, the case of q6, would need new
rules for words and pairs. Over Catalyst's expressions a decimal is one integer, one rule holds for
all widths, and a conjunct that no kernel takes is covered too. Milestone 11's facts are not needed.

**The rules.** Each node gives a range, or "true, false, null" flags for a condition, and whether it
can raise. "Not known" is always allowed.

- column: from `Columns`; types: integers, `DATE`, decimals, `TIMESTAMP`, `TIMESTAMP_NTZ`, `TIME`,
  intervals. Others not known.
- literal: one value, or null.
- `+`, `-`, `*`, unary `-` of integers and intervals: the exact interval, from the corners. If it
  leaves the type: not known, and it can raise.
- `+`, `-`, `*` of decimals: the same, on unscaled values brought to one scale, if the result's
  scale is the exact one and the interval fits its precision. Else not known, and it can raise.
- `DateAdd`, `DateSub`: as `+`; past `INT`: not known.
- `Year(d)`, `TruncDate(d, literal)`, a cast of an integer or decimal to a wider one that keeps
  every value, `DATE` to `TIMESTAMP_NTZ`: they never fall as the input rises: the node itself is
  evaluated at both ends. **If either evaluation throws: not known, and it can raise.** `trunc` does
  for the first days of the type (`checkTruncDate`), the cast for days whose microseconds pass a
  `BIGINT`. The values that fail lie at the outer ends of the type, so if both ends pass, no value
  between them fails. No exception leaves `noRow` or `narrow`.
- `=`, `<=>`, `<`, `<=`, `>`, `>=`, `IN` and `InSet` of literals: by the ends.
- `IS NULL`, `IS NOT NULL`, `AND`, `OR`, `NOT`: by the flags, SQL's three values.
- `KnownNotNull`, `Alias`: the child's.
- any other: not known; it can raise if `VarkaConjunctOrder.canRaise` says so.

How they are used:

- An `AND` can raise if a side can. That gives up some blocks and needs no thought about order.
- **On "maybe"** the widest known range is halved and both halves must say "no row": three times, so
  at most eight evaluations. This handles a column that occurs twice.
- **`narrow` is the way down.** For each column in turn, the largest `a` is searched by halving
  such that `noRow` holds with the column in `[lo, a - 1]`, and the least `b` from above. It starts
  at the ends that are known, or the type's. It repeats over the columns until nothing changes, at
  most three times. **It rests on `noRow` alone**: each end it returns was itself asked. So no
  inverse is needed and a function that is not monotone can only make the result wider.
- The null row is asked apart: a range for column `c` is returned only if `noRow` also holds with
  `c` as `ALL_NULL`. So `d IS NULL OR year(d) <=> 2024` gives nothing.

**Proofs.** `sql/varka/proofs/block_ranges.smt2`, a new file from
`VarkaBlockRangesFile.java` beside `VarkaRefinementFile.java`, over SMT's integers: one lemma a rule
and direction (sum, difference, product by corners, each comparison at the ends, the flags of `AND`,
`OR`, `NOT`), and two for the calendar: the first day of a year rises with the year; the last
multiple of a period at or before `x` never falls as `x` rises. Each has a twin that must be `sat`,
as the files there have. A cast's rule is the identity on unscaled values times a power of ten. Z3
and cvc5 run before a release and in the proofs job, never in a query.

### 3.7 Where the ranges are used (857f)

**How they travel.** `VarkaScanFilter` gets two more fields, the block filter and the derived
filters, and its row filter may be empty. The exec makes one if it has storage filters *or* a block
filter; `offer` sets the block filter on every scan of ours, also where 3.2 gives no row filter. In
that case `VarkaParquetReader` reads batches as it did before this row, from the row groups and
pages that are left. The derived filters are not stored in the plan: `fileRDD` asks `narrow` again
on the driver, which gives the same answer, and lists those that are no conjunct of the block
filter.

**Down, at planning.** `VarkaScanFilters.offer` calls `narrow(condition, nothing known)` when no
conjunct has a subquery. For each column that got narrower on a side it makes `c >= literal` or `c
<= literal`, and adds those that the scan does not have to `dataFilters` of the copied exec (v1) or
to `pushedFilters` of the copied `ParquetScan` (v2). They show in `EXPLAIN` under `PushedFilters`,
pass the guard of 3.1 and prune by all that parquet-java has. The condition above is unchanged.
*A file in `EXCEPTION` mode* may hold an old day in a block that only a derived filter would prune,
where Spark reads it and fails. So `VarkaScanFilter` lists the derived filters, and for a file for
which `VarkaParquetFile.mustReadEveryRow` is true (`VARKA-859.md` 3.2; it gets both rebase specs, so
it sees an `INT96` column in its own mode) they are taken out before `trusted` is called, and "up"
is off. Both call sites do it, for files on the bridge too. **857f waits for 859a**, which makes the
method, so there is no time at which nobody asks. *Only for our reader*: with Spark's, a date made
this way would meet the bug of 2.10 in queries that answer rightly today.

**Up, for each row group**, in `VarkaParquetReader`, before step 1 of 3.3, with a scan filter or
without: `VarkaBlockStatistics implements Columns` (new, `EJ/varka`) over the row group's
statistics. If `noRow` holds, the row group is passed over. Else `narrow` starts from these ranges,
and for each column that got narrower and has a column index, the pages whose range lies outside are
left out; the row ranges of the columns are intersected with `R` (`RowRanges.intersection`, and
`builder().addSelectedRange`).

**What gives a range.** Row-group statistics, the page index and dictionary entries all hold
*stored* values; literals and ranges are in *Spark's internal* unit. `VarkaBlockStatistics` turns an
end into an exact integer from its bytes (`Statistics.getMinBytes`, the index's buffers:
little-endian for `INT32` and `INT64`, big-endian with sign for fixed bytes), then into Spark's unit
by this table, always in `BigInteger`, before anything is compared:

| type read | literal and range | stored | an end becomes |
| :--- | :--- | :--- | :--- |
| `TINYINT`, `SMALLINT` | number | number | itself; no range if outside the type |
| `INT`, `BIGINT` | number | number | itself; no range if unsigned |
| `DATE` | days | days | itself; `LEGACY`: rebased, below |
| `TIMESTAMP` | micros | micros; millis | itself; times 1,000. `LEGACY`: below |
| `TIMESTAMP_NTZ` | micros | micros; millis | itself; times 1,000 |
| `TIMESTAMP_NTZ` | micros | `DATE`, days | as `DATE`, then times 86,400,000,000 |
| `TIME(p)` | nanos of the day | micros; nanos | times 1,000; itself. Then cut to `p` digits |
| year-month interval | months | months | itself |
| day-time interval | micros | micros | itself |
| `DECIMAL(p, s)` | unscaled at `s` | unscaled at the file's scale `f` | times 10^(s - f) |
| `DECIMAL(p, s)` | unscaled at `s` | plain integer | times 10^s |

- *No range*: all other types; `INT96`; decimals stored as `BINARY`; any other annotation, such as a
  timestamp in nanoseconds; a pair on the bridge; an end that leaves the type.
- *The dictionary* is not read for ranges. Parquet-java's dictionary filter compares its entries
  with the *pushed* constant, which `ParquetFilters` has turned into the stored unit; where that is
  not exact, 3.1 drops the filter, and for `TIME` Spark does (section 2, point 3).
- *`TIME`*: the cut to `p` digits is what the reader does to each value, and never falls.
- *`LEGACY`*: a `DATE` has no range if its least value is before year 1 (`-719164`); else both ends
  go through `rebaseJulianToGregorianDays`, which never falls from there on. A `TIMESTAMP` has one
  only if its least value is at or after `lastSwitchJulianTs()` in its stored unit.
- *Nulls*: `mayBeNull` is true unless the null count is known to be 0. Statistics that are missing
  or `isEmpty()`: no range. A page whose index entry is a null page: `ALL_NULL`.
- **A column that the file lacks** is not known, and not `ALL_NULL`: it reads as its default
  (`ResolveDefaultColumns.existenceDefaultValues`), or as null. Its derived filter is not pushed
  either, as `ParquetFilters` finds no such field.

The condition of this step is the filter above the scan without its conjuncts that hold a subquery;
if one of those can raise, this step is off. It travels in `VarkaScanFilter`
beside the kernel's conjuncts, as an expression over the scan's attributes; **in the plan** it is
found in the node above, and the exec's `storageFilters` does not show it, so two scans under
different filters could be reused for each other. So the exec gets it as a second new last argument
`blockFilter: Option[Expression] = None`, normalized in `doCanonicalize`, and `ParquetScan` the
same field in `equals`.

### 3.8 What is deliberately unchanged

Spark's reader and what it pushes down. Files are not dropped by footers on the driver. The
order of the filters by time saved is row 863's, as are ranges given to the compiler (2.4, "what is
left helps the kernel"). Parquet's own Bloom filters stay as parquet-java reads them. Floating point
has no range rule. Codes in the scan's filter are row 858's. No kernel changes, so no op counts.

## 4. Files

- a: `VarkaPushdownGuard`. Changed: `PF`, `V2/ParquetPartitionReaderFactory`.
- b: `VarkaScanFilters.scala`, `VarkaScanFilter`, `VarkaFilteredRowGroups`, `RowRuns`,
  `CompactRows`. Changed: `VarkaColumnarRule`, `DataSourceScanExec`, `PF`, `VarkaParquetReader`,
  `VarkaColumnReader`, `VarkaConjunctOrder`, `VarkaEvaluatorBase` and its two subclasses
  (`kernelReady` public), `SQLConf`.
- c: `VarkaScanFilterBenchmark`. Changed: `V2/ParquetScan`, the factory, `BatchScanExec`'s copy in
  `offer`, the limits, `SQLConf`.
- d: `VarkaBloomProbe`. Changed: `FileSourceStrategy`, `VarkaScanFilters`, `whyBridge`.
- e: `VarkaBlockRanges`, `VarkaBlockRangesFile`, `block_ranges.smt2`. Changed:
  `VarkaProofFilesSuite`.
- f: `VarkaBlockStatistics`. Changed: the two call sites of `VarkaPushdownGuard`, `VarkaScanFilter`,
  `VarkaScanFilters`, `DataSourceScanExec`, `ParquetScan`,
  `VarkaParquetReader`.

Hand-kept lists: `FileSourceScanExec.doCanonicalize` and `ParquetScan.equals` (c, f); the reader's
section of `docs/sql-varka.md` (b to f); `sql/varka/MAP.md` (b, e); `sql/varka/proofs/README.md`
(e); `parquet_excluded.tsv` of row 854, whose stale lines fail. A new configuration needs
`build/sbt 'hive/testOnly *SparkConfigBindingPolicySuite'` (b).

## 5. Tests, and what each is for

**Two rules for all of them.** The right answer is the same query with
`spark.sql.parquet.filterPushdown` off, this row's switch off and `spark.sql.parquet.impl=spark`.
And since the filter above would hide a skip that did not happen, **each test also asserts a count**
that shows it happened: row groups or rows read, `numRowsDroppedInScan` or `numPagesSkipped`. Ours
is read as `parrow`.

857a, `VarkaPushdownGuardSuite`:

1. `oldCalendarLosesNoRow`: the files and filters of `rebase-pushdown.txt`, dates `-354221` and
   `-141427` and both timestamps. Until row 859 these files are bridged, so this test asks for
   `format("parquet")` with the configuration `varka`. *Fails today.*
2. `modernDatesInOldFilesAreStillSkipped`: a file marked 2.4.8 with days of 2020 in two row groups:
   one row group is read. With one day of 1500 in the second: both are. *Fails if the guard drops
   every date.*
3. `insideAMillisecond`: a `TIMESTAMP_MILLIS` file of three row groups, `x.000` alone, `x.001` alone
   and both, as `<>` prunes only a group of one value; `<`, `<=`, `>`, `>=`,
   `=`, `<>`, `NOT (=)`, `IN` against `x.0005`, before and after 1970. *Fails today for `<` and
   `<>`.*
4. `signedZeros`: the eight queries of `float-pushdown.txt` and those of `negzero-pushdown.txt` with
   its 1,000 rows, the footer showing a dictionary; `FLOAT` too. *Fails today.*
5. `whatIsGuardedAlready`: one file a line of 2.3. Footers are written with
   `ParquetMetadataConverter` over changed `FileMetaData`, as no writer makes them: no `nan_count`
   with a hidden NaN and `d > 5`; a stored NaN of other bits (`0xfff8000000000001`, `0xffc00001`) in
   a plain column with a Bloom filter, which the test requires to be there, against `=`, `<=>` and
   `IN` with a NaN; no `null_count` and `IS NULL`; `min`/`max` alone on a string column with bytes
   over 127; `created_by` of parquet-mr 1.7 with wrong string statistics. The test reads each footer
   back and requires what its name says. Strings over 64 bytes in a page index.
6. `aPartOfAnOrIsNotKept`: `i > 5 OR d = 0.0` reads all row groups. `i > 5 AND d = 0.0` prunes by
   `i`.

857b, and by subclass c for v2:

7. `VarkaCompactRowsSuite` (in `D`): against plain Java, all masks of 16 rows, then random; widths
   1, 2, 4, 8, 16 and strings; in place and behind `at` 0 to 70; the row after the last is
   unchanged; run once at 128 bits in a child JVM. *In place fails for a store that passes the
   load.*
8. `VarkaRowRunsSuite`: random masks over random ranges against a `BitSet`.
9. `VarkaScanFilterSuite.kindsOfFilter`, for the types and encodings of 855d in 857b, and for
   strings, decimals, small integers and delta pages from 857c on, which waits for them:
   comparisons, `IN`, arithmetic, `CASE`, `month(d) = `, conditions of two columns, nulls; kept
   shares of 0, one row, 1%, half and all; rows sorted and not; the other columns of every type;
   several row groups, page index on and off; the configuration
   `spark.sql.codegen.varka.warmup.enabled` is false, so that the kernel serves at once.
   `numRowsDroppedInScan` is the count of rows that fail.
10. `...aBatchFromManyWindows`: 1% kept over 40 windows, a nullable column among the filter's; with
    a string there from 857c on. *Fails if a second window overwrites the first.*
11. `...pagesAreNotDecompressed`: a filter with one row in a page's middle: `VarkaPageCodecs` counts
    loads in tests; one page a column. And without offset indexes (a file whose footer has them cut
    out): right answer, all pages fetched, still one loaded.
12. `...errorsAreSparks`: ANSI; `10 / b > 1 AND a = 5`, in both orders, with a zero in a row that
    the other conjunct drops; an overflow in a kernel; a partition column in a conjunct that can
    raise. Same rows or same error class as Spark with the scan's filter off.
13. `...aFilterOverEveryColumn`: `count(*)` with one condition and with two on two columns:
    `storageFilters` is empty, the answer is Spark's. `...switchOff`: the same for any filter.
    `...whileTheKernelWarms`: warm-up on and a new shape, as `VarkaWarmupEndToEndSuite` does it. The
    first run drops no row in the scan and is right; when the kernel is warm the next run drops
    them. *Fails if the scan asks `canRun` alone*: the first run would drop rows with a cold kernel.
    And a warm-up that ends inside a row group: `KEEP_LIMIT` has not switched the filter off (857c).
14. `...reuse`: a union of one scan under two filters, with exchanges: two scans, right answer.
15. `VarkaParquetMemorySuite` and `VarkaParquetCorruptSuite` once more with a filter.

857c: `VarkaScanFilterSuite.shortRunsArePacked` and `...givesUp`, each with its limit set by a hook
so that both sides of it are taken, seen by a count in the reader. Tests 9 to 15 in v2.

857d, `VarkaBloomProbeSuite`: `and` against `BloomFilterMightContain.eval` for versions 1 to 3, all
three key types, nulls, one word and many. `VarkaScanFilterSuite.joins`: Q-join as `parrow` with the
thresholds of `VARKA-853.md` 3.2: rows dropped over 0, Spark's answer; Spark's conf for late reading
on and off; the subquery reused by `MergeSubplans`; `...bloomStaysOff` where every key matches.

857e, `VarkaBlockRangesSuite` (JUnit, `CG`): **random conditions from the nodes of 3.6 over small
ranges, each decided and then compared with every row of the ranges**, evaluated by Catalyst, ANSI
on and off: if `noRow` says true, no row passes and none raises. **Ranges at both ends of each type
of 3.7's table**, one to three values wide and up to the whole type, for every node: no exception
comes out, and where a row raises `noRow` is false (`trunc` at the least `DATE`, the cast to
`TIMESTAMP_NTZ` at both ends). *A rule planted one too narrow must
be caught*; the test plants each rule's end once. `narrow`: the same, over what lies outside the
result. `Year` and `TruncDate`: each day from -10 to 10,000 against the day before.
`VarkaProofFilesSuite` for the new file.

857f, `VarkaBlockSkippingSuite`, ours as `parrow`:

In tests 16, 19, 20 and 23 the year is compared with `<=>`. Spark itself turns `year(d) = 2024` into
bounds of `d` and pushes them (SPARK-62680, `UPSTREAM.md` entry 13), so with `=` they would pass, or
fail, without a line of this part.

16. `down`: `year(d) <=> 2024` shows both bounds in `PushedFilters` and reads one row group of four;
    `dec * 2 < 10`; `d IS NULL OR year(d) <=> 2024` shows none.
17. `up`: `price * qty > 100`, ANSI on, over row groups where it holds nowhere, somewhere, and where
    the product can overflow in one row: the last is read, and raises.
18. `pagesOfTwoColumns`: columns with pages of different lengths; rows read are those of the
    intersection. *Fails if ranges are united.*
19. `oldCalendarByRanges`: test 1's files in `LEGACY` with `year(d) <=> 1000`; right rows. *Fails if
    the bounds are not moved.* With one day before year 1: nothing skipped. And
    `TIME(3)` over stored microseconds with `t = '12:00:00.100'` where `.1005` is stored. As
    `parrow`, since 857f waits for 859a.
20. `anOldDayStillRaises`: a file with no Spark version, mode `EXCEPTION`, a row group of 1500 and
    one of 2024; `year(d) <=> 2024` raises Spark's error. *Fails if derived filters are kept.*
21. `everyUnit`: a line of 3.7's table each, a filter that keeps one of three row groups and one
    that keeps a boundary value: `t < TIME'12:00:00'` and `t = TIME'12:00:00.000001'` on `TIME(6)`
    in microseconds, `TIME(9)` in nanoseconds, `TIMESTAMP_NTZ` in millis and from `DATE`, a decimal
    at a larger scale. Rows, and row groups read. *Fails if statistics in microseconds meet a
    literal in nanoseconds.*
22. `aMissingColumn`: `ALTER TABLE ... ADD COLUMN c INT DEFAULT 5` over old files, `c = 5`, `c = 6`,
    `c IS NULL`, and the same without a default: Spark's rows. *Fails if a missing chunk is taken
    for nulls.*
23. `everyColumnInTheFilter`: `count(*) .. WHERE k = 7 AND year(d) <=> 2024` over sorted files:
    `storageFilters` is empty, and still one row group of four is read. *Fails if the block filter
    is set only beside a row filter.*
24. `switchedOff`: with the switch off none of this happens.

## 6. The measurement

**857c, `J/benchmark/VarkaScanFilterBenchmark`**, two million rows, Snappy: the kept share (0, 0.1%,
1%, 10%, 25%, 50%, 75%, 100%) by run length of kept rows (1, 4, 16, 64, 1,024) by one other column
(`BIGINT` from a dictionary, plain `DOUBLE`, plain `STRING`, delta `INT`) and by eight. Arms: scan
filter off; on, run by run; on, always packed; each with no limits. Both `RUN_LIMIT` and
`KEEP_LIMIT` come from here.

- *Rule for `RUN_LIMIT`*: the shortest measured run at which "run by run" is no slower than "packed"
  for each of the four types; the largest of the four; the larger of the two widths.
- *Rule for `KEEP_LIMIT`*: the largest share at which "on" is no slower than "off" for one column
  at run length 1; not over 75%. If no share passes, it is 0.1% and section 9 says so.
- Then the default becomes true if Q-wide, Q-point and q6 of row 853 are faster with it than
  without, in one run, and none of the columns' own queries is slower by over 3%.

Dispatch, once as below and once with `-XX:MaxVectorSize=16` added:

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" \
      -f class="VarkaScanFilterBenchmark,VarkaParquetWideBenchmark,VarkaParquetLineitemBenchmark" \
      -f extra-java-options="--add-modules jdk.incubator.vector"

**857d**: Q-join, arms `varka` and `spark`, late reading off and on. *Rule*: `varka` is faster than
both of Spark's. If it is not, profile it; if the probe is over a third of the time, the lead files
a row for a probe by lanes, with the profile. The part merges if it is faster than `varka` before.

**857f**: a section of the same benchmark: `year(d) <=> 1995` and `price * qty > 100` over sorted
and unsorted files. And `VarkaBlockRangesBenchmark` is not written: *rule*, the time for a file of
100 row groups in which nothing is skipped may not grow by over 1%; the arm "off" beside "on" shows
it.

### 6.1 Predictions, registered before the run

1. Q-point on the sorted file gains the most and Q-wide (1% kept, at random) a little: nearly every
   page has a wanted row, and the gain is in values not decoded.
2. `RUN_LIMIT` is between 4 and 32, and larger for dictionary codes than for plain values.
3. q6 gains under a fifth: three of its four columns are in the filter.
4. `narrow` changes no time that can be seen; of the six queries none gets a new bound.

## 7. Risks

1. *A lost row.* Every test asserts against no pushdown at all; row 867's fuzzer draws the filters
   and files of tests 1 to 5 as well.
2. *Too many small batches* when few rows pass. Step 6 of 3.3 fills them; a row group's last batch
   can still be small.
3. *Fetching in two steps costs seeks* on a remote store. It is what Spark's late reading does; not
   measured here, as the files are local.
4. *The filter runs twice* over the rows that pass. Cheap beside decoding; `KEEP_LIMIT` bounds it.
5. *A plan copied by the rule* keeps its tags and lists its files again. `selectedPartitions` is
   lazy and is not forced before the rule runs.

## 8. Sequencing

| part | what | lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 857a | the guard | 460 | 854c | rows 855, 856 |
| 857b | any filter first, v1, in two pull requests | 300 and 760 | 855d | 855e, 856 |
| 857c | v2, the limits, on by default | 720 | 857b, 855f, 856a | 859 |
| 857d | a join's Bloom filter | 560 | 857c | 857e |
| 857e | what an expression says about a block | 850 | milestone 11's close | all |
| 857f | the ranges in use, both ways | 940 | 857a, c, d, e, 859a | 858b |

**Shared files.** `VarkaColumnReader` and `VarkaParquetReader` are changed by 855e, 855f, 856, 857b,
c and f, 858a and d, 859 and 860. Whoever comes second merges `master` first; the methods are
different ones, but for `read`, whose walk 857b generalizes: **857b merges before 858a and 860a
start.** `DataSourceScanExec` and `ParquetScan`: 857b, c, f and 858a, in the order that they merge.

Each part starts with step 0: `git log origin/master --oneline --grep 'VARKA-85[4-9]'`, then a look
at the classes that it uses. Names that differ from this plan win over it.

### 8.1 Part 857a: the guard

**Title:** `[VARKA-857] Push no filter down that can lose a row`
**Branch:** `varka-857a-pushdown-guard`, from `master` after 854c merged
**Size:** about 460 counted lines: 150 of main, 310 of tests.

1. Tests 1, 3 and 4 against Spark's reader first, with the class not called: they must fail as 2.2
   says. If one passes, keep its rule and its test, and write in section 9 which it was.
2. The class, the two calls, tests 1 to 6. Files are written with `ExampleParquetWriter` as in
   `rebase-pushdown.txt`.

### 8.2 Part 857b: any filter first

**Title:** `[VARKA-857] Run a filter inside the Parquet scan and read the rest for its rows`
**Branch:** `varka-857b-filter-first`, from `master` after 855d merged
**Size:** two pull requests. The first, `varka-857b1-row-packing`, about 300 counted lines: 130 of
main, 170 of tests, is step 1, titled `[VARKA-857] Pack the rows that a filter keeps`; nothing calls
it yet. The second, about 760: 440 and 320, is the rest.

1. `CompactRows`, `RowRuns`, tests 7 and 8. `VarkaColumnReader.read(RowRuns, ..)`.
2. `VarkaFilteredRowGroups`, `VarkaScanFilter`, `buildVarkaReader`, the metrics.
3. `VarkaScanFilters.offer` and its call in the rule; the switch, false; tests 9 to 15 with it on.

### 8.3 Part 857c: v2 and the limits

**Title:** `[VARKA-857] Turn the scan's filter on where it saves time`
**Branch:** `varka-857c-filter-limits`, from `master` after 857b, 855f and 856a merged
**Size:** about 720 counted lines: 300 of main, 420 of tests and benchmark.

1. `ParquetScan.storageFilters: Seq[Expression] = Nil`, in `equals` and `getMetaData`; the factory's
   last field; `offer` for `BatchScanExec`; the tests' v2 twins.
2. The two limits with their hooks; the benchmark; dispatch; the rules; the default; section 9.

### 8.4 Part 857d: a join's Bloom filter

**Title:** `[VARKA-857] Drop rows by a join's Bloom filter inside the scan`
**Branch:** `varka-857d-scan-bloom`, from `master` after 857c merged
**Size:** about 560 counted lines: 210 of main, 350 of tests.

1. `VarkaBloomProbe` with its suite, for all three versions of the filter.
2. `storageFiltersFor` gives `Nil` for our reader; `offer` takes the conjunct; the check "ours or
   Spark's" of 3.2 and the reason in `whyBridge` go.
3. The probe after the kernel, its own `KEEP_LIMIT` count; the tests of joins; dispatch; section 9.

### 8.5 Part 857e: ranges of expressions

**Title:** `[VARKA-857] Tell from value ranges that no row of a block can pass`
**Branch:** `varka-857e-block-ranges`, from `master`
**Size:** about 850 counted lines: 430 of main, 420 of tests; the proof file is not counted.

0. Count first, since Spark now makes ranges of a year itself (SPARK-62680): in the optimized plans
   of the TPC-DS and TPC-H queries and of row 853's, the filters on an expression that Spark leaves
   as they are, and how many of them could skip a block. `PLAN.md` 2.4 had 11 of 125 query files
   before that. The numbers go into section 9; if none could skip a block, stop and ask the owner
   whether 857e and 857f are still wanted.
1. The rules of 3.6 in their order, each with its line in the random test before the next one.
2. `narrow`. Then the proof file: `VARKA_PROOFS_REGEN=true build/sbt 'catalyst/testOnly
   *VarkaProofFilesSuite'`, and the solvers as `sql/varka/proofs/README.md` says. A lemma that a
   solver cannot decide in 60 seconds is split by sign of the operands.

### 8.6 Part 857f: the ranges in use

**Title:** `[VARKA-857] Skip row groups and pages by whole expressions`
**Branch:** `varka-857f-block-skipping`, from `master` after 857a, 857c, 857d, 857e and 859a merged
**Size:** about 940 counted lines: 430 of main, 510 of tests and benchmark. If the check says over
1,000, "down" with tests 16 and 20 is a second pull request.

1. `VarkaBlockStatistics` with a suite over footers; `blockFilter` in both scans; up, test 17.
2. Pages, test 18; down, test 16; tests 19 to 24; the benchmark's section; section 9.

## 9. Outcome

Not started.
