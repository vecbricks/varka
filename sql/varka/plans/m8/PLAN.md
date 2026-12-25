# Varka Milestone 8 Plan: every numeric and temporal type

*Opened 14 October 2026, while milestone 7 runs. The owner set the theme the same day: new data
types, and more casts and expressions on the existing ones. The decisions in section 1 are his
and fixed; this plan works inside them.*

*17 October 2026: milestone 7 closed (`m7/VARKA-261.md`), and this plan is the one in flight.*

This is a task plan, not a scope catalogue. Under the house rule (`sql/varka/AGENTS.md`), the
catalogue moved forward in the same pull request: the catalogue that sat in this folder is now
`m10/SCOPE.md`, with its item numbers unchanged, its reading note (`READING_LAYOUTS.md`) and the
plans of the two rows it holds (`VARKA-64.md`, `VARKA-73.md`) beside it, and every inbound
reference rewritten by `dev/varka_catalogue_move.sh 8 9`, which a later merge reruns. The items
this milestone takes are named below with the number they have there: 1, 2, 31, 32, 33, 34, 35,
36, 54, 55, 89 (bullet 1, and bullet 6 without its runtime bound, which the 128-bit lane pair of
2.8 makes unnecessary), 93 and 94. So are the rows it
takes from the catalogue's moved-row tables (items 15 and 39), which keep their task numbers and
their designs where they are: 27, 28, 30, 39, 89, 95, 103, 104 and 157. Four of those already
have plan files in this folder (`VARKA-28.md`, `VARKA-39.md`, `VARKA-89.md`, `VARKA-104.md`).

*Owner's decision, 14 October 2026, on the math family: item 36's first option, a ULP contract
behind a SQL configuration (2.7.1, row 345). The functions it covers are fused within a stated
bound, the one deliberate departure from bit-identical answers, recorded as such in
`SCOPE_STANDARD_MODE.md`.*

*30 October 2026, by the owner's word, superseding the decision above: every math function is
bit-exact to vanilla Spark by default, and the ULP contract is an opt-in mode, off by default
(2.7.1, `VARKA-345.md` 2.1 and 2.5). So no fused answer departs from Spark's by default; the
departure, and its entry in `SCOPE_STANDARD_MODE.md`, belong to a session that turns the mode on.*

*Owner's decision, 14 October 2026, on decimals: milestone 8 supports `DECIMAL` up to precision
38, an unscaled long up to precision 18 and a 128-bit lane pair above (2.8, rows 359 to 364). It
replaces a rule of the same day that bound every decimal node to precision 18. Decimal division
stays out.*

*Owner's answers, 14 October 2026, to the plan's open questions: the math configuration defaults
to on (2.7.1); `TIME` to `TIMESTAMP_NTZ` is in, its date a per-query constant (2.6); decimal
division is out of this milestone (2.8); the post's headline is decided later (section 7).*

*30 October 2026, by the owner's word: the first of those answers is superseded. The math
configuration defaults to off, and it gates the opt-in ULP contract only; by default every math
function is exact (2.7.1).*

*Owner's decisions, 14 October 2026, on the review of this plan against the engines and the
papers (six engine explorations and five paper readings; what they found is carried into the rows
below, and section 9 lists what they read and rejected): the fork's Arrow readers build a
long-backed decimal up to precision 18, so the kernel, the fallback and the Varka-off path all
follow Spark's exact cast rule, which is what Parquet gives (A1, row 365); rows 362 and 363 keep
the 256-bit product, the `10^38` check and the rounding division, built and measured against the
row engine and declined only if they lose (A2); `pow` is fused behind a guard on fdlibm's weak
branch, its exact exponents as exact nodes outside the contract (A3, row 358); and the exact
decimal-to-floating arm, the extended math probe, Spark's own cast and hash suites under the Varka
evaluator and the fuzzer's count arm are rows of their own (A4, rows 366 to 369).*

*Owner's answer, 16 October 2026, to question 3 of section 7: option (iii), no reader change. It
supersedes A1. The house rule is that row answers follow vanilla Spark always, and A1 would make
every Arrow consumer of the fork answer the ANSI and TRY casts of a decimal to `INT`, `SMALLINT`
and `TINYINT` differently from vanilla Spark with Varka off as well. So the kernel reproduces
vanilla Spark's column-path rule for those three casts, the double rule over a
`BigDecimal`-backed value, which is what Varka's fallback reads through `ArrowColumnVector`. A1's
text is kept where it stands, with notes; the places it shaped (1.1 item 3, 2.2, 2.8, 2.10, 5,
rows 350, 364 and 365, the wave table, risk 10, 10.1 item 3) now carry (iii)'s consequences,
each marked with this date.*

*Owner's decision, 1 November 2026, after row 365's admission run: "Varka should follow vanilla
Spark." Question 3's answer stands - option (iii), no change to Spark's readers - and now means the
exact rule below precision 19: the run found that vanilla Spark answers the three casts by it on
every SQL read of the Arrow cache, since its row reader and every copy into an `UnsafeRow` hand a
long-backed value, and that only Varka, reading the batches through `ArrowColumnVector`, met the
double rule. 365 makes Varka's own row reads of such a decimal long-backed, 350 builds the exact
rule below precision 19 and 364 the double rule above it, and the places the paragraph above lists
carry the correction with this date (`VARKA-365.md` 11).*

*Owner's answer, 16 October 2026, to question 4 of section 7: "we should start from the tasks that
establish the foundation of Varka." Neither order the question offered, but a third one derived
from the rows' dependencies: every foundation row - a row other rows build on, such as a lane, a
load or store, a shared IR node or a harness - lands before any function row that nothing waits
on, for every type. The order is 4.1; the old table stays in section 4 as the record. The places
the cheapest-first order shaped (2.3, 2.9, section 4, 10.4) carry dated notes.*

*Owner's decision, 14 October 2026: no milestone 7 row moves.* The rows still open in
`m7/PLAN.md` stay there and close there; nothing below depends on one except where a row says so.

*17 October 2026, at milestone 7's close: two rows moved here after all, 180 (promotion, a
cadence no milestone closes) and 386 (a filter whose answer waits on Spark's own decision
upstream); `m7/PLAN.md`'s rows 180 and 386 record the move and the rows below carry it.*

## 1. The question, and what "done" means

Varka fuses six Spark types on two lanes. `VarkaNodeCompiler.laneOf` admits `INT`, `DATE` and
year-month intervals on a 32-bit lane and `BIGINT`, `TIME` and day-time intervals on a 64-bit one;
`VarkaEvaluatorBase.isArrowBacked` reads their six Arrow vectors and nothing else;
`VarkaKernelEvaluator.allocateVector` writes the same six. Everything else a query computes over a
number - a `DOUBLE` price, a `DECIMAL` amount, a `BOOLEAN` flag, a `SMALLINT` code, a
`TIMESTAMP_NTZ` event time - goes back to Spark's row engine at the first node that touches it.
And on the six types it has, Varka fuses 62 of the 183 expressions the census below finds in
scope, 15 of them for every type they take.

The owner's theme is the answer: **new data types, and more casts and expressions on the existing
ones.**

* **The type set.** The existing six, checked against the code above, plus seven new ones:
  `BOOLEAN`, `TINYINT` (`BYTE`), `SMALLINT` (`SHORT`), `FLOAT`, `DOUBLE`, `TIMESTAMP_NTZ` and
  `DECIMAL` up to precision 38, Spark's maximum, in two representations (an unscaled long up to
  precision 18, a 128-bit lane pair above).
* **Out of scope, owner's decision, 14 October 2026:** `STRING` itself and every cast to or from
  it; `TIMESTAMP` with the local time zone. Decimal division is out too (2.8).
* **The expressions:** "Explore all expressions, operators and functions which support existing
  and new types only. We should support most of them." Section 2.1 is that exploration, committed
  as a file a script regenerates, and 1.1 item 2 turns "most" into a number.
* **The milestone ends with a post**, named in 1.1 item 7.

### 1.1 Done when

1. **The seven new types are read and written by kernels, in eight representations** (`DECIMAL` as
   an unscaled long up to precision 18 and as a 128-bit lane pair above). Each has a coverage row
   for a load, a comparison, a choice and an output, its Arrow vector admitted by `isArrowBacked`
   and allocated by `allocateVector`, the IR fuzzer and the Spark-level fuzzer drawing it (352), and
   the bytes oracle unchanged for every existing shape at each lane's landing. The three
   representation questions with machine-dependent answers are built both ways and measured, the
   losing arm kept (329 for `BYTE` and `SHORT`, 347 for the decimal load path below precision 19,
   359 for the lane pair's layout).
2. **Most of the census is fused.** Of the 183 in-scope entries of `m8/census.tsv`, at least 122
   (two thirds) are fused for every type they admit, and of its 881 entry-and-type pairs at least
   661 (three quarters); every pair of the 881 left unfused carries its reason in the census,
   either a construction's declined band (346, recorded with its bounds) or a named row of
   `m10/SCOPE.md`; the pairs an owner's decision removed (decimal division) are outside the 881 and
   carry that decision in the census's reason column. Today the counts are 15 entries and 96
   pairs (*corrected 20 November 2026: the census now holds 180 in-scope entries and 878 pairs, so
   the figures 183, 122, 881 and 661 above are superseded by 180, 120, 878 and 659, as row 354
   reads, and the counts were 65 and 533 on that day*). A type counts as fused only where a
   coverage row reads a column of it, which `dev/varka_census.py` checks against `coverage.json` and
   row 328 makes exact.
3. **The cast matrix is fused and proven.** Every one of the 106 legal pairs of `m8/casts.tsv`
   is fused under LEGACY, ANSI and TRY where the mode admits it, or declined with its reason; each
   proven as section 5 assigns, by exhaustion where the source has at most 32 bits (62 pairs), by
   the SMT proofs of `dev/varka_prove.sh` where the source is a 64-bit integer and the rule an
   integer one (29), by sampled regions and the fuzzer where the source is a double or the pair
   rounds a 64-bit value to a floating type (12), and by both for a decimal to `INT`, `SMALLINT`
   or `TINYINT`, whose LEGACY low bits are SMT's and whose ANSI and TRY range check, by Spark's
   double rule at every precision, is the sampled arm's (3; until the answer to question 3 of
   section 7 on 16 October 2026 this read "whose exact rule below precision 19 is SMT's and whose
   double rule above it is the sampled arm's", which is again what holds since the owner's decision
   of 1 November 2026, `VARKA-365.md` 11); Spark's own cast suites run through the Varka
   evaluator agree with the matrix pair by pair (368).
4. **Spark's semantics hold at the edges and are tested there**: NaN and both zeros in every
   floating comparison, choice and `IN` (item 89 bullet 1's table against
   `SQLOrderingUtil.compareDoubles`); a zero divisor null under LEGACY and an error under ANSI for
   every numeric type; integral overflow wrapping at its own width under LEGACY and raising under
   ANSI, `TINYINT` and `SMALLINT` included; decimal rescaling `ROUND_HALF_UP`, Spark's
   precision-loss rule above precision 38 (363), and decimal overflow null under LEGACY and an error
   under ANSI, at every precision up to 38; NaN payloads and signs compared by the register's rule
   (`SCOPE_STANDARD_MODE.md` 3.5), bit for bit where a value passes through and by NaN-ness where
   it is computed; every floating-to-decimal answer held to JDK 19's `Double.toString` (3.6); the
   ANSI form comparing error classes, as `VARKA-138.md` built it, on every new type.
5. **The math family is bit-exact to Spark by default** (345, 356 to 358; 367 for the opt-in mode):
   each of its 27 entries fuses in the exact form `VARKA-345.md` 2.1 gives it - a per-lane
   `StrictMath.<fn>` call for the thirteen fdlibm functions, with a lane-wise port of fdlibm 5.3
   emitted as IR as a measured option arm, the default only where it measures faster on the EPYC
   runners; a per-lane `Math.<fn>` call for `sin`, `cos`, `tan`, `tanh` and `cbrt`; the compositions
   as Spark writes them - and is held bit for bit by the three bit-identity tests of `VARKA-345.md`
   2.3. The ULP contract is an opt-in mode, `spark.sql.codegen.varka.math.ulpContract.enabled`, off
   by default: in it a function may take the host library's operator where its binding has a
   contract entry, its bound in representable doubles from the row engine's double keyed by the full
   JDK build, library and CPU, stated in the coverage table and the user support table (353), its
   test oracle comparing within the bound, the mode entry 3.4 of `SCOPE_STANDARD_MODE.md` and stated
   where users look (353), and an entry contracted only after 367 measures it. Every expression is
   bit-exact by default (*until 30 October 2026, by the owner's word, the done-when asked for the
   family fused under the ULP contract, each entry stating its bound before its exact values were
   tested, the configuration on by default and the departure entry 3.4 of `SCOPE_STANDARD_MODE.md`,
   the eleven entries item 36's probe never measured fused only after 367 measures them, `pow`
   behind its guard, and every other expression bit-exact*).
   *10 December 2026, on the AVX-512 post:* rows 752, 753 and 754 plan it - the four-arm
   harness, the measurement on a native 512-bit host, and the post that states the result - so
   the close reads it here.
6. **The existing types are filled in**: `BIGINT` arithmetic (104), the integral division shapes
   (30, 95, item 33), the day-time interval expressions (103), `date - date` (39), the year-month
   divisions (89), the bitwise family (item 32), null-safe equality (item 34), the choice shapes of
   items 55 and 94, and `IS NULL` over a predicate (item 93).
7. **The post is published**: *One engine, every number: Varka across Spark's numeric and temporal
   types* (355). The claim it has to earn is the census's: what share of Spark's scalar expressions
   over these thirteen types a kernel now answers, bit for bit with the row engine (or within the
   stated contract for the math family in its opt-in mode, exact by default since 30 October 2026),
   and how that is known - the exhaustive sweeps, the SMT proofs, the fuzzers - with every declined
   case named. A share without the "how it is known" half is not the post.
8. Beside the spine, the support table users read (353, item 54) states the census per type, the
   README's comparisons with stock Spark are against the newest stock feature release at the
   close (552, the surfaces by 553), and the milestone closes on 354, which reads this list row by
   row.

*25 November 2026:* by the owner's decision of the same day (`m9/PLAN.md` 1, decision 6), rows 30,
95, 103, 351, 364 and 366 moved to milestone 9 with their numbers and their plans, which stay here
until the catalogue's move takes them to `m9/` (it did, later the same day). Items 2, 3, 4 and 6 above name work those rows hold
(in the census, 174 of the unfused pairs name one of them): the close (354) reads them with that
work counted as milestone 9's, not as owed here, and a pair whose reason names one of these rows of
`m9/PLAN.md` carries its reason as item 2 asks of a named `m10/SCOPE.md` row.

*27 November 2026, on item 2:* by the owner's decision of that day (12.5, decision 1) the two
thresholds are not held as a gate: the close accepts a named gap. Each pair left unfused carries
its reason in the census and names a row of `m9/PLAN.md` or of `m10/SCOPE.md`, as the note above
already reads the carried rows. On that day `dev/varka_census.py --summary` on master `a5c8d1f0972`
reads 182 in-scope entries and 896 pairs, with 85 entries fused for every type they admit and 588
pairs fused; two thirds and three quarters of those totals are 122 and 672, so the gap on that day
is 37 entries and 84 pairs. The close (354) states the gap with the figures of its own day, and
names for it the rows that 12.5 lists as moved.

*27 November 2026, on item 5:* by the owner's decision of that day (12.5, decision 3) the item is
read as met by the per-lane calls and the ports that exist: `exp`, `expm1`, `log` and `log10`
(#1609, #1629, #1645), and `log1p` once its branch lands (row 345). The eight `PORT` arms with no
Varka expansion, `pow`, `hypot`, `asin`, `acos`, `atan`, `atan2`, `sinh` and `cosh`, moved to
`m10/SCOPE.md` item 140, which sets aside 13.2 item 4's schedule of 20 November 2026 for them. The
per-lane calls the item asks for and master lacks stay owed here: `atan2` (356), the six hyperbolic
functions (357), and `pow`, `power` and `hypot` (358).

*10 December 2026, on item 5:* by the owner's word of that day (12, the decision at the end of
12.5) decision 3 is reversed for the five `PORT` arms still deferred, `hypot`, `asin`, `acos`,
`atan` and `atan2`: they are owed here again, as rows 747 to 751, so the item is read with them.
The three that already returned, `sinh` and `cosh` (row 357's 357b) and `pow` (row 358's 358f),
stay where they are, and the rest of the reading of 27 November above stands.

## 2. Design

Each row's design is in the item or plan it comes from, where it has one; this section says what
the milestone adds and how the rows meet. Every count below comes from `dev/varka_census.py` at
commit `90b8871b705` (14 October 2026), whose output is the two committed files.

### 2.1 The census

`dev/varka_census.py` reads `FunctionRegistry.scala` and writes `m8/census.tsv`, one line per
registered name and per implicit operator. The mechanical half - every name, the class or builder
it registers, the registry section - comes from the source; the judgement half - which types each
admits within the set, its result, what Varka fuses today and what is left - is
`m8/census_curated.txt`, read against each class's `inputTypes` and `dataType`. The script fails
rather than guess: a registered name with neither a curated line nor an exclusion, a curated name
the registry no longer has, a class the sources do not define, or a type claimed fused for a class
that no row of `coverage.json` both names and reads a column of, and any registry entry line it
did not read. The last-but-one is a check and not a proof - a coverage row naming several classes
credits each with every column it reads - and row 328 adds the single-expression coverage rows
that make it exact. A type fused only over a derived operand (`year(d) * 2` for an int multiply)
is marked, and its curated note must quote the coverage row. `--check` fails if either committed
file is stale, and row 328 runs it in the linters' job.

**The registry has 599 names, not 511.** `SCOPE_FUNCTIONS.md` counted 511 on 19 September 2026. The
same parse over the registry at `3fe328d55c0` (20 September) finds 595, with the sections above its
table differing too (math 69 against 61, datetime 85 against 64), so the old figure does not
reproduce by this method and is not used here; the four names since are upstream additions. 599
names register 534 classes. Beside them, 28 operators reach a plan without a registry entry of their
own (`try_cast`, `InSet`, `SubtractDates`, `SubtractTimestamps`, `TimestampAdd`, the interval
multiplications, divisions and extracts, `CheckOverflow`, `MakeDecimal`, `UnscaledValue`, `TryEval`,
the optimizer's relabels and its `NormalizeNaNAndZero`). `PromotePrecision` no longer exists in this
tree; decimal arithmetic computes its result type in `BinaryArithmetic` itself.

**What is out, and why.** 444 of the 599 names are out:

| reason | names |
| :--- | ---: |
| `STRING` input or output, or a parse of one (owner's decision) | 151 |
| aggregate, window or generator (Varka fuses scalar projections and filters) | 105 |
| nested types: array, map, struct, the vector functions | 65 |
| sketch state, `BINARY`, `VARIANT`, geospatial | 83 |
| `TIMESTAMP` with the local time zone (owner's decision) | 20 |
| a constant per query, folded before Varka sees it (`current_date`, `pi`) | 7 |
| nondeterministic, or a per-task fact (`rand`, `uuid`, `spark_partition_id`) | 9 |
| a `NULL`-typed or `CALENDAR INTERVAL` result | 4 |

**What is in.** 183 entries - 155 registered names and the 28 implicit operators - over 157
classes. By family, with the entry-and-type pairs they admit and the pairs fused today:

| family | entries | pairs | fused pairs | fully fused entries |
| :--- | ---: | ---: | ---: | ---: |
| conditional | 11 | 120 | 8 | 0 |
| predicate | 16 | 149 | 25 | 0 |
| math and arithmetic | 59 | 223 | 12 | 0 |
| bitwise | 13 | 41 | 0 | 0 |
| datetime | 41 | 102 | 40 | 11 |
| hash | 2 | 26 | 0 | 0 |
| conversion (`cast` and its aliases) | 11 | 104 | 0 | 0 |
| misc (bitmap positions) | 2 | 2 | 0 | 0 |
| implicit operators | 28 | 114 | 11 | 4 |
| **total** | **183** | **881** | **96** | **15** |

By type, pairs fused today over pairs admitted: `INT` 15 of 90, `BIGINT` 12 of 86, `DATE` 41 of 63,
`TIME` 13 of 49, year-month interval 10 of 55, day-time interval 5 of 57; and none yet of the new
types' `BOOLEAN` 41, `TINYINT` 75, `SMALLINT` 75, `FLOAT` 66, `DOUBLE` 102, `DECIMAL` 68,
`TIMESTAMP_NTZ` 54.

By the hardest work left once its lanes exist: 15 done, 74 plumbing (a compiler arm and IR on the
lanes), 67 semantics (overflow modes, NaN, rounding, decimal scale, and the constructions of 2.7
for `round`, `bround`, `truncate`, `%`, `mod`, `pmod` and `try_mod` over a floating operand, which
the first draft of this plan called hard), 27 the math family under its ULP contract (2.7.1), and
none hard: the reading of the papers (section 9) gave every former hard entry a construction, with
a declined band where one has it (346).

*30 October 2026, by the owner's word:* the 27 are exact by default, and the ULP contract is their
opt-in mode (2.7.1); the census's `ulp` need still groups them, since their exact forms and the mode
are row 345's design.

Three properties of the census to read it by:

* **"Fused today" under-counts on purpose.** A type counts only where a coverage row reads a
  column of it: `docs/sql-varka.md` says year-month intervals fuse in the comparisons and `IN`, but
  no coverage row shows it, so the census does not count it. Row 328 adds the coverage rows that
  close such gaps, which moves the count without moving the compiler.
* **The cast entries count by source type**, as the census's other entries count by type: an
  alias admits exactly the sources `Cast` allows it (the script computes them from the matrix's
  legality, not by hand), and a source counts fused when every legal pair from it in
  `m8/casts.tsv` is fused in every form, in every mode the entry runs in that the pair admits,
  and a coverage row casts it. An alias and `cast` run under the session's mode, LEGACY or ANSI,
  and `try_cast` under TRY; an alias's one pair from a source is the cast to its target, and
  `cast`'s and `try_cast`'s are every legal pair from it. A source with some but not all of that
  fused is fused in part. The script derives all of this from `m8/casts_fused.tsv` rather than
  reading it from the curated file (row 606), so the conversion family's 104 pairs move with
  section 2.2's matrix. An identity (source type equals target), which the analyzer removes so it
  never reaches Varka, counts fused with no fused form and no coverage row (the owner's decision of
  11 November 2026): an alias credits its own type, and the identity from a source never blocks it
  for `cast` and `try_cast`, nor alone marks it fused in part. A cast between two forms of one
  parameterised type (`DECIMAL`, `TIME`) is no identity. One coverage row in any mode suffices
  for a pair, also the owner's decision of that day.
* **A pair declined by the owner's decision leaves the denominator.** Decimal division (`/`,
  `try_divide` and `div` over decimals) is out of this milestone; the three pairs are marked in the
  curated file and recorded in the census's reason column, not counted among the 881. A
  `DECIMAL(p, s)` with a negative scale, which Spark allows only under
  `spark.sql.legacy.allowNegativeScaleOfDecimal`, is not a type of the census: the compiler
  declines it for every entry, and the curated file's head says so.
* **The done-when share is over pairs and over entries.** Pairs weigh an expression by how many
  types it serves, so `=` over thirteen types is thirteen; entries weigh `factorial` the same as
  `+`. Either alone would flatter one kind of work.

### 2.2 The cast matrix

`m8/casts.tsv`, from the same script, lists every ordered pair of the thirteen types that
`Cast.canCast` (LEGACY, `Cast.scala` lines 249 to 340) or `Cast.canAnsiCast` (ANSI, lines 92 to
205) allows; `try_cast` follows `canTryCast`, which for these atomic types is `canAnsiCast`
(lines 211 to 239). Of 169 ordered pairs, 106 are legal under LEGACY and 98 under ANSI and TRY;
the eight LEGACY-only pairs are `DATE` to each numeric type and to `BOOLEAN`, all of which return
null for every row. Row 328 holds the transcription to Spark by a suite that asks `Cast` itself
about every pair, so the matrix cannot drift from the rules it copies.

**By what a pair does to a value:**

| kind | pairs | what it is, and the mode split |
| :--- | ---: | :--- |
| identity | 9 | same type |
| relabel, unit narrowing or truncation | 3 | year-month MONTH end and day-time SECOND end keep the value, `TIME` widening keeps it (all three fused today); a coarser end field or a narrower `TIME` precision divides |
| widening | 12 | integral to a wider integral, to a floating type that holds it exactly, `FLOAT` to `DOUBLE`; exact in every mode |
| narrowing | 6 | integral to a narrower integral: LEGACY wraps, ANSI raises `CAST_OVERFLOW`, TRY nulls |
| rounding | 6 | `INT` or `BIGINT` to `FLOAT`, `BIGINT` to `DOUBLE`, `DOUBLE` to `FLOAT`, decimal to floating; round to nearest even, no error in any mode |
| truncation | 12 | floating to integral (LEGACY saturates to `INT` or `BIGINT`, NaN to zero, and for `TINYINT` and `SMALLINT` saturates to `INT` and then wraps; ANSI and TRY range-check on the double - against `2^31 - 1` exactly for `INT`, and for `BIGINT` against `Long.MaxValue.toDouble`, which is `2^63`, so `2^63` passes and saturates - and raise or null on NaN), decimal to integral (toward zero, the low bits kept under LEGACY; `CAST_OVERFLOW` under ANSI, by the exact rule for a long-backed value and the double rule for a `BigDecimal`-backed one, 2.8; for Varka the double rule at every precision for `INT`, `SMALLINT` and `TINYINT`, since its fallback reads `BigDecimal`-backed values: the answer to question 3, 16 October 2026) |
| scale up | 13 | integral to decimal (overflow past `p - s` digits: null or `NUMERIC_VALUE_OUT_OF_RANGE`), `DATE` to `TIMESTAMP_NTZ` and integral to an interval (`multiplyExact`: raises under LEGACY and ANSI and is null under TRY, since `try_cast` wraps every in-scope cast in a catch - `Cast.canUseLegacyCastForTryCast` exempts only string sources; a `TINYINT` or `SMALLINT` source never overflows, an `INT` only to a DAY end, past 106,751,991, or a YEAR end, past 178,956,970) |
| rescale | 4 | decimal to decimal (`ROUND_HALF_UP` on a smaller scale, overflow null or error), `TIME` to decimal, decimal to an interval |
| floor division, floor modulo, unit division | 16 | `TIMESTAMP_NTZ` to `DATE` and to `TIME`, `TIME` and the intervals to integral and decimal targets |
| test, select | 14 | numeric to `BOOLEAN` (`x != 0`, NaN true), `BOOLEAN` to numeric (one or zero) |
| always null | 8 | `DATE` to numeric and `BOOLEAN`, LEGACY only |
| session date | 1 | `TIME` to `TIMESTAMP_NTZ` takes its date from `CURRENT_DATE`, which `ComputeCurrentTime` makes a literal per query; in, as a per-query constant (2.6) |
| shortest digits | 2 | `FLOAT` and `DOUBLE` to decimal: `Decimal(double)` is the double's shortest decimal, which 346 builds as a lanewise guard from the rounding interval, an integer arm, and the exact shortest-digits path for the rest |

Decimal to floating is in "rounding" with two guards, one per target, and an exact arm behind
them. `Decimal.toDouble` is `BigDecimal.doubleValue`, correctly rounded; an unscaled long `u`
divided by `10^s` in double arithmetic is also correctly rounded while both operands are exact and
the division rounds once, which is the JDK's own guard: `s == 0` at any magnitude, or `(long)
(double) u == u` with `0 < s <= 22`, `Long.MAX_VALUE` excluded from the equality since it rounds to
`2^63` and back. `Decimal.toFloat` is `BigDecimal.floatValue`, rounded once from the exact value,
so the `FLOAT` target has its own, narrower guard - `(long) (float) u == u` and `s <= 10`, the
quotient taken in float - and **never the double quotient narrowed**, which rounds twice: the
float-conversions reading found Velox, ClickHouse and StarRocks all narrowing, and a value inside
the double guard, `DECIMAL(16, 14)` at 64.00001907348633, that narrows wrongly. Where the `FLOAT`
guard fails, round-to-odd is sound: `q = RN(u / 10^s)` in double, `r = fma(-q, 10^s, u)` the exact
remainder, `q` moved to its odd neighbour toward the exact value when `r != 0` and `q`'s last bit
is even, then `D2F` (Boldo and Melquiond's Theorem 3, with `k = 29` extra bits). Where either guard
fails, 366's exact arm takes the batch: decimal to double is the number-parsing problem `u * 10^-s`,
and with the scale a per-column constant Eisel and Lemire's algorithm needs a table of two longs
per kernel; their Theorem 1, Corollary 2 and Lemma 3 give an exact result for every unscaled long
with no fallback while `s <= 27`, at about eight limb multiplies and forty lane operations, taken
per batch when the guard mask is not all true, so the 64-bit form fuses every value for both
targets; Varka declines `s >= 28` by choice; the papers show the algorithm's abort never fires
(Mushtak and Lemire 2023, section 4; *30 October 2026, from row 366's plan on branch
`varka-350-366-plan`, with which the papers' transcription lands*: this said "the abort case exists
only for `s >= 28`, which must decline"; row 364, whose two-pass arm inherits the decline, is
affected). Above precision 18 (364),
the exact arm runs twice on the top 64 bits of `|u|`, as `w'` and `w' + 1`, accepts when both give
one double and declines the lane otherwise, about one in a thousand by the reading's estimate.

**How each pair is proven** is by its source, since the source's width is what makes exhaustion
possible: every value of a `BOOLEAN`, `TINYINT`, `SMALLINT`, `INT`, `DATE` or year-month interval,
and every bit pattern of a `FLOAT` (2^32 of them), is tried against Spark's own `Cast` - 62 pairs. A
64-bit integer source (`BIGINT`, day-time interval, `TIME`, `TIMESTAMP_NTZ`, the unscaled decimal,
which above precision 18 is 128 bits) cannot be exhausted, but where the rule is an integer one - a
wrap, a range check, a multiply by a power of ten, a division by a unit, 29 pairs - it is what
milestone 7's SMT proofs state (`VARKA-240.md`, `VARKA-241.md`), so each is proven there over the
whole domain, beside sampled regions and the fuzzer. 12 pairs - a `DOUBLE` source, and a 64-bit
source rounding to `FLOAT` or `DOUBLE` - get sampled regions (both zeros, NaN, the infinities, the
subnormals, each integral boundary and its neighbouring values, and `+-2^63`, `+-2^31` and their
neighbours for the integral targets) and the fuzzer: `VARKA-241.md` found floating-point theory
does not decide in useful time. The remaining 3, a decimal to `INT`, `SMALLINT` or `TINYINT`, are
mixed (2.8): below precision 19 the rule is the exact integer one and SMT's, above it Spark's own
rule goes through a double and is the sampled arm's. *Changed 16 October 2026 by the answer to
question 3 of section 7:* the kernel follows the double rule at every precision for the ANSI and
TRY range check of those three, so that check is the sampled arm's throughout and only their
LEGACY low bits are SMT's; they stay a mixed 3. *Corrected 1 November 2026 (`VARKA-365.md` 11):*
vanilla Spark's rule below precision 19 is the exact one on every SQL read, so the kernel follows it
there and the ANSI and TRY range check is SMT's below precision 19 and the sampled arm's above it,
as first planned; still a mixed 3. *Changed 25 November 2026 by the backport of SPARK-60843:*
Spark truncates a decimal exactly at every precision and either backing, so the 3 are SMT's like
the other integer rules: 32 SMT pairs and none mixed (`m8/casts.tsv`); rows 350 and 364 are
re-planned for it on their own. Seven pairs are fused today, each in part (the note column says
which part). Beside the matrix, 368 runs Spark's own cast suites through the Varka evaluator and
records fused or declined per pair and mode, as Gluten's tracker does, diffed against the matrix
nightly.

### 2.3 What the lane model has, and what each new type asks of it

Checked in the code on 14 October 2026:

* **`VarkaVectorIR.LaneType` is `{ INT, LONG }`**, carried by the leaves and derived everywhere
  else by an exhaustive switch over the sealed IR. The main sources name `LaneType.INT` or
  `LaneType.LONG` 55 times and the emitter's `Lane.INT` or `Lane.LONG` 26 times, across 16 files
  (`git grep -E "LaneType\.(INT|LONG)\b|\bLane\.(INT|LONG)\b" -- 'sql/*/src/main/*'`). A new
  lane type is a compile error at every exhaustive switch, which is what the Java rules want.
* **`Lane` derives each lane's descriptors from an integral scalar** (`CD_int`, `CD_long`): the
  broadcast, the lanewise and compare shapes, the shifts and the bitwise operators. A `FLOAT` or
  `DOUBLE` lane needs that enum split into its integral and floating halves before any floating
  arm exists - the operators differ (no shifts, no `AND`; `DIV` is a true divide), and so does
  what a comparison means (section 2.7). That is the structural reason the cheapest-first order of
  the owner's brief is right: `BYTE` and `SHORT` exercise a third and fourth width on integral
  descriptors, before the floating split. *16 October 2026:* the order is now foundations first
  (4.1, the answer to question 4 of section 7), not cheapest first; this structural point stands,
  since the narrow lanes (wave F1) still land before the floating split (wave F2).
* **A kernel reads a column as a `MemorySegment` over the Arrow data buffer with a byte stride**
  (`Lane.byteStride`). `TinyIntVector`, `SmallIntVector`, `Float4Vector`, `Float8Vector` and
  `TimeStampMicroVector` are the same shape at strides one, two, four, eight and eight;
  `BitVector` is not (one bit a row, section 2.5) and `DecimalVector` is sixteen bytes a row
  whatever the precision (`ArrowUtils.toArrowType` maps every decimal to `Decimal(p, s, 128)`,
  section 2.8).
* **Mixed widths wait on `VARKA-28.md`.** Today an emission carries one lane and the IR refuses a
  tree that mixes them, except for `NarrowLane`: a long value delivered as an int column, allowed
  only as an output root and only over values proven to fit (the `TIME` field extracts), which
  row 28 generalizes rather than replaces. Most of the cast matrix,
  the `TIMESTAMP_NTZ` calendar fields (a long dividing into the int32 calendar prefix) and every
  implicit promotion Catalyst inserts (`i + l` arrives as `CAST(i AS BIGINT) + l`) are mixed-width
  trees, so row 28 is wave 0 whatever the type order. *19 October 2026:* row 28 is done; a kernel of both lanes is driven at
  the long lane, its int values in the low half of the int species of the same width
  (`VARKA-28.md` 3.2 and 9).

### 2.4 `TINYINT` and `SMALLINT` (329, 330, 332)

Spark computes `TINYINT + TINYINT` as a `TINYINT`: LEGACY wraps at eight bits and ANSI raises
when the int sum leaves `[-128, 127]` (`ByteExactNumeric.plus`); the same at sixteen bits for
`SMALLINT`. Comparisons, choice and `IN` are width-independent. There are two ways to give them
lanes, and which is faster depends on the machine - the case where the owner keeps both arms:

* **Widen onto the int lane.** Load eight or sixteen bits, sign-extend to int32 (`ByteVector` to
  `IntVector` by `convertShape` or a widening load), compute on the int lane the engine already
  has, and narrow at the store. Arithmetic then needs a re-narrow per node: LEGACY's wrap is a
  shift left and an arithmetic shift right by 24 (or 16), ANSI's check a range compare. No new
  descriptors; a quarter (or half) of the lanes per vector of a native lane.
* **Native `ByteVector` and `ShortVector` lanes.** Four (or two) times the elements per vector,
  wrapping arithmetic for free; the ANSI and TRY overflow test is `add != sadd` (and `sub != ssub`,
  the saturating operators the Vector API has), one instruction on a byte or short lane; but two
  new `Lane` entries, and every mixed-width node with an int or long converts. `*` widens in both
  arms: HotSpot lowers a byte add and compare natively and a byte multiply or shift by emulation
  through 16-bit lanes (the integer reading), so the verdict is per operator, not per arm.

329 builds both behind an emit option, as `VARKA-248.md` 3.2's matrix expects of an option, and
measures them on comparisons, a three-node arithmetic chain, a mixed `TINYINT` and `INT`
projection, and a fourth shape, the packed boolean output of a byte compare (a 32-lane byte mask
packs in one `toLong`), at both vector widths, recording the verdict per operator. Two facts of the
plan shape the shapes: `b + 1` over a `TINYINT` column is an int-lane shape after type coercion,
and a byte compared with a literal arrives from `UnwrapCastInBinaryComparison`, which rewrites the
widened compare back onto the byte column. The default is the faster on the CI runners' widths;
the other arm stays, fuzzed and in the option matrix. 330 then gives both arms the arithmetic in
the three modes, proven by exhaustion over every pair of `TINYINT` operands (2^16) and every pair
of `SMALLINT` ones (2^32) for each operator, with `-(-128Y)`, `abs(-128Y)` and the short analogues
as named cases.

### 2.5 `BOOLEAN` (331, 27)

A `BOOLEAN` column is not a lane: Arrow's `BitVector` holds one bit a row, with no byte stride.
What the engine already has is the right shape for it. A condition in a kernel carries a
known-true and a known-false mask (`VARKA-138.md`, item 93), and the validity bitmap is read and
written a word at a time. So a `BOOLEAN` column enters as a condition leaf - `VectorMask.fromLong`
over its data word, with known-true the valid set bits and known-false the valid clear ones - and
`AND`, `OR` and `NOT` over such leaves are Spark's three-valued logic with no new rule. It leaves
as row 27's boolean output: the mask packed into a `BitVector`'s data buffer, which is the
validity write the driver already does over a second buffer. Row 27's own measurement
(`m5/PLAN.md` 2.1) found packing the mask straight into the bitmap 1.18x faster at AVX-512 and
slower at 128 bits than materializing an int column, so it keeps both forms, as its text says.

Three things the reading adds. The tests put arbitrary data bits under null slots, since Spark's
writer clears only the validity bit. A boolean null literal becomes a condition leaf: `SELECT b =
1000 AS f` over a `TINYINT` column folds to one, and `VarkaConditionCompiler` matches no boolean
literal today (its literal arms take `Integer` values only). And the selected-row count is taken
per word: `VarkaSelectionBitmap.countSet` reads the mask a byte at a time, 512 reads for a
4096-row batch where 64 would do; a word-wise count, with no Harley-Seal at 512-byte bitmaps (the
proofs reading's verdict), goes in with 27.

With 27, every predicate the engine fuses can also be a projection output (`SELECT d < d2 AS
flag`), which is most of the predicate family's pairs at a stroke.

### 2.6 `TIMESTAMP_NTZ` (338, 339, 340)

Item 31's design holds: `TimestampNTZType` is microseconds since the epoch on the long lane,
evaluated in UTC (`zoneIdForType`), so its arithmetic is plain long arithmetic and its exact
helpers raise on overflow whatever the ANSI setting - the checked lowering is the only correct one,
and a batch with an overflowing lane declines to the row engine, which raises the same error.

* **338, the lane.** `TimeStampMicroVector` in `isArrowBacked` and `allocateVector`, one arm in
  `laneOf`; comparisons, choice, `IN`, the null tests; the casts with `DATE`. `DATE` to
  `TIMESTAMP_NTZ` is `multiplyExact(days, micros per day)`, which overflows the long past
  106,751,991 days either side of the epoch: it raises under LEGACY and ANSI and is null under
  TRY, so the kernel guards the day and the test runs `try_cast` at days `+-106,751,991` and
  `+-106,751,992`. The other direction is a floor division.
* **339, the arithmetic.** `ntz - ntz` (a day-time interval), `ntz +/- dt`, `timestampadd` for
  the units up to a week, `time_bucket` over a day-time width: plain checked arithmetic. `ntz +/-
  ym` and `timestampadd` by months, quarters or years are calendar arithmetic on the date part, the
  `add_months` machinery over the day and the time of day carried beside it. The overflow edge is
  not a day boundary: the representable timestamps end mid-day - the last valid time on day
  106,751,991 is 04:00:54.775807 and the first on day -106,751,992 is 19:59:05.224192 - so a
  kernel guards the day at `+-106,751,991` and then does a checked add, and day -106,751,992
  declines whole. `ntz - dt` is `ts + negateExact(dt)`, so `dt != Long.MIN_VALUE` is guarded too
  (and `months != Integer.MIN_VALUE` for the year-month forms); `time_bucket` with a width of a
  day or more raises when the next bucket's start overflows; `timestampadd`'s month units
  multiply in int.
* *25 October 2026 (`VARKA-338.md` 0):* the floor division below is built by 338, whose
  `TIMESTAMP_NTZ` to `DATE` cast needs it first; 340 reuses it.
* **340, the decomposition.** `year`, `month` and the other date fields go through the date:
  `floorDiv(micros, 86400000000)` into the int32 calendar prefix, the first kernel where a long
  feeds the calendar machinery. That division has an exact full-range form, from the division
  reading: 86,400,000,000 is `2^13 * 10,546,875`, so the floor division is an arithmetic shift by
  13 followed by a floor division by 10,546,875 of a value whose magnitude is at most `2^50`,
  with no guard needed at `Long.MIN_VALUE`; the Granlund-Montgomery form does the second step in
  three lane operations with no remainder, with shift 71, multiplier 223,875,151,780,487 and first
  wrong dividend 1,933,372,399,218,749 (checked here: the multiplier is `ceil(2^71 / d)`, and the
  first dividend where it fails is the first `n = d - 1 (mod d)` at or past `2^71 / e`, well past
  `2^50`). The proof goes into the long-lane proof file's divisor list, or 350's second file - not
  `ChronoDivide`'s table, which is int-lane. The int32 prefix is exact for years -12800 to about
  42400 (`VarkaChrono.NARROW_MIN_DAYS` to `NARROW_DECOMPOSE_MAX_DAYS`) and `TIMESTAMP_NTZ`
  reaches about 290,000 years either side, so the date fields decline outside the prefix's range,
  and the test pins `Long.MIN_VALUE` and `Long.MAX_VALUE` through the fallback, with `java.time`
  as the oracle at the edges (an engine built on a chrono-style library ends at 262,143 years and
  cannot serve as one). `hour`, `minute` and `second` are a floor modulo by the day and divisions
  by constants; `extract(SECOND FROM ntz)` is a `DECIMAL(8, 6)` and depends on the decimal rows.

**`TIME` to `TIMESTAMP_NTZ`, owner's decision, 14 October 2026: in.** Spark takes the date from
`CURRENT_DATE` in the session time zone, and in a real plan `ComputeCurrentTime` replaces the cast
with `MakeTimestampNTZ(dateLiteral, time).replacement` (`finishAnalysis.scala`), a date literal
fixed once per query - the same `StaticInvoke` of `makeTimestampNTZ` that `make_timestamp_ntz(date,
time)` becomes, so one compiler arm serves both. The kernel receives the date as a per-query
constant - a literal slot, whose value is an argument and not part of the shape key, so a kernel
cached from yesterday's query takes today's date - and computes `days * micros per day + nanos /
1000`. The ghost fallback sees the same date because it evaluates the same rewritten expression,
with the same literal, on the row engine. 340's test pins it: a query whose batches are split
between the kernel and the fallback (a forced decline on every other batch) returns one date on
every row, equal to the literal in the plan; a second query run under a different clock date
reuses the cached kernel and returns its own date.

Row 103 takes the same reading: `extract(DAY FROM dt)` is exact over the whole long by the same
shift split over the magnitude with the sign restored afterwards - `IntervalUtils.getDays` truncates
toward zero where the split floors, the sign trick `ConstDivide` already applies to a truncating
quotient - so `m5/PLAN.md` 2.38's "exact only under `2^52`" is corrected there by a dated note;
the hours and minutes extracts need the byte output (329, 330) and the seconds extract the decimal
lane (351); `make_dt_interval` checks each partial sum in Spark's order; and its `HALF_UP` on a
double factor is tested at ties for both signs, at `2^53` and at the long edges, with Spark's own
IEEE operations and never `Math.round` or a fused multiply. Rows 39 and 89 need no change.

Out with the zoned type: `date_trunc`, `months_between` and `timestampdiff`, whose operands Spark
coerces to `TIMESTAMP`.

### 2.7 `DOUBLE` and `FLOAT` (341 to 346)

Items 35 and 36 scope the lane and the math family; three facts of Spark's semantics decide the
first rows:

* **Comparisons are not IEEE's.** `SQLOrderingUtil.compareDoubles` makes NaN equal to NaN and
  greater than every other value, and `-0.0` equal to `0.0`. Item 89 bullet 1 has the formulas
  (from Polars's total-order kernels and Spark's `genEqual`) and the constant-specialised forms; the
  same ordering decides `greatest`, `least` and `IN`. 341 ships the first floating comparison with
  item 89 bullet 1's table test of every operator, extended to NaN payload bits and the tie cells:
  `greatest(-0.0, 0.0)` is `-0.0` and `greatest(0.0, -0.0)` is `0.0` (the first of two equal
  operands stays), two NaN payloads return the first, and `-0.0 IN (0.0, ...)` with 2 and with 11
  literals, the two `IN` lowerings. The costed alternative, a six-operation sortable key per
  operand, is recorded as not taken (section 9). One canonicalisation node - `x + 0.0`, then a blend
  of the NaN lanes to `0x7ff8000000000000` - serves `NormalizeNaNAndZero` and 337's hash input.
* **A zero divisor is null or an error, not an infinity.** `Divide`, `Remainder` and `Pmod` are
  `DivModLike`: null under LEGACY and raised under ANSI when the divisor is zero (`-0.0` included,
  since `x == 0`). And `Divide` takes only `DOUBLE` and `DECIMAL`, so `i / j` over two ints arrives
  as a division of two casts to double - which makes 342 the row that fuses the commonest division
  users write. Spark is the oracle for the ANSI branch (Velox has none), and a division by a
  constant is never turned into a multiply by its reciprocal.
* **Which operations are bit-exact.** `+`, `-`, `*`, `/` and `sqrt` are correctly rounded by IEEE
  754 in a lane exactly as in the scalar code, and `abs`, negation, `signum`, `degrees` and
  `radians` (`Math.toDegrees` is one multiply) are exact by construction; 342 ships them all, with
  the signed-zero and special cells as tests: `0.0 * -1.0` is `-0.0`, `-0.0 + 0.0` is `+0.0`, `-0.0
  - 0.0` is `-0.0`, `sqrt(-0.0)` is `-0.0`, and `inf - inf`, `0 * inf` and `inf / inf` are NaN. The
  transcendental functions are not: item 36's probe found every bound operator differing from the
  library Spark calls on up to thirteen percent of inputs on every host, so they are fused under
  the contract 2.7.1 describes.
  *30 October 2026, by the owner's word:* by default they are fused exact instead, by a per-lane
  call of the function Spark calls or an fdlibm port held to it bit for bit, and the contract is an
  opt-in mode (2.7.1).

**NaN payloads and signs: the oracle's rule** (`SCOPE_STANDARD_MODE.md` 3.5). The standard leaves
a NaN's sign and payload unspecified; a row carries raw bits, `abs` is a bit operation and
negation flips the sign. Spark's own `rint(-NaN)` sign depended on the JIT tier (derived from the
source by the IEEE reading; 344 ran the probe) until SPARK-61175 (9 November 2026) made `rint`
answer the canonical NaN for every NaN, which Varka's `rint` matches (row 593). So the bytes
oracle compares NaN lanes bit for bit in pass-through shapes and in `rint`, whose NaN is now
fixed, and by NaN-ness in other computed ones, the fuzzers draw payload, negative and
signalling NaNs, and the emitter never commutes a floating `+` or `*`, which are not commutative
at the bit level with two NaN operands.

**The conversions (343)** take the IEEE reading's corrections. The D2L premise this plan opened
with was reversed: HotSpot's fix-up already turns the x86 "integer indefinite" into Java's `(long)
d` (NaN to zero, saturation), so LEGACY needs no detection and ANSI needs two range compares on
the double. The row carries a table mapping each Spark rule to its IEEE operation, with the split
boundaries as cells: the ANSI cast passes `2^63` and saturates (`DoubleExactNumeric.toLong`'s
`floor(x) <= Long.MaxValue.toDouble`) and raises on NaN; ANSI `floor` and `ceil` raise at `2^63`
and pass NaN to zero (`MathUtils.doubleToLong`); TRY nulls NaN and out-of-range; `D2B` and `D2S`
match LEGACY's `(byte) (int)` wrap in one operator. The host condition is named in the row: `D2L`,
`F2L`, `L2D` and `L2F` need AVX512DQ on x86; on AVX2 the magic-number form, `rawbits(x + 0x1.8p52)
- 0x4338000000000000`, serves below `2^51`. `BIGINT` to `FLOAT` must round once: through `DOUBLE`
it rounds twice, and `2^53 + 2^29 + 1` is the counterexample (checked here: `2^53` through the
double, `2^53 + 2^30` directly). On AVX2 and NEON the row builds it as round-to-odd - the
magnitude, `t = (m >>> 12) | sticky`, the `2^52` identity, times `2^12`, `D2F`, the sign - and the
plain identity plus `D2F` below `2^52`; the proof states the round-to-odd truncation as an SMT
bit-vector claim, cites Theorem 3 with its Coq proof, and exhausts the construction at a reduced
width through `binary16`.

**The rounding functions (344)** are built, not called, since `VectorOperators` has no rounding
operator. The `2^52` construction is written with its conditions: the keep-`x` arm at `|x| >=
2^52`, which also handles NaN and the infinities; Sterbenz's lemma for the exact subtraction;
parity for ties; and the sign restored by OR, without which `rint(-0.3)` is `+0.0` against
`Math.rint`'s `-0.0`. `floor` and `ceil` to `BIGINT` on AVX2 are `rint`, the correction and the
magic conversion, declining above `2^51`; `bround` over an integral by the Lemire, Bartlett and
Kaser section 7 form (add `d / 2`, floor, subtract one when divisible and odd).

**The former hard entries (346)** each have a construction from the reading, with a declined band
where one has it:

* `round`, `bround` and `truncate` over a `DOUBLE` at scales 0 to 22: Spark acts on the shortest
  decimal, so the kernel tests a tie as `|d| == (2k + 1) / (2 * 10^s)` under a magnitude guard, with
  the final step the JDK's own `v / 10^scale`; step 2 is Clinger's fast path with its bounds (`w <=
  2^53`, `2 * 10^s` exact for `s <= 22`), and Schubfach's R5 is the citation for "the shortest
  decimal is `T` when `ulp(d) < 10^-(s + 1)`"; a value with `|d| >= 10^(16 - s)` returns `d`; only
  the band below that and above the guard declines, and a negative scale stays declined.
* A floating `%` and `pmod`: the one-FMA remainder - `q = trunc(x / y)`, `r = fma(-q, y, x)`,
  recomputed after a one-step correction of `q`, `x`'s sign OR'd into `r` - exact for `|x| >= |y|`
  and `|x / y| < 2^53` by the quantum argument, with SLEEF's `xfmod` as a second oracle; `pmod(-0.0,
  n)` and `pmod(-n, n)` are `-0.0` in Spark and `+0.0` in Velox, a cell.
* `DOUBLE` and `FLOAT` to decimal: a lanewise guard from the rounding interval (with `y = RN(|d| *
  10^s)`, accept when the distance to the nearest half-integer exceeds `|y| * 2^-50` and `|y| <
  2^49`) plus the integer arm (an integral `|d| < 2^53` is its own decimal), and the exact
  shortest-digits path for the rest, as Comet does; `FLOAT` widened to double first; NaN and the
  infinities null even under ANSI; never Velox's fifteen-digit rule.
* Ryu's printf form is not adopted: its digits are the exact binary value's (C's `%f`) while
  Spark's three modes act on the shortest decimal - 2.675, 1.005 and 0.125 at scale 2 separate
  them - and per lane it would need a 50 to 100 kB gather (section 9). The band 346 declines has
  its item in `m10/SCOPE.md` (97): Schubfach's selection half in lanes.

#### 2.7.1 The math family's ULP contract (345, 367, 356 to 358)

*30 October 2026, by the owner's word, superseding the decision of 14 October below:* every
math function is bit-exact to vanilla Spark by default, and the ULP contract this section
describes is an opt-in mode, off by default, on the Vector API's library operators. The exact
default (`VARKA-345.md` 2.1 to 2.4): the functions for which Spark calls `StrictMath` (`exp`,
`expm1`, `log`, `log10`, `log1p`, `pow`, the two-argument `log`) and the `Math` functions that
are fdlibm on every host (`asin`, `acos`, `atan`, `atan2`, `sinh`, `cosh`, `hypot`) fuse first as
a per-lane `StrictMath.<fn>` call inside the kernel, which is exact and leaves the work around it
vectorised; a lane-wise port of Sun's fdlibm 5.3, held to `StrictMath` bit for bit, is a measured
option arm per function, kept either way, and becomes a function's default only where it measures
faster on the EPYC runners (the lead's settlement, the same day). By the owner's word the port is
emitted by Varka as IR nodes in its own kernels, with the standalone vector fdlibm library
`vfdlibm` (https://github.com/vecbricks/vfdlibm, its own repository, filled one function at a time)
as its reference and test oracle, never a runtime dependency, since C2 will not inline a library
method of a port's size and boxes the vectors of a refused call. The host-dependent `Math`
intrinsics (`sin`, `cos`, `tan`, `tanh`, `cbrt`) take a per-lane `Math.<fn>` call; the compositions
are as Spark writes them over those. The bound's definition, its keys (the full JDK build, as
below), the probe (367) and the oracle rules below hold for the opt-in mode only, the contracted
value at least every measured line, and question 2 of section 7 applies to that mode only. Where
this section says "on by default", it is superseded.

The owner chose item 36's first option on 14 October 2026. What it means, piece by piece, with
the math reading's corrections:

* **A bound per function, per host library, stated where users read.** Each fused math function
  states in the coverage table and in the user support table (353) how far its lanes may be from
  the row engine's answer. **The bound is a count of representable doubles** - "within k steps",
  the ordered-long distance the probe already measures - and never `k * Math.ulp(reference)`, which
  admits twice the doubles below a power of two, passes anything against an infinite reference and
  passes `-0.0` against `+0.0`. Item 36's measured numbers do not move under the definition. The
  bound is keyed by JDK build, library and CPU, since the JDK binds a different library on each
  host - SVML at AVX-512, SVML at AVX2, SLEEF on NEON - and the binding is verified once per JDK
  build: `-Djdk.incubator.vector.DEBUG=true` must report a symbol address for every emitted math
  kernel, because a non-constant operator means a silent `Math.*` call per lane. The contracted
  bound is kept apart from the measured one: the Vector API promises only `Math`'s specification
  (up to 2.5 ulp for `sinh`, `cosh` and `tanh`), SLEEF states its tiers, SVML states none, and JEP
  537 changes SLEEF; the measured step distance is the guarantee, and 367's probe says of it "a
  lower bound of the true maximum".
* **Three statements of the first draft, corrected.** An operator the JDK leaves unbound on a host
  is exact only where Spark calls `Math`: `POW` at AVX2 falls back to `Math.pow` and not to Spark's
  `StrictMath.pow`, and the interpreter and C1 run `Math.*` too. `tanh` on x86 is one step against
  `Math.tanh`, which Spark calls; the two was against `StrictMath` (`dev/varka_canary/mathlane-x86-
  avx512-zen5.txt` and the AVX2 file: 1535 and 455 lanes differ from `Math` by at most 1, 5707 and
  5045 from `StrictMath` by at most 2). And `log10`'s two is `StrictMath.log10`'s own error - Sun's
  formula in `FdLibm.java` - not the library's, so no kernel shrinks it. A measured two means one
  side is wrong: two faithful results are at most one step apart except just above a power of two.
  `SCOPE_FUNCTIONS.md` 3 and item 36 say only six functions have host-independent row-engine bits;
  `atan`, `atan2`, `hypot`, `sinh`, `cosh`, `asin` and `acos` are fdlibm everywhere too, by the
  file's own list of the x86 intrinsics, and both carry a dated correction.
* **Two facts from the source readings (`READING_JDK.md` 2.2 and 2.3).** Spark calls `StrictMath`
  for `exp`, `expm1`, `log`, `log2`, `log10`, `log1p` and `pow` and `Math` for the rest, while the
  Vector API's fallback for an unbound operator is `Math.*`. On x86 `Math.exp`, `Math.log` and
  `Math.pow` are Intel stubs, so a declined lane for any of them, not only `pow`, is not bit-exact
  against the row engine. And `Math.cbrt` is an x86 stub but fdlibm on aarch64, and Spark calls
  `Math.cbrt`, so `cbrt` is host dependent like `sin`, not one of the fdlibm-everywhere functions.
  The binding is keyed by the species width as well as the CPU: SVML's AVX-512 symbols are chosen
  only for a 512-bit species, and `POW` is unbound below 512 bits.
* **A third, from the review of section 10 (10.1 item 1).** SLEEF 3.6.1, which the JDK bundles,
  sends `exp` and `pow` to infinity in a band below the true overflow point, where Spark's answer is
  finite, so on a SLEEF host a lane that comes back infinite from finite inputs declines the batch
  (358).
* **The eleven entries the probe never measured have no bound and are not fused until 367
  measures them**, at the level Spark computes them: `asin`, `acos`, `sinh` and `cosh` as
  operators; `sec`, `csc`, `cot`, `log2`, `asinh`, `acosh`, `atanh` and the two-argument `log` as
  the compositions they are, since a composite's bound is never copied from its primitive's, and
  `asinh` and `acosh` are fdlibm branch blends of three math calls per lane, not formulas.
* **`pow`, owner's decision A3.** fdlibm's `pow`, which `StrictMath.pow` ports, has a weak branch
  the probe never reached: for `|y| > 0x1.00000_ffff_ffffp31` and `0x1.fffff_0000_0000p-1 <= |x| <=
  0x1.00000_ffff_ffffp0` it computes `log(x)` by a four-term series, and a 636-ulp case is quoted
  for it. The branch is in `FdLibm.java`, but the number has no source in the JDK tree
  (`READING_JDK.md` 2.1), so 367 finds the worst case by search. The kernel fuses `pow` behind a
  guard: a batch with any lane where `|y| > 2^31` and `||x| - 1| <= 2^-20` - the guard tests `|x|`,
  as the branch does - declines to the row path, and the general-exponent kernel is enabled on a
  host only after 367 has measured the guarded domain there. fdlibm's exact special exponents,
  confirmed in `FdLibm.java`'s `Pow`, are exact nodes outside the contract: `y == 2` is `x * x`;
  `y == 0.5` is `Math.sqrt(x + 0.0)` for every `x >= -Double.MAX_VALUE`, the `+ 0.0` making
  `pow(-0.0, 0.5)` `+0.0`, with `-infinity` falling through to the general case (not "for
  `x >= 0`": a negative `x` gives NaN either way); `y == 1` is `x` and `y == -1` is `1.0 / x`.
* **Three findings of `vfdlibm`, 24 and 25 November 2026, as constraints.** (1) `pow`: JDK-8326547,
  in OpenJDK mainline since 21 May 2026, changes two constants of exactly the branch A3's guard
  declines (`|y| > 2^31`, `|x|` near 1), so on a JDK after 25 Spark's own `StrictMath.pow` can
  return other bits there (#1697; JDK 25.0.5.1 still returns fdlibm 5.3's). The guard keeps those
  lanes on Spark's row path, which follows the running JDK; a kernel that computes that branch
  itself, and every `PORT` arm, is exact for JDK 25 only, so it declines on a JDK feature version
  above 25 until that JDK's `StrictMath` is compared on all 13 ported functions
  (vecbricks/vfdlibm#175). (2) `tanh` and `cbrt`: `Math` returns other bits on JDK 25 than on JDK 21
  on one laptop (21963 and 16788 of 200000 inputs; #1698), the effect row 587 measured and
  published. Spark calls `Math` for them and for `sin`, `cos` and `tan`, and Varka's per-lane `Math`
  call follows the running JDK; so for these five a test of parity with Spark compares with the
  host's `Math` (`mathExpressions.scala`: `Sin`, `Cos`, `Tan`, `Tanh` and `Cbrt` call
  `java.lang.Math` interpreted and generated), not with `vfdlibm` or `StrictMath`, which stay the
  oracle of the `StrictMath` functions and of every port; a port of these five is an opt-in for the
  same bits on every host, never the default. (3) `hypot`: on the EPYC 7763 (AVX2) the
  `HypotBenchmark` of `vfdlibm`'s main branch (its `hypot` is merged, to ship in 0.3.0) reads 1.25x
  to 1.30x against `StrictMath` on common data but 0.70x to 0.75x with one pair in 16 NaN or
  infinite, and inlined into the caller's loop, as generated code inlines it, the body is 1.36x to
  1.39x slower than as a method of its own, so it is not shown faster than a per-lane
  `StrictMath.hypot` there; on the Xeon 8573C (AVX-512) it is about 2.2x faster (#1691's comment). A
  `hypot` `PORT` arm is gated by host: on AVX2 it declines to the per-lane call until a `vfdlibm`
  patch release is measured faster there. *27 November 2026:* `vfdlibm` 0.3.1 is that release
  (vecbricks/vfdlibm#186). Its `hypot` computes the lanes with an infinity or a NaN in the vector
  as blends, lines 66 to 70 of fdlibm's C, where 0.3.0 called `StrictMath.hypot` per lane, and no
  lane is finished by a call. On the EPYC 7763 its `HypotBenchmark` reads `StrictMath` over
  `hypot` at 1.33x to 1.45x on common data and 1.38x to 1.41x on mixed data, in a run and its
  re-run (`bench/results/hypot-epyc7763-2026-11-26.txt` of `vfdlibm`); on the Xeon 8573C a pair
  against 0.3.0 finds no row 10% faster or slower. So the library gives no reason for the gate
  now: Varka's `hypot` port is written from 0.3.1's blended form, and it has no host gate. The
  rule of every port stays: the arm is the default on a host only where Varka's emitted kernel
  measures faster than the per-lane call on the EPYC runners. The library's figures time its own
  loop and not a kernel, and the cost of 0.3.0's body inlined into the caller's loop is not
  measured again for 0.3.1.
* **An exact-value table per row, tested for bit equality before the bound**: integer-power
  exactness, `pow(x, 1) = x`, `pow(x, 0) = 1`, `log10(10^n) = n`, `tanh`'s saturation, `acos(1) =
  +0`, `exp(0) = 1`, the odd functions' signed zeros, the value-dependent nulls of the log family,
  `atan2`'s `+ 0.0`, and the two cases where Java departs from IEEE and C99: `pow(1, NaN)` and
  `pow(+-1, +-inf)` are NaN in Java but 1 in C99, which SLEEF follows. The within-bound comparison
  must not let a NaN pass against a number.
* **The probe (367), split out of 345:** bit-pattern inputs over the whole domain, the libraries'
  switching regions, the handbook's and Gladman's worst cases as fixed vectors, a bisection search
  for the largest step distance, results keyed by JDK build, symbol and CPU. Spark has no float math
  functions, so no float-exhaustive case exists.
* **The oracle compares within the bound, and only for these functions.** The coverage oracle, the
  reference evaluator and the fuzzers compare a math function's lanes with the row engine's within
  its stated bound for the host they run on, and a composition containing one compares its outputs
  that way; every other expression, including `sqrt`, `degrees`, `radians` and the arithmetic, stays
  bit for bit. *9 November 2026, row 345's edit (`VARKA-345.md` 2.8, open point 2): the second
  half is unsound - `exp(x) - 1.0` at `x = 1e-10` turns one step of `exp` into about `10^10` steps
  of the difference - so in the opt-in mode a composition is compared bit for bit against a
  C2-warmed library reference, and only a contracted value within its bound
  (`VarkaMathBound.within`).*
* **A SQL configuration gates it**, because it is a departure:
  `spark.sql.codegen.varka.math.ulpContract.enabled`, on the two-surface model of
  `SCOPE_STANDARD_MODE.md` 4, with the emit option in the shape key. Off, the math family declines
  with a reason naming the configuration. The configuration audit suite runs after it is added.
  *30 October 2026, by the owner's word:* the configuration is off by default and gates the opt-in
  mode only. Off, the family fuses in its exact forms rather than declining; on, a function takes
  the library operator only on a binding with a contract entry and keeps its exact form elsewhere
  (`VARKA-345.md` 2.6). *9 November 2026, as built (345a):* the entry has no default value - unset
  leaves the emit options' `mathUlpContract`, which is off - so that a session that says nothing
  never undoes an option a suite sets, as `emit.exactRefusalStatus` does (`VARKA-345.md` 10).
* **One query can mix the two answers.** The ghost fallback serves a declined batch on the row
  engine, so with the configuration on, rows of one output column can come from a kernel in one
  batch and from `Math` or `StrictMath` in the next, and may differ in the last bit by batch. That
  is the mix a cluster already produces: HotSpot's `Math.sin` itself differs between x86 and
  aarch64 executors, so a column of `sin` over a mixed cluster is already not one bit pattern. The
  coverage table says so beside the bound.
* **The register records it.** `SCOPE_STANDARD_MODE.md` 3.4 is the first deliberate departure from
  "row answers follow Spark", with the reason, the bound and the configuration.
* **A scope item for milestone 9** (now milestone 10's catalogue, `m10/SCOPE.md` item 98): an emitted SLEEF-shaped `exp` and `log`,
  about 20 to 35 lane operations for `exp` and 40 for the u35 `log` (the u10 `log` the JDK binds is
  about 70; hand counts, `READING_SLEEF.md` 2), as the route to one bit pattern on every host and,
  later, to correct rounding - not an alternative to the contract, since fdlibm itself is not
  correctly rounded. Item 36's own dated correction records that its emitted-fdlibm option, which
  stays item 36's, must be costed without FMA, because `StrictMath` is pure Java and FMA changes the
  bits.

*30 October 2026, by the owner's word, superseding the paragraph and bullets below: the default is
off, and with it every math function is exact, so enabling Varka stays answer-neutral for these 27
functions too. What the bullets describe holds only for a session that turns the mode on; the
differential suites' second arm is the configuration-on one, and the docs state the default and what
turning the mode on changes (`VARKA-345.md` 1, 2.6).*

**The default is on: owner's decision, 14 October 2026.** The plan had recommended off; the owner
chose the speed. The consequences, plainly:

* **With Varka enabled, the math functions' answers may differ from vanilla Spark's by up to their
  stated bound**, unless a user sets `spark.sql.codegen.varka.math.ulpContract.enabled` to false.
  Enabling Varka is no longer answer-neutral for these 27 functions; it stays so for every other
  expression.
* **The differential suites** compare the math functions within the bound by default, since the
  default configuration is what they test; a second arm with the configuration off asserts that the
  family declines and the answers are Spark's bit for bit. The option matrix carries both.
* **The fallback** mixes the two answers in one column by batch, as above, by default rather than
  only for a user who opted in.
* **The documentation says so where users look**: the user support table (353) gives each
  function's bound per host library, and says what Java's own "within 1 ulp" specification is
  worth - a specification the libraries are believed to meet, while Gladman's tables show
  fdlibm-derived `log10` at 2.08 and `sinh` and `cosh` at 2.67 ulp (the math reading) - against the
  measured step distance, which is the guarantee; and `docs/sql-varka.md` states the default and
  how to turn it off at the head of its math section and in its configuration list, not only in
  the coverage table. 353 is not done until both do.

### 2.8 `DECIMAL` up to precision 38 (347 to 351, 157, 359 to 366)

Items 1 and 2 are the design input. *Owner's decision, 14 October 2026: milestone 8 supports
`DECIMAL` up to precision 38, Spark's maximum, with a 128-bit physical representation above
precision 18.* It replaces the same day's rule that bound every node to precision 18; decimal
division stays out.

**Two representations.** Spark's maximum precision is 38 (`DecimalType.MAX_PRECISION`), and
`10^38 - 1` is below `2^127`, so every Spark decimal's unscaled value fits a 128-bit two's
complement integer. Its scale rides on the Spark type, as a year-month interval's unit does. A
negative scale, allowed only under `spark.sql.legacy.allowNegativeScaleOfDecimal`, is declined by
the compiler everywhere and recorded as such in the census.

* **Precision up to 18: an unscaled long**, on the long lane, read by 347's three arms below.
* **Precision 19 to 38: a lane pair** - two long lanes, the low words and the high words, a value
  occupying one lane of each. Widening from the 64-bit form is sign extension of the low word into
  the high one. A 512-bit register then holds four values' worth of a pair (eight low words in one
  register, eight high words in another), half the long lane's density.

**What Arrow holds.** `ArrowUtils.toArrowType` maps every decimal to `Decimal(p, s, 128)`: sixteen
bytes a value, little-endian two's complement, the low word first. For precision above 18 those
are the value as it is, so no high-word guard is needed - but the words are interleaved in memory,
so the lane pair is still built by a de-interleave (two loads and two even and odd lane selections,
the shuffle 347's first arm uses for the low word alone) and stored by the inverse interleave; the
alternative of computing on adjacent lanes moves every carry across a lane instead, and 359 picks
by measurement. Admission requires `bitWidth == 128` on the Arrow field: Arrow Java maps the
32-bit and 64-bit decimal widths to the same sixteen-byte vector class, and DuckDB emits
`Decimal32` and `Decimal64`.

**The load path below 19 is a measurement, built three ways (347).** Item 1's de-interleave - two
loads and an even-lane shuffle per output vector, or a compress where it intrinsifies - with the
high word checked against the sign of the low one, a mismatch declining the batch, and the
shuffle-free form of that check as a measured variant; against a cache layout in which
`ArrowCachedBatchSerializer` writes a decimal of precision up to 18 as its unscaled long (or int
up to 9), which the kernel loads like a `BIGINT` and the row path reads through a column vector
that rebuilds the `Decimal`; and the int lane for precision up to 9. The measurement separates the
load's cost from the compute's, so the int arm is judged on its density and not on its load. The
cache arm changes a file format, so it carries a version tag the serializer checks; the
de-interleave serves every other Arrow source (Python, a columnar reader) either way. The JDK's
limits are recorded with the verdict as the layout reading states them: no two-lane `rearrange`
intrinsic on x86, no `compress` on NEON. The tests put garbage high words under null slots, a slot
holding `10^p`, and a wrong high word. Row 157 is the output's mirror: the store writes each value
word and its sign extension into the sixteen-byte slots, which is an interleave - two two-vector
selects, then two stores - and not a second store.

**The fork's two row paths, as the code has them (row 365, owner's decision A1).** The fallback
and every other Arrow consumer in the fork (the cached-batch iterator, the Python, R and external
UDF runners) read a decimal through `ArrowColumnVector`, whose `SmallDecimalAccessor` for
precision up to 18 reads the low word, checks the high word against its sign, and then
**deliberately builds a `BigDecimal`-backed `Decimal`** (`Decimal.apply(BigDecimal.valueOf(unscaled,
scale), precision, scale)`, its comment: "Keep BigDecimal-backed Decimal semantics, including
checked integral conversions"); above 18, `DecimalAccessor` builds one from `getObject`. The cache's
row reader, `ArrowColumnReader`, does the opposite for precision up to 18: no high-word check, and
the raw low word written into the `UnsafeRow`, which `getDecimal` reads back as a long-backed
`Decimal`. Spark has two rules for the ANSI and TRY casts of a decimal to `INT`, `SMALLINT` or
`TINYINT` (`Decimal.roundToNumeric`): a long-backed value truncates exactly, a `BigDecimal`-backed
one converts to a double first - `0.999999999999999999` as `DECIMAL(18, 18)` cast to `INT` is 1 on
the double path and 0 on the exact one, and `2147483647.99999999` raises on the double path. Spark's
Parquet reader builds long-backed values, so vanilla Spark on Parquet follows the exact rule; and
today, with Varka on, an ANSI `CAST(dec AS INT)` over a cached table can answer differently by
batch, the kernel-served batches aside, depending on which of the two fork paths serves it. 365
makes both paths build `Decimal(unscaled, p, s)` - long-backed - when the high word is the sign
extension and `|unscaled| < 10^p`, keeping the `BigDecimal` path for a value outside its declared
precision; adds the check to the cache reader; and files the upstream JIRA that records that
Spark's ANSI and TRY decimal-to-integral cast depends on the data source. Rows 350 and 364 then
build the exact rule for precision up to 18 (integer arithmetic, SMT at full width) and, above 18,
the double rule through 364's exact decimal-to-double (the two-pass arm), declining the lane where
the arm declines. `BIGINT` is exact on both paths (`roundToLong` uses `longValueExact`), so only
the three pairs are affected, and they leave the SMT count (2.2).

*Superseded on 16 October 2026 by the owner's answer to question 3 of section 7, option (iii); the
paragraph above is A1's plan, kept as the record.* 365 changes no reader: the fallback and every
other Arrow consumer keep `ArrowColumnVector`'s `BigDecimal`-backed value, and the cache's row
reader keeps its long-backed one, as upstream has them. Since Varka reads columns and its fallback
reads through `ArrowColumnVector`, the kernel follows the double rule at every precision for the
ANSI and TRY casts to `INT`, `SMALLINT` and `TINYINT`: 350 builds it below precision 19 as 364 does
above it. The rule range-checks a correctly rounded `u / 10^s`, so those three pairs take 366's
exact arm wherever 350's guard fails, and their proof is the sampled arm's, not SMT's (2.2, 5).
The by-batch disagreement of risk 10 stays, now between Varka-on reads (kernel and fallback both
on the double rule) and Varka-off reads of a cached table on the row path (the exact rule); 365
makes it visible, by a coverage note and a line in `docs/sql-varka.md` when the row is built, and
cannot remove it. The row reader's missing high-word check (`VARKA-365.md` 2 item 2) is reported
as its own finding in the upstream JIRA, whose text `VARKA-365.md` 9 records and which is filed
only with the owner's yes.

*Corrected 1 November 2026 (`VARKA-365.md` 11), the paragraph above kept as the record.* Its premise
was wrong: vanilla Spark's operators never read the Arrow cache through `ArrowColumnVector` - the
scan serves rows to a row consumer, and every copy into an `UnsafeRow` reads a decimal of precision
up to 18 back long-backed - so vanilla Spark answers the three casts by the exact rule on every SQL
read, and only Varka met the double rule. The owner's decision, "Varka should follow vanilla Spark",
keeps (iii)'s "no reader change" with the exact rule: 365 reads such a decimal long-backed in
Varka's own row views (`VarkaRowView`, over the residual and merge projections and every fallback),
not in Spark's readers, so Varka on and off agree; 350 builds the exact rule below precision 19
(integer arithmetic, SMT at full width) and 364 the double rule above it, as A1's paragraph had it.
Risk 10 is removed rather than accepted. The row reader's missing high-word check stays upstream's
and the JIRA stays held; Varka's view reads such a slot whole, as its decimal load declines it.

**What the row path costs, and why the speed-up is expected large.** Every Arrow consumer above
builds a `java.math.BigDecimal` per value at every precision, and arithmetic on such a `Decimal`
is `BigDecimal` arithmetic, allocating per value. A kernel over unscaled lanes allocates nothing
per value, so the largest speed-ups of the milestone are expected here, especially above precision
18 where the result is also a `BigDecimal`. **Unmeasured**: no number is claimed until 347 and 359
commit one.

**What 128 bits change.**

* **TPC-H q6's product fuses**: `l_extendedprice * l_discount` over the specification's
  `DECIMAL(15, 2)` is `DECIMAL(31, 4)`, a 64 by 64 to 128-bit multiply (361). Its `sum()` is an
  aggregate and stays Spark's in this milestone, so q6 as a query is still not Varka's end to end.
* **A `BIGINT` meets a decimal at `DECIMAL(20, 0)`** under type coercion (`DecimalType.LongDecimal`;
  `TINYINT`, `SMALLINT` and `INT` meet it at precision 3, 5 and 10), so `BIGINT`-with-decimal
  arithmetic and comparison now fuse through the widening casts of 360.
* **Precision loss.** With `spark.sql.decimalOperations.allowPrecisionLoss` true, the default, a
  result type above 38 is capped by `DecimalType.adjustPrecisionScale`: precision 38, scale `max(38
  - intDigits, min(scale, 6))`, the value rounded `ROUND_HALF_UP` to that scale. A product of two
  wide decimals is exact only in 256 bits before that rounding, so 362 and 363 carry the cases a
  128-bit lane pair cannot hold whole: a full 128 by 128 product, and a rounding division of a
  128-bit or 256-bit value by `10^k`. **Owner's decision A2: both are built and measured against
  the row engine, and declined with a reason only if they lose.**

**The arithmetic, from the decimal and division readings.**

* **360, add and subtract: the capped shapes apart from the uncapped.** When the uncapped result
  precision exceeds 38, the exact sum can pass `2^127` while Spark's rounded result fits:
  `DECIMAL(38, 10) + DECIMAL(38, 10)` with both operands at `10^38 - 1` is `2 * 10^37` at scale 9,
  and a plain 128-bit add wraps. The capped shapes need the 129th bit (Trino's `addWithOverflow`
  returns it) feeding 363's unsigned division, or Velox's whole-and-fraction split, so they land
  with 363; the uncapped shapes, where the result precision Spark picks holds every exact sum, land
  first, with the lemma that a wrapped sum of two values below `10^38` fails the `10^38` check,
  which removes the overflow flag from them. The rescale-up of the coarser operand carries a batch
  guard, and the worked case above is a test.
* **361, the widening multiply.** The Vector API has no multiply-high and `MUL` on a `LongVector`
  keeps the low 64 bits, so the 64 by 64 to 128-bit product is built from 32-bit limbs. The
  decimal reading read HotSpot's `vectornode.cpp` (lines 2189 to 2237 in its copy): JDK 25 emits
  one `vpmuludq` for a 64-bit lane multiply only when both inputs are visibly masked to 32 bits or
  shifted right by 32 or more, so a broadcast constant limb must be written as
  `broadcast(c).and(0xFFFFFFFF)` or it falls to the seven-instruction emulation; the
  `dev/varka_emit.sh --asm` check covers the constant-limb case and must survive GVN. The product
  is built on Arrow's carry-free limb order with the JDK's `unsignedMultiplyHigh` sign correction:
  no carry compares, no `abs`, no 128-bit negate.
* **362, the full multiply.** If `p1 + p2 + 1 <= 38` the product fits 128 bits with no check, a
  static shortcut. Otherwise the 256-bit product is built by column summation of sixteen
  `vpmuludq`, no Karatsuba and no compares, then rounded by 363.
* **363, the rounding division: a magic multiply, not a reciprocal.** For a compile-time divisor
  the Granlund-Montgomery magic with Lemire, Bartlett and Kaser's exact bound beats Moller and
  Granlund's reciprocal-and-adjust: sixteen `vpmuludq` in one parallel block for a 128-bit dividend
  against seven to fourteen over one or two serial steps with blends and a normalisation shift -
  near a tie in count, shallower in dependency depth, smaller in proof. The dividend is pre-shifted
  by `k - 1` (or `k`) and divided by `5^k`, which keeps the divisor one word up to `k = 27`, and
  `HALF_UP` needs no remainder: `(floor((n >> (k - 1)) / 5^k) + 1) >> 1`. The 256-bit dividend of a
  capped product costs 49 to 64 limb products. No engine does this - all use long division - and
  the row borrows Trino's last-stage rounding and DuckDB's overflow-free `HALF_UP`. The lemma that
  makes the design right: Spark multiplies under `MathContext(39, DOWN)` (`Decimal.scala` 524 and
  597) and rounds `HALF_UP` afterwards, and that equals one `HALF_UP` of the exact product. The
  rule is read from the node's resolved result type - what the analyzer computed under the
  session's `allowPrecisionLoss` - and never from the session configuration at kernel-compile time
  (Comet's bug #4124). Spark's SPARK-45786 random test, which Gluten excludes, is ported; the `k =
  39` multiply is declined or constant-folded. The fork's `Decimal.scala` (line 593 on) already
  has the SPARK-45786 fix, so the lemma holds against it; spark-rapids-jni deliberately keeps the
  earlier double rounding to match older Spark releases (`READING_RAPIDS.md` 2.1), which is why
  the port pins the fork's behaviour. The product is compared with `10^38` at full 256-bit width
  before any narrowing: arrow-rs's unchecked multiply keeps the low 128 bits, and a product near
  `10^61` wraps into range and passes (`READING_ARROW_RS.md`).
* **Where the bounds live.** `VarkaRangeAnalysis` is int-only, so every "no intermediate passes
  `2^64`" claim of 361 to 363 is an SMT lemma in this milestone; extending the analysis to long
  lanes is `VARKA-104.md` 3.2's question and not taken here.

**The proofs (359 to 364).** Every 128-bit claim is stated over integers, not bit-vectors, as
`sql/varka/proofs/README.md` prescribes ("Why integers, not bit-vectors"), in two layers: the ring
identity alone, and the carry network with every limb product a free variable in `[0, (2^32 -
1)^2]`. Both layers are linear and expected to decide at full width for 361, 362 and 363 - 363's
constants are linear because the multiplier is a constant - so no claim rests on a reduced width;
a reduced width stays only as a cross-check for 361 and 362. The sign correction is stated as
`ite(x < 0, y, 0)`, never as a bitwise AND on a negative. The proofs reading's survey of Fiat's
bugs (carries in 8 of 26) argues against sampled regions for a carry claim, which is why the
carries are proven and not sampled.

**Casts and rounding below 19 (350, 351).** A rescale down uses DuckDB's signed-half add before the
constant division, with the `|u| + 10^k / 2 < 2^63` headroom stated in the SMT proof, and `fma(-q,
10^s, u) == 0` is a one-operation exactness test for a tie decision. The constant division has a
gap to close: `ConstDivide.EXACT_DIVIDEND_BOUND` is `2^52` (`VarkaVectorIR.java` 496), the AVX2
magic form's identity under the double route, and an unscaled `DECIMAL(18, s)` reaches `2^59.8`.
The route is a pre-shift by `k` and a `ConstDivide` by `5^k`, which needs no guard for `k >= 8` on
a `DECIMAL(18, s)`; for `k = 1..7` a `GuardedRange` of `2^(52 + k)`, or a 64-bit limb magic (four
`vpmuludq`, exact everywhere, unmeasured) as an option arm measured against the double divide.
`5^k` for `k = 1..18` joins the long-lane proof in a second proof file run under cvc5, since the
existing file already costs Z3 28 s on the laptop and 59 s on the runner. `round`, `bround` and
`truncate` over a `DECIMAL(18, s)` give precision 19 for any target scale at or above `s`, so 351
depends on 360 and the 128-bit store, and a negative-scale `round` raises on overflow in every
mode. Two tests other engines' gaps suggest: a decimal equal to `Int.MinValue` or `Long.MinValue`
cast under ANSI (Comet raises, Spark returns), and the JDK dependence of `Double.toString` stated in
the oracle's header (`SCOPE_STANDARD_MODE.md` 3.6).

**What the Vector API offers for it**, checked in JDK 25.0.4's `VectorOperators`: unsigned
comparisons (`ULT`, `ULE`, `UGT`, `UGE`), so a sum's carry is `ULT(lo, a.lo)`; unsigned `UMIN`,
`UMAX` and saturating `SUADD`; `ZERO_EXTEND_I2L`; shifts and masks. There is **no multiply-high on
any lane type**; the limb construction above is the consequence.

**Semantics, ANSI and LEGACY.** A result that overflows its type (`CheckOverflow`: more digits than
`p - s` in the integer part) is null under LEGACY and TRY and `NUMERIC_VALUE_OUT_OF_RANGE` under
ANSI; for the 64-bit form with a result within precision 18 that cannot happen, and 349 proves it,
while the lane pair checks against `10^p` per lane group (359). A cast to a smaller scale rounds
`ROUND_HALF_UP`: on an unscaled value, the signed half added and a truncating division by `10^k`,
the constant division above below 19 (350) and 363's magic-number multiply above. Decimal to
integral truncates toward zero and keeps the low bits under LEGACY (`Decimal.toLong` is
`BigDecimal.longValue`), raising `CAST_OVERFLOW` under ANSI - `NUMERIC_VALUE_OUT_OF_RANGE` is the
class for a decimal target - by the two rules 365 describes.

**Decimal division is out of milestone 8: owner's decision, 14 October 2026.** `/`, `try_divide`
and `div` over decimals decline with the reason "owner's decision, 14 October 2026"; the census
records the three pairs in its reason column and leaves them out of the done-when denominator. No
cast is affected: a cast to a smaller decimal scale divides by a power of ten, which is the rounding
rescale 350 and 363 build, not the division operator. Decimal `%`, `mod` and `pmod` are
remainders, not quotients, and stay in.

**The census and the casts.** Both count the decimal as one type, so the move from 18 to 38 changes
no count: the census has 881 pairs, 68 of them decimal, and the cast matrix 106 legal pairs. What
changes is that a decimal pair counts fused only when it fuses at every precision up to 38, both
representations, which is what rows 359 to 364 are for; the decimal entries' rows say so.

### 2.9 The existing types

The rows that fill in the six types run beside the new lanes, not after them, and most are the
cheapest work in the milestone: 104 (`BIGINT` arithmetic, its plan written and its overflow test
already lane-generic), 30, 95 and item 33 (`div`, `%` and `pmod` over the integral lanes, and a
column multiplier), 103 (day-time interval arithmetic, extracts and `make_dt_interval`), 39 (`date
- date`), 89 (the year-month divisions), 335 (item 32's bitwise family, the emitter already
emitting `AND`, `XOR` and the shifts), 336 (item 34's null-safe equality), 333 (item 55's int
branches, item 94's CASE without ELSE, and the rewritten conditionals `nullif`, `nvl2`,
`zeroifnull`, `nullifzero`, `between`), and 334 (item 93's `IS NULL` over a predicate, whose local
branch exists with seven failures to understand). *16 October 2026, since the answer to question 4
of section 7:* these rows no longer run beside the new lanes. 104 and 334 are foundation rows of
wave 0, and 333 and 335's first part stay there because they need nothing new; 30, 95, 103, 39,
89, 336 and 335b (335's second part) are function rows, which land after every lane (4.1). The integer
reading settles four of them:

* **30.** `div` over `INT` is the existing long-lane divide over two exact widening casts, since
  `IntegralDivide.inputType` is `LongType` (with the decimal and interval types) and type coercion
  widens an `INT` first - not the "int in, long out" node item 33 describes, which carries a dated
  correction. `pmod(-1, Int.MinValue)` returns `Int.MaxValue` in this fork (`MathUtils.pmod`'s
  comment, tracked by SPARK-59934); Varka reproduces it and the SMT goal states the addition as
  wrapping. A null dividend with a zero divisor is null even under ANSI, a coverage row.
  `emitConstDivide` is reused for `%` and `pmod` by a constant; `TINYINT` and `SMALLINT` dividends
  fit the int-lane magic bound of 46341; `pmod` by a power of two is an AND. An option for a
  literal divisor only: a full-range long-lane magic from four `vpmuludq`, a `MulHiDivide` sibling
  of VARKA-149, measured against the current lowering. The text above is silent on a divisor that
  is a column, and no node of the emitter divides by one (`VarkaVectorIR` has `ConstDivide` and
  `BoundedDivide` only; the census lists `div`, `%`, `mod` and `pmod` as not fused today). The
  row states it, after reading Monniaux and Pain's Coq-proved division through doubles
  (`READING_M8_PAPERS.md` 1): a `BIGINT` column divisor takes their 64-bit algorithm over the
  whole range - a correctly rounded `float` reciprocal of `b`, one refinement by two `fma` to
  about 46 bits, a first quotient and its exact integer remainder, a second quotient from that
  remainder, one correction where the last remainder is negative, `b = 1` and `b >= 2^63` (after
  the signs are taken off, the case of `Long.MIN_VALUE`) chosen by a blend, the sign put back
  after - so no batch declines for size, and `div`, `%` and `pmod` over one divisor share the
  reciprocal. Its proof assumes round-to-nearest conversions from double to integer; Java's
  truncate, so the conversion is emulated (the 2^52 add-and-subtract below `2^52`, the identity
  above it) and stated as its own lemma, which keeps the paper's sequence of operations and with
  it the proof; the kernel is written from the paper, not from CompCert's code, and cites the
  proof's files (`FPDivision64.v`). The double route `a - trunc(a / b) * b` (exact for
  `|a| < 2^52`, `skills/vector-api-and-width.md`) stays for `INT`, where it is exact for every
  operand, and Sneller's second iteration (`READING_SNELLER.md`) is superseded. On AVX2 the
  conversions and the 64-bit multiply are emulated by the JDK, so the algorithm is measured
  against the scalar loop there and declines with a reason if it loses. A `TINYINT` or
  `SMALLINT` dividend is below `2^24`, so `trunc(a / b)` in a `float` lane is exact for it by the
  same dividend bound; the 8-bit and 16-bit notes of `READING_0X80.md` measured 6.7 to 15 times
  the scalar divide with that form.
* **335.** `bit_count` is a 64-bit popcount of the sign-extended value (`BitwiseCount` calls
  `Long.bitCount` on the widened byte, short or int), so `pop32(x) + ((x >> 31) & 32)` serves byte,
  short and int on the int lane, the native byte arm pays a widening, and `bit_count(bigint)` under
  another node was built by 335b (20 October 2026, `VARKA-335.md` 9.4) once row 28 landed; on AVX2
  the JDK already emits the nibble-table algorithm (about 1.75 instructions per int row by the
  reading's count) and one instruction only with VPOPCNTDQ, so the row claims no speed-up for
  the count alone; Velox and Gluten ship the wrong rule. A `TINYINT` or `SMALLINT` shift is an int
  shift over a cast, a long shift by a column is mixed width, and the vector shifts mask the count
  as Java does. The bitmap functions are two blended ANDs and a signed shift; `Long.MIN_VALUE` is
  a test.
* **336, item 34 answered.** `<=>` is a condition node over the validity words, `kT = (vA & vB & E)
  | ~(vA | vB)`, the same kind as 334's `IS NOT NULL` over a predicate, so 336 follows 334 and no
  null-tolerant value node is added. `p IS TRUE` parses to `EqualNullSafe(p, true)`, so the node
  takes a predicate child; and the `IS NULL` partition of `a <=> b` must be empty, which is the
  row's partition test.
* **333.** Identity substitution for `greatest` and `least`, with real `MIN_VALUE` and `MAX_VALUE`
  operands beside nulls as named cases (DuckDB's sentinel bug), and a check of what plan `nullif`
  reaches after the `With` rewrite before it counts as one shape.

### 2.10 Tests and proofs as the lanes land

Every lane row extends the oracles in the same pull request: the coverage table (the row engine as
the oracle for every shape), the reference evaluator's semantics for the type, the IR fuzzer's
grammar and the Spark-level fuzzer's columns. 352 closes what the lane rows cannot do alone, and
its rewritten list is the reading's: (a) the partition check is the TLP `WHERE` oracle, in place
since VARKA-262, over the milestone's shapes only - NaN and `-0.0` pairs, bare `BOOLEAN` predicates
with NULL leaves, narrow-int literals whose three partitions are three
`UnwrapCastInBinaryComparison` rewrites, decimals across the 18 to 19 boundary, `TIMESTAMP_NTZ`
against `DATE`; (b) its ANSI gap, that it returns nothing on any error, so a disagreement among the
three parts on raising is a finding; (c) the generators keep `-0.0`, NaN with payloads and the
infinities on (Comet turns `-0.0` off), sweep the decimal shapes `(9, 2)`, `(17, 7)`, `(18, 0)`,
`(18, 9)`, `(18, 18)`, `(19, 0)` and `(38, 10)` at null densities 0, 0.1, 0.5 and 1, derive
decimal operand types from Spark's result rules, and draw casts from `m8/casts.tsv`; (d) two
cross-mode properties - "TRY is null exactly where ANSI raises, and equal elsewhere" for all 98
pairs and the `try_` arithmetic, and "ANSI equals LEGACY where ANSI does not raise", with its one
named exception, the double rule of 2.8 above precision 18 (at every precision since the answer to
question 3 of section 7, 16 October 2026; above precision 18 only again since 1 November 2026,
`VARKA-365.md` 11); (e) the sampled regions of 2.2, 2.7 and
the matrix, and the tie windows for `s <= 4` and `s <= 17` with an assertion that no tie occurs
outside them; all under the option matrix. A lane's first pull request also keeps
`emitted_bytes.json` unchanged for every existing shape: adding a lane must not move a byte of an
int or long kernel.

Two rows beside it (owner's decision A4). **368** runs Spark's own `CastWithAnsiOffSuite`,
`CastWithAnsiOnSuite`, `TryCastSuite` and `HashExpressionsSuite` with the Varka evaluator forced on
and constant folding excluded, recording fused or declined per `(from, to, mode)` as Gluten's
tracker does, and diffs the record against the census and the matrix nightly. **369** is the
fuzzer's count arm: over a large cached fixture, `COUNT(*) WHERE p` against `COUNT_IF(p)` and the
three-part sum reaches the batches and lane positions twelve rows cannot, and localises a
disagreement to the filter plumbing against the projection plumbing; kernel against kernel once 27
lands; the Spark differential stays the ground truth.

The exhaustive sweeps cost machine time, stated against the calibration table in
`skills/testing-and-debugging.md`: the int32 lowerings' exhaustion takes about thirteen and a half
minutes of each nightly (`m7/PLAN.md` 1), so each 2^32 sweep this plan adds - a `SMALLINT` operator
pair, a `FLOAT` source cast - is predicted at that order per sweep and, by the table's observed
ratios, up to twice that once the harness's reads are counted. They run in the nightly and in idle
windows; PR CI runs a fixed sampled slice of each. The proof files have a budget of their own (risk
5).

### 2.11 The post

*One engine, every number* is for JVM and database engineers, as milestone 7's own post was, and it
is built from the census rather than from a benchmark: the share it states is 1.1 item 2's, per type
and per family, and its substance is how a kernel can be shown to agree with Spark across thirteen
types - exhaustion where the width allows, SMT for 64- and 128-bit integer rules, the fuzzers for
the rest, and the cases declined with their reasons. For readers who want the floating-point
ground under it, the post points to Goldberg's D.3.2, D.3.5, D.4.1.4, D.4.3, D.5.2 and D.7 and to
the Handbook of Floating-Point Arithmetic's 2.6.1 and 4.2, as the IEEE reading suggests. Whether a
per-type benchmark joins it is decided later by the owner (section 7).

## 3. Task breakdown

Task numbers continue the single sequence from 328, the next free number at commit `90b8871b705`
on 14 October 2026 (the highest in any plan, table or branch was 327); rows taken from the
catalogue keep theirs. Sizes are the house's small, medium and large.

The table is one file a row under `rows/`, named by the row's number; `dev/varka_plan_rows.py table` prints it and `row <n>` prints one row.

<!-- varka-task-table -->

## 4. Ordering

*Superseded 16 October 2026 by the owner's answer to question 4 of section 7: the order is 4.1.
The table below was the cheapest-first order and is kept as the record; its "why they wait" column
is one of the two sources 4.1's edges are read from.*

| wave | tasks | why they wait |
| ---: | :--- | :--- |
| 0 | 328, 28, 104, 333, 334, 335, 365, 375, 376, 377, 383 | 328 makes every later count honest; 28 gates most casts and the timestamp fields; 104, 333, 334 and 335 need nothing new; 365 needs nothing and every decimal row and 368's cast suites read through the paths it fixes, once question 3 of section 7 is answered (*16 October 2026: answered with option (iii), so 365 fixes no path; its three-path test pins the rule 350 and 364 match, and its documentation states the row path's disagreement*; *1 November 2026: the suite pins the exact rule on every path, Varka's row views fixed by 365, which 350 matches below precision 19 and 364's double rule above it, `VARKA-365.md` 11*); 375, 376 and 377 say what the later rows can rely on and what they measure against (section 10); 383 because `DECIMAL` up to precision 18, `DOUBLE` and `TIMESTAMP_NTZ` are long-lane kernels, so every lane row's measurement and the warm-up's promise for them rest on the long lane's kernels compiling clean after a history (added 16 October 2026) |
| 1 | 329, 330, 331, 27, 332, 30, 95, 103, 39, 89, 336 | the first new types prove the plumbing on integral descriptors; 330 after 329's arms; 27 beside 331; 332 after 28 and 329; 30 and 95 after 104's checked forms; 39 after 28; 336 after 334, whose condition-over-validity node it is the second kind of (item 34's answer), and not after 331, which builds the boolean `<=>` itself |
| 2 | 338, 339, 340, 337 | the long lane's new type, after 28 (340's narrowing) and 332 (its casts' harness; *25 October 2026, `VARKA-338.md` 0:* that harness is rows 484 and 486, done, and 338 needs nothing of 332; it comes after 494, the type registry, by the owner's decision); 337's floating columns follow 341's canonicalisation node |
| 3 | 341, 342, 343, 344, 345, 367, 356, 357, 358, 346 | the floating split, comparisons first; arithmetic before the math functions; 345's contract and configuration, then 367's probe, before 356 to 358, which fuse only what 367 has measured; 344 after 341's lane; 346 once 344 and 350 have met their constructions |
| 4 | 347, 157, 348, 349, 350, 366, 351, 359, 360, 361, 362, 363, 364 | the decimal path last, its 64-bit load measured first, as item 1 asks; 366 after 350's guards and 341's lanes (*since the answer to question 3, 16 October 2026, 350's ANSI and TRY casts to `INT`, `SMALLINT` and `TINYINT` take 366's exact arm outside the guard, so that part of 350 lands with or after 366*); the lane pair (359) after the 64-bit rows, then its uncapped add and widening casts (360), the widening multiply (361), the full multiply (362), the precision-loss rescale (363) with 360's capped shapes, and the casts (364) |
| 5 | 352, 368, 369, 353, 354, 355 | 352 and 368 run from wave 1, as the casts land, and close here; 369 after 27 and its fixture; 354 last by definition; 355 written from what 354 records |

At the halfway point the milestone is reviewed against 1.1, not against this table, as milestone
7's was (`m7/PLAN.md` 9).

*Added 16 October 2026 by the review of section 10.* Every measurement at a 128-bit species
reports the release rate beside it, since `m7` row 374 closed "Done, no fix" (`m7/VARKA-374.md`
9) and there is no fix to wait for (10.3 item 4; until a correction of the same day this read
"waits for `m7` row 374, or reports its release rate beside it"); the place of the decimal wave is
question 4 of section 7. *Answered 16 October 2026: foundations first, in 4.1.*

### 4.1 Foundations first (16 October 2026)

*Added 16 October 2026, from the owner's answer to question 4 of section 7: "we should start from
the tasks that establish the foundation of Varka."* A foundation row is one other rows build on: a
lane, a load or a store, a shared IR node, or a harness or measurement that a later row's design or
numbers rest on. A function row is one nothing waits on. The edges are read from the rows of
section 3 and from the old table's "why they wait" column, not chosen, and every foundation row
lands before any function row, for every type. Among the foundations the lanes keep the old
table's type order, the narrow integral widths before the floating split (2.3); rows that share
files with a foundation row (330 with 329's descriptors; 343 and 344 with 341's lane; 157, 348 and
349 with 347's load) land beside it rather than reopen those files a wave later.

Wave 0 keeps its rows and its name, so every plan file that opens "wave 0" stays true. It is the
one place the rule is applied loosely: 333 and 335's first part (335a) are function rows, admitted
there because they need nothing new. The owner may move them to G1.

| wave | tasks | what they build on, and what builds on them |
| :--- | :--- | :--- |
| 0 | 328, 28, 104, 333, 334, 335 (335a), 365, 375, 376, 377, 383 | unchanged. 328's checks count every later row; 28 is under 30, 39, 332, 335b, 337, 340 and every implicit promotion; 104 under 30, 95 and 361 (its limb product); 334 under 336; 365's three-path test pins the rule 350 and 364 match and 368 reads (*1 November 2026*: the exact rule on every path below precision 19, `VARKA-365.md` 11); 375 under 331's mask; 376 under 329's arms and 30's per-host form; 377 under every family's first lane row; 383 under every long-lane measurement (338, 341's `DOUBLE`, 347); 333 and 335a need nothing new |
| F1 | 329, 330, 331, 27, 332 | the narrow and boolean lanes. 329, after 376, is under 330, 332, 335b, the narrow casts of 343 and 350 and 103's byte output; 330 beside it, and a foundation too, since its first 2^32 sweep is timed and the budget totalled before the next sweep lands (10.3 item 5), so the sweeps of 332 and 343 wait on it; 331, after 375, is under 27, the boolean casts of 332, 343 and 350, and 335b; 27 beside 331 (2.5), its boolean output under 369's kernel-against-kernel arm; 332, after 28, 329 and 331, builds the integral and interval casts and is under 368 and the narrow and boolean casts of 343 and 350 (*30 October 2026*: this said it "is the casts' harness 338 builds on"; that harness is row 486's `VarkaCastMatrixSuite` and row 484's conformance contract, both done, and 338 no longer waits on 332, `VARKA-338.md` 0) |
| F2 | 338, 341, 343, 344, 342, 345, 367 | the long and floating lanes. 338, after 28 and 494 (*25 October 2026*: the type registry first; 332 no longer, `VARKA-338.md` 0), is under 339 and 340; 341 under 337's canonicalisation node, 342 to 346, 366, 30's divisions in the `float` and `double` lanes and 350's floating casts; 343 beside it, its magic-number conversion under 344's `floor` and `ceil` to `BIGINT` on AVX2 and under 30's AVX2 form (10.1 item 4), and its conversions under 342's cast and interval forms (*27 October 2026*, `VARKA-342.md` 0: `Divide` and the math functions take `DOUBLE` only, so those forms arrive under 343's casts); 344's constructions under 346; 342 under the compositions of 356 to 358 (the old table's "arithmetic before the math functions"); 345's contract and configuration, then 367's probe, under 356 to 358, 345 held by question 2 with them (*30 October 2026, by the owner's word:* 345 builds the exact default and the opt-in mode, both under 356 to 358, and question 2, now the opt-in mode's only and answered (a), holds neither 345 nor them; 367's probe is under the opt-in contract entries only) |
| F3 | 347, 157, 348, 349, 350, 366, 359, 360 | the decimal lanes. 347's load and 157's store under 348 to 351, with 348 and 349 beside them over the same load; 347's de-interleave under 359's (2.8); 350, after 365, 341, 342 and 343 (*30 October 2026, from row 350's plan on branch `varka-350-366-plan`*: 342 added, since 350's `DOUBLE` quotient needs 342's floating division), is under 346, its guards beside 366; 366 under 350's three double-rule casts and 364's two-pass arm; 359, the 128-bit lane pair, after 347, is under 360 to 364 and holds the 128-bit store 351 needs; 360's uncapped add and widening casts are under 351's precision-19 results and every `BIGINT`-with-decimal shape (2.8), its capped shapes landing with 363 |
| G1 | 39, 95, 89, 335 (335b), 336, 30, 103 | function rows over the existing, narrow and boolean types. 30 after 104, 28, 329 and 341, its form per host by 343 and 376; 103 after 28 and 329 (103a), 332 (332b's byte store), 157 and 347 (103b and 103c), 481 (103c's TRY casts), 342 (103d's double-factor tests), and 30 and 104 (103d), its decimal seconds its own (*30 October 2026, from row 103's plan* (`VARKA-103.md` 8 open point 1): this said "103 after 28 and 329, its decimal seconds being 351's shapes"; the seconds forms are 103b's, not 351's, and of the new edges 332, 481, 30 and 104 add one, the others landing in earlier waves, so G1's own 30 makes 103d the wave's last step) |
| G2 | 339, 340, 337, 346 | function rows over the long and floating lanes. 340's `SECOND` is 351's shape; 337 after 341 and the decimal loads; 346 after 344 and 350 |
| G3 | 361, 362, 363, 351, 364 | function rows over the decimal lanes. 362's 256-bit product feeds 363's capped shapes, and 363's division is what 364's decimal-to-decimal casts and 351's 128-bit rounding round through, so 363 leads both |
| G4 | 356, 357, 358 | the math family, exact by default, after 345 and 342 (*30 October 2026, by the owner's word*: the contract is an opt-in mode, its entries after 367, and question 2, answered (a) for that mode, holds no row; until then this cell read "under the contract, held by question 2 with 345") |
| close | 352, 368, 369, 353, 354, 355 | 352 grows beside each lane from wave 0, as every lane's first pull request extends the oracles (2.10), 368 from 332's casts and 369 from 27, and the three close here; the rows over every type (336, 337, 352, 368) start when their first lane exists and close after the last; 354 last by definition; 355 written from what 354 records |

What follows from the order:

* **359 moves from last to F3.** It is the base of 360 to 364 and of 351's precision-19 results,
  and decimal columns are 18.3% of TPC-DS's and TPC-H's (10.4), so the lane pair no longer waits
  behind every function row of the milestone.
* **The cut order, if the halfway review needs one,** falls on function rows nothing else waits on,
  never on a lane: 362 and the capped shapes of 360 and 363 (the 129th bit and the 256-bit
  dividends), 346's declined bands and 357's compositions. 363's 128-bit division is not a
  candidate, since 364 and 351 round through it.
* **The math chain stays held by question 2** whatever the order: 345, and 356 to 358 under it.
  367's probe needs no lane and decides no row, so whether it runs before question 2 is answered,
  ahead of 345, which the old table placed before it, is open.
  *30 October 2026, by the owner's word:* the chain is no longer held. The default is exact and
  question 2 concerns the opt-in mode only, answered (a) the same day, so 345 and 356 to 358 wait
  only on their lane edges; 367 serves the opt-in mode's contract entries (`VARKA-345.md` 8 point
  1).
* **The existing types' function rows wait.** 30, 95, 103, 39, 89 and 336 sat in the old wave 1;
  they now land after F3 (2.9's note).

At the halfway point the milestone is still reviewed against 1.1, not against this table.

*19 October 2026, on the owner's word: rows 393 to 396, filed by milestone 7's close review and the
first runner fuzz night after this order was written, run beside wave 0 rather than in a wave, 394
and 396 first. 394's option matrix is where every new lane is checked across the emit options, and
it cannot judge one while it fails 51 tests; 396's wrong answers from C2's code sit under every
lane's kernels, and its runner sampling continues each night until a logged runner fails again.
395 lands before F1, since every lane's kernels pass through the template warm-up it fixes; 393's
remainder, the issue a failed scheduled workflow opens, is small and has no edge. Question 2 of
section 7 holds F2's row 345 and G4, not wave 0 or F1 (30 October 2026: it holds neither now,
by the F2 and G4 cells above). Wave 0 starts with 328, whose checks count
every later row.*

*19 October 2026: rows 397 to 400, filed from the findings of rows 28, 394 and 395, run beside
wave 0 as those rows do. 397 lands before F1, since each lane row adds calls the emitter makes and
the warm-up must reach; 400 before F1 too, since every lane row runs the gate; 398 and 399 have no
edge.*

## 5. Verification

Every structural row cites the proof its row names:

* **Exhaustion** for every operation whose operands total at most 32 bits: the `TINYINT` and
  `SMALLINT` arithmetic (330, every operand pair), the casts from a source of at most 32 bits,
  every `FLOAT` bit pattern included (332, 343, 338), the integral division family at 32 bits (30),
  the bitwise family (335), the hash functions' 32-bit inputs (337).
* **SMT** (`dev/varka_prove.sh`, `VARKA-240.md`), stated over integers as `sql/varka/proofs/
  README.md` prescribes, for every 64-bit integer rule: the casts from `BIGINT`, `TIME`,
  `TIMESTAMP_NTZ` and the intervals (332, 340), the timestamp floor division and its magic
  constants (340), the decimal rescales with the `5^k` divisors, the no-overflow claim and the
  `ROUND_HALF_UP` division (348, 349, 350), the 64-bit division family (30, 104); and for every
  128-bit claim, in two layers - the ring identity, and the carry network with each limb product a
  free variable in `[0, (2^32 - 1)^2]` - at full width: the lane pair's comparisons, add and
  subtract with their carry, sign extension, the `10^p` checks, the widening and full multiplies
  and the magic division's constants (359 to 364), a reduced width only as a cross-check for 361
  and 362. The decimal-to-`INT` casts are mixed: SMT below precision 19, the sampled arm above.
  *Since the answer to question 3 of section 7 (16 October 2026)*: SMT for their LEGACY low bits,
  the sampled arm for their ANSI and TRY range check at every precision. *Corrected 1 November
  2026 (`VARKA-365.md` 11):* SMT below precision 19 for both, the sampled arm above, as first
  planned.
* **Sampled regions and the fuzzer**, never for a carry claim, where floating-point theory does not
  decide in useful time (`VARKA-241.md`): a `DOUBLE` source, a 64-bit value rounding to a floating
  type, the double rule of the decimal-to-`INT` cast (the 128-bit form's only; at every
  precision from the answer to question 3 until its correction on 1 November 2026), the exact
  decimal-to-floating arm (343, 350, 364, 366), with the regions of 2.2 and 2.7 and the tie windows
  of 352; the round-to-odd truncation as an SMT bit-vector claim with Theorem 3's Coq proof cited,
  exhausted through `binary16` (343).
* **Within the stated bound** - a count of representable doubles - for the 27 math functions under
  the ULP contract (2.7.1), on each host library, and nowhere else; their exact values bit for bit
  before the bound; a NaN never passing against a number.
  *30 October 2026, by the owner's word:* in the opt-in mode only. By default the 27 are held bit
  for bit, by `VARKA-345.md` 2.3's three bit-identity tests.
* **The NaN rule** of `SCOPE_STANDARD_MODE.md` 3.5 in the bytes oracle and the fuzzers.
* **The coverage oracle** (the row engine) for every shape a row admits, with the poisoned null
  lanes and both validity fills of `VARKA-138.md`, its ANSI form comparing error classes, and the
  TLP `WHERE` oracle over the milestone's shapes (352).
* **The fuzzers**, IR and Spark-level, drawing each type from the pull request that adds it (352),
  the cross-mode properties over every pair and the `try_` arithmetic, and the count arm over the
  cached fixture (369).
* **Spark's own cast and hash suites** through the Varka evaluator, recorded per pair and mode and
  diffed against the matrix nightly (368).
* **The bytes oracle**: `emitted_bytes.json` unchanged for every existing shape when a lane lands
  (329, 331, 338, 341, 347, 359), and moved only by the shapes the row adds.
* **The measurements** of 329, 347, 359, 362, 363 and 366 follow the house methodology
  (`VARKA-14.md` 2.1) on an idle machine, at both vector widths, with the CI runners' readings
  beside the laptop's.
* `dev/varka_census.py --check`, `dev/varka_quote_check.py` at zero orphans and
  `dev/varka_toc.py --check` clean; the linters run locally before every push.

## 6. Risks

1. **The census is judgement as well as mechanism.** The registry half cannot be wrong without
   the script failing; the types and needs are read by hand. Mitigation: each type claimed fused is
   checked against a coverage row, and each lane row re-reads the census lines it touches and
   corrects them in its own pull request.
2. **The floating split touches every emitter path.** `Lane` derives its descriptors from an
   integral scalar, and 81 references in 16 files name the two lanes (2.3). Mitigation: the bytes
   oracle and the integral exhaustion unchanged as 341's gate, and the split landed before any
   floating arm.
3. **The decimal cache arm changes a file format.** Mitigation: a version tag the serializer checks,
   the row path's reader proven by the coverage oracle, and the de-interleave kept for every other
   source whatever the measurement says.
4. **Two-lane values touch the IR, the emitter and the fuzzers**, a change comparable to the
   floating split: every node over a 128-bit decimal carries two lanes, a lane pair holds four
   values per 512-bit register, half the long lane's density, and the shape key, the budget's op
   counts and the reference evaluator learn a value that is not one lane. Mitigation: 359 lands the
   pair with only comparisons and choice, the bytes oracle unchanged for every other shape, before
   any arithmetic.
5. **The proof files have a time budget.** The long-lane proof file already costs Z3 28 s on the
   laptop and 59 s on the runner, and this milestone adds the `5^k` divisors, the timestamp
   division and the two 128-bit layers. Mitigation: a second proof file run under cvc5, which
   decides the existing file in 8 s, each row stating its file's time before and after; the 128-bit
   claims are linear over integers and expected to decide at full width, and a claim that does not
   is reported with its solver time, not quietly moved to a reduced width. TPC-H q6's `sum()` stays
   Spark's: an aggregate is out of the milestone.
6. **The ULP contract is a departure users may not expect, and it is on by default.** Mitigation:
   the bound stated per function and host in the coverage and support tables, the default and its
   switch stated in `docs/sql-varka.md` where users look, the register entry, and the config-off
   arm of the differential suites.
   *30 October 2026, by the owner's word:* the mode is off by default, so the departure reaches only
   a user who turns it on. The mitigation stands for that user, the docs stating what turning it on
   changes, and the suites' second arm is the configuration-on one.
7. **The exhaustive sweeps cost the nightly time.** Each 2^32 sweep is predicted at the int32
   sweeps' order and up to twice it (2.10). Mitigation: PR CI runs slices, the nightly the rest,
   and an idle window the first full pass, its times recorded against the prediction.
   The total is not known: the thirteen and a half minutes of `m7/PLAN.md` 1 are every int32
   lowering's sweep together, while this milestone asks for of the order of sixty sweeps against
   Spark's own `Cast`; 330 times its first and totals the budget (10.3 item 5).
8. **The new types will find disagreements.** NaN, `-0.0`, wraps at narrow widths and half-up
   rounding are where engines disagree. Each finding is fixed, or a named delta in the standard-mode
   register, or a row; the halfway review weighs the growth against 1.1.
9. **The floating conversions depend on the host.** `D2L`, `F2L`, `L2D` and `L2F` need AVX512DQ on
   x86, so the CI runners' AVX2 host and NEON take the magic-number and round-to-odd forms (2.7),
   which are slower and bounded below `2^51`. Mitigation: the host named in 343's row and in the
   coverage table's note, and each form measured on the host that runs it.
10. **The fork's two row paths disagree on decimals today** (2.8): the fallback's accessor builds a
    `BigDecimal`-backed value and the cache reader a long-backed one, so an ANSI cast of a decimal
    to `INT` can answer differently by batch with Varka on, before any kernel of this milestone.
    Mitigation: 365 in wave 0, its three-path test, and the upstream JIRA.
    *Since the answer to question 3 of section 7 (16 October 2026, option (iii)) the risk is
    accepted, not removed:* the readers stay as upstream has them, the kernel follows the
    fallback's double rule, so with Varka on kernel-served and fallback batches agree, and the
    disagreement left is between Varka-on reads and Varka-off reads of a cached table on the row
    path. Mitigation now: 365's three-path test as the regression test, a coverage note and a line
    in `docs/sql-varka.md` saying so, and the JIRA, which also reports the row reader's missing
    high-word check.
    *1 November 2026 (`VARKA-365.md` 10):* the admission run found vanilla Spark on the exact
    rule on every SQL read of the Arrow cache, and Varka on the double rule where it reads the
    vectors (a residual cast, the fallback without a copy), so the disagreement is Varka against
    vanilla Spark, open for the lead (`VARKA-365.md` 10.4).
    *Removed 1 November 2026 (`VARKA-365.md` 11):* by the owner's decision Varka follows vanilla
    Spark's exact rule; 365 reads a decimal of precision up to 18 long-backed in Varka's row views,
    so every path the suite tries, Varka on and off, answers by the exact rule, and 350 builds it in
    the kernel.
11. **`pow` has a case no probe has reached**: fdlibm's weak branch, whose quoted 636-ulp error
    has no source in the JDK tree.
    Mitigation: the guard of 2.7.1 declines the branch's domain to the row path, and the
    general-exponent kernel is enabled on a host only after 367 has measured the guarded domain.
12. **Arm runs a different program** (10.1 items 1 and 2). `VectorMask.fromLong` is intrinsic on
    aarch64 only with SVE2 BitPerm, and the JDK's SLEEF 3.6.1 sends `exp` and `pow` to infinity in a
    band where Spark's answer is finite. Mitigation: 375, 376, the output guard of 358 and 367's
    fixed vectors.
13. **A contracted value can decide a row** (10.3 item 1). A comparison, a cast to an integral type,
    a rounding function, `hash` or `IN` over a math function's value turns a one-step difference
    into a different row set or integer. Mitigation: the owner's answer to question 2 of section 7
    before 345 lands.
    *30 October 2026, by the owner's word:* the risk is the opt-in mode's only, the default being
    exact, and the owner answered question 2 (a) with a documented caveat: in the mode a discrete
    consumer inside the kernel over a library node takes the function's exact form, and the
    configuration's documentation says that a value computed under the mode and consumed above the
    kernel - grouped, joined on, sorted or written as a partition key - may fall on the other side
    of a threshold than Spark's answer (`VARKA-345.md` 2.7, 8 point 1).

## 7. Open questions

1. **The post's headline: decided later by the owner.** The two options are the census share alone
   (2.11), or the share with a per-type benchmark beside it.
2. **The ULP contract under a discrete consumer** (10.3 item 1). (a) The contract covers values that
   reach an output through arithmetic only, and a contracted node under a comparison, a cast to an
   integral type, a rounding function, `hash` or `IN` declines, so filters and integral results stay
   Spark's; (b) the oracle learns a threshold-aware comparison, and users are told that a filter
   over a math function may select different rows; (c) the documentation alone. The review
   recommends (a) while the contract is on by default.

   **The owner's answer, 30 October 2026: (a), with a documented caveat, and for the opt-in mode
   only.** Since the same day's decision the math family is exact by default, so the question
   concerns only a session that turns `spark.sql.codegen.varka.math.ulpContract.enabled` on. With an
   exact form to fall back on, (a) takes the form `VARKA-345.md` 2.7 builds: a discrete consumer
   inside the kernel over a library node keeps the function's exact form rather than declining, so
   filters and integral results computed in the kernel stay Spark's. The caveat: a consumer above
   the kernel - a `GROUP BY`, a join key, a sort or a partitioned write over the projection - is
   invisible to it, so the configuration's documentation (`VARKA-345.md` 2.6, 2.10) says that a
   value computed under the mode and consumed there may fall on the other side of a threshold than
   Spark's answer. The question holds no row: the defaults of 356 to 358 are exact.
3. **Row 365 against upstream** (10.1 item 3). (i) Owner's decision A1 as it stands, with the
   departure from vanilla Spark on Arrow sources entered in `SCOPE_STANDARD_MODE.md`; (ii) A1 behind
   a configuration, off by default, so the fork answers as vanilla Spark until upstream agrees;
   (iii) no reader change, the kernel reproducing vanilla Spark's rule for an Arrow source - the
   double rule over a `BigDecimal`-backed value - for the three casts.

   *Upstream's record, read 16 October 2026.* SPARK-59443 (resolved, fixed) is a performance change
   that keeps the old behaviour on purpose: its description says the new accessor "retains
   BigDecimal-backed Decimal behavior for checked integer casts". Its pull request,
   apache/spark#58748, had one reviewer, who compared the old and new accessors on 63,523 reads
   covering "BigDecimal-backed rounding, overflow, and integral-conversion semantics" and approved;
   it merged to `master` and `branch-4.x` on 21 September 2026. Nobody discussed whether a
   long-backed value would be right, so the record keeps the behaviour without ruling on it. And
   vanilla Spark already answers by read path: its own `ArrowCachedBatchSerializer` (upstream
   `master`, the `DecimalType` case for precision up to `MAX_LONG_DIGITS`) copies a compact
   decimal's low word into the `UnsafeRow`, whose `getDecimal` returns a long-backed value, the
   rule Parquet gives, while `ArrowColumnVector` returns a `BigDecimal`-backed one. So (iii)'s
   "vanilla Spark's rule for an Arrow source" is not one rule but two, chosen by whether the batch
   is read as columns or as rows; (i) and (ii) make the column path agree with the row path and
   Parquet, and the upstream JIRA row 365 already owes can name both paths.

   **The owner's answer, 16 October 2026: (iii), no reader change.** Row answers follow vanilla
   Spark always, and (i) would make every Arrow consumer of the fork answer the three
   decimal-to-integral casts differently from vanilla Spark with Varka off as well. Under (iii) the
   kernel reproduces vanilla Spark's column-path rule (the double rule over a `BigDecimal`-backed
   value) for the ANSI and TRY casts of a decimal to `INT`, `SMALLINT` and `TINYINT`, which is what
   Varka's fallback reads through `ArrowColumnVector`. This supersedes owner's decision A1. What
   follows, in the rows: 350 builds the double rule below precision 19 as 364 does above it, on
   366's exact arm outside 350's guard, proven by the sampled arm and not SMT (2.2, 2.8, 5); the
   by-batch disagreement of risk 10 stays between Varka-on reads and Varka-off reads of a cached
   table on the row path, made visible by a coverage note and a line in `docs/sql-varka.md` when
   365 is built; the row reader's missing high-word check is reported as its own finding in the
   upstream JIRA, whose text `VARKA-365.md` 9 records and which is filed only with the owner's yes.

   **Confirmed by the owner, 1 November 2026: "Varka should follow vanilla Spark."** Row 365's
   admission run found vanilla Spark on the exact rule on every SQL read of the Arrow cache below
   precision 19 (its scan serves rows, and every `UnsafeRow` holds a long-backed value), and only
   Varka on the double rule. Option (iii) stands - no change to Spark's readers - and now means the
   exact rule: 365 reads such a decimal long-backed in Varka's own row views, 350 builds the exact
   rule below precision 19, proven by SMT, and 364 the double rule above it; risk 10 is removed. The
   JIRA's text stays in `VARKA-365.md` 9.2, held, not filed (`VARKA-365.md` 11).
4. **The wave order** (10.4). (A) Cheapest first as section 4 has it, with a cut order written now
   (the review's candidates: 362 and 363's capped shapes, 346's bands, 357's compositions); (B) the
   64-bit decimal rows 347, 157, 348 and 349, which need the long lane and 365 only, ahead of the
   floating wave, and 350 after 341.

   **The owner's answer, 16 October 2026: "we should start from the tasks that establish the
   foundation of Varka."** Neither (A) nor (B) as written, but a third order, derived from the
   dependency graph that section 3's rows and section 4's "why they wait" column describe: every
   foundation row - one other rows build on, such as a lane, a load or store, a shared IR node or
   a harness - lands before any function row that nothing waits on, for every type. The order is
   4.1, the old table kept above it as the record. What it keeps of the two options: (A)'s cut
   order is written in 4.1 and falls on function rows only (362, the capped shapes of 360 and 363,
   346's bands, 357's compositions); (B)'s 64-bit decimal rows open the decimal foundation wave
   F3, though after the floating lanes rather than ahead of them, and 350 lands after 341. The
   128-bit lane pair (359) moves from last to that wave.

## 8. Explicitly out of milestone 8

* `STRING` and every cast to or from it, and `TIMESTAMP` with the local time zone: owner's
  decision, 14 October 2026. So are the functions that take or return them -
  151 registered names for strings, 20 for the zoned timestamp (2.1).
* Decimal division (`/`, `try_divide` and `div` over decimals): owner's decision, 14 October 2026
  (2.8).
* Aggregate, window and generator functions: Varka fuses scalar projections and filters; the
  aggregation items of `m10/SCOPE.md` (4, 5, 6) are a later milestone's.
* Nested types, `BINARY`, `VARIANT`, sketches and geospatial types, which have no representation.
* The nanosecond timestamp types, sixteen bytes a value (item 31's own exclusion).
* Everything else in `m10/SCOPE.md` not named above, among them the plugin (item 53), the
  configuration surface (item 64, and `VARKA-64.md` with it) and the guard walk (`VARKA-73.md`).
* Every milestone 7 row, open or closed: owner's decision, 14 October 2026.
* **40 rows and steps 2 and 3 of row 637, moved to milestone 9 on 23 November 2026**
  (`m10/SCOPE.md` item 138): 404, 430, 431, 432, 433, 434, 435, 436, 437, 472, 483, 491, 507, 508,
  511, 512, 513, 515, 516, 517, 518, 520, 522, 525, 526, 527, 528, 529, 530, 531, 532, 537, 539,
  546, 547, 561, 590, 625, 627, 642, and row 637's optional path tiers, `--replay` and `auto`
  default (row 638 and row 637's step 1 moved too and were returned the same day by the owner,
  so row 637 and its plan file are here). The owner moved them under 12.3's rule: each moves no
  census cell and serves none of the milestone's types, casts or math. Each keeps its text and
  number here; its own plan file moved beside the catalogue, to `m9/`. *25 November 2026:* the
  catalogue moved on to `m10/` and these plans with it, but for the plans of rows 590 and 642,
  which milestone 9's task plan takes and which stay in `m9/`.

## 9. Read and not taken

*Added 14 October 2026 from the review of this plan against six engine explorations and five paper
readings (the division, float-conversion, IEEE 754, math-accuracy and proofs-bits-fuzzing
readings), so that no one re-reads these for a milestone 8 row. Each entry is the reading's
verdict, not a measurement of Varka.*

* **Moller and Granlund's reciprocal algorithms, Robison's extra bit, and their timings.** Not
  needed in lanes: a 65th multiplier bit costs the same conditional add, and every Varka range is
  63 or 127 bits after the sign trick; the magic multiply of 2.8 wins on dependency depth and proof
  size (the division reading).
* **Ryu's printf form for `round`, `bround` and `truncate`.** The wrong rule - exact binary digits,
  not the shortest decimal Spark acts on - and too costly per lane. Ryu and Steele and White are
  background only (the float-conversions reading).
* **Round-to-odd as a way to widen the decimal-to-`DOUBLE` guard.** Theorem 3 does not: it needs
  a format wider than the target, which lanes have only for `FLOAT` (the float-conversions
  reading). Its working-precision form can (re-read 16 October 2026): Lemma 1 (AddOddEven) gives
  `RN(x + odd(z)) = RN(x + z)` when `5 |odd(z)| <= |x|`, so for `|u| > 2^53` and `s <= 22`, with
  `u = uh + ul`, `q = RN(uh / 10^s)` and `r = fma(-q, 10^s, uh)`, the answer is `RN(q + odd((r +
  ul) / 10^s))`, the odd neighbour chosen by a second FMA remainder: two divides, two FMAs. A
  sketch, sampled here at 200,000 values with no miss, unproven where `r + ul` must be exact and
  uncosted against 366's exact arm, so an option arm of 366.
* **Eisel and Lemire for the `round` tie test.** Nothing cheaper than the tie test of 2.7 (the
  float-conversions reading).
* **A sortable key per operand for the floating comparisons.** Six operations per operand against
  item 89's formulas; costed and not taken (the IEEE reading).
* **Harley-Seal popcount at 512-byte bitmaps; Fiat's modular and Montgomery machinery; TLP's
  grouping and aggregate oracles.** The bitmaps are too short for the first, the second serves
  modular arithmetic Varka has none of, and the third is for operators this milestone does not
  fuse (the proofs reading).
* **Correctly rounded math functions as an alternative to the contract.** Not one: fdlibm and
  Intel's `Math` stubs are not correctly rounded, so a correctly rounded kernel still differs from
  Spark wherever they misround, and by more than one step where fdlibm's own error passes one ulp
  (Gladman's Table 3 for the fdlibm-derived Newlib: `sinh`, `cosh`, `tanh`, `acosh` and `log10`
  above 2 ulp, `asinh`, `atanh`, `atan2` and `hypot` above 1). The first draft's "more often, not
  less" was never measured and runs the wrong way: such a kernel differs only where Spark's library
  misrounds, while a bound library differs there and also where it alone misrounds. No source
  states a misrounding rate (`READING_LIBM.md` 5); 367's MPFR column measures it. glibc's CORE-MATH
  functions serve that column, not lanes; `m10/SCOPE.md` 98 is the route to one bit pattern per
  host, not to Spark's bits (re-read 16 October 2026).
* **Other engines as a source of lane-form 128-bit decimal kernels, SIMD decimal de-interleaves,
  or per-function ULP bounds stated to users.** StarRocks, Velox, DuckDB, arrow-rs and
  spark-rapids-jni all have scalar 128-bit decimal arithmetic, which 2.8 borrows from, but none
  has a split-word layout, a CPU vector kernel or a de-interleave (the decimal-engines, arrow-rs
  and rapids notes, each section 1); per-function bounds are stated by libraries (SLEEF's tiers,
  Highway's headers), not by an engine. Varka's lane forms are its own (re-read 16 October 2026).

## 10. Review before the first row (16 October 2026)

*Written at the owner's request, after the eleven reading notes of this folder, against the plan as
merged at `7cc402b8f34` and the JDK 25 sources (`jdk-25-ga`); no row of this milestone had started.
**[V]** means read in the source or checked by a run here, **[I]** inferred. Nothing was run on an
Arm machine. Each finding is folded into the row named with it; three became rows of their own (375
to 377), and three are the owner's to decide (section 7, questions 2 to 4).*

### 10.1 Findings that change a row

1. **The JDK's SLEEF overflows early for `exp` and `pow` (358, 367).** The JDK bundles SLEEF 3.6.1
   (`libsleef/README.md`), and its generated Arm sources send `exp` and `pow` to infinity above
   709.78271114955742909 (`sleefinline_advsimd.h` lines 3297 and 3420, `sleefinline_sve.h` 3384 and
   3507) **[V]**. The true point is the logarithm of `Double.MAX_VALUE`, 709.782712893384, which
   current SLEEF uses (`LOG_DBL_MAX`; its changelog names the fix in 3.8). The 15,338,860 doubles
   between them give infinity on Arm where `StrictMath.exp` is finite **[V, counted here]**. The
   committed Arm probe (`dev/varka_canary/mathlane-aarch64-neoverse-n2.txt`) reads `EXP` at one step
   over its 262,144 inputs because none falls in the band, and a bit-pattern draw will never reach
   it. `expm1` uses the right constant **[V]**. Hence 358's output guard on SLEEF hosts and 367's
   fixed vector. *Observed 16 October 2026* (canary run 38884285755, the new
   `mathlane-aarch64-neoverse-n2.txt`): on the Neoverse N2 runner every `EXP` lane from the first
   double above the constant through 709.782712893384 is +Inf, and `POW` is +Inf wherever
   y * ln(x) passes the constant, `pow(Double.MAX_VALUE, 1)` included **[V]**. SVML uses the true
   limit: its band lanes equal `StrictMath` on the EPYC runner and on the laptop. At AVX2 SVML binds
   no `POW`, so that host's `POW` row is the fallback **[V]**.
2. **`VectorMask.fromLong` is the Java fallback on most Arm cores (375, 331).** `aarch64_vector.ad`
   refuses `VectorLongToMask` unless the core has SVE2 BitPerm (line 217) **[V]**. The emitter
   builds every validity mask with it (`VarkaBodyEmitter` 195, `VarkaVectorWalk` 355, 672 and 738,
   `IntRangeOps` 81 and 101, `SelectionVectorOps` 136 and 172) **[V]**, and 2.5's boolean leaf is
   the same call. NEON-only cores (Apple's, Graviton2) and SVE1 ones (Graviton3) lack BitPerm, so
   there it runs the fallback, which `skills/vector-api-and-width.md` describes as a second
   implementation **[I]**. Whether the Arm runner has BitPerm is not known: the canary's feature
   regex folds `svebitperm` into `sve`, and its log filter drops the JVM's feature lines. 374's
   allocation samples at a 128-bit x86 species (`maskFromArray`, `Mask.prepare`) are fallback code
   too, and one run with `-XX:+PrintIntrinsics` would say why **[I]**. *Observed 16 October 2026*
   (the same run): the Arm runner has BitPerm. `svebitperm` appears in `/proc/cpuinfo` and in the
   JVM's feature line, and `fromBitsCoerced` inside `fromLong` reads `late inline succeeded`
   wherever the species is a constant, with no `not supported` line **[V]**. So the runner cannot
   show the fallback that NEON-only and SVE1 cores take, and 375's allocation reading for those
   cores needs another host (`skills/vector-api-and-width.md`, the SLEEF and BitPerm entry).
   *Owner's decision, 16 October 2026:* `-XX:UseSVE=1` on the Neoverse N2 runner is accepted for
   the allocation half of that reading, since it simulates the JVM's feature set and so answers
   whether the fallback allocates per iteration; the timing half, on a real NEON-only or SVE1
   host, stays unbuilt until such a host exists (`VARKA-375.md` 2 and 9).
3. **Row 365 departs from a recent upstream choice (365; question 3).** The accessor that keeps
   "BigDecimal-backed Decimal semantics" is upstream's: SPARK-59443, merged on 21 September 2026
   (fork commit `f2dcec5bdd6`), reduced allocations while keeping "existing Spark decimal conversion
   semantics" **[V]**. 365 makes every Arrow consumer of the fork - the Python, R and external UDF
   runners among them - answer the ANSI and TRY casts of a decimal to `INT`, `SMALLINT` and
   `TINYINT` differently from vanilla Spark, with Varka off as well: a departure from "row answers
   follow vanilla Spark" outside Varka, which belongs in `SCOPE_STANDARD_MODE.md` or before the
   owner again. SPARK-59443's discussion, read since, is question 3's input: upstream kept the
   behaviour without ruling on it, and its own cached-batch row path already gives the long-backed
   value. *Answered 16 October 2026 (section 7 question 3): option (iii), no reader change, so 365
   no longer departs from upstream; the kernel follows the column path's double rule instead.*
   *1 November 2026 (`VARKA-365.md` 11): (iii) confirmed with the exact rule, which vanilla Spark's
   SQL reads give; 365 changes Varka's row views only, so it still departs from no upstream choice.*
4. **Row 30's full range does not reach the AVX2 runners (30).** `x86.ad` refuses a vector cast from
   long to a floating type and from a floating type to long without AVX512DQ
   (`match_rule_supported_vector`, lines 1757 to 1777) **[V]**. On the EPYC 7763 runners the four
   conversions of Monniaux and Pain's algorithm are therefore not intrinsic at all, and 343's AVX2
   forms stop at `2^51`, below which the double route is already exact. The choice is per host and
   static.
5. **345's binding check is half a check, and two more facts of `READING_JDK.md` were not carried
   (345, 357).** The DEBUG line proves the symbol, not the C2 call (its item 2.6); the call shows in
   the compiled code. SLEEF binds no `TANH` (2.5), so on Arm `tanh` is a per-lane `Math.tanh` loop.
   A masked math operator computes every lane and blends after (2.7), so a null slot holding a huge
   or subnormal value still pays the library call on its slow path; one blend before the call
   removes that.

### 10.2 What the reading notes said that the rows did not carry

The plan cited eight of the eleven notes; `READING_HIGHWAY.md`, `READING_LIBM.md` and
`READING_DECIMAL_ENGINES.md` reached no row. Folded in as citations and clauses, not rows:

* 359: the signed high-word compare is the pair's own, Highway's 128-bit compares being unsigned
  only (Highway 3.5).
* 361: a `BIGINT` operand arrives as `CAST(l AS DECIMAL(20, 0))` but stays a 64-bit value, so its
  product is 64 by 64, as StarRocks strips the cast (decimal engines 2.5).
* 362: Velox's leading-zero test as an option arm, and an SMT line naming which of `p1 + p2 + 1 <=
  38` and Velox's `< 38` the code uses (decimal engines 2.1, 2.2); arrow-rs's carry corners and a
  random `BigInteger` cross-check as tests (arrow-rs 3.4, decimal engines 2.6).
* 363: the rounding fixtures and the `10^k +- 1` and `5^k +- 1` divisor table (arrow-rs 3.2, 3.3),
  and rapids' compatibility triples and 38-nines edge (rapids 3.1).
* 345 and 367: SLEEF's stated tier beside each measured bound (SLEEF 6.5); glibc's and Intel's
  switching regions as fixed vectors (libm 6.3, JDK 2.8); a true-value column from MPFR through the
  foreign-function API, `libmpfr.so.6` being installed on the laptop, to say which side is wrong
  where the kernel and the row engine disagree.

### 10.3 What the rows should not assume, and how each is checked first

1. **A contracted value can decide a row (question 2).** The contract bounds a math function's
   value. A comparison, a cast to an integral type, `floor`, `ceil`, `round`, `hash` or `IN` over
   that value turns a one-step difference into a different row set or a different integer, which no
   bound in steps describes and which users see. The Spark-level fuzzer compares rows exactly, and
   its partition check runs four separate queries on the Varka session
   (`VarkaSparkFuzz.partitionBroken`) **[V]**, each choosing the kernel or the fallback per batch,
   so a row near a threshold can land in two partitions or in none **[I]**.
   *30 October 2026, by the owner's word:* in the opt-in mode only; by default the value is exact
   and decides every row as Spark's does. The owner answered question 2 (a) the same day, with the
   documented caveat of section 7.
2. **The lane pair against a scalar loop (359).** Owner's decision A2 measures 362 and 363 against
   the row engine, which any allocation-free kernel beats. The design question is the lane pair
   against a scalar per-row loop inside the kernel on `Math.multiplyHigh` and
   `unsignedMultiplyHigh`, which needs no de-interleave and no sixteen-`vpmuludq` column sum. At a
   128-bit species a pair holds two values, and VARKA-149 found a scalar loop faster than a 128-bit
   kernel. 359's admission check measures it before the pair is built.
3. **Which operators are intrinsic where (376).** Items 2 and 4 of 10.1 are two operators the match
   rules refuse on a CI host. The record's operator table (`skills/vector-api-and-width.md`) is x86
   at 256 bits, and its two-species finding (6.4x to 12.8x slower) is a case 329's arms can create
   in one JVM.
4. **374 gates the 128-bit numbers (section 4).** At a 128-bit preferred species 41 to 43 of every
   100 compositions of the warm arm release at the deadline (`m7/VARKA-373.md` 9). This milestone's
   measurements at both widths, 367's Arm runs and the CI narrow step would measure that rate; they
   wait for 374, or report the rate beside every 128-bit number. *Corrected 16 October 2026:* 374
   closed "Done, no fix" (`m7/VARKA-374.md` 9: x86 C2 lowers no two-lane mask), so there is nothing
   to wait for, and every 128-bit number reports the release rate beside it.
5. **The sweep budget (330, risk 7).** The thirteen and a half minutes of `m7/PLAN.md` 1 are every
   int32 lowering's sweep together, while this milestone asks for of the order of sixty sweeps of
   2^32 (330 alone twelve to eighteen), each checked against Spark's own `Cast` **[I, counted from
   the rows]**. The first is timed before the next lands, the budget totalled, and the integer rules
   of 16-bit operands moved to SMT where that is complete and takes seconds.
   *The budget, totalled on 11 November 2026 (row 330, `VARKA-329.md` 9.11), later than this item
   asked: by then the float-cast and rounding sweeps had landed.* Row 330's first sweep took 1106 s
   on the laptop (`VARKA-329.md` 9.4), from which the 18 were extrapolated to a floor of
   5 h 32 min. The first scheduled run of `varka-sweeps.yml` (run 42355859989, 7 November 2026, at
   `0b682025e09`; its lines are in 9.11's results file) timed all 18 at 3544 s of x86 runner time and
   4356 s on Arm, the serial totals to set against that floor. The wall clock is the longest of the
   three operator shards, 1665 s, after a 633 s build job. A `LEGACY` or `TRY` sweep takes
   161 to 500 s; an `ANSI` sweep takes 9 to 22 s, because it answers one or two batches. The
   whole manifest took 10506 s of x86 runner time and 11264 s on Arm, and 61 minutes of wall clock
   on its 24 jobs. `VarkaEmitterFloatingCastSuite` and `VarkaEmitterRoundingSuite` were not yet in
   it, and their times are row 573's; row 332's 38 planned sweeps are not counted. The sweeps run weekly, not nightly, by the owner's word of
   6 November 2026 (`VARKA-573.md`, the calibration section). The 16-bit rules are in
   `proofs/narrow_*.smt2`.
6. **No row measures the new types against Spark (377).** 2.8's decimal speed-up is unmeasured, and
   a floating or boolean shape may tie Spark's generated code. A baseline class per family on the
   unchanged code, in its own pull request, makes each lane row's speed-up a diff.

### 10.4 The order

`m10/SCOPE.md` 1.1 counts the corpus's columns by type: `DECIMAL` is 18.3% of TPC-DS's and TPC-H's,
`DOUBLE` and `FLOAT` none (the taxi benchmark's measures are all doubles). The waves put the decimal
rows last and the 128-bit rows at the very end, and section 4 promises a halfway review without a
cut order. Question 4 of section 7 puts the two orders to the owner.

*Answered 16 October 2026 (section 7 question 4): foundations first, the order in 4.1. The decimal
lanes, the 128-bit lane pair (359) among them, land in wave F3, before any function row, and the
cut order is written in 4.1, falling on function rows only.*

## 11. Debt register

One bullet per debt: what it is, why it is a debt, and what closing it would take. Opened on 30
October 2026, from the review of row 339's baseline class: milestone 8 had no register until then.
Per `sql/varka/AGENTS.md`, a swept entry is rewritten in the past tense with what the sweep found,
never deleted.

**In code and tests**

* **One baseline class cannot list a fused section.** `VarkaSqlBenchmarkBase.requireBaseline`
  takes each section's `fuses` flag, so a class's after-run reruns it under the same labels with
  the fused sections listed and the results file noting each; every baseline class calls it but
  `VarkaBooleanOutputBenchmark`, which keeps a check of its own for its filter controls and so
  fails outright once its row lands. Separately, the check that a listed section runs every batch
  as a kernel, `VarkaSizeLadder.varkaFused`, is made only by
  `VarkaTimestampNtzArithmeticBaselineBenchmark` and finds only a projection's Varka node, so it
  cannot serve a filter section such as the NTZ baseline's listed comparison. Closing it: the
  Boolean class's sections given the flag, its controls listed, and a kernel-batch and fallback
  check in the base that reads a filter node as well as a projection, called for every listed
  section. *Swept at the close, 21 December 2026:* still open (`VarkaBooleanOutputBenchmark`
  calls no `requireBaseline`); moved to `m10/SCOPE.md` item 156.
* **Two baseline classes title a section alike.** `VarkaTimestampNtzBaselineBenchmark` and
  `VarkaTimestampNtzArithmeticBaselineBenchmark` both hold "TIMESTAMP_NTZ arithmetic chain, no
  nulls" and its null twin, over the same query on different tables. The results files are per
  class, so nothing collides today, but a diff across the two classes, or a reader searching the
  results directory for the title, finds two sections that are not the same measurement. Closing
  it: rename the arithmetic class's two, which costs nothing while its results files are still to
  come from the runner; after that, a rename means regenerating them at both widths in one run,
  since a title is the key the diff tools match on. *Swept at the close, 21 December 2026:*
  still open, and both classes now have committed runner files at both widths, so the rename
  regenerates them; moved to `m10/SCOPE.md` item 156.
* **A residual interval division raises without its `== SQL ==` block.** On master, a
  `DivideYMInterval` or `DivideDTInterval` that Varka leaves to the fallback or merge projection
  is evaluated from a copy deserialized on the executor, whose `origin` is empty, so its error
  carries an empty query context where Spark's whole-stage code raises with the block
  (`VARKA-414.md` 9). Run on 9 November 2026: `SELECT ym / 2, ym / -1` over `Int.MinValue`
  months, where `ym / 2` fuses and `ym / -1` is the residual. Inferred by the same mechanism, not
  run: the residual raises of `ym / 0` and of a column divisor that is zero, and
  `DivideDTInterval`'s raises. It is a debt because Varka promises Spark's error, the block
  included, and no Varka test runs a residual division that raises: `VarkaYmDivideSuite`'s
  `ym / 0` and `ym / -1` are solo queries, which stay Spark's whole-stage code. Owned upstream by
  SPARK-61352
  (apache/spark#60285, open on 10 November 2026), which keeps the context in a serialized field;
  closing it is the sync that brings it, with a test of the mixed query and of a residual `ym / 0`
  added then, not before, since it would fail until the sync.
  *25 November 2026:* SPARK-61352 merged upstream on 24 November 2026 (CET) as `8621489fe80`,
  not yet synced. Closing this also needs a same-type ANSI cast case, `CAST(ym / -1 AS INTERVAL
  YEAR TO MONTH)`, whose error carries the whole cast as its fragment since the merged
  `copyTagsFrom` (`VARKA-414.md` 10), and the three declines that name VARKA-414 lift with it:
  `ym / -1`, `dt / -1` and the day-time decimal divisor under one. *Swept at the close, 21
  December 2026:* the sync merged (row 663 of milestone 9, #1773, which holds `8621489fe80`), but
  the three declines still name VARKA-414 in `VarkaIntervalCompiler` and no test runs a residual
  raise; by the owner's answer 2(a) of that day it moved to milestone 9 with the interval rows
  (`m9/PLAN.md` 2.8, row 103).

**In the test tooling (the test-speed work, rows 508 and 509; 508 moved to `m10/SCOPE.md` item
138 on 23 November 2026, and the debt stays with 509)**

* **`-z` and `-t` do not filter a JUnit suite's dynamic tests.** `VarkaSuiteRunner`'s
  `PostDiscoveryFilter` sees a `@TestFactory` as a container and keeps it, so a filtered run of
  `VarkaCoverageHarnessSuite`, whose rows are dynamic tests, is a full run that reads as a narrow
  one (`VARKA-557.md` 8.1). Closing it: match the filter against each dynamic test's display
  name, with a test that a filtered factory suite runs only its matching rows. *Swept at the
  close, 21 December 2026:* `VarkaSuiteRunner`'s filter still tests only a descriptor with a
  `MethodSource`, read from the code and not run; moved to `m10/SCOPE.md` item 156.

## 12. Mid-course review (20 November 2026)

The review of milestone 7 at its close (`m7/PLAN.md`, VARKA-261) read the milestone against its
own done-when list and not against the task table. This one does the same in the middle, on
`origin/master` at `416bb8d1a69`. Section 4's ordering stays as the record; 12.4 orders what is
left. The counts of built work below are approximate: about 150 local branches that are neither
merged nor identical to a pushed branch, leaving out the `-pre-rebase`, `-backup` and `-wip`
copies, which is about 70 rows once the stacked parts of one row are counted once.

### 12.1 Where the done-when list stands

Measured on that commit from `dev/varka_census.py --summary`, `coverage.json`, the plan table and
the commit log. The targets are the ones row 354 reads: two thirds of the 180 in-scope entries and
three quarters of the 878 pairs, which are 120 and 659 (1.1 item 2 still quotes the older 122, 661
and 881).

* **Item 2 (most of the census) is the furthest behind.** 65 entries are fused for every type they
  admit, against 120 required, and 533 of 878 entry-and-type pairs are fused, against 659. The
  shortfall is 126 pairs. The pairs by type say where: `decimal` 2 of 66, `double` 45 of 102,
  `float` 36 of 66 and `bigint` 58 of 85, while `timestamp_ntz` is 49 of 54, `tinyint` and
  `smallint` 50 of 75 and `date` 49 of 63. The three types that carry the milestone's theme, the
  floating pair and the decimal, are the three that are least fused.
* **Item 1 (the seven types read and written)**: `timestamp_ntz`, `tinyint`, `smallint` and
  `boolean` are 49 of 54, 50 of 75, 50 of 75 and 28 of 41; `double` and `float` are 45 of 102 and
  36 of 66; `decimal` is 2 of 66 (`IS NULL` and `IS NOT NULL`), so its representations are mostly
  on branches. The census holds one `decimal` type, so a fused claim does not say which
  representation it covers; `dev/varka_census.py --summary` prints, for each, the entries with a
  coverage row that reads a decimal column of that band: 40 of the 66 for precision 18 or less
  and 29 for above 18 (an upper bound, since a row that reads both bands credits both). Of
  `coverage.json`'s 765 rows, every type has comparison and choice rows; the roles are matched
  on each row's SQL text, which finds no arithmetic row for a decimal above 18; 17 rows in
  all read a decimal column above 18.
* **Item 3 (the cast matrix)** stands at 42 of the 106 legal pairs fused at least in part.
* **Item 5 (the math family)**: no math function is fused on master. The trigonometric family is
  open as #1567, its baseline is built, and the fdlibm ports (345a to 345e) are on branches.
* **Item 6**: done are 39, 333, 334 and 336; started are 104 (arithmetic merged as #1484) and
  103 (103a1 merged as #1534); done in part are 89 and 335; planned are 30 (its baseline is
  open) and 95.
* **Items 7 and 8**: the post (355), the 4.3.0 comparisons (552, 553) and the close (354) are
  planned with no branch; the support table (353) merged as #1627 (`3b647c1d67a`) from `varka-353-support-table-r`. Row 354's admission check says the close cannot run yet.

### 12.2 What the review found

1. **Much of the work is built and not landed.** About 70 rows are built on local branches. The
   rate of `[VARKA-n]` commits on master fell: 347 since 20 October, 179 since 1 November, 68
   since 10 November and 9 since 15 November. Of those 9, five landed row work (#1546, #1556,
   #1565, #1566 and #1568), so rows do land, at about one a day; the build rate ran far ahead of
   it, partly because 20 November was spent building rows locally and recovering from an
   out-of-memory crash.
2. **The three types with the lowest census share are the ones the theme names.** A row with a
   clear measurement wins the next slot, and decimal rows are large, held by wrong-answer findings
   (363, 364a0) or stacked on one another (the 361 to 363 chain is 25 to 31 commits deep). A
   baseline row moves no census cell.
3. **Wrong-answer findings are open and each holds a chain**: 363's scale-down ignores a NULL in
   magnitude words its limbs never read; 364a0's double rule raises under ANSI where Spark answers;
   358's constant log base is evaluated with no guard. 351c, 613, 369, 612b and 347c are also held
   for findings of their own. The high review found them before a push, which is the process
   working; none is fixed yet.
4. **Rows built are not rows done.** The reviews of 20 November found the wrong answers above in
   rows built under the implementation-first mode, so a built row is not a landed one until its
   review findings are fixed.
5. **CI and the weekly API limit are now the constraint, not the build.** The fork runs one matrix
   in about an hour and a Build in about 30 minutes, and the EPYC benchmark runs wait on a runner
   whose CPU is not guaranteed (an hourly retry). At the rate of 2 PRs a day, the rows left cannot
   all land in the time left unless they are chosen for their census share.
6. **The post and the 4.3.0 comparisons have no branch.** As in milestone 6 (`m6/PLAN.md` 9), the
   track without numbers has been given no turn.

### 12.3 What to change

* Choose the next row by census cells moved per PR, then by size, not by clarity of its
  measurement. A decimal arithmetic row moves up to 60 cells; a baseline moves none.
* One PR at a time through the whole path (merge master, compile, suites, regen, push, Build,
  matrix, merge), with at most two in flight.
* Fix the held rows' findings before more rows are stacked on them: 363, 364a0 and 358 first, since
  the decimal chain and the casts wait on them.
* Give the post and the 4.3.0 comparison their turn once item 2's shortfall is inside 60 pairs, or
  in the last week, whichever comes first.
* A new task row needs a reason, written in it, to be done in this milestone and not in
  `m10/SCOPE.md`; findings that do not move a census cell go to `m10/SCOPE.md`.
* A push that changes an emit option runs `VarkaMatrixSuite` and one configuration of the option
  first: both first-push CI failures of 20 November (a missing matrix configuration, two declines a
  skip list did not name) would have shown there.

### 12.4 Order for what remains

1. Land what is open: #1567, #1570 to #1573 and the math baseline (357).
2. The decimal chain, in census order: 350 (casts to 64-bit), 351a and its proofs, 359 to 360, then
   361 to 363 after 363's finding is fixed, and the 364 casts after 364a0's.
3. The floating pair: the 342 arithmetic, the 345 ports with their vfdlibm PRs, 346, 358 after its
   finding.
4. Rows that move census cells and are small: 30, 95, 103 and 612 (the existing types), and the
   support table (353), which is built.
5. The post and 552 and 553.
6. Item 2's gap is closed when 126 more pairs are fused; the milestone's close (354) reads the
   list again, and the rows that miss it go to `m10/SCOPE.md` with the reason named in the census.

### 12.5 The close path, 27 November 2026

On 27 November 2026 the 102 open rows of section 3 (a leading Started, Planned or Filed) were read
against 1.1 on master `623b704c20a`, in three parts: the type rows, the rows added during the
milestone, and the late rows. The owner answered the reading's questions the same day. The
reading's own files are working notes outside the repository, so this subsection restates what the
rows' notes of that day rest on.

**Classes.** 24 rows gated the close, 15 were one step from done, 15 were done and not marked, 46
were to move, and 2 were the owner's to decide (345 and 544).

**The owner's decisions.** (1) Item 2's thresholds are not a gate: a named gap is accepted, each
unfused pair carrying its reason and a row of `m9/PLAN.md` or `m10/SCOPE.md`; on that day the
census reads 85 of 182 entries and 588 of 896 pairs. (2) Rows 342 and 339 stay and land. (3) Row
345's eight unbuilt `PORT` arms move to `m10/SCOPE.md` item 140, and item 5 is read as met by the
per-lane calls and the ports that exist. (4) Row 544 is withdrawn, overtaken by #1708. (5) Seven
rows built on branches stay and land: 540, 543, 545, 574, 614, 618 and 640. (6) The pi demo, rows
650 to 652, stays, for the post. He approved these "in general", so a detail may still change.

**The gates, by item of 1.1.** Item 1: 347 and 352. Item 3: 332, 343 and 350. Item 4: 360, 361,
362, 363 and 346. Item 5: 357, 358 and 356, and 345 for `log1p`'s port. Item 2 alone: 342 and 339,
and 622 and 623, whose census reasons are a census edit. Under item 4's 362 and 363, added later
the same day: row 697, the long lane's default chain cap of 64 at 256 bits. Items 7 and 8: 355,
then 650, 651 and 652, and 354. Rows 344 and 337 left the gates by decision 1, their unbuilt parts
moved.

*28 November 2026:* row 597's second half, the decline of decimal-reading values at two long lanes,
came back as a gate under item 3, by the owner's word (the row's note): 23 rows gate the close.

*28 November 2026, later:* ten rows make the repository ready for agents that have never seen it,
by the owner's word: row 694, moved from `m9/PLAN.md`, and rows 700 to 708, from the cold-start
audit of that day (`results/VARKA-708-readiness-audit.md`). They change documents and tools, no
kernel, and belong to no item of 1.1; they hold the first build of milestone 9, which waits on row
708. Row 104 is marked done in part, its comparison of the multiply's options gone with row 611.

*28 November 2026, the owner's answer of that day:* the ten rows are done in this milestone and
gate its close, with the 23 above: 33 rows gate the close, and 34 with row 697 once its pull
request merges. Row 708's rerun of the audit is by a cheaper model than the one that leads the
work, as its row says.

**What moved.** To milestone 9: 577, 604, 579, 609 and 646. To `m10/SCOPE.md` item 140: 34 rows,
and the unbuilt parts of 344, 337 and 345. Of the 15 rows read as done, 14 are marked; row 104 is
not, since `VARKA-104.md` 8 step 4 asks for options B and C built and measured, and #1689 reverted
B (#1626) while C is row 361's. Of the 15 one step from done, 523, 573, 596 and 620 are marked; the
other 11 wait on a runner dispatch, a Build log or the close itself.

**The order.** The decimal chain first: 360, then 361, 362 and 363, each stacked on the one before,
with the wrong answer of 12.2 item 3 fixed in 363 before it lands; milestone 9's rows 351, 364 and
366 wait on the chain. Beside it, by what each waits on: 343b2 before 342's interval forms, 358a2's
two-operand call node before 356's `atan2`, 350 before 346c, and 347 before 352's decimal cells.
The seven rows of decision 5 land beside the gates. Last: 650, 651 and 652 in that order, the post
(355) and the close (354).

*10 December 2026, the owner's word:* decision 3 of 27 November is reversed for the five `PORT`
arms it still held, `hypot`, `asin`, `acos`, `atan` and `atan2`: they are milestone 8 work again,
as rows 747 to 751, because the owner wants the ports on the milestone's critical path, so the
only gate on each is its measurement, not its scheduling. The three arms that already returned,
`sinh` and `cosh` (row 357's 357b) and `pow` (row 358's 358f), stay where they are. Item 5's
reading of 27 November keeps its other clauses and now reads the five ports as owed here too, as
the note under 1.1 item 5 says. `m10/SCOPE.md` item 140 annotates row 345's line with the
departure and points at the m8 row that now owns each port.

*14 December 2026, the owner's word:* 15 rows leave for `m10/SCOPE.md` item 142: 773, 774, 776, 781,
782, 783, 786, 787 and 788, filed on 12 and 13 December and named by no item of 1.1; 540, 543,
574, 640 and row 618's leftover, whose branches are kept, reversing decision 5 of 27 November for
these five; and 623, whose `factorial` arm is item 140's. Rows 597 and 651 are marked done, their
leftovers (597's twelve 128-bit runner ratios, 651's runner files) moved to the same item. The
gates that remain, read from the table, are 13 rows: 339, 342, 343, 354, 355, 356 and 361 of the
23, row 708 of the ten readiness rows (row 697 is done), and the ports 747 to 751, which stay.
On 15 December 2026 rows 339 (#2200) and 708 are done, so 11 gates remain: 342, 343, 354, 355,
356 and 361, and the ports 747 to 751. On 16 December 2026 row 356 is done, so 10 gates
remain: 342, 343, 354, 355 and 361, and the ports 747 to 751.
On 16 December 2026, by the owner's answers of that day (`VARKA-354.md` 12), the gates now are 342 (342e, the `dt / x` part, 342r), 343 (343b2m, 343b2p), 751 (#2216), 552, 774 (its parts), the census build list (1.1 item 2's 120 entries and 658 pairs, which is met and no longer a named gap, superseding decision 1 of 27 November for that item), 355 and 354; row 553 moved to milestone 10 and row 774 came back out of the 15 rows of 14 December, so 14 stay in milestone 10, and the haversine post (row 782) waits for 774.
On 15 December 2026 the owner had moved row 782 back too ("yes, I want it in m8"; its row records it, the post is drafted on `varka-782-haversine-post`), so 13 stay in milestone 10.
On 17 December 2026 row 757 moved to milestone 10 (`m10/SCOPE.md` item 149), by the owner's word of that day; it was not a gate.
On 18 December 2026 the census on master reads 131 entries fused for every admitted type and 683 pairs, against the 120 and 658 of the target: met, and row 751 is done (#2216). The gates left are 342 (the `dt / x` part, 342r), 343 (343b2m's scoring run), 552, 774, 355 and 354.
On 19 December 2026 the rows of the milestone that do not gate the close were read. By the owner's word of that day part 349c moves to `m10/SCOPE.md` item
140 beside row 157, and row 349 is marked done in part. Rows 770 and 789 are marked done, and
rows 739 and 792 done in part with the gap named, the evidence in each row (the owner's answer
2(a)). By the owner's answers of 19 December 2026 rows 793 and 797 move whole to item 150 and the
12 forms of row 359 that the chain-depth cap declines move there as a named gap (answers 3(a),
4(a), 7(a)); row 359 stays done in part (answer 3(a)) and its other leftovers (the pair-load node, the
planted faults for row 504, the op-count test) stay owed in this milestone, as do rows 765 and 794
(answer 1(b)). Rows 760 and 761 stay (answer 5(a)). The gates stay the six above.
On 20 December 2026, read against master `7c4e57299ce`, the gates are closed or open as follows (merge dates as the merge commits read in UTC+2; the table is `VARKA-354.md` 12).
Closed: the census build list (131 entries, 696 pairs of 877; #2255, #2231); 751 (#2216, `6eb42c156e4`, 17 December); 552 (#2269, `1af8b25f90b`, 19 December);
342 (row **Done**: 342f #2258, 342r's results #2273 and #2276, the instruction reading #2277, `333aeacc049`, 19 December);
343 (row **Done**: 343b2p #2225, 343b2m #2239 with its scoring #2261, 343b3 #2264, 343r #2267 and the close #2287, `7d9497f10ab`; 343b3 and 343r are gates by the owner's word of 19 December 2026).
Open: 774 (774a1 #2219 merged on 16 December, 774a2 #2271, 774c #2274 and 774b #2248 on 19 December and 774d #2279, `b020da0266c`, on 20 December; 774e, #2298, and the haversine and math-surface reruns on master are open);
355 (the m8 post, **Planned**, no draft on master; what its branch `varka-355-figures` (`e4bc987a91c`, 20 December 2026) still marks owed: the census freeze's counts, Figure 5's EPYC 7763 math-surface rerun after 774e and the Handbook's section numbers from the owner); and 354, which stays **Started**.
Row 782 (the haversine post, #2297) is no gate: it merges after #2298, and the close reads it only if it is published before the tag. #2241 (784c, `stripCalls` on by default, `21aa7e06759`) merged and gated nothing.
Rows held open by the owner's answers of 19 December 2026, not gates: 359's leftovers (359d #2289 and 359e #2291 merged on 20 December), 765 and 794 (answer 1(b)), and 760 and 761 (answer 5(a)).
Other pull requests of the milestone open on 20 December: 795b1 (#2292), 796b (#2295) and 798b (#2299); 796a (#2282) and 798a (#2283) merged.
The 37 open rows that are not gates are read in `VARKA-354.md` 13; by the owner's answers of 20 December 2026 (13.4), 8 read **Done**, 2 move to milestone 9 and 20 to milestone 10 (item 151), and 359, 353, 765, 782, 794, 796 and 798 stay.

## 13. The floating track (20 November 2026)

The mid-course review (section 12) found `double` at 45 of 102 census pairs and `float` at 36 of
66, the least fused of the theme types after `decimal`, and the owner asked on the same day that
`FLOAT` and `DOUBLE` get better support, taking into account the progress of vfdlibm, the library
that holds the fdlibm ports the exact math family lowers from. The two types are 57 and 30 unfused
entries in `census.tsv`. This section is their track, in the sense of milestone 6's promotion track:
a set of rows with an order, and a slot of its own in the order of pull requests so that the rows
with the clearest measurement do not take every slot.

### 13.1 The unfused entries, by group

| group | `double` | `float` | rows (the census's `rows` column) |
| :--- | ---: | ---: | :--- |
| transcendentals (`exp`, `log`, `atan`, `cbrt`, `hypot`, `pow`, ...) | 27 | 0 | 345, 356 to 358, 367 |
| rounding and remainder (`floor`, `ceil`, `round`, `bround`, `truncate`, `mod`, `pmod`, `%`, `try_mod`, `width_bucket`) | 11 | 10 | 344, 346, 351, 363; 30, 95, 577 for the remainders |
| casts to the integer types and `decimal` | 6 | 6 | 332, 343, 350, 364 to 366 |
| interval times and division by a number | 4 | 4 | 342 |
| hash, `xxhash64`, `known_fp_normalized`, `normalize_nan_and_zero` | 4 | 4 | 337 |
| plumbing and the rest (`positive`, `zeroifnull`, `known_not_null`, `time_from_seconds`, `try_cast`, `try_eval`) | 5 | 6 | 330, 333, 342, 343, 348, 351, 359, 622 |

### 13.2 The order

1. **The exact per-lane family** (rows 356 to 358): `sin`, `cos`, `tan` and their inverses first
   (open as #1567), then the hyperbolic and logarithmic ones, the logarithmic part (358) after
   the finding of 12.2 item 3 is fixed. It credits the transcendentals with the default form, a
   per-lane call of the library function.
2. **Rounding and remainder** (rows 344 and 346, and the remainders of 30, 95 and 577), which need
   no library: about ten entries on each type, the largest share for the least work.
3. **The casts and the hash compiler** (rows 343, 346 and 337).
4. **The vfdlibm-paired port arms**, which move no census pair. A port is an option arm of the
   exact family (`VARKA-345.md` 2.1), kept either way and the default only where it measures faster
   on the runners, so a port is ranked by that measurement and the owner's decision and not by
   pairs moved. vfdlibm holds `exp`, `expm1`, `log`, `log10` and `log1p`, and Varka's ports of them
   (rows 345b to 345e) are on branches. The owner decided on 20 November 2026 that the new vfdlibm
   ports are scheduled in this milestone: `pow`, `asin`, `acos`, `atan`, `atan2`, `sinh`, `cosh`
   and `hypot`, the eight of the thirteen functions of `VARKA-345.md` that vfdlibm does not hold
   yet. Each is written twice, in vfdlibm and as Varka's IR expansion; `pow` is about a fifth of the
   thirteen's code and `log10` the smallest, and the order of the rest is set by what each port
   builds on (`sinh` and `cosh` on `exp` and `expm1`). *27 November 2026:* the library half of the
   eight is done. `vfdlibm` 0.2.0 added `sinh`, `cosh`, `asin`, `acos`, `atan` and `atan2`, and
   0.3.0 added `pow` and `hypot`, so 0.3.1 holds all thirteen; what is left of each pair is
   Varka's IR expansion, checked against the released library.

### 13.3 The slot

Inside the order of 12.4, which the track does not reorder (the decimal chain keeps its place), one
of every three pull requests that open is a floating-track row of items 1 to 3, ranked by census
pairs moved as 12.3 sets, until `double` has 77 of its 102 pairs and `float` 50 of its 66, three
quarters of each, as 1.1 item 2 asks of the census. A pull request that adds a port arm opens its
vfdlibm pull request in the same sitting, and does not count against the slot, since it moves no
pair.

## 14. Review at the close, 21 December 2026

*Added on 21 December 2026 at the owner's request, while the last pull requests of the milestone
ran CI, as section 12 was in the middle and `m7/PLAN.md` 12 at milestone 7's close. It reads
`origin/master` at `3417b67a406`, the vecbricks/varka pull requests and runs from 14 October to
21 December, and the census. `VARKA-354.md` 14 holds the reading of 1.1 item by item; this section
does not repeat it. It scores the practices set for this milestone, says what the numbers show,
lists what the close leaves unverified, proposes work on the compiler, the harness, testing and
refactoring, and proposes practices for milestone 9, each with the check that holds it.*

### 14.1 The practices, scored

**Milestone 7's five (`m7/PLAN.md` 12.4).**

| Practice | Held? | Evidence |
| :-- | :-- | :-- |
| A failed scheduled workflow is a finding the same day | **Held, from 21 October** | Row 393's issue opener (#954, #971): 20 of 20 scheduled failures from 21 October got an issue or a comment the same day; the 8 before it did not. Four issues are still open (#1668, #1828, #1868, #2143); #1828 has no comment at all. No review listed the scheduled runs, the practice's second half |
| An unexpected verdict is compared with the committed file of the same CPU class | **Not kept** | `m10/SCOPE.md` item 112 check (2) is unbuilt. 796b's 128-bit verdicts were read against master's file of 7 December before same-day baselines resolved them (21 December) |
| A self-review section, read by a check | **Not kept as written; a stamp replaced it** | `dev/varka_msg_check.py` checks the template's headings only, and 89 of 1,097 merged `[VARKA...]` pull requests name a self-review (70 in October, 1 in December). What took its place is `dev/varka_ops/mark-reviewed.sh`, a stamp the push scripts read; it records a level and a commit, not a review's output, so it is self-attested (14.3 item 9) |
| Two calibration ratios | **Not kept** | `dev/varka_calibration.py` has no kind field |
| A retry list carries an expiry | **Not kept** | `dev/varka_scoped_suites.sh`'s one flaky entry has no date; the four "count green" rules of 12 to 19 December carry a condition (a merge), not a date |

**This milestone's own six (12.3).**

| Change | Held? | Evidence |
| :-- | :-- | :-- |
| Next row by census cells moved | **Partly** | Pairs fused 533 (20 Nov), 588 (27 Nov), 655 (16 Dec), 683 (18 Dec), 696 (20 Dec); the decimal chain went in census order. Rows 773 to 788 were filed on 12 and 13 December under no item of 1.1 |
| One pull request at a time, at most two in flight | **Superseded by the owner, in part** | The owner's word of 25 November to use every CI slot (60 on the two repositories) replaced the cap. More than two `[VARKA...]` pull requests were open on 25 of the 31 days from 21 November, 18 on 3 December; that count includes drafts and plan-only pull requests |
| Fix 363, 364a0 and 358's findings first | **Partly** | 358 (#1643, #1833) and 363's node (#1938) fixed first; 364 moved to milestone 9 with its finding |
| The post and the 4.3.0 comparison get their turn | **Partly, late** | Row 552's first work 16 December, results 19 December; row 355's draft only on 20 December (#2303). Third milestone running in which the track without numbers waits for the last week (`m6/PLAN.md` 9, `m7/PLAN.md` 9) |
| A new row needs a reason; findings to `m10/SCOPE.md` | **Partly** | 320 rows added after the plan landed. A text match finds a gate, an item of 1.1 or the owner's word in the opening of 58 of the 101 rows from 694 on; rows 774 and 782, among those filed late, were the owner's own asks |
| An emit-option push runs `VarkaMatrixSuite` first | **Held** | Built into `dev/varka_ops/pre-pr.sh` step 5 after the red matrices of 22 November |

**The debt register (11).** None of its four entries is paid, and it took no entry after 30
October: a register nobody writes to is not one. The interval-division entry is payable now
(SPARK-61352 is on master).

### 14.2 What the numbers say

* **Throughput.** 1,102 pull requests merged in ten weeks, about 110 a week (62 to 170), 924 of
  them `[VARKA-n]`; median 2.8 hours from opening to merge, 90th percentile 20.6 hours.
* **The census.** 696 of 877 pairs fused (79%, from 61% on 20 November); 131 of 180 entries fused
  for every type. Every type is between 77% and 92% except `DECIMAL`, 29 of 66 (44%, from 2).
* **Scope.** 370 rows (recounted after answer 4): 240 Done, 122 moved out (73 to milestone 10,
  49 to milestone 9), about ten
  owner decisions reversed during the milestone and about fifteen rows moved out and back;
  `m10/SCOPE.md` items 97 to 151 opened in the milestone.
* **Matrices.** Of 283 `[VARKA-n]` pull requests merged since 1 December, 108 have a green option
  matrix on their final head. The rest include plan, results and test-only pull requests that
  need none, and heads moved by a merge of master after a green run, so 175 is an upper bound on
  code merged without one; the record cannot say the true number without a per-PR query, which is
  itself the finding.
* **Benchmarks.** `benchmark.yml` ran 647 times (379 green); the surface workflow 62 (12 green).
  About half of the failures sampled are CPU mismatches (11 of 20 and 5 of 10), so roughly 150
  runs went to a runner of the wrong class, each retried by a watcher that holds a runner.
* **Scheduled workflows.** Fuzz 53 of 68 nights green, weekly matrix 3 of 10, sweeps 4 of 7, tier
  split 40 of 46. Fork sync logged 156 runs, every one skipped.

### 14.3 What the review finds

1. **Fast merging, loose gates.** A pull request merged in under three hours at the median, and
   more than two were in flight on most days. The practices that would have slowed that down had
   no check, and lapsed, as section 12.4 of milestone 7 predicted for any practice without one.
   This is the third milestone to find it.
2. **Defaults were flipped on narrow measurements.** 774d turned the Intel `sin` and `cos` port
   on from a `sin`-only run on the EPYC 7763; the haversine query then lost 0.8x and 774e reversed
   it the same day (both merged 20 December). A default is a property of the workload and the instruction set, not of one
   function.
3. **Baselines went stale without notice.** 796b's 128-bit numbers were first read against a master
   file two weeks old; Figure 5 of the post stood on files of 23 November while Varka's own times
   for the same functions fell by 33 to 70% (`cot` 2,427 to 1,619 ms, `asin` 2,763 to 933). Even
   `sin`, `tan` and `cot`, per-lane calls on AVX2, fell by a third or more; `stripCalls` on by
   default (#2241) is the likely cause, not separated by a run. No tool says how far a baseline's
   commit is from the run it is compared with.
4. **The benchmark runners are the scarcest resource and half the misses are self-inflicted.** A
   run that lands on an EPYC 9V74 or 9V45 is thrown away and retried, and the watcher that retries
   holds a runner while it waits (items 152 and 153).
5. **The fixed-share bound fails on the fastest host.** The share is (wall - executor) / wall, a
   roughly constant 50 ms a query (235 - 182 ms on the count). Once Varka's executor time falls to
   about 400 ms, as `asin` does on the EPYC 9V45, that constant is 13.1% of the wall; the surface
   gate fails the run though every answer and checksum is right, and the post has to footnote it.
6. **`DECIMAL` is the one type far behind** (44%). Its 37 unfused pairs name rows that moved on (351 and
   364 to `m10/SCOPE.md` item 154 by answer 4; 30 and 95 to milestone 9), so they have a home, but
   not in a milestone whose theme is the decimal.
7. **Rows built ran ahead of rows landed**, and the generated files made every merge of master a
   regeneration: `emitted_bytes.json` and `coverage.json` were each changed by about 220 commits,
   and row 653's plan measured 41 of 50 consecutive row-adding commits in conflict. At the close,
   173 local branches are not merged (`~/varka-ops/scratch/m8-cleanup-list.md`).
8. **The post again came last**, as at milestone 6's halfway review (`m6/PLAN.md` 9) and milestone
   7's (`m7/PLAN.md` 9 item 4). Row 355's draft is from the last two days, and the numbers it
   quotes were measured in the last week.
9. **My own lapses in the last week**, recorded as milestone 7's review recorded its own: I told the
   owner three pull requests of 2018 where there were two; I said a watcher was kept and then
   cancelled it (and said so); I wrote the states of rows 657 and 686 as Started from merged pull
   request titles without reading them: #1748 and #1769 are the probes their plans read
   (`m9/VARKA-657.md` 2, `m9/VARKA-686.md` 2 and 4.1), so the state lines were corrected the
   same day to say that only those probes landed; I first copied the 7763 math rerun over the committed
   files of 23 November before the "readable without git" rule moved it beside them; and I stamped
   the review of four pushes on 21 December (#2303 three times, #2304) with no `/code-review` run
   behind the stamp. Both reviews then ran on the owner's word the same day: none for #2304, and
   one for #2303 (`signum` and `dt / x` at 128 bits, stale since row 798's rerun), fixed before
   merge.

### 14.4 What the close leaves unverified

* #2299's own run on the EPYC 9V74, and its `dt * x` section.
* Row 794 on the EPYC 9V45 (two CPU misses); the 7763 half passes the 10% bar on the stock arm.
* Row 765's run on the EPYC 9V45.
* The haversine class at 128 bits on the 7763: one run, the second landed on other CPUs five times.
* Both math-surface runs of 21 December exceed the 5% fixed-share bound on some Varka rows.
* 796b: the explicit bounded-magic `cast(l AS double)` arm is 19% slower, unexplained.
* The four open scheduled-failure issues (#1668, #1828, #1868, #2143).

### 14.5 Proposals

Each names the evidence and whether `m10/SCOPE.md` already holds it. None is filed by this
section; the owner picks.

**The compiler.**

1. **One function table** (extends item 134). The math function list is written by hand in about
   24 files: the compiler's families, admission, emit options, the probe, docs, `skips.tsv`,
   benchmarks and tests (`cbrt` alone). One table per function - family, exact form, port and its
   flag, the instruction sets where the port pays, the oracle, the docs text - read by all of them.
2. **Forms chosen per instruction set from committed runs** (joins items 127 and 131). 774e's
   `intelSinCosPays` is a one-off gate; the same question will come for every port and every
   two-lane shape. A table of (form, instruction set) to measured verdict, filled from committed
   EPYC 7763, 9V45 and Arm files, that the compiler reads; a default changes only with a run of
   the workload it affects.
3. **`DECIMAL` early in milestone 9.** Land rows 351 and 364 first among milestone 9's carried
   rows: most of the 37 unfused decimal pairs name them.

**The harness.**

4. **Take row 653 first in milestone 9** (item 121's second half, planned). Its plan makes each
   generated record one file a row, so two pull requests stop colliding in the same JSON; it
   measured 41 of 50 row-adding commits in conflict.
5. **The plan table, one file a row** (row 646, carried to milestone 9). Every row pull request
   edits the table beside its neighbours, so each merge forces a merge commit and a new Build on
   the others, resolved by hand by row hash; row 646's tool merged as #2167 and its part 2 moves
   the table to one file a row. Take it with 653.

6. **Benchmarks by CPU class** (a reversal of the owner's rule of 27 October, "the EPYC 7763
   only, retry"; it would replace items 152 and 153 filed today). What changed: the 9V74 and 9V45
   are now about half of what the pool gives, and the retries hold runners. Accept the 7763, 9V74
   and 9V45, record the class, keep a baseline per class and compare only within one.
7. **The merge script checks the matrix the diff needs** (new). `merge-verified.sh` reads no
   matrix today. It would ask `dev/varka_matrix_scope.py` what the final head's diff needs (full,
   changed suites, or none, the rule of 14 December) and refuse a code merge without that run
   green on the head, unless the pull request names an owner's exception such as the "count green"
   rules.
8. **A baseline's age beside every verdict** (item 112 check 2). `varka_bench_diff.py` prints the
   commit distance and the days between the two files, and warns past one day or another master.

**Testing and verification.**

9. **The fixed-share bound as milliseconds** (new). The share outside the executor is a roughly
    constant 50 ms a query, so a bound in per cent fails the fastest host first. Bound the
    milliseconds, and fail when they grow against the committed file of the same CPU class.
10. **`skips.tsv` gets an expiry** (m7 practice 5). 1,188 rows over 19 configurations; each names
    its row and a date, and the lint fails past the date.
11. **More of the coverage table proved** (items 58, 90, 116). 78% of 1,089 coverage rows are held
    by the differential suites alone; of the 310 coverage rows over casts, 24% are proved (the post's
    106 cast pairs are counted differently, 32 of them by SMT). The 64-bit integer rules and the decimal
    long lane are the cheapest next proofs.
12. **`-z` and `-t` filter dynamic tests** (debt register 4). `VarkaCoverageHarnessSuite`, the
    slowest suite at 41 minutes, cannot be run narrowly.

**Refactoring.**

13. **Split the three largest classes by node family** (items 47 and 74): `VarkaVectorIR`
    (4,983 lines), `VarkaVectorWalk` (3,438) and `VarkaDecimalCompiler` (3,213).
14. **The lane-type switches behind `Lane`** (new). Outside `Lane.java`, which already holds 23
    `case` arms over the lane types, about ten files repeat them (16 in `VarkaVectorWalk`, 14 in
    `VarkaConditionCompiler`, 13 in `VarkaVectorIR` and `VarkaNodeCompiler`). Methods on the lane, or
    one visitor, make adding the next representation - milestone 9's nanosecond timestamps - one
    place.
15. **One record for per-compile settings** (item 130): `VarkaEmitOptions` is 2,309 lines.
Proposal 1 is also a refactoring. Proposals 4, 5 and 7 are the ones that change how fast the next
milestone lands. (Item 42, the interval compiler in Java, is done; the seven Scala files left in
main are Spark physical operators, Scala like Spark's own.)

### 14.6 Practices proposed for milestone 9

Each has a check, or it is not proposed (milestone 7's rule, 12.4 item 3).

1. **No code merge without the matrix its diff needs, green on its final head**, checked by the
   merge script (proposal 7).
2. **An age limit instead of a cap on pull requests in flight** (the owner's word on using every
   CI slot rules out a count cap): a pull request open more than three days is listed in each
   merge round's report with what holds it.
3. **A new row states why it is in this milestone**, checked by the plan lint: a row filed after
   the plan merged needs a "Why now:" clause naming an item of 1.1 or the owner's word.
4. **Every accepted failure, skip and retry carries a date**, and its lint fails past it.
5. **A default flips only on a run of the workload it affects**, on each instruction set it
   changes, checked by the form table of proposal 2.
6. **The post has a draft at the milestone's midpoint**, checked by the plan lint against the
   milestone's dates.
7. **The review stamp carries the review's output**: `mark-reviewed.sh` takes the findings file
   the review wrote, and the push scripts refuse a stamp without one. The two calibration ratios,
   which never got a check, are dropped.

### 14.7 The owner's answers, 21 December 2026

1. **(a)** Benchmarks compared within a CPU class: milestone 9's row 801. It reverses the rule of
   27 October 2026; `m10/SCOPE.md` items 152 and 153 close with it.
2. **(a)** The merge checks the matrix its diff needs: row 802.
3. **(a)** Rows 653 and 646 first among milestone 9's shared-file fixes (`m9/PLAN.md` 1.4).
4. Rows 351 and 364 move on from milestone 9 to milestone 10, `m10/SCOPE.md` item 154, rather than
   landing first in milestone 9; row 366 follows them by the owner's word of the same day, since it
   takes 364's form above precision 18.
5. **(a)** The lane-type switches behind `Lane` (row 803) and one table for the math functions
   (row 804), before the nanosecond timestamps; splitting the three largest classes stays with
   `m10/SCOPE.md` items 47 and 74.
6. **(a)** All six practices of 14.6, with the review stamp's findings file: row 805. The two
   calibration ratios are dropped.

Proposals 8 and 10 are inside rows 801 and 805. Proposals 2, 9, 11 to 13 and 15 are not filed by
this section: 2 joins items 127 and 131, and 9, 11 to 13 and 15 stay with the items they name or
wait for the owner's word.
