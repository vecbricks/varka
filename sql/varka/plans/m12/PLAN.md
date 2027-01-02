# Varka Milestone 12 Plan: Parquet in and out, and a Spark to download

*Opened 27 December 2026, while milestone 9 runs. The owner set the theme the same day. No row
starts before milestone 11 closes; reading and small experiments beside the work in flight are
allowed. The owner answered the questions of section 7 on 1 January 2027, all but 5 and 15, and
decides later when a preview of row L may appear. The rows have letters, and since 28 December 2026
the numbers 853 (A) to 868 (P); section 3 has both.*

Spark and Varka were read for this plan at master `9e758402ad1`; line numbers are of that
commit. The measurements are in `sql/varka/spikes/parquet-scan`. They come from
GitHub's runners, on three to five kinds of CPU, with generated data in memory; `levels-mix.txt`
alone is from a laptop.

## 1. The question, and what "done" means

**Can a query over Parquet files stay in Varka from the file to the answer, and back into a file,
with Spark's result, faster than Spark on every shape, in a Spark that anyone can download?**

Today it cannot. Spark's reader fills its own vectors. Over them Varka leaves a filter to Spark, and
a projection falls back on every batch with a copy (`VarkaColumnarRule.scala:446-452`,
`VarkaProjectExec.scala:270-280`). So Varka's published gains hold for cached Arrow data alone.

**The owner's decisions (27 December 2026).**

1. The milestone ends with a vectorized Parquet reader that returns Arrow batches and a writer that
   accepts them. The aim is a best-in-class Parquet data source.
2. Users get a **distribution**: a Spark with Varka in it, which replaces the vanilla one.
3. Users switch the reader and the writer by a **SQL configuration**, as `spark.sql.orc.impl` does
   for ORC. The format's name stays `parquet`. A second name, `parrow`, is a **strict mode for
   tests**: it fails where the other falls back.
4. Bold ideas are wanted: a reader generated for the query and the file, and a decompressor of our
   own. This plan takes both, each behind a measurement (2.6, 2.7).
5. The finish line for speed is to **beat Spark everywhere**. Against other engines the plan
   promises a comparison and no result.
6. *Of 1 January 2027*: the code is **"initially in Varka but later in a separate repo"**. So the
   reader and the writer are built here so that they can be lifted out (2.11). He named no day; the
   plan proposes to decide it when this milestone closes. The other answers are the recommended
   ones; section 7 has them.

### 1.1 Goals

- **G1. Spark's answer, on every file.** *Done when* Spark's Parquet suites pass with the new reader
  switched on for the whole run, over both of Spark's scan paths, v1 and v2, and every test that
  Comet or Gluten excludes from them passes or has a reason here.
- **G2. No copy between file and kernel** for every type Varka has, strings included, in whichever
  form of 2.5 the column comes. *Done when* strict mode reads the six queries of milestone 10 and a
  table of every such type.
- **G3. Beat Spark everywhere.** *Done when* every entry of `DataSourceReadBenchmark` and
  `FilterPushdownBenchmark` that reads flat columns, and every query of row A, is faster than with
  Spark's reader on the EPYC 7763, by more than the noise of two runs. Flat columns that still go
  over the bridge (2.2) count as losses. Nested columns stay Spark's and may not get slower. Spark's
  own late reading (2.4), off by default, is switched on where a query can use it.
- **G4. Compared in public.** *Done when* the same files and queries are timed on one machine
  against Trino, DuckDB, DataFusion and Polars, losses included. No result against them is promised.
- **G5. A writer whose files every reader takes.** *Done when* Spark, parquet-java, Arrow, DuckDB
  and Trino read them back equal, their metadata is what Spark writes, and every
  Parquet entry of `BuiltInDataSourceWriteBenchmark` but the bucketed one (1.2) is faster than with
  Spark's writer.
- **G6. A Spark to download.** *Done when* a fresh machine runs the archive and the image, Varka
  runs in them (a check fails the build if it does not), and Spark's bundled examples pass there.
- **G7. The post.** *Done when* it is published with the numbers of G3 and G4 on real files and the
  time split of row A.

### 1.2 What is out

- New encodings, new page layouts, or anything that another reader could refuse. "A writer tuned to
  its reader" chooses among what the standard has.
- Vectorized reading of `ARRAY`, `STRUCT`, `MAP` and `VARIANT`. Spark's reader takes those columns
  (2.2).
- Table formats, object-store clients and a cache of files. Spark's stay.
- `INSERT` into bucketed tables.

## 2. Design

### 2.1 Where the time goes

This decides the order of work, so it comes first.

| step, on the EPYC 7763 | cost, ns per row and column | source |
| :--- | :--- | :--- |
| Spark's scan and sum of one `INT`, `DOUBLE`, `BIGINT` column | 9.0, 20.2, 21.1 | `DataSourceReadBenchmark-jdk25-results.txt`, v1 pages |
| Snappy, plain `DOUBLE` prices | 12.525 | `codec.txt` |
| Snappy, plain sorted `BIGINT` | 14.0 | the same |
| Snappy, 13-bit codes, skewed; evenly spread | 2.6; 0.08 | the same |
| unpack 13-bit codes, look the values up, filter, sum two columns | 1.26 | `hard.txt`, no nulls |
| the same on codes, without the lookup | 0.64 | the same |
| the same in one generated loop | 0.72 | the same |

The data of the benchmark and of the spike differ, so the table shows sizes and not shares.
Row A measures the shares. What it says already:

- **Decompression is a large term**, where a column compresses at all. The last three rows, three
  forms of the same decoding, differ by less than 1 ns. Prices cost 6 to 13 ns with Snappy on all
  five CPUs.
- So the order is: **do not read or decompress what the query does not need; then compute on codes;
  then fuse the loops.**

### 2.2 The reader's place in Spark, and its fallback

The choice is a branch inside `ParquetFileFormat`, read once when the scan is planned. A second
format class would lose features without a word, since Spark tests the class of the format in nine
places (`DataSourceScanExec.scala:909`, `HiveMetastoreCatalog.scala:206` and others). For the same
reason `parrow` is a second name for the same class with an option that means "strict", which stays
with the relation. Spark's v2 path builds its reader elsewhere
(`ParquetPartitionReaderFactory.scala:363`) and gets the same branch.

A scan that declares Arrow vectors is held to them: the class is cast in generated code
(`Columnar.scala:167-172`), planned before any footer is read. A scan that declares nothing may mix,
but then Varka cannot plan on Arrow. So one scan does not hand over Arrow vectors for one file and
Spark's for the next. Hence two
levels:

| when | what decides | what happens |
| :--- | :--- | :--- |
| planning | the schema and the options: a nested column, a type Varka lacks | the whole scan is Spark's, and `EXPLAIN` says why |
| opening a file, a row group or a column chunk | the footer: dates or timestamps of the old calendar (2.10), `INT96`, encryption, an encoding or a codec we do not decode | **the bridge**: Spark's own reader decodes that file, and the batch is copied to Arrow |

The bridge makes the answer right from the first day, on every file Spark can read, and it needs no
second copy of Spark's 2,088 lines of type conversion. It costs a copy, so it is counted in a metric
and strict mode refuses it. Work then shrinks its share: first `INT96` and the old calendar, which
are common in old tables.

Two conditions on the Varka side: `arrowFriendly` must accept constant and reused Arrow vectors
(`VarkaColumnarRule.scala:446-450`), and buffers must live until the next batch is asked for.

### 2.3 From pages to batches

- **Pages.** Parquet-java stays for footers, indexes, decryption and I/O planning. Our code starts
  at the page's bytes.
- **Memory.** Direct buffers, reused, allocated through Spark's memory manager so that a scan can be
  refused memory instead of killing the executor. Arrow's allocators are outside it today.
- **Nulls.** For a flat column a definition level is one bit, as in Arrow's validity bitmap, stored
  in Parquet's mix of packed and repeated runs. Packed runs are copied by words with a shift, and
  repeated runs are filled. A footer's `null_count` is a hint and never a
  proof: Trino, StarRocks, QuestDB and ClickHouse trust it.
- **Values with nulls.** A vector of codes is spread by `expand` under the null mask. In the spike
  `IntVector.expand` takes the loop of 2.6 from 0.21 to 0.24 ns a row on the EPYC 9V45 at 512 bits
  and from 0.72 to 1.03 on the EPYC 7763. `Long.expand`, which the JIT compiled as plain Java, is
  slower on every CPU.
- **Bit unpacking.** One kernel with the width as data (a byte shuffle, a shift and a mask), not one
  per width: one JVM ran the widths 1 to 20 through it in turn, and 13 bits took 0.189 ns a row,
  against 0.188 in a JVM that saw that width alone (`levels-mix.txt`, a laptop; row C repeats it).

- **The cost around the kernels** is measured before the first decoder is wired in (`m10/SCOPE.md`
  item 14). Over the Arrow cache about 95% of a columnar query's time went to work around the
  kernel: a decode and a copy per batch, new output vectors per batch, and batches of 10,000 rows.
  So row C first times an empty kernel over the reader at 4,096, 16,384 and 65,536 rows a batch,
  keeps and reuses its vectors, and takes the batch size from that.

### 2.4 Doing less: selection

Four levels, each cheaper than the next one down: files, row groups, pages, values.

1. **Prune** by partition, statistics, Bloom filter, dictionary and page index, as Spark does.
   Statistics are distrusted in one place in the code: writers known to be wrong, a missing null
   count, NaN, `-0.0` and truncated strings.
2. **Filter first.** The filter's columns are read and the filter runs in the scan as a Varka
   kernel. Its result is a bitmap of rows.
3. **Read the other columns under the bitmap.** A page without a selected row is not decompressed.
   Within a page, a decoder skips runs, or decodes all and compacts, by measured thresholds. The
   published ones (a mean run of 32 rows in arrow-rs, 5% in Trino, 20% in StarRocks) are of other
   engines.
4. **Spark's filter stays above the scan** until the scan's filter is shown to be exact.

**What Spark does today** (the owner asked, 27 December 2026). It pushes comparisons, `IN`, null
tests and three text tests of a bare column against constants (`DataSourceStrategy.scala`,
`translateLeafNodeFilter`), and Parquet skips row groups and pages by them. It also has level 3,
late reading, but for one kind of filter only, the Bloom filter that it makes for a join, in the v1
source and off by default (`spark.sql.parquet.storageFilterPushdown.enabled`,
`ParquetStorageFilter.scala:221-226`). Row E takes any filter that Varka compiles.

**The order inside row E**, by what each part can gain and how many queries it reaches:

1. *Any filter first*, levels 2 and 3 above.
2. *A join's Bloom filter in the scan* (items 25 and 27). It is a plain condition over the scan, so
   no join of ours is needed. Spark makes one only for a join that shuffles or has a shuffle below
   it, with a small and filtered side and at least 10 GB to scan on the other
   (`InjectRuntimeFilter.scala`; both sizes are options). So it matters for large tables, and row
   A's files need the option lowered to show it. The kernel must give Spark's bits. The default is
   version 3 (`BloomFilterImplV3`): `xxhash64` of the key, two Murmur3 hashes, then a mix and a high
   multiply for each probe. `VarkaHashLowering` has the first two steps for keys of fixed width; the
   probes are new. In Spark's own benchmark the scan of eight `BIGINT` columns was up to 2.2 times
   as fast where the matches sit together, and between 0.8 and 1.2 times where they are scattered
   (`StorageFilterPushdownBenchmark-jdk25-results.txt`). So ours must switch itself off where it
   drops too little, which Spark's does not do.
3. *The range solver*, below. It gains most where a whole block goes, but in a rough search only 11
   of the 125 TPC-DS and TPC-H query files filter on an expression, and few of those could skip a
   block. Calendar filters over a timestamp are its case.

Two rules come from Spark. A filter that can raise an error is not moved before another one and not
run on a dictionary entry without a check that a row uses it. And a bad type raises only when a row
is decoded, so a file whose rows are all pruned reads without an error.

**Skipping by whole expressions** (the owner's word, 27 December 2026; `m10/SCOPE.md` item 166 has
the design and a prototype). Spark tests a bare column against literals. Varka can take the least
and greatest value of each column in a file, a row group or a page, carry them up the expression,
and find that `price * qty > 100` is false for all of its rows. This is reasoning about ranges and
not a fast loop, so it is no kernel.

**The solver works both ways** (the owner's word of the same day).

| direction | when | example |
| :--- | :--- | :--- |
| down: from the filter to each column | once, at planning | `price * 2 < 10` gives a decimal `price` below 5 |
| up: from the columns' ranges to the filter | for each block | `price` 1 to 5 and `qty` 1 to 10 give 1 to 50, so `> 100` is false |
| both, until nothing narrows | for each block | `qty` at most 10 in this block, so `price * qty > 100` needs `price > 10` |

- **Down** gives plain ranges of single columns, which are what Spark's own pushdown, partition
  pruning and page index take. So these gains come even where our reader does not run. The original
  filter stays, so an inferred range may be too wide and never too narrow.
- **Both** is the pass that `m10/SCOPE.md` item 21 found in DataFusion (`cp_solver.rs`): what is
  known of the whole narrows its parts, and an empty range proves that no row passes. A range for
  `price` in one block then picks pages of `price` alone.
- **Without an inverse.** For a function proved to rise with its input, as `year` does, the ends of
  the range are found by halving the column's domain (item 20). A cast is passed only where it is
  proved to keep order (item 172); Spark lost rows where it did not (SPARK-63330).
- **A bare `year(d)` against a literal** comes as a range from Spark itself once SPARK-62680 is
  synced, for a date and mostly for a timestamp too. So the solver gains less from calendar filters
  than the order above assumed, and part 857e counts them again before it builds (`VARKA-857.md`
  8.5). The forms that Spark leaves are an open decision, taken with this one: 2.12.
- **On "maybe"** the widest range is halved a few times, as in item 166's prototype, where a
  decision took 15 to 233 ns a file on a laptop.
- **Which solver runs where.** Ours, small and in Java, runs in the query. Z3 and cvc5 run before a
  release only and prove its rules, in both directions. Z3 needed 263 ms to 1.2 s to infer one range
  from a condition (item 166), and a query should not depend on it.
- **What is left helps the kernel.** The narrowed ranges hold for the rows that pass, so a checked
  operation above the filter may run unchecked, where the solver computed the range itself.
- **What it stands on.** `VarkaRangeAnalysis` and its proofs. Today it takes no statistics, a date's
  `year` has one range whatever the date, and decimals, floating point and `TIMESTAMP` to `DATE`
  have no rule. Item 166 makes the first version, over the Arrow cache, for integers and dates. If
  it is not built by then, row E builds it.
- **What Parquet adds.** Its statistics as the source of ranges, under the distrust of level 1; the
  page index, whose pages differ from column to column, so their row ranges are intersected; and a
  rule each for the types of the six queries, decimals first.
- **What it must keep.** The answer is "no row" or "maybe". A block is not skipped if the filter
  could raise an error on a row in it. A missing, truncated or distrusted statistic is no range, nor
  is one of values to be rebased (2.10). Every rule is proved before it is used.

The effect depends on the data: with rows selected at random, a page of 20,000 rows is skipped only
if nearly nothing passes. Sorted and clustered columns are where this pays.

### 2.5 Computing on codes

A dictionary column holds small codes and a list of its distinct values. Most columns are like that:
in the study of Zeng and others, over 80% of integer columns and 60% of string columns have fewer
distinct values than 1% of their rows.

- **A predicate runs once per distinct value** and becomes a set of codes: a compare for one code or
  a range, a lookup otherwise. Velox, DuckDB and StarRocks do it. Braams measured 4 to 8 times for
  point queries on strings and 1 to 2 times on integers.
- **The answers are kept while the dictionary stays the same** (items 18 and 19), so the next batch
  of a chunk costs no evaluation.
- **A repeated value is one test for the whole run.** In the spike this takes a run of about 20 rows
  from 0.70 to 0.27 ns a row on the EPYC 7763, before any fusing.
- **A group key stays a code** until the end of a row group; milestone 10's grouping then indexes an
  array instead of hashing.
- **Strings are built only for rows that pass.**

A column that leaves its dictionary inside a chunk, which the writer of parquet-java does when it
grows too large, goes on as plain values from that page.

**One column, several forms.** The owner's point of 27 December 2026: the scan returns Arrow
batches, but a column in them may keep the form it has in the file, a dictionary for one.

| form | in Arrow | what a kernel gains |
| :--- | :--- | :--- |
| plain values | yes | the form every kernel takes |
| codes and a dictionary | yes, codes of 8, 16 or 32 bits | one evaluation a distinct value |
| codes still packed in `w` bits | no, Varka's own | no unpacking in memory (2.6) |
| runs: a value and where it ends | yes, run-end encoded | one evaluation a run |
| one value for the batch | as one run | one evaluation a batch |

- **A form is agreed, never a surprise.** `ArrowColumnVector` knows no dictionary: over an `INT`
  column of codes it would return the codes as the values, a wrong answer without an error. A Varka
  node above the scan says for each column which forms it takes, and the scan returns no other. For
  such a column the scan declares one vector class of Varka's that can hold any of the forms, since
  the class is fixed before a file is opened (2.2) and the form changes with the row group. Any
  other reader of the batch, Spark's operators included, gets plain values in `ArrowColumnVector`.
- **Two decisions, at two times.** When the query is planned, the compiler knows what each form
  would cost its kernels and not what the files hold. When a row group is opened, the scan knows
  what it holds. So the plan carries, for each column, the forms accepted and their costs, and the
  scan takes the cheapest one it can give for that row group. Decoding to plain values is always
  possible, so nothing fails for want of a form. A kernel is compiled for a form when a row group
  first brings it, and the number of kernels for one query has a cap.
- **Milestone 11 plans one form more than the scan gives**: a base plus small offsets (its part
  850h). No page holds a column like that. A delta block holds the differences of neighbours, and
  only their running sum would be offsets from the block's first value. So no row here gives this
  form. Row C may propose it when its delta decoder is measured.
- **With the e-graph** (part 6 of milestone 11) the forms are members of one class: a column equals
  `decode(codes, dictionary)`. A rule moves an expression under the decoding, so that
  `f(decode(c, d))` becomes `decode(c, f(d))`, and a filter becomes a set of codes. Extraction then
  chooses by cost where to decode, if at all, and may keep codes through a filter and a projection
  up to a group key. Without part 6 a fixed rule chooses: codes for predicates and group keys, plain
  values for the rest. So row F does not wait for it.
- **What such a rule must keep.** A dictionary may hold values that no live row has, above all after
  a filter. An expression that can raise an error, a division under ANSI for one, must raise it only
  if a live row has that value: the error is kept by its code and raised when a row reads it. `NULL`
  is not in the dictionary, so the rule needs `f(NULL)` beside it. A sum of `DOUBLE` over a run
  still adds row by row (milestone 10, 2.3).
- **A cast from text gains the same way** (1 January 2027): a cast could parse each distinct text of
  a dictionary once. The owner decided on 2 January 2027 that a row of its own does it, after row
  858 and outside milestone 14 (`m14/PLAN.md` 8.3). Milestone 14's columns of text are written over
  row 856's `Offsets` (3.6 there).

### 2.6 One generated loop, behind a gate

The boldest form: Varka generates, for this query and this file's layout, one loop from the packed
bytes to the sum, with no batch between. None of the thirteen systems read for this plan does it.

What the spike says, against **the best form that does not fuse** and not the slowest. Above 1 the
loop is faster (`hard.txt`, 13-bit codes, 65,536 rows):

| CPU, vector | no nulls | 10% nulls | 50% nulls | runs of 4 | runs of 20 | runs of 500 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| EPYC 9V45, 512 bits | 1.23 | 1.28 | 1.10 | 1.25 | 1.54 | 0.96 |
| Xeon 6975P-C, 512 bits | 1.07 | 1.29 | 1.07 | 1.12 | 1.57 | 1.05 |
| EPYC 9V74, 512 bits | 1.09 | 1.20 | 1.03 | 1.13 | 1.49 | 1.20 |
| EPYC 9V45, 256 bits | 1.24 | 1.27 | 1.12 | 1.11 | 2.05 | 1.10 |
| Xeon 6975P-C, 256 bits | 0.99 | 1.07 | 0.94 | 0.86 | 1.80 | 1.21 |
| EPYC 9V74, 256 bits | 1.04 | 1.14 | 0.98 | 0.86 | 1.92 | 1.16 |
| EPYC 7763, 256 bits | 0.89 | 0.91 | 0.80 | 0.93 | 1.48 | 1.01 |
| Neoverse N2, 128 bits | 0.93 | 0.70 | 0.54 | 0.76 | 1.17 | 1.07 |

So at 512 bits it wins in all cells but one, often by little. At 256 bits the answer depends on the
CPU: the 9V45 gains everywhere, and the 7763, where our numbers are published, loses in four cells
of six. Braams found "little impact" for filters on still-packed codes. This row is therefore a
trial with a rule: at 512 bits it goes on **only if it takes at least 10% off a whole query on real
compressed files, against the finished design of 2.5**, in each of five starts. Elsewhere the design
of 2.5 stays, unless the same rule is met there. The trial reads the pages itself
and needs no packed form. The scan gives codes as 32-bit ints (row F); handing on packed ones (2.5)
is work of row J after a "yes", so a "no" wastes nothing.

### 2.7 Decompression

- **Skip it** (2.4), which is the largest gain.
- **Native libraries write into our memory.** Those that Spark ships for Snappy, LZ4 and Zstd take
  direct buffers, and a `MemorySegment` outside the heap gives one over the same bytes. Spark's
  reader decompresses into heap arrays by default. Gzip pages, which many real files have, go
  through `java.util.zip.Inflater`, which takes direct buffers too and is part of Java.
- **Where the loops fuse** depends on what the page is:

  | page | fused |
  | :--- | :--- |
  | Parquet's own encodings, not compressed | in registers, the loop of 2.6 |
  | stored by Snappy as one literal, since it did not shrink | in registers, read where it lies |
  | compressed | in the cache: decompress a block, run the kernel, take the next |

  Compressed data cannot stay in registers. Its pieces repeat bytes written earlier, often 64 KB
  back, so the output has to be in memory; and pieces of a few bytes do not line up with values.
- **A decompressor of our own**, the owner's idea, is trial I. `aircompressor`, plain Java that
  Spark already ships, lost to the native libraries in 56 of 60 cells (`codecs-java-native.txt`),
  and no decompressor on the Vector API was found. So one was tried: a table in place of branches,
  copies of a fixed size, byte shuffles for near repeats. On three CPUs and four columns our Snappy
  beat the native one in 3 of 12 cells, all of them codes or sorted numbers, and our LZ4 in none
  (`own-decoders.txt`). LZ4 stayed behind even without Java's bounds checks, so it is native here.
  **Pass mark for Snappy:** with those checks, and refusing every damaged page, it beats the native
  library on row A's files in total, on the EPYC 7763 and on one CPU with 512-bit vectors. Otherwise
  the native library stays.
- **Reusing answers, not bytes**, is what only a decompressor of our own can do. A piece that says
  "copy these earlier values" also says that a filter's answers for them are known, so the answers
  are copied. It needs pieces that start and end on whole values. **So trial I first counts, on row
  A's files, the share of values that such pieces cover.** On generated pages it was 0% for prices
  and 20% for sorted numbers. If it is small there too, this idea stops.
- **Giving the decompressors away** is decided at the end of the milestone (the owner, 28 December
  2026). The first choice is to offer them to `aircompressor`, since our Zstd decoder is partly
  derived from its code; a library of our own is the other. Before that they are timed on GitHub's
  runners against its newest version, without `Unsafe` too, and all three are run on damaged pages.
- **The codec may matter more than who decodes it.** LZ4 took 1.6 to 2.8 ns a row on prices,
  where Snappy took 6 to 13, at nearly the same size. Row A times all three, and row
  P's post says what it finds.

### 2.8 The writer

- **What it must write is what Spark writes**: the keys for version, schema, calendar and time zone,
  field ids, the timestamp type, the codec and every option under `parquet.*`. An option that it
  does not know sends the write to Spark's writer.
- **Its name in the file** (`created_by`) has a form that parquet-java can parse, or other readers
  ignore the statistics of text columns (item 89, point 4, whose list the row goes through).
- **Encoding is chosen after looking at the row group**, as DuckDB does, and not given up in the
  middle of a chunk as parquet-java does. Our own reader then never meets a mixed chunk.
- **Indexes always**: the column and offset index, so that any reader can skip pages.
- **Checked by reading back**, as Trino does: every file in tests, and a share of files if a user
  asks. Spark's reader does the check too, since ours could repeat the writer's error.
- **First step: a table without partitions.** Spark's default insert is row by row
  (`WriteFiles.scala:80`), and with partitions it sorts rows. Partitioned writes are a row of their
  own.

### 2.9 The distribution

`dev/make-distribution.sh` ships no engine jar: it is in test scope (`sql/core/pom.xml:301-306`), so
a Spark built today would decline every batch and only log it (`sql/varka/ISSUES.md:615`). Row L
mends that first. The larger question is the base. Our tree is Spark's development version on Java
25; the next release branch, 4.4, targets Java 17 and lacks 871 of master's commits. The owner
decides this later (section 7).

Before that decision, row L makes an inventory of a third way, a plugin for a stock Spark (item 53):
which of the places Varka touches in the fork a jar could reach, and what the rest would cost. It
may change the decision. The archive carries a table for users, generated from the coverage data:
what runs in Varka, for which types and encodings, and why the rest falls back (item 54).

### 2.10 Dates and timestamps of the old calendar

Spark 2.4 and earlier stored dates and timestamps in the old hybrid calendar, Julian before 15
October 1582. Later versions do so in `LEGACY` mode. Such a value is moved to today's calendar when
it is read, which Spark calls rebasing. It is not only a step of decoding: it changes what may be
skipped.

- **Which files.** The footer decides, by Spark's own code (`DataSourceUtils.datetimeRebaseSpec` and
  `int96RebaseSpec`): files of Spark before 3.0 (before 3.1 for `INT96`), and files that carry the
  legacy key. A file without Spark's version follows the read options, `CORRECTED` by default. The
  time zone comes from the footer, or from the JVM if it is not there. One query can meet both kinds
  of file, so the choice is made per file and never at planning.
- **Which types.** `DATE` and `TIMESTAMP`, in every stored unit and in `INT96`, whose mode is a
  separate one; `TIMESTAMP_LTZ(7..9)` too, where it is read from microseconds or `INT96`. `INT96`
  may also need a shift by the session's zone, whatever its age
  (`spark.sql.parquet.int96TimestampConversion`, for files not written by parquet-mr), so no such
  file is read as an ordinary one. `TIMESTAMP_NTZ` is not rebased, unless it is read from a `DATE`
  column.
- **Most old files need no work.** From 15 October 1582 for dates, and from 1900 for timestamps in
  all time zones, the two calendars agree. So a page or row group whose least stored value is at or
  after that point is read as an ordinary one. Without a statistic that can be trusted, the loop
  tests each batch: one compare and no change. Only batches with older values are rebased, from the
  tables of `RebaseDateTime`, by a kernel or by Spark's functions.
- **What may be skipped.** The filter's constant stays in today's calendar, so the constant that
  Spark pushes cannot be used, and the block's bounds are moved instead. *Dates* from year 1 never
  go backwards when they are rebased, though two stored days can become one: 29 February of the year
  1000, a day that only the old calendar has, becomes 1 March. So the rebased least and greatest
  values bound the block, and it is skipped by them; a block with an earlier date is "maybe".
  *Timestamps* do go backwards: the hours of that 29 February land among those of 1 March. So a
  block of timestamps is skipped by its statistics only if its least stored value is at or after the
  switch, and is "maybe" otherwise. `INT96` has no usable statistics. The rule covers everything
  that compares stored values: row-group statistics, the page index, Parquet's dictionary and its
  Bloom filters, where a value to be rebased is "maybe" unless the dictionary was rebased first. `IS
  NULL`, blocks of nulls and columns of other types are skipped as in any file.
- **Spark loses rows here**, since it moves the constant (`ParquetFilters`, `dateToDays` and
  `timestampToMicros`). Two cases failed in a test on Spark 4.3.0, for dates and for timestamps: a
  stored 29 February 1000 with `=`, `>=` or `IN` on 1 March, and a stored 15 October 1582 with `>`
  or `<>` on one of the ten days before it that the old calendar lacks
  (`sql/varka/spikes/parquet-scan/results/rebase-pushdown.txt`). Row E's tests keep both, and the
  right answer is the one without pushdown.
- **Every other step sees rebased values.** A dictionary is rebased once, before a predicate runs on
  it. Two of its codes can then stand for one value, so a filter takes a set of codes and a group
  key merges them. A join's Bloom filter hashes the rebased value. The packed form of 2.5 stays
  usable, since only the dictionary changes.
- **`EXCEPTION` mode** raises Spark's error for a value before the switch, in a row that the query
  reads. Blocks are skipped there as Spark skips them, so no query fails that passes today.
- **The writer** writes `CORRECTED`, the default. In `EXCEPTION` mode it tests each batch's least
  value. A write in `LEGACY` mode, for dates or for `INT96`, goes to Spark's writer.
- **Until row G** a file that needs rebasing crosses the bridge if the query reads a date or
  timestamp from it. Other queries on it do not, since numbers and text are the same in both
  calendars.

### 2.11 Where the code lives, now and later

The owner's answer to question 3 (1 January 2027): "initially in Varka but later in a separate
repo".

- **Now: here, in parts that can be lifted out.** Three layers, and each knows only the one below
  it. The *decoders and encoders* (855, 856, 865) read and write addresses and arrays and know
  neither Spark nor Arrow nor parquet-java. The *reader and writer of row groups* knows parquet-java
  and Arrow, and, as planned, a few of Spark's classes too: the reader extends
  `SpecificParquetRecordReaderBase`, its memory is counted by Spark's manager (`VarkaScanMemory`),
  and the writer is an `OutputWriter` over rows of Spark. The *branch in Spark* (854) knows Spark
  and is small. A test holds the first layer to its allowed imports (`VARKA-855.md` 2, point 1).
- **Later: a repository of its own**, like `vfdlibm` and `vechrono`, whose releases Varka then uses.
  The first layer can go as it is. The second can go once its uses of Spark's classes are behind
  interfaces that Varka fills; 868c counts them, so that the owner sees what the second layer costs
  before he chooses what goes. The third stays.
- **When it is decided: at the close of this milestone.** *This is the plan's proposal; the owner
  said "later" and named no day.* It goes together with the decision about the decompressors, since
  both are about giving code away and share the licence work. 868c prepares it (`VARKA-868.md` 3.4).
  Not earlier: until row P has its verdict the layers still change together, and each change would
  need a release. The name, the day and what else goes along are the owner's.

### 2.12 Open decision: the forms of `year` and `trunc` that Spark leaves

*Moved here from milestone 11 by the owner's word of 1 January 2027: whether Varka builds these is
decided in this milestone, together with the skipping of blocks (2.4, row E). Question 15 asks it.
No row has the work, and no size in section 3 counts it.*

`year(d) = 2021` splits each day into year, month and day, about 30 operations, and then compares.
`d >= DATE'2021-01-01' AND d < DATE'2022-01-01'` says the same with two compares. DuckDB,
DataFusion, Trino, ClickHouse and, since 1 January 2027, Spark rewrite it so. What follows is the
design for the forms that Spark leaves. In Varka it would be a choice of the **compiler** and not a
rule of milestone 11's graph: it needs new literals, which the graph cannot make, and it changes
which batches decline, which a rule may not (`m11/PLAN.md` 3.3).

**What Spark does** (SPARK-62680, apache/spark#61204, 4b58c05715c of 1 January 2027; not in this
tree, it comes with the next sync). Its optimizer rule `UnwrapYearInBinaryComparison` **replaces**
the comparison in the plan; it does not only add a filter for the data source. It runs in the
operator optimization batches, just before `UnwrapCastInBinaryComparison`, on every expression of
every operator: filters, outputs, `CASE WHEN`, join conditions, the `FILTER` of an aggregate. It has
no option of its own.

| | Spark's rule |
| :--- | :--- |
| comparisons | `=`, `<`, `<=`, `>`, `>=` with an INT literal on either side. `<>` is `NOT` of `=`, and an `IN` of one value becomes `=`, so both are covered |
| DATE | yes: a column or a field of a struct; for the four inequalities also a computed day |
| `TIMESTAMP_NTZ` | yes: the cast to a date goes too, and the bounds are timestamps |
| `TIMESTAMP` | yes, unless the zone changes its offset within two days of 1 January of that year or the next |
| nulls | NULL where `d` is NULL, as before; a NULL literal is not matched, and other rules fold it |
| years | 1 to 9998. 9999 is left out because its upper bound, 1 January 10000, is written wrongly to JDBC sources |
| left as it is | `IN` of two values or more (SPARK-62689), `<=>`, `=` over a computed day, which would be computed twice, timestamps of 7 to 9 digits under `=`, and `trunc`, `date_trunc`, `quarter`, `month` |

**What the sync gives Varka without a line of its own.** A filter over an Arrow-cached table, an
output and a `CASE WHEN` with `year(d) = 2021` reach the compiler as two compares, and the cache can
skip whole batches by their bounds of `d`. That is from reading the code: nothing was run. What the
sync has to look at is in `sql/varka/UPSTREAM.md`, entry 13.

**What is left for Varka**: `IN` of two or three years, until SPARK-62689; `<=>`; year 9999; `=`
over a computed day, where a kernel computes the day once and so has no reason to refuse; and all of
`trunc`. No entry of K3 has any of them. `quarter(d) = 2` and `month(d) = 3` are true in many
separate ranges, one each year, so they have no form here. With the year beside them they would be
one range, `year(d) = 2021 AND quarter(d) = 2`; that is not designed.

**The forms.** `S(y)` is the first day of year `y`. `part` is WEEK, MONTH, QUARTER or YEAR. `NOT`
and `<>` need no line of their own, and `y op year(d)` is read from the other side first:

| | `year(d) op y` | `trunc(d, part) op c`, `c` the start of a part, `n` the next | the same, `c` no start; `n` the start after it |
| :--- | :--- | :--- | :--- |
| `=` | `d >= S(y) AND d < S(y+1)` | `d >= c AND d < n` | `d >= n AND d < c`, which is empty |
| `<` | `d < S(y)` | `d < c` | `d < n` |
| `<=` | `d < S(y+1)` | `d < n` | `d < n` |
| `>` | `d >= S(y+1)` | `d >= n` | `d >= n` |
| `>=` | `d >= S(y)` | `d >= c` | `d >= n` |
| `<=>` | that of `=`, AND `d IS NOT NULL` | the same | the same |
| `IN`, one to three literals, none of them NULL | an OR of the lines of `=` | the same | the same |

- **Taken only if every literal qualifies**: a year of 1 to 9999, or a date `c` in those years. Any
  other form stays as today: a NULL or a column in the `IN` list, for which the compiler declines
  today and must go on so (`year(d) IN (2021, NULL)` is NULL and not false for a day of 2020); a
  longer list; a format of `trunc` that is no literal or for which Spark gives NULL.
- The bounds are slots like any literal (`VarkaNodeCompiler.intSlot`). Equal values share a slot, so
  the empty range is written with `n` and `c`, two values as in the column beside it, and not as
  `d >= c AND d < c`. So all years share one kernel, and so do a `c` that starts its part and one
  that does not. In an `IN` two years in a row share a bound and make another shape than two years
  apart. The OR is built of compares and not of the node `InRanges`, which keeps its bounds in the
  shape.
- Over `TIMESTAMP_NTZ` the bounds are the same days in microseconds, in long slots.

**Why it is right.**

- *Nulls.* Each compare is null where `d` is, so the whole is, under a `NOT` and in a column too.
  The impossible `=` is an empty range and not FALSE, for that reason; DuckDB had it wrong
  (16d5390a6e). `<=>` is never null, hence its second half.
- *Errors under ANSI, `trunc`.* Spark raises where the start of the part would leave the int range,
  so for a day in the first part of it (`DateTimeUtils.checkTruncDate`). No compare would show that.
  So over a DATE the operand of the `trunc` form, **a column or a computed day, stands under a
  `GuardedRange` in mode `FAIL` of 0001-01-01 to 9999-12-31**, `CONTRACT_MIN_DAYS` to
  `CONTRACT_MAX_DAYS`, where no start can leave the range. Any other day sends the batch to the row
  engine, which answers or raises as Spark does. Over a column this is the guard that a calendar
  function puts there today. A computed day is compiled as an ordinary one and not under a calendar
  function, so a shift by a column is a checked sum (`VarkaChronoCompiler.shiftedDay`), and the
  guard stands on its result. The case to test is `trunc(date_add(d, k), 'MONTH') = c` with `d` =
  1920-01-01, `k` = -2147465381: the sum fits, four days above the least int, and Spark raises for
  its month. An NTZ needs no guard: its days are within 107 million of 1970, and no start leaves the
  range.
- *Errors under ANSI, `year`.* It never raises, so its form has no guard. What the day itself can
  raise stays: `date_add(d, k)` is the checked sum here too.
- *Far days.* The form of `year` holds for every int, so a day outside years 1 to 9999 is answered
  and no longer declines its batch. That is the change of declines named above.
- *Both ends.* The largest bound is the first day after the last part that `c` or `y` can name, 1
  January 10000, or Monday 3 January 10000 for a week. Both fit.
- *Time zones.* A DATE and an NTZ have none. **Not for `TIMESTAMP`**, which Spark's rule covers:
  clocks go back across midnight (America/St_Johns, 7 November 2010, 00:01) and a day can be missing
  (Pacific/Apia, 30 December 2011), so the order of instants is not that of local dates. Spark lost
  rows so and repaired its cast with conditions on the zone (SPARK-63330).
- *Nanoseconds.* **Not for timestamps of 7 to 9 digits**: they are two words, and a bound is a
  compare of both. Right in principle, and no expression of `coverage.json` asks for it.
- *Left out.* `month`, `quarter`, `dayofyear` and `weekofyear` start again each year, so they do not
  rise. `extract(YEAROFWEEK)` does, with the Monday of its first ISO week as the bound, and no
  expression of `coverage.json` compares it. `date_trunc` gives a timestamp of a zone: see above.

**How it is proved.**

1. The argument is: `F` never falls, and at the two bounds and the days before them it has the
   values named. Then the lines of the table hold for every `d`. Generated as `date_preimage.smt2`;
   tried by hand with the checks of `m11/VARKA-838.md` 5: `unsat` under both solvers, and `sat` if
   `F` may fall.
2. That `F` never falls, and its values at the bounds, are shown by running Spark's own functions:
   - `truncDate`, whose form is guarded to years 1 to 9999: every one of these days, at each of the
     four levels, in `VarkaDatePreimageSuite`;
   - `getYear`, whose form is used on any day: the same days in the suite, and **every int once**,
     in the first section of the benchmark below, whose results file is committed. If one day fails,
     the form of `year` gets the guard of `trunc`, and far days decline as today.

   A run by hand of the `trunc` columns in Python, 342,670 compares with random literals and the
   days around each bound, found no difference. For an NTZ the cast to a date rounds down, so it
   never falls either.
3. **`VarkaDatePreimageSuite`** (catalyst, Java) runs each line of the table with the option on and
   off against `VarkaReference`: `d` null, each bound and one day beside it (one microsecond for an
   NTZ), years 1 and 9999, and a far day, with the condition as an output and under `NOT`. It
   asserts that the kernel of `year(d) IN (2021, 2023)` has no split, and that each form that is not
   taken has today's key: a list with a NULL, with a column, with four years, with year 0. The case
   of the hidden error must decline. *Planted*: FALSE in place of the empty range; `<=` for `<` at
   the upper bound; the guard of a computed day left out.
4. **`VarkaDifferentialSuite`** (`sql/core`) compares with Spark itself, as a filter and as a
   column, in both ANSI modes, `year(d) IN (2021, NULL)` and the hidden error among them.

**Measured by hand first.** Both sides can be written in SQL today, so the first step has no
compiler code: `year(d) IN (2021, 2023)` against its two ranges, and `trunc(d, 'MONTH') = c` against
its range, in the benchmark below, twice at 512 bits. A form whose range is not at most 0.90 of the
time in both runs is dropped there. The range by hand has no guard, so for `trunc` it is a best
case.

**What it must gain.** `VarkaDatePreimageBenchmark` (`org.apache.spark.sql`, extends
`VarkaBenchmarkBase`) times an option, `datePreimage`, off against on, twice at each width, on the
machines and with the commands of `m11/VARKA-840.md` 6:

| pair | what | decides |
| :--- | :--- | :--- |
| 1 | `year(d) IN (2021, 2023)` | whether the form of `year` stays |
| 2 | `year(d)` and `year(d) IN (2021, 2023)`; `trunc(d, 'MONTH') = c OR month(d) = 3` | where it is taken |
| 3 | `trunc(d, 'MONTH') = c` | whether the form of `trunc` stays |

**The rule.** A pair *gains* if on/off is at most 0.90 at 512 bits in both runs. It *loses* if at
one width it is over 1.03 in both runs. These numbers are fixed here and wait for no other row; 3%
is the least that `m11/PLAN.md` 4 allows for noise.

- The form of `year` stays if pair 1 gains and loses nowhere. That of `trunc` stays if pair 3 does
  the same. Each is decided by its own pair.
- Pair 2 takes neither away. It has no form without a split, since another field of the same day is
  read. If one of its two kernels loses, the forms are not taken in a kernel that reads a field of
  the same day elsewhere, 40 lines more.

*Prediction*: pair 1 takes 15% to 35% of its time at 512 bits, pair 3 20% to 40%; pair 2 stays
within 3%.

**What it costs**: one pull request of about 730 counted lines, no fewer than before Spark's rule,
since an `IN` is made of the lines of `=`: the bounds, a class
`VarkaDatePreimage`, 120; the three places of `VarkaConditionCompiler` (`compare`, `nullSafeEqual`,
`inArm`) 100; the option by `ADDING_AN_OPTION.md` 50; the two suites 280; the benchmark 100; proof,
lists and plan 80. Its default is on, so `emitted_bytes.json`, `golden_corpus.json`, `coverage.json`
and `width_audit.json` are regenerated. The solver of 2.4 narrows a filter to a range of a column
in the same way and could call the same class.

It is part of the old task VARKA-136 (`m10/SCOPE.md` item 39, `m5/PLAN.md` 2.71):

| VARKA-136 asked for | now |
| :--- | :--- |
| `year`, five comparisons | Spark does them |
| `year`, `IS NOT DISTINCT FROM` and short `IN` lists | question 15. Spark plans the `IN` (SPARK-62689) |
| `trunc` of a date | question 15; not in Spark |
| `date_trunc` | not here: it gives a timestamp of a zone. It stays in the catalogue |
| `unix_date` | nothing to do: it is the day itself, and its compare is one compare already |
| the casts | Spark does those that keep order (`UnwrapCastInBinaryComparison`); the rest stay in the catalogue |
| halving the domain for a function without an inverse | not needed for `year` and `trunc`. 2.4 plans it for the skipping of blocks |

## 3. Tasks

Sizes are the house's small, medium and large; a large row is several pull requests under 1000
counted lines. The table is one file a row under `rows/`, named by the row's number;
`dev/varka_plan_rows.py table m12` prints it and `row <n>` prints one row. This document names a row
by its letter; the letters and the numbers are:

| row | number | what | size | after |
| :--- | ---: | :--- | :--- | :--- |
| A | 853 | **The baseline.** Files of the six queries and of a wide table, Snappy, LZ4, Zstd and Gzip, sorted and not. Spark's time split into I/O, decompression, levels, values, copies and the query. Spark with its late reading off and on. The other engines on the same files | medium | |
| B | 854 | **The place in Spark.** The configuration, `parrow`, the bridge, the reasons in `EXPLAIN`, the metrics, the same branch in v2, and a CI job that runs Spark's Parquet suites with the reader on, since only 11 of their files switch readers themselves. Every read goes over the bridge | large | |
| C | 855 | **Fixed-width types.** First the cost around an empty kernel (2.3). Pages to Arrow: nulls, plain and dictionary values, the delta and split encodings, memory from Spark's manager | large | A, B |
| D | 856 | **Strings**, `CHAR`, `VARCHAR` and `BINARY`; bytes that are not UTF-8 are kept | medium | C |
| E | 857 | **Skipping**, in the order of 2.4: any filter first, with the bitmap, pages not decompressed and the one place for distrust, which knows the old calendar (2.10); a join's Bloom filter; the range solver, both ways (items 21 and 166) | large, six parts | C |
| F | 858 | **Columns in their own form** (2.5): the vector classes, the forms a node accepts and their costs, decoding for everyone else; then predicates per distinct value, their answers kept while the dictionary stays, runs, group keys | large | D, E |
| G | 859 | **Old files off the bridge**: `INT96`, dates and timestamps of the old calendar by the rules of 2.10, widened types, timestamps in milliseconds | medium | C, 857a |
| H | 860 | **Stored pages in place, and cache-sized blocks** | small | C, 857b |
| I | 861 | **Trial: our own Snappy.** First the count of pieces that cover whole values, then the decoder against the pass mark of 2.7; the reuse of answers needs a yes from both. Last, the numbers for giving the decoders away | medium, four parts | A |
| J | 862 | **Trial: one generated loop.** First the share of a query that a loop could touch, then the loop by hand and the gate of 2.6; on a yes the executor chooses by its own CPU (item 127) | medium, two parts | F, H, 861a, 817 |
| K | 863 | **The reader learns**: filters ordered by time spent for each row dropped, if a measurement says it pays; value ranges that the filter proves given to the compiler | medium, three parts | E, F, G, 861a |
| L | 864 | **The distribution**: the inventory of a plugin; the engine as a runtime dependency, archive, image, a check that Varka runs, the support table, licences | medium, four parts | |
| M | 865 | **The writer**: encodings, statistics, indexes, footer, reading back; for files with partitions too, whose tests are row N's | large, eight parts | C, D, 857b, 858a, 859a and b, 861a |
| N | 866 | **Partitioned writes** and `maxRecordsPerFile`: right, inside memory and fast, as row M's writer already serves them | medium, two parts | M |
| O | 867 | **Fuzzing and other readers**: random files, layouts and filters against Spark's reader each night; our files read by five engines; the tests that Comet and Gluten exclude, as named cases. Shadow checking: on a user's own data a small share of files is read by Spark's reader too and compared (item 163). A nightly gate that no shape is slower than with Spark's reader (item 120, as milestone 9's row 680) | large, six parts | B, C, 857c, 861a; the parts on written files wait for M and N |
| P | 868 | **The comparison and the post**: the verdict on G3 with both readers, stock Spark and four engines on real files, the check of the milestone's results, the close | medium, three parts | all that is built; its benchmark class waits only for C and 861a |

<!-- varka-task-table -->

| goal | rows |
| :--- | :--- |
| G1 Spark's answer | B, G, O for the excluded tests, and a test in every row |
| G2 no copy | C, D, G |
| G3 speed | A, C, E, F, H; I, J, K |
| G4 comparison | A, P |
| G5 the writer | M, N, O |
| G6 the download | L |
| G7 the post | P |

## 4. Order, and what goes first if time is short

1. **A and B**, side by side. A's numbers show where Spark is hardest to beat. **L** needs neither
   and may come first.
2. **C**, then **D**, **G** and the first part of **E**, 857a to 857c. The owner decides whether the
   reader is on by default once these are measured. Then E's Bloom filter.
3. **F** and **H**. This is the reader that the goals need.
4. **M**, then **N**. Beside them **I**, **J**, **K** and the range solver of **E**. F and K need
   only E's first part, 857a to 857c.
5. **P.** Then two decisions of the owner, prepared by 868c: about the decompressors (2.7), and what
   of the Parquet code moves to a repository of its own, and when (2.11).

**This is a lot for one milestone. Cut in this order: J, I, K, then the range solver of E.** Each is
an addition to something that works without it. If N has to go too, G5 loses the partitioned entry
of the write benchmark, which the owner decides. A to H, L, M, O and P are the milestone, E without
its solver if need be.

**From other milestones:** the `TIMESTAMP` lane (row 656 of milestone 9) for time-zone timestamps,
and grouping and strings as keys (milestone 10) for F's group keys and the six queries. Nothing here
waits for milestone 11. The range solver (items 21 and 166 of `m10/SCOPE.md`) is row E's third part,
if no earlier milestone takes it. If milestone 11's part 6 is built, the forms of 2.5 become members
of its classes, read by nodes inside the kernel (`m11/VARKA-850.md`, eight parts since 1 January
2027), and its costs replace the fixed rule; if its gate stops it earlier, the fixed rule
stays.

## 5. Risks

- **The reader is right on our files and wrong on the world's.** Comet and Gluten return wrong dates
  before 1582 and list dozens of excluded tests. The bridge, Spark's own suites and row O are the
  answer.
- **The bridge hides a slow reader.** It gives right answers at a copy's cost, so a benchmark that
  uses it fails (strict mode), and `EXPLAIN` shows it.
- **Freed or reused memory is read.** Spark closes a scan's vectors as soon as the scan ends
  (`RecordReaderIterator.scala:37-49`). Arrow's checks stay on in tests.
- **Memory.** Large pages in direct buffers outside Spark's accounting can kill an executor. Row C
  refuses memory at each request in turn, as milestone 10 does.
- **Hostile files.** Lengths and codes come from outside. Every length is checked before it is used,
  every code against its dictionary, and row O damages files at random.
- **The gain is I/O's to lose.** From a slow store all readers look alike. Every number says where
  its files were.
- **Upstream moves.** Spark is working on the same scan code. The branch point is kept to a few
  lines.

## 6. Tests

- **Spark's own**: 37 suites and 785 declared tests under `datasources/parquet`, run with the
  new reader on. Several use Spark's decoder classes directly and prove nothing about ours; they are
  listed and not counted.
- **What others could not pass**: Comet's skipped tests and known issues, and Gluten's exclusion
  list, each a named case.
- **Files from other writers**: parquet-java of several versions, Arrow, DuckDB, Trino, Polars, and
  the damaged and odd files in Spark's tree.
- **The old calendar** (2.10): `LEGACY`, `CORRECTED` and `EXCEPTION`, for dates, for timestamps and
  for `INT96`, in several time zones; values on both sides of each switch, constants in the ten
  missing days of October 1582, with and without a dictionary; each filter with skipping on and off,
  which must agree; Spark's files from 2.4 and its `ParquetRebaseDatetimeSuite`.
- **Selections**: none, one row, all, runs across page borders, columns whose pages do not align.
- **Every width of vector**, and the scalar path, on every decoder.
- **Proofs** for the unpacking kernel: each code it returns equals the bits of the format, for every
  width and every starting bit, with the solvers of `sql/varka/proofs`.

### 6.1 How a measurement decides

The rule for a part that is built, kept or dropped by a comparison of two arms, `base` and `new`. A
plan names the arms, the cases and the mark, and refers here; rows 861 to 863 do.
Where a plan of rows 854 to 860 gives a mark and names no starts, CPUs or margin, this rule holds
for it too; a part that merges before the class below exists dispatches its benchmark five times.

- **Starts.** The benchmark's `main` starts itself five times by `ProcessBuilder`, one after the
  other, with its own class path and JVM options. In a start both arms run in one JVM over the same
  data: 20 seconds untimed over all cases, then 12 rounds a case of `base, new, new, base`. An arm's
  time is its median, and `r = new / base`.
- **Noise.** `N` is the A/A difference: the medians of the first and of the last `base` of the
  rounds, as `|1 - first / last|`. A start with `N` over 0.05 for a case does not count for that
  case and is made again for it; after three of them the run is dispatched anew.
- **Two CPUs**, fixed before the run: the EPYC 7763 (256 bits) and the EPYC 9V45 (512 bits), each
  pinned by `expected-cpu`. If one does not come within the workflow's retries, dispatch once more a
  day later; after three days the first CPU with 512 bits that a run with no pin draws takes the
  place of the 9V45.
- **"Saves g"**: `r <= 1 - max(g, 2 * N)` in each of the five starts on each CPU. **"Is faster"** is
  "saves 0.03". One start that misses makes it a no.
- **"Loses"**: `r > 1 + max(0.03, 2 * N)` in at least four of the five starts on one CPU. So noise
  in one start cannot fail a part with many cases.

The class for it, `VarkaTrialRuns`, comes with 861a: `static void main(String[] args, Trial trial)`
starts the children or runs one start, warms up, compares the answers of the two arms, and prints
every start and each case's verdict for the CPU it ran on. `VARKA-861.md` 3.8 has `Trial`.

## 7. Questions for the owner

**The owner answered these on 1 January 2027**, all but question 5, which was not asked, and
question 15, which is open. The answer stands under each. Options that were not chosen are left as
they were written.

1. **May the writer leave a column uncompressed** when compression saves under a tenth? The standard
   allows a codec per column.
   (a) *Yes, behind an option that is off.* Recommended: files stay as users asked, and the
   comparison can show the gain.
   (b) Yes, by default. (c) No.
   **Answer (1 January 2027):** (a). The option stays off by default; it is in 865h.
2. **Native libraries for decompression**, or Java alone?
   (a) *Native, as Spark does*, unless row I wins. Recommended. (b) Java alone, slower today.
   **Answer (1 January 2027):** (a).
3. **Where does the code live?** (a) *In Varka, as a module that can be lifted out.* Recommended.
   (b) A repository of its own now.
   **Answer (1 January 2027):** "initially in Varka but later in a separate repo", in the owner's
   own words. That is (a) now and (b) later. 2.11 has what it means, and proposes the close of this
   milestone as the time to decide the move.
4. **May a string column with few distinct values be slower than Spark's for a while?** Spark's
   vector keeps the codes and looks a value up when asked. Row D (856) writes every value out, so it
   may lose there until row F (858) returns codes. How much is not measured.
   (a) *Yes: row D merges with the ratio written down, and the finish line is checked after row F.*
   Recommended, and the default. (b) Leave such columns on the bridge until row F, which is slower
   still. (c) Hold row D until row F is ready.
   **Answer (1 January 2027):** (a). Row D merges with the ratio written down.
5. **Spark's own reader loses rows in four cases** (`VARKA-857.md` section 2): old calendars, a
   `TIMESTAMP_MILLIS` column against a constant inside a millisecond, and `0.0` against `-0.0`. Our
   reader is guarded by 857a. What about Spark's? (a) *Report them to Apache Spark, with the fix of
   857a's rules if wanted; nothing changes here.* Recommended. (b) Fix Spark's reader in this
   repository too, which moves it from upstream. (c) Leave it.
   **Not asked.** The question was not put to the owner on 1 January 2027, since others have it in
   hand. Three of the four cases have tickets with open pull requests at Apache Spark: SPARK-61739,
   SPARK-61738 and SPARK-60322. The fourth, old calendars, is apache/spark#61907 (SPARK-63352), open
   on 1 January 2027. So nothing is reported by us and nothing changes here: 857a guards our reader.
   When one of them merges upstream and reaches this fork, `VARKA-857.md` 3.1 is read again.
6. **In `EXCEPTION` mode, may our reader raise where Spark's skips a block?** Where 857a refuses a
   filter that can lose rows, more blocks are read, and one may hold a day before the switch.
   (a) *Yes, and the documentation says it.* Recommended: Spark's skip there is the unsafe one.
   (b) No: keep Spark's filter for such files, with its lost rows.
   **Answer (1 January 2027):** (a). 859a writes it into `docs/sql-varka.md`.
7. **Which files decide about the one loop** (`VARKA-862.md` 3.1)? With Snappy, decompression takes
   most of the time and leaves a loop little to save. With LZ4 more is left.
   (a) *Snappy, which Spark writes by default; LZ4 and Zstd are recorded.* Recommended, and the
   default. (b) Any of the three: a loop is then kept that most files do not gain from.
   **Answer (1 January 2027):** (a). Snappy decides.
8. **What does the download switch on** (`VARKA-864.md` 3.2)? (a) *Varka and the cache in Arrow's
   form; our Parquet reader when rows 854 to 857 are measured and the owner says so.* Recommended,
   and the default. (b) Varka alone: then a cached table does not run in it. (c) Nothing: users
   switch it on themselves.
   **Answer (1 January 2027):** (a).
9. **The download's name, greeting and logo** (`VARKA-864.md` 2, point 8). The ASF asks for a new
   name for a changed version. The shell's greeting and the UI still show Spark's name and logo. (a)
   *`varka-<version>`, "powered by Apache Spark"; before publishing, the owner asks the ASF's
   trademark address about greeting and logo.* Recommended, and the default for the files. (b)
   Change both in our tree first, which touches more of Spark's files.
   **Answer (1 January 2027):** (a). Asking the ASF stays the owner's step, before anything is
   published.
10. **Are ranges from a filter worth building** (`VARKA-863.md` 3.4)? Under ANSI, Spark's default, a
    product of two integer columns never runs in Varka today. With the ranges it does, if the filter
    bounds both columns. Probably no query of TPC-H or TPC-DS changes, since their products are
    decimals.
    (a) *Yes, about 520 lines, after 857e.* Recommended, and the default: it opens a common
    expression, and a benchmark for each type decides whether it stays. (b) First count such queries
    in the plans we have, and build only if there are some. (c) No.
    **Answer (1 January 2027):** (a). 863c is built, and its benchmark decides whether it stays.
11. **How are changed files of Spark marked before anything is published** (`VARKA-864.md` 3.2)? The
    Apache licence, 4(b), says: "You must cause any modified files to carry prominent notices
    stating that You changed the files". 55 of Spark's files are changed. (a) *One comment line in
    each of them, "Modified by the Varka contributors", in a small pull request of its own before
    publishing; a file that cannot hold a comment is named in the list.* Recommended: it is what the
    words ask for. (b) The list `MODIFICATIONS` in the archive alone, which may not be enough.
    Nothing is built differently: the archive has the list either way, and only publishing waits.
    **Answer (1 January 2027):** (a), with an explicit yes: a small pull request of its own, before
    publishing.
12. **Has the writer a switch of its own** (`VARKA-865.md` 3.2)?
    (a) *Yes, `spark.sql.parquet.writer.impl`, `spark` by default.* Recommended, and the default: a
    bad reader is switched off and the answers are right again, a bad writer leaves bad files. So
    each is tried and blamed alone. (b) One switch for both.
    **Answer (1 January 2027):** (a).
13. **May CI's runners fetch these tools** (`VARKA-853.md` 3.6, `VARKA-867.md` 3.3)? Each at one
    version, checked by SHA-256, on the runners alone; nothing goes on the laptop or into what we
    ship.
    - PyArrow, by the Apache Arrow project, Apache 2.0; Spark's own CI installs it already.
    - DuckDB, by the DuckDB Foundation, MIT.
    - Polars, by Ritchie Vink and others, MIT.
    - DataFusion's Python package, by the Apache DataFusion project, Apache 2.0.
    - Trino's server and command line, by the Trino project, Apache 2.0.
    - The files of `apache/parquet-testing`, by the Apache Parquet project, Apache 2.0.

    The builder reads the licence of each again at the version that is pinned. (a) *Yes, all.*
    Recommended: G4 and G5 name most of them. (b) Without PyArrow and the test files: G5 then lacks
    Arrow. (c) No: G4 falls, and G5 rests on Spark and parquet-java.
    **Answer (1 January 2027):** (a), with an explicit yes to all six.
14. **May the comparison use New York's taxi files** (`VARKA-868.md` 2, point 4)? G7 asks for real
    files. The Taxi and Limousine Commission publishes these as Parquet for anyone to fetch; its
    page names no licence and vouches for no accuracy. (a) *Yes: a run fetches them, checks their
    hash, and only times and answers are kept; the post names the source.* Recommended. (b) No: the
    numbers then rest on data that we made, and G7's words change.
    **Answer (1 January 2027):** (a), with an explicit yes.

15. **Does Varka build the forms of `year` and `trunc` that Spark's rule leaves** (2.12)? **Open.**
    On 1 January 2027 the owner moved it here from milestone 11, to be decided with the skipping of
    blocks. Left are `IN` with several years (Spark's SPARK-62689 may take it), `<=>`, year 9999,
    `=` over a computed day, and all of `trunc`. About 730 counted lines. (a) *Measure by hand
    first, and build what gains 10% at 512 bits.* (b) No: take what Spark has, and propose `trunc`
    to Spark if it is wanted, where the data source can skip files by it too. Before it is put to
    the owner: read again what Spark covers by then, and count the forms in the plans of row A's
    queries.

**Put off by the owner (27 December 2026):** on which Spark the distribution is built, our tree or a
release, and when a preview may appear. Only row L waits for it.

## 8. What was read

Six papers and theses: Woehrl, a master's thesis on Parquet scans in HyPer and Vectorwise (2014);
Braams, *Predicate Pushdown in Parquet and Apache Spark* (2018); Rey and others on Parquet files in
Umbra (BTW 2023) and *Nested Parquet Is Flat, Why Not Use It?*; Zeng and others, *An Empirical
Evaluation of Columnar Storage Formats*; Aluc and others, *Overlay Bitmap Encoding*, whose encoding
is outside the standard and is not used here.

Thirteen systems in source. None generates a decoder for a scan at run time, as far as was found.

| system | taken | left |
| :--- | :--- | :--- |
| Velox | filters on codes, positions passed from column to column, filter order by time per dropped row | |
| DuckDB | encoding chosen from the whole row group; no reordering of filters that can fail | its statistics default for NaN |
| Trino | reading back what was written | files without page indexes |
| arrow-rs, DataFusion | levels copied to validity, two forms of a selection | |
| Arrow C++ | shuffle-and-shift unpacking | |
| ClickHouse | pages chosen before I/O | trust in `null_count` |
| Polars | levels as the bitmap | string statistics cut without a mark |
| StarRocks | expressions once per distinct value, errors kept per code | a column that changes its form per batch |
| QuestDB | testing the bitmap over a page before decompressing it | trust in `null_count` |
| Druid | grouping on codes in an array | row-by-row reading |
| Comet, Gluten | reasons for a fallback on the plan; their exclusion lists as our tests | wrong dates from the old calendar, checks off by default |
