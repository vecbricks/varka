# VARKA-674: the casts of the nanosecond timestamps

## 1. Where this came from

Row 674 of `PLAN.md`, by the owner's decision 3: the twenty cast pairs of `casts.tsv` with a
`TIMESTAMP_NTZ(p)` or `TIMESTAMP_LTZ(p)`, `p` from 7 to 9, on either side.

Its line said that rows 662 and 699 come first. *31 December 2026, the lead's decision:* parts a and
b of row 699 are enough: they read and write Spark's own two words, and no part here depends on the
form that row 662 chooses. `VARKA-699.md` section 8 lists what each pair needs.

A value is two words: `m`, the microseconds since the epoch, floored, and `n`, the nanoseconds within
that microsecond, 0 to 999.

## 2. The admission check, done

Read from Spark's `Cast.scala` and `DateTimeUtils.scala`. No JVM ran. No pair's answer depends on
the evaluation mode.

| pairs | Spark's answer | owner |
| :--- | :--- | :--- |
| to `DATE` and to the microsecond type of the kind (4) | from `m` alone | 699a2, fused |
| to the microsecond type of the other kind (2) | `m` moved by the session zone, `n` dropped | part a |
| to `TIME(q)` (2) | the local nanosecond of the day, `1000 * (m mod day) + n`, floored to `q` digits | part a |
| from a microsecond timestamp or `DATE` (6) | the microsecond cast, and `n` is 0 | part b |
| between two nanosecond types (4) | `m` as it is or moved by the session zone; `n` floored to the target's digits | part b |
| from `TIME` (2) | the query's date at that time; `n` is the time's last three digits, floored | part b |

**A `TIME` of up to 6 digits reads `m` alone.** Its step is a whole number of microseconds, so
`floor((1000 a + n) / f) f = floor(1000 a / f) f` for each `n` under 1000. Checked in Python for
each `q` from 0 to 6 over 600,000 microseconds of the day.

**The floors of `n`.** To 7 digits `((n * 41) >> 12) * 100`; to 8 digits `((n * 205) >> 11) * 10`.
Both are exact for every `n` from 0 to 999, by exhaustion. A query over all thousand holds the
compiled form to Spark.

**`TIMESTAMP_LTZ` to a local time.** The microsecond casts of `TIMESTAMP` to `TIMESTAMP_NTZ` and to
`TIME` are row 669's and not built. The conversion they need is: `VarkaZoneCompiler.toLocal`, which
`hour(ts)` reads. Part a calls it, and row 669's two pairs then need no more than an arm each.

## 3. The design

### 3.1 The mechanism

No new IR node and no new option.

- **a.** `TIMESTAMP_NTZ(p)` to `TIMESTAMP` compiles as the microsecond cast over the first word. The
  other three take `m` on a local clock, `toLocal` for an instant; `VarkaTimeCompiler.timeOfLocal`,
  split out of the cast of a `TIMESTAMP_NTZ`, makes the `TIME`. Past 6 digits the floored `n` is
  added.
- **b.** `VarkaExpressionCompiler.compileRoots` gives any form of the two types its two roots, where
  today it does so for `coalesce` alone. The first root is the microsecond cast; the second is the
  floored `n`, or `m & 0` where the source has none, so that both are valid on the same rows.
- **The casts from `TIME`.** `ComputeCurrentTime` rewrites a cast from `TIME` to `makeTimestampNTZNanos` or
  `makeTimestampLTZNanos` of the query's date. The first root is that of the microsecond functions;
  the second is `time - time / 1000 * 1000`, whose quotient the first root computes already.

**Taken from the library.** Nothing: `vecbricks/vechrono` has no change of precision and no value
whose second word counts to 1000. `ClockFields` holds the time of day over seconds and nanoseconds.

### 3.2 What is deliberately unchanged

- The casts of a `TIMESTAMP` to `TIMESTAMP_NTZ` and `TIME`: row 669.
- The casts with a `STRING` side: out by the owner's decision of 14 October 2026.
- **At two long lanes** a cast to a `TIME` of under 6 digits declines, as the `TIMESTAMP_NTZ` one
  does by measurement (VARKA-709). For a `TIMESTAMP_LTZ(p)` it is the same division, not measured.

### 3.3 Registered op counts

None new.

## 4. Files, and the parts

| part | branch | work | after |
| :--- | :--- | :--- | :--- |
| a | `varka-674a-time-and-kind` | `VarkaNanosCompiler`, `VarkaTimeCompiler`; `casts_fused.tsv` | row 699's b, for the second word; row 675's part a, whose helper it uses |
| b | `varka-674b-made-values` | `VarkaNanosCompiler`, `VarkaExpressionCompiler`; the benchmark's lines; the casts from `TIME` | a |
| c | with 699c | the coverage rows and the census cells | 699c |

## 5. Tests, and what each is for

- `VarkaNanosTwinSuite`: the casts of a local time equal the microsecond type's kernels; the second
  word is read past 6 digits alone.
- `VarkaNanosCastsSuite`: each pair against the row engine in three zones and both ANSI modes, with
  local times in the hour a zone skips and in the hour it repeats; each second word from 0 to 999.
- `VarkaNanosCompilerSuite`: a made value's two roots, their validity, and the floors.
- Spark's own cast suites run each literal cast through Varka. They cast day 2147483647 under
  `try_cast`; its batch declines, as the microsecond twin's does, and `expression_declines.tsv`
  lists it.
- `VarkaCastMatrixSuite` holds `casts_fused.tsv` to the compiler, pair by pair.

## 6. Measurement

Part a adds none: the benchmark of the casts has no section of its pairs. Part b turns eight
`Fusion.NONE` lines of `VarkaTimestampNanosCastsBaselineBenchmark`; the runner's before and after is
owed then.

## 7. Risks

- The value's second word is trusted to be on its type's step: a cast to more digits keeps it. Spark
  floors when it makes a value, so only a struct written by other code could break this.

## 8. Sequencing

a, b; c with 699c. The row is done when c is.

## 9. Outcome

*Part a, 31 December 2026.* Built as designed. No Java ran.

*Part b, 31 December 2026.* Built, with the casts from `TIME`, which were to be a part of their own:
the two calls take the microsecond functions' lowering as it is. No Java ran.

*Part c, 1 January 2027.* The rows are on `varka-699c-nanos-coverage`, and the cast claims go in with
the regeneration of `coverage.json`. The conformance contract now compares both words of a made
value with Spark's: it read one output for each expression, and these casts give two. No Java ran.

*G7's reading at 256 bits, 1 January 2027.* Batch 6's head `e2cdbb6d2a0`, run 53084763909, an EPYC 7763:
`VarkaTimestampNanosCastsBaselineBenchmark-jdk25-runner-epyc7763-kernels-results.txt`, one run; the
same name without `-kernels` is the time before, and `results/VARKA-668-sections.txt` has every
section. All 36 sections meet the bar. The casts that read the zone run at 9.6x to 18.3x the row path over a
year in no order. The casts between two precisions of a `TIMESTAMP_LTZ` keep the instant and read no
zone, so 2x is asked of them: they run at 4.2x to 7.0x, the lowest
`CAST(tsm AS TIMESTAMP_LTZ(9))`.

*At 128 bits, the same day.* Head `e2cdbb6d2a0`, run 53084791833, one run:
`VarkaTimestampNanosCastsBaselineBenchmark-jdk25-runner-epyc7763-kernels-128bit-results.txt`. The
cast to the microsecond type of either kind runs at 5.8x to 7.7x the row path, and to the other kind
at 11.2x to 14.7x. One section is slower: `CAST(d AS TIMESTAMP_NTZ(9))` with one row in ten null,
57.7 ns a row against 51.8; without nulls it takes 37.3 against 48.4. It waits for a second run, and
is with the never-slower gate's leftovers.
