# VARKA-672: the tail of the existing temporal types

## 1. Where this came from

Row 672 of `PLAN.md` and goal G3: nine tenths of the (entry, type) pairs over `DATE`,
`TIMESTAMP_NTZ`, `TIME` and the two interval types fused. On the stack this plan is cut from
(`ad53296c228`) the census reads:

| type | pairs | fused | unfused |
| :--- | ---: | ---: | ---: |
| `DATE` | 67 | 52 | 15 |
| `TIMESTAMP_NTZ` | 64 | 49 | 15 |
| `TIME` | 53 | 38 | 15 |
| year-month interval | 55 | 47 | 8 |
| day-time interval | 57 | 51 | 6 |
| all | 296 | 237 | 59 |

Nine tenths of 296 is 267, so 30 pairs are needed. `PLAN.md` 1.2 item 3 still says 251 of 278,
the count of November.

*30 December 2026, the owner's answers to section 10:* `try_eval` left the count, so the target is
262 of 291, 25 pairs from the 237; `SECOND` of a `TIMESTAMP_NTZ` is part e of this row; the eight
null casts of `DATE` stay declined. The tables below are of the day before.

## 2. The admission check, done

Read from the compiler, the census and Spark's sources. No JVM was run, so "fuses" for a form with
no coverage row means that its arms admit it, and the part's first run is the proof.

### 2.1 The 59 pairs

The classes: **E** fuses with nodes that exist; **L** needs a new lowering; **D** needs `DECIMAL`
seconds or another decimal form of milestone 10; **C** cannot fit the chain cap of 16; **S** no
Spark SQL reaches it. None needs a `STRING`.

| pairs | entries | types | class | owner | what it needs |
| ---: | :--- | :--- | :--- | :--- | :--- |
| 4 | `datediff`, `date_diff`, `date_add`, `date_sub` | ntz | E | **672a** | coverage rows, a test, census marks |
| 2 | `dateadd`, `add_months` | ntz | E | **672b** | the same; `add_months(ntz, i)` has its row |
| 1 | `time` | time | E | **672c** | one arm: a quotient and a product |
| 3 | `decimal`, `cast`, `try_cast` | ym | E | **672d** | the path of an `INT` into a decimal, with this cast's own overflow rule (3.1) |
| 4 | `tinyint`, `smallint`, `int`, `bigint` | time | E | 659 | built on `varka-659a-time-to-integral`, to merge |
| 3 | `unix_seconds`, `unix_millis`, `unix_micros` | ntz | E | 667 | in work on `varka-667-epoch`; the census gives it the ntz pairs, its row's text names `TIMESTAMP_LTZ` alone (2.2) |
| 1 | `timestamp` | time | E | 669 | 670c's `makeTimestamp` arm under the session's date |
| 8 | `make_timestamp`, `make_timestamp_ltz` and their `try_` forms | date, time | E | 670 | 670c's arm, and a coverage row an entry (2.2) |
| 3 | `extract`, `date_part`, `datepart` | ntz | D | 351, m10 | `SECOND` alone; see 2.3 |
| 1 | `decimal` | time | D | 350, 364, m10 | nanoseconds rounded into wide decimals |
| 1 | `ym_div_num` | ym | D | 363, m10 | a decimal divisor that is a column |
| 2 | `div` | ym, dt | L | 30, 103 | 103d, after row 30's division by a column |
| 3 | `decimal`, `cast`, `try_cast` | dt | L | 103 | 103c: day-time to a coarser end, and to a decimal, whose `SECOND` end rounds 19 digits |
| 3 | `width_bucket` | time, ym, dt | L | 344c, m10 | the function itself |
| 3 | `try_cast`; `cast`, `try_cast` | date; ntz | L | 674 | the casts to the nanosecond timestamps alone |
| 2 | `cast`, `try_cast` | time | L | 674, and 350, 364, m10 | those, and `TIME` to `DECIMAL` |
| 1 | `cast` | date | L | 674, 672 | those, and the null casts below |
| 5 | `boolean`, `tinyint`, `smallint`, `int`, `bigint` | date | L | 672 | always null, `LEGACY` only (2.4) |
| 3 | `float`, `double`, `decimal` | date | L | 343; 350, 364 | the same null casts |
| 1 | `time_bucket` | ym | C | 664 | a width over one month is 18 or 19 levels deep; it fuses from 256 bits up (`VARKA-671.md`, section 9, part f) |
| 5 | `try_eval` | all five | S | out of the count | nothing builds `TryEval` since SPARK-62950 (`VARKA-665.md`) |

By class: E 26, L 22, D 5, C 1, S 5. Spark rejects no pair outright. It rejects the eight null
casts of `DATE` under ANSI and `TRY`, which leaves them `LEGACY`.

### 2.2 Two rows that must cover more than their text says

**`make_timestamp`, 8 pairs.** `VARKA-670.md` 4 gives its part c no pairs, counting `TIMESTAMP`
alone. The date and time form takes a `DATE` and a `TIME`, and the census counts it for both, as it
does `make_timestamp_ntz`. Spark's `try_` forms of it are replaced by the same
`MakeTimestampFromDateTime` (`TryMakeTimestampFromDateTime`,
`TryMakeTimestampLTZExpressionBuilder`), so the one arm serves all four entries. `VARKA-670.md` 3.2
lists the `try_` forms as declining; that is right for their six-field form only. Part c must add a
coverage row for each entry, and in `dev/varka_census.py` the class each entry is checked against
(`VIA`), as `make_timestamp_ntz` has. Without the `try_` rows it gains 4.

**The epoch functions, 3 pairs.** `unix_seconds`, `unix_millis` and `unix_micros` take a
`TIMESTAMP_NTZ` with no cast (`TimestampToLongBase`), as the same count of microseconds. An arm
that asks for `TIMESTAMP` alone would leave them, so row 667 needs a coverage row of each over
`ntz`.

### 2.3 The fractional second of a `TIMESTAMP_NTZ`

`extract(SECOND FROM ntz)` waits for row 351, which moved to milestone 10 whole. It needs none of
that row's work: `VARKA-668-fractional-second` builds the arm for a `TIMESTAMP`, as the local
microsecond of the day less its whole minutes, and an NTZ value is that count already. Three pairs
for one arm. Section 10, question 1.

### 2.4 The casts of `DATE` that are always null

Eight pairs, and not a cheap gain. A kernel must read a column (`numInputs` of at least 1), and a
null leaf reads none, so a new form is needed. The coverage table compiles under ANSI and `TRY`
only, where these casts are illegal, so the census could not credit them without a `LEGACY` row.
The owner answered the same design on 28 November 2026 for `FLOAT` and `DOUBLE`: declined with a
reason (`VARKA-343.md` A.12, question 2). This plan keeps that answer for all eight.

### 2.5 Can G3 reach 267 in milestone 9?

*After the answers the question is 262 of 291.* Class E's 263 meets it with one pair to spare, and
part e makes that 266. Without 2.2's additions they give 259, so the rest must come from the rows of
the second table.

**Yes, if rows 667 and 670 cover what 2.2 asks, but not by row 672, nor by class E alone.** Class E
ends at 263, and at 256 without 2.2's additions.

| step | rows | pairs | total |
| :--- | :--- | ---: | ---: |
| today | | | 237 |
| parts a to d here | 672 | 10 | 247 |
| the casts of `TIME` | 659, 669 | 5 | 252 |
| the epoch functions | 667 | 3 | 255 |
| `make_timestamp` of a date and a time | 670c | 8 | 263 |

Four more must come from these, and no one of them is enough:

| source | rows | pairs |
| :--- | :--- | ---: |
| `SECOND` of a `TIMESTAMP_NTZ` | 672e, if question 1 is yes | 3 |
| the casts to the nanosecond timestamps | 674, after 662 and 699 | 3 |
| day-time interval to a coarser end and to `DECIMAL` | 103c, its wide targets included | 3 |
| `div` of two intervals | 30b and 103d | 2 |

As the milestone stands, with question 1 at no, it takes two of the last three: 674 and `div` give
268, one pair to spare. Each waits for a large row. Taking `try_eval` out of the count (question 2)
makes it 262 of 291, which the 263 meets with none of the four. The three pairs of `width_bucket`,
`TIME` to `DECIMAL`, `ym_div_num` and with them `cast` and `try_cast` of `TIME` are milestone 10's.

## 3. The design

### 3.1 The mechanism

- **a, b: the day functions of a `TIMESTAMP_NTZ`.** Spark puts `CAST(ntz AS DATE)` under each. The
  arms of `DateAdd`, `DateSub` and `DateDiff` in `VarkaChronoCompiler` compile any date operand; the
  sum or difference is checked, since the cast date has no range the analysis knows. `add_months`
  reads the date through `calendarInput`, which guards it. The date of a count of microseconds is at
  most 106,751,992 days from 1970, so besides `add_months` only a shift of about two billion days
  can decline a batch.
- **c: `TIME` to a lower precision.** `t / 10^(9 - p) * 10^(9 - p)`, the end of `timeOfLocal`, in
  one shared method. No guard, one tree for every mode. A `TIME` is never negative, so the truncating
  quotient rounds down as Spark does.
- **d: a year-month interval to `DECIMAL`.** The month count, or for a `YEAR` end the count divided
  by 12 toward zero, on the long lane; then the guard, the power of ten and, past 18 digits, the
  pair, all as for an `INT`. **One difference:** Spark passes `nullOnOverflow = false`, so past the
  digits this cast raises under `LEGACY` too, where the cast of an `INT` nulls. The guard's mode is
  the interval casts' (`VarkaIntervalCastCompiler.compile`), not `decimalOverflow`. All the wide
  targets of the cast matrix hold 10 integral digits, so none needs a guard.
- **e: `SECOND` of a `TIMESTAMP_NTZ`**, if question 1 is yes: the method of
  `VARKA-668-fractional-second` over the column, without `ToLocal`.
- **f: `make_ym_interval` over int columns.** It declines today for the checked `INT` multiply. The
  nodes exist: `GuardedRange(years, -178956970, 178956970, FAIL)`, a wrapping product by 12, then
  the checked sum. Spark checks the product before the sum (`makeYearMonthInterval`), so the guard
  on the years is exact. A batch past it is the first of this form to raise from the fallback, so
  the test compares the raise with its `== SQL ==` block, as part g's do. Where the operands' ranges
  rule overflow out, the tree of today stays.
- **g: the three divisions.** `ym / -1`, `dt / -1` and `dt / k` for a decimal `k` under one decline
  because the raise lost its `== SQL ==` block (SPARK-61352). The fix is in this repository
  (`sql/varka/UPSTREAM.md`, entry 5). `-1` becomes the checked negation; the decimal under one is
  `dayTimeByRatio`, whose guard then declines the batch that overflows. First a test that shows the
  raise with its block; if it does not, the decline stays and entry 5 says so.

### 3.2 What is deliberately unchanged

- The eight null casts of `DATE` decline (2.4). The five to integral types and `BOOLEAN` get a
  reason of their own in part g; `casts_suites.tsv` records "unsupported expression" and
  "unsupported predicate" for them.
- Day-time to a coarser end field is 103c's. It would need only existing nodes, but it gains no
  pair before day-time to `DECIMAL` fuses, and `VarkaPartialDeclineSuite` uses these casts as its
  entries that do not fuse, so it needs a choice of others.
- The entries of rows 30, 103, 344, 351, 364, 659, 667, 669, 670 and 674 in 2.1.

### 3.3 Registered op counts

None new: every part builds trees of existing nodes.

## 4. Files, and the parts

| part | card or work | pairs | main source | expected size | after |
| :--- | :--- | ---: | :--- | ---: | :--- |
| a | `VARKA-672-ntz-day-sums` | 4 | no | 150 | - |
| b | `VARKA-672-ntz-day-shifts` | 2 | no | 120 | a |
| c (row 873) | `VARKA-873-time-narrowing` | 1 | `VarkaTimeCompiler` | 260 | 659a, h |
| d | `VARKA-672-year-month-to-decimal` | 3 | `VarkaDecimalCastCompiler`, `VarkaDecimalCompiler` | 460 | h |
| e | `SECOND` of a `TIMESTAMP_NTZ`, by hand, since it moves a lowering that exists | 3 | one arm | 200 | 668f |
| f | `make_ym_interval` over int columns, by hand, full strength | 0 | `VarkaIntervalCompiler` | 350 | - |
| g (row 873) | the three divisions and the reason of the null casts, by hand | 0 | `VarkaIntervalCompiler`, one decline | 350 | f |
| h | baseline sections: `datediff(ntz, d)`, `add_months(ntz, 1)` and `CAST(tm AS TIME(3))` in `VarkaTimestampNtzFieldsBaselineBenchmark`, `CAST(ym AS DECIMAL(10, 2))`, over a new column, in `VarkaIntegralCastBaselineBenchmark`, with their queries suites. The first two fuse already and are listed so; the parts c and d turn the other two | 0 | no | 120 | first |

Sizes are counted lines, estimated from the parts of row 668 already built and from row 332's
casts. All are under 1,000.

Part d is work that `VARKA-103.md` 5 lists under 103c, whose wide targets that plan declines. The
pair counts only when every target fuses, so one part takes narrow and wide together. 103c has no
branch; it keeps the day-time casts and the casts from `DECIMAL`.

**When the plans are rendered.** The four `.md` files beside the cards were written on this branch.
The census lines they quote move with other merges, so before a builder starts, run
`python3 dev/varka_fanout.py plan <card> --write` on a fresh branch and commit.

## 5. Tests, and what each is for

| part | test | the failure only it catches |
| :--- | :--- | :--- |
| a | the ends of the long range, both modes, with no batch declined | a date read wrongly before 1970, or a check that fires |
| a | `date_add(t, 2147483647)` | a sum that wraps where Spark raises |
| b | the date guard's ends and one past | `add_months` outside the calendar's days |
| c | every pair of precisions, at each unit's edge | a unit off by a power of ten |
| d | the last count a target holds and the next, in three modes | the null of an `INT` under `LEGACY` in place of the raise |
| f | 178956970 and 178956971 years, with months that bring the sum back, the raise with its `== SQL ==` block | a sum that fits where the product does not; the lost query context |
| g | each raise compared with Spark's, `== SQL ==` included | the lost query context |

`VarkaCastMatrixSuite` rewrites `casts_fused.tsv` for c and d, and the census derives the pairs.

## 6. The measurement

Part h is run before c and d, on an EPYC 7763 at 256 and 128 bits.

### 6.1 Predictions, registered before the run

1. Every form is faster than the row path at 256 bits; `datediff` is the fastest.
2. `CAST(tm AS TIME(3))` is no slower than the row path at 128 bits: it divides once, where
   `CAST(ntz AS TIME(3))` divides twice and declines there. If it is slower, it declines there too.
3. `add_months(ntz, 1)` is the slowest of a and b.

## 7. Risks

1. A form of a or b does not fuse. The coverage suite says so at once; the part then needs an arm.
2. The range analysis proves the cast date's sums, and the rows need no domain. The coverage suite
   says so; the domain and its entry in `VarkaDomains` go.
3. 263 is an upper bound for class E. One pair marked fused in part costs a whole pair, and the
   margin in 2.5 is one.

## 8. Sequencing

Two builders, side by side:

| step | builder 1 | builder 2 |
| ---: | :--- | :--- |
| 1 | h | f |
| 2 | a | d |
| 3 | b | c, once 659a is on master |
| 4 | e, if question 1 is yes | g |

| parts | where they meet | verdict |
| :--- | :--- | :--- |
| a, b | `VarkaTimestampNtzSuite`, the map `TOTAL` | one builder, in turn |
| f, g | `VarkaIntervalCompiler` | one builder, in turn |
| c, 659a, and e, 668f | the switch of `VarkaTimeCompiler.arm`; the fractional second | one after the other |
| d and any | `VarkaDecimalCompiler` is no other part's here | side by side |
| h and c or d | the benchmark classes and their queries suites | h first, merged |
| c and a or b | no hand-written file but the coverage table | side by side |
| every two | `VarkaCoverageSuite`, the census, generated files | keep both sides' rows, then regenerate inside the merge |

By pairs gained for the work, across rows: 670c (8), 659a (4, built), 672a (4), 667 (3), 672d (3),
672e (3), 672b (2), then 669's cast of `TIME` and 672c (1 each).

## 9. Outcome

**Part f** is built on `varka-672f-make-ym-interval`, and nothing was compiled or run where it was
written: the suites and the generated files wait for GitHub. Not measured.

- The tree is 3.1's. A sum whose months cannot take it out of the int, such as 7, has no check. A
  literal year past the bound still declines at compile time, since every row raises.
- One coverage row, `make_ym_interval(i, i)`. Its raise is the table's first
  `INTERVAL_ARITHMETIC_OVERFLOW.WITHOUT_SUGGESTION`, so the list of raising rows gains that one.
- A row whose years are past the bound and whose months are null declines its batch, and Spark then
  answers null: the guard reads the years alone.
- `vechrono` has no arithmetic of months or of intervals, so nothing is taken from it.

**Part e** is built on `varka-672e-ntz-second`, and nothing was compiled or run where it was
written. Not measured.

- `VarkaTimeCompiler.microsOfLocalMinute` is the tree that part f of row 668 built for a
  `TIMESTAMP`, moved beside `secondOfLocal`; both types call it, a `TIMESTAMP` over `ToLocal`.
- At two 64-bit lanes it fuses, as it does over a `TIMESTAMP`, though `minute` and `second` decline
  there. The 128-bit sections of `VarkaTimestampFieldsBaselineBenchmark`, one of each type, decide
  each. This one is the likelier to lose: its row path reads no zone, and its two divisions are those
  of `time_bucket` by 15 minutes, which measured 0.5 to 0.6 of the row path there. If it loses, it
  declines by `TWO_LANE_MINUTE_REASON`.
- `extract`, `date_part` and `datepart` are then whole over a `TIMESTAMP_NTZ`: 3 pairs, marked once
  `coverage.json` holds the new row.
- `try_eval` left the census with it (section 10, question 2).
- `vechrono`'s `ClockFields` has the second and the nanosecond of a local time apart, and no
  decimal of the two, so nothing is taken from it.

Not built: parts c and g. *31 December 2026:* row 873 owns them.

Part g built on `varka-873g-interval-divisions` on 1 January 2027, on batch 6 of that day. Nothing
was compiled or run where it was written: the first Build shows whether the raise keeps its block.
If it does not, the lowering goes and the tests of the raise, a commit of their own, stay.

- `-1` is the checked negation on both lanes, and in the `try_` form `try_negative`'s kernel. A
  decimal under one is `dayTimeByRatio`, as 3.1 says. Where its reciprocal is an integer,
  `dt / 0.5`, the guard is Spark's error exactly, and so the `try_` form fuses too; `dt / 0.3`, a
  product by 10 and a division by 3, declines lanes that the row engine answers, and in its `try_`
  form stays declined, as `dt / 1.5` does.
- **Two lanes.** `dt / 0.5` builds the kernel of `dt * 2`, which VARKA-612 measured slower than the
  row path there, so it declines with that reason. `dt / -1` fuses there, as `-dt` does.
- **The five casts** decline as "a cast of DATE to INT, always null", each with its type, and the
  census gives them to row 873.
- `ym / k` for a decimal `k` is as before: `VarkaIntervalCompiler` takes no decimal divisor of a
  year-month interval, whatever its size.

## 10. Questions for the owner or the lead

1. *Answered 30 December 2026: (a), this field alone.* **`SECOND` of a `TIMESTAMP_NTZ` in this
   milestone?** (a) Yes, as part e, taken from row 351: 3 pairs for one arm. (b) No, with row 351 in
   milestone 10. *Recommended: (a).* Default: (b), since the owner moved the row.
2. *Answered 30 December 2026: (a).* **`try_eval` out of the count?** No SQL builds it, the ground
   on which the entries that only the optimizer builds left the count on 13 December 2026. (a) Out:
   G3 is then 262 of 291. (b) In, and never fused. *Recommended: (a).* Default: (b), since it
   changes a goal's count.
3. *Answered 30 December 2026: (a).* **The eight null casts of `DATE`?** (a) Declined, as answered
   on 28 November 2026. (b) A null that reads the column's validity word, and a `LEGACY` coverage
   row: 8 pairs, for a cast whose answer is always null. *Recommended and default: (a).*
4. **For the lead: part d here or in 103c?** (a) Here, narrow and wide together. (b) In 103c, with
   its wide targets added to that plan. *Recommended and default: (a).*
