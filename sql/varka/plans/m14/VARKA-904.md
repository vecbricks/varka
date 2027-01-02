# VARKA-904: Reading by a pattern

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `EX` is
`sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/expressions`, `UT` is
`sql/api/src/main/scala/org/apache/spark/sql/catalyst/util`. `L` is the folder
`src/main/java/io/github/vecbricks/vechrono` of `vecbricks/vechrono`. *Odd*, *accepted* and *marked*
are the words of `PLAN.md` and `VARKA-898.md`.

## 1. Where this came from

Row I of `PLAN.md`: its 3.7 says which patterns are kernels, and its 3.4, "Patterns", that the
pattern is data. Row 896 expects the largest shares here. The class of patterns that this row makes
is also what row 907 writes with.

**Done when** `to_date`, `to_timestamp`, `to_timestamp_ntz`, `to_time`, `to_unix_timestamp`,
`unix_timestamp` and their `try_` forms with a literal pattern of fixed fields run in one kernel
with Spark's answers in the modes they have; the algorithm was merged in vechrono first; and row
896's bar is met at 512 bits, or section 9 says why not.

## 2. The admission check, done

1. **What the functions become.** `to_date(s, p)` is `Cast(GetTimestamp(s, p, TIMESTAMP), DATE)`
   (`EX/datetimeExpressions.scala:3361`), `to_timestamp(s, p)` is `GetTimestamp` of the result's
   type (:3506). `unix_timestamp` and `to_unix_timestamp` are `UnixTime`, which divides the
   microseconds by a million (`ToTimestamp`, :2331). With no pattern they have a literal one,
   `yyyy-MM-dd HH:mm:ss`. `to_time(s, p)` is an `Invoke` of `ToTimeParser`
   (`EX/timeExpressions.scala:81` and :131).
2. **One formatter reads them all**, `Iso8601TimestampFormatter` (`UT/TimestampFormatter.scala`) or
   its twin for times. `DateTimeFormatterHelper.scala` builds it: `y` becomes `u`, unless a `G` is
   there; the style is strict; letters match in both cases; and **a run of `n` letters `S` reads 1
   to `n` digits**, not `n`. So `10:15:30.5` is good for `HH:mm:ss.SSS`. It is odd here.
3. **Fields that are missing** are 1970, January, the 1st, and 0 (`toLocalDate`, `toLocalTime`
   there). So `yyyy-MM` gives the first of the month. And `MM-dd` has no 29 February, since 1970 has
   none.
4. **The result is an instant**, where the type has a zone: the local time at the session's zone,
   by `ZonedDateTime.of`. So an odd text gives an instant, and the lanes give a local time, as in
   row 900. Its two columns are needed for every function here but `to_timestamp_ntz` and `to_time`.
5. **What Spark does with a bad text differs by function.** Without ANSI `ToTimestamp` catches
   `DateTimeException` and `ParseException` alone. `extractMicros` multiplies with a check, so
   `+300000-01-01` with `yyyy-MM-dd` raises an `ArithmeticException` **even in `try_to_timestamp`**.
   `ToTimeParser.parseOrNull` catches every exception that is not fatal. 3.5 has the table.
6. **A short way in Spark is not the same function.** `parseOptional` reads without resolving the
   fields, so it must not serve the patch.
7. **The constants were tried in Python**: 10,010 patterns, 10 fixed and the rest drawn, with the
   fields in any order, each there or not, no digit between them, and 100 texts for each, some with
   changed bytes, with days and months past their ends, or 256 bytes too long: 0 differences in
   1,001,000, and 397,214 accepted. One calculation ran them all, with at most 7 moves. Of 19 faults
   planted in the script 8 touch reading, and each was found (`results/VARKA-904-text-pattern-check.txt`).
8. **The library has nothing of this.** Its experiment has two fixed layouts.

## 3. The design

### 3.1 What is accepted

The fields `yyyy`, `MM`, `dd`, `HH`, `mm`, `ss`, and 1 to 6 letters `S`, each at most
once, in any order; between them ASCII text **without a digit**, in quotes or not, where `''` is one
quote; in all at most 32 bytes. Without quotes a letter, `[`, `]`, `#`, `{` and `}` are not text but
parts of the pattern's language, and decline. A run of `S` has no digit field beside it. **A text is
accepted** if it has exactly the pattern's length, a digit at each place of a field, the pattern's
own bytes elsewhere, and a real date and time.

Declined when the query is planned, each with its reason: everything else of `PLAN.md` 3.7; a field
written twice; 7 to 9 letters `S`; the policies `LEGACY` and `EXCEPTION`; a `to_time` with a field
of a date. **`uuuu` is refused by Spark itself** (`DateTimeFormatterHelper.scala:294`), though the
library's class takes it. So Varka gives the cast to Spark, which raises its own error.

**Two patterns stay Spark's when they are read**, since a year of four letters may take more than
four digits if more stand behind it. The kernel would then accept a text that Spark refuses:

- `yyyyMMddHHmmssSSS`, where Spark's run of `S` has no fixed width;
- a digit in the text between the fields, as in `yyyy'1'MM` or `yyyyMM'5'`. This is from the
  formatter's documentation and was not run.

`VarkaPatternFromTextSuite` asks Spark's formatter about both, with texts of the right length. If
its answer is the kernel's for all of them, the limit may go. Both are plain to write (row 907), so
the class of the library takes them, and `reads()` is false for the second.

### 3.2 From a pattern to constants

The digits of a text are put into three numbers of eight bytes with fixed places:

```
number 0   y y y y M M d d
number 1   H H m m s s 0 0
number 2   0 0 f f f f f f
```

After that nothing depends on the pattern. What it gives is:

- the length, and how many words that is, 1 to 4;
- for each word the pattern's bytes, with `'0'` in the place of a digit, and the *room* of each
  byte, which says digit or not, as in row 899;
- the **moves**: a number, a distance and a mask. Fields that move by the same distance into the
  same number are one move. `yyyyMMdd` is one, `dd/MM/yyyy` is three, and 7 is the most;
- the constant digits of the fields that are missing.

**A move** takes eight bytes at any place of the text, from two words that lie beside each other:
`low >>> b | (high << 1) << (63 - b)`, and the mask. A word before the first or after the last is 0.

### 3.3 The kernel: passes over a block

Row 898 gives 64 rows at a time, as one array of first words, one of second words, and so on. The
kernel runs over such a block once for each thing to do, and keeps what it has in arrays of 64
longs, 2 KB in all, which stay in the nearest cache:

1. for each word: the exclusive or with the pattern, the test of the bytes, one `or` into *odd*;
2. for each move: two loads, two shifts, the mask, one `or` into its number;
3. once: pairs to numbers, the date of row 899, the clock and fraction of row 900, the length, one
   bit a row.

*Why passes and not one loop?* The count of words and moves differs by pattern. One loop with a loop
inside has no constant count, and C2 would not keep its vectors in registers. A class made for each
pattern would be fast, and would be a second emitter. A pass is one short loop over memory, compiled
once for all patterns. It costs a load and a store for each move, of eight rows at once at 512 bits.

**Two forms** by machine, as for the other parsers: `LANES`, the passes, and `WORDS`, the same
constants with one text at a time in plain longs.

### 3.4 The library

```java
/** A pattern of fields with fixed width, as constants. Not for use by two threads at once. */
public final class TextPattern {
  /** Empty for a pattern that has another field, or a field twice, or over 32 bytes. */
  public static Optional<TextPattern> of(String pattern, LocalDateTime defaults);
  /** False for a pattern that can be written and not read: a digit in the text between fields. */
  public boolean reads();
  public int length();
  public int words();
  /** Reads up to 64 texts: words[64 * k + i] is word k of text i. Returns a bit for each that was
      read; its local time is in micros[i]. */
  public long parse(long[] words, long[] lengths, int rows, long[] micros);
  /** One text. */
  public long parse(long word0, long word1, long word2, long word3, long length);
}
```

- **The contract** is a formatter that the JDK makes: `new
  DateTimeFormatterBuilder().appendPattern(pattern)`, then `parseDefaulting` for each field that is
  missing, with the values of `defaults`, strict, ISO. For a text that is accepted the values are
  equal. `S` has a fixed width in that formatter, so Spark's 1 to `n` digits are not in the library.
- **`u` and not `y`**, since a strict formatter cannot make a date from `yyyy` with no era. Varka
  has Spark change `y` to `u` (3.5).
- **The shape is a block and not a vector**, other than in rows 899 to 903, because of 3.3. The
  README says which is for what.
- **The upper level**: `LocalDateTimeVector.parseFrom(byte[], int[], int, TextPattern)`.

### 3.5 Varka

`CG/varka/TextPattern.java` is the port, over addresses in place of arrays, and
`PatternTextLanes.java` the `TextLanes` of row 898 over it. `VarkaTextCast` gets a `@Nullable String
pattern`, **the user's own**, which is what Spark's formatters are made from. Only `TextPattern`
gets what `DateTimeFormatterHelper.convertIncompatiblePattern(pattern, isParsing)` of Spark makes of
it, with `u` for `y`. That function throws for a letter that Spark refuses, and then the cast
declines: given a pattern that is already changed, Spark would refuse the `u`. `VarkaTextCast` also
gets a target for each of `GetTimestamp` with and without a zone, and `TIME`. Two functions with one
pattern share an input.

**The pattern proves itself when the query is planned.** The compiler writes twelve moments with
Spark's formatter for writing (`isParsing = false`, in UTC), and reads each text twice: with Spark's
formatter for reading and with the plain form. The two values must be equal. The one for reading
must not write them, as it may print a fraction with fewer digits than letters. The moments are: the
two years 0 and 9999, a 29 February, a 31 December, midnight, one microsecond before it, and six
more with different digits in every field. If one differs the cast declines with "the kernel does
not read this pattern as Spark does". It is a second guard for a new JDK, and costs microseconds
once a query.

**The compiler** takes these shapes, and builds on row 900's:

| Spark's tree | what is built over the two columns |
| :--- | :--- |
| `GetTimestamp` to `TIMESTAMP_NTZ` | `local` alone |
| `GetTimestamp` to `TIMESTAMP` | `IfElse(IsNotNull(instant), instant, ToInstant(local, zone, EARLIER))` |
| a `Cast` of that to `DATE` | milestone 9's cast above it. The way through the instant is not cut short: on 30 December 2011, which `Pacific/Apia` did not have, the two ways differ |
| `UnixTimestamp`, `ToUnixTimestamp` | the same and `VarkaNodeCompiler.longDivide` (:1900) by a million, toward zero |
| `Invoke` of `ToTimeParser`, known by its class and by `parse` or `parseOrNull` | `local` times 1,000, as the value of a `TIME` |

`local` and `instant` are filled by row 900's rules. An odd text's instant goes to `instant`, and a
neutral local time stands in `local`. So for `to_timestamp` **one odd text of the year 12024,
`+12024-01-01`, among those of this year does not send the batch back**. For `to_date` it does: the
cast to `DATE` above is a second zone node, which reads that instant, as it would from a typed
column.

**One preparation a task.** The constants and Spark's formatter are made once and serve every batch.
A counter in a test hook says so; Velox once made them again for each batch (its commit
`1355dd3ab`).

**The patch** calls `formatter.parse` or `parseWithoutTimeZone` of the formatter that Spark's
expression would make, one a task. **Where a bad text gives null, an exception is the cost**: Velox
records 12.4 s before and 59 ms after it stopped throwing, for texts that all fail (`fd7678d9a`, CPU
not stated). So for those functions, after the first text of a batch that failed, the patch first
asks the JDK's `parseUnresolved` with a position. Null, or a position before the end, is a null with
no exception. For every other text Spark's `parse` is called as before, and only its value is used.
Spark asks the same question in `parseOptional` (`TimestampFormatter.scala:301-308`). What it does
with an exception:

| function | `DateTimeException`, `ParseException` | any other that is not fatal |
| :--- | :--- | :--- |
| with `failOnError` (ANSI) | the row is marked | the row is marked |
| `try_to_date`, `try_to_timestamp`, and all without ANSI | null | **the batch goes back** |
| `to_time` | marked | marked |
| `try_to_time` | null | null |

*The batch goes back* with a status of its own, also if the row is one that Spark never reads. Then
Spark's own code decides. It is a needless decline at worst, and never a null where Spark raises.

### 3.6 What is deliberately unchanged

The casts without a pattern (899, 900). A pattern from a column. The value of `GetTimestamp` over a
date or a timestamp, which reads no text. Nanosecond results. Spark's formatter and its cache.

### 3.7 Registered op counts

No emitted node is new, and no recorded kernel moves.

## 4. Files

| file | what | part |
|---|---|---|
| library: `L/TextPattern.java`, `LocalDateTimeVector.java`, `Faults.java`; tests `TextPatternTest`, `Fuzz`; README, `docs/USING.md`, `CHANGELOG.md` | 3.2, 3.4; the plain form in L1, the passes in L2 | L1, L2 |
| library: `src/jmh` `PatternBenchmark`, `bench/results`, `dev/mutants.txt` | section 6 | L2 |
| `CG/varka/TextPattern.java`, `PatternTextLanes.java`, `TextLanes.java`, `TextPatches.java`, `VarkaTextCast.java` | 3.3, 3.5 | a |
| `CG/VarkaTextCompiler.java` | `GetTimestamp` in a, `UnixTime` and `Invoke` in b | a, b |
| in the folder `varka` of `sql/core`: `VarkaKernelRunner.java`, `VarkaFallbackAccounting.java` | the status of 3.5 | a |
| `sql/catalyst/src/test/java/.../codegen/varka/VarkaTextNeighboursSuite.java`, which 909b made | one target a function, with its pattern (`VARKA-909.md` 3.2), 10 lines each | a, b |
| `sql/varka/proofs/pattern_text.smt2` and its line in the README there | section 5 | a |
| `sql/core` tests: sections of `VarkaTextCastBenchmark`, results, the constants a width | section 6 | c |

**Lists kept by hand**: as in `VARKA-899.md` 4, with the names of the functions above over `STRING`
with a pattern; `VarkaFallbackAccounting`'s names of a status; and the tests that say that these
functions decline: `git grep -n "to_date(\|to_timestamp(\|unix_timestamp(" -- sql/core/src/test/java
sql/catalyst/src/test/java`.

## 5. Tests, and what each is for

In the library, against the formatter of 3.4:

- **Patterns drawn as in the script**, 2,000 in the normal run and more at night, 100 texts each, by
  both forms, blocks of 1 to 64 rows.
- **Every order of `yyyy`, `MM` and `dd`** with no separator, one and two, and every day of 1999 to
  2001 in each. *Fails if two fields are joined into one move that should be two.*
- **Lengths** from 0 to 40, and the pattern's own plus 256 and plus 512. *Fails if a length is cut
  to a byte.*
- **A field across the border of two words**, at each of its places. **A literal of any ASCII
  byte**, a quote too.
- **Planted faults**: the eight of the script that touch reading, and a missing field read as 0.

In Varka:

- **`PatternTextLanesSuite`** (a; twin at 128 bits): against Spark's formatter, a value or nothing,
  and the share of accepted rows that was drawn. Texts with 1 to `n` digits for `n` letters `S` are
  not accepted, *and the patch gives their value*.
- **`VarkaPatternFromTextSuite`** (a, grows in b): each function of section 1 in ANSI, without it
  and as `try_`, as an output, in a filter and in `CASE`, with its Varka node and the count of
  batches that went back. The zones of row 900: a gap, a repeated hour, and `to_date('2011-12-30',
  'yyyy-MM-dd')` in `Pacific/Apia`.
- **`no exception for a bad text`** (a): over drawn texts, `try_to_date` with the short question and
  without it gives the same nulls and values, and a batch of `hello` throws once. *Fails if the
  position is not compared with the end.*
- **`one preparation a task`** (a): three batches, one `TextPattern` and one formatter.
- **`the exceptions`** (a): the table of 3.5, a line each. `try_to_timestamp('+300000-01-01',
  'yyyy-MM-dd')` raises Spark's `ArithmeticException`, *which fails if the patch makes it null*; and
  behind `CASE` in a row that is not read, the batch goes back and the answer comes.
- **`a far year`** (a): `to_timestamp` over a batch of this year with one `+12024-01-01 00:00:00` is
  served. *Fails if the instant is left in the operand of `ToInstant`.* The same under `to_date`
  goes back, once, and the answer is right.
- **`declined patterns`** (a): one of each kind of 3.1, with its reason in `EXPLAIN` and Spark's
  answer or error; and `uuuu-MM-dd`, which raises Spark's error. *Fails if Varka reads `uuuu`, or
  hands Spark the changed pattern.*
- **`the pattern proves itself`** (a): a pattern whose constants a test hook changes is declined,
  and each pattern of section 6, one with `SSS` too, is not.
- **`digits behind a year`** (a): `yyyy'1'MM`, `yyyyMM'5'` and `yyyyMMddHHmmssSSS` decline, and the
  suite prints what Spark makes of `2024101`, `2024125` and a text of 17 digits.
- **`to_unix_timestamp` before 1970 with a fraction** (b): `1969-12-31 23:59:59.5` in UTC is 0.
  *Fails if the division rounds down.*
- **The proof**, `pattern_text.smt2`: a move gives the eight bytes at each distance from -7 to 31;
  and for each room a wrong byte sets a high bit whatever stands beside it. *Planted fault*: the
  shift by 63 in place of 1 and then `63 - b`.

## 6. The measurement

**In the library**: `PatternBenchmark` with `uuuuMMdd`, `dd/MM/uuuu`, `uuuu-MM-dd` and `uuuu-MM-dd
HH:mm:ss`, the two last beside the fixed kernels of rows 899 and 900; `words`, `lanes` and the JDK;
the three widths and Arm.

**In Varka**: sections of `VarkaTextCastBenchmark` (898f), which asserts the plan of each arm. The
rules of a run are `VARKA-898.md` 6's. Arms: row path, `LANES`, `WORDS`. `v` is the function, in
`SELECT max(v) FROM (SELECT .. AS v FROM t)`.

| section | the function, the odd texts | odd rows |
| :--- | :--- | :--- |
| `to_date(s, 'MM/dd/yyyy')` | under ANSI | 0 |
| the same | `try_to_date`; `hello` | 1, 100% |
| `to_timestamp(s, 'yyyy-MM-dd HH:mm:ss.SSS')`, one year | under ANSI; one digit in place of three, `10:15:30.5` | 0, 1, 10% |
| `to_date(s, 'yyyyMMdd')` | under ANSI | 0 |
| `to_timestamp(s, 'yyyy-MM-dd HH:mm:ss')`, one year | under ANSI | 0 |
| the same text by `CAST`, the kernel of row 900 | under ANSI | 0 |
| `to_unix_timestamp(s)` | under ANSI | 0 |
| `to_time(s, 'HH:mm')` | under ANSI | 0 |

**The rules**, for each width: those of `VARKA-899.md` 6, with the first section for rule 1. And the
stop of `PLAN.md` section 4, I: if `to_date(s, 'yyyy-MM-dd')` in the library takes over twice the
time of row 899's kernel at 512 bits, only `yyyyMMdd`, `dd/MM/yyyy` and `MM/dd/yyyy` are built, each
with its moves written out in one loop.

### 6.1 Predictions, registered before the run

1. In the library `lanes` takes 1.3 to 1.6 times row 899's for a date at 512 bits. `PLAN.md` said
   within 1.3; the arrays between the passes are what it did not count.
2. Against the row path these are the largest factors of the milestone: Spark makes a map of fields,
   resolves it and makes four objects for each row.
3. `yyyyMMdd` with one move is faster than `dd/MM/yyyy` with three by under 0.5 ns a row.
4. At 256 bits `LANES` wins, since there is no product but those of row 899.
5. At 1% odd texts the patch takes more than the lanes.

## 7. Risks

1. *A pattern that Spark reads in another way than 3.2.* Adjacent fields are the likely place. The
   suite draws patterns against Spark's own formatter, and the twelve moments stand behind it.
2. *Twelve moments are no proof.* They catch a wrong place or a wrong default. They would not catch
   a wrong limit of a field, which the tests have.
3. *One `TextPattern` a task.* Its arrays are not shared, so the evaluator holds it and not the
   class cache.
4. *A mark for "no end".* `9999-12-31` is a plain local time for the lanes, in this row and in row
   900, so it is in the measured range, and past the year 2100 no kernel of milestone 9 has a table.
   A batch with one such row among those of many years goes back, as it does for a typed column
   today. The metric of 898 does not count it. How often data has it is not known.
5. *Spark's list of letters changes.* A letter that is new is declined, since only the seven are
   known.

## 8. Sequencing

L1 and L2 after row 900's L2, whose clock and fraction they use. 904a after 900b and L2; 904b after
904a; 904c last.

**Check again before you start:**

- `VARKA-900.md` section 9: the kind `TEXT_INSTANT`, the neutral value, and the name of both;
- `VARKA-899.md` section 9: the date as a method over a number in the form of 3.2, or only over its
  two words. In the second case L1 splits it first;
- `VARKA-896.md` section 9: the share of the two queries with a pattern and their bar;
- `DateTimeFormatterHelper.scala`: the letters refused, `S` with a changing width, and the defaults;
- `isParseError` and `parseToTimestampExact`: which exceptions become null or Spark's own error.

| part | title | lines |
| :--- | :--- | ---: |
| L1 | `[VECHRONO-<issue>] Read texts by a pattern, one at a time`: the class, its constants, the plain form, tests, faults | 550 |
| L2 | `[VECHRONO-<issue>] Read 64 texts by a pattern at once`: the passes, the upper level, mutants, benchmark and results | 400 |
| 904a | `[VARKA-904] Run to_date and to_timestamp with a pattern in a kernel`, branch `varka-904a-patterns`: 430 of code, 480 of tests, 50 of the proof | 960 |
| 904b | `[VARKA-904] Run to_time and the Unix functions with a pattern in a kernel`, branch `varka-904b-time-and-unix`: 90 of code, 190 of tests | 280 |
| 904c | `[VARKA-904] Choose how each machine reads by a pattern`, branch `varka-904c-forms`: the sections, the runs, the constants, section 9 | 250 |

Commands: `build/sbt 'catalyst/testOnly *TextLanes*'`, then `build/sbt 'sql/testOnly
*VarkaPatternFromText* *VarkaTimestampFromText*'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
