# VARKA-665: the `try_` forms of interval arithmetic

*Planned and built on 26 December 2026. The row was filed on 25 November over `TryEval`
(`m10/SCOPE.md` item 125). Spark changed underneath it, so section 2 replaces that item's rule.*

## 1. Where this came from

Item 125 said that a `try_` form which Spark does not rewrite into a NULL-returning node becomes
`TryEval(child)`, which turns any exception in its subtree into NULL. A kernel could then answer
it by switching every guard of the subtree to `NULL` mode, where every guard is exact. Its
done-when: each `try_` entry over an interval fuses with a coverage row, and a subtree with an
inexact guard is shown to decline.

## 2. The admission check, done

**No function builds `TryEval`.** SPARK-62950 (`5d8f52aa938`, in Varka since the sync of
24 December, row 808) removed it from the functions. The class is still declared, and no main
source constructs it. A grep of the main sources for the word finds the class, the optimizer and
the analyzer matching on it, and nothing else. There is no SQL function `try_eval`. So item 125's
rule has no subtree to apply to, and applying it to today's nodes would be wrong: each operator now
catches its own error alone, and an argument's error still raises.

| function | what reaches the plan | NULL on | state before this task |
| :--- | :--- | :--- | :--- |
| `try_add`, `try_subtract`, `try_multiply` over integrals and decimals | `Add`, `Subtract`, `Multiply` in `EvalMode.TRY` | overflow | fused (rows 330, 104, 349 and 360 to 363) |
| `try_divide` over numbers, `try_mod` | `Divide`, `Remainder` in `TRY` | zero divisor | fused where `census_curated.txt` says so |
| `try_abs`, `try_negative` | `AbsOrNull`, `NegateOrNull` | the type's minimum | fused (row 779) |
| `try_add`, `try_subtract` of two intervals of one kind | `Add`, `Subtract` in `TRY` | overflow | declined by `nullsOnError` |
| `try_multiply`, `try_divide` of a year-month or day-time interval | `MultiplyYMInterval`, `MultiplyDTInterval`, `DivideYMInterval`, `DivideDTInterval` with `nullOnError` | overflow, zero divisor, NaN or infinity | declined by `nullsOnError` |
| the `try_` forms of date and timestamp arithmetic | `DateAdd`, `DateSub`, `DateAddYMInterval`, `TimestampAddInterval`, `TimestampAddYMInterval`, `SubtractDates`, `SubtractTimestamps` with `nullOnError`, and `TimeAddInterval`'s null-returning call | overflow | declined; stays so (3.2) |

In every row of the table, only the operator's own error is NULL, in ANSI and outside it. An
error raised while evaluating an argument fails the query.

**Which checks are exact.** A check is exact when a lane fails it exactly where Spark raises. A
wider one is a safe decline in the plain form, because the row engine answers the batch, and a
wrong answer in the `try_` form, because the lane becomes NULL.

| site | Spark raises | the kernel's check | exact? | in the `try_` form |
| :--- | :--- | :--- | :--- | :--- |
| `ym +- ym`, `dt +- dt` | `addExact`, `subtractExact` | `IntArith`'s overflow test | yes, the test is the definition | `NULL` |
| `dt * k`, integral `k` | `multiplyExact` | `GuardedRange` of `dayTimeProductBounds(k)` | yes, `dt_arith.smt2` | `NULL` |
| `dt * c`, `c` a decimal equal to an integer | `longValueExact` of the exact product | the same bounds | yes, the same domain | `NULL` |
| `dt * c`, `dt / c` with the fraction `n/d`, `d > 1` and `abs(n) > 1` | the quotient `HALF_UP(x n / d)` leaves the long | the guard on `x * abs(n)` | **no**: `x * 3` leaves the long past `MAX / 3`, the product by 1.5 only past `2 MAX / 3` | declines |
| `dt * c`, `dt / c` with `d = 1` handled above, or `abs(n) = 1` | cannot | none | yes | the plain kernel |
| `ym * x`, `ym / x`, `dt * x`, `dt / x`, floating `x` | Guava's `roundToInt`, `roundToLong` | `GuardedRange.floating` on the double | yes, `fp_half_up.smt2` proves the set equal to Guava's on both lanes | `NULL` |
| the zero divisor of the two quotients | `INTERVAL_DIVIDED_BY_ZERO` | the `DIV`'s zero test | yes, both zeros | `NULL` |
| `ym * k`, int `k` | `multiplyExact` | none exists: an int-lane checked multiply declines | n/a | unchanged |
| `ym / k`, `dt / k` by an integral literal | only for `k` of 0 and -1 | those two literals decline at compile time | yes | the plain kernel; 0 and -1 stay declined |

The emitter's own window declines, such as the bounded `L2D` under
`wideConversionForm=MAGIC`, stay declines in both forms: the row engine answers the batch.

## 3. The design

### 3.1 The mode is declared at the site

`VarkaIntervalCompiler.ownError(e)` is `NULL` for an `Add` or `Subtract` in `TRY` and for a node
with `nullOnError`, else `FAIL`. Each arm passes it to the IR **it builds for its own operation**
and to nothing else. Operands compile as they did, so an argument's check stays `FAIL`: a batch
with an argument's error declines and the row engine raises it.

Exactness is stated where the check is built, not inferred from the finished tree. A walk could
not tell an operator's own `FAIL` node from an operand's, which is legitimate. The one inexact
site, `dayTimeByRatio` with a numerator past one over a denominator, tests the mode and declines
with a reason that names the fraction.

`VarkaNodeCompiler.nullsOnError` narrows to the datetime nodes. No IR node, emitter method or
option is added.

### 3.2 What is deliberately unchanged

- The datetime `try_` forms stay declined, as `VARKA-809.md` 3.1 left them.
- `IS NULL` and `coalesce` over a computed value stay declined, as for any lane: a validity
  test reads a column's validity word. So `coalesce(try_add(dt, dt2), dt2)` is evaluated per
  row, and a projection in which such entries outnumber and outweigh the fused ones gets no
  Varka node (`VarkaPartialDecline`).
- `TryEval` stays unclaimed. No function builds it.
- A divisor that could take a quotient past the long (-1, or a decimal under one) declines in
  both forms. In the plain form the reason is the lost SQL context (VARKA-414); in the `try_`
  form there is no raise, so a later task may admit it.
- Keeping the inexact guard in `FAIL` mode under `try_` would be a valid wider form, a batch
  decline and not a NULL. It is not taken: the row asks for a decline.
- A two-lane x86 host declines the day-time forms with a long-lane check, `NULL` or `FAIL`
  (VARKA-612, VARKA-798), by the existing rules.

## 4. Files

| file | what |
| :--- | :--- |
| `VarkaIntervalCompiler.java` | `ownError`, the mode in the sum, product and quotient arms and in `scaledHalfUp`, the inexact decline |
| `VarkaNodeCompiler.java` | `nullsOnError` over the datetime nodes alone |
| the suites of section 5 | |
| `VarkaCoverageSuite.scala`, `sql/varka/matrix/skips.tsv`, `docs/sql-varka.md` | eight coverage rows, skip lines for `checkIntOverflow=false`, the sentence on `try_` forms |

## 5. Tests, and what each is for

- `VarkaExpressionCompilerSuite`: the modes of the built nodes, the forms that keep the plain
  kernel, and the decline reasons of the inexact fractions and the zero divisors.
- `VarkaDayTimeArithmeticSuite`: `try_multiply` at each end of the guard and one past, against
  the row engine with no batch declined, so a narrower or wider guard differs on a cell; the
  inexact forms over values past `MAX / 3` that Spark answers; an argument's overflow still
  raising; the sum and difference now in the kernel.
- `VarkaDifferentialHarnessSuite`: `try_add` and `try_subtract` of year-month intervals move
  from not fused to served, in a case of their own, which `checkIntOverflow=false` skips.
- `VarkaFloatingLaneSuite`: `try_multiply` and `try_divide` of a day-time interval by a double
  at emit level 2, over the long's ends, zero, NaN and quotients past the long.
- Coverage rows: `try_add(ym, ym)`, `try_subtract(ym, ymm)`, `try_multiply(ym, x)`,
  `try_divide(ym, x)`, `try_add(dt, dt2)`, `try_subtract(dt, dt2)`, `try_multiply(dt, 3)`,
  `try_divide(dt, 24)`.

The planted fault for the inexact guard is dropping the mode test in `dayTimeByRatio`: the
compiler test then sees a kernel where it expects the reason, and the session test reads NULL
where Spark answers. It was not run: this laptop runs no suite.

## 6. The measurement

None in this task. Each kernel is the plain form's with the validity word of its `NULL` check,
which the numeric `try_` forms already carry. No rate is claimed.

## 7. Risks

1. The emitter may treat a `NULL` guard or `DIV` differently under the floating lowering's
   compares and choice than the decimal casts that use them today. The coverage rows
   `try_multiply(ym, x)` and `try_divide(ym, x)` run it against the row engine.
2. The `checkIntOverflow=false` skip lines follow the plain siblings' and were not run. The
   first matrix run says whether another `try_` test needs a line, or one of these none.

## 8. Sequencing

One commit: the compiler, its tests, the coverage rows, this plan.

## 9. Outcome

Built on `varka-665-try-subtree`, as it stood before part 665b below. **The done-when was not met.** `try_multiply(dt, x)` and `try_divide(dt, x)` with a floating `x`
fuse and have a session test, but no coverage row. The plain rows' window cannot be copied: their
domain is Spark's own `try_` expression, which `VarkaMatrixRuns` rewrites to add the window of the
bounded conversions, the default form except at two long lanes. A `try_` row has no domain of
Spark's, so it needs a window-only domain over the count and the result, and a rewrite for it.
The generated files are owed to CI:
`sql/varka/coverage.json`, `docs/sql-varka.md`'s generated tables, `sql/varka/emitted_bytes.json`,
`sql/varka/width_audit.json`, the two-lane census and `census.tsv`.

`census_curated.txt` is owed with them: its `try_add` and `try_subtract` lines must add `ym` and
`dt` to the fused types, and `dev/varka_census.py` then expects the need `done`, since every type
of the entry is fused. They also still say the interval forms are `TryEval`. The edit cannot be
committed before `coverage.json` holds the new rows: `--check` refuses it. The `try_eval` entry,
with `m9/VARKA-661.md`'s query `try_add(c, INTERVAL '1' DAY)`, describes the Spark before
SPARK-62950 too.

*29 December 2026.* Merged as #2402: the generated files are in, and the `try_add` and
`try_subtract` lines of `census_curated.txt` name `ym` and `dt`. The two coverage rows with a
floating `x` are still owed.

**Part 665b** (written on 29 December 2026 and brought onto master by hand on 31 December, on
`varka-665b-try-dt-floats-r`): the rows `try_multiply(dt, x)` and `try_divide(dt, x)`. Both forms
fused already. Their domain is the window alone, over the count
and over a result that is not NULL; `VarkaMatrixRuns` lists the two rows as window-only, so a run
whose conversions take every value drops it, and no rewrite of the domain's text is needed.
`VarkaAnsiForm` declines both rows on the right of a false AND, where the count's window is not
qualified by the left side.

The clause "a subtree with an inexact guard declines" was held before this part: the compiler suite
asserts the decline reason of `dt * 1.5` and `dt / 1.5` in the `try_` form, and
`VarkaDayTimeArithmeticSuite` holds both unfused through a session. No test was added for it.

The generated files are owed. A regeneration on 29 December, on the width audit's host, stopped in
`VarkaWidthAuditSuite`: the emitter declines both rows at the unknown emit level, as it declines
`dt * x`, since the count of microseconds is converted to a double, and the suite admits such a
decline only where its list of the known shapes or the committed census names it. The four plain
forms passed by the census alone. The list now names all six, so every shape recorded as declining
for that reason is in it. The done-when is met when CI has run `VarkaCoverageSuite` and
`VarkaCoverageHarnessSuite` over the two rows.

One half of the two rows' domain is not exercised, as far as reading the edges fixture shows: every
row of it outside the domain is outside by its count, and none has a count inside the window with a
result past it. So a wrong bound on the result would pass the harness. The plain `dt * x` and
`dt / x` domains carry the same clause over the same fixture.
