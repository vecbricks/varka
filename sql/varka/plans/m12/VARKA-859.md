# VARKA-859: Old files off the bridge

*Planned on 28 December 2026. Code was read at `db330e477be`; every `file:line` is of that commit.
Nothing was compiled or run for this plan.*
`EX`, `EJ`, `PF`, `PQ`, `V2`, `D`, `T` and `J` are the folders that `VARKA-854.md` and
`VARKA-855.md` name. The classes of rows 853 to 857 are used by name.

## 1. Where this came from

Row G of `PLAN.md`; the design is its 2.10. After rows 855 and 856 a file crosses the bridge if the
query reads from it an old-calendar date or timestamp, an `INT96`, a timestamp in milliseconds or a
type that Spark widens.

**It is not only about old files.** `INT96` is what Spark writes for `TIMESTAMP` today unless told
otherwise (`spark.sql.parquet.outputTimestampType`, `SQLConf.scala:2471`), so most Spark tables with
a timestamp are on the bridge until 859b.

**Done when** all of these are read by our reader with Spark's values and Spark's errors, and
`whyBridge` has no reason left but those that `VARKA-855.md` 3.6 marks "stays".

## 2. The admission check, done

1. **Which mode a file has** is Spark's code, called today by both v1 and v2
   (`DataSourceUtils.getRebaseSpec`, `EX/datasources/DataSourceUtils.scala:214`). It is called and
   not copied:

   - The footer has Spark's version (`org.apache.spark.version`): `LEGACY` if it is lower, *as
     text*, than "3.0.0" ("3.1.0" for `INT96`), or if the legacy key is there
     (`org.apache.spark.legacyDateTime`, `org.apache.spark.legacyINT96`); else `CORRECTED`.
   - No version: the read option `datetimeRebaseMode` or `int96RebaseMode`, else
     `spark.sql.parquet.datetimeRebaseModeInRead` or `...int96RebaseModeInRead`, each `EXCEPTION`,
     `CORRECTED` or `LEGACY`.
   - The zone of `LEGACY`: the footer's `org.apache.spark.timeZone`, else the JVM's.

   So `EXCEPTION` meets only files without Spark's version.
2. **What Spark does to a value** (`PQ/ParquetVectorUpdaterFactory.java:1949-1990`):

   | mode | value at or after the switch | before it |
   | :--- | :--- | :--- |
   | `CORRECTED` | kept | kept |
   | `LEGACY` | kept | `RebaseDateTime.rebaseJulianToGregorian...` |
   | `EXCEPTION` | kept | `newRebaseExceptionInRead(format)` (`DataSourceUtils.scala:263`) |

   The switch is `lastSwitchJulianDay()` = -141427, 15 October 1582, and `lastSwitchJulianTs()` =
   1900-01-01 00:00 UTC in microseconds. `format` is "Parquet", or "Parquet INT96".
3. **When the error comes**: for each value that is *decoded*, whether or not a filter drops it
   later. Skipped rows raise nothing (`skipValues`), nor does an entry of a dictionary that no
   decoded row uses: such dictionaries are looked up a row at a time
   (`VectorizedColumnReader.isLazyDecodingSupported`).
4. **The order of steps.** `INT96` to `TIMESTAMP`: to microseconds, then rebase by the *INT96* mode,
   then `convertTz` if it is set. Milliseconds to `TIMESTAMP`: `millisToMicros`, which fails on
   overflow, then rebase. `DATE` read as `TIMESTAMP_NTZ`: rebase the days, then to microseconds.
   `INT64` or `INT96` read as `TIMESTAMP_NTZ`: no rebase and no `convertTz`.
5. **`convertTz`** is set in both reader factories only if
   `spark.sql.parquet.int96TimestampConversion` is on and `created_by` does not start with
   "parquet-mr"; then each value is moved by `DateTimeUtils.convertTz(micros, convertTz, UTC)`.
6. **Null slots are harmless.** Rows 855's `Spread` leaves zero there. Zero is after both switches
   and converts to zero, so a loop may go over null rows. For `convertTz` it may not: the zone would
   move zero, which nobody sees, but it is work; the loop goes over all rows all the same.
7. **Nanosecond timestamps are not here.** `PLAN.md` 2.10 names `TIMESTAMP_LTZ(7..9)`.
   `VarkaParquetChoice.supports` refuses the type at planning (`VARKA-854.md` 3.3), as Arrow batches
   have no vector for it. So no file of theirs gets this far, and this row does nothing for them.
8. **Files to test with exist**: `sql/core/src/test/resources/test-data/before_1582_*` (date,
   `INT96` plain and dictionary, micros, millis; written by 2.4.5, 2.4.6 and 3.2.0),
   `impala_timestamp.parq`, `dec-in-*.parquet`, and row 853's variants with `int96`.

**What needs a run**: only the times of section 6. Nothing is decided by them but a faster loop.

## 3. The design

### 3.1 One place that converts (859a)

`EJ/varka/VarkaTimeConversion.java`:

    abstract sealed class VarkaTimeConversion {
      /** null if the stored values are the values. */
      static @Nullable VarkaTimeConversion of(PrimitiveType stored, DataType wanted,
          RebaseSpec datetime, RebaseSpec int96, @Nullable ZoneId convertTz)
      /** n stored values, to n of the vector's, all rows of a run, nulls as zero. */
      abstract void convert(long src, int n, long dst)
      /** One value; raises what Spark raises. */
      abstract long convert(long stored)
    }

It takes the place of `Widen` in the column reader for these columns: stored values are spread, then
converted buffer to buffer, or in place where the width is the same.

**The loop, for all kinds**: find the least and the greatest of the `n` stored values, by lanes
(`StoredBounds`, new in `D`: `longs(src, n, out)`, `ints(...)`). If the least is at or after the
switch *in the stored unit*, and both ends convert without overflow, then every value does: by lanes
nothing, times 1,000, or times 86,400,000,000. **Else a plain loop calls Spark's own functions,
value by value, in row order**: the same result, the same error, for the same first row. So no table
of zones is copied and no lane loop knows a calendar.

| stored | wanted | lanes, if all is after the switch |
| :--- | :--- | :--- |
| `DATE` | `DATE` | nothing |
| `TIMESTAMP` micros | `TIMESTAMP` | nothing |
| `TIMESTAMP` millis | `TIMESTAMP`, `TIMESTAMP_NTZ` | times 1,000 |
| `DATE` | `TIMESTAMP_NTZ` | widen, times 86,400,000,000 |

- In `CORRECTED` mode, and for `TIMESTAMP` to `NTZ`, the switch is the least value of the type.
- The plain loop's functions: `DateTimeUtils.millisToMicros`, `DateTimeUtils.daysToMicros(d, UTC)`,
  `rebaseJulianToGregorianDays`, `rebaseJulianToGregorianMicros(zone, micros)`,
  `newRebaseExceptionInRead`.
- *Not a kernel for old dates*: values before 1582 are rare, and Spark's own function is a search in
  a small table. Section 6 says when that is looked at again.

**Dictionaries.** Its values are converted when the page is loaded, through `convert(long)`. **If
any raises, the error is dropped and the column goes the long way for this chunk**: codes are read,
the stored values gathered, and `convert(src, n, dst)` runs over the rows, so that only a value of a
decoded row raises. With forms (row 858) such a chunk is given as plain. Two entries can become one
value; that is row 858's to know, and it does.

**Errors.** `SparkUpgradeException` and `ArithmeticException` leave the column reader as they are:
the wrapping of `VARKA-855.md` 3.5 takes only `PageFormatException`, parquet-java's exceptions and
bounds. What `ignoreCorruptFiles` then does is what it does for Spark's reader, as the same classes
arrive at the same place (`DataSourceUtils.shouldIgnoreCorruptFileException`, `:292`); test 6.

### 3.2 `EXCEPTION`, and what the scan leaves out

Spark raises for a decoded value even if the filter would drop its row. Our scan's filter (row 857)
would not decode it. So the scan's filter and row 857's block ranges are off for a file by

    /** Some asked column could raise for a row that a filter drops. */
    static boolean VarkaParquetFile.mustReadEveryRow(...)   // arguments as whyBridge

true if, for some asked column, *its* mode is `EXCEPTION`: the `INT96` mode for an `INT96` column
read as `TIMESTAMP`, the datetime mode for a stored `DATE`, also if read as `TIMESTAMP_NTZ`, and for
stored micros or millis read as `TIMESTAMP`. For the second kind only if
`VarkaPushdownGuard.allAfterSwitch` is false; `INT96` has no statistics. It gets both specs. The
filters that Spark pushes are pushed, so row groups and pages that Spark leaves out stay out. *One
difference stays*: where `VarkaPushdownGuard` drops an unsafe filter (a constant within a
millisecond, a signed zero) we decode more than Spark, and can raise where Spark skipped the block.
Spark's answer there can lack rows. The owner accepted this on 1 January 2027, and 859a writes it
into `docs/sql-varka.md` (`PLAN.md` section 7, question 6).

859a makes the method, with both modes, though `INT96` files are on the bridge until 859b. *The call
for the scan's filter*: whichever of 857b and 859a merges second adds it (`VARKA-857.md` 3.3). *The
call for block ranges and derived filters*: 857f, which waits for 859a (`VARKA-857.md` 3.7).

### 3.3 `INT96` (859b)

- **Stored**: 12 bytes, nanoseconds of the day as a little-endian `long`, then the Julian day as an
  `int`. To microseconds by `DateTimeUtils.fromJulianDay(day, nanos)`, the function that Spark's
  `ParquetRowConverter.binaryToSQLTimestamp` (`:1144`) calls.
- **Encodings**: `PLAIN` and dictionary. `Int96Values` (new, `EJ/varka`, since it calls Spark; not a
  child of the sealed `ValuesDecoder` in `D`): `init(address, size, n)`, `read(dst, n)`, `skip(n)`,
  a plain loop that writes microseconds. A dictionary is converted when it is loaded into the
  `long[]` that `DictionaryValues` gathers from.
- **Then** by the *INT96* mode the loop of 3.1, with stored unit microseconds, and `convertTz` last,
  each value by Spark's function.
- To `TIMESTAMP_NTZ`: neither.
- The dictionary's long way (3.1) works on the microseconds, which cannot raise by themselves.
- *No lanes for the plain form*: the default writer uses a dictionary, and one that ends inside the
  chunk leaves a loop of a load, a division by a constant and an addition. Section 6 has the rule.
- `INT96` columns have no usable statistics; `VarkaBlockStatistics` gives no range, and Spark pushes
  nothing for them.

### 3.4 Wider types (859c)

`getUpdater` (`PQ/ParquetVectorUpdaterFactory.java:78`) is the authority. New forms of `Widen` (in
`D`, no Spark needed), each checked against the updater named:

| stored | wanted | how |
| :--- | :--- | :--- |
| `INT32` | `BIGINT` | sign |
| `INT32` unsigned | `BIGINT` | mask of 32 bits |
| `INT32` | `DOUBLE` | convert, exact |
| `FLOAT` | `DOUBLE` | convert; NaN's bits as Java's cast gives |
| `INT64` unsigned | `DECIMAL(20, 0)` | high word 0 |
| `INT32`, `INT64` | `DECIMAL(p, s)`, other scale | 16 bytes, times a power of ten |
| fixed bytes, `BINARY` | `DECIMAL(p, s)`, other scale | the same, after turning the bytes |

- **Decimals.** Spark takes the pair only if neither scale nor digits before the point shrink
  (`isDecimalTypeMatched`, `:2045`), and then calls `setScale(scale, UNNECESSARY)`, which cannot
  round when the scale grows. A stored value over its own declared precision can pass 38 digits
  after the multiplication. So: the product by 64-bit halves with a check; if it leaves 128 bits,
  the value goes through Spark's `BigDecimal` way, one value, for its result or error.
- The gathers of a dictionary see converted values, as everywhere.
- A pair that `getUpdater` refuses stays Spark's error: its reason on the bridge remains, since
  Spark's reader words it best.

### 3.5 What is deliberately unchanged

Which mode a file has. What is pushed and skipped, which is row 857's. `TIME`, intervals and
nanosecond types. The writer: `LEGACY` writes stay with Spark. No kernel of the engine changes.

## 4. Files

- a: new `VarkaTimeConversion`, `StoredBounds`. Changed: `VarkaColumnReader`, `VarkaParquetFile`,
  `VarkaParquetReader`, both call sites, which hand in the modes and `convertTz`.
- b: new `Int96Values`. Changed: `VarkaColumnReader`, `VarkaParquetFile`.
- c: changed: `Widen`, `VarkaColumnReader`, `VarkaParquetFile`.

Hand-kept lists: `docs/sql-varka.md`, which files cross the bridge (each part);
`parquet_excluded.tsv` of row 854, whose stale lines fail; the cases of
`VarkaParquetBridgeReasonsSuite` (each part removes the ones it serves).

## 5. Tests, and what each is for

The right answer is Spark's reader with pushdown off; ours is read as `parrow`, which fails on the
bridge. "Same error": class, condition, and message.

859a, `VarkaOldCalendarSuite`, by subclass for v1 and v2:

1. `everyFileEveryMode`: files made in the test, with `ExampleParquetWriter` and extra footer keys:
   version absent, 2.4.8, 3.0.0, 3.0.0 with the legacy key, 3.2.0; zone key absent, `America/
   Los_Angeles`, `+07:30`, which is not in Spark's table; read mode by option, by configuration and
   by both, three values each. Values: around both switches (one before, on, after), 29 February
   1000, 1 January of year 1 and the day before, the least and greatest that Spark reads, null.
   Stored: `DATE`, micros, millis; wanted: `DATE`, `TIMESTAMP`, `TIMESTAMP_NTZ`. Plain and
   dictionary, both page versions, the encoding forced as in test 8 of row 855, since version 2
   would else choose delta, which is 855e's. *Fails for a rule of modes that is a copy and wrong.*
2. `theOldFiles`: each `before_1582_*` file against Spark, and against the literal values in
   `ParquetRebaseDatetimeSuite`.
3. `onlyDecodedRowsRaise`: `EXCEPTION`; an old value (a) in a row group that a pushed filter leaves
   out, (b) in a page that the index leaves out, (c) in a dictionary and in no row that is left, (d)
   in a row that the filter alone drops. No error for a to c, an error for d. *c fails if a
   dictionary is converted eagerly and raises; d if the scan's filter runs.* Until 857b, (d) passes
   by itself, so the later of 859a and 857b runs it with 857b's switch on.
4. `overflow`: milliseconds near the limit, `DATE` far out as `TIMESTAMP_NTZ`: Spark's error; in a
   null row's slot nothing.
5. `VarkaStoredBoundsSuite` (`D`): all lengths 0 to 70, the extreme value at each place.
6. `corruptIsNotOld`: with `ignoreCorruptFiles` on, a file that raises in `EXCEPTION` mode among
   good ones: both readers do the same.
7. `oldFilesInOneQueryWithNew`: files of 2.4.8 and 4.0 in one task, dates and integers.

859b, `VarkaInt96Suite`: test 1 with `INT96` and its own mode and key, a file of version 3.0.0 among
them, whose dates are `CORRECTED` and whose `INT96` is `LEGACY` (*fails if one mode serves both*);
nanoseconds that are no whole microsecond, before 1970 too; `impala_timestamp.parq` with the
conversion on and off and a session zone; a dictionary that ends, checked by the footer; row 853's
`int96` files.

859c, `VarkaWiderTypesSuite`: every pair of 3.4, with the extremes of the stored type, NaN and -0.0,
plain, dictionary and delta or split where the type can have it; then `ParquetTypeWideningSuite`
through 854's CI job with no excluded line. `dec-in-*.parquet` read with a larger scale. A stored
decimal past its precision, times 10^s: Spark's result or error. `VarkaWidenSuite` (in `D`; add to
it if row 855 has made it) against `BigInteger`, once more at 128 bits.

## 6. The measurement

Row 853's files with `int96`, and three files in `VarkaParquetWideBenchmark`: micros and dates
marked 2.4.8 with modern values, the same with a tenth of the values before the switch, and millis.
Arms `spark`, `varka`; the command of `VARKA-855.md` section 6.

- *Part a merges if* files of 2.4.8 with modern values take at most 3% longer than the same values
  in a new file, and every case beats Spark.
- *A loop by lanes* for old dates, or for plain `INT96`, is built only if `varka` loses to `spark`
  on its case. Then the lead files a row with the profile; the part merges with the file kind on the
  bridge, if the loss is over 5%, or as it is.

### 6.1 Predictions, registered before the run

1. The test of least and greatest costs under 0.1 ns a value and cannot be seen in a query.
2. `INT96` in a dictionary is as fast as `BIGINT` in one, and Spark is far behind, as it looks up 12
   bytes a row and converts each.
3. Files with a tenth of old values are near Spark's time: both call the same function.

## 7. Risks

1. *A zone of the JVM in tests*: `LEGACY` without a zone key uses it. Test 1 sets the default zone
   by `withDefaultTimeZone` and takes both.
2. *`spark.test.forceNoRebase`*, which `getRebaseSpec` reads in tests, turns all modes to
   `CORRECTED`: test 1 asserts that some value was moved.

## 8. Sequencing

| part | what | lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 859a | old dates and timestamps, milliseconds | 780 | 855d, 857a | 855e, 856, 857c |
| 859b | `INT96` | 480 | 859a, 853a | 857, 858 |
| 859c | wider types | 560 | 855f, 856b | 859a, 859b |

857a is first, since a file off the bridge must not be pruned by a filter that Spark moved. All
three change `whyBridge` and `VarkaColumnReader`, as 855e, 855f, 856 and 857 do: the later one
merges `master` first.

Step 0 of each part: `git grep -n "class VarkaPushdownGuard\|static.* whyBridge" -- sql/core/src`.

### 8.1 Part 859a: the old calendar

**Title:** `[VARKA-859] Read dates and timestamps of the old calendar into Arrow`
**Branch:** `varka-859a-old-calendar`, from `master` after 855d and 857a merged
**Size:** about 780 counted lines: 330 of main, 450 of tests.

1. `StoredBounds`, `VarkaTimeConversion`, with test 5 and the values of test 1 without files.
2. The reader, the dictionary's two ways, `whyBridge`, `mustReadEveryRow`; tests 1 to 7. Tests 1
   and 19 of row 857 for old files can then use `parrow`.
3. The benchmark's three files; dispatch; section 9.

### 8.2 Part 859b: INT96

**Title:** `[VARKA-859] Read INT96 timestamps into Arrow`
**Branch:** `varka-859b-int96`, from `master` after 859a and 853a merged
**Size:** about 480 counted lines: 170 of main, 310 of tests.

1. `Int96Values`, plain, and the dictionary into a `long[]`, against
   `ParquetRowConverter.binaryToSQLTimestamp` over random and extreme bytes.
2. The conversion with the `INT96` mode, then `convertTz`; `whyBridge`; the suite.
3. The benchmark's `int96` files no longer print `bridged`; dispatch; section 9.

### 8.3 Part 859c: wider types

**Title:** `[VARKA-859] Read columns whose type was widened after they were written`
**Branch:** `varka-859c-wider-types`, from `master` after 855f and 856b merged
**Size:** about 560 counted lines: 230 of main, 330 of tests.

1. One row of 3.4's table at a time, each with its line in `VarkaWidenSuite`, in the reader and in
   `VarkaWiderTypesSuite`, and its pair in `whyBridge`.
2. The way through `BigDecimal` for a product past 128 bits; the CI job of row 854; section 9.

## 9. Outcome

Not started.
