# VARKA-905: The writer, a column of text as an output

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `EJ` is
`sql/core/src/main/java/org/apache/spark/sql/execution`, `UT` is
`sql/api/src/main/scala/org/apache/spark/sql/catalyst/util`. `L` and `LJ` are the folders of the
package `io.github.vecbricks.vechrono` in `src/main/java` and `src/jmh/java` of
`vecbricks/vechrono`. A value is *odd* here if its text is not one that the lanes write; Spark's own
formatter then writes it.

## 1. Where this came from

Row S of `PLAN.md`: its 3.6 has the form of the column, and its section 4 the trial and the stop
that holds rows 906 and 907. It is also the answer to item 66 of `../m10/SCOPE.md`, the
representation of a column of text that Varka writes.

**Done when** the ways to store have been timed and one is chosen; `CAST(d AS STRING)` is written by
a kernel in an output of Varka's projections; Spark's operators and Varka's own read the column; and
the bar of G4 is met at 512 bits, or section 9 says why not and rows 906 and 907 are not built.

## 2. The admission check, done

1. **Every output has a fixed width today.** `VarkaEvaluatorBase.runKernel`
   (`EJ/VarkaEvaluatorBase.java:943`) casts each vector that `VarkaKernelEvaluator.allocateVector`
   makes to a `BaseFixedWidthVector`, and the kernel is given its address. So the kernel must not
   see a text, as `PLAN.md` 3.6 says.
2. **Who reads what the kernels made.** `project` gives a batch to columnar readers, and
   `projectFused` gives the kernels' columns to the row node, `VarkaColumnarToRowExec`, which finds
   them by `PartialVarkaProjection.columnIndex`. Both call `computeFused`. A step at its end serves
   both.
3. **How an entry is served is a sealed type**, `VarkaOutputSpec`, with an exhaustive `switch` at
   each reader: `PartialVarkaProjection`, `VarkaKernelEvaluator.layout`, `VarkaFusionReport` and
   `VarkaPartialDecline`. A new record makes the compiler name them all.
4. **A bare column is never computed**: `classify` (`CG/VarkaExpressionCompiler.java:665`) forwards
   the input's vector, and a projection with no fused entry has no kernel at all. So
   `SELECT CAST(d AS STRING)` has nothing to put a step after. 3.4 settles it.
5. **A scatter of longs cannot do this.** `PLAN.md` 3.6 has it as one of the three ways. In JDK 25
   `LongVector.intoArray` with an index map stores to whole elements of a `long[]`, and no scatter
   goes to a byte address or to a `MemorySegment`. Texts of 10 bytes start at any byte. The third
   way is another one, 3.2: pack by a mask of bytes.
6. **That one needs AVX512_VBMI2.** C2 has an instruction for `ByteVector.compress` on x86 only
   there, and on Arm with SVE. Elsewhere it is Java code, far too slow. The EPYC 9V45 has it, the
   EPYC 7763 has not.
7. **The cast of a date** calls `DateFormatter.format(int)` with the pattern `yyyy-MM-dd`, which is
   `uuuu` with four digits at least, and more with a sign: `+12026-01-01`, `-0001-01-01`. So the
   lanes write the years 0 to 9999 and the others are odd. Under the policy `LEGACY` another
   formatter is used: declined when planned.
8. **Spark reads the column as it stands.** `ArrowColumnVector` has an accessor for a
   `VarCharVector`, which gives a pointer into the buffer and copies nothing. Varka's filter copies
   it by runs after row 898's part d, and row 820 loads its words.
9. **The arithmetic was tried in Python**: 500,000 dates as text, and the column made from them with
   nulls and with odd values of 1 to 299 bytes: 0 differences in the bytes and the offsets. Faults
   planted in it were found: a wrong constant, a null with a length, and the length of an odd text
   cut to a byte (`results/VARKA-904-text-pattern-check.txt`).
10. **The library** has the fields of a day (`CalendarFields`), and writes nothing. Its texts say
    "no formatting".

## 3. The design

### 3.1 From a day to two words

```
day      20816
fields   20 | 26 | 12 | 29        four numbers below 100, 16 bits apart
tens     n * 103 >> 10            for all four at once, 103 n = 64 n + 32 n + 8 n - n
digits   2 0 2 6 1 2 2 9          tens | (n - 10 tens) << 8
words    "2026-12-"  "29"         moved to their places, with the pattern's own bytes
```

Year, month and day come from the library's `CalendarFields`, and the century from `y * 5243 >> 19`,
which is right for 0 to 9999, by trying all. There is no product of 64-bit lanes. The bytes after
the end are 0, because words that serve as a key need it.

### 3.2 From words to the column: the trial

Three ways, in the library's benchmarks, for texts of 10 bytes, at 128, 256 and 512 bits and on Arm:

- **`stores`**: the lanes go to arrays of words, and a loop stores each text with two plain stores,
  which overlap the next text. The next row writes over what was too much.
- **`shuffle`**: the two words of each text lie side by side, and one shuffle of bytes packs the
  texts of two vectors and stores them at once. It needs texts of one width and no null among them.
- **`compress`**: the same side by side, and `ByteVector.compress` with a mask of the bytes that
  count. It takes any widths, and needs item 6's instruction.

Beside them **`plain`**: fields, digits and stores of one date at a time in plain longs. That is
what the lanes have to beat.

**The rule** (`PLAN.md` section 4, S): if the best of the three is not twice as fast as `plain` at
512 bits, the plain form is built and the rest stays in the benchmarks. Otherwise `stores` is built,
and another form beside it for a width where it saves a tenth of the whole, arithmetic and store, in
two runs on different days. `compress` is asked again in row 906, where widths change.

### 3.3 The library

```java
public final class VChrono {
  /** Writes yyyy-MM-dd of up to 64 days as two words each. Returns a bit for each day that has such
      a text: the years 0 to 9999. */
  public static long formatEpochDays(
      long[] epochDay, int from, int rows, long[] word0, long[] word1);
  /** One day: the first word, or 0 where the day has no such text; and the second. */
  public static long formatEpochDay0(long epochDay);
  public static long formatEpochDay1(long epochDay);
}
```

- **The contract** is `DateTimeFormatter.ISO_LOCAL_DATE`: for each day that it writes, the same
  text. A day outside is reported, though the JDK writes it with a sign.
- **A block and not a vector**: two words come back, and a method returns one vector.
- **The upper level**: `LocalDateVector.format(byte[] bytes, int at, int[] offsets)`, by `stores`,
  gives the end or -1 where the array is too short. A reported row has an empty text and no bit in
  the result's mask, which a second method gives.
- **The texts that say "no formatting"** change to what the library writes, in the same places as in
  row 899, with the owner's date.

### 3.4 Varka: the step after the kernel

**The plan.** `VarkaOutputSpec` gets `record TextOutput(VarkaOutputSpec value, int text)`. `value`
is a `FusedOutput` or a `KernelOutput`, which computes the value into a vector that nobody is shown.
`text` counts the texts of a projection, whose formats are a list in `PartialVarkaProjection`.
`columnIndex` puts the texts after all kernels' columns. The entry is made in `classify`: a `Cast`
of a `DATE` to `STRING` compiles its child, with the child's type as the output's, and wraps the
spec. `CHAR(n)` and `VARCHAR(n)` decline, and so does a text that is the input of another expression
(`PLAN.md` 1.2). The compiler's arm is in `VarkaTextCompiler`, row 898's class. The family
`TEXT_WRITE("text output", "textWrite", ..)` in `VarkaFamily`, with its config, turns all texts as
outputs off.

**A bare column** as the child goes through the kernel as a `ColumnRef`, a copy of 4 bytes a row.
The emitter can do that, and two suites have such roots. A plain `SELECT d` has no kernel, so this
is new only under a text. *Why not read the input's vector?* A projection with no kernel would need
another way through `canRun`, the fallback and the metrics. The copy is a small part of what the
text costs; section 6 times it.

**The step.** `EJ/VarkaTextOutput.java`, called at the end of `computeFused`, for each text and for
64 rows at a time:

1. the format's lanes give the words of each live row, and a bit for each that is written. Live rows
   without it are odd: Spark's formatter makes their text, which waits in an array;
2. the lengths: 10, the length of the odd text, or 0 for a null;
3. `Offsets`, row 856's sum over lanes, makes the offsets from the lengths;
4. room is made: the rest of the batch at full width and 32 bytes after it. At the start the buffer
   has room for every row at full width, so it grows only for odd texts;
5. the rows are stored, first to last. An odd text is copied with its own length.

`CG/varka/TextColumnWriter.java` has steps 3 to 5 and is **the one writer** of G6. The validity is
copied from the value's vector, `setLastSet` is called before `setValueCount` so that Arrow fills
nothing, and then the value's vector is closed.

**Without a null and without an odd row** the offsets of a block are multiples of 10 and no sum is
made.

**Limits.** A batch whose texts could pass `Integer.MAX_VALUE` bytes, by rows times width and the
odd lengths, goes to the row path. If Spark's formatter throws, the batch goes there too, and Spark
raises or not by itself.

**The metric** `text rows by Spark`, which row 898 has too, counts the odd rows of both directions.
Giving up is not needed: a date costs a compare when it is odd, and its text is what Spark pays as
well.

### 3.5 The decision on item 66

A column of text that Varka writes is a `VarCharVector`: 32-bit offsets, bytes end to end, a bit a
row. Against views: milestone 12 writes offsets to Parquet, row 820 reads them, and Spark's accessor
for them copies nothing. Against codes: row 858 may bring them, for columns with few values. Section
9 repeats this with the numbers of the run, and `../m10/SCOPE.md` item 66 gets a pointer.

### 3.6 What is deliberately unchanged

The emitter and the IR. Spark's formatter. The row path, which writes strings into Spark's own
vectors (`VarkaVectorProjection`). Filters over a text that is computed. Timestamps and times (906),
patterns (907), and the keys of a group (907).

### 3.7 Registered op counts

No node is new. A kernel whose root is a bare `ColumnRef` is one load and one store.

## 4. Files

| file | what | part |
|---|---|---|
| library: `LJ/WriteForms.java`, `WriteBenchmark.java`, a test of the forms, `bench/results` | 3.2 | L1 |
| library: `L/DateText.java`, `VChrono.java`, `LocalDateVector.java`, `Faults.java`; tests; the five texts, `CHANGELOG.md`, `dev/mutants.txt` | 3.3 | L2 |
| `CG/varka/TextColumnWriter.java`, `DateTextWriter.java`, `TextWriter.java`; `Offsets.java` if row 856 has not brought it | 3.1, 3.4 | a |
| `CG/VarkaOutputSpec.java`, `PartialVarkaProjection.java`, `VarkaExpressionCompiler.java`, `VarkaTextCompiler.java`, `VarkaFamily.java` | 3.4, the plan | b |
| `EJ/VarkaTextOutput.java`, `VarkaKernelEvaluator.java`, `VarkaFusionReport.java`, `VarkaPartialDecline.java`, `VarkaExecMetrics.java`; `VarkaColumnarToRowExec.scala` | 3.4, the step | b |
| `sql/varka/proofs/digits_out.smt2` and its line in the README there | section 5 | a |
| `sql/core` tests: `VarkaTextWriteBenchmark`, results, the constant a width | section 6 | c |

**Lists kept by hand**: as in `VARKA-899.md` 4, now with `string` over `DATE`; for the family
`VarkaFamilySwitchQuerySuite` and the config's suites; and the tests that say a cast to `STRING`
declines: `git grep -n "AS STRING" -- sql/core/src/test/java sql/catalyst/src/test/java`.

## 5. Tests, and what each is for

In the library, against `ISO_LOCAL_DATE`:

- **Every day of 0000 to 9999**, one at a time and in blocks, and the day before and after.
- **There and back**: what is written is read by row 899's parser as the same day.
- **Each way to store**: 0 to 130 texts, an array with no byte to spare, *which fails if a store
  leaves it*.
- **Planted faults**: 102 in place of 103, 5242 in place of 5243, the year 10000 written with four
  digits.

In Varka:

- **`TextColumnWriterSuite`** (a; twin at 128 bits): drawn lengths of 0 to 40 and, as odd texts, of
  0 to 700; no null, some, all; 0 to 130 rows. Against a loop over bytes: the offsets, the bytes,
  and a pattern after the buffer that must stand. *A length of 300 fails if a length goes through a
  byte. A null with a length in its slot fails if the validity is not asked.*
- **`one writer`** (a): the twin of row 897's test `one load`, for files that take the address of
  offsets and store 8 bytes. Row 856's `BytesCopy` is on its list, with the reason. Two planted
  files, as there.
- **`VarkaDateToTextSuite`** (b): `CAST(d AS STRING)` of a bare column, of `date_add(d, 1)`, twice
  in one projection, beside its own value, and beside entries of other kernels and of the row path;
  with `toRdd().count()`, as a columnar result, under a filter below and a filter above that reads
  another column; years -1, 0, 9999, 10000 and both ends of `DATE`. Each asserts its Varka node, the
  batches served and the batches gone back. `LEGACY` declines and its answer is Spark's.
- **`who reads it`** (b): Spark's `sort`, `collect`, a hash aggregate and a join on the text; the
  Arrow cache; row 820's filter in the projection above. *Fails if a reader keeps a pointer into a
  batch that was released*: each reads two batches before it looks at the first one's rows.
- **`the last text is the longest`** (b): an odd text of 299 bytes in the last row, and in the last
  row before the buffer grows. *Fails if room is made for 32 bytes and not for the text.*
- **`nothing leaks`** (b): the allocation of the text is refused, and the formatter throws by a test
  hook: the batch goes to the row path, and the allocator is empty.
- **The proof**, `digits_out.smt2`: `n * 103 >> 10` is `n / 10` for four numbers below 100 in one
  long, and no field reaches the next. *Planted fault*: 102.

## 6. The measurement

**In the library**: the trial, 3.2.

**In Varka**: `VarkaTextWriteBenchmark`, a new class beside 898f's, by the same rules
(`VARKA-898.md` 6). Each arm asserts its plan. Dates of 1970 to 2039, one row in 31 null. Arms: row
path, `plain`, the chosen form.

| section | consumer | odd rows |
| :--- | :--- | :--- |
| `SELECT CAST(d AS STRING)` | `toRdd().count()`, so each string is copied into a row | 0, 1, 10, 100% |
| the same | a loop over the columnar batches that adds up the offsets: the kernel and the step alone | 0 |
| `SELECT CAST(date_add(d, 1) AS STRING)` | `toRdd().count()` | 0 |
| `SELECT CAST(d AS STRING), i` with `WHERE i < k`, 10% kept | `toRdd().count()` | 0 |
| the first query, with and without the copy of 3.4: a test hook hands the input's own vector to the step | the loop over the batches | 0 |

An odd date is one of the year 12026. Row 896's query for a date to text then runs with the kernel
on, for G4.

**The rules**, for each width:

1. the step is on if the first section "is faster" than the row path at 0% and 1% and "loses" at
   none. Otherwise the cast declines at that width, and the plan says so;
2. the bar of G4 at 512 bits. A miss does not hold the merge of this row back. **It ends rows 906
   and 907**, and the lead gets the numbers;
3. what 100% odd rows cost is written in section 9, and decides nothing: a column of dates outside
   the years 0 to 9999 is very rare.

### 6.1 Predictions, registered before the run

1. In the library at 512 bits `stores` takes 2 to 3 ns a date and `plain` 5 to 7. The store costs
   more than the arithmetic.
2. `shuffle` and `compress` save under a tenth of the whole at 512 bits with one null in 31, and are
   not built here.
3. At 256 bits `stores` is the best, and at 128 bits `plain` is within 1.1 times of it.
4. The query takes under half of Spark's time at 512 bits. Spark makes a `LocalDate`, a builder, a
   string and a `UTF8String` for each row.
5. The reader takes more than the kernel and the step together: a pointer, a length and a copy a
   row.
6. The copy of a bare column costs under 0.2 ns a row.

## 7. Risks

1. *A pointer that outlives its batch.* Columns of text that Varka forwards have the same danger
   today, so Spark's operators are used to it. A test has two batches in hand all the same.
2. *Rows 856 and 820 are built another way.* `Offsets` may take lengths without the null rows. Then
   the sum is made a method of its own in row 856's class, or 905a brings it, 60 lines.
3. *Two kernels' worth of memory.* The value's vector lives until the text is made. It is closed
   then, and the test for leaks sees it.
4. *C2 does not make vectors of the loop of step 3.* Then the sum is one row at a time, which is
   about 0.3 ns; the benchmark's second section tells.

## 8. Sequencing

L1 first; it needs nothing. L2 after 899's L1, whose `LocalDateVector` it uses. 905a after L2 and
856a; 905b after 905a and after 896b, whose bar it needs; 905c last. Nothing here waits for row 898.
What both need, `VarkaTextCompiler` and the metric, comes with the one that merges first, 30 lines.

**Check again before you start:**

- `VARKA-896.md` section 9: the share of a date to text and its bar;
- `VARKA-856.md` section 9: `Offsets`, its name and what it takes, and how a batch too large for its
  offsets is handled;
- `VARKA-820.md` and 898d: what each asks of a `VarCharVector`: its count of rows, its last set row;
- `computeFused`, `classify` and the readers of `VarkaOutputSpec`: milestones 10 and 11 give the
  aggregate a kernel for its arguments, and that may be one more reader;
- `VARKA-899.md` section 9: whether the library has `LocalDateVector`. If not, the upper level is a
  static method over arrays.

| part | title | lines |
| :--- | :--- | ---: |
| L1 | `[VECHRONO-<issue>] Time three ways to store texts`: the forms, the benchmark, a test, the results | 300 |
| L2 | `[VECHRONO-<issue>] Write dates as text`: the block, one day at a time, the upper level, the five texts, tests, faults, mutants | 450 |
| 905a | `[VARKA-905] Write words of text into a column`, branch `varka-905a-text-writer`: 300 of code, 350 of tests, 50 of the proof | 700 |
| 905b | `[VARKA-905] Cast dates to text in a kernel`, branch `varka-905b-date-to-text`: 420 of code, 480 of tests | 900 |
| 905c | `[VARKA-905] Time a column of text that a kernel writes`, branch `varka-905c-write-benchmark`: the class, a suite of its queries over 1,000 rows, the runs, the constants, item 66, section 9 | 350 |

905a has no user when it merges, and is green alone.

Commands: `build/sbt 'catalyst/testOnly *TextColumnWriter*'`, then `build/sbt 'sql/testOnly
*VarkaDateToText*'`; the family brings a config, so also `build/sbt 'hive/testOnly
*SparkConfigBindingPolicySuite'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
