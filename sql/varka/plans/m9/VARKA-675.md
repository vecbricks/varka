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
| `unix_nanos` | one `DECIMAL(21, 0)`: `m * 1000 + n` | past 21 digits |

Spark rejects over the two types `months_between`, `unix_date`, the difference of two timestamps and
`timestampdiff`, and `convert_timezone` of a `TIMESTAMP_LTZ(p)`.

**A floor of a floor.** `unix_seconds` and `unix_millis` divide `m` and not the value, as Spark does.
The value's own floor is the same, since the unit is a whole number of microseconds.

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
- `timestamp_nanos` of a `DECIMAL` wider than a long: it needs a 128-bit floor division. It
  declines by name.

### 3.3 Registered op counts

None new.

## 4. Files, and the parts

| part | branch | work | after |
| :--- | :--- | :--- | :--- |
| a | `varka-675a-epoch-counts` | `unix_seconds`, `unix_millis`, `unix_micros` | row 699's a2; row 673's part a for its tests |
| b | `varka-675b-kept-word` | the interval sums, `timestampadd` from a microsecond up, `date_trunc`, the zone functions | row 674's part b, which writes any form's two words |
| c | `varka-675c-nanosecond-counts` | `timestampadd` of nanoseconds, `timestamp_nanos` of an integral count, `unix_nanos` | b; the decimal pair of row 699's part g |
| d | with 699c | the coverage rows and the census cells | 699c |

## 5. Tests, and what each is for

- `VarkaNanosTwinSuite`: part a's kernels equal the microsecond type's, in both ANSI modes and at
  each precision, and each family's switch covers them.
- `VarkaNanosFunctionsSuite`: each form as a query on the two sessions, on both sides of the epoch.
- Part b: a null interval beside a value and a value beside a null; both sides of each change of
  offset; an overflow, which must raise Spark's error from the row engine.
- Part c: every second word against every remainder, in Java.

## 6. Measurement

Part a adds no benchmark: its kernels are row 667's over another buffer. It turns one line of
`VarkaTimestampNanosBaselineBenchmark`, `unix_micros`, and part c turns that class's `unix_nanos` and
`timestamp_nanos`. Parts b and c turn the `Fusion.NONE` lines of
`VarkaTimestampNanosFunctionsBaselineBenchmark`. The runner's before and after is owed for each.

## 7. Risks

- A second word valid on a row where the first is null is invisible until a comparison reads it. Each
  form of part b has a test of the two words' validity.

## 8. Sequencing

a; b after row 674's part b; c; d with 699c. The row is done when d is.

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
the decimal's two words. `unix_nanos` is still to build. No Java ran.
