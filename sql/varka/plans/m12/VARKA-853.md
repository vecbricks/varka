# VARKA-853: The baseline: the files, and where Spark's time goes

*Planned on 28 December 2026. Code was read at `69a6ab13354`; every `file:line` is of that commit.
Nothing was compiled or timed for this plan.* `J` is
`sql/core/src/test/java/org/apache/spark/sql/execution`, `PQ` is
`sql/core/src/main/java/org/apache/spark/sql/execution/datasources/parquet`.

## 1. Where this came from

Row A of `PLAN.md`. The milestone must beat Spark on every measured query and type, so every later
row needs the same files, the same queries and the same way to time them. The numbers of `PLAN.md`
2.1 come from different data and cannot be added up: a scan of one `BIGINT` column takes 21.1 ns a
row (`DataSourceReadBenchmark-jdk25-results.txt`), Snappy alone took 14.0 on other data
(`sql/varka/spikes/parquet-scan/results/codec.txt`).

**Done when** the files come from one command, Spark's time on them is split by step and committed
for a runner, and four other engines are timed on the same files on the same machine.

## 2. The admission check, done

**What the tree has at the commit above.**

- `sql/core/src/test/scala/org/apache/spark/sql/execution/benchmark/DataSourceReadBenchmark.scala`
  times one numeric column with Snappy and drives `VectorizedParquetRecordReader` by itself
  (its cases "ParquetReader Vectorized"). That is the way 3.3 times Spark's reader. It has no
  other codec, no sorted file and no query of ours.
- `VectorizedParquetRecordReader.initialize(String path, List<String> columns)` (`PQ`, :214) and
  `nextBatch()` (:408) are public: the reader runs without a query and without a change to Spark.
- Spark's late reading serves one kind of filter, a join's Bloom filter, and only in the v1 source.
  It is off by default (`spark.sql.parquet.storageFilterPushdown.enabled`, `SQLConf.scala:2575`).
  None of the six queries joins, so it needs a query of its own (Q-join below).
- Some codecs decompress a page only when its bytes are asked for (the comments at
  `VectorizedColumnReader.java:148` and `readPage`), so timing decompression must touch the bytes.
- `benchmark.yml` gives each job a fresh machine and the driver 6 GB of heap. A job stops after 355
  minutes. Two jobs may draw two CPUs.

**What milestone 10 brings.** Row 813 plans `VarkaTargetData` (the tables `lineitem` and `trips`)
and `VarkaTargetQueries` (the text of q6, q1, T1 to T4); see `m10/VARKA-813.md` 3.1 to 3.3. They are
not in the tree yet. Milestone 12 starts after milestones 10 and 11, so they will be.

**What only a run settles**, as part 853b's first step: whether the files of one section stay in the
page cache. *Rule* in 3.4.

## 3. The design

### 3.1 The files

`J/benchmark/VarkaParquetFiles.java`, new, with a `main` and one method for the benchmarks:

    record Variant(String table, String codec, int pageVersion, Order order, Nulls nulls,
        boolean int96) {}
    enum Order { AS_MADE, SORTED }
    enum Nulls { REQUIRED, OPTIONAL, TENTH }
    static Path write(SparkSession session, Variant variant, long rows, Path root)
    static List<Variant> variants(String table)

Spark's own writer makes every file, from one partition (`coalesce(1)`), with the default row group
and page sizes, and with `spark.sql.parquet.outputTimestampType=TIMESTAMP_MICROS`. The default,
`INT96` (`SQLConf.scala:2471`), stays on the bridge until row 859, and would put every `TIMESTAMP`
column there. The variants with `int96` keep the default. `REQUIRED` and `OPTIONAL` hold the same
values with no null: the first is written from a schema whose fields are not nullable, the second
from one whose fields are, set with `session.createDataFrame(df.rdd(), schema)`. `TENTH` has a null
where `pmod(xxhash64(id, <column's name>), 10) = 0`.

| table | rows | columns | sorted by |
| :--- | ---: | :--- | :--- |
| `lineitem` | about 6 million | the seven of `VarkaTargetData.lineitem` | `l_shipdate` |
| `trips` | 20,000,000 | the five of `VarkaTargetData.trips` | `pickup_datetime` |
| `wide` | 2,000,000 | below | `key` |
| `dim` | 100,000 | `key BIGINT` (`id * 10`), `flag INT` (`id % 100`) | not sorted; Snappy only |

`wide`, one column for each type and each kind of value. `h(c)` is `xxhash64(id, '<c>')`, so any
partitioning gives the same rows, and no random generator is used:

| column | type | values |
| :--- | :--- | :--- |
| `key` | `BIGINT` | `pmod(h, 1000000)` |
| `i_few`, `i_many` | `INT` | `pmod(h, 100)`; `cast(h % 2147483647 as int)` |
| `l_up` | `BIGINT` | `1000000000000 + id * 7` |
| `b`, `y`, `s` | `BOOLEAN`, `TINYINT`, `SMALLINT` | `h % 2 = 0`; `h % 128`; `h % 32768` |
| `f`, `d_price` | `FLOAT`, `DOUBLE` | cents over 100, below 100000 |
| `d_any` | `DOUBLE` | `h / 3.0D` |
| `dec9`, `dec18` | `DECIMAL(9,2)`, `(18,2)` | `h % 1000000`, `h % 1000000000000`, over 100 |
| `dec38` | `DECIMAL(38,10)` | `h` over 100 |
| `dt` | `DATE` | a day of 1992 to 1998 |
| `ts`, `ntz` | `TIMESTAMP`, `TIMESTAMP_NTZ` | a second of 2009 to 2013 |
| `tm` | `TIME(6)` | `h` over a day, in microseconds |
| `ym` | `INTERVAL YEAR TO MONTH` | `h % 1200` months |
| `ds` | `INTERVAL DAY TO SECOND` | `h % 86400` seconds |
| `s_few`, `s_many` | `STRING` | `concat('city-', pmod(h, 200))`; `hex(h)` |
| `s_long` | `STRING` | `s_many` four times |
| `bin` | `BINARY` | `unhex(hex(h))` |

Variants written: for `lineitem` and `trips`, codecs `uncompressed`, `snappy`, `lz4_raw`, `zstd`, by
both orders, `OPTIONAL`, page version 1; and `uncompressed` `REQUIRED` as made. For `wide`, the same
four codecs, as made, `OPTIONAL`, version 1; `uncompressed` `REQUIRED`; `snappy` `TENTH`; `snappy`
sorted; `uncompressed` and `snappy` in version 2 (`parquet.writer.version=PARQUET_2_0`, which makes
the delta encodings). `trips` and `wide` also in `gzip`, as made, `OPTIONAL`, version 1, since many
real files have it. And `trips` and `wide` once more with `int96`, `snappy`, as made, version 1: row
859 times them, and this row only their query times under `spark`. `lz4_raw` and not `lz4`: the
second is Hadoop's own framing, which the format has deprecated.

### 3.2 The queries

- **q6, q1, T1 to T4** from `VarkaTargetQueries`, over a view on the files.
- **One query a column of `wide`**: `sum` for numbers and intervals, `max` for dates and times,
  `count_if` for `b`, `sum(length(c))` for strings and `bin`. Each is `SELECT <agg> FROM wide`.
- **Q-wide**: `SELECT count(*), sum(d_price) FROM wide WHERE i_few = 7`, and **Q-point**, the same
  with `key BETWEEN 1000 AND 1100`, on the sorted file and on the one as made.
- **Q-join**: `SELECT count(*), sum(w.d_price) FROM wide w JOIN dim d ON w.key = d.key WHERE d.flag
  = 1`, with `spark.sql.autoBroadcastJoinThreshold=-1` and
  `spark.sql.optimizer.runtime.bloomFilter.applicationSideScanSizeThreshold=0` (its default, 10 GB,
  keeps the filter out on files of this size). Timed with late reading off and on. The benchmark
  requires the text `StorageFilters` in the second plan, or it fails: a run without it times
  nothing new.

### 3.3 The ladder: Spark's time by step

No profiler and no change to Spark. Each rung does what the one before does and one step more, over
the columns that the query reads; the difference is the step. It is an estimate, and the results
file says so.

| rung | what runs | the difference is |
| :--- | :--- | :--- |
| P0 | open, `setRequestedSchema`, `readNextRowGroup()` to the end | reading and page headers |
| P1 | P0, then every column's dictionary page and pages | decompression |
| P2 | `VectorizedParquetRecordReader` to its last `nextBatch()` | levels, values, vectors |
| P3 | `SELECT <columns>` into the `noop` sink | **copies**: vectors to `UnsafeRow`s |
| Q | the query itself | against P2, **the query** |

P0 and P1 use `ParquetFileReader`; P1 calls `readDictionaryPage()`, `readPage()` and, on each page's
bytes, `toInputStream()`, as `VectorizedColumnReader` does. P2 takes batch size and memory mode from
the session. P3 and Q both stand on P2 and are not added to each other. **Levels** are P2 of the
`OPTIONAL` file less P2 of the `REQUIRED` one, both uncompressed; **values** are what is left of P2
less P1. Predicates are pushed down in Q alone, so the ladder is read on files as made, where they
prune nothing. The full ladder runs on `uncompressed` and `snappy`; the other codecs run P0, P1 and
Q; the sorted files run Q alone.

### 3.4 The page cache, on purpose

- **Warm sections, the ones that count.** Before a section the class reads its files once, to the
  end, into nothing. It then reads `read_bytes` of `/proc/self/io` before the first case and after
  the last. *Rule:* if the difference is over 1% of the section's files, the section fails with both
  numbers. On a failure delete the variants of other sections first, as the class already does after
  each; if it still fails, halve the rows of that table and write it here.
- **Cold sections, a record only.** `snappy`, Q alone, five iterations: before each, outside the
  timer (`addTimerCase`), `sudo -n sh -c 'sync; echo 3 > /proc/sys/vm/drop_caches'`. Where `sudo -n`
  is refused the section prints that it was skipped. A runner's disk is shared, so no later row
  compares with these.
- Files are read through Spark's local file system, which checks CRC files. That cost is inside P0
  and is the same for every reader compared.

### 3.5 What later rows compare with

`J/benchmark/VarkaParquetBenchmarkBase.java` holds a list of **arms**, `record Arm(String name,
Map<String, String> conf, String format)`. This row registers `spark` alone. Row 855 adds `varka`,
once there is a decoder to time: it reads by the strict name, so that no file on the bridge is ever
timed: a case whose untimed first run is refused prints `bridged` in place of a time. **A later row
quotes the ratio of two arms of one run**, which had one JVM on one CPU. The files that this row
commits are the record of Spark on the day, and no ratio is taken against them. A change to our own
reader is judged by a pair run (`-f pair=true`).

### 3.6 Other engines

`dev/varka_parquet_engines.py`, new, and `.github/workflows/varka-parquet-engines.yml`, new. One
job makes the files, then times Spark and four engines, one after another, on one machine.

| engine | how it runs | one thread |
| :--- | :--- | :--- |
| Spark | `J/benchmark/VarkaParquetEngineArm.java`, a `main` over the arms of 3.5 | `local[1]` |
| DuckDB | Python package, `read_parquet` | `SET threads=1` |
| Polars | Python package, `scan_parquet` and its SQL | `POLARS_MAX_THREADS=1` |
| DataFusion | Python package, `register_parquet` | `target_partitions=1` |
| Trino | server and CLI, Hive connector | `task.concurrency=1`, `task.max-worker-threads=1` |

- Trino's connector has a file metastore, `fs.local.enabled=true` and `local.location`.
- `dev/varka_parquet_engines.tsv` pins engine, version, URL and SHA-256. The builder takes the
  newest release on the day of the build and writes that date in the file. Every download is
  checked against the hash, as `varka-accelerator-benchmark.yml` does; Python packages are installed
  with `--require-hashes`.
- Queries: the six, and the one-column queries of `wide`, on `snappy` and `zstd` as made. A dialect
  that needs another text has it in the script's table, beside the reason.
- **Warm engines.** Spark and Trino run in a JVM and compile while they run. So each query first
  runs again and again, untimed, for 20 seconds, in the process that times it, then seven times
  timed. The other engines get the same 20 seconds, so that the rule is one. The results file names
  the seconds and how many untimed runs they held, by engine and query. The median and the least are
  printed. Answers are compared with Spark's, numbers to nine significant digits. A cell whose
  answer differs says `answer differs` in place of a time.
- Starting a server or a process is outside the timer. A query's planning is inside for all.

### 3.7 What is deliberately unchanged

Spark's reader, writer and defaults. No Varka node is timed: the arm `varka` is row 855's. No
configuration is added. `DataSourceReadBenchmark` stays as it is.

### 3.8 Registered op counts

None: no kernel changes.

## 4. Files

| file | part | |
| :--- | :--- | :--- |
| `J/benchmark/VarkaParquetFiles.java` | a | new |
| `J/VarkaParquetFilesSuite.java` | a | new, JUnit |
| `J/benchmark/VarkaParquetBenchmarkBase.java` | b | new, extends `VarkaSqlBenchmarkBase` |
| `J/benchmark/VarkaParquetLineitemBenchmark.java` | b | new, one a table: a job stays short |
| `J/benchmark/VarkaParquetTripsBenchmark.java` | b | new |
| `J/benchmark/VarkaParquetWideBenchmark.java` | b | new |
| `J/VarkaParquetBenchmarkSuite.java` | b | new, JUnit |
| `sql/varka/MAP.md` | b | a line |
| `sql/core/benchmarks/VarkaParquet*Benchmark-jdk25-runner-*-results.txt` | b | results |
| `dev/varka_parquet_engines.py`, `.tsv`, `.github/workflows/varka-parquet-engines.yml` | c | new |
| `J/benchmark/VarkaParquetEngineArm.java` | c | new |
| `sql/core/benchmarks/VarkaParquetEngines-runner-*-results.txt` | c | results |

Hand-kept lists: `sql/varka/ci/suite-times.tsv` is written by its tool from a run and is not edited;
`sql/varka/MAP.md` section 1 gets one line for the two new kinds of file (part b);
`sql/varka/.agents/tools.md` gets a bullet for the script and one for its `.tsv` (part c), which
`dev/varka_tools_lint.py` demands. No generated file moves.

## 5. Tests, and what each is for

1. `VarkaParquetFilesSuite.everyVariantHasTheShapeItNames` (1,000 rows): reads each footer and
   checks codec, the stored type of each `TIMESTAMP` (`INT64` in microseconds, or `INT96` where the
   variant says so), `REQUIRED` or `OPTIONAL`, data page version by encodings, one file, sorted
   order. *Fails without the row's care*: if Spark's writer makes every field optional, the two
   files are the same and the levels rung reads zero.
2. `...theSameRowsInEveryVariant`: a hash over all rows is equal across codecs, orders and page
   versions of one table and nulls kind.
3. `...aTenthIsNull`: each column of `TENTH` has 5% to 15% nulls.
4. `VarkaParquetBenchmarkSuite.everyRungReadsTheSameRows`: P1's value count, P2's and P3's row
   counts equal the file's, on a small file of each table.
5. `...lateReadingIsInThePlan`: Q-join's second plan holds `StorageFilters`, its first does not, and
   the answers are equal.
6. `...aColdFileFailsAWarmSection`: the check of 3.4 is a method over two readings and a size; given
   2% it throws, given 0.5% it does not.
7. `python3 dev/varka_parquet_engines.py --self-test`: the comparison marks a changed answer, and a
   wrong hash stops the run.

## 6. The measurement

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f class="VarkaParquetLineitemBenchmark,\
    VarkaParquetTripsBenchmark,VarkaParquetWideBenchmark"

The three classes are three jobs and may meet three CPUs, so a pinned CPU keeps the committed tables
together. No ratio is taken across classes. A second dispatch without `expected-cpu` keeps whatever
CPU it draws, under that CPU's name. Then `gh workflow run varka-parquet-engines.yml -R
vecbricks/varka -f pr=<n>`. Results land by `dev/varka_bench_sections.py place`.

### 6.1 Predictions, registered before the run

1. No rung is faster than the one it stands on, beyond the spread. *If wrong*: the later rung skips
   work; find it before any split is read.
2. On `snappy`, decompression is the largest step of P2 for `d_any`-like columns whose bytes do
   compress, and under 5% for codes. *If wrong*, the order of `PLAN.md` 2.1 loses its reason; tell
   the lead before row 857 is built.
3. Levels cost less than values on every fixed-width column. *If wrong*, row 855 builds its level
   decoder first and says so.

**What the lead gets**: in section 9, one table a query, with the share of each step on `snappy` and
`uncompressed`, and the engines' table.

## 7. Risks

1. *A rung times something else than its name.* Predictions 1 and test 4.
2. *Our made data flatters someone.* Each column's rule is in 3.1 and in the class's comment. The
   post (row 868) decides what else to add.
3. *Trino needs more memory than a runner leaves.* Give it 4 GB of heap; if it still fails, its
   column says `did not run` with the error, and the other engines stand.
4. *Python packages for the runner's Python are missing.* Take the newest version that has them.

## 8. Sequencing

Three parts, in order; b and c do not run side by side, since c uses b's arms.

### 8.1 Part 853a: the files

**Title:** `[VARKA-853] Make the Parquet files of the baseline`
**Branch:** `varka-853a-parquet-files`, from `master`
**Size:** about 480 counted lines: 260 of generator, 220 of tests. **Waits for:** milestone 11's
close.

1. Premises. `git grep -l "class VarkaTargetData" -- '*.java'` and the same for `VarkaTargetQueries`
   print a file each. If a name moved, use the new one. If row 813 was never built, stop and tell
   the lead. `git grep -n "storageFilterPushdown.enabled" -- '*/SQLConf.scala'` prints a line; if
   late reading got another switch, use it and note it here.
2. Write `VarkaParquetFiles` by 3.1, then the suite, tests 1 to 3. If test 1 finds `OPTIONAL` where
   `REQUIRED` is asked, the writer lost the schema's nullability: write that variant with
   parquet-java's `ExampleParquetWriter` for the columns of the ladder and note it.
3. Push; CI runs the suite. Locally at most:
   `build/sbt 'sql/testOnly *VarkaParquetFilesSuite'`.

### 8.2 Part 853b: the ladder

**Title:** `[VARKA-853] Split the time of Spark's Parquet scan by step`
**Branch:** `varka-853b-parquet-ladder`, from `master` after 853a merged
**Size:** about 620 counted lines: 430 of benchmark, 190 of tests; results files are not counted.

1. Write the base with the arms, the rungs and the check of 3.4; then the three classes, each a list
   of sections; then the suite, tests 4 to 6.
2. The number of rows comes from `-Dvarka.parquet.rows=<n>` (default: 3.1's). The suite runs the
   ladder's methods on small files; no full run is made on a laptop.
3. Dispatch as in 6. First read the page-cache lines of the output, then prediction 1.
4. Commit the files, `MAP.md`'s line and section 9.

### 8.3 Part 853c: the other engines

**Title:** `[VARKA-853] Time other engines on the same Parquet files`
**Branch:** `varka-853c-parquet-engines`, from `master` after 853b merged
**Size:** about 560 counted lines: 330 of Python, 110 of workflow, 120 of Java.

1. Fill the `.tsv`: for each engine the newest release, its URL and `sha256sum` of the download.
2. Write the script with its `--self-test`, the Java arm, then the workflow. Copy the checkout,
   build and cache steps from `benchmark.yml` and the pinned downloads from
   `varka-accelerator-benchmark.yml`. `workflow_dispatch` only, inputs `pr` and `expected-cpu`.
3. A new workflow can be dispatched only once it is on the default branch, so its first run follows
   the merge. Its `--self-test` becomes a step of the docs job of `build_and_test.yml`, beside
   `dev/varka_rows.py --self-test` (:2089), and the script a bullet of `tools.md`.
4. Dispatch, then commit the results and section 9 in a results pull request.

## 9. Outcome

Not started.
