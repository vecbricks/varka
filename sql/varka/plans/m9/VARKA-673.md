# VARKA-673: the fields of the nanosecond timestamps

## 1. Where this came from

Row 673 of `PLAN.md`, by the owner's decision 3: the entries of the census that read a field, a date
or a bucket of a `TIMESTAMP_NTZ(p)` or `TIMESTAMP_LTZ(p)`, `p` from 7 to 9.

Its line said that rows 662 and 699 come first. *31 December 2026, the lead's decision:* parts a and
b of row 699 are enough. They let a kernel read and write Spark's own form of the value, and no part
here depends on the form that row 662 chooses: each reads the first word, or returns two words that
row 699's own coalesce already returns. `VARKA-699.md` section 8 lists what each entry needs.

A value is two words: `m`, the microseconds since the epoch, floored, and `n`, the nanoseconds within
that microsecond, 0 to 999.

## 2. The admission check, done

Read from Spark's analyzer and expressions. No JVM ran.

| entries | what reaches the compiler | what it needs |
| :--- | :--- | :--- |
| `hour`, `minute`, `second`, and `extract` and `date_part` of the hour and minute | the microsecond field over `CAST(ts AS` the microsecond type of its kind`)` (`NanosTimestampCast.castToMicros`) | row 699's a2 |
| `year` to `weekofyear`, `last_day`, `next_day`, `trunc`, `add_months`, `datediff`, `date_diff`, `date_add`, `dateadd`, `date_sub` | the date function over `CAST(ts AS DATE)`, in both ANSI modes: `AnsiGetDateFieldOperationsTypeCoercion`, `DateTimeOperationsTypeCoercion`, and the implicit cast to `DATE`, which neither mode refuses a nanosecond timestamp | row 699's a2 |
| `extract(SECOND)`, `date_part('SECOND')` | `SecondWithFractionNanos`, a `DECIMAL(11, 9)` | 699g |
| `time_bucket` | `TimeBucket` over the nanosecond type, whose result is of that type | row 699's b, and part b here |

**So part a needs no new code in the compiler.** Row 699's part a2 fused the two casts these entries
arrive under. What was missing is the proof entry by entry: its tests compile eight forms.

**`time_bucket`.** Spark (`timeBucketDTIntervalNanos`) buckets `m` alone. The result's second word is
the origin's, `on`. Where the bucket starts at `m` itself and `n < on`, the value lies before that
start, and Spark buckets `m - 1` instead. One bucket of `m - (n < on ? 1 : 0)` is the same: where the
start is before `m`, it is not after `m - 1`, so both have one bucket. Checked in Python against
Spark's two calls and against exact floor division in nanoseconds: 6,073,312 cases, with every pair
of second words, widths of 1 to 13 microseconds and wide random ones.

The argument needs starts that increase with the instant. A width of a day or more in a zone whose
offset changes has a counterexample: where the clock goes back across midnight, the microsecond
before the change has the later local date. Part b declines a second word there (3.2).

## 3. The design

### 3.1 The mechanism

- **a.** Tests. The twin of a form is the same SQL over the microsecond type. The two must compile
  to equal trees, literals, bounds and zones, in both ANSI modes and at each precision, the only
  difference being that the kernel reads the struct's first word where the twin reads its column.
- **b.** `time_bucket` compiles as the microsecond `TimeBucket` over the first word and the origin's
  first word, and so keeps the twin's guards, refusals and reasons. The second root is the origin's
  second word, valid on the rows the first is. The default origin's second word is 0, no row is
  below it, and the twin's tree is unchanged. For another origin the operand is
  `m + ((n - on) >> 63)`, a checked sum.

### 3.2 What is deliberately unchanged

- `extract(SECOND)`: 699g, with the decimal pair.
- What the twin declines: a year-month width over a `TIMESTAMP`, and a width past a day that is not
  whole days in a zone whose offset changes.
- A width of a day or more in such a zone, with an origin whose second word is not 0: the operand
  then holds the widened short, for which `VarkaOperandRange` has no rule, so the zone's node
  declines it. That refusal is wanted for the reason in section 2, so a test pins it.

### 3.3 Registered op counts

None new.

## 4. Files, and the parts

| part | branch | work | after |
| :--- | :--- | :--- | :--- |
| a | `varka-673a-fields` | `VarkaNanosTwinSuite`, `VarkaNanosFieldsSuite` and their table `VarkaNanosTable` | row 699's a2 |
| b | `varka-673b-time-bucket` | `VarkaNanosCompiler`: `TimeBucket` | row 699's b; the general output of row 674's part b |
| c | with 699c | the coverage rows and the census cells of parts a and b | 699c |

**Taken from the library.** `ClockFields` and `LocalSteps` of `vecbricks/vechrono` hold the fields
over seconds and a nanosecond of the second. Not taken here: Spark's first word is a microsecond
count, so the kernels of the microsecond types serve, and a second set would add code and no speed.
The library has no bucket function.

## 5. Tests, and what each is for

- `VarkaNanosTwinSuite`: part a's equality of kernels, which is why the answers need no sweep.
- `VarkaNanosFieldsSuite`: each form as a query on the two sessions, alone in its projection, in a
  zone of one offset and across both changes of America/Los_Angeles in 2021, in both ANSI modes.
- Part b: the answers against the row engine with origins below, at and above the rows' second
  word, on a bucket's start and one microsecond either side; the pinned refusal; a null row.

## 6. Measurement

None for part a: the kernels are the twins', and `VarkaTimestampNanosFieldsBaselineBenchmark` lists
the fields as fused already. Part b adds a section of `time_bucket` to the functions' benchmark.

## 7. Risks

- A later change to Spark's coercion could stop putting a cast under a field. The twin suite then
  fails at once, since the nanosecond form would have no arm.

## 8. Sequencing

a, then b on row 674's part b; c with 699c. The row is done when c is.

## 9. Outcome

*Part a, 31 December 2026.* Built. The premise that this row had fields left to fuse was wrong: 699a2
had fused them. No Java ran.

*Part b, 31 December 2026.* Built for an origin on a microsecond, the default one among them. This
corrects sections 2, 3.1, 3.2 and 5: an origin between two microseconds declines at every width and
in every zone, with a reason that a test pins, and the row engine answers it. The operand
`m + ((n - on) >> 63)` is four nodes over a `SHORT` lane, and a tree with that lane may be 16 nodes
deep (`VarkaEmitBudget.chainDepthCap`), where a bucket of minutes from an origin takes 13 already. So
the planned second word of the origin, the refusal by `VarkaOperandRange` and the tests a microsecond
either side of a start were not written. The second root is 0, valid on the rows the operand is. No
Java ran.

*Part c, 1 January 2027.* The rows are on `varka-699c-nanos-coverage`. The census claims every entry
of parts a and b with the regeneration of `coverage.json`, `time_bucket` in part. No Java ran.

*G7's reading at 256 bits, 1 January 2027.* Batch 6's head `4e2032e1326`, run 53084763909, an EPYC 7763:
`VarkaTimestampNanosFieldsBaselineBenchmark-jdk25-runner-epyc7763-kernels-results.txt`, one run; the
same name without `-kernels` is the time before. All 50 sections meet the bar. A
`TIMESTAMP_LTZ(9)` runs at 6.0x to 11.2x the row path under `America/Los_Angeles` and at 4.8x to 5.2x
under UTC and `+01:00`, where 2x is asked; a `TIMESTAMP_NTZ(9)` at 6.8x to 7.5x. The twins run
as they did before.

*At 128 bits, the same day.* Head `83c6127cf85`, run 53084791833, one run:
`VarkaTimestampNanosFieldsBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`. The
long division still had its mask there. The date fields run at 1.4x to 3.5x the row path over a
`TIMESTAMP_LTZ(9)`. Slower than it are `extract(SECOND)` of both types, which now declines
(`VARKA-699.md` 5.14), and `extract(HOUR)` under `+01:00`, 83.8 against 108.4 ns a row and with nulls
81.6 against 120.1. The microsecond twin `hour(ntz)` loses too, 61.8 against 67.8 and with nulls
61.0 against 74.4. Since then `HALF_FIRST` and row 879 have changed the clock fields, so a run with
them is owed.
