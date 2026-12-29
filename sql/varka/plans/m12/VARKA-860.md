# VARKA-860: Stored pages in place, and cache-sized blocks

*Planned on 28 December 2026. Code was read at `db330e477be`; every `file:line` is of that commit.
One small program was run against snappy-java for section 2; nothing of Spark was compiled.*
`EJ`, `D`, `T` and `J` are the folders that `VARKA-854.md` and `VARKA-855.md` name. The classes of
rows 853 to 857 are used by name.

## 1. Where this came from

Row H of `PLAN.md`; its 2.3 and the table of 2.7. After row 855 every byte of a page is copied at
least once before a decoder sees it, and plain values once more into the vector. Where the page lies
in memory as it was stored, neither copy is needed.

**Done when** a page that was stored without compression is decoded from the bytes that were read
from the file, a decoder's steps work in blocks that stay in the cache, and a plain column without
nulls is handed on without a copy, if the measurement says that this pays.

**Two parts.** 860a is about what the *decoder* reads; 860b about what the *vector* points at. The
second has a gate.

## 2. The admission check, done

1. **Where the bytes are.** The chunk is read into direct buffers of our allocator
   (`VarkaScanMemory`), one a piece of at most `parquet.read.allocation.size` (8 MB). parquet-java
   hands out a page as a slice, or as two if the page crosses pieces (`BytesInput`), and our codec
   factory passes on what it got (`VARKA-855.md` 3.2). `load` then copies or decompresses it into
   the column's `PageBuffer`.
2. **How long they live.** The buffers of a row group are freed when its `PageReadStore` is closed
   (`ColumnChunkPageReadStore.setReleaser`, `close`). `readNextRowGroup` closes the store before it;
   `readRowGroup(i)` and `readFilteredRowGroup(i, ..)`, which row 857 uses, leave that to the
   caller. A column's page is read over several batches, but never after its row group.
3. **Which pages are stored as they are**: all pages of an uncompressed column; in version 2, pages
   whose header says so (`is_compressed` false), and the levels always.
4. **"One literal" is only for small pages.** Snappy leaves bytes that do not shrink as they are,
   but cuts its input every 65,536 bytes: 65,536 random bytes are one literal, 65,537 are two,
   160,000 are three (`sql/varka/spikes/parquet-scan/results/snappy-literals.txt`). A page has at
   most 20,000 rows by default, so 13-bit codes, 32,500 bytes, can be one literal, and a page of
   20,000 plain `DOUBLE`s, 160,000 bytes, cannot. `PLAN.md` 2.7 does not say this. An LZ4 block may
   be one run of literals of any length.
5. **Alignment.** A page starts at any byte of the file. The decoders load through byte-sized
   layouts, and `VARKA-855.md` 3.3 steps whole bytes, so they take any address. The engine's
   kernels were searched for aligned layouts (`git grep JAVA_LONG`): the aligned reads found,
   `VarkaDecimalRemainderOps.java:88`, `TruncLevelLeaf:83` and `WeekdayLeaf:109`, are of scratch
   that they made themselves. 860b tests it at each address.
6. **Blocks and the codecs.** snappy-java, zstd-jni and lz4-java decode a page in one call. So the
   decompressed page is as large as it is, 160 KB for 20,000 values of 8 bytes; only the steps after
   it can go in blocks. Pages written with other settings may hold 1 MB and more rows than a batch.
7. **Buffers between the steps** today are as long as a run to read, at most a batch: codes, dense
   values before `Spread`, stored values before `Widen` (`VARKA-855.md` 3.4, 3.5).

**What needs a run**, first in 860a: how many pages are stored whole (point 4), and the size of a
block.

## 3. The design

### 3.1 The decoder reads where the page lies (860a)

`PageBuffer` can stand for memory that is not its own:

    void view(long address, int size)     // no copy; the own buffer is kept for the next page
    boolean isView()

`VarkaPageCodecs.load(codec, bytes, size, to)` makes a view, and no copy, if all of these hold:

- the stored page lies in **one** direct buffer (`BytesInput.toByteBuffer()` of a slice is that
  slice; of two pieces it is a new buffer, so `load` looks at `toInputStream().sliceBuffers(...)`
  as it does for the codecs);
- it is uncompressed; or it is a Snappy page whose first element is a literal of the announced
  length that ends the page; or an LZ4 block that is one run of literals to its end. The last two
  only if step 0 says so.

Else all goes on as today. `VarkaPageCodecs.wholeLiteral(CompressionCodecName, ByteBuffer, int
size)` returns the offset of the literal, or -1. It reads at most the first ten bytes of a Snappy
page, for LZ4 the token and its length bytes. Every length is compared with the stored size before
it is used; what does not fit gives -1 and the codec raises its own error.

- **64 readable bytes after the end.** The allocator of chunks in `VarkaScanMemory` asks for 64
  bytes more than parquet-java wants and hands out a slice without them. So a page at the end of a
  piece has them too. In the middle, the next page's bytes follow.
- **Life.** A view is valid until the store is closed. `VarkaColumnReader.startRowGroup` drops
  views; `VarkaParquetReader` and `VarkaFilteredRowGroups` close a store only after each column
  reader has left it. In debug (`Utils.isTesting`) `PageBuffer.address()` of a view asks that its
  buffer is still in the allocator's map.
- **The dictionary page** may be a view too. `DictionaryBytes` of row 856 keeps its page for the
  whole row group, which the store outlives; laid-out offsets are its own.
- **Nobody writes into a page.** `load` is the only writer and writes only into own buffers.
- **Levels of a version 2 page**: a view too, as they are never compressed.
- **Metric**: none. Tests count views in `VarkaPageCodecs`.

### 3.2 Blocks (860a)

`VarkaColumnReader.BLOCK_ROWS`: a run to read that has more than one step (codes and gather; dense
values and `Spread`; stored values and `Widen`) is worked through in blocks of at most so many rows,
each through all its steps before the next block starts. Buffers between the steps are of that size,
and shared by the columns of a file, since each is done with before `read` returns. `PLAIN` values
without nulls are one step and are copied in one go. Strings (row 856) are not changed: their two
steps are bound by the bytes.

`ValuesDecoder` keeps its place between calls (`VARKA-855.md` 3.4), so blocks are only a loop around
it. A block's rows are a multiple of 64, but for the last, so the null bits of a block start on a
word.

### 3.3 The vector points at the page (860b), behind a gate

For a column and a batch, if all hold:

- the type's Arrow form is the stored form: the lines "nothing" of `VARKA-855.md` 3.6 but `BOOLEAN`;
  a date or timestamp only if row 859's conversion has nothing to do for the batch;
- encoding `PLAIN`, and the page is a view (3.1). A decompressed page does not qualify: its
  buffer is the column's, and the next `load` would write over a batch that is still in use;
- no null among the batch's rows, by the levels or `REQUIRED`;
- the batch's rows are a single run inside one page, with no row left out.

Then the reader puts another vector into the batch, of the same class and field: its data buffer is
a slice of the chunk's `ArrowBuf` (`VarkaScanMemory.sliceOf(address, bytes)`, through its map), and
its validity one shared buffer of ones, as long as the longest batch.

- **Who frees it.** `ArrowBuf.slice` shares the count of its parent. `slice` itself does not change
  the count. `vector.loadFieldBuffers(new ArrowFieldNode(n, 0), List.of(ones, slice))` retains both
  buffers once, and `vector.clear()`, when the next batch is asked for and in `close()`, releases
  them once; no other `retain` is written. The vector that is copied into is another object, kept
  beside it, so a column goes back to it by returning it. The store releases its own count when it
  closes. So the memory goes when the later of both is done, once.
- **Batches must end where pages end**, or few batches qualify: with 20,000 rows a page and a larger
  batch none would. If some column of the row group qualifies by type, encoding and codec, a batch
  ends at the next page end of the *first* such column. Writers that cut by rows cut all columns at
  the same ones. Never below 4,096 rows: then the batch goes on and is copied.
- **Not for a column of the scan's own filter**, and not while row 857 packs rows: they write into
  the vector.
- **Kernels** see an address of any alignment. Arrow's own rule of 8 bytes is broken inside our
  engine alone; a batch never leaves the JVM.
- **Spark's operators** read by `getInt(row)`: any address is allowed on x86-64 and AArch64, as
  `Platform.unaligned()` says; if it says no, 860b is off.

### 3.4 What is deliberately unchanged

How chunks are fetched. The codecs. Pages that parquet-java checks or decrypts. Codes stay unpacked
into the cache: in registers is row 862's. No configuration, no op count.

## 4. Files

- a: changed: `VarkaPageCodecs`, `PageBuffer`, `VarkaScanMemory`, `VarkaColumnReader`,
  `VarkaParquetReader`. New: `J/benchmark/VarkaStoredPagesBenchmark.java`, the count.
- b: changed: `VarkaScanMemory`, `VarkaScanVectors`, `VarkaColumnReader`, `VarkaParquetReader`.

Hand-kept lists: none in part a but the comment on `PageBuffer` in `sql/varka/MAP.md`, if it has
one; b: `docs/sql-varka.md`, one sentence on batch sizes.

## 5. Tests, and what each is for

860a:

1. `VarkaPageCodecsSuite.storedPagesAreViews`: each codec, page versions 1 and 2, with bytes that
   shrink and that do not, of 100, 65,536 and 65,537 bytes. The number of views is what 2.3 and 2.4
   say, and the bytes equal parquet-java's. *Fails if a page of two literals is taken for one.*
2. `...aBrokenLiteral`: each of the first ten bytes replaced by 0, 1, 127, 255, and the page cut at
   each length: the codec's own error or the right bytes, never a view past the page.
3. `...aPageOnThePiecesEdge`: `parquet.read.allocation.size` of 1,000 bytes, so that pages cross
   pieces and end at their ends; run in a child JVM with Arrow's bounds checks on. *Fails if the 64
   bytes are not there.*
4. `VarkaParquetTypesSuite.typeByEncoding` once more over uncompressed files, whose pages start at
   odd addresses: the writer is given a first column of one `BOOLEAN` page of odd length. The test
   asserts views over 0 and one address that is no multiple of 4.
5. `VarkaParquetMemorySuite` with views; `...aStoreClosedTooEarly`: many row groups, a late column
   that is read last in each, with the check of 3.1 on.
6. `...blocks`: `BLOCK_ROWS` set by a hook to 64, 128 and a whole batch: same answers on test 8 of
   row 855, page sizes that are no multiple of it, and rows left out in the middle of a block.

860b, `VarkaPageVectorSuite`:

7. `pointsAtThePage`: `REQUIRED` and `OPTIONAL` without nulls, each type; the vector's address lies
   in the chunk. With one null in a batch: this batch is copied, the next is not.
8. `theLastBatchOfARowGroup`: take it, and let the test close the row group's store through the
   reader's package-private `closeRowGroup()`, which the next call would do first; then read the
   values: right. *Fails if the slice is not retained.* After the next batch is asked for the chunk
   is no longer charged. *Fails if it is retained twice.*
9. `everyAlignment`: Varka's kernels for each type and node family of 855's test queries over
   vectors at addresses 0 to 7 modulo 8.
10. `pagesOfDifferentLengths`: columns whose pages do not end together: no batch under 4,096 rows
    but at a row group's end, right answers.
11. `withAFilterInTheScan`: row 857 on: no such vector in a filter's column; the page's bytes are
    unchanged after the query. *Fails if packing writes into the page.*

## 6. The measurement

**Step 0 of 860a, the count.** `VarkaStoredPagesBenchmark`, a benchmark class so that the workflow
can run it, though it times nothing; over `ParquetFileReader`: for each file of row 853, column and
codec, the pages and bytes that are uncompressed, one literal, or neither. It makes the files by
`VarkaParquetFiles` and is dispatched by the command of `VARKA-855.md` section 6 with `-f
class="VarkaStoredPagesBenchmark"`; its results file is committed like any other. *Rule*:
`wholeLiteral` is built for a codec if at least 5% of the bytes of data pages, summed over the
columns of any one of the three tables, are in one-literal pages. Else it is left out, section 9
gives the share, and test 1 loses those cases. Views for uncompressed pages are built in any case.

**Blocks.** `VarkaParquetWideBenchmark`, the arm `varka` with `BLOCK_ROWS` of 1,024, 4,096, 16,384
and a whole batch, given by a system property that is removed afterwards; Snappy and uncompressed;
both widths. *Rule*: the smallest size whose sum over all cases is within 1% of the best at each
width; the larger one of the two widths. If "a whole batch" is within 1% of the best at both widths,
no blocks are built, and 3.2 is dropped.

**Views** merge if the uncompressed files get faster and no Snappy case is slower by over 3%.

**The gate of 860b** is two timings, both made in 860a, with no profiler. *T*: nanoseconds a row of
the one-column query, arm `varka`, on `d_any` and on `l_up` of `wide`, uncompressed `REQUIRED`, from
the dispatch above. *C*: nanoseconds a row of the copy alone, from a new line of
`VarkaScanBatchBenchmark` (855a), "plain copy, 8 bytes", as both columns have 8: `PlainValues.read`
over pages of 20,000 values, one after another through 64 MB so that they are not in the cache, into
one reused vector of a batch. Both on the same CPU model. *C* is an upper bound of what 860b saves,
since a kernel that reads the page itself must fetch it into the cache too. *Rule*: built if `C / T`
is at least 0.1 on either column at either width. Else 860b is not built, and its row text says so.
After building: it merges if both columns gain at least 5%, and no query of row 853 loses over 3%,
as batches get shorter.

### 6.1 Predictions, registered before the run

1. Views take uncompressed dictionary columns up by under a tenth: their pages are small.
2. No one-literal page among prices; some among codes of nearly unique `INT` columns. Under 5% for
   Snappy as a whole.
3. Blocks matter for 8-byte columns with nulls at batches of 65,536 rows and nowhere else.
4. 860b passes its gate on uncompressed files, which few users have. It helps no Snappy file.

## 7. Risks

1. *Memory read after it is freed*, the one real risk here: tests 5 and 8 and the check in 3.1.
2. *A row group's memory is held longer* by 860b, by one batch. It is charged as before.
3. *More small batches* by 860b: the limit of 4,096 rows, and the rule above.

## 8. Sequencing

| part | what | lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 860a | stored pages in place, blocks | 670 | 857b, 855f, 856a, 853b | 858, 859 |
| 860b | vectors over the page, if it pays | 520 | 860a, 859a | 858 |

857b is first as it changes the walk of `VarkaColumnReader` and who closes a store. 858a reads codes
by the same blocks: whoever comes second puts `readCodes` into the loop of 3.2.

### 8.1 Part 860a: pages in place, and blocks

**Title:** `[VARKA-860] Decode stored pages where they lie, in cache-sized blocks`
**Branch:** `varka-860a-pages-in-place`, from `master` after 857b, 855f, 856a and 853b merged
**Size:** about 670 counted lines: 250 of main, 420 of tests, the count and the line of the copy.

1. `VarkaStoredPagesBenchmark`, dispatch, the rule, the results file.
2. `view`, the 64 bytes, `load`; tests 1 to 5. Then the blocks with test 6.
3. The line "plain copy"; the dispatch for blocks and for the gate of 860b, with
   `VarkaScanBatchBenchmark` among its classes; section 9 has all four answers.

### 8.2 Part 860b: vectors over the page

**Title:** `[VARKA-860] Hand on plain values without copying them`
**Branch:** `varka-860b-page-vectors`, from `master` after 860a and 859a merged
**Size:** about 520 counted lines: 220 of main, 300 of tests.

1. The gate's answer in section 9 of this plan says "build". If not, there is nothing to do.
2. `sliceOf` with test 8 first; the reader; batch ends; tests 7 and 9 to 11; dispatch; section 9.

## 9. Outcome

Not started.
