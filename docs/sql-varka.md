---
layout: global
title: Varka - SIMD Date Arithmetic over Arrow
displayTitle: Varka - SIMD Date Arithmetic over Arrow
license: |
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements.  See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License.  You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
---

Varka is a research/experimental execution engine inside this Spark fork. It
compiles whole date-expression projections into a single SIMD vector loop -
bytecode emitted with the JDK 25 Class-File API, running the Vector API over
zero-copy Panama `MemorySegment` views of Arrow `DateDayVector` buffers -
bypassing Spark's per-row code generation on the happy path.

This page is long, and the sections stand on their own. If you are new here, the
**Glossary** is the one to read first - *lane*, *word*, *morsel* and *epilogue* all mean
something specific in this engine and appear on almost every page after it.

* Table of contents
{:toc}

## Overview

The Spark SQL runtime normally executes expressions by generating Java source,
compiling it with Janino, and running one expression evaluation per row. Varka
eliminates that runtime compilation overhead (string generation and Janino
parsing) and unlocks SIMD by operating on whole columnar batches at once.
Since milestone 2 it does not dispatch to per-op kernels: an eligible
projection is compiled to a vector IR and *fused* - however many expressions
and however deep their nesting, the emitted class runs one loop with one load
per input column and one store per output. Since VARKA-21 the same machinery
serves filters: an eligible predicate becomes a mask kernel whose single
output is the selection bitmap, and the batch is compacted - or its rows
skipped at the row boundary - by that mask.

Varka reads fourteen Spark types: `BooleanType` as a bitmap; `ByteType` and
`ShortType` on lanes of their own width; `IntegerType`, `DateType` and
`YearMonthIntervalType` on 32-bit lanes; `LongType`, `TimestampType`, `TimestampNTZType`,
`TimeType` and `DayTimeIntervalType` on 64-bit lanes; `FloatType` and `DoubleType` on floating
lanes; and `DecimalType` to precision 38, as an unscaled long to precision 18 and a
pair of longs above it. *What fuses, by type* below says how much of each fuses.
The rest of this section describes the date family, which began over the three
types that are int32 both in Spark and in the Arrow cache: `DateType` (stored as
`INT` days since epoch), `IntegerType`, and `YearMonthIntervalType` in every unit
(VARKA-67), whose value is a count of months whether it is spelled `INTERVAL YEAR`, `INTERVAL MONTH` or
`INTERVAL YEAR TO MONTH`. An interval column reaches the same lanes as a date
one; where it may appear is decided by Spark's own typing, so it fuses in
`d + ym`, in the ordered comparisons and `IN`, and in the same-typed
`greatest`/`least`/`coalesce`/`IF`/`CASE`. `CAST` between an `INT` and a
`MONTH`-unit interval is a relabel in both directions and emits nothing, as is
the cast between two year-month units that ends at `MONTH` - the one type
coercion inserts when two units meet, so `ymm + ymy` fuses like `ymm + ymm2`.
The `INT`-to-`YEAR` cast and `make_ym_interval(y, m)` multiply the years by
twelve. Where the compile-time bound rules that multiply's overflow out, as over
a calendar field, nothing is checked. Over any other operand, such as a bare int
column, the kernel checks that the years are within 178956970 either way, and a
batch with a row outside goes to the row engine, which raises. The direction that
divides by twelve fuses too: `EXTRACT(YEAR FROM ym)`, `CAST(ymy AS INT)`, `ym / k` for a literal integral
`k` (rounded half away from zero, as Spark does) and a cast that narrows a year-month interval to a
`YEAR`-ended unit. The emitter's range-narrowed magic division covers about a forty-thousandth of a full
int32 month count, so these divide through 64-bit lanes, which is exact over all of it. `ym / -1`
is the negation, and a batch with the least interval goes to the row engine, which raises. A zero,
`BIGINT`, `DECIMAL` or integral column divisor stays residual.

VARKA-68 also admits the algebra whose operands and result are both intervals:
`ym + ym`, `ym - ym`, `-ym`, `abs(ym)`, `ym * k` and `make_ym_interval(y, m)`,
and, in `ADD_MONTHS`' month-count position, `d - ym_col`. None of these has a
wrapping form - Spark computes every one with `addExact`, `subtractExact`,
`negateExact` or `multiplyExact` whatever the session's ANSI mode - so the check
is unconditional and, but for `ym * k`, only a compile-time bound takes it off. A checked int `*`
keeps its check through the high-word test (VARKA-95), but the interval `*` does
not take it. For an integral literal `k` the month count of `ym * k` is
range-guarded to the ints whose product fits (VARKA-103), and a column factor
fuses only where the bound proves it safe and is residual otherwise (the twelve
of `make_ym_interval` is a constant, so a range of the years stands for the
test); `abs` is not an
op the IR has but the blend `if (ym < 0) -ym else ym`, whose negation arm alone
can condemn a batch. In the `try_` form the operation's own error nulls the lane
instead: `try_add` and `try_subtract` of two intervals of one kind, `try_multiply`
and `try_divide` of an interval where the plain form fuses, and `try_abs` and
`try_negative`. An error raised by an argument still declines the batch, so the
row engine raises it. A form whose range check is wider than Spark's error, such
as `try_multiply(dt, 1.5)`, stays residual, as does a divisor of zero.

The supported expression surface, then, over those columns and day offsets that
are a foldable integer literal, an
`IntegerType` column (VARKA-38; a `ByteType` or `ShortType` one fuses too, as
`date_add(d, y1)` shows) or int arithmetic over those (VARKA-63), including that column
spelled as a day interval,
`d + CAST(i AS INTERVAL DAY)` and `d - CAST(i AS INTERVAL DAY)` (VARKA-56; a
literal interval folds to `date_add` before planning). The cast throws past
106751991 days in every mode, so the evaluator checks the offset column per
batch and a batch holding such a value is recomputed on the row engine, which
raises that error, counted as `numFallbackBatchesDeclined`. A stored `INTERVAL
DAY` column is read the same way, as its whole days (`d + dt`, `d - dt`), and a
moved day past INT sends the batch to the row engine. `i * INTERVAL '1' DAY`
widens to a sub-day interval and becomes timestamp arithmetic instead:

* `DATE_ADD` / `DATE_SUB` / `DATEDIFF`, nested to any depth up to the
  emitter's chain cap, including chains mixing them.
  `DATEDIFF` raises `DATETIME_OVERFLOW` in Spark where its day count leaves INT,
  in every mode: over columns the kernel rests on the column bound and declines a
  batch with a day outside it, and where no bound covers an operand it checks the
  subtraction and declines the batch that overflows, so the row engine raises.
  `DATE_ADD` and `DATE_SUB` raise it where the moved day leaves INT: a literal shift
  rests on the column bound the same way, a column shift is checked, and one under a
  calendar field rests on that field's guard and the column bound. Their `try_` forms
  stay on the row engine.
* `CASE WHEN` and `IF` over date comparisons (`<`, `<=`, `>`, `>=`, `=`) and
  their `AND` / `OR` / `NOT` combinations - executed branch-free by mask
  blend, with SQL's three-valued null semantics. `BETWEEN` arrives from the
  optimizer as its paired comparisons and fuses the same way.
* `IN` over date literals in condition position (VARKA-20): an EQ chain
  joined by OR, capped at 16 deduplicated literals - a longer list declines
  with a recorded reason rather than risking the emitter's budgets.
* `COALESCE` / `NVL` / `IFNULL` / `NVL2` and the `IS [NOT] NULL` predicates
  (VARKA-20), lowered onto a validity-reading condition. A guarded operand
  must be a bare column, or for `IS [NOT] NULL` a predicate, whose unknown
  rows the test reads off the predicate's own masks (VARKA-334); any other
  operand declines.
* `GREATEST` / `LEAST` (null-skipping) and `DAYOFWEEK` / `WEEKDAY`.
* `YEAR` / `MONTH` / `DAYOFMONTH` / `QUARTER`, and the `EXTRACT` spellings that
  desugar to them (VARKA-26). One civil-from-days decomposition per date,
  lowered entirely to magic multiplies because no vector divide exists, and
  shared between the fields over it: `year(d), month(d), dayofmonth(d),
  quarter(d)` run one decomposition and four short tails in one loop method
  (VARKA-32). The lowering is defined over years -12800 to 33134 -
  every date SQL can write, and then some - and the range is enforced where a
  day can leave it, not at every extraction (VARKA-51 and VARKA-52). It stays exact
  for a further nine thousand years, to 42400, which is what an *intermediate*
  may reach: a value the compiler has already bounded below and is only
  shifting upward is admitted against that wider ceiling rather than the
  enforced one (VARKA-69). A date column
  is taken to hold `0001-01-01..9999-12-31`, the project's column contract,
  and is not checked at ingestion. Spark stores any 32-bit day count, so
  wherever a fused answer rests on that range the kernel checks it (VARKA-379):
  it compares the column's values with the range as it loads them, in its own
  loop, and declines a batch holding a live day outside it to the row path,
  counted as `numFallbackBatchesDeclined` under the value-range reason. The
  compiler bounds how far the arithmetic
  under a calendar function can shift such a day - literal `DATE_ADD` offsets,
  `NEXT_DAY`, `LAST_DAY`, `ADD_MONTHS` with a literal count, and their
  compositions - and an entry whose shift can leave the range is residual at
  compile time, with the interval as its reason (`year(date_add(d,
  20000000))` is the canonical case; the row engine computes it). Two
  producers it cannot bound that way carry a per-batch range check instead,
  and either one declines the whole batch to the row path, counted as
  `numFallbackBatchesDeclined`: a `DATE_ADD`/`DATE_SUB` with a *column*
  offset whose result a calendar function reads, checked against the enforced
  range above rather than the wider one an intermediate may reach, since what
  a producer hands on should stay inside the range every consumer expects; and
  an `ADD_MONTHS` with a *column*
  count, checked on the count itself (see below) - that one wherever it
  sits, because the check protects its own month arithmetic rather than a
  consumer's, so a bare `add_months(d, m)` carries it too. A `DATE_ADD` with
  no calendar consumer is never checked - it returns what 32-bit addition
  returns, as Spark's does.
* `NEXT_DAY` (VARKA-33) with a literal weekday, resolved at compile time so
  one kernel class serves every weekday; a null or unrecognized literal
  declines. Since VARKA-59 a weekday *column* fuses too, through a derived
  input: before the kernel runs, the evaluator maps the string column to the
  weekday number per batch by the row engine's own parser, so the kernel reads
  an int column and the semantics are the row engine's by construction - an
  unrecognized name is NULL with ANSI off; with ANSI on it declines the batch
  to the row engine, which raises its `ILLEGAL_DAY_OF_WEEK` error where a
  non-null date sits beside the name and returns NULL where the date is null,
  exactly as it does alone. Any collation is admitted, since the parser
  ignores it. A weekday that is an expression over a column stays residual.
* `DAYOFYEAR` (VARKA-34), `LAST_DAY` (VARKA-36) and `ADD_MONTHS` / `date +
  INTERVAL n MONTH` (VARKA-40), all over the same civil-from-days prefix;
  `LAST_DAY` and `ADD_MONTHS` return dates. `ADD_MONTHS`' month count is a
  literal, (VARKA-60) an integer column, (VARKA-67) a stored year-month
  interval column, or (VARKA-68) arithmetic over any of those - the negation
  behind `d - ym_col`, and the `CAST(m AS INTERVAL YEAR)` whose value is
  twelve times the column rather than the column itself. What lets a derived
  count in is that the range check below is lanewise on the count's *value*
  and cares nothing about what produced it; `NEXT_DAY`'s weekday, which has
  no such check, still takes a literal or a column only. A column count
  carries a per-batch
  range check on the count itself, the same route as the day producer above:
  a lane outside `VarkaChrono.MONTH_ARITH_MIN/MAX_MONTHS` (about 2047 years
  either way, where the lowering's magic division by 12 stops being exact)
  declines the batch to the row engine rather than compute past it.
* `MAKE_DATE(year, month, day)` (VARKA-42) over int columns and literals, in
  both evaluation modes: an invalid month or day is a null date with ANSI
  off and, with ANSI on, sends the batch to the row engine, which raises
  Spark's own error at that row; a year outside the whole years of the
  calendar range goes to the row engine in both modes, so the kernel never
  publishes a date the lowering is not exact for.
* `WEEKOFYEAR`, `EXTRACT(WEEK FROM d)` and `DATE_PART('WEEK', d)` (VARKA-37), the ISO-8601 week
  by the Thursday rule: the day is moved to the Thursday of its Monday-based
  week and the week is that Thursday's ordinal day in sevens, so the year
  boundaries need no correction. The shift is its own node and the week tail's
  prefix runs over it, which is what makes `EXTRACT(YEAROFWEEK FROM d)`
  (VARKA-58) `YEAR` over the same shift, sharing the shift and its prefix with
  `WEEKOFYEAR` of the same date; a projection mixing either with `YEAR` or
  `MONTH` of the same date decomposes twice, once per side.
* `EXTRACT(DAYOFWEEK_ISO FROM d)` / `DATE_PART('DOW_ISO', d)` (VARKA-57),
  Monday 1 to Sunday 7, as one node: the analyzer spells it `weekday(d) + 1`,
  and that spelling by hand fuses the same way. Since VARKA-63 any other
  integer arithmetic over a field fuses too, but as arithmetic over the
  weekday rather than as this node, so `weekday(d) + 2` answers 2 more than
  the weekday and not 1.
* `TRUNC(date, fmt)` at the date levels. With a literal format (VARKA-35),
  `YEAR`/`YYYY`/`YY`, `MONTH`/`MON`/`MM` and `QUARTER` are one node each with
  the level as part of the kernel's shape, and `WEEK` is rewritten onto
  `NEXT_DAY` over `DATE_SUB`, which is Spark's own definition of it. With a
  stored string column as the format (VARKA-61), one node computes all four
  periods per row and selects on the level, which the evaluator parses per
  batch through the row engine's own `parseTruncLevel` into a derived int32
  input (the mechanism `NEXT_DAY` uses for a weekday column), so any collation
  is admitted; rows whose format is null, unrecognised or below a day are NULL,
  as on the row engine, in either ANSI mode. That node costs about the three
  literal tails plus the week's, so a literal format remains the shape to
  write. The output is a date that can feed further date arithmetic in the
  same fused chain. A literal null format, a literal spelling `trunc` does not
  accept, every sub-day literal level, and a format that is an expression over
  a column decline: the row engine answers the literal cases with a NULL
  column, which no kernel can produce.
* `UNIX_DATE` relabels a date column to its underlying `INT` day count with no
  new node and no emitted code (VARKA-41); the paired `DATE_FROM_UNIX_DATE`
  compiles the same way but still declines, since its child is an integer
  column and only a `date_add`/`date_sub` offset position reads one (VARKA-38).
* `+`, `-`, `*` and unary `-` over int32 values (VARKA-63): an `IntegerType`
  column, an int literal, any fused int field (`YEAR`, `MONTH`, `DATEDIFF`,
  the weekday family) or nested arithmetic over those. The evaluation mode
  travels with the node. Under `LEGACY` the lanes wrap, as `DATE_ADD` always
  has. Under ANSI a sign test marks the overflowing lanes and the batch is
  recomputed on the row engine, which raises Spark's own
  `ARITHMETIC_OVERFLOW`; `TRY_ADD`, `TRY_SUBTRACT` and `TRY_MULTIPLY` clear
  those lanes from the output's validity instead and the batch runs on. Where
  the operands' own ranges prove the result cannot leave int32 the check is not
  emitted at all, which is what lets `YEAR(d) * 100 + MONTH(d)` fuse under
  ANSI. The calendar bounds every field; `DATEDIFF` is bounded only where both
  of its operands are, so a `DATE_ADD` with an offset large enough to wrap the
  int32 day, or one shifted by a column with no calendar function over it,
  leaves the difference unbounded and the check in place. Both of those rest on
  the stored-date contract below, which nothing enforces at ingestion: a date
  column holding a day outside 0001..9999 can carry a bound that is not true of
  it. A checked int multiply without such a bound fuses with its check: the
  product's high word, from two long multiplies of the operands' halves, is
  compared with the low word's sign (VARKA-95). A checked year-month interval
  multiply without such a bound declines. `%`, `try_mod`, `pmod` and `DIV` over
  `INT`, `SMALLINT` and `TINYINT` operands are lowered, and a live zero divisor
  under ANSI declines the batch, so the row engine raises `REMAINDER_BY_ZERO` or
  `DIVIDE_BY_ZERO`. Over a `BIGINT` they are lowered by a non-zero literal: a
  batch with a dividend of `2^52` or more in magnitude is the row engine's,
  unless the literal is a power of two. By a `BIGINT` column they are lowered on a
  CPU with AVX512DQ, and on aarch64, and stay on the row engine elsewhere; under
  ANSI `Long.MIN_VALUE DIV -1` declines the batch as well. On an x86 host whose
  64-bit vectors have two lanes, a `BIGINT` division by a column stays on the row
  engine, and so does one by a literal that is not a power of two, unless the
  dividend is known to be below `2^52` and the CPU has AVX512DQ. Under ANSI a
  `DIV` of two `INT`, `SMALLINT` or `TINYINT` columns stays there too, since its
  answer is a `BIGINT`, and so does `l DIV -1`. The 64-bit, narrow and floating
  arithmetic are families of their own (What fuses, by type).
* Common subtrees shared *across* outputs are computed once per lane group
  (DAG-CSE), which no per-row engine can keep in a vector register.

A projection does not have to be fully eligible: eligible entries fuse,
untouched input columns are forwarded zero-copy, and the remaining entries run
the standard row path per row, merged with the kernel outputs (VARKA-12).

Out of scope, by the owner's decision of 14 October 2026, are `STRING` and every
cast to or from it, and decimal division;
`CalendarInterval` (a struct of months, days and microseconds) and nested types
have no representation. Day offsets are int32, whether a literal, a column or
arithmetic over them.

Varka is designed as a drop-in, zero-risk replacement: every Varka path falls
back to the standard row engine on any failure, so results are always correct.

## What fuses, by type

The tables below answer, per Spark type and per family of functions, how much of Spark's scalar
surface fuses today. They are read from the census of Spark's function registry over its sixteen
types (`sql/varka/plans/m9/census.tsv`), which lists every function and operator whose inputs and
result can all be one of those types, and from the coverage table of the next section, one row
per fused spelling. An entry absent from the census is out of scope with a recorded reason: a
`STRING`, a nested type, an aggregate or a nondeterministic function, say.

**Math functions are exact by default.** Today Varka fuses twenty-six math functions: `sin`, `cos`,
`tan`, `sec`, `csc`, `cot`, `asin`, `acos`, `atan` and `atan2`; `sinh`, `cosh` and `tanh`; `asinh`, `acosh`
and `atanh`; and `exp`, `expm1`, `cbrt`, `ln`, `log`, `log10`, `log1p`, `log2`, `pow` and `hypot`.
`hypot` fuses only as its fdlibm port, which the emit option `mathPortHypot` turns on by default (row 751); with
it off, or where the port would box or not fit, it declines to the row engine. `sin` and `cos` (so
`sec` and `csc`) are Intel's algorithm as IR nodes by default on an AVX-512 host and on one whose level is
not known (an Arm host, or an x86 one whose features were not read), behind the emit options `mathPortSin` and `mathPortCos` (row 774): below AVX-512
(`UseAVX` 2 or less, an EPYC 7763) the port lost to the call, so the per-lane call stays whatever the
options say (part 774e). On an x86 JDK 25 `Math.sin` and `Math.cos` are Intel's library stubs, whose
BSD-licensed source the port follows operation by operation, so it returns the same bits; a start-up
probe compares it with `Math` and keeps the per-lane call on any difference, on every other host and
JDK, and where the port would box or not fit. Every math function Varka fuses returns Spark's answer bit for bit. Spark computes `exp`,
`log`, `pow` and their neighbours with `StrictMath`, fdlibm's answer on every host (`asinh`, `acosh` and `atanh` compose its `log` and `log1p` with the exact square root, so they too are the same on every host), and `sin`,
`cos`, `tan`, `sinh`, `cosh`, `tanh` and `cbrt` with `Math`, which Java specifies only to within one ulp of the
exact result: their last bit is the host JVM's choice inside that bound, and the default
reproduces that choice rather than relying on the bound. `spark.sql.codegen.varka.math.ulpContract.enabled`, off by default,
lets a function compute with the JDK's vector math library where the function's bound is
contracted for the host's library: faster, and within that many representable doubles of Spark's
answer instead of equal to it. A value computed so and then grouped, joined on, sorted or written
as a partition key above the kernel can land on the other side of a threshold from Spark's
answer, so the mode is for a consumer that tolerates it. No function has a contracted bound yet,
so none computes under the contract and the setting changes no plan today: each function
reads *exact; no contract*.

<!-- BEGIN generated support table -->
Written by `dev/varka_census.py` from the census (`sql/varka/plans/m9/census.tsv`, `sql/varka/plans/m9/casts.tsv`), the compiler's cast probe (`sql/varka/plans/m9/casts_fused.tsv`) and `sql/varka/coverage.json`; regenerate it with `python3 dev/varka_census.py`, and `python3 dev/varka_census.py --check` fails while it is stale.

#### By type

A form is *fused* where the compiler fuses it at emit level 2, the level an x86 session without AVX512DQ resolves to; level 3 converts in one instruction what level 2 converts by exact forms. A session whose level is unknown (another architecture, an unread CPU feature list, or a 64-bit species under 256 bits without AVX512DQ) declines a BIGINT conversion to FLOAT or DOUBLE unless it names a level with `spark.sql.codegen.varka.emit.useAVX`. An entry is a function or operator of the census; a type counts *fused* for it only when every form of the entry over that type fuses, and *in part* when some form does. *Left, by need* is the rest by what fusing it takes (`plumbing`, a compiler arm and IR on lanes that exist; `semantics`, Spark's overflow, NaN, rounding or scale rules; `ulp`, a math function exact to Spark's answer); the family table names the plan rows that owe them. *Declined* are the entries the owner's decision keeps off the type. *Coverage rows* are the rows of the coverage table below that read a column of the type; a row reading decimals of both bands counts at 19 to 38, whose lane pair it needs.

| Type | Lanes | Entries | Fused | In part | Left, by need | Declined | Coverage rows |
| :--- | :--- | ---: | ---: | ---: | :--- | ---: | :--- |
| `BooleanType` (`bool`) | bitmap | 40 | 32 | 3 | plumbing 2, semantics 3 | 0 | 45 |
| `ByteType` (`byte`) | BYTE, INT | 81 | 70 | 0 | semantics 11 | 0 | 79 |
| `ShortType` (`short`) | SHORT, INT | 81 | 70 | 0 | semantics 11 | 0 | 79 |
| `IntegerType` (`int`) | INT | 100 | 95 | 0 | semantics 5 | 0 | 205 |
| `LongType` (`bigint`) | LONG | 91 | 74 | 8 | plumbing 1, semantics 8 | 0 | 142 |
| `FloatType` (`float`) | FLOAT | 65 | 51 | 3 | plumbing 1, semantics 10 | 0 | 82 |
| `DoubleType` (`double`) | DOUBLE | 101 | 87 | 3 | semantics 11 | 0 | 138 |
| `DecimalType` (`dec`) | LONG, words per value: 1 to precision 18, 2 to precision 38 | 72 | 36 | 23 | plumbing 1, semantics 12 | 3 | 251: 116 to precision 18, 135 at precision 19 to 38 |
| `DateType` (`date`) | INT | 66 | 57 | 1 | semantics 8 | 0 | 133 |
| `TimestampNTZType` (`ntz`) | LONG | 63 | 63 | 0 |  | 0 | 98 |
| `TimeType` (`time`) | LONG | 52 | 48 | 2 | semantics 2 | 0 | 71 |
| `YearMonthIntervalType` (`ym`) | INT | 54 | 53 | 0 | semantics 1 | 0 | 62 |
| `DayTimeIntervalType` (`dt`) | LONG | 56 | 51 | 4 | semantics 1 | 0 | 66 |
| `TimestampType` (`ltz`) | LONG | 76 | 74 | 1 | semantics 1 | 0 | 123 |
| `TimestampNTZNanosType` (`ntz_ns`) | LONG, SHORT | 66 | 63 | 2 | plumbing 1 | 0 | 87 |
| `TimestampLTZNanosType` (`ltz_ns`) | LONG, SHORT | 65 | 62 | 2 | plumbing 1 | 0 | 86 |

#### By family

One row per section of Spark's function registry, and per family of the operators the parser builds with no registry entry: its entries in scope, those fused for every type they admit, those fused for at least one, those fused in part for some type, the types still owed and the plan rows the unfinished entries name.

| Family | Entries | Every type | Some type | In part | Types owed | Rows |
| :--- | ---: | ---: | ---: | ---: | :--- | :--- |
| conditional | 11 | 10 | 11 | 1 | float, dec | 348, 359, 778 |
| predicate | 16 | 15 | 16 | 1 | bool, dec, ntz_ns, ltz_ns | 329, 341, 348, 359, 497, 656, 699 |
| math | 62 | 44 | 59 | 9 | bool, byte, short, int, bigint, float, double, dec, time, ym, dt | 30, 95, 103, 104, 329, 330, 341, 342, 344, 346, 348, 349, 351, 359, 361, 362, 363, 577, 656, 699, 913 |
| bitwise | 13 | 13 | 13 | 0 |  |  |
| datetime | 58 | 52 | 57 | 1 | byte, short, int, bigint, dec, ntz_ns, ltz_ns | 103, 339, 351, 664, 667, 668, 673, 675, 911 |
| hash | 2 | 0 | 2 | 2 | dec | 337, 359, 368, 667, 699 |
| conversion | 12 | 2 | 12 | 10 | bool, bigint, float, double, dec, date, time, dt, ltz | 28, 332, 338, 343, 350, 364, 365, 366, 368, 669, 674 |
| misc | 2 | 2 | 2 | 0 |  |  |
| conversion, no registry entry | 1 | 0 | 1 | 1 | bool, bigint, float, double, dec, time, dt | 332, 343, 350, 364, 365, 366, 368, 669, 674 |
| predicate, no registry entry | 1 | 0 | 1 | 0 | bool, dec, ntz_ns, ltz_ns | 329, 341, 348, 359, 497, 656, 667, 699 |
| datetime, no registry entry | 10 | 10 | 10 | 0 |  |  |
| interval, no registry entry | 10 | 6 | 10 | 0 | byte, short, bigint, dec | 89, 103, 329, 342, 361, 363 |

#### Math functions

The math functions that do not fuse yet, by the plan row that fuses them (the ones that fuse today are named above and compute Spark's answer exactly): what each will return by default once fused, and the bound it will compute to with `spark.sql.codegen.varka.math.ulpContract.enabled` true, which the host library's contract (row 367) states.

| Functions | Row | Fused for | By default | Under the ulp contract |
| :--- | :--- | :--- | :--- | :--- |

#### Casts by mode

One matrix per evaluation mode, rows the source type and columns the target, each cell by that mode's own legality: blank where the mode rejects the cast, `=` for an identity the analyzer removes, `context` where the cast fuses only inside another operator, as a coverage row (compiled under ANSI) shows, and otherwise how many of the probe's forms (interval unit pairs, decimal precisions and scales) fuse. LEGACY is the mode with `spark.sql.ansi.enabled` false, ANSI with it true, and TRY is `try_cast`. A fused cell is fused on an x86 host at emit level 2, as above.

<details markdown="1">
<summary>LEGACY</summary>

| from \ to | `bool` | `byte` | `short` | `int` | `bigint` | `float` | `double` | `dec` | `date` | `ntz` | `time` | `ym` | `dt` | `ltz` | `ntz_ns` | `ltz_ns` |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `bool` | = | fused | fused | fused | fused | fused | fused | 2 of 6 |  |  |  |  |  | fused |  |  |
| `byte` | fused | = | fused | fused | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `short` | fused | fused | = | fused | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `int` | fused | fused | fused | = | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `bigint` | fused | fused | fused | fused | = | fused | fused | 5 of 6 |  |  |  | fused | fused | fused |  |  |
| `float` | fused | fused | fused | fused | fused | = | fused | 2 of 6 |  |  |  |  |  | fused |  |  |
| `double` | fused | fused | fused | fused | fused | fused | = | 2 of 6 |  |  |  |  |  | fused |  |  |
| `dec` | 2 of 6 | 2 of 6 | 2 of 6 | 2 of 6 | 2 of 6 | 1 of 6 | 2 of 6 | 16 of 30 |  |  |  | 6 of 18 | 20 of 60 | 5 of 6 |  |  |
| `date` | declined | declined | declined | declined | declined | declined | declined | declined | = | fused |  |  |  | fused | fused | fused |
| `ntz` |  |  |  |  |  |  |  |  | fused | = | fused |  |  | fused | fused | fused |
| `time` |  | fused | fused | fused | fused |  |  | declined |  | fused | fused |  |  | fused | fused | fused |
| `ym` |  | fused | fused | fused | fused |  |  | fused |  |  |  | fused |  |  |  |  |
| `dt` |  | fused | fused | fused | fused |  |  | 48 of 60 |  |  |  |  | fused |  |  |  |
| `ltz` | fused | fused | fused | fused | fused | fused | fused | fused | fused | fused | fused |  |  | = | fused | fused |
| `ntz_ns` |  |  |  |  |  |  |  |  | fused | fused | fused |  |  | fused | fused | fused |
| `ltz_ns` |  |  |  |  |  |  |  |  | fused | fused | fused |  |  | fused | fused | fused |


* `bool` to `dec` (select), 2 of 6 forms; declined: BOOLEAN to DECIMAL precision 19 to 38
* `bigint` to `dec` (scale up), 5 of 6 forms; declined: BIGINT to DECIMAL precision 19 to 38
* `float` to `dec` (shortest digits), 2 of 6 forms; declined: FLOAT to DECIMAL precision 19 to 38
* `double` to `dec` (shortest digits), 2 of 6 forms; declined: DOUBLE to DECIMAL precision 19 to 38
* `dec` to `bool` (test), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to BOOLEAN
* `dec` to `byte` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to TINYINT
* `dec` to `short` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to SMALLINT
* `dec` to `int` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to INT
* `dec` to `bigint` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to BIGINT
* `dec` to `float` (rounding), 1 of 6 forms; declined: DECIMAL to precision 18 to FLOAT; DECIMAL precision 19 to 38 to FLOAT
* `dec` to `double` (rounding), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to DOUBLE
* `dec` to `dec` (rescale), 16 of 30 forms; declined: DECIMAL precision 19 to 38 to DECIMAL to precision 18; DECIMAL precision 19 to 38 to DECIMAL precision 19 to 38
* `dec` to `ym` (rescale), 6 of 18 forms; declined: DECIMAL precision 19 to 38 to INTERVAL YEAR; DECIMAL precision 19 to 38 to INTERVAL YEAR TO MONTH; DECIMAL precision 19 to 38 to INTERVAL MONTH
* `dec` to `dt` (rescale), 20 of 60 forms; declined: DECIMAL precision 19 to 38 to INTERVAL DAY; DECIMAL precision 19 to 38 to INTERVAL DAY TO HOUR; DECIMAL precision 19 to 38 to INTERVAL DAY TO MINUTE; DECIMAL precision 19 to 38 to INTERVAL DAY TO SECOND; DECIMAL precision 19 to 38 to INTERVAL HOUR; DECIMAL precision 19 to 38 to INTERVAL HOUR TO MINUTE; DECIMAL precision 19 to 38 to INTERVAL HOUR TO SECOND; DECIMAL precision 19 to 38 to INTERVAL MINUTE; DECIMAL precision 19 to 38 to INTERVAL MINUTE TO SECOND; DECIMAL precision 19 to 38 to INTERVAL SECOND
* `dec` to `ltz` (scale up), 5 of 6 forms; declined: DECIMAL precision 19 to 38 to TIMESTAMP
* `dt` to `dec` (unit division), 48 of 60 forms; declined: INTERVAL DAY TO SECOND to DECIMAL precision 19 to 38; INTERVAL HOUR TO SECOND to DECIMAL precision 19 to 38; INTERVAL MINUTE TO SECOND to DECIMAL precision 19 to 38; INTERVAL SECOND to DECIMAL precision 19 to 38


</details>

<details markdown="1">
<summary>ANSI</summary>

| from \ to | `bool` | `byte` | `short` | `int` | `bigint` | `float` | `double` | `dec` | `date` | `ntz` | `time` | `ym` | `dt` | `ltz` | `ntz_ns` | `ltz_ns` |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `bool` | = | fused | fused | fused | fused | fused | fused | 2 of 6 |  |  |  |  |  |  |  |  |
| `byte` | fused | = | fused | fused | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `short` | fused | fused | = | fused | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `int` | fused | fused | fused | = | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `bigint` | fused | fused | fused | fused | = | fused | fused | 5 of 6 |  |  |  | fused | fused | fused |  |  |
| `float` | fused | fused | fused | fused | fused | = | fused | 2 of 6 |  |  |  |  |  | fused |  |  |
| `double` | fused | fused | fused | fused | fused | fused | = | 2 of 6 |  |  |  |  |  | fused |  |  |
| `dec` | 2 of 6 | 2 of 6 | 2 of 6 | 2 of 6 | 2 of 6 | 1 of 6 | 2 of 6 | 16 of 30 |  |  |  | 6 of 18 | 20 of 60 | 5 of 6 |  |  |
| `date` |  |  |  |  |  |  |  |  | = | fused |  |  |  | fused | fused | fused |
| `ntz` |  |  |  |  |  |  |  |  | fused | = | fused |  |  | fused | fused | fused |
| `time` |  | fused | fused | fused | fused |  |  | declined |  | fused | fused |  |  | fused | fused | fused |
| `ym` |  | fused | fused | fused | fused |  |  | fused |  |  |  | fused |  |  |  |  |
| `dt` |  | fused | fused | fused | fused |  |  | 48 of 60 |  |  |  |  | fused |  |  |  |
| `ltz` |  | fused | fused | fused | fused | fused | fused | fused | fused | fused | fused |  |  | = | fused | fused |
| `ntz_ns` |  |  |  |  |  |  |  |  | fused | fused | fused |  |  | fused | fused | fused |
| `ltz_ns` |  |  |  |  |  |  |  |  | fused | fused | fused |  |  | fused | fused | fused |


* `bool` to `dec` (select), 2 of 6 forms; declined: BOOLEAN to DECIMAL precision 19 to 38
* `bigint` to `dec` (scale up), 5 of 6 forms; declined: BIGINT to DECIMAL precision 19 to 38
* `float` to `dec` (shortest digits), 2 of 6 forms; declined: FLOAT to DECIMAL precision 19 to 38
* `double` to `dec` (shortest digits), 2 of 6 forms; declined: DOUBLE to DECIMAL precision 19 to 38
* `dec` to `bool` (test), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to BOOLEAN
* `dec` to `byte` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to TINYINT
* `dec` to `short` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to SMALLINT
* `dec` to `int` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to INT
* `dec` to `bigint` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to BIGINT
* `dec` to `float` (rounding), 1 of 6 forms; declined: DECIMAL to precision 18 to FLOAT; DECIMAL precision 19 to 38 to FLOAT
* `dec` to `double` (rounding), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to DOUBLE
* `dec` to `dec` (rescale), 16 of 30 forms; declined: DECIMAL precision 19 to 38 to DECIMAL to precision 18; DECIMAL precision 19 to 38 to DECIMAL precision 19 to 38
* `dec` to `ym` (rescale), 6 of 18 forms; declined: DECIMAL precision 19 to 38 to INTERVAL YEAR; DECIMAL precision 19 to 38 to INTERVAL YEAR TO MONTH; DECIMAL precision 19 to 38 to INTERVAL MONTH
* `dec` to `dt` (rescale), 20 of 60 forms; declined: DECIMAL precision 19 to 38 to INTERVAL DAY; DECIMAL precision 19 to 38 to INTERVAL DAY TO HOUR; DECIMAL precision 19 to 38 to INTERVAL DAY TO MINUTE; DECIMAL precision 19 to 38 to INTERVAL DAY TO SECOND; DECIMAL precision 19 to 38 to INTERVAL HOUR; DECIMAL precision 19 to 38 to INTERVAL HOUR TO MINUTE; DECIMAL precision 19 to 38 to INTERVAL HOUR TO SECOND; DECIMAL precision 19 to 38 to INTERVAL MINUTE; DECIMAL precision 19 to 38 to INTERVAL MINUTE TO SECOND; DECIMAL precision 19 to 38 to INTERVAL SECOND
* `dec` to `ltz` (scale up), 5 of 6 forms; declined: DECIMAL precision 19 to 38 to TIMESTAMP
* `dt` to `dec` (unit division), 48 of 60 forms; declined: INTERVAL DAY TO SECOND to DECIMAL precision 19 to 38; INTERVAL HOUR TO SECOND to DECIMAL precision 19 to 38; INTERVAL MINUTE TO SECOND to DECIMAL precision 19 to 38; INTERVAL SECOND to DECIMAL precision 19 to 38


</details>

<details markdown="1">
<summary>TRY</summary>

| from \ to | `bool` | `byte` | `short` | `int` | `bigint` | `float` | `double` | `dec` | `date` | `ntz` | `time` | `ym` | `dt` | `ltz` | `ntz_ns` | `ltz_ns` |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| `bool` | = | fused | fused | fused | fused | fused | fused | 2 of 6 |  |  |  |  |  |  |  |  |
| `byte` | fused | = | fused | fused | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `short` | fused | fused | = | fused | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `int` | fused | fused | fused | = | fused | fused | fused | fused |  |  |  | fused | fused | fused |  |  |
| `bigint` | fused | fused | fused | fused | = | fused | fused | 5 of 6 |  |  |  | fused | fused | fused |  |  |
| `float` | fused | fused | fused | fused | fused | = | fused | 2 of 6 |  |  |  |  |  | fused |  |  |
| `double` | fused | fused | fused | fused | fused | fused | = | 2 of 6 |  |  |  |  |  | fused |  |  |
| `dec` | 2 of 6 | 2 of 6 | 2 of 6 | 2 of 6 | 2 of 6 | 1 of 6 | 2 of 6 | 16 of 30 |  |  |  | 6 of 18 | 20 of 60 | 5 of 6 |  |  |
| `date` |  |  |  |  |  |  |  |  | = | fused |  |  |  | fused | fused | fused |
| `ntz` |  |  |  |  |  |  |  |  | fused | = | fused |  |  | fused | fused | fused |
| `time` |  | fused | fused | fused | fused |  |  | declined |  | fused | fused |  |  | fused | fused | fused |
| `ym` |  | fused | fused | fused | fused |  |  | fused |  |  |  | fused |  |  |  |  |
| `dt` |  | fused | fused | fused | fused |  |  | 48 of 60 |  |  |  |  | fused |  |  |  |
| `ltz` |  | fused | fused | fused | fused | fused | fused | fused | fused | fused | fused |  |  | = | fused | fused |
| `ntz_ns` |  |  |  |  |  |  |  |  | fused | fused | fused |  |  | fused | fused | fused |
| `ltz_ns` |  |  |  |  |  |  |  |  | fused | fused | fused |  |  | fused | fused | fused |


* `bool` to `dec` (select), 2 of 6 forms; declined: BOOLEAN to DECIMAL precision 19 to 38
* `bigint` to `dec` (scale up), 5 of 6 forms; declined: BIGINT to DECIMAL precision 19 to 38
* `float` to `dec` (shortest digits), 2 of 6 forms; declined: FLOAT to DECIMAL precision 19 to 38
* `double` to `dec` (shortest digits), 2 of 6 forms; declined: DOUBLE to DECIMAL precision 19 to 38
* `dec` to `bool` (test), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to BOOLEAN
* `dec` to `byte` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to TINYINT
* `dec` to `short` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to SMALLINT
* `dec` to `int` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to INT
* `dec` to `bigint` (truncation), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to BIGINT
* `dec` to `float` (rounding), 1 of 6 forms; declined: DECIMAL to precision 18 to FLOAT; DECIMAL precision 19 to 38 to FLOAT
* `dec` to `double` (rounding), 2 of 6 forms; declined: DECIMAL precision 19 to 38 to DOUBLE
* `dec` to `dec` (rescale), 16 of 30 forms; declined: DECIMAL precision 19 to 38 to DECIMAL to precision 18; DECIMAL precision 19 to 38 to DECIMAL precision 19 to 38
* `dec` to `ym` (rescale), 6 of 18 forms; declined: DECIMAL precision 19 to 38 to INTERVAL YEAR; DECIMAL precision 19 to 38 to INTERVAL YEAR TO MONTH; DECIMAL precision 19 to 38 to INTERVAL MONTH
* `dec` to `dt` (rescale), 20 of 60 forms; declined: DECIMAL precision 19 to 38 to INTERVAL DAY; DECIMAL precision 19 to 38 to INTERVAL DAY TO HOUR; DECIMAL precision 19 to 38 to INTERVAL DAY TO MINUTE; DECIMAL precision 19 to 38 to INTERVAL DAY TO SECOND; DECIMAL precision 19 to 38 to INTERVAL HOUR; DECIMAL precision 19 to 38 to INTERVAL HOUR TO MINUTE; DECIMAL precision 19 to 38 to INTERVAL HOUR TO SECOND; DECIMAL precision 19 to 38 to INTERVAL MINUTE; DECIMAL precision 19 to 38 to INTERVAL MINUTE TO SECOND; DECIMAL precision 19 to 38 to INTERVAL SECOND
* `dec` to `ltz` (scale up), 5 of 6 forms; declined: DECIMAL precision 19 to 38 to TIMESTAMP
* `dt` to `dec` (unit division), 48 of 60 forms; declined: INTERVAL DAY TO SECOND to DECIMAL precision 19 to 38; INTERVAL HOUR TO SECOND to DECIMAL precision 19 to 38; INTERVAL MINUTE TO SECOND to DECIMAL precision 19 to 38; INTERVAL SECOND to DECIMAL precision 19 to 38


</details>
<!-- END generated support table -->

### Timestamps in the session time zone

A `TIMESTAMP` is an instant, and Spark reads a field of it in the session time zone
(`spark.sql.session.timeZone`). `hour`, `minute` and `second` of a `TIMESTAMP` column, and its cast
to `DATE`, fuse in every zone (VARKA-657). The kernel turns the instant into the zone's local time
and goes on as it does for a `TIMESTAMP_NTZ`:

* Under UTC, in any spelling, the local time is the instant, and the kernel is the
  `TIMESTAMP_NTZ` one.
* Under a fixed offset, such as `+01:00` or `Etc/GMT+5`, it is one sum. `hour`, `minute` and
  `second` read it up to whole days, so that no instant is too near an end of a long.
* In a zone whose offset changes, such as `America/Los_Angeles`, the offsets come with each batch.
  Before the kernel runs, one pass over the column finds the least and the greatest instant, and the
  offset at the first of them and the changes up to the second are handed to the kernel. The kernel's
  class does not hold the zone, so sessions in different zones share it.
  Over the Arrow cache there is no pass: the cached batch's statistics hold the two instants.

A kernel follows a fixed number of changes, none, two or eight, and each batch runs on the least of
them that covers the changes it spans. A batch that spans more, such as ten years in no order, runs
on a fourth kernel, which looks each instant's offset up in a table of the zone from 1900 to 2100
(VARKA-686), and that of each local time in another table (VARKA-693). The node counts the batches
of each in `numZoneFormBatches[<form>]`. A task that meets every range looks up a class for each, so
`numVarkaCacheHits` and `numVarkaCacheMisses` can count four for one kernel.

The casts of a `TIMESTAMP` to `TIMESTAMP_NTZ` and to `TIME` fuse as the fields do: the first is the
local time itself, and the second its time of day, cut to the precision of the `TIME`.

The cast of a `TIMESTAMP_NTZ` column to `TIMESTAMP` fuses too (VARKA-690). It goes the other way: a
kernel takes the offset away from the local time, and the range of a batch is of local times. A
time that the clocks repeated is the earlier of its two instants, and one that they skipped moves
later by the length of the gap, as Spark has it.

The cast of a `DATE` column to `TIMESTAMP` is the instant at which the day begins in the zone. It is
the same kernel over the day's midnight, but for a midnight that the clocks skipped, which becomes
the end of the gap.

A `TIMESTAMP` plus or minus a day-time interval, a literal or a column, fuses. The whole days of the
interval are calendar days in the zone: `ts + INTERVAL '1' DAY` has the same local time a day later,
so it is 23 or 25 hours on across a change. A result that the clocks repeated keeps the offset `ts`
had, and one that they skipped moves later by the length of the gap. The rest of the interval is
added after. `timestampadd` fuses too: a count of days or weeks is of calendar days, and one of a
shorter unit is added to the instant and reads no zone.

A year-month interval, a literal or a column, and `timestampadd` by months, quarters or years move
the date in the zone by calendar months, held to the end of a shorter month, and keep the time of
day. The result becomes an instant by the same rules. A batch with a count outside -24576 to 24564
months goes to the row engine.

A batch of a sum with a column spans the changes from the least instant plus the least interval to
the greatest plus the greatest. Over a year of rows in a zone with two changes a year, intervals
within about 500 days either way stay within eight changes. A batch with longer ones reads the
zone's tables where they can serve it; the list below says where they cannot.

The difference of two `TIMESTAMP`s and `timestampdiff` are between the local times, so a day in
which the clocks move is one day. By months, quarters or years `timestampdiff` counts the months
whose day and time of day are reached: from 31 January at 10:00 to 1 March at 9:00 there is none. A batch with
a start outside the days of the calendar fields goes to the row engine, and so does one where the
start plus the whole days between the two is outside them.

`from_utc_timestamp` and `to_utc_timestamp` of a `TIMESTAMP` fuse for a time zone given as a
literal. They are the same two conversions in that zone, and do not read the session's: the first
adds the offset to the instant, and the second takes it away from the value read as a local time,
with the rules of the cast of a `TIMESTAMP_NTZ` for a time that the clocks repeated or skipped.

`convert_timezone` fuses for two time zones given as literals. Of a `TIMESTAMP_NTZ` it is both
conversions, one after the other: the instant of the local time in the first zone, by the same
rules, and the local time of that instant in the second. With two arguments the first zone is the
session's. Between equal zones it still moves a time that the clocks skipped. A batch follows as
many changes in each zone as any other. Those of the second zone are counted from 18 hours before
the batch's least local time to 18 hours after its greatest, where the first zone's offset changes.
Of a `TIMESTAMP` it is the same over the local time in the session time zone, to which Spark casts
the operand first.

`date_trunc` of a `TIMESTAMP` fuses for a unit given as a literal. The offset of every zone is whole
seconds, so a cut to a second or finer reads no zone. A longer unit cuts the local time, which then
becomes an instant again. A cut time that the clocks repeated keeps the offset the row had. For a
midnight that they skipped, `DAY` moves later by the length of the gap, and `WEEK`, `MONTH`,
`QUARTER` and `YEAR` give the end of the gap.

`extract(SECOND FROM ts)` of a `TIMESTAMP` fuses, a `DECIMAL(8, 6)` of the second and its fraction
on the local clock. So does that of a `TIMESTAMP_NTZ`, which reads no zone. Both are the row
engine's on the x86 hosts that the list below names.

`time_bucket` of a `TIMESTAMP` by a day-time width under a day fuses in every zone: its buckets are
counted from the origin's instant, so no zone is read. By whole days they are
calendar days on the clock of the zone, and a bucket whose start the clocks repeated has the
origin's offset there. A kernel finds the bucket and the two beside it, so a batch follows as many
changes of offset as any other, counted from about two buckets before its values to one after them.
By a year-month width it fuses too: a bucket starts at the origin moved by whole months on the clock
of the zone, its day held to the end of the month it lands in.

`make_timestamp` of a date and a time fuses, and so do `make_timestamp_ltz` and the `try_` forms of
the two. The kernel makes the local time that `make_timestamp_ntz` does, and the instant of it as
the cast of a `TIMESTAMP_NTZ` has it, in the session time zone or in one given as a literal. The
form of a date alone is of its midnight, and one that the clocks skipped moves later by the length
of the gap, where the cast of the `DATE` gives the end of the gap. The cast of a `TIME` to
`TIMESTAMP` is the same with the query's current date. Of a date and a time, the `try_` forms raise
as the plain ones do where the result is out of range, as in Spark.

All of them, and `make_timestamp_ntz` with its `try_` form, also fuse over a year, a month, a day,
an hour, a minute and seconds, with any of these a column, and 60 seconds are the start of the next
minute. A field out of its range gives a null in the `try_` forms and outside ANSI mode, in the
kernel; in ANSI mode its batch goes to the row engine, which raises. A batch with a year outside
-12799 to 33133 goes to the row engine in every mode. In a time zone whose offset changes, a batch
is taken for the whole of its years, from the least to the greatest, when the changes it holds are
counted.

Each executor reads the time zone rules of its own JVM, as the row engine does there.

What goes to the row engine:

* A batch that spans more than eight changes of offset, about four years of a zone with daylight
  saving time, if the tables cannot serve it: an instant or a local time that its kernel reads is
  before 1900 or from 2100 on, or the host compiles no gather, as an Arm host without SVE. The local
  time of a sum is known to 18 hours either way, so its years start that much later and end that
  much earlier. An x86 host whose 64-bit vectors have two lanes has no table either. Most zones with daylight saving time change twice in a calendar year; some
  have had years with more. A batch that holds a change and spans more than a long of microseconds,
  about 292,000 years, goes there too, and a batch with an instant within 18 hours of the ends of
  the range of a long, or a local time within 36. All are counted under `batch-args`, and the last
  two under `value-range` where the offset is fixed; `hour`, `minute` and `second` fuse there for
  every instant. For `convert_timezone` the limits of 18 and of
  36 hours both hold, the first for the instant between its two zones.
* A batch with a local date before 1 March -12799 or after 15 August 33134, for `year(ts)` to
  `weekofyear(ts)`, `last_day(ts)`, `add_months(ts, n)`, `trunc(ts, fmt)` by a month or more and a
  `TIMESTAMP` plus months. They fuse, and are exact between those days only. `dayofweek(ts)`,
  `weekday(ts)`, `next_day(ts, day)` and `trunc(ts, 'WEEK')` have no such limit.
* A field of a computed timestamp whose computation holds a node with no range rule, in a zone
  whose offset changes. `EXPLAIN` names the node. A field or a cast over `greatest`, `least`,
  `IF`, `CASE` or a sum fuses.
* On a host whose 64-bit vectors have two lanes, an expression of more than 16 steps in a row that
  computes on dates and on timestamps, on doubles too or not; with wider vectors, one of more than
  32. `EXPLAIN` says that it exceeds the fused budget. Between the two limits are `months_between`;
  `timestampdiff` by months, quarters or years inside another expression, such as a comparison in a
  `WHERE`, or over a `DATE`; the date of `ts` plus or minus an interval column or months, and a
  field of that date; `hour`, `minute` and `second` of `ts` plus or minus months, inside another
  expression or under an offset such as `+01:00`; a field or the date of `date_trunc`, and
  `date_trunc` of a `DATE` column to `MINUTE`, `HOUR` or longer than `DAY`; a field or the date of
  `time_bucket` by whole days; and `time_bucket` by a year-month width. In a zone of one offset,
  UTC above all, some of them take fewer steps and fuse at two lanes too.
* `from_utc_timestamp`, `to_utc_timestamp` and `convert_timezone` whose time zone is a column. An id
  that names no zone goes there too, and raises Spark's error.
* `date_trunc` whose unit is a column, and one whose unit is null or names none, which is null in
  every row. To `MONTH`, `QUARTER` and `YEAR` a batch with a year outside -12799 to 33134 goes there, under `value-range`.
* The cast of a `TIMESTAMP` to a `TIME` of fewer than six digits, on an x86 host whose 64-bit
  vectors have two lanes, as that of a `TIMESTAMP_NTZ` does.
* `make_timestamp` and its forms with a time zone that is a column. Over a date that is not a
  literal, and over six fields, every form goes there in every zone on an x86 host whose 64-bit
  vectors have two lanes.
* `months_between` on a host whose 64-bit vectors have two lanes: it has more steps than a kernel that
  computes on dates, timestamps and doubles may have there. With wider vectors it fuses. In a
  session time zone of UTC, and with `roundOff` false, it has few enough steps for two lanes too, but
  goes to the row engine on an x86 host of such vectors without AVX512DQ. A `roundOff` that is a
  column or null goes there on every host.
* The cast to `TIMESTAMP` of a `DECIMAL` of 35 digits or more.
* A batch of `time_bucket` by a year-month width with a bucket more than about 2047 years from the
  origin.
* `time_bucket` of a `TIMESTAMP`, in a zone whose offset changes, by a day and a part of one, such
  as 30 hours, by whole days past 2^60 microseconds or from an origin past 2^61, and a batch with a
  value that is within four buckets and two days of an end of a long, or whose distance from the
  origin is. On an x86 host whose 64-bit vectors have two lanes, without AVX512DQ, also the widths
  that a `TIMESTAMP_NTZ` leaves to it there: one that divides a day, one of more than one whole
  day, and one of months from an origin with a time of day.
* The cast of a `DATE` to `TIMESTAMP`, a `TIMESTAMP` plus an interval column, a literal of a day or
  more or, by `timestampadd`, days or longer units, `date_trunc` to `MINUTE` or longer, and
  `time_bucket` by whole days or months, in a zone whose offset changes, on an x86 host whose
  64-bit vectors have two lanes: their kernels would be no faster there. Such a host leaves
  `date_trunc` to `DAY` to the row engine in every zone and, without AVX512DQ, from `MILLISECOND`
  to `HOUR` too.
* `extract(SECOND ...)` of a `TIMESTAMP` or a `TIMESTAMP_NTZ`, those of 7 to 9 digits too, on an x86
  host whose 64-bit vectors have two lanes, without AVX512DQ, in every zone. `hour`, `minute` and `second` fuse there.
* On an x86 host whose 64-bit vectors have two lanes, in a `SELECT` list, the expressions over dates,
  times and intervals whose kernels were timed slower than the row engine there:
  * a `YEAR TO MONTH` interval times or divided by a `DOUBLE` or `FLOAT`;
  * `-`, `signum` and `extract(SECOND ...)` of a day-time interval, and its cast to `INT` or
    `SMALLINT`;
  * the cast of a `BIGINT` to an interval, and of an `INT` to `INTERVAL DAY`;
  * the difference of two dates, and a date plus an `INTERVAL DAY` column or plus or minus a
    `BIGINT` cast to `INT`;
  * the cast of a `DATE` or a `TIME` to `TIMESTAMP_NTZ`, and `make_timestamp_ntz`;
  * `time_from_micros`, `time_from_millis`, a `TIME` plus an interval, `hour` of a `TIME` plus a
    number, and `time_to_millis` cast to `INT`;
  * over a `TIMESTAMP_NTZ`, minus a `YEAR TO MONTH` interval column, `timestampadd` of a count
    column by `YEAR` or `QUARTER`, or by `MONTH` where the count is no `INT`, and without AVX512DQ
    `time_bucket` by months, by a width that neither divides a day nor is whole days, and by a day
    from an origin with a time of day;
  * `timestampdiff` by `HOUR`, `MONTH`, `QUARTER` or `YEAR` between a `TIMESTAMP` column and a
    literal, in a zone whose offset changes.

  The JVM compiles no mask of two 64-bit lanes, and these kernels need one. An entry that also holds
  `ntz + dt`, `ntz - ntz2`, `timestampadd` by a week or a shorter unit, `time_trunc`, `time_diff` or
  `time_to_seconds` fuses, since the row engine is slower there. So does one that also reads the
  session time zone, but for `timestampdiff`. `EXPLAIN` gives the reason for each entry left out.
* On the same hosts, for the same reason:
  * `%`, `mod`, `pmod` and `try_mod` of two `DOUBLE` or `FLOAT` values, `factorial`, `asinh`,
    `acosh` and the logarithms;
  * `rint`; `round`, `bround` and `truncate` of a `DOUBLE` to a scale above 0; `round` and `bround`
    of a `BIGINT` to a scale from -1 to -11 or of -19;
  * with ANSI mode on, the cast of a `DOUBLE` to an integral type, of a `FLOAT` to `BIGINT`, and of
    a `BIGINT` to `TINYINT`, to `SMALLINT`, or to `INT` and then to `DOUBLE` or `FLOAT`;
  * the cast of a `DOUBLE` to `BOOLEAN` in a `SELECT` list, of a `BOOLEAN` to `BIGINT`, and of a
    comparison of 64-bit values to `BIGINT`, `DOUBLE` or `FLOAT`.
* A field in a zone whose rules Varka's own copy of them does not reproduce. No zone of the JDK's
  data is one.

`spark.sql.codegen.varka.family.zone.enabled` switches these kernels off.
`spark.sql.codegen.varka.emit.zoneStepMask` (internal) says whether the kernels that turn an instant
into a local time, or a local time into an instant, follow each change of offset with a vector mask.
Unset, they do, except on an x86 host whose 64-bit vectors have two lanes, where the JVM compiles no
such mask and a kernel without one is many times faster. The host is the driver's: its answer holds
for every executor of the query. Set to true on such a host, where
`spark.sql.codegen.varka.declineTwoLaneConditions` is not set to false, it also leaves a batch with
more than two changes to the row engine. The expressions that the list above leaves to the row
engine on such a host stay there with either value, and the answers are the same. The *128-bit
lanes* column below describes the kernels with a mask, also for these.

## Expression coverage

One row per expression the compiler fuses, in the spelling you would write it,
over the columns `sql/varka/coverage.json` lists with their types: `d` and `d2`
are dates, `i` an int, and `ymm`, `ymy` and `ym` year-month intervals of the
three unit ranges, and each other type has one or two columns of its own (`l` a
bigint, `x` a double, `ntz` a TIMESTAMP_NTZ, `d9` to `d38` decimals named by
their precision, and so on). The Overview above states the conditions in prose; this is the list to
scan when the question is simply whether an expression is covered.

Anything absent declines and runs on Spark's row engine. A decline is a normal
outcome, not an error: the entries that fuse still fuse, and the rest of the
projection is unaffected.

Two things are worth stating before the list, because they decide several
rows and are invisible in the spelling. Every comparison and null test fuses
over each of the fourteen types, a bare `IntegerType` column included (`i > 0`,
as `year(d) = 2021` does), over `DECIMAL` for the forms *What fuses, by type*
counts in part, and `IN` over every type but `BOOLEAN`. A null
test fuses over a predicate as well as over a column, as a filter and as the
condition of a CASE: `(d = d2) IS NULL` is the predicate's unknown rows, read
off the masks it already computes. Spark's default optimizer
(`NullDownPropagation`) first rewrites a null test over an ordered comparison
or a negation into null tests on its operands, so `(d < d2) IS NULL` reaches
Varka as `d IS NULL OR d2 IS NULL`; a test over an equality, a conjunction or
a disjunction reaches it as written. And a checked
year-month interval or `BIGINT` multiply fuses only where a bound proves it
cannot overflow, which is why those rows below are written over a calendar
field rather than over a plain column; a checked int `*` fuses over a plain
column with its check (VARKA-95).

The *Domain* column is filled for a row whose kernel can decline a batch: the
predicate, over the row's columns, inside which the kernel answers. Outside it
the batch goes to the row engine, which answers or raises exactly as Spark
would have; an empty cell means every input of the column types is answered.
Where the two evaluation modes differ the domain is ANSI's, the mode the table
is compiled under: the checked int arithmetic and `make_date`'s date check exist
only there, and the legacy mode wraps or nulls as Spark does with no guard. The
bounds are rendered from the constants the emitter reads, so a moved bound
regenerates the table rather than leaving it stale, and `VarkaCoverageSuite`
fails a row that carries a guard and names no domain, or names one and carries
no guard. `VarkaCoverageDifferentialSuite` runs each such row under its domain,
its negation and `IS NULL` (VARKA-279).

The table is generated, not written. `VarkaCoverageSuite` compiles every row
below through `VarkaExpressionCompiler` and fails if any of them declines, fails
if the compiler matches an expression class that no row exercises, and fails if
this file differs from what it renders. So a table claiming an expression the
engine does not have, and a table missing one the engine gained, are both build
failures. Regenerate it after adding a row with:

```
VARKA_COVERAGE_REGEN=true build/sbt 'catalyst/testOnly *VarkaCoverageSuite'
```

<!-- BEGIN generated coverage table -->
The *128-bit lanes* column is `sql/varka/width_audit.json`'s census on AMD Ryzen AI 9 HX PRO 370 w/ Radeon 890M at a forced 128-bit species: `vector` means C2 refused no Vector API call in the row's kernel there; `per-lane` names the constructions it had no lowering for, which then run as Java loops over the lanes (VARKA-153). It is this x86 JVM's table below its own width: the pool's aarch64 runner, whose native species is 128 bits, refuses nothing (`VARKA-153.md` 6).

The *Switches* column names the family switches that keep the row off Varka, each `<name>` the setting `spark.sql.codegen.varka.family.<name>.enabled` (Configuration): the families whose nodes the row's kernel holds, as the compiler records them for a failure's `families:` line. A row with none compiles to a bare column read, which no switch declines.

#### Day arithmetic

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `date_add(d, 3)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` | Spark raises DATETIME_OVERFLOW where the day leaves INT, in every mode (SPARK-59859); the column bound keeps a literal shift clear of it | vector |
| `date_add(d, i)` | `calendar` | `CAST(unix_date(d) AS BIGINT) + i BETWEEN -2147483648 AND 2147483647` | a column offset has no bound, so the sum is checked, and the batch that overflows declines | vector |
| `date_sub(d, 5)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `d + CAST(i AS INTERVAL DAY)` | `calendar`, `interval` | `i BETWEEN -106751991 AND 106751991 AND CAST(unix_date(d) AS BIGINT) + i BETWEEN -2147483648 AND 2147483647` | the day-interval spelling of a column offset; past the bound the cast itself throws in every mode, so the batch declines and the row engine raises | vector |
| `d + dtd` | `calendar`, `interval` | `CAST(unix_date(d) AS BIGINT) + extract(DAY FROM dtd) BETWEEN -2147483648 AND 2147483647` | a stored INTERVAL DAY column as the day offset, its microseconds divided by a day toward zero; where the moved day leaves INT Spark raises DATETIME_OVERFLOW in every mode, so the batch declines | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `date_add(d, CAST(l AS INT))` | `calendar`, `intArithmetic` | `l BETWEEN -2147483648 AND 2147483647 AND CAST(unix_date(d) AS BIGINT) + CAST(l AS DECIMAL(20, 0)) BETWEEN -2147483648 AND 2147483647` | a bigint offset, cast to int as the legacy type coercion does and as a query may write it: under ANSI a value outside the int raises, so the batch declines; elsewhere the cast wraps | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `date_sub(d, CAST(l AS INT))` | `calendar`, `intArithmetic` | `l BETWEEN -2147483648 AND 2147483647 AND CAST(unix_date(d) AS BIGINT) - CAST(l AS DECIMAL(20, 0)) BETWEEN -2147483648 AND 2147483647` | the subtraction of the same narrowed offset | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `datediff(d2, d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896 AND unix_date(d2) BETWEEN -719162 AND 2932896` | an int day count; Spark raises DATETIME_OVERFLOW where it leaves INT, in every mode (SPARK-60910), so the answer rests on the column bound and a batch past it declines | vector |
| `d2 - d` | `calendar` | `CAST(unix_date(d2) AS BIGINT) - unix_date(d) BETWEEN -106751991 AND 106751991` | a day-time interval in microseconds, not datediff's day count; Spark raises where the int day count overflows or its product overflows a long, in every mode, so the batch declines and the row engine raises. The legacy CalendarInterval result is not fused | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `unix_date(d)` | `calendar` |  |  | vector |
| `date_from_unix_date(unix_date(d))` | `calendar` |  |  | vector |

#### Calendar fields

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `year(d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `month(d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `day(d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `quarter(d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `dayofyear(d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `dayofweek(d)` | `calendar` |  |  | vector |
| `weekday(d)` | `calendar` |  |  | vector |
| `extract(DAYOFWEEK_ISO FROM d)` | `calendar` |  |  | vector |
| `weekofyear(d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `extract(YEAROFWEEK FROM d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `last_day(d)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `next_day(d, 'MONDAY')` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` | the day name must be a literal; a day past the bound goes to the row engine, which raises where the result leaves the DATE range (SPARK-60929) | vector |
| `make_date(2021, i, 1)` | `calendar` | `i BETWEEN 1 AND 12` | the month under ANSI: an invalid date declines the batch and the row engine raises; the legacy form answers null and declines nothing | vector |
| `trunc(d, 'YEAR')` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `trunc(d, 'MONTH')` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `trunc(d, 'QUARTER')` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `trunc(d, 'WEEK')` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` | next_day over d - 7, so as next_day (SPARK-60929) | vector |

#### Months and year-month intervals

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `add_months(d, 3)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `add_months(d, i)` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896 AND i BETWEEN -24576 AND 24564` | a column month count, inside the range the month arithmetic's magic divide is exact over | vector |
| `d + INTERVAL 3 MONTH` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `d + ym` | `calendar` | `unix_date(d) BETWEEN -719162 AND 2932896 AND ym BETWEEN INTERVAL '-2048-0' YEAR TO MONTH AND INTERVAL '2047-0' YEAR TO MONTH` | the interval's month count, under the same range | vector |
| `d - ym` | `calendar`, `interval` | `unix_date(d) BETWEEN -719162 AND 2932896 AND ym BETWEEN INTERVAL '-2047-0' YEAR TO MONTH AND INTERVAL '2048-0' YEAR TO MONTH` | the negated count under the range, so the bounds change sides | vector |
| `make_ym_interval(year(d), month(d))` | `calendar`, `interval` | `unix_date(d) BETWEEN -719162 AND 2932896` | `m + 12 * y`, two checked operations in every mode, neither of which bounded operands can overflow | vector |
| `make_ym_interval(year(d), month(d)) * 2` | `calendar`, `interval` | `unix_date(d) BETWEEN -719162 AND 2932896` | a checked multiply whose bounded operands take the check off | vector |
| `ym * 3` | `interval` | `ym BETWEEN INTERVAL '-59652323-6' YEAR TO MONTH AND INTERVAL '59652323-6' YEAR TO MONTH` | a stored interval column times an integral literal: the count is guarded to the ints whose product fits, exactly, and the multiply wraps; a column factor declines | vector |
| `make_ym_interval(i, i)` | `interval` | `i BETWEEN -165191049 AND 165191049` | over int columns a range guard on the years, inside which the product by twelve is exact, and a checked sum: a count past the int declines the batch in every mode, and the row engine raises | vector |
| `try_abs(ym)` | `interval` |  | NULL on the one count whose negation overflows, where `abs(ym)` declines the batch | vector |
| `try_negative(ym)` | `interval` |  | NULL on the least count in every mode | vector |
| `abs(ym)` | `interval` | `ym > INTERVAL '-178956970-8' YEAR TO MONTH` | interval arithmetic is exact in every mode: the one count whose negation overflows declines | vector |
| `ym - ymm` | `interval` | `CAST(ym AS BIGINT) - CAST(ymm AS BIGINT) BETWEEN -2147483648 AND 2147483647` | exact in every mode: a difference outside the month count's int declines | vector |
| `abs(ym - ymm)` | `interval` | `CAST(ym AS BIGINT) - CAST(ymm AS BIGINT) BETWEEN -2147483647 AND 2147483647` | the difference's check is taken by `abs`'s choice, so a row an enclosing CASE skips declines nothing | vector |
| `ym + ym` | `interval` | `CAST(ym AS BIGINT) + CAST(ym AS BIGINT) BETWEEN -2147483648 AND 2147483647` | the sum, exact in every mode as the difference is | vector |
| `try_add(ym, ym)` | `interval` |  | NULL where the sum leaves the month count's int, where `ym + ym` declines the batch | vector |
| `try_subtract(ym, ymm)` | `interval` |  | NULL where the difference leaves the month count's int | vector |
| `CAST(ymy AS INTERVAL MONTH)` | none |  |  | vector |
| `CAST(i AS INTERVAL MONTH)` | none |  | a relabel of the count; `CAST(i AS INTERVAL YEAR)` multiplies by twelve, checked | vector |
| `CAST(i AS INTERVAL YEAR)` | `interval` | `i BETWEEN -178956970 AND 178956970` | a multiply by twelve behind a range guard on the year count, which Spark checks in every mode: a count past it declines the batch under LEGACY and ANSI, where the row engine raises, and nulls the lane under try_cast; inside it the wrapping multiply is exact | vector |
| `CAST(ymm AS INT)` | none |  | a relabel of a MONTH-ended interval; a YEAR-ended one divides by twelve | vector |
| `CAST(ymy AS INT)` | `interval` |  | the whole years: `v / 12` over a count nothing bounds, the division `extract(YEAR FROM ym)` builds | vector |
| `CAST(ym AS INTERVAL YEAR)` | `interval` |  | narrowing to a YEAR-ended unit drops the months: `(v / 12) * 12`, a wrapping multiply that cannot overflow since the product is no larger than the count | vector |
| `ym / 12` | `interval` |  | a literal integral divisor rounds half away from zero (`IntMath.divide` HALF_UP): the truncated quotient, moved one step away from zero when the remainder reaches half the divisor, all on the int lane with no widening or guard | vector |
| `ym / -7` | `interval` |  | a negative divisor flips the direction the rounding moves, which a sign slip would show only here | vector |
| `ym / -1` | `interval` | `ym > INTERVAL '-178956970-8' YEAR TO MONTH` | the checked negation: Spark raises on the least count alone | vector |
| `extract(YEAR FROM ym)` | `interval` |  | a division by twelve over a month count nothing bounds, so the calendar's range-narrowed magic cannot serve it; a multiply-high through 64-bit lanes does | vector |
| `extract(YEAR FROM ym) - 1` | `interval`, `intArithmetic` | `extract(YEAR FROM ym) > -2147483648` | the quotient feeding further int arithmetic, checked under ANSI; the check cannot fire, since the quotient is within +/-178956970 | vector |
| `extract(MONTH FROM ym)` | `interval` |  | `(months % 12).toByte`: the count less its truncating quotient by twelve times twelve, narrowed to the byte lane; a negative count keeps a negative remainder | vector |

#### Day-time interval arithmetic

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `dt + dt2` | `interval` | `if(dt IS NULL OR dt2 IS NULL, NULL, try_add(dt, dt2) IS NOT NULL)` | a sum past the long raises in every mode, so its batch declines and the row engine raises | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `dt - dt2` | `interval` | `if(dt IS NULL OR dt2 IS NULL, NULL, try_subtract(dt, dt2) IS NOT NULL)` | the difference, exact in every mode as the sum is | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_add(dt, dt2)` | `interval` |  | NULL where the sum leaves the long, where `dt + dt2` declines the batch | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_subtract(dt, dt2)` | `interval` |  | NULL where the difference leaves the long | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_multiply(dt, 3)` | `interval` |  | the guard of `dt * 3`, exactly multiplyExact's domain, nulls its lane; a fraction whose guard is wider than Spark's error stays on the row path | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_divide(dt, 24)` | `interval` |  | a division by 24 cannot raise, so the kernel is `dt / 24`'s; a literal zero stays on the row path | not emitted: a day-time interval divided by a literal whose reciprocal in lowest terms has a denominator that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused quotient divides by a long constant twice, and that form ran slower than the row path there (VARKA-710) |
| `-dt` | `interval` | `dt <> INTERVAL '-106751991 04:00:54.775808' DAY TO SECOND` | negateExact raises on the least interval alone | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `try_abs(dt)` | `interval` |  | NULL on the least interval, where `abs(dt)` declines the batch | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_negative(dt)` | `interval` |  | NULL on the least interval | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `abs(dt)` | `interval` | `dt <> INTERVAL '-106751991 04:00:54.775808' DAY TO SECOND` | the checked negation under a blend; Spark raises on the least interval in every mode, with ARITHMETIC_OVERFLOW rather than the interval condition | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `dt + INTERVAL '1' DAY` | `interval` | `if(dt IS NULL, NULL, try_add(dt, INTERVAL '1' DAY) IS NOT NULL)` | the literal, cast to the column's unit and folded, takes a slot in the long lane's table | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `dt * 3` | `interval` | `if(dt IS NULL, NULL, try_multiply(dt, 3) IS NOT NULL)` | multiplyExact in every mode, a bare ArithmeticException on overflow: the operand is guarded to the longs whose product fits, exactly, and the multiply wraps; a column factor declines | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `-2 * dt` | `interval` | `if(dt IS NULL, NULL, try_multiply(-2, dt) IS NOT NULL)` | the factor on the left is the same node; a negative factor swaps the guard's ends, which are not symmetric | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `dt / 24` | `interval` |  | LongMath.divide HALF_UP by a divisor of a day: the floor quotient by a day and its remainder in [0, D), biased by half the divisor (one less for a negative value and an even divisor), give the quotient by 24 exactly over every long | not emitted: a day-time interval divided by a literal whose reciprocal in lowest terms has a denominator that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused quotient divides by a long constant twice, and that form ran slower than the row path there (VARKA-710) |
| `dt / 7` | `interval` | `dt BETWEEN INTERVAL '-52124 23:53:47.370492' DAY TO SECOND AND INTERVAL '52124 23:53:47.370492' DAY TO SECOND` | a divisor that does not divide a day: half of it, with the interval's sign, added to the interval, and one truncating division, exact under a guard near 2^52 | not emitted: a BIGINT division by a literal that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused form guards the dividend's range with a long-lane mask, or converts it without AVX512DQ, which C2 does not lower there, and the guarded form in a day-time interval's cast to BIGINT ran slower than the row path there (VARKA-729) |
| `dt div INTERVAL '1' MINUTE` | `interval` | `dt BETWEEN INTERVAL '-52124 23:53:47.370495' DAY TO SECOND AND INTERVAL '52124 23:53:47.370495' DAY TO SECOND` | the BIGINT division of the two counts by a literal | not emitted: a BIGINT division by a literal that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused form guards the dividend's range with a long-lane mask, or converts it without AVX512DQ, which C2 does not lower there, and the guarded form in a day-time interval's cast to BIGINT ran slower than the row path there (VARKA-729) |
| `ym div ymm` | `interval` | `CASE WHEN ym IS NOT NULL THEN ymm <> INTERVAL '0' MONTH END` | the int quotient of the two counts, widened; -2147483648 div -1 wraps at the int, as Spark's does | not emitted: an ANSI integral division in a kernel driven at a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its zero test's mask joins the drive lane's long masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `dt * 1.5` | `interval` | `if(dt IS NULL, NULL, try_multiply(dt, 3) IS NOT NULL)` | Spark's Decimal product, HALF_UP(3x / 2): the operand guarded to the longs whose product by 3 fits, then the day split by 2; the guard declines some lanes Spark answers, which the row engine then does | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `dt / 1.5` | `interval` | `if(dt IS NULL, NULL, try_multiply(dt, 2) IS NOT NULL)` | HALF_UP(2x / 3), the quotient by a decimal at least one in magnitude, which cannot raise | not emitted: a day-time interval divided by a literal whose reciprocal in lowest terms has a denominator that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused quotient divides by a long constant twice, and that form ran slower than the row path there (VARKA-710) |
| `dt / 0.5` | `interval` | `if(dt IS NULL, NULL, try_multiply(dt, 2) IS NOT NULL)` | a decimal under one in magnitude: the quotient, here the product by 2, can leave the long, and that batch declines | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `dt / -1` | `interval` | `dt <> INTERVAL '-106751991 04:00:54.775808' DAY TO SECOND` | the checked negation: Spark raises on the least interval alone | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(DAY FROM dt)` | `interval` |  | Java's truncating division by a day, exact over every long and never raising; `d + dt` and `d - dt` over a stored `INTERVAL DAY` column read it as the date's day offset | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(HOUR FROM dt)` | `interval` |  | `((micros % DAY) / HOUR).toByte`: Java's remainder, which keeps a negative interval's sign, and a truncating quotient, narrowed to the byte lane | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(MINUTE FROM dt)` | `interval` |  | `((micros % HOUR) / MINUTE).toByte`, the same form one unit down | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(SECOND FROM dt)` | `interval` |  | `micros % MINUTE`, the unscaled value of its DECIMAL(8, 6) | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `CAST(dt AS INTERVAL DAY)` | `time` |  | `micros - micros % DAY`, the whole days, toward zero, exact over every long; Spark raises in no mode | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(dt AS INTERVAL HOUR)` | `time` |  | the whole days, then the whole hours of the rest, which is under a day | not emitted: a day-time interval cast to an HOUR or MINUTE end field, on an x86 host whose 64-bit species have two lanes or fewer: the fused form divides by a long constant twice, as a day-time interval divided by a literal does, whose fused form ran slower than the row path there (VARKA-710) |
| `CAST(dt AS INTERVAL MINUTE)` | `time` |  | the same form one unit down | not emitted: a day-time interval cast to an HOUR or MINUTE end field, on an x86 host whose 64-bit species have two lanes or fewer: the fused form divides by a long constant twice, as a day-time interval divided by a literal does, whose fused form ran slower than the row path there (VARKA-710) |
| `make_dt_interval(i, i, i)` | `interval` | `i BETWEEN -102413635 AND 102413635` | the days, the hours and the minutes in microseconds, summed in Spark's order: the days are guarded to the ints whose product fits and each sum is checked, so a batch Spark raises on declines | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `make_dt_interval(0, i, 0, d9)` | `interval` |  | the seconds are their DECIMAL(18, 6)'s unscaled value; no hours beside no days leave the long, so nothing is checked | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### Integer arithmetic

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `i + 1` | `intArithmetic` | `i < 2147483647` | checked under ANSI; the legacy mode wraps as Spark does and declines nothing | vector |
| `i - 1` | `intArithmetic` | `i > -2147483648` | checked under ANSI | vector |
| `year(d) * 2` | `calendar`, `intArithmetic` | `unix_date(d) BETWEEN -719162 AND 2932896` | a multiply is checked, and bounded operands take the check off | vector |
| `i * 3` | `intArithmetic` | `if(i IS NULL, NULL, try_multiply(i, 3) IS NOT NULL)` | the checked multiply over an unbounded column (VARKA-95): the product's high word, from long lanes, against the low word's sign; an overflowing lane declines its batch under ANSI | vector |
| `i * i` | `intArithmetic` | `if(i IS NULL, NULL, try_multiply(i, i) IS NOT NULL)` | two columns, the same test | vector |
| `try_multiply(i, i)` | `intArithmetic` |  | an overflowing lane is null, so the kernel declines nothing | vector |
| `datediff(d2, d) * i` | `calendar`, `intArithmetic` | `unix_date(d) BETWEEN -719162 AND 2932896 AND unix_date(d2) BETWEEN -719162 AND 2932896 AND (if(d IS NULL OR d2 IS NULL OR i IS NULL, NULL, try_multiply(datediff(d2, d), i) IS NOT NULL))` | a bounded day count by an unbounded column keeps the check | vector |
| `-i` | `intArithmetic` | `i > -2147483648` | checked under ANSI | vector |
| `try_abs(i)` | `intArithmetic` |  | NULL on `Int.MinValue`, the one input whose absolute value overflows, in every mode; the kernel declines nothing | vector |
| `try_negative(i)` | `intArithmetic` |  | NULL on `Int.MinValue` in every mode | vector |
| `abs(i)` | `intArithmetic` | `i > -2147483648` | `abs(Int.MinValue)` is out of range, and wraps back to itself in the legacy mode | vector |
| `try_add(i, 1)` | `intArithmetic` |  | an overflowing lane is null, so the kernel declines nothing | vector |
| `try_subtract(i, 1)` | `intArithmetic` |  | an overflowing lane is null | vector |
| `year(d) + i` | `calendar`, `intArithmetic` | `unix_date(d) BETWEEN -719162 AND 2932896 AND i <= 2147483647 - year(d)` | checked under ANSI; the lower bound is out of reach, since a year is at least 1 | vector |

#### Narrow arithmetic

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `y1 + y2` | `intArithmetic` | `CAST(y1 AS INT) + CAST(y2 AS INT) BETWEEN -128 AND 127` | addition at the byte's own width (VARKA-330): checked under ANSI, wrapping under the legacy mode as Spark does; the domain is the exact sum in the int lane | vector |
| `y1 - y2` | `intArithmetic` | `CAST(y1 AS INT) - CAST(y2 AS INT) BETWEEN -128 AND 127` | checked subtraction at the byte's width | vector |
| `y1 * y2` | `intArithmetic` | `CAST(y1 AS INT) * CAST(y2 AS INT) BETWEEN -128 AND 127` | a byte multiply wraps natively and is widened to int for its check | vector |
| `-y1` | `intArithmetic` | `y1 > -128` | negation raises on -128 only | vector |
| `try_abs(y1)` | `intArithmetic` |  | NULL on -128, the lane's minimum, in every mode | vector |
| `try_negative(y1)` | `intArithmetic` |  | NULL on -128 in every mode | vector |
| `abs(y1)` | `intArithmetic` | `y1 > -128` | `abs(-128Y)` is out of range, and wraps back to -128 in the legacy mode | vector |
| `try_add(y1, y2)` | `intArithmetic` |  | an overflowing lane is null, so the kernel declines nothing | vector |
| `try_subtract(y1, y2)` | `intArithmetic` |  | an overflowing lane is null | vector |
| `try_multiply(y1, y2)` | `intArithmetic` |  | an overflowing lane is null | vector |
| `s1 + s2` | `intArithmetic` | `CAST(s1 AS INT) + CAST(s2 AS INT) BETWEEN -32768 AND 32767` | addition at the short's own width, the SMALLINT twin of `y1 + y2` | vector |
| `s1 - s2` | `intArithmetic` | `CAST(s1 AS INT) - CAST(s2 AS INT) BETWEEN -32768 AND 32767` | checked subtraction at the short's width | vector |
| `s1 * s2` | `intArithmetic` | `CAST(s1 AS INT) * CAST(s2 AS INT) BETWEEN -32768 AND 32767` | a short multiply wraps natively and is widened to int for its check | vector |
| `-s1` | `intArithmetic` | `s1 > -32768` | negation raises on -32768 only | vector |
| `try_abs(s1)` | `intArithmetic` |  | NULL on -32768 in every mode | vector |
| `try_negative(s1)` | `intArithmetic` |  | NULL on -32768 in every mode | vector |
| `abs(s1)` | `intArithmetic` | `s1 > -32768` | `abs(-32768S)` is out of range, and wraps back in the legacy mode | vector |
| `try_add(s1, s2)` | `intArithmetic` |  | an overflowing lane is null | vector |
| `try_subtract(s1, s2)` | `intArithmetic` |  | an overflowing lane is null | vector |
| `try_multiply(s1, s2)` | `intArithmetic` |  | an overflowing lane is null | vector |

#### Bigint arithmetic

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `l + l2` | `intArithmetic` | `if(l IS NULL OR l2 IS NULL, NULL, try_add(l, l2) IS NOT NULL)` | checked under ANSI at 64 bits; the legacy mode wraps as Spark does | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `l - l2` | `intArithmetic` | `if(l IS NULL OR l2 IS NULL, NULL, try_subtract(l, l2) IS NOT NULL)` | checked subtraction at 64 bits | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `l + 1` | `intArithmetic` | `l < 9223372036854775807` | a literal does not bound a bigint column, so the check stays | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `CAST(i * i AS BIGINT) + l` | `intArithmetic` | `if(i IS NULL OR l IS NULL, NULL, try_add(CAST(try_multiply(i, i) AS BIGINT), l) IS NOT NULL)` | the checked int multiply in a kernel driven at the long lane, which computes one part of the product's high word (VARKA-95) | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `CAST(i AS BIGINT) * 1000L` | `intArithmetic` |  | a widened int times a literal cannot leave the long, so the multiply fuses with no check; `l * 3` over a bigint column declines | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `-l` | `intArithmetic` | `l > -9223372036854775808` | negation raises on Long.MinValue only | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_abs(l)` | `intArithmetic` |  | NULL on `Long.MinValue` in every mode | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_negative(l)` | `intArithmetic` |  | NULL on `Long.MinValue` in every mode | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `abs(l)` | `intArithmetic` | `l > -9223372036854775808` | `abs(Long.MinValue)` is out of range, and wraps back to itself in the legacy mode | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_add(l, l2)` | `intArithmetic` |  | an overflowing lane is null, so the kernel declines nothing | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `try_subtract(l, l2)` | `intArithmetic` |  | an overflowing lane is null | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |

#### Bitwise and shifts

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `i & 255` | `intArithmetic` |  |  | vector |
| `i \| 4096` | `intArithmetic` |  |  | vector |
| `i ^ 21845` | `intArithmetic` |  |  | vector |
| `~i` | `intArithmetic` |  |  | vector |
| `i << 3` | `intArithmetic` |  | the count is masked to its low five bits as Java's `<<` does, so `i << 33` is `i << 1` | vector |
| `shiftright(i, i)` | `intArithmetic` |  | a column count, masked the same way | vector |
| `i >>> 28` | `intArithmetic` |  |  | vector |
| `bit_count(i)` | `intArithmetic` |  | the bits of the value widened to a bigint, so a negative int counts its 32 high bits as well | vector |
| `l & l2` | `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `l \| 5000000000` | `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `l ^ l2` | `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `~l` | `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `l << 3` | `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `shiftleft(l, i)` | `intArithmetic` |  | a column count is widened to the long lane and masked to its low six bits as Java's `<<` does, so a count of 64 or -1 is as in the row engine | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `shiftright(l, i ^ 5)` | `intArithmetic` |  | the count may be any int expression | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `l >> 40` | `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `shiftrightunsigned(l, 63)` | `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `bit_count(l)` | `intArithmetic` |  | a count computed in the long lane and narrowed to the int Spark types it as | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `bit_count(l) + 1` | `intArithmetic` |  | the narrowed count feeding int arithmetic; the sum cannot overflow, the count being at most 64 | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `bitmap_bucket_number(l)` | `intArithmetic` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `bitmap_bit_position(l)` | `intArithmetic` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `bit_get(i, 3)` | `intArithmetic` |  | a TINYINT result, the bit shifted down, masked and narrowed; a literal position past the width declines, since Spark raises on every row with a valid target | vector |
| `bit_get(i, i)` | `intArithmetic` | `i BETWEEN 0 AND 31` | a position column is guarded by the width, which declines the batch Spark raises BIT_POSITION_RANGE on | vector |
| `getbit(l, 63)` | `intArithmetic` |  | the alias, at the long lane | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `bit_get(l, i)` | `intArithmetic` | `i BETWEEN 0 AND 63` | the guarded position widened to the long lane | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `bit_count(b)` | `intArithmetic` |  | 1 or 0, and null where the boolean is: the condition's value | vector |

#### Choice and nulls

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `if(d < d2, d, d2)` | `predicate`, `condition` |  |  | vector |
| `CASE WHEN d < d2 THEN d ELSE d2 END` | `predicate`, `condition` |  |  | vector |
| `CASE WHEN (d < d2) IS NULL THEN d2 ELSE d END` | `predicate`, `condition` |  | a condition on whether a comparison is unknown (VARKA-334); a default session's NullDownPropagation pushes the test onto the columns, so this form reaches Varka as written only with that rule excluded | vector |
| `CASE WHEN (d < d2) IS NULL THEN d WHEN d < d2 THEN d2 ELSE d END` | `predicate`, `condition` |  | one comparison under its null test and as a condition of its own, lowered once; a default session's NullDownPropagation pushes the test onto the columns, so this form reaches Varka as written only with that rule excluded | vector |
| `CASE WHEN (d = d2) IS NULL THEN d2 ELSE d END` | `predicate`, `condition` |  | the optimizer leaves an equality under its null test, so a default session reaches this form | vector |
| `CASE WHEN (d < d2) IS TRUE THEN d ELSE d2 END` | `predicate`, `condition` |  | IS TRUE parses to a null-safe equality with true, which fuses as the predicate and its own validity (VARKA-336) | vector |
| `coalesce(d, d2)` | `condition` |  |  | vector |
| `greatest(d, d2)` | `intArithmetic` |  |  | vector |
| `least(d, d2)` | `intArithmetic` |  |  | vector |
| `if(ym IS NULL, INTERVAL '1-2' YEAR TO MONTH, ym)` | `predicate`, `condition` |  |  | vector |
| `CASE WHEN ym IS NULL THEN INTERVAL '1-2' YEAR TO MONTH ELSE ym END` | `predicate`, `condition` |  |  | vector |
| `coalesce(ym, INTERVAL '1-2' YEAR TO MONTH)` | `condition` |  |  | vector |
| `greatest(ym, INTERVAL '1-2' YEAR TO MONTH)` | `intArithmetic` |  |  | vector |
| `least(ym, INTERVAL '-1-2' YEAR TO MONTH)` | `intArithmetic` |  |  | vector |

#### Predicates

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d IS NULL` | `predicate` |  |  | vector |
| `d IS NOT NULL` | `predicate` |  |  | vector |
| `d = d2` | `predicate` |  |  | vector |
| `d < d2` | `predicate` |  |  | vector |
| `d <= d2` | `predicate` |  |  | vector |
| `d > d2` | `predicate` |  |  | vector |
| `d >= d2` | `predicate` |  |  | vector |
| `year(d) = 2021` | `calendar`, `predicate` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `NOT (d = d2)` | `predicate` |  |  | vector |
| `d IN (DATE '2021-01-01', DATE '2021-06-01')` | `predicate` |  | up to 16 literals | vector |
| `year(d) = 2021 AND i > 0` | `calendar`, `predicate` | `unix_date(d) BETWEEN -719162 AND 2932896` | every conjunct of an AND fuses or the predicate is not in this table; the int column compares in the kernel rather than leaving a residual row filter (VARKA-122) | vector |
| `i > 0` | `predicate` |  | a bare int column compares in the kernel (VARKA-122) | vector |
| `i IS NOT NULL` | `predicate` |  | the same column's validity word, which the optimizer infers beside `i > 0` | vector |
| `i = 5` | `predicate` |  |  | vector |
| `month(d) > i` | `calendar`, `predicate` | `unix_date(d) BETWEEN -719162 AND 2932896` | an int column against a fused int field | vector |
| `year(d) = 2021 OR month(d) = 3` | `calendar`, `predicate` | `unix_date(d) BETWEEN -719162 AND 2932896` |  | vector |
| `(d < d2) IS NULL` | `predicate` |  | the unknown partition of a comparison, read off the masks it computes (VARKA-334); a default session's NullDownPropagation pushes the test onto the columns, so this form reaches Varka as written only with that rule excluded | vector |
| `(d < d2) IS NOT NULL` | `predicate` |  | the comparison known, true or false; a default session's NullDownPropagation pushes the test onto the columns, so this form reaches Varka as written only with that rule excluded | vector |
| `(d = d2) IS NOT NULL` | `predicate` |  | the optimizer leaves an equality under its null test, so a default session reaches this form | vector |
| `(year(d) = 2021 AND i > 0) IS NULL` | `calendar`, `predicate` | `unix_date(d) BETWEEN -719162 AND 2932896` | whether a conjunction is known depends on its operands' values, so the calendar field under it keeps its guard | vector |
| `(d < d2 OR i = 5) IS NOT NULL` | `predicate` |  | a disjunction is not null-intolerant, so a default session reaches this form | vector |
| `(NOT (d = d2)) IS NULL` | `predicate` |  | a negation's masks are its child's, swapped; a default session drops the negation and keeps the equality under the test | vector |
| `(d < d2) IS NULL OR d < d2` | `predicate` |  | one comparison under its null test and beside it: the rows where it is not false; a default session's NullDownPropagation pushes the test onto the columns, so this form reaches Varka as written only with that rule excluded | vector |
| `d <=> d2` | `predicate` |  | two nulls are equal and a null is not equal to a value: a condition that is never unknown | vector |
| `i <=> 5` | `predicate` |  | an int column against an int literal | vector |
| `ym <=> INTERVAL '1-2' YEAR TO MONTH` | `predicate` |  |  | vector |
| `NOT (d <=> d2)` | `predicate` |  | a total condition under a negation | vector |
| `d <=> d2 OR i = 5` | `predicate` |  | beside a three-valued condition, which it never makes unknown | vector |
| `equal_null(d, d2)` | `predicate` |  | the function form, a replacement of the operator | vector |
| `year(d) <=> month(d2)` | `calendar`, `predicate` | `unix_date(d) BETWEEN -719162 AND 2932896 AND unix_date(d2) BETWEEN -719162 AND 2932896` | computed operands: a calendar field's validity is read after its value walk | vector |
| `coalesce(d, d2) <=> d` | `predicate`, `condition` |  | an operand with a validity word of its own (it is null only where both are), so the known-true mask is not a subset of the validity the operand comparison reads | vector |
| `greatest(d, d2) <=> d2` | `predicate`, `intArithmetic` |  | the same with a greatest, valid where either input is | vector |
| `if(i > 3, d, d2) <=> d` | `predicate`, `condition` |  | a choice as an operand: the validity follows the branch | vector |
| `(d < d2) IS TRUE` | `predicate` |  | the predicate and its own validity: true where the comparison is true, false where it is false or unknown | vector |
| `(d < d2) IS NOT FALSE` | `predicate` |  | the negation of IS FALSE, which is the predicate negated and then tested for validity | vector |
| `(d < d2) IS NOT TRUE` | `predicate` |  | the negation of IS TRUE: false exactly where the comparison is true | vector |
| `(d < d2) IS FALSE` | `predicate` |  | the same composition over the negated comparison | vector |
| `d IS DISTINCT FROM d2` | `predicate` |  | parses to the negation of a null-safe equality | vector |
| `(year(d) = 2021 AND i > 0) IS TRUE` | `calendar`, `predicate` | `unix_date(d) BETWEEN -719162 AND 2932896` | a calendar field under a conjunction tested for validity keeps its guard | vector |
| `d IN (11 to 16 date literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | vector |
| `i < 7` | `predicate` |  |  | vector |
| `i <= 7` | `predicate` |  |  | vector |
| `i >= 7` | `predicate` |  |  | vector |
| `i IS NULL` | `predicate` |  |  | vector |
| `i IN (3, 1, 12)` | `predicate` |  | an int IN, the same equality chain as a date's | vector |
| `i IN (11 to 16 int literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | vector |
| `ym = INTERVAL '1-2' YEAR TO MONTH` | `predicate` |  |  | vector |
| `ym < INTERVAL '1-2' YEAR TO MONTH` | `predicate` |  |  | vector |
| `ym <= INTERVAL '1-2' YEAR TO MONTH` | `predicate` |  |  | vector |
| `ym > INTERVAL '1-2' YEAR TO MONTH` | `predicate` |  |  | vector |
| `ym >= INTERVAL '1-2' YEAR TO MONTH` | `predicate` |  |  | vector |
| `ym IN (INTERVAL '1-2' YEAR TO MONTH, INTERVAL '-0-3' YEAR TO MONTH)` | `predicate` |  |  | vector |
| `ym IN (11 to 16 year-month literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | vector |
| `ym IS NULL` | `predicate` |  |  | vector |
| `ym IS NOT NULL` | `predicate` |  |  | vector |

#### Long-lane predicates

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `l > l2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l = l2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l >= 5000000000` | `predicate` |  | a bigint literal takes a slot in the long lane's own table | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l IS NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t < t2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t = TIME'12:34:56.789'` | `predicate` |  | a TIME literal of another precision reaches the column through the widening cast, which is the identity on nanoseconds | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt > dt2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt < INTERVAL '0' SECOND` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l < l2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l <= l2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t > t2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t >= t2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t <= t2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t IS NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt = dt2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt >= dt2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt <= dt2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt IS NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(TIME'12:34:56.789' AS TIME(6)) = t` | `predicate` |  | a TIME literal is already TIME(6), so the cast is the identity the optimizer removes; a widening from TIME(0) or TIME(3) fuses and a narrowing is a quotient and a product | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `(l > l2) IS NULL` | `predicate` |  | the unknown partition at the long lane (VARKA-334); a default session's NullDownPropagation pushes the test onto the columns, so this form reaches Varka as written only with that rule excluded | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `(t < t2) IS NOT NULL` | `predicate` |  | the long lane's; a default session's NullDownPropagation pushes the test onto the columns, so this form reaches Varka as written only with that rule excluded | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l <=> l2` | `predicate` |  | null-safe equality at the long lane (VARKA-336) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(l, l2)` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t <=> t2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt <=> dt2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l IN (5000000000, 42, 0)` | `predicate` |  | the long lane's equality chain, each literal a slot in its own table; an int literal arrives under coercion's cast to BIGINT, which the arm reads as the constant it is | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l IN (11 to 16 bigint literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t IN (TIME'12:00:00.000000', TIME'06:00:00.000000')` | `predicate` |  | literals of the column's precision, so no cast reaches the column | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t IN (11 to 16 TIME literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt IN (INTERVAL '2 00:00:00' DAY TO SECOND, INTERVAL '1 00:00:00' DAY TO SECOND)` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt IN (11 to 16 day-time literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### Boolean columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `b` | none |  | a boolean column as a filter: unknown selects nothing | vector |
| `NOT b` | `predicate` |  | the pair swapped, no code | vector |
| `!b` | `predicate` |  | the symbol's spelling of NOT: the same expression class | vector |
| `b AND d < d2` | `predicate` |  | beside a comparison, on the one lane they share | vector |
| `b OR i = 5` | `predicate` |  | an unknown column beside a comparison | vector |
| `b AND l < l2` | `predicate` |  | the boolean leaf takes the comparison's long lane | not emitted: the conjunct (l < l2), the rest fused: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `b = b2` | `predicate` |  | equality of two boolean columns: unknown where either is | vector |
| `b <= b2` | `predicate` |  | an ordering over booleans, false before true: not NOT b OR b2, which is true where b is null and b2 is true | vector |
| `b > b2` | `predicate` |  |  | vector |
| `b < b2` | `predicate` |  | the other strict ordering: true only for false then true | vector |
| `b >= b2` | `predicate` |  |  | vector |
| `b <=> b2` | `predicate` |  | never unknown: two nulls are equal | vector |
| `b IS NULL` | `predicate` |  | the column's own validity word | vector |
| `b IS NOT NULL` | `predicate` |  | the column's own validity word | vector |
| `(b AND d < d2) IS NULL` | `predicate` |  | a test over a predicate: the predicate is not known | vector |
| `coalesce(b, b2)` | `predicate` |  | the first known boolean, as a condition | vector |
| `CASE WHEN b THEN b2 ELSE d < d2 END` | `predicate` |  | a boolean choice: unknown takes ELSE | vector |
| `CASE WHEN b THEN i > 5 END` | `predicate` |  | no ELSE: a null constant, so the body is masked-only | vector |

#### Boolean columns choosing values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `IF(b, d, d2)` | `condition` |  | the int lane | vector |
| `IF(b, l, l2)` | `condition` |  | the leaf is lifted to the long lane of the values | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN b THEN l ELSE l2 END` | `condition` |  | likewise, per branch | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Boolean outputs

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d2 > d` | `predicate` |  | a date comparison as a column, on the int lane; `d < d2` as an output | vector |
| `l2 > l` | `predicate` |  | the long lane's comparison as a column | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `y2 > y1` | `predicate` |  | the byte lane's, at the narrow lane where every value is narrow | vector |
| `NOT b2` | `predicate` |  | a boolean column negated: the pair swapped and written as two bitmaps | vector |
| `b AND b2` | `predicate` |  | a connective: false where either is false, even beside an unknown | vector |
| `(d < d2) OR b` | `predicate` |  | a comparison beside a boolean column on the lane they share | vector |
| `l2 <=> l` | `predicate` |  | null-safe equality is never unknown, so its validity is all ones | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN b THEN b2 END` | `predicate` |  | no ELSE: a null constant where b is not true, so the kernel is masked-only | vector |

#### TINYINT columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `y1 < y2` | `predicate` |  | two narrow columns compared at the byte lane; with narrowLanes off each load widens into the int lane, in parts where the int width needs them | vector |
| `y1 <= y2` | `predicate` |  | the other ordering, so that every comparison has a row of its own | vector |
| `y1 >= y2` | `predicate` |  |  | vector |
| `y1 = 5Y` | `predicate` |  | a narrow column against a narrow literal, stored as the same width | vector |
| `y1 IS NOT NULL` | `predicate` |  | the column's own validity word | vector |
| `y1 <=> y2` | `predicate` |  | never unknown: two nulls are equal | vector |
| `y1 IN (1Y, 2Y, 3Y, -1Y)` | `predicate` |  | an IN list over a narrow column, lowered to an equality chain | vector |
| `y1 IN (11 to 16 byte literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | vector |
| `y1 BETWEEN y2 AND 5Y` | `predicate` |  | two comparisons and an AND at the byte lane | vector |

#### TINYINT columns choosing values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CASE WHEN y1 > y2 THEN y1 ELSE y2 END` | `predicate`, `condition` |  | the output is stored at the column's own width, whichever arm computed it | vector |
| `if(y1 IS NULL, 5Y, y1)` | `predicate`, `condition` |  | a narrow literal in the ELSE: the stored value is one byte a row and the missing row takes the constant | vector |
| `greatest(y1, y2)` | `intArithmetic` |  |  | vector |
| `least(y1, y2)` | `intArithmetic` |  |  | vector |
| `coalesce(y1, y2)` | `condition` |  | the first non-null of two narrow columns | vector |
| `nvl(y1, y2)` | `condition` |  | rewritten to coalesce(y1, y2) | vector |
| `ifnull(y1, y2)` | `condition` |  | rewritten to coalesce(y1, y2) | vector |
| `nvl2(y1, y2, y1)` | `predicate`, `condition` |  | rewritten to if(y1 IS NOT NULL, y2, y1) | vector |
| `nullif(y1, y2)` | `predicate`, `condition` |  | rewritten to if(y1 = y2, NULL, y1): the byte lane's null, a zero broadcast with its validity clear, so the kernel is masked-only | vector |
| `nullifzero(y1)` | `predicate`, `condition` |  | rewritten to if(y1 = 0, NULL, y1) | vector |
| `CASE WHEN y1 > y2 THEN y1 END` | `predicate`, `condition` |  | the missing ELSE is the null of the byte lane | vector |
| `zeroifnull(y1)` | `condition` |  | rewritten to coalesce(CAST(y1 AS INT), 0): an INT result, the literal 0 being an int, so the byte column is widened under the null test | vector |

#### SMALLINT columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `s1 < s2` | `predicate` |  | the two-byte twin of the TINYINT comparison | vector |
| `s1 <= s2` | `predicate` |  |  | vector |
| `s1 >= s2` | `predicate` |  |  | vector |
| `s1 = 5S` | `predicate` |  | a SMALLINT column against a SMALLINT literal | vector |
| `s1 IS NOT NULL` | `predicate` |  |  | vector |
| `s1 <=> s2` | `predicate` |  |  | vector |
| `s1 IN (1S, 2S, 3S, -1S)` | `predicate` |  |  | vector |
| `s1 IN (11 to 16 short literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | vector |
| `s1 BETWEEN s2 AND 5S` | `predicate` |  | the SMALLINT twin of the TINYINT range test | vector |

#### SMALLINT columns choosing values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CASE WHEN s1 > s2 THEN s1 ELSE s2 END` | `predicate`, `condition` |  | two bytes a row at the store | vector |
| `if(s1 IS NULL, 5S, s1)` | `predicate`, `condition` |  | the two-byte twin of the TINYINT constant choice | vector |
| `greatest(s1, s2)` | `intArithmetic` |  |  | vector |
| `least(s1, s2)` | `intArithmetic` |  |  | vector |
| `coalesce(s1, s2)` | `condition` |  |  | vector |
| `nvl(s1, s2)` | `condition` |  |  | vector |
| `ifnull(s1, s2)` | `condition` |  |  | vector |
| `nvl2(s1, s2, s1)` | `predicate`, `condition` |  |  | vector |
| `nullif(s1, s2)` | `predicate`, `condition` |  |  | vector |
| `nullifzero(s1)` | `predicate`, `condition` |  |  | vector |
| `CASE WHEN s1 > s2 THEN s1 END` | `predicate`, `condition` |  |  | vector |
| `zeroifnull(s1)` | `condition` |  | an INT result, as the TINYINT twin | vector |

#### Bitwise on narrow columns

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `y1 & y2` | `intArithmetic` |  |  | vector |
| `y1 \| y2` | `intArithmetic` |  |  | vector |
| `y1 ^ y2` | `intArithmetic` |  |  | vector |
| `~y1` | `intArithmetic` |  | the byte XOR -1 | vector |
| `y1 & 5Y` | `intArithmetic` |  | a narrow literal operand | vector |
| `bit_count(y1)` | `intArithmetic` |  | the popcount of the sign-extended value: a negative byte counts its 56 high bits as well | vector |
| `s1 & s2` | `intArithmetic` |  |  | vector |
| `s1 \| s2` | `intArithmetic` |  |  | vector |
| `s1 ^ s2` | `intArithmetic` |  |  | vector |
| `~s1` | `intArithmetic` |  |  | vector |
| `bit_count(s1)` | `intArithmetic` |  | a negative short counts its 48 high bits as well | vector |
| `bit_get(y1, 7)` | `intArithmetic` |  | the sign bit, read from the value widened by its sign | vector |
| `bit_get(s1, i)` | `intArithmetic` | `i BETWEEN 0 AND 15` | an int position guarded by the short's width | vector |

#### TINYINT and SMALLINT widened to int

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `y1 < i` | `predicate` |  | the byte column widened on its load, compared at the int lane | vector |
| `s1 = i` | `predicate` |  | the short twin, an equality | vector |

#### TINYINT and SMALLINT widened to int, as values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `y1 + i` | `intArithmetic` | `CAST(y1 AS BIGINT) + i BETWEEN -2147483648 AND 2147483647` | an int add over a widened byte load, checked under ANSI as any int add is | vector |
| `CASE WHEN i < 0 THEN y1 END` | `predicate`, `condition` |  | the byte lane's null beside an int guard: the choice runs on the int lane and stores one byte a row | vector |
| `CASE WHEN i < 0 THEN s1 END` | `predicate`, `condition` |  | the short twin | vector |
| `date_add(d, y1)` | `calendar` | `CAST(unix_date(d) AS BIGINT) + y1 BETWEEN -2147483648 AND 2147483647` | a byte offset, read widened to the int lane; the day sum is checked as the int offset's is | vector |
| `date_add(d, s1)` | `calendar` | `CAST(unix_date(d) AS BIGINT) + s1 BETWEEN -2147483648 AND 2147483647` | the short twin | vector |
| `date_sub(d, y1)` | `calendar` | `CAST(unix_date(d) AS BIGINT) - y1 BETWEEN -2147483648 AND 2147483647` | the offset subtracted: the same widened column | vector |
| `date_sub(d, s1)` | `calendar` | `CAST(unix_date(d) AS BIGINT) - s1 BETWEEN -2147483648 AND 2147483647` |  | vector |
| `CAST(s1 AS INT)` | none |  | the widening alone, stored four bytes a row | vector |
| `CAST(y1 AS INT) * CAST(y2 AS INT)` | `intArithmetic` |  | an int multiply that cannot overflow, the byte columns' range bounding the product by 2^14, so it needs no check (VARKA-480) | vector |
| `CAST(s1 AS INT) * CAST(s2 AS INT)` | `intArithmetic` |  | the short twin: a product of at most 2^30 | vector |

#### Width conversions

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(i AS BIGINT)` | `intArithmetic` |  | a sign extension, exact in every mode | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(time_to_millis(t) AS INT)` | `time`, `intArithmetic` | `time_to_millis(t) BETWEEN -2147483648 AND 2147483647` | a bigint narrowed to an int: under ANSI a value past the int range declines and the row engine raises CAST_OVERFLOW, and the legacy mode keeps the low 32 bits, as Spark does; a day's milliseconds always fit | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `greatest(i, l)` | `intArithmetic` |  | type coercion widens the int, and the pick is the long lane's | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN i < l THEN i ELSE l END` | `predicate`, `condition`, `intArithmetic` |  | the widened int in a condition and in a branch of a long-valued conditional | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Integral casts

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(y1 AS SMALLINT)` | `integralCast` |  | a sign extension at the int lane, no instruction; every byte value in the exhaustive suite | vector |
| `CAST(y1 AS BIGINT)` | `integralCast` |  | the byte column loaded at the long width, widened in the int species and converted with I2L; exhaustive | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(s1 AS BIGINT)` | `integralCast` |  | the short twin; exhaustive | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(s1 AS TINYINT)` | `integralCast` | `s1 BETWEEN -128 AND 127` | the low byte under the legacy mode; under ANSI a value past the byte range declines and the row engine raises CAST_OVERFLOW; exhaustive | vector |
| `CAST(i AS TINYINT)` | `integralCast` | `i BETWEEN -128 AND 127` | the int narrowed at its store; checked under ANSI; the wrap and the range compare proven in casts.smt2 | vector |
| `CAST(i AS SMALLINT)` | `integralCast` | `i BETWEEN -32768 AND 32767` | the short twin; casts.smt2 | vector |
| `CAST(l AS TINYINT)` | `integralCast` | `l BETWEEN -128 AND 127` | the bigint narrowed at its store, L2I and the byte store; checked under ANSI; casts.smt2 | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `CAST(l AS SMALLINT)` | `integralCast` | `l BETWEEN -32768 AND 32767` | the short twin; casts.smt2 | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `CAST(b AS TINYINT)` | `integralCast` |  | 1 where true, 0 where false, null where null, in the byte lane under the native arm; every leaf state in the exhaustive suite | vector |
| `CAST(b AS SMALLINT)` | `integralCast` |  | the short twin; exhaustive | vector |
| `CAST(b AS INT)` | `integralCast` |  | the int lane; exhaustive | vector |
| `CAST(b AS BIGINT)` | `integralCast` |  | the long lane; exhaustive | not emitted: a cast between a BOOLEAN and a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: the value is a 64-bit mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `try_cast(s1 AS TINYINT)` | `integralCast` |  | a nulling range guard: null where the short does not fit the byte, no declined batch; exhaustive | vector |
| `try_cast(i AS TINYINT)` | `integralCast` |  | the int's nulling guard over the byte range; differential | vector |
| `try_cast(i AS SMALLINT)` | `integralCast` |  | the short twin; differential | vector |
| `try_cast(l AS TINYINT)` | `integralCast` |  | the bigint's nulling guard, L2I and the byte store; differential | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `try_cast(l AS SMALLINT)` | `integralCast` |  | the short twin; differential | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `try_cast(l AS INT)` | `intArithmetic` |  | the bigint's nulling guard over the int range; differential | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `greatest(y1, l)` | `intArithmetic`, `integralCast` |  | type coercion widens the byte, loaded at the long width, to meet the bigint; differential | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(i + 1 AS TINYINT)` | `intArithmetic`, `integralCast` | `i BETWEEN -129 AND 126` | a computed int narrowed, the add checked under ANSI as any int add is; differential | vector |
| `CAST(i < 5 AS TINYINT)` | `predicate`, `integralCast` |  | a comparison's value at the int lane, narrowed: a 0 or a 1 needs no wrap; differential | vector |
| `CAST(dt AS BIGINT)` | `time` | `dt BETWEEN INTERVAL '-52124 23:53:47.370495' DAY TO SECOND AND INTERVAL '52124 23:53:47.370495' DAY TO SECOND` | the whole seconds of a DAY TO SECOND interval: a truncating division by 10^6 under a guard of 2^52 microseconds, past which the row engine divides; the DAY end is exact over every long | not emitted: a day-time interval cast to BIGINT with an end field of HOUR, MINUTE or SECOND, on an x86 host whose 64-bit species have two lanes or fewer: the fused form guards the dividend's range with a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and that form ran slower than the row path there (VARKA-729) |
| `CAST(y1 AS INTERVAL YEAR)` | `interval` |  | the byte widened and times twelve, which cannot overflow; differential | vector |
| `CAST(y1 AS INTERVAL MINUTE)` | `time` |  | the byte widened to the long lane, times a minute's microseconds; differential | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(s1 AS INTERVAL MONTH)` | none |  | the short widened, the count unchanged; differential | vector |
| `CAST(s1 AS INTERVAL DAY)` | `time` |  | the short widened to the long lane, times a day's microseconds, which cannot overflow; differential | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(i AS INTERVAL HOUR)` | `time` |  | the int widened, times an hour's microseconds, exact for every int; differential | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(i AS INTERVAL DAY)` | `time` | `i BETWEEN -106751991 AND 106751991` | guarded at Long.MaxValue / 86400000000 days, past which the row engine raises CAST_OVERFLOW; differential | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `CAST(l AS INTERVAL MONTH)` | `interval` | `l BETWEEN -2147483648 AND 2147483647` | the bigint guarded to the int range and narrowed; differential | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `CAST(l AS INTERVAL YEAR)` | `interval` | `l BETWEEN -178956970 AND 178956970` | guarded at Int.MaxValue / 12, narrowed, times twelve; differential | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `CAST(l AS INTERVAL SECOND)` | `time` | `l BETWEEN -9223372036854 AND 9223372036854` | guarded at Long.MaxValue / 1000000, times a second's microseconds; differential | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `try_cast(l AS INTERVAL DAY)` | `time` |  | the same guard nulling the lane; differential | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `CAST(ym AS INT)` | none |  | a YEAR TO MONTH interval's months, the count unchanged; differential | vector |
| `CAST(ymy AS BIGINT)` | `interval` |  | the whole years, widened; differential | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ymy AS SMALLINT)` | `interval` | `CAST(ymy AS INT) BETWEEN -32768 AND 32767` | the whole years under the short's range guard; differential | vector |
| `CAST(ym AS TINYINT)` | `interval` | `CAST(ym AS INT) BETWEEN -128 AND 127` | the months under the byte's range guard; differential | vector |
| `CAST(dt AS INT)` | `time` | `dt BETWEEN INTERVAL '-52124 23:53:47.370495' DAY TO SECOND AND INTERVAL '52124 23:53:47.370495' DAY TO SECOND AND CAST(dt AS BIGINT) BETWEEN -2147483648 AND 2147483647` | the whole seconds under the int's range guard, beside the 2^52 microsecond guard of the division; differential | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `CAST(dt AS SMALLINT)` | `time` | `dt BETWEEN INTERVAL '-52124 23:53:47.370495' DAY TO SECOND AND INTERVAL '52124 23:53:47.370495' DAY TO SECOND AND CAST(dt AS BIGINT) BETWEEN -32768 AND 32767` | the whole seconds under the short's range guard; differential | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `try_cast(dt AS TINYINT)` | `time` | `dt BETWEEN INTERVAL '-52124 23:53:47.370495' DAY TO SECOND AND INTERVAL '52124 23:53:47.370495' DAY TO SECOND` | the whole seconds, null past the byte's range; the division's 2^52 guard still declines; differential | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t AS BIGINT)` | `time` |  | the whole seconds of the day, one division; no mode can fail; differential | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t AS INT)` | `time` |  | the whole seconds narrowed to the int lane, which holds every one; differential | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t AS SMALLINT)` | `time` | `t < TIME'09:06:08'` | the whole seconds under the short's range guard, which raises under ANSI and nulls under the legacy mode; differential | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t AS TINYINT)` | `time` | `t < TIME'00:02:08'` | the whole seconds under the byte's range guard, which raises under ANSI and nulls under the legacy mode; differential | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `try_cast(t AS SMALLINT)` | `time` |  | the nulling guard over the short's range; differential | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `try_cast(t AS TINYINT)` | `time` |  | the nulling guard over the byte's range; differential | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |

#### Integral cast predicates

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(y1 AS BOOLEAN)` | `integralCast` |  | x != 0, which cannot fail; exhaustive | vector |
| `CAST(s1 AS BOOLEAN)` | `integralCast` |  | exhaustive | vector |
| `CAST(i AS BOOLEAN)` | `integralCast` |  | differential | vector |
| `CAST(l AS BOOLEAN)` | `integralCast` |  | the long lane's compare; differential | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `s1 < l` | `predicate`, `integralCast` |  | the short widened to the long lane by type coercion, loaded at the long width; differential | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### Width conversion predicates

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `i < l` | `predicate`, `intArithmetic` |  | an int against a bigint compares in the long lane, the int widened | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l = i` | `predicate`, `intArithmetic` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l <=> i` | `predicate`, `intArithmetic` |  | the int widened to meet the bigint, its validity the column's | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(time_to_millis(t) AS INT) > i` | `time`, `predicate`, `intArithmetic` | `time_to_millis(t) BETWEEN -2147483648 AND 2147483647` | the narrowed value compared in the int lane | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `hour(t) = 12` | `time`, `predicate` |  | the TIME extract narrowed inside the predicate | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `(i = 5 AND l = l2) IS NOT NULL` | `predicate` |  | the int conjunct widened to meet the bigint one, and the null test over both | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `(i = 5) IS NULL OR l = l2` | `predicate` |  | a null test over an int comparison lifted whole to the long lane beside a bigint one | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### Long-lane choice

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `greatest(l, l2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(l, 5000000000)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN l < l2 THEN l ELSE l2 END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(l IS NULL, l2, l)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(y1 IS NULL, l, l2)` | `predicate`, `condition` |  | a byte column read for its validity alone, which joins the bigint kernel: the word is a bit per row at every lane (VARKA-480) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(s1 IS NULL, l, l2)` | `predicate`, `condition` |  | the short twin | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(t, t2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN dt > INTERVAL '0' SECOND THEN dt ELSE dt2 END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `coalesce(l, l2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(t, t2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN t < t2 THEN t ELSE t2 END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(t < t2, t, t2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `coalesce(t, t2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(dt, dt2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(dt, dt2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(dt < dt2, dt, dt2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `coalesce(dt, dt2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Choice and nulls on every type

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `if(i < 0, i, i + 1)` | `predicate`, `condition`, `intArithmetic` | `i < 2147483647` | an int branch is a column, a literal or int arithmetic; the checked add is qualified by its arm, so only a row taking the ELSE can overflow | vector |
| `CASE WHEN d < d2 THEN i ELSE datediff(d, d2) END` | `calendar`, `predicate`, `condition` | `unix_date(d) BETWEEN -719162 AND 2932896 AND unix_date(d2) BETWEEN -719162 AND 2932896` |  | vector |
| `coalesce(i, datediff(d, d2))` | `calendar`, `condition` | `i IS NOT NULL OR (unix_date(d) BETWEEN -719162 AND 2932896 AND unix_date(d2) BETWEEN -719162 AND 2932896)` | the columns are read under the arm where i is null, which the guard is qualified by | vector |
| `coalesce(i, 0)` | `condition` |  |  | vector |
| `zeroifnull(i)` | `condition` |  | rewritten to coalesce(i, 0) | vector |
| `greatest(i, 7)` | `intArithmetic` |  |  | vector |
| `least(i, -7)` | `intArithmetic` |  |  | vector |
| `greatest(i, -2147483648)` | `intArithmetic` |  | the int minimum beside a null is the minimum, not a null | vector |
| `least(i, 2147483647)` | `intArithmetic` |  | the int maximum beside a null | vector |
| `greatest(i, CAST(NULL AS INT))` | `intArithmetic` |  | a NULL operand is the null leaf, which the pick skips as it skips a null column: the answer is i, and null only where i is | vector |
| `least(i, NULL, -2147483648)` | `intArithmetic` |  | the null leaf beside the int minimum | vector |
| `greatest(d, NULL, d2)` | `intArithmetic` |  |  | vector |
| `least(ym, NULL)` | `intArithmetic` |  |  | vector |
| `nvl2(d, i, 0)` | `predicate`, `condition` |  | rewritten to if(d IS NOT NULL, i, 0) | vector |
| `CASE WHEN d < d2 THEN i END` | `predicate`, `condition` |  | the missing ELSE is the null of the int lane | vector |
| `if(d < d2, i, NULL)` | `predicate`, `condition` |  |  | vector |
| `nullif(i, 3)` | `predicate`, `condition` |  | rewritten to if(i = 3, NULL, i); over a computed operand the optimizer evaluates it in a projection of its own, a second kernel | vector |
| `nullifzero(i)` | `predicate`, `condition` |  | rewritten to if(i = 0, NULL, i) | vector |
| `CASE WHEN d < d2 THEN d END` | `predicate`, `condition` |  |  | vector |
| `if(d < d2, NULL, d)` | `predicate`, `condition` |  |  | vector |
| `nullif(d, d2)` | `predicate`, `condition` |  |  | vector |
| `nvl2(d2, d, d2)` | `predicate`, `condition` |  |  | vector |
| `CASE WHEN d < d2 THEN ym END` | `predicate`, `condition` |  |  | vector |
| `nullif(ym, INTERVAL '1-2' YEAR TO MONTH)` | `predicate`, `condition` |  |  | vector |
| `nvl2(d, ym, INTERVAL '0-1' YEAR TO MONTH)` | `predicate`, `condition` |  |  | vector |
| `CASE WHEN l < l2 THEN l END` | `predicate`, `condition` |  | the missing ELSE is the null of the long lane | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(d < d2, l, NULL)` | `predicate`, `condition` |  | a date condition lifted to the long lane beside the null | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(l, l2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullifzero(l)` | `predicate`, `condition`, `intArithmetic` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `zeroifnull(l)` | `condition`, `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(l2, l, l2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(l, -9223372036854775808L)` | `intArithmetic` |  | the bigint minimum beside a null | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(l, 9223372036854775807L)` | `intArithmetic` |  | the bigint maximum beside a null | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(l, NULL, -9223372036854775808L)` | `intArithmetic` |  | the null leaf of the long lane beside the bigint minimum | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN t < t2 THEN t END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(t, t2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(t2, t, t2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(t, TIME '00:00:00')` | `intArithmetic` |  | the first TIME beside a null | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(t, TIME '23:59:59.999999')` | `intArithmetic` |  | the last TIME beside a null | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(t, NULL)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN dt < dt2 THEN dt END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(dt, dt2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(dt2, dt, dt2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(dt, NULL)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### BETWEEN on every type

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `i BETWEEN 1 AND 9` | `predicate` |  |  | vector |
| `d BETWEEN DATE '2000-01-01' AND d2` | `predicate` |  |  | vector |
| `ym BETWEEN INTERVAL '-1-0' YEAR TO MONTH AND INTERVAL '1-0' YEAR TO MONTH` | `predicate` |  |  | vector |
| `l BETWEEN l2 AND 5000000000` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `t BETWEEN t2 AND TIME '23:59:59'` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dt BETWEEN dt2 AND INTERVAL '1' DAY` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### TIMESTAMP_NTZ columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `ntz < ntz2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz <= ntz2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz > ntz2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz >= ntz2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz = ntz2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz = TIMESTAMP_NTZ '2021-06-01 12:00:00'` | `predicate` |  | an NTZ literal takes a slot in the long lane's table | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz <=> ntz2` | `predicate` |  | null-safe equality at the long lane | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz IN (TIMESTAMP_NTZ '2021-06-01 12:00:00', TIMESTAMP_NTZ '1969-12-31 18:00:00')` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz IN (11 to 16 NTZ literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz IS NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ntz IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d < ntz` | `predicate`, `intArithmetic` | `unix_date(d) BETWEEN -106751991 AND 106751991` | type coercion casts the date to TIMESTAMP_NTZ, its midnight; the day is guarded so that the multiply is exact, and a batch with a day past it goes to the row engine, which raises | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(ntz AS DATE) = d` | `predicate`, `intArithmetic` |  | the UTC date of the count: an exact floor division by the microseconds of a day, a shift and a bounded division, for every count | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### TIMESTAMP_NTZ columns choosing values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `greatest(ntz, ntz2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(ntz, ntz2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN ntz < ntz2 THEN ntz ELSE ntz2 END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(ntz IS NULL, ntz2, ntz)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `coalesce(ntz, ntz2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(d AS TIMESTAMP_NTZ)` | `intArithmetic` | `unix_date(d) BETWEEN -106751991 AND 106751991` | Spark multiplies with multiplyExact in every mode, so a day past the bound raises under LEGACY and ANSI and is null under TRY, on the row engine the guard sends its batch to | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `CAST(ntz AS DATE)` | `intArithmetic` |  | cannot fail: every quotient is a day an int holds | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |

#### TIMESTAMP_NTZ arithmetic

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `ntz - ntz2` | `time` | `if(ntz IS NULL OR ntz2 IS NULL, NULL, try_subtract(ntz, ntz2) IS NOT NULL)` | a day-time interval in microseconds; a difference past the long raises in every mode | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ntz2 - d` | `time`, `intArithmetic` | `unix_date(d) BETWEEN -106751991 AND 106751991 AND if(ntz2 IS NULL OR d IS NULL, NULL, try_subtract(ntz2, d) IS NOT NULL)` | type coercion casts the date to TIMESTAMP_NTZ, its midnight, under the cast's day guard, then subtracts it | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ntz + dt` | `time` | `if(ntz IS NULL OR dt IS NULL, NULL, try_add(ntz, dt) IS NOT NULL)` | a value past the long raises in every mode | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ntz - dt` | `interval`, `time` | `dt <> INTERVAL '-106751991 04:00:54.775808' DAY TO SECOND AND if(ntz IS NULL OR dt IS NULL, NULL, try_subtract(ntz, dt) IS NOT NULL)` | the interval's negation is folded into a checked subtraction; Spark negates with negateExact in every mode, so the least interval, which it raises on, is guarded | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ntz + INTERVAL '1' DAY` | `time` | `if(ntz IS NULL, NULL, try_add(ntz, INTERVAL '1' DAY) IS NOT NULL)` | a literal interval takes a slot in the long lane's table | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(MICROSECOND, l, ntz)` | `time` | `if(ntz IS NULL OR l IS NULL, NULL, try_add(ntz, try_multiply(INTERVAL '0.000001' SECOND, l)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(SECOND, i, ntz)` | `time`, `intArithmetic` | `if(ntz IS NULL OR i IS NULL, NULL, try_add(ntz, try_multiply(INTERVAL '1' SECOND, i)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(HOUR, i, ntz)` | `time`, `intArithmetic` | `if(ntz IS NULL OR i IS NULL, NULL, try_add(ntz, try_multiply(INTERVAL '1' HOUR, i)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(HOUR, l, ntz)` | `time` | `l BETWEEN -2562047788 AND 2562047788 AND if(ntz IS NULL OR l IS NULL, NULL, try_add(ntz, try_multiply(INTERVAL '1' HOUR, l)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(DAY, i, ntz)` | `time`, `intArithmetic` | `i BETWEEN -106751991 AND 106751991 AND if(ntz IS NULL OR i IS NULL, NULL, try_add(ntz, try_multiply(INTERVAL '1' DAY, i)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(DAY, l, ntz)` | `time` | `l BETWEEN -106751991 AND 106751991 AND if(ntz IS NULL OR l IS NULL, NULL, try_add(ntz, try_multiply(INTERVAL '1' DAY, l)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(WEEK, i, ntz)` | `time`, `intArithmetic` | `i BETWEEN -15250284 AND 15250284 AND if(ntz IS NULL OR i IS NULL, NULL, try_add(ntz, try_multiply(INTERVAL '7' DAY, i)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(WEEK, l, ntz)` | `time` | `l BETWEEN -15250284 AND 15250284 AND if(ntz IS NULL OR l IS NULL, NULL, try_add(ntz, try_multiply(INTERVAL '7' DAY, l)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ntz + ym` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND ym BETWEEN INTERVAL '-2048-0' YEAR TO MONTH AND INTERVAL '2047-0' YEAR TO MONTH` | the date moved by add_months and the time of day kept | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ntz - ym` | `calendar`, `interval` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND ym BETWEEN INTERVAL '-2047-0' YEAR TO MONTH AND INTERVAL '2048-0' YEAR TO MONTH` | the negated count under the range, so the bounds change sides | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `ntz + INTERVAL '1' MONTH` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(MONTH, i, ntz)` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND i BETWEEN -24576 AND 24564` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(MONTH, l, ntz)` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND l BETWEEN -24576 AND 24564` |  | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `timestampadd(QUARTER, i, ntz)` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND i BETWEEN -8192 AND 8188` |  | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `timestampadd(QUARTER, l, ntz)` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND l BETWEEN -8192 AND 8188` |  | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `timestampadd(YEAR, i, ntz)` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND i BETWEEN -2048 AND 2047` |  | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `timestampadd(YEAR, l, ntz)` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND l BETWEEN -2048 AND 2047` |  | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_bucket(INTERVAL '15' MINUTE, ntz)` | `time` | `ntz >= TIMESTAMP_NTZ '1970-01-01 00:00:00' - INTERVAL '106751991 04:00:00.000000' DAY TO SECOND` | a width that divides a day takes the remainder through the time of day, exact over every long | not emitted: time_bucket of a timestamp by a width under a day that divides it, or by more than one whole day, or by months from an origin with a time of day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form divides by a long constant twice, and that form ran slower than the row path there (VARKA-790) |
| `time_bucket(INTERVAL '1' DAY, ntz, TIMESTAMP_NTZ '1970-01-01 06:00:00')` | `time` | `ntz >= CAST(date_from_unix_date(-106751991) AS TIMESTAMP_NTZ) + INTERVAL '6' HOUR AND ntz < CAST(date_from_unix_date(106751990) AS TIMESTAMP_NTZ) + INTERVAL '6' HOUR` | a width of whole days through the day, an origin's start checked, the next bucket's guarded | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_bucket(INTERVAL '30' DAY, ntz)` | `time` | `ntz >= CAST(date_from_unix_date(-106751970) AS TIMESTAMP_NTZ) AND ntz < CAST(date_from_unix_date(106751970) AS TIMESTAMP_NTZ)` | the day's floor division by the days | not emitted: time_bucket of a timestamp by a width under a day that divides it, or by more than one whole day, or by months from an origin with a time of day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form divides by a long constant twice, and that form ran slower than the row path there (VARKA-790) |
| `time_bucket(INTERVAL '7' HOUR, ntz)` | `time` | `ntz - TIMESTAMP_NTZ '1970-01-01 00:00:00' BETWEEN INTERVAL '-52124 16:53:47.370496' DAY TO SECOND AND INTERVAL '52124 16:53:47.370496' DAY TO SECOND` | any other width by one division, the difference from the origin held to the window that division is exact over | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_bucket(INTERVAL '1' MONTH, ntz)` | `calendar` | `unix_date(CAST(ntz AS DATE)) BETWEEN -748017 AND 747682` | two month shifts of the origin's date, the later one where it is not past the value's date; a wider width by one more division, past the chain cap where a long vector has two lanes | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |

#### TIMESTAMP_NTZ fields

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `year(ntz)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` | the date of the count, held to the calendar lowering's range | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `month(ntz)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `day(ntz)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `quarter(ntz)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `dayofyear(ntz)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `weekofyear(ntz)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` | the Thursday shift needs the guard's floor to leave room | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(YEAROFWEEK FROM ntz)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `last_day(ntz)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `trunc(ntz, 'YEAR')` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` | a year back is the room the guard's floor leaves | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `trunc(ntz, 'MONTH')` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `trunc(ntz, 'QUARTER')` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `dayofweek(ntz)` | `calendar`, `intArithmetic` |  | exact over every day, so no guard | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `weekday(ntz)` | `calendar`, `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(DAYOFWEEK_ISO FROM ntz)` | `calendar`, `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `next_day(ntz, 'MONDAY')` | `calendar`, `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `trunc(ntz, 'WEEK')` | `calendar`, `intArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `datediff(ntz, ntz2)` | `calendar`, `intArithmetic` | `CAST(unix_date(CAST(ntz AS DATE)) AS BIGINT) - unix_date(CAST(ntz2 AS DATE)) BETWEEN -2147483648 AND 2147483647` | the days between the two dates; the time of day is dropped | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `date_diff(ntz, ntz2)` | `calendar`, `intArithmetic` | `CAST(unix_date(CAST(ntz AS DATE)) AS BIGINT) - unix_date(CAST(ntz2 AS DATE)) BETWEEN -2147483648 AND 2147483647` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `date_add(ntz, 1)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) < 2147483647` | the date and a day; a DATE, where ntz + INTERVAL '1' DAY keeps the time | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `date_sub(ntz, 1)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) > -2147483648` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `dateadd(ntz, 7)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) <= 2147483640` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `add_months(ntz, i)` | `calendar`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643 AND i BETWEEN -24576 AND 24564` | the guarded date moved by a column month count | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `hour(ntz)` | `time` |  | the count as a fraction of a day's turn; never guarded | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `minute(ntz)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `second(ntz)` | `time` |  | the whole second, an int; the fraction of `extract(SECOND ...)` is a decimal | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(SECOND FROM ntz)` | `time` |  | the microseconds of the minute, the unscaled value of a DECIMAL(8, 6) | not emitted: extract(SECOND) of a timestamp, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form stores a DECIMAL by two-vector rearranges, which C2 does not lower there, and that form ran no faster than the row path (VARKA-699) |
| `CAST(ntz AS TIME(6))` | `time` |  | the nanosecond of the day, a multiple of a thousand | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ntz AS TIME(3))` | `time` |  | truncated to milliseconds: a quotient and a product | not emitted: a TIMESTAMP_NTZ cast to a TIME below microsecond precision, on an x86 host whose 64-bit species have two lanes or fewer: the fused form divides by a long constant to truncate, and that form ran slower than the row path there (VARKA-709) |
| `CAST(ntz AS TIME(0))` | `time` |  |  | not emitted: a TIMESTAMP_NTZ cast to a TIME below microsecond precision, on an x86 host whose 64-bit species have two lanes or fewer: the fused form divides by a long constant to truncate, and that form ran slower than the row path there (VARKA-709) |
| `make_timestamp_ntz(d, t)` | `time` | `unix_date(d) BETWEEN -106751991 AND 106751991 AND if(d IS NULL OR t IS NULL, NULL, try_make_timestamp_ntz(d, t) IS NOT NULL)` | the date guarded to the days whose midnight is a long, as the cast of a date is | not emitted: make_timestamp_ntz over a date that is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the fused form guards the date's range on the long lane, and that form ran slower than the row path there (VARKA-710) |
| `make_timestamp_ntz(DATE'2021-06-01', t)` | `time` | `if(t IS NULL, NULL, try_make_timestamp_ntz(DATE'2021-06-01', t) IS NOT NULL)` | a literal date is checked when the kernel is compiled and takes a slot, so every date shares one kernel | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `make_timestamp_ntz(2021, i, i, i, i, i)` | `time`, `decimalCast` | `i BETWEEN 1 AND 12` | make_date's midnight plus the minute of the day and the seconds, each field held to its range; 60 seconds are the next minute, and a wrong field declines the batch, for the row engine to raise | not emitted: make_timestamp of six fields, on an x86 host whose 64-bit species have two lanes or fewer: the kernel checks a decimal and the range of each field there by masks, which C2 does not lower, as in the forms of a date and a time, which ran slower than the row path (VARKA-710) |
| `try_make_timestamp_ntz(2021, i, 1, i, i, d9)` | `time` | `i BETWEEN -2147483648 AND 2147483647` | the same, a wrong field null in the kernel | not emitted: make_timestamp of six fields, on an x86 host whose 64-bit species have two lanes or fewer: the kernel checks a decimal and the range of each field there by masks, which C2 does not lower, as in the forms of a date and a time, which ran slower than the row path (VARKA-710) |
| `CAST(t AS TIMESTAMP_NTZ)` | `time` | `if(t IS NULL, NULL, try_make_timestamp_ntz(current_date(), t) IS NOT NULL)` | the query's current date at the time of day: the optimizer rewrites the cast to make_timestamp_ntz of the date literal | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |

#### TIMESTAMP in the session time zone

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `hour(ltzy)` | `zone` |  | the instant plus the zone's offset, then the TIMESTAMP_NTZ field: the instant itself under UTC, its sum with up to a day under a fixed offset, and in a zone whose offset changes up to eight steps a batch, in the least form that covers the batch; a batch that spans more reads the zone's table from 1900 to 2100, or goes to the row engine | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `minute(ltzy)` | `zone` |  | as hour(ltzy) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `second(ltzy)` | `zone` |  | as hour(ltzy) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ltzy AS DATE)` | `zone` |  | the local date: the instant plus the zone's offset, floor-divided by a day; it cannot fail in any mode | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ltzy AS TIMESTAMP_NTZ)` | `zone` |  | the local time itself, in the forms of hour(ltzy) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ltzy AS TIME(6))` | `zone` |  | the nanosecond of the local day, as CAST(ntz AS TIME(6)) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ltzy AS TIME(3))` | `zone` |  | truncated to milliseconds, as CAST(ntz AS TIME(3)) | not emitted: a TIMESTAMP cast to a TIME below microsecond precision, on an x86 host whose 64-bit species have two lanes or fewer: the kernel divides by a long constant to truncate, as the cast of a TIMESTAMP_NTZ does, whose fused form ran slower than the row path there (VARKA-709) |
| `CAST(ntzy AS TIMESTAMP)` | `zone` |  | the local time less the zone's offset: the earlier one for a time the clocks repeated, and the one before the change for a time they skipped; the column itself under UTC, one sum under a fixed offset, and the forms of hour(ltzy) in a zone whose offset changes, its table being of local times | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(dy AS TIMESTAMP)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991` | the instant the day begins: its midnight less the zone's offset, and for a midnight that the clocks skipped the end of the gap; as CAST(ntzy AS TIMESTAMP) in the forms it takes, and left to the row engine on an x86 host of two 64-bit lanes in a zone whose offset changes | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `from_utc_timestamp(ltzy, 'America/Los_Angeles')` | `zone` |  | the instant plus the literal zone's offset, whatever the session's zone is; in the forms of hour(ltzy) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `to_utc_timestamp(ltzy, 'America/Los_Angeles')` | `zone` |  | the value read as a local time of the literal zone, less its offset; a repeated and a skipped time as in CAST(ntzy AS TIMESTAMP) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hour(from_utc_timestamp(ltzy, 'Asia/Kathmandu'))` | `zone` |  | a field in the session's zone over a conversion in another: a kernel holds both | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `convert_timezone('America/Los_Angeles', 'Europe/Amsterdam', ntzy)` | `zone` |  | the instant of the local time in the first zone, as CAST(ntzy AS TIMESTAMP) finds it, plus the second zone's offset; with no first zone, the session's | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `convert_timezone('America/Los_Angeles', 'Europe/Amsterdam', ltzy)` | `zone` |  | as over ntzy, after CAST(ltzy AS TIMESTAMP_NTZ), which Spark puts under it | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `date_trunc('SECOND', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -106751977 AND 106751977` | the instant less what is past its second, in every zone; so is a cut to a millisecond, and one to a microsecond is the instant | not emitted: date_trunc to a unit under a day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the kernel divides by a long constant twice, the form of time_bucket that ran slower than the row path there (VARKA-790) |
| `date_trunc('MINUTE', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -106751977 AND 106751977` | as date_trunc('DAY', ltzy) | not emitted: date_trunc to a unit under a day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the kernel divides by a long constant twice, the form of time_bucket that ran slower than the row path there (VARKA-790) |
| `date_trunc('HOUR', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -106751977 AND 106751977` | as date_trunc('DAY', ltzy) | not emitted: date_trunc to a unit under a day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the kernel divides by a long constant twice, the form of time_bucket that ran slower than the row path there (VARKA-790) |
| `date_trunc('DAY', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -106751977 AND 106751977` | the local time less its time of day, and back to an instant by the offset the value had where the clocks repeated it; left to the row engine as CAST(dy AS TIMESTAMP) is | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `date_trunc('WEEK', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -106751977 AND 106751977` | as date_trunc('MONTH', ltzy), over the date's Monday | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `date_trunc('MONTH', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | the midnight of the month's first day, as trunc of a date finds it, and back to an instant as from a day; a midnight that the clocks skipped is the end of the gap | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `date_trunc('QUARTER', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | as date_trunc('MONTH', ltzy) | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `date_trunc('YEAR', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | as date_trunc('MONTH', ltzy) | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `hour(ltzy + INTERVAL '1' HOUR)` | `zone` | `if(ltzy IS NULL, NULL, try_add(ltzy, INTERVAL '1' HOUR) IS NOT NULL)` | a zoned field over a computed timestamp: the batch's offsets follow the operand's range, worked out from the column's range (VARKA-688) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `minute(greatest(ltzy, ltzy + INTERVAL '-90' MINUTE))` | `intArithmetic`, `zone` | `if(ltzy IS NULL, NULL, try_add(ltzy, INTERVAL '-90' MINUTE) IS NOT NULL)` | as hour(ltzy + INTERVAL '1' HOUR) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `ltzy + INTERVAL '1' DAY` | `zone` | `if(ltzy IS NULL, NULL, try_add(ltzy, INTERVAL '1' DAY) IS NOT NULL)` | a calendar day in the zone: the local time moved by it, and back to an instant by the offset the value had where the clocks repeated it; left to the row engine as CAST(dy AS TIMESTAMP) is | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `ltzy + INTERVAL '-1 02:30:00' DAY TO SECOND` | `zone` | `if(ltzy IS NULL, NULL, try_add(ltzy, INTERVAL '-1 02:30:00' DAY TO SECOND) IS NOT NULL)` | the whole days as above, then the rest of the interval on the instant | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `year(ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | the date in the zone, held to the calendar lowering's range as year(ntz) is | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `quarter(ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `month(ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `day(ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `dayofyear(ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `dayofweek(ltzy)` | `calendar`, `zone` |  | the day of the week of the local date; exact over every day, so no guard | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `weekday(ltzy)` | `calendar`, `zone` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `extract(DAYOFWEEK_ISO FROM ltzy)` | `calendar`, `zone` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `weekofyear(ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `extract(YEAROFWEEK FROM ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `last_day(ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `next_day(ltzy, 'MONDAY')` | `calendar`, `zone` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `trunc(ltzy, 'YEAR')` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `trunc(ltzy, 'QUARTER')` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `trunc(ltzy, 'MONTH')` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `trunc(ltzy, 'WEEK')` | `calendar`, `zone` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `datediff(ltzy, dy)` | `calendar`, `zone` | `CAST(unix_date(CAST(ltzy AS DATE)) AS BIGINT) - unix_date(dy) BETWEEN -2147483648 AND 2147483647` | the days between the local date and a date | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `date_diff(ltzy, dy)` | `calendar`, `zone` | `CAST(unix_date(CAST(ltzy AS DATE)) AS BIGINT) - unix_date(dy) BETWEEN -2147483648 AND 2147483647` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `date_add(ltzy, 1)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) < 2147483647` | the local date and a day; a DATE, not the instant ltzy + INTERVAL '1' DAY gives | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `date_sub(ltzy, 1)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) > -2147483648` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `dateadd(ltzy, 7)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) <= 2147483640` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `add_months(ltzy, 1)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | the guarded local date moved by a month; a DATE | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `add_months(ltzy, i)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643 AND i BETWEEN -24576 AND 24564` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `ltzy - TIMESTAMP '2021-06-01 00:00:00'` | `zone` | `if(ltzy IS NULL, NULL, try_subtract(ltzy, TIMESTAMP '2021-06-01 00:00:00') IS NOT NULL)` | the difference of the two local times, checked, so that a day in which the clocks move is one day; the difference of the instants in a zone of one offset | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `ltzy - INTERVAL '1' DAY` | `interval`, `zone` | `if(ltzy IS NULL, NULL, try_subtract(ltzy, INTERVAL '1' DAY) IS NOT NULL)` | as ltzy + INTERVAL '1' DAY, by the negated literal | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `ltzy - dy` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991` | the date is the instant at which it begins in the zone, as CAST(dy AS TIMESTAMP), and is left to the row engine as that is | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampdiff(HOUR, TIMESTAMP '2021-06-01 00:00:00', ltzy)` | `zone` | `if(ltzy IS NULL, NULL, try_subtract(ltzy, TIMESTAMP '2021-06-01 00:00:00') IS NOT NULL)` | the difference's whole days, then the hours in the rest; each quotient is truncated toward zero | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `timestampdiff(HOUR, dy, ltzy)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991` | from the instant at which the date begins | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampdiff(DAY, dy, ltzy)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991` | the difference of the local times over a day, truncated toward zero | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampdiff(WEEK, dy, ltzy)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991` |  | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampdiff(MICROSECOND, dy, ltzy)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991` | the difference itself | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampdiff(MONTH, TIMESTAMP '2019-08-20 12:00:00', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | the whole months from the start's local date to the day its whole days end on, both guarded as year(ltzy)'s is; where a long vector has two lanes a comparison of it is past the chain cap | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `timestampdiff(QUARTER, ltzy, TIMESTAMP '2019-08-20 12:00:00')` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | three months, truncated toward zero | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `timestampdiff(YEAR, TIMESTAMP '2019-08-20 12:00:00', ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | twelve months, truncated toward zero | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `timestampdiff(MONTH, dy, ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643 AND unix_date(dy) BETWEEN -5394207 AND 11382643` | from the instant at which the date begins; past the chain cap where a long vector has two lanes | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `months_between(ltzy, TIMESTAMP '2021-06-01 00:00:00')` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | the months between the local dates and a fraction of 31 days for the rest, by Spark's operations on doubles; past the chain cap where a long vector has two lanes | not emitted: months_between, on an x86 host whose 64-bit species have two lanes or fewer: its rounding compares and blends double lanes under a mask, which C2 does not lower there, and without AVX512DQ it divides by a long constant twice for each timestamp, the form of time_bucket that ran slower than the row path there (VARKA-790) |
| `ltzy + (ntzy - TIMESTAMP_NTZ '2021-06-01 00:00:00')` | `time`, `zone` | `if(ltzy IS NULL OR ntzy IS NULL, NULL, try_add(ltzy, ntzy - TIMESTAMP_NTZ '2021-06-01 00:00:00') IS NOT NULL)` | an interval that differs by row: its whole days, truncated toward zero, move the local time, and its rest the instant | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `ltzy - (ntzy - TIMESTAMP_NTZ '2021-06-01 00:00:00')` | `interval`, `time`, `zone` | `if(ltzy IS NULL OR ntzy IS NULL, NULL, try_subtract(ltzy, ntzy - TIMESTAMP_NTZ '2021-06-01 00:00:00') IS NOT NULL)` | the sum with the interval's checked negation | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampadd(DAY, unix_date(dy) - 18628, ltzy)` | `calendar`, `intArithmetic`, `zone` | `if(ltzy IS NULL OR dy IS NULL, NULL, try_add(ltzy, try_multiply(INTERVAL '1' DAY, unix_date(dy) - 18628)) IS NOT NULL)` | a count of calendar days in the zone, guarded to the products by a day that a long holds | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampadd(WEEK, 1, ltzy)` | `zone` | `if(ltzy IS NULL, NULL, try_add(ltzy, INTERVAL '7' DAY) IS NOT NULL)` | as ltzy + INTERVAL '7' DAY | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `make_timestamp(dy, t)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991 AND if(dy IS NULL OR t IS NULL, NULL, try_make_timestamp_ntz(dy, t) IS NOT NULL)` | the local time make_timestamp_ntz makes, and then the instant in the session zone, as the cast of a TIMESTAMP_NTZ has it | not emitted: make_timestamp over a date that is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the kernel guards the date's range on the long lane as make_timestamp_ntz does, whose fused form ran slower than the row path there (VARKA-710) |
| `make_timestamp(dy, t, 'America/Los_Angeles')` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991 AND if(dy IS NULL OR t IS NULL, NULL, try_make_timestamp_ntz(dy, t) IS NOT NULL)` | as make_timestamp(dy, t), in the literal zone | not emitted: make_timestamp over a date that is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the kernel guards the date's range on the long lane as make_timestamp_ntz does, whose fused form ran slower than the row path there (VARKA-710) |
| `make_timestamp(dy)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991` | the time is midnight; one that the clocks skipped moves later by the length of the gap, where CAST(dy AS TIMESTAMP) is the end of the gap | not emitted: make_timestamp over a date that is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the kernel guards the date's range on the long lane as make_timestamp_ntz does, whose fused form ran slower than the row path there (VARKA-710) |
| `make_timestamp_ltz(dy, t)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991 AND if(dy IS NULL OR t IS NULL, NULL, try_make_timestamp_ntz(dy, t) IS NOT NULL)` | as make_timestamp(dy, t) | not emitted: make_timestamp over a date that is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the kernel guards the date's range on the long lane as make_timestamp_ntz does, whose fused form ran slower than the row path there (VARKA-710) |
| `try_make_timestamp(dy, t)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991 AND if(dy IS NULL OR t IS NULL, NULL, try_make_timestamp_ntz(dy, t) IS NOT NULL)` | as make_timestamp(dy, t); of a date and a time Spark's try_ form raises as the plain one does | not emitted: make_timestamp over a date that is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the kernel guards the date's range on the long lane as make_timestamp_ntz does, whose fused form ran slower than the row path there (VARKA-710) |
| `try_make_timestamp_ltz(dy, t)` | `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991 AND if(dy IS NULL OR t IS NULL, NULL, try_make_timestamp_ntz(dy, t) IS NOT NULL)` | as try_make_timestamp(dy, t) | not emitted: make_timestamp over a date that is not a literal, on an x86 host whose 64-bit species have two lanes or fewer: the kernel guards the date's range on the long lane as make_timestamp_ntz does, whose fused form ran slower than the row path there (VARKA-710) |
| `make_timestamp(2021, i, i, i, i, i)` | `decimalCast`, `zone` | `i BETWEEN 1 AND 12` | the local time make_timestamp_ntz makes of six fields, and then the instant in the session zone | not emitted: make_timestamp of six fields, on an x86 host whose 64-bit species have two lanes or fewer: the kernel checks a decimal and the range of each field there by masks, which C2 does not lower, as in the forms of a date and a time, which ran slower than the row path (VARKA-710) |
| `make_timestamp_ltz(2021, i, i, i, i, i)` | `decimalCast`, `zone` | `i BETWEEN 1 AND 12` | as make_timestamp(2021, i, i, i, i, i) | not emitted: make_timestamp of six fields, on an x86 host whose 64-bit species have two lanes or fewer: the kernel checks a decimal and the range of each field there by masks, which C2 does not lower, as in the forms of a date and a time, which ran slower than the row path (VARKA-710) |
| `try_make_timestamp(2021, i, 1, i, i, i)` | `decimalCast`, `zone` | `i BETWEEN -2147483648 AND 2147483647` | the same, a wrong field null in the kernel | not emitted: make_timestamp of six fields, on an x86 host whose 64-bit species have two lanes or fewer: the kernel checks a decimal and the range of each field there by masks, which C2 does not lower, as in the forms of a date and a time, which ran slower than the row path (VARKA-710) |
| `try_make_timestamp(2021, i, 1, i, i, i, 'America/Los_Angeles')` | `decimalCast`, `zone` | `i BETWEEN -2147483648 AND 2147483647` | the same, in the literal zone | not emitted: make_timestamp of six fields, on an x86 host whose 64-bit species have two lanes or fewer: the kernel checks a decimal and the range of each field there by masks, which C2 does not lower, as in the forms of a date and a time, which ran slower than the row path (VARKA-710) |
| `try_make_timestamp_ltz(2021, i, 1, i, i, i)` | `decimalCast`, `zone` | `i BETWEEN -2147483648 AND 2147483647` | as try_make_timestamp(2021, i, 1, i, i, i) | not emitted: make_timestamp of six fields, on an x86 host whose 64-bit species have two lanes or fewer: the kernel checks a decimal and the range of each field there by masks, which C2 does not lower, as in the forms of a date and a time, which ran slower than the row path (VARKA-710) |
| `CAST(t AS TIMESTAMP)` | `zone` | `if(t IS NULL, NULL, try_make_timestamp_ntz(current_date(), t) IS NOT NULL)` | the query's current date at the time of day: the optimizer rewrites the cast to make_timestamp of the date literal | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `extract(SECOND FROM ltzy)` | `zone` |  | the microseconds of the local minute, the unscaled value of a DECIMAL(8, 6) | not emitted: extract(SECOND) of a timestamp, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form stores a DECIMAL by two-vector rearranges, which C2 does not lower there, and that form ran no faster than the row path (VARKA-699) |
| `extract(YEAR FROM ltzy)` | `calendar`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | as year(ltzy) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `time_bucket(INTERVAL '15' MINUTE, ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -106751977 AND 106751977` | counted from the origin's instant, so it reads no zone: the TIMESTAMP_NTZ kernel. So is any width under a day, and one of days in a zone of one offset | not emitted: time_bucket of a timestamp by a width under a day that divides it, or by more than one whole day, or by months from an origin with a time of day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form divides by a long constant twice, and that form ran slower than the row path there (VARKA-790) |
| `time_bucket(INTERVAL '7' DAY, ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -106751959 AND 106751959` | a whole number of days on the clock from the origin's local time: of the bucket the local time falls in and its two neighbours, each start back to an instant by the origin's offset, the last one not past the row's | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `time_bucket(INTERVAL '1' MONTH, ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -747986 AND 747651` | as time_bucket(INTERVAL '1' MONTH, ntz) over the local time, but the two starts are instants by the origin's offset before the later one is compared with the row's; past the chain cap where a long vector has two lanes | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `ltzy + INTERVAL '1' MONTH` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | the local date moved by add_months and the time of day kept, and back to an instant as ltzy + INTERVAL '1' DAY is | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `ltzy - INTERVAL '1' MONTH` | `interval`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | as ltzy + INTERVAL '1' MONTH, by the negated literal | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `ltzy - CAST(hour(t) - 12 AS INTERVAL MONTH)` | `interval`, `time`, `intArithmetic`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643 AND hour(t) - 12 BETWEEN -24564 AND 24576` | a count that differs by row, negated and held to the range of the month arithmetic | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampadd(MONTH, hour(t) - 12, ltzy)` | `time`, `intArithmetic`, `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643 AND hour(t) - 12 BETWEEN -24576 AND 24564` | a count of months, held to that range | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampadd(QUARTER, 1, ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | as ltzy + INTERVAL '3' MONTH | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampadd(YEAR, -1, ltzy)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | as ltzy - INTERVAL '12' MONTH | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `hour(ltzy + INTERVAL '1' MONTH)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | the sum, and hour(ltzy) of it; under another expression past the chain cap where a long vector has two lanes | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `CAST(date_trunc('MONTH', ltzy) AS DATE)` | `zone` | `unix_date(CAST(ltzy AS DATE)) BETWEEN -5394207 AND 11382643` | the cut, and the local date of it; past the chain cap where a long vector has two lanes | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `timestampadd(HOUR, i, ts)` | `intArithmetic`, `zone` | `if(ts IS NULL OR i IS NULL, NULL, try_add(ts, try_multiply(INTERVAL '1' HOUR, i)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(HOUR, l, ts)` | `zone` | `l BETWEEN -2562047788 AND 2562047788 AND if(ts IS NULL OR l IS NULL, NULL, try_add(ts, try_multiply(INTERVAL '1' HOUR, l)) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |

#### TIMESTAMP in the session time zone, in a condition

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `hour(ltzy) > 12` | `predicate`, `zone` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(ltzy AS DATE) = d` | `predicate`, `zone` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(ltzy AS TIME(6)) < TIME'12:00:00'` | `predicate`, `zone` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(ntzy AS TIMESTAMP) < ltzy` | `predicate`, `zone` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(dy AS TIMESTAMP) <= ltzy` | `predicate`, `zone` | `unix_date(dy) BETWEEN -106751991 AND 106751991` |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### TIMESTAMP_NTZ fields in a condition

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `hour(ntz) > 12` | `time`, `predicate` |  | the time of day needs no guard | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(ntz AS TIME(3)) < TIME'12:00:00'` | `time`, `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `year(ntz) = 2021` | `calendar`, `predicate`, `intArithmetic` | `unix_date(CAST(ntz AS DATE)) BETWEEN -5394207 AND 11382643` |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `dayofweek(ntz) = 2` | `calendar`, `predicate`, `intArithmetic` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### Null family on floating columns

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `nvl(x, x2)` | `condition` |  | rewritten to coalesce(x, x2) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `ifnull(x, x2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(x, x2, x)` | `predicate`, `condition` |  | rewritten to if(x IS NOT NULL, x2, x) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(x, x2)` | `predicate`, `condition` |  | rewritten to if(x = x2, NULL, x): NaN equals NaN and -0.0 equals 0.0, and the null is the lane's zero with its validity clear, so the kernel is masked-only | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN x < x2 THEN x END` | `predicate`, `condition` |  | the missing ELSE is the null of the floating lane | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(x IS NULL, x2, NULL)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullifzero(x)` | `predicate`, `condition`, `floatingCast` |  | rewritten to if(x = 0, NULL, x): -0.0 is zero, NaN is not | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `zeroifnull(x)` | `condition`, `floatingCast` |  | rewritten to coalesce(x, 0) | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl(f, f2)` | `condition` |  | rewritten to coalesce(f, f2) | vector |
| `ifnull(f, f2)` | `condition` |  |  | vector |
| `nvl2(f, f2, f)` | `predicate`, `condition` |  | rewritten to if(f IS NOT NULL, f2, f) | vector |
| `nullif(f, f2)` | `predicate`, `condition` |  | rewritten to if(f = f2, NULL, f): NaN equals NaN and -0.0 equals 0.0, and the null is the lane's zero with its validity clear, so the kernel is masked-only | vector |
| `CASE WHEN f < f2 THEN f END` | `predicate`, `condition` |  | the missing ELSE is the null of the floating lane | vector |
| `if(f IS NULL, f2, NULL)` | `predicate`, `condition` |  |  | vector |
| `nullifzero(f)` | `predicate`, `condition` |  | rewritten to if(f = 0, NULL, f), whose CAST(f AS DOUBLE) = 0.0D the optimizer unwraps to f = 0.0F, exact since the widening is: -0.0 is zero, NaN is not; the differential runs that unwrapped form | vector |

#### Null family predicates on floating columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `x BETWEEN x2 AND 5.5D` | `predicate` |  | two comparisons in Spark's order and an AND: a NaN is above every bound | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(x, x2)` | `predicate` |  | rewritten to the null-safe equality, under the lane's equality | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `f BETWEEN f2 AND 5.5F` | `predicate` |  | two comparisons in Spark's order and an AND: a NaN is above every bound | vector |
| `equal_null(f, f2)` | `predicate` |  | rewritten to the null-safe equality, under the lane's equality | vector |

#### Null family on TIMESTAMP_NTZ columns

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `nvl(ntz, ntz2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `ifnull(ntz, ntz2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(ntz, ntz2, ntz)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(ntz, ntz2)` | `predicate`, `condition` |  | the long lane's null: the NTZ is its microseconds | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN ntz < ntz2 THEN ntz END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Null family predicates on TIMESTAMP_NTZ columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `ntz BETWEEN ntz2 AND TIMESTAMP_NTZ '2100-01-01 00:00:00'` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(ntz, ntz2)` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### TIMESTAMP columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `ts < ts2` | `predicate` |  | an instant is its microseconds since the epoch on the long lane; a comparison reads no time zone, so this is the kernel of ntz < ntz2 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts <= ts2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts > ts2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts >= ts2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts = ts2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts = TIMESTAMP '2021-06-01 12:00:00Z'` | `predicate` |  | a TIMESTAMP literal takes a slot in the long lane's table; the analyzer fixed its instant | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts <=> ts2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts IN (TIMESTAMP '2021-06-01 12:00:00Z', TIMESTAMP '1969-12-31 18:00:00Z')` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts IN (11 to 16 TIMESTAMP literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts IS NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ts IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### TIMESTAMP columns choosing values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `greatest(ts, ts2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(ts, ts2)` | `intArithmetic` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN ts < ts2 THEN ts ELSE ts2 END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(ts IS NULL, ts2, ts)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `coalesce(ts, ts2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Casts of TIMESTAMP columns to integral types

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(ts AS BIGINT)` | `time` |  | the seconds rounded down, exact over every long: the shifted count is split in two and one bounded division taken; no mode can fail | not emitted: a TIMESTAMP cast to an integral type, on an x86 host whose 64-bit species have two lanes or fewer: the range guard of a type narrower than BIGINT is a long-lane mask, which C2 does not lower there, and without AVX512DQ no run has shown the fused form faster than the row path there (VARKA-669) |
| `CAST(ts AS INT)` | `time` | `ts BETWEEN TIMESTAMP '1901-12-13 20:45:52Z' AND TIMESTAMP '2038-01-19 03:14:07.999999Z'` | the seconds under the int's range guard, which raises under ANSI and nulls under the legacy mode | not emitted: a TIMESTAMP cast to an integral type, on an x86 host whose 64-bit species have two lanes or fewer: the range guard of a type narrower than BIGINT is a long-lane mask, which C2 does not lower there, and without AVX512DQ no run has shown the fused form faster than the row path there (VARKA-669) |
| `CAST(ts AS SMALLINT)` | `time` | `ts BETWEEN TIMESTAMP '1969-12-31 14:53:52Z' AND TIMESTAMP '1970-01-01 09:06:07.999999Z'` | the seconds under the short's range guard | not emitted: a TIMESTAMP cast to an integral type, on an x86 host whose 64-bit species have two lanes or fewer: the range guard of a type narrower than BIGINT is a long-lane mask, which C2 does not lower there, and without AVX512DQ no run has shown the fused form faster than the row path there (VARKA-669) |
| `try_cast(ts AS TINYINT)` | `time` |  | the nulling guard over the byte's range | not emitted: a TIMESTAMP cast to an integral type, on an x86 host whose 64-bit species have two lanes or fewer: the range guard of a type narrower than BIGINT is a long-lane mask, which C2 does not lower there, and without AVX512DQ no run has shown the fused form faster than the row path there (VARKA-669) |

#### Casts of integral columns to TIMESTAMP

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(l AS TIMESTAMP)` | `time` |  | the product with a million, and an end of the long past it, as Spark saturates in every mode | not emitted: a BIGINT cast to a TIMESTAMP, on an x86 host whose 64-bit species have two lanes or fewer: the selects that keep the product at the ends of a long read long-lane masks, which C2 does not lower there (VARKA-669) |
| `CAST(i AS TIMESTAMP)` | `time` |  | one multiply, which an int cannot take past a long | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(s1 AS TIMESTAMP)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(y1 AS TIMESTAMP)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |

#### Null family on TIMESTAMP columns

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `nvl(ts, ts2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `ifnull(ts, ts2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(ts, ts2, ts)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(ts, ts2)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN ts < ts2 THEN ts END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Null family predicates on TIMESTAMP columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `ts BETWEEN ts2 AND TIMESTAMP '2100-01-01 00:00:00Z'` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(ts, ts2)` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### equal_null on every other type

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `equal_null(y1, y2)` | `predicate` |  |  | vector |
| `equal_null(s1, s2)` | `predicate` |  |  | vector |
| `equal_null(i, 5)` | `predicate` |  |  | vector |
| `equal_null(t, t2)` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(dt, dt2)` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(ym, INTERVAL '1-2' YEAR TO MONTH)` | `predicate` |  |  | vector |

#### Null family on BOOLEAN columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `nvl(b, b2)` | `predicate` |  | rewritten to coalesce(b, b2) | vector |
| `ifnull(b, b2)` | `predicate` |  |  | vector |
| `nvl2(b, b2, b)` | `predicate` |  |  | vector |
| `nullif(b, b2)` | `predicate` |  | rewritten to if(b = b2, NULL, b): a boolean choice with a null arm | vector |
| `b BETWEEN b2 AND b` | `predicate` |  | false before true: two orderings and an AND | vector |
| `equal_null(b, b2)` | `predicate` |  |  | vector |

#### Null family on DECIMAL columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `nvl(d9, d9s4) > d9b` | `predicate`, `condition` |  | rewritten to coalesce at DECIMAL(11, 4), d9 times 10^2, against d9b rescaled the same way | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ifnull(d9, d9b) IS NULL` | `predicate`, `condition` |  | null where both operands are | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nvl2(d9, d9b, d9s4) < d9` | `predicate`, `condition` |  | rewritten to if(d9 IS NOT NULL, d9b, d9s4) at DECIMAL(11, 4) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullif(d9, d9b) IS NULL` | `predicate`, `condition` |  | rewritten to if(d9 = d9b, NULL, d9): the null branch's validity is false, so the test is true where the two are equal or d9 is null | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullif(d9, d9s4) > 0.00` | `predicate`, `condition` |  | the equality at DECIMAL(11, 4), the choice and its null at d9's DECIMAL(9, 2); a kernel holding the null takes the masked body | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullif(d18, d18b) <=> d18` | `predicate`, `condition` |  | the null-safe equality reads the null branch as null | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullifzero(d9) IS NOT NULL` | `predicate`, `condition` |  | rewritten to if(d9 = 0, NULL, d9): the int zero is DECIMAL(1, 0) as the literal needs, cast to the column's type and folded | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullifzero(d16s9) < d9s4` | `predicate`, `condition` |  | compared at DECIMAL(16, 9): d9s4 times 10^5 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `zeroifnull(d9) = 0.00` | `predicate`, `condition` |  | rewritten to coalesce(d9, 0) at DECIMAL(12, 2), where the int zero widens as DECIMAL(10, 0) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `zeroifnull(d18) >= d18b` | `predicate`, `condition` |  | DECIMAL(18, 2): sixteen integral digits hold the zero's ten | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `zeroifnull(d38) = d38b` | `predicate`, `condition` |  | DECIMAL(38, 2), past 18 digits: the coalesce over the lane pair | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `zeroifnull(d16s9) < d16s9` | `predicate`, `condition` |  | DECIMAL(19, 9), where the zero's ten integral digits pass 18 digits: the pair coalesce too | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CASE WHEN d9 < d9b THEN d9 END IS NULL` | `predicate`, `condition` |  | the missing ELSE is the decimal null | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CASE WHEN d9 < d9b THEN d9s4 END > d9` | `predicate`, `condition` |  | the choice at DECIMAL(9, 4), compared at DECIMAL(11, 4) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `if(d9 IS NULL, d9b, NULL) = d9b` | `predicate`, `condition` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 BETWEEN d9b AND d9s4` | `predicate` |  | two comparisons and an AND, the upper one at DECIMAL(11, 4) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 BETWEEN 0.00 AND d18b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(d9, d9s4)` | `predicate` |  | rewritten to d9 <=> d9s4 at DECIMAL(11, 4) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(d18, d18b)` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### Conversions with the epoch

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `timestamp_seconds(l)` | `time` | `l BETWEEN -9223372036854 AND 9223372036854` | multiplyExact in every mode: the count guarded to the seconds whose microseconds a long holds, then one multiply | not emitted: timestamp_seconds or timestamp_millis of a BIGINT, DOUBLE or FLOAT, on an x86 host whose 64-bit species have two lanes or fewer: its range guard is a mask of a 64-bit lane, which C2 does not lower there, so the kernel would run the Vector API's Java fallback (VARKA-667) |
| `timestamp_seconds(i)` | `time` |  | an int column, widened; its product cannot leave a long, so no guard | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_seconds(s1)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_seconds(y1)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_seconds(x)` | `time` | `x BETWEEN -2251799813.0D AND 2251799813.0D OR isnan(x) OR abs(x) = CAST('Infinity' AS DOUBLE)` | NaN and the infinities null, any other value times 10^6 in the double lane and truncated to a long, saturating in every mode; below emit level 3 a batch past 2^51 microseconds is declined; declined at an unknown level | not emitted: timestamp_seconds or timestamp_millis of a BIGINT, DOUBLE or FLOAT, on an x86 host whose 64-bit species have two lanes or fewer: its range guard is a mask of a 64-bit lane, which C2 does not lower there, so the kernel would run the Vector API's Java fallback (VARKA-667) |
| `timestamp_seconds(f)` | `time` | `f BETWEEN -2251799808.0F AND 2251799808.0F OR isnan(f) OR abs(f) = CAST('Infinity' AS FLOAT)` | the float widened exactly, then the same | not emitted: timestamp_seconds or timestamp_millis of a BIGINT, DOUBLE or FLOAT, on an x86 host whose 64-bit species have two lanes or fewer: its range guard is a mask of a 64-bit lane, which C2 does not lower there, so the kernel would run the Vector API's Java fallback (VARKA-667) |
| `timestamp_millis(l)` | `time` | `l BETWEEN -9223372036854775 AND 9223372036854775` | the same guard at the milliseconds | not emitted: timestamp_seconds or timestamp_millis of a BIGINT, DOUBLE or FLOAT, on an x86 host whose 64-bit species have two lanes or fewer: its range guard is a mask of a 64-bit lane, which C2 does not lower there, so the kernel would run the Vector API's Java fallback (VARKA-667) |
| `timestamp_millis(i)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_millis(s1)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_millis(y1)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_micros(l)` | `time` |  | the count itself | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_micros(i)` | `time` |  | the int column widened | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_micros(s1)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestamp_micros(y1)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `unix_seconds(ts)` | `time` |  | the floor division by 10^6 over every long: the shifted count is split in two and one bounded division taken | not emitted: unix_seconds or unix_millis, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `unix_seconds(ntz)` | `time` |  |  | not emitted: unix_seconds or unix_millis, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `unix_millis(ts)` | `time` |  | the same split at 10^3 | not emitted: unix_seconds or unix_millis, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `unix_millis(ntz)` | `time` |  |  | not emitted: unix_seconds or unix_millis, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `unix_micros(ts)` | `time` |  | the microseconds themselves | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `unix_micros(ntz)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |

#### DOUBLE columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `x < x2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x <= x2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x > x2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x >= x2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x = x2` | `predicate` |  | NaN equals NaN, and -0.0 equals 0.0 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x <> x2` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x <=> x2` | `predicate` |  | null-safe equality under the lane's own equality | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x < 1.5D` | `predicate` |  | the literal is its bits in the table of the lane's width; a literal that is not NaN needs no NaN test, so this is the bare IEEE compare | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x = 1.5D` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x <= 1.5D` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x > 1.5D` | `predicate` |  | the IEEE <= negated, so a NaN is above the literal | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x >= 0.0D` | `predicate` |  | the IEEE < negated; -0.0 and 0.0 are one value | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x <> 0.0D` | `predicate` |  | the IEEE = negated | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `1.5D < x` | `predicate` |  | a literal on the left is the swapped compare | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x = CAST('NaN' AS DOUBLE)` | `predicate` |  | true where the IEEE x <= Infinity is false, so NaN alone; no NaN test | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x < CAST('NaN' AS DOUBLE)` | `predicate` |  | the IEEE x <= Infinity: every value but NaN | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x IN (1.5D, -2.5D, 0.0D, CAST('NaN' AS DOUBLE))` | `predicate` |  | an equality chain under the lane's equality | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x IN (11 literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `isnan(x)` | `predicate` |  | never null: false on a null row | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x IS NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DOUBLE columns choosing values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `greatest(x, x2)` | `intArithmetic` |  | Spark's order, the first of two equal operands kept | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(x, x2)` | `intArithmetic` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nanvl(x, x2)` | `condition` |  | an IF over isnan, null where the first operand is | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN x < x2 THEN x ELSE x2 END` | `predicate`, `condition` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(x IS NULL, x2, x)` | `predicate`, `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `coalesce(x, x2)` | `condition` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### FLOAT columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `f < f2` | `predicate` |  |  | vector |
| `f <= f2` | `predicate` |  |  | vector |
| `f > f2` | `predicate` |  |  | vector |
| `f >= f2` | `predicate` |  |  | vector |
| `f = f2` | `predicate` |  | NaN equals NaN, and -0.0 equals 0.0 | vector |
| `f <> f2` | `predicate` |  |  | vector |
| `f <=> f2` | `predicate` |  | null-safe equality under the lane's own equality | vector |
| `f < 1.5F` | `predicate` |  | the literal is its bits in the table of the lane's width; a literal that is not NaN needs no NaN test, so this is the bare IEEE compare | vector |
| `f = 1.5F` | `predicate` |  |  | vector |
| `f <= 1.5F` | `predicate` |  |  | vector |
| `f > 1.5F` | `predicate` |  | the IEEE <= negated, so a NaN is above the literal | vector |
| `f >= 0.0F` | `predicate` |  | the IEEE < negated; -0.0 and 0.0 are one value | vector |
| `f <> 0.0F` | `predicate` |  | the IEEE = negated | vector |
| `1.5F < f` | `predicate` |  | a literal on the left is the swapped compare | vector |
| `f = CAST('NaN' AS FLOAT)` | `predicate` |  | true where the IEEE f <= Infinity is false, so NaN alone; no NaN test | vector |
| `f < CAST('NaN' AS FLOAT)` | `predicate` |  | the IEEE f <= Infinity: every value but NaN | vector |
| `f IN (1.5F, -2.5F, 0.0F, CAST('NaN' AS FLOAT))` | `predicate` |  | an equality chain under the lane's equality | vector |
| `f IN (11 literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet and fuses the same way | vector |
| `isnan(f)` | `predicate` |  | never null: false on a null row | vector |
| `f IS NULL` | `predicate` |  |  | vector |
| `f IS NOT NULL` | `predicate` |  |  | vector |

#### FLOAT columns choosing values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `greatest(f, f2)` | `intArithmetic` |  | Spark's order, the first of two equal operands kept | vector |
| `least(f, f2)` | `intArithmetic` |  |  | vector |
| `nanvl(f, f2)` | `condition` |  | an IF over isnan, null where the first operand is | vector |
| `CASE WHEN f < f2 THEN f ELSE f2 END` | `predicate`, `condition` |  |  | vector |
| `if(f IS NULL, f2, f)` | `predicate`, `condition` |  |  | vector |
| `coalesce(f, f2)` | `condition` |  |  | vector |

#### Floating arithmetic

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `x + x2` | `floatingArithmetic` |  | the IEEE sum in every mode: an infinity or a NaN is an answer | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `x - x2` | `floatingArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `x * x2` | `floatingArithmetic` |  | no multiply and add is contracted into an FMA | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `x / x2` | `floatingArithmetic` | `CASE WHEN x IS NOT NULL THEN x2 <> 0.0D END` | a zero divisor of either sign raises under ANSI, so the batch declines and the row engine raises; the legacy mode and try_divide answer null | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `x / 3.0D` | `floatingArithmetic` |  | a non-zero literal divisor has no zero test | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `1.5D - x` | `floatingArithmetic` |  | a literal on the left | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `try_divide(x, x2)` | `floatingArithmetic` |  | the legacy division: null on a zero divisor in every mode | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `try_add(x, x2)` | `floatingArithmetic` |  | the same sum: a floating sum has no overflow | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `try_multiply(x, x2)` | `floatingArithmetic` |  | the same product | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `try_subtract(f, f2)` | `floatingArithmetic` |  | the same difference | vector |
| `try_subtract(x, x2)` | `floatingArithmetic` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `try_add(f, f2)` | `floatingArithmetic` |  |  | vector |
| `try_multiply(f, f2)` | `floatingArithmetic` |  |  | vector |
| `(x + x2) * x2 - x` | `floatingArithmetic` |  | the floating baseline's chain | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `-x` | `floatingArithmetic` |  | the sign bit flipped, a NaN's payload kept | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `abs(x)` | `floatingArithmetic` |  | the sign bit cleared, a NaN's payload kept | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `try_abs(x)` | `floatingArithmetic` |  | a double cannot overflow, so `try_abs` is `abs` | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `try_negative(x)` | `floatingArithmetic` |  | a double cannot overflow, so `try_negative` is `-x` | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `sqrt(x)` | `floatingArithmetic` |  | IEEE's correctly rounded square root, Math.sqrt's bits | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `signum(x)` | `floatingArithmetic` |  | both zeros and NaN answer themselves, as Math.signum does | not emitted: signum of a floating operand, on an x86 host whose 64-bit species have two lanes or fewer: its value is built from NaN tests, compares and blends of double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and that form ran slower than the row path there, 0.2 times (VARKA-798) |
| `degrees(x)` | `floatingArithmetic` |  | one multiply by Math.toDegrees(1.0), which is the JDK's own formula | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `radians(x)` | `floatingArithmetic` |  | one multiply by Math.toRadians(1.0) | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `f + f2` | `floatingArithmetic` |  | the float sum, rounded once | vector |
| `f - f2` | `floatingArithmetic` |  |  | vector |
| `f * f2` | `floatingArithmetic` |  |  | vector |
| `f * 2.5F` | `floatingArithmetic` |  |  | vector |
| `-f` | `floatingArithmetic` |  |  | vector |
| `abs(f)` | `floatingArithmetic` |  |  | vector |
| `try_abs(f)` | `floatingArithmetic` |  |  | vector |
| `try_negative(f)` | `floatingArithmetic` |  |  | vector |

#### Floating arithmetic over other types

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `y1 / i` | `floatingArithmetic`, `floatingCast` | `CASE WHEN y1 IS NOT NULL THEN i <> 0 END` | both operands cast to double, then the double division; a zero divisor of the cast raises under ANSI and is null under the legacy mode | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `s1 / i` | `floatingArithmetic`, `floatingCast` | `CASE WHEN s1 IS NOT NULL THEN i <> 0 END` | a short over an int, each converted exactly | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `x / i` | `floatingArithmetic`, `floatingCast` | `CASE WHEN x IS NOT NULL THEN i <> 0 END` | the int divisor cast beside the double dividend | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `f / f2` | `floatingArithmetic`, `floatingCast` | `CASE WHEN f IS NOT NULL THEN f2 <> 0.0F END` | both floats widened exactly: Spark divides floats as doubles | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `try_divide(i, y1)` | `floatingArithmetic`, `floatingCast` |  | the legacy division over the casts: null on a zero divisor | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `sqrt(i)` | `floatingArithmetic`, `floatingCast` |  | the int converted exactly, then the square root | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `signum(i)` | `floatingArithmetic`, `floatingCast` |  |  | not emitted: signum of a floating operand, on an x86 host whose 64-bit species have two lanes or fewer: its value is built from NaN tests, compares and blends of double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and that form ran slower than the row path there, 0.2 times (VARKA-798) |
| `degrees(i)` | `floatingArithmetic`, `floatingCast` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `sqrt(f)` | `floatingArithmetic`, `floatingCast` |  | the float widened exactly, then the double square root | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `signum(f)` | `floatingArithmetic`, `floatingCast` |  | a float NaN widened keeps its payload, which signum returns | not emitted: signum of a floating operand, on an x86 host whose 64-bit species have two lanes or fewer: its value is built from NaN tests, compares and blends of double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and that form ran slower than the row path there, 0.2 times (VARKA-798) |
| `radians(s1)` | `floatingArithmetic`, `floatingCast` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `signum(ym)` | `floatingArithmetic` |  | the months' sign as a double: (m > 0) - (m < 0) on the int lane, then I2D, so a zero is +0.0 and a null null | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `signum(dt)` | `floatingArithmetic` |  | the microseconds' sign on the long lane, narrowed to the int lane, then I2D: no conversion from a long | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `ym * x` | `interval` | `CAST(ym AS INT) * x > -2147483648.0D - 0.5D AND CAST(ym AS INT) * x < 2147483647.0D + 0.5D` | the double product, guarded to the doubles whose HALF_UP fits the int, truncated by D2I and stepped away from zero at a half; outside the guard, NaN and the infinities among it, the batch declines, as Spark raises | not emitted: a range guard on a DOUBLE lane (the ANSI cast of a DOUBLE to an integral type or of a FLOAT to BIGINT, a year-month interval times a DOUBLE), on x86 host whose 64-bit species have two lanes or fewer: the guard's compares and mask logic are double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and those forms read no faster than the row path there, 0.97 and 0.69 times (VARKA-798) |
| `try_multiply(ym, x)` | `interval` |  | the guard of `ym * x` nulls its lane, exact as it is (`fp_half_up.smt2`) | not emitted: a range guard on a DOUBLE lane (the ANSI cast of a DOUBLE to an integral type or of a FLOAT to BIGINT, a year-month interval times a DOUBLE), on x86 host whose 64-bit species have two lanes or fewer: the guard's compares and mask logic are double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and those forms read no faster than the row path there, 0.97 and 0.69 times (VARKA-798) |
| `try_divide(ym, x)` | `interval` |  | as `ym / x`, with a zero divisor's lane NULL rather than declined | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `ym * f` | `interval` | `CAST(ym AS INT) * CAST(f AS DOUBLE) > -2147483648.0D - 0.5D AND CAST(ym AS INT) * CAST(f AS DOUBLE) < 2147483647.0D + 0.5D` | the float factor widened exactly, then the same rounding | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `ym * 0.5D` | `interval` | `ym BETWEEN INTERVAL '-178956970-8' YEAR TO MONTH AND INTERVAL '178956970-7' YEAR TO MONTH` | a literal factor, every odd month count a tie | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `dt * x` | `interval` | `if(dt IS NULL OR x IS NULL, NULL, try_multiply(dt, x) IS NOT NULL)` | the long count's double product, guarded to the doubles whose HALF_UP fits the long, truncated by D2L and stepped away from zero at a half; each row's own product is the bound (Spark's try_multiply is null where the row engine raises), as a batch of one row sees it | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `dt * f` | `interval` | `if(dt IS NULL OR f IS NULL, NULL, try_multiply(dt, f) IS NOT NULL)` | the float factor widened exactly, then the same | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `try_multiply(dt, x)` | `interval` | `CAST(dt AS BIGINT) BETWEEN -2.2E9 AND 2.2E9 AND if(dt IS NULL OR x IS NULL, NULL, try_multiply(dt, x) IS NULL OR CAST(try_multiply(dt, x) AS BIGINT) BETWEEN -2.2E9 AND 2.2E9)` | as `dt * x`, with the lane where Spark raises NULL; the bounded conversions still decline a count or a product past their window | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `ym / x` | `interval` | `CASE WHEN ym IS NULL THEN CAST(NULL AS BOOLEAN) WHEN x = 0.0D THEN false ELSE CAST(ym AS INT) / x > -2147483648.0D - 0.5D AND CAST(ym AS INT) / x < 2147483647.0D + 0.5D END` | the double quotient, rounded to the months by HALF_UP; a zero divisor of either sign declines its batch | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `ym / f` | `interval` | `CASE WHEN ym IS NULL THEN CAST(NULL AS BOOLEAN) WHEN CAST(f AS DOUBLE) = 0.0D THEN false ELSE CAST(ym AS INT) / CAST(f AS DOUBLE) > -2147483648.0D - 0.5D AND CAST(ym AS INT) / CAST(f AS DOUBLE) < 2147483647.0D + 0.5D END` | the float divisor widened exactly, then the same | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `dt / x` | `interval` | `if(dt IS NULL OR x IS NULL, NULL, try_divide(dt, x) IS NOT NULL)` | the long count's double quotient, rounded to the microseconds by HALF_UP as the product is; a zero divisor of either sign declines its batch (Spark's try_divide is null where the row engine raises) | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `dt / f` | `interval` | `if(dt IS NULL OR f IS NULL, NULL, try_divide(dt, f) IS NOT NULL)` | the float divisor widened exactly, then the same | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `try_divide(dt, x)` | `interval` | `CAST(dt AS BIGINT) BETWEEN -2.2E9 AND 2.2E9 AND if(dt IS NULL OR x IS NULL, NULL, try_divide(dt, x) IS NULL OR CAST(try_divide(dt, x) AS BIGINT) BETWEEN -2.2E9 AND 2.2E9)` | as `dt / x`, with a zero divisor's lane NULL as every lane where Spark raises; the bounded conversions' window is the same | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |

#### Floating remainder

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `x % 2.5D` | `floatingArithmetic` | `CASE WHEN x IS NOT NULL THEN 2.5D <> 0.0D AND NOT (abs(x) < double('Infinity') AND abs(x) / abs(2.5D) >= 9007199254740992.0D) END` | a non-zero literal divisor has no zero test | not emitted: a remainder of two floating values, on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares and blends of double-lane masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `x % x2` | `floatingArithmetic` | `CASE WHEN x IS NOT NULL THEN x2 <> 0.0D AND NOT (abs(x) < double('Infinity') AND abs(x) / abs(x2) >= 9007199254740992.0D) END` | Java's %: exact, with the dividend's sign; a zero divisor raises under ANSI | not emitted: a remainder of two floating values, on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares and blends of double-lane masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `mod(x, x2)` | `floatingArithmetic` | `CASE WHEN x IS NOT NULL THEN x2 <> 0.0D AND NOT (abs(x) < double('Infinity') AND abs(x) / abs(x2) >= 9007199254740992.0D) END` | the same remainder | not emitted: a remainder of two floating values, on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares and blends of double-lane masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `try_mod(x, x2)` | `floatingArithmetic` | `CASE WHEN x IS NOT NULL THEN x2 = 0.0D OR NOT (abs(x) < double('Infinity') AND abs(x) / abs(x2) >= 9007199254740992.0D) END` | null on a zero divisor in every mode | not emitted: a remainder of two floating values, on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares and blends of double-lane masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `pmod(x, x2)` | `floatingArithmetic` | `CASE WHEN x IS NOT NULL THEN x2 <> 0.0D AND NOT (abs(x) < double('Infinity') AND abs(x) / abs(x2) >= 9007199254740992.0D) END` | MathUtils.pmod: a negative remainder plus the divisor, then its remainder again | not emitted: a remainder of two floating values, on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares and blends of double-lane masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |

#### Integral division

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `y1 % i` | `intArithmetic` | `CASE WHEN y1 IS NOT NULL THEN i <> 0 END` | Java's truncated remainder, the dividend's sign, through doubles: a zero divisor raises REMAINDER_BY_ZERO under ANSI, so the batch declines and the row engine raises; the legacy mode answers null | vector |
| `pmod(s1, i)` | `intArithmetic` | `CASE WHEN s1 IS NOT NULL THEN i <> 0 END` | MathUtils.pmod, its wrap at r + n included, so pmod(-1, -2147483648) is 2147483647; raises REMAINDER_BY_ZERO under ANSI | vector |
| `try_mod(y1, i)` | `intArithmetic` |  | null on a zero divisor in every mode | vector |
| `i % 7` | `intArithmetic` |  | a non-zero literal divisor has no zero test: a - (i / 7) * 7 over the multiply-high quotient | vector |
| `pmod(i, -7)` | `intArithmetic` |  | a negative divisor answers a non-positive remainder: the row engine's (r + n) % n where r < 0, a second remainder by the literal | vector |
| `pmod(i, 7)` | `intArithmetic` |  | r + (7 & (r >> 31)), the divisor added where the remainder is negative | vector |
| `pmod(i, 8)` | `intArithmetic` |  | a power of two is i & 7, two's complement's non-negative residue | vector |
| `i % -2147483648` | `intArithmetic` |  | 0 where i is -2147483648 and i everywhere else | vector |
| `s1 % s2` | `intArithmetic` | `CASE WHEN s1 IS NOT NULL THEN s2 <> 0 END` | two SMALLINT operands divide through floats at the int lane's count, exact below 2^24, and narrow back; raises REMAINDER_BY_ZERO under ANSI | vector |
| `y1 % y2` | `intArithmetic` | `CASE WHEN y1 IS NOT NULL THEN y2 <> 0 END` | two TINYINT operands through floats, as SMALLINT ones | vector |
| `pmod(s1, s2)` | `intArithmetic` | `CASE WHEN s1 IS NOT NULL THEN s2 <> 0 END` | the int pmod over the widened operands, whose r + n never wraps | vector |
| `pmod(y1, y2)` | `intArithmetic` | `CASE WHEN y1 IS NOT NULL THEN y2 <> 0 END` | the int pmod over the widened operands | vector |
| `try_mod(s1, s2)` | `intArithmetic` |  | null on a zero divisor in every mode | vector |
| `pmod(s1, -3S)` | `intArithmetic` |  | a narrow literal divisor takes the int constant forms, narrowed | vector |
| `y1 div i` | `intArithmetic` | `CASE WHEN y1 IS NOT NULL THEN i <> 0 END` | a BIGINT: the int quotient through doubles, widened; a zero divisor raises DIVIDE_BY_ZERO under ANSI, so the batch declines; the legacy mode answers null | not emitted: an ANSI integral division in a kernel driven at a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its zero test's mask joins the drive lane's long masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `i div -1` | `intArithmetic` |  | -2147483648 div -1 is 2^31: the long negation of the widened i | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `i div s1` | `intArithmetic` | `CASE WHEN i IS NOT NULL THEN s1 <> 0 END` | -2147483648 div -1 is 2^31: the saturated int quotient plus one at the long lane | not emitted: an ANSI integral division in a kernel driven at a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its zero test's mask joins the drive lane's long masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `i div 7` | `intArithmetic` |  | a non-zero literal divisor has no zero test: the multiply-high quotient, widened | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `i div -2147483648` | `intArithmetic` |  | 1 where i is -2147483648 and 0 everywhere else | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `s1 div s2` | `intArithmetic` | `CASE WHEN s1 IS NOT NULL THEN s2 <> 0 END` | a BIGINT of two SMALLINT operands: the quotient through floats, widened, -32768 div -1 an int | not emitted: an ANSI integral division in a kernel driven at a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its zero test's mask joins the drive lane's long masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `l div 7` | `intArithmetic` | `l BETWEEN -4503599627370495 AND 4503599627370495` | the long constant division under a guard of \|l\| < 2^52: a batch with a live value past it is the row engine's | not emitted: a BIGINT division by a literal that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused form guards the dividend's range with a long-lane mask, or converts it without AVX512DQ, which C2 does not lower there, and the guarded form in a day-time interval's cast to BIGINT ran slower than the row path there (VARKA-729) |
| `l div -8` | `intArithmetic` |  | minus the shift of l moved toward zero, exact over every long | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `l % 7` | `intArithmetic` | `l BETWEEN -4503599627370495 AND 4503599627370495` | l - (l / 7) * 7 over the guarded quotient | not emitted: a BIGINT division by a literal that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused form guards the dividend's range with a long-lane mask, or converts it without AVX512DQ, which C2 does not lower there, and the guarded form in a day-time interval's cast to BIGINT ran slower than the row path there (VARKA-729) |
| `pmod(l, 8)` | `intArithmetic` |  | l & 7, exact over every long | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `pmod(l, -7)` | `intArithmetic` | `l BETWEEN -4503599627370495 AND 4503599627370495` | the remainder itself: r + n wraps only below n = -2^62 | not emitted: a BIGINT division by a literal that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused form guards the dividend's range with a long-lane mask, or converts it without AVX512DQ, which C2 does not lower there, and the guarded form in a day-time interval's cast to BIGINT ran slower than the row path there (VARKA-729) |
| `try_mod(l, 7)` | `intArithmetic` | `l BETWEEN -4503599627370495 AND 4503599627370495` | a non-zero literal divisor never nulls | not emitted: a BIGINT division by a literal that is not a power of two, on an x86 host whose 64-bit species have two lanes or fewer: the fused form guards the dividend's range with a long-lane mask, or converts it without AVX512DQ, which C2 does not lower there, and the guarded form in a day-time interval's cast to BIGINT ran slower than the row path there (VARKA-729) |

#### Rounding

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `rint(x)` | `rounding` |  | the nearest integer, a tie to the even one, the sign kept on a zero, the canonical NaN for every NaN | not emitted: a rounding of a DOUBLE or a BIGINT on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares of 64-bit masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `floor(x)` | `rounding` | `CASE WHEN x IS NOT NULL THEN (x > -2.251799813685248E15 AND x < 2.251799813685248E15) OR isnan(x) END` | Spark's floor to a bigint: the 2^52 construction's integer, moved one down where it passed the operand, then Java's (long), which sends NaN to 0 and saturates an infinity; the bounded form declines a batch past 2^51, ANSI's double-to-long window the rest | not emitted: floor or ceil of a floating value to BIGINT, on an x86 host whose 64-bit species have two lanes or fewer: its rounding is compares and blends of double-lane masks, and under ANSI its range guard is more of them, which C2 does not lower there, and it read 0.8 to 0.9 times the row path under LEGACY and 0.2 times under ANSI (VARKA-796) |
| `ceil(x)` | `rounding` | `CASE WHEN x IS NOT NULL THEN (x > -2.251799813685248E15 AND x < 2.251799813685248E15) OR isnan(x) END` | floor's mirror: the correction moves one up where the integer fell short | not emitted: floor or ceil of a floating value to BIGINT, on an x86 host whose 64-bit species have two lanes or fewer: its rounding is compares and blends of double-lane masks, and under ANSI its range guard is more of them, which C2 does not lower there, and it read 0.8 to 0.9 times the row path under LEGACY and 0.2 times under ANSI (VARKA-796) |
| `floor(l)` | `rounding` |  | the identity over a bigint, in every mode | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ceil(l)` | `rounding` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ceiling(l)` | `rounding` |  | ceil by another name | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `floor(i)` | `rounding` |  | FLOOR(CAST(i AS DOUBLE)): the int widened to a bigint, exact in every mode, with no conversion to a double | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ceil(i)` | `rounding` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `round(i, 0)` | `rounding` |  | a scale of 0 or more is the identity | vector |
| `round(l, 0)` | `rounding` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `bround(l, 0)` | `rounding` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `truncate(l, 0)` | `rounding` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `round(i, -1)` | `rounding` | `i BETWEEN -2147483644 AND 2147483644` | HALF_UP to a multiple of ten; under ANSI a value whose rounding leaves the int raises, so its batch declines | vector |
| `round(i, -2)` | `rounding` |  | no int overflows at this scale, so ANSI has no guard | vector |
| `bround(i, -1)` | `rounding` | `i BETWEEN -2147483645 AND 2147483645` | HALF_EVEN: a tie goes to the even multiple | vector |
| `bround(i, -2)` | `rounding` |  |  | vector |
| `truncate(i, -2)` | `rounding` |  | DOWN never overflows | vector |
| `round(i, -10)` | `rounding` |  | every int rounds to 0 | vector |
| `round(y1, -1)` | `rounding` | `y1 BETWEEN -124 AND 124` | computed at the int lane and wrapped to the byte | vector |
| `bround(y1, -1)` | `rounding` | `y1 BETWEEN -125 AND 125` |  | vector |
| `truncate(y1, -1)` | `rounding` |  |  | vector |
| `round(s1, -1)` | `rounding` | `s1 BETWEEN -32764 AND 32764` | computed at the int lane and wrapped to the short | vector |
| `bround(s1, -2)` | `rounding` | `s1 BETWEEN -32749 AND 32749` |  | vector |
| `truncate(s1, -2)` | `rounding` |  |  | vector |
| `factorial(i)` | `rounding` |  | Spark's table of 21 factorials, a balanced tree of comparisons five levels deep; a value outside [0, 20] is null, a live lane clearing its validity as a NULL range guard does | not emitted: factorial on an x86 host whose 64-bit species have two lanes or fewer: its table is a tree of long-lane compares and blends, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `round(l, -1)` | `rounding` | `l BETWEEN -9007199254740991 AND 9007199254740991` | the long lane's pre-shift: (\|x\| >>> 1) / 5, stepping away from zero past the half; the guard is the pre-shift's \|x\| < 2^53 (inclusive at 2^53 - 1) inside ANSI's window, and a value past it declines to the row engine | not emitted: a rounding of a DOUBLE or a BIGINT on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares of 64-bit masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `bround(l, -1)` | `rounding` | `l BETWEEN -9007199254740991 AND 9007199254740991` | HALF_EVEN on the magnitude with one compare for the tie, under the same pre-shift guard | not emitted: a rounding of a DOUBLE or a BIGINT on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares of 64-bit masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `truncate(l, -2)` | `rounding` | `l BETWEEN -18014398509481983 AND 18014398509481983` | DOWN needs no ANSI tail, but the pre-shift's dividend must stay under 2^52, so a batch past its window declines | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `round(l, -12)` | `rounding` |  | from this scale the pre-shift keeps every long's dividend under 2^52, so the whole long range answers | per-lane: mask broadcast, mask cast, compare to mask, mask test, masked operation, mask logic, load or store, other |
| `bround(l, -19)` | `rounding` | `l BETWEEN -5000000000000000000 AND 5000000000000000000` | 10^19 is not a long: the quotient is 0, the remainder the operand, and the rounded value wraps; under ANSI a magnitude past the half raises | not emitted: a rounding of a DOUBLE or a BIGINT on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares of 64-bit masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |

#### Math functions

| Expression | Switches | Domain | Notes | Form | 128-bit lanes |
|---|---|---|---|---|---|
| `sin(x)` | `math` |  | exact: s_sin.S's sequence as IR nodes by default (mathPortSin, VARKA-774 774d), the same bits as Math.sin on an x86 JDK 25 whose probe agrees; a per-lane Math.sin call, the host's answer as Spark's, elsewhere, below AVX-512 (UseAVX 2 or less, 774e) and where the port would box or not fit or mathPortSin is off | exact: Intel libm port emitted as IR; port arm: Intel libm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `cos(x)` | `math` |  | exact: s_cos.S's sequence as IR nodes by default (mathPortCos, VARKA-774 774d), the same bits as Math.cos on an x86 JDK 25 whose probe agrees; a per-lane Math.cos call elsewhere, below AVX-512 (774e) and where the port would box or not fit or mathPortCos is off | exact: Intel libm port emitted as IR; port arm: Intel libm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `tan(x)` | `math` |  | exact: a per-lane Math.tan call | exact: per-lane Math call | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `asin(x)` | `math` |  | exact: e_asin.c's sequence as IR nodes by default (mathPortAsin, VARKA-357 12.6), the same bits on JDK 25; a per-lane Math.asin call, as Spark's code makes, where the port would box or not fit or mathPortAsin is off | exact: fdlibm port emitted as IR; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `acos(x)` | `math` |  | exact: e_acos.c's sequence as IR nodes by default (mathPortAcos, VARKA-357 12.6), the same bits on JDK 25; a per-lane Math.acos call, as Spark's code makes, where the port would box or not fit or mathPortAcos is off | exact: fdlibm port emitted as IR; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `atan(x)` | `math` |  | exact: s_atan.c's sequence as IR nodes by default (mathPortAtan, VARKA-357 12.6), the same bits on JDK 25; a per-lane Math.atan call, as Spark's code makes, where the port would box or not fit or mathPortAtan is off | exact: fdlibm port emitted as IR; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `atan2(x, x2)` | `math` |  | Math.atan2(x + 0.0, x2 + 0.0) as Spark writes it: the sums make a -0.0 operand +0.0 before the call; by default (mathPortAtan2, VARKA-357 12.6) e_atan2.c's quadrants and its atan as IR nodes, the same bits on JDK 25, the per-lane call where the port would box or not fit or mathPortAtan2 is off; under mathPortDispatch, its general path with Math.atan2 finishing only the zero, infinite and NaN lanes | exact: fdlibm port emitted as IR; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `sec(x)` | `math` |  | 1 / Math.cos(x) as Spark writes it: Java's division, so a zero cosine is an infinity and no null; the cosine is mathPortCos's port by default | exact: Intel libm port emitted as IR; port arm: Intel libm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `csc(x)` | `math` |  | 1 / Math.sin(x): csc(0.0) is +inf and csc(-0.0) -inf; the sine is mathPortSin's port by default | exact: Intel libm port emitted as IR; port arm: Intel libm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `cot(x)` | `math` |  | 1 / Math.tan(x) | exact: per-lane Math call | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `sin(x) * 2.0D + cos(x2)` | `floatingArithmetic`, `math` |  | the arithmetic around the calls in the kernel; both are the ports by default | exact: Intel libm port emitted as IR; port arm: Intel libm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `sin(i)` | `floatingCast`, `math` |  | the int converted exactly, then the call or, by default, the port | exact: Intel libm port emitted as IR; port arm: Intel libm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `exp(x)` | `math` |  | exact: a per-lane StrictMath.exp call, as Spark's code makes; under mathPortExp, e_exp.c's sequence as IR nodes, the same bits on JDK 25; under mathPortDispatch, its common path with StrictMath.exp finishing only the overflow, underflow, subnormal and non-finite lanes | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `expm1(x)` | `math` |  | exact: a per-lane StrictMath.expm1 call; under mathPortExpm1, s_expm1.c's sequence as IR nodes, the same bits on JDK 25 | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `cbrt(x)` | `math` |  | exact: a per-lane Math.cbrt call, the host's answer as Spark's | exact: per-lane Math call | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `sinh(x)` | `math` |  | exact: a per-lane Math.sinh call, as Spark's code makes; under mathPortSinh, e_sinh.c's sequence as IR nodes, the same bits on JDK 25; under mathPortDispatch, its \|x\| < 22 body with Math.sinh finishing only the other lanes | exact: per-lane Math call; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `cosh(x)` | `math` |  | exact: a per-lane Math.cosh call, as Spark's code makes; under mathPortCosh, e_cosh.c's sequence as IR nodes, the same bits on JDK 25 | exact: per-lane Math call; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `tanh(x)` | `math` |  | exact: a per-lane Math.tanh call, the host's answer as Spark's; under mathPortTanh on aarch64, s_tanh.c's sequence as IR nodes, the same bits | exact: per-lane Math call | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `asinh(x)` | `math` |  | Spark's five branches as blends over StrictMath.log, log1p and sqrt, the sign the operand's | exact: per-lane StrictMath call | not emitted: asinh or acosh on an x86 host whose 64-bit species have two lanes or fewer: its branches are compares and blends of double-lane masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `acosh(x)` | `math` |  | Spark's five branches as blends; NaN below 1.0, as Spark answers | exact: per-lane StrictMath call | not emitted: asinh or acosh on an x86 host whose 64-bit species have two lanes or fewer: its branches are compares and blends of double-lane masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `atanh(x)` | `math` |  | 0.5 * (StrictMath.log1p(x) - StrictMath.log1p(-x)) as Spark writes it, with no domain null | exact: per-lane StrictMath call | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `ln(x)` | `math` |  | exact: a per-lane StrictMath.log call, null at x <= 0.0 by Java's <=, so at -0.0 and not at NaN; under mathPortLog, e_log.c's sequence as IR nodes under the same null, the same bits on JDK 25 | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | not emitted: a logarithm on an x86 host whose 64-bit species have two lanes or fewer: the null outside its domain is a double-lane mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `log(x)` | `math` |  | the one-argument log as parsed: ln's call and null, with no divide; once the optimizer folds e, the divide by StrictMath.log(e) that Spark's code then makes; under mathPortLog the log arithmetic is e_log.c's, under the same null | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | not emitted: a logarithm on an x86 host whose 64-bit species have two lanes or fewer: the null outside its domain is a double-lane mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `log10(x)` | `math` |  | exact: a per-lane StrictMath.log10 call, null at x <= 0.0; under mathPortLog10, e_log10.c's sequence as IR nodes under the same null, the same bits on JDK 25 | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | not emitted: a logarithm on an x86 host whose 64-bit species have two lanes or fewer: the null outside its domain is a double-lane mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `log1p(x)` | `math` |  | exact: a per-lane StrictMath.log1p call, null at x <= -1.0; under mathPortLog1p, s_log1p.c's sequence as IR nodes under the same null, the same bits on JDK 25 | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | not emitted: a logarithm on an x86 host whose 64-bit species have two lanes or fewer: the null outside its domain is a double-lane mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `log2(x)` | `math` |  | ln(x) / StrictMath.log(2) as Spark writes it, the divisor folded; under mathPortLog ln's arithmetic is e_log.c's, the divisor still the folded double | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | not emitted: a logarithm on an x86 host whose 64-bit species have two lanes or fewer: the null outside its domain is a double-lane mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `log(2.0D, x)` | `math` |  | a constant base: StrictMath.log(2.0) folded as the divisor; under mathPortLog x's logarithm is e_log.c's, under its null | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | not emitted: a logarithm on an x86 host whose 64-bit species have two lanes or fewer: the null outside its domain is a double-lane mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `log(x2, x)` | `math` |  | StrictMath.log(x) / StrictMath.log(x2), null where either is at or below 0.0; under mathPortLog both logarithms are e_log.c's, under the same nulls | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | not emitted: a logarithm on an x86 host whose 64-bit species have two lanes or fewer: the null outside its domain is a double-lane mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `exp(x) * 2.0D + 1.0D` | `floatingArithmetic`, `math` |  | the arithmetic around the call in the kernel; under mathPortExp the call is e_exp.c's sequence | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `hypot(x, x2)` | `math` |  | exact: e_hypot.c's sequence as IR nodes (mathPortHypot, on by default, VARKA-357 12.6), the same bits as StrictMath.hypot on JDK 25; hypot has no per-lane call, so it is the row path's where the port would box or not fit, mathPortHypot is off or the JDK is not 25 | exact: fdlibm port emitted as IR; port arm: fdlibm emitted as IR | not emitted: hypot's port would box its blends at two 64-bit lanes |
| `pow(x, x2)` | `math` |  | exact: a per-lane StrictMath.pow call, as Spark's code makes, fdlibm's weak branch included; under mathPortPow, e_pow.c's common path as IR nodes and its other lanes by a per-lane StrictMath.pow, the same bits on JDK 25 | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `IF(x2 IS NULL, 0.0D, pow(x, x2))` | `predicate`, `condition`, `math` |  | a choice over the call, which reads the call's validity, both operands' AND, inside the kernel | exact: per-lane StrictMath call; port arm: fdlibm emitted as IR | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Math functions as conditions

| Predicate | Switches | Domain | Notes | Form | 128-bit lanes |
|---|---|---|---|---|---|
| `sin(x) < 0.5D` | `predicate`, `math` |  | the call or, by default, the port, then the floating compare in Spark's order | exact: Intel libm port emitted as IR; port arm: Intel libm emitted as IR | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### Hash

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `hash(i)` | `hash` |  | Murmur3's hashInt, its seed 42 | vector |
| `xxhash64(i)` | `hash` |  | XXH64's hashInt: the int widened to the long lane, its low 32 bits hashed | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(l)` | `hash` |  | Murmur3's hashLong: the low int, then the high one, in the int lane of the long kernel | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(l)` | `hash` |  | XXH64's hashLong | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(b)` | `integralCast`, `hash` |  | a boolean is the int 1 or 0 | vector |
| `xxhash64(b)` | `integralCast`, `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(y1)` | `hash` |  | a tinyint is sign-extended to an int | vector |
| `xxhash64(y1)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(s1)` | `hash` |  | a smallint is sign-extended to an int | vector |
| `xxhash64(s1)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(d)` | `hash` |  | a date is its day count | vector |
| `xxhash64(d)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(ym)` | `hash` |  | a year-month interval is its month count | vector |
| `xxhash64(ym)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(dt)` | `hash` |  | a day-time interval is its microseconds | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(dt)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(t)` | `hash` |  | a time is its nanoseconds of the day | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(t)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(ntz)` | `hash` |  | a TIMESTAMP_NTZ is its microseconds | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(ntz)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(ts)` | `hash` |  | a TIMESTAMP is its microseconds too, whatever the time zone | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(ts)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(x)` | `floatingArithmetic`, `hash` |  | the bits of the canonical double: -0.0 hashes as 0.0 and every NaN as the one NaN, Spark's genHashDouble | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(x)` | `floatingArithmetic`, `hash` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(f)` | `floatingArithmetic`, `hash` |  | the bits of the canonical float, Spark's genHashFloat | vector |
| `xxhash64(f)` | `floatingArithmetic`, `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(d9)` | `hash` |  | a decimal of precision 18 or less is its unscaled long | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `xxhash64(d18)` | `hash` |  |  | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `hash(coalesce(if(d9 > d9b, d9, d9b), d9))` | `predicate`, `condition`, `hash` |  | a computed decimal child, compiled in one call of the decimal compiler | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `hash(i, l)` | `hash` |  | each child's step takes the previous step's value as its seed | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(l, i)` | `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(i, l, x, f)` | `floatingArithmetic`, `hash` |  | four children over both widths and both floating lanes | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(f, i, x, l)` | `floatingArithmetic`, `hash` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `hash(y1, s1, i)` | `hash` |  | narrow children beside an int one, all in the int lane | vector |
| `hash(b, i)` | `integralCast`, `hash` |  | a boolean child beside an int one | vector |
| `hash(i, 7)` | `hash` |  | a literal child is hashed as its type is | vector |
| `hash(i, true)` | `hash` |  | a boolean literal is the int 1, a slot and not a cast | vector |
| `xxhash64(i ^ 5, l & 255)` | `intArithmetic`, `hash` |  | a child is any expression the chain compiles | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Shortest decimal

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `round(x, 0)` | `rounding` |  | HALF_UP of the shortest decimal; at scale 0 nothing declines, and a zero is +0.0 | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `round(x, 2)` | `rounding` | `NOT (abs(x) >= 8.796093022208E12D AND abs(x) < 1.0E14D AND abs(x) <> rint(abs(x)))` | HALF_UP: 2.675 gives 2.68, as the shortest decimal does | not emitted: a rounding of a DOUBLE or a BIGINT on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares of 64-bit masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `bround(x, 2)` | `rounding` | `NOT (abs(x) >= 8.796093022208E12D AND abs(x) < 1.0E14D AND abs(x) <> rint(abs(x)))` | HALF_EVEN of the shortest decimal | not emitted: a rounding of a DOUBLE or a BIGINT on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares of 64-bit masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `truncate(x, 2)` | `rounding` | `NOT (abs(x) >= 8.796093022208E12D AND abs(x) < 1.0E14D AND abs(x) <> rint(abs(x)))` | DOWN of the shortest decimal | not emitted: a rounding of a DOUBLE or a BIGINT on an x86 host whose 64-bit species have two lanes or fewer: its steps are compares of 64-bit masks, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `CAST(CAST(x AS DECIMAL(10, 2)) AS BIGINT)` | `decimalCast` | `isnan(x) OR abs(x) < 1.0E8D OR abs(x) > 1.7976931348623157E308D` | the shortest decimal's HALF_UP integer at scale 2 as the unscaled value, behind the operand's nulling guard, which answers NaN and the infinities null in every mode, and the precision check, which nulls an overflow under the legacy mode and TRY and declines it under ANSI | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(CAST(f AS DECIMAL(9, 1)) AS BIGINT)` | `decimalCast` | `isnan(f) OR abs(f) < 1.0E8D OR abs(f) > 1.7976931348623157E308D` | the float widened first, as Spark's (double) f is | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### Floating casts to BOOLEAN

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(x AS BOOLEAN)` | `predicate` |  | x != 0: a NaN is true and both zeros false, as a BOOLEAN output | not emitted: a cast between a BOOLEAN and a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: the value is a 64-bit mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `CAST(f AS BOOLEAN)` | `predicate` |  |  | vector |

#### Floating casts to BOOLEAN as conditions

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `NOT CAST(x AS BOOLEAN)` | `predicate` |  | x = 0.0 as the filter: both zeros pass and a NaN does not | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(f AS BOOLEAN) OR f > 1.5F` | `predicate` |  | the float's test in a disjunction at its lane | vector |

#### Floating casts

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(i AS FLOAT)` | `floatingCast` |  | rounded once to nearest, ties to even, as the JVM converts | vector |
| `try_cast(i AS FLOAT)` | `floatingCast` |  | the same rounding: a cast to a floating type never fails | vector |
| `CAST(CAST(y1 AS INT) * CAST(y2 AS INT) AS FLOAT)` | `intArithmetic`, `floatingCast` |  | a product of two widened bytes | vector |
| `CAST(i AS DOUBLE)` | `floatingCast` |  | exact: an int's 32 bits fit the double's 53 | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(y1 AS FLOAT)` | `floatingCast` |  | the byte widened at its load, then converted, exact | vector |
| `CAST(s1 AS FLOAT)` | `floatingCast` |  | the short twin | vector |
| `CAST(y1 AS DOUBLE)` | `floatingCast` |  | the byte loaded as a bigint kernel loads it, into the low half of the int species, then converted | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(s1 AS DOUBLE)` | `floatingCast` |  | the short twin | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(f AS DOUBLE)` | `floatingCast` |  | exact, a NaN's payload and both zeros kept | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(x AS FLOAT)` | `floatingCast` |  | rounded once; past the float range an infinity, never an error | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(b AS DOUBLE)` | `floatingCast` |  | 1.0 or 0.0, and null where the boolean is | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(b AS FLOAT)` | `floatingCast` |  |  | vector |
| `CAST(i > 3 AS DOUBLE)` | `predicate`, `floatingCast` |  | a condition as its one or zero, then converted | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(l > 5 AS DOUBLE)` | `predicate`, `intArithmetic`, `floatingCast` |  | a long one or zero, narrowed to the int lane, then I2D | not emitted: a cast between a BOOLEAN and a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: the value is a 64-bit mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `CAST(l > 5 AS FLOAT)` | `predicate`, `intArithmetic`, `floatingCast` |  | the float twin: a float value in a kernel of the long lane | not emitted: a cast between a BOOLEAN and a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: the value is a 64-bit mask, which C2 does not lower there, and it ran slower than the row path there (VARKA-689) |
| `x + i` | `floatingArithmetic`, `floatingCast` |  | type coercion casts the int to a double beside the double column | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `f * i` | `floatingArithmetic`, `floatingCast` |  | the int cast to a float beside the float column, at one lane count | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `f + x` | `floatingArithmetic`, `floatingCast` |  | the float widened exactly to meet the double | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `i / 2.0D` | `floatingArithmetic`, `floatingCast` |  | an int division is a double division over its cast | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(CAST(l AS INT) AS FLOAT)` | `intArithmetic`, `floatingCast` | `l BETWEEN -2147483648 AND 2147483647` | the bigint narrowed to INT, checked under ANSI, then I2F, a float value in a long kernel | not emitted: a checked operation on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: its overflow test is a long-lane mask, which C2 does not lower there, so the kernel would run the Vector API's Java fallback |
| `CAST(l AS DOUBLE)` | `floatingCast` | `l BETWEEN -2251799813685248 AND 2251799813685247` | the bounded magic at emit level 2, a batch past 2^51 declined (the long split into exact halves under wideConversionForm=XOR_SPLIT), one convertShape at level 3; declined at an unknown level | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `CAST(l AS FLOAT)` | `floatingCast` |  | rounded to odd without a mask at emit level 2, one convertShape at level 3; declined at an unknown level | not emitted: a BIGINT conversion to FLOAT at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `CAST(ts AS DOUBLE)` | `floatingCast` | `ts BETWEEN TIMESTAMP '1898-08-23 12:03:06.314752Z' AND TIMESTAMP '2041-05-10 11:56:53.685247Z'` | the count converted and divided, both rounded as Java rounds; below emit level 3 a batch past 2^51 microseconds, the year 2041, is declined | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `CAST(ts AS FLOAT)` | `floatingCast` | `ts BETWEEN TIMESTAMP '1898-08-23 12:03:06.314752Z' AND TIMESTAMP '2041-05-10 11:56:53.685247Z'` | that quotient narrowed | not emitted: a BIGINT conversion to DOUBLE at an unknown emit level, which may be a host's without AVX512DQ (row 343) |
| `CAST(x AS TIMESTAMP)` | `floatingCast` | `x BETWEEN -2251799813.0D AND 2251799813.0D` | the product truncated to a long; ANSI declines a batch holding NaN, an infinity or a product past a long, LEGACY nulls the first two and saturates; below emit level 3 a batch past 2^51 microseconds is declined | not emitted: a FLOAT or DOUBLE cast to a TIMESTAMP, on an x86 host whose 64-bit species have two lanes or fewer: its range guard is a double-lane mask, which C2 does not lower there (VARKA-669) |
| `CAST(f AS TIMESTAMP)` | `floatingCast` | `f BETWEEN -2251799552.0F AND 2251799552.0F` | the float widened exactly, then the same | not emitted: a FLOAT or DOUBLE cast to a TIMESTAMP, on an x86 host whose 64-bit species have two lanes or fewer: its range guard is a double-lane mask, which C2 does not lower there (VARKA-669) |
| `CASE WHEN f > 1.5F THEN i END` | `predicate`, `condition` |  | the float condition crossed to the int values' lane | vector |
| `IF(i > 3, x, x2)` | `predicate`, `condition` |  | the int condition crossed up to the double values by its word | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN x > 1.5D THEN i END` | `predicate`, `condition` |  | a 64-bit mask's word read by the int species | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `IF(l > 5, f, f2)` | `predicate`, `condition`, `intArithmetic` |  | the long condition crossed down to the float values by its word | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `IF(b, x, x2)` | `condition` |  | the boolean column relabelled to the double values' lane | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN b THEN f ELSE f2 END` | `condition` |  | the float twin | vector |
| `IF(NOT (x > 1.5D OR f > 1.5F), i, 7)` | `predicate`, `condition` |  | NOT and OR at the double lane, then down | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN f > 1.5F AND i > 3 THEN i END` | `predicate`, `condition` |  | a mixed AND at the int lane, as a guard | vector |
| `CAST((f > 1.5F AND i > 3) AS INT)` | `predicate`, `integralCast` |  | the mixed AND as its one or zero | vector |

#### Floating casts to integral types

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(x AS INT)` | `floatingCast` | `x BETWEEN -2.0E9 AND 2.0E9` | truncated toward zero; a value past the int range declines its batch, as Spark raises | not emitted: a range guard on a DOUBLE lane (the ANSI cast of a DOUBLE to an integral type or of a FLOAT to BIGINT, a year-month interval times a DOUBLE), on x86 host whose 64-bit species have two lanes or fewer: the guard's compares and mask logic are double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and those forms read no faster than the row path there, 0.97 and 0.69 times (VARKA-798) |
| `try_cast(x AS INT)` | `floatingCast` |  | the same conversion, null past the int range and at a NaN | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(f AS INT)` | `floatingCast` | `f BETWEEN -2.0E9F AND 2.0E9F` | the float twin | vector |
| `try_cast(f AS INT)` | `floatingCast` |  | null at the float values past 2147483520 and below -2^31 | vector |
| `try_cast(x AS SMALLINT)` | `floatingCast` |  | the int conversion wrapped, under the short range's guard | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `try_cast(f AS SMALLINT)` | `floatingCast` |  | the short twin over a float, in a kernel of the int lane | vector |
| `try_cast(f AS TINYINT)` | `floatingCast` |  | the byte twin over a float, in a kernel of the int lane | vector |
| `CAST(x AS TINYINT)` | `floatingCast` | `x BETWEEN -100.0D AND 100.0D` | the int conversion stored as a byte from a double kernel | not emitted: a range guard on a DOUBLE lane (the ANSI cast of a DOUBLE to an integral type or of a FLOAT to BIGINT, a year-month interval times a DOUBLE), on x86 host whose 64-bit species have two lanes or fewer: the guard's compares and mask logic are double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and those forms read no faster than the row path there, 0.97 and 0.69 times (VARKA-798) |
| `CAST(x AS BIGINT)` | `floatingCast` | `x BETWEEN -2.0E15 AND 2.0E15` | below emit level 3 the truncated magic, a batch past 2^51 declined (the integer assembled from the bits under wideConversionForm=XOR_SPLIT), at level 3 one conversion; ANSI declines a batch holding a value past the long range, LEGACY saturates | not emitted: a range guard on a DOUBLE lane (the ANSI cast of a DOUBLE to an integral type or of a FLOAT to BIGINT, a year-month interval times a DOUBLE), on x86 host whose 64-bit species have two lanes or fewer: the guard's compares and mask logic are double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and those forms read no faster than the row path there, 0.97 and 0.69 times (VARKA-798) |
| `try_cast(x AS BIGINT)` | `floatingCast` | `x BETWEEN -2.0E15 AND 2.0E15 OR x > 9.223372036854776E18 OR x < -9.223372036854776E18 OR isnan(x)` | null past the long range and at a NaN; 2^63 saturates as Spark reads Long.MaxValue; the truncated magic declines a batch with a live lane between 2^51 and the long's end, and a lane past the long's end is null | per-lane: mask broadcast, mask cast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(f AS BIGINT)` | `floatingCast` | `f BETWEEN -2.0E15F AND 2.0E15F` | the float widened exactly, then the same | not emitted: a range guard on a DOUBLE lane (the ANSI cast of a DOUBLE to an integral type or of a FLOAT to BIGINT, a year-month interval times a DOUBLE), on x86 host whose 64-bit species have two lanes or fewer: the guard's compares and mask logic are double-lane masks, which C2 does not lower there, so the kernel would run the Vector API's Java fallback, and those forms read no faster than the row path there, 0.97 and 0.69 times (VARKA-798) |
| `try_cast(f AS BIGINT)` | `floatingCast` | `f BETWEEN -2.0E15F AND 2.0E15F OR f > 9.223372036854776E18F OR f < -9.223372036854776E18F OR isnan(f)` | the float twin | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |

#### Floating casts as conditions

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(i AS FLOAT) > 1.5F` | `predicate`, `floatingCast` |  | the float comparison crossed to the int lane, beside the null test of i the optimizer infers | vector |
| `CAST(i AS DOUBLE) < x` | `predicate`, `floatingCast` |  | the int null test crossed to the double lane by its word | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `f > 1.5F AND i < 3` | `predicate` |  | a float conjunct beside an int one, one kernel | vector |
| `x > 1.5D AND l < l2` | `predicate` |  | a double conjunct beside a long one, crossed by the cast | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback; a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `f > 1.5F AND x < x2` | `predicate` |  | two floating widths, the float mask crossed by its word | not emitted: the conjunct (x < x2), the rest fused: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(x AS BOOLEAN) = b2` | `predicate` |  | the boolean column relabelled to the double lane, its bit read the same | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `(f > 1.5F OR i > 3) AND x > 0.5D` | `predicate` |  | a crossing under a crossing: the OR at the int lane, then crossed to the double one | not emitted: the conjunct (x > 0.5D), the rest fused: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `x > 1.5D AND (d = DATE '2021-01-01' OR d = DATE '2021-06-01') AND l > 5` | `predicate`, `intArithmetic` |  | the range set has no long form and crosses to the long lane by its word | not emitted: the conjunct (x > 1.5D), the rest fused: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback; the conjunct (l > CAST(5 AS BIGINT)), the rest fused: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL columns

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d9 < d9b` | `predicate` |  | two DECIMAL(9, 2) values compare as their unscaled longs | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 <= d9b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 > d9b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 >= d9b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 = d9b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 <> d9b` | `predicate` |  | the NOT of the equality | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 <=> d9b` | `predicate` |  | null-safe equality at the long lane | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 = 0.42` | `predicate` |  | the literal is cast to the column's DECIMAL(9, 2) and its unscaled long takes a slot in the long table | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 < d18` | `predicate` |  | type coercion casts d9 to DECIMAL(18, 2), which keeps every unscaled value: the cast is the column | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 < d18b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 = d18b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 <=> d18b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 >= 123456789012.34` | `predicate` |  | a literal of fourteen digits | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 IS NULL` | `predicate` |  | a validity read; the slots are checked too, since Spark's null test reads a valid row's value and raises on a slot outside the precision | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 IS NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 < d9s4` | `predicate` |  | both sides at DECIMAL(11, 4): d9's unscaled value times 100, exact since nine digits times 10^2 stay within eleven (decimal64.smt2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 = d9s4` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 <=> d9s4` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d16s9 >= d9s4` | `predicate` |  | at DECIMAL(16, 9): d9s4 times 10^5 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 > 1.5` | `predicate` |  | the literal takes its slot at the column's scale, 150 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 < 0.425` | `predicate` |  | in the analyzed form at DECIMAL(10, 3), the column times 10 against 425; the optimizer folds it to d9 < 0.43, of one scale | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 < 10000000.0125` | `predicate` |  | at DECIMAL(12, 4): the column times 100 against 100000000125, kept end to end since the literal does not fit d9's type | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `-d9 < d9b` | `predicate` |  | a negation, which cannot overflow: an unscaled value within 18 digits is never the long lane's minimum | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `abs(d9) >= d9b` | `predicate` |  | a compare with zero, a negation and a blend; the lanewise ABS is the decimalAbsLanewise option | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_abs(d9) >= d9b` | `predicate` |  | a decimal cannot overflow here, so `try_abs` is `abs` | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_negative(d9) < d9b` | `predicate` |  | a decimal cannot overflow here, so it is `-d9` | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `greatest(d9, d9s4) > d9b` | `predicate`, `intArithmetic` |  | the null-skipping pick at DECIMAL(11, 4), each branch carrying its rescale | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `coalesce(d9, d9b) IS NULL` | `predicate`, `condition` |  | null where every operand is: the validity of each leaf, ORed, and every leaf's slots checked | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `(-d18) IS NOT NULL` | `predicate` |  | a negation is null where its operand is | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CASE WHEN d9 < d9b THEN d9 ELSE d9s4 END > 0.0` | `predicate`, `condition` |  | a choice at DECIMAL(11, 4) under a comparison; the branch of the smaller scale carries its rescale | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 IN (0.42, 0.00, -1.25)` | `predicate` |  | the equality chain of every lane's IN, each literal's unscaled long at the column's scale a slot in the long table | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 IN (0.425, 1.5)` | `predicate` |  | in the analyzed form at DECIMAL(10, 3), the column times 10 against 425 and 1500; the optimizer drops 0.425, which no value of d9 equals, and leaves d9 = 1.50 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 IN (11 to 16 decimal literals)` | `predicate` |  | an IN list this long arrives from the optimizer as an InSet of Decimals, each read at the column's scale | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL lane pair

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d38 < d38b` | `predicate` |  | LT(hi) \| (EQ(hi) & ULT(lo)): five lane calls over the two pairs | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 <= d38b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 > d38b` | `predicate` |  | d38b < d38, the operands swapped | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 >= d38b` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 = d38b` | `predicate` |  | both words equal | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 <> d38b` | `predicate` |  | the NOT of the equality | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 <=> d38b` | `predicate` |  | each word's null-safe equality, ANDed: the words share a validity | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d19 < d38` | `predicate` |  | coercion casts d19 to DECIMAL(38, 2), which keeps both words | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18b < d38` | `predicate` |  | across the 64-bit boundary: d18b's long and its sign extension | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 = 12345678901234567890123` | `predicate` |  | a literal wider than a long, cast to the column's scale at compile time, its two words in two slots of the long table | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d3810 > 1.5` | `predicate` |  | at DECIMAL(38, 10), the baseline's type | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 IS NULL` | `predicate` |  | the low word's validity, its slots checked as Spark's reader does | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 IS NOT NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d19 IS NULL` | `predicate` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `IF(d18 > 0.00, d38, d38b) IS NULL` | `predicate`, `condition` |  | a choice or a pick of wide values is null only where its leaves are, so the test reads no word of the value | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `coalesce(d38, d19) IS NULL` | `predicate`, `condition` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `greatest(d38, d38b) IS NOT NULL` | `predicate`, `intArithmetic` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 IN (1.00, 12345678901234567890, -0.50)` | `predicate` |  | the OR of the equalities, each literal's two words in two slots of the long table | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `-d38 < d38b` | `predicate` |  | lo' = -lo and hi' = ~hi + (lo = 0): the borrow is the only carry, and Spark negates a wide value exactly | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `abs(d38) >= d38b` | `predicate` |  | each word of -d38 where the high word is negative | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_abs(d38) >= d38b` | `predicate` |  | a decimal cannot overflow, so `try_abs` is `abs` | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_negative(d38) < d38b` | `predicate` |  | a decimal cannot overflow, so it is `-d38` | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `IF(d18 > 0.00, d38, d19) < d38b` | `predicate`, `condition` |  | the choice on each word under one condition | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CASE WHEN d38 < 0.00 THEN d38b END <=> d38` | `predicate`, `condition` |  | a missing ELSE is a null in each word | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `coalesce(d38, d19) = d38b` | `predicate`, `condition` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `greatest(d38, d38b) > 0.00` | `predicate`, `intArithmetic` |  | keeps the running pick where the next operand is null or where both are valid and the pick is not smaller, once per word | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `least(d38, d19) <= 0.00` | `predicate`, `intArithmetic` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL lane pair values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `-d38` | none |  | lo' = -lo and hi' = ~hi + (lo = 0), stored as the two words | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `abs(d38)` | none |  |  | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_abs(d38)` | none |  |  | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_negative(d38)` | none |  |  | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `IF(d18 > 0.00, d38, d38b)` | `predicate`, `condition` |  | each word chosen under one condition | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CASE WHEN d38 < 0.00 THEN d38b END` | `predicate`, `condition` |  | a missing ELSE is a null in each word | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `coalesce(d38, d19)` | `condition` |  |  | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `greatest(d38, d38b)` | `intArithmetic` |  |  | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `least(d38, d38b, d19)` | `intArithmetic` |  |  | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### DECIMAL wide add

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d19 + d19 < d38` | `predicate` |  | DECIMAL(20, 2): the low words' carry an unsigned compare | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d19 - d18b >= d38` | `predicate` |  | a 64-bit operand sign-extended into the pair, its borrow | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 + d18b < d19` | `predicate` |  | two 64-bit operands into DECIMAL(19, 2), each sign-extended | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_add(d19, d18b) <= d38` | `predicate` |  | TRY's kernel is LEGACY's and ANSI's | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(l AS DECIMAL(20, 0)) - CAST(l2 AS DECIMAL(20, 0)) < CAST(l AS DECIMAL(20, 0))` | `predicate` |  | two BIGINTs under coercion's cast, at DECIMAL(21, 0) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d19 + d9s4 < d19` | `predicate` |  | DECIMAL(22, 4): the pair times 10^2, a one-limb WideMul of its low word | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l + d9 < d19` | `predicate` |  | DECIMAL(23, 2): the BIGINT times 10^2 into the pair | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(d18 AS DECIMAL(38, 10)) > d3810` | `predicate` |  | the infallible rescaling cast, a 64-bit value times 10^8 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 - d9s4 < 0` | `predicate` | `abs(d38) < 10000000000000000000000000000000000 AND if(d38 IS NULL OR d9s4 IS NULL, NULL, try_subtract(d38, d9s4) IS NOT NULL)` | capped at DECIMAL(38, 4): d38 times 10^2 behind the guard \|d38\| <= 10^36 - 1, the words then checked against 10^38 - 1 (VARKA-360c2); it fuses at four and eight long lanes only: 28 levels (maxChainDepth measured: compiles at 28, declines at 27) against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38 - d38b < d38` | `predicate` | `if(d38 IS NULL OR d38b IS NULL, NULL, try_subtract(d38, d38b) IS NOT NULL)` | capped at DECIMAL(38, 2): the wrapped words checked against 10^38 - 1, null under LEGACY, a declined batch under ANSI (VARKA-360c1) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_add(d38, d38b) <= d38` | `predicate` |  | the capped sum's TRY form, null past 10^38 - 1 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL wide add values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d19 + d19` | none |  | DECIMAL(20, 2): the sum's two words in Arrow's sixteen-byte slot | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d19 - d18b` | none |  | a 64-bit operand sign-extended into the pair | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d18 + d18b` | none |  | DECIMAL(19, 2) from two 64-bit operands | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_subtract(d19, d18b)` | none |  | TRY's kernel is LEGACY's and ANSI's | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(l AS DECIMAL(20, 0)) + CAST(l2 AS DECIMAL(20, 0))` | none |  | two BIGINTs under coercion's cast, at DECIMAL(21, 0) | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d19 - d9s4` | none |  | DECIMAL(22, 4): the pair rescaled by 10^2 before the borrow | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `l + d18` | none |  | DECIMAL(23, 2): the BIGINT times 10^2, both words of one WideMul | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d18 AS DECIMAL(38, 10))` | none |  | a 64-bit value times 10^8 into the pair | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d16s9 AS DECIMAL(36, 29))` | none |  | a 64-bit value times 10^20, the constant's two words | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(l AS DECIMAL(38, 4))` | none |  | a BIGINT times 10^4, its 19 integral digits kept | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(ts AS DECIMAL(20, 6))` | `decimalCast` |  | the microseconds, which are the unscaled value at scale 6, sign-extended | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d38 + d9s4` | none | `abs(d38) < 10000000000000000000000000000000000 AND if(d38 IS NULL OR d9s4 IS NULL, NULL, try_add(d38, d9s4) IS NOT NULL)` | capped at DECIMAL(38, 4): d38 times 10^2 behind the guard \|d38\| <= 10^36 - 1, both words then checked against 10^38 - 1 (VARKA-360c2); it fuses at four and eight long lanes only: 25 levels (maxChainDepth measured: compiles at 25, declines at 24) against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d38 + d38b` | none | `if(d38 IS NULL OR d38b IS NULL, NULL, try_add(d38, d38b) IS NOT NULL)` | capped at DECIMAL(38, 2): both words behind the 10^38 - 1 check | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_subtract(d38, d38b)` | none |  | the capped difference's TRY form, null past 10^38 - 1 | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### DECIMAL widening multiply

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d9 * d9b > 0.0000` | `predicate` |  | DECIMAL(19, 4), the narrowest widening product | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 * d18b >= d18 * d9` | `predicate` |  | DECIMAL(37, 4) against DECIMAL(28, 4): two products in one kernel, each one WideMul | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `l * d9 < 0.00` | `predicate` |  | DECIMAL(30, 2): the BIGINT under its cast, a 64-bit value | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(l AS DECIMAL(20, 0)) * CAST(l2 AS DECIMAL(20, 0)) <= 0.0` | `predicate` |  | DECIMAL(38, 0) capped from 41 digits, two BIGINTs, the product within 2^126 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d18 * 3.0 > d18` | `predicate` |  | DECIMAL(21, 3): a constant below 2^32, one limb | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_multiply(d16s9, d9) <= 0.00` | `predicate` |  | TRY's kernel is LEGACY's and ANSI's | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL widening multiply values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d9 * d9b` | none |  | DECIMAL(19, 4): both words of one WideMul in Arrow's sixteen-byte slot | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d18 * d18b` | none |  | DECIMAL(37, 4), the widest product of two decimals | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `l * d18` | none |  | DECIMAL(39, 2) capped to DECIMAL(38, 2), the scale kept | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_multiply(d18, d18b)` | none |  | TRY's kernel is LEGACY's and ANSI's | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d18 * 3.0` | none |  | DECIMAL(21, 3): a constant below 2^32, one limb | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### DECIMAL full multiply

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d19 * d18b < d19` | `predicate` |  | DECIMAL(38, 4): the shortcut, a WideMul and two cross terms | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d19 * d19 > d19` | `predicate` |  | DECIMAL(39, 4) capped to DECIMAL(38, 4), its scale kept: the sharp shortcut, the product still below 10^38 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d19 * d9 <= d9b` | `predicate` |  | DECIMAL(29, 4), 128 by 64: the 64-bit operand's term dropped | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_multiply(d19, d18b) >= d19` | `predicate` |  | TRY's kernel is LEGACY's and ANSI's | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL full multiply values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d19 * d18b` | none |  | DECIMAL(38, 4): both words of the pair product in Arrow's sixteen-byte slot | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d38 * d38b` | none | `if(d38 IS NULL OR d38b IS NULL, NULL, try_multiply(d38, d38b) IS NOT NULL)` | DECIMAL(77, 4) capped to (38, 4): form C's column sum, the low pair checked against 10^38 - 1 and the high words against the sign (VARKA-362b2); 28 levels (maxChainDepth measured: compiles at 28, declines at 27), against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d20 * l` | none | `if(d20 IS NULL OR l IS NULL, NULL, try_multiply(d20, l) IS NOT NULL)` | DECIMAL(41, 2) capped to (38, 2), 128 by 64: form C's column sum with the BIGINT on the right (VARKA-362b2); 28 levels (maxChainDepth measured: compiles at 28, declines at 27), against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_multiply(d38, d38b)` | none |  | TRY's kernel is LEGACY's: a product past 10^38 - 1 is null, so no batch is declined across it | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d18 * d38` | none | `if(d18 IS NULL OR d38 IS NULL, NULL, try_multiply(d18, d38) IS NOT NULL)` | DECIMAL(57, 4) capped to (38, 4): 128 by 64, the cast stripped, form C's checked column sum in Arrow's sixteen-byte slot (VARKA-362b2); 28 levels (maxChainDepth measured: compiles at 28, declines at 27), against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### DECIMAL rescale down

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d19s8 * d19s8b < d19s8` | `predicate` |  | DECIMAL(38, 15): the cut product's two words, rounded by one digit | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d3810 + d3810b > d3810 - d3810b` | `predicate` |  | DECIMAL(38, 9): the cut sum and difference, their 129th bit in the high word's sign | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_add(d3810, d3810b) >= d3810 - d3810b` | `predicate` |  | TRY's kernel is LEGACY's and ANSI's | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL rescale down values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d19s8 * d19s8b` | none |  | DECIMAL(38, 15): both words of the cut product in Arrow's sixteen-byte slot | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d3810 + d3810b` | none |  | DECIMAL(38, 9): both words of the cut sum | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d3810 - d3810b` | none |  | the difference's two words | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_add(d3810, d3810b)` | none |  | TRY's store is the same | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### DECIMAL cut product over 256 bits

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `try_multiply(d38s10, d38s10b)` | none |  | TRY's kernel is LEGACY's: a product past 10^38 - 1 is null, so no batch is declined across it; the family's first row, which the differential runs over the dense fixtures | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d38s10 * d38s10b` | none | `if(d38s10 IS NULL OR d38s10b IS NULL, NULL, try_multiply(d38s10, d38s10b) IS NOT NULL)` | DECIMAL(38, 6): the 256-bit product's four words, rounded by 14 digits, the quotient checked at full width with a live check; 62 levels (maxChainDepth measured: compiles at 62, declines at 61), against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d20s10 * d20s10b` | none |  | DECIMAL(38, 17): the same 256-bit product cut by 3 digits with the check dead by the operands' bounds; 49 levels (maxChainDepth measured: compiles at 49, declines at 48), so at two long lanes it declines and the row engine answers | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d38s38 * d38s38b` | none |  | DECIMAL(38, 37): the deepest cut, 39 digits, its check dead; 57 levels (maxChainDepth measured: compiles at 57, declines at 56), so at two long lanes it declines and the row engine answers | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### DECIMAL split sum

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d30s2 + d38s10` | none |  | DECIMAL(38, 9): the split form's two words, the operand of the smaller scale rescaled up by 7 digits and the finer one's magnitude rounded twice by one; 39 levels (maxChainDepth measured: compiles at 39, declines at 38, at the 128-bit long vector too), against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `d38s10 - d30s2` | none |  | the difference's two words, the operand of the smaller scale negated | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `try_add(d30s2, d38s10)` | none |  | TRY's store is the same | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |

#### DECIMAL digit sum

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d38s9 + d38s10` | none |  | DECIMAL(38, 8): the digit form's two words, four HALF_UP divisions over a magnitude plus a constant, the half points counted and the tie's direction; 49 levels (maxChainDepth measured: compiles at 49, declines at 48, at the 128-bit long vector too), against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `d38s10 - d38s9` | none |  | the difference's two words, the operand of the smaller scale negated; 50 levels (maxChainDepth measured: compiles at 50, declines at 49) | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `try_add(d38s9, d38s10)` | none |  | TRY's store is the same; 49 levels (maxChainDepth measured: compiles at 49, declines at 48) | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |

#### DECIMAL guarded split sum

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d38s0 + d38s10` | none | `d38s0 BETWEEN -99999999999999999999999999999999 AND 99999999999999999999999999999999 AND if(d38s0 IS NULL OR d38s10 IS NULL, NULL, try_add(d38s0, d38s10) IS NOT NULL)` | DECIMAL(38, 6): the split form behind the rescaled operand's guard, the cut `k = 4` and `i = 6`; 49 levels (maxChainDepth measured: compiles at 49, declines at 48, at the 128-bit long vector too), against the 128-bit long lane's cap of 16, so at two long lanes it declines and the row engine answers | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `d38s10 - d38s0` | none | `d38s0 BETWEEN -99999999999999999999999999999999 AND 99999999999999999999999999999999 AND if(d38s0 IS NULL OR d38s10 IS NULL, NULL, try_subtract(d38s10, d38s0) IS NOT NULL)` | the difference's two words, the operand of the smaller scale negated; 49 levels (maxChainDepth measured: compiles at 49, declines at 48) | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `try_add(d38s0, d38s10)` | none | `d38s0 BETWEEN -99999999999999999999999999999999 AND 99999999999999999999999999999999 AND if(d38s0 IS NULL OR d38s10 IS NULL, NULL, try_add(d38s0, d38s10) IS NOT NULL)` | TRY's store is the same; 49 levels (maxChainDepth measured: compiles at 49, declines at 48) | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |

#### DECIMAL remainder

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `try_mod(d38, d38b) > 0` | `predicate` |  | null on a zero divisor in every mode | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_mod(d38, d9b) = 0` | `predicate` |  | DECIMAL(9, 2), a pair by a 64-bit value: the low word alone | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `pmod(d38, 12345678901234567.89) < d38b` | `predicate` |  | the divisor added to a negative remainder; a non-zero literal divisor has no zero test | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `pmod(d9, 7.125) < 1.5` | `predicate` |  | DECIMAL(9, 2) by a literal: the remainder of two longs at scale 3, the BIGINT literal's form over a dividend always under 2^52 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL remainder values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `try_mod(d38, d38b)` | none |  | DECIMAL(38, 2): both words in Arrow's sixteen-byte slot | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `d38 % d19` | none | `CASE WHEN d38 IS NOT NULL THEN d19 <> 0 END` | DECIMAL(19, 2): the dividend's sign; a zero divisor raises REMAINDER_BY_ZERO under ANSI, so the batch declines and the row engine raises | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `mod(d38, d38b)` | none | `CASE WHEN d38 IS NOT NULL THEN d38b <> 0 END` | the same remainder | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `d38 % d9b` | none | `CASE WHEN d38 IS NOT NULL THEN d9b <> 0 END` | DECIMAL(9, 2): the low word and its sign extension | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `pmod(d38, d38b)` | none | `CASE WHEN d38 IS NOT NULL THEN d38b <> 0 END` | DECIMAL(38, 2) | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `try_mod(d18, d3810)` | none |  | DECIMAL(26, 10): the 64-bit dividend times 10^8 into the pair | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |
| `d9 % 7.5` | none |  | DECIMAL(3, 2) within a long: the BIGINT literal's quotient, multiplied back and subtracted | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `d19 % 7.5` | none |  | DECIMAL(3, 2): the literal rescaled at compile time, and no zero test | not emitted: a decimal rescale, checked sum or product past 18 digits, on an x86 host whose 64-bit species have two lanes or fewer: a pair is loaded and stored by two-vector rearranges, which C2 does not lower there (VARKA-597, VARKA-698) |

#### DECIMAL rescale and cut

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d19 < CAST(d38s38 AS DECIMAL(38, 21))` | `predicate`, `decimalCast` |  | DECIMAL(38, 21): d19 times 10^19 by two constant words, d38s38 cut by 17 digits and rounded HALF_UP | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d19 < d38s38` | `predicate`, `decimalCast` |  | d19 < ceil(d38s38, 21), the ceiling over two words, beside the rounded comparison | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(d38s38 AS DECIMAL(38, 0)) = d38s0` | `predicate`, `decimalCast` |  | DECIMAL(38, 0): d38s38 cut by all 38 digits, so it equals 0 below one half and 1 from it | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38s38 = d38s0` | `predicate`, `decimalCast` |  | floor(d38s38, 0) >= d38s0 and ceil(d38s38, 0) <= d38s0, so only a whole number equals one | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(d3810 AS DECIMAL(38, 0)) >= d38s0` | `predicate`, `decimalCast` |  | DECIMAL(38, 0): d3810 cut by 10 digits | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d3810 >= d38s0` | `predicate`, `decimalCast` |  | floor(d3810, 0) >= d38s0, beside the rounded comparison | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(d38s38 AS DECIMAL(38, 21)) <=> d19` | `predicate`, `decimalCast` |  | the null-safe equality at DECIMAL(38, 21) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38s38 <=> d19` | `predicate`, `decimalCast` |  | the exact equality, and true where both are null | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(d38, CAST(d38s38 AS DECIMAL(38, 2)))` | `predicate`, `decimalCast` |  | the null-safe equality at DECIMAL(38, 2), d38s38 cut by 36 digits | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(d38, d38s38)` | `predicate`, `decimalCast` |  | the exact null-safe equality at DECIMAL(38, 2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `coalesce(d19, d38s38) >= d19` | `predicate`, `condition`, `decimalCast` |  | a choice of two scales, each branch cast to DECIMAL(38, 21) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `IF(d9 > 0.00, d38s38, d19) >= d19` | `predicate`, `condition`, `decimalCast` |  | the choice's branches cast to DECIMAL(38, 21) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CASE WHEN d9 > 0.00 THEN d38s38 ELSE d19 END >= d19` | `predicate`, `condition`, `decimalCast` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38s0 BETWEEN CAST(d38s38 AS DECIMAL(38, 0)) AND CAST(d3810 AS DECIMAL(38, 0))` | `predicate`, `decimalCast` |  | two comparisons at DECIMAL(38, 0) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d38s0 BETWEEN d38s38 AND d3810` | `predicate`, `decimalCast` |  | two exact comparisons at DECIMAL(38, 0) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullif(d19, CAST(d38s38 AS DECIMAL(38, 21))) <=> d19` | `predicate`, `condition`, `decimalCast` |  | if(d19 = d38s38, null, d19), the test at DECIMAL(38, 21) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullif(d38s38, d19) <=> d38s38` | `predicate`, `condition`, `decimalCast` |  | if(d38s38 = d19, null, d38s38), the test exact | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(nvl2(d38s38, d19, d3810) AS DECIMAL(38, 2)) > d38b` | `predicate`, `condition`, `decimalCast` |  | if(d38s38 IS NOT NULL, d19, d3810) at DECIMAL(38, 10), cut to DECIMAL(38, 2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nvl2(d38s38, d19, d3810) > d38b` | `predicate`, `condition`, `decimalCast` |  | the choice at DECIMAL(38, 10), compared exactly by its ceiling at DECIMAL(38, 2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ifnull(d38s38, d19) >= d19` | `predicate`, `condition`, `decimalCast` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nvl(d38s38, d3810) >= d3810` | `predicate`, `condition`, `decimalCast` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullifzero(CAST(d38s38 AS DECIMAL(38, 28))) >= CAST(d38s38 AS DECIMAL(38, 28))` | `predicate`, `condition`, `decimalCast` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nullifzero(d38s38) >= d38s38` | `predicate`, `condition`, `decimalCast` |  | the zero test at DECIMAL(38, 37), exact | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `coalesce(d3810, i) >= d3810` | `predicate`, `condition` |  | an INT column cast to DECIMAL(38, 10): the int widened, times 10^10 | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `coalesce(d19, y1) >= d19` | `predicate`, `condition` |  | a TINYINT column cast to DECIMAL(19, 2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `IF(d9 > 0.00, s1, d38) >= d38` | `predicate`, `condition` |  | a SMALLINT branch cast to DECIMAL(38, 2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CASE WHEN d9 > 0.00 THEN i ELSE d19 END >= d19` | `predicate`, `condition` |  | an INT branch cast to DECIMAL(19, 2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `nvl2(d38b, i, d3810) > d3810` | `predicate`, `condition` |  | if(d38b IS NOT NULL, i, d3810) at DECIMAL(38, 10), compared at its own scale | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `coalesce(l, d19) >= d19` | `predicate`, `condition` |  | a BIGINT head, whose 19 digits fit the DECIMAL(22, 2) common type: valid where the column is | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `ifnull(l, d3810) >= d3810` | `predicate`, `condition` |  | a BIGINT head cast to DECIMAL(38, 10) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL rescale and cut values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `coalesce(d38s38, d19)` | `condition`, `decimalCast` |  | DECIMAL(38, 21): d19 times 10^19, d38s38 cut by 17 digits | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `IF(d18 > 0.00, d38s0, d3810)` | `predicate`, `condition`, `decimalCast` |  | DECIMAL(38, 0): d3810 cut by 10 digits | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CASE WHEN d38 < 0.00 THEN d38s38 ELSE d19 END` | `predicate`, `condition`, `decimalCast` |  | each branch cast to DECIMAL(38, 21) | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `ifnull(d38s38, d19)` | `condition`, `decimalCast` |  |  | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `nvl2(d38s38, d19, d3810)` | `predicate`, `condition` |  | DECIMAL(38, 10) | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `coalesce(d3810, i)` | `condition` |  | an INT column beside DECIMAL(38, 10): the int widened, times 10^10 (VARKA-359c) | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `IF(d18 > 0.00, s1, d38)` | `predicate`, `condition` |  | a SMALLINT branch cast to DECIMAL(38, 2) | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CASE WHEN d38 < 0.00 THEN y1 ELSE d19 END` | `predicate`, `condition` |  | a TINYINT branch cast to DECIMAL(19, 2) | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `ifnull(l, d19)` | `condition` |  | a BIGINT head cast to DECIMAL(22, 2), valid where the column is | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `nvl2(d38b, i, d3810)` | `predicate`, `condition` |  | an INT branch cast to DECIMAL(38, 10) | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### DECIMAL arithmetic

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `d9 + d9b < d18` | `predicate` |  | DECIMAL(10, 2), compared at DECIMAL(18, 2): the sum under the rescale-free cast coercion puts over it | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 - d8 >= d9b` | `predicate` |  | DECIMAL(10, 2) against DECIMAL(9, 2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d8 * d9 <= d9b` | `predicate` |  | DECIMAL(18, 4), the widest product of the long lane; d9b is rescaled by 10^2 to meet it | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_add(d9, d9b) > d18` | `predicate` |  | the TRY form is the same kernel: no sum within 18 digits overflows | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 * 0.5 > d9b` | `predicate` |  | the literal is DECIMAL(1, 1), its unscaled 5 a slot; the product is DECIMAL(11, 3) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 + 1.5 < d9b` | `predicate` |  | the literal is rescaled to the sum's scale at compile time | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 - d9s4 > 0.00` | `predicate` |  | DECIMAL(12, 4): d9 is rescaled by 10^2 before the subtract | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `d9 + d16s9 > d9s4` | `predicate` |  | DECIMAL(17, 9): a rescale of 10^7 under the add | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `-(d9 + d9b) = d9s4` | `predicate` |  | the negation of a sum, compared at DECIMAL(12, 4) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `try_multiply(d8, d9) IS NULL` | `predicate` |  | null only where an operand is: no product within 18 digits overflows, so TRY's null past the precision never fires | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### DECIMAL values

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CASE WHEN d9 < d9b THEN d9 ELSE d9b END` | `predicate`, `condition` |  | a DECIMAL(9, 2) choice, the comparison and the blend on the long lane | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `if(d9 < d9b, d18, d18b)` | `predicate`, `condition` |  | a DECIMAL(18, 2) choice under a DECIMAL(9, 2) condition | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `coalesce(d9, d9s4)` | `condition` |  | DECIMAL(11, 4): d9 times 10^2, then the first valid operand | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `greatest(d18, d18b)` | `intArithmetic` |  | the null-skipping pick, of one scale | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `least(d9, d9s4)` | `intArithmetic` |  | the null-skipping pick at DECIMAL(11, 4), d9 carrying its rescale | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `-d18` | none |  | a negation, which cannot overflow: an unscaled value within 18 digits is never the long lane's minimum | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `abs(d18)` | none |  | a compare with zero, a negation and a blend; the lanewise ABS is the decimalAbsLanewise option | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_subtract(d9, d9s4)` | none |  | DECIMAL(12, 4), row 349's difference stored by the same path: no difference within 18 digits overflows, so TRY's null never fires | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### Decimal casts

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(d9 AS BIGINT)` | `decimalCast` |  | the unscaled long divided by 10^2, truncating toward zero as Decimal.toLong does, one constant division | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d9 AS DOUBLE)` | `decimalCast` | `abs(d9) * 100 < 2251799813685248` | the unscaled long as a double and one division by 10^2, both exact for nine digits, which fit the target's significand (VARKA-350); the bounded L2D's window test never fires, nine digits being far inside 2^51 | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d16s9 AS BIGINT)` | `decimalCast` |  | at sixteen digits the magnitude is shifted right by 9 and divided by 5^9, and the sign put back | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d18 AS BIGINT)` | `decimalCast` | `abs(d18) * 100 < 18014398509481984` | at (18, 2) the magnitude is guarded below 2^54 before its shift, past which the row engine divides | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d9 AS INT)` | `decimalCast` |  | truncated, then narrowed: seven integral digits always fit an int, so no mode checks it | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(-d9 AS BIGINT)` | `decimalCast` |  | the cast of a computed value, the negation's unscaled long divided as a column's is | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d18 AS INT)` | `decimalCast` | `d18 > -2147483649 AND d18 < 2147483648` | the low bits under the legacy mode; under ANSI and TRY the exact rule, the truncated long checked against the int range, as Spark answers a decimal of eighteen digits read from the cache | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d9 AS SMALLINT)` | `decimalCast` | `d9 > -32769 AND d9 < 32768` | the short twin | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d9s4 AS TINYINT)` | `decimalCast` | `d9s4 > -129 AND d9s4 < 128` | the byte twin, at scale 4 | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_cast(d18 AS INT)` | `decimalCast` | `abs(d18) * 100 < 18014398509481984` | the range guard's nulling mode; only the division's guard declines a batch | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(CAST(d18 AS DECIMAL(12, 2)) AS BIGINT)` | `decimalCast` | `abs(d18) < 10000000000` | the precision check alone, which declines under ANSI the batch Spark raises on and nulls the lane under the legacy mode and TRY, then the truncation | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(CAST(d9 AS DECIMAL(7, 2)) AS FLOAT)` | `decimalCast` | `abs(d9) < 100000` | the precision cut to seven digits, then the unscaled long as a double and one division by 10^2, both exact (VARKA-350) | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(CAST(d9 AS DECIMAL(9, 4)) AS BIGINT)` | `decimalCast` | `abs(d9) < 100000` | a rescale up guarded before its multiply: the target's precision check moved onto the operand, so the multiply never wraps | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(CAST(l AS DECIMAL(18, 2)) AS BIGINT)` | `decimalCast` | `l BETWEEN -180143985094819 AND 180143985094819` | the bigint guarded below 10^16, then times 100, and the truncation's guard below 2^54, the narrower of the two | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(ym AS DECIMAL(10, 2))` | `decimalCast` | `CAST(ym AS INT) BETWEEN -99999999 AND 99999999` | the month count under a guard of eight digits, times 100; past it Spark raises under LEGACY too | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(ymy AS DECIMAL(20, 5))` | `decimalCast` |  | the whole years, the months divided by 12 toward zero, as a pair; every count fits, so no mode can fail | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_cast(ym AS DECIMAL(10, 2))` | `decimalCast` |  | the same guard nulling the lane | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(dtd AS DECIMAL(20, 5))` | `decimalCast` |  | the whole days as a pair; every count fits, so no mode can fail | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(CAST(dt AS DECIMAL(18, 6)) AS BIGINT)` | `decimalCast` | `abs(CAST(dt AS DECIMAL(20, 6))) < 288230376151.711744` | the microseconds are the unscaled value at scale 6, as a TIMESTAMP's are; past 18 digits Spark raises under LEGACY too, and the truncation's guard declines a batch past 2^58 microseconds | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d9 AS INTERVAL DAY)` | `decimalCast` |  | the unscaled value times 864000000, which every value of nine digits keeps in a long | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d18 AS INTERVAL SECOND)` | `decimalCast` | `abs(d18) <= 9223372036854.77` | the unscaled value times 10^4 under a guard at the long's end; past it Spark raises in every mode | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `try_cast(d18 AS INTERVAL SECOND)` | `decimalCast` |  | the same guard nulling the lane | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d9s4 AS INTERVAL MONTH)` | `decimalCast` |  | the months half away from zero: half of 10^4 added with the sign and one division, then narrowed to the int | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d18 AS TIMESTAMP)` | `decimalCast` |  | the seconds in microseconds: the unscaled value times 10^4, whose low 64 bits are Spark's answer past a long too | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d16s9 AS TIMESTAMP)` | `decimalCast` |  | past six digits of scale the quotient by 10^3, truncated | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d20 AS TIMESTAMP)` | `decimalCast` |  | the low word alone times 10^4, for a decimal of up to 34 digits; a wider one declines | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(d19s8 AS TIMESTAMP)` | `decimalCast` |  | the low word of the two words' quotient by 10^2, truncated; past the chain cap where a long vector has two lanes | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(ts AS DECIMAL(20, 2))` | `decimalCast` | `abs(CAST(ts AS DECIMAL(20, 6))) < 72057594037.922936` | the microseconds rounded half up by four digits, as a pair; only the division's guard declines a batch, past the year 4253 | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(ts AS DECIMAL(20, 8))` | `decimalCast` | `abs(CAST(ts AS DECIMAL(20, 6))) < 1000000000000` | the microseconds behind a bound of 18 digits, then times 100 in two words | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `CAST(CAST(ts AS DECIMAL(18, 6)) AS BIGINT)` | `decimalCast` | `abs(CAST(ts AS DECIMAL(20, 6))) < 288230376151.711744` | the microseconds are the unscaled value at scale 6, behind the precision check, then the truncation, whose division's guard declines a batch past 2^58 microseconds, the year 11103 | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### Decimal cast predicates

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(d9 AS BOOLEAN)` | `decimalCast` |  | the unscaled value against zero, which cannot fail | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(d18 AS BOOLEAN)` | `decimalCast` |  | the eighteen-digit twin: the unscaled long against zero, no division | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(d9s4 AS DECIMAL(9, 2)) < d9` | `predicate`, `decimalCast` |  | a rescale down by two digits, rounding half up: the half added with the value's sign, then one constant division; seven integral digits always fit, so no check | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(d16s9 AS DECIMAL(10, 2)) > d9` | `predicate`, `decimalCast` |  | a rescale down by seven digits at sixteen: the half added to the magnitude, shifted by 7 and divided by 5^7, the sign put back | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `i < d9` | `predicate`, `decimalCast` |  | type coercion's int into DECIMAL(10, 0) needs no guard, ten digits holding every int, then the widening rescale to DECIMAL(12, 2) | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(y1 AS DECIMAL(5, 2)) < 1.25` | `predicate`, `decimalCast` |  | a tinyint's three digits fit three integral digits, so no guard: the byte widened to the long lane, times 100, compared with a literal | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(s1 AS DECIMAL(7, 2)) > -3.50` | `predicate`, `decimalCast` |  | the smallint twin, five digits into five, compared with a negative literal | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `CAST(b AS DECIMAL(3, 2)) < 0.50` | `predicate`, `decimalCast` |  | the condition as 1 or 0 on the long lane, times 100, compared with a literal | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### Time arithmetic

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `t - t2` | `time` |  | a day-time interval, the nanosecond difference divided by a thousand | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `time_diff('HOUR', t, t2)` | `time` |  | the unit is a literal; a column of units would need a kernel per distinct value | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `time_diff('microsecond', t2, t)` | `time` |  | units are read case-insensitively, as DateTimeUtils reads them | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `time_trunc('MINUTE', t)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `time_trunc('MILLISECOND', t2)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t AS TIME(3))` | `time` |  | rounded down to milliseconds: a quotient and a product; no mode can fail | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t AS TIME(0))` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `hour(t)` | `time` |  | an int computed in the 64-bit lane and narrowed at the kernel's store; under another expression it narrows where it is | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `hour(t) + 1` | `time`, `intArithmetic` | `hour(t) < 2147483647` | the extract narrowed inside the tree, under an int add checked under ANSI; the check cannot fire, since an hour is at most 23 | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `minute(t2)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `second(t)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `time_to_millis(t)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `time_to_micros(t2)` | `time` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `time_from_millis(time_to_millis(t2))` | `time` | `time_to_millis(t2) BETWEEN 0 AND 86399999` | the count is guarded to the day's worth of its unit, where the multiply is exact; a count outside declines the batch and the row engine raises Spark's error, as for t + dt - so the count here is one that is inside the day by construction | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_micros(time_to_micros(t))` | `time` | `time_to_micros(t) BETWEEN 0 AND 86399999999` | the same guard over the microsecond count | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_seconds(x)` | `time` | `x > -5.0E-7D AND x < 86399.9999995D` | the seconds rounded half up to a microsecond as Spark rounds their shortest decimal, by one compare with the double nearest to the half, then D2L; the guard leaves out what Spark raises on; declined at an unknown level | not emitted: time_from_seconds over a floating value on an x86 host whose 64-bit species have two lanes or fewer: its range guard and its rounding are double-lane masks, which C2 does not lower there, and a kernel with the guard alone read 0.84 and 0.53 times the row path over a DOUBLE (VARKA-796) |
| `time_from_seconds(f)` | `time` | `CAST(f AS DOUBLE) > -5.0E-7D AND CAST(f AS DOUBLE) < 86399.9999995D` | the float widened exactly, then the same; declined at an unknown level | not emitted: time_from_seconds over a floating value on an x86 host whose 64-bit species have two lanes or fewer: its range guard and its rounding are double-lane masks, which C2 does not lower there, and a kernel with the guard alone read 0.84 and 0.53 times the row path over a DOUBLE (VARKA-796) |
| `time_from_millis(l)` | `time` | `l BETWEEN 0 AND 86399999` | a bigint column as the count, under the same guard | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_micros(l)` | `time` | `l BETWEEN 0 AND 86399999999` | the microsecond form over a bigint column | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_millis(i)` | `time` | `i BETWEEN 0 AND 86399999` | an int column, widened to the long lane before the guard | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_micros(i)` | `time` | `i >= 0` | an int column is under a day's microseconds, so only the lower end of the guard can decline | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_millis(s1)` | `time` | `s1 >= 0` | a short column, widened as the int one is | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_micros(y1)` | `time` | `y1 >= 0` | a byte column, widened as the int one is | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_millis(y1)` | `time` | `y1 >= 0` | the byte column's millisecond form | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `time_from_micros(s1)` | `time` | `s1 >= 0` | the short column's microsecond form | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |
| `t + INTERVAL '0 00:00:00' DAY TO SECOND` | `time` | `time_to_micros(t) + 0 BETWEEN 0 AND 86399999999` | a zero interval on purpose: this fixture reaches both ends of the day, so any other constant crosses midnight on some row, where Spark raises an error rather than a value. The sum is still guarded to the day - the domain adds the interval's microseconds, 0 here, to the time's; the crossing case, and a column interval, are VarkaTimeArithmeticSuite's | not emitted: a date, time or interval form that guards a range, checks a sum or rounds on a 64-bit lane, on an x86 host whose 64-bit species have two lanes or fewer: each is a mask, or a store by two-vector rearranges, which C2 does not lower there, and that form ran slower than the row path there (VARKA-689) |

#### TIME decimal outputs

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `time_to_seconds(t)` | `time` |  | a DECIMAL(14, 6), (n + 500) / 1000: the exact quotient by 10^9 rounded half up to six digits, written as the low word and its sign extension | per-lane: mask broadcast, mask cast, blend, compare to mask, other, mask test, mask logic, load or store |
| `extract(SECOND FROM t)` | `time` |  | a DECIMAL(8, 6), s * 10^6 + (n % 10^9) / 1000; Spark rounds a Double back to six digits, which lands on the same value for every (s, g) | per-lane: mask broadcast, mask cast, blend, compare to mask, other, mask test, mask logic, load or store |

#### Nanosecond timestamps to counts, dates and fields

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `unix_seconds(n9)` | `time`, `nanos` |  | the microsecond type's count of the first word, whose floor to a coarser unit is the value's | not emitted: unix_seconds or unix_millis, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `unix_millis(n9)` | `time`, `nanos` |  |  | not emitted: unix_seconds or unix_millis, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `unix_micros(n9)` | `time`, `nanos` |  | the first word itself | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `hour(n9)` | `time`, `nanos` |  | Spark casts the value to the microsecond type, which is its first word, and the field is that type's | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `minute(n9)` | `time`, `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `second(n9)` | `time`, `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `year(n9)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` | Spark casts the value to a DATE, which the first word alone decides | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `quarter(n9)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `month(n9)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `day(n9)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `dayofyear(n9)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `dayofweek(n9)` | `calendar`, `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `weekday(n9)` | `calendar`, `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `weekofyear(n9)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(YEAR FROM n9)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `last_day(n9)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `next_day(n9, 'MONDAY')` | `calendar`, `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `trunc(n9, 'MONTH')` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `datediff(n9, n9b)` | `calendar`, `intArithmetic`, `nanos` | `CAST(unix_date(CAST(n9 AS DATE)) AS BIGINT) - unix_date(CAST(n9b AS DATE)) BETWEEN -2147483648 AND 2147483647` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `date_diff(n9, n9b)` | `calendar`, `intArithmetic`, `nanos` | `CAST(unix_date(CAST(n9 AS DATE)) AS BIGINT) - unix_date(CAST(n9b AS DATE)) BETWEEN -2147483648 AND 2147483647` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `date_add(n9, 1)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) < 2147483647` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `date_sub(n9, 1)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) > -2147483648` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `dateadd(n9, 7)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) <= 2147483640` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `add_months(n9, 1)` | `calendar`, `intArithmetic`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `extract(SECOND FROM n9)` | `time`, `nanos` |  | a DECIMAL(11, 9): the microseconds of the minute times a thousand, and the nanoseconds within the microsecond | not emitted: extract(SECOND) of a timestamp, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form stores a DECIMAL by two-vector rearranges, which C2 does not lower there, and that form ran no faster than the row path (VARKA-699) |
| `hash(n9)` | `nanos`, `hash` |  | the first word hashed as a BIGINT, then the second as an INT | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(n9)` | `nanos`, `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `unix_nanos(n7)` | `nanos` | `unix_micros(n7) BETWEEN -999999999999999999 AND 999999999999999999` | a DECIMAL(21, 0): the first word times a thousand over 128 bits, plus the second | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `unix_nanos(n8)` | `nanos` | `unix_micros(n8) BETWEEN -999999999999999999 AND 999999999999999999` | a DECIMAL(21, 0): the first word times a thousand over 128 bits, plus the second | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `unix_nanos(n9)` | `nanos` | `unix_micros(n9) BETWEEN -999999999999999999 AND 999999999999999999` | a DECIMAL(21, 0): the first word times a thousand over 128 bits, plus the second | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `unix_seconds(z9)` | `time`, `nanos` |  | the microsecond type's count of the first word, whose floor to a coarser unit is the value's | not emitted: unix_seconds or unix_millis, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `unix_millis(z9)` | `time`, `nanos` |  |  | not emitted: unix_seconds or unix_millis, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `unix_micros(z9)` | `time`, `nanos` |  | the first word itself | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `hour(z9)` | `zone`, `nanos` |  | Spark casts the value to the microsecond type, which is its first word, and the field is that type's | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `minute(z9)` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `second(z9)` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `year(z9)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` | Spark casts the value to a DATE, which the first word alone decides | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `quarter(z9)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `month(z9)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `day(z9)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `dayofyear(z9)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `dayofweek(z9)` | `calendar`, `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `weekday(z9)` | `calendar`, `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `weekofyear(z9)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `extract(YEAR FROM z9)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `last_day(z9)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `next_day(z9, 'MONDAY')` | `calendar`, `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `trunc(z9, 'MONTH')` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `datediff(z9, z9b)` | `calendar`, `zone`, `nanos` | `CAST(unix_date(CAST(z9 AS DATE)) AS BIGINT) - unix_date(CAST(z9b AS DATE)) BETWEEN -2147483648 AND 2147483647` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `date_diff(z9, z9b)` | `calendar`, `zone`, `nanos` | `CAST(unix_date(CAST(z9 AS DATE)) AS BIGINT) - unix_date(CAST(z9b AS DATE)) BETWEEN -2147483648 AND 2147483647` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `date_add(z9, 1)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) < 2147483647` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `date_sub(z9, 1)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) > -2147483648` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `dateadd(z9, 7)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) <= 2147483640` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `add_months(z9, 1)` | `calendar`, `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `extract(SECOND FROM z9)` | `zone`, `nanos` |  | a DECIMAL(11, 9): the microseconds of the minute times a thousand, and the nanoseconds within the microsecond | not emitted: extract(SECOND) of a timestamp, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form stores a DECIMAL by two-vector rearranges, which C2 does not lower there, and that form ran no faster than the row path (VARKA-699) |
| `hash(z9)` | `nanos`, `hash` |  | the first word hashed as a BIGINT, then the second as an INT | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `xxhash64(z9)` | `nanos`, `hash` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `unix_nanos(z7)` | `nanos` | `unix_micros(z7) BETWEEN -999999999999999999 AND 999999999999999999` | a DECIMAL(21, 0): the first word times a thousand over 128 bits, plus the second | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `unix_nanos(z8)` | `nanos` | `unix_micros(z8) BETWEEN -999999999999999999 AND 999999999999999999` | a DECIMAL(21, 0): the first word times a thousand over 128 bits, plus the second | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |
| `unix_nanos(z9)` | `nanos` | `unix_micros(z9) BETWEEN -999999999999999999 AND 999999999999999999` | a DECIMAL(21, 0): the first word times a thousand over 128 bits, plus the second | not emitted: a DECIMAL operand of a projection entry, on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask or two-vector rearrange there, so the decimal slots' load and check, and a lane pair's compares, would run the Vector API's Java fallback, slower than the row engine (VARKA-597) |

#### Nanosecond timestamp predicates

| Predicate | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `n9 < n9b` | `predicate`, `nanos` |  | the first words decide, and where they are equal the second words | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 <= n9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 > n9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 >= n9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 = n9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 <=> n9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(n9, n9b)` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 BETWEEN n7 AND n9b` | `predicate`, `nanos` |  | the seven digits are widened to nine, which changes neither word | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 IN (TIMESTAMP_NTZ '2021-06-30 12:00:00.000000648', TIMESTAMP_NTZ '2021-06-01 00:00:00.000000001')` | `predicate`, `nanos` |  | an OR of equalities, up to eight literals | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 IS NULL` | `predicate`, `nanos` |  | the null of a value is the struct's, one for both words | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `n9 IS NOT NULL` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 < z9b` | `predicate`, `nanos` |  | the first words decide, and where they are equal the second words | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 <= z9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 > z9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 >= z9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 = z9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 <=> z9b` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `equal_null(z9, z9b)` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 BETWEEN z7 AND z9b` | `predicate`, `nanos` |  | the seven digits are widened to nine, which changes neither word | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 IN (TIMESTAMP_LTZ '2021-07-03 03:00:00.000000648Z', TIMESTAMP_LTZ '2021-06-01 00:00:00.000000001Z')` | `predicate`, `nanos` |  | an OR of equalities, up to eight literals | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 IS NULL` | `predicate`, `nanos` |  | the null of a value is the struct's, one for both words | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |
| `z9 IS NOT NULL` | `predicate`, `nanos` |  |  | not emitted: a filter's condition in a kernel driven at a 64-bit lane (BIGINT, DOUBLE, TIMESTAMP, TIMESTAMP_NTZ, TIME, day-time interval, DECIMAL), on an x86 host whose 64-bit species have two lanes or fewer: C2 lowers no mask there, and the selection would run the Vector API's Java fallback |

#### Nanosecond timestamps from nanosecond timestamps

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `coalesce(n9, n9b)` | `condition`, `nanos` |  | both words are picked by one null test | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `ifnull(n9, n9b)` | `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl(n9, n9b)` | `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `n9 + INTERVAL '1' DAY` | `time`, `nanos` | `if(n9 IS NULL, NULL, try_add(CAST(n9 AS TIMESTAMP_NTZ), INTERVAL '1' DAY) IS NOT NULL)` | the microsecond type's sum of the first word; an interval counts microseconds, so the second is kept | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `n9 - INTERVAL '0.000001' SECOND` | `interval`, `time`, `nanos` | `if(n9 IS NULL, NULL, try_add(CAST(n9 AS TIMESTAMP_NTZ), INTERVAL '-0.000001' SECOND) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `n9 + INTERVAL '1' MONTH` | `calendar`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `date_trunc('SECOND', n9)` | `zone`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -106751977 AND 106751977` | the microsecond type's cut of the first word, and 0 | not emitted: date_trunc to a unit under a day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the kernel divides by a long constant twice, the form of time_bucket that ran slower than the row path there (VARKA-790) |
| `date_trunc('DAY', n9)` | `zone`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -106751977 AND 106751977` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `date_trunc('MONTH', n9)` | `zone`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `time_bucket(INTERVAL '15' MINUTE, n9)` | `time`, `nanos` | `unix_date(CAST(n9 AS DATE)) BETWEEN -106751977 AND 106751977` | the bucket of the first word, from an origin on a whole microsecond | not emitted: time_bucket of a timestamp by a width under a day that divides it, or by more than one whole day, or by months from an origin with a time of day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form divides by a long constant twice, and that form ran slower than the row path there (VARKA-790) |
| `from_utc_timestamp(n9, 'America/Los_Angeles')` | `zone`, `nanos` |  | a zone's offset is whole seconds, so the second word is kept | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `to_utc_timestamp(n9, 'America/Los_Angeles')` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(NANOSECOND, i, n7)` | `intArithmetic`, `nanos` | `if(i IS NULL OR n7 IS NULL, NULL, try_add(CAST(n7 AS TIMESTAMP_NTZ), try_multiply(INTERVAL '0.000001' SECOND, i div 1000)) IS NOT NULL)` | cut to the 7 digits of the type | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(NANOSECOND, i, n8)` | `intArithmetic`, `nanos` | `if(i IS NULL OR n8 IS NULL, NULL, try_add(CAST(n8 AS TIMESTAMP_NTZ), try_multiply(INTERVAL '0.000001' SECOND, i div 1000)) IS NOT NULL)` | cut to the 8 digits of the type | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(NANOSECOND, i, n9)` | `intArithmetic`, `nanos` | `if(i IS NULL OR n9 IS NULL, NULL, try_add(CAST(n9 AS TIMESTAMP_NTZ), try_multiply(INTERVAL '0.000001' SECOND, i div 1000)) IS NOT NULL)` | the count split by floor into microseconds and a rest, whose sum with the second word carries one microsecond or none | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(NANOSECOND, l, n9)` | `nanos` | `l BETWEEN -2251799813685000 AND 2251799813684999 AND if(l IS NULL OR n9 IS NULL, NULL, try_add(CAST(n9 AS TIMESTAMP_NTZ), try_multiply(INTERVAL '0.000001' SECOND, l div 1000)) IS NOT NULL)` | a BIGINT count is guarded at 26 days | not emitted: timestampadd of a BIGINT count of nanoseconds, on an x86 host whose 64-bit species have two lanes or fewer: its range guard is a mask of a 64-bit lane, which C2 does not lower there (VARKA-667) |
| `coalesce(z9, z9b)` | `condition`, `nanos` |  | both words are picked by one null test | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `ifnull(z9, z9b)` | `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl(z9, z9b)` | `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `z9 + INTERVAL '1' DAY` | `zone`, `nanos` | `if(z9 IS NULL, NULL, try_add(CAST(z9 AS TIMESTAMP_LTZ), INTERVAL '1' DAY) IS NOT NULL)` | the microsecond type's sum of the first word; an interval counts microseconds, so the second is kept | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `z9 - INTERVAL '0.000001' SECOND` | `interval`, `zone`, `nanos` | `if(z9 IS NULL, NULL, try_add(CAST(z9 AS TIMESTAMP_LTZ), INTERVAL '-0.000001' SECOND) IS NOT NULL)` |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `z9 + INTERVAL '1' MONTH` | `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `date_trunc('SECOND', z9)` | `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -106751977 AND 106751977` | the microsecond type's cut of the first word, and 0 | not emitted: date_trunc to a unit under a day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the kernel divides by a long constant twice, the form of time_bucket that ran slower than the row path there (VARKA-790) |
| `date_trunc('DAY', z9)` | `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -106751977 AND 106751977` |  | not emitted: a local time resolved to an instant by the offset it had, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `date_trunc('MONTH', z9)` | `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -5394207 AND 11382643` |  | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `time_bucket(INTERVAL '15' MINUTE, z9)` | `zone`, `nanos` | `unix_date(CAST(z9 AS DATE)) BETWEEN -106751977 AND 106751977` | the bucket of the first word, from an origin on a whole microsecond | not emitted: time_bucket of a timestamp by a width under a day that divides it, or by more than one whole day, or by months from an origin with a time of day, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): the fused form divides by a long constant twice, and that form ran slower than the row path there (VARKA-790) |
| `from_utc_timestamp(z9, 'America/Los_Angeles')` | `zone`, `nanos` |  | a zone's offset is whole seconds, so the second word is kept | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `to_utc_timestamp(z9, 'America/Los_Angeles')` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(NANOSECOND, i, z7)` | `intArithmetic`, `nanos` | `if(i IS NULL OR z7 IS NULL, NULL, try_add(CAST(z7 AS TIMESTAMP_LTZ), try_multiply(INTERVAL '0.000001' SECOND, i div 1000)) IS NOT NULL)` | cut to the 7 digits of the type | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(NANOSECOND, i, z8)` | `intArithmetic`, `nanos` | `if(i IS NULL OR z8 IS NULL, NULL, try_add(CAST(z8 AS TIMESTAMP_LTZ), try_multiply(INTERVAL '0.000001' SECOND, i div 1000)) IS NOT NULL)` | cut to the 8 digits of the type | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(NANOSECOND, i, z9)` | `intArithmetic`, `nanos` | `if(i IS NULL OR z9 IS NULL, NULL, try_add(CAST(z9 AS TIMESTAMP_LTZ), try_multiply(INTERVAL '0.000001' SECOND, i div 1000)) IS NOT NULL)` | the count split by floor into microseconds and a rest, whose sum with the second word carries one microsecond or none | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `timestampadd(NANOSECOND, l, z9)` | `nanos` | `l BETWEEN -2251799813685000 AND 2251799813684999 AND if(l IS NULL OR z9 IS NULL, NULL, try_add(CAST(z9 AS TIMESTAMP_LTZ), try_multiply(INTERVAL '0.000001' SECOND, l div 1000)) IS NOT NULL)` | a BIGINT count is guarded at 26 days | not emitted: timestampadd of a BIGINT count of nanoseconds, on an x86 host whose 64-bit species have two lanes or fewer: its range guard is a mask of a 64-bit lane, which C2 does not lower there (VARKA-667) |
| `if(i > 0, n7, CAST(n9 AS TIMESTAMP_NTZ(7)))` | `predicate`, `condition`, `nanos` |  | both words are picked by one condition, here of the int lane | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN n7 < CAST(n9 AS TIMESTAMP_NTZ(7)) THEN n7 ELSE CAST(n9 AS TIMESTAMP_NTZ(7)) END` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(n7, CAST(n9 AS TIMESTAMP_NTZ(7)))` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(i, n7, CAST(n9 AS TIMESTAMP_NTZ(7)))` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(n7, CAST(n9 AS TIMESTAMP_NTZ(7)))` | `intArithmetic`, `nanos` |  | the first operand where it is not less or the second is null | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(n7, CAST(n9 AS TIMESTAMP_NTZ(7)))` | `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(i > 0, n8, n7)` | `predicate`, `condition`, `nanos` |  | both words are picked by one condition, here of the int lane | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN n8 < n7 THEN n8 ELSE n7 END` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(n8, n7)` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(i, n8, n7)` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(n8, n7)` | `intArithmetic`, `nanos` |  | the first operand where it is not less or the second is null | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(n8, n7)` | `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(i > 0, n9, n9b)` | `predicate`, `condition`, `nanos` |  | both words are picked by one condition, here of the int lane | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN n9 < n9b THEN n9 ELSE n9b END` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(n9, n9b)` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(i, n9, n9b)` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(n9, n9b)` | `intArithmetic`, `nanos` |  | the first operand where it is not less or the second is null | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(n9, n9b)` | `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(i > 0, z7, CAST(z9 AS TIMESTAMP_LTZ(7)))` | `predicate`, `condition`, `nanos` |  | both words are picked by one condition, here of the int lane | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN z7 < CAST(z9 AS TIMESTAMP_LTZ(7)) THEN z7 ELSE CAST(z9 AS TIMESTAMP_LTZ(7)) END` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(z7, CAST(z9 AS TIMESTAMP_LTZ(7)))` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(i, z7, CAST(z9 AS TIMESTAMP_LTZ(7)))` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(z7, CAST(z9 AS TIMESTAMP_LTZ(7)))` | `intArithmetic`, `nanos` |  | the first operand where it is not less or the second is null | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(z7, CAST(z9 AS TIMESTAMP_LTZ(7)))` | `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(i > 0, z8, z7)` | `predicate`, `condition`, `nanos` |  | both words are picked by one condition, here of the int lane | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN z8 < z7 THEN z8 ELSE z7 END` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(z8, z7)` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(i, z8, z7)` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(z8, z7)` | `intArithmetic`, `nanos` |  | the first operand where it is not less or the second is null | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(z8, z7)` | `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `if(i > 0, z9, z9b)` | `predicate`, `condition`, `nanos` |  | both words are picked by one condition, here of the int lane | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CASE WHEN z9 < z9b THEN z9 ELSE z9b END` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nullif(z9, z9b)` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `nvl2(i, z9, z9b)` | `predicate`, `condition`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `greatest(z9, z9b)` | `intArithmetic`, `nanos` |  | the first operand where it is not less or the second is null | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `least(z9, z9b)` | `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, mask cast, blend, compare to mask, mask test, mask logic, load or store, other |
| `convert_timezone('America/Los_Angeles', 'Europe/Amsterdam', n9)` | `zone`, `nanos` |  | as the TIMESTAMP_NTZ's over the first word; the second is kept | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Nanosecond timestamp casts

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `CAST(n9 AS DATE)` | `intArithmetic`, `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIMESTAMP_NTZ)` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIMESTAMP)` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIME(6))` | `time`, `nanos` |  | the nanoseconds within the microsecond are cut off whole | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIME(9))` | `time`, `nanos` |  | the second word added to the nanosecond of the day | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(dy AS TIMESTAMP_NTZ(9))` | `intArithmetic`, `nanos` | `unix_date(dy) BETWEEN -106751991 AND 106751991` | the microsecond type's cast, and 0 | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ntzy AS TIMESTAMP_NTZ(9))` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ltzy AS TIMESTAMP_NTZ(9))` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIMESTAMP_NTZ(7))` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIMESTAMP_NTZ(7))` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t9 AS TIMESTAMP_NTZ(7))` | `time`, `nanos` | `if(t9 IS NULL, NULL, try_make_timestamp_ntz(current_date(), CAST(t9 AS TIME(6))) IS NOT NULL)` | the query's current date at the time of day | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIMESTAMP_NTZ(8))` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIMESTAMP_NTZ(8))` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t9 AS TIMESTAMP_NTZ(8))` | `time`, `nanos` | `if(t9 IS NULL, NULL, try_make_timestamp_ntz(current_date(), CAST(t9 AS TIME(6))) IS NOT NULL)` | the query's current date at the time of day | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n8 AS TIMESTAMP_NTZ(9))` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIMESTAMP_NTZ(9))` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t9 AS TIMESTAMP_NTZ(9))` | `time`, `nanos` | `if(t9 IS NULL, NULL, try_make_timestamp_ntz(current_date(), CAST(t9 AS TIME(6))) IS NOT NULL)` | the query's current date at the time of day | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS DATE)` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIMESTAMP_NTZ)` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIMESTAMP)` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIME(6))` | `time`, `zone`, `nanos` |  | the nanoseconds within the microsecond are cut off whole | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIME(9))` | `time`, `zone`, `nanos` |  | the second word added to the nanosecond of the day | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(dy AS TIMESTAMP_LTZ(9))` | `zone`, `nanos` | `unix_date(dy) BETWEEN -106751991 AND 106751991` | the microsecond type's cast, and 0 | not emitted: a local time resolved to an instant by the gap's end, on an x86 host whose 64-bit species have two lanes or fewer: refused there, since its kernel was not measured faster than the row engine (VARKA-689) |
| `CAST(ntzy AS TIMESTAMP_LTZ(9))` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(ltzy AS TIMESTAMP_LTZ(9))` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIMESTAMP_LTZ(7))` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIMESTAMP_LTZ(7))` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t9 AS TIMESTAMP_LTZ(7))` | `zone`, `nanos` | `if(t9 IS NULL, NULL, try_make_timestamp_ntz(current_date(), CAST(t9 AS TIME(6))) IS NOT NULL)` | the query's current date at the time of day | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIMESTAMP_LTZ(8))` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z9 AS TIMESTAMP_LTZ(8))` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t9 AS TIMESTAMP_LTZ(8))` | `zone`, `nanos` | `if(t9 IS NULL, NULL, try_make_timestamp_ntz(current_date(), CAST(t9 AS TIME(6))) IS NOT NULL)` | the query's current date at the time of day | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(n9 AS TIMESTAMP_LTZ(9))` | `zone`, `nanos` |  |  | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |
| `CAST(z8 AS TIMESTAMP_LTZ(9))` | `nanos` |  |  | per-lane: mask broadcast, compare to mask, mask test, mask logic, load or store, other |
| `CAST(t9 AS TIMESTAMP_LTZ(9))` | `zone`, `nanos` | `if(t9 IS NULL, NULL, try_make_timestamp_ntz(current_date(), CAST(t9 AS TIME(6))) IS NOT NULL)` | the query's current date at the time of day | per-lane: mask broadcast, blend, compare to mask, mask test, mask logic, load or store, other |

#### Counts of nanoseconds since the epoch

| Expression | Switches | Domain | Notes | 128-bit lanes |
|---|---|---|---|---|
| `timestamp_nanos(l)` | `nanos` |  | the floor division of the count by a thousand, and the rest; every BIGINT has both | not emitted: timestamp_nanos, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `timestamp_nanos(i)` | `intArithmetic`, `nanos` |  | the count widened | not emitted: timestamp_nanos, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `timestamp_nanos(s1)` | `integralCast`, `nanos` |  |  | not emitted: timestamp_nanos, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |
| `timestamp_nanos(y1)` | `integralCast`, `nanos` |  |  | not emitted: timestamp_nanos, on an x86 host whose 64-bit species have two lanes or fewer and whose long-to-double conversions fall back (no AVX512DQ): no run has shown the fused form faster than the row path there (VARKA-667) |

<!-- END generated coverage table -->

### How each row is verified

Every row above runs in the differential suites, which compare the fused kernel with Spark's
row engine on generated data. Beyond that, each row names how it is verified, in
`sql/varka/coverage.json`'s `verified` field: a refinement in `sql/varka/proofs/refinement.smt2`
(the kernel proved equal to the SQL specification, with Spark's departures named), a rendered
refinement in `sql/varka/proofs/decimal_refinement.smt2` (the same proof, its kernel printed from
the IR the compiler builds and its specification read from Spark's expression), a lowering
proof under `sql/varka/proofs/`, a test that sweeps the row's whole input domain, a planned row
that owes it, or `differential`, the differential suites alone. `VarkaCoverageSuite` fails a row
whose entry names something that does not exist. The counts, per column type of the row's
operands (a row counts once for each type it reads):

<!-- BEGIN generated verification counts -->

| Type | Rows | refinement | rendered | proof | exhaustive | owed | differential |
| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `bigint` | 172 | 0 | 0 | 17 | 0 | 2 | 153 |
| `bool` | 44 | 0 | 0 | 1 | 14 | 0 | 29 |
| `byte` | 79 | 0 | 0 | 1 | 0 | 10 | 68 |
| `date` | 224 | 17 | 0 | 0 | 1 | 0 | 206 |
| `dec` | 272 | 1 | 52 | 84 | 1 | 0 | 134 |
| `double` | 154 | 0 | 0 | 1 | 12 | 0 | 141 |
| `dt` | 88 | 2 | 0 | 16 | 0 | 0 | 70 |
| `float` | 83 | 0 | 0 | 0 | 0 | 0 | 83 |
| `int` | 332 | 14 | 0 | 17 | 6 | 1 | 294 |
| `ltz` | 126 | 0 | 0 | 5 | 0 | 0 | 121 |
| `ltz_ns` | 86 | 0 | 0 | 0 | 0 | 0 | 86 |
| `ntz` | 102 | 0 | 0 | 13 | 0 | 0 | 89 |
| `ntz_ns` | 87 | 0 | 0 | 0 | 0 | 0 | 87 |
| `short` | 79 | 0 | 0 | 1 | 0 | 10 | 68 |
| `time` | 73 | 4 | 0 | 5 | 1 | 2 | 61 |
| `ym` | 73 | 7 | 0 | 3 | 0 | 2 | 61 |

<!-- END generated verification counts -->

## Glossary

Varka's code and documents lean on about two dozen words that mean something
specific here. Two are worth flagging before the list, because they are ordinary
English elsewhere and technical terms here: a **lane** is one element of a
vector register, not a code path; and a **word** is always a 64-bit validity
bitmask, never a machine word or a token of text.

| Term | What it means here |
| :--- | :--- |
| **lane** | One element position in a vector register. A 512-bit register holds 16 int32 lanes, a 256-bit one 8. Nearly every loop in the engine is written per lane group rather than per row. |
| **lane group** | The rows one vector register holds - the unit every emitted loop iterates over. Its size is the JVM's preferred species width divided by four bytes, so 16 rows at 512 bits. Not a fixed number: the same kernel runs a different group size on a narrower machine. |
| **lane type** | The width a node's value occupies, and a property of its physical representation rather than its Spark type: `DATE`, `INT` and a year-month interval are all the same 32-bit lane. Carried by the IR's leaves, derived at every other node, and refused where a node's operands disagree. |
| **species** | The Vector API's term for a lane type and width together, e.g. `IntVector.SPECIES_512`. What `-XX:MaxVectorSize` ultimately selects. |
| **epilogue** | The rows left over when the row count is not a whole number of lane groups. Varka runs them as one more iteration of the *same* vector body under a partial mask, rather than as a scalar loop - so there is one body to maintain, not two. |
| **word** | A 64-bit mask of validity bits, one bit per row, for one lane group: `0L` means every row null, `-1L` means none null, anything else is the row-by-row truth. Each node's word is computed from its children's - AND for operations that a null poisons, OR for `greatest`/`least`, a blend for `IF`. "The word" in this codebase never means anything else. |
| **validity buffer** | Arrow's per-column null map: one bit per row, set meaning *valid*. Bit-packed, so it is read a `long` at a time and turned into a mask - reading it a byte per lane would be a correctness bug, not a slow path. |
| **morsel** | The pair of Panama `MemorySegment`s a kernel reads and writes: an Arrow column's data buffer and its validity buffer, mapped zero-copy, off-heap. No per-row object is ever created on the fast path. |
| **dense body / masked body** | The two loop bodies every emitted kernel carries. A batch whose referenced inputs contain no nulls at all runs the *dense* body, which does no validity bookkeeping; anything else runs the *masked* body. The choice is one test per batch, not per row. |
| **fused kernel** | The class Varka emits at runtime for one projection or filter: a single vector loop computing every output, with intermediates living in registers. It implements `VarkaFusedKernel`. |
| **shape** | A plan's structure with its constants removed - the thing two queries share when they differ only in literal values. Literals travel separately as runtime arguments, so `date_add(d, 1)` and `date_add(d, 7)` have one shape and share one emitted class. |
| **shape cache** | A bounded LRU of emitted classes keyed by shape, shared *across tasks*. The cost it saves is not emission - that is about 80 microseconds - but JIT warm-up: a re-defined class is a new class to HotSpot and re-pays the whole tier ladder, 13 to 50 ms per task. Reusing the loaded class is the only thing that avoids it. |
| **literal slot** | An index into the kernel's runtime argument array where a folded constant lives. Why the IR carries no literal *values*: keeping them out is what makes the shape the identity. |
| **selection bitmap** | A filter's output: one bit per row, set meaning the predicate is known true. An unknown row - a null under the comparison - reads as false by construction, which is SQL's `WHERE` semantics for free. |
| **partial eligibility** | A projection qualifies when *at least one* of its entries compiles. The rest are forwarded zero-copy or left to stock Spark, and the results merge. Eligibility is per entry, not all-or-nothing, with one exception: a projection whose residual entries outnumber and outweigh its fused ones is left whole to stock Spark under every consumer, since Spark's one whole-stage loop is then faster than the kernel and the per-row evaluation of the residual entries (VARKA-613). |
| **decline** | A compile-time refusal: the compiler cannot translate an expression, or the emitter will not build a shape. Declining is a normal outcome, not an error - the query runs on stock Spark instead. |
| **ghost fallback** | The run-time counterpart: if an emitted kernel fails on a batch, that batch is recomputed by the ordinary row engine and the query still returns the right answer. The Janino projection behind it is compiled lazily, only if some batch actually needs it. |
| **civil-from-days** | The calendar algorithm turning a day count since the epoch into year, month and day (Neri and Schneider's, transcribed in `sql/varka/papers`). Branch-free and 31 vector operations, which is why several outputs over one date share it. |
| **prefix** | The shared front half of `civil-from-days`. Calendar fields over the same date compute it once per lane group and each take their own tail from it, so `year(d)` beside `month(d)` costs barely more than one of them. |
| **range guard** | A runtime check that a date lies inside the range the decomposition is exact over. Where it sits matters: it is placed on the *producer* of a value rather than on each consumer, so one check covers every calendar field downstream. |
| **guarded producer** | A node that carries such a check on its own result - typically `date_add`/`date_sub` with a column offset, where the shift is not knowable at compile time. |
| **op count** | Vector operations in an emitted loop body, as `dev/varka_emit.sh --table` reports them. The project's unit for "how much work is this expression", used to size methods and to choose benchmark entries. |
| **fixed share** | `(wall time - executor time) / wall time` for a benchmark iteration: the fraction spent scheduling rather than computing. A run is failed above 5%, because below that the number measures the kernel and above it measures Spark's job overhead. |
| **datapath probe** | A measurement of *lanes per nanosecond* at 128, 256 and 512 bits. It answers the only question that matters for a benchmark claim - how many wide operations the machine issues per cycle - which no CPU flag reports: some server parts carry the full AVX-512 flag set and still issue 512-bit work at two thirds the rate. |

## Architecture

### One query's journey

Two things happen at different times, and most confusion about this engine comes
from mixing them up. **Plan time** decides what Varka will run and builds a
class to run it. **Run time** executes that class over Arrow buffers, batch by
batch.

```
PLAN TIME  - once per plan shape
===============================================================================

   Catalyst physical plan
            |
            v
   VarkaColumnarRule ............ finds a projection or filter over a
            |                     columnar source and asks: is it eligible?
            v
   VarkaExpressionCompiler ...... translates each entry from Catalyst
            |                     into the IR  -- or DECLINES it
            |
            |  declined ------> entry stays on stock Spark. A projection is
            |                   still taken if ANY entry compiled; the rest
            |                   are forwarded zero-copy or left as residual.
            v
   VarkaVectorIR ................ records over int32 lanes. Literal VALUES
            |                     do not appear - a folded constant becomes
            |                     a slot index, so two queries differing only
            |                     in constants have one shape.
            v
   VarkaLoopEmitter ............. walks the IR and assembles bytecode with
            |                     the Class-File API. Intermediates stay on
            |                     the operand stack, so they stay in vector
            |                     registers.
            v
   a class implementing VarkaFusedKernel
            |
            +--> VarkaShapeCache  one class per shape, reused across tasks:
                                  emitting costs ~80us, but re-defining a
                                  class costs a fresh JIT warm-up per task.


RUN TIME  - once per batch
===============================================================================

   Arrow ColumnarBatch
            |
            v
   VarkaMorsel .................. maps each column's data and validity
            |                     buffers onto Panama MemorySegments.
            |                     Zero-copy: nothing is materialised.
            v
   the emitted kernel's run(...)
            |
            |   are all referenced inputs null-free for THIS batch?
            |
            +-- yes --> dense body ...... no validity bookkeeping at all
            |
            +-- no ---> masked body ..... one 64-bit validity word per lane
            |                             group; each node's word computed
            |                             from its children's
            |
            |   ...both then run the epilogue for the rows past the last
            |   whole lane group - the same body under a partial mask,
            |   not a scalar loop.
            |
            +-- refuses the batch --> the ghost fallback: this batch is
            |                         recomputed by the row engine, and the
            |                         query still returns the right answer.
            v
   output columns (+ a selection bitmap, for a filter)
            |
            v
   VarkaProjectExec / VarkaFilterExec / VarkaColumnarToRowExec
            |
            v
   back to Spark - columnar to the next columnar operator, or converted to
   rows at the boundary. Crossing to rows costs about 25 ns per row, which
   is why a cheap predicate feeding COUNT(*) can lose to stock Spark while
   the same predicate feeding a columnar consumer wins by an order of
   magnitude - the kernel is identical; only the boundary differs.
```

**The one property worth carrying away**: every arrow labelled *declines* or
*refuses* leads somewhere correct. The compiler can decline an expression, the
emitter can refuse a shape, the kernel can refuse a batch - and each falls back
to stock Spark at that granularity. Nothing in this diagram can produce a wrong
answer by giving up.

### Columnar morsels

Spark's `DateType` columns reach Varka as Arrow `DateDayVector` (int32 days)
with a bit-packed validity buffer (1 bit per row, bit set = valid); an
`IntegerType` column arrives as an `IntVector` and a year-month interval as an
`IntervalYearVector`, both `BaseFixedWidthVector`s of width four with the same
buffer layout, which is why the lane code is unaware of the difference. A morsel
maps the data and validity buffers onto zero-copy Panama `MemorySegment`s, so
no heap objects are built per row:

    data segment     -> bytes of `4 * rowCount`
    validity segment -> bytes of `(rowCount + 7) / 8`, only when the column has
                        neither no nulls nor is fully null

The validity buffer is bit-packed. A byte-per-lane read would be a correctness
bug; the kernels instead load a `long` and build a `VectorMask` with
`VectorMask.fromLong`.

### The emitted fused loop

The live compute path since milestone 2. `VarkaExpressionCompiler` translates
an eligible projection into a small vector IR (`VarkaVectorIR` - column refs,
literal slots, arithmetic, comparisons, conditionals); `VarkaLoopEmitter`
assembles a class implementing `VarkaFusedKernel` from it with the Class-File
API - no Java source, no Janino, no external bytecode library. The emitted
class has a deliberate method anatomy:

* A per-batch dispatch picks one of two twin bodies: a *dense* body with
  unmasked loads and stores when every input is null-free (measured 2.3-2.9x
  the masked body in VARKA-10), and a *masked* body that builds a
  `VectorMask` per lane group from the bit-packed validity words otherwise.
  Since VARKA-70 the masked *driver* writes an output's validity bitmap once
  per batch wherever it is a pure AND/OR of the input bitmaps - which is every
  calendar field, every date arithmetic node, `datediff` and the picks - and
  the loop then neither writes it per group nor, where nothing else reads
  them, loads the input words per group; for such a shape the masked loop and
  epilogue are the dense ones' bytes. What stays per group is what is not a
  function of input bitmaps: a filter's selection bitmap, `IF`/`CASE`'s blend,
  `make_date`'s validity test, and every word a range guard or a comparison
  still reads. `greatest` and `least` are served for their own validity and
  still read both operands' words per group, because that is how the value is
  built - the null operand is substituted by the other - so they gain less
  than the calendar shapes do. A tree that mixes the two operators, such as
  `datediff(greatest(d, d2), greatest(d3, d4))`, is not served at all and
  keeps its per-group write.
* The vector walk is split into sibling loop methods, one output group per
  method, plus a shared *epilogue* method for the remainder rows. A group's
  outputs are priced by the vector ops their nodes emit, and a group grows up
  to `FUSED_CEILING` (400) while the emit cost model predicts its methods
  within the byte and call-site budgets, with the plan's margins (VARKA-254);
  where the model cannot bound it, the older rule binds - `GROUP_BUDGET` (16)
  ops a method, or up to the ceiling where the outputs share a calendar prefix
  (VARKA-32). The built class is then measured, and a method over a limit has
  its group split. Separate methods, not one big loop: each gets its own C2 compilation,
  so no method's inlining budget can starve another's intrinsics - VARKA-10
  measured 3-4x on exactly that cliff, and VARKA-24 measured the same cliff
  from the other side when it tried leaving the epilogue inline in a kernel's
  loop method.
* Each body's *driver* - the method that prepares every output's validity,
  takes the all-null shortcut and calls the loop and epilogue methods in turn -
  does its per-output work in one call reading a table baked into the class,
  rather than as code repeated for each output (VARKA-190). So it grows by two
  calls per loop-method group, 44 bytes, and not with the outputs, the columns
  or the literals: repeated per output it passed the 8000-byte
  `HugeMethodLimit` at about 140 outputs, which capped how wide one kernel
  could be. Past about 180 groups even those calls pass the limit, and the
  driver then moves them into *stage* methods, each calling a run of groups,
  which it calls in turn; the stages are sized from the driver's measured
  bytes, so the class is built once more and no width is capped by its driver.
* Interned subtrees (DAG-CSE) are computed once per lane group and reused
  across outputs; literals are hoisted to broadcast vectors in the prologue.
* Below the node level, the calendar extractions share their civil-from-days
  decomposition: `year(d)`, `month(d)`, `dayofmonth(d)`, `quarter(d)` and
  `add_months(d, n)` are distinct IR nodes, but a method that emits several of
  them over one date runs the 29-op decomposition once and gives each output
  only its own tail (VARKA-32). The grouping keeps such outputs in one loop
  method for exactly that reason - an output that reuses a prefix the method
  already computes may join it up to `FUSED_CEILING` whichever rule bounds the
  group - so the hot loop pays the decomposition once: the four-field projection runs at 1762.6 M rows/s against 818.0 with
  a method per field (2.15x at AVX-512, 2.51x at 128-bit; the parity file).
  The epilogue, the one method every output shares, decomposes once per date
  as well, which is what keeps a wide date projection's epilogue small enough
  for HotSpot to compile at all.
* Caps: chains up to 16 levels deep, or 64 for a chain whose values are all on
  the `INT` lane, and where a vector is 256 bits or wider 64 for one whose values
  are all on the `BIGINT` lane and 32 for one that mixes those two, and up to `MAX_INPUTS` (64)
  input columns per kernel. A projection over more columns is served by
  several kernels, run in turn over each batch into one output batch: the
  compiler compiles the entries one kernel sets aside into a further kernel,
  and verbose `EXPLAIN` names the kernel of each such entry (VARKA-190). A
  kernel's size is bounded by the byte budget rather than by ops;
  `MAX_FUSED_NODES` (64 ops) applies only with the budget off. A chain past
  its depth falls back.

The day-shift nodes wrap on overflow, so the compiler builds one only where no
wrapped day can be answered, and a checked int operation elsewhere, since Spark's
`DateAdd` and `DateSub` raise in every mode (VARKA-809). The int arithmetic nodes
carry their evaluation mode, described in the
surface list above; where a checked one is emitted, the sign test's mask joins
the same accumulator VARKA-52's range guard uses, so both kinds of refusal
leave the loop through one status bit. The rows past `loopBound` are one more iteration of the
same lane-group body under the mask `VectorSpecies.indexInRange` builds for a
partial group (VARKA-24): the loop stays unmasked, only the epilogue's loads and
stores take their masked overloads, and the lane count becomes the remainder so
every validity access stays bounded by the group. This replaced a scalar tail
that lowered every IR node a second time - the half of the emitter that would
otherwise have had to grow with every node type added after it. One invariant
comes with it: lanes outside the mask read `0`, so no operation in the walk may
trap on `0`.

The milestone-1 per-op kernels (`DateVectorOps.vectorAddDays` and friends)
remain in the engine as reference code and as the differential oracle for the
emitter's tests. The per-op dispatcher machinery they were once called through -
the `ClassFileCodegenSupport` trait, the `VarkaClassFileGen` assembler and the
kernel-shape interfaces - was retired in VARKA-17, along with the
`CodeAndComment` cache-key field it fed (`m2/PLAN.md` section 8).

### The IR in pictures

Three Graphviz drawings of `VarkaVectorIR` live under `docs/img/varka/`, each
as a `.dot` source and the `.svg` rendered from it (`dot -Tsvg x.dot -o x.svg`;
`-Tpng`/`-Tjpg` for a raster). They are a snapshot of the node set as of VARKA-61 (5 September 2026) and are re-rendered when a node is added, in the same
change that re-pins the shape hash.

* `varka-ir-hierarchy.svg`: what a node *is* - the sealed `permits` lists as a
  tree, grouped into the leaves, day arithmetic, the mod-7 family, selection,
  `AddMonths`, the `Chrono` family and the `Cond` family, with each record's
  components, its output kind (date, int field, mask) and its weight against
  `GROUP_BUDGET`.

  ![The sealed node families of VarkaVectorIR](img/varka/varka-ir-hierarchy.svg)

* `varka-ir-dataflow.svg`: what a node *takes* - every operator with one port
  per input component, typed edges from the kinds of value that can feed each
  port (a date value, an int field, a stored int column, a derived int32
  column from a leaf, a literal slot, a condition), and what each operator
  produces.

  ![Data flow between the IR nodes](img/varka/varka-ir-dataflow.svg)

* `varka-ir-levels.svg`: the same data flow in levels, bottom to top - the
  kernel's inputs, the leaves, the date producers, the field extractors, the
  conditions and selection, and what the user sees - with the SQL that
  compiles to each node written on it, and the emitter's two below-the-IR
  fragments drawn in as a dashed layer: the civil-from-days prefix that every
  calendar tail and `AddMonths` share within a lane group, and the mod-7
  lowering, which is emitted per node.

  ![The IR by data flow, in levels](img/varka/varka-ir-levels.svg)

### The shape cache, class loaders and Metaspace

VARKA-14 measured the cost of the original per-task lifecycle: every task
defined a fresh class, so HotSpot re-ran the whole tier ladder - interpreter,
C1 with boxed vectors, C2 OSR - a fixed 13-50 ms per task that emission (~80
us) never was. Since VARKA-18 the loaded class is shared instead:
`VarkaShapeCache` is a JVM-wide LRU keyed on the kernel's structural shape -
the IR (whose literal slots carry indices, never values), the input count and
the literal count, exactly the inputs the emitted bytes are a function of -
so tasks and sessions computing the same shape reuse one class, C2 code and
all. Each class lives in its own `VarkaClassLoader`, `release()`d when the
cache evicts it; once the last running task drops its reference the JVM
unloads the class, so Metaspace is bounded by the cache capacity rather than
by churn (Spark's codegen cache never releases a loader) or by task lifetime
(the pre-task-18 contract, still available at capacity 0). A registry +
`findClass` mirror Spark's `InMemoryClassLoader`.

### A new shape's first batches

A newly emitted class runs interpreted until HotSpot compiles it, and
interpreted Vector API code is a library call and an allocation per
operation - slower than Spark's own row code. A kernel's methods are called
once per batch, so over a query of ten batches they reach none of HotSpot's
compile thresholds. With `spark.sql.codegen.varka.warmup.enabled` (the
default), a shape's batches therefore take the node's per-row path until its
kernel is compiled: the first task to meet the new class copies its batch's
kernel inputs and queues a warm-up (`VarkaKernelWarmup`, one daemon thread per
JVM), which runs the kernel on that copy in short calls until it no longer
allocates, which it does only as C2's code. The calls alternate between the
kernel's two drivers - one for batches whose inputs have no nulls, one for
batches with them - so the verdict covers whichever the later batches need;
the second is left out only when no kernel input is nullable. From then on
every task of the shape runs the kernel. The per-shape state is
`VarkaKernelWarmth`, kept on the cache entry, and the batches served on the
row path meanwhile are counted in `numWarmupBatches` - on a Varka node above
another, that includes the batches the node below sends from its own row path
while its kernel warms. The warm-up is per cache entry, so a session with its
own artifact class loader warms its own class. C2 can finish a kernel and leave
it allocating, as at 128 bits on x86, which has no mask of two 64-bit lanes.
Once the warm-up finds C2's code in use and the kernel allocating the same for
some two seconds while C2 is idle, it releases the shape, which runs its kernel
from then on. Such a kernel can be slower than the row path: on x86 at 128 bits
some choices, hashes, casts and other expressions over 64-bit values are, and
Varka keeps them. `sql/varka/ci/never-slower.tsv` lists them with their measured
ratios. A shape without a verdict a minute after its warm-up was queued is
released too and runs its kernel as it is.

A warmed kernel is emitted under a class name of its own
(`VarkaFusedProjection_w...`), and C1 is kept off those classes by one
compiler directive (`VarkaKernelCompileDirective`). A kernel's loop methods
are too large for C1's fully profiled tier, and a method that C1 compiled at
the limited-profile tier instead - which HotSpot chooses while C2's queue is
long - would never be recompiled by C2; without C1 every warmed kernel method
goes from the interpreter to C2. The directive reaches warmed classes only,
because it also makes the interpreter start profiling later, which would
delay a kernel fed by its own batches alone: a session with the warm-up off,
or a JVM that cannot warm - no allocation accounting, no C2, or a directive
it did not accept - emits its kernels under the plain name and compiles them
as it did before the warm-up existed.

That is why turning the warm-up off can cost a session a slow start. A new
kernel then serves every batch from the first, and with batches of thousands
of rows HotSpot first compiles its loop from inside a running call, and only
then the method itself. For a heavy kernel the first of the two is long: with
the warm-up off, `atan2` over two columns with nulls took 14 seconds to reach
its compiled code on an EPYC 7763, and until then its queries ran about 20
times slower than Spark's row path (`VARKA-680.md` 9.1). Each new shape pays
this once per JVM.

### Null semantics and predication

The vector loop cannot branch per row, so SQL's null and conditional
semantics are implemented in mask algebra; `m2/PLAN.md` section 2.6
is the normative statement of the rules. In brief:

* Arithmetic is null-intolerant: an output row is valid only where every
  referenced input is valid, tracked as per-lane-group validity words in the
  loop, and written whole by the driver where the word is a pure function of
  the input bitmaps (VARKA-70).
* Comparisons and `AND`/`OR`/`NOT` follow three-valued logic as a
  *known-true / known-false* mask pair (`unknown` is neither), so
  `null AND false = false` comes out right without a branch.
* `IF`/`CASE WHEN` execute *all* arms and pick per lane with
  `VectorMask.blend` - branch-free, so data-dependent conditions cost the
  same as predictable ones (the throughput benchmark prices this).
* `GREATEST`/`LEAST` skip null operands (Spark semantics) rather than
  propagating them.
* `DAYOFWEEK`/`WEEKDAY` lower `Math.floorMod(d, 7)` branch-free: two 15-bit
  digit-sum folds (`2^15 = 1 mod 7`) narrow the value until Granlund-Montgomery
  magic division by 7 is exact in the low 32 bits, with no final fixup - the
  full-range multiply-high the classic trick needs does not exist in the
  Vector API, but pre-folding makes the low half sufficient. The VARKA-11
  six-fold digit sum and the lanewise-DIV lowering are kept as reference
  variants (the parity benchmark's dayofweek section prices all three).

### Telemetry and debuggability

Every emitted class is self-describing (VARKA-13, reconciled with sharing in
VARKA-18): a `SourceFile` attribute named for the shape
(`VarkaFusedProjection_<hash>.java`, 16 hex chars of the shape's SHA-256), so
stack traces, profilers and heap dumps name the kernel with no mapping table,
and a `VarkaDebugInfo` custom attribute carrying the vector IR and the shape
identity. The class is shared across tasks, so the per-execution identity -
operator, stage, the projection list - is not in the bytes: the cache records
it per lookup in a bounded side table, and
`VarkaShapeCache.executionsFor(hash)` joins a shape name seen in a profile
back to the plan nodes that ran it. VARKA-16 extends that to the questions the
attributes alone did not answer:

* **Bytecode maps back to IR nodes.** The class carries a `LineNumberTable`
  whose line `n` is the `n`-th IR node in topological order, and
  `VarkaDebugInfo` records the decoding key (`<line>=<node>` per line). A
  stack frame reading `VarkaFusedProjection_<hash>.java:7` therefore names the node
  that threw, not merely the method - and profilers and crash logs inherit
  the same resolution for free.
* **Fallbacks name their kernel.** Every warning on the ghost-fallback path -
  emission failure and per-batch kernel failure, in both exec nodes - carries
  the kernel's `SourceFile` name, the IR it computes and the operator/stage it
  served, so a log line identifies the plan node without correlating
  timestamps.
* **The class reaches disk.** `spark.sql.codegen.varka.classDumpDirectory`
  writes each emitted class under its `SourceFile` name, so `javap -c -p`
  disassembles a generated loop with no debugger attached. Diagnostics only:
  a failed write is logged and never fails the query.
* **`EXPLAIN` says why an entry did not fuse.** Verbose `EXPLAIN` on a Varka
  projection node lists every projection entry as fused, forwarded (naming the
  child column) or residual with the compiler's decline reason - "unsupported
  expression", "CASE WHEN without an ELSE branch", "non-date column of
  type ..." - in the query's own column names. A column of a type Varka plans
  but does not read yet names the type and the task that builds it ("a decimal
  column: precision above 18 is row ..."), and an expression that reads the
  session time zone over a `TIMESTAMP` the row that fuses it. Since VARKA-38, a `date_add`/
  `date_sub` day offset that is neither a foldable literal nor a supported
  column gets its own reasons: "non-integer day offset column of type ..."
  for a column that is not an integer one (`ByteType` and `ShortType` ones
  fuse since VARKA-329), "day offset is not a foldable literal,
  an integer column or int arithmetic" for anything else (e.g. `i % 7`, since
  the offset admits only `+`, `-`, `*` and a negation). "Checked year-month interval multiply whose operands
  do not rule out overflow" names `ym * k` by an unbounded column (VARKA-68), the one
  checked int-lane `*` that declines, since an int `*` keeps its check through
  the high-word test (VARKA-95) - and "day offset
  arithmetic that lowers to a node the offset
  position does not take" names arithmetic in a `date_add`/`date_sub` offset
  that lowers to something other than an arithmetic node - `weekday(d) + 1`,
  which is VARKA-57's own node. (`intOperand` carries a third, "int arithmetic
  operand of type ...", which a resolved plan cannot reach: Spark requires both
  operands of an `Add` to share a type, so an `IntegerType` one has two int
  operands by construction.) Since VARKA-59, a `next_day` whose weekday is neither a literal
  nor a stored string column reports "next_day with a weekday that is neither
  a literal nor a column"; since VARKA-68, a multiplier that is not an int32
  lane reports "interval multiplier of type ... is not an int32 lane", naming
  the type rather than reporting it as a bad int operand, so `ym * 2.5` cannot
  be read as a `ym * i`; a `trunc` whose format is neither foldable nor a
  stored string column keeps VARKA-35's "trunc with a non-foldable format"
  (VARKA-61). Since VARKA-52, a calendar function over arithmetic
  that can leave the lowering's range reports "day range [lo, hi] leaves the
  calendar lowering's range", with the interval in epoch days, and one over a
  producer
  the range analysis does not know reports "day producer the calendar range
  analysis does not bound"; since VARKA-56, "day interval is not an int column
  cast to days" names the days of an interval the date functions do not read,
  such as a short column cast to days. A Varka filter node (VARKA-21) reports its predicate the same
  way, one line per conjunct. The same account goes to the debug log once per
  task.

VARKA-22 extends the account to the SQL UI and to JDK Flight Recorder:

* **Fallback causes are SQL metrics.** Every Varka node carries, beside the
  row/batch counts and the class-cache hits and misses, cause-keyed
  metrics: batches falling back because the input was not Arrow-backed
  (empty batches are served trivially and carry no cause), batches the
  ghost fallback caught a kernel failure on (a failure in the per-row
  machinery beside the kernel is counted, evented and logged under its own
  `row-path-failure` cause instead), batches a kernel declined because a
  value fell outside the range one of its lowerings is defined over (the
  `range-declined` cause - a designed outcome rather than a defect, which is
  why it is not counted as a kernel failure and is logged at debug, with the
  guard that fired named by its status bit, below), tasks
  that could not emit or define their kernel class, and - on the projection
  nodes - the residual-entry
  count (a static plan property, added once driver-side and posted to the
  SQL listener; the per-entry reasons stay in verbose `EXPLAIN`; a
  filter's residual is a visible row `FilterExec` above it rather than a
  number, and its `numOutputRows` counts selected rows). A fallen-back
  query is diagnosable from the SQL UI alone: the cause class from the
  metrics, the exact reason from `EXPLAIN` or the log.
* **Declines by reason, rows and time by path (VARKA-313).** Each refusal
  reason has its own metric, `numDeclinedBatches[<reason>]` (`day-producer`,
  `month-count`, `make-date`, `int-overflow`, `day-range`, `value-range`,
  `decimal-slot`, `divide-by-zero`, `rounding-band`, `remainder-band`, `input-bound`,
  `derived-input`, `forced`, `batch-args`, and `unrecognised` for a status
  bit no name covers), and each form of a time zone kernel counts the batches
  it served, `numZoneFormBatches[<form>]` (`ONE`, `STEPS_2`, `STEPS_8`, `TABLE`).
  `batch-args` is a batch whose time zone offsets cannot be prepared for the kernel: its
  timestamps span more changes of the zone's offset than any form with steps follows and the
  zone's table cannot serve them, they hold such a change and span more than a long of
  microseconds (about 292,000 years), one is within 18
  hours of the ends of the range of a long, or a computed timestamp's range in the batch cannot
  be worked out, because a value on the way to it would leave a long. A reason reads as a count,
  0 included, where every
  declined batch that named it named it exactly, and as "not reported" where
  a batch named it among others: under the default emit options a loop
  method that holds guards of several reasons reports all of them for a
  batch any one declined (below), so such a batch cannot be counted against
  either, and setting `spark.sql.codegen.varka.emit.exactRefusalStatus` lets
  it be. Where both kinds occurred the cell gives both. `numVarkaRows` and
  `numFallbackRows` count the input rows each path answered (a projection
  that only forwards columns counts with the first), and `varkaKernelTime`
  the time in the kernels of the batches they served, until their output
  batch - on a row-out node the residual entries and the row conversion run
  lazily after it. `fallbackTime`, which includes the per-row machinery's
  one-time compile, is registered only on the columnar-out nodes, whose
  fallback builds its batch before it returns - a row-out node's fallback is
  a lazy row iterator, which a bracket around the call would not time. A
  Varka filter node's verbose `EXPLAIN` renders the whole condition when the
  rule split it, so a conjunct kept in the row `FilterExec` above reads as
  residual with its reason. Both the `EXPLAIN` lines and the metrics belong
  to the node itself, so they survive adaptive re-planning.
* **Boxing is sampled.** A kernel whose Vector API loop boxes - on HotSpot,
  because two vector species of one lane type ran hot in the same JVM -
  still answers correctly, several times slower, so no fallback and no
  differential test can see it. The evaluator samples the bytes the thread
  allocated across the kernel call on a schedule that skips the JIT warm-up
  (batch 512, then every power of two and every 4096th batch), counts a
  sample above a fixed allowance plus one byte per row under
  `numSuspectAllocationSamples`, and warns once per task on the second
  suspect sample in a row, naming the kernel. `VarkaAllocationSampler` holds
  the schedule and the verdict; `SKILLS.md`'s species-pollution section has
  the mechanism and the C2 evidence.
* **JFR events.** Four events under the `Varka` category fire while a JDK
  Flight Recorder recording is active - no JVM flag or build change is
  needed, `jdk.jfr` is a default module. Under the shared prefix
  `org.apache.spark.sql.varka`: `KernelEmission` (timed over emit plus
  class define; shape hash, class name, IR sizes, byte count),
  `ShapeCacheLookup` (shape hash, hit, the per-execution identity - the
  join a profile needs), `Fallback` (cause, kernel identity, the emit
  options that differ from the defaults, exception class, and for a
  declined batch its status word; the cause vocabulary is
  the constants on `VarkaFallbackEvent`), and
  `KernelAllocation` (one per allocation sample, suspect or not: kernel
  identity, batch index, rows, allocated bytes, verdict).
  Record with a programmatic `jdk.jfr.Recording`, `jcmd JFR.start`, or
  `-XX:StartFlightRecording`.
* **A declined batch names its guard.** Each runtime refusal reason has its
  own status bit (`VarkaFusedKernel`: day producer, month count,
  `make_date`, int overflow, re-armed day range, value range,
  `STATUS_DECIMAL_SLOT` for a decimal column's slot that holds no value of
  its type, `STATUS_DIVIDE_BY_ZERO` for a division or remainder by zero and
  for `Long.MIN_VALUE DIV -1` under ANSI, `STATUS_ROUNDING_BAND` for a
  `round`, `bround` or `truncate` of a double in its scale's declined band,
  `STATUS_REMAINDER_BAND` for a floating remainder whose
  quotient reaches `2^53`), above them the evaluator's own
  (input bound, derived input), and the debug line and the `Fallback` event
  carry the word. A loop method whose guards share one
  reason reports exactly it; one that holds guards of several reasons folds
  them into one mask and reports all of their bits, a candidate set, since a
  mask per reason would hold another vector register in the loop. The emit
  option `exactRefusalStatus` gives each reason its own mask, for exact
  attribution when diagnosing; a session sets it with
  `spark.sql.codegen.varka.emit.exactRefusalStatus=true` (internal, off by
  default), and the kernels it emits are cached apart from the default ones. It is off by
  default because it costs a guarded kernel 2.5 to 3.9 percent of its rate on the measured case
  (VARKA-313); set it for the session that diagnoses and pay for the exact reasons there.

VARKA-315 leaves a reproduction file behind a kernel failure, as the JVM leaves
an `hs_err` file behind a crash:

* **What writes one.** A kernel class that fails to verify or define, an
  exception thrown inside a kernel, and a memory-sanitizer violation. Each
  writes from the `catch` that already handles it and then falls back or fails
  exactly as before; a file that cannot be written is a warning.
* **What it holds.** The failure's signature (`VarkaFailureSignature`: its kind
  and its message with the numbers taken out), the context record of the
  warning, the shape key the class is built from - each output's canonical IR,
  the counts, the emit options that differ from the defaults by name - the
  literal values, the batch as the kernel read it (each input's values,
  validity, null count and buffer capacity), and the class bytes. A batch over
  `spark.sql.codegen.varka.reproduction.maxBatchBytes` keeps its shape and not
  its values.
* **Where it goes.** `varka-repro-<shape hash>-<kind>-pid<pid>-<token>.txt`
  (the token is the JVM's own, since containers often run every executor as
  pid 1) under `spark.sql.codegen.varka.reproduction.directory`, by default
  `varka-reproductions` under the failing JVM's `java.io.tmpdir`, owner-only
  since a batch is the query's data. One file per shape and kind per JVM, at
  most 32 per JVM and 256 in the directory from all JVMs, and the warning
  names the file. A projection's kernel and a filter's both write one.
* **Replaying it.** `dev/varka_emit.sh --replay <file>` rebuilds the kernel from
  the file's IR and options (refusing a file whose IR does not hash to its
  shape hash), walks the failing path - verification, definition, or a run over
  the batch under the sanitizer if the file says it was on - and exits 0 when
  the failure reproduces with the same signature. It rebuilds the class rather
  than running the bytes the file carries, so a fixed emitter stops reproducing.

All of it is metadata or diagnostics: the emitted methods are byte-identical
with and without the attributes, which the JVM ignores by specification.
`VarkaDebugInfoReader` turns captured class bytes back into those strings.

### Troubleshooting

Start from the symptom. Every branch begins with the same step, which also tells you whether
Varka is involved at all: set `spark.sql.codegen.varka.enabled=false` and run the query again.
That switches off all of Varka. When Varka is involved, narrow it to one expression family: set
the family's switch, `spark.sql.codegen.varka.family.<name>.enabled=false` (Configuration lists
them and what each covers), and run again. The switch keeps that family's expressions on the
row engine and the rest of Varka on, so it is also what to leave set while a fault is reported.

```
symptom
|-- a wrong answer
|     Varka off gives the right answer?  no  -> not Varka; stop
|                                        yes -> A1 which rows, A2 what it compiled to, A3 hand over
|-- a slow query
|     Varka off is fast?                 no  -> not Varka; stop
|                                        yes -> B1 counters, B2 reasons, B3 EXPLAIN, B4 change
`-- a crash or an error
      INTERNAL_ERROR at planning        -> C1 read the context, report it
      "failed on this batch" warning    -> C2 the file, C3 replay it, C4 read the class
```

**A wrong answer.** The row engine is the oracle.

1. Run the query with Varka off and on and compare the rows; cut the query to the one expression
   and the few rows that differ. On the planted fault (a guard removed, so a far date offset
   wraps) the on run reads `[56782, 49698, 2023, null, 1970, null]` against
   `[56782, -52735, ...]` off, and `numFallbackBatchesDeclined` is 0: nothing declined, the
   kernel answered.
2. `dev/varka_emit.sh "year(date_add(d, off))" --columns d:date,off:int` prints the IR, the shape
   hash and, per emitted method, the `VectorMask` count. A guard is a mask. The default emits 6 to
   10 masks in each loop and epilogue; with `--options guardDayProducers=false` they show 4 or 5,
   those of the guard on the date column.
3. The fuzzers' shrinker works on a case a fuzzer drew, not on a query: no command takes your
   query and shrinks it. A developer writes the expression and the failing rows as a case for
   `VarkaIrFuzzSuite` (`sql/catalyst`), which shrinks every failure it finds. On a planted emitter
   bug it printed `shrunk to lane=int roots=[(isNotNull col:0)] options={misdescribeWordLiveness=true}
   length=1` from a tree of three conjuncts. Hand over the expression, the
   rows and the `spark.sql.codegen.varka.*` settings you ran with. Until it is fixed, set the
   switch of the expression's family to false (Configuration): its entries run on the row engine,
   the verbose `EXPLAIN` names the switch on each, and the rest of Varka stays on.

**A slow query.** A batch Varka cannot run goes to the row engine, so slowness is declined
batches, an entry that did not fuse, or a slow kernel.

1. Read the Varka node's metrics in the SQL UI (or `metrics` on the node). `numVarkaBatches` and
   `numFallbackBatchesDeclined` count batches by path, `numVarkaRows` and `numFallbackRows` rows,
   `varkaKernelTime` the time in the kernels. On the planted query: 1 batch on the kernel, 1
   declined, 3 rows each way.
2. `numDeclinedBatches[<reason>]` says why. A reason reads "not reported" when a loop method holds
   guards of several reasons and reports them together. The planted query is such a one: its loop
   guards the moved day (`day-producer`) and the date column (`value-range`), so both read `not
   reported (1 batches named it among others)` and the rest `0`.
   `spark.sql.codegen.varka.emit.exactRefusalStatus=true` (internal, off by default) gives each
   reason its own count, here `day-producer = 1`, and its kernels are cached apart.
3. `EXPLAIN FORMATTED` shows what did not fuse at planning: `Varka [2]: [a: fused, b: residual
   (unsupported expression: length(CAST(varka_dates.i AS STRING)))]`; a filter has one line per
   conjunct. It does not show a decline at run time: the planted query reads `y: fused`, and
   step 2 is the only record.
4. What to change. A residual entry is an expression Varka does not cover (the coverage table
   lists them): rewrite it or accept the row path for it. A decline names a value the kernel is
   not defined over (`day-range`, `int-overflow`, `value-range`...): the cure is the data or the
   query, not a setting. A slow query with nothing declined is a developer's: a JFR recording
   (the `Varka` events) or the VM flags `SKILLS.md` records (`-XX:+PrintCompilation`,
   `dev/varka_c2_report.py`).

**A crash or an error.**

1. At planning the query fails with `[INTERNAL_ERROR] Varka's compiler failed while planning.`
   and a `Varka context:` block: `kind: planning`, the entries being compiled, the options that
   differ from the defaults, the cause. It is a bug in Varka: report the whole message. With
   Varka off the query runs.
2. At run time a kernel that throws does not fail the query. The batch goes to the row engine and
   the executor logs "The Varka SIMD kernels VarkaFusedProjection_<hash>.java [...] failed on
   this batch; falling back to the per-row path.", the same `Varka context:` block (`kind:
   kernel-failure`, shape hash, options, the batch's rows and nulls, the cause) and "Wrote a
   reproduction of this Varka failure (...) to <file>; replay it with dev/varka_emit.sh --replay
   <file>". The warning comes once per kernel in each task's evaluator: a kernel that fails on
   every batch logs the rest at debug, and the fallback metrics count every batch.
3. On a checkout, `dev/varka_emit.sh --replay <file>` rebuilds the kernel from the file's IR and
   options, runs it over the recorded batch and prints `REPRODUCED: the same signature` with exit
   0 when it fails the same way. It exits 1 when it does not (a fixed emitter, or an edited
   file) and 2 when it could not run (no such file, no report). A file can hold the query's data, so it is owner-only; `...reproduction.maxBatchBytes=0`
   keeps values out of it and `...reproduction.enabled=false` writes none.
4. To read the class, set `spark.sql.codegen.varka.classDumpDirectory=<dir>` before the run and
   `javap -c -p <dir>/VarkaFusedProjection_<hash>.class`. `javap -v` shows the `LineNumberTable`
   (line n is the n-th IR node) and the `VarkaDebugInfo` decoding key.

Who reads each thing, and what they do:

| What you see | Reader | What they do |
| :--- | :--- | :--- |
| `INTERNAL_ERROR`, `kind: planning` | user, then developer | User: set the switch the message names (the `families:` line), or turn Varka off, to unblock the query, and report the message whole. Developer: the context names the entries and options; reproduce with `dev/varka_emit.sh` on the expression |
| "failed on this batch" warning | operator | Count them per shape hash in the executor logs. The answers are right (the row engine served the batch), so it is a cost and a bug report, not an outage. Collect the file the warning names; a kernel failing on every batch is worked around by the switch on the `families:` line |
| the reproduction file | developer | Replay it; the exit status is the verdict. Handle it as data |
| `numDeclinedBatches[...]`, rows per path | user, operator | A declined batch is slow, not wrong: read the reason, change the data or the query, or turn Varka off for the query |
| a residual entry in `EXPLAIN` | user | The expression is not fused: rewrite it or accept the row path for that entry. A reason naming `spark.sql.codegen.varka.family.<name>.enabled=false` is a switch the session set |
| `java.lang.VerifyError` at planning | user, developer | Not yet an `INTERNAL_ERROR` with a context block (open work); the reproduction file is written and replays |
| a memory violation (sanitizer on, `-Dvarka.sanitizeMemory=true`) | developer | A diagnostic JVM property: the violation fails the task by design and writes a file; replay it |

`VarkaRunbookSuite` runs each branch on a planted fault and asserts the reason counts, the `EXPLAIN`
lines and the warning text quoted above, so a step that stops being true fails a build.

### When Varka falls back, and when it fails

Varka answers a batch it cannot run on the row engine, and the answer is still right. Each such
batch has a cause, the tag on the `Fallback` JFR event (`VarkaFallbackEvent`), and each cause has a
metric on the Varka node:

| Cause | When | What it leaves | What to do |
| :--- | :--- | :--- | :--- |
| `non-arrow-batch` | the batch's columns are not Arrow vectors, such as vectorized Parquet's | `numFallbackBatchesNonArrow` | nothing: a property of the source; the Arrow cache serializer is what produces Arrow batches (Limitations) |
| `range-declined` | a value lies outside the range a lowering is exact over | `numFallbackBatchesDeclined`, `numDeclinedBatches[<reason>]` | nothing, or change the data or query (Troubleshooting B2) |
| `emission-failure` | the task could not build or load the kernel class | `numEmissionFailures` (tasks), the warning "Failed to emit the Varka fused kernel ...", once per task, a reproduction file | report it with the warning and the file |
| `kernel-failure` | the kernel threw on the batch | `numFallbackBatchesKernel`, the warning "... failed on this batch", a reproduction file | report it with the warning and the file |
| `row-path-failure` | the per-row machinery beside the kernel threw | `numFallbackBatchesRowPath`, the warning "The per-row machinery beside the Varka kernel ..." | report it with the warning |

The emitter's designed decline of a shape over its method budget logs "The Varka emitter
declined ..." once per JVM and is not a failure. Every warning of the last three causes ends with
the `Varka context:` block: the kind (the cause tag), the kernel's identity (its source file, the
IR of each output, the operator and stage), the shape hash, the emit options that differ from the
defaults by name, the families whose nodes the kernel holds, each with its switch (`families:`),
the batch's rows and nulls per input where a batch was involved, and the original exception. The event's `options` field carries the same options.

**Internal errors.** An invariant Varka checks in the compiler, the IR, the emitters, the
options, the runner or the exec nodes raises Spark's `INTERNAL_ERROR` (SQLSTATE `XX000`) with the
check's own text and "This is a bug in Varka, Spark's vectorized code generator. Please report it
with this message and the full stack trace." Varka adds no error condition of its own. The
exception is a `SparkIllegalArgumentException`, `SparkIllegalStateException` or
`SparkUnsupportedOperationException`, the JDK type the check raised before, so code that catches
`IllegalArgumentException` still does. Outside it: the engine module's own checks and the check
inside an emitted kernel raise plain JDK exceptions, which the fallback catches answer. Where an internal error surfaces:

* **At planning** it fails the query. The compiler's catch puts the `Varka context:` block
  around it (`kind: planning`, the entries being compiled, the options), with the check's
  message on the `cause:` line (Troubleshooting C1). A failure inside one family's lowering also
  names that family on the `families:` line and ends its sentence with the setting that works
  around it: "To plan the query with Varka's calendar family on Spark's row engine, set
  spark.sql.codegen.varka.family.calendar.enabled to false and retry."; an argument check stays an
  `IllegalArgumentException`, any other becomes an `IllegalStateException`. Raised on the driver it arrives as it is;
  raised by an evaluator's compile in a task, it arrives inside Spark's "Job aborted" error.
* **While building or running a kernel** it does not fail the query: it is one of the fallback
  causes above, and the warning's block names it on the `cause:` line. A kernel that fails on
  every batch runs every batch on the row engine; the switch of a family on its `families:` line
  keeps that family's entries off the kernel until the failure is fixed.
* **Under test**, a fallback over a failure no test declared fails the task with
  `INTERNAL_ERROR` and the same block (`VarkaColumnarToRowExec.setFailureFallbackExpectedForTesting`).

The one user setting with a range, `spark.sql.codegen.varka.emit.useAVX`, rejects a value out of
range with `INVALID_CONF_VALUE.REQUIREMENT`, as any Spark setting does. A
`spark.sql.codegen.varka.classDumpDirectory` that cannot be written is a warning naming the
setting, and the query runs.

### Execution integration

`VarkaColumnarRule` (a `ColumnarRule`) rewrites a Varka-eligible projection
(at least one fusable entry) over a columnar source when
`spark.sql.codegen.varka.enabled` is set.
It works in two stages, on either side of Spark's transition insertion, because
which node belongs in the plan depends on what the consumer above wants:

    // preColumnarTransitions: columnar in, columnar out
    ProjectExec(projectList, columnarChild)
      -> VarkaProjectExec(projectList, columnarChild)

    // postColumnarTransitions: a to-row transition that was inserted anyway is fused in
    ColumnarToRowExec(VarkaProjectExec(projectList, child))
      -> VarkaColumnarToRowExec(projectList, child)

A consumer that takes batches - a DSv2 write whose connector declares
`supportsColumnarWrite`, such as `noop` - therefore receives the kernels' own
Arrow batches with no transition at all, while a row consumer gets the single
fused node. The rule is registered on every `SparkSession` but is inert while
the config is off.

Since VARKA-21 the same two-stage rewrite serves filters - the engine's first
plan-shape change. An eligible predicate's compilable conjuncts fuse into a
mask kernel (one fused loop whose single output root is the condition; the
selection bitmap lands in the output-validity slot, a set bit meaning known
true - SQL's null-as-false `WHERE` rule by construction), and the remaining
conjuncts stay in a row `FilterExec` above the Varka node, which then sees
only the surviving rows:

    // preColumnarTransitions
    FilterExec(condition, columnarChild)
      -> [FilterExec(residualConjuncts,)] VarkaFilterExec(fusedConjuncts, columnarChild)

    // postColumnarTransitions
    ColumnarToRowExec(VarkaFilterExec(condition, child))
      -> VarkaFilterColumnarToRowExec(condition, child)

The two filter nodes implement the v1 selected-batch contract (the milestone's
open question 2): `VarkaFilterExec` compacts the selected rows into a fresh
dense batch - an ordinary `ColumnarBatch`, so every consumer's invariants hold
and a Varka projection stacks directly on top - while
`VarkaFilterColumnarToRowExec` consumes the selection bitmap at the row
boundary, emitting only the selected rows during row conversion with no
compaction at all. Compaction copies fixed-width Arrow columns Arrow-to-Arrow
(keeping them kernel-servable), those of one bit and of 1, 2, 4, 8 and 16 bytes
a value by `SelectionVectorOps`, and the struct of a
nanosecond timestamp, its microseconds by `SelectionVectorOps` and its
nanoseconds a row at a time; everything else goes through the standard
row-to-column converter; a selection vector never travels to a non-Varka consumer, because
no Spark operator understands one. A column that the predicate reads and the
projection above does not is left out of the batch: the rule gives
`VarkaFilterExec` the columns that projection reads (`required`), and they are
then the node's whole output. Output nullability follows `FilterExec`'s
tightening rule exactly.

An ungrouped `count(*)` directly over that node plans `VarkaFilterCountExec`
in its place. The node stands for the partial aggregate, or for the one
aggregate Spark's combine-adjacent-aggregation rule merges the two phases into
over a single partition, and counts each batch from the selection bitmap
without converting a selected row.
`spark.sql.codegen.varka.fusedCount.enabled` set false plans Spark's aggregate
over the filter's rows instead.

Both projection nodes run the same kernels through `VarkaKernelEvaluator`, and
differ only in what they do with its output batch and in how they fall back:
`VarkaColumnarToRowExec` converts to rows and, when the kernels cannot serve a
batch, projects the input's rows one by one; `VarkaProjectExec` passes the batch
on and has to materialise its fallback into a writable batch instead.

Per task and Arrow-supported batch:

1. Bind the projection and compile it with `VarkaExpressionCompiler` into
   fused entries (the IR), forwarded entries (bare input columns, passed
   through zero-copy) and residual entries (everything else).
2. Look the fused shape up, lazily, in the JVM-wide class cache
   (`VarkaShapeCache`, VARKA-18): a miss emits and defines the class - named
   by its shape hash - in its own `VarkaGeneratedClassLoader`, and every
   task (or session) computing the same shape reuses the loaded class, C2
   code and all, skipping the fixed per-task JIT warm-up. The literals never
   enter the shape, they travel as runtime arguments - so one class serves
   every batch of every task of the shape.
3. Guard per batch that every referenced column is an `ArrowColumnVector`
   backed by a `DateDayVector`; otherwise the batch takes the per-row path.
   While the shape's class is new and not yet compiled by C2, the batch
   takes the per-row path too, and a background thread gets the kernel
   compiled (see "A new shape's first batches" below).
4. Run the kernel: one vector loop writes every fused output into freshly
   allocated Arrow vectors. Forwarded columns are re-wrapped, not copied.
   Residual entries are evaluated per row and merged - at-row on the
   row-consumer node (the escape hatch VARKA-12 measured both ways), into a
   writable batch on the columnar one.
5. Track `numVarkaBatches`, which only counts batches where the kernels
   succeeded, and the class-cache hit/miss per task. A class's loader is
   released when the bounded cache
   (`spark.sql.codegen.varka.cache.maxEntries`, default 100) evicts it, so
   Metaspace is bounded by cache capacity; running tasks keep their instance
   until they finish. The Janino fallback projection is compiled lazily,
   only if a batch actually needs it (VARKA-15).

Neither node is `CodegenSupport`; whole-stage codegen splits at the boundary
with the columnar producer. They depend on the engine only by kernel
descriptors (strings), so a missing engine jar degrades to the fallback.

## Key design decisions

* **Java 25 baseline and a self-contained engine.** The Vector API and the
  Class-File API require a recent JDK. `sql/varka/engine` is a module of the
  Spark reactor, so a plain `./build/mvn install` builds it, but it keeps its
  own pom rather than inheriting `spark-parent` so its sources and tests can use
  the incubator-vector and native-access flags the Spark build does not set;
  catalyst uses `java.lang.classfile` on the Java 25 baseline.
* **Arrow-only fast path.** Arrow-backed batches (for example the Arrow cache
  serializer) map directly to segments. Vectorized Parquet produces
  `OnHeapColumnVector`/`OffHeapColumnVector`, not Arrow, so those batches fall
  back per batch.
* **Plan-level interception.** The rewrite happens in a `ColumnarRule` rather
  than by editing `ColumnarToRowExec` itself, and it straddles Spark's
  transition insertion: the projection becomes columnar-out before transitions,
  and a transition inserted above it is fused back in afterwards. That way the
  decision of whether rows are needed at all stays Spark's.
* **Ghost fallback and caching.** Any assembly or load failure lazily routes to
  Janino; the winning path is cached under the same key so a failed assembly is
  never retried and the job never crashes.
* **Extreme-offset oracle.** Where a shifted day leaves `INT` (an offset of
  `Int.MaxValue - 1` or `Int.MinValue`), Spark raises `DATETIME_OVERFLOW`; the kernel
  declines the batch, and the differential oracle holds both engines to the same error.
* **One value-range lattice.** The compiler's two range questions - can a
  calendar node's input leave the range the calendar lowering is exact in, and
  can a checked int operation overflow - are queries on one analysis
  (`VarkaRangeAnalysis` over `VarkaValueRange`), asked with the kind the
  parent's slot gives a node and a guard policy that says whether a calendar
  consumer above has armed the runtime guards; every operation on the lattice
  saturates to unknown rather than wrapping, so no caller can prove a check
  away by overflowing.
* **No unused configuration.** Every `spark.sql.codegen.varka.*` entry must be
  consumed. Today `enabled`, `classDumpDirectory`, `cache.maxEntries`,
  `compilationWatch.enabled`, `emit.useAVX`, `warmup.enabled`,
  `cachedRange.enabled` and `fusedCount.enabled` exist, and each is read on the
  execution path that documents it.

## Module and file layout

| Location | Responsibility |
| :--- | :--- |
| `sql/varka/engine` | Standalone Java 25 module (`varka-engine`, Arrow 19.0.0): `VarkaMorsel`, `DateVectorOps`, `VarkaClassLoader` and their tests. |
| `sql/catalyst` | The vector IR, loop emitter, emit options, shape cache and telemetry attribute under `codegen/varka/`, all Java; `VarkaGeneratedClassLoader`, `VarkaExpressionCompiler` and the compiler families it chains, also Java; `DateVarkaSupport`'s day-offset folding; the Varka configs. |
| `sql/core` | `VarkaColumnarRule`, `VarkaColumnarToRowExec`, end-to-end test suites and benchmarks. |
| `sql/varka` | `VISION.md`, `ADDING_AN_EXPRESSION.md` (the contributor path for a new expression), `Varka_MVP.md`, and `plans/` with the milestone plans (`m1/PLAN.md` is the MVP) and per-task plans. |

## Configuration

All Varka configurations are internal. The `family.<name>.enabled` switches, in their own table
after the others, are the compiler's expression families (`VarkaFamily`): the families of the
chain `VarkaNodeCompiler` dispatches every node through, and the predicate family, which lowers
the comparisons and connectives of a filter and of a conditional's condition. A family that is
off declines every node it claims, with the reason
`Varka's <family> family is switched off (<switch>=false)` in the verbose `EXPLAIN`, and the entry
holding that node runs on the row engine while the rest of the projection or filter still fuses.
Each node is under exactly one switch, wherever it sits: a comparison inside a `CASE WHEN`
branch's condition is the predicate family's, so with that switch off the `CASE WHEN` declines
too, and the `CASE WHEN` itself is the condition family's. A column or literal is never declined
by a switch, but for a nanosecond timestamp's, which the nanoseconds family reads out of two
vectors: its switch covers every kernel over one, whatever other switch holds the operation. So a
`bigint` comparison, or a `TIME(3)` column relabelled to `TIME(6)` for one,
still fuses with the time family off. A node of one family that another's lowering builds
directly, such as the negated interval in `d - ym`, asks its own family's switch; helper code two
families share, such as the overflow decision or the pick fold `greatest` borrows, runs under the
switch of the node it serves. The date leaves (a date column, a date literal, the identity date
cast) have no switch. The coverage table's *Switches* column names each row's.

| Config | Default | Description |
| :--- | :--- | :--- |
| `spark.sql.codegen.varka.enabled` | `false` | When true, an eligible projection (at least one fusable entry) over Arrow `DateDayVector` columns runs the fused SIMD kernel instead of per-row codegen - as `VarkaProjectExec` where the consumer takes batches, and as `VarkaColumnarToRowExec` where it wants rows; ineligible entries run the row path per row and merge, and non-Arrow batches fall back entirely. |
| `spark.sql.codegen.varka.classDumpDirectory` | (none) | Diagnostics (VARKA-16). When set, every emitted kernel class is written to this directory under its `SourceFile` name, for `javap`. A failed write is logged and never fails the query; every task of a shape holds identical bytes and overwrites one file. |
| `spark.sql.codegen.varka.reproduction.enabled` | `true` | VARKA-315. A kernel class that fails to verify or define, an exception inside a kernel, or a memory-sanitizer violation writes one reproduction file, which `dev/varka_emit.sh --replay` runs again outside Spark (Telemetry and debuggability). The failure is handled as without it. |
| `spark.sql.codegen.varka.reproduction.directory` | (none) | Where reproduction files go on the failing JVM; unset, `varka-reproductions` under its `java.io.tmpdir`. Created owner-only, since a file can hold a batch of the query's data. |
| `spark.sql.codegen.varka.reproduction.maxBatchBytes` | `16m` | The most bytes of a failing batch's values a reproduction file holds; a larger batch keeps its row count, null counts and buffer sizes, and a replay runs a synthetic batch of that shape. `0` never writes values. |
| `spark.sql.codegen.varka.emit.useAVX` | `-2` | The `-XX:UseAVX` level the emitter lowers for where a lowering depends on it (VARKA-121): `3` or above takes a 64-bit division through double lanes, `2` the magic-number form, because the converts do not become instructions without AVX512DQ. A `BIGINT` division by a column fuses at `3` or above alone. `-2` resolves it from the driver's JVM (VARKA-538): level `2` where HotSpot's feature list lacks AVX512DQ and the preferred `LongVector` species, which `-XX:MaxVectorSize` caps, is at least 256 bits wide (on the EPYC 7763 the magic form was ten to twenty times faster at 256 bits and about half as fast at 128), `3` on an x86 host whose list holds AVX512DQ and on an aarch64 host, whose matcher lowers both 64-bit conversions to instructions (VARKA-584), the emitter's default otherwise or where the list cannot be read (it needs `--add-exports=java.base/jdk.internal.vm.vector=ALL-UNNAMED`, which Spark's module options carry); the driver's host decides for the whole plan, and on a mixed cluster both forms are correct. `-1` leaves the emitter's own default, which is deliberately not the host's level so the shape hashes and the committed bytes describe no one machine; the Varka test sessions pin it. An explicit level wins over the host, and the level is part of the shape hash, so a session at a level emits and caches its own classes. |
| `spark.sql.codegen.varka.cache.maxEntries` | `100` | Static (VARKA-18). Capacity of the JVM-wide cache of loaded fused-kernel classes, keyed on the kernel's structural shape; the least recently used class is released on eviction, bounding Metaspace by this size. `0` restores the per-task emit-and-unload lifecycle. |
| `spark.sql.codegen.varka.warmup.enabled` | `true` | VARKA-212. When true, a newly emitted kernel serves no batch until C2 has compiled it: the shape's batches take the per-row path while a background thread runs the kernel on a copy of the first batch, and every task of the shape switches to the kernel once it runs without allocating. When false, a new kernel serves batches from the first and runs interpreted until enough batches have gone through it. For a heavy kernel that can take many seconds, slower than Spark's row path: see "A new shape's first batches". |
| `spark.sql.codegen.varka.cachedRange.enabled` | `true` | When true, a columnar scan of the Arrow cache attaches to each `TIMESTAMP`, `TIMESTAMP_NTZ` and `DATE` column vector the least and greatest value of the cached batch, from the batch's statistics, and a kernel that needs a batch's range takes it from there in place of a pass over the column. No expression's answer depends on it. |
| `spark.sql.codegen.varka.fusedCount.enabled` | `true` | When true, the default, an ungrouped count(*) directly over a filter Varka fuses whole takes each batch's count from the filter kernel's selection bitmap, in a VarkaFilterCount node in place of the partial aggregate, or of the one aggregate Spark merges the two phases into over a single partition, and no selected row is converted for an aggregate to count. A count of a nullable column, a DISTINCT, a grouping, a second aggregate, a filter with a residual conjunct and a count over a bare scan plan as they do with it false. Set it false to plan such a count as Spark's aggregate over the filter's rows. |
| `spark.sql.codegen.varka.math.ulpContract.enabled` | (none) | Opt-in. Unset or false, every math function Varka fuses returns Spark's answer bit for bit. When true, a math function may compute with the JDK's vector math library where its bound is contracted for the host's library: faster, and within that many representable doubles of Spark's answer rather than equal to it, so a value grouped, joined on, sorted or written as a partition key above the kernel may fall on the other side of a threshold. No function has a contracted bound yet and none computes under it, so it changes no plan today (What fuses, by type). True is part of the shape hash, so such a session emits and caches classes of its own. |

The family switches (VARKA-318), generated from `VarkaFamily` by `VarkaCoverageSuite` with the
coverage table, and regenerated by the same command:

<!-- BEGIN generated family switches -->

| Config | Default | Covers |
| :--- | :--- | :--- |
| `spark.sql.codegen.varka.family.calendar.enabled` | `true` | The calendar family: day arithmetic (date_add, date_sub, datediff, unix_date, date_from_unix_date), the calendar fields (year to weekofyear), make_date, last_day, next_day, trunc, add_months and a date plus a year-month interval, and the same fields and month shifts of a TIMESTAMP_NTZ through its date, its sum with a year-month interval and timestampadd of months, quarters or years, and time_bucket of a TIMESTAMP_NTZ by months. |
| `spark.sql.codegen.varka.family.interval.enabled` | `true` | The interval family: year-month and day-time interval arithmetic, negation and abs, make_ym_interval, make_dt_interval, the year and month extractions, extract(DAY) of a day-time interval, the multiply by an int and the casts between year-month intervals and ints. |
| `spark.sql.codegen.varka.family.time.enabled` | `true` | The time family: the TIME functions (hour, minute, second, time_trunc, time_diff, the conversions to and from micros and millis, a time plus a day-time interval), the casts to TIME and to a day-time interval, the casts of a TIME to an integral type, hour, minute, second and extract(SECOND) of a TIMESTAMP_NTZ, make_timestamp_ntz of a date and a time or of six fields and the cast of a TIME to TIMESTAMP_NTZ, TIMESTAMP_NTZ minus TIMESTAMP_NTZ, a TIMESTAMP_NTZ plus or minus a day-time interval, timestampadd of a TIMESTAMP_NTZ by a unit from a microsecond to a week, time_bucket of a TIMESTAMP_NTZ by a day-time width, timestamp_seconds, timestamp_millis, timestamp_micros, unix_seconds, unix_millis and unix_micros, and the casts between a TIMESTAMP and an integral type. |
| `spark.sql.codegen.varka.family.predicate.enabled` | `true` | The predicate family: the comparisons, IN over dates and year-month intervals, IS NULL and IS NOT NULL, AND, OR and NOT, wherever they sit: a filter's predicates, so that no filter fuses, and the conditions of IF and CASE WHEN. |
| `spark.sql.codegen.varka.family.condition.enabled` | `true` | The condition family: the conditionals IF, CASE WHEN and coalesce (the comparisons in their conditions are the predicate family's). |
| `spark.sql.codegen.varka.family.intArithmetic.enabled` | `true` | The int arithmetic family: +, -, * and unary minus over int, bigint, tinyint and smallint operands and abs over bigint and the narrow two, checked under ANSI, %, try_mod, pmod and div over int, bigint, tinyint and smallint operands, a zero divisor null or raised by the row engine, greatest and least, the casts between int and bigint, and a tinyint or smallint widened to int. |
| `spark.sql.codegen.varka.family.floatingArithmetic.enabled` | `true` | The floating arithmetic family: +, -, *, unary minus and abs over double and float operands, and /, try_divide, sqrt, signum, degrees and radians over double ones, signum over year-month and day-time intervals too, a zero divisor null under LEGACY and TRY and raised by the row engine under ANSI, and the canonicalisation of a double or float key (NormalizeNaNAndZero: -0.0 to 0.0, every NaN to the canonical NaN). |
| `spark.sql.codegen.varka.family.floatingCast.enabled` | `true` | The floating casts family: the casts to float from tinyint, smallint, int, bigint and boolean, to double from tinyint, smallint, int, bigint and boolean, and between float and double, and from float and double to tinyint, smallint, int and bigint (ANSI declines a batch holding a value past the type, TRY nulls it, LEGACY wraps or saturates); a cast between bigint and float or double at the default emit level is left to the row engine: a session naming a level fuses the bigint ones (level 3 in one instruction, below it by exact AVX2 forms), as does one asking for the host's on a CPU whose features are read: aarch64, or x86 with AVX512DQ or a long species of 256 bits or more; and the casts between a TIMESTAMP and float or double, which hold such a cast. |
| `spark.sql.codegen.varka.family.integralCast.enabled` | `true` | The integral cast family: the casts among tinyint, smallint, int, bigint and boolean that the int arithmetic family does not hold: the narrowings to tinyint and smallint (wrapping, or checked under ANSI), a tinyint or smallint widened to smallint or bigint, a number cast to boolean and a boolean cast to a number, and the casts between a TIMESTAMP and boolean. |
| `spark.sql.codegen.varka.family.decimalCast.enabled` | `true` | The decimal cast family: the casts of a decimal of precision 18 or less to tinyint, smallint, int, bigint, boolean, double (to precision 15, or at scale 0) and float (to precision 7, or at scale 0), and into such a decimal from another, from an integral type and from boolean, rounding half up where the scale drops (checked under ANSI, null on overflow under LEGACY and TRY), between a decimal and an interval, checked under LEGACY as under ANSI, and between a decimal and a TIMESTAMP; the widening rescale between two decimals that type coercion puts under a comparison is not the family's, its cast of an integral operand into a decimal is, and so are the cut, the floor and the ceiling it puts over an operand where the common type drops fraction digits. |
| `spark.sql.codegen.varka.family.rounding.enabled` | `true` | The rounding family: rint over a double; floor, ceil and ceiling over double, bigint and int operands; factorial over an int; and round, bround and truncate over tinyint, smallint and int at a constant scale, and over bigint at every constant scale. |
| `spark.sql.codegen.varka.family.math.enabled` | `true` | The math family: the math functions over double operands (sin, cos, tan, asin, acos, atan, atan2, sec, csc, cot, sinh, cosh, tanh, asinh, acosh, atanh, exp, expm1, ln, log, log10, log1p, log2, pow, hypot and cbrt), each bit for bit Spark's unless spark.sql.codegen.varka.math.ulpContract.enabled is true; hypot fuses only as its fdlibm port, behind its emit flag, on by default, and otherwise declines naming why. |
| `spark.sql.codegen.varka.family.zone.enabled` | `true` | The zone family: hour, minute and second of a TIMESTAMP and the cast of a TIMESTAMP to DATE, which the calendar fields of a TIMESTAMP read, and to TIMESTAMP_NTZ and TIME, each in the session time zone, and the cast of a TIMESTAMP_NTZ or of a DATE to TIMESTAMP, and a TIMESTAMP plus or minus an interval, and the difference of two TIMESTAMPs, and timestampadd of a TIMESTAMP and timestampdiff of two, under every zone, and months_between of two, under every zone where vectors have 256 bits or more and else with no rounding under UTC; and from_utc_timestamp and to_utc_timestamp of a TIMESTAMP, each in the literal zone it is given, and convert_timezone of either timestamp between two literal zones, and date_trunc of a TIMESTAMP to a literal unit, and make_timestamp and its forms of a date and a time or of six fields, and the cast of a TIME to TIMESTAMP, and extract(SECOND) of a TIMESTAMP, and time_bucket of a TIMESTAMP by a day-time width under a day or of whole days, or by a year-month width. |
| `spark.sql.codegen.varka.family.nanos.enabled` | `true` | The nanoseconds family: every kernel that reads a TIMESTAMP_NTZ or TIMESTAMP_LTZ column of precision 7 to 9: its IS NULL and IS NOT NULL, its comparisons, IN and BETWEEN, its extract(SECOND), its casts to the microsecond timestamps, to TIME and to DATE, one of which the clock and calendar fields read, unix_seconds, unix_millis, unix_micros and unix_nanos of it, hash and xxhash64 of it, and what makes one: the casts from a timestamp, a DATE and a TIME, timestamp_nanos of an integral count, its sum with an interval, timestampadd, date_trunc, time_bucket from an origin on a microsecond, from_utc_timestamp, to_utc_timestamp and convert_timezone, coalesce, ifnull and nvl of such columns, and if, CASE, nullif, nvl2, greatest and least of such values; the predicate family holds the null tests and the comparisons too, the condition family the choices, the int arithmetic family greatest and least, the hash family the hashes, the zone family what reads a time zone, and the family of the microsecond type's own form what is computed from the first word. |
| `spark.sql.codegen.varka.family.hash.enabled` | `true` | The hash family: hash and xxhash64 over boolean, tinyint, smallint, int, bigint, float, double, date, timestamp and timestamp_ntz of any precision, time, the interval types and a decimal of precision 18 or less, Spark's seed folded through the children and a null child skipped; a float or double child is canonicalised by the floating arithmetic family, a boolean child cast to int by the integral cast family and a timestamp of precision 7 to 9 read by the nanoseconds family, whose switches it asks too. |

<!-- END generated family switches -->

The rule is registered on every `SparkSession` but does nothing while the
config is off, so enabling the config is all that is needed:

```scala
val spark = SparkSession.builder()
  .appName("app")
  .config("spark.sql.codegen.varka.enabled", "true")
  // Arrow cache is the recommended production source of DateDayVector batches.
  .config("spark.sql.cache.serializer",
    "org.apache.spark.sql.execution.columnar.ArrowCachedBatchSerializer")
  .getOrCreate()
```

The Arrow fast path reads cached batches through the in-memory columnar
vectorized reader (`spark.sql.inMemoryColumnarStorage.enableVectorizedReader`,
`true` by default), so caching with the Arrow serializer produces
`ArrowColumnVector` `DateDayVector` batches. Without an Arrow-backed source
Varka uses the row engine for every batch and results stay correct; where a
setting would give it batches - the vectorized reader off, another cache
serializer, or a query reading more than `spark.sql.codegen.maxFields` columns -
it logs the reason at INFO. With Varka on, an Arrow cache counts that limit over
the columns a query reads rather than the whole table.

The VISION draft also describes `spark.sql.codegen.varka.patch.threshold` and
`spark.sql.codegen.varka.fallback.ghost.enabled`. They are design intentions,
not configuration entries in this MVP: per the project rule ("no unused
config"), they will be added to `SQLConf` only when the code paths they gate
exist.

## Testing and benchmarks

* **Engine differential tests** cross-check every kernel against Arrow's own
  vector accessors, including null patterns, empty batches and offsets near
  `Integer.MAX_VALUE`.
* **Catalyst tests** check bytecode shape by disassembly, the loader
  define/release lifecycle, and ghost-fallback injection.
  They are ScalaTest suites or, for a suite whose helpers are Java,
  JUnit 5 classes under `@VarkaSuite`; both run under the same option
  matrix, skip list and per-test watchdog, and a JUnit test is printed and
  matched by its `@DisplayName` sentence as a ScalaTest test is by its name.
* **Random kernels, in the code users run** (`VarkaIrFuzzSuite`,
  `VarkaTierWitnessSuite`): the IR fuzzer compares random trees with a reference
  evaluator row by row, each kernel once in the interpreter and the first 20
  draws a lane again over eight batch histories - warmed until C2 has compiled
  every loop, warmed on calls that never leave a remainder or a null column and
  then given one (a trap back to the interpreter), recompiled after that trap,
  and run cold with C1 on through on-stack replacements at both tiers. A JFR
  stream and the code cache's method list say which JIT tier served each
  compared call (VARKA-274).
* **sql/core harness tests** (`VarkaCoverageHarnessSuite`,
  `VarkaDifferentialHarnessSuite`, `VarkaTimeHarnessSuite`, `VarkaHarnessParitySuite`)
  hold the kernels' answers to Spark's own evaluation of the optimized expression with
  no session, through the production evaluators over the Arrow cache's batches.
* **sql/core tests** (`VarkaColumnarToRowExecSuite`, `VarkaProjectExecSuite`,
  `VarkaFilterExecSuite`, `VarkaColumnarWriteSuite`, `VarkaEndToEndSuite`,
  `VarkaDifferentialSuite`, `VarkaCoverageDifferentialSuite`,
  `VarkaAutoRegistrationSuite`) prove plan fusion,
  `checkAnswer` equality over a query matrix - re-run warm so a cache hit is
  differentially checked too - `numVarkaBatches > 0` on fused plans,
  Metaspace bounds, and config-driven activation.
* **Four stronger forms over every coverage row.** The kernel checks
  poison every null lane, put a fixed batch with a poisoned lane in the loop
  and the epilogue in front of each row's masked body, and run every
  compared batch with the output validity pre-filled with zeros, as
  production's Arrow buffers are, and with ones, so a kernel that fails to
  set a bit fails as surely as one that fails to clear it.
  `VarkaCoverageDifferentialSuite` checks each predicate row's three
  partitions: `WHERE p`, `WHERE NOT (p)` and `WHERE (p) IS NULL` on Varka are
  each Spark's, compared as rows, share no row and leave none out, under
  the default optimizer and with `BooleanSimplification`,
  `NullDownPropagation` and `InferFiltersFromConstraints` excluded so
  `NOT (p)` and `(p) IS NULL` reach Varka as written; the two null tests also
  run as the condition of a CASE over every predicate row. And under ANSI, on a fixture of the
  types' extremes, each row runs alone and where Spark skips it - the
  untaken arm of a CASE, a later COALESCE argument, the right side of a false
  AND or a true OR: both engines raise the same error, compared by condition,
  SQLSTATE and message parameters, or both answer the same rows. A skipped
  position must be served by a kernel or be on the suite's declined list
  with its reason. And each row that names a domain runs over a fixture that
  straddles every guard's bound, cut as TLP cuts a table into the rows inside
  the domain, outside it and where it is unknown, as a projection and as a
  filter: inside and under `IS NULL` the kernels serve every batch and nothing
  declines; outside, every batch declines with exactly the status
  `VarkaGuardSpec`'s verdict calls for, read off the JFR fallback event, and
  the answer is Spark's, rows or the same error (VARKA-279).
* **Spark's own date tests** (`VarkaGoldenCorpusSuite`) run the `select`
  statements of the golden-file inputs (`date.sql`, `interval.sql`,
  `extract.sql`, the timestamp and datetime files) on both engines, each
  literal of a type Varka reads turned into a column of an Arrow-cached
  fixture, as a projection and as a filter. `sql/varka/golden_corpus.json`
  records every statement's rewrite, plan verdict and outcome, and the counts
  of what fuses per file.
* **Spark's whole golden-file suite** (`VarkaSQLQueryTestSuite`,
  `dev/varka_golden_suite.sh`) runs every `SQLQueryTestSuite` file with
  Varka on, Spark's committed `.sql.out` files the oracle. A test-only
  extension puts an Arrow-cached copy under every relation with a column
  Varka reads, except under a command or a hidden metadata column, so the
  queries reach the kernels, and lifts a `SELECT` with no `FROM` into a
  relation of seventeen equal rows where the compiler fuses its literals as
  columns; a second arm runs the same source with Varka off,
  so a failure in both is the harness's and one only with Varka on is
  Varka's. `sql/varka/spark_suites/excluded.tsv` says what the cache itself
  changes: the files whose `EXPLAIN` output prints plans, which then compare
  every other statement, and the tests that may fail and why; an entry that
  no longer applies fails as stale. `served.json` records per test how many
  query executions Varka served a batch in, and a test that served one when
  it was written must still serve one. It needs a JVM of its own, since it
  fixes the process-wide cache serializer, never writes golden files, and
  runs in `dev/varka_nightly.sh`.
* **Spark's cast suites** (`VarkaCastWithAnsiOffSuite`,
  `VarkaCastWithAnsiOnSuite`, `VarkaTryCastSuite`) are Spark's
  `CastWithAnsiOffSuite`, `CastWithAnsiOnSuite` and `TryCastSuite` with each
  check run a second time through the Varka evaluator once Spark's own has
  passed: every literal of a type a kernel reads becomes a column of equal rows,
  one more than the host's byte lanes, written into Arrow batches, a fused check's answers are held to
  Spark's over the rows read back from Arrow, and a declined batch's error
  must reach the caller as Spark raised it. Each bare cast's compile verdict
  per form and mode is recorded in `sql/varka/plans/m9/casts_suites.tsv`,
  which `dev/varka_census.py --check` holds to the cast matrix;
  `sql/varka/spark_suites/expression_excluded.tsv` and
  `expression_declines.tsv` list the tests and the batch declines that are
  not the kernel's fault. The random properties run through Varka nightly.
* **Metaspace proof** (`VarkaGeneratedClassLoaderSuite`,
  `VarkaShapeCacheSuite`) verifies with weak references that a released
  loader is collected, that a batch of 1000 loaders is fully collected, and -
  since VARKA-18 - that a 10k-distinct-shape stress stays at cache capacity
  with every evicted loader collected.

Benchmark highlights from the committed runs - the throughput file from
VARKA-19's run, which extended the row-consumer matrix with heavy-op twins;
cold start and class generation from VARKA-18 (AMD Ryzen AI 9 HX PRO 370,
JDK 25, Linux, machine otherwise idle; every number below is the best of at
least five two-second-windowed iterations and lives in the committed results
files, which are the source of truth as the code moves):

* **The fixed cost of a query, and how the gain grows with the table**
  (`VarkaQueryCostBenchmark-jdk25-runner-epyc7763-results.txt`, an EPYC 7763
  runner): a query over 1,000 rows takes 9.4 ms with Janino and 8.9 ms with
  Varka, nearly all of it parsing, planning and starting the job. At 2M rows
  that cost is most of Varka's time, so `date_add` reads 7.9x, `year` 6.8x and
  `year * 100 + month` 7.0x; at 20M rows they read 25.7x, 17.0x and 17.2x. At
  128 bits, on an EPYC 9V45
  (`VarkaQueryCostBenchmark-jdk25-runner-epyc9v45-128bit-results.txt`), the
  three read 7.9x, 6.2x and 6.6x at 2M rows, and 19.4x, 11.9x and 11.2x at 20M.
* **End-to-end columnar throughput** over 2M Arrow-cached rows
  (`VarkaThroughputBenchmark`, on the laptop; at this size a query's fixed cost,
  which was not measured there, is a large part of the fast Varka numbers):
  3.6-6.0x Janino for single ops and small trees (`date_add` 3.6x, `datediff` 4.8x, the nested
  `datediff(date_add(d, 1), d2)` 5.6x, the two-output shared subchain 6.0x),
  2.5x for a mixed projection where only one entry fuses. Before the class
  cache these read 1.7-2.3x: the per-task JIT warm-up was most of the gap
  between the buffer-level kernels and the end-to-end numbers.
* **`CASE WHEN` by mask blend**: 7.0x on data where the condition flips
  pseudo-randomly, 5.8x where it is perfectly predictable. The varka side
  costs the same on both within a millisecond (branch-free execution is
  data-oblivious, 8-9 ms best in the committed cases); the gap is Janino's
  branch misprediction on the unpredictable data.
* **Chain depth** (alternating `date_add`/`date_sub`, columnar consumer):
  6.4-6.9x, *flat* from depth 1 to depth 8. VARKA-14 committed this curve as
  2.2x eroding to 1.3x and diagnosed the erosion as the fixed per-task JIT
  warm-up that grew with the loop method's op count (`VARKA-14.md` 7.5);
  VARKA-18's cross-task class cache removed exactly that term - every task
  now runs the C2-compiled loop from its first row - and the end-to-end
  curve became what the buffer-level numbers always predicted (depth 8
  within 10% of depth 1).
* **The row-consumer cost, stated plainly**: assemble-then-read costs a
  flat ~25 ns/row on an all-fused single-output projection, whatever the
  fused work - VARKA-19's extended matrix pinned the floor (the ~16 ns/row
  previously quoted was contaminated by the pre-cache JIT warm-up). Fusion
  through rows wins exactly where Janino's own per-row cost exceeds that
  floor: `dayofweek` 1.2x and unpredictable `CASE WHEN` 1.1x, against the
  cheap chains at 0.8x (Janino ~20 ns/row) and residual-heavy at 0.6x.
  There is no break-even depth, and no plan-time cost gate separates the
  winners from the losers - an 8-op chain loses while the ~6-op `CASE WHEN`
  wins, because the differencer is Janino's cost, not Varka's - so the rule
  keeps fusing row consumers: VARKA-19's recorded decision.
* **`dayofweek`**: 8.8x - the largest committed
  win, and the shape that pays even through a row consumer (1.2x there). This case shipped as the honest loss of the original VARKA-14 run
  (0.9x, the magic-multiply lowering of 7.7 took it to 1.2x): its ~12-op
  loop method paid the heaviest per-task warm-up (~50 ms), so removing the
  ladder moved it furthest.
* **Filters** (`VarkaFilterBenchmark`, VARKA-21 and VARKA-24, `d < DATE` over 2M
  rows at a 0-100% selectivity ladder): the compacting `VarkaFilterExec` wins
  2.5x at 0% selected, rising to 5.4x at 100%. The rise is VARKA-24's
  `compress(mask)` compaction and it is the interesting part: the typed
  scalar copy it replaced was one Arrow call per *selected row*, so its cost
  grew across the ladder (5.4 ns/row at 15% selected to 8.6 at 100%), while
  `IntVector.compress` is one instruction per lane group whatever the group
  holds and stays flat at 3.8-4.2 ns/row. Compaction has stopped being a
  function of selectivity, which is why there is still no compaction
  threshold - there is now less reason for one than when VARKA-21 declined it.
  The mask-skip row node wins 2.3x at low selectivity, decaying to 1.1x at
  all-selected as the task-19 read-back floor takes over. The stacked
  filter-then-fused-projection shape holds 3.5x-4.7x, and the
  previously-parity `WHERE d IN (5 literals)` anchor runs 2.0x. The honest
  loss is unchanged: `COUNT(*)` over an 85%-selective filter is 0.8x (1.8x at
  15%) - nearly every row crosses the row boundary into the aggregate.
* **Cold start** (`VarkaColdStartBenchmark`, a fresh plan shape of 16 entries
  over 100K rows, on the milestone 7 build): the first run takes the row path
  while the warm-up compiles the kernel, 137 ms against stock's 119 ms; once
  the kernel is in, 1.6x - 31 ms vs 49 ms best, 40 ms vs 54 ms average - and
  the warm-up's verdict comes in about two seconds. A fresh shape misses the
  class cache, and the benchmark enforces that by invalidating the cache
  before each timed iteration - its column-and-literal freshness is invisible
  to the structural shape key. The Varka side pays emission plus the class
  define here; only repeated shapes get the cache's win.
* **Class generation in isolation** (`VarkaCodegenBenchmark`): emitting,
  defining, loading and instantiating a fused two-output kernel takes
  ~99 us against ~6.5 ms for one Janino projection compile - 66x. (The
  milestone-1 single-op dispatcher case that used to sit beside it, at
  ~420x, went with the dispatchers in VARKA-17.)

## Deployment and requirements

* JDK 25 with the incubator Vector API module:
  `--add-modules jdk.incubator.vector`
  `--enable-native-access=ALL-UNNAMED`
* The engine jar in the repo is a test-scoped dependency; at runtime supply it
  with `--jars` (its absence only falls back to per-row execution).
* Arrow `DateDayVector` and `IntVector` buffers come from Arrow-backed
  producers; the Arrow cache serializer is the recommended source.

## Limitations

The real current edges, stated with their numbers where they have one:

* **Fourteen types, and not the rest.** Varka reads `BOOLEAN`, `TINYINT`,
  `SMALLINT`, `INT`, `BIGINT`, `FLOAT`, `DOUBLE`, `DECIMAL` to precision 38,
  `DATE`, `TIMESTAMP`, `TIMESTAMP_NTZ`, `TIME` and both interval types, and *What fuses, by
  type* says how much of each fuses. `STRING` and its casts and decimal division
  are out of scope by the owner's
  decision of 14 October 2026, and `CalendarInterval` and nested types have no
  representation. A day offset is a foldable integer literal, an `INT`,
  `SMALLINT` or `TINYINT` column, or int arithmetic over those.
* **A SIMD lane cannot throw row-accurately**, which shapes how ANSI overflow
  works rather than excluding it. VARKA-63 fuses integer arithmetic over a
  `datediff` result and over the calendar fields; where the operands' ranges do
  not rule overflow out, the kernel marks the overflowing lanes and declines the
  batch, and the row engine recomputes it and raises. So the error is Spark's
  own, from the engine that can attribute it to a row - at the cost of one
  fallback for the batch that contains it.
* **The row-consumer read-back can cost more than fusion saves**: cheap
  chains commit at 0.8x and residual-heavy at 0.6x, while heavy shapes win
  through rows (`dayofweek` 1.2x, `CASE WHEN` 1.1x) - the ~25 ns/row
  assemble-then-read floor decides which (`VarkaThroughputBenchmark`).
  VARKA-19 measured both sides and recorded the acceptance: no decline rule,
  because no plan-time number separates the shapes and VARKA-21's filters
  keep more output columnar.
* **Vectorized Parquet falls back**: `OnHeap`/`OffHeapColumnVector` batches
  are not Arrow. The Arrow cache serializer is the production source of
  eligible batches.
* **No whole-stage codegen integration.** The Varka nodes are not
  `CodegenSupport`; whole-stage codegen splits at the boundary.
* **Emitter caps**: chain depth 16 (64 for a chain on the `INT` lane alone, and
  on the `BIGINT` lane alone with 256-bit or wider vectors; at 128 bits a
  `BIGINT` chain stays at 16; the width is the driver's, for every executor of
  the plan, and in a filter the depth is each conjunct's own, whatever the
  order of the conjuncts), 64 distinct ops, 64 input columns per
  kernel, and 16 literals per fused `IN` list (8 where a value is two words, a
  `DECIMAL` of more than 18 digits or a nanosecond timestamp). Since VARKA-20 the compiler
  mirrors the depth and op budgets and demotes an overflowing entry to
  residual with a recorded reason, instead of the whole kernel silently
  falling back per batch at emission. A capped `IN` still lands in one
  loop method (the emitter never splits inside an output): 33 vector ops
  in the benchmarked cap shape - 16 EQ + 15 OR + the blend + the branch
  arithmetic, about twice the per-method `GROUP_BUDGET` - so a fresh IN
  shape's first execution pays a one-time C2 compile of roughly 1 ms per
  vector op; the class cache amortizes it across every later task of that
  shape, and the exception is registered with the `GROUP_BUDGET` rule in
  `sql/varka/.agents/kernels.md`.

## Building, testing and running benchmarks

```bash
./build/mvn -f sql/varka/engine/pom.xml install
build/sbt "sql/testOnly org.apache.spark.sql.execution.VarkaDifferentialHarnessSuite"
# Engine JMH kernels (in-process, gated):
./build/mvn -f sql/varka/engine/pom.xml test -Dvarka.jmh=true
# Spark benchmarks (SPARK_GENERATE_BENCHMARK_FILES=1 to regenerate the committed files):
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaThroughputBenchmark"
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaColdStartBenchmark"
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaCodegenBenchmark"
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaInExpressionBenchmark"
build/sbt "sql/test:runMain org.apache.spark.sql.execution.benchmark.VarkaFilterBenchmark"
build/sbt "catalyst/test:runMain org.apache.spark.sql.VarkaEmitterParityBenchmark"
build/sbt "catalyst/test:runMain org.apache.spark.sql.VarkaArithmeticBenchmark"
```
## Development and benchmarking tools

Two dozen scripts under `dev/` support this engine. They exist because Varka's
correctness and its performance claims are both checked mechanically rather
than by review, and most of them encode a lesson learned the expensive way.
Every one answers `--help` with its own usage; what follows is what each is
*for*, so you can tell which one you want.

### Everyday checks

| Tool | What it is for |
| :--- | :--- |
| `varka_precommit.sh` | The house rules that slip most often - a non-ASCII byte outside a string, a source line over 100 columns, a `TODO` marker under a Varka directory, the quote check when a document changed, `SKILLS.md`'s generated index, `ruff` on Python - over the files about to be committed. Install once with `--install-hook`. |
| `varka_gate.sh` | The full standing gate in one command: everything a task plan's "Verification" section lists, in order, each step logged. Run before proposing a change. |
| `varka_toc.py` | Regenerates `SKILLS.md`, the index over the lesson files under `sql/varka/skills/`, from their headings; `--check` reports a stale one and the pre-commit hook runs it whenever either side changes. Without `--from` it lists a single document's own headings instead. |
| `varka_errorprone.sh` | Error Prone and NullAway over Varka's Java, in their own javac pass apart from the build, `-Werror` (VARKA-266). NullAway checks every Varka class but those listed in `dev/varka_nullaway_pending.txt`, a list the script lets only shrink; every `@SuppressWarnings` must say why on its line or the line above. The gate's lint step runs it; the jars are pinned by sha256 and fetched into `build/` on first use. |
| `varka_quote_check.py` | Does every performance number quoted in the plans, the lesson files, the docs and the README trace to a committed results file? Numbers that predate the tool live in `varka_quote_allowlist.txt` with a reason each, and that list only shrinks. |
| `varka_worktree.sh` | Lists the task worktrees this repository accumulates and removes the merged ones (`list`, `gc`). |
| `varka_pr_sweep.sh` | Dry-merges every open pull request against master, and every pair of open pull requests against each other, without touching the working tree - so a conflict between two in-flight branches is found before one of them merges. |
| `varka_task_new.sh` | Starts a task the way they all start: worktree and branch off master, a plan file from the template, the pre-commit hook installed. |
| `check_varka_arrow_version.py` | Guards that the engine module's Arrow version still matches the one Spark ships, since the morsel maps Arrow's buffers directly. |

### Understanding what the compiler did

| Tool | What it is for |
| :--- | :--- |
| `varka_emit.sh` | The main introspection tool. Give it SQL expressions and it prints what they compile to - the IR, the shape hash, and per emitted method the bytecode size and vector-op counts. `--asm` adds C2's assembly for the dense loop, `--table` prints the op-count table a plan registers, `--options k=v` selects an emitter variant, `--repeat N` re-emits the shape N times and reports the median, a loop a profiler can sample. Start here when asking "why did this not fuse" or "how expensive is this shape". |
| `varka_jfr_frames.py` | Where the time goes inside one code path: reads a JFR recording's execution samples (`jfr print --events jdk.ExecutionSample --stack-depth 64`) and attributes each to the emitter phase whose frame the stack holds and to the nearest Varka frame to the top, so the JDK's work on Varka's behalf is charged to the method that asked for it. VARKA-191's admission check is its first use. |
| `varka_hsdis_build.sh` | Builds `hsdis`, the disassembler plugin `-XX:+PrintAssembly` needs and no JDK ships, in seconds from the JDK's own source and the distribution's capstone library. Needed by `varka_emit.sh --asm`. |
| `varka_trap_census.py` | Splits HotSpot's `LogCompilation` output into the two different things called `uncommon_trap` and reports per-method deoptimisation and compile counts - for when a kernel is fast in isolation and slow in a query. |
| `varka_c2_report.py` | What the JIT made of one class's methods, from `-XX:+LogCompilation`: per compilation, which compiler made it or failed, the bytes of callees inlined, the intrinsics applied and the calls left in the graph, the allocations and boxes escape analysis eliminated, and the inlines refused with their reasons; then a per-method summary with the traps and discards that hit its C2 code - for when the same generated code allocates on one path and not on another (`VARKA-228.md` 7), or is compiled again and again (`VARKA-209.md` 9). |
| `varka_inlining_cliff.sh`, `varka_inlining_cliff.py` | VARKA-209's census: fresh JVMs of `VarkaInliningCliffProbe`, the cheap-tail kernel at a given output count and fused ceiling, under `-XX:+LogCompilation` and `PrintInlining`/`PrintIntrinsics` scoped to the emitted class; the reader gives every fork a fast-or-slow verdict, the second it settled, and what C1 and C2 made of its loop method, and splits C2's words by verdict - for the cliff a loop method meets past C1's limit (`VARKA-209.md` 9). |
| `varka_word_census.sh` | Reports what validity word each IR value root produces, over the whole corpus - the audit behind the null-handling algebra. |
| `varka_deopt_cycle.sh` | Does a kernel's dense loop compile once, or enter the C2 deoptimization cycle (VARKA-189)? Forks fresh JVMs of the `make_date` ladder's kernel at a width and in an epilogue form under `-XX:+PrintCompilation` and `-Xlog:deoptimization=debug`, since the cycle is decided at a method's first C2 compile and then stable for the JVM's life, so forks are the sample. |
| `varka_deopt_cycle.py` | Reads those logs and gives the verdict per fork from the JVM's own words - a loop method made not entrant three or more times and trapped at `profile_predicate` more than four times - never from a rate. With `--fail-on-cycle` it exits non-zero when any fork cycles, fails to finish, or no fork is read; `VarkaDeoptCycleSuite` holds the rule against recorded logs. |

### Refactoring and porting

A change that moves code between files, or ports a file from Scala to Java, starts from an
inventory and ends with imports to clean up. These three do both from the source and the
build's own reports, so the plan names members that exist.

| Tool | What it is for |
| :--- | :--- |
| `varka_members.py` | The member map: every member of each top-level type in the files given, with its line range, doc comment's first sentence, and, with `--callees`, which other listed members it calls. The inventory a refactor's plan lists, generated rather than written from memory. |
| `varka_callgraph.py` | The calls that cross between named groups of members (`--group NAME=REGEX`), or between files (`--by-file`): before a split, the seam with the fewest crossings is the one to cut; after it, what still crosses. |
| `varka_unused_imports.py` | Reads a build log's unused-import reports - scalac's, which Spark's build makes errors, and checkstyle's from `dev/lint-java` - and removes every one in a pass, down to the one selector of a brace import. A moved file inherits all its source's imports, and the build otherwise reports them one per multi-minute run. |

### Measuring, and not fooling yourself

The benchmark tooling is built around one observation: the same code has
measured its memory-bound kernels 20-27% apart on different days with every
compute-bound row flat. So the machine's state is checked before a number is
believed, and a number is compared against a committed baseline rather than
remembered.

| Tool | What it is for |
| :--- | :--- |
| `varka_bench_canary.sh` | Is this machine in the state the committed files were measured in? Runs three fixed loops - a compute-bound control, a cache-resident vector add, a memory-bound one - and compares them against this host's committed baseline. The regeneration script runs it first and stops if the machine has drifted. |
| `varka_bench_regen.sh` | Regenerates one benchmark's committed results at both vector widths, with a provenance sidecar, and ends by diffing against what was committed. The normal way to update a results file. |
| `varka_bench_diff.py` | Reads that diff on its own: before/after between two files or against a git revision, or A/B pairs inside one file. Scalar control rows are listed first, because if they moved the machine moved and nothing else in the file can be read. `--requote` turns a diff into the list of document lines still quoting the old numbers. |
| `varka_bench_gate.py` | Asserts the invariants a results file must satisfy whatever its numbers are - no duplicate case ids, no missing provenance, no impossible rate. |
| `varka_bench_band.py` | How far apart do repeated runs of one benchmark land, per case? `--split-half` asks whether that spread itself reproduces. Use it before believing a small win. |
| `varka_bench_repeat.sh` | Runs one benchmark N times so `varka_bench_band.py` has something to read. |
| `varka_bench_ids.sh` | Which benchmark case ids are taken and which is the next free one - the ids must be unique per file and picking one by eye gets it wrong. |
| `varka_nightly.sh` | The checks that need volume or an idle machine, into a dated log: the canary, the IR fuzzer at ten thousand iterations, the exhaustive sweeps, every small IR tree to size 5, the deoptimization-cycle guard (ten forks per width of the default twelve-output kernel), optionally the full gate. |
| `varka_series.sh` | Every IR tree the fuzzer's grammar could draw up to a size, counted in grammar productions, through the emitter against the reference evaluator, one JVM per core (VARKA-269): size 5 is 3.76 million trees at both lanes, about twelve minutes on the laptop; the gate runs size 3, and size 4 runs at night: at the narrow width in the nightly fuzz job and under every emitter configuration in the weekly option matrix. `--variants` runs each tree again in eight variants whose answers follow from its own - beside a child or an unrelated tree, duplicated, copied, its literals in columns, its columns renumbered, an untaken arm replaced (VARKA-278) - size 3 in the gate and size 4 at night. |

### The cross-distribution surface benchmark

These four run the public comparison against stock Apache Spark - the numbers
in the README - and are described from a user's side in that file's
"Reproducing it" section.

| Tool | What it is for |
| :--- | :--- |
| `varka_bench_surface.sh` | Runs the date surface, or the chained expressions, against several Spark distributions one after another and prints the comparison. Refuses a busy machine, records the datapath probe and host in every file, and fails a run whose cached table did not stay in memory or whose per-job fixed cost exceeded 5% of a Varka row's wall time. |
| `varka_datapath.sh` | Describes the machine and measures its vector datapath, exiting non-zero if it is not what the caller asked for. It reports *lanes per nanosecond* at three widths, because "has AVX-512" does not tell you whether 512-bit operations issue at full rate - some server parts read 1.33x where a full-width one reads 2x. Used as the gate on CI benchmark jobs and runnable on a laptop to see what it has. |
| `varka_surface_shards.py` | Runs one sharded surface across CI runners and re-dispatches the shards that miss, for when the whole list does not fit one job's time limit. |
| `varka_bench_merge.py` | Joins those shard files back into one file per distribution. |
| `varka_post_page.py` | Renders a post's Markdown and the SVGs its figure scripts produce into the standalone page that gets published, inlining each figure so the page carries its own drawings and fonts. |
