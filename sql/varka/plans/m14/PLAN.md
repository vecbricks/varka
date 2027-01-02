# Varka Milestone 14 Plan: reading typed values from text, and writing dates as text

*Opened 1 January 2027, while milestone 9 runs. The owner answered its four questions the same day
(section 8), and this text follows the answers. The milestone starts after milestone 13, and nothing
of it starts earlier. The rows have letters, and since 1 January 2027 the numbers 896 (A) to 910
(R); section 4 has both. Varka was read at `7ce4e0dafcf`, Apache Spark at its master `31f8d35c3283`
of the same day, and vechrono at `1565f0ec58dc`. Spark's lines move, so each row counts them again
before it starts.*

Words used below:

- **Lane**: one value's place in a vector register. 512 bits hold eight lanes of 64 bits.
- **Accepted text**: a text that a kernel reads itself, because its layout is one the kernel knows.
  **Odd text**: any other. Odd does not mean wrong: `2026-1-5` is a good date for Spark.
  **Odd value**: a date or a time that a kernel does not write itself, like one in the year 12026.
- **Word**: eight bytes of a text in one long. A text of 10 bytes is two words and a length.
- **Pre-pass**: a loop that fills a typed column before the generated kernel runs over the batch.
  Varka has it as a *derived input* (`VarkaDerivedInput`), and `next_day` uses it today.
  **Post-pass**: its mirror, a loop after the kernel that turns a typed column into text.
- **The row path**: Spark's own code for the same expression.
- **Guard**: a test inside a kernel that gives the whole batch back to the row path when a row
  fails it. **Arm**: one branch of an `IF` or `CASE`. A guard *qualified by an arm* looks only at
  the rows that take this branch.
- **Pattern**: the letters that say how a date looks as text, such as `dd/MM/yyyy`.
- **vechrono**, or *the library*: our Java library of vector algorithms for dates and times, in its
  own repository. Varka ports its kernels.
- **Rows of other milestones** named here: 820, strings of up to 16 bytes as keys (its part 820a
  chooses the load); 366, the exact cast of a decimal to a double; 699, timestamps with nanoseconds;
  856, strings read from Parquet; 865e, strings written to Parquet.

## 1. The question, and what "done" means

**Can Varka turn text into typed values, and dates and times into text, several at once, with
exactly Spark's answer?** Today no kernel reads a string as a value, and none writes one. An output
or a filter over `CAST(s AS DATE)` is left to Spark, and so is an output of `date_format(ts,
'yyyy-MM')`.

**The owner's decisions** of 1 January 2027 are in section 8: casts, related functions and the
datetime formatter; all parsers in vechrono; nothing before the milestone opens; after milestone 13.
They lift, for this list of functions only, the decision of 14 October 2026 that kept everything
with a `STRING` input or output out of milestone 9. Standing decisions that hold here: the gain
counts at 512 bits first, and no kernel may get slower at 256 or 128 (milestone 11, decision 11); a
default may differ by vector width.

### 1.1 Goals

- **G1. Spark's answer, in both directions.** *Done when* the fuzzers of 6.1 have run seven nights
  with no open difference in value, null, error class, error message or query context, and Spark's
  own suites for the functions taken pass with Varka on.
- **G2. One odd row leaves alone.** *Done when* a batch with odd rows still runs in the kernel, and
  the query's extra time at 1% and at 10% odd rows is no more than what Spark's own function takes
  for those rows plus 10%. Only an error that Spark raises too, or a shape on row C's short list of
  guards that stay too wide, may send a whole batch back.
- **G3. Text in.** *Done when*, at 512 bits, for each query of row A that reads dates, timestamps,
times, integers, decimals or doubles from text, one of two holds against the newest feature release
of Spark. Where the conversion is at least two thirds of the query there, the query takes at most
half the time. Where it is less, what the conversion adds to the query is at most a quarter of what
it adds in Spark: if it is a third of a query, even a free kernel leaves two thirds. Row A may raise
this bar for a type before its kernel is built. It may not lower it.
- **G4. Text out.** *Done when* the same bar holds for each query of row A that turns a date, a
timestamp or a time into text, with the strings read by the consumer.
- **G5. Never slower.** *Done when* no query of row A "loses" (`m12/PLAN.md` 6.1) against the row
  path at 512, 256 and 128 bits, and no kernel does in its own benchmark with 0%, 1%, 10% and 100%
  odd rows. Each row that brings a kernel runs the four shares for at least one of its functions.
  Long strings are run once, in row C's benchmark, since all parsers share one load and one way to
  give up.
- **G6. One load and one writer.** *Done when* every parser here reads its bytes through
  `StringLoadOps` of row 820, every string column is written by row S's class, and a test fails for
  a second one of either.
- **G7. The library first.** *Done when* each algorithm of this milestone is merged in vechrono,
  with its test against the JDK and its benchmark at three widths, before the Varka row that ports
  it. Exceptions are listed in 3.5.
- **G8. The post**, with the same columns cast by other engines. Losses are shown.

### 1.2 The functions, in and out

Read from `FunctionRegistry.scala` of Spark's master: every entry that turns text into a number, a
date or a time, or a date or a time into text.

| function | what Spark calls | in |
| :--- | :--- | :--- |
| `CAST`, `TRY_CAST`, `::` and the names `date()`, `int()`, ..., text to `DATE`, both timestamps, `TIME` | `Cast`, the functions of 2.1 | D, E |
| the same, to `TINYINT` ... `BIGINT`, `BOOLEAN` | `Cast` | F |
| the same, to `DECIMAL` of up to 18 digits; `DOUBLE`, `FLOAT` | `Cast` | G, H |
| `to_date`, `try_to_date` with a pattern | `Cast(GetTimestamp(s, p))` | I |
| `to_timestamp`, `_ltz`, `_ntz`, `try_to_timestamp` with a pattern | `GetTimestamp` | I |
| the same six without a pattern | the casts above | D, E |
| `to_unix_timestamp`, `unix_timestamp` of a text, with or without a pattern | `ToUnixTimestamp`, `UnixTimestamp`; without one, the pattern is `yyyy-MM-dd HH:mm:ss` and not the cast's grammar | I |
| `to_time`, `try_to_time` | `Invoke` of `ToTimeParser`; without a pattern, the cast's grammar, cut to 6 digits | E, I |
| `CAST` of `DATE`, both timestamps, `TIME` to `STRING`, and the name `string()` of them | `DateFormatter`, `TimestampFormatter`, `TimeFormatter` | T |
| `date_format`, and `to_char`, `to_varchar` of a date or time, which become it | `DateFormatClass` | U |
| `from_unixtime` | `FromUnixTime` | U |
| `dayname`, `monthname` | a name of the JDK in the US locale | U |
| `to_number`, `try_to_number` | `ToNumberParser` | V |

A function that takes a date and is given text, such as `year(s)` or `date_add(s, 1)`, has a `CAST`
put in by the analyzer, so it gains from rows D and E with no work of its own.

**Left out, and why:**

| function | why |
| :--- | :--- |
| `CAST` of numbers and booleans to `STRING`; `to_char` of a number, `format_number`, `format_string`, `printf`, `conv` | the owner did not name them. Integers would be about 700 lines over row S; a double needs the shortest digits that read back, a harder problem. *A reading of the owner's words, 8.2* |
| text to or from a timestamp with 7 to 9 digits, also by the third argument of `to_timestamp` | the value has two words, and its forms are row 699's. A later row, once those are used |
| text to `DECIMAL` of more than 18 digits | two words a value; the same |
| text to intervals and back, `make_interval` | no lane form of the calendar interval; rare in data |
| text to `BINARY`, `to_binary`, `hex`, `unhex`, `base64`, `encode`, `to_char` of binary | bytes, not a value to parse |
| `make_date`, `make_timestamp`, `timestamp_seconds`, `date_from_unix_date`, `unix_micros` and their kin | numbers to dates and back: milestone 9's |
| `next_day`, `trunc`, `date_trunc`, `extract`, `convert_timezone`, `from_utc_timestamp`, `to_utc_timestamp` | their text is an option, not data |
| `current_timezone`, `window`, `time_bucket`, `uuid_extract_timestamp` | no text is parsed by pattern |
| a written text as the input of another expression: `date_format(ts, 'yyyy-MM') = '2026-12'`, `concat`, an `IF` over it | 3.6 writes outputs only, and no string enters the IR. Such a query stays on the row path, as today. An equality with a literal of up to 16 bytes could compare words, as row 820's filter does; a later row |
| `LIKE`, `split`, `str_to_map`, URLs, `VARIANT`, XML, `xpath_number` | other work, no milestone |
| `from_csv`, `from_json`, `get_json_object`, `to_csv`, `to_json`, the CSV and JSON sources | a later milestone (section 9) |

Also out: strings of more than 16 bytes as keys (row 821), and nested columns.

## 2. What exists today

### 2.1 What Spark does

**The casts from text.** Each is called once a row.

| cast to | function | what it accepts beyond the plain form |
| :--- | :--- | :--- |
| `DATE` | `SparkDateTimeUtils.stringToDate` (:577), ANSI :642 | spaces around; a sign; a year of 4 to 7 digits; `2026`, `2026-1`, `2026-1-5`; after the day a space or `T` and then anything |
| `TIMESTAMP` | `stringToTimestamp` (:925) over `parseTimestampString` (:711) | the above but for a year of 4 to 6 digits and the end: a space or `T` must be followed by a time; 1 or 2 digits a field; any number of digits of a fraction, those after the sixth dropped; any zone id; a time alone, which means today |
| `TIMESTAMP_NTZ` | `stringToTimestampWithoutTimeZone` (:990) | the same, but a time alone is rejected, and a zone is accepted and ignored |
| `TIME` | `stringToTime` (:1101), the same parser | 1 or 2 digits a field, a fraction, `AM` and `PM`; no zone |
| `INT`, `BIGINT` and smaller | `UTF8String.toInt`, `toLong` (:2130) | spaces around; a sign; without ANSI a fraction, which is checked and dropped: `'1.9'` is 1 |
| `DECIMAL` | `Decimal.fromString` (:694), then `changePrecision` | all that `java.math.BigDecimal` does, an exponent too |
| `DOUBLE`, `FLOAT` | Java's `toDouble`, then the words `inf`, `infinity`, `nan` | spaces, an exponent, hexadecimal, a `d` or `f` at the end |
| `BOOLEAN` | `StringUtils.isTrueString`, `isFalseString` | `t`, `true`, `y`, `yes`, `1` and their opposites, in any case, with spaces |

`DATE` and `TIMESTAMP` are not the same grammar: `2026-12-29Txyz` is a date and no timestamp. Under
ANSI a wrong text raises `CAST_INVALID_INPUT` with the query context. Without ANSI, and in
`TRY_CAST`, it gives null.

**With a pattern** Spark uses a `DateTimeFormatter` of the JDK. `DateTimeFormatterHelper` builds it:

- The style is strict, so 30 February is an error. The letter `y` is changed to `u`, unless the
  pattern has an era `G`. Upper and lower case are the same. The locale of every function here is
  US.
- **Reading and writing differ.** When reading, `SSS` takes one to three digits. When writing, it is
  always three.
- A field that the pattern does not have is taken from 1970-01-01 and hour 0.
- Some letters are refused (`Y`, `w`, `e`, `A`, `n` and others), and for reading also `E` and `Q`.
- Formatters are kept in one synchronized map of 128. With a pattern that is a literal the
  expression takes its formatter once. With a pattern from a column each row asks the map.
- `spark.sql.legacy.timeParserPolicy` is `CORRECTED` by default. Only under `EXCEPTION` does a
  failed text also try the old parser and raise `SparkUpgradeException`. Under `LEGACY` the old
  parser works.

**The zone is in more than it seems.** `date_format` takes no `DATE` and no `TIMESTAMP_NTZ`: both
are first cast to `TIMESTAMP` in the session's zone. `to_date(s, p)` makes a `TIMESTAMP` and casts
it back. Samoa had no 30 December 2011, so in `Pacific/Apia` the day `2011-12-30` comes out of
either as the 31st. `CAST(s AS DATE)` has no zone and keeps the 30th.

**The casts to text.** A date is `yyyy-MM-dd`. A timestamp has a space in the middle and a fraction
without its last zeros: 19 bytes, or 21 to 26. A `TIME` has 8 bytes, or 10 to 15 with a fraction of
microseconds. A year above 9999 or below 0 has a sign and may have more digits. Every one makes a
`String` and then a `UTF8String` a row.

### 2.2 What is measured

**Spark's own benchmark**, on the EPYC 7763, in ns a row, from
`DateTimeBenchmark-jdk25-results.txt`. It is of Spark's master and not of a release:

| what | the whole query | what it has besides |
| :--- | ---: | :--- |
| `to_date(s, 'yyyy-MM-dd')` | 561.5 | 106.7 to build the text |
| `to_timestamp(s, 'yyyy-MM-dd HH:mm:ss.SSS')` | 589.0 | 89.9 to build the text, whose fraction has 1 to 3 digits |
| `to_unix_timestamp`, the same | 590.7 | the same |
| `from_unixtime(n, 'yyyy-MM-dd HH:mm:ss.SSSSSS')` | 244.9 | only the count of the rows |
| `date_format(d, 'MMM yyyy')` | 272.4 | 60.0 to make the date |

So a pattern costs Spark some hundreds of nanoseconds a row, in both directions. **The casts are in
another file**, `TimestampNanosBenchmark-jdk25-results.txt`, from the same CPU:

| what | the whole query | what it has besides |
| :--- | ---: | :--- |
| `CAST(s AS TIMESTAMP_NTZ)`, 6 digits of a fraction | 201.2 | building the text |
| `CAST(t AS STRING)`, `TIMESTAMP_NTZ`, whole seconds | 288.1 | making the timestamp; the file's `CAST(t AS DATE)`, which makes it too, is 102.6 |

So reading by a pattern costs about 455 to 500 ns without the text's making, and the cast at most
201: **a pattern is the dearest way to read, by more than twice**. Writing a timestamp by the cast
costs about 185 or more. The numbers 106.7 and 89.9 above are for building the text, and no cast is
in them. **No benchmark here times `CAST(s AS DATE)` or `CAST(d AS STRING)`.** Row A does, before
anything is built.

**vechrono's experiment** (its issue 124; all of it in `results/vechrono-parse-forms.txt`), in ns a
row for texts that are all of the one layout. It is recorded here and not repeated before the
milestone opens:

| CPU and width | what | `plain` | `words` | `lanes` | `loads` in it | `lanes` faster than `plain` | than `words` |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| EPYC 7763, 128 bits | date | 23.027 | 9.514 | 7.503 | 2.023 | 3.1x | 1.3x |
| | date and time | 40.664 | 12.507 | 9.422 | 2.577 | 4.3x | 1.3x |
| Arm Neoverse N2, 128 bits | date | 19.235 | 8.328 | 8.619 | 1.797 | 2.2x | 0.97x |
| | date and time | 30.408 | 11.636 | 12.325 | 2.347 | 2.5x | 0.94x |
| EPYC 9V45, 512 bits | date | 14.617 | 6.234 | 1.925 | 1.351 | 7.6x | 3.2x |
| | date and time | 24.092 | 8.033 | 2.542 | 1.540 | 9.5x | 3.2x |

`plain` reads one text a byte at a time. `words` does the arithmetic of `lanes` for one text in
plain longs. What these numbers show, and what not:

- **At 512 bits the arithmetic is nearly free, and the load is not**: 1.351 of 1.925 ns is spent on
  bringing the bytes into lanes. At 128 bits it is about a quarter.
- **At 128 bits most of the gain is the better arithmetic and not the lanes.** On Arm the one-at-a-
  time form is a little faster.
- **There is no run at 256 bits**, the width of the house's reference machine.
- Rows in another layout are reported and not parsed, so their cost is missing. One run a CPU;
  kernels alone, no nulls, no query. **Nothing of this kind is measured for writing.**

### 2.3 What Varka has

- **The load is planned.** Row 820 (`m10/VARKA-820.md` 3.1) builds `StringLoadOps`: a string of up
  to 16 bytes becomes one or two words and a length, in one of three forms that its part A chooses.
- **The date kernel is designed.** `m5/PLAN.md` item 8 has it.
- **No plan makes a kernel that writes strings.** `m10/SCOPE.md` item 66 says that a string output
  needs "offsets and bytes, or a fixed width", and asks for a recorded decision. Milestone 10 has no
  string functions. Row 856 fills a string column from Parquet: its `Offsets` turns lengths into
  offsets over nulls, and its data buffer grows. Row 865e writes such a column to Parquet.
- **The shape of a formatter is noted.** `m10/SCOPE.md` item 10 and its section 6 name ClickHouse's
  `formatDateTime`: prepare the pattern once, fill the output with a template, put the digits in.
- **Derived inputs** are filled before a kernel. Under ANSI the one for `next_day` gives the whole
  batch back for one bad name, which is what 3.3 must do better. Every one that is computed is an
  int today. Row C adds longs, doubles and a bitmap.
- **From days and microseconds to fields and back, and the session's zone**: milestone 9's kernels.
- **Exact decimal to double**: row 366 (`m9/VARKA-366.md`), after Mushtak and Lemire.

## 3. Design

### 3.1 The rule for every kernel here

**A kernel takes a text or a value only if it is on the kernel's list, and for everything on that
list its answer is Spark's. All else goes to Spark's own function.** So correctness has two halves,
and both can be tested: what is taken is right, and nothing else is taken. The list grows only when
a measurement shows that real data needs it.

**"No parity on corrupt inputs" does not apply here.** That house rule is about inputs that Spark's
own writers cannot produce. A malformed text is a normal input, and its null or its error is the
feature. Odd accidents of Spark's are kept too, like the date `2026-12-29Txyz`.

### 3.2 Bytes into lanes: one load

Row 820's forms are the load. Row B asks for more words **there**, in `StringLoadOps`: a third and a
fourth, for texts of 17 to 32 bytes. A timestamp has 19 bytes, and 26 with six digits of a fraction.

One more form is worth a trial. When all texts of a block have one length, which the offsets tell
before any byte is read, the addresses are known, and one wide read with a byte shuffle could bring
several texts at once into lanes. `m5/PLAN.md` item 8 names it. Nobody has timed it in Java. It is
tried in the library's benchmarks; if it wins, it becomes a fourth form of `StringLoadOps`, and
string keys of `CHAR(n)` gain too.

### 3.3 One odd row leaves, and the batch stays

The pre-pass writes the typed column, the validity and a bitmap of the rows it accepted. Then it
walks the zero bits of that bitmap that are not null rows. For each it calls **the same Spark
function that the row path calls** and writes the answer into the same column. The kernel that
follows sees one full column and never knows.

```
text        2026-12-29   2026-1-5   hello   2026-12-31
accepted         1           0        0          1          the lanes
from Spark       -         20458     null        -          one call each
column        20816        20458     null      20818        one kernel over all four
```

**When Spark would raise**, the pre-pass must not. It fills the column for rows that a filter, an
`AND` or a `CASE` may never ask for, and Spark raises nothing for those. So it marks the row in an
*error bitmap*, and the kernel reads the bitmap as a guard. If a row that is marked is really read,
the batch goes back, and Spark's own code raises the right error at the right row with its query
context. The query ends there, so the cost does not matter.

**The guard must see only the rows that Spark reads.** Varka qualifies guards by the arms of `IF`
and `CASE` and by nothing else (`collectArmContexts` in `varka/Analysis.java`). A cast to the right
of an `AND`, or above a filter, has an unqualified guard: the batch goes back for a row that Spark
never parses. The answer is right and the time is lost, which breaks G2 for the common
`s <> '' AND CAST(s AS DATE) > d`. So row C also qualifies a guard by the left side of an `AND`
(where it is not false) and of an `OR` (where it is not true), and by the filter below a projection.
What stays too wide is listed there. A metric counts batches that went back though the row path
raised nothing, and the fuzzer fails on one in a shape that is not on that list.

*Corrected on 1 January 2027, from `VARKA-898.md` section 2: the filter node that gives batches to a
projection has removed the rows before the pre-pass, so that guard needs nothing. What is missing
there is a copy of the strings that the filter keeps into an Arrow vector; without it the projection
takes the row path. Row C's size is about 3,400 lines and not 900, and that plan has the reasons.*

**When most rows are odd** the lanes are wasted work. After a batch with more than half of its rows
odd, the next batches of that column skip the lanes, and every 64th batch tries again. The waste is
then one load and one test a row in few batches, and G5 tests it at 100%.

**Writing has the same rule.** An odd value is formatted by Spark's own formatter and put at its
place (3.6).

### 3.4 The kernels that read

| type | accepted at first | the arithmetic | then |
| :--- | :--- | :--- | :--- |
| `DATE` | `yyyy-MM-dd`, 10 bytes | digits to fields, fields to days | the check of the day in its month |
| `TIMESTAMP_NTZ` | `yyyy-MM-dd HH:mm:ss`, space or `T`; then a fraction of 1 to 6 digits | the same, more words | |
| `TIMESTAMP` | the same, in the session's zone; then a `Z` or `+00:00` at the end | the same | milestone 9's kernel from local time to an instant |
| `TIME` | `HH:mm:ss`, then a fraction of 1 to 6 digits | the same | the fraction is cut to the precision of the type, as Spark does |
| integers | a sign and digits whose value is below `10^18`; zeros in front do not count | pairs, fours, eights of digits in one long | the range of the type |
| `DECIMAL(p <= 18, s)` | a sign, the same with a point | the digits without the point, times a power of ten; with more than `s` digits after the point, rounded half up by a division | the bound of the type: before the product, or after the rounding |
| `DOUBLE`, `FLOAT` | the same, at most 22 digits after the point; an exponent in a last part | digits and scale as for a decimal, then row 366's, in its arm for the type | |
| `BOOLEAN` | the ten words, in either case | a compare of one word and a length | |

- **The machine chooses the form.** At 512 bits `lanes`. At 128 bits `lanes` on x86, where it was
  1.3 times faster, and `words`, one text at a time, on Arm, where it was not. At 256 bits a run
  decides.
- *Corrected on 1 January 2027 by the plans of rows E and F:* Spark cuts the zeros at the end of a
  fraction, so 3 or 6 digits alone would leave a tenth of its own texts odd; and `True` and `TRUE`
  cost one operation more. The step from a local time to an instant chooses its form by the range
  of the batch, which is measured today before a text is read; row E changes that.
- **A double is right by the last bit or it is odd.** Up to 18 digits that count is row 366's
  domain. It takes the scale as a constant of the kernel, and in a text every row has its own. So
  the power of ten comes from a table by the row's scale, 0 to 22, and the proof is made again with
  that. The well-known shortcut (a whole number below `2^53` divided by a power of ten up to
  `10^22`) is exact too, and is its fast arm. The sign is set last, on the double, so that `-0.0`
  keeps it.
- **A float is rounded once, from the digits**, by row 366's arm for floats and never through a
double: `'1.00000005960464478'` is `1.0000001` in Spark, and through a double it would be 1. Its
shortcut is narrower: a whole number up to `2^24` and a power up to `10^10`. *Row H's plan has a
wider one:* a quotient that is rounded to odd as a double, and then once to a float.
- **A decimal's digits are bounded before they are multiplied.** `'18'` as `DECIMAL(18,18)` would be
18 times `10^18`, which overflows a long into a number that looks valid. With at most `p - s` digits
before the point the product is below `10^18`. A longer text is odd, and Spark says null or raises.
- **A dictionary column is parsed once per distinct text**: the same pre-pass, over the dictionary.
  No vector that Varka reads today has codes, so no row of this milestone builds it. Row 858 of
  milestone 12 brings such vectors, and row Q's plan asks again whether it goes there.
- **Parsing stays a pre-pass.** Fused into the generated kernel it would save one store and one load
  from the cache and make a larger kernel. It would pay most when a CSV file is read under a filter,
  and CSV is not in this milestone, so no row tries it.

**Patterns.** A literal pattern is turned into constants for one kernel: which bytes are digits,
which byte stands where a separator does, and where each field is moved before the arithmetic. So
the pattern is data, and one kernel serves them all. `to_number` has the same shape seen from the
right: in `$9,999D99`, where `D` is the point, the point, the commas and the sign stand at fixed
places counted from the end, when the text has every digit after the point and the sign that the
format allows. A text without them is right for Spark too, and is odd here.

### 3.5 The library first

vechrono's rule of 23 December 2026 (`m9/VARKA-679.md` 4.0b) holds: an algorithm is built there,
held to the JDK and measured, and the Varka row then ports what won. It waits for the library's pull
request and not for its release. No Varka kernel calls the library at run time; the tests do, and
only from a released version.

**What changes in the library.** Its `PLAN.md` says today "Never here: no parsing, no formatting",
and `README.md` and `docs/USING.md` say the same. Row D's first pull request there changes the three
texts with the owner's date. This branch does not.
*Corrected on 1 January 2027: five texts say it, `llms.txt` and `package-info.java` too
(`VARKA-899.md` section 2).*

**The border is the word.** The base level takes the words and the length of each text, and gives
values and a mask of the accepted ones. Writing is the mirror: values in, words and lengths out. So
the library knows nothing of Arrow, and Varka brings its own load and its own writer. The upper
level works over an array of bytes with offsets, for the library's other users.

**The contract for dates and times.** For each text that the library accepts, the value is the one
`java.time` gives for the same formatter on the same JVM; for each value it writes, the text is.
What it does not accept it reports, and the caller decides. Two families of layouts:

| family | defined as | examples |
| :--- | :--- | :--- |
| the JDK's | `ISO_LOCAL_DATE`, `ISO_LOCAL_DATE_TIME`, `ISO_LOCAL_TIME`, and `ofPattern` with fields of fixed width, in the strict style | `2026-12-29T10:15:30` |
| Spark's, the named second form | `DateTimeFormatterBuilder` calls written out in the tests | a space in place of `T`; a fraction without its last zeros |

Spark's wider habits need no form of their own. One to three digits for `SSS`, fields taken from
1970, and short fields only matter for texts that are odd or are settled when the pattern is
prepared. The change from `y` to `u` is made by Varka, as Spark makes it. The strict style matters:
the JDK's `ofPattern` alone reads 30 February as the 28th.

**Numbers get a package of their own** in the library, `io.github.vecbricks.vechrono.numbers`, with
another contract: `Long.parseLong`, `new BigDecimal(text)` and `Double.parseDouble`. It needs none
of the package for dates. The cost, honestly:

- The library says in its name and its first sentence that it is about time. A reader who finds
  decimals there is surprised, and one who looks for a number parser does not find it.
- Its strongest tests, the ported ones and the sweep over all days, say nothing about numbers.
- Once released under this name, the package can move elsewhere only by breaking its users.
- What we get: one place for the builds, benchmarks at three widths and the night's fuzz, and one
  code for digits, which dates and numbers share.

**Exceptions to "the library first":**

- **Row 366's proof and table** are in Varka, where its branch began them. *Corrected on 1 January
  2027:* this said that milestone 10 needs the row. Its own file says that none of the six targets
  does, so row H counts on nothing from it: it builds the rounding in the library first, like every
  other, and has a part for the proof.
- **Booleans** stay in Varka: the JDK has no such function, and the ten words are Spark's own.
- **Row C's stand-in**, a plain kernel for dates that the odd rows are tried with, is test code and
is never shipped. Row D's kernel replaces it.
- **The load and the writer over Arrow's memory** are Varka's, by the border above.

The sources of `java.time`, ThreeTen, Joda-Time and cctz stay closed. The Javadoc and the running
JDK are what we may use.

### 3.6 Writing a column of text

This is new for Varka: every output of a kernel has a fixed width today.

**The kernel does not change.** In `SELECT CAST(date_add(d, 1) AS STRING)` the kernel computes the
date, as now, into a column that is not shown. The post-pass turns it into text, only for rows that
passed the filter. So no string enters the IR.

**The form of the column** is Arrow's: 32-bit offsets and bytes, in a `VarCharVector`, as rows 820
and 856 read and write it. This is the decision that `m10/SCOPE.md` item 66 asks for, and row S
records it with its numbers. There are two cases:

```
fixed width     date        20816        null     20818
                text        2026-12-29            2026-12-31
                offsets     0         10         10          20        10 a live row

changing width  time        10:15:30.5            10:15:31
                written     10:15:30.500000       10:15:31.000000
                lengths     10                    8                    zeros at the end cut
                offsets     0                     10        18
```

- **Fixed width**: most patterns and the cast of a date. The offsets need no lengths, and without
nulls they are multiples of the width. This holds only for a batch without an odd value, which the
kernel's test tells before anything is written. With one (`+12026-01-01` has 12 bytes) the batch
takes the other way.
- **Changing width**: the casts of timestamps and times, and any batch with an odd value. The lanes
  write all digits into words and count the zeros at the end. Then the lengths become offsets
  through row 856's `Offsets`. Then each row stores its words in full and the next row overwrites
  what was too much. So rows are written from first to last, and the buffer has 32 bytes to spare.
- **An odd value** makes its text by Spark's formatter first, so that its length is known with the
  others. Its bytes are put in on the same walk.
- **A batch too large** for 32-bit offsets goes to the row path.

**Three ways to put the words into memory** are the trial: store the lanes in an array and write
each text with two plain stores; pack several texts with one byte shuffle and store them at once;
and pack them with a mask of the bytes that count. The second is the mirror of 3.2's trial.
*Corrected on 1 January 2027:* this plan first had a scatter of longs as the second way. The Vector
API of JDK 25 scatters to whole elements of an array only, and a text starts at any byte
(`VARKA-905.md` section 2, item 5).

**Who reads the text** decides the gain, so row S measures the kernel and the reader apart:

- a sink or a row operator of Spark reads each string as a pointer into the column, with no copy;
- `GROUP BY date_format(ts, 'yyyy-MM')` needs words and not bytes when the text has at most 16:
  they are row 820's form of a key. Without them the query works too, by the bytes. Row U measures
what the words would save, and no row builds it (`VARKA-907.md` 3.6);
- the Parquet writer (865e) copies the column.

### 3.7 Which patterns are kernels

| | the kernel | Spark's formatter |
| :--- | :--- | :--- |
| both ways | `yyyy`, `MM`, `dd`, `HH`, `mm`, `ss`, `S` repeated, separators and quoted text in ASCII, up to 32 bytes | one letter `M` or `d`, `yy`, `h` with `a`, `D`, `Q`, `G`, optional parts |
| reading | a text with all digits of its `S`; a shorter fraction is odd | `S` right after another digit field, as in `yyyyMMddHHmmssSSS`; every name |
| writing | years 0 to 9999; `MMM` and `E` (question 1) | `MMMM`, `EEEE`; the zone: `z`, `VV`, `X`, `x`, `O`, `Z` |

- **Declined when the query is planned**, with the reason in `EXPLAIN`: a pattern that is no
  literal, a pattern of the last column, and the policies `LEGACY` and `EXCEPTION`. So no row can
  raise `SparkUpgradeException`. `LEGACY` declines `CAST` of a date to `STRING` too, which then uses
  the old formatter.
- **A `TIME` has only the letters of the clock.** With `yyyy` or `dd` Spark raises
`INVALID_PARAMETER_VALUE.PATTERN` for the row when it writes one, so such a pattern over a `TIME` is
declined, in both directions.
- **A pattern Spark refuses**, `uuuu` among them, is given to Spark, which raises its own error.
- **`S` right after digits** is declined because a year may take more than four digits there, when
  the fraction has no fixed width. Row I settles it with a test on Spark, and may then accept it.
- **A digit in the text between the fields** is declined when reading, for the same reason:
  `yyyy'1'MM` (`VARKA-904.md` 3.1).
- **Names are not computed.** `dayname`, `monthname`, `MMM` and `E` take three bytes from a table of
  12 or 7 entries, filled at planning by the JDK itself. So they are Spark's whatever the JDK's data
  says; a table whose entries are not of three ASCII bytes declines.
- **The steps of the zone are not shortened** (2.1): `to_date(s, p)` goes to an instant and back,
  and `date_format(d, p)` from a date to an instant, both by milestone 9's kernels.
- **`from_unixtime`** multiplies the seconds by a million and lets a long overflow, as Spark does.
  What wraps into the years 0 to 9999 is served, and the rest is odd.
- **`to_unix_timestamp`** divides the microseconds by a million toward zero, also before 1970.
- **`to_time` is an `Invoke`** of `ToTimeParser` after Spark's optimizer. Varka knows it by its
  target class and method name, and reads the pattern from the object.

### 3.8 What is borrowed

Methods only. No code is copied; a borrowed method is written again and named in the source.

| from | licence | what is taken |
| :--- | :--- | :--- |
| Lemire, "Parsing time stamps faster with SIMD instructions" (2023) and their blog's code | none stated for the code, so the method alone | the test of a layout by a saturating subtraction; through `m5/PLAN.md` item 8 |
| StarRocks, `time_types.cpp` | Apache 2.0 | a date's layout as one mask of its digits |
| ClickHouse, `formatDateTime` | Apache 2.0 | the pattern prepared once; the output filled with a template; through `m10/SCOPE.md` item 10 |
| QuestDB, `DateFormatCompiler.java` | Apache 2.0 | a pattern is compiled once; there, for one text at a time |
| cudf-spark-jni, its cast from string to date | Apache 2.0 | its list of test texts; through `m5/PLAN.md` item 8 |
| Mushtak and Lemire (2023), in `sql/varka/papers` | CC BY 4.0 | exact doubles; through row 366 |
| FastDoubleParser, by Werner Randelshofer, at `add7f778b48` | MIT | for one text at a time, eight digits by two products that do not wait for each other; zeros in front are not counted; test texts |
| Trino, `NumberParser.java` (at `15587ef846a`) | Apache 2.0 | a decimal with more digits than the scale is rounded on the fast way too |
| arrow-rs, `arrow-cast/src/parse.rs` (at `dd24011`) | Apache 2.0 | dates with fields of one digit stay on the fast way |
| Velox, its commits `fd7678d9a` and `1355dd3ab` | Apache 2.0 | no exception for a text that becomes null; a pattern is prepared once |
| Comet, `CometNativeCastSuite` | Apache 2.0 | every short text over a small alphabet, as a test |

vechrono's issue 124 has the same comparison for dates: of the systems read there, none parses
several texts at once.

## 4. Rows

Each row is an experiment with a question, a prediction and a rule that stops it. "Saves", "is
faster" and "loses" are `m12/PLAN.md` 6.1's words, with its five starts on an EPYC 7763 and an EPYC
9V45; arms at 128 bits run with the vector size forced. Sizes are counted lines, tests included, in
the library's repository and in Varka's. More than 1000 in one of them is several pull requests.
Letters J to P were CSV and JSON and are not used again. The table is one file a row under `rows/`,
named by the row's number; `dev/varka_plan_rows.py table m14` prints it and `row <n>` prints one
row. This document names a row by its letter; the letters and the numbers are:

| row | number | what | library | Varka | needs |
| :--- | ---: | :--- | ---: | ---: | :--- |
| A | 896 | **Where the time goes**, in whole queries on the newest Spark release and on Varka: text to six types, three types to text, two patterns each way; over cached columns and over Parquet | 0 | 920 | the milestone open |
| B | 897 | **The load for parsers**: a third and a fourth word in `StringLoadOps`; the trial of a wide read with a shuffle; the missing run at 256 bits | 250 | 400 | part 820a |
| C | 898 | **One odd row leaves**: the patch; derived inputs wider than an int; the error bitmap as a guard, qualified by `AND`, `OR` and a filter; the give-up; the metric; with a stand-in kernel for dates | 0 | 3,440 | B |
| D | 899 | **Dates from text**; in the library also the change of its five texts, and the shape of a parser | 950 | 1,050 | C for the Varka part |
| E | 900 | **Timestamps and times from text**: seconds, a fraction, `Z` | 1,060 | 1,730 | D |
| F | 901 | **Integers**, with the library's package for numbers; **booleans**, in Varka alone | 920 | 1,290 | C |
| G | 902 | **Decimals from text**, up to 18 digits | 620 | 930 | F |
| H | 903 | **Doubles and floats from text**, exact, the scale a value of the row; an exponent if it pays | 1,170 | 1,590 | G |
| I | 904 | **Reading by pattern**: `to_date`, `to_timestamp`, `to_time`, `to_unix_timestamp` and their forms | 950 | 1,490 | E |
| S | 905 | **Trial, then the writer: a column of text as an output**, with the cast of a date as its first user | 750 | 1,950 | A; D's shape of the library; `Offsets` of row 856 |
| T | 906 | **Timestamps and times to text** by `CAST`: a changing width | 600 | 740 | S; E's library part |
| U | 907 | **Writing by pattern**: `date_format`, `from_unixtime`, `to_char`; `dayname`, `monthname` | 600 | 1,150 | S, T's digits of the clock, I's pattern class |
| V | 908 | **`to_number`** and `try_to_number` | 560 | 890 | G; I's passes; question 2 |
| Q | 909 | **Fuzzers and proofs** (6.1, 6.2): starts with C, grows with every row | 250 | 1,850 | C |
| R | 910 | **The comparison, the post, the library's docs, and the close** | 200 | 1,460 | all that are taken |

<!-- varka-task-table -->

Together 8,880 lines in the library and 20,880 in Varka, 29,760 in all. By direction: reading (B to
I and V) is 6,480 and 12,810; writing (S to U) is 1,950 and 3,840; the rest (A, Q, R) 450 and 4,230.
The sizes are those of the rows' plans. Of R's lines 900 are the post with its figures. The price of
"the library first" is the 8,880 lines there: it is real work, though part of it, the arithmetic and
its proof, would otherwise be written in Varka.

**The questions, the predictions and the stops:**

- **A. What share of a query is the text?** It times each query three ways: with the conversion,
  with the column passed on unconverted, and with the column already converted. What the conversion
  adds is the first time less the third, and its *share* is that part of the first. No kernel can
  win more. The second tells what carrying the strings costs. *Prediction:* above half for
  everything with a pattern and for every date to text; near a third for integers. *Stop:* a type
  whose share is under a fifth on both CPUs is not built. It also writes G3's and G4's bar for each
  type.
- **B. Can the load be cheaper?** *Prediction:* the wide read takes a third off the load at 512 bits
  when all texts have 10 bytes, and loses at 256. *Stop:* a form that does not save 0.1 of the load
  and the date's arithmetic together at 512 bits is dropped, and 820a's form stays.
- **C. What does one odd row cost?** *Prediction:* Spark's own function for that row, and under 2%
  for a batch with none. *Stop:* if C cannot hold G2 and G5 at 100% odd rows with the stand-in,
  no kernel of D to I is built on it, and the design comes back to this plan.
- **D. Is a date three times faster in a query at 512 bits?** *Prediction:* the cast takes under 3
  ns a row there, load and nulls included, and the query at least halves. At 256 bits it "is
  faster". *Stop:* a width where the query is not faster keeps the row path.
- **E. The same for 8 to 32 bytes.** *Prediction:* the local time to an instant costs less than the
  parse; this plan first said more, and the library's own runs say less (`VARKA-900.md` 6.1).
  *Stop:* as D. A fraction or a `Z` that no query of row A needs is not built.
- **F. Do digits of changing length still pay?** The shift by the length is the new cost.
  *Prediction:* 512 bits yes, 256 bits no clear winner between `lanes` and `words`. *Stop:* as D.
- **G. Is a decimal an integer with a point?** *Prediction:* at most 1.5 times row F's kernel.
  *Stop:* as D.
- **H. Is exactness affordable?** *Prediction:* the exact arm runs on few rows of prices and on most
  rows of coordinates and computed values, which have 16 or 17 digits. *Stop:* if it is not exact
  for its whole accepted list, it is not shipped; there is no option for an inexact one. For speed,
  as D.
- **I. Can one kernel serve all fixed patterns?** *Prediction:* within 1.3 times row D's kernel, and
  the largest gain of the milestone, since Spark's formatter is the slowest thing replaced.
  *Stop:* if it is over twice row D's, only `yyyyMMdd`, `dd/MM/yyyy` and `MM/dd/yyyy` are built.
- **S. Can lanes write text faster than they compute it?** First the trial, 300 lines in the
  library: three ways to store, at three widths, dates of 10 bytes. Then the column in Varka, with
  the time of the kernel and of the reader apart. *Prediction:* the store costs more than the
  arithmetic, as the load does; under 4 ns a date at 512 bits; and the query takes under half of
  Spark's time. *Stop:* if the best store is not twice as fast as one date at a time in plain longs
  at 512 bits, the plain form is built and the other two are dropped. If the query with the better
  form misses G4's bar at 512 bits, T and U are not built, and the decision on the form of a column
  says why.
- **T. What does a changing width cost?** *Prediction:* under twice row S's for a date, though the
  text has up to 26 bytes. *Stop:* G4's bar.
- **U. Can one kernel write all fixed patterns?** *Prediction:* within 1.3 times row S's; and words
  handed to row 820 as a key would save under a tenth of a grouping by month. *Stop:* as T. If names
  cost a query without them anything, they leave.
- **V. Does a format read from the right work?** *Prediction:* within twice row G's. *Stop:* G3's
  bar, or its first part finds the function's share under a fifth.
- **Q. Does the fuzzer find a wrong accept?** Each row first gets a planted fault: a layout accepted
  that Spark rejects, a value off by one, and for writing a digit and a length. *Prediction:* all
  are found in under 10,000 batches. *Stop:* a row whose planted faults are not found does not
  merge.
- **R. Where does Varka stand on the same columns?** *Prediction:* ahead of Spark everywhere, and of
  the native engines at 512 bits for dates. *Stop:* none. If G3 or G4 is missed, the post says so
  and by how much.

| goal | rows |
| :--- | :--- |
| G1 Spark's answer | C to I, S to V, Q |
| G2 one odd row | C, S |
| G3 text in | A, B, D to I, V |
| G4 text out | A, S, T, U |
| G5 never slower | A, C, and the stop of every row |
| G6 one load, one writer | B, S |
| G7 the library first | every row with lines in the library |
| G8 the post | R |

## 5. Order, and what goes first if time is short

Nothing starts before the milestone opens, after milestone 13.

1. **A**. Then the library's parts of **B** and **D**, and Varka's **B** and **C**. No Varka kernel
   that reads is merged before C holds.
2. **D**, with **S** beside it, which does not need C: a writer patches its own odd values.
3. **E**, with **T** beside it. In each pair the library's pull request is first and Varka's follows
   its merge.
4. **I**, and then **U**, which takes its class for patterns.
5. **F**, **G**, **H**: the numbers.
6. **V**, **R**. Q runs along.

*Corrected on 1 January 2027:* F and G stood beside D and E. A pattern costs Spark more than twice
what a cast does (2.2), so the rows with one come as soon as what they stand on is there: the
digits, the clock and the zone of D and E. They cannot come sooner.

If time is short, cut in this order: V, H, the names in U, G. Without H, G3 is
not reached for doubles. **A to E, S, T, I, U with Q are the heart**: dates and times, in both
directions, with and without a pattern. Rows with a pattern come before doubles, because Spark is
slowest there.

**What others owe this milestone:** part 820a and its class, 820b for 898's parts and 820c for a
section of 907 (milestone 10); 867's shape of a fuzzer and its job for 909a, 853c and 868b with the
other engines for 910b (milestone 12); `Offsets` and the growing buffer of row 856 (milestone 12);
milestone 9's kernels for the session's zone; and in vechrono the change of its plan, which row D
makes.

## 6. Tests

### 6.1 Spark is the oracle

- **A fuzzer of texts.** It draws a layout from the accepted list and then, for half of the texts,
  changes it: one byte, a byte more or less, spaces and control characters around, a sign, a day 31
  in a short month, 18 and 19 digits, decimals one digit too long for `p - s`, floats next to the
  middle of two floats, a second of 60, bytes above 127, an empty string. Each batch has accepted
  and odd rows side by side, null rows whose offsets point at garbage, and text that ends at the
  last byte of its buffer. Spark's interpreted expression gives the expected value or the whole
  error. It runs in ANSI, without it, and as `TRY_CAST`, inside `CASE`, `AND` and filters.
- **A fuzzer of values to text.** Dates and times near the ends of the years 0 and 9999 and outside
  them, fractions with zeros at each place, nulls, and filters that leave few rows. It compares the
  bytes, and it checks that the offsets never fall and that no byte outside the column is written.
- **A fuzzer of patterns.** It draws fields and separators, asks Spark whether it takes the pattern,
  and runs both directions, in zones with gaps: `2011-12-30` in `Pacific/Apia` is a fixed case, and
  so is a midnight that a change of the clock skips.
- **Every short text, and every neighbour of a good one.** All texts of up to 6 bytes over
  `0159.+-e` for numbers, and every change of one byte in thirty real texts for dates and times
  (`VARKA-909.md` 3.2). What is drawn rarely hits them. Each part that adds a target puts it into
  that suite.
- **There and back.** A value written and read again by the same pattern is the same value, when the
  pattern has every field and the local time is not one that happens twice.
- **Spark's own suites** for the casts and the functions of 1.2, run with Varka on. The lists of
  texts in `CastSuiteBase` and in cudf-spark-jni are fixed cases.
- **Count what was accepted.** A test that compares answers passes when nothing is accepted. So each
  one also fails if the share of accepted rows is not the one its generator drew.
- **In the library** the oracle is the running JDK, with the same changes of texts.

### 6.2 Proofs

- **The layout's test, one byte at a time.** For each place in a layout and each of the 256 values
  of its byte, the test says what the grammar says, whatever the other bytes are. The solvers of
  `sql/varka/proofs` prove it over whole words.
- **The digits, in.** That a long of eight digits gives their number is a small bit-vector proof,
  for every one of the `10^8` texts. So are the fours and pairs, and the shift by the length.
- **The digits, out.** That the split of a number below `10^8` into eight bytes is right, and that
  the count of zeros at the end is.
- **Dates, all of them.** `dddd-dd-dd` has `10^8` texts. A nightly test compares every one with
  Spark's `stringToDate`, value or null, and writes every day of the years 0 to 9999.
- **Decimals**: that the bound on the digits keeps every product below `10^18`.
- **Doubles and floats** start from row 366's proofs, one for each type, which holds the scale
  fixed. New are the scale as a value of the row, the table of powers, and that the text gives the
  right digits and scale.

## 7. Risks

- **The gain may be small outside 512 bits.** At 128 the lanes gave 1.3 times or nothing over the
  same arithmetic one at a time. Then the gain there is the better arithmetic, and it is still a
  gain over Spark. Row A and the run at 256 bits come before any claim.
- **The text may not be where a query's time goes.** Around a kernel over the Arrow cache, other
  work took about 95% (`m10/SCOPE.md` item 14). Row A exists for this.
- **Written strings are read one at a time.** If Spark's operator that follows costs more than the
  text, G4 is missed though the kernel is fast. Row S measures the two apart before T and U.
- **The grammar is wide, and a wrong accept is a wrong answer.** The list of accepted layouts is
  short, the proofs cover it, and the fuzzer hunts just outside it.
- **Spark or the JDK changes its grammar.** The oracle is the Spark and the JDK that we build with,
  so the nightly run sees it.
- **Two repositories for one kernel.** Each row with the library has two reviews and two merges, and
  a fault found in Varka goes back to the library. The border of 3.5 keeps what crosses it small.
- **The library loses its focus** with numbers in it (3.5). The package stands alone, and the README
  says in its first lines what is there and why.
- **The third and fourth words make row 820's class harder.** If they cost its users time, they
  become separate entries of the same class.

## 8. Decisions, readings and questions

### 8.1 What the owner decided on 1 January 2027

1. **Where the milestone stops:** "b + related functions + datetime formatter". Choice (b) was casts
   only. So: casts from text, the functions related to them, and the datetime formatter. CSV and
   JSON are out.
2. **Where the parsers live:** in vechrono, those of numbers too.
3. **No experiments beside milestone 10.** Nothing starts before the milestone opens. What
   vechrono's issue 124 has measured is only recorded.
4. **After milestone 13.**

### 8.2 How this plan reads the owner's words

These follow from no sentence of the owner's. A word from the owner changes them.

- **"Datetime formatter" is both directions**: reading by a pattern and writing, and the casts of
  dates and times to `STRING`.
- **`TIME` is in**, both ways, with its `to_time`.
- **`dayname` and `monthname` are related functions**, since the same small table serves them.
- **Numbers to `STRING` are out** (1.2). The owner named the formatter of dates and no other. If
  they are wanted, integers are the cheap part, after row S.
- **Booleans, the load and the writer stay in Varka**, though "the parsers live in vechrono": the
  reasons are in 3.5.

### 8.3 Open questions

The plan goes on with the recommended answer until the owner says otherwise.

1. **Short names of months and days when writing: a kernel, or Spark's?**
   (a) *A kernel, when writing only, for `MMM` and `E`.* Recommended. Pro: `'MMM yyyy'` is a usual
   column of a report and the one pattern that Spark's own benchmark formats a date with; the locale
   is always US here, and the table is made by the JDK. Con: one more kind of field to test.
   (b) Spark's. Pro: every field is digits. Con: one name sends the whole expression to Spark.
   *Example:* `date_format(d, 'MMM yyyy')` gives `Dec 2026`. With (b) only its twin
   `date_format(d, 'MM/yyyy')` is fast. Reading names stays Spark's with both.
2. **How much of `to_number`?**
   (a) *All but the brackets of `PR`, as the last row and the first to be cut.* Recommended. Pro:
   the commas and the `$` are why people use this function; without them a cast does the same. Con:
   1,450 lines for a function that few queries have. The first 80 of them time Spark, and may end
   it.
   (b) None. Pro: a smaller milestone. Con: the one parser of numbers by a format stays slow.
   *Example:* `to_number('$1,250', '$9,999')` is 1250.
3. **May the comparison of row R use ClickHouse too** (`VARKA-910.md` 3.3)?
   (a) *Yes, fetched by the runner alone, one version, checked by SHA-256.* Recommended. By
   ClickHouse Inc., Apache 2.0. Pro: its parser of dates is the one that people name. Con: one more
   tool to pin and to read the licence of.
   (b) No: DuckDB, Polars, DataFusion and Trino, which the owner allowed for milestone 12.
   *Example:* with (b) a reader may ask why the fastest one is missing.
4. **A column of codes: parse each distinct text once** (`VARKA-909.md` 3.7)?
   (a) *A row of its own after row 858, outside this milestone.* Recommended. Pro: the vector class
   exists by then, and the rule for bad texts that no row uses gets its own tests. Con: later.
   (b) In this milestone, about 600 lines more. Pro: a Parquet column with few dates gains most.
   Con: it changes `TextColumn` while eight rows build on it.
   *Example:* 20 million rows with 3,000 different dates need 3,000 parses and not 20 million.
5. **The words of a short text as the key of a group** (`VARKA-907.md` 3.6)?
   (a) *Measure in 907c, and file a row if it is a tenth of the query or more.* Recommended.
   (b) Build it in 907. Pro: `GROUP BY date_format(ts, 'yyyy-MM')` writes no bytes. Con: a new kind
   of key in rows 818 and 820 for a gain that nobody has measured.

6. **May the library's benchmark time FastDoubleParser too** (`VARKA-903.md` 6)? (a) *No: the JDK is
   the opponent there.* Recommended. Pro: no tool from outside in the build. Con: we do not say how
   far we are from the best parser in Java that reads one text at a time. (b) Yes, its released jar,
   MIT, in `src/jmh` alone. Pro: its own results name 25 ns a coordinate on an Intel i7-8700B, and
   we would see it on our machines. *Example:* with (b) a table of the library has a column more,
   and a reader sees both opponents.

## 9. CSV and JSON: what was learned, for a later milestone

Read in Spark's source on 1 January 2027, before the owner left the two out.

- **CSV lines are cut before quotes are looked at**, unless `multiLine` is on, so each line stands
  alone, and a mask of quotes starts at zero in each. The default escape is a backslash.
- **CSV's values have another grammar than the casts.** An `INT` field has no spaces and no
  fraction. Options such as `nullValue` act before a value is parsed.
- **A bad line is bad as a whole**, and should go untouched to Spark's parser (`FailureSafeParser`).
  A filter that was pushed down hides the errors of the rows it drops.
- **JSON must check what it skips**, inside the first value of a line; of two equal keys the last
wins.
- **The Vector API has no carry-less multiply**, so the running XOR of simdjson is six steps a word.
- **What there is to win:** a file of dates takes Spark 860.8 ns a row as CSV and 733.0 as JSON, and
  105.4 and 143.6 as text (`CSVBenchmark-jdk25-results.txt`, `JsonBenchmark-jdk25-results.txt`).
- **Where to start:** simdjson and simdcsv for the structure, Mison for reading only the wanted
  fields, and the kernels of this milestone for the values.
