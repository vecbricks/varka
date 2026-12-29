# VARKA-866: Partitioned writes and files with a limit of records

*Planned on 28 December 2026. Code was read at `6ff6da93472`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.*
Folders are named as in `VARKA-854.md`; `W` as in `VARKA-865.md`, whose classes are used by name.

## 1. Where this came from

Milestone row N (`PLAN.md` 2.8, goal G5). `INSERT` into a partitioned table opens a file for each
partition that a task meets, and `maxRecordsPerFile` cuts a file by its number of rows. The entry
"Output Partitions" of the write benchmark takes 203.6 ns a row in version 1 and 217.5 in version 2
on the EPYC 7763 (`sql/core/benchmarks/BuiltInDataSourceWriteBenchmark-jdk25-results.txt`).

**Done when** partitioned writes of each kind of 2.2 and writes with `maxRecordsPerFile` go through
row 865's writer and give the files that Spark gives, with the same rows in the same files; a task
with many open files stays inside its memory; and "Output Partitions" is faster than with Spark's
writer in both versions by the rule of `PLAN.md` 6.1.

## 2. The admission check, done

1. **They already reach our writer.** The data writers of Spark ask the factory of
   `ParquetUtils.prepareWrite` for each file, and the factory is not told of partitions
   (`VARKA-865.md` 2, points 1 and 2). So with 865c merged and the switch on, all of these run. What
   this row owns is that they are *right, inside memory and fast*.
2. **The kinds of write**, and the class of Spark that serves them (`W/FileFormatWriter.scala:384`,
   `W/FileFormatDataWriter.scala`):
   - dynamic partitions: a sort by the partition columns, one open file
     (`DynamicPartitionDataSingleWriter`);
   - the same with `spark.sql.maxConcurrentOutputFileWriters` over 0 (default 0): no sort while the
     number of open files allows it, then a sort of the rest
     (`DynamicPartitionDataConcurrentWriter`, `:406`);
   - static partitions, `PARTITION (p = 1)`: the values are literals in the query's output, so no
     sort by them, and the same classes as above;
   - dynamic overwrite, and partitions with a location of their own: the committer's work;
   - buckets: the same classes with a bucket number;
   - `maxRecordsPerFile`: in both classes and in `SingleDirectoryDataWriter` (`:156`); the next file
     is opened only when one more row comes.
3. **The sort stays Spark's.** It fixes the order of rows inside a file, which must equal Spark's,
   and it works on rows, so a sorted write gives us rows. Splitting batches by partition without a
   sort is what Spark's concurrent writers do, and a user can switch that on.
4. **One writer for each file costs memory.** Row 865's writer holds vectors for 4,096 rows, two
   page buffers of about 1 MB, a compressor, and the values of an open row group. With a hundred
   open files the page buffers alone are 200 MB. They are used by one file at a time, since a task
   writes from one thread.
5. **When memory runs out, the writer that asks may hold nothing.** Row 865 flushes the row group of
   the writer that was refused. With many open files the memory is with the others.

## 3. The design

### 3.1 What the open files of a task share

`EJ/varka/VarkaOpenWriters.java`, new; one for a task attempt, in a map by `TaskContext` attempt id
that its completion listener clears:

    final class VarkaOpenWriters implements AutoCloseable {
      static VarkaOpenWriters forTask(TaskContext context)
      void opened(VarkaParquetOutputWriter w); void closed(VarkaParquetOutputWriter w)
      PageBuffer page(); PageBuffer compressed(); CompressionCodecFactory codecs()
      void reserve(VarkaParquetOutputWriter asking, long bytes)
    }

- The two page buffers and the codec factory move here from `VarkaFileWriter`. A flush uses them
  from its start to its end and keeps nothing in them.
- **`reserve`** takes over from the writer's own rule. On a refusal it flushes the row group of the
  open writer that holds the most bytes, then asks again, until it is granted or no writer holds
  anything; then it fails with Spark's out-of-memory error. Of two that hold the same, the one
  opened first. The shared buffers are taken with the task's first file, sized for one page; what a
  single larger value adds is part of what `append` asks for. What a version 2 flush needs is held
  by `VarkaScanMemory.hold` (`VARKA-865.md` 3.7), here once for the task: for the largest column
  among all open writers. So a flush asks for nothing.
- The listener of `VARKA-865.md` 3.7 moves here too: one for a task, not one for a file.
- **A small file starts small.** The first slice of a writer has 256 rows; when it is full, vectors
  for 4,096 rows take its place. A partition of a few rows never takes more.
- Without a `TaskContext` (some tests), each writer has a `VarkaOpenWriters` of its own.

A failure in a flush of *another* file fails the task, as any write error does: it marks that writer
`failed`, so its `close` writes no footer. The message names the file that was flushed.

### 3.2 Batches

`WriteFilesExec.takesBatches` (`VARKA-865.md` 3.8) is widened by two cases:

- **`maxRecordsPerFile`.** `SingleDirectoryDataWriter.writeBatch` cuts the batch: while rows are
  left, if the limit is reached it opens the next file, then writes `n = min(limit - recordsInFile,
  left)` rows by `VarkaParquetOutputWriter.writeBatch(batch, from, n)`. So no empty file is made at
  the end, as Spark makes none. Each slice is counted in the statistics for its own file.
- **All partitions static**, no buckets: `staticPartitions.size == partitionColumns.size`. Every row
  of the task has the same partition values. `DynamicPartitionDataSingleWriter.writeBatch` reads
  them from the first row, opens the file as `write` does, and hands over the data columns by their
  places in `description.allColumns`, cut by the same limit. If row 0 of a later batch has other
  values, it falls back to `write` row by row, which is always right.
- For the benchmark alone, `private[sql] var batchesForTesting = true` in a companion object of
  `WriteFilesExec`, read by `takesBatches` on the driver: one JVM can then run both ways.

With dynamic partitions, buckets or concurrent writers rows are taken, and the plan has its
transition as today.

*Not chosen*: a batch path for dynamic partitions, by finding the runs of equal values in a sorted
batch: the sort gives rows. *Rule*: 866a's benchmark also times the sorted query into the `noop`
sink. If that is over half of `varka`'s time in "Output Partitions", the lead files a row for a
write without the sort; nothing is built here.

### 3.3 What is deliberately unchanged

The sort, the order of rows in a file, the choice of files, names, committers, statistics by
partition, `Empty2Null` for empty strings in partition columns. Buckets are tested for equal files
and are not measured (`PLAN.md` 1.2). v2's `FileWrite` is reached only by code that builds it, as
`DataFrameWriter` sends file sources to v1; its writer is the same factory's. No configuration is
added; no op count changes. A partitioned Hive table `STORED AS PARQUET` that Spark converts is
written by the same command and factory, and one that it does not convert by Hive's own writer; so
neither has a test of its own here.

## 4. Files

- New: `EJ/varka/VarkaOpenWriters.java` (a). Changed: `VarkaParquetOutputWriter`, `VarkaFileWriter`
  (a); `VarkaParquetWriteBenchmark`, two cases (a).
- Changed: `WriteFiles.scala`, `FileFormatDataWriter.scala` (b).
- Tests: `J/VarkaPartitionedWriteSuite.java`, `J/VarkaOpenWritersSuite.java` (a),
  `VarkaColumnarWriteSuite` (b).
- `docs/sql-varka.md`, "Writing Parquet": which writes take batches (b).

## 5. Tests, and what each is for

**The oracle** for all file tests is the same write by Spark's writer, into another directory:
the same relative directories, for each the same number of files with the same rows **in the same
order** (task and file number come from the file's name), and the catalog's partitions. And the rows
as a set equal those that were generated. The extra key of `VARKA-865.md` 3.3 is asserted in every
file, and the test counts them: none at all is a failure too.

866a, `VarkaPartitionedWriteSuite`:

1. `kindsOfPartitionedWrite`: each line of section 2, point 2; one and two partition columns;
   partition values null, empty, with `/`, `=` and a space, a date, a decimal; a partition of one
   row between large ones.
2. `recordsPerFile`: limits 1, 255, 256, 257, 4,096, 5,000 with 10,000 rows, with and without
   partitions; a number of rows that is a multiple of the limit. *Fails if an empty last file is
   made.*
3. `nullAndEmptyPartitions`: rows whose partition value is null and rows where it is an empty string
   lie in `__HIVE_DEFAULT_PARTITION__`, in one file, and read back as null. *Fails if a writer is
   opened for each of the two values.*
4. `overwrite`: dynamic and static mode, a partition that existed and one that did not; a failure in
   the second of three partitions leaves the table as it was.
5. `aRetryWritesOnce`: a first attempt that fails after its first file; `local[2, 2]`. Rows once.

`VarkaOpenWritersSuite`, with `setRefusalForTesting`:

6. `theLargestIsFlushed`: three open writers with 10, 1,000 and 100 rows; a refusal: the second has
   two row groups at the end, the others one. All rows are there. *Fails if the asking writer alone
   is flushed.*
7. `aRefusalAtEachRequest`: both versions, 20 partitions, concurrent writers on, a refusal at each
   request in turn: right rows or a failed task; nothing charged at the end, no thread's map entry
   left.
8. `aHundredOpenFiles`: 100 partitions, 3 rows each, limit of 200 writers, in a child JVM with 512
   MB and a table of 20 columns: passes. The peak charged is printed and is under 64 MB. *Fails with
   a page buffer for each file.*
9. `aFlushThatFails`: the stream of another file throws during a flush (865's
   `VarkaFaultyFileSystem`): the task fails, and that file has no footer.
10. `fallsBackToTheSort`: more partitions than concurrent writers, so Spark sorts the rest.

866b, `VarkaColumnarWriteSuite`: tests 1 and 2 for static partitions and limits from a cached table,
with the plan asserted to have no transition; dynamic partitions and buckets from the same table,
with the plan asserted to have one; `numOutputRows`, `numFiles`, `numParts`; a static partition of
an empty string.

## 6. The measurement

In `VarkaParquetWriteBenchmark`, by the rule and commands of `VARKA-865.md` section 6: "Output
Partitions" in both versions, the same query into `noop` after its sort, a write from the same range
into 1,000 partitions of about 16,000 rows, and from a cached table with a static partition and with
`maxRecordsPerFile` of 1,000,000.

- *866a merges if* "Output Partitions" is faster than `spark` in both versions, and the 1,000
  partitions do not lose. If those lose, profile the opening of a file first.
- *866b merges if* its two cases are faster than `spark`, and faster than ours with
  `batchesForTesting` off, a second `Case` with that as its `base`, in the same JVM. If they beat
  `spark` alone, the batch path is not worth its code: 866b is dropped and section 9 says so.

### 6.1 Predictions, registered before the run

1. The sort takes 40 to 60 ns of the row, so "Output Partitions" gains less than one `INT` column
   does: about a third off.
2. 1,000 partitions come out near Spark: opening files is most of it, and is the same work.
3. Static partitions gain what whole batches gain in 865g.

## 7. Risks

- **Rows in the wrong partition's file.** Every test compares file by file, not the table as a
  whole.
- **A flush of a writer that is not the current one.** The task has one thread, and `reserve` is
  called only at the start of `append`, before a slice is taken; so no writer is half way through
  one. Test 7 goes through every such moment.
- **Many small row groups** when memory is short: legal, and Spark makes them too, as its memory
  manager shares the pool among writers.

## 8. Sequencing

| part | what | lines | waits for | side by side with |
| :--- | :--- | ---: | :--- | :--- |
| 866a | shared buffers, the largest flushed, partitioned writes tested | 700 | 865f | 865g, 865h |
| 866b | batches with a limit or static partitions | 380 | 866a, 865g | 865h |

### 8.1 Part 866a

**Title:** `[VARKA-866] Write partitioned tables with many open files in bounded memory`
**Branch:** `varka-866a-partitioned-writes`, from `master` after 865f merged
**Size:** about 700 counted lines: 220 of main, 480 of tests.

1. Tests 1 to 5 first, over the merged writer: what fails is a bug of row 865 and is mended here.
2. `VarkaOpenWriters`, the small first slice, tests 6 to 10.
3. The benchmark's cases; both dispatches; the rules; section 9.

### 8.2 Part 866b

**Title:** `[VARKA-866] Take whole batches into static partitions and limited files`
**Branch:** `varka-866b-partitioned-batches`, from `master` after 866a and 865g merged
**Size:** about 380 counted lines: 130 of main, 250 of tests.

1. `writeBatch` in the two data writers, the two cases of `takesBatches`, the suite, dispatch,
   section 9.

## 9. Outcome

Not started.
