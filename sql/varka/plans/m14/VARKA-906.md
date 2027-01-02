# VARKA-906: Timestamps and times to text

*Planned on 1 January 2027. Varka was read at `a13b96683dc`, whose code is that of `7ce4e0dafcf` and
not on `master` yet, vechrono at `b0df0f2` on its `main`. Nothing was compiled or run in Java for
this plan; section 2 has what was checked in Python.*

`CG` is `sql/catalyst/src/main/java/org/apache/spark/sql/catalyst/expressions/codegen`, `UT` is
`sql/api/src/main/scala/org/apache/spark/sql/catalyst/util`. `L` is the folder
`src/main/java/io/github/vecbricks/vechrono` of `vecbricks/vechrono`. *Odd* is the word of
`VARKA-905.md`: a value whose text the lanes do not write.

## 1. Where this came from

Row T of `PLAN.md`: 3.6 there, "changing width", and G4. Row 905 brings the writer and the step
after the kernel; this row brings texts whose length depends on the value.

**Done when** `CAST(ts AS STRING)`, `CAST(tsn AS STRING)` and `CAST(t AS STRING)` run in kernels for
both timestamps in microseconds and for `TIME` of up to 6 digits, with Spark's text, zeros at the
end cut as Spark cuts them; the algorithm was merged in vechrono first; and the bar of G4 is met at
512 bits, or section 9 says why not.

## 2. The admission check, done

1. **The text of a timestamp** comes from `FractionTimestampFormatter`
   (`UT/TimestampFormatter.scala:598`), by `ToStringBase` of `sql/catalyst`. The cast calls
   `format(Long)`, which uses `DateTimeFormatterHelper.fractionFormatter` (:275): the ISO date, a
   space, the time, and a fraction of 0 to 9 digits with its point, **none if it is 0**. The
   override beside it that takes a `java.sql.Timestamp` is another way in, and the cast does not use
   it. So the policy `LEGACY` changes nothing here, other than for a date.
2. **The two timestamps differ by the zone alone.** `TIMESTAMP_NTZ` is written in UTC. `TIMESTAMP`
   is written at the session's zone, so its text is that of its local time, which milestone 9's node
   `ToLocal` gives (`CG/varka/VarkaZoneNodes.java:43`).
3. **A time** is a long of nanoseconds, written by `FractionTimeFormatter` with the same rule. With
   a precision of 7 to 9 it can have nine digits.
4. **The lengths.** 19 bytes, or 21 to 26, for a timestamp; 8, or 10 to 15, for a time. So four
   words and two. No text has one byte more than the whole second: a point never stands alone.
5. **Years outside 0 to 9999** have a sign and more bytes, as for dates.
6. **The arithmetic was tried in Python**: 500,000 timestamps and 500,000 times, a quarter of them
   with no fraction and half with one of 1 or 3 digits at most, put into columns with nulls and with
   odd values of 1 to 299 bytes: 0 differences in the bytes, the offsets, and the zeros after the
   end. The planted faults were found: one zero too many cut, a point with no digit, bytes left
   after the end. Both forms of 3.2 were run on all 1,000,000 fractions
   (`results/VARKA-904-text-pattern-check.txt`).
7. **The library** has the clock's fields (`ClockFields`) and, after row 905, the digits of a date.

## 3. The design

### 3.1 The digits of the clock and of the fraction

Hour, minute and second are three numbers below 100 in one long, 16 bits apart, and become digits as
the fields of a date do in `VARKA-905.md` 3.1. The fraction `f` is below a million and is three
numbers below 100 too:

```
f        123400
top      f * 671089 >> 26         = f / 100       1234      right for 0 to 999,999, all tried
first    top * 5243 >> 19         = top / 100     12
fields   12 | 34 | 00
digits   1 2 3 4 0 0              in the bytes 2 to 7 of a word
```

Both products have factors under 32 bits. **C2 uses the cheap `VPMULUDQ` only where it sees that**,
in a mask on each operand (`has_uint_inputs`; `VarkaVectorWalk.java:2280` has the same). So both are
masked with a broadcast `0xFFFFFFFF`, and L1 looks for `vpmuludq` in the disassembly at each width.
Without it AVX2 builds a long product from several.

### 3.2 Where the text ends

The digits are values 0 to 9 in the bytes, before `'0'` is added. The last byte that is not 0 tells
the length:

- **one text at a time**: `8 - (Long.numberOfLeadingZeros(w) >>> 3)`, the count of bytes up to the
  last digit that stays; 0 if the fraction is 0;
- **in lanes**: `w |= w >>> 8`, then by 16, then by 32. Now every byte before the last digit is not
  0 either. `(w + 0x7F..7F) & 0x80..80` has one bit for each such byte, and they are added up by
  three shifts and sums. The count of leading zeros in lanes is one instruction with AVX512CD alone,
  and C2 builds it from several without, so the lanes do not ask for it.

`c` bytes up to the last digit are `c - 2` digits, so the text has `c - 1` bytes more than the whole
second, with the point; none if `c` is 0. Then the bytes after the end are made 0, since words that
serve as a key need it.

### 3.3 The words

| text | word 0 | word 1 | word 2 | word 3 |
| :--- | :--- | :--- | :--- | :--- |
| timestamp | `2026-12-` | `29 10:15` | `:30.1234` | `56` |
| time | `10:15:30` | `.123456` | | |

### 3.4 The library

```java
public final class VChrono {
  /** Writes uuuu-MM-dd HH:mm:ss[.ffffff] of up to 64 local times in microseconds. words[64 * k + i]
      is word k of text i. Returns a bit for each that was written: the years 0 to 9999. */
  public static long formatLocalMicros(
      long[] micros, int from, int rows, long[] words, long[] lengths);
  /** Writes HH:mm:ss[.ffffff] of up to 64 times of day in microseconds. */
  public static long formatMicroOfDay(
      long[] micros, int from, int rows, long[] words, long[] lengths);
}
```

- **The contract** is a formatter that the JDK makes: `ISO_LOCAL_DATE`, a space, `HH:mm:ss`, and
  `appendFraction(MICRO_OF_SECOND, 0, 6, true)`. `LocalDateTime.toString` is not it: that leaves the
  seconds out when they are 0, and writes 3 or 6 digits.
- **The upper level**: `LocalDateTimeVector.format(byte[], int, int[])`, in the shape of row 905's.
- The plain form of each is public beside it, as in row 905.

### 3.5 Varka

`CG/varka/StampTextWriter.java` and `TimeTextWriter.java` are two `TextWriter`s of row 905. What
the hidden output of `TextOutput` computes is:

| cast of | the value, a long |
| :--- | :--- |
| `TIMESTAMP_NTZ` | the column, or the expression |
| `TIMESTAMP` | `ToLocal(ts, zone)`, as `VarkaZoneCompiler.toLocal` (:978) makes it |
| `TIME(p)`, `p` at most 6 | the nanoseconds divided by 1,000, a `ConstDivide`: under 2^47 |

- **Declined when planned**: `TIME` of 7 to 9 digits, the timestamps in nanoseconds, and a zone that
  milestone 9 has no kernel for.
- **An odd value** is written by Spark's `FractionTimestampFormatter` **in UTC** from the local
  value, for both timestamps. For `TIMESTAMP` that is the same text as from the instant at the
  session's zone, because the formatter asks the zone for the local time and nothing else. A test
  has both.
- **A batch that `ToLocal` sends back** goes back as today: an instant past the year 2100 in a zone
  with a yearly rule. The writer does not see it.
- **A time has no odd value.**
- **The step takes the lengths** from the writer. Its other way, offsets as multiples of a width, is
  not used here, even where all lengths of a block are equal. Prediction 3 says what that costs.

**The third way to store is asked again.** `compress` of row 905 takes changing widths, and texts of
26 bytes fill a register with two. L1 times it beside `stores`, at 512 bits.

### 3.6 Words as the key of a group: not here

`PLAN.md` gave this row the offer of words to row 820. It has moved to row 907, 3.6: a timestamp's
text has over 16 bytes and is no key of row 820, and nobody groups by the text of a whole time.

### 3.7 What is deliberately unchanged

The emitter, `ToLocal` and its tables, row 905's writer and step. The `Timestamp` override of
Spark's formatter. Intervals to text.

### 3.8 Registered op counts

No node is new, and no recorded kernel moves.

## 4. Files

| file | what | part |
|---|---|---|
| library: `L/ClockText.java`, `DateText.java`, `VChrono.java`, `LocalDateTimeVector.java`, `Faults.java`; tests, `Fuzz`; `docs/USING.md`, `CHANGELOG.md`, `dev/mutants.txt` | 3.1 to 3.4 | L1 |
| library: `src/jmh` `WriteBenchmark`, `bench/results` | section 6 | L1 |
| `CG/varka/ClockText.java`, `StampTextWriter.java`, `TimeTextWriter.java` | 3.5 | a |
| `CG/VarkaTextCompiler.java`, `VarkaExpressionCompiler.java` | three casts in `classify` | a |
| `sql/varka/proofs/digits_out.smt2` | the fraction's two divisions, and the count of 3.2 | a |
| `sql/core` tests: sections of `VarkaTextWriteBenchmark`, results, the constants a width | section 6 | b |

**Lists kept by hand**: as in `VARKA-905.md` 4, with `string` over the three types.

## 5. Tests, and what each is for

In the library, against the formatter of 3.4:

- **Every fraction** 0 to 999,999 at one second, by both forms. *Fails for a zero too many cut, and
  for a wrong constant.*
- **Every second of a day** with no fraction, and with `.000001`.
- **Drawn local times** of the years 0 to 9999, the microsecond before and after both ends, and
  times before 1970 with a fraction. *Fails if the division of the day rounds toward zero.*
- **There and back** through row 900's parser.
- **Zeros after the end**: all bytes of the words past the length.
- **Planted faults**: those of the script, and a length of 20.

In Varka:

- **`StampTextWriterSuite`** (a; twin at 128 bits): both writers against Spark's formatters through
  `TextColumnWriter`, blocks of 1 to 64 rows, odd rows between.
- **`VarkaTimestampToTextSuite`** (a): the three casts over columns and over expressions
  (`ts + INTERVAL 1 DAY`, `date_trunc('HOUR', ts)`), in one projection with a date's, with nulls, as
  rows and as a columnar result. Each asserts its Varka node and the batches served.
- **`the zone`** (a): `America/New_York` over both changes of the clock, `Pacific/Apia` around 30
  December 2011, `Asia/Kolkata`, and `Europe/Amsterdam` in 1900, whose offset has seconds. *Fails if
  the value is written in UTC.*
- **`odd years`** (a): -1, 10000, and both ends of `TIMESTAMP_NTZ`, among good rows: served, with
  Spark's text. For `TIMESTAMP` the year 10000 in `UTC` is served and in `America/New_York` goes
  back, once.
- **`declines`** (a): `TIME(7)` and `TIME(9)` with the reason and Spark's answer.
- **`LEGACY` changes nothing** (a): the three casts are still served, with equal answers.
- **The proof**: `f * 671089 >> 26` is `f / 100` for all `f` below a million; 3.2's count is the
  place of the last byte that is not 0, for every long with bytes 0 to 9. *Planted faults*: 671088,
  and no shift by 32.

## 6. The measurement

**In the library**: `WriteBenchmark` with a timestamp and a time: the plain form, `stores`,
`compress`, and the JDK; no fraction, 3 digits, 6 digits, mixed; the three widths and Arm.

**In Varka**: sections of `VarkaTextWriteBenchmark` (905c), by its rules. Arms: row path, `plain`,
the chosen form. All end in `toRdd().count()`.

| section | values | odd rows |
| :--- | :--- | :--- |
| `SELECT CAST(tsn AS STRING)` | fractions mixed: a third none, a third 3 digits, a third 6 | 0, 1, 10, 100% |
| `SELECT CAST(ts AS STRING)`, `America/New_York` | the same, one year | 0 |
| `SELECT CAST(t AS STRING)`, `TIME(6)` | the same | 0 |
| `SELECT CAST(tsn AS STRING)`, the columnar loop of 905 | no fraction | 0 |

An odd timestamp is one of the year 12026.

**The rules**, for each width: those of `VARKA-905.md` 6, each cast for itself, with its section at
0% and, for `tsn`, at 1%. `compress` is built only if it saves a tenth of the query's time and not
of the kernel's, in two runs on different days; it then is a part of its own with its own plan.

### 6.1 Predictions, registered before the run

1. In the library at 512 bits a timestamp takes 1.5 to 2 times a date's time: four stores and not
   two, and twice the arithmetic.
2. The share saved of Spark's time is larger than for a date, since Spark's formatter walks over
   more fields. Spark's own benchmark has 288.1 ns on the EPYC 7763 for a query that makes a
   timestamp and writes it, of which the writing is most (`PLAN.md` 2.2).
3. The sum of the lengths and the count of 3.2 take under 0.5 ns a row together.
4. `compress` saves over a tenth of the kernel at 512 bits, and under a tenth of the query.
5. `ToLocal` adds under 1 ns a row for one year of values.

## 7. Risks

1. *Mixed lengths and the branch predictor.* The store of a row has no branch on its length: it
   always writes all words. So mixed fractions cost what equal ones do. The library's benchmark has
   both, and a difference over 10% is a fault in the loop.
2. *Four stores a row for 19 bytes.* A time without a fraction needs three. A block whose lengths
   are all at most 24 may take a loop of three; L1 tries it, and keeps it for a tenth.
3. *Spark changes its fraction.* The suite compares with Spark's formatter and not with a copy.

## 8. Sequencing

Only if row 905 met its bar. L1 after 905's L2 and 900's L1; 906a after 905b and L1; 906b last.

**Check again before you start:**

- `VARKA-905.md` section 9: the chosen way to store, whether rows 906 and 907 are to be built, and
  the final shape of `TextWriter`: does it give a length a row;
- the nodes of milestone 9: `ToLocal`, its range, and which zones it declines;
- `TimeFormatter.scala` and `TimestampFormatter.scala`: the fraction's rule;
- `VARKA-896.md` section 9: the bar for `ts`, `tsf` and `t`.

| part | title | lines |
| :--- | :--- | ---: |
| L1 | `[VECHRONO-<issue>] Write timestamps and times as text`: both forms, the upper level, tests, faults, mutants, benchmark and results | 600 |
| 906a | `[VARKA-906] Cast timestamps and times to text in kernels`, branch `varka-906a-timestamp-to-text`: 220 of code, 300 of tests, 40 of the proof | 560 |
| 906b | `[VARKA-906] Time the casts of timestamps and times to text`, branch `varka-906b-write-times`: the sections, the runs, the constants, section 9 | 180 |

Commands: `build/sbt 'catalyst/testOnly *StampTextWriter*'`, then `build/sbt 'sql/testOnly
*VarkaTimestampToText* *VarkaDateToText*'`; `dev/varka_regen_generated.sh --all`.

## 9. Outcome

Not started.
