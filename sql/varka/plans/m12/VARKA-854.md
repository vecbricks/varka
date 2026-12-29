# VARKA-854: The reader's place in Spark, and the bridge

*Planned on 28 December 2026. Code was read at `69a6ab13354`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.* Below, `EX` is
`sql/core/src/main/scala/org/apache/spark/sql/execution`, `EJ` the same package under
`src/main/java`, `PF` is `EX/datasources/parquet/ParquetFileFormat.scala`, `V2` is
`EX/datasources/v2/parquet`, and `T` is `sql/core/src/test/scala/org/apache/spark/sql/execution`.

## 1. Where this came from

Row B of `PLAN.md`; the design is its 2.2. Spark's Parquet reader fills its own vectors, so over it
Varka leaves a filter to Spark. This row builds everything around a reader that returns Arrow
batches, and no decoder: every file is read by Spark's reader and copied. That is slower than Spark
on purpose, and right from the first day. Rows 855 and later take files off this path.

**Done when** the configuration, the strict name, the bridge, the reasons in `EXPLAIN` and the
metrics work in v1 and v2, and a CI job runs Spark's Parquet suites with the reader on.

**Words.** A *choice* is made once a scan, at planning: Spark's reader or ours. The *bridge* is used
for a file, when it is opened: Spark's reader decodes it and the batch is copied to Arrow.

## 2. The admission check, done

1. **The class of the format decides features** in many places (`git grep -n "ParquetFileFormat\]"
   -- 'sql/*/src/main'`), among them `EX/DataSourceScanExec.scala:909`,
   `HiveMetastoreCatalog.scala:206` and `CharVarcharColumnVector.scala` (`canWrap`, by exact class).
   So no second class (`PLAN.md` 2.2).
2. **v1 has one builder.** Both public entry points end in the private `buildParquetReader` (`PF`),
   which opens the footer, computes the rebase modes and the pushed filters, and calls
   `buildVectorizedIterator`. The bridge goes there.
3. **Metrics have a way in.** `buildReaderWithStorageFilters` takes a map of `SQLMetric`s and
   accepts an empty list of storage filters: with none, `StorageFilterMetrics.fromMap` is never
   called. So no signature of `FileFormat` changes.
4. **`vectorTypes` gets no options** (`PF:104`), and generated code casts each column to the class
   it names (`EX/Columnar.scala:167-172`). So the scan node must decide, once.
   `FileSourceScanExec.supportsColumnar` (`:894`) shows how: it keeps its answer in a node tag,
   since a copy of the node would otherwise read the configuration again.
5. **The vector class exists.** `EJ/vectorized/ReusedArrowColumnVector.java` is an
   `ArrowColumnVector` that a consumer does not free (`closeIfFreeable` does nothing) and the
   producer frees with `close`. No new class. Varka's kernels accept it already:
   `VarkaEvaluatorBase.isArrowBacked` (`:972`) asks `instanceof ArrowColumnVector`. Only
   `arrowFriendly` (`EX/VarkaColumnarRule.scala:446`) compares names and must learn it.
6. **The copy exists.** `ArrowWriter.createFieldWriter(ValueVector)`
   (`sql/catalyst/src/main/scala/org/apache/spark/sql/execution/arrow/ArrowWriter.scala:72`) gives a
   writer with `reset`, `write(SpecializedGetters, ordinal)` and `finish`; `ColumnarArray` over a
   `ColumnVector` is a `SpecializedGetters`.
7. **Memory has a hook.** Arrow calls `AllocationListener.onPreAllocation(size)` with the rounded
   size before it allocates, and `onRelease(size)` after it frees (Arrow 19.0.0, `BaseAllocator` and
   `AllocationManager`). A listener that asks Spark's manager charges every buffer in one place. If
   the allocation itself fails after `onPreAllocation`, no `onRelease` follows, so the charge must
   be settled at close.
8. **In v2 a Parquet scan declares no vector classes.** `BatchScanExec` has no `vectorTypes`, and
   `arrowFriendly` takes a scan that declares nothing for a friendly one. So with Varka on, a filter
   over a v2 Parquet scan becomes a Varka node today and falls back on every batch, which the
   comment at `VarkaColumnarRule.scala:434` calls strictly slower. Part c ends that.
9. **v2 metrics stop at the file.** `EX/datasources/v2/FilePartitionReader.scala` does not forward
   `currentMetricsValues`. Part c adds it.
10. **A default from the environment has precedents**: `SPARK_ANSI_SQL_MODE` (`SQLConf.scala:7958`)
    and `SPARK_CODEGEN_COMPILER` (`:4113`). The CI job uses the same way.

**What only a run settles**: how long Spark's Parquet suites take on a runner (not measured), and
which of their tests cannot pass by their nature. Both are part d's first step.

## 3. The design

### 3.1 The configuration

In `SQLConf.scala`, after `PARQUET_VECTORIZED_READER_BATCH_SIZE`:

    val PARQUET_IMPLEMENTATION = buildConf("spark.sql.parquet.impl")
      .doc("The reader of Parquet files: 'spark', or 'varka', which returns Arrow batches. ...")
      .version("5.0.0")
      .withBindingPolicy(ConfigBindingPolicy.NOT_APPLICABLE)
      .stringConf.transform(_.toLowerCase(Locale.ROOT)).checkValues(Set("spark", "varka"))
      .createWithDefault(
        sys.env.get("SPARK_PARQUET_IMPL").filter(_.nonEmpty).getOrElse("spark"))

It is public, as users switch the reader by it, and has the version and the binding policy of
`VARKA_ENABLED` (`:3829`). It does **not** ask whether `spark.sql.codegen.varka.enabled` is on: the
reader and the engine are two switches, so that each can be tested and blamed alone. A user who
turns the reader on without the engine gets right answers from Arrow batches.

### 3.2 The strict name

`parrow` names the same class, and an option that stays with the relation says "strict".

- `ParquetOptions`: `val STRICT_READER = newOption("strictReader")`, and
  `def withProvider(provider: String, options: Map[String, String]): Map[String, String]`, which
  adds `strictReader -> true` when the provider is `parrow` in any case, and else returns the map.
- `DataSource.lookupDataSource` (`EX/datasources/DataSource.scala:713`), one more case: `case name
  if name.equalsIgnoreCase("parrow") => "parquet"`. Every caller of the lookup, v1 and v2, SQL and
  `DataFrameReader`, then finds Parquet.
- The option is attached at the two places where a name meets its options: `DataSource`'s
  `caseInsensitiveOptions` (`:142`), by `className`, and `DataSourceV2Utils.loadV2Source` (`:104`),
  by `source`. A table made `USING parrow` keeps its provider's name in the catalog and passes
  through the first.
- `ddl.scala:1233` checks column names by provider: `case "parquet" | "parrow"`.
- Writing by the name `parrow` writes ordinary Parquet.

### 3.3 The choice, at planning

`EJ/varka/VarkaParquetChoice.java`, new. Everything that decides or shows the choice calls it:

    public record VarkaParquetChoice(Reader reader, boolean strict, String reason) {
      public enum Reader { SPARK, VARKA }
      public static final String OPTION = "varkaParquetReader";
      // `options` is Scala's immutable Map
      public static VarkaParquetChoice of(SQLConf conf, Map<String, String> options,
          StructType data, StructType partition, boolean returnsBatches)
      public static boolean supports(DataType type)
      public boolean arrow()        // reader is VARKA
      public Option<String> strictError() // the reason, when strict asked and SPARK was chosen
      public Option<String> shown() // for EXPLAIN; empty when nobody asked
    }

In order: nobody asked (no strict option, configuration `spark`) gives `SPARK` with no reason.
Asked, the first of these that holds gives `SPARK` with its reason: the scan returns rows (`"the
scan returns rows"`); a data or partition column whose type is not supported (`"column <name>:
<type> has no Arrow vector here"`). Else `VARKA`. `strict` keeps the option in either case, so a
refusal at planning is not lost.

`supports`: `BOOLEAN`, the four integers, `FLOAT`, `DOUBLE`, `DECIMAL`, `DATE`, `TIME`, `TIMESTAMP`,
`TIMESTAMP_NTZ`, both intervals, `STRING` of any collation, `BINARY`. All else is refused: nested
types, `VARIANT`, user types, `NullType`, geography, nanosecond timestamps, `UUID`, files, and
`CharType` and `VarcharType` themselves (a scan sees them only with `preserveCharVarcharTypeInfo`).

**A strict scan that got `SPARK` fails when it runs**, not when it is planned, so that `EXPLAIN`
works: `SparkUnsupportedOperationException` with a new condition `PARQUET_STRICT_READER`, "The
strict Parquet reader cannot read <what>: <reason>." `<what>` is "the scan" here and the file's path
in 3.4. It is thrown in three places:

| place | known from | thrown |
| :--- | :--- | :--- |
| v1, planning reasons | `parquetChoice.strictError()` | first line of `fileRDD`, driver |
| v2, planning reasons | a field of the factory (3.6) | when it makes a reader, executor |
| v1 and v2, a file's reasons | `whyBridge` (3.4) | when the file is opened, executor |

`FileSourceScanExec.fileRDD` is a lazy value that only execution asks for. In v2
`createReaderFactory` is no place for it: `supportsColumnar` calls it while the plan is made.
**`ignoreCorruptFiles` must not swallow the error**: it skips a file on any `RuntimeException`, and
a strict test would then pass with rows missing. So
`DataSourceUtils.shouldIgnoreCorruptFileException` (`:292`), which v1 and v2 both ask, answers false
for this condition, in a case before the others.

**In v1**, `FileSourceScanExec` gets `lazy val parquetChoice`, kept in a tag beside
`SUPPORTS_COLUMNAR` (`:1253`). It is `of(...)` when the format's class is exactly
`ParquetFileFormat`, and "nobody asked" otherwise. Used by:

- `vectorTypes` (`:876`): with `arrow()`, `ReusedArrowColumnVector` for each field of
  `requiredSchema` and of the partition schema, then `ConstantColumnVector` for the constant
  metadata columns, which `FileScanRDD` appends as today. The wrapping of `CHAR` and `VARCHAR`
  columns that follows stays: such a column is declared as `CharVarcharColumnVector`, so a filter
  over that scan stays Spark's.
- `metadata` (`:598`): `ParquetReader -> varka`, `varka (strict)` or `spark: <reason>`, only when
  somebody asked, so that no golden file moves.
- `fileRDD` (`:916`): with `arrow()`, options also hold `OPTION -> varka`, or `strict` if `strict`,
  and the reader is built through `buildReaderWithStorageFilters` with the metrics of 3.5 added to
  the map.

`ParquetFileFormat` never asks the configuration; it looks for `OPTION` in its options. A caller
that builds a reader without the scan node gets Spark's reader, with the vectors `vectorTypes`
names; if the strict option is there and `OPTION` is not, `buildParquetReader` throws the strict
error, "the scan did not choose a reader".

**`arrowFriendly`** accepts the name of `ReusedArrowColumnVector` as a third class.

### 3.4 The bridge, at the opening of a file

`EJ/varka/VarkaScanMemory.java`, new: the scan's account with Spark's memory manager.

    public final class VarkaScanMemory implements AutoCloseable {
      public static VarkaScanMemory forTask(@Nullable TaskContext context)
      public BufferAllocator allocator()
      public void close()           // closes the allocator, then frees what is still charged
      static void setRefusalForTesting(@Nullable LongPredicate refuse)
    }

Inside is a `MemoryConsumer` in `taskMemoryManager.getTungstenMemoryMode()` whose `spill` returns 0,
and a child of `ArrowUtils.rootAllocator()` with a listener: `onPreAllocation(n)` calls
`acquireMemory(n)`; if it gets less, it gives that back and throws `SparkOutOfMemoryError` with the
condition `UNABLE_TO_ACQUIRE_MEMORY`; `onRelease(n)` calls `freeMemory(n)`. The mode is the task's
and not always off-heap, since the off-heap pool is empty unless `spark.memory.offHeap.size` is set.
Spark's `SurvivorMemory` (`LateMaterializationParquetRecordReader.java:1119`) charges the same way.
With no task, as in some tests, nothing is charged.

`EJ/varka/VarkaScanVectors.java`, new: one file's output, made once and filled again for each batch.

    public final class VarkaScanVectors implements AutoCloseable {
      public VarkaScanVectors(VarkaScanMemory memory, StructType data, StructType partition,
          InternalRow partitionValues, int capacity, String timeZoneId)
      public FieldVector data(int column)
      public ColumnarBatch batch(int rows)  // always the same object
      public void close()
    }

Fields come from `ArrowUtils.toArrowField(name, type, true, timeZoneId)`, so Varka sees the classes
of its own table (`VarkaLaneArrow`). Partition vectors are filled once with `capacity` rows by a
field writer over the partition row. `batch(rows)` sets every partition vector's value count to
`rows`, since a kernel refuses a vector longer than its batch. **For a variable-width one, call
`setLastSet(capacity - 1)` first**: `BaseVariableWidthVector.setValueCount` ends with `lastSet =
valueCount - 1`, and the next, longer batch would overwrite the offsets after it with empty strings.

`EJ/varka/VarkaParquetBridge.java`, new, `extends RecordReader<Void, Object>`:

- It takes a `VectorizedParquetRecordReader` (or its late-reading subclass) made by Spark's code
  with the file's rebase modes, zone and filters. It alone calls `initBatch(null, null)`, as the
  partition columns are ours, and `enableReturningBatches()`.
- `nextKeyValue()`: asks Spark's reader for a batch; for each data column resets its field writer,
  writes `rows` values through a `ColumnarArray`, and finishes it.
- `close()`, safe to call twice: Spark's reader, then the vectors, then the memory, each in a
  `finally` of the one before.

In `buildVectorizedIterator` (`PF`), with `OPTION` present, a new method
`VarkaParquetFile.whyBridge(...)` is asked first, before a reader is made. **In this row it always
answers "no decoder yet"**; row 855 fills it. Strict mode then throws the error of 3.3 with the
file's path; the caller closes the stream, as `shouldCloseInputStream` is still set. Else Spark's
reader is made and initialized as today and the iterator goes over `new VarkaParquetBridge(reader,
...)`. **Today's call `vectorizedReader.initBatch(partitionSchema, partitionValues)` (`PF`, after
`initialize`) is skipped when `OPTION` is present**: `initBatch` allocates the vectors and does not
free those of an earlier call, so a second one would leak the first, for good if they are off-heap.
The SPARK-37089 rule stays: no completion listener is registered, `FileScanRDD` closes the iterator.

**A file is read by one reader, whole.** A single column never crosses the bridge alone, though
`PLAN.md` 2.2 allows deciding by row group or chunk: two readers with two lists of columns can get
other row ranges from the page index, and their batches would not line up.

**Who may hold a batch**: nobody after the next is asked for, the rule of Spark's own reader. The
last batch's vectors are freed when the scan says that there is no more.

### 3.5 Metrics

Two on the scan, only when the choice is ours: `numVarkaFiles`, "files read by Varka's Parquet
reader", and `numBridgedFiles`, "files read by Spark's reader and copied". Counted once a file
split, when it is opened. The first bridged file of a task also logs its reason at info level. v2
has the same two as `CustomSumMetric` classes in `EJ/varka/`.

### 3.6 v2

- `ParquetScan` gets `lazy val parquetChoice`, from its options, `readDataSchema` and
  `readPartitionSchema`. `returnsBatches` is the factory's own rule, moved to
  `ParquetPartitionReaderFactory.returnsBatches(conf, schema)` and called by both. A scan with a
  pushed aggregate answers from footers: its reason is `"the aggregate is read from the footers"`.
- `createReaderFactory` passes two last fields, `varka: Option[String] = None` and `strictError:
  Option[String] = None`. The factory overrides `createReader` and `createColumnarReader`, which run
  once a partition and outside `FilePartitionReader`'s catch, to throw if the second is set, and
  else calls `super`. `buildColumnarReader` wraps the reader of `createVectorizedReader` as v1 does;
  that method's `initBatch` call moves to its callers, and the one that makes a bridge leaves it
  out, as in v1. `close` closes the bridge; closing Spark's reader twice, by the callback too, is
  safe.
- `getMetaData()` adds `ParquetReader` as in v1. `supportedCustomMetrics()` returns the two metrics.
- New trait `DeclaresVectorTypes { def vectorTypes: Option[Seq[String]] }` in `EX/datasources/v2`;
  `BatchScanExec` overrides `vectorTypes` with the scan's answer. `ParquetScan` answers ours when
  the choice is ours, Spark's own classes when Spark's reader returns batches, as `PF:104` does, and
  `None` with a pushed aggregate. This also ends finding 8 of section 2.

### 3.7 The CI job

`.github/workflows/varka-parquet-suites.yml`, new: every night on `vecbricks/varka`'s master, and by
dispatch with an input `pr`. Not on every pull request: rows 855 to 859 dispatch it on theirs. It
builds as `varka-sweeps.yml` does, then runs, with `SPARK_PARQUET_IMPL=varka` in the environment,

    build/sbt 'sql/testOnly org.apache.spark.sql.execution.datasources.parquet.* -*<suite> ...'

leaving out the suites of kind `direct`, and then
`python3 dev/varka_parquet_suites.py check --reports sql/core/target/test-reports`. sbt's own exit
status is ignored; the script decides, by `sql/varka/spark_suites/parquet_excluded.tsv`, new: suite,
test, kind, reason.

| kind | meaning | the script |
| :--- | :--- | :--- |
| `direct` | the suite drives Spark's decoders, not ours | not run, printed as not counted |
| `spark` | the test asserts Spark's own reader | may fail; **stale if it passes** |

The script fails for a failure that is not listed, for a stale line, for a suite class in the folder
with no report (it aborted), and for a line that names no test. It prints counts and seconds a
suite. A test that shows a wrong answer is never listed: it is a bug of the reader.

**That the reader was on** is a test of its own (5, test 9): the job cannot pass with Spark's.

**Cost.** One build and one pass of the suites, on one runner. *Not measured.* *Rule* from part d's
first run: if the suites take over 90 minutes, split them over as many jobs as keep each under 60,
by the seconds the script printed (`dev/varka_suite_shards.py` splits by such weights).

### 3.8 What is deliberately unchanged

The default (`spark`), every plan and golden file without the configuration, the row-based reader,
archives (they pass through the same `readSingleFile`), streaming, the writer, Hive's conversion.
The batch size is Spark's (4,096) until row 855 measures. No op count changes.

## 4. Files

New in main: the four classes of 3.3 and 3.4, `VarkaParquetFile`, the two metric classes and
`DeclaresVectorTypes`. Changed: `SQLConf.scala`, `ParquetOptions.scala`, `DataSource.scala`,
`DataSourceV2Utils.scala`, `ddl.scala`, `DataSourceScanExec.scala`, `PF`, `VarkaColumnarRule.scala`,
the two files of `V2`, `BatchScanExec.scala`, `FilePartitionReader.scala`, `DataSourceUtils.scala`,
`common/utils/src/main/resources/error/error-conditions.json`.

Hand-kept lists: `error-conditions.json` is sorted, and `SparkThrowableSuite` checks it;
`docs/sql-varka.md` gets a section on the reader (its generated blocks are not touched);
`sql/varka/MAP.md` a line for the classes (part b) and one for the job (part d);
`sql/varka/.agents/tools.md` a bullet for the script (part d). No generated file moves.

## 5. Tests, and what each is for

All in `sql/core`, new suites `T/VarkaParquet*Suite.scala` over `SharedSparkSession`. "Spark's
answer" is the same query with the configuration `spark`.

1. `VarkaScanMemorySuite`: buffers are charged and freed; a refusal at each request in turn (the
   hook refuses the k-th, k = 1, 2, ...) leaves nothing charged and no open buffer. *Fails without
   the settling at close* for a refusal between two buffers of one vector.
2. `VarkaScanVectorsSuite`: batches of 7, 4096, 1 and 4096 rows with a string partition value give
   it in every row. *Fails without `setLastSet`.*
3. `VarkaParquetBridgeSuite.everyType`: for each type of `supports`, with nulls, all nulls and none,
   and precisions 9, 18 and 38, a file read over the bridge directly equals Spark's reader row by
   row. `...missingColumns`: absent columns give null or their default.
4. `VarkaParquetChoiceSuite`: a table of schemas, options and configurations against reader and
   reason. A test walks Spark's types and fails for one that is in neither list.
5. `VarkaParquetScanSuite` (v1; part c adds the v2 twin by a subclass that empties
   `spark.sql.sources.useV1SourceList`): queries with filters, partition columns, metadata columns
   (`_metadata.row_index` too), no columns (`count(*)`) and several files and row groups in a task
   equal Spark's answer **and** `numBridgedFiles` equals the number of files; once more with
   `spark.sql.columnVector.offheap.enabled`.
6. `...aFlipAfterPlanning`: plan with `varka`, set `spark`, run; and the reverse. *Fails if anything
   but the tag decides*: generated code would cast to the wrong class.
7. `...strict`: `format("parrow")`, SQL over a path, and a table `USING parrow` throw
   `PARQUET_STRICT_READER` and name the file; a nested column, a scan without whole-stage code
   generation and, in v2, a pushed aggregate fail when run and explain when explained, each naming
   its reason. All of these again with `ignoreCorruptFiles` on: the error still comes. *Fails
   without the new case in `DataSourceUtils`.*
8. `...varkaTakesTheFilter`: with the engine on, a filter over the scan is a `VarkaFilterExec*` node
   and `numVarkaBatches` is over zero. In v2 with Spark's reader it is `FilterExec` (finding 8).
9. `VarkaParquetEnvironmentSuite`: if `SPARK_PARQUET_IMPL` is `varka`, a plain scan shows
   `ParquetReader: varka`; else the test cancels itself. It lies in the package
   `...datasources.parquet`, so the CI job runs it, and the script demands that it was not
   cancelled.
10. The configuration audit, `SparkConfigBindingPolicySuite` in `sql/hive`, passes with the new
    entry.

## 6. The measurement

None of speed: the bridge is known to be slower, and no benchmark may time it (`PLAN.md` 5). Part d
records the job's minutes in section 9 and in `sql/varka/ci/step-budget.tsv` by its tool.

### 6.1 Predictions, registered before the run

1. Under ten tests of the folder are of kind `spark`. *If more*, read each: a wrong answer hides
   most easily there.
2. The bridge changes no answer. A difference is most likely in decimals stored as `INT32` or in a
   column with a default.

## 7. Risks

1. *Spark's scan code moves upstream.* The edits in Spark's files are a branch or one call each.
2. *A consumer keeps a batch.* The same consumer would already break Spark's off-heap vectors.
3. *Small files.* Vectors are made once a file. Row 855's first measurement says what that costs.
4. *A type gains an Arrow vector later.* Test 4 then fails and names it.

## 8. Sequencing

Four parts, in order: b uses a's classes, c repeats b's wiring, and d's list must see c's scans.
Nothing here waits for row 853, which may be built beside it. All wait for milestone 11's close.

Each part starts with step 0: `git grep -n "VarkaParquet\|PARQUET_IMPLEMENTATION"`. A hit means that
someone began; read it first. Then open each `file:line` of section 2 that the part uses. A line
that moved is no problem; a method that is gone is, and goes to the lead with what replaced it.

### 8.1 Part 854a: the bridge by itself

**Title:** `[VARKA-854] Copy Spark's Parquet batches into reused Arrow vectors`
**Branch:** `varka-854a-parquet-bridge`, from `master`
**Size:** about 720 counted lines: 370 of main, 350 of tests.

1. If row 819 left a class with 3.4's memory pattern for its own state, copy its error and its test
   hook. Do not share a class: one spills and the other cannot.
2. `VarkaScanMemory` and test 1; `VarkaScanVectors` and test 2; `VarkaParquetBridge` and test 3,
   which drives it with no query, through `VectorizedParquetRecordReader.initialize(split, context)`
   and a configuration that holds the requested schema
   (`ParquetReadSupport.SPARK_ROW_REQUESTED_SCHEMA`) and the keys that `initialize(path, columns)`
   sets for itself. That shorter method takes the types from the file alone, so intervals would come
   as numbers and `TIMESTAMP_NTZ` as `TIMESTAMP`. The test checks the vectors' types first.
3. Nothing in main calls the classes yet. `dev/varka_errorprone.sh` runs before the push.

### 8.2 Part 854b: the choice, and v1

**Title:** `[VARKA-854] Choose the Parquet reader by a configuration`
**Branch:** `varka-854b-parquet-choice`, from `master` after 854a merged
**Size:** about 840 counted lines: 385 of main, 455 of tests and documentation.

1. 3.1, 3.2, then `VarkaParquetChoice` and test 4.
2. The scan node, then `PF`, then `arrowFriendly`; tests 5 to 8 for v1, test 10.
3. The error condition; the section of `docs/sql-varka.md`: what the switch does, that it is slower
   until decoders come, and `parrow` for tests only. In v2 the switch does nothing until 854c, and
   the section says so.

### 8.3 Part 854c: v2

**Title:** `[VARKA-854] Return Arrow batches from the v2 Parquet scan`
**Branch:** `varka-854c-parquet-v2`, from `master` after 854b merged
**Size:** about 490 counted lines: 235 of main, 255 of tests.

1. `FilePartitionReader.currentMetricsValues`: the sum over closed files and the open one, by metric
   name; a test with two files.
2. 3.6; the v2 twins of tests 5 to 8. The strict test covers `loadV2Source`.
3. Take the documentation's sentence about v2 out.

### 8.4 Part 854d: Spark's suites with the reader on

**Title:** `[VARKA-854] Run Spark's Parquet suites with Varka's reader`
**Branch:** `varka-854d-parquet-suites`, from `master` after 854c merged
**Size:** about 450 counted lines: 200 of Python, 120 of workflow, 130 of list and tests.

1. The script, with a `--self-test` on small made-up reports: an unlisted failure, a stale line, a
   missing report, a line that names no test. The self-test becomes a step of the docs job of
   `build_and_test.yml`, beside `dev/varka_rows.py --self-test`, and the script a bullet of
   `tools.md`. Test 9.
2. Find the `direct` suites: `git grep -lE "new Vectorized\w+Reader|ParquetVectorUpdaterFactory|\
   VectorizedParquetRecordReader|TestingReader" -- 'T/datasources/parquet/*Suite.scala'` names the
   candidates. A suite is `direct` only if no test of it runs a query; read each.
3. The workflow, with `report-scheduled-failure` as its last job, as `varka-sweeps.yml` has. A new
   workflow cannot be dispatched before it is on the default branch, so on the branch add a
   temporary `push` trigger for the branch's name, run it, fill the list and the minutes, and remove
   the trigger in the last commit.
4. The count of the milestone's plan, 785 tests, is a figure of its day: at this plan's commit
   `grep -rhoE "\btest\(" T/datasources/parquet | wc -l` prints 788. Record what the script counts.
5. Apply the rule of 3.7 on time. Write the list's counts into section 9.

## 9. Outcome

Not started.
