# VARKA-899: Dates from text

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`. `L` is the
folder `src/main/java/io/github/vecbricks/vechrono` of the repository `vecbricks/vechrono`, and `LJ`
its twin under `src/jmh`. The words *odd*, *accepted* and *row path* are those of `PLAN.md`.

## 1. Where this came from

Row D of `PLAN.md`: its 3.4 has the kernel, 3.5 the library and the contract. It is the first
parser, so it also sets the shape for rows 900 to 904, in both repositories.

**Done when** `CAST(s AS DATE)` runs in a kernel in the three modes with Spark's answers; its
algorithm was merged in vechrono first; every text of the form `dddd-dd-dd` agrees with
`stringToDate`; and row 896's bar is met at 512 bits, or section 9 says why not.

## 2. The admission check, done

1. **The library has no parser.** `main` has no class that reads or writes text. What exists is the
   experiment of its issue 124, in the benchmarks' tree: `LJ/ParseForms.java`,
   `LJ/ParseBenchmark.java` and the test `ParseBenchmarkTest`. Class by class:

   | what | in the experiment | missing |
   | :--- | :--- | :--- |
   | layouts | `yyyy-MM-dd`; `yyyy-MM-dd HH:mm:ss` with a space or `T` | a time alone, fractions, `Z`, other patterns (rows 900, 904) |
   | forms | `javaTime`, `plain`, `mask`, `words`, `lanes`, and `loads` for the load alone | a choice by machine |
   | results | the value, and a bitmap of the rows that were parsed | a public method and its contract |
   | tests | every form against `java.time` | planted faults, the list of mutants, the sweep |
   | measurements | 128 bits on two CPUs, 512 on one | 256 bits, which row 897 brings |

   Nor is there a class for dates: the public vectors are `InstantVector`, `LocalDateTimeVector` and
   `ZonedDateTimeVector`. 3.1 adds one.
2. **Five texts there say that it never parses**, and not the three that `PLAN.md` 3.5 names:
   `PLAN.md:82`, `README.md:207`, `docs/USING.md` (:16 and :82), `llms.txt:14` and
   `L/package-info.java:31`.
3. **The arithmetic of `lanes` and `words` is right.** Both use one calculation over two longs. It
   was written again in Python, in whole numbers cut to 64 bits, and compared with a calendar that
   counts the days one after another:
   - all `10^8` texts `dddd-dd-dd`: 3,652,425 accepted, which is every day of the years 0 to 9999,
     each with the right number, and no other accepted: 0 differences;
   - 15,262,464 texts made from good ones by changing one or two of the ten bytes to any of the 256
     values: 0 differences.

   The script is `results/VARKA-899-date-text-sweep.py`; the library's sweep of section 5 does the same in
   Java. It would have rejected a wrong constant, a carry from one byte into the next, and a leap
   year missed. It says nothing about the vectors themselves; the tests of section 5 do.
4. **Accepted means the same for Spark and for the JDK.** `SparkDateTimeUtils.stringToDate`
   (`sql/api/src/main/scala/org/apache/spark/sql/catalyst/util/SparkDateTimeUtils.scala:577`) takes
   years of 4 to 7 digits and months and days of 1 or 2, and ends in `LocalDate.of`. On ten bytes of
   this layout that is what `LocalDate.parse` gives, and the year `0000` is good for both.
   Everything else Spark takes, such as `2026-1-5`, ` 2026-01-05` or `2026-01-05T..`, is odd here.
5. **The other spellings are the same cast.** `to_date(s)` without a pattern, `date(s)` and
   `s::date` become `Cast` before the compiler sees them (`PLAN.md` 1.2).
6. **What it may gain.** At 512 bits the lanes take 1.925 ns a date and one text at a time 6.234; on
   an Arm Neoverse N2 they take 8.619 against 8.328 (`results/vechrono-parse-forms.txt`). So the
   lanes are not the default everywhere.

## 3. The design

### 3.1 The library: the shape of a parser

**The base level** is one method a layout in `VChrono`, over the words and the length:

```java
/** The epoch day of each text yyyy-MM-dd, or REPORTED where the text is another one. */
public static LongVector parseEpochDay(LongVector word0, LongVector word1, LongVector length)

/** What a parser gives for a text that it does not take. No day and no second is this value. */
public static final long REPORTED = Long.MIN_VALUE;
```

- **Words do not overlap**: bytes 0 to 7 and 8 to 15, the first byte lowest, zeros after the end.
  That is what `StringLoadOps` of row 820 gives, and one load can then serve every layout. The
  experiment reads characters 2 to 9 as its second word. Here that is `word0 >>> 16 | word1 << 48`,
  three cheap operations.
- **The length is a lane**, and any other than 10 reports the row: `-(length ^ 10)` has its high bit
  set exactly then, and joins the other checks.
- **One vector comes back, and not a pair.** A Java method returns one, and a holder object costs an
  allocation where C2 does not remove it. `REPORTED` is out of reach of each integral result of rows
  900 to 902. Row 903 picks another for doubles, since these bits are `-0.0`.
- **Nothing throws.** `LocalDate.parse` throws for a bad text; a caller with lanes wants the good
  ones.
- **One method, no helpers**: a step that is a method of its own can miss C2's limit for inlining,
  as the note in `ParseForms` says.

**One text at a time** is the same calculation in plain longs, `long parseEpochDay(long, long,
int)`, for machines where it wins, and as the twin in the tests.

**The upper level is `LocalDateVector`.** The library names its types after those of `java.time`
whose values they hold, and a parsed date is a `LocalDate`. The type is built on the library's
branch `local-date-vector` (commit `a615378`, `[VECHRONO-150]`), which was not merged when this was
written. L1 adds the two parsers. What they need of it is this, and its own names win where they
differ:

```java
/** Rows of LocalDate: an epoch day a row, and a bit a row that has one. */
public final class LocalDateVector {
  public static LocalDateVector wrap(long[] epochDay, long[] valid);
  /** Reads rows texts; a reported row is one with no value. Nothing throws for a text. */
  public static LocalDateVector parse(byte[] bytes, int[] offsets, int rows);
  /** The same into this object's arrays. Returns the count of reported rows. */
  public int parseFrom(byte[] bytes, int[] offsets, int rows);
  public int length();
  public long[] epochDayArray();
  public long[] validArray();          // null while every row has a value
}
```

The class makes its bitmap only when a row has no value. So `parseFrom` makes one at the first
reported row and keeps it for the next calls: at most one allocation an object. Other methods of the
class write into a last argument, `result`; if the review wants that form, `parse(bytes, offsets,
rows, result)` takes the place of `parseFrom`.

If the branch is not merged when L1 starts, L1 waits for it and makes no type of its own.

Its load takes 64 rows at a time, from the experiment's `load`, which never reads outside the array.

**What stays in the experiment**: `javaTime`, `plain` and `mask`, as what the kernels are compared
with.

**The five texts** change to one sentence, in the words of each place: the library reads the layouts
that its README lists and reports every other text. It names the owner's decision of 1 January 2027.
"No formatting" stays until row 905.

### 3.2 Varka: the port

`CG/varka/DateTextLanes.java` implements `TextLanes` of row 898, with `words()` 2. It holds the two
forms, `LANES` and `WORDS`, ported from the library, and its Javadoc names the library's commit.
`TextLanes.of` gives it for the target `DATE`, and the cast is fused from then on. There is no call
of the library at run time.

What differs from the library, and why: the input is a block of 64 words in memory and not a vector,
the results are narrowed from 64 to 32 bits for `TEXT_INT`, and the mask of accepted rows is made
into one long a block, since row 898 patches by its bits.

**The form by machine** is a constant a width, set by section 6: `LANES`, `WORDS`, or none. "None"
declines the cast in the compiler with "dates from text gain nothing at this width", so the plan
shows it. A default that differs by width is allowed (`PLAN.md` 1).

### 3.3 The sweep and the proof

- **The sweep** is a test class that runs at night in `varka-fuzz.yml`'s manner: all `10^8` texts
  against `stringToDate`, value or null, by both forms. A fast version in the normal suites takes
  every day of the years 0 to 9999 and, for each month from 0 to 99 and day from 0 to 99, two years.
- **The proof**, `sql/varka/proofs/date_text.smt2`: for each of the ten places, if the byte is not
  what the layout allows, the high bits of the checks are not all 0, whatever the other bytes and
  the length are. With it the sweep over digits alone covers all texts of ten bytes. Row 909 adds
  the digits' own proofs.

### 3.4 What is deliberately unchanged

Spark's function is not touched, and odd texts are its own. `2026-1-5` is odd in 899a, and 3.6 has
the trial that may change it. Timestamps, patterns (rows 900, 904), and the text of a date (905).
Row 898's pre-pass, patch and guard are used as they are.

### 3.5 Registered op counts

No emitted node is new: the kernel reads a column of `INT`, as with `WEEKDAY`. No recorded class
moves but the coverage rows of the new casts.

### 3.6 The trial: a month or a day of one digit

Spark takes `2026-1-5`, and arrow-rs reads it on its fast way (`arrow-cast/src/parse.rs`, at
`dd24011`, by a mask of the digits' places). For us four rows of five of such a column are odd. In
front of the calculation come two steps, each a blend by a mask:

1. length 8 or 9 and byte 6 a hyphen: a `'0'` goes in at byte 5, the rest moves on by one, and the
   length grows by one;
2. then length 9: a `'0'` goes in at byte 8, the last digit moves to byte 9, and the length is 10.

What comes out is tested as every text of ten bytes, so nothing else needs to be known about it.
Tried in Python on 300,000 texts, half of them changed: 0 differences, 185,589 accepted
(`results/VARKA-900-number-text-check.txt`). The library gets it in L2, inside `parseShortEpochDay`, a method
beside `parseEpochDay` with the same arguments. 899b times it and builds it, or leaves it out, by
rule 4 of section 6.

## 4. Files

| file | what | part |
|---|---|---|
| library: the five texts, `CHANGELOG.md` | 3.1 | L1 |
| library: `L/DateText.java`, `L/VChrono.java`, `L/LocalDateVector.java` | `words` and the upper level in L1, `lanes` in L2 | L1, L2 |
| library: tests `DateTextTest`, `LocalDateVectorTest`, `Sweep`, `Fuzz`; `L/Faults.java`, `pom.xml`, `dev/mutants.txt`, `dev/jar-check.sh` | section 5 | L1, L2 |
| library: `LJ/ParseBenchmark.java`, `bench/results` | section 6 | L2 |
| `CG/varka/DateTextLanes.java`, `TextLanes.java` | 3.2 | a |
| `sql/varka/proofs/date_text.smt2` and its line in the README there | 3.3 | a |
| `sql/core` tests: the class of row 898's benchmark, results, the constants a width | section 6 | b |
| `docs/sql-varka.md`, the text of `TEXT_CAST` in `VarkaFamily` | what fuses | a |

**Lists kept by hand**, in Varka: those of `sql/varka/ADDING_AN_EXPRESSION.md`, above all
`census_curated.txt` with the name `date` and `to_date` over `STRING`, `VarkaCoverageSuite` with a
row for each mode, and the tests that say a cast of text declines: `git grep -n "AS DATE" --
sql/catalyst/src/test sql/core/src/test` before the first push.

## 5. Tests, and what each is for

In the library, where the JDK is the oracle:

- **Every day of 0000 to 9999**, by both forms and the upper level, against `LocalDate`.
- **Changed texts**: a byte to any other value at each place, a length of 0 to 16, and a length of
  266, whose low byte is 10. *The last fails if a length is ever cut to a byte.*
- **Planted faults**, one a check: no month above 12, no day 0, February always 28, a separator
  taken as a digit, the length not looked at. Each must be found by the normal tests.
- **The upper level at the array's ends**: the first text at 0, the last at the last byte, texts
  under 10 bytes at the very end, an array of fewer than 10 bytes.
- **No allocation** in the rows that end in `Preferred`, by `bench/alloc-check.py`.

In Varka, where Spark is:

- **`DateTextLanesSuite`** (catalyst, twin at 128 bits): both forms against `stringToDate`, and
  against the library's released version in test scope if row 679 has brought it. Blocks of 1 to 64
  rows; *the share of accepted rows is the one that was drawn, and the test fails if it is not.*
- **Row 898's suites with the real kernel** in place of the stand-in, in the same table: a second
  run, not a copy. The stand-in stays as the slow arm.
- **`VarkaDateFromTextSuite`** (`sql/core`): `CAST`, `TRY_CAST`, `to_date(s)`, `try_to_date(s)`,
  `date(s)` and `::`, in an output, a filter and `CASE`; ANSI on and off; the texts of
  `CastSuiteBase` (:140) and cudf-spark-jni's list, each between good rows; `CHAR(10)` and a column
  with a collation. `max` and a key of a group take the cast from a subquery, `SELECT max(v) FROM
  (SELECT CAST(s AS DATE) AS v FROM t)`, since in one level it is part of the aggregate. Under ANSI
  a text that raises has a query of its own, which asserts the error. Every other query has its
  Varka node and 0 fallbacks.
- **The sweep and the proof** of 3.3. *The proof's planted fault*: one bit of a constant changed
  gives a counterexample.
- Spark's `CastWithAnsiOnSuite`, `CastWithAnsiOffSuite`, `TryCastSuite` and `DateFunctionsSuite` in
  the jobs that run Spark's suites with Varka on.

## 6. The measurement

**In the library**: `ParseBenchmark`, the date, by `words`, `lanes` and the public methods; its
workflow's CPUs at 128, 256 and 512 bits and on Arm. A ratio under 1.3 is run again, as its rules
say.

**In Varka**: the benchmark class of row 898 with real kernels, by `../m12/PLAN.md` 6.1, on the EPYC
7763 and the EPYC 9V45, at 128 bits by the vector size, and on Arm. Arms: row path, `LANES`,
`WORDS`. Each arm asserts its plan, as in 898. The sections:

| section | the cast, the odd texts | odd rows |
| :--- | :--- | :--- |
| `SELECT max(v) FROM (SELECT .. AS v FROM t)` | `TRY_CAST`; half `2026-1-5`, half `hello` | 0, 1, 10, 100% |
| the same | `CAST` under ANSI; `2026-1-5` alone | 0, 1, 10, 100% |
| the output alone, by `toRdd().count()` | `CAST` under ANSI | 0 |
| `max`, no 0 in front of a month or day under 10 | `CAST` under ANSI; arms: row path, the form with 3.6 and without | 0 with 3.6, 82% without |
| the filter of 898 | `CAST` under ANSI; a tenth of the texts empty | 0 |

Row 896's queries for dates then run once more with the kernel on, and give the numbers for G3.

**The rules**, for each width apart:

1. The form is the one with the lower time in the ANSI section of `max` with no odd row; `LANES` if
   they are within 1.1 times.
2. The form is turned on if the query "is faster" than the row path with 0% and with 1% odd rows and
   "loses" in no section. Otherwise the constant is none.
3. G3's bar, as row 896 wrote it for dates, is checked at 512 bits. A miss does not hold the merge
   back; it is written in section 9 and told to the lead.
4. 3.6 is built if its own section "is faster" than the row path and the ANSI section of `max` with
   no odd row loses under 0.03 by it. It runs for a block only where some length is 8 or 9.

### 6.1 Predictions, registered before the run

1. At 512 bits the cast takes under 3 ns a row with the load and the nulls, and the query at least
   halves.
2. At 256 bits `LANES` wins over `WORDS` by 1.5 to 2 times, and the query is faster.
3. At 128 bits `LANES` is chosen on x86 and `WORDS` on Arm, and both are on.
4. Words that do not overlap cost under 0.1 ns a date against the experiment's.
5. 1% odd rows cost more than all the lanes' work at 512 bits.

## 7. Risks

1. *C2 does not inline the parser* in a method that also has the load, and lanes become objects. The
   library's check of allocations sees it there. Varka's sampler does not look at the pre-pass
   (`VARKA-898.md` 2, item 7), so `DateTextLanesSuite` measures its own allocation over 1,000
   blocks.
2. *No mask of two long lanes on x86.* The experiment has a path for it, `NO_MASK`, and the port has
   to take it too.
3. *Products of 64-bit lanes at 256 bits.* AVX2 has none; `ParseForms.factor` shows C2 that the
   upper halves are 0. Losing it in the port is a quiet loss of speed, which prediction 2 would
   show.
4. *A fault found in Varka goes back to the library first*, with its test there, and is ported
   again.

## 8. Sequencing

L1, L2 in the library; then 899a and 899b. L1 and L2 need nothing of Varka and can start when the
milestone opens; 899a waits for L2 and for the verdict of 898f; 899b for 899a.

**Check again before you start:**

- the library: `AGENTS.md`, `PLAN.md` and whether `VChrono` and the upper classes still have this
  shape; whether an issue has already asked for a parser; `LocalDateVector` as merged from
  `local-date-vector`; the version that Varka uses in tests;
- `VARKA-897.md` section 9: whether the wide read won, and the run at 256 bits. If `words` won
  there, prediction 2 and the order of the work change;
- `TextLanes` as row 898 merged it, and section 9 of 898 with the verdict of its run, 898f. If 898
  stopped, this row stops after L2;
- `VARKA-896.md` section 9: the share of dates and G3's bar for them;
- the lines of `stringToDate`, by reading the function again: a new layout in Spark is odd here and
  right.

**The library's two parts.** File the issue there first, link it from Varka's issue of this row, and
back. Its rules hold: `/code-review high`, `dev/pr.sh`, under 1,000 lines, no expected values
committed.

- **L1**, `[VECHRONO-<issue>] Read dates of ten characters, one at a time`, about 430 lines: the
  five texts, `REPORTED`, the plain form, the parsers of `LocalDateVector` with their load, the
  tests, the faults.
- **L2**, `[VECHRONO-<issue>] Read eight dates at once`, about 520 lines: the vector method, 3.6,
  both forms under the same tests, the sweep at night, the mutants, the benchmark, its results and
  the README's table.

**899a**, `[VARKA-899] Cast text to dates in a kernel`, branch `varka-899a-dates-from-text`, about
700 lines: 250 of code, 400 of tests, 50 of the proof. The forms and their suite first; then
`TextLanes.of`, the coverage and the census; then `VarkaDateFromTextSuite`. The constants a width
start as the library's results say. `dev/varka_regen_generated.sh --all`.

**899b**, `[VARKA-899] Choose how each machine reads dates`, branch `varka-899b-date-forms`, about
350 lines: the arms, 3.6 in the port with its tests, the runs, the constants by the rules of 6, the
results, section 9.

## 9. Outcome

Not started.
