# VARKA-667: the conversions with the epoch and the hashes of a TIMESTAMP

## 1. Where this came from

Row 667 of `PLAN.md`, by the owner's decision 3 and goal G1: the expressions over a `TIMESTAMP`
that read no time zone. Nothing of the row fused before it: `coverage.json` held none of the
eight entries, `census_curated.txt` listed no fused type for the six conversions and no `ltz` for
the two hashes, and the compiler declined each by the row's name.

`known_not_null` is out of the census's denominator by the owner's decision of 13 December 2026:
only the optimizer builds it. `try_eval` is still in it, as an `[implicit]` line, though nothing
in Spark's main code builds a `TryEval`. Section 7 asks the owner about it.

## 2. The admission check, done

**What Spark computes,** from `datetimeExpressions.scala`. None of it reads the ANSI mode.

| entry | Spark's answer | where it raises or is null |
| :--- | :--- | :--- |
| `timestamp_seconds(integral)` | `multiplyExact(count, 10^6)` | raises past a long |
| `timestamp_millis(integral)` | `multiplyExact(count, 10^3)` | raises past a long |
| `timestamp_micros(integral)` | the count | never |
| `timestamp_seconds(DOUBLE or FLOAT)` | `(long) (count * 10^6)`, a `FLOAT` widened first: truncates and saturates | null for NaN and the infinities; never raises |
| `timestamp_seconds(DECIMAL)` | `longValueExact` of the product | raises past a long, and on a fraction of a microsecond |
| `unix_seconds`, `unix_millis` | `floorDiv(micros, 10^6)`, `floorDiv(micros, 10^3)` | never |
| `unix_micros` | the microseconds | never |
| `hash`, `xxhash64` | the microseconds through `hashLong` | never |

The three `unix_` functions take a `TIMESTAMP_NTZ` too, with no cast, and the census gives them both
types, so one arm serves both: goal G3 counts the three `TIMESTAMP_NTZ` pairs on this row. Coercion
does not widen an `INT` count to `BIGINT`, so the narrower counts reach the compiler as they are.

**The floor division.** `floorDivLong` refuses 10^3 and 10^6: the odd parts 125 and 15,625 leave a
shifted dividend of 60 and 57 bits, and `ConstDivide` is exact below 2^52. A Python model of the
split of 3.1 equals floor division at 600,806 longs, for both units, both ends of the long and the
neighbours of every power of two among them, and asserts each dividend under its bound. Z3 and cvc5
hold it for a thousand, over every long, in `long_divide.smt2`.

## 3. The design

### 3.1 The mechanism

No new IR node and no new option.

- **The count to an instant.** `IntArith(MUL, WRAP, GuardedRange(n, -b, b), unit)`, `b =
  Long.MAX_VALUE / unit`: 9,223,372,036,854 seconds or 9,223,372,036,854,775 milliseconds. Neither
  end of the long is a multiple of the unit, so the exact products are those of a symmetric range. It
  is the guard of `CAST(l AS INTERVAL SECOND)`. A narrower count is widened, cannot leave a long
  and has no guard.
- **The floating count.** A guard on the operand that nulls NaN and the infinities, the product in
  the double lane, and `ConvertLane` to a long, which is Java's cast. Under the bounded conversion,
  the default at emit level 2, a batch past 2^51 microseconds (the year 2041) is declined.
- **The instant to a count.** `floorDivUnit`. With `unit = 2^k * m`, `h = x >> (k + 32)`, `l` the
  low 32 bits of `x >> k`, `2^32 = A * m + B` and `K = 2^(31 - k)`:
  `h * A + (h * B + l + K * m) / m - K`. One division, of a value under 2^40. Eight nodes deep.
- **The two micros forms** are their operand.
- **The hashes.** `VarkaHashCompiler.word` takes a `TIMESTAMP` as it takes a `TIMESTAMP_NTZ`.

**The library.** The split is `EpochUnits` of `vecbricks/vechrono`. Different: it is written once a
unit there, over species of its own; here it is a tree whose division the emitter lowers by the
session's level. The library's lane of seconds has no `multiplyExact` form to take.

### 3.2 What declines, and why

| form | the reason |
| :--- | :--- |
| `timestamp_seconds` of a `DECIMAL` | Spark raises on a lost fraction, a check no lowering has; the exact product of 18 digits also passes a long |
| `timestamp_seconds` or `timestamp_millis` of a `BIGINT`, and `timestamp_seconds` of a `DOUBLE` or `FLOAT`, at two long lanes | the guard is a mask of a 64-bit lane, which C2 does not lower there |
| `unix_seconds` and `unix_millis` at two long lanes without AVX512DQ | the division's conversions are no instructions there |
| `timestamp_seconds` of a `DOUBLE` or `FLOAT` at an unknown emit level | the kernel plan's refusal of every double to long conversion |
| the `unix_` functions of a nanosecond timestamp | no kernel reads the type; rows 660 to 662 and 675 |

The refusals at two lanes follow the measured ones of the same shapes (VARKA-104, VARKA-790,
VARKA-796) and are not measured for these. The 128-bit run of section 6 lists the row path's
own time beside them.

### 3.3 What row 669 shares

Row 669's branches are not merged and are not this branch's base.

- `unix_seconds(ts)` is `CAST(ts AS BIGINT)`. `VarkaNodeCompiler.secondsOfMicros` of 669a is
  `floorDivUnit` at a million, node for node. Whichever merges second drops one of the two. The
  proof here is of the thousand only; the million's is 669a's section of `long_divide.smt2`, so 669a
  goes first, or its section comes with this one.
- 669b's `CAST(l AS TIMESTAMP)` saturates where `timestamp_seconds(l)` raises: two lowerings.
- 669c's legacy cast of a floating value is the tree of `timestamp_seconds` over it.
- 669a's change to `VarkaTimestampBaselineBase` and `VarkaTimestampBaselineQueries`, which lists a
  section's class by the session's emit settings, is taken here line for line.

## 4. Files

| file | what |
|---|---|
| `VarkaTimeCompiler`, `VarkaNodeCompiler`, `VarkaHashCompiler` | the arms, `floorDivUnit`, the hash's word |
| `VarkaZonedDeclines`, `VarkaKernelPlan`, `VarkaFamily`, `SQLConf` | the reasons and the texts |
| `VarkaProofFiles`, `long_divide.smt2` | the split at a thousand |
| `VarkaTimestampBaselineBenchmark` | the classes, and a section over a `DOUBLE` |

## 5. Tests, and what each is for

| test | the fault it catches |
|---|---|
| `VarkaTimestampEpochSuite.unitsOfAnInstant` | a truncating division before the epoch, a wrong high half or bias, at counts across the whole long, for both timestamp types |
| `countsAtTheGuards` | a guard one count off at either end, or a wrapped product answered |
| `intCounts`, `narrowCounts` | a product taken on the int lane, or a guard on a count that needs none |
| `floatingSeconds` | NaN answered as zero, a rounding cast, a wrap where Spark saturates, and a batch past the bounded window answered |
| `hashes` | a hash of one half of the instant |
| `VarkaExpressionCompilerSuite`, two tests | a kernel at two long lanes that should decline, and the guards' exact bounds |
| `VarkaZonedDeclinesSuite` | a `DECIMAL` count taken by the floating or integral arm |
| `VarkaTimestampSuite`, two tests | a node or a cached vector that loses an output's type; an overflow that a session answers |
| the 22 coverage rows, `ntz` ones for the three `unix_` functions among them | each entry through the harness, its ANSI form, its domain and the option matrix |

The new edge counts showed one recorded domain too wide: `CAST(CAST(l AS DECIMAL(18, 2)) AS
BIGINT)` said 10^16 where its kernel declines from 2^54 / 100. The row's domain is corrected here;
its kernel is unchanged.

## 6. The measurement

`VarkaTimestampBaselineBenchmark` on the EPYC 7763 at both widths. The six conversions and the two
hashes had their sections; `timestamp_seconds` of a `DOUBLE` is new. The row path takes about 37
ns a row for each. Predictions, registered before the run, against G7's bar of twice the row path:

1. At 256 bits every section is at least twice the row path's rate. `unix_seconds` and
   `unix_millis` are the slowest of the integral ones, for the division.
2. At 128 bits the two micros forms and the hashes are at least as fast as the row path. The
   others are the row path's own, since they decline there.

## 7. Open questions

1. *Answered 30 December 2026: (a), done in row 672's part e.* **Should `try_eval` leave the
   denominator?** Nothing builds a `TryEval`, as nothing but the
   optimizer builds `known_not_null`. Options: (a) exclude it with the same reason, the
   recommendation and the default if nobody objects; (b) keep it, a pair no row can fuse. The
   branch changes no census line.

## 8. Sequencing

One part. After the merge of 669a and the regenerate run: the census marks, then the two
benchmark runs.
