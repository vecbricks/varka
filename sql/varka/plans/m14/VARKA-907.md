# VARKA-907: Writing by a pattern

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `EX` is
`sql/catalyst/src/main/scala/org/apache/spark/sql/catalyst/expressions`. `L` is the folder
`src/main/java/io/github/vecbricks/vechrono` of `vecbricks/vechrono`. *Odd* is the word of
`VARKA-905.md`; a *move* and the *numbers* 0 to 2 are those of `VARKA-904.md` 3.2.

## 1. Where this came from

Row U of `PLAN.md`: 3.7 there, and G4. It joins the class of patterns of row 904 with the writer of
row 905. Question 1 of `PLAN.md` is open with the owner; this plan assumes its answer (a), that
`MMM`, `E`, `dayname` and `monthname` are kernels.

**Done when** `date_format`, `from_unixtime`, and `to_char` and `to_varchar` of a date or a time,
with a literal pattern of fixed fields, run in one kernel, and `dayname` and `monthname` with them,
with Spark's text; the algorithm was merged in vechrono first; and the bar of G4 is met at 512 bits,
or section 9 says why not.

## 2. The admission check, done

1. **`date_format`** is `DateFormatClass` (`EX/datetimeExpressions.scala:1700`). Its input is a
   `TIMESTAMP`, a time, or a timestamp in nanoseconds. A date and a `TIMESTAMP_NTZ` are cast to
   `TIMESTAMP` first, so both go through an instant at the session's zone.
2. **`to_char` and `to_varchar`** of a date or a time become `DateFormatClass` in the builder
   (`numberFormatExpressions.scala:276`), so they need nothing of their own.
3. **`from_unixtime`** is `FromUnixTime` (:2538). It multiplies the seconds by a million **and lets
   the long wrap**, in every mode. With no pattern it has `yyyy-MM-dd HH:mm:ss`.
4. **`dayname` and `monthname`** (:1669 and :1641) take a `DATE` and cannot raise. Their text is
   `TextStyle.SHORT` in `Locale.US`, from the JDK (`DateTimeUtils.scala:279` and :290).
5. **A time with a letter of a date** raises `INVALID_PARAMETER_VALUE.PATTERN` for a row, by
   `formatTimeWithError`. Such a pattern is declined.
6. **Writing takes more patterns than reading.** `yyyyMMddHHmmssSSS` is odd to read, as the year has
   no fixed width there, and plain to write.
7. **`S` cuts and does not round**: `SSS` of `.123999` is `123`. So a `TIME(9)` with at most six `S`
   can be written from its microseconds.
8. **Spark pulls a computed key out of a `GROUP BY`**, into a projection below the aggregate
   (`PullOutGroupingExpressions.scala`). So `GROUP BY date_format(ts, 'yyyy-MM')` has this row's
   output as its key with no work here, and row 820 reads it as it reads any column of text.
9. **The constants were tried in Python**, the same as for reading: 10,010 patterns with 50 values
   each, and 10,000 more with the name of a month, of a day, or both: 0 differences in 1,000,500
   texts. Faults planted in it were found, a day of the week off by one and a name written over a
   digit among them (`results/text-pattern-check.txt`).

## 3. The design

### 3.1 The same constants, the other way

Row 904's moves take bytes of the text to three numbers. Written the other way round, they take the
bytes of the numbers to the text:

```
number 0   2 0 2 6 1 2 2 9        from the day, VARKA-905.md 3.1
number 1   1 0 1 5 3 0 . .        from the clock, VARKA-906.md 3.1
number 2   . . 1 2 3 4 5 6        from the fraction, the same
number 3   D e c T u e . .        new: the two names, 3.2

word k of the text  =  the pattern's word k  |  for each move: (number & mask), shifted to its place
```

A move whose field lies across the border of two words gives a part to each. For a word `k` and a
move, the two shifts are constants of the pattern, and a move that gives word `k` nothing is left
out when the pattern is made. So `yyyy-MM` is one word, two moves and no fraction.

**Only what the pattern needs is computed.** Without a field of the clock numbers 1 and 2 are not
made; without `S` number 2 is not. `yyyy-MM` needs the calendar and nothing else.

**Passes over a block of 64 rows**, as in `VARKA-904.md` 3.3 and for the same reason: one pass a
number, and one pass a word and move.

### 3.2 The names

Number 3 holds the month's name in its bytes 0 to 2 and the day's in 3 to 5. Each comes from a table
of 12 or 7 longs, **one row at a time**, in a pass that runs only for a pattern with a name: a
lookup in a table of 12 longs has no form in lanes that is good at all three widths. The day of the
week is `floorMod(day + 3, 7)`. In the pattern's own words the place of a name is 0 and not `'0'`,
so that the `or` puts the letters in.

**The JDK fills the tables**, once a pattern, with `TextStyle.SHORT` and `Locale.US`. So they are
Spark's whatever the JDK's data says. An entry that has not three ASCII bytes makes the pattern one
that the library does not take.

`E`, `EE` and `EEE` are the same. `EEEE`, `MMMM` and `LLL` are not taken.

### 3.3 The library

```java
public final class TextPattern {          // of row 904; new here:
  /** Of row 904; now false for a pattern with a name too. */
  public boolean reads();
  /** Writes up to 64 local times in microseconds; words[64 * k + i] is word k of text i, and every
      text has length() bytes. Returns a bit for each that was written: the years 0 to 9999. */
  public long format(long[] micros, int from, int rows, long[] words);
  /** The same for days. */
  public long formatDays(long[] epochDay, int from, int rows, long[] words);
  /** One text, its words into the array. */
  public boolean format(long micros, long[] words);
}
```

- **The contract** is the formatter of `VARKA-904.md` 3.4 in `Locale.US`, used to write. For a year
  that is not in 0 to 9999 it writes more than four digits or a sign, and the row is reported.
- `parse` of a pattern that does not read throws an `IllegalStateException`.
- **The upper level**: `LocalDateTimeVector.format(byte[], int, int[], TextPattern)`.

### 3.4 Varka

`CG/varka/PatternTextWriter.java` is one more `TextWriter` of row 905, over the port of
`TextPattern`. All its texts have one width, so without a null and without an odd row the offsets
are multiples of it. What the hidden output of `TextOutput` computes:

| Spark's tree | the value |
| :--- | :--- |
| `DateFormatClass` over a `TIMESTAMP` | `ToLocal(ts, zone)` |
| over a date or a `TIMESTAMP_NTZ` | the same over Spark's own cast to `TIMESTAMP`, compiled as it stands. It is not cut short: in `Pacific/Apia` the 30 December 2011 is written as the 31st |
| over a `TIME(p)`, every `p` | the nanoseconds divided by 1,000 |
| `FromUnixTime` | `ToLocal` over a product with `Overflow.WRAP` |
| `DayName`, `MonthName` | the date, with the patterns `E` and `MMM` |

- **Declined when planned**, with the reason: what `PLAN.md` 3.7 lists; a pattern over 32 bytes; 7
  to 9 letters `S`; a field written twice; the policies `LEGACY` and `EXCEPTION`, other than for
  `dayname` and `monthname`, which have no policy; a timestamp in nanoseconds.
- **Two patterns are kept**, as in `VARKA-904.md` 3.5: the user's own for Spark's formatter, and for
  `TextPattern` what Spark's `convertIncompatiblePattern(pattern, false)` makes of it. If that
  throws, as for `uuuu`, the expression declines and Spark raises its error.
- **One preparation a task**, counted by the same test hook.
- **The pattern proves itself** as there: the twelve moments are written by both.
  With a name there are 19 more, one for each month and each day of the week.
- **An odd value** is written by the formatter that Spark's expression would make, in UTC, from the
  local value, for the reason in `VARKA-906.md` 3.5. For the two names it is Spark's own function.
- **`from_unixtime` far out**: the product wraps in silence, and what comes out is a value like any
  other. If it lies in the years 0 to 9999 it is served. If not, it is odd in UTC; in a zone with a
  table `ToLocal` sends the batch back, as today.

### 3.5 What is deliberately unchanged

The reading side of `TextPattern`. Row 905's step and writer. A pattern from a column. `to_char` of
a number, which has other patterns.

### 3.6 Words as the key of a group: measured, not built

`PLAN.md` 3.6 wanted to hand the words of a short text to row 820 as the key, without writing any
bytes. By item 8 of section 2 the query works without it: the text is written, and row 820 loads it
again. What the short way would save is one store and one load a row. What it needs is a new kind of
key in rows 818 and 820, a column that is words already, and neither has a place for it. So 907c
times both halves in one query, and section 9 says what share they are. If it is a tenth or more, a
row is filed for it after milestone 10's keys are built. This is a question for the owner in the
report of this plan, and the plan assumes this answer.

### 3.7 Registered op counts

No node is new, and no recorded kernel moves.

## 4. Files

| file | what | part |
|---|---|---|
| library: `L/TextPattern.java`, `LocalDateTimeVector.java`, `Faults.java`; `TextPatternTest`, `Fuzz`; `docs/USING.md`, `CHANGELOG.md`, `dev/mutants.txt` | 3.1 to 3.3 | L1 |
| library: `src/jmh` `PatternBenchmark`, `bench/results` | section 6 | L1 |
| `CG/varka/TextPattern.java`, `PatternTextWriter.java` | 3.4 | a |
| `CG/VarkaTextCompiler.java`, `VarkaExpressionCompiler.java` | `DateFormatClass` and `FromUnixTime` in a; `MMM`, `E` and the two functions of names in b | a, b |
| `sql/varka/proofs/pattern_text.smt2` | section 5 | a |
| `sql/core` tests: sections of `VarkaTextWriteBenchmark`, results, the constants a width | section 6; those with a name in b | b, c |

**Lists kept by hand**: as in `VARKA-905.md` 4, with the names of section 1; the rows of
`coverage.json` for `DateFormatClass`, `FromUnixTime`, `DayName` and `MonthName`; and the tests that
say that these decline: `git grep -n "date_format(\|from_unixtime(\|dayname(\|monthname(" --
sql/core/src/test/java sql/catalyst/src/test/java`.

## 5. Tests, and what each is for

In the library, against the formatter of 3.3:

- **Patterns drawn as in the script**, 2,000 in the normal run and more at night, with and without
  names, 100 values each, by both forms, blocks of 1 to 64.
- **A field across the border of two words**, at each of its places, a name too. *Fails if the
  second part is lost.*
- **Every day of 1999 to 2001** with `E` and `MMM`, and days before 1970. *Fails if the day of the
  week is a remainder with a sign.*
- **There and back**: a pattern that reads, with all its fields, gives the same value again.
- **`yyyyMMddHHmmssSSS`** and a pattern of exactly 32 bytes; 33 bytes are not taken.
- **Planted faults**: those of the script that touch writing.

In Varka:

- **`PatternTextWriterSuite`** (a; twin at 128 bits): against Spark's formatter through
  `TextColumnWriter`, odd rows and nulls between, and blocks with neither.
- **`VarkaPatternToTextSuite`** (a, grows in b): each function of section 1 over each of its input
  types, as an output, beside other outputs, and as the key of a `GROUP BY` with Spark's aggregate
  above. Each asserts its Varka node and the batches served.
- **`the zone`** (a): `date_format(d, 'yyyy-MM-dd')` in `Pacific/Apia` for 30 December 2011, and for
  a midnight that `America/Sao_Paulo` skipped; `TIMESTAMP_NTZ` in a gap. *Fails if the way through
  the instant is cut short.*
- **`from_unixtime wraps`** (a), in ANSI too, each among good rows, with Spark's answer. First
  `Long.MAX_VALUE` seconds, whose product wraps to -1,000,000 microseconds: served, no odd row.
  Then `10^13` seconds, which wrap to about `-8.4 * 10^18`: one odd row in UTC, and one batch gone
  back in `America/New_York`. *Fails if the product raises, or the wrapped value is taken for a
  good one.*
- **`text alone`** (a): a pattern of quoted text with no field, `'Hello'` in quotes, over a null
  too.
- **`S cuts`** (a): `.999999` with one to six `S`, and a `TIME(9)` with nine digits.
- **`a letter of a date over a time`** (a): declined, and the row raises Spark's error; with no row
  that is not null nothing raises.
- **`declined patterns`** (a): one of each kind, with its reason; `uuuu`, with Spark's error;
  `LEGACY` for `date_format`, and `dayname` under `LEGACY` served.
- **`names`** (b): every month and day of the week, in both functions and both letters, in
  years -1, 0, 9999 and 10000; and a JVM with the default locale `de-DE`. *Fails if the table is
  filled by the JVM's locale.*
- **The proof**: a move and its part in the next word give each byte of the number once, at every
  place from 0 to 31. *Planted fault*: the shift of the second part off by 8.

## 6. The measurement

**In the library**: `PatternBenchmark` with `uuuu-MM`, `MM/dd/uuuu`, `uuuu-MM-dd HH:mm:ss` and
`E, dd MMM uuuu`, `words`, `lanes` and the JDK; `uuuu-MM-dd` beside row 905's own writer; the three
widths and Arm.

**In Varka**: sections of `VarkaTextWriteBenchmark` (905c), by its rules. Arms: row path, `words`,
`lanes`. The first seven end in `toRdd().count()`.

| section | odd rows |
| :--- | :--- |
| `date_format(ts, 'yyyy-MM')`, one year, `America/New_York` | 0 |
| the same in `UTC` | 0, 1, 10% |
| `date_format(d, 'MM/dd/yyyy')` | 0 |
| `date_format(tsn, 'yyyy-MM-dd HH:mm:ss')` in `UTC` | 0, 100% |
| `from_unixtime(l)` | 0 |
| `date_format(d, 'E, dd MMM yyyy')` | 0 |
| `dayname(d)` | 0 |
| `SELECT date_format(ts, 'yyyy-MM'), count(*) .. GROUP BY 1`, with the text written and, by a test hook, with the writer's store and row 820's load run twice | 0 |

An odd timestamp is one of the year 12026. In `America/New_York` such a batch goes back, since the
zone's table ends in 2100, so the sections with odd rows run in `UTC`. The last section needs part
820c; without it the query is timed over Spark's aggregate, and the share stays open.

**The rules**, for each width: those of `VARKA-905.md` 6, with the first section for rule 1 at 0%
and the second at 1%. And:

- the stop of `PLAN.md` section 4, U: the two sections with a name are timed **in 907b, before it
  merges**. If they do not "save" against the row path, 907b is not merged, and `MMM` and `E` in
  `date_format` stay declined as they are in 907a. Since their pass runs for their patterns alone,
  they cost the others nothing, and a test of the plan's passes says so;
- if `uuuu-MM-dd` takes under 1.1 times row 905's own writer in two runs, that writer is removed and
  the cast of a date becomes a pattern.

### 6.1 Predictions, registered before the run

1. `yyyy-MM` is the fastest of all texts, one word and two moves, at under 2 ns a row for the kernel
   at 512 bits without the zone.
2. Against the row path the factors are larger than for the casts: Spark's formatter prints each
   field through an object of its own.
3. A name costs 1 to 1.5 ns a row, two loads from a table and a remainder by 7.
4. `uuuu-MM-dd` takes 1.2 to 1.4 times row 905's writer, so both stay.
5. The store and the load of the last section are under a tenth of the grouped query.

## 7. Risks

1. *The JDK's names change with its data.* The tables come from the running JDK, and the 19 moments
   stand behind them. A JDK whose September is `Sept` makes the patterns with `MMM` decline, and
   never gives a wrong text.
2. *Passes that grow with the pattern.* A pattern of six fields and three words has up to nine moves
   and parts. The section `yyyy-MM-dd HH:mm:ss` has such a pattern, and its `lanes` must still beat
   `words`.
3. *One class for two directions.* A change for writing may slow the reading. 907a runs row 904's
   sections again, and a loss over 5% in two runs holds the merge back.

## 8. Sequencing

Only if row 905 met its bar. L1 after 904's L2 and 906's L1, whose digits of the clock it uses. 907a
after 904a, 905b, 906a (its `ClockText.java`) and L1; 907b after 907a; 907c last.

**Check again before you start:**

- the owner's answer to question 1 of `PLAN.md`: with (b) there is no 907b, and L1 has no names;
- `VARKA-905.md` and `VARKA-906.md`, section 9: the way to store, and whether this row is to be
  built;
- `VARKA-904.md` section 9: what `TextPattern` looks like, and the exact rule for `S` beside digits;
- `DateFormatClass`, `FromUnixTime` and the two names: their input types and errors;
- rows 818 and 820: whether a computed text can be a key, and by which loads.

| part | title | lines |
| :--- | :--- | ---: |
| L1 | `[VECHRONO-<issue>] Write texts by a pattern`: the other way of the moves, the names, the upper level, tests, faults, mutants, benchmark and results | 600 |
| 907a | `[VARKA-907] Run date_format and from_unixtime in a kernel`, branch `varka-907a-date-format`: 300 of code, 360 of tests, 40 of the proof | 700 |
| 907b | `[VARKA-907] Write the names of months and days in a kernel`, branch `varka-907b-names`: 70 of code, 110 of tests, 70 of the two sections and their runs | 250 |
| 907c | `[VARKA-907] Time the writing by a pattern`, branch `varka-907c-times`: the other sections, the hook, the runs, the constants, section 9 | 200 |

Commands: `build/sbt 'catalyst/testOnly *PatternTextWriter* *PatternTextLanes*'`, then `build/sbt
'sql/testOnly *VarkaPatternToText* *VarkaPatternFromText*'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
