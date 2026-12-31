# VARKA-862: Trial: one generated loop

Code was read at `c3c43cdb081`; every `file:line` is of that commit. Short names: `CV` is
`sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen/varka`, `D` is its new
package `parquet` (row 855), and `J` is
`sql/core/src/test/java/org/apache/spark/sql/execution`. Rows 853 to 860, milestone 10's 815 and
817, and milestone 11's 848 and 850 are plans, not code: before a part starts, look up each name
taken from them and follow the code where it differs.

**The likeliest answer is no**, at the first step, which times what is left to fuse (3.1), or at the
second, which times a loop. The plan
goes from the cheapest question to the dearest, and a no at any step leaves results and no code.

## 1. Where this came from

Milestone row J (`PLAN.md` 2.6). The finished reader of rows 855 to 860 unpacks codes into memory,
filters them, and sums. The boldest form is one loop from the packed bytes to the sum, with no batch
between. The spike timed such a loop against the best form with a batch
(`sql/varka/spikes/parquet-scan/results/hard.txt`): at 512 bits it won all cells but one, and on the
EPYC 7763 it lost four of six. The milestone's rule: it goes on only if it takes at least 10% off a
whole query on real compressed files, in each of five starts.

## 2. The admission check, done

1. **The query is q6.** Of row 853's queries it is the one with the loop's shape: a filter on three
   columns and one sum, no key. Its sum is of decimals and so exact, in any order. The spike summed
   `DOUBLE`s across lanes, which Spark's row order forbids (`m10/PLAN.md` 2.3), so it says nothing
   about T2, and queries with keys end in a table and not in a loop.
2. **How its columns are stored.** `l_shipdate`, `l_discount` and `l_quantity` have at most 2,526,
   11 and 50 values, so codes of 12, 4 and 6 bits. `l_extendedprice` has more values than a
   dictionary page of 1 MB holds, so it ends as plain 8-byte values. Read from the generator's rules
   (`VARKA-813.md` 3.2), not from a file; 862a's step 1 checks it.
3. **There is little left to fuse.** On prices Snappy alone took 12.525 ns a row on the 7763 and
   7.837 on a Xeon 6975P-C (`codec.txt` beside `hard.txt`). In the spike everything after
   decompression took 0.604 ns on the 7763 with a batch and 0.699 in one loop. If q6 is like that, a
   loop that took no time at all would save under a tenth. With LZ4, 2.818 ns, it could save more.
   So the first step measures this share, before any loop is written.
4. **`DOUBLE`, nulls and pages that do not align** cost the loop more than the spike shows: its
   columns had one page border and one null pattern. A no is therefore not made more likely by a
   trial that uses the easy case; a yes has to be confirmed by the emitted form (3.4).
5. **The seams for a yes exist in plans only**: the packed form with its node that unpacks inside
   the loop (850e, `VarkaFormVector.packed`, `UNPACK`), a kernel whose output is the folded state
   (`VARKA-815.md` 3.2, "the seam for an in-kernel fold"), and the cap of four kernels a projection
   (`VarkaKernelSet`, 848). If milestone 11's gate says no, 850e is not built. The trial needs none
   of them.

**What needs a run**: 3.1, then 3.2.

## 3. The design

### 3.1 Step one: the share that a loop could touch (862a)

`J/benchmark/VarkaLoopCeilingBenchmark.java`, over `lineitem` as made, `OPTIONAL`, page version 1,
in the codecs `snappy`, `lz4_raw`, `zstd` and `uncompressed`. Two arms, in one JVM, by turns, each
as a Spark job over one partition whose plan is made before the timer:

- `whole`: q6 with the arm `varka`, everything of rows 855 to 860 on;
- `pages`: the same four columns by `ParquetFileReader` and `VarkaPageCodecs`: every page is fetched
  and given to `load`, and nothing is decoded.

The class requires that `whole` passed over no page (`numPagesSkipped` is 0) and that nothing was
bridged; else the two arms do not read the same bytes and it fails. It also requires that no batch
took the row path while a kernel warmed (`numWarmupBatches` is 0): a cold kernel would make `whole`
too slow and the share too large. An arm is not told which call is timed, so `cases` runs `whole`
until the count is 0, and from then on every call requires it. Both arms return null, as `pages` has
no answer to compare (`VARKA-861.md` 3.8). It prints the encodings of each
column.

*The ceiling.* Let `s = (whole - pages) / whole`. A loop has to load the pages too, so if it took no
time at all it would take `s` off the query, and no loop can take more. The spike's factors are not
used: they are of one loop over one column and bound nothing.

*Rule*, by `PLAN.md` 6.1 with `base = whole` and `new = pages`: a width is a **no** if `s + N <
0.10` in each of the five starts on each of its two CPUs in 3.2's table. In every other case, a
mixed one too, 862b is built for that width. Both widths a no: the answer of the row is no. **Snappy
decides**, since Spark writes it by default (`SQLConf.scala:2473`). LZ4 and Zstd are recorded; if
one of them passes and Snappy does not, the answer is still no: the owner chose that on 1 January
2027 (question 7 of `PLAN.md`).

### 3.2 Step two: the loop by hand (862b)

`J/VarkaLoopTrial.java`, test tree, q6 alone. It is not emitted: it is what an emitted loop could be
at best, so a no is final and cheap.

- It reads the row groups' pages as 3.1's arm does. For each column it keeps the page, the place in
  it, and the current stretch: a run of one code, or packed codes up to the next border.
- A **chunk** is the rows up to the nearest border of any of the four columns. In a chunk, by steps
  of 8 rows at both widths, with the codes in 256-bit `INT` vectors and the sums in one `LONG`
  vector of 512 bits or two of 256:
  - for each column of codes: load, shuffle, shift by lane, mask, as `BitUnpack` of row 855 does,
    but **from any bit**. `BitUnpack` starts on a whole byte; a chunk here starts where another
    column had its border, so a column of 13 bits can start at bit 5 of a byte. The shuffle and the
    shifts come from a table by width and start bit, 26 times 8 entries: lane `i` takes the four
    bytes from `(b + i * w) / 8` on and shifts by `(b + i * w) % 8`. With `w` up to 25 and a shift
    up to 7 a value fits in the 32 bits. Eight rows are `w` whole bytes, so `b` stays the same in a
    chunk, and the entry is looked up once a chunk and column. No 32-bit codes are written to
    memory, as `readCodes` of row 858a does. *Not chosen*: ending chunks only where all columns are
    at a whole byte, since columns whose groups of eight are shifted against each other have no such
    row;
  - test: a table from code to 0 or 1, made once a row group by the filter over the dictionary. Up
    to 64 codes it is a byte vector and a `rearrange`, above that an `int[]` and a gather;
  - `l_discount`'s unscaled values from a `long` table, `l_extendedprice` from the page, the product
    in long lanes, blended with 0 where the test failed, added to a long accumulator.
- A run in a column of codes whose test is 0 passes the whole chunk by. The last rows of a chunk go
  through a scalar loop.
- **The sum may not wrap.** The largest price and discount come from the row group's statistics;
  `rows * price * discount` must be under 2^63, else the trial throws. A row group's sum goes into a
  `BigInteger`. Definition levels must be one run of ones a page, else it throws.
- The answer must equal Spark's q6, or the class fails: both arms return it.

`J/benchmark/VarkaLoopTrialBenchmark.java`: arms `whole` of 3.1 and `loop`, the same Spark job
around both, on Snappy, LZ4 and Zstd, by the rule and the class of `PLAN.md` 6.1.

*The gate*: with Snappy `loop` **saves 0.10** against `whole`, on both CPUs of a width.

| width | must hold on | then |
| :--- | :--- | :--- |
| 512 bits | the EPYC 9V45, the Xeon 8370C | 3.4 for executors with 512 bits |
| 256 bits | the EPYC 7763; the EPYC 9V45 with `-XX:MaxVectorSize=32` | 3.4 for 256 bits too |

One start that misses is a no for that width. CPUs are fixed here and not chosen after a run. If a
CPU does not come within the workflow's retries on three days, the lead decides about another
before anyone looks at the numbers at hand. A width that failed 3.1 is not run.

### 3.3 On a no

Whether by 3.1 or 3.2: the pull request that found it merges the results file, section 9 and the
row's text. `VarkaLoopCeilingBenchmark`, `VarkaLoopTrial` and its benchmark are deleted before the
merge, or, if 862a merged with a yes, by 862b. No option, node or switch was added, so nothing else
is left. The packed form of milestone 11, if it was built, is not touched. Nothing here
needs it: the trial reads the pages itself (`PLAN.md` 2.6).

### 3.4 On a yes: what is fixed now

The lead then writes the build sheets of 862c, the emitted loop, and 862d, the choice on the
executor, into this file. Their limits are set here, so that a good number does not loosen them:

- **One leaf**, over an input in the form `PACKED`: milestone 11's `UNPACK` (`VARKA-850.md` 3.5). If
  850e was not built but the graph's decoding nodes are there, 862c builds 850e first, by its plan.
  If they are not, after a no at that milestone's gate, 862c adds a leaf of its own,
  `VarkaLeafNodes.PackedCode(ordinal)`, and the vector form `packed` with it. Its lowering is the
  load, shuffle, shift and mask of 3.2. **The bit width and the start bit are data**: shuffle,
  shifts and mask are read from the kernel's arguments, so there is no loop per width. Widths 0 to
  25; a wider one is unpacked into memory first. The scan gives 32-bit codes until then (858a), so
  handing on packed codes is 862c's too.
- **The fold in the kernel**, by the seam of `VARKA-815.md` 3.2: a kernel whose output is the state.
  Only folds whose order is `FREE`. A sum of `DOUBLE` or `FLOAT` never.
- **How many loops.** One more kernel for a query and set of packed columns. It takes a place in
  `VarkaKernelSet` with its cap of four, never the last one, which is kept for the weakest
  assumption. No place: the finished design.
- **How large.** HotSpot does not compile a method over 8,000 bytes at all, and a class file refuses
  one over 65,535. A loop split into methods would hand its values over in memory, and that is what
  it was to avoid. So a loop that is over `methodByteBudget` is not split and not used: the finished
  design runs.
- **Who compiles, and when.** The evaluator in the task emits it when a row group first brings the
  form, through `VarkaShapeCache` (`VarkaEvaluatorBase.java:445`). `VarkaWarmupGate` has it compiled
  on copies, and the finished design serves until C2 is done. No batch waits.
- **The executor chooses.** The width is read where the kernel is emitted, by the process that will
  run it, and never sent from the driver (item 127 of `m10/SCOPE.md`). `EXPLAIN` says "one loop
  where the executor has 512-bit vectors", and a metric `numLoopBatches` says what ran. A test
  plants another width on the executor's side and requires the other choice.
- **Its own gate**: the emitted loop must meet the gate of 3.2 again, and no other query of row 853
  loses, by the same rule.

### 3.5 What is deliberately unchanged

The finished design, all kernels, all options. Codes stay unpacked into memory. No kernel changes,
so no op counts are registered.

## 4. Files

| file | part |
|---|---|
| `J/benchmark/VarkaLoopCeilingBenchmark.java` (new; gone at the end) | a |
| `J/VarkaLoopTrial.java`, `J/VarkaLoopTrialSuite.java` (new; gone at the end) | b |
| `J/benchmark/VarkaLoopTrialBenchmark.java` (new; gone at the end) | b |
| `sql/core/benchmarks/VarkaLoop*` results; section 9 | a, b |

On a yes the two classes of b go with 862c, which has the emitted loop to time in their place.
Hand-kept lists: none on a no.

## 5. Tests, and what each is for

862a: the class's own requirements in 3.1, and `VarkaLoopCeilingSuite`, which goes with it: over a
file of 100,000 rows the arm `pages` loads as many pages as the footer's offset index lists for the
four columns. *Fails if a column or the dictionary-encoded pages were forgotten.*

862b, `VarkaLoopTrialSuite`, against Spark's reader on the same files:

1. `borders`: `lineitem` of 100,000 rows with page sizes that differ from column to column, so that
   every chunk length from 1 to 64 occurs, and with 5,000 dates, 13 bits, so that a chunk starts at
   each of the 8 bits of a byte; the suite counts both and requires each. *Fails if a column is not
   moved on by the chunk's length, or if a chunk is taken to start on a whole byte.*
2. `runs`: files sorted by `l_discount`, and by `l_shipdate`; runs in one, in two and in all columns
   of codes.
3. `widths`: dictionaries of 1, 2, 3, 200 and 5,000 dates, so both forms of the table, and width 0.
4. `noWrap`: statistics with a price near 2^62: it throws. *Fails if the check is missing.*
5. `oneWidthDown`: 1 to 3 in a child JVM with `-XX:MaxVectorSize=32`, by `VarkaChildJvm.run`.

*Planted once, by hand*: a border taken one row late; test 1 must fail.

## 6. The measurement

    gh workflow run benchmark.yml -R vecbricks/varka -f pr=<n> -f jdk=25 \
      -f expected-cpu="AMD EPYC 7763" -f class="VarkaLoopCeilingBenchmark" \
      -f extra-java-options="--add-modules jdk.incubator.vector"

Four runs, by 3.2's table: the 7763 as it is; the 9V45 as it is and once with `-XX:MaxVectorSize=32`
added to the options; and `-f expected-cpu="8370C"`. 862b: the same with `-f
class="VarkaLoopTrialBenchmark"`, for the widths that passed.
Every results file has the width its JVM chose; a run whose width is not the table's does not count.

### 6.1 Predictions, registered before the run

1. With Snappy `s` is between 0.05 and 0.15 on all CPUs, near the mark. So 862b may well be built.
2. With LZ4 `s` is 0.25 to 0.4, and with uncompressed files over 0.6.
3. If 862b is built, the loop takes 2 to 5% off q6 at 512 bits, a no.

## 7. Risks

- **The question is too narrow.** Files that are not compressed, or LZ4, could gain. The record of
  3.1 has them, and the owner can reopen question 7 with numbers.
- **862b is built for nothing.** The bound of 3.1 is what a loop of no cost would save, so a no
  there is safe and a yes says little. That is the price of not refusing a good loop.
- **The finished design is not finished.** If a later part of rows 857 to 860 makes `whole` faster,
  the loop's share shrinks. So 862a waits for the parts that q6 uses.

## 8. Sequencing

| part | what | lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 862a | the share a loop could touch | 260 in review | 857c, 858a, 860a, 861a, 817 | all |
| 862b | the loop by hand, and the gate | 880 in review | 862a with a yes | all |
| 862c, 862d | the emitted loop; the choice | written on a yes | 862b with a yes | |

### 8.1 Part 862a

**Title:** `[VARKA-862] Measure what one loop could take off a Parquet query`
**Branch:** `varka-862a-loop-ceiling`, from `master` after 857c, 858a, 860a, 861a and row 817 merged
**Size:** about 260 counted lines: 190 of benchmark, 70 of tests.

1. Run q6 as `parrow` in a scratch test and read its plan: the filter and the sum are Varka's and no
   file is bridged. If the sum is Spark's, milestone 10's row 817 is not there: stop, tell the lead.
2. The two arms, the requirements, the suite. The four dispatches.
3. The rule's answer into section 9. On a no for both: delete by 3.3, merge, and the row is done.

### 8.2 Part 862b, only on a yes of 862a

**Title:** `[VARKA-862] Time one hand-written loop for q6 against the finished reader`
**Branch:** `varka-862b-loop-trial`, from `master` after 862a merged
**Size:** about 880 counted lines: 450 of loop, 310 of tests, 120 of benchmark.

1. The walk over chunks with a scalar body and tests 1 to 4; then the lanes; then test 5.
2. The benchmark; dispatch for the widths that passed; the gate's table into section 9.
3. On a no, 3.3. On a yes for a width, tell the lead, who writes 862c and 862d by 3.4.

## 9. Outcome

Not started.
