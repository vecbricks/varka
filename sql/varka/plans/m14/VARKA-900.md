# VARKA-900: Timestamps and times from text

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `EJ` is
`sql/core/src/main/java/org/apache/spark/sql/execution`, `DT` is
`sql/api/src/main/scala/org/apache/spark/sql/catalyst/util/SparkDateTimeUtils.scala`. `L` is the
folder `src/main/java/io/github/vecbricks/vechrono` of `vecbricks/vechrono`. *Odd*, *accepted* and
*marked* are the words of `PLAN.md` and `VARKA-898.md`.

## 1. Where this came from

Row E of `PLAN.md`: its 3.4 has the kernel. It follows row 899 in both repositories and uses its
shape of a parser, its date and its sweep.

**Done when** `CAST` of a text to `TIMESTAMP_NTZ`, to `TIMESTAMP` in the session's zone and to
`TIME(p)` runs in a kernel in the three modes with Spark's answers, zones with gaps and repeated
hours included; the algorithm was merged in vechrono first; and row 896's bar is met at 512 bits, or
section 9 says why not.

## 2. The admission check, done

1. **One function of Spark reads all three**, `parseTimestampString` (`DT:709`). On the texts below
   it takes what we take. Everything else it takes is odd: a date alone, one digit for a month or an
   hour, 7 to 9 digits of a fraction, a point with no digit after it, spaces around, a sign, a zone.
2. **A zone in the text wins over the session's.** `parseTimestampToInstant` (`DT:896`) uses the
   text's zone if it has one. So Spark's function gives an *instant* for an odd text, and the lanes
   give a *local time*. One column cannot hold both without saying which is which. In a repeated
   hour it cannot be turned back either: `2024-11-03 01:30:00-08:00` in Los Angeles would come out
   as the earlier of two instants. 3.3 settles it. For `TIMESTAMP_NTZ` Spark drops the zone of the
   text (`DT:945`; `Cast.scala:1472`).
3. **The rule for gaps and repeated hours** is `ZonedDateTime.of`: a skipped time moves on by the
   length of the gap, and a repeated one takes the earlier offset. That is `Resolve.EARLIER` of
   `VarkaZoneCompiler.toInstant` (`CG/VarkaZoneCompiler.java:1002`), which the cast from
   `TIMESTAMP_NTZ` uses (:289).
4. **The kernel for the zone cannot read a computed input today.** Its steps are chosen by the
   range of the batch's local times. `VarkaEvaluatorBase.prepare` (`EJ/VarkaEvaluatorBase.java:730`)
   measures that range from the columns *before* the runner fills the computed inputs, and the
   Javadoc of `VarkaBatchRanges` says so: "an input that some operand reads is no computed one".
   `VarkaOperandRange` has no rule for an `Unmarked` either. `PLAN.md` did not count this. It is
   part 900b.
5. **The buffers can be filled earlier.** They belong to `VarkaKernelScratch`. An evaluator makes
   one (`EJ/VarkaEvaluatorBase.java:438`) and gives it to each of its runners (:632), whatever their
   count of steps.
6. **Spark writes fractions of every length.** `CAST(ts AS STRING)` cuts the zeros at the end, so a
   column of microseconds has texts with 1 to 6 digits. With 3 or 6 digits alone, as `PLAN.md` 3.4
   has it, about one text in ten of row 896's `stsf` would be odd. 3.1 takes 1 to 6.
7. **`TIME`** goes through `stringToTime` (`DT:1098`) and then `truncateTimeToPrecision` (`DT:176`).
   The value is in nanoseconds since midnight, and it is cut, not rounded. An hour of 24 is refused.
   `TIME(p)` takes `p` from 0 to 9, 6 by default (`TimeType.scala`).
8. **`TRY_CAST` is the cast without ANSI** for these types (`canUseLegacyCastForTryCast`,
   `Cast.scala:2182`), so one function each serves the patch.
9. **The arithmetic was tried in Python**, 300,000 texts each for a time and for a date with a time,
   half of them with bytes changed, a quarter of the second with a `Z` and a quarter with `+00:00`:
   0 differences, 148,817 and 139,484 accepted. Faults planted in it were found
   (`results/VARKA-900-number-text-check.txt`, made by the script beside it).
10. **The library** has the layout with seconds in its experiment alone (`ParseForms`, `time` true).
    It has no fraction and no time without a date.

## 3. The design

### 3.1 What is accepted

| type | texts | bytes |
| :--- | :--- | :--- |
| both timestamps | `yyyy-MM-dd`, a space or `T`, `HH:mm:ss`, and then nothing or a point and 1 to 6 digits | 19, 21 to 26 |
| the same | the same and a `Z` at the end | 20, 22 to 27 |
| the same | the same and `+00:00` at the end | 25, 27 to 32 |
| `TIME(p)` | `HH:mm:ss`, and then the same | 8, 10 to 15 |

**The `Z`** is an upper case one with nothing before it, and `+00:00` says the same; row 896 has a
column of each. Any other zone is odd, `z` and `-00:00` too, and so is a `TIME` with a zone. In this
plan "a text with a `Z`" means both. `+00:00` leaves again if 900c finds that it costs over 0.03 of
the first section of 6.

### 3.2 The library

Four methods in `VChrono`, each with its twin in plain longs, in the shape of row 899: words that
do not overlap, the length as a lane, `REPORTED` for a text of another layout, no helper methods.

```java
/** Microseconds of a local time, from yyyy-MM-dd HH:mm:ss[.f] with a space or a T. */
public static LongVector parseLocalMicros(
    LongVector word0, LongVector word1, LongVector word2, LongVector word3, LongVector length)
/** The same for texts of at most 24 bytes, which need three words: lengths 19 and 21 to 24. */
public static LongVector parseLocalMicros(
    LongVector word0, LongVector word1, LongVector word2, LongVector length)
/** Microseconds since midnight, from HH:mm:ss[.f]. */
public static LongVector parseMicroOfDay(LongVector word0, LongVector word1, LongVector length)
/** The length without a Z or a +00:00 at the end: one or six less, or the length as it is. */
public static LongVector lengthBeforeUtc(LongVector word2, LongVector word3, LongVector length)
```

- **The date** is row 899's, from `word0 >>> 16 | word1 << 48` and `word0`. **The clock** is the
  experiment's, from `word1 >>> 24 | word2 << 40`. The separator is byte 2 of `word1`.
- **The fraction** is the eight bytes from the point on, `F = word2 >>> 24 | word3 << 40`, of which
  `k = length - 19` belong to the text. The rest is filled from a constant:
  `F & m | ".0000000" & ~m` with `m = (1 << 8 k) - 1`. A text of 19 bytes thus becomes one with
  `.000000`, and one path serves all lengths. `k` is at most 7, so the shift by lanes never reaches
  64. Then the exclusive or with the same constant tests the point and the digits at once, and
  `x << 8` has the six digits where the arithmetic for eight digits gives microseconds.
- **With three words** `F` is `word2 >>> 24`, the bytes 19 to 23 of the text, and the rest is the
  same. That is all of a fraction of up to 4 digits. A length over 24 is reported.
- **The lengths**: 19 and 21 to 26. A length of 20, a point and no digit, is reported. Spark takes
  it, and it is odd. The length is compared as a whole lane, before any shift by it.
- **The `Z` is taken off first**, by the caller. `lengthBeforeUtc` looks at byte `length - 20` of
  `F`, for lengths 20 to 27 alone, and for lengths 25 to 32 at the six bytes of the text from
  `length - 6` on, which may lie in both words: `F >>> b | (word3 >>> 24 << 1) << (63 - b)` with `b
  = 8 * (length - 25)`. Both tests see the length as it came, so one text loses one ending. The
  parsers then get the shorter length, and **what stands past the length changes nothing**: that is
  part of their contract, and the fill already does it. So a `Z` needs no second parser. A caller
  sees which texts had one by comparing the two lengths.
- **The value** is `day * 86,400,000,000 + seconds * 1,000,000 + fraction`. AVX2 has no product of
  64-bit lanes. The first factor is `20 * 2^32 + 500,654,080`, the day is counted from year 0 and is
  below `2^32`, so two products of 32-bit halves and a shift make it. The epoch is taken off last.
- **Two contracts.** With a `T` the value is that of `ISO_LOCAL_DATE_TIME`, and for a time that of
  `ISO_LOCAL_TIME`. With a space it is the library's second family (`PLAN.md` 3.5), and the test
  writes its `DateTimeFormatterBuilder` out. So it does for `ISO_LOCAL_DATE_TIME` with a literal `Z`
  after it, which is the contract of the two methods together.

**The upper level** is `LocalDateTimeVector.parse` and `parseFrom`, as row 899 has them for dates,
with the load of up to four words. Times get the base level alone: there is no type for them in the
library, and this row does not need one.

### 3.3 Varka: local times in one column, instants in another

`CG/varka/TimestampTextLanes.java` and `TimeTextLanes.java` implement `TextLanes` with row 899's
choice of form by width. Targets `TIMESTAMP_NTZ`, `TIMESTAMP` and `TIME` join `VarkaTextCast`, which
gets an `int precision` for `TIME(p)`. All three are `TEXT_LONG`.

**Which rows had a `Z`** the block has to say, as one long of 64 bits beside the accepted ones. So
`TextLanes.parse` of row 898 gets a fourth address:

```java
/** Gives the accepted rows. Where utc is not 0, writes there a long with a bit for each accepted
    row whose text named UTC: its value is an instant, and the others are local times. */
long parse(long words, long lengths, long out, long utc);
```

Every other parser writes 0 there. **Part a changes the interface**, and with it all that use it:
`DateTextLanes`, the stand-in `PlainDateLanes`, and the call in `TextColumn`, which gives 0 until
part b. In part b `TextColumn.fill` moves those values from `out` to `instant` and sets their bits
in the validity of `instant`; for a target that is no instant it gives 0 as the address.

**How many words**: `TextLanes.words()` of row 898 is one number a parser, and the load runs before
the parse. It becomes `words(int longest)`, asked for each block with the length of its longest
text, which the pre-pass takes from the offsets. Row 899 answers 2 whatever it is.

- **`TIMESTAMP_NTZ`**: the value as it is, with a `Z` too. Done.
- **`TIME(p)`**: for `p` below 6 the digits after the `p`-th are set to 0 by one `and` with a
  constant, after the test and before the arithmetic. That is the cut. Then times 1,000.
- **`TIMESTAMP`**, where the session's zone is not UTC, gets one more input of longs, of the new
  kind `TEXT_INSTANT`, filled by the same call. It is **null unless the row is an instant already**:
  a text with a `Z`, or an odd one that Spark's function has read. The compiler makes

  ```
  IfElse(IsNotNull(instant), instant, ToInstant(local, zone, EARLIER))
  ```

  from nodes that exist, with `Unmarked` around `local` under ANSI. A marked row is never an
  instant, so the guard sees it in its arm. `local` has the validity of the result, so a row with an
  instant is valid in both. In UTC `toInstant` gives its operand back, every value goes to the one
  column, and neither the second input nor the choice is made.

*Why two columns and not one with a bit beside it?* `ToInstant` computes on every lane and is chosen
by the range of its whole operand. One odd `9999-12-31 00:00:00+00:00` left in the operand is past
the end of the zone's table (`VarkaZoneTable.LIMIT`, the year 2100), and in a batch that needs the
table `VarkaEvaluatorBase.takeTable` (:789) would send all of it back. That breaks G2.

*Why not convert in the pre-pass?* It would need a second copy of the zone's steps in hand-written
vector code, with its choice of steps, its table and its tests. The node has all of that.
*Why not turn an instant back into a local time?* Item 2.

**The range comes after the fill.** `VarkaEvaluatorBase.prepare` fills the text inputs that an
operand of a zone node reads, then measures, then picks the kernel; `VarkaKernelRunner.fill` passes
over what the batch already has. `VarkaBatchRanges.measureColumn` takes the address of such an input
from the scratch. `VarkaOperandRange` reads through an `Unmarked` to its child.

**What `local` holds where it does not count.** Row 898 writes 1 into a marked row, a moment in
1970. In a column of this year that one row would stretch the range over every change of the zone
since then. The same goes for a row with an instant. So for a target with a zone the marked rows and
the rows with an instant get **the value of the first row of the batch that the lanes took as a
local time**, in a second walk over the two bitmaps, a whole word of 64 rows at once where all its
bits are set. With no such row it is 1 in all of them, and the range is one point.

So the range of `local` is that of the local times alone. The range of `instant` is asked for only
by a second zone node above the choice, as in `hour(CAST(s AS TIMESTAMP))`. It is measured over its
valid rows, as for every column. A year 9999 there is a value of that node, and may send the batch
back as it does for a typed column.

### 3.4 What is deliberately unchanged

The zone's nodes, their forms and steps. The cast of a date's text (899). Nanosecond timestamps,
`TIMESTAMP_NTZ(9)` and its like: their casts stay declined. Zones in a text other than `Z`. Patterns
(904). **Fractions of 7 to 9 digits**, which Spark cuts after the sixth: 27 to 29 bytes, which four
words hold, and three more bytes to test and to drop. A column written by a system with nanoseconds
is odd as a whole. 900c times one, and section 9 says what a reader would win. A text with a time
alone, which Spark reads as today's date: odd, and its value is that of Spark's function.

### 3.5 Registered op counts

No node is new. A cast to `TIMESTAMP` in a zone adds a load, a mask from the validity and a blend to
the kernel of the cast from `TIMESTAMP_NTZ`. Kernels without a text keep their bytes.

## 4. Files

| file | what | part |
|---|---|---|
| library: `L/DateTimeText.java`, `L/VChrono.java`, `L/LocalDateTimeVector.java`, `L/Faults.java` | 3.2 | L1, L2 |
| library: tests `DateTimeTextTest`, the sweep and `Fuzz`; `dev/mutants.txt`; `src/jmh` `ParseBenchmark`, `bench/results` | sections 5, 6 | L1, L2 |
| `CG/varka/TimestampTextLanes.java`, `TimeTextLanes.java`, `TextLanes.java`, `TextPatches.java`, `VarkaTextCast.java` | 3.3 | a |
| `CG/varka/DateTextLanes.java`, `TextColumn.java`; in the tests `PlainDateLanes.java` | the fourth address and `words(int)` of 3.3 | a |
| `CG/varka/TextColumn.java`, `EJ/VarkaEvaluatorBase.java`, `EJ/varka/VarkaKernelRunner.java`, `VarkaBatchRanges.java`, `CG/varka/VarkaOperandRange.java`, `VarkaDerivedKind.java`, `CG/VarkaTextCompiler.java` | 3.3, the zone | b |
| `sql/catalyst/src/test/java/.../codegen/varka/VarkaTextNeighboursSuite.java`, which 909b made | `TIMESTAMP_NTZ` and `TIME` in a, `TIMESTAMP` in b (`VARKA-909.md` 3.2), 10 lines each | a, b |
| `sql/varka/proofs/time_text.smt2` and its line in the README there | section 5 | a |
| `sql/core` tests: sections of `VarkaTextCastBenchmark`, results, the constants a width | section 6 | c |

**Lists kept by hand**: as in `VARKA-899.md` 4, now with the names `timestamp`, `timestamp_ntz`,
`to_timestamp`, `try_to_timestamp` and `to_time` without a pattern, as far as they are casts.

## 5. Tests, and what each is for

In the library, against the JDK:

- **Every second of a day**, and every fraction of 1 to 3 digits, by both forms. Fractions of 4 to 6
  digits are drawn, 10 million.
- **Lengths 0 to 32, and 264 to 283**, whose low bytes are 8 to 27; each byte changed to any value.
  *The long ones fail if a length is cut to a byte.*
- **Three words and four agree** on every text of 19 to 24 bytes, and three report 25 and more.
- **A `Z` and a `+00:00`** after each length, in the middle, twice, one after the other, `-00:00`,
  and as `z`; and the parsers alone with any bytes past the length. *Fails if a byte past the length
  is looked at.*
- **Planted faults**: a second of 60, an hour of 24, the length 20 taken, the fill left out, the
  separator not looked at, `F` with three words shifted by 16.

In Varka:

- **`TimestampTextLanesSuite`, `TimeTextLanesSuite`** (a; twins at 128 bits): against Spark's
  functions, a value or nothing; the share of accepted rows is the one that was drawn. `TIME(0)` to
  `TIME(9)` with fractions of 0 to 9 digits. *A `p` of 5 with a sixth digit of 9 fails if the value
  is rounded.* By name, each asked of Spark: `2020-01-01 12:34:56.`, the same with a `Z`,
  `2020-01-01T12:34Z`, `2020-10-01Z`, and a no-break space before the `Z`. *They fail if the `Z`
  is taken off and the rest is not tested.*
- **`VarkaTimestampFromTextSuite`** (a, grows in b): the casts in the three modes as an output, in a
  filter, in `CASE`, and with `max` over a subquery. Each query has its Varka node, and the count of
  batches that went back is asserted. An ANSI query with a bad text stands alone and asserts
  Spark's error.
- **`zones`** (b): Los Angeles, `Pacific/Apia`, `Asia/Kolkata`, `+05:30` and UTC. For each: times in
  a gap, in a repeated hour, and a second on both sides, each batch served by the kernel, which the
  test counts; and among them odd texts with a zone of
  their own, **above all `2024-11-03 01:30:00-08:00` beside `2024-11-03 01:30:00`**. *The first
  fails if the instant of a patch goes through the zone again.* The same pair once more with
  `2024-11-03T09:30:00Z`, which the lanes read, and a batch where every text has a `Z`.
- **`a far year beside this one`** (b): a batch whose local times need the table, with one
  `9999-12-31 00:00:00+00:00`, and once with one `9999-12-31T00:00:00Z`. The kernel serves it.
  *Fails if an instant is left in the operand of `ToInstant`.*
- **`a field of a cast`** (b): `hour(CAST(s AS TIMESTAMP))` and a cast of it to `DATE`, which put a
  second zone node over the choice. The kernel serves the batch. *Fails if the range of the
  second node leaves out the rows of `instant`.*
- **`a marked row does not stretch the range`** (b): `s <> '' AND CAST(s AS TIMESTAMP) > t`, one
  empty string in a batch of this year: the kernel serves it with the steps of a batch without one.
- **`one fill a batch`** (b): a counter in the test's parser. *Fails if the input is made twice, or
  once for each kernel of the ladder.*
- **The proof**, `time_text.smt2`: for each place of the clock and the fraction, a byte that the
  layout does not allow sets a high bit, whatever the other bytes and the length are; and the
  arithmetic gives the number for all digits. *Its planted fault*: the room for a minute set to 60.

## 6. The measurement

**In the library**: `ParseBenchmark` for the three parsers, 19 bytes with three words and with four,
lengths 19 to 26 mixed, and 20 bytes with a `Z`, at 128, 256 and 512 bits and on Arm.

**In Varka**: new sections of `VarkaTextCastBenchmark` (898f), which asserts the plan of each arm.
The rules of a run are `VARKA-898.md` 6's. Arms: row path, `LANES`, `WORDS`. `v` is the cast, in
`SELECT max(v) FROM (SELECT .. AS v FROM t)`.

| section | the cast, the odd texts | odd rows |
| :--- | :--- | :--- |
| `TIMESTAMP_NTZ`, 19 bytes | `CAST` under ANSI; `2024-1-5 10:15:30` | 0, 1, 10% |
| the same | `TRY_CAST`; half that, half `hello` | 1, 100% |
| `TIMESTAMP_NTZ`, 19 to 26 bytes, as Spark writes them | `CAST` under ANSI | 0 |
| `TIMESTAMP` in Los Angeles, one year | `CAST` under ANSI; `2024-12-29 10:15:30+02:00` | 0, 1% |
| the same, twenty years | `CAST` under ANSI | 0 |
| the same, one year, every text with a `Z`; and with `+00:00` | `CAST` under ANSI | 0 |
| `TIMESTAMP_NTZ`, 9 digits of a fraction | `CAST` under ANSI | 100% |
| `TIME(6)`, 8 bytes, and `TIME(3)`, 10 to 15 | `CAST` under ANSI; `10:15` | 0, 1% |
| `s <> '' AND CAST(s AS TIMESTAMP) > t` | `CAST` under ANSI; a tenth of the texts empty | 0 |

One more arm in the first section: the kernel that always loads four words.

**The rules**, for each width and each of the three types apart: those of `VARKA-899.md` 6, with the
first section of the type for rule 1. And: **three words** are loaded for a block whose longest text
has at most 24 bytes only if that saves 0.05 of the first section; else four are always loaded.

### 6.1 Predictions, registered before the run

1. At 512 bits the parse takes 3 to 4.5 ns a row with its load. The experiment takes 2.542 for 19
   bytes with three overlapping words (`results/vechrono-parse-forms.txt`), and the fraction and the
   fourth word come on top.
2. **The step to an instant costs less than the parse**, under 1 ns a row for one year. `PLAN.md`
   section 4 said the opposite. The library's own runs give 0.17 to 0.35 ns for it at 128 and 512
   bits for a year (its `bench/results/README.md`, "Local time to UTC").
3. The cast to `TIMESTAMP` gains more over the row path than the one to `DATE`, since Spark builds
   the array of fields, the zone's objects and the instant for each row.
4. At 256 bits `LANES` wins over `WORDS`, by less than for dates.
5. Three words against four: about 0.3 ns, so the rule decides for the choice by block.
6. The `Z` costs under 0.3 ns a row in a column without one.

## 7. Risks

1. *The fill before the measure* changes the order of `prepare` for every batch with a text in a
   zone. A fault in the middle must leave nothing half done: the next batch fills again. Part 900b
   has a test that throws from the pre-pass and goes on.
2. *The ladder's first batch.* Warm-up copies arguments from the first batch's ranges
   (`EJ/VarkaEvaluatorBase.java:1349`). The text inputs must be there by then.
3. *Shifts by lanes at 128 bits* may have no instruction. Then `WORDS` is the form there, and the
   rule finds it.
4. *A cast of a column that is never null in the schema.* The result of `TRY_CAST` is nullable all
   the same. The suites have such a column.

## 8. Sequencing

L1 and L2 in the library after 899's L2; 900a after 899a and L2; 900b after 900a; 900c last.

**Check again before you start:**

- `VARKA-899.md` section 9: the shape of the methods as merged, the name `REPORTED`, the forms by
  width, and the shape of `LocalDateVector`, which `parseFrom` follows;
- `VARKA-898.md` section 9, and `TextLanes`, whose `words` changes here;
- `VARKA-896.md` section 9: the shares of timestamps and times, the bar, and the queries over `stz`
  and `stz0`. If they are not to be built, `lengthBeforeUtc` and its tests are left out, and the
  rest stays;
- `VarkaEvaluatorBase.prepare` and `VarkaBatchRanges`, which milestones 10 and 11 may have moved,
  and whether another row has made computed inputs measurable;
- `parseTimestampString`: a change in Spark's own list of layouts.

| part | title | lines |
| :--- | :--- | ---: |
| L1 | `[VECHRONO-<issue>] Read a date with a time from text, one at a time`: the plain forms, the fraction, the two endings, the upper level, tests, faults | 560 |
| L2 | `[VECHRONO-<issue>] Read eight timestamps at once`: the vector methods, sweep, mutants, benchmark and results | 500 |
| 900a | `[VARKA-900] Cast text to local timestamps and times in a kernel`, branch `varka-900a-ntz-and-time`: 320 of code, 390 of tests, 50 of the proof | 760 |
| 900b | `[VARKA-900] Cast text to timestamps in the session's zone`, branch `varka-900b-session-zone`: 310 of code, 410 of tests | 720 |
| 900c | `[VARKA-900] Choose how each machine reads timestamps`, branch `varka-900c-forms`: the sections, the runs, the constants, section 9 | 250 |

The `Z` is about 150 of these lines: 60 in the library, 20 in 900a, 70 in 900b. `+00:00` adds 70.

Commands: `build/sbt 'catalyst/testOnly *TextLanes* *VarkaOperandRange*'`, then `build/sbt
'sql/testOnly *VarkaTimestampFromText* *VarkaTimestampZone*'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
