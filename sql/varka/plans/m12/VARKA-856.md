# VARKA-856: Strings

*Planned on 28 December 2026. Code was read at `69a6ab13354`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.* `PQ`, `EJ` and `D` are the folders that
`VARKA-855.md` names, and the classes of `VARKA-854.md` and `VARKA-855.md` are used by name. "Bytes"
below means a value of `STRING` or `BINARY`.

## 1. Where this came from

Row D of `PLAN.md`; the design is its 2.3. After row 855 a file crosses the bridge as soon as a
query reads a string from it.

**Done when** `STRING`, `CHAR`, `VARCHAR` and `BINARY` columns are read without the bridge in each
encoding that Spark reads for them, decimals stored as bytes too, and bytes that are not UTF-8 come
out as they went in.

## 2. The admission check, done

1. **Encodings of `BYTE_ARRAY`** that Spark reads (`PQ/VectorizedColumnReader.java`,
   `initDataReader` and `getValuesReader`): `PLAIN`, the two dictionary ones,
   `DELTA_LENGTH_BYTE_ARRAY` and `DELTA_BYTE_ARRAY`. For `FIXED_LEN_BYTE_ARRAY`: `PLAIN`,
   dictionaries, `BYTE_STREAM_SPLIT` and `DELTA_BYTE_ARRAY`.
2. **Spark checks no UTF-8.** `BinaryUpdater` (`PQ/ParquetVectorUpdaterFactory.java:1181`) copies
   bytes. So do we.
3. **Spark does not copy dictionary strings.** It keeps codes and the dictionary in its vector, and
   looks a value up when it is asked. We write each value out, so many rows with a long value may
   need far more memory than Spark. 3.4 bounds it. Keeping the codes is row 858's.
4. **Arrow's `VarCharVector` and `VarBinaryVector`** have 32-bit offsets, so a batch of one column
   holds at most 2 GB. Spark's vectors have the same bound and fail with a text that tells to lower
   the batch size (`WritableColumnVector.java:170`).
5. **A bug of old writers** (PARQUET-246): in `DELTA_BYTE_ARRAY` the first value of a page may lean
   on the last value of the page before.
   `CorruptDeltaByteArrays.requiresSequentialReads(writerVersion, encoding)` names those writers.
   Such a file crosses the bridge.
6. **`CHAR` and `VARCHAR`.** A scan sees `STRING` with metadata. Where Spark pads or checks a value
   in the scan, `FileSourceScanExec` wraps the column in `CharVarcharColumnVector`, over any source
   vector (`EX/datasources/CharVarcharColumnVector.scala:29`). So our reader has nothing to do, and
   a filter over such a scan stays Spark's, as today.
7. **Reading a string by row code** from an `ArrowColumnVector` goes through Arrow's offsets each
   time; `NativeColumnVector` has a class for strings and none for `BINARY`. Row 855a measured
   strings too, and its rule 2 decided.

**What only a run settles**: whether the copy of short strings by lanes is worth its code. 3.3 has
the rule, and 856a runs it.

## 3. The design

### 3.1 Who does what

| class | tree | role |
| :--- | :--- | :--- |
| `BytesDecoder` | `D` | values of one page; the parent of the next four |
| `PlainBytes`, `DictionaryBytes` | `D` | 856a |
| `DeltaLengthBytes`, `DeltaBytes` | `D` | 856b |
| `BytesCopy` | `D` | many short copies |
| `Offsets` | `D` | lengths to offsets, over nulls |

`VarkaColumnReader` gets one more method, for a vector with offsets; everything else of 855 (pages,
levels, ranges, dictionaries that end inside a chunk, errors) is used as it is.

### 3.2 Two steps: lengths, then bytes

    public abstract sealed class BytesDecoder {
      public abstract void init(long address, int size, int values);
      public abstract long lengths(int[] lengths, int n); // of the next n values; their sum
      public abstract void copy(long dst, long capacity);  // the bytes of those n values
      public abstract void skip(int n);
    }

`lengths` moves on by `n` values and remembers where their bytes are; `copy` must follow it before
the next `lengths` or `skip`. Between the two, `VarkaColumnReader` makes room: it adds the sum to
the batch's bytes so far, as a `long`, and grows the data buffer if needed, keeping what is written.
A sum over `Integer.MAX_VALUE` fails with Spark's text (section 2, point 4). The data buffer keeps
32 bytes free after the last value, so that copies may write past a value's end. It is kept from
batch to batch and never shrinks within a file.

**`Offsets.write(int[] lengths, long validity, int at, int n, int start, long offsets)`**: dense
lengths are spread under the null bits by the lanes of `Spread.ints`, so that a null has length 0,
then added up in lanes, as `DeltaValues` does. A null row thus repeats the offset before it.

### 3.3 The four encodings

- **`PlainBytes`**: a length of four bytes before each value, so the walk is one value at a time.
  Each length is checked: not negative, and not over what is left of the page. Positions go to an
  `int[]`.
- **`DictionaryBytes`**: the dictionary page is laid out once a chunk as one byte array with
  offsets, in a `PageBuffer` of the column, off heap, charged, kept until the next row group.
  `lengths` reads the codes, then gathers lengths; a code past the end is a `PageFormatException`,
  by the same check as in `DictionaryValues`. An entry that claims more bytes than the page has is
  found while the page is laid out.
- **`DeltaLengthBytes`**: all lengths of a page stand first, as `DELTA_BINARY_PACKED`; then all
  bytes, end to end. So the bytes of `n` values are one copy.
- **`DeltaBytes`**: the prefix lengths, then the suffixes as `DELTA_LENGTH_BYTE_ARRAY`. Each value
  leans on the one before, so it goes one value at a time, and `skip` must build the values too, in
  a reused buffer. The last value of a run is kept there for the next one, so the buffer is the
  decoder's own and not shared between columns. A prefix longer than the value before, or counts
  that differ, fail with Spark's texts (`PQ/VectorizedDeltaByteArrayReader.java`). No faster form is
  tried: writers use it seldom.
- **`BytesCopy`** copies `n` values from positions to a dense destination. A value of up to 32 bytes
  is one unconditional load and store of 32 bytes, over what follows; a longer one is a loop of the
  same. The page buffer has 64 bytes after its end (855, 3.2), the dictionary's array gets 32, and
  the destination has 32.
  *Rule*, by 856a's run: if this does not beat `MemorySegment.copy` for each value by 10% on `s_few`
  or `s_many` at 256 bits, and does not at 128 bits lose, take `MemorySegment.copy` and delete the
  class. The likely result is that it wins.

### 3.4 Batches that stay small

A batch has 855's `BATCH_ROWS` rows, or fewer if a row group holds long values. When a row group is
opened, for each asked column of bytes, `width` is the larger of: its longest dictionary entry, and
its uncompressed size in the footer over its number of values. The rows of this row group's batches
are `min(BATCH_ROWS, max(1, 64 MB / width))` over all these columns. A value of up to 1 KB changes
nothing at 65,536 rows. An uneven plain column can still pass 2 GB; it then fails as in Spark.

The session's own `spark.sql.parquet.columnarReaderBatchSize`, if set, stays an upper bound.

### 3.5 Decimals and fixed length as bytes

- `BINARY` and `FIXED_LEN_BYTE_ARRAY` read as `BINARY`: the first as above; the second by the
  decoders of 855f with a constant length, into a `VarBinaryVector`.
- `DECIMAL` from `BYTE_ARRAY`, the file's scale equal: `lengths` and `copy` into a buffer, then
  `Widen` for each value, with its own length: 1 to 16 bytes. An empty value is what Spark makes of
  it, by `BigInteger`: an error. A value of over 16 bytes whose extra bytes only repeat the sign is
  cut; any other fails.
- `DECIMAL` from `FIXED_LEN_BYTE_ARRAY` in `DELTA_BYTE_ARRAY`: through `DeltaBytes` into a buffer,
  each length checked against the type's.

### 3.6 The bridge

`VarkaParquetFile.whyBridge` gets the pairs `BYTE_ARRAY` to `STRING` and `BINARY`, whatever the
collation, and those of 3.5; the encodings of section 2, point 1; and one new reason: "written by
<writer>: PARQUET-246" for a column with `DELTA_BYTE_ARRAY`. What stays there: `ENUM`, `JSON` and
`BSON` annotations are read as Spark reads them, by the type that `convertParquetColumn` gives, and
need no line of their own; geography and `VARIANT` are refused at planning.

### 3.7 What is deliberately unchanged

No predicate on strings is made faster here (row 858), and no value is shared between rows. Varka's
kernels take what they took: at this plan's commit a `VarCharVector` enters a kernel only as a
derived input (`EJ/VarkaEvaluatorBase.java:981`), and milestone 10 adds group keys. No configuration
and no op count changes.

## 4. Files

New: the classes of 3.1 and their suites beside those of 855. Changed: `VarkaColumnReader`,
`VarkaParquetReader` (rows a batch), `VarkaScanVectors` (a data buffer that grows),
`VarkaParquetFile`, `Widen`. The benchmarks need no edit: `wide` has `s_few`, `s_many`, `s_long` and
`bin`.

Hand-kept lists: the reader's section of `docs/sql-varka.md`, both parts; `parquet_excluded.tsv` of
row 854, whose stale lines fail. No generated file moves.

## 5. Tests, and what each is for

In `D`, against plain Java over `byte[][]`, with pages written by the test:

1. `VarkaBytesDecoderSuite`: each decoder, random cuts of `lengths` with `copy` and of `skip`;
   values of 0, 1, 31, 32, 33 and 70,000 bytes; `VarkaPageWritersSuite` of 855 runs them over
   parquet-java's writers (`PlainValuesWriter`, `DeltaLengthByteArrayValuesWriter`,
   `DeltaByteArrayWriter`). *Fails if a copy of 32 bytes writes over a value already there*: the
   values are compared after the whole batch.
2. `VarkaOffsetsSuite`: random nulls; the offset of each null row equals the one before.
3. `VarkaBrokenPagesSuite` of 855 gets these decoders: pages cut at each length, lengths of -1 and
   of `Integer.MAX_VALUE`, a prefix too long, counts that differ; guard bytes unchanged.

In `sql/core`; our side is read as `parrow`:

4. `VarkaParquetTypesSuite.typeByEncoding` gets `STRING`, a collated `STRING` and `BINARY`, every
   encoding, both page versions, nulls as in 855; values include `''`, text of several alphabets and
   **bytes that are not UTF-8** (`cast(X'FF00C328' as string)`), compared by `hex`.
5. `...stringsAfterADictionary`: a dictionary that ends inside a chunk, and inside a batch; the
   footer has to show both kinds of page, and the row where the kind changes is no multiple of the
   batch size.
6. `...longValues`: 2,000 rows of three values of 1 MB, written with `parquet.dictionary.page.size`
   of 8 MB, as the default of 1 MB makes the writer give the dictionary up. The test reads the
   footer and requires that all data pages are dictionary encoded
   (`EncodingStats.hasNonDictionaryEncodedPages()` is false). The memory charged stays under 512 MB,
   and the answer is Spark's. *Fails without 3.4*, which would write 2 GB. Then 100 plain rows of 1
   MB, by the footer again: no batch has over 64 rows.
7. `...charAndVarchar`: tables with `CHAR(5)` and `VARCHAR(5)`, padded on write and on read, by the
   settings that `CharVarcharTestSuite` covers; equal to Spark's, `length` included.
8. `...oldDeltaStrings`: a footer whose `created_by` names parquet-mr 1.7 gives the reason
   PARQUET-246. The footer is made with `ParquetFileWriter`; if it cannot take another name, test
   the rule on a `FileMetaData` built in the test.
9. `...decimalsAsBytes`: 3.5, `spark.sql.parquet.writeLegacyFormat` files among them, and lengths of
   1 to 20 bytes.
10. `VarkaParquetCorruptSuite` and `VarkaParquetMemorySuite` of 855, with a string column. A refusal
    while the data buffer grows leaves nothing charged and nothing open.
11. The job of row 854 on both pull requests.

## 6. The measurement

As in 855, section 6: the arm `varka` against `spark` in one run, for `s_few`, `s_many`, `s_long`,
`bin` and the six queries, at the CPU's own width and at 128 bits. After 856a no case of `wide` in
page version 1 prints `bridged`, and after 856b none in version 2 either; the `int96` files and
Q-join with late reading are left to rows 859 and 857:

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f class="VarkaParquetWideBenchmark,VarkaParquetLineitemBenchmark" \
      -f extra-java-options="--add-modules jdk.incubator.vector"

856a runs `VarkaParquetWideBenchmark` twice for the rule of 3.3, with each form of the copy.

### 6.1 Predictions, registered before the run

1. `s_many` and `s_long`, which are plain after their dictionary fills up, beat Spark by less than
   the numbers do: walking the lengths is serial in both.
2. `s_few` is the risk: Spark keeps its codes and looks up a value a row, while we copy it. If ours
   loses on `sum(length(s_few))`, section 9 gives the ratio (`PLAN.md` section 7, question 4). By
   the owner's answer (a) of 1 January 2027 the part merges if it beats Spark on `s_many`: row 858
   returns the codes, and the finish line is checked after it.
3. `q1`, with two string keys of one letter, gains with the other columns or not at all.

## 7. Risks

1. *A filter that drops most rows* pays here for strings that nobody reads. Row 857 ends that.
2. *Larger batches and strings together* leave the cache of the core. The table by width of 6 shows
   it; `BATCH_ROWS` is not changed for strings alone, as columns share a batch.
3. *A consumer keeps a string of an old batch.* `UTF8String`s point into the buffer, as they do for
   Spark's off-heap vectors; the same rule holds (854, 3.4).

## 8. Sequencing

Two parts, in order: both change `VarkaColumnReader` and `whyBridge`.

Each starts with step 0: open `VarkaColumnReader`, `ValuesDecoder` and `whyBridge` as they are by
then, and read section 9 of `VARKA-855.md` for `BATCH_ROWS` and the vector class. Names that differ
from this plan win over it. If row 858 or a milestone before it already returns codes, stop and tell
the lead.

### 8.1 Part 856a: plain and dictionary strings

**Title:** `[VARKA-856] Read Parquet's strings into Arrow`
**Branch:** `varka-856a-parquet-strings`, from `master` after 855f merged
**Size:** about 780 counted lines: 400 of main, 380 of tests.

1. `BytesDecoder`, `PlainBytes`, `DictionaryBytes`, `Offsets`, `BytesCopy`; tests 1 to 3 for them.
2. The reader with 3.2 and 3.4; the pair `BYTE_ARRAY` to `STRING` and `BINARY` for these encodings;
   tests 4 to 7 and 10.
3. Both dispatches; the rule of 3.3; section 9.

### 8.2 Part 856b: delta strings and decimals as bytes

**Title:** `[VARKA-856] Read delta strings and decimals stored as bytes`
**Branch:** `varka-856b-parquet-delta-strings`, from `master` after 856a merged
**Size:** about 560 counted lines: 270 of main, 290 of tests.

1. `DeltaLengthBytes`, `DeltaBytes`, tests 1, 3 and 4 for them; the reason of PARQUET-246, test 8.
2. 3.5 and test 9.
3. The job of 854, and `wide` in page version 2, which holds these encodings.

## 9. Outcome

Not started.
