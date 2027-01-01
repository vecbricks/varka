# VARKA-855: Fixed-width types

*Planned on 28 December 2026. Code was read at `69a6ab13354`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.* `PQ` is
`sql/core/src/main/java/org/apache/spark/sql/execution/datasources/parquet`, `EJ` is
`sql/core/src/main/java/org/apache/spark/sql/execution`, `D` is the new package `parquet` under
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`. "The bridge",
"the choice" and the classes `VarkaScanMemory`, `VarkaScanVectors` and `VarkaParquetFile` are of
`VARKA-854.md`.

## 1. Where this came from

Row C of `PLAN.md`; the design is its 2.3. After row 854 every file crosses the bridge, which is
slower than Spark on purpose. This row reads flat columns of fixed width straight from page bytes
into Arrow vectors.

**Done when** the cost around an empty kernel is measured and has set the batch size; pages become
Arrow vectors for the types of 3.6 in every encoding Spark reads for them, with nulls; memory comes
from Spark's manager; answers equal Spark's for each type and encoding; and such files no longer
cross the bridge, as `parrow` proves.

## 2. The admission check, done

1. **Where the decoders can live.** The engine module, `sql/varka/engine`, is on the test classpath
   only, as the class comment of `SelectionVectorOps.java` says, and `sql/core` main is not compiled
   with the Vector API. Catalyst's main code is (`sql/catalyst/pom.xml:224-245`). So the decoders
   are a package of their own there, `D`. Nothing in it knows Spark, Arrow or parquet-java: it reads
   and writes addresses and arrays. So it can be lifted out later, which the owner wants (`PLAN.md`
   2.11). One import is allowed: `VarkaVectorTemplateWarmup`, whose `beforeVectorCode` each class
   with vector code calls first, as `SelectionVectorOps` does; the class and that method are
   package-private today and become public. The package lies under Varka's own, and not beside it,
   since the Javadoc filter of `project/SparkBuild.scala` and the null checks of
   `dev/varka_errorprone.sh` go by that path.
2. **Nothing is generated**, so a method's 64 KB limit does not arise. C2 does not compile a method
   of over 8,000 bytes of bytecode, so each loop is a method of its own, and no loop calls through
   an interface: the calls through `ValuesDecoder` are one a run of rows.
3. **How to get pages that are not decompressed yet.** `ParquetReadOptions.Builder` has
   `withCodecFactory` and `withAllocator` (parquet-java 1.18.1). `ColumnChunkPageReader.readPage`
   calls the factory's `BytesInputDecompressor.decompress(BytesInput, int uncompressedSize)`: for
   version 1 always, for version 2 only for a compressed page, for a dictionary page always. It
   calls it before it returns, on the caller's thread. A decompressor that returns the bytes as they
   are and notes the size hands us the page as stored. The size must be noted: a version 2 page and
   a dictionary page come back with the size of the bytes they hold. A marker class cannot carry it,
   as `BytesInput` has an abstract method that is private to its package (`writeInto`). **The same
   factory serves another reader**: `ParquetFileReader`'s constructor prunes row groups
   (`filterRowGroups`), and its dictionary filter reads dictionaries through `readDictionary`, which
   asks the factory of the same options. Stored bytes there would be taken for values, and row
   groups lost. Bloom filters are never compressed (`BloomFilterReader`), the page indexes neither,
   and encrypted files are on the bridge. After the constructor only `getNextDictionaryReader` reads
   dictionaries this way, which nobody in Spark calls.
4. **`useOffHeapDecryptBuffer(true)` is not used.** With it the page reader keeps every decompressed
   page until the row group closes.
5. **The base class can be shared.** `SpecificParquetRecordReaderBase.initialize` (`PQ`, `:104`)
   opens the file, takes the split's row groups after pruning, and counts them for Spark's tests. It
   builds its options inline, so it needs one hook.
6. **Null slots.** Spark leaves any value under a null, and Varka's kernels read nulls from the
   bitmap. We write zero.
7. **`NativeColumnVector`** (`EX/datasources/v2/ffi`, package-private) is a
   `ReusedArrowColumnVector` that reads values at buffer addresses, made because
   `ArrowColumnVector`'s getters are slow when it has subclasses. Whether our scans need it for
   Spark's row code is measured in 855a.
8. **The spike** gives the unpack kernel (`Levels.java`, class `Width` and `unpack`, in the lead's
   scratch folder; 3.3 describes it whole) and its cost, 0.189 ns a row at 13 bits on a laptop at
   512 bits (`sql/varka/spikes/parquet-scan/results/levels-mix.txt`).

**What only a run settles**: the batch size, and point 7. Both are 855a, with their rules.

## 3. The design

### 3.1 Who does what

| class | tree | role |
| :--- | :--- | :--- |
| `BitUnpack`, `RunReader` | `D` | packed bits; runs |
| `LevelDecoder`, `CodeDecoder` | `D` | null bits; codes |
| `ValuesDecoder` | `D` | values of one page; the parent of the next four |
| `PlainValues`, `DictionaryValues`, `DeltaValues`, `SplitValues` | `D` | one an encoding |
| `BooleanValues` | `D` | bits of a boolean page; no child of `ValuesDecoder` |
| `Spread`, `Widen` | `D` | values to their rows; a stored form to Arrow's |
| `PageFormatException` | `D` | unchecked; "this page is not what it says" |
| `VarkaPageCodecs`, `PageBuffer` | `EJ/varka` | the codec factory of section 2, point 3; pages |
| `VarkaColumnReader` | `EJ/varka` | one column of a file: its pages, one after another |
| `VarkaParquetReader` | `EJ/varka` | one file: row groups, batches, vectors |

### 3.2 The page's bytes

    public final class VarkaPageCodecs implements CompressionCodecFactory, AutoCloseable {
      static boolean supports(CompressionCodecName codec) // 3.2 lists them
      void handOutStored()              // called once, after `initialize`
      int takeSize()                    // the size noted since the last call, or -1
      void load(CompressionCodecName codec, BytesInput bytes, int size, PageBuffer to)
    }
    public final class PageBuffer implements AutoCloseable {   // one direct buffer, grown, reused
      long address(); int size(); void close();
    }

- **Two modes.** Until `handOutStored()`, `getDecompressor` asks parquet-java's own factory,
  `HadoopCodecs.newFactory(configuration, 0)`, which is what the options would have had, so pruning
  reads real values. `VarkaParquetReader.initialize` calls `super.initialize` and then
  `handOutStored()`. From then on `decompress` notes its second argument and returns its first.
  `VarkaColumnReader` calls `readPage()` or `readDictionaryPage()` and then `takeSize()`; -1 means
  that the page was not compressed. `release()`, which `ParquetFileReader.close` calls, releases
  parquet-java's factory; `close()` frees ours.
- `load` puts the page into the caller's `PageBuffer`, a direct buffer of `VarkaScanMemory`'s
  allocator, grown when needed, with **64 bytes after the end** that kernels may read.
- **Buffers belong to columns.** A page is read over several batches, in turn with the pages of
  other columns, so each `VarkaColumnReader` has three of its own: the page, the levels of a version
  2 page, and the dictionary page. The last is freed when its values are in their array (row 856
  keeps it for strings). `VarkaColumnReader.close()` frees them, and `VarkaParquetReader.close()`
  closes every column reader. Only what is finished before a call returns is shared by the columns
  of a file: the buffer for a page in two pieces, below, the `ZstdDecompressCtx`, the `Inflater`,
  and the scratch of `Spread` and `Widen`. A stored page that lies in one direct buffer is given to
  the codec as a slice; one that spans two is copied into the shared buffer first. An uncompressed
  page is copied too: reading it in place is row 860's.
- Codecs: `UNCOMPRESSED`; `SNAPPY` by `Snappy.uncompress(ByteBuffer, ByteBuffer)`; `ZSTD` by one
  `ZstdDecompressCtx` a reader; `LZ4_RAW` by lz4-java's safe decompressor, native libraries that
  Spark ships already; `GZIP` by Java's `Inflater`, below. `LZ4` (Hadoop's framing), `LZO` and
  `BROTLI` stay on the bridge. A page whose announced size is 0 is empty, and no codec is asked. A
  size other than the announced one, or the codec's own error, is a `ParquetDecodingException`
  "could not read the next page in col ...", as Spark's reader says it.
- **Gzip.** Parquet-java reads such a page through Hadoop's `BuiltInGzipDecompressor`, unless
  Hadoop's native library is loaded; it uses `Inflater` as well, over heap arrays, and stops once it
  has the announced number of bytes. Ours is one `Inflater(true)`, raw deflate, for each
  `VarkaPageCodecs`. It is made at the first Gzip page and shared by the columns, since `load`
  finishes with it: `reset()` before each member and at the end of `load`, so that it keeps no
  reference to a chunk's buffer. **`VarkaPageCodecs.close()` calls `end()`**, on every way out. Its
  own native memory is not charged. A probe of parquet-java 1.18.1 on made pages gave the middle
  column; "error" on our side is the `ParquetDecodingException` of the other codecs, with the reason
  after it:

| the page | Spark | ours |
| :--- | :--- | :--- |
| header with extra field, name, comment, its own CRC | read | fields passed over, CRC checked |
| wrong magic, method or header CRC, a reserved flag | error | error |
| two members or more, an empty one among them | read | read: a loop until the size is reached |
| bytes after the member that reaches the size | ignored | ignored |
| wrong CRC or size in the trailer of a member | error | error |
| cut in the header or the data | error | error |
| cut in the trailer, all values there | read | error: the page is damaged |
| fewer bytes than announced | error | error |
| more bytes than announced | read, cut short | error, as with the other codecs |

  Each header byte is read after a check that it is there. The CRC of a member is `CRC32.update`
  over the bytes just written, and the trailer's size is compared in 32 bits. `Inflater.inflate`
  that returns 0, is not `finished()` and `needsInput()` means a cut page. If the destination is
  full and the member is not finished, one spare byte of the padding is offered: a byte written
  there means more than announced.
- The allocator for parquet-java's reads of column chunks is an inner class of `VarkaScanMemory`
  over the same Arrow allocator, with an identity map from `ByteBuffer` to `ArrowBuf`. So the
  compressed bytes are charged as well. What is left in the map when `VarkaScanMemory` closes is
  freed there: the pruning of row groups does not close its dictionary reader.
- **A page is decompressed only when a row of it is wanted**: `VarkaColumnReader` reads the page's
  row count and first row before it calls `load`. For a page that is passed over, `takeSize()` is
  still called.

### 3.3 Bits, runs, nulls

- **`BitUnpack.unpack(long src, int width, int count, int[] dst, int at)`**, the width as data. A
  table of 26 rows, for widths 0 to 25, holds for each lane the byte its value starts in, as a byte
  shuffle, and the bits to shift off; then a mask. A step is eight values, or sixteen at 512 bits,
  so that it always ends on a whole byte. At 128 bits a step is two vectors with a shuffle each,
  since four values of an odd width end inside a byte. Widths 26 to 32 do not fit in the four bytes
  of a lane: a scalar loop over `long` reads. `unpackLongs` is the same for delta blocks: up to 25
  bits through `unpack`, above by the scalar loop, which joins two reads when a value spans nine
  bytes.
- **`RunReader`** reads Parquet's hybrid of packed and repeated runs: `next()`, then
  `repeated()`, `value()`, `left()`, `address()` and `bitOffset()`. A header past the page's end, a
  run of no values, or a repeated value too wide is a `PageFormatException`. The last packed run may
  hold more values than the page; the reader stops at the page's count.
- **`LevelDecoder.read(long validity, int at, int n)`** returns how many of the `n` rows are not
  null; `skip(n)` counts without writing. Packed runs are copied by 64-bit words with a shift and
  counted by `Long.bitCount`; repeated ones are filled. The bits before `at` in the first byte stay.
  Only levels are believed; the footer's `null_count` is not read.
- **`CodeDecoder.read(int[] codes, int at, int n)`**, `skip(n)`: runs through `BitUnpack` or a fill.
  `unpack` starts on a whole byte, so a read that stops inside a group of eight codes keeps the rest
  of the group for the next one. A page of nulls alone may hold no byte, not even the width; then
  only `n = 0` is allowed.

### 3.4 Values

    public abstract sealed class ValuesDecoder {   // one instance a column and encoding: it keeps
                                                   // its place, and leftovers, between batches
      public abstract void init(long address, int size, int values);
      public abstract void read(long dst, int n);  // n dense values, 4 or 8 bytes each
      public abstract void skip(int n);
    }

- `PlainValues(slot)`: a copy, after a check that the bytes are there.
- `DictionaryValues`: `CodeDecoder` into a reused `int[]`, then a gather from an `int[]` or `long[]`
  dictionary (`IntVector.fromArray(species, dictionary, 0, codes, i)`; for 8 bytes the same with
  `LongVector`). `float` and `double` are gathered by their bits. The Vector API checks each code
  against the length; its `IndexOutOfBoundsException` becomes a `PageFormatException`.
- `DeltaValues`: `DELTA_BINARY_PACKED`, blocks of any legal size. A mini-block is unpacked, the
  least delta added, and a running sum taken in lanes; arithmetic wraps, in 32 bits for `INT32`.
  Values left in a mini-block wait in a buffer for the next `read`.
- `SplitValues`: `BYTE_STREAM_SPLIT` for 4 and 8 bytes, by interleaving bytes in lanes.
- `BooleanValues`, with `read(long bits, long validity, int at, int n)`: `PLAIN` is a bitmap and
  `RLE` the hybrid of width 1, so without nulls both are copied as in `LevelDecoder`. With nulls,
  one row at a time: `Long.expand` was compiled as plain Java and slower on every CPU (`PLAN.md`
  2.3).
- **`Spread.ints` and `Spread.longs(long dense, long validity, int at, int n, long dst)`** move
  dense values to their rows with `IntVector.expand` under the null bits. For 8 bytes each null bit
  is doubled and the same `int` lanes are used; `LongVector.expand` is not, nor any `Long.expand`.
- **No store writes past `n`.** The last part of a vector is written by a scalar loop. Slack after a
  destination would double it: Arrow rounds a buffer up to a power of two.

### 3.5 A column and a file

`VarkaColumnReader` has `startRowGroup(PageReadStore, ranges)`, `read(int rows, FieldVector to)` and
`close()`:

- At the start of a row group it loads the dictionary page, if any, into an `int[]` or `long[]`, by
  parquet-java's `Encoding.initDictionary` over the loaded bytes: small, and once a chunk.
- It walks the wanted rows as `ParquetReadState` does. `PageReadStore.getRowIndexes()`, if present,
  is turned into ranges once a row group; `DataPage.getFirstRowIndex()` places the page; in each
  page runs to skip and runs to read alternate.
- For a run to read: levels to the bitmap, then the values. Where the last column of 3.6's table
  says "nothing", they go straight to the vector if the run has no null, else to a reused buffer and
  through `Spread` to the vector. Stored forms of 4 and 8 bytes that need `Widen` are spread first,
  buffer to buffer, and then `Widen.<form>(long src, int n, long dst)` goes over all rows of the
  run, nulls too, which are zero. Stored forms of `n` bytes are widened first, to 16 bytes, and then
  `Spread.wide` moves them, with four `int` lanes a value. A `REQUIRED` column has no levels, its
  bitmap is filled and nothing is spread.
- **A dictionary that ends inside a chunk** needs no care: every page's values are written out as
  plain ones, so a batch may hold both kinds. Keeping codes is row 858's.
- **Version 1 and 2.** Version 1: the levels' length is in the page's first four bytes, and the
  whole page is compressed. Version 2: the levels are apart and never compressed, so they do not
  pass through `load`'s codecs and have no bytes behind them that a kernel may read. They are copied
  into the column's levels buffer, by `load` as `UNCOMPRESSED`, with the same 64 bytes after the
  end. Levels in another encoding than `RLE` fail as Spark fails.
- **Errors.** Exceptions of `D`, of parquet-java and of bounds are wrapped with Spark's texts, by
  page and column: "could not read page", "could not decode page", "ran out of pages",
  "totalValueCount == 0", "could not decode the dictionary" (`PQ/VectorizedColumnReader.java`). They
  stay `ParquetDecodingException` or `IOException`, which `ignoreCorruptFiles` understands.
- **No page can make us read or write outside a buffer**: each `init` gets the size, and every
  length read from a page is compared with what is left before it is used.

`VarkaParquetReader extends SpecificParquetRecordReaderBase<Object>`: a batch has `min(batch rows,
rows left in the row group)` rows, the same for all columns. Vectors are made once a file and belong
to the reader; a batch is valid until the next is asked for. `close()`, safe to call twice, closes
the row groups, the column readers, the codecs, the vectors, then the memory. **Columns that the
file lacks** are filled once, with null or with the column's default, as partition columns are.

The hook in the base class is `adjustReadOptions`, protected, which takes and returns the
`ParquetReadOptions.Builder` before `build()`; ours adds the codec factory and the allocator.

### 3.6 Which files, and which types

`VarkaParquetFile.whyBridge` gets the footer, the split, the requested schema, the Hadoop
configuration, the rebase modes and the storage filters. It clips the file's schema by
`ParquetReadSupport.getRequestedSchema` and pairs types by `convertParquetColumn`, as Spark's reader
does, and returns the first reason:

| reason | until |
| :--- | :--- |
| a storage filter is present | row 857 |
| `_metadata.row_index` is asked | stays |
| the file is encrypted | stays |
| a codec that `VarkaPageCodecs` lacks | stays |
| a missing column that the schema requires | stays: Spark's reader raises its error |
| a pair of types that is not in the table below | row 859 for the wider ones |
| a rebase mode other than `CORRECTED`, for a `DATE` or `TIMESTAMP` that is asked | row 859 |
| an encoding of an asked column that we do not decode | 855e, 855f, row 856 |

Encodings come from the footer's list of the column chunk, of the split's row groups only.
`BIT_PACKED` is left out of that test, and `RLE` for a column that is not boolean: old writers list
them for levels. If a page then has an encoding that the footer did not name and we do not decode,
the read fails and names it.

Types that are read directly. "Stored" is what the page's decoder writes; the last column says what
turns it into Arrow's form:

| Parquet | Spark | stored | then |
| :--- | :--- | ---: | :--- |
| `INT32` | `INT`, `DATE`, `INTERVAL YEAR TO MONTH` | 4 | nothing |
| `INT64` | `BIGINT`, `INTERVAL DAY TO SECOND` | 8 | nothing |
| `INT64`, microseconds | `TIMESTAMP`, `TIMESTAMP_NTZ` | 8 | nothing |
| `FLOAT`, `DOUBLE` | the same | 4, 8 | nothing |
| `BOOLEAN` | `BOOLEAN` | bits | nothing |
| `INT32` | `TINYINT`, `SMALLINT` | 4 | `Widen` cuts it to 1 or 2 bytes, as Spark's cast does |
| `INT64` `TIME` | `TIME(p)` | 8 | `Widen`: microseconds times 1,000; cut to `p` digits |
| `INT32`, `INT64` | `DECIMAL(p, s)`, same scale | 4, 8 | `Widen`: sign to 16 bytes |
| `FIXED_LEN_BYTE_ARRAY(n)`, n to 16 | `DECIMAL(p, s)`, same scale | n | `Widen`: turn bytes, sign |

The conditions on decimals are `isDecimalTypeMatched` and `isSameDecimalScale` of
`PQ/ParquetVectorUpdaterFactory.java:2007-2025`; make them package-visible and public there rather
than copy them. An `INT32` or `INT64` whose annotation is unsigned is direct only where `getUpdater`
(`:78`) picks `IntegerUpdater`, `ByteUpdater`, `ShortUpdater` or `LongUpdater`. Decimals are direct
at any precision that `isDecimalTypeMatched` allows, wider than the file's or not, as long as the
scale is the same: the 16 bytes are the same. `TIME` is direct where
`TimeTypeParquetOps.getVectorUpdater` gives an updater; a file in nanoseconds is cut and not
multiplied. For all other types **`getUpdater` is the authority**: what it reads by an updater that
is not named here crosses the bridge.

### 3.7 The batch size

`VarkaParquetReader.BATCH_ROWS`, set by 855a. A session that has set
`spark.sql.parquet.columnarReaderBatchSize` gets its own value (`SQLConf.contains`); else our reader
takes `BATCH_ROWS`. The bridge keeps Spark's value, as Spark's reader fills those batches. The
number is read on the driver where `capacity` is today (`ParquetFileFormat.scala:267`,
`ParquetPartitionReaderFactory.scala:79`).

### 3.8 What is deliberately unchanged

Strings and `BINARY` (row 856): a file from which one is read crosses the bridge. Selection inside
the scan (row 857), codes in batches (858), in-place pages (860). Spark's reader, but for the hook
and two methods' visibility. No configuration is added and no op count changes.

## 4. Files

New: the classes of 3.1, with JUnit suites in the same packages of the two test trees;
`VarkaScanBatchBenchmark` (855a). Changed: `VarkaScanMemory`, `VarkaScanVectors`, `VarkaParquetFile`
and the two call sites of the bridge; `SpecificParquetRecordReaderBase.java`,
`ParquetVectorUpdaterFactory.java`, `VarkaVectorTemplateWarmup.java`; the arm list of
`VarkaParquetBenchmarkBase` (row 853).

Hand-kept lists: `sql/varka/MAP.md`, a line for `D` (855b); `docs/sql-varka.md`, the reader's
section (855d, e, f: which types no longer cross the bridge); `parquet_excluded.tsv` of row 854,
whose stale lines fail. No generated file moves.

## 5. Tests, and what each is for

In `D`, against plain scalar encoders and decoders written in the test, as Catalyst has no
parquet-java on its classpath; seeds are printed on failure. Every suite's name begins with `Varka`,
by which the CI jobs find it:

1. `VarkaBitUnpackSuite`: widths 0 to 32, and 0 to 64 for longs; counts 0 to 100; every start.
   *Fails for a 128-bit step of four values* at odd widths, so CI also runs it in a child JVM with
   `-XX:MaxVectorSize=16` (`VarkaChildJvm`, as `VarkaDecimalLoadOneLaneSuite` does).
2. `VarkaRunReaderSuite`, `VarkaLevelDecoderSuite`: random mixes of runs; reads cut at random
   places; the bits on both sides of the written ones unchanged.
3. `VarkaValuesDecoderSuite`: each decoder, random cuts of read and skip, extreme values, wrapping
   deltas. Its twin in `sql/core`, `VarkaPageWritersSuite`, runs the decoders over pages from
   parquet-java's own writers (`DeltaBinaryPackingValuesWriterForInteger` and `...ForLong`,
   `ByteStreamSplitValuesWriter`, `RunLengthBitPackingHybridEncoder`), so that no mistake is made
   twice.
4. `VarkaSpreadSuite`: all patterns of 16 rows, then random; the row after the last is unchanged.
5. `VarkaBrokenPagesSuite`: every page of test 3 cut at each length, and with each of its first 32
   bytes replaced by 0, 1, 127 and 255. It decodes something or throws `PageFormatException`, and
   guard bytes on both sides of the destination do not change. *Fails for a missing check.*
6. `VarkaPackageImportsSuite`: the sources of `D` import only `java.`, `jdk.incubator.vector.` and
   the warm-up class.

In `sql/core`, files on disk; "equal" is against `spark.sql.parquet.impl=spark`, and **our side is
read as `parrow`, which fails on the bridge**, so no test can pass through Spark's decoder:

7. `VarkaPageCodecsSuite`: for each codec and both page versions, a file's pages equal
   parquet-java's own; pages over 8 MB, which span buffers; a damaged page gives the text of 3.2.
   `...gzipPages`: a page for each line of the Gzip table, built in the test with `Deflater`, in one
   buffer and cut in two between any of the first 40 bytes; the bytes after the padding are
   unchanged. `...theInflaterEnds`: after a read, a failed read and a close without a read,
   `inflate` on the `Inflater`, which a package-private getter hands to the test, throws, as it does
   after `end()`. `...pagesOfTwoColumnsInTurn`: two columns read by turns, half a page each. *Fails
   with one buffer for both.* `...pruningReadsRealValues`: a `snappy` column all in dictionaries,
   one value a row group, and options with the filter `= 'that value'`: exactly its row group stays.
   *Fails if stored bytes are handed out before `initialize` returns*: none stays.
8. `VarkaParquetTypesSuite.typeByEncoding`: the product of types (3.6), encodings each can have,
   versions 1 and 2, nulls (`REQUIRED`, none, a tenth, all), and batch rows 1, 7, 4096 and
   `BATCH_ROWS`. Files are written by parquet-java with the encoding forced, and the test reads the
   footer to check that it was. Dates include the first and last of the calendar, decimals the
   largest of each precision, floats NaN with other bits and `-0.0`.
9. `...aDictionaryThatEnds`: `parquet.dictionary.page.size` of 1 KB; the test requires both kinds of
   page in the chunk.
10. `...rowsBetweenPages`: a pushed filter with the page index on, columns with pages of different
    sizes. *Fails if a skip counts nulls as values.* The test requires `getRowIndexes()` to be
    present and fewer rows read than the row group has. `...aPushedEquality`: the same query as
    `pruningReadsRealValues`, through SQL, with `spark.sql.parquet.filterPushdown` on.
11. `...missingAndDefaultColumns`, `...severalRowGroups`, `...aSplitInTheMiddle`.
12. `VarkaParquetCorruptSuite`: a file cut short, and with a damaged page, codes past the
    dictionary, too few values: both readers fail, ours with a class that `ignoreCorruptFiles`
    skips. With it on, both return the same rows, those of the good files: the damage there is in
    the bad file's first page, as rows before a later damage depend on the batch size. Codes past
    the dictionary are tested with it off alone, since Spark looks them up after the scan, where
    nothing skips them.
13. `VarkaParquetMemorySuite`: the k-th request refused for every k until the read passes: always
    Spark's error, nothing charged and no buffer open after. A `LIMIT` and a failing task leave
    none either.
14. `VarkaParquetBridgeReasonsSuite`: one file for each line of the first table of 3.6; the count of
    bridged files and the reason; the file of the codec line is `lz4`, Hadoop's. The old files of
    `sql/core/src/test/resources/test-data` (`before_1582_*`, `impala_timestamp.parq`) are among
    them.
15. The job of row 854 on the pull request of 855d, e and f: no failure that is not in the list.

## 6. The measurement

**855a, before any decoder.** `VarkaScanBatchBenchmark`, a v2 source of the test tree whose reader
returns the same filled vectors again and again (`DeclaresVectorTypes`, 854c), 100 million rows:

- *Empty kernel*: `SELECT count(*) FROM t WHERE i < 0`, engine on, 4,096, 16,384 and 65,536 rows a
  batch; and the same with one, four and sixteen columns in the scan.
- *Row code*: the engine off, `sum` of a column of each numeric type and interval, `max` of dates
  and times, `count_if` of a boolean and `sum(length(c))` of `STRING` and `BINARY`, over
  `ReusedArrowColumnVector`, over `NativeColumnVector`, and over `OnHeapColumnVector`. The factory
  of the second lies in the test tree under the package of `NativeColumnVector`, which is
  package-private, and calls `refresh(-1)`, "nulls not counted".

Rules. (1) On each of the two CPUs, an EPYC 7763 and whatever the second run draws, take the
smallest size whose empty kernel is within 5% of that CPU's best; `BATCH_ROWS` is the larger of the
two. (2) If row code over `ReusedArrowColumnVector` is over 10% slower than over
`NativeColumnVector` for any type, `VarkaScanVectors` makes its columns by
`NativeColumnVector.create`, made public with `refresh`, which is called for each batch with the
count of nulls that the levels gave; the declared class stays the parent. This is the likely result.
Else nothing changes.

**855d, e, f.** The arm `varka` in the row 853 benchmarks, one-column queries of `wide` and the six:

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f class="VarkaParquetWideBenchmark,VarkaParquetLineitemBenchmark" \
      -f extra-java-options="--add-modules jdk.incubator.vector"

A second run adds `-XX:MaxVectorSize=16`. Leave the module option out if the workflow opens it by
itself by then. **Compared**: `varka` with `spark` in one run, column by column. A case that still
needs the bridge prints `bridged` (`VARKA-853.md` 3.5), and each part must time these, or it is not
done: *855d* `key`, `i_few`, `i_many`, `l_up`, `f`, `d_price`, `d_any`, `dt`, `ts`, `ntz`, `ym`,
`ds`, Q-wide and Q-point; *855e* also `b`, `y`, `s`, `tm`, and in page version 2 the columns named
so far, but no string, `bin` or decimal; *855f* also the three decimals, `dec9` and `dec18` in
version 2 too, and q6. In version 2 `dec38` is `DELTA_BYTE_ARRAY` and waits for 856b. The `int96`
files wait for row 859, and Q-join with late reading for row 857.

### 6.1 Predictions, registered before the run

1. A batch costs a fixed time, so 4,096 rows is not within 5% of the best. *If it is*, `BATCH_ROWS`
   is 4,096 and smaller caches gain.
2. `varka` beats `spark` on every query of the part's list over an `uncompressed` file. A column
   that loses is profiled by the ladder of row 853 before the part merges; if it cannot be mended
   there, section 9 names the column and the lead files a row.
3. On `zstd` and `gzip` the gain is small, as the decompressor is the same.
4. At 128 bits the dictionary columns gain least, since a gather is loads one by one there.

## 7. Risks

1. *C2 compiles an operation as plain Java on one CPU.* Seen before for `Long.expand`. The table by
   type and CPU of section 6 shows it as a column far above its neighbours.
2. *Files with short runs or small pages* pay for the calls around the loops. `trips` has them.
3. *A footer that leaves out an encoding.* The read fails with the encoding's name (3.6).
4. *Larger batches hold more memory.* They are charged; test 13.

## 8. Sequencing

| part | waits for | beside |
| :--- | :--- | :--- |
| 855a, the empty kernel | 854c | b, c |
| 855b, the first decoders | milestone 11's close | a, c, and row 854 |
| 855c, the pages and the reasons | 854d | a, b |
| 855d, the reader | 855a, b, c, 854d, 853b | none |
| 855e, delta, split, booleans, small integers, `TIME` | 855d | none |
| 855f, decimals | 855e | none |

Row 856 waits for 855f, as both change `VarkaColumnReader` and `whyBridge`.

Each part starts with step 0: `git ls-files | grep "codegen/varka/parquet/"` and a look at the
classes of section 2 that it uses. A changed line number is no problem. If row 864 has made the
engine a dependency of production code by then, the package stays where 3.1 puts it all the same.

### 8.1 Part 855a: what a batch costs

**Title:** `[VARKA-855] Measure what a scan's batch costs around an empty kernel`
**Branch:** `varka-855a-batch-cost`, from `master` after 854c merged
**Size:** about 380 counted lines, all of tests and benchmark; results are not counted.

1. The source and the benchmark of section 6; a suite test that its plan has a Varka filter node and
   returns the right count.
2. Dispatch with `expected-cpu="AMD EPYC 7763"` and once without. Write both rules' results into
   section 9: 855d takes them from there.

### 8.2 Part 855b: bits, levels, codes and plain values

**Title:** `[VARKA-855] Decode Parquet's levels, codes and plain values`
**Branch:** `varka-855b-page-decoders`, from `master`
**Size:** about 900 counted lines: 470 of main, 430 of tests.

1. `BitUnpack` and test 1, then `RunReader`, `LevelDecoder`, `CodeDecoder` and test 2.
2. `ValuesDecoder`, `PlainValues`, `DictionaryValues`, `Spread`; tests 3, with its twin in
   `sql/core`, 4 and 5 for these; test 6. The classes of `D` are public, for `sql/core`.
3. `ValuesDecoder` permits only the classes that exist; e adds its own.
4. If the count passes 1,000, `Spread` and `DictionaryValues` with their tests become a part of
   their own, after this one.

### 8.3 Part 855c: the pages

**Title:** `[VARKA-855] Load Parquet pages into reused direct buffers`
**Branch:** `varka-855c-page-source`, from `master` after 854d merged
**Size:** about 930 counted lines: 490 of main, 440 of tests. If it passes
1,000, Gzip with `gzipPages` and `theInflaterEnds` becomes a pull request of its own right after it.

1. The chunk allocator in `VarkaScanMemory`; `VarkaPageCodecs`; test 7, which opens files with
   `ParquetFileReader` and these options and needs no reader of ours.
2. `whyBridge` with both tables of 3.6, for `PLAIN` and dictionaries and for the lines "nothing" of
   the second table, but for `BOOLEAN`. A file with none of these reasons still gets "no decoder
   yet". Test 14.

### 8.4 Part 855d: the reader

**Title:** `[VARKA-855] Read flat columns of four and eight bytes into Arrow`
**Branch:** `varka-855d-parquet-reader`, from `master` after 855a, 855b, 855c, 854d and 853b merged
**Size:** about 800 counted lines: 440 of main, 360 of tests.

1. The hook, `VarkaColumnReader`, `VarkaParquetReader`, `BATCH_ROWS`, rule 2 of 6.
2. "No decoder yet" goes. Both call sites, v1 and v2; `numVarkaFiles` now counts.
3. Tests 8 to 13 for the types that 855c named; the arm `varka` with its `bridged` cells; dispatch
   the job of 854 and the benchmarks.

### 8.5 Part 855e: the other encodings and small types

**Title:** `[VARKA-855] Read delta and split pages, booleans, small integers and TIME`
**Branch:** `varka-855e-parquet-encodings`, from `master` after 855d merged
**Size:** about 760 counted lines: 400 of main, 360 of tests.

1. `DeltaValues`, `SplitValues`, `BooleanValues`, and `Widen` for 1 and 2 bytes and `TIME`, with
   tests 3 to 5. `TIME` is cut by dividing by a power of ten, as `truncateTimeToPrecision` does.
2. Their lines in `whyBridge`; test 8 for them; both dispatches.

### 8.6 Part 855f: decimals

**Title:** `[VARKA-855] Read Parquet's decimals into Arrow`
**Branch:** `varka-855f-parquet-decimals`, from `master` after 855e merged
**Size:** about 520 counted lines: 230 of main, 290 of tests.

1. `Widen` for 4, 8 and `n` bytes; `PlainValues` and `SplitValues` of `n` bytes; a dictionary of
   16-byte entries as a `long[]` of twice the length, read by two loads a code.
2. `DECIMAL` over `BINARY` stays on the bridge until row 856. Tests 8 and 14 for decimals, by the
   files `dec-in-*.parquet` too; both dispatches.
3. `FIXED_LEN_BYTE_ARRAY` in `DELTA_BYTE_ARRAY` stays on the bridge until row 856.

## 9. Outcome

Not started.
