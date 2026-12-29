# VARKA-861: Trial: our own Snappy decompressor

Code was read at `c3c43cdb081`; every `file:line` is of that commit. Short names: `D` is the new
package `parquet` under
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka` (row 855), `DT`
is the same package under `sql/catalyst/src/test/java`, and `J` is
`sql/core/src/test/java/org/apache/spark/sql/execution`. Rows 853, 855, 857 and 860 are plans, not
code: before a part starts, look up each name taken from them and follow the code where it differs.

**The likeliest answer is no** (section 2). The plan is made so that a no costs two pull requests
and leaves results in the tree, and no code.

## 1. Where this came from

Milestone row I (`PLAN.md` 2.7). The owner's idea is not only to replace the native library. A
decompressor of our own could keep values in registers and fuse its step with the steps after it. On
an EPYC 7763 Snappy took 12.525 ns a row on prices
(`sql/varka/spikes/parquet-scan/results/codec.txt`), and all steps after it together 0.6 to 1.3 ns,
the sum included (`hard.txt` there, no nulls). So this step is where the time is.

## 2. The admission check, done

1. **What can be fused.** Not registers: a piece of a Snappy page copies bytes written up to 64 KB
   earlier, so the output must be in memory, and pieces do not line up with values (`PLAN.md` 2.7).
   What is left is the cache: decompress 32 KB, run the next steps on it, go on. A native library
   does a page in one call and cannot stop half way. One page kind does fuse in registers, the page
   that is one literal (at most 65,536 bytes, where Snappy cuts its input), and 860a has it without
   a decompressor, if its count says that there are enough of them.
2. **A prototype lost on the CPU that counts.** `own-decoders.txt` has GB/s for four columns. With
   an equal number of bytes of each column, the time against the native library (medians of the
   starts, computed for this plan):

   | CPU | 32-byte copies (`Fast2`) | native |
   | :--- | ---: | ---: |
   | EPYC 7763, 256 bits | 1.17 | 1 |
   | Xeon 8370C, 512 bits | 1.47 | 1 |
   | EPYC 9V45, 512 bits | 0.95 | 1 |

   On the two EPYCs text and most prices lose, and sorted numbers win. Real files have another mix,
   which is what the trial measures.
3. **What blocks can win back** is one trip of the page through a cache further out. By default a
   page has at most 1 MB. Not measured; the trial has it in both arms (3.3).
4. **Starts differ.** The 16-byte form ran at 0.75, 0.54 and 0.70 GB/s in three starts on the 7763.
   The cause was not looked for; C2 may compile it in more than one way. So the best start proves
   nothing, and the rule asks for every start.
5. **Reusing answers has a small ceiling.** It saves the filter's own time for the values that are
   copied, under 1.3 ns a row, beside about ten times that for decompressing them (section 1). So it
   is about a tenth at most, even if every value were a copy. The count needs a high mark (3.2).
6. **Licence.** The prototype `~/varka-ops/scratch/m12-snappy/Fast3.java` names no source. Two of
   its ideas, a table by the tag byte and a byte shuffle for near repeats, are also in Google's
   `snappy.cc` (BSD, 2005). Ideas need no notice and copied code does. *Rule*: the builder writes
   from this plan and from the public format description, and does not open `snappy.cc`. The class
   comment says that `snappy.cc` uses the same two ideas. Then no licence file is added.
7. **128 bits.** The prototype uses 256-bit vectors and was not run to the end on Arm. No arm is
   made for 128 bits: there the native library stays, whatever the verdict.

**What needs a run**: the count of 3.2, then the trial of 3.3.

## 3. The design

### 3.1 Raw pages for a benchmark (861a)

`J/benchmark/VarkaRawPages.java`: `static void each(Path file, Visitor visitor)`, with
`Visitor.page(ColumnDescriptor column, DataPage page, byte[] stored, int size, boolean dictionary)`.
It opens `ParquetFileReader` with `ParquetReadOptions.builder().withCodecFactory(f)`, where `f`
wraps `HadoopCodecs.newFactory(conf, 0)`: its decompressor copies the stored bytes, notes the size,
and then gives what the real one gives. If row 860a is merged and its `VarkaStoredPagesBenchmark`
has such a method already, use that one and write none.

### 3.2 The count (861a)

`J/benchmark/VarkaSnappyPiecesBenchmark.java`, a benchmark class so that the workflow can run it. It
times nothing. It walks the tags of each Snappy page of the files `lineitem`, `trips` and `wide` of
row 853, as made and sorted, version 1, and prints for each column:

- pages, stored and full bytes; the share of output bytes from literals, from copies nearer than 32
  bytes, and from other copies; the mean length of a piece;
- **the share of values that copies cover whole.** The unit `u` is the value's width in a `PLAIN`
  page of a fixed-width type, and `w` bytes (eight codes) in a page of `w`-bit codes. The levels in
  front are skipped by their length field. A copy of `n` bytes to place `p` from distance `d` counts
  if `d % u = 0`, and it covers the units that lie wholly in `[p, p + n)`. **Copies that follow each
  other with the same distance are joined first**, and `n` is their sum: a copy has at most 64
  bytes, so Snappy cuts a long match into pieces that end inside a value. The mean length above is
  of the pieces as stored. Run headers among codes are not told apart, so for codes the share is an
  upper bound, and the output says so.

*Rule for reusing answers*: the idea goes on only if the share is at least 50% for a column that a
filter of the six queries, Q-wide or Q-point reads. Else it stops, for good, and section 9 has the
table. If it goes on **and** 861b says yes, the lead plans it as a row of its own with these
numbers. It cannot come before the decoder, as only a decoder of ours can tell what it copied.

### 3.3 The decoder (861b)

`D/SnappyDecoder.java`, in the main tree of the pull request; on a no it goes before the merge.

    public final class SnappyDecoder {
      public static final int SLACK = 64;
      /** Reads the length in front; it must be outSize. */
      public void start(long from, int size, long to, int outSize)
      /** Decodes until at least min(target, outSize) bytes are ready; returns how many are. */
      public int decodeUntil(int target)
    }

- **Bounds by Java.** `start` makes two segments, `in` of exactly `size` bytes and `out` of `outSize
  + SLACK`, by `MemorySegment.ofAddress(a).reinterpret(n)`. Every load and store of both loops goes
  through these two, never through a segment over all memory, as the prototype did. That is what
  "with Java's bounds checks" of `PLAN.md` 2.7 means here. `PageBuffer` of row 855 has the 64 bytes
  behind the page.
- **The table**, `long[256]` by tag byte: the length (1 to 64), the bytes after the tag (0, 1, 2 or
  4), whether it is a literal, whether it is slow (a literal over 60 bytes), and the high three bits
  of an 11-bit offset.
- **The fast loop** runs while 80 bytes or more are left in `in` and in the page. One round: load
  the tag, its entry and four bytes; compute the length, and the offset by mask. Then:
  - leave the loop if the entry is slow, the offset is 0, or it points before the page's start;
  - a literal, or a copy from 32 bytes or more: copy 32 bytes, and 32 more if the length is over 32;
  - a nearer copy: load 32 bytes at the source, `rearrange` them by a shuffle for this offset, whose
    lane `i` is `i % offset`, and store; if the length is over 32, a second shuffle with
    `(i + 32) % offset`. Both sets of 32 shuffles are static.
- **The slow piece**, plain Java, one piece: any length of literal (1 to 4 length bytes, read as
  unsigned), any offset. It copies exactly the length, and byte by byte when it overlaps. Then back
  to the fast loop.
- **What is refused**, each with `PageFormatException`: a length in front that is not `outSize`, or
  has over five bytes; a piece cut off; offset 0; an offset before the page's start; a piece past
  `outSize`; bytes left in `in` when the page is full; an end before it is full. An
  `IndexOutOfBoundsException` never leaves the class: if one is thrown, a check is missing.
- State between calls: the two places and nothing else. Locals inside.

### 3.4 The trial (861b)

`J/benchmark/VarkaSnappyTrialBenchmark.java`, by the rule of `PLAN.md` 6.1 and its class. One
**start** loads the stored pages of the files of 3.2, column by column, into memory outside the
heap. All arms run over the same pages, in one thread:

| arm | what |
| :--- | :--- |
| `native` | `Snappy.uncompress(ByteBuffer, ByteBuffer)` a page, then the touch |
| `ours` | `decodeUntil` in steps of 32 KB, the touch of what is new after each |

The **touch** stands for the next step of a scan: it folds all whole 8-byte words by XOR with
`LongVector`, 32 KB at a time. So the gain of blocks is in the numbers, and rows 855 to 860 need not
be merged. Both arms are also run without the touch, as a record. The folds of the two arms must be
equal, or the class fails: they are what the two arms return (3.8).

**The pass mark** of `PLAN.md` 2.7: `ours` **is faster** than `native` by the rule of `PLAN.md` 6.1.
The one case is the sum over all columns and files, with the touch; `N` is taken over the same sum.
The 7763 runs first, and if it says no the 9V45 is not needed.

A third CPU is recorded and does not decide: a Xeon with 512 bits. If `ours` loses there, by the
same rule, after a yes, the lead shows the owner both numbers before 861c, since a user cannot
choose by CPU.

**On a no**, before the merge: delete `SnappyDecoder`, its suite and the trial benchmark. The pull
request merges the results file, section 9 with the commit that held the code, and the row's text.
No switch, no option and no class stay. `VarkaRawPages` and the count stay, as row 860 has the same
use. The code can be had from the pull request's commit for the decision of 3.6.

### 3.5 In the reader, on a yes (861c)

- `VarkaPageCodecs` (row 855): for `SNAPPY`, if `useOwn()`, `load` calls `start` and keeps the
  decoder with the `PageBuffer`. `PageBuffer` gets `void ensure(int bytes)`, which calls
  `decodeUntil`; for every other page it does nothing. A `PageFormatException` becomes the error of
  row 855, "could not read the next page in col ...".
- `VarkaColumnReader` calls `ensure` before each block of row 860, with the block's end, for `PLAIN`
  pages of fixed-width types without nulls. For every other page it calls `ensure(size)` once, right
  after `load`. If row 860 dropped its blocks, all pages take the second way.
- `useOwn()`: the switch is on, the preferred byte vector has 256 bits or more, and the decoder is
  compiled. For the last, the first Snappy page of a JVM starts one daemon thread, which decodes a
  built-in page as many times as section 9 says the trial needed, and then sets a flag. Until then
  the native library serves.
- **Switch**: `spark.sql.codegen.varka.parquet.ownSnappy.enabled`, internal, true.
- *It merges* by the rule of `PLAN.md` 6.1, arms the switch off and on, over the Snappy files as
  made: q6 and the sum of the one-column queries of `wide` are faster, and no single column loses.
  Else it is not merged and 861b's "on a no" is done in its place.

### 3.6 The numbers for giving the decoders away (861d)

`PLAN.md` 2.7 asks for them before the owner decides at the end of the milestone, and no other row
has them. Whatever 861b said, one pull request **that merges results alone**:

- It holds the three decoders: Snappy from 861b's commit; LZ4 from
  `~/varka-ops/scratch/m12-lz4/Lz2.java`; Zstd from `~/varka-ops/scratch/m12-zstd/FastZstd.java`,
  whose README says how it was built and fuzzed. If they are gone, stop and tell the lead.
  `FastZstd` is partly derived from `aircompressor` 2.0.3 (Apache 2.0) and keeps its header; the
  README also names shapes from Zstandard's C code (BSD).
- It adds the newest `aircompressor` of Maven Central on the day as a test dependency and writes
  version and date into the results.
- *Times*: the pages of 3.2 for each codec; arms native, ours, `aircompressor` as it comes, and the
  same with its `Unsafe` use off, if it has such a way. Starts, order and CPUs by `PLAN.md` 6.1; the
  ratios are recorded and decide nothing.
- *Damaged pages*: test 5 of section 5 for each codec and for `aircompressor`.
- Before the merge everything but `m12/results/VARKA-861-decoders.txt` goes. Nobody outside is
  contacted, and nothing is offered: that is the owner's step.

### 3.7 What is deliberately unchanged

LZ4 and Zstd in the reader stay native. Which codec Spark writes stays Spark's. One-literal pages
are row 860's. No kernel changes, so no op counts are registered.

### 3.8 The class for trials (861a)

`J/benchmark/VarkaTrialRuns.java` measures by the rule of `PLAN.md` 6.1. Rows 861 to 863, 865, 867
and 868 use it. It holds the two types that a trial is written with:

    public interface Trial {
      /** Called once, in the parent, before any start: writes the files that all starts read. */
      default void prepare(Path dir) throws Exception {}
      /** Called once in each start: opens what is needed and gives the cases, in a fixed order. */
      List<Case> cases(Path dir) throws Exception;
    }

    /** saves: the mark g of PLAN.md 6.1, 0.03 for "is faster". */
    public record Case(String name, double saves, Callable<?> base, Callable<?> now) {}

    public static void main(String[] args, Trial trial) throws Exception

A trial is a class of its own, named `...Benchmark` so that the workflow finds it, with a
no-argument constructor and one line in its `static void main(String[] args)`:
`VarkaTrialRuns.main(args, new ThisBenchmark())`. It extends no benchmark base.

- **Parent and start.** Without arguments `main` is the parent: it makes `dir`, calls `prepare`, and
  starts the trial's own class with `--start`, `dir` and the names of the cases to run. With
  `--start` it is one start. The child gets `RuntimeMXBean.getInputArguments()`, so also
  `-XX:MaxVectorSize`, every `-D` and the heap; `prepare` must therefore stop its Spark session.
  `VarkaWarmupDirectiveBenchmark`, in the same package, has both methods to copy: `child`, and
  `childClassPath`, needed since under `spark-submit` the test jars are not in `java.class.path`.
  Both processes call `VarkaBenchmarkBase.setProductionDefaults()` first.
- **Warming up is the class's work**, not the trial's: before the first timing it runs both arms of
  all cases by turns, until 20 seconds are over and each arm ran five times. Then the 12 rounds of
  one case after the other. A `call` is the unit that is timed; an arm that is too short repeats its
  work inside.
- **The class compares the answers**, outside the timed part: every `call` of both arms of a case,
  the untimed ones too, must return an equal value (`Objects.equals`). So an arm returns a fold, a
  count or a list of rows in a fixed order, never an array. Where the arms answer different
  questions by design, both return null, which is equal. Else the start fails and names the case.
- **More than two arms** are more cases, each against its own `base`. A case that decides nothing
  has 0.03, and its plan says that its verdict is not used. A case that cannot run at all is left
  out of the list by the trial, which prints it.
- **The noise is a case's, not a start's**: a start counts for the cases whose `N` is at most 0.05.
  While a case has under five that count and under three that do not, another start runs with those
  cases alone.
- **The output**, on the console and, if `SPARK_GENERATE_BENCHMARK_FILES` is 1, in
  `benchmarks/<class>-jdk25-results.txt` under `Benchmarks.currentProjectRoot()`. What the trial
  itself prints in `prepare` and in the first start comes first, then one line for each start of
  each case, then one for each case, with the name last as it may hold spaces:

      start <k> base <ms> new <ms> r <0.0000> N <0.0000> case <name>
      verdict <word> saves <g> starts <how many counted> case <name>

  Times are medians. **A name** is the query or column, then what is varied: `q6 snappy`. It is
  unique in its trial and has no line break, else the start fails.
- **The verdict** is computed from `r` and `N` as printed, for the CPU of this run: `yes` (saves
  `saves` in each start that counts), `loses` (by 6.1, in all starts that count but one), `noisy`
  (three starts did not count), else `no`. A mark holds if both CPUs' files say `yes`.
- **To a script** the verdict is that line and never the exit code. `main` returns normally whatever
  the verdicts are, so that a no still leaves its results. It throws, and the job fails, only if a
  child fails: an arm threw, the answers differ, or two cases have one name.

## 4. Files

| file | part |
|---|---|
| `J/benchmark/VarkaRawPages.java`, `VarkaSnappyPiecesBenchmark.java` (new) | a |
| `J/VarkaSnappyPiecesSuite.java` (new) | a |
| `J/benchmark/VarkaTrialRuns.java`, `VarkaTrialRunsSuite.java` (new; stay) | a |
| `D/SnappyDecoder.java`, `DT/SnappyDecoderSuite.java` (new; gone on a no) | b |
| `J/benchmark/VarkaSnappyTrialBenchmark.java` (new; gone on a no) | b |
| `VarkaPageCodecs`, `PageBuffer`, `VarkaColumnReader`, `SQLConf` (changed) | c |
| `sql/varka/plans/m12/results/VARKA-861-decoders.txt` (new) | d |
| `sql/core/benchmarks/VarkaSnappy*` results; section 9 | a, b |

Hand-kept lists: `sql/varka/MAP.md` (a, and c on a yes); `docs/sql-varka.md`, the reader's section
(c); `SparkConfigBindingPolicySuite` (c). If row 855b is not merged, 861b makes `D` and
`PageFormatException(String)` itself, as `VARKA-855.md` has it; on a no both go again, unless 855b
came meanwhile.

## 5. Tests, and what each is for

861a, `VarkaSnappyPiecesSuite`, over streams written by hand, tag by tag, since what
`Snappy.compress` writes is its own choice. `u` is 8. The counts were worked out for this plan:

| stream | units covered whole |
| :--- | ---: |
| `aPeriod`: a literal of 40 bytes, then 26 copies of 60 bytes from distance 40 | 195 |
| `behindAnOddByte`: a literal of 41, the same copies; values begin at byte 1 | 195 |
| `aDistanceThatDoesNotFit`: a literal of 44, 26 copies of 60 from distance 44 | 0 |
| `twoDistances`: a literal of 80, a copy of 60 from 40, one of 60 from 80 | 14 |
| `aLiteralBetween`: a literal of 40, a copy of 60, a literal of 4, a copy of 56, from 40 | 14 |

*Fails if* neighbours are not joined (the first gives 182), if copies of two distances are joined
(the fourth gives 15), if the place of the values is not used, or if partly covered values count.
One more test reads a page that `Snappy.compress` made and requires that the pieces add up to its
full size.

`VarkaTrialRunsSuite`, in the class's package, since it calls the parts of the class with other
numbers of starts, seconds and rounds:

1. `verdicts`, over planted `r` and `N`: a start that misses by 0.001 is a `no`; an `N` of 0.02
   lifts the mark to 0.04; a loss in three starts of five is a `no`, in four `loses`.
2. `aNoisyCaseAlone`, over a planted source of starts: of two cases one has `N` 0.06 in the second
   start. A sixth start is asked for that case alone. With three such starts it is `noisy`, and the
   other case keeps its verdict. *Fails if one noisy case throws away the start of all.*
3. `answers`: arms that return 1 and 2, or 1 and null, fail and name the case; null and null pass;
   an arm whose answer changes only in its last timed call fails.
4. `aChild`: a small trial in the suite, two starts of one second in real child JVMs. `prepare` ran
   once and its file is read by both; a `-D` of the parent arrives; the printed lines are parsed
   back; a name with spaces comes back whole; a trial whose verdict is `loses` returns normally, and
   one whose arm throws makes `main` throw.

861b, `SnappyDecoderSuite`. The oracle is the native library, or, for streams made by hand, a plain
decoder in the suite that writes byte by byte. A small writer of pieces makes the streams: literals
with 0 to 4 length bytes, copies with 1, 2 and 4 offset bytes.

1. `roundTrip`: pages from `Snappy.compress`, sizes 0 to 300, 65,535 to 65,537 and 1 MB; random,
   zero, text, and periods 1 to 70. By `decodeUntil` with targets of 1 byte more each time, 32 KB,
   and all at once. *Fails if state is lost between calls.*
2. `overlaps`: every offset 1 to 80 by every length 1 to 64, in the fast loop and in the last 80
   bytes. *Fails for a wrong shuffle, and for a copy of 32 bytes from an offset below 32.*
3. `cutInput`: valid pages cut at every length are all refused by `PageFormatException`. Since `in`
   has exactly the bytes given, reading past them would show as another exception. *Fails without
   the check of what is left.*
4. `eachRefusal`: one stream for each point of 3.3's list, among them offset 0, an offset one byte
   before the start, one of 4 bytes over 2^31, a literal of 2^32 bytes, a length in front one too
   small and one too large, and a spare byte at the end. Each stands once where the fast loop meets
   it, with 200 bytes behind it, and once at the end.
5. `damaged`: 100,000 pages with 1 to 8 random bytes changed, seeded. Our decoder and
   `Snappy.uncompress` both refuse, or both give the same bytes. The bytes behind `SLACK` are never
   changed.
6. `widths`: tests 1 to 4 once more in a child JVM with `-XX:MaxVectorSize=32`, by
   `VarkaChildJvm.run`.

*Planted once, by hand, and noted in the pull request*: without the check of an offset before the
start, tests 4 and 5 fail; without the check past `outSize`, 4 and 5 fail.

861c: `VarkaBrokenPagesSuite` of row 855 with the switch on; `VarkaScanFilterSuite` with it on, for
pages read in part. A count of pages decoded by ours over 0 in each, with the warm-up flag set by a
test hook. *Fails if the native library served all of them.*

## 6. The measurement

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f class="VarkaSnappyTrialBenchmark" \
      -f extra-java-options="--add-modules jdk.incubator.vector"

861a: the same with `-f class="VarkaSnappyPiecesBenchmark"` and no `expected-cpu`. 861b: as above,
then with `-f expected-cpu="AMD EPYC 9V45"`. The retry on another CPU is the workflow's own
(`dev/varka_bench_cpu_retry.py`).

### 6.1 Predictions, registered before the run

1. The share of values covered whole is 0% for prices and quantities as made, under 30% for all
   filter columns, and over 50% only for `trips` sorted by `pickup_datetime`, if anywhere. Reusing
   answers stops.
2. On the 7763 `r` is between 1.05 and 1.25, a no. On the 9V45 it would be 0.9 to 1.0.
3. The touch in blocks wins back under 3% of the page's time.

## 7. Risks

- **Noise says yes.** The rule of `PLAN.md` 6.1 has five starts, two CPUs and a margin that grows
  with the runner's own spread, and all of them must hold. It leans to no on purpose: a no costs
  nothing.
- **A hostile page.** The segments refuse a wrong address in the worst case. Test 5 is the wide net,
  and row 867 damages whole files.
- **C2 compiles another shape in the reader** than in the trial. So 861c has its own gate.
- **Half of it stays.** The list of what goes on a no is in 3.4, and the reviewer checks it by
  `git diff --stat` against `master`.

## 8. Sequencing

| part | what | lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 861a | the count, and the class for trials | 660 | 853b | all |
| 861b | the decoder and the trial | 860 in review; under 60 merged on a no | 861a | all |
| 861c | in the reader, on a yes | 420 | 861b, 860a | none of 858, 860 |
| 861d | the numbers for the decision | 900 in review, results merged | 861b | 868 |

### 8.1 Part 861a

**Title:** `[VARKA-861] Count what Snappy's copies cover in the baseline's files`
**Branch:** `varka-861a-snappy-pieces`, from `master` after 853b merged
**Size:** about 660 counted lines: 410 of benchmark, 250 of tests.

1. `git ls-files | grep VarkaParquetFiles` prints one file; else 853a is not merged: stop.
2. `VarkaTrialRuns` (3.8) with its suite; `VarkaRawPages`, the walk, its suite; dispatch; results,
   the rule's answer in section 9.

### 8.2 Part 861b

**Title:** `[VARKA-861] Measure our own Snappy decoder against the native library`
**Branch:** `varka-861b-snappy-trial`, from `master` after 861a merged
**Size:** about 860 counted lines: 280 of decoder, 330 of tests, 250 of benchmark.

1. The suite's plain decoder and piece writer first, then `SnappyDecoder`, tests 1 to 6.
2. The trial; dispatch on the 7763; if yes, on the 9V45; then the Xeon as a record.
3. The verdict by 3.4 into section 9. On a no, delete by 3.4's list, dispatch nothing more.

### 8.3 Part 861c, only on a yes

**Title:** `[VARKA-861] Decompress Snappy pages in blocks with our own decoder`
**Branch:** `varka-861c-own-snappy`, from `master` after 861b and 860a merged
**Size:** about 420 counted lines: 190 of main, 230 of tests.

1. `ensure`, the reader's two ways, the warm-up, the switch; then the tests, then the two arms.

### 8.4 Part 861d

**Title:** `[VARKA-861] Record three decoders against native libraries and aircompressor`
**Branch:** `varka-861d-decoder-numbers`, from `master` after 861b merged
**Size:** about 900 counted lines in review; the results and section 9 are merged.

1. The decoders and the arms; dispatch on both CPUs; the damaged pages.
2. The results file; then delete the rest, and tell the lead that the decision has its numbers.

## 9. Outcome

Not started.
