# Varka Milestone 14 Plan: reading text into typed columns

*Opened 1 January 2027, while milestone 9 runs. The owner gave parsing a milestone of its own that
day and its number, the next free one. When it starts is not decided. This plan proposes: after
milestone 13 (question 4), but for the cast half of row A and vechrono's kernels, which may run
earlier (question 3). The rows have letters; they get numbers when the milestone is near.
Varka was read at `7ce4e0dafcf`, Apache Spark at its master `31f8d35c3283` of the same day, and
vechrono at `1565f0ec58dc`. Spark's lines move, so each row counts them again before it starts.*

Words used below:

- **Lane**: one value's place in a vector register. 512 bits hold eight lanes of 64 bits.
- **Accepted text**: a text that a kernel reads itself, because its layout is one the kernel knows.
  **Odd text**: any other. Odd does not mean wrong: `2026-1-5` is a good date for Spark.
- **Plain line**: a line of CSV or JSON that a kernel splits itself. **Odd line**: any other.
- **Pre-pass**: a loop that fills a typed column before the generated kernel runs over the batch.
  Varka has it as a *derived input* (`VarkaDerivedInput`), and `next_day` uses it today.
- **The row path**: Spark's own code for the same expression or the same line.
- **Guard**: a test inside a kernel that gives the whole batch back to the row path when a row
  fails it. **Arm**: one branch of an `IF` or `CASE`. A guard *qualified by an arm* looks only at
  the rows that take this branch.
- **vechrono**: our Java library of vector algorithms for dates and times, in its own repository.
  Varka ports its kernels.
- **Rows of other milestones** named here: 820, strings of up to 16 bytes as keys (its part 820a
  chooses the load); 821, longer strings; 366, the exact cast of a decimal to a double; 854, the
  place of the Parquet reader in Spark; 855, its batches of fixed-width columns; 858, columns in
  their own form; 862, the trial of one generated loop over Parquet pages.

## 1. The question, and what "done" means

**Can Varka read text into typed columns, several values at once, with exactly Spark's answer for
every text, and where it can in the same kernel as the expressions that use them?** Today no kernel
reads a string. An output or a filter over `CAST(s AS DATE)` is left to Spark, and CSV and JSON
files reach Varka as rows that Spark has parsed one field at a time.

**The owner's decision (1 January 2027):** parsing gets a dedicated milestone, number 14. His
standing decisions that this plan works inside: the gain counts at 512 bits first, and no kernel may
get slower at 256 or 128 (milestone 11, decision 11); new algorithms for dates and times go to
vechrono before Varka; a default may differ by vector width.

### 1.1 Goals

- **G1. Spark's answer for every text.** *Done when* the fuzzers of 6.1 have run seven nights with
  no open difference in value, null, error class, error message, query context, number of rows or
  corrupt-record text, and Spark's own suites for the casts and formats taken pass with Varka on.
- **G2. One odd row leaves alone.** *Done when* a batch with odd rows still runs in the kernel, and
  the query's extra time at 1% and at 10% odd rows is no more than what Spark's own function takes
  for those rows plus 10%. Only an error that Spark raises too may send a whole batch back.
- **G3. Casts.** *Done when*, at 512 bits, each cast query of row A for dates, timestamps, integers,
  decimals and doubles takes at most half the time of the newest feature release of Spark. Row A may
  raise this bar for a type before its kernel is built. It may not lower it.
- **G4. CSV.** *Done when*, at 512 bits, the CSV queries of row A take at most half of the newest
  release's time, and no entry of Spark's own CSV benchmark that the source takes "loses" (`m12`
  6.1).
- **G5. Never slower.** *Done when* no query of row A "loses" against the row path at 512, 256 and
  128 bits, with 0%, 1%, 10% and 100% odd rows, on files that are all quoted, and on long strings.
- **G6. One load.** *Done when* every parser here reads its bytes through `StringLoadOps` of row
  820, and a test fails for a second loader. The search for separators and quotes (3.5) is no load
  of a value: it reads the block of bytes as it lies.
- **G7. The post**, with the same files read by other engines. Losses are shown.

If the owner picks JSON too (question 1), G4 holds for JSON's queries and benchmark as well.

### 1.2 What is out

- XML, Avro, Protobuf, `VARIANT` and URLs; `LIKE` and regular expressions.
- **Writing** text: `to_csv`, `to_json`, `date_format`, casts to string.
- **Inferring a schema.** Spark reads the file for it with its own code. A read that infers
  takes about twice as long (`CSVBenchmark-jdk25-results.txt`: 1802.4 against 860.8 ns a row for a
  date), so the docs will tell users to give a schema.
- **`multiLine`**, encodings other than UTF-8, `singleVariantColumn`, a separator of several
  characters, a locale other than the default, and `legacy` time parsing. The plan sees them in the
  options, and the whole scan is Spark's, with the reason in `EXPLAIN`.
- Nested columns. Milestones 10 and 12 have none.
- Strings of more than 16 bytes as keys; that is row 821.

## 2. What exists today

### 2.1 What Spark does

**The casts.** Each is called once a row.

| cast | function | what it accepts beyond the plain form |
| :--- | :--- | :--- |
| `DATE` | `SparkDateTimeUtils.stringToDate` (:577), ANSI :642 | spaces around; a sign; a year of 4 to 7 digits; `2026`, `2026-1`, `2026-1-5`; after the day a space or `T` and then anything |
| `TIMESTAMP` | `stringToTimestamp` (:925) over `parseTimestampString` (:711) | the above but for a year of 4 to 6 digits and the end: a space or `T` must be followed by a time; 1 or 2 digits a field; any number of digits of a fraction, those after the sixth dropped; any zone id; a time alone, which means today |
| `TIMESTAMP_NTZ` | `stringToTimestampWithoutTimeZone` (:990) | the same, but a time alone is rejected. The cast accepts a zone and ignores it; a CSV field with a zone is rejected |
| `INT`, `BIGINT` and smaller | `UTF8String.toInt`, `toLong` (:2130) | spaces around; a sign; without ANSI a fraction, which is checked and dropped: `'1.9'` is 1 |
| `DECIMAL` | `Decimal.fromString` (:694), then `changePrecision` | all that `java.math.BigDecimal` does, an exponent too |
| `DOUBLE`, `FLOAT` | Java's `toDouble`, then the words `inf`, `infinity`, `nan` | spaces, an exponent, hexadecimal, a `d` or `f` at the end |
| `BOOLEAN` | `StringUtils.isTrueString`, `isFalseString` | `t`, `true`, `y`, `yes`, `1` and their opposites, in any case, with spaces |

`DATE` and `TIMESTAMP` are not the same grammar: `2026-12-29Txyz` is a date and no timestamp. Under
ANSI a wrong text raises `CAST_INVALID_INPUT` with the query context. Without ANSI, and in
`TRY_CAST`, it gives null. The decimal and floating casts make a Java `String` a row, and the
timestamp cast makes an array and several objects of `java.time`.

**CSV** (`UnivocityParser`, over univocity-parsers 2.9.1). Facts that change the design:

1. **Lines are cut before quotes are looked at**, unless `multiLine` is on. A line end inside quotes
   ends the row. So no state of quotes crosses a line, and a file can be cut anywhere at a line end.
   A line end is `\n`, `\r\n` or `\r` alone, or what `lineSep` says, and a byte order mark at the
   start of the file is skipped (`HadoopFileLinesReader`).
2. **The default escape is a backslash** and not a doubled quote, and a quote in the middle of a
   field is kept as text. The bit trick for quotes (3.5) assumes neither.
3. **The values have another grammar than the casts.** An `INT` field goes to `Integer.parseInt`: no
   space, no fraction. A date goes to a formatter for `yyyy-MM-dd` and then, if no format was given,
   to the cast's function.
4. **A bad line is a whole line.** `PERMISSIVE` gives the row with null for the bad fields, and the
   raw line in `columnNameOfCorruptRecord`. `DROPMALFORMED` gives no row, `FAILFAST` an error. A
   line with too few or too many fields is bad too, and column pruning changes what is seen as bad.
5. **A filter that was pushed down hides an error.** The parser tests it as soon as its columns are
   read, and a row it drops gives no error, in `FAILFAST` too.
6. **Bytes that are not UTF-8 become U+FFFD** in a string field, since each line becomes a `String`.
7. A line that is blank, or that starts with the comment character, is dropped.
8. **Options change values.** A field equal to `nullValue` is null before anything is parsed, so
   with `nullValue='0'` the text `0` is no number. `dateFormat`, `timestampFormat`, `nanValue`,
   `positiveInf`, `emptyValue` and others act in the same place.

**JSON** (`JacksonParser`, over jackson-core 2.22.4) is cut into lines in the same way. Two facts
decide its cost. A record that is wrong **anywhere inside its first value** is malformed, also in a
field the query does not read, because Jackson walks over it. Only a row dropped by a pushed filter
is read no further, and what follows the first value is not looked at: `{"a":1} xyz` is a good
record. And of two equal keys the last one wins. Unlike strict JSON, single quotes and `NaN` are
accepted by default.

**With a pattern**, `to_date(s, 'dd/MM/yyyy')` is `GetTimestamp` and then a cast, and it uses a
formatter of `java.time`. When that fails, Spark may try the old parser and raise
`SparkUpgradeException`, **also without ANSI**. `from_csv` and `from_json` call the parsers above
for one string.

### 2.2 What is measured

**Spark's own benchmarks**, on the EPYC 7763, in ns a row, from `CSVBenchmark-jdk25-results.txt` and
`JsonBenchmark-jdk25-results.txt`. They are of Spark's master and not of a release:

| what | as text | as typed values |
| :--- | ---: | ---: |
| a file of one date a line, CSV | 105.4 | 860.8 |
| a file of one timestamp a line, CSV | 115.2 | 919.6 |
| a file of one date a line, JSON | 143.6 | 733.0 |
| a file of one timestamp a line, JSON | 154.9 | 1038.0 |
| `from_csv` of a date | 146.7 | 866.7 |

So at least 80% of a read is more than fetching the lines. **How that divides between cutting a line
into fields, parsing the values and building rows, these files do not say**, and no benchmark here
times `CAST(s AS DATE)` itself. Row A finds both before anything is built.

**vechrono's experiment** (its issue 124; all of it in `results/vechrono-parse-forms.txt`), in ns a
row for texts that are all of the one layout:

| CPU and width | what | `plain` | `words` | `lanes` | `loads` in it | `lanes` faster than `plain` | than `words` |
| :--- | :--- | ---: | ---: | ---: | ---: | ---: | ---: |
| EPYC 7763, 128 bits | date | 23.027 | 9.514 | 7.503 | 2.023 | 3.1x | 1.3x |
| | date and time | 40.664 | 12.507 | 9.422 | 2.577 | 4.3x | 1.3x |
| Arm Neoverse N2, 128 bits | date | 19.235 | 8.328 | 8.619 | 1.797 | 2.2x | 0.97x |
| | date and time | 30.408 | 11.636 | 12.325 | 2.347 | 2.5x | 0.94x |
| EPYC 9V45, 512 bits | date | 14.617 | 6.234 | 1.925 | 1.351 | 7.6x | 3.2x |
| | date and time | 24.092 | 8.033 | 2.542 | 1.540 | 9.5x | 3.2x |

`plain` reads one text a byte at a time, and is the nearest thing here to Spark's function. `words`
does the arithmetic of `lanes` for one text in plain longs. What these numbers show, and what not:

- **At 512 bits the arithmetic is nearly free, and the load is not**: 1.351 of 1.925 ns is spent on
  bringing the bytes into lanes. At 128 bits it is about a quarter.
- **At 128 bits most of the gain is the better arithmetic and not the lanes.** On Arm the one-at-a-
  time form is a little faster.
- **There is no run at 256 bits**, the width of the house's reference machine.
- The experiment has `java.time` as well (99.423 to 668.133 ns). It makes a `String` a row and is
  not Spark's path, so this plan claims nothing from it.
- **Rows in another layout are reported and not parsed**, so their cost is missing.
- One run a CPU; kernels alone, texts side by side in an array, no nulls, no query.

### 2.3 What Varka has

- **The load is planned.** Row 820 (`m10/VARKA-820.md` 3.1) builds `StringLoadOps`: a string of up
  to 16 bytes becomes one or two longs and a length, in one of three forms that its part A chooses.
- **The date kernel is designed.** `m5/PLAN.md` item 8 has it, with the same open question: how ten
  bytes reach a long lane. `m10/SCOPE.md` item 3 asks that the two share one load.
- **The form of a column is milestone 12's** (`m12/PLAN.md` 2.5). A dictionary column of strings
  then holds each distinct text once.
- **Derived inputs** are filled before a kernel. Under ANSI the one for `next_day` gives the whole
  batch back for one bad name, which is what 3.3 must do better. Every one that is computed is an
  int today, with 4 bytes a row of scratch. Row C adds longs, doubles and a bitmap.
- **Exact decimal to double** is row 366 (`m9/VARKA-366.md`), after Mushtak and Lemire.

## 3. Design

### 3.1 The rule for every kernel here

**A kernel accepts a text only if its layout is on the kernel's list, and for every text on that
list its answer is Spark's. Every other text goes to Spark's own function.** So correctness has two
halves, and both can be tested: what is accepted is right, and nothing else is accepted. The list
grows only when a measurement shows that real data needs it.

**"No parity on corrupt inputs" does not apply here.** That house rule is about inputs that Spark's
own writers cannot produce, like an Arrow slot out of its type's range. A malformed text is a
normal input, and its null, its error or its corrupt record is the feature. So a text that Spark
accepts is accepted, with the same value, and a text that Spark rejects is rejected in the same way.
Odd accidents of Spark's are kept too, like the date `2026-12-29Txyz`.

### 3.2 Bytes into lanes: one load

Row 820's forms are the load. This milestone adds no loader of its own. It needs two things from
`StringLoadOps`, which row B asks for **there**, as parts of that class:

- **A third word**, for texts of 17 to 24 bytes. A timestamp to the second has 19 bytes.
- **A start and an end a row**, in place of Arrow's shared offsets. In a CSV file the fields of one
  column do not lie side by side. In the plain case the end of one is the start of the next.

One more form is worth a trial. When all texts of a block have one length, which the offsets tell
before any byte is read, the addresses are known, and one wide read with a byte shuffle could bring
several texts at once into lanes. `m5/PLAN.md` item 8 names it. Nobody has timed it in Java. If it
wins, it is a fourth form of `StringLoadOps`, and string keys of `CHAR(n)` gain too.

### 3.3 One odd row leaves, and the batch stays

There are two levels, and they must not be mixed.

**A value (the casts).** The pre-pass writes the typed column, the validity and a bitmap of the rows
it accepted. Then it walks the zero bits of that bitmap that are not null rows. For each it calls
**the same Spark function that the row path calls** and writes the answer into the same column. The
kernel that follows sees one full column and never knows.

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
context. The query ends there, so the cost does not matter. Two cases use this: ANSI casts, and the
upgrade exception of the patterns.

**The guard must see only the rows that Spark reads.** Varka qualifies guards by the arms of `IF`
and `CASE` and by nothing else (`collectArmContexts` in `varka/Analysis.java`). A cast to the right
of an `AND`, or above a filter, has an unqualified guard: the batch goes back for a row that Spark
never parses. The answer is right and the time is lost, which breaks G2 for the common
`s <> '' AND CAST(s AS DATE) > d`. So row C also qualifies a guard by the left side of an `AND`
(where it is not false) and of an `OR` (where it is not true), and by the filter below a projection.
What stays too wide is listed there. A metric counts batches that went back though the row path
raised nothing, and the fuzzer fails on one in a shape that is not on that list.

**When most rows are odd** the lanes are wasted work. After a batch with more than half of its rows
odd, the next batches of that column skip the lanes, and every 64th batch tries again. The waste is
then one load and one test a row in few batches, and G5 tests it at 100%.

**A line (CSV and JSON).** A line that is not plain, and a line in which one accepted field turned
out odd, is given whole and untouched to Spark's parser, `FailureSafeParser` included. It gives no
row or one, and for a JSON array on a line any number, with null fields and the corrupt record as
the mode asks. Those values are written into the batch at the line's place. So modes, messages and
the corrupt column have no second implementation. Lines are kept in order, and a line that gives no
row closes the gap. If Spark's parser raises, the batch ends before that line, and the error comes
only when the next batch is asked for: a `LIMIT` that is met by earlier rows must not see it, as it
does not today.

### 3.4 The value kernels

| type | accepted at first | the arithmetic | then |
| :--- | :--- | :--- | :--- |
| `DATE` | `yyyy-MM-dd`, 10 bytes | vechrono's | the library's check of the day in its month |
| `TIMESTAMP_NTZ` | `yyyy-MM-dd HH:mm:ss`, space or `T`; then a fraction of 3 or 6 digits | vechrono's, a third word | |
| `TIMESTAMP` | the same, in the session's zone; then a `Z` at the end | the same | milestone 9's kernel from local time to an instant |
| integers | a sign and up to 18 digits | pairs, fours, eights of digits in one long | the range of the type |
| `DECIMAL(p <= 18, s)` | a sign, digits, and a point with at most `s` digits after it | the digits without the point, times a power of ten | `p` |
| `DOUBLE`, `FLOAT` | a sign, up to 18 digits with a point, no exponent | the decimal kernel, then row 366 | |
| `BOOLEAN` | the ten words in lower case | a compare of one word and a length | |

- **Dates and timestamps come from vechrono.** Rows D and E start there: the layout's test, the
  arithmetic, its proof and its JMH runs at three widths. Varka ports the result and adds the
  load, the nulls and the odd rows. The other types are not about dates; question 2 asks where their
  kernels live.
- **The machine chooses the form.** At 512 bits `lanes`. At 128 bits `lanes` on x86, where it was
  1.3 times faster, and `words`, one text at a time, on Arm, where it was not. At 256 bits a run
  decides.
- **A double is right by the last bit or it is odd.** Up to 18 digits is row 366's domain. It takes
  the scale as a constant of the kernel, and in a text every row has its own. So the power of ten
  comes from a table by the row's scale, 0 to 18, and the proof is made again with that.
  The well-known shortcut (a whole number below `2^53` divided by a power of ten up to `10^22`) is
  exact too, and is its fast arm.
- **A dictionary column is parsed once per distinct text**: the same pre-pass, over the dictionary.
- **The sign of a double is set last**, on the double, so that `-0.0` keeps it.

### 3.5 The structure of CSV

A vector of bytes is compared with the separator, the quote, the escape and the line end, and each
comparison gives a word of 64 bits. From then on a line's structure is arithmetic on words:

```
bytes        7 , " a , b " , 2 0 2 6 \n
separators   . 1 . . 1 . . 1 . . . .  .
quotes       . . 1 . . . 1 . . . . .  .
inside       . . 1 1 1 1 . . . . . .  .      the running XOR of the quotes
ends         . 1 . . . . . 1 . . . .  1      separators not inside, and line ends
```

The idea is simdjson's, and simdcsv applied it to CSV. Three things are different here:

- **The running XOR starts at zero in every line** (2.1, fact 1). Where a line ends inside quotes,
  the line is odd, and the state is put right for the next one.
- **All three line ends are found**: `\r\n` is one end, across the edge of two words too.
- **The Vector API has no carry-less multiply**, which gives the running XOR in one step in C++. In
  Java it is six shifts and six XORs a word. Only words that hold a quote need it.

**A plain line** has as many fields as the schema, no escape character, quotes only as the first and
last character of a field, no byte zero, and only valid UTF-8 where a string field has a byte above
127. Everything else is an odd line. Real files often quote every string, so quotes of that kind
must be plain. A file that writes a quote as two quotes has odd lines where it does so.

**Options.** Each one that `CSVOptions` reads has one of three answers, and an option that the list
does not know sends the scan to Spark:

| answer | options |
| :--- | :--- |
| the kernel does it | `sep` of one byte, `quote`, `nullValue` (compared with the field's bytes before it is parsed), `mode`, `header`, `columnPruning`, the time zone |
| the line is odd | an `escape` character anywhere; a `comment` character at the start; a quoted empty field (`emptyValue`); a text equal to `nanValue`, `positiveInf` or `negativeInf` |
| the scan is Spark's | the list in 1.2; `dateFormat`, `timestampFormat`, `timestampNTZFormat`, until row I's kernel serves them; `ignoreLeadingWhiteSpace`, `ignoreTrailingWhiteSpace`; `lineSep`; `maxCharsPerColumn`; `unescapedQuoteHandling` |

**The scan** stays in Spark's format class, as milestone 12's branch does (`m12/PLAN.md` 2.2), and
gives Arrow batches: read a block of bytes, find the line ends, index the fields, keep only the
columns the query reads, parse them with 3.4's kernels under CSV's grammar, and send odd lines to
Spark. Column pruning is then real: a column nobody reads costs its separators and no more.

**Filters first.** Of two columns, the one under a pushed filter is parsed first, and the rest only
for rows that pass. That is right only for a filter that Spark itself pushes into its parser, since
only there an error in a dropped row stays silent (2.1, fact 5). One error does not: a date or a
timestamp in a column **before** the filter's may raise `SparkUpgradeException`, which is thrown at
once. So the layout of such a field is tested for every row, and an odd one makes the line odd.
Every other filter runs after all fields of the query are parsed.

### 3.6 Parsing inside the kernel, behind a gate

A pre-pass writes a column and the kernel reads it again. Fused, the digits' arithmetic is a node of
the IR: `ParseDate(w0, w1, length)` takes the *words* as its inputs, so no string enters the IR, and
the parse shares the mask of the filter and the loop of the expressions. Three things speak against
it: an odd row must be known before the kernel reads its value, so the layout's test stays outside;
the kernel grows, and large kernels compile badly; and the store and load that it saves are in the
cache. **Prediction: no for casts alone, since the load costs more than what fusing saves. Yes, if
at all, for CSV with a filter that drops most rows**, though 3.5 gives most of that without fusing.
Row L tests it, after everything it could win over exists.

### 3.7 JSON, if it is taken

Mison finds the colons of the wanted level by bit masks and guesses each field's place from earlier
records; simdjson builds an index of all structure. Spark's rule about malformed records (2.1) makes
both incomplete here: a jump to a field skips text that Spark would have looked at, so a record that
Spark calls malformed would be accepted. **Every skipped value must still be checked**, and that is
the cost that row N measures first. A plain record is strict JSON in one line, without a backslash,
with no key twice and only flat values for the wanted keys. Everything else is an odd line.

### 3.8 Patterns

`to_date(s, 'dd/MM/yyyy')` has a pattern that is known when the query is compiled. A pattern of
fixed fields (`yyyy`, `MM`, `dd`, `HH`, `mm`, `ss`, `S` repeated) and separators, up to 24 bytes, is
turned into constants for one kernel: which bytes are digits, which byte stands where a separator
does, and where each field is moved before the arithmetic. So one kernel serves every such pattern,
and the pattern is data. QuestDB compiles each pattern into a class of its own; there it reads one
text at a time. A pattern with a name, one letter `M`, a zone or an optional part declines.

### 3.9 What is borrowed

Methods only. No code is copied; a borrowed method is written again and named in the source.

| from | licence | what is taken |
| :--- | :--- | :--- |
| Lemire, "Parsing time stamps faster with SIMD instructions" (2023) and his blog's code | none stated for the code, so the method alone | the test of a layout by a saturating subtraction; through `m5/PLAN.md` item 8 |
| Langdale and Lemire, "Parsing Gigabytes of JSON per Second" (2019) | paper CC BY 4.0, simdjson Apache 2.0 | masks of 64 bytes; the running XOR of quotes |
| simdcsv | Apache 2.0 | the same for CSV: separators and line ends outside quotes |
| Polars, `splitfields.rs` | MIT | a quote that opens no field makes the line leave the fast path |
| StarRocks, `csv_reader.cpp`, `time_types.cpp` | Apache 2.0 | a cheap test for blocks without a separator; long fields searched another way; a date's layout as one mask of its digits |
| Li and others, "Mison" (2017) | paper CC BY-NC-ND 4.0: the idea, no text and no figure | pushing the projection into the parser |
| Palkar and others, "Sparser" (2018) | paper all rights reserved; code BSD 3-clause | searching the raw bytes of a line for a filter's literal; out of this plan, and a later idea |
| ClickHouse, `IRowInputFormat.cpp` | Apache 2.0 | after a bad line, go on at the next one |
| DuckDB, its CSV scanner; Arrow C++, `invalid_row.h` | MIT; Apache 2.0 | rejected lines are kept apart with their text and number |
| Velox, `FromJson.cpp` | Apache 2.0 | `from_json` as Spark has it over simdjson: its list of cases, for our tests |
| QuestDB, `DateFormatCompiler.java` | Apache 2.0 | a pattern is compiled once |
| cudf-spark-jni, its cast from string to date | Apache 2.0 | its list of test texts; through `m5/PLAN.md` item 8 |
| Mushtak and Lemire (2023), in `sql/varka/papers` | CC BY 4.0 | exact doubles; through row 366 |

For dates and times `vechrono`'s issue 124 has the same comparison: of the systems read there, none
parses several texts at once. The sources of `java.time`, ThreeTen, Joda-Time and cctz were not
opened.

## 4. Rows

Each row is an experiment with a question, a prediction and a rule that stops it. "Saves", "is
faster" and "loses" are `m12/PLAN.md` 6.1's words, with its five starts on an EPYC 7763 and an EPYC
9V45; arms at 128 bits run with the vector size forced. Sizes are counted lines, tests included. A
row above 1000 is several pull requests.

| row | what | lines | needs |
| :--- | :--- | ---: | :--- |
| A | **Where the time goes**, in whole queries on the newest Spark release and on Varka: six casts over cached strings and over Parquet, three CSV and three JSON queries | 500 | cached casts: nothing; the rest: the milestone open |
| B | **The load for parsers**: a third word, a start and an end a row, and the trial of a wide read with a shuffle; all in `StringLoadOps` | 300 | part 820a |
| C | **One odd row leaves**: the patch; derived inputs wider than an int; the error bitmap as a guard, qualified by `AND`, `OR` and a filter; the give-up; the metric; with a stand-in kernel for dates | 900 | B |
| D | **Dates** | 600 | C; vechrono's kernel |
| E | **Timestamps**, both kinds: seconds, a fraction, `Z` | 900 | D; vechrono's kernel |
| F | **Integers and booleans** | 800 | C |
| G | **Decimals** up to precision 18 | 600 | F |
| H | **Doubles and floats**, exact, the scale a value of the row | 900 | G, row 366 |
| I | **Patterns**: `to_date`, `to_timestamp`, `try_to_timestamp` | 900 | E |
| J | **Trial: the structure of CSV**, outside Spark: lines and fields by masks | 700 | A |
| K | **A CSV source**: Arrow batches, pruning, filters first, odd lines; a type whose cast is not built leaves the scan to Spark | 3000 | C, D, F, J; rows 854 and 855 |
| L | **Trial: one kernel** for the parse, the filter and the projection | 900 | K |
| M | **`from_csv`** where the query reads single fields of its result | 500 | K |
| N | **Trial: the structure of JSON**, every skipped value checked | 800 | J |
| O | **A JSON source** | 2500 | N, K; question 1 |
| P | **`from_json`**, `get_json_object` with a plain path | 600 | O |
| Q | **Fuzzers and proofs** (6.1, 6.2): starts with C, grows with every row | 900 | C |
| R | **The comparison, the post, and the close** | 300 | all that are taken |

Casts are 7,300 lines (A to I, Q), CSV 5,100 (J to M), JSON 3,900 (N to P), and R is 300. So the
three answers to question 1 are 13,500 lines for (a), which has N and not O and P, 7,600 for (b) and
16,600 for (c).

**The questions, the predictions and the stops:**

- **A. What share of a query is parsing?** It times each query three ways: as it is, with the same
  column read as text, and with the column already typed. The difference is the most that any kernel
  can win. *Prediction:* above half for dates and timestamps, near a third for integers. *Stop:* a
  type whose share is under a fifth on both CPUs is not built, and a format whose splitting and
  parsing are together under a third is not started. It also writes G3's bar for each type.
- **B. Can the load be cheaper?** *Prediction:* the wide read takes a third off the load at 512 bits
  when all texts have 10 bytes, and loses at 256. It is measured in front of
  vechrono's arithmetic for dates, which exists. *Stop:* a form that does not save 0.1 of the two
  together at 512 bits is dropped, and 820a's form stays.
- **C. What does one odd row cost?** *Prediction:* Spark's own function for that row, and under 2%
  for a batch with none. *Stop:* if C cannot hold G2 and G5 at 100% odd rows with the stand-in,
  no kernel of D to H is built on it, and the design comes back to this plan.
- **D. Is a date three times faster in a query at 512 bits?** *Prediction:* the cast takes under 3
  ns a row there, load and nulls included, and the query at least halves. At 256 bits it "is
  faster". *Stop:* a width where the query is not faster keeps the row path.
- **E. The same for 19 to 27 bytes.** *Prediction:* the local time to an instant costs more than the
  parse. *Stop:* as D. A fraction or a `Z` that no query of row A needs is not built.
- **F. Do digits of changing length still pay?** The shift by the length is the new cost.
  *Prediction:* 512 bits yes, 256 bits no clear winner between `lanes` and `words`. *Stop:* as D.
- **G. Is a decimal an integer with a point?** *Prediction:* at most 1.5 times row F's kernel.
  *Stop:* as D.
- **H. Is exactness affordable?** *Prediction:* the exact arm runs on few rows of prices and
  measures, which have under 16 digits. *Stop:* if it is not exact for its whole accepted list, it
  is not shipped; there is no option for an inexact one.
- **I. Can one kernel serve all fixed patterns?** *Prediction:* within 1.3 times row D's kernel.
  *Stop:* if it is over twice row D's, only `yyyyMMdd`, `dd/MM/yyyy` and `MM/dd/yyyy` are built.
- **J. How fast can lines be cut?** Over bytes in memory, for short, long and all-quoted fields.
  *Prediction:* at 512 bits under a fifth of univocity's time. *Stop:* if it does not take under
  half of it at 512 and is not at least as fast at 256, K is not started.
- **K. Is a CSV query twice as fast?** Four parts: the block reader and plain lines; the values;
  modes and the corrupt record; filters first. *Prediction:* under a quarter of Spark's time at 512
  bits for 3 columns of 10. *Stop:* after the second part, if the first query is not twice as fast
  at 512 bits, the other two parts are not built and the source stays off.
- **L.** *Prediction:* no (3.6). *Stop:* it must save 0.1 of a whole query at 512 bits over K with
  filters first, and lose nowhere. One trial; after a no, the numbers are its result.
- **M.** *Prediction:* as K without the file. *Stop:* if row A finds no query shape where the fields
  are read apart, it is dropped.
- **N. What does checking skipped values cost?** *Prediction:* half of the gain that Mison reports
  is lost to it. *Stop:* under 2 times Jackson's speed at 512 bits, O and P are not started.
- **O, P.** As K, with its stop after the second part.
- **Q. Does the fuzzer find a wrong accept?** Each row first gets a planted fault: a layout accepted
  that Spark rejects, and a value off by one. *Prediction:* both are found in under 10,000 batches.
  *Stop:* a row whose planted faults are not found does not merge its kernel.
- **R. Where does Varka stand on the same files?** *Prediction:* ahead of Spark, and behind the best
  native engine on CSV. *Stop:* none. If G3 or G4 is missed, the post says so and by how much.

| goal | rows |
| :--- | :--- |
| G1 Spark's answer | C to I, K, M, O, P, Q |
| G2 one odd row | C, K |
| G3 casts | A, B, D to I |
| G4 CSV | J, K, L, M |
| G5 never slower | A, C, and the stop of every row |
| G6 one load | B |
| G7 the post | R |

## 5. Order, and what goes first if time is short

1. **A**, then **B** and **C**. Nothing else starts before C holds.
2. **D**, **F** beside it, then **E**, **G**, **H**. J may run at any time after A.
3. **K**, then **I**, **L**, **M**.
4. **N**, the trial. **O** and **P** only if the owner wants JSON here. **R** last.

If time is short, cut in this order: P, O, N, M, L, I, H, then J and K. Without H, G3 is not reached
for doubles, and a CSV scan with a double stays Spark's. Without J and K, G4 falls. **A to F with Q
is already a whole milestone**: dates, timestamps and integers from strings.

**What other milestones owe this one:** part 820a and its class (milestone 10); rows 854, 855 and
858, for the branch, the shell of a batch and the forms (milestone 12); row 366, which milestone 10
has beside its critical path. Row 862's verdict on one generated loop is read before L starts.

## 6. Tests

### 6.1 Spark is the oracle

- **A fuzzer of texts.** It draws a layout from the accepted list and then, for half of the texts,
  changes it: one byte, a byte more or less, spaces and control characters around, a sign, a day 31
  in a short month, 18 and 19 digits, a second of 60, bytes above 127, an empty string. Each batch
  has accepted and odd rows side by side, null rows whose offsets point at garbage, and text that
  ends at the last byte of its buffer. Spark's interpreted expression gives the expected value or
  the whole error. It runs in ANSI, without it, and as `TRY_CAST`, inside `CASE`, `AND` and filters.
- **A fuzzer of files.** Random schemas, lines, all three line ends, and every option of 3.5's table
  with values that meet the data (`nullValue='0'`), and the same file read by Spark's source. It
  compares rows, their order, the corrupt column, and under `FAILFAST` the error. Files are cut into
  splits at random places, a line end among them.
- **Spark's own suites** for the casts, CSV, JSON and the functions, run with Varka on. The lists of
  texts in `CastSuiteBase` and in cudf-spark-jni are fixed cases.
- **Count what was accepted.** A test that compares answers passes when nothing is accepted. So each
  one also fails if the share of accepted rows is not the one its generator drew.

### 6.2 Proofs

- **The layout's test, one byte at a time.** For each place in a layout and each of the 256 values
  of its byte, the test says what the grammar says, whatever the other bytes are. The solvers of
  `sql/varka/proofs` prove it over whole words.
- **The digits.** That a long of eight digits gives their number is a small bit-vector proof, for
  every one of the `10^8` texts. So are the fours and pairs, and the shift by the length.
- **Dates, all of them.** `dddd-dd-dd` has `10^8` texts. A nightly test compares every one with
  Spark's `stringToDate`, value or null.
- **The structure.** The running XOR by six steps equals the loop over the bits, for every word and
  both states at its start.
- **Doubles** start from row 366's proof, which holds the scale fixed. New are the scale as a value
  of the row, the table of powers, and that the text gives the right digits and scale.

## 7. Risks

- **The gain may be small outside 512 bits.** At 128 the lanes gave 1.3 times or nothing over the
  same arithmetic one at a time. Then the gain there is the better arithmetic, and it is still a
  gain over Spark. Row A and the run at 256 bits come before any claim.
- **Parsing may not be where a query's time goes.** Around a kernel over the Arrow cache, other work
  took about 95% (`m10/SCOPE.md` item 14). Row A exists for this.
- **The grammar is wide, and a wrong accept is a wrong answer.** The list of accepted layouts is
  short, the proofs cover it, and the fuzzer hunts just outside it.
- **Spark changes its grammar.** The oracle is the Spark that Varka is built with, so the nightly
  run sees it.
- **An odd line is dear.** It is Spark's whole path for that line, and a file with many of them
  gains nothing. The metric of odd lines and their reasons says which layout to take next.
- **The reader of CSV duplicates milestone 12's.** K takes its branch, its batch and its memory, and
  has only bytes, lines and fields of its own.
- **The third word and the starts and ends make row 820's class harder.** If they cost its users
  time, they become separate entries of the same class.
- **JSON may cost more to check than it saves.** That is why N is a trial, and last.

## 8. Questions for the owner

All are **open**. The plan goes on with the recommended answer until the owner says otherwise.

1. **Where does the milestone stop?**
   (a) *Casts and CSV, 13,500 lines.* Recommended. JSON becomes a later decision, with row N's trial
   as the last piece of work here. Pro: CSV has the simpler structure, all casts are used by it, and
   the two together make one story: a file of text, a filter and a sum. Con: many logs are JSON.
   (b) Casts only, 7,600 lines. Pro: the smallest, and no reader to keep. Con: text mostly arrives
   in files, and Spark would still cut them one line at a time.
   (c) Casts, CSV and JSON. Pro: everything that is text. Con: JSON must check what it skips (3.7),
   and 3,100 lines more than (a), with the least certain gain.
   *Example:* `SELECT sum(price) FROM logs WHERE day = DATE'2026-12-29'` over CSV is one scan in
   Varka with (a) and (c). With (b) Spark's parser makes the rows, and Varka only adds.
2. **Where do parsers that are not about dates live?** Dates and timestamps are vechrono's.
   (a) *In Varka first, and in a repository of their own later*, as you decided for the Parquet
   code. Recommended. Pro: the load, the odd rows and the kernels still change together. Con: others
   can use them only later, and moving them is work.
   (b) In vechrono. Pro: it has the builds, the proofs and the benchmarks. Con: a library of dates
   that parses prices confuses its users.
   (c) A new repository now. Pro: clean from the start, useful to others early. Con: every change of
   the load needs a release before Varka can use it.
   *Example:* the kernel that turns `9.50` into 950 is a class under `codegen/varka` with (a),
   and a dependency with its own version with (c).
3. **May small experiments run earlier, beside milestone 10?**
   (a) *Yes, those that change no engine code*: row A's casts over cached strings, and vechrono's
   kernels for dates and timestamps with the missing run at 256 bits. Recommended. Pro: they tell
   whether the milestone is worth its place, and cost milestone 10 nothing but machine time. Con:
   some attention.
   (b) No, nothing before the milestone opens. Pro: full attention on grouping. Con: the order of
   milestones is then chosen without these numbers.
   (c) Also rows B to D, right after part 820a. Pro: a fast `CAST(s AS DATE)` much earlier, and
   820's load is tested by a second user while it is young. Con: it takes builders and reviews from
   milestone 10.
   *Example:* with (a) we know before milestone 10 ends whether a query with `CAST(s AS DATE)`
   spends 20% or 70% of its time there.
4. **Before or after milestone 13, the documentation?**
   (a) *After it, as the numbers say.* Recommended. Milestone 13 needs a new expression as the trial
   of its "spec first" way, and a cast from text, with a grammar that can be written down, is a
   good one. Con: the book does not show parsing at first.
   (b) Before it. Pro: the milestone 12 reader is fresh, and the book covers parsing. Con: the book
   waits.
   *Example:* with (a), row D's list of accepted layouts is written as a spec and merged before its
   code.
