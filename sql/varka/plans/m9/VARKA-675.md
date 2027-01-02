# VARKA-675: the functions of the nanosecond timestamps

## 1. Where this came from

Row 675 of `PLAN.md`, by the owner's decision 1: what Spark accepts over `TIMESTAMP_NTZ(p)` and
`TIMESTAMP_LTZ(p)`, `p` from 7 to 9, beside the fields (row 673) and the casts (row 674).

Its line said that rows 662 and 699 come first. *31 December 2026, the lead's decision:* parts a and
b of row 699 are enough: they read and write Spark's own two words, and no part here depends on the
form that row 662 chooses. `VARKA-699.md` section 8 lists what each entry needs.

A value is two words: `m`, the microseconds since the epoch, floored, and `n`, the nanoseconds within
that microsecond, 0 to 999.

## 2. The admission check, done

Read from Spark's `datetimeExpressions.scala` and `DateTimeUtils.scala`. No JVM ran.

| entry | the result's words | where it raises |
| :--- | :--- | :--- |
| `unix_seconds`, `unix_millis`, `unix_micros` | one `BIGINT`: `floorDiv(m, unit)` | never |
| `ts + dt`, `ts - dt`, `ts + ym`, `ts - ym` | the microsecond sum of `m`; `n` kept | as the microsecond sum |
| `timestampadd` of a microsecond or more | the same | the same |
| `timestampadd(NANOSECOND, q, ts)` | the sum with the carry, below; `n` floored to `p` digits | where a sum leaves a long |
| `date_trunc` | the microsecond cut of `m`; `n` is 0, for `MICROSECOND` too | as the microsecond cut: where it leaves a long, so never for `MICROSECOND` |
| `from_utc_timestamp`, `to_utc_timestamp`, `convert_timezone` (`NTZ` alone) | the microsecond form of `m`; `n` kept | as the microsecond form |
| `timestamp_nanos(count)` | `floorDiv(count, 1000)` and `floorMod(count, 1000)` | a `DECIMAL` count past a long of microseconds |
| `unix_nanos` | one `DECIMAL(21, 0)`: `m * 1000 + n` | 10^18 microseconds or more from the epoch |

Spark rejects over the two types `months_between`, `unix_date`, the difference of two timestamps and
`timestampdiff`, and `convert_timezone` of a `TIMESTAMP_LTZ(p)`.

**A floor of a floor.** `unix_seconds` and `unix_millis` divide `m` and not the value, as Spark does.
The value's own floor is the same, since the unit is a whole number of microseconds.

**`unix_nanos` is a `DECIMAL`.** A `BIGINT` of nanoseconds ends in the year 2262, so Spark returns
`DECIMAL(21, 0)` and raises `NUMERIC_VALUE_OUT_OF_RANGE` past 21 digits, 31,688 years from the
epoch, in every mode. The guard is on `m`, `|m| <= 10^18 - 1`. It also sends the batch to the row
engine for `m = -10^18`, where Spark raises for `n = 0` alone and answers the other 999 values.

**The carry.** With `q = 1000 a + r`, `0 <= r < 1000`, and `s = n + r`, the mask
`c = (999 - s) >> 63` is -1 where `s` passes 999. The words are `m + a - c` and `s + (c & -1000)`.
Checked in Python against exact integer arithmetic: every `n`, 577 values of `q` with both ends of a
long, each precision.

**The floors of `n`.** To 7 digits `((n * 41) >> 12) * 100`, to 8 digits `((n * 205) >> 11) * 10`.
Both are exact for every `n` from 0 to 999, by exhaustion.

## 3. The design

### 3.1 The mechanism

No new IR node and no new option. A form over a nanosecond timestamp is compiled as the same Spark
expression over the first word, seen as the microsecond type of its kind
(`VarkaNanosCompiler.firstWord`). So it takes the arm, the guards, the time zone nodes, the refusals
and the reasons of the microsecond type. A batch in which a step overflows declines as the twin's
does, and the row engine raises Spark's error.

- **One output word** (part a): the three `unix_` functions are claimed by `VarkaNanosCompiler.arm`.
- **Two output words** (part b): the first root is the twin's; the second is `n`, or 0.
- **The carry** (part c), as in section 2.

**Both words are valid on the same rows** (`VARKA-699.md` 3.2). A kept `n` is valid where `ts` is,
and the sum also needs its interval or its count, `q`. So where `q` can be null, the second word is
`n | (q & 0)`: a bitwise node is null where either side is. The second word of a cut is `m & 0`, `m`
the operand's first word. Neither is built on the answer's first word: a tree with a `SHORT` lane
may be 16 nodes deep and one of ints and longs 32 (`VarkaEmitBudget.chainDepthCap`), and the first
word of `date_trunc('WEEK', ts)` is 15 already. Without the zero a kernel comparing two such values
would read a null row as unequal.

**Taken from the library** (`vecbricks/vechrono`). The carry by a sign mask is `PlusNanos`'s, which
adds a pair to a pair; here the second word counts to 1000 and not to 10^9. The split of a count is
`EpochUnits`'s, already in Varka as `floorDivUnit`. `TruncatedTo` cuts a second and a nanosecond;
not taken, since here the cut is the microsecond type's own.

### 3.2 What is deliberately unchanged

- The comparisons, `hash`, `extract(SECOND)`: row 699's parts d, f and g.
- What the twin declines stays declined with its reason: a zone or a `date_trunc` unit that is a
  column, and at two long lanes the forms that ran slower than the row path.
- `timestamp_nanos` of a `DECIMAL`: it needs a floor division of the decimal's two words. It
  declines by that reason.
- `unix_nanos(ts) IS NULL`, and `unix_nanos` under `coalesce` or `greatest`: a wide decimal whose
  overflow raises has no null test in a kernel, as a checked product has none.

### 3.3 Registered op counts

None new.

## 4. Files, and the parts

| part | branch | work | after |
| :--- | :--- | :--- | :--- |
| a | `varka-675a-epoch-counts` | `unix_seconds`, `unix_millis`, `unix_micros` | row 699's a2; row 673's part a for its tests |
| b | `varka-675b-kept-word` | the interval sums, `timestampadd` from a microsecond up, `date_trunc`, the zone functions | row 674's part b, which writes any form's two words |
| c | `varka-675c-nanosecond-counts` | `timestampadd` of nanoseconds, `timestamp_nanos` of an integral count | b |
| d | with 699c | the coverage rows and the census cells | 699c |
| e | `varka-675d-unix-nanos` | `unix_nanos` and its rows; then its census line, with the regeneration | c; 699c |

## 5. Tests, and what each is for

- `VarkaNanosTwinSuite`: part a's kernels equal the microsecond type's, in both ANSI modes and at
  each precision, and each family's switch covers them.
- `VarkaNanosFunctionsSuite`: each form as a query on the two sessions, on both sides of the epoch.
- Part b: a null interval beside a value and a value beside a null; both sides of each change of
  offset; an overflow, which must raise Spark's error from the row engine.
- Part c: every second word against every remainder, in Java.

## 6. Measurement

Part a adds no benchmark: its kernels are row 667's over another buffer. It turns one line of
`VarkaTimestampNanosBaselineBenchmark`, `unix_micros`, part c its `timestamp_nanos` and part e
its `unix_nanos`. Parts b and c turn the `Fusion.NONE` lines of
`VarkaTimestampNanosFunctionsBaselineBenchmark`. The runner's before and after is owed for each.

## 7. Risks

- A second word valid on a row where the first is null is invisible until a comparison reads it. Each
  form of part b has a test of the two words' validity.

## 8. Sequencing

a; b after row 674's part b; c; d with 699c; e. The row is done when the census lines of d and e are in.

## 9. Outcome

*Part a, 31 December 2026.* Built as designed. No Java ran.

*Part b, 31 December 2026.* Built as designed. `date_trunc`, `from_utc_timestamp` and
`to_utc_timestamp` have no form over a microsecond `TIMESTAMP_NTZ`: over a `TIMESTAMP_NTZ(p)` the
twin is the `TIMESTAMP` form over the local time read in UTC. No Java ran.

*Part c, 31 December 2026.* `timestampadd(NANOSECOND)` and `timestamp_nanos` of an integral count are
built. A column's count is guarded to 2^51 nanoseconds, 26 days, so that one division under 2^52
gives the quotient and the remainder; a batch past it goes to the row engine. The split of any long
takes five nodes more, and a tree with a `SHORT` lane may be 16 deep. Not built: `unix_nanos`, which
needs row 699's decimal pair (part g), and `timestamp_nanos` of a `DECIMAL`. At two long
lanes a guarded count and `timestamp_nanos` decline as `timestamp_millis` and `unix_millis` do, by
analogy and not by a run of their own. A sum over another such sum declines, since each word reads
both words below it and a chain would double. `nanos_count.smt2` proves the split and the carry. No Java ran.

*Part d, 1 January 2027.* The rows are on `varka-699c-nanos-coverage`, and the census claims go in
with the regeneration of `coverage.json`. `timestamp_nanos` of a `DECIMAL` declines: Spark floors the
fraction and takes counts a thousand times past a `BIGINT`'s, so its kernel is a floor division of
the decimal's two words. No Java ran.

*Part e, 1 January 2027.* `unix_nanos` is built as an arm of the decimal pair's compiler and adds no
node: the product of `m` and 1000 over two words, as a wide cast rescales, then `n` and its carry.
`nanos_count.smt2` proves the two words and the guard. `VarkaEmitterUnixNanosSuite` holds both words
to Spark on both sides of each multiple of 2^64 in the range, and plants a high word without the
carry. At two long lanes the entry declines, as every guarded decimal pair does, by analogy and not
by a run of its own. Row 661's two answers for it are still to be asked of Spark. No Java ran.

**The functions at 128 bits, read 1 January 2027.** Batch 6's head `4e2032e1326`, run 53084791833, an
EPYC 7763: `VarkaTimestampNanosFunctionsBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`.
The time before is the same name without `-kernels`, run 53058103629 on master `aeee48a3086`.
`results/VARKA-668-sections.txt` has every section. No section that a
kernel serves reads slower than the row path, on one run.

`convert_timezone` runs at 151.2x, since Spark takes 1972.8 ns a row, and `to_utc_timestamp`
and `from_utc_timestamp` at 10.9x to 13.8x. `timestampadd(NANOSECOND)`, `date_trunc('DAY', nt)` and
the twin `ntz + INTERVAL '1' MONTH`, which is the nearest to a loss, wait for a second run where they
are under 1.3 times. Eighteen sections are the row path's by name at this
width, every sum with a day, a month or an interval column in a zone with changes among them.

**At 256 bits all 44 sections meet the bar,** on head `e2cdbb6d2a0`, run 53084763909, one run
(`VarkaTimestampNanosFunctionsBaselineBenchmark-jdk25-runner-epyc7763-kernels-results.txt`): a
`TIMESTAMP_LTZ(9)` runs at 6.7x to 26.3x the row path and a `TIMESTAMP_NTZ(9)` at 5.8x to 191.0x.

**The class that reads no zone, at 128 bits, the same day.** Batch 6's head `e2cdbb6d2a0`, run
53084791833: `VarkaTimestampNanosBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`.
`unix_micros(ts)` runs at 6.2x and 7.7x. `least` and the `CASE` of two values gain little, and with one row in ten null nothing that one run can tell: all but the `CASE` of two `TIMESTAMP_NTZ(9)`
without nulls wait for a second run. `unix_nanos`,
`timestamp_nanos` and the filters are the row path's at this width. At 256 bits all 26 sections meet
the bar, on head `83c6127cf85`, run 53084763909, one run
(`VarkaTimestampNanosBaselineBenchmark-jdk25-runner-epyc7763-kernels-results.txt`).
