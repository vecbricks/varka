# VARKA-865: The writer

*Planned on 28 December 2026. Code was read at `6ff6da93472`; every `file:line` is of that commit.
parquet-java means the sources of 1.18.1, the version of Spark's build. For the
statistics a small program wrote files with that version (2, point 8); nothing else was run for this
plan.*
Folders are named as in `VARKA-854.md`, `VARKA-855.md` and `VARKA-857.md`; `W` is
`sql/core/src/main/scala/org/apache/spark/sql/execution/datasources`. `VarkaScanMemory` and
`VarkaScanVectors` are of row 854, `CompactRows` of 857b, `StoredBounds` of 859a, `VarkaTrialRuns`
of 861a.

## 1. Where this came from

Milestone row M (`PLAN.md` 2.8, goal G5). Spark writes Parquet one row at a time: about 98 ns for a
row of one `INT` and 242 for an `INT` and a `STRING` on the EPYC 7763
(`sql/core/benchmarks/BuiltInDataSourceWriteBenchmark-jdk25-results.txt`). This row writes from
Arrow batches: whole columns are encoded, and parquet-java still lays out the file.

**A wrong byte in a file is worse than a wrong row in an answer, since it stays.** So: our writer is
off by default; it takes a write only if it knows every setting of it; and nothing falls back in
the middle of a file.

**Done when** a table of every type of 3.4 is written from Arrow batches, with statistics, indexes
and footer by the table of 3.3; the files read back equal by our reader, by Spark's and by
parquet-java's own; and the unpartitioned entries of `BuiltInDataSourceWriteBenchmark`, for
`PARQUET_1_0` and `PARQUET_2_0`, are faster than with Spark's writer by the rule of `PLAN.md` 6.1.

## 2. The admission check, done

By reading; what needs a run is a step of a part, with its rule.

1. **One place decides who writes.** Every Parquet write of Spark, v1 and v2, partitioned, bucketed,
   streaming and through Hive tables, gets its file writers from the `OutputWriterFactory` that
   `ParquetUtils.prepareWrite` returns (`W/parquet/ParquetUtils.scala:474`; callers:
   `ParquetFileFormat.scala:87`, `ParquetWrite.scala:41`). It runs on the driver, before the job
   starts, and has the session's settings and the job's `Configuration` with the write's options.
   So the choice is made before the first byte, once for a job, and a retried task makes the same.
2. **That place does not know the partitions**: it is given the schema without them. So this row's
   writer is used for partitioned writes and for `maxRecordsPerFile` too, as soon as it is switched
   on. Spark's `FileFormatDataWriter` opens and closes files, and ours cannot tell. Keeping such
   writes away would need new plumbing that row 866 would then remove. It is not built: this row
   tests one partitioned write, and row 866 owns the rest.
3. **Rows are the usual input.** `WriteFilesExec` runs `child.execute()` (`W/WriteFiles.scala:80`),
   and the write benchmark's source is `spark.range`, which gives rows. G5 is measured there. So the
   writer first takes rows and puts them into Arrow vectors, as the bridge of row 854 does with
   columns, and takes whole batches later (865g).
4. **parquet-java can write pages that we encoded.** `ParquetFileWriter` is public and has
   `startBlock`, `startColumn`, `writeDictionaryPage`, `writeDataPage` with a row count and
   statistics, `endColumn`, `endBlock` and `end(metadata)`. It writes the page headers, checksums,
   column index, offset index, padding and footer. We hand it compressed bytes. **Version 2 needs
   another door**: its public `writeDataPageV2` never calls `withV2Pages`, so the footer's
   `encoding_stats` would call the pages version 1 (`write-statistics.txt`). Only `writeColumnChunk`
   does, which `ColumnChunkPageWriteStore` calls for Spark's writer; that class is public and takes
   uncompressed pages.
5. **Compression too.** `CodecFactory.createDirectCodecFactory` gives a compressor for every codec
   and level that Spark can ask for; Snappy and Zstd work on direct buffers, the rest on arrays. So
   no codec is declined.
6. **The footer's key-values** are what `ParquetWriteSupport.init` returns
   (`W/parquet/ParquetWriteSupport.scala`): Spark's version, the row schema, and for `LEGACY` the
   calendar and `INT96` marks with the time zone. `InternalParquetRecordWriter.close` adds
   `writer.model.name` only if the write support has a name, and Spark's has none. So we call `init`
   and pass on its map and its schema: no key is copied by hand.
7. **`-0.0`.** Two of parquet-java's filters lose rows (`negzero-pushdown.txt`,
   `float-pushdown.txt` in `sql/varka/spikes/parquet-scan/results`): `d = 0.0` drops a row group
   whose *dictionary* has `-0.0` alone, and in 1.18.1 one whose *bounds* are `-0.0`, since 1.18.1
   declares IEEE total order for `FLOAT` and `DOUBLE` and no longer widens bounds. A file can be
   written so that neither happens (3.3).
8. **A page of NaN alone needs NaN bounds.** Spark's schemas give `FLOAT` and `DOUBLE` the order
   IEEE 754, parquet-java's default for them (`PrimitiveType.defaultColumnOrder`), so the statistics
   are `IEEE754DoubleStatistics` and not `DoubleStatistics`, which skips a NaN.
   `write-statistics.txt` (same folder) has footers of both ways: parquet-java's own file has NaN
   bounds for such a page, keeps the column index, and its chunk has the bounds of the numbers,
   since a number replaces a NaN in `updateStats(min, max)`. The same pages without bounds lose the
   chunk's whole index. One page without a `nan_count` clears the chunk's.
9. **Spark's default for `TIMESTAMP` is `INT96`** (`SQLConf.scala:2463`), so it must be written.
10. **`PARQUET_2_0` counts.** The write benchmark runs every case in both versions. In version 2
    parquet-java writes `INT` and `BIGINT` as deltas where a dictionary does not pay. A file of
    plain integers would be legal and much larger for rising numbers. So deltas are written (865f).

Not known, and measured: what a row costs before our code sees it. 865b times that floor.

## 3. The design

### 3.1 Who does what

| class | tree | role |
| :--- | :--- | :--- |
| `BitPack` | `D` | `int` codes to packed bits, any width to 32; the inverse of `BitUnpack` |
| `RunWriter` | `D` | Parquet's hybrid of runs and packed groups, for levels, codes and booleans |
| `IntDictionary`, `LongDictionary`, `BytesDictionary` | `D` | value to code |
| `WriteBounds` | `D` | bounds and NaN count for `FLOAT`, `DOUBLE`, byte strings and booleans |
| `DeltaPack` | `D` | `DELTA_BINARY_PACKED` (865f) |
| `VarkaParquetWriteChoice` | `EJ/varka` | ours or Spark's, and why |
| `VarkaParquetOutputWriter` | `EJ/varka` | an `OutputWriter`: rows to vectors, batches to columns |
| `VarkaColumnWriter` | `EJ/varka` | one column of a row group: buffer, encode, page by page |
| `VarkaFileWriter` | `EJ/varka` | owns `ParquetFileWriter`, the stream, the compressor |

All are written from the format's description. If a builder takes code from another project, its
notice goes into `LICENSE` and `LICENSE-binary`, or `VARKA-864.md` 3.2's script fails.

### 3.2 The choice

    val PARQUET_WRITER_IMPLEMENTATION = buildConf("spark.sql.parquet.writer.impl")
      .doc("The writer of Parquet files: 'spark', or 'varka', which encodes whole columns. ...")
      .version("5.0.0")
      .withBindingPolicy(ConfigBindingPolicy.NOT_APPLICABLE)
      .stringConf.transform(_.toLowerCase(Locale.ROOT)).checkValues(Set("spark", "varka"))
      .createWithDefault(
        sys.env.get("SPARK_PARQUET_WRITER_IMPL").filter(_.nonEmpty).getOrElse("spark"))

beside `spark.sql.parquet.impl` (`VARKA-854.md` 3.1). It is a switch of its own: a bad reader is
switched off and the answer is right again, a bad writer leaves files. The owner agreed on 1 January
2027 (question 12 of `PLAN.md`). A write by the name `parrow` stays what row 854 made it, a write of
ordinary Parquet by the configured writer. **What proves who wrote a file is in the file** (the
extra key of 3.3); tests read it, and no strict write exists.

    public record VarkaParquetWriteChoice(boolean varka, String reason) {
      public static VarkaParquetWriteChoice of(SQLConf conf, Configuration job, StructType data,
          boolean shredding)
    }

`prepareWrite` calls it last, when the job's configuration is complete. With `varka` its factory's
`newInstance` returns `VarkaParquetOutputWriter`; else what it returns today. The first reason that
holds sends **the whole write** to Spark's writer:

- a type, a setting or the version that no merged part writes yet: the table below.
- a column's type is not in 3.4: nested, `VARIANT`, user types, `NullType`, geography, nanosecond
  timestamps, `UUID`, `CHAR` and `VARCHAR` kept as such.
- variant shredding is on for a column: Spark's own class writes those.
- a rebase mode is `LEGACY` and a column needs it: `spark.sql.parquet.datetimeRebaseModeInWrite` for
  `DATE`, micros and millis, `...int96RebaseModeInWrite` for `INT96`; old calendars are written by
  Spark.
- `parquet.write.support.class` is not `ParquetWriteSupport`: cannot happen today; a guard.
- a `parquet.*` key in "must have its default", or one that nobody listed: 3.5.

**What each part still declines.** The reason reads "not written yet: <what>". A part removes its
own lines, in the choice and in test 10, which holds both ways.

| what is declined | from 865c until |
| :--- | :--- |
| `FLOAT`, `DOUBLE`, `BOOLEAN`, `TINYINT`, `SMALLINT`, `TIME`, `DECIMAL` | 865d |
| `TIMESTAMP` with `outputTimestampType` `INT96`, the default, or `TIMESTAMP_MILLIS` | 865d |
| `STRING`, `BINARY` | 865e |
| `parquet.writer.version` other than `PARQUET_1_0` | 865f |

The driver logs one line at info level when the configuration is `varka`: "Varka's Parquet writer"
or "Spark's Parquet writer: <reason>". 865g shows the same in `EXPLAIN`.

### 3.3 What must equal Spark's file, and what may differ

- key-values: **equal**: the map of `ParquetWriteSupport.init`. One key more,
  `org.apache.spark.sql.parquet.varkaWriter`, value `1`, raised when our bytes change, so files of a
  bad version can be found.
- `created_by`: **equal**: `ParquetFileWriter.end` writes parquet-mr's text, which every reader can
  parse; other readers then trust text statistics and do not shift `INT96`.
- schema, nullability, field ids, annotations: **equal**: `init`'s schema.
- `DECIMAL`: **equal**: `INT32` to 9 digits, `INT64` to 18, else `FIXED_LEN_BYTE_ARRAY`; all fixed
  with `writeLegacyFormat`.
- `TIMESTAMP`: **equal**: `INT96`, micros or millis by `outputTimestampType`.
- calendar: **equal**: `CORRECTED` as it is; `EXCEPTION` raises Spark's error; `LEGACY` is declined.
- null count: **equal**.
- bounds: integers, dates, times, strings, decimals, booleans: **equal** for a chunk; the 4,096-byte
  limit and the truncation in the column index are parquet-java's own.
- bounds: `INT96`: none, only the null count. Spark's file has them if all values are the same; no
  reader of Spark uses them.
- bounds: `FLOAT`, `DOUBLE`: least and greatest without NaN; **a zero as least is written `-0.0`, a
  zero as greatest `+0.0`**. That widens, so it is legal, and is what Spark 4.3.0 wrote.
- NaN: `nan_count` on every page; a page or chunk of NaN alone has NaN bounds, as parquet-java's
  (the table below).
- dictionary: may differ. **If one zero is in it, the other is added**, unused if need be: a
  dictionary filter then keeps the group.
- column index, offset index: always there, as Spark's; borders of pages may differ.
- Bloom filters: a write that asks for them is declined.
- codec, level: **equal**, and the file's name with it; the bytes are the codec's.
- page checksums, size statistics: as the settings say; on by default.
- encodings: may differ, inside 3.6's list, which is parquet-java's own list for the version.
- pages: at most `parquet.page.size` bytes and `parquet.page.row.count.limit` rows; the place may
  differ.
- row groups: at most `parquet.block.size` bytes **before** encoding, so usually fewer rows than
  Spark's.
- sort columns: none in the footer: Spark writes none.
- rows and their order; records in a file; empty partitions; file names: **equal**: Spark's code
  above us decides (`W/FileFormatDataWriter.scala:156`); a file with no rows has schema and
  key-values.
- summary files, committer: untouched: `ParquetOutputCommitter`, reading our footers.

**Statistics, case by case.** The middle column is what parquet-java 1.18.1 left in files of its own
(`write-statistics.txt`); "same" means the same bytes. Page bounds are those of the column index.

| case | parquet-java | ours |
| :--- | :--- | :--- |
| numbers and NaN in a page | bounds of the numbers, `nan_count` | same |
| page of NaN alone | least and greatest NaN by IEEE order, so `-NaN` first | same |
| that page first, then numbers | chunk: bounds of the numbers | same |
| chunk of NaN alone | NaN bounds, `nan_count` | same |
| `-0.0` alone | both bounds `-0.0` | `-0.0` and `0.0` |
| `0.0` alone | both bounds `0.0` | `-0.0` and `0.0` |
| a zero as least or greatest | its own sign | `-0.0` as least, `0.0` as greatest |
| page of nulls alone | null page, no bounds; `nan_count` 0 for floats | same |
| chunk of nulls alone | null count, no bounds | same |
| no rows | no row group | same |
| integers, dates, times, `BOOLEAN` | exact bounds, no `nan_count` | same |
| decimal as fixed bytes | exact bounds, compared as signed numbers | same |
| `INT96`, values differ | null count, no bounds, no column index | same |
| `INT96`, all values equal | that value as bounds, no index | null count alone |
| text or binary to 64 bytes, empty too | exact | same |
| longer, column index | cut to 64: least cut, greatest cut and raised | same |
| longer, greatest cannot be raised (all `FF`) | greatest stays whole | same |
| longer, chunk, both together under 4,096 | exact, not cut | same |
| chunk, over that | no statistics at all, no null count; the index stays | same |

What cuts and what drops is parquet-java's code behind `ParquetFileWriter`; ours hands over exact
bounds. **The zeros are the one place where we differ on purpose**: with Spark's own filters
`d = 0.0` finds no row where `-0.0` is stored, both by bounds and by dictionary
(`negzero-pushdown.txt`, `float-pushdown.txt`).

### 3.4 Types

- `BOOLEAN`: `BOOLEAN`; bits.
- `TINYINT`, `SMALLINT`: `INT32`; widened with the sign.
- `INT`, `DATE`, year-month interval: `INT32`; as it is.
- `BIGINT`, `TIMESTAMP_NTZ`, day-time interval: `INT64`; as it is.
- `TIMESTAMP` in micros: `INT64`; as it is.
- `TIMESTAMP` in millis: `INT64`; `DateTimeUtils.microsToMillis`, value by value.
- `TIMESTAMP` as `INT96`: dictionary on the micros; each entry through `DateTimeUtils.toJulianDay`.
- `TIME(p)`: `INT64`; to 6 digits nanoseconds over 1,000 (`nanosToMicros`), above as it is.
- `FLOAT`, `DOUBLE`: the same; bits, so a NaN keeps its own.
- `DECIMAL` to 18 digits: `INT32`, `INT64`, or fixed bytes; the low 8 of the 16 bytes, cut or
  turned.
- `DECIMAL` above: fixed bytes, `Decimal.minBytesForPrecision`; the low bytes, turned.
- `STRING` of any collation, `BINARY`: `BINARY`; bytes.

**`EXCEPTION`** (dates and timestamps before the calendar switch raise): `StoredBounds` gives the
least value of a slice; only if it is before the switch, a plain loop calls
`DataSourceUtils.createDateRebaseFuncInWrite` or its timestamp twin value by value, which raises
Spark's error for the first such row.

**A null in a column that is not nullable** raises what Spark raises
(`ParquetWriteSupport.scala:197`, `notNullAssertViolation`): the validity bits of a `REQUIRED`
column are counted for each slice.

### 3.5 The keys under `parquet.`

A `static final Map<String, Use>` in the choice, `enum Use { HONOURED, IGNORED, DEFAULT_ONLY }`,
with every key of `ParquetOutputFormat` and what else has the prefix. A key of the job's
configuration that is missing in it is a reason, with its name; so is any key with `#`, which sets
one column.

- honoured: `block.size`, `page.size`, `dictionary.page.size`, `enable.dictionary`,
  `writer.version`, `compression`, `compression.codec.zstd.level` and `.workers`,
  `writer.max-padding`, `columnindex.truncate.length`, `statistics.truncate.length`,
  `block.row.count.limit`, `page.row.count.limit`, `page.write-checksum.enabled`;
  `enable.summary-metadata` and `summary.metadata.level` by the committer; `write.support.class`
  checked by 3.2.
- ignored: `page.size.row.check.min`, `.max`, `page.size.check.estimate` (how often parquet-java
  looks at sizes; we cut exactly), `memory.pool.ratio`, `memory.min.chunk.size` (Spark's memory
  manager rules here); all that readers use: `read.*`, `filter.*`, `private.read.*`, `split.files`,
  `task.side.metadata`, `strict.typing`, `metadata.read.parallelism`,
  `page.verify-checksum.enabled`, `hadoop.vectored.io.enabled`, `strings.signed-min-max.enabled`,
  `decrypt.off-heap.buffer.enabled`, `benchmark.*`, `thrift.*`.
- only with its default: `enable.bytestreamsplit`, `validation`, `page.value.count.threshold`,
  `bloom.filter.*`, `column.statistics.enabled`, `size.statistics.enabled`, `compression.level`,
  `crypto.factory.class`, `encryption.*`, `example.schema` (the last three: not set).

A test holds the map to the class: each `public static final String` of `ParquetOutputFormat` that
begins with `parquet.` must be in it, so a new version of parquet-java fails the test and not a
file.

### 3.6 Encodings

Chosen when the row group ends, for the whole chunk. A chunk never mixes a dictionary with others.

| stored type | version 1 | version 2 |
| :--- | :--- | :--- |
| `INT32`, `INT64` | dictionary, else `PLAIN` | dictionary, else `DELTA_BINARY_PACKED` |
| `INT96`, `FLOAT`, `DOUBLE`, `BINARY` | dictionary, else `PLAIN` | the same |
| fixed bytes | `PLAIN` | dictionary, else `PLAIN` |
| `BOOLEAN` | `PLAIN` | `RLE` |

- In version 1 dictionary and data pages say `PLAIN_DICTIONARY`; in version 2 `PLAIN` and
  `RLE_DICTIONARY`. Definition levels are `RLE`; a `REQUIRED` column has none.
- parquet-java writes strings and fixed bytes of version 2 as `DELTA_BYTE_ARRAY`. We write them
  `PLAIN`: every reader takes it, and Gluten's exclusion list shows a reader that fails on such
  decimals. *Rule in 865f*: if a file of `s_many` or `dec38` in version 2 with Snappy is over 1.1
  times as large as Spark's, the lead files a row for `DELTA_LENGTH_BYTE_ARRAY`; the part merges.
- **Collecting.** Values go dense (without nulls, by `CompactRows`) into the column's buffer. With
  dictionaries on, each value is looked up as it comes and the buffer holds `int` codes. The
  dictionary is given up when its plain bytes pass `parquet.dictionary.page.size`, or when after the
  first 20,000 values dictionary and packed codes together are no smaller than plain. Then the codes
  are turned back into values and the column goes on plain until the row group ends. The next row
  group tries again.
- **At the end** the dictionary wins if its page and the packed codes are smaller than plain.
- **The dictionaries** are open-addressing tables in arrays, twice as large as their entries at
  least, keyed by the raw bits (so each NaN and each zero is itself), for `BytesDictionary` by a
  64-bit hash and then the bytes. Lookup is scalar: a gather finds nothing here that a cache miss
  does not hide. If the profile of 865c shows over 40% of an integer column in it, the lead files a
  row; no other form is tried here.

### 3.7 From a row to a file

`VarkaParquetOutputWriter(String path, StructType data, TaskAttemptContext context)`:

- `write(InternalRow)`: one field writer a column (`ArrowWriter.createFieldWriter`) over vectors of
  `VarkaScanVectors` with 4,096 rows; when they are full, `append(vectors, 0, 4096)`.
- `append` is all or nothing for a slice: first the memory of every column is asked for, then each
  `VarkaColumnWriter` takes its slice. A refusal **flushes the row group** and asks again; a second
  refusal fails the task with Spark's out-of-memory error. Before a flush needs memory of its own,
  for a packed page and its compressed form, the writer already has it: both page buffers are taken
  when the file is opened, sized for one page, and grow only for a single value larger than a page.
- **A row group ends** when the values and codes held reach `parquet.block.size`, or the row limit,
  or before memory runs out. Slices of 4,096 rows are cut at a limit of rows exactly.
- **Flushing** goes column by column and page by page: levels and values into one direct buffer, the
  codec, `writeDataPage`. A page ends before the value that would pass its limit of bytes, and at
  the limit of rows. No compressed page is kept. The encodings of levels are named as parquet-java
  names them: `BIT_PACKED` where a column has none.
- **Version 2 (865f)** goes through a `ColumnChunkPageWriteStore` whose schema is the one column,
  made by its `builder()` with our compressor, allocator and settings: `getPageWriter(column)`,
  `writeDictionaryPage`, `writePageV2` for each page, `flushToFileWriter(writer)`, `close()`. It
  keeps the chunk's compressed pages until then. So that a flush still asks for nothing,
  `VarkaScanMemory` gets `void hold(long bytes)`: the account asks for that much and keeps it, and
  between `beginFlush()` and `endFlush()` its listener takes from the held bytes first. `append`
  holds what the largest column has gathered, a sixth more, and one page. The compressor's buffers
  come from the allocator for `ByteBuffer`s that row 855c adds to `VarkaScanMemory`, so they are
  charged.
- Page statistics are made with `Statistics.getBuilderForReading(type).withMin(..).withMax(..)
  .withNumNulls(..).withNanCount(..)`; the NaN count is given for `FLOAT` and `DOUBLE` alone.
  parquet-java merges them into the chunk's and the index's. `SizeStatistics` gets the bytes of
  strings and the counts of levels by its public constructor.
- `VarkaFileWriter` builds `ParquetProperties` from the same getters of `ParquetOutputFormat` as its
  `getRecordWriter`, and opens `ParquetFileWriter(OutputFile, schema, CREATE, blockSize, padding,
  null, props)`. `CREATE`: a file that exists raises `FileAlreadyExistsException`, which Spark
  handles.

**Failure.** Any exception inside `write`, `append` or `close` sets `failed` and goes up.

- `close()` of a failed writer writes no footer: it aborts a stream that has `ABORTABLE_STREAM` and
  closes any other, as `ParquetOutputWriter.closeAbortedOutputStream` does, without its reflection,
  since our own `OutputFile` keeps the stream. A file cut short has no footer and no reader takes
  it.
- If something else in the task failed, Spark's `abort` closes a healthy writer, which finishes its
  file, and the committer deletes it, as today.
- **Nothing falls back.** A retry is a new task attempt with a new file, and ours again. The message
  names the switch: "... written by Varka's Parquet writer (spark.sql.parquet.writer.impl)".
- `close()` is safe to call twice. A task-completion listener frees what is still held:
  `DynamicPartitionDataConcurrentWriter` stops closing its writers at the first exception. The
  reason that row 854 registers none (SPARK-37089: a consumer may still read the scan's memory after
  the task's end) is not there: nobody reads a writer's buffers.

### 3.8 Whole batches (865g)

`WriteFilesExec` gets `lazy val takesBatches`: the format's class is exactly `ParquetFileFormat`,
the choice is ours, there are no partition columns, no buckets and no limit of records in a file
(row 866 lifts the last), and `child.supportsColumnar`; and `override def supportsColumnar =
takesBatches`. `ApplyColumnarRulesAndInsertTransitions` then leaves the child in batches: for a
planned write it asks `write.child.supportsColumnar` (`EX/Columnar.scala:643-648`).

- `doExecuteWrite` runs `child.executeColumnar()` if `takesBatches`, else `child.execute()`.
  `FileFormatWriter.executeTask` is split: what makes the attempt, commits and aborts takes a
  function that writes, and both kinds of input share it.
- `SingleDirectoryDataWriter.writeBatch(batch)` calls `VarkaParquetOutputWriter.writeBatch(batch, 0,
  rows)`. If the factory gave another writer (somebody set a key between planning and running), it
  writes the batch's rows one by one.
- `WriteTaskStatsTracker` gets `def newRows(path: String, batch: ColumnarBatch): Unit`, which calls
  `newRow` for each row by default; `BasicWriteTaskStatsTracker` overrides it with a count.
- **A column of an Arrow vector is read in place**, with its offset. Any other class of column
  (`VarkaFormVector` of row 858, on-heap vectors, constants) is copied through the field writers.
  *Rule*: if copying `s_few` from Parquet to Parquet does not beat Spark, codes are handed on:
  `BytesDictionary` maps each entry of the incoming dictionary once a batch.
- `EXPLAIN` shows `ParquetWriter: varka` or `spark: <reason>` on the node, only when the
  configuration is `varka`, so no golden file moves.

### 3.9 Reading back (865h)

`spark.sql.parquet.writer.varka.checkShare`, a double from 0 to 1, default 0: the share of files,
chosen by a hash of the file's name, that `close()` reads again before it returns, so before the
task commits. While writing, each column keeps an order-sensitive 64-bit hash over its *stored*
values and nulls. The check reads the file with **parquet-java's own reader** (`ParquetFileReader`,
`ColumnReadStoreImpl`), which shares no code with ours and gives stored values, so that no
conversion hides anything; it compares counts and hashes, and that each value but a NaN lies inside
its chunk's bounds. A difference fails the task and names file and column; so does a file without
the extra key, since the check then reads another writer's work. The plan of the milestone names
Spark's reader for this; its converted values would need a second hash for each form, and the tests
read by it anyway.

**Leaving a column uncompressed** (question 1 of `PLAN.md`, answered (a): off by default):
`spark.sql.parquet.writer.varka. leaveUncompressed`, false. When true, a chunk's compressed pages
are kept until its end; if they are not at least a tenth smaller together, the chunk is written with
codec `UNCOMPRESSED`. In 865h.

### 3.10 What is deliberately unchanged

Spark's writer, the default, every committer and file name; partitioned writes beyond a test, and
batches for them (row 866); bucketed inserts, which `PLAN.md` 1.2 leaves out: they go through our
writer when it is on, are tested for equal files and promised nothing. The setting for the reader.
No op count changes.

## 4. Files

- `D/{BitPack,RunWriter,IntDictionary,LongDictionary,BytesDictionary,WriteBounds}.java` (new): a.
- `J/benchmark/VarkaParquetWriteBenchmark.java` (new): b.
- In `EJ/varka`: `VarkaParquetWriteChoice`, `VarkaParquetOutputWriter`, `VarkaColumnWriter`,
  `VarkaFileWriter` (new): c.
- `ParquetUtils.scala`, `SQLConf.scala` (changed): c.
- the writers of c for more types (changed): d, e, f; `VarkaScanMemory`, `hold` (changed): f.
- `J/VarkaFaultyFileSystem.java`, `VarkaWrittenFiles` (new, test tree): c.
- `D/DeltaPack.java` (new): f.
- `WriteFiles.scala`, `FileFormatWriter.scala`, `FileFormatDataWriter.scala`,
  `WriteStatsTracker.scala`, `BasicWriteStatsTracker.scala` (changed): g.
- `EJ/varka/VarkaWrittenFileCheck.java` (new), `SQLConf.scala`: h.
- `varka-parquet-suites.yml`, `dev/varka_parquet_suites.py` (changed),
  `sql/varka/spark_suites/parquet_write_excluded.tsv`, `parquet_declines.tsv` (new): h.

Hand-kept lists: `docs/sql-varka.md`, a section "Writing Parquet" (c, and each part that adds a
type); `sql/varka/MAP.md`; `VarkaVectorTemplateWarmup`'s callers, for `BitPack` and `CompactRows` in
the writer (c). `SparkConfigBindingPolicySuite` for each configuration.

## 5. Tests, and what each is for

**The oracle is the rows that were generated**, never what one of our own classes read back. Each
file test reads by parquet-java, by Spark's reader and as `parrow`, and first asserts the extra key
in the footer (`VarkaWrittenFiles.assertOurs(dir)`), or it could pass with Spark's file.

865a, in `D`, at 128 bits too, in a child JVM. Oracles are plain loops in the suites:

1. `VarkaBitPackSuite`: every width 0 to 32, counts 0 to 70, random and all-ones; the byte after the
   last is unchanged. Its twin in `sql/core` reads the bytes by parquet-java's
   `RunLengthBitPackingHybridDecoder`.
2. `VarkaRunWriterSuite`: all sequences of 12 bits, runs of 7, 8, 9 and 1,000, a last group that is
   not full. *Fails if a run that begins inside a group of eight is written as a run.*
3. `VarkaDictionarySuite`: values equal by `==` and not by bits (`0.0` and `-0.0`, two NaNs) get
   codes of their own; strings that share a hash too: the public method computes the hash and calls
   the package-private `code(long hash, long address, int length)`, which the test calls; growth;
   turning back.
4. `VarkaWriteBoundsSuite`: NaN first, last, alone; zeros of either sign alone and mixed; the
   extreme value at each place of 0 to 70; strings with bytes over 127 compared as unsigned.

865c, `VarkaParquetWriteSuite`; the types of c, then of each later part, one list:

5. `rowsComeBack`: each type; nulls none, all, a tenth, first and last row; 0, 1, 4,095, 4,096,
   4,097 and 100,000 rows; dictionary kept, given up by size, given up after 20,000 values; several
   row groups by a small `parquet.block.size`; both page limits.
6. `footerIsSparks`: the same rows by both writers: equal key-values but ours, schema by `equals`,
   `created_by`, null counts, bounds by chunk but for the named zeros. Settings: field ids, legacy
   format, each timestamp type.
7. `boundsHoldEveryValue`: for each page by the column index and each chunk, against the generated
   values by a plain loop. *Fails if a page's bounds come from its neighbour.*
8. `noReaderLosesAZero`: 1,000 rows of `-0.0`, of `0.0`, and both; `=`, `>=`, `IN`, `<=` with either
   zero, dictionary on and off, read by **Spark's reader with pushdown on**, against pushdown off.
   *Fails today with Spark's own files.*
9. `statisticsCaseByCase`, one case for each line of the table in 3.3: chunk bounds, counts and
   column index equal those of a file by Spark's writer with the same page borders, but for the
   lines that say otherwise, which are compared with the table. NaN lines run for `FLOAT` and
   `DOUBLE`, for NaN and `-NaN`, the page of NaN alone first, in the middle and last; there `d > 5`,
   `d < 5` and `d = 2` return in Spark's reader what they return with pushdown off. *Fails if such a
   page is handed over without bounds*: the index is gone.
10. `declined`: `notWrittenYet` first: for each type of 3.4, each `outputTimestampType` and both
    versions one write of ten rows; those in the table of 3.2 have no extra key and the driver's
    line has the reason, all others have the key. *So a part that adds a type and leaves its
    decline, or takes a write that it cannot do, fails here.* Then a line of each reason of 3.2 and
    each key of the third row of 3.5: Spark's writer, seen by the missing key, and the reason. A
    made-up `parquet.foo` too. And the test of 3.5.
11. `failsWithoutAFallback`: a stream that throws at the n-th write, for each n of a small file: the
    task fails, no file is left after the job, no footer in the temporary one before; a second
    attempt succeeds. `exceptionMode`: a date of 1500 raises Spark's class.
12. `memory`: a refusal at each request in turn (`setRefusalForTesting`): the file is right with
    more row groups, or the task fails; nothing is charged at its end.
13. `aPartitionedWrite`, `anEmptyTable`, `summaryFiles`, `aFileThatExists`.

865d: tests 5 to 7 for its types; `int96AgainstSpark`: the 12 bytes equal Spark's for values on both
sides of 1970 and at both ends of the range. 865e: strings empty, of 1 byte, of 3 MB (one page
each), 2 distinct and all distinct; collated. 865f: `VarkaDeltaPackSuite` against parquet-java's
reader, with differences that overflow; tests 5, 9 and 12 in version 2, page headers read
back. `encodingStatsAreSparks`, both versions, dictionary and plain: `getEncodingStats()` of each
chunk has `usesV2Pages()` and the kinds of dictionary and data encodings of Spark's file, where 3.6
does not choose another. *Fails with the public `writeDataPageV2`.*

865g, `VarkaColumnarWriteSuite`: a cached table, a Parquet table and a range written: the plan has
no transition where `takesBatches`; rows, `numOutputRows`, files and bytes in the metrics; AQE on
and off; planned write off; `CREATE TABLE AS`, `INSERT`, `INSERT OVERWRITE`; a key set after
planning; every class of column vector; a reused batch. *Fails if a slice is kept by reference after
`writeBatch` returns*: the source overwrites its vectors.

865h, `VarkaWrittenFileCheckSuite`: a file system of the test tree, `VarkaFaultyFileSystem`
(`fs.faulty.impl`, over `RawLocalFileSystem`), changes one bit of a page as it is written, checksums
off, in each column in turn: the task fails. It is also the stream that throws in test 11. **No hook
in main code is added by this row**; `setRefusalForTesting` is row 854's. A share of 0.5 over 1,000
made-up names chooses 400 to 600. The suites: Spark's Parquet, insert and partition suites with
`SPARK_PARQUET_WRITER_IMPL=varka` and a share of 1, by the script and job of row 854, whose excluded
list for writing holds only tests that assert Spark's own encodings or page borders, each with its
reason, and with a count of who wrote (below); `V1WriteCommandSuite`, `InsertSuite`,
`PartitionedWriteSuite`, `BucketedWriteSuite`, `FileFormatWriterSuite` are added.

**The count.** The job must not be green because Spark's writer wrote. The choice logs its line for
each job at info level, so the script counts in `sql/core/target/unit-tests.log` the lines "Varka's
Parquet writer" and "Spark's Parquet writer: <reason>".
`sql/varka/spark_suites/parquet_declines.tsv`, new, has one line a kind of reason (nested type,
`LEGACY`, a key, ...) and one for "ours", with the counts of the part's first run. It **fails** on a
kind that is not listed, on a kind over 1.1 times its count, and on "ours" under 0.9 times. The same
for reading: 865h adds to `VarkaParquetReader` a line for each task's first file of ours, beside the
bridge's line of row 854, and two sets of lines in the list. The script's self-test has a log with
no line of ours, which fails.

## 6. The measurement

`VarkaParquetWriteBenchmark`, by the rule of `PLAN.md` 6.1, is a `Trial` (`VARKA-861.md` 3.8): a
case is one write, `base` with `spark.sql.parquet.writer.impl=spark` and `now` with `varka`; both
return the number of rows of the job's metric. `saves` is 0.03. The cached tables are made in
`cases`, as they do not outlive a start. The cases of `BuiltInDataSourceWriteBenchmark` but the
bucketed one, in both versions, with its source and Snappy; and each column of `wide` (row 853)
written from a cached table. The first start prints the files' sizes.

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f class="VarkaParquetWriteBenchmark" \
      -f extra-java-options="--add-modules jdk.incubator.vector"

and once with `-f expected-cpu="AMD EPYC 9V45"`.

- **The floor (865b).** Two more cases for each write, both against the `base` `spark`: `noop`, the
  same query into the `noop` sink, and `vectors`, the same through a loop that fills Arrow vectors
  by field writers and drops them. All arms of 865b return null, as a sink counts no rows; the
  verdicts are not used, only the times. *Rule for 865c*: if `vectors` less `noop` takes over a
  quarter of `spark` on a case, `write(row)` uses writers of its own for 4 and 8 byte types, which
  put `row.getInt(i)` and `row.getLong(i)` straight into the buffer, in place of `ArrowWriter`'s.
- *A part c to g merges* if each of its cases is faster than `spark`. If one is not, profile it,
  mend, dispatch again; after two rounds it merges with the case declined by type or version in
  3.2, written in section 9 and shown to the owner, since G5 then misses an entry.
- **Size.** Files over 1.1 times Spark's are named in section 9 with the reason.
- `BuiltInDataSourceWriteBenchmark` itself is run once at the end with the switch on and its result
  committed under a name of its own.

### 6.1 Predictions, registered before the run

1. The floor: `vectors` less `noop` is under 15 ns a row for one `INT`, so `ArrowWriter` stays.
2. One `INT` column takes less than half of Spark's time in both versions; `INT` and `STRING` about
   two thirds, since Snappy over the digits stays.
3. Files with a dictionary are within 5% of Spark's size, plain ones equal.
4. In version 2 rising integers are as small as Spark's; `s_many` is within 1.1.

## 7. Risks

- **A wrong file.** Three readers in every test, bounds against values, the check before commit in
  all suites, a version in the footer. The default stays Spark's; the owner turns it on.
- **Another reader refuses what parquet-java takes.** Row 867 has four of them read our files. No
  claim that "every reader takes them" is made before it.
- **Two copies**, row to vector and vector to buffer. The floor of 865b shows the first.
- **More row groups than Spark's** where dictionaries are small, since we count before encoding: up
  to several times. The footer grows by that; a scan's split does not change, which goes by bytes.
- **parquet-java's `Statistics` or its order changes** with a new version: tests 6, 8 and 9.

## 8. Sequencing

| part | what | lines | waits for | side by side with |
| :--- | :--- | ---: | :--- | :--- |
| 865a | packing, runs, dictionaries, bounds | 880 | nothing | 865b |
| 865b | the benchmark and the floor | 260 | 853a, 861a | 865a |
| 865c | choice, writer, integers and dates | 930 | 865a, 865b, 854a, 855d, 857b, 859a | |
| 865d | floats and the other fixed types | 790 | 865c, 855f, 859b | 865e |
| 865e | strings and `BINARY` | 480 | 865c, 856a | 865d |
| 865f | version 2 | 650 | 865d, 865e | 865g |
| 865g | whole batches | 640 | 865e, 858a | 865f |
| 865h | the check, Spark's suites, uncompressed chunks | 860 | 865f, 865g, 854d | |

The switch has the default `spark` all the while.

### 8.1 Part 865a

**Title:** `[VARKA-865] Encode Parquet's levels, codes and dictionaries by vectors`
**Branch:** `varka-865a-page-encoders`, from `master`
**Size:** about 880 counted lines: 430 of main, 450 of tests.

1. `BitPack`, `RunWriter` with tests 1 and 2; then the dictionaries and `WriteBounds`, 3 and 4.
   Addresses are `long`, as in the decoders of 855b. No store passes the end that was asked for.

### 8.2 Part 865b

**Title:** `[VARKA-865] Measure what a Parquet write costs before the encoder`
**Branch:** `varka-865b-write-floor`, from `master` after 853a and 861a merged
**Size:** about 260 counted lines, all benchmark.

1. The class with the cases `noop` and `vectors`; a suite that calls each arm on 1,000 rows.
2. Both dispatches; results, the rule's answer in section 9.

### 8.3 Part 865c

**Title:** `[VARKA-865] Write integer and date columns to Parquet from Arrow`
**Branch:** `varka-865c-parquet-writer`, from `master` after 865a, 865b, 854a, 855d, 857b and 859a
merged
**Size:** about 930 counted lines: 540 of main, 390 of tests.

1. The configuration, the choice with the map of 3.5, test 10; `newInstance` still Spark's.
2. `VarkaFileWriter`, `VarkaColumnWriter`, `VarkaParquetOutputWriter`: `INT`, `BIGINT`, `DATE`, both
   intervals, `TIMESTAMP_NTZ`, `TIMESTAMP` in micros; version 1. All else is declined by the table
   of 3.2.
3. Tests 5 to 7 and 11 to 13; the arm `varka` for these types; dispatches; section 9.

### 8.4 Part 865d

**Title:** `[VARKA-865] Write floats, booleans, decimals, TIME and INT96 columns`
**Branch:** `varka-865d-writer-fixed-types`, from `master` after 865c, 855f and 859b merged
**Size:** about 790 counted lines: 330 of main, 460 of tests.

1. `FLOAT` and `DOUBLE` with the table of 3.3 and tests 8 and 9.
2. The other forms of 3.4, type by type, each with its line in the list of test 5. Its declines go
   from 3.2's table and test 10. Dispatch.

### 8.5 Part 865e

**Title:** `[VARKA-865] Write strings and binary columns from Arrow`
**Branch:** `varka-865e-writer-strings`, from `master` after 865c and 856a merged
**Size:** about 480 counted lines: 210 of main, 270 of tests.

1. `BytesDictionary` in `VarkaColumnWriter`, the plain form, bounds; tests; dispatch. 865d and 865e
   both add cases to `VarkaColumnWriter`; the second to merge takes in the first. The declines of
   `STRING` and `BINARY` go.

### 8.6 Part 865f

**Title:** `[VARKA-865] Write Parquet's version 2 pages with delta integers`
**Branch:** `varka-865f-writer-v2`, from `master` after 865d and 865e merged
**Size:** about 650 counted lines: 300 of main, 350 of tests.

1. `DeltaPack`: blocks of 128 with 4 mini-blocks, parquet-java's shape. Pages by the
   store of 3.7, levels apart and not compressed; `hold` with the memory test 12 in version 2. The
   decline of version 2 goes. The rule of 3.6 on sizes. Dispatch.

### 8.7 Part 865g

**Title:** `[VARKA-865] Hand whole batches from a query to the Parquet writer`
**Branch:** `varka-865g-writer-batches`, from `master` after 865e and 858a merged
**Size:** about 640 counted lines: 290 of main, 350 of tests.

1. The split of `executeTask`, with no change of behaviour: `FileFormatWriterSuite`,
   `V1WriteCommandSuite` pass. 2. 3.8, its suite, `EXPLAIN`. 3. The columns of `wide`; dispatch.

### 8.8 Part 865h

**Title:** `[VARKA-865] Check written files and run Spark's suites with the writer`
**Branch:** `varka-865h-writer-check`, from `master` after 865f, 865g and 854d merged
**Size:** about 860 counted lines: 270 of main, 290 of tests, 300 of script, workflow and lists.

1. The check and its suite; `leaveUncompressed` with a test that a chunk of random bytes has codec
   `UNCOMPRESSED` and one of zeros has Snappy.
2. The job: a second job of `varka-parquet-suites.yml`, `env` as in 5, the script's `--list` option
   for the second file. Fill the list; a wrong file is never listed.
3. `BuiltInDataSourceWriteBenchmark` with the switch on; section 9.

## 9. Outcome

Not started.
